import re
import subprocess
import tempfile
import unittest
from pathlib import Path

import numpy as np

from voiceforge.fetch_douyin_audio import resolve_ffmpeg_bin
from voiceforge.filter_clip_vocals import (
    classify_vad_segments,
    merge_speech_intervals,
    splice_audio_intervals,
    write_m4a_atomic,
)


class FilterClipVocalsTests(unittest.TestCase):
    def test_merge_speech_intervals(self) -> None:
        merged = merge_speech_intervals(
            [(1.0, 3.0), (4.0, 6.0), (12.0, 14.0)],
            total_dur=14.1,
            pad_sec=0.25,
            merge_gap_sec=1.5,
        )
        # First two intervals pad to [0.75, 3.25] and [3.75, 6.25] -> gap 0.5 <= 1.5 -> merged!
        # Third pads to [11.75, 14.1] (clamped to total_dur) -> separate!
        self.assertEqual(merged, [(0.75, 6.25), (11.75, 14.1)])
        self.assertEqual(merge_speech_intervals([], total_dur=10.0), [])

    def test_classify_vad_segments(self) -> None:
        # 1) Pure BGM rejected
        bgm_only = classify_vad_segments(
            [{"start": 0.0, "end": 10.0, "event": "<|BGM|>", "lang": "<|zh|>", "text": "啦啦啦"}],
            min_file_speech_sec=3.0,
        )
        self.assertFalse(bgm_only["keep"])
        self.assertEqual(bgm_only["reason"], "no_human_speech")

        # 2) Singing-only BGM (<|Sing|>, zh=0) rejected
        sing_only = classify_vad_segments(
            [
                {"start": 0.0, "end": 12.0, "event": "<|Sing|>", "lang": "<|en|>", "text": "Bye bye baby blue"},
                {"start": 12.0, "end": 16.0, "event": "<|Speech|>", "lang": "<|en|>", "text": "I wish you could see"},
            ],
            min_file_speech_sec=3.0,
        )
        self.assertFalse(sing_only["keep"])
        self.assertEqual(sing_only["reason"], "singing_bgm_only")

        # 3) Short noise / hallucinated single word rejected
        short_noise = classify_vad_segments(
            [{"start": 1.0, "end": 1.9, "event": "<|Speech|>", "lang": "<|en|>", "text": "Yeah."}],
            min_file_speech_sec=3.0,
        )
        self.assertFalse(short_noise["keep"])

        # 4) Mixed spoken Mandarin + BGM keeps only spoken intervals
        mixed = classify_vad_segments(
            [
                {"start": 0.0, "end": 8.0, "event": "<|BGM|>", "lang": "<|zh|>", "text": "纯配乐"},
                {"start": 10.0, "end": 16.5, "event": "<|Speech|>", "lang": "<|zh|>", "text": "<|zh|><|Speech|>大家好欢迎来到教程。"},
                {"start": 18.0, "end": 22.0, "event": "<|BGM|>", "lang": "<|zh|>", "text": ""},
            ],
            min_file_speech_sec=3.0,
        )
        self.assertTrue(mixed["keep"])
        self.assertEqual(mixed["accepted_intervals"], [(10.0, 16.5)])
        self.assertGreaterEqual(mixed["total_zh"], 8)

    def test_splice_audio_intervals_and_write_m4a_atomic(self) -> None:
        ffmpeg_bin = resolve_ffmpeg_bin()
        sr = 44100
        dur = 4.0
        t = np.linspace(0.0, dur, int(sr * dur), endpoint=False, dtype=np.float32)
        sine = 0.25 * np.sin(2.0 * np.pi * 440.0 * t)
        stereo = np.stack([sine, sine], axis=1)

        spliced = splice_audio_intervals(
            stereo,
            sr=sr,
            intervals=[(0.5, 1.5), (2.5, 3.5)],
            fade_ms=15.0,
            gap_silence_sec=0.25,
        )
        expected_len = int(round((1.0 + 1.0 + 0.25) * sr))
        self.assertAlmostEqual(spliced.shape[0], expected_len, delta=5)
        self.assertEqual(spliced.shape[1], 2)

        with tempfile.TemporaryDirectory() as td:
            out_dir = Path(td)
            out_m4a = out_dir / "clipped.m4a"
            size = write_m4a_atomic(ffmpeg_bin, spliced, sr=sr, output_path=out_m4a)
            self.assertGreater(size, 1024)
            self.assertTrue(out_m4a.is_file())

            # Verify zero temp files remain
            leftovers = [p.name for p in out_dir.iterdir() if ".tmp." in p.name]
            self.assertEqual(leftovers, [])

            probe = subprocess.run(
                [ffmpeg_bin, "-hide_banner", "-i", str(out_m4a)],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
            self.assertIn("Audio:", probe.stderr)
            self.assertNotIn("Video:", probe.stderr)
            m = re.search(r"Duration:\s*00:00:(\d+\.\d+)", probe.stderr)
            self.assertIsNotNone(m, msg=probe.stderr)
            assert m is not None
            probed_sec = float(m.group(1))
            self.assertAlmostEqual(probed_sec, 2.25, delta=0.15)


if __name__ == "__main__":
    unittest.main()
