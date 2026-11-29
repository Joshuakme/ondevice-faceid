package dev.localml.faceid.sdk

import android.graphics.Bitmap
import java.io.Closeable

/**
 * Entry point for on-device face enrollment and verification, created by [FaceId.create].
 *
 * A client owns the loaded embedding model (memory-mapped, possibly with a GPU delegate) and the
 * encrypted template store. Create it once (e.g. in a ViewModel or app-scoped container), reuse
 * it across sessions, and [close] it when done to release native memory. All members are safe
 * to call from any thread; `suspend` functions are main-safe.
 *
 * **Sessions**: only one session is active per client, because the model runs on a single
 * inference path. Starting a new session cancels the previous one (it ends with
 * [FaceIdError.Cancelled]).
 *
 * After [close], session-starting and inference calls throw [IllegalStateException].
 */
public interface FaceIdClient : Closeable {

    /** The configuration this client was created with. */
    public val config: FaceIdConfig

    /** What was actually loaded (backend, embedding size), useful for diagnostics and HUDs. */
    public val runtimeInfo: RuntimeInfo

    /** Encrypted on-device store of enrolled templates. */
    public val templates: TemplateStore

    /**
     * Starts enrolling [userId]: captures [FaceIdConfig.enrollmentSamples] quality-gated samples
     * of a single face, averages them into one template and stores it encrypted (replacing any
     * existing template for that id). Ends with [FaceResult.Enrolled].
     *
     * Only one active session per client (single inference thread); starting a new one cancels
     * the previous.
     *
     * @throws IllegalArgumentException if [userId] is blank.
     */
    public fun startEnrollment(userId: String): FaceSession

    /**
     * Starts verification: randomized active-liveness challenges, then
     * [FaceIdConfig.verificationProbes] embeddings of the *same tracked face* are averaged and
     * compared. Ends with [FaceResult.Verified] (which may be a non-match) or a [FaceIdError].
     *
     * Only one active session per client (single inference thread); starting a new one cancels
     * the previous.
     *
     * @param userId non-null for 1:1 verification against that user's template; `null` for 1:N
     *   identification over all enrolled users. Fails with [FaceIdError.NotEnrolled] if there is
     *   nothing to compare against.
     */
    public fun startVerification(userId: String? = null): FaceSession

    /**
     * Extracts a template from a still image (e.g. an ID-document photo) for use with [compare].
     * Runs on `Dispatchers.Default`. No liveness is performed: a still image proves nothing
     * about presence, so never treat a match against it as a verified live user on its own.
     *
     * @throws FaceIdException with [FaceIdError.NoFaceInImage] or [FaceIdError.MultipleFaces].
     */
    public suspend fun extractTemplate(bitmap: Bitmap): FaceTemplate

    /**
     * Cosine similarity of two templates in [-1, 1]; compare against [FaceIdConfig.matchThreshold].
     *
     * @throws IllegalArgumentException if the templates have different dimensions (different models).
     */
    public fun compare(a: FaceTemplate, b: FaceTemplate): Float

    /**
     * Cancels the active session and releases the model. Waits for an in-flight inference to
     * finish first, so it never frees native memory under a running interpreter. Idempotent.
     */
    override fun close()
}

/**
 * Diagnostics about a loaded [FaceIdClient].
 *
 * @property backend inference backend actually in use, e.g. "GPU" or "CPU x4".
 * @property embeddingSize dimension of produced templates (read from the model).
 * @property modelAssetPath asset path the model was loaded from.
 * @property sdkVersion [FaceId.VERSION] of the SDK that created the client.
 * @property preprocessing camera-frame preprocessing actually in use: "native C++" or "Kotlin"
 *   (see [FaceIdConfig.preprocessing]).
 */
public data class RuntimeInfo(
    val backend: String,
    val embeddingSize: Int,
    val modelAssetPath: String,
    val sdkVersion: String,
    val preprocessing: String,
)
