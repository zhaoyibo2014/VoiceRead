import json
import struct
import tempfile
import unittest
import zipfile
from pathlib import Path

from voiceforge.colab_pipeline.text_utils import (
    compute_cer,
    has_disallowed_latin,
    normalize_cn_text,
    text_to_baker_token_ids,
)
from voiceforge.build_distill_corpus import clean_candidate_sentence
from voiceforge.forge import (
    assert_billing_zero,
    build_parser,
    parse_colab_usage,
    resolve_gpu_candidates,
    summarize_media_dir,
    validate_vpack_zip,
)


def _write_dummy_wav(path: Path, samples: int = 2400, sr: int = 24000) -> None:
    data_bytes = b"\x00\x00" * samples
    header = struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF",
        36 + len(data_bytes),
        b"WAVE",
        b"fmt ",
        16,
        1,
        1,
        sr,
        sr * 2,
        2,
        16,
        b"data",
        len(data_bytes),
    )
    path.write_bytes(header + data_bytes)


class ForgeTests(unittest.TestCase):
    def test_text_normalization_and_cer(self) -> None:
        self.assertEqual(normalize_cn_text("<|zh|><|Speech|>2026年，第15章！"), "二零二六年,第十五章!")
        self.assertEqual(normalize_cn_text("增长了35.2%，真棒。"), "增长了百分之三十五点二,真棒.")
        self.assertTrue(has_disallowed_latin("我和cc写代码"))
        self.assertFalse(has_disallowed_latin("今天天气真不错。"))
        self.assertAlmostEqual(compute_cer("今天天气真不错。", "今天天气真不错！"), 0.0)
        self.assertAlmostEqual(compute_cer("今天天气", "今天天晴"), 0.25)

    def test_text_to_baker_token_ids(self) -> None:
        from unittest import mock

        token2id = {
            " ": 0,
            "_": 1,
            ",": 2,
            ".": 3,
            "jin1": 10,
            "tian1": 11,
            "hao3": 12,
        }
        try:
            import jieba  # noqa: F401
            import pypinyin  # noqa: F401
        except ImportError:
            # Local Mac venv intentionally stays slim; test tokenizer mapping with mocked jieba/pypinyin.
            fake_jieba = mock.MagicMock(cut=lambda s: ["今天", "好", "."])
            fake_pypinyin = mock.MagicMock(
                Style=mock.MagicMock(TONE3=8),
                lazy_pinyin=lambda segs, **kw: ["jin1", "tian1", "hao3", "."],
                load_phrases_dict=lambda d: None,
            )
            with mock.patch.dict("sys.modules", {"jieba": fake_jieba, "pypinyin": fake_pypinyin}):
                ids, oov = text_to_baker_token_ids("今天好。", token2id, intersperse_blank=True)
        else:
            ids, oov = text_to_baker_token_ids("今天好。", token2id, intersperse_blank=True)

        self.assertEqual(oov, [])
        self.assertEqual(ids, [1, 10, 1, 11, 1, 12, 1, 3, 1])

    def test_parse_and_assert_colab_usage(self) -> None:
        zero_txt = "Current balance: 184.37 compute units\nUsage rate: 0.00/hr\nActive assignments: 0\n"
        parsed = assert_billing_zero(zero_txt)
        self.assertEqual(parsed["balance"], 184.37)
        self.assertEqual(parsed["usage_rate"], 0.0)
        self.assertEqual(parsed["active_assignments"], 0)

        active_txt = "Current balance: 180.00 compute units\nUsage rate: 5.56/hr\nActive assignments: 1\n"
        self.assertEqual(parse_colab_usage(active_txt)["active_assignments"], 1)
        with self.assertRaises(RuntimeError):
            assert_billing_zero(active_txt)

    def test_validate_vpack_zip(self) -> None:
        with tempfile.TemporaryDirectory() as tmpd:
            td = Path(tmpd)
            manifest = td / "manifest.json"
            onnx = td / "model-steps-3.onnx"
            wav = td / "preview_24k.wav"
            manifest.write_text(json.dumps({"schemaVersion": 1, "voiceId": "demo"}), encoding="utf-8")
            onnx.write_bytes(b"0" * 1_500_000)
            _write_dummy_wav(wav)

            good = td / "good.vpack"
            with zipfile.ZipFile(good, "w", compression=zipfile.ZIP_STORED) as zf:
                zf.write(manifest, "manifest.json")
                zf.write(onnx, "model-steps-3.onnx")
                zf.write(wav, "preview_24k.wav")
            parsed = validate_vpack_zip(good)
            self.assertEqual(parsed["voiceId"], "demo")

            bad_traversal = td / "bad.vpack"
            with zipfile.ZipFile(bad_traversal, "w") as zf:
                zf.writestr("../evil.txt", "x")
            with self.assertRaises(ValueError):
                validate_vpack_zip(bad_traversal)

    def test_summarize_media_dir(self) -> None:
        with tempfile.TemporaryDirectory() as tmpd:
            td = Path(tmpd)
            (td / "a.m4a").write_bytes(b"12345")
            (td / "filter_report.json").write_text(
                json.dumps({"summary": {"final_duration_min": 48.02}}),
                encoding="utf-8",
            )
            res = summarize_media_dir(td)
            self.assertEqual(res["file_count"], 1)
            self.assertEqual(res["estimated_duration_min"], 48.02)

    def test_gpu_polling_candidates_and_parser_defaults(self) -> None:
        self.assertEqual(resolve_gpu_candidates("L4_OR_A100"), ["L4", "A100"])
        self.assertEqual(resolve_gpu_candidates("L4"), ["L4"])
        self.assertEqual(resolve_gpu_candidates("A100"), ["A100"])
        with self.assertRaises(ValueError):
            resolve_gpu_candidates("T4")

        args = build_parser().parse_args(
            [
                "train",
                "--voice-id",
                "v1",
                "--input-dir",
                "/tmp/in",
                "--display-name",
                "测试",
            ]
        )
        self.assertEqual(args.gpu, "L4_OR_A100")
        self.assertEqual(args.gpu_retry_interval, 20)
        self.assertEqual(args.pipeline, "distill")
        self.assertEqual(args.distill_count, 1600)
        self.assertEqual(args.epochs, 120)
        self.assertEqual(args.batch_size, 32)

        w_args = build_parser().parse_args(
            [
                "watch",
                "--voice-id",
                "v1",
                "--session",
                "vf_v1",
            ]
        )
        self.assertEqual(w_args.command, "watch")
        self.assertEqual(w_args.session, "vf_v1")
        self.assertEqual(w_args.pipeline, "distill")

    def test_clean_candidate_sentence(self) -> None:
        self.assertEqual(clean_candidate_sentence("第一章 天地初开，万物复苏，风雨欲来。"), "")
        self.assertEqual(clean_candidate_sentence("她看了一眼手机屏幕显示12345，心里咯噔一下。"), "")
        self.assertEqual(clean_candidate_sentence("“他转身望向远方连绵起伏的群山，心中涌起一阵说不清的感慨！”"), "他转身望向远方连绵起伏的群山，心中涌起一阵说不清的感慨！")


if __name__ == "__main__":
    unittest.main()
