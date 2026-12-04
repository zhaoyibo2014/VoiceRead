#!/usr/bin/env python3
"""Colab L4 script: Synthesize the exact same 5 audiobook sentences using 3 candidate
reference clips via Qwen/Qwen3-TTS-12Hz-1.7B-Base (native 24 kHz output)."""

from __future__ import annotations

import json
import subprocess
import sys
import time
from pathlib import Path

import numpy as np
import soundfile as sf


def run(cmd: list[str]) -> None:
    print("[Setup] " + " ".join(cmd), flush=True)
    subprocess.run(cmd, check=True)


def ensure_deps() -> None:
    try:
        from qwen_tts import Qwen3TTSModel  # noqa: F401
        print("[Setup] qwen_tts already installed.", flush=True)
        return
    except Exception:
        pass
    run([
        sys.executable, "-m", "pip", "install", "-q",
        "soundfile", "librosa", "scipy", "einops", "sox", "onnxruntime",
        "transformers==4.57.3", "accelerate==1.12.0", "huggingface_hub",
    ])
    run([sys.executable, "-m", "pip", "install", "-q", "--no-deps", "qwen-tts"])


def main() -> None:
    work_dir = Path("/content/ref_abc_work")
    out_dir = work_dir / "outputs"
    out_dir.mkdir(parents=True, exist_ok=True)

    run(["nvidia-smi"])
    ensure_deps()

    import torch
    from qwen_tts import Qwen3TTSModel

    assert torch.cuda.is_available(), "CUDA GPU not available!"
    print(f"[GPU] {torch.cuda.get_device_name(0)}, torch={torch.__version__}", flush=True)

    cfg = json.loads((work_dir / "preview_config.json").read_text(encoding="utf-8"))
    refs = cfg["refs"]
    sentences = cfg["sentences"]

    t0 = time.time()
    print("[Model] Loading Qwen/Qwen3-TTS-12Hz-1.7B-Base (bfloat16, sdpa)...", flush=True)
    teacher = Qwen3TTSModel.from_pretrained(
        "Qwen/Qwen3-TTS-12Hz-1.7B-Base",
        device_map="cuda:0",
        dtype=torch.bfloat16,
        attn_implementation="sdpa",
    )
    print(f"[Model] Loaded in {time.time() - t0:.1f}s", flush=True)

    texts = [s["text"] for s in sentences]
    results = []

    for ref in refs:
        rid = ref["id"]
        ref_wav = str(work_dir / "refs" / ref["filename"])
        ref_text = ref["ref_text"]
        print(f"[Synth] Ref {rid}: {ref['filename']} | ref_text={ref_text}", flush=True)

        torch.manual_seed(42)
        if torch.cuda.is_available():
            torch.cuda.manual_seed_all(42)

        prompt_items = teacher.create_voice_clone_prompt(
            ref_audio=ref_wav,
            ref_text=ref_text,
            x_vector_only_mode=False,
        )
        prompt_item = prompt_items[0]

        t1 = time.time()
        wavs, sr_q = teacher.generate_voice_clone(
            text=texts,
            language=["Chinese"] * len(texts),
            voice_clone_prompt=[prompt_item] * len(texts),
            non_streaming_mode=True,
            max_new_tokens=256,
            temperature=0.55,
            top_p=0.85,
        )
        elapsed = time.time() - t1
        print(f"[Synth] Ref {rid} generated {len(wavs)} clips at {sr_q} Hz in {elapsed:.1f}s", flush=True)

        for sent, raw_wav in zip(sentences, wavs):
            wav_np = np.asarray(raw_wav, dtype=np.float32)
            if wav_np.ndim > 1:
                wav_np = wav_np.mean(axis=1)
            out_name = f"{sent['id']}__{rid}.wav"
            out_path = out_dir / out_name
            sf.write(out_path, wav_np, int(sr_q), subtype="PCM_16")
            results.append({
                "sentence_id": sent["id"],
                "ref_id": rid,
                "file": out_name,
                "sr": int(sr_q),
                "duration_sec": round(len(wav_np) / float(sr_q), 3),
            })

    (out_dir / "manifest.json").write_text(
        json.dumps({"results": results}, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    run(["tar", "-czf", str(work_dir / "preview_outputs.tar.gz"), "-C", str(out_dir), "."])
    print("[Done] Packed /content/ref_abc_work/preview_outputs.tar.gz", flush=True)


if __name__ == "__main__":
    main()
