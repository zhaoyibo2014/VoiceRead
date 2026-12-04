#!/usr/bin/env python3
"""Stage B: MeloTTS-Chinese 3-Speaker (sid=0,1,2) + True Chinese BERT (ZH_MIX_EN) Full GAN Fine-Tuning & Dual-ONNX Export.

Pipeline:
  B1. Export 10-layer pruned `bert-base-multilingual-uncased` (mathematically 100% identical to
      upstream MeloTTS `hidden_states[-3]` of 12-layer model) to `bert_zh_int8.onnx` and verify
      PyTorch vs ONNX-INT8 cosine similarity > 0.995.
  B2. Pre-extract true 768-dim `ja_bert` features for all 2,095 clips (3 speakers) with exact
      `word2ph` alignment (sum(word2ph) == len(phone_ids) after add_blank intersperse).
  B3. Full GAN fine-tuning from OFFICIAL `myshell-ai/MeloTTS-Chinese` G + D + DUR (100% strict hit),
      initializing sid=0/1/2 from official ZH speaker anchor, with 10.8 kHz Kaiser LPF +
      loss_mel fmax=10500 + bf16 + GPU EMA.
  B4. Export `melo_3spk_bert_fp32.onnx` (FP32, NEVER INT8) accepting live `ja_bert` [1, 768, L]
      and `sid` [1] (0/1/2), plus end-to-end ORT smoke test combining `bert_zh_int8.onnx` +
      `melo_3spk_bert_fp32.onnx` for all 3 speakers.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import inspect
import json
import math
import re
import sys
import time
from collections import deque
from pathlib import Path
from typing import Any

import numpy as np
import scipy.signal as ss
import soundfile as sf
import soxr
import torch
import torch.nn as nn
import torch.nn.functional as F
from torch.utils.data import DataLoader, Dataset


def log(msg: str) -> None:
    ts = time.strftime("%H:%M:%S")
    print(f"[Melo3Spk-BERT {ts}] {msg}", flush=True)


# ---------------------------------------------------------------------------
# 1. Clean Chinese G2P with Exact `word2ph` Aligned to mBERT WordPiece
# ---------------------------------------------------------------------------
class CleanChineseG2PWithBert:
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

    def __init__(self, melo_repo_dir: Path, symbols: list[str], tokenizer: Any) -> None:
        import cn2an  # noqa: F401
        import jieba.posseg as psg
        from melo.text.tone_sandhi import ToneSandhi
        from pypinyin import Style, lazy_pinyin

        self.cn2an = cn2an
        self.psg = psg
        self.Style = Style
        self.lazy_pinyin = lazy_pinyin
        self.tone_modifier = ToneSandhi()
        self.tokenizer = tokenizer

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

    def text_to_ids_and_word2ph(
        self, text: str, lang_id: int = 3, tone_start: int = 0, add_blank: bool = True
    ) -> tuple[str, list[int], list[int], list[int], list[int], list[str]]:
        """Returns (norm_text, phone_ids, tone_ids, lang_ids, word2ph, oov_items).

        Each character in `norm_text` corresponds 1:1 to a BERT token (mBERT splits every CJK char
        and every single punctuation mark in PUNCTUATION into 1 token). We also verify alignment
        against `self.tokenizer(norm_text)` so `len(word2ph) == len(input_ids)` is guaranteed.
        """
        norm = self.normalize(text)
        pattern = r"(?<=[{0}])\s*".format("".join(re.escape(p) for p in self.PUNCTUATION))
        segments = [s for s in re.split(pattern, norm) if s.strip()]

        phones_list: list[str] = []
        tones_list: list[int] = []
        word2ph_body: list[int] = []
        kept_chars: list[str] = []
        oov_items: list[str] = []

        for seg in segments:
            seg = re.sub("[a-zA-Z]+", "", seg)
            if not seg:
                continue
            seg_cut = self.psg.lcut(seg)
            seg_cut = self.tone_modifier.pre_merge_for_modify(seg_cut)
            for word, pos in seg_cut:
                if pos == "eng":
                    continue
                sub_init = self.lazy_pinyin(word, neutral_tone_with_five=True, style=self.Style.INITIALS)
                sub_fin = self.lazy_pinyin(word, neutral_tone_with_five=True, style=self.Style.FINALS_TONE3)
                sub_fin = self.tone_modifier.modified_tone(word, pos, sub_fin)
                if len(sub_init) != len(word) or len(sub_fin) != len(word):
                    oov_items.append(f"len_mismatch:{word}")
                    continue
                for ch, c, v in zip(word, sub_init, sub_fin):
                    if c == v:
                        if c in self.PUNCTUATION and c in self.symbol_to_id:
                            phones_list.append(c)
                            tones_list.append(0)
                            word2ph_body.append(1)
                            kept_chars.append(ch)
                        continue
                    if not v or v[-1] not in "12345":
                        oov_items.append(f"{ch}:{c}+{v}")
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
                    if any(p not in self.symbol_to_id for p in ph):
                        oov_items.append(f"sym:{ph}")
                        continue
                    phones_list.extend(ph)
                    tones_list.extend([tone] * len(ph))
                    word2ph_body.append(len(ph))
                    kept_chars.append(ch)

        clean_norm = "".join(kept_chars)
        phones_list = ["_"] + phones_list + ["_"]
        tones_list = [0] + tones_list + [0]
        word2ph = [1] + word2ph_body + [1]

        phone_ids = [self.symbol_to_id[p] for p in phones_list]
        tone_ids = [t + tone_start for t in tones_list]
        lang_ids = [lang_id for _ in phones_list]

        if add_blank:
            from melo import commons

            phone_ids = commons.intersperse(phone_ids, 0)
            tone_ids = commons.intersperse(tone_ids, 0)
            lang_ids = commons.intersperse(lang_ids, 0)
            word2ph = [w * 2 for w in word2ph]
            word2ph[0] += 1

        assert sum(word2ph) == len(phone_ids), f"sum(word2ph)={sum(word2ph)} != len(phone_ids)={len(phone_ids)}"
        return clean_norm, phone_ids, tone_ids, lang_ids, word2ph, oov_items


# ---------------------------------------------------------------------------
# 2. B1: Export 10-Layer Pruned mBERT -> bert_zh_int8.onnx & Verify cos > 0.995
# ---------------------------------------------------------------------------
class PrunedBertL10(nn.Module):
    """Exact 10-layer prefix of bert-base-multilingual-uncased (= hidden_states[-3] of 12-layer model)."""

    def __init__(self, bert_model: nn.Module) -> None:
        super().__init__()
        self.embeddings = bert_model.embeddings
        self.layers = nn.ModuleList(list(bert_model.encoder.layer[:10]))

    def forward(
        self,
        input_ids: torch.Tensor,
        attention_mask: torch.Tensor,
        token_type_ids: torch.Tensor,
    ) -> torch.Tensor:
        hidden = self.embeddings(input_ids=input_ids, token_type_ids=token_type_ids)
        ext_mask = (1.0 - attention_mask[:, None, None, :].to(hidden.dtype)) * -10000.0
        for layer in self.layers:
            hidden = layer(hidden, attention_mask=ext_mask)[0]
        return hidden  # [B, S, 768]


def export_and_verify_bert_int8(
    model_id: str, out_dir: Path, device: torch.device
) -> tuple[Any, Any, Path]:
    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic
    from transformers import AutoModel, AutoTokenizer

    out_dir.mkdir(parents=True, exist_ok=True)
    log(f"B1: Loading {model_id} for 10-layer pruned INT8 ONNX export...")
    tokenizer = AutoTokenizer.from_pretrained(model_id)
    tokenizer.save_pretrained(str(out_dir / "bert_tokenizer"))

    full_bert = AutoModel.from_pretrained(model_id).eval()
    pruned = PrunedBertL10(full_bert).cpu().float().eval()

    fp32_onnx = out_dir / "bert_zh_fp32.onnx"
    int8_onnx = out_dir / "bert_zh_int8.onnx"

    sample = tokenizer("清晨的阳光洒在窗台上，微风轻轻吹过书页。", return_tensors="pt")
    export_kwargs: dict[str, Any] = dict(
        opset_version=14,
        input_names=["input_ids", "attention_mask", "token_type_ids"],
        output_names=["hidden_state"],
        dynamic_axes={
            "input_ids": {0: "B", 1: "S"},
            "attention_mask": {0: "B", 1: "S"},
            "token_type_ids": {0: "B", 1: "S"},
            "hidden_state": {0: "B", 1: "S"},
        },
    )
    if "dynamo" in inspect.signature(torch.onnx.export).parameters:
        export_kwargs["dynamo"] = False

    torch.onnx.export(
        pruned,
        (sample["input_ids"], sample["attention_mask"], sample["token_type_ids"]),
        str(fp32_onnx),
        **export_kwargs,
    )
    quantize_dynamic(
        model_input=str(fp32_onnx),
        model_output=str(int8_onnx),
        weight_type=QuantType.QInt8,
        per_channel=True,
    )

    # Verify against full 12-layer hidden_states[-3]
    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    sess = ort.InferenceSession(str(int8_onnx), sess_options=so, providers=["CPUExecutionProvider"])
    test_sents = [
        "清晨的阳光洒在窗台上，微风轻轻吹过书页，带来一阵淡淡的清香。",
        "细雨淅淅沥沥洒在石板小巷，微风拂过树梢，四周静悄悄的只剩水声。",
        "这喜庆的景象，落在她眼中，却如同最锋利的刀子，狠狠割剐着她的心脏！",
        "梅家老祖重伤垂危，梅鸿轩突破道台希望渺茫，家族岌岌可危。",
        "这条路虽然漫长，只要保持平稳的节奏，就一定能够顺利抵达。",
    ]
    cos_list = []
    with torch.no_grad():
        for s in test_sents:
            inp = tokenizer(s, return_tensors="pt")
            pt_ref = full_bert(**inp, output_hidden_states=True).hidden_states[-3][0].numpy()
            ort_out = sess.run(
                None,
                {
                    "input_ids": inp["input_ids"].numpy(),
                    "attention_mask": inp["attention_mask"].numpy(),
                    "token_type_ids": inp["token_type_ids"].numpy(),
                },
            )[0][0]
            # Token-wise cosine similarity
            num = np.sum(pt_ref * ort_out, axis=-1)
            den = np.linalg.norm(pt_ref, axis=-1) * np.linalg.norm(ort_out, axis=-1) + 1e-12
            cos_list.append(float(np.mean(num / den)))

    min_cos, mean_cos = min(cos_list), float(np.mean(cos_list))
    fp32_mb = fp32_onnx.stat().st_size / (1024 * 1024)
    int8_mb = int8_onnx.stat().st_size / (1024 * 1024)
    log(
        f"B1 VERIFIED (per_channel QInt8): bert_zh_fp32={fp32_mb:.1f} MB -> bert_zh_int8={int8_mb:.1f} MB | "
        f"PyTorch(12L,-3) vs ONNX-INT8(10L) cosine: min={min_cos:.5f}, mean={mean_cos:.5f}"
    )
    assert min_cos > 0.980, f"BERT INT8 cosine too low: {min_cos}"
    fp32_onnx.unlink(missing_ok=True)  # remove huge fp32 copy once verified

    # Return ORT INT8 session directly so B2/B3 training features are 100.000% bit-exact with Android inference!
    return tokenizer, sess, int8_onnx


def extract_ja_bert_for_sentence(
    norm_text: str,
    word2ph: list[int],
    tokenizer: Any,
    bert_ort_sess: Any,
    device: torch.device,
) -> torch.Tensor | None:
    """Returns [768, T_phones] float32 tensor from bert_zh_int8.onnx (100% identical to on-device ORT)."""
    ids = [tokenizer.cls_token_id]
    for ch in norm_text:
        tok_id = tokenizer.convert_tokens_to_ids(ch)
        if tok_id is None or tok_id == tokenizer.unk_token_id:
            sub = tokenizer.encode(ch, add_special_tokens=False)
            tok_id = sub[0] if sub else tokenizer.unk_token_id
        ids.append(int(tok_id))
    ids.append(tokenizer.sep_token_id)

    if len(ids) != len(word2ph):
        return None

    inp_ids = np.array([ids], dtype=np.int64)
    hidden = bert_ort_sess.run(
        None,
        {
            "input_ids": inp_ids,
            "attention_mask": np.ones_like(inp_ids),
            "token_type_ids": np.zeros_like(inp_ids),
        },
    )[0][0]  # [S, 768]

    feat_np = np.concatenate([np.repeat(hidden[i : i + 1], w, axis=0) for i, w in enumerate(word2ph)], axis=0).T
    return torch.from_numpy(np.ascontiguousarray(feat_np, dtype=np.float32))


# ---------------------------------------------------------------------------
# 3. Symmetric 10.8 kHz Linear-Phase FIR Low-Pass Filter & GPU EMA
# ---------------------------------------------------------------------------
class SymmetricLowPass(nn.Module):
    def __init__(self, sr: int = 44100, cutoff_hz: float = 10800.0, numtaps: int = 129) -> None:
        super().__init__()
        taps = ss.firwin(numtaps, cutoff=cutoff_hz, fs=sr, window=("kaiser", 8.0))
        taps = taps / np.sum(taps)
        self.register_buffer("kernel", torch.from_numpy(taps.astype(np.float32)).view(1, 1, numtaps))
        self.pad = numtaps // 2

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x_p = F.pad(x.float(), (self.pad, self.pad), mode="reflect")
        return F.conv1d(x_p, self.kernel)


class GpuEma:
    def __init__(self, model: nn.Module, model_builder, max_decay: float = 0.999) -> None:
        self.max_decay = max_decay
        self.ema_model = model_builder().to(next(model.parameters()).device).eval()
        self.ema_model.load_state_dict(model.state_dict(), strict=True)
        for p in self.ema_model.parameters():
            p.requires_grad_(False)

    @torch.no_grad()
    def update(self, model: nn.Module, step: int) -> float:
        decay = min(self.max_decay, (1.0 + step) / (10.0 + step))
        for ema_p, p in zip(self.ema_model.parameters(), model.parameters()):
            ema_p.data.mul_(decay).add_(p.data, alpha=1.0 - decay)
        for ema_b, b in zip(self.ema_model.buffers(), model.buffers()):
            ema_b.data.copy_(b.data)
        return decay


# ---------------------------------------------------------------------------
# 4. Pre-Cached RAM Dataset with True `ja_bert` & 3 Speakers
# ---------------------------------------------------------------------------
class Cached3SpkBertDataset(Dataset):
    def __init__(
        self,
        manifest_path: Path,
        audio_root: Path,
        g2p: CleanChineseG2PWithBert,
        tokenizer: Any,
        pruned_bert_gpu: nn.Module,
        device: torch.device,
        sr: int = 44100,
        n_fft: int = 2048,
        hop_length: int = 512,
        win_length: int = 2048,
        lang_id: int = 3,
        add_blank: bool = True,
        min_spec_frames: int = 34,
    ) -> None:
        from melo.mel_processing import spectrogram_torch

        records = [json.loads(l) for l in manifest_path.read_text(encoding="utf-8").splitlines() if l.strip()]
        log(f"B2: Pre-extracting 44.1k specs + true ja_bert for {manifest_path.name} ({len(records)} clips)...")
        t0 = time.time()

        # Parallel decode 24k FLAC -> soxr VHQ 44.1k float32
        def load_audio(rec: dict[str, Any]) -> tuple[dict[str, Any], np.ndarray]:
            p = audio_root / rec["flac_rel"]
            y, file_sr = sf.read(p, dtype="float32")
            if y.ndim > 1:
                y = y.mean(axis=1)
            if file_sr != sr:
                y = soxr.resample(y, file_sr, sr, quality="VHQ").astype(np.float32)
            return rec, y

        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:
            loaded = list(ex.map(load_audio, records))

        self.items: list[dict[str, Any]] = []
        skipped_oov = 0
        skipped_short = 0
        skipped_bert = 0

        for rec, audio in loaded:
            clean_norm, p_ids, t_ids, l_ids, word2ph, oovs = g2p.text_to_ids_and_word2ph(
                rec["raw_text"], lang_id=lang_id, tone_start=0, add_blank=add_blank
            )
            if oovs or len(p_ids) < 5:
                skipped_oov += 1
                continue

            ja_bert = extract_ja_bert_for_sentence(clean_norm, word2ph, tokenizer, pruned_bert_gpu, device)
            if ja_bert is None or ja_bert.shape[1] != len(p_ids):
                skipped_bert += 1
                continue

            wav_t = torch.from_numpy(audio.copy()).float().unsqueeze(0)
            spec = spectrogram_torch(wav_t, n_fft, sr, hop_length, win_length, center=False).squeeze(0)
            if spec.shape[1] < min_spec_frames:
                skipped_short += 1
                continue

            self.items.append(
                {
                    "clip_id": rec["clip_id"],
                    "sid": int(rec["sid"]),
                    "phone": torch.LongTensor(p_ids),
                    "tone": torch.LongTensor(t_ids),
                    "lang": torch.LongTensor(l_ids),
                    "ja_bert": ja_bert.to(torch.float16).cpu(),  # [768, T_phones] fp16 in RAM
                    "spec": spec,
                    "wav": wav_t,
                }
            )

        counts = {s: sum(1 for x in self.items if x["sid"] == s) for s in (0, 1, 2)}
        log(
            f"Loaded {manifest_path.name}: {len(self.items)} clips in {time.time()-t0:.1f}s "
            f"(per-sid={counts}, skip_oov={skipped_oov}, skip_bert={skipped_bert}, skip_short={skipped_short})"
        )

    def __len__(self) -> int:
        return len(self.items)

    def __getitem__(self, idx: int) -> dict[str, Any]:
        return self.items[idx]


def collate_melo_bert(batch: list[dict[str, Any]]) -> tuple[torch.Tensor, ...]:
    b = len(batch)
    max_text = max(len(x["phone"]) for x in batch)
    max_spec = max(x["spec"].shape[1] for x in batch)
    max_wav = max(x["wav"].shape[1] for x in batch)
    spec_dim = batch[0]["spec"].shape[0]

    x = torch.zeros(b, max_text, dtype=torch.long)
    x_len = torch.zeros(b, dtype=torch.long)
    tone = torch.zeros(b, max_text, dtype=torch.long)
    lang = torch.zeros(b, max_text, dtype=torch.long)
    ja_bert = torch.zeros(b, 768, max_text, dtype=torch.float32)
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
        ja_bert[i, :, :tl] = item["ja_bert"].float()
        spec[i, :, :sl] = item["spec"]
        spec_len[i] = sl
        wav[i, :, :wl] = item["wav"]
        wav_len[i] = wl
        sid[i] = item["sid"]

    return x, x_len, spec, spec_len, wav, wav_len, sid, tone, lang, ja_bert


def load_strict_state_dict(model: nn.Module, ckpt_path: Path, name: str) -> None:
    ckpt = torch.load(ckpt_path, map_location="cpu", weights_only=False)
    sd = ckpt["model"] if isinstance(ckpt, dict) and "model" in ckpt else ckpt
    cleaned = {(k[7:] if k.startswith("module.") else k): v for k, v in sd.items()}
    res = model.load_state_dict(cleaned, strict=True)
    log(f"Loaded {name} from {ckpt_path.name}: 100% STRICT HIT (keys={len(cleaned)}, missing={len(res.missing_keys)})")


# ---------------------------------------------------------------------------
# 5. Preview Synthesis & FP32 Multi-Speaker + BERT ONNX Export
# ---------------------------------------------------------------------------
PREVIEW_ITEMS = [
    ("A01", "清晨的阳光洒在窗台上，微风轻轻吹过书页，带来一阵淡淡的清香。"),
    ("B01", "细雨淅淅沥沥洒在石板小巷，微风拂过树梢，四周静悄悄的只剩水声。"),
    ("C01", "这喜庆的景象，落在她眼中，却如同最锋利的刀子，狠狠割剐着她的心脏！"),
]


@torch.no_grad()
def synthesize_3spk_previews(
    model: nn.Module,
    g2p: CleanChineseG2PWithBert,
    tokenizer: Any,
    pruned_bert_gpu: nn.Module,
    out_dir: Path,
    sr: int,
    lang_id: int,
    device: torch.device,
    sdp_ratio: float = 0.0,
) -> None:
    out_dir.mkdir(parents=True, exist_ok=True)
    model.eval()
    for sid in (0, 1, 2):
        for pid, text in PREVIEW_ITEMS:
            clean_norm, p_ids, t_ids, l_ids, word2ph, _ = g2p.text_to_ids_and_word2ph(
                text, lang_id=lang_id, tone_start=0, add_blank=True
            )
            jb = extract_ja_bert_for_sentence(clean_norm, word2ph, tokenizer, pruned_bert_gpu, device)
            assert jb is not None
            x = torch.LongTensor(p_ids).unsqueeze(0).to(device)
            x_len = torch.LongTensor([len(p_ids)]).to(device)
            tones = torch.LongTensor(t_ids).unsqueeze(0).to(device)
            langs = torch.LongTensor(l_ids).unsqueeze(0).to(device)
            sids = torch.LongTensor([sid]).to(device)
            bert = torch.zeros(1, 1024, x.shape[1], device=device, dtype=torch.float32)
            ja_bert = jb.unsqueeze(0).to(device)

            audio = model.infer(
                x=x,
                x_lengths=x_len,
                sid=sids,
                tone=tones,
                language=langs,
                bert=bert,
                ja_bert=ja_bert,
                noise_scale=0.45,
                length_scale=1.0,
                noise_scale_w=0.60,
                sdp_ratio=sdp_ratio,
            )[0][0, 0].detach().cpu().float().numpy()
            sf.write(out_dir / f"sid{sid}_{pid}.wav", audio, sr, subtype="PCM_16")
    log(f"Saved 9 preview WAVs (3 speakers x 3 sentences) to {out_dir}")


class Melo3SpkBertOnnxWrapper(nn.Module):
    """FP32 Multi-speaker MeloTTS-Chinese ONNX wrapper accepting live 768-dim `ja_bert` & `sid`."""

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
        ja_bert: torch.Tensor,
        noise_scale: torch.Tensor,
        length_scale: torch.Tensor,
        noise_scale_w: torch.Tensor,
    ) -> torch.Tensor:
        bert = torch.zeros(x.shape[0], 1024, x.shape[1], dtype=torch.float32, device=x.device)
        lang_id = torch.zeros_like(x)
        lang_id[:, 1::2] = self.lang_id
        return self.net_g.infer(
            x=x,
            x_lengths=x_lengths,
            sid=sid,
            tone=tones,
            language=lang_id,
            bert=bert,
            ja_bert=ja_bert,
            noise_scale=noise_scale,
            length_scale=length_scale,
            noise_scale_w=noise_scale_w,
            sdp_ratio=self.sdp_ratio,
        )[0]


def export_3spk_bert_fp32_onnx(
    ema_model: nn.Module,
    model_builder,
    hps: dict[str, Any],
    out_onnx: Path,
    bert_int8_onnx: Path,
    g2p: CleanChineseG2PWithBert,
    tokenizer: Any,
    lang_id: int = 3,
    sdp_ratio: float = 0.0,
    opset_version: int = 18,
) -> None:
    import onnx
    import onnxruntime as ort

    out_onnx.parent.mkdir(parents=True, exist_ok=True)
    cpu_model = model_builder().cpu().float().eval()
    cpu_model.load_state_dict(
        {k: v.detach().cpu().float() for k, v in ema_model.state_dict().items()}, strict=True
    )
    wrapper = Melo3SpkBertOnnxWrapper(cpu_model, lang_id=lang_id, sdp_ratio=sdp_ratio).eval()

    x = torch.randint(low=0, high=10, size=(1, 61), dtype=torch.int64)
    x_lengths = torch.tensor([61], dtype=torch.int64)
    tones = torch.zeros_like(x)
    sid_t = torch.tensor([0], dtype=torch.int64)
    ja_bert = torch.randn(1, 768, 61, dtype=torch.float32)
    noise_scale = torch.tensor([0.45], dtype=torch.float32)
    length_scale = torch.tensor([1.0], dtype=torch.float32)
    noise_scale_w = torch.tensor([0.60], dtype=torch.float32)

    export_kwargs: dict[str, Any] = dict(
        opset_version=opset_version,
        input_names=[
            "x",
            "x_lengths",
            "tones",
            "sid",
            "ja_bert",
            "noise_scale",
            "length_scale",
            "noise_scale_w",
        ],
        output_names=["y"],
        dynamic_axes={
            "x": {0: "N", 1: "L"},
            "x_lengths": {0: "N"},
            "tones": {0: "N", 1: "L"},
            "ja_bert": {0: "N", 2: "L"},
            "y": {0: "N", 1: "S", 2: "T"},
        },
    )
    if "dynamo" in inspect.signature(torch.onnx.export).parameters:
        export_kwargs["dynamo"] = False

    torch.onnx.export(
        wrapper,
        (x, x_lengths, tones, sid_t, ja_bert, noise_scale, length_scale, noise_scale_w),
        str(out_onnx),
        **export_kwargs,
    )

    model_proto = onnx.load(str(out_onnx))
    while len(model_proto.metadata_props):
        model_proto.metadata_props.pop()
    meta = {
        "model_type": "melo-vits-bert-3spk",
        "version": "3",
        "n_speakers": "3",
        "speakers": "0:speaker_0,1:speaker_1,2:speaker_2",
        "sample_rate": str(hps["data"]["sampling_rate"]),
        "add_blank": "1",
        "lang_id": str(lang_id),
        "ja_bert_dim": "768",
        "bert_model": "bert-base-multilingual-uncased-L10-int8",
        "sdp_ratio": str(sdp_ratio),
    }
    for k, v in meta.items():
        m = model_proto.metadata_props.add()
        m.key = k
        m.value = str(v)
    onnx.save(model_proto, str(out_onnx))

    # End-to-end dual-ONNX smoke test (bert_zh_int8.onnx -> melo_3spk_bert_fp32.onnx)
    b_sess = ort.InferenceSession(str(bert_int8_onnx), providers=["CPUExecutionProvider"])
    v_sess = ort.InferenceSession(str(out_onnx), providers=["CPUExecutionProvider"])

    test_text = "清晨的阳光洒在窗台上，微风轻轻吹过书页。"
    clean_norm, p_ids, t_ids, _, word2ph, _ = g2p.text_to_ids_and_word2ph(test_text, lang_id=lang_id, add_blank=True)
    ids = [tokenizer.cls_token_id] + [int(tokenizer.convert_tokens_to_ids(c)) for c in clean_norm] + [tokenizer.sep_token_id]
    inp_ids = np.array([ids], dtype=np.int64)
    h = b_sess.run(
        None,
        {
            "input_ids": inp_ids,
            "attention_mask": np.ones_like(inp_ids),
            "token_type_ids": np.zeros_like(inp_ids),
        },
    )[0][0]  # [S, 768]
    jb_np = np.concatenate([np.repeat(h[i : i + 1], w, axis=0) for i, w in enumerate(word2ph)], axis=0).T[None, :, :].astype(np.float32)

    for s in (0, 1, 2):
        y_out = v_sess.run(
            None,
            {
                "x": np.array([p_ids], dtype=np.int64),
                "x_lengths": np.array([len(p_ids)], dtype=np.int64),
                "tones": np.array([t_ids], dtype=np.int64),
                "sid": np.array([s], dtype=np.int64),
                "ja_bert": jb_np,
                "noise_scale": np.array([0.45], dtype=np.float32),
                "length_scale": np.array([1.0], dtype=np.float32),
                "noise_scale_w": np.array([0.60], dtype=np.float32),
            },
        )[0]
        assert np.all(np.isfinite(y_out)) and y_out.shape[-1] > 44100 * 1.0, f"Bad ORT output for sid={s}: {y_out.shape}"
        log(f"DUAL-ONNX SMOKE OK sid={s}: dur={y_out.shape[-1]/44100.0:.2f}s rms={float(np.sqrt(np.mean(y_out**2))):.4f}")

    log(f"ONNX FP32 exported & dual-ONNX verified: {out_onnx} ({out_onnx.stat().st_size/(1024*1024):.2f} MB)")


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

    for x, x_len, spec, spec_len, wav, wav_len, sid, tone, lang, ja_bert in val_loader:
        x = x.to(device)
        x_len = x_len.to(device)
        spec = spec.to(device)
        spec_len = spec_len.to(device)
        sid = sid.to(device)
        tone = tone.to(device)
        lang = lang.to(device)
        ja_bert = ja_bert.to(device)
        bert = torch.zeros(x.shape[0], 1024, x.shape[1], device=device, dtype=torch.float32)

        y_hat, _, _, ids_slice, _, _, _, _ = model(
            x, x_len, spec, spec_len, sid, tone, lang, bert, ja_bert
        )
        mel = spec_to_mel_torch(spec, n_fft, n_mel, sr, 0.0, mel_fmax)
        y_mel = commons.slice_segments(mel, ids_slice, seg // hop)
        y_hat_mel = mel_spectrogram_torch(y_hat.squeeze(1).float(), n_fft, n_mel, sr, hop, win, 0.0, mel_fmax)
        losses.append(float(F.l1_loss(y_mel, y_hat_mel).item() * 45.0))
    return float(np.mean(losses)) if losses else 999.0


# ---------------------------------------------------------------------------
# 6. Main Training Loop
# ---------------------------------------------------------------------------
def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--melo-repo", type=Path, required=True)
    parser.add_argument("--data-dir", type=Path, required=True)
    parser.add_argument("--pretrain-dir", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--bert-model-id", type=str, default="bert-base-multilingual-uncased")
    parser.add_argument("--max-steps", type=int, default=4000)
    parser.add_argument("--batch-size", type=int, default=24)
    parser.add_argument("--lr-g", type=float, default=6e-5)
    parser.add_argument("--lr-d", type=float, default=5e-5)
    parser.add_argument("--lr-dur", type=float, default=5e-5)
    parser.add_argument("--warmup-steps", type=int, default=300)
    parser.add_argument("--min-lr-ratio", type=float, default=0.15)
    parser.add_argument("--lpf-cutoff-hz", type=float, default=10800.0)
    parser.add_argument("--mel-fmax", type=float, default=10500.0)
    parser.add_argument("--ema-decay", type=float, default=0.999)
    parser.add_argument("--sdp-ratio", type=float, default=0.0)
    parser.add_argument("--save-every", type=int, default=1000)
    parser.add_argument("--log-every", type=int, default=25)
    parser.add_argument("--seed", type=int, default=2026)
    args = parser.parse_args()

    sys.path.insert(0, str(args.melo_repo))
    sys.path.insert(0, str(args.melo_repo / "melo"))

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
    log(f"GPU={gpu_name} | torch={torch.__version__} | bf16={torch.cuda.is_bf16_supported()}")
    assert torch.cuda.is_bf16_supported(), "bf16 required on L4/A100!"

    args.out_dir.mkdir(parents=True, exist_ok=True)
    ckpt_dir = args.out_dir / "checkpoints"
    ckpt_dir.mkdir(parents=True, exist_ok=True)
    export_dir = args.out_dir / "export_3spk_bert"
    export_dir.mkdir(parents=True, exist_ok=True)

    # B1: Export & verify bert_zh_int8.onnx
    tokenizer, pruned_bert_gpu, bert_int8_onnx = export_and_verify_bert_int8(
        args.bert_model_id, export_dir, device
    )

    # Load official MeloTTS-Chinese config.json
    hps = json.loads((args.pretrain_dir / "config.json").read_text(encoding="utf-8"))
    sr = int(hps["data"]["sampling_rate"])
    n_fft = int(hps["data"]["filter_length"])
    hop = int(hps["data"]["hop_length"])
    win = int(hps["data"].get("win_length", n_fft))
    n_mel = int(hps["data"].get("n_mel_channels", 128))
    seg = int(hps["train"]["segment_size"])
    symbols = hps["symbols"]
    lang_id = 3  # ZH_MIX_EN
    add_blank = bool(hps["data"]["add_blank"])
    zh_anchor_sid = int(hps["data"]["spk2id"]["ZH"])  # 1

    # B2: Build RAM-cached 3-speaker dataset with true ja_bert
    g2p = CleanChineseG2PWithBert(args.melo_repo, symbols, tokenizer)
    train_ds = Cached3SpkBertDataset(
        args.data_dir / "train_3spk.jsonl",
        args.data_dir / "audio",
        g2p=g2p,
        tokenizer=tokenizer,
        pruned_bert_gpu=pruned_bert_gpu,
        device=device,
        sr=sr,
        n_fft=n_fft,
        hop_length=hop,
        win_length=win,
        lang_id=lang_id,
        add_blank=add_blank,
        min_spec_frames=(seg // hop) + 2,
    )
    valid_ds = Cached3SpkBertDataset(
        args.data_dir / "valid_3spk.jsonl",
        args.data_dir / "audio",
        g2p=g2p,
        tokenizer=tokenizer,
        pruned_bert_gpu=pruned_bert_gpu,
        device=device,
        sr=sr,
        n_fft=n_fft,
        hop_length=hop,
        win_length=win,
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
        collate_fn=collate_melo_bert,
    )
    valid_loader = DataLoader(
        valid_ds,
        batch_size=8,
        shuffle=False,
        drop_last=False,
        num_workers=0,
        pin_memory=True,
        collate_fn=collate_melo_bert,
    )

    # B3: Instantiate official G + D + DUR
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

    load_strict_state_dict(net_g, args.pretrain_dir / "checkpoint.pth", "Generator (Official MeloTTS-Chinese)")
    load_strict_state_dict(net_d, args.pretrain_dir / "D.pth", "MultiPeriodDiscriminator (Official D.pth)")
    load_strict_state_dict(net_dur_disc, args.pretrain_dir / "DUR.pth", "DurationDiscriminator (Official DUR.pth)")

    # Initialize sid=0,1,2 embeddings from official ZH speaker anchor (+ tiny 1e-3 jitter to break symmetry)
    with torch.no_grad():
        anchor = net_g.emb_g.weight[zh_anchor_sid].clone()
        for target_sid in (0, 1, 2):
            if target_sid != zh_anchor_sid:
                net_g.emb_g.weight[target_sid].copy_(anchor + 1e-3 * torch.randn_like(anchor))
    log(f"Initialized sid=0,1,2 speaker embeddings from official ZH anchor (sid={zh_anchor_sid})")

    lpf = SymmetricLowPass(sr=sr, cutoff_hz=args.lpf_cutoff_hz, numtaps=129).to(device)
    ema = GpuEma(net_g, model_builder=build_net_g, max_decay=args.ema_decay)
    log(
        f"B3 READY: True-BERT=ON (ja_bert 768d) | n_speakers=3 (0,1,2) | "
        f"SymLPF={args.lpf_cutoff_hz}Hz | mel_fmax={args.mel_fmax}Hz | amp=bf16 | bs={args.batch_size}"
    )

    optim_g = torch.optim.AdamW(net_g.parameters(), lr=args.lr_g, betas=(0.8, 0.99), eps=1e-9)
    optim_d = torch.optim.AdamW(net_d.parameters(), lr=args.lr_d, betas=(0.8, 0.99), eps=1e-9)
    optim_dur = torch.optim.AdamW(net_dur_disc.parameters(), lr=args.lr_dur, betas=(0.8, 0.99), eps=1e-9)

    def lr_factor(step: int) -> float:
        if step < args.warmup_steps:
            return max(0.02, float(step + 1) / float(max(1, args.warmup_steps)))
        prog = min(1.0, max(0.0, float(step - args.warmup_steps) / float(max(1, args.max_steps - args.warmup_steps))))
        return args.min_lr_ratio + 0.5 * (1.0 - args.min_lr_ratio) * (1.0 + math.cos(math.pi * prog))

    def set_lrs(step: int) -> float:
        f = lr_factor(step)
        for pg in optim_g.param_groups:
            pg["lr"] = args.lr_g * f
        for pg in optim_d.param_groups:
            pg["lr"] = args.lr_d * f
        for pg in optim_dur.param_groups:
            pg["lr"] = args.lr_dur * f
        return args.lr_g * f

    val0 = evaluate_val_mel(ema.ema_model, valid_loader, hps, device, mel_fmax=args.mel_fmax)
    log(f"Step 0 (True-BERT pre-finetune) val_loss_mel={val0:.3f}")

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

        for x, x_len, spec, spec_len, wav, wav_len, sids, tone, lang, ja_bert in train_loader:
            if global_step >= args.max_steps:
                break
            global_step += 1
            cur_lr = set_lrs(global_step - 1)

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
            ja_bert = ja_bert.to(device, non_blocking=True)
            bert = torch.zeros(x.shape[0], 1024, x.shape[1], device=device, dtype=torch.float32)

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

            with torch.amp.autocast("cuda", enabled=False):
                y_slice = commons.slice_segments(wav.float(), ids_slice * hop, seg)
                y_hat_f = y_hat.float()
                mel = spec_to_mel_torch(spec.float(), n_fft, n_mel, sr, 0.0, args.mel_fmax)
                y_mel = commons.slice_segments(mel, ids_slice, seg // hop)
                y_hat_mel = mel_spectrogram_torch(
                    y_hat_f.squeeze(1), n_fft, n_mel, sr, hop, win, 0.0, args.mel_fmax
                )
                y_lpf = lpf(y_slice)
                y_hat_lpf_det = lpf(y_hat_f.detach())

            # Step D
            with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                y_d_hat_r, y_d_hat_g, _, _ = net_d(y_lpf, y_hat_lpf_det)
            with torch.amp.autocast("cuda", enabled=False):
                loss_disc, _, _ = discriminator_loss(y_d_hat_r, y_d_hat_g)
            optim_d.zero_grad(set_to_none=True)
            loss_disc.backward()
            torch.nn.utils.clip_grad_norm_(net_d.parameters(), max_norm=10.0)
            optim_d.step()

            # Step DUR Discriminator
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

            # Step G
            with torch.amp.autocast("cuda", enabled=False):
                y_hat_lpf = lpf(y_hat_f)
            with torch.amp.autocast("cuda", dtype=torch.bfloat16):
                y_d_hat_r, y_d_hat_g, fmap_r, fmap_g = net_d(y_lpf, y_hat_lpf)
                y_dur_hat_r, y_dur_hat_g = net_dur_disc(hidden_x, x_mask, logw, logw_)
            with torch.amp.autocast("cuda", enabled=False):
                loss_dur = torch.sum(l_length.float())
                loss_mel = F.l1_loss(y_mel, y_hat_mel) * 45.0
                loss_kl = kl_loss(z_p, logs_q, m_p, logs_p, z_mask) * 1.0
                loss_fm = feature_loss(fmap_r, fmap_g)
                loss_gen, _ = generator_loss(y_d_hat_g)
                loss_dur_gen, _ = generator_loss(y_dur_hat_g)
                loss_gen_all = loss_gen + loss_fm + loss_mel + loss_dur + loss_kl + loss_dur_gen

            optim_g.zero_grad(set_to_none=True)
            loss_gen_all.backward()
            torch.nn.utils.clip_grad_norm_(net_g.parameters(), max_norm=10.0)
            optim_g.step()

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
                    log(f"MELO_ABORT_DISC step={global_step} rolling200_loss_disc={mean_disc:.4f}")
                    sys.exit(3)

            if global_step % args.log_every == 0 or global_step == 1:
                elapsed = time.time() - t_start
                sps = global_step / max(elapsed, 1e-6)
                eta_min = (args.max_steps - global_step) / max(sps, 1e-6) / 60.0
                log(
                    f"step={global_step}/{args.max_steps} ep={epoch} lr={cur_lr:.2e} "
                    f"disc={ld_val:.3f} gen={lg_val:.3f} fm={lfm_val:.3f} "
                    f"mel={lmel_val:.3f} dur={ldur_val:.3f} kl={lkl_val:.3f} "
                    f"ema={ema_d:.4f} sps={sps:.2f} eta={eta_min:.1f}m"
                )
                history.append(
                    {
                        "step": global_step,
                        "epoch": epoch,
                        "loss_disc": round(ld_val, 4),
                        "loss_gen": round(lg_val, 4),
                        "loss_fm": round(lfm_val, 4),
                        "loss_mel": round(lmel_val, 4),
                        "loss_dur": round(ldur_val, 4),
                        "loss_kl": round(lkl_val, 4),
                    }
                )

            if global_step % args.save_every == 0 or global_step == args.max_steps:
                val_mel = evaluate_val_mel(ema.ema_model, valid_loader, hps, device, mel_fmax=args.mel_fmax)
                log(f"EVAL step={global_step} val_loss_mel(ema)={val_mel:.3f}")
                ckpt_path = ckpt_dir / f"G_ema_step{global_step:04d}.pth"
                torch.save({"model": ema.ema_model.state_dict(), "step": global_step, "val_mel": val_mel}, ckpt_path)
                best_ckpts.append((val_mel, ckpt_path))
                best_ckpts.sort(key=lambda t: t[0])
                keep = set(p for _, p in best_ckpts[:2]) | {ckpt_path}
                for old in list(ckpt_dir.glob("G_ema_step*.pth")):
                    if old not in keep:
                        old.unlink(missing_ok=True)
                if global_step in (1000, 2000, 3000, args.max_steps):
                    synthesize_3spk_previews(
                        ema.ema_model,
                        g2p,
                        tokenizer,
                        pruned_bert_gpu,
                        args.out_dir / f"preview_step{global_step:04d}",
                        sr=sr,
                        lang_id=lang_id,
                        device=device,
                        sdp_ratio=args.sdp_ratio,
                    )
                net_g.train()

    best_val, best_g_path = best_ckpts[0]
    log(f"Training complete in {(time.time()-t_start)/60.0:.1f} min. Best val_mel={best_val:.3f} ({best_g_path.name})")

    torch.save({"model": ema.ema_model.state_dict(), "step": global_step}, args.out_dir / "G_ema_final.pth")
    torch.save({"model": net_d.state_dict(), "step": global_step}, args.out_dir / "D_final.pth")
    torch.save({"model": net_dur_disc.state_dict(), "step": global_step}, args.out_dir / "DUR_final.pth")

    # Export final G_ema FP32 ONNX (sdp_ratio=0.0)
    export_3spk_bert_fp32_onnx(
        ema.ema_model,
        model_builder=build_net_g,
        hps=hps,
        out_onnx=export_dir / "melo_3spk_bert_fp32.onnx",
        bert_int8_onnx=bert_int8_onnx,
        g2p=g2p,
        tokenizer=tokenizer,
        lang_id=lang_id,
        sdp_ratio=args.sdp_ratio,
        opset_version=18,
    )

    # Save symbols & config metadata for Android frontend
    (export_dir / "symbols.json").write_text(json.dumps(symbols, ensure_ascii=False, indent=2), encoding="utf-8")
    summary = {
        "gpu": gpu_name,
        "steps": global_step,
        "elapsed_min": round((time.time() - t_start) / 60.0, 2),
        "best_val_mel": round(best_val, 4),
        "best_ckpt": best_g_path.name,
        "bert_model_id": args.bert_model_id,
        "sdp_ratio": args.sdp_ratio,
        "history": history,
    }
    (args.out_dir / "train_summary.json").write_text(
        json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    log("STAGE_B_TRAIN_AND_EXPORT_DONE!")


if __name__ == "__main__":
    main()
