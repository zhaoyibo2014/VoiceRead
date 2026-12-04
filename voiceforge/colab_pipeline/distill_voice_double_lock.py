#!/usr/bin/env python3
"""Colab L4 parameterized Double-Lock SOP 24 kHz distillation script.

Supports any locked voice (female or male) with configurable acoustic & dual-ERes2Net gates.
Packs self-contained 80-clip chunks (wavs_24k/*.wav + chunk_manifest.jsonl) for pipelined HTTP sync.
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
import urllib.request
from collections import Counter
from pathlib import Path
from typing import Any

import numpy as np
import scipy.signal as ss
import soundfile as sf

SPEAKER_EMB_URL = (
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
    "speaker-recongition-models/3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx"
)
SENSEVOICE_URL = (
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
    "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17.tar.bz2"
)
SR_24K = 24000
_TAG_RE = re.compile(r"<\|([^|]+)\|>")
_CJK_RE = re.compile(r"[\u4e00-\u9fff]")
_NON_ALNUM_CJK = re.compile(r"[^\u4e00-\u9fff0-9A-Za-z]")


def log(msg: str) -> None:
    print(f"[Distill-DL] {msg}", flush=True)


def run(cmd: list[str]) -> None:
    subprocess.run(cmd, check=True)


def ensure_deps() -> None:
    # Preserve Colab CUDA torch/torchaudio/torchvision
    freeze = subprocess.check_output([sys.executable, "-m", "pip", "freeze"], text=True)
    constraints = [
        line.strip()
        for line in freeze.splitlines()
        if any(line.lower().startswith(p) for p in ("torch==", "torchaudio==", "torchvision=="))
    ]
    cfile = Path("/tmp/torch_constraints.txt")
    cfile.write_text("\n".join(constraints) + "\n", encoding="utf-8")

    base_pkgs = [
        "soundfile",
        "librosa",
        "scipy",
        "einops",
        "sox",
        "onnxruntime",
        "sherpa-onnx",
        "pyloudnorm",
        "soxr",
        "zhconv",
        "pypinyin",
        "transformers==4.57.3",
        "accelerate==1.12.0",
        "huggingface_hub",
    ]
    log(f"Installing deps (locking {constraints})...")
    run([sys.executable, "-m", "pip", "install", "-q", "-c", str(cfile), *base_pkgs])
    run([sys.executable, "-m", "pip", "install", "-q", "--no-deps", "qwen-tts"])


def download_url(url: str, dest: Path) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.exists() and dest.stat().st_size > 1024:
        return
    tmp = dest.with_suffix(dest.suffix + ".part")
    log(f"Downloading {dest.name}...")
    urllib.request.urlretrieve(url, tmp)
    tmp.replace(dest)


def ensure_qc_assets(assets_dir: Path) -> tuple[Path, Path]:
    spk = assets_dir / "3dspeaker_eres2net.onnx"
    download_url(SPEAKER_EMB_URL, spk)

    sv_dir = assets_dir / "sensevoice"
    if not (sv_dir / "model.int8.onnx").exists():
        sv_dir.mkdir(parents=True, exist_ok=True)
        arc = assets_dir / "sensevoice.tar.bz2"
        download_url(SENSEVOICE_URL, arc)
        with tarfile.open(arc, "r:bz2") as tf:
            for m in tf.getmembers():
                if m.isfile():
                    name = Path(m.name).name
                    if name in ("model.int8.onnx", "model.onnx", "tokens.txt"):
                        src = tf.extractfile(m)
                        if src is not None:
                            (sv_dir / name).write_bytes(src.read())
        arc.unlink(missing_ok=True)
    return spk, sv_dir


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
    from pypinyin import Style, lazy_pinyin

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
        "b80_500": b(80.0, 500.0),
        "b500_2000": b(500.0, 2000.0),
        "b05_1": b(500.0, 1000.0),
        "b2_35": b(2000.0, 3500.0),
        "b4_6": b(4000.0, 6000.0),
        "b6_8": b(6000.0, 8000.0),
        "b8_11": b(8000.0, 11025.0),
        "floor5_db": floor5,
        "flat_voiced": flat_voiced,
    }


def compute_f0_std(y: np.ndarray, sr: int, fmin: float = 110.0, fmax: float = 380.0) -> float:
    win, hop = int(sr * 0.04), int(sr * 0.015)
    lo, hi = max(1, int(sr / fmax)), min(win - 1, int(sr / fmin))
    f0s = []
    for i in range(0, len(y) - win, hop):
        fr = y[i : i + win]
        if float(np.sqrt(np.mean(fr**2))) < 0.02:
            continue
        fr = fr - float(fr.mean())
        ac = np.correlate(fr, fr, mode="full")[win - 1 :]
        if ac[0] <= 1e-8:
            continue
        lag = int(np.argmax(ac[lo:hi])) + lo
        if ac[lag] / ac[0] > 0.45:
            f0s.append(sr / float(lag))
    return float(np.std(f0s)) if len(f0s) >= 5 else 0.0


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


def pack_self_contained_chunk(
    clips_dir: Path, chunk_records: list[dict[str, Any]], out_tar: Path, tmp_dir: Path
) -> float:
    mf_tmp = tmp_dir / f"{out_tar.stem}_manifest.jsonl"
    with open(mf_tmp, "w", encoding="utf-8") as f:
        for r in chunk_records:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    part_tar = out_tar.with_suffix(".tar.gz.part")
    with tarfile.open(part_tar, "w:gz") as tf:
        tf.add(mf_tmp, arcname="chunk_manifest.jsonl")
        for r in chunk_records:
            fn = Path(r["wav_rel_24k"]).name
            tf.add(clips_dir / fn, arcname=f"wavs_24k/{fn}")
    part_tar.replace(out_tar)
    mf_tmp.unlink(missing_ok=True)
    return out_tar.stat().st_size / (1024 * 1024)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--work-dir", type=Path, required=True)
    parser.add_argument("--assets-dir", type=Path, default=Path("/content/voiceforge_assets"))
    parser.add_argument("--voice-id", type=str, required=True)
    parser.add_argument("--clip-prefix", type=str, required=True)
    parser.add_argument("--start-index", type=int, default=1)
    parser.add_argument("--target-clips", type=int, default=750)
    parser.add_argument("--target-min", type=float, default=58.0)
    parser.add_argument("--max-wall-min", type=float, default=52.0)
    parser.add_argument("--batch-size", type=int, default=24)
    parser.add_argument("--chunk-size", type=int, default=80)
    parser.add_argument("--seed", type=int, default=4099)
    # Gates
    parser.add_argument("--sim-real-min", type=float, default=0.78)
    parser.add_argument("--sim-target-min", type=float, default=0.84)
    parser.add_argument("--py-cer-max", type=float, default=0.035)
    parser.add_argument("--char-cer-max", type=float, default=0.14)
    parser.add_argument("--b2-35-max", type=float, default=0.025)
    parser.add_argument("--b6-8-max", type=float, default=0.030)
    parser.add_argument("--b8-11-max", type=float, default=0.012)
    parser.add_argument("--b80-500-max", type=float, default=0.950)
    parser.add_argument("--b500-2k-min", type=float, default=0.020)
    parser.add_argument("--floor5-max", type=float, default=-30.0)
    parser.add_argument("--flat-voiced-max", type=float, default=0.0065)
    parser.add_argument("--f0-min", type=float, default=110.0)
    parser.add_argument("--f0-max", type=float, default=380.0)
    parser.add_argument("--f0-std-min", type=float, default=14.0)
    parser.add_argument("--fl2-p90-max", type=float, default=0.38)
    parser.add_argument("--fl2-gt30-max", type=float, default=0.20)
    parser.add_argument("--dy-max", type=float, default=0.40)
    args = parser.parse_args()

    t_start = time.time()
    ensure_deps()

    import pyloudnorm as pyln
    import sherpa_onnx
    import soxr
    import torch
    from qwen_tts import Qwen3TTSModel

    assert torch.cuda.is_available(), "CUDA required!"
    log(f"Voice={args.voice_id} | GPU={torch.cuda.get_device_name(0)}, torch={torch.__version__}")

    spk_onnx, sv_dir = ensure_qc_assets(args.assets_dir)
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

    cfg = json.loads((args.work_dir / "distill_config.json").read_text(encoding="utf-8"))
    sentences: list[dict[str, Any]] = cfg["sentences"]
    ref_wav = str(args.work_dir / "ref_locked_24k.wav")
    ref_text = cfg["ref_text"]

    real_centroid = np.load(args.work_dir / "ref_locked_emb.npy").astype(np.float32)
    real_centroid /= float(np.linalg.norm(real_centroid) + 1e-12)
    target_centroid = np.load(args.work_dir / "ref_target_centroid.npy").astype(np.float32)
    target_centroid /= float(np.linalg.norm(target_centroid) + 1e-12)

    out_dir = args.work_dir / "output"
    clips_dir = out_dir / "wavs_24k"
    chunks_dir = out_dir / "chunks"
    clips_dir.mkdir(parents=True, exist_ok=True)
    chunks_dir.mkdir(parents=True, exist_ok=True)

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
    log(
        f"Model ready in {time.time() - t_load:.1f}s. Pool={len(sentences)} sentences. "
        f"Gates: simR>={args.sim_real_min}, simT>={args.sim_target_min}, "
        f"b2_35<={args.b2_35_max}, f0=[{args.f0_min},{args.f0_max}] std>={args.f0_std_min}, "
        f"fl2p90<={args.fl2_p90_max}."
    )

    meter_24k = pyln.Meter(SR_24K)
    manifest_path = out_dir / "manifest_dl.jsonl"
    kept_records: list[dict[str, Any]] = []
    pending_chunk_recs: list[dict[str, Any]] = []
    chunk_idx = 0
    chunk_list: list[dict[str, Any]] = []

    rejected: Counter[str] = Counter()
    attempted = 0
    kept_sec = 0.0
    batch_size = args.batch_size
    idx_ptr = 0
    next_id = args.start_index

    torch.manual_seed(args.seed)
    torch.cuda.manual_seed_all(args.seed)

    with open(manifest_path, "w", encoding="utf-8") as mf:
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
                        temperature=0.52,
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
                if sq["b2_35"] > args.b2_35_max:
                    rejected["b2_35_sharp"] += 1
                    continue
                if sq["b6_8"] > args.b6_8_max:
                    rejected["b6_8_sibilant"] += 1
                    continue
                if sq["b8_11"] > args.b8_11_max:
                    rejected["b8_11_hiss"] += 1
                    continue
                if sq["floor5_db"] > args.floor5_max:
                    rejected["floor5_noisy"] += 1
                    continue
                if sq["flat_voiced"] > args.flat_voiced_max:
                    rejected["flat_voiced"] += 1
                    continue
                if sq["b80_500"] > args.b80_500_max or sq["b500_2000"] < args.b500_2k_min:
                    rejected["muffled_low_mid"] += 1
                    continue
                f0_std = compute_f0_std(y_pol, SR_24K, fmin=args.f0_min, fmax=args.f0_max)
                if f0_std < args.f0_std_min:
                    rejected["monotone_f0"] += 1
                    continue
                dy_max = float(np.max(np.abs(np.diff(y_pol))))
                f_b, _, Z_b = ss.stft(y_pol, SR_24K, nperseg=512, noverlap=384)
                P_b = np.abs(Z_b) ** 2
                fe_b = 10.0 * np.log10(P_b.sum(axis=0) + 1e-12)
                v_b = fe_b > (float(fe_b.max()) - 30.0)
                P2_b = P_b[f_b >= 2000.0]
                fl2_b = np.exp(np.mean(np.log(P2_b + 1e-12), axis=0)) / (np.mean(P2_b, axis=0) + 1e-12)
                fv_b = fl2_b[v_b] if np.any(v_b) else fl2_b
                fl2_p90 = float(np.percentile(fv_b, 90))
                fl2_gt30 = float(np.mean(fv_b > 0.30))
                if fl2_p90 > args.fl2_p90_max or fl2_gt30 > args.fl2_gt30_max or dy_max > args.dy_max:
                    rejected["electric_buzz"] += 1
                    continue

                y16 = soxr.resample(y_pol, SR_24K, 16000, quality="HQ").astype(np.float32)

                st_spk = spk_ext.create_stream()
                st_spk.accept_waveform(16000, y16.tolist())
                st_spk.input_finished()
                emb = np.array(spk_ext.compute(st_spk), dtype=np.float32)
                emb /= float(np.linalg.norm(emb) + 1e-12)
                sim_real = float(np.dot(emb, real_centroid))
                sim_target = float(np.dot(emb, target_centroid))
                if sim_target < args.sim_target_min:
                    rejected["low_sim_target"] += 1
                    continue
                if sim_real < args.sim_real_min:
                    rejected["low_sim_real"] += 1
                    continue

                st_asr = asr.create_stream()
                st_asr.accept_waveform(16000, y16.tolist())
                asr.decode_stream(st_asr)
                asr_clean = _TAG_RE.sub("", st_asr.result.text or "").strip()
                char_cer, py_cer = compute_char_and_pinyin_cer(item["raw_text"], asr_clean)
                if py_cer > args.py_cer_max or char_cer > args.char_cer_max:
                    rejected["high_py_cer"] += 1
                    continue

                cid = f"{args.clip_prefix}_{next_id:04d}"
                next_id += 1
                fname = f"{cid}.wav"
                sf.write(clips_dir / fname, y_pol, SR_24K, subtype="PCM_16")

                rec = {
                    "clip_id": cid,
                    "voice_id": args.voice_id,
                    "wav_rel_24k": f"wavs_24k/{fname}",
                    "duration_sec": round(dur, 4),
                    "raw_text": item["raw_text"],
                    "asr_sv": asr_clean,
                    "cer": round(char_cer, 4),
                    "py_cer": round(py_cer, 4),
                    "sim_real": round(sim_real, 4),
                    "sim_target": round(sim_target, 4),
                    "f0_std": round(f0_std, 2),
                    "fl2_p90": round(fl2_p90, 4),
                    "dy_max": round(dy_max, 4),
                    "lufs": round(lufs, 2),
                    **{k: round(v, 5) for k, v in sq.items()},
                }
                mf.write(json.dumps(rec, ensure_ascii=False) + "\n")
                kept_records.append(rec)
                pending_chunk_recs.append(rec)
                kept_sec += dur
                batch_kept += 1

            mf.flush()

            if len(pending_chunk_recs) >= args.chunk_size:
                chunk_idx += 1
                cname = f"chunk_dl_{chunk_idx:03d}.tar.gz"
                mb = pack_self_contained_chunk(clips_dir, pending_chunk_recs, chunks_dir / cname, out_dir)
                chunk_list.append({"chunk": cname, "count": len(pending_chunk_recs), "size_mb": round(mb, 2)})
                log(f"Packed self-contained {cname}: {len(pending_chunk_recs)} clips ({mb:.2f} MB)")
                pending_chunk_recs = []

            pass_rate = 100.0 * len(kept_records) / max(1, attempted)
            mean_sr = float(np.mean([r["sim_real"] for r in kept_records])) if kept_records else 0.0
            mean_st = float(np.mean([r["sim_target"] for r in kept_records])) if kept_records else 0.0
            mean_b235 = float(np.mean([r["b2_35"] for r in kept_records])) * 100 if kept_records else 0.0
            mean_b68 = float(np.mean([r["b6_8"] for r in kept_records])) * 100 if kept_records else 0.0
            log(
                f"batch={cur_bs} ({bt:.1f}s) +{batch_kept}/{cur_bs} | "
                f"kept={len(kept_records)}/{attempted} ({pass_rate:.1f}%) "
                f"dur={kept_sec/60.0:.2f}m | "
                f"simR={mean_sr:.3f} simT={mean_st:.3f} b2_35={mean_b235:.2f}% b6_8={mean_b68:.2f}% | "
                f"elapsed={(time.time()-t_start)/60.0:.1f}m | rej={dict(rejected)}"
            )

    if pending_chunk_recs:
        chunk_idx += 1
        cname = f"chunk_dl_{chunk_idx:03d}.tar.gz"
        mb = pack_self_contained_chunk(clips_dir, pending_chunk_recs, chunks_dir / cname, out_dir)
        chunk_list.append({"chunk": cname, "count": len(pending_chunk_recs), "size_mb": round(mb, 2)})
        log(f"Packed final {cname}: {len(pending_chunk_recs)} clips ({mb:.2f} MB)")

    summary = {
        "voice_id": args.voice_id,
        "mode": "online_double_lock",
        "attempted": attempted,
        "kept_count": len(kept_records),
        "kept_min": round(kept_sec / 60.0, 2),
        "pass_rate": round(len(kept_records) / max(1, attempted), 4),
        "elapsed_min": round((time.time() - t_start) / 60.0, 2),
        "rejected_counts": dict(rejected),
        "chunks": chunk_list,
    }
    (out_dir / "summary_dl.json").write_text(
        json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    log("DL_DONE! " + json.dumps(summary, ensure_ascii=False))


if __name__ == "__main__":
    main()
