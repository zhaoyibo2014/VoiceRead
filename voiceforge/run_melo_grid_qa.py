#!/usr/bin/env python3
"""Phase 1A local 12-sentence grid QA for exported FP32 MeloTTS ONNX.

Runs sherpa_onnx 2.0.3 across:
  noiseScale in {0.35, 0.45, 0.55} x noiseScaleW in {0.60, 0.80} (lengthScale=1.0)
comparing Raw output vs 01_warm_guard_7800 DSP post-processing, and outputs
a complete Markdown + JSON comparison table plus Top-2 audition WAV bundles.
"""

from __future__ import annotations

import argparse
import json
import re
import shutil
import sys
from pathlib import Path
from typing import Any

import numpy as np
import soundfile as sf
from pypinyin import Style, lazy_pinyin

_VF = Path(__file__).resolve().parent
if str(_VF) not in sys.path:
    sys.path.insert(0, str(_VF))

from eval_audio_qa import (  # noqa: E402
    DEFAULT_MODELS,
    DEFAULT_ROOT,
    DEFAULT_SUITE,
    LocalQaModels,
    dir_size_mb,
    evaluate_entries,
    render_markdown,
    synthesize_sherpa_vits,
)


def compute_py_cer(ref_text: str, hyp_text: str) -> float:
    """Pinyin-level edit distance (matches SOP Section 4, forgiving novel homophones)."""
    def to_py(s: str) -> list[str]:
        s = re.sub(r"[^\u4e00-\u9fff0-9a-zA-Z]", "", s)
        return lazy_pinyin(s, style=Style.NORMAL)
    a, b = to_py(ref_text), to_py(hyp_text)
    if not a:
        return 0.0
    m, n = len(a), len(b)
    dp = list(range(n + 1))
    for i in range(1, m + 1):
        prev = dp[0]
        dp[0] = i
        for j in range(1, n + 1):
            cur = dp[j]
            cost = 0 if a[i - 1] == b[j - 1] else 1
            dp[j] = min(dp[j] + 1, dp[j - 1] + 1, prev + cost)
            prev = cur
    return round(dp[n] / float(m), 4)

GRID_NOISE_SCALES = [0.35, 0.45, 0.55]
GRID_NOISE_SCALE_WS = [0.60, 0.80]
DSP_PRESET = "01_warm_guard_7800"


def score_run(s: dict[str, Any]) -> tuple[int, float]:
    """Higher is better: count of green metrics, then weighted quality score."""
    greens = 0
    if s["cos_sim"] >= 0.78:
        greens += 1
    if s["cer"] <= 0.03:
        greens += 1
    if s["mod_8_20hz"] <= 0.110:
        greens += 1
    if s["b6_8"] <= 0.022:
        greens += 1
    if s["b8_11"] <= 0.009:
        greens += 1
    if s["floor5_db"] <= -35.0:
        greens += 1
    composite = (
        s["cos_sim"] * 2.0
        - s["cer"] * 5.0
        - max(0.0, s["mod_8_20hz"] - 0.100) * 10.0
        - s["b6_8"] * 12.0
        - s["b8_11"] * 20.0
    )
    return (greens, composite)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--model-dir", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--root", type=Path, default=DEFAULT_ROOT)
    parser.add_argument("--models-dir", type=Path, default=DEFAULT_MODELS)
    parser.add_argument("--suite", type=Path, default=DEFAULT_SUITE)
    parser.add_argument("--threads", type=int, default=4)
    parser.add_argument("--sid", type=int, default=0)
    args = parser.parse_args()

    args.out_dir.mkdir(parents=True, exist_ok=True)
    qa = LocalQaModels(args.models_dir, num_threads=args.threads)

    anchors_dir = args.root / "distill_corpus_v3_refA_24k" / "anchors"
    centroid_emb = np.load(anchors_dir / "real_creator_centroid.npy").astype(np.float32)
    extra_npys = [p for p in sorted(anchors_dir.glob("*.npy")) if p.name != "real_creator_centroid.npy"]
    if extra_npys:
        teacher_ref_emb = np.load(extra_npys[0]).astype(np.float32)
    else:
        wav_cands = sorted(anchors_dir.glob("*.wav"))
        if wav_cands:
            ref_y, ref_sr = sf.read(wav_cands[0], dtype="float32")
            teacher_ref_emb = qa.extract_embedding(ref_y, ref_sr)
        else:
            teacher_ref_emb = centroid_emb

    suite_items = json.loads(args.suite.read_text(encoding="utf-8"))["items"]
    model_size_mb = dir_size_mb(args.model_dir)
    onnx_mb = dir_size_mb(args.model_dir / "model.onnx")

    all_reports: list[dict[str, Any]] = []

    for ns in GRID_NOISE_SCALES:
        for nsw in GRID_NOISE_SCALE_WS:
            tag = f"ns{ns:.2f}_nsw{nsw:.2f}"
            for mode, dsp in [("raw", None), ("dsp", DSP_PRESET)]:
                run_name = f"{tag}_{mode}"
                run_dir = args.out_dir / "runs" / run_name
                wav_dir = run_dir / "wavs"
                print(f"[GridQA] Running {run_name} (dsp={dsp})...", flush=True)
                entries, mean_rtf = synthesize_sherpa_vits(
                    args.model_dir,
                    suite_items,
                    wav_dir,
                    noise_scale=ns,
                    noise_scale_w=nsw,
                    length_scale=1.0,
                    sid=args.sid,
                    num_threads=args.threads,
                    dsp_preset_name=dsp,
                )
                report = evaluate_entries(
                    entries,
                    qa=qa,
                    centroid_emb=centroid_emb,
                    teacher_ref_emb=teacher_ref_emb,
                    label=run_name,
                    model_size_mb=model_size_mb,
                    mean_rtf=mean_rtf,
                )
                for it in report["items"]:
                    it["py_cer"] = compute_py_cer(it["text"], it["asr_sv"])
                report["summary"]["py_cer"] = round(
                    float(np.mean([it["py_cer"] for it in report["items"]])), 4
                )
                abc_items = [it for it in report["items"] if not it["id"].startswith("D")]
                report["summary"]["abc_py_cer"] = round(
                    float(np.mean([it["py_cer"] for it in abc_items])), 4
                )
                report["meta"] = {
                    "noise_scale": ns,
                    "noise_scale_w": nsw,
                    "mode": mode,
                    "dsp_preset": dsp,
                    "onnx_size_mb": onnx_mb,
                    "pack_size_mb": model_size_mb,
                    "wav_dir": str(wav_dir),
                }
                (run_dir / "qa_report.json").write_text(
                    json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
                )
                (run_dir / "qa_report.md").write_text(render_markdown(report), encoding="utf-8")
                all_reports.append(report)

    # Rank DSP runs and pick Top-2 grid combos for audition
    dsp_reports = [r for r in all_reports if r["meta"]["mode"] == "dsp"]
    dsp_reports.sort(key=lambda r: score_run(r["summary"]), reverse=True)
    top2_tags = [
        f"ns{r['meta']['noise_scale']:.2f}_nsw{r['meta']['noise_scale_w']:.2f}"
        for r in dsp_reports[:2]
    ]

    audition_dir = args.out_dir / "top2_audition"
    if audition_dir.exists():
        shutil.rmtree(audition_dir)
    audition_dir.mkdir(parents=True, exist_ok=True)
    for rank_idx, tag in enumerate(top2_tags, 1):
        for mode in ("raw", "dsp"):
            src = args.out_dir / "runs" / f"{tag}_{mode}" / "wavs"
            dst = audition_dir / f"top{rank_idx}_{tag}_{mode}"
            shutil.copytree(src, dst)

    # Render summary Markdown table
    lines = [
        "# Phase 1A MeloTTS-Chinese (FP32) 12 句金标准参数网格 QA 总表",
        "",
        f"- **模型路径**：`{args.model_dir}`",
        f"- **`model.onnx` 体积**：`{onnx_mb:.2f} MB`（FP32，严禁 INT8）；**含前端整包体积**：`{model_size_mb:.2f} MB`",
        f"- **DSP 曲线**：`{DSP_PRESET}`（80Hz HPF + 280Hz +1.3dB + 6.5kHz 动态去齿音 -3.5dB + 7.8kHz -4.5dB + -18.0 LUFS / tanh 0.94）",
        f"- **Top-2 推荐试听组合**：`{top2_tags[0]}`、`{top2_tags[1]}`（已打包至 `{audition_dir}`）",
        "",
        "## 1. 全网格对比总表（`noiseScale × noiseScaleW`，原汁直出 vs `+DSP`）",
        "",
        "| 组合 | 模式 | cos_sim(real) | cos_sim(refA) | py_cer(ABC) | py_cer(12) | char_CER | mod_8_20hz | 6–8kHz | 8–11kHz | floor5(dB) | LUFS | RTF(4T) |",
        "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for r in all_reports:
        s = r["summary"]
        m = r["meta"]
        tag = f"`ns={m['noise_scale']:.2f}, w={m['noise_scale_w']:.2f}`"
        mode_lbl = "原汁直出" if m["mode"] == "raw" else "**+DSP**"
        lines.append(
            f"| {tag} | {mode_lbl} | {s['cos_sim']:.4f} | {s['cos_sim_teacher_ref']:.4f} | "
            f"{s['abc_py_cer']:.4f} | {s['py_cer']:.4f} | {s['cer']:.4f} | {s['mod_8_20hz']:.4f} | "
            f"{s['b6_8']*100:.2f}% | {s['b8_11']*100:.2f}% | "
            f"{s['floor5_db']:.1f} | {s['lufs']:.1f} | {s['rtf']:.4f} |"
        )

    best = dsp_reports[0]
    lines += [
        "",
        f"## 2. Top-1 逐句明细（`{best['label']}`）",
        "",
        "| ID | 组别 | cos_real | cos_refA | py_cer | char_CER | mod_8_20 | b6_8 | b8_11 | floor5 | 时长(s) | ASR 转写 |",
        "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|",
    ]
    for it in best["items"]:
        lines.append(
            f"| `{it['id']}` | `{it['group']}` | {it['cos_sim']:.4f} | {it['cos_sim_teacher_ref']:.4f} | "
            f"{it['py_cer']:.4f} | {it['cer']:.4f} | {it['mod_8_20hz']:.4f} | {it['b6_8']*100:.2f}% | {it['b8_11']*100:.2f}% | "
            f"{it['floor5_db']:.1f} | {it['duration_sec']:.2f} | {it['asr_sv']} |"
        )

    md = "\n".join(lines) + "\n"
    (args.out_dir / "grid_qa_summary.md").write_text(md, encoding="utf-8")
    (args.out_dir / "grid_qa_summary.json").write_text(
        json.dumps({"top2_tags": top2_tags, "reports": all_reports}, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print(md)


if __name__ == "__main__":
    main()
