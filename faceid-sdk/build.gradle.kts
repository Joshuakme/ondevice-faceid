import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.localml.faceid.sdk"
    // Kept in sync with :app (whose Compose BOM requires API 37.1+). minSdk is what limits devices.
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        minSdk = 26
        // Shipped inside the AAR and applied automatically to any minified host app.
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Same ABIs as the demo app: real phones (arm64/armv7) plus x86_64 emulators.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }

        externalNativeBuild {
            cmake {
                // Statically link libc++ into libfaceid_native.so. With c++_shared the AAR would
                // ship its own libc++_shared.so, which collides with (or silently replaces) the
                // host app's copy from another native SDK: a classic source of ODR crashes and
                // "duplicate file" packaging errors. Safe here because no C++ types cross the
                // library boundary (the only interface is JNI's C ABI).
                arguments += "-DANDROID_STL=c++_static"
            }
        }
    }

    // Fused YUV -> normalized-tensor preprocessing (src/main/cpp). Optional at runtime: if the
    // .so fails to load, the SDK falls back to the identical Kotlin implementation.
    ndkVersion = "27.0.12077973"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // .tflite must stay uncompressed so it can be memory-mapped. Note: assets are packaged by the
    // *consuming app*, so the host must set this too (the demo app does); this covers the
    // library's own test/instrumentation APKs.
    androidResources { noCompress += "tflite" }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Session state machines are tested on the JVM; android.graphics.Rect etc. are stubs there.
    testOptions { unitTests.isReturnDefaultValues = true }
}

kotlin {
    // Every public declaration needs an explicit visibility and type: the public surface of the
    // SDK is a deliberate decision, never an accident of a missing `internal`.
    explicitApi()
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    // ImageAnalysis.Analyzer is part of the public API (FaceSession.analyzer).
    api(libs.camera.core)
    // StateFlow is part of the public API (FaceSession.state / frames).
    api(libs.coroutines.android)

    implementation(libs.mlkit.face)     // bundled model: works offline, no Play Services download
    implementation(libs.tflite)
    implementation(libs.tflite.gpu)
    implementation(libs.tflite.gpu.api)

    testImplementation(libs.junit)

    // Instrumented test comparing the native warp against the Kotlin oracle on a device.
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
