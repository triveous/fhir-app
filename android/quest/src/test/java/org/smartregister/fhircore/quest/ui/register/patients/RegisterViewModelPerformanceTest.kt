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
import com.google.android.fhir.SearchResult
import com.google.android.fhir.search.Search
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.time.Instant
import java.util.Date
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
import org.hl7.fhir.r4.model.Attachment
import org.hl7.fhir.r4.model.ContactPoint
import org.hl7.fhir.r4.model.DocumentReference
import org.hl7.fhir.r4.model.Enumerations
import org.hl7.fhir.r4.model.Extension
import org.hl7.fhir.r4.model.HumanName
import org.hl7.fhir.r4.model.Identifier
import org.hl7.fhir.r4.model.Meta
import org.hl7.fhir.r4.model.Patient
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.hl7.fhir.r4.model.ResourceType
import org.hl7.fhir.r4.model.StringType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.smartregister.fhircore.engine.configuration.ConfigurationRegistry
import org.smartregister.fhircore.engine.configuration.register.RegisterConfiguration
import org.smartregister.fhircore.engine.data.local.register.RegisterRepository
import org.smartregister.fhircore.engine.domain.model.FhirResourceConfig
import org.smartregister.fhircore.engine.domain.model.ResourceConfig
import org.smartregister.fhircore.engine.rulesengine.ResourceDataRulesExecutor
import org.smartregister.fhircore.engine.sync.RegisterUpdates
import org.smartregister.fhircore.engine.util.DispatcherProvider
import org.smartregister.fhircore.engine.util.FeatureFlagUtil
import org.smartregister.fhircore.engine.util.SecureSharedPreference
import org.smartregister.fhircore.engine.util.SharedPreferencesHelper
import org.smartregister.fhircore.quest.ui.login.UserSwitchManager
import org.smartregister.fhircore.quest.ui.questionnaire.QuestionnaireViewModel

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

  @Test
  fun aDownloadDuringRecommendationPreloadRestartsTheReadButOpeningTheTabDoesNot() =
    runTest(testDispatcher) {
      val vm = createViewModel()
      val gson = mockk<com.google.gson.Gson>()
      val details = org.smartregister.model.practitioner.FhirPractitionerDetails().apply {
        id = "Practitioner/practitioner-1"
      }
      every { vm.sharedPreferencesHelper.gson } returns gson
      every { vm.sharedPreferencesHelper.read(any(), null) } returns "practitioner-details"
      every {
        gson.fromJson("practitioner-details", org.smartregister.model.practitioner.FhirPractitionerDetails::class.java)
      } returns details
      val patient = Patient().apply {
        id = "patient-1"
        addGeneralPractitioner(org.hl7.fhir.r4.model.Reference("Practitioner/practitioner-1"))
      }
      val task = org.hl7.fhir.r4.model.Task().apply {
        id = "new-task"
        owner = org.hl7.fhir.r4.model.Reference("Practitioner/practitioner-1")
        `for` = org.hl7.fhir.r4.model.Reference("Patient/patient-1")
        status = org.hl7.fhir.r4.model.Task.TaskStatus.REQUESTED
      }
      coEvery { fhirEngine.get(ResourceType.Patient, "patient-1") } returns patient
      var reads = 0
      coEvery { fhirEngine.search<org.hl7.fhir.r4.model.Task>(any()) } coAnswers {
        reads++
        if (reads == 1) kotlinx.coroutines.awaitCancellation()
        listOf(SearchResult(resource = task, included = null, revIncluded = null))
      }
      vm.prepareRecommendations()
      runCurrent()
      vm.getAllTasks()
      runCurrent()
      assertEquals(1, reads)
      RegisterUpdates.current.changed(patientsChanged = false, tasksChanged = true)
      vm.getAllTasks()
      advanceUntilIdle()
      assertEquals(2, reads)
      assertEquals("new-task", vm.newTasksStateFlow.value.single().task.id)
      assertFalse(vm.isFetchingTasks.value)
    }

  @Test
  fun aPatientDownloadInvalidatesThePriorSnapshotAndUpdatesCasesAndDashboard() =
    runTest(testDispatcher) {
      val patients = mutableListOf(fhirPatient("old", "Old", "2026-11-01T10:00:00Z"))
      coEvery { fhirEngine.getUnsyncedLocalChanges() } returns emptyList()
      coEvery { fhirEngine.search<Patient>(any()) } coAnswers {
        if (firstArg<Search>().type == ResourceType.Patient) {
          patients.map { SearchResult(resource = it, included = null, revIncluded = null) }
        } else emptyList()
      }
      val cases = createViewModel()
      val dashboard = createViewModel()
      cases.loadHomePatients()
      advanceUntilIdle()
      patients.add(fhirPatient("new", "New", "2026-11-02T10:00:00Z"))
      RegisterUpdates.current.changed(patientsChanged = true, tasksChanged = false)
      dashboard.getDashboardCasedData()
      cases.loadHomePatients()
      advanceUntilIdle()
      assertEquals("2", dashboard.dashboardDataStateFlow.value.totalCases)
      assertEquals(listOf("new", "old"), cases.homePatientsStateFlow.value.map { it.logicalId })
    }

  @Test
  fun submittedPatientIsVisibleBeforeRegisterReadCompletes() = runTest(testDispatcher) {
    val patient = fhirPatient("new", "New", "2026-12-04T10:00:00Z").apply {
      addGeneralPractitioner(org.hl7.fhir.r4.model.Reference("Practitioner/practitioner-1"))
    }
    coEvery { fhirEngine.get(ResourceType.Patient, "new") } returns patient
    coEvery { fhirEngine.search<Patient>(any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }
    val vm = createViewModel()
    vm.loadHomePatients("Patient/new")
    runCurrent()
    assertEquals("new", vm.homePatientsStateFlow.value.single().logicalId)
    assertFalse(vm.isFetchingPatients.value)
    vm.cancelRegisterRefreshJobs()
  }

  @Test
  fun seeMoreAndDashboardCanRenderWhileRefreshIsBlocked() = runTest(testDispatcher) {
    val patients = (1..30).map { fhirPatient("p-$it", "Patient", "2026-11-${it.toString().padStart(2, '0')}T10:00:00Z") }
    coEvery { fhirEngine.getUnsyncedLocalChanges() } returns emptyList()
    coEvery { fhirEngine.search<Patient>(any()) } coAnswers {
      val query = firstArg<Search>()
      if (query.type == ResourceType.Patient) {
        patients.take(query.count ?: patients.size).map { SearchResult(resource = it, included = null, revIncluded = null) }
      } else emptyList()
    }
    val home = createViewModel()
    home.loadHomePatients()
    advanceUntilIdle()
    assertEquals(listOf("p-30", "p-29", "p-28"), home.homePatientsStateFlow.value.map { it.logicalId })
    coEvery { fhirEngine.search<Patient>(any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }
    val all = createViewModel()
    val dashboard = createViewModel()
    all.getAllPatients()
    dashboard.getDashboardCasedData()
    runCurrent()
    assertEquals(home.homePatientsStateFlow.value, all.allPatientSummariesStateFlow.value.take(3))
    assertFalse(all.isFetching.value)
    assertEquals("30", dashboard.dashboardDataStateFlow.value.totalCases)
    assertFalse(dashboard.isFetching.value)
  }

  @Test
  fun `loadHomePatients keeps top 3 PatientSummary items, sets total count, and skips QR queries when synced`() =
    runTest(testDispatcher) {
      val patients =
        listOf(
          fhirPatient(id = "p-oldest", name = "Oldest", regDate = "2026-12-01T10:00:00Z"),
          fhirPatient(id = "p-newest", name = "Newest", regDate = "2026-12-04T10:00:00Z"),
          fhirPatient(id = "p-second", name = "Second", regDate = "2026-12-03T10:00:00Z"),
          fhirPatient(id = "p-third", name = "Third", regDate = "2026-12-02T10:00:00Z"),
        )
      val capturedSearches = mutableListOf<Search>()

      coEvery { fhirEngine.search<Patient>(capture(capturedSearches)) } answers {
        val type = capturedSearches.last().type
        if (type == ResourceType.Patient) {
          patients.map { SearchResult(resource = it, included = null, revIncluded = null) }
        } else {
          emptyList()
        }
      }
      coEvery { fhirEngine.getUnsyncedLocalChanges() } returns emptyList()

      val viewModel = createViewModel()
      viewModel.loadHomePatients()
      advanceUntilIdle()

      val homePatients = viewModel.homePatientsStateFlow.value
      assertEquals(listOf("p-newest", "p-second", "p-third"), homePatients.map { it.logicalId })
      assertEquals(patients.size, viewModel.totalPatientsCountStateFlow.value)
      coVerify(exactly = 0) { fhirEngine.count(any()) }
      assertEquals(
        mapOf("p-newest" to true, "p-second" to true, "p-third" to true),
        viewModel.caseSyncStatusStateFlow.value,
      )
      // Fast path: 1 Patient search + 1 DocumentReference search; 0 per-patient QuestionnaireResponse searches.
      assertFalse(capturedSearches.any { it.type == ResourceType.QuestionnaireResponse })
    }

  @Test
  fun `loadHomePatients marks case unsynced when Patient local change or pending DocumentReference exists`() =
    runTest(testDispatcher) {
      val patients =
        listOf(
          fhirPatient(id = "p-local", name = "LocalPending", regDate = "2026-12-03T10:00:00Z"),
          fhirPatient(id = "p-doc", name = "DocPending", regDate = "2026-12-02T10:00:00Z"),
          fhirPatient(id = "p-clean", name = "Clean", regDate = "2026-12-01T10:00:00Z"),
        )
      val docRef = DocumentReference().apply { id = "doc-pending-1" }
      val qrForDocPending =
        QuestionnaireResponse().apply {
          id = "qr-doc"
          addItem(
            QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
              linkId = QuestionnaireViewModel.SCREENING_GROUP_LINK_ID
              addItem(
                QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
                  linkId = QuestionnaireViewModel.PATIENT_SCREENING_IMAGE_GROUP_LINK_ID
                  addItem(
                    QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
                      linkId = "img-1"
                      addAnswer(
                        QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
                          value =
                            Attachment().apply {
                              url = "https://example.org/fhir/DocumentReference/doc-pending-1/\$binary-access-read"
                            }
                        },
                      )
                    },
                  )
                },
              )
            },
          )
        }

      coEvery { fhirEngine.count(any()) } returns 3L
      coEvery { fhirEngine.getUnsyncedLocalChanges() } returns
        listOf(localChange(resourceType = "Patient", resourceId = "p-local", payload = "{}"))
      var qrQueryCount = 0
      coEvery { fhirEngine.search<org.hl7.fhir.r4.model.Resource>(any()) } coAnswers {
        val search = firstArg<Search>()
        when (search.type) {
          ResourceType.Patient ->
            patients.map { SearchResult(resource = it, included = null, revIncluded = null) }
          ResourceType.DocumentReference ->
            listOf(SearchResult(resource = docRef, included = null, revIncluded = null))
          ResourceType.QuestionnaireResponse -> {
            // p-local is already unsynced so it skips QR search; 1st QR query is for p-doc, 2nd is for p-clean.
            if (qrQueryCount++ == 0) {
              listOf(SearchResult(resource = qrForDocPending, included = null, revIncluded = null))
            } else {
              emptyList()
            }
          }
          else -> emptyList()
        }
      }

      val viewModel = createViewModel()
      viewModel.loadHomePatients()
      advanceUntilIdle()

      assertEquals(2, qrQueryCount)
      assertEquals(
        mapOf("p-local" to false, "p-doc" to false, "p-clean" to true),
        viewModel.caseSyncStatusStateFlow.value,
      )
    }

  @Test
  fun homeCountsUseOneReadPerQueueEvenWhenThereAreNoRecentPatients() =
    runTest(testDispatcher) {
      val queries = mutableListOf<ResourceType>()
      coEvery { fhirEngine.count(any()) } returns 0L
      coEvery { fhirEngine.getUnsyncedLocalChanges() } returns listOf(
        localChange("Patient", "p", """{"resourceType":"Patient","id":"p","name":[{"given":["Test"]}]}"""),
      )
      coEvery { fhirEngine.search<org.hl7.fhir.r4.model.Resource>(any()) } coAnswers {
        val type = firstArg<Search>().type
        queries.add(type)
        if (type == ResourceType.DocumentReference) {
          listOf("DRAFT", "SUBMITTED").map {
            SearchResult(
              resource = DocumentReference().apply { id = it; description = it },
              included = null,
              revIncluded = null,
            )
          }
        } else emptyList()
      }
      val vm = createViewModel()
      vm.loadHomePatients()
      advanceUntilIdle()
      coVerify(exactly = 1) { fhirEngine.getUnsyncedLocalChanges() }
      assertEquals(1, queries.count { it == ResourceType.DocumentReference })
      assertEquals(1, vm.allUnSyncedImages.value)
      assertEquals(listOf("p"), vm.allUnSyncedStateFlow.value.map { it.id })
    }

  @Test
  fun fullRegisterBatchesResponsesAndKeepsPendingCasesAcrossBatchBoundaries() =
    runTest(testDispatcher) {
      val ids = (1..45).map { "p-$it" }
      coEvery { fhirEngine.getUnsyncedLocalChanges() } returns
        listOf(localChange("QuestionnaireResponse", "pending", "{}"))
      var batches = 0
      coEvery { fhirEngine.search<org.hl7.fhir.r4.model.Resource>(any()) } coAnswers {
        val query = firstArg<Search>()
        if (query.type == ResourceType.QuestionnaireResponse) {
          assertEquals(com.google.android.fhir.search.Operation.OR, query.operation)
          val response = QuestionnaireResponse().apply {
            id = if (batches == 1) "pending" else "clean"
            subject = org.hl7.fhir.r4.model.Reference("Patient/" + ids[batches * 20])
          }
          batches++
          listOf(SearchResult(resource = response, included = null, revIncluded = null))
        } else emptyList()
      }
      val vm = createViewModel()
      vm.refreshCaseSyncStatusForIds(ids, ids.size)
      advanceUntilIdle()
      assertEquals(3, batches)
      assertEquals(ids.associateWith { it != "p-21" }, vm.caseSyncStatusStateFlow.value)
    }

  @Test
  fun unreadablePendingQueueDoesNotMarkACaseSynced() =
    runTest(testDispatcher) {
      coEvery { fhirEngine.getUnsyncedLocalChanges() } throws IllegalStateException("offline DB")
      val vm = createViewModel()
      vm.refreshCaseSyncStatusForIds(listOf("p"))
      advanceUntilIdle()
      assertEquals(mapOf("p" to false), vm.caseSyncStatusStateFlow.value)
    }

  @Test
  fun `getAllPatients populates sorted PatientSummary list without retaining HAPI Patient list`() =
    runTest(testDispatcher) {
      val patients =
        listOf(
          fhirPatient(id = "p-1", name = "First", regDate = "2026-12-01T10:00:00Z"),
          fhirPatient(id = "p-2", name = "Second", regDate = "2026-12-05T10:00:00Z"),
        )
      coEvery { fhirEngine.getUnsyncedLocalChanges() } returns emptyList()
      coEvery { fhirEngine.search<org.hl7.fhir.r4.model.Resource>(any()) } coAnswers {
        val search = firstArg<Search>()
        if (search.type == ResourceType.Patient) {
          patients.map { SearchResult(resource = it, included = null, revIncluded = null) }
        } else {
          emptyList()
        }
      }

      val viewModel = createViewModel()
      viewModel.getAllPatients()
      advanceUntilIdle()

      assertEquals(listOf("p-2", "p-1"), viewModel.allPatientSummariesStateFlow.value.map { it.logicalId })
      assertEquals(2, viewModel.totalPatientsCountStateFlow.value)
      assertTrue(viewModel.allPatientsStateFlow.value.isEmpty())
    }

  @Test
  fun `retrieveRegisterUiState with paginate false populates registerUiState without creating Pager`() =
    runTest(testDispatcher) {
      val regConfig =
        RegisterConfiguration(
          appId = "app",
          id = "reg-1",
          fhirResource =
            FhirResourceConfig(baseResource = ResourceConfig(resource = ResourceType.Patient)),
          registerTitle = "Cases",
        )
      val viewModel = spyk(createViewModel())
      every { viewModel.retrieveRegisterConfiguration("reg-1", any()) } returns regConfig
      viewModel.retrieveRegisterUiState(
        registerId = "reg-1",
        screenTitle = "Cases",
        clearCache = false,
        paginate = false,
      )
      advanceUntilIdle()

      assertEquals("reg-1", viewModel.registerUiState.value.registerId)
      assertEquals("Cases", viewModel.registerUiState.value.screenTitle)
      assertTrue(viewModel.pagesDataCache.isEmpty())
    }

  @Test
  fun `toPatientSummary maps display fields and handles missing optional values`() {
    val viewModel = createViewModel()
    val full =
      fhirPatient(
        id = "p-full",
        name = "Asha Devi",
        regDate = "2026-12-01T10:30:00Z",
        gender = Enumerations.AdministrativeGender.FEMALE,
        uniqueId = "ID-42",
        phone = "9876543210",
      )
    val summary = with(viewModel) { full.toPatientSummary() }
    assertEquals("p-full", summary.logicalId)
    assertEquals("Asha Devi", summary.fullName)
    assertTrue(summary.isFemale)
    assertEquals("F", summary.genderLetter)
    assertEquals("ID-42", summary.uniqueId)
    assertEquals("9876543210", summary.phoneNumber)
    assertTrue(summary.visitedDateFormatted.isNotEmpty())
    assertTrue(summary.sortTimestampMs > 0L)

    val minimal = Patient().apply {
      id = "p-min"
      meta = Meta().apply { lastUpdated = Date(1234L) }
    }
    val minSummary = with(viewModel) { minimal.toPatientSummary() }
    assertEquals("p-min", minSummary.logicalId)
    assertEquals("", minSummary.fullName)
    assertFalse(minSummary.isFemale)
    assertNull(minSummary.genderLetter)
    assertNull(minSummary.ageYears)
    assertNull(minSummary.uniqueId)
    assertNull(minSummary.phoneNumber)
    assertEquals("", minSummary.visitedDateFormatted)
    assertEquals(1234L, minSummary.sortTimestampMs)
  }

  private fun fhirPatient(
    id: String,
    name: String,
    regDate: String,
    gender: Enumerations.AdministrativeGender = Enumerations.AdministrativeGender.MALE,
    uniqueId: String? = null,
    phone: String? = null,
  ): Patient =
    Patient().apply {
      this.id = id
      addName(HumanName().apply { addGiven(name) })
      this.gender = gender
      addExtension(
        Extension(
          "https://example.org/StructureDefinition/patient-registraion-date",
          StringType(regDate),
        ),
      )
      if (uniqueId != null) {
        addIdentifier(Identifier().apply { value = uniqueId })
      }
      if (phone != null) {
        addTelecom(
          ContactPoint().apply {
            system = ContactPoint.ContactPointSystem.PHONE
            value = phone
          },
        )
      }
    }

  private fun createViewModel(
    configurationRegistry: ConfigurationRegistry = mockk<ConfigurationRegistry>(relaxed = true),
  ) =
    RegisterViewModel(
      registerRepository = mockk<RegisterRepository>(relaxed = true),
      configurationRegistry = configurationRegistry,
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
