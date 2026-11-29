package dev.localml.faceid.sdk.internal.ml

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin

class AffineWarpTest {

    // ---------------------------------------------------------------------------------------
    // Synthetic YUV_420_888 frames
    // ---------------------------------------------------------------------------------------

    /** Plane views + strides, exactly what an ImageProxy exposes. */
    private class Frame(
        val y: ByteBuffer, val u: ByteBuffer, val v: ByteBuffer,
        val yRowStride: Int, val uvRowStride: Int, val uvPixelStride: Int,
        val width: Int, val height: Int,
    )

    private val padByte = 0xEE.toByte() // garbage in row padding: a stride bug shows up as wrong colours

    /** Fully planar I420 (pixelStride = 1) with padded rows. */
    private fun i420(
        w: Int, h: Int, yPad: Int, uvPad: Int,
        yOf: (Int, Int) -> Int, uOf: (Int, Int) -> Int, vOf: (Int, Int) -> Int,
    ): Frame {
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        val ys = w + yPad
        val cs = cw + uvPad
        val y = ByteArray(ys * h) { padByte }
        val u = ByteArray(cs * ch) { padByte }
        val v = ByteArray(cs * ch) { padByte }
        for (r in 0 until h) for (c in 0 until w) y[r * ys + c] = yOf(c, r).toByte()
        for (r in 0 until ch) for (c in 0 until cw) {
            u[r * cs + c] = uOf(c, r).toByte()
            v[r * cs + c] = vOf(c, r).toByte()
        }
        return Frame(ByteBuffer.wrap(y), ByteBuffer.wrap(u), ByteBuffer.wrap(v), ys, cs, 1, w, h)
    }

    /**
     * NV21 (interleaved VU, pixelStride = 2): U and V are views into ONE buffer, offset by a
     * byte, and the buffer ends right after the last chroma byte (no trailing row padding), as
     * many camera HALs deliver it.
     */
    private fun nv21(
        w: Int, h: Int, yPad: Int, uvPad: Int,
        yOf: (Int, Int) -> Int, uOf: (Int, Int) -> Int, vOf: (Int, Int) -> Int,
    ): Frame {
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        val ys = w + yPad
        val cs = 2 * cw + uvPad
        val y = ByteArray(ys * h) { padByte }
        for (r in 0 until h) for (c in 0 until w) y[r * ys + c] = yOf(c, r).toByte()
        val vu = ByteArray((ch - 1) * cs + 2 * cw) { padByte }
        for (r in 0 until ch) for (c in 0 until cw) {
            vu[r * cs + 2 * c] = vOf(c, r).toByte()
            vu[r * cs + 2 * c + 1] = uOf(c, r).toByte()
        }
        val vBuf = ByteBuffer.wrap(vu)
        val uBuf = ByteBuffer.wrap(vu).apply { position(1) }.slice()
        return Frame(ByteBuffer.wrap(y), uBuf, vBuf, ys, cs, 2, w, h)
    }

    private fun uniform(y: Int, u: Int, v: Int, w: Int = 8, h: Int = 6) =
        i420(w, h, 3, 2, { _, _ -> y }, { _, _ -> u }, { _, _ -> v })

    private fun outBuffer(outSize: Int): ByteBuffer =
        ByteBuffer.allocateDirect(outSize * outSize * 3 * 4).order(ByteOrder.nativeOrder())

    private fun warp(
        f: Frame, m: FloatArray, outSize: Int, out: ByteBuffer = outBuffer(outSize),
        mean: Float = 0f, std: Float = 1f,
    ): Pair<Int, FloatArray> {
        val rc = AffineWarp.warpYuvToTensor(
            f.y, f.u, f.v, f.yRowStride, f.uvRowStride, f.uvPixelStride, f.width, f.height,
            m, outSize, out, mean, std,
        )
        val values = FloatArray(outSize * outSize * 3) { out.getFloat(it * 4) }
        return rc to values
    }

    private val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)

    /** BT.601 full-range reference, written independently of the implementation. */
    private fun rgb(y: Float, u: Float, v: Float): FloatArray = floatArrayOf(
        (y + 1.402f * (v - 128)).coerceIn(0f, 255f),
        (y - 0.344136f * (u - 128) - 0.714136f * (v - 128)).coerceIn(0f, 255f),
        (y + 1.772f * (u - 128)).coerceIn(0f, 255f),
    )

    // Luma gradient + chroma gradients, so stride/layout bugs change the output.
    private val yGrad = { x: Int, y: Int -> 16 + 10 * x + 20 * y }
    private val uGrad = { cx: Int, _: Int -> 100 + 10 * cx }
    private val vGrad = { _: Int, cy: Int -> 150 - 5 * cy }

    // ---------------------------------------------------------------------------------------
    // Warp
    // ---------------------------------------------------------------------------------------

    @Test
    fun identity_i420_paddedStrides_reproducesExpectedRgb() {
        val f = i420(8, 6, yPad = 4, uvPad = 3, yGrad, uGrad, vGrad)
        val (rc, out) = warp(f, identity, outSize = 6)
        assertEquals(AffineWarp.OK, rc)
        for (oy in 0 until 6) for (ox in 0 until 6) {
            // Luma at integer coords is exact; chroma sits at luma*0.5 - 0.25 (centred siting),
            // clamped to the chroma plane, and the gradients are linear so bilinear is exact.
            val cx = (ox * 0.5f - 0.25f).coerceIn(0f, 3f)
            val cy = (oy * 0.5f - 0.25f).coerceIn(0f, 2f)
            val expected = rgb(yGrad(ox, oy).toFloat(), 100 + 10 * cx, 150 - 5 * cy)
            val i = (oy * 6 + ox) * 3
            assertArrayEquals("pixel ($ox,$oy)", expected, out.copyOfRange(i, i + 3), 1e-3f)
        }
    }

    @Test
    fun identity_nv21_matchesI420_forSameImage() {
        val planar = i420(8, 6, yPad = 4, uvPad = 3, yGrad, uGrad, vGrad)
        val interleaved = nv21(8, 6, yPad = 2, uvPad = 4, yGrad, uGrad, vGrad)
        val (rc1, a) = warp(planar, identity, outSize = 6)
        val (rc2, b) = warp(interleaved, identity, outSize = 6)
        assertEquals(AffineWarp.OK, rc1)
        assertEquals(AffineWarp.OK, rc2)
        assertArrayEquals(a, b, 0f)
    }

    @Test
    fun oddFrameSize_chromaRoundsUp() {
        val f = nv21(7, 5, yPad = 1, uvPad = 0, yGrad, uGrad, vGrad)
        val (rc, _) = warp(f, floatArrayOf(1f, 0f, 1000f, 0f, 1f, 1000f), outSize = 2)
        assertEquals(AffineWarp.OK, rc)
    }

    @Test
    fun gray_normalizesToAboutZero() {
        val (rc, out) = warp(uniform(128, 128, 128), identity, outSize = 4, mean = 127.5f, std = 128f)
        assertEquals(AffineWarp.OK, rc)
        out.forEach { assertEquals(0f, it, 0.01f) }
    }

    @Test
    fun knownColours_convertWithBt601FullRange() {
        fun colour(y: Int, u: Int, v: Int) = warp(uniform(y, u, v), identity, outSize = 1).second
        assertArrayEquals(floatArrayOf(255f, 255f, 255f), colour(255, 128, 128), 1e-3f)
        assertArrayEquals(floatArrayOf(0f, 0f, 0f), colour(0, 128, 128), 1e-3f)
        assertArrayEquals(floatArrayOf(254f, 0f, 0f), colour(76, 85, 255), 1.5f)   // red
        assertArrayEquals(floatArrayOf(0f, 255f, 1f), colour(150, 44, 21), 1.5f)   // green
        assertArrayEquals(floatArrayOf(0f, 0f, 255f), colour(29, 255, 107), 1.5f)  // blue
    }

    @Test
    fun normalization_matchesModelFormula() {
        val (_, out) = warp(uniform(255, 128, 128), identity, outSize = 1, mean = 127.5f, std = 128f)
        out.forEach { assertEquals((255f - 127.5f) / 128f, it, 1e-5f) }
    }

    @Test
    fun outOfBounds_clampsToEdge() {
        val f = i420(8, 6, 3, 2, yGrad, { _, _ -> 128 }, { _, _ -> 128 })
        val (_, before) = warp(f, floatArrayOf(1f, 0f, -100f, 0f, 1f, -100f), outSize = 3)
        before.forEach { assertEquals(yGrad(0, 0).toFloat(), it, 1e-3f) }
        val (_, after) = warp(f, floatArrayOf(1f, 0f, 1000f, 0f, 1f, 1000f), outSize = 3)
        after.forEach { assertEquals(yGrad(7, 5).toFloat(), it, 1e-3f) }
    }

    @Test
    fun halfPixelOffset_interpolatesBilinearly() {
        val f = i420(8, 6, 3, 2, yGrad, { _, _ -> 128 }, { _, _ -> 128 })
        val (_, out) = warp(f, floatArrayOf(1f, 0f, 0.5f, 0f, 1f, 0.5f), outSize = 1)
        val expected = (yGrad(0, 0) + yGrad(1, 0) + yGrad(0, 1) + yGrad(1, 1)) / 4f
        out.forEach { assertEquals(expected, it, 1e-3f) }
    }

    @Test
    fun invalidInputs_returnErrorCodes() {
        val f = uniform(128, 128, 128)
        fun rc(
            y: ByteBuffer = f.y, yRowStride: Int = f.yRowStride, m: FloatArray = identity,
            out: ByteBuffer = outBuffer(4), std: Float = 1f,
        ) = AffineWarp.warpYuvToTensor(
            y, f.u, f.v, yRowStride, f.uvRowStride, f.uvPixelStride, f.width, f.height, m, 4, out, 0f, std,
        )
        assertEquals(AffineWarp.ERR_PLANE_TOO_SMALL, rc(y = ByteBuffer.allocate(10)))
        assertEquals(AffineWarp.ERR_BAD_DIMENSIONS, rc(yRowStride = f.width - 1))
        assertEquals(AffineWarp.ERR_OUTPUT_TOO_SMALL, rc(out = ByteBuffer.allocateDirect(4 * 4 * 3 * 4 - 1)))
        assertEquals(AffineWarp.ERR_BAD_MATRIX, rc(m = floatArrayOf(1f, 0f, Float.NaN, 0f, 1f, 0f)))
        assertEquals(AffineWarp.ERR_BAD_MATRIX, rc(m = FloatArray(5)))
        assertEquals(AffineWarp.ERR_BAD_NORMALIZATION, rc(std = 0f))
    }

    // ---------------------------------------------------------------------------------------
    // Matrix builder
    // ---------------------------------------------------------------------------------------

    private fun apply(m: FloatArray, ox: Float, oy: Float) =
        floatArrayOf(m[0] * ox + m[1] * oy + m[2], m[3] * ox + m[4] * oy + m[5])

    /** Upright continuous point -> raw index-space point, written out per rotation. */
    private fun uprightToRawIndex(u: Float, v: Float, rotation: Int, rawW: Int, rawH: Int): FloatArray {
        val (x, y) = when (rotation) {
            0 -> u to v
            90 -> v to rawH - u
            180 -> rawW - u to rawH - v
            270 -> rawW - v to u
            else -> error("bad rotation")
        }
        return floatArrayOf(x - 0.5f, y - 0.5f)
    }

    private val rawW = 640
    private val rawH = 480

    @Test
    fun matrix_mapsOutputCentreToFaceCentre_forAllRotations() {
        for (rotation in listOf(0, 90, 180, 270)) {
            // Box well inside every upright orientation, so the crop centre is not clamped.
            val m = AffineWarp.buildInverseAffine(
                rawW, rawH, rotation, boxLeft = 150f, boxTop = 250f, boxRight = 250f, boxBottom = 350f,
                outSize = 112,
            )
            assertNotNull(m)
            val centre = apply(m!!, 55.5f, 55.5f) // continuous output centre (56, 56) as an index
            assertArrayEquals("rotation $rotation", uprightToRawIndex(200f, 300f, rotation, rawW, rawH), centre, 1e-3f)
        }
    }

    @Test
    fun matrix_mapsOutputCornersToCropCorners_forAllRotations() {
        val outSize = 112
        // Box 100x100 at (150,250): side = 120, crop = [140, 260] x [240, 360] upright.
        val k = 120f / outSize
        for (rotation in listOf(0, 90, 180, 270)) {
            val m = AffineWarp.buildInverseAffine(
                rawW, rawH, rotation, 150f, 250f, 250f, 350f, outSize = outSize,
            )!!
            // Output pixel centres sit half a source step inside the crop square's edges.
            val first = 0.5f * k
            val last = 120f - 0.5f * k
            assertArrayEquals(
                "top-left, rotation $rotation",
                uprightToRawIndex(140f + first, 240f + first, rotation, rawW, rawH), apply(m, 0f, 0f), 1e-3f,
            )
            assertArrayEquals(
                "bottom-right, rotation $rotation",
                uprightToRawIndex(140f + last, 240f + last, rotation, rawW, rawH),
                apply(m, outSize - 1f, outSize - 1f), 1e-3f,
            )
            assertArrayEquals(
                "top-right, rotation $rotation",
                uprightToRawIndex(140f + last, 240f + first, rotation, rawW, rawH),
                apply(m, outSize - 1f, 0f), 1e-3f,
            )
        }
    }

    @Test
    fun matrix_eyeAngle_rotatesOutputAxesAlongEyeLine_independentOfLabelOrder() {
        val angle = Math.toRadians(30.0)
        val (dx, dy) = (40 * cos(angle)).toFloat() to (40 * sin(angle)).toFloat()
        val a = AffineWarp.buildInverseAffine(
            rawW, rawH, 0, 150f, 150f, 250f, 250f,
            leftEyeX = 180f, leftEyeY = 180f, rightEyeX = 180f + dx, rightEyeY = 180f + dy,
        )!!.copyOf()
        val b = AffineWarp.buildInverseAffine(
            rawW, rawH, 0, 150f, 150f, 250f, 250f,
            leftEyeX = 180f + dx, leftEyeY = 180f + dy, rightEyeX = 180f, rightEyeY = 180f,
        )!!.copyOf()
        assertArrayEquals(a, b, 1e-5f)
        // Stepping +1 along output x moves along the eye line in the source, so eyes come out level.
        val k = 120f / 112f
        assertEquals(k * cos(angle).toFloat(), a[0], 1e-5f)
        assertEquals(k * sin(angle).toFloat(), a[3], 1e-5f)
        // Rotation is about the crop centre: the output centre still maps to the face centre.
        assertArrayEquals(floatArrayOf(199.5f, 199.5f), apply(a, 55.5f, 55.5f), 1e-3f)
    }

    @Test
    fun matrix_clampsCropInsideFrame() {
        // Box hugging the top-left corner: crop centre is pushed in to (half, half).
        val m = AffineWarp.buildInverseAffine(rawW, rawH, 0, 0f, 0f, 100f, 100f)!!
        val topLeft = apply(m, 0f, 0f)
        assertArrayEquals(floatArrayOf(0.5f * 120f / 112f - 0.5f, 0.5f * 120f / 112f - 0.5f), topLeft, 1e-3f)
    }

    @Test
    fun matrix_rejectsDegenerateBoxes() {
        assertNull(AffineWarp.buildInverseAffine(rawW, rawH, 0, 10f, 10f, 10f, 50f))     // zero width
        assertNull(AffineWarp.buildInverseAffine(rawW, rawH, 0, 700f, 10f, 800f, 50f))   // outside frame
        assertNull(AffineWarp.buildInverseAffine(rawW, rawH, 0, 10f, 10f, 15f, 15f))     // too small
        assertNull(AffineWarp.buildInverseAffine(0, rawH, 0, 10f, 10f, 100f, 100f))     // empty frame
    }

    @Test
    fun endToEnd_rotation90_brightSpotLandsAtExpectedOutputPixel() {
        // Raw 64x48 frame, rotated 90 deg to upright 48x64. A bright luma block at raw (40..43,
        // 10..13) is at upright x = H - y = 48 - 12 = 36, y = x = 42 (block centres).
        val f = i420(64, 48, 0, 0, { x, y -> if (x in 40..43 && y in 10..13) 255 else 0 }, { _, _ -> 128 }, { _, _ -> 128 })
        // Axis-aligned 40x40 crop centred at upright (24, 32) -> side 48, so k = 48/48 = 1.
        val m = AffineWarp.buildInverseAffine(64, 48, 90, 4f, 12f, 44f, 52f, outSize = 48, margin = 0.2f)!!
        val (_, out) = warp(f, m, outSize = 48)
        // Upright centre (36, 42) -> crop-relative (36, 34) continuous -> output index (35.5, 33.5).
        var sum = 0f; var sx = 0f; var sy = 0f
        for (i in 0 until 48 * 48) {
            val w = out[i * 3]
            sum += w; sx += w * (i % 48); sy += w * (i / 48)
        }
        assertEquals(35.5f, sx / sum, 0.05f)
        assertEquals(33.5f, sy / sum, 0.05f)
    }
}
