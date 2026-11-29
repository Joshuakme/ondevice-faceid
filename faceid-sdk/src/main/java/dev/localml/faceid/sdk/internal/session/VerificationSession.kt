package dev.localml.faceid.sdk.internal.session

import dev.localml.faceid.sdk.Challenge
import dev.localml.faceid.sdk.FaceIdError
import dev.localml.faceid.sdk.FaceResult
import dev.localml.faceid.sdk.Guidance
import dev.localml.faceid.sdk.SessionState
import dev.localml.faceid.sdk.internal.camera.AnalysisResult
import dev.localml.faceid.sdk.internal.ml.FaceMatcher
import dev.localml.faceid.sdk.internal.ml.LivenessChecker
import dev.localml.faceid.sdk.internal.ml.LivenessState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Verification: active liveness first, then matching of the same tracked face.
 *
 * 1. **Gallery check** (background, at [start]): fails fast with [FaceIdError.NotEnrolled] so the
 *    user is not put through liveness for nothing.
 * 2. **Liveness**: randomized challenge-response via [LivenessChecker]. Embedding is *disabled*
 *    here: liveness only needs detector landmarks / classification, which roughly halves per-frame
 *    work and battery.
 * 3. **Matching**: embedding enabled; [FaceIdConfig.verificationProbes] embeddings are averaged
 *    and compared 1:1 (claimed [userId]) or 1:N (all enrolled users).
 *
 * **Anti face-swap**: the face being matched must carry the detector `trackingId` of the face that
 * passed liveness, and a second face aborts the session. Without this, an attacker could pass
 * liveness live and then hold up a photo of the victim for the matching step.
 *
 * @param userId claimed identity for 1:1, or null for 1:N identification.
 * @param challenges liveness sequence (random in production; fixed in tests).
 */
internal class VerificationSession(
    host: SessionHost,
    private val userId: String?,
    challenges: List<Challenge>,
) : BaseSession(host, SessionState.Searching(Guidance.NO_FACE)) {

    private enum class Phase { LIVENESS, MATCHING }

    // All guarded by lock.
    private val checker = LivenessChecker(challenges, config.challengeTimeoutMs)
    private var phase = Phase.LIVENESS
    private var livenessTrackingId: Int? = null
    private var matchingStartMs = 0L
    private val probes = ArrayList<FloatArray>(config.verificationProbes)
    private var gallery: Map<String, FloatArray>? = null
    /** Probe computed before the gallery finished loading; matched as soon as it arrives. */
    private var pendingProbe: FloatArray? = null

    override fun start() {
        scope.launch {
            val all = try {
                host.loadGallery()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                synchronized(lock) { fail(FaceIdError.Internal(e)) }
                return@launch
            }
            // 1:1 narrows the gallery to the claimed user so nobody else can be "matched".
            val candidates = if (userId == null) all else all[userId]?.let { mapOf(userId to it) }.orEmpty()
            synchronized(lock) {
                if (candidates.isEmpty()) {
                    fail(FaceIdError.NotEnrolled(userId))
                } else {
                    gallery = candidates
                    pendingProbe?.let { complete(it, candidates) }
                }
            }
        }
    }

    override fun onFrame(result: AnalysisResult) {
        when (phase) {
            Phase.LIVENESS -> onLivenessFrame(result)
            Phase.MATCHING -> onMatchingFrame(result)
        }
    }

    private fun onLivenessFrame(result: AnalysisResult) {
        val face = result.faces.largest()
        when (val ls = checker.update(face?.signals, result.faces.size, result.timestampMs)) {
            is LivenessState.InProgress -> transition(
                if (result.faces.isEmpty()) SessionState.Searching(Guidance.NO_FACE)
                else SessionState.Liveness(ls.challenge, ls.step, ls.total)
            )
            LivenessState.Passed -> {
                phase = Phase.MATCHING
                livenessTrackingId = face?.trackingId
                matchingStartMs = result.timestampMs
                embeddingEnabled = true // takes effect from the next frame
                transition(SessionState.Matching)
            }
            is LivenessState.Failed -> fail(
                when (ls.kind) {
                    LivenessState.Failed.Kind.MULTIPLE_FACES -> FaceIdError.MultipleFaces
                    LivenessState.Failed.Kind.TIMEOUT -> FaceIdError.Timeout
                }
            )
        }
    }

    private fun onMatchingFrame(result: AnalysisResult) {
        if (pendingProbe != null) return // probe done; waiting for the gallery
        // Bounded so a user who never returns to a frontal pose (quality gate) cannot stall forever.
        if (result.timestampMs - matchingStartMs > config.challengeTimeoutMs) return fail(FaceIdError.Timeout)
        if (result.faces.size > 1) return fail(FaceIdError.MultipleFaces)
        val face = result.faces.singleOrNull() ?: return
        val expected = livenessTrackingId
        if (expected != null && face.trackingId != null && face.trackingId != expected) {
            return fail(FaceIdError.FaceChanged)
        }
        val embedding = face.embedding ?: return // quality gate rejected it, or toggle not applied yet
        probes += embedding
        if (probes.size < config.verificationProbes) return

        embeddingEnabled = false
        val probe = FaceMatcher.meanTemplate(probes.toList())
        val loaded = gallery
        if (loaded == null) pendingProbe = probe else complete(probe, loaded)
    }

    /** Called with [lock] held. [candidates] is non-empty. */
    private fun complete(probe: FloatArray, candidates: Map<String, FloatArray>) {
        val threshold = config.matchThreshold
        val result = if (userId != null) {
            val similarity = FaceMatcher.cosine(probe, candidates.getValue(userId))
            FaceResult.Verified(userId, similarity, similarity >= threshold)
        } else {
            val best = checkNotNull(FaceMatcher.identify(probe, candidates, threshold))
            // On a reject, do not disclose who the nearest enrolled identity was.
            FaceResult.Verified(if (best.accepted) best.name else null, best.similarity, best.accepted)
        }
        transition(SessionState.Completed(result))
    }
}
