package org.smartregister.fhircore.quest.util

import ca.uhn.fhir.parser.IParser
import org.hl7.fhir.r4.model.Attachment
import org.hl7.fhir.r4.model.Bundle
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.hl7.fhir.r4.model.Reference
import org.hl7.fhir.r4.model.StringType
import org.smartregister.fhircore.engine.util.SharedPreferenceKey
import org.smartregister.fhircore.engine.util.SharedPreferencesHelper
import org.smartregister.fhircore.engine.util.extension.extractLogicalIdUuid
import timber.log.Timber

const val DRAFT_OWNER_TENANT_EXTENSION_URL =
  "http://smartregister.org/fhir/StructureDefinition/draft-owner-tenant"
const val DRAFT_OWNER_SITE_EXTENSION_URL =
  "http://smartregister.org/fhir/StructureDefinition/draft-owner-site"

sealed interface DraftBundleReadResult {
  object Empty : DraftBundleReadResult

  data class Loaded(val bundle: Bundle) : DraftBundleReadResult

  data class Corrupt(val cause: Throwable? = null) : DraftBundleReadResult
}

enum class DraftMutationResult {
  SAVED,
  REMOVED,
  NOT_FOUND,
  CORRUPT_BUNDLE,
  WRITE_FAILED,
}

object DraftsUtils {
  private val DOCUMENT_REFERENCE_ID_REGEX = Regex("DocumentReference/([^/]+)/")

  fun getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper: SharedPreferencesHelper): String {
    return try {
      sharedPreferencesHelper.read<String>(SharedPreferenceKey.DRAFTS.name, true).orEmpty()
    } catch (exception: Exception) {
      Timber.e(exception, "Error getAllDraftsJsonFromSharedPreferences")
      ""
    }
  }

  fun parseDraftResponses(parser: IParser, draftResponsesJson: String?): Bundle? {
    return if (draftResponsesJson.isNullOrEmpty()) {
      null
    } else {
      try {
        parser.parseResource(draftResponsesJson) as Bundle
      } catch (exception: Exception) {
        Timber.e(exception, "Error parsing draft responses")
        null
      }
    }
  }

  /**
   * Decodes the SharedPreferences drafts bundle while distinguishing an absent/blank entry from
   * malformed JSON or a corrupted FHIR payload so callers never overwrite an unreadable bundle.
   */
  fun readDraftBundleChecked(
    sharedPreferencesHelper: SharedPreferencesHelper,
    parser: IParser,
  ): DraftBundleReadResult {
    val rawStored =
      try {
        sharedPreferencesHelper.read(SharedPreferenceKey.DRAFTS.name, null)
      } catch (exception: Exception) {
        Timber.e(exception, "Error reading raw drafts from SharedPreferences")
        return DraftBundleReadResult.Corrupt(exception)
      }

    if (rawStored.isNullOrBlank()) return DraftBundleReadResult.Empty

    val decodedJson =
      try {
        sharedPreferencesHelper.gson.fromJson(rawStored, String::class.java)
      } catch (exception: Exception) {
        Timber.e(exception, "Corrupt outer drafts JSON in SharedPreferences")
        return DraftBundleReadResult.Corrupt(exception)
      }

    if (decodedJson.isNullOrBlank()) return DraftBundleReadResult.Empty

    return try {
      val parsed = parser.parseResource(decodedJson)
      if (parsed is Bundle) {
        DraftBundleReadResult.Loaded(parsed)
      } else {
        Timber.e("Drafts payload decoded to unexpected resource type: %s", parsed?.fhirType())
        DraftBundleReadResult.Corrupt(IllegalStateException("Unexpected resource type in drafts bundle"))
      }
    } catch (exception: Exception) {
      Timber.e(exception, "Corrupt FHIR drafts bundle in SharedPreferences")
      DraftBundleReadResult.Corrupt(exception)
    }
  }

  fun removeDraftFromBundle(bundle: Bundle, resourceId: String): Bundle {
    val targetLogicalId = resourceId.extractLogicalIdUuid()
    bundle.entry?.removeAll { it.resource?.id?.extractLogicalIdUuid() == targetLogicalId }
    return bundle
  }

  fun saveBundleToSharedPreferences(
    sharedPreferencesHelper: SharedPreferencesHelper,
    parser: IParser,
    bundle: Bundle,
  ) {
    saveBundleToSharedPreferencesChecked(sharedPreferencesHelper, parser, bundle)
  }

  fun saveBundleToSharedPreferencesChecked(
    sharedPreferencesHelper: SharedPreferencesHelper,
    parser: IParser,
    bundle: Bundle,
  ): Boolean {
    val bundleJson =
      try {
        parser.encodeResourceToString(bundle)
      } catch (exception: Exception) {
        Timber.e(exception, "Failed to encode drafts bundle")
        return false
      }
    return sharedPreferencesHelper.writeStringJsonChecked(SharedPreferenceKey.DRAFTS.name, bundleJson)
  }

  /**
   * Inserts or updates [questionnaireResponse] in the SharedPreferences drafts bundle atomically,
   * matching by logical ID and collapsing any duplicate entries with the same logical ID.
   */
  fun upsertDraft(
    sharedPreferencesHelper: SharedPreferencesHelper,
    parser: IParser,
    questionnaireResponse: QuestionnaireResponse,
  ) {
    upsertDraftChecked(sharedPreferencesHelper, parser, questionnaireResponse)
  }

  /**
   * Inserts or updates [questionnaireResponse] in the SharedPreferences drafts bundle, preserving
   * any existing corrupt bundle intact and checking the commit result.
   */
  fun upsertDraftChecked(
    sharedPreferencesHelper: SharedPreferencesHelper,
    parser: IParser,
    questionnaireResponse: QuestionnaireResponse,
  ): DraftMutationResult {
    synchronized(this) {
      val draftResBundle =
        when (val readResult = readDraftBundleChecked(sharedPreferencesHelper, parser)) {
          DraftBundleReadResult.Empty -> Bundle()
          is DraftBundleReadResult.Loaded -> readResult.bundle
          is DraftBundleReadResult.Corrupt -> return DraftMutationResult.CORRUPT_BUNDLE
        }

      val targetLogicalId = questionnaireResponse.id.extractLogicalIdUuid()
      val entity = Bundle.BundleEntryComponent().apply { resource = questionnaireResponse }

      if (draftResBundle.entry.isNullOrEmpty()) {
        draftResBundle.addEntry(entity)
      } else {
        val matchingIndices =
          draftResBundle.entry.mapIndexedNotNull { index, entry ->
            if (entry.resource?.id?.extractLogicalIdUuid() == targetLogicalId) index else null
          }
        if (matchingIndices.isNotEmpty()) {
          draftResBundle.entry[matchingIndices.first()] = entity
          matchingIndices.drop(1).asReversed().forEach { duplicateIndex ->
            draftResBundle.entry.removeAt(duplicateIndex)
          }
        } else {
          draftResBundle.addEntry(entity)
        }
      }
      return if (saveBundleToSharedPreferencesChecked(sharedPreferencesHelper, parser, draftResBundle)) {
        DraftMutationResult.SAVED
      } else {
        DraftMutationResult.WRITE_FAILED
      }
    }
  }

  /**
   * Removes all draft entries whose logical ID matches any entry in [resourceIds] atomically.
   * Returns `true` if at least one matching entry was removed and persisted.
   */
  fun removeDrafts(
    sharedPreferencesHelper: SharedPreferencesHelper,
    parser: IParser,
    resourceIds: Collection<String>,
  ): Boolean =
    removeDraftsChecked(sharedPreferencesHelper, parser, resourceIds) == DraftMutationResult.REMOVED

  fun removeDraftsChecked(
    sharedPreferencesHelper: SharedPreferencesHelper,
    parser: IParser,
    resourceIds: Collection<String>,
  ): DraftMutationResult {
    val targetLogicalIds =
      resourceIds.map { it.extractLogicalIdUuid() }.filter { it.isNotBlank() }.toSet()
    if (targetLogicalIds.isEmpty()) return DraftMutationResult.NOT_FOUND

    synchronized(this) {
      val allDrafts =
        when (val readResult = readDraftBundleChecked(sharedPreferencesHelper, parser)) {
          DraftBundleReadResult.Empty -> return DraftMutationResult.NOT_FOUND
          is DraftBundleReadResult.Loaded -> readResult.bundle
          is DraftBundleReadResult.Corrupt -> return DraftMutationResult.CORRUPT_BUNDLE
        }
      val entries = allDrafts.entry ?: return DraftMutationResult.NOT_FOUND
      val removed =
        entries.removeAll { it.resource?.id?.extractLogicalIdUuid() in targetLogicalIds }
      if (!removed) return DraftMutationResult.NOT_FOUND
      return if (saveBundleToSharedPreferencesChecked(sharedPreferencesHelper, parser, allDrafts)) {
        DraftMutationResult.REMOVED
      } else {
        DraftMutationResult.WRITE_FAILED
      }
    }
  }

  /**
   * Returns the saved draft [QuestionnaireResponse] matching [resourceId] by logical ID, or
   * `null` if no matching draft exists.
   */
  fun findDraftByLogicalId(
    sharedPreferencesHelper: SharedPreferencesHelper,
    parser: IParser,
    resourceId: String?,
  ): QuestionnaireResponse? {
    val targetLogicalId = resourceId?.extractLogicalIdUuid()?.takeIf { it.isNotBlank() } ?: return null
    synchronized(this) {
      val readResult = readDraftBundleChecked(sharedPreferencesHelper, parser)
      val allDrafts = (readResult as? DraftBundleReadResult.Loaded)?.bundle ?: return null
      return allDrafts.entry
        ?.firstOrNull { it.resource?.id?.extractLogicalIdUuid() == targetLogicalId }
        ?.resource as? QuestionnaireResponse
    }
  }

  fun findDraftByLogicalIdForOwner(
    sharedPreferencesHelper: SharedPreferencesHelper,
    parser: IParser,
    resourceId: String?,
    practitionerUserId: String,
    tenantCode: String?,
    siteUrl: String?,
  ): QuestionnaireResponse? {
    val draft = findDraftByLogicalId(sharedPreferencesHelper, parser, resourceId) ?: return null
    return draft.takeIf { matchesOwner(it, practitionerUserId, tenantCode, siteUrl) }
  }

  fun stampDraftOwnership(
    response: QuestionnaireResponse,
    practitionerUserId: String,
    tenantCode: String?,
    siteUrl: String?,
  ) {
    if (practitionerUserId.isNotBlank()) {
      response.author = Reference().apply { reference = "Practitioner/$practitionerUserId" }
    }
    stripDraftOwnershipExtensions(response)
    tenantCode?.trim()?.takeIf { it.isNotBlank() }?.let { tenant ->
      response.addExtension(DRAFT_OWNER_TENANT_EXTENSION_URL, StringType(tenant))
    }
    normalizeSiteUrl(siteUrl)?.let { normalizedSite ->
      response.addExtension(DRAFT_OWNER_SITE_EXTENSION_URL, StringType(normalizedSite))
    }
  }

  fun stripDraftOwnershipExtensions(response: QuestionnaireResponse) {
    response.extension.removeAll {
      it.url == DRAFT_OWNER_TENANT_EXTENSION_URL || it.url == DRAFT_OWNER_SITE_EXTENSION_URL
    }
  }

  fun matchesOwner(
    response: QuestionnaireResponse,
    practitionerUserId: String,
    tenantCode: String?,
    siteUrl: String?,
  ): Boolean {
    val storedAuthor =
      response.author?.reference?.substringAfter("/")?.trim()?.takeIf { it.isNotBlank() }
    if (storedAuthor != null) {
      val currentAuthor = practitionerUserId.trim()
      if (currentAuthor.isBlank() || storedAuthor != currentAuthor) return false
    }

    val storedTenant =
      (response.getExtensionByUrl(DRAFT_OWNER_TENANT_EXTENSION_URL)?.value as? StringType)
        ?.value
        ?.trim()
        ?.takeIf { it.isNotBlank() }
    val currentTenant = tenantCode?.trim()?.takeIf { it.isNotBlank() }
    if (storedTenant != null && currentTenant != null && storedTenant != currentTenant) {
      return false
    }

    val storedSite =
      normalizeSiteUrl(
        (response.getExtensionByUrl(DRAFT_OWNER_SITE_EXTENSION_URL)?.value as? StringType)?.value,
      )
    val currentSite = normalizeSiteUrl(siteUrl)
    if (storedSite != null && currentSite != null && storedSite != currentSite) {
      return false
    }

    return true
  }

  /**
   * Returns `true` if any saved draft in SharedPreferences references [documentReferenceId], or
   * conservatively `true` when the bundle cannot be decoded so a corrupt bundle never causes a
   * referenced photo to be deleted.
   */
  fun isDocumentReferencedInAnyDraft(
    sharedPreferencesHelper: SharedPreferencesHelper,
    parser: IParser,
    documentReferenceId: String,
  ): Boolean {
    if (documentReferenceId.isBlank()) return false
    synchronized(this) {
      return when (val readResult = readDraftBundleChecked(sharedPreferencesHelper, parser)) {
        DraftBundleReadResult.Empty -> false
        is DraftBundleReadResult.Corrupt -> true
        is DraftBundleReadResult.Loaded -> {
          readResult.bundle.entry.orEmpty().any { entry ->
            val qr = entry.resource as? QuestionnaireResponse
            qr != null && responseReferencesDocument(qr, documentReferenceId)
          }
        }
      }
    }
  }

  fun responseReferencesDocument(
    response: QuestionnaireResponse,
    documentReferenceId: String,
  ): Boolean {
    if (documentReferenceId.isBlank()) return false
    fun itemsContainDoc(items: List<QuestionnaireResponse.QuestionnaireResponseItemComponent>): Boolean {
      items.forEach { item ->
        item.answer.forEach { answer ->
          val attachment = answer.value as? Attachment
          val urlId = attachment?.url?.let { extractDocId(it) }
          if (urlId == documentReferenceId) return true
          if (itemsContainDoc(answer.item)) return true
        }
        if (itemsContainDoc(item.item)) return true
      }
      return false
    }
    return itemsContainDoc(response.item)
  }

  private fun extractDocId(url: String): String? =
    DOCUMENT_REFERENCE_ID_REGEX.find(url)?.groupValues?.get(1)

  private fun normalizeSiteUrl(siteUrl: String?): String? =
    siteUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
}
