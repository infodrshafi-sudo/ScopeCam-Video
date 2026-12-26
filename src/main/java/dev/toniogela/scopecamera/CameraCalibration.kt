package dev.toniogela.scopecamera

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Matrix
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Saved camera orientation calibration supporting arbitrary 0–360° rotation
 * plus independent horizontal and vertical flips.
 *
 * Transform order is always: flip around center first, then rotate clockwise.
 */
data class CameraCalibration(
    val rotationDegrees: Float = 0f,
    val flipHorizontal: Boolean = false,
    val flipVertical: Boolean = false,
) {
    val isIdentity: Boolean
        get() = rotationDegrees == 0f && !flipHorizontal && !flipVertical

    fun normalized(): CameraCalibration = copy(rotationDegrees = normalizeDegrees(rotationDegrees))

    fun rotateBy(deltaDegrees: Float): CameraCalibration =
        copy(rotationDegrees = normalizeDegrees(rotationDegrees + deltaDegrees))

    fun withRotation(degrees: Float): CameraCalibration =
        copy(rotationDegrees = normalizeDegrees(degrees))

    fun toggleFlipHorizontal(): CameraCalibration = copy(flipHorizontal = !flipHorizontal)

    fun toggleFlipVertical(): CameraCalibration = copy(flipVertical = !flipVertical)

    /**
     * Exact bounding box size of a rectangle ([srcWidth] x [srcHeight]) after rotating
     * by [rotationDegrees], so rotated frames fit cleanly without clipping corners.
     */
    fun transformedBounds(srcWidth: Float, srcHeight: Float): Pair<Float, Float> {
        val radians = Math.toRadians(normalizeDegrees(rotationDegrees).toDouble())
        val c = abs(cos(radians)).toFloat()
        val s = abs(sin(radians)).toFloat()
        return (srcWidth * c + srcHeight * s) to (srcWidth * s + srcHeight * c)
    }

    /**
     * Produces a Matrix that maps a TextureView's stretched content buffer ([srcWidth] x [srcHeight])
     * inside a ([viewWidth] x [viewHeight]) view so it is flipped, rotated, and scaled to fit with
     * true aspect ratio and no clipping.
     */
    fun textureTransformMatrix(
        viewWidth: Float,
        viewHeight: Float,
        srcWidth: Float,
        srcHeight: Float,
    ): Matrix {
        val matrix = Matrix()
        if (viewWidth <= 0f || viewHeight <= 0f || srcWidth <= 0f || srcHeight <= 0f) return matrix
        val cx = viewWidth / 2f
        val cy = viewHeight / 2f
        val (boundW, boundH) = transformedBounds(srcWidth, srcHeight)
        val fit = minOf(viewWidth / boundW, viewHeight / boundH)
        val sx = if (flipHorizontal) -fit else fit
        val sy = if (flipVertical) -fit else fit
        matrix.postScale(srcWidth / viewWidth, srcHeight / viewHeight, cx, cy)
        matrix.postScale(sx, sy, cx, cy)
        matrix.postRotate(normalizeDegrees(rotationDegrees), cx, cy)
        return matrix
    }

    /**
     * Returns a transformed Bitmap (or [bitmap] itself when calibration is identity).
     */
    fun applyToBitmap(bitmap: Bitmap): Bitmap {
        if (isIdentity) return bitmap
        val cx = bitmap.width / 2f
        val cy = bitmap.height / 2f
        val matrix = Matrix().apply {
            postScale(
                if (flipHorizontal) -1f else 1f,
                if (flipVertical) -1f else 1f,
                cx,
                cy,
            )
            postRotate(normalizeDegrees(rotationDegrees), cx, cy)
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    fun summary(): String {
        val parts = mutableListOf(formatDegrees(rotationDegrees))
        when {
            flipHorizontal && flipVertical -> parts += "Flip H+V"
            flipHorizontal -> parts += "Flip H"
            flipVertical -> parts += "Flip V"
        }
        return parts.joinToString(" • ")
    }

    companion object {
        const val PREFS_NAME = "scopecam_prefs"
        const val KEY_ROTATION_FLOAT = "camera_calibration_rotation"
        const val KEY_FLIP_HORIZONTAL = "camera_calibration_flip_h"
        const val KEY_FLIP_VERTICAL = "camera_calibration_flip_v"
        // Legacy key from v1.4 quarter-turn rotation button release.
        const val LEGACY_KEY_ROTATION_INT = "camera_rotation_degrees"

        val DEFAULT = CameraCalibration()

        fun normalizeDegrees(degrees: Float): Float {
            if (!degrees.isFinite()) return 0f
            var wrapped = degrees % 360f
            if (wrapped < 0f) wrapped += 360f
            if (wrapped >= 359.999f || wrapped < 0.001f) return 0f
            return wrapped
        }

        fun formatDegrees(degrees: Float): String {
            val normalized = normalizeDegrees(degrees)
            val rounded = normalized.roundToInt()
            return if (abs(normalized - rounded) < 0.05f) {
                "${rounded}°"
            } else {
                String.format(Locale.US, "%.1f°", normalized)
            }
        }

        fun formatInputValue(degrees: Float): String {
            val normalized = normalizeDegrees(degrees)
            val rounded = normalized.roundToInt()
            return if (abs(normalized - rounded) < 0.05f) {
                rounded.toString()
            } else {
                String.format(Locale.US, "%.1f", normalized)
            }
        }

        fun load(prefs: SharedPreferences): CameraCalibration {
            val rotation = if (prefs.contains(KEY_ROTATION_FLOAT)) {
                prefs.getFloat(KEY_ROTATION_FLOAT, 0f)
            } else {
                prefs.getInt(LEGACY_KEY_ROTATION_INT, 0).toFloat()
            }
            return CameraCalibration(
                rotationDegrees = normalizeDegrees(rotation),
                flipHorizontal = prefs.getBoolean(KEY_FLIP_HORIZONTAL, false),
                flipVertical = prefs.getBoolean(KEY_FLIP_VERTICAL, false),
            )
        }

        fun save(prefs: SharedPreferences, calibration: CameraCalibration) {
            val normalized = calibration.normalized()
            prefs.edit()
                .putFloat(KEY_ROTATION_FLOAT, normalized.rotationDegrees)
                .putBoolean(KEY_FLIP_HORIZONTAL, normalized.flipHorizontal)
                .putBoolean(KEY_FLIP_VERTICAL, normalized.flipVertical)
                .apply()
        }
    }
}
