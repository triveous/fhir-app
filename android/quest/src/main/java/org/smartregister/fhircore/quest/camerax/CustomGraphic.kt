package org.smartregister.fhircore.quest.camerax

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs

/**
 * Viewfinder overlay drawn over the square camera preview:
 * 1. A subtle 3×3 rule-of-thirds framing grid.
 * 2. A minimal, non-blocking horizon level at the center that rotates to match any cardinal hold
 *    (portrait, landscape-left, landscape-right, upside-down) and hides automatically when the
 *    phone is pitched flat (e.g. floor-of-mouth or hard-palate shots).
 */
class CustomGraphic @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private val gridPaint = Paint().apply {
        color = Color.LTGRAY
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }

    private val refTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 255, 255, 255)
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }

    private val levelBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = LEVEL_COLOR_OK
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }

    private var orientationReading: OrientationReading = OrientationReading()
    private var lastDrawnSignedTilt: Float = Float.NaN

    /** Updates the horizon level indicator, skipping redundant invalidates for tiny sensor jitter. */
    fun updateOrientation(reading: OrientationReading) {
        val prev = orientationReading
        val newTilt = reading.signedTiltDeg ?: Float.NaN
        val visibilityChanged = prev.isFlat != reading.isFlat || prev.orientationKnown != reading.orientationKnown
        val holdChanged = prev.hold != reading.hold
        val tiltChanged =
            if (newTilt.isNaN() != lastDrawnSignedTilt.isNaN()) {
                true
            } else if (!newTilt.isNaN()) {
                abs(newTilt - lastDrawnSignedTilt) >= REDRAW_THRESHOLD_DEG
            } else {
                false
            }

        orientationReading = reading
        if (visibilityChanged || holdChanged || tiltChanged) {
            lastDrawnSignedTilt = newTilt
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val width = width.toFloat()
        val height = height.toFloat()
        val thirdWidth = width / 3f
        val thirdHeight = height / 3f

        // Rule-of-thirds grid
        for (i in 1..2) {
            canvas.drawLine(thirdWidth * i, 0f, thirdWidth * i, height, gridPaint)
        }
        for (i in 1..2) {
            canvas.drawLine(0f, thirdHeight * i, width, thirdHeight * i, gridPaint)
        }

        drawHorizonLevel(canvas, width / 2f, height / 2f)
    }

    private fun drawHorizonLevel(canvas: Canvas, cx: Float, cy: Float) {
        val reading = orientationReading
        val signedTilt = reading.signedTiltDeg ?: return
        if (reading.isFlat || !reading.orientationKnown) return

        val baseRotation = reading.hold.uiRotationDeg
        val barHalf = 22f * density
        val tickGap = 28f * density
        val tickLen = 10f * density

        val isLevel = reading.isLevel()
        val isTilted = reading.isSignificantlyTilted()
        levelBarPaint.color =
            when {
                isLevel -> LEVEL_COLOR_OK
                isTilted -> LEVEL_COLOR_WARN
                else -> LEVEL_COLOR_MILD
            }
        levelBarPaint.strokeWidth = (if (isTilted) 2.5f else 2f) * density

        // Fixed reference ticks aligned to the current cardinal hold's horizon.
        canvas.save()
        canvas.rotate(baseRotation, cx, cy)
        canvas.drawLine(cx - tickGap - tickLen, cy, cx - tickGap, cy, refTickPaint)
        canvas.drawLine(cx + tickGap, cy, cx + tickGap + tickLen, cy, refTickPaint)
        canvas.restore()

        // Floating center bar aligned to the real-world horizon (-signedTilt relative to hold).
        canvas.save()
        canvas.rotate(baseRotation - signedTilt, cx, cy)
        canvas.drawLine(cx - barHalf, cy, cx + barHalf, cy, levelBarPaint)
        canvas.restore()
    }

    private companion object {
        const val REDRAW_THRESHOLD_DEG = 0.5f
        val LEVEL_COLOR_OK = Color.argb(215, 76, 175, 80)
        val LEVEL_COLOR_MILD = Color.argb(215, 255, 255, 255)
        val LEVEL_COLOR_WARN = Color.argb(240, 255, 193, 7)
    }
}
