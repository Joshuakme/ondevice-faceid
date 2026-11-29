package dev.localml.faceid.sdk.internal.session

import dev.localml.faceid.sdk.FaceIdError
import dev.localml.faceid.sdk.FaceResult
import dev.localml.faceid.sdk.Guidance
import dev.localml.faceid.sdk.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class EnrollmentSessionTest {

    private val host = FakeHost()
    private val session = EnrollmentSession(host, "alice").also { it.start() }

    @Test
    fun collectsSpacedSamples_thenSavesNormalizedMeanTemplate() {
        session.onAnalysis(frame(1_000, face(embedding = floatArrayOf(1f, 0f))))
        // Too soon after the first sample: ignored, so samples get some pose variety.
        session.onAnalysis(frame(1_100, face(embedding = floatArrayOf(0f, 1f))))
        assertTrue(host.saved.isEmpty())

        session.onAnalysis(frame(1_400, face(embedding = floatArrayOf(0f, 1f))))

        assertEquals(SessionState.Completed(FaceResult.Enrolled("alice", 2)), session.state.value)
        val template = host.saved.getValue("alice")
        val norm = sqrt(template.fold(0f) { acc, x -> acc + x * x })
        assertEquals(1f, norm, 1e-5f)
        assertEquals(template[0], template[1], 1e-5f)
    }

    @Test
    fun multipleFaces_contributeNoSample_andGuideTheUser() {
        val e = floatArrayOf(1f, 0f)
        session.onAnalysis(frame(1_000, face(1, e), face(2, e)))
        assertEquals(SessionState.Searching(Guidance.MULTIPLE_FACES), session.state.value)
        session.onAnalysis(frame(2_000, face(1, e), face(2, e)))
        assertTrue(host.saved.isEmpty())
    }

    @Test
    fun noFace_reportsNoFaceGuidance() {
        session.onAnalysis(frame(1_000))
        assertEquals(SessionState.Searching(Guidance.NO_FACE), session.state.value)
    }

    @Test
    fun cancel_isTerminal_andLaterFramesAreIgnored() {
        session.cancel()
        assertEquals(SessionState.Failed(FaceIdError.Cancelled), session.state.value)

        session.onAnalysis(frame(1_000, face(embedding = floatArrayOf(1f, 0f))))
        session.onAnalysis(frame(2_000, face(embedding = floatArrayOf(1f, 0f))))
        assertEquals(SessionState.Failed(FaceIdError.Cancelled), session.state.value)
        assertTrue(host.saved.isEmpty())
        assertNull(session.frames.value)
    }

    @Test
    fun frames_arePublishedForOverlays() {
        session.onAnalysis(frame(1_000, face(trackingId = 7)))
        val info = checkNotNull(session.frames.value)
        assertEquals(1, info.faces.size)
        assertEquals(7, info.faces[0].trackingId)
        assertEquals("TEST", info.backend)
    }
}
