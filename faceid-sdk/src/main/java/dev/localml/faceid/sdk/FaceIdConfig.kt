package dev.localml.faceid.sdk

/**
 * Immutable configuration for a [FaceIdClient]. All values are validated on construction, so an
 * invalid config fails fast at the call site instead of deep inside a camera callback.
 *
 * @property matchThreshold cosine-similarity acceptance threshold in `(0, 1]`. This is the
 *   FAR/FRR operating point: raising it lowers the false-accept rate (account takeover risk) at
 *   the cost of more false rejects. 0.70 is a conservative start for MobileFaceNet on aligned
 *   crops; production systems pick it from a ROC curve at a target FAR (e.g. 1e-4) on
 *   representative data, and must re-tune it whenever the model or preprocessing changes.
 * @property enrollmentSamples embeddings averaged into one enrollment template (more samples
 *   = more stable template, slower enrollment).
 * @property verificationProbes embeddings averaged into the probe compared during verification.
 * @property livenessChallengeCount random, distinct active-liveness challenges per verification,
 *   in `1..Challenge.entries.size`.
 * @property challengeTimeoutMs time allowed per liveness challenge (also bounds the matching
 *   phase), in milliseconds.
 * @property acceleration inference backend preference; see [Acceleration].
 * @property preprocessing camera-frame preprocessing implementation; see [Preprocessing]. Both
 *   implementations produce the same tensor, so this never affects match scores.
 * @property modelAssetPath path of the `.tflite` embedding model inside the merged APK assets.
 *   The model must be stored uncompressed (`noCompress += "tflite"`) because it is memory-mapped.
 */
public data class FaceIdConfig(
    val matchThreshold: Float = 0.70f,
    val enrollmentSamples: Int = 5,
    val verificationProbes: Int = 3,
    val livenessChallengeCount: Int = 2,
    val challengeTimeoutMs: Long = 8_000,
    val acceleration: Acceleration = Acceleration.AUTO,
    val preprocessing: Preprocessing = Preprocessing.AUTO,
    // Namespaced asset folder so the SDK's model cannot collide with a host app's own assets.
    val modelAssetPath: String = "faceid/mobilefacenet.tflite",
) {
    init {
        require(matchThreshold > 0f && matchThreshold <= 1f) {
            "matchThreshold must be in (0, 1], was $matchThreshold"
        }
        require(enrollmentSamples >= 1) { "enrollmentSamples must be >= 1, was $enrollmentSamples" }
        require(verificationProbes >= 1) { "verificationProbes must be >= 1, was $verificationProbes" }
        require(livenessChallengeCount in 1..Challenge.entries.size) {
            "livenessChallengeCount must be in 1..${Challenge.entries.size}, was $livenessChallengeCount"
        }
        require(challengeTimeoutMs > 0) { "challengeTimeoutMs must be > 0, was $challengeTimeoutMs" }
        require(modelAssetPath.isNotBlank()) { "modelAssetPath must not be blank" }
    }
}

/** Inference backend preference for the embedding model. The backend actually used is reported in [RuntimeInfo.backend]. */
public enum class Acceleration {
    /** GPU delegate if the device is on TFLite's GPU compatibility allow-list, otherwise multi-threaded CPU + XNNPACK. */
    AUTO,

    /** Always attempt the GPU delegate (even off the allow-list); falls back to CPU if delegate creation fails. */
    GPU,

    /** Multi-threaded CPU + XNNPACK only. Most predictable latency across devices. */
    CPU,
}

/**
 * How camera frames are turned into the model's input tensor. Both implementations run the same
 * single fused pass over the raw YUV_420_888 frame (rotation + eye alignment + crop + resize +
 * YUV->RGB + normalization, with no Bitmap allocations) and produce the same tensor to within
 * float rounding; they differ only in speed. The implementation actually used is reported in
 * [RuntimeInfo.preprocessing] and the per-frame cost in [FrameInfo.preprocessMs].
 */
public enum class Preprocessing {
    /** Native C++ (JNI) if `libfaceid_native.so` loaded on this device, otherwise Kotlin. */
    AUTO,

    /** Prefer native C++; if the library is unavailable, logs a warning and falls back to Kotlin. */
    NATIVE,

    /** Always the pure-Kotlin implementation (useful for A/B timing or ruling out native issues). */
    KOTLIN,
}