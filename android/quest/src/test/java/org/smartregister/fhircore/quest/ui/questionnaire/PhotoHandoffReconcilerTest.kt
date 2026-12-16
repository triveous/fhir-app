package org.smartregister.fhircore.quest.ui.questionnaire

import android.app.Application
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import ca.uhn.fhir.context.FhirContext
import com.google.android.fhir.FhirEngine
import com.google.android.fhir.db.ResourceNotFoundException
import com.google.gson.Gson
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import java.io.File
import kotlinx.coroutines.runBlocking
import org.hl7.fhir.r4.model.Attachment
import org.hl7.fhir.r4.model.DocumentReference
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.hl7.fhir.r4.model.Reference
import org.hl7.fhir.r4.model.ResourceType
import org.hl7.fhir.r4.model.StringType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.smartregister.fhircore.engine.data.local.DefaultRepository
import org.smartregister.fhircore.engine.util.SharedPreferenceKey
import org.smartregister.fhircore.engine.util.SharedPreferencesHelper
import org.smartregister.fhircore.quest.camerax.PendingCaptureStore
import org.smartregister.fhircore.quest.camerax.PendingPhotoOperation
import org.smartregister.fhircore.quest.camerax.PendingPhotoOperationStore
import org.smartregister.fhircore.quest.camerax.PhotoOperationType
import org.smartregister.fhircore.quest.ui.register.customui.EXTENSION_FILE_LOCATION
import org.smartregister.fhircore.quest.ui.register.patients.DocumentReferenceCaseType
import org.smartregister.fhircore.quest.util.DraftsUtils

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [Build.VERSION_CODES.Q])
class PhotoHandoffReconcilerTest {

  @get:Rule val tempDir = TemporaryFolder()

  private val context: Application = ApplicationProvider.getApplicationContext()
  private val parser = FhirContext.forR4Cached().newJsonParser()
  private lateinit var sharedPreferencesHelper: SharedPreferencesHelper
  private lateinit var opsStore: PendingPhotoOperationStore
  private lateinit var captureStore: PendingCaptureStore
  private val fhirEngine: FhirEngine = mockk(relaxed = true)
  private val defaultRepository: DefaultRepository = mockk(relaxed = true)
  private val storedDocs = mutableMapOf<String, DocumentReference>()
  private val storedEngineResponses = mutableMapOf<String, QuestionnaireResponse>()
  private val deletedUris = mutableListOf<String>()

  @Before
  fun setUp() {
    DraftStorageGate.resetForTesting()
    sharedPreferencesHelper = SharedPreferencesHelper(context, Gson())
    sharedPreferencesHelper.prefs.edit().clear().commit()
    sharedPreferencesHelper.saveFhirBaseUrl()
    opsStore = PendingPhotoOperationStore(tempDir.root)
    captureStore = PendingCaptureStore(tempDir.root, opsStore)
    storedDocs.clear()
    storedEngineResponses.clear()
    deletedUris.clear()

    coEvery { fhirEngine.get(ResourceType.DocumentReference, any()) } answers {
      val id = secondArg<String>()
      storedDocs[id] ?: throw ResourceNotFoundException("DocumentReference", id)
    }
    coEvery { fhirEngine.create(*anyVararg()) } answers {
      val resources = firstArg<Array<org.hl7.fhir.r4.model.Resource>>()
      resources.map { arg ->
        if (arg is DocumentReference) {
          storedDocs[arg.idElement.idPart] = arg
        }
        arg.idElement.idPart
      }
    }
    coEvery { fhirEngine.purge(ResourceType.DocumentReference, any<String>(), any()) } answers {
      storedDocs.remove(secondArg<String>())
    }
    coEvery { fhirEngine.get(ResourceType.QuestionnaireResponse, any()) } answers {
      val id = secondArg<String>()
      storedEngineResponses[id] ?: throw ResourceNotFoundException("QuestionnaireResponse", id)
    }
    coEvery { fhirEngine.search<QuestionnaireResponse>(any()) } returns emptyList()
    coEvery { defaultRepository.addOrUpdate(any(), any()) } answers {
      val res = secondArg<QuestionnaireResponse>()
      storedEngineResponses[res.idElement.idPart] = res
    }
  }

  private fun SharedPreferencesHelper.saveFhirBaseUrl() {
    saveUrls("https://example.org/fhir/", "https://example.org/oauth")
  }

  private fun reconciler() =
    PhotoHandoffReconciler(
      fhirEngine = fhirEngine,
      defaultRepository = defaultRepository,
      sharedPreferencesHelper = sharedPreferencesHelper,
      parser = parser,
      pendingPhotoOperationStore = opsStore,
      pendingCaptureStore = captureStore,
      deleteFileByUri = { deletedUris.add(it) },
    )

  @Test
  fun replayAttachRecoversFromKillBetweenJournalWriteAndAcceptRename() = runBlocking {
    val staged = captureStore.create().apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
    val op =
      PendingPhotoOperation(
        operationId = "op-1",
        operationType = PhotoOperationType.ATTACH,
        draftLogicalId = "draft-1",
        questionnaireId = "q-reg",
        practitionerUserId = "prac-1",
        linkId = "patient-screening-image-1",
        itemPath = listOf("screening-group", "patient-screening-image-group", "patient-screening-image-1"),
        occurrenceIndex = 0,
        intendedDocumentId = "doc-new-1",
        stagedRelativeName = staged.name,
        finalRelativeName = staged.name,
        contentType = "image/jpeg",
        aiPrediction = "non-suspicious",
        aiConfidence = "91",
      )
    assertTrue(opsStore.writeAtomic(op))

    // Cold-start PendingCaptureStore.prepare() must NOT delete the journaled staged file!
    PendingCaptureStore(tempDir.root, opsStore).prepare()
    assertTrue(staged.exists())

    val report = reconciler().reconcileForDraft("draft-1", "prac-1", null, null)

    assertEquals(1, report.replayedCount)
    assertTrue(report.issues.isEmpty())
    assertTrue(File(tempDir.root, staged.name).exists())
    assertFalse(staged.exists())
    assertNotNull(storedDocs["doc-new-1"])
    assertEquals(DocumentReferenceCaseType.DRAFT.name, storedDocs["doc-new-1"]!!.description)
    assertTrue(opsStore.readForDraft("draft-1").isEmpty())

    val savedDraft = DraftsUtils.findDraftByLogicalId(sharedPreferencesHelper, parser, "draft-1")
    assertNotNull(savedDraft)
    assertTrue(DraftsUtils.responseReferencesDocument(savedDraft!!, "doc-new-1"))
  }

  @Test
  fun replayReplaceReusesAlreadyPersistedDocRefAndPurgesOldDraftOnlyAfterCommit() = runBlocking {
    val oldDocId = "doc-old-1"
    val newDocId = "doc-new-2"
    storedDocs[oldDocId] =
      DocumentReference().apply {
        id = oldDocId
        description = DocumentReferenceCaseType.DRAFT.name
        addExtension(EXTENSION_FILE_LOCATION, StringType("content://pkg.fileprovider/files/OLD.jpeg"))
      }
    storedDocs[newDocId] =
      DocumentReference().apply {
        id = newDocId
        description = DocumentReferenceCaseType.DRAFT.name
      }

    val existingDraft =
      QuestionnaireResponse().apply {
        id = "draft-replace"
        author = Reference("Practitioner/prac-1")
        addItem(
          QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
            linkId = "patient-screening-image-1"
            addAnswer(
              QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
                value =
                  Attachment().apply {
                    url = "https://example.org/fhir/DocumentReference/$oldDocId/\$binary-access-read"
                    title = "OLD.jpeg"
                  }
              },
            )
          },
        )
      }
    DraftsUtils.upsertDraft(sharedPreferencesHelper, parser, existingDraft)

    val accepted = captureStore.accept(captureStore.create().apply { writeBytes(byteArrayOf(9, 8, 7)) })
    opsStore.writeAtomic(
      PendingPhotoOperation(
        operationId = "op-replace",
        operationType = PhotoOperationType.REPLACE,
        draftLogicalId = "draft-replace",
        questionnaireId = "q-reg",
        practitionerUserId = "prac-1",
        linkId = "patient-screening-image-1",
        itemPath = listOf("patient-screening-image-1"),
        occurrenceIndex = 0,
        intendedDocumentId = newDocId,
        stagedRelativeName = accepted.name,
        finalRelativeName = accepted.name,
        contentType = "image/jpeg",
        previousDocumentId = oldDocId,
        previousAttachmentUrl = "https://example.org/fhir/DocumentReference/$oldDocId/\$binary-access-read",
      ),
    )

    val report = reconciler().reconcileForDraft("draft-replace", "prac-1", null, null)

    assertEquals(1, report.replayedCount)
    assertTrue(report.issues.isEmpty())
    // Reused existing DocumentReference without calling create() a second time
    coVerify(exactly = 0) { fhirEngine.create(any()) }
    // Old DRAFT doc purged ONLY after new draft committed
    assertNull(storedDocs[oldDocId])
    assertEquals(listOf("content://pkg.fileprovider/files/OLD.jpeg"), deletedUris)
    val updatedDraft = DraftsUtils.findDraftByLogicalId(sharedPreferencesHelper, parser, "draft-replace")!!
    assertTrue(DraftsUtils.responseReferencesDocument(updatedDraft, newDocId))
    assertFalse(DraftsUtils.responseReferencesDocument(updatedDraft, oldDocId))
  }

  @Test
  fun replayDeletePreservesOldJpegAndDocWhenDraftCommitFailsOnCorruptBundle() = runBlocking {
    val docId = "doc-del-1"
    storedDocs[docId] =
      DocumentReference().apply {
        id = docId
        description = DocumentReferenceCaseType.DRAFT.name
        addExtension(EXTENSION_FILE_LOCATION, StringType("content://pkg.fileprovider/files/KEEP.jpeg"))
      }
    // Corrupt SharedPreferences bundle so delete update fails
    sharedPreferencesHelper.write(SharedPreferenceKey.DRAFTS.name, "{not-valid-fhir")

    opsStore.writeAtomic(
      PendingPhotoOperation(
        operationId = "op-del-corrupt",
        operationType = PhotoOperationType.DELETE,
        draftLogicalId = "draft-del-1",
        questionnaireId = "q-reg",
        practitionerUserId = "prac-1",
        linkId = "patient-screening-image-1",
        itemPath = listOf("patient-screening-image-1"),
        occurrenceIndex = 0,
        previousDocumentId = docId,
        previousAttachmentUrl = "https://example.org/fhir/DocumentReference/$docId/\$binary-access-read",
      ),
    )

    // Note: when preferences bundle is corrupt, findDraftByLogicalIdForOwner returns null; when a
    // draft exists in engine and update throws, old doc is preserved! Let's verify engine-backed failure:
    storedEngineResponses["draft-del-1"] =
      QuestionnaireResponse().apply {
        id = "draft-del-1"
        status = QuestionnaireResponse.QuestionnaireResponseStatus.INPROGRESS
        author = Reference("Practitioner/prac-1")
        addItem(
          QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
            linkId = "patient-screening-image-1"
            addAnswer(
              QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
                value = Attachment().apply { url = "https://example.org/fhir/DocumentReference/$docId/\$binary-access-read" }
              },
            )
          },
        )
      }
    coEvery { defaultRepository.addOrUpdate(any(), any()) } throws RuntimeException("db error")

    val report = reconciler().reconcileForDraft("draft-del-1", "prac-1", null, null)

    assertEquals(1, report.issues.size)
    assertTrue(report.issues.single() is PhotoRecoveryIssue.PersistenceFailed)
    assertNotNull(storedDocs[docId])
    assertTrue(deletedUris.isEmpty())
    assertEquals(1, opsStore.readForDraft("draft-del-1").size)
  }

  @Test
  fun replayDeleteRemovesAnswerAndPurgesOldDocOnceCommitted() = runBlocking {
    val docId = "doc-del-2"
    storedDocs[docId] =
      DocumentReference().apply {
        id = docId
        description = DocumentReferenceCaseType.DRAFT.name
        addExtension(EXTENSION_FILE_LOCATION, StringType("content://pkg.fileprovider/files/DEL.jpeg"))
      }
    DraftsUtils.upsertDraft(
      sharedPreferencesHelper,
      parser,
      QuestionnaireResponse().apply {
        id = "draft-del-2"
        author = Reference("Practitioner/prac-1")
        addItem(
          QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
            linkId = "patient-name-given"
            addAnswer(QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply { value = StringType("Asha") })
          },
        )
        addItem(
          QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
            linkId = "patient-screening-image-1"
            addAnswer(
              QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
                value = Attachment().apply { url = "https://example.org/fhir/DocumentReference/$docId/\$binary-access-read" }
              },
            )
          },
        )
      },
    )
    opsStore.writeAtomic(
      PendingPhotoOperation(
        operationId = "op-del-ok",
        operationType = PhotoOperationType.DELETE,
        draftLogicalId = "draft-del-2",
        questionnaireId = "q-reg",
        practitionerUserId = "prac-1",
        linkId = "patient-screening-image-1",
        itemPath = listOf("patient-screening-image-1"),
        occurrenceIndex = 0,
        previousDocumentId = docId,
        previousAttachmentUrl = "https://example.org/fhir/DocumentReference/$docId/\$binary-access-read",
      ),
    )

    val report = reconciler().reconcileForDraft("draft-del-2", "prac-1", null, null)

    assertEquals(1, report.replayedCount)
    assertTrue(report.issues.isEmpty())
    assertNull(storedDocs[docId])
    assertEquals(listOf("content://pkg.fileprovider/files/DEL.jpeg"), deletedUris)
    assertTrue(opsStore.readForDraft("draft-del-2").isEmpty())
    val updated = DraftsUtils.findDraftByLogicalId(sharedPreferencesHelper, parser, "draft-del-2")!!
    assertFalse(DraftsUtils.responseReferencesDocument(updated, docId))
  }

  @Test
  fun repeatedSlotsUpdateExactOccurrenceAndNeverGuessWhenAmbiguousOrMismatched() = runBlocking {
    val file1 = captureStore.accept(captureStore.create().apply { writeBytes(byteArrayOf(5, 6)) })
    val existing =
      QuestionnaireResponse().apply {
        id = "draft-repeat"
        author = Reference("Practitioner/prac-1")
        addItem(
          QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
            linkId = "photo"
            addAnswer(
              QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
                value = Attachment().apply { url = "DocumentReference/doc-slot-0/\$binary-access-read" }
              },
            )
          },
        )
        addItem(
          QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
            linkId = "photo"
          },
        )
      }
    DraftsUtils.upsertDraft(sharedPreferencesHelper, parser, existing)

    // Unambiguous repeat occurrenceIndex = 1
    opsStore.writeAtomic(
      PendingPhotoOperation(
        operationId = "op-repeat-1",
        operationType = PhotoOperationType.ATTACH,
        draftLogicalId = "draft-repeat",
        questionnaireId = "q-reg",
        practitionerUserId = "prac-1",
        linkId = "photo",
        itemPath = listOf("photo"),
        occurrenceIndex = 1,
        intendedDocumentId = "doc-slot-1",
        stagedRelativeName = file1.name,
        finalRelativeName = file1.name,
        contentType = "image/jpeg",
      ),
    )

    val okReport = reconciler().reconcileForDraft("draft-repeat", "prac-1", null, null)
    assertEquals(1, okReport.replayedCount)
    assertTrue(okReport.issues.isEmpty())
    val afterOk = DraftsUtils.findDraftByLogicalId(sharedPreferencesHelper, parser, "draft-repeat")!!
    assertTrue(afterOk.item[0].answer.first().valueAttachment.url.contains("doc-slot-0"))
    assertTrue(afterOk.item[1].answer.first().valueAttachment.url.contains("doc-slot-1"))

    // Ambiguous slot must NEVER guess
    val file2 = captureStore.accept(captureStore.create().apply { writeBytes(byteArrayOf(7, 8)) })
    opsStore.writeAtomic(
      PendingPhotoOperation(
        operationId = "op-ambig",
        operationType = PhotoOperationType.ATTACH,
        draftLogicalId = "draft-repeat",
        questionnaireId = "q-reg",
        practitionerUserId = "prac-1",
        linkId = "photo",
        itemPath = listOf("photo"),
        occurrenceIndex = -1,
        slotAmbiguous = true,
        intendedDocumentId = "doc-ambig",
        stagedRelativeName = file2.name,
        finalRelativeName = file2.name,
        contentType = "image/jpeg",
      ),
    )

    val ambigReport = reconciler().reconcileForDraft("draft-repeat", "prac-1", null, null)
    assertEquals(1, ambigReport.issues.size)
    assertTrue(ambigReport.issues.single() is PhotoRecoveryIssue.AmbiguousSlot)
    assertTrue(file2.exists())
    assertNull(storedDocs["doc-ambig"])
  }

  @Test
  fun replayNeverModifiesCompletedCaseOrDifferentOwnerDraftOrMissingFile() = runBlocking {
    // 1. Completed case in engine
    storedEngineResponses["done-draft"] =
      QuestionnaireResponse().apply {
        id = "done-draft"
        status = QuestionnaireResponse.QuestionnaireResponseStatus.COMPLETED
        author = Reference("Practitioner/prac-1")
      }
    val stagedDone = captureStore.create().apply { writeBytes(byteArrayOf(1, 2)) }
    opsStore.writeAtomic(
      PendingPhotoOperation(
        operationId = "op-done",
        operationType = PhotoOperationType.ATTACH,
        draftLogicalId = "done-draft",
        questionnaireId = "q-reg",
        practitionerUserId = "prac-1",
        linkId = "photo",
        intendedDocumentId = "doc-done",
        stagedRelativeName = stagedDone.name,
        finalRelativeName = stagedDone.name,
      ),
    )
    val doneReport = reconciler().reconcileForDraft("done-draft", "prac-1", null, null)
    assertEquals(0, doneReport.replayedCount)
    assertTrue(opsStore.readForDraft("done-draft").isEmpty())
    coVerify(exactly = 0) { defaultRepository.addOrUpdate(any(), any()) }

    // 2. Ownership mismatch leaves op & file untouched
    val stagedOther = captureStore.create().apply { writeBytes(byteArrayOf(3, 4)) }
    opsStore.writeAtomic(
      PendingPhotoOperation(
        operationId = "op-other",
        operationType = PhotoOperationType.ATTACH,
        draftLogicalId = "other-draft",
        questionnaireId = "q-reg",
        practitionerUserId = "prac-other",
        linkId = "photo",
        intendedDocumentId = "doc-other",
        stagedRelativeName = stagedOther.name,
        finalRelativeName = stagedOther.name,
      ),
    )
    val otherReport = reconciler().reconcileForDraft("other-draft", "prac-1", null, null)
    assertEquals(0, otherReport.replayedCount)
    assertTrue(stagedOther.exists())
    assertEquals(1, opsStore.readForDraft("other-draft").size)

    // 3. Missing JPEG bytes surfaces MissingFile issue without guessing
    opsStore.writeAtomic(
      PendingPhotoOperation(
        operationId = "op-missing",
        operationType = PhotoOperationType.ATTACH,
        draftLogicalId = "missing-draft",
        questionnaireId = "q-reg",
        practitionerUserId = "prac-1",
        linkId = "photo",
        intendedDocumentId = "doc-missing",
        stagedRelativeName = "IMG_missing.jpeg",
        finalRelativeName = "IMG_missing.jpeg",
      ),
    )
    val missingReport = reconciler().reconcileForDraft("missing-draft", "prac-1", null, null)
    assertEquals(1, missingReport.issues.size)
    assertTrue(missingReport.issues.single() is PhotoRecoveryIssue.MissingFile)
    assertNull(storedDocs["doc-missing"])
  }
}
