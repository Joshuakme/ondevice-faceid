package dev.localml.faceid.sdk

/**
 * Every failure the SDK reports, as a closed hierarchy so hosts can `when` over it exhaustively
 * and map each case to their own UX / risk policy (retry, step-up to document check, block).
 *
 * Errors surface in two ways: as [SessionState.Failed] for camera sessions, and wrapped in
 * [FaceIdException] for suspend calls ([FaceId.create], [FaceIdClient.extractTemplate]).
 *
 * @property message human-readable English description, intended for logs rather than end users.
 */
public sealed class FaceIdError(public val message: String) {

    /** The model asset was not found at [FaceIdConfig.modelAssetPath] in the merged APK assets. */
    public data object ModelNotFound : FaceIdError("Face model asset not found")

    /**
     * The model exists but could not be loaded (corrupt file, unsupported ops, or stored
     * compressed so it cannot be memory-mapped).
     */
    public data class ModelLoadFailed(val cause: Throwable) :
        FaceIdError("Failed to load face model: ${cause.message ?: cause.javaClass.simpleName}")

    /** An active-liveness check rejected the subject. [reason] is diagnostic text for logs. */
    public data class LivenessFailed(val reason: String) : FaceIdError("Liveness check failed: $reason")

    /** A liveness challenge (or the matching phase that follows it) was not completed in time. */
    public data object Timeout : FaceIdError("Timed out waiting for the user")

    /** More than one face was in frame during verification, so the subject is ambiguous. */
    public data object MultipleFaces : FaceIdError("More than one face in frame")

    /**
     * The tracked face changed between the liveness check and matching: someone passed liveness
     * live and a different face (e.g. a photo) was then presented for matching.
     */
    public data object FaceChanged : FaceIdError("Face changed after the liveness check")

    /**
     * Verification was requested but there is nothing to compare against: [userId] has no
     * template, or (when [userId] is null, i.e. 1:N identification) nobody is enrolled.
     */
    public data class NotEnrolled(val userId: String?) :
        FaceIdError(if (userId != null) "User '$userId' is not enrolled" else "No users are enrolled")

    /** [FaceIdClient.extractTemplate] found no usable face in the image. */
    public data object NoFaceInImage : FaceIdError("No face found in image")

    /** The session was cancelled by the host, or replaced by a newer session. */
    public data object Cancelled : FaceIdError("Session cancelled")

    /** Unexpected failure (I/O, Keystore, native crash surfaced as an exception). */
    public data class Internal(val cause: Throwable) :
        FaceIdError("Internal error: ${cause.message ?: cause.javaClass.simpleName}")
}

/**
 * Exception thrown by the SDK's suspend functions. Carries the typed [error]; the underlying
 * throwable (if any) is exposed as [cause] for logging and crash reporting.
 *
 * @property error the typed reason; prefer matching on this over parsing [message].
 */
public class FaceIdException(public val error: FaceIdError) : Exception(error.message, error.causeOrNull())

private fun FaceIdError.causeOrNull(): Throwable? = when (this) {
    is FaceIdError.ModelLoadFailed -> cause
    is FaceIdError.Internal -> cause
    else -> null
}
