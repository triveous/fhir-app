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
import androidx.test.core.app.ApplicationProvider
import ca.uhn.fhir.context.FhirContext
import com.google.android.fhir.FhirEngine
import com.google.android.fhir.SearchResult
import com.google.android.fhir.db.ResourceNotFoundException
import com.google.gson.Gson
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.hl7.fhir.r4.model.Bundle
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.hl7.fhir.r4.model.QuestionnaireResponse.QuestionnaireResponseStatus
import org.hl7.fhir.r4.model.ResourceType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.smartregister.fhircore.engine.util.DispatcherProvider
import org.smartregister.fhircore.engine.util.SecureSharedPreference
import org.smartregister.fhircore.engine.util.SharedPreferenceKey
import org.smartregister.fhircore.engine.util.SharedPreferencesHelper
import org.smartregister.fhircore.engine.util.extension.extractLogicalIdUuid
import org.smartregister.fhircore.quest.ui.register.patients.DraftsLoadState.FAILED
import org.smartregister.fhircore.quest.ui.register.patients.DraftsLoadState.LOADED
import org.smartregister.fhircore.quest.ui.register.patients.DraftsLoadState.LOADING
import org.smartregister.fhircore.quest.util.DraftsUtils

/**
 * The encrypted database of release builds has a single lock, so anything that reads it can wait
 * seconds behind the cases. These tests hold it with [engineSearch] and [databaseIsBusy] to check
 * what the user sees in the meantime.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [Build.VERSION_CODES.Q])
class RegisterViewModelDraftsLoadingTest {

  private val testDispatcher = StandardTestDispatcher()
  private val fhirEngine = mockk<FhirEngine>()
  private var engineSearch = CompletableDeferred<List<QuestionnaireResponse>>()
  private var databaseIsBusy = CompletableDeferred(Unit)
  private val parser = FhirContext.forR4Cached().newJsonParser()
  private lateinit var sharedPreferencesHelper: SharedPreferencesHelper
  private lateinit var viewModel: RegisterViewModel

  @Before
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
    sharedPreferencesHelper =
      SharedPreferencesHelper(ApplicationProvider.getApplicationContext(), Gson())
    sharedPreferencesHelper.prefs.edit().clear().commit()
    coEvery { fhirEngine.search<QuestionnaireResponse>(any()) } coAnswers
      {
        engineSearch.await().map { SearchResult(it, emptyMap(), emptyMap()) }
      }
    coEvery { fhirEngine.get(any(), any()) } coAnswers
      {
        databaseIsBusy.await()
        throw ResourceNotFoundException("QuestionnaireResponse", secondArg())
      }
    viewModel =
      RegisterViewModel(
        registerRepository = mockk(relaxed = true),
        configurationRegistry = mockk(relaxed = true),
        sharedPreferencesHelper = sharedPreferencesHelper,
        dispatcherProvider =
          object : DispatcherProvider {
            override fun io() = testDispatcher
          },
        secureSharedPreference =
          mockk<SecureSharedPreference>(relaxed = true) {
            every { getPractitionerUserId() } returns ""
          },
        resourceDataRulesExecutor = mockk(relaxed = true),
        fhirEngine = fhirEngine,
        featureFlagUtil = mockk(relaxed = true),
        userSwitchManager = mockk(relaxed = true),
      )
  }

  @After
  fun tearDown() {
    viewModel.viewModelScope.cancel()
    Dispatchers.resetMain()
  }

  @Test
  fun `saved drafts are listed while the database is busy`() =
    runTest(testDispatcher) {
      saveDrafts("draft-1", "draft-2")
      databaseIsBusy = CompletableDeferred()

      viewModel.getAllDraftResponses()
      advanceUntilIdle()

      assertEquals(setOf("draft-1", "draft-2"), listedDrafts())
      assertEquals(LOADING, loadState())

      engineSearch.complete(listOf(draft("older-engine-draft")))
      databaseIsBusy.complete(Unit)
      advanceUntilIdle()

      assertEquals(setOf("draft-1", "draft-2", "older-engine-draft"), listedDrafts())
      assertEquals(LOADED, loadState())
    }

  @Test
  fun `a draft whose case was already submitted is taken off the list`() =
    runTest(testDispatcher) {
      saveDrafts("draft-1", "submitted")
      engineHolds("submitted", QuestionnaireResponseStatus.COMPLETED)

      loadCompletely()

      assertEquals(setOf("draft-1"), listedDrafts())
    }

  @Test
  fun `no drafts is only reported once every place has been checked`() =
    runTest(testDispatcher) {
      assertEquals(LOADING, loadState())

      viewModel.getAllDraftResponses()
      advanceUntilIdle()
      assertEquals(LOADING, loadState())

      engineSearch.complete(emptyList())
      advanceUntilIdle()
      assertEquals(LOADED, loadState())
      assertTrue(listedDrafts().isEmpty())
    }

  @Test
  fun `a refresh goes back to loading only when the saved drafts changed`() =
    runTest(testDispatcher) {
      loadCompletely()
      val states = recordLoadStates()

      loadCompletely()
      assertEquals(listOf(LOADED), states)

      saveDrafts("first-draft")
      loadCompletely()
      assertEquals(listOf(LOADED, LOADING, LOADED), states)
      assertEquals(setOf("first-draft"), listedDrafts())
    }

  @Test
  fun `an engine draft stays listed during a refresh until it is submitted or deleted`() =
    runTest(testDispatcher) {
      loadCompletely(draft("submitted"), draft("deleted"), draft("kept"))
      engineSearch = CompletableDeferred()

      viewModel.getAllDraftResponses()
      advanceUntilIdle()
      assertEquals(setOf("submitted", "deleted", "kept"), listedDrafts())

      viewModel.purgeSubmittedDraft("submitted")
      viewModel.softDeleteDraft("deleted")
      advanceUntilIdle()
      assertEquals(setOf("kept"), listedDrafts())
    }

  @Test
  fun `unreadable saved drafts are reported as a failure and not as no drafts`() =
    runTest(testDispatcher) {
      saveDrafts("draft-1")
      loadCompletely()
      sharedPreferencesHelper.write(SharedPreferenceKey.DRAFTS.name, "{not json")

      loadCompletely()

      assertEquals(FAILED, loadState())
      assertEquals(setOf("draft-1"), listedDrafts())
      assertEquals(
        "{not json",
        sharedPreferencesHelper.prefs.getString(SharedPreferenceKey.DRAFTS.name, null),
      )
    }

  @Test
  fun `a failed engine search keeps the saved drafts and can be retried`() =
    runTest(testDispatcher) {
      saveDrafts("draft-1")
      engineSearch.completeExceptionally(IllegalStateException("database is closed"))

      viewModel.getAllDraftResponses()
      advanceUntilIdle()
      assertEquals(FAILED, loadState())
      assertEquals(setOf("draft-1"), listedDrafts())

      loadCompletely()
      assertEquals(LOADED, loadState())
    }

  private fun TestScope.loadCompletely(vararg engineDrafts: QuestionnaireResponse) {
    engineSearch = CompletableDeferred(engineDrafts.toList())
    viewModel.getAllDraftResponses()
    advanceUntilIdle()
  }

  private fun TestScope.recordLoadStates(): List<DraftsLoadState> {
    val states = mutableListOf<DraftsLoadState>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
      viewModel.draftsLoadState.collect { states.add(it) }
    }
    return states
  }

  private fun engineHolds(id: String, status: QuestionnaireResponseStatus) {
    coEvery { fhirEngine.get(ResourceType.QuestionnaireResponse, id) } returns draft(id, status)
  }

  private fun saveDrafts(vararg ids: String) {
    val bundle = Bundle().apply { ids.forEach { addEntry().resource = draft(it) } }
    DraftsUtils.saveBundleToSharedPreferences(sharedPreferencesHelper, parser, bundle)
  }

  private fun draft(
    id: String,
    status: QuestionnaireResponseStatus = QuestionnaireResponseStatus.INPROGRESS,
  ) =
    QuestionnaireResponse().apply {
      this.id = id
      this.status = status
    }

  private fun loadState() = viewModel.draftsLoadState.value

  private fun listedDrafts() =
    viewModel.allSavedDraftResponse.value.map { it.id.extractLogicalIdUuid() }.toSet()
}
