<#
.SYNOPSIS
    Captures logcat and audio-policy snapshots for live-call diagnosis.
.PARAMETER Device
    Optional adb device ID. If omitted, exactly one connected device is required.
.PARAMETER DurationSeconds
    Capture duration. Start this script before the call or app-launch reproduction.
#>
param(
    [string]$Device = "",
    [ValidateRange(1, 600)]
    [int]$DurationSeconds = 90,
    [string]$OutDir = $PSScriptRoot
)

$ErrorActionPreference = "Stop"
$logProc = $null
$logPath = Join-Path $OutDir "full_logcat.log"
$stderrPath = Join-Path $OutDir "logcat_stderr.log"

function Get-LogLineCount {
    if (-not (Test-Path -LiteralPath $logPath)) {
        return 0
    }

    $stream = [System.IO.File]::Open(
        $logPath,
        [System.IO.FileMode]::Open,
        [System.IO.FileAccess]::Read,
        [System.IO.FileShare]::ReadWrite
    )
    try {
        $buffer = New-Object byte[] 32768
        $lineCount = 0
        while (($bytesRead = $stream.Read($buffer, 0, $buffer.Length)) -gt 0) {
            for ($i = 0; $i -lt $bytesRead; $i++) {
                if ($buffer[$i] -eq 10) {
                    $lineCount++
                }
            }
        }
        return $lineCount
    } finally {
        $stream.Dispose()
    }
}

if (-not (Get-Command adb -ErrorAction SilentlyContinue)) {
    throw "adb was not found on PATH."
}

if ([string]::IsNullOrWhiteSpace($Device)) {
    $deviceOutput = @(& adb devices 2>&1)
    if ($LASTEXITCODE -ne 0) {
        throw "adb devices failed: $($deviceOutput -join ' ')"
    }
    $connectedDevices = @(
        $deviceOutput |
            ForEach-Object {
                if ("$_" -match '^(\S+)\s+device$') { $matches[1] }
            }
    )
    if ($connectedDevices.Count -ne 1) {
        throw "Expected exactly one connected adb device; found $($connectedDevices.Count). Connect the phone or pass -Device."
    }
    $Device = $connectedDevices[0]
}

$deviceState = @(& adb -s $Device get-state 2>&1)
if ($LASTEXITCODE -ne 0 -or ($deviceState -join "").Trim() -ne "device") {
    throw "The selected adb device is missing or not in device state."
}

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
Remove-Item -LiteralPath $logPath, $stderrPath -Force -ErrorAction SilentlyContinue

$clearOutput = @(& adb -s $Device logcat -b all -c 2>&1)
if ($LASTEXITCODE -ne 0) {
    throw "Failed to clear prior log buffers before capture: $($clearOutput -join ' ')"
}

$logProc = Start-Process -FilePath "adb" `
    -ArgumentList @("-s", $Device, "logcat", "-b", "all", "-v", "threadtime") `
    -RedirectStandardOutput $logPath `
    -RedirectStandardError $stderrPath `
    -NoNewWindow -PassThru

try {
    Start-Sleep -Seconds 1
    if ($logProc.HasExited) {
        $stderr = if (Test-Path -LiteralPath $stderrPath) {
            (Get-Content -LiteralPath $stderrPath -Raw).Trim()
        } else {
            "no adb error output"
        }
        throw "adb logcat exited before capture began: $stderr"
    }

    Write-Host "Logcat capture started. Begin the app launch or call reproduction now."
    $startedAt = Get-Date
    $nextReportSeconds = 10
    while (((Get-Date) - $startedAt).TotalSeconds -lt $DurationSeconds) {
        Start-Sleep -Seconds 1
        $elapsed = [int]((Get-Date) - $startedAt).TotalSeconds
        if ($elapsed -ge $nextReportSeconds) {
            Write-Host "Capture ${elapsed}s: log lines captured so far: $(Get-LogLineCount)"
            $nextReportSeconds += 10
        }

        if ($logProc.HasExited) {
            $stderr = if (Test-Path -LiteralPath $stderrPath) {
                (Get-Content -LiteralPath $stderrPath -Raw).Trim()
            } else {
                "no adb error output"
            }
            throw "adb logcat stopped during capture: $stderr"
        }

        if ($elapsed % 5 -eq 0) {
            $snapFile = Join-Path $OutDir ("audio_policy_{0:D3}s.txt" -f $elapsed)
            $policyOutput = @(& adb -s $Device shell "dumpsys media.audio_policy" 2>&1)
            if ($LASTEXITCODE -ne 0) {
                throw "Failed to capture audio policy at ${elapsed}s: $($policyOutput -join ' ')"
            }
            $policyOutput | Out-File -FilePath $snapFile -Encoding utf8
        }
    }
} finally {
    if ($logProc -and -not $logProc.HasExited) {
        Stop-Process -Id $logProc.Id -Force
        $logProc.WaitForExit()
    }
}

$finalLineCount = Get-LogLineCount
$jarvisLineCount = 0
if (Test-Path -LiteralPath $logPath) {
    $jarvisLineCount = @(
        Get-Content -LiteralPath $logPath -ReadCount 5000 |
            ForEach-Object { $_ } |
            Where-Object { $_ -match "Jarvis" }
    ).Count
}
Write-Host "log lines captured: $finalLineCount, Jarvis lines: $jarvisLineCount"

$audioOutput = @(& adb -s $Device shell "dumpsys audio" 2>&1)
if ($LASTEXITCODE -ne 0) {
    throw "Failed to capture final audio state: $($audioOutput -join ' ')"
}
$audioOutput | Out-File -FilePath (Join-Path $OutDir "dumpsys_audio_end.txt") -Encoding utf8

if ($finalLineCount -eq 0) {
    throw "Capture self-check failed: logcat file contains no lines."
}
if ($jarvisLineCount -eq 0) {
    throw "Capture self-check failed: no Jarvis log lines were captured."
}
Write-Host "Capture complete: $logPath"
