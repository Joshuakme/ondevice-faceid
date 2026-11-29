package dev.localml.faceid.sdk.internal.ml

import kotlin.math.sqrt

/**
 * 1:N identification over enrolled templates. Pure Kotlin (no Android imports) so it is covered
 * by plain JVM unit tests.
 *
 * Gallery sizes in this app are tiny (a handful of enrolled users), so a linear scan is optimal.
 * At scale (thousands+), you would switch to an ANN index or do 1:1 verification against a
 * claimed identity instead.
 */
internal object FaceMatcher {

    /**
     * Cosine-similarity acceptance threshold.
     *
     * Threshold choice is a FAR/FRR trade-off:
     * - **Raising** it lowers the False Accept Rate (impostor accepted) but raises the False
     *   Reject Rate (genuine user rejected).
     * - **Lowering** it does the opposite.
     *
     * For identity verification / risk control a false accept is the costly error (account
     * takeover), so production systems pick the operating point from a ROC curve at a target FAR
     * (e.g. 1e-4 or 1e-5) measured on a representative, demographically balanced dataset, then
     * accept the resulting FRR, often with a step-up flow (document check, manual review) for
     * borderline scores. 0.70 is a conservative starting point for MobileFaceNet-class models on
     * aligned crops; it must be re-tuned whenever the model, alignment or preprocessing changes.
     */
    const val DEFAULT_THRESHOLD = 0.70f

    /** Cosine similarity in [-1, 1]. Returns 0 if either vector has zero length. */
    fun cosine(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "Dimension mismatch: ${a.size} vs ${b.size}" }
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i].toDouble() * b[i]
            na += a[i].toDouble() * a[i]
            nb += b[i].toDouble() * b[i]
        }
        val denom = sqrt(na) * sqrt(nb)
        return if (denom < 1e-12) 0f else (dot / denom).toFloat()
    }

    /** Euclidean (L2) distance. For unit vectors: d^2 = 2 - 2*cosine. */
    fun euclidean(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "Dimension mismatch: ${a.size} vs ${b.size}" }
        var sum = 0.0
        for (i in a.indices) {
            val d = a[i].toDouble() - b[i]
            sum += d * d
        }
        return sqrt(sum).toFloat()
    }

    /**
     * Builds an enrollment template as the normalized mean of several normalized samples.
     * Averaging over multiple frames (slight pose/lighting variation) gives a more stable
     * template than any single frame, which lowers FRR without loosening the threshold.
     */
    fun meanTemplate(samples: List<FloatArray>): FloatArray {
        require(samples.isNotEmpty()) { "Need at least one sample" }
        val dim = samples[0].size
        val acc = FloatArray(dim)
        for (s in samples) {
            require(s.size == dim) { "Dimension mismatch: ${s.size} vs $dim" }
            val n = VectorMath.l2Normalize(s)
            for (i in 0 until dim) acc[i] += n[i]
        }
        return VectorMath.l2Normalize(acc)
    }

    /**
     * Result of [identify].
     * @property similarity cosine similarity to the best-matching template.
     * @property accepted whether [similarity] cleared the threshold.
     */
    data class Match(val name: String, val similarity: Float, val accepted: Boolean)

    /**
     * Finds the closest enrolled template to [probe]. The best candidate is always returned
     * (with `accepted = false` when below [threshold]) so the UI can show the score; callers
     * must check [Match.accepted] before treating it as a positive identification.
     *
     * @return null if the gallery is empty.
     */
    fun identify(
        probe: FloatArray,
        gallery: Map<String, FloatArray>,
        threshold: Float = DEFAULT_THRESHOLD,
    ): Match? {
        var bestName: String? = null
        var bestSim = Float.NEGATIVE_INFINITY
        for ((name, template) in gallery) {
            val sim = cosine(probe, template)
            if (sim > bestSim) {
                bestSim = sim
                bestName = name
            }
        }
        return bestName?.let { Match(it, bestSim, bestSim >= threshold) }
    }
}
