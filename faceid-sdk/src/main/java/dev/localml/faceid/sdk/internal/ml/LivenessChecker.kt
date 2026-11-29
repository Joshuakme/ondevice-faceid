package dev.localml.faceid.sdk.internal.ml

import dev.localml.faceid.sdk.Challenge
import kotlin.math.abs
import kotlin.random.Random

/** Observable state of a liveness session. [Passed] and [Failed] are terminal until [LivenessChecker.reset]. */
internal sealed interface LivenessState {
    /** Waiting for [challenge]; [step] is 1-based out of [total]. */
    data class InProgress(val challenge: Challenge, val step: Int, val total: Int) : LivenessState
    data object Passed : LivenessState

    /** [kind] is machine-readable (mapped to a public error); [reason] is for logs / debugging. */
    data class Failed(val reason: String, val kind: Kind) : LivenessState {
        enum class Kind { MULTIPLE_FACES, TIMEOUT }
    }
}

/**
 * Active liveness detection as a challenge-response state machine.
 *
 * **Why randomized challenges**: a static photo cannot blink or turn, and a pre-recorded video
 * only succeeds if it happens to perform the right actions in the right order within each
 * timeout. Drawing the sequence at random per session (from [randomChallenges]) makes replaying
 * a captured session impractical.
 *
 * **Limits (be honest about the threat model)**: this does not stop 3D masks, a live accomplice,
 * or real-time deepfakes injected via a virtual camera / hooked camera HAL. Next steps for a
 * production risk-control stack: a passive anti-spoofing model (e.g. MiniFASNet, texture/moiré
 * and depth cues) run on the same frames, camera-injection checks (emulator / root / hook
 * detection, Play Integrity attestation), and server-side binding of the result to a nonce so
 * the client verdict cannot simply be forged.
 *
 * Pure Kotlin and driven by explicit timestamps, so it is deterministic and JVM-testable.
 * Not thread-safe: call [update] from one thread (the analysis thread).
 *
 * @param challenges ordered challenges to complete; must be non-empty.
 * @param timeoutMs maximum time allowed per challenge.
 */
internal class LivenessChecker(
    private val challenges: List<Challenge> = randomChallenges(),
    private val timeoutMs: Long = 8000,
) {
    init {
        require(challenges.isNotEmpty()) { "At least one challenge required" }
    }

    private enum class BlinkPhase { WAIT_OPEN, WAIT_CLOSED, WAIT_REOPEN }

    private var index = 0
    private var challengeStartMs: Long? = null
    private var blinkPhase = BlinkPhase.WAIT_OPEN
    /** Head-turn challenges only count after the head has been seen near-frontal. */
    private var sawFrontal = false

    /** Current state; also returned by [update]. */
    var state: LivenessState = inProgress()
        private set

    /**
     * Feeds one analyzed frame into the state machine.
     *
     * @param signals signals of the primary face, or null if no face was found in this frame.
     * @param faceCount number of faces detected in the frame.
     * @param timestampMs monotonic frame timestamp (e.g. `SystemClock.elapsedRealtime()`).
     */
    fun update(signals: FaceSignals?, faceCount: Int, timestampMs: Long): LivenessState {
        if (state !is LivenessState.InProgress) return state

        val start = challengeStartMs ?: timestampMs.also { challengeStartMs = it }
        val challenge = challenges[index]

        // A second face means someone could be holding a photo/screen next to the real user,
        // or a bystander is being verified: abort rather than guess which face to trust.
        if (faceCount > 1) return fail("Multiple faces", LivenessState.Failed.Kind.MULTIPLE_FACES)
        if (timestampMs - start > timeoutMs) {
            return fail("Timed out: ${challenge.prompt}", LivenessState.Failed.Kind.TIMEOUT)
        }
        if (signals == null || faceCount == 0) return state // no progress, timer keeps running

        if (isSatisfied(challenge, signals)) {
            index++
            if (index >= challenges.size) {
                state = LivenessState.Passed
            } else {
                challengeStartMs = timestampMs
                resetChallengeProgress()
                state = inProgress()
            }
        }
        return state
    }

    /** Restarts the session from the first challenge (same sequence). */
    fun reset() {
        index = 0
        challengeStartMs = null
        resetChallengeProgress()
        state = inProgress()
    }

    private fun isSatisfied(challenge: Challenge, s: FaceSignals): Boolean = when (challenge) {
        Challenge.BLINK -> updateBlink(s)
        Challenge.TURN_LEFT -> updateTurn(s.yaw * YAW_SIGN_LEFT)
        Challenge.TURN_RIGHT -> updateTurn(-s.yaw * YAW_SIGN_LEFT)
        Challenge.SMILE -> (s.smiling ?: 0f) > SMILE_THRESHOLD
    }

    /**
     * Requires a full open -> closed -> open cycle. Only checking "eyes closed" would pass for a
     * photo of someone with closed eyes, or a user who simply keeps their eyes shut.
     */
    private fun updateBlink(s: FaceSignals): Boolean {
        val l = s.leftEyeOpen ?: return false
        val r = s.rightEyeOpen ?: return false
        val open = l > EYE_OPEN && r > EYE_OPEN
        val closed = l < EYE_CLOSED && r < EYE_CLOSED
        when (blinkPhase) {
            BlinkPhase.WAIT_OPEN -> if (open) blinkPhase = BlinkPhase.WAIT_CLOSED
            BlinkPhase.WAIT_CLOSED -> if (closed) blinkPhase = BlinkPhase.WAIT_REOPEN
            BlinkPhase.WAIT_REOPEN -> if (open) return true
        }
        return false
    }

    /**
     * @param directedYaw yaw with the sign flipped so that positive means "turned in the
     *   requested direction". The head must first be near-frontal, so a head already held
     *   turned (or a turn carried over from the previous challenge) does not count.
     */
    private fun updateTurn(directedYaw: Float): Boolean {
        if (abs(directedYaw) < FRONTAL_YAW) sawFrontal = true
        return sawFrontal && directedYaw > TURN_YAW
    }

    private fun resetChallengeProgress() {
        blinkPhase = BlinkPhase.WAIT_OPEN
        sawFrontal = false
    }

    private fun fail(reason: String, kind: LivenessState.Failed.Kind): LivenessState =
        LivenessState.Failed(reason, kind).also { state = it }

    private fun inProgress() = LivenessState.InProgress(challenges[index], index + 1, challenges.size)

    companion object {
        /**
         * Sign of ML Kit `headEulerAngleY` when the user turns their head to THEIR left.
         *
         * Convention chosen here: positive yaw = user's left. ML Kit reports angles in the
         * (unmirrored) image frame, while the front-camera preview the user sees is mirrored,
         * so "left" on screen and "left" in the image can disagree. Verify on a real device and
         * flip to -1f if TURN_LEFT/TURN_RIGHT are swapped.
         */
        const val YAW_SIGN_LEFT = 1f

        const val EYE_OPEN = 0.7f
        const val EYE_CLOSED = 0.3f
        const val TURN_YAW = 25f
        const val FRONTAL_YAW = 10f
        const val SMILE_THRESHOLD = 0.8f

        /** Draws [n] distinct challenges in random order. Pass a seeded [random] for tests. */
        fun randomChallenges(n: Int = 2, random: Random = Random.Default): List<Challenge> {
            val all = Challenge.entries
            require(n in 1..all.size) { "n must be in 1..${all.size}" }
            return all.shuffled(random).take(n)
        }
    }
}
