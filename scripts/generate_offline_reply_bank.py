#!/usr/bin/env python3
"""
Pre-renders Jarvis's offline reply bank from docs/offline-reply-bank.md into
app/src/main/assets/offline/ as normalized 16 kHz mono 16-bit PCM WAV files plus manifest.json.

DO NOT RUN WITHOUT OWNER APPROVAL:
- Hold execution until the owner explicitly approves Tanglish prompt texts and selects one voice.
- Reads GEMINI_API_KEY from the environment only; requires --approved to invoke Gemini TTS.

Audio pipeline per clip:
1. Gemini TTS synthesis -> 16 kHz mono PCM16 (via generate_greetings.synthesize_pcm16k)
2. Leading/trailing silence trim at -45.0 dBFS with 25 ms margin and 15 ms edge fades
3. Loudness normalization to -20.0 dBFS RMS (active speech) with -1.0 dBFS peak ceiling
4. Manifest generation (manifest.json) mapping filename -> language, category, text, metrics, sha256
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import struct
import sys
import time
import wave
from dataclasses import dataclass
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import generate_greetings  # noqa: E402

DEFAULT_SPEC_PATH = REPO_ROOT / "docs" / "offline-reply-bank.md"
DEFAULT_OUT_DIR = REPO_ROOT / "app" / "src" / "main" / "assets" / "offline"
DEFAULT_VOICE = "Charon"
DEFAULT_MODEL = generate_greetings.DEFAULT_MODEL
TARGET_SAMPLE_RATE = 16000
TARGET_RMS_DBFS = -20.0
PEAK_CEILING_DBFS = -1.0
SILENCE_TRIM_THRESHOLD_DBFS = -45.0
SILENCE_MARGIN_MS = 25
EDGE_FADE_MS = 15
MAX_SCALE_DB = 24.0


@dataclass(frozen=True)
class ClipSpec:
    clip_id: str
    filename: str
    language: str
    category: str
    text: str


def _clean_md_cell(cell: str) -> str:
    text = cell.strip()
    if text.startswith("*") and text.endswith("*") and len(text) >= 2:
        text = text[1:-1].strip()
    if text.startswith('"') and text.endswith('"') and len(text) >= 2:
        text = text[1:-1].strip()
    if text.startswith("`") and text.endswith("`") and len(text) >= 2:
        text = text[1:-1].strip()
    return text


def parse_reply_bank_markdown(spec_path: Path, include_existing: bool = False) -> list[ClipSpec]:
    content = spec_path.read_text(encoding="utf-8")
    clips: list[ClipSpec] = []
    seen_ids: set[str] = set()

    # Section 2 table: | `please_repeat_en` | English-IN | *"..."* |
    sec2_pattern = re.compile(
        r"^\|\s*`(?P<id>[a-z0-9_]+)`\s*\|\s*(?P<lang>[^|]+?)\s*\|\s*(?P<text>.+?)\s*\|$",
        re.MULTILINE,
    )
    for m in sec2_pattern.finditer(content):
        clip_id = m.group("id").strip()
        if clip_id == "beep_tone":
            continue
        lang_raw = m.group("lang").strip()
        lang_norm = "tanglish" if "tanglish" in lang_raw.lower() else "en-IN"
        text = _clean_md_cell(m.group("text"))
        if clip_id not in seen_ids and text:
            seen_ids.add(clip_id)
            clips.append(
                ClipSpec(
                    clip_id=clip_id,
                    filename=f"{clip_id}.wav",
                    language=lang_norm,
                    category="core_prompt",
                    text=text,
                )
            )

    # Section 3 table: | **Swiggy** | `delivery_swiggy` | *"EN..."* | *"Tanglish..."* |
    sec3_pattern = re.compile(
        r"^\|\s*\*\*[^|]+\*\*\s*\|\s*`(?P<slug>delivery_[a-z0-9_]+)`\s*\|\s*(?P<en>.+?)\s*\|\s*(?P<tg>.+?)\s*\|$",
        re.MULTILINE,
    )
    for m in sec3_pattern.finditer(content):
        slug = m.group("slug").strip()
        en_text = _clean_md_cell(m.group("en"))
        tg_text = _clean_md_cell(m.group("tg"))
        for suffix, lang_norm, text in (("_en", "en-IN", en_text), ("_tanglish", "tanglish", tg_text)):
            clip_id = f"{slug}{suffix}"
            if clip_id not in seen_ids and text:
                seen_ids.add(clip_id)
                clips.append(
                    ClipSpec(
                        clip_id=clip_id,
                        filename=f"{clip_id}.wav",
                        language=lang_norm,
                        category="delivery_brand",
                        text=text,
                    )
                )

    if include_existing:
        for name, text in generate_greetings.PROMPTS:
            if name.endswith("_ta") or name in seen_ids:
                continue
            lang_norm = "tanglish" if name.endswith("_tanglish") else "en-IN"
            seen_ids.add(name)
            clips.append(
                ClipSpec(
                    clip_id=name,
                    filename=f"{name}.wav",
                    language=lang_norm,
                    category="existing_prompt",
                    text=text,
                )
            )

    return clips


def _unpack_pcm16(raw_pcm: bytes) -> list[int]:
    count = len(raw_pcm) // 2
    if count == 0:
        return []
    return list(struct.unpack(f"<{count}h", raw_pcm[: count * 2]))


def _pack_pcm16(samples: list[int]) -> bytes:
    if not samples:
        return b""
    clamped = [max(-32768, min(32767, int(round(s)))) for s in samples]
    return struct.pack(f"<{len(clamped)}h", *clamped)


def measure_rms_dbfs(samples: list[int]) -> float:
    if not samples:
        return -120.0
    mean_sq = sum(float(s) * float(s) for s in samples) / len(samples)
    if mean_sq <= 0.0:
        return -120.0
    rms = math.sqrt(mean_sq)
    return 20.0 * math.log10(rms / 32767.0)


def measure_peak_dbfs(samples: list[int]) -> float:
    if not samples:
        return -120.0
    peak = max(abs(s) for s in samples)
    if peak <= 0:
        return -120.0
    return 20.0 * math.log10(peak / 32767.0)


def trim_silence(
    samples: list[int],
    sample_rate: int = TARGET_SAMPLE_RATE,
    threshold_dbfs: float = SILENCE_TRIM_THRESHOLD_DBFS,
    margin_ms: int = SILENCE_MARGIN_MS,
    fade_ms: int = EDGE_FADE_MS,
) -> list[int]:
    if not samples:
        return []
    threshold_amp = int(round(32767.0 * (10.0 ** (threshold_dbfs / 20.0))))
    first_idx = next((i for i, s in enumerate(samples) if abs(s) >= threshold_amp), None)
    if first_idx is None:
        return samples
    last_idx = next((i for i in range(len(samples) - 1, -1, -1) if abs(samples[i]) >= threshold_amp), first_idx)

    margin = int(round(sample_rate * margin_ms / 1000.0))
    start = max(0, first_idx - margin)
    end = min(len(samples), last_idx + margin + 1)
    trimmed = list(samples[start:end])

    fade_samples = min(int(round(sample_rate * fade_ms / 1000.0)), len(trimmed) // 2)
    for i in range(fade_samples):
        gain = float(i + 1) / float(fade_samples)
        trimmed[i] = int(round(trimmed[i] * gain))
        trimmed[-(i + 1)] = int(round(trimmed[-(i + 1)] * gain))
    return trimmed


def normalize_rms_dbfs(
    samples: list[int],
    target_rms_dbfs: float = TARGET_RMS_DBFS,
    peak_ceiling_dbfs: float = PEAK_CEILING_DBFS,
    max_gain_db: float = MAX_SCALE_DB,
) -> list[int]:
    if not samples:
        return []
    current_rms_db = measure_rms_dbfs(samples)
    if current_rms_db <= -110.0:
        return samples

    needed_gain_db = min(max_gain_db, target_rms_dbfs - current_rms_db)
    gain = 10.0 ** (needed_gain_db / 20.0)
    ceiling_amp = 32767.0 * (10.0 ** (peak_ceiling_dbfs / 20.0))

    peak_after = max(abs(s) for s in samples) * gain
    if peak_after > ceiling_amp and peak_after > 0.0:
        # Cap linear gain cleanly if peak ceiling would otherwise clip, preventing harmonic distortion.
        gain *= ceiling_amp / peak_after

    return [max(-32768, min(32767, int(round(s * gain)))) for s in samples]


def process_pcm16k(raw_pcm16k: bytes) -> tuple[bytes, dict]:
    samples = _unpack_pcm16(raw_pcm16k)
    trimmed = trim_silence(samples)
    normalized = normalize_rms_dbfs(trimmed)
    out_pcm = _pack_pcm16(normalized)
    metrics = {
        "durationMs": int(round(len(normalized) * 1000.0 / TARGET_SAMPLE_RATE)),
        "rmsDbfs": round(measure_rms_dbfs(normalized), 2),
        "peakDbfs": round(measure_peak_dbfs(normalized), 2),
    }
    return out_pcm, metrics


def write_wav_16k(out_path: Path, pcm16k: bytes) -> tuple[int, str]:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(out_path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(TARGET_SAMPLE_RATE)
        wf.writeframes(pcm16k)
    wav_bytes = out_path.read_bytes()
    return len(wav_bytes), hashlib.sha256(wav_bytes).hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Generate Jarvis offline reply bank (16 kHz mono WAV + manifest) from docs/offline-reply-bank.md."
    )
    parser.add_argument("--spec", default=str(DEFAULT_SPEC_PATH), help="Path to docs/offline-reply-bank.md")
    parser.add_argument("--out-dir", default=str(DEFAULT_OUT_DIR), help="Target directory for WAVs + manifest.json")
    parser.add_argument("--voice", default=DEFAULT_VOICE, help=f"Single unified Gemini TTS voice (default: {DEFAULT_VOICE})")
    parser.add_argument("--model", default=DEFAULT_MODEL, help=f"Gemini TTS model (default: {DEFAULT_MODEL})")
    parser.add_argument(
        "--include-existing",
        action="store_true",
        help="Also include existing EN+Tanglish greeting/goodbye/scam prompts for single-voice consistency",
    )
    parser.add_argument("--only", default="", help="Optional comma-separated substring filter(s)")
    parser.add_argument("--overwrite", action="store_true", help="Overwrite existing WAV files")
    parser.add_argument("--delay", type=float, default=6.5, help="Pause between API requests in seconds (default: 6.5)")
    parser.add_argument("--dry-run", action="store_true", help="Parse spec & verify DSP self-test without hitting Gemini TTS")
    parser.add_argument(
        "--approved",
        action="store_true",
        help="Explicitly confirm Tanglish texts and chosen voice have been approved by the owner",
    )
    args = parser.parse_args()

    spec_path = Path(args.spec)
    out_dir = Path(args.out_dir)
    only_tokens = [t.strip().removesuffix(".wav") for t in args.only.split(",") if t.strip()]

    all_clips = parse_reply_bank_markdown(spec_path, include_existing=args.include_existing)
    selected = [
        c for c in all_clips if not only_tokens or any(tok in c.clip_id for tok in only_tokens)
    ]

    if args.dry_run:
        # Run in-memory DSP self-check on a synthetic sine burst padded with silence
        pad = [0] * 1600
        tone = [int(4000 * math.sin(2.0 * math.pi * 440.0 * i / TARGET_SAMPLE_RATE)) for i in range(8000)]
        pcm_in = _pack_pcm16(pad + tone + pad)
        pcm_out, metrics = process_pcm16k(pcm_in)
        print(
            f"DRY RUN OK: parsed {len(selected)} clip(s) from {spec_path.name} -> target dir {out_dir}\n"
            f"  format=16kHz mono PCM16, trim={SILENCE_TRIM_THRESHOLD_DBFS:.1f} dBFS, "
            f"target_rms={TARGET_RMS_DBFS:.1f} dBFS, peak_ceiling={PEAK_CEILING_DBFS:.1f} dBFS\n"
            f"  DSP self-check: out_bytes={len(pcm_out)}, metrics={metrics}"
        )
        for clip in selected:
            print(f"  - {clip.filename} [{clip.language}] ({clip.category}): {clip.text}")
        return 0

    if not args.approved:
        print(
            "REFUSED: Owner approval gate active (--approved not passed). Wait for Tanglish text + voice approval before generating audio.",
            file=sys.stderr,
        )
        return 2

    api_key = os.environ.get("GEMINI_API_KEY", "").strip()
    if not api_key:
        print("ERROR: GEMINI_API_KEY environment variable is not set.", file=sys.stderr)
        return 1

    manifest_entries: list[dict] = []
    for idx, clip in enumerate(selected, start=1):
        out_path = out_dir / clip.filename
        if not args.overwrite and out_path.exists() and out_path.stat().st_size > 1000:
            raw_bytes = out_path.read_bytes()
            with wave.open(str(out_path), "rb") as wf:
                frames = wf.readframes(wf.getnframes())
            samples = _unpack_pcm16(frames)
            metrics = {
                "durationMs": int(round(len(samples) * 1000.0 / TARGET_SAMPLE_RATE)),
                "rmsDbfs": round(measure_rms_dbfs(samples), 2),
                "peakDbfs": round(measure_peak_dbfs(samples), 2),
            }
            byte_len = len(raw_bytes)
            sha = hashlib.sha256(raw_bytes).hexdigest()
            print(f"[{idx}/{len(selected)}] Reused existing {clip.filename} ({byte_len / 1024:.1f} KB)")
        else:
            raw_pcm16k = generate_greetings.synthesize_pcm16k(
                api_key=api_key,
                model=args.model,
                voice=args.voice,
                text=clip.text,
                label=clip.filename,
            )
            processed_pcm, metrics = process_pcm16k(raw_pcm16k)
            byte_len, sha = write_wav_16k(out_path, processed_pcm)
            print(
                f"[{idx}/{len(selected)}] Wrote {clip.filename} [voice={args.voice}] "
                f"({byte_len / 1024:.1f} KB, rms={metrics['rmsDbfs']} dBFS, peak={metrics['peakDbfs']} dBFS)"
            )
            if idx < len(selected) and args.delay > 0:
                time.sleep(args.delay)

        manifest_entries.append(
            {
                "id": clip.clip_id,
                "filename": clip.filename,
                "language": clip.language,
                "category": clip.category,
                "text": clip.text,
                "durationMs": metrics["durationMs"],
                "bytes": byte_len,
                "rmsDbfs": metrics["rmsDbfs"],
                "peakDbfs": metrics["peakDbfs"],
                "sha256": sha,
            }
        )

    manifest = {
        "specSource": str(spec_path.relative_to(REPO_ROOT)).replace("\\", "/"),
        "model": args.model,
        "voice": args.voice,
        "sampleRateHz": TARGET_SAMPLE_RATE,
        "channels": 1,
        "encoding": "pcm_s16le",
        "silenceTrimThresholdDbfs": SILENCE_TRIM_THRESHOLD_DBFS,
        "targetRmsDbfs": TARGET_RMS_DBFS,
        "peakCeilingDbfs": PEAK_CEILING_DBFS,
        "clipCount": len(manifest_entries),
        "clips": manifest_entries,
    }
    manifest_path = out_dir / "manifest.json"
    manifest_path.parent.mkdir(parents=True, exist_ok=True)
    manifest_path.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"Wrote manifest: {manifest_path} ({len(manifest_entries)} clips)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
