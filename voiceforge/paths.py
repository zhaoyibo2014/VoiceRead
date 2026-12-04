"""Centralized external data/model path resolution for VoiceForge.

Keeps all private media, corpora, checkpoints, browser cookies, and manifests
physically outside the Git repository by default (`../voiceforge_data` relative
to the repo root). Override via environment variables:
  - VOICEFORGE_DATA_DIR
  - VOICEFORGE_MODELS_DIR
  - VOICEFORGE_VOICE_ID
"""

from __future__ import annotations

import os
from pathlib import Path

_VOICEFORGE_DIR = Path(__file__).resolve().parent
_REPO_ROOT = _VOICEFORGE_DIR.parent
_WORKSPACE_PARENT = _REPO_ROOT.parent


def get_data_dir() -> Path:
    return Path(
        os.environ.get("VOICEFORGE_DATA_DIR", str(_WORKSPACE_PARENT / "voiceforge_data"))
    ).expanduser()


def get_models_dir() -> Path:
    return Path(
        os.environ.get("VOICEFORGE_MODELS_DIR", str(_WORKSPACE_PARENT / "models"))
    ).expanduser()


def get_voice_id(default: str = "custom_voice") -> str:
    return os.environ.get("VOICEFORGE_VOICE_ID", default)


def get_voice_root(voice_id: str | None = None) -> Path:
    vid = voice_id or get_voice_id()
    return get_data_dir() / "output" / vid


def get_raw_media_dir() -> Path:
    return get_data_dir() / "raw_media"


def get_chrome_profile_dir() -> Path:
    return get_data_dir() / ".chrome_profile"


def get_manifests_dir() -> Path:
    return get_data_dir() / "manifests"
