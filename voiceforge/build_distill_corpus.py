#!/usr/bin/env python3
"""Build a phonetically/character-balanced Chinese sentence pool from a local novel."""

from __future__ import annotations

import argparse
import heapq
import json
import re
import sys
from collections import Counter
from pathlib import Path
from typing import List, Set

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE / "colab_pipeline"))

from text_utils import count_cjk_chars, has_disallowed_latin  # noqa: E402

try:
    import zhconv  # type: ignore
except ImportError:  # pragma: no cover
    zhconv = None

_SPLIT_RE = re.compile(r"(?<=[。！？!?；;\n])")
_CHAPTER_RE = re.compile(
    r"^(第[零一二三四五六七八九十百千万两\d]+[章节卷回幕部篇]|楔子|序章|尾声|番外|内容简介|作者的话|PS|ps)"
)
_DIGIT_RE = re.compile(r"\d")
_BRACKET_RE = re.compile(r"[()\[\]{}（）【】《》<>「」『』]")
_URL_RE = re.compile(r"(http|https|www\.|\.com|\.cn|\.net)", re.IGNORECASE)
_ALLOWED_CHAR_RE = re.compile(r"^[\u4e00-\u9fff，。！？、：,.!?]+$")
_MULTI_PUNCT_RE = re.compile(r"[，,]{2,}|[。\.]{2,}")

_PUNCT_MAP = str.maketrans(
    {
        ";": "，",
        "；": "，",
        ",": "，",
        ".": "。",
        "!": "！",
        "?": "？",
        ":": "：",
        "…": "。",
        "—": "，",
        "、": "，",
    }
)


def clean_candidate_sentence(raw: str) -> str:
    """Normalize and strictly filter a candidate sentence to clean CJK narration."""
    s = raw.strip().strip("“”\"'‘’　 \t\r\n")
    if not s:
        return ""
    if _CHAPTER_RE.match(s) or _URL_RE.search(s) or _DIGIT_RE.search(s) or _BRACKET_RE.search(s):
        return ""
    if has_disallowed_latin(s):
        return ""

    if zhconv is not None:
        s = zhconv.convert(s, "zh-cn")

    # Strip quotes and whitespace inside sentence
    s = re.sub(r"[“”\"'‘’\s]+", "", s)
    s = s.translate(_PUNCT_MAP)
    s = _MULTI_PUNCT_RE.sub("，", s)
    s = s.lstrip("，。！？：,.!?:")
    if not s:
        return ""
    if s[-1] not in "。！？":
        s = s.rstrip("，：") + "。"
    if not _ALLOWED_CHAR_RE.match(s):
        return ""

    n_cjk = count_cjk_chars(s)
    if n_cjk < 14 or n_cjk > 30:
        return ""
    # Avoid degenerate repeated characters like 哈哈哈... or 啊啊啊...
    if len(set(ch for ch in s if "\u4e00" <= ch <= "\u9fff")) < max(8, n_cjk // 2):
        return ""
    return s


def _load_excluded_texts(exclude_tar: str) -> Set[str]:
    import tarfile

    excluded: Set[str] = set()
    if not exclude_tar:
        return excluded
    p = Path(exclude_tar)
    if not p.is_file():
        return excluded
    with tarfile.open(p, "r:gz") as tf:
        for name in ("stage3/train_manifest.jsonl", "stage3/valid_manifest.jsonl"):
            try:
                member = tf.getmember(name)
            except KeyError:
                continue
            src = tf.extractfile(member)
            if src is None:
                continue
            for line in src.read().decode("utf-8", errors="ignore").splitlines():
                if not line.strip():
                    continue
                item = json.loads(line)
                for k in ("raw_text", "norm_text"):
                    val = item.get(k)
                    if val:
                        excluded.add(val)
    return excluded


def extract_balanced_sentences(
    novel_path: Path,
    target_count: int = 6000,
    encoding: str = "gb18030",
    slice_start: float = 0.0,
    slice_end: float = 1.0,
    excluded: Set[str] | None = None,
    prefer_common: bool = False,
) -> tuple[List[str], int]:
    """Extract candidate sentences and select coverage/commonness-balanced sentences."""
    raw_text = novel_path.read_text(encoding=encoding, errors="ignore")
    lines = raw_text.splitlines()
    n_lines = len(lines)
    i_start = max(0, min(n_lines, int(round(n_lines * slice_start))))
    i_end = max(i_start, min(n_lines, int(round(n_lines * slice_end))))
    lines = lines[i_start:i_end]

    excl = excluded or set()
    seen: Set[str] = set()
    pool_tagged: List[tuple[str, str]] = []  # (sentence, "mid" | "end")
    half_idx = len(lines) // 2
    for idx_line, line in enumerate(lines):
        line = line.strip()
        if not line:
            continue
        sec_tag = "mid" if idx_line < half_idx else "end"
        for frag in _SPLIT_RE.split(line):
            cleaned = clean_candidate_sentence(frag)
            if cleaned and cleaned not in seen and cleaned not in excl:
                seen.add(cleaned)
                pool_tagged.append((cleaned, sec_tag))

    if prefer_common:
        char_df: Counter[str] = Counter()
        for s, _ in pool_tagged:
            char_df.update({ch for ch in s if "\u4e00" <= ch <= "\u9fff"})
        filtered_tagged: List[tuple[str, str]] = []
        for s, tag in pool_tagged:
            chars = [ch for ch in s if "\u4e00" <= ch <= "\u9fff"]
            if all(char_df[ch] >= 12 for ch in chars):
                filtered_tagged.append((s, tag))
        if len(filtered_tagged) >= target_count:
            pool_tagged = filtered_tagged

    pool = [s for s, _ in pool_tagged]
    if len(pool) <= target_count:
        all_chars = {ch for s in pool for ch in s if "\u4e00" <= ch <= "\u9fff"}
        return pool, len(all_chars)

    def _select_from_subpool(sub_pool: List[str], quota: int) -> List[str]:
        if len(sub_pool) <= quota:
            return list(sub_pool)
        sent_chars: List[Set[str]] = []
        doc_freq: Counter[str] = Counter()
        for s in sub_pool:
            cs = {ch for ch in s if "\u4e00" <= ch <= "\u9fff"}
            sent_chars.append(cs)
            doc_freq.update(cs)

        if prefer_common:
            # Moderate diversity while rewarding common characters that ASR recognizes cleanly
            char_weight = {ch: 1.0 + 1.0 / (max(doc_freq[ch], 1) ** 0.25) for ch in doc_freq}
        else:
            char_weight = {ch: 1.0 + 3.0 / (doc_freq[ch] ** 0.5) for ch in doc_freq}

        covered: Set[str] = set()
        sel: List[str] = []
        used = [False] * len(sub_pool)
        heap: list[tuple[float, int, int]] = []
        for i, cs in enumerate(sent_chars):
            score = sum(char_weight[ch] for ch in cs)
            len_penalty = abs(len(sub_pool[i]) - 21)
            heapq.heappush(heap, (-score, len_penalty, i))

        while len(sel) < quota and heap:
            neg_score, len_pen, idx = heapq.heappop(heap)
            if used[idx]:
                continue
            uncovered = sent_chars[idx] - covered
            new_score = sum(char_weight[ch] for ch in uncovered)
            if heap and new_score < -neg_score - 1e-9:
                heapq.heappush(heap, (-new_score, len_pen, idx))
                continue

            used[idx] = True
            sel.append(sub_pool[idx])
            covered.update(sent_chars[idx])

            if len(covered) == len(doc_freq):
                rem_needed = quota - len(sel)
                if rem_needed > 0:
                    rem_indices = [i for i, u in enumerate(used) if not u]
                    step = max(1, len(rem_indices) // rem_needed)
                    for i in rem_indices[::step]:
                        if len(sel) >= quota:
                            break
                        sel.append(sub_pool[i])
                        used[i] = True
                break
        return sel[:quota]

    if slice_start > 0.0 or slice_end < 1.0:
        mid_pool = [s for s, t in pool_tagged if t == "mid"]
        end_pool = [s for s, t in pool_tagged if t == "end"]
        q_mid = target_count // 2
        q_end = target_count - q_mid
        sel_mid = _select_from_subpool(mid_pool, q_mid)
        sel_end = _select_from_subpool(end_pool, q_end)
        # Interleave mid and end evenly
        selected: List[str] = []
        for i in range(max(len(sel_mid), len(sel_end))):
            if i < len(sel_mid):
                selected.append(sel_mid[i])
            if i < len(sel_end):
                selected.append(sel_end[i])
        selected = selected[:target_count]
    else:
        selected = _select_from_subpool(pool, target_count)

    final_chars = {ch for s in selected for ch in s if "\u4e00" <= ch <= "\u9fff"}
    return selected[:target_count], len(final_chars)


def main() -> None:
    from voiceforge.paths import get_manifests_dir

    parser = argparse.ArgumentParser()
    parser.add_argument("--input", required=True, help="源文本文件路径（UTF-8 或 GB18030）")
    parser.add_argument("--output", default=str(get_manifests_dir() / "distill_candidates.json"))
    parser.add_argument("--count", type=int, default=6000)
    parser.add_argument("--encoding", default="gb18030")
    parser.add_argument("--slice-range", default="0.0:1.0")
    parser.add_argument("--exclude-tar", default="")
    parser.add_argument("--prefer-common", action="store_true")
    args = parser.parse_args()

    s_a, s_b = [float(x) for x in args.slice_range.split(":", 1)]
    excluded = _load_excluded_texts(args.exclude_tar)
    novel_path = Path(args.input)
    out_path = Path(args.output)
    sentences, unique_chars = extract_balanced_sentences(
        novel_path=novel_path,
        target_count=args.count,
        encoding=args.encoding,
        slice_start=s_a,
        slice_end=s_b,
        excluded=excluded,
        prefer_common=bool(args.prefer_common),
    )
    payload = {
        "source": novel_path.name,
        "slice_range": args.slice_range,
        "count": len(sentences),
        "unique_cjk_chars": unique_chars,
        "sentences": sentences,
    }
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"Wrote {len(sentences)} sentences ({unique_chars} unique CJK chars) -> {out_path}")


if __name__ == "__main__":
    main()
