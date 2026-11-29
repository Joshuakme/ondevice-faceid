package dev.localml.faceid.sdk

import android.graphics.Rect
import androidx.camera.core.ImageAnalysis
import kotlinx.coroutines.flow.StateFlow

/**
 * One enrollment or verification attempt, driven by camera frames the host feeds into [analyzer].
 *
 * The SDK never opens the camera: the host keeps full control of CameraX (lifecycle, preview,
 * resolution, which other use cases are bound) and just attaches [analyzer]. A session is
 * single-use: once [state] reaches [SessionState.Completed] or [SessionState.Failed] it stops
 * processing frames; start a new session to try again.
 *
 * Obtain one from [FaceIdClient.startEnrollment] or [FaceIdClient.startVerification].
 */
public interface FaceSession {

    /**
     * Analyzer to bind to the host's own CameraX [ImageAnalysis] use case.
     *
     * Required configuration: front camera, `ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST` and
     * `ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888` (~640x480 is plenty). It must be set with
     * a **single-thread executor** (e.g. `Executors.newSingleThreadExecutor()`): frames are
     * processed synchronously and in order, which provides natural backpressure and keeps the
     * session's state machine sequential. Never use the main executor; inference would block the UI.
     */
    public val analyzer: ImageAnalysis.Analyzer

    /** Current step of the flow. Starts at [SessionState.Searching]; ends in [SessionState.Completed] or [SessionState.Failed]. */
    public val state: StateFlow<SessionState>

    /**
     * Latest per-frame detection info for overlays and performance HUDs; `null` before the first
     * frame. Updated on every analyzed frame, so collect it with a lifecycle-aware collector.
     */
    public val frames: StateFlow<FrameInfo?>

    /**
     * Stops the session: [state] becomes `Failed(FaceIdError.Cancelled)`, embedding stops and
     * subsequent frames are ignored. No-op if the session already finished. Safe to call from
     * any thread. A template whose save was already in flight when cancelling enrollment may
     * still be persisted; check [FaceIdClient.templates] if that matters.
     */
    public fun cancel()
}

/** State machine of a [FaceSession]. Terminal states are [Completed] and [Failed]. */
public sealed interface SessionState {

    /** Waiting for a single, usable face; [guidance] tells the user what to fix. */
    public data class Searching(val guidance: Guidance) : SessionState

    /** Enrollment only: [collected] of [total] good samples captured so far. */
    public data class Capturing(val collected: Int, val total: Int) : SessionState

    /** Verification only: the user must perform [challenge]; [step] is 1-based out of [total]. */
    public data class Liveness(val challenge: Challenge, val step: Int, val total: Int) : SessionState

    /** Verification only: liveness passed; collecting probe embeddings and comparing. */
    public data object Matching : SessionState

    /** Terminal: the flow finished with [result]. A completed verification may still be a non-match. */
    public data class Completed(val result: FaceResult) : SessionState

    /** Terminal: the flow was aborted because of [error]. */
    public data class Failed(val error: FaceIdError) : SessionState
}

/** What the user should do to get a usable frame. */
public enum class Guidance {
    /** No face detected. */
    NO_FACE,

    /** More than one face in frame; only the person being verified should be visible. */
    MULTIPLE_FACES,

    /** Face too small for a reliable embedding. */
    MOVE_CLOSER,

    /** Head turned too far sideways for a reliable embedding. */
    LOOK_STRAIGHT,

    /** Face is usable; keep still while samples are captured. */
    HOLD_STILL,
}

/**
 * An active-liveness action. A random, distinct sequence is drawn per verification so a
 * pre-recorded video is unlikely to perform the right actions in the right order in time.
 *
 * @property prompt default English instruction; hosts may localize by switching on the enum instead.
 */
public enum class Challenge(public val prompt: String) {
    /** Full open-closed-open eye cycle (a photo with closed eyes does not pass). */
    BLINK("Blink your eyes"),

    /** Turn the head to the user's left after first facing the camera. */
    TURN_LEFT("Turn your head left"),

    /** Turn the head to the user's right after first facing the camera. */
    TURN_RIGHT("Turn your head right"),

    /** Smile. */
    SMILE("Smile"),
}

/** Successful outcome of a session. */
public sealed interface FaceResult {

    /** An encrypted template for [userId] was stored, averaged from [samples] embeddings. Replaces any previous template. */
    public data class Enrolled(val userId: String, val samples: Int) : FaceResult

    /**
     * Liveness passed and the probe was compared.
     *
     * @property userId for 1:1 verification, the claimed user; for 1:N identification, the
     *   matched user, or `null` when nobody cleared the threshold (the nearest identity is
     *   deliberately not disclosed on a reject).
     * @property similarity cosine similarity of the probe to the claimed / best template, in [-1, 1].
     * @property matched whether [similarity] cleared [FaceIdConfig.matchThreshold].
     */
    public data class Verified(val userId: String?, val similarity: Float, val matched: Boolean) : FaceResult
}

/**
 * Detection snapshot for one analyzed frame.
 *
 * @property imageWidth upright (rotation-applied) analysis image width; [FaceBox.bounds] uses this space.
 * @property imageHeight upright analysis image height.
 * @property faces all detected faces (may be empty).
 * @property fps smoothed analysis throughput.
 * @property detectMs face-detection latency for this frame.
 * @property embedMs embedding inference latency for this frame, or 0 if no embedding ran.
 * @property preprocessMs time spent turning the camera frame into the model input (the fused
 *   YUV warp + normalization) for this frame; 0 if no embedding ran. Whole milliseconds,
 *   truncated, so the native path typically reads 0.
 * @property backend inference backend in use (e.g. "GPU", "CPU x4").
 */
public data class FrameInfo(
    val imageWidth: Int,
    val imageHeight: Int,
    val faces: List<FaceBox>,
    val fps: Float,
    val detectMs: Long,
    val embedMs: Long,
    val preprocessMs: Long,
    val backend: String,
)

/**
 * A detected face. Map [bounds] to view space with [CoordinateMapper.toView].
 *
 * @property bounds face box in upright analysis-image coordinates.
 * @property trackingId detector tracking id, stable while the same face stays in view; `null` if unavailable.
 */
public data class FaceBox(val bounds: Rect, val trackingId: Int?)
