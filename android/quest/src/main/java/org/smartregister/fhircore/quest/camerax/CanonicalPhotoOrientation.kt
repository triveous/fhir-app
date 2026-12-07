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

import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import org.smartregister.fhircore.quest.util.OpenCVUtils
import timber.log.Timber

/**
 * Canonicalizes captured oral-cavity JPEGs to one universal on-disk orientation regardless of how
 * the phone was held (portrait / landscape / upside-down) or whether the device's Camera2 HAL
 * rotates pixels physically (e.g. many Samsung/OnePlus models) or tags EXIF (e.g. moto g34).
 *
 * ### Why the canonical target is `(pixels = 90° CCW from upright, EXIF = 6)`
 *
 * Every consumer of the saved file then sees its exact expected orientation simultaneously:
 * - **3-class app & server** (`oral-3class-v1`, EXIF-blind Pillow load): trained on raw moto g34
 *   portrait files (`EXIF = 6`, pixels 90° CCW from upright). They see the exact training
 *   orientation on every hold and every phone model, keeping app and server 100% in parity.
 * - **Binary app** (`oral-binary-v1`, EXIF-aware OpenCV `imread`): applies `EXIF = 6` (+90° CW)
 *   and sees upright pixels on every hold and every phone model.
 * - **In-app review, form thumbnail, AI result screen, doctor's web portal**: all apply `EXIF = 6`
 *   (+90° CW) and render upright.
 * - **Future EXIF-aware models**: calling `ImageOps.exif_transpose` decodes upright automatically.
 * - **Primary field device fast path**: a normal portrait shot on moto g34 already has `EXIF = 6`,
 *   so canonicalization is a **0 ms, byte-identical no-op**.
 *
 * Rotation uses OpenCV's native off-heap [Mat] rather than Android [android.graphics.Bitmap] so a
 * `3072×3072` image never puts ~75 MB of simultaneous ARGB bitmaps on the Java heap.
 */
object CanonicalPhotoOrientation {

    /** EXIF Orientation tag value `6`: viewers rotate pixels 90° clockwise to display upright. */
    const val CANONICAL_EXIF_ORIENTATION = ExifInterface.ORIENTATION_ROTATE_90

    /** Clockwise rotation encoded by [CANONICAL_EXIF_ORIENTATION]. */
    const val CANONICAL_EXIF_DEGREES = 90

    /**
     * JPEG quality used only when pixels actually need to be rotated. Verified on the 18-photo
     * server parity set: keeps 18/18 m1, m2 and combined classes identical while keeping file size
     * compact (~2.35 MB vs ~3.60 MB original / ~4.87 MB at q=100) for rural sync uploads.
     */
    const val REENCODE_JPEG_QUALITY = 95

    /**
     * Minimum residual roll tilt (degrees) that triggers continuous affine leveling. Below this
     * threshold the phone is already straight and we skip bicubic resampling to keep pixels crisp.
     */
    const val MIN_DETILT_DEG = 1.5f

    /** Maximum residual roll tilt allowed for continuous leveling (clamped to ±45°). */
    const val MAX_DETILT_DEG = 45f

    /**
     * Safety margin (pixels) subtracted from the theoretical inscribed square so the 4×4 tap
     * radius of [Imgproc.INTER_CUBIC] never touches a synthetic border pixel at the four corners.
     */
    private const val CUBIC_BORDER_MARGIN_PX = 4

    /**
     * The roll tilt (degrees) that [canonicalizeToMotoG34Portrait] actually levels for a capture
     * reading of [signedTiltCwDeg]: `0` when null, NaN or below [MIN_DETILT_DEG], otherwise
     * clamped to ±[MAX_DETILT_DEG]. The camera preview's crop box uses this too, so the box and
     * the saved photo always agree.
     */
    fun effectiveDeTiltDeg(signedTiltCwDeg: Float?): Float =
        signedTiltCwDeg
            ?.takeIf { !it.isNaN() && abs(it) >= MIN_DETILT_DEG }
            ?.coerceIn(-MAX_DETILT_DEG, MAX_DETILT_DEG)
            ?: 0f

    /**
     * Corners of the area that will be saved, as seen on the square live preview, for a capture at
     * [signedTiltCwDeg] (the capture-time reading, see [OrientationReading.snappedForCapture]).
     *
     * Leveling rotates the frame and keeps the largest centered square of real pixels
     * ([inscribedSquareSide]). On the preview, which shows the unleveled centre square of the
     * sensor, that area is a square level with the real-world horizon (turned by `-tilt`, like the
     * horizon bar), of side `previewSide / (cos + sin)`, whose corners touch the preview's edges.
     *
     * @return `[x0, y0, x1, y1, x2, y2, x3, y3]` relative to the preview centre in preview pixels
     *   (y down), in the order top-left, top-right, bottom-right, bottom-left of the saved photo;
     *   or `null` when no leveling happens and the whole preview is saved.
     */
    fun savedAreaCornersOnPreview(previewSide: Float, signedTiltCwDeg: Float?): FloatArray? {
        val tiltDeg = effectiveDeTiltDeg(signedTiltCwDeg)
        if (tiltDeg == 0f) return null
        val rad = Math.toRadians(tiltDeg.toDouble())
        val c = cos(rad)
        val s = sin(rad)
        val half = previewSide / (cos(abs(rad)) + sin(abs(rad))) / 2.0
        val unit = listOf(-1.0 to -1.0, 1.0 to -1.0, 1.0 to 1.0, -1.0 to 1.0)
        val out = FloatArray(8)
        unit.forEachIndexed { i, (ux, uy) ->
            val x = ux * half
            val y = uy * half
            // Turn by -tilt on screen (y down): the area stays level with the world while the
            // phone is tilted by +tilt clockwise.
            out[2 * i] = (x * c + y * s).toFloat()
            out[2 * i + 1] = (-x * s + y * c).toFloat()
        }
        return out
    }

    /**
     * Largest centered upright square side (in pixels) that fits 100% inside a [width] × [height]
     * image after rotating by [tiltDeg] degrees, leaving zero synthetic/blurred corner pixels.
     */
    fun inscribedSquareSide(width: Int, height: Int, tiltDeg: Float): Int {
        val minSide = min(width, height)
        val absDeg = abs(tiltDeg)
        if (absDeg < MIN_DETILT_DEG) return minSide
        val rad = Math.toRadians(absDeg.toDouble())
        val rawSide = (minSide / (cos(rad) + sin(rad))).toInt()
        val safeSide = (rawSide - CUBIC_BORDER_MARGIN_PX).coerceAtLeast(1)
        return min(minSide, safeSide)
    }

    /**
     * Pixel operation applied to raw stored pixels (decoded with EXIF ignored) before writing
     * [CANONICAL_EXIF_ORIENTATION]. [flipHorizontal] is applied first, then [rotateCwDegrees].
     */
    data class PixelTransform(
        val flipHorizontal: Boolean = false,
        val rotateCwDegrees: Int = 0,
    ) {
        val isNoOp: Boolean
            get() = !flipHorizontal && rotateCwDegrees == 0
    }

    /** Outcome of [canonicalizeToMotoG34Portrait] for logging and PostHog telemetry. */
    data class CanonicalizeResult(
        val originalExifOrientation: Int,
        val appliedRotateCwDegrees: Int,
        val appliedDeTiltCwDegrees: Float = 0f,
        val wasModified: Boolean,
        val succeeded: Boolean,
    )

    /**
     * Abstraction over JPEG EXIF orientation I/O. Production Android builds use
     * [AndroidExifOrientationCodec] (backed by [ExifInterface]); plain JVM tests without
     * Robolectric can pass [JpegApp1ExifCodec] to read/write real EXIF APP1 headers that native
     * OpenCV decodes directly.
     */
    interface ExifOrientationCodec {
        fun readOrientation(file: File): Int
        fun writeOrientation(sourceFile: File?, destFile: File, orientation: Int)
    }

    /** Production codec backed by AndroidX [ExifInterface]. */
    object AndroidExifOrientationCodec : ExifOrientationCodec {
        override fun readOrientation(file: File): Int =
            ExifInterface(file).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )

        override fun writeOrientation(sourceFile: File?, destFile: File, orientation: Int) {
            val originalExif = sourceFile?.let { runCatching { ExifInterface(it) }.getOrNull() }
            val destExif = ExifInterface(destFile)
            if (originalExif != null) {
                copyCameraExifTags(originalExif, destExif)
            }
            destExif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            destExif.saveAttributes()
        }
    }

    /**
     * Minimal, pure-JVM JPEG APP1 EXIF Orientation (`0x0112`) reader/writer used in JVM unit and
     * server-parity tests (where `android.util.Pair` inside [ExifInterface] is stubbed out).
     * Writes spec-compliant EXIF APP1 segments that native OpenCV (`cv::imread`) and Pillow read.
     */
    object JpegApp1ExifCodec : ExifOrientationCodec {
        private const val TAG_ORIENTATION = 0x0112

        override fun readOrientation(file: File): Int {
            val bytes = file.readBytes()
            if (bytes.size < 4 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) {
                return ExifInterface.ORIENTATION_NORMAL
            }
            var i = 2
            while (i + 3 < bytes.size) {
                if (bytes[i] != 0xFF.toByte()) break
                val marker = bytes[i + 1].toInt() and 0xFF
                if (marker == 0xDA || marker == 0xD9) break // SOS or EOI
                val segLen = ((bytes[i + 2].toInt() and 0xFF) shl 8) or (bytes[i + 3].toInt() and 0xFF)
                if (segLen < 2 || i + 2 + segLen > bytes.size) break
                if (marker == 0xE1 && segLen >= 16 && isExifHeader(bytes, i + 4)) {
                    parseOrientationFromTiff(bytes, i + 10, i + 2 + segLen)?.let { return it }
                }
                i += 2 + segLen
            }
            return ExifInterface.ORIENTATION_NORMAL
        }

        override fun writeOrientation(sourceFile: File?, destFile: File, orientation: Int) {
            val bytes = destFile.readBytes()
            require(bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
                "Not a JPEG file: ${destFile.absolutePath}"
            }
            // Strip any existing Exif APP1 segments from destFile, then insert a clean APP1 with
            // the requested orientation right after SOI (FF D8).
            val out = ByteArrayOutputStream(bytes.size + 40)
            out.write(0xFF)
            out.write(0xD8)
            out.write(buildMinimalExifApp1(orientation))

            var i = 2
            while (i + 3 < bytes.size && bytes[i] == 0xFF.toByte()) {
                val marker = bytes[i + 1].toInt() and 0xFF
                if (marker == 0xDA || marker == 0xD9) break
                val segLen = ((bytes[i + 2].toInt() and 0xFF) shl 8) or (bytes[i + 3].toInt() and 0xFF)
                if (segLen < 2 || i + 2 + segLen > bytes.size) break
                if (!(marker == 0xE1 && segLen >= 8 && isExifHeader(bytes, i + 4))) {
                    out.write(bytes, i, 2 + segLen)
                }
                i += 2 + segLen
            }
            out.write(bytes, i, bytes.size - i)
            destFile.writeBytes(out.toByteArray())
        }

        private fun isExifHeader(b: ByteArray, off: Int): Boolean =
            b[off] == 'E'.code.toByte() &&
                b[off + 1] == 'x'.code.toByte() &&
                b[off + 2] == 'i'.code.toByte() &&
                b[off + 3] == 'f'.code.toByte() &&
                b[off + 4] == 0.toByte() &&
                b[off + 5] == 0.toByte()

        private fun parseOrientationFromTiff(b: ByteArray, tiffStart: Int, segEnd: Int): Int? {
            if (tiffStart + 8 > segEnd) return null
            val bigEndian =
                when {
                    b[tiffStart] == 'M'.code.toByte() && b[tiffStart + 1] == 'M'.code.toByte() -> true
                    b[tiffStart] == 'I'.code.toByte() && b[tiffStart + 1] == 'I'.code.toByte() -> false
                    else -> return null
                }
            fun u16(pos: Int): Int =
                if (bigEndian) {
                    ((b[pos].toInt() and 0xFF) shl 8) or (b[pos + 1].toInt() and 0xFF)
                } else {
                    (b[pos].toInt() and 0xFF) or ((b[pos + 1].toInt() and 0xFF) shl 8)
                }
            fun u32(pos: Int): Int =
                if (bigEndian) {
                    ((b[pos].toInt() and 0xFF) shl 24) or
                        ((b[pos + 1].toInt() and 0xFF) shl 16) or
                        ((b[pos + 2].toInt() and 0xFF) shl 8) or
                        (b[pos + 3].toInt() and 0xFF)
                } else {
                    (b[pos].toInt() and 0xFF) or
                        ((b[pos + 1].toInt() and 0xFF) shl 8) or
                        ((b[pos + 2].toInt() and 0xFF) shl 16) or
                        ((b[pos + 3].toInt() and 0xFF) shl 24)
                }
            val ifd0 = tiffStart + u32(tiffStart + 4)
            if (ifd0 < tiffStart || ifd0 + 2 > segEnd) return null
            val count = u16(ifd0)
            var entry = ifd0 + 2
            repeat(count) {
                if (entry + 12 > segEnd) return null
                if (u16(entry) == TAG_ORIENTATION) {
                    return u16(entry + 8)
                }
                entry += 12
            }
            return null
        }

        private fun buildMinimalExifApp1(orientation: Int): ByteArray =
            byteArrayOf(
                0xFF.toByte(), 0xE1.toByte(), // APP1 marker
                0x00, 0x22, // length = 34 bytes
                'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0x00, 0x00,
                'M'.code.toByte(), 'M'.code.toByte(), // big-endian TIFF
                0x00, 0x2A, // TIFF magic 42
                0x00, 0x00, 0x00, 0x08, // IFD0 offset = 8
                0x00, 0x01, // 1 IFD entry
                0x01, 0x12, // tag = Orientation (0x0112)
                0x00, 0x03, // type = SHORT (3)
                0x00, 0x00, 0x00, 0x01, // count = 1
                ((orientation ushr 8) and 0xFF).toByte(), (orientation and 0xFF).toByte(), 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00, // next IFD = 0
            )
    }

    /**
     * Pure mapping from a JPEG's current EXIF orientation tag (`0..8`) to the exact pixel
     * transform that produces canonical `(pixels = 90° CCW from upright, EXIF = 6)`.
     *
     * By Android's [ExifInterface] convention, any EXIF orientation decomposes to an optional
     * horizontal flip followed by a clockwise rotation `exifDeg` to produce the upright image.
     * To land on `90° CCW from upright` (`EXIF = 6`), we keep the optional flip and rotate by
     * `(exifDeg - 90 + 360) % 360`.
     */
    fun transformToCanonical(sourceExifOrientation: Int): PixelTransform {
        val flipHorizontal =
            when (sourceExifOrientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
                ExifInterface.ORIENTATION_FLIP_VERTICAL,
                ExifInterface.ORIENTATION_TRANSPOSE,
                ExifInterface.ORIENTATION_TRANSVERSE,
                -> true
                else -> false
            }
        val exifDeg =
            when (sourceExifOrientation) {
                ExifInterface.ORIENTATION_ROTATE_90,
                ExifInterface.ORIENTATION_TRANSVERSE,
                -> 90
                ExifInterface.ORIENTATION_ROTATE_180,
                ExifInterface.ORIENTATION_FLIP_VERTICAL,
                -> 180
                ExifInterface.ORIENTATION_ROTATE_270,
                ExifInterface.ORIENTATION_TRANSPOSE,
                -> 270
                else -> 0
            }
        val rotateCw = (exifDeg - CANONICAL_EXIF_DEGREES + 360) % 360
        return PixelTransform(flipHorizontal = flipHorizontal, rotateCwDegrees = rotateCw)
    }

    /**
     * Canonicalizes [file] in place so:
     * 1. Any quarter-turn (0/90/180/270°) or HAL difference is normalized to `(pixels = 90° CCW
     *    from upright, EXIF = 6)`.
     * 2. If [signedTiltCwDeg] is non-null and `|signedTiltCwDeg| >= MIN_DETILT_DEG`, continuously
     *    levels the residual roll tilt on the full frame (at `scale = 1.0`, `INTER_CUBIC`,
     *    `BORDER_REPLICATE`) BEFORE center-cropping to a 1:1 square — keeping scale/framing
     *    identical to an untilted shot while using the full 4:3 sensor pixels along the long axis.
     * 3. If the frame is rectangular (e.g. full 4:3 capture), crops the exact center square
     *    (`min(w, h) × min(w, h)`) matching the 1:1 live preview.
     *
     * Leaves [file] byte-identical when it is already square, has `EXIF = 6`, and needs no
     * de-tilting. On any I/O or decode error, leaves the original [file] untouched and returns
     * `succeeded = false`.
     *
     * @param signedTiltCwDeg Signed clockwise tilt of the phone relative to its snapped cardinal
     *   hold (positive = phone tilted CW → scene appears tilted CCW → image is rotated CW by this
     *   angle to level it). Pass `null` or `0f` when flat/unknown or to skip continuous leveling.
     */
    fun canonicalizeToMotoG34Portrait(
        file: File,
        signedTiltCwDeg: Float? = null,
        jpegQuality: Int = REENCODE_JPEG_QUALITY,
        exifCodec: ExifOrientationCodec = AndroidExifOrientationCodec,
    ): CanonicalizeResult {
        val originalOrientation =
            try {
                exifCodec.readOrientation(file)
            } catch (e: Exception) {
                Timber.e(e, "Failed to read EXIF orientation from %s", file.absolutePath)
                return CanonicalizeResult(
                    originalExifOrientation = ExifInterface.ORIENTATION_UNDEFINED,
                    appliedRotateCwDegrees = 0,
                    appliedDeTiltCwDegrees = 0f,
                    wasModified = false,
                    succeeded = false,
                )
            }

        val transform = transformToCanonical(originalOrientation)
        val clampedTilt = effectiveDeTiltDeg(signedTiltCwDeg)

        val outcome =
            rewritePixelsWithCanonicalExif(
                file = file,
                transform = transform,
                deTiltCwDegrees = clampedTilt,
                cropToCenterSquare = true,
                jpegQuality = jpegQuality,
                exifCodec = exifCodec,
            )
        return CanonicalizeResult(
            originalExifOrientation = originalOrientation,
            appliedRotateCwDegrees = if (outcome.succeeded) transform.rotateCwDegrees else 0,
            appliedDeTiltCwDegrees = if (outcome.succeeded) clampedTilt else 0f,
            wasModified = outcome.wasModified,
            succeeded = outcome.succeeded,
        )
    }

    /**
     * Rotates an already-canonical photo 90° clockwise in place while keeping `EXIF = 6`.
     *
     * Used by the review screen's manual Rotate button to rescue shots where gravity could not
     * determine "up" (flat phone shooting floor of mouth / hard palate, or reclining patient).
     * Because both raw pixels and displayed upright image turn 90° clockwise together, the review
     * screen, 3-class model, binary model, server and doctor view stay strictly aligned.
     */
    fun rotateCanonical90Cw(
        file: File,
        jpegQuality: Int = REENCODE_JPEG_QUALITY,
        exifCodec: ExifOrientationCodec = AndroidExifOrientationCodec,
    ): Boolean =
        rewritePixelsWithCanonicalExif(
            file = file,
            transform = PixelTransform(flipHorizontal = false, rotateCwDegrees = 90),
            deTiltCwDegrees = 0f,
            cropToCenterSquare = false,
            jpegQuality = jpegQuality,
            exifCodec = exifCodec,
        ).succeeded

    private data class RewriteOutcome(val succeeded: Boolean, val wasModified: Boolean)

    private fun rewritePixelsWithCanonicalExif(
        file: File,
        transform: PixelTransform,
        deTiltCwDegrees: Float,
        cropToCenterSquare: Boolean,
        jpegQuality: Int,
        exifCodec: ExifOrientationCodec,
    ): RewriteOutcome {
        // Ensure OpenCV native library is initialized via OpenCVUtils's init block.
        OpenCVUtils

        // Fast path: when no quarter-turn and no de-tilt are requested, check whether the file is
        // already square before doing any pixel decode/encode (keeps portrait 1:1 shots 0 ms no-op).
        val needsDeTilt = abs(deTiltCwDegrees) >= MIN_DETILT_DEG

        // OpenCV's Imgcodecs.imwrite picks the encoder from the filename extension, so the temp
        // file MUST end in .jpeg (not .tmp).
        val tempFile = File(file.parentFile, "${file.nameWithoutExtension}.rot.tmp.jpeg")
        var sourceMat: Mat? = null
        var flippedMat: Mat? = null
        var rotatedMat: Mat? = null
        var leveledMat: Mat? = null
        var rotationMatrix: Mat? = null
        var croppedView: Mat? = null
        try {
            sourceMat =
                Imgcodecs.imread(
                    file.absolutePath,
                    Imgcodecs.IMREAD_COLOR or Imgcodecs.IMREAD_IGNORE_ORIENTATION,
                )
            if (sourceMat.empty()) {
                Timber.e("Failed to decode JPEG for canonical rotation: %s", file.absolutePath)
                return RewriteOutcome(succeeded = false, wasModified = false)
            }

            val needsCrop = cropToCenterSquare && sourceMat.cols() != sourceMat.rows()
            if (transform.isNoOp && !needsDeTilt && !needsCrop) {
                return RewriteOutcome(succeeded = true, wasModified = false)
            }

            var current: Mat = sourceMat
            if (transform.flipHorizontal) {
                flippedMat = Mat()
                Core.flip(current, flippedMat, 1)
                current = flippedMat
                sourceMat.release()
                sourceMat = null
            }

            val rotateCode =
                when (transform.rotateCwDegrees) {
                    90 -> Core.ROTATE_90_CLOCKWISE
                    180 -> Core.ROTATE_180
                    270 -> Core.ROTATE_90_COUNTERCLOCKWISE
                    else -> null
                }
            if (rotateCode != null) {
                rotatedMat = Mat()
                Core.rotate(current, rotatedMat, rotateCode)
                if (current === flippedMat) {
                    flippedMat?.release()
                    flippedMat = null
                } else if (current === sourceMat) {
                    sourceMat?.release()
                    sourceMat = null
                }
                current = rotatedMat
            }

            if (needsDeTilt) {
                // Phone tilted CW by +deTiltCwDegrees makes the scene lean CCW by +deTiltCwDegrees.
                // Rotating the image CW by +deTiltCwDegrees levels it; in OpenCV's
                // getRotationMatrix2D, positive angle is CCW, so we pass -deTiltCwDegrees.
                // Immediately afterwards we crop to the largest inscribed square inside the rotated
                // sensor bounds (inscribedSquareSide), so 100% of output pixels are genuine real
                // camera pixels with zero blurred/streaked/synthetic corners (protecting both
                // visual quality for doctors and the binary model's global grey-world white balance).
                val center = Point(current.cols() / 2.0, current.rows() / 2.0)
                rotationMatrix = Imgproc.getRotationMatrix2D(center, -deTiltCwDegrees.toDouble(), 1.0)
                leveledMat = Mat()
                Imgproc.warpAffine(
                    current,
                    leveledMat,
                    rotationMatrix,
                    Size(current.cols().toDouble(), current.rows().toDouble()),
                    Imgproc.INTER_CUBIC,
                    Core.BORDER_REPLICATE,
                )
                rotationMatrix.release()
                rotationMatrix = null
                if (current === rotatedMat) {
                    rotatedMat.release()
                    rotatedMat = null
                } else if (current === flippedMat) {
                    flippedMat.release()
                    flippedMat = null
                } else if (current === sourceMat) {
                    sourceMat.release()
                    sourceMat = null
                }
                current = leveledMat
            }

            val targetSide =
                if (cropToCenterSquare) {
                    inscribedSquareSide(current.cols(), current.rows(), if (needsDeTilt) deTiltCwDegrees else 0f)
                } else {
                    0
                }
            val outputMat: Mat =
                if (cropToCenterSquare && (current.cols() != targetSide || current.rows() != targetSide)) {
                    val x0 = (current.cols() - targetSide) / 2
                    val y0 = (current.rows() - targetSide) / 2
                    croppedView = Mat(current, Rect(x0, y0, targetSide, targetSide))
                    croppedView
                } else {
                    current
                }

            val encodeParams = MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, jpegQuality)
            val wrote =
                try {
                    Imgcodecs.imwrite(tempFile.absolutePath, outputMat, encodeParams)
                } finally {
                    encodeParams.release()
                }
            if (!wrote || !tempFile.exists() || tempFile.length() == 0L) {
                Timber.e("Failed to write rotated JPEG temp file: %s", tempFile.absolutePath)
                tempFile.delete()
                return RewriteOutcome(succeeded = false, wasModified = false)
            }

            // Release native pixel buffers before EXIF copy & rename.
            croppedView?.release()
            croppedView = null
            leveledMat?.release()
            leveledMat = null
            rotatedMat?.release()
            rotatedMat = null
            flippedMat?.release()
            flippedMat = null
            sourceMat?.release()
            sourceMat = null

            exifCodec.writeOrientation(file, tempFile, CANONICAL_EXIF_ORIENTATION)

            if (!replaceAtomically(tempFile, file)) {
                Timber.e("Failed to replace %s with rotated temp file", file.absolutePath)
                tempFile.delete()
                return RewriteOutcome(succeeded = false, wasModified = false)
            }
            return RewriteOutcome(succeeded = true, wasModified = true)
        } catch (e: Exception) {
            Timber.e(e, "Canonical photo rotation failed for %s", file.absolutePath)
            tempFile.delete()
            return RewriteOutcome(succeeded = false, wasModified = false)
        } finally {
            rotationMatrix?.release()
            croppedView?.release()
            leveledMat?.release()
            rotatedMat?.release()
            flippedMat?.release()
            sourceMat?.release()
        }
    }

    private fun replaceAtomically(source: File, target: File): Boolean {
        if (source.renameTo(target)) return true
        // Some filesystems refuse renameTo over an existing file; fall back safely via backup.
        val backup = File(target.parentFile, "${target.name}.bak")
        if (backup.exists()) backup.delete()
        if (!target.renameTo(backup)) return false
        return if (source.renameTo(target)) {
            backup.delete()
            true
        } else {
            backup.renameTo(target)
            false
        }
    }

    private fun copyCameraExifTags(src: ExifInterface, dst: ExifInterface) {
        for (tag in PRESERVED_EXIF_TAGS) {
            val value = src.getAttribute(tag)
            if (value != null) {
                dst.setAttribute(tag, value)
            }
        }
    }

    /**
     * Camera metadata tags worth keeping across a pixel rotation. Dimension, thumbnail and
     * orientation tags are deliberately excluded so ExifInterface keeps the new image's geometry
     * and [CANONICAL_EXIF_ORIENTATION].
     */
    private val PRESERVED_EXIF_TAGS =
        listOf(
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_SOFTWARE,
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_SUBSEC_TIME,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME,
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_ISO_SPEED_RATINGS,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
            ExifInterface.TAG_FLASH,
            ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
            ExifInterface.TAG_METERING_MODE,
            ExifInterface.TAG_LIGHT_SOURCE,
            ExifInterface.TAG_COLOR_SPACE,
            ExifInterface.TAG_GPS_LATITUDE,
            ExifInterface.TAG_GPS_LATITUDE_REF,
            ExifInterface.TAG_GPS_LONGITUDE,
            ExifInterface.TAG_GPS_LONGITUDE_REF,
            ExifInterface.TAG_GPS_ALTITUDE,
            ExifInterface.TAG_GPS_ALTITUDE_REF,
            ExifInterface.TAG_GPS_TIMESTAMP,
            ExifInterface.TAG_GPS_DATESTAMP,
        )
}
