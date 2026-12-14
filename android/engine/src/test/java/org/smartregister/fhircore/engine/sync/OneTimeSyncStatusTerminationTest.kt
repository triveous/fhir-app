/*
 * Copyright 2026 Indian Institute of Science (IISc)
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

import com.google.android.fhir.sync.CurrentSyncJobStatus
import com.google.android.fhir.sync.SyncJobStatus
import java.time.OffsetDateTime
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * [takeUntilOneTimeSyncFinished] decides when a one-time sync's status forwarding ends. Before it
 * existed the forwarding never ended, which kept every caller's coroutine (and a closed
 * QuestionnaireActivity) alive for the rest of the session.
 */
class OneTimeSyncStatusTerminationTest {

  private val requestedAt: OffsetDateTime = OffsetDateTime.now()
  private val before: OffsetDateTime = requestedAt.minusMinutes(10)
  private val after: OffsetDateTime = requestedAt.plusSeconds(5)
  private val running = CurrentSyncJobStatus.Running(SyncJobStatus.Started())

  @Test
  fun `ends after this run's success, not at the replayed previous one`() = runBlocking {
    val stale = CurrentSyncJobStatus.Succeeded(before)
    val done = CurrentSyncJobStatus.Succeeded(after)
    val extra = CurrentSyncJobStatus.Enqueued

    val seen =
      flowOf(stale, CurrentSyncJobStatus.Enqueued, running, done, extra)
        .takeUntilOneTimeSyncFinished(requestedAt)
        .toList()

    assertEquals(listOf(stale, CurrentSyncJobStatus.Enqueued, running, done), seen)
  }

  @Test
  fun `ends at a terminal status stamped after the request even if the run was never seen`() =
    runBlocking {
      val stale = CurrentSyncJobStatus.Failed(before)
      val done = CurrentSyncJobStatus.Succeeded(after)

      val seen =
        flowOf(stale, done, CurrentSyncJobStatus.Enqueued)
          .takeUntilOneTimeSyncFinished(requestedAt)
          .toList()

      assertEquals(listOf(stale, done), seen)
    }

  @Test
  fun `ends after this run fails`() = runBlocking {
    val failed = CurrentSyncJobStatus.Failed(after)

    val seen = flowOf(running, failed, running).takeUntilOneTimeSyncFinished(requestedAt).toList()

    assertEquals(listOf(running, failed), seen)
  }

  @Test
  fun `cancelled ends it only once this run was seen`() = runBlocking {
    val seen =
      flowOf(
          CurrentSyncJobStatus.Cancelled,
          CurrentSyncJobStatus.Enqueued,
          CurrentSyncJobStatus.Cancelled,
          running,
        )
        .takeUntilOneTimeSyncFinished(requestedAt)
        .toList()

    assertEquals(3, seen.size)
    assertSame(CurrentSyncJobStatus.Cancelled, seen.last())
  }

  @Test
  fun `completes even when the source never does`() = runBlocking {
    val done = CurrentSyncJobStatus.Succeeded(after)
    val neverEnding = flow {
      emit(CurrentSyncJobStatus.Enqueued)
      emit(done)
      awaitCancellation()
    }

    val seen = withTimeout(5_000) { neverEnding.takeUntilOneTimeSyncFinished(requestedAt).toList() }

    assertEquals(listOf(CurrentSyncJobStatus.Enqueued, done), seen)
  }
}
