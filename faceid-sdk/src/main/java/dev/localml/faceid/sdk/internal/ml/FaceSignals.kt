package dev.localml.faceid.sdk.internal.ml

/**
 * Per-frame facial signals consumed by [LivenessChecker].
 *
 * Deliberately a plain data class with no ML Kit types so that the liveness state machine
 * stays pure Kotlin and can be unit-tested on the JVM with synthetic frame sequences.
 *
 * @property leftEyeOpen probability [0,1] the subject's left eye is open, or null if not classified.
 * @property rightEyeOpen probability [0,1] the subject's right eye is open, or null if not classified.
 * @property smiling probability [0,1] the subject is smiling, or null if not classified.
 * @property yaw head rotation around the vertical axis in degrees (ML Kit `headEulerAngleY`).
 * @property pitch head rotation around the horizontal axis in degrees (ML Kit `headEulerAngleX`).
 * @property roll in-plane head rotation in degrees (ML Kit `headEulerAngleZ`).
 */
internal data class FaceSignals(
    val leftEyeOpen: Float?,
    val rightEyeOpen: Float?,
    val smiling: Float?,
    val yaw: Float,
    val pitch: Float,
    val roll: Float,
)
