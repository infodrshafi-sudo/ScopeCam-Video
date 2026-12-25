package dev.toniogela.scopecamera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraRotationTest {
    @Test
    fun normalizeSnapsToQuarterTurns() {
        assertEquals(0, CameraRotation.normalize(0))
        assertEquals(0, CameraRotation.normalize(360))
        assertEquals(0, CameraRotation.normalize(44))
        assertEquals(0, CameraRotation.normalize(-10))
        assertEquals(90, CameraRotation.normalize(45))
        assertEquals(90, CameraRotation.normalize(90))
        assertEquals(90, CameraRotation.normalize(-270))
        assertEquals(180, CameraRotation.normalize(180))
        assertEquals(180, CameraRotation.normalize(-180))
        assertEquals(270, CameraRotation.normalize(270))
        assertEquals(270, CameraRotation.normalize(-90))
        assertEquals(270, CameraRotation.normalize(314))
        assertEquals(0, CameraRotation.normalize(315))
    }

    @Test
    fun rotateRightStepsClockwiseAndWraps() {
        assertEquals(90, CameraRotation.rotateRight(0))
        assertEquals(180, CameraRotation.rotateRight(90))
        assertEquals(270, CameraRotation.rotateRight(180))
        assertEquals(0, CameraRotation.rotateRight(270))
    }

    @Test
    fun rotateLeftStepsCounterClockwiseAndWraps() {
        assertEquals(270, CameraRotation.rotateLeft(0))
        assertEquals(180, CameraRotation.rotateLeft(270))
        assertEquals(90, CameraRotation.rotateLeft(180))
        assertEquals(0, CameraRotation.rotateLeft(90))
    }

    @Test
    fun swapsDimensionsOnlyAtRightAngles() {
        assertFalse(CameraRotation.swapsDimensions(0))
        assertTrue(CameraRotation.swapsDimensions(90))
        assertFalse(CameraRotation.swapsDimensions(180))
        assertTrue(CameraRotation.swapsDimensions(270))
    }
}
