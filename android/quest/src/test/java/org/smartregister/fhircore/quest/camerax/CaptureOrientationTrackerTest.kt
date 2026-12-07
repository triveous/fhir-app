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

import android.view.OrientationEventListener
import android.view.Surface
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for [CaptureOrientationStateMachine] and [CaptureHold]. */
class CaptureOrientationTrackerTest {

    @Test
    fun cardinalGravityVectorsMapToExpectedHoldsAndCameraXSurfaceRotations() {
        val g = 9.81f
        val cases =
            listOf(
                // (gx, gy, gz) -> expected hold, expected Surface.ROTATION, expected back-cam relRot
                Triple(0f, g, 0f) to Triple(CaptureHold.PORTRAIT, Surface.ROTATION_0, 90),
                Triple(-g, 0f, 0f) to Triple(CaptureHold.LANDSCAPE_RIGHT, Surface.ROTATION_270, 180),
                Triple(0f, -g, 0f) to Triple(CaptureHold.UPSIDE_DOWN, Surface.ROTATION_180, 270),
                Triple(g, 0f, 0f) to Triple(CaptureHold.LANDSCAPE_LEFT, Surface.ROTATION_90, 0),
            )

        for ((gravity, expected) in cases) {
            val sm = CaptureOrientationStateMachine()
            val reading = sm.onGravityVector(gravity.first, gravity.second, gravity.third)
            assertEquals(expected.first, reading.hold)
            assertEquals(expected.second, reading.hold.surfaceRotation)
            assertTrue(reading.orientationKnown)
            assertFalse(reading.isFlat)
            assertEquals(0f, reading.tiltFromHoldDeg!!, 0.5f)
            assertTrue(reading.isLevel())
            assertFalse(reading.isSignificantlyTilted())

            // Verify CameraX's relative rotation formula for a standard 90°-mounted back camera:
            // (sensorOrientation - surfaceRotationDegrees + 360) % 360
            val surfaceDeg =
                when (reading.hold.surfaceRotation) {
                    Surface.ROTATION_0 -> 0
                    Surface.ROTATION_90 -> 90
                    Surface.ROTATION_180 -> 180
                    Surface.ROTATION_270 -> 270
                    else -> error("unexpected surface rotation")
                }
            val relativeRotation = (90 - surfaceDeg + 360) % 360
            assertEquals("CameraX relativeRotation for ${reading.hold}", expected.third, relativeRotation)
        }
    }

    @Test
    fun hysteresisPreventsChatterNear45Degrees() {
        val sm = CaptureOrientationStateMachine(hysteresisDeg = 10f)

        assertEquals(CaptureHold.PORTRAIT, sm.onDeviceAngle(0).hold)
        // 50° is past 45° but inside the 10° hysteresis band (45 + 10 = 55°): stays portrait.
        assertEquals(CaptureHold.PORTRAIT, sm.onDeviceAngle(50).hold)
        assertEquals(CaptureHold.PORTRAIT, sm.onDeviceAngle(54).hold)
        // Crossing 56° switches cleanly to landscape-right (center 90°).
        assertEquals(CaptureHold.LANDSCAPE_RIGHT, sm.onDeviceAngle(56).hold)
        // Moving back to 40° stays landscape-right until crossing below 35° (90 - 55).
        assertEquals(CaptureHold.LANDSCAPE_RIGHT, sm.onDeviceAngle(40).hold)
        assertEquals(CaptureHold.PORTRAIT, sm.onDeviceAngle(34).hold)
    }

    @Test
    fun flatPhoneRetainsLastKnownHoldAndHidesTilt() {
        val sm = CaptureOrientationStateMachine()

        // Start in landscape-left (gx = +g).
        val initial = sm.onGravityVector(9.81f, 0f, 0f)
        assertEquals(CaptureHold.LANDSCAPE_LEFT, initial.hold)
        assertFalse(initial.isFlat)

        // Pitch sharply downward (e.g. floor-of-mouth shot at ~75° from vertical).
        val pitchRad = Math.toRadians(75.0)
        val flat =
            sm.onGravityVector(
                gx = (9.81 * cos(pitchRad)).toFloat(),
                gy = 0f,
                gz = (9.81 * sin(pitchRad)).toFloat(),
            )
        assertEquals(CaptureHold.LANDSCAPE_LEFT, flat.hold)
        assertTrue(flat.isFlat)
        assertTrue(flat.orientationKnown)
        assertNull(flat.tiltFromHoldDeg)
        assertNull(flat.signedTiltDeg)
        assertFalse(flat.isSignificantlyTilted())
        assertFalse(flat.isLevel())

        // Pitch hysteresis: 58° stays flat (below enter 62°, above exit 55°).
        val pitch58 = Math.toRadians(58.0)
        val stillFlat =
            sm.onGravityVector(
                gx = (9.81 * cos(pitch58)).toFloat(),
                gy = 0f,
                gz = (9.81 * sin(pitch58)).toFloat(),
            )
        assertTrue(stillFlat.isFlat)

        // Raising phone back to 40° pitch exits flat state cleanly.
        val pitch40 = Math.toRadians(40.0)
        val resumed =
            sm.onGravityVector(
                gx = (9.81 * cos(pitch40)).toFloat(),
                gy = 0f,
                gz = (9.81 * sin(pitch40)).toFloat(),
            )
        assertFalse(resumed.isFlat)
        assertEquals(CaptureHold.LANDSCAPE_LEFT, resumed.hold)
    }

    @Test
    fun orientationUnknownDefaultsToPortraitBeforeFirstReadingAndRetainsLastHoldAfter() {
        val sm = CaptureOrientationStateMachine()

        val unknownFirst = sm.onDeviceAngle(OrientationEventListener.ORIENTATION_UNKNOWN)
        assertEquals(CaptureHold.PORTRAIT, unknownFirst.hold)
        assertFalse(unknownFirst.orientationKnown)
        assertTrue(unknownFirst.isFlat)

        assertEquals(CaptureHold.UPSIDE_DOWN, sm.onDeviceAngle(180).hold)
        val unknownAfter = sm.onDeviceAngle(OrientationEventListener.ORIENTATION_UNKNOWN)
        assertEquals(CaptureHold.UPSIDE_DOWN, unknownAfter.hold)
        assertTrue(unknownAfter.orientationKnown)
        assertTrue(unknownAfter.isFlat)
    }

    @Test
    fun tiltThresholdsClassifyLevelMildAndWarningBands() {
        val sm = CaptureOrientationStateMachine()

        val level = sm.onDeviceAngle(5)
        assertTrue(level.isLevel())
        assertFalse(level.isSignificantlyTilted())
        assertEquals(5f, level.signedTiltDeg!!, 0.01f)

        val mild = sm.onDeviceAngle(348) // -12° CCW from portrait
        assertFalse(mild.isLevel())
        assertFalse(mild.isSignificantlyTilted())
        assertEquals(-12f, mild.signedTiltDeg!!, 0.01f)
        assertEquals(12f, mild.tiltFromHoldDeg!!, 0.01f)

        val warning = sm.onDeviceAngle(22)
        assertFalse(warning.isLevel())
        assertTrue(warning.isSignificantlyTilted())
        assertEquals(22f, warning.signedTiltDeg!!, 0.01f)
    }

    @Test
    fun shortestAnimationTargetAvoids270DegreeSpin() {
        assertEquals(360f, CaptureOrientationStateMachine.shortestAnimationTarget(270f, 0f), 0.01f)
        assertEquals(-180f, CaptureOrientationStateMachine.shortestAnimationTarget(-90f, 180f), 0.01f)
        assertEquals(90f, CaptureOrientationStateMachine.shortestAnimationTarget(0f, 90f), 0.01f)
        assertEquals(0f, CaptureOrientationStateMachine.shortestAnimationTarget(90f, 0f), 0.01f)
    }

    @Test
    fun snappedForCaptureKeepsResidualTiltWithin45DegreesAcrossHysteresisZone() {
        val sm = CaptureOrientationStateMachine(hysteresisDeg = 10f)
        assertEquals(CaptureHold.PORTRAIT, sm.onDeviceAngle(0).hold)

        // At 50°, UI stays PORTRAIT (+50°) to avoid icon flicker, but snappedForCapture() snaps
        // cleanly to LANDSCAPE_RIGHT (90°) with -40° residual so total angle stays exactly 50°.
        val uiReading = sm.onDeviceAngle(50)
        assertEquals(CaptureHold.PORTRAIT, uiReading.hold)
        assertEquals(50f, uiReading.signedTiltDeg!!, 0.01f)

        val snapped = uiReading.snappedForCapture()
        assertEquals(CaptureHold.LANDSCAPE_RIGHT, snapped.hold)
        assertEquals(-40f, snapped.signedTiltDeg!!, 0.01f)
        assertEquals(40f, snapped.tiltFromHoldDeg!!, 0.01f)
        val totalAngle = (snapped.hold.centerDeviceAngleDeg + snapped.signedTiltDeg!! + 360f) % 360f
        assertEquals(50f, totalAngle, 0.01f)

        // When flat, snappedForCapture keeps last hold and leaves signedTiltDeg null.
        val flat = sm.onDeviceAngle(OrientationEventListener.ORIENTATION_UNKNOWN).snappedForCapture()
        assertTrue(flat.isFlat)
        assertNull(flat.signedTiltDeg)
    }
}
