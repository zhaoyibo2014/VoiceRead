#!/usr/bin/env python3
"""2-min keepalive + HTTP log download + self-contained chunk sync for any voice_id."""
import os
import re
import subprocess
import sys
import tarfile
from pathlib import Path

COLAB = os.path.expanduser("~/.local/bin/colab")
SESS = sys.argv[1]
VOICE_ID = sys.argv[2]
REMOTE_WORK = sys.argv[3] if len(sys.argv) > 3 else f"/content/distill_{VOICE_ID}"

LOCAL_ROOT = Path(os.environ.get("VOICEFORGE_DATA_DIR", str(Path(__file__).resolve().parents[3] / "voiceforge_data"))) / "output" / VOICE_ID / "distill_corpus_24k"
LOG_DST = LOCAL_ROOT / "_stage" / "distill_remote.log"
CHUNKS_LOCAL = LOCAL_ROOT / "_chunks"
CHUNKS_LOCAL.mkdir(parents=True, exist_ok=True)
LOG_DST.parent.mkdir(parents=True, exist_ok=True)

# 1. Kernel keepalive (strict 35s timeout)
try:
    kp = subprocess.run(
        [COLAB, "exec", "-s", SESS, "--timeout", "20"],
        input='print("KA_OK")\n',
        capture_output=True,
        text=True,
        timeout=35,
    )
    out = (kp.stdout or kp.stderr).strip()
    print("KEEPALIVE:", out.splitlines()[-1][:80] if out else "OK", flush=True)
except Exception as e:
    print("KEEPALIVE_WARN:", e, flush=True)

# 2. Download log via HTTP
subprocess.run(
    [COLAB, "download", "-s", SESS, f"{REMOTE_WORK}/distill.log", str(LOG_DST)],
    check=True,
    timeout=60,
)
text = LOG_DST.read_text(errors="replace")
dl_lines = [l for l in text.splitlines() if "[Distill-DL]" in l]
print("LATEST:", dl_lines[-1] if dl_lines else (text.splitlines()[-1] if text.splitlines() else "starting up..."), flush=True)

# 3. Parse packed chunks & pull any missing locally (unless --no-chunks)
skip_chunks = "--no-chunks" in sys.argv
chunks = sorted(set(re.findall(r"(chunk_dl_\d+\.tar\.gz)", text)))
pulled = []
if not skip_chunks:
    for fn in chunks:
        dest = CHUNKS_LOCAL / fn
        if dest.exists() and dest.stat().st_size > 1000:
            try:
                with tarfile.open(dest, "r:gz") as tf:
                    _ = tf.getnames()
                continue
            except Exception:
                dest.unlink(missing_ok=True)
        part = CHUNKS_LOCAL / (fn + ".part")
        part.unlink(missing_ok=True)
        try:
            subprocess.run(
                [COLAB, "download", "-s", SESS, f"{REMOTE_WORK}/output/chunks/{fn}", str(part)],
                check=True,
                timeout=300,
            )
            with tarfile.open(part, "r:gz") as tf:
                n = len(tf.getnames())
            part.replace(dest)
            pulled.append(f"{fn}({n-1}wav,{dest.stat().st_size/(1024*1024):.1f}MB)")
        except Exception as e:
            part.unlink(missing_ok=True)
            print(f"PULL_WARN {fn}: {e}", flush=True)
            break

local_dl = sorted(CHUNKS_LOCAL.glob("chunk_dl_*.tar.gz"))
print(f"CHUNKS_LOCAL={len(local_dl)}/{len(chunks)} NEW_PULLED={pulled}", flush=True)
if "DL_DONE!" in text:
    print("STATUS=DONE", flush=True)
elif "Traceback (most recent call last):" in text:
    print("STATUS=ERROR", flush=True)
    for line in text.splitlines()[-15:]:
        print("  ERR:", line, flush=True)
else:
    print("STATUS=RUNNING", flush=True)
