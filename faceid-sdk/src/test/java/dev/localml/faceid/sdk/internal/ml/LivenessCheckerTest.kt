package dev.localml.faceid.sdk.internal.ml

import dev.localml.faceid.sdk.Challenge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class LivenessCheckerTest {

    private fun frame(
        eyes: Float = 0.9f,
        smile: Float = 0.1f,
        yaw: Float = 0f,
    ) = FaceSignals(leftEyeOpen = eyes, rightEyeOpen = eyes, smiling = smile, yaw = yaw, pitch = 0f, roll = 0f)

    /** Yaw value for a head turn toward the user's left, per the checker's sign convention. */
    private val leftYaw = 30f * LivenessChecker.YAW_SIGN_LEFT

    @Test
    fun blink_openClosedOpen_passes() {
        val c = LivenessChecker(listOf(Challenge.BLINK))
        assertTrue(c.update(frame(eyes = 0.9f), 1, 0) is LivenessState.InProgress)
        assertTrue(c.update(frame(eyes = 0.1f), 1, 100) is LivenessState.InProgress)
        assertEquals(LivenessState.Passed, c.update(frame(eyes = 0.9f), 1, 200))
    }

    @Test
    fun blink_eyesOnlyClosed_doesNotPass() {
        val c = LivenessChecker(listOf(Challenge.BLINK))
        repeat(5) { assertTrue(c.update(frame(eyes = 0.1f), 1, it * 100L) is LivenessState.InProgress) }
    }

    @Test
    fun turnLeft_correctSign_passes_wrongSign_doesNot() {
        val c = LivenessChecker(listOf(Challenge.TURN_LEFT))
        c.update(frame(yaw = 0f), 1, 0)
        assertTrue(c.update(frame(yaw = -leftYaw), 1, 100) is LivenessState.InProgress)
        assertEquals(LivenessState.Passed, c.update(frame(yaw = leftYaw), 1, 200))
    }

    @Test
    fun turnRight_correctSign_passes() {
        val c = LivenessChecker(listOf(Challenge.TURN_RIGHT))
        c.update(frame(yaw = 0f), 1, 0)
        assertEquals(LivenessState.Passed, c.update(frame(yaw = -leftYaw), 1, 100))
    }

    @Test
    fun turn_withoutFrontalFirst_doesNotPass() {
        val c = LivenessChecker(listOf(Challenge.TURN_LEFT))
        assertTrue(c.update(frame(yaw = leftYaw), 1, 0) is LivenessState.InProgress)
    }

    @Test
    fun multipleFaces_fails() {
        val c = LivenessChecker(listOf(Challenge.SMILE))
        val state = c.update(frame(smile = 0.95f), 2, 0)
        assertTrue(state is LivenessState.Failed)
        assertEquals("Multiple faces", (state as LivenessState.Failed).reason)
        // Terminal until reset.
        assertTrue(c.update(frame(smile = 0.95f), 1, 10) is LivenessState.Failed)
    }

    @Test
    fun timeout_fails() {
        val c = LivenessChecker(listOf(Challenge.SMILE), timeoutMs = 1000)
        c.update(frame(), 1, 0)
        assertTrue(c.update(frame(), 1, 500) is LivenessState.InProgress)
        assertTrue(c.update(frame(), 1, 1001) is LivenessState.Failed)
    }

    @Test
    fun fullTwoChallengeSequence_passes() {
        val c = LivenessChecker(listOf(Challenge.SMILE, Challenge.TURN_RIGHT))
        assertEquals(LivenessState.InProgress(Challenge.SMILE, 1, 2), c.state)

        val afterSmile = c.update(frame(smile = 0.9f), 1, 0)
        assertEquals(LivenessState.InProgress(Challenge.TURN_RIGHT, 2, 2), afterSmile)

        c.update(frame(yaw = 0f), 1, 100)
        assertEquals(LivenessState.Passed, c.update(frame(yaw = -leftYaw), 1, 200))
    }

    @Test
    fun reset_restartsFromFirstChallenge() {
        val c = LivenessChecker(listOf(Challenge.SMILE))
        c.update(frame(), 2, 0)
        c.reset()
        assertEquals(LivenessState.InProgress(Challenge.SMILE, 1, 1), c.state)
    }

    @Test
    fun randomChallenges_deterministicWithSeed_andDistinct() {
        val a = LivenessChecker.randomChallenges(3, Random(42))
        val b = LivenessChecker.randomChallenges(3, Random(42))
        assertEquals(a, b)
        assertEquals(3, a.size)
        assertEquals(a.size, a.toSet().size)
        assertEquals(Challenge.entries.size, LivenessChecker.randomChallenges(Challenge.entries.size, Random(1)).toSet().size)
    }
}
