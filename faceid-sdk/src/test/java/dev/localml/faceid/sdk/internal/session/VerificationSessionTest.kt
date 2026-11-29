package dev.localml.faceid.sdk.internal.session

import dev.localml.faceid.sdk.Challenge
import dev.localml.faceid.sdk.FaceIdConfig
import dev.localml.faceid.sdk.FaceIdError
import dev.localml.faceid.sdk.FaceResult
import dev.localml.faceid.sdk.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VerificationSessionTest {

    private val alice = floatArrayOf(1f, 0f, 0f)
    private val bob = floatArrayOf(0f, 1f, 0f)
    private val host = FakeHost(gallery = mapOf("alice" to alice, "bob" to bob))

    private fun session(userId: String? = "alice", h: FakeHost = host) =
        VerificationSession(h, userId, listOf(Challenge.SMILE)).also { it.start() }

    /** Passes the single SMILE challenge with tracked face [trackingId] at t=0. */
    private fun VerificationSession.passLiveness(trackingId: Int = 1) {
        onAnalysis(frame(0, face(trackingId, smile = 0.95f)))
        assertEquals(SessionState.Matching, state.value)
    }

    @Test
    fun oneToOne_livenessThenMatching_verifiesClaimedUser() {
        val s = session()
        s.onAnalysis(frame(0, face()))
        assertEquals(SessionState.Liveness(Challenge.SMILE, 1, 1), s.state.value)

        s.passLiveness()
        s.onAnalysis(frame(100, face(embedding = floatArrayOf(0.9f, 0.1f, 0f))))
        s.onAnalysis(frame(200, face(embedding = floatArrayOf(1f, 0f, 0.1f))))

        val result = (s.state.value as SessionState.Completed).result as FaceResult.Verified
        assertEquals("alice", result.userId)
        assertTrue(result.matched)
        assertTrue(result.similarity > 0.9f)
    }

    @Test
    fun oneToOne_comparesOnlyAgainstClaimedUser() {
        val s = session(userId = "alice")
        s.passLiveness()
        s.onAnalysis(frame(100, face(embedding = bob)))
        s.onAnalysis(frame(200, face(embedding = bob)))

        val result = (s.state.value as SessionState.Completed).result as FaceResult.Verified
        assertEquals("alice", result.userId)
        assertFalse(result.matched) // bob's face must not verify as alice
    }

    @Test
    fun oneToN_identifiesBestMatch() {
        val s = session(userId = null)
        s.passLiveness()
        s.onAnalysis(frame(100, face(embedding = bob)))
        s.onAnalysis(frame(200, face(embedding = bob)))

        assertEquals(
            SessionState.Completed(FaceResult.Verified("bob", 1f, true)),
            s.state.value,
        )
    }

    @Test
    fun oneToN_reject_doesNotDiscloseNearestIdentity() {
        val s = session(userId = null)
        s.passLiveness()
        val stranger = floatArrayOf(0f, 0f, 1f)
        s.onAnalysis(frame(100, face(embedding = stranger)))
        s.onAnalysis(frame(200, face(embedding = stranger)))

        val result = (s.state.value as SessionState.Completed).result as FaceResult.Verified
        assertFalse(result.matched)
        assertNull(result.userId)
    }

    @Test
    fun embeddingOnlyCountsAfterLiveness() {
        val s = session()
        // Embeddings during liveness are ignored (the analyzer would not even compute them).
        s.onAnalysis(frame(0, face(embedding = alice)))
        assertTrue(s.state.value is SessionState.Liveness)
    }

    @Test
    fun faceSwapAfterLiveness_fails() {
        val s = session()
        s.passLiveness(trackingId = 1)
        s.onAnalysis(frame(100, face(trackingId = 2, embedding = alice)))
        assertEquals(SessionState.Failed(FaceIdError.FaceChanged), s.state.value)
    }

    @Test
    fun multipleFacesDuringMatching_fails() {
        val s = session()
        s.passLiveness()
        s.onAnalysis(frame(100, face(1, alice), face(2, alice)))
        assertEquals(SessionState.Failed(FaceIdError.MultipleFaces), s.state.value)
    }

    @Test
    fun multipleFacesDuringLiveness_fails() {
        val s = session()
        s.onAnalysis(frame(0, face(1), face(2)))
        assertEquals(SessionState.Failed(FaceIdError.MultipleFaces), s.state.value)
    }

    @Test
    fun livenessTimeout_fails() {
        val s = VerificationSession(
            FakeHost(FaceIdConfig(challengeTimeoutMs = 1_000), host.gallery),
            "alice",
            listOf(Challenge.SMILE),
        ).also { it.start() }
        s.onAnalysis(frame(0, face()))
        s.onAnalysis(frame(1_001, face()))
        assertEquals(SessionState.Failed(FaceIdError.Timeout), s.state.value)
    }

    @Test
    fun matchingTimeout_fails() {
        val s = session()
        s.passLiveness()
        // Face present but never embeddable (e.g. quality gate): bounded by challengeTimeoutMs.
        s.onAnalysis(frame(host.config.challengeTimeoutMs + 1, face()))
        assertEquals(SessionState.Failed(FaceIdError.Timeout), s.state.value)
    }

    @Test
    fun unknownUser_failsFastWithNotEnrolled() {
        val s = session(userId = "mallory")
        assertEquals(SessionState.Failed(FaceIdError.NotEnrolled("mallory")), s.state.value)
    }

    @Test
    fun emptyGallery_oneToN_failsWithNotEnrolled() {
        val s = session(userId = null, h = FakeHost(gallery = emptyMap()))
        assertEquals(SessionState.Failed(FaceIdError.NotEnrolled(null)), s.state.value)
    }

    @Test
    fun cancel_afterCompletion_isNoOp() {
        val s = session()
        s.passLiveness()
        s.onAnalysis(frame(100, face(embedding = alice)))
        s.onAnalysis(frame(200, face(embedding = alice)))
        val done = s.state.value
        assertTrue(done is SessionState.Completed)
        s.cancel()
        assertEquals(done, s.state.value)
    }
}
