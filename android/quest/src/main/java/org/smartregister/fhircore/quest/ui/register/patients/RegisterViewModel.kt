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

package org.smartregister.fhircore.quest.ui.register.patients

import android.os.SystemClock
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.util.fastAny
import androidx.compose.ui.util.fastDistinctBy
import androidx.compose.ui.util.fastFilter
import androidx.compose.ui.util.fastForEach
import androidx.compose.ui.util.fastMap
import androidx.compose.ui.util.fastMapIndexedNotNull
import androidx.compose.ui.util.fastMapNotNull
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.filter
import ca.uhn.fhir.context.FhirContext
import ca.uhn.fhir.parser.IParser
import ca.uhn.fhir.rest.gclient.ReferenceClientParam
import com.google.android.fhir.get
import ca.uhn.fhir.rest.gclient.TokenClientParam
import com.google.android.fhir.FhirEngine
import com.google.android.fhir.datacapture.extensions.asStringValue
import com.google.android.fhir.db.ResourceNotFoundException
import com.google.android.fhir.LocalChange
import com.google.android.fhir.search.Operation
import com.google.android.fhir.search.search
import com.google.gson.Gson
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.hl7.fhir.r4.model.CodeableConcept
import org.hl7.fhir.r4.model.Coding
import org.hl7.fhir.r4.model.ContactPoint
import org.hl7.fhir.r4.model.DocumentReference
import org.hl7.fhir.r4.model.Encounter
import org.hl7.fhir.r4.model.Enumerations
import org.hl7.fhir.r4.model.Enumerations.DataType
import org.hl7.fhir.r4.model.Media
import org.hl7.fhir.r4.model.Meta
import org.hl7.fhir.r4.model.Patient
import org.hl7.fhir.r4.model.QuestionnaireResponse
import org.hl7.fhir.r4.model.Resource
import org.hl7.fhir.r4.model.ResourceType
import org.hl7.fhir.r4.model.Task
import org.hl7.fhir.r4.model.Task.TaskStatus
import org.json.JSONException
import org.json.JSONObject
import org.smartregister.fhircore.engine.configuration.ConfigType
import org.smartregister.fhircore.engine.configuration.ConfigurationRegistry
import org.smartregister.fhircore.engine.configuration.register.RegisterConfiguration
import org.smartregister.fhircore.engine.configuration.register.RegisterFilterField
import org.smartregister.fhircore.engine.configuration.workflow.ActionTrigger
import org.smartregister.fhircore.engine.data.local.register.RegisterRepository
import org.smartregister.fhircore.engine.domain.model.ActionParameter
import org.smartregister.fhircore.engine.domain.model.Code
import org.smartregister.fhircore.engine.domain.model.DataQuery
import org.smartregister.fhircore.engine.domain.model.FhirResourceConfig
import org.smartregister.fhircore.engine.domain.model.FilterCriterionConfig
import org.smartregister.fhircore.engine.domain.model.ResourceConfig
import org.smartregister.fhircore.engine.domain.model.ResourceData
import org.smartregister.fhircore.engine.domain.model.SnackBarMessageConfig
import org.smartregister.fhircore.engine.rulesengine.ResourceDataRulesExecutor
import org.smartregister.fhircore.engine.sync.AppSyncWorker
import org.smartregister.fhircore.engine.sync.RegisterUpdates
import org.smartregister.fhircore.engine.util.DispatcherProvider
import org.smartregister.fhircore.engine.util.SecureSharedPreference
import org.smartregister.fhircore.engine.util.SharedPreferenceKey
import org.smartregister.fhircore.engine.util.SharedPreferencesHelper
import org.smartregister.fhircore.engine.util.extension.daysPassed
import org.smartregister.fhircore.engine.util.extension.encodeJson
import org.smartregister.fhircore.engine.util.extension.extractLogicalIdUuid
import org.smartregister.fhircore.engine.util.extension.isIn
import org.smartregister.fhircore.engine.util.extension.logicalId
import org.smartregister.fhircore.engine.util.extension.monthsPassed
import org.smartregister.fhircore.engine.util.extension.valueToString
import org.smartregister.fhircore.engine.util.extension.yearsPassed
import org.smartregister.fhircore.quest.BuildConfig
import org.smartregister.fhircore.quest.camerax.PendingCaptureStore
import org.smartregister.fhircore.quest.camerax.PendingPhotoOperationStore
import org.smartregister.fhircore.quest.data.register.RegisterPagingSource
import org.smartregister.fhircore.quest.data.register.model.RegisterPagingSourceState
import org.smartregister.fhircore.quest.ui.login.UserSwitchManager
import org.smartregister.fhircore.quest.ui.main.AppMainEvent
import org.smartregister.fhircore.quest.ui.questionnaire.DraftStorageGate
import org.smartregister.fhircore.quest.ui.questionnaire.PhotoHandoffReconciler
import org.smartregister.fhircore.quest.ui.questionnaire.QuestionnaireViewModel
import org.smartregister.fhircore.quest.ui.register.tasks.TaskCodes
import org.smartregister.fhircore.quest.ui.register.tasks.loadAssignedTasks
import org.smartregister.fhircore.engine.util.FeatureFlagUtil
import org.smartregister.fhircore.quest.util.DraftBundleReadResult
import org.smartregister.fhircore.quest.util.DraftsUtils
import org.smartregister.fhircore.quest.util.OpensrpDateUtils
import org.smartregister.fhircore.quest.util.OpensrpDateUtils.convertToDateStringToDate
import org.smartregister.fhircore.quest.util.PostHogAnalytics
import org.smartregister.fhircore.quest.util.TaskProgressState
import org.smartregister.fhircore.quest.util.AiReadiness
import org.smartregister.fhircore.quest.util.AiStatus
import org.smartregister.fhircore.quest.util.aiReadiness
import org.smartregister.fhircore.quest.ml.AiModelSelection
import org.smartregister.fhircore.quest.ml.AiModelSelector
import org.smartregister.fhircore.quest.util.aiStatus
import org.smartregister.fhircore.quest.util.dailog.ForegroundSyncDialogState
import org.smartregister.fhircore.quest.util.extensions.toParamDataMap
import org.smartregister.model.practitioner.FhirPractitionerDetails
import timber.log.Timber
import java.time.LocalDate
import java.util.Calendar
import java.util.Date
import java.util.UUID
import javax.inject.Inject

/** Number of patients fetched for the register's quick first-paint preview (matches the home UI). */
private const val PATIENT_PREVIEW_COUNT = 3

/** Number of cases checked for sync status at a time - roughly what's visible on screen at once. */
private const val VISIBLE_SYNC_STATUS_CHECK_COUNT = 5

// Limit the number of full QuestionnaireResponse graphs materialized by a single badge query.
private const val SYNC_STATUS_BATCH_SIZE = 20

/** Long enough for the questionnaire to cover the screen, short enough not to feel stuck. */
private const val CASE_LAUNCH_DEBOUNCE_MS = 1_000L
private const val RETRY_DEBOUNCE_MS = 1_000L
private const val AI_CHECK_TIMEOUT_MS = 10_000L
private const val NEVER = Long.MIN_VALUE / 2

@HiltViewModel
class RegisterViewModel
@Inject
constructor(
    val registerRepository: RegisterRepository,
    val configurationRegistry: ConfigurationRegistry,
    val sharedPreferencesHelper: SharedPreferencesHelper,
    val dispatcherProvider: DispatcherProvider,
    val secureSharedPreference: SecureSharedPreference,
    val resourceDataRulesExecutor: ResourceDataRulesExecutor,
    val fhirEngine: FhirEngine,
    val featureFlagUtil: FeatureFlagUtil,
    private val userSwitchManager: UserSwitchManager,
    private val aiModelSelector: AiModelSelector? = null,
) : ViewModel() {

    private val _snackBarStateFlow = MutableSharedFlow<SnackBarMessageConfig>()
    val snackBarStateFlow = _snackBarStateFlow.asSharedFlow()
    val registerUiState = mutableStateOf(RegisterUiState())
    val currentPage: MutableState<Int> = mutableIntStateOf(0)
    val searchText = mutableStateOf("")
    val paginatedRegisterData: MutableStateFlow<Flow<PagingData<ResourceData>>> =
        MutableStateFlow(emptyFlow())
    val pagesDataCache = mutableMapOf<Int, Flow<PagingData<ResourceData>>>()
    val registerFilterState = mutableStateOf(RegisterFilterState())

    private lateinit var registerConfiguration: RegisterConfiguration
    private var allPatientRegisterData: Flow<PagingData<ResourceData>>? = null
    private val _percentageProgress: MutableSharedFlow<Int> = MutableSharedFlow(0)
    private val _isUploadSync: MutableSharedFlow<Boolean> = MutableSharedFlow(0)

    private val _dashboardDataStateFlow =
        MutableStateFlow<DashboardData>(DashboardData("", "", "", ""))
    val dashboardDataStateFlow: StateFlow<DashboardData> = _dashboardDataStateFlow

    private val _allLatestTasksStateFlow = MutableStateFlow<List<TaskItem>>(emptyList())
    val allLatestTasksStateFlow: StateFlow<List<TaskItem>> = _allLatestTasksStateFlow

    private val _filteredTasksStateFlow = MutableStateFlow<List<TaskItem>>(emptyList())
    val filteredTasksStateFlow: StateFlow<List<TaskItem>> = _filteredTasksStateFlow

    private val _searchedTasksStateFlow = MutableStateFlow<List<TaskItem>>(emptyList())
    val searchedTasksStateFlow: StateFlow<List<TaskItem>> = _searchedTasksStateFlow


    private val _newTasksStateFlow = MutableStateFlow<List<TaskItem>>(emptyList())
    val newTasksStateFlow: StateFlow<List<TaskItem>> = _newTasksStateFlow

    private val _pendingTasksStateFlow = MutableStateFlow<List<TaskItem>>(emptyList())
    val pendingTasksStateFlow: StateFlow<List<TaskItem>> = _pendingTasksStateFlow

    private val _completedTasksStateFlow = MutableStateFlow<List<TaskItem>>(emptyList())
    val completedTasksStateFlow: StateFlow<List<TaskItem>> = _completedTasksStateFlow

    private val _allPatientsStateFlow = MutableStateFlow<List<AllPatientsResourceData>>(emptyList())
    val allPatientsStateFlow: StateFlow<List<AllPatientsResourceData>> = _allPatientsStateFlow

    private val _homePatientsStateFlow = MutableStateFlow<List<PatientSummary>>(emptyList())
    val homePatientsStateFlow: StateFlow<List<PatientSummary>> = _homePatientsStateFlow

    private val _totalPatientsCountStateFlow = MutableStateFlow(0)
    val totalPatientsCountStateFlow: StateFlow<Int> = _totalPatientsCountStateFlow

    private val _allPatientSummariesStateFlow = MutableStateFlow<List<PatientSummary>>(emptyList())
    val allPatientSummariesStateFlow: StateFlow<List<PatientSummary>> = _allPatientSummariesStateFlow

    private val _homeScreenPatientsStateFlow = MutableStateFlow<List<AllPatientsResourceData>>(emptyList())
    val homeScreenPatientsStateFlow: StateFlow<List<AllPatientsResourceData>> = _homeScreenPatientsStateFlow

    // Per-case sync status (Patient metadata + its screening images), keyed by Patient logical id.
    // Absent from the map == not yet checked, which the card renders as "pending" until proven
    // synced. Only computed for a handful of visible cards at a time (see [refreshCaseSyncStatus]).
    private val _caseSyncStatusStateFlow = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val caseSyncStatusStateFlow: StateFlow<Map<String, Boolean>> = _caseSyncStatusStateFlow

    private val _allTaskCodeWithValues = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val allTaskCodeWithValues: StateFlow<List<Pair<String, String>>> = _allTaskCodeWithValues

    private val _isFetching = MutableStateFlow<Boolean>(false)
    val isFetching: StateFlow<Boolean> = _isFetching

    // Loading flag scoped to the register/home patients list only. Unlike [isFetching] (which is
    // shared by several concurrent loaders), this reflects exactly the data the home screen shows,
    // so its spinner clears as soon as the cases are ready instead of waiting on unrelated loads.
    private val _isFetchingPatients = MutableStateFlow<Boolean>(false)
    val isFetchingPatients: StateFlow<Boolean> = _isFetchingPatients


    private val _isFetchingTasks = MutableStateFlow<Boolean>(false)
    val isFetchingTasks: StateFlow<Boolean> = _isFetchingTasks

    private val _isShowPendingSyncBanner = MutableStateFlow<Boolean>(false)
    val isShowPendingSyncBanner: StateFlow<Boolean> = _isShowPendingSyncBanner


    private val _isLogout = MutableStateFlow<Boolean>(false)
    val isLogout: StateFlow<Boolean> = _isLogout

    /**
     * Cases still to sync, for the "pending to sync" logout dialog; null while it is hidden. 0 means
     * something other than a case (e.g. only photos) is pending.
     */
    private val _logoutPendingSyncCaseCount = MutableStateFlow<Int?>(null)
    val logoutPendingSyncCaseCount: StateFlow<Int?> = _logoutPendingSyncCaseCount
    private var logoutCheckJob: Job? = null

    private val _allSyncedPatientsStateFlow =
        MutableStateFlow<List<AllPatientsResourceData>>(emptyList())
    val allSyncedPatientsStateFlow: StateFlow<List<AllPatientsResourceData>> =
        _allSyncedPatientsStateFlow

    private val _allSavedDraftResponseStateFlow =
        MutableStateFlow<List<QuestionnaireResponse>>(emptyList())
    val allSavedDraftResponse: StateFlow<List<QuestionnaireResponse>> =
        _allSavedDraftResponseStateFlow

    // Scoped to the drafts list only, like [isFetchingPatients]. An empty list means "no drafts" only
    // once this is LOADED.
    private val _draftsLoadState = MutableStateFlow(DraftsLoadState.LOADING)
    val draftsLoadState: StateFlow<DraftsLoadState> = _draftsLoadState
    @Volatile private var listedDraftsJson: String? = null

    /** The drafts found in the engine, kept on the list while a refresh searches again. */
    @Volatile private var listedEngineDrafts: List<QuestionnaireResponse> = emptyList()

    private val _allUnSyncedStateFlow = MutableStateFlow<List<Patient2>>(emptyList())
    val allUnSyncedStateFlow: StateFlow<List<Patient2>> = _allUnSyncedStateFlow

    private var _allUnSyncedImages = MutableStateFlow<Int>(0)
    val allUnSyncedImages: StateFlow<Int> = _allUnSyncedImages

    private val _foregroundSyncDialogState =
        MutableStateFlow<ForegroundSyncDialogState>(ForegroundSyncDialogState.Loading)
    val foregroundSyncDialogState: StateFlow<ForegroundSyncDialogState> =
        _foregroundSyncDialogState
    private var foregroundSyncStatusRefreshJob: Job? = null
    private var loadHomePatientsJob: Job? = null
    private var getAllPatientsJob: Job? = null
    private var refreshCaseSyncStatusJob: Job? = null
    private var getAllDraftResponsesJob: Job? = null
    private var getAllUnSyncedPatientsJob: Job? = null
    private var getAllUnSyncedImagesJob: Job? = null
    private var getAllSyncedPatientsJob: Job? = null
    private val sharedGson by lazy { Gson() }

    /** Whether a sync worker is running right now, for the toolbar's active-sync indicator. */
    val isSyncRunning: StateFlow<Boolean> = AppSyncWorker.isSyncRunning

    private var _showDialog = mutableStateOf(false)
    val showDialog: State<Boolean> = _showDialog
    private var syncStateWatchJob: Job? = null

    private var _permissionGranted = mutableStateOf(false)
    val permissionGranted: State<Boolean> = _permissionGranted

    var appMainEvent: AppMainEvent? = null

    // Gate for adding cases. Only one situation blocks: the site has AI on (feature flag) but this
    // device's registration StructureMap cannot extract the AI result, so the case would silently lose
    // it. Sites that run with AI off add cases as usual. See AiReadiness; users only ever see "AI".

    private var _showAiEnableFailedDialog = mutableStateOf(false)
    val showAiEnableFailedDialog: State<Boolean> = _showAiEnableFailedDialog

    /** Clock for the tap debounces; replaced in tests. */
    internal var elapsedRealtime: () -> Long = SystemClock::elapsedRealtime
    private var aiCheckInFlight = false
    private var lastCaseLaunchAt = NEVER
    private var lastAiRetryAt = NEVER

    /** AI was last seen needing an update, so the sync that completes it gets announced. */
    private var aiEnablePending = false

    /** The user tapped Retry; if the sync that follows still leaves AI needing an update, the dialog comes back. */
    private var aiRetryAwaitingSync = false

    /** The last [AiReadiness] actually worked out per questionnaire; the fallback when a check can't finish. */
    private val lastKnownAiReadiness = mutableMapOf<String, AiReadiness>()

    /**
     * [AiReadiness] for cases registered with [questionnaireId], read from the device only (stored
     * flag + local StructureMap), so the server being down or slow does not change the answer.
     *
     * If the check itself errors or hangs, the last answer worked out on this device is used. Only
     * when there has never been one does it count as [AiReadiness.UPDATE_NEEDED]: registering a case
     * without its AI result is what this gate prevents.
     */
    suspend fun aiReadiness(questionnaireId: String): AiReadiness {
        val readiness =
            try {
                withTimeoutOrNull(AI_CHECK_TIMEOUT_MS) {
                    withContext(dispatcherProvider.io()) {
                        fhirEngine.aiReadiness(featureFlagUtil, questionnaireId) {
                            aiModelSelector?.currentLocally() !is AiModelSelection.Unavailable
                        }
                    }
                } ?: null.also { Timber.w("AI readiness check timed out for $questionnaireId") }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Timber.e(exception, "AI readiness check failed for $questionnaireId")
                null
            }
        if (readiness != null) {
            lastKnownAiReadiness[questionnaireId] = readiness
            return readiness
        }
        return lastKnownAiReadiness[questionnaireId]
            ?.also { Timber.w("Using last known AI readiness $it for $questionnaireId") }
            ?: AiReadiness.UPDATE_NEEDED
    }

    /**
     * Why AI can't run on this APK (e.g. `unknown_model`), or null when the model is fine and the
     * block is the StructureMap. For the add-case-blocked analytics only.
     */
    private suspend fun aiUnavailableReason(): String? =
        try {
            (aiModelSelector?.currentLocally() as? AiModelSelection.Unavailable)?.reason?.telemetryName
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            null
        }

    /**
     * True when the sync that just finished could not fetch the feature flags from the server
     * (timeout, server error). The flags stored on the device stay in use; the screen reports
     * "Sync completed with errors" instead of a clean completion.
     */
    fun featureFlagRefreshFailed(): Boolean = featureFlagUtil.lastServerRefreshFailed

    /** The questionnaire behind the register's "Add new case" action, or null if it can't be read. */
    fun registrationQuestionnaireId(registerId: String): String? =
        try {
            registrationQuestionnaireId(retrieveRegisterConfiguration(registerId))
        } catch (exception: Exception) {
            Timber.w(exception, "Could not resolve the registration questionnaire for $registerId")
            null
        }

    fun registrationQuestionnaireId(registerConfiguration: RegisterConfiguration?): String? =
        try {
            registerConfiguration
                ?.noResults
                ?.actionButton
                ?.actions
                ?.find { it.trigger.isIn(ActionTrigger.ON_CLICK, ActionTrigger.ON_QUESTIONNAIRE_SUBMISSION) }
                ?.interpolate(emptyMap())
                ?.questionnaire
                ?.interpolate(emptyMap())
                ?.id
                ?.takeIf { it.isNotBlank() }
        } catch (exception: Exception) {
            Timber.w(exception, "Could not resolve the registration questionnaire")
            null
        }

    /**
     * The model and combine rule a new screening would run, from the settings stored on the device,
     * for the profile screen's developer dialog. Null when it cannot be read.
     */
    suspend fun aiModelSelection(): AiModelSelection? =
        try {
            withTimeoutOrNull(AI_CHECK_TIMEOUT_MS) {
                withContext(dispatcherProvider.io()) { aiModelSelector?.currentLocally() }
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            Timber.e(exception, "AI model selection could not be read")
            null
        }

    /**
     * The "AI Enabled / Extraction Enabled" lines of the profile screen's developer dialog for the
     * register's registration form, or null when they cannot be worked out (registration form not
     * configured, or the check failed or hung), in which case they are left out rather than guessed.
     */
    suspend fun aiStatusForRegister(registerId: String): AiStatus? {
        val questionnaireId = registrationQuestionnaireId(registerId) ?: return null
        return try {
            withTimeoutOrNull(AI_CHECK_TIMEOUT_MS) {
                withContext(dispatcherProvider.io()) { fhirEngine.aiStatus(featureFlagUtil, questionnaireId) }
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            Timber.e(exception, "AI status check failed for $questionnaireId")
            null
        }
    }

    /**
     * Gate for every "add a new case" entry point: runs [onAllowed] unless AI is on for the site but
     * the device cannot extract the AI result ([AiReadiness.UPDATE_NEEDED]), in which case it opens the
     * "Failed to enable AI" dialog instead. Sites with AI off are never blocked. Taps are ignored
     * while a check is running and for [CASE_LAUNCH_DEBOUNCE_MS] after a launch, so neither a double
     * tap nor a tap that lands before the form covers the screen opens it twice.
     *
     * Suspends in the caller's scope (the fragment's view lifecycle) so [onAllowed] never runs
     * against a destroyed screen.
     */
    suspend fun launchIfAiUpToDate(questionnaireId: String, onAllowed: () -> Unit) {
        if (aiCheckInFlight || elapsedRealtime() - lastCaseLaunchAt < CASE_LAUNCH_DEBOUNCE_MS) return
        aiCheckInFlight = true
        try {
            if (aiReadiness(questionnaireId) == AiReadiness.UPDATE_NEEDED) {
                Timber.w("AI is on but $questionnaireId cannot extract the AI result; add case blocked")
                PostHogAnalytics.capture(
                    PostHogAnalytics.Events.ADD_CASE_BLOCKED_AI_EXTRACTION_MISSING,
                    mapOf(
                        "questionnaire_id" to questionnaireId,
                        PostHogAnalytics.Props.AI_UNAVAILABLE_REASON to aiUnavailableReason(),
                    ),
                )
                aiEnablePending = true
                _showAiEnableFailedDialog.value = true
            } else {
                aiEnablePending = false
                lastCaseLaunchAt = elapsedRealtime()
                onAllowed()
            }
        } finally {
            aiCheckInFlight = false
        }
    }

    /**
     * Retry on the "Failed to enable AI" dialog. Returns true when the caller should start a sync.
     * A repeated tap returns false, and so does a tap while offline — the dialog stays open and
     * already says that enabling AI needs the internet.
     */
    fun onAiEnableRetry(isOnline: Boolean): Boolean {
        val now = elapsedRealtime()
        if (now - lastAiRetryAt < RETRY_DEBOUNCE_MS) return false
        lastAiRetryAt = now
        if (!isOnline) return false
        _showAiEnableFailedDialog.value = false
        aiEnablePending = true
        aiRetryAwaitingSync = true
        return true
    }

    fun dismissAiEnableFailedDialog() {
        _showAiEnableFailedDialog.value = false
    }

    /**
     * Records whether AI needs an update before any sync runs, so the sync that completes it can be
     * announced even when the user has not tried to add a case yet.
     */
    suspend fun refreshAiEnabledState(questionnaireId: String) {
        if (aiCheckInFlight) return
        aiEnablePending = aiReadiness(questionnaireId) == AiReadiness.UPDATE_NEEDED
    }

    /**
     * Call when a sync finishes. Returns true when AI needed an update before and this sync enabled
     * it, so the screen can tell the user. A sync that switched the site's AI off settles it too, with
     * nothing to announce. If the user had tapped Retry and AI still needs an update, the dialog comes
     * back.
     */
    suspend fun reconcileAiAfterSync(questionnaireId: String?): Boolean {
        val retried = aiRetryAwaitingSync
        aiRetryAwaitingSync = false
        if (!aiEnablePending || questionnaireId == null) return false
        return when (aiReadiness(questionnaireId)) {
            AiReadiness.READY -> {
                aiEnablePending = false
                PostHogAnalytics.capture(
                    PostHogAnalytics.Events.AI_ENABLED_AFTER_SYNC,
                    mapOf("questionnaire_id" to questionnaireId, "after_retry" to retried),
                )
                true
            }
            AiReadiness.DISABLED -> {
                aiEnablePending = false
                false
            }
            AiReadiness.UPDATE_NEEDED -> {
                if (retried) _showAiEnableFailedDialog.value = true
                false
            }
        }
    }

    //var imageCount = 0
    //var unsyncedPatientsCount = 0

    /**
     * This function paginates the register data. An optional [clearCache] resets the data in the
     * cache (this is necessary after a questionnaire has been submitted to refresh the register with
     * new/updated data).
     */
    fun paginateRegisterData(
        registerId: String,
        loadAll: Boolean = false,
        clearCache: Boolean = false,
    ) {
        if (clearCache) {
            pagesDataCache.clear()
            allPatientRegisterData = null
        }
        paginatedRegisterData.value =
            pagesDataCache.getOrPut(currentPage.value) {
                getPager(registerId, loadAll).flow.cachedIn(viewModelScope)
            }
    }

    //48h
    fun isShowPendingSyncBanner(){
        _isShowPendingSyncBanner.value = secureSharedPreference.getLastSyncDataTime() > 0 &&
                (System.currentTimeMillis() - secureSharedPreference.getLastSyncDataTime() > 1000 * 60 * 60 * 48)
    }

    fun setPostHogUserProperties() {
        try {
            val flwId = secureSharedPreference.getPractitionerUserId()
            val pendingImages = _allUnSyncedImages.value
            val pendingCases = _allUnSyncedStateFlow.value.size
            PostHogAnalytics.identifyUser(
                flwId = flwId,
                pendingSyncImages = pendingImages,
                pendingSyncCases = pendingCases,
            )
        } catch (e: Exception) {
            Timber.e(e, "PostHog setUserProperties failed")
        }
    }

    suspend fun updatePractitionerIdInLocalChanges() {
        if(secureSharedPreference.getPractitionerIdIssueMigrated()){
            return
        }
        // Initialize FHIR context and JSON parser
        val fhirContext = FhirContext.forR4Cached()
        val jsonParser: IParser = fhirContext.newJsonParser()

        // Get the correct practitioner ID
        val correctPractitionerId = secureSharedPreference.getPractitionerUserId()
            ?: throw IllegalStateException("Practitioner ID not found in secureSharedPreference")

        // Validate practitioner ID (ensure it's not empty and is lowercase)
        if (correctPractitionerId.isEmpty()) {
            throw IllegalStateException("Practitioner ID is empty")
        }
        val normalizedPractitionerId = correctPractitionerId.lowercase()

        // Retrieve unsynced local changes
        val localChanges = fhirEngine.getUnsyncedLocalChanges()

        withContext(Dispatchers.IO) {
            localChanges.forEach { localChange ->
                try {
                    // Parse the payload into a Resource
                    val resource = jsonParser.parseResource(localChange.payload)

                    // Flag to track if resource was updated
                    var updated = false

                    when (resource) {
                        is Patient -> {
                            // Update generalPractitioner references
                            resource.generalPractitioner?.forEach { reference ->
                                if (shouldUpdateReference(reference.reference)) {
                                    reference.reference = "Practitioner/$normalizedPractitionerId"
                                    updated = true
                                }
                            }
                        }
                        is Encounter -> {
                            // Update participant references
                            resource.participant?.forEach { participant ->
                                if (shouldUpdateReference(participant.individual?.reference)) {
                                    participant.individual = org.hl7.fhir.r4.model.Reference("Practitioner/$normalizedPractitionerId")
                                    updated = true
                                }
                            }
                        }
                        is Media -> {
                            // Update operator reference
                            if (shouldUpdateReference(resource.operator?.reference)) {
                                resource.operator = org.hl7.fhir.r4.model.Reference("Practitioner/$normalizedPractitionerId")
                                updated = true
                            }
                        }
                        is QuestionnaireResponse -> {
                            // Update author reference
                            if (shouldUpdateReference(resource.author?.reference)) {
                                resource.author = org.hl7.fhir.r4.model.Reference("Practitioner/$normalizedPractitionerId")
                                updated = true
                            }
                        }
                    }

                    // If resource was updated, save it back to the FHIR Engine
                    if (updated) {
                        fhirEngine.update(resource as Resource)
                    }
                } catch (e: Exception) {
                    // Log error for debugging
                    e.printStackTrace()
                }
            }
        }
        secureSharedPreference.practitionerIdIssueMigrated(true)
    }

    // Helper function to determine if a reference needs updating
    private fun shouldUpdateReference(reference: String?): Boolean {
        if (reference.isNullOrEmpty()) return true
        val practitionerId = reference.substringAfter("Practitioner/", "")
        return practitionerId.isEmpty() || practitionerId != practitionerId.lowercase()
    }

    /**
     * Logout from the profile. With everything synced the user is logged out straight away and a
     * different user may log in next; otherwise the pending-sync dialog asks them to sync first.
     */
    fun onLogoutClicked() {
        if (logoutCheckJob?.isActive == true) return
        logoutCheckJob =
            viewModelScope.launch {
                val pending =
                    try {
                        userSwitchManager.pendingSyncSummary()
                    } catch (exception: CancellationException) {
                        throw exception
                    } catch (exception: Exception) {
                        // Cannot tell what is unsynced, so treat it as pending rather than risk it.
                        Timber.e(exception, "Could not check pending sync before logout")
                        null
                    }
                if (pending != null && !pending.hasPendingData) {
                    logout(fullySynced = true)
                } else {
                    _logoutPendingSyncCaseCount.value = pending?.caseCount ?: 0
                }
            }
    }

    fun dismissLogoutPendingSync() {
        _logoutPendingSyncCaseCount.value = null
    }

    /**
     * Ends the session. Only a [fullySynced] logout lets a different user log in next; any other
     * logout keeps the device to the same user so their unsynced data is not lost.
     */
    fun logout(fullySynced: Boolean = false) {
        _logoutPendingSyncCaseCount.value = null
        userSwitchManager.onLogout(fullySynced)
        _isLogout.value = true
    }

    private fun getPager(registerId: String, loadAll: Boolean = false): Pager<Int, ResourceData> {
        val currentRegisterConfigs = retrieveRegisterConfiguration(registerId)
        val ruleConfigs = currentRegisterConfigs.registerCard.rules
        val pageSize = currentRegisterConfigs.pageSize // Default 10

        return Pager(
            config = PagingConfig(pageSize = pageSize, enablePlaceholders = false),
            pagingSourceFactory = {
                RegisterPagingSource(
                    registerRepository = registerRepository,
                    resourceDataRulesExecutor = resourceDataRulesExecutor,
                    ruleConfigs = ruleConfigs,
                    fhirResourceConfig = registerFilterState.value.fhirResourceConfig,
                    actionParameters = registerUiState.value.params,
                )
                    .apply {
                        setPatientPagingSourceState(
                            RegisterPagingSourceState(
                                registerId = registerId,
                                loadAll = loadAll,
                                currentPage = if (loadAll) 0 else currentPage.value,
                            ),
                        )
                    }
            },
        )
    }

    fun retrieveRegisterConfiguration(
        registerId: String,
        paramMap: Map<String, String>? = emptyMap(),
    ): RegisterConfiguration {
        // Ensures register configuration is initialized once
        if (!::registerConfiguration.isInitialized) {
            registerConfiguration =
                configurationRegistry.retrieveConfiguration(
                    ConfigType.Register,
                    registerId,
                    paramMap
                )
        }
        return registerConfiguration
    }

    private fun retrieveAllPatientRegisterData(registerId: String): Flow<PagingData<ResourceData>> {
        // Ensure that we only initialize this flow once
        if (allPatientRegisterData == null) {
            allPatientRegisterData = getPager(registerId, true).flow.cachedIn(viewModelScope)
        }
        return allPatientRegisterData!!
    }

    fun onEvent(event: RegisterEvent) =
        when (event) {
            // Search using name or patient logicalId or identifier. Modify to add more search params
            is RegisterEvent.SearchRegister -> {
                searchText.value = event.searchText
                if (event.searchText.isEmpty()) {
                    paginateRegisterData(registerUiState.value.registerId)
                } else {
                    filterRegisterData(event)
                }
            }

            is RegisterEvent.MoveToNextPage -> {
                currentPage.value = currentPage.value.plus(1)
                paginateRegisterData(registerUiState.value.registerId)
            }

            is RegisterEvent.MoveToPreviousPage -> {
                currentPage.value.let { if (it > 0) currentPage.value = it.minus(1) }
                paginateRegisterData(registerUiState.value.registerId)
            }

            else -> {

            }
        }

    fun filterRegisterData(event: RegisterEvent.SearchRegister) {
        val searchBar = registerUiState.value.registerConfiguration?.searchBar
        // computedRules (names of pre-computed rules) must be provided for search to work.
        if (searchBar?.computedRules != null) {
            paginatedRegisterData.value =
                retrieveAllPatientRegisterData(registerUiState.value.registerId).map { pagingData: PagingData<ResourceData> ->
                    pagingData.filter { resourceData: ResourceData ->
                        searchBar.computedRules!!.any { ruleName ->
                            // if ruleName not found in map return {-1}; check always return false hence no data
                            val value =
                                resourceData.computedValuesMap[ruleName]?.toString() ?: "{-1}"
                            value.contains(other = event.searchText, ignoreCase = true)
                        }
                    }
                }
        }
    }

    fun updateTask(task: Task, status: TaskStatus, taskOutput: TaskProgressState) {
        viewModelScope.launch(Dispatchers.IO) {

            val value = CodeableConcept()
            value.text = taskOutput.text

            task.status = status
            task.output = listOf(
                Task.TaskOutputComponent(
                    CodeableConcept(),
                    value,
                ),
            )
            fhirEngine.update(task)
            RegisterUpdates.current.changed(patientsChanged = false, tasksChanged = true)
        }
    }

    private fun getPractitionerDetails(): FhirPractitionerDetails? {
        return sharedPreferencesHelper.read<FhirPractitionerDetails>(
            key = SharedPreferenceKey.PRACTITIONER_DETAILS.name,
            decodeWithGson = true,
        )
    }


    private var taskLoad: Job? = null
    @Volatile private var loadedTasks = false
    private var requestedTaskRevision = -1L

    fun prepareRecommendations() {
        if (taskLoad == null) getAllTasks(showLoader = false)
    }

    fun getAllTasks(showLoader: Boolean = true) {
        viewModelScope.launch {
            if (showLoader && !loadedTasks) _isFetchingTasks.value = true
            val revision = RegisterUpdates.current.recommendations.value
            if (taskLoad?.isActive == true && requestedTaskRevision == revision) return@launch
            requestedTaskRevision = revision
            taskLoad?.cancel()
            taskLoad = viewModelScope.launch(dispatcherProvider.io()) {
                try {
                    loadRecommendations()
                    ensureActive()
                    loadedTasks = true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.e(error, "Unable to refresh recommendations")
                } finally {
                    if (isActive) _isFetchingTasks.value = false
                }
            }
        }
    }

    private suspend fun loadRecommendations() {
        val practitionerDetails = getPractitionerDetails()
        val practitionerId = practitionerDetails?.id.toString().substringAfterLast("/")

        val tasksWithPatient =
            fhirEngine.loadAssignedTasks(practitionerId, getUserName(), ::TaskItem)

        currentCoroutineContext().ensureActive()
        _newTasksStateFlow.value =
            tasksWithPatient.fastFilter { it.task.status == TaskStatus.REQUESTED }
                .sortedByDescending { it.task.meta.lastUpdated }

        _pendingTasksStateFlow.value =
            tasksWithPatient.fastFilter { it.task.status == TaskStatus.INPROGRESS }
                .sortedByDescending { it.task.meta.lastUpdated }

        _completedTasksStateFlow.value =
            tasksWithPatient.fastFilter { it.task.status == TaskStatus.COMPLETED }
                .sortedByDescending { it.task.meta.lastUpdated }

        val allCodeAndDisplay = tasksWithPatient.fastMapNotNull { taskWithPatient ->
            getTaskCodeWithValue(taskWithPatient)
        }.flatten().distinct()

        _allTaskCodeWithValues.value = allCodeAndDisplay
    }

    internal fun getTaskCodeWithValue(taskWithPatient: TaskItem): List<Pair<String, String>>? {
        var previousCode = ""
        return taskWithPatient.task.input?.fastMapIndexedNotNull { index, input ->
            var codes = input.value?.getNamedProperty("code")?.values?.fastMapNotNull { code ->
                code.valueToString()
            }

            var displays = input.value?.getNamedProperty("display")?.values?.fastMapNotNull { display ->
                display.valueToString()
            }

            if (codes == null && displays == null) {
                val data = input.value.valueToString()
                if (previousCode.isEmpty()) {
                    val taskCode = TaskCodes.fromCode(data)
                    val code = taskCode?.codes?.firstOrNull()
                    previousCode = code?.lowercase()?:""
                }
                if (!data.contains("_") && previousCode.isNotEmpty()) {
                    codes = listOf(previousCode)
                    displays = listOf(data)
                }
            }

            // Combine codes and displays into pairs
            if (codes != null && displays != null && codes.size == displays.size) {
                previousCode=""
              codes.zip(displays)  // This will create a list of (code, display) pairs
            } else {
                null  // Handle any mismatch or null values
            }
        }?.flatten()?.fastDistinctBy { it.first }
    }

    private var searchLoad: Job? = null
    private var searchFilter: Job? = null
    private var currentTaskQuery = ""

    fun getAllLatestTasks() {
        searchLoad?.cancel()
        searchLoad = viewModelScope.launch {
            val tasks = withContext(dispatcherProvider.io()) {
                val owner = getPractitionerDetails()?.id.toString().substringAfterLast("/")
                fhirEngine.loadAssignedTasks(owner, getUserName(), ::TaskItem)
            }
            _allLatestTasksStateFlow.value = tasks
            if (currentTaskQuery.isNotEmpty()) searchTasks(currentTaskQuery)
        }
    }

    fun searchTasks(searchText: String) {
        currentTaskQuery = searchText
        searchFilter?.cancel()
        val tasks = _allLatestTasksStateFlow.value
        val phone = searchText.toLongOrNull() != null
        searchFilter = viewModelScope.launch {
            _searchedTasksStateFlow.value = withContext(dispatcherProvider.io()) {
                tasks.filter { item ->
                    val patient = item.patient ?: return@filter false
                    val field = if (phone) patient.telecom.firstOrNull()?.value
                        else patient.name.firstOrNull()?.given?.firstOrNull()?.value
                    item.task.status != TaskStatus.REJECTED && field.orEmpty().contains(searchText, true)
                }.distinctBy { it.task.logicalId }
            }
        }
    }

    fun clearSearch() {
        currentTaskQuery = ""
        searchFilter?.cancel()
        _searchedTasksStateFlow.value = emptyList()
    }

    fun getNotContactedNewTasks(tasks: List<TaskItem>, status: TaskStatus): List<TaskItem> {

        return tasks.fastFilter {
            (it.task.status == status && it.task.output.takeIf { it.isNotEmpty() }
                ?.get(0)?.value.valueToString() != TaskProgressState.NOT_RESPONDED.text)

            //(it.task.priority != TaskPriority.ASAP && it.task.status == status)
        }.sortedByDescending { it.task.meta.lastUpdated }.fastDistinctBy { it.task.logicalId }
    }

    fun getNotRespondedNewTasks(tasks: List<TaskItem>, status: TaskStatus): List<TaskItem> {
        return tasks.fastFilter { it ->
            (it.task.status == status && it.task.output.takeIf { it.isNotEmpty() }
                ?.get(0)?.value.valueToString() == TaskProgressState.NOT_RESPONDED.text)
        }.sortedByDescending { it.task.meta.lastUpdated }.fastDistinctBy { it.task.logicalId }
    }

    fun getPendingAgreedButNotDoneTasks(
        newTasks: List<TaskItem>,
        status: TaskStatus
    ): List<TaskItem> {
        return newTasks.fastFilter {
            (it.task.status == status && it.task.output.takeIf { it.isNotEmpty() }
                ?.get(0)?.value.valueToString() == TaskProgressState.AGREED_FOLLOWUP_NOT_DONE.text)


            //(it.task.priority == TaskPriority.STAT && it.task.status == status)
        }.sortedByDescending { it.task.meta.lastUpdated }.fastDistinctBy { it.task.logicalId }
    }

    fun getPendingNotAgreedTasks(newTasks: List<TaskItem>, status: TaskStatus): List<TaskItem> {
        return newTasks.fastFilter {
            (it.task.status == status && it.task.output.takeIf { it.isNotEmpty() }
                ?.get(0)?.value.valueToString() == TaskProgressState.NOT_AGREED_FOR_FOLLOWUP.text)


            //(it.task.priority == TaskPriority.URGENT && it.task.status == status)
        }.sortedByDescending { it.task.meta.lastUpdated }.fastDistinctBy { it.task.logicalId }
    }


    fun updateRegisterFilterState(
        registerId: String,
        questionnaireResponse: QuestionnaireResponse
    ) {
        // Reset filter state if no answer is provided for all the fields
        if (questionnaireResponse.item.all { !it.hasAnswer() }) {
            registerFilterState.value =
                RegisterFilterState(
                    questionnaireResponse = null,
                    fhirResourceConfig = null,
                )
            return
        }

        val registerConfiguration = retrieveRegisterConfiguration(registerId)
        val resourceConfig = registerConfiguration.fhirResource
        val baseResource = resourceConfig.baseResource
        val qrItemMap =
            questionnaireResponse.item.groupBy { it.linkId }.mapValues { it.value.first() }

        val registerDataFilterFieldsMap =
            registerConfiguration.registerFilter
                ?.dataFilterFields
                ?.groupBy { it.filterId }
                ?.mapValues { it.value.first() }

        // Get filter queries from the map. NOTE: filterId MUST be unique for all resources
        val newBaseResourceDataQueries =
            createQueriesForRegisterFilter(
                registerDataFilterFieldsMap?.get(baseResource.filterId)?.dataQueries,
                qrItemMap,
            )

        Timber.i(
            "New data queries for filtering Base Resources: ${newBaseResourceDataQueries.encodeJson()}",
        )

        val newRelatedResources =
            createFilterRelatedResources(
                registerDataFilterFieldsMap = registerDataFilterFieldsMap,
                relatedResources = resourceConfig.relatedResources,
                qrItemMap = qrItemMap,
            )

        Timber.i(
            "New configurations for filtering related resource data: ${newRelatedResources.encodeJson()}",
        )

        registerFilterState.value =
            RegisterFilterState(
                questionnaireResponse = questionnaireResponse,
                fhirResourceConfig =
                FhirResourceConfig(
                    baseResource = baseResource.copy(dataQueries = newBaseResourceDataQueries),
                    relatedResources = newRelatedResources,
                ),
            )
    }

    private fun createFilterRelatedResources(
        registerDataFilterFieldsMap: Map<String, RegisterFilterField>?,
        relatedResources: List<ResourceConfig>,
        qrItemMap: Map<String, QuestionnaireResponse.QuestionnaireResponseItemComponent>,
    ): List<ResourceConfig> {
        val newRelatedResources =
            relatedResources.fastMap {
                val newDataQueries =
                    createQueriesForRegisterFilter(
                        registerDataFilterFieldsMap?.get(it.filterId)?.dataQueries,
                        qrItemMap,
                    )
                it.copy(
                    dataQueries = newDataQueries,
                    relatedResources =
                    createFilterRelatedResources(
                        registerDataFilterFieldsMap = registerDataFilterFieldsMap,
                        relatedResources = it.relatedResources,
                        qrItemMap = qrItemMap,
                    ),
                )
            }
        return newRelatedResources
    }

    private fun createQueriesForRegisterFilter(
        dataQueries: List<DataQuery>?,
        qrItemMap: Map<String, QuestionnaireResponse.QuestionnaireResponseItemComponent>,
    ) =
        dataQueries?.fastMap {
            val newFilterCriteria = mutableListOf<FilterCriterionConfig>()
            it.filterCriteria.fastForEach { filterCriterionConfig ->
                val answerComponent = qrItemMap[filterCriterionConfig.dataFilterLinkId]
                answerComponent?.answer?.fastForEach { itemAnswerComponent ->
                    val criterion =
                        convertAnswerToFilterCriterion(itemAnswerComponent, filterCriterionConfig)
                    if (criterion != null) newFilterCriteria.add(criterion)
                }
            }
            it.copy(
                filterCriteria = if (newFilterCriteria.isEmpty()) it.filterCriteria else newFilterCriteria,
            )
        }

    private fun convertAnswerToFilterCriterion(
        answerComponent: QuestionnaireResponse.QuestionnaireResponseItemAnswerComponent,
        oldFilterCriterion: FilterCriterionConfig,
    ): FilterCriterionConfig? =
        when {
            answerComponent.hasValueCoding() -> {
                val valueCoding: Coding = answerComponent.valueCoding
                FilterCriterionConfig.TokenFilterCriterionConfig(
                    dataType = DataType.CODE,
                    computedRule = oldFilterCriterion.computedRule,
                    value = Code(valueCoding.system, valueCoding.code, valueCoding.display),
                )
            }

            answerComponent.hasValueStringType() -> {
                val stringFilterCriterion =
                    oldFilterCriterion as FilterCriterionConfig.StringFilterCriterionConfig
                FilterCriterionConfig.StringFilterCriterionConfig(
                    dataType = DataType.STRING,
                    computedRule = stringFilterCriterion.computedRule,
                    modifier = stringFilterCriterion.modifier,
                    value = answerComponent.valueStringType.value,
                )
            }

            answerComponent.hasValueQuantity() -> {
                val quantityCriteria =
                    oldFilterCriterion as FilterCriterionConfig.QuantityFilterCriterionConfig
                FilterCriterionConfig.QuantityFilterCriterionConfig(
                    dataType = DataType.QUANTITY,
                    computedRule = quantityCriteria.computedRule,
                    prefix = quantityCriteria.prefix,
                    system = quantityCriteria.system,
                    unit = quantityCriteria.unit,
                    value = answerComponent.valueDecimalType.value,
                )
            }

            answerComponent.hasValueIntegerType() -> {
                val numberFilterCriterion =
                    oldFilterCriterion as FilterCriterionConfig.NumberFilterCriterionConfig
                FilterCriterionConfig.NumberFilterCriterionConfig(
                    dataType = DataType.DECIMAL,
                    computedRule = numberFilterCriterion.computedRule,
                    prefix = numberFilterCriterion.prefix,
                    value = answerComponent.valueIntegerType.value.toBigDecimal(),
                )
            }

            answerComponent.hasValueDecimalType() -> {
                val numberFilterCriterion =
                    oldFilterCriterion as FilterCriterionConfig.NumberFilterCriterionConfig
                FilterCriterionConfig.NumberFilterCriterionConfig(
                    dataType = DataType.DECIMAL,
                    computedRule = numberFilterCriterion.computedRule,
                    prefix = numberFilterCriterion.prefix,
                    value = answerComponent.valueDecimalType.value,
                )
            }

            answerComponent.hasValueDateTimeType() -> {
                val dateFilterCriterion =
                    oldFilterCriterion as FilterCriterionConfig.DateFilterCriterionConfig
                FilterCriterionConfig.DateFilterCriterionConfig(
                    dataType = DataType.DATETIME,
                    computedRule = dateFilterCriterion.computedRule,
                    prefix = dateFilterCriterion.prefix,
                    valueAsDateTime = true,
                    value = answerComponent.valueDecimalType.asStringValue(),
                )
            }

            answerComponent.hasValueDateType() -> {
                val dateFilterCriterion =
                    oldFilterCriterion as FilterCriterionConfig.DateFilterCriterionConfig
                FilterCriterionConfig.DateFilterCriterionConfig(
                    dataType = DataType.DATE,
                    computedRule = dateFilterCriterion.computedRule,
                    prefix = dateFilterCriterion.prefix,
                    valueAsDateTime = false,
                    value = answerComponent.valueDateType.asStringValue(),
                )
            }

            answerComponent.hasValueUriType() -> {
                val uriCriterion =
                    oldFilterCriterion as FilterCriterionConfig.UriFilterCriterionConfig
                FilterCriterionConfig.UriFilterCriterionConfig(
                    dataType = DataType.URI,
                    computedRule = uriCriterion.computedRule,
                    value = answerComponent.valueUriType.valueAsString,
                )
            }

            answerComponent.hasValueReference() -> {
                val referenceCriterion =
                    oldFilterCriterion as FilterCriterionConfig.ReferenceFilterCriterionConfig
                FilterCriterionConfig.ReferenceFilterCriterionConfig(
                    dataType = DataType.REFERENCE,
                    computedRule = referenceCriterion.computedRule,
                    value = answerComponent.valueReference.reference,
                )
            }

            else -> {
                null
            }
        }

    fun retrieveRegisterUiState(
        registerId: String,
        screenTitle: String,
        params: Array<ActionParameter>? = emptyArray(),
        clearCache: Boolean,
        paginate: Boolean = true,
    ) {
        if (registerId.isNotEmpty()) {
            val paramsMap: Map<String, String> = params.toParamDataMap()
            viewModelScope.launch(dispatcherProvider.io()) {
                val currentRegisterConfiguration =
                    retrieveRegisterConfiguration(registerId, paramsMap)

                if (paginate) {
                    paginateRegisterData(registerId, loadAll = false, clearCache = clearCache)
                }

                registerUiState.value =
                    RegisterUiState(
                        screenTitle = currentRegisterConfiguration.registerTitle ?: screenTitle,
                        isFirstTimeSync =
                        sharedPreferencesHelper
                            .read(SharedPreferenceKey.LAST_SYNC_TIMESTAMP.name, null)
                            .isNullOrEmpty(),
                        registerConfiguration = currentRegisterConfiguration,
                        registerId = registerId,
                        progressPercentage = _percentageProgress,
                        isSyncUpload = _isUploadSync,
                        params = paramsMap,
                    )
            }
        }
    }

    suspend fun emitSnackBarState(snackBarMessageConfig: SnackBarMessageConfig) {
        _snackBarStateFlow.emit(snackBarMessageConfig)
    }

    suspend fun emitPercentageProgressState(progress: Int, isUploadSync: Boolean) {
        _percentageProgress.emit(progress)
        _isUploadSync.emit(isUploadSync)
    }

    private class RegisterSnapshot(
        val engine: FhirEngine,
        val practitioner: String,
        val rows: List<PatientSummary>,
        val revision: Long = RegisterUpdates.current.patients.value,
    )

    private var registerSnapshot: RegisterSnapshot? = null

    private fun publishSnapshot(snapshot: RegisterSnapshot) {
        registerSnapshot = snapshot
        latestRegister = java.lang.ref.WeakReference(snapshot)
        _totalPatientsCountStateFlow.value = snapshot.rows.size
    }

    private fun cachedRegister(user: String) = latestRegister.get()?.takeIf {
        user.isNotBlank() && it.engine === fhirEngine && it.practitioner == user &&
            it.revision == RegisterUpdates.current.patients.value
    }

    private fun dashboard(dates: List<Long?>): DashboardData {
        val now = Calendar.getInstance().apply { firstDayOfWeek = Calendar.MONDAY }
        val date = now.clone() as Calendar
        var today = 0
        var week = 0
        var month = 0
        for (registered in dates) {
            date.timeInMillis = registered ?: continue
            if (date[Calendar.YEAR] == now[Calendar.YEAR]) {
                if (date[Calendar.DAY_OF_YEAR] == now[Calendar.DAY_OF_YEAR]) today++
                if (date[Calendar.WEEK_OF_YEAR] == now[Calendar.WEEK_OF_YEAR]) week++
                if (date[Calendar.MONTH] == now[Calendar.MONTH]) month++
            }
        }
        return DashboardData("$today", "$week", "$month", "${dates.size}")
    }

    private var dashboardJob: Job? = null

    fun getDashboardCasedData() {
        dashboardJob?.cancel()
        dashboardJob = viewModelScope.launch(dispatcherProvider.io()) {
            val user = getUserName()
            cachedRegister(user)?.let { _dashboardDataStateFlow.value = dashboard(it.rows.map { row -> row.registrationTimestampMs }) }
            _isFetching.value = _dashboardDataStateFlow.value.totalCases.isEmpty()
            try {
                val formats = OpensrpDateUtils.RegistrationDates()
                val dates = patientsFor(user).map { formats.parse(it.resource)?.time }
                ensureActive()
                _dashboardDataStateFlow.value = dashboard(dates)
            } finally {
                if (isActive) _isFetching.value = false
            }
        }
    }

    private suspend fun patientsFor(user: String) = fhirEngine.search<Patient> {
        filter(ReferenceClientParam("general-practitioner"), { value = "Practitioner/$user" })
    }

    fun cancelRegisterRefreshJobs() {
        loadHomePatientsJob?.cancel()
        getAllPatientsJob?.cancel()
        getAllSyncedPatientsJob?.cancel()
        refreshCaseSyncStatusJob?.cancel()
        getAllDraftResponsesJob?.cancel()
        getAllUnSyncedPatientsJob?.cancel()
        getAllUnSyncedImagesJob?.cancel()
    }

    @Volatile private var pendingSubmission: String? = null

    fun loadHomePatients(submittedReference: String? = null) {
        if (submittedReference != null) pendingSubmission = submittedReference
        val submittedPatient = pendingSubmission
        loadHomePatientsJob?.cancel()
        _isFetchingPatients.value = _homePatientsStateFlow.value.isEmpty()
        loadHomePatientsJob = viewModelScope.launch(dispatcherProvider.io()) {
            try {
                val user = getUserName()
                val cached = cachedRegister(user)
                if (cached != null) {
                    _isFetchingPatients.value = cached.rows.isEmpty()
                    _homePatientsStateFlow.value = cached.rows.take(PATIENT_PREVIEW_COUNT)
                    _totalPatientsCountStateFlow.value = cached.rows.size
                }
                // Submission is committed locally before the event. Do not wait for upload.
                if (submittedPatient?.startsWith("Patient/") == true && user.isNotBlank()) {
                    val patient = runCatching {
                        fhirEngine.get<Patient>(submittedPatient.removePrefix("Patient/"))
                    }.getOrNull()
                    ensureActive()
                    if (patient != null && patient.generalPractitioner.any { it.reference == "Practitioner/$user" }) {
                        val formats = OpensrpDateUtils.RegistrationDates()
                        val registered = formats.parse(patient)
                        val submitted = patient.toPatientSummary(formats, registered)
                        val previous = cached?.rows ?: _homePatientsStateFlow.value
                        val rows = (listOf(submitted) + previous.filterNot { it.logicalId == submitted.logicalId })
                            .sortedByDescending { it.sortTimestampMs }
                        _homePatientsStateFlow.value = rows.take(PATIENT_PREVIEW_COUNT)
                        if (cached != null) {
                            publishSnapshot(RegisterSnapshot(fhirEngine, user, rows))
                        }
                        _isFetchingPatients.value = false
                    }
                }
                loadRegister(user, home = true)
                ensureActive()
                if (pendingSubmission == submittedPatient) pendingSubmission = null
            } finally {
                if (isActive) _isFetchingPatients.value = false
            }
        }
    }

    fun getAllPatients() {
        getAllPatientsJob?.cancel()
        getAllPatientsJob = viewModelScope.launch(dispatcherProvider.io()) {
            val user = getUserName()
            cachedRegister(user)?.let {
                _allPatientSummariesStateFlow.value = it.rows
                _totalPatientsCountStateFlow.value = it.rows.size
            }
            _isFetching.value = _allPatientSummariesStateFlow.value.isEmpty()
            _isFetchingPatients.value = _isFetching.value
            try {
                loadRegister(user, home = false)
            } finally {
                if (isActive) {
                    _isFetching.value = false
                    _isFetchingPatients.value = false
                }
            }
        }
    }

    // Registration is an extension, not the last time a patient was edited or synced.
    // Rank before limiting and publish the visible cards before formatting the rest.
    private suspend fun loadRegister(user: String, home: Boolean) {
        val formats = OpensrpDateUtils.RegistrationDates()
        val revision = RegisterUpdates.current.patients.value
        val patients = patientsFor(user)
        currentCoroutineContext().ensureActive()
        val ranked = patients.map {
            it.resource to formats.parse(it.resource)
        }.sortedWith(compareByDescending<Pair<Patient, Date?>> { (patient, date) ->
            date?.time ?: patient.meta.lastUpdated?.time ?: 0L
        }.thenBy { it.first.logicalId })
        currentCoroutineContext().ensureActive()
        val rows = ArrayList<PatientSummary>(ranked.size)
        for ((patient, date) in ranked) {
            currentCoroutineContext().ensureActive()
            rows.add(patient.toPatientSummary(formats, date))
            if (home && rows.size == PATIENT_PREVIEW_COUNT) {
                _homePatientsStateFlow.value = rows.toList()
                _isFetchingPatients.value = false
            }
        }
        currentCoroutineContext().ensureActive()
        if (revision != RegisterUpdates.current.patients.value) return
        val snapshot = RegisterSnapshot(fhirEngine, user, rows, revision)
        publishSnapshot(snapshot)
        if (home) {
            val top = rows.take(PATIENT_PREVIEW_COUNT)
            _homePatientsStateFlow.value = top
            refreshCaseSyncStatusForIds(top.map { it.logicalId }, updateHomeCounts = true)
        } else {
            _allPatientSummariesStateFlow.value = rows
            refreshCaseSyncStatusForIds(rows.map { it.logicalId }, limit = rows.size)
        }
    }

    fun refreshHomeBadges() {
        if (loadHomePatientsJob?.isActive != true) {
            refreshCaseSyncStatusForIds(_homePatientsStateFlow.value.map { it.logicalId }, updateHomeCounts = true)
        }
    }

    fun refreshAllBadges() {
        if (getAllPatientsJob?.isActive != true) {
            val rows = _allPatientSummariesStateFlow.value
            refreshCaseSyncStatusForIds(rows.map { it.logicalId }, limit = rows.size)
        }
    }

    /**
     * Checks whether each of the first [limit] patients in [patientIds] has its metadata and
     * screening images fully synced to the server, and merges the results into
     * [caseSyncStatusStateFlow]. Batch-fetches unsynced local changes and pending DocumentReferences
     * once to avoid N+1 DB queries when everything is synced or when checking the full See-All list.
     */
    fun refreshCaseSyncStatusForIds(
        patientIds: List<String>,
        limit: Int = VISIBLE_SYNC_STATUS_CHECK_COUNT,
        updateHomeCounts: Boolean = false,
    ) {
        refreshCaseSyncStatusJob?.cancel()
        refreshCaseSyncStatusJob = viewModelScope.launch(dispatcherProvider.io()) {
            val toCheck = patientIds.take(limit)
            if (toCheck.isEmpty() && !updateHomeCounts) return@launch

            // Read each queue once per refresh. Never cache payloads or pending ids between cases.
            val unsyncedPatientIds = HashSet<String>()
            val unsyncedQrIds = HashSet<String>()
            val pendingDocRefIds = HashSet<String>()
            try {
                val changes = fhirEngine.getUnsyncedLocalChanges()
                changes.fastForEach { change ->
                    when {
                        change.resourceType.equals(ResourceType.Patient.name, ignoreCase = true) ->
                            unsyncedPatientIds.add(change.resourceId)
                        change.resourceType.equals(ResourceType.QuestionnaireResponse.name, ignoreCase = true) ->
                            unsyncedQrIds.add(change.resourceId)
                    }
                }
                ensureActive()
                if (updateHomeCounts) _allUnSyncedStateFlow.value = pendingPatients(changes)
                var imageCount = 0
                fhirEngine.search<DocumentReference> {}.fastForEach {
                    pendingDocRefIds.add(it.resource.logicalId)
                    if (it.resource.description != DocumentReferenceCaseType.DRAFT.name) imageCount++
                }
                ensureActive()
                if (updateHomeCounts) _allUnSyncedImages.value = imageCount
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Timber.w(e, "Failed to check pending sync queues")
                // An unreadable queue is not proof of a completed sync.
                _caseSyncStatusStateFlow.value += toCheck.associateWith { false }
                return@launch
            }

            val statuses = toCheck.associateWithTo(mutableMapOf()) { it !in unsyncedPatientIds }
            if (unsyncedQrIds.isNotEmpty() || pendingDocRefIds.isNotEmpty()) {
                val remaining = toCheck.filterNot { it in unsyncedPatientIds }
                if (remaining.size <= VISIBLE_SYNC_STATUS_CHECK_COUNT) {
                    remaining.forEach { id ->
                        statuses[id] = isCaseResponsesSynced(id, unsyncedQrIds, pendingDocRefIds)
                    }
                } else {
                    remaining.chunked(SYNC_STATUS_BATCH_SIZE).forEach { ids ->
                        ensureActive()
                        try {
                            fhirEngine.search<QuestionnaireResponse> {
                                operation = Operation.OR
                                ids.forEach { id ->
                                    filter(ReferenceClientParam("subject"), { value = "Patient/$id" })
                                }
                            }.fastForEach { row ->
                                val response = row.resource
                                val id = response.subject.referenceElement.idPart
                                if (id !in ids) error("Cannot map questionnaire response to patient")
                                if (response.logicalId in unsyncedQrIds ||
                                    hasPendingDocumentReference(response, pendingDocRefIds)
                                ) statuses[id] = false
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            Timber.w(e, "Falling back to individual case status checks")
                            ids.forEach { id ->
                                statuses[id] = isCaseResponsesSynced(id, unsyncedQrIds, pendingDocRefIds)
                            }
                        }
                    }
                }
            }
            ensureActive()
            _caseSyncStatusStateFlow.value += statuses
        }
    }

    private suspend fun isCaseResponsesSynced(
        patientId: String,
        unsyncedQrIds: Set<String>,
        pendingDocRefIds: Set<String>,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        val relatedResponses = try {
            fhirEngine.search<QuestionnaireResponse> {
                filter(ReferenceClientParam("subject"), { value = "Patient/$patientId" })
            }.fastMap { it.resource }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Timber.w(e, "Could not verify case sync status")
            return false
        }

        relatedResponses.forEach { response ->
            if (response.logicalId in unsyncedQrIds) return false
            if (pendingDocRefIds.isNotEmpty() && hasPendingDocumentReference(response, pendingDocRefIds)) {
                return false
            }
        }
        return true
    }

    private fun hasPendingDocumentReference(
        response: QuestionnaireResponse,
        pendingDocRefIds: Set<String>,
    ): Boolean {
        if (pendingDocRefIds.isEmpty()) return false
        val documentReferenceIds = response.item.asSequence()
            .filter { it.linkId == QuestionnaireViewModel.SCREENING_GROUP_LINK_ID }
            .flatMap { it.item }
            .filter { it.linkId == QuestionnaireViewModel.PATIENT_SCREENING_IMAGE_GROUP_LINK_ID }
            .flatMap { it.item }
            .flatMap { it.answer }
            .filter { it.hasValueAttachment() }
            .mapNotNull { extractDocumentReferenceIdFromUrl(it.valueAttachment.url) }

        return documentReferenceIds.any { it in pendingDocRefIds }
    }

    /**
     * Checks whether each of the first [limit] patients in [patients] has its metadata and
     * screening images fully synced to the server, and merges the results into
     * [caseSyncStatusStateFlow]. [limit] defaults to [VISIBLE_SYNC_STATUS_CHECK_COUNT] - roughly
     * what's on screen at once on the compact register - since every check is a handful of local DB
     * reads; callers showing the full list (e.g. the "see all" screen) pass a larger [limit] so every
     * row gets an accurate badge instead of only the first few.
     */
    fun refreshCaseSyncStatus(
        patients: List<AllPatientsResourceData> = _allPatientsStateFlow.value,
        limit: Int = VISIBLE_SYNC_STATUS_CHECK_COUNT,
    ) {
        refreshCaseSyncStatusJob?.cancel()
        refreshCaseSyncStatusJob = viewModelScope.launch(dispatcherProvider.io()) {
            val toCheck = patients
                .asSequence()
                .filter { it.resourceType == AllPatientsResourceType.Patient }
                .mapNotNull { it.patient }
                .take(limit)
                .toList()
            val statuses = toCheck.associate { it.logicalId to isCaseFullySynced(it) }
            _caseSyncStatusStateFlow.value = _caseSyncStatusStateFlow.value + statuses
        }
    }

    /**
     * A case is fully synced when the Patient resource itself has no pending local change and none
     * of its QuestionnaireResponses (or the screening images they reference) have one either. All
     * checks are local DB reads/queries against [fhirEngine] - no network round trip.
     */
    private suspend fun isCaseFullySynced(patient: Patient): Boolean {
        val patientId = patient.logicalId
        if (fhirEngine.getLocalChanges(ResourceType.Patient, patientId).isNotEmpty()) return false

        currentCoroutineContext().ensureActive()
        val relatedResponses = try {
            fhirEngine.search<QuestionnaireResponse> {
                filter(ReferenceClientParam("subject"), { value = "Patient/$patientId" })
            }.fastMap { it.resource }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Timber.w(e, "Could not verify case sync status")
            return false
        }

        relatedResponses.forEach { response ->
            if (fhirEngine.getLocalChanges(ResourceType.QuestionnaireResponse, response.logicalId).isNotEmpty()) {
                return false
            }
            if (hasUnsyncedScreeningImages(response)) return false
        }
        return true
    }

    /**
     * A screening image is still pending upload as long as its DocumentReference is present in the
     * local FhirEngine: [AppSyncWorker] only purges a DocumentReference once its image has been
     * uploaded and verified on the server, so absence locally means the image is synced.
     */
    private suspend fun hasUnsyncedScreeningImages(response: QuestionnaireResponse): Boolean {
        val documentReferenceIds = response.item.asSequence()
            .filter { it.linkId == QuestionnaireViewModel.SCREENING_GROUP_LINK_ID }
            .flatMap { it.item }
            .filter { it.linkId == QuestionnaireViewModel.PATIENT_SCREENING_IMAGE_GROUP_LINK_ID }
            .flatMap { it.item }
            .flatMap { it.answer }
            .filter { it.hasValueAttachment() }
            .mapNotNull { extractDocumentReferenceIdFromUrl(it.valueAttachment.url) }

        return documentReferenceIds.any { id ->
            runCatching { fhirEngine.get(ResourceType.DocumentReference, id) }.isSuccess
        }
    }

    /**
     * Extracts the DocumentReference logical id from a binary-access-read URL of the form
     * `.../DocumentReference/{id}/$binary-access-read?...`. Mirrors
     * [QuestionnaireViewModel.extractDocumentReferenceIdFromUrl].
     */
    private fun extractDocumentReferenceIdFromUrl(url: String?): String? {
        if (url == null) return null
        return DOCUMENT_REFERENCE_ID_REGEX.find(url)?.groupValues?.get(1)
    }

    /**
     * Sort key used to order patients on the register: the "patient-registraion-date" extension when
     * present, otherwise the resource's last-updated timestamp. Falls back to epoch when neither is
     * available so the comparison never hits a null (which would crash the sort).
     */
    private fun AllPatientsResourceData.registrationDateSortKey(): Date {
        val extension = patient?.extension?.find {
            it.url?.substringAfterLast("/").equals("patient-registraion-date")
        }
        val extensionValue = extension?.value?.asStringValue()
        return if (!extensionValue.isNullOrEmpty()) {
            convertToDateStringToDate(extensionValue) ?: meta.lastUpdated ?: Date(0)
        } else {
            meta.lastUpdated ?: Date(0)
        }
    }

    //TODO: check the error java.lang.NullPointerException: null cannot be cast to non-null type kotlin.collections.Map<*, *>
    fun getAllSyncedPatients() {
        getAllSyncedPatientsJob?.cancel()
        _isFetching.value = true
        getAllSyncedPatientsJob = viewModelScope.launch(dispatcherProvider.io()) {
            try {
                val userName = getUserName()

                // Fetching patients
                // Fetching unsynced patients
                val unsyncedPatients = mutableListOf<AllPatientsResourceData>()
                val data = fhirEngine.getUnsyncedLocalChanges()
                data.fastForEach { localChange ->
                    if (
                        localChange.resourceType.isNotBlank() &&
                            !localChange.resourceType.equals(ResourceType.Patient.name, ignoreCase = true)
                    ) {
                        return@fastForEach
                    }
                    val patient = parsePatientJson(localChange.payload)
                    patient?.let {
                        if (it.name.isNotEmpty()) {
                            unsyncedPatients.add(it.toResourceData())
                        }
                    }
                }
//            data.forEach { localChange ->
//                try {
//                    val fhirContext = FhirContext.forR4Cached()
//                    val jsonParser: IParser = fhirContext.newJsonParser()
//                    // Parse the payload (JSON string) into a Resource
//                    val resource: Resource = jsonParser.parseResource(localChange.payload) as Resource
//
//                    // Check if the resource is of the desired type (modify as needed)
//                    if (isResourceType(localChange.payload)) {
//                        // Modify the resource (e.g., replace "Flw1" with "flw1")
//                        val updatedJson = jsonParser.encodeResourceToString(resource)
//                            .replace("Flw1", "flw1")
//
//                        // Parse the updated JSON back into a Resource
//                        val updatedResource: Resource = jsonParser.parseResource(updatedJson)  as Resource
//
//                        // Update the resource in the FHIR Engine's database
//                        fhirEngine.update(updatedResource)
//
//                        // Optionally, mark the LocalChange as synced or delete it
//                        // Note: This depends on your sync logic. You might need to create a new LocalChange
//                        // or let the sync process handle it.
//                    }
//                } catch (e: Exception) {
//                    // Handle parsing or update errors
//                    e.printStackTrace()
//                }
//            }


                val patients = fhirEngine.search<Patient> {
                    filter(ReferenceClientParam("general-practitioner"), { value = "Practitioner/$userName" })
                }.fastMap {
                    it.resource.toResourceData()
                }

                //Removing the unsynced Patient present in the patientsList
                val filteredPatients = patients.filterNot { patient ->
                    unsyncedPatients.any { unsyncedPatient ->
                        patient.patient?.logicalId == unsyncedPatient.patient2?.id
                    }
                }.sortedByDescending {
                    val extension = it?.patient?.extension?.find {
                        it.url?.substringAfterLast("/").equals("patient-registraion-date")
                    }
                    if (extension != null && extension.value?.asStringValue()?.isNotEmpty() == true) {
                        val date = convertToDateStringToDate(extension.value?.asStringValue())
                        date ?: it.meta.lastUpdated
                    } else {
                        it.meta.lastUpdated
                    }
                }

                _allSyncedPatientsStateFlow.value = filteredPatients
            } finally {
                if (getAllSyncedPatientsJob === coroutineContext[Job]) {
                    _isFetching.value = false
                }
            }
        }
    }

    /**
     * Lists the drafts saved on this device, newest first.
     *
     * Saved drafts are shown before anything reads the database. Release builds encrypt it, and the
     * encrypted database has a single lock: every read, even by id, waits until the query that loads
     * all the cases has finished, which can take seconds.
     */
    fun getAllDraftResponses() {
        getAllDraftResponsesJob?.cancel()
        val draftsJson = sharedPreferencesHelper.read(SharedPreferenceKey.DRAFTS.name, null)
        // A refresh that has nothing new to show must not turn "no drafts" back into "loading".
        if (_draftsLoadState.value != DraftsLoadState.LOADED || draftsJson != listedDraftsJson) {
            _draftsLoadState.value = DraftsLoadState.LOADING
        }
        listedDraftsJson = draftsJson
        getAllDraftResponsesJob = viewModelScope.launch(dispatcherProvider.io()) {
            val parser = FhirContext.forR4Cached().newJsonParser()
            val owner =
                DraftOwner(
                    userName = getUserName(),
                    tenantCode = runCatching { sharedPreferencesHelper.getTenantCode() }.getOrNull(),
                    siteUrl = runCatching { sharedPreferencesHelper.getFhirBaseUrlWithoutDefaultValue() }.getOrNull(),
                )
            // Undispatched so that it joins the database queue now, ahead of the cases.
            val engineSearch = async(start = CoroutineStart.UNDISPATCHED) { searchEngineDrafts(owner) }

            var savedDrafts = readSavedDrafts(parser, owner)
            savedDrafts?.let { publishDrafts(it + listedEngineDrafts) }

            var engineDrafts = engineSearch.await()
            if (recoverPendingPhotos(parser, owner)) {
                // The recovery can change drafts in either place.
                savedDrafts = readSavedDrafts(parser, owner)
                engineDrafts = searchEngineDrafts(owner)
            }
            ensureActive()
            if (savedDrafts == null || engineDrafts == null) {
                // Drafts that are already listed stay listed.
                _draftsLoadState.value = DraftsLoadState.FAILED
                return@launch
            }

            listedEngineDrafts = engineDrafts
            publishDrafts(savedDrafts + engineDrafts)
            val unsubmittedDrafts = savedDrafts.filterNot { isAlreadySubmitted(it) }
            ensureActive()
            publishDrafts(unsubmittedDrafts + engineDrafts)
            _draftsLoadState.value = DraftsLoadState.LOADED
        }
    }

    private class DraftOwner(val userName: String, val tenantCode: String?, val siteUrl: String?) {
        fun owns(response: QuestionnaireResponse) =
            DraftsUtils.matchesOwner(response, userName, tenantCode, siteUrl)
    }

    private fun publishDrafts(drafts: List<QuestionnaireResponse>) {
        _allSavedDraftResponseStateFlow.value =
            drafts
                .distinctBy {
                    it.id?.extractLogicalIdUuid()?.takeIf { id -> id.isNotBlank() } ?: it.id
                }
                .sortedByDescending { it.meta?.lastUpdated }
    }

    /** The drafts in shared preferences, or null when they cannot be read. */
    private fun readSavedDrafts(parser: IParser, owner: DraftOwner): List<QuestionnaireResponse>? =
        when (val readResult = DraftsUtils.readDraftBundleChecked(sharedPreferencesHelper, parser)) {
            DraftBundleReadResult.Empty -> emptyList()
            is DraftBundleReadResult.Corrupt -> {
                Timber.e(readResult.cause, "Drafts bundle in SharedPreferences is corrupt; preserving raw data")
                null
            }
            is DraftBundleReadResult.Loaded ->
                readResult.bundle.entry
                    .mapNotNull { it.resource as? QuestionnaireResponse }
                    .filter(owner::owns)
        }

    /** The INPROGRESS responses in the engine, or null when the search fails. */
    private suspend fun searchEngineDrafts(owner: DraftOwner): List<QuestionnaireResponse>? =
        try {
            fhirEngine
                .search<QuestionnaireResponse> {
                    filter(TokenClientParam("status"), { value = of(QuestionnaireResponse.QuestionnaireResponseStatus.INPROGRESS.toCode()) })
                    filter(ReferenceClientParam("author"), { value = "Practitioner/${owner.userName}" })
                }
                .map { it.resource }
                .filter(owner::owns)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            Timber.e(exception, "An error occurred while searching for drafts")
            null
        }

    /** The submitted case keeps its draft's id, so a completed response under that id settles it. */
    private suspend fun isAlreadySubmitted(draft: QuestionnaireResponse): Boolean {
        val logicalId = draft.id?.extractLogicalIdUuid()?.takeIf { it.isNotBlank() } ?: return false
        return try {
            val stored = fhirEngine.get(ResourceType.QuestionnaireResponse, logicalId) as? QuestionnaireResponse
            stored != null && stored.status != QuestionnaireResponse.QuestionnaireResponseStatus.INPROGRESS
        } catch (_: ResourceNotFoundException) {
            false
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            Timber.w(exception, "Could not check whether draft %s was submitted", logicalId)
            false
        }
    }

    /** Finishes photo changes that were interrupted. Returns false when there were none. */
    private suspend fun recoverPendingPhotos(parser: IParser, owner: DraftOwner): Boolean {
        val filesDir =
            runCatching { sharedPreferencesHelper.context.filesDir }.getOrNull() ?: return false
        val pendingPhotoOperationStore = PendingPhotoOperationStore(filesDir)
        if (pendingPhotoOperationStore.readAll().isEmpty()) return false
        try {
            PhotoHandoffReconciler(
                fhirEngine = fhirEngine,
                defaultRepository = registerRepository,
                sharedPreferencesHelper = sharedPreferencesHelper,
                parser = parser,
                pendingPhotoOperationStore = pendingPhotoOperationStore,
                pendingCaptureStore = PendingCaptureStore(filesDir, pendingPhotoOperationStore),
                deleteFileByUri = { fileLocation ->
                    runCatching {
                        sharedPreferencesHelper.context.contentResolver.delete(
                            android.net.Uri.parse(fileLocation),
                            null,
                            null,
                        )
                    }
                },
            )
                .reconcileAllForOwner(owner.userName, owner.tenantCode, owner.siteUrl)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            Timber.e(exception, "Could not recover pending draft photos")
        }
        return true
    }

    private suspend fun loadAllUnSyncedPatients(): List<Patient2> =
        pendingPatients(fhirEngine.getUnsyncedLocalChanges())

    private fun pendingPatients(changes: List<LocalChange>): List<Patient2> {
        val patients = mutableListOf<Patient2>()
        changes.forEach { localChange ->
            if (
                localChange.resourceType.isNotBlank() &&
                    !localChange.resourceType.equals(ResourceType.Patient.name, ignoreCase = true)
            ) {
                return@forEach
            }
            val patient = parsePatientJson(localChange.payload)
            patient?.let {
                if (patient.name.isNotEmpty()) {
                    patients.add(patient)
                }
            }
        }
        patients.reverse()
        return patients
    }

    private suspend fun loadAllUnSyncedImagesCount(): Int =
        fhirEngine
            .search<DocumentReference> {}
            .count { it.resource.description != DocumentReferenceCaseType.DRAFT.name }

    fun getAllUnSyncedPatients() {
        getAllUnSyncedPatientsJob?.cancel()
        getAllUnSyncedPatientsJob = viewModelScope.launch(dispatcherProvider.io()) {
            _allUnSyncedStateFlow.value = loadAllUnSyncedPatients()
        }
    }

    fun getAllUnSyncedPatientsImages() {
        getAllUnSyncedImagesJob?.cancel()
        getAllUnSyncedImagesJob = viewModelScope.launch(dispatcherProvider.io()) {
            _allUnSyncedImages.value = loadAllUnSyncedImagesCount()
        }
    }

    /**
     * Reloads both counts specifically for the foreground sync dialog.
     *
     * The dialog state is set to [ForegroundSyncDialogState.Loading] before any database work so a
     * previously loaded value (especially zero) can never be presented as the current result. Both
     * counts are published together only after this refresh finishes.
     */
    fun refreshForegroundSyncStatus() {
        foregroundSyncStatusRefreshJob?.cancel()
        _foregroundSyncDialogState.value = ForegroundSyncDialogState.Loading
        foregroundSyncStatusRefreshJob =
            viewModelScope.launch(dispatcherProvider.io()) {
                try {
                    val patients = loadAllUnSyncedPatients()
                    val imageCount = loadAllUnSyncedImagesCount()

                    // Keep the existing screen-level flows current too, but use the atomic dialog
                    // state below as the only source rendered inside the dialog.
                    _allUnSyncedStateFlow.value = patients
                    _allUnSyncedImages.value = imageCount
                    _foregroundSyncDialogState.value =
                        ForegroundSyncDialogState.Loaded(
                            imageCount = imageCount,
                            patientsCount = patients.size,
                        )
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    Timber.e(exception, "Failed to load foreground sync status")
                    _foregroundSyncDialogState.value = ForegroundSyncDialogState.Failed
                }
            }
    }

    fun setShowDialog(value: Boolean) {
        if (value) {
            // Start the refresh before making the dialog visible. This guarantees the first frame
            // is progress even when a previous invocation loaded zero pending resources.
            refreshForegroundSyncStatus()
            watchSyncWhileDialogIsOpen()
        } else {
            syncStateWatchJob?.cancel()
            syncStateWatchJob = null
        }
        _showDialog.value = value
    }

    /**
     * A sync running underneath the open dialog invalidates the counts it is showing: they were read
     * when it opened, and every uploaded case and image drops them. Re-read on each start/stop so an
     * open dialog converges on the true pending count instead of stranding the numbers from before
     * the sync.
     *
     * `drop(1)` skips the value the [StateFlow] replays on subscription, which is not a transition —
     * [setShowDialog] has just refreshed for it.
     */
    private fun watchSyncWhileDialogIsOpen() {
        syncStateWatchJob?.cancel()
        syncStateWatchJob =
            viewModelScope.launch {
                isSyncRunning.drop(1).collect { refreshForegroundSyncStatus() }
            }
    }

    /**
     * Records the draft currently open for editing without deleting it from local storage.
     * The stored draft is only removed once its submission commits (or when the user deletes it),
     * so an in-session crash or OS process kill never loses the draft.
     */
    fun markDraftOpened(resourceId: String) {
        openedDraftId.set(resourceId)
    }

    /**
     * Drops the draft a submitted case came from, so it can never be reopened and submitted again.
     *
     * When [submittedResponseId] is provided, only that exact logical ID is purged — preventing an
     * unrelated fresh submission from ever deleting an abandoned draft.
     *
     * The rendered list is trimmed *synchronously* before storage work starts so a stale card can
     * never be tapped again during async refresh.
     */
    fun purgeSubmittedDraft(submittedResponseId: String? = null) {
        val submittedLogicalId =
            if (!submittedResponseId.isNullOrBlank()) {
                val logicalId = submittedResponseId.extractLogicalIdUuid()
                clearOpenedDraftIfMatches(logicalId)
                logicalId
            } else {
                val draftId = openedDraftId.getAndSet(null) ?: return
                draftId.extractLogicalIdUuid()
            }
        if (submittedLogicalId.isBlank()) return

        dropFromDraftsList(submittedLogicalId)

        viewModelScope.launch(dispatcherProvider.io()) {
            DraftStorageGate.withDraftLock(submittedLogicalId) {
                DraftStorageGate.invalidateDraft(submittedLogicalId)
                runCatching { sharedPreferencesHelper.context.filesDir }.getOrNull()?.let { filesDir ->
                    PendingPhotoOperationStore(filesDir).removeForDraft(submittedLogicalId)
                }
                try {
                    val parser = FhirContext.forR4Cached().newJsonParser()
                    DraftsUtils.removeDraftsChecked(
                        sharedPreferencesHelper = sharedPreferencesHelper,
                        parser = parser,
                        resourceIds = listOf(submittedLogicalId),
                    )
                } catch (exception: Exception) {
                    Timber.e(
                        exception,
                        "Failed to remove submitted draft $submittedLogicalId from SharedPreferences",
                    )
                }

                // A draft held as an INPROGRESS QuestionnaireResponse in the engine has to go too,
                // otherwise the next getAllDraftResponses() search brings it straight back. Only
                // while it is still INPROGRESS, though — the submitted case reuses the draft's id,
                // so [deleteDraftFromRepository] refuses once the response has been completed.
                try {
                    deleteDraftFromRepository(submittedLogicalId)
                } catch (exception: Exception) {
                    Timber.e(
                        exception,
                        "Failed to delete submitted draft $submittedLogicalId from the engine",
                    )
                }
            }

            // Refresh to sync UI state with storage.
            getAllDraftResponses()
        }
    }

    private fun dropFromDraftsList(logicalId: String) {
        fun List<QuestionnaireResponse>.withoutDraft() =
            filterNot { it.id?.extractLogicalIdUuid() == logicalId }
        listedEngineDrafts = listedEngineDrafts.withoutDraft()
        _allSavedDraftResponseStateFlow.value = _allSavedDraftResponseStateFlow.value.withoutDraft()
    }

    /** Forgets the opened draft without deleting it — the user backed out instead of submitting. */
    fun forgetOpenedDraft() {
        openedDraftId.set(null)
    }

    companion object {
        // See More runs in a separate activity. Only the live register owns the summaries.
        @Volatile private var latestRegister = java.lang.ref.WeakReference<RegisterSnapshot>(null)

        private val DOCUMENT_REFERENCE_ID_REGEX = Regex("DocumentReference/([^/]+)/")
        /**
         * Id of the draft most recently opened for editing, so it can be purged once its case is
         * submitted — see [purgeSubmittedDraft].
         *
         * Process-wide rather than per-instance because the home register and the "view all" screen
         * each own a separate fragment-scoped RegisterViewModel: a draft opened from one screen is
         * routinely submitted while a different instance is the one handling the result event.
         */
        private val openedDraftId = AtomicReference<String?>(null)

        fun clearOpenedDraftIfMatches(resourceId: String?) {
            if (resourceId.isNullOrBlank()) return
            val targetLogicalId = resourceId.extractLogicalIdUuid()
            val current = openedDraftId.get()
            if (current != null && current.extractLogicalIdUuid() == targetLogicalId) {
                openedDraftId.compareAndSet(current, null)
            }
        }
    }

    fun softDeleteDraft(resourceId: String) {
        viewModelScope.launch(dispatcherProvider.io()) {
            try {
                val logicalId = resourceId.extractLogicalIdUuid()
                DraftStorageGate.withDraftLock(logicalId) {
                    DraftStorageGate.invalidateDraft(logicalId)
                    runCatching { sharedPreferencesHelper.context.filesDir }.getOrNull()?.let { filesDir ->
                        PendingPhotoOperationStore(filesDir).removeForDraft(logicalId)
                    }
                    val parser = FhirContext.forR4Cached().newJsonParser()
                    DraftsUtils.removeDraftsChecked(
                        sharedPreferencesHelper = sharedPreferencesHelper,
                        parser = parser,
                        resourceIds = listOf(logicalId),
                    )
                    deleteDraftFromRepository(logicalId)
                    clearOpenedDraftIfMatches(logicalId)
                }
                dropFromDraftsList(logicalId)
                refreshData()
            } catch (exception: Exception) {
                Timber.e(exception, "An error occurred while softDeleteDraft")
            }
        }
    }


    /**
     * Deletes the draft [QuestionnaireResponse] [resourceId] — but only for as long as it really is
     * a draft.
     *
     * A draft and the case submitted from it are the *same resource*. The draft's id survives the
     * round trip through QuestionnaireFragment (the response is handed over as JSON and comes back
     * with its id intact), so submitting a draft stores the case's response under the id the draft
     * was saved with, flipping its status from INPROGRESS to COMPLETED. Deleting by id afterwards
     * therefore destroyed the registered case's QuestionnaireResponse: the Patient, Encounter,
     * Observations and Media survived, but every answer the FLW had typed and every screening image
     * was gone — the case opened blank on the dashboard. Directly submitted cases were unaffected
     * precisely because no draft id was ever recorded for them.
     *
     * A completed response is never listed as a draft anyway — [getAllDraftResponses] only searches
     * the engine for INPROGRESS ones — so refusing here costs nothing and keeps the guarantee that a
     * submitted draft cannot be reopened.
     */
    private suspend fun deleteDraftFromRepository(resourceId: String) {
        val logicalId = resourceId.extractLogicalIdUuid()
        val storedDraft =
            try {
                fhirEngine.get(ResourceType.QuestionnaireResponse, logicalId) as? QuestionnaireResponse
            } catch (_: ResourceNotFoundException) {
                // Only ever lived in shared preferences; there is nothing in the engine to delete.
                return
            } ?: return

        if (storedDraft.status != QuestionnaireResponse.QuestionnaireResponseStatus.INPROGRESS) {
            Timber.i(
                "QuestionnaireResponse %s is %s, not a draft; keeping it — its case has been submitted",
                logicalId,
                storedDraft.status,
            )
            return
        }

        registerRepository.delete(
            resourceType = ResourceType.QuestionnaireResponse,
            resourceId = logicalId,
            softDelete = false
        )
    }

    private fun refreshData() {
        getAllDraftResponses()
        getAllPatients()
        //getHomeScreenPatients()
    }


    /** The Patient's details for display purposes. */
    data class PatientItem(
        val id: String,
        val resourceId: String,
        val name: String,
        val gender: String,
        val dob: LocalDate? = null,
        val phone: String,
        val city: String,
        val country: String,
        val isActive: Boolean,
        val html: String,
        var risk: String? = ""
    ) {
        override fun toString(): String = name
    }

    /** The Observation's details for display purposes. */
    data class ObservationItem(
        val id: String,
        val code: String,
        val effective: String,
        val value: String,
    ) {
        override fun toString(): String = code
    }

    data class ConditionItem(
        val id: String,
        val code: String,
        val effective: String,
        val value: String,
    ) {
        override fun toString(): String = code
    }


    data class TaskItem(
        val task: Task,
        val patient: Patient?
    )

    data class Patient2(
        val id: String,
        val name: String,
        val lastUpdated: String,
        val gender: String,
        val primaryContact: String?,
        val age: Int?
    )

    data class DraftPatient(
        val name: String,
        val payloadJson: String
    )

    data class DashboardData constructor(
        val todayCases: String,
        val thisWeekCases: String,
        val thisMonthCases: String,
        val totalCases: String
    ) {

    }

    internal fun parsePatientJson(json: String): Patient2? {
        if (json.isBlank()) return null
        return try {
            val jsonObject = JSONObject(json)
            if (!jsonObject.optString("resourceType").equals("Patient", ignoreCase = true)) {
                return null
            }
            if (!jsonObject.has("name")) return null

            val givenArray = jsonObject.optJSONArray("name")?.optJSONObject(0)?.optJSONArray("given")
            val name =
                if (givenArray != null && givenArray.length() > 0 && !givenArray.isNull(0)) {
                    givenArray.optString(0, "")
                } else {
                    ""
                }

            val id = jsonObject.optString("id", "")
            val lastUpdated = jsonObject.optJSONObject("meta")?.optString("lastUpdated", "") ?: ""
            val gender = jsonObject.optString("gender", "")
            val mobile = jsonObject.optJSONArray("telecom")?.optJSONObject(0)?.optString("value", "") ?: ""

            Patient2(id = id, name = name, lastUpdated = lastUpdated, gender = gender, primaryContact = mobile, age = 0)
        } catch (e: Exception) {
            Timber.d(e, "Failed to parse Patient local change JSON")
            null
        }
    }

    fun parseQuestionnaireResponseJson(json: String): DraftPatient? {
        try {
            val patientData = sharedGson.fromJson(json, Map::class.java)

            val nameList = patientData["name"] as List<*>?
            val name = if (nameList != null && nameList.isNotEmpty()) {
                val firstName = (nameList[0] as Map<*, *>)["given"] as List<*>?
                if (firstName != null && firstName.isNotEmpty()) {
                    firstName[0] as String
                } else {
                    null
                }
            } else {
                null
            }

            val gender = patientData["gender"] as String?
            val telecomData = patientData["telecom"] as List<*>?

            return DraftPatient(name ?: "", gender ?: "")
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        }
    }

    internal fun Patient.toPatientSummary(
        dates: OpensrpDateUtils.RegistrationDates = OpensrpDateUtils.RegistrationDates(),
        regDate: Date? = dates.parse(this),
    ): PatientSummary {
        val visitedFormatted = regDate?.let(dates::format).orEmpty()
        val sortTimestampMs = regDate?.time ?: meta?.lastUpdated?.time ?: 0L

        val isFemale = hasGender() && gender == Enumerations.AdministrativeGender.FEMALE
        val genderLetter = if (hasGender() && gender != Enumerations.AdministrativeGender.NULL) {
            gender.name.first().toString()
        } else {
            null
        }
        val ageYears = if (hasBirthDate()) {
            birthDate.yearsPassed().toString()
        } else {
            null
        }
        val uniqueId = identifierFirstRep?.value.takeUnless { it.isNullOrEmpty() }
        val phoneNumber = telecom
            ?.firstOrNull { it.system == ContactPoint.ContactPointSystem.PHONE }
            ?.value
            .takeUnless { it.isNullOrEmpty() }

        return PatientSummary(
            logicalId = logicalId,
            fullName = nameFirstRep?.nameAsSingleString.orEmpty(),
            isFemale = isFemale,
            genderLetter = genderLetter,
            ageYears = ageYears,
            uniqueId = uniqueId,
            visitedDateFormatted = visitedFormatted,
            phoneNumber = phoneNumber,
            sortTimestampMs = sortTimestampMs,
            registrationTimestampMs = regDate?.time,
        )
    }

    // Helper function to convert Patient to ResourceData
    private fun Patient.toResourceData(): AllPatientsResourceData {
        return AllPatientsResourceData(
            id = id,
            meta = meta,
            resourceType = AllPatientsResourceType.Patient,
            patient = this
        )
    }

    // Helper function to convert QuestionnaireResponse to ResourceData
    private fun QuestionnaireResponse.toResourceData(): AllPatientsResourceData {
        return AllPatientsResourceData(
            id = id,
            meta = meta,
            resourceType = AllPatientsResourceType.QuestionnaireResponse,
            questionnaireResponse = this
        )
    }

    // Helper function to convert Patient2 to ResourceData
    private fun Patient2.toResourceData(): AllPatientsResourceData {
        return AllPatientsResourceData(
            id = UUID.randomUUID().toString(),
            meta = Meta().apply { lastUpdated = Date() },
            resourceType = AllPatientsResourceType.Patient2,
            patient2 = this
        )
    }

    /**
     * The practitioner every register query filters `general-practitioner` by.
     *
     * This must be the Practitioner **logical id**, not the login username. Those are equal only on
     * older accounts: newer ones are created with a server-generated UUID, so `flwtestim5` logs in
     * with that username while its Practitioner resource is
     * `41267729-587e-4857-a7ce-e8d467e9c758`. The sync downloads patients filtered by the logical id
     * and [QuestionnaireViewModel.getUserName] stamps `generalPractitioner` with it too, so a
     * register searching by username matched nothing on those accounts — the first-time sync
     * completed, the patients were on the device, and the register stayed empty.
     *
     * Returns an empty string when no practitioner id is stored, which matches no patient. That is
     * the honest result: the previous "Guest" fallback silently searched for `Practitioner/Guest`
     * and looked identical to "this user has no cases".
     */
    fun getUserName(): String {
        val practitionerId = secureSharedPreference.getPractitionerUserId()
        if (practitionerId.isEmpty()) {
            Timber.w("No practitioner id stored; register queries will return no patients")
        }
        return practitionerId
    }

    /**
     * The FLW's login username, for showing to the FLW.
     *
     * Deliberately separate from [getUserName]: that one returns the Practitioner logical id every
     * FHIR query filters by, which on newer accounts is a server-generated UUID — correct for a
     * query, meaningless to someone reading their own profile.
     */
    fun getDisplayUserName(): String =
        secureSharedPreference.retrieveSessionUsername().orEmpty()

    // Lightweight summary for Home and See-All lists so full HAPI Patient graphs are never retained.
    data class PatientSummary(
        val logicalId: String,
        val fullName: String,
        val isFemale: Boolean,
        val genderLetter: String?,
        val ageYears: String?,
        val uniqueId: String?,
        val visitedDateFormatted: String,
        val phoneNumber: String?,
        val sortTimestampMs: Long,
        // Dashboard periods exclude patients with only a metadata timestamp.
        val registrationTimestampMs: Long?,
    )

    // ResourceData class with all three types and meta information
    data class AllPatientsResourceData(
        val id: String,
        val meta: Meta,
        val resourceType: AllPatientsResourceType,
        val patient: Patient? = null,
        val questionnaireResponse: QuestionnaireResponse? = null,
        val patient2: Patient2? = null
    )

    // Enumeration for resource types
    enum class AllPatientsResourceType {
        Patient,
        QuestionnaireResponse,
        Patient2
    }

    fun setPermissionGranted(value: Boolean) {
        _permissionGranted.value = value
    }
}

enum class DraftsLoadState {
    LOADING,
    LOADED,
    FAILED,
}

enum class DocumentReferenceCaseType(val label: String) {
    DRAFT("DRAFT"),
    SUBMITTED("SUBMITTED")
}
