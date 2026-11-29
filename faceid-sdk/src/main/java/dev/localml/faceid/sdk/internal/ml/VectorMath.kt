package dev.localml.faceid.sdk.internal.ml

import kotlin.math.sqrt

/**
 * Pure-Kotlin vector helpers, kept free of Android imports so matching logic is JVM-testable.
 */
internal object VectorMath {

    /**
     * Returns a unit-length copy of [v]. Once embeddings are L2-normalized, cosine similarity
     * reduces to a dot product and Euclidean distance becomes a monotonic function of it,
     * so a single threshold means the same thing regardless of which metric is used.
     *
     * A zero vector is returned unchanged (as a copy) rather than producing NaNs.
     */
    fun l2Normalize(v: FloatArray): FloatArray {
        var sumSq = 0.0
        for (x in v) sumSq += x.toDouble() * x
        val norm = sqrt(sumSq)
        if (norm < 1e-12) return v.copyOf()
        val inv = (1.0 / norm).toFloat()
        return FloatArray(v.size) { v[it] * inv }
    }
}
