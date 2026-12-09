param(
    [ValidateSet("whisper", "zipformer")]
    [string]$Model = "whisper",
    [string]$WhisperDir = (Join-Path $env:USERPROFILE "Downloads\jarvis-whisper-tiny-sherpa-int8"),
    [string]$CacheDir = (Join-Path $PSScriptRoot "..\app\build\stt_benchmark_cache")
)

$ErrorActionPreference = "Stop"

if ($Model -eq "whisper") {
    $DeviceModelDir = "/data/user/0/com.surya.jarvis/files/stt_models/jarvis-whisper-tiny"
    $RequiredFiles = [ordered]@{
        "jarvis-whisper-tiny-encoder.int8.onnx" = "5bd2bd44e6d866bb7caa6a4dd97c636355a33aa5a07a6b20d66b4329c0a76e70"
        "jarvis-whisper-tiny-decoder.int8.onnx" = "6bfe1be221ab65138b96f077a94bc4ccdc73f641535a955a6dd3b4daca6782e2"
        "jarvis-whisper-tiny-tokens.txt"        = "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126"
    }
    if (-not (Test-Path $WhisperDir)) {
        throw "Whisper model folder not found: $WhisperDir"
    }
    $SourceRoot = $WhisperDir
} else {
    $ModelUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-en-20M-2023-02-17.tar.bz2"
    $ArchiveName = "sherpa-onnx-streaming-zipformer-en-20M-2023-02-17.tar.bz2"
    $ExtractedFolderName = "sherpa-onnx-streaming-zipformer-en-20M-2023-02-17"
    $DeviceModelDir = "/data/user/0/com.surya.jarvis/files/stt_models/sherpa-zipformer-en-20m"

    $RequiredFiles = [ordered]@{
        "decoder-epoch-99-avg-1.int8.onnx" = "21e2a2acd961b3ac72f55be2f10f1a285e1b0b0ba010d7c0b6eab141411b163c"
        "encoder-epoch-99-avg-1.int8.onnx" = "3810755ce7c3ab26b42a8bcf39d191308fa27fb0f53358823ba46141d03b7eb3"
        "joiner-epoch-99-avg-1.int8.onnx"  = "e085d73b593cf9b0707f370dbd656d58327d3fe36d80d849202ef81df02cb01e"
        "tokens.txt"                       = "49e3c2646595fd907228b3c6787069658f67b17377c60aeb8619c4551b2316fb"
    }

    New-Item -ItemType Directory -Force -Path $CacheDir | Out-Null
    $ArchivePath = Join-Path $CacheDir $ArchiveName
    $ExtractRoot = Join-Path $CacheDir $ExtractedFolderName

    if (-not (Test-Path $ArchivePath)) {
        Write-Host "Downloading $ArchiveName..."
        Invoke-WebRequest -Uri $ModelUrl -OutFile $ArchivePath
    }

    $NeedsExtract = $false
    foreach ($file in $RequiredFiles.Keys) {
        $candidateModel = Join-Path (Join-Path $ExtractRoot "model") $file
        $candidateRoot = Join-Path $ExtractRoot $file
        if (-not (Test-Path $candidateModel) -and -not (Test-Path $candidateRoot)) {
            $NeedsExtract = $true
            break
        }
    }

    if ($NeedsExtract) {
        Write-Host "Extracting $ArchiveName to $CacheDir..."
        tar -xjf $ArchivePath -C $CacheDir 2>$null
        if ($LASTEXITCODE -ne 0) {
            python -c "import tarfile; tarfile.open(r'$ArchivePath', 'r:bz2').extractall(r'$CacheDir')"
            if ($LASTEXITCODE -ne 0) {
                throw "Archive extraction failed with exit code $LASTEXITCODE"
            }
        }
    }
    $SourceRoot = $ExtractRoot
}

Write-Host "Verifying SHA-256 checksums for $Model..."
$VerifiedLocalFiles = @()
foreach ($entry in $RequiredFiles.GetEnumerator()) {
    $file = $entry.Key
    $expectedHash = $entry.Value
    $localPath = Join-Path (Join-Path $SourceRoot "model") $file
    if (-not (Test-Path $localPath)) {
        $localPath = Join-Path $SourceRoot $file
    }
    if (-not (Test-Path $localPath)) {
        throw "Missing required model file: $file in $SourceRoot"
    }
    $actualHash = (Get-FileHash -Path $localPath -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actualHash -ne $expectedHash) {
        throw "SHA-256 mismatch for $file. Expected $expectedHash, got $actualHash"
    }
    Write-Host "  OK $file ($actualHash)"
    $VerifiedLocalFiles += $localPath
}

Write-Host "Checking ADB device..."
$prevPref = $ErrorActionPreference
$ErrorActionPreference = "Continue"
try {
    adb start-server | Out-Null
    $adbState = (adb get-state 2>&1 | Where-Object { $_ -notmatch '^\*' } | Out-String).Trim()
    if ($LASTEXITCODE -ne 0 -or $adbState -ne "device") {
        throw "No authorized ADB device connected (state='$adbState')."
    }

    Write-Host "Ensuring adb root (no /system changes)..."
    adb root | Out-Null
    Start-Sleep -Seconds 2

    $uidLine = (adb shell "dumpsys package com.surya.jarvis" | Select-String -Pattern "userId=\d+").Matches[0].Value
    if (-not $uidLine) {
        throw "Could not determine com.surya.jarvis userId from dumpsys."
    }
    $appUid = ($uidLine -split "=")[1].Trim()
    Write-Host "App UID: $appUid"

    adb shell "mkdir -p $DeviceModelDir"
    if ($LASTEXITCODE -ne 0) { throw "Failed to create $DeviceModelDir" }

    foreach ($localPath in $VerifiedLocalFiles) {
        $fileName = [System.IO.Path]::GetFileName($localPath)
        Write-Host "Pushing $fileName..."
        adb push $localPath "$DeviceModelDir/$fileName"
        if ($LASTEXITCODE -ne 0) { throw "Failed to push $fileName" }
    }

    adb shell "chown -R ${appUid}:${appUid} $DeviceModelDir && chmod 700 $DeviceModelDir && chmod 600 $DeviceModelDir/*"
    if ($LASTEXITCODE -ne 0) { throw "Failed to set ownership/permissions on $DeviceModelDir" }

    Write-Host "Done. Model verified and pushed to $DeviceModelDir"
    adb shell "ls -la $DeviceModelDir"
} finally {
    $ErrorActionPreference = $prevPref
}
