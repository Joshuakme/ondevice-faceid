package dev.localml.faceid.sdk.internal.session

import androidx.camera.core.ImageAnalysis
import dev.localml.faceid.sdk.FaceBox
import dev.localml.faceid.sdk.FaceIdConfig
import dev.localml.faceid.sdk.FaceIdError
import dev.localml.faceid.sdk.FaceSession
import dev.localml.faceid.sdk.FrameInfo
import dev.localml.faceid.sdk.Guidance
import dev.localml.faceid.sdk.SessionState
import dev.localml.faceid.sdk.internal.camera.AnalysisResult
import dev.localml.faceid.sdk.internal.camera.DetectedFace
import dev.localml.faceid.sdk.internal.camera.FaceAnalyzer
import dev.localml.faceid.sdk.internal.camera.QualityGate
import dev.localml.faceid.sdk.internal.ml.EmbeddingEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * What a session needs from its client. An interface (rather than the concrete client) so the
 * session state machines can be unit-tested on the JVM with an in-memory fake.
 */
internal interface SessionHost {
    val config: FaceIdConfig
    val engine: EmbeddingEngine

    /** True to warp camera frames with libfaceid_native, false for the Kotlin implementation. */
    val nativePreprocessing: Boolean

    /** Parent scope for session background work (template I/O). Cancelled when the client closes. */
    val scope: CoroutineScope

    /** All enrolled templates (decrypted copies). Main-safe. */
    suspend fun loadGallery(): Map<String, FloatArray>

    /** Stores (or replaces) [template] for [userId], encrypted. Main-safe. */
    suspend fun saveTemplate(userId: String, template: FloatArray)
}

/**
 * Shared plumbing for enrollment and verification sessions.
 *
 * **Threading**: frames arrive on the host's single analysis thread; [cancel] can arrive on any
 * thread and background I/O completes on `Dispatchers.IO`. All state-machine fields of subclasses
 * are therefore guarded by [lock]: it is never held across I/O or inference, only around small
 * in-memory transitions, so contention with a 30 fps analysis thread is negligible. Published
 * state goes through [MutableStateFlow], which is itself thread-safe.
 *
 * **Lifecycle**: once a terminal state ([SessionState.Completed] / [SessionState.Failed]) is
 * published, every later transition is ignored, embedding is disabled, background work is
 * cancelled and the detector is released. This "first terminal state wins" rule makes races
 * such as cancel-vs-complete deterministic.
 */
internal abstract class BaseSession(
    protected val host: SessionHost,
    initial: SessionState,
) : FaceSession {

    protected val lock: Any = Any()
    protected val config: FaceIdConfig get() = host.config

    private val _state = MutableStateFlow(initial)
    final override val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _frames = MutableStateFlow<FrameInfo?>(null)
    final override val frames: StateFlow<FrameInfo?> = _frames.asStateFlow()

    /** Polled by the analyzer each frame; only pay for inference while a phase needs embeddings. */
    @Volatile
    protected var embeddingEnabled: Boolean = false

    /** Child of the client scope: cancelling the session never cancels the client or other sessions. */
    protected val scope: CoroutineScope =
        CoroutineScope(host.scope.coroutineContext + SupervisorJob(host.scope.coroutineContext[Job]))

    // Created lazily so the ML Kit detector is only allocated if the host actually binds the
    // analyzer (and so session logic stays testable without ML Kit).
    private val frameAnalyzer: Lazy<FaceAnalyzer> = lazy {
        FaceAnalyzer(
            engine = host.engine,
            nativePreprocessing = host.nativePreprocessing,
            embeddingEnabled = { embeddingEnabled },
            onResult = ::onAnalysis,
        ).also {
            if (isTerminal) it.close()
        }
    }

    final override val analyzer: ImageAnalysis.Analyzer get() = frameAnalyzer.value

    protected val isTerminal: Boolean get() = _state.value.isTerminal

    /** Called by the client right after construction; kicks off any background preparation. */
    internal open fun start() = Unit

    final override fun cancel() {
        synchronized(lock) { fail(FaceIdError.Cancelled) }
    }

    /** Frame entry point (analysis thread). Internal so tests can drive the state machine directly. */
    internal fun onAnalysis(result: AnalysisResult) {
        synchronized(lock) {
            if (isTerminal) return
            _frames.value = result.toFrameInfo()
            try {
                onFrame(result)
            } catch (e: Exception) {
                fail(FaceIdError.Internal(e))
            }
        }
    }

    /** Handles one frame. Called with [lock] held and only while not terminal. */
    protected abstract fun onFrame(result: AnalysisResult)

    /** Publishes [next] unless already terminal. Call with [lock] held. */
    protected fun transition(next: SessionState) {
        if (isTerminal) return
        _state.value = next
        if (next.isTerminal) release()
    }

    protected fun fail(error: FaceIdError): Unit = transition(SessionState.Failed(error))

    private fun release() {
        embeddingEnabled = false
        scope.cancel()
        if (frameAnalyzer.isInitialized()) frameAnalyzer.value.close()
    }

    /** User guidance for the current frame, using the same thresholds as the embedding quality gate. */
    protected fun guidanceFor(faces: List<DetectedFace>): Guidance {
        val face = when (faces.size) {
            0 -> return Guidance.NO_FACE
            1 -> faces[0]
            else -> return Guidance.MULTIPLE_FACES
        }
        return when {
            face.boundingBox.width() < QualityGate.MIN_EMBED_FACE_PX -> Guidance.MOVE_CLOSER
            abs(face.signals.yaw) > QualityGate.MAX_EMBED_YAW -> Guidance.LOOK_STRAIGHT
            else -> Guidance.HOLD_STILL
        }
    }

    private fun AnalysisResult.toFrameInfo() = FrameInfo(
        imageWidth = imageWidth,
        imageHeight = imageHeight,
        faces = faces.map { FaceBox(it.boundingBox, it.trackingId) },
        fps = fps,
        detectMs = detectMs,
        embedMs = embedMs,
        preprocessMs = preprocessMs,
        backend = backend,
    )

    protected companion object {
        val SessionState.isTerminal: Boolean
            get() = this is SessionState.Completed || this is SessionState.Failed

        fun List<DetectedFace>.largest(): DetectedFace? =
            maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
    }
}
