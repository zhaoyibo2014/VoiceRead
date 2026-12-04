#!/usr/bin/env python3
"""Phase 0.1 & 0.2: Spectral corpus refinement & warm broadcast-grade mastering.

Reads the read-only Stage 3 distillation corpus (1,059 clips at 22,050 Hz),
filters out harsh/sibilant/noisy/low-similarity outliers with rare-syllable
edge recovery, applies mild broadcast-grade mastering at 44.1 kHz (soxr VHQ),
and exports dual-sample-rate training copies (wavs_22k + wavs_44k), manifests,
spectral QC report, and a 5+5 human audit pack.
"""

from __future__ import annotations

import argparse
import json
import math
import random
import shutil
import tarfile
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

import numpy as np
import pyloudnorm as pyln
import scipy.signal as ss
import soundfile as sf
import soxr
from pypinyin import Style, lazy_pinyin

from voiceforge.paths import get_voice_root

DEFAULT_ROOT = get_voice_root()
SR_22K = 22050
SR_44K = 44100


def compute_spectral_stats(y: np.ndarray, sr: int) -> dict[str, float]:
    """Compute acoustic metrics compatible with Doc/scripts/corpus_stats.py."""
    if y.ndim > 1:
        y = y.mean(axis=1)
    y = y.astype(np.float32, copy=False)
    nperseg = 1024 if sr <= 24000 else 2048
    noverlap = int(nperseg * 0.75)
    f, _, Z = ss.stft(y, sr, nperseg=nperseg, noverlap=noverlap)
    P = np.abs(Z) ** 2
    tot = float(P.sum()) + 1e-12

    def band(lo: float, hi: float) -> float:
        mask = (f >= lo) & (f < hi)
        return float(P[mask].sum() / tot)

    fe = 10.0 * np.log10(P.sum(axis=0) + 1e-12)
    loud = float(fe.max())
    floor5 = float(np.percentile(fe, 5) - loud)
    floor10 = float(np.percentile(fe, 10) - loud)

    # Compute flatness over 0..11025 Hz so 22k and 44.1k measurements are directly comparable
    nyq_mask = f <= 11025.0
    P_eff = P[nyq_mask]
    flat = np.exp(np.mean(np.log(P_eff + 1e-12), axis=0)) / (
        np.mean(P_eff, axis=0) + 1e-12
    )
    voiced = fe > (loud - 30.0)
    flat_voiced = float(np.median(flat[voiced])) if np.any(voiced) else 1.0

    # Peak & RMS
    peak = float(np.max(np.abs(y))) if len(y) else 0.0
    rms = float(np.sqrt(np.mean(y**2) + 1e-12))

    # Head/tail 5ms boundary click check
    n5 = max(1, int(sr * 0.005))
    edge_peak = float(max(np.max(np.abs(y[:n5])), np.max(np.abs(y[-n5:])))) if len(y) > n5 else peak

    return {
        "b4_6": band(4000.0, 6000.0),
        "b6_8": band(6000.0, 8000.0),
        "b8_11": band(8000.0, 11025.0),
        "floor5": floor5,
        "floor10": floor10,
        "flat_voiced": flat_voiced,
        "peak": peak,
        "rms_db": float(20.0 * np.log10(rms + 1e-12)),
        "edge_peak_5ms": edge_peak,
    }


def extract_syllables(text: str, tone: bool = True) -> set[str]:
    style = Style.TONE3 if tone else Style.NORMAL
    res: set[str] = set()
    for p in lazy_pinyin(text, style=style, errors="ignore"):
        if not p:
            continue
        if tone:
            if p[-1].isdigit():
                res.add(p)
        else:
            if p.isalpha():
                res.add(p)
    return res


def high_shelf_biquad(
    fc: float, gain_db: float, q: float, sr: int
) -> np.ndarray:
    """Audio EQ Cookbook high-shelf biquad in SOS format."""
    A = 10.0 ** (gain_db / 40.0)
    w0 = 2.0 * math.pi * fc / sr
    cos_w0 = math.cos(w0)
    sin_w0 = math.sin(w0)
    alpha = sin_w0 / (2.0 * q)
    sqrt_A = math.sqrt(A)

    b0 = A * ((A + 1.0) + (A - 1.0) * cos_w0 + 2.0 * sqrt_A * alpha)
    b1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cos_w0)
    b2 = A * ((A + 1.0) + (A - 1.0) * cos_w0 - 2.0 * sqrt_A * alpha)
    a0 = (A + 1.0) - (A - 1.0) * cos_w0 + 2.0 * sqrt_A * alpha
    a1 = 2.0 * ((A - 1.0) - (A + 1.0) * cos_w0)
    a2 = (A + 1.0) - (A - 1.0) * cos_w0 - 2.0 * sqrt_A * alpha

    return np.array([[b0 / a0, b1 / a0, b2 / a0, 1.0, a1 / a0, a2 / a0]], dtype=np.float64)


def dynamic_deesser(
    y: np.ndarray,
    sr: int,
    band_lo: float = 5500.0,
    band_hi: float = 8500.0,
    thresh_above_median_db: float = 6.0,
    max_reduction_db: float = 3.2,
    ratio: float = 3.0,
    attack_ms: float = 3.0,
    release_ms: float = 35.0,
) -> np.ndarray:
    """Gentle sidechain dynamic de-esser affecting only the sibilant band."""
    nyq = sr * 0.5
    sos_bp = ss.butter(4, [band_lo / nyq, band_hi / nyq], btype="bandpass", output="sos")
    sib = ss.sosfiltfilt(sos_bp, y).astype(np.float64)

    # Frame-level RMS envelope at 2 ms hop (smooth, fast in numpy)
    hop = max(1, int(sr * 0.002))
    win = max(hop, int(sr * 0.008))
    n = len(sib)
    n_frames = max(1, (n + hop - 1) // hop)
    padded = np.pad(sib, (win // 2, win), mode="reflect")
    idx = np.arange(n_frames) * hop
    # Vectorized windowed mean-square via cumsum
    cs = np.concatenate(([0.0], np.cumsum(padded**2)))
    frame_rms = np.sqrt(np.maximum(0.0, (cs[idx + win] - cs[idx]) / win) + 1e-12)

    # Smooth attack/release envelope on frame_rms
    fps = sr / float(hop)
    a_att = math.exp(-1.0 / max(1e-6, (attack_ms / 1000.0) * fps))
    a_rel = math.exp(-1.0 / max(1e-6, (release_ms / 1000.0) * fps))
    env = np.empty_like(frame_rms)
    cur = float(frame_rms[0])
    for i, val in enumerate(frame_rms):
        if val > cur:
            cur = a_att * cur + (1.0 - a_att) * val
        else:
            cur = a_rel * cur + (1.0 - a_rel) * val
        env[i] = cur

    env_db = 20.0 * np.log10(env + 1e-12)
    # Estimate voiced frames from full-band energy
    full_padded = np.pad(y.astype(np.float64), (win // 2, win), mode="reflect")
    cs_full = np.concatenate(([0.0], np.cumsum(full_padded**2)))
    full_rms = np.sqrt(np.maximum(0.0, (cs_full[idx + win] - cs_full[idx]) / win) + 1e-12)
    full_db = 20.0 * np.log10(full_rms + 1e-12)
    active = full_db > (float(np.max(full_db)) - 30.0)
    if not np.any(active):
        return y

    median_sib_db = float(np.median(env_db[active]))
    thresh_db = median_sib_db + thresh_above_median_db

    # Soft-knee gain reduction in dB
    knee = 3.0
    over = env_db - thresh_db
    gr_db = np.zeros_like(over)
    # Soft transition region
    in_knee = (over > -knee / 2.0) & (over < knee / 2.0)
    above = over >= knee / 2.0
    slope = 1.0 - 1.0 / ratio
    gr_db[in_knee] = slope * ((over[in_knee] + knee / 2.0) ** 2) / (2.0 * knee)
    gr_db[above] = slope * over[above]
    gr_db = np.clip(gr_db, 0.0, max_reduction_db)

    gain_frames = 10.0 ** (-gr_db / 20.0)
    # Interpolate frame gains back to sample rate
    sample_x = np.arange(n, dtype=np.float64)
    frame_x = np.arange(n_frames, dtype=np.float64) * hop
    gain = np.interp(sample_x, frame_x, gain_frames)

    # Subtract only the attenuated portion of the sibilant band
    out = y.astype(np.float64) - (1.0 - gain) * sib
    return out.astype(np.float32)


def trim_and_pad(
    y: np.ndarray,
    sr: int,
    trim_db: float = -55.0,
    keep_margin_ms: float = 12.0,
    fade_ms: float = 10.0,
    pad_ms: float = 40.0,
) -> np.ndarray:
    """Trim leading/trailing silence safely, apply cosine fades, add pure-zero padding."""
    peak = float(np.max(np.abs(y))) if len(y) else 0.0
    if peak < 1e-6:
        return y
    thresh = peak * (10.0 ** (trim_db / 20.0))
    # Frame-based envelope (5 ms) to avoid cutting inside zero crossings
    win = max(1, int(sr * 0.005))
    env = np.convolve(np.abs(y), np.ones(win) / win, mode="same")
    above = np.flatnonzero(env > thresh)
    if len(above) > 0:
        margin = int(sr * keep_margin_ms / 1000.0)
        start = max(0, int(above[0]) - margin)
        end = min(len(y), int(above[-1]) + margin + 1)
        y = y[start:end].copy()

    # 10 ms half-cosine fade-in / fade-out
    n_fade = min(int(sr * fade_ms / 1000.0), len(y) // 4)
    if n_fade > 1:
        t = np.linspace(0.0, math.pi, n_fade, dtype=np.float32)
        fade_in = 0.5 * (1.0 - np.cos(t))
        fade_out = 0.5 * (1.0 + np.cos(t))
        y[:n_fade] *= fade_in
        y[-n_fade:] *= fade_out

    # 40 ms pure zero silence padding on both sides
    n_pad = int(round(sr * pad_ms / 1000.0))
    return np.concatenate([np.zeros(n_pad, dtype=np.float32), y, np.zeros(n_pad, dtype=np.float32)])


def soft_limit(y: np.ndarray, knee: float = 0.84, ceiling: float = 0.89) -> np.ndarray:
    """Transparent tanh soft limiter above knee, strictly bounded below ceiling."""
    abs_y = np.abs(y)
    over = abs_y > knee
    if not np.any(over):
        return y
    headroom = ceiling - knee
    out = y.copy()
    excess = (abs_y[over] - knee) / headroom
    out[over] = np.sign(y[over]) * (knee + headroom * np.tanh(excess))
    return out


def master_clip_22k_to_dual(
    wav_22k_path: Path,
    meter_44k: pyln.Meter,
    target_lufs: float = -23.0,
    peak_ceiling: float = 0.89,
) -> tuple[np.ndarray, np.ndarray, float]:
    """Master a 22.05 kHz clip at 44.1 kHz (soxr VHQ) and return (y_44k, y_22k, lufs)."""
    y_in, sr_in = sf.read(wav_22k_path, dtype="float32")
    if y_in.ndim > 1:
        y_in = y_in.mean(axis=1)
    if sr_in != SR_22K:
        y_in = soxr.resample(y_in, sr_in, SR_22K, quality="VHQ").astype(np.float32)

    # 1. Zero-alias 2x upsample to 44.1 kHz via soxr VHQ (prevents bilinear warping at 9.5 kHz)
    y = soxr.resample(y_in, SR_22K, SR_44K, quality="VHQ").astype(np.float32)

    # 2. 60 Hz 2nd-order Butterworth zero-phase HPF
    sos_hpf = ss.butter(2, 60.0 / (SR_44K * 0.5), btype="highpass", output="sos")
    y = ss.sosfiltfilt(sos_hpf, y).astype(np.float32)

    # 3. Gentle dynamic de-esser (5.5-8.5 kHz, max -3.2 dB)
    y = dynamic_deesser(
        y,
        SR_44K,
        band_lo=5500.0,
        band_hi=8500.0,
        thresh_above_median_db=6.0,
        max_reduction_db=3.2,
        ratio=3.0,
        attack_ms=3.0,
        release_ms=35.0,
    )

    # 4. Gentle 9.5 kHz high-shelf (-3.0 dB total via zero-phase sosfiltfilt -> -1.5 dB/pass)
    sos_hs = high_shelf_biquad(fc=9500.0, gain_db=-1.5, q=0.707, sr=SR_44K)
    y = ss.sosfiltfilt(sos_hs, y).astype(np.float32)

    # 5. Trim silence, 10 ms cosine fade, 40 ms pure-zero head/tail padding
    y = trim_and_pad(y, SR_44K, trim_db=-55.0, keep_margin_ms=12.0, fade_ms=10.0, pad_ms=40.0)

    # 6. Integrated loudness normalization (-23.0 LUFS) + soft peak ceiling (0.89)
    lufs_before = float(meter_44k.integrated_loudness(y.astype(np.float64)))
    if math.isfinite(lufs_before):
        gain_db = target_lufs - lufs_before
        gain = 10.0 ** (gain_db / 20.0)
        y = (y * gain).astype(np.float32)
    y = soft_limit(y, knee=0.84, ceiling=peak_ceiling).astype(np.float32)

    # Re-enforce exact 40ms pure-zero head/tail edges (no numerical residue)
    n_pad44 = int(round(SR_44K * 0.040))
    y[: n_pad44 // 2] = 0.0
    y[-n_pad44 // 2 :] = 0.0

    lufs_after = float(meter_44k.integrated_loudness(y.astype(np.float64)))

    # 7. Exact 2:1 anti-aliased downsample back to 22.05 kHz via soxr VHQ
    y_22k = soxr.resample(y, SR_44K, SR_22K, quality="VHQ").astype(np.float32)
    y_22k = soft_limit(y_22k, knee=0.85, ceiling=peak_ceiling).astype(np.float32)
    # Clean any tiny resampler ringing in the outer 20 ms of the 40 ms silence pad
    n_zero22 = int(round(SR_22K * 0.020))
    y_22k[:n_zero22] = 0.0
    y_22k[-n_zero22:] = 0.0

    return y, y_22k, lufs_after


def main() -> None:
    parser = argparse.ArgumentParser(description="Phase 0 spectral filter & warm mastering")
    parser.add_argument("--root", type=Path, default=DEFAULT_ROOT)
    parser.add_argument("--out-name", default="distill_corpus_v2_clean")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--valid-size", type=int, default=48)
    # Calibrated primary thresholds
    parser.add_argument("--b68-max", type=float, default=0.048)
    parser.add_argument("--b811-max", type=float, default=0.016)
    parser.add_argument("--floor5-max", type=float, default=-28.0)
    parser.add_argument("--floor10-max", type=float, default=-18.0)
    parser.add_argument("--flat-max", type=float, default=0.0065)
    parser.add_argument("--sim-min", type=float, default=0.785)
    parser.add_argument("--cer-max", type=float, default=0.02)
    parser.add_argument("--dur-min", type=float, default=2.2)
    parser.add_argument("--dur-max", type=float, default=10.5)
    parser.add_argument("--no-tar", action="store_true")
    args = parser.parse_args()

    rng = random.Random(args.seed)
    stage3_dir = args.root / "distill_corpus" / "stage3"
    clips_dir = stage3_dir / "clips"
    out_dir = args.root / args.out_name
    wavs_22k_dir = out_dir / "wavs_22k"
    wavs_44k_dir = out_dir / "wavs_44k"
    audit_kept_dir = out_dir / "audit_samples" / "kept_5"
    audit_rej_dir = out_dir / "audit_samples" / "rejected_5"

    if out_dir.exists():
        shutil.rmtree(out_dir)
    for d in (wavs_22k_dir, wavs_44k_dir, audit_kept_dir, audit_rej_dir):
        d.mkdir(parents=True, exist_ok=True)

    # 1. Load all 1,059 clips (read-only)
    items: list[dict[str, Any]] = []
    for orig_split, fname in [("train", "train_manifest.jsonl"), ("valid", "valid_manifest.jsonl")]:
        with open(stage3_dir / fname, encoding="utf-8") as f:
            for line in f:
                if line.strip():
                    d = json.loads(line)
                    d["_orig_split"] = orig_split
                    d["_src_wav"] = clips_dir / Path(d["wav_path"]).name
                    items.append(d)

    print(f"[Phase 0] Loaded {len(items)} clips from {stage3_dir}", flush=True)

    # 2. Scan spectral features
    all_tone3: set[str] = set()
    all_normal: set[str] = set()
    reject_reason_counts: Counter[str] = Counter()
    primary_kept: list[dict[str, Any]] = []
    rejected: list[dict[str, Any]] = []

    for it in items:
        y, sr = sf.read(it["_src_wav"], dtype="float32")
        st = compute_spectral_stats(y, sr)
        it["_pre"] = st
        it["_tone3"] = extract_syllables(it["raw_text"], tone=True)
        it["_normal"] = extract_syllables(it["raw_text"], tone=False)
        all_tone3 |= it["_tone3"]
        all_normal |= it["_normal"]

        reasons: list[str] = []
        if st["b6_8"] > args.b68_max:
            reasons.append(f"b6_8({st['b6_8']:.4f}>{args.b68_max})")
            reject_reason_counts["b6_8"] += 1
        if st["b8_11"] > args.b811_max:
            reasons.append(f"b8_11({st['b8_11']:.4f}>{args.b811_max})")
            reject_reason_counts["b8_11"] += 1
        if st["floor5"] > args.floor5_max or st["floor10"] > args.floor10_max:
            reasons.append(f"floor(f5={st['floor5']:.1f},f10={st['floor10']:.1f})")
            reject_reason_counts["floor"] += 1
        if st["flat_voiced"] > args.flat_max:
            reasons.append(f"flat({st['flat_voiced']:.5f}>{args.flat_max})")
            reject_reason_counts["flat_voiced"] += 1
        if float(it.get("speaker_sim", 0.0)) < args.sim_min:
            reasons.append(f"sim({it['speaker_sim']:.4f}<{args.sim_min})")
            reject_reason_counts["speaker_sim"] += 1
        if float(it.get("cer", 1.0)) > args.cer_max:
            reasons.append(f"cer({it['cer']:.4f}>{args.cer_max})")
            reject_reason_counts["cer"] += 1
        dur = float(it.get("duration_sec", 0.0))
        if not (args.dur_min <= dur <= args.dur_max):
            reasons.append(f"dur({dur:.2f}s)")
            reject_reason_counts["duration"] += 1

        it["_reasons"] = reasons
        if not reasons:
            it["_selection"] = "primary"
            primary_kept.append(it)
        else:
            rejected.append(it)

    kept_tone3: set[str] = set().union(*(it["_tone3"] for it in primary_kept))
    missing_tone3 = all_tone3 - kept_tone3
    print(
        f"[Phase 0] Primary kept: {len(primary_kept)}/{len(items)} "
        f"({sum(x['duration_sec'] for x in primary_kept)/60:.2f} min), "
        f"TONE3 coverage: {len(kept_tone3)}/{len(all_tone3)} ({100*len(kept_tone3)/len(all_tone3):.2f}%)",
        flush=True,
    )

    # 3. Rare toned-syllable edge recovery (strict safety ceiling)
    # Only recover genuinely clean borderline clips (e.g., sim 0.775..0.785 or b6_8 0.048..0.055)
    recovery_candidates = [
        it
        for it in rejected
        if it["_pre"]["b6_8"] <= 0.055
        and it["_pre"]["b8_11"] <= 0.018
        and it["_pre"]["floor5"] <= -24.0
        and it["_pre"]["floor10"] <= -15.5
        and it["_pre"]["flat_voiced"] <= 0.0072
        and float(it.get("speaker_sim", 0.0)) >= 0.775
        and float(it.get("cer", 1.0)) <= args.cer_max
        and args.dur_min <= float(it.get("duration_sec", 0.0)) <= args.dur_max
        and (it["_tone3"] & missing_tone3)
    ]

    recovered: list[dict[str, Any]] = []
    remaining_missing = set(missing_tone3)
    while remaining_missing and recovery_candidates and len(recovered) < 45:
        # Score by newly covered missing syllables, then lowest b6_8, then highest speaker_sim
        best_it = max(
            recovery_candidates,
            key=lambda x: (
                len(x["_tone3"] & remaining_missing),
                -x["_pre"]["b6_8"],
                float(x["speaker_sim"]),
            ),
        )
        gain = best_it["_tone3"] & remaining_missing
        if not gain:
            break
        best_it["_selection"] = "rare_syllable_recovery"
        best_it["_recovered_syllables"] = sorted(gain)
        recovered.append(best_it)
        remaining_missing -= gain
        recovery_candidates.remove(best_it)

    recovered_ids = {it["clip_id"] for it in recovered}
    kept = primary_kept + recovered
    final_rejected = [it for it in rejected if it["clip_id"] not in recovered_ids]

    final_tone3 = set().union(*(it["_tone3"] for it in kept))
    final_normal = set().union(*(it["_normal"] for it in kept))
    print(
        f"[Phase 0] After rare-syllable recovery (+{len(recovered)}): "
        f"kept={len(kept)}/{len(items)} ({sum(x['duration_sec'] for x in kept)/60:.2f} min), "
        f"TONE3={len(final_tone3)}/{len(all_tone3)} ({100*len(final_tone3)/len(all_tone3):.2f}%), "
        f"NORMAL={len(final_normal)}/{len(all_normal)} ({100*len(final_normal)/len(all_normal):.2f}%)",
        flush=True,
    )

    # 4. Warm mastering preprocessing -> 44.1 kHz & 22.05 kHz
    meter_44k = pyln.Meter(SR_44K)
    for idx, it in enumerate(kept, start=1):
        y44, y22, lufs_after = master_clip_22k_to_dual(
            it["_src_wav"], meter_44k, target_lufs=-23.0, peak_ceiling=0.89
        )
        cid = it["clip_id"]
        p22 = wavs_22k_dir / f"{cid}.wav"
        p44 = wavs_44k_dir / f"{cid}.wav"
        sf.write(p22, y22, SR_22K, subtype="PCM_16")
        sf.write(p44, y44, SR_44K, subtype="PCM_16")

        post22 = compute_spectral_stats(y22, SR_22K)
        post22["lufs_44k"] = lufs_after
        post22["duration_sec"] = float(len(y22) / SR_22K)
        it["_post22"] = post22
        it["_p22"] = p22
        it["_p44"] = p44
        if idx % 100 == 0 or idx == len(kept):
            print(f"[Phase 0] Mastered {idx}/{len(kept)} clips...", flush=True)

    # 5. Deterministic stratified train / valid split (48 valid clips)
    # Prefer keeping original valid clips that passed, then top up stratified by b6_8
    valid_pool = [it for it in kept if it["_orig_split"] == "valid"]
    train_pool = [it for it in kept if it["_orig_split"] != "valid"]
    rng.shuffle(valid_pool)
    if len(valid_pool) >= args.valid_size:
        valid_items = valid_pool[: args.valid_size]
        train_items = train_pool + valid_pool[args.valid_size :]
    else:
        need = args.valid_size - len(valid_pool)
        eligible = list(train_pool)
        eligible.sort(key=lambda x: x["_post22"]["b6_8"])
        step = max(1, len(eligible) // need)
        picked_idx = set(range(step // 2, len(eligible), step)[:need])
        extra_valid = [eligible[i] for i in sorted(picked_idx)]
        extra_ids = {it["clip_id"] for it in extra_valid}
        valid_items = valid_pool + extra_valid
        train_items = [it for it in train_pool if it["clip_id"] not in extra_ids]

    train_items.sort(key=lambda x: x["clip_id"])
    valid_items.sort(key=lambda x: x["clip_id"])

    def serialize_manifest_item(it: dict[str, Any]) -> dict[str, Any]:
        out = {
            "clip_id": it["clip_id"],
            "source_file": it.get("source_file", "qwen3_tts_distill"),
            "wav_rel_22k": f"wavs_22k/{it['clip_id']}.wav",
            "wav_rel_44k": f"wavs_44k/{it['clip_id']}.wav",
            "duration_sec": round(float(it["_post22"]["duration_sec"]), 4),
            "orig_duration_sec": round(float(it["duration_sec"]), 4),
            "raw_text": it["raw_text"],
            "norm_text": it.get("norm_text", ""),
            "asr_sv": it.get("asr_sv", ""),
            "cer": float(it.get("cer", 0.0)),
            "speaker_sim": float(it.get("speaker_sim", 0.0)),
            "token_ids": it.get("token_ids", []),
            "selection": it["_selection"],
            "pre_b6_8": round(it["_pre"]["b6_8"], 5),
            "post_b6_8": round(it["_post22"]["b6_8"], 5),
            "post_b8_11": round(it["_post22"]["b8_11"], 5),
            "post_lufs": round(it["_post22"]["lufs_44k"], 2),
        }
        return out

    with open(out_dir / "train_manifest.jsonl", "w", encoding="utf-8") as f:
        for it in train_items:
            f.write(json.dumps(serialize_manifest_item(it), ensure_ascii=False) + "\n")
    with open(out_dir / "valid_manifest.jsonl", "w", encoding="utf-8") as f:
        for it in valid_items:
            f.write(json.dumps(serialize_manifest_item(it), ensure_ascii=False) + "\n")

    # 6. Export 5+5 human audit samples (kept_5 + rejected_5)
    audit_kept = rng.sample(kept, k=min(5, len(kept)))

    # Rejected 5: pick clear representatives (worst b6_8, worst b8_11, worst floor, worst flat, low sim)
    audit_rej: list[dict[str, Any]] = []
    used_rej: set[str] = set()
    pick_keys = [
        ("worst_b6_8", lambda x: x["_pre"]["b6_8"]),
        ("worst_b8_11", lambda x: x["_pre"]["b8_11"]),
        ("worst_floor", lambda x: x["_pre"]["floor5"]),
        ("worst_flat", lambda x: x["_pre"]["flat_voiced"]),
        ("lowest_sim", lambda x: -float(x.get("speaker_sim", 1.0))),
    ]
    for label, key_fn in pick_keys:
        cands = [x for x in final_rejected if x["clip_id"] not in used_rej]
        if cands:
            chosen = max(cands, key=key_fn)
            chosen["_audit_tag"] = label
            audit_rej.append(chosen)
            used_rej.add(chosen["clip_id"])

    audit_lines = [
        "# Phase 0 人工抽听对照清单（5 条留存 vs 5 条剔除）",
        "",
        "## A. 留存样本（`audit_samples/kept_5/`，每条提供 `_raw.wav` 与 `_master22k.wav` 对比）",
        "",
        "| 序号 | clip_id | pre b6_8 | post b6_8 | floor5 (dB) | sim | 文本 |",
        "|---|---|---:|---:|---:|---:|---|",
    ]
    for i, it in enumerate(audit_kept, start=1):
        cid = it["clip_id"]
        shutil.copy2(it["_src_wav"], audit_kept_dir / f"{i:02d}_{cid}_raw.wav")
        shutil.copy2(it["_p22"], audit_kept_dir / f"{i:02d}_{cid}_master22k.wav")
        audit_lines.append(
            f"| {i:02d} | `{cid}` | {it['_pre']['b6_8']:.4f} | {it['_post22']['b6_8']:.4f} | "
            f"{it['_pre']['floor5']:.1f} | {it['speaker_sim']:.4f} | {it['raw_text']} |"
        )

    audit_lines += [
        "",
        "## B. 剔除样本（`audit_samples/rejected_5/`，按 5 类典型缺陷各抽 1 条）",
        "",
        "| 序号 | 标签 | clip_id | b6_8 | b8_11 | floor5 (dB) | flat | sim | 剔除原因 | 文本 |",
        "|---|---|---|---:|---:|---:|---:|---:|---|---|",
    ]
    for i, it in enumerate(audit_rej, start=1):
        cid = it["clip_id"]
        tag = it.get("_audit_tag", "rejected")
        shutil.copy2(it["_src_wav"], audit_rej_dir / f"{i:02d}_{tag}_{cid}.wav")
        audit_lines.append(
            f"| {i:02d} | `{tag}` | `{cid}` | {it['_pre']['b6_8']:.4f} | {it['_pre']['b8_11']:.4f} | "
            f"{it['_pre']['floor5']:.1f} | {it['_pre']['flat_voiced']:.5f} | {it['speaker_sim']:.4f} | "
            f"{', '.join(it['_reasons'])} | {it['raw_text']} |"
        )

    (out_dir / "audit_samples" / "audit_index.md").write_text(
        "\n".join(audit_lines) + "\n", encoding="utf-8"
    )

    # 7. Summary report
    def summarize_metric(arr: list[float]) -> dict[str, float]:
        a = np.array(arr, dtype=np.float64)
        return {
            "mean": round(float(a.mean()), 5),
            "p10": round(float(np.percentile(a, 10)), 5),
            "p50": round(float(np.median(a)), 5),
            "p90": round(float(np.percentile(a, 90)), 5),
            "max": round(float(a.max()), 5),
            "min": round(float(a.min()), 5),
        }

    total_dur_min = sum(it["_post22"]["duration_sec"] for it in kept) / 60.0
    post_b68_list = [it["_post22"]["b6_8"] for it in kept]
    post_b811_list = [it["_post22"]["b8_11"] for it in kept]
    tone3_cov = len(final_tone3) / max(1, len(all_tone3))
    normal_cov = len(final_normal) / max(1, len(all_normal))

    report = {
        "source_dir": str(stage3_dir),
        "output_dir": str(out_dir),
        "thresholds": {
            "b6_8_max": args.b68_max,
            "b8_11_max": args.b811_max,
            "floor5_max_db": args.floor5_max,
            "floor10_max_db": args.floor10_max,
            "flat_voiced_max": args.flat_max,
            "speaker_sim_min": args.sim_min,
            "cer_max": args.cer_max,
            "dur_range_sec": [args.dur_min, args.dur_max],
        },
        "counts": {
            "total_input": len(items),
            "primary_kept": len(primary_kept),
            "rare_syllable_recovered": len(recovered),
            "final_kept": len(kept),
            "final_rejected": len(final_rejected),
            "train_count": len(train_items),
            "valid_count": len(valid_items),
        },
        "duration_min": {
            "total_kept": round(total_dur_min, 2),
            "train": round(sum(it["_post22"]["duration_sec"] for it in train_items) / 60.0, 2),
            "valid": round(sum(it["_post22"]["duration_sec"] for it in valid_items) / 60.0, 2),
        },
        "syllable_coverage": {
            "tone3_kept": len(final_tone3),
            "tone3_total": len(all_tone3),
            "tone3_ratio": round(tone3_cov, 4),
            "normal_kept": len(final_normal),
            "normal_total": len(all_normal),
            "normal_ratio": round(normal_cov, 4),
        },
        "reject_reason_counts_overlapping": dict(reject_reason_counts),
        "all_input_pre_stats": {
            "b6_8": summarize_metric([it["_pre"]["b6_8"] for it in items]),
            "b8_11": summarize_metric([it["_pre"]["b8_11"] for it in items]),
            "floor5": summarize_metric([it["_pre"]["floor5"] for it in items]),
            "floor10": summarize_metric([it["_pre"]["floor10"] for it in items]),
            "flat_voiced": summarize_metric([it["_pre"]["flat_voiced"] for it in items]),
        },
        "kept_pre_stats": {
            "b6_8": summarize_metric([it["_pre"]["b6_8"] for it in kept]),
            "b8_11": summarize_metric([it["_pre"]["b8_11"] for it in kept]),
            "floor5": summarize_metric([it["_pre"]["floor5"] for it in kept]),
            "floor10": summarize_metric([it["_pre"]["floor10"] for it in kept]),
            "flat_voiced": summarize_metric([it["_pre"]["flat_voiced"] for it in kept]),
            "speaker_sim": summarize_metric([float(it["speaker_sim"]) for it in kept]),
        },
        "kept_post22_stats": {
            "b4_6": summarize_metric([it["_post22"]["b4_6"] for it in kept]),
            "b6_8": summarize_metric(post_b68_list),
            "b8_11": summarize_metric(post_b811_list),
            "floor5": summarize_metric([it["_post22"]["floor5"] for it in kept]),
            "floor10": summarize_metric([it["_post22"]["floor10"] for it in kept]),
            "flat_voiced": summarize_metric([it["_post22"]["flat_voiced"] for it in kept]),
            "lufs_44k": summarize_metric([it["_post22"]["lufs_44k"] for it in kept]),
            "peak": summarize_metric([it["_post22"]["peak"] for it in kept]),
            "edge_peak_5ms": summarize_metric([it["_post22"]["edge_peak_5ms"] for it in kept]),
        },
        "checklist_pass": {
            "count_650_to_850": 650 <= len(kept) <= 850,
            "duration_ge_48min": total_dur_min >= 48.0,
            "post_mean_b6_8_le_0_026": float(np.mean(post_b68_list)) <= 0.026,
            "post_max_b6_8_le_0_055": float(np.max(post_b68_list)) <= 0.055,
            "tone3_coverage_ge_0_92": tone3_cov >= 0.92,
        },
    }

    report_path = out_dir / "clean_report.json"
    report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    # 8. Pack distill_corpus_v2_clean.tar.gz (exclude audit_samples to keep training archive lean? Or include manifests+wavs+report)
    tar_path = args.root / f"{args.out_name}.tar.gz"
    if not args.no_tar:
        print(f"[Phase 0] Packing {tar_path} ...", flush=True)
        with tarfile.open(tar_path, "w:gz") as tf:
            for item_name in [
                "train_manifest.jsonl",
                "valid_manifest.jsonl",
                "clean_report.json",
                "wavs_22k",
                "wavs_44k",
            ]:
                p = out_dir / item_name
                tf.add(p, arcname=f"{args.out_name}/{item_name}")
        print(
            f"[Phase 0] Packed {tar_path} ({tar_path.stat().st_size / (1024*1024):.2f} MB)",
            flush=True,
        )

    print("[Phase 0] Summary:", json.dumps(report["counts"], ensure_ascii=False))
    print("[Phase 0] Duration (min):", json.dumps(report["duration_min"], ensure_ascii=False))
    print("[Phase 0] Syllable coverage:", json.dumps(report["syllable_coverage"], ensure_ascii=False))
    print("[Phase 0] Post-22k b6_8:", json.dumps(report["kept_post22_stats"]["b6_8"], ensure_ascii=False))
    print("[Phase 0] Post-22k b8_11:", json.dumps(report["kept_post22_stats"]["b8_11"], ensure_ascii=False))
    print("[Phase 0] Checklist:", json.dumps(report["checklist_pass"], ensure_ascii=False))


if __name__ == "__main__":
    main()
