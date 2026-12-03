<#
.SYNOPSIS
    Read-only Phase 0 audio HAL, policy, and dialer diagnostics for Redmi 7A (pine).
.PARAMETER OutDir
    Directory where diagnostic output files will be saved.
#>
param(
    [string]$OutDir = "$PSScriptRoot\..\diagnostics\phase0_live"
)

$ErrorActionPreference = "Continue"
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

Write-Host "Checking adb root..."
adb root | Out-File "$OutDir\00_adb_root.txt" -Encoding utf8
Start-Sleep -Seconds 2

$queries = @(
    @{ File = "01_device.txt"; Cmd = "getprop ro.product.device" },
    @{ File = "02_sdk.txt"; Cmd = "getprop ro.build.version.sdk" },
    @{ File = "02b_dialer_role.txt"; Cmd = "dumpsys role | grep -A4 'android.app.role.DIALER'" },
    @{ File = "02c_dialer_pkg.txt"; Cmd = "pm list packages -f | grep -i dialer" },
    @{ File = "03_dumpsys_audio_policy_telephony.txt"; Cmd = "dumpsys media.audio_policy | grep -i -B2 -A4 telephony" },
    @{ File = "04_audio_policy_xml_telephony.txt"; Cmd = "grep -n -C6 -E 'incall_music|voice_tx|voice_rx|Telephony' /vendor/etc/audio_policy_configuration.xml" },
    @{ File = "05_pine_mixer_paths.txt"; Cmd = "grep -n -C4 -iE 'incall|voice|VOC_REC_DL|Incall_Music' /vendor/etc/pine_mixer_paths_sdm439_pm8953.xml" },
    @{ File = "06_dumpsys_audio.txt"; Cmd = "dumpsys audio | grep -iE 'mode|telephony'" },
    @{ File = "07_telecom_calls.txt"; Cmd = "dumpsys telecom | grep -E 'mCalls|Call#|STATE|state=|mForegroundCall'" },
    @{ File = "08_logcat_audio.txt"; Cmd = "logcat -d -s AudioFlinger AudioPolicyManager audio_hw_primary | tail -n 150" }
)

foreach ($q in $queries) {
    $outPath = Join-Path $OutDir $q.File
    Write-Host "Running: $($q.Cmd)"
    adb shell "$($q.Cmd)" | Out-File -FilePath $outPath -Encoding utf8
}

Write-Host "`nDone. Diagnostics saved to $OutDir"
Get-Content (Join-Path $OutDir "07_telecom_calls.txt")
Get-Content (Join-Path $OutDir "06_dumpsys_audio.txt") | Select-Object -First 20
