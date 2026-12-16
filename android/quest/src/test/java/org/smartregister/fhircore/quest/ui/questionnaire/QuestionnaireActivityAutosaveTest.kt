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

package org.smartregister.fhircore.quest.ui.questionnaire

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.view.View
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import ca.uhn.fhir.context.FhirContext
import com.google.android.fhir.FhirEngine
import com.google.android.fhir.datacapture.DataCaptureConfig
import com.google.android.fhir.datacapture.QuestionnaireFragment
import com.google.android.fhir.datacapture.R as DataCaptureR
import com.google.android.fhir.datacapture.views.QuestionnaireViewItem
import com.google.android.fhir.db.ResourceNotFoundException
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.time.Duration
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import org.hl7.fhir.r4.model.Attachment
import org.hl7.fhir.r4.model.CodeType
import org.hl7.fhir.r4.model.Coding
import org.hl7.fhir.r4.model.Questionnaire
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.hl7.fhir.r4.model.ResourceType
import org.hl7.fhir.r4.model.StringType
import org.hl7.fhir.r4.model.Type
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.smartregister.fhircore.engine.configuration.ConfigurationRegistry
import org.smartregister.fhircore.engine.configuration.QuestionnaireConfig
import org.smartregister.fhircore.engine.data.local.DefaultRepository
import org.smartregister.fhircore.engine.util.DefaultDispatcherProvider
import org.smartregister.fhircore.engine.util.DispatcherProvider
import org.smartregister.fhircore.engine.util.SharedPreferenceKey
import org.smartregister.fhircore.engine.util.SharedPreferencesHelper
import org.smartregister.fhircore.engine.util.extension.decodeResourceFromString
import org.smartregister.fhircore.quest.QuestApplication
import org.smartregister.fhircore.quest.R
import org.smartregister.fhircore.quest.app.fakes.Faker
import org.smartregister.fhircore.quest.robolectric.RobolectricTest
import org.smartregister.fhircore.quest.util.DraftsUtils

/** Drives the real activity with the shipped registration form and the real autosave loop. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltAndroidTest
class QuestionnaireActivityAutosaveTest : RobolectricTest() {

  @get:Rule(order = 0) var hiltRule = HiltAndroidRule(this)

  @Inject lateinit var sharedPreferencesHelper: SharedPreferencesHelper

  @Inject lateinit var testDispatcherProvider: DispatcherProvider

  @Inject lateinit var engine: FhirEngine

  @BindValue lateinit var defaultRepository: DefaultRepository

  @BindValue
  val configurationRegistry: ConfigurationRegistry = Faker.buildTestConfigurationRegistry()

  private val parser = FhirContext.forR4Cached().newJsonParser()
  private val questionnaireConfig =
    QuestionnaireConfig(id = "registration", title = "Patient registration", saveDraft = true)
  private lateinit var controller: ActivityController<QuestionnaireActivity>
  private lateinit var questionnaire: Questionnaire

  @Before
  fun setUp() {
    // Run the activity on the real main looper: the shared unconfined test dispatcher runs posted
    // work immediately, which hides anything that is lost between onPause() and onDestroy().
    Dispatchers.resetMain()
    hiltRule.inject()
    questionnaire =
      ApplicationProvider.getApplicationContext<Application>()
        .assets
        .open("sample_patient_registration.json")
        .bufferedReader()
        .use { it.readText() }
        .decodeResourceFromString()
    coEvery { engine.get(any(), any()) } answers
      {
        if (firstArg<ResourceType>() == ResourceType.Questionnaire) {
          questionnaire.copy()
        } else {
          throw ResourceNotFoundException(firstArg<ResourceType>().name, secondArg())
        }
      }
    coEvery { engine.search<QuestionnaireResponse>(any()) } returns emptyList()
    defaultRepository =
      mockk(relaxUnitFun = true) {
        every { dispatcherProvider } returns testDispatcherProvider
        every { fhirEngine } returns engine
      }
    DraftStorageGate.resetForTesting()
    sharedPreferencesHelper.remove(SharedPreferenceKey.DRAFTS.name)
  }

  @After
  override fun tearDown() {
    super.tearDown()
    if (this::controller.isInitialized) runCatching { controller.pause().stop().destroy() }
    sharedPreferencesHelper.remove(SharedPreferenceKey.DRAFTS.name)
    dataCaptureConfig().questionnaireItemViewHolderFactoryMatchersProviderFactory = null
    Thread.currentThread().setUncaughtExceptionHandler(null)
  }

  @Test
  fun `autosave saves typed answers and leaves the form as it was`() {
    openForm()
    val fieldsBefore = displayedLinkIds()

    passAutosaveTicks(3)
    assertNull("An untouched form must not become a draft", savedDraft())

    type("patient-name-given", "Asha")
    passAutosaveTicks(5)
    type("patient-address-village", "Hesaraghatta")
    passAutosaveTicks(1)

    assertEquals("Asha", savedDraft()?.textAnswer("patient-name-given"))
    assertEquals("Hesaraghatta", savedDraft()?.textAnswer("patient-address-village"))
    assertEquals(fieldsBefore, displayedLinkIds())
  }

  @Test
  fun `undoing an edit after process death keeps the restored draft`() {
    openForm()
    type("patient-name-given", "Asha")
    passAutosaveTicks(1)
    assertNotNull(savedDraft())
    val savedState = Bundle()
    controller.pause().stop().saveInstanceState(savedState).destroy()

    openForm(savedState)
    assertEquals("Asha", displayedText("patient-name-given"))
    passAutosaveTicks(1)
    type("patient-address-village", "Hesaraghatta")
    passAutosaveTicks(1)
    type("patient-address-village", null)
    passAutosaveTicks(1)

    assertEquals("Asha", savedDraft()?.textAnswer("patient-name-given"))
  }

  @Test
  fun `submit saves the latest answers before processing them`() {
    openForm()
    type("patient-name-given", "Asha")

    // No autosave tick has passed, so only the checkpoint taken by the submission can save this.
    controller
      .get()
      .supportFragmentManager
      .setFragmentResult(QuestionnaireFragment.SUBMIT_REQUEST_KEY, Bundle.EMPTY)
    idle()

    assertEquals("Asha", savedDraft()?.textAnswer("patient-name-given"))
  }

  @Test
  fun `answers typed just before the activity is recreated are kept`() {
    openForm()
    // The real provider posts to the main looper, as on a device.
    controller.get().dispatcherProvider = DefaultDispatcherProvider()
    type("patient-name-given", "Asha")
    val saveMayFinish = CompletableDeferred<Unit>()
    var responseReads = 0
    coEvery { engine.get(ResourceType.QuestionnaireResponse, any()) } coAnswers
      {
        // The first read belongs to the save started by onPause(); later ones to the restore.
        if (responseReads++ == 0) saveMayFinish.await()
        throw ResourceNotFoundException(ResourceType.QuestionnaireResponse.name, secondArg())
      }

    controller.recreate()
    await("the restore to start") { responseReads > 1 }
    saveMayFinish.complete(Unit)
    awaitForm()

    assertEquals("Asha", displayedText("patient-name-given"))
  }

  @Test
  fun `deleting a photo keeps the form open and removes only that photo`() {
    questionnaire = photoForm()
    useAppWidgets()
    openForm()
    answer("smokes", Coding("http://example.org/answers", "yes", "Yes"))
    answer("photo-1", photo("photo-1.jpg", documentId = "doc-1"))
    answer("photo-2", photo("photo-2.jpg", documentId = "doc-2"))
    passAutosaveTicks(1)
    assertEquals(listOf("doc-1", "doc-2"), savedDraft()?.photoDocumentIds())

    val crashes = recordCrashes()
    displayedRow("photo-1").findViewById<View>(R.id.photo_delete).performClick()
    await("the photo to be deleted") {
      passTime()
      savedDraft()?.photoDocumentIds() == listOf("doc-2")
    }
    repeat(10) { passTime() }

    assertEquals(emptyList<Throwable>(), crashes)

    assertEquals(listOf("smokes", "photo-1", "photo-2"), displayedLinkIds())
    assertFalse(controller.get().isFinishing)
    assertNotNull(displayedViewItem("smokes")?.answers?.firstOrNull())
  }

  @Test
  fun `scrolling a photo away while its deletion is still saving keeps the form open`() {
    questionnaire = photoForm()
    useAppWidgets()
    openForm()
    answer("photo-1", photo("photo-1.jpg", documentId = "doc-1"))
    answer("photo-2", photo("photo-2.jpg", documentId = "doc-2"))
    passAutosaveTicks(1)
    val row = displayedRow("photo-1")
    val saveMayFinish = CompletableDeferred<Unit>()
    var saveStarted = false
    coEvery { engine.get(ResourceType.QuestionnaireResponse, any()) } coAnswers
      {
        saveStarted = true
        saveMayFinish.await()
        throw ResourceNotFoundException(ResourceType.QuestionnaireResponse.name, secondArg())
      }

    val crashes = recordCrashes()
    row.findViewById<View>(R.id.photo_delete).performClick()
    await("the deletion to start saving") {
      passTime()
      saveStarted
    }
    formList()!!.run {
      scrollToPosition(displayedLinkIds().indexOf("photo-2"))
      layout(0, 0, 1080, 1)
    }
    assertNull("The row should have left the list", row.parent)
    saveMayFinish.complete(Unit)
    await("the photo to be deleted") {
      passTime()
      savedDraft()?.photoDocumentIds() == listOf("doc-2")
    }
    repeat(10) { passTime() }

    assertEquals(emptyList<Throwable>(), crashes)
  }

  /** Errors that would have closed the app. Without this the test carries on and passes. */
  private fun recordCrashes(): List<Throwable> {
    val crashes = mutableListOf<Throwable>()
    Thread.currentThread().setUncaughtExceptionHandler { _, error -> crashes += error }
    return crashes
  }

  /** [QuestApplication] registers the app's own widgets, but these tests run without it. */
  private fun useAppWidgets() {
    dataCaptureConfig().questionnaireItemViewHolderFactoryMatchersProviderFactory =
      QuestionnaireItemViewHolderFactoryMatchersProviderFactoryImpl
  }

  /** The library keeps its configuration internal. */
  private fun dataCaptureConfig(): DataCaptureConfig {
    val holder = Class.forName("com.google.android.fhir.datacapture.DataCapture")
    val getter = holder.declaredMethods.single { it.returnType == DataCaptureConfig::class.java }
    getter.isAccessible = true
    return getter.invoke(
      holder.getField("INSTANCE").get(null),
      ApplicationProvider.getApplicationContext<Application>(),
    ) as DataCaptureConfig
  }

  private fun photoForm() =
    Questionnaire().apply {
      id = "registration"
      addSubjectType("Patient")
      addItem().apply {
        linkId = "smokes"
        text = "Do you smoke?"
        type = Questionnaire.QuestionnaireItemType.CHOICE
        addAnswerOption().value = Coding("http://example.org/answers", "yes", "Yes")
        addAnswerOption().value = Coding("http://example.org/answers", "no", "No")
      }
      listOf("photo-1", "photo-2").forEach { photoLinkId ->
        addItem().apply {
          linkId = photoLinkId
          text = photoLinkId
          type = Questionnaire.QuestionnaireItemType.ATTACHMENT
          addExtension("http://hl7.org/fhir/StructureDefinition/mimeType", CodeType("image/*"))
        }
      }
    }

  private fun photo(title: String, documentId: String) =
    Attachment().apply {
      contentType = "image/jpeg"
      this.title = title
      url = "http://example.org/fhir/DocumentReference/$documentId/\$binary-access-read"
    }

  private fun QuestionnaireResponse.photoDocumentIds(): List<String> =
    item.mapNotNull { row ->
      (row.answer.firstOrNull()?.value as? Attachment)
        ?.url
        ?.substringAfter("DocumentReference/")
        ?.substringBefore("/")
    }

  private fun answer(linkId: String, value: Type) {
    val viewItem =
      checkNotNull(displayedViewItem(linkId)) { "$linkId is not on: ${displayedLinkIds()}" }
    runBlocking {
      viewItem.setAnswer(
        QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().setValue(value),
      )
    }
    await("$linkId to be answered") { displayedViewItem(linkId)?.answers?.isNotEmpty() == true }
  }

  private fun displayedRow(linkId: String): View {
    val position = displayedLinkIds().indexOf(linkId)
    var row: View? = null
    await("the row of $linkId") {
      val list = formList()
      list?.measure(
        View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(8000, View.MeasureSpec.EXACTLY),
      )
      list?.layout(0, 0, 1080, 8000)
      row = list?.findViewHolderForAdapterPosition(position)?.itemView
      row != null
    }
    return row!!
  }

  private fun openForm(savedState: Bundle? = null) {
    controller =
      Robolectric.buildActivity(
        QuestionnaireActivity::class.java,
        Intent().putExtras(QuestionnaireActivity.intentBundle(questionnaireConfig, emptyList())),
      )
    controller.create(savedState).start().resume().visible()
    awaitForm()
  }

  private fun awaitForm() = await("the form") { displayedLinkIds().isNotEmpty() }

  private fun type(linkId: String, text: String?) {
    val viewItem =
      checkNotNull(displayedViewItem(linkId)) { "$linkId is not on: ${displayedLinkIds()}" }
    runBlocking {
      if (text == null) {
        viewItem.clearAnswer()
      } else {
        viewItem.setAnswer(
          QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent()
            .setValue(StringType(text)),
        )
      }
    }
    await("$linkId to show $text") { displayedText(linkId) == text }
  }

  private fun passAutosaveTicks(count: Int) {
    repeat(count) {
      shadowOf(Looper.getMainLooper())
        .idleFor(Duration.ofMillis(controller.get().autosaveIntervalMs))
    }
    idle()
  }

  /** Lets work that pauses, or that runs on another thread, carry on. */
  private fun passTime() {
    Thread.sleep(20)
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
  }

  private fun savedDraft(): QuestionnaireResponse? =
    DraftsUtils.findDraftByLogicalId(
      sharedPreferencesHelper,
      parser,
      controller.get().currentDraftLogicalId(),
    )

  private fun QuestionnaireResponse.textAnswer(linkId: String): String? =
    item
      .flatMap { it.item }
      .firstOrNull { it.linkId == linkId }
      ?.answer
      ?.firstOrNull()
      ?.value
      ?.primitiveValue()

  private fun displayedText(linkId: String): String? =
    displayedViewItem(linkId)?.answers?.firstOrNull()?.value?.primitiveValue()

  private fun displayedLinkIds(): List<String> =
    displayedViewItems().map { it.questionnaireItem.linkId }

  private fun displayedViewItem(linkId: String): QuestionnaireViewItem? =
    displayedViewItems().firstOrNull { it.questionnaireItem.linkId == linkId }

  /** The rows on the current page. Their wrapper type is internal to the library. */
  private fun displayedViewItems(): List<QuestionnaireViewItem> {
    val adapter = formList()?.adapter as? ListAdapter<*, *> ?: return emptyList()
    return adapter.currentList.mapNotNull { row ->
      row.javaClass.methods
        .firstOrNull { it.returnType == QuestionnaireViewItem::class.java }
        ?.invoke(row) as? QuestionnaireViewItem
    }
  }

  private fun formList(): RecyclerView? =
    controller
      .get()
      .supportFragmentManager
      .findFragmentByTag(QuestionnaireActivity.QUESTIONNAIRE_FRAGMENT_TAG)
      ?.view
      ?.findViewById(DataCaptureR.id.questionnaire_edit_recycler_view)

  private fun await(description: String, condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
    while (!condition()) {
      if (System.nanoTime() > deadline) {
        fail("Timed out waiting for $description. On the page: ${displayedLinkIds()}")
      }
      Thread.sleep(20)
      idle()
    }
  }

  private fun idle() = shadowOf(Looper.getMainLooper()).idle()
}
