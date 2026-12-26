package dev.toniogela.scopecamera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraCalibrationTest {
    @Test
    fun normalizeDegreesWrapsAndHandlesInvalidValues() {
        assertEquals(0f, CameraCalibration.normalizeDegrees(0f), 0.001f)
        assertEquals(0f, CameraCalibration.normalizeDegrees(360f), 0.001f)
        assertEquals(0f, CameraCalibration.normalizeDegrees(-360f), 0.001f)
        assertEquals(270f, CameraCalibration.normalizeDegrees(-90f), 0.001f)
        assertEquals(37.5f, CameraCalibration.normalizeDegrees(397.5f), 0.001f)
        assertEquals(322.5f, CameraCalibration.normalizeDegrees(-37.5f), 0.001f)
        assertEquals(0f, CameraCalibration.normalizeDegrees(Float.NaN), 0.001f)
        assertEquals(0f, CameraCalibration.normalizeDegrees(Float.POSITIVE_INFINITY), 0.001f)
    }

    @Test
    fun rotateAndFlipHelpersUpdateStateCorrectly() {
        val base = CameraCalibration.DEFAULT
        assertTrue(base.isIdentity)

        val rotated = base.rotateBy(37.5f)
        assertFalse(rotated.isIdentity)
        assertEquals(37.5f, rotated.rotationDegrees, 0.001f)
        assertEquals(127.5f, rotated.rotateBy(90f).rotationDegrees, 0.001f)
        assertEquals(307.5f, rotated.rotateBy(-90f).rotationDegrees, 0.001f)

        val flippedH = base.toggleFlipHorizontal()
        assertFalse(flippedH.isIdentity)
        assertTrue(flippedH.flipHorizontal)
        assertFalse(flippedH.flipVertical)

        val flippedBoth = flippedH.toggleFlipVertical()
        assertTrue(flippedBoth.flipHorizontal)
        assertTrue(flippedBoth.flipVertical)
        assertEquals("0° • Flip H+V", flippedBoth.summary())
    }

    @Test
    fun transformedBoundsMatchQuarterAndDiagonalAngles() {
        val (w0, h0) = CameraCalibration(0f).transformedBounds(100f, 50f)
        assertEquals(100f, w0, 0.01f)
        assertEquals(50f, h0, 0.01f)

        val (w90, h90) = CameraCalibration(90f).transformedBounds(100f, 50f)
        assertEquals(50f, w90, 0.01f)
        assertEquals(100f, h90, 0.01f)

        val (w180, h180) = CameraCalibration(180f).transformedBounds(100f, 50f)
        assertEquals(100f, w180, 0.01f)
        assertEquals(50f, h180, 0.01f)

        val (w45, h45) = CameraCalibration(45f).transformedBounds(100f, 100f)
        assertEquals(141.42f, w45, 0.05f)
        assertEquals(141.42f, h45, 0.05f)
    }

    @Test
    fun formatAndSummaryDisplayWholeAndFractionalAngles() {
        assertEquals("0°", CameraCalibration.formatDegrees(0f))
        assertEquals("90°", CameraCalibration.formatDegrees(90.0f))
        assertEquals("37.5°", CameraCalibration.formatDegrees(37.5f))
        assertEquals("37.5", CameraCalibration.formatInputValue(37.5f))
        assertEquals("180", CameraCalibration.formatInputValue(180f))
        assertEquals("45° • Flip H", CameraCalibration(45f, flipHorizontal = true).summary())
        assertEquals("270° • Flip V", CameraCalibration(270f, flipVertical = true).summary())
    }
}
