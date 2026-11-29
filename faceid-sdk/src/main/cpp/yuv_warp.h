// Fused camera-frame preprocessing for the face embedder.
//
// One pass over the 112x112 *output* replaces the whole Kotlin/Bitmap chain
// (YUV->RGB Bitmap, rotate to upright, rotate about the eye midpoint, crop, resize, normalise):
// for every output pixel an inverse affine transform gives the sub-pixel location in the RAW,
// sensor-oriented YUV_420_888 frame; Y, U and V are bilinearly sampled there, converted to RGB
// and normalised straight into the TFLite input tensor.
//
// Iterating over the output (an "inverse warp" / gather) is what makes the fusion possible:
// every output pixel is computed exactly once, no intermediate image is ever materialised, and
// the cost is proportional to 112*112, not to the camera resolution.
//
// This header is pure C++17 with no JNI or Android dependencies, so the algorithm can be built
// and tested on a desktop compiler. jni_bridge.cpp is the only file that knows about Java.
// The Kotlin reference implementation (dev.localml.faceid.sdk.internal.ml.AffineWarp) implements
// the identical algorithm and error codes and is used as the test oracle.

#pragma once

#include <cstddef>
#include <cstdint>

namespace faceid {

// Return codes, mirrored 1:1 by AffineWarp's constants on the Kotlin side.
// Negative values only, so callers can simply test `rc == kOk`.
enum WarpResult : int32_t {
    kOk = 0,
    kErrNullBuffer = -1,         // a plane / output pointer is null (e.g. a non-direct ByteBuffer)
    kErrBadDimensions = -2,      // width/height/outSize/strides are non-positive or inconsistent
    kErrPlaneTooSmall = -3,      // a plane buffer is smaller than its strides * rows require
    kErrOutputTooSmall = -4,     // output holds fewer than outSize*outSize*3 floats
    kErrBadMatrix = -5,          // inverse affine has a non-finite coefficient
    kErrBadNormalization = -6,   // std is zero / non-finite, or mean is non-finite
};

// Describes a YUV_420_888 frame exactly as android.media.Image exposes it.
//
// YUV_420_888 is a *family* of layouts: the chroma planes may be fully planar (I420,
// pixelStride = 1) or interleaved (NV12 / NV21, pixelStride = 2, where the U and V "planes" are
// two views into the same buffer offset by one byte). Rows may also be padded for alignment, so
// rowStride >= width. Honouring both strides (instead of assuming a tightly packed layout) is
// what makes this code correct across camera HALs.
struct YuvFrame {
    const uint8_t* y;
    const uint8_t* u;
    const uint8_t* v;
    size_t y_size;   // bytes addressable from y (ByteBuffer capacity)
    size_t u_size;
    size_t v_size;
    int32_t y_row_stride;
    int32_t uv_row_stride;
    int32_t uv_pixel_stride;
    int32_t width;   // luma width, raw sensor orientation
    int32_t height;  // luma height, raw sensor orientation
};

// Maps output pixel (ox, oy) to the raw-frame *index-space* luma coordinate (pixel centres at
// integers) that should be sampled:
//   src_x = m[0]*ox + m[1]*oy + m[2]
//   src_y = m[3]*ox + m[4]*oy + m[5]
// Half-pixel centre conventions, rotationDegrees and the eye alignment are all folded into
// these six numbers by AffineWarp.buildInverseAffine on the Kotlin side.
struct InverseAffine {
    float m[6];
};

// Writes out_size*out_size*3 float32 values (RGB, HWC, row-major, native byte order) to `out`:
// value = (channel - mean) / std, with channels in [0, 255] (BT.601 full range conversion).
// Samples outside the frame are clamped to the nearest edge pixel.
//
// `out_capacity_floats` is how many floats `out` can hold; it is validated, never trusted.
// Thread-safe: no global state. Never throws.
WarpResult WarpYuvToTensor(const YuvFrame& frame,
                           const InverseAffine& inverse,
                           int32_t out_size,
                           float* out,
                           size_t out_capacity_floats,
                           float mean,
                           float std_dev);

}  // namespace faceid
