#!/usr/bin/env python3
"""Stage 0: Verify Colab GPU, install pipeline packages safely, and cache Stage 1-3 assets."""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
import tarfile
import urllib.request
from pathlib import Path

BASE_MATCHA_REPO = "csukuangfj/icefall-tts-baker-matcha-zh-2024-12-27"
SILERO_VAD_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"
SPEAKER_EMB_URL = (
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
    "speaker-recongition-models/3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx"
)
SENSEVOICE_URL = (
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
    "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17.tar.bz2"
)
PARAFORMER_URL = (
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
    "sherpa-onnx-paraformer-zh-2023-09-14.tar.bz2"
)


def log(msg: str) -> None:
    print(f"[Stage 0] {msg}", flush=True)


def run(cmd: list[str], cwd: str | None = None) -> None:
    log("Running: " + " ".join(cmd))
    subprocess.run(cmd, cwd=cwd, check=True)


def download_url(url: str, dest: Path) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.exists() and dest.stat().st_size > 1024:
        log(f"Cached: {dest}")
        return
    tmp = dest.with_suffix(dest.suffix + ".part")
    log(f"Downloading {url} -> {dest}")
    urllib.request.urlretrieve(url, tmp)
    tmp.replace(dest)


def install_packages() -> None:
    # Install pure-Python and audio/ML packages WITHOUT upgrading/replacing Colab's CUDA torch/torchaudio.
    base_pkgs = [
        "soundfile",
        "librosa",
        "scipy",
        "pyloudnorm",
        "pypinyin",
        "jieba",
        "onnx",
        "onnxscript",
        "onnxruntime",
        "sherpa-onnx",
        "huggingface_hub",
        "cython",
        "einops",
        "conformer",
        "diffusers",
        "zhconv",
        "dora-search",
        "julius",
        "lameenc",
        "openunmix",
        "pyyaml",
        "tqdm",
        "transformers==4.57.3",
        "accelerate==1.12.0",
        "sox",
    ]
    run([sys.executable, "-m", "pip", "install", "-q", *base_pkgs])
    # Install demucs & qwen-tts with --no-deps so Colab's CUDA torch/torchaudio are preserved intact.
    run([sys.executable, "-m", "pip", "install", "-q", "--no-deps", "demucs", "qwen-tts"])


def download_assets(assets_dir: Path) -> None:
    from huggingface_hub import hf_hub_download

    assets_dir.mkdir(parents=True, exist_ok=True)
    baker_base_dir = assets_dir / "baker_base"
    baker_base_dir.mkdir(parents=True, exist_ok=True)
    # Keep Baker phoneme/syllable vocabulary (tokens.txt) for Stage 3 corpus coverage checks.
    target = baker_base_dir / "tokens.txt"
    if not target.exists():
        log(f"Downloading {BASE_MATCHA_REPO}/tokens.txt...")
        hf_hub_download(
            repo_id=BASE_MATCHA_REPO,
            filename="tokens.txt",
            local_dir=str(baker_base_dir),
        )
    else:
        log(f"Cached: {target}")

    download_url(SILERO_VAD_URL, assets_dir / "silero_vad.onnx")
    download_url(SPEAKER_EMB_URL, assets_dir / "3dspeaker_eres2net.onnx")

    sv_dir = assets_dir / "sensevoice"
    if not (sv_dir / "model.int8.onnx").exists():
        archive = assets_dir / "sensevoice.tar.bz2"
        download_url(SENSEVOICE_URL, archive)
        log("Extracting SenseVoice archive...")
        sv_dir.mkdir(parents=True, exist_ok=True)
        with tarfile.open(archive, "r:bz2") as tf:
            for member in tf.getmembers():
                if member.isfile():
                    name = Path(member.name).name
                    if name in ("model.int8.onnx", "model.onnx", "tokens.txt"):
                        src = tf.extractfile(member)
                        if src is not None:
                            (sv_dir / name).write_bytes(src.read())
        archive.unlink(missing_ok=True)

    pf_dir = assets_dir / "paraformer"
    if not ((pf_dir / "model.int8.onnx").exists() or (pf_dir / "model.onnx").exists()):
        archive = assets_dir / "paraformer.tar.bz2"
        download_url(PARAFORMER_URL, archive)
        log("Extracting Paraformer-zh archive...")
        pf_dir.mkdir(parents=True, exist_ok=True)
        with tarfile.open(archive, "r:bz2") as tf:
            for member in tf.getmembers():
                if member.isfile():
                    name = Path(member.name).name
                    if name in ("model.int8.onnx", "model.onnx", "tokens.txt"):
                        src = tf.extractfile(member)
                        if src is not None:
                            (pf_dir / name).write_bytes(src.read())
        archive.unlink(missing_ok=True)
    log("All assets ready.")


def verify_qwen_tts_import() -> None:
    from qwen_tts import Qwen3TTSModel  # noqa: F401

    log("Verified qwen_tts Qwen3TTSModel import OK.")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--work-dir", required=True)
    parser.add_argument("--assets-dir", default="/content/voiceforge_assets")
    parser.add_argument("--icefall-dir", default="/content/icefall")
    parser.add_argument("--skip-if-done", action="store_true")
    args = parser.parse_args()

    work_dir = Path(args.work_dir)
    done_file = work_dir / "stage0.done"
    if args.skip_if_done and done_file.exists():
        log("stage0.done exists; skipping setup.")
        return

    run(["nvidia-smi"])
    run(["df", "-h", "/content"])
    install_packages()

    import torch
    log(f"PyTorch {torch.__version__}, CUDA available={torch.cuda.is_available()}, device={torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'cpu'}")
    if not torch.cuda.is_available():
        raise RuntimeError("CUDA GPU is not available in this Colab runtime.")

    download_assets(Path(args.assets_dir))
    verify_qwen_tts_import()

    work_dir.mkdir(parents=True, exist_ok=True)
    done_file.write_text("ok\n", encoding="utf-8")
    log("Stage 0 complete.")


if __name__ == "__main__":
    main()
