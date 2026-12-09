#!/usr/bin/env python3
"""
Pre-renders fixed Jarvis call-screening prompts as 16 kHz mono 16-bit PCM WAV assets
using the Gemini TTS API (same prebuilt voice roster as Gemini Live API).

Reads GEMINI_API_KEY from the environment only; never writes or prints the key.
Do NOT run until GEMINI_API_KEY is exported in your shell.
"""

import argparse
import base64
import http.client
import json
import os
import re
import ssl
import struct
import sys
import time
import urllib.error
import urllib.request
import wave
from pathlib import Path

DEFAULT_MODEL = "gemini-2.5-flash-preview-tts"
DEFAULT_VOICE = "Charon"  # Male default for English (matches KeystorePrefs.DEFAULT_VOICE_ENGLISH)
DEFAULT_TAMIL_VOICE = "Charon"  # Male default for Tamil & Tanglish
TARGET_SAMPLE_RATE = 16000
AI_STUDIO_URL_TEMPLATE = "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
VERTEX_EXPRESS_URL_TEMPLATE = "https://aiplatform.googleapis.com/v1beta1/publishers/google/models/{model}:generateContent"

# Owner name is intentionally omitted from cached WAV assets so Settings ownerName
# changes never leave stale bundled audio; subsequent live turns use prefs.ownerName.
PROMPTS = [
    # Default Screener (4 modes x 3 languages)
    ("greeting_default_en", "Hello, this is Jarvis, an AI assistant answering this call. May I ask who is calling and what it is regarding?"),
    ("greeting_default_ta", "வணக்கம், நான் ஜார்விஸ், ஒரு AI உதவியாளர் இந்த அழைப்பை ஏற்றுப் பேசுகிறேன். யார் பேசுகிறீர்கள், என்ன விஷயம் என்று சொல்ல முடியுமா?"),
    ("greeting_default_tanglish", "வணக்கம், நான் ஜார்விஸ், ஒரு AI அசிஸ்டன்ட் இந்த call-ஐ எடுத்துப் பேசுறேன். யாரு பேசுறீங்க, என்ன விஷயம்னு சொல்லுங்க?"),

    # Delivery / Courier
    ("greeting_delivery_en", "Hello, this is Jarvis, an AI assistant. Is this a delivery? Which app or company is it from?"),
    ("greeting_delivery_ta", "வணக்கம், நான் ஜார்விஸ், ஒரு AI உதவியாளர். இது டெலிவரி அழைப்பா? எந்த ஆப் அல்லது நிறுவனத்திலிருந்து வருகிறது?"),
    ("greeting_delivery_tanglish", "வணக்கம், நான் ஜார்விஸ், ஒரு AI அசிஸ்டன்ட். இது delivery call-ஆ? எந்த app இல்லைன்னா company-ல இருந்து?"),

    # In Meeting
    ("greeting_in_meeting_en", "Hello, this is Jarvis, an AI assistant answering this call. They are in a meeting right now. Please leave a short message and I will pass it on."),
    ("greeting_in_meeting_ta", "வணக்கம், நான் ஜார்விஸ், ஒரு AI உதவியாளர் இந்த அழைப்பை ஏற்றுப் பேசுகிறேன். அவர்கள் இப்போது மீட்டிங்கில் இருக்கிறார்கள். சுருக்கமாகத் தகவல் சொன்னால் நான் தெரிவிக்கிறேன்."),
    ("greeting_in_meeting_tanglish", "வணக்கம், நான் ஜார்விஸ், ஒரு AI அசிஸ்டன்ட் இந்த call-ஐ எடுத்துப் பேசுறேன். அவங்க இப்போ meeting-ல இருக்காங்க. Short-ஆ message சொல்லுங்க, நான் pass பண்ணிடுறேன்."),

    # Anti-Spam
    ("greeting_anti_spam_en", "Hello, this is Jarvis, an AI assistant screening this call. Please state your name and clear purpose in one sentence."),
    ("greeting_anti_spam_ta", "வணக்கம், நான் ஜார்விஸ், ஒரு AI உதவியாளர் இந்த அழைப்பைச் சரிபார்க்கிறேன். உங்கள் பெயரையும் காரணத்தையும் ஒரே வரியில் சொல்லுங்கள்."),
    ("greeting_anti_spam_tanglish", "வணக்கம், நான் ஜார்விஸ், ஒரு AI அசிஸ்டன்ட் இந்த call-ஐ screen பண்றேன். உங்க பேரும் காரணமும் ஒரே line-ல சொல்லுங்க."),

    # Scam Refusal (neutral wording, no mention of OTPs or PINs)
    ("scam_refusal_en", "I cannot help with this request, and I am ending this call now. Goodbye."),
    ("scam_refusal_ta", "இந்தக் கோரிக்கைக்கு என்னால் உதவ முடியாது. இந்த அழைப்பை இத்துடன் முடிக்கிறேன். வணக்கம்."),
    ("scam_refusal_tanglish", "இந்த request-க்கு என்னால் help பண்ண முடியாது. இந்த call-ஐ இப்போ end பண்றேன். Goodbye."),

    # Still-There Prompt
    ("still_there_en", "Are you still there? Please go ahead when you are ready."),
    ("still_there_ta", "நீங்கள் இன்னும் லைனில் இருக்கிறீர்களா? தயவுசெய்து பேசுங்கள்."),
    ("still_there_tanglish", "நீங்க இன்னும் line-ல இருக்கீங்களா? பேசுங்க, நான் கேக்குறேன்."),

    # Goodbye (after taking a message)
    ("goodbye_en", "Got it, thank you. I will pass that along right away. Goodbye."),
    ("goodbye_ta", "சரி, நன்றி. உடனே தகவல் தெரிவித்துவிடுகிறேன். வணக்கம்."),
    ("goodbye_tanglish", "சரி, thanks. நான் உடனே inform பண்ணிடுறேன். Goodbye."),

    # Plain Goodbye (when ending without a message)
    ("goodbye_plain_en", "Thank you for calling. Goodbye."),
    ("goodbye_plain_ta", "அழைத்ததற்கு நன்றி. வணக்கம்."),
    ("goodbye_plain_tanglish", "Call பண்ணதுக்கு thanks. Goodbye."),

    # Call Back Later (Engine Failure Fallback)
    ("call_back_later_en", "Sorry, I am having trouble right now. Please call back in a few minutes. Goodbye."),
    ("call_back_later_ta", "மன்னிக்கவும், இப்போது தொழில்நுட்பக் கோளாறு ஏற்பட்டுள்ளது. தயவுசெய்து சில நிமிடங்கள் கழித்து மீண்டும் அழைக்கவும். வணக்கம்."),
    ("call_back_later_tanglish", "Sorry, இப்போ எனக்கு network trouble-ஆ இருக்கு. கொஞ்சம் நிமிஷம் கழிச்சு திரும்பக் call பண்ணுங்க. Goodbye."),
]


def parse_sample_rate(mime_type: str, default: int = 24000) -> int:
    match = re.search(r"rate=(\d+)", mime_type or "")
    return int(match.group(1)) if match else default


def linear_resample_pcm16_mono(raw_bytes: bytes, in_rate: int, out_rate: int = TARGET_SAMPLE_RATE) -> bytes:
    sample_count = len(raw_bytes) // 2
    if sample_count == 0:
        return b""
    samples = struct.unpack(f"<{sample_count}h", raw_bytes[: sample_count * 2])
    if in_rate == out_rate or sample_count == 1:
        return struct.pack(f"<{sample_count}h", *samples)

    out_len = max(1, int(round(sample_count * out_rate / in_rate)))
    step = in_rate / out_rate
    out_samples = []
    for i in range(out_len):
        pos = i * step
        idx0 = min(int(pos), sample_count - 1)
        idx1 = min(idx0 + 1, sample_count - 1)
        frac = pos - idx0
        interp = int(round(samples[idx0] * (1.0 - frac) + samples[idx1] * frac))
        interp = max(-32768, min(32767, interp))
        out_samples.append(interp)
    return struct.pack(f"<{len(out_samples)}h", *out_samples)


def _parse_retry_delay_seconds(err_body: str, default_sec: float = 25.0) -> float:
    m = re.search(r'"retryDelay"\s*:\s*"(\d+(?:\.\d+)?)s"', err_body)
    if m:
        return float(m.group(1)) + 2.0
    m2 = re.search(r"retry in (\d+(?:\.\d+)?)s", err_body, re.IGNORECASE)
    if m2:
        return float(m2.group(1)) + 2.0
    return default_sec


def _candidate_urls(api_key: str, model: str) -> list[str]:
    ai_studio = AI_STUDIO_URL_TEMPLATE.format(model=model)
    vertex = VERTEX_EXPRESS_URL_TEMPLATE.format(model=model)
    if api_key.startswith("AQ."):
        return [vertex, ai_studio]
    return [ai_studio]


def synthesize_pcm16k(
    api_key: str,
    model: str,
    voice: str,
    text: str,
    label: str = "audio",
    max_retries: int = 5,
) -> bytes:
    payload = {
        "contents": [
            {
                "role": "user",
                "parts": [{"text": f"Read aloud verbatim in a natural, clear, concise male voice as Jarvis, returning audio only: {text}"}],
            }
        ],
        "generationConfig": {
            "responseModalities": ["AUDIO"],
            "speechConfig": {
                "voiceConfig": {
                    "prebuiltVoiceConfig": {
                        "voiceName": voice,
                    }
                }
            },
        },
    }
    body = json.dumps(payload).encode("utf-8")
    urls = _candidate_urls(api_key, model)

    resp_json = None
    last_err = None
    for url in urls:
        endpoint_rejected = False
        for attempt in range(1, max_retries + 1):
            req = urllib.request.Request(
                url,
                data=body,
                method="POST",
                headers={
                    "Content-Type": "application/json",
                    "x-goog-api-key": api_key,
                },
            )
            try:
                with urllib.request.urlopen(req, timeout=60) as resp:
                    resp_json = json.loads(resp.read().decode("utf-8"))
                break
            except urllib.error.HTTPError as e:
                err_body = e.read().decode("utf-8", errors="replace")
                is_daily_cap = "PerDay" in err_body or "GenerateRequestsPerDay" in err_body
                if (e.code == 429 or 500 <= e.code < 600) and not is_daily_cap and attempt < max_retries:
                    wait_sec = _parse_retry_delay_seconds(err_body) if e.code == 429 else 5.0
                    print(
                        f"  Transient HTTP {e.code} on {label}; waiting {wait_sec:.0f}s before retry {attempt}/{max_retries - 1}..."
                    )
                    time.sleep(wait_sec)
                    continue
                last_err = f"Gemini TTS HTTP {e.code} for {label} ({url}): {err_body}"
                if e.code in (400, 401, 403, 404) and len(urls) > 1:
                    endpoint_rejected = True
                    break
                raise RuntimeError(last_err) from None
            except (urllib.error.URLError, ssl.SSLError, http.client.HTTPException, TimeoutError, OSError) as e:
                if attempt < max_retries:
                    print(
                        f"  Transient network/TLS error on {label} ({type(e).__name__}); waiting 5s before retry {attempt}/{max_retries - 1}..."
                    )
                    time.sleep(5.0)
                    continue
                raise RuntimeError(f"Network/TLS error for {label}: {e}") from None
        if resp_json is not None:
            break
        if not endpoint_rejected:
            break

    if resp_json is None:
        raise RuntimeError(last_err or f"Failed to synthesize {label}")

    candidates = resp_json.get("candidates") or []
    parts = (candidates[0].get("content") or {}).get("parts") or [] if candidates else []
    inline = next((p.get("inlineData") for p in parts if p.get("inlineData")), None)
    if not inline or not inline.get("data"):
        if max_retries > 1:
            print(f"  Missing inlineData audio on {label}; retrying once...")
            time.sleep(2.0)
            return synthesize_pcm16k(api_key, model, voice, text, label=label, max_retries=max_retries - 1)
        raise RuntimeError(f"Missing inlineData audio in response for {label}")

    in_rate = parse_sample_rate(inline.get("mimeType", ""), default=24000)
    raw_pcm = base64.b64decode(inline["data"])
    return linear_resample_pcm16_mono(raw_pcm, in_rate, TARGET_SAMPLE_RATE)


def synthesize_wav(
    api_key: str,
    model: str,
    voice: str,
    text: str,
    out_path: Path,
    max_retries: int = 5,
) -> None:
    pcm16k = synthesize_pcm16k(
        api_key=api_key,
        model=model,
        voice=voice,
        text=text,
        label=out_path.name,
        max_retries=max_retries,
    )
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(out_path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(TARGET_SAMPLE_RATE)
        wf.writeframes(pcm16k)


def main() -> int:
    parser = argparse.ArgumentParser(description="Pre-render Jarvis fixed WAV assets via Gemini TTS.")
    parser.add_argument(
        "--voice",
        default=None,
        help=f"Voice for English (and all prompts if --tamil-voice is omitted; default EN: {DEFAULT_VOICE})",
    )
    parser.add_argument(
        "--tamil-voice",
        default=None,
        help=f"Optional separate voice for Tamil & Tanglish (defaults to --voice when --voice is set, else {DEFAULT_TAMIL_VOICE})",
    )
    parser.add_argument("--model", default=DEFAULT_MODEL, help=f"Gemini TTS model (default: {DEFAULT_MODEL})")
    parser.add_argument(
        "--out-dir",
        default=str(Path(__file__).resolve().parents[1] / "app" / "src" / "main" / "assets" / "greetings"),
        help="Output directory for 16 kHz mono WAVs",
    )
    parser.add_argument(
        "--only",
        default="",
        help="Comma-separated substring filter(s) to regenerate specific clip(s), e.g. greeting_default_en,greeting_default_tanglish",
    )
    parser.add_argument("--overwrite", action="store_true", help="Overwrite existing WAV files (off by default for full batch resume)")
    parser.add_argument("--delay", type=float, default=6.5, help="Seconds to pause between TTS requests (default: 6.5)")
    args = parser.parse_args()

    api_key = os.environ.get("GEMINI_API_KEY", "").strip()
    if not api_key:
        print("ERROR: GEMINI_API_KEY environment variable is not set.", file=sys.stderr)
        return 1

    en_voice = args.voice or DEFAULT_VOICE
    ta_tanglish_voice = args.tamil_voice or (args.voice if args.voice is not None else DEFAULT_TAMIL_VOICE)

    only_tokens = [tok.strip().removesuffix(".wav") for tok in args.only.split(",") if tok.strip()]
    all_names = {name for name, _ in PROMPTS}
    force_overwrite = args.overwrite or bool(only_tokens)
    out_dir = Path(args.out_dir)
    selected = [
        (name, text)
        for name, text in PROMPTS
        if not only_tokens or any((name == tok if tok in all_names else tok in name) for tok in only_tokens)
    ]
    print(
        f"Generating {len(selected)} WAV file(s) using model={args.model}, en_voice={en_voice}, ta_tanglish_voice={ta_tanglish_voice} -> {out_dir}"
    )
    for idx, (name, text) in enumerate(selected, start=1):
        out_path = out_dir / f"{name}.wav"
        clip_voice = ta_tanglish_voice if (name.endswith("_ta") or name.endswith("_tanglish")) else en_voice
        if not force_overwrite and out_path.exists() and out_path.stat().st_size > 1000:
            size_kb = out_path.stat().st_size / 1024.0
            print(f"[{idx}/{len(selected)}] Skipped existing {out_path.name} ({size_kb:.1f} KB)")
            continue
        synthesize_wav(api_key, args.model, clip_voice, text, out_path)
        size_kb = out_path.stat().st_size / 1024.0
        print(f"[{idx}/{len(selected)}] Wrote {out_path.name} [voice={clip_voice}] ({size_kb:.1f} KB, 16kHz mono PCM16)")
        if idx < len(selected) and args.delay > 0:
            time.sleep(args.delay)

    print("Done.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
