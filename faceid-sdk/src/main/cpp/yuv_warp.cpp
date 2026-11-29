#include "yuv_warp.h"

#include <algorithm>
#include <cmath>

namespace faceid {
namespace {

// Smallest number of bytes a plane must expose to be safely addressed at every
// (row < rows, col < cols). Deliberately NOT row_stride * rows: Android camera HALs commonly
// omit the padding after the last row, and for NV21 the "U plane" view ends one byte before
// the shared interleaved buffer does. Demanding stride*rows would reject legitimate frames.
// 64-bit arithmetic so a hostile stride cannot overflow the check itself.
inline uint64_t RequiredPlaneBytes(int32_t rows, int32_t cols, int32_t row_stride, int32_t pixel_stride) {
    return static_cast<uint64_t>(rows - 1) * static_cast<uint64_t>(row_stride) +
           static_cast<uint64_t>(cols - 1) * static_cast<uint64_t>(pixel_stride) + 1u;
}

// Bilinear sample of an 8-bit plane at index-space coordinate (x, y).
//
// Clamp-to-edge is done on the *coordinate* first, so the integer part is always a valid
// index and (int) truncation equals floor (x >= 0). The neighbour x0+1 is clamped separately
// so the last row/column samples itself instead of reading one past the end.
//
// `__restrict` promises the compiler that the plane does not alias the output tensor, which
// lets it keep loads in registers across the float stores in the caller.
inline float SamplePlane(const uint8_t* __restrict plane, int32_t row_stride, int32_t pixel_stride,
                         int32_t w, int32_t h, float x, float y) {
    x = std::min(std::max(x, 0.0f), static_cast<float>(w - 1));
    y = std::min(std::max(y, 0.0f), static_cast<float>(h - 1));
    const int32_t x0 = static_cast<int32_t>(x);
    const int32_t y0 = static_cast<int32_t>(y);
    const int32_t x1 = std::min(x0 + 1, w - 1);
    const int32_t y1 = std::min(y0 + 1, h - 1);
    const float fx = x - static_cast<float>(x0);
    const float fy = y - static_cast<float>(y0);

    // ptrdiff_t: row * stride can exceed 2^31 on pathological inputs; size was validated already.
    const uint8_t* r0 = plane + static_cast<ptrdiff_t>(y0) * row_stride;
    const uint8_t* r1 = plane + static_cast<ptrdiff_t>(y1) * row_stride;
    const float p00 = r0[static_cast<ptrdiff_t>(x0) * pixel_stride];
    const float p01 = r0[static_cast<ptrdiff_t>(x1) * pixel_stride];
    const float p10 = r1[static_cast<ptrdiff_t>(x0) * pixel_stride];
    const float p11 = r1[static_cast<ptrdiff_t>(x1) * pixel_stride];

    const float top = p00 + (p01 - p00) * fx;
    const float bottom = p10 + (p11 - p10) * fx;
    return top + (bottom - top) * fy;
}

inline float Clamp255(float v) { return std::min(std::max(v, 0.0f), 255.0f); }

}  // namespace

WarpResult WarpYuvToTensor(const YuvFrame& f,
                           const InverseAffine& inv,
                           int32_t out_size,
                           float* out,
                           size_t out_capacity_floats,
                           float mean,
                           float std_dev) {
    // ---- Validation: every index computed below is proven in-bounds by these checks. ----------
    if (f.y == nullptr || f.u == nullptr || f.v == nullptr || out == nullptr) return kErrNullBuffer;
    if (f.width <= 0 || f.height <= 0 || out_size <= 0) return kErrBadDimensions;

    // 4:2:0 chroma is half resolution in both axes, rounding up for odd sizes.
    const int32_t cw = (f.width + 1) / 2;
    const int32_t ch = (f.height + 1) / 2;
    if (f.y_row_stride < f.width || f.uv_pixel_stride < 1 ||
        static_cast<int64_t>(f.uv_row_stride) < static_cast<int64_t>(cw - 1) * f.uv_pixel_stride + 1) {
        return kErrBadDimensions;
    }

    if (f.y_size < RequiredPlaneBytes(f.height, f.width, f.y_row_stride, 1) ||
        f.u_size < RequiredPlaneBytes(ch, cw, f.uv_row_stride, f.uv_pixel_stride) ||
        f.v_size < RequiredPlaneBytes(ch, cw, f.uv_row_stride, f.uv_pixel_stride)) {
        return kErrPlaneTooSmall;
    }

    const uint64_t needed = static_cast<uint64_t>(out_size) * static_cast<uint64_t>(out_size) * 3u;
    if (out_capacity_floats < needed) return kErrOutputTooSmall;

    // These std::isfinite checks are one reason the library is NOT built with -ffast-math:
    // fast-math lets the compiler assume NaN/Inf never occur and fold isfinite() to `true`,
    // silently deleting exactly the validation that protects us from a bad matrix.
    for (float c : inv.m) {
        if (!std::isfinite(c)) return kErrBadMatrix;
    }
    if (!std::isfinite(mean) || !std::isfinite(std_dev) || std_dev == 0.0f) return kErrBadNormalization;

    // ---- Hot loop: 112*112 = 12,544 iterations. --------------------------------------------
    // Multiply by the reciprocal instead of dividing per channel: one division total.
    const float inv_std = 1.0f / std_dev;
    const float a = inv.m[0], b = inv.m[1], c = inv.m[2];
    const float d = inv.m[3], e = inv.m[4], g = inv.m[5];

    float* __restrict dst = out;
    for (int32_t oy = 0; oy < out_size; ++oy) {
        // Row-invariant part hoisted out of the inner loop. The source coordinate is computed
        // directly as base + a*ox (not accumulated with += a) so rounding error does not grow
        // along the row and the result matches the Kotlin oracle closely.
        const float row_x = b * static_cast<float>(oy) + c;
        const float row_y = e * static_cast<float>(oy) + g;
        for (int32_t ox = 0; ox < out_size; ++ox) {
            const float sx = a * static_cast<float>(ox) + row_x;
            const float sy = d * static_cast<float>(ox) + row_y;

            const float yv = SamplePlane(f.y, f.y_row_stride, 1, f.width, f.height, sx, sy);

            // Chroma siting: chroma sample j covers luma [2j, 2j+2), so its centre sits at luma
            // index 2j + 0.5 (centred / JPEG siting). Inverting: chroma = luma * 0.5 - 0.25.
            const float cx = sx * 0.5f - 0.25f;
            const float cy = sy * 0.5f - 0.25f;
            const float uv = SamplePlane(f.u, f.uv_row_stride, f.uv_pixel_stride, cw, ch, cx, cy) - 128.0f;
            const float vv = SamplePlane(f.v, f.uv_row_stride, f.uv_pixel_stride, cw, ch, cx, cy) - 128.0f;

            // BT.601 full range ("JFIF") YUV->RGB: Android camera YUV_420_888 is full range.
            // Interpolating Y/U/V before converting is exact for this linear transform (up to
            // the final clamp), and saves 3x the conversion work versus converting 4 neighbours.
            const float r = Clamp255(yv + 1.402f * vv);
            const float gr = Clamp255(yv - 0.344136f * uv - 0.714136f * vv);
            const float bl = Clamp255(yv + 1.772f * uv);

            // HWC float32: exactly the [1, H, W, 3] NHWC layout TFLite expects, so the
            // interpreter consumes this buffer with no further conversion.
            dst[0] = (r - mean) * inv_std;
            dst[1] = (gr - mean) * inv_std;
            dst[2] = (bl - mean) * inv_std;
            dst += 3;
        }
    }

    // Performance notes / next steps:
    // - This is a gather: each output pixel reads from data-dependent addresses, so the compiler
    //   cannot auto-vectorise the loads; it does vectorise/schedule the float math. At 12.5k
    //   pixels the whole pass is well under a millisecond on a modern ARM core, dwarfed by
    //   inference, so it stays scalar and readable.
    // - If it ever mattered: compute 4 output pixels per iteration with NEON (vld1/vmla for the
    //   coordinate and colour math, scalar or vtbl gathers for the samples), or for an
    //   axis-aligned crop delegate to libyuv (NV21ToARGB + ARGBScale + ARGBRotate) which has
    //   hand-tuned NEON paths. Deliberately not added: one more dependency for a pass that is
    //   not the bottleneck.
    return kOk;
}

}  // namespace faceid
