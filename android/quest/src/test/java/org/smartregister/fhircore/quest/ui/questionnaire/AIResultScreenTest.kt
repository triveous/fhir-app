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
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.smartregister.fhircore.quest.R
import org.smartregister.fhircore.quest.ml.ResultScreenStyle

/** The bottom button must stay fully on screen on every screen size, font size and language. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q], qualifiers = "w1400dp-h1400dp-xhdpi")
class AIResultScreenTest(
  private val style: ResultScreenStyle,
  private val window: Window,
) {

  @get:Rule val composeRule = createComposeRule()

  private lateinit var view: View
  private lateinit var context: Context

  @Test
  fun bottomButtonIsNeverCropped() {
    showScreen(photoCount = 3)

    System.getenv("AI_RESULT_SCREENSHOTS")?.let { saveScreenshot(it) }

    val windowBounds = composeRule.onNodeWithTag(WINDOW).getUnclippedBoundsInRoot()
    val labels =
      when {
        isSuspicious -> listOf(context.getString(R.string.done_upper))
        style == ResultScreenStyle.BLUE ->
          listOf(context.getString(R.string.ai_result_refer_case), context.getString(R.string.ai_result_done))
        else -> listOf(context.getString(R.string.refer_case), context.getString(R.string.done_upper))
      }
    labels.forEach { label ->
      val button = composeRule.onNode(hasText(label) and hasClickAction()).assertIsDisplayed().getUnclippedBoundsInRoot()
      assertTrue("$label is cut off: $button in $windowBounds", button.bottom <= windowBounds.bottom)
      assertTrue("$label is squeezed: ${button.height}", button.height >= 48.dp)
      val textNode = composeRule.onNodeWithText(label, useUnmergedTree = true)
      val text = textNode.getUnclippedBoundsInRoot()
      assertTrue("$label text overflows its button: $text in $button", text.top >= button.top && text.bottom <= button.bottom)
      val layouts = mutableListOf<TextLayoutResult>()
      textNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
      assertEquals("$label is broken over lines", 1, layouts.single().lineCount)
    }
    val lesions = composeRule.onNodeWithText(context.getString(R.string.ai_detected_lesions))
    if (style == ResultScreenStyle.BLUE) {
      lesions.assertDoesNotExist()
    } else {
      lesions.performScrollTo().assertIsDisplayed()
    }

    val title =
      composeRule
        .onNodeWithText(context.getString(if (isSuspicious) R.string.add_patient else R.string.ai_result_title))
        .getUnclippedBoundsInRoot()
    val back = composeRule.onNodeWithContentDescription("Back").getUnclippedBoundsInRoot()
    assertEquals("Title is not centred in the app bar", (back.top + back.bottom).value, (title.top + title.bottom).value, 2f)
  }

  @Test
  fun aSingleLesionPhotoSpansTheWidthWithoutStretching() {
    assumeTrue(isSuspicious && window.name in setOf("figma", "tablet") && window.language == "en")
    showScreen(photoCount = 1)
    System.getenv("AI_RESULT_SCREENSHOTS")?.let { saveScreenshot(it, "-single-photo") }

    val photo = composeRule.onNodeWithTag(LESION_PHOTO_TAG).getUnclippedBoundsInRoot()
    val expectedWidth = minOf(window.widthDp - 32, 480).toFloat()
    assertEquals(expectedWidth, photo.width.value, 1f)
    assertEquals("photo is not centred", window.widthDp / 2f, (photo.left + photo.right).value / 2, 1f)
    assertEquals("photo frame changed shape", 264f / 237f, photo.width.value / photo.height.value, 0.01f)
  }

  private val isSuspicious
    get() = style != ResultScreenStyle.BLUE && style != ResultScreenStyle.LEGACY_NON_SUSPICIOUS

  private fun showScreen(photoCount: Int) {
    val images =
      (1..photoCount).map { i ->
        File.createTempFile("lesion$i", ".png").apply { deleteOnExit() }.also { file ->
          val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFFB06A6A.toInt()) }
          file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }.absolutePath
      }

    composeRule.setContent {
      view = LocalView.current
      context = LocalContext.current.createConfigurationContext(
        Configuration(LocalConfiguration.current).apply { setLocale(Locale(window.language)) }
      )
      val density = LocalDensity.current
      CompositionLocalProvider(
        LocalContext provides context,
        LocalDensity provides Density(density.density, window.fontScale),
      ) {
        Box(Modifier.requiredSize(window.widthDp.dp, window.heightDp.dp).testTag(WINDOW)) {
          AIResultScreen(
            isSuspicious = isSuspicious,
            suspiciousImages = if (isSuspicious) images else emptyList(),
            screenStyle = style,
            onClose = {},
            onRefer = {},
          )
        }
      }
    }
    composeRule.waitForIdle()
  }

  /** Set AI_RESULT_SCREENSHOTS to a folder to get a picture of every case. */
  private fun saveScreenshot(dir: String, suffix: String = "") {
    val scale = view.resources.displayMetrics.density
    val bitmap =
      Bitmap.createBitmap(
        (window.widthDp * scale).toInt(),
        (window.heightDp * scale).toInt(),
        Bitmap.Config.ARGB_8888,
      )
    composeRule.runOnIdle { view.draw(Canvas(bitmap)) }
    File(dir).mkdirs()
    File(dir, "$style-$window$suffix.png").outputStream().use {
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
    }
  }

  data class Window(val name: String, val widthDp: Int, val heightDp: Int, val fontScale: Float = 1f, val language: String = "en") {
    override fun toString() = "$name-${widthDp}x$heightDp-font$fontScale-$language"
  }

  companion object {
    private const val WINDOW = "window"

    /** Space the activity gets: screen minus the system bars. */
    private val WINDOWS =
      listOf(
        Window("tiny", 320, 426),
        Window("small", 320, 544),
        Window("figma", 360, 616),
        Window("samsung-a-3button", 360, 668),
        Window("samsung-a-large-text", 360, 668, 1.3f),
        Window("samsung-zoomed", 320, 590, 1.5f),
        Window("fold-cover", 280, 630),
        Window("tall", 412, 860),
        Window("max-text", 360, 720, 2f),
        Window("split-screen", 360, 330),
        Window("landscape", 720, 320),
        Window("tablet", 800, 1200),
        Window("figma", 360, 616, language = "hi"),
        Window("samsung-zoomed", 320, 590, 1.5f, "hi"),
      )

    @JvmStatic
    @ParameterizedRobolectricTestRunner.Parameters(name = "{0} {1}")
    fun params() = ResultScreenStyle.values().flatMap { s -> WINDOWS.map { arrayOf<Any>(s, it) } }
  }
}
