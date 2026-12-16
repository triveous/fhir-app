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

package org.smartregister.fhircore.quest.ui.questionnaire

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.location.Location
import android.os.Bundle
import android.os.Parcelable
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.activity.viewModels
import androidx.core.os.bundleOf
import androidx.annotation.VisibleForTesting
import androidx.fragment.app.commit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withStarted
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.fhir.datacapture.QuestionnaireFragment
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ca.uhn.fhir.context.FhirContext
import org.hl7.fhir.r4.model.BooleanType
import org.json.JSONObject
import org.smartregister.fhircore.engine.util.extension.extractLogicalIdUuid
import org.smartregister.fhircore.engine.util.extension.launchActivityWithNoBackStackHistory
import org.smartregister.fhircore.quest.ui.appsetting.AppSettingActivity
import org.smartregister.fhircore.quest.ui.register.patients.RegisterViewModel
import org.hl7.fhir.r4.model.IdType
import org.hl7.fhir.r4.model.Questionnaire
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.hl7.fhir.r4.model.Reference
import org.hl7.fhir.r4.model.Resource
import org.hl7.fhir.r4.model.ResourceType
import org.hl7.fhir.r4.model.StringType
import org.smartregister.fhircore.engine.configuration.QuestionnaireConfig
import org.smartregister.fhircore.engine.configuration.app.LocationLogOptions
import org.smartregister.fhircore.engine.domain.model.ActionParameter
import org.smartregister.fhircore.engine.domain.model.ActionParameterType
import org.smartregister.fhircore.engine.domain.model.isEditable
import org.smartregister.fhircore.engine.domain.model.isReadOnly
import org.smartregister.fhircore.engine.ui.base.AlertDialogue
import org.smartregister.fhircore.engine.ui.base.BaseMultiLanguageActivity
import org.smartregister.fhircore.engine.util.DispatcherProvider
import org.smartregister.fhircore.engine.util.SharedPreferenceKey
import org.smartregister.fhircore.engine.util.analytics.AnalyticsLogger
import org.smartregister.fhircore.engine.util.extension.applyWindowInsetListener
import org.smartregister.fhircore.engine.util.extension.clearText
import org.smartregister.fhircore.engine.util.extension.encodeResourceToString
import org.smartregister.fhircore.engine.util.extension.logicalId
import org.smartregister.fhircore.engine.util.extension.parcelable
import org.smartregister.fhircore.engine.util.extension.parcelableArrayList
import org.smartregister.fhircore.engine.util.extension.showToast
import org.smartregister.fhircore.quest.R
import org.smartregister.fhircore.quest.databinding.QuestionnaireActivityBinding
import org.smartregister.fhircore.quest.util.CASE_LEVEL_AI_RESULT_LINK_ID
import org.smartregister.fhircore.quest.util.DeviceMetrics
import org.smartregister.fhircore.quest.util.DraftsUtils
import org.smartregister.fhircore.quest.util.LocationUtils
import org.smartregister.fhircore.quest.util.PermissionUtils
import org.smartregister.fhircore.quest.util.REFER_CASE_URL
import org.smartregister.fhircore.quest.util.ResourceUtils
import org.smartregister.fhircore.engine.util.FeatureFlagUtil
import org.smartregister.fhircore.quest.camerax.AttachmentSlotTarget
import org.smartregister.fhircore.quest.camerax.PendingCaptureStore
import org.smartregister.fhircore.quest.camerax.PendingPhotoOperation
import org.smartregister.fhircore.quest.camerax.PendingPhotoOperationStore
import org.smartregister.fhircore.quest.ml.AiModelSelection
import org.smartregister.fhircore.quest.ml.AiModelSelector
import org.smartregister.fhircore.quest.ml.PyTorchModelPrewarmer
import org.smartregister.fhircore.quest.ui.register.customui.extractDocumentReferenceId
import org.smartregister.fhircore.quest.util.PostHogAnalytics
import org.smartregister.fhircore.quest.util.ScreeningTimer
import timber.log.Timber
import java.io.Serializable
import java.util.LinkedList
import java.util.UUID
import javax.inject.Inject

private const val FLW_DISTRICT_LINK_ID = "patient-address-district"
private const val FLW_STATE_LINK_ID = "patient-address-state"

@AndroidEntryPoint
class QuestionnaireActivity : BaseMultiLanguageActivity(), QuestionnaireAttachmentHost {

  @Inject lateinit var dispatcherProvider: DispatcherProvider
  @Inject lateinit var featureFlagUtil: FeatureFlagUtil
  @Inject lateinit var aiModelSelector: AiModelSelector
  @Inject lateinit var pyTorchModelPrewarmer: PyTorchModelPrewarmer
  @Inject lateinit var pendingPhotoOperationStore: PendingPhotoOperationStore
  @Inject lateinit var pendingCaptureStore: PendingCaptureStore
  val viewModel by viewModels<QuestionnaireViewModel>()
  private lateinit var questionnaireConfig: QuestionnaireConfig
  private lateinit var actionParameters: ArrayList<ActionParameter>
  private lateinit var viewBinding: QuestionnaireActivityBinding
  private var questionnaire: Questionnaire? = null
  private var alertDialog: AlertDialog? = null
  private lateinit var fusedLocationClient: FusedLocationProviderClient
  var currentLocation: Location? = null
  private lateinit var locationPermissionLauncher: ActivityResultLauncher<Array<String>>
  private lateinit var activityResultLauncher: ActivityResultLauncher<Intent>
  private var questionnaireResponse: String? = null
  private var currentQR: QuestionnaireResponse? = null
  private var suspiciousImagesList: List<String> = emptyList()
  private var openedDraftLogicalId: String? = null
  private var shouldRestoreAutosavedDraft: Boolean = false
  private var openedFromExistingDraft: Boolean = false
  private val responseReadMutex = Mutex()
  private var autosaveLoopJob: Job? = null
  private val activeAttachmentHandoffs = MutableStateFlow<Set<String>>(emptySet())

  @VisibleForTesting
  internal var autosaveIntervalMs: Long = DEFAULT_AUTOSAVE_INTERVAL_MS

  private val aiResultLauncher =
    registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      val qrResult = viewModel.submissionQRResult
      val idTypes = viewModel.submissionIdTypes
      val isSuspicious = viewModel.isSuspiciousResult
      val aiClassId = viewModel.aiCaseClassId
      val activeScreeningId = viewModel.screeningId
      if (result.resultCode == Activity.RESULT_OK) {
        val referCase = result.data?.getBooleanExtra("refer_case", false) ?: false
        val aiVerdict = if (isSuspicious) "suspicious" else "non_suspicious"
        PostHogAnalytics.capture(
          PostHogAnalytics.Events.QUESTIONNAIRE_SUBMITTED,
          questionnaireAnalyticsProps(
            PostHogAnalytics.Props.REFER_CASE to referCase,
            PostHogAnalytics.Props.AI_VERDICT to aiVerdict,
            PostHogAnalytics.Props.AI_OVERRIDDEN to (referCase && !isSuspicious),
            PostHogAnalytics.Props.AI_CLASS to aiClassId,
          ),
        )
        ScreeningTimer.end(
          activeScreeningId,
          outcome = if (referCase) "refer_case" else "submitted",
          extraProps =
            screeningCompletionProps(
              PostHogAnalytics.Props.IS_SUSPICIOUS to isSuspicious,
            ),
        )

        if (referCase) {
          val referId = qrResult?.logicalId ?: result.data?.getStringExtra("questionnaireResponseId")
          qrResult?.addExtension(REFER_CASE_URL, BooleanType(true))
          referId?.takeIf { it.isNotBlank() }?.let { viewModel.updateReferCase(it) }
        }

        setResult(
          Activity.RESULT_OK,
          Intent().apply {
            if (qrResult != null) {
              putExtra(QUESTIONNAIRE_RESPONSE, qrResult as Serializable)
            }
            putExtra(
              QUESTIONNAIRE_SUBMISSION_EXTRACTED_RESOURCE_IDS,
              (idTypes ?: emptyList()) as Serializable,
            )
            if (::questionnaireConfig.isInitialized) {
              putExtra(QUESTIONNAIRE_CONFIG, questionnaireConfig as Parcelable)
            }
          },
        )
        finish()
      } else if (qrResult != null || viewModel.isSubmissionInFlight()) {
        // The case was already saved before AIResultActivity was launched, so dismissing that
        // screen (e.g. system back) cannot undo the submission. Close this activity with the
        // saved result; returning to the stale form would let the user submit the same case
        // again and register a duplicate.
        PostHogAnalytics.capture(
          PostHogAnalytics.Events.QUESTIONNAIRE_SUBMITTED,
          questionnaireAnalyticsProps(
            PostHogAnalytics.Props.REFER_CASE to false,
            PostHogAnalytics.Props.AI_VERDICT to
              (if (isSuspicious) "suspicious" else "non_suspicious"),
            PostHogAnalytics.Props.AI_OVERRIDDEN to false,
            PostHogAnalytics.Props.AI_CLASS to aiClassId,
          ),
        )
        ScreeningTimer.end(
          activeScreeningId,
          outcome = "submitted",
          extraProps =
            screeningCompletionProps(
              PostHogAnalytics.Props.IS_SUSPICIOUS to isSuspicious,
            ),
        )
        setResult(
          Activity.RESULT_OK,
          Intent().apply {
            if (qrResult != null) {
              putExtra(QUESTIONNAIRE_RESPONSE, qrResult as Serializable)
            }
            putExtra(
              QUESTIONNAIRE_SUBMISSION_EXTRACTED_RESOURCE_IDS,
              (idTypes ?: emptyList()) as Serializable,
            )
            if (::questionnaireConfig.isInitialized) {
              putExtra(QUESTIONNAIRE_CONFIG, questionnaireConfig as Parcelable)
            }
          },
        )
        finish()
      }
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    if (!viewModel.ensureConfigurationLoadedForResume(this)) {
      Timber.w("Application configuration not loaded (process recreated); restarting bootstrap")
      launchActivityWithNoBackStackHistory<AppSettingActivity>()
      return
    }

    setTheme(org.smartregister.fhircore.engine.R.style.AppTheme_Questionnaire)
    viewBinding = QuestionnaireActivityBinding.inflate(layoutInflater)
    setContentView(viewBinding.root)
    // Preserve the pre-edge-to-edge look now that Android 16 (targetSdk 36) enforces edge-to-edge
    // and no longer honors windowOptOutEdgeToEdgeEnforcement.
    applyWindowInsetListener()

    val restoredDraftId = savedInstanceState?.getString(SAVED_DRAFT_LOGICAL_ID)
    val restoredScreeningId = savedInstanceState?.getString(SAVED_SCREENING_ID)
    val restoredSubmissionInFlight =
      savedInstanceState?.getBoolean(SAVED_SUBMISSION_IN_FLIGHT, false) == true
    val restoredOpenedFromDraft =
      savedInstanceState?.getBoolean(SAVED_OPENED_FROM_DRAFT, false) == true

    with(intent) {
      parcelable<QuestionnaireConfig>(QUESTIONNAIRE_CONFIG)?.also { questionnaireConfig = it }
      actionParameters = parcelableArrayList(QUESTIONNAIRE_ACTION_PARAMETERS) ?: arrayListOf()
      questionnaireResponse = getStringExtra(QUESTIONNAIRE_RESPONSE_PREFILL)
    }

    if (!::questionnaireConfig.isInitialized) {
      showToast(getString(R.string.missing_questionnaire_config))
      finish()
      return
    }

    if (viewModel.screeningId == null && !restoredScreeningId.isNullOrBlank()) {
      viewModel.screeningId = restoredScreeningId
    }
    if (restoredSubmissionInFlight) {
      viewModel.markSubmissionInFlightFromRecreation()
    }

    val intentDraftId =
      intent.getStringExtra(DRAFT_RESOURCE_ID)?.takeIf { it.isNotBlank() }?.extractLogicalIdUuid()
    openedDraftLogicalId =
      viewModel.activeDraftLogicalId?.takeIf { it.isNotBlank() }
        ?: restoredDraftId?.takeIf { it.isNotBlank() }?.extractLogicalIdUuid()
        ?: intentDraftId
        ?: extractResponseLogicalId(questionnaireResponse)
        ?: if (isDraftSessionEligibleForConfig()) {
          UUID.randomUUID().toString()
        } else {
          null
        }
    viewModel.activeDraftLogicalId = openedDraftLogicalId
    openedFromExistingDraft = restoredOpenedFromDraft || intentDraftId != null
    shouldRestoreAutosavedDraft =
      (savedInstanceState != null && !restoredDraftId.isNullOrBlank()) || intentDraftId != null

    if (viewModel.screeningId == null && isFreshRegistrationQuestionnaire()) {
      viewModel.screeningId = ScreeningTimer.start(DeviceMetrics.batteryPct(this))
    }
    if (!questionnaireConfig.isReadOnly()) {
      // Ensure `.pt` assets are extracted to disk while the form is filled (0 MB native RAM).
      lifecycleScope.launch(dispatcherProvider.io()) {
        // Initialise the provider while the user fills out demographics. No camera is opened
        // and permission is still requested only by the camera dialog.
        if (isFreshRegistrationQuestionnaire() &&
          checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
          runCatching { ProcessCameraProvider.getInstance(applicationContext) }
            .onFailure { Timber.w(it, "Camera provider warm-up failed") }
        }
        pyTorchModelPrewarmer.prewarmIfPyTorchSelected()
      }
    }

    // Set up the toolbar before anything that can suspend or bail out, so the screen never shows the
    // layout's design-time defaults. Previously this ran inside renderQuestionnaire(), which is
    // skipped on a recreated activity, leaving the placeholder title on screen.
    setupQuestionnaireToolbar()
    observeDraftAutosaveStatus()

    viewModel.questionnaireProgressStateLiveData.observe(this) { progressState ->
      alertDialog =
        if (progressState?.active == false) {
          alertDialog?.dismiss()
          null
        } else {
          when (progressState) {
            is QuestionnaireProgressState.ExtractionInProgress ->
              AlertDialogue.showProgressAlert(this, R.string.extraction_in_progress)
            is QuestionnaireProgressState.QuestionnaireLaunch ->
              AlertDialogue.showProgressAlert(this, R.string.loading_questionnaire)
            else -> null
          }
        }
    }

    if (viewModel.isSubmissionInFlight()) {
      if (viewModel.hasLiveSubmissionInThisProcess() || viewModel.submissionQRResult != null) {
        Timber.i(
          "QuestionnaireActivity recreated while submission is already in flight/completed; " +
            "skipping questionnaire rebuild",
        )
        return
      }
      // Process died after saving SAVED_SUBMISSION_IN_FLIGHT: reconcile rather than resubmitting
      // or leaving the user stranded on an empty screen.
      reconcileRestoredSubmissionAfterProcessDeath(savedInstanceState)
      return
    }

    startQuestionnaireUi(savedInstanceState)
  }

  private fun reconcileRestoredSubmissionAfterProcessDeath(savedInstanceState: Bundle?) {
    lifecycleScope.launch {
      val draftId = openedDraftLogicalId
      if (!draftId.isNullOrBlank() && viewModel.isResponseAlreadyCompleted(draftId)) {
        viewModel.removeSubmittedDraft(draftId, draftId)
        RegisterViewModel.clearOpenedDraftIfMatches(draftId)
        showToast(getString(R.string.draft_already_submitted), Toast.LENGTH_LONG)
        finish()
        return@launch
      }
      viewModel.allowSubmissionRetry()
      showToast(getString(R.string.submission_interrupted_recovery_message), Toast.LENGTH_LONG)
      startQuestionnaireUi(savedInstanceState)
    }
  }

  private fun startQuestionnaireUi(savedInstanceState: Bundle?) {
    // Always (re)build the form, never only on first creation. Turning on battery saver flips the
    // system into dark mode, and that `uiMode` configuration change destroys and recreates this
    // activity; a low-memory kill or a crash restore does the same. `savedInstanceState` is then
    // non-null, and because onSaveInstanceState() wipes the bundle the FragmentManager has no
    // QuestionnaireFragment to restore either — so skipping the call left the user on an empty
    // white container. renderQuestionnaire() is idempotent: it no-ops when the fragment is attached.
    if (savedInstanceState != null) {
      Timber.i("QuestionnaireActivity recreated; rebuilding questionnaire ${questionnaireConfig.id}")
      PostHogAnalytics.capture(
        PostHogAnalytics.Events.QUESTIONNAIRE_RECREATED,
        questionnaireAnalyticsProps(),
      )
    }
    renderQuestionnaire()

    PostHogAnalytics.captureScreenView("QuestionnaireActivity")
    PostHogAnalytics.capture(
      PostHogAnalytics.Events.QUESTIONNAIRE_OPENED,
      questionnaireAnalyticsProps(),
    )

    setupLocationServices()

    this.onBackPressedDispatcher.addCallback(
      this,
      object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
          handleBackPress()
        }
      },
    )
  }

  fun setupLocationServices() {
    if (
      viewModel.applicationConfiguration.logGpsLocation.contains(LocationLogOptions.QUESTIONNAIRE)
    ) {
      fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)

      if (!LocationUtils.isLocationEnabled(this)) {
        openLocationServicesSettings()
      }

      if (!hasLocationPermissions()) {
        showToast(getString(R.string.location_permission_reason))
        launchLocationPermissionsDialog()
      }

      if (LocationUtils.isLocationEnabled(this) && hasLocationPermissions()) {
        fetchLocation(true)
      }
    }
  }

  fun hasLocationPermissions(): Boolean {
    return PermissionUtils.checkPermissions(
      this,
      listOf(
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.ACCESS_FINE_LOCATION,
      ),
    )
  }

  fun openLocationServicesSettings() {
    activityResultLauncher =
      PermissionUtils.getStartActivityForResultLauncher(this) { resultCode, _ ->
        if (resultCode == RESULT_OK || hasLocationPermissions()) {
          fetchLocation()
        }
      }

    val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
    showLocationSettingsDialog(intent)
  }

  private fun showLocationSettingsDialog(intent: Intent) {
    viewModel.setProgressState(QuestionnaireProgressState.QuestionnaireLaunch(false))
    AlertDialog.Builder(this)
      .setMessage(getString(R.string.location_services_disabled))
      .setCancelable(true)
      .setPositiveButton(getString(R.string.yes)) { _, _ -> activityResultLauncher.launch(intent) }
      .setNegativeButton(getString(R.string.no)) { dialog, _ -> dialog.cancel() }
      .show()
  }

  fun launchLocationPermissionsDialog() {
    locationPermissionLauncher =
      PermissionUtils.getLocationPermissionLauncher(
        this,
        onFineLocationPermissionGranted = { fetchLocation(true) },
        onCoarseLocationPermissionGranted = { fetchLocation(false) },
        onLocationPermissionDenied = {
          Toast.makeText(
              this,
              getString(R.string.location_permissions_denied),
              Toast.LENGTH_SHORT,
            )
            .show()
          Timber.e("Location permissions denied")
        },
      )

    locationPermissionLauncher.launch(
      arrayOf(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
      ),
    )
  }

  fun fetchLocation(highAccuracy: Boolean = true) {
    lifecycleScope.launch {
      try {
        if (highAccuracy) {
          currentLocation =
            LocationUtils.getAccurateLocation(fusedLocationClient, dispatcherProvider.io())
        } else {
          currentLocation =
            LocationUtils.getApproximateLocation(fusedLocationClient, dispatcherProvider.io())
        }
      } catch (e: Exception) {
        Timber.e(e, "Failed to get GPS location for questionnaire: ${questionnaireConfig.id}")
      } finally {
        if (currentLocation == null) {
          this@QuestionnaireActivity.showToast("Failed to get GPS location", Toast.LENGTH_LONG)
        }
      }
    }
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.clear()
    openedDraftLogicalId?.let { outState.putString(SAVED_DRAFT_LOGICAL_ID, it) }
    outState.putBoolean(SAVED_OPENED_FROM_DRAFT, openedFromExistingDraft)
    viewModel.screeningId?.let { outState.putString(SAVED_SCREENING_ID, it) }
    if (viewModel.isSubmissionInFlight()) {
      outState.putBoolean(SAVED_SUBMISSION_IN_FLIGHT, true)
    }
  }

  override fun onPause() {
    requestLifecycleFlush()
    super.onPause()
  }

  override fun onStop() {
    requestLifecycleFlush()
    super.onStop()
  }

  override fun onDestroy() {
    stopAutosaveLoop()
    super.onDestroy()
  }

  private fun isDraftSessionEligibleForConfig(): Boolean =
    ::questionnaireConfig.isInitialized &&
      questionnaireConfig.saveDraft &&
      !questionnaireConfig.isReadOnly() &&
      !questionnaireConfig.isEditable()

  private fun isDraftAutosaveEligible(): Boolean =
    isDraftSessionEligibleForConfig() &&
      questionnaire?.experimental != true &&
      !openedDraftLogicalId.isNullOrBlank() &&
      !viewModel.isSubmissionInFlight() &&
      !viewModel.isDraftSaveInProgress()

  private fun isQuestionnaireFragmentReady(): Boolean {
    val fragment = supportFragmentManager.findFragmentByTag(QUESTIONNAIRE_FRAGMENT_TAG) as? QuestionnaireFragment
    return fragment != null && fragment.isAdded && fragment.view != null
  }

  private fun requestLifecycleFlush() {
    if (isFinishing || !isDraftAutosaveEligible() || !isQuestionnaireFragmentReady()) return
    lifecycleScope.launch {
      try {
        val response = readDetachedQuestionnaireResponse(skipIfBusy = false) ?: return@launch
        viewModel.autosaveDraftForBackground(response)
      } catch (cancellation: CancellationException) {
        throw cancellation
      } catch (exception: Exception) {
        Timber.w(exception, "Failed to collect questionnaire response for lifecycle autosave flush")
      }
    }
  }

  private fun observeDraftAutosaveStatus() {
    viewBinding.draftAutosaveStatus.setOnClickListener {
      if (viewModel.draftAutosaveStatus.value is DraftAutosaveStatus.Failed) {
        retryAutosaveNow()
      }
    }
    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        viewModel.draftAutosaveStatus.collect { status ->
          if (!isDraftSessionEligibleForConfig()) {
            viewBinding.draftAutosaveStatus.visibility = View.GONE
            return@collect
          }
          when (status) {
            DraftAutosaveStatus.Idle -> viewBinding.draftAutosaveStatus.visibility = View.GONE
            DraftAutosaveStatus.Saving -> {
              viewBinding.draftAutosaveStatus.visibility = View.VISIBLE
              viewBinding.draftAutosaveStatus.text = getString(R.string.draft_status_saving)
              viewBinding.draftAutosaveStatus.isClickable = false
            }
            is DraftAutosaveStatus.Saved -> {
              viewBinding.draftAutosaveStatus.visibility = View.VISIBLE
              viewBinding.draftAutosaveStatus.text = getString(R.string.draft_status_saved)
              viewBinding.draftAutosaveStatus.isClickable = false
            }
            is DraftAutosaveStatus.Failed -> {
              viewBinding.draftAutosaveStatus.visibility = View.VISIBLE
              viewBinding.draftAutosaveStatus.text = getString(R.string.draft_status_failed_retry)
              viewBinding.draftAutosaveStatus.isClickable = status.canRetry
            }
          }
        }
      }
    }
  }

  private fun retryAutosaveNow() {
    if (!isDraftAutosaveEligible() || !isQuestionnaireFragmentReady()) return
    lifecycleScope.launch {
      val snapshot = readDetachedQuestionnaireResponse(skipIfBusy = false) ?: return@launch
      viewModel.flushAutosave(snapshot, forceCheckDisk = true)
    }
  }

  private fun startAutosaveLoopIfEligible() {
    if (!isDraftAutosaveEligible()) return
    if (autosaveLoopJob?.isActive == true) return
    autosaveLoopJob =
      lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.RESUMED) {
          if (!viewModel.hasSessionBaselineCaptured() && isQuestionnaireFragmentReady()) {
            readDetachedQuestionnaireResponse(skipIfBusy = false)?.let { initial ->
              viewModel.captureInitialDraftBaseline(initial)
            }
          }
          while (isActive && isDraftAutosaveEligible()) {
            delay(autosaveIntervalMs)
            if (!isDraftAutosaveEligible() || !isQuestionnaireFragmentReady()) continue
            val snapshot = readDetachedQuestionnaireResponse(skipIfBusy = true) ?: continue
            viewModel.enqueueAutosaveSnapshot(snapshot)
          }
        }
      }
  }

  private fun stopAutosaveLoop() {
    autosaveLoopJob?.cancel()
    autosaveLoopJob = null
  }

  /** Applies the toolbar chrome. Safe to call on every creation, including a recreated activity. */
  private fun setupQuestionnaireToolbar() {
    with(viewBinding) {
      questionnaireToolbar.apply {
        setNavigationIcon(R.drawable.ic_arrow_back)
        setNavigationOnClickListener { handleBackPress() }
      }
      questionnaireTitle.apply { text = getString(R.string.add_case) }
      clearAll.apply {
        visibility = if (questionnaireConfig.showClearAll) View.VISIBLE else View.GONE
        setOnClickListener {
          // TODO Clear current QuestionnaireResponse items -> SDK
        }
      }
    }
  }

  private fun renderQuestionnaire() {
    lifecycleScope.launch {
      if (supportFragmentManager.findFragmentByTag(QUESTIONNAIRE_FRAGMENT_TAG) == null) {
        viewModel.setProgressState(QuestionnaireProgressState.QuestionnaireLaunch(true))

        questionnaire = withContext(dispatcherProvider.io()) {
          viewModel.retrieveQuestionnaire(
            questionnaireConfig, actionParameters, sharedPreferencesHelper.getLanguageCode(),
          )
        }

        val loadedQuestionnaire = questionnaire
        if (loadedQuestionnaire == null) {
          // The questionnaire is not in the local database yet — most commonly because the sync
          // (especially the first-time sync) has not finished downloading it. Show a friendly,
          // actionable message instead of a technical error and close the screen.
          Timber.w("Questionnaire ${questionnaireConfig.id} not available locally yet; sync may still be in progress")
          showToast(getString(R.string.questionnaire_not_found), Toast.LENGTH_LONG)
          viewModel.setProgressState(QuestionnaireProgressState.QuestionnaireLaunch(false))
          finish()
          return@launch
        }

        try {
          val draftId = openedDraftLogicalId
          if (isDraftSessionEligibleForConfig() &&
            loadedQuestionnaire.experimental != true &&
            !draftId.isNullOrBlank()
          ) {
            if (viewModel.isResponseAlreadyCompleted(draftId)) {
              viewModel.removeSubmittedDraft(draftId, draftId)
              RegisterViewModel.clearOpenedDraftIfMatches(draftId)
              showToast(getString(R.string.draft_already_submitted), Toast.LENGTH_LONG)
              finish()
              return@launch
            }
            val reconciliationReport = viewModel.reconcilePendingPhotoOperations(draftId)
            if (reconciliationReport.issues.isNotEmpty() && !isFinishing && !isDestroyed) {
              AlertDialogue.showInfoAlert(
                context = this@QuestionnaireActivity,
                message = getString(R.string.photo_recovery_issue_message),
                title = getString(R.string.photo_recovery_issue_title),
              )
            }
          }

          if (shouldRestoreAutosavedDraft) {
            shouldRestoreAutosavedDraft = false
            // After a recreation the previous activity's last save may still be running.
            viewModel.flushAutosave(null)
            viewModel.loadDraftJsonByLogicalId(draftId)?.let { restoredJson ->
              questionnaireResponse = restoredJson
              // Restored answers are the user's work, not a blank baseline. Without this, undoing an
              // edit back to them would look like an emptied form and delete the draft.
              openedFromExistingDraft = true
            }
          }
          val questionnaireFragmentBuilder = buildQuestionnaireFragment(loadedQuestionnaire)
          // Loading the questionnaire suspends, so by now the user may have backgrounded the app and
          // the FragmentManager may have saved its state — commit() throws IllegalStateException in
          // that window. Waiting for STARTED commits when the user comes back instead of crashing or
          // dropping the transaction and leaving the container empty.
          withStarted {
            supportFragmentManager.commit {
              setReorderingAllowed(true)
              add(R.id.container, questionnaireFragmentBuilder.build(), QUESTIONNAIRE_FRAGMENT_TAG)
            }
          }

          registerFragmentResultListener()
          draftId?.let { id ->
            viewModel.configureDraftAutosaveSession(
              draftLogicalId = id,
              questionnaireId = questionnaireConfig.id,
              openedFromExistingDraft = openedFromExistingDraft,
              isEligible = isDraftAutosaveEligible(),
            )
          }
          startAutosaveLoopIfEligible()
          ScreeningTimer.markStep(viewModel.screeningId, "questionnaire_loaded")
        } catch (nullPointerException: NullPointerException) {
          Timber.e(nullPointerException, "Failed to render questionnaire ${questionnaireConfig.id}")
          showToast(getString(R.string.questionnaire_not_found), Toast.LENGTH_LONG)
          finish()
        } finally {
          viewModel.setProgressState(QuestionnaireProgressState.QuestionnaireLaunch(false))
        }
      } else {
        openedDraftLogicalId?.let { id ->
          viewModel.configureDraftAutosaveSession(
            draftLogicalId = id,
            questionnaireId = questionnaireConfig.id,
            openedFromExistingDraft = openedFromExistingDraft,
            isEligible = isDraftAutosaveEligible(),
          )
        }
        startAutosaveLoopIfEligible()
      }
    }
  }

  private suspend fun buildQuestionnaireFragment(
    questionnaire: Questionnaire,
  ): QuestionnaireFragment.Builder {
    if (questionnaire.subjectType.isNullOrEmpty()) {
      showToast(getString(R.string.missing_subject_type))
      Timber.e(
        "Missing subject type on questionnaire. Provide Questionnaire.subjectType to resolve.",
      )
      finish()
    }
    // Pre-fill the District/State fields from the logged-in FLW's stored location. This overwrites
    // the questionnaire's hardcoded `initial` defaults so a fresh form opens with the FLW values.
    // Edit/draft flows supply a saved QuestionnaireResponse which still correctly overrides these.
    val formJson = withContext(dispatcherProvider.default()) {
      applyFlwLocationInitialValues(questionnaire)
      // This freshly loaded form is still private to this launch. Encode it directly before
      // handing it to the SDK, without deep-copying every item and translation on the UI thread.
      FhirContext.forR4Cached().newJsonParser().encodeResourceToString(questionnaire)
    }

    val questionnaireFragmentBuilder =
      QuestionnaireFragment.builder()
        .setQuestionnaire(formJson)
        .showReviewPageBeforeSubmit(true)
        .setCustomQuestionnaireItemViewHolderFactoryMatchersProvider(
          OPENSRP_ITEM_VIEWHOLDER_FACTORY_MATCHERS_PROVIDER,
        )
        .showAsterisk(questionnaireConfig.showRequiredTextAsterisk)
        .showRequiredText(questionnaireConfig.showRequiredText)

    questionnaireResponse?.takeIf { it.isNotBlank() }?.let {
      questionnaireFragmentBuilder.setQuestionnaireResponse(it)
    }

    val questionnaireSubjectType = questionnaire.subjectType.firstOrNull()?.code
    val resourceType =
      questionnaireConfig.resourceType ?: questionnaireSubjectType?.let { ResourceType.valueOf(it) }
    val resourceIdentifier = questionnaireConfig.resourceIdentifier

    if (resourceType != null && !resourceIdentifier.isNullOrEmpty()) {
      // Add subject and other configured resource to launchContext
      val launchContextResources =
        LinkedList<Resource>().apply {
          viewModel.loadResource(resourceType, resourceIdentifier)?.let { add(it) }
          addAll(
            // Exclude the subject resource its already added
            viewModel.retrievePopulationResources(
              actionParameters.filterNot {
                it.paramType == ActionParameterType.QUESTIONNAIRE_RESPONSE_POPULATION_RESOURCE &&
                  resourceType == it.resourceType &&
                  resourceIdentifier.equals(it.value, ignoreCase = true)
              },
            ),
          )
        }

      if (launchContextResources.isNotEmpty()) {
        val contextMap = withContext(dispatcherProvider.default()) {
          launchContextResources.associate {
            it.resourceType.name.lowercase() to it.encodeResourceToString()
          }
        }
        questionnaireFragmentBuilder.setQuestionnaireLaunchContextMap(contextMap)
      }

      // Populate questionnaire with latest QuestionnaireResponse
      if (questionnaireConfig.isEditable()) {
        val latestQuestionnaireResponse =
          viewModel.searchLatestQuestionnaireResponse(
            resourceId = resourceIdentifier,
            resourceType = resourceType,
            questionnaireId = questionnaire.logicalId,
          )

        val questionnaireResponse =
          QuestionnaireResponse().apply {
            item = latestQuestionnaireResponse?.item
            // Clearing the text prompts the SDK to re-process the content, which includes HTML
            clearText()
          }

        if (viewModel.validateQuestionnaireResponse(questionnaire, questionnaireResponse, this)) {
          questionnaireFragmentBuilder.setQuestionnaireResponse(
            withContext(dispatcherProvider.default()) { questionnaireResponse.encodeResourceToString() },
          )
        } else {
          showToast(getString(R.string.error_populating_questionnaire))
        }
      }
    }
    return questionnaireFragmentBuilder
  }

  /**
   * Pre-fills the District/State questionnaire items with the FLW's location stored at login (from
   * the Practitioner resource address). When no value was stored — e.g. the server sent no
   * district/state — the items are left untouched so the drop-downs open empty. Any unexpected
   * failure is logged and swallowed so the questionnaire still renders.
   */
  private fun applyFlwLocationInitialValues(questionnaire: Questionnaire) {
    try {
      val flwDistrict =
        sharedPreferencesHelper
          .read(SharedPreferenceKey.FLW_DISTRICT.name, null)
          ?.trim()
          ?.takeIf { it.isNotEmpty() }
      val flwState =
        sharedPreferencesHelper
          .read(SharedPreferenceKey.FLW_STATE.name, null)
          ?.trim()
          ?.takeIf { it.isNotEmpty() }

      if (flwDistrict == null && flwState == null) return

      questionnaire.item.setFlwLocationInitialValues(district = flwDistrict, state = flwState)
    } catch (e: Exception) {
      Timber.e(e, "Failed to pre-fill FLW district/state; leaving the fields empty")
    }
  }

  private fun List<Questionnaire.QuestionnaireItemComponent>.setFlwLocationInitialValues(
    district: String?,
    state: String?,
  ) {
    forEach { item ->
      when (item.linkId) {
        FLW_DISTRICT_LINK_ID -> district?.let { item.setInitialValue(it) }
        FLW_STATE_LINK_ID -> state?.let { item.setInitialValue(it) }
      }
      if (item.hasItem()) item.item.setFlwLocationInitialValues(district = district, state = state)
    }
  }

  /**
   * Items with answerOption (drop-downs) cannot carry `initial` (FHIR rule que-11), so the option
   * matching [value] is flagged `initialSelected` instead; when no option matches the item is left
   * without a default. Items without answerOption keep using `initial`.
   *
   * An exact (trimmed, case-insensitive) match is preferred; otherwise parenthetical aliases and
   * extra whitespace are ignored so that e.g. a Practitioner address of "Delhi" or "Belagavi"
   * still selects the "Delhi (NCT)" / "Belagavi (Belgaum)" option.
   */
  private fun Questionnaire.QuestionnaireItemComponent.setInitialValue(value: String) {
    if (hasAnswerOption()) {
      initial = emptyList()
      val matchedOption =
        answerOption.firstOrNull { option ->
          option.value?.primitiveValue()?.trim().equals(value.trim(), ignoreCase = true)
        }
          ?: answerOption.firstOrNull { option ->
            option.value?.primitiveValue()?.normalizedLocation() == value.normalizedLocation()
          }
      answerOption.forEach { option -> option.initialSelected = option === matchedOption }
    } else {
      initial =
        listOf(
          Questionnaire.QuestionnaireItemInitialComponent().setValue(StringType(value)),
        )
    }
  }

  /** Lowercases and drops parenthetical aliases and redundant whitespace for option matching. */
  private fun String.normalizedLocation(): String =
    replace(Regex("\\(.*?\\)"), " ").replace(Regex("\\s+"), " ").trim().lowercase()

  private fun registerFragmentResultListener() {
    supportFragmentManager.setFragmentResultListener(
      QuestionnaireFragment.SUBMIT_REQUEST_KEY,
      this,
    ) { _, _ ->
      lifecycleScope.launch {
        // Close questionnaire if opened in read only mode or if experimental
        if (questionnaireConfig.isReadOnly() || questionnaire?.experimental == true) {
          finish()
          return@launch
        }
        if (hasUnresolvedAttachmentHandoff()) {
          releaseQuestionnaireSubmissionLock()
          showToast(getString(R.string.photo_save_in_progress_wait), Toast.LENGTH_SHORT)
          return@launch
        }
        // Single submission per questionnaire session: acquire the guard BEFORE the first
        // suspending final read so autosave ticks and Back presses cannot interleave.
        if (!viewModel.tryStartSubmission()) {
          Timber.w(
            "Ignoring duplicate submission of questionnaire ${questionnaireConfig.id}; " +
              "a submission is already in progress or completed",
          )
          return@launch
        }
        stopAutosaveLoop()
        viewModel.prepareCoordinatorForSubmission()

        val questionnaireResponse = readDetachedQuestionnaireResponse(skipIfBusy = false)
        questionnaireResponse?.language = viewModel.languageCode
        if (questionnaireResponse == null || questionnaire == null) {
          viewModel.allowSubmissionRetry()
          viewModel.resumeCoordinatorAfterTerminalCancel()
          startAutosaveLoopIfEligible()
          releaseQuestionnaireSubmissionLock()
          return@launch
        }
        if (openedDraftLogicalId != null) {
          questionnaireResponse.id = openedDraftLogicalId
        }
        // Not isDraftAutosaveEligible(): that is false from here on, because this submission already
        // holds the latch. Photo operations are not replayed here. The form being submitted is the
        // truth, and a replay could purge a photo that it still references.
        if (isDraftSessionEligibleForConfig() && !openedDraftLogicalId.isNullOrBlank()) {
          viewModel.saveFinalPreSubmitCheckpoint(questionnaireResponse)
        }
        try {
          viewModel.run {
              currentLocation?.let { gpsLocation ->
                runCatching { ResourceUtils.createFhirLocationFromGpsLocation(gpsLocation = gpsLocation) }
                  .onSuccess { questionnaireResponse.contained.add(it) }
                  .onFailure { Timber.w(it, "Skipping invalid GPS location during submission") }
              }
              val ref = Reference().apply { reference = "Practitioner/${viewModel.getUserName()}" }
              // set author
              questionnaireResponse.author = ref

              // Reconcile the screening-image DocumentReferences against the local engine (flip
              // DRAFT -> SUBMITTED, drop any answer whose DocumentReference is missing locally). The
              // logic lives in the ViewModel so it is unit tested; the Activity only turns the missing
              // -reference result into analytics.
              val docReferenceReconciliation =
                viewModel.reconcileDocumentReferencesForSubmission(questionnaireResponse)
              docReferenceReconciliation.missingReferences.forEach { missing ->
                PostHogAnalytics.captureError(
                  "QuestionnaireActivity",
                  "DocumentReference missing at submit",
                  mapOf(
                    PostHogAnalytics.Props.DOCUMENT_ID to missing.documentReferenceId,
                    "link_id" to missing.linkId,
                    PostHogAnalytics.Props.QUESTIONNAIRE_ID to questionnaireConfig.id,
                    PostHogAnalytics.Props.SCREENING_ID to viewModel.screeningId,
                  ),
                )
              }
              // The document could not be flipped to SUBMITTED, so the sync worker will never see it
              // and its image will never leave the device — silent until now.
              docReferenceReconciliation.failedFlips.forEach { failed ->
                PostHogAnalytics.captureError(
                  "QuestionnaireActivity",
                  "DocumentReference flip to SUBMITTED failed; image will not upload",
                  mapOf(
                    PostHogAnalytics.Props.DOCUMENT_ID to failed.documentReferenceId,
                    "link_id" to failed.linkId,
                    PostHogAnalytics.Props.QUESTIONNAIRE_ID to questionnaireConfig.id,
                    PostHogAnalytics.Props.SCREENING_ID to viewModel.screeningId,
                  ),
                )
              }
              // Not an error: the image was uploaded and the local row purged, so the reference the
              // response carries still resolves. Tracked separately so it never gets confused with
              // the dangling-reference case above.
              docReferenceReconciliation.uploadedButPurgedIds.forEach { documentId ->
                PostHogAnalytics.capture(
                  AnalyticsLogger.Events.DOCUMENT_REFERENCE_RESOLVED_FROM_LEDGER,
                  mapOf(
                    PostHogAnalytics.Props.DOCUMENT_ID to documentId,
                    PostHogAnalytics.Props.QUESTIONNAIRE_ID to questionnaireConfig.id,
                    PostHogAnalytics.Props.SCREENING_ID to viewModel.screeningId,
                  ),
                )
              }

              val aiEnabled = featureFlagUtil.isAiInferenceEnabled()

              if (aiEnabled) {
                // The model + rule this screening ran with (locked when its first photo was taken).
                val aiSelection = aiModelSelector.forScreening(viewModel.screeningId)
                val activeModel = (aiSelection as? AiModelSelection.Ready)?.active
                val aiSummary =
                  if (activeModel != null) {
                    viewModel.summarizeAiInference(questionnaireResponse, questionnaire, activeModel)
                  } else {
                    viewModel.summarizeAiInference(questionnaireResponse, questionnaire)
                  }
                val isSuspicious = aiSummary.isSuspicious
                val suspiciousImages = aiSummary.suspiciousImages

                // Same field as always: 2-class sites keep `suspicious` / `non-suspicious`, 3-class
                // sites write the case's class id (e.g. `low-risk-suspicious`).
                val aiResultValue = aiSummary.caseClass.caseValue
                val aiResultItem = QuestionnaireResponse.QuestionnaireResponseItemComponent().apply {
                  linkId = CASE_LEVEL_AI_RESULT_LINK_ID
                  addAnswer(
                    QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent().apply {
                      value = StringType(aiResultValue)
                    }
                  )
                }
                questionnaireResponse.addItem(aiResultItem)

                activeModel?.let { questionnaireResponse.recordAiModelAndRule(it) }

                val aiInferenceProps =
                  questionnaireAnalyticsProps(
                      PostHogAnalytics.Props.IS_SUSPICIOUS to isSuspicious,
                      PostHogAnalytics.Props.IMAGE_COUNT to aiSummary.imageCount,
                      PostHogAnalytics.Props.SUSPICIOUS_IMAGE_COUNT to aiSummary.suspiciousImageCount,
                      PostHogAnalytics.Props.NON_SUSPICIOUS_IMAGE_COUNT to aiSummary.nonSuspiciousImageCount,
                      PostHogAnalytics.Props.LOW_CONFIDENCE_IMAGE_COUNT to aiSummary.lowConfidenceImageCount,
                      PostHogAnalytics.Props.MEAN_CONFIDENCE to aiSummary.meanConfidence,
                      PostHogAnalytics.Props.AI_CLASS to aiSummary.caseClass.id,
                      PostHogAnalytics.Props.MODEL_ID to aiSummary.modelId,
                      PostHogAnalytics.Props.RULE_ID to activeModel?.rule?.id,
                      PostHogAnalytics.Props.RULE_VERSION to activeModel?.rule?.version,
                      PostHogAnalytics.Props.RULE_SOURCE to activeModel?.ruleSource?.telemetryName,
                      PostHogAnalytics.Props.CLASS_IMAGE_COUNTS to aiSummary.classImageCounts,
                    )
                    .toMutableMap()
                    .apply { putAll(DeviceMetrics.snapshot(this@QuestionnaireActivity)) }
                PostHogAnalytics.capture(
                  PostHogAnalytics.Events.AI_INFERENCE_COMPLETED,
                  aiInferenceProps,
                )
                Timber.d("=== About to launch AIResultActivity ===")
                currentQR = questionnaireResponse
                viewModel.isSuspiciousResult = isSuspicious
                viewModel.aiCaseClassId = aiSummary.caseClass.id
                suspiciousImagesList = suspiciousImages

                ScreeningTimer.markStep(viewModel.screeningId, "submission_started")
                viewModel.setProgressState(QuestionnaireProgressState.ExtractionInProgress(true))
                viewModel.handleQuestionnaireSubmission(
                  questionnaire = questionnaire!!,
                  currentQuestionnaireResponse = questionnaireResponse,
                  questionnaireConfig = questionnaireConfig,
                  actionParameters = actionParameters,
                  context = this@QuestionnaireActivity,
                  draftResourceId = openedDraftLogicalId,
                  onSubmissionAbandoned = ::onQuestionnaireSubmissionAbandoned,
                  onIncompleteSubmission = ::reportIncompleteSubmission,
                ) { idTypes, qrResult ->
                  viewModel.setProgressState(QuestionnaireProgressState.ExtractionInProgress(false))
                  viewModel.submissionIdTypes = idTypes
                  viewModel.submissionQRResult = qrResult
                  ScreeningTimer.markStep(viewModel.screeningId, "submission_completed")

                  val intent = Intent(this@QuestionnaireActivity, AIResultActivity::class.java)
                  intent.putExtra("isSuspicious", isSuspicious)
                  intent.putExtra(AIResultActivity.EXTRA_AI_CLASS_ID, aiSummary.caseClass.id)
                  intent.putExtra(AIResultActivity.EXTRA_AI_MODEL_ID, aiSummary.modelId)
                  intent.putStringArrayListExtra("suspiciousImages", ArrayList(suspiciousImages))
                  intent.putExtra("questionnaireResponseId", qrResult.logicalId)
                  intent.putExtra(PostHogAnalytics.Props.SCREENING_ID, viewModel.screeningId)
                  aiResultLauncher.launch(intent)
                }
              } else {
                // AI inference disabled — skip AI result screen and submit directly
                Timber.d("=== AI inference disabled, submitting directly ===")
                PostHogAnalytics.capture(
                  PostHogAnalytics.Events.QUESTIONNAIRE_SUBMITTED,
                  questionnaireAnalyticsProps(
                    PostHogAnalytics.Props.AI_VERDICT to "disabled",
                    PostHogAnalytics.Props.AI_OVERRIDDEN to false,
                  ),
                )
                ScreeningTimer.markStep(viewModel.screeningId, "submission_started")
                viewModel.setProgressState(QuestionnaireProgressState.ExtractionInProgress(true))
                viewModel.handleQuestionnaireSubmission(
                  questionnaire = questionnaire!!,
                  currentQuestionnaireResponse = questionnaireResponse,
                  questionnaireConfig = questionnaireConfig,
                  actionParameters = actionParameters,
                  context = this@QuestionnaireActivity,
                  draftResourceId = openedDraftLogicalId,
                  onSubmissionAbandoned = ::onQuestionnaireSubmissionAbandoned,
                  onIncompleteSubmission = ::reportIncompleteSubmission,
                ) { idTypes, qrResult ->
                  viewModel.setProgressState(QuestionnaireProgressState.ExtractionInProgress(false))
                  ScreeningTimer.markStep(viewModel.screeningId, "submission_completed")
                  ScreeningTimer.end(
                    viewModel.screeningId,
                    outcome = "submitted",
                    extraProps = screeningCompletionProps(),
                  )
                  setResult(
                    Activity.RESULT_OK,
                    Intent().apply {
                      putExtra(QUESTIONNAIRE_RESPONSE, qrResult as Serializable)
                      putExtra(QUESTIONNAIRE_SUBMISSION_EXTRACTED_RESOURCE_IDS, idTypes as Serializable)
                      putExtra(QUESTIONNAIRE_CONFIG, questionnaireConfig as Parcelable)
                    },
                  )
                  finish()
                }
              }
            }
          } catch (cancellation: CancellationException) {
            throw cancellation
          } catch (exception: Exception) {
            Timber.e(exception, "Failed to prepare questionnaire ${questionnaireConfig.id} for submission")
            viewModel.setProgressState(QuestionnaireProgressState.ExtractionInProgress(false))
            viewModel.allowSubmissionRetry()
            onQuestionnaireSubmissionAbandoned()
            showToast(getString(R.string.questionnaire_submission_failed), Toast.LENGTH_LONG)
          }
      }
    }
  }

  private fun findQuestionnaireItemByLinkId(
    questionnaire: Questionnaire,
    linkId: String
  ): Questionnaire.QuestionnaireItemComponent? {
    fun searchItems(items: List<Questionnaire.QuestionnaireItemComponent>): Questionnaire.QuestionnaireItemComponent? {
      for (item in items) {
        if (item.linkId == linkId) return item
        val found = searchItems(item.item)
        if (found != null) return found
      }
      return null
    }
    return searchItems(questionnaire.item)
  }

  private fun handleBackPress() {
    // A submission owns the screen from the moment the user taps Submit. Extraction, the
    // DocumentReference reconciliation and — when the AI flag is on — image inference all run
    // *before* the progress dialog goes up, so for several seconds there is no modal to swallow the
    // hardware back button. Saving a draft in that window is what produced the case-plus-draft pair
    // QA reported: reopening that draft and submitting it registered the case a second time, minus
    // the screening images, because the first submission had already flipped those
    // DocumentReferences to SUBMITTED and the sync worker had purged them locally.
    if (viewModel.isSubmissionInFlight()) {
      Timber.w(
        "Back pressed while questionnaire ${questionnaireConfig.id} is being submitted; ignoring",
      )
      PostHogAnalytics.capture(
        PostHogAnalytics.Events.BACK_PRESSED_DURING_SUBMISSION,
        questionnaireAnalyticsProps(),
      )
      showToast(getString(R.string.submission_in_progress))
      return
    }

    if (questionnaireConfig.isReadOnly()) {
      finish()
    } else if (questionnaireConfig.saveDraft && !questionnaireConfig.isEditable()) {
      if (!viewModel.tryStartDraftSave()) {
        Timber.d("Draft save already under way for ${questionnaireConfig.id}; ignoring back press")
        return
      }
      stopAutosaveLoop()

      val dialogue = AlertDialogue.showProgressAlert(this, R.string.extraction_in_progress)

      lifecycleScope.launch {
        try {
          val handoffsDrained = drainAttachmentHandoffs()
          if (!handoffsDrained) {
            dialogue.dismiss()
            showDraftSaveFailedOnBackDialog()
            return@launch
          }

          val questionnaireResponse = readDetachedQuestionnaireResponse(skipIfBusy = false)
          if (questionnaireResponse == null) {
            // Nothing to save — but the dialog is already up, so it has to come down explicitly or
            // the user is stranded on a spinner.
            Timber.w("No questionnaire response to save as draft for ${questionnaireConfig.id}")
            RegisterViewModel.clearOpenedDraftIfMatches(openedDraftLogicalId)
            dialogue.dismiss()
            finish()
            return@launch
          }
          if (openedDraftLogicalId != null) {
            questionnaireResponse.id = openedDraftLogicalId
          }

          val saveResult = viewModel.saveDraftOnBack(questionnaireResponse)
          when (saveResult.outcome) {
            DraftPersistOutcome.SAVED -> {
              PostHogAnalytics.capture(
                PostHogAnalytics.Events.QUESTIONNAIRE_DRAFT_SAVED,
                questionnaireAnalyticsProps(),
              )
              RegisterViewModel.clearOpenedDraftIfMatches(openedDraftLogicalId)
              ScreeningTimer.end(
                viewModel.screeningId,
                outcome = if (saveResult.draftDeletedAsEmpty) "abandoned" else "draft_saved",
                extraProps = screeningCompletionProps(),
              )
              dialogue.dismiss()
              finish()
            }
            DraftPersistOutcome.UNCHANGED -> {
              if (viewModel.hasSavedDraftInSession()) {
                PostHogAnalytics.capture(
                  PostHogAnalytics.Events.QUESTIONNAIRE_DRAFT_SAVED,
                  questionnaireAnalyticsProps(),
                )
              }
              RegisterViewModel.clearOpenedDraftIfMatches(openedDraftLogicalId)
              ScreeningTimer.end(
                viewModel.screeningId,
                outcome = if (viewModel.hasPersistedDraft()) "draft_saved" else "abandoned",
                extraProps = screeningCompletionProps(),
              )
              dialogue.dismiss()
              finish()
            }
            DraftPersistOutcome.INELIGIBLE -> {
              RegisterViewModel.clearOpenedDraftIfMatches(openedDraftLogicalId)
              ScreeningTimer.end(
                viewModel.screeningId,
                outcome = "abandoned",
                extraProps = screeningCompletionProps(),
              )
              dialogue.dismiss()
              finish()
            }
            DraftPersistOutcome.SUPERSEDED -> {
              dialogue.dismiss()
              finish()
            }
            DraftPersistOutcome.FAILED -> {
              dialogue.dismiss()
              showDraftSaveFailedOnBackDialog()
            }
          }
        } catch (cancellation: CancellationException) {
          dialogue.dismiss()
          throw cancellation
        } catch (exception: Exception) {
          Timber.e(exception, "Failed to save draft on back for ${questionnaireConfig.id}")
          dialogue.dismiss()
          showDraftSaveFailedOnBackDialog()
        }
      }
    } else {
      AlertDialogue.showConfirmAlert(
        context = this,
        message =
          org.smartregister.fhircore.engine.R.string.questionnaire_alert_back_pressed_message,
        title = org.smartregister.fhircore.engine.R.string.questionnaire_alert_back_pressed_title,
        confirmButtonListener = {
          RegisterViewModel.clearOpenedDraftIfMatches(openedDraftLogicalId)
          ScreeningTimer.end(
            viewModel.screeningId,
            outcome = "abandoned",
            extraProps = screeningCompletionProps(),
          )
          finish()
        },
        confirmButtonText =
          org.smartregister.fhircore.engine.R.string.questionnaire_alert_back_pressed_button_title,
      )
    }
  }

  private fun showDraftSaveFailedOnBackDialog() {
    if (isFinishing || isDestroyed) return
    AlertDialog.Builder(this)
      .setTitle(R.string.draft_save_failed_title)
      .setMessage(R.string.draft_save_failed_message)
      .setCancelable(false)
      .setPositiveButton(R.string.draft_save_retry) { _, _ ->
        viewModel.allowDraftSaveRetry()
        viewModel.resumeCoordinatorAfterTerminalCancel()
        startAutosaveLoopIfEligible()
        handleBackPress()
      }
      .setNegativeButton(R.string.draft_exit_without_saving) { _, _ ->
        RegisterViewModel.clearOpenedDraftIfMatches(openedDraftLogicalId)
        ScreeningTimer.end(
          viewModel.screeningId,
          outcome = "abandoned",
          extraProps = screeningCompletionProps(),
        )
        finish()
      }
      .setNeutralButton(android.R.string.cancel) { dialog, _ ->
        dialog.dismiss()
        viewModel.allowDraftSaveRetry()
        viewModel.resumeCoordinatorAfterTerminalCancel()
        startAutosaveLoopIfEligible()
      }
      .show()
  }

  override fun activeScreeningId(): String? = viewModel.screeningId

  override fun isDraftAutosaveActive(): Boolean = isDraftAutosaveEligible()

  override fun currentDraftLogicalId(): String? = openedDraftLogicalId

  override fun currentQuestionnaireId(): String =
    if (::questionnaireConfig.isInitialized) questionnaireConfig.id else ""

  override fun currentPractitionerUserId(): String = viewModel.getUserName()

  override fun currentTenantCode(): String? = sharedPreferencesHelper.getTenantCode()

  override fun currentSiteUrl(): String? = sharedPreferencesHelper.getFhirBaseUrlWithoutDefaultValue()

  override suspend fun flushDraftBeforeAttachmentAction() {
    if (!isDraftAutosaveEligible() || !isQuestionnaireFragmentReady()) return
    val snapshot = readDetachedQuestionnaireResponse(skipIfBusy = false) ?: return
    viewModel.flushAutosave(snapshot)
  }

  override suspend fun resolveAttachmentSlot(
    linkId: String,
    previousAttachmentUrl: String?,
    responseItemId: String?,
  ): AttachmentSlotTarget {
    val snapshot = readDetachedQuestionnaireResponse(skipIfBusy = false)
    return PhotoHandoffReconciler.resolveSlotTarget(
      response = snapshot,
      linkId = linkId,
      previousAttachmentUrl = previousAttachmentUrl,
      responseItemId = responseItemId,
    )
  }

  override fun onAttachmentHandoffStarted(operationId: String) {
    activeAttachmentHandoffs.value = activeAttachmentHandoffs.value + operationId
  }

  override fun onAttachmentHandoffSettled(operationId: String) {
    activeAttachmentHandoffs.value = activeAttachmentHandoffs.value - operationId
  }

  private fun hasUnresolvedAttachmentHandoff(): Boolean =
    activeAttachmentHandoffs.value.isNotEmpty()

  private suspend fun drainAttachmentHandoffs(timeoutMs: Long = 5_000L): Boolean =
    withTimeoutOrNull(timeoutMs) {
      activeAttachmentHandoffs.first { it.isEmpty() }
      true
    } ?: false

  override fun writePendingPhotoOperation(operation: PendingPhotoOperation): Boolean =
    pendingPhotoOperationStore.writeAtomic(operation)

  override suspend fun checkpointAttachmentAdded(
    slot: AttachmentSlotTarget,
    expectedDocumentId: String,
    operationId: String?,
    previousAttachmentUrl: String?,
  ): AttachmentCheckpointResult {
    var verifiedSnapshot: QuestionnaireResponse? = null
    for (attempt in 0 until ATTACHMENT_PROPAGATION_MAX_ATTEMPTS) {
      val snapshot = readDetachedQuestionnaireResponse(skipIfBusy = false)
      if (snapshot != null &&
        PhotoHandoffReconciler.verifyDocumentPresentAtSlot(snapshot, slot, expectedDocumentId)
      ) {
        verifiedSnapshot = snapshot
        break
      }
      if (attempt < ATTACHMENT_PROPAGATION_MAX_ATTEMPTS - 1) {
        delay(ATTACHMENT_PROPAGATION_RETRY_DELAY_MS)
      }
    }

    val snapshotToPersist = verifiedSnapshot ?: return AttachmentCheckpointResult(
      committed = false,
      verifiedInResponse = false,
    )

    val result =
      viewModel.flushAutosave(
        response = snapshotToPersist,
        verifier = { committed ->
          PhotoHandoffReconciler.verifyDocumentPresentAtSlot(committed, slot, expectedDocumentId)
        },
        forceCheckDisk = true,
      )

    val committed =
      result.outcome == DraftPersistOutcome.SAVED ||
        result.outcome == DraftPersistOutcome.UNCHANGED
    if (committed && !operationId.isNullOrBlank()) {
      withContext(dispatcherProvider.io()) {
        pendingPhotoOperationStore.remove(operationId)
      }
    }
    return AttachmentCheckpointResult(committed = committed, verifiedInResponse = true)
  }

  override suspend fun checkpointAttachmentDeleted(
    slot: AttachmentSlotTarget,
    deletedDocumentId: String?,
    operationId: String?,
  ): AttachmentCheckpointResult {
    var verifiedSnapshot: QuestionnaireResponse? = null
    for (attempt in 0 until ATTACHMENT_PROPAGATION_MAX_ATTEMPTS) {
      val snapshot = readDetachedQuestionnaireResponse(skipIfBusy = false)
      if (snapshot != null &&
        PhotoHandoffReconciler.verifyDocumentAbsentAtSlot(snapshot, slot, deletedDocumentId)
      ) {
        verifiedSnapshot = snapshot
        break
      }
      if (attempt < ATTACHMENT_PROPAGATION_MAX_ATTEMPTS - 1) {
        delay(ATTACHMENT_PROPAGATION_RETRY_DELAY_MS)
      }
    }

    val snapshotToPersist = verifiedSnapshot ?: return AttachmentCheckpointResult(
      committed = false,
      verifiedInResponse = false,
    )

    val result =
      viewModel.flushAutosave(
        response = snapshotToPersist,
        verifier = { committed ->
          PhotoHandoffReconciler.verifyDocumentAbsentAtSlot(committed, slot, deletedDocumentId)
        },
        forceCheckDisk = true,
      )

    val committed =
      result.outcome == DraftPersistOutcome.SAVED ||
        result.outcome == DraftPersistOutcome.UNCHANGED
    if (committed && !operationId.isNullOrBlank()) {
      withContext(dispatcherProvider.io()) {
        pendingPhotoOperationStore.remove(operationId)
      }
    }
    return AttachmentCheckpointResult(committed = committed, verifiedInResponse = true)
  }

  override suspend fun isDocumentStillReferenced(documentReferenceId: String?): Boolean {
    val docId = documentReferenceId?.takeIf { it.isNotBlank() } ?: return false
    val liveSnapshot = readDetachedQuestionnaireResponse(skipIfBusy = false)
    if (liveSnapshot != null && DraftsUtils.responseReferencesDocument(liveSnapshot, docId)) {
      return true
    }
    val liveAttachmentStillReferences =
      liveSnapshot?.let { response ->
        extractAllAttachmentIds(response).contains(docId)
      } ?: false
    if (liveAttachmentStillReferences) return true
    return viewModel.isDocumentReferencedInSavedDrafts(docId)
  }

  private fun extractAllAttachmentIds(response: QuestionnaireResponse): Set<String> {
    val ids = mutableSetOf<String>()
    fun walk(items: List<QuestionnaireResponse.QuestionnaireResponseItemComponent>) {
      items.forEach { item ->
        item.answer.forEach { ans ->
          ans.valueAttachment?.url?.let { url ->
            extractDocumentReferenceId(url)?.let { ids.add(it) }
          }
          walk(ans.item)
        }
        walk(item.item)
      }
    }
    walk(response.item)
    return ids
  }

  private fun extractResponseLogicalId(responseJson: String?): String? {
    if (responseJson.isNullOrBlank()) return null
    return runCatching {
      JSONObject(responseJson).optString("id").takeIf { it.isNotBlank() }?.extractLogicalIdUuid()
    }.getOrNull()
  }

  private fun isFreshRegistrationQuestionnaire(): Boolean =
    !questionnaireConfig.isReadOnly() &&
      !questionnaireConfig.isEditable() &&
      questionnaireKind() == "registration"

  private fun questionnaireKind(): String {
    val configText = "${questionnaireConfig.id} ${questionnaireConfig.title.orEmpty()}".lowercase()
    return when {
      configText.contains("follow") -> "followup"
      configText.contains("registration") || configText.contains("register") -> "registration"
      !questionnaireConfig.isReadOnly() &&
        !questionnaireConfig.isEditable() &&
        questionnaireConfig.resourceIdentifier.isNullOrBlank() -> "registration"
      else -> "other"
    }
  }

  private fun questionnaireAnalyticsProps(
    vararg extras: Pair<String, Any?>,
  ): Map<String, Any?> =
    mutableMapOf<String, Any?>(
        PostHogAnalytics.Props.QUESTIONNAIRE_ID to
          (if (::questionnaireConfig.isInitialized) questionnaireConfig.id else "unknown"),
        PostHogAnalytics.Props.QUESTIONNAIRE_KIND to
          (if (::questionnaireConfig.isInitialized) questionnaireKind() else "other"),
        PostHogAnalytics.Props.SCREENING_ID to viewModel.screeningId,
      )
      .apply { extras.forEach { (key, value) -> put(key, value) } }

  private fun screeningCompletionProps(
    vararg extras: Pair<String, Any?>,
  ): Map<String, Any?> =
    mutableMapOf<String, Any?>(
        PostHogAnalytics.Props.QUESTIONNAIRE_ID to
          (if (::questionnaireConfig.isInitialized) questionnaireConfig.id else "unknown"),
        PostHogAnalytics.Props.QUESTIONNAIRE_KIND to
          (if (::questionnaireConfig.isInitialized) questionnaireKind() else "other"),
      )
      .apply {
        putAll(DeviceMetrics.snapshot(this@QuestionnaireActivity))
        extras.forEach { (key, value) -> put(key, value) }
      }

  private suspend fun readDetachedQuestionnaireResponse(
    skipIfBusy: Boolean = false,
  ): QuestionnaireResponse? {
    if (skipIfBusy) {
      if (!responseReadMutex.tryLock()) return null
    } else {
      responseReadMutex.lock()
    }
    return try {
      // Immediate, so the onPause()/onStop() flush reads the form before onDestroy() cancels it. A
      // posted read never runs when the activity is recreated.
      withContext(Dispatchers.Main.immediate) {
        if (!isQuestionnaireFragmentReady()) return@withContext null
        val fragment =
          supportFragmentManager.findFragmentByTag(QUESTIONNAIRE_FRAGMENT_TAG) as? QuestionnaireFragment
            ?: return@withContext null
        val response = fragment.getQuestionnaireResponse()
        openedDraftLogicalId?.let { stableId ->
          response.id = stableId
        }
        response
      }
    } finally {
      responseReadMutex.unlock()
    }
  }

  private suspend fun retrieveQuestionnaireResponse(): QuestionnaireResponse? =
    readDetachedQuestionnaireResponse(skipIfBusy = false)

  private fun onQuestionnaireSubmissionAbandoned() {
    releaseQuestionnaireSubmissionLock()
    viewModel.resumeCoordinatorAfterTerminalCancel()
    startAutosaveLoopIfEligible()
  }

  /**
   * Names the required questions that stopped the submission, so the user can go and fill them in
   * rather than tapping a submit button that keeps refusing without saying why. Nothing has been
   * saved at this point, and [releaseQuestionnaireSubmissionLock] follows, so the form stays open
   * and submittable.
   */
  private fun reportIncompleteSubmission(unanswered: List<UnansweredRequiredQuestion>) {
    PostHogAnalytics.capture(
      PostHogAnalytics.Events.SUBMISSION_BLOCKED_INCOMPLETE,
      questionnaireAnalyticsProps(
        "missing_link_ids" to unanswered.joinToString { it.linkId },
        "missing_count" to unanswered.size,
      ),
    )
    AlertDialogue.showErrorAlert(
      context = this,
      message =
        getString(
          R.string.submission_blocked_message,
          unanswered.joinToString(separator = "\n") { "• ${it.label}" },
        ),
      title = getString(R.string.submission_blocked_title),
    )
  }

  /**
   * Lets the user submit again after a submission that saved nothing. The data capture library locks
   * its submit button when it hands over a response and holds the lock for the whole
   * extract-and-save window — that is what stops repeated taps registering the same case twice — so
   * an abandoned submission has to hand the button back explicitly.
   */
  private fun releaseQuestionnaireSubmissionLock() {
    (supportFragmentManager.findFragmentByTag(QUESTIONNAIRE_FRAGMENT_TAG) as QuestionnaireFragment?)
      ?.releaseSubmissionLock()
  }

  companion object {

    const val QUESTIONNAIRE_FRAGMENT_TAG = "questionnaireFragment"
    const val QUESTIONNAIRE_CONFIG = "questionnaireConfig"
    const val QUESTIONNAIRE_SUBMISSION_EXTRACTED_RESOURCE_IDS = "questionnaireExtractedResourceIds"
    const val QUESTIONNAIRE_RESPONSE = "questionnaireResponse"
    const val QUESTIONNAIRE_ACTION_PARAMETERS = "questionnaireActionParameters"
    const val QUESTIONNAIRE_RESPONSE_PREFILL = "questionnaireResponsePrefill"
    const val QUESTIONNAIRE_POPULATION_RESOURCES = "questionnairePopulationResources"
    const val DRAFT_RESOURCE_ID = "draftResourceId"
    private const val SAVED_DRAFT_LOGICAL_ID = "savedDraftLogicalId"
    private const val SAVED_OPENED_FROM_DRAFT = "savedOpenedFromDraft"
    private const val SAVED_SCREENING_ID = "savedScreeningId"
    private const val SAVED_SUBMISSION_IN_FLIGHT = "savedSubmissionInFlight"
    private const val DEFAULT_AUTOSAVE_INTERVAL_MS = 4_000L
    private const val ATTACHMENT_PROPAGATION_MAX_ATTEMPTS = 5
    private const val ATTACHMENT_PROPAGATION_RETRY_DELAY_MS = 100L

    fun intentBundle(
      questionnaireConfig: QuestionnaireConfig,
      actionParams: List<ActionParameter>,
    ): Bundle =
      bundleOf(
        Pair(QUESTIONNAIRE_CONFIG, questionnaireConfig),
        Pair(QUESTIONNAIRE_ACTION_PARAMETERS, actionParams),
      )
  }
}
