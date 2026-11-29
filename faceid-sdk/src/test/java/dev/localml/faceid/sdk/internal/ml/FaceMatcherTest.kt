package dev.localml.faceid.sdk.internal.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class FaceMatcherTest {

    private val eps = 1e-5f

    @Test
    fun cosine_identicalVectors_isOne() {
        val v = floatArrayOf(0.3f, -1.2f, 2f, 0.5f)
        assertEquals(1f, FaceMatcher.cosine(v, v), eps)
    }

    @Test
    fun cosine_orthogonalVectors_isZero() {
        assertEquals(0f, FaceMatcher.cosine(floatArrayOf(1f, 0f), floatArrayOf(0f, 3f)), eps)
    }

    @Test
    fun cosine_oppositeVectors_isMinusOne() {
        val v = floatArrayOf(1f, 2f, 3f)
        val neg = FloatArray(v.size) { -v[it] * 2f }
        assertEquals(-1f, FaceMatcher.cosine(v, neg), eps)
    }

    @Test
    fun euclidean_unitVectors_matchesCosineIdentity() {
        val a = floatArrayOf(1f, 0f)
        val b = floatArrayOf(0f, 1f)
        assertEquals(sqrt(2f), FaceMatcher.euclidean(a, b), eps)
    }

    @Test
    fun meanTemplate_isUnitLengthAndAveragesDirection() {
        val t = FaceMatcher.meanTemplate(listOf(floatArrayOf(10f, 0f), floatArrayOf(0f, 1f)))
        val norm = sqrt(t.fold(0f) { acc, x -> acc + x * x })
        assertEquals(1f, norm, eps)
        // Samples are normalized before averaging, so magnitude does not bias the template.
        assertEquals(t[0], t[1], eps)
    }

    @Test
    fun identify_picksBestMatch_andAppliesThreshold() {
        val gallery = mapOf(
            "alice" to floatArrayOf(1f, 0f, 0f),
            "bob" to floatArrayOf(0f, 1f, 0f),
        )
        val probe = floatArrayOf(0.95f, 0.1f, 0f)

        val match = FaceMatcher.identify(probe, gallery)
        assertNotNull(match)
        assertEquals("alice", match!!.name)
        assertTrue(match.accepted)

        val strict = FaceMatcher.identify(probe, gallery, threshold = 0.999f)
        assertEquals("alice", strict!!.name)
        assertFalse(strict.accepted)
    }

    @Test
    fun identify_lowSimilarity_isRejected() {
        val gallery = mapOf("alice" to floatArrayOf(1f, 0f))
        val match = FaceMatcher.identify(floatArrayOf(0f, 1f), gallery)
        assertFalse(match!!.accepted)
    }

    @Test
    fun identify_emptyGallery_returnsNull() {
        assertNull(FaceMatcher.identify(floatArrayOf(1f, 0f), emptyMap()))
    }
}
