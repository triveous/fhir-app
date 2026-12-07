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
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import org.smartregister.fhircore.quest.util.OpenCVUtils

/**
 * Unit tests for [CanonicalPhotoOrientation]: pure EXIF-to-pixel transform math plus pixel-level
 * round-trip verification (when desktop OpenCV is on `java.library.path`).
 */
class CanonicalPhotoOrientationTest {

    @get:Rule val tempDir = TemporaryFolder()

    private val jvmExif = CanonicalPhotoOrientation.JpegApp1ExifCodec

    @Test
    fun transformToCanonicalCoversAllEightExifOrientations() {
        assertEquals(
            CanonicalPhotoOrientation.PixelTransform(flipHorizontal = false, rotateCwDegrees = 0),
            CanonicalPhotoOrientation.transformToCanonical(ExifInterface.ORIENTATION_ROTATE_90),
        )
        assertTrue(
            CanonicalPhotoOrientation.transformToCanonical(ExifInterface.ORIENTATION_ROTATE_90).isNoOp,
        )
        assertEquals(
            CanonicalPhotoOrientation.PixelTransform(flipHorizontal = false, rotateCwDegrees = 270),
            CanonicalPhotoOrientation.transformToCanonical(ExifInterface.ORIENTATION_NORMAL),
        )
        assertEquals(
            CanonicalPhotoOrientation.PixelTransform(flipHorizontal = false, rotateCwDegrees = 270),
            CanonicalPhotoOrientation.transformToCanonical(ExifInterface.ORIENTATION_UNDEFINED),
        )
        assertEquals(
            CanonicalPhotoOrientation.PixelTransform(flipHorizontal = false, rotateCwDegrees = 90),
            CanonicalPhotoOrientation.transformToCanonical(ExifInterface.ORIENTATION_ROTATE_180),
        )
        assertEquals(
            CanonicalPhotoOrientation.PixelTransform(flipHorizontal = false, rotateCwDegrees = 180),
            CanonicalPhotoOrientation.transformToCanonical(ExifInterface.ORIENTATION_ROTATE_270),
        )
        assertEquals(
            CanonicalPhotoOrientation.PixelTransform(flipHorizontal = true, rotateCwDegrees = 270),
            CanonicalPhotoOrientation.transformToCanonical(ExifInterface.ORIENTATION_FLIP_HORIZONTAL),
        )
        assertEquals(
            CanonicalPhotoOrientation.PixelTransform(flipHorizontal = true, rotateCwDegrees = 90),
            CanonicalPhotoOrientation.transformToCanonical(ExifInterface.ORIENTATION_FLIP_VERTICAL),
        )
        assertEquals(
            CanonicalPhotoOrientation.PixelTransform(flipHorizontal = true, rotateCwDegrees = 180),
            CanonicalPhotoOrientation.transformToCanonical(ExifInterface.ORIENTATION_TRANSPOSE),
        )
        assertEquals(
            CanonicalPhotoOrientation.PixelTransform(flipHorizontal = true, rotateCwDegrees = 0),
            CanonicalPhotoOrientation.transformToCanonical(ExifInterface.ORIENTATION_TRANSVERSE),
        )
    }

    @Test
    fun portraitExif6FileIsLeftByteIdentical() {
        assumeOpenCv()
        val upright = buildFourQuadrantUprightMat()
        val canonicalRaw = Mat()
        try {
            // Moto g34 portrait stores pixels 90° CCW from upright + EXIF 6.
            Core.rotate(upright, canonicalRaw, Core.ROTATE_90_COUNTERCLOCKWISE)
            val file = writeJpegWithExif(canonicalRaw, ExifInterface.ORIENTATION_ROTATE_90)
            val beforeBytes = file.readBytes()

            val result =
                CanonicalPhotoOrientation.canonicalizeToMotoG34Portrait(file, exifCodec = jvmExif)

            assertTrue(result.succeeded)
            assertFalse(result.wasModified)
            assertEquals(ExifInterface.ORIENTATION_ROTATE_90, result.originalExifOrientation)
            assertEquals(0, result.appliedRotateCwDegrees)
            assertArrayEquals(beforeBytes, file.readBytes())
        } finally {
            upright.release()
            canonicalRaw.release()
        }
    }

    @Test
    fun allFourHoldsAndPixelRotatingHalCanonicalizeToIdenticalRawAndUprightLayouts() {
        assumeOpenCv()
        val upright = buildFourQuadrantUprightMat()
        try {
            // Each entry simulates what a Camera2 HAL writes for a given hold:
            // (exifOrientation, rawPixelsRotateCodeFromUpright)
            // Note: EXIF=1 with upright raw pixels represents BOTH moto g34 landscape-left AND
            // a pixel-rotating HAL (Samsung/OnePlus) in ANY hold.
            val halCases =
                listOf(
                    ExifInterface.ORIENTATION_ROTATE_90 to Core.ROTATE_90_COUNTERCLOCKWISE,
                    ExifInterface.ORIENTATION_NORMAL to null,
                    ExifInterface.ORIENTATION_ROTATE_180 to Core.ROTATE_180,
                    ExifInterface.ORIENTATION_ROTATE_270 to Core.ROTATE_90_CLOCKWISE,
                )

            for ((exifOrientation, rotateFromUpright) in halCases) {
                val halPixels = Mat()
                try {
                    if (rotateFromUpright == null) {
                        upright.copyTo(halPixels)
                    } else {
                        Core.rotate(upright, halPixels, rotateFromUpright)
                    }
                    val file = writeJpegWithExif(halPixels, exifOrientation)

                    val result =
                        CanonicalPhotoOrientation.canonicalizeToMotoG34Portrait(file, exifCodec = jvmExif)
                    assertTrue("canonicalize failed for EXIF $exifOrientation", result.succeeded)
                    assertEquals(exifOrientation, result.originalExifOrientation)
                    assertEquals(ExifInterface.ORIENTATION_ROTATE_90, jvmExif.readOrientation(file))

                    // 1. EXIF-aware readers (Binary model, Glide, Doctor web view) must see UPRIGHT:
                    //    TL=Red, TR=Green, BL=Blue, BR=Yellow.
                    val decodedUpright = OpenCVUtils.readBgr(file.absolutePath, applyExifRotation = true)!!
                    try {
                        assertEquals("upright TL for EXIF $exifOrientation", "R", dominantColor(decodedUpright, 0, 0))
                        assertEquals("upright TR for EXIF $exifOrientation", "G", dominantColor(decodedUpright, 1, 0))
                        assertEquals("upright BL for EXIF $exifOrientation", "B", dominantColor(decodedUpright, 0, 1))
                        assertEquals("upright BR for EXIF $exifOrientation", "Y", dominantColor(decodedUpright, 1, 1))
                    } finally {
                        decodedUpright.release()
                    }

                    // 2. EXIF-blind readers (3-class app & server) must see 90° CCW from upright:
                    //    TL=Green, TR=Yellow, BL=Red, BR=Blue.
                    val decodedRaw = OpenCVUtils.readBgr(file.absolutePath, applyExifRotation = false)!!
                    try {
                        assertEquals("raw TL for EXIF $exifOrientation", "G", dominantColor(decodedRaw, 0, 0))
                        assertEquals("raw TR for EXIF $exifOrientation", "Y", dominantColor(decodedRaw, 1, 0))
                        assertEquals("raw BL for EXIF $exifOrientation", "R", dominantColor(decodedRaw, 0, 1))
                        assertEquals("raw BR for EXIF $exifOrientation", "B", dominantColor(decodedRaw, 1, 1))
                    } finally {
                        decodedRaw.release()
                    }
                } finally {
                    halPixels.release()
                }
            }
        } finally {
            upright.release()
        }
    }

    @Test
    fun manualRotateCanonical90CwTurnsUprightClockwiseAndFourTapsReturnToStart() {
        assumeOpenCv()
        val upright = buildFourQuadrantUprightMat()
        val canonicalRaw = Mat()
        try {
            Core.rotate(upright, canonicalRaw, Core.ROTATE_90_COUNTERCLOCKWISE)
            val file = writeJpegWithExif(canonicalRaw, ExifInterface.ORIENTATION_ROTATE_90)

            // 1 tap CW: upright TL=R,TR=G,BL=B,BR=Y becomes TL=B,TR=R,BL=Y,BR=G.
            assertTrue(CanonicalPhotoOrientation.rotateCanonical90Cw(file, exifCodec = jvmExif))
            assertEquals(ExifInterface.ORIENTATION_ROTATE_90, jvmExif.readOrientation(file))
            val afterOne = OpenCVUtils.readBgr(file.absolutePath, applyExifRotation = true)!!
            try {
                assertEquals("B", dominantColor(afterOne, 0, 0))
                assertEquals("R", dominantColor(afterOne, 1, 0))
                assertEquals("Y", dominantColor(afterOne, 0, 1))
                assertEquals("G", dominantColor(afterOne, 1, 1))
            } finally {
                afterOne.release()
            }

            // 3 more taps CW return to original upright layout.
            repeat(3) { assertTrue(CanonicalPhotoOrientation.rotateCanonical90Cw(file, exifCodec = jvmExif)) }
            val afterFour = OpenCVUtils.readBgr(file.absolutePath, applyExifRotation = true)!!
            try {
                assertEquals("R", dominantColor(afterFour, 0, 0))
                assertEquals("G", dominantColor(afterFour, 1, 0))
                assertEquals("B", dominantColor(afterFour, 0, 1))
                assertEquals("Y", dominantColor(afterFour, 1, 1))
            } finally {
                afterFour.release()
            }
        } finally {
            upright.release()
            canonicalRaw.release()
        }
    }

    @Test
    fun tiltedShotsAtAllFourHoldsOn4By3SensorLevelToUprightSquare() {
        assumeOpenCv()
        // Build a 320×320 real-world scene with four compass dots around center:
        // Top=Red, Right=Green, Bottom=Blue, Left=Yellow.
        val worldSize = 320
        val world = Mat(worldSize, worldSize, CvType.CV_8UC3, Scalar(30.0, 30.0, 30.0))
        val cx = worldSize / 2.0
        val cy = worldSize / 2.0
        val offset = 45.0
        Imgproc.circle(world, Point(cx, cy - offset), 14, Scalar(0.0, 0.0, 255.0), -1) // Top = Red
        Imgproc.circle(world, Point(cx + offset, cy), 14, Scalar(0.0, 255.0, 0.0), -1) // Right = Green
        Imgproc.circle(world, Point(cx, cy + offset), 14, Scalar(255.0, 0.0, 0.0), -1) // Bottom = Blue
        Imgproc.circle(world, Point(cx - offset, cy), 14, Scalar(0.0, 255.0, 255.0), -1) // Left = Yellow

        // Simulate a 4:3 sensor (240×180) held at each cardinal hold + residual tilt (±15°).
        // When the phone tilts CW by (holdDeg + tiltDeg), the real world rotates CCW by that same
        // angle in the sensor's upright view.
        val sensorW = 240
        val sensorH = 180
        val halHolds =
            listOf(
                Triple("portrait", 0, ExifInterface.ORIENTATION_ROTATE_90),
                Triple("landscape_right", 90, ExifInterface.ORIENTATION_ROTATE_180),
                Triple("upside_down", 180, ExifInterface.ORIENTATION_ROTATE_270),
                Triple("landscape_left", 270, ExifInterface.ORIENTATION_NORMAL),
            )
        val tilts = listOf(-15f, +15f)

        try {
            for ((holdName, holdDeg, halExif) in halHolds) {
                for (tiltDeg in tilts) {
                    // In raw sensor coordinates (90° CCW from portrait, i.e., landscape-left is 0°):
                    // total camera CW angle from raw sensor natural upright (270°) is
                    // (holdDeg + tiltDeg - 270) = (holdDeg + tiltDeg + 90).
                    // Rotating the world CCW by that angle in OpenCV gives what the 4:3 sensor sees!
                    val sensorCwAngle = holdDeg + tiltDeg + 90.0
                    val mCam = Imgproc.getRotationMatrix2D(Point(cx, cy), sensorCwAngle, 1.0)
                    val rotatedWorld = Mat()
                    try {
                        Imgproc.warpAffine(
                            world,
                            rotatedWorld,
                            mCam,
                            Size(worldSize.toDouble(), worldSize.toDouble()),
                            Imgproc.INTER_CUBIC,
                        )
                        val sensorCrop =
                            Rect(
                                (worldSize - sensorW) / 2,
                                (worldSize - sensorH) / 2,
                                sensorW,
                                sensorH,
                            )
                        val sensorFrame = Mat(rotatedWorld, sensorCrop)
                        val file = writeJpegWithExif(sensorFrame, halExif)
                        sensorFrame.release()

                        val result =
                            CanonicalPhotoOrientation.canonicalizeToMotoG34Portrait(
                                file = file,
                                signedTiltCwDeg = tiltDeg,
                                exifCodec = jvmExif,
                            )
                        assertTrue("$holdName tilt=$tiltDeg succeeded", result.succeeded)
                        assertTrue("$holdName tilt=$tiltDeg modified", result.wasModified)
                        assertEquals(tiltDeg, result.appliedDeTiltCwDegrees, 0.01f)
                        assertEquals(ExifInterface.ORIENTATION_ROTATE_90, jvmExif.readOrientation(file))

                        // Decoded upright must be the clean inscribed square (zero synthetic/blurred
                        // corners) with compass dots back at exact Top=R, Right=G, Bottom=B, Left=Y!
                        val expectedSide =
                            CanonicalPhotoOrientation.inscribedSquareSide(sensorW, sensorH, tiltDeg)
                        val upright = OpenCVUtils.readBgr(file.absolutePath, applyExifRotation = true)!!
                        try {
                            assertEquals(expectedSide, upright.cols())
                            assertEquals(expectedSide, upright.rows())
                            val ucx = expectedSide / 2
                            val ucy = expectedSide / 2
                            val d = offset.toInt()
                            assertEquals("$holdName $tiltDeg Top", "R", colorAt(upright, ucx, ucy - d))
                            assertEquals("$holdName $tiltDeg Right", "G", colorAt(upright, ucx + d, ucy))
                            assertEquals("$holdName $tiltDeg Bottom", "B", colorAt(upright, ucx, ucy + d))
                            assertEquals("$holdName $tiltDeg Left", "Y", colorAt(upright, ucx - d, ucy))
                        } finally {
                            upright.release()
                        }
                    } finally {
                        mCam.release()
                        rotatedWorld.release()
                    }
                }
            }
        } finally {
            world.release()
        }
    }

    @Test
    fun subDeadzoneTiltOnSquareExif6FileStaysByteIdentical() {
        assumeOpenCv()
        val upright = buildFourQuadrantUprightMat()
        val canonicalRaw = Mat()
        try {
            Core.rotate(upright, canonicalRaw, Core.ROTATE_90_COUNTERCLOCKWISE)
            val file = writeJpegWithExif(canonicalRaw, ExifInterface.ORIENTATION_ROTATE_90)
            val before = file.readBytes()

            val result =
                CanonicalPhotoOrientation.canonicalizeToMotoG34Portrait(
                    file = file,
                    signedTiltCwDeg = 1.0f,
                    exifCodec = jvmExif,
                )
            assertTrue(result.succeeded)
            assertFalse(result.wasModified)
            assertEquals(0f, result.appliedDeTiltCwDegrees, 0.001f)
            assertArrayEquals(before, file.readBytes())
        } finally {
            upright.release()
            canonicalRaw.release()
        }
    }

    @Test
    fun previewCropBoxIsAbsentWhenNothingIsLeveled() {
        assertEquals(null, CanonicalPhotoOrientation.savedAreaCornersOnPreview(1000f, null))
        assertEquals(null, CanonicalPhotoOrientation.savedAreaCornersOnPreview(1000f, Float.NaN))
        assertEquals(null, CanonicalPhotoOrientation.savedAreaCornersOnPreview(1000f, 1.0f))
        assertEquals(null, CanonicalPhotoOrientation.savedAreaCornersOnPreview(1000f, -1.4f))
    }

    @Test
    fun previewCropBoxShrinksWithTiltAndTouchesPreviewEdges() {
        val previewSide = 1000f
        for (tilt in listOf(3f, -3f, 8f, -15f, 30f, 45f, 60f)) {
            val corners = CanonicalPhotoOrientation.savedAreaCornersOnPreview(previewSide, tilt)!!
            val xs = (0 until 4).map { corners[2 * it] }
            val ys = (0 until 4).map { corners[2 * it + 1] }
            // Every corner lies on the preview's edge: the largest square of real pixels.
            assertEquals("tilt=$tilt", previewSide / 2, xs.maxOf { kotlin.math.abs(it) }, 0.5f)
            assertEquals("tilt=$tilt", previewSide / 2, ys.maxOf { kotlin.math.abs(it) }, 0.5f)
            // Same side length the capture keeps (beyond 45° the capture clamps, so does the box).
            val clamped = CanonicalPhotoOrientation.effectiveDeTiltDeg(tilt)
            val rad = Math.toRadians(kotlin.math.abs(clamped).toDouble())
            val expectedSide = previewSide / (kotlin.math.cos(rad) + kotlin.math.sin(rad))
            val side = kotlin.math.hypot(xs[1] - xs[0], ys[1] - ys[0])
            assertEquals("tilt=$tilt", expectedSide.toFloat(), side, 0.5f)
        }
    }

    @Test
    fun previewCropBoxOutlinesExactlyWhatTheLeveledPhotoKeeps() {
        assumeOpenCv()
        // Real-world scene with a dot near each corner of the square the capture will keep, in the
        // saved photo's upright orientation: TL=Red, TR=Green, BR=Blue, BL=Yellow.
        val worldSize = 320
        val cx = worldSize / 2.0
        val cy = worldSize / 2.0
        val sensorW = 240
        val sensorH = 180
        for (tiltDeg in listOf(-30f, -15f, -8f, -3f, 3f, 8f, 15f, 30f)) {
            val keptSide = CanonicalPhotoOrientation.inscribedSquareSide(sensorW, sensorH, tiltDeg)
            val d = keptSide / 2.0 * 0.8
            val world = Mat(worldSize, worldSize, CvType.CV_8UC3, Scalar(30.0, 30.0, 30.0))
            Imgproc.circle(world, Point(cx - d, cy - d), 9, Scalar(0.0, 0.0, 255.0), -1)
            Imgproc.circle(world, Point(cx + d, cy - d), 9, Scalar(0.0, 255.0, 0.0), -1)
            Imgproc.circle(world, Point(cx + d, cy + d), 9, Scalar(255.0, 0.0, 0.0), -1)
            Imgproc.circle(world, Point(cx - d, cy + d), 9, Scalar(0.0, 255.0, 255.0), -1)

            // Portrait hold tilted by tiltDeg, simulated exactly as in the 4-holds test above.
            val mCam = Imgproc.getRotationMatrix2D(Point(cx, cy), tiltDeg + 90.0, 1.0)
            val rotatedWorld = Mat()
            try {
                Imgproc.warpAffine(
                    world,
                    rotatedWorld,
                    mCam,
                    Size(worldSize.toDouble(), worldSize.toDouble()),
                    Imgproc.INTER_CUBIC,
                )
                val sensorFrame =
                    Mat(
                        rotatedWorld,
                        Rect((worldSize - sensorW) / 2, (worldSize - sensorH) / 2, sensorW, sensorH),
                    )
                val file = writeJpegWithExif(sensorFrame, ExifInterface.ORIENTATION_ROTATE_90)
                sensorFrame.release()

                // The live preview: the unleveled centre square of the upright frame.
                val uprightFrame = OpenCVUtils.readBgr(file.absolutePath, applyExifRotation = true)!!
                val previewSide = minOf(uprightFrame.cols(), uprightFrame.rows())
                val preview =
                    Mat(
                        uprightFrame,
                        Rect(
                            (uprightFrame.cols() - previewSide) / 2,
                            (uprightFrame.rows() - previewSide) / 2,
                            previewSide,
                            previewSide,
                        ),
                    )
                val corners =
                    CanonicalPhotoOrientation.savedAreaCornersOnPreview(previewSide.toFloat(), tiltDeg)!!

                val saved =
                    CanonicalPhotoOrientation.canonicalizeToMotoG34Portrait(
                        file = file,
                        signedTiltCwDeg = tiltDeg,
                        exifCodec = jvmExif,
                    )
                assertTrue(saved.succeeded)
                val upright = OpenCVUtils.readBgr(file.absolutePath, applyExifRotation = true)!!
                try {
                    val expected = listOf("R", "G", "B", "Y")
                    val half = upright.cols() / 2.0
                    val unit = listOf(-1 to -1, 1 to -1, 1 to 1, -1 to 1)
                    for (i in 0 until 4) {
                        // The saved photo really has the dots at its corners...
                        val (ux, uy) = unit[i]
                        assertEquals(
                            "tilt=$tiltDeg saved corner $i",
                            expected[i],
                            colorAt(upright, (half + ux * half * 0.8).toInt(), (half + uy * half * 0.8).toInt()),
                        )
                        // ...and the box drawn on the preview points at the same dots.
                        val px = previewSide / 2.0 + corners[2 * i] * 0.8
                        val py = previewSide / 2.0 + corners[2 * i + 1] * 0.8
                        assertEquals(
                            "tilt=$tiltDeg preview box corner $i",
                            expected[i],
                            colorAt(preview, px.toInt(), py.toInt()),
                        )
                    }
                } finally {
                    upright.release()
                    preview.release()
                    uprightFrame.release()
                }
            } finally {
                mCam.release()
                rotatedWorld.release()
                world.release()
            }
        }
    }

    private fun colorAt(mat: Mat, x: Int, y: Int): String {
        val bgr = mat.get(y, x)
        val b = bgr[0]
        val g = bgr[1]
        val r = bgr[2]
        return when {
            r > 180 && g > 180 && b < 80 -> "Y"
            r > 180 && g < 80 && b < 80 -> "R"
            g > 180 && r < 80 && b < 80 -> "G"
            b > 180 && r < 80 && g < 80 -> "B"
            else -> "UNKNOWN($b,$g,$r)"
        }
    }

    /** Asymmetric 128×128 BGR image: TL=Red, TR=Green, BL=Blue, BR=Yellow. */
    private fun buildFourQuadrantUprightMat(): Mat {
        val size = 128
        val half = size / 2
        val mat = Mat(size, size, CvType.CV_8UC3)
        mat.submat(Rect(0, 0, half, half)).setTo(Scalar(0.0, 0.0, 255.0)) // Red (BGR)
        mat.submat(Rect(half, 0, half, half)).setTo(Scalar(0.0, 255.0, 0.0)) // Green
        mat.submat(Rect(0, half, half, half)).setTo(Scalar(255.0, 0.0, 0.0)) // Blue
        mat.submat(Rect(half, half, half, half)).setTo(Scalar(0.0, 255.0, 255.0)) // Yellow
        return mat
    }

    private fun dominantColor(mat: Mat, qx: Int, qy: Int): String {
        val x = if (qx == 0) mat.cols() / 4 else (mat.cols() * 3) / 4
        val y = if (qy == 0) mat.rows() / 4 else (mat.rows() * 3) / 4
        val bgr = mat.get(y, x)
        val b = bgr[0]
        val g = bgr[1]
        val r = bgr[2]
        return when {
            r > 180 && g > 180 && b < 80 -> "Y"
            r > 180 && g < 80 && b < 80 -> "R"
            g > 180 && r < 80 && b < 80 -> "G"
            b > 180 && r < 80 && g < 80 -> "B"
            else -> "UNKNOWN($b,$g,$r)"
        }
    }

    private fun writeJpegWithExif(mat: Mat, exifOrientation: Int): File {
        val file = tempDir.newFile("test_${System.nanoTime()}.jpeg")
        assertTrue(Imgcodecs.imwrite(file.absolutePath, mat))
        jvmExif.writeOrientation(sourceFile = null, destFile = file, orientation = exifOrientation)
        return file
    }

    private fun assumeOpenCv() {
        val available =
            System.getProperty("java.library.path").orEmpty().split(File.pathSeparator).any {
                File(it, System.mapLibraryName("opencv_java4")).isFile
            }
        assumeTrue("Desktop OpenCV is not on java.library.path", available)
        // Trigger OpenCVUtils's init block so libopencv_java4 is loaded before constructing Mats.
        OpenCVUtils
    }
}
