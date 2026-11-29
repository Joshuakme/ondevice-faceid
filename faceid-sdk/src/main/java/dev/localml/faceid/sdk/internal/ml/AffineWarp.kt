package dev.localml.faceid.sdk.internal.ml

import java.nio.ByteBuffer
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Fused camera-frame preprocessing in pure Kotlin: the reference implementation of
 * `src/main/cpp/yuv_warp.cpp`.
 *
 * It serves two purposes:
 * 1. **Fallback** when `libfaceid_native.so` cannot be loaded (or the host forces
 *    `Preprocessing.KOTLIN`), so the camera path never depends on native code being present.
 * 2. **Test oracle**: it implements the identical algorithm, takes the identical inputs
 *    (`ByteBuffer`s + strides, absolute indexing from 0, `capacity()` as the size) and returns the
 *    identical error codes, so JVM unit tests pin down the semantics and an instrumented test
 *    checks native == Kotlin on random frames.
 *
 * No Android types are used, so everything here runs in plain JVM unit tests.
 */
internal object AffineWarp {

    // Return codes; must stay in sync with faceid::WarpResult in yuv_warp.h.
    const val OK: Int = 0
    const val ERR_NULL_BUFFER: Int = -1
    const val ERR_BAD_DIMENSIONS: Int = -2
    const val ERR_PLANE_TOO_SMALL: Int = -3
    const val ERR_OUTPUT_TOO_SMALL: Int = -4
    const val ERR_BAD_MATRIX: Int = -5
    const val ERR_BAD_NORMALIZATION: Int = -6

    /** Below this crop side (upright px) there is not enough face detail to embed. Matches FaceAligner. */
    private const val MIN_SIDE_PX = 16f

    /**
     * Fills [out] with `outSize * outSize * 3` floats (RGB, HWC, row-major, in [out]'s byte order,
     * which must be native order for TFLite): `(channel - mean) / std`.
     *
     * For each output pixel `(ox, oy)` the source luma coordinate is
     * `(m0*ox + m1*oy + m2, m3*ox + m4*oy + m5)` in raw-frame index space (pixel centres at
     * integers; see [buildInverseAffine]). Y, U and V are bilinearly sampled there honouring row
     * and pixel strides (I420 = pixel stride 1, NV12/NV21 = 2), clamped to the frame edge, then
     * converted with BT.601 full-range coefficients.
     *
     * @return [OK] or one of the negative `ERR_*` codes; [out] is untouched on error.
     */
    fun warpYuvToTensor(
        y: ByteBuffer,
        u: ByteBuffer,
        v: ByteBuffer,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        width: Int,
        height: Int,
        inverseAffine: FloatArray,
        outSize: Int,
        out: ByteBuffer,
        mean: Float,
        std: Float,
    ): Int {
        if (width <= 0 || height <= 0 || outSize <= 0) return ERR_BAD_DIMENSIONS
        val cw = (width + 1) / 2
        val ch = (height + 1) / 2
        if (yRowStride < width || uvPixelStride < 1 ||
            uvRowStride.toLong() < (cw - 1).toLong() * uvPixelStride + 1
        ) return ERR_BAD_DIMENSIONS

        // Minimal addressable size, not stride*rows: HALs often omit the last row's padding.
        if (y.capacity() < requiredPlaneBytes(height, width, yRowStride, 1) ||
            u.capacity() < requiredPlaneBytes(ch, cw, uvRowStride, uvPixelStride) ||
            v.capacity() < requiredPlaneBytes(ch, cw, uvRowStride, uvPixelStride)
        ) return ERR_PLANE_TOO_SMALL

        if (out.capacity() / 4L < outSize.toLong() * outSize * 3) return ERR_OUTPUT_TOO_SMALL
        if (inverseAffine.size != 6 || inverseAffine.any { !it.isFinite() }) return ERR_BAD_MATRIX
        if (!mean.isFinite() || !std.isFinite() || std == 0f) return ERR_BAD_NORMALIZATION

        val invStd = 1f / std
        val a = inverseAffine[0]; val b = inverseAffine[1]; val c = inverseAffine[2]
        val d = inverseAffine[3]; val e = inverseAffine[4]; val g = inverseAffine[5]

        var byteIndex = 0
        for (oy in 0 until outSize) {
            val rowX = b * oy + c
            val rowY = e * oy + g
            for (ox in 0 until outSize) {
                val sx = a * ox + rowX
                val sy = d * ox + rowY

                val yv = sample(y, yRowStride, 1, width, height, sx, sy)
                // Centred 4:2:0 chroma siting: chroma j is centred on luma index 2j + 0.5.
                val cx = sx * 0.5f - 0.25f
                val cy = sy * 0.5f - 0.25f
                val uv = sample(u, uvRowStride, uvPixelStride, cw, ch, cx, cy) - 128f
                val vv = sample(v, uvRowStride, uvPixelStride, cw, ch, cx, cy) - 128f

                val r = clamp255(yv + 1.402f * vv)
                val gr = clamp255(yv - 0.344136f * uv - 0.714136f * vv)
                val bl = clamp255(yv + 1.772f * uv)

                // Absolute puts: no position bookkeeping and no FloatBuffer view allocation.
                out.putFloat(byteIndex, (r - mean) * invStd)
                out.putFloat(byteIndex + 4, (gr - mean) * invStd)
                out.putFloat(byteIndex + 8, (bl - mean) * invStd)
                byteIndex += 12
            }
        }
        return OK
    }

    /**
     * Builds the 6-float inverse affine consumed by [warpYuvToTensor] / the native warp, mapping
     * output pixel index -> raw (unrotated, sensor-oriented) frame luma index.
     *
     * The crop is defined exactly like [FaceAligner.alignAndCrop], in *upright* coordinates
     * (what ML Kit returns when given rotationDegrees): a square of side
     * `max(boxW, boxH) * (1 + margin)` (clamped to the upright frame) centred on the box
     * (clamped so the square stays inside), rotated about its centre by the eye-line angle so
     * that the eyes come out horizontal. Without both eyes the crop is axis-aligned.
     *
     * Composition (continuous coordinates, pixel `i` spans `[i, i+1)`):
     * 1. output index -> continuous: `o + 0.5`
     * 2. -> crop-centred offset: `t = (o + 0.5) * side / outSize - side / 2`
     * 3. -> upright: `p = centre + R(angle) * t` (the inverse of rotating by -angle about the
     *    eye midpoint and cropping around the rotated centre, which simplifies to this)
     * 4. -> raw: undo `rotationDegrees` (the clockwise rotation that makes the raw frame upright)
     * 5. -> raw index space: `- 0.5`
     *
     * @param rawWidth width of the frame as delivered by the camera (before rotation).
     * @param rawHeight height of the frame as delivered by the camera.
     * @param rotationDegrees `ImageInfo.rotationDegrees`: 0, 90, 180 or 270.
     * @param leftEyeX eye landmarks in upright coordinates; pass `Float.NaN` when unavailable.
     * @param out destination for the 6 coefficients (reused per frame to avoid allocation).
     * @return [out], or null if the box is degenerate, outside the frame, or too small.
     */
    fun buildInverseAffine(
        rawWidth: Int,
        rawHeight: Int,
        rotationDegrees: Int,
        boxLeft: Float,
        boxTop: Float,
        boxRight: Float,
        boxBottom: Float,
        leftEyeX: Float = Float.NaN,
        leftEyeY: Float = Float.NaN,
        rightEyeX: Float = Float.NaN,
        rightEyeY: Float = Float.NaN,
        outSize: Int = 112,
        margin: Float = 0.2f,
        out: FloatArray = FloatArray(6),
    ): FloatArray? {
        require(out.size == 6) { "out must hold 6 floats" }
        if (rawWidth <= 0 || rawHeight <= 0 || outSize <= 0) return null
        val rotation = ((rotationDegrees % 360) + 360) % 360
        require(rotation % 90 == 0) { "rotationDegrees must be a multiple of 90, was $rotationDegrees" }
        val uprightW = if (rotation % 180 == 0) rawWidth else rawHeight
        val uprightH = if (rotation % 180 == 0) rawHeight else rawWidth

        val boxW = boxRight - boxLeft
        val boxH = boxBottom - boxTop
        if (!(boxW > 0f && boxH > 0f)) return null // also rejects NaN
        if (boxRight <= 0f || boxBottom <= 0f || boxLeft >= uprightW || boxTop >= uprightH) return null

        // Doubles for the geometry: a few extra bits cost nothing here and keep the float
        // coefficients as accurate as possible.
        val side = min(max(boxW, boxH).toDouble() * (1.0 + margin), min(uprightW, uprightH).toDouble())
        if (side < MIN_SIDE_PX) return null
        val half = side / 2.0
        val cx = ((boxLeft + boxRight) / 2.0).coerceIn(half, uprightW - half)
        val cy = ((boxTop + boxBottom) / 2.0).coerceIn(half, uprightH - half)

        var angle = 0.0
        if (leftEyeX.isFinite() && leftEyeY.isFinite() && rightEyeX.isFinite() && rightEyeY.isFinite()) {
            // Order by x so the angle is in (-90, 90) degrees regardless of mirroring or which
            // landmark ML Kit labels "left" (the subject's left = image right when unmirrored).
            val swap = leftEyeX > rightEyeX
            val ax = if (swap) rightEyeX else leftEyeX
            val ay = if (swap) rightEyeY else leftEyeY
            val bx = if (swap) leftEyeX else rightEyeX
            val by = if (swap) leftEyeY else rightEyeY
            angle = atan2((by - ay).toDouble(), (bx - ax).toDouble())
        }
        val cosA = cos(angle)
        val sinA = sin(angle)

        // Steps 1-3: upright = A * o + bias.
        val k = side / outSize
        val h0 = 0.5 * k - half // constant term of t in both axes
        val ua = k * cosA
        val ub = -k * sinA
        val uc = cx + (cosA - sinA) * h0
        val ud = k * sinA
        val ue = k * cosA
        val uf = cy + (sinA + cosA) * h0

        // Step 4: raw = P * upright + q, for the clockwise rotation that made raw upright.
        //   0:   x = u          y = v
        //   90:  x = v          y = H - u
        //   180: x = W - u      y = H - v
        //   270: x = W - v      y = u
        val w = rawWidth.toDouble()
        val h = rawHeight.toDouble()
        var p00 = 0.0; var p01 = 0.0; var q0 = 0.0
        var p10 = 0.0; var p11 = 0.0; var q1 = 0.0
        when (rotation) {
            0 -> { p00 = 1.0; p11 = 1.0 }
            90 -> { p01 = 1.0; p10 = -1.0; q1 = h }
            180 -> { p00 = -1.0; q0 = w; p11 = -1.0; q1 = h }
            else -> { p01 = -1.0; q0 = w; p10 = 1.0 }
        }

        // Compose and apply step 5 (continuous -> index space).
        out[0] = (p00 * ua + p01 * ud).toFloat()
        out[1] = (p00 * ub + p01 * ue).toFloat()
        out[2] = (p00 * uc + p01 * uf + q0 - 0.5).toFloat()
        out[3] = (p10 * ua + p11 * ud).toFloat()
        out[4] = (p10 * ub + p11 * ue).toFloat()
        out[5] = (p10 * uc + p11 * uf + q1 - 0.5).toFloat()
        return out
    }

    private fun requiredPlaneBytes(rows: Int, cols: Int, rowStride: Int, pixelStride: Int): Long =
        (rows - 1).toLong() * rowStride + (cols - 1).toLong() * pixelStride + 1

    /** Bilinear, clamp-to-edge; identical arithmetic to SamplePlane in yuv_warp.cpp. */
    private fun sample(plane: ByteBuffer, rowStride: Int, pixelStride: Int, w: Int, h: Int, xIn: Float, yIn: Float): Float {
        val x = min(max(xIn, 0f), (w - 1).toFloat())
        val y = min(max(yIn, 0f), (h - 1).toFloat())
        val x0 = x.toInt()
        val y0 = y.toInt()
        val x1 = min(x0 + 1, w - 1)
        val y1 = min(y0 + 1, h - 1)
        val fx = x - x0
        val fy = y - y0
        val r0 = y0 * rowStride
        val r1 = y1 * rowStride
        val p00 = (plane.get(r0 + x0 * pixelStride).toInt() and 0xFF).toFloat()
        val p01 = (plane.get(r0 + x1 * pixelStride).toInt() and 0xFF).toFloat()
        val p10 = (plane.get(r1 + x0 * pixelStride).toInt() and 0xFF).toFloat()
        val p11 = (plane.get(r1 + x1 * pixelStride).toInt() and 0xFF).toFloat()
        val top = p00 + (p01 - p00) * fx
        val bottom = p10 + (p11 - p10) * fx
        return top + (bottom - top) * fy
    }

    private fun clamp255(v: Float): Float = min(max(v, 0f), 255f)
}
