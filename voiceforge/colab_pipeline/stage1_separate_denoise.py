#!/usr/bin/env python3
"""Stage 1: Extract full-band audio, separate BGM via Demucs htdemucs on GPU, HPF 80Hz, resample to 22050Hz, -23 LUFS."""

from __future__ import annotations

import argparse
import json
import subprocess
from pathlib import Path
from typing import Any

import numpy as np
import pyloudnorm as pyln
import soundfile as sf
import torch
from demucs.apply import apply_model
from demucs.pretrained import get_model
from scipy.signal import butter, resample_poly, sosfiltfilt

SUPPORTED_EXTS = {".m4a", ".mp4", ".mov", ".mp3", ".wav", ".flac", ".aac", ".ogg"}
DEMUCS_SR = 44100
TARGET_SR = 22050


def log(msg: str) -> None:
    print(f"[Stage 1] {msg}", flush=True)


def decode_audio_44k_stereo(path: Path) -> np.ndarray:
    """Decode any media file to float32 stereo (2, N) at 44.1 kHz via ffmpeg."""
    cmd = [
        "ffmpeg",
        "-v",
        "error",
        "-nostdin",
        "-i",
        str(path),
        "-vn",
        "-ac",
        "2",
        "-ar",
        str(DEMUCS_SR),
        "-f",
        "f32le",
        "pipe:1",
    ]
    proc = subprocess.run(cmd, capture_output=True, check=True)
    pcm = np.frombuffer(proc.stdout, dtype=np.float32)
    if pcm.size == 0:
        return np.zeros((2, 0), dtype=np.float32)
    frames = pcm.size // 2
    return pcm[: frames * 2].reshape(frames, 2).T.copy()


def normalize_lufs(audio: np.ndarray, sr: int, target_lufs: float = -23.0) -> np.ndarray:
    if audio.size == 0:
        return audio
    peak = float(np.max(np.abs(audio)))
    if peak < 1e-6:
        return audio
    meter = pyln.Meter(sr)
    if len(audio) >= int(sr * 0.5):
        try:
            loudness = float(meter.integrated_loudness(audio.astype(np.float64)))
            if np.isfinite(loudness) and loudness > -70.0:
                audio = pyln.normalize.loudness(audio.astype(np.float64), loudness, target_lufs).astype(np.float32)
        except Exception:
            pass
    peak = float(np.max(np.abs(audio)))
    if peak > 0.92:
        audio = audio * (0.92 / peak)
    return audio.astype(np.float32)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--raw-dir", required=True)
    parser.add_argument("--out-dir", required=True)
    parser.add_argument("--skip-if-done", action="store_true")
    args = parser.parse_args()

    raw_dir = Path(args.raw_dir)
    out_dir = Path(args.out_dir)
    done_file = out_dir / "stage1.done"
    if args.skip_if_done and done_file.exists():
        log("stage1.done exists; skipping Stage 1.")
        return

    vocals_dir = out_dir / "vocals"
    accomp_dir = out_dir / "accompaniment"
    vocals_dir.mkdir(parents=True, exist_ok=True)
    accomp_dir.mkdir(parents=True, exist_ok=True)

    files = sorted(
        p for p in raw_dir.iterdir() if p.is_file() and p.suffix.lower() in SUPPORTED_EXTS
    )
    if not files:
        raise RuntimeError(f"No media files found in {raw_dir}")

    log(f"Found {len(files)} media files. Loading Demucs htdemucs on CUDA...")
    device = "cuda" if torch.cuda.is_available() else "cpu"
    model = get_model("htdemucs")
    model.to(device)
    model.eval()
    vocals_idx = model.sources.index("vocals")
    hpf_sos = butter(4, 80.0, btype="highpass", fs=DEMUCS_SR, output="sos")

    stats: list[dict[str, Any]] = []
    total_orig_sec = 0.0

    for idx, src_path in enumerate(files, start=1):
        stem = f"{idx:03d}_{src_path.stem[:48]}"
        # Sanitize filename stem
        safe_stem = "".join(c if c.isalnum() or c in "-_" else "_" for c in stem)
        vocal_out = vocals_dir / f"{safe_stem}.wav"
        accomp_out = accomp_dir / f"{safe_stem}.wav"

        audio_stereo = decode_audio_44k_stereo(src_path)
        dur_sec = audio_stereo.shape[1] / float(DEMUCS_SR)
        total_orig_sec += dur_sec
        if audio_stereo.shape[1] < DEMUCS_SR:
            log(f"[{idx}/{len(files)}] Skipping <1s file: {src_path.name}")
            continue

        mix_tensor = torch.from_numpy(audio_stereo).unsqueeze(0).to(device)
        with torch.no_grad():
            sources = apply_model(
                model,
                mix_tensor,
                shifts=1,
                split=True,
                overlap=0.25,
                progress=False,
                device=device,
            )[0]  # (num_sources, 2, N)

        vocals_st = sources[vocals_idx].cpu().numpy()
        other_indices = [i for i in range(len(model.sources)) if i != vocals_idx]
        accomp_st = sources[other_indices].sum(dim=0).cpu().numpy()

        vocals_mono_44k = vocals_st.mean(axis=0).astype(np.float64)
        accomp_mono_44k = accomp_st.mean(axis=0).astype(np.float64)

        # 80 Hz high-pass on vocals to clean mic rumble / sub-bass leak
        vocals_mono_44k = sosfiltfilt(hpf_sos, vocals_mono_44k)

        # Exact 2:1 anti-aliased decimation 44.1 kHz -> 22.05 kHz
        vocals_22k = resample_poly(vocals_mono_44k, 1, 2).astype(np.float32)
        accomp_22k = resample_poly(accomp_mono_44k, 1, 2).astype(np.float32)

        # Measure raw vocal/accompaniment RMS ratio before LUFS normalization
        v_rms = float(np.sqrt(np.mean(vocals_22k ** 2) + 1e-12))
        a_rms = float(np.sqrt(np.mean(accomp_22k ** 2) + 1e-12))
        v_to_a_db = 20.0 * np.log10(max(v_rms, 1e-6) / max(a_rms, 1e-6))

        vocals_norm_22k = normalize_lufs(vocals_22k, TARGET_SR, target_lufs=-23.0)
        # Scale accompaniment by exact same gain if desired, or keep raw 22k level scaled only by peak clamp
        sf.write(vocal_out, vocals_norm_22k, TARGET_SR, subtype="PCM_16")
        sf.write(accomp_out, np.clip(accomp_22k, -1.0, 1.0), TARGET_SR, subtype="PCM_16")

        stats.append(
            {
                "index": idx,
                "source_file": src_path.name,
                "stem": safe_stem,
                "duration_sec": round(dur_sec, 2),
                "vocal_rms": round(v_rms, 5),
                "accomp_rms": round(a_rms, 5),
                "vocal_to_bgm_db": round(float(v_to_a_db), 2),
                "vocal_wav": str(vocal_out),
                "accomp_wav": str(accomp_out),
            }
        )
        log(
            f"[{idx}/{len(files)}] {src_path.name[:42]} | {dur_sec:.1f}s | "
            f"vocal/BGM={v_to_a_db:+.1f} dB"
        )

    summary = {
        "input_files": len(files),
        "processed_files": len(stats),
        "total_duration_min": round(total_orig_sec / 60.0, 2),
        "files": stats,
    }
    (out_dir / "stage1_stats.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    done_file.write_text("ok\n", encoding="utf-8")
    log(f"Stage 1 complete: {len(stats)} files, total {total_orig_sec / 60.0:.2f} min.")


if __name__ == "__main__":
    main()
