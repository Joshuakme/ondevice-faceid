// JNI glue for faceid_native. Contains no image-processing logic: it only translates Java
// objects into raw pointers + sizes, validates what JNI can tell us, and forwards to
// faceid::WarpYuvToTensor (yuv_warp.cpp).
//
// Error-handling policy (one rule for the whole boundary): NOTHING is thrown into Java.
// Every failure, including programmer errors, is reported as a negative return code that the
// Kotlin side maps to "skip this frame" plus a log line. Rationale: this runs per camera frame
// on the analysis thread; a pending Java exception there would tear down the analyzer for a
// condition (a HAL handing us an odd buffer) that is better handled by dropping one frame.
// C++ exceptions are never used either (no throwing code paths), so none can unwind through
// JNI frames, which is undefined behaviour.

#include <jni.h>
#include <android/log.h>

#include "yuv_warp.h"

namespace {

constexpr const char* kTag = "faceid_native";

// Must match the Kotlin declaration exactly. R8 safety: host apps minify; the consumer
// ProGuard rules shipped in the AAR keep this class name and its native method.
constexpr const char* kPreprocessorClass = "dev/localml/faceid/sdk/internal/nativebridge/NativePreprocessor";

// Codes for JNI-level failures, in addition to faceid::WarpResult.
constexpr jint kErrBadMatrixArray = faceid::kErrBadMatrix;

// Resolves a java.nio.ByteBuffer to (address, capacity).
//
// JNI pitfalls handled here:
// - GetDirectBufferAddress returns nullptr for heap (non-direct) buffers. Only direct buffers
//   have a stable native address; for those it is a zero-copy view, not a copy.
// - The address is the start of the buffer's memory, ignoring position()/limit(); capacity is
//   counted in *elements*, which for a ByteBuffer are bytes. The Kotlin oracle uses absolute
//   indexing from 0 and capacity() too, so both implementations agree on what they read.
// - The returned address is only valid while the Java buffer is reachable. That holds for the
//   duration of this call (the caller's frame keeps it alive); we never store it, nor any
//   jobject reference, beyond the call.
bool ResolveDirectBuffer(JNIEnv* env, jobject buffer, void** address, size_t* capacity) {
    if (buffer == nullptr) return false;
    void* addr = env->GetDirectBufferAddress(buffer);
    const jlong cap = env->GetDirectBufferCapacity(buffer);
    if (addr == nullptr || cap < 0) return false;
    *address = addr;
    *capacity = static_cast<size_t>(cap);
    return true;
}

// static native int nativeWarpYuvToTensor(ByteBuffer y, ByteBuffer u, ByteBuffer v,
//     int yRowStride, int uvRowStride, int uvPixelStride, int width, int height,
//     float[] inverseAffine, int outSize, ByteBuffer out, float mean, float std)
//
// `jclass` (not jobject) as the second parameter: the Kotlin function is @JvmStatic, so it is
// a static native method on the NativePreprocessor class.
jint NativeWarpYuvToTensor(JNIEnv* env, jclass /*clazz*/,
                           jobject y_buf, jobject u_buf, jobject v_buf,
                           jint y_row_stride, jint uv_row_stride, jint uv_pixel_stride,
                           jint width, jint height,
                           jfloatArray inverse_affine, jint out_size,
                           jobject out_buf, jfloat mean, jfloat std_dev) {
    faceid::YuvFrame frame{};
    void* y = nullptr;
    void* u = nullptr;
    void* v = nullptr;
    void* out = nullptr;
    size_t out_bytes = 0;
    if (!ResolveDirectBuffer(env, y_buf, &y, &frame.y_size) ||
        !ResolveDirectBuffer(env, u_buf, &u, &frame.u_size) ||
        !ResolveDirectBuffer(env, v_buf, &v, &frame.v_size) ||
        !ResolveDirectBuffer(env, out_buf, &out, &out_bytes)) {
        return faceid::kErrNullBuffer;
    }

    // The 6-float matrix is copied with GetFloatArrayRegion rather than pinned with
    // GetPrimitiveArrayCritical: copying 24 bytes is cheaper than entering a critical region,
    // and critical regions come with sharp edges (no other JNI calls until release, may block
    // the GC). Critical only pays off for large arrays. Length is checked first because
    // GetFloatArrayRegion raises ArrayIndexOutOfBoundsException on a short array, and a
    // pending exception would violate the "never throw" policy above.
    if (inverse_affine == nullptr || env->GetArrayLength(inverse_affine) != 6) return kErrBadMatrixArray;
    faceid::InverseAffine inverse{};
    env->GetFloatArrayRegion(inverse_affine, 0, 6, inverse.m);
    if (env->ExceptionCheck()) {  // defensive: cannot happen after the length check
        env->ExceptionClear();
        return kErrBadMatrixArray;
    }

    frame.y = static_cast<const uint8_t*>(y);
    frame.u = static_cast<const uint8_t*>(u);
    frame.v = static_cast<const uint8_t*>(v);
    frame.y_row_stride = y_row_stride;
    frame.uv_row_stride = uv_row_stride;
    frame.uv_pixel_stride = uv_pixel_stride;
    frame.width = width;
    frame.height = height;

    // Direct ByteBuffers from allocateDirect() are at least 8-byte aligned on Android's
    // allocators, so treating the output as float* is safe. TFLite's input buffer is created
    // with ByteOrder.nativeOrder(), so writing native floats is exactly what it reads.
    return faceid::WarpYuvToTensor(frame, inverse, out_size, static_cast<float*>(out),
                                   out_bytes / sizeof(float), mean, std_dev);
}

// Signature strings are checked by the VM against the actual Java method at RegisterNatives
// time, so a Kotlin/C++ mismatch fails loudly on load instead of at the first frame.
const JNINativeMethod kMethods[] = {
    {"nativeWarpYuvToTensor",
     "(Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;IIIII[FILjava/nio/ByteBuffer;FF)I",
     reinterpret_cast<void*>(NativeWarpYuvToTensor)},
};

}  // namespace

// The only exported symbol of libfaceid_native.so (everything else is hidden by
// -fvisibility=hidden, see CMakeLists.txt).
//
// Why RegisterNatives instead of `Java_dev_localml_..._nativeWarpYuvToTensor` name mangling:
// - Startup cost: with mangled names the VM resolves each native method lazily with a dlsym()
//   over the library's dynamic symbol table on first call; registering binds them once here.
// - Smaller attack/ABI surface: no long mangled symbols exported, only JNI_OnLoad.
// - R8 / refactor safety and explicit signature checking: binding is by (name, signature)
//   with the VM verifying the signature now. If a rename or a parameter change ever breaks the
//   contract, RegisterNatives fails, JNI_OnLoad returns JNI_ERR, System.loadLibrary throws, and
//   NativePreprocessor.isAvailable becomes false: the SDK falls back to the Kotlin path instead
//   of crashing later with UnsatisfiedLinkError mid-session.
//
// FindClass is called here (and not lazily from a native call) on purpose: in JNI_OnLoad it
// uses the class loader of the code that called System.loadLibrary, i.e. the app's loader.
// From a natively attached thread it would use the system loader and not find SDK classes.
// The jclass is a local reference and is not cached: nothing is held across calls.
extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;

    jclass clazz = env->FindClass(kPreprocessorClass);
    if (clazz == nullptr) {
        env->ExceptionClear();  // NoClassDefFoundError: report via return code, log for humans
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Class not found: %s", kPreprocessorClass);
        return JNI_ERR;
    }
    const jint rc = env->RegisterNatives(clazz, kMethods, sizeof(kMethods) / sizeof(kMethods[0]));
    env->DeleteLocalRef(clazz);
    if (rc != JNI_OK) {
        env->ExceptionClear();
        __android_log_print(ANDROID_LOG_ERROR, kTag, "RegisterNatives failed: %d", rc);
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}
