#!/usr/bin/env python3
"""Mac-standalone Douyin creator audio batch extractor (Solution A).

Uses Playwright + locally installed Google Chrome to passively capture
`/aweme/v1/web/aweme/post/` responses while scrolling a creator profile,
then streams and extracts lossless `.m4a` (or `.wav`) voice tracks directly
from the lowest-bitrate video stream via FFmpeg without persisting MP4 files.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import datetime as dt
import json
import os
import queue
import random
import re
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

import requests

DEFAULT_USER_AGENT = (
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/131.0.0.0 Safari/537.36"
)
DOUYIN_REFERER = "https://www.douyin.com/"
MIN_VALID_AUDIO_BYTES = 1024
_TRAILING_URL_PUNCT = "，。！？》）】」』、；：\"'.,!?;:)]}>"
_URL_RE = re.compile(r"https?://[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+")
_INVALID_FILENAME_CHARS_RE = re.compile(r'[\\/:*?"<>|\r\n\t\x00-\x1f]+')
_WHITESPACE_RE = re.compile(r"\s+")


def resolve_ffmpeg_bin() -> str:
    """Resolve FFmpeg binary from FFMPEG_BIN, PATH, or imageio-ffmpeg."""
    env_bin = os.environ.get("FFMPEG_BIN", "").strip()
    if env_bin:
        if os.path.isfile(env_bin) and os.access(env_bin, os.X_OK):
            return env_bin
        found_env = shutil.which(env_bin)
        if found_env:
            return found_env
        raise RuntimeError(f"FFMPEG_BIN 指定的路径不可执行: {env_bin}")

    path_bin = shutil.which("ffmpeg")
    if path_bin:
        return path_bin

    try:
        import imageio_ffmpeg  # type: ignore

        exe = imageio_ffmpeg.get_ffmpeg_exe()
        if exe and os.path.isfile(exe):
            return exe
    except Exception:
        pass

    raise RuntimeError(
        "未找到可用的 ffmpeg。请先安装: `brew install ffmpeg` "
        "或在当前 Python 环境安装 `imageio-ffmpeg`。"
    )


def extract_url_from_text(raw: str) -> str:
    """Extract the first http(s) URL from a raw URL or Douyin share snippet."""
    if not raw or not raw.strip():
        raise ValueError("输入链接不能为空")
    match = _URL_RE.search(raw.strip())
    if not match:
        raise ValueError(f"未在输入文本中找到有效 http(s) 链接: {raw!r}")
    url = match.group(0).rstrip(_TRAILING_URL_PUNCT)
    parsed = urlparse(url)
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        raise ValueError(f"提取到的链接无效: {url!r}")
    return url


def sanitize_filename(text: str, max_len: int = 40) -> str:
    """Sanitize a video title/caption into a safe single-segment filename stem."""
    if not text:
        return "untitled"
    cleaned = _INVALID_FILENAME_CHARS_RE.sub(" ", text)
    # Strip emojis / non-BMP symbols while keeping CJK, ASCII, and common punctuation.
    cleaned = "".join(ch for ch in cleaned if ord(ch) <= 0xFFFF)
    cleaned = _WHITESPACE_RE.sub("_", cleaned).strip(" ._")
    if max_len > 0 and len(cleaned) > max_len:
        cleaned = cleaned[:max_len].rstrip(" ._")
    return cleaned or "untitled"


def _is_valid_http_url(url: Any) -> bool:
    if not isinstance(url, str):
        return False
    parsed = urlparse(url.strip())
    return parsed.scheme in ("http", "https") and bool(parsed.netloc)


def select_video_urls(aweme_item: dict[str, Any]) -> list[str]:
    """Select candidate video stream URLs ordered by lowest bitrate first.

    Strictly reads from `aweme_item["video"]` and never falls back to
    `aweme_item["music"]`, because `music.play_url` is often BGM without voice.
    """
    video = aweme_item.get("video")
    if not isinstance(video, dict):
        return []

    candidates: list[str] = []
    seen: set[str] = set()

    def _add_urls(url_list: Any) -> None:
        if not isinstance(url_list, list):
            return
        for u in url_list:
            if _is_valid_http_url(u):
                u_clean = u.strip()
                if u_clean not in seen:
                    seen.add(u_clean)
                    candidates.append(u_clean)

    bit_rates = video.get("bit_rate")
    if isinstance(bit_rates, list) and bit_rates:
        valid_entries = [e for e in bit_rates if isinstance(e, dict)]
        sorted_entries = sorted(
            valid_entries,
            key=lambda e: (
                e.get("bit_rate") if isinstance(e.get("bit_rate"), (int, float)) and e.get("bit_rate", 0) > 0 else 10**12,
                (e.get("play_addr") or {}).get("data_size")
                if isinstance((e.get("play_addr") or {}).get("data_size"), (int, float))
                and (e.get("play_addr") or {}).get("data_size", 0) > 0
                else 10**12,
            ),
        )
        for entry in sorted_entries:
            _add_urls((entry.get("play_addr") or {}).get("url_list"))

    _add_urls((video.get("play_addr") or {}).get("url_list"))
    _add_urls((video.get("play_addr_h264") or {}).get("url_list"))
    _add_urls((video.get("download_addr") or {}).get("url_list"))
    return candidates


def parse_aweme_item(
    item: dict[str, Any],
    min_duration: float = 5.0,
    max_duration: float = 0.0,
    include_images: bool = False,
) -> tuple[dict[str, Any] | None, str | None]:
    """Parse and filter a single Douyin aweme object into a normalized record."""
    if not isinstance(item, dict):
        return None, "invalid_item"

    aweme_id = str(item.get("aweme_id") or "").strip()
    if not aweme_id:
        return None, "missing_aweme_id"

    aweme_type = item.get("aweme_type")
    images = item.get("images")
    video = item.get("video") if isinstance(item.get("video"), dict) else {}
    has_video_addr = bool(
        (video.get("play_addr") or {}).get("url_list")
        or video.get("bit_rate")
    )
    if not include_images:
        if aweme_type == 68 or (isinstance(images, list) and len(images) > 0 and not has_video_addr):
            return None, "image_post"

    urls = select_video_urls(item)
    if not urls:
        return None, "no_video_url"

    raw_dur_ms = item.get("duration")
    if not isinstance(raw_dur_ms, (int, float)) or raw_dur_ms <= 0:
        raw_dur_ms = video.get("duration")
    duration_sec = round(float(raw_dur_ms) / 1000.0, 2) if isinstance(raw_dur_ms, (int, float)) and raw_dur_ms > 0 else 0.0

    if duration_sec < min_duration:
        return None, "too_short"
    if max_duration > 0 and duration_sec > max_duration:
        return None, "too_long"

    create_time = item.get("create_time")
    if isinstance(create_time, (int, float)) and create_time > 0:
        create_date = dt.datetime.fromtimestamp(int(create_time)).strftime("%Y%m%d")
    else:
        create_time = 0
        create_date = "00000000"

    author = item.get("author") if isinstance(item.get("author"), dict) else {}
    author_nickname = str(author.get("nickname") or "").strip()
    desc = str(item.get("desc") or "").strip()

    return (
        {
            "aweme_id": aweme_id,
            "desc": desc,
            "safe_desc": sanitize_filename(desc),
            "create_time": int(create_time),
            "create_date": create_date,
            "duration_sec": duration_sec,
            "author_nickname": author_nickname,
            "urls": urls,
        },
        None,
    )


class ManifestStore:
    """Thread-safe atomic manifest store for incremental audio extraction."""

    def __init__(
        self,
        manifest_path: Path,
        voice_id: str = "",
        profile_url: str = "",
    ) -> None:
        self.manifest_path = Path(manifest_path)
        self._lock = threading.Lock()
        self.data: dict[str, Any] = {
            "schema_version": 1,
            "voice_id": voice_id,
            "profile_url": profile_url,
            "author_nickname": "",
            "updated_at": "",
            "items": {},
        }
        self._load_existing(voice_id=voice_id, profile_url=profile_url)

    def _load_existing(self, voice_id: str, profile_url: str) -> None:
        if not self.manifest_path.exists():
            return
        try:
            loaded = json.loads(self.manifest_path.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                items = loaded.get("items")
                self.data.update(loaded)
                if not isinstance(items, dict):
                    self.data["items"] = {}
                if voice_id:
                    self.data["voice_id"] = voice_id
                if profile_url:
                    self.data["profile_url"] = profile_url
        except Exception:
            # Keep clean structure if an old manifest was corrupted
            pass

    def _save_unlocked(self) -> None:
        self.manifest_path.parent.mkdir(parents=True, exist_ok=True)
        self.data["updated_at"] = dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds")
        tmp_path = self.manifest_path.with_name(f"{self.manifest_path.name}.tmp")
        tmp_path.write_text(
            json.dumps(self.data, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )
        os.replace(tmp_path, self.manifest_path)

    def save(self) -> None:
        with self._lock:
            self._save_unlocked()

    def set_author_nickname(self, nickname: str) -> None:
        if not nickname:
            return
        with self._lock:
            if self.data.get("author_nickname") != nickname:
                self.data["author_nickname"] = nickname
                self._save_unlocked()

    def is_done(self, aweme_id: str, out_dir: Path) -> bool:
        with self._lock:
            entry = self.data["items"].get(aweme_id)
            if not isinstance(entry, dict) or entry.get("status") != "done":
                return False
            rel_file = entry.get("file")
            if not rel_file:
                return False
            target = Path(out_dir) / rel_file
            return target.is_file() and target.stat().st_size > MIN_VALID_AUDIO_BYTES

    def record_done(
        self,
        aweme_id: str,
        file_name: str,
        duration_sec: float,
        size_bytes: int,
        create_date: str,
        desc: str,
    ) -> None:
        with self._lock:
            self.data["items"][aweme_id] = {
                "status": "done",
                "file": file_name,
                "duration_sec": round(float(duration_sec), 2),
                "size_bytes": int(size_bytes),
                "create_date": create_date,
                "desc": desc,
                "error": "",
            }
            self._save_unlocked()

    def record_failed(
        self,
        aweme_id: str,
        duration_sec: float,
        create_date: str,
        desc: str,
        error: str,
    ) -> None:
        with self._lock:
            self.data["items"][aweme_id] = {
                "status": "failed",
                "file": "",
                "duration_sec": round(float(duration_sec), 2),
                "size_bytes": 0,
                "create_date": create_date,
                "desc": desc,
                "error": error[:300],
            }
            self._save_unlocked()

    def total_done_duration_sec(self) -> float:
        with self._lock:
            return sum(
                float(v.get("duration_sec") or 0.0)
                for v in self.data["items"].values()
                if isinstance(v, dict) and v.get("status") == "done"
            )

    def total_done_bytes(self) -> int:
        with self._lock:
            return sum(
                int(v.get("size_bytes") or 0)
                for v in self.data["items"].values()
                if isinstance(v, dict) and v.get("status") == "done"
            )

    def done_count(self) -> int:
        with self._lock:
            return sum(
                1
                for v in self.data["items"].values()
                if isinstance(v, dict) and v.get("status") == "done"
            )


def _audio_ffmpeg_commands(
    ffmpeg_bin: str,
    input_source: str,
    temp_out: Path,
    fmt: str,
    input_headers_str: str | None = None,
) -> list[list[str]]:
    """Build primary (and optional fallback) FFmpeg commands for audio extraction."""
    base_in: list[str] = [ffmpeg_bin, "-y", "-hide_banner", "-loglevel", "error"]
    if input_headers_str:
        base_in.extend(["-headers", input_headers_str])
    base_in.extend(["-i", input_source])

    if fmt == "wav":
        return [
            base_in + ["-vn", "-ac", "1", "-ar", "44100", "-c:a", "pcm_s16le", "-f", "wav", str(temp_out)]
        ]

    if fmt == "m4a":
        return [
            base_in + ["-vn", "-c:a", "copy", "-movflags", "+faststart", "-f", "ipod", str(temp_out)],
            base_in + ["-vn", "-c:a", "aac", "-b:a", "192k", "-movflags", "+faststart", "-f", "ipod", str(temp_out)],
        ]

    raise ValueError(f"不支持的输出格式: {fmt}")


def _run_ffmpeg_to_temp(
    cmd: list[str],
    temp_out: Path,
    timeout: int,
) -> tuple[bool, str]:
    try:
        proc = subprocess.run(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=timeout,
        )
    except subprocess.TimeoutExpired:
        temp_out.unlink(missing_ok=True)
        return False, f"ffmpeg 执行超时 ({timeout}s)"
    except Exception as exc:
        temp_out.unlink(missing_ok=True)
        return False, f"ffmpeg 启动失败: {exc}"

    if proc.returncode == 0 and temp_out.is_file() and temp_out.stat().st_size > MIN_VALID_AUDIO_BYTES:
        return True, ""

    temp_out.unlink(missing_ok=True)
    err = (proc.stderr or "").strip() or f"ffmpeg 返回退出码 {proc.returncode} 或输出文件过小"
    return False, err


def extract_audio_from_file(
    ffmpeg_bin: str,
    input_path: Path,
    output_path: Path,
    fmt: str = "m4a",
    timeout: int = 120,
) -> None:
    """Extract audio from a local media file atomically into output_path."""
    input_path = Path(input_path)
    output_path = Path(output_path)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    ext = "wav" if fmt == "wav" else "m4a"
    temp_out = output_path.with_name(f".{output_path.stem}.{threading.get_ident()}.tmp.{ext}")

    last_err = "未知错误"
    try:
        for cmd in _audio_ffmpeg_commands(ffmpeg_bin, str(input_path), temp_out, fmt=fmt):
            ok, err = _run_ffmpeg_to_temp(cmd, temp_out, timeout=timeout)
            if ok:
                os.replace(temp_out, output_path)
                return
            last_err = err
    finally:
        temp_out.unlink(missing_ok=True)

    raise RuntimeError(f"从文件抽取音频失败 ({input_path.name}): {last_err}")


def _build_http_headers(
    headers: dict[str, str] | None = None,
    cookies: dict[str, str] | None = None,
) -> dict[str, str]:
    merged = {
        "User-Agent": DEFAULT_USER_AGENT,
        "Referer": DOUYIN_REFERER,
    }
    if headers:
        for k, v in headers.items():
            if k and v:
                merged[k] = v
    if cookies:
        cookie_str = "; ".join(f"{k}={v}" for k, v in cookies.items() if k and v is not None)
        if cookie_str:
            merged["Cookie"] = cookie_str
    return merged


def extract_audio_from_urls(
    ffmpeg_bin: str,
    urls: list[str],
    output_path: Path,
    fmt: str = "m4a",
    headers: dict[str, str] | None = None,
    cookies: dict[str, str] | None = None,
    timeout: int = 60,
    tmp_dir: Path | None = None,
) -> tuple[bool, str]:
    """Stream-extract audio from candidate URLs, with zero leftover temp MP4 files.

    First tries direct FFmpeg HTTP streaming (no MP4 on disk). If that fails,
    downloads into a temporary `.mp4.part` file, extracts audio, and deletes
    the `.mp4.part` file unconditionally in `finally`.
    """
    if not urls:
        return False, "没有可用的视频流地址"

    output_path = Path(output_path)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    ext = "wav" if fmt == "wav" else "m4a"
    temp_out = output_path.with_name(f".{output_path.stem}.{threading.get_ident()}.tmp.{ext}")
    part_dir = Path(tmp_dir) if tmp_dir else output_path.parent
    part_dir.mkdir(parents=True, exist_ok=True)
    part_path = part_dir / f".{output_path.stem}.{threading.get_ident()}.mp4.part"

    merged_headers = _build_http_headers(headers=headers, cookies=cookies)
    ffmpeg_headers_str = "".join(f"{k}: {v}\r\n" for k, v in merged_headers.items())
    last_error = "所有候选视频流均提取失败"

    for url in urls:
        # 1) Direct FFmpeg HTTP stream extraction (zero intermediate video file)
        try:
            for cmd in _audio_ffmpeg_commands(
                ffmpeg_bin,
                url,
                temp_out,
                fmt=fmt,
                input_headers_str=ffmpeg_headers_str,
            ):
                ok, err = _run_ffmpeg_to_temp(cmd, temp_out, timeout=timeout)
                if ok:
                    os.replace(temp_out, output_path)
                    return True, ""
                last_error = err
        finally:
            temp_out.unlink(missing_ok=True)

        # 2) Fallback: stream via requests into a transient .mp4.part, then extract & delete
        try:
            with requests.get(
                url,
                headers=merged_headers,
                stream=True,
                timeout=(15, timeout),
            ) as resp:
                resp.raise_for_status()
                with open(part_path, "wb") as f:
                    for chunk in resp.iter_content(chunk_size=65536):
                        if chunk:
                            f.write(chunk)
            extract_audio_from_file(ffmpeg_bin, part_path, output_path, fmt=fmt, timeout=timeout)
            return True, ""
        except Exception as exc:
            last_error = str(exc)
        finally:
            part_path.unlink(missing_ok=True)
            temp_out.unlink(missing_ok=True)

    return False, last_error


def _default_profile_dir() -> Path:
    from voiceforge.paths import get_chrome_profile_dir

    return get_chrome_profile_dir()


def _default_out_dir() -> Path:
    from voiceforge.paths import get_raw_media_dir

    return get_raw_media_dir()


def _launch_chrome_context(playwright: Any, profile_dir: Path):
    profile_dir = Path(profile_dir)
    profile_dir.mkdir(parents=True, exist_ok=True)
    return playwright.chromium.launch_persistent_context(
        user_data_dir=str(profile_dir),
        channel="chrome",
        headless=False,
        viewport={"width": 1280, "height": 900},
        args=[
            "--disable-blink-features=AutomationControlled",
            "--no-first-run",
            "--no-default-browser-check",
        ],
    )


def _snapshot_cookies(context: Any) -> dict[str, str]:
    try:
        cookie_list = context.cookies(["https://www.douyin.com"])
        return {
            c["name"]: c["value"]
            for c in cookie_list
            if isinstance(c, dict) and c.get("name") and c.get("value") is not None
        }
    except Exception:
        return {}


def _wait_for_enter_pumping_events(page: Any, prompt: str) -> str | None:
    """Wait for terminal input without starving Playwright's main-thread event loop.

    Returns None immediately when stdin is not a TTY or hits EOF.
    """
    if not sys.stdin or not sys.stdin.isatty():
        return None

    result_q: queue.Queue[str | None] = queue.Queue(maxsize=1)
    done_ev = threading.Event()

    def _reader() -> None:
        try:
            line = sys.stdin.readline()
            if line == "":
                result_q.put(None)
            else:
                result_q.put(line.rstrip("\r\n"))
        except Exception:
            result_q.put(None)
        finally:
            done_ev.set()

    print(prompt, flush=True)
    t = threading.Thread(target=_reader, daemon=True)
    t.start()
    while not done_ev.is_set():
        try:
            page.wait_for_timeout(300)
        except Exception:
            done_ev.wait(0.3)
    try:
        val = result_q.get_nowait()
        return val.strip() if isinstance(val, str) else None
    except queue.Empty:
        return None


def _scroll_profile_page(page: Any) -> None:
    """Scroll Douyin profile feed using both wheel events and scrollable containers."""
    try:
        vp = page.viewport_size or {"width": 1280, "height": 900}
        page.mouse.move(vp["width"] // 2, vp["height"] // 2)
        page.mouse.wheel(0, 1600)
    except Exception:
        pass
    try:
        page.evaluate(
            """() => {
                window.scrollBy(0, Math.max(window.innerHeight || 900, 1200));
                const all = document.querySelectorAll('div, main, section');
                for (const el of all) {
                    const style = window.getComputedStyle(el);
                    if ((style.overflowY === 'auto' || style.overflowY === 'scroll')
                        && el.scrollHeight > el.clientHeight + 200) {
                        el.scrollTop += Math.max(el.clientHeight, 1200);
                    }
                }
            }"""
        )
    except Exception:
        pass


def _has_end_of_feed_marker(page: Any) -> bool:
    """Check whether visible page text indicates the creator feed reached the end."""
    try:
        text = page.evaluate("() => (document.body && document.body.innerText) || ''")
        if isinstance(text, str):
            return ("暂时没有更多了" in text) or ("没有更多了" in text)
    except Exception:
        pass
    return False


def _build_output_filename(record: dict[str, Any], fmt: str) -> str:
    ext = "wav" if fmt == "wav" else "m4a"
    return f"{record['create_date']}_{record['aweme_id']}_{record['safe_desc']}.{ext}"


def cmd_login(args: argparse.Namespace) -> int:
    from playwright.sync_api import sync_playwright

    profile_dir = Path(args.profile_dir).expanduser().resolve()
    print(f"[*] Chrome 登录配置目录: {profile_dir}")
    print("[*] 正在启动本机 Google Chrome，请在新打开的窗口中扫码或手机号登录抖音...")

    with sync_playwright() as p:
        context = _launch_chrome_context(p, profile_dir)
        try:
            page = context.pages[0] if context.pages else context.new_page()
            page.goto("https://www.douyin.com/", wait_until="domcontentloaded", timeout=60000)
            _wait_for_enter_pumping_events(
                page,
                "\n[操作提示] 请在弹出的 Chrome 窗口中完成抖音登录（若弹出验证码请顺手完成）。\n"
                "确认网页右上角已显示你的头像后，回到本终端按【回车键】保存登录态并退出...",
            )
            cookies = _snapshot_cookies(context)
            has_session = any(k in cookies for k in ("sessionid", "sessionid_ss", "passport_csrf_token"))
            print(f"[✓] 已保存 {len(cookies)} 条 Cookie 到 {profile_dir}")
            if not has_session:
                print("[!] 提示: 未检测到明显的 sessionid Cookie；如抓取主页受限，可重新执行 `login` 登录。")
        finally:
            context.close()
    return 0


def cmd_fetch(args: argparse.Namespace) -> int:
    from playwright.sync_api import sync_playwright

    ffmpeg_bin = resolve_ffmpeg_bin()
    profile_url = extract_url_from_text(args.url)
    voice_id = sanitize_filename(args.voice_id, max_len=64) or "creator"
    out_dir = Path(args.out_dir).expanduser().resolve() / voice_id
    out_dir.mkdir(parents=True, exist_ok=True)
    tmp_dir = out_dir / ".tmp_work"
    tmp_dir.mkdir(parents=True, exist_ok=True)
    profile_dir = Path(args.profile_dir).expanduser().resolve()

    manifest = ManifestStore(
        manifest_path=out_dir / "manifest.json",
        voice_id=voice_id,
        profile_url=profile_url,
    )

    print(f"[*] 目标主页: {profile_url}")
    print(f"[*] 输出目录: {out_dir}")
    print(f"[*] FFmpeg:   {ffmpeg_bin}")
    print(f"[*] 已有完成: {manifest.done_count()} 条 ({manifest.total_done_duration_sec() / 60:.1f} 分钟)")

    non_interactive = bool(getattr(args, "non_interactive", False) or not (sys.stdin and sys.stdin.isatty()))
    state_lock = threading.Lock()
    state: dict[str, Any] = {
        "pages_captured": 0,
        "has_more": True,
        "discovered": 0,
        "queued": 0,
        "skipped_existing": 0,
        "skipped_filtered": 0,
        "new_done": 0,
        "failed": 0,
        "last_api_time": 0.0,
        "seen_ids": set(),
        "seen_aweme_apis": [],
    }
    futures: list[tuple[dict[str, Any], concurrent.futures.Future[tuple[bool, str]]]] = []
    stop_accepting = False

    def _target_reached() -> bool:
        pending_count = sum(1 for _, fut in futures if not fut.done())
        pending_sec = sum(rec["duration_sec"] for rec, fut in futures if not fut.done())
        if args.max_videos > 0 and (manifest.done_count() + pending_count) >= args.max_videos:
            return True
        if args.target_minutes > 0 and ((manifest.total_done_duration_sec() + pending_sec) / 60.0) >= args.target_minutes:
            return True
        return False

    with sync_playwright() as p, concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.workers)) as pool:
        context = _launch_chrome_context(p, profile_dir)
        page = context.pages[0] if context.pages else context.new_page()

        try:
            user_agent = page.evaluate("() => navigator.userAgent") or DEFAULT_USER_AGENT
        except Exception:
            user_agent = DEFAULT_USER_AGENT

        def _extract_worker(
            record: dict[str, Any],
            out_file: Path,
            cookie_snap: dict[str, str],
        ) -> tuple[bool, str]:
            ok, err = extract_audio_from_urls(
                ffmpeg_bin=ffmpeg_bin,
                urls=record["urls"],
                output_path=out_file,
                fmt=args.format,
                headers={"User-Agent": user_agent, "Referer": DOUYIN_REFERER},
                cookies=cookie_snap,
                timeout=90,
                tmp_dir=tmp_dir,
            )
            if ok:
                size_bytes = out_file.stat().st_size
                manifest.record_done(
                    aweme_id=record["aweme_id"],
                    file_name=out_file.name,
                    duration_sec=record["duration_sec"],
                    size_bytes=size_bytes,
                    create_date=record["create_date"],
                    desc=record["desc"],
                )
                with state_lock:
                    state["new_done"] += 1
                    idx = state["new_done"]
                    total_min_now = manifest.total_done_duration_sec() / 60.0
                print(
                    f"  [提取完成 #{idx}] {record['aweme_id']} "
                    f"({record['duration_sec']:.1f}s, {size_bytes / (1024 * 1024):.2f} MB) | "
                    f"累计 {total_min_now:.1f} 分钟",
                    flush=True,
                )
            else:
                manifest.record_failed(
                    aweme_id=record["aweme_id"],
                    duration_sec=record["duration_sec"],
                    create_date=record["create_date"],
                    desc=record["desc"],
                    error=err,
                )
                with state_lock:
                    state["failed"] += 1
                    fail_idx = state["failed"]
                print(
                    f"  [提取失败 #{fail_idx}] {record['aweme_id']} -> {err}",
                    flush=True,
                )
            return ok, err

        def handle_response(response: Any) -> None:
            if "/aweme/" in response.url and len(state["seen_aweme_apis"]) < 10:
                short_u = response.url.split("?", 1)[0]
                if short_u not in state["seen_aweme_apis"]:
                    state["seen_aweme_apis"].append(short_u)
            if stop_accepting:
                return
            if not ("/aweme/" in response.url and "/post" in response.url):
                return
            if response.status != 200:
                return
            try:
                payload = response.json()
            except Exception:
                return
            if not isinstance(payload, dict):
                return

            aweme_list = payload.get("aweme_list")
            if not isinstance(aweme_list, list):
                return

            state["pages_captured"] += 1
            state["last_api_time"] = time.monotonic()
            has_more = payload.get("has_more")
            if has_more is not None:
                state["has_more"] = bool(has_more)

            cookie_snap = _snapshot_cookies(context)
            batch_queued = 0

            for item in aweme_list:
                if _target_reached():
                    break
                raw_id = str((item or {}).get("aweme_id") or "").strip() if isinstance(item, dict) else ""
                if raw_id and raw_id in state["seen_ids"]:
                    continue
                if raw_id:
                    state["seen_ids"].add(raw_id)
                state["discovered"] += 1

                record, skip_reason = parse_aweme_item(
                    item,
                    min_duration=args.min_duration,
                    max_duration=args.max_duration,
                    include_images=args.include_images,
                )
                if record is None:
                    state["skipped_filtered"] += 1
                    continue

                if record["author_nickname"]:
                    manifest.set_author_nickname(record["author_nickname"])

                if manifest.is_done(record["aweme_id"], out_dir):
                    state["skipped_existing"] += 1
                    continue

                out_file = out_dir / _build_output_filename(record, args.format)
                fut = pool.submit(_extract_worker, record, out_file, cookie_snap)
                futures.append((record, fut))
                state["queued"] += 1
                batch_queued += 1

            print(
                f"[接口第 {state['pages_captured']} 页] 捕获 {len(aweme_list)} 条 | "
                f"新增入队 {batch_queued} | has_more={state['has_more']} | "
                f"累计已完成 {manifest.total_done_duration_sec() / 60:.1f} 分钟",
                flush=True,
            )

        page.on("response", handle_response)

        interrupted = False
        blocked = False
        try:
            print("[*] 正在打开博主主页...")
            page.goto(profile_url, wait_until="domcontentloaded", timeout=60000)

            # Wait up to 8s for initial post API response
            deadline = time.monotonic() + 8.0
            while time.monotonic() < deadline and state["pages_captured"] == 0:
                page.wait_for_timeout(300)

            if state["pages_captured"] == 0:
                if non_interactive:
                    print("[*] 首次加载未捕获到作品接口，尝试刷新页面并再等待 8 秒...", flush=True)
                    page.reload(wait_until="domcontentloaded", timeout=60000)
                    wait_until = time.monotonic() + 8.0
                    while time.monotonic() < wait_until and state["pages_captured"] == 0:
                        page.wait_for_timeout(300)
                    if state["pages_captured"] == 0:
                        blocked = True
                        try:
                            cur_url = page.url
                            cur_title = page.title()
                        except Exception:
                            cur_url, cur_title = "(unknown)", "(unknown)"
                        print(
                            f"[BLOCKED] 刷新后仍未捕获到作品列表接口。\n"
                            f"  当前 URL   : {cur_url}\n"
                            f"  当前标题   : {cur_title}\n"
                            f"  观察到接口 : {state['seen_aweme_apis']}",
                            flush=True,
                        )
                        stop_accepting = True
                else:
                    choice = _wait_for_enter_pumping_events(
                        page,
                        "\n[需要确认] 暂未捕获到作品列表接口数据（可能是未登录、触发滑块验证或页面加载较慢）。\n"
                        "请在 Chrome 窗口中完成登录/验证并确认能看到博主视频列表，然后按【回车键】继续（输入 q 回车退出）:",
                    )
                    if choice is None or choice.lower() == "q":
                        stop_accepting = True
                    elif state["pages_captured"] == 0:
                        page.reload(wait_until="domcontentloaded", timeout=60000)
                        wait_until = time.monotonic() + 6.0
                        while time.monotonic() < wait_until and state["pages_captured"] == 0:
                            page.wait_for_timeout(300)
                        if state["pages_captured"] == 0:
                            blocked = True
                            stop_accepting = True

            if not stop_accepting:
                if args.no_auto_scroll and not non_interactive:
                    _wait_for_enter_pumping_events(
                        page,
                        "\n[手动滚动模式] 请直接在 Chrome 中向下滚动加载全部作品；\n"
                        "全部加载完成后回到终端按【回车键】开始收尾等待音轨提取完成...",
                    )
                else:
                    stalled_rounds = 0
                    while not _target_reached():
                        if state["pages_captured"] > 0 and not state["has_more"]:
                            print("[*] 抖音接口已返回 has_more=false，博主作品已加载完毕。")
                            break

                        if state["pages_captured"] > 0 and stalled_rounds >= 2 and _has_end_of_feed_marker(page):
                            print("[*] 页面已显示\"暂时没有更多了\"，判定作品已加载完毕。")
                            break

                        prev_pages = state["pages_captured"]
                        _scroll_profile_page(page)

                        pause_ms = int(max(0.8, args.scroll_pause + random.uniform(-0.5, 0.5)) * 1000)
                        page.wait_for_timeout(pause_ms)

                        if state["pages_captured"] > prev_pages:
                            stalled_rounds = 0
                        else:
                            stalled_rounds += 1

                        if stalled_rounds >= 6:
                            if non_interactive:
                                print(
                                    f"\n[滚动暂停] 连续 6 次滚动未触发新分页（has_more={state['has_more']}），"
                                    "非交互模式下结束翻页并完成已捕获音轨提取。",
                                    flush=True,
                                )
                                break
                            choice = _wait_for_enter_pumping_events(
                                page,
                                "\n[滚动暂停] 连续 6 次滚动未触发新分页（可能已滑到底部、或弹出滑块/登录提示）。\n"
                                "请检查 Chrome 窗口后：\n"
                                "  - 直接按【回车键】继续尝试滚动\n"
                                "  - 输入 q 后按【回车键】结束翻页并等待已捕获音轨全部提取完成:",
                            )
                            if choice is None or choice.lower() == "q":
                                break
                            stalled_rounds = 0

            stop_accepting = True
            if futures:
                print(f"\n[*] 翻页结束，正在等待剩余 {len(futures)} 个音频任务提取完成...")
                completed = 0
                for record, fut in futures:
                    completed += 1
                    try:
                        ok, err = fut.result()
                        status_tag = "OK" if ok else f"FAIL: {err}"
                    except Exception as exc:
                        status_tag = f"FAIL: {exc}"
                    print(
                        f"  [{completed}/{len(futures)}] {record['aweme_id']} "
                        f"({record['duration_sec']:.1f}s) -> {status_tag}",
                        flush=True,
                    )
        except KeyboardInterrupt:
            interrupted = True
            stop_accepting = True
            print("\n[!] 收到 Ctrl+C 中断信号，正在取消未开始任务并保存已完成进度...")
            for _, fut in futures:
                fut.cancel()
        finally:
            try:
                context.close()
            except Exception:
                pass
            shutil.rmtree(tmp_dir, ignore_errors=True)

    total_min = manifest.total_done_duration_sec() / 60.0
    total_mb = manifest.total_done_bytes() / (1024.0 * 1024.0)
    print("\n" + "=" * 60)
    print("采集完成汇总" + ("（已中断，已保存断点）" if interrupted else ""))
    print("=" * 60)
    print(f"博主昵称     : {manifest.data.get('author_nickname') or '(未知)'}")
    print(f"本次捕获条目 : {state['discovered']} (过滤跳过 {state['skipped_filtered']}, 已有断点跳过 {state['skipped_existing']})")
    print(f"本次新增成功 : {state['new_done']} | 失败: {state['failed']}")
    print(f"目录累计有效 : {manifest.done_count()} 条 | 总时长 {total_min:.2f} 分钟 | 占用 {total_mb:.2f} MB")
    print(f"音频保存路径 : {out_dir}")
    print(f"清单文件     : {out_dir / 'manifest.json'}")
    print("=" * 60)
    if interrupted:
        return 130
    if blocked or state["pages_captured"] == 0:
        return 2
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="VoiceForge 抖音博主全量视频音频本机采集工具（Mac 独立无手机，只存纯音轨）",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_login = sub.add_parser("login", help="打开独立 Chrome 窗口登录抖音并保存持久化 Cookie")
    p_login.add_argument(
        "--profile-dir",
        default=str(_default_profile_dir()),
        help="独立 Chrome 配置目录（默认: $VOICEFORGE_DATA_DIR/.chrome_profile）",
    )
    p_login.set_defaults(func=cmd_login)

    p_fetch = sub.add_parser("fetch", help="抓取抖音博主主页全部视频并流式抽取纯音频")
    p_fetch.add_argument("--url", required=True, help="抖音博主主页链接或包含链接的分享口令文本")
    p_fetch.add_argument("--voice-id", default="creator", help="音色标识子目录名（默认: creator）")
    p_fetch.add_argument(
        "--out-dir",
        default=str(_default_out_dir()),
        help="输出根目录（默认: $VOICEFORGE_DATA_DIR/raw_media）",
    )
    p_fetch.add_argument(
        "--profile-dir",
        default=str(_default_profile_dir()),
        help="独立 Chrome 配置目录（默认: $VOICEFORGE_DATA_DIR/.chrome_profile）",
    )
    p_fetch.add_argument(
        "--format",
        choices=("m4a", "wav"),
        default="m4a",
        help="输出音频格式：m4a（无损抽取省空间，推荐）或 wav（默认: m4a）",
    )
    p_fetch.add_argument("--min-duration", type=float, default=5.0, help="最短视频时长秒数（默认: 5.0）")
    p_fetch.add_argument("--max-duration", type=float, default=0.0, help="最长视频时长秒数，0 表示不限（默认: 0）")
    p_fetch.add_argument("--target-minutes", type=float, default=0.0, help="累计采集目标分钟数，0 表示全量抓取（默认: 0）")
    p_fetch.add_argument("--max-videos", type=int, default=0, help="最多采集条数，0 表示全量抓取（默认: 0）")
    p_fetch.add_argument("--workers", type=int, default=2, help="并发抽音线程数（默认: 2）")
    p_fetch.add_argument("--scroll-pause", type=float, default=2.5, help="每次滚动等待秒数（默认: 2.5）")
    p_fetch.add_argument("--include-images", action="store_true", help="是否包含图文作品（默认跳过）")
    p_fetch.add_argument("--no-auto-scroll", action="store_true", help="关闭自动滚动，仅在后台监听你手动滚动")
    p_fetch.add_argument("--non-interactive", action="store_true", help="非交互模式（遇阻塞或停滞时不等待终端回车）")
    p_fetch.set_defaults(func=cmd_fetch)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
