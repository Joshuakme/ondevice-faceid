package dev.localml.faceid.sdk.internal.ml

import android.graphics.Bitmap
import java.io.Closeable
import java.nio.ByteBuffer

/** One embedding plus how long the forward pass took. */
internal class Embedding(val vector: FloatArray, val inferenceMs: Long)

/** What the frame pipeline needs from the model; an interface so session logic is testable without TFLite. */
internal interface EmbeddingEngine {
    /** Execution backend actually in use ("GPU" / "CPU xN"). */
    val backend: String

    /** Side of the model's square input tensor; the camera warp renders at this size. */
    val inputSize: Int

    /** Embeds an aligned face crop, or returns null once the engine has been closed. */
    fun embed(face: Bitmap): Embedding?

    /**
     * Lets [fill] write the model input tensor in place (RGB HWC float32, native order,
     * [inputSize]^2 * 3 floats), then runs inference. Returns null if the engine is closed or
     * [fill] returned false. [fill] must not keep a reference to the buffer.
     */
    fun embedPreprocessed(fill: (ByteBuffer) -> Boolean): Embedding?
}

/**
 * Serializes all access to a [FaceEmbedder].
 *
 * The TFLite [org.tensorflow.lite.Interpreter] (and the embedder's reused buffers) are not
 * thread-safe, but a client is used from two places: the session's analysis thread and
 * `FaceIdClient.extractTemplate` on `Dispatchers.Default`. A single lock is simpler and cheaper
 * than a dedicated inference thread at these call rates (one embed per camera frame at most).
 *
 * [close] takes the same lock, so it waits for an in-flight inference instead of freeing native
 * memory underneath it; afterwards [embed] returns null rather than crashing.
 */
internal class LockedEmbedder(private val embedder: FaceEmbedder) : EmbeddingEngine, Closeable {

    private val lock = Any()
    private var closed = false // guarded by lock

    override val backend: String get() = embedder.backend

    /** Dimension of the vectors produced by [embed]. */
    val embeddingSize: Int get() = embedder.embeddingSize

    override fun embed(face: Bitmap): Embedding? = synchronized(lock) {
        if (closed) return null
        val vector = embedder.embed(face)
        Embedding(vector, embedder.lastInferenceMs)
    }

    override val inputSize: Int get() = embedder.inputSize

    /**
     * [fill] runs *inside* the lock: the input buffer is shared with [embed] (the still-image
     * path on another thread), so writing it outside the lock could interleave two faces in one
     * tensor. Holding the lock for the warp costs well under a millisecond.
     */
    override fun embedPreprocessed(fill: (ByteBuffer) -> Boolean): Embedding? = synchronized(lock) {
        if (closed) return null
        val vector = embedder.embedPreprocessed(fill) ?: return null
        Embedding(vector, embedder.lastInferenceMs)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            embedder.close()
        }
    }
}
