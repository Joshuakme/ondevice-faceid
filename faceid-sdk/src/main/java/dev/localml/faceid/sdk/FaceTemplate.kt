package dev.localml.faceid.sdk

/**
 * Opaque biometric template (an L2-normalized face embedding).
 *
 * The vector is `internal` on purpose: face embeddings are biometric PII that cannot be rotated
 * if leaked and can enable cross-system linkage or template-inversion attacks, so the public API
 * offers no casual way to log, serialize or upload them. Compare templates with
 * [FaceIdClient.compare]. [toString] reveals only the dimension.
 */
public class FaceTemplate internal constructor(vector: FloatArray) {

    /** Defensive copy: callers inside the SDK cannot mutate a template after creation. */
    internal val vector: FloatArray = vector.copyOf()

    /** Number of components in the embedding (192 for the bundled MobileFaceNet). */
    public val dimension: Int get() = vector.size

    /** Returns `FaceTemplate(dimension=N)`; never the vector itself. */
    override fun toString(): String = "FaceTemplate(dimension=$dimension)"
}
