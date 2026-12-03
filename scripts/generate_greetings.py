#!/usr/bin/env python3
"""
Pre-renders fixed Jarvis call-screening prompts as 16 kHz mono 16-bit PCM WAV assets
using the Gemini TTS API (same prebuilt voice roster as Gemini Live API).

Reads GEMINI_API_KEY from the environment only; never writes or prints the key.
Do NOT run until GEMINI_API_KEY is exported in your shell.
"""

import argparse
import base64
import json
import os
import re
import struct
import sys
import urllib.error
import urllib.request
import wave
from pathlib import Path

DEFAULT_MODEL = "gemini-2.5-flash-preview-tts"
DEFAULT_VOICE = "Charon"  # Matches KeystorePrefs.DEFAULT_VOICE_NAME for Gemini Live
TARGET_SAMPLE_RATE = 16000
API_URL_TEMPLATE = "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"

# Owner name is intentionally omitted from cached WAV assets so Settings ownerName
# changes never leave stale bundled audio; subsequent live turns use prefs.ownerName.
PROMPTS = [
    # Default Screener (4 modes x 3 languages)
    ("greeting_default_en", "Hello, this is Jarvis, the call assistant. The person you are calling cannot pick up right now. May I ask who is calling and why?"),
    ("greeting_default_ta", "வணக்கம், நான் ஜார்விஸ் பேசுகிறேன். நீங்க கூப்பிட்டவர் இப்போ பேச முடியாது. யார் பேசுறீங்க, என்ன விஷயம்னு சொல்லுங்க?"),
    ("greeting_default_tanglish", "Hello, naan Jarvis call assistant pesuren. Ippo call attend panna mudiyadhu. Yaaru pesuringa, enna vishayam nu sollunga?"),

    # Delivery / Courier
    ("greeting_delivery_en", "Hello, this is Jarvis. If this is a delivery or courier, please say whether it is at the gate or needs instructions."),
    ("greeting_delivery_ta", "வணக்கம், நான் ஜார்விஸ். டெலிவரி அல்லது கொரியர்னா, பார்சலை எங்க வைக்கணும்னு சொல்லுங்க."),
    ("greeting_delivery_tanglish", "Hello, naan Jarvis. Delivery or courier na gate kitta irukingala, illa enna pannanum nu sollunga."),

    # In Meeting
    ("greeting_in_meeting_en", "Hello, this is Jarvis. The person you are calling is in a meeting right now. Leave a short message and I will pass it on."),
    ("greeting_in_meeting_ta", "வணக்கம், நான் ஜார்விஸ். நீங்க கூப்பிட்டவர் இப்போ மீட்டிங்ல இருக்காங்க. சுருக்கமா மெசேஜ் சொல்லுங்க, நான் தெரிவிச்சிடுறேன்."),
    ("greeting_in_meeting_tanglish", "Hello, naan Jarvis. Ippo meeting la irukaanga. Short ah message sollunga, naan pass panniduren."),

    # Anti-Spam
    ("greeting_anti_spam_en", "Hello, this is Jarvis screening this call. Please state your name and clear purpose in one sentence."),
    ("greeting_anti_spam_ta", "வணக்கம், இந்த அழைப்பை ஜார்விஸ் சரிபார்க்குது. உங்க பெயரும் காரணமும் சுருக்கமா சொல்லுங்க."),
    ("greeting_anti_spam_tanglish", "Hello, Jarvis call screen pannudhu. Ungaloda peru matrum kaaranam ore line la sollunga."),

    # Scam Refusal
    ("scam_refusal_en", "I cannot share OTPs, PINs, or sensitive account details, and I am ending this call now. Goodbye."),
    ("scam_refusal_ta", "ஓடிபி, பின் அல்லது வங்கி தகவல்களை பகிர முடியாது. இந்த அழைப்பை இத்துடன் முடிக்கிறேன். வணக்கம்."),
    ("scam_refusal_tanglish", "OTP, PIN, illa sensitive details edhuvum share panna mudiyadhu. Indha call ah ippo cut pannuren. Goodbye."),

    # Still-There Prompt
    ("still_there_en", "Are you still there? Please go ahead when you are ready."),
    ("still_there_ta", "நீங்க லைன்ல இருக்கீங்களா? இருந்தா பேசுங்க."),
    ("still_there_tanglish", "Neenga line la irukingala? Pesunga, naan kekuren."),

    # Goodbye
    ("goodbye_en", "Got it, thank you. I will pass that along right away. Goodbye."),
    ("goodbye_ta", "சரி, நன்றி. உடனே தகவல் தெரிவிச்சிடுறேன். வணக்கம்."),
    ("goodbye_tanglish", "Seri, thanks. Naan udane inform panniduren. Goodbye."),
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


def synthesize_wav(api_key: str, model: str, voice: str, text: str, out_path: Path) -> None:
    url = API_URL_TEMPLATE.format(model=model)
    payload = {
        "contents": [
            {"parts": [{"text": f"Speak naturally, clearly, and concisely as Jarvis: {text}"}]}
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
    except urllib.error.HTTPError as e:
        err_body = e.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"Gemini TTS HTTP {e.code} for {out_path.name}: {err_body[:300]}") from None

    candidates = resp_json.get("candidates") or []
    parts = (candidates[0].get("content") or {}).get("parts") or [] if candidates else []
    inline = next((p.get("inlineData") for p in parts if p.get("inlineData")), None)
    if not inline or not inline.get("data"):
        raise RuntimeError(f"Missing inlineData audio in response for {out_path.name}")

    in_rate = parse_sample_rate(inline.get("mimeType", ""), default=24000)
    raw_pcm = base64.b64decode(inline["data"])
    pcm16k = linear_resample_pcm16_mono(raw_pcm, in_rate, TARGET_SAMPLE_RATE)

    out_path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(out_path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(TARGET_SAMPLE_RATE)
        wf.writeframes(pcm16k)


def main() -> int:
    parser = argparse.ArgumentParser(description="Pre-render Jarvis fixed WAV assets via Gemini TTS.")
    parser.add_argument("--voice", default=DEFAULT_VOICE, help=f"Prebuilt voice name (default: {DEFAULT_VOICE})")
    parser.add_argument("--model", default=DEFAULT_MODEL, help=f"Gemini TTS model (default: {DEFAULT_MODEL})")
    parser.add_argument(
        "--out-dir",
        default=str(Path(__file__).resolve().parents[1] / "app" / "src" / "main" / "assets" / "greetings"),
        help="Output directory for 16 kHz mono WAVs",
    )
    parser.add_argument("--only", default="", help="Optional substring filter to regenerate specific clip(s)")
    args = parser.parse_args()

    api_key = os.environ.get("GEMINI_API_KEY", "").strip()
    if not api_key:
        print("ERROR: GEMINI_API_KEY environment variable is not set.", file=sys.stderr)
        return 1

    out_dir = Path(args.out_dir)
    selected = [(name, text) for name, text in PROMPTS if not args.only or args.only in name]
    print(f"Generating {len(selected)} WAV file(s) using model={args.model}, voice={args.voice} -> {out_dir}")
    for idx, (name, text) in enumerate(selected, start=1):
        out_path = out_dir / f"{name}.wav"
        synthesize_wav(api_key, args.model, args.voice, text, out_path)
        size_kb = out_path.stat().st_size / 1024.0
        print(f"[{idx}/{len(selected)}] Wrote {out_path.name} ({size_kb:.1f} KB, 16kHz mono PCM16)")

    print("Done.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
