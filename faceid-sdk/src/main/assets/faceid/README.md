# Model assets (`:faceid-sdk`)

This folder (`faceid-sdk/src/main/assets/faceid/`) must contain **`mobilefacenet.tflite`**.
It is not committed to the repo. The SDK loads it from the asset path `faceid/mobilefacenet.tflite`
(`FaceIdConfig.modelAssetPath`). The `faceid/` sub-folder namespaces the file: library assets are
merged into the host APK, so a generic name at the assets root could collide with a host asset.
Fetch it with:

```powershell
powershell -ExecutionPolicy Bypass -File scripts\download_model.ps1   # Windows
```
```bash
./scripts/download_model.sh                                          # macOS / Linux
```

## Expected model contract

| Property | Value |
|---|---|
| Architecture | MobileFaceNet (face embedding / recognition) |
| Input tensor | `float32 [1, 112, 112, 3]`, RGB, NHWC |
| Input normalization | `(pixel - 127.5) / 128` (roughly [-1, 1]) |
| Input content | Face aligned on the eye landmarks (rotated so eyes are level), cropped to 112x112 |
| Output tensor | `float32 [1, 192]` embedding |
| Post-processing | SDK L2-normalizes the vector, then compares with cosine similarity |

If you swap in a different model (for example a 128-d output or a different normalization),
update the SDK's `internal/ml` package (and `FaceIdConfig.matchThreshold`). Preprocessing **must** match what the model
was trained with, otherwise similarity scores become meaningless.

## Why it must stay uncompressed

The interpreter loads the model with a **memory-mapped** `MappedByteBuffer` obtained from
`AssetManager.openFd(...)`. `openFd` only works for assets stored **uncompressed** in the APK.
The Gradle build already configures this (`noCompress` for `tflite` in `androidResources`).
Assets are packaged by the consuming **app**, so the setting must be present in the app module
(not only in the library); do not remove it. Symptom if it is missing: a `FileNotFoundException`
mentioning that the file "can be probably compressed" when `FaceId.create` loads the model (reported as `FaceIdError.ModelLoadFailed`).

## Integrity and licensing

- The download scripts print the SHA-256 of the file. Record it here once you have verified the model:
  - `SHA256: <fill in>`
- The model weights come from a third-party repository. **Check that repository's license
  before publishing this app or redistributing the model.**
