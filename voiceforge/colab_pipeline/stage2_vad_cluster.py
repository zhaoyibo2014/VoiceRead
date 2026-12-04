#!/usr/bin/env python3
"""Stage 2: Silero VAD sentence segmentation, SNR/clip/BGM filtering, and 3D-Speaker main-speaker clustering."""

from __future__ import annotations

import argparse
import json
import math
from pathlib import Path
from typing import Any

import numpy as np
import pyloudnorm as pyln
import sherpa_onnx
import soundfile as sf
from scipy.signal import resample_poly

TARGET_SR = 22050
VAD_SR = 16000
MIN_CLIP_SEC = 1.8
MAX_CLIP_SEC = 10.5
HARD_MAX_SEC = 12.0


def log(msg: str) -> None:
    print(f"[Stage 2] {msg}", flush=True)


def run_silero_vad(audio_16k: np.ndarray, vad_onnx: Path) -> list[tuple[float, float]]:
    cfg = sherpa_onnx.VadModelConfig()
    cfg.silero_vad.model = str(vad_onnx)
    cfg.silero_vad.threshold = 0.45
    cfg.silero_vad.min_silence_duration = 0.28
    cfg.silero_vad.min_speech_duration = 0.25
    cfg.silero_vad.max_speech_duration = 15.0
    cfg.silero_vad.window_size = 512
    cfg.sample_rate = VAD_SR

    vad = sherpa_onnx.VoiceActivityDetector(cfg, buffer_size_in_seconds=60.0)
    win = 512
    segments: list[tuple[float, float]] = []

    def _drain() -> None:
        while not vad.empty():
            seg = vad.front
            s = seg.start / float(VAD_SR)
            e = (seg.start + len(seg.samples)) / float(VAD_SR)
            vad.pop()
            if e > s:
                segments.append((s, e))

    for offset in range(0, len(audio_16k), win):
        chunk = audio_16k[offset : offset + win]
        if len(chunk) < win:
            chunk = np.pad(chunk, (0, win - len(chunk)))
        vad.accept_waveform(chunk)
        _drain()
    vad.flush()
    _drain()
    return segments


def _find_energy_valley(audio_22k: np.ndarray, start_sec: float, end_sec: float) -> float:
    """Find lowest-RMS 40 ms pause near the middle (40%..75%) of a long span."""
    s_idx = int(start_sec * TARGET_SR)
    e_idx = min(len(audio_22k), int(end_sec * TARGET_SR))
    seg = audio_22k[s_idx:e_idx]
    if len(seg) < TARGET_SR * 4:
        return (start_sec + end_sec) * 0.5
    lo = int(len(seg) * 0.40)
    hi = int(len(seg) * 0.75)
    win = int(0.04 * TARGET_SR)
    step = int(0.01 * TARGET_SR)
    best_pos = (lo + hi) // 2
    best_e = float("inf")
    for pos in range(lo, max(lo + 1, hi - win), step):
        e = float(np.mean(seg[pos : pos + win] ** 2))
        if e < best_e:
            best_e = e
            best_pos = pos + win // 2
    return start_sec + best_pos / float(TARGET_SR)


def build_utterance_spans(
    vad_segments: list[tuple[float, float]],
    audio_22k: np.ndarray,
    total_dur: float,
) -> list[tuple[float, float]]:
    if not vad_segments:
        return []

    # Step 1: Merge close speech segments if total merged span stays <= MAX_CLIP_SEC
    merged: list[list[float]] = []
    for s, e in vad_segments:
        if not merged:
            merged.append([s, e])
            continue
        gap = s - merged[-1][1]
        if gap <= 0.35 and (e - merged[-1][0]) <= MAX_CLIP_SEC:
            merged[-1][1] = max(merged[-1][1], e)
        else:
            merged.append([s, e])

    # Step 2: Split any single span > MAX_CLIP_SEC at energy valleys
    spans: list[tuple[float, float]] = []
    queue = [(float(s), float(e)) for s, e in merged]
    while queue:
        s, e = queue.pop(0)
        dur = e - s
        if dur < MIN_CLIP_SEC:
            continue
        if dur <= HARD_MAX_SEC:
            spans.append((max(0.0, s), min(total_dur, e)))
        else:
            split_t = _find_energy_valley(audio_22k, s, min(e, s + MAX_CLIP_SEC))
            if split_t - s >= MIN_CLIP_SEC:
                spans.append((s, split_t))
            if e - split_t >= MIN_CLIP_SEC:
                queue.insert(0, (split_t, e))
    return spans


def estimate_file_noise_floor_db(audio: np.ndarray, sr: int) -> float:
    frame = int(0.025 * sr)
    hop = int(0.010 * sr)
    if len(audio) < frame * 4:
        return -60.0
    energies = []
    for i in range(0, len(audio) - frame, hop):
        rms = float(np.sqrt(np.mean(audio[i : i + frame] ** 2) + 1e-12))
        energies.append(20.0 * np.log10(max(rms, 1e-7)))
    return float(np.percentile(np.asarray(energies, dtype=np.float64), 5))


def estimate_clip_snr_db(clip: np.ndarray, sr: int, file_noise_db: float) -> float:
    frame = int(0.025 * sr)
    hop = int(0.010 * sr)
    if len(clip) < frame * 4:
        return 0.0
    energies = []
    for i in range(0, len(clip) - frame, hop):
        rms = float(np.sqrt(np.mean(clip[i : i + frame] ** 2) + 1e-12))
        energies.append(20.0 * np.log10(max(rms, 1e-7)))
    arr = np.asarray(energies, dtype=np.float64)
    p75 = float(np.percentile(arr, 75))
    clip_p5 = float(np.percentile(arr, 5))
    noise_ref = min(file_noise_db, clip_p5)
    return max(0.0, p75 - noise_ref)


def polish_clip_22k(clip: np.ndarray) -> np.ndarray:
    if len(clip) == 0:
        return clip
    fade = min(int(0.010 * TARGET_SR), len(clip) // 4)
    if fade > 0:
        clip = clip.copy()
        clip[:fade] *= np.linspace(0.0, 1.0, fade, dtype=np.float32)
        clip[-fade:] *= np.linspace(1.0, 0.0, fade, dtype=np.float32)
    # 25 ms clean silence pad at both ends for Matcha alignment without smearing onsets
    pad = np.zeros(int(0.025 * TARGET_SR), dtype=np.float32)
    out = np.concatenate([pad, clip, pad])
    meter = pyln.Meter(TARGET_SR)
    try:
        loud = float(meter.integrated_loudness(out.astype(np.float64)))
        if np.isfinite(loud) and loud > -70.0:
            out = pyln.normalize.loudness(out.astype(np.float64), loud, -23.0).astype(np.float32)
    except Exception:
        pass
    peak = float(np.max(np.abs(out)))
    if peak > 0.92:
        out *= 0.92 / peak
    return out.astype(np.float32)


def extract_speaker_embedding(
    extractor: sherpa_onnx.SpeakerEmbeddingExtractor,
    audio_16k: np.ndarray,
) -> np.ndarray:
    stream = extractor.create_stream()
    stream.accept_waveform(sample_rate=VAD_SR, waveform=audio_16k.tolist())
    stream.input_finished()
    if not extractor.is_ready(stream):
        raise RuntimeError("Speaker embedding stream not ready")
    emb = np.asarray(extractor.compute(stream), dtype=np.float32)
    norm = float(np.linalg.norm(emb))
    if norm > 0:
        emb /= norm
    return emb


def compute_main_speaker_centroid(embeddings: np.ndarray, durations: np.ndarray) -> np.ndarray:
    """Find densest speaker cluster core (weighted by duration) and refine centroid."""
    sims = embeddings @ embeddings.T
    # Count weighted neighbor support at >= 0.72 similarity
    support = ((sims >= 0.72).astype(np.float32) * durations[None, :]).sum(axis=1)
    anchor_idx = int(np.argmax(support))
    core_mask = sims[anchor_idx] >= 0.72
    centroid = (embeddings[core_mask] * durations[core_mask, None]).sum(axis=0)
    centroid /= max(float(np.linalg.norm(centroid)), 1e-8)

    # One refinement pass on tight >= 0.74 members
    sim_to_c = embeddings @ centroid
    tight_mask = sim_to_c >= 0.74
    if np.any(tight_mask):
        centroid = (embeddings[tight_mask] * durations[tight_mask, None]).sum(axis=0)
        centroid /= max(float(np.linalg.norm(centroid)), 1e-8)
    return centroid.astype(np.float32)


def _extract_raw_ref_candidates(
    kept_items: list[dict[str, Any]],
    s1_files: list[dict[str, Any]],
    raw_dir: Path | None,
    out_dir: Path,
    max_candidates: int = 25,
) -> list[dict[str, Any]]:
    """Extract top un-Demucs'd 24 kHz reference candidates from cleanest high-vocal-to-BGM source files."""
    import subprocess
    import tempfile

    ref_dir = out_dir / "ref_candidates"
    ref_dir.mkdir(parents=True, exist_ok=True)

    s1_by_stem = {item["stem"]: item for item in s1_files}
    by_stem: dict[str, list[dict[str, Any]]] = {}
    for item in kept_items:
        by_stem.setdefault(item["source_stem"], []).append(item)

    # Prefer clean source files (>= 18 dB vocal-to-BGM), relaxing only if none meet 18 dB
    clean_stems = {
        stem for stem, fitem in s1_by_stem.items() if float(fitem.get("vocal_to_bgm_db", 0.0)) >= 18.0
    }
    if not clean_stems:
        top_stems = sorted(
            s1_files,
            key=lambda x: float(x.get("vocal_to_bgm_db", 0.0)),
            reverse=True,
        )[:5]
        clean_stems = {item["stem"] for item in top_stems}

    windows: list[dict[str, Any]] = []
    for stem, group in by_stem.items():
        if stem not in clean_stems:
            continue
        file_vbgm = float(s1_by_stem[stem].get("vocal_to_bgm_db", 0.0))
        group_sorted = sorted(group, key=lambda x: float(x["start_sec"]))

        # Individual clips between 4.2s and 9.5s (trim end to <= 9.0s)
        for it in group_sorted:
            s_sec = float(it["start_sec"])
            e_sec = min(float(it["end_sec"]), s_sec + 9.0)
            dur = e_sec - s_sec
            if 4.2 <= dur <= 9.2:
                score = (
                    float(it["speaker_sim"])
                    + 0.015 * min(float(it["snr_db"]), 35.0)
                    + 0.012 * min(file_vbgm, 45.0)
                    + (0.05 if 5.0 <= dur <= 8.5 else 0.0)
                )
                windows.append(
                    {
                        "source_stem": stem,
                        "source_file": it["source_file"],
                        "start_sec": round(s_sec, 3),
                        "end_sec": round(e_sec, 3),
                        "duration_sec": round(dur, 3),
                        "speaker_sim": float(it["speaker_sim"]),
                        "snr_db": float(it["snr_db"]),
                        "vocal_to_bgm_db": round(file_vbgm, 2),
                        "clip_wav_fallback": it["wav_path"],
                        "_score": score,
                    }
                )

        # Merge adjacent same-file clips when gap <= 1.2s to form 5.0..9.0s windows
        for i in range(len(group_sorted) - 1):
            a, b = group_sorted[i], group_sorted[i + 1]
            gap = float(b["start_sec"]) - float(a["end_sec"])
            if 0.0 <= gap <= 1.2:
                s_sec = float(a["start_sec"])
                e_sec = min(float(b["end_sec"]), s_sec + 9.0)
                dur = e_sec - s_sec
                if 5.0 <= dur <= 9.2:
                    min_sim = min(float(a["speaker_sim"]), float(b["speaker_sim"]))
                    min_snr = min(float(a["snr_db"]), float(b["snr_db"]))
                    score = (
                        min_sim
                        + 0.015 * min(min_snr, 35.0)
                        + 0.012 * min(file_vbgm, 45.0)
                        + 0.05
                    )
                    windows.append(
                        {
                            "source_stem": stem,
                            "source_file": a["source_file"],
                            "start_sec": round(s_sec, 3),
                            "end_sec": round(e_sec, 3),
                            "duration_sec": round(dur, 3),
                            "speaker_sim": min_sim,
                            "snr_db": min_snr,
                            "vocal_to_bgm_db": round(file_vbgm, 2),
                            "clip_wav_fallback": a["wav_path"],
                            "_score": score,
                        }
                    )

    if not windows:
        # Fallback: take top kept clips regardless of duration
        for it in sorted(kept_items, key=lambda x: float(x["speaker_sim"]), reverse=True)[:max_candidates]:
            windows.append(
                {
                    "source_stem": it["source_stem"],
                    "source_file": it["source_file"],
                    "start_sec": float(it["start_sec"]),
                    "end_sec": float(it["end_sec"]),
                    "duration_sec": float(it["duration_sec"]),
                    "speaker_sim": float(it["speaker_sim"]),
                    "snr_db": float(it["snr_db"]),
                    "vocal_to_bgm_db": float(s1_by_stem.get(it["source_stem"], {}).get("vocal_to_bgm_db", 0.0)),
                    "clip_wav_fallback": it["wav_path"],
                    "_score": float(it["speaker_sim"]),
                }
            )

    windows.sort(key=lambda w: w["_score"], reverse=True)
    # Deduplicate overlapping windows in same source file
    chosen: list[dict[str, Any]] = []
    for w in windows:
        if any(
            c["source_stem"] == w["source_stem"]
            and not (w["end_sec"] <= c["start_sec"] or w["start_sec"] >= c["end_sec"])
            for c in chosen
        ):
            continue
        chosen.append(w)
        if len(chosen) >= max_candidates:
            break

    results: list[dict[str, Any]] = []
    with tempfile.TemporaryDirectory(prefix="vf_ref24k_") as tmpd:
        decoded_cache: dict[str, tuple[np.ndarray, int]] = {}
        tmp_path = Path(tmpd)
        for rank, w in enumerate(chosen, start=1):
            raw_src = (raw_dir / w["source_file"]) if (raw_dir and raw_dir.is_dir()) else None
            use_raw = raw_src is not None and raw_src.is_file()
            audio_24k: np.ndarray | None = None
            fallback_used = False

            if use_raw:
                key = str(raw_src)
                if key not in decoded_cache:
                    wav_tmp = tmp_path / f"{w['source_stem']}_24k.wav"
                    subprocess.run(
                        [
                            "ffmpeg",
                            "-y",
                            "-v",
                            "error",
                            "-i",
                            key,
                            "-ar",
                            "24000",
                            "-ac",
                            "1",
                            "-f",
                            "wav",
                            str(wav_tmp),
                        ],
                        check=True,
                    )
                    arr, _ = sf.read(wav_tmp, dtype="float32")
                    decoded_cache[key] = (arr, 24000)
                src_arr, _ = decoded_cache[key]
                s_idx = max(0, int(w["start_sec"] * 24000))
                e_idx = min(len(src_arr), int(w["end_sec"] * 24000))
                if e_idx - s_idx >= int(2.5 * 24000):
                    audio_24k = src_arr[s_idx:e_idx].copy()

            if audio_24k is None:
                fallback_used = True
                fb_arr, fb_sr = sf.read(w["clip_wav_fallback"], dtype="float32")
                if fb_arr.ndim > 1:
                    fb_arr = fb_arr.mean(axis=1)
                g = math.gcd(24000, fb_sr)
                audio_24k = resample_poly(fb_arr, 24000 // g, fb_sr // g).astype(np.float32)

            # Gentle 5 ms fade + safe peak normalization (preserve un-Demucs'd natural spectrum)
            fade = min(int(0.005 * 24000), len(audio_24k) // 4)
            if fade > 0:
                audio_24k[:fade] *= np.linspace(0.0, 1.0, fade, dtype=np.float32)
                audio_24k[-fade:] *= np.linspace(1.0, 0.0, fade, dtype=np.float32)
            peak = float(np.max(np.abs(audio_24k))) if len(audio_24k) else 0.0
            if peak > 0.90:
                audio_24k *= 0.90 / peak
            elif 0.0 < peak < 0.25:
                audio_24k *= min(0.75 / peak, 4.0)

            out_wav = ref_dir / f"ref_{rank:02d}.wav"
            sf.write(out_wav, audio_24k, 24000, subtype="PCM_16")
            w_out = {k: v for k, v in w.items() if k not in ("_score", "clip_wav_fallback")}
            w_out["rank"] = rank
            w_out["wav_path"] = str(out_wav)
            w_out["sample_rate"] = 24000
            w_out["duration_sec"] = round(len(audio_24k) / 24000.0, 3)
            w_out["fallback_demucs"] = fallback_used
            results.append(w_out)

    (out_dir / "ref_candidates.json").write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
    return results


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--stage1-dir", required=True)
    parser.add_argument("--out-dir", required=True)
    parser.add_argument("--assets-dir", default="/content/voiceforge_assets")
    parser.add_argument("--raw-dir", default="")
    parser.add_argument("--sim-threshold", type=float, default=0.70)
    parser.add_argument("--min-snr-db", type=float, default=14.0)
    parser.add_argument("--min-vocal-bgm-db", type=float, default=2.0)
    parser.add_argument("--anchor-wav", default="")
    parser.add_argument("--skip-if-done", action="store_true")
    args = parser.parse_args()

    stage1_dir = Path(args.stage1_dir)
    out_dir = Path(args.out_dir)
    assets_dir = Path(args.assets_dir)
    done_file = out_dir / "stage2.done"
    if args.skip_if_done and done_file.exists() and (not args.raw_dir or (out_dir / "ref_candidates.json").exists()):
        log("stage2.done exists; skipping Stage 2.")
        return

    s1_stats = json.loads((stage1_dir / "stage1_stats.json").read_text(encoding="utf-8"))
    clips_dir = out_dir / "clips"
    clips_dir.mkdir(parents=True, exist_ok=True)

    vad_onnx = assets_dir / "silero_vad.onnx"
    spk_onnx = assets_dir / "3dspeaker_eres2net.onnx"

    spk_cfg = sherpa_onnx.SpeakerEmbeddingExtractorConfig(
        model=str(spk_onnx),
        num_threads=4,
        debug=False,
        provider="cpu",
    )
    extractor = sherpa_onnx.SpeakerEmbeddingExtractor(spk_cfg)

    candidates: list[dict[str, Any]] = []
    candidate_embs: list[np.ndarray] = []
    candidate_durs: list[float] = []

    raw_vad_sec = 0.0
    rejected_quality = {"clip_or_silent": 0, "low_snr": 0, "high_bgm_leak": 0}
    clip_counter = 0

    for fitem in s1_stats["files"]:
        v_path = Path(fitem["vocal_wav"])
        a_path = Path(fitem["accomp_wav"])
        vocal_22k, sr_v = sf.read(v_path, dtype="float32")
        if sr_v != TARGET_SR:
            raise RuntimeError(f"Expected {TARGET_SR}, got {sr_v} for {v_path}")
        accomp_22k, _ = sf.read(a_path, dtype="float32")
        # 16000 / 22050 == 320 / 441
        vocal_16k = resample_poly(vocal_22k, 320, 441).astype(np.float32)
        file_noise_db = estimate_file_noise_floor_db(vocal_22k, TARGET_SR)

        vad_segs = run_silero_vad(vocal_16k, vad_onnx)
        raw_vad_sec += sum(e - s for s, e in vad_segs)
        spans = build_utterance_spans(vad_segs, vocal_22k, len(vocal_22k) / float(TARGET_SR))

        for s_sec, e_sec in spans:
            s_idx = int(s_sec * TARGET_SR)
            e_idx = min(len(vocal_22k), int(e_sec * TARGET_SR))
            raw_clip = vocal_22k[s_idx:e_idx]
            if len(raw_clip) < int(MIN_CLIP_SEC * TARGET_SR):
                continue

            clip_ratio = float(np.mean(np.abs(raw_clip) >= 0.99))
            rms_v = float(np.sqrt(np.mean(raw_clip ** 2) + 1e-12))
            if clip_ratio > 0.005 or rms_v < 0.005:
                rejected_quality["clip_or_silent"] += 1
                continue

            snr_db = estimate_clip_snr_db(raw_clip, TARGET_SR, file_noise_db)
            if snr_db < args.min_snr_db:
                rejected_quality["low_snr"] += 1
                continue

            # Compare vocal energy vs residual accompaniment energy in same window
            acc_win = accomp_22k[s_idx:min(len(accomp_22k), e_idx)]
            if len(acc_win) > 0:
                rms_a = float(np.sqrt(np.mean(acc_win ** 2) + 1e-12))
                gain_factor = max(float(fitem["vocal_rms"]), 1e-6) / max(float(np.sqrt(np.mean(vocal_22k ** 2) + 1e-12)), 1e-6)
                orig_v_rms = rms_v * gain_factor
                v_bgm_db = 20.0 * np.log10(max(orig_v_rms, 1e-6) / max(rms_a, 1e-6))
                if v_bgm_db < args.min_vocal_bgm_db:
                    rejected_quality["high_bgm_leak"] += 1
                    continue
            else:
                v_bgm_db = 30.0

            polished = polish_clip_22k(raw_clip)
            clip_16k = resample_poly(polished, 320, 441).astype(np.float32)
            emb = extract_speaker_embedding(extractor, clip_16k)

            clip_counter += 1
            clip_id = f"{fitem['stem']}_u{clip_counter:04d}"
            dur_sec = round(len(polished) / float(TARGET_SR), 3)
            candidates.append(
                {
                    "clip_id": clip_id,
                    "source_file": fitem["source_file"],
                    "source_stem": fitem["stem"],
                    "start_sec": round(s_sec, 3),
                    "end_sec": round(e_sec, 3),
                    "duration_sec": dur_sec,
                    "snr_db": round(snr_db, 2),
                    "vocal_to_bgm_db": round(float(v_bgm_db), 2),
                    "_polished": polished,
                }
            )
            candidate_embs.append(emb)
            candidate_durs.append(dur_sec)

    log(f"VAD total={raw_vad_sec/60.0:.2f}m | quality_passed={len(candidates)} | rejected={rejected_quality}")
    if not candidates:
        raise RuntimeError(f"No candidate speech clips survived Stage 2 quality filtering! (vad_min={raw_vad_sec/60.0:.2f}, rejected={rejected_quality})")

    emb_mat = np.stack(candidate_embs, axis=0)
    dur_arr = np.asarray(candidate_durs, dtype=np.float32)

    if args.anchor_wav and Path(args.anchor_wav).is_file():
        anc, anc_sr = sf.read(args.anchor_wav, dtype="float32")
        if anc.ndim > 1:
            anc = anc.mean(axis=1)
        if anc_sr != VAD_SR:
            anc = resample_poly(anc, VAD_SR, anc_sr).astype(np.float32)
        centroid = extract_speaker_embedding(extractor, anc)
        log(f"Using anchor WAV for speaker centroid: {args.anchor_wav}")
    else:
        centroid = compute_main_speaker_centroid(emb_mat, dur_arr)

    np.save(out_dir / "speaker_centroid.npy", centroid)
    sims = emb_mat @ centroid

    used_threshold = float(args.sim_threshold)
    kept_indices = [i for i, sim in enumerate(sims) if sim >= used_threshold]
    kept_dur = sum(candidate_durs[i] for i in kept_indices)

    # Graceful relaxation floor only if main cluster is slightly strict and < 18 min
    if kept_dur < 18.0 * 60.0 and used_threshold > 0.65:
        for cand_thr in (0.68, 0.65):
            if cand_thr >= used_threshold:
                continue
            alt_idx = [i for i, sim in enumerate(sims) if sim >= cand_thr]
            alt_dur = sum(candidate_durs[i] for i in alt_idx)
            if alt_dur > kept_dur:
                used_threshold = cand_thr
                kept_indices = alt_idx
                kept_dur = alt_dur
                log(f"Relaxed speaker similarity threshold to {used_threshold:.2f} -> {kept_dur / 60.0:.2f} min")
            if kept_dur >= 20.0 * 60.0:
                break

    kept_set = set(kept_indices)
    meta_lines: list[str] = []
    kept_items_full: list[dict[str, Any]] = []
    for i, item in enumerate(candidates):
        sim = float(sims[i])
        audio_arr = item.pop("_polished")
        if i not in kept_set:
            continue
        wav_path = clips_dir / f"{item['clip_id']}.wav"
        sf.write(wav_path, audio_arr, TARGET_SR, subtype="PCM_16")
        item["wav_path"] = str(wav_path)
        item["speaker_sim"] = round(sim, 4)
        kept_items_full.append(item)
        meta_lines.append(json.dumps(item, ensure_ascii=False))

    (out_dir / "clips_meta.jsonl").write_text("\n".join(meta_lines) + "\n", encoding="utf-8")

    raw_dir_path = Path(args.raw_dir) if args.raw_dir else None
    ref_candidates = _extract_raw_ref_candidates(
        kept_items=kept_items_full,
        s1_files=s1_stats["files"],
        raw_dir=raw_dir_path,
        out_dir=out_dir,
        max_candidates=25,
    )
    log(
        f"Extracted {len(ref_candidates)} 24 kHz reference candidates "
        f"(raw={sum(1 for r in ref_candidates if not r['fallback_demucs'])})."
    )

    cand_total_min = round(float(dur_arr.sum()) / 60.0, 2)
    kept_total_min = round(kept_dur / 60.0, 2)
    stats = {
        "raw_vad_min": round(raw_vad_sec / 60.0, 2),
        "quality_rejected": rejected_quality,
        "quality_passed_clips": len(candidates),
        "quality_passed_min": cand_total_min,
        "speaker_sim_threshold": used_threshold,
        "speaker_rejected_clips": len(candidates) - len(kept_indices),
        "kept_clips": len(kept_indices),
        "kept_duration_min": kept_total_min,
        "mean_speaker_sim": round(float(np.mean([sims[i] for i in kept_indices])), 4) if kept_indices else 0.0,
    }
    (out_dir / "stage2_stats.json").write_text(json.dumps(stats, ensure_ascii=False, indent=2), encoding="utf-8")
    done_file.write_text("ok\n", encoding="utf-8")
    log(
        f"Stage 2 complete: VAD {stats['raw_vad_min']}m -> Quality {cand_total_min}m ({len(candidates)} clips) "
        f"-> Main Speaker {kept_total_min}m ({len(kept_indices)} clips, sim>={used_threshold:.2f}, "
        f"mean_sim={stats['mean_speaker_sim']:.3f})."
    )


if __name__ == "__main__":
    main()
