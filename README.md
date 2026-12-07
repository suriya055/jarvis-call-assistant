# Jarvis: AI Call Screener for Redmi 7A (`pine`)

Standalone Kotlin Android app (`com.surya.jarvis`) targeting **Xiaomi Redmi 7A (`pine`, `arm64-v8a`)** on **LineageOS Android 13 (API 33, `userdebug`)** with 1.87 GB RAM.

> **Current Status**: **Milestone 1 PASS** (T4 mic isolation), **Milestone 2 PASS** (offline-first Sherpa-ONNX `int8` STT + intent/slot dialog + optional Gemini Live cloud fallback), **Milestone 3 UI/logs implemented**, DayNight themes + Jarvis launcher icon. Version 25 (`1.0-m3.4`).

### Take Over behavior

Take Over is final for the current call: Jarvis releases its screening audio, capture, and Gemini session, unmutes the phone, and does not allow screening to restart until a new call. A reported Take Over → Screen sequence left the Redmi silent while the caller heard stuck Jarvis audio; the one-screening-per-call guard is intended to prevent that sequence and still needs an on-device retest.

### Milestone 1 Injection Finding (`pine` / LineageOS 13)
- **Working call-injection track**: `AudioAttributes.USAGE_MEDIA` (`AUDIO_STREAM_MUSIC`) + `setPreferredDevice(AudioDeviceInfo.TYPE_TELEPHONY)`, `16000 Hz` mono PCM16, **without** `PERFORMANCE_MODE_LOW_LATENCY`. This selects `AUDIO_OUTPUT_FLAG_INCALL_MUSIC` (**Port ID 12** / `incall_music_uplink`) and reaches the remote caller clearly with mic muted and unmuted.
- **Note**: `USAGE_CALL_ASSISTANT` does **not** inject into the cellular uplink on this ROM (AudioPolicyManager routes it to Port 9 `afe-proxy-playback` / `voice-tx`, and the caller hears nothing).

---

## Safety & Recovery

1. **Always create a full TWRP or Lineage Recovery backup before modifying `/system`.**
2. **Stock Dialer Verified on `pine`**:
   - Package: `com.android.dialer`
   - APK path: `/product/priv-app/Dialer/Dialer.apk`
3. **Revert to Stock Dialer (normal booted Android)**:
   ```powershell
   adb shell "cmd role add-role-holder android.app.role.DIALER com.android.dialer"
   ```
4. **Recovery Removal if Boot Fails (Privapp Mismatch / Bootloop)**:
   - Boot into **TWRP** or **Lineage Recovery**.
   - **Mount `/system` first** in recovery (on system-as-root builds, mount `/system_root` — the partition may not be mounted automatically).
   - Delete Jarvis and its permission XMLs, then reboot:
     ```powershell
     # If mounted at /system:
     adb shell "rm -rf /system/priv-app/Jarvis /system/etc/permissions/privapp-permissions-jarvis.xml /system/etc/default-permissions/default-permissions-jarvis.xml"

     # If mounted at /system_root (system-as-root):
     adb shell "rm -rf /system_root/system/priv-app/Jarvis /system_root/system/etc/permissions/privapp-permissions-jarvis.xml /system_root/system/etc/default-permissions/default-permissions-jarvis.xml"
     ```

---

## Phase 0 Diagnostics (Read-Only)

Run during an active live call from PowerShell:
```powershell
.\scripts\diagnostics.ps1
```
Outputs are saved under `diagnostics\phase0_live\`.

---

## Build & Install (Milestone 1)

1. Build release APK (R8 enabled, `arm64-v8a` only):
   ```powershell
   $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
   .\gradlew.bat assembleRelease
   ```
   Accepted release APK size (`app\build\outputs\apk\release\app-release.apk`) is **~17.2 MB** (`arm64-v8a` only, bundling `sherpa-onnx-static-2.0.3.aar`, adaptive launcher icons, and 27 WAVs; the previous 10 MB limit is retired, while the 43.6 MB STT model stays outside the APK in `filesDir/stt_models/`).

2. Push to `/system/priv-app/Jarvis/` and grant `ROLE_DIALER` (requires `-BackupConfirmed` after taking your recovery backup):
   ```powershell
   .\scripts\install.ps1 -BackupConfirmed
   ```
   *(Pass `-DisableVerityIfNeeded` if `adb remount` is refused.)*

3. Verify no privileged permission denials in boot logcat:
   ```powershell
   adb shell "logcat -b all -d | grep -i privapp"
   ```

---

## Milestone 1 Acceptance Tests (Live 2-Phone Call)

Place a call from a second phone (unknown/unsaved number) to the Redmi 7A:

- **T1 (Auto-Answer & Hang Up)**: Wait ~4 seconds (configurable in **M1 Config**). Verify Jarvis answers automatically and **Hang Up** disconnects cleanly.
- **T2 (Caller Capture)**: During an active call, open **Audio Lab** (from `CallActivity` -> *Open Audio Lab*) and tap **Capture 10s WAV** while the caller speaks.
  - Expected: RMS meter peaks in the thousands (16-bit PCM), no 3 s silence watchdog error, and **Play Dump Locally** (or `adb pull /data/user/0/com.surya.jarvis/files/audio_lab_capture.wav`) sounds clearly like the caller.
- **T3 (Uplink Injection)**: Tap **Play 1kHz + TTS** in **Audio Lab**.
  - Expected: Friend on the second phone hears the 1 kHz tone followed by the TTS sample clearly; readout shows `getRoutedDevice(): ... type=TELEPHONY(...)`.
- **T4 (Mic Isolation) — PASS**: While screening is active, room noise near the Redmi 7A was not audible to the other caller (`setMuted(true)`).
- **T5 (Take Over)**: Tap **Take Over**.
  - Expected: Audio Lab playback stops immediately, mic unmutes, and normal two-way earpiece audio is restored within 1 second. Screening cannot be restarted for that same call.
- **Memory Check**:
  ```powershell
  adb shell "dumpsys meminfo com.surya.jarvis"
  ```
  Verify Total PSS stays **< 100 MB**.
