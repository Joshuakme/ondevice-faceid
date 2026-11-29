package dev.localml.faceid.sdk.internal.session

import dev.localml.faceid.sdk.FaceIdError
import dev.localml.faceid.sdk.FaceResult
import dev.localml.faceid.sdk.Guidance
import dev.localml.faceid.sdk.SessionState
import dev.localml.faceid.sdk.internal.camera.AnalysisResult
import dev.localml.faceid.sdk.internal.ml.FaceMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Enrollment: collect [FaceIdConfig.enrollmentSamples] embeddings of exactly one face, average
 * them into a template and persist it encrypted.
 *
 * - **Single face only**: frames with zero or several faces contribute nothing, otherwise a
 *   bystander could be enrolled.
 * - **Quality-gated**: the analyzer only embeds faces that are large and frontal enough, so
 *   poor frames never poison the stored template.
 * - **Spaced samples** ([SAMPLE_INTERVAL_MS] apart) give some pose / expression variety instead
 *   of N near-identical frames; averaging them lowers FRR without loosening the threshold.
 * - Embedding is enabled for the whole session (every frame is a candidate sample).
 */
internal class EnrollmentSession(
    host: SessionHost,
    private val userId: String,
) : BaseSession(host, SessionState.Searching(Guidance.NO_FACE)) {

    private val total = config.enrollmentSamples
    private val samples = ArrayList<FloatArray>(total) // guarded by lock
    private var lastSampleAtMs = 0L                     // guarded by lock
    private var committing = false                      // guarded by lock

    init {
        embeddingEnabled = true
    }

    override fun onFrame(result: AnalysisResult) {
        if (committing) return
        val guidance = guidanceFor(result.faces)
        val embedding = result.faces.singleOrNull()?.embedding
        if (embedding != null && (samples.isEmpty() || result.timestampMs - lastSampleAtMs >= SAMPLE_INTERVAL_MS)) {
            samples += embedding
            lastSampleAtMs = result.timestampMs
        }

        if (samples.size >= total) {
            commit()
        } else {
            transition(
                if (guidance == Guidance.HOLD_STILL) SessionState.Capturing(samples.size, total)
                else SessionState.Searching(guidance)
            )
        }
    }

    /** Called with [lock] held. Averages the samples and saves off the analysis thread. */
    private fun commit() {
        committing = true
        embeddingEnabled = false
        transition(SessionState.Capturing(total, total))
        // meanTemplate normalizes each sample, averages, then re-normalizes.
        val template = FaceMatcher.meanTemplate(samples.toList())
        scope.launch {
            val outcome: SessionState = try {
                host.saveTemplate(userId, template)
                SessionState.Completed(FaceResult.Enrolled(userId, total))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SessionState.Failed(FaceIdError.Internal(e))
            }
            synchronized(lock) { transition(outcome) }
        }
    }

    private companion object {
        const val SAMPLE_INTERVAL_MS = 300L
    }
}
