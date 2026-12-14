/*
 * Copyright 2021-2024 Ona Systems, Inc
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

package org.smartregister.fhircore.engine.sync

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OutOfQuotaPolicy
import com.google.android.fhir.FhirEngine
import com.google.android.fhir.sync.CurrentSyncJobStatus
import com.google.android.fhir.sync.PeriodicSyncConfiguration
import com.google.android.fhir.sync.PeriodicSyncJobStatus
import com.google.android.fhir.sync.RepeatInterval
import com.google.android.fhir.sync.Sync
import com.google.android.fhir.sync.SyncJobStatus
import com.google.android.fhir.sync.download.ResourceParamsBasedDownloadWorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.OffsetDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.smartregister.fhircore.engine.configuration.ConfigurationRegistry
import org.smartregister.fhircore.engine.util.DispatcherProvider
import org.smartregister.fhircore.engine.util.extension.isDeviceOnline
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * This class is used to trigger one time and periodic syncs. A new instance of this class is
 * created each time because a new instance of [ResourceParamsBasedDownloadWorkManager] is needed
 * everytime sync is triggered; this class SHOULD NOT be provided as a singleton. The
 * [SyncJobStatus] events are sent to the registered [OnSyncListener] maintained by the
 * [SyncListenerManager]
 */
class SyncBroadcaster
@Inject
constructor(
  val configurationRegistry: ConfigurationRegistry,
  val fhirEngine: FhirEngine,
  val syncListenerManager: SyncListenerManager,
  val dispatcherProvider: DispatcherProvider,
  @ApplicationContext val context: Context,
) {

  /**
   * Run one time sync. The [SyncJobStatus] will be broadcast to all the registered [OnSyncListener]
   * 's
   */
  suspend fun runOneTimeSync() {
    Timber.i("Running one time sync...")
    if (!shouldStartOneTimeSync("one time sync request")) return
    val requestedAt = OffsetDateTime.now()
    Sync.oneTimeSync<AppSyncWorker>(context).forwardOneTimeSyncStatusUntilFinished(requestedAt)
  }

  /**
   * Run one time sync. The [SyncJobStatus] will be broadcast to all the registered [OnSyncListener]
   * 's
   */
  suspend fun runOneTimeSync(expedited: OutOfQuotaPolicy? = null) {
    Timber.i("Running one time sync with expedited...")
    if (!shouldStartOneTimeSync("expedited one time sync request")) return
    val requestedAt = OffsetDateTime.now()
    Sync.oneTimeSync<AppSyncWorker>(context, expedited = expedited)
      .forwardOneTimeSyncStatusUntilFinished(requestedAt)
  }

  /**
   * Starts a one-time sync without tying it to the caller's lifetime and returns at once.
   *
   * Use this from a screen that is about to close (questionnaire submit, refer case). The sync
   * itself runs in WorkManager either way; what this changes is who forwards its status to the
   * registered [OnSyncListener]s. [runOneTimeSync] does that in the caller's coroutine, so a caller
   * that does not outlive the screen stops forwarding when the screen closes, and a caller that
   * does (a coroutine launched with its own Job) keeps the screen's references alive until the sync
   * finishes. Here the forwarding runs in a process-wide scope that holds nothing from the caller.
   */
  fun requestOneTimeSync() {
    processScope.launch(dispatcherProvider.main()) {
      try {
        runOneTimeSync()
      } catch (cancellation: CancellationException) {
        throw cancellation
      } catch (throwable: Throwable) {
        Timber.e(throwable, "Could not start one time sync")
      }
    }
  }

  /**
   * Whether a one-time sync is worth enqueuing right now.
   *
   * Unlike the periodic request — which carries a `NetworkType.CONNECTED` constraint, so
   * WorkManager simply holds it until the device is back online — the SDK builds the one-time
   * request with **no constraints** (`Sync.createOneTimeWorkRequest`). Enqueued on an offline
   * device it therefore runs straight away and fails its way through the whole worker: the metadata
   * sync, the feature-flag refresh, and a server lookup for every pending screening photo. Nothing
   * is gained (the records stay queued as local changes either way) and the run costs battery,
   * fills error tracking with failures that only mean "no signal", and skews the sync analytics.
   *
   * Skipping loses nothing: whatever was just saved travels on the next sync, and the periodic
   * worker is already scheduled with a connectivity constraint to run it once there is a network.
   */
  @VisibleForTesting
  internal fun shouldStartOneTimeSync(request: String): Boolean {
    if (AppSyncWorker.mutex.isLocked) {
      Timber.i("Sync already running; skipping $request")
      return false
    }
    if (!context.isDeviceOnline()) {
      Timber.i("Device is offline; skipping $request. It will sync on the next periodic run.")
      return false
    }
    return true
  }

  /**
   * Schedule periodic sync periodically as defined in the application config interval. The
   * [SyncJobStatus] will be broadcast to all the registered [OnSyncListener]'s
   */
  @OptIn(ExperimentalCoroutinesApi::class)
  suspend fun schedulePeriodicSync(interval: Long = 15) = coroutineScope {
    Timber.i("Scheduling periodic sync...")
    Sync.periodicSync<AppSyncWorker>(
      context = context,
      periodicSyncConfiguration =
      PeriodicSyncConfiguration(
        syncConstraints =
        Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
        repeat = RepeatInterval(interval = interval, timeUnit = TimeUnit.MINUTES),
      ),
    )
      .handlePeriodicSyncJobStatus(this)
  }

  private fun Flow<PeriodicSyncJobStatus>.handlePeriodicSyncJobStatus(
    coroutineScope: CoroutineScope,
  ) {
    this.onEach {
      syncListenerManager.onSyncListeners.forEach { onSyncListener ->
        onSyncListener.onSync(it.currentSyncJobStatus)
      }
    }
      // Throwable first: Timber.e(message, throwable) binds to e(String, vararg args), which treats
      // the throwable as a format argument and drops it when the message has no placeholder. That
      // left every periodic-sync failure reported as a bare string with no reason and no stack
      // trace, and stopped ReleaseTree routing it to error tracking as an exception.
      .catch { throwable -> Timber.e(throwable, "Encountered an error during periodic sync") }
      .shareIn(coroutineScope, SharingStarted.Eagerly, 1)
      .launchIn(coroutineScope)
  }

  /**
   * Forwards one-time sync statuses to the registered [OnSyncListener]s and returns once this
   * request's sync has finished.
   *
   * It used to collect through `shareIn(scope, SharingStarted.Eagerly)` inside `coroutineScope`,
   * and an eagerly shared flow never completes, so [runOneTimeSync] never returned. Every caller's
   * coroutine stayed alive for the rest of the session, together with everything it captured: after
   * a questionnaire submit that was the closed QuestionnaireActivity, one leaked screen per case.
   *
   * The SDK's flow can replay the previous run's terminal status before this request's work shows
   * up, so a terminal status ends the collection only once this run has been seen (Enqueued,
   * Running or Blocked) or when the status is stamped at or after [requestedAt]. A timeout ends it
   * if neither ever happens; the sync itself is unaffected, only the forwarding stops.
   */
  private suspend fun Flow<CurrentSyncJobStatus>.forwardOneTimeSyncStatusUntilFinished(
    requestedAt: OffsetDateTime,
  ) {
    withTimeoutOrNull(ONE_TIME_SYNC_STATUS_TIMEOUT_MS) {
      takeUntilOneTimeSyncFinished(requestedAt)
        .onEach { status ->
          syncListenerManager.onSyncListeners.forEach { onSyncListener ->
            onSyncListener.onSync(status)
          }
        }
        // Throwable first — see the periodic-sync note above.
        .catch { throwable -> Timber.e(throwable, "Encountered an error during one time sync") }
        .collect()
    }
      ?: Timber.w(
        "Stopped forwarding one time sync status after %d ms",
        ONE_TIME_SYNC_STATUS_TIMEOUT_MS,
      )
  }

  companion object {
    /** Upper bound on how long one request forwards status; a first full sync can take a while. */
    @VisibleForTesting internal const val ONE_TIME_SYNC_STATUS_TIMEOUT_MS = 60L * 60L * 1000L

    /** Outlives any screen; holds only the status-forwarding coroutines of [requestOneTimeSync]. */
    private val processScope = CoroutineScope(SupervisorJob())
  }
}

/**
 * Passes one-time sync statuses through and completes after the terminal status of the run that was
 * requested at [requestedAt] (that status included).
 *
 * A terminal status counts only once this run has been seen (Enqueued, Running or Blocked), or when
 * it is stamped at or after [requestedAt]: the SDK can first replay the previous run's terminal
 * status, which must not end the collection. Cancelled carries no timestamp, so it ends it only
 * after this run was seen.
 */
@VisibleForTesting
internal fun Flow<CurrentSyncJobStatus>.takeUntilOneTimeSyncFinished(
  requestedAt: OffsetDateTime,
): Flow<CurrentSyncJobStatus> = flow {
  var sawThisRun = false
  emitAll(
    this@takeUntilOneTimeSyncFinished.transformWhile { status ->
      emit(status)
      when (status) {
        is CurrentSyncJobStatus.Enqueued,
        is CurrentSyncJobStatus.Running,
        is CurrentSyncJobStatus.Blocked, -> {
          sawThisRun = true
          true
        }
        is CurrentSyncJobStatus.Succeeded ->
          !(sawThisRun || isAtOrAfter(status.timestamp, requestedAt))
        is CurrentSyncJobStatus.Failed ->
          !(sawThisRun || isAtOrAfter(status.timestamp, requestedAt))
        is CurrentSyncJobStatus.Cancelled -> !sawThisRun
      }
    },
  )
}

private fun isAtOrAfter(timestamp: OffsetDateTime, requestedAt: OffsetDateTime) =
  !timestamp.isBefore(requestedAt)
