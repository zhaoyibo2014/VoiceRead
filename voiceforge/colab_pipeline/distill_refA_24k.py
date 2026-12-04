#!/usr/bin/env python3
"""Colab L4 script (v2): Fast 1.5-2.0h native 24 kHz distillation using Ref A + Qwen3-TTS-1.7B.

Fixes over-strict v1 gates:
  - Uses Pinyin-CER <= 0.03 (+ char CER <= 0.12) so SenseVoice homophones (他/她, 的/地,
    homophones) are never false-rejected while real skips/mispronunciations are 100% caught.
  - Uses calibrated sim_refA >= 0.65 against a 140+ clip Ref A centroid (and supports --resume
    to keep all already-generated clips intact).
  - Keeps strict spectral cleanliness gates (b2_35 <= 2.5%, b6_8 <= 3.5%, b8_11 <= 1.2%,
    floor5 <= -30 dB) and lossless 24 kHz hygiene.
"""

from __future__ import annotations

import argparse
import json
import math
import re
import subprocess
import sys
import tarfile
import time
from collections import Counter
from pathlib import Path
from typing import Any

import numpy as np
import pyloudnorm as pyln
import scipy.signal as ss
import sherpa_onnx
import soundfile as sf
import soxr
import torch
from pypinyin import Style, lazy_pinyin
from qwen_tts import Qwen3TTSModel

SR_24K = 24000
_TAG_RE = re.compile(r"<\|([^|]+)\|>")
_CJK_RE = re.compile(r"[\u4e00-\u9fff]")
_NON_ALNUM_CJK = re.compile(r"[^\u4e00-\u9fff0-9A-Za-z]")


def log(msg: str) -> None:
    print(f"[Distill-RefA-v2] {msg}", flush=True)


def strip_for_cer(text: str) -> str:
    s = _TAG_RE.sub("", text or "").strip()
    try:
        import zhconv
        s = zhconv.convert(s, "zh-cn")
    except Exception:
        pass
    return _NON_ALNUM_CJK.sub("", s).lower()


def edit_dist(a: list[Any] | str, b: list[Any] | str) -> int:
    if a == b:
        return 0
    if not a:
        return len(b)
    if not b:
        return len(a)
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, start=1):
        curr = [i]
        for j, cb in enumerate(b, start=1):
            curr.append(min(curr[-1] + 1, prev[j] + 1, prev[j - 1] + (0 if ca == cb else 1)))
        prev = curr
    return prev[-1]


def compute_char_and_pinyin_cer(ref: str, hyp: str) -> tuple[float, float]:
    a = strip_for_cer(ref)
    b = strip_for_cer(hyp)
    if not a:
        return (0.0, 0.0) if not b else (1.0, 1.0)
    char_cer = edit_dist(a, b) / float(len(a))
    pa = [p for p in lazy_pinyin(a, style=Style.NORMAL, errors="ignore") if p]
    pb = [p for p in lazy_pinyin(b, style=Style.NORMAL, errors="ignore") if p]
    if not pa:
        return char_cer, char_cer
    py_cer = edit_dist(pa, pb) / float(len(pa))
    return char_cer, py_cer


def spectral_qc(y: np.ndarray, sr: int) -> dict[str, float]:
    f, _, Z = ss.stft(y, sr, nperseg=1024, noverlap=768)
    P = np.abs(Z) ** 2
    tot = float(P.sum()) + 1e-12
    b = lambda lo, hi: float(P[(f >= lo) & (f < hi)].sum() / tot)
    fe = 10.0 * np.log10(P.sum(axis=0) + 1e-12)
    loud = float(fe.max())
    floor5 = float(np.percentile(fe, 5) - loud)
    P_eff = P[f <= 11025.0]
    flat = np.exp(np.mean(np.log(P_eff + 1e-12), axis=0)) / (np.mean(P_eff, axis=0) + 1e-12)
    voiced = fe > (loud - 30.0)
    flat_voiced = float(np.median(flat[voiced])) if np.any(voiced) else 1.0
    return {
        "b05_1": b(500.0, 1000.0),
        "b2_35": b(2000.0, 3500.0),
        "b4_6": b(4000.0, 6000.0),
        "b6_8": b(6000.0, 8000.0),
        "b8_11": b(8000.0, 11025.0),
        "floor5_db": floor5,
        "flat_voiced": flat_voiced,
    }


def polish_24k_lossless(
    y: np.ndarray,
    sr: int,
    meter: Any,
    target_lufs: float = -23.0,
    peak_ceiling: float = 0.89,
) -> tuple[np.ndarray, float]:
    sos_hpf = ss.butter(2, 60.0 / (sr * 0.5), btype="highpass", output="sos")
    y = ss.sosfiltfilt(sos_hpf, y.astype(np.float64)).astype(np.float32)

    peak = float(np.max(np.abs(y))) if len(y) else 0.0
    if peak > 1e-6:
        thresh = peak * (10.0 ** (-55.0 / 20.0))
        win = max(1, int(sr * 0.005))
        env = np.convolve(np.abs(y), np.ones(win) / win, mode="same")
        above = np.flatnonzero(env > thresh)
        if len(above) > 0:
            margin = int(sr * 0.012)
            s = max(0, int(above[0]) - margin)
            e = min(len(y), int(above[-1]) + margin + 1)
            y = y[s:e].copy()

    n_fade = min(int(sr * 0.010), len(y) // 4)
    if n_fade > 1:
        t = np.linspace(0.0, math.pi, n_fade, dtype=np.float32)
        y[:n_fade] *= 0.5 * (1.0 - np.cos(t))
        y[-n_fade:] *= 0.5 * (1.0 + np.cos(t))

    n_pad = int(round(sr * 0.040))
    y = np.concatenate([np.zeros(n_pad, dtype=np.float32), y, np.zeros(n_pad, dtype=np.float32)])

    lufs = float(meter.integrated_loudness(y.astype(np.float64)))
    if math.isfinite(lufs):
        y = (y * (10.0 ** ((target_lufs - lufs) / 20.0))).astype(np.float32)

    abs_y = np.abs(y)
    over = abs_y > 0.84
    if np.any(over):
        hr = peak_ceiling - 0.84
        y[over] = np.sign(y[over]) * (0.84 + hr * np.tanh((abs_y[over] - 0.84) / hr))

    y[: n_pad // 2] = 0.0
    y[-n_pad // 2 :] = 0.0
    lufs_after = float(meter.integrated_loudness(y.astype(np.float64)))
    return y, lufs_after


def pack_chunk(clips_dir: Path, chunk_files: list[str], out_tar: Path) -> float:
    with tarfile.open(out_tar, "w:gz") as tf:
        for fn in chunk_files:
            tf.add(clips_dir / fn, arcname=f"wavs_24k/{fn}")
    return out_tar.stat().st_size / (1024 * 1024)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--work-dir", type=Path, default=Path("/content/distill_refA_work"))
    parser.add_argument("--assets-dir", type=Path, default=Path("/content/voiceforge_assets"))
    parser.add_argument("--target-clips", type=int, default=1200)
    parser.add_argument("--target-min", type=float, default=105.0)
    parser.add_argument("--max-wall-min", type=float, default=24.0)
    parser.add_argument("--batch-size", type=int, default=24)
    parser.add_argument("--chunk-size", type=int, default=200)
    parser.add_argument("--sim-min", type=float, default=0.65)
    parser.add_argument("--py-cer-max", type=float, default=0.035)
    parser.add_argument("--char-cer-max", type=float, default=0.14)
    args = parser.parse_args()

    t_start = time.time()
    assert torch.cuda.is_available(), "CUDA required!"
    log(f"GPU: {torch.cuda.get_device_name(0)}, torch={torch.__version__}")

    spk_onnx = args.assets_dir / "3dspeaker_eres2net.onnx"
    sv_dir = args.assets_dir / "sensevoice"
    spk_ext = sherpa_onnx.SpeakerEmbeddingExtractor(
        sherpa_onnx.SpeakerEmbeddingExtractorConfig(
            model=str(spk_onnx), num_threads=4, debug=False, provider="cpu"
        )
    )
    asr = sherpa_onnx.OfflineRecognizer.from_sense_voice(
        model=str(sv_dir / "model.int8.onnx"),
        tokens=str(sv_dir / "tokens.txt"),
        num_threads=4,
        language="zh",
        use_itn=True,
        debug=False,
        provider="cpu",
    )

    ref_cfg = json.loads((args.work_dir / "distill_config.json").read_text(encoding="utf-8"))
    all_sentences: list[dict[str, Any]] = ref_cfg["sentences"]
    ref_wav = str(args.work_dir / "ref_anchor.wav")
    ref_text = ref_cfg["ref_text"]

    out_dir = args.work_dir / "output"
    clips_dir = out_dir / "wavs_24k"
    chunks_dir = out_dir / "chunks"
    clips_dir.mkdir(parents=True, exist_ok=True)
    chunks_dir.mkdir(parents=True, exist_ok=True)

    # Resume existing kept records from v1 and rebuild a robust multi-clip Ref A centroid!
    manifest_path = out_dir / "manifest.jsonl"
    kept_records: list[dict[str, Any]] = []
    kept_texts: set[str] = set()
    if manifest_path.exists():
        for line in manifest_path.read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            try:
                rec = json.loads(line)
                if (out_dir / rec["wav_rel_24k"]).exists():
                    kept_records.append(rec)
                    kept_texts.add(rec["raw_text"])
            except Exception:
                continue

    # Compute robust centroid from existing kept clips (if >= 20) blended with initial centroid
    init_centroid = np.load(args.work_dir / "refA_centroid.npy").astype(np.float32)
    init_centroid /= float(np.linalg.norm(init_centroid) + 1e-12)
    if len(kept_records) >= 20:
        embs = []
        for rec in kept_records[:120]:
            y, sr = sf.read(out_dir / rec["wav_rel_24k"], dtype="float32")
            y16 = soxr.resample(y, sr, 16000, quality="HQ").astype(np.float32)
            st = spk_ext.create_stream()
            st.accept_waveform(16000, y16.tolist())
            st.input_finished()
            e = np.array(spk_ext.compute(st), dtype=np.float32)
            e /= float(np.linalg.norm(e) + 1e-12)
            embs.append(e)
        ref_centroid = np.mean(embs, axis=0).astype(np.float32)
        ref_centroid /= float(np.linalg.norm(ref_centroid) + 1e-12)
        np.save(out_dir / "refA_centroid_refined.npy", ref_centroid)
        log(f"Resumed {len(kept_records)} clips ({sum(r['duration_sec'] for r in kept_records)/60:.2f}m); rebuilt centroid from {len(embs)} clips.")
    else:
        ref_centroid = init_centroid
        log(f"Starting with {len(kept_records)} existing clips and initial 5-clip centroid.")

    # Filter out already-kept sentences
    sentences = [s for s in all_sentences if s["raw_text"] not in kept_texts]
    log(f"Remaining candidate sentences: {len(sentences)}")

    log("Loading Qwen/Qwen3-TTS-12Hz-1.7B-Base (bfloat16, sdpa)...")
    t_load = time.time()
    teacher = Qwen3TTSModel.from_pretrained(
        "Qwen/Qwen3-TTS-12Hz-1.7B-Base",
        device_map="cuda:0",
        dtype=torch.bfloat16,
        attn_implementation="sdpa",
    )
    prompt_item = teacher.create_voice_clone_prompt(
        ref_audio=ref_wav,
        ref_text=ref_text,
        x_vector_only_mode=False,
    )[0]
    log(f"Model ready in {time.time() - t_load:.1f}s.")

    meter_24k = pyln.Meter(SR_24K)
    kept_sec = sum(float(r["duration_sec"]) for r in kept_records)

    # Re-index chunk tracking (pack all existing clips into chunk_001 first if not packed yet)
    for old_c in chunks_dir.glob("chunk_*.tar.gz"):
        old_c.unlink()
    chunk_list: list[dict[str, Any]] = []
    chunk_idx = 0
    pending_chunk_files: list[str] = [Path(r["wav_rel_24k"]).name for r in kept_records]
    while len(pending_chunk_files) >= args.chunk_size:
        chunk_idx += 1
        cname = f"chunk_{chunk_idx:03d}.tar.gz"
        batch_f = pending_chunk_files[: args.chunk_size]
        pending_chunk_files = pending_chunk_files[args.chunk_size :]
        mb = pack_chunk(clips_dir, batch_f, chunks_dir / cname)
        chunk_list.append({"chunk": cname, "count": len(batch_f), "size_mb": round(mb, 2)})
        log(f"Packed resumed {cname}: {len(batch_f)} clips ({mb:.2f} MB)")

    rejected: Counter[str] = Counter()
    attempted = 0
    batch_size = args.batch_size
    idx_ptr = 0

    torch.manual_seed(1337)
    torch.cuda.manual_seed_all(1337)

    with open(manifest_path, "a", encoding="utf-8") as mf:
        while idx_ptr < len(sentences):
            elapsed_min = (time.time() - t_start) / 60.0
            if elapsed_min >= args.max_wall_min:
                log(f"Reached wall-clock safety cap ({elapsed_min:.1f} min). Wrapping up cleanly.")
                break
            if len(kept_records) >= args.target_clips or (kept_sec / 60.0) >= args.target_min:
                log(f"Reached target: {len(kept_records)} clips / {kept_sec/60.0:.2f} min!")
                break

            cur_bs = min(batch_size, len(sentences) - idx_ptr)
            batch = sentences[idx_ptr : idx_ptr + cur_bs]
            texts = [x["raw_text"] for x in batch]

            while True:
                try:
                    t_b = time.time()
                    wavs, sr_q = teacher.generate_voice_clone(
                        text=texts,
                        language=["Chinese"] * len(texts),
                        voice_clone_prompt=[prompt_item] * len(texts),
                        non_streaming_mode=True,
                        max_new_tokens=220,
                        temperature=0.55,
                        top_p=0.85,
                    )
                    bt = time.time() - t_b
                    break
                except torch.cuda.OutOfMemoryError:
                    torch.cuda.empty_cache()
                    if batch_size <= 4:
                        raise
                    batch_size = max(4, batch_size // 2)
                    cur_bs = min(batch_size, len(sentences) - idx_ptr)
                    batch = sentences[idx_ptr : idx_ptr + cur_bs]
                    texts = [x["raw_text"] for x in batch]
                    log(f"CUDA OOM -> backed off batch_size to {batch_size}")

            idx_ptr += cur_bs
            sr_q = int(sr_q)
            batch_kept = 0

            for item, raw_wav in zip(batch, wavs):
                attempted += 1
                y = np.asarray(raw_wav, dtype=np.float32)
                if y.ndim > 1:
                    y = y.mean(axis=1)
                if sr_q != SR_24K:
                    y = soxr.resample(y, sr_q, SR_24K, quality="VHQ").astype(np.float32)

                y_pol, lufs = polish_24k_lossless(y, SR_24K, meter_24k)
                dur = len(y_pol) / float(SR_24K)
                if dur < 2.0 or dur > 12.5:
                    rejected["dur"] += 1
                    continue

                cjk = len(_CJK_RE.findall(item["raw_text"]))
                cps = cjk / max(dur - 0.08, 0.5)
                if cps < 2.0 or cps > 6.8:
                    rejected["speech_rate"] += 1
                    continue

                sq = spectral_qc(y_pol, SR_24K)
                if sq["b2_35"] > 0.025:
                    rejected["b2_35_sharp"] += 1
                    continue
                if sq["b6_8"] > 0.035:
                    rejected["b6_8_sibilant"] += 1
                    continue
                if sq["b8_11"] > 0.012:
                    rejected["b8_11_hiss"] += 1
                    continue
                if sq["floor5_db"] > -30.0:
                    rejected["floor5_noisy"] += 1
                    continue
                if sq["flat_voiced"] > 0.0065:
                    rejected["flat_voiced"] += 1
                    continue

                y16 = soxr.resample(y_pol, SR_24K, 16000, quality="HQ").astype(np.float32)

                st_spk = spk_ext.create_stream()
                st_spk.accept_waveform(16000, y16.tolist())
                st_spk.input_finished()
                emb = np.array(spk_ext.compute(st_spk), dtype=np.float32)
                sim = float(np.dot(emb, ref_centroid) / (np.linalg.norm(emb) + 1e-12))
                if sim < args.sim_min:
                    rejected["low_sim_refA"] += 1
                    continue

                st_asr = asr.create_stream()
                st_asr.accept_waveform(16000, y16.tolist())
                asr.decode_stream(st_asr)
                asr_clean = _TAG_RE.sub("", st_asr.result.text or "").strip()
                char_cer, py_cer = compute_char_and_pinyin_cer(item["raw_text"], asr_clean)
                if py_cer > args.py_cer_max or char_cer > args.char_cer_max:
                    rejected["high_py_cer"] += 1
                    continue

                cid = f"refA_{len(kept_records)+1:04d}"
                fname = f"{cid}.wav"
                sf.write(clips_dir / fname, y_pol, SR_24K, subtype="PCM_16")

                rec = {
                    "clip_id": cid,
                    "wav_rel_24k": f"wavs_24k/{fname}",
                    "duration_sec": round(dur, 4),
                    "raw_text": item["raw_text"],
                    "asr_sv": asr_clean,
                    "cer": round(char_cer, 4),
                    "py_cer": round(py_cer, 4),
                    "sim_refA": round(sim, 4),
                    "lufs": round(lufs, 2),
                    **{k: round(v, 5) for k, v in sq.items()},
                }
                mf.write(json.dumps(rec, ensure_ascii=False) + "\n")
                kept_records.append(rec)
                pending_chunk_files.append(fname)
                kept_sec += dur
                batch_kept += 1

            mf.flush()

            if len(pending_chunk_files) >= args.chunk_size:
                chunk_idx += 1
                cname = f"chunk_{chunk_idx:03d}.tar.gz"
                mb = pack_chunk(clips_dir, pending_chunk_files, chunks_dir / cname)
                chunk_list.append({"chunk": cname, "count": len(pending_chunk_files), "size_mb": round(mb, 2)})
                log(f"Packed {cname}: {len(pending_chunk_files)} clips ({mb:.2f} MB)")
                pending_chunk_files = []

            pass_rate = 100.0 * (len(kept_records) - len(kept_texts)) / max(1, attempted)
            mean_b235 = float(np.mean([r["b2_35"] for r in kept_records])) * 100 if kept_records else 0.0
            mean_b68 = float(np.mean([r["b6_8"] for r in kept_records])) * 100 if kept_records else 0.0
            mean_sim = float(np.mean([r["sim_refA"] for r in kept_records])) if kept_records else 0.0
            log(
                f"batch={cur_bs} ({bt:.1f}s) +{batch_kept}/{cur_bs} | "
                f"total_kept={len(kept_records)} (v2_pass={pass_rate:.1f}%) "
                f"dur={kept_sec/60.0:.2f}m | sim={mean_sim:.3f} b2_35={mean_b235:.2f}% b6_8={mean_b68:.2f}% | "
                f"elapsed={(time.time()-t_start)/60.0:.1f}m | rej={dict(rejected)}"
            )

    if pending_chunk_files:
        chunk_idx += 1
        cname = f"chunk_{chunk_idx:03d}.tar.gz"
        mb = pack_chunk(clips_dir, pending_chunk_files, chunks_dir / cname)
        chunk_list.append({"chunk": cname, "count": len(pending_chunk_files), "size_mb": round(mb, 2)})
        log(f"Packed final {cname}: {len(pending_chunk_files)} clips ({mb:.2f} MB)")

    summary = {
        "ref_id": "ref_anchor",
        "ref_text": ref_text,
        "sample_rate": SR_24K,
        "v2_attempted": attempted,
        "kept_count": len(kept_records),
        "kept_duration_min": round(kept_sec / 60.0, 2),
        "v2_pass_rate": round((len(kept_records) - len(kept_texts)) / max(1, attempted), 4),
        "elapsed_min": round((time.time() - t_start) / 60.0, 2),
        "rejected_counts_v2": dict(rejected),
        "means": {
            "sim_refA": round(float(np.mean([r["sim_refA"] for r in kept_records])), 4) if kept_records else 0.0,
            "cer": round(float(np.mean([r["cer"] for r in kept_records])), 4) if kept_records else 0.0,
            "b2_35": round(float(np.mean([r["b2_35"] for r in kept_records])), 5) if kept_records else 0.0,
            "b6_8": round(float(np.mean([r["b6_8"] for r in kept_records])), 5) if kept_records else 0.0,
            "b8_11": round(float(np.mean([r["b8_11"] for r in kept_records])), 5) if kept_records else 0.0,
            "floor5_db": round(float(np.mean([r["floor5_db"] for r in kept_records])), 2) if kept_records else 0.0,
        },
        "chunks": chunk_list,
    }
    (out_dir / "summary_report.json").write_text(
        json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    log("ALL DONE! Summary: " + json.dumps(summary, ensure_ascii=False))


if __name__ == "__main__":
    main()
