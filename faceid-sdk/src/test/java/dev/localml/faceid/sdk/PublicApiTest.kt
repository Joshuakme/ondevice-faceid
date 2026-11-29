package dev.localml.faceid.sdk

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PublicApiTest {

    @Test
    fun config_defaults_areValid() {
        val c = FaceIdConfig()
        assertEquals(0.70f, c.matchThreshold)
        assertEquals("faceid/mobilefacenet.tflite", c.modelAssetPath)
    }

    @Test
    fun config_rejectsInvalidValues() {
        assertThrows(IllegalArgumentException::class.java) { FaceIdConfig(matchThreshold = 0f) }
        assertThrows(IllegalArgumentException::class.java) { FaceIdConfig(matchThreshold = 1.5f) }
        assertThrows(IllegalArgumentException::class.java) { FaceIdConfig(enrollmentSamples = 0) }
        assertThrows(IllegalArgumentException::class.java) { FaceIdConfig(verificationProbes = 0) }
        assertThrows(IllegalArgumentException::class.java) { FaceIdConfig(livenessChallengeCount = 0) }
        assertThrows(IllegalArgumentException::class.java) {
            FaceIdConfig(livenessChallengeCount = Challenge.entries.size + 1)
        }
        assertThrows(IllegalArgumentException::class.java) { FaceIdConfig(challengeTimeoutMs = 0) }
        assertThrows(IllegalArgumentException::class.java) { FaceIdConfig(modelAssetPath = " ") }
    }

    @Test
    fun template_toString_neverLeaksTheVector() {
        val t = FaceTemplate(floatArrayOf(0.123f, 0.456f))
        assertEquals("FaceTemplate(dimension=2)", t.toString())
    }

    @Test
    fun exception_carriesTypedErrorAndCause() {
        val cause = IllegalStateException("boom")
        val e = FaceIdException(FaceIdError.ModelLoadFailed(cause))
        assertEquals(cause, e.cause)
        assertEquals(FaceIdError.ModelLoadFailed(cause), e.error)
    }

    @Test
    fun mapToView_fillCenter_scalesAndCentreCrops() {
        // 480x640 image into a 1080x1920 view: scale = max(2.25, 3.0) = 3; width overflows by
        // (480*3 - 1080) / 2 = 180 px per side.
        val r = mapToView(0f, 0f, 480f, 640f, 480, 640, 1080f, 1920f, mirror = false)
        assertArrayEquals(floatArrayOf(-180f, 0f, 1260f, 1920f), r, 1e-3f)
    }

    @Test
    fun mapToView_mirror_flipsHorizontally_andStaysWellFormed() {
        val r = mapToView(0f, 0f, 100f, 100f, 100, 100, 100f, 100f, mirror = true)
        assertArrayEquals(floatArrayOf(0f, 0f, 100f, 100f), r, 1e-3f)
        val left = mapToView(0f, 0f, 10f, 10f, 100, 100, 100f, 100f, mirror = true)
        assertArrayEquals(floatArrayOf(90f, 0f, 100f, 10f), left, 1e-3f)
    }

    @Test
    fun mapToView_degenerateImage_returnsEmpty() {
        assertArrayEquals(FloatArray(4), mapToView(0f, 0f, 1f, 1f, 0, 0, 10f, 10f, true), 0f)
    }
}
