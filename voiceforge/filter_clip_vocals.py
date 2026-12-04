#!/usr/bin/env python3
"""Local offline vocal filtering & clipping pipeline for VoiceForge raw media.

Uses UVR MDX-Net -> Silero VAD -> SenseVoice INT8 (all offline in VOICEFORGE_MODELS_DIR)
to distinguish real spoken human voice from pure instrumental music or singing-only BGM:
- Files without sufficient spoken voice are deleted directly (and marked `filtered_out` in manifest.json).
- Files with long instrumental/silent sections are clipped down to speech intervals with smooth fades
  and spliced back cleanly from the original 44.1kHz stereo audio (or UVR vocals if `--strip-bgm`).
- Files that are already >= 92% speech (and <= 3s non-speech) are kept untouched.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import datetime as dt
import json
import multiprocessing
import os
import re
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Any

# Ensure `voiceforge` package is importable both in direct script runs and spawned workers.
_REPO_ROOT = Path(__file__).resolve().parent.parent
if str(_REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT))

import numpy as np
from scipy.signal import resample_poly

from voiceforge.fetch_douyin_audio import MIN_VALID_AUDIO_BYTES, resolve_ffmpeg_bin
from voiceforge.paths import get_models_dir

DEFAULT_MODELS_DIR = get_models_dir()
_REJECTED_EVENTS = frozenset({"<|BGM|>", "<|Sing|>", "<|Applause|>"})
_ZH_RE = re.compile(r"[\u4e00-\u9fff]")
_EN_WORD_RE = re.compile(r"[A-Za-z]{2,}")
_TAG_RE = re.compile(r"<\|[^|]+\|>")

# Per-worker initialized models (populated by _init_worker in spawned processes).
_WORKER_STATE: dict[str, Any] = {}


def merge_speech_intervals(
    intervals: list[tuple[float, float]],
    total_dur: float,
    pad_sec: float = 0.25,
    merge_gap_sec: float = 1.5,
) -> list[tuple[float, float]]:
    """Pad each speech interval and merge overlapping or close intervals."""
    if not intervals or total_dur <= 0:
        return []
    padded: list[tuple[float, float]] = []
    for start, end in intervals:
        s = max(0.0, float(start) - pad_sec)
        e = min(float(total_dur), float(end) + pad_sec)
        if e > s:
            padded.append((s, e))
    if not padded:
        return []

    padded.sort(key=lambda x: (x[0], x[1]))
    merged: list[list[float]] = [[padded[0][0], padded[0][1]]]
    for s, e in padded[1:]:
        if s - merged[-1][1] <= merge_gap_sec:
            if e > merged[-1][1]:
                merged[-1][1] = e
        else:
            merged.append([s, e])
    return [(round(s, 3), round(e, 3)) for s, e in merged]


def classify_vad_segments(
    segments: list[dict[str, Any]],
    min_file_speech_sec: float = 3.0,
) -> dict[str, Any]:
    """Classify VAD + SenseVoice segments and decide whether to keep or delete the file."""
    accepted_intervals: list[tuple[float, float]] = []
    samples: list[str] = []
    sing_sec = 0.0
    total_vad_sec = 0.0
    kept_speech_sec = 0.0
    total_zh = 0
    total_en = 0

    for seg in segments:
        start = float(seg.get("start") or 0.0)
        end = float(seg.get("end") or 0.0)
        dur = max(0.0, end - start)
        if dur <= 0:
            continue
        total_vad_sec += dur

        event = str(seg.get("event") or "").strip()
        lang = str(seg.get("lang") or "").strip()
        raw_text = str(seg.get("text") or "")
        clean_text = _TAG_RE.sub("", raw_text).strip()

        zh_chars = len(_ZH_RE.findall(clean_text))
        en_words = len(_EN_WORD_RE.findall(clean_text))

        if event == "<|Sing|>":
            sing_sec += dur
        if event in _REJECTED_EVENTS:
            continue
        if zh_chars == 0 and en_words < 2:
            continue

        accepted_intervals.append((start, end))
        kept_speech_sec += dur
        total_zh += zh_chars
        total_en += en_words
        if len(samples) < 3 and clean_text:
            prefix = f"[{lang}{event}]" if (lang or event) else ""
            samples.append(f"{prefix}{clean_text[:36]}")

    sing_ratio = sing_sec / max(total_vad_sec, 1e-6)
    if sing_sec > 0 and total_zh < 6 and sing_ratio >= 0.25:
        return {
            "keep": False,
            "reason": "singing_bgm_only",
            "accepted_intervals": [],
            "kept_speech_sec": round(kept_speech_sec, 2),
            "total_vad_sec": round(total_vad_sec, 2),
            "sing_sec": round(sing_sec, 2),
            "total_zh": total_zh,
            "total_en": total_en,
            "samples": samples,
        }

    if kept_speech_sec < min_file_speech_sec or (total_zh + total_en) < 4:
        return {
            "keep": False,
            "reason": "no_human_speech",
            "accepted_intervals": [],
            "kept_speech_sec": round(kept_speech_sec, 2),
            "total_vad_sec": round(total_vad_sec, 2),
            "sing_sec": round(sing_sec, 2),
            "total_zh": total_zh,
            "total_en": total_en,
            "samples": samples,
        }

    return {
        "keep": True,
        "reason": "spoken_voice_detected",
        "accepted_intervals": accepted_intervals,
        "kept_speech_sec": round(kept_speech_sec, 2),
        "total_vad_sec": round(total_vad_sec, 2),
        "sing_sec": round(sing_sec, 2),
        "total_zh": total_zh,
        "total_en": total_en,
        "samples": samples,
    }


def splice_audio_intervals(
    audio: np.ndarray,
    sr: int,
    intervals: list[tuple[float, float]],
    fade_ms: float = 15.0,
    gap_silence_sec: float = 0.25,
) -> np.ndarray:
    """Slice and splice audio intervals with gentle boundary fades and short inter-clip gaps."""
    if not intervals:
        raise ValueError("intervals 不能为空")

    arr = np.asarray(audio, dtype=np.float32)
    total_samples = arr.shape[0]
    fade_samples = max(1, int(round(sr * fade_ms / 1000.0)))
    gap_samples = max(0, int(round(sr * gap_silence_sec)))

    pieces: list[np.ndarray] = []
    for idx, (start_s, end_s) in enumerate(intervals):
        s_idx = max(0, min(total_samples, int(round(start_s * sr))))
        e_idx = max(s_idx, min(total_samples, int(round(end_s * sr))))
        if e_idx <= s_idx:
            continue

        seg = arr[s_idx:e_idx].copy()
        n = seg.shape[0]
        actual_fade = min(fade_samples, n // 2)
        if actual_fade > 0:
            fade_in = np.linspace(0.0, 1.0, actual_fade, dtype=np.float32)
            fade_out = np.linspace(1.0, 0.0, actual_fade, dtype=np.float32)
            if seg.ndim == 2:
                seg[:actual_fade] *= fade_in[:, None]
                seg[-actual_fade:] *= fade_out[:, None]
            else:
                seg[:actual_fade] *= fade_in
                seg[-actual_fade:] *= fade_out

        if pieces and gap_samples > 0:
            if arr.ndim == 2:
                pieces.append(np.zeros((gap_samples, arr.shape[1]), dtype=np.float32))
            else:
                pieces.append(np.zeros(gap_samples, dtype=np.float32))
        pieces.append(seg)

    if not pieces:
        raise ValueError("所有切片区间均为空")
    return np.concatenate(pieces, axis=0)


def write_m4a_atomic(
    ffmpeg_bin: str,
    audio: np.ndarray,
    sr: int,
    output_path: Path,
    bitrate: str = "192k",
) -> int:
    """Encode float32 PCM audio directly to `.m4a` atomically via FFmpeg stdin pipe."""
    arr = np.ascontiguousarray(np.asarray(audio, dtype=np.float32))
    if arr.ndim == 1:
        channels = 1
    elif arr.ndim == 2:
        channels = arr.shape[1]
    else:
        raise ValueError(f"不支持的音频维度: {arr.ndim}")

    output_path = Path(output_path)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_out = output_path.with_name(f".{output_path.stem}.{os.getpid()}.{threading.get_ident()}.tmp.m4a")

    cmd = [
        ffmpeg_bin,
        "-y",
        "-hide_banner",
        "-loglevel",
        "error",
        "-f",
        "f32le",
        "-ar",
        str(sr),
        "-ac",
        str(channels),
        "-i",
        "pipe:0",
        "-vn",
        "-c:a",
        "aac",
        "-b:a",
        bitrate,
        "-movflags",
        "+faststart",
        "-f",
        "ipod",
        str(tmp_out),
    ]
    try:
        proc = subprocess.run(
            cmd,
            input=arr.tobytes(),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=180,
        )
        if proc.returncode != 0 or not tmp_out.is_file():
            err = proc.stderr.decode("utf-8", errors="ignore").strip() or f"exit={proc.returncode}"
            raise RuntimeError(f"FFmpeg 编码失败: {err}")
        size = tmp_out.stat().st_size
        if size <= MIN_VALID_AUDIO_BYTES:
            raise RuntimeError(f"编码输出文件过小 ({size} bytes)")
        os.replace(tmp_out, output_path)
        return size
    finally:
        tmp_out.unlink(missing_ok=True)


def _decode_stereo_44k(ffmpeg_bin: str, input_path: Path) -> np.ndarray:
    cmd = [
        ffmpeg_bin,
        "-hide_banner",
        "-loglevel",
        "error",
        "-i",
        str(input_path),
        "-vn",
        "-ac",
        "2",
        "-ar",
        "44100",
        "-f",
        "f32le",
        "pipe:1",
    ]
    raw = subprocess.check_output(cmd, timeout=180)
    if not raw:
        return np.zeros((0, 2), dtype=np.float32)
    return np.frombuffer(raw, dtype=np.float32).reshape(-1, 2)


def _init_worker(models_dir_str: str, ffmpeg_bin: str, threads: int) -> None:
    """Initialize UVR, Silero VAD, and SenseVoice once per spawned worker process."""
    import sherpa_onnx  # local import for worker isolation

    models_dir = Path(models_dir_str)
    uvr_path = models_dir / "UVR_MDXNET_9482.onnx"
    vad_path = models_dir / "silero_vad.onnx"
    sv_dir = models_dir / "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"
    sv_model = sv_dir / "model.int8.onnx"
    sv_tokens = sv_dir / "tokens.txt"

    for req in (uvr_path, vad_path, sv_model, sv_tokens):
        if not req.is_file():
            raise FileNotFoundError(f"缺少本地模型文件: {req}")

    sp_cfg = sherpa_onnx.OfflineSourceSeparationConfig(
        model=sherpa_onnx.OfflineSourceSeparationModelConfig(
            uvr=sherpa_onnx.OfflineSourceSeparationUvrModelConfig(model=str(uvr_path)),
            num_threads=threads,
            debug=False,
            provider="cpu",
        )
    )
    if not sp_cfg.validate():
        raise RuntimeError("UVR SourceSeparation 配置校验失败")

    vad_cfg = sherpa_onnx.VadModelConfig()
    vad_cfg.silero_vad.model = str(vad_path)
    vad_cfg.silero_vad.threshold = 0.45
    vad_cfg.silero_vad.min_silence_duration = 0.35
    vad_cfg.silero_vad.min_speech_duration = 0.30
    vad_cfg.silero_vad.max_speech_duration = 15.0
    vad_cfg.sample_rate = 16000

    rec = sherpa_onnx.OfflineRecognizer.from_sense_voice(
        model=str(sv_model),
        tokens=str(sv_tokens),
        num_threads=threads,
        language="auto",
        use_itn=True,
    )

    _WORKER_STATE["sherpa_onnx"] = sherpa_onnx
    _WORKER_STATE["ffmpeg_bin"] = ffmpeg_bin
    _WORKER_STATE["separator"] = sherpa_onnx.OfflineSourceSeparation(sp_cfg)
    _WORKER_STATE["vad_cfg"] = vad_cfg
    _WORKER_STATE["recognizer"] = rec


def analyze_and_process_file(task: dict[str, Any]) -> dict[str, Any]:
    """Worker entrypoint: separate vocals, detect spoken speech, delete or clip."""
    file_path = Path(task["file_path"])
    min_speech_sec = float(task["min_speech_sec"])
    pad_sec = float(task["pad_sec"])
    merge_gap_sec = float(task["merge_gap_sec"])
    strip_bgm = bool(task["strip_bgm"])
    dry_run = bool(task["dry_run"])

    sherpa_onnx = _WORKER_STATE["sherpa_onnx"]
    ffmpeg_bin = _WORKER_STATE["ffmpeg_bin"]
    separator = _WORKER_STATE["separator"]
    vad_cfg = _WORKER_STATE["vad_cfg"]
    recognizer = _WORKER_STATE["recognizer"]

    orig_size = file_path.stat().st_size
    stereo_44k = _decode_stereo_44k(ffmpeg_bin, file_path)
    total_dur = len(stereo_44k) / 44100.0
    if total_dur <= 0.1:
        if not dry_run:
            file_path.unlink(missing_ok=True)
        return {
            "file": file_path.name,
            "action": "deleted",
            "reason": "empty_audio",
            "orig_dur_sec": round(total_dur, 2),
            "final_dur_sec": 0.0,
            "orig_size_bytes": orig_size,
            "final_size_bytes": 0,
            "zh_chars": 0,
            "en_words": 0,
            "samples": [],
        }

    # 1) UVR vocal separation
    out = separator.process(sample_rate=44100, samples=np.ascontiguousarray(stereo_44k.T))
    vocals_2d = np.transpose(np.asarray(out.stems[0].data, dtype=np.float32))
    vocals_mono = vocals_2d.mean(axis=1) if vocals_2d.ndim == 2 else vocals_2d
    vocal_rms = float(np.sqrt(np.mean(vocals_mono**2) + 1e-12))

    if vocal_rms < 0.004:
        if not dry_run:
            file_path.unlink(missing_ok=True)
        return {
            "file": file_path.name,
            "action": "deleted",
            "reason": "pure_music_silent_vocals",
            "orig_dur_sec": round(total_dur, 2),
            "final_dur_sec": 0.0,
            "orig_size_bytes": orig_size,
            "final_size_bytes": 0,
            "vocal_rms": round(vocal_rms, 5),
            "zh_chars": 0,
            "en_words": 0,
            "samples": [],
        }

    # 2) Resample vocals to 16kHz and run Silero VAD
    gcd = int(np.gcd(44100, 16000))
    vocals_16k = resample_poly(vocals_mono, 16000 // gcd, 44100 // gcd).astype(np.float32)

    vad = sherpa_onnx.VoiceActivityDetector(vad_cfg, buffer_size_in_seconds=60)
    win = vad_cfg.silero_vad.window_size
    padded = vocals_16k if len(vocals_16k) % win == 0 else np.pad(vocals_16k, (0, win - len(vocals_16k) % win))

    vad_segments: list[dict[str, Any]] = []
    def _drain_vad() -> None:
        while not vad.empty():
            seg = vad.front
            arr = np.array(seg.samples, dtype=np.float32, copy=True)
            s_time = seg.start / 16000.0
            vad.pop()
            if len(arr) == 0:
                continue
            e_time = s_time + len(arr) / 16000.0
            stream = recognizer.create_stream()
            stream.accept_waveform(16000, arr.tolist())
            recognizer.decode_stream(stream)
            res = stream.result
            vad_segments.append(
                {
                    "start": s_time,
                    "end": e_time,
                    "event": getattr(res, "event", "") or "",
                    "lang": getattr(res, "lang", "") or "",
                    "text": res.text or "",
                }
            )

    for idx in range(0, len(padded), win):
        vad.accept_waveform(padded[idx : idx + win])
        _drain_vad()
    vad.flush()
    _drain_vad()

    decision = classify_vad_segments(vad_segments, min_file_speech_sec=min_speech_sec)
    if not decision["keep"]:
        if not dry_run:
            file_path.unlink(missing_ok=True)
        return {
            "file": file_path.name,
            "action": "deleted",
            "reason": decision["reason"],
            "orig_dur_sec": round(total_dur, 2),
            "final_dur_sec": 0.0,
            "orig_size_bytes": orig_size,
            "final_size_bytes": 0,
            "vocal_rms": round(vocal_rms, 5),
            "zh_chars": decision["total_zh"],
            "en_words": decision["total_en"],
            "samples": decision["samples"],
        }

    merged = merge_speech_intervals(
        decision["accepted_intervals"],
        total_dur=total_dur,
        pad_sec=pad_sec,
        merge_gap_sec=merge_gap_sec,
    )
    clipped_dur = sum(e - s for s, e in merged)
    non_speech_dur = total_dur - clipped_dur

    if non_speech_dur <= 3.0 and (clipped_dur / max(total_dur, 1e-6)) >= 0.92 and not strip_bgm:
        return {
            "file": file_path.name,
            "action": "kept_original",
            "reason": "mostly_speech",
            "orig_dur_sec": round(total_dur, 2),
            "final_dur_sec": round(total_dur, 2),
            "orig_size_bytes": orig_size,
            "final_size_bytes": orig_size,
            "vocal_rms": round(vocal_rms, 5),
            "zh_chars": decision["total_zh"],
            "en_words": decision["total_en"],
            "intervals": merged,
            "samples": decision["samples"],
        }

    src_audio = vocals_mono if strip_bgm else stereo_44k
    spliced = splice_audio_intervals(src_audio, sr=44100, intervals=merged)
    final_dur = len(spliced) / 44100.0
    if not dry_run:
        final_size = write_m4a_atomic(ffmpeg_bin, spliced, sr=44100, output_path=file_path)
    else:
        final_size = orig_size

    return {
        "file": file_path.name,
        "action": "clipped",
        "reason": "trimmed_non_speech" + ("_strip_bgm" if strip_bgm else ""),
        "orig_dur_sec": round(total_dur, 2),
        "final_dur_sec": round(final_dur, 2),
        "orig_size_bytes": orig_size,
        "final_size_bytes": final_size,
        "vocal_rms": round(vocal_rms, 5),
        "zh_chars": decision["total_zh"],
        "en_words": decision["total_en"],
        "intervals": merged,
        "samples": decision["samples"],
    }


def _update_manifest_and_report(
    input_dir: Path,
    results: list[dict[str, Any]],
    elapsed_sec: float,
    dry_run: bool,
) -> dict[str, Any]:
    kept = [r for r in results if r["action"] in ("kept_original", "clipped")]
    deleted = [r for r in results if r["action"] == "deleted"]
    clipped = [r for r in results if r["action"] == "clipped"]
    kept_orig = [r for r in results if r["action"] == "kept_original"]

    orig_total_sec = sum(r["orig_dur_sec"] for r in results)
    final_total_sec = sum(r["final_dur_sec"] for r in kept)
    orig_total_bytes = sum(r["orig_size_bytes"] for r in results)
    final_total_bytes = sum(r["final_size_bytes"] for r in kept)

    report = {
        "generated_at": dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds"),
        "input_dir": str(input_dir),
        "dry_run": dry_run,
        "elapsed_sec": round(elapsed_sec, 1),
        "summary": {
            "total_input_files": len(results),
            "kept_total": len(kept),
            "kept_original": len(kept_orig),
            "clipped": len(clipped),
            "deleted": len(deleted),
            "orig_duration_min": round(orig_total_sec / 60.0, 2),
            "final_duration_min": round(final_total_sec / 60.0, 2),
            "orig_size_mb": round(orig_total_bytes / (1024 * 1024), 2),
            "final_size_mb": round(final_total_bytes / (1024 * 1024), 2),
        },
        "kept_files": sorted(kept, key=lambda r: r["final_dur_sec"], reverse=True),
        "deleted_files": sorted(deleted, key=lambda r: r["file"]),
    }

    if dry_run:
        return report

    report_path = input_dir / "filter_report.json"
    tmp_report = report_path.with_name(f".{report_path.name}.tmp")
    tmp_report.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    os.replace(tmp_report, report_path)

    manifest_path = input_dir / "manifest.json"
    if manifest_path.is_file():
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        items = manifest.get("items") or {}
        by_file = {
            entry.get("file"): aid
            for aid, entry in items.items()
            if isinstance(entry, dict) and entry.get("file")
        }
        for res in results:
            fname = res["file"]
            aid = by_file.get(fname)
            if not aid:
                parts = fname.split("_", 2)
                if len(parts) >= 2 and parts[1] in items:
                    aid = parts[1]
            if not aid or not isinstance(items.get(aid), dict):
                continue
            entry = items[aid]
            entry["original_duration_sec"] = res["orig_dur_sec"]
            entry["filter_action"] = res["action"]
            entry["zh_chars"] = res["zh_chars"]
            entry["en_words"] = res["en_words"]
            if res["action"] == "deleted":
                entry["status"] = "filtered_out"
                entry["file"] = ""
                entry["duration_sec"] = 0.0
                entry["size_bytes"] = 0
                entry["filter_reason"] = res["reason"]
            else:
                entry["status"] = "done"
                entry["duration_sec"] = res["final_dur_sec"]
                entry["size_bytes"] = res["final_size_bytes"]
                entry["filter_reason"] = res["reason"]

        manifest["updated_at"] = dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds")
        tmp_manifest = manifest_path.with_name(f".{manifest_path.name}.tmp")
        tmp_manifest.write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp_manifest, manifest_path)

    return report


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="VoiceForge 本地人声过滤与非语音剪辑工具（UVR 去 BGM 检测 + Silero VAD + SenseVoice）",
    )
    parser.add_argument("--input-dir", required=True, help="包含待过滤 .m4a 文件的目录")
    parser.add_argument(
        "--models-dir",
        default=str(DEFAULT_MODELS_DIR),
        help="本地模型目录（默认: $VOICEFORGE_MODELS_DIR 或 ../models）",
    )
    parser.add_argument("--workers", type=int, default=2, help="并发处理进程数（默认: 2）")
    parser.add_argument("--threads", type=int, default=4, help="单进程推理线程数（默认: 4）")
    parser.add_argument("--min-speech-sec", type=float, default=3.0, help="整文件最少人声秒数阈值（默认: 3.0）")
    parser.add_argument("--pad-sec", type=float, default=0.25, help="语音切片前后留白秒数（默认: 0.25）")
    parser.add_argument("--merge-gap-sec", type=float, default=1.5, help="相邻语段间隔小于该秒数时合并（默认: 1.5）")
    parser.add_argument("--strip-bgm", action="store_true", help="剪辑输出时直接采用 UVR 分离后的人声干声（默认保留原立体声轨）")
    parser.add_argument("--dry-run", action="store_true", help="仅分析打印结果，不删除或改写文件")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    input_dir = Path(args.input_dir).expanduser().resolve()
    models_dir = Path(args.models_dir).expanduser().resolve()
    if not input_dir.is_dir():
        raise FileNotFoundError(f"输入目录不存在: {input_dir}")

    ffmpeg_bin = resolve_ffmpeg_bin()
    files = sorted(p for p in input_dir.glob("*.m4a") if not p.name.startswith("."))
    if not files:
        print(f"[!] 未在 {input_dir} 找到任何 .m4a 文件。")
        return 1

    print(f"[*] 待处理目录: {input_dir} (共 {len(files)} 个 .m4a)")
    print(f"[*] 本地模型  : {models_dir}")
    print(f"[*] 并发配置  : workers={args.workers}, threads={args.threads}, dry_run={args.dry_run}")

    t0 = time.perf_counter()
    tasks = [
        {
            "file_path": str(f),
            "min_speech_sec": args.min_speech_sec,
            "pad_sec": args.pad_sec,
            "merge_gap_sec": args.merge_gap_sec,
            "strip_bgm": args.strip_bgm,
            "dry_run": args.dry_run,
        }
        for f in files
    ]

    ctx = multiprocessing.get_context("spawn")
    results: list[dict[str, Any]] = []
    with concurrent.futures.ProcessPoolExecutor(
        max_workers=max(1, args.workers),
        mp_context=ctx,
        initializer=_init_worker,
        initargs=(str(models_dir), ffmpeg_bin, max(1, args.threads)),
    ) as pool:
        future_map = {pool.submit(analyze_and_process_file, t): t["file_path"] for t in tasks}
        done_idx = 0
        for fut in concurrent.futures.as_completed(future_map):
            done_idx += 1
            res = fut.result()
            results.append(res)
            tag = {
                "deleted": "DELETED",
                "clipped": "CLIPPED",
                "kept_original": "KEPT   ",
            }[res["action"]]
            sample_str = res["samples"][0] if res["samples"] else res["reason"]
            print(
                f"[{done_idx:2d}/{len(files)}] {tag} | {res['orig_dur_sec']:5.1f}s -> {res['final_dur_sec']:5.1f}s | "
                f"zh={res['zh_chars']:3d} en={res['en_words']:2d} | {res['file'][:34]} | {sample_str}",
                flush=True,
            )

    elapsed = time.perf_counter() - t0
    report = _update_manifest_and_report(input_dir, results, elapsed_sec=elapsed, dry_run=args.dry_run)
    s = report["summary"]
    print("\n" + "=" * 64)
    print("人声过滤与剪辑汇总" + ("（DRY-RUN 预览）" if args.dry_run else ""))
    print("=" * 64)
    print(f"总耗时       : {elapsed:.1f} 秒")
    print(f"原始文件数   : {s['total_input_files']} 个 ({s['orig_duration_min']:.2f} 分钟 / {s['orig_size_mb']:.2f} MB)")
    print(f"保留有效数   : {s['kept_total']} 个 (原样保留 {s['kept_original']}, 剪辑精简 {s['clipped']})")
    print(f"已删除无声   : {s['deleted']} 个")
    print(f"最终纯净总量 : {s['final_duration_min']:.2f} 分钟 | {s['final_size_mb']:.2f} MB")
    if not args.dry_run:
        print(f"过滤报告     : {input_dir / 'filter_report.json'}")
        print(f"更新清单     : {input_dir / 'manifest.json'}")
    print("=" * 64)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
