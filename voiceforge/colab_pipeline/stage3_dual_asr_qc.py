#!/usr/bin/env python3
"""Stage 3: Dual-ASR (SenseVoice + Paraformer-zh via sherpa-onnx) cross-check & Baker token QC."""

from __future__ import annotations

import argparse
import json
import random
import re
import sys
from collections import defaultdict
from pathlib import Path
from typing import Any

import numpy as np
import sherpa_onnx
import soundfile as sf
from scipy.signal import resample_poly

_HERE = Path(__file__).resolve().parent
if str(_HERE) not in sys.path:
    sys.path.insert(0, str(_HERE))

from text_utils import (  # noqa: E402
    compute_cer,
    count_cjk_chars,
    has_disallowed_latin,
    load_tokens_txt,
    normalize_cn_text,
    text_to_baker_token_ids,
)

ASR_SR = 16000
_TAG_RE = re.compile(r"<\|([^|]+)\|>")


def log(msg: str) -> None:
    print(f"[Stage 3] {msg}", flush=True)


def parse_sensevoice_raw(raw_text: str) -> tuple[str, str, str]:
    tags = _TAG_RE.findall(raw_text or "")
    lang = next((t for t in tags if t in {"zh", "en", "ja", "ko", "yue", "nospeech"}), "")
    event = next((t for t in tags if t in {"Speech", "BGM", "Sing", "Applause", "Laughter"}), "")
    clean = _TAG_RE.sub("", raw_text or "").strip()
    return lang, event, clean


def ensure_terminal_punct(text: str) -> str:
    s = text.strip()
    if not s:
        return s
    if s[-1] not in ".!?,":
        s += "."
    return s


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--stage1-dir", required=True)
    parser.add_argument("--stage2-dir", required=True)
    parser.add_argument("--out-dir", required=True)
    parser.add_argument("--assets-dir", default="/content/voiceforge_assets")
    parser.add_argument("--cer-threshold", type=float, default=0.05)
    parser.add_argument("--relax-cer-threshold", type=float, default=0.08)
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
    clips = [
        json.loads(line)
        for line in (stage2_dir / "clips_meta.jsonl").read_text(encoding="utf-8").splitlines()
        if line.strip()
    ]
    if not clips:
        raise RuntimeError("No clips found in Stage 2 clips_meta.jsonl")

    tokens_path = assets_dir / "baker_base" / "tokens.txt"
    token2id = load_tokens_txt(tokens_path)

    # 1. SenseVoice INT8 (CPU, fast & returns language/event tags)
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

    log(f"Running SenseVoice pass on {len(clips)} Stage 2 clips...")
    sv_passed: list[dict[str, Any]] = []
    rejected = defaultdict(int)

    for idx, c in enumerate(clips, start=1):
        wav, sr = sf.read(c["wav_path"], dtype="float32")
        wav_16k = resample_poly(wav, 320, 441).astype(np.float32) if sr == 22050 else wav
        stream = sv_rec.create_stream()
        stream.accept_waveform(ASR_SR, wav_16k.tolist())
        sv_rec.decode_stream(stream)
        raw_sv = stream.result.text
        lang, event, sv_text = parse_sensevoice_raw(raw_sv)
        if event in {"BGM", "Sing", "Applause", "Laughter"}:
            rejected[f"sv_event_{event}"] += 1
            continue
        if lang and lang not in {"zh"}:
            rejected[f"sv_lang_{lang}"] += 1
            continue
        sv_norm = normalize_cn_text(sv_text)
        if has_disallowed_latin(sv_norm):
            rejected["sv_latin"] += 1
            continue
        n_cjk = count_cjk_chars(sv_norm)
        if n_cjk < 4:
            rejected["too_short_text"] += 1
            continue
        rate = n_cjk / max(float(c["duration_sec"]), 0.5)
        if rate < 2.0 or rate > 7.5:
            rejected["bad_speech_rate"] += 1
            continue
        c["sv_raw"] = raw_sv
        c["sv_norm"] = sv_norm
        sv_passed.append(c)

    log(f"SenseVoice kept {len(sv_passed)}/{len(clips)} clips. Loading Paraformer-zh (sherpa-onnx)...")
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

    strict_items: list[dict[str, Any]] = []
    relaxed_items: list[dict[str, Any]] = []

    for idx, c in enumerate(sv_passed, start=1):
        wav, sr = sf.read(c["wav_path"], dtype="float32")
        wav_16k = resample_poly(wav, 320, 441).astype(np.float32) if sr == 22050 else wav
        stream = pf_rec.create_stream()
        stream.accept_waveform(ASR_SR, wav_16k.tolist())
        pf_rec.decode_stream(stream)
        pf_raw = (stream.result.text or "").strip()
        pf_norm = normalize_cn_text(pf_raw)
        if has_disallowed_latin(pf_norm):
            rejected["pf_latin"] += 1
            continue
        if count_cjk_chars(pf_norm) < 4:
            rejected["pf_too_short"] += 1
            continue

        cer = compute_cer(c["sv_norm"], pf_norm)
        chosen_text = ensure_terminal_punct(c["sv_norm"])
        token_ids, oov = text_to_baker_token_ids(chosen_text, token2id, intersperse_blank=True)
        if oov:
            rejected["oov_tokens"] += 1
            continue
        if len(token_ids) < 5:
            rejected["too_few_tokens"] += 1
            continue

        c["pf_norm"] = pf_norm
        c["text"] = chosen_text
        c["token_ids"] = token_ids
        c["cer"] = round(cer, 4)

        if cer <= args.cer_threshold:
            strict_items.append(c)
        elif cer <= args.relax_cer_threshold:
            relaxed_items.append(c)
        else:
            rejected["cer_mismatch"] += 1

        if idx % 50 == 0 or idx == len(sv_passed):
            log(f"Paraformer checked {idx}/{len(sv_passed)} | strict_kept={len(strict_items)}")

    del pf_rec
    import gc
    gc.collect()

    strict_min = sum(x["duration_sec"] for x in strict_items) / 60.0
    final_items = list(strict_items)
    used_cer = args.cer_threshold
    if strict_min < 20.0 and relaxed_items:
        final_items.extend(relaxed_items)
        used_cer = args.relax_cer_threshold
        log(
            f"Strict CER<={args.cer_threshold:.2f} yielded {strict_min:.2f} min (<20m); "
            f"included {len(relaxed_items)} clips in ({args.cer_threshold:.2f}, {args.relax_cer_threshold:.2f}]."
        )

    if not final_items:
        raise RuntimeError("No utterances passed Stage 3 dual-ASR QC!")

    # Stratified train / valid split by source_stem
    rng = random.Random(42)
    by_src: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for item in final_items:
        by_src[item["source_stem"]].append(item)

    valid_items: list[dict[str, Any]] = []
    train_items: list[dict[str, Any]] = []
    target_valid = max(20, min(40, int(round(len(final_items) * 0.05))))
    valid_ratio = target_valid / float(len(final_items))

    for stem in sorted(by_src.keys()):
        group = by_src[stem]
        rng.shuffle(group)
        n_val = int(round(len(group) * valid_ratio))
        if len(group) >= 8 and n_val == 0 and len(valid_items) < target_valid:
            n_val = 1
        valid_items.extend(group[:n_val])
        train_items.extend(group[n_val:])

    # Top up or trim valid set cleanly
    if len(valid_items) < min(15, len(final_items) // 5):
        rng.shuffle(train_items)
        need = min(20, len(final_items) // 5) - len(valid_items)
        valid_items.extend(train_items[:need])
        train_items = train_items[need:]

    (out_dir / "train_manifest.jsonl").write_text(
        "\n".join(json.dumps(x, ensure_ascii=False) for x in train_items) + "\n",
        encoding="utf-8",
    )
    (out_dir / "valid_manifest.jsonl").write_text(
        "\n".join(json.dumps(x, ensure_ascii=False) for x in valid_items) + "\n",
        encoding="utf-8",
    )

    s1_stats = json.loads((stage1_dir / "stage1_stats.json").read_text(encoding="utf-8"))
    s2_stats = json.loads((stage2_dir / "stage2_stats.json").read_text(encoding="utf-8"))
    kept_min = round(sum(x["duration_sec"] for x in final_items) / 60.0, 2)

    funnel = {
        "stage1_raw_files": s1_stats["input_files"],
        "stage1_raw_duration_min": s1_stats["total_duration_min"],
        "stage2_raw_vad_min": s2_stats["raw_vad_min"],
        "stage2_quality_passed_min": s2_stats["quality_passed_min"],
        "stage2_main_speaker_min": s2_stats["kept_duration_min"],
        "stage2_main_speaker_clips": s2_stats["kept_clips"],
        "stage2_sim_threshold": s2_stats["speaker_sim_threshold"],
        "stage2_mean_speaker_sim": s2_stats["mean_speaker_sim"],
        "stage3_sv_passed_clips": len(sv_passed),
        "stage3_strict_cer_clips": len(strict_items),
        "stage3_strict_cer_min": round(strict_min, 2),
        "stage3_used_cer_threshold": used_cer,
        "stage3_kept_clips": len(final_items),
        "stage3_kept_duration_min": kept_min,
        "stage3_train_clips": len(train_items),
        "stage3_valid_clips": len(valid_items),
        "stage3_mean_cer": round(float(np.mean([x["cer"] for x in final_items])), 4),
        "stage3_rejected_breakdown": dict(rejected),
    }
    (out_dir / "funnel_report.json").write_text(json.dumps(funnel, ensure_ascii=False, indent=2), encoding="utf-8")
    done_file.write_text("ok\n", encoding="utf-8")
    log(
        f"Stage 3 complete: {kept_min} min ({len(final_items)} clips: train={len(train_items)}, valid={len(valid_items)}), "
        f"mean CER={funnel['stage3_mean_cer']:.4f}"
    )


if __name__ == "__main__":
    main()
