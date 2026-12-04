import functools
import http.server
import io
import socketserver
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

from voiceforge.fetch_douyin_audio import (
    ManifestStore,
    _wait_for_enter_pumping_events,
    extract_audio_from_file,
    extract_audio_from_urls,
    extract_url_from_text,
    parse_aweme_item,
    resolve_ffmpeg_bin,
    sanitize_filename,
    select_video_urls,
)


class _QuietHandler(http.server.SimpleHTTPRequestHandler):
    def log_message(self, format: str, *args) -> None:  # noqa: A002
        return


class _ThreadingHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True


class FetchDouyinAudioTests(unittest.TestCase):
    def test_extract_url_from_text(self) -> None:
        self.assertEqual(
            extract_url_from_text("https://www.douyin.com/user/MS4wLjABAAAA123"),
            "https://www.douyin.com/user/MS4wLjABAAAA123",
        )
        snippet = "长按复制此条消息，打开抖音搜索，查看TA的更多作品！ https://v.douyin.com/iRNBxyz/，快来看看吧"
        self.assertEqual(
            extract_url_from_text(snippet),
            "https://v.douyin.com/iRNBxyz/",
        )
        with self.assertRaises(ValueError):
            extract_url_from_text("这里没有任何链接")

    def test_sanitize_filename(self) -> None:
        self.assertEqual(sanitize_filename('测试/标题: "第一期"\n换行'), "测试_标题_第一期_换行")
        self.assertEqual(sanitize_filename("   "), "untitled")
        self.assertEqual(len(sanitize_filename("a" * 80, max_len=20)), 20)

    def test_select_video_urls_prioritizes_lowest_bitrate_and_ignores_music(self) -> None:
        item = {
            "music": {"play_url": {"url_list": ["https://cdn.example.com/bgm_only.mp3"]}},
            "video": {
                "bit_rate": [
                    {
                        "gear_name": "normal_1080_0",
                        "bit_rate": 3_000_000,
                        "play_addr": {
                            "data_size": 9_000_000,
                            "url_list": ["https://cdn.example.com/1080p.mp4"],
                        },
                    },
                    {
                        "gear_name": "normal_540_0",
                        "bit_rate": 500_000,
                        "play_addr": {
                            "data_size": 1_500_000,
                            "url_list": [
                                "https://cdn.example.com/540p_a.mp4",
                                "https://cdn.example.com/540p_b.mp4",
                            ],
                        },
                    },
                ],
                "play_addr": {
                    "url_list": [
                        "https://cdn.example.com/540p_a.mp4",  # duplicate should be deduped
                        "https://cdn.example.com/default.mp4",
                    ]
                },
            },
        }
        urls = select_video_urls(item)
        self.assertEqual(
            urls,
            [
                "https://cdn.example.com/540p_a.mp4",
                "https://cdn.example.com/540p_b.mp4",
                "https://cdn.example.com/1080p.mp4",
                "https://cdn.example.com/default.mp4",
            ],
        )
        self.assertNotIn("https://cdn.example.com/bgm_only.mp3", urls)

        fallback_item = {
            "video": {
                "play_addr": {"url_list": ["https://cdn.example.com/fallback.mp4"]},
            }
        }
        self.assertEqual(select_video_urls(fallback_item), ["https://cdn.example.com/fallback.mp4"])

    def test_parse_aweme_item_filters(self) -> None:
        base_video = {
            "duration": 15200,
            "play_addr": {"url_list": ["https://cdn.example.com/v1.mp4"]},
        }
        image_post = {
            "aweme_id": "1001",
            "aweme_type": 68,
            "images": [{"url_list": ["https://cdn.example.com/img.jpg"]}],
            "video": base_video,
        }
        rec, reason = parse_aweme_item(image_post)
        self.assertIsNone(rec)
        self.assertEqual(reason, "image_post")

        short_post = {"aweme_id": "1002", "aweme_type": 0, "duration": 3200, "video": base_video}
        rec, reason = parse_aweme_item(short_post, min_duration=5.0)
        self.assertIsNone(rec)
        self.assertEqual(reason, "too_short")

        long_post = {"aweme_id": "1003", "aweme_type": 0, "duration": 65000, "video": base_video}
        rec, reason = parse_aweme_item(long_post, min_duration=5.0, max_duration=30.0)
        self.assertIsNone(rec)
        self.assertEqual(reason, "too_long")

        valid_post = {
            "aweme_id": "1004",
            "aweme_type": 0,
            "desc": "测试口播视频 #tag",
            "create_time": 1735689600,
            "duration": 15200,
            "author": {"nickname": "测试主播"},
            "video": base_video,
        }
        rec, reason = parse_aweme_item(valid_post, min_duration=5.0)
        self.assertIsNone(reason)
        assert rec is not None
        self.assertEqual(rec["aweme_id"], "1004")
        self.assertEqual(rec["duration_sec"], 15.2)
        self.assertEqual(rec["author_nickname"], "测试主播")
        self.assertRegex(rec["create_date"], r"^\d{8}$")

    def test_manifest_store_persistence_and_resume_check(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            out_dir = Path(td)
            manifest_path = out_dir / "manifest.json"
            store = ManifestStore(manifest_path, voice_id="anchor_a", profile_url="https://www.douyin.com/user/123")
            store.set_author_nickname("主播A")

            audio_file = out_dir / "20250101_999_hello.m4a"
            audio_file.write_bytes(b"x" * 2048)

            store.record_done(
                aweme_id="999",
                file_name=audio_file.name,
                duration_sec=24.5,
                size_bytes=2048,
                create_date="20250101",
                desc="hello",
            )
            self.assertTrue(store.is_done("999", out_dir))

            reloaded = ManifestStore(manifest_path)
            self.assertEqual(reloaded.data["author_nickname"], "主播A")
            self.assertTrue(reloaded.is_done("999", out_dir))
            self.assertAlmostEqual(reloaded.total_done_duration_sec(), 24.5)
            self.assertEqual(reloaded.total_done_bytes(), 2048)

            # Deleting the audio file must invalidate resume check
            audio_file.unlink()
            self.assertFalse(reloaded.is_done("999", out_dir))

    def test_end_to_end_ffmpeg_http_and_fallback_extraction(self) -> None:
        ffmpeg_bin = resolve_ffmpeg_bin()
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            srv_dir = root / "srv"
            out_dir = root / "out"
            tmp_dir = root / "tmp"
            srv_dir.mkdir()
            out_dir.mkdir()
            tmp_dir.mkdir()

            sample_mp4 = srv_dir / "sample.mp4"
            gen_cmd = [
                ffmpeg_bin,
                "-y",
                "-hide_banner",
                "-loglevel",
                "error",
                "-f",
                "lavfi",
                "-i",
                "color=c=black:s=160x120:d=2.0",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:sample_rate=44100:duration=2.0",
                "-c:v",
                "mpeg4",
                "-c:a",
                "aac",
                "-shortest",
                str(sample_mp4),
            ]
            subprocess.run(gen_cmd, check=True)
            self.assertGreater(sample_mp4.stat().st_size, 1024)

            handler = functools.partial(_QuietHandler, directory=str(srv_dir))
            server = _ThreadingHTTPServer(("127.0.0.1", 0), handler)
            port = server.server_address[1]
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()

            try:
                base_url = f"http://127.0.0.1:{port}"
                # 1) First URL is 404, second URL succeeds via HTTP streaming
                out_m4a = out_dir / "direct_stream.m4a"
                ok, err = extract_audio_from_urls(
                    ffmpeg_bin=ffmpeg_bin,
                    urls=[f"{base_url}/missing.mp4", f"{base_url}/sample.mp4"],
                    output_path=out_m4a,
                    fmt="m4a",
                    tmp_dir=tmp_dir,
                )
                self.assertTrue(ok, msg=err)
                self.assertTrue(out_m4a.is_file())
                self.assertGreater(out_m4a.stat().st_size, 1024)

                # Verify output has audio stream and NO video stream
                probe = subprocess.run(
                    [ffmpeg_bin, "-hide_banner", "-i", str(out_m4a)],
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                )
                self.assertIn("Audio:", probe.stderr)
                self.assertNotIn("Video:", probe.stderr)

                # 2) Test local file extraction directly
                out_local_m4a = out_dir / "local_extract.m4a"
                extract_audio_from_file(ffmpeg_bin, sample_mp4, out_local_m4a, fmt="m4a")
                self.assertGreater(out_local_m4a.stat().st_size, 1024)

                # 3) Test fallback path (force direct ffmpeg HTTP failure so requests.get -> .mp4.part runs)
                out_fallback_m4a = out_dir / "fallback_extract.m4a"
                real_run = subprocess.run

                def _fail_http_ffmpeg(cmd, *args, **kwargs):
                    if any(isinstance(tok, str) and tok.startswith("http://") for tok in cmd):
                        return subprocess.CompletedProcess(cmd, 1, "", "simulated http error")
                    return real_run(cmd, *args, **kwargs)

                with mock.patch("voiceforge.fetch_douyin_audio.subprocess.run", side_effect=_fail_http_ffmpeg):
                    ok_fb, err_fb = extract_audio_from_urls(
                        ffmpeg_bin=ffmpeg_bin,
                        urls=[f"{base_url}/sample.mp4"],
                        output_path=out_fallback_m4a,
                        fmt="m4a",
                        tmp_dir=tmp_dir,
                    )
                self.assertTrue(ok_fb, msg=err_fb)
                self.assertGreater(out_fallback_m4a.stat().st_size, 1024)

                # Verify zero leftover .part or .tmp files anywhere under out_dir / tmp_dir
                leftovers = [
                    p
                    for p in list(out_dir.iterdir()) + list(tmp_dir.iterdir())
                    if ".part" in p.name or ".tmp." in p.name
                ]
                self.assertEqual(leftovers, [])
            finally:
                server.shutdown()
                server.server_close()

    def test_wait_for_enter_non_tty_returns_none(self) -> None:
        fake_stdin = io.StringIO("")
        fake_stdin.isatty = lambda: False  # type: ignore[method-assign]
        fake_page = mock.MagicMock()
        with mock.patch("voiceforge.fetch_douyin_audio.sys.stdin", fake_stdin):
            res = _wait_for_enter_pumping_events(fake_page, "prompt")
        self.assertIsNone(res)
        fake_page.wait_for_timeout.assert_not_called()


if __name__ == "__main__":
    unittest.main()
