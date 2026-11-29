# Building an On-Device Face Verification SDK for Android

A study guide to designing, building, shipping and hardening an Android **client-side identity library**. This project's `:faceid-sdk` module is the worked example throughout.

> **Who this is for:** this is prep for an Android role on a risk-control / identity-verification team. The work there means building client-side libraries and frameworks: on-device face recognition and liveness, with a pipeline of camera → on-device preprocessing → backend API calls.
>
> **Conventions:** *(verify)* marks a fact that depends on library versions or vendor docs that may have changed. Check it before relying on it.

---

## Contents

1. [SDK vs app](#1-what-an-sdk-is-vs-an-app)
2. [Design principles for a mobile ML SDK](#2-design-principles-for-a-mobile-ml-sdk)
3. [Public API reference and integration](#3-public-api-reference)
4. [Session lifecycle diagrams](#4-session-lifecycle-diagrams)
5. [How to build the SDK step by step](#5-how-to-build-the-sdk-step-by-step)
6. [Native layer (C++/JNI) in an SDK](#6-native-layer-cjni-in-an-sdk)
7. [Production hardening roadmap](#7-production-hardening-roadmap)

---

## Project at a glance

Toolchain: AGP 9.5.3, Kotlin 2.4.21, Gradle 9.6, JDK 21 (Android Studio's JBR 21), compileSdk 37.1, SDK `minSdk 26` (demo app `minSdk 31`), CameraX 1.7.0, TFLite 2.17.0, ML Kit face-detection 16.1.7, NDK 27.0.12077973, CMake 3.22.1.

```
LocalMLApp/
├── settings.gradle.kts               include(":app"), include(":faceid-sdk")
├── gradle/libs.versions.toml         single version catalog for both modules
├── faceid-sdk/                       Android library (the product)
│   ├── build.gradle.kts              explicitApi(), consumerProguardFiles, externalNativeBuild (CMake)
│   ├── consumer-rules.pro            keeps TFLite JNI classes in the host's R8 run
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml   declares only CAMERA (documents the TFLite permission caveat)
│       │   ├── assets/faceid/mobilefacenet.tflite   [1,112,112,3] f32 → [1,192] f32, ~5.0 MB
│       │   ├── cpp/                  libfaceid_native.so
│       │   │   ├── CMakeLists.txt    c++_static, -fvisibility=hidden, 16 KB page alignment
│       │   │   ├── yuv_warp.h/.cpp   pure C++17: fused YUV → aligned, normalised float tensor
│       │   │   └── jni_bridge.cpp    JNI_OnLoad + RegisterNatives glue
│       │   └── java/dev/localml/faceid/sdk/
│       │       ├── FaceId.kt, FaceIdClient.kt, FaceIdConfig.kt, FaceIdError.kt,
│       │       │   FaceSession.kt, FaceTemplate.kt, TemplateStore.kt, CoordinateMapper.kt   public API
│       │       └── internal/
│       │           ├── FaceIdClientImpl.kt, StillImageExtractor.kt, TemplateStoreImpl.kt
│       │           ├── camera/   FaceAnalyzer (ImageAnalysis.Analyzer), QualityGate
│       │           ├── ml/       AffineWarp (Kotlin twin of the C++), FaceAligner, FaceEmbedder,
│       │           │             LockedEmbedder, FaceMatcher, LivenessChecker, FaceSignals, VectorMath
│       │           ├── nativebridge/  NativePreprocessor (System.loadLibrary + external fun)
│       │           ├── session/  BaseSession + SessionHost, EnrollmentSession, VerificationSession
│       │           └── data/     FaceRepository, TemplateCipher (Keystore AES-256-GCM)
│       ├── test/                 58 JVM unit tests (FaceMatcher, LivenessChecker, sessions, PublicApi, AffineWarp)
│       └── androidTest/          NativePreprocessorTest: native vs Kotlin oracle (instrumented)
└── app/                              demo host app (public API only)
    ├── build.gradle.kts              implementation(project(":faceid-sdk")) + CameraX camera2/lifecycle/view
    └── src/main/AndroidManifest.xml  strips INTERNET and the TFLite-implied permissions (host's decision)
```

**Pipeline inside the SDK:**

```
Host CameraX ImageAnalysis (YUV_420_888 frames, single-thread executor)
  → ML Kit face detection (bundled; FAST mode, landmarks + classification + tracking)
  → quality gates (face width ≥ 80 px, |yaw| ≤ 20°; only the largest face is embedded)
  → one native pass (C++/JNI, Kotlin fallback): inverse affine from the 112×112 output into the
    raw YUV frame → bilinear Y/U/V sample (stride-aware, clamp-to-edge) → BT.601 full range → RGB → (x − 127.5) / 128
    → float32 written straight into the TFLite input buffer (rotation + eye alignment + crop
    + resize + colour conversion + normalisation fused, no Bitmaps)
  → TFLite MobileFaceNet (GPU delegate if CompatibilityList allows, else CPU x4 + XNNPACK)
  → L2-normalised 192-d embedding
  → cosine similarity vs. template(s) (threshold 0.70)
```

- **Enrollment:** take 5 quality-gated samples (at least 300 ms apart), average them into a mean template, re-normalise, encrypt and store.
- **Verification:** the gallery is checked in the background first (fails fast with `NotEnrolled`). Then randomized active liveness runs: 2 of BLINK / TURN_LEFT / TURN_RIGHT / SMILE, 8 s each, and more than one face fails the session. Embedding is off during liveness. In the matching phase (also bounded by the 8 s timeout), 3 probe embeddings of the face that passed liveness are averaged and matched. An ML Kit `trackingId` guard stops someone swapping faces between liveness and matching.
- **Storage:** templates are encrypted with AES-256-GCM in `noBackupFilesDir/faceid_templates.bin`. The key (alias `dev.localml.faceid.sdk.templates`) is non-exportable and lives in the Android Keystore, in StrongBox when the device has it.

---

## 1. What an SDK is vs an app

| | App | SDK / library |
|---|---|---|
| Shipped as | APK / AAB to end users | AAR (plus POM/metadata) to *other developers* |
| Owns | `Application`, Activities, UI, navigation, permissions UX, process lifecycle | Nothing global; it runs inside someone else's process |
| Its "users" | People | Engineers integrating it, and then their users |
| Compatibility promise | Per release, user-visible behaviour | **Source and binary API stability** across versions; behaviour stability |
| Can choose | Min SDK, dependencies, ProGuard config, permissions | Must *coexist* with the host's choices (dependency versions, R8 rules, manifest, threading) |
| Failure impact | One product | Every product that embeds it |

An app is the final product. An SDK is a **component** with a contract. Every design decision in an SDK has to answer "what will this force on the host app?"

### Why identity teams ship one SDK used by many apps

A company like an exchange has several surfaces: the main app, a lite app, a merchant/pay app, a web-view flow, maybe partner apps. All of them need KYC, login risk checks and withdrawal step-up verification. If each one built face verification separately:

- **Consistency.** Thresholds, liveness rules and quality gates would drift between apps. An attacker picks the weakest one. One SDK means one policy.
- **Security review happens once.** Template encryption, key handling, anti-tampering and result signing are audited once in one codebase, not N times.
- **Model and rule updates.** A new anti-spoof model or a stricter threshold ships as one SDK version bump. With remote config or remote model delivery it can ship with no app release at all.
- **Compliance and privacy.** Biometric-data handling (retention, consent, never leaving the device unencrypted) is enforced in one place. Regulators and auditors get one data-flow diagram.
- **Telemetry and fraud signals.** Every app produces the same events and schema, so the risk backend sees comparable data.
- **Specialist ownership.** A small identity team owns the hard ML and security parts. Product teams only call `startVerification()`.

> **In short:** "In this project I didn't stop at a demo app. I split it into a headless `:faceid-sdk` library with a minimal, explicit public API and a separate `:app` that consumes it like any third party would. That's the shape a risk-control team needs when several apps share one verification engine."

---

## 2. Design principles for a mobile ML SDK

### 2.1 Small surface area and `explicitApi()`

Every public symbol is a promise you have to keep forever (or break with a major version). Keep the surface as small as you can.

```kotlin
// faceid-sdk/build.gradle.kts
kotlin {
    explicitApi()   // compile error if a declaration lacks an explicit visibility
                    // or a public declaration lacks an explicit return type
}
```

`explicitApi()` makes "public by default" a **compile error**. Nothing leaks by accident, and every public function states its return type, so an internal refactor can't silently change the ABI through type inference.

### 2.2 Hide internals

- Everything under `dev.localml.faceid.sdk.internal.*` is declared `internal`. A package name alone does not hide anything. Kotlin `internal` does, and it is module-scoped.
- **No ML Kit or TFLite types in the public API.** The host never sees `Face`, `FaceDetector`, `Interpreter`, `InputImage` or `GpuDelegate`. That means:
  - You can swap ML Kit for MediaPipe, or TFLite for LiteRT/ONNX, without a breaking change.
  - These can be `implementation` dependencies, not `api` (see 2.13).
  - The host can't misuse them, for example by calling `interpreter.run()` from the wrong thread.
- The public API uses **SDK-owned value types** instead: `FaceBox(bounds: Rect, trackingId: Int?)` rather than ML Kit's `Face`, and `RuntimeInfo.backend: String` rather than a delegate object.

**The one deliberate leak: CameraX `ImageAnalysis.Analyzer`.** `FaceSession.analyzer` is a CameraX type, which is why CameraX `camera-core` is an `api` dependency.

| Option | Pros | Cons |
|---|---|---|
| **Host owns camera, SDK exposes an `Analyzer`** (this project) | Host keeps full control of the preview, UI, branding, lifecycle and camera selection. The SDK stays small and headless, and plugs into an existing CameraX setup with one line. | CameraX becomes part of the API contract. Hosts on Camera2 or a custom camera stack need an adapter. The host can misconfigure it (wrong backpressure, main-thread executor). |
| **SDK owns camera and UI** (`startActivityForResult`-style flow) | The SDK controls capture conditions end to end, which is better for anti-injection and consistent UX. Integration is trivial. | Heavy. Forces UI/branding, conflicts with the host's design system, harder to embed in Compose or custom flows, and bigger binary. |
| **Fully neutral frame input** (`process(frame: FaceFrame)` with YUV planes) | No camera dependency at all. Works with Camera2, CameraX, or recorded video. | The host does more work (rotation, format, timestamps), and there are more ways to get it wrong. |

A mature SDK often offers **all three layers**: a neutral core (`process(frame)`), a CameraX adapter (`analyzer`), and an optional drop-in UI module. This project ships the middle layer. Section 7 covers the others.

### 2.3 Headless core plus an optional UI module

- `:faceid-sdk` has **no Activities, no layouts and no Compose**. It emits state and the host renders it.
- A future `:faceid-ui` module (Compose screen, overlay, challenge prompts) would depend on `:faceid-sdk`. Hosts that want speed of integration take both. Hosts with strict design systems take only the core.
- This also keeps UI dependencies (Compose, Material) out of the core's dependency graph.

### 2.4 The host owns the camera and the lifecycle

- The SDK never calls `bindToLifecycle`, never requests permissions, and never holds an Activity.
- The SDK *declares* `CAMERA` in its manifest because it is useless without it. The **runtime permission request** and the rationale UX belong to the host.
- Sessions end when the host calls `cancel()` or reaches a terminal state. The client is released with `close()`. There are no hidden lifecycle observers.

### 2.5 Threading contract

You have to document this, because hosts will get it wrong otherwise.

| Rule | Why |
|---|---|
| `FaceId.create()` is `suspend` and does model loading (asset mmap, interpreter and delegate creation) **on `Dispatchers.Default`** | Interpreter creation and GPU delegate initialisation can take hundreds of ms *(verify per device)*. That would cause jank or an ANR on main. The load runs `NonCancellable`; if the caller was cancelled meanwhile, the half-built engine is closed before rethrowing. |
| The host must give `setAnalyzer` a **single-thread executor** | Frames are processed strictly in order. The liveness state machine and trackingId guard assume sequential frames. |
| A TFLite `Interpreter` is **not thread-safe** | Only one thread may call `run()` at a time, and the embedder's input/output buffers are shared too. The interpreter is used from two places (the session's analysis thread and `extractTemplate()` on `Dispatchers.Default`), so `LockedEmbedder` serialises every call with one lock. Native preprocessing writes into the same input buffer, so it must run under that lock too. |
| `close()` vs in-flight inference | `LockedEmbedder.close()` takes the same lock, so it waits for a running inference instead of freeing native memory under it. Afterwards `embed()` returns `null` instead of crashing. |
| GPU delegate thread affinity | The GPU delegate has historically needed to be used on the thread that created it *(verify for current TFLite/LiteRT versions)*. In this project the delegate is created on a `Dispatchers.Default` thread and then used, under the lock, from the analysis thread and from `extractTemplate()`. Whether that is safe for TFLite 2.17's GPU delegate hasn't been checked on a device yet *(verify)*; a dedicated inference thread is the conservative alternative. |
| One session per client | Starting a session cancels the active one (it ends with `Failed(Cancelled)`), because there is one inference path. |
| State is published via `StateFlow` | Thread-safe, conflated, and collectable from any coroutine. The host collects on main for UI. Session state transitions happen under a small per-session lock that is never held across I/O. |
| `ImageProxy.close()` is always called, in `finally` | With `STRATEGY_KEEP_ONLY_LATEST`, an unclosed proxy stalls the stream. The proxy also has to stay open until the native warp has finished reading its planes. |
| `compare()` is pure and synchronous | It is just a dot product of two normalised vectors, so it is safe from any thread. |

### 2.6 State machine exposed as `StateFlow<SessionState>`

**The anti-pattern:**

```kotlin
interface Listener {
    fun onFaceDetected(); fun onNoFace(); fun onLivenessStep(i: Int)
    fun onSuccess(score: Float); fun onError(code: Int)
}
// plus isRunning, isLive, isMatching boolean flags
```

Problems with this design:
- Illegal combinations are possible (`isMatching && isFailed`).
- Callbacks arrive on unknown threads.
- A late subscriber misses the current state.
- An `Int` error code can't carry data.
- Adding a callback breaks every implementer.

**The sealed approach:**

```kotlin
public sealed interface SessionState {
    public data class Searching(val guidance: Guidance) : SessionState
    public data class Capturing(val collected: Int, val total: Int) : SessionState
    public data class Liveness(val challenge: Challenge, val step: Int, val total: Int) : SessionState
    public data object Matching : SessionState
    public data class Completed(val result: FaceResult) : SessionState
    public data class Failed(val error: FaceIdError) : SessionState
}
```

- **Exactly one state at a time.** Illegal states can't be represented.
- **Each state carries its own data.** There is no "progress" field that is only meaningful sometimes.
- **An exhaustive `when` without `else`** makes the compiler point at every place that must handle a new state. *Caveat:* adding a subtype to a public sealed type is a **source-breaking change** for exhaustive consumers, so treat it as a minor/major-version decision and document it.
- **`StateFlow`** always has a current value, conflates fast updates (the UI doesn't need every frame), and is lifecycle-friendly with `repeatOnLifecycle` / `collectAsStateWithLifecycle`.
- `frames: StateFlow<FrameInfo?>` is a **separate, high-frequency stream** for overlays and debugging, so it can't drown out the low-frequency business state.

### 2.7 Typed errors

```kotlin
public sealed class FaceIdError(public val message: String) {
    // ModelNotFound, ModelLoadFailed(cause), LivenessFailed(reason), Timeout,
    // MultipleFaces, FaceChanged, NotEnrolled(userId), NoFaceInImage, Cancelled, Internal(cause)
}
public class FaceIdException(public val error: FaceIdError) : Exception(error.message, error.causeOrNull())
// causeOrNull(): the wrapped Throwable for ModelLoadFailed / Internal, else null,
// so crash reporters see the real stack trace.
```

- **Session errors are values** (`SessionState.Failed(error)`). Nothing throws on the analyzer thread, where nobody could catch it.
- **One-shot `suspend` calls throw `FaceIdException`** that wraps the same typed error. Callers write one `try/catch` and `when (e.error)`.
- The host can map errors to UX: `MultipleFaces` → "Make sure only you are in frame", `Timeout` → "Try again", `ModelLoadFailed` → report and fall back to a server flow.
- `Internal(cause)` is the escape hatch, so unexpected throwables never crash the host.
- For risk teams, typed errors double as **fraud signals**. A spike in `FaceChanged` or `LivenessFailed` on one device is useful to the risk backend.

### 2.8 Immutable config with validation

```kotlin
public data class FaceIdConfig(
    val matchThreshold: Float = 0.70f,
    val enrollmentSamples: Int = 5,
    val verificationProbes: Int = 3,
    val livenessChallengeCount: Int = 2,
    val challengeTimeoutMs: Long = 8_000,
    val acceleration: Acceleration = Acceleration.AUTO,
    val preprocessing: Preprocessing = Preprocessing.AUTO,   // native C++ warp or Kotlin; see section 6
    val modelAssetPath: String = "faceid/mobilefacenet.tflite",
) {
    init {
        require(matchThreshold > 0f && matchThreshold <= 1f) { "matchThreshold must be in (0, 1], was $matchThreshold" }
        require(enrollmentSamples >= 1) { "enrollmentSamples must be >= 1, was $enrollmentSamples" }
        require(verificationProbes >= 1) { "verificationProbes must be >= 1, was $verificationProbes" }
        require(livenessChallengeCount in 1..Challenge.entries.size) { "..." }
        require(challengeTimeoutMs > 0) { "..." }
        require(modelAssetPath.isNotBlank()) { "modelAssetPath must not be blank" }
    }
}
```

`challengeTimeoutMs` applies to each liveness challenge **and** bounds the matching phase that follows, so a user who never returns to a frontal pose can't stall a session forever.

- **Immutable:** a client's config can't change under a running session. To change it, create a new client.
- **Fail fast** in `init`, at construction, not as an obscure failure 30 seconds into a session.
- **Safe defaults:** a host that passes nothing gets the reviewed, recommended policy.
- *Known trade-off:* a public `data class` exposes `copy()` and `componentN()`. Adding a constructor parameter changes those signatures, which is a **binary-compatibility hazard**. This project hit it for real: `preprocessing` was inserted *before* `modelAssetPath`, which changes the constructor and `copy()` signatures and the meaning of `component7()`, and breaks any host that passed arguments positionally. Pre-1.0 inside one repo that's fine; for a published SDK, new parameters go last (or into a builder) and the change is caught by `apiCheck`. For a long-lived SDK, prefer a regular class with a Builder or DSL, or a compiler plugin such as Poko. The binary-compatibility validator (section 5) catches this kind of break.
- In production, risk policy values such as the threshold should usually come from **server config**, not host code (section 7).

### 2.9 `Closeable` resources

`FaceIdClient : Closeable` owns native resources: the TFLite interpreter, the GPU delegate and the mmapped model. (Each session's ML Kit detector is released when that session ends.)

- `close()` is idempotent. Using the client after close fails with a clear error.
- Kotlin hosts can use `client.use { ... }` for one-shot work. ViewModel hosts call `close()` in `onCleared()`.
- Native memory is not reclaimed reliably by the GC, so **never rely on finalizers**.

### 2.10 No global singletons and no static `Context` leaks

- `FaceId` is an `object` that holds only constants and a **factory**. It holds no state.
- `create()` stores `context.applicationContext`, never an Activity. Static references to an Activity are a classic memory leak.
- Several clients can coexist (for example, different configs in tests). That makes tests deterministic and avoids hidden cross-feature coupling.
- Expensive shared resources (model file mapping) can be cached internally, but that is an implementation detail.

### 2.11 Opaque biometric templates

```kotlin
public class FaceTemplate internal constructor(/* FloatArray */) {
    public val dimension: Int
}
```

- Hosts can't read the raw `FloatArray`, construct a template, or serialise it. Only the SDK can create templates (via `extractTemplate` or enrollment) and compare them (via `compare`).
- **Why:** an embedding is biometric data. Raw access invites logging, uploading or storing it in plaintext, plus regulatory exposure (GDPR treats biometric data used for identification as special-category data *(verify wording)*). It also helps against template-inversion attacks.
- Persisted templates go only through `TemplateStore`, which encrypts with an AES-256-GCM key that is non-exportable, in the Keystore, and in StrongBox where available.
- If a backend ever needs templates, add an explicit, versioned, **encrypted/sealed export** API. Never expose a getter for the raw vector.

### 2.12 Privacy defaults

- **No network in the SDK.** Its manifest declares only `CAMERA`. Nothing is uploaded unless the host builds that.
- No frames are written to disk. Bitmaps are recycled and buffers reused.
- No PII in logs. `FrameInfo` contains geometry and timings, not pixels.
- `TemplateStore.delete(userId)` and `clear()` support account deletion and right-to-erasure flows.
- ML Kit **bundled** model means inference doesn't depend on Play services downloads. ML Kit's own data-collection practices should still be reviewed for compliance *(verify current ML Kit data disclosure)*.

### 2.13 Binary size

Binary size matters a lot in emerging markets and for the conversion funnel.

| Contributor | Notes |
|---|---|
| MobileFaceNet float32 model | 5,233,552 bytes (~5.0 MB) for the bundled file. An INT8 or FP16 variant cuts it by about 4× / 2× (section 7). |
| TFLite runtime + GPU delegate native libs | Per ABI. The GPU delegate is a significant extra .so *(verify with APK Analyzer)*. |
| `libfaceid_native.so` (this SDK's own C++) | One small .so per ABI: one algorithm, no third-party code, static libc++ with hidden visibility. About 84 KB unstripped (debug, arm64-v8a); the stripped release size is smaller but not yet measured (section 6.6). |
| ML Kit face detection **bundled** | Model and native code inside the APK. Google's docs have quoted several MB per app *(verify current figure)*. Works offline with no first-run download. |
| ML Kit face detection **unbundled** (via Google Play services) | Tiny APK delta, but the model downloads on first use. Unavailable on devices without GMS, and first use can fail offline. |

Levers you control:
- **ABI filters are normally the host's decision.** A library's `ndk.abiFilters` decides which ABIs its own `.so` is *built* for. This SDK builds `libfaceid_native.so` for `arm64-v8a`, `armeabi-v7a` and `x86_64` (the same set the demo app ships). A host that also ships 32-bit `x86` would get no native warp on that ABI, and the SDK would fall back to Kotlin there rather than fail. Recommend that hosts ship an **AAB** so Play delivers only the device's ABI split, and document which ABIs your native code and native deps support.
- Keep assets uncompressed so they can be mmapped (see 2.17). That also prevents double-counting.
- Avoid pulling in large transitive deps (Guava, full Play services) for convenience.
- Measure with `./gradlew :app:bundleRelease` plus `bundletool get-size total`, or Android Studio's APK Analyzer. Track **SDK size delta** in CI as a budget.

### 2.14 Dependency hygiene: `api` vs `implementation`

```kotlin
// faceid-sdk/build.gradle.kts (versions come from gradle/libs.versions.toml)
dependencies {
    // Types that appear in our public API → api (exported to consumers' compile classpath)
    api(libs.camera.core)            // androidx.camera:camera-core 1.7.0 → ImageAnalysis.Analyzer
    api(libs.coroutines.android)     // kotlinx-coroutines-android 1.11.0 → StateFlow

    // Pure implementation details → implementation (not on consumers' compile classpath)
    implementation(libs.mlkit.face)      // com.google.mlkit:face-detection 16.1.7 (bundled model)
    implementation(libs.tflite)          // org.tensorflow:tensorflow-lite 2.17.0
    implementation(libs.tflite.gpu)
    implementation(libs.tflite.gpu.api)

    testImplementation(libs.junit)
}
```

- `api` leaks the dependency onto the consumer's **compile** classpath. Use it only when a type appears in your public signatures.
- `implementation` deps still end up in the consumer's **runtime** classpath (they are in the POM as `runtime` scope). They are hidden from compilation, so hosts can't start depending on them by accident, and changes to them don't recompile consumers.
- **Version conflicts:** Gradle resolves to the **highest** requested version across the graph. If the host uses a newer CameraX, yours gets upgraded.
  - Depend on the **lowest version you actually need**. Don't use `strictly` constraints, which cause resolution failures for hosts.
  - Test against current stable *and* minimum versions.
  - Avoid "fat" deps. Every transitive dependency is a possible conflict.
- Compile against a conservative Kotlin `apiVersion`/`languageVersion` so hosts on slightly older Kotlin can consume your metadata *(verify the current forward-compat window of the Kotlin compiler)*.
- Never bundle (shade) common libraries silently into your AAR. You'd get duplicate-class errors.

### 2.15 Manifest merging: why the library must not strip INTERNET

The library's `AndroidManifest.xml` is **merged** into the host's at build time.

```xml
<!-- faceid-sdk/src/main/AndroidManifest.xml (comments shortened) -->
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <!-- The only permission the SDK needs. The host requests it at runtime. -->
    <uses-permission android:name="android.permission.CAMERA" />
    <!-- Deliberately NOT stripping INTERNET / ACCESS_NETWORK_STATE here. Also documents that
         tensorflow-lite-gpu-api has no targetSdkVersion, so the merger implies storage and
         READ_PHONE_STATE permissions in the host; hosts should remove them. -->
</manifest>
```

- A library should declare the **minimum** it needs and nothing else. Every permission you add appears in *every* host app's Play listing.
- The SDK declares no `uses-feature`. Whether the app requires a front camera is a Play-filtering decision for the host: the demo app declares `android.hardware.camera.front` with `required="true"`. A library that wants to state a soft requirement should use `required="false"` so it doesn't filter the host out of Play.
- The demo `:app` adds `<uses-permission android:name="android.permission.INTERNET" tools:node="remove"/>` (and the same for `ACCESS_NETWORK_STATE`) to *prove* the pipeline is fully offline. **That is a host decision.**
- If the library used `tools:node="remove"` on INTERNET, it would be trying to remove a permission that the host and other libraries legitimately need, such as the exchange app's networking. The merger gives the app manifest the highest priority and merges library manifests below it, and a `tools:node="remove"` marker deletes the matching element from the merged result. So a remove in a library can strip a permission that another, lower-priority library declares. Either way, it overreaches *(verify exact merge-priority semantics in the AGP manifest-merger docs)*.

**A real merge surprise in this project.** `tensorflow-lite-gpu-api` ships a manifest **without `targetSdkVersion`**. The manifest merger treats a library with no target SDK as a very old one and *implies* the legacy permissions that old apps got for free: `WRITE_EXTERNAL_STORAGE`, `READ_EXTERNAL_STORAGE` and `READ_PHONE_STATE`. The SDK uses none of them. The library can't fix this without overreaching (see above), so:

- the SDK's manifest documents it for hosts, and
- the demo app removes all three with `tools:node="remove"`. Check `app/build/intermediates/merged_manifests/` or the merged-manifest view in Android Studio, and the manifest-merger report, to confirm *(verify the exact intermediates path for AGP 9)*.

This is exactly the kind of thing an SDK team gets asked about in a host app's security review: "why does your SDK need READ_PHONE_STATE?"

### 2.16 Consumer ProGuard rules

```kotlin
android { defaultConfig { consumerProguardFiles("consumer-rules.pro") } }
```

`consumer-rules.pro` is packaged into the AAR and **applied to the host's R8 run**.

- **Public API needs no keep rules.** The host references it directly, so R8 sees the usages.
- Rules are needed only where R8 can't see usage: **reflection, JNI, serialization, `ServiceLoader`**.
  - TFLite uses JNI and native code calls back into Java classes. Recent TFLite AARs ship their own consumer rules, but there have been known R8 issues with GPU delegate classes. This project's `faceid-sdk/consumer-rules.pro` takes the blunt but safe route:
    ```
    -keep class org.tensorflow.lite.** { *; }
    -dontwarn org.tensorflow.lite.**
    ```
    A narrower set may be possible for the TFLite version you use *(verify)*.
  - ML Kit ships its own consumer rules *(verify)*.
  - **The SDK's own JNI.** `RegisterNatives` binds C++ functions to Java methods **by class and method name strings** (plus a signature). If R8 renamed `NativePreprocessor` or its `external` method, registration would fail at `System.loadLibrary` time. AGP's default `proguard-android-optimize.txt` contains a `-keepclasseswithmembernames ... { native <methods>; }` rule that keeps both names *(verify in your AGP's default file)*, but a library shouldn't rely on the host using that file. So `consumer-rules.pro` ships an explicit rule:
    ```
    -keep class dev.localml.faceid.sdk.internal.nativebridge.NativePreprocessor {
        native <methods>;
    }
    ```
    If the names still broke, `JNI_OnLoad` would fail and the SDK would fall back to Kotlin preprocessing rather than crash (section 6.4).
- **Never** add global options like `-dontobfuscate`, `-dontoptimize` or `-keep class ** { *; }` to consumer rules. They disable shrinking for the *whole host app*.
- Verify by building the demo app with `isMinifyEnabled = true` and running the instrumented tests against the minified build.

### 2.17 Asset namespacing

- Library assets are merged into the host APK's single `assets/` tree. **If the host has a file with the same path, the app's version wins** *(verify merge priority)*.
- Hence `assets/faceid/mobilefacenet.tflite`, not `assets/model.tflite`. Use a namespace directory, and do the same for resource prefixes (`resourcePrefix = "faceid_"` in the library's `android {}` block enforces it for resources).
- `FaceIdConfig.modelAssetPath` lets a host point at a different model (for example INT8). The SDK first calls `assets.open(path)`: if that fails it reports `FaceIdError.ModelNotFound`; if the file exists but can't be memory-mapped or loaded it reports `ModelLoadFailed(cause)`. So "missing" and "present but compressed or corrupt" are different errors.
- **Memory mapping requires uncompressed assets.** `AssetManager.openFd()` fails on compressed entries. AGP has excluded `.tflite` from compression by default for a while *(verify)*, but packaging is ultimately the **host's** build. Library assets are packaged by the consuming app, so the demo app sets `androidResources { noCompress += "tflite" }` itself, and the SDK sets it too (that covers only the library's own test APKs). A further defence would be to fall back to reading the model into a direct `ByteBuffer` when mmap fails. This project doesn't do that yet.

---

## 3. Public API reference

### 3.1 Overview table

| Type | Kind | Purpose |
|---|---|---|
| `FaceId` | `object` | Entry point. `VERSION` constant and the `suspend fun create(context, config)` factory. |
| `FaceIdConfig` | data class | Immutable, validated policy: threshold, sample counts, liveness, acceleration, model path, preprocessing path. |
| `Acceleration` | enum | `AUTO` (GPU delegate if the device is on TFLite's `CompatibilityList`, else CPU), `GPU` (always *attempt* the GPU delegate, even off the allow-list, and fall back to CPU if creation fails), `CPU` (multi-threaded CPU + XNNPACK only). |
| `Preprocessing` | enum | `AUTO` (native C++ warp if `libfaceid_native.so` loaded, else Kotlin), `NATIVE` (prefer native; if the library is unavailable, log a warning and fall back to Kotlin), `KOTLIN` (always Kotlin, for A/B timing or ruling out native issues). Resolved once when the client is created. |
| `FaceIdClient` | interface, `Closeable` | A loaded engine. Starts sessions (one active at a time), does still-image extraction and comparison, and exposes the template store. |
| `RuntimeInfo` | data class | Which backend actually loaded (`"GPU"` or `"CPU x4"`), which preprocessing path is in use (`"native C++"` or `"Kotlin"`), embedding size (192, read from the model), model path, SDK version. Useful for support tickets and telemetry. |
| `FaceSession` | interface | One enrollment or verification attempt: an `analyzer` for CameraX, `state` and `frames` flows, and `cancel()`. |
| `SessionState` | sealed interface | Enrollment: `Searching` ↔ `Capturing` → `Completed` / `Failed`. Verification: `Searching` ↔ `Liveness` → `Matching` → `Completed` / `Failed`. |
| `Guidance` | enum | User coaching while searching: `NO_FACE`, `MULTIPLE_FACES`, `MOVE_CLOSER`, `LOOK_STRAIGHT`, `HOLD_STILL`. |
| `Challenge` | enum with `prompt` | Liveness actions: `BLINK`, `TURN_LEFT`, `TURN_RIGHT`, `SMILE`. `prompt` is a default English string. Hosts should localise from the enum. |
| `FaceResult` | sealed interface | `Enrolled(userId, samples)` or `Verified(userId?, similarity, matched)`. |
| `FaceIdError` | sealed class | All failure reasons, each with a `message` (for logs, not end users). Singletons are `data object`s, cases with payload are `data class`es. |
| `FaceIdException` | `Exception` | Thrown by `FaceId.create`, `extractTemplate` and `TemplateStore` calls. Wraps a `FaceIdError` in `error` and exposes the underlying throwable as `cause`. |
| `FrameInfo` | data class | Per-frame diagnostics: upright image size, face boxes, fps, `detectMs` / `preprocessMs` / `embedMs`, backend. |
| `FaceBox` | data class | `bounds: Rect` in upright image coordinates and the ML Kit `trackingId: Int?`, as an SDK type. |
| `FaceTemplate` | class (internal ctor) | Opaque embedding handle. Only `dimension` is public. |
| `TemplateStore` | interface | Encrypted persistence: `userIds()`, `contains()`, `delete()`, `clear()`. All `suspend` (disk and Keystore I/O). |
| `CoordinateMapper` | `object` | Maps image-space `Rect` to view-space `RectF`, with front-camera mirroring. |

### 3.2 Each type in detail

#### `FaceId`

```kotlin
public object FaceId {
    public const val VERSION: String = "1.0.0"
    public suspend fun create(context: Context, config: FaceIdConfig = FaceIdConfig()): FaceIdClient
}
```

- `create` checks the asset exists, memory-maps the model, picks the backend (`Acceleration`) and creates the interpreter, all on `Dispatchers.Default`. It does **not** run a warm-up inference yet, so the first embedding pays for delegate setup (a roadmap item). The ML Kit detector is created lazily per session, only when the host actually reads `session.analyzer`. The template store decrypts lazily on first use.
- It throws `FaceIdException` with `ModelNotFound` (asset missing at `modelAssetPath`) or `ModelLoadFailed(cause)` (any `Throwable` while loading, including native `Error`s). A GPU delegate failure never throws: both `AUTO` and `GPU` fall back to CPU, and `RuntimeInfo.backend` reports the result.
- `VERSION` is `const` so it is inlined. Use `RuntimeInfo.sdkVersion` when you need the version of the *loaded* library at runtime, because a `const` gets baked into the caller's bytecode at compile time.

#### `FaceIdConfig`, `Acceleration` and `Preprocessing`

See 2.8. Notes:
- `matchThreshold = 0.70` is cosine similarity on L2-normalised vectors. Higher means stricter: fewer false accepts, more false rejects. Calibrate it on a labelled dataset (section 7). Don't hand-tune it.
- `verificationProbes = 3` averages probe embeddings to cut down per-frame noise (blur, slight pose).
- `Acceleration.GPU` means "always attempt the GPU delegate", even on devices that aren't on the compatibility allow-list, and **fall back to CPU** if delegate or interpreter creation throws. It never hard-fails. This is stated in the enum's KDoc because it is a contract decision.
- `Preprocessing` picks how the 112×112 tensor is built from the camera frame. Both paths implement the same algorithm (section 6), so embeddings should match within float rounding. `RuntimeInfo.preprocessing` reports the path actually in use and `FrameInfo.preprocessMs` its per-frame cost.

#### `FaceIdClient`

```kotlin
public interface FaceIdClient : Closeable {
    public val config: FaceIdConfig
    public val runtimeInfo: RuntimeInfo
    public val templates: TemplateStore
    public fun startEnrollment(userId: String): FaceSession
    public fun startVerification(userId: String? = null): FaceSession   // null = 1:N identification
    public suspend fun extractTemplate(bitmap: Bitmap): FaceTemplate
    public fun compare(a: FaceTemplate, b: FaceTemplate): Float
    override fun close()
}
```

- `startEnrollment(userId)`: captures `enrollmentSamples` good frames, saves the mean template (replacing any existing one for that id), and completes with `FaceResult.Enrolled(userId, samples)`. Throws `IllegalArgumentException` if `userId` is blank.
- `startVerification(userId)`: checks the gallery in the background (fails fast with `NotEnrolled`), runs liveness, then averages `verificationProbes` embeddings and matches.
  - With a `userId` it compares **only** against that user's template (**1:1**). `Verified.userId` is the claimed user, whether or not it matched.
  - With `null` it compares against **all** enrolled templates (**1:N**). `Verified.userId` is the matched user, or **`null` on a reject**: the nearest identity is deliberately not disclosed, because leaking "you look most like bob" turns a reject into an enumeration oracle.
  - `NotEnrolled(userId)` carries the claimed id for 1:1, or `null` when nobody is enrolled for 1:N.
  - 1:1 is the normal identity-verification case ("is this the account owner?"). 1:N has a much higher false-accept risk as N grows. Avoid it for security decisions. (The demo app uses 1:N only because it has no accounts.)
- **One session at a time per client.** Starting a new session cancels the previous one, which ends with `Failed(FaceIdError.Cancelled)`.
- `extractTemplate(bitmap)` runs detection (a short-lived ACCURATE-mode detector), alignment and embedding on a still image, on `Dispatchers.Default`. It throws `FaceIdException(NoFaceInImage)` or `FaceIdException(MultipleFaces)`, and wraps unexpected failures as `Internal`. Hardware bitmaps are copied to software first. There is **no liveness**, so it is not proof of presence. The still-image path uses the Kotlin `Bitmap` aligner, not the native YUV warp, since there is no YUV frame.
- `compare(a, b)` returns cosine similarity in [-1, 1]. In practice it is roughly [0, 1] for faces. Compare it against `config.matchThreshold` yourself. Throws `IllegalArgumentException` if the dimensions differ (templates from different models).
- After `close()`, `startEnrollment`, `startVerification` and `extractTemplate` throw `IllegalStateException`. `close()` is idempotent and waits for an in-flight inference.

#### `RuntimeInfo`

```kotlin
public data class RuntimeInfo(
    val backend: String,            // "GPU" or "CPU x4"
    val embeddingSize: Int,         // read from the model's output tensor (192)
    val modelAssetPath: String,
    val sdkVersion: String,
    val preprocessing: String,      // "native C++" or "Kotlin": the path actually in use
)
```

Log it on support and diagnostics screens. `String`s for `backend` and `preprocessing` (not enums) leave room for new backends or preprocessing paths (NNAPI, NPU, GPU preprocessing) without an API break; the config side (`Acceleration`, `Preprocessing`) is where enums give hosts type safety.

#### `FaceSession`

```kotlin
public interface FaceSession {
    public val analyzer: ImageAnalysis.Analyzer
    public val state: StateFlow<SessionState>
    public val frames: StateFlow<FrameInfo?>
    public fun cancel()
}
```

- `analyzer`: hand it to `ImageAnalysis.setAnalyzer(singleThreadExecutor, session.analyzer)`. It closes every `ImageProxy`. After a terminal state it just closes frames without processing them. The ML Kit detector behind it is created the first time `analyzer` is read and released when the session ends.
- `frames`: `null` until the first analyzed frame, then one `FrameInfo` per frame.
- `cancel()` moves the session to `Failed(FaceIdError.Cancelled)`. It is idempotent, safe from any thread, and a no-op after a terminal state ("first terminal state wins").
- **Rebinding.** Every session has a new `analyzer` instance, and calling `setAnalyzer` with a new one each time is fine. The demo app goes one step further: it binds one stable `ForwardingAnalyzer` once and points it at the current session's analyzer (closing frames between sessions), so a Retry doesn't rebind CameraX or flicker the preview. See 3.3.

#### `SessionState`, `Guidance`, `Challenge`

- `Searching(guidance)`: no usable face yet (or the face was lost). Show the guidance text. In verification, `Searching(NO_FACE)` is shown while no face is in frame during liveness.
- `Capturing(collected, total)`: **enrollment only**. Progress of quality-gated samples.
- `Liveness(challenge, step, total)`: **verification only**, for example "Step 1 of 2: Blink" (`step` is 1-based). The challenge order is **randomized per session** so a pre-recorded video can't anticipate it.
- `Matching`: **verification only**. Liveness passed; probe embeddings are being collected and compared. Bounded by `challengeTimeoutMs`.
- `Completed(result)` / `Failed(error)`: terminal. No further emissions.

#### `FaceResult`

```kotlin
public sealed interface FaceResult {
    public data class Enrolled(val userId: String, val samples: Int) : FaceResult
    public data class Verified(val userId: String?, val similarity: Float, val matched: Boolean) : FaceResult
}
```

`Verified.matched == false` is a **completed** session with a negative result, not an error. It is a different branch from `Failed`: the pipeline worked and the face didn't match.

#### `FaceIdError` / `FaceIdException`

| Error | Kind | When |
|---|---|---|
| `ModelNotFound` | `data object` | Asset missing at `modelAssetPath` |
| `ModelLoadFailed(cause: Throwable)` | `data class` | Asset present but interpreter creation failed (stored compressed so not mmappable, corrupt model, unsupported ops, native error) |
| `LivenessFailed(reason: String)` | `data class` | **Reserved.** Not emitted today: active challenges either pass or time out. Kept for a future passive anti-spoof model, so adding it later isn't a breaking change to the sealed hierarchy. |
| `Timeout` | `data object` | A liveness challenge **or the matching phase** wasn't completed within `challengeTimeoutMs` |
| `MultipleFaces` | `data object` | Verification: more than one face during liveness or matching. `extractTemplate`: more than one face in the image. (During enrollment, extra faces only produce `Guidance.MULTIPLE_FACES` and contribute no sample.) |
| `FaceChanged` | `data object` | Verification: the face being matched has a different ML Kit `trackingId` from the one that passed liveness |
| `NotEnrolled(userId: String?)` | `data class` | 1:1 for a user with no template (`userId` = claimed id), or 1:N with nobody enrolled (`userId` = `null`) |
| `NoFaceInImage` | `data object` | `extractTemplate` found no usable face |
| `Cancelled` | `data object` | `session.cancel()`, a newer session replaced this one, or the client was closed |
| `Internal(cause: Throwable)` | `data class` | Anything unexpected (I/O, Keystore, an exception in the state machine). Report it. |

#### `FrameInfo` / `FaceBox` / `CoordinateMapper`

```kotlin
public data class FrameInfo(
    val imageWidth: Int, val imageHeight: Int,   // upright (rotation-applied) analysis image
    val faces: List<FaceBox>,
    val fps: Float,                              // exponential moving average
    val detectMs: Long,
    val embedMs: Long,                           // 0 if no embedding ran this frame
    val preprocessMs: Long,                      // fused warp (native or Kotlin); 0 if no embedding ran
    val backend: String,
)
```

- `FrameInfo` dimensions are in **upright** space (width and height swap for 90°/270° sensor rotation), which is the space `FaceBox.bounds` uses. Use it for overlays and a performance HUD.
- `preprocessMs` is whole milliseconds, truncated, so the native path typically reads 0. The demo HUD shows that as `<1 ms`. Use the instrumented timing test (section 6.7) for microsecond numbers.
- `CoordinateMapper.toView(bounds, imageWidth, imageHeight, viewWidth, viewHeight, mirror = true)` converts image coordinates to overlay coordinates and returns a `RectF`. It assumes `PreviewView.ScaleType.FILL_CENTER` (scale = `max(viewW/imgW, viewH/imgH)`, centre-crop) and that preview and analysis share an aspect ratio (the demo requests 4:3 for both). `mirror = true` matches the front-camera preview. It returns an empty rect for a non-positive image size.

#### `FaceTemplate` / `TemplateStore`

See 2.11. `TemplateStore` has `userIds()` (sorted), `contains(userId)`, `delete(userId)` and `clear()`. They are `suspend` because they touch disk and the Keystore (they run on `Dispatchers.IO`), and they throw `FaceIdException(Internal)` on I/O or Keystore failures. There is intentionally **no `get(userId): FaceTemplate`**: templates never leave the SDK. `FaceTemplate.toString()` prints only `FaceTemplate(dimension=192)`.

### 3.3 Integration example (host app)

#### Gradle

```kotlin
// settings.gradle.kts — inside this repo
include(":app")
include(":faceid-sdk")

// app/build.gradle.kts
android {
    // The model ships in the SDK, but the APP packages assets: keep it mmappable.
    androidResources { noCompress += "tflite" }
}
dependencies {
    implementation(project(":faceid-sdk"))
    // or, once published:
    // implementation("dev.localml:faceid-sdk:1.0.0")

    // camera-core comes transitively (api) from the SDK; the host adds the rest of CameraX.
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
}
```

```xml
<!-- app/src/main/AndroidManifest.xml: host decisions, not the SDK's -->
<uses-permission android:name="android.permission.INTERNET" tools:node="remove" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" tools:node="remove" />
<!-- implied by tensorflow-lite-gpu-api's manifest (no targetSdkVersion); unused -->
<uses-permission android:name="android.permission.WRITE_EXTERNAL_STORAGE" tools:node="remove" />
<uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" tools:node="remove" />
<uses-permission android:name="android.permission.READ_PHONE_STATE" tools:node="remove" />
```

#### ViewModel: create the client, drive sessions, close the client

This mirrors the demo app's `app/src/main/java/dev/localml/faceid/ui/FaceViewModel.kt`, trimmed to a 1:1 flow for one local user.

```kotlin
class FaceViewModel(app: Application) : AndroidViewModel(app) {

    private var client: FaceIdClient? = null
    private var session: FaceSession? = null
    private var sessionJob: Job? = null

    private val _ui = MutableStateFlow<UiState>(UiState.Loading)
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val _overlay = MutableStateFlow<FrameInfo?>(null)
    val overlay: StateFlow<FrameInfo?> = _overlay.asStateFlow()

    /**
     * Bound to CameraX once. Forwards frames to the current session's analyzer, so starting a
     * new session (Retry) doesn't rebind the camera.
     */
    private val forwarding = ForwardingAnalyzer()
    val analyzer: ImageAnalysis.Analyzer get() = forwarding

    init {
        viewModelScope.launch {
            try {
                // Suspends; the SDK loads the model on Dispatchers.Default. If the ViewModel is
                // cleared meanwhile, the SDK closes the half-built client itself.
                val c = FaceId.create(getApplication(), FaceIdConfig(acceleration = Acceleration.AUTO))
                client = c
                Log.i("FaceId", "Loaded ${c.runtimeInfo}")   // backend, preprocessing, dim, versions
                _ui.value = UiState.Ready(enrolled = c.templates.contains(USER_ID))
            } catch (e: FaceIdException) {
                _ui.value = UiState.Error(messageFor(e.error))   // e.g. ModelNotFound
            }
        }
    }

    fun enroll() = start { it.startEnrollment(USER_ID) }
    fun verify() = start { it.startVerification(USER_ID) }   // 1:1; pass null for 1:N

    private fun start(open: (FaceIdClient) -> FaceSession) {
        val c = client ?: return
        sessionJob?.cancel()          // stop observing the old session first...
        val s = open(c)               // ...the SDK cancels the old session itself
        session = s
        forwarding.delegate = s.analyzer
        // A StateFlow never completes, so this job is cancelled explicitly (next start / onCleared).
        sessionJob = viewModelScope.launch {
            launch { s.frames.collect { _overlay.value = it } }
            s.state.collect { state ->
                _ui.value = render(state)
                if (state is SessionState.Completed || state is SessionState.Failed) {
                    forwarding.delegate = null   // drop frames until the next session
                }
            }
        }
    }

    // Exhaustive `when` without `else`: a new SessionState subtype is a compile error here.
    private fun render(state: SessionState): UiState = when (state) {
        is SessionState.Searching -> UiState.Prompt(
            when (state.guidance) {
                Guidance.NO_FACE        -> "Position your face in the frame"
                Guidance.MULTIPLE_FACES -> "Only one person, please"
                Guidance.MOVE_CLOSER    -> "Move closer"
                Guidance.LOOK_STRAIGHT  -> "Look straight at the camera"
                Guidance.HOLD_STILL     -> "Hold still"
            }
        )
        is SessionState.Capturing -> UiState.Progress("Capturing", state.collected, state.total)
        is SessionState.Liveness  -> UiState.Prompt(
            "Step ${state.step}/${state.total}: ${state.challenge.prompt}"   // localise from the enum in prod
        )
        SessionState.Matching     -> UiState.Prompt("Verifying…")          // data object: no `is`
        is SessionState.Completed -> when (val r = state.result) {
            is FaceResult.Enrolled -> UiState.Done("Enrolled ${r.userId} (${r.samples} samples)")
            is FaceResult.Verified -> UiState.Done(
                // r.userId is String?: for 1:N it is null on a reject (nearest identity not disclosed)
                if (r.matched) "Verified ${r.userId} (%.2f)".format(r.similarity)
                else "Not a match (%.2f)".format(r.similarity)
            )
        }
        is SessionState.Failed -> UiState.Error(messageFor(state.error))
    }

    // Exhaustive over the sealed hierarchy: `data object` cases match by value (no `is`),
    // `data class` cases need `is` to smart-cast to their payload.
    private fun messageFor(error: FaceIdError): String = when (error) {
        FaceIdError.ModelNotFound      -> "Face model missing from the app"
        is FaceIdError.ModelLoadFailed -> "Could not load the face model"          // error.cause for logs
        is FaceIdError.LivenessFailed  -> "Liveness check failed"                  // reserved, not emitted today
        FaceIdError.Timeout            -> "Took too long, try again"
        FaceIdError.MultipleFaces      -> "Multiple faces detected"
        FaceIdError.FaceChanged        -> "Face changed during the check"
        is FaceIdError.NotEnrolled     ->
            if (error.userId != null) "No face enrolled for ${error.userId}" else "Nobody is enrolled yet"
        FaceIdError.NoFaceInImage      -> "No face found"
        FaceIdError.Cancelled          -> "Cancelled"
        is FaceIdError.Internal        -> "Something went wrong"               // report error.cause
    }

    fun deleteEnrollment() = viewModelScope.launch {
        try {
            client?.templates?.delete(USER_ID)
        } catch (e: FaceIdException) {
            _ui.value = UiState.Error(messageFor(e.error))   // Internal: I/O or Keystore failure
        }
    }

    override fun onCleared() {
        sessionJob?.cancel()
        forwarding.delegate = null
        client?.close()        // cancels the active session, waits for in-flight inference, frees native memory
        client = null
    }

    /** Between sessions frames are closed immediately: an ImageProxy that is never closed stalls CameraX. */
    private class ForwardingAnalyzer : ImageAnalysis.Analyzer {
        @Volatile var delegate: ImageAnalysis.Analyzer? = null
        override fun analyze(image: ImageProxy) {
            val target = delegate
            if (target != null) target.analyze(image) else image.close()
        }
    }

    companion object { const val USER_ID = "local-user" }
}

// Host-side UI model (not part of the SDK).
sealed interface UiState {
    data object Loading : UiState
    data class Ready(val enrolled: Boolean) : UiState
    data class Prompt(val text: String) : UiState
    data class Progress(val label: String, val done: Int, val total: Int) : UiState
    data class Done(val text: String) : UiState
    data class Error(val text: String) : UiState
}
```

#### Activity / Fragment: CameraX binding

The demo app does this in a Composable (`app/src/main/java/dev/localml/faceid/ui/CameraPreview.kt`, a `DisposableEffect` keyed on the analyzer). The same thing with Views:

```kotlin
class FaceActivity : AppCompatActivity() {

    private val vm: FaceViewModel by viewModels()
    // One dedicated thread, as the SDK requires: frames are processed in order, never on main.
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_face)
        val previewView = findViewById<PreviewView>(R.id.preview).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER          // what CoordinateMapper assumes
        }
        val overlay = findViewById<FaceOverlayView>(R.id.overlay)

        // CAMERA runtime permission is the HOST's job (request it before this point).

        val imageAnalysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    )
                    .build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST) // drop stale frames
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
            .also { it.setAnalyzer(analysisExecutor, vm.analyzer) }       // bound once (forwarding analyzer)

        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .build()
                )
                .build()
                .also { it.setSurfaceProvider(previewView.surfaceProvider) }
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, imageAnalysis)
        }, ContextCompat.getMainExecutor(this))

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    vm.overlay.collect { info ->
                        overlay.boxes = if (info == null) emptyList() else info.faces.map { face ->
                            CoordinateMapper.toView(
                                bounds = face.bounds,
                                imageWidth = info.imageWidth,      // upright analysis space
                                imageHeight = info.imageHeight,
                                viewWidth = overlay.width.toFloat(),
                                viewHeight = overlay.height.toFloat(),
                                mirror = true,                     // front camera
                            )
                        }
                    }
                }
                launch { vm.ui.collect { render(it) } }
            }
        }
    }

    override fun onDestroy() {
        // bindToLifecycle unbinds automatically on destroy; an in-flight analyze() finishes first.
        analysisExecutor.shutdown()
        super.onDestroy()
    }
}
```


`STRATEGY_KEEP_ONLY_LATEST` is CameraX's default backpressure strategy. Setting it explicitly documents intent. It keeps latency low because the analyzer always sees the newest frame and never builds a backlog.

**Typical flow:** call `enroll()` and wait for `Completed(Enrolled)`. Later (another screen, or another app launch) call `verify()` and wait for `Completed(Verified(matched = true))`.

### 3.4 Still-image example: selfie vs ID photo

```kotlin
suspend fun selfieMatchesDocument(
    client: FaceIdClient,
    selfie: Bitmap,
    idPhoto: Bitmap,      // e.g. the portrait cropped from a scanned ID card
): Boolean {
    return try {
        val a = client.extractTemplate(selfie)
        val b = client.extractTemplate(idPhoto)
        val similarity = client.compare(a, b)
        similarity >= client.config.matchThreshold
    } catch (e: FaceIdException) {
        when (e.error) {
            FaceIdError.NoFaceInImage -> false   // ask the user to retake
            FaceIdError.MultipleFaces -> false
            else -> throw e
        }
    }
}
```

Caveats:
- **There is no liveness here.** A still selfie proves nothing about presence. In a real KYC flow, the selfie side comes from a **verification session** (liveness passed), and the ID side comes from document capture.
- **Cross-domain matching** (live selfie vs a printed, aged, low-resolution, laminated ID portrait) usually needs a **different, calibrated threshold**, and often a model trained for that domain. The 0.70 default is tuned for selfie-vs-selfie *(verify on your own evaluation set)*.
- In production, the **authoritative** selfie-vs-document decision is typically made **server-side** with stronger models. The on-device result is a fast pre-check and UX signal.

---

## 4. Session lifecycle diagrams

### 4.1 Enrollment

```mermaid
stateDiagram-v2
    [*] --> Searching : startEnrollment(userId)

    Searching --> Searching : guidance changes\n(NO_FACE, MULTIPLE_FACES, MOVE_CLOSER, LOOK_STRAIGHT)
    Searching --> Capturing : exactly 1 face, width ≥ 80 px, |yaw| ≤ 20° (HOLD_STILL)

    Capturing --> Capturing : embedded frame ≥ 300 ms after the last → collected++
    Capturing --> Searching : face lost / 2+ faces / quality gate fails
    Capturing --> Completed : collected == enrollmentSamples\n→ mean template → encrypt → store (IO)
    Capturing --> Failed : save failed (Internal)

    Searching --> Failed : cancel() / newer session / client closed → Cancelled
    Capturing --> Failed : cancel() / newer session / client closed → Cancelled

    Completed --> [*] : FaceResult.Enrolled(userId, samples)
    Failed --> [*] : FaceIdError
```

Enrollment has no trackingId guard and never fails on extra faces: a second face just shows `MULTIPLE_FACES` guidance and contributes no sample. Samples count in either state; the state only reflects the current frame's guidance.

### 4.2 Verification

```mermaid
stateDiagram-v2
    [*] --> Searching : startVerification(userId?)\n(gallery loads in background)
    Searching --> Failed : nothing to compare against (NotEnrolled)

    Searching --> Liveness : a face appears\n(challenges randomized: 2 of 4)
    Liveness --> Searching : face lost (NO_FACE)\nchallenge timer keeps running

    state Liveness {
        [*] --> Challenge1
        Challenge1 --> Challenge2 : action detected
        Challenge2 --> [*] : action detected
    }

    Liveness --> Failed : > 1 face (MultipleFaces)
    Liveness --> Failed : challenge not done in 8 s (Timeout)

    Liveness --> Matching : all challenges passed\nremember trackingId, enable embedding
    Matching --> Matching : probe embedding collected
    Matching --> Failed : > 1 face (MultipleFaces)
    Matching --> Failed : trackingId ≠ liveness face (FaceChanged)
    Matching --> Failed : probes not collected in 8 s (Timeout)

    Matching --> Completed : verificationProbes averaged\n→ cosine vs template(s)

    Searching --> Failed : cancel() → Cancelled
    Liveness --> Failed : cancel() → Cancelled
    Matching --> Failed : cancel() → Cancelled

    Completed --> [*] : Verified(userId?, similarity, matched)
    Failed --> [*] : FaceIdError
```

- `NotEnrolled` comes from the background gallery check, so it can arrive in any non-terminal state (normally before the user has done anything).
- If the probe is ready before the gallery has loaded, it is held and matched as soon as the gallery arrives.
- There is no `Capturing` state in verification, and no `LivenessFailed` today (reserved).

**Why the trackingId guard matters:** without it, an attacker could pass liveness with their own live face and then hold up the victim's photo for the probe frames. ML Kit assigns a new tracking ID when a face leaves and re-enters or is replaced, so a change mid-session aborts it. That's a heuristic, not a guarantee. Section 7 covers stronger defences.

### 4.3 Threading sequence

```mermaid
sequenceDiagram
    participant UI as Host UI (main)
    participant VM as ViewModel
    participant CX as CameraX
    participant AN as Analyzer thread (single)
    participant SDK as SDK pipeline

    VM->>SDK: FaceId.create() (suspend, background)
    SDK-->>VM: FaceIdClient
    UI->>CX: setAnalyzer(executor, vm.analyzer) once (forwarding)
    VM->>SDK: startVerification(userId)
    SDK-->>VM: FaceSession
    VM->>VM: forwarding.delegate = session.analyzer
    loop every frame (latest only)
        CX->>AN: analyze(ImageProxy)
        AN->>SDK: ML Kit detect → quality gate
        AN->>SDK: [embedding phase] lock → native/Kotlin warp into input buffer → TFLite run → unlock
        SDK-->>VM: state / frames (StateFlow)
        AN->>CX: imageProxy.close() (finally)
    end
    VM-->>UI: render(SessionState)
    VM->>VM: delegate = null on terminal state (frames dropped)
    VM->>SDK: client.close() in onCleared() (waits for in-flight inference)
```

---

## 5. How to build the SDK step by step

### Step 1: Create the library module

What this project's `faceid-sdk/build.gradle.kts` has today (abridged; the file's comments explain each choice):

```kotlin
plugins {
    alias(libs.plugins.android.library)   // AGP 9.5.3; Kotlin support is built into AGP 9,
                                          // so there is no separate kotlin-android plugin here
}

android {
    namespace = "dev.localml.faceid.sdk"
    compileSdk { version = release(37) { minorApiLevel = 1 } }   // in sync with :app (Compose BOM needs 37.1)
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_static" } }
    }
    ndkVersion = "27.0.12077973"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    androidResources { noCompress += "tflite" }   // covers the library's own test APKs; the host must set it too
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isReturnDefaultValues = true }   // android.graphics stubs in JVM tests
}

kotlin {
    explicitApi()
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }   // library bytecode stays at 17 for hosts on older JDKs
}
```

Still to add for a publishable SDK (steps 7, 9, 10): the binary-compatibility validator, `maven-publish` with `publishing { singleVariant("release") { withSourcesJar() } }`, Dokka, `resourcePrefix = "faceid_"` (the SDK has no resources yet). Note that neither module applies `org.jetbrains.kotlin.android`: with AGP 9 the Kotlin compiler is built in, and the `kotlin { explicitApi() }` block still works (the project builds this way).

`settings.gradle.kts` has `include(":app")` and `include(":faceid-sdk")`, and `:app` depends on `project(":faceid-sdk")`.

### Step 2: Write the API first (API-first design)

1. Write the **public interfaces, sealed types and KDoc** before any implementation. Stub them with `TODO()`.
2. Write the **sample integration** (section 3.3) against the stubs. If the sample is awkward, the API is wrong. This costs almost nothing to fix now and a major version later.
3. **Review it** with the people who will integrate it (product app teams) and with security. Check it against a list:
   - Are any third-party types exposed?
   - Is the threading contract clear?
   - Is every failure a typed error?
   - Can a host misuse it into a security hole (for example, by reading raw embeddings)?
   - Is it usable from Java?
4. Run `apiDump` and commit the `.api` file. That file *is* the reviewed contract.

### Step 3: Build the internal pipeline behind the API

Structure it so each stage is **pure and testable**, with the Android and ML specifics at the edges:

This project's actual layout under `dev.localml.faceid.sdk.internal`:

```
FaceIdClientImpl      implements FaceIdClient and SessionHost; owns the engine + repository; one active session
StillImageExtractor   Bitmap → ACCURATE-mode ML Kit → FaceAligner → embed (extractTemplate)
TemplateStoreImpl     public TemplateStore over FaceRepository, on Dispatchers.IO

camera/FaceAnalyzer   ImageAnalysis.Analyzer: ML Kit detect → QualityGate → preprocess → embed
                      → AnalysisResult (DetectedFace list with FaceSignals, timings); closes the proxy in finally
camera/QualityGate    pure: face width ≥ 80 px, |yaw| ≤ 20°
ml/FaceAligner        Bitmap path: eye-line rotation + square crop + scale in one Matrix draw (stills)
ml/AffineWarp         pure Kotlin YUV → tensor warp + buildInverseAffine: fallback AND test oracle for the C++
nativebridge/NativePreprocessor   JNI facade: lazy isAvailable (loadLibrary), @JvmStatic external
                      nativeWarpYuvToTensor(...) → 0 or a negative error code
ml/FaceEmbedder       TFLite Interpreter, GPU/CPU selection, preallocated direct input buffer
ml/LockedEmbedder     EmbeddingEngine interface + one lock around every embed()/close()
ml/FaceMatcher        pure: cosine, euclidean, meanTemplate, identify (1:N with threshold)
ml/LivenessChecker    pure state machine: FaceSignals + faceCount + timestamp → LivenessState
ml/FaceSignals, VectorMath   library-free value type; L2 normalisation
session/BaseSession   FaceSession plumbing: lock, StateFlows, "first terminal state wins", lazy analyzer
session/SessionHost   what a session needs from the client (config, engine, scope, gallery I/O)
session/EnrollmentSession, VerificationSession   the two state machines
data/FaceRepository   AtomicFile in noBackupFilesDir, in-memory cache, corruption-tolerant
data/TemplateCipher   AES-256-GCM, Keystore key (StrongBox when available), fresh 12-byte IV per write
```

Key ideas:
- Sessions depend on **interfaces**, not the concrete client: `SessionHost` (config, `EmbeddingEngine`, a `CoroutineScope`, `loadGallery()`, `saveTemplate()`). Production wires in `FaceIdClientImpl`; tests wire in an in-memory `FakeHost`.
- Frames reach the state machine as plain `AnalysisResult` values (faces with `FaceSignals`, optional embedding, timestamp) through `BaseSession.onAnalysis(...)`, which is `internal` so tests can call it directly. ML Kit types never get past `FaceAnalyzer`.
- Time comes from the frame's `timestampMs`, not a clock inside the state machine, so tests just pass numbers. Randomness comes from `LivenessChecker.randomChallenges(n, random)`, which takes a seedable `Random`.
- The `ImageAnalysis.Analyzer` is a **thin adapter**: detect, gate, preprocess, embed, publish a result, and close the proxy in `finally`.
- Preallocate input/output buffers (`ByteBuffer.allocateDirect(4 * 112 * 112 * 3).order(nativeOrder())`, `Array(1) { FloatArray(192) }`). Allocating per frame causes GC churn and jank. The native warp writes straight into that direct input buffer.

### Step 4: Unit tests for pure logic (JVM, fast)

`internal` declarations are visible to the module's own `test` source set.

This project has 58 JVM unit tests in six classes: 43 in `FaceMatcherTest`, `LivenessCheckerTest`, `EnrollmentSessionTest`, `VerificationSessionTest` and `PublicApiTest` (config validation, `FaceTemplate.toString()`, `FaceIdException` cause, coordinate mapping), plus 15 in `AffineWarpTest` for the warp and the matrix builder (section 6.7). Run them with `./gradlew :faceid-sdk:testDebugUnitTest` (all 58 passed in the last local run on the JVM). Excerpts from the real tests:

```kotlin
// faceid-sdk/src/test/.../internal/ml/FaceMatcherTest.kt
class FaceMatcherTest {
    private val eps = 1e-5f

    @Test
    fun cosine_identicalVectors_isOne() {
        val v = floatArrayOf(0.3f, -1.2f, 2f, 0.5f)
        assertEquals(1f, FaceMatcher.cosine(v, v), eps)
    }

    @Test
    fun meanTemplate_isUnitLengthAndAveragesDirection() {
        val t = FaceMatcher.meanTemplate(listOf(floatArrayOf(10f, 0f), floatArrayOf(0f, 1f)))
        val norm = sqrt(t.fold(0f) { acc, x -> acc + x * x })
        assertEquals(1f, norm, eps)
        assertEquals(t[0], t[1], eps)   // samples are normalised first, so magnitude doesn't bias it
    }
}

// faceid-sdk/src/test/.../internal/ml/LivenessCheckerTest.kt
class LivenessCheckerTest {
    private fun frame(eyes: Float = 0.9f, smile: Float = 0.1f, yaw: Float = 0f) =
        FaceSignals(leftEyeOpen = eyes, rightEyeOpen = eyes, smiling = smile, yaw = yaw, pitch = 0f, roll = 0f)

    @Test
    fun blink_openClosedOpen_passes() {
        val c = LivenessChecker(listOf(Challenge.BLINK))
        // update(signals, faceCount, timestampMs): time is just a parameter, no fake clock needed
        assertTrue(c.update(frame(eyes = 0.9f), 1, 0) is LivenessState.InProgress)
        assertTrue(c.update(frame(eyes = 0.1f), 1, 100) is LivenessState.InProgress)
        assertEquals(LivenessState.Passed, c.update(frame(eyes = 0.9f), 1, 200))
    }
}
```

The session state machines are tested through `SessionHost` fakes (`SessionTestSupport.kt`):

```kotlin
// In-memory SessionHost. Dispatchers.Unconfined + non-suspending fakes make background work
// (gallery load, template save) run synchronously, so no coroutine test library is needed.
internal class FakeHost(
    override val config: FaceIdConfig = FaceIdConfig(enrollmentSamples = 2, verificationProbes = 2),
    var gallery: Map<String, FloatArray> = emptyMap(),
) : SessionHost {
    val saved = mutableMapOf<String, FloatArray>()
    override val engine: EmbeddingEngine = object : EmbeddingEngine {
        override val backend: String = "TEST"
        override fun embed(face: Bitmap): Embedding? = null
    }
    override val scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined)
    override suspend fun loadGallery(): Map<String, FloatArray> = gallery
    override suspend fun saveTemplate(userId: String, template: FloatArray) { saved[userId] = template }
}

// Helpers build AnalysisResult / DetectedFace values directly: face(trackingId, embedding, smile, yaw)
// and frame(timestampMs, vararg faces).

class VerificationSessionTest {
    private val alice = floatArrayOf(1f, 0f, 0f)
    private val bob = floatArrayOf(0f, 1f, 0f)
    private val host = FakeHost(gallery = mapOf("alice" to alice, "bob" to bob))

    private fun session(userId: String? = "alice") =
        VerificationSession(host, userId, listOf(Challenge.SMILE)).also { it.start() }

    private fun VerificationSession.passLiveness(trackingId: Int = 1) {
        onAnalysis(frame(0, face(trackingId, smile = 0.95f)))
        assertEquals(SessionState.Matching, state.value)
    }

    @Test
    fun oneToN_reject_doesNotDiscloseNearestIdentity() {
        val s = session(userId = null)
        s.passLiveness()
        val stranger = floatArrayOf(0f, 0f, 1f)
        s.onAnalysis(frame(100, face(embedding = stranger)))
        s.onAnalysis(frame(200, face(embedding = stranger)))

        val result = (s.state.value as SessionState.Completed).result as FaceResult.Verified
        assertFalse(result.matched)
        assertNull(result.userId)
    }

    @Test
    fun faceSwapAfterLiveness_fails() {
        val s = session()
        s.passLiveness(trackingId = 1)
        s.onAnalysis(frame(100, face(trackingId = 2, embedding = alice)))
        assertEquals(SessionState.Failed(FaceIdError.FaceChanged), s.state.value)
    }
}
```

Other cases covered: 1:1 only compares against the claimed user, multiple faces during liveness and matching, liveness and matching timeouts, `NotEnrolled` for an unknown user and for an empty 1:N gallery, cancel after completion is a no-op, enrollment spacing and the saved mean template, and `frames` being published for overlays.

Worth adding:
- the `QualityGate` boundaries (yaw of exactly 20°, width of exactly 80 px),
- **Turbine** if you want to assert the whole emitted `StateFlow` sequence rather than the latest value.

> **Head-turn direction pitfall:** the sign convention of ML Kit's `headEulerAngleY` combined with front-camera mirroring decides whether a positive angle means the user's left or right *(verify against ML Kit docs and on a device)*. This project keeps it in one constant, `LivenessChecker.YAW_SIGN_LEFT = 1f`, which the tests use too (`30f * YAW_SIGN_LEFT`). If TURN_LEFT and TURN_RIGHT are swapped on a real device, flip that one constant.

### Step 5: Instrumented tests with recorded frames

A camera can't be unit tested. The fix is to **record once and replay forever**:

1. Record short clips per scenario on real devices: genuine enroll, genuine verify, a different person, a printed photo, a phone screen replay, two faces, poor light. Export frames as JPEGs (or raw YUV) into `src/androidTest/assets/fixtures/<scenario>/`.
2. In `androidTest`, decode the frames into Bitmaps and feed them through the **real** ML Kit + TFLite pipeline via a `FaceSource` that reads from assets instead of CameraX.
3. Assert outcomes:
   - `genuine` → `Verified(matched = true)`
   - `impostor` → `matched = false`
   - `two_faces` → `Failed(MultipleFaces)`
   - `swap_mid_session` → `Failed(FaceChanged)`
4. Also assert **performance budgets**, for example p95 embed time under X ms on a reference device. Run these on a device farm (Firebase Test Lab or an internal lab) across GPU vendors (Adreno, Mali) to catch delegate issues.
5. Test the Keystore store on real hardware too (StrongBox presence varies by device).

### Step 6: The sample app as an integration test

`:app` consumes the SDK **only through its public API**, exactly like an external team would.

- If the demo needs an `internal` symbol, the API is missing something.
- Build it in CI in **release with R8 enabled** to validate the consumer ProGuard rules.
- Its manifest strips INTERNET, which proves offline operation. A smoke test (Espresso/UIAutomator) can launch it and run enroll+verify on fixtures with an injected frame source.

### Step 7: Binary-compatibility validator

```kotlin
// root build.gradle.kts
plugins {
    id("org.jetbrains.kotlinx.binary-compatibility-validator") version "<ver>" // apply false if per-module
}
apiValidation {
    ignoredProjects += listOf("app")              // only the SDK's API is a contract
    nonPublicMarkers += "dev.localml.faceid.sdk.InternalFaceIdApi" // optional opt-in marker
}
```

- `./gradlew apiDump` writes `faceid-sdk/api/faceid-sdk.api`, a text dump of every public and protected JVM signature. **Commit it.**
- `./gradlew apiCheck` runs as part of `check`. It fails the build if the public ABI differs from the committed dump.
- Workflow:
  - A PR that changes the API must also update the `.api` file, so reviewers see the exact ABI diff.
  - An accidental change (a new default param on a data class, a removed method, a changed return type) breaks CI.
- Newer Kotlin Gradle plugin versions have started adding built-in ABI validation *(verify status and task names for your Kotlin version)*.

### Step 8: Semantic versioning

`MAJOR.MINOR.PATCH`, applied to the **public API and documented behaviour**:

| Change | Bump |
|---|---|
| Bug fix, internal refactor, perf, same model behaviour | PATCH |
| New API (additive), new optional config, new model that is calibrated to keep the same threshold semantics | MINOR |
| Removed or renamed API, changed signature, new subtype in an exhaustively-matched sealed type *(team policy)*, threshold semantics changed | MAJOR |

- Deprecate before removing: `@Deprecated(level = WARNING)` → `ERROR` → removal in the next major, with `ReplaceWith`.
- Keep `FaceId.VERSION` and the Gradle `version` in sync (generate one from the other).
- **Model version is separate metadata** (for example `RuntimeInfo` could gain `modelVersion`). A model change can alter similarity distributions even when the API doesn't change.

### Step 9: Publishing an AAR

```kotlin
// faceid-sdk/build.gradle.kts
publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "dev.localml"
            artifactId = "faceid-sdk"
            version = "1.0.0"
            afterEvaluate { from(components["release"]) }
            pom {
                name.set("FaceId SDK")
                description.set("On-device face verification with active liveness")
            }
        }
    }
    repositories {
        maven {
            name = "internal"
            url = uri("https://maven.example.internal/releases")
            credentials {
                username = providers.gradleProperty("mavenUser").orNull
                password = providers.gradleProperty("mavenPassword").orNull
            }
        }
    }
}
```

- Local: `./gradlew :faceid-sdk:publishToMavenLocal`. Consumers add `mavenLocal()` to their repositories and `implementation("dev.localml:faceid-sdk:1.0.0")`.
- CI: `./gradlew :faceid-sdk:publishReleasePublicationToInternalRepository` on a tag. The credentials come from the CI secret store, never from the repo.
- The AAR contains classes, `assets/faceid/mobilefacenet.tflite`, the merged manifest, `proguard.txt` (consumer rules), and the POM listing `api` deps as compile scope and `implementation` deps as runtime scope.
- Inspect the AAR before releasing: `unzip -l faceid-sdk-release.aar`. Check that the model is present and no debug or test assets leaked in.
- Sign artifacts (GPG) and publish checksums if you distribute outside the company.

### Step 10: Changelog and docs

- Keep a `CHANGELOG.md` in "Keep a Changelog" style: Added / Changed / Deprecated / Removed / Fixed / Security. Add a **Model** section whenever the model or thresholds change.
- Write KDoc on every public symbol: the threading contract, the exceptions thrown, and the lifecycle.
- Generate HTML docs with **Dokka** (`./gradlew :faceid-sdk:dokkaHtml` with Dokka 1.x; Dokka 2.x renamed the tasks *(verify)*). Suppress `internal` packages, which Dokka does by default for non-public declarations.
- Ship an **integration guide** (section 3.3 is a starting point), a migration guide per major version, and a FAQ with known device issues.

---

## 6. Native layer (C++/JNI) in an SDK

This section walks through the SDK's native preprocessing layer. The C++ lives in `faceid-sdk/src/main/cpp/` (`CMakeLists.txt`, `yuv_warp.h`, `yuv_warp.cpp`, `jni_bridge.cpp`) and builds `libfaceid_native.so`. The Kotlin side is `internal/nativebridge/NativePreprocessor.kt` and `internal/ml/AffineWarp.kt`. The source files are heavily commented; this section is the "why". **Nothing here has been run or benchmarked on a physical device yet.**

### 6.1 Why native for preprocessing

The Kotlin path that existed before the native layer (`FaceAnalyzer` + `FaceAligner`) did this for every embedded frame:

1. `imageProxy.toBitmap()`: converts the **whole** 640×480 YUV frame to an RGBA `Bitmap` (allocation #1).
2. `Bitmap.createBitmap(..., matrix)` to rotate it upright (allocation #2, another full frame).
3. A `Canvas` draw with one rotate + crop + scale `Matrix` into a 112×112 `Bitmap` (allocation #3).
4. `getPixels` into an `IntArray`, then a per-pixel loop of `putFloat((c − 127.5) / 128)` into the TFLite input buffer.

The model only needs 112 × 112 × 3 = **37,632 floats**, but the path converts and copies roughly 300,000 pixels twice and churns two full-frame bitmaps per embedding. The colour conversion is also hidden inside CameraX, so its exact matrix is not under the SDK's control.

That Bitmap path still exists for two cases only: a host that configured `RGBA_8888` analyzer output instead of the required `YUV_420_888` (slower, but it works), and `extractTemplate(bitmap)` for still images.

Native code fixes the *algorithm* more than the language: it only touches the 12,544 output pixels and reads the YUV planes directly. C++ also gives predictable performance with no GC or bounds-check overhead, and a clean path to SIMD later (section 6.9).

What native code is **not** for here: it isn't a security boundary. Moving preprocessing to C++ raises the bar for casual hooking a little, but Frida hooks native functions just as easily. Server-side decisions remain the real defence (section 7).

### 6.2 The fused warp: one pass per frame

`yuv_warp.cpp` is pure C++17 with no JNI or Android headers, so the same file could be unit-tested on a desktop or shared with iOS. For **each of the 112×112 output pixels**:

1. **Inverse affine.** Six floats map output pixel `(ox, oy)` to a source point `(x, y)` in the **raw, sensor-oriented** YUV frame: `x = m0·ox + m1·oy + m2`, `y = m3·ox + m4·oy + m5`. `AffineWarp.buildInverseAffine` computes them once per frame on the Kotlin side, into a reused `FloatArray(6)`. It folds in the upright rotation (`rotationDegrees`, because ML Kit's box and landmarks are upright), the eye-line rotation, the square crop (clamped inside the frame), the scale to 112, and the half-pixel-centre conventions. In the inner loop the row-invariant part is hoisted, so each pixel costs two multiply-adds per coordinate.
2. **Bilinear sample** of Y at `(x, y)` and of U and V at the half-resolution chroma position, honouring each plane's `rowStride` and `pixelStride`. This covers fully planar **I420** (`pixelStride == 1`) and interleaved **NV12/NV21** (`pixelStride == 2`, where the U and V "planes" are two views into one buffer offset by a byte). Coordinates outside the frame are **clamped to the nearest edge pixel** before sampling, so every index is valid.
3. **BT.601 full-range YUV → RGB** (`R = Y + 1.402·V'`, `G = Y − 0.344136·U' − 0.714136·V'`, `B = Y + 1.772·U'`, with `U' = U − 128` and `V' = V − 128`), clamped to [0, 255].
4. **Normalise** with `(x − 127.5) / 128`, the MobileFaceNet training convention (one reciprocal, no per-channel division).
5. **Write float32 RGB** (HWC, i.e. NHWC with N = 1) **straight into the TFLite input direct `ByteBuffer`**.

So rotation, eye alignment, crop, resize, colour conversion and normalisation are fused into one loop. There are zero `Bitmap` allocations per frame and no copies of pixel data across JNI (only the 6-float matrix is copied, see 6.3).

Things to be ready to discuss:
- **Bilinear on YUV vs on RGB.** YUV→RGB is a linear transform, so interpolating Y/U/V and then converting gives the same result as converting the four neighbours and interpolating, except where the final [0, 255] clamp kicks in. It also costs a third of the conversion work. The threshold still needs re-validating, because the old `toBitmap()` path used CameraX's own converter and a different resampling chain.
- **Full vs limited range.** The code assumes camera `YUV_420_888` is full-range (JFIF-style) BT.601, which is the usual case on Android *(verify per device; camera metadata doesn't always say)*. Using limited-range coefficients on full-range data, or vice versa, shifts contrast slightly. What matters most is that both paths use the same convention.
- **Chroma siting.** The code uses centred (JPEG) siting: chroma sample `j` covers luma `[2j, 2j+2)`, so chroma coordinate = `luma × 0.5 − 0.25`. A different siting would only shift chroma by a fraction of a pixel.
- **Odd frame sizes.** Chroma dimensions round up: `(width + 1) / 2`.

### 6.3 Direct ByteBuffers: zero copies across JNI

| Buffer | Where it comes from | How native code reads it |
|---|---|---|
| Y, U, V planes | `ImageProxy.planes[i].buffer`, already **direct** `ByteBuffer`s backed by the camera's native memory | `GetDirectBufferAddress` gives a raw pointer, `GetDirectBufferCapacity` its size for bounds checks |
| Output tensor | `FaceEmbedder`'s preallocated `ByteBuffer.allocateDirect(4 * 112 * 112 * 3).order(ByteOrder.nativeOrder())` | Same; native writes `float`s in place, then TFLite reads the same memory |

Rules that keep this correct:
- **Lifetime.** A direct buffer's address is only valid while its owner is alive. The `ImageProxy` stays open until the synchronous native call returns (it is closed in `FaceAnalyzer`'s `finally`), and the input buffer belongs to the embedder.
- **Native byte order.** TFLite reads floats in native order (little-endian on Android), so the output buffer must be `order(ByteOrder.nativeOrder())`, or the Kotlin fallback's `putFloat` would write the wrong bytes.
- **Address ignores position.** `GetDirectBufferAddress` returns the start of the buffer regardless of its `position()`/`limit()`. Both implementations index absolutely from 0 up to `capacity()`, which is how CameraX plane buffers are meant to be read.
- **Heap buffers have no address.** `GetDirectBufferAddress` returns `nullptr` for a non-direct buffer; the bridge maps that to error `-1` instead of dereferencing it.
- **Bounds checks before the loop.** `yuv_warp.cpp` requires each plane to hold at least `(rows − 1) · rowStride + (cols − 1) · pixelStride + 1` bytes, computed in 64-bit so a hostile stride can't overflow the check. It deliberately does **not** demand `rowStride · rows`: HALs often omit the padding after the last row, and an NV21 "U plane" view ends one byte before the shared buffer. It also checks the output capacity, that the matrix is finite and that `std` is non-zero. Every index in the hot loop is then provably in bounds. A bad read here would be a SIGSEGV in the host app, not an exception.
- **Small arrays: copy, don't pin.** The 6-float matrix is copied with `GetFloatArrayRegion` (after checking the length is 6, since a short array would raise a pending exception). Copying 24 bytes is cheaper than entering a `GetPrimitiveArrayCritical` region and has none of its restrictions.
- **One writer.** The input buffer is shared by every embedding call, so the warp runs inside `LockedEmbedder.embedPreprocessed { input -> ... }`, under the same lock as `Interpreter.run()`. It can never race an `extractTemplate()` call. For 12,544 pixels the extra lock hold time should be well under a millisecond (expected, not yet measured).

### 6.4 RegisterNatives instead of `Java_...` symbol names

`jni_bridge.cpp` implements `JNI_OnLoad`, which calls `FindClass("dev/localml/faceid/sdk/internal/nativebridge/NativePreprocessor")`, then `RegisterNatives` with a one-entry table `{name, JNI signature, function pointer}` for `nativeWarpYuvToTensor`, then deletes the local class ref. Nothing is cached across calls. If any step fails it clears the pending exception, logs, and returns `JNI_ERR`. `System.loadLibrary` then throws, `NativePreprocessor.isAvailable` (a `lazy` around `runCatching { System.loadLibrary("faceid_native") }`) becomes `false`, and the client uses Kotlin.

| | `Java_pkg_Class_method` exported symbols | `RegisterNatives` in `JNI_OnLoad` |
|---|---|---|
| Symbol exports | Every native method must be an exported symbol | Only `JNI_OnLoad` is exported; everything else can be `static` / hidden |
| When a mismatch shows up | First call: `UnsatisfiedLinkError` deep inside a camera callback | At `System.loadLibrary`: the VM checks the signature string against the real method during registration, so the SDK can fall back to Kotlin cleanly |
| Lookup cost | dlsym-style lookup on first call | None after load |
| Renames | The C function name must encode the package, class and method (mangled) | Names live in one table; C++ function names are free |

Kotlin-specific details that bite:
- **`@JvmStatic` on `object` members.** Without it, an `external fun` in an `object` is an *instance* method on `NativePreprocessor.INSTANCE`, so the C++ function would receive a `jobject` and the signature would differ. `nativeWarpYuvToTensor` is `@JvmStatic`, so the C++ function takes `(JNIEnv*, jclass, ...)`.
- **`internal` name mangling.** Kotlin gives `internal` *members* a mangled JVM name (`name$moduleName`), which `RegisterNatives` would have to match. Here the class is `internal object NativePreprocessor`, but the `external fun` inside it has default (public) visibility, so its JVM name is plain `nativeWarpYuvToTensor`. The object itself still isn't visible to hosts.
- **The signature string.** `(Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;IIIII[FILjava/nio/ByteBuffer;FF)I` has to match the Kotlin declaration exactly. Get it wrong and registration fails at load, which is the point.
- **R8.** Registration is by string, so R8 must keep the class name and the native method name. `consumer-rules.pro` keeps them explicitly (2.16) rather than relying on the host's ProGuard config. If a name changed anyway, the symptom is a registration failure at load time, which the SDK treats as "native unavailable".
- **`FindClass` in `JNI_OnLoad`** uses the class loader of the code that called `System.loadLibrary`, so the SDK's classes are visible. On a natively created thread `FindClass` would use the system loader and fail. That's why the class is resolved at load time. (It isn't cached because nothing needs it later; if it were, it would have to become a global ref.)

### 6.5 `c++_static` vs `c++_shared` in a library

| | `c++_static` (this SDK) | `c++_shared` |
|---|---|---|
| What ships | libc++ is linked into `libfaceid_native.so` | A separate `libc++_shared.so` must ship in the APK |
| Host conflict risk | None: no extra `.so`, and with hidden visibility the libc++ symbols don't leak | High: if the host or another SDK also ships `libc++_shared.so` built with a **different NDK**, packaging hits a duplicate-file conflict (`pickFirst` picks one) and the other side runs against a libc++ it wasn't built for |
| Size | Only the libc++ parts actually used are linked in | One shared copy, which only pays off with several C++ `.so`s |
| Restriction | Don't pass C++ objects, exceptions or RTTI across `.so` boundaries (each `.so` has its own runtime copy) | Required when several of *your own* `.so`s share C++ types or exceptions |

The NDK guidance is to use `c++_shared` when an app has several shared libraries that use C++ *(verify the exact wording in the NDK C++ library support docs)*. For an SDK with **one** `.so` and a C-style JNI boundary (raw pointers, ints, floats, no C++ types crossing), `c++_static` is the safe choice because it can't conflict with whatever the host app ships. This project sets it with `arguments += "-DANDROID_STL=c++_static"` in `defaultConfig.externalNativeBuild.cmake`, and also compiles with `-fno-exceptions -fno-rtti`: the code has no throwing paths, so no C++ exception can ever unwind through JNI frames.

### 6.6 Build flags, ABIs, APK size and 16 KB pages

- **Toolchain:** NDK `27.0.12077973`, CMake `3.22.1`, C++17. Pinning `ndkVersion` makes builds reproducible across machines and CI.
- **Compile flags** (from `CMakeLists.txt`):
  - `-Wall -Wextra -Werror`.
  - `-O3` even in debug builds, so the HUD's preprocess time reflects optimised code.
  - **Not** `-ffast-math`: it lets the compiler assume NaN/Inf never occur (folding the `std::isfinite` matrix validation to `true`) and reassociate float math, which would make native output drift from the Kotlin oracle.
  - `-fno-exceptions -fno-rtti`.
- **Symbol visibility:** `-fvisibility=hidden -fvisibility-inlines-hidden` hides everything except what is marked `JNIEXPORT` (just `JNI_OnLoad`). Benefits: a smaller `.so`, faster loading, no symbol clashes with host libraries that happen to define the same names, and less of the implementation visible to reverse engineering. The link step adds `-Wl,--exclude-libs,ALL` (don't re-export the static libc++ symbols) and `-Wl,--gc-sections` (drop unused sections). Check what is exported with `llvm-nm -D --defined-only libfaceid_native.so`; it should list `JNI_OnLoad` and little else *(not yet checked on a build output)*.
- **ABIs:** a library builds every ABI its NDK supports unless told otherwise. This SDK sets `ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }`, matching the demo app: real phones plus x86_64 emulators. The trade-off: a host that also ships 32-bit `x86` gets no `libfaceid_native.so` there, and the SDK quietly uses the Kotlin warp on that ABI. Dropping the filter would cover it at the cost of one more tiny `.so`. With an **AAB**, Play delivers only the device's ABI, so each user downloads one copy of each `.so` either way.
- **APK size:** `libfaceid_native.so` is one algorithm with no dependencies. The unstripped **debug** build is about 84 KB for arm64-v8a (79–86 KB across the three ABIs, static libc++ included); the stripped release size hasn't been measured. That's small next to TFLite's own native libraries. libyuv would add more for a similar job, which is one reason this project hand-wrote the one fused loop it needs.
- **16 KB page size:** Android 15 added support for devices that use 16 KB memory pages. Every `LOAD` segment of a native library must then be aligned to 16 KB, or the library fails to load on those devices. Google Play requires 16 KB support for apps targeting Android 15+ that include native code *(verify the current deadline and scope)*. NDK r28 and later align to 16 KB by default; with **NDK r27** (this project) `CMakeLists.txt` passes `-Wl,-z,max-page-size=16384` explicitly (the NDK also has a CMake option, `ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES`, *verify*). In the debug build output, both `LOAD` segments of `libfaceid_native.so` have 0x4000 (16 KB) alignment for all three ABIs (read from the ELF program headers). Your own `.so` is only half the job, though: **every** prebuilt `.so` in the APK (TFLite, the GPU delegate, ML Kit) must be aligned too, and uncompressed `.so`s must be 16 KB zip-aligned (recent AGP does this). Check with APK Analyzer's alignment column or `zipalign -c -P 16 -v 4 app.apk` *(verify flags)*, and test on a 16 KB emulator image.

### 6.7 Kotlin fallback and oracle testing

```
Preprocessing.AUTO   → native if NativePreprocessor.isAvailable, else Kotlin
Preprocessing.NATIVE → native; if unavailable, log a warning and use Kotlin
Preprocessing.KOTLIN → AffineWarp, always
(resolved once in FaceId.create, alongside the model load)
RuntimeInfo.preprocessing → "native C++" or "Kotlin"; FrameInfo.preprocessMs → its per-frame cost
```

- `NativePreprocessor.isAvailable` is false if `System.loadLibrary("faceid_native")` or registration failed: an ABI the library wasn't built for, a 16 KB alignment problem, an R8 rename, or a broken build. The SDK keeps working on the Kotlin path instead of crashing the host.
- **Per-frame errors skip the frame.** If the warp returns a negative code (`-1` null/non-direct buffer, `-2` bad dimensions or strides, `-3` plane too small, `-4` output too small, `-5` bad matrix, `-6` bad mean/std), `FaceAnalyzer` logs it once and skips embedding for that frame rather than feeding garbage to the model. The same frame layout repeats every frame, so one log line is enough.
- `AffineWarp` is a **line-by-line Kotlin port of the same algorithm**: same inputs (`ByteBuffer`s + strides, absolute indexing, `capacity()` as the size), same matrix, same sampling and clamping, same BT.601 coefficients, same normalisation, and the same error codes. That makes it two things at once:
  1. **A fallback** with identical semantics, so embeddings (and therefore the threshold) don't depend on which path ran.
  2. **A test oracle.**
     - **JVM** (`AffineWarpTest`, 15 tests): identity matrix over I420 with padded strides, NV21 matching I420 for the same image, odd frame sizes, grey normalising to ≈0, known colours through BT.601 full range, the normalisation formula, clamp-to-edge, half-pixel bilinear interpolation, every error code, and the matrix builder (output centre and corners map to the face crop for all four rotations, the eye angle rotates the output axes independent of which eye is "left", crop clamping, degenerate boxes), plus an end-to-end 90° rotation case.
     - **Instrumented** (`NativePreprocessorTest`): 60 random frames (sizes 64–1280 × 64–960, alternating I420 and NV21 with random padding, random rotation, tilt and boxes that stick out of the frame) through both paths, asserting max abs difference < 1e-3. It also checks native and Kotlin return the same error codes, and a timing test logs native vs Kotlin µs per 112×112 warp from a 640×480 NV21 frame. C++ and Kotlin can differ in the last bits (FMA contraction, evaluation order), so the comparison is a tolerance, not equality.
- **None of the instrumented tests have been run yet** (no device or emulator run recorded), so there are no timing numbers.
- What this does *not* prove: that the output matches what the model was trained on. That needs a golden-embedding test (a known face image whose embedding was computed in the reference Python pipeline, asserting cosine ≈ 1). It's on the roadmap.

### 6.8 JNI pitfalls (and how this design avoids them)

| Pitfall | What goes wrong | Mitigation |
|---|---|---|
| **Local reference leaks** | Every `jobject` a JNI call returns (`FindClass`, `NewObject`, `GetObjectArrayElement`, …) is a local ref, freed only when the native method returns. Creating them in a loop overflows the local ref table (a hard abort, limited to a few hundred on older Android versions *(verify)*). | The per-frame call creates no Java objects: it receives buffers and primitives and returns an `int`. `JNI_OnLoad` deletes its one local class ref explicitly. Where loops are unavoidable, use `DeleteLocalRef` or `PushLocalFrame` / `PopLocalFrame`. |
| **Caching local refs** | A `jclass` from `FindClass` is invalid after the call returns; caching it causes intermittent crashes. | Promote with `NewGlobalRef` if you must cache; `jmethodID` / `jfieldID` are not refs and can be cached as-is. |
| **`GetPrimitiveArrayCritical` restrictions** | Between Get and Release you must not call other JNI functions, block, or allocate Java objects, and you should stay short: the GC may be paused or the array pinned meanwhile. | Not used here: direct buffers give stable pointers for the planes, and the 6-float matrix is copied with `GetFloatArrayRegion`. If you do use it, keep the region to a tight loop and release with the right mode (`0`, `JNI_COMMIT`, `JNI_ABORT`). |
| **Exceptions across the boundary** | A C++ exception unwinding into JVM frames is undefined behaviour (usually a crash). A pending Java exception followed by more JNI calls is also undefined. | One rule for the boundary: **nothing is thrown into Java**. The library is built with `-fno-exceptions`, every failure is a negative return code, and the Kotlin side skips the frame. The array length is checked before `GetFloatArrayRegion` so it can't leave a pending exception, and `ExceptionCheck()` / `ExceptionClear()` guard the rest. (The alternative is `ThrowNew` and return immediately.) |
| **Thread attach / detach** | Native threads you create have no `JNIEnv`. `JNIEnv*` is per-thread and must never be shared. | All calls here are synchronous on the analysis thread, which is already attached. A native worker thread would `AttachCurrentThread` via the cached `JavaVM*` and `DetachCurrentThread` before exiting (or use a `pthread_key` destructor). |
| **Keeping Java objects alive** | Native code holds a raw pointer into a buffer whose Java owner is garbage-collected or closed (an `ImageProxy` closed early, a buffer reallocated). | Pointers are used only for the duration of one synchronous call, while the Kotlin caller holds strong references to the proxy and buffer. Never store a direct-buffer address across calls. |
| **R8 and native method names** | R8 renames the class or `external` methods, so `RegisterNatives` (or `Java_` lookup) can't find them. | Keep rule for the native class in `consumer-rules.pro`; registration failure falls back to Kotlin rather than crashing. |
| **Debuggability** | A native crash is a SIGSEGV tombstone, not a stack trace. | Keep unstripped `.so`s (AGP keeps them under `build/intermediates`) and upload native debug symbols to Play Console / Crashlytics. Symbolise locally with `ndk-stack`. Use ASan / HWASan builds to catch out-of-bounds reads in the warp early. |

### 6.9 What I'd do next in native code

- **NEON.** The loop is gather-heavy (bilinear reads at arbitrary positions), so auto-vectorisation helps little. The vectorisable parts are the YUV→RGB matrix and normalisation, 4 or 8 pixels at a time with `float32x4_t` intrinsics, after gathering samples per row segment.
- **libyuv** if the pipeline grows: `Android420ToABGR` and friends handle strides and have NEON paths, but you then need separate rotate, crop and scale passes plus intermediate buffers, which is exactly what the fused loop avoids.
- **Benchmarks.** Native vs Kotlin `preprocessMs` (median and p90) on low- and high-end devices, recorded in the README's performance table.

---

## 7. Production hardening roadmap

What an exchange-grade identity SDK would add, in rough priority order.

| # | Capability | Why | Sketch |
|---|---|---|---|
| 1 | **Passive anti-spoof (PAD) model** | Active challenges alone can be beaten by video replay plus responsive puppeteering, or by masks. | Second TFLite model on the face crop (texture/moiré/depth cues) giving a liveness score. Fuse it with the active result. Certify against ISO/IEC 30107-3 PAD testing *(verify certification path)*. |
| 2 | **Injection-attack / virtual-camera detection** | Attackers bypass the physical camera completely (virtual camera apps, hooking frameworks, emulators, rooted devices feeding a video into the stream). | Check camera metadata consistency (sensor timestamps, exposure, frame timing jitter), detect emulators, root and hooks, and correlate with device-integrity signals. Run some of it in native code to make hooking harder. |
| 3 | **Play Integrity attestation + server nonce** | Proves the request comes from a genuine app on a genuine device, and binds the attempt to a server challenge so it can't be replayed. | 1) Backend issues a one-time nonce/session ID. 2) SDK requests a Play Integrity token bound to it (standard requests use a `requestHash`; classic requests use a `nonce` *(verify current API)*). 3) Token and result go to the backend, which decrypts and verifies it with Google. |
| 4 | **Signed result payload with a server-side final decision** | **Never trust a client boolean.** A repackaged host or Frida can flip `matched = true`. | The SDK produces `{sessionNonce, userId, similarity, livenessScores, modelVersion, deviceSignals, timestamp}`, signed with a Keystore key (attested via key attestation). Sent over **OkHttp with certificate pinning** (`CertificatePinner`, with backup pins and a rotation plan). The **server** verifies the signature, nonce freshness and attestation, applies risk rules, and decides. For high-risk actions, also upload an encrypted best frame for server-side re-verification. |
| 5 | **Remote model delivery** | Ship new PAD and recognition models without an app release. Do staged rollouts and kill switches. | Download from a CDN, then **verify a SHA-256 hash and signature** (public key pinned in the SDK) before loading. Store in app-private storage and load atomically. **Fall back** to the bundled model if verification or loading fails. Version-gate per SDK and device tier. Note that Play policy restricts downloading *executable code*; model weights are data, but stay within policy *(verify)*. |
| 6 | **Telemetry without PII** | Tune thresholds, find device-specific failures, and detect attack campaigns. | Events: session start/end, state durations, error type, backend, latency percentiles, quality-gate rejections, model version. **No images, no embeddings, no raw user IDs** (hash or pseudonymise). Sample and batch. Let the host opt in or plug in its own analytics sink via an interface. |
| 7 | **Java-friendly adapter** | Many large host apps still have Java modules. `suspend` and `StateFlow` are awkward from Java. | `@JvmStatic` on factory methods, `@JvmOverloads` or a Builder for config, and a `FaceIdJava.create(context, config, callback)` that returns a `Cancellable`. `session.addListener(SessionListener)` bridges the `StateFlow` to callbacks on a chosen `Executor`. |
| 8 | **React Native / hybrid bridge** | Some exchange surfaces are RN, Flutter or web-view. | A thin `:faceid-react-native` module: a `ReactContextBaseJavaModule` (or TurboModule) exposing `startVerification()` as a Promise and emitting state events via `RCTDeviceEventEmitter`, plus a native camera view component. The core stays native. Same idea for Flutter (platform channels). |
| 9 | **Prebuilt Compose UI module (`:faceid-ui`)** | Integration in hours instead of days, with consistent UX. | `@Composable fun FaceVerificationScreen(client, userId, onResult)` that owns the CameraX preview, oval mask, guidance text, challenge animations and accessibility. Themable through parameters or a `FaceIdTheme`. Depends on `:faceid-sdk`. |
| 10 | **C++/JNI preprocessing** (*implemented in this project*, section 6) | The Bitmap-based path converted and rotated whole frames and allocated three Bitmaps per embedding. | Done: one fused native warp from raw YUV into the TFLite input buffer, with an identical Kotlin fallback and oracle tests. Next: run the instrumented tests and measure native vs Kotlin on devices, NEON for the colour math, a golden-embedding test. |
| 11 | **INT8 model variant** | About 4× smaller and faster on CPU/DSP. | Post-training quantisation with a representative dataset. **Re-calibrate the threshold** (similarity distributions shift). Pick the variant per device tier. |
| 12 | **Device-tier based config** | A budget phone can't run GPU + PAD + recognition at 30 fps. | Benchmark at first launch, or use a server-side device list. Tier → backend, model variant, frame stride and resolution. Delivered via remote config with safe local defaults. |

Also worth mentioning:
- **Threshold calibration.** Measure FAR/FRR on a labelled set (with demographic breakdowns for fairness), pick operating points per use case (login vs withdrawal), and serve them from the backend.
- **Accessibility.** Offer non-motion challenge alternatives and screen-reader prompts.
- **Migration to LiteRT.** Google has rebranded TensorFlow Lite as LiteRT with new artifact coordinates *(verify)*. Hiding TFLite behind the internal `EmbeddingEngine` interface makes that a non-breaking change.
- **Key management on device change.** Keystore keys don't survive a reinstall or move to a new device, so templates must be re-enrolled. Document this and make `NotEnrolled` drive the UX.
