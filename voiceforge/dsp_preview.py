#!/usr/bin/env python3
"""Phase 0.4: Audiobook DSP post-processing chain prototype (1:1 Kotlin Biquad mirror).

Implements the exact causal Direct Form II Transposed Biquad chain planned for
Android `AudioDspPostProcessor.kt`:
  1. HPF (80 Hz, Q=0.707)
  2. Warmth Peaking EQ (280 Hz, +1.0..+1.5 dB, Q=1.0)
  3. Dynamic De-esser (6,500 Hz bandpass sidechain, Q=1.8, 3ms/40ms envelope)
  4. Air Roll-off High-Shelf (7,500..8,000 Hz, -2.5..-5.0 dB, Q=0.707)
  5. Broadcast loudness alignment (-18.0 LUFS) + tanh soft limiter (ceiling=0.94)

Running this script produces loudness-matched raw vs preset WAVs for headphone
and speaker AB comparison so the user can lock the final Android DSP curve.
"""

from __future__ import annotations

import argparse
import json
import math
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any

import numpy as np
import pyloudnorm as pyln
import scipy.signal as ss
import soundfile as sf

from voiceforge.paths import get_voice_root

DEFAULT_ROOT = get_voice_root()


@dataclass(frozen=True)
class DspPreset:
    name: str
    label: str
    hpf_hz: float = 80.0
    hpf_q: float = 0.707
    warmth_hz: float = 280.0
    warmth_gain_db: float = 1.3
    warmth_q: float = 1.0
    deess_hz: float = 6500.0
    deess_q: float = 1.8
    deess_thresh_db: float = -24.0  # relative to full scale after nominal pre-gain, or dynamic offset
    deess_dynamic_offset_db: float = 5.5
    deess_max_reduction_db: float = 3.5
    deess_ratio: float = 3.0
    deess_attack_ms: float = 3.0
    deess_release_ms: float = 40.0
    hs_hz: float = 7800.0
    hs_gain_db: float = -4.5
    hs_q: float = 0.707
    target_lufs: float = -18.0
    soft_knee: float = 0.88
    soft_ceiling: float = 0.94
    bypass_eq_deess: bool = False


PRESETS: dict[str, DspPreset] = {
    "00_raw_lufs18": DspPreset(
        name="00_raw_lufs18",
        label="原始直出（仅响度对齐 -18 LUFS 供公平 A/B 对比）",
        bypass_eq_deess=True,
    ),
    "01_warm_guard_7800": DspPreset(
        name="01_warm_guard_7800",
        label="温润护耳（企划书默认：280Hz +1.3dB / De-ess -3.5dB / 7.8kHz -4.5dB）",
        warmth_gain_db=1.3,
        deess_max_reduction_db=3.5,
        hs_hz=7800.0,
        hs_gain_db=-4.5,
    ),
    "02_warm_soft_7500": DspPreset(
        name="02_warm_soft_7500",
        label="极柔伴眠（更暖更柔：280Hz +1.5dB / De-ess -4.0dB / 7.5kHz -5.0dB）",
        warmth_gain_db=1.5,
        deess_max_reduction_db=4.0,
        hs_hz=7500.0,
        hs_gain_db=-5.0,
    ),
    "03_clear_bright_8000": DspPreset(
        name="03_clear_bright_8000",
        label="清晰明亮（清亮档：280Hz +1.0dB / De-ess -2.5dB / 8.0kHz -2.5dB）",
        warmth_gain_db=1.0,
        deess_max_reduction_db=2.5,
        hs_hz=8000.0,
        hs_gain_db=-2.5,
    ),
}


def biquad_hpf(fc: float, q: float, sr: int) -> tuple[np.ndarray, np.ndarray]:
    w0 = 2.0 * math.pi * fc / sr
    c = math.cos(w0)
    alpha = math.sin(w0) / (2.0 * q)
    b0 = (1.0 + c) * 0.5
    b1 = -(1.0 + c)
    b2 = (1.0 + c) * 0.5
    a0 = 1.0 + alpha
    a1 = -2.0 * c
    a2 = 1.0 - alpha
    return np.array([b0 / a0, b1 / a0, b2 / a0]), np.array([1.0, a1 / a0, a2 / a0])


def biquad_peaking(fc: float, gain_db: float, q: float, sr: int) -> tuple[np.ndarray, np.ndarray]:
    A = 10.0 ** (gain_db / 40.0)
    w0 = 2.0 * math.pi * fc / sr
    c = math.cos(w0)
    alpha = math.sin(w0) / (2.0 * q)
    b0 = 1.0 + alpha * A
    b1 = -2.0 * c
    b2 = 1.0 - alpha * A
    a0 = 1.0 + alpha / A
    a1 = -2.0 * c
    a2 = 1.0 - alpha / A
    return np.array([b0 / a0, b1 / a0, b2 / a0]), np.array([1.0, a1 / a0, a2 / a0])


def biquad_bandpass_csg(fc: float, q: float, sr: int) -> tuple[np.ndarray, np.ndarray]:
    """Constant 0 dB peak gain bandpass (Audio EQ Cookbook) for de-esser sidechain."""
    w0 = 2.0 * math.pi * fc / sr
    c = math.cos(w0)
    alpha = math.sin(w0) / (2.0 * q)
    b0 = alpha
    b1 = 0.0
    b2 = -alpha
    a0 = 1.0 + alpha
    a1 = -2.0 * c
    a2 = 1.0 - alpha
    return np.array([b0 / a0, b1 / a0, b2 / a0]), np.array([1.0, a1 / a0, a2 / a0])


def biquad_high_shelf(fc: float, gain_db: float, q: float, sr: int) -> tuple[np.ndarray, np.ndarray]:
    A = 10.0 ** (gain_db / 40.0)
    w0 = 2.0 * math.pi * fc / sr
    c = math.cos(w0)
    alpha = math.sin(w0) / (2.0 * q)
    sq = math.sqrt(A)
    b0 = A * ((A + 1.0) + (A - 1.0) * c + 2.0 * sq * alpha)
    b1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * c)
    b2 = A * ((A + 1.0) + (A - 1.0) * c - 2.0 * sq * alpha)
    a0 = (A + 1.0) - (A - 1.0) * c + 2.0 * sq * alpha
    a1 = 2.0 * ((A - 1.0) - (A + 1.0) * c)
    a2 = (A + 1.0) - (A - 1.0) * c - 2.0 * sq * alpha
    return np.array([b0 / a0, b1 / a0, b2 / a0]), np.array([1.0, a1 / a0, a2 / a0])


def apply_causal_deesser(y: np.ndarray, sr: int, preset: DspPreset) -> np.ndarray:
    """Causal Biquad bandpass sidechain de-esser (directly translatable to Kotlin)."""
    if preset.deess_hz >= sr * 0.45:
        return y
    b_bp, a_bp = biquad_bandpass_csg(preset.deess_hz, preset.deess_q, sr)
    sib = ss.lfilter(b_bp, a_bp, y.astype(np.float64))

    # Compute chunked 2 ms RMS envelope (matches Kotlin block processing)
    hop = max(1, int(sr * 0.002))
    n = len(sib)
    n_frames = max(1, (n + hop - 1) // hop)
    padded = np.pad(sib, (0, n_frames * hop - n))
    frame_rms = np.sqrt(np.mean(padded.reshape(n_frames, hop) ** 2, axis=1) + 1e-12)

    fps = sr / float(hop)
    a_att = math.exp(-1.0 / max(1e-6, (preset.deess_attack_ms / 1000.0) * fps))
    a_rel = math.exp(-1.0 / max(1e-6, (preset.deess_release_ms / 1000.0) * fps))
    env = np.empty_like(frame_rms)
    cur = float(frame_rms[0])
    for i, val in enumerate(frame_rms):
        if val > cur:
            cur = a_att * cur + (1.0 - a_att) * val
        else:
            cur = a_rel * cur + (1.0 - a_rel) * val
        env[i] = cur

    env_db = 20.0 * np.log10(env + 1e-12)
    full_pad = np.pad(y.astype(np.float64), (0, n_frames * hop - n))
    full_db = 20.0 * np.log10(
        np.sqrt(np.mean(full_pad.reshape(n_frames, hop) ** 2, axis=1) + 1e-12)
    )
    active = full_db > (float(np.max(full_db)) - 30.0)
    if not np.any(active):
        return y

    thresh_db = float(np.median(env_db[active])) + preset.deess_dynamic_offset_db
    over = np.maximum(0.0, env_db - thresh_db)
    gr_db = np.clip(over * (1.0 - 1.0 / preset.deess_ratio), 0.0, preset.deess_max_reduction_db)
    gain_frames = 10.0 ** (-gr_db / 20.0)

    sample_x = np.arange(n, dtype=np.float64)
    frame_x = np.arange(n_frames, dtype=np.float64) * hop
    gain = np.interp(sample_x, frame_x, gain_frames)

    out = y.astype(np.float64) - (1.0 - gain) * sib
    return out.astype(np.float32)


def soft_limit_tanh(y: np.ndarray, knee: float = 0.88, ceiling: float = 0.94) -> np.ndarray:
    abs_y = np.abs(y)
    over = abs_y > knee
    if not np.any(over):
        return y
    headroom = ceiling - knee
    out = y.copy()
    out[over] = np.sign(y[over]) * (knee + headroom * np.tanh((abs_y[over] - knee) / headroom))
    return out


def apply_dsp_chain(y: np.ndarray, sr: int, preset: DspPreset) -> np.ndarray:
    if y.ndim > 1:
        y = y.mean(axis=1)
    x = y.astype(np.float64, copy=True)

    if not preset.bypass_eq_deess:
        # 1. HPF (80 Hz)
        b, a = biquad_hpf(preset.hpf_hz, preset.hpf_q, sr)
        x = ss.lfilter(b, a, x)
        # 2. Warmth Peaking EQ (280 Hz)
        b, a = biquad_peaking(preset.warmth_hz, preset.warmth_gain_db, preset.warmth_q, sr)
        x = ss.lfilter(b, a, x)
        # 3. Dynamic De-esser (6.5 kHz)
        x = apply_causal_deesser(x.astype(np.float32), sr, preset).astype(np.float64)
        # 4. Air Roll-off High-Shelf (7.5-8.0 kHz)
        hs_fc = min(preset.hs_hz, sr * 0.44)
        b, a = biquad_high_shelf(hs_fc, preset.hs_gain_db, preset.hs_q, sr)
        x = ss.lfilter(b, a, x)

    # 5. Loudness alignment (-18.0 LUFS) + tanh soft limiter (0.94)
    meter = pyln.Meter(sr)
    lufs = float(meter.integrated_loudness(x))
    if math.isfinite(lufs):
        x = x * (10.0 ** ((preset.target_lufs - lufs) / 20.0))
    x = soft_limit_tanh(x.astype(np.float32), knee=preset.soft_knee, ceiling=preset.soft_ceiling)
    return x.astype(np.float32)


def band_stats(y: np.ndarray, sr: int) -> dict[str, float]:
    nperseg = 1024 if sr <= 24000 else 2048
    f, _, Z = ss.stft(y, sr, nperseg=nperseg, noverlap=int(nperseg * 0.75))
    P = np.abs(Z) ** 2
    tot = float(P.sum()) + 1e-12
    b = lambda lo, hi: float(P[(f >= lo) & (f < hi)].sum() / tot)
    meter = pyln.Meter(sr)
    lufs = float(meter.integrated_loudness(y.astype(np.float64)))
    return {
        "b4_6": round(b(4000.0, 6000.0), 5),
        "b6_8": round(b(6000.0, 8000.0), 5),
        "b8_11": round(b(8000.0, 11025.0), 5),
        "lufs": round(lufs, 2),
        "peak": round(float(np.max(np.abs(y))), 4),
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Generate Phase 0.4 audiobook DSP preview WAVs")
    parser.add_argument("--root", type=Path, default=DEFAULT_ROOT)
    parser.add_argument("--out-dir", type=Path, default=None)
    args = parser.parse_args()

    out_dir = args.out_dir or (args.root / "dsp_preview_v0")
    out_dir.mkdir(parents=True, exist_ok=True)

    clips_raw = args.root / "distill_corpus" / "stage3" / "clips"
    clips_clean = args.root / "distill_corpus_v2_clean" / "wavs_22k"
    v3_wavs = args.root / "distill_corpus_v3_refA_24k" / "wavs_24k"

    sources: list[tuple[str, str, Path]] = []
    if v3_wavs.exists():
        for idx, wp in enumerate(sorted(v3_wavs.glob("*.wav"))[:5], 1):
            sources.append((f"S{idx}_{wp.stem}", f"Corpus sample {wp.name}", wp))
    elif clips_raw.exists():
        for idx, wp in enumerate(sorted(clips_raw.glob("*.wav"))[:5], 1):
            sources.append((f"S{idx}_{wp.stem}", f"Raw sample {wp.name}", wp))
            cp = clips_clean / wp.name
            if cp.exists():
                sources.append((f"S{idx}_{wp.stem}_clean", f"Mastered sample {wp.name}", cp))

    summary: dict[str, Any] = {
        "presets": {k: asdict(v) for k, v in PRESETS.items()},
        "results": [],
    }
    md_lines = [
        "# Phase 0.4 有声书端侧 DSP 润色链对比试听清单",
        "",
        "所有对比文件均已对齐至 **`-18.0 LUFS`**（移动端有声书黄金响度），确保戴耳机 / 手机外放 A/B 盲听不受音量大小误导。",
        "",
        "## 候选预设说明",
        "",
    ]
    for p in PRESETS.values():
        md_lines.append(f"- **`{p.name}`**：{p.label}")
    md_lines += [
        "",
        "## 频谱指标对比总表",
        "",
        "| 样本 | 预设 | 4–6 kHz | 6–8 kHz（刺耳） | 8–11 kHz（沙沙） | LUFS | Peak | 文件 |",
        "|---|---|---:|---:|---:|---:|---:|---|",
    ]

    for sid, desc, wav_path in sources:
        if not wav_path.exists():
            continue
        y, sr = sf.read(wav_path, dtype="float32")
        sub = out_dir / sid
        sub.mkdir(parents=True, exist_ok=True)
        row_entry: dict[str, Any] = {"sample_id": sid, "description": desc, "sr": sr, "presets": {}}
        for pname, preset in PRESETS.items():
            out_y = apply_dsp_chain(y, sr, preset)
            out_wav = sub / f"{sid}__{pname}.wav"
            sf.write(out_wav, out_y, sr, subtype="PCM_16")
            st = band_stats(out_y, sr)
            row_entry["presets"][pname] = {"file": str(out_wav), **st}
            md_lines.append(
                f"| `{sid}` | `{pname}` | {st['b4_6']*100:.2f}% | **{st['b6_8']*100:.2f}%** | "
                f"{st['b8_11']*100:.2f}% | {st['lufs']:.1f} | {st['peak']:.3f} | `{out_wav.name}` |"
            )
        summary["results"].append(row_entry)

    (out_dir / "dsp_preview_report.json").write_text(
        json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    (out_dir / "dsp_preview_report.md").write_text("\n".join(md_lines) + "\n", encoding="utf-8")
    print(f"[DSP Preview] Generated {len(summary['results'])} x {len(PRESETS)} preview WAVs in {out_dir}")


if __name__ == "__main__":
    main()
