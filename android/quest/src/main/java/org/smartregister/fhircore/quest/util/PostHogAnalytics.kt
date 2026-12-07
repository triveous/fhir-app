package org.smartregister.fhircore.quest.util

import com.posthog.PostHog
import org.smartregister.fhircore.quest.BuildConfig
import timber.log.Timber
import java.security.MessageDigest

/**
 * Centralized PostHog analytics helper for capturing events,
 * identifying users, and setting user/group properties.
 */
object PostHogAnalytics {

    // ── User Property Keys ──
    private const val PROP_FLWID = "flwid"
    private const val PROP_SITE_URL = "site_url"
    private const val PROP_SITE_NAME = "site_name"
    private const val PROP_TENANT_CODE = "tenant_code"
    private const val PROP_VERSION_CODE = "app_version_code"
    private const val PROP_VERSION_NAME = "app_version_name"
    private const val PROP_PENDING_SYNC_IMAGES = "pending_sync_images"
    private const val PROP_PENDING_SYNC_CASES = "pending_sync_cases"

    // ── Event Names ──
    object Events {
        const val SCREEN_VIEW = "screen_view"
        const val SYNC_INITIATED = "sync_initiated"
        const val SYNC_COMPLETED = "sync_completed"
        const val QUESTIONNAIRE_OPENED = "questionnaire_opened"

        /**
         * The questionnaire screen was destroyed and recreated (configuration change, low-memory
         * kill or crash restore) and the form had to be rebuilt from scratch. Any answers the user
         * had already typed are gone, so a spike here explains abandoned screenings.
         */
        const val QUESTIONNAIRE_RECREATED = "questionnaire_recreated"
        const val QUESTIONNAIRE_SUBMITTED = "questionnaire_submitted"
        const val QUESTIONNAIRE_DRAFT_SAVED = "questionnaire_draft_saved"

        /**
         * The user pressed back while a submission was already in flight and the press was refused.
         * Expected to be rare; a spike means submissions are slow enough that FLWs give up on them,
         * which is worth chasing before they start losing confidence in the submit button.
         */
        const val BACK_PRESSED_DURING_SUBMISSION = "back_pressed_during_submission"
        const val QUESTIONNAIRE_DRAFT_DELETED = "questionnaire_draft_deleted"

        /**
         * A submission stopped at the post-extraction guardrail because required questions had no
         * answer. The data capture library should already have caught this on its own submit
         * button, so every one of these means something downstream emptied an answer — worth an
         * alert, not just a count.
         */
        const val SUBMISSION_BLOCKED_INCOMPLETE = "submission_blocked_incomplete"

        /**
         * "Add new case" was refused because the site has AI on but the device's registration
         * StructureMap cannot extract the AI result (a sync has not delivered the current one).
         * Every one of these is a case that would otherwise have been registered without its AI
         * result. Sites with AI off never send it.
         */
        const val ADD_CASE_BLOCKED_AI_EXTRACTION_MISSING = "add_case_blocked_ai_extraction_missing"

        /** A sync delivered the missing AI result extraction; pairs with the event above. */
        const val AI_ENABLED_AFTER_SYNC = "ai_enabled_after_sync"
        const val AI_INFERENCE_COMPLETED = "ai_inference_completed"

        /**
         * The site's remote combine rule (`ai-model.rule`) failed the app's checks, so the rule
         * shipped with the model is used instead; or its `ai-model.members` failed them, so it is
         * ignored. Sent once per rejected value per app process.
         */
        const val AI_RULE_REJECTED = "ai_rule_rejected"
        const val AI_RESULT_VIEWED = "ai_result_viewed"
        const val AI_REFER_CASE = "ai_refer_case"
        const val PHOTO_CAPTURED = "photo_captured"
        const val TASK_STATUS_UPDATED = "task_status_updated"
        const val SCREENING_STEP_COMPLETED = "screening_step_completed"
        const val SCREENING_COMPLETED = "screening_completed"
        const val SCREENING_ABANDONED = "screening_abandoned"
        const val MODEL_INFERENCE_COMPLETED = "model_inference_completed"
        const val PHOTO_RETAKEN = "photo_retaken"
        const val IMAGE_UPLOAD_COMPLETED = "image_upload_completed"
        const val ERROR = "error"
    }

    // ── Event Property Keys ──
    object Props {
        const val SCREEN_NAME = "screen_name"
        const val QUESTIONNAIRE_ID = "questionnaire_id"
        const val IS_SUSPICIOUS = "is_suspicious"
        const val REFER_CASE = "refer_case"
        const val AI_PREDICTION = "ai_prediction"
        const val AI_CONFIDENCE = "ai_confidence"
        const val AI_VERDICT = "ai_verdict"
        const val AI_OVERRIDDEN = "ai_overridden"
        const val TASK_ID = "task_id"
        const val TASK_STATUS = "task_status"
        const val TASK_CODE = "task_code"
        const val LINKED_QUESTIONNAIRE_ID = "linked_questionnaire_id"
        const val QUESTIONNAIRE_KIND = "questionnaire_kind"
        const val SCREENING_ID = "screening_id"
        const val STEP_NAME = "step_name"
        const val STEP_DURATION_MS = "step_duration_ms"
        const val CUMULATIVE_DURATION_MS = "cumulative_duration_ms"
        const val TOTAL_DURATION_MS = "total_duration_ms"
        const val OUTCOME = "outcome"
        const val PHOTO_COUNT = "photo_count"
        const val RETAKE_COUNT = "retake_count"
        const val RETAKE_INDEX = "retake_index"
        const val BATTERY_DELTA_PCT = "battery_delta_pct"
        const val MODEL_NAME = "model_name"
        const val MODEL_VERSION = "model_version"
        const val MODEL_PREDICTION = "model_prediction"
        const val MODEL_CONFIDENCE = "model_confidence"
        const val MODEL_ENTROPY = "model_entropy"
        const val LOW_CONFIDENCE = "low_confidence"
        const val IMAGE_COUNT = "image_count"
        const val SUSPICIOUS_IMAGE_COUNT = "suspicious_image_count"
        const val NON_SUSPICIOUS_IMAGE_COUNT = "non_suspicious_image_count"
        const val LOW_CONFIDENCE_IMAGE_COUNT = "low_confidence_image_count"
        const val MEAN_CONFIDENCE = "mean_confidence"
        const val INFERENCE_TIME_MS = "inference_time_ms"
        const val COMBINED_INFERENCE_TIME_MS = "combined_inference_time_ms"
        const val EXECUTION_PROVIDER = "execution_provider"
        const val MODEL_OUTPUT_COUNT = "model_output_count"

        /** Class id of a photo's or case's AI result, e.g. `low-risk-suspicious`. */
        const val AI_CLASS = "ai_class"

        /** The AI model the site runs, e.g. `oral-3class-v1` (`ai-model.id`). */
        const val MODEL_ID = "model_id"

        /** The combine rule's id, version and source (`shipped` or `remote`). */
        const val RULE_ID = "rule_id"
        const val RULE_VERSION = "rule_version"
        const val RULE_SOURCE = "rule_source"
        const val RULE_REJECT_REASON = "rule_reject_reason"

        /** Ids of the members that ran for a photo, comma-separated, e.g. `m1,m2`. */
        const val AI_MEMBERS = "ai_members"

        /** Why AI can't run on this device: e.g. `unknown_model`, `model_not_bundled`. */
        const val AI_UNAVAILABLE_REASON = "ai_unavailable_reason"

        /** Photos per class id in a case, e.g. `{"low-risk-suspicious": 1, "non-suspicious": 2}`. */
        const val CLASS_IMAGE_COUNTS = "class_image_counts"
        const val CAPTURE_TO_RESULT_MS = "capture_to_result_ms"
        const val BATTERY_PCT = "battery_pct"
        const val BATTERY_CHARGING = "battery_charging"
        const val MEMORY_USED_MB = "memory_used_mb"
        const val MEMORY_AVAILABLE_MB = "memory_available_mb"
        const val BLUR_LAPLACIAN_VARIANCE = "blur_laplacian_variance"
        const val BRIGHTNESS_MEAN = "brightness_mean"
        const val CONTRAST_STDDEV = "contrast_stddev"
        const val NOISE_ESTIMATE = "noise_estimate"
        const val IS_UNUSABLE = "is_unusable"
        const val DEVICE_MODEL = "device_model"
        const val DEVICE_MANUFACTURER = "device_manufacturer"
        const val OS_VERSION = "os_version"
        const val IMAGE_WIDTH = "image_width"
        const val IMAGE_HEIGHT = "image_height"
        const val TIME_TO_CAPTURE_MS = "time_to_capture_ms"
        const val CAPTURE_HOLD = "capture_hold"
        const val CAPTURE_TILT_DEG = "capture_tilt_deg"
        const val CAPTURE_IS_FLAT = "capture_is_flat"
        const val CAPTURE_ORIENTATION_KNOWN = "capture_orientation_known"
        const val CAPTURE_HAL_EXIF_ORIENTATION = "capture_hal_exif_orientation"
        const val CAPTURE_CANONICAL_TURN_DEG = "capture_canonical_turn_deg"
        const val CAPTURE_DETILT_DEG = "capture_detilt_deg"
        const val CAPTURE_MANUAL_ROTATE_COUNT = "capture_manual_rotate_count"
        const val SYNC_STATUS = "sync_status"
        const val SYNC_DURATION_MS = "sync_duration_ms"
        const val PENDING_IMAGES_AFTER = "pending_images_after"
        const val PENDING_CASES_AFTER = "pending_cases_after"
        const val DOCUMENT_ID = "document_id"
        const val UPLOAD_DURATION_MS = "upload_duration_ms"
        const val RESPONSE_CODE = "response_code"
        const val PENDING_DOCUMENTS = "pending_documents"
        const val BYTES_UPLOADED = "bytes_uploaded"
        const val ERROR_MESSAGE = "error_message"
        const val ERROR_SOURCE = "error_source"
    }

    /**
     * The site the device is pointed at, kept in memory so [identifyUser] can attach it to the
     * person without every call site having to read shared preferences. Repopulated on every cold
     * start from [setSiteContext].
     */
    @Volatile private var siteProperties: Map<String, Any> = emptyMap()

    private val SITE_PROPERTY_KEYS = listOf(PROP_SITE_URL, PROP_SITE_NAME, PROP_TENANT_CODE)

    /**
     * Record the selected site (FHIR base URL, human readable name and tenant code) as PostHog
     * super properties, so they are attached to *every* event and auto-captured crash — including
     * the ones that happen before a user is identified. PostHog persists registered properties,
     * so they survive process death and only change when the user picks another site.
     *
     * Passing a blank/null URL clears the site context.
     */
    fun setSiteContext(
        siteUrl: String?,
        siteName: String? = null,
        tenantCode: String? = null,
    ) {
        try {
            val normalizedUrl = normalizeSiteUrl(siteUrl)
            if (normalizedUrl.isNullOrBlank()) {
                clearSiteContext()
                return
            }

            val properties = buildMap<String, Any> {
                put(PROP_SITE_URL, normalizedUrl)
                siteName?.trim()?.takeIf { it.isNotEmpty() }?.let { put(PROP_SITE_NAME, it) }
                tenantCode?.trim()?.takeIf { it.isNotEmpty() }?.let { put(PROP_TENANT_CODE, it) }
            }
            siteProperties = properties
            SITE_PROPERTY_KEYS.forEach { key ->
                val value = properties[key]
                // Drop anything the previous site had set but this one doesn't, so a switch never
                // leaves the old site's name/tenant riding along with the new URL.
                if (value == null) PostHog.unregister(key) else PostHog.register(key, value)
            }
        } catch (e: Exception) {
            Timber.e(e, "PostHog setSiteContext failed")
        }
    }

    /** Drop the site from future events, e.g. when the stored site config is cleared. */
    fun clearSiteContext() {
        try {
            siteProperties = emptyMap()
            SITE_PROPERTY_KEYS.forEach(PostHog::unregister)
        } catch (e: Exception) {
            Timber.e(e, "PostHog clearSiteContext failed")
        }
    }

    /**
     * Trailing slashes differ between catalog entries for the same server, and PostHog treats
     * every spelling as a separate value in its filter dropdown. Trimming here keeps one row per
     * site. Case is left alone because tenant path segments are case sensitive.
     */
    private fun normalizeSiteUrl(siteUrl: String?): String? =
        siteUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }

    /**
     * SHA-256 hash a string to anonymize PII before sending to PostHog.
     */
    fun hashId(id: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Identify the user and set persistent user properties including
     * hashed flwid, the selected site and pending sync counts so all future events
     * can be filtered by these in PostHog.
     * Note: flwId is hashed using SHA-256 to avoid sending PII.
     * The site is taken from [setSiteContext] rather than being passed in, so every call site
     * reports the same value.
     */
    fun identifyUser(
        flwId: String,
        pendingSyncImages: Int = 0,
        pendingSyncCases: Int = 0,
    ) {
        try {
            if (flwId.isBlank()) return

            val hashedFlwId = hashId(flwId)

            val userProperties = mutableMapOf<String, Any>(
                PROP_FLWID to hashedFlwId,
                PROP_VERSION_CODE to BuildConfig.VERSION_CODE.toString(),
                PROP_VERSION_NAME to BuildConfig.VERSION_NAME,
                PROP_PENDING_SYNC_IMAGES to pendingSyncImages,
                PROP_PENDING_SYNC_CASES to pendingSyncCases,
            )
            userProperties.putAll(siteProperties)

            PostHog.identify(hashedFlwId, userProperties = userProperties)
        } catch (e: Exception) {
            Timber.e(e, "PostHog identifyUser failed")
        }
    }

    /**
     * Capture a generic event with optional properties.
     * The site is attached automatically as a super property (see [setSiteContext]) and flwid via
     * identify().
     */
    fun capture(event: String, properties: Map<String, Any?>? = null) {
        try {
            val cleanProperties =
                properties
                    ?.filterValues { value ->
                        when (value) {
                            null -> false
                            is String -> value.isNotBlank()
                            is Collection<*> -> value.isNotEmpty()
                            is Map<*, *> -> value.isNotEmpty()
                            else -> true
                        }
                    }
                    ?.mapValues { it.value as Any }
            PostHog.capture(event, properties = cleanProperties)
        } catch (e: Exception) {
            Timber.e(e, "PostHog capture failed for event: $event")
        }
    }

    /**
     * Capture a screen view event using PostHog's built-in screen tracking.
     */
    fun captureScreenView(screenName: String) {
        try {
            PostHog.screen(screenName)
        } catch (e: Exception) {
            Timber.e(e, "PostHog screen capture failed for: $screenName")
        }
    }

    /**
     * Capture an error event for logging in PostHog.
     */
    fun captureError(source: String, message: String, extra: Map<String, Any?>? = null) {
        val props = mutableMapOf<String, Any>(
            Props.ERROR_SOURCE to source,
            Props.ERROR_MESSAGE to message,
        )
        extra?.forEach { (key, value) -> value?.let { props[key] = it } }
        capture(Events.ERROR, props)
    }

    /**
     * Capture a caught exception in PostHog error tracking.
     * Use this for caught exceptions that you still want to track
     * (e.g., sync failures, API errors). Uncaught crashes are
     * auto-captured via errorTrackingConfig.autoCapture = true.
     */
    fun captureException(throwable: Throwable, extra: Map<String, Any?>? = null) {
        try {
            val cleanProperties =
                extra
                    ?.filterValues { value ->
                        when (value) {
                            null -> false
                            is String -> value.isNotBlank()
                            is Collection<*> -> value.isNotEmpty()
                            is Map<*, *> -> value.isNotEmpty()
                            else -> true
                        }
                    }
                    ?.mapValues { it.value as Any }
            PostHog.captureException(throwable, properties = cleanProperties)
        } catch (e: Exception) {
            Timber.e(e, "PostHog captureException failed")
        }
    }
}
