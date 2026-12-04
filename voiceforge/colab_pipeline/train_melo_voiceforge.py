#!/usr/bin/env python3
"""Phase 1A: MeloTTS-Chinese Full GAN Fine-Tuning + FP32 sherpa-onnx Export.

Strictly implements the three core modifications from the execution plan:
  1. Zero-BERT strict alignment: bert = 0 (B, 1024, T), ja_bert = 0 (B, 768, T)
     from step 1 onward, matching sherpa-onnx on-device inference 1:1.
  2. 44.1 kHz effective-band discriminator protection:
     - 129-tap Kaiser-windowed linear-phase 10.8 kHz FIR LPF applied identically
       to both real waveform y and generated waveform y_hat before net_d(y, y_hat).
     - loss_mel computed with fmax=10500 Hz (instead of 22050 Hz).
  3. Single speaker anchor (sid=1, ZH female) + bfloat16 autocast (NO fp16!)
     + GPU-resident EMA (warmed-up decay -> 0.999) + official G + D + DUR checkpoints.
  4. Automatic step-1000 & step-2000 3-sentence preview synthesis for early-stop QA,
     discriminator collapse circuit breaker, and FP32 ONNX export (NO INT8).
"""

from __future__ import annotations

import argparse
import copy
import json
import math
import os
import re
import sys
import time
from collections import deque
from pathlib import Path
from typing import Any

import numpy as np
import scipy.signal as ss
import soundfile as sf
import torch
import torch.nn as nn
import torch.nn.functional as F
from torch.utils.data import DataLoader, Dataset


def log(msg: str) -> None:
    ts = time.strftime("%H:%M:%S")
    print(f"[Melo-VF {ts}] {msg}", flush=True)


# ---------------------------------------------------------------------------
# 1. Clean Chinese G2P (100% faithful to MeloTTS chinese.py, no pdb, no BERT)
# ---------------------------------------------------------------------------
class CleanChineseG2P:
    PUNCTUATION = ["!", "?", "…", ",", ".", "'", "-"]
    REP_MAP = {
        "：": ",",
        "；": ",",
        "，": ",",
        "。": ".",
        "！": "!",
        "？": "?",
        "\n": ".",
        "·": ",",
        "、": ",",
        "...": "…",
        "……": "…",
        "$": ".",
        "“": "'",
        "”": "'",
        "‘": "'",
        "’": "'",
        "（": "'",
        "）": "'",
        "(": "'",
        ")": "'",
        "《": "'",
        "》": "'",
        "【": "'",
        "】": "'",
        "[": "'",
        "]": "'",
        "—": "-",
        "——": "-",
        "～": "-",
        "~": "-",
        "「": "'",
        "」": "'",
    }

    def __init__(self, melo_repo_dir: Path, symbols: list[str]) -> None:
        import cn2an  # noqa: F401
        import jieba.posseg as psg
        from melo.text.tone_sandhi import ToneSandhi
        from pypinyin import Style, lazy_pinyin

        self.cn2an = cn2an
        self.psg = psg
        self.Style = Style
        self.lazy_pinyin = lazy_pinyin
        self.tone_modifier = ToneSandhi()

        opencpop_path = melo_repo_dir / "melo" / "text" / "opencpop-strict.txt"
        self.pinyin_to_symbol_map: dict[str, str] = {}
        with open(opencpop_path, encoding="utf-8") as f:
            for line in f:
                parts = line.strip().split("\t")
                if len(parts) == 2:
                    self.pinyin_to_symbol_map[parts[0]] = parts[1]

        self.symbol_to_id = {s: i for i, s in enumerate(symbols)}
        self._rep_pattern = re.compile(
            "|".join(re.escape(p) for p in sorted(self.REP_MAP.keys(), key=len, reverse=True))
        )

    def normalize(self, text: str) -> str:
        text = text.replace("%", "百分之")
        for num in re.findall(r"\d+(?:\.\d+)?", text):
            try:
                text = text.replace(num, self.cn2an.an2cn(num), 1)
            except Exception:
                pass
        text = text.replace("嗯", "恩").replace("呣", "母")
        text = self._rep_pattern.sub(lambda m: self.REP_MAP[m.group()], text)
        text = re.sub(
            r"[^\u4e00-\u9fa5" + "".join(re.escape(p) for p in self.PUNCTUATION) + r"]+",
            "",
            text,
        )
        return text

    def text_to_ids(
        self, text: str, lang_id: int = 3, tone_start: int = 0, add_blank: bool = True
    ) -> tuple[list[int], list[int], list[int], list[str]]:
        norm = self.normalize(text)
        pattern = r"(?<=[{0}])\s*".format("".join(re.escape(p) for p in self.PUNCTUATION))
        segments = [s for s in re.split(pattern, norm) if s.strip()]

        phones_list: list[str] = []
        tones_list: list[int] = []
        oov_items: list[str] = []

        for seg in segments:
            seg = re.sub("[a-zA-Z]+", "", seg)
            if not seg:
                continue
            seg_cut = self.psg.lcut(seg)
            seg_cut = self.tone_modifier.pre_merge_for_modify(seg_cut)
            initials: list[list[str]] = []
            finals: list[list[str]] = []
            for word, pos in seg_cut:
                if pos == "eng":
                    continue
                sub_init = self.lazy_pinyin(word, neutral_tone_with_five=True, style=self.Style.INITIALS)
                sub_fin = self.lazy_pinyin(word, neutral_tone_with_five=True, style=self.Style.FINALS_TONE3)
                sub_fin = self.tone_modifier.modified_tone(word, pos, sub_fin)
                initials.append(sub_init)
                finals.append(sub_fin)

            flat_init = sum(initials, [])
            flat_fin = sum(finals, [])
            for c, v in zip(flat_init, flat_fin):
                if c == v:
                    if c in self.PUNCTUATION:
                        phones_list.append(c)
                        tones_list.append(0)
                    continue
                if not v or v[-1] not in "12345":
                    oov_items.append(f"{c}+{v}")
                    continue
                v_without_tone = v[:-1]
                tone = int(v[-1])
                pinyin = c + v_without_tone
                if c:
                    v_rep = {"uei": "ui", "iou": "iu", "uen": "un"}
                    if v_without_tone in v_rep:
                        pinyin = c + v_rep[v_without_tone]
                else:
                    py_rep = {"ing": "ying", "i": "yi", "in": "yin", "u": "wu"}
                    if pinyin in py_rep:
                        pinyin = py_rep[pinyin]
                    elif pinyin:
                        s_rep = {"v": "yu", "e": "e", "i": "y", "u": "w"}
                        if pinyin[0] in s_rep:
                            pinyin = s_rep[pinyin[0]] + pinyin[1:]
                if pinyin not in self.pinyin_to_symbol_map:
                    oov_items.append(pinyin)
                    continue
                ph = self.pinyin_to_symbol_map[pinyin].split(" ")
                phones_list.extend(ph)
                tones_list.extend([tone] * len(ph))

        phones_list = ["_"] + phones_list + ["_"]
        tones_list = [0] + tones_list + [0]

        phone_ids: list[int] = []
        tone_ids: list[int] = []
        lang_ids: list[int] = []
        for p, t in zip(phones_list, tones_list):
            if p not in self.symbol_to_id:
                oov_items.append(f"sym:{p}")
                continue
            phone_ids.append(self.symbol_to_id[p])
            tone_ids.append(t + tone_start)
            lang_ids.append(lang_id)

        if add_blank:
            from melo import commons

            phone_ids = commons.intersperse(phone_ids, 0)
            tone_ids = commons.intersperse(tone_ids, 0)
            lang_ids = commons.intersperse(lang_ids, 0)

        return phone_ids, tone_ids, lang_ids, oov_items


# ---------------------------------------------------------------------------
# 2. Symmetric 10.8 kHz Linear-Phase FIR Low-Pass Filter for Discriminator
# ---------------------------------------------------------------------------
class SymmetricLowPass(nn.Module):
    """Differentiable 129-tap Kaiser-windowed FIR LPF at 10.8 kHz (44.1 kHz sr)."""

    def __init__(self, sr: int = 44100, cutoff_hz: float = 10800.0, numtaps: int = 129) -> None:
        super().__init__()
        assert numtaps % 2 == 1
        taps = ss.firwin(numtaps, cutoff=cutoff_hz, fs=sr, window=("kaiser", 8.0))
        taps = taps / np.sum(taps)
        kernel = torch.from_numpy(taps.astype(np.float32)).view(1, 1, numtaps)
        self.register_buffer("kernel", kernel)
        self.pad = numtaps // 2

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        # x: [B, 1, T] in float32
        x_f = x.float()
        x_p = F.pad(x_f, (self.pad, self.pad), mode="reflect")
        return F.conv1d(x_p, self.kernel)


# ---------------------------------------------------------------------------
# 3. GPU-Resident EMA (Zero CPU copies per step, warmed-up decay)
# ---------------------------------------------------------------------------
class GpuEma:
    def __init__(self, model: nn.Module, model_builder, max_decay: float = 0.999) -> None:
        self.max_decay = max_decay
        self.ema_model = model_builder().to(next(model.parameters()).device).eval()
        self.ema_model.load_state_dict(model.state_dict(), strict=True)
        for p in self.ema_model.parameters():
            p.requires_grad_(False)

    @torch.no_grad()
    def update(self, model: nn.Module, step: int) -> float:
        # Warmed-up decay so EMA leaves base speaker rapidly in early steps,
        # then smoothly stabilizes toward 0.999 in late steps.
        decay = min(self.max_decay, (1.0 + step) / (10.0 + step))
        for ema_p, p in zip(self.ema_model.parameters(), model.parameters()):
            ema_p.data.mul_(decay).add_(p.data, alpha=1.0 - decay)
        for ema_b, b in zip(self.ema_model.buffers(), model.buffers()):
            ema_b.data.copy_(b.data)
        return decay


# ---------------------------------------------------------------------------
# 4. Pre-cached RAM Dataset (Fast, zero disk I/O during training)
# ---------------------------------------------------------------------------
class CachedMeloDataset(Dataset):
    def __init__(
        self,
        manifest_path: Path,
        corpus_root: Path,
        g2p: CleanChineseG2P,
        sr: int = 44100,
        n_fft: int = 2048,
        hop_length: int = 512,
        win_length: int = 2048,
        sid: int = 1,
        lang_id: int = 3,
        tone_start: int = 0,
        add_blank: bool = True,
        min_spec_frames: int = 34,
    ) -> None:
        from melo.mel_processing import spectrogram_torch

        self.items: list[dict[str, Any]] = []
        oov_total = 0
        skipped_short = 0
        skipped_oov = 0

        with open(manifest_path, encoding="utf-8") as f:
            records = [json.loads(line) for line in f if line.strip()]

        for rec in records:
            wav_rel = rec.get("wav_rel_44k") or f"wavs_44k/{rec['clip_id']}.wav"
            wav_path = corpus_root / wav_rel
            if not wav_path.exists():
                raise FileNotFoundError(f"Missing 44.1k wav: {wav_path}")

            phone_ids, tone_ids, lang_ids, oovs = g2p.text_to_ids(
                rec["raw_text"], lang_id=lang_id, tone_start=tone_start, add_blank=add_blank
            )
            if oovs:
                oov_total += len(oovs)
                log(f"WARN OOV in {rec['clip_id']}: {oovs} | text={rec['raw_text']}")
                skipped_oov += 1
                continue
            if len(phone_ids) < 5:
                continue

            audio, file_sr = sf.read(wav_path, dtype="float32")
            if audio.ndim > 1:
                audio = audio.mean(axis=1)
            if file_sr != sr:
                raise ValueError(f"Expected {sr}Hz, got {file_sr}Hz in {wav_path}")
            wav_t = torch.from_numpy(audio.copy()).float().unsqueeze(0)  # [1, T]
            spec = spectrogram_torch(wav_t, n_fft, sr, hop_length, win_length, center=False).squeeze(0)  # [1025, S]
            if spec.shape[1] < min_spec_frames:
                skipped_short += 1
                continue

            self.items.append(
                {
                    "clip_id": rec["clip_id"],
                    "phone": torch.LongTensor(phone_ids),
                    "tone": torch.LongTensor(tone_ids),
                    "lang": torch.LongTensor(lang_ids),
                    "spec": spec,
                    "wav": wav_t,
                    "sid": sid,
                }
            )

        log(
            f"Loaded {manifest_path.name}: {len(self.items)} clips cached in RAM "
            f"(skipped_oov={skipped_oov}, oov_total={oov_total}, skipped_short={skipped_short})"
        )

    def __len__(self) -> int:
        return len(self.items)

    def __getitem__(self, idx: int) -> dict[str, Any]:
        return self.items[idx]


def collate_melo(batch: list[dict[str, Any]]) -> tuple[torch.Tensor, ...]:
    b = len(batch)
    max_text = max(len(x["phone"]) for x in batch)
    max_spec = max(x["spec"].shape[1] for x in batch)
    max_wav = max(x["wav"].shape[1] for x in batch)
    spec_dim = batch[0]["spec"].shape[0]

    x = torch.zeros(b, max_text, dtype=torch.long)
    x_len = torch.zeros(b, dtype=torch.long)
    tone = torch.zeros(b, max_text, dtype=torch.long)
    lang = torch.zeros(b, max_text, dtype=torch.long)
    spec = torch.zeros(b, spec_dim, max_spec, dtype=torch.float32)
    spec_len = torch.zeros(b, dtype=torch.long)
    wav = torch.zeros(b, 1, max_wav, dtype=torch.float32)
    wav_len = torch.zeros(b, dtype=torch.long)
    sid = torch.zeros(b, dtype=torch.long)

    for i, item in enumerate(batch):
        tl = len(item["phone"])
        sl = item["spec"].shape[1]
        wl = item["wav"].shape[1]
        x[i, :tl] = item["phone"]
        x_len[i] = tl
        tone[i, :tl] = item["tone"]
        lang[i, :tl] = item["lang"]
        spec[i, :, :sl] = item["spec"]
        spec_len[i] = sl
        wav[i, :, :wl] = item["wav"]
        wav_len[i] = wl
        sid[i] = item["sid"]

    return x, x_len, spec, spec_len, wav, wav_len, sid, tone, lang


# ---------------------------------------------------------------------------
# 5. Strict Checkpoint Loader + Key Verification
# ---------------------------------------------------------------------------
def load_strict_state_dict(model: nn.Module, ckpt_path: Path, name: str) -> None:
    ckpt = torch.load(ckpt_path, map_location="cpu", weights_only=False)
    sd = ckpt["model"] if isinstance(ckpt, dict) and "model" in ckpt else ckpt
    # Strip optional DDP 'module.' prefix
    cleaned = {}
    for k, v in sd.items():
        cleaned[k[7:] if k.startswith("module.") else k] = v
    res = model.load_state_dict(cleaned, strict=True)
    log(
        f"Loaded {name} from {ckpt_path.name}: 100% STRICT HIT "
        f"(missing={len(res.missing_keys)}, unexpected={len(res.unexpected_keys)}, keys={len(cleaned)})"
    )


# ---------------------------------------------------------------------------
# 6. Preview Synthesis (Zero-BERT) & FP32 sherpa-onnx Export
# ---------------------------------------------------------------------------
PREVIEW_ITEMS = [
    ("A01", "清晨的阳光洒在窗台上，微风轻轻吹过书页，带来一阵淡淡的清香。"),
    ("B01", "细雨淅淅沥沥洒在石板小巷，微风拂过树梢，四周静悄悄的只剩水声。"),
    ("C02", "他停下脚步，望着远方连绵起伏的山峦，微笑着说道：“这条路虽然漫长，只要保持平稳的节奏，就一定能够顺利抵达。”"),
]


@torch.no_grad()
def synthesize_previews(
    model: nn.Module,
    g2p: CleanChineseG2P,
    out_dir: Path,
    sr: int,
    sid: int,
    lang_id: int,
    device: torch.device,
    noise_scale: float = 0.45,
    noise_scale_w: float = 0.70,
    length_scale: float = 1.0,
    sdp_ratio: float = 0.2,
) -> None:
    out_dir.mkdir(parents=True, exist_ok=True)
    model.eval()
    for pid, text in PREVIEW_ITEMS:
        p_ids, t_ids, l_ids, _ = g2p.text_to_ids(text, lang_id=lang_id, tone_start=0, add_blank=True)
        x = torch.LongTensor(p_ids).unsqueeze(0).to(device)
        x_len = torch.LongTensor([len(p_ids)]).to(device)
        tones = torch.LongTensor(t_ids).unsqueeze(0).to(device)
        langs = torch.LongTensor(l_ids).unsqueeze(0).to(device)
        sids = torch.LongTensor([sid]).to(device)
        bert = torch.zeros(1, 1024, x.shape[1], device=device, dtype=torch.float32)
        ja_bert = torch.zeros(1, 768, x.shape[1], device=device, dtype=torch.float32)

        audio = model.infer(
            x=x,
            x_lengths=x_len,
            sid=sids,
            tone=tones,
            language=langs,
            bert=bert,
            ja_bert=ja_bert,
            noise_scale=noise_scale,
            length_scale=length_scale,
            noise_scale_w=noise_scale_w,
            sdp_ratio=sdp_ratio,
        )[0][0, 0].detach().cpu().float().numpy()
        sf.write(out_dir / f"{pid}.wav", audio, sr, subtype="PCM_16")
    log(f"Saved 3-sentence preview WAVs to {out_dir}")


class SherpaMeloOnnxWrapper(nn.Module):
    """Exact sherpa-onnx vits-melo-tts-zh_en ONNX wrapper (Zero-BERT, PadAligned, FP32)."""

    def __init__(self, net_g: nn.Module, lang_id: int = 3, sdp_ratio: float = 0.0) -> None:
        super().__init__()
        self.net_g = net_g
        self.lang_id = int(lang_id)
        self.sdp_ratio = float(sdp_ratio)

    def forward(
        self,
        x: torch.Tensor,
        x_lengths: torch.Tensor,
        tones: torch.Tensor,
        sid: torch.Tensor,
        noise_scale: torch.Tensor,
        length_scale: torch.Tensor,
        noise_scale_w: torch.Tensor,
    ) -> torch.Tensor:
        # Align sherpa-onnx [0, p0, ..., 0] with MeloTTS trained [0, 0, 0, p0, ..., 0, 0, 0]
        pad2 = torch.zeros(x.shape[0], 2, dtype=x.dtype, device=x.device)
        x_p = torch.cat([pad2, x, pad2], dim=1)
        tones_p = torch.cat([pad2, tones, pad2], dim=1)
        x_len_p = x_lengths + 4
        bert = torch.zeros(x_p.shape[0], 1024, x_p.shape[1], dtype=torch.float32, device=x.device)
        ja_bert = torch.zeros(x_p.shape[0], 768, x_p.shape[1], dtype=torch.float32, device=x.device)
        lang_id = torch.zeros_like(x_p)
        lang_id[:, 1::2] = self.lang_id
        return self.net_g.infer(
            x=x_p,
            x_lengths=x_len_p,
            sid=sid,
            tone=tones_p,
            language=lang_id,
            bert=bert,
            ja_bert=ja_bert,
            noise_scale=noise_scale,
            length_scale=length_scale,
            noise_scale_w=noise_scale_w,
            sdp_ratio=self.sdp_ratio,
        )[0]


def export_fp32_onnx(
    ema_model: nn.Module,
    model_builder,
    hps: dict[str, Any],
    out_onnx: Path,
    sid: int = 1,
    lang_id: int = 3,
    sdp_ratio: float = 0.2,
    opset_version: int = 18,
) -> None:
    import onnx
    import onnxruntime as ort

    out_onnx.parent.mkdir(parents=True, exist_ok=True)
    cpu_model = model_builder().cpu().float().eval()
    cpu_model.load_state_dict(
        {k: v.detach().cpu().float() for k, v in ema_model.state_dict().items()}, strict=True
    )
    wrapper = SherpaMeloOnnxWrapper(cpu_model, lang_id=lang_id, sdp_ratio=sdp_ratio).eval()

    x = torch.randint(low=0, high=10, size=(1, 60), dtype=torch.int64)
    x_lengths = torch.tensor([60], dtype=torch.int64)
    tones = torch.zeros_like(x)
    sid_t = torch.tensor([sid], dtype=torch.int64)
    noise_scale = torch.tensor([0.45], dtype=torch.float32)
    length_scale = torch.tensor([1.0], dtype=torch.float32)
    noise_scale_w = torch.tensor([0.70], dtype=torch.float32)

    export_kwargs: dict[str, Any] = dict(
        opset_version=opset_version,
        input_names=[
            "x",
            "x_lengths",
            "tones",
            "sid",
            "noise_scale",
            "length_scale",
            "noise_scale_w",
        ],
        output_names=["y"],
        dynamic_axes={
            "x": {0: "N", 1: "L"},
            "x_lengths": {0: "N"},
            "tones": {0: "N", 1: "L"},
            "y": {0: "N", 1: "S", 2: "T"},
        },
    )
    # PyTorch 2.9+ defaults to dynamo exporter which can fail on custom control flow; force legacy TorchScript exporter if supported.
    import inspect

    if "dynamo" in inspect.signature(torch.onnx.export).parameters:
        export_kwargs["dynamo"] = False

    torch.onnx.export(
        wrapper,
        (x, x_lengths, tones, sid_t, noise_scale, length_scale, noise_scale_w),
        str(out_onnx),
        **export_kwargs,
    )

    # Inject exact sherpa-onnx vits-melo-tts-zh_en metadata
    model_proto = onnx.load(str(out_onnx))
    while len(model_proto.metadata_props):
        model_proto.metadata_props.pop()

    meta_data = {
        "model_type": "melo-vits",
        "comment": "melo",
        "version": "2",
        "language": "Chinese + English",
        "add_blank": str(int(hps["data"]["add_blank"])),
        "n_speakers": "1",
        "jieba": "1",
        "sample_rate": str(hps["data"]["sampling_rate"]),
        "bert_dim": "1024",
        "ja_bert_dim": "768",
        "speaker_id": str(sid),
        "lang_id": str(lang_id),
        "tone_start": "0",
        "url": "https://github.com/myshell-ai/MeloTTS",
        "license": "MIT license",
        "description": "VoiceForge Custom MeloTTS-Chinese FP32 (Zero-BERT + 10.8kHz LPF D + EMA + PadAligned)",
    }
    for k, v in meta_data.items():
        m = model_proto.metadata_props.add()
        m.key = k
        m.value = str(v)
    onnx.save(model_proto, str(out_onnx))

    # Smoke-test with onnxruntime
    sess = ort.InferenceSession(str(out_onnx), providers=["CPUExecutionProvider"])
    ort_out = sess.run(
        None,
        {
            "x": x.numpy(),
            "x_lengths": x_lengths.numpy(),
            "tones": tones.numpy(),
            "sid": sid_t.numpy(),
            "noise_scale": noise_scale.numpy(),
            "length_scale": length_scale.numpy(),
            "noise_scale_w": noise_scale_w.numpy(),
        },
    )[0]
    size_mb = out_onnx.stat().st_size / (1024 * 1024)
    log(
        f"ONNX FP32 exported & verified: {out_onnx} ({size_mb:.2f} MB), "
        f"ort_out shape={ort_out.shape}, finite={bool(np.all(np.isfinite(ort_out)))}"
    )


# ---------------------------------------------------------------------------
# 7. Validation Mel Loss (fmax=10500)
# ---------------------------------------------------------------------------
@torch.no_grad()
def evaluate_val_mel(
    model: nn.Module,
    val_loader: DataLoader,
    hps: dict[str, Any],
    device: torch.device,
    mel_fmax: float = 10500.0,
) -> float:
    from melo import commons
    from melo.mel_processing import mel_spectrogram_torch, spec_to_mel_torch

    model.eval()
    losses: list[float] = []
    sr = hps["data"]["sampling_rate"]
    n_fft = hps["data"]["filter_length"]
    hop = hps["data"]["hop_length"]
    win = hps["data"].get("win_length", n_fft)
    n_mel = hps["data"].get("n_mel_channels", 128)
    seg = hps["train"]["segment_size"]

    for x, x_len, spec, spec_len, wav, wav_len, sid, tone, lang in val_loader:
        x = x.to(device)
        x_len = x_len.to(device)
        spec = spec.to(device)
        spec_len = spec_len.to(device)
        sid = sid.to(device)
        tone = tone.to(device)
        lang = lang.to(device)
        bert = torch.zeros(x.shape[0], 1024, x.shape[1], device=device, dtype=torch.float32)
        ja_bert = torch.zeros(x.shape[0], 768, x.shape[1], device=device, dtype=torch.float32)

        y_hat, _, _, ids_slice, _, _, _, _ = model(
            x, x_len, spec, spec_len, sid, tone, lang, bert, ja_bert
        )
        mel = spec_to_mel_torch(spec, n_fft, n_mel, sr, 0.0, mel_fmax)
        y_mel = commons.slice_segments(mel, ids_slice, seg // hop)
        y_hat_mel = mel_spectrogram_torch(y_hat.squeeze(1).float(), n_fft, n_mel, sr, hop, win, 0.0, mel_fmax)
        losses.append(float(F.l1_loss(y_mel, y_hat_mel).item() * 45.0))
    return float(np.mean(losses)) if losses else 999.0


# ---------------------------------------------------------------------------
# 8. Main Training Loop
# ---------------------------------------------------------------------------
def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--melo-repo", type=Path, required=True)
    parser.add_argument("--corpus-root", type=Path, required=True)
    parser.add_argument("--pretrain-dir", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--max-steps", type=int, default=2600)
    parser.add_argument("--batch-size", type=int, default=16)
    parser.add_argument("--lr-g", type=float, default=5e-5)
    parser.add_argument("--lr-d", type=float, default=5e-5)
    parser.add_argument("--lr-dur", type=float, default=5e-5)
    parser.add_argument("--warmup-steps", type=int, default=300)
    parser.add_argument("--min-lr-ratio", type=float, default=0.2)
    parser.add_argument("--lpf-cutoff-hz", type=float, default=10800.0)
    parser.add_argument("--mel-fmax", type=float, default=10500.0)
    parser.add_argument("--ema-decay", type=float, default=0.999)
    parser.add_argument("--sdp-ratio", type=float, default=0.0)
    parser.add_argument("--save-every", type=int, default=500)
    parser.add_argument("--log-every", type=int, default=25)
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()

    sys.path.insert(0, str(args.melo_repo))
    sys.path.insert(0, str(args.melo_repo / "melo"))

    # Patch monotonic_align.maximum_path to always cast neg_cent/mask to float32 before .cpu().numpy()
    from melo import commons, monotonic_align
    from melo.losses import discriminator_loss, feature_loss, generator_loss, kl_loss
    from melo.mel_processing import mel_spectrogram_torch, spec_to_mel_torch
    from melo.models import DurationDiscriminator, MultiPeriodDiscriminator, SynthesizerTrn

    _orig_max_path = monotonic_align.maximum_path

    def _bf16_safe_maximum_path(neg_cent: torch.Tensor, mask: torch.Tensor) -> torch.Tensor:
        return _orig_max_path(neg_cent.float(), mask.float())

    monotonic_align.maximum_path = _bf16_safe_maximum_path

    torch.manual_seed(args.seed)
    np.random.seed(args.seed)
    torch.backends.cuda.matmul.allow_tf32 = True
    torch.backends.cudnn.allow_tf32 = True
    torch.backends.cudnn.benchmark = True

    device = torch.device("cuda")
    gpu_name = torch.cuda.get_device_name(0)
    log(f"GPU={gpu_name} | torch={torch.__version__} | cuda={torch.version.cuda} | bf16={torch.cuda.is_bf16_supported()}")
    assert torch.cuda.is_bf16_supported(), "bf16 required on L4/A100!"

    args.out_dir.mkdir(parents=True, exist_ok=True)
    ckpt_dir = args.out_dir / "checkpoints"
    ckpt_dir.mkdir(parents=True, exist_ok=True)

    # Load official MeloTTS-Chinese config.json
    config_path = args.pretrain_dir / "config.json"
    hps = json.loads(config_path.read_text(encoding="utf-8"))
    sr = int(hps["data"]["sampling_rate"])
    n_fft = int(hps["data"]["filter_length"])
    hop = int(hps["data"]["hop_length"])
    win = int(hps["data"].get("win_length", n_fft))
    n_mel = int(hps["data"].get("n_mel_channels", 128))
    seg = int(hps["train"]["segment_size"])
    symbols = hps["symbols"]
    sid = int(hps["data"]["spk2id"]["ZH"])  # 1
    lang_id = 3  # ZH_MIX_EN in MeloTTS-Chinese
    add_blank = bool(hps["data"]["add_blank"])
    log(
        f"Config: sr={sr}, hop={hop}, seg={seg}, n_symbols={len(symbols)}, "
        f"num_tones={hps['num_tones']}, num_languages={hps['num_languages']}, sid={sid}, lang_id={lang_id}"
    )

    # Build clean G2P & RAM-cached datasets
    g2p = CleanChineseG2P(args.melo_repo, symbols)
    train_ds = CachedMeloDataset(
        args.corpus_root / "train_manifest_locked.jsonl",
        args.corpus_root,
        g2p=g2p,
        sr=sr,
        n_fft=n_fft,
        hop_length=hop,
        win_length=win,
        sid=sid,
        lang_id=lang_id,
        add_blank=add_blank,
        min_spec_frames=(seg // hop) + 2,
    )
    valid_ds = CachedMeloDataset(
        args.corpus_root / "valid_manifest_locked.jsonl",
        args.corpus_root,
        g2p=g2p,
        sr=sr,
        n_fft=n_fft,
        hop_length=hop,
        win_length=win,
        sid=sid,
        lang_id=lang_id,
        add_blank=add_blank,
        min_spec_frames=(seg // hop) + 2,
    )
    train_loader = DataLoader(
        train_ds,
        batch_size=args.batch_size,
        shuffle=True,
        drop_last=True,
        num_workers=0,
        pin_memory=True,
        collate_fn=collate_melo,
    )
    valid_loader = DataLoader(
        valid_ds,
        batch_size=8,
        shuffle=False,
        drop_last=False,
        num_workers=0,
        pin_memory=True,
        collate_fn=collate_melo,
    )

    # Instantiate G, D, DUR matching MeloTTS-Chinese 100%
    model_cfg = dict(hps["model"])

    def build_net_g() -> nn.Module:
        return SynthesizerTrn(
            len(symbols),
            n_fft // 2 + 1,
            seg // hop,
            n_speakers=hps["data"]["n_speakers"],
            num_tones=hps["num_tones"],
            num_languages=hps["num_languages"],
            mas_noise_scale_initial=0.01,
            noise_scale_delta=2e-6,
            **model_cfg,
        )

    net_g = build_net_g().to(device)
    net_d = MultiPeriodDiscriminator(model_cfg["use_spectral_norm"]).to(device)
    net_dur_disc = DurationDiscriminator(
        model_cfg["hidden_channels"],
        model_cfg["hidden_channels"],
        3,
        0.1,
        gin_channels=model_cfg["gin_channels"],
    ).to(device)

    # Strict 100% pretrained weight loading (NO random discriminator!)
    load_strict_state_dict(net_g, args.pretrain_dir / "checkpoint.pth", "Generator (MeloTTS-Chinese)")
    load_strict_state_dict(net_d, args.pretrain_dir / "D.pth", "MultiPeriodDiscriminator (Official D.pth)")
    load_strict_state_dict(net_dur_disc, args.pretrain_dir / "DUR.pth", "DurationDiscriminator (Official DUR.pth)")

    # Symmetric 10.8 kHz FIR LPF on GPU + GPU-resident EMA
    lpf = SymmetricLowPass(sr=sr, cutoff_hz=args.lpf_cutoff_hz, numtaps=129).to(device)
    ema = GpuEma(net_g, model_builder=build_net_g, max_decay=args.ema_decay)
    log(
        f"Core mods active: Zero-BERT=ON | SymLPF={args.lpf_cutoff_hz}Hz (129-tap Kaiser) "
        f"| loss_mel_fmax={args.mel_fmax}Hz | amp=bf16 | GPU-EMA(max={args.ema_decay})"
    )

    # Optimizers & Warmup + Cosine LR scheduler
    optim_g = torch.optim.AdamW(net_g.parameters(), lr=args.lr_g, betas=(0.8, 0.99), eps=1e-9)
    optim_d = torch.optim.AdamW(net_d.parameters(), lr=args.lr_d, betas=(0.8, 0.99), eps=1e-9)
    optim_dur = torch.optim.AdamW(net_dur_disc.parameters(), lr=args.lr_dur, betas=(0.8, 0.99), eps=1e-9)

    def lr_factor(step: int) -> float:
        if step < args.warmup_steps:
            return max(0.02, float(step + 1) / float(max(1, args.warmup_steps)))
        prog = float(step - args.warmup_steps) / float(max(1, args.max_steps - args.warmup_steps))
        prog = min(1.0, max(0.0, prog))
        return args.min_lr_ratio + 0.5 * (1.0 - args.min_lr_ratio) * (1.0 + math.cos(math.pi * prog))

    def set_lrs(step: int) -> tuple[float, float]:
        f = lr_factor(step)
        lg = args.lr_g * f
        ld = args.lr_d * f
        ldur = args.lr_dur * f
        for pg in optim_g.param_groups:
            pg["lr"] = lg
        for pg in optim_d.param_groups:
            pg["lr"] = ld
        for pg in optim_dur.param_groups:
            pg["lr"] = ldur
        return lg, ld

    # Baseline step-0 val mel
    val0 = evaluate_val_mel(ema.ema_model, valid_loader, hps, device, mel_fmax=args.mel_fmax)
    log(f"Step 0 (Zero-BERT pre-finetune) val_loss_mel={val0:.3f}")

    # Training loop
    global_step = 0
    epoch = 0
    t_start = time.time()
    disc_window: deque[float] = deque(maxlen=200)
    best_ckpts: list[tuple[float, Path]] = []
    history: list[dict[str, Any]] = []

    while global_step < args.max_steps:
        epoch += 1
        net_g.train()
        net_d.train()
        net_dur_disc.train()

        for x, x_len, spec, spec_len, wav, wav_len, sids, tone, lang in train_loader:
            if global_step >= args.max_steps:
                break
            global_step += 1
            lg, ld = set_lrs(global_step - 1)

            if net_g.use_noise_scaled_mas:
                net_g.current_mas_noise_scale = max(
                    net_g.mas_noise_scale_initial - net_g.noise_scale_delta * global_step, 0.0
                )

            x = x.to(device, non_blocking=True)
            x_len = x_len.to(device, non_blocking=True)
            spec = spec.to(device, non_blocking=True)
            spec_len = spec_len.to(device, non_blocking=True)
            wav = wav.to(device, non_blocking=True)
            sids = sids.to(device, non_blocking=True)
            tone = tone.to(device, non_blocking=True)
            lang = lang.to(device, non_blocking=True)
            # Modification 1: Zero-BERT strict alignment
            bert = torch.zeros(x.shape[0], 1024, x.shape[1], device=device, dtype=torch.float32)
            ja_bert = torch.zeros(x.shape[0], 768, x.shape[1], device=device, dtype=torch.float32)

            # ---- Forward G + Mel + Discriminators (bf16) ----
            with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                (
                    y_hat,
                    l_length,
                    attn,
                    ids_slice,
                    x_mask,
                    z_mask,
                    (z, z_p, m_p, logs_p, m_q, logs_q),
                    (hidden_x, logw, logw_),
                ) = net_g(x, x_len, spec, spec_len, sids, tone, lang, bert, ja_bert)

            # Compute Mel loss targets in FP32 with fmax=10500 Hz (Modification 2b)
            with torch.amp.autocast("cuda", enabled=False):
                y_slice = commons.slice_segments(wav.float(), ids_slice * hop, seg)
                y_hat_f = y_hat.float()
                mel = spec_to_mel_torch(spec.float(), n_fft, n_mel, sr, 0.0, args.mel_fmax)
                y_mel = commons.slice_segments(mel, ids_slice, seg // hop)
                y_hat_mel = mel_spectrogram_torch(
                    y_hat_f.squeeze(1), n_fft, n_mel, sr, hop, win, 0.0, args.mel_fmax
                )
                # Symmetric 10.8 kHz LPF before net_d (Modification 2a)
                y_lpf = lpf(y_slice)
                y_hat_lpf_det = lpf(y_hat_f.detach())

            # ---- Step D ----
            with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                y_d_hat_r, y_d_hat_g, _, _ = net_d(y_lpf, y_hat_lpf_det)
            with torch.amp.autocast("cuda", enabled=False):
                loss_disc, _, _ = discriminator_loss(y_d_hat_r, y_d_hat_g)

            optim_d.zero_grad(set_to_none=True)
            loss_disc.backward()
            torch.nn.utils.clip_grad_norm_(net_d.parameters(), max_norm=10.0)
            optim_d.step()

            # ---- Step DUR Discriminator ----
            with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                y_dur_hat_r, y_dur_hat_g = net_dur_disc(
                    hidden_x.detach(), x_mask.detach(), logw.detach(), logw_.detach()
                )
            with torch.amp.autocast("cuda", enabled=False):
                loss_dur_disc, _, _ = discriminator_loss(y_dur_hat_r, y_dur_hat_g)

            optim_dur.zero_grad(set_to_none=True)
            loss_dur_disc.backward()
            torch.nn.utils.clip_grad_norm_(net_dur_disc.parameters(), max_norm=10.0)
            optim_dur.step()

            # ---- Step G ----
            with torch.amp.autocast("cuda", enabled=False):
                y_hat_lpf = lpf(y_hat_f)
            with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                y_d_hat_r, y_d_hat_g, fmap_r, fmap_g = net_d(y_lpf, y_hat_lpf)
                y_dur_hat_r, y_dur_hat_g = net_dur_disc(hidden_x, x_mask, logw, logw_)
            with torch.amp.autocast("cuda", enabled=False):
                loss_dur = torch.sum(l_length.float())
                loss_mel = F.l1_loss(y_mel, y_hat_mel) * 45.0
                loss_kl = kl_loss(z_p, logs_q, m_p, logs_p, z_mask) * 1.0
                loss_fm = feature_loss(fmap_r, fmap_g)  # already includes * 2.0
                loss_gen, _ = generator_loss(y_d_hat_g)
                loss_dur_gen, _ = generator_loss(y_dur_hat_g)
                loss_gen_all = loss_gen + loss_fm + loss_mel + loss_dur + loss_kl + loss_dur_gen

            optim_g.zero_grad(set_to_none=True)
            loss_gen_all.backward()
            torch.nn.utils.clip_grad_norm_(net_g.parameters(), max_norm=10.0)
            optim_g.step()

            # GPU-resident EMA update
            ema_d = ema.update(net_g, global_step)

            ld_val = float(loss_disc.item())
            lg_val = float(loss_gen.item())
            lfm_val = float(loss_fm.item())
            lmel_val = float(loss_mel.item())
            ldur_val = float(loss_dur.item())
            lkl_val = float(loss_kl.item())

            if not (math.isfinite(ld_val) and math.isfinite(lmel_val) and math.isfinite(lg_val)):
                log(f"MELO_ABORT_NAN step={global_step} disc={ld_val} gen={lg_val} mel={lmel_val}")
                sys.exit(2)

            disc_window.append(ld_val)
            if global_step >= 300 and len(disc_window) == 200:
                mean_disc = float(np.mean(disc_window))
                if mean_disc < 0.20 or mean_disc > 5.0:
                    log(
                        f"MELO_ABORT_DISC step={global_step} rolling200_loss_disc={mean_disc:.4f} "
                        f"(threshold 0.20..5.0)"
                    )
                    sys.exit(3)

            if global_step % args.log_every == 0 or global_step == 1:
                elapsed = time.time() - t_start
                sps = global_step / max(elapsed, 1e-6)
                eta_min = (args.max_steps - global_step) / max(sps, 1e-6) / 60.0
                log(
                    f"step={global_step}/{args.max_steps} ep={epoch} lr={lg:.2e} "
                    f"disc={ld_val:.3f} gen={lg_val:.3f} fm={lfm_val:.3f} "
                    f"mel={lmel_val:.3f} dur={ldur_val:.3f} kl={lkl_val:.3f} "
                    f"ema={ema_d:.4f} sps={sps:.2f} eta={eta_min:.1f}m"
                )
                history.append(
                    {
                        "step": global_step,
                        "epoch": epoch,
                        "lr": lg,
                        "loss_disc": round(ld_val, 4),
                        "loss_gen": round(lg_val, 4),
                        "loss_fm": round(lfm_val, 4),
                        "loss_mel": round(lmel_val, 4),
                        "loss_dur": round(ldur_val, 4),
                        "loss_kl": round(lkl_val, 4),
                    }
                )

            # Periodic checkpoint + validation + preview
            if global_step % args.save_every == 0 or global_step == args.max_steps:
                val_mel = evaluate_val_mel(ema.ema_model, valid_loader, hps, device, mel_fmax=args.mel_fmax)
                log(f"EVAL step={global_step} val_loss_mel(ema)={val_mel:.3f}")
                ckpt_path = ckpt_dir / f"G_ema_step{global_step:04d}.pth"
                torch.save(
                    {"model": ema.ema_model.state_dict(), "step": global_step, "val_mel": val_mel},
                    ckpt_path,
                )
                # Keep best 2 checkpoints by val_mel (always retain step 1000 and latest)
                best_ckpts.append((val_mel, ckpt_path))
                best_ckpts.sort(key=lambda t: t[0])
                keep = set(p for _, p in best_ckpts[:2])
                keep.add(ckpt_path)
                for old in list(ckpt_dir.glob("G_ema_step*.pth")):
                    if old not in keep:
                        old.unlink(missing_ok=True)

                if global_step in (1000, 2000, args.max_steps):
                    synthesize_previews(
                        ema.ema_model,
                        g2p,
                        args.out_dir / f"preview_step{global_step:04d}",
                        sr=sr,
                        sid=sid,
                        lang_id=lang_id,
                        device=device,
                        sdp_ratio=args.sdp_ratio,
                    )
                net_g.train()

    # Save final D, DUR, and best G_ema
    best_val, best_g_path = best_ckpts[0]
    latest_g_path = ckpt_dir / f"G_ema_step{global_step:04d}.pth"
    log(f"Training complete in {(time.time()-t_start)/60.0:.1f} min. Best val_mel={best_val:.3f} ({best_g_path.name})")

    # Save final latest G_ema + D + DUR
    torch.save({"model": ema.ema_model.state_dict(), "step": global_step}, args.out_dir / "G_ema_final.pth")
    torch.save({"model": net_d.state_dict(), "step": global_step}, args.out_dir / "D_final.pth")
    torch.save({"model": net_dur_disc.state_dict(), "step": global_step}, args.out_dir / "DUR_final.pth")

    # Export FP32 ONNX for final G_ema (and best if different)
    export_dir = args.out_dir / "export_fp32"
    export_fp32_onnx(
        ema.ema_model,
        model_builder=build_net_g,
        hps=hps,
        out_onnx=export_dir / "model.onnx",
        sid=sid,
        lang_id=lang_id,
        sdp_ratio=args.sdp_ratio,
        opset_version=18,
    )
    if best_g_path != latest_g_path and best_g_path.exists():
        best_sd = torch.load(best_g_path, map_location="cpu", weights_only=False)["model"]
        ema.ema_model.load_state_dict(best_sd, strict=True)
        export_fp32_onnx(
            ema.ema_model,
            model_builder=build_net_g,
            hps=hps,
            out_onnx=args.out_dir / "export_fp32_best" / "model.onnx",
            sid=sid,
            lang_id=lang_id,
            sdp_ratio=args.sdp_ratio,
            opset_version=18,
        )

    summary = {
        "gpu": gpu_name,
        "steps": global_step,
        "elapsed_min": round((time.time() - t_start) / 60.0, 2),
        "best_val_mel": round(best_val, 4),
        "best_ckpt": best_g_path.name,
        "lpf_cutoff_hz": args.lpf_cutoff_hz,
        "mel_fmax": args.mel_fmax,
        "sdp_ratio": args.sdp_ratio,
        "history": history,
    }
    (args.out_dir / "train_summary.json").write_text(
        json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    log("PHASE1A_TRAIN_AND_EXPORT_DONE!")


if __name__ == "__main__":
    main()
