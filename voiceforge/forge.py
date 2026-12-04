#!/usr/bin/env python3
"""Mac-side headless orchestrator for VoiceForge Colab training & LAN .vpack distribution."""

from __future__ import annotations

import argparse
import functools
import http.server
import json
import os
import re
import shutil
import signal
import socket
import socketserver
import subprocess
import sys
import tarfile
import tempfile
import zipfile
from pathlib import Path
from typing import Any

_REPO_ROOT = Path(__file__).resolve().parent.parent
if str(_REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT))

SUPPORTED_MEDIA_EXTS = {".m4a", ".mp4", ".mov", ".mp3", ".wav", ".flac", ".aac", ".ogg"}
DEFAULT_COLAB_BIN = os.environ.get("COLAB_BIN", str(Path.home() / ".local/bin/colab"))


def resolve_colab_bin(explicit: str | None = None) -> str:
    cand = explicit or DEFAULT_COLAB_BIN
    if Path(cand).is_file():
        return cand
    found = shutil.which("colab")
    if found:
        return found
    raise FileNotFoundError(f"colab CLI not found at {cand} or PATH")


def parse_colab_usage(text: str) -> dict[str, Any]:
    """Parse `colab usage` output into structured fields."""
    bal_m = re.search(r"Current balance:\s*([0-9.]+)", text)
    rate_m = re.search(r"Usage rate:\s*([0-9.]+)/hr", text)
    act_m = re.search(r"Active assignments:\s*(\d+)", text)
    return {
        "balance": float(bal_m.group(1)) if bal_m else None,
        "usage_rate": float(rate_m.group(1)) if rate_m else None,
        "active_assignments": int(act_m.group(1)) if act_m else None,
        "raw": text.strip(),
    }


def assert_billing_zero(text: str) -> dict[str, Any]:
    info = parse_colab_usage(text)
    if info["usage_rate"] is None or info["active_assignments"] is None:
        raise RuntimeError(f"Could not parse colab usage output:\n{text}")
    if info["usage_rate"] > 0.0 or info["active_assignments"] > 0:
        raise RuntimeError(
            f"Colab billing NOT stopped! usage_rate={info['usage_rate']}/hr, "
            f"active_assignments={info['active_assignments']}"
        )
    return info


def validate_vpack_zip(vpack_path: Path) -> dict[str, Any]:
    """Validate .vpack archive integrity, path traversal safety, manifest, ONNX, and WAV."""
    if not vpack_path.is_file():
        raise FileNotFoundError(f"Missing .vpack: {vpack_path}")
    with zipfile.ZipFile(vpack_path, "r") as zf:
        names = zf.namelist()
        for name in names:
            if name.startswith("/") or ".." in Path(name).parts:
                raise ValueError(f"Unsafe zip entry path: {name}")
        for req in ("manifest.json", "model-steps-3.onnx", "preview_24k.wav"):
            if req not in names:
                raise ValueError(f".vpack missing required file: {req}")
        manifest = json.loads(zf.read("manifest.json").decode("utf-8"))
        if int(manifest.get("schemaVersion", 0)) < 1 or not manifest.get("voiceId"):
            raise ValueError(f"Invalid manifest.json in {vpack_path}: {manifest}")
        onnx_info = zf.getinfo("model-steps-3.onnx")
        if onnx_info.file_size < 1_000_000:
            raise ValueError(f"Suspiciously small ONNX in .vpack: {onnx_info.file_size} bytes")
        wav_head = zf.read("preview_24k.wav")[:4]
        if wav_head != b"RIFF":
            raise ValueError("preview_24k.wav does not start with RIFF header")
    return manifest


def summarize_media_dir(input_dir: Path) -> dict[str, Any]:
    """Summarize raw audio/video files in input_dir without modifying them."""
    if not input_dir.is_dir():
        raise FileNotFoundError(f"Input directory not found: {input_dir}")
    media_files = sorted(
        p for p in input_dir.iterdir() if p.is_file() and p.suffix.lower() in SUPPORTED_MEDIA_EXTS
    )
    total_bytes = sum(p.stat().st_size for p in media_files)
    duration_min: float | None = None

    filter_report = input_dir / "filter_report.json"
    if filter_report.is_file():
        try:
            rep = json.loads(filter_report.read_text(encoding="utf-8"))
            dur = rep.get("summary", {}).get("final_duration_min")
            if isinstance(dur, (int, float)):
                duration_min = float(dur)
        except Exception:
            pass

    if duration_min is None and media_files:
        # Try PyAV if available in local venv
        try:
            import av  # type: ignore

            tot_sec = 0.0
            for p in media_files:
                with av.open(str(p)) as container:
                    if container.duration:
                        tot_sec += float(container.duration) / float(av.time_base)
            duration_min = round(tot_sec / 60.0, 2)
        except Exception:
            duration_min = None

    return {
        "input_dir": str(input_dir),
        "file_count": len(media_files),
        "total_size_mb": round(total_bytes / 1024 / 1024, 2),
        "estimated_duration_min": duration_min,
        "files": [p.name for p in media_files],
    }


def _run_cmd(cmd: list[str], stream: bool = True, check: bool = True) -> subprocess.CompletedProcess[str]:
    if stream:
        proc = subprocess.run(cmd, text=True)
        if check and proc.returncode != 0:
            raise subprocess.CalledProcessError(proc.returncode, cmd)
        return proc
    return subprocess.run(cmd, text=True, capture_output=True, check=check)


def _exec_remote_py(
    colab_bin: str,
    session: str,
    code: str,
    timeout: float = 30,
    wall_timeout: float = 90.0,
    capture_output: bool = False,
    retries: int = 4,
) -> subprocess.CompletedProcess[str]:
    import time

    last_err: Exception | None = None
    for attempt in range(1, retries + 1):
        try:
            proc = subprocess.run(
                [colab_bin, "exec", "-s", session, "--timeout", str(timeout)],
                input=code,
                text=True,
                capture_output=capture_output,
                timeout=wall_timeout,
            )
            if proc.returncode == 0:
                return proc
            err_tail = (proc.stderr or proc.stdout or "")[-500:] if capture_output else ""
            last_err = RuntimeError(f"Remote colab exec failed (exit {proc.returncode}) {err_tail}")
        except subprocess.TimeoutExpired as exc:
            last_err = exc
        if attempt < retries:
            print(f"[Forge] Remote exec retry {attempt}/{retries - 1} in 6s...", flush=True)
            time.sleep(6)
    raise RuntimeError(f"Remote colab exec failed after {retries} attempts: {last_err}")


def _pack_tar(src_dir: Path, out_tar: Path, filter_exts: set[str] | None = None, arc_prefix: str = ".") -> None:
    with tarfile.open(out_tar, "w") as tf:
        for p in sorted(src_dir.iterdir()):
            if not p.is_file():
                continue
            if p.name.startswith("."):
                continue
            if filter_exts is not None and p.suffix.lower() not in filter_exts:
                continue
            tf.add(p, arcname=f"{arc_prefix}/{p.name}")


def resolve_gpu_candidates(gpu_pref: str) -> list[str]:
    """Return ordered list of allowed GPU types (L4 / A100 only; T4 intentionally excluded)."""
    if gpu_pref == "L4_OR_A100":
        return ["L4", "A100"]
    if gpu_pref in ("L4", "A100"):
        return [gpu_pref]
    raise ValueError(f"Unsupported GPU preference: {gpu_pref}")


def _provision_gpu_with_polling(
    colab_bin: str,
    session: str,
    gpu_pref: str,
    retry_interval: int = 20,
) -> str:
    """Poll L4 / A100 assignment every retry_interval seconds until allocated."""
    import time

    candidates = resolve_gpu_candidates(gpu_pref)
    env = {
        **os.environ,
        "COLAB_CLI_ASSIGN_RETRIES": "0",
        "COLAB_CLI_RETRY_BACKOFF": "0",
    }
    round_idx = 0
    while True:
        round_idx += 1
        last_msg = ""
        for gpu in candidates:
            print(f"[Forge] Requesting GPU={gpu} for session '{session}' (round {round_idx})...", flush=True)
            proc = subprocess.run(
                [colab_bin, "new", "-s", session, "--gpu", gpu],
                env=env,
                text=True,
                capture_output=True,
            )
            if proc.returncode == 0:
                out_tail = (proc.stdout or "").strip()
                if out_tail:
                    print(out_tail, flush=True)
                print(f"[Forge] Allocated {gpu} for session '{session}' on round {round_idx}.", flush=True)
                return gpu
            err = (proc.stderr or proc.stdout or "").strip().splitlines()
            last_msg = err[-1] if err else f"exit={proc.returncode}"
            print(f"[Forge] {gpu} unavailable ({last_msg}).", flush=True)
        print(
            f"[Forge] Waiting {retry_interval}s before retrying {'/'.join(candidates)}...",
            flush=True,
        )
        time.sleep(max(1, retry_interval))


def _stop_and_verify(colab_bin: str, session: str) -> None:
    print(f"[Forge] Stopping Colab session '{session}'...", flush=True)
    subprocess.run([colab_bin, "stop", "-s", session], check=False)
    usage_res = subprocess.run([colab_bin, "usage"], text=True, capture_output=True)
    print(usage_res.stdout.strip(), flush=True)
    try:
        assert_billing_zero(usage_res.stdout)
    except RuntimeError:
        # Retry stopping all listed sessions matching vf_ or session name
        sess_res = subprocess.run([colab_bin, "sessions"], text=True, capture_output=True)
        print(f"[Forge] Active sessions check:\n{sess_res.stdout}", flush=True)
        subprocess.run([colab_bin, "stop", "-s", session], check=False)
        usage_res2 = subprocess.run([colab_bin, "usage"], text=True, capture_output=True)
        print(usage_res2.stdout.strip(), flush=True)
        assert_billing_zero(usage_res2.stdout)


def cmd_prepare_media(args: argparse.Namespace) -> None:
    info = summarize_media_dir(Path(args.input).resolve())
    print(json.dumps(info, ensure_ascii=False, indent=2))
    if info["file_count"] == 0:
        sys.exit(2)
    if info["estimated_duration_min"] is not None and info["estimated_duration_min"] < 20.0:
        print(
            f"[Warn] Estimated duration {info['estimated_duration_min']} min < 20 min recommended.",
            file=sys.stderr,
        )


def cmd_train(args: argparse.Namespace) -> None:
    colab_bin = resolve_colab_bin(args.colab_bin)
    input_dir = Path(args.input_dir).resolve()
    summary = summarize_media_dir(input_dir)
    if summary["file_count"] == 0:
        raise RuntimeError(f"No supported media files in {input_dir}")

    print(
        f"[Forge] Voice={args.voice_id} ({args.display_name}, {args.gender}) | "
        f"Files={summary['file_count']} ({summary['total_size_mb']} MB, est {summary['estimated_duration_min']} min)",
        flush=True,
    )
    usage_pre = _run_cmd([colab_bin, "usage"], stream=False)
    print(usage_pre.stdout.strip(), flush=True)

    session = args.session or f"vf_{re.sub(r'[^a-zA-Z0-9_]', '_', args.voice_id)[:24]}"
    remote_work = f"/content/voiceforge_work/{args.voice_id}"
    from voiceforge.paths import get_data_dir

    local_out_dir = get_data_dir() / "output" / args.voice_id
    local_out_dir.mkdir(parents=True, exist_ok=True)

    session_started = False

    def _handle_signal(signum, _frame):
        print(f"\n[Forge] Caught signal {signum}, cleaning up Colab session...", flush=True)
        if session_started and not args.keep_session:
            _stop_and_verify(colab_bin, session)
        sys.exit(128 + signum)

    signal.signal(signal.SIGINT, _handle_signal)
    signal.signal(signal.SIGTERM, _handle_signal)

    try:
        if args.resume:
            sess_out = subprocess.run([colab_bin, "sessions"], text=True, capture_output=True).stdout
            if session not in sess_out:
                print(f"[Forge] Session '{session}' not active; polling {args.gpu} VM...", flush=True)
                _provision_gpu_with_polling(colab_bin, session, args.gpu, args.gpu_retry_interval)
                import time as _t
                _t.sleep(8)
            else:
                print(f"[Forge] Resuming existing session '{session}'...", flush=True)
        else:
            _provision_gpu_with_polling(colab_bin, session, args.gpu, args.gpu_retry_interval)
            import time as _t
            _t.sleep(8)
        session_started = True

        # Pack & upload pipeline scripts + raw media in two clean tarballs, then delete local /tmp tars
        pipeline_dir = Path(__file__).resolve().parent / "colab_pipeline"
        with tempfile.TemporaryDirectory(prefix="vf_upload_") as tmpd:
            tmp_path = Path(tmpd)
            pipe_tar = tmp_path / "pipeline.tar"
            media_tar = tmp_path / "raw_media.tar"
            cfg_json = tmp_path / "run_config.json"

            _pack_tar(pipeline_dir, pipe_tar, filter_exts={".py", ".json"})
            _pack_tar(input_dir, media_tar, filter_exts=SUPPORTED_MEDIA_EXTS)
            cfg_json.write_text(
                json.dumps(
                    {
                        "voice_id": args.voice_id,
                        "display_name": args.display_name,
                        "gender": args.gender.upper(),
                        "pipeline": args.pipeline,
                        "distill_count": args.distill_count,
                        "epochs": args.epochs,
                        "batch_size": args.batch_size,
                        "sim_threshold": args.sim_threshold,
                        "cer_threshold": args.cer_threshold,
                        "skip_if_done": bool(args.resume),
                    },
                    ensure_ascii=False,
                ),
                encoding="utf-8",
            )

            _exec_remote_py(
                colab_bin,
                session,
                f"import os; os.makedirs({remote_work!r}, exist_ok=True)\n",
                timeout=60,
            )
            _run_cmd([colab_bin, "upload", "-s", session, str(pipe_tar), f"{remote_work}/pipeline.tar"])
            _run_cmd([colab_bin, "upload", "-s", session, str(cfg_json), f"{remote_work}/run_config.json"])

            need_media_upload = True
            if args.resume:
                chk = _exec_remote_py(
                    colab_bin,
                    session,
                    (
                        f"from pathlib import Path\n"
                        f"d = Path({remote_work!r}) / 'raw_media'\n"
                        f"n = len([p for p in d.iterdir() if p.is_file()]) if d.is_dir() else 0\n"
                        f"print('REMOTE_RAW_COUNT:', n, flush=True)\n"
                    ),
                    timeout=30,
                    wall_timeout=45,
                    capture_output=True,
                )
                for line in chk.stdout.splitlines():
                    if line.startswith("REMOTE_RAW_COUNT:"):
                        remote_n = int(line.split(":", 1)[1].strip())
                        if remote_n >= summary["file_count"]:
                            need_media_upload = False
                            print(f"[Forge] Remote raw_media already has {remote_n} files; skipping upload.", flush=True)
            if need_media_upload:
                _run_cmd([colab_bin, "upload", "-s", session, str(media_tar), f"{remote_work}/raw_media.tar"])

        # Extract tarballs on VM
        extract_code = f"""
import pathlib, tarfile
work = pathlib.Path({remote_work!r})
pipe_dir = work / "pipeline"
raw_dir = work / "raw_media"
pipe_dir.mkdir(parents=True, exist_ok=True)
raw_dir.mkdir(parents=True, exist_ok=True)
with tarfile.open(work / "pipeline.tar", "r") as tf:
    tf.extractall(pipe_dir)
media_tar = work / "raw_media.tar"
if media_tar.exists():
    with tarfile.open(media_tar, "r") as tf:
        tf.extractall(raw_dir)
    media_tar.unlink(missing_ok=True)
(work / "pipeline.tar").unlink(missing_ok=True)
print("Extracted pipeline & raw_media:", len(list(raw_dir.iterdir())), "media files", flush=True)
"""
        _exec_remote_py(colab_bin, session, extract_code, timeout=120)

        # Launch standalone pipeline/run_all_stages.py via shell nohup & (reparented to PID 1, zero zombie risk).
        launch_code = f"""
import json, shlex, subprocess, sys
from pathlib import Path

work = Path({remote_work!r})
log_path = work / "pipeline.log"
status_path = work / "pipeline.status.json"
pid_path = work / "pipeline.pid"
runner = work / "pipeline" / "run_all_stages.py"
status_path.write_text(json.dumps({{"state": "starting", "stage": "init", "error": ""}}), encoding="utf-8")

cmd = (
    f"nohup {{shlex.quote(sys.executable)}} -u {{shlex.quote(str(runner))}} "
    f"--work-dir {{shlex.quote(str(work))}} "
    f"> {{shlex.quote(str(log_path))}} 2>&1 < /dev/null & echo $! > {{shlex.quote(str(pid_path))}}"
)
subprocess.run(["bash", "-c", cmd], check=True)
pid = int(pid_path.read_text().strip())
print("LAUNCHED_PID", pid, flush=True)
"""
        _exec_remote_py(colab_bin, session, launch_code, timeout=30, wall_timeout=60)

        _poll_remote_pipeline(colab_bin, session, remote_work)
        _download_artifacts(
            colab_bin=colab_bin,
            session=session,
            remote_work=remote_work,
            local_out_dir=local_out_dir,
            voice_id=args.voice_id,
            pipeline=args.pipeline,
            include_distill_corpus=(args.pipeline == "distill"),
        )
    finally:
        if session_started and not args.keep_session:
            _stop_and_verify(colab_bin, session)


def _poll_remote_pipeline(colab_bin: str, session: str, remote_work: str) -> None:
    import time

    offset = 0
    consecutive_poll_failures = 0
    while True:
        poll_code = f"""
import json, os
from pathlib import Path
work = Path({remote_work!r})
log_p = work / "pipeline.log"
stat_p = work / "pipeline.status.json"
pid_p = work / "pipeline.pid"
offset = {offset}
chunk = ""
new_offset = offset
has_more = False
if log_p.exists():
    data = log_p.read_bytes()
    if len(data) > offset:
        end_pos = min(len(data), offset + 65536)
        chunk = data[offset:end_pos].decode("utf-8", errors="replace")
        new_offset = end_pos
        has_more = end_pos < len(data)
status = json.loads(stat_p.read_text(encoding="utf-8")) if stat_p.exists() else {{"state": "unknown"}}
pid = int(pid_p.read_text().strip()) if pid_p.exists() else None
alive = False
if pid:
    try:
        os.kill(pid, 0)
        stat_file = Path(f"/proc/{{pid}}/stat")
        if stat_file.exists():
            txt = stat_file.read_text()
            proc_state = txt[txt.rfind(")") + 2 : txt.rfind(")") + 3]
            alive = (proc_state != "Z")
        else:
            alive = False
    except OSError:
        alive = False
print("VF_POLL_JSON:" + json.dumps({{"offset": new_offset, "has_more": has_more, "status": status, "alive": alive, "chunk": chunk}}, ensure_ascii=False), flush=True)
"""
        try:
            res = _exec_remote_py(colab_bin, session, poll_code, timeout=30, wall_timeout=60, capture_output=True)
            consecutive_poll_failures = 0
        except Exception as poll_exc:
            consecutive_poll_failures += 1
            print(f"[Forge] Transient poll issue ({consecutive_poll_failures}/6): {poll_exc}", flush=True)
            if consecutive_poll_failures >= 6:
                raise
            time.sleep(20)
            continue

        payload = None
        for line in res.stdout.splitlines():
            if line.startswith("VF_POLL_JSON:"):
                payload = json.loads(line[len("VF_POLL_JSON:"):])
        if payload is None:
            time.sleep(20)
            continue
        offset = int(payload["offset"])
        if payload.get("chunk"):
            print(payload["chunk"], end="", flush=True)
        st = payload.get("status", {})
        state = st.get("state")
        if state == "done":
            return
        if state == "failed":
            raise RuntimeError(f"Colab pipeline failed: {st.get('error')}")
        if not payload.get("alive") and state not in ("done", "failed"):
            raise RuntimeError(f"Remote pipeline process exited unexpectedly (status={st})")
        if not payload.get("has_more"):
            time.sleep(20)


def _safe_extract_tar_gz(tar_path: Path, dest_dir: Path) -> None:
    dest_dir.mkdir(parents=True, exist_ok=True)
    with tarfile.open(tar_path, "r:gz") as tf:
        for member in tf.getmembers():
            member_path = Path(member.name)
            if member_path.is_absolute() or ".." in member_path.parts:
                raise ValueError(f"Unsafe tar member path: {member.name}")
        tf.extractall(dest_dir)


def _download_artifacts(
    colab_bin: str,
    session: str,
    remote_work: str,
    local_out_dir: Path,
    voice_id: str,
    pipeline: str,
    include_distill_corpus: bool,
) -> None:
    local_out_dir.mkdir(parents=True, exist_ok=True)
    artifacts = [
        (f"{remote_work}/stage5/{voice_id}.vpack", local_out_dir / f"{voice_id}.vpack"),
        (f"{remote_work}/stage5/eval_report.json", local_out_dir / "eval_report.json"),
        (f"{remote_work}/stage3/funnel_report.json", local_out_dir / "funnel_report.json"),
        (f"{remote_work}/stage5/preview_24k.wav", local_out_dir / "preview_24k.wav"),
    ] + [
        (f"{remote_work}/stage5/eval_sample_{i:02d}.wav", local_out_dir / f"eval_sample_{i:02d}.wav")
        for i in range(1, 6)
    ]
    if pipeline == "distill":
        artifacts.extend(
            [
                (f"{remote_work}/stage3/teacher_ref.wav", local_out_dir / "teacher_ref.wav"),
                (f"{remote_work}/stage3/teacher_ref.json", local_out_dir / "teacher_ref.json"),
                (f"{remote_work}/stage3/teacher_sample_01.wav", local_out_dir / "teacher_sample_01.wav"),
            ]
        )

    if include_distill_corpus:
        pack_code = f"""
import tarfile
from pathlib import Path

work = Path({remote_work!r})
archive = work / {f"distill_corpus_{voice_id}.tar.gz"!r}
rel_items = [
    "stage3/clips",
    "stage3/train_manifest.jsonl",
    "stage3/valid_manifest.jsonl",
    "stage3/funnel_report.json",
    "stage3/teacher_ref.wav",
    "stage3/teacher_ref.json",
    "stage3/teacher_sample_01.wav",
    "stage2/speaker_centroid.npy",
    "stage2/ref_candidates.json",
]
with tarfile.open(archive, "w:gz") as tf:
    for rel in rel_items:
        p = work / rel
        if p.exists():
            tf.add(p, arcname=rel)
print("PACKED_CORPUS_MB", round(archive.stat().st_size / 1024 / 1024, 2), flush=True)
"""
        print(f"[Forge] Packing remote distilled corpus archive...", flush=True)
        _exec_remote_py(colab_bin, session, pack_code, timeout=300, wall_timeout=320)
        artifacts.append(
            (
                f"{remote_work}/distill_corpus_{voice_id}.tar.gz",
                local_out_dir / f"distill_corpus_{voice_id}.tar.gz",
            )
        )

    for r_path, l_path in artifacts:
        print(f"[Forge] Downloading {Path(r_path).name} -> {l_path}", flush=True)
        _run_cmd([colab_bin, "download", "-s", session, r_path, str(l_path)])

    if include_distill_corpus:
        tar_local = local_out_dir / f"distill_corpus_{voice_id}.tar.gz"
        extract_dir = local_out_dir / "distill_corpus"
        print(f"[Forge] Extracting {tar_local.name} -> {extract_dir}", flush=True)
        _safe_extract_tar_gz(tar_local, extract_dir)

    manifest = validate_vpack_zip(local_out_dir / f"{voice_id}.vpack")
    print(f"[Forge] Verified .vpack manifest: {json.dumps(manifest, ensure_ascii=False)}", flush=True)


def cmd_watch(args: argparse.Namespace) -> None:
    """Attach to an existing Colab session without EVER calling colab stop."""
    colab_bin = resolve_colab_bin(args.colab_bin)
    session = args.session or f"vf_{re.sub(r'[^a-zA-Z0-9_]', '_', args.voice_id)[:24]}"
    remote_work = f"/content/voiceforge_work/{args.voice_id}"
    from voiceforge.paths import get_data_dir

    local_out_dir = get_data_dir() / "output" / args.voice_id

    sess_out = subprocess.run([colab_bin, "sessions"], text=True, capture_output=True).stdout
    if session not in sess_out:
        raise RuntimeError(f"Colab session '{session}' is not active:\n{sess_out}")
    print(f"[Forge] Watching active session '{session}' (non-stopping mode)...", flush=True)

    _poll_remote_pipeline(colab_bin, session, remote_work)
    _download_artifacts(
        colab_bin=colab_bin,
        session=session,
        remote_work=remote_work,
        local_out_dir=local_out_dir,
        voice_id=args.voice_id,
        pipeline=args.pipeline,
        include_distill_corpus=(args.pipeline == "distill"),
    )
    print(f"[Forge] Session '{session}' intentionally left active awaiting user approval.", flush=True)


def _get_lan_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"


def cmd_serve_lan(args: argparse.Namespace) -> None:
    vpack_path = Path(args.vpack).resolve()
    validate_vpack_zip(vpack_path)
    ip = _get_lan_ip()
    url = f"http://{ip}:{args.port}/{vpack_path.name}"
    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(vpack_path.parent))
    with socketserver.TCPServer(("0.0.0.0", args.port), handler) as httpd:
        print(f"[Forge] Serving {vpack_path.name} at:\n  {url}", flush=True)
        print("[Forge] Press Ctrl+C to stop.", flush=True)
        try:
            httpd.serve_forever()
        except KeyboardInterrupt:
            print("\n[Forge] LAN server stopped.")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="VoiceForge Colab headless trainer & LAN server")
    parser.add_argument("--colab-bin", default=None, help="Path to colab CLI binary")
    sub = parser.add_subparsers(dest="command", required=True)

    p_prep = sub.add_parser("prepare-media", help="Inspect local raw_media directory")
    p_prep.add_argument("--input", required=True)
    p_prep.add_argument("--voice-id", required=True)
    p_prep.set_defaults(func=cmd_prepare_media)

    p_train = sub.add_parser("train", help="Run full Stage 0-5 Colab GPU fine-tuning")
    p_train.add_argument("--voice-id", required=True)
    p_train.add_argument("--input-dir", required=True)
    p_train.add_argument("--display-name", required=True)
    p_train.add_argument("--gender", default="FEMALE", choices=["FEMALE", "MALE", "female", "male"])
    p_train.add_argument("--gpu", default="L4_OR_A100", choices=["L4_OR_A100", "L4", "A100"])
    p_train.add_argument("--gpu-retry-interval", type=int, default=20)
    p_train.add_argument("--pipeline", default="distill", choices=["distill", "direct"])
    p_train.add_argument("--distill-count", type=int, default=1600)
    p_train.add_argument("--session", default=None)
    p_train.add_argument("--epochs", type=int, default=120)
    p_train.add_argument("--batch-size", type=int, default=32)
    p_train.add_argument("--sim-threshold", type=float, default=0.70)
    p_train.add_argument("--cer-threshold", type=float, default=0.05)
    p_train.add_argument("--resume", action="store_true")
    p_train.add_argument("--keep-session", action="store_true")
    p_train.set_defaults(func=cmd_train)

    p_watch = sub.add_parser("watch", help="Watch active Colab session without stopping it on exit")
    p_watch.add_argument("--voice-id", required=True)
    p_watch.add_argument("--session", default=None)
    p_watch.add_argument("--pipeline", default="distill", choices=["distill", "direct"])
    p_watch.set_defaults(func=cmd_watch)

    p_lan = sub.add_parser("serve-lan", help="Serve .vpack over LAN HTTP for phone import")
    p_lan.add_argument("--vpack", required=True)
    p_lan.add_argument("--port", type=int, default=8765)
    p_lan.set_defaults(func=cmd_serve_lan)
    return parser


def main() -> None:
    parser = build_parser()
    args = parser.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
