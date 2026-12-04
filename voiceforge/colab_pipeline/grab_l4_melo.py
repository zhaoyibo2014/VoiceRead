#!/usr/bin/env python3
"""Concurrent wall-clock L4 grabber (strictly L4, never T4, stops extras immediately)."""
import concurrent.futures
import os
import subprocess
import sys
import threading
import time

COLAB = os.path.expanduser("~/.local/bin/colab")
PREFIX = sys.argv[1] if len(sys.argv) > 1 else "vf-l4-melo"
MAX_ROUNDS = int(sys.argv[2]) if len(sys.argv) > 2 else 20
INTERVAL_SEC = float(sys.argv[3]) if len(sys.argv) > 3 else 8.0

env = os.environ.copy()
env["COLAB_CLI_ASSIGN_RETRIES"] = "0"

stop_flag = threading.Event()
lock = threading.Lock()
winners: list[str] = []


def try_once(idx: int) -> None:
    if stop_flag.is_set():
        return
    sess = f"{PREFIX}-{idx:02d}"
    print(f"[{time.strftime('%H:%M:%S')}] Requesting L4 session {sess}...", flush=True)
    try:
        p = subprocess.run(
            [COLAB, "new", "--gpu", "L4", "-s", sess],
            env=env,
            capture_output=True,
            text=True,
            timeout=120,
        )
        out = (p.stdout + "\n" + p.stderr).strip()
        if p.returncode == 0:
            with lock:
                winners.append(sess)
                is_first = len(winners) == 1
                stop_flag.set()
            if is_first:
                print(f"[{time.strftime('%H:%M:%S')}] WON L4: {sess}\n{out}", flush=True)
            else:
                print(f"[{time.strftime('%H:%M:%S')}] Redundant L4 {sess}, stopping immediately...", flush=True)
                subprocess.run([COLAB, "stop", "-s", sess], capture_output=True, timeout=60)
        else:
            last = out.splitlines()[-1] if out else f"rc={p.returncode}"
            print(f"[{time.strftime('%H:%M:%S')}] {sess} failed: {last[:140]}", flush=True)
    except Exception as e:
        print(f"[{time.strftime('%H:%M:%S')}] {sess} err: {e}", flush=True)


def main() -> None:
    futs = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=MAX_ROUNDS) as ex:
        for i in range(1, MAX_ROUNDS + 1):
            if stop_flag.is_set():
                break
            futs.append(ex.submit(try_once, i))
            for _ in range(int(INTERVAL_SEC * 2)):
                if stop_flag.is_set():
                    break
                time.sleep(0.5)
        for f in futs:
            f.result()

    if not winners:
        print("NO_L4_WON", flush=True)
        sys.exit(1)

    primary = winners[0]
    for extra in winners[1:]:
        subprocess.run([COLAB, "stop", "-s", extra], capture_output=True, timeout=60)
    print(f"PRIMARY_L4_SESSION={primary}", flush=True)


if __name__ == "__main__":
    main()
