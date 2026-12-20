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

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import ca.uhn.fhir.context.FhirContext
import com.google.android.fhir.FhirEngine
import com.google.android.fhir.datacapture.mapping.ResourceMapper
import com.google.android.fhir.db.ResourceNotFoundException
import com.google.gson.Gson
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.spyk
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.hl7.fhir.r4.model.Attachment
import org.hl7.fhir.r4.model.Bundle
import org.hl7.fhir.r4.model.Enumerations
import org.hl7.fhir.r4.model.HumanName
import org.hl7.fhir.r4.model.Patient
import org.hl7.fhir.r4.model.Questionnaire
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.hl7.fhir.r4.model.ResourceType
import org.hl7.fhir.r4.model.StringType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.smartregister.fhircore.engine.configuration.ConfigurationRegistry
import org.smartregister.fhircore.engine.configuration.QuestionnaireConfig
import org.smartregister.fhircore.engine.data.local.DefaultRepository
import org.smartregister.fhircore.engine.rulesengine.ResourceDataRulesExecutor
import org.smartregister.fhircore.engine.sync.SyncBroadcaster
import org.smartregister.fhircore.engine.task.FhirCarePlanGenerator
import org.smartregister.fhircore.engine.util.DispatcherProvider
import org.smartregister.fhircore.engine.util.SecureSharedPreference
import org.smartregister.fhircore.engine.util.SharedPreferenceKey
import org.smartregister.fhircore.engine.util.SharedPreferencesHelper
import org.smartregister.fhircore.engine.util.UploadedDocumentReferenceLedger
import org.smartregister.fhircore.engine.util.fhirpath.FhirPathDataExtractor
import org.smartregister.fhircore.engine.util.helper.TransformSupportServices
import org.smartregister.fhircore.quest.util.DRAFT_OWNER_SITE_EXTENSION_URL
import org.smartregister.fhircore.quest.util.DRAFT_OWNER_TENANT_EXTENSION_URL
import org.smartregister.fhircore.quest.util.DraftBundleReadResult
import org.smartregister.fhircore.quest.util.DraftsUtils
import org.smartregister.fhircore.quest.util.DraftsUtils.getAllDraftsJsonFromSharedPreferences
import org.smartregister.fhircore.quest.util.DraftsUtils.parseDraftResponses

private const val PATIENT_GIVEN_NAME_LINK_ID = "patient-name-given"

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [Build.VERSION_CODES.Q])
class QuestionnaireDraftAndSubmissionSafetyTest {

  private val testDispatcher = StandardTestDispatcher()
  private val context: Context = ApplicationProvider.getApplicationContext()
  private val parser = FhirContext.forR4Cached().newJsonParser()
  private val fhirEngine: FhirEngine = mockk(relaxed = true)
  private val defaultRepository: DefaultRepository = mockk(relaxed = true)
  private val uploadedDocumentReferenceLedger: UploadedDocumentReferenceLedger = mockk(relaxed = true)
  private lateinit var sharedPreferencesHelper: SharedPreferencesHelper
  private lateinit var viewModel: QuestionnaireViewModel

  @Before
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
    sharedPreferencesHelper = SharedPreferencesHelper(context, Gson())
    sharedPreferencesHelper.prefs.edit().clear().commit()
    coEvery { fhirEngine.search<QuestionnaireResponse>(any()) } returns emptyList()
    coEvery { fhirEngine.get(ResourceType.QuestionnaireResponse, any()) } throws
      ResourceNotFoundException("QuestionnaireResponse", "draft-1")

    viewModel =
      spyk(
        QuestionnaireViewModel(
          defaultRepository = defaultRepository,
          dispatcherProvider =
            object : DispatcherProvider {
              override fun io() = testDispatcher

              override fun main() = testDispatcher

              override fun default() = testDispatcher
            },
          fhirCarePlanGenerator = mockk<FhirCarePlanGenerator>(relaxed = true),
          resourceDataRulesExecutor = mockk<ResourceDataRulesExecutor>(relaxed = true),
          transformSupportServices = mockk<TransformSupportServices>(relaxed = true),
          sharedPreferencesHelper = sharedPreferencesHelper,
          secureSharedPreference =
            mockk<SecureSharedPreference>(relaxed = true) {
              every { getPractitionerUserId() } returns "practitioner-1"
            },
          fhirOperator = mockk(relaxed = true),
          fhirPathDataExtractor = mockk<FhirPathDataExtractor>(relaxed = true),
          configurationRegistry = mockk<ConfigurationRegistry>(relaxed = true),
          syncBroadcaster = mockk<SyncBroadcaster>(relaxed = true),
          fhirEngine = fhirEngine,
          uploadedDocumentReferenceLedger = uploadedDocumentReferenceLedger,
          featureFlagUtil = mockk(relaxed = true),
        ),
      )
  }

  @After
  fun tearDown() {
    runCatching { unmockkObject(ResourceMapper) }
    viewModel.viewModelScope.cancel()
    Dispatchers.resetMain()
  }

  @Test
  fun `reopening and saving a draft updates in place with no duplicate entries across qualified and unqualified ids`() =
    runTest(testDispatcher) {
      var firstSaved = false
      viewModel.saveDraftQuestionnaire(
        registrationResponse(id = "QuestionnaireResponse/draft-1", givenName = "First"),
      ) {
        firstSaved = it
      }
      advanceUntilIdle()
      assertTrue(firstSaved)

      var secondSaved = false
      viewModel.saveDraftQuestionnaire(
        registrationResponse(id = "draft-1", givenName = "Updated"),
      ) {
        secondSaved = it
      }
      advanceUntilIdle()
      assertTrue(secondSaved)

      val stored =
        parseDraftResponses(parser, getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper))
      assertEquals(1, stored?.entry?.size ?: 0)
      val savedResponse = stored!!.entry.single().resource as QuestionnaireResponse
      val savedName =
        savedResponse.item
          .first { it.linkId == PATIENT_GIVEN_NAME_LINK_ID }
          .answer
          .first()
          .value
          .primitiveValue()
      assertEquals("Updated", savedName)
    }

  @Test
  fun `handleQuestionnaireSubmission removes draft after saveExtractedResources commits without deleting COMPLETED response`() =
    runTest(testDispatcher) {
      viewModel.saveDraftQuestionnaire(
        registrationResponse(id = "QuestionnaireResponse/draft-1", givenName = "Asha"),
      )
      advanceUntilIdle()

      val questionnaire = registrationQuestionnaire()
      val config = QuestionnaireConfig(id = "q-reg", saveDraft = true, saveQuestionnaireResponse = true)
      val submittedResponse = registrationResponse(id = "draft-1", givenName = "Asha")
      val extractedPatient =
        Patient().apply {
          id = "patient-1"
          addName(HumanName().addGiven("Asha"))
          gender = Enumerations.AdministrativeGender.FEMALE
        }

      mockkObject(ResourceMapper)
      coEvery {
        ResourceMapper.extract(
          questionnaire = questionnaire,
          questionnaireResponse = submittedResponse,
          structureMapExtractionContext = any(),
        )
      } returns Bundle().apply { addEntry(Bundle.BundleEntryComponent().apply { resource = extractedPatient }) }

      coEvery { fhirEngine.get(ResourceType.QuestionnaireResponse, "draft-1") } returns
        QuestionnaireResponse().apply {
          id = "draft-1"
          status = QuestionnaireResponse.QuestionnaireResponseStatus.COMPLETED
        }

      var succeeded = false
      viewModel.handleQuestionnaireSubmission(
        questionnaire = questionnaire,
        currentQuestionnaireResponse = submittedResponse,
        questionnaireConfig = config,
        actionParameters = emptyList(),
        context = context,
        draftResourceId = "draft-1",
      ) { _, _ ->
        succeeded = true
      }
      advanceUntilIdle()

      assertTrue(succeeded)
      val remaining =
        parseDraftResponses(parser, getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper))
      assertTrue(
        "Submitted draft must be removed from SharedPreferences right after saveExtractedResources",
        remaining?.entry.isNullOrEmpty(),
      )
      coVerify(exactly = 0) { defaultRepository.delete(any<ResourceType>(), any(), any()) }
    }

  @Test
  fun `handleQuestionnaireSubmission preserves draft when extraction fails before commit`() =
    runTest(testDispatcher) {
      viewModel.saveDraftQuestionnaire(
        registrationResponse(id = "draft-1", givenName = "Asha"),
      )
      advanceUntilIdle()

      val questionnaire = registrationQuestionnaire()
      val config = QuestionnaireConfig(id = "q-reg", saveDraft = true, saveQuestionnaireResponse = true)
      val submittedResponse = registrationResponse(id = "draft-1", givenName = "Asha")

      mockkObject(ResourceMapper)
      coEvery {
        ResourceMapper.extract(
          questionnaire = questionnaire,
          questionnaireResponse = submittedResponse,
          structureMapExtractionContext = any(),
        )
      } throws NullPointerException()

      var abandoned = false
      viewModel.handleQuestionnaireSubmission(
        questionnaire = questionnaire,
        currentQuestionnaireResponse = submittedResponse,
        questionnaireConfig = config,
        actionParameters = emptyList(),
        context = context,
        draftResourceId = "draft-1",
        onSubmissionAbandoned = { abandoned = true },
      ) { _, _ -> }
      advanceUntilIdle()

      assertTrue(abandoned)
      val remaining =
        parseDraftResponses(parser, getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper))
      assertEquals(1, remaining?.entry?.size ?: 0)
    }

  @Test
  fun `performExtraction handles NullPointerException with null message without crashing`() =
    runTest(testDispatcher) {
      val questionnaire = registrationQuestionnaire()
      val response = registrationResponse(id = "draft-1", givenName = "Asha")
      mockkObject(ResourceMapper)
      coEvery {
        ResourceMapper.extract(
          questionnaire = questionnaire,
          questionnaireResponse = response,
          structureMapExtractionContext = any(),
        )
      } throws NullPointerException()

      val result =
        viewModel.performExtraction(
          extractByStructureMap = true,
          questionnaire = questionnaire,
          questionnaireResponse = response,
          context = context,
        )
      advanceUntilIdle()

      assertTrue(result.entry.isEmpty())
    }

  @Test
  fun `reconcileDocumentReferencesForSubmission handles null linkId safely`() =
    runTest(testDispatcher) {
      val response =
        QuestionnaireResponse().apply {
          addItem(
            QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
              linkId = "screening-group"
              addItem(
                QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
                  linkId = "patient-screening-image-group"
                  addItem(
                    QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
                      linkId = null
                      addAnswer(
                        QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
                          value =
                            Attachment().apply {
                              url = "https://example.org/fhir/DocumentReference/doc-1/\$binary-access-read"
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
      coEvery { fhirEngine.get(ResourceType.DocumentReference, "doc-1") } throws
        ResourceNotFoundException("DocumentReference", "doc-1")

      val result = viewModel.reconcileDocumentReferencesForSubmission(response)

      assertFalse(result.missingReferences.isEmpty())
      assertEquals("", result.missingReferences.single().linkId)
    }

  @Test
  fun `autosaveDraftForBackground saves draft in place without locking submit and cleanup leaves zero duplicates`() =
    runTest(testDispatcher) {
      viewModel.autosaveDraftForBackground(
        registrationResponse(id = "draft-auto-1", givenName = "First"),
      )
      advanceUntilIdle()
      viewModel.autosaveDraftForBackground(
        registrationResponse(id = "draft-auto-1", givenName = "Second"),
      )
      advanceUntilIdle()

      assertFalse(viewModel.isSubmissionInFlight())
      assertFalse(viewModel.isDraftSaveInProgress())
      assertTrue(viewModel.tryStartSubmission())

      val stored =
        parseDraftResponses(parser, getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper))
      assertEquals(1, stored?.entry?.size ?: 0)
      val savedResponse = stored!!.entry.single().resource as QuestionnaireResponse
      val savedName =
        savedResponse.item
          .first { it.linkId == PATIENT_GIVEN_NAME_LINK_ID }
          .answer
          .first()
          .value
          .primitiveValue()
      assertEquals("Second", savedName)

      viewModel.removeSubmittedDraft(
        submittedResponseId = "QuestionnaireResponse/draft-auto-1",
        draftResourceId = "draft-auto-1",
      )
      advanceUntilIdle()

      val afterSubmit =
        parseDraftResponses(parser, getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper))
      assertTrue(afterSubmit?.entry.isNullOrEmpty())
    }

  @Test
  fun `autosaveDraftForBackground skips untouched form and refuses to overwrite a COMPLETED response`() =
    runTest(testDispatcher) {
      // Untouched form (no given name)
      viewModel.autosaveDraftForBackground(
        QuestionnaireResponse().apply { id = "empty-draft" },
      )
      advanceUntilIdle()
      assertTrue(getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper).isEmpty())

      // Engine already holds a COMPLETED response under that ID
      coEvery { fhirEngine.get(ResourceType.QuestionnaireResponse, "done-1") } returns
        QuestionnaireResponse().apply {
          id = "done-1"
          status = QuestionnaireResponse.QuestionnaireResponseStatus.COMPLETED
        }
      viewModel.autosaveDraftForBackground(
        registrationResponse(id = "done-1", givenName = "Asha"),
      )
      advanceUntilIdle()

      assertTrue(getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper).isEmpty())
      coVerify(exactly = 0) { defaultRepository.addOrUpdate(any(), any<QuestionnaireResponse>(), any()) }
    }

  @Test
  fun `loadDraftJsonByLogicalId restores autosaved draft JSON after process recreation`() =
    runTest(testDispatcher) {
      viewModel.autosaveDraftForBackground(
        registrationResponse(id = "draft-restore-1", givenName = "Kavita"),
      )
      advanceUntilIdle()

      val restoredJson = viewModel.loadDraftJsonByLogicalId("QuestionnaireResponse/draft-restore-1")
      assertFalse(restoredJson.isNullOrBlank())
      val parsed = parser.parseResource(restoredJson) as QuestionnaireResponse
      val givenName =
        parsed.item
          .first { it.linkId == PATIENT_GIVEN_NAME_LINK_ID }
          .answer
          .first()
          .value
          .primitiveValue()
      assertEquals("Kavita", givenName)
    }

  @Test
  fun `baseline autosave protects pre-name edits and deletes draft when cleared back to baseline`() =
    runTest(testDispatcher) {
      viewModel.configureDraftAutosaveSession(
        draftLogicalId = "draft-baseline-1",
        questionnaireId = "q-reg",
        openedFromExistingDraft = false,
        isEligible = true,
      )
      val baseline =
        QuestionnaireResponse().apply {
          id = "draft-baseline-1"
          addItem(
            QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
              linkId = "patient-address-state"
              addAnswer(
                QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
                  value = StringType("Karnataka")
                },
              )
            },
          )
        }
      viewModel.captureInitialDraftBaseline(baseline)

      // Untouched baseline is not saved.
      val untouchedResult = viewModel.flushAutosave(baseline)
      assertEquals(DraftPersistOutcome.INELIGIBLE, untouchedResult.outcome)
      assertTrue(getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper).isEmpty())

      // Pre-name edit (e.g., village or photo without given name yet) IS protected under same ID.
      val preNameEdit =
        baseline.copy().apply {
          addItem(
            QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
              linkId = "patient-address-village"
              addAnswer(
                QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
                  value = StringType("Hesaraghatta")
                },
              )
            },
          )
        }
      val savedPreName = viewModel.flushAutosave(preNameEdit)
      assertEquals(DraftPersistOutcome.SAVED, savedPreName.outcome)
      assertEquals(1, parseDraftResponses(parser, getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper))?.entry?.size)

      // Clearing back to baseline removes the empty draft so old pre-name edits never reappear.
      val clearedResult = viewModel.flushAutosave(baseline)
      assertEquals(DraftPersistOutcome.SAVED, clearedResult.outcome)
      assertTrue(clearedResult.draftDeletedAsEmpty)
      assertTrue(
        parseDraftResponses(parser, getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper))
          ?.entry
          .isNullOrEmpty(),
      )
    }

  @Test
  fun `reopened draft persists clearing of previously saved given name when other answers remain`() =
    runTest(testDispatcher) {
      val initial =
        registrationResponse(id = "draft-clear-name", givenName = "Meera").apply {
          addItem(
            QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
              linkId = "patient-address-village"
              addAnswer(
                QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
                  value = StringType("Nandi")
                },
              )
            },
          )
        }
      viewModel.saveDraftQuestionnaire(initial)
      advanceUntilIdle()

      viewModel.configureDraftAutosaveSession(
        draftLogicalId = "draft-clear-name",
        questionnaireId = "q-reg",
        openedFromExistingDraft = true,
        isEligible = true,
      )
      viewModel.captureInitialDraftBaseline(initial)

      val nameCleared =
        initial.copy().apply {
          item.first { it.linkId == PATIENT_GIVEN_NAME_LINK_ID }.answer.clear()
        }
      val result = viewModel.flushAutosave(nameCleared)
      assertEquals(DraftPersistOutcome.SAVED, result.outcome)

      val stored =
        DraftsUtils.findDraftByLogicalId(sharedPreferencesHelper, parser, "draft-clear-name")!!
      assertTrue(stored.item.first { it.linkId == PATIENT_GIVEN_NAME_LINK_ID }.answer.isEmpty())
    }

  @Test
  fun `different-author engine draft refuses overwrite and never falls through to preferences`() =
    runTest(testDispatcher) {
      coEvery { fhirEngine.get(ResourceType.QuestionnaireResponse, "other-author-1") } returns
        QuestionnaireResponse().apply {
          id = "other-author-1"
          status = QuestionnaireResponse.QuestionnaireResponseStatus.INPROGRESS
          author = org.hl7.fhir.r4.model.Reference("Practitioner/practitioner-2")
        }

      var saved = true
      viewModel.saveDraftQuestionnaire(
        registrationResponse(id = "other-author-1", givenName = "Intruder"),
      ) {
        saved = it
      }
      advanceUntilIdle()

      assertFalse(saved)
      assertTrue(getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper).isEmpty())
      coVerify(exactly = 0) { defaultRepository.addOrUpdate(any(), any()) }
    }

  @Test
  fun `corrupt drafts bundle is preserved untouched and save reports failure`() =
    runTest(testDispatcher) {
      sharedPreferencesHelper.write(SharedPreferenceKey.DRAFTS.name, "{corrupt-not-fhir-json")

      var saved = true
      viewModel.saveDraftQuestionnaire(
        registrationResponse(id = "draft-corrupt", givenName = "Asha"),
      ) {
        saved = it
      }
      advanceUntilIdle()

      assertFalse(saved)
      assertTrue(
        DraftsUtils.readDraftBundleChecked(sharedPreferencesHelper, parser) is DraftBundleReadResult.Corrupt,
      )
      assertEquals(
        "{corrupt-not-fhir-json",
        sharedPreferencesHelper.read(SharedPreferenceKey.DRAFTS.name, null),
      )
    }

  @Test
  fun `handleQuestionnaireSubmission strips internal draft owner extensions and blocks late save`() =
    runTest(testDispatcher) {
      val draft =
        registrationResponse(id = "draft-strip-1", givenName = "Asha").apply {
          addExtension(DRAFT_OWNER_TENANT_EXTENSION_URL, StringType("tenant-a"))
          addExtension(DRAFT_OWNER_SITE_EXTENSION_URL, StringType("https://site.a"))
        }
      viewModel.configureDraftAutosaveSession(
        draftLogicalId = "draft-strip-1",
        questionnaireId = "q-reg",
        openedFromExistingDraft = false,
        isEligible = true,
      )
      viewModel.flushAutosave(draft)

      val questionnaire = registrationQuestionnaire()
      val config = QuestionnaireConfig(id = "q-reg", saveDraft = true, saveQuestionnaireResponse = true)
      val extractedPatient =
        Patient().apply {
          id = "patient-strip-1"
          addName(HumanName().addGiven("Asha"))
          gender = Enumerations.AdministrativeGender.FEMALE
        }

      mockkObject(ResourceMapper)
      coEvery {
        ResourceMapper.extract(
          questionnaire = questionnaire,
          questionnaireResponse = draft,
          structureMapExtractionContext = any(),
        )
      } returns Bundle().apply { addEntry(Bundle.BundleEntryComponent().apply { resource = extractedPatient }) }

      assertTrue(viewModel.tryStartSubmission())
      viewModel.prepareCoordinatorForSubmission()
      var succeeded = false
      viewModel.handleQuestionnaireSubmission(
        questionnaire = questionnaire,
        currentQuestionnaireResponse = draft,
        questionnaireConfig = config,
        actionParameters = emptyList(),
        context = context,
        draftResourceId = "draft-strip-1",
      ) { _, _ ->
        succeeded = true
      }
      advanceUntilIdle()

      assertTrue(succeeded)
      assertTrue(draft.extension.none { it.url == DRAFT_OWNER_TENANT_EXTENSION_URL || it.url == DRAFT_OWNER_SITE_EXTENSION_URL })
      // A late autosave tick after submission must never recreate the draft.
      viewModel.autosaveDraftForBackground(registrationResponse(id = "draft-strip-1", givenName = "Asha"))
      advanceUntilIdle()
      assertTrue(
        parseDraftResponses(parser, getAllDraftsJsonFromSharedPreferences(sharedPreferencesHelper))
          ?.entry
          .isNullOrEmpty(),
      )
    }

  private fun registrationQuestionnaire() =
    Questionnaire().apply {
      id = "q-reg"
      addExtension().apply {
        url = "http://hl7.org/fhir/uv/sdc/StructureDefinition/sdc-questionnaire-targetStructureMap"
        setValue(org.hl7.fhir.r4.model.CanonicalType("StructureMap/test-map"))
      }
      addItem(
        Questionnaire.QuestionnaireItemComponent().apply {
          linkId = PATIENT_GIVEN_NAME_LINK_ID
          type = Questionnaire.QuestionnaireItemType.STRING
          required = true
        },
      )
    }

  private fun registrationResponse(id: String, givenName: String) =
    QuestionnaireResponse().apply {
      this.id = id
      addItem(
        QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
          linkId = PATIENT_GIVEN_NAME_LINK_ID
          addAnswer(
            QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
              value = StringType(givenName)
            },
          )
        },
      )
    }
}
