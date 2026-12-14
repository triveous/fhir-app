package org.smartregister.fhircore.quest.camerax

import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.smartregister.fhircore.engine.util.FeatureFlagUtil
import org.smartregister.fhircore.quest.ml.ModelCatalog
import org.smartregister.fhircore.quest.util.PostHogAnalytics
import org.smartregister.fhircore.quest.util.ScreeningTimer
import javax.inject.Inject

/** Which screen the camera dialog is showing. */
enum class CameraMode {
    /** Live camera preview with the shutter + controls. */
    CAPTURE,

    /** The just-captured still being previewed with retake / select. */
    PREVIEW,
}

/**
 * Single source of truth for everything the camera dialog renders. The Fragment observes this and
 * applies it to views/hardware; it never mutates UI state ad-hoc. Keeping it as one immutable value
 * is what closed the original retake race — the shutter is only ever enabled by an explicit state
 * transition (camera bound), never imperatively from a handler running ahead of the async bind.
 */
data class CameraUiState(
    val mode: CameraMode = CameraMode.CAPTURE,
    val shutterEnabled: Boolean = false,
    val isCapturing: Boolean = false,
    val flashOn: Boolean = false,
    /**
     * The selected fixed zoom level (one of [CameraxLauncherViewModel.ZOOM_LEVELS]). Zoom is only
     * changed through the 1x / 2x / 3x control; pinch-to-zoom is disabled so captures use a
     * consistent magnification. Starts at 1x for every new photo and is kept across a retake.
     */
    val zoomRatio: Float = CameraxLauncherViewModel.DEFAULT_ZOOM_RATIO,
    /** The fixed zoom levels this camera can actually reach (levels above its max are dropped). */
    val availableZoomRatios: List<Float> = CameraxLauncherViewModel.ZOOM_LEVELS,
    /** Whether the 1x / 2x / 3x options are shown; they stay hidden behind the zoom icon. */
    val zoomLevelsVisible: Boolean = false,
    val capturedFilePath: String? = null,
    // Incremented whenever the captured file is rotated in place on the preview screen so the
    // Fragment knows to reload the same path without hitting a stale Glide cache entry.
    val previewVersion: Int = 0,
    // True while an in-place 90° manual rotation is running on IO.
    val isRotating: Boolean = false,
    // True while the selected photo is being processed/saved on submit. The Fragment shows a
    // blocking "processing" overlay so the user knows work is happening and can't submit twice.
    val isProcessing: Boolean = false,
)

/**
 * A single in-flight or completed analysis owned by the camera view. Only the exact JPEG revision
 * that was reviewed can consume it. A retake changes path, a rotation changes version at that path.
 * All calls are made on the UI thread. Cancelling a native forward pass may take until it returns,
 * so drop the reference immediately and never let the worker publish a result on its own.
 */
internal class PreviewAnalysis<T> {
    private var pending: Deferred<T>? = null
    private var path: String? = null
    private var version = 0

    fun start(state: CameraUiState, work: Deferred<T>) {
        discard()
        path = state.capturedFilePath
        version = state.previewVersion
        pending = work
    }

    fun take(state: CameraUiState): Deferred<T>? {
        if (state.mode != CameraMode.PREVIEW || state.isRotating || path == null ||
            state.capturedFilePath != path || state.previewVersion != version
        ) {
            discard()
            return null
        }
        val work = pending
        pending = null
        path = null
        return work?.takeUnless { it.isCancelled }
    }

    fun discard() {
        pending?.cancel()
        pending = null
        path = null
    }
}

/** Device hold and canonicalization details recorded for a single captured photo. */
data class CaptureOrientationMetadata(
    val hold: CaptureHold,
    val tiltFromHoldDeg: Int?,
    val isFlat: Boolean,
    val orientationKnown: Boolean,
    val halExifOrientation: Int,
    val canonicalTurnDeg: Int,
    val appliedDeTiltDeg: Int = 0,
)

/** Result of preparing a captured photo for hand-off back to the questionnaire. */
data class PhotoCaptureResult(
    val uri: String,
    /** String extras (prediction / confidence / per-model results) for the fragment-result bundle. */
    val stringExtras: Map<String, String>,
    val toastMessage: String,
)

/**
 * Holds the camera dialog's UI state and the non-AI orchestration around a capture: the camera
 * state machine, screening timing/analytics, the feature-flag gate, and assembly of the
 * fragment-result bundle + capture analytics props.
 *
 * The AI inference pipeline (model loading, OpenCV pre-processing, the PyTorch forward passes and
 * ensemble logic) is intentionally NOT here — it stays frozen in [CameraxLauncherFragment]. This
 * ViewModel only consumes the already-computed inference output (a plain result map) when building
 * the bundle and analytics, so the inference behavior is unchanged and this logic stays unit
 * testable without any Android / AI dependencies.
 */
@HiltViewModel
class CameraxLauncherViewModel
@Inject
constructor(
    private val featureFlagUtil: FeatureFlagUtil,
) : ViewModel() {

    /**
     * Indirection over [SystemClock.elapsedRealtime] so timing math is unit testable without
     * Robolectric. Tests override this to drive deterministic capture durations.
     */
    @set:VisibleForTesting
    var elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() }

    private val _uiState = MutableStateFlow(CameraUiState())
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    private var screeningId: String? = null
    private var captureStartedMs: Long? = null
    private var captureSavedMs: Long? = null
    private var captureOrientationMetadata: CaptureOrientationMetadata? = null
    private var manualRotateCount: Int = 0

    @get:VisibleForTesting
    var timeToCaptureMs: Long? = null
        private set

    fun setScreeningId(id: String?) {
        screeningId = id
    }

    fun screeningId(): String? = screeningId

    suspend fun isAiInferenceEnabled(): Boolean = featureFlagUtil.isAiInferenceEnabled()

    // ───────────────────────────── camera state machine ─────────────────────────────

    /** Camera is (re)binding asynchronously; the shutter must not fire until [onCameraBound]. */
    fun onCameraBinding() {
        _uiState.update { it.copy(shutterEnabled = false) }
    }

    /** Camera bound and ready: enable the shutter, return to capture mode, torch on. */
    fun onCameraBound() {
        _uiState.update {
            it.copy(mode = CameraMode.CAPTURE, shutterEnabled = true, flashOn = true)
        }
    }

    /**
     * Marks the start of a capture.
     *
     * @return true if the capture may proceed, false if one is already in flight (the original
     *   `isCapturing` re-entrancy guard).
     */
    fun beginCapture(): Boolean {
        if (_uiState.value.isCapturing) return false
        captureStartedMs = elapsedRealtimeProvider()
        ScreeningTimer.markStep(screeningId, STEP_PHOTO_CAPTURE_STARTED)
        _uiState.update { it.copy(isCapturing = true, shutterEnabled = false) }
        return true
    }

    /** The photo was written to [absolutePath]; switch to preview and record capture duration. */
    fun onCaptureSaved(
        absolutePath: String,
        orientationMetadata: CaptureOrientationMetadata? = null,
    ) {
        val savedMs = elapsedRealtimeProvider()
        captureSavedMs = savedMs
        timeToCaptureMs = savedMs - (captureStartedMs ?: savedMs)
        captureOrientationMetadata = orientationMetadata
        manualRotateCount = 0
        ScreeningTimer.markStep(screeningId, STEP_PHOTO_CAPTURE_COMPLETED)
        _uiState.update {
            it.copy(
                mode = CameraMode.PREVIEW,
                shutterEnabled = false,
                flashOn = false,
                capturedFilePath = absolutePath,
                previewVersion = 0,
                isRotating = false,
            )
        }
    }

    /** Manual 90° rotation started on the review screen. */
    fun onRotateStarted() {
        _uiState.update { it.copy(isRotating = true) }
    }

    /** Manual 90° rotation completed; bumps [CameraUiState.previewVersion] when [rotated] is true. */
    fun onRotateFinished(rotated: Boolean) {
        if (rotated) {
            manualRotateCount += 1
        }
        _uiState.update {
            it.copy(
                isRotating = false,
                previewVersion = if (rotated) it.previewVersion + 1 else it.previewVersion,
            )
        }
    }

    /** Async capture failed; the Fragment rebinds the camera (which re-enables the shutter). */
    fun onCaptureError() {
        _uiState.update { it.copy(isCapturing = false) }
    }

    /** Capture threw synchronously before dispatch; re-enable the shutter so the user can retry. */
    fun onCaptureFailedSynchronously() {
        _uiState.update { it.copy(isCapturing = false, shutterEnabled = true) }
    }

    /**
     * User chose to retake; return to capture mode. Shutter is re-enabled on the next bind. The
     * selected zoom level is deliberately kept, so the retake is framed the same way as the photo
     * it replaces; a new photo (a new camera dialog) always starts at 1x.
     */
    fun onRetake() {
        ScreeningTimer.incrementRetake(screeningId)
        captureOrientationMetadata = null
        manualRotateCount = 0
        _uiState.update {
            it.copy(
                mode = CameraMode.CAPTURE,
                isCapturing = false,
                shutterEnabled = false,
                flashOn = false,
                capturedFilePath = null,
                previewVersion = 0,
                isRotating = false,
            )
        }
    }

    fun toggleFlash() {
        _uiState.update { it.copy(flashOn = !it.flashOn) }
    }

    /** Zoom icon tapped: show or hide the 1x / 2x / 3x options. Only on the live preview. */
    fun toggleZoomLevels() {
        if (_uiState.value.mode != CameraMode.CAPTURE) return
        _uiState.update { it.copy(zoomLevelsVisible = !it.zoomLevelsVisible) }
    }

    /**
     * User picked a fixed zoom level. Ignored while not on the live preview or while a capture is
     * in flight (so the photo being taken can't change magnification mid-capture), and for levels
     * this camera can't reach.
     *
     * @return true if the selection changed (the Fragment uses this for haptic feedback).
     */
    fun selectZoomRatio(ratio: Float): Boolean {
        val state = _uiState.value
        if (state.mode != CameraMode.CAPTURE || state.isCapturing) return false
        if (ratio !in state.availableZoomRatios || ratio == state.zoomRatio) return false
        _uiState.update { it.copy(zoomRatio = ratio) }
        return true
    }

    /**
     * The bound camera reported its zoom range. Keeps only the fixed levels it can reach; 1x is
     * always offered. Digital-only zoom (e.g. Moto g45) reports a max well above 3x, so all three
     * levels stay. If the selected level is no longer reachable, fall back to 1x.
     */
    fun onZoomRangeAvailable(maxZoomRatio: Float) {
        val available =
            ZOOM_LEVELS.filter { it == DEFAULT_ZOOM_RATIO || it <= maxZoomRatio + ZOOM_RATIO_TOLERANCE }
        _uiState.update {
            it.copy(
                availableZoomRatios = available,
                zoomRatio = if (it.zoomRatio in available) it.zoomRatio else DEFAULT_ZOOM_RATIO,
            )
        }
    }

    /** Submit tapped: the photo is being processed/saved. Blocks re-submits and shows progress. */
    fun onProcessingStarted() {
        _uiState.update { it.copy(isProcessing = true) }
    }

    /** Processing finished (e.g. it failed and we stay on the preview); hide the overlay. */
    fun onProcessingFinished() {
        _uiState.update { it.copy(isProcessing = false) }
    }

    // ───────────────────────────── result / analytics assembly ─────────────────────────────

    /**
     * Builds the analytics props for a [PostHogAnalytics.Events.PHOTO_CAPTURED] event. Pure: the
     * inference output ([resultMap], [qualityProps], [combinedInferenceTimeMs]) is supplied by the
     * caller after the frozen pipeline has run.
     */
    @VisibleForTesting
    fun buildPhotoCapturedProps(
        resultMap: Map<String, Any>?,
        qualityProps: Map<String, Any>?,
        combinedInferenceTimeMs: Long?,
        deviceMetrics: Map<String, Any>,
    ): Map<String, Any> {
        val props =
            mutableMapOf<String, Any>(
                PostHogAnalytics.Props.AI_PREDICTION to
                    (resultMap?.get(CameraxLauncherFragment.CAMERA_PREDICTION_KEY) ?: ""),
                PostHogAnalytics.Props.AI_CONFIDENCE to
                    (resultMap?.get(CameraxLauncherFragment.CAMERA_CONFIDENCE_KEY) ?: ""),
            )
        // Model / class / rule of the photo's result (only present when AI produced one).
        resultMap?.let { map ->
            RESULT_ANALYTICS_KEYS.forEach { key -> map[key]?.let { props[key] = it } }
        }
        val captureToResultMs = captureSavedMs?.let { elapsedRealtimeProvider() - it }
        props[PostHogAnalytics.Props.SCREENING_ID] = screeningId.orEmpty()
        timeToCaptureMs?.let { props[PostHogAnalytics.Props.TIME_TO_CAPTURE_MS] = it }
        captureToResultMs?.let { props[PostHogAnalytics.Props.CAPTURE_TO_RESULT_MS] = it }
        qualityProps?.let { props.putAll(it) }
        props.putAll(deviceMetrics)
        combinedInferenceTimeMs?.let {
            props[PostHogAnalytics.Props.INFERENCE_TIME_MS] = it
            props[PostHogAnalytics.Props.COMBINED_INFERENCE_TIME_MS] = it
        }
        captureOrientationMetadata?.let { meta ->
            props[PostHogAnalytics.Props.CAPTURE_HOLD] = meta.hold.analyticsName
            meta.tiltFromHoldDeg?.let { props[PostHogAnalytics.Props.CAPTURE_TILT_DEG] = it }
            props[PostHogAnalytics.Props.CAPTURE_IS_FLAT] = meta.isFlat
            props[PostHogAnalytics.Props.CAPTURE_ORIENTATION_KNOWN] = meta.orientationKnown
            props[PostHogAnalytics.Props.CAPTURE_HAL_EXIF_ORIENTATION] = meta.halExifOrientation
            props[PostHogAnalytics.Props.CAPTURE_CANONICAL_TURN_DEG] = meta.canonicalTurnDeg
            props[PostHogAnalytics.Props.CAPTURE_DETILT_DEG] = meta.appliedDeTiltDeg
            props[PostHogAnalytics.Props.CAPTURE_MANUAL_ROTATE_COUNT] = manualRotateCount
        }
        return props
    }

    /**
     * Builds the string extras placed into the fragment-result bundle. When inference produced a
     * non-empty [resultMap] every prediction/confidence key is forwarded; when there is no result
     * but AI is enabled, prediction/confidence are emitted blank (matching the original contract).
     */
    @VisibleForTesting
    fun buildResultExtras(aiEnabled: Boolean, resultMap: Map<String, Any>?): Map<String, String> {
        if (resultMap != null) {
            return buildMap {
                put(
                    CameraxLauncherFragment.CAMERA_PREDICTION_KEY,
                    resultMap[CameraxLauncherFragment.CAMERA_PREDICTION_KEY].asStringOrEmpty(),
                )
                put(
                    CameraxLauncherFragment.CAMERA_CONFIDENCE_KEY,
                    resultMap[CameraxLauncherFragment.CAMERA_CONFIDENCE_KEY].asStringOrEmpty(),
                )
                put(CameraxLauncherFragment.CAMERA_MODEL6_PREDICTION_KEY, resultMap["model6_prediction"].asStringOrEmpty())
                put(CameraxLauncherFragment.CAMERA_MODEL6_CONFIDENCE_KEY, resultMap["model6_confidence"].asStringOrEmpty())
                put(CameraxLauncherFragment.CAMERA_MODEL8_PREDICTION_KEY, resultMap["model8_prediction"].asStringOrEmpty())
                put(CameraxLauncherFragment.CAMERA_MODEL8_CONFIDENCE_KEY, resultMap["model8_confidence"].asStringOrEmpty())
                put(CameraxLauncherFragment.CAMERA_MODEL82_PREDICTION_KEY, resultMap["model82_prediction"].asStringOrEmpty())
                put(CameraxLauncherFragment.CAMERA_MODEL82_CONFIDENCE_KEY, resultMap["model82_confidence"].asStringOrEmpty())
                // Each member's result under the URL it is saved with on the QuestionnaireResponse.
                resultMap
                    .filterKeys { it.startsWith(CameraxLauncherFragment.CAMERA_MEMBER_RESULT_KEY_PREFIX) }
                    .forEach { (key, value) -> put(key, value.asStringOrEmpty()) }
            }
        }
        if (aiEnabled) {
            return mapOf(
                CameraxLauncherFragment.CAMERA_PREDICTION_KEY to "",
                CameraxLauncherFragment.CAMERA_CONFIDENCE_KEY to "",
            )
        }
        return emptyMap()
    }

    /**
     * Records the photo against the screening, fires the capture analytics event, and returns the
     * data the Fragment needs to publish the fragment result. The frozen inference output is passed
     * in via [resultMap]/[qualityProps]/[combinedInferenceTimeMs].
     */
    fun preparePhotoCapture(
        absolutePath: String,
        aiEnabled: Boolean,
        resultMap: Map<String, Any>?,
        qualityProps: Map<String, Any>?,
        combinedInferenceTimeMs: Long?,
        deviceMetrics: Map<String, Any>,
    ): PhotoCaptureResult {
        ScreeningTimer.incrementPhoto(screeningId)
        PostHogAnalytics.capture(
            PostHogAnalytics.Events.PHOTO_CAPTURED,
            buildPhotoCapturedProps(resultMap, qualityProps, combinedInferenceTimeMs, deviceMetrics),
        )
        return PhotoCaptureResult(
            uri = absolutePath,
            stringExtras = buildResultExtras(aiEnabled, resultMap),
            toastMessage = if (aiEnabled) MESSAGE_IMAGE_PROCESSED else MESSAGE_IMAGE_SAVED,
        )
    }

    companion object {
        const val DEFAULT_ZOOM_RATIO = 1f

        /** The only zoom levels offered on the camera screen. */
        val ZOOM_LEVELS: List<Float> = listOf(DEFAULT_ZOOM_RATIO, 2f, 3f)

        // Some HALs report a max like 2.9999 for a nominal 3x; don't drop the level over float noise.
        private const val ZOOM_RATIO_TOLERANCE = 0.01f

        /**
         * Each member's result from the camera result's string [extras], as (URL it is saved under
         * on the QuestionnaireResponse answer, value), in model and member order with prediction
         * before confidence. Blank values are left out.
         */
        fun memberResults(extras: Map<String, String?>): List<Pair<String, String>> {
            val prefix = CameraxLauncherFragment.CAMERA_MEMBER_RESULT_KEY_PREFIX
            val order = ModelCatalog.ALL_MEMBER_RESULT_URLS
            return extras
                .filterKeys { it.startsWith(prefix) }
                .mapNotNull { (key, value) -> value?.takeIf { it.isNotBlank() }?.let { key.removePrefix(prefix) to it } }
                .sortedBy { (url, _) -> order.indexOf(url).takeIf { it >= 0 } ?: Int.MAX_VALUE }
        }

        /** Result-map keys copied as-is onto `photo_captured`. */
        private val RESULT_ANALYTICS_KEYS =
            listOf(
                PostHogAnalytics.Props.AI_CLASS,
                PostHogAnalytics.Props.MODEL_ID,
                PostHogAnalytics.Props.RULE_ID,
                PostHogAnalytics.Props.RULE_VERSION,
                PostHogAnalytics.Props.RULE_SOURCE,
                PostHogAnalytics.Props.AI_MEMBERS,
            )

        private const val STEP_PHOTO_CAPTURE_STARTED = "photo_capture_started"
        private const val STEP_PHOTO_CAPTURE_COMPLETED = "photo_capture_completed"

        @VisibleForTesting const val MESSAGE_IMAGE_PROCESSED = "Image processed successfully"

        @VisibleForTesting const val MESSAGE_IMAGE_SAVED = "Image saved successfully"
    }
}

private fun Any?.asStringOrEmpty(): String = this?.toString().orEmpty()
