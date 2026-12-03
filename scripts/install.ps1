<#
.SYNOPSIS
    Installs Jarvis as a privileged system app on Redmi 7A (pine, LineageOS 13) and grants ROLE_DIALER.
.PARAMETER BackupConfirmed
    Required safety flag confirming a TWRP or Lineage Recovery backup has been taken before touching /system.
.PARAMETER ApkPath
    Path to the release APK (defaults to app\build\outputs\apk\release\app-release.apk).
.PARAMETER DisableVerityIfNeeded
    If set, runs 'adb disable-verity' and reboots ONLY if 'adb remount' is refused.
#>
param(
    [switch]$BackupConfirmed,
    [string]$ApkPath = "$PSScriptRoot\..\app\build\outputs\apk\release\app-release.apk",
    [switch]$DisableVerityIfNeeded
)

$ErrorActionPreference = "Stop"

if (-not $BackupConfirmed) {
    throw "Refusing to modify /system without -BackupConfirmed. Take a full TWRP/Lineage recovery backup first, then re-run with -BackupConfirmed."
}

$repoRoot = Resolve-Path (Join-Path $PSScriptRoot "..")
$privXml = Join-Path $repoRoot "privapp\privapp-permissions-jarvis.xml"
$defXml = Join-Path $repoRoot "privapp\default-permissions-jarvis.xml"

if (-not (Test-Path $ApkPath)) {
    throw "Release APK not found at: $ApkPath. Build with '.\gradlew.bat :app:assembleRelease' first."
}
if (-not (Test-Path $privXml)) { throw "Missing $privXml" }
if (-not (Test-Path $defXml)) { throw "Missing $defXml" }

function Wait-ForBootWithTimeout {
    param([int]$TimeoutSeconds = 300)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    Write-Host "Waiting for device (timeout ${TimeoutSeconds}s)..."
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        while ((Get-Date) -lt $deadline) {
            $state = (adb get-state 2>&1 | ForEach-Object { "$_" }) -join ""
            if ($state.Trim() -eq "device") {
                $boot = (adb shell "getprop sys.boot_completed" 2>&1 | ForEach-Object { "$_" }) -join ""
                if ($boot.Trim() -eq "1") {
                    Write-Host "Boot completed."
                    return
                }
            }
            Start-Sleep -Seconds 3
        }
    } finally {
        $ErrorActionPreference = $prevPref
    }
    throw "TIMEOUT: Phone did not finish booting within $TimeoutSeconds seconds. Stopping without touching /system."
}

Write-Host "=== UNDO COMMANDS (save before modifying /system) ==="
Write-Host "Booted revert to stock dialer:"
Write-Host "  adb shell `"cmd role add-role-holder android.app.role.DIALER com.android.dialer`""
Write-Host "Recovery removal if boot fails (mount /system or /system_root in TWRP/Lineage Recovery first):"
Write-Host "  adb shell `"rm -rf /system/priv-app/Jarvis /system/etc/permissions/privapp-permissions-jarvis.xml /system/etc/default-permissions/default-permissions-jarvis.xml`""
Write-Host "  # or if mounted at /system_root:"
Write-Host "  adb shell `"rm -rf /system_root/system/priv-app/Jarvis /system_root/system/etc/permissions/privapp-permissions-jarvis.xml /system_root/system/etc/default-permissions/default-permissions-jarvis.xml`""
Write-Host ""

Write-Host "=== 1. Switching adbd to root ==="
$ErrorActionPreference = "Continue"
adb root
Start-Sleep -Seconds 2

Write-Host "=== 2. Remounting system partitions ==="
$remountOutput = (adb remount 2>&1 | ForEach-Object { "$_" }) -join "`n"
$remountExit = $LASTEXITCODE
$ErrorActionPreference = "Stop"
Write-Host $remountOutput
if ($remountExit -ne 0 -or $remountOutput -match "dm-verity|read-only|refused|failed") {
    if ($DisableVerityIfNeeded) {
        Write-Warning "adb remount was refused; running adb disable-verity and rebooting..."
        $ErrorActionPreference = "Continue"
        adb disable-verity
        adb reboot
        $ErrorActionPreference = "Stop"
        Wait-ForBootWithTimeout -TimeoutSeconds 300
        Start-Sleep -Seconds 2
        $ErrorActionPreference = "Continue"
        adb root
        Start-Sleep -Seconds 2
        $remountRetry = (adb remount 2>&1 | ForEach-Object { "$_" }) -join "`n"
        $retryExit = $LASTEXITCODE
        $ErrorActionPreference = "Stop"
        Write-Host $remountRetry
        if ($retryExit -ne 0 -or $remountRetry -match "dm-verity|read-only|refused|failed") {
            throw "adb remount still failed after disable-verity."
        }
    } else {
        throw "adb remount refused. Re-run with -BackupConfirmed -DisableVerityIfNeeded if verity is enabled."
    }
}

Write-Host "=== 3. Pushing permission XMLs first, then APK ==="
$ErrorActionPreference = "Continue"
adb shell "mkdir -p /system/priv-app/Jarvis /system/etc/permissions /system/etc/default-permissions"
if ($LASTEXITCODE -ne 0) { throw "Failed creating /system directories" }
adb push $privXml /system/etc/permissions/privapp-permissions-jarvis.xml
if ($LASTEXITCODE -ne 0) { throw "Failed pushing privapp-permissions-jarvis.xml" }
adb push $defXml /system/etc/default-permissions/default-permissions-jarvis.xml
if ($LASTEXITCODE -ne 0) { throw "Failed pushing default-permissions-jarvis.xml" }
adb push $ApkPath /system/priv-app/Jarvis/Jarvis.apk
if ($LASTEXITCODE -ne 0) { throw "Failed pushing Jarvis.apk" }
$ErrorActionPreference = "Stop"

Write-Host "=== 4. Setting permissions ==="
adb shell "chmod 755 /system/priv-app/Jarvis && chmod 644 /system/priv-app/Jarvis/Jarvis.apk /system/etc/permissions/privapp-permissions-jarvis.xml /system/etc/default-permissions/default-permissions-jarvis.xml"

Write-Host "=== 5. Rebooting device before granting ROLE_DIALER ==="
adb reboot
Start-Sleep -Seconds 5
Wait-ForBootWithTimeout -TimeoutSeconds 300
Start-Sleep -Seconds 3

Write-Host "=== 6. Checking privapp boot logs ==="
$ErrorActionPreference = "Continue"
adb root | Out-Null
Start-Sleep -Seconds 2
adb shell "logcat -b all -d | grep -i privapp | grep -i -E 'jarvis|com\.surya\.jarvis'"

Write-Host "=== 7. Granting ROLE_DIALER to com.surya.jarvis ==="
adb shell "cmd role add-role-holder android.app.role.DIALER com.surya.jarvis"
adb shell "dumpsys role | grep -A4 'android.app.role.DIALER'"

Write-Host "=== 8. Verifying package path & privileged permission grants ==="
adb shell "pm path com.surya.jarvis"
adb shell "dumpsys package com.surya.jarvis | grep -E 'CAPTURE_AUDIO_OUTPUT|CALL_PRIVILEGED|MODIFY_PHONE_STATE|MODIFY_AUDIO_ROUTING'"
$ErrorActionPreference = "Stop"

Write-Host "`n=== Install complete ==="
