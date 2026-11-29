# Local Face ID: On-Device Face Verification SDK + Active Liveness (Android)

An Android **face-verification SDK** (`:faceid-sdk`) plus a **demo app** (`:app`) that uses it. Everything runs on the device: real-time face detection, face recognition (1:1 verification and 1:N identification) and active liveness (challenge-response). It's written in Kotlin with a small C++/JNI preprocessing layer, CameraX, ML Kit and a MobileFaceNet TFLite (LiteRT) model, and the demo UI is Jetpack Compose.

> The demo app has **no network access**: `INTERNET` is removed from its merged manifest.
> No frame, embedding or template leaves the phone.

**Status:** it builds, and the 58 JVM unit tests pass locally. It has **not yet been run on a physical device**, so the performance table below is still empty.

Docs:
- [`docs/SDK_GUIDE.md`](docs/SDK_GUIDE.md): SDK design, the full public API, integration samples, the native (C++/JNI) layer, and a hardening roadmap.

---

## Why this project (mapping to the role)

I built this as a working small-scale version of the client side of a **risk-control / identity-verification (KYC)** flow:
camera capture → on-device preprocessing → on-device inference → decision. It's packaged the way an identity team would ship it: as a library that several apps consume.

| Role requirement | Where it shows up in this project |
|---|---|
| Client-side libraries / frameworks | `:faceid-sdk` Android library with an `explicitApi()` public surface, typed errors, consumer R8 rules and a minimal manifest. `:app` consumes it like a third-party integrator. |
| Lightweight face recognition / liveness models running locally | MobileFaceNet TFLite embedder + ML Kit detector, all on-device |
| Optimized on-device inference | Memory-mapped model, GPU delegate with CPU/XNNPACK fallback, preallocated direct buffers, quality gates that skip inference, embedding switched off during liveness |
| C++ / JNI | One fused native pass from raw YUV_420_888 to the normalised model input: `RegisterNatives`, direct `ByteBuffer`s, `c++_static`, hidden symbols, 16 KB page alignment, Kotlin fallback and oracle tests |
| Camera stream management, real-time frame processing | Host-owned CameraX `Preview` + `ImageAnalysis` (`STRATEGY_KEEP_ONLY_LATEST`, ~640x480 YUV, single-thread analyzer). The SDK plugs in as an `ImageAnalysis.Analyzer`. |
| Face detection, liveness, anti-spoofing | ML Kit landmarks / classification / Euler angles + randomized challenge-response liveness state machine + tracking-ID face-swap guard |
| User action recognition flow | Blink / turn left / turn right / smile challenges, with timeouts and multi-face rejection |
| Architecture & Jetpack | Two modules; Compose UI, ViewModel + `StateFlow`; sealed `SessionState` state machine exposed as `StateFlow` |
| Security of biometric data | Opaque templates, AES-256-GCM with a Keystore key, no-backup storage, no `INTERNET` in the demo |
| Engineering quality | 58 JVM unit tests (matcher, liveness, session state machines, public API, the warp algorithm) + an instrumented native-vs-Kotlin test; live performance HUD |

---

## Features

- **Real-time face detection** with ML Kit (bundled model, fast mode, landmarks, eye-open / smile classification, head Euler angles, face tracking IDs).
- **Fused native preprocessing**: for each of the 112×112 output pixels, one C++ pass maps back into the **raw** camera frame with an inverse affine transform, bilinearly samples Y/U/V (honouring row and pixel strides, so I420 and NV12/NV21 both work), converts BT.601 YUV → RGB, normalises with `(x − 127.5) / 128`, and writes float32 straight into the TFLite input buffer. Rotation, eye alignment, crop, resize, colour conversion and normalisation happen in one loop, with zero Bitmap allocations and no pixel copies across JNI. An identical Kotlin implementation is the fallback and the test oracle.
- **Face embedding**: MobileFaceNet TFLite → 192-d vector → L2-normalized.
- **Enrollment**: 5 quality-gated samples (at least 300 ms apart) are averaged into one template, then re-normalized.
- **Verification**: 1:1 against a claimed user, or 1:N over everyone enrolled. Cosine similarity, accept at ≥ **0.70**. A 1:N reject returns no user id, so it doesn't reveal the nearest enrolled identity.
- **Active liveness**: a randomized sequence of 2 challenges (blink, turn left, turn right, smile), 8 s each. More than one face fails the session, the matching phase has its own timeout, and the face that's matched must have the same tracking ID as the face that passed liveness.
- **Quality gates**: embedding is skipped when the face is narrower than 80 px or `|yaw| > 20°`, which saves compute and avoids bad matches.
- **Overlay**: face boxes mapped from upright image coordinates to `PreviewView` (`FILL_CENTER`) coordinates, mirrored for the front camera (`CoordinateMapper`).
- **Performance HUD**: FPS, detection ms, preprocessing ms, embedding ms, the preprocessing path (native C++ or Kotlin) and the inference backend (GPU or CPU).
- **Secure storage**: templates are encrypted with AES-256-GCM in the app's no-backup directory. The key is generated in and never leaves the Android Keystore.

---

## Architecture

```mermaid
flowchart LR
    subgraph APP[":app (demo host)"]
        UI[Compose screens<br/>overlay + HUD]
        VM[FaceViewModel<br/>UiState StateFlow]
        CAM[CameraX Preview +<br/>ImageAnalysis<br/>YUV_420_888 ~640x480<br/>KEEP_ONLY_LATEST<br/>single-thread executor]
        FWD[ForwardingAnalyzer<br/>bound once]
    end

    subgraph API[":faceid-sdk public API (explicitApi)"]
        FID[FaceId.create]
        CLI[FaceIdClient<br/>startEnrollment / startVerification<br/>extractTemplate / compare / templates]
        SES[FaceSession<br/>analyzer, state, frames, cancel]
    end

    subgraph INT[":faceid-sdk internal pipeline"]
        AN[FaceAnalyzer]
        DET[ML Kit detector<br/>landmarks, classification,<br/>Euler angles, tracking]
        QG{Quality gate<br/>width ≥ 80 px<br/>abs yaw ≤ 20°}
        subgraph WARP["Fused warp (under the inference lock)"]
            NAT[libfaceid_native.so<br/>C++17 via JNI<br/>RegisterNatives]
            KT[AffineWarp<br/>Kotlin twin:<br/>fallback + oracle]
        end
        EMB[LockedEmbedder → FaceEmbedder<br/>MobileFaceNet TFLite<br/>GPU delegate or CPU x4 XNNPACK]
        SM[Session state machines<br/>Enrollment / Verification<br/>LivenessChecker, FaceMatcher]
        ST[(FaceRepository<br/>AES-256-GCM, Keystore key<br/>noBackupFilesDir)]
    end

    UI <--> VM
    VM --> FID --> CLI --> SES
    CAM --> FWD --> SES
    SES --> AN --> DET --> QG
    QG -- pass + embedding phase --> WARP --> EMB --> SM
    DET -- signals --> SM
    SM <--> ST
    SM -- "state + frames (StateFlow)" --> VM
```

- **The host owns the camera.** The SDK never opens it: `:app` binds its own CameraX use cases and attaches the SDK's analyzer. The demo binds one stable `ForwardingAnalyzer` and points it at the current session's analyzer, so starting a new session (Retry) doesn't rebind CameraX.
- **Threading.** Frames arrive on the host's single-thread analysis executor and are processed in order. The TFLite `Interpreter` is not thread-safe and is shared by sessions and `extractTemplate()`, so `LockedEmbedder` serialises every inference with one lock. The native warp writes into the interpreter's input buffer, so it runs under that same lock. `close()` waits for an in-flight inference before freeing native memory. Results reach the UI through `StateFlow`.
- **Backpressure.** `STRATEGY_KEEP_ONLY_LATEST` drops frames while the analyzer is busy, so latency stays bounded instead of a queue building up. Every `ImageProxy` is closed in `finally`; otherwise CameraX stops delivering frames.
- **One session per client.** Starting a session cancels the previous one (it ends with `FaceIdError.Cancelled`).

---

## Project structure

```
.
├── settings.gradle.kts                include(":app"), include(":faceid-sdk")
├── gradle/libs.versions.toml          version catalog shared by both modules
├── faceid-sdk/                        Android library: the product
│   ├── build.gradle.kts               explicitApi(), consumerProguardFiles, NDK 27 + CMake 3.22.1, c++_static
│   ├── consumer-rules.pro             keeps TFLite JNI classes + NativePreprocessor's native method in host R8
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml    declares only CAMERA (documents the TFLite permission caveat)
│       │   ├── assets/faceid/
│       │   │   ├── mobilefacenet.tflite   downloaded, stored uncompressed (noCompress)
│       │   │   └── README.md          model contract
│       │   ├── cpp/
│       │   │   ├── CMakeLists.txt     libfaceid_native: -fvisibility=hidden, -fno-exceptions, 16 KB pages
│       │   │   ├── yuv_warp.h/.cpp    the fused warp: pure C++17, no JNI
│       │   │   └── jni_bridge.cpp     JNI_OnLoad + RegisterNatives, direct-buffer glue
│       │   └── java/dev/localml/faceid/sdk/
│       │       ├── FaceId.kt, FaceIdClient.kt, FaceIdConfig.kt, FaceIdError.kt, FaceSession.kt,
│       │       │   FaceTemplate.kt, TemplateStore.kt, CoordinateMapper.kt          public API
│       │       └── internal/
│       │           ├── FaceIdClientImpl.kt, StillImageExtractor.kt, TemplateStoreImpl.kt
│       │           ├── camera/        FaceAnalyzer (the ImageAnalysis.Analyzer), QualityGate
│       │           ├── ml/            AffineWarp, FaceAligner, FaceEmbedder, LockedEmbedder,
│       │           │                  FaceMatcher, LivenessChecker, FaceSignals, VectorMath
│       │           ├── nativebridge/  NativePreprocessor (loadLibrary + external fun)
│       │           ├── session/       BaseSession/SessionHost, EnrollmentSession, VerificationSession
│       │           └── data/          FaceRepository, TemplateCipher (Keystore AES-256-GCM)
│       ├── test/                      58 JVM unit tests
│       └── androidTest/               NativePreprocessorTest: native vs Kotlin oracle, error codes, timing
├── app/                               demo host app: public SDK API only
│   ├── build.gradle.kts               implementation(project(":faceid-sdk")) + CameraX camera2/lifecycle/view
│   └── src/main/
│       ├── AndroidManifest.xml        strips INTERNET, ACCESS_NETWORK_STATE and TFLite-implied permissions; allowBackup=false
│       └── java/dev/localml/faceid/   MainActivity, ui/ (CameraPreview, FaceViewModel, FaceOverlay, Screens, theme)
├── scripts/                           download_model.ps1 / download_model.sh
└── docs/                              SDK_GUIDE.md
```

---

## Tech stack

| Area | Choice |
|---|---|
| Build | Gradle 9.6 (wrapper), AGP 9.5.3 (built-in Kotlin support), Kotlin 2.4.21, version catalog |
| SDK levels | compileSdk 37.1; `:faceid-sdk` minSdk 26; `:app` minSdk 31, targetSdk 37 |
| Language | Kotlin (SDK bytecode targets Java 17, app targets Java 21) + C++17 (NDK 27.0.12077973, CMake 3.22.1) |
| UI (demo) | Jetpack Compose (BOM 2026.11.01), ViewModel, StateFlow |
| Camera | CameraX 1.7.0 (`camera-core` is an `api` dependency of the SDK; the app adds `camera2`, `lifecycle`, `view`) |
| Face detection | ML Kit Face Detection 16.1.7 (bundled model) |
| Face recognition | MobileFaceNet, TensorFlow Lite 2.17.0 + GPU delegate |
| Preprocessing | Custom fused YUV → tensor warp in C++ (JNI, `c++_static`) with a pure-Kotlin twin |
| Storage / crypto | Android Keystore, AES-256-GCM (`javax.crypto`), `AtomicFile` |
| Tests | JUnit 4 on the JVM; AndroidX Test for the instrumented native test |

---

## Setup

**Requirements**
- **Android Studio**: a recent version that supports AGP 9.5. Gradle sync will tell you if yours is too old.
- **JDK 21.** Gradle 9 itself needs JDK 17 or newer to run, but `:app` compiles to Java 21 bytecode, so use JDK 21+. Android Studio's bundled JBR 21 works: set *Settings → Build, Execution, Deployment → Build Tools → Gradle → Gradle JDK* to it. On the command line, point `JAVA_HOME` at a JDK 21.
- **Android SDK Platform 37.1** (compileSdk), installed through the SDK Manager.
- **NDK 27.0.12077973** and **CMake 3.22.1**, both needed to build `libfaceid_native.so`. Install them via *SDK Manager → SDK Tools* (tick "Show Package Details" to pick these exact versions). AGP can sometimes download a missing NDK automatically if the SDK licenses are accepted, but installing them yourself is the reliable route.
- A **real Android device with a front camera** (Android 12 / API 31+ for the demo app; the SDK itself supports API 26+). Emulators don't give realistic camera input or performance numbers.

**Steps**

1. Open the project folder in Android Studio and let Gradle sync.
2. Make sure the face embedding model is at `faceid-sdk/src/main/assets/faceid/mobilefacenet.tflite`. It's third-party weights and isn't meant to be committed; if it's missing, download it:
   ```powershell
   # Windows
   powershell -ExecutionPolicy Bypass -File scripts\download_model.ps1
   ```
   ```bash
   # macOS / Linux
   chmod +x scripts/download_model.sh && ./scripts/download_model.sh
   ```
   The script prints the file size and SHA-256 but doesn't check them, so compare against the reference file:

   | Property | Value |
   |---|---|
   | Size | 5,233,552 bytes |
   | SHA-256 | `be4bc7cfc53f7bc336d0f28b1ab92535f618c913a422b683210750f6b5354854` |
   | Input | `float32 [1, 112, 112, 3]`, RGB, `(x − 127.5) / 128` |
   | Output | `float32 [1, 192]` embedding |

   **Check the model's license** before you publish anything. See [`faceid-sdk/src/main/assets/faceid/README.md`](faceid-sdk/src/main/assets/faceid/README.md) for the full model contract and why the file must stay uncompressed.
3. Build:
   ```bash
   ./gradlew assembleDebug        # Windows: gradlew.bat assembleDebug
   ```
4. Install and run on a device, then grant the camera permission.
5. Run the JVM unit tests (no device needed):
   ```bash
   ./gradlew :faceid-sdk:testDebugUnitTest
   ```
6. Optional: run the instrumented native-vs-Kotlin test on a connected device or emulator (it logs timings under the `NativePreprocessorTest` logcat tag):
   ```bash
   ./gradlew :faceid-sdk:connectedDebugAndroidTest
   ```

---

## Permissions

- **The SDK declares only `CAMERA`.** It never opens the camera itself; the host binds the SDK's analyzer to its own CameraX use case and requests the runtime permission.
- **The SDK deliberately does not strip permissions.** `tools:node="remove"` in a library manifest would be merged into every host app and could break the host's own networking. Removing permissions is a host decision.
- **A dependency drags in permissions.** `tensorflow-lite-gpu-api` ships a manifest without `targetSdkVersion`, so the manifest merger *implies* `WRITE_EXTERNAL_STORAGE`, `READ_EXTERNAL_STORAGE` and `READ_PHONE_STATE` in the host. Nothing uses them. The SDK manifest documents this, and the demo app removes all three with `tools:node="remove"`. Other host apps should do the same.
- **The demo app also removes `INTERNET` and `ACCESS_NETWORK_STATE`**, to prove the whole pipeline is offline.

---

## Privacy and security

- **Offline by design.** The SDK makes no network calls. The demo app's `<uses-permission android:name="android.permission.INTERNET" tools:node="remove"/>` removes the permission even if a library declares it.
- **No raw images are stored.** Only embeddings (templates) are kept, and `FaceTemplate` exposes no way to read the raw vector.
- **Encrypted at rest.** Templates are serialized and encrypted with AES-256-GCM, with a fresh 12-byte IV per write, under a non-exportable Android Keystore key (alias `dev.localml.faceid.sdk.templates`, StrongBox-backed when available). They're written atomically to `noBackupFilesDir/faceid_templates.bin`.
- **No cloud backup.** The no-backup directory is excluded from Auto Backup even if a host app allows backups; the demo app also sets `android:allowBackup="false"`.
- **Caveats (stated honestly).** An embedding is still biometric data. Active liveness alone does not stop injection or replay attacks on a rooted device. Native code isn't a security boundary. A production KYC system would add a passive anti-spoof model, device integrity checks and a **server-side final decision**. See [`docs/SDK_GUIDE.md`](docs/SDK_GUIDE.md) §7.

---

## Performance

**Not measured yet.** Nothing has been run on a physical device. Fill these in from the in-app HUD (median over about 30 s, after warm-up) and from `NativePreprocessorTest`'s timing log.

| Device (SoC) | Android | Backend | Preprocessing | Detect ms | Preprocess | Embed ms | End-to-end FPS | Notes |
|---|---|---|---|---|---|---|---|---|
| _e.g. Pixel 7 (Tensor G2)_ | _14_ | GPU | native C++ | _ | _ | _ | _ | |
| _same_ | | GPU | Kotlin | _ | _ | _ | _ | `FaceIdConfig(preprocessing = Preprocessing.KOTLIN)` |
| _same_ | | CPU (XNNPACK) | native C++ | _ | _ | _ | _ | `Acceleration.CPU` |
| _Low-end device_ | | CPU | native C++ | _ | _ | _ | _ | |
| _Low-end device_ | | CPU | Kotlin | _ | _ | _ | _ | |

**Preprocessing microbenchmark** (`NativePreprocessorTest.timing_nativeVsKotlin`: a 112×112 warp from a 640×480 NV21 frame, 300 iterations after a 50-iteration warm-up):

| Device | Native (µs) | Kotlin (µs) | Speed-up |
|---|---|---|---|
| _to fill_ | _ | _ | _ |

Notes:
- The HUD's preprocess value is whole milliseconds, so a sub-millisecond native warp shows as `<1 ms`. Use the instrumented timing test for µs.
- Budget reference: at 30 fps there are about 33 ms per frame for detection, preprocessing and embedding together. Embedding (and therefore preprocessing) is skipped on frames that fail the quality gate and during the liveness phase.

---

## Roadmap

- [x] Split into an `explicitApi()` SDK module and a demo app that uses only the public API
- [x] Native fused YUV → tensor preprocessing over JNI (direct `ByteBuffer`s, no per-frame Bitmaps), with a Kotlin fallback and oracle tests
- [ ] Run the instrumented tests and benchmark native vs Kotlin preprocessing on low- and high-end devices; NEON for the colour math if the numbers justify it
- [ ] Passive anti-spoofing model (e.g. a MiniFASNet-style texture classifier) alongside active liveness; emit the reserved `FaceIdError.LivenessFailed`
- [ ] INT8 / FP16 quantized MobileFaceNet with a benchmark table (accuracy vs latency vs size), plus threshold re-calibration
- [ ] Golden-embedding test against a reference Python pipeline; warm-up inference in `FaceId.create`
- [ ] Remote model delivery with signature/hash verification and rollback
- [ ] Play Integrity API attestation, root/emulator/hook signals
- [ ] Optional OkHttp upload of a signed verification result + liveness metadata to a mock backend (separate build flavor, since the offline flavor keeps `INTERNET` removed)
- [ ] Binary-compatibility validator, Maven publishing and a Java-friendly adapter for the SDK
- [ ] React Native or WebView bridge demo exposing the verification flow to a hybrid app

---

## Disclaimer

This is a portfolio / learning project, not a certified biometric or PAD (presentation attack detection) system.
The 0.70 threshold is a starting point and has not been tuned on a labelled dataset; it also needs re-validating because preprocessing changed from CameraX's `toBitmap()` to the custom warp.
