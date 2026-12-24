# Jarvis Call Assistant

Kotlin Android project for call screening on the Xiaomi Redmi 7A (`pine`) running LineageOS 20 / Android 13. The main app uses privileged telephony and audio permissions and is intended to be installed as a system app on that device. The remote companion runs on a second Android device.

## Current modules

| Module | Application ID | SDK range | Version |
|---|---|---|---|
| `app` | `com.surya.jarvis` | min 33, target 33 | `1.0-m4.4` (version code 41) |
| `remote` | `com.surya.jarvis.remote` | min 33, target 35 | `1.0-remote-m7` (version code 6) |
| `shared` | JVM library | Java/Kotlin 17 | Shared protocol and audio utilities |

The main app includes offline speech recognition, deterministic offline dialog and scam screening, optional Gemini Live support, call logs, and audio diagnostics. The remote app provides a companion brain service and UI. Device-specific behavior and limitations are recorded in `docs/`.

## Build

Use JDK 17 and an Android SDK with platform 35 installed. On Windows:

```powershell
./gradlew.bat :app:assembleDebug :remote:assembleDebug
```

Release builds require a local signing properties file at `$HOME/.android/jarvis-keystore.properties`, with `storeFile`, `storePassword`, `keyAlias`, and `keyPassword` entries. Keep the keystore and properties file out of Git.

```powershell
./gradlew.bat :app:assembleRelease :remote:assembleRelease
```

The app bundles the Sherpa-ONNX native library. Speech recognition model files are installed separately under the app's private `filesDir/stt_models/` directory; see `scripts/push_stt_model.ps1`.

## Install on the supported Redmi 7A setup

The main app installer modifies `/system` and requires a recovery backup first. Read the rollback steps below before running it.

```powershell
./scripts/install.ps1 -BackupConfirmed
```

Pass `-DisableVerityIfNeeded` only when `adb remount` requires it. The installer prints recovery removal and stock dialer rollback commands.

### Recovery

Create a full TWRP or Lineage Recovery backup before changing `/system`. To restore the stock dialer after a normal boot:

```powershell
adb shell "cmd role add-role-holder android.app.role.DIALER com.android.dialer"
```

If Android cannot boot, mount the system partition in recovery and remove Jarvis plus its permission XML files. Depending on the recovery mount layout, the paths are under `/system/...` or `/system_root/system/...`:

```text
/system/priv-app/Jarvis
/system/etc/permissions/privapp-permissions-jarvis.xml
/system/etc/default-permissions/default-permissions-jarvis.xml
```

## Device-specific audio note

On the tested `pine` / LineageOS 20 setup, uplink injection worked with `AudioAttributes.USAGE_MEDIA`, a preferred `TYPE_TELEPHONY` output, 16 kHz mono PCM16, and no low-latency performance mode. `USAGE_CALL_ASSISTANT` routed to a path that did not reach the caller. See [audio-path-findings.md](docs/audio-path-findings.md) for the recorded details. Re-test call behavior after ROM, device, or audio-stack changes.

## Diagnostics and data

Run `scripts/diagnostics.ps1` to collect device diagnostics. Output is written under the ignored `diagnostics/` directory. That directory can contain call logs and captured caller audio; review and remove those files when no longer needed, and do not commit them.

## Icon generation

The icon generator requires Pillow and an input image supplied by the user:

```powershell
python scripts/generate_launcher_icons.py --source "C:\path\to\icon.png"
```

It writes launcher resources into both Android app modules. Use `--project-root` when running it outside the repository.
