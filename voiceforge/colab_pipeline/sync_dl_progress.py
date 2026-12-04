#!/usr/bin/env python3
"""3-min keepalive + log download + self-contained chunk sync for online double-lock refill."""
import os, re, subprocess, sys, tarfile
from pathlib import Path

_VF_ROOT = Path(__file__).resolve().parent.parent
if str(_VF_ROOT) not in sys.path:
    sys.path.insert(0, str(_VF_ROOT))
from paths import get_voice_root

COLAB = os.path.expanduser("~/.local/bin/colab")
SESS = sys.argv[1] if len(sys.argv) > 1 else "vf-l4-session"
V3 = get_voice_root() / "distill_corpus_v3_refA_24k"
LOG_DST = V3 / "_dl_stage" / "distill_dl_remote.log"
CHUNKS_LOCAL = V3 / "_dl_chunks"
CHUNKS_LOCAL.mkdir(parents=True, exist_ok=True)
LOG_DST.parent.mkdir(parents=True, exist_ok=True)

# 1. Kernel keepalive (strict 35s timeout)
try:
    kp = subprocess.run([COLAB, "exec", "-s", SESS, "--timeout", "20"], input='print("KA_OK")\n', capture_output=True, text=True, timeout=35)
    print("KEEPALIVE:", (kp.stdout or kp.stderr).strip().splitlines()[-1][:80] if (kp.stdout or kp.stderr).strip() else "OK", flush=True)
except Exception as e:
    print("KEEPALIVE_WARN:", e, flush=True)

# 2. Download log via HTTP
subprocess.run([COLAB, "download", "-s", SESS, "/content/distill_dl_work/distill_dl.log", str(LOG_DST)], check=True, timeout=60)
text = LOG_DST.read_text(errors="replace")
dl_lines = [l for l in text.splitlines() if "[Distill-DL]" in l]
print("LATEST:", dl_lines[-1] if dl_lines else "starting up...", flush=True)

# 3. Parse packed chunks & pull any missing locally
chunks = sorted(set(re.findall(r"(chunk_dl_\d+\.tar\.gz)", text)))
pulled = []
for fn in chunks:
    dest = CHUNKS_LOCAL / fn
    if dest.exists() and dest.stat().st_size > 1000:
        continue
    subprocess.run([COLAB, "download", "-s", SESS, f"/content/distill_dl_work/output/chunks/{fn}", str(dest)], check=True, timeout=120)
    with tarfile.open(dest, "r:gz") as tf:
        n = len(tf.getnames())
    pulled.append(f"{fn}({n-1}wav,{dest.stat().st_size/(1024*1024):.1f}MB)")

local_dl = sorted(CHUNKS_LOCAL.glob("chunk_dl_*.tar.gz"))
print(f"CHUNKS_LOCAL_DL={len(local_dl)}/{len(chunks)} NEW_PULLED={pulled}", flush=True)
print("STATUS=DONE" if "DL_DONE!" in text else "STATUS=RUNNING", flush=True)
