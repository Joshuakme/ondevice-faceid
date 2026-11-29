#!/usr/bin/env bash
# Downloads a MobileFaceNet TFLite model into faceid-sdk/src/main/assets/faceid/mobilefacenet.tflite.
#
# Expected model contract (what the app's ml/ code assumes):
#   - Input : float32 [1, 112, 112, 3], RGB, normalized as (x - 127.5) / 128
#   - Output: float32 [1, 192] embedding (the app L2-normalizes it)
#
# Default source (public GitHub repo, Flutter face-auth demo):
#   https://github.com/MCarlomagno/FaceRecognitionAuth/raw/master/assets/mobilefacenet.tflite
# Alternative source (Android face recognition demo with MobileFaceNet-style models):
#   https://github.com/estebanuri/face_recognition
#   (browse the repo for the .tflite asset and pass its raw URL as the first argument)
#
# LICENSE WARNING: third-party model weights carry their own license terms.
# Check the source repository's license before publishing or redistributing.
#
# Usage:
#   ./scripts/download_model.sh            # default URL
#   ./scripts/download_model.sh <url>      # custom URL
#   FORCE=1 ./scripts/download_model.sh    # re-download even if present
set -euo pipefail

URL="${1:-https://github.com/MCarlomagno/FaceRecognitionAuth/raw/master/assets/mobilefacenet.tflite}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(dirname "$SCRIPT_DIR")"
ASSETS_DIR="$REPO_ROOT/faceid-sdk/src/main/assets/faceid"
TARGET="$ASSETS_DIR/mobilefacenet.tflite"

mkdir -p "$ASSETS_DIR"

if [[ -f "$TARGET" && "${FORCE:-0}" != "1" ]]; then
  echo "Model already exists at $TARGET (set FORCE=1 to re-download)."
else
  echo "Downloading model from:"
  echo "  $URL"
  TMP="$TARGET.part"
  if ! curl -fL --retry 3 -o "$TMP" "$URL"; then
    rm -f "$TMP"
    echo "Download failed." >&2
    exit 1
  fi
  mv -f "$TMP" "$TARGET"
fi

SIZE=$(wc -c < "$TARGET" | tr -d ' ')
if command -v sha256sum >/dev/null 2>&1; then
  HASH=$(sha256sum "$TARGET" | awk '{print $1}')
else
  HASH=$(shasum -a 256 "$TARGET" | awk '{print $1}')
fi

echo
echo "Saved : $TARGET"
echo "Size  : $SIZE bytes"
echo "SHA256: $HASH"

if (( SIZE < 102400 )); then
  echo "WARNING: file is unexpectedly small - it may be an HTML error page rather than a .tflite model." >&2
fi

echo
echo "WARNING: verify the model's LICENSE in the source repository before publishing the app or redistributing the model."
echo "Tip: record the SHA-256 above (e.g. in faceid-sdk/src/main/assets/faceid/README.md) for future integrity checks."
