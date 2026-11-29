package dev.localml.faceid.sdk.internal.nativebridge

import android.util.Log
import java.nio.ByteBuffer

/**
 * Kotlin face of `libfaceid_native.so` (src/main/cpp).
 *
 * The native method is bound in `JNI_OnLoad` via `RegisterNatives`, not by `Java_...` symbol
 * name; the consumer ProGuard rules keep this class and method name for minified host apps.
 * Callers must check [isAvailable] first: calling [nativeWarpYuvToTensor] when the library failed
 * to load throws [UnsatisfiedLinkError].
 */
internal object NativePreprocessor {

    private const val TAG = "NativePreprocessor"

    /**
     * Whether `libfaceid_native.so` loaded and registered its methods. Evaluated once (first
     * access, off the main thread in practice: the client resolves it while loading the model)
     * and logged once. False on an unsupported ABI, a stripped/corrupt APK split, or if
     * `JNI_OnLoad` rejected a Kotlin/C++ signature mismatch; the SDK then uses the Kotlin
     * implementation (`AffineWarp`), which produces the same tensor.
     */
    val isAvailable: Boolean by lazy {
        runCatching { System.loadLibrary("faceid_native") }
            .onSuccess { Log.i(TAG, "libfaceid_native loaded: native YUV preprocessing enabled") }
            .onFailure { Log.w(TAG, "libfaceid_native unavailable, using Kotlin preprocessing", it) }
            .isSuccess
    }

    /**
     * Fused rotate + eye-align + crop + resize + YUV->RGB + normalize of one camera frame into the
     * TFLite input tensor. Same contract as `AffineWarp.warpYuvToTensor`: read its KDoc for the
     * sampling and matrix conventions.
     *
     * All four buffers must be **direct** (`GetDirectBufferAddress` gives the native code a
     * zero-copy view; heap buffers have no stable address). They are indexed absolutely from 0
     * up to `capacity()`, ignoring position/limit, exactly like CameraX plane buffers expect.
     * [out] must be in native byte order (TFLite's input buffer is). Nothing is retained after
     * the call returns.
     *
     * @param inverseAffine 6 floats from `AffineWarp.buildInverseAffine`.
     * @return 0 on success, otherwise a negative code (never throws):
     *   -1 non-direct/null buffer, -2 bad dimensions or strides, -3 a plane is smaller than its
     *   strides require, -4 [out] smaller than `outSize*outSize*3*4` bytes, -5 matrix not 6
     *   finite floats, -6 non-finite mean / zero or non-finite std.
     */
    @JvmStatic
    external fun nativeWarpYuvToTensor(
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
    ): Int
}
