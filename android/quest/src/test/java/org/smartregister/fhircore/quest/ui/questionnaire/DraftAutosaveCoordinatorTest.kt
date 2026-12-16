package org.smartregister.fhircore.quest.ui.questionnaire

import java.util.Date
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.hl7.fhir.r4.model.Attachment
import org.hl7.fhir.r4.model.Meta
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.hl7.fhir.r4.model.Reference
import org.hl7.fhir.r4.model.StringType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.smartregister.fhircore.engine.util.DispatcherProvider
import org.smartregister.fhircore.quest.util.DRAFT_OWNER_SITE_EXTENSION_URL
import org.smartregister.fhircore.quest.util.DRAFT_OWNER_TENANT_EXTENSION_URL
import org.smartregister.fhircore.quest.util.SUSPICIOUS_NON_SUSPICIOUS_URL

@OptIn(ExperimentalCoroutinesApi::class)
class DraftAutosaveCoordinatorTest {

  private val testDispatcher = StandardTestDispatcher()
  private val dispatchers =
    object : DispatcherProvider {
      override fun io() = testDispatcher

      override fun main() = testDispatcher

      override fun default() = testDispatcher
    }

  private lateinit var scope: CoroutineScope

  @Before
  fun setUp() {
    DraftStorageGate.resetForTesting()
    scope = CoroutineScope(testDispatcher + SupervisorJob())
  }

  @After
  fun tearDown() {
    scope.cancel()
    DraftStorageGate.resetForTesting()
  }

  @Test
  fun unchangedSnapshotsSkipPersistenceAndAvoidTimestampChurn() =
    runTest(testDispatcher) {
      val writes = AtomicInteger(0)
      val coordinator =
        createCoordinator(
          persistBlock = { _, _, _ ->
            writes.incrementAndGet()
            DraftPersistOutcome.SAVED
          },
        )
      coordinator.configureSession(session("draft-1"), openedFromExistingDraft = false)
      coordinator.captureBaseline(response(givenName = null))

      val edited = response(givenName = "Asha")
      coordinator.enqueue(edited)
      advanceUntilIdle()
      assertEquals(1, writes.get())

      // Repeated ticks with identical answers must not write again.
      coordinator.enqueue(response(givenName = "Asha").apply { meta.lastUpdated = Date(12345L) })
      coordinator.enqueue(response(givenName = "Asha").apply { meta.lastUpdated = Date(99999L) })
      advanceUntilIdle()
      assertEquals(1, writes.get())
    }

  @Test
  fun rapidEditsDuringInFlightWriteCoalesceToSingleLatestFollowUpWrite() =
    runTest(testDispatcher) {
      val persistedNames = mutableListOf<String>()
      val firstWriteGate = CompletableDeferred<Unit>()
      val coordinator =
        createCoordinator(
          persistBlock = { qr, _, _ ->
            if (persistedNames.isEmpty()) {
              firstWriteGate.await()
            }
            persistedNames.add(extractGivenName(qr).orEmpty())
            DraftPersistOutcome.SAVED
          },
        )
      coordinator.configureSession(session("draft-coalesce"), openedFromExistingDraft = false)

      coordinator.enqueue(response("First"))
      runCurrent()

      // While first write is suspended inside the gate, enqueue 3 rapid edits.
      coordinator.enqueue(response("Second"))
      coordinator.enqueue(response("Third"))
      coordinator.enqueue(response("Fourth"))
      runCurrent()

      firstWriteGate.complete(Unit)
      advanceUntilIdle()

      assertEquals(listOf("First", "Fourth"), persistedNames)
      assertTrue(coordinator.status.value is DraftAutosaveStatus.Saved)
    }

  @Test
  fun failedWriteKeepsSnapshotDirtyAndRetriesWithCappedVirtualTimeBackoff() =
    runTest(testDispatcher) {
      val attempts = AtomicInteger(0)
      val coordinator =
        createCoordinator(
          retryBackoffMs = listOf(1_000L, 2_000L),
          persistBlock = { _, _, _ ->
            if (attempts.incrementAndGet() < 3) DraftPersistOutcome.FAILED
            else DraftPersistOutcome.SAVED
          },
        )
      coordinator.configureSession(session("draft-retry"), openedFromExistingDraft = false)

      coordinator.enqueue(response("Asha"))
      runCurrent()
      assertEquals(1, attempts.get())
      assertTrue(coordinator.status.value is DraftAutosaveStatus.Failed)

      // First backoff: 1000ms -> attempt 2 fails
      advanceTimeBy(1_001L)
      runCurrent()
      assertEquals(2, attempts.get())
      assertTrue(coordinator.status.value is DraftAutosaveStatus.Failed)

      // Second backoff: 2000ms -> attempt 3 succeeds
      advanceTimeBy(2_001L)
      runCurrent()
      assertEquals(3, attempts.get())
      assertTrue(coordinator.status.value is DraftAutosaveStatus.Saved)
    }

  @Test
  fun photoAcknowledgementWaiterNeverResolvesPositiveWhenSupersededWithoutPhoto() =
    runTest(testDispatcher) {
      val writeGate = CompletableDeferred<Unit>()
      var callCount = 0
      val coordinator =
        createCoordinator(
          persistBlock = { _, _, _ ->
            callCount += 1
            if (callCount == 1) writeGate.await()
            DraftPersistOutcome.SAVED
          },
        )
      coordinator.configureSession(session("draft-photo-ack"), openedFromExistingDraft = false)

      val withPhoto = responseWithAttachment("Asha", "DocumentReference/doc-1/\$binary-access-read")
      val withoutPhoto = response("Asha")

      val waiterDeferred =
        async {
          coordinator.flushAndWait(
            response = withPhoto,
            verifier = { qr -> extractAttachmentUrl(qr)?.contains("doc-1") == true },
            forceCheckDisk = true,
          )
        }
      runCurrent()

      // Before commit finishes, an enqueue without the photo arrives? Since flushAndWait started
      // write #1, write #1 still runs with `withPhoto` unless superseded BEFORE start; test the
      // pre-start replacement case by blocking write #0 first!
      writeGate.complete(Unit)
      assertEquals(DraftPersistOutcome.SAVED, waiterDeferred.await().outcome)

      // Now test replacement while another write is in-flight:
      val blockerGate = CompletableDeferred<Unit>()
      var step = 0
      val coordinator2 =
        createCoordinator(
          persistBlock = { _, _, _ ->
            step += 1
            if (step == 1) blockerGate.await()
            DraftPersistOutcome.SAVED
          },
        )
      coordinator2.configureSession(session("draft-photo-ack-2"), openedFromExistingDraft = false)

      coordinator2.enqueue(response("Initial"))
      runCurrent()

      val ackWithPhoto =
        async {
          coordinator2.flushAndWait(
            response = withPhoto,
            verifier = { qr -> extractAttachmentUrl(qr)?.contains("doc-1") == true },
            forceCheckDisk = true,
          )
        }
      runCurrent()
      // Enqueue a snapshot that removes the photo before the pending write even starts!
      coordinator2.enqueue(withoutPhoto)
      blockerGate.complete(Unit)
      advanceUntilIdle()

      val ackResult = ackWithPhoto.await()
      assertEquals(DraftPersistOutcome.SUPERSEDED, ackResult.outcome)
    }

  @Test
  fun overlappingSessionTokenSupersedesOlderWriterInsideGate() =
    runTest(testDispatcher) {
      val writes = mutableListOf<String>()
      val coordinator1 =
        createCoordinator(
          persistBlock = { qr, _, _ ->
            writes.add("c1:${extractGivenName(qr)}")
            DraftPersistOutcome.SAVED
          },
        )
      val coordinator2 =
        createCoordinator(
          persistBlock = { qr, _, _ ->
            writes.add("c2:${extractGivenName(qr)}")
            DraftPersistOutcome.SAVED
          },
        )

      coordinator1.configureSession(session("draft-shared", token = "tok-1"), openedFromExistingDraft = false)
      // Opening a new session on the same draft ID invalidates tok-1.
      coordinator2.configureSession(session("draft-shared", token = "tok-2"), openedFromExistingDraft = false)

      val res1 = coordinator1.flushAndWait(response("FromOld"), forceCheckDisk = true)
      val res2 = coordinator2.flushAndWait(response("FromNew"), forceCheckDisk = true)

      assertEquals(DraftPersistOutcome.SUPERSEDED, res1.outcome)
      assertEquals(DraftPersistOutcome.SAVED, res2.outcome)
      assertEquals(listOf("c2:FromNew"), writes)
    }

  @Test
  fun freezeAndDrainDropsQueuedOrdinaryWritesAndAwaitsInFlightWrite() =
    runTest(testDispatcher) {
      val gate = CompletableDeferred<Unit>()
      val persisted = mutableListOf<String>()
      val coordinator =
        createCoordinator(
          persistBlock = { qr, _, _ ->
            if (persisted.isEmpty()) gate.await()
            persisted.add(extractGivenName(qr).orEmpty())
            DraftPersistOutcome.SAVED
          },
        )
      coordinator.configureSession(session("draft-submit"), openedFromExistingDraft = false)

      coordinator.enqueue(response("InFlight"))
      runCurrent()
      coordinator.enqueue(response("QueuedOrdinary"))

      val drainJob = async { coordinator.freezeAndDrainForSubmission() }
      runCurrent()
      assertFalse(drainJob.isCompleted)

      gate.complete(Unit)
      drainJob.await()
      assertEquals(listOf("InFlight"), persisted)
      assertEquals(-1L, coordinator.enqueue(response("AfterFreeze")))
    }

  @Test
  fun userSwitchInvalidationBlocksSubsequentCoordinatorWrites() =
    runTest(testDispatcher) {
      val writes = AtomicInteger(0)
      val coordinator =
        createCoordinator(
          persistBlock = { _, _, _ ->
            writes.incrementAndGet()
            DraftPersistOutcome.SAVED
          },
        )
      coordinator.configureSession(session("draft-switch"), openedFromExistingDraft = false)
      DraftStorageGate.invalidateAllSessions()

      val result = coordinator.flushAndWait(response("Asha"), forceCheckDisk = true)
      assertEquals(DraftPersistOutcome.SUPERSEDED, result.outcome)
      assertEquals(0, writes.get())
    }

  @Test
  fun fingerprintIgnoresSaveMetadataAndTracksNestedRepeatsOrderAttachmentsAndExtensions() {
    val base =
      responseWithAttachment("Asha", "DocumentReference/doc-1/\$binary-access-read").apply {
        id = "id-1"
        status = QuestionnaireResponse.QuestionnaireResponseStatus.INPROGRESS
        meta = Meta().apply { lastUpdated = Date(1000L) }
        author = Reference("Practitioner/p1")
        addExtension(DRAFT_OWNER_TENANT_EXTENSION_URL, StringType("t1"))
        addExtension(DRAFT_OWNER_SITE_EXTENSION_URL, StringType("https://site.a"))
        addItem(
          QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
            linkId = QuestionnaireViewModel.AA_REFERENCE_ID_LINK_ID
            addAnswer(
              QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
                value = StringType("12345678")
              },
            )
          },
        )
      }

    val sameContentDifferentMeta =
      responseWithAttachment("Asha", "DocumentReference/doc-1/\$binary-access-read").apply {
        id = "id-2"
        status = QuestionnaireResponse.QuestionnaireResponseStatus.COMPLETED
        meta = Meta().apply { lastUpdated = Date(99999L) }
        author = Reference("Practitioner/p2")
        addExtension(DRAFT_OWNER_TENANT_EXTENSION_URL, StringType("t2"))
      }

    assertEquals(
      DraftResponseFingerprint.compute(base),
      DraftResponseFingerprint.compute(sameContentDifferentMeta),
    )

    val changedUrl = responseWithAttachment("Asha", "DocumentReference/doc-2/\$binary-access-read")
    assertNotEquals(DraftResponseFingerprint.compute(base), DraftResponseFingerprint.compute(changedUrl))

    val changedAiExt =
      responseWithAttachment("Asha", "DocumentReference/doc-1/\$binary-access-read").apply {
        item.last().answer.first().addExtension(SUSPICIOUS_NON_SUSPICIOUS_URL, StringType("suspicious"))
      }
    assertNotEquals(DraftResponseFingerprint.compute(base), DraftResponseFingerprint.compute(changedAiExt))

    val multiA =
      QuestionnaireResponse().apply {
        addItem(
          QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
            linkId = "habit"
            addAnswer(QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply { value = StringType("a") })
            addAnswer(QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply { value = StringType("b") })
          },
        )
      }
    val multiB =
      QuestionnaireResponse().apply {
        addItem(
          QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
            linkId = "habit"
            addAnswer(QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply { value = StringType("b") })
            addAnswer(QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply { value = StringType("a") })
          },
        )
      }
    assertNotEquals(DraftResponseFingerprint.compute(multiA), DraftResponseFingerprint.compute(multiB))
  }

  private fun createCoordinator(
    retryBackoffMs: List<Long> = listOf(1_000L, 2_000L),
    persistBlock: suspend (QuestionnaireResponse, DraftSessionContext, Boolean) -> DraftPersistOutcome,
  ) =
    DraftAutosaveCoordinator(
      scope = scope,
      dispatcherProvider = dispatchers,
      isEligibleNow = { true },
      evaluateWorthiness = { qr, fp, baseline, persisted, _ ->
        when {
          baseline != null && fp == baseline ->
            if (persisted) DraftWorthiness.DELETE_EMPTY else DraftWorthiness.SKIP
          extractGivenName(qr).isNullOrBlank() && extractAttachmentUrl(qr).isNullOrBlank() ->
            if (persisted) DraftWorthiness.DELETE_EMPTY else DraftWorthiness.SKIP
          else -> DraftWorthiness.SAVE
        }
      },
      persistBlock = persistBlock,
      retryBackoffMs = retryBackoffMs,
    )

  private fun session(draftId: String, token: String = "tok-$draftId") =
    DraftSessionContext(
      draftLogicalId = draftId,
      questionnaireId = "q-reg",
      practitionerUserId = "prac-1",
      tenantCode = "t1",
      siteUrl = "https://example.org/fhir",
      sessionToken = token,
    )

  private fun response(givenName: String?) =
    QuestionnaireResponse().apply {
      addItem(
        QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
          linkId = QuestionnaireViewModel.PATIENT_GIVEN_NAME_LINK_ID
          if (givenName != null) {
            addAnswer(
              QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
                value = StringType(givenName)
              },
            )
          }
        },
      )
    }

  private fun responseWithAttachment(givenName: String?, attachmentUrl: String) =
    response(givenName).apply {
      addItem(
        QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
          linkId = "patient-screening-image-1"
          addAnswer(
            QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
              value =
                Attachment().apply {
                  url = attachmentUrl
                  title = "IMG_1.jpeg"
                  contentType = "image/jpeg"
                }
            },
          )
        },
      )
    }

  private fun extractGivenName(qr: QuestionnaireResponse): String? =
    qr.item
      .firstOrNull { it.linkId == QuestionnaireViewModel.PATIENT_GIVEN_NAME_LINK_ID }
      ?.answer
      ?.firstOrNull()
      ?.value
      ?.primitiveValue()

  private fun extractAttachmentUrl(qr: QuestionnaireResponse): String? =
    qr.item
      .firstOrNull { it.linkId == "patient-screening-image-1" }
      ?.answer
      ?.firstOrNull()
      ?.valueAttachment
      ?.url
}
