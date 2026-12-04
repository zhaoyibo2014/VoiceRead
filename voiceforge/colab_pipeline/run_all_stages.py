#!/usr/bin/env python3
"""Remote Stage 0-5 coordinator executed inside the Colab VM."""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
import time
import traceback
from pathlib import Path


def set_status(status_path: Path, state: str, stage: str, error: str = "") -> None:
    payload = {"state": state, "stage": stage, "error": error, "ts": time.time()}
    status_path.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")


def run_stage(status_path: Path, pipe_dir: Path, script_name: str, extra_args: list[str]) -> None:
    set_status(status_path, "running", script_name)
    cmd = [sys.executable, "-u", str(pipe_dir / script_name), *extra_args]
    print(f"\n=== RUNNING {script_name} ===", flush=True)
    subprocess.run(cmd, check=True)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--work-dir", required=True)
    parser.add_argument("--assets-dir", default="/content/voiceforge_assets")
    parser.add_argument("--icefall-dir", default="/content/icefall")
    args = parser.parse_args()

    work = Path(args.work_dir)
    cfg = json.loads((work / "run_config.json").read_text(encoding="utf-8"))
    pipe = work / "pipeline"
    assets = Path(args.assets_dir)
    icefall = Path(args.icefall_dir)
    status_path = work / "pipeline.status.json"
    skip_flag = ["--skip-if-done"] if cfg.get("skip_if_done") else []

    try:
        run_stage(
            status_path,
            pipe,
            "stage0_setup.py",
            ["--work-dir", str(work), "--assets-dir", str(assets), "--icefall-dir", str(icefall), *skip_flag],
        )
        run_stage(
            status_path,
            pipe,
            "stage1_separate_denoise.py",
            ["--raw-dir", str(work / "raw_media"), "--out-dir", str(work / "stage1"), *skip_flag],
        )
        run_stage(
            status_path,
            pipe,
            "stage2_vad_cluster.py",
            [
                "--stage1-dir",
                str(work / "stage1"),
                "--out-dir",
                str(work / "stage2"),
                "--assets-dir",
                str(assets),
                "--raw-dir",
                str(work / "raw_media"),
                "--sim-threshold",
                str(cfg["sim_threshold"]),
                *skip_flag,
            ],
        )

        pipeline_mode = cfg.get("pipeline", "distill")
        if pipeline_mode == "distill":
            last_stage = "stage3_distill_teacher.py"
            run_stage(
                status_path,
                pipe,
                last_stage,
                [
                    "--stage1-dir",
                    str(work / "stage1"),
                    "--stage2-dir",
                    str(work / "stage2"),
                    "--out-dir",
                    str(work / "stage3"),
                    "--assets-dir",
                    str(assets),
                    "--candidates-json",
                    str(pipe / "distill_candidates.json"),
                    "--target-count",
                    str(cfg.get("distill_count", 1600)),
                    *skip_flag,
                ],
            )
            funnel = json.loads((work / "stage3" / "funnel_report.json").read_text(encoding="utf-8"))
            kept_min = float(funnel.get("stage3_kept_duration_min", 0.0))
            if kept_min < 40.0:
                raise RuntimeError(f"LOW_DISTILL_CORPUS_MIN={kept_min}")
        else:
            last_stage = "stage3_dual_asr_qc.py"
            run_stage(
                status_path,
                pipe,
                last_stage,
                [
                    "--stage1-dir",
                    str(work / "stage1"),
                    "--stage2-dir",
                    str(work / "stage2"),
                    "--out-dir",
                    str(work / "stage3"),
                    "--assets-dir",
                    str(assets),
                    "--cer-threshold",
                    str(cfg["cer_threshold"]),
                    *skip_flag,
                ],
            )
            funnel = json.loads((work / "stage3" / "funnel_report.json").read_text(encoding="utf-8"))
            kept_min = float(funnel.get("stage3_kept_duration_min", 0.0))
            if kept_min < 12.0:
                raise RuntimeError(f"LOW_CORPUS_MIN={kept_min}")

        set_status(status_path, "done", last_stage)
        print("\n=== DATA PREP & DISTILL STAGES COMPLETE (Stage 0-3) ===", flush=True)
    except Exception as exc:
        tb = traceback.format_exc()
        print(tb, flush=True)
        set_status(status_path, "failed", "error", f"{type(exc).__name__}: {exc}")
        sys.exit(1)


if __name__ == "__main__":
    main()
