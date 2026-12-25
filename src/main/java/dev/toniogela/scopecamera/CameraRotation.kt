package dev.toniogela.scopecamera

/**
 * Normalizes and steps camera rotation angles in 90-degree increments, and holds
 * SharedPreferences keys for persisting the user's preferred rotation across launches.
 */
object CameraRotation {
    const val PREFS_NAME = "scopecam_prefs"
    const val KEY_ROTATION_DEGREES = "camera_rotation_degrees"

    fun normalize(degrees: Int): Int {
        val wrapped = ((degrees % 360) + 360) % 360
        return when {
            wrapped < 45 || wrapped >= 315 -> 0
            wrapped < 135 -> 90
            wrapped < 225 -> 180
            else -> 270
        }
    }

    fun rotateRight(currentDegrees: Int): Int = (normalize(currentDegrees) + 90) % 360

    fun rotateLeft(currentDegrees: Int): Int = (normalize(currentDegrees) + 270) % 360

    fun swapsDimensions(degrees: Int): Boolean {
        val normalized = normalize(degrees)
        return normalized == 90 || normalized == 270
    }
}
