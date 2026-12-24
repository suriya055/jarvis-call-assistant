#!/usr/bin/env python3
"""
Pre-renders Jarvis's composable Charon voice bank as individual 16 kHz mono 16-bit PCM WAV files
(1 sentence = 1 .wav) plus manifest.json, using the same Gemini TTS Charon pipeline as
scripts/generate_greetings.py.

Usage:
  1) Set GEMINI_API_KEY in your shell (never commit or hardcode it):
       PowerShell: $env:GEMINI_API_KEY = "AIza..."
       Bash:       export GEMINI_API_KEY="AIza..."
  2) Generate all 29 core sentences -> ./charon_bank/:
       python scripts/generate_charon_sentences.py --out-dir charon_bank
  3) Push to POCO M8 5G:
       adb -s 4a518c09 push charon_bank/. /sdcard/Android/data/com.surya.jarvis.remote/files/tts_models/charon_bank/
  4) Add more sentences (unlimited "max sentence" mode):
       - Either append entries to SENTENCES below or pass --extra-sentences extra.json
         or --add s30_custom_en "en" "Please call again after five."
       - Re-run with default settings; existing valid WAVs are skipped automatically (resumable).
       - Concatenate multiple sentence IDs offline with zero API calls:
         python scripts/generate_charon_sentences.py --out-dir charon_bank --concat s01_intro_ta,s02_who_why_ta --concat-out intro_full_ta.wav

Reads GEMINI_API_KEY from the environment only; never writes or prints the key.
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
DEFAULT_VOICE = "Charon"
TARGET_SAMPLE_RATE = 16000
AI_STUDIO_URL_TEMPLATE = "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
VERTEX_EXPRESS_URL_TEMPLATE = "https://aiplatform.googleapis.com/v1beta1/publishers/google/models/{model}:generateContent"

# (id, lang, spoken_text, aliases)
SENTENCES = [
    # Tamil Spoken Sentences (Natural Tamil Unicode for fluent Charon pronunciation)
    (
        "s01_intro_ta",
        "ta",
        "ஹலோ, நான் ஜார்விஸ் பேசுறேன், ஏஐ அசிஸ்டன்ட்.",
        ["Hello, நான் Jarvis பேசுறேன், AI assistant."],
    ),
    (
        "s02_who_why_ta",
        "ta",
        "நீங்க யாரு, எதுக்கு கால் பண்றீங்க?",
        ["நீங்க யாரு, எதுக்கு call பண்ணீங்கன்னு சொல்றீங்களா?"],
    ),
    (
        "s03_busy_callback_ta",
        "ta",
        "சூர்யா இப்போ பிஸியா இருக்காரு, கொஞ்ச நேரத்துல கால் பண்ணுவாரு.",
        [],
    ),
    (
        "s04_amma_ta",
        "ta",
        "வணக்கம் அம்மா, சூர்யா இப்போ வேலைல இருக்காரு, ஃப்ரீ ஆனதும் உடனே கூப்பிடுவாரு.",
        [],
    ),
    (
        "s05_friend_ta",
        "ta",
        "சூர்யா இப்போ பிஸியா இருக்காரு, வாட்ஸ்அப்ல மெசேஜ் போடுங்க.",
        [],
    ),
    (
        "s06_relative_ta",
        "ta",
        "வணக்கம், சூர்யா இப்போ பிஸியா இருக்காரு, நீங்க கூப்பிட்டதா சொல்லிடுறேன்.",
        [],
    ),
    (
        "s07_junior_ta",
        "ta",
        "சூர்யா இப்போ பிஸியா இருக்காரு, உங்க டவுட் வாட்ஸ்அப்ல அனுப்புங்க.",
        [],
    ),
    (
        "s08_delivery_gate_ta",
        "ta",
        "பார்சலை செக்யூரிட்டி கிட்ட கேட்ல வச்சிடுங்க.",
        ["கேட்டில் வைத்துவிடுங்கள்", "செக்யூரிட்டியிடம் கொடுத்துவிடுங்கள்"],
    ),
    (
        "s09_delivery_coming_ta",
        "ta",
        "ரெண்டு நிமிஷத்துல சூர்யா கீழ வர்றாரு, கொஞ்சம் வெயிட் பண்ணுங்க.",
        ["இரண்டு நிமிடம் காத்திருங்கள்"],
    ),
    (
        "s10_scam_otp_ta",
        "ta",
        "போன்ல ஓடிபி அல்லது பேங்க் விவரம் எதுவும் ஷேர் பண்ண மாட்டோம்.",
        ["மன்னிக்கவும், இதை பகிர முடியாது"],
    ),
    (
        "s11_spam_decline_ta",
        "ta",
        "நன்றி, எங்களுக்கு இந்த ஆஃபர் எதுவும் வேண்டாம்.",
        ["இப்போது தேவையில்லை, நன்றி"],
    ),
    (
        "s12_repeat_ta",
        "ta",
        "சரியா கேட்கல, மறுபடியும் கொஞ்சம் தெளிவா சொல்லுங்க.",
        ["தெளிவாக என்ன விஷயம் சொல்லுங்கள்"],
    ),
    (
        "s13_message_noted_ta",
        "ta",
        "சரி, உங்க மெசேஜ் நோட் பண்ணிட்டேன், சூர்யா கிட்ட சொல்லிடுறேன்.",
        ["நான் அவர்களிடம் தெரிவிக்கிறேன்"],
    ),
    (
        "s14_wait_ta",
        "ta",
        "ஒரு நிமிஷம் லைன்ல இருங்க, சூர்யா கிட்ட செக் பண்றேன்.",
        [],
    ),
    (
        "s15_goodbye_ta",
        "ta",
        "நன்றி, கால் கட் பண்றேன். பை.",
        ["நன்றி."],
    ),
    # English Sentences (Matching Charon Voice)
    (
        "s16_intro_en",
        "en",
        "Hello, I am Jarvis, Surya's AI assistant.",
        ["Hello, this is Jarvis, an AI assistant answering this call."],
    ),
    (
        "s17_who_why_en",
        "en",
        "May I ask who is calling and what this is regarding?",
        ["Who is calling and what is this regarding?"],
    ),
    (
        "s18_busy_callback_en",
        "en",
        "Surya is busy right now. He will call you back shortly.",
        ["I will ask them to call you back"],
    ),
    (
        "s19_client_en",
        "en",
        "Surya is currently in a meeting. Please share your project details and he will get back to you.",
        ["They are in a meeting, leave a message"],
    ),
    (
        "s20_senior_en",
        "en",
        "Surya is unavailable right now. I will let him know you called right away.",
        [],
    ),
    (
        "s21_whatsapp_en",
        "en",
        "Please send the details on WhatsApp and Surya will respond soon.",
        ["Could you text the details instead?"],
    ),
    (
        "s22_delivery_gate_en",
        "en",
        "Please leave the parcel with security at the main gate.",
        ["Please leave it at the gate", "Please give it to security"],
    ),
    (
        "s23_delivery_coming_en",
        "en",
        "Surya is coming down in two minutes. Please wait at the gate.",
        ["Wait two minutes, coming"],
    ),
    (
        "s24_scam_otp_en",
        "en",
        "We never share OTPs or bank details over the phone. Goodbye.",
        ["Sorry, I cannot share that. Goodbye"],
    ),
    (
        "s25_spam_decline_en",
        "en",
        "Thank you, Surya is not interested in promotional offers. Goodbye.",
        ["Not interested, please remove my number"],
    ),
    (
        "s26_message_noted_en",
        "en",
        "Got it, I have noted your message and will inform Surya.",
        ["They are busy now, I can pass a message"],
    ),
    (
        "s27_repeat_en",
        "en",
        "I didn't catch that clearly. Could you please say it again?",
        ["Please state your exact purpose"],
    ),
    (
        "s28_wait_en",
        "en",
        "Please hold on for a moment while I check with Surya.",
        [],
    ),
    (
        "s29_goodbye_en",
        "en",
        "Thank you for calling. Goodbye.",
        ["Thank you, goodbye"],
    ),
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
    lang: str,
    label: str = "audio",
    max_retries: int = 5,
) -> bytes:
    style_hint = (
        "Read aloud verbatim in natural, fluent spoken Chennai Tamil (clear male voice as Jarvis), returning audio only"
        if lang.lower().startswith("ta")
        else "Read aloud verbatim in a natural, calm, crisp male voice as Jarvis, returning audio only"
    )
    payload = {
        "contents": [
            {
                "role": "user",
                "parts": [{"text": f"{style_hint}: {text}"}],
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
            return synthesize_pcm16k(api_key, model, voice, text, lang, label=label, max_retries=max_retries - 1)
        raise RuntimeError(f"Missing inlineData audio in response for {label}")

    in_rate = parse_sample_rate(inline.get("mimeType", ""), default=24000)
    raw_pcm = base64.b64decode(inline["data"])
    return linear_resample_pcm16_mono(raw_pcm, in_rate, TARGET_SAMPLE_RATE)


def write_pcm16k_wav(pcm16k: bytes, out_path: Path) -> None:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(out_path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(TARGET_SAMPLE_RATE)
        wf.writeframes(pcm16k)


def read_wav_duration_ms(wav_path: Path) -> tuple[int, int]:
    if not wav_path.is_file():
        return (0, 0)
    with wave.open(str(wav_path), "rb") as wf:
        frames = wf.getnframes()
        rate = wf.getframerate() or TARGET_SAMPLE_RATE
        dur_ms = int(round((frames * 1000.0) / rate))
    return (dur_ms, wav_path.stat().st_size)


def concat_wavs(out_dir: Path, ids: list[str], out_file: Path, gap_ms: int = 150) -> None:
    silence = b"\x00" * (max(0, gap_ms) * (TARGET_SAMPLE_RATE // 1000) * 2)
    chunks: list[bytes] = []
    for idx, sid in enumerate(ids):
        wav_path = out_dir / f"{sid.removesuffix('.wav')}.wav"
        if not wav_path.is_file():
            raise FileNotFoundError(f"Missing sentence WAV: {wav_path}")
        with wave.open(str(wav_path), "rb") as wf:
            if wf.getnchannels() != 1 or wf.getsampwidth() != 2 or wf.getframerate() != TARGET_SAMPLE_RATE:
                raise ValueError(f"{wav_path.name} is not 16kHz mono PCM16")
            if idx > 0 and silence:
                chunks.append(silence)
            chunks.append(wf.readframes(wf.getnframes()))
    merged = b"".join(chunks)
    write_pcm16k_wav(merged, out_file)
    dur_ms = len(merged) // 32
    print(f"Concatenated {len(ids)} sentences -> {out_file} ({dur_ms} ms, {len(merged) + 44} B)")


def load_extra_sentences(extra_path: str | None, add_args: list[list[str]] | None) -> list[tuple[str, str, str, list[str]]]:
    extras: list[tuple[str, str, str, list[str]]] = []
    if extra_path:
        raw = json.loads(Path(extra_path).read_text(encoding="utf-8"))
        items = raw.get("sentences", raw) if isinstance(raw, dict) else raw
        for item in items:
            if isinstance(item, dict):
                extras.append(
                    (
                        str(item["id"]).removesuffix(".wav"),
                        str(item.get("lang", "en")),
                        str(item["text"]),
                        [str(a) for a in item.get("aliases", [])],
                    )
                )
            elif isinstance(item, (list, tuple)) and len(item) >= 3:
                aliases = [str(a) for a in item[3]] if len(item) >= 4 else []
                extras.append((str(item[0]).removesuffix(".wav"), str(item[1]), str(item[2]), aliases))
    if add_args:
        for sid, lang, text in add_args:
            extras.append((sid.removesuffix(".wav"), lang, text, []))
    return extras


def write_manifest(out_dir: Path, model: str, voice: str, all_entries: list[tuple[str, str, str, list[str]]]) -> Path:
    records = []
    for sid, lang, text, aliases in all_entries:
        wav_name = f"{sid}.wav"
        wav_path = out_dir / wav_name
        dur_ms, size_bytes = read_wav_duration_ms(wav_path)
        records.append(
            {
                "id": sid,
                "lang": lang,
                "text": text,
                "aliases": aliases,
                "wavFile": wav_name,
                "durationMs": dur_ms,
                "bytes": size_bytes,
            }
        )
    manifest_path = out_dir / "manifest.json"
    manifest = {
        "voice": voice,
        "model": model,
        "sampleRateHz": TARGET_SAMPLE_RATE,
        "channels": 1,
        "sampleWidthBytes": 2,
        "sentenceGapMs": 150,
        "sentenceCount": len(records),
        "sentences": records,
    }
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return manifest_path


def main() -> int:
    parser = argparse.ArgumentParser(description="Pre-render individual Charon 16kHz sentence WAVs + manifest.json.")
    parser.add_argument("--voice", default=DEFAULT_VOICE, help=f"Gemini TTS voice (default: {DEFAULT_VOICE})")
    parser.add_argument("--model", default=DEFAULT_MODEL, help=f"Gemini TTS model (default: {DEFAULT_MODEL})")
    parser.add_argument(
        "--out-dir",
        default=str(Path(__file__).resolve().parent / "charon_bank"),
        help="Output folder for sXX_*.wav files and manifest.json",
    )
    parser.add_argument("--only", default="", help="Comma-separated sentence IDs or substrings to generate")
    parser.add_argument("--extra-sentences", default="", help="Optional JSON file with additional sentence entries")
    parser.add_argument(
        "--add",
        nargs=3,
        action="append",
        metavar=("ID", "LANG", "TEXT"),
        help="Add an extra sentence inline (repeatable), e.g. --add s30_busy_en en \"Call back at 6 PM.\"",
    )
    parser.add_argument("--overwrite", action="store_true", help="Regenerate even if WAV already exists")
    parser.add_argument("--delay", type=float, default=6.5, help="Pause between Gemini TTS calls (default: 6.5s)")
    parser.add_argument("--concat", default="", help="Offline mode: comma-separated sentence IDs to stitch into one WAV")
    parser.add_argument("--concat-out", default="", help="Output WAV path for --concat")
    parser.add_argument("--gap-ms", type=int, default=150, help="Silence gap in ms for --concat (default: 150)")
    args = parser.parse_args()

    out_dir = Path(args.out_dir)

    if args.concat:
        ids = [tok.strip() for tok in args.concat.split(",") if tok.strip()]
        out_wav = Path(args.concat_out) if args.concat_out else out_dir / "combined_charon.wav"
        concat_wavs(out_dir, ids, out_wav, gap_ms=args.gap_ms)
        return 0

    api_key = os.environ.get("GEMINI_API_KEY", "").strip()
    if not api_key:
        print("ERROR: GEMINI_API_KEY environment variable is not set.", file=sys.stderr)
        return 1

    all_entries = list(SENTENCES) + load_extra_sentences(args.extra_sentences or None, args.add)
    # Deduplicate by ID (later overrides earlier)
    dedup: dict[str, tuple[str, str, str, list[str]]] = {}
    for entry in all_entries:
        dedup[entry[0]] = entry
    merged_entries = list(dedup.values())

    only_tokens = [tok.strip().removesuffix(".wav") for tok in args.only.split(",") if tok.strip()]
    all_ids = {sid for sid, _, _, _ in merged_entries}
    force_overwrite = args.overwrite or bool(only_tokens)
    selected = [
        e
        for e in merged_entries
        if not only_tokens or any((e[0] == tok if tok in all_ids else tok in e[0]) for tok in only_tokens)
    ]

    print(
        f"Generating {len(selected)} Charon sentence WAV(s) "
        f"[voice={args.voice}, model={args.model}] -> {out_dir}"
    )
    for idx, (sid, lang, text, _aliases) in enumerate(selected, start=1):
        out_path = out_dir / f"{sid}.wav"
        if not force_overwrite and out_path.exists() and out_path.stat().st_size > 1000:
            size_kb = out_path.stat().st_size / 1024.0
            print(f"[{idx}/{len(selected)}] Skipped existing {out_path.name} ({size_kb:.1f} KB)")
            continue
        pcm16k = synthesize_pcm16k(
            api_key=api_key,
            model=args.model,
            voice=args.voice,
            text=text,
            lang=lang,
            label=sid,
        )
        write_pcm16k_wav(pcm16k, out_path)
        size_kb = out_path.stat().st_size / 1024.0
        dur_ms = len(pcm16k) // 32
        print(f"[{idx}/{len(selected)}] Wrote {out_path.name} ({dur_ms} ms, {size_kb:.1f} KB, 16kHz mono PCM16)")
        if idx < len(selected) and args.delay > 0:
            time.sleep(args.delay)

    manifest_path = write_manifest(out_dir, args.model, args.voice, merged_entries)
    print(f"Wrote {manifest_path} ({len(merged_entries)} entries).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
