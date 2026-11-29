package dev.localml.faceid.sdk.internal.nativebridge

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.localml.faceid.sdk.internal.ml.AffineWarp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.random.Random

/**
 * Native warp vs the Kotlin oracle on random frames (I420 and NV21 layouts, padded strides, all
 * rotations, random eye tilt, crops partly outside the frame), plus a rough timing comparison.
 */
@RunWith(AndroidJUnit4::class)
class NativePreprocessorTest {

    private class Frame(
        val y: ByteBuffer, val u: ByteBuffer, val v: ByteBuffer,
        val yRowStride: Int, val uvRowStride: Int, val uvPixelStride: Int,
        val width: Int, val height: Int,
    )

    private fun direct(bytes: ByteArray): ByteBuffer =
        ByteBuffer.allocateDirect(bytes.size).put(bytes).apply { rewind() }

    /** Random-content frame; [interleaved] = NV21-style shared VU buffer with pixelStride 2. */
    private fun randomFrame(rnd: Random, w: Int, h: Int, interleaved: Boolean): Frame {
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        val ys = w + rnd.nextInt(0, 64)
        val y = direct(rnd.nextBytes(ys * (h - 1) + w))
        return if (interleaved) {
            val cs = 2 * cw + rnd.nextInt(0, 64)
            val vu = direct(rnd.nextBytes((ch - 1) * cs + 2 * cw))
            val u = vu.duplicate().apply { position(1) }.slice()
            Frame(y, u, vu, ys, cs, 2, w, h)
        } else {
            val cs = cw + rnd.nextInt(0, 64)
            val size = (ch - 1) * cs + cw
            Frame(y, direct(rnd.nextBytes(size)), direct(rnd.nextBytes(size)), ys, cs, 1, w, h)
        }
    }

    private fun randomMatrix(rnd: Random, f: Frame, outSize: Int): FloatArray {
        val rotation = listOf(0, 90, 180, 270)[rnd.nextInt(4)]
        val uw = if (rotation % 180 == 0) f.width else f.height
        val uh = if (rotation % 180 == 0) f.height else f.width
        val side = rnd.nextInt(40, minOf(uw, uh))
        // Allow the box to stick out of the frame so clamp-to-edge paths are exercised too.
        val left = rnd.nextInt(-side / 2, uw - side / 2).toFloat()
        val top = rnd.nextInt(-side / 2, uh - side / 2).toFloat()
        val tilt = rnd.nextFloat() * 60f - 30f
        return AffineWarp.buildInverseAffine(
            f.width, f.height, rotation, left, top, left + side, top + side,
            leftEyeX = left + side * 0.3f, leftEyeY = top + side * 0.4f,
            rightEyeX = left + side * 0.7f, rightEyeY = top + side * 0.4f + side * 0.4f * tilt / 45f,
            outSize = outSize,
        ) ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)
    }

    private fun outBuffer(outSize: Int) =
        ByteBuffer.allocateDirect(outSize * outSize * 3 * 4).order(ByteOrder.nativeOrder())

    private fun native(f: Frame, m: FloatArray, outSize: Int, out: ByteBuffer) =
        NativePreprocessor.nativeWarpYuvToTensor(
            f.y, f.u, f.v, f.yRowStride, f.uvRowStride, f.uvPixelStride, f.width, f.height,
            m, outSize, out, 127.5f, 128f,
        )

    private fun kotlin(f: Frame, m: FloatArray, outSize: Int, out: ByteBuffer) =
        AffineWarp.warpYuvToTensor(
            f.y, f.u, f.v, f.yRowStride, f.uvRowStride, f.uvPixelStride, f.width, f.height,
            m, outSize, out, 127.5f, 128f,
        )

    @Test
    fun nativeMatchesKotlinOracle_onRandomFrames() {
        assertTrue("libfaceid_native failed to load", NativePreprocessor.isAvailable)
        val rnd = Random(42)
        val outSize = 112
        val a = outBuffer(outSize)
        val b = outBuffer(outSize)
        var worst = 0f
        repeat(60) { i ->
            val w = rnd.nextInt(64, 1281)
            val h = rnd.nextInt(64, 961)
            val f = randomFrame(rnd, w, h, interleaved = i % 2 == 0)
            val m = randomMatrix(rnd, f, outSize)
            assertEquals(AffineWarp.OK, native(f, m, outSize, a))
            assertEquals(AffineWarp.OK, kotlin(f, m, outSize, b))
            for (j in 0 until outSize * outSize * 3) {
                worst = max(worst, abs(a.getFloat(j * 4) - b.getFloat(j * 4)))
            }
        }
        Log.i(TAG, "max |native - kotlin| = $worst")
        assertTrue("max abs diff $worst", worst < 1e-3f)
    }

    @Test
    fun nativeReportsSameErrorCodesAsKotlin() {
        assertTrue(NativePreprocessor.isAvailable)
        val f = randomFrame(Random(1), 640, 480, interleaved = true)
        val m = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)
        // Heap buffer: no direct address -> -1 (the Kotlin oracle accepts heap buffers, so native only).
        assertEquals(
            AffineWarp.ERR_NULL_BUFFER,
            NativePreprocessor.nativeWarpYuvToTensor(
                ByteBuffer.allocate(640 * 480), f.u, f.v, f.yRowStride, f.uvRowStride, f.uvPixelStride,
                640, 480, m, 112, outBuffer(112), 127.5f, 128f,
            ),
        )
        val small = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())
        assertEquals(kotlin(f, m, 112, small), native(f, m, 112, small))
        assertEquals(AffineWarp.ERR_OUTPUT_TOO_SMALL, native(f, m, 112, small))
        val nan = floatArrayOf(1f, 0f, Float.NaN, 0f, 1f, 0f)
        assertEquals(AffineWarp.ERR_BAD_MATRIX, native(f, nan, 112, outBuffer(112)))
        assertEquals(AffineWarp.ERR_BAD_MATRIX, native(f, FloatArray(5), 112, outBuffer(112)))
    }

    @Test
    fun timing_nativeVsKotlin() {
        assertTrue(NativePreprocessor.isAvailable)
        val rnd = Random(7)
        val f = randomFrame(rnd, 640, 480, interleaved = true)
        val m = randomMatrix(rnd, f, 112)
        val out = outBuffer(112)
        fun time(block: () -> Int): Double {
            repeat(50) { block() } // warm-up (JIT / caches)
            val n = 300
            val start = System.nanoTime()
            repeat(n) { block() }
            return (System.nanoTime() - start) / 1e3 / n
        }
        val nativeUs = time { native(f, m, 112, out) }
        val kotlinUs = time { kotlin(f, m, 112, out) }
        Log.i(TAG, "112x112 warp from 640x480 NV21: native %.1f us, Kotlin %.1f us (%.1fx)"
            .format(nativeUs, kotlinUs, kotlinUs / nativeUs))
    }

    private companion object {
        const val TAG = "NativePreprocessorTest"
    }
}
