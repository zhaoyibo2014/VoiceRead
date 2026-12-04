#!/usr/bin/env python3
"""Scan all 25 original Douyin raw .m4a recordings to find the warmest, cleanest,
least-sharp 6-10s audiobook reference candidates (native 24 kHz) for Qwen3-TTS.

Uses macOS `afconvert` for lossless M4A -> 24kHz WAV decoding, filters out BGM/non-main
speaker/fast vlog chatter via SenseVoice + ERes2Net, and ranks candidates by
mid-high non-sharpness (1.5-4.5 kHz & 2-3.5 kHz), low sibilance (6-8 kHz),
warm chest body (500-1000 Hz), and clean noise floor.
"""

from __future__ import annotations

import json
import math
import re
import shutil
import subprocess
import sys
from collections import defaultdict
from pathlib import Path
from typing import Any

import numpy as np
import pyloudnorm as pyln
import scipy.signal as ss
import sherpa_onnx
import soundfile as sf
import soxr

from voiceforge.paths import get_models_dir, get_raw_media_dir, get_voice_id, get_voice_root

RAW_DIR = get_raw_media_dir() / get_voice_id()
OUT_ROOT = get_voice_root()
MODELS_DIR = get_models_dir()
SR_TARGET = 24000
_TAG_RE = re.compile(r"<\|([^|]+)\|>")
_CJK_RE = re.compile(r"[\u4e00-\u9fff]")


def decode_m4a_to_24k(m4a_path: Path, wav_out: Path) -> tuple[np.ndarray, int]:
    subprocess.run(
        [
            "afconvert",
            "-f",
            "WAVE",
            "-d",
            f"LEI16@{SR_TARGET}",
            "-c",
            "1",
            str(m4a_path),
            str(wav_out),
        ],
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    y, sr = sf.read(wav_out, dtype="float32")
    if y.ndim > 1:
        y = y.mean(axis=1)
    return y, sr


def find_clean_segments(
    y: np.ndarray,
    sr: int,
    min_dur: float = 5.5,
    max_dur: float = 10.0,
) -> list[tuple[float, float]]:
    """Find pause-bounded 5.5-10.0s speech segments using frame RMS energy."""
    hop = int(sr * 0.020)
    win = int(sr * 0.040)
    n_frames = max(1, (len(y) - win) // hop)
    if n_frames < 50:
        return []
    frames = np.lib.stride_tricks.sliding_window_view(y, win)[::hop]
    rms = np.sqrt(np.mean(frames**2, axis=1) + 1e-12)
    db = 20.0 * np.log10(rms + 1e-12)
    p95 = float(np.percentile(db, 95))
    # Pause frames: > 26 dB below p95
    is_pause = db < (p95 - 26.0)

    # Locate pause centers (runs of >= 120ms = 6 frames)
    pauses: list[float] = [0.0]
    i = 0
    while i < len(is_pause):
        if is_pause[i]:
            j = i
            while j < len(is_pause) and is_pause[j]:
                j += 1
            if (j - i) >= 5:
                center_sec = ((i + j) * 0.5 * hop) / sr
                pauses.append(center_sec)
            i = j
        else:
            i += 1
    pauses.append(len(y) / float(sr))

    # Build candidate spans between pause points with duration in [min_dur, max_dur]
    spans: list[tuple[float, float]] = []
    for idx_a, ta in enumerate(pauses):
        for tb in pauses[idx_a + 1 :]:
            dur = tb - ta
            if dur < min_dur:
                continue
            if dur > max_dur:
                break
            # Ensure span has sufficient speech activity (>55% above p95-22dB)
            fa = int(ta * sr / hop)
            fb = min(len(db), int(tb * sr / hop))
            if fb <= fa:
                continue
            active_ratio = float(np.mean(db[fa:fb] > (p95 - 22.0)))
            if active_ratio >= 0.55:
                spans.append((ta, tb))
                break  # Move on to avoid heavy overlapping duplicates

    # Non-overlapping greedy deduplication
    dedup: list[tuple[float, float]] = []
    last_end = -1.0
    for s, e in spans:
        if s >= last_end - 0.5:
            dedup.append((s, e))
            last_end = e
    return dedup


def acoustic_profile(y: np.ndarray, sr: int) -> dict[str, float]:
    nperseg = 1024 if sr <= 24000 else 2048
    f, _, Z = ss.stft(y, sr, nperseg=nperseg, noverlap=int(nperseg * 0.75))
    P = np.abs(Z) ** 2
    tot = float(P.sum()) + 1e-12
    b = lambda lo, hi: float(P[(f >= lo) & (f < hi)].sum() / tot)

    fe = 10.0 * np.log10(P.sum(axis=0) + 1e-12)
    loud = float(fe.max())
    floor5 = float(np.percentile(fe, 5) - loud)
    floor10 = float(np.percentile(fe, 10) - loud)

    # Welch PSD for 1.5-4.5k vs 200-800Hz sharpness index & slope
    fw, Pxx = ss.welch(y, sr, nperseg=2048)
    p_midhi = 10.0 * np.log10(Pxx[(fw >= 1500) & (fw <= 4500)] + 1e-12)
    p_lowmid = 10.0 * np.log10(Pxx[(fw >= 200) & (fw <= 800)] + 1e-12)
    rel_15_45k_db = float(np.mean(p_midhi) - np.mean(p_lowmid))

    # Spectral flatness on voiced frames (0..11k)
    P_eff = P[f <= 11025.0]
    flat = np.exp(np.mean(np.log(P_eff + 1e-12), axis=0)) / (np.mean(P_eff, axis=0) + 1e-12)
    voiced = fe > (loud - 30.0)
    flat_voiced = float(np.median(flat[voiced])) if np.any(voiced) else 1.0

    # Rough F0 median
    win = int(sr * 0.040)
    hop = int(sr * 0.015)
    min_lag, max_lag = int(sr / 380), int(sr / 110)
    f0s: list[float] = []
    for pos in range(0, len(y) - win, hop):
        fr = y[pos : pos + win]
        if float(np.sqrt(np.mean(fr**2))) < 0.02:
            continue
        fr = fr - float(fr.mean())
        ac = np.correlate(fr, fr, mode="full")[win - 1 :]
        if ac[0] <= 1e-8:
            continue
        seg = ac[min_lag:max_lag]
        lag = int(np.argmax(seg)) + min_lag
        if ac[lag] / ac[0] > 0.45:
            f0s.append(sr / float(lag))

    # Clipping check
    clip_ratio = float(np.mean(np.abs(y) >= 0.98))

    return {
        "b0_05": b(80, 500),
        "b05_1": b(500, 1000),
        "b1_2": b(1000, 2000),
        "b2_35": b(2000, 3500),
        "b35_5": b(3500, 5000),
        "b6_8": b(6000, 8000),
        "b8_11": b(8000, 11025),
        "rel_15_45k_db": rel_15_45k_db,
        "floor5_db": floor5,
        "floor10_db": floor10,
        "flat_voiced": flat_voiced,
        "f0_med": float(np.median(f0s)) if f0s else 0.0,
        "clip_ratio": clip_ratio,
    }


def main() -> None:
    out_dir = OUT_ROOT / "ref_candidates_v2"
    tmp_dir = out_dir / "_tmp_decoded"
    if out_dir.exists():
        shutil.rmtree(out_dir)
    tmp_dir.mkdir(parents=True, exist_ok=True)

    centroid = np.load(OUT_ROOT / "distill_corpus/stage2/speaker_centroid.npy").astype(np.float32)

    spk_extractor = sherpa_onnx.SpeakerEmbeddingExtractor(
        sherpa_onnx.SpeakerEmbeddingExtractorConfig(
            model=str(MODELS_DIR / "3dspeaker_eres2net.onnx"),
            num_threads=4,
            debug=False,
            provider="cpu",
        )
    )
    sv_dir = MODELS_DIR / "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"
    asr = sherpa_onnx.OfflineRecognizer.from_sense_voice(
        model=str(sv_dir / "model.int8.onnx"),
        tokens=str(sv_dir / "tokens.txt"),
        num_threads=4,
        language="zh",
        use_itn=True,
        debug=False,
        provider="cpu",
    )

    def get_emb(y24: np.ndarray) -> np.ndarray:
        y16 = soxr.resample(y24, SR_TARGET, 16000, quality="HQ").astype(np.float32)
        st = spk_extractor.create_stream()
        st.accept_waveform(16000, y16.tolist())
        st.input_finished()
        return np.array(spk_extractor.compute(st), dtype=np.float32)

    def run_sv(y24: np.ndarray) -> tuple[str, str, str]:
        y16 = soxr.resample(y24, SR_TARGET, 16000, quality="HQ").astype(np.float32)
        st = asr.create_stream()
        st.accept_waveform(16000, y16.tolist())
        asr.decode_stream(st)
        raw = st.result.text or ""
        tags = _TAG_RE.findall(raw)
        lang = next((t for t in tags if t in {"zh", "en", "ja", "ko", "yue", "nospeech"}), "")
        event = next((t for t in tags if t in {"Speech", "BGM", "Sing", "Applause", "Laughter"}), "")
        clean = _TAG_RE.sub("", raw).strip()
        return lang, event, clean

    m4a_files = sorted(RAW_DIR.glob("*.m4a"))
    print(f"[RefScan] Scanning {len(m4a_files)} raw Douyin .m4a files...", flush=True)

    candidates: list[dict[str, Any]] = []
    file_summaries: list[dict[str, Any]] = []

    for idx, m4a in enumerate(m4a_files, start=1):
        wav_tmp = tmp_dir / f"{idx:02d}.wav"
        y, sr = decode_m4a_to_24k(m4a, wav_tmp)
        f_prof = acoustic_profile(y, sr)
        file_summaries.append({"file": m4a.name, "dur_sec": round(len(y) / sr, 1), **f_prof})

        spans = find_clean_segments(y, sr, min_dur=5.5, max_dur=10.0)
        kept_in_file = 0
        for s_sec, e_sec in spans:
            seg = y[int(s_sec * sr) : int(e_sec * sr)]
            prof = acoustic_profile(seg, sr)
            # Fast pre-filter before running neural models
            if prof["clip_ratio"] > 0.002 or prof["floor5_db"] > -24.0:
                continue
            if prof["b6_8"] > 0.050 or prof["b8_11"] > 0.030:
                continue

            emb = get_emb(seg)
            sim = float(np.dot(emb, centroid) / (np.linalg.norm(emb) * np.linalg.norm(centroid) + 1e-12))
            if sim < 0.76:
                continue

            lang, event, text = run_sv(seg)
            if (lang and lang != "zh") or event in {"BGM", "Sing", "Applause", "Laughter"}:
                continue
            cjk = len(_CJK_RE.findall(text))
            dur = e_sec - s_sec
            cps = cjk / max(dur, 0.5)
            # Reject too sparse, too rushed, or heavy English/filler
            if cjk < 14 or cps < 2.3 or cps > 5.8:
                continue
            if re.search(r"[A-Za-z]{2,}", text):
                continue

            # Warmth & non-sharpness composite score (higher is better!)
            # Heavily rewards low 1.5-4.5kHz harshness, low 2-3.5kHz peak, low 6-8kHz sibilance,
            # clean floor, calm narration pace (~3.6 cps), and high speaker similarity.
            score = (
                (-prof["rel_15_45k_db"] - 14.0) * 1.6          # Warm tilt (e.g. -20dB -> +9.6)
                - prof["b2_35"] * 180.0                        # Penalize 2-3.5kHz ear-canal harshness
                - prof["b6_8"] * 220.0                         # Penalize 6-8kHz sibilance
                - prof["b8_11"] * 150.0                        # Penalize 8-11kHz hiss
                + prof["b05_1"] * 20.0                         # Reward 500-1kHz warm vocal body
                + (sim - 0.80) * 18.0                          # Reward true voice similarity
                + min(0.0, (-prof["floor5_db"] - 35.0) * 0.2)  # Penalize if floor > -35dB
                - abs(cps - 3.6) * 1.2                         # Prefer calm audiobook cadence
            )
            candidates.append(
                {
                    "file": m4a.name,
                    "wav_tmp": str(wav_tmp),
                    "start_sec": round(s_sec, 2),
                    "end_sec": round(e_sec, 2),
                    "dur_sec": round(dur, 2),
                    "sim": round(sim, 4),
                    "cps": round(cps, 2),
                    "event": event,
                    "text": text,
                    "score": round(score, 3),
                    **{k: round(v, 5) for k, v in prof.items()},
                }
            )
            kept_in_file += 1
        print(
            f"  [{idx:02d}/{len(m4a_files)}] {m4a.name[:34]:34s} | "
            f"1.5-4.5k={f_prof['rel_15_45k_db']:+5.1f}dB b2_35={f_prof['b2_35']*100:4.1f}% "
            f"b6_8={f_prof['b6_8']*100:4.2f}% | spans={len(spans):2d} clean={kept_in_file}",
            flush=True,
        )

    # Sort by score and select diverse Top 10 (max 2 per source video)
    candidates.sort(key=lambda x: x["score"], reverse=True)
    selected: list[dict[str, Any]] = []
    per_file: dict[str, int] = defaultdict(int)
    for c in candidates:
        if per_file[c["file"]] >= 2:
            continue
        selected.append(c)
        per_file[c["file"]] += 1
        if len(selected) >= 10:
            break

    # Export native 24kHz WAVs (both raw-level and -18 LUFS audition copies)
    meter = pyln.Meter(SR_TARGET)
    native_dir = out_dir / "native_24k"
    audition_dir = out_dir / "audition_lufs18"
    native_dir.mkdir(parents=True, exist_ok=True)
    audition_dir.mkdir(parents=True, exist_ok=True)

    # Also copy old teacher_ref & distill_ext_1777 into audition_lufs18 as 00_ anchors!
    for tag, src_p in [
        ("00a_OLD_teacher_ref", OUT_ROOT / "teacher_ref.wav"),
        ("00b_LIKED_distill_1777", OUT_ROOT / "distill_corpus/stage3/clips/distill_ext_1777.wav"),
    ]:
        y_a, sr_a = sf.read(src_p, dtype="float32")
        if y_a.ndim > 1:
            y_a = y_a.mean(axis=1)
        if sr_a != SR_TARGET:
            y_a = soxr.resample(y_a, sr_a, SR_TARGET, quality="VHQ").astype(np.float32)
        lufs = float(meter.integrated_loudness(y_a.astype(np.float64)))
        if math.isfinite(lufs):
            y_a = np.clip(y_a * (10.0 ** ((-18.0 - lufs) / 20.0)), -0.95, 0.95).astype(np.float32)
        sf.write(audition_dir / f"{tag}.wav", y_a, SR_TARGET, subtype="PCM_16")

    md_lines = [
        "# 原博主 25 条视频温润参考音候选榜（Top 10，原生 24 kHz 无 Demucs 损伤）",
        "",
        "试听目录：`audition_lufs18/`（已统一对齐到 `-18 LUFS`，内含 `00a_OLD_teacher_ref.wav` 与你认可的 `00b_LIKED_distill_1777.wav` 供直接 A/B 对比）。",
        "",
        "| 排名 | 文件名（简） | 时段(s) | 语速(字/s) | sim | 500-1k(温润) | 2-3.5k(锐度) | 1.5-4.5k倾斜 | 6-8k(齿音) | floor5 | F0(Hz) | 转写文本 |",
        "|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|",
    ]
    # Add baseline rows
    for name_b, p_b in [
        ("OLD `teacher_ref`", OUT_ROOT / "teacher_ref.wav"),
        ("LIKED `distill_1777`", OUT_ROOT / "distill_corpus/stage3/clips/distill_ext_1777.wav"),
    ]:
        yb, srb = sf.read(p_b, dtype="float32")
        pb = acoustic_profile(yb, srb)
        md_lines.append(
            f"| 基准 | {name_b} | — | — | — | {pb['b05_1']*100:.1f}% | {pb['b2_35']*100:.1f}% | "
            f"{pb['rel_15_45k_db']:+.1f} dB | {pb['b6_8']*100:.2f}% | {pb['floor5_db']:.1f} | {pb['f0_med']:.0f} | 对比基准 |"
        )

    for rank, c in enumerate(selected, start=1):
        y_full, sr_full = sf.read(c["wav_tmp"], dtype="float32")
        seg = y_full[int(c["start_sec"] * sr_full) : int(c["end_sec"] * sr_full)].copy()
        # 10ms fade at ends
        nf = int(sr_full * 0.010)
        if len(seg) > nf * 2:
            t = np.linspace(0.0, math.pi, nf, dtype=np.float32)
            seg[:nf] *= 0.5 * (1.0 - np.cos(t))
            seg[-nf:] *= 0.5 * (1.0 + np.cos(t))
        short_tag = re.sub(r"[^0-9A-Za-z\u4e00-\u9fff]+", "_", c["file"].split("_", 2)[-1])[:18].strip("_")
        fname = f"{rank:02d}_sim{int(c['sim']*100)}_{short_tag}.wav"
        c["export_name"] = fname
        sf.write(native_dir / fname, seg, SR_TARGET, subtype="PCM_16")

        lufs = float(meter.integrated_loudness(seg.astype(np.float64)))
        seg_aud = seg.copy()
        if math.isfinite(lufs):
            seg_aud = np.clip(seg_aud * (10.0 ** ((-18.0 - lufs) / 20.0)), -0.95, 0.95).astype(np.float32)
        sf.write(audition_dir / fname, seg_aud, SR_TARGET, subtype="PCM_16")

        md_lines.append(
            f"| `{rank:02d}` | `{short_tag}` | {c['start_sec']:.1f}-{c['end_sec']:.1f} ({c['dur_sec']:.1f}s) | "
            f"{c['cps']:.1f} | {c['sim']:.3f} | **{c['b05_1']*100:.1f}%** | **{c['b2_35']*100:.1f}%** | "
            f"**{c['rel_15_45k_db']:+.1f} dB** | {c['b6_8']*100:.2f}% | {c['floor5_db']:.1f} | {c['f0_med']:.0f} | {c['text']} |"
        )

    shutil.rmtree(tmp_dir, ignore_errors=True)
    for c in selected:
        c.pop("wav_tmp", None)

    (out_dir / "candidates_report.json").write_text(
        json.dumps({"total_candidates": len(candidates), "selected_top10": selected, "file_summaries": file_summaries}, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    (out_dir / "candidates_report.md").write_text("\n".join(md_lines) + "\n", encoding="utf-8")
    print("\n" + "\n".join(md_lines))


if __name__ == "__main__":
    main()
