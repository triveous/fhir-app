package org.smartregister.fhircore.quest.ui.questionnaire

import android.net.Uri
import com.google.android.fhir.FhirEngine
import com.google.android.fhir.db.ResourceNotFoundException
import com.google.android.fhir.search.search
import ca.uhn.fhir.parser.IParser
import java.io.File
import java.util.Date
import kotlinx.coroutines.CancellationException
import org.hl7.fhir.r4.model.Attachment
import org.hl7.fhir.r4.model.DocumentReference
import org.hl7.fhir.r4.model.Enumerations
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.hl7.fhir.r4.model.ResourceType
import org.hl7.fhir.r4.model.StringType
import org.smartregister.fhircore.engine.data.local.DefaultRepository
import org.smartregister.fhircore.engine.util.SharedPreferencesHelper
import org.smartregister.fhircore.engine.util.extension.extractLogicalIdUuid
import org.smartregister.fhircore.quest.BuildConfig
import org.smartregister.fhircore.quest.camerax.AttachmentSlotTarget
import org.smartregister.fhircore.quest.camerax.PendingCaptureStore
import org.smartregister.fhircore.quest.camerax.PendingPhotoOperation
import org.smartregister.fhircore.quest.camerax.PendingPhotoOperationStore
import org.smartregister.fhircore.quest.camerax.PhotoOperationType
import org.smartregister.fhircore.quest.ml.ModelCatalog
import org.smartregister.fhircore.quest.ui.register.customui.CustomAttachmentViewHolderFactory
import org.smartregister.fhircore.quest.ui.register.customui.EXTENSION_FILE_LOCATION
import org.smartregister.fhircore.quest.ui.register.customui.MODEL6_CONFIDENCE_URL
import org.smartregister.fhircore.quest.ui.register.customui.MODEL6_PREDICTION_URL
import org.smartregister.fhircore.quest.ui.register.customui.MODEL82_CONFIDENCE_URL
import org.smartregister.fhircore.quest.ui.register.customui.MODEL82_PREDICTION_URL
import org.smartregister.fhircore.quest.ui.register.customui.MODEL8_CONFIDENCE_URL
import org.smartregister.fhircore.quest.ui.register.customui.MODEL8_PREDICTION_URL
import org.smartregister.fhircore.quest.ui.register.customui.extractDocumentReferenceId
import org.smartregister.fhircore.quest.ui.register.customui.getUrl
import org.smartregister.fhircore.quest.ui.register.customui.purgeDraftDocumentReferenceIfSafe
import org.smartregister.fhircore.quest.ui.register.patients.DocumentReferenceCaseType
import org.smartregister.fhircore.quest.util.CONFIDENCE_PERCENTAGE_URL
import org.smartregister.fhircore.quest.util.DraftBundleReadResult
import org.smartregister.fhircore.quest.util.DraftMutationResult
import org.smartregister.fhircore.quest.util.DraftsUtils
import org.smartregister.fhircore.quest.util.SUSPICIOUS_NON_SUSPICIOUS_URL
import timber.log.Timber

sealed class PhotoRecoveryIssue {
  abstract val operationId: String
  abstract val linkId: String

  data class AmbiguousSlot(override val operationId: String, override val linkId: String) :
    PhotoRecoveryIssue()

  data class RepeatedSlotMismatch(override val operationId: String, override val linkId: String) :
    PhotoRecoveryIssue()

  data class MissingFile(override val operationId: String, override val linkId: String) :
    PhotoRecoveryIssue()

  data class PersistenceFailed(override val operationId: String, override val linkId: String) :
    PhotoRecoveryIssue()
}

data class PhotoReconciliationReport(
  val replayedCount: Int = 0,
  val issues: List<PhotoRecoveryIssue> = emptyList(),
)

internal class PhotoHandoffReconciler(
  private val fhirEngine: FhirEngine,
  private val defaultRepository: DefaultRepository,
  private val sharedPreferencesHelper: SharedPreferencesHelper,
  private val parser: IParser,
  private val pendingPhotoOperationStore: PendingPhotoOperationStore,
  private val pendingCaptureStore: PendingCaptureStore,
  private val deleteFileByUri: (String) -> Unit,
  private val applicationId: String = BuildConfig.APPLICATION_ID,
) {

  data class IndexedResponseNode(
    val itemPath: List<String>,
    val item: QuestionnaireResponse.QuestionnaireResponseItemComponent,
  )

  suspend fun reconcileForDraft(
    draftLogicalId: String,
    practitionerUserId: String,
    tenantCode: String?,
    siteUrl: String?,
  ): PhotoReconciliationReport {
    val operations = pendingPhotoOperationStore.readForDraft(draftLogicalId)
    return reconcileOperations(operations, practitionerUserId, tenantCode, siteUrl)
  }

  suspend fun reconcileAllForOwner(
    practitionerUserId: String,
    tenantCode: String?,
    siteUrl: String?,
  ): PhotoReconciliationReport {
    val operations = pendingPhotoOperationStore.readAll()
    return reconcileOperations(operations, practitionerUserId, tenantCode, siteUrl)
  }

  private suspend fun reconcileOperations(
    operations: List<PendingPhotoOperation>,
    practitionerUserId: String,
    tenantCode: String?,
    siteUrl: String?,
  ): PhotoReconciliationReport {
    if (operations.isEmpty()) return PhotoReconciliationReport()
    var replayed = 0
    val issues = mutableListOf<PhotoRecoveryIssue>()
    for (op in operations) {
      val normalizedDraftId = op.draftLogicalId.extractLogicalIdUuid()
      if (normalizedDraftId.isBlank()) continue
      DraftStorageGate.withDraftLock(normalizedDraftId) {
        if (!matchesOperationOwner(op, practitionerUserId, tenantCode, siteUrl)) {
          Timber.w("Skipping pending photo operation %s due to owner mismatch", op.operationId)
          return@withDraftLock
        }

        val engineResponse = loadEngineResponseOrNull(normalizedDraftId)
        if (engineResponse != null &&
          engineResponse.status != QuestionnaireResponse.QuestionnaireResponseStatus.INPROGRESS
        ) {
          Timber.i("Draft %s already %s; clearing pending photo op %s", normalizedDraftId, engineResponse.status, op.operationId)
          pendingPhotoOperationStore.remove(op.operationId)
          return@withDraftLock
        }
        if (engineResponse != null &&
          !DraftsUtils.matchesOwner(engineResponse, practitionerUserId, tenantCode, siteUrl)
        ) {
          Timber.w("Skipping pending photo operation %s: engine draft owned by another user", op.operationId)
          return@withDraftLock
        }

        if (op.slotAmbiguous || op.occurrenceIndex < 0) {
          issues.add(PhotoRecoveryIssue.AmbiguousSlot(op.operationId, op.linkId))
          return@withDraftLock
        }

        val issue =
          when (op.operationType) {
            PhotoOperationType.ATTACH,
            PhotoOperationType.REPLACE, -> replayAttachOrReplace(op, normalizedDraftId, engineResponse, practitionerUserId, tenantCode, siteUrl)
            PhotoOperationType.DELETE -> replayDelete(op, normalizedDraftId, engineResponse, practitionerUserId, tenantCode, siteUrl)
          }

        if (issue == null) {
          replayed += 1
        } else {
          issues.add(issue)
        }
      }
    }
    return PhotoReconciliationReport(replayedCount = replayed, issues = issues)
  }

  private suspend fun replayAttachOrReplace(
    op: PendingPhotoOperation,
    normalizedDraftId: String,
    engineDraft: QuestionnaireResponse?,
    practitionerUserId: String,
    tenantCode: String?,
    siteUrl: String?,
  ): PhotoRecoveryIssue? {
    val intendedDocId = op.intendedDocumentId?.takeIf { it.isNotBlank() }
      ?: return PhotoRecoveryIssue.PersistenceFailed(op.operationId, op.linkId)

    val relativeName = op.finalRelativeName ?: op.stagedRelativeName
      ?: return PhotoRecoveryIssue.MissingFile(op.operationId, op.linkId)

    val acceptedFile =
      pendingCaptureStore.acceptIdempotent(relativeName)
        ?: return PhotoRecoveryIssue.MissingFile(op.operationId, op.linkId)

    val fileUri = Uri.parse("content://$applicationId.fileprovider/files/${acceptedFile.name}")
    val doc =
      ensureDraftDocumentReference(
        intendedDocId = intendedDocId,
        fileUri = fileUri,
        contentType = op.contentType ?: "image/jpeg",
        aiModelExtras = op.aiModelExtras,
      ) ?: return PhotoRecoveryIssue.PersistenceFailed(op.operationId, op.linkId)

    val prefsDraft =
      if (engineDraft == null) {
        DraftsUtils.findDraftByLogicalIdForOwner(
          sharedPreferencesHelper = sharedPreferencesHelper,
          parser = parser,
          resourceId = normalizedDraftId,
          practitionerUserId = practitionerUserId,
          tenantCode = tenantCode,
          siteUrl = siteUrl,
        )
      } else {
        null
      }

    val targetDraft =
      (engineDraft ?: prefsDraft)?.copy()
        ?: createMinimalDraft(normalizedDraftId, op.questionnaireId, op.itemPath)

    val itemPath = op.itemPath.ifEmpty { listOf(op.linkId) }
    var matchingNodes = findNodesAtPath(targetDraft.item, itemPath)
    if (matchingNodes.isEmpty() && op.occurrenceIndex == 0) {
      ensurePathExists(targetDraft, itemPath)
      matchingNodes = findNodesAtPath(targetDraft.item, itemPath)
    }

    if (op.occurrenceIndex < 0 || op.occurrenceIndex >= matchingNodes.size) {
      return PhotoRecoveryIssue.RepeatedSlotMismatch(op.operationId, op.linkId)
    }

    val targetNode = matchingNodes[op.occurrenceIndex]
    val existingDocId = extractDocumentReferenceId(targetNode.answer.firstOrNull()?.valueAttachment?.url)

    if (existingDocId != intendedDocId) {
      if (op.operationType == PhotoOperationType.REPLACE &&
        existingDocId != null &&
        existingDocId != op.previousDocumentId
      ) {
        // Superseded by a newer capture; drop this stale pending op without clobbering.
        pendingPhotoOperationStore.remove(op.operationId)
        return null
      }

      targetNode.answer.clear()
      targetNode.answer.add(buildAttachmentAnswer(op, doc, acceptedFile))
      applyItemAiExtensions(targetNode, op)

      targetDraft.id = normalizedDraftId
      targetDraft.status = QuestionnaireResponse.QuestionnaireResponseStatus.INPROGRESS
      targetDraft.meta.lastUpdated = Date()
      DraftsUtils.stampDraftOwnership(targetDraft, practitionerUserId, tenantCode, siteUrl)

      val persisted = persistDraftTarget(targetDraft, engineBacked = engineDraft != null)
      if (!persisted) {
        return PhotoRecoveryIssue.PersistenceFailed(op.operationId, op.linkId)
      }
    }

    pendingPhotoOperationStore.remove(op.operationId)

    if (op.operationType == PhotoOperationType.REPLACE &&
      !op.previousDocumentId.isNullOrBlank() &&
      op.previousDocumentId != intendedDocId
    ) {
      purgePreviousDocumentIfUnreferenced(
        previousDocumentId = op.previousDocumentId,
        previousAttachmentUrl = op.previousAttachmentUrl,
        practitionerUserId = practitionerUserId,
      )
    }
    return null
  }

  private suspend fun replayDelete(
    op: PendingPhotoOperation,
    normalizedDraftId: String,
    engineDraft: QuestionnaireResponse?,
    practitionerUserId: String,
    tenantCode: String?,
    siteUrl: String?,
  ): PhotoRecoveryIssue? {
    val prefsDraft =
      if (engineDraft == null) {
        DraftsUtils.findDraftByLogicalIdForOwner(
          sharedPreferencesHelper = sharedPreferencesHelper,
          parser = parser,
          resourceId = normalizedDraftId,
          practitionerUserId = practitionerUserId,
          tenantCode = tenantCode,
          siteUrl = siteUrl,
        )
      } else {
        null
      }

    val existingDraft = (engineDraft ?: prefsDraft)?.copy()
    if (existingDraft != null) {
      val itemPath = op.itemPath.ifEmpty { listOf(op.linkId) }
      val matchingNodes = findNodesAtPath(existingDraft.item, itemPath)
      if (matchingNodes.isNotEmpty()) {
        if (op.occurrenceIndex < 0 || op.occurrenceIndex >= matchingNodes.size) {
          return PhotoRecoveryIssue.RepeatedSlotMismatch(op.operationId, op.linkId)
        }
        val targetNode = matchingNodes[op.occurrenceIndex]
        val currentDocId = extractDocumentReferenceId(targetNode.answer.firstOrNull()?.valueAttachment?.url)
        if (currentDocId != null &&
          !op.previousDocumentId.isNullOrBlank() &&
          currentDocId != op.previousDocumentId
        ) {
          // A newer photo already occupies this slot; discard stale delete op.
          pendingPhotoOperationStore.remove(op.operationId)
          return null
        }
        if (currentDocId != null) {
          targetNode.answer.clear()
          clearItemAiExtensions(targetNode)
          existingDraft.id = normalizedDraftId
          existingDraft.status = QuestionnaireResponse.QuestionnaireResponseStatus.INPROGRESS
          existingDraft.meta.lastUpdated = Date()
          DraftsUtils.stampDraftOwnership(existingDraft, practitionerUserId, tenantCode, siteUrl)

          val persisted = persistDraftTarget(existingDraft, engineBacked = engineDraft != null)
          if (!persisted) {
            return PhotoRecoveryIssue.PersistenceFailed(op.operationId, op.linkId)
          }
        }
      }
    }

    pendingPhotoOperationStore.remove(op.operationId)

    if (!op.previousDocumentId.isNullOrBlank()) {
      purgePreviousDocumentIfUnreferenced(
        previousDocumentId = op.previousDocumentId,
        previousAttachmentUrl = op.previousAttachmentUrl,
        practitionerUserId = practitionerUserId,
      )
    }
    return null
  }

  private suspend fun ensureDraftDocumentReference(
    intendedDocId: String,
    fileUri: Uri,
    contentType: String,
    aiModelExtras: Map<String, String>,
  ): DocumentReference? {
    val existing =
      try {
        fhirEngine.get(ResourceType.DocumentReference, intendedDocId) as? DocumentReference
      } catch (_: ResourceNotFoundException) {
        null
      } catch (cancellation: CancellationException) {
        throw cancellation
      } catch (exception: Exception) {
        Timber.e(exception, "Failed to query DocumentReference %s during recovery", intendedDocId)
        return null
      }
    if (existing != null) {
      return if (existing.description == DocumentReferenceCaseType.DRAFT.name) existing else null
    }

    val created =
      CustomAttachmentViewHolderFactory.createDocumentReference(
        attachmentUri = fileUri,
        mimeType = contentType,
        documentId = intendedDocId,
      ).apply {
        aiModelExtras[MODEL6_PREDICTION_URL]?.let { addExtension(MODEL6_PREDICTION_URL, StringType(it)) }
        aiModelExtras[MODEL6_CONFIDENCE_URL]?.let { addExtension(MODEL6_CONFIDENCE_URL, StringType(it)) }
        aiModelExtras[MODEL8_PREDICTION_URL]?.let { addExtension(MODEL8_PREDICTION_URL, StringType(it)) }
        aiModelExtras[MODEL8_CONFIDENCE_URL]?.let { addExtension(MODEL8_CONFIDENCE_URL, StringType(it)) }
        aiModelExtras[MODEL82_PREDICTION_URL]?.let { addExtension(MODEL82_PREDICTION_URL, StringType(it)) }
        aiModelExtras[MODEL82_CONFIDENCE_URL]?.let { addExtension(MODEL82_CONFIDENCE_URL, StringType(it)) }
      }
    return try {
      fhirEngine.create(created)
      created
    } catch (cancellation: CancellationException) {
      throw cancellation
    } catch (exception: Exception) {
      Timber.e(exception, "Failed to recreate DRAFT DocumentReference %s during recovery", intendedDocId)
      null
    }
  }

  private suspend fun persistDraftTarget(
    draft: QuestionnaireResponse,
    engineBacked: Boolean,
  ): Boolean {
    return if (engineBacked) {
      try {
        defaultRepository.addOrUpdate(addMandatoryTags = true, resource = draft)
        true
      } catch (cancellation: CancellationException) {
        throw cancellation
      } catch (exception: Exception) {
        Timber.e(exception, "Failed to update engine draft during photo recovery")
        false
      }
    } else {
      DraftsUtils.upsertDraftChecked(sharedPreferencesHelper, parser, draft) ==
        DraftMutationResult.SAVED
    }
  }

  private suspend fun purgePreviousDocumentIfUnreferenced(
    previousDocumentId: String,
    previousAttachmentUrl: String?,
    practitionerUserId: String,
  ) {
    if (isDocumentReferencedAnywhere(previousDocumentId, practitionerUserId)) return
    val urlToPurge =
      previousAttachmentUrl?.takeIf { it.isNotBlank() }
        ?: "DocumentReference/$previousDocumentId/\$binary-access-read?path=DocumentReference.content.attachment"
    purgeDraftDocumentReferenceIfSafe(
      fhirEngine = fhirEngine,
      attachmentUrl = urlToPurge,
      deleteFile = deleteFileByUri,
    )
  }

  suspend fun isDocumentReferencedAnywhere(
    documentReferenceId: String,
    practitionerUserId: String,
  ): Boolean {
    if (documentReferenceId.isBlank()) return false
    if (pendingPhotoOperationStore.isDocumentReferencedByPendingOp(documentReferenceId)) return true
    if (DraftsUtils.isDocumentReferencedInAnyDraft(sharedPreferencesHelper, parser, documentReferenceId)) {
      return true
    }
    return try {
      fhirEngine.search<QuestionnaireResponse> {
        filter(
          QuestionnaireResponse.STATUS,
          { value = of(QuestionnaireResponse.QuestionnaireResponseStatus.INPROGRESS.toCode()) },
        )
        if (practitionerUserId.isNotBlank()) {
          filter(
            QuestionnaireResponse.AUTHOR,
            { value = "Practitioner/$practitionerUserId" },
          )
        }
      }.any {
        DraftsUtils.responseReferencesDocument(it.resource, documentReferenceId)
      }
    } catch (cancellation: CancellationException) {
      throw cancellation
    } catch (exception: Exception) {
      Timber.w(exception, "Could not verify engine draft references for %s; preserving conservatively", documentReferenceId)
      true
    }
  }

  private suspend fun loadEngineResponseOrNull(logicalId: String): QuestionnaireResponse? =
    try {
      fhirEngine.get(ResourceType.QuestionnaireResponse, logicalId) as? QuestionnaireResponse
    } catch (_: ResourceNotFoundException) {
      null
    } catch (cancellation: CancellationException) {
      throw cancellation
    } catch (exception: Exception) {
      Timber.w(exception, "Error reading engine response %s during photo recovery", logicalId)
      null
    }

  private fun matchesOperationOwner(
    op: PendingPhotoOperation,
    practitionerUserId: String,
    tenantCode: String?,
    siteUrl: String?,
  ): Boolean {
    if (practitionerUserId.isBlank() || op.practitionerUserId != practitionerUserId) return false
    val currentTenant = tenantCode?.trim()?.takeIf { it.isNotBlank() }
    val opTenant = op.tenantCode?.trim()?.takeIf { it.isNotBlank() }
    if (opTenant != null && currentTenant != null && opTenant != currentTenant) return false
    val currentSite = siteUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
    val opSite = op.siteUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
    if (opSite != null && currentSite != null && opSite != currentSite) return false
    return true
  }

  private fun buildAttachmentAnswer(
    op: PendingPhotoOperation,
    doc: DocumentReference,
    acceptedFile: File,
  ): QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent =
    QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
      if (!op.aiPrediction.isNullOrBlank()) {
        addExtension(SUSPICIOUS_NON_SUSPICIOUS_URL, StringType(op.aiPrediction))
        addExtension(CONFIDENCE_PERCENTAGE_URL, StringType(op.aiConfidence.orEmpty()))
        op.aiModelExtras.forEach { (key, value) ->
          if (key in ModelCatalog.ALL_MEMBER_RESULT_URLS && value.isNotBlank()) {
            addExtension(key, StringType(value))
          }
        }
      }
      value =
        Attachment().apply {
          contentType = op.contentType ?: "image/jpeg"
          title = acceptedFile.name
          creation = Date(op.createdAtMs)
          url = doc.getUrl(sharedPreferencesHelper)
        }
    }

  private fun applyItemAiExtensions(
    item: QuestionnaireResponse.QuestionnaireResponseItemComponent,
    op: PendingPhotoOperation,
  ) {
    clearItemAiExtensions(item)
    if (!op.aiPrediction.isNullOrBlank()) {
      item.addExtension(SUSPICIOUS_NON_SUSPICIOUS_URL, StringType(op.aiPrediction))
      item.addExtension(CONFIDENCE_PERCENTAGE_URL, StringType(op.aiConfidence.orEmpty()))
      op.aiModelExtras.forEach { (key, value) ->
        if (key in ModelCatalog.ALL_MEMBER_RESULT_URLS && value.isNotBlank()) {
          item.addExtension(key, StringType(value))
        }
      }
    }
  }

  private fun clearItemAiExtensions(item: QuestionnaireResponse.QuestionnaireResponseItemComponent) {
    item.removeExtension(SUSPICIOUS_NON_SUSPICIOUS_URL)
    item.removeExtension(CONFIDENCE_PERCENTAGE_URL)
    ModelCatalog.ALL_MEMBER_RESULT_URLS.forEach { item.removeExtension(it) }
  }

  private fun createMinimalDraft(
    draftLogicalId: String,
    questionnaireId: String,
    itemPath: List<String>,
  ): QuestionnaireResponse =
    QuestionnaireResponse().apply {
      id = draftLogicalId
      status = QuestionnaireResponse.QuestionnaireResponseStatus.INPROGRESS
      if (questionnaireId.isNotBlank()) {
        questionnaire = "Questionnaire/$questionnaireId"
      }
      ensurePathExists(this, itemPath)
    }

  private fun ensurePathExists(
    response: QuestionnaireResponse,
    itemPath: List<String>,
  ) {
    if (itemPath.isEmpty()) return
    var currentList = response.item
    itemPath.forEach { segment ->
      val existing = currentList.firstOrNull { it.linkId == segment }
      val node =
        existing
          ?: QuestionnaireResponse.QuestionnaireResponseItemComponent()
            .apply { linkId = segment }
            .also { currentList.add(it) }
      currentList = node.item
    }
  }

  companion object {
    fun resolveSlotTarget(
      response: QuestionnaireResponse?,
      linkId: String,
      previousAttachmentUrl: String?,
      responseItemId: String?,
    ): AttachmentSlotTarget {
      if (response == null) {
        return AttachmentSlotTarget(
          linkId = linkId,
          itemPath = listOf(linkId),
          occurrenceIndex = 0,
          isAmbiguous = false,
        )
      }
      val allNodes = collectIndexedNodes(response.item)
      val matches = allNodes.filter { it.item.linkId == linkId }
      if (matches.isEmpty()) {
        return AttachmentSlotTarget(
          linkId = linkId,
          itemPath = listOf(linkId),
          occurrenceIndex = 0,
          isAmbiguous = false,
        )
      }
      if (matches.size == 1) {
        return AttachmentSlotTarget(
          linkId = linkId,
          itemPath = matches.single().itemPath,
          occurrenceIndex = 0,
          isAmbiguous = false,
        )
      }

      val byPreviousUrl =
        if (!previousAttachmentUrl.isNullOrBlank()) {
          val prevId = extractDocumentReferenceId(previousAttachmentUrl)
          matches.mapIndexedNotNull { idx, node ->
            val nodeUrl = node.item.answer.firstOrNull()?.valueAttachment?.url
            val nodeId = extractDocumentReferenceId(nodeUrl)
            if (nodeUrl == previousAttachmentUrl || (prevId != null && nodeId == prevId)) {
              idx to node
            } else {
              null
            }
          }
        } else {
          emptyList()
        }
      if (byPreviousUrl.size == 1) {
        val (idx, node) = byPreviousUrl.single()
        val pathMatches = matches.filter { it.itemPath == node.itemPath }
        val occurrence = pathMatches.indexOf(node).coerceAtLeast(0)
        return AttachmentSlotTarget(
          linkId = linkId,
          itemPath = node.itemPath,
          occurrenceIndex = occurrence,
          isAmbiguous = false,
        )
      }

      val byItemId =
        if (!responseItemId.isNullOrBlank()) {
          matches.filter { it.item.id == responseItemId }
        } else {
          emptyList()
        }
      if (byItemId.size == 1) {
        val node = byItemId.single()
        val pathMatches = matches.filter { it.itemPath == node.itemPath }
        val occurrence = pathMatches.indexOf(node).coerceAtLeast(0)
        return AttachmentSlotTarget(
          linkId = linkId,
          itemPath = node.itemPath,
          occurrenceIndex = occurrence,
          isAmbiguous = false,
        )
      }

      return AttachmentSlotTarget(
        linkId = linkId,
        itemPath = matches.first().itemPath,
        occurrenceIndex = -1,
        isAmbiguous = true,
      )
    }

    fun verifyDocumentPresentAtSlot(
      response: QuestionnaireResponse,
      slot: AttachmentSlotTarget,
      expectedDocumentId: String,
    ): Boolean {
      if (expectedDocumentId.isBlank()) return false
      if (slot.isAmbiguous || slot.occurrenceIndex < 0) {
        return collectIndexedNodes(response.item)
          .filter { it.item.linkId == slot.linkId }
          .any { node ->
            extractDocumentReferenceId(node.item.answer.firstOrNull()?.valueAttachment?.url) ==
              expectedDocumentId
          }
      }
      val nodes = findNodesAtPath(response.item, slot.itemPath.ifEmpty { listOf(slot.linkId) })
      val target = nodes.getOrNull(slot.occurrenceIndex) ?: return false
      val actualId = extractDocumentReferenceId(target.answer.firstOrNull()?.valueAttachment?.url)
      return actualId == expectedDocumentId
    }

    fun verifyDocumentAbsentAtSlot(
      response: QuestionnaireResponse,
      slot: AttachmentSlotTarget,
      deletedDocumentId: String?,
    ): Boolean {
      if (slot.isAmbiguous || slot.occurrenceIndex < 0) {
        if (deletedDocumentId.isNullOrBlank()) return false
        return collectIndexedNodes(response.item)
          .filter { it.item.linkId == slot.linkId }
          .none { node ->
            extractDocumentReferenceId(node.item.answer.firstOrNull()?.valueAttachment?.url) ==
              deletedDocumentId
          }
      }
      val nodes = findNodesAtPath(response.item, slot.itemPath.ifEmpty { listOf(slot.linkId) })
      val target = nodes.getOrNull(slot.occurrenceIndex) ?: return true
      val actualId = extractDocumentReferenceId(target.answer.firstOrNull()?.valueAttachment?.url)
      return if (deletedDocumentId.isNullOrBlank()) {
        actualId == null && target.answer.none { it.hasValueAttachment() }
      } else {
        actualId != deletedDocumentId
      }
    }

    private fun collectIndexedNodes(
      items: List<QuestionnaireResponse.QuestionnaireResponseItemComponent>,
      parentPath: List<String> = emptyList(),
    ): List<IndexedResponseNode> {
      val out = mutableListOf<IndexedResponseNode>()
      items.forEach { item ->
        val path = parentPath + item.linkId.orEmpty()
        out.add(IndexedResponseNode(path, item))
        if (item.item.isNotEmpty()) {
          out.addAll(collectIndexedNodes(item.item, path))
        }
        item.answer.forEach { answer ->
          if (answer.item.isNotEmpty()) {
            out.addAll(collectIndexedNodes(answer.item, path))
          }
        }
      }
      return out
    }

    private fun findNodesAtPath(
      items: List<QuestionnaireResponse.QuestionnaireResponseItemComponent>,
      targetPath: List<String>,
    ): List<QuestionnaireResponse.QuestionnaireResponseItemComponent> =
      collectIndexedNodes(items)
        .filter { it.itemPath == targetPath }
        .map { it.item }
  }
}
