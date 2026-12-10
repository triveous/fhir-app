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

package org.smartregister.fhircore.quest.ui.register.patients

import android.app.Application
import android.os.Build
import androidx.lifecycle.viewModelScope
import com.google.android.fhir.FhirEngine
import com.google.android.fhir.LocalChange
import com.google.android.fhir.LocalChangeToken
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.hl7.fhir.r4.model.DocumentReference
import org.hl7.fhir.r4.model.Patient
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.smartregister.fhircore.engine.configuration.ConfigurationRegistry
import org.smartregister.fhircore.engine.data.local.register.RegisterRepository
import org.smartregister.fhircore.engine.rulesengine.ResourceDataRulesExecutor
import org.smartregister.fhircore.engine.util.DispatcherProvider
import org.smartregister.fhircore.engine.util.FeatureFlagUtil
import org.smartregister.fhircore.engine.util.SecureSharedPreference
import org.smartregister.fhircore.engine.util.SharedPreferencesHelper
import org.smartregister.fhircore.quest.ui.login.UserSwitchManager

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [Build.VERSION_CODES.Q])
class RegisterViewModelPerformanceTest {

  private val testDispatcher = StandardTestDispatcher()
  private val fhirEngine = mockk<FhirEngine>()
  private val secureSharedPreference = mockk<SecureSharedPreference>(relaxed = true)
  private val viewModels = mutableListOf<RegisterViewModel>()

  @Before
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
    coEvery { secureSharedPreference.getPractitionerUserId() } returns "practitioner-1"
  }

  @After
  fun tearDown() {
    viewModels.forEach { it.viewModelScope.cancel() }
    viewModels.clear()
    Dispatchers.resetMain()
  }

  @Test
  fun `getAllUnSyncedPatients skips non-Patient LocalChanges and safely parses Patients without telecom`() =
    runTest(testDispatcher) {
      coEvery { fhirEngine.getUnsyncedLocalChanges() } returns
        listOf(
          localChange(
            resourceType = "QuestionnaireResponse",
            resourceId = "qr-1",
            payload = "{invalid-json-never-parsed",
          ),
          localChange(
            resourceType = "DocumentReference",
            resourceId = "doc-1",
            payload = """{"resourceType":"DocumentReference","id":"doc-1"}""",
          ),
          localChange(
            resourceType = "Patient",
            resourceId = "p-no-telecom",
            payload =
              """{"resourceType":"Patient","id":"p-no-telecom","meta":{"lastUpdated":"2026-12-01T10:00:00Z"},"name":[{"given":["Asha"]}],"gender":"female","telecom":[]}""",
          ),
          localChange(
            resourceType = "Patient",
            resourceId = "p-with-telecom",
            payload =
              """{"resourceType":"Patient","id":"p-with-telecom","meta":{"lastUpdated":"2026-12-02T10:00:00Z"},"name":[{"given":["Ravi"]}],"gender":"male","telecom":[{"value":"9876543210"}]}""",
          ),
        )

      val viewModel = createViewModel()
      viewModel.getAllUnSyncedPatients()
      advanceUntilIdle()

      val result = viewModel.allUnSyncedStateFlow.value
      assertEquals(2, result.size)
      // Reversed order as existing behavior expects
      assertEquals("p-with-telecom", result[0].id)
      assertEquals("Ravi", result[0].name)
      assertEquals("9876543210", result[0].primaryContact)

      assertEquals("p-no-telecom", result[1].id)
      assertEquals("Asha", result[1].name)
      assertEquals("", result[1].primaryContact)
    }

  @Test
  fun `parsePatientJson parses Patient once and rejects non-Patient or malformed JSON`() {
    val viewModel = createViewModel()

    assertNull(viewModel.parsePatientJson(""))
    assertNull(viewModel.parsePatientJson("{malformed"))
    assertNull(viewModel.parsePatientJson("""{"resourceType":"Observation","id":"obs-1"}"""))
    assertNull(viewModel.parsePatientJson("""{"resourceType":"Patient","id":"p-1"}"""))

    val parsed =
      viewModel.parsePatientJson(
        """{"resourceType":"Patient","id":"p-1","meta":{"lastUpdated":"2026-12-01"},"name":[{"given":["Meena"]}],"gender":"female"}""",
      )
    assertNotNull(parsed)
    assertEquals("p-1", parsed!!.id)
    assertEquals("Meena", parsed.name)
    assertEquals("female", parsed.gender)
    assertEquals("", parsed.primaryContact)
  }

  @Test
  fun `cancelRegisterRefreshJobs cancels in-flight refresh work cleanly and subsequent refresh succeeds`() =
    runTest(testDispatcher) {
      val firstGate = CompletableDeferred<Unit>()
      var callCount = 0
      coEvery { fhirEngine.search<DocumentReference>(any()) } coAnswers {
        if (callCount++ == 0) {
          firstGate.await()
        }
        listOf(
          com.google.android.fhir.SearchResult(
            resource = DocumentReference().apply { description = DocumentReferenceCaseType.SUBMITTED.name },
            included = null,
            revIncluded = null,
          ),
        )
      }

      val viewModel = createViewModel()
      viewModel.getAllUnSyncedPatientsImages()
      runCurrent()

      // Navigating away cancels in-flight background scans
      viewModel.cancelRegisterRefreshJobs()
      runCurrent()
      firstGate.complete(Unit)
      advanceUntilIdle()
      assertEquals(0, viewModel.allUnSyncedImages.value)

      // Returning later runs a fresh scan cleanly
      viewModel.getAllUnSyncedPatientsImages()
      advanceUntilIdle()
      assertEquals(1, viewModel.allUnSyncedImages.value)
      coVerify(exactly = 2) { fhirEngine.search<DocumentReference>(any()) }
    }

  private fun createViewModel() =
    RegisterViewModel(
      registerRepository = mockk<RegisterRepository>(relaxed = true),
      configurationRegistry = mockk<ConfigurationRegistry>(relaxed = true),
      sharedPreferencesHelper = mockk<SharedPreferencesHelper>(relaxed = true),
      dispatcherProvider =
        object : DispatcherProvider {
          override fun io() = testDispatcher
        },
      secureSharedPreference = secureSharedPreference,
      resourceDataRulesExecutor = mockk<ResourceDataRulesExecutor>(relaxed = true),
      fhirEngine = fhirEngine,
      featureFlagUtil = mockk<FeatureFlagUtil>(relaxed = true),
      userSwitchManager = mockk<UserSwitchManager>(relaxed = true),
    ).also { viewModels.add(it) }

  private fun localChange(resourceType: String, resourceId: String, payload: String) =
    LocalChange(
      resourceType = resourceType,
      resourceId = resourceId,
      timestamp = Instant.EPOCH,
      type = LocalChange.Type.INSERT,
      payload = payload,
      token = LocalChangeToken(listOf(1L)),
    )
}
