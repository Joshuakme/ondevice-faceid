<#
.SYNOPSIS
  Downloads a MobileFaceNet TFLite model into faceid-sdk/src/main/assets/faceid/mobilefacenet.tflite.

.DESCRIPTION
  Expected model contract (what the app's ml/ code assumes):
    - Input : float32 [1, 112, 112, 3], RGB, normalized as (x - 127.5) / 128
    - Output: float32 [1, 192] embedding (the app L2-normalizes it)

  Default source (public GitHub repo, Flutter face-auth demo):
    https://github.com/MCarlomagno/FaceRecognitionAuth/raw/master/assets/mobilefacenet.tflite

  Alternative source (Android face recognition demo with MobileFaceNet-style models):
    https://github.com/estebanuri/face_recognition
    (browse the repo for the .tflite asset and pass its raw URL via -Url)

  LICENSE WARNING: third-party model weights carry their own license terms.
  Check the source repository's license (and the original training data's terms)
  before publishing this app or redistributing the model file.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts\download_model.ps1
.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts\download_model.ps1 -Url https://example.com/model.tflite -Force
#>
param(
    [string]$Url = "https://github.com/MCarlomagno/FaceRecognitionAuth/raw/master/assets/mobilefacenet.tflite",
    [switch]$Force
)

$ErrorActionPreference = "Stop"

# Resolve paths relative to the repo root (this script lives in <root>/scripts)
$RepoRoot  = Split-Path -Parent $PSScriptRoot
$AssetsDir = Join-Path $RepoRoot "faceid-sdk\src\main\assets\faceid"
$Target    = Join-Path $AssetsDir "mobilefacenet.tflite"

if (-not (Test-Path $AssetsDir)) {
    New-Item -ItemType Directory -Force -Path $AssetsDir | Out-Null
    Write-Host "Created $AssetsDir"
}

if ((Test-Path $Target) -and -not $Force) {
    Write-Host "Model already exists at $Target (use -Force to re-download)."
} else {
    Write-Host "Downloading model from:"
    Write-Host "  $Url"
    # TLS 1.2 for Windows PowerShell 5.1
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    $Tmp = "$Target.part"
    try {
        Invoke-WebRequest -Uri $Url -OutFile $Tmp -UseBasicParsing
        Move-Item -Force $Tmp $Target
    } catch {
        if (Test-Path $Tmp) { Remove-Item -Force $Tmp }
        Write-Error "Download failed: $($_.Exception.Message)"
        exit 1
    }
}

$Info = Get-Item $Target
$Hash = (Get-FileHash -Algorithm SHA256 -Path $Target).Hash.ToLower()

Write-Host ""
Write-Host "Saved : $Target"
Write-Host ("Size  : {0:N0} bytes ({1:N2} MB)" -f $Info.Length, ($Info.Length / 1MB))
Write-Host "SHA256: $Hash"

if ($Info.Length -lt 100KB) {
    Write-Warning "File is unexpectedly small - it may be an HTML error page rather than a .tflite model."
}

Write-Host ""
Write-Warning "Verify the model's LICENSE in the source repository before publishing the app or redistributing the model."
Write-Host "Tip: record the SHA-256 above (e.g. in faceid-sdk/src/main/assets/faceid/README.md) so future downloads can be checked for integrity."
