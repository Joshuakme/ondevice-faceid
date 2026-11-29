package dev.localml.faceid.sdk

import android.content.Context
import dev.localml.faceid.sdk.internal.FaceIdClientImpl

/**
 * Factory for [FaceIdClient] — the SDK's only entry point.
 *
 * Everything runs on-device: ML Kit face detection, a TFLite face-embedding model and an
 * encrypted local template store. The SDK makes no network calls and declares only the CAMERA
 * permission.
 *
 * Typical flow:
 * ```
 * val client = FaceId.create(context)                 // once, off the main thread internally
 * val session = client.startVerification(userId)
 * imageAnalysis.setAnalyzer(singleThreadExecutor, session.analyzer)
 * session.state.collect { state -> render(state) }    // until Completed / Failed
 * ```
 *
 * **Java interop**: the API is Kotlin-first (`suspend` functions and `StateFlow`). Java hosts
 * would need a thin adapter (e.g. callback- or `ListenableFuture`-based wrappers); one could be
 * added as a separate artifact without changing this API.
 */
public object FaceId {

    /** Semantic version of this SDK. */
    public const val VERSION: String = "1.0.0"

    /**
     * Loads the model and opens the template store. The model load (memory-map, interpreter and
     * optional GPU delegate creation, which can take hundreds of ms) runs on
     * `Dispatchers.Default`, so this is safe to call from the main thread.
     *
     * @param context any context; only the application context is retained.
     * @throws FaceIdException with [FaceIdError.ModelNotFound] if the asset is missing, or
     *   [FaceIdError.ModelLoadFailed] if it cannot be loaded.
     */
    public suspend fun create(context: Context, config: FaceIdConfig = FaceIdConfig()): FaceIdClient =
        FaceIdClientImpl.create(context.applicationContext, config)
}
