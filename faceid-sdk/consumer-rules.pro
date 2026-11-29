# Applied to host apps that minify. TFLite uses JNI + reflection (delegates, native callbacks),
# so R8 must not strip or rename its classes.
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**

# libfaceid_native binds its JNI method with RegisterNatives by class name + method name +
# signature (see jni_bridge.cpp), so both names must survive minification. If they did not,
# JNI_OnLoad fails and the SDK falls back to Kotlin preprocessing rather than crashing.
-keep class dev.localml.faceid.sdk.internal.nativebridge.NativePreprocessor {
    native <methods>;
}
