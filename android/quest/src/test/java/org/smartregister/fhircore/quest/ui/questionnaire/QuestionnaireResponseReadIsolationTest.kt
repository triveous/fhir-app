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
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.fhir.datacapture.QuestionnaireFragment
import com.google.android.fhir.datacapture.R as DataCaptureR
import com.google.android.fhir.datacapture.validation.Invalid
import com.google.android.fhir.datacapture.views.QuestionnaireViewItem
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.hl7.fhir.r4.model.Coding
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.hl7.fhir.r4.model.StringType
import org.hl7.fhir.r4.model.Type
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import org.smartregister.fhircore.engine.R as EngineR
import org.smartregister.fhircore.quest.robolectric.RobolectricTest

/**
 * Draft autosave reads the response every few seconds while the user is typing, so a read must never
 * change the form. Data capture library versions before preview12-build9 deleted disabled questions
 * from the live form on every read: fields vanished on the next re-render, and Next moved on with
 * required questions unanswered. These tests run the shipped registration form against the real
 * library, so a library version with that behaviour cannot be picked up unnoticed.
 */
class QuestionnaireResponseReadIsolationTest : RobolectricTest() {

  private lateinit var activityController: ActivityController<AppCompatActivity>
  private lateinit var fragment: QuestionnaireFragment

  @Before
  fun setUp() {
    val questionnaireJson =
      ApplicationProvider.getApplicationContext<Application>()
        .assets
        .open("sample_patient_registration.json")
        .bufferedReader()
        .use { it.readText() }
    activityController =
      Robolectric.buildActivity(AppCompatActivity::class.java)
        .apply { get().setTheme(EngineR.style.AppTheme_Questionnaire) }
        .setup()
    fragment = QuestionnaireFragment.builder().setQuestionnaire(questionnaireJson).build()
    activityController
      .get()
      .supportFragmentManager
      .beginTransaction()
      .add(android.R.id.content, fragment)
      .commitNow()
    idle()
  }

  @After
  override fun tearDown() {
    super.tearDown()
    activityController.pause().stop().destroy()
  }

  @Test
  fun `repeated reads return the same response for an untouched form`() {
    val first = readResponse()
    val last = List(AUTOSAVE_READS) { readResponse() }.last()

    assertEquals(linkIds(first), linkIds(last))
    // An untouched form must keep matching its baseline, otherwise autosave creates a draft for it.
    assertEquals(
      DraftResponseFingerprint.compute(first),
      DraftResponseFingerprint.compute(last),
    )
  }

  @Test
  fun `typing after autosave reads keeps every field on the page`() {
    val fieldsBefore = displayedLinkIds()
    assertTrue(fieldsBefore.contains("patient-address-district"))

    repeat(AUTOSAVE_READS) { readResponse() }
    answer("patient-name-given", StringType("Asha"))
    awaitRender("the typed name") { displayedText("patient-name-given") == "Asha" }

    assertEquals(fieldsBefore, displayedLinkIds())
  }

  @Test
  fun `a question disabled during autosave reads appears once it is enabled`() {
    val fieldsBefore = displayedLinkIds()
    assertFalse(fieldsBefore.contains("patient-age-by-dob"))

    repeat(AUTOSAVE_READS) { readResponse() }
    answer("patient-age", optionOf("patient-age", code = "dob"))
    awaitRender("the date of birth question") {
      displayedLinkIds().contains("patient-age-by-dob")
    }

    assertEquals(
      fieldsBefore.map { if (it == "patient-age-by-years") "patient-age-by-dob" else it },
      displayedLinkIds(),
    )
  }

  @Test
  fun `next stays on the page when required fields are empty after autosave reads`() {
    answer("location-physical-type", viewItem("location-physical-type").enabledAnswerOptions[0].value)
    answer("patient-name-given", StringType("Asha"))
    answer("patient-name-family", StringType("Rao"))
    awaitRender("the typed names") { displayedText("patient-name-family") == "Rao" }
    val fieldsBefore = displayedLinkIds()

    repeat(AUTOSAVE_READS) { readResponse() }
    ShadowDialog.reset()
    fragment.requireView().findViewById<View>(DataCaptureR.id.pagination_next_button).performClick()
    awaitRender("validation errors on the same page") {
      displayedViewItem("patient-gender")?.validationResult is Invalid
    }

    assertTrue(ShadowDialog.getLatestDialog().isShowing)
    assertEquals(fieldsBefore, displayedLinkIds())
  }

  private fun readResponse(): QuestionnaireResponse = runBlocking {
    fragment.getQuestionnaireResponse()
  }

  private fun answer(linkId: String, value: Type) {
    runBlocking {
      viewItem(linkId)
        .setAnswer(
          QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().setValue(value),
        )
    }
    idle()
  }

  private fun optionOf(linkId: String, code: String): Type =
    viewItem(linkId).enabledAnswerOptions.first { (it.value as Coding).code == code }.value

  private fun viewItem(linkId: String): QuestionnaireViewItem =
    checkNotNull(displayedViewItem(linkId)) { "$linkId is not on the page: ${displayedLinkIds()}" }

  private fun displayedViewItem(linkId: String): QuestionnaireViewItem? =
    displayedViewItems().firstOrNull { it.questionnaireItem.linkId == linkId }

  private fun displayedText(linkId: String): String? =
    displayedViewItem(linkId)?.answers?.firstOrNull()?.value?.primitiveValue()

  private fun displayedLinkIds(): List<String> =
    displayedViewItems().map { it.questionnaireItem.linkId }

  /** The rows on the current page. Their wrapper type is internal to the library. */
  private fun displayedViewItems(): List<QuestionnaireViewItem> {
    val adapter =
      fragment
        .requireView()
        .findViewById<RecyclerView>(DataCaptureR.id.questionnaire_edit_recycler_view)
        .adapter as ListAdapter<*, *>
    return adapter.currentList.mapNotNull { row ->
      row.javaClass.methods
        .firstOrNull { it.returnType == QuestionnaireViewItem::class.java }
        ?.invoke(row) as? QuestionnaireViewItem
    }
  }

  private fun linkIds(response: QuestionnaireResponse): List<String> =
    response.item.flatMap { group -> listOf(group.linkId) + group.item.map { it.linkId } }

  /**
   * The library computes list changes on a background thread, so the old rows stay up for a moment.
   * Waiting for proof of the new render keeps "nothing changed" assertions from passing on them.
   */
  private fun awaitRender(description: String, isRendered: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!isRendered()) {
      if (System.nanoTime() > deadline) {
        fail("Timed out waiting for $description. On the page: ${displayedLinkIds()}")
      }
      Thread.sleep(20)
      idle()
    }
  }

  private fun idle() = shadowOf(Looper.getMainLooper()).idle()

  private companion object {
    const val AUTOSAVE_READS = 6
  }
}
