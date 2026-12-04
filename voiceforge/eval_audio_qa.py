#!/usr/bin/env python3
"""Phase 0.3: Unified automated acoustic QA pipeline for VoiceForge TTS models.

Computes all L1 objective metrics defined in the implementation plan:
  - ERes2Net cos_sim (against speaker_centroid.npy + teacher_ref.wav)
  - SenseVoice CER (using sherpa-onnx SenseVoice int8)
  - mod_8_20hz (calibrated against teacher_ref.wav == 0.1092)
  - b4_6, b6_8, b8_11 spectral band energy ratios
  - flat_voiced (voiced-frame median spectral flatness over 0..11.025 kHz)
  - floor5 / floor10 noise floor (dB relative to loudest frame)
  - edge_peak_5ms (head/tail 5ms boundary click check)
  - LUFS, Peak, Duration, optional CPU 4T RTF & model size (MB)

Supports:
  1. Evaluating a directory of WAV files against eval_suite_v2.json (--wav-dir)
  2. Evaluating explicit wav/text pairs or benchmark baselines (--baseline-dryrun)
  3. Directly running sherpa-onnx VITS / Matcha inference on eval_suite_v2.json
     with optional DSP preset (--sherpa-vits-dir / --sherpa-matcha-dir)
"""

from __future__ import annotations

import argparse
import json
import math
import re
import sys
import time
from pathlib import Path
from typing import Any

import numpy as np
import pyloudnorm as pyln
import scipy.signal as ss
import sherpa_onnx
import soundfile as sf
import soxr

_VOICEFORGE_DIR = Path(__file__).resolve().parent
_COLAB_DIR = _VOICEFORGE_DIR / "colab_pipeline"
if str(_COLAB_DIR) not in sys.path:
    sys.path.insert(0, str(_COLAB_DIR))
if str(_VOICEFORGE_DIR) not in sys.path:
    sys.path.insert(0, str(_VOICEFORGE_DIR))

from dsp_preview import PRESETS, apply_dsp_chain  # noqa: E402
from paths import get_manifests_dir, get_models_dir, get_voice_root  # noqa: E402
from text_utils import compute_cer  # noqa: E402

DEFAULT_ROOT = get_voice_root()
DEFAULT_MODELS = get_models_dir()
DEFAULT_SUITE = get_manifests_dir() / "eval_suite_v2.json"
_TAG_RE = re.compile(r"<\|([^|]+)\|>")


def cosine_sim(a: np.ndarray, b: np.ndarray) -> float:
    na = float(np.linalg.norm(a))
    nb = float(np.linalg.norm(b))
    if na < 1e-12 or nb < 1e-12:
        return 0.0
    return float(np.dot(a, b) / (na * nb))


def compute_mod_8_20hz(y: np.ndarray, sr: int) -> float:
    """Calibrated RMS-envelope 8-20 Hz modulation ratio (matches teacher_ref=0.1092)."""
    if y.ndim > 1:
        y = y.mean(axis=1)
    y = y.astype(np.float32, copy=False)
    hop = max(1, int(sr * 0.010))
    win = max(hop, int(sr * 0.025))
    if len(y) < win + hop * 8:
        return 0.0
    frames = np.lib.stride_tricks.sliding_window_view(y, win)[::hop]
    rms = np.sqrt(np.mean(frames**2, axis=1) + 1e-12)
    rms_ac = rms - float(np.mean(rms))
    fps = sr / float(hop)
    spec = np.abs(np.fft.rfft(rms_ac)) ** 2
    freqs = np.fft.rfftfreq(len(rms_ac), d=1.0 / fps)
    tot = float(spec[(freqs >= 1.0) & (freqs <= 40.0)].sum()) + 1e-12
    mod = float(spec[(freqs >= 8.0) & (freqs <= 20.0)].sum())
    return mod / tot


def compute_acoustic_metrics(y: np.ndarray, sr: int) -> dict[str, float]:
    if y.ndim > 1:
        y = y.mean(axis=1)
    y = y.astype(np.float32, copy=False)
    nperseg = 1024 if sr <= 24000 else 2048
    noverlap = int(nperseg * 0.75)
    f, _, Z = ss.stft(y, sr, nperseg=nperseg, noverlap=noverlap)
    P = np.abs(Z) ** 2
    tot = float(P.sum()) + 1e-12

    def band(lo: float, hi: float) -> float:
        return float(P[(f >= lo) & (f < hi)].sum() / tot)

    fe = 10.0 * np.log10(P.sum(axis=0) + 1e-12)
    loud = float(fe.max())
    floor5 = float(np.percentile(fe, 5) - loud)
    floor10 = float(np.percentile(fe, 10) - loud)

    nyq_mask = f <= 11025.0
    P_eff = P[nyq_mask]
    flat = np.exp(np.mean(np.log(P_eff + 1e-12), axis=0)) / (
        np.mean(P_eff, axis=0) + 1e-12
    )
    voiced = fe > (loud - 30.0)
    flat_voiced = float(np.median(flat[voiced])) if np.any(voiced) else 1.0

    n5 = max(1, int(sr * 0.005))
    edge_peak = (
        float(max(np.max(np.abs(y[:n5])), np.max(np.abs(y[-n5:]))))
        if len(y) > n5
        else float(np.max(np.abs(y))) if len(y) else 0.0
    )

    meter = pyln.Meter(sr)
    lufs = float(meter.integrated_loudness(y.astype(np.float64))) if len(y) >= int(sr * 0.4) else -60.0
    if not math.isfinite(lufs):
        lufs = -60.0

    return {
        "duration_sec": round(len(y) / float(sr), 3),
        "mod_8_20hz": round(compute_mod_8_20hz(y, sr), 5),
        "b4_6": round(band(4000.0, 6000.0), 5),
        "b6_8": round(band(6000.0, 8000.0), 5),
        "b8_11": round(band(8000.0, 11025.0), 5),
        "flat_voiced": round(flat_voiced, 5),
        "floor5_db": round(floor5, 2),
        "floor10_db": round(floor10, 2),
        "edge_peak_5ms": round(edge_peak, 5),
        "lufs": round(lufs, 2),
        "peak": round(float(np.max(np.abs(y))) if len(y) else 0.0, 4),
    }


class LocalQaModels:
    def __init__(self, models_dir: Path, num_threads: int = 4) -> None:
        eres_onnx = models_dir / "3dspeaker_eres2net.onnx"
        sv_dir = models_dir / "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"
        sv_model = sv_dir / "model.int8.onnx"
        sv_tokens = sv_dir / "tokens.txt"

        if not eres_onnx.exists():
            raise FileNotFoundError(f"Missing ERes2Net model: {eres_onnx}")
        if not sv_model.exists():
            raise FileNotFoundError(f"Missing SenseVoice model: {sv_model}")

        spk_cfg = sherpa_onnx.SpeakerEmbeddingExtractorConfig(
            model=str(eres_onnx),
            num_threads=num_threads,
            debug=False,
            provider="cpu",
        )
        self.spk_extractor = sherpa_onnx.SpeakerEmbeddingExtractor(spk_cfg)

        self.asr = sherpa_onnx.OfflineRecognizer.from_sense_voice(
            model=str(sv_model),
            tokens=str(sv_tokens),
            num_threads=num_threads,
            language="zh",
            use_itn=True,
            debug=False,
            provider="cpu",
        )

    def extract_embedding(self, y: np.ndarray, sr: int) -> np.ndarray:
        if y.ndim > 1:
            y = y.mean(axis=1)
        y16 = soxr.resample(y.astype(np.float32), sr, 16000, quality="HQ").astype(np.float32) if sr != 16000 else y.astype(np.float32)
        stream = self.spk_extractor.create_stream()
        stream.accept_waveform(16000, y16.tolist())
        stream.input_finished()
        emb = np.array(self.spk_extractor.compute(stream), dtype=np.float32)
        return emb

    def transcribe_zh(self, y: np.ndarray, sr: int) -> str:
        if y.ndim > 1:
            y = y.mean(axis=1)
        y16 = soxr.resample(y.astype(np.float32), sr, 16000, quality="HQ").astype(np.float32) if sr != 16000 else y.astype(np.float32)
        stream = self.asr.create_stream()
        stream.accept_waveform(16000, y16.tolist())
        self.asr.decode_stream(stream)
        raw = stream.result.text or ""
        return _TAG_RE.sub("", raw).strip()


def grade_zone(metric: str, val: float) -> str:
    """Traffic-light verdict strictly matching Section 6.1 L1 table."""
    if metric == "cos_sim":
        return "🟢" if val >= 0.80 else ("🟡" if val >= 0.77 else "🔴")
    if metric == "cer":
        return "🟢" if val <= 0.025 else ("🟡" if val <= 0.035 else "🔴")
    if metric == "mod_8_20hz":
        return "🟢" if val <= 0.105 else ("🟡" if val <= 0.112 else "🔴")
    if metric == "b6_8":
        return "🟢" if val <= 0.018 else ("🟡" if val <= 0.023 else "🔴")
    if metric == "b8_11":
        return "🟢" if val <= 0.007 else ("🟡" if val <= 0.010 else "🔴")
    if metric == "floor5_db":
        return "🟢" if val <= -35.0 else ("🟡" if val <= -28.0 else "🔴")
    if metric == "edge_peak_5ms":
        return "🟢" if val < 0.02 else ("🟡" if val <= 0.05 else "🔴")
    return "—"


def dir_size_mb(path: Path) -> float:
    if path.is_file():
        return round(path.stat().st_size / (1024 * 1024), 2)
    total = sum(p.stat().st_size for p in path.rglob("*") if p.is_file())
    return round(total / (1024 * 1024), 2)


def synthesize_sherpa_vits(
    model_dir: Path,
    suite_items: list[dict[str, Any]],
    out_wav_dir: Path,
    noise_scale: float = 0.45,
    noise_scale_w: float = 0.70,
    length_scale: float = 1.0,
    sid: int = 0,
    num_threads: int = 4,
    dsp_preset_name: str | None = None,
) -> tuple[list[dict[str, Any]], float]:
    out_wav_dir.mkdir(parents=True, exist_ok=True)
    model_onnx = model_dir / "model.onnx"
    tokens = model_dir / "tokens.txt"
    lexicon = model_dir / "lexicon.txt"
    dict_dir = model_dir / "dict"
    rule_fsts = ",".join(
        str(model_dir / f)
        for f in ("date.fst", "number.fst", "phone.fst")
        if (model_dir / f).exists()
    )

    vits_cfg = sherpa_onnx.OfflineTtsVitsModelConfig(
        model=str(model_onnx),
        lexicon=str(lexicon) if lexicon.exists() else "",
        tokens=str(tokens),
        dict_dir=str(dict_dir) if dict_dir.exists() else "",
        noise_scale=noise_scale,
        noise_scale_w=noise_scale_w,
        length_scale=length_scale,
    )
    tts_cfg = sherpa_onnx.OfflineTtsConfig(
        model=sherpa_onnx.OfflineTtsModelConfig(
            vits=vits_cfg,
            num_threads=num_threads,
            provider="cpu",
            debug=False,
        ),
        rule_fsts=rule_fsts,
        max_num_sentences=1,
    )
    tts = sherpa_onnx.OfflineTts(tts_cfg)
    dsp_preset = PRESETS[dsp_preset_name] if dsp_preset_name else None

    entries: list[dict[str, Any]] = []
    total_wall = 0.0
    total_audio = 0.0
    for item in suite_items:
        t0 = time.perf_counter()
        audio = tts.generate(item["text"], sid=sid, speed=1.0)
        elapsed = time.perf_counter() - t0
        y = np.array(audio.samples, dtype=np.float32)
        sr = int(audio.sample_rate)
        if dsp_preset is not None:
            y = apply_dsp_chain(y, sr, dsp_preset)
        wav_path = out_wav_dir / f"{item['id']}.wav"
        sf.write(wav_path, y, sr, subtype="PCM_16")
        dur = len(y) / float(sr) if sr > 0 else 0.0
        total_wall += elapsed
        total_audio += dur
        entries.append(
            {
                **item,
                "wav_path": str(wav_path),
                "rtf": round(elapsed / max(dur, 1e-6), 4),
            }
        )

    mean_rtf = round(total_wall / max(total_audio, 1e-6), 4)
    return entries, mean_rtf


def evaluate_entries(
    entries: list[dict[str, Any]],
    qa: LocalQaModels,
    centroid_emb: np.ndarray,
    teacher_ref_emb: np.ndarray,
    label: str,
    model_size_mb: float | None = None,
    mean_rtf: float | None = None,
) -> dict[str, Any]:
    rows: list[dict[str, Any]] = []
    for item in entries:
        wav_path = Path(item["wav_path"])
        y, sr = sf.read(wav_path, dtype="float32")
        if y.ndim > 1:
            y = y.mean(axis=1)
        emb = qa.extract_embedding(y, sr)
        asr_text = qa.transcribe_zh(y, sr)
        ref_text = item.get("text", "")
        cer = compute_cer(ref_text, asr_text) if ref_text else 0.0
        ac = compute_acoustic_metrics(y, sr)
        row = {
            "id": item["id"],
            "group": item.get("group", "custom"),
            "text": ref_text,
            "asr_sv": asr_text,
            "wav_path": str(wav_path),
            "sr": sr,
            "cos_sim": round(cosine_sim(emb, centroid_emb), 4),
            "cos_sim_teacher_ref": round(cosine_sim(emb, teacher_ref_emb), 4),
            "cer": round(float(cer), 4),
            **ac,
        }
        if "rtf" in item:
            row["rtf"] = item["rtf"]
        rows.append(row)

    def mean_of(key: str) -> float:
        vals = [float(r[key]) for r in rows if key in r]
        return round(float(np.mean(vals)), 5) if vals else 0.0

    summary = {
        "cos_sim": round(mean_of("cos_sim"), 4),
        "cos_sim_teacher_ref": round(mean_of("cos_sim_teacher_ref"), 4),
        "cer": round(mean_of("cer"), 4),
        "mod_8_20hz": round(mean_of("mod_8_20hz"), 4),
        "b4_6": round(mean_of("b4_6"), 5),
        "b6_8": round(mean_of("b6_8"), 5),
        "b8_11": round(mean_of("b8_11"), 5),
        "flat_voiced": round(mean_of("flat_voiced"), 5),
        "floor5_db": round(mean_of("floor5_db"), 2),
        "floor10_db": round(mean_of("floor10_db"), 2),
        "edge_peak_5ms": round(mean_of("edge_peak_5ms"), 5),
        "lufs": round(mean_of("lufs"), 2),
        "rtf": mean_rtf,
        "model_size_mb": model_size_mb,
    }
    grades = {
        k: grade_zone(k, float(summary[k]))
        for k in ("cos_sim", "cer", "mod_8_20hz", "b6_8", "b8_11", "floor5_db", "edge_peak_5ms")
    }
    return {
        "label": label,
        "count": len(rows),
        "summary": summary,
        "grades": grades,
        "items": rows,
    }


def render_markdown(report: dict[str, Any]) -> str:
    s = report["summary"]
    g = report["grades"]
    lines = [
        f"# 自动化声学 QA 评测报告：`{report['label']}`",
        "",
        "## 1. 汇总指标（L1 绿/黄/红三区判定）",
        "",
        "| 指标 | 实测均值 | 状态 | 绿区标准 |",
        "|---|---:|:---:|---|",
        f"| `ERes2Net cos_sim`（vs centroid） | `{s['cos_sim']:.4f}` (vs ref `{s['cos_sim_teacher_ref']:.4f}`) | {g['cos_sim']} | `>= 0.80` |",
        f"| `SenseVoice CER` | `{s['cer']:.4f}` | {g['cer']} | `<= 0.025` |",
        f"| `mod_8_20hz`（机械颤音） | `{s['mod_8_20hz']:.4f}` | {g['mod_8_20hz']} | `<= 0.105` |",
        f"| `6–8 kHz` 占比（齿音/刺耳） | `{s['b6_8']*100:.2f}%` | {g['b6_8']} | `<= 1.80%` |",
        f"| `8–11 kHz` 占比（沙沙底噪） | `{s['b8_11']*100:.2f}%` | {g['b8_11']} | `<= 0.70%` |",
        f"| `4–6 kHz` 占比 | `{s['b4_6']*100:.2f}%` | — | 参考观测 |",
        f"| `floor5_db`（静音底噪） | `{s['floor5_db']:.1f} dB` (P10 `{s['floor10_db']:.1f} dB`) | {g['floor5_db']} | `<= -35.0 dB` |",
        f"| `edge_peak_5ms`（首尾爆音） | `{s['edge_peak_5ms']:.5f}` | {g['edge_peak_5ms']} | `< 0.02` |",
        f"| `flat_voiced` / `LUFS` | `{s['flat_voiced']:.5f}` / `{s['lufs']:.1f} LUFS` | — | 参考观测 |",
    ]
    if s.get("rtf") is not None:
        lines.append(f"| 本地 CPU 4T `RTF` | `{s['rtf']:.4f}` | — | `<= 0.22` |")
    if s.get("model_size_mb") is not None:
        lines.append(f"| 模型整包体积 | `{s['model_size_mb']:.2f} MB` | — | `<= 210 MB` (Melo) |")

    lines += [
        "",
        "## 2. 逐条明细",
        "",
        "| ID | 组别 | cos_sim | CER | mod_8_20 | b6_8 | b8_11 | floor5 | edge5ms | 时长(s) | ASR 转写 |",
        "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|",
    ]
    for r in report["items"]:
        lines.append(
            f"| `{r['id']}` | `{r['group']}` | {r['cos_sim']:.4f} | {r['cer']:.4f} | "
            f"{r['mod_8_20hz']:.4f} | {r['b6_8']*100:.2f}% | {r['b8_11']*100:.2f}% | "
            f"{r['floor5_db']:.1f} | {r['edge_peak_5ms']:.4f} | {r['duration_sec']:.2f} | {r['asr_sv']} |"
        )
    return "\n".join(lines) + "\n"


def main() -> None:
    parser = argparse.ArgumentParser(description="VoiceForge unified acoustic QA evaluator")
    parser.add_argument("--root", type=Path, default=DEFAULT_ROOT)
    parser.add_argument("--models-dir", type=Path, default=DEFAULT_MODELS)
    parser.add_argument("--suite", type=Path, default=DEFAULT_SUITE)
    parser.add_argument("--label", default="candidate")
    parser.add_argument("--wav-dir", type=Path, default=None)
    parser.add_argument("--sherpa-vits-dir", type=Path, default=None)
    parser.add_argument("--noise-scale", type=float, default=0.45)
    parser.add_argument("--noise-scale-w", type=float, default=0.70)
    parser.add_argument("--length-scale", type=float, default=1.0)
    parser.add_argument("--sid", type=int, default=0)
    parser.add_argument("--dsp-preset", choices=list(PRESETS.keys()), default=None)
    parser.add_argument("--baseline-dryrun", action="store_true")
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--threads", type=int, default=4)
    args = parser.parse_args()

    args.out_dir.mkdir(parents=True, exist_ok=True)
    qa = LocalQaModels(args.models_dir, num_threads=args.threads)

    anchors_dir = args.root / "distill_corpus_v3_refA_24k" / "anchors"
    centroid_path = anchors_dir / "real_creator_centroid.npy"
    if not centroid_path.exists():
        centroid_path = args.root / "distill_corpus" / "stage2" / "speaker_centroid.npy"
    centroid_emb = np.load(centroid_path).astype(np.float32)

    ref_wav_candidates = sorted(anchors_dir.glob("*.wav")) if anchors_dir.exists() else []
    ref_wav_path = ref_wav_candidates[0] if ref_wav_candidates else (args.root / "teacher_ref.wav")
    ref_y, ref_sr = sf.read(ref_wav_path, dtype="float32")
    teacher_ref_emb = qa.extract_embedding(ref_y, ref_sr)

    suite_data = json.loads(args.suite.read_text(encoding="utf-8"))
    suite_items = suite_data["items"]

    mean_rtf: float | None = None
    model_size_mb: float | None = None

    if args.baseline_dryrun:
        entries = []
        v_manifest = args.root / "distill_corpus_v3_refA_24k" / "valid_manifest_locked.jsonl"
        if v_manifest.exists():
            with open(v_manifest, encoding="utf-8") as f:
                for i, line in enumerate(f):
                    if i >= 5:
                        break
                    it = json.loads(line)
                    wav_rel = it.get("wav_rel_24k") or it.get("wav_rel_22k") or ""
                    entries.append(
                        {
                            "id": f"valid_{it['clip_id']}",
                            "group": "valid_baseline",
                            "text": it["raw_text"],
                            "wav_path": str(v_manifest.parent / wav_rel),
                        }
                    )
        label = "phase0_baseline_dryrun"
    elif args.sherpa_vits_dir is not None:
        wav_out = args.out_dir / "wavs"
        entries, mean_rtf = synthesize_sherpa_vits(
            args.sherpa_vits_dir,
            suite_items,
            wav_out,
            noise_scale=args.noise_scale,
            noise_scale_w=args.noise_scale_w,
            length_scale=args.length_scale,
            sid=args.sid,
            num_threads=args.threads,
            dsp_preset_name=args.dsp_preset,
        )
        model_size_mb = dir_size_mb(args.sherpa_vits_dir)
        label = args.label
    elif args.wav_dir is not None:
        entries = []
        for item in suite_items:
            wp = args.wav_dir / f"{item['id']}.wav"
            if not wp.exists():
                raise FileNotFoundError(f"Missing expected eval WAV: {wp}")
            entries.append({**item, "wav_path": str(wp)})
        label = args.label
    else:
        raise SystemExit("Must pass one of --baseline-dryrun, --wav-dir, or --sherpa-vits-dir")

    report = evaluate_entries(
        entries,
        qa=qa,
        centroid_emb=centroid_emb,
        teacher_ref_emb=teacher_ref_emb,
        label=label,
        model_size_mb=model_size_mb,
        mean_rtf=mean_rtf,
    )
    md = render_markdown(report)
    (args.out_dir / "qa_report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    (args.out_dir / "qa_report.md").write_text(md, encoding="utf-8")
    print(md)


if __name__ == "__main__":
    main()
