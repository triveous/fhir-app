package org.smartregister.fhircore.quest.camerax

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs

/**
 * Viewfinder overlay drawn over the square camera preview:
 * 1. A subtle 3×3 rule-of-thirds framing grid.
 * 2. A minimal, non-blocking horizon level at the center that rotates to match any cardinal hold
 *    (portrait, landscape-left, landscape-right, upside-down) and hides automatically when the
 *    phone is pitched flat (e.g. floor-of-mouth or hard-palate shots).
 * 3. When the phone is tilted enough to be leveled, a thin box showing exactly the area that will
 *    be saved after leveling, with the rest of the preview dimmed. It stays level with the world
 *    and shrinks as the tilt grows, so the health worker sees the crop before taking the photo.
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

    private val savedAreaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 255, 255, 255)
        strokeWidth = 1.5f * density
        strokeJoin = Paint.Join.ROUND
        style = Paint.Style.STROKE
    }

    private val outsideSavedAreaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val savedAreaPath = Path()
    private val outsideSavedAreaPath = Path().apply { fillType = Path.FillType.EVEN_ODD }

    private var orientationReading: OrientationReading = OrientationReading()
    private var lastDrawnSignedTilt: Float = Float.NaN

    // Tilt the capture would level right now: the same snapped value the shutter hands to
    // CanonicalPhotoOrientation, so the box always matches the saved photo.
    private var captureTiltDeg: Float? = null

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

        val newCaptureTilt = reading.snappedForCapture().signedTiltDeg
        // The box appears/disappears at MIN_DETILT_DEG; redraw on that edge even if the tilt moved
        // less than REDRAW_THRESHOLD_DEG, so the box never disagrees with what will be saved.
        val savedAreaToggled =
            (CanonicalPhotoOrientation.effectiveDeTiltDeg(newCaptureTilt) == 0f) !=
                (CanonicalPhotoOrientation.effectiveDeTiltDeg(captureTiltDeg) == 0f)

        orientationReading = reading
        captureTiltDeg = newCaptureTilt
        if (visibilityChanged || holdChanged || tiltChanged || savedAreaToggled) {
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

        drawSavedArea(canvas, width, height)

        // Rule-of-thirds grid
        for (i in 1..2) {
            canvas.drawLine(thirdWidth * i, 0f, thirdWidth * i, height, gridPaint)
        }
        for (i in 1..2) {
            canvas.drawLine(0f, thirdHeight * i, width, thirdHeight * i, gridPaint)
        }

        drawHorizonLevel(canvas, width / 2f, height / 2f)
    }

    /** Outlines the area that will be saved after leveling and dims the rest of the preview. */
    private fun drawSavedArea(canvas: Canvas, width: Float, height: Float) {
        val corners =
            CanonicalPhotoOrientation.savedAreaCornersOnPreview(minOf(width, height), captureTiltDeg)
                ?: return
        val cx = width / 2f
        val cy = height / 2f
        savedAreaPath.rewind()
        savedAreaPath.moveTo(cx + corners[0], cy + corners[1])
        for (i in 1..3) savedAreaPath.lineTo(cx + corners[2 * i], cy + corners[2 * i + 1])
        savedAreaPath.close()

        outsideSavedAreaPath.rewind()
        outsideSavedAreaPath.addRect(0f, 0f, width, height, Path.Direction.CW)
        outsideSavedAreaPath.addPath(savedAreaPath)
        canvas.drawPath(outsideSavedAreaPath, outsideSavedAreaPaint)
        canvas.drawPath(savedAreaPath, savedAreaPaint)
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
