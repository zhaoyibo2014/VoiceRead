"""Text normalization, Baker-zh pinyin tokenization, and CER utilities."""

from __future__ import annotations

import re
from pathlib import Path
from typing import Dict, List, Tuple

try:
    import zhconv
except ImportError:  # pragma: no cover - optional in minimal local env
    zhconv = None

_PUNCT_REPLACEMENTS = [
    ("，", ","),
    ("。", "."),
    ("！", "!"),
    ("？", "?"),
    ("“", '"'),
    ("”", '"'),
    ("‘", "'"),
    ("’", "'"),
    ("：", ":"),
    ("；", ","),
    ("、", ","),
    ("…", "."),
    ("—", ","),
    ("－", "-"),
    ("（", "("),
    ("）", ")"),
    ("【", " "),
    ("】", " "),
    ("《", " "),
    ("》", " "),
]

_CN_DIGITS = "零一二三四五六七八九"
_CN_UNITS = ["", "十", "百", "千"]
_CJK_ONLY_RE = re.compile(r"[^\u4e00-\u9fff0-9A-Za-z]")
_LATIN_RE = re.compile(r"[A-Za-z]")
_CJK_RE = re.compile(r"[\u4e00-\u9fff]")
_WS_RE = re.compile(r"\s+")
_PERCENT_RE = re.compile(r"(\d+(?:\.\d+)?)\s*%")
_YEAR_RE = re.compile(r"(?<!\d)(\d{4})年")
_DEC_RE = re.compile(r"(?<!\d)(\d+)\.(\d+)(?!\d)")
_INT_RE = re.compile(r"(?<!\d)(\d+)(?!\d)")

_BAKER_PHRASES_DICT = {
    "行长": [["hang2"], ["zhang3"]],
    "银行行长": [["yin2"], ["hang2"], ["hang2"], ["zhang3"]],
}


def _digits_char_read(s: str) -> str:
    return "".join(_CN_DIGITS[int(ch)] for ch in s if ch.isdigit())


def _int_to_chinese(num_str: str) -> str:
    if not num_str:
        return ""
    if len(num_str) > 8:
        return _digits_char_read(num_str)
    n = int(num_str)
    if n == 0:
        return "零"

    def _under_10000(val: int) -> str:
        if val == 0:
            return ""
        s = ""
        digits = [int(c) for c in str(val)]
        k = len(digits)
        zero_pending = False
        for i, d in enumerate(digits):
            pos = k - 1 - i
            if d == 0:
                if s:
                    zero_pending = True
            else:
                if zero_pending:
                    s += "零"
                    zero_pending = False
                if not (d == 1 and pos == 1 and k == 2):
                    s += _CN_DIGITS[d]
                s += _CN_UNITS[pos]
        return s

    if n < 10000:
        return _under_10000(n)
    wan = n // 10000
    rem = n % 10000
    res = _under_10000(wan) + "万"
    if rem == 0:
        return res
    if rem < 1000:
        res += "零"
    return res + _under_10000(rem)


def _num_to_chinese(num_str: str) -> str:
    if "." in num_str:
        int_part, dec_part = num_str.split(".", 1)
        return f"{_int_to_chinese(int_part)}点{_digits_char_read(dec_part)}"
    return _int_to_chinese(num_str)


def normalize_cn_text(text: str) -> str:
    """Convert text to Simplified Chinese, read numbers out loud, and normalize Baker punctuation."""
    s = (text or "").strip()
    if not s:
        return ""
    if zhconv is not None:
        s = zhconv.convert(s, "zh-cn")

    # Strip SenseVoice tags like <|zh|><|Speech|> if ever passed raw.
    s = re.sub(r"<\|[^|]+\|>", "", s)
    s = _PERCENT_RE.sub(lambda m: f"百分之{_num_to_chinese(m.group(1))}", s)
    s = _YEAR_RE.sub(lambda m: f"{_digits_char_read(m.group(1))}年", s)
    s = _DEC_RE.sub(lambda m: _num_to_chinese(f"{m.group(1)}.{m.group(2)}"), s)
    s = _INT_RE.sub(lambda m: _int_to_chinese(m.group(1)), s)

    for src, dst in _PUNCT_REPLACEMENTS:
        s = s.replace(src, dst)

    # Keep only CJK, ASCII letters/digits, Baker punctuation, and spaces.
    s = re.sub(r"[^0-9A-Za-z\u4e00-\u9fff,.!?:\"'\s]", " ", s)
    s = _WS_RE.sub(" ", s).strip()
    # Clean spaces around punctuation for cleaner jieba segmentation.
    s = re.sub(r"\s*([,.!?:\"'])\s*", r"\1", s)
    return s.strip()


def has_disallowed_latin(text: str) -> bool:
    return bool(_LATIN_RE.search(text or ""))


def count_cjk_chars(text: str) -> int:
    return len(_CJK_RE.findall(text or ""))


def strip_for_cer(text: str) -> str:
    s = normalize_cn_text(text)
    return _CJK_ONLY_RE.sub("", s).lower()


def char_edit_distance(a: str, b: str) -> int:
    if a == b:
        return 0
    if not a:
        return len(b)
    if not b:
        return len(a)
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, start=1):
        curr = [i]
        for j, cb in enumerate(b, start=1):
            cost = 0 if ca == cb else 1
            curr.append(min(curr[-1] + 1, prev[j] + 1, prev[j - 1] + cost))
        prev = curr
    return prev[-1]


def compute_cer(ref_text: str, hyp_text: str) -> float:
    ref = strip_for_cer(ref_text)
    hyp = strip_for_cer(hyp_text)
    if not ref and not hyp:
        return 0.0
    if not ref:
        return 1.0
    return char_edit_distance(ref, hyp) / len(ref)


def load_tokens_txt(tokens_path: str | Path) -> Dict[str, int]:
    """Load Baker tokens.txt exactly matching icefall/egs/baker_zh/TTS/matcha/tokenizer.py."""
    token2id: Dict[str, int] = {}
    with open(tokens_path, "r", encoding="utf-8") as f:
        for line in f:
            info = line.rstrip().split()
            if not info:
                continue
            if len(info) == 1:
                token = " "
                idx = int(info[0])
            else:
                token, idx = info[0], int(info[1])
            token2id[token] = idx
    return token2id


def split_text_for_baker(text: str) -> List[str]:
    """Segment Chinese text identically to icefall/egs/baker_zh/TTS/local/convert_text_to_tokens.py."""
    import jieba

    s = normalize_cn_text(text).lower()
    ans: List[str] = []
    for seg in jieba.cut(s):
        if not seg:
            continue
        if seg in ",.!?:-\"'":
            ans.append(seg)
        elif seg == " " and ans:
            if "a" <= ans[-1][-1] <= "z":
                ans[-1] += seg
        elif "a" <= seg[0] <= "z":
            if not ans:
                ans.append(seg)
            elif ans[-1][-1] == " ":
                ans[-1] += seg
            else:
                ans.append(seg)
        else:
            ans.append(seg)
    return [x.strip() for x in ans if x.strip()]


def intersperse(lst: List[int], item: int) -> List[int]:
    result = [item] * (len(lst) * 2 + 1)
    result[1::2] = lst
    return result


def text_to_baker_token_ids(
    text: str,
    token2id: Dict[str, int],
    intersperse_blank: bool = True,
) -> Tuple[List[int], List[str]]:
    """Convert normalized Chinese text to Baker-zh Matcha token IDs.

    Returns (token_ids, oov_tokens). Pure Mandarin text produces zero OOV tokens
    when punctuation is normalized to Baker's ASCII set.
    """
    from pypinyin import Style, lazy_pinyin, load_phrases_dict

    load_phrases_dict(_BAKER_PHRASES_DICT)
    segments = split_text_for_baker(text)
    if not segments:
        return [], []

    pinyins = lazy_pinyin(segments, style=Style.TONE3, tone_sandhi=True)
    pad_id = token2id["_"]
    space_id = token2id[" "]

    token_ids: List[int] = []
    oov: List[str] = []
    for tok in pinyins:
        # Handle rare neutral-tone syllable fallback like "ma" -> "ma" or "ma5"
        if tok not in token2id and tok.endswith("5") and tok[:-1] in token2id:
            tok = tok[:-1]
        if tok not in token2id:
            oov.append(tok)
            continue
        if tok == " " and token_ids and token_ids[-1] == space_id:
            continue
        token_ids.append(token2id[tok])

    if intersperse_blank and token_ids:
        token_ids = intersperse(token_ids, pad_id)
    return token_ids, oov
