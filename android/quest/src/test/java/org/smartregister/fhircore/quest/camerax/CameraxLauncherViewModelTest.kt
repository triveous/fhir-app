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

package org.smartregister.fhircore.quest.camerax

import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.smartregister.fhircore.engine.util.FeatureFlagUtil
import org.smartregister.fhircore.quest.util.PostHogAnalytics
import org.smartregister.fhircore.quest.util.ScreeningTimer

/**
 * Pure unit tests for [CameraxLauncherViewModel]. No Robolectric / Hilt: the ViewModel deliberately
 * owns only Android-free logic (the AI pipeline stays frozen in the Fragment), so the camera state
 * machine, screening orchestration and result/analytics assembly are testable with plain MockK.
 */
class CameraxLauncherViewModelTest {

    private val featureFlagUtil: FeatureFlagUtil = mockk()
    private lateinit var viewModel: CameraxLauncherViewModel

    @Before
    fun setUp() {
        // ScreeningTimer / PostHogAnalytics are singletons with side effects (timers + the network
        // SDK); stub them so the unit-level logic runs in isolation.
        mockkObject(ScreeningTimer)
        mockkObject(PostHogAnalytics)
        every { ScreeningTimer.markStep(any(), any()) } just runs
        every { ScreeningTimer.incrementRetake(any()) } returns 1
        every { ScreeningTimer.incrementPhoto(any()) } returns 1
        every { PostHogAnalytics.capture(any(), any()) } just runs

        viewModel = CameraxLauncherViewModel(featureFlagUtil)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    // ───────────────────────────── state machine ─────────────────────────────

    @Test
    fun initialStateHasShutterDisabledInCaptureMode() {
        val state = viewModel.uiState.value
        assertEquals(CameraMode.CAPTURE, state.mode)
        assertFalse(state.shutterEnabled)
        assertFalse(state.isCapturing)
        assertFalse(state.flashOn)
        assertEquals(1f, state.zoomRatio)
        assertEquals(listOf(1f, 2f, 3f), state.availableZoomRatios)
        assertNull(state.capturedFilePath)
    }

    @Test
    fun onCameraBoundEnablesShutterTorchAndCaptureMode() {
        viewModel.onCameraBound()

        val state = viewModel.uiState.value
        assertEquals(CameraMode.CAPTURE, state.mode)
        assertTrue(state.shutterEnabled)
        assertTrue(state.flashOn)
    }

    @Test
    fun onCameraBindingDisablesShutter() {
        viewModel.onCameraBound()
        viewModel.onCameraBinding()

        assertFalse(viewModel.uiState.value.shutterEnabled)
    }

    @Test
    fun beginCaptureFirstCallStartsCaptureSecondCallIsRejected() {
        val first = viewModel.beginCapture()
        val second = viewModel.beginCapture()

        assertTrue(first)
        assertFalse(second)
        assertTrue(viewModel.uiState.value.isCapturing)
        assertFalse(viewModel.uiState.value.shutterEnabled)
        verify(exactly = 1) { ScreeningTimer.markStep(any(), "photo_capture_started") }
    }

    @Test
    fun onCaptureSavedSwitchesToPreviewAndComputesDuration() {
        var now = 1_000L
        viewModel.elapsedRealtimeProvider = { now }

        viewModel.beginCapture() // captureStartedMs = 1000
        now = 1_450L
        viewModel.onCaptureSaved("/data/IMG_1.jpeg") // captureSavedMs = 1450

        val state = viewModel.uiState.value
        assertEquals(CameraMode.PREVIEW, state.mode)
        assertFalse(state.shutterEnabled)
        assertFalse(state.flashOn)
        assertEquals("/data/IMG_1.jpeg", state.capturedFilePath)
        assertEquals(450L, viewModel.timeToCaptureMs)
        verify { ScreeningTimer.markStep(any(), "photo_capture_completed") }
    }

    @Test
    fun onCaptureErrorClearsCapturingFlag() {
        viewModel.beginCapture()
        viewModel.onCaptureError()

        assertFalse(viewModel.uiState.value.isCapturing)
    }

    @Test
    fun onCaptureFailedSynchronouslyReEnablesShutter() {
        viewModel.beginCapture()
        viewModel.onCaptureFailedSynchronously()

        val state = viewModel.uiState.value
        assertFalse(state.isCapturing)
        assertTrue(state.shutterEnabled)
    }

    @Test
    fun onRetakeReturnsToCaptureModeWithShutterDisabledAndIncrementsRetake() {
        viewModel.onCaptureSaved("/data/IMG_1.jpeg")
        viewModel.onRetake()

        val state = viewModel.uiState.value
        assertEquals(CameraMode.CAPTURE, state.mode)
        assertFalse(state.shutterEnabled)
        assertFalse(state.flashOn)
        assertFalse(state.isCapturing)
        assertNull(state.capturedFilePath)
        verify { ScreeningTimer.incrementRetake(any()) }
    }

    @Test
    fun toggleFlashFlipsFlashState() {
        assertFalse(viewModel.uiState.value.flashOn)
        viewModel.toggleFlash()
        assertTrue(viewModel.uiState.value.flashOn)
        viewModel.toggleFlash()
        assertFalse(viewModel.uiState.value.flashOn)
    }

    // ───────────────────────────── fixed zoom levels ─────────────────────────────

    @Test
    fun zoomLevelsAreHiddenUntilZoomIconToggled() {
        assertFalse(viewModel.uiState.value.zoomLevelsVisible)
        viewModel.onCameraBound()
        viewModel.toggleZoomLevels()
        assertTrue(viewModel.uiState.value.zoomLevelsVisible)
        viewModel.toggleZoomLevels()
        assertFalse(viewModel.uiState.value.zoomLevelsVisible)
    }

    @Test
    fun zoomIconToggleIgnoredOnPhotoPreview() {
        viewModel.onCameraBound()
        viewModel.beginCapture()
        viewModel.onCaptureSaved("/tmp/x.jpeg")
        viewModel.toggleZoomLevels()
        assertFalse(viewModel.uiState.value.zoomLevelsVisible)
    }

    @Test
    fun selectZoomRatioSwitchesBetweenFixedLevels() {
        assertTrue(viewModel.selectZoomRatio(2f))
        assertEquals(2f, viewModel.uiState.value.zoomRatio)
        assertTrue(viewModel.selectZoomRatio(3f))
        assertEquals(3f, viewModel.uiState.value.zoomRatio)
        assertTrue(viewModel.selectZoomRatio(1f))
        assertEquals(1f, viewModel.uiState.value.zoomRatio)
    }

    @Test
    fun selectZoomRatioRejectsNonFixedAndUnchangedLevels() {
        assertFalse(viewModel.selectZoomRatio(1.5f))
        assertFalse(viewModel.selectZoomRatio(4f))
        // Re-tapping the selected level is a no-op (no haptic / no camera call).
        assertFalse(viewModel.selectZoomRatio(1f))
        assertEquals(1f, viewModel.uiState.value.zoomRatio)
    }

    @Test
    fun selectZoomRatioIgnoredWhileCapturingOrPreviewing() {
        viewModel.onCameraBound()
        viewModel.beginCapture()
        assertFalse(viewModel.selectZoomRatio(2f))
        viewModel.onCaptureSaved("/tmp/x.jpeg")
        assertFalse(viewModel.selectZoomRatio(2f))
        assertEquals(1f, viewModel.uiState.value.zoomRatio)
    }

    @Test
    fun zoomLevelIsRetainedAcrossRetake() {
        viewModel.onCameraBound()
        viewModel.selectZoomRatio(2f)
        viewModel.beginCapture()
        viewModel.onCaptureSaved("/tmp/x.jpeg")
        viewModel.onRetake()
        assertEquals(2f, viewModel.uiState.value.zoomRatio)
    }

    @Test
    fun zoomRangeKeepsAllLevelsOnDigitalZoomDevices() {
        // e.g. Moto g45: digital-only zoom, max well above 3x.
        viewModel.onZoomRangeAvailable(maxZoomRatio = 8f)
        assertEquals(listOf(1f, 2f, 3f), viewModel.uiState.value.availableZoomRatios)
        // HAL float noise on a nominal 3x max must not drop the 3x level.
        viewModel.onZoomRangeAvailable(maxZoomRatio = 2.9999f)
        assertEquals(listOf(1f, 2f, 3f), viewModel.uiState.value.availableZoomRatios)
    }

    @Test
    fun zoomRangeDropsUnreachableLevelsAndFallsBackTo1x() {
        viewModel.selectZoomRatio(3f)
        viewModel.onZoomRangeAvailable(maxZoomRatio = 2.5f)
        assertEquals(listOf(1f, 2f), viewModel.uiState.value.availableZoomRatios)
        assertEquals(1f, viewModel.uiState.value.zoomRatio)
        assertFalse(viewModel.selectZoomRatio(3f))

        // A camera with no zoom at all only offers 1x.
        viewModel.onZoomRangeAvailable(maxZoomRatio = 1f)
        assertEquals(listOf(1f), viewModel.uiState.value.availableZoomRatios)
    }

    @Test
    fun zoomRangeKeepsSelectedLevelWhenStillReachable() {
        viewModel.selectZoomRatio(2f)
        viewModel.onZoomRangeAvailable(maxZoomRatio = 10f)
        assertEquals(2f, viewModel.uiState.value.zoomRatio)
    }

    @Test
    fun processingStateTogglesForSubmitOverlay() {
        assertFalse(viewModel.uiState.value.isProcessing)
        viewModel.onProcessingStarted()
        assertTrue(viewModel.uiState.value.isProcessing)
        viewModel.onProcessingFinished()
        assertFalse(viewModel.uiState.value.isProcessing)
    }

    @Test
    fun manualRotateBumpsPreviewVersionAndCountAndResetsOnRetake() {
        val meta =
            CaptureOrientationMetadata(
                hold = CaptureHold.LANDSCAPE_LEFT,
                tiltFromHoldDeg = 12,
                isFlat = false,
                orientationKnown = true,
                halExifOrientation = 1,
                canonicalTurnDeg = 270,
                appliedDeTiltDeg = -12,
            )
        viewModel.onCaptureSaved("/data/IMG_1.jpeg", meta)
        assertEquals(0, viewModel.uiState.value.previewVersion)
        assertFalse(viewModel.uiState.value.isRotating)

        viewModel.onRotateStarted()
        assertTrue(viewModel.uiState.value.isRotating)
        viewModel.onRotateFinished(rotated = true)
        assertFalse(viewModel.uiState.value.isRotating)
        assertEquals(1, viewModel.uiState.value.previewVersion)

        // Failed rotation clears busy flag without incrementing version or count.
        viewModel.onRotateStarted()
        viewModel.onRotateFinished(rotated = false)
        assertEquals(1, viewModel.uiState.value.previewVersion)

        val props =
            viewModel.buildPhotoCapturedProps(
                resultMap = null,
                qualityProps = null,
                combinedInferenceTimeMs = null,
                deviceMetrics = emptyMap(),
            )
        assertEquals("landscape_left", props[PostHogAnalytics.Props.CAPTURE_HOLD])
        assertEquals(12, props[PostHogAnalytics.Props.CAPTURE_TILT_DEG])
        assertEquals(false, props[PostHogAnalytics.Props.CAPTURE_IS_FLAT])
        assertEquals(true, props[PostHogAnalytics.Props.CAPTURE_ORIENTATION_KNOWN])
        assertEquals(1, props[PostHogAnalytics.Props.CAPTURE_HAL_EXIF_ORIENTATION])
        assertEquals(270, props[PostHogAnalytics.Props.CAPTURE_CANONICAL_TURN_DEG])
        assertEquals(-12, props[PostHogAnalytics.Props.CAPTURE_DETILT_DEG])
        assertEquals(1, props[PostHogAnalytics.Props.CAPTURE_MANUAL_ROTATE_COUNT])

        viewModel.onRetake()
        assertEquals(0, viewModel.uiState.value.previewVersion)
        val afterRetakeProps =
            viewModel.buildPhotoCapturedProps(
                resultMap = null,
                qualityProps = null,
                combinedInferenceTimeMs = null,
                deviceMetrics = emptyMap(),
            )
        assertFalse(afterRetakeProps.containsKey(PostHogAnalytics.Props.CAPTURE_HOLD))
    }

    // ───────────────────────────── feature flag ─────────────────────────────

    @Test
    fun isAiInferenceEnabledDelegatesToFeatureFlagUtil() = runBlocking {
        coEvery { featureFlagUtil.isAiInferenceEnabled() } returns true
        assertTrue(viewModel.isAiInferenceEnabled())

        coEvery { featureFlagUtil.isAiInferenceEnabled() } returns false
        assertFalse(viewModel.isAiInferenceEnabled())
    }

    // ───────────────────────────── result extras ─────────────────────────────

    @Test
    fun buildResultExtrasWithResultMapForwardsAllKeys() {
        val resultMap =
            mapOf<String, Any>(
                CameraxLauncherFragment.CAMERA_PREDICTION_KEY to "suspicious",
                CameraxLauncherFragment.CAMERA_CONFIDENCE_KEY to "82.5",
                "model6_prediction" to "suspicious",
                "model6_confidence" to "80.0",
                "model8_prediction" to "suspicious",
                "model8_confidence" to "84.0",
                "model82_prediction" to "suspicious",
                "model82_confidence" to "83.5",
            )

        val extras = viewModel.buildResultExtras(aiEnabled = true, resultMap = resultMap)

        assertEquals("suspicious", extras[CameraxLauncherFragment.CAMERA_PREDICTION_KEY])
        assertEquals("82.5", extras[CameraxLauncherFragment.CAMERA_CONFIDENCE_KEY])
        assertEquals("suspicious", extras[CameraxLauncherFragment.CAMERA_MODEL6_PREDICTION_KEY])
        assertEquals("80.0", extras[CameraxLauncherFragment.CAMERA_MODEL6_CONFIDENCE_KEY])
        assertEquals("84.0", extras[CameraxLauncherFragment.CAMERA_MODEL8_CONFIDENCE_KEY])
        assertEquals("83.5", extras[CameraxLauncherFragment.CAMERA_MODEL82_CONFIDENCE_KEY])
        assertEquals(8, extras.size)
    }

    @Test
    fun buildResultExtrasForwardsEachMemberResultUnderItsUrl() {
        val prefix = CameraxLauncherFragment.CAMERA_MEMBER_RESULT_KEY_PREFIX
        val m1 = "http://smartregister.org/ai-model-result/oral-3class-v1-m1-prediction"
        val resultMap =
            mapOf<String, Any>(
                CameraxLauncherFragment.CAMERA_PREDICTION_KEY to "low-risk-suspicious",
                CameraxLauncherFragment.CAMERA_CONFIDENCE_KEY to "70",
                "$prefix$m1" to "high-risk-suspicious",
                "model_id" to "oral-3class-v1",
            )

        val extras = viewModel.buildResultExtras(aiEnabled = true, resultMap = resultMap)

        assertEquals("high-risk-suspicious", extras["$prefix$m1"])
        assertFalse("analytics keys are not forwarded", extras.containsKey("model_id"))
    }

    @Test
    fun memberResultsAreReadInModelOrderWithoutBlanks() {
        val prefix = CameraxLauncherFragment.CAMERA_MEMBER_RESULT_KEY_PREFIX
        val base = "http://smartregister.org/ai-model-result/oral-3class-v1-"
        val extras =
            mapOf(
                "${prefix}${base}m2-confidence" to "90.0",
                "${prefix}${base}m1-prediction" to "low-risk-suspicious",
                "${prefix}${base}m2-prediction" to "non-suspicious",
                "${prefix}${base}m1-confidence" to "",
                CameraxLauncherFragment.CAMERA_PREDICTION_KEY to "low-risk-suspicious",
            )

        assertEquals(
            listOf(
                "${base}m1-prediction" to "low-risk-suspicious",
                "${base}m2-prediction" to "non-suspicious",
                "${base}m2-confidence" to "90.0",
            ),
            CameraxLauncherViewModel.memberResults(extras),
        )
    }

    @Test
    fun buildResultExtrasWithoutResultButAiEnabledEmitsBlankPredictionAndConfidence() {
        val extras = viewModel.buildResultExtras(aiEnabled = true, resultMap = null)

        assertEquals(2, extras.size)
        assertEquals("", extras[CameraxLauncherFragment.CAMERA_PREDICTION_KEY])
        assertEquals("", extras[CameraxLauncherFragment.CAMERA_CONFIDENCE_KEY])
    }

    @Test
    fun buildResultExtrasWithoutResultAndAiDisabledIsEmpty() {
        val extras = viewModel.buildResultExtras(aiEnabled = false, resultMap = null)
        assertTrue(extras.isEmpty())
    }

    // ───────────────────────────── analytics props ─────────────────────────────

    @Test
    fun buildPhotoCapturedPropsIncludesTimingQualityDeviceAndInference() {
        var now = 1_000L
        viewModel.elapsedRealtimeProvider = { now }
        viewModel.setScreeningId("scr-1")
        viewModel.beginCapture() // started = 1000
        now = 1_400L
        viewModel.onCaptureSaved("/data/IMG_1.jpeg") // saved = 1400, duration = 400
        now = 1_700L // props built at 1700 -> captureToResult = 300

        val resultMap =
            mapOf<String, Any>(
                CameraxLauncherFragment.CAMERA_PREDICTION_KEY to "suspicious",
                CameraxLauncherFragment.CAMERA_CONFIDENCE_KEY to "90",
            )

        val props =
            viewModel.buildPhotoCapturedProps(
                resultMap = resultMap,
                qualityProps = mapOf("blur_score" to 0.1),
                combinedInferenceTimeMs = 250L,
                deviceMetrics = mapOf("device_model" to "Pixel"),
            )

        assertEquals("suspicious", props[PostHogAnalytics.Props.AI_PREDICTION])
        assertEquals("90", props[PostHogAnalytics.Props.AI_CONFIDENCE])
        assertEquals("scr-1", props[PostHogAnalytics.Props.SCREENING_ID])
        assertEquals(400L, props[PostHogAnalytics.Props.TIME_TO_CAPTURE_MS])
        assertEquals(300L, props[PostHogAnalytics.Props.CAPTURE_TO_RESULT_MS])
        assertEquals(0.1, props["blur_score"])
        assertEquals("Pixel", props["device_model"])
        assertEquals(250L, props[PostHogAnalytics.Props.INFERENCE_TIME_MS])
        assertEquals(250L, props[PostHogAnalytics.Props.COMBINED_INFERENCE_TIME_MS])
    }

    @Test
    fun buildPhotoCapturedPropsOmitsInferenceTimesWhenNull() {
        val props =
            viewModel.buildPhotoCapturedProps(
                resultMap = null,
                qualityProps = null,
                combinedInferenceTimeMs = null,
                deviceMetrics = emptyMap(),
            )

        assertFalse(props.containsKey(PostHogAnalytics.Props.INFERENCE_TIME_MS))
        assertFalse(props.containsKey(PostHogAnalytics.Props.COMBINED_INFERENCE_TIME_MS))
        assertEquals("", props[PostHogAnalytics.Props.AI_PREDICTION])
        assertEquals("", props[PostHogAnalytics.Props.AI_CONFIDENCE])
    }

    // ───────────────────────────── prepare capture ─────────────────────────────

    @Test
    fun preparePhotoCaptureWithAiEnabledReturnsProcessedMessageAndCapturesEvent() {
        val resultMap =
            mapOf<String, Any>(
                CameraxLauncherFragment.CAMERA_PREDICTION_KEY to "non_suspicious",
                CameraxLauncherFragment.CAMERA_CONFIDENCE_KEY to "70",
                "model6_prediction" to "non_suspicious",
                "model6_confidence" to "70",
                "model8_prediction" to "non_suspicious",
                "model8_confidence" to "71",
                "model82_prediction" to "non_suspicious",
                "model82_confidence" to "69",
            )

        val result =
            viewModel.preparePhotoCapture(
                absolutePath = "/data/IMG_1.jpeg",
                aiEnabled = true,
                resultMap = resultMap,
                qualityProps = emptyMap(),
                combinedInferenceTimeMs = 100L,
                deviceMetrics = emptyMap(),
            )

        assertEquals("/data/IMG_1.jpeg", result.uri)
        assertEquals(CameraxLauncherViewModel.MESSAGE_IMAGE_PROCESSED, result.toastMessage)
        assertEquals("non_suspicious", result.stringExtras[CameraxLauncherFragment.CAMERA_PREDICTION_KEY])
        verify { ScreeningTimer.incrementPhoto(any()) }
        verify { PostHogAnalytics.capture(PostHogAnalytics.Events.PHOTO_CAPTURED, any()) }
    }

    @Test
    fun preparePhotoCaptureWithAiDisabledReturnsSavedMessageAndNoExtras() {
        val result =
            viewModel.preparePhotoCapture(
                absolutePath = "/data/IMG_2.jpeg",
                aiEnabled = false,
                resultMap = null,
                qualityProps = null,
                combinedInferenceTimeMs = null,
                deviceMetrics = emptyMap(),
            )

        assertEquals(CameraxLauncherViewModel.MESSAGE_IMAGE_SAVED, result.toastMessage)
        assertTrue(result.stringExtras.isEmpty())
        verify { PostHogAnalytics.capture(PostHogAnalytics.Events.PHOTO_CAPTURED, any()) }
    }

    @Test
    fun previewResultCanOnlyBeConsumedOnceForTheExactJpeg() = runBlocking {
        val analysis = PreviewAnalysis<String>()
        val state = CameraUiState(mode = CameraMode.PREVIEW, capturedFilePath = "current.jpeg")
        val first = kotlinx.coroutines.CompletableDeferred("original")
        analysis.start(state, first)
        assertNull(analysis.take(state.copy(previewVersion = 1)))

        val rotated = state.copy(previewVersion = 1)
        analysis.start(rotated, kotlinx.coroutines.CompletableDeferred("rotated"))
        assertEquals("rotated", analysis.take(rotated)?.await())
        assertNull(analysis.take(rotated))
    }

    @Test
    fun retakeRotationAndViewDestructionCancelAnyOutstandingPreviewWork() {
        val analysis = PreviewAnalysis<String>()
        val state = CameraUiState(mode = CameraMode.PREVIEW, capturedFilePath = "first.jpeg")
        listOf(
            state.copy(capturedFilePath = "second.jpeg"),
            state.copy(isRotating = true),
            state.copy(mode = CameraMode.CAPTURE),
        ).forEach { changed ->
            val work = kotlinx.coroutines.CompletableDeferred<String>()
            analysis.start(state, work)
            assertNull(analysis.take(changed))
            assertTrue(work.isCancelled)
        }
        val abandoned = kotlinx.coroutines.CompletableDeferred<String>()
        analysis.start(state, abandoned)
        analysis.discard()
        assertTrue(abandoned.isCancelled)
        assertNull(analysis.take(state))
    }
}
