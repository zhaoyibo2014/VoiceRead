#!/usr/bin/env python3
"""Stage 3 (Distill): Teacher voice cloning (Qwen3-TTS-1.7B-Base) + acoustic/ASR QA -> Baker manifests."""

from __future__ import annotations

import argparse
import gc
import json
import math
import random
import shutil
import sys
import time
from collections import Counter
from pathlib import Path
from typing import Any

import numpy as np
import pyloudnorm as pyln
import sherpa_onnx
import soundfile as sf
import torch
from scipy.signal import resample_poly

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from stage2_vad_cluster import VAD_SR, extract_speaker_embedding, polish_clip_22k  # noqa: E402
from stage3_dual_asr_qc import ensure_terminal_punct, parse_sensevoice_raw  # noqa: E402
from text_utils import compute_cer, has_disallowed_latin, load_tokens_txt, normalize_cn_text, text_to_baker_token_ids  # noqa: E402

TARGET_SR = 22050
TEACHER_MODEL_ID = "Qwen/Qwen3-TTS-12Hz-1.7B-Base"


def log(msg: str) -> None:
    print(f"[Stage 3 Distill] {msg}", flush=True)


def _resample_audio(audio: np.ndarray, orig_sr: int, target_sr: int) -> np.ndarray:
    if orig_sr == target_sr or len(audio) == 0:
        return audio.astype(np.float32, copy=False)
    g = math.gcd(target_sr, orig_sr)
    return resample_poly(audio, target_sr // g, orig_sr // g).astype(np.float32)


def _trim_silence(audio: np.ndarray, sr: int, top_db: float = 42.0, margin_sec: float = 0.015) -> np.ndarray:
    if len(audio) == 0:
        return audio
    frame = max(1, int(0.010 * sr))
    peak = float(np.max(np.abs(audio)))
    if peak < 1e-6:
        return audio
    thresh = peak * (10.0 ** (-top_db / 20.0))
    above = np.flatnonzero(np.abs(audio) >= thresh)
    if len(above) == 0:
        return audio
    margin = int(margin_sec * sr)
    s_idx = max(0, int(above[0]) - margin)
    e_idx = min(len(audio), int(above[-1]) + margin + frame // 2)
    return audio[s_idx:e_idx].astype(np.float32, copy=False)


def _init_asr_and_spk(assets_dir: Path) -> tuple[Any, Any, Any]:
    sv_dir = assets_dir / "sensevoice"
    sv_model = sv_dir / "model.int8.onnx"
    if not sv_model.exists():
        sv_model = sv_dir / "model.onnx"
    sv_rec = sherpa_onnx.OfflineRecognizer.from_sense_voice(
        model=str(sv_model),
        tokens=str(sv_dir / "tokens.txt"),
        num_threads=4,
        use_itn=True,
        debug=False,
        language="zh",
    )

    pf_dir = assets_dir / "paraformer"
    pf_model = pf_dir / "model.int8.onnx"
    if not pf_model.exists():
        pf_model = pf_dir / "model.onnx"
    pf_rec = sherpa_onnx.OfflineRecognizer.from_paraformer(
        paraformer=str(pf_model),
        tokens=str(pf_dir / "tokens.txt"),
        num_threads=4,
        debug=False,
        provider="cpu",
    )

    spk_ext = sherpa_onnx.SpeakerEmbeddingExtractor(
        sherpa_onnx.SpeakerEmbeddingExtractorConfig(
            model=str(assets_dir / "3dspeaker_eres2net.onnx"),
            num_threads=4,
            debug=False,
            provider="cpu",
        )
    )
    return sv_rec, pf_rec, spk_ext


def _transcribe_dual(sv_rec: Any, pf_rec: Any, audio_16k: np.ndarray) -> tuple[str, str, str, str, float]:
    s1 = sv_rec.create_stream()
    s1.accept_waveform(VAD_SR, audio_16k.tolist())
    sv_rec.decode_stream(s1)
    lang, event, sv_clean = parse_sensevoice_raw(s1.result.text)

    s2 = pf_rec.create_stream()
    s2.accept_waveform(VAD_SR, audio_16k.tolist())
    pf_rec.decode_stream(s2)
    pf_clean = s2.result.text.strip()

    sv_norm = normalize_cn_text(sv_clean)
    pf_norm = normalize_cn_text(pf_clean)
    dual_cer = compute_cer(sv_norm, pf_norm) if (sv_norm and pf_norm) else 1.0
    return lang, event, sv_clean, pf_norm, dual_cer


def select_golden_reference(
    stage2_dir: Path,
    out_dir: Path,
    sv_rec: Any,
    pf_rec: Any,
    spk_ext: Any,
    centroid: np.ndarray,
) -> dict[str, Any]:
    ref_cand_path = stage2_dir / "ref_candidates.json"
    if not ref_cand_path.is_file():
        raise RuntimeError(f"NO_CLEAN_RAW_REF: missing {ref_cand_path}")
    candidates = json.loads(ref_cand_path.read_text(encoding="utf-8"))
    if not candidates:
        raise RuntimeError("NO_CLEAN_RAW_REF: ref_candidates.json is empty")

    scored: list[dict[str, Any]] = []
    for c in candidates:
        wav_p = Path(c["wav_path"])
        if not wav_p.is_file():
            continue
        wav, sr = sf.read(wav_p, dtype="float32")
        if wav.ndim > 1:
            wav = wav.mean(axis=1)
        dur_sec = len(wav) / float(sr)
        if dur_sec < 3.5:
            continue
        wav_16k = _resample_audio(wav, sr, VAD_SR)
        spk_sim = float(np.dot(extract_speaker_embedding(spk_ext, wav_16k), centroid))
        lang, event, sv_clean, pf_norm, dual_cer = _transcribe_dual(sv_rec, pf_rec, wav_16k)
        sv_norm = normalize_cn_text(sv_clean)
        if has_disallowed_latin(sv_norm) or not sv_norm:
            continue
        if lang not in ("zh", "") or event not in ("Speech", ""):
            continue
        rank_score = spk_sim - 2.0 * dual_cer + 0.005 * min(float(c.get("vocal_to_bgm_db", 0.0)), 40.0)
        scored.append(
            {
                **c,
                "duration_sec": round(dur_sec, 3),
                "ref_speaker_sim": round(spk_sim, 4),
                "dual_asr_cer": round(float(dual_cer), 4),
                "sv_text": sv_clean,
                "sv_norm": sv_norm,
                "pf_norm": pf_norm,
                "score": round(float(rank_score), 4),
            }
        )

    strict = [
        x
        for x in scored
        if x["dual_asr_cer"] <= 0.03 and x["ref_speaker_sim"] >= 0.80 and x["duration_sec"] >= 4.5
    ]
    pool = strict
    relaxed = False
    if not pool:
        pool = [x for x in scored if x["dual_asr_cer"] <= 0.08 and x["ref_speaker_sim"] >= 0.72]
        relaxed = True
    if not pool:
        raise RuntimeError(f"NO_CLEAN_RAW_REF: no candidate passed ASR/speaker check (scored={len(scored)})")

    winner = max(pool, key=lambda x: x["score"])
    ref_out_wav = out_dir / "teacher_ref.wav"
    shutil.copy2(winner["wav_path"], ref_out_wav)
    winner["teacher_ref_wav"] = str(ref_out_wav)
    winner["relaxed_selection"] = relaxed
    # Prefer punctuated SenseVoice clean text (converted digits if any) for natural Qwen3-TTS prosody
    ref_text = winner["sv_text"].strip()
    if any(ch.isdigit() for ch in ref_text):
        ref_text = winner["sv_norm"]
    winner["ref_text_prompt"] = ref_text

    (out_dir / "teacher_ref.json").write_text(json.dumps(winner, ensure_ascii=False, indent=2), encoding="utf-8")
    log(
        f"Selected teacher_ref: {Path(winner['wav_path']).name} (dur={winner['duration_sec']:.2f}s, "
        f"sim={winner['ref_speaker_sim']:.3f}, dual_CER={winner['dual_asr_cer']:.4f}, "
        f"raw={not winner.get('fallback_demucs', False)}, relaxed={relaxed}) | text={ref_text}"
    )
    return winner


def select_syllable_balanced_sentences(
    candidates_json: Path,
    token2id: dict[str, int],
    max_sentences: int,
    exclude_norms: set[str] | None = None,
    preserve_order: bool = False,
) -> tuple[list[dict[str, Any]], int]:
    data = json.loads(candidates_json.read_text(encoding="utf-8"))
    raw_sentences: list[str] = data.get("sentences", [])
    punct_tokens = {" ", "_", ",", ".", "!", "?", ":", ";", "-"}
    excl = exclude_norms or set()

    valid_pool: list[dict[str, Any]] = []
    seen_norm: set[str] = set()
    for raw_s in raw_sentences:
        norm = normalize_cn_text(raw_s)
        if not norm or norm in seen_norm or has_disallowed_latin(norm):
            continue
        term_norm = ensure_terminal_punct(norm)
        if norm in excl or term_norm in excl or raw_s in excl:
            continue
        tok_ids, oov = text_to_baker_token_ids(norm, token2id, intersperse_blank=True)
        if oov or len(tok_ids) < 8:
            continue
        phonemes = {
            tid
            for tid in tok_ids
            if tid not in {token2id.get(p, -1) for p in punct_tokens}
        }
        if not phonemes:
            continue
        seen_norm.add(norm)
        valid_pool.append(
            {
                "raw_text": raw_s,
                "norm_text": term_norm,
                "token_ids": tok_ids,
                "phonemes": phonemes,
            }
        )

    if not valid_pool:
        raise RuntimeError(f"No OOV-free sentences found in {candidates_json}")

    target_n = min(max_sentences, len(valid_pool))
    if preserve_order:
        ordered = valid_pool[:target_n]
        covered = {tid for it in ordered for tid in it["phonemes"]}
        for it in ordered:
            it.pop("phonemes", None)
        log(
            f"Filtered {len(valid_pool)}/{len(raw_sentences)} zero-OOV sentences (order preserved, "
            f"excluded={len(excl)}); selected {len(ordered)} ({len(covered)} unique tokens)."
        )
        return ordered, len(covered)

    # Greedy coverage maximization over Baker pinyin-tone token IDs
    freq: Counter[int] = Counter()
    for it in valid_pool:
        freq.update(it["phonemes"])
    weights = {tid: 1.0 + 3.0 / (freq[tid] ** 0.5) for tid in freq}

    covered: set[int] = set()
    remaining = list(range(len(valid_pool)))
    ordered: list[dict[str, Any]] = []

    while len(ordered) < target_n and remaining:
        best_pos = 0
        best_score = -1.0
        for pos, idx in enumerate(remaining):
            uncov = valid_pool[idx]["phonemes"] - covered
            sc = sum(weights[t] for t in uncov) if uncov else 0.0
            if sc > best_score:
                best_score = sc
                best_pos = pos
        if best_score <= 0.0:
            # All unique syllables covered; round-robin remaining items for natural prosody variety
            step = max(1, len(remaining) // max(1, target_n - len(ordered)))
            for idx in remaining[::step]:
                if len(ordered) >= target_n:
                    break
                ordered.append(valid_pool[idx])
            break
        chosen_idx = remaining.pop(best_pos)
        chosen = valid_pool[chosen_idx]
        covered.update(chosen["phonemes"])
        ordered.append(chosen)

    for it in ordered:
        it.pop("phonemes", None)
    log(
        f"Filtered {len(valid_pool)}/{len(raw_sentences)} zero-OOV sentences; "
        f"selected {len(ordered)} ordered by Baker token coverage ({len(covered)} unique tokens)."
    )
    return ordered, len(covered)


def _auto_qwen_batch_size() -> int:
    if not torch.cuda.is_available():
        return 2
    props = torch.cuda.get_device_properties(0)
    vram_gb = props.total_memory / (1024 ** 3)
    return 32 if vram_gb >= 35.0 else 16


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--stage1-dir", required=True)
    parser.add_argument("--stage2-dir", required=True)
    parser.add_argument("--out-dir", required=True)
    parser.add_argument("--assets-dir", default="/content/voiceforge_assets")
    parser.add_argument("--candidates-json", required=True, help="Path to distill_candidates.json")
    parser.add_argument("--target-count", type=int, default=1600)
    parser.add_argument("--max-attempts", type=int, default=0)
    parser.add_argument("--min-kept-min", type=float, default=40.0)
    parser.add_argument("--sim-threshold", type=float, default=0.78)
    parser.add_argument("--cer-threshold", type=float, default=0.03)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--append-existing", action="store_true")
    parser.add_argument("--skip-if-done", action="store_true")
    args = parser.parse_args()

    stage1_dir = Path(args.stage1_dir)
    stage2_dir = Path(args.stage2_dir)
    out_dir = Path(args.out_dir)
    assets_dir = Path(args.assets_dir)
    done_file = out_dir / "stage3.done"
    if args.skip_if_done and done_file.exists():
        log("stage3.done exists; skipping Stage 3.")
        return

    out_dir.mkdir(parents=True, exist_ok=True)
    clips_dir = out_dir / "clips"
    clips_dir.mkdir(parents=True, exist_ok=True)

    sv_rec, pf_rec, spk_ext = _init_asr_and_spk(assets_dir)
    centroid = np.load(stage2_dir / "speaker_centroid.npy").astype(np.float32)
    centroid /= max(float(np.linalg.norm(centroid)), 1e-8)

    existing_records: list[dict[str, Any]] = []
    existing_norms: set[str] = set()
    prev_funnel: dict[str, Any] | None = None

    if args.append_existing:
        for mf_name in ("train_manifest.jsonl", "valid_manifest.jsonl"):
            mf_p = out_dir / mf_name
            if mf_p.is_file():
                for line in mf_p.read_text(encoding="utf-8").splitlines():
                    if line.strip():
                        rec = json.loads(line)
                        if Path(rec["wav_path"]).is_file():
                            existing_records.append(rec)
                            for k in ("raw_text", "norm_text"):
                                if rec.get(k):
                                    existing_norms.add(rec[k])
        prev_fn_path = out_dir / "funnel_report.json"
        if prev_fn_path.is_file():
            prev_funnel = json.loads(prev_fn_path.read_text(encoding="utf-8"))
        ref_json_p = out_dir / "teacher_ref.json"
        ref_wav_p = out_dir / "teacher_ref.wav"
        if not ref_json_p.is_file() or not ref_wav_p.is_file():
            raise RuntimeError("Missing existing teacher_ref.json / teacher_ref.wav for --append-existing")
        ref_info = json.loads(ref_json_p.read_text(encoding="utf-8"))
        ref_info["teacher_ref_wav"] = str(ref_wav_p)
        existing_sec = sum(float(r["duration_sec"]) for r in existing_records)
        log(
            f"Append mode: loaded {len(existing_records)} existing clips ({existing_sec / 60.0:.2f} min); "
            f"reusing {ref_wav_p.name}."
        )
    else:
        existing_sec = 0.0
        ref_info = select_golden_reference(stage2_dir, out_dir, sv_rec, pf_rec, spk_ext, centroid)

    token2id = load_tokens_txt(assets_dir / "baker_base" / "tokens.txt")
    if args.append_existing:
        max_pool_read = args.max_attempts if args.max_attempts > 0 else max(args.target_count + 400, 2400)
        sent_pool, unique_tokens_pool = select_syllable_balanced_sentences(
            Path(args.candidates_json),
            token2id=token2id,
            max_sentences=max_pool_read,
            exclude_norms=existing_norms,
            preserve_order=True,
        )
    else:
        max_attempts = args.max_attempts if args.max_attempts > 0 else int(round(args.target_count * 1.35))
        sent_pool, unique_tokens_pool = select_syllable_balanced_sentences(
            Path(args.candidates_json),
            token2id=token2id,
            max_sentences=max_attempts,
            exclude_norms=existing_norms,
            preserve_order=False,
        )

    from qwen_tts import Qwen3TTSModel

    log(f"Loading Teacher {TEACHER_MODEL_ID} (bfloat16, sdpa)...")
    t0 = time.time()
    teacher = Qwen3TTSModel.from_pretrained(
        TEACHER_MODEL_ID,
        device_map="cuda:0" if torch.cuda.is_available() else "cpu",
        dtype=torch.bfloat16 if torch.cuda.is_available() else torch.float32,
        attn_implementation="sdpa",
    )
    prompt_items = teacher.create_voice_clone_prompt(
        ref_audio=ref_info["teacher_ref_wav"],
        ref_text=ref_info["ref_text_prompt"],
        x_vector_only_mode=False,
    )
    prompt_item = prompt_items[0]
    batch_size = _auto_qwen_batch_size()
    log(f"Teacher ready in {time.time() - t0:.1f}s (batch_size={batch_size}). Synthesizing target={args.target_count}...")

    all_records: list[dict[str, Any]] = []
    strict_count = 0
    strict_sec = 0.0
    rejected: Counter[str] = Counter()
    attempted = 0
    idx_ptr = 0
    t_syn = time.time()
    clip_prefix = "distill_ext" if args.append_existing else "distill"

    def _should_continue() -> bool:
        if idx_ptr >= len(sent_pool):
            return False
        if args.append_existing:
            need_more_attempts = attempted < args.target_count
            need_more_dur = (existing_sec + strict_sec) < args.min_kept_min * 60.0
            return need_more_attempts or need_more_dur
        return strict_count < args.target_count

    while _should_continue():
        cur_bs = min(batch_size, len(sent_pool) - idx_ptr)
        batch = sent_pool[idx_ptr : idx_ptr + cur_bs]
        texts = [item["raw_text"] for item in batch]

        while True:
            try:
                wavs, sr_q = teacher.generate_voice_clone(
                    text=texts,
                    language=["Chinese"] * len(texts),
                    voice_clone_prompt=[prompt_item] * len(texts),
                    non_streaming_mode=True,
                    max_new_tokens=192,
                    temperature=0.7,
                    top_p=0.9,
                )
                break
            except torch.cuda.OutOfMemoryError:
                torch.cuda.empty_cache()
                if batch_size <= 2:
                    raise
                batch_size = max(2, batch_size // 2)
                cur_bs = min(batch_size, len(batch))
                batch = batch[:cur_bs]
                texts = [item["raw_text"] for item in batch]
                log(f"CUDA OOM -> backed off batch_size to {batch_size}")

        idx_ptr += cur_bs

        for item, raw_wav in zip(batch, wavs):
            attempted += 1
            wav_np = np.asarray(raw_wav, dtype=np.float32)
            if wav_np.ndim > 1:
                wav_np = wav_np.mean(axis=1)
            wav_np = _trim_silence(wav_np, int(sr_q))
            wav_22k = polish_clip_22k(_resample_audio(wav_np, int(sr_q), TARGET_SR))
            dur_sec = len(wav_22k) / float(TARGET_SR)
            if dur_sec < 1.8 or dur_sec > 11.5:
                rejected["bad_duration"] += 1
                continue
            rms = float(np.sqrt(np.mean(wav_22k ** 2) + 1e-12))
            if rms < 0.008:
                rejected["low_rms"] += 1
                continue

            wav_16k = _resample_audio(wav_22k, TARGET_SR, VAD_SR)
            spk_sim = float(np.dot(extract_speaker_embedding(spk_ext, wav_16k), centroid))

            s_sv = sv_rec.create_stream()
            s_sv.accept_waveform(VAD_SR, wav_16k.tolist())
            sv_rec.decode_stream(s_sv)
            _, _, sv_clean = parse_sensevoice_raw(s_sv.result.text)
            cer = compute_cer(item["norm_text"], normalize_cn_text(sv_clean))

            clip_id = f"{clip_prefix}_{attempted:04d}"
            wav_out = clips_dir / f"{clip_id}.wav"
            sf.write(wav_out, wav_22k, TARGET_SR, subtype="PCM_16")

            rec = {
                "clip_id": clip_id,
                "source_file": "qwen3_tts_distill",
                "source_stem": "qwen3_tts_distill",
                "wav_path": str(wav_out),
                "duration_sec": round(dur_sec, 3),
                "raw_text": item["raw_text"],
                "norm_text": item["norm_text"],
                "asr_sv": sv_clean,
                "cer": round(float(cer), 4),
                "speaker_sim": round(float(spk_sim), 4),
                "token_ids": item["token_ids"],
            }
            all_records.append(rec)

            if spk_sim >= args.sim_threshold and cer <= args.cer_threshold:
                strict_count += 1
                strict_sec += dur_sec
                if strict_count == 1:
                    # Save a 24 kHz Teacher audition copy alongside teacher_ref.wav
                    sample_24k = _resample_audio(wav_22k, TARGET_SR, 24000)
                    meter = pyln.Meter(24000)
                    try:
                        ld = float(meter.integrated_loudness(sample_24k.astype(np.float64)))
                        if np.isfinite(ld) and ld > -70.0:
                            sample_24k = pyln.normalize.loudness(sample_24k.astype(np.float64), ld, -20.0).astype(np.float32)
                    except Exception:
                        pass
                    pk = float(np.max(np.abs(sample_24k))) if len(sample_24k) else 0.0
                    if pk > 0.92:
                        sample_24k *= 0.92 / pk
                    sf.write(out_dir / "teacher_sample_01.wav", sample_24k, 24000, subtype="PCM_16")
            else:
                if spk_sim < args.sim_threshold:
                    rejected["low_sim"] += 1
                if cer > args.cer_threshold:
                    rejected["high_cer"] += 1

        if idx_ptr % (batch_size * 5) == 0 or strict_count >= args.target_count or idx_ptr >= len(sent_pool):
            log(
                f"Progress {idx_ptr}/{len(sent_pool)} attempted | strict_kept={strict_count} "
                f"({strict_sec / 60.0:.2f} min) | elapsed={time.time() - t_syn:.0f}s"
            )

    # Explicitly release Teacher GPU VRAM before Stage 4
    del teacher, prompt_items, prompt_item
    gc.collect()
    if torch.cuda.is_available():
        torch.cuda.empty_cache()

    new_kept_items = [
        r for r in all_records if r["speaker_sim"] >= args.sim_threshold and r["cer"] <= args.cer_threshold
    ]
    used_sim_thr = float(args.sim_threshold)
    used_cer_thr = float(args.cer_threshold)

    if (existing_sec + sum(r["duration_sec"] for r in new_kept_items)) / 60.0 < args.min_kept_min:
        alt = [r for r in all_records if r["speaker_sim"] >= 0.74 and r["cer"] <= 0.05]
        if sum(r["duration_sec"] for r in alt) > sum(r["duration_sec"] for r in new_kept_items):
            new_kept_items = alt
            used_sim_thr = 0.74
            used_cer_thr = 0.05
            log(
                f"Relaxed new distill QA to sim>=0.74, CER<=0.05 -> "
                f"{len(new_kept_items)} new clips ({sum(r['duration_sec'] for r in new_kept_items)/60.0:.2f} min)"
            )

    new_kept_set = {r["clip_id"] for r in new_kept_items}
    for r in all_records:
        if r["clip_id"] not in new_kept_set:
            Path(r["wav_path"]).unlink(missing_ok=True)

    kept_items = existing_records + new_kept_items
    kept_min = round(sum(r["duration_sec"] for r in kept_items) / 60.0, 2)
    if kept_min < args.min_kept_min:
        raise RuntimeError(f"LOW_DISTILL_CORPUS_MIN={kept_min} (< {args.min_kept_min})")

    # Make sure teacher_sample_01.wav exists even if strict_count was 0 before relaxation
    sample01 = out_dir / "teacher_sample_01.wav"
    if not sample01.exists() and kept_items:
        w22, _ = sf.read(kept_items[0]["wav_path"], dtype="float32")
        sf.write(sample01, _resample_audio(w22, TARGET_SR, 24000), 24000, subtype="PCM_16")

    rng = random.Random(args.seed)
    shuffled = list(kept_items)
    rng.shuffle(shuffled)
    target_valid = max(60, min(100, int(round(len(shuffled) * 0.05))))
    valid_items = shuffled[:target_valid]
    train_items = shuffled[target_valid:]

    (out_dir / "train_manifest.jsonl").write_text(
        "\n".join(json.dumps(x, ensure_ascii=False) for x in train_items) + "\n",
        encoding="utf-8",
    )
    (out_dir / "valid_manifest.jsonl").write_text(
        "\n".join(json.dumps(x, ensure_ascii=False) for x in valid_items) + "\n",
        encoding="utf-8",
    )

    if prev_funnel:
        s1_raw_files = prev_funnel.get("stage1_raw_files", 25)
        s1_raw_dur = prev_funnel.get("stage1_raw_duration_min", 48.03)
        s2_raw_vad = prev_funnel.get("stage2_raw_vad_min", 0.0)
        s2_qual_min = prev_funnel.get("stage2_quality_passed_min", 0.0)
        s2_kept_min = prev_funnel.get("stage2_main_speaker_min", 0.0)
        s2_kept_clips = prev_funnel.get("stage2_main_speaker_clips", 0)
        s2_sim_thr = prev_funnel.get("stage2_sim_threshold", 0.67)
        s2_mean_sim = prev_funnel.get("stage2_mean_speaker_sim", 0.0)
        base_attempted = int(prev_funnel.get("stage3_attempted", 0))
        base_strict = int(prev_funnel.get("stage3_strict_clips", 0))
    else:
        s1_stats = json.loads((stage1_dir / "stage1_stats.json").read_text(encoding="utf-8"))
        s2_stats = json.loads((stage2_dir / "stage2_stats.json").read_text(encoding="utf-8"))
        s1_raw_files = s1_stats["input_files"]
        s1_raw_dur = s1_stats["total_duration_min"]
        s2_raw_vad = s2_stats["raw_vad_min"]
        s2_qual_min = s2_stats["quality_passed_min"]
        s2_kept_min = s2_stats["kept_duration_min"]
        s2_kept_clips = s2_stats["kept_clips"]
        s2_sim_thr = s2_stats["speaker_sim_threshold"]
        s2_mean_sim = s2_stats["mean_speaker_sim"]
        base_attempted = 0
        base_strict = 0

    punct_ids = {token2id.get(p, -1) for p in (" ", "_", ",", ".", "!", "?", ":", ";", "-")}
    kept_tokens = {tid for it in kept_items for tid in it["token_ids"] if tid not in punct_ids}

    funnel = {
        "pipeline": "distill",
        "teacher_model": TEACHER_MODEL_ID,
        "teacher_ref": {
            "wav": ref_info.get("teacher_ref_wav", str(out_dir / "teacher_ref.wav")),
            "source_file": ref_info.get("source_file"),
            "duration_sec": ref_info.get("duration_sec"),
            "speaker_sim": ref_info.get("ref_speaker_sim", ref_info.get("speaker_sim")),
            "dual_asr_cer": ref_info.get("dual_asr_cer"),
            "vocal_to_bgm_db": ref_info.get("vocal_to_bgm_db"),
            "fallback_demucs": ref_info.get("fallback_demucs", False),
            "ref_text": ref_info.get("ref_text_prompt", ref_info.get("ref_text")),
        },
        "stage1_raw_files": s1_raw_files,
        "stage1_raw_duration_min": s1_raw_dur,
        "stage2_raw_vad_min": s2_raw_vad,
        "stage2_quality_passed_min": s2_qual_min,
        "stage2_main_speaker_min": s2_kept_min,
        "stage2_main_speaker_clips": s2_kept_clips,
        "stage2_sim_threshold": s2_sim_thr,
        "stage2_mean_speaker_sim": s2_mean_sim,
        "stage3_attempted": base_attempted + attempted,
        "stage3_strict_clips": base_strict + strict_count,
        "stage3_append_new_kept": len(new_kept_items),
        "stage3_append_new_min": round(sum(r["duration_sec"] for r in new_kept_items) / 60.0, 2),
        "stage3_used_sim_threshold": used_sim_thr,
        "stage3_used_cer_threshold": used_cer_thr,
        "stage3_kept_clips": len(kept_items),
        "stage3_kept_duration_min": kept_min,
        "stage3_train_clips": len(train_items),
        "stage3_valid_clips": len(valid_items),
        "stage3_mean_cer": round(float(np.mean([x["cer"] for x in kept_items])), 4),
        "stage3_mean_speaker_sim": round(float(np.mean([x["speaker_sim"] for x in kept_items])), 4),
        "unique_baker_tokens_pool": unique_tokens_pool,
        "unique_baker_tokens_covered": len(kept_tokens),
        "stage3_rejected_breakdown": dict(rejected),
    }
    (out_dir / "funnel_report.json").write_text(json.dumps(funnel, ensure_ascii=False, indent=2), encoding="utf-8")
    done_file.write_text("ok\n", encoding="utf-8")
    log(
        f"Stage 3 Distill complete: {kept_min} min ({len(kept_items)} clips: train={len(train_items)}, valid={len(valid_items)}), "
        f"mean_sim={funnel['stage3_mean_speaker_sim']:.4f}, mean_CER={funnel['stage3_mean_cer']:.4f}, "
        f"tokens_covered={len(kept_tokens)}"
    )


if __name__ == "__main__":
    main()
