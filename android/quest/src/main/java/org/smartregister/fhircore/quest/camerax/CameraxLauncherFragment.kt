package org.smartregister.fhircore.quest.camerax

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.media.MediaActionSound
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.appcompat.widget.AppCompatImageButton
import androidx.appcompat.widget.AppCompatImageView
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraControl
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.TorchState
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.setFragmentResult
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.bumptech.glide.Glide.with
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.signature.ObjectKey
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.pytorch.IValue
import org.pytorch.Module
import org.pytorch.Tensor
import org.pytorch.torchvision.TensorImageUtils
import org.smartregister.fhircore.engine.util.extension.showToast
import org.smartregister.fhircore.quest.R
import org.smartregister.fhircore.quest.ui.register.customui.MODEL6_CONFIDENCE_URL
import org.smartregister.fhircore.quest.ui.register.customui.MODEL6_PREDICTION_URL
import org.smartregister.fhircore.quest.ui.register.customui.MODEL82_CONFIDENCE_URL
import org.smartregister.fhircore.quest.ui.register.customui.MODEL82_PREDICTION_URL
import org.smartregister.fhircore.quest.ui.register.customui.MODEL8_CONFIDENCE_URL
import org.smartregister.fhircore.quest.ui.register.customui.MODEL8_PREDICTION_URL
import org.smartregister.fhircore.quest.ui.register.customui.ZoomableImageView
import org.smartregister.fhircore.quest.util.OpenCVUtils
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.collections.get
import kotlin.math.exp
import kotlin.math.roundToInt
import androidx.core.view.isVisible
import dagger.hilt.android.AndroidEntryPoint
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import org.smartregister.fhircore.quest.util.DeviceMetrics
import org.smartregister.fhircore.engine.util.FeatureFlagUtil
import org.smartregister.fhircore.quest.ml.ActiveAiModel
import org.smartregister.fhircore.quest.ml.AiModelSelection
import org.smartregister.fhircore.quest.ml.AiModelSelector
import org.smartregister.fhircore.quest.ml.ModelCatalog
import org.smartregister.fhircore.quest.ml.OnnxScreeningPipeline
import org.smartregister.fhircore.quest.ml.PyTorchModuleCache
import org.smartregister.fhircore.quest.ml.RuleSource
import org.smartregister.fhircore.quest.ml.ScreeningOutputInterpreter
import org.smartregister.fhircore.quest.util.ImageQualityAnalyzer
import org.smartregister.fhircore.quest.util.PostHogAnalytics
import org.smartregister.fhircore.quest.util.ScreeningTimer
import javax.inject.Inject

@AndroidEntryPoint
class CameraxLauncherFragment : DialogFragment() {

    @Inject
    lateinit var pendingCaptures: PendingCaptureStore

    @Inject
    lateinit var pendingPhotoOperations: PendingPhotoOperationStore

    @Inject
    lateinit var featureFlagUtil: FeatureFlagUtil

    // Runs any model whose .onnx files are bundled; the 2-class model falls back to PyTorch below.
    @Inject
    lateinit var onnxScreeningPipeline: OnnxScreeningPipeline

    // Picks the site's model + combine rule, locked per screening (ai-model on the feature flags).
    @Inject
    lateinit var aiModelSelector: AiModelSelector

    @Inject
    lateinit var pyTorchModuleCache: PyTorchModuleCache

    // The model this screening runs; set by initModelJob (or on first submit) when AI is on.
    @Volatile private var aiSelection: AiModelSelection? = null

    private val cameraxViewModel: CameraxLauncherViewModel by viewModels()

    private lateinit var cameraProviderFuture: ListenableFuture<ProcessCameraProvider>
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var captureButton: AppCompatImageView
    private lateinit var captureHint: TextView
    private lateinit var captureProgress: ProgressBar
    private lateinit var captureFlashOverlay: View
    private lateinit var processingOverlay: View
    private lateinit var flashButton: AppCompatImageButton
    private lateinit var closeCameraIB: AppCompatImageView
    private lateinit var previewView: PreviewView
    //private lateinit var predictionScore: TextView

    private lateinit var cameraPreviewViewLay: FrameLayout
    private lateinit var previewViewImageLay: ConstraintLayout
    private lateinit var retakeButton: LinearLayout
    private lateinit var rotateButton: LinearLayout
    private lateinit var selectButton: LinearLayout
    private lateinit var cameraControlsll: LinearLayout
    private lateinit var previewImage: ZoomableImageView
    private lateinit var cameraGrid: CustomGraphic
    private lateinit var tiltHintTv: TextView
    private lateinit var aspectRatioButton: AppCompatImageButton
    private lateinit var tapGestureDetector: GestureDetector
    private lateinit var focusRing: AppCompatImageView
    private val hideFocusRingRunnable = Runnable { hideFocusIndicator() }
    private lateinit var cameraControl: CameraControl
    private lateinit var cameraInfo: CameraInfo
    private lateinit var zoomIv: AppCompatImageView
    private lateinit var zoomLevelsGroup: View
    // Fixed zoom level -> its chip (1x / 2x / 3x), in display order.
    private lateinit var zoomChips: List<Pair<Float, TextView>>

    // Zoom ratio last sent to the currently bound camera. Reset on every (re)bind so the selected
    // level is re-applied to the new camera session; avoids re-sending it on every state emission.
    private var appliedZoomRatio: Float? = null
    private val zoomChipTypeface: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    // Tracks the physical phone hold (0/90/180/270°) and roll tilt while the camera is active so
    // ImageCapture.targetRotation and the live horizon level match how the worker holds the phone
    // without unlocking the portrait activity.
    private var orientationMonitor: DeviceOrientationMonitor? = null
    private var lastUiHold: CaptureHold = CaptureHold.PORTRAIT

    // Holds the ImageCapture use case only while it is actually bound to the camera. It is null
    // whenever the camera is mid-(re)bind or unbound, so a stray shutter tap can't call
    // takePicture() on an unbound use case (which throws "Not bound to a valid Camera").
    @Volatile private var boundImageCapture: ImageCapture? = null

    // Init runs concurrently with photo capture (ONNX warm-up or PyTorch disk extraction);
    // onPhotoSelected awaits this before running inference.
    private var initModelJob: Job? = null
    private val previewAnalysis = PreviewAnalysis<ImageProcessingResult?>()
    private var appliedTorch: Boolean? = null
    // Retained for the frozen AI pipeline below (ScreeningTimer.markStep + model analytics props).
    // The camera UI state machine keeps its own copy in CameraxLauncherViewModel.
    private var screeningId: String? = null

    // Standard system camera shutter sound, played on capture for audible feedback.
    private var shutterSound: MediaActionSound? = null

    // Key ("path#previewVersion") currently shown in the captured-photo preview, so render() only
    // (re)loads the image when the file or its manual-rotation version changes.
    private var lastPreviewKey: String? = null
    private var photoDelivered: Boolean = false

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            // Permission granted, start camera
            startCamera()
        } else {
            // Permission denied, dismiss fragment
            activity?.let {
                Toast.makeText(
                    it,
                    getString(R.string.camera_permissions_denied),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            dismiss()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        //setStyle(STYLE_NO_FRAME, android.R.style.Theme_Holo_Light)
        setStyle(DialogFragment.STYLE_NORMAL, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        screeningId = arguments?.getString(ARG_SCREENING_ID)
        cameraxViewModel.setScreeningId(screeningId)
        // Warm up the camera provider now (its first initialization is the cold-start cost) so the
        // preview can bind with minimal delay once the view is ready. getInstance is a cached
        // singleton, so the call in startCamera() reuses this same initialization.
        runCatching { ProcessCameraProvider.getInstance(requireContext()) }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_camera_launcher, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        previewView = view.findViewById(R.id.previewView)
        //predictionScore = view.findViewById(R.id.predictionScore)
        flashButton = view.findViewById(R.id.flashButton)
        closeCameraIB = view.findViewById(R.id.closeCameraIB)
        captureButton = view.findViewById(R.id.captureButton)

        cameraPreviewViewLay = view.findViewById(R.id.camera_preview_fl)
        previewViewImageLay = view.findViewById(R.id.photo_preview_cl)
        retakeButton = view.findViewById(R.id.retake_ll)
        rotateButton = view.findViewById(R.id.rotate_ll)
        selectButton = view.findViewById(R.id.done_ll)
        cameraControlsll = view.findViewById(R.id.cameraControlsll)
        previewImage = view.findViewById(R.id.previewImage)
        cameraGrid = view.findViewById(R.id.cameraGrid)
        tiltHintTv = view.findViewById(R.id.tiltHintTv)
        aspectRatioButton = view.findViewById(R.id.aspectRatio)
        zoomIv = view.findViewById(R.id.zoomIv)
        zoomLevelsGroup = view.findViewById(R.id.zoomLevelsGroup)
        zoomChips = listOf(
            1f to view.findViewById<TextView>(R.id.zoom1x),
            2f to view.findViewById<TextView>(R.id.zoom2x),
            3f to view.findViewById<TextView>(R.id.zoom3x),
        )
        captureHint = view.findViewById(R.id.captureHint)
        captureProgress = view.findViewById(R.id.captureProgress)
        captureFlashOverlay = view.findViewById(R.id.captureFlashOverlay)
        processingOverlay = view.findViewById(R.id.processingOverlay)
        focusRing = view.findViewById(R.id.focusRing)

        orientationMonitor = DeviceOrientationMonitor(requireContext()) { onOrientationReading(it) }

        // A fresh view means no submit is in flight (any prior coroutine was cancelled with the old
        // view), so clear any stale processing flag to avoid a stuck overlay after recreation.
        cameraxViewModel.onProcessingFinished()

        // Pre-load the system shutter sound so it plays without latency on the first capture.
        shutterSound = MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) }

        selectButton.setOnClickListener {
            // Ignore the tap if a submit or in-place rotation is already running, so AI inference
            // can't run twice or read a file mid-rotation.
            val currentState = cameraxViewModel.uiState.value
            if (currentState.isProcessing || currentState.isRotating) return@setOnClickListener
            val path = currentState.capturedFilePath
            if (path.isNullOrEmpty()) return@setOnClickListener
            viewLifecycleOwner.lifecycleScope.launch {
                onPhotoSelected(path)
            }
        }

        rotateButton.setOnClickListener {
            val currentState = cameraxViewModel.uiState.value
            if (currentState.isProcessing || currentState.isRotating) return@setOnClickListener
            val path = currentState.capturedFilePath
            if (path.isNullOrEmpty()) return@setOnClickListener
            lifecycleScope.launch {
                rotateCapturedPhoto(path)
            }
        }

        closeCameraIB.setOnClickListener {
            if (::cameraExecutor.isInitialized) {
                cameraExecutor.shutdown()
            }
            dismiss()
        }

        zoomIv.setOnClickListener { cameraxViewModel.toggleZoomLevels() }

        zoomChips.forEach { (ratio, chip) ->
            chip.contentDescription = getString(R.string.camera_zoom_level_description, chip.text)
            chip.setOnClickListener {
                // The ViewModel ignores taps mid-capture / for unreachable levels; only give haptic
                // feedback when the level actually changed. render() applies it to the camera.
                if (cameraxViewModel.selectZoomRatio(ratio)) {
                    it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
        }

        flashButton.setOnClickListener {
            cameraxViewModel.toggleFlash()
        }

        captureButton.setOnClickListener {
            // Read the currently-bound use case. If the camera is mid-(re)bind this is null, so we
            // drop the tap instead of throwing "Not bound to a valid Camera".
            val capture = boundImageCapture ?: return@setOnClickListener
            lifecycleScope.launch {
                takePhoto(capture)
            }
        }

        retakeButton.setOnClickListener {
            val state = cameraxViewModel.uiState.value
            if (state.isRotating || state.isProcessing) return@setOnClickListener
            previewAnalysis.discard()
            with(this).clear(previewImage)
            val discardedPath = cameraxViewModel.uiState.value.capturedFilePath
            // onRetake() flips back to capture mode (shutter stays disabled until the camera
            // rebinds, which avoids reopening the retake race) and bumps the retake counter.
            cameraxViewModel.onRetake()
            deleteOrphanCaptureFile(discardedPath)
            checkPermissionAndStartCamera()
        }

        // Single-tap (one finger, no real movement) = tap-to-focus. Pinch-to-zoom is intentionally
        // NOT handled: zoom is only changed via the fixed 1x / 2x / 3x control so captures use a
        // consistent magnification and an accidental two-finger touch can't change it.
        // GestureDetector cancels the tap when a second finger goes down, so a two-finger touch
        // doesn't trigger focus either.
        tapGestureDetector = GestureDetector(requireContext(), object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                focusOnTap(e.x, e.y)
                return true
            }
        })

        previewView.setOnTouchListener { v, event ->
            tapGestureDetector.onTouchEvent(event)
            if (event.action == MotionEvent.ACTION_UP) v.performClick()
            true
        }

        // The ViewModel is the single source of truth for what the dialog shows; render() applies
        // each emitted CameraUiState to the views and camera hardware.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                cameraxViewModel.uiState.collect { render(it) }
            }
        }

        if (cameraxViewModel.uiState.value.mode == CameraMode.CAPTURE) {
            checkPermissionAndStartCamera()
        }

        aiSelection = null
        initModelJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            if (isAiInferenceEnabled()) {
                val selection = aiModelSelector.forScreening(screeningId)
                ensureActive()
                aiSelection = selection
                val active = (selection as? AiModelSelection.Ready)?.active ?: return@launch
                if (onnxScreeningPipeline.canRun(active.model)) {
                    onnxScreeningPipeline.warmUp(active.model)
                } else if (active.model.pyTorchFallback) {
                    pyTorchModuleCache.ensureAllAssetsExtracted()
                }
            }
        }
    }

    /** Applies the single source-of-truth [CameraUiState] to the views and camera hardware. */
    private fun render(state: CameraUiState) {
        // Hide the disabled button during exposure so only the progress ring is visible.
        captureButton.isEnabled = state.shutterEnabled

        val inCaptureMode = state.mode == CameraMode.CAPTURE
        cameraPreviewViewLay.visibility = if (inCaptureMode) View.VISIBLE else View.GONE
        cameraControlsll.visibility = if (inCaptureMode) View.VISIBLE else View.GONE
        previewViewImageLay.visibility = if (inCaptureMode) View.GONE else View.VISIBLE

        // Load (or restore) the captured photo into the preview whenever we are in PREVIEW mode.
        // Guarded by lastPreviewKey so it only decodes when the photo or its rotation version
        // actually changes — not on every state emission.
        if (inCaptureMode) {
            previewImage.onNextImageReady = null
            lastPreviewKey = null
        } else {
            tiltHintTv.visibility = View.GONE
            val path = state.capturedFilePath
            val previewKey = path?.let { "$it#${state.previewVersion}" }
            if (!path.isNullOrEmpty() && previewKey != lastPreviewKey) {
                lastPreviewKey = previewKey
                // Give the review decode priority. Running both decoders together delays the
                // preview and can put two full-resolution images in memory simultaneously.
                previewImage.onNextImageReady = {
                    val latest = cameraxViewModel.uiState.value
                    if (latest.mode == CameraMode.PREVIEW && latest.capturedFilePath == path &&
                        latest.previewVersion == state.previewVersion && !latest.isRotating &&
                        !latest.isProcessing
                    ) startPreviewAnalysis(latest, path)
                }
                showCapturedPreview(File(path), state.previewVersion)
            }
        }

        val previewActionsEnabled = !state.isRotating && !state.isProcessing
        rotateButton.isEnabled = previewActionsEnabled
        rotateButton.alpha = if (previewActionsEnabled) 1f else 0.5f
        retakeButton.isEnabled = previewActionsEnabled
        selectButton.isEnabled = previewActionsEnabled

        // Spinner over the shutter while the capture is in flight (before the preview appears).
        captureProgress.visibility =
            if (state.isCapturing && inCaptureMode) View.VISIBLE else View.GONE

        captureHint.visibility = captureProgress.visibility
        captureButton.visibility = if (state.isCapturing) View.INVISIBLE else View.VISIBLE

        // Blocking "processing" overlay shown while a submitted photo is processed/saved, so the
        // user gets clear feedback and cannot submit again (the overlay swallows taps).
        processingOverlay.visibility = if (state.isProcessing) View.VISIBLE else View.GONE

        renderZoomLevels(state)
        if (inCaptureMode) applyZoomRatio(state.zoomRatio)

        flashButton.setImageResource(if (state.flashOn) R.drawable.flash_on else R.drawable.flash_off)
        if (boundImageCapture != null && appliedTorch != state.flashOn) {
            appliedTorch = state.flashOn
            cameraControl.enableTorch(state.flashOn)
        }
    }

    private fun startPreviewAnalysis(state: CameraUiState, path: String) {
        // The canonical file is final at this point. Use the same inference path as submit.
        // The review job owns no UI and its result is only published if this revision is accepted.
        val initialization = initModelJob
        val work = viewLifecycleOwner.lifecycleScope.async(Dispatchers.Default) {
            initialization?.join()
            ensureActive()
            processCapturedImage(path, runAiInference = aiSelection != null, job = coroutineContext[Job])
        }
        previewAnalysis.start(state, work)
    }

    /**
     * The 1x / 2x / 3x options sit behind the zoom icon and are shown only while toggled open on
     * the live preview. Shows the reachable levels and highlights the selected one.
     */
    private fun renderZoomLevels(state: CameraUiState) {
        zoomChips.forEach { (ratio, chip) ->
            chip.visibility = if (ratio in state.availableZoomRatios) View.VISIBLE else View.GONE
            val selected = ratio == state.zoomRatio
            chip.isSelected = selected
            chip.typeface = if (selected) Typeface.DEFAULT_BOLD else zoomChipTypeface
        }
        // A camera that can't zoom at all leaves only 1x: nothing to choose, so hide the icon.
        // INVISIBLE (not GONE) keeps the flash / aspect-ratio buttons exactly where they are.
        val canZoom = state.availableZoomRatios.size > 1
        zoomIv.visibility = if (canZoom) View.VISIBLE else View.INVISIBLE
        val showLevels = canZoom && state.zoomLevelsVisible && state.mode == CameraMode.CAPTURE
        zoomIv.isSelected = showLevels
        zoomLevelsGroup.visibility = if (showLevels) View.VISIBLE else View.GONE
    }

    /**
     * Sends the selected fixed zoom level to the bound camera. Zoom is applied on the camera
     * itself, so the preview and the saved photo always use the same magnification. Uses
     * setZoomRatio (not linear zoom) so "1x" really is 1x even on phones whose camera reports a
     * minimum below 1x (wide-angle); clamped to the camera's range in case it can't reach it.
     */
    private fun applyZoomRatio(ratio: Float) {
        if (!::cameraControl.isInitialized || ratio == appliedZoomRatio) return
        appliedZoomRatio = ratio
        val zoomState = if (::cameraInfo.isInitialized) cameraInfo.zoomState.value else null
        val target =
            if (zoomState != null) ratio.coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
            else ratio
        // Failures (camera closing, superseded by a newer tap) complete the future exceptionally
        // and are harmless: the next bind resets appliedZoomRatio and re-applies the level.
        cameraControl.setZoomRatio(target)
    }

    /**
     * Loads the captured photo into the zoomable preview at a bounded max dimension so pinch-zoom
     * stays sharp on 1080p screens without decoding multi-dozen-MB full-sensor ARGB_8888 bitmaps.
     * Falls back to a default-sized load if the bounded decode runs out of memory.
     */
    private fun showCapturedPreview(file: File, previewVersion: Int) {
        val cacheKey = ObjectKey("${file.absolutePath}#$previewVersion")
        with(this)
            .load(file)
            .signature(cacheKey)
            .diskCacheStrategy(DiskCacheStrategy.NONE)
            .skipMemoryCache(true)
            .format(DecodeFormat.PREFER_RGB_565)
            .fitCenter()
            .override(PREVIEW_MAX_DIMENSION_PX)
            .error(
                with(this)
                    .load(file)
                    .signature(cacheKey)
                    .diskCacheStrategy(DiskCacheStrategy.NONE)
                    .skipMemoryCache(true)
                    .format(DecodeFormat.PREFER_RGB_565)
            )
            .into(previewImage)
    }

    override fun onDestroyView() {
        previewAnalysis.discard()
        boundImageCapture = null
        shutterSound?.release()
        shutterSound = null
        if (::focusRing.isInitialized) {
            focusRing.removeCallbacks(hideFocusRingRunnable)
            focusRing.animate().cancel()
        }
        if (::previewImage.isInitialized) {
            previewImage.onNextImageReady = null
            runCatching { with(this).clear(previewImage) }
        }
        lastPreviewKey = null
        super.onDestroyView()
    }

    override fun onStart() {
        super.onStart()
        orientationMonitor?.start()
    }

    override fun onStop() {
        orientationMonitor?.stop()
        super.onStop()
    }

    /**
     * Applies live physical-orientation updates to the horizon level overlay, in-place rotating
     * camera chrome icons, and the non-blocking diagonal-tilt hint. Activity orientation stays
     * locked to portrait throughout.
     */
    private fun onOrientationReading(reading: OrientationReading) {
        if (!isAdded || view == null) return
        cameraGrid.updateOrientation(reading)

        val inCaptureMode = cameraxViewModel.uiState.value.mode == CameraMode.CAPTURE
        tiltHintTv.isVisible = inCaptureMode && reading.isSignificantlyTilted()

        if (reading.hold != lastUiHold) {
            lastUiHold = reading.hold
            val targetDeg = reading.hold.uiRotationDeg
            (listOf<View>(flashButton, zoomIv, closeCameraIB, aspectRatioButton, tiltHintTv) + zoomChips.map { it.second }).forEach { v ->
                val endRotation =
                    CaptureOrientationStateMachine.shortestAnimationTarget(v.rotation, targetDeg)
                v.animate().rotation(endRotation).setDuration(ICON_ROTATE_ANIM_MS).start()
            }
        }
    }

    /** Rotates the previewed canonical JPEG 90° clockwise on IO and reloads the preview. */
    private suspend fun rotateCapturedPhoto(absolutePath: String) {
        previewAnalysis.discard()
        cameraxViewModel.onRotateStarted()
        val rotated =
            try {
                withContext(Dispatchers.IO) {
                    CanonicalPhotoOrientation.rotateCanonical90Cw(File(absolutePath))
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to rotate captured photo manually")
                false
            }
        cameraxViewModel.onRotateFinished(rotated)
        if (!rotated && isAdded) {
            activity?.showToast(getString(R.string.image_capture_failed), Toast.LENGTH_SHORT)
        }
    }

    /**
     * Plays shutter sound and screen flash only after the camera HAL finishes capturing the still,
     * so the worker/participant holds steady until exposure completes.
     */
    private fun playCaptureCompletedFeedback() {
        runCatching { shutterSound?.play(MediaActionSound.SHUTTER_CLICK) }
        activity?.runOnUiThread {
            if (isAdded && view != null) {
                captureHint.setText(R.string.camera_photo_taken)
                captureHint.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                animateCaptureFlash()
            }
        }
    }

    /** Brief white flash over the whole screen, mimicking a standard camera app's capture cue. */
    private fun animateCaptureFlash() {
        captureFlashOverlay.clearAnimation()
        captureFlashOverlay.alpha = 0f
        captureFlashOverlay.visibility = View.VISIBLE
        captureFlashOverlay.animate()
            .alpha(1f)
            .setDuration(70)
            .withEndAction {
                captureFlashOverlay.animate()
                    .alpha(0f)
                    .setDuration(130)
                    .withEndAction { captureFlashOverlay.visibility = View.GONE }
                    .start()
            }
            .start()
    }

    private suspend fun isAiInferenceEnabled(): Boolean =
        featureFlagUtil.isAiInferenceEnabled()


    private fun checkPermissionAndStartCamera(){
        if (ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            // Permission granted, start camera
            startCamera()
        } else {
            // Request camera permission
            requestCameraPermission()
        }
    }

    private fun requestCameraPermission() {
        requestPermissionLauncher.launch(Manifest.permission.CAMERA)
    }

    /**
     * Runs a real auto-focus + auto-exposure metering pass at the tapped point and shows the
     * focus-ring indicator. The tap coordinates are mapped to sensor coordinates via
     * [PreviewView.getMeteringPointFactory], so the camera focuses exactly where the user tapped.
     */
    private fun focusOnTap(tapX: Float, tapY: Float) {
        // Camera may not be bound yet (mid-(re)bind); show nothing rather than crash.
        if (!::cameraControl.isInitialized) return

        showFocusIndicator(tapX, tapY)

        try {
            val point = previewView.meteringPointFactory.createPoint(tapX, tapY)
            // AF + AE so the tapped subject is both sharp and correctly exposed, like a standard
            // camera app. Auto-cancel returns the camera to continuous AF after a few seconds.
            val action =
                FocusMeteringAction.Builder(
                    point,
                    FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
                )
                    .setAutoCancelDuration(4, java.util.concurrent.TimeUnit.SECONDS)
                    .build()

            val future = cameraControl.startFocusAndMetering(action)
            future.addListener(
                {
                    val focused =
                        try {
                            future.get().isFocusSuccessful
                        } catch (e: Exception) {
                            false
                        }
                    onFocusResult(focused)
                },
                ContextCompat.getMainExecutor(requireContext()),
            )
        } catch (e: Exception) {
            Timber.e(e, "Tap-to-focus metering failed")
            // Still let the indicator fade out so it doesn't linger on screen.
            onFocusResult(false)
        }
    }

    /** Places the focus ring at the tapped point and plays the appear animation. */
    private fun showFocusIndicator(tapX: Float, tapY: Float) {
        val ringSize = resources.getDimensionPixelSize(R.dimen.focus_ring_size)
        focusRing.removeCallbacks(hideFocusRingRunnable)
        focusRing.animate().cancel()
        // previewView and focusRing share the same parent (camera_preview_fl), so offset the
        // (previewView-relative) tap by previewView's position to centre the ring on the tap.
        focusRing.x = previewView.x + tapX - ringSize / 2f
        focusRing.y = previewView.y + tapY - ringSize / 2f
        focusRing.visibility = View.VISIBLE
        focusRing.alpha = 0f
        focusRing.scaleX = 1.4f
        focusRing.scaleY = 1.4f
        focusRing.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(220)
            .start()
        // Safety net: hide the ring even if the focus future never reports back.
        focusRing.postDelayed(hideFocusRingRunnable, 1500)
    }

    /** Brief "lock" confirmation bump when focus settles, then fade the ring out. */
    private fun onFocusResult(focused: Boolean) {
        if (focusRing.visibility != View.VISIBLE) return
        if (focused) {
            focusRing.animate()
                .scaleX(0.9f)
                .scaleY(0.9f)
                .setDuration(120)
                .withEndAction {
                    focusRing.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                }
                .start()
        }
        focusRing.removeCallbacks(hideFocusRingRunnable)
        focusRing.postDelayed(hideFocusRingRunnable, 700)
    }

    private fun hideFocusIndicator() {
        focusRing.animate()
            .alpha(0f)
            .setDuration(180)
            .withEndAction { focusRing.visibility = View.GONE }
            .start()
    }

    @OptIn(ExperimentalZeroShutterLag::class)
    private fun startCamera() {
        // The capture use case is bound asynchronously below. Until that completes the camera has
        // no valid ImageCapture, so clear the previously bound reference and disable the shutter
        // (via state). This closes the retake race where the stale click listener could fire
        // takePicture() on an already-unbound use case and surface "Not bound to a valid Camera".
        boundImageCapture = null
        cameraxViewModel.onCameraBinding()
        // Shut down the executor from a previous bind so repeated (re)binds don't leak threads.
        if (::cameraExecutor.isInitialized) {
            cameraExecutor.shutdown()
        }
        cameraProviderFuture = ProcessCameraProvider.getInstance(requireContext())
        cameraExecutor = Executors.newSingleThreadExecutor()

        val owner = viewLifecycleOwner
        cameraProviderFuture.addListener({
            // The provider future resolves asynchronously. By the time it fires the user may have
            // closed the dialog or backgrounded the app, so binding to a destroyed lifecycle or
            // touching detached views would throw. Bail out cleanly, and wrap the rest so a
            // provider/bind failure can never crash the process on the main executor.
            if (!isAdded || view == null || owner !== viewLifecycleOwner) return@addListener
            try {
                val cameraProvider: ProcessCameraProvider = cameraProviderFuture.get()

                // What you see is what you save — with full 4:3 headroom for continuous de-tilting.
                // Preview uses the sensor's 4:3 stream inside the square (1:1) PreviewView with
                // scaleType="fillCenter", displaying the exact centre square of the sensor.
                // ImageCapture captures the full uncropped 4:3 frame (skipping CameraX's extra
                // BitmapRegionDecoder pass); CanonicalPhotoOrientation then applies any quarter
                // turn + continuous roll leveling on the full 4:3 frame (using the extra real
                // sensor pixels along the long axis so tilted shots keep their exact 1.0x framing
                // without corner zoom) and crops the same centre square in one single encode.
                val rotation = previewView.display?.rotation ?: Surface.ROTATION_0
                val preview = Preview.Builder()
                    .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                    .setTargetRotation(rotation)
                    .build()
                    .also {
                        it.setSurfaceProvider(previewView.surfaceProvider)
                    }

                val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
                val imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                    .setTargetRotation(rotation)
                    .build()

                cameraProvider.unbindAll()
                val camera =
                    cameraProvider.bindToLifecycle(owner, cameraSelector, preview, imageCapture)

                cameraControl = camera.cameraControl
                cameraInfo = camera.cameraInfo
                // Publish the live ImageCapture, then flip to the bound state. onCameraBound()
                // re-enables the shutter and turns the torch on; render() applies both. The shutter
                // and flash click listeners are registered once in onViewCreated().
                boundImageCapture = imageCapture
                // New camera session: offer only the fixed levels this camera can reach, then
                // (re)apply the selected level (1x for a new photo, the same level on a retake).
                // If the zoom range isn't reported yet, keep all three levels on offer.
                appliedTorch = null
                appliedZoomRatio = null
                cameraInfo.zoomState.value?.let {
                    cameraxViewModel.onZoomRangeAvailable(it.maxZoomRatio)
                }
                applyZoomRatio(cameraxViewModel.uiState.value.zoomRatio)
                // Tap-to-focus is wired once in onViewCreated via the gesture detector.
                cameraxViewModel.onCameraBound()

            } catch (e: Exception) {
                Timber.e(e, "Camera start/bind failed")
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }

    private fun takePhoto(imageCapture: ImageCapture) {
        // beginCapture() applies the re-entrancy guard, disables the shutter (via state), records
        // the start time and marks the screening step. It returns false if a capture is in flight.
        if (!cameraxViewModel.beginCapture()) return
        // Reserve the flash, click and haptic feedback for the saved image.
        captureHint.setText(R.string.camera_hold_still)
        try {
            val file = pendingCaptures.create()
            val outputOptions = ImageCapture.OutputFileOptions.Builder(file).build()
            val captureReading =
                (orientationMonitor?.latestReading ?: OrientationReading()).snappedForCapture()
            // Tell CameraX the nearest cardinal hold right at shutter time so the HAL (or CameraX
            // quirk path) handles the 90° step while CanonicalPhotoOrientation levels any residual
            // roll tilt (within ±45°) on the full 4:3 frame before center-cropping to 1:1.
            imageCapture.targetRotation = captureReading.hold.surfaceRotation

            imageCapture.takePicture(
                outputOptions, cameraExecutor, object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                        cameraControl.enableTorch(false)
                        playCaptureCompletedFeedback()
                        // Release the live stream while the background thread canonicalizes the
                        // file. Do not hold camera buffers throughout the full-resolution rewrite.
                        lifecycleScope.launch {
                            if (boundImageCapture === imageCapture) {
                                boundImageCapture = null
                                runCatching { cameraProviderFuture.get().unbindAll() }
                                    .onFailure { Timber.w(it, "Error unbinding camera") }
                            }
                        }
                        // Canonicalize + level any residual roll tilt + center-crop 4:3 -> 1:1 on
                        // cameraExecutor BEFORE preview / AI / attach so every consumer (3-class
                        // app, 3-class server, binary app, review UI, doctor web viewer) sees the
                        // exact same level canonical file on every phone model.
                        val canonicalResult =
                            CanonicalPhotoOrientation.canonicalizeToMotoG34Portrait(
                                file = file,
                                signedTiltCwDeg = captureReading.signedTiltDeg,
                            )
                        if (!canonicalResult.succeeded) {
                            PostHogAnalytics.captureError(
                                "CameraxLauncherFragment",
                                "Photo canonical rotation failed (exif=${canonicalResult.originalExifOrientation})",
                            )
                        }
                        val orientationMetadata =
                            CaptureOrientationMetadata(
                                hold = captureReading.hold,
                                tiltFromHoldDeg = captureReading.tiltFromHoldDeg?.roundToInt(),
                                isFlat = captureReading.isFlat,
                                orientationKnown = captureReading.orientationKnown,
                                halExifOrientation = canonicalResult.originalExifOrientation,
                                canonicalTurnDeg = canonicalResult.appliedRotateCwDegrees,
                                appliedDeTiltDeg = canonicalResult.appliedDeTiltCwDegrees.roundToInt(),
                            )
                        lifecycleScope.launch {
                            if (!isAdded) return@launch
                            // The captured photo is loaded into the preview by render() once the
                            // state flips to PREVIEW (see showCapturedPreview). Driving it from
                            // state means the preview is restored correctly after the fragment is
                            // recreated or the app is resumed, not just on this one callback.
                            cameraxViewModel.onCaptureSaved(file.absolutePath, orientationMetadata)
                            if (::cameraExecutor.isInitialized) {
                                cameraExecutor.shutdown()
                            }
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        // This callback runs on the cameraExecutor background thread. Touching the
                        // FragmentManager (dismiss()) or views directly from here previously let an
                        // IllegalStateException escape on a background thread, which the global
                        // uncaught-exception handler turned into a full process kill — wiping the
                        // in-memory questionnaire and losing every photo already captured. Marshal
                        // all UI work to the main thread (lifecycleScope cancels if the fragment is
                        // gone) and recover in place instead of tearing the screen down.
                        pendingCaptures.discard(file)
                        Timber.e(exception, "Image capture failed: ${exception.message}")
                        lifecycleScope.launch {
                            if (!isAdded) return@launch
                            cameraxViewModel.onCaptureError()
                            try {
                                // Rebind the camera so the user can retry the shot in place rather
                                // than being kicked out of the screen and losing their session.
                                checkPermissionAndStartCamera()
                                activity?.showToast(
                                    getString(R.string.image_capture_failed),
                                    Toast.LENGTH_SHORT,
                                )
                            } catch (e: Exception) {
                                Timber.e(e, "Failed to recover camera after capture error")
                            }
                        }
                    }
                }
            )
        }catch (e: Exception){
            // takePicture() threw before dispatch; re-enable the shutter (via state) so the user
            // can retry, and clear the in-flight flag.
            cameraxViewModel.onCaptureFailedSynchronously()
            e.printStackTrace()
        }
    }

    private fun decodeFileToBitmap(filePath: String): Bitmap? {
        return try {
            val tStart = System.currentTimeMillis()
            val options = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            var bitmap = BitmapFactory.decodeFile(filePath, options)
                ?: throw IOException("Failed to decode file: $filePath")

            val end = System.currentTimeMillis()
            val elapseSec = (end - tStart) / 1000f
            Timber.d("cls6.pt process: bitmap $elapseSec sec")

            Bitmap.createScaledBitmap(bitmap, 256, 256, true)
        } catch (e: Exception) {
            Timber.e(e, "Error decoding file to bitmap: $filePath")
            null
        }
    }

    private fun convertRGBtoBGR(inputTensor: Tensor): Tensor? {
        return try {
            val shape = inputTensor.shape()
            require(shape.size == 4 && shape[1] == 3L) { "Input tensor must have shape [1, 3, H, W]" }

            val channels = shape[1].toInt()
            val height = shape[2].toInt()
            val width = shape[3].toInt()

            val inputData = inputTensor.dataAsFloatArray
            val outputData = FloatArray(inputData.size)
            val productOfHeightAndWidth = height * width

            for (i in 0 until productOfHeightAndWidth) {
                outputData[i] = inputData[2 * productOfHeightAndWidth + i] // B
                outputData[productOfHeightAndWidth + i] = inputData[productOfHeightAndWidth + i] // G
                outputData[2 * productOfHeightAndWidth + i] = inputData[i] // R
            }

            Tensor.fromBlob(outputData, shape)
        } catch (e: Exception) {
            Timber.e(e, "Failed to convert RGB to BGR")
            null
        }
    }

    /**
     * Runs the screening's model: on ONNX when its files are bundled, otherwise on the PyTorch
     * [processImage] (2-class model only). With AI off, or a model that can't run here, only the
     * image-quality metrics are computed and the photo is saved without an AI result.
     */
    private fun processCapturedImage(
        absolutePath: String,
        runAiInference: Boolean,
        job: Job? = null,
    ): ImageProcessingResult? {
        val active = (aiSelection as? AiModelSelection.Ready)?.active?.takeIf { runAiInference }
        if (active == null) {
            // Quality metrics only, from the same pipeline that would have run today's model.
            return if (onnxScreeningPipeline.canRun(ModelCatalog.BINARY)) {
                runOnnx(DEFAULT_MODEL, absolutePath, runAiInference = false)
            } else {
                processImage(absolutePath, active = null)
            }
        }
        return when {
            onnxScreeningPipeline.canRun(active.model) -> runOnnx(active, absolutePath, runAiInference = true)
            active.model.pyTorchFallback -> processImage(absolutePath, active, job)
            else -> processImage(absolutePath, active = null)
        }
    }

    private fun runOnnx(active: ActiveAiModel, absolutePath: String, runAiInference: Boolean) =
        onnxScreeningPipeline.process(active, absolutePath, screeningId, runAiInference)?.let {
            ImageProcessingResult(it.resultMap, it.qualityProps, it.inferenceTimeMs, it.reportInference)
        }

    /**
     * The PyTorch pipeline for the 2-class model. Each member's forward pass is unchanged; the
     * members are combined by the screening's rule ([ScreeningOutputInterpreter]), which for the
     * shipped rule is the original "all three must agree", so results are unchanged.
     *
     * @param active the model and rule to run, or null for image-quality metrics only.
     */
    private fun processImage(absolutePath: String, active: ActiveAiModel?, job: Job? = null): ImageProcessingResult? {
        val sourceMat = OpenCVUtils.scaleImageMat(absolutePath)
        if (sourceMat == null) {
            PostHogAnalytics.captureError("CameraxLauncherFragment", "Image processing failed: unable to decode image")
            return null
        }

        val rgbMat = Mat()
        return try {
            val qualityProps = ImageQualityAnalyzer.analyze(sourceMat)
            if (active == null) return ImageProcessingResult(emptyMap(), qualityProps, 0L)

            Imgproc.cvtColor(sourceMat, rgbMat, Imgproc.COLOR_BGR2RGB)
            val processedImage = Bitmap.createBitmap(rgbMat.cols(), rgbMat.rows(), Bitmap.Config.ARGB_8888)
            val inputTensor =
                try {
                    Utils.matToBitmap(rgbMat, processedImage)
                    val mean = floatArrayOf(0.0f, 0.0f, 0.0f)
                    val std = floatArrayOf(1f, 1f, 1f)
                    TensorImageUtils.bitmapToFloat32Tensor(processedImage, mean, std)
                } finally {
                    processedImage.recycle()
                }
            val bgrTensor = convertRGBtoBGR(inputTensor) ?: throw IllegalStateException("Failed to convert RGB to BGR")
            val inputIValue = IValue.from(bgrTensor)

            ScreeningTimer.markStep(screeningId, "ai_inference_started")
            val assetByMemberId = mapOf(
                "v6" to PyTorchModuleCache.MODEL6_ASSET,
                "v8" to PyTorchModuleCache.MODEL8_ASSET,
                "v82" to PyTorchModuleCache.MODEL82_ASSET,
            )
            val members = active.model.activeMembers(active.rule)
            val runs = members.map { member ->
                job?.ensureActive()
                val assetName = assetByMemberId[member.id]
                    ?: throw IllegalStateException("Unknown PyTorch model member: ${member.id}")
                pyTorchModuleCache.withModule(assetName) { module ->
                    runInference(inputIValue, module, member.id)
                }
            }
            val classification =
                ScreeningOutputInterpreter.interpret(
                    active.model,
                    active.rule,
                    active.ruleSource,
                    runs.map { floatArrayOf(it.probability) },
                )
            val combinedInferenceTimeMs = runs.sumOf { it.inferenceTimeMs }
            val memberTimesMs = runs.map { it.inferenceTimeMs }
            job?.ensureActive()
            ScreeningTimer.markStep(screeningId, "ai_inference_completed")

            Timber.d("Final prediction: %s", classification.finalClass.id)
            ImageProcessingResult(
                resultMap = classification.toResultMap(),
                qualityProps = qualityProps,
                combinedInferenceTimeMs = combinedInferenceTimeMs,
                reportInference = {
                    classification.captureInferenceEvents(
                        screeningId = screeningId,
                        modelVersion = MODEL_VERSION,
                        memberTimesMs = memberTimesMs,
                        combinedTimeMs = combinedInferenceTimeMs,
                    )
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.d("Error", "Error processing image ${e.printStackTrace()}")
            PostHogAnalytics.captureError("CameraxLauncherFragment", "Image processing failed: ${e.message}")
            null
        } finally {
            sourceMat.release()
            rgbMat.release()
        }
    }

    /** One member's forward pass: its sigmoid probability of "suspicious" and how long it took. */
    private fun runInference(inputIValue: IValue, module: Module?, modelName: String): MemberRun {
        val startedMs = SystemClock.elapsedRealtime()
        val outputTensor = module?.forward(inputIValue)?.toTensor()
            ?: throw IllegalStateException("Module $modelName is null or forward operation failed")
        val inferenceTimeMs = SystemClock.elapsedRealtime() - startedMs
        return MemberRun(sigmoid(outputTensor.dataAsFloatArray[0]), inferenceTimeMs)
    }

    private fun sigmoid(value: Float): Float = (1 / (1 + exp(-value))).toFloat()

    private suspend fun onPhotoSelected(absolutePath: String) {
        cameraxViewModel.onProcessingStarted()
        try {
            val state = cameraxViewModel.uiState.value
            val aiEnabled = withContext(Dispatchers.IO) { cameraxViewModel.isAiInferenceEnabled() }
            if (aiEnabled) initModelJob?.join()
            // A disabled flag must not consume pending inference while a stale enabled
            // initialization is still completing. In that case just compute quality metrics.
            val pending = if (initModelJob?.isCompleted == true && aiEnabled == (aiSelection != null)) {
                previewAnalysis.take(state)
            } else {
                previewAnalysis.discard()
                null
            }
            // A quick tap waits for this exact capture. Flag changes, a failed preview attempt or
            // a recreated view without work fall back to the original submit-time path.
            val processingResult = pending?.await() ?: withContext(Dispatchers.IO) {
                if (aiEnabled) {
                    if (aiSelection == null) aiSelection = aiModelSelector.forScreening(screeningId)
                }
                processCapturedImage(absolutePath, aiEnabled, coroutineContext[Job])
            }
            val resultMap = processingResult?.resultMap?.takeIf { it.isNotEmpty() }
            val resultExtras = cameraxViewModel.buildResultExtras(aiEnabled, resultMap)
            val handoffOp = buildPendingPhotoOperationIfConfigured(File(absolutePath), aiEnabled, resultExtras)
            if (handoffOp != null) {
                val journaled = withContext(Dispatchers.IO) {
                    pendingPhotoOperations.writeAtomic(handoffOp)
                }
                if (!journaled) {
                    throw IOException("Could not record pending photo handoff operation")
                }
            }

            // Keep the rename and result publication together on the main thread so lifecycle
            // cancellation cannot interrupt the handoff after the file leaves the staging area.
            val acceptedFile = pendingCaptures.accept(File(absolutePath))
            processingResult?.reportInference?.invoke()

            val captureResult = cameraxViewModel.preparePhotoCapture(
                absolutePath = acceptedFile.absolutePath,
                aiEnabled = aiEnabled,
                resultMap = resultMap,
                qualityProps = processingResult?.qualityProps,
                combinedInferenceTimeMs = processingResult?.combinedInferenceTimeMs,
                deviceMetrics = DeviceMetrics.snapshot(requireContext()),
            )

            photoDelivered = true
            setFragmentResult(CAMERA_RESULT_KEY, Bundle().apply {
                putString(CAMERA_RESULT_URI_KEY, captureResult.uri)
                captureResult.stringExtras.forEach { (key, value) -> putString(key, value) }
                handoffOp?.let { op ->
                    putString(CAMERA_RESULT_OPERATION_ID, op.operationId)
                    op.intendedDocumentId?.let { putString(CAMERA_RESULT_DOCUMENT_ID, it) }
                }
                putBoolean(CAMERA_RESULT_KEY, true)
            })
            activity?.showToast(captureResult.toastMessage, Toast.LENGTH_SHORT)
            // Success: the dialog dismisses, taking the overlay with it.
            dismiss()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            // Never leave the user stuck behind the overlay: hide it, surface a message and let
            // them retry submitting from the preview.
            Timber.e(e, "Failed to process/save the captured photo")
            cameraxViewModel.onProcessingFinished()
            if (isAdded) {
                activity?.showToast(getString(R.string.image_capture_failed), Toast.LENGTH_SHORT)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!photoDelivered && activity?.isChangingConfigurations != true) {
            deleteOrphanCaptureFile(cameraxViewModel.uiState.value.capturedFilePath)
        }
        orientationMonitor?.stop()
        orientationMonitor = null
        if(this::cameraExecutor.isInitialized){
            cameraExecutor.shutdown()
        }
    }

    private fun buildPendingPhotoOperationIfConfigured(
        stagedFile: File,
        aiEnabled: Boolean,
        resultExtras: Map<String, String>,
    ): PendingPhotoOperation? {
        val args = arguments ?: return null
        val draftId = args.getString(ARG_HANDOFF_DRAFT_ID)?.takeIf { it.isNotBlank() } ?: return null
        val operationId = args.getString(ARG_HANDOFF_OPERATION_ID)?.takeIf { it.isNotBlank() } ?: return null
        val intendedDocId = args.getString(ARG_HANDOFF_INTENDED_DOC_ID)?.takeIf { it.isNotBlank() } ?: return null
        val linkId = args.getString(ARG_HANDOFF_LINK_ID)?.takeIf { it.isNotBlank() } ?: return null
        val prevDocId = args.getString(ARG_HANDOFF_PREV_DOC_ID)?.takeIf { it.isNotBlank() }

        val modelExtras = mutableMapOf<String, String>()
        if (aiEnabled) {
            resultExtras[CAMERA_MODEL6_PREDICTION_KEY]?.takeIf { it.isNotBlank() }?.let {
                modelExtras[MODEL6_PREDICTION_URL] = it
                resultExtras[CAMERA_MODEL6_CONFIDENCE_KEY]?.let { conf -> modelExtras[MODEL6_CONFIDENCE_URL] = conf }
            }
            resultExtras[CAMERA_MODEL8_PREDICTION_KEY]?.takeIf { it.isNotBlank() }?.let {
                modelExtras[MODEL8_PREDICTION_URL] = it
                resultExtras[CAMERA_MODEL8_CONFIDENCE_KEY]?.let { conf -> modelExtras[MODEL8_CONFIDENCE_URL] = conf }
            }
            resultExtras[CAMERA_MODEL82_PREDICTION_KEY]?.takeIf { it.isNotBlank() }?.let {
                modelExtras[MODEL82_PREDICTION_URL] = it
                resultExtras[CAMERA_MODEL82_CONFIDENCE_KEY]?.let { conf -> modelExtras[MODEL82_CONFIDENCE_URL] = conf }
            }
            CameraxLauncherViewModel.memberResults(resultExtras).forEach { (url, value) ->
                modelExtras[url] = value
            }
        }

        return PendingPhotoOperation(
            operationId = operationId,
            operationType = if (prevDocId != null) PhotoOperationType.REPLACE else PhotoOperationType.ATTACH,
            draftLogicalId = draftId,
            questionnaireId = args.getString(ARG_HANDOFF_QUESTIONNAIRE_ID).orEmpty(),
            practitionerUserId = args.getString(ARG_HANDOFF_PRACTITIONER_ID).orEmpty(),
            tenantCode = args.getString(ARG_HANDOFF_TENANT_CODE),
            siteUrl = args.getString(ARG_HANDOFF_SITE_URL),
            linkId = linkId,
            itemPath = args.getStringArrayList(ARG_HANDOFF_ITEM_PATH)?.toList() ?: listOf(linkId),
            occurrenceIndex = args.getInt(ARG_HANDOFF_OCCURRENCE_INDEX, 0),
            slotAmbiguous = args.getBoolean(ARG_HANDOFF_SLOT_AMBIGUOUS, false),
            intendedDocumentId = intendedDocId,
            stagedRelativeName = stagedFile.name,
            finalRelativeName = stagedFile.name,
            contentType = "image/jpeg",
            previousDocumentId = prevDocId,
            previousAttachmentUrl = args.getString(ARG_HANDOFF_PREV_URL),
            aiPrediction = resultExtras[CAMERA_PREDICTION_KEY]?.takeIf { aiEnabled && it.isNotBlank() },
            aiConfidence = resultExtras[CAMERA_CONFIDENCE_KEY]?.takeIf { aiEnabled && it.isNotBlank() },
            aiModelExtras = modelExtras,
        )
    }

    private fun deleteOrphanCaptureFile(path: String?) {
        if (path.isNullOrBlank()) return
        val store = pendingCaptures
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { store.discard(File(path)) }
                .onFailure { Timber.w(it, "Failed to delete discarded capture") }
        }
    }

    private data class ImageProcessingResult(
        val resultMap: Map<String, Any>,
        val qualityProps: Map<String, Any>,
        val combinedInferenceTimeMs: Long,
        val reportInference: () -> Unit = {},
    )

    private data class MemberRun(val probability: Float, val inferenceTimeMs: Long)

    companion object {
        private const val ICON_ROTATE_ANIM_MS = 200L
        private const val PREVIEW_MAX_DIMENSION_PX = 1440
        private const val ARG_SAVED_PHOTO_URI = "arg_saved_photo_uri"
        private const val ARG_SCREENING_ID = "arg_screening_id"
        private const val ARG_HANDOFF_DRAFT_ID = "arg_handoff_draft_id"
        private const val ARG_HANDOFF_QUESTIONNAIRE_ID = "arg_handoff_questionnaire_id"
        private const val ARG_HANDOFF_PRACTITIONER_ID = "arg_handoff_practitioner_id"
        private const val ARG_HANDOFF_TENANT_CODE = "arg_handoff_tenant_code"
        private const val ARG_HANDOFF_SITE_URL = "arg_handoff_site_url"
        private const val ARG_HANDOFF_OPERATION_ID = "arg_handoff_operation_id"
        private const val ARG_HANDOFF_INTENDED_DOC_ID = "arg_handoff_intended_doc_id"
        private const val ARG_HANDOFF_LINK_ID = "arg_handoff_link_id"
        private const val ARG_HANDOFF_ITEM_PATH = "arg_handoff_item_path"
        private const val ARG_HANDOFF_OCCURRENCE_INDEX = "arg_handoff_occurrence_index"
        private const val ARG_HANDOFF_SLOT_AMBIGUOUS = "arg_handoff_slot_ambiguous"
        private const val ARG_HANDOFF_PREV_DOC_ID = "arg_handoff_prev_doc_id"
        private const val ARG_HANDOFF_PREV_URL = "arg_handoff_prev_url"
        private const val MODEL_VERSION = "v38"

        /** Today's model with its shipped rule; only used for quality metrics when AI is off. */
        private val DEFAULT_MODEL =
            ActiveAiModel(ModelCatalog.BINARY, ModelCatalog.BINARY.defaultRule, RuleSource.SHIPPED)
        const val CAMERA_RESULT_KEY = "camera_result"
        const val CAMERA_RESULT_URI_KEY = "camera_result_uri"
        const val CAMERA_RESULT_OPERATION_ID = "camera_result_operation_id"
        const val CAMERA_RESULT_DOCUMENT_ID = "camera_result_document_id"
        const val CAMERA_PREDICTION_KEY = "camera_prediction"
        const val CAMERA_CONFIDENCE_KEY = "camera_confidence"

        /**
         * Prefix of the result keys that carry one member's result: the rest of the key is the URL
         * it is saved under on the QuestionnaireResponse answer (see `ModelDescriptor.resultUrlsOf`).
         */
        const val CAMERA_MEMBER_RESULT_KEY_PREFIX = "camera_member_result|"
        const val CAMERA_MODEL6_PREDICTION_KEY = "camera_model6_prediction"
        const val CAMERA_MODEL6_CONFIDENCE_KEY = "camera_model6_confidence"
        const val CAMERA_MODEL8_PREDICTION_KEY = "camera_model8_prediction"
        const val CAMERA_MODEL8_CONFIDENCE_KEY = "camera_model8_confidence"
        const val CAMERA_MODEL82_PREDICTION_KEY = "camera_model82_prediction"
        const val CAMERA_MODEL82_CONFIDENCE_KEY = "camera_model82_confidence"

        fun newInstance(
            screeningId: String? = null,
            handoff: CameraHandoffConfig? = null,
        ): CameraxLauncherFragment {
            return CameraxLauncherFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_SCREENING_ID, screeningId)
                    handoff?.let { cfg ->
                        putString(ARG_HANDOFF_DRAFT_ID, cfg.draftLogicalId)
                        putString(ARG_HANDOFF_QUESTIONNAIRE_ID, cfg.questionnaireId)
                        putString(ARG_HANDOFF_PRACTITIONER_ID, cfg.practitionerUserId)
                        putString(ARG_HANDOFF_TENANT_CODE, cfg.tenantCode)
                        putString(ARG_HANDOFF_SITE_URL, cfg.siteUrl)
                        putString(ARG_HANDOFF_OPERATION_ID, cfg.operationId)
                        putString(ARG_HANDOFF_INTENDED_DOC_ID, cfg.intendedDocumentId)
                        putString(ARG_HANDOFF_LINK_ID, cfg.linkId)
                        putStringArrayList(ARG_HANDOFF_ITEM_PATH, ArrayList(cfg.itemPath))
                        putInt(ARG_HANDOFF_OCCURRENCE_INDEX, cfg.occurrenceIndex)
                        putBoolean(ARG_HANDOFF_SLOT_AMBIGUOUS, cfg.slotAmbiguous)
                        putString(ARG_HANDOFF_PREV_DOC_ID, cfg.previousDocumentId)
                        putString(ARG_HANDOFF_PREV_URL, cfg.previousAttachmentUrl)
                    }
                }
            }
        }
    }

    data class CameraHandoffConfig(
        val draftLogicalId: String,
        val questionnaireId: String,
        val practitionerUserId: String,
        val tenantCode: String?,
        val siteUrl: String?,
        val operationId: String,
        val intendedDocumentId: String,
        val linkId: String,
        val itemPath: List<String>,
        val occurrenceIndex: Int,
        val slotAmbiguous: Boolean,
        val previousDocumentId: String?,
        val previousAttachmentUrl: String?,
    )
}
