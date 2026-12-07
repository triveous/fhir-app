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

package org.smartregister.fhircore.quest.camerax

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.OrientationEventListener
import android.view.Surface
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The four cardinal physical holds a field health worker can use on a portrait-locked camera
 * screen.
 *
 * Note on [surfaceRotation]: Android's [Surface.ROTATION_90] and [Surface.ROTATION_270] describe
 * the counter-clockwise rotation of the display needed to keep UI upright, which is the inverse of
 * the phone's clockwise physical rotation (`centerDeviceAngleDeg`).
 *
 * - Phone turned 90° clockwise (top points right) → [LANDSCAPE_RIGHT] → [Surface.ROTATION_270].
 * - Phone turned 90° counter-clockwise (top points left) → [LANDSCAPE_LEFT] → [Surface.ROTATION_90].
 */
enum class CaptureHold(
    val surfaceRotation: Int,
    val analyticsName: String,
    val centerDeviceAngleDeg: Int,
    /** View.rotation (clockwise degrees) that keeps an icon upright inside a portrait activity. */
    val uiRotationDeg: Float,
) {
    PORTRAIT(
        surfaceRotation = Surface.ROTATION_0,
        analyticsName = "portrait",
        centerDeviceAngleDeg = 0,
        uiRotationDeg = 0f,
    ),
    LANDSCAPE_RIGHT(
        surfaceRotation = Surface.ROTATION_270,
        analyticsName = "landscape_right",
        centerDeviceAngleDeg = 90,
        uiRotationDeg = -90f,
    ),
    UPSIDE_DOWN(
        surfaceRotation = Surface.ROTATION_180,
        analyticsName = "upside_down",
        centerDeviceAngleDeg = 180,
        uiRotationDeg = 180f,
    ),
    LANDSCAPE_LEFT(
        surfaceRotation = Surface.ROTATION_90,
        analyticsName = "landscape_left",
        centerDeviceAngleDeg = 270,
        uiRotationDeg = 90f,
    ),
}

/**
 * Snapshot of the phone's physical orientation at a point in time.
 *
 * @property hold Cardinal hold to pass to CameraX (`ImageCapture.targetRotation`).
 * @property signedTiltDeg Signed clockwise deviation in degrees from [hold]'s cardinal axis
 *   (positive = tilted clockwise, negative = tilted counter-clockwise), or `null` when the phone is
 *   held flat or orientation is unknown.
 * @property tiltFromHoldDeg Unsigned tilt magnitude `|signedTiltDeg|`, or `null` when flat/unknown.
 * @property isFlat True when the phone is pitched sharply toward horizontal (e.g. pointing straight
 *   down into the floor of the mouth or straight up at the hard palate), where gravity cannot
 *   reliably define "up" in the image plane.
 * @property orientationKnown True once at least one valid non-flat reading has been observed.
 */
data class OrientationReading(
    val hold: CaptureHold = CaptureHold.PORTRAIT,
    val signedTiltDeg: Float? = null,
    val tiltFromHoldDeg: Float? = null,
    val exactDeviceAngleDeg: Float? = null,
    val isFlat: Boolean = false,
    val orientationKnown: Boolean = false,
) {
    /** True when the phone is tilted noticeably off the nearest cardinal axis while not flat. */
    fun isSignificantlyTilted(thresholdDeg: Float = TILT_WARNING_THRESHOLD_DEG): Boolean =
        !isFlat && tiltFromHoldDeg != null && tiltFromHoldDeg > thresholdDeg

    /** True when the phone is comfortably level with a cardinal hold while not flat. */
    fun isLevel(toleranceDeg: Float = LEVEL_TOLERANCE_DEG): Boolean =
        !isFlat && tiltFromHoldDeg != null && tiltFromHoldDeg <= toleranceDeg

    /**
     * Snaps to the mathematically nearest cardinal hold (dropping UI hysteresis) right at shutter
     * time so the residual [signedTiltDeg] is always within `[-45°, +45°]`, while preserving the
     * exact total rotation (`hold.centerDeviceAngleDeg + signedTiltDeg == exactDeviceAngleDeg`).
     * When flat or unknown, returns `this` unchanged with `signedTiltDeg = null`.
     */
    fun snappedForCapture(): OrientationReading {
        val exact = exactDeviceAngleDeg ?: return this
        if (isFlat || !orientationKnown) return this
        val nearest = CaptureOrientationStateMachine.nearestHold(exact)
        val residual = CaptureOrientationStateMachine.signedAngleDelta(exact, nearest.centerDeviceAngleDeg.toFloat())
        return copy(
            hold = nearest,
            signedTiltDeg = residual,
            tiltFromHoldDeg = abs(residual),
        )
    }

    companion object {
        const val LEVEL_TOLERANCE_DEG = 8f
        const val TILT_WARNING_THRESHOLD_DEG = 15f
    }
}

/**
 * Pure, Android-free state machine that converts gravity vectors or device angles into a debounced
 * [OrientationReading].
 *
 * Uses ±[hysteresisDeg] around the 45°/135°/225°/315° midpoints so the cardinal hold does not
 * flicker when the health worker holds the phone near a diagonal, and applies pitch hysteresis for
 * entering/leaving the flat state (floor-of-mouth / palate shots).
 */
class CaptureOrientationStateMachine(
    private val hysteresisDeg: Float = DEFAULT_HYSTERESIS_DEG,
    private val flatEnterPitchDeg: Float = DEFAULT_FLAT_ENTER_PITCH_DEG,
    private val flatExitPitchDeg: Float = DEFAULT_FLAT_EXIT_PITCH_DEG,
) {
    var current: OrientationReading = OrientationReading()
        private set

    /**
     * Updates state from a 3-axis gravity vector `(gx, gy, gz)` in Android's natural portrait
     * sensor frame (`+X` right, `+Y` up, `+Z` out of the screen).
     */
    fun onGravityVector(gx: Float, gy: Float, gz: Float): OrientationReading {
        val magnitude = sqrt(gx * gx + gy * gy + gz * gz)
        if (magnitude < MIN_GRAVITY_MAGNITUDE) return current

        val pitchFromVerticalDeg =
            Math.toDegrees(asin(min(1.0, abs(gz).toDouble() / magnitude))).toFloat()
        val nowFlat =
            if (current.isFlat) {
                pitchFromVerticalDeg >= flatExitPitchDeg
            } else {
                pitchFromVerticalDeg >= flatEnterPitchDeg
            }

        if (nowFlat) {
            current =
                current.copy(
                    signedTiltDeg = null,
                    tiltFromHoldDeg = null,
                    exactDeviceAngleDeg = null,
                    isFlat = true,
                )
            return current
        }

        // Matches AOSP OrientationEventListener: 0° portrait (0, +g), 90° CW landscape-right
        // (-g, 0), 180° upside-down (0, -g), 270° landscape-left (+g, 0).
        val rawDeg = Math.toDegrees(atan2(-gx.toDouble(), gy.toDouble())).toFloat()
        val deviceAngleDeg = normalize360(rawDeg)
        return updateFromDeviceAngle(deviceAngleDeg)
    }

    /**
     * Fallback input from Android's [OrientationEventListener.onOrientationChanged], where
     * [angleDeg] is `0..359` clockwise from portrait or [OrientationEventListener.ORIENTATION_UNKNOWN]
     * (`-1`) when flat/unknown.
     */
    fun onDeviceAngle(angleDeg: Int): OrientationReading {
        if (angleDeg < 0) {
            current =
                current.copy(
                    signedTiltDeg = null,
                    tiltFromHoldDeg = null,
                    exactDeviceAngleDeg = null,
                    isFlat = true,
                )
            return current
        }
        return updateFromDeviceAngle(normalize360(angleDeg.toFloat()))
    }

    private fun updateFromDeviceAngle(deviceAngleDeg: Float): OrientationReading {
        val nextHold =
            if (!current.orientationKnown) {
                nearestHold(deviceAngleDeg)
            } else {
                val deltaFromCurrent = signedAngleDelta(deviceAngleDeg, current.hold.centerDeviceAngleDeg.toFloat())
                if (abs(deltaFromCurrent) > 45f + hysteresisDeg) {
                    nearestHold(deviceAngleDeg)
                } else {
                    current.hold
                }
            }

        val signedTilt = signedAngleDelta(deviceAngleDeg, nextHold.centerDeviceAngleDeg.toFloat())
        current =
            OrientationReading(
                hold = nextHold,
                signedTiltDeg = signedTilt,
                tiltFromHoldDeg = abs(signedTilt),
                exactDeviceAngleDeg = deviceAngleDeg,
                isFlat = false,
                orientationKnown = true,
            )
        return current
    }

    companion object {
        const val DEFAULT_HYSTERESIS_DEG = 10f
        const val DEFAULT_FLAT_ENTER_PITCH_DEG = 62f
        const val DEFAULT_FLAT_EXIT_PITCH_DEG = 55f
        private const val MIN_GRAVITY_MAGNITUDE = 1.0f

        internal fun normalize360(deg: Float): Float {
            val mod = deg % 360f
            return if (mod < 0f) mod + 360f else mod
        }

        /** Shortest signed difference `(angleDeg - targetDeg)` in `(-180, +180]`. */
        internal fun signedAngleDelta(angleDeg: Float, targetDeg: Float): Float {
            var delta = (angleDeg - targetDeg) % 360f
            if (delta > 180f) delta -= 360f
            if (delta <= -180f) delta += 360f
            return delta
        }

        internal fun nearestHold(deviceAngleDeg: Float): CaptureHold {
            val a = normalize360(deviceAngleDeg)
            return when {
                a < 45f || a >= 315f -> CaptureHold.PORTRAIT
                a < 135f -> CaptureHold.LANDSCAPE_RIGHT
                a < 225f -> CaptureHold.UPSIDE_DOWN
                else -> CaptureHold.LANDSCAPE_LEFT
            }
        }

        /**
         * Computes the target rotation value closest to [currentViewRotation] that is congruent to
         * [targetUiRotation] mod 360°, so animating a view from 270° to 0° turns +90° instead of
         * spinning -270° backwards.
         */
        fun shortestAnimationTarget(currentViewRotation: Float, targetUiRotation: Float): Float {
            val delta = signedAngleDelta(targetUiRotation, currentViewRotation)
            return currentViewRotation + delta
        }
    }
}

/**
 * Lifecycle-managed Android sensor monitor for [CameraxLauncherFragment].
 *
 * Prefers [Sensor.TYPE_GRAVITY] (hardware sensor-fused, already filtered for hand acceleration),
 * falls back to low-pass filtered [Sensor.TYPE_ACCELEROMETER], and falls back to
 * [OrientationEventListener] if neither sensor is available. Gracefully no-ops on devices without
 * orientation sensors (e.g. emulators).
 */
class DeviceOrientationMonitor(
    context: Context,
    private val onReading: (OrientationReading) -> Unit,
) {
    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val stateMachine = CaptureOrientationStateMachine()

    private var activeSensor: Sensor? = null
    private var usingRawAccelerometer = false
    private val filteredGravity = FloatArray(3)
    private var hasFilteredSample = false

    private var sensorListener: SensorEventListener? = null
    private var fallbackOrientationListener: OrientationEventListener? = null
    private var started = false

    val latestReading: OrientationReading
        get() = stateMachine.current

    fun start() {
        if (started) return
        started = true

        val gravity = sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
        val accel = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val chosen = gravity ?: accel

        if (sensorManager != null && chosen != null) {
            activeSensor = chosen
            usingRawAccelerometer = (gravity == null)
            hasFilteredSample = false
            val listener =
                object : SensorEventListener {
                    override fun onSensorChanged(event: SensorEvent) {
                        val reading =
                            if (usingRawAccelerometer) {
                                if (!hasFilteredSample) {
                                    filteredGravity[0] = event.values[0]
                                    filteredGravity[1] = event.values[1]
                                    filteredGravity[2] = event.values[2]
                                    hasFilteredSample = true
                                } else {
                                    filteredGravity[0] =
                                        ACCEL_LOW_PASS_ALPHA * filteredGravity[0] +
                                            (1f - ACCEL_LOW_PASS_ALPHA) * event.values[0]
                                    filteredGravity[1] =
                                        ACCEL_LOW_PASS_ALPHA * filteredGravity[1] +
                                            (1f - ACCEL_LOW_PASS_ALPHA) * event.values[1]
                                    filteredGravity[2] =
                                        ACCEL_LOW_PASS_ALPHA * filteredGravity[2] +
                                            (1f - ACCEL_LOW_PASS_ALPHA) * event.values[2]
                                }
                                stateMachine.onGravityVector(
                                    filteredGravity[0],
                                    filteredGravity[1],
                                    filteredGravity[2],
                                )
                            } else {
                                stateMachine.onGravityVector(
                                    event.values[0],
                                    event.values[1],
                                    event.values[2],
                                )
                            }
                        onReading(reading)
                    }

                    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                }
            sensorListener = listener
            sensorManager.registerListener(listener, chosen, SensorManager.SENSOR_DELAY_UI)
            return
        }

        // Last-resort fallback if SensorManager is unavailable.
        val listener =
            object : OrientationEventListener(appContext, SensorManager.SENSOR_DELAY_UI) {
                override fun onOrientationChanged(orientation: Int) {
                    onReading(stateMachine.onDeviceAngle(orientation))
                }
            }
        if (listener.canDetectOrientation()) {
            fallbackOrientationListener = listener
            listener.enable()
        }
    }

    fun stop() {
        if (!started) return
        started = false
        sensorListener?.let { sensorManager?.unregisterListener(it) }
        sensorListener = null
        activeSensor = null
        fallbackOrientationListener?.disable()
        fallbackOrientationListener = null
    }

    private companion object {
        const val ACCEL_LOW_PASS_ALPHA = 0.8f
    }
}
