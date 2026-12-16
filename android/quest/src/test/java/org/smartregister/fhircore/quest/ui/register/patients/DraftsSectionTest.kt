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
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.util.Date
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.hl7.fhir.r4.model.StringType
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.smartregister.fhircore.quest.theme.Colors.ANTI_FLASH_WHITE
import org.smartregister.fhircore.quest.ui.register.patients.DraftsLoadState.FAILED
import org.smartregister.fhircore.quest.ui.register.patients.DraftsLoadState.LOADED
import org.smartregister.fhircore.quest.ui.register.patients.DraftsLoadState.LOADING

/** "No drafts" may only be shown when that is known to be true. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q], qualifiers = "w360dp-h420dp-xhdpi")
class DraftsSectionTest {

  @get:Rule val composeRule = createComposeRule()

  private val viewModel = mockk<RegisterViewModel>(relaxed = true)
  private var drafts by mutableStateOf(emptyList<QuestionnaireResponse>())
  private var loadState by mutableStateOf(LOADING)
  private lateinit var view: View

  @Test
  fun `loading drafts says so instead of claiming there are none`() {
    showDrafts(LOADING)

    composeRule.onNodeWithText(LOADING_TEXT).assertIsDisplayed()
    composeRule.onNodeWithText(EMPTY_TEXT).assertDoesNotExist()
    saveScreenshot("loading")
  }

  @Test
  fun `having no drafts is shown once loading has finished`() {
    showDrafts(LOADED)

    composeRule.onNodeWithText(EMPTY_TEXT).assertIsDisplayed()
    composeRule.onNodeWithText(LOADING_TEXT).assertDoesNotExist()
    saveScreenshot("empty")
  }

  @Test
  fun `a failed load offers to try again`() {
    showDrafts(FAILED)

    composeRule.onNodeWithText("Couldn’t load your drafts.").assertIsDisplayed()
    composeRule.onNodeWithText(EMPTY_TEXT).assertDoesNotExist()
    saveScreenshot("failed")

    composeRule.onNodeWithText("Try again").performClick()
    verify { viewModel.getAllDraftResponses() }
  }

  @Test
  fun `drafts stay on screen while they are refreshed`() {
    showDrafts(LOADING, draft("Asha"), draft("Meena"))

    composeRule.onNodeWithText("Asha").assertIsDisplayed()
    composeRule.onNodeWithText("Meena").assertIsDisplayed()
    composeRule.onNodeWithText(LOADING_TEXT).assertDoesNotExist()
    saveScreenshot("drafts")
  }

  private fun showDrafts(state: DraftsLoadState, vararg responses: QuestionnaireResponse) {
    loadState = state
    drafts = responses.toList()
    // A spinner never goes idle, so let the test decide when time passes.
    composeRule.mainClock.autoAdvance = false
    composeRule.setContent {
      view = LocalView.current
      Box(modifier = Modifier.fillMaxSize().background(ANTI_FLASH_WHITE).padding(16.dp)) {
        ShowDrafts(
          modifier = Modifier,
          drafts = drafts,
          loadState = loadState,
          viewModel = viewModel,
          onDeleteResponse = { _, _ -> },
          onEditResponse = {},
          allDraftsSize = drafts.size,
        )
      }
    }
    composeRule.mainClock.advanceTimeBy(700)
  }

  private fun draft(givenName: String) =
    QuestionnaireResponse().apply {
      id = givenName
      meta.lastUpdated = Date(0)
      addItem().addItem().apply {
        linkId = "patient-name-given"
        addAnswer().value = StringType(givenName)
      }
    }

  /** Set DRAFTS_SCREENSHOTS to a folder to get a picture of every state. */
  private fun saveScreenshot(name: String) {
    val dir = System.getenv("DRAFTS_SCREENSHOTS") ?: return
    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
    composeRule.runOnUiThread { view.draw(Canvas(bitmap)) }
    File(dir).mkdirs()
    File(dir, "$name.png").outputStream().use {
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
    }
  }

  private companion object {
    const val LOADING_TEXT = "Loading drafts …"
    const val EMPTY_TEXT = "you don't have any saved drafts"
  }
}
