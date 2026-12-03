# Audio Path Findings — Redmi 7A (`pine`, LineageOS 13 / Android 13)

## Summary

Milestone 1 live cellular testing confirmed that **native two-way call audio capture and injection work** on this device and ROM when installed as a privileged system app in `/system/priv-app/Jarvis/` holding `ROLE_DIALER`.

## Privileged Permissions Required

- `android.permission.CAPTURE_AUDIO_OUTPUT`
- `android.permission.CALL_PRIVILEGED`
- `android.permission.MODIFY_PHONE_STATE`
- `android.permission.MODIFY_AUDIO_ROUTING` *(added after `AudioPolicyIntefaceImpl::validateUsage` denied `AudioTrack` creation without it)*

All four must match 1:1 between `AndroidManifest.xml` and `/system/etc/permissions/privapp-permissions-jarvis.xml`.

## Downlink Capture (Caller → Jarvis)

- **Audio source**: `MediaRecorder.AudioSource.VOICE_DOWNLINK` at `16000 Hz` mono PCM16 succeeds natively via the HAL `incall-rec-downlink` mixer path (`MultiMedia9 Mixer VOC_REC_DL`), capturing clear caller voice with strong 16-bit PCM signal peaks while local microphone mute is active.

## Uplink Injection (Jarvis → Caller)

- **Working configuration**: `AudioTrack` (`MODE_STREAM`, `16000 Hz` mono PCM16) built with:
  - `AudioAttributes.USAGE_MEDIA` (`AUDIO_STREAM_MUSIC`) and `AudioAttributes.CONTENT_TYPE_SPEECH`
  - **No** `PERFORMANCE_MODE_LOW_LATENCY`
  - `setPreferredDevice(...)` targeting the `AudioDeviceInfo.TYPE_TELEPHONY` output (`AUDIO_DEVICE_OUT_TELEPHONY_TX`)
- **Policy & HAL path selected**: `AudioPolicyManager::getOutputForAttrInt` assigns `AUDIO_OUTPUT_FLAG_INCALL_MUSIC` (routing to the `incall_music_uplink` mix port / `Incall_Music Audio Mixer MultiMedia2`), delivering clear tone and synthesized audio to the remote caller both with the phone microphone muted and unmuted.
- **Why `USAGE_CALL_ASSISTANT` failed on this ROM**: Using `USAGE_CALL_ASSISTANT` (`AUDIO_STREAM_CALL_ASSISTANT`) bypassed the `AUDIO_STREAM_MUSIC` `INCALL_MUSIC` policy branch. Although `getRoutedDevice()` reported `TYPE_TELEPHONY`, the HAL opened the generic `afe-proxy-playback` (`voice-tx`) use case instead of `incall_music_uplink`, and the remote caller heard silence.

## Telecom & Call-State Behavior

- **Mic mute timing**: `InCallService.setMuted(true)` called while the call is still `RINGING` can be overridden as Telecom transitions to `STATE_ACTIVE`; re-applying `setMuted(true)` upon reaching `Call.STATE_ACTIVE` keeps the local microphone muted reliably.
- **Safety guard**: `CallAudioPlayer` stops and releases its `AudioTrack` immediately on any call state transition away from `Call.STATE_ACTIVE` (or call removal) so playback can never leak to the loudspeaker after a call ends.
- **ROM TTS**: This LineageOS build has no offline `TextToSpeech` voice installed; fixed Milestone 2 audio prompts must be pre-rendered into WAV assets.
