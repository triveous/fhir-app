/*
 * Copyright 2021-2026 Ona Systems, Inc
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.smartregister.fhircore.quest.ui.questionnaire

import androidx.annotation.VisibleForTesting
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.hl7.fhir.r4.model.Attachment
import org.hl7.fhir.r4.model.Base
import org.hl7.fhir.r4.model.Coding
import org.hl7.fhir.r4.model.Extension
import org.hl7.fhir.r4.model.PrimitiveType
import org.hl7.fhir.r4.model.Quantity
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.hl7.fhir.r4.model.Reference
import org.smartregister.fhircore.engine.util.DispatcherProvider
import org.smartregister.fhircore.engine.util.extension.extractLogicalIdUuid
import org.smartregister.fhircore.quest.util.DRAFT_OWNER_SITE_EXTENSION_URL
import org.smartregister.fhircore.quest.util.DRAFT_OWNER_TENANT_EXTENSION_URL

enum class DraftPersistOutcome {
  SAVED,
  UNCHANGED,
  INELIGIBLE,
  SUPERSEDED,
  FAILED,
}

enum class DraftWorthiness {
  SAVE,
  DELETE_EMPTY,
  SKIP,
}

sealed class DraftAutosaveStatus {
  object Idle : DraftAutosaveStatus()

  object Saving : DraftAutosaveStatus()

  data class Saved(val revision: Long) : DraftAutosaveStatus()

  data class Failed(val revision: Long, val canRetry: Boolean = true) : DraftAutosaveStatus()
}

data class DraftSaveResult(
  val outcome: DraftPersistOutcome,
  val revision: Long,
  val draftDeletedAsEmpty: Boolean = false,
)

data class DraftSessionContext(
  val draftLogicalId: String,
  val questionnaireId: String,
  val practitionerUserId: String,
  val tenantCode: String?,
  val siteUrl: String?,
  val sessionToken: String = UUID.randomUUID().toString(),
  val isEligible: Boolean = true,
) {
  val normalizedDraftId: String
    get() = draftLogicalId.extractLogicalIdUuid()
}

/**
 * Process-wide ordering gate for draft storage operations. Ensures at most one storage write,
 * finalization, or deletion runs for a given draft logical ID at a time, and invalidates stale
 * sessions when a draft is reopened, deleted, submitted, or when the user switches accounts.
 */
object DraftStorageGate {
  private val locks = ConcurrentHashMap<String, Mutex>()
  private val activeSessionTokens = ConcurrentHashMap<String, String>()
  private val globalEpoch = AtomicLong(0L)

  fun registerSession(draftLogicalId: String, sessionToken: String): Long {
    val key = draftLogicalId.extractLogicalIdUuid()
    if (key.isNotBlank()) {
      activeSessionTokens[key] = sessionToken
    }
    return globalEpoch.get()
  }

  fun invalidateDraft(draftLogicalId: String) {
    val key = draftLogicalId.extractLogicalIdUuid()
    if (key.isNotBlank()) {
      activeSessionTokens.remove(key)
    }
  }

  fun invalidateAllSessions() {
    globalEpoch.incrementAndGet()
    activeSessionTokens.clear()
  }

  fun currentEpoch(): Long = globalEpoch.get()

  fun isSessionActive(
    draftLogicalId: String,
    sessionToken: String,
    expectedEpoch: Long,
  ): Boolean {
    val key = draftLogicalId.extractLogicalIdUuid()
    if (key.isBlank()) return false
    return globalEpoch.get() == expectedEpoch && activeSessionTokens[key] == sessionToken
  }

  suspend fun <T> withDraftLock(draftLogicalId: String, block: suspend () -> T): T {
    val key = draftLogicalId.extractLogicalIdUuid().ifBlank { "__default__" }
    val mutex = locks.computeIfAbsent(key) { Mutex() }
    return mutex.withLock { block() }
  }

  @VisibleForTesting
  fun resetForTesting() {
    locks.clear()
    activeSessionTokens.clear()
    globalEpoch.set(0L)
  }
}

/**
 * Computes a deterministic SHA-256 fingerprint of a detached [QuestionnaireResponse], excluding
 * only save-generated metadata (`id`, `meta`, `author`, `authored`, `status`, internal draft
 * ownership extensions, and generated `aa-reference-id`). Never logs patient content or hashes.
 */
object DraftResponseFingerprint {
  private val IGNORED_ROOT_EXTENSIONS =
    setOf(DRAFT_OWNER_TENANT_EXTENSION_URL, DRAFT_OWNER_SITE_EXTENSION_URL)

  fun compute(response: QuestionnaireResponse): String {
    val digest = MessageDigest.getInstance("SHA-256")

    fun writeField(tag: String, value: String?) {
      digest.update(tag.toByteArray(Charsets.UTF_8))
      digest.update(':'.code.toByte())
      if (value != null) {
        digest.update(value.toByteArray(Charsets.UTF_8))
      }
      digest.update(';'.code.toByte())
    }

    fun writeBytesField(tag: String, value: ByteArray?) {
      digest.update(tag.toByteArray(Charsets.UTF_8))
      digest.update(':'.code.toByte())
      if (value != null) {
        digest.update(value)
      }
      digest.update(';'.code.toByte())
    }

    fun hashBase(tag: String, base: Base?) {
      if (base == null) {
        writeField(tag, null)
        return
      }
      when (base) {
        is Attachment -> {
          writeField("$tag.att.url", base.url)
          writeField("$tag.att.title", base.title)
          writeField("$tag.att.ct", base.contentType)
          writeField("$tag.att.size", if (base.hasSize()) base.size.toString() else null)
          writeBytesField("$tag.att.hash", if (base.hasHash()) base.hash else null)
          writeBytesField("$tag.att.data", if (base.hasData()) base.data else null)
          writeField("$tag.att.lang", base.language)
        }
        is Coding -> {
          writeField("$tag.coding.sys", base.system)
          writeField("$tag.coding.code", base.code)
          writeField("$tag.coding.disp", base.display)
        }
        is Reference -> {
          writeField("$tag.ref.ref", base.reference)
          writeField("$tag.ref.disp", base.display)
          writeField("$tag.ref.type", base.type)
        }
        is Quantity -> {
          writeField("$tag.qty.val", if (base.hasValue()) base.value.toPlainString() else null)
          writeField("$tag.qty.unit", base.unit)
          writeField("$tag.qty.sys", base.system)
          writeField("$tag.qty.code", base.code)
        }
        is PrimitiveType<*> -> {
          writeField("$tag.prim", base.asStringValue())
        }
        else -> {
          writeField("$tag.type", base.fhirType())
          base.children().forEach { property ->
            if (property.hasValues()) {
              property.values.forEachIndexed { idx, child ->
                hashBase("$tag.${property.name}[$idx]", child)
              }
            }
          }
        }
      }
    }

    fun hashExtensions(tag: String, extensions: List<Extension>, ignoredUrls: Set<String> = emptySet()) {
      val filtered = extensions.filterNot { it.url in ignoredUrls }
      writeField("$tag.extCount", filtered.size.toString())
      filtered.forEachIndexed { idx, ext ->
        writeField("$tag.ext[$idx].url", ext.url)
        hashBase("$tag.ext[$idx].val", ext.value)
        if (ext.hasExtension()) {
          hashExtensions("$tag.ext[$idx].nested", ext.extension)
        }
      }
    }

    fun hashItems(tag: String, items: List<QuestionnaireResponse.QuestionnaireResponseItemComponent>) {
      val visibleItems = items.filterNot { it.linkId == QuestionnaireViewModel.AA_REFERENCE_ID_LINK_ID }
      writeField("$tag.count", visibleItems.size.toString())
      visibleItems.forEachIndexed { idx, item ->
        val itemTag = "$tag[$idx]"
        writeField("$itemTag.linkId", item.linkId)
        writeField("$itemTag.text", item.text)
        writeField("$itemTag.def", item.definition)
        hashExtensions("$itemTag.ext", item.extension)
        hashExtensions("$itemTag.modExt", item.modifierExtension)
        writeField("$itemTag.ansCount", item.answer.size.toString())
        item.answer.forEachIndexed { aIdx, ans ->
          val ansTag = "$itemTag.ans[$aIdx]"
          hashExtensions("$ansTag.ext", ans.extension)
          hashExtensions("$ansTag.modExt", ans.modifierExtension)
          hashBase("$ansTag.val", ans.value)
          hashItems("$ansTag.items", ans.item)
        }
        hashItems("$itemTag.items", item.item)
      }
    }

    writeField("questionnaire", response.questionnaire)
    writeField("subject", response.subject?.reference)
    writeField("language", response.language)
    hashExtensions("rootExt", response.extension, IGNORED_ROOT_EXTENSIONS)
    hashExtensions("rootModExt", response.modifierExtension)
    hashItems("items", response.item)
    writeField("containedCount", response.contained.size.toString())
    response.contained.forEachIndexed { idx, res ->
      hashBase("contained[$idx]", res)
    }

    return digest.digest().joinToString(separator = "") { byte -> "%02x".format(byte) }
  }
}

/**
 * Coordinates serialized draft persistence for one active questionnaire session:
 * - At most one write runs at a time, ordered per draft logical ID via [DraftStorageGate].
 * - Rapid snapshots coalesce into the latest pending revision so a single follow-up write runs
 *   after an in-flight write completes.
 * - Fingerprinting avoids writing or churning `meta.lastUpdated` when nothing changed.
 * - Photo acknowledgement waiters resolve only when a committed revision satisfies their verifier.
 * - Failed writes keep the snapshot dirty and retry with capped backoff.
 *
 * Holds zero Activity or Fragment references.
 */
internal class DraftAutosaveCoordinator(
  private val scope: CoroutineScope,
  private val dispatcherProvider: DispatcherProvider,
  private val isEligibleNow: () -> Boolean,
  private val evaluateWorthiness: (
    response: QuestionnaireResponse,
    fingerprint: String,
    baselineFingerprint: String?,
    hasPersistedDraft: Boolean,
    openedFromExistingDraft: Boolean,
  ) -> DraftWorthiness,
  private val persistBlock: suspend (
    response: QuestionnaireResponse,
    session: DraftSessionContext,
    deleteEmptyDraft: Boolean,
  ) -> DraftPersistOutcome,
  private val retryBackoffMs: List<Long> = DEFAULT_RETRY_BACKOFF_MS,
  private val maxAutoRetries: Int = retryBackoffMs.size,
) {

  private data class AckWaiter(
    val minRevision: Long,
    val verifier: ((QuestionnaireResponse) -> Boolean)?,
    val deferred: CompletableDeferred<DraftSaveResult>,
  )

  private data class PendingWrite(
    val revision: Long,
    val response: QuestionnaireResponse,
    val forceDiskWrite: Boolean = false,
    val waiters: MutableList<AckWaiter> = mutableListOf(),
  )

  private val stateLock = Any()
  private val revisionCounter = AtomicLong(0L)
  private val _status = MutableStateFlow<DraftAutosaveStatus>(DraftAutosaveStatus.Idle)
  val status: StateFlow<DraftAutosaveStatus> = _status.asStateFlow()

  private var sessionContext: DraftSessionContext? = null
  private var sessionEpoch: Long = 0L
  private var openedFromExistingDraft: Boolean = false
  private var baselineFingerprint: String? = null
  private var lastCommittedFingerprint: String? = null
  private var hasPersistedDraft: Boolean = false
  private var hasSavedInSession: Boolean = false
  private var frozenForTerminal: Boolean = false

  private var latestPending: PendingWrite? = null
  private var inFlightWaiters: List<AckWaiter> = emptyList()
  private var inFlightRevision: Long = 0L
  private var writerJob: Job? = null
  private var retryDelayDeferred: CompletableDeferred<Unit>? = null
  private var retryCount: Int = 0

  fun configureSession(
    session: DraftSessionContext,
    openedFromExistingDraft: Boolean,
  ) {
    synchronized(stateLock) {
      this.sessionContext = session
      this.sessionEpoch = DraftStorageGate.registerSession(session.draftLogicalId, session.sessionToken)
      this.openedFromExistingDraft = openedFromExistingDraft
      this.frozenForTerminal = false
      if (openedFromExistingDraft) {
        this.hasPersistedDraft = true
      }
    }
  }

  fun currentSession(): DraftSessionContext? = synchronized(stateLock) { sessionContext }

  fun hasPersistedDraft(): Boolean = synchronized(stateLock) { hasPersistedDraft }

  fun hasSavedInSession(): Boolean = synchronized(stateLock) { hasSavedInSession }

  /**
   * Captures the initialized form's baseline fingerprint off the main thread. When reopening an
   * existing saved draft, seeds [lastCommittedFingerprint] so an unmodified reopen does not churn
   * disk or timestamps.
   */
  suspend fun captureBaseline(response: QuestionnaireResponse) {
    val detached = response.copy()
    val fingerprint =
      withContext(dispatcherProvider.default()) { DraftResponseFingerprint.compute(detached) }
    synchronized(stateLock) {
      if (openedFromExistingDraft) {
        if (lastCommittedFingerprint == null) {
          lastCommittedFingerprint = fingerprint
        }
        hasPersistedDraft = true
      } else if (baselineFingerprint == null) {
        baselineFingerprint = fingerprint
      }
    }
  }

  fun enqueue(response: QuestionnaireResponse): Long {
    val detached = response.copy()
    val rev =
      synchronized(stateLock) {
        val session = sessionContext
        if (frozenForTerminal || session == null || !session.isEligible || !isEligibleNow()) {
          return -1L
        }
        val nextRev = revisionCounter.incrementAndGet()
        val carriedWaiters = latestPending?.waiters ?: mutableListOf()
        retryCount = 0
        latestPending =
          PendingWrite(
            revision = nextRev,
            response = detached,
            forceDiskWrite = latestPending?.forceDiskWrite == true,
            waiters = carriedWaiters,
          )
        wakeOrStartWriterLocked()
        nextRev
      }
    return rev
  }

  /**
   * Flushes [response] (or any pending/in-flight snapshot when [response] is `null`) and suspends
   * until the write settles. When [verifier] is supplied, the waiter only reports [DraftPersistOutcome.SAVED]
   * or [DraftPersistOutcome.UNCHANGED] if the committed snapshot satisfies [verifier].
   */
  suspend fun flushAndWait(
    response: QuestionnaireResponse?,
    verifier: ((QuestionnaireResponse) -> Boolean)? = null,
    forceCheckDisk: Boolean = false,
    allowWhileFrozen: Boolean = false,
  ): DraftSaveResult {
    val deferred = CompletableDeferred<DraftSaveResult>()
    synchronized(stateLock) {
      val session = sessionContext
      if (session == null || (!allowWhileFrozen && frozenForTerminal) || !isEligibleNow()) {
        return DraftSaveResult(DraftPersistOutcome.INELIGIBLE, revisionCounter.get())
      }
      if (response != null) {
        val detached = response.copy()
        val nextRev = revisionCounter.incrementAndGet()
        val carriedWaiters = latestPending?.waiters ?: mutableListOf()
        retryCount = 0
        carriedWaiters.add(AckWaiter(minRevision = nextRev, verifier = verifier, deferred = deferred))
        latestPending =
          PendingWrite(
            revision = nextRev,
            response = detached,
            forceDiskWrite = forceCheckDisk || (latestPending?.forceDiskWrite == true),
            waiters = carriedWaiters,
          )
        wakeOrStartWriterLocked()
      } else {
        retryCount = 0
        val pending = latestPending
        if (pending != null) {
          pending.waiters.add(
            AckWaiter(minRevision = pending.revision, verifier = verifier, deferred = deferred),
          )
          wakeOrStartWriterLocked()
        } else if (writerJob?.isActive == true) {
          val activeRev = inFlightRevision.coerceAtLeast(revisionCounter.get())
          inFlightWaiters = inFlightWaiters + AckWaiter(activeRev, verifier, deferred)
        } else {
          val currentStatus = _status.value
          if (currentStatus is DraftAutosaveStatus.Failed) {
            return DraftSaveResult(DraftPersistOutcome.FAILED, currentStatus.revision)
          }
          return DraftSaveResult(DraftPersistOutcome.UNCHANGED, revisionCounter.get())
        }
      }
    }
    return deferred.await()
  }

  /**
   * Stops accepting ordinary autosave ticks and waits for any currently active write to finish
   * before submission proceeds.
   */
  suspend fun freezeAndDrainForSubmission() {
    val activeJob: Job?
    synchronized(stateLock) {
      frozenForTerminal = true
      val dropped = latestPending
      latestPending = null
      dropped?.waiters?.forEach { waiter ->
        waiter.deferred.complete(DraftSaveResult(DraftPersistOutcome.SUPERSEDED, dropped.revision))
      }
      retryDelayDeferred?.complete(Unit)
      activeJob = writerJob
    }
    activeJob?.join()
  }

  fun resumeAfterTerminalCancel() {
    synchronized(stateLock) {
      frozenForTerminal = false
    }
  }

  fun invalidateAndStop() {
    synchronized(stateLock) {
      frozenForTerminal = true
      sessionContext?.let { DraftStorageGate.invalidateDraft(it.draftLogicalId) }
      val dropped = latestPending
      latestPending = null
      dropped?.waiters?.forEach {
        it.deferred.complete(DraftSaveResult(DraftPersistOutcome.SUPERSEDED, dropped.revision))
      }
      retryDelayDeferred?.complete(Unit)
      writerJob?.cancel()
      writerJob = null
    }
  }

  private fun wakeOrStartWriterLocked() {
    retryDelayDeferred?.complete(Unit)
    if (writerJob?.isActive == true) return
    writerJob = scope.launch { runWriterLoop() }
  }

  private suspend fun runWriterLoop() {
    while (true) {
      val next: PendingWrite
      val session: DraftSessionContext
      val expectedEpoch: Long
      val currentBaseline: String?
      val currentCommitted: String?
      val currentlyPersisted: Boolean
      val openedExisting: Boolean

      synchronized(stateLock) {
        val pending = latestPending
        val activeSession = sessionContext
        if (pending == null || activeSession == null) {
          writerJob = null
          return
        }
        latestPending = null
        inFlightRevision = pending.revision
        inFlightWaiters = pending.waiters.toList()
        next = pending
        session = activeSession
        expectedEpoch = sessionEpoch
        currentBaseline = baselineFingerprint
        currentCommitted = lastCommittedFingerprint
        currentlyPersisted = hasPersistedDraft
        openedExisting = openedFromExistingDraft
      }

      var resultForWaiters: DraftSaveResult? = null
      var shouldRetryLatest = false

      try {
        val fingerprint =
          withContext(dispatcherProvider.default()) {
            DraftResponseFingerprint.compute(next.response)
          }

        val worthiness =
          evaluateWorthiness(
            next.response,
            fingerprint,
            currentBaseline,
            currentlyPersisted,
            openedExisting,
          )

        val unchangedInMemory =
          !next.forceDiskWrite &&
            currentCommitted != null &&
            fingerprint == currentCommitted &&
            worthiness != DraftWorthiness.DELETE_EMPTY

        if (unchangedInMemory) {
          resultForWaiters = DraftSaveResult(DraftPersistOutcome.UNCHANGED, next.revision)
        } else if (worthiness == DraftWorthiness.SKIP && !currentlyPersisted) {
          resultForWaiters = DraftSaveResult(DraftPersistOutcome.INELIGIBLE, next.revision)
        } else {
          val deleteEmpty = worthiness == DraftWorthiness.DELETE_EMPTY
          _status.value = DraftAutosaveStatus.Saving

          val persistOutcome =
            withContext(dispatcherProvider.io()) {
              DraftStorageGate.withDraftLock(session.draftLogicalId) {
                val supersededByNewer =
                  synchronized(stateLock) {
                    latestPending != null && next.waiters.isEmpty() && inFlightWaiters.isEmpty()
                  }
                val stillActive =
                  DraftStorageGate.isSessionActive(
                    session.draftLogicalId,
                    session.sessionToken,
                    expectedEpoch,
                  )
                when {
                  !stillActive -> DraftPersistOutcome.SUPERSEDED
                  !session.isEligible || !isEligibleNow() -> DraftPersistOutcome.INELIGIBLE
                  supersededByNewer -> DraftPersistOutcome.SUPERSEDED
                  else -> persistBlock(next.response, session, deleteEmpty)
                }
              }
            }

          when (persistOutcome) {
            DraftPersistOutcome.SAVED -> {
              synchronized(stateLock) {
                if (deleteEmpty) {
                  lastCommittedFingerprint = null
                  hasPersistedDraft = false
                } else {
                  lastCommittedFingerprint = fingerprint
                  hasPersistedDraft = true
                  hasSavedInSession = true
                }
                retryCount = 0
              }
              _status.value =
                if (deleteEmpty) DraftAutosaveStatus.Idle
                else DraftAutosaveStatus.Saved(next.revision)
              resultForWaiters =
                DraftSaveResult(
                  outcome = DraftPersistOutcome.SAVED,
                  revision = next.revision,
                  draftDeletedAsEmpty = deleteEmpty,
                )
            }
            DraftPersistOutcome.UNCHANGED -> {
              synchronized(stateLock) {
                lastCommittedFingerprint = fingerprint
                retryCount = 0
              }
              _status.value = DraftAutosaveStatus.Saved(next.revision)
              resultForWaiters = DraftSaveResult(DraftPersistOutcome.UNCHANGED, next.revision)
            }
            DraftPersistOutcome.INELIGIBLE -> {
              _status.value = DraftAutosaveStatus.Idle
              resultForWaiters = DraftSaveResult(DraftPersistOutcome.INELIGIBLE, next.revision)
            }
            DraftPersistOutcome.SUPERSEDED -> {
              resultForWaiters = DraftSaveResult(DraftPersistOutcome.SUPERSEDED, next.revision)
            }
            DraftPersistOutcome.FAILED -> {
              _status.value = DraftAutosaveStatus.Failed(next.revision)
              resultForWaiters = DraftSaveResult(DraftPersistOutcome.FAILED, next.revision)
              shouldRetryLatest = true
            }
          }
        }
      } catch (cancellation: CancellationException) {
        completeWaiters(
          synchronized(stateLock) {
            val all = (next.waiters + inFlightWaiters).distinctBy { it.deferred }
            inFlightWaiters = emptyList()
            all
          },
          next.response,
          DraftSaveResult(DraftPersistOutcome.SUPERSEDED, next.revision),
        )
        throw cancellation
      }

      val resolved = resultForWaiters
      val waitersToNotify =
        synchronized(stateLock) {
          val all = (next.waiters + inFlightWaiters).distinctBy { it.deferred }
          inFlightWaiters = emptyList()
          all
        }
      completeWaiters(waitersToNotify, next.response, resolved)

      if (shouldRetryLatest) {
        val backoffDelay =
          synchronized(stateLock) {
            if (
              frozenForTerminal ||
                !isEligibleNow() ||
                latestPending != null ||
                retryBackoffMs.isEmpty() ||
                retryCount >= maxAutoRetries
            ) {
              null
            } else {
              val idx = retryCount.coerceAtMost(retryBackoffMs.lastIndex)
              retryCount += 1
              // Re-queue the failed snapshot only if no newer snapshot arrived in the meantime.
              if (latestPending == null) {
                latestPending = PendingWrite(next.revision, next.response, forceDiskWrite = true)
              }
              retryBackoffMs[idx]
            }
          }
        if (backoffDelay != null) {
          val wakeup = CompletableDeferred<Unit>()
          synchronized(stateLock) { retryDelayDeferred = wakeup }
          val timerJob =
            scope.launch {
              delay(backoffDelay)
              wakeup.complete(Unit)
            }
          try {
            wakeup.await()
          } finally {
            timerJob.cancel()
            synchronized(stateLock) {
              if (retryDelayDeferred === wakeup) retryDelayDeferred = null
            }
          }
        }
      }
    }
  }

  private fun completeWaiters(
    waiters: List<AckWaiter>,
    committedSnapshot: QuestionnaireResponse,
    result: DraftSaveResult,
  ) {
    waiters.forEach { waiter ->
      if (waiter.deferred.isCompleted) return@forEach
      val finalResult =
        if (
          waiter.verifier != null &&
            (result.outcome == DraftPersistOutcome.SAVED ||
              result.outcome == DraftPersistOutcome.UNCHANGED)
        ) {
          if (waiter.verifier.invoke(committedSnapshot)) {
            result
          } else {
            DraftSaveResult(
              outcome = DraftPersistOutcome.SUPERSEDED,
              revision = result.revision,
              draftDeletedAsEmpty = result.draftDeletedAsEmpty,
            )
          }
        } else {
          result
        }
      waiter.deferred.complete(finalResult)
    }
  }

  companion object {
    val DEFAULT_RETRY_BACKOFF_MS = listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)
  }
}
