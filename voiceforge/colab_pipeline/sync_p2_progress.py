#!/usr/bin/env python3
"""Lightweight 3-min keepalive + log download + self-contained chunk sync for Colab distillation."""
import os, re, subprocess, sys, tarfile
from pathlib import Path

_VF_ROOT = Path(__file__).resolve().parent.parent
if str(_VF_ROOT) not in sys.path:
    sys.path.insert(0, str(_VF_ROOT))
from paths import get_voice_root

COLAB = os.path.expanduser("~/.local/bin/colab")
SESS = sys.argv[1] if len(sys.argv) > 1 else "vf-l4-session"
_ROOT = get_voice_root()
LOG_DST = _ROOT / "distill_corpus_v3_refA_stage" / "distill_p2b_remote.log"
CHUNKS_LOCAL = _ROOT / "distill_corpus_v3_refA_24k" / "chunks"
CHUNKS_LOCAL.mkdir(parents=True, exist_ok=True)

# 1. Kernel keepalive (strict 35s timeout)
try:
    kp = subprocess.run([COLAB, "exec", "-s", SESS, "--timeout", "20"], input='print("KA_OK")\n', capture_output=True, text=True, timeout=35)
    print("KEEPALIVE:", (kp.stdout or kp.stderr).strip().splitlines()[-1][:80] if (kp.stdout or kp.stderr).strip() else "OK", flush=True)
except Exception as e:
    print("KEEPALIVE_WARN:", e, flush=True)

# 2. Download log via HTTP
subprocess.run([COLAB, "download", "-s", SESS, "/content/distill_p2_work/distill_p2.log", str(LOG_DST)], check=True, timeout=60)
text = LOG_DST.read_text(errors="replace")
batch_lines = [l for l in text.splitlines() if "[Distill-P2]" in l]
print("LATEST:", batch_lines[-1] if batch_lines else "no Distill-P2 lines yet", flush=True)

# 3. Parse packed chunks from log & pull any missing locally
chunks = sorted(set(re.findall(r"(chunk_p2_\d+\.tar\.gz)", text)))
pulled = []
for fn in chunks:
    dest = CHUNKS_LOCAL / fn
    if dest.exists() and dest.stat().st_size > 1000:
        continue
    subprocess.run([COLAB, "download", "-s", SESS, f"/content/distill_p2_work/output/chunks/{fn}", str(dest)], check=True, timeout=120)
    with tarfile.open(dest, "r:gz") as tf:
        n = len(tf.getnames())
    pulled.append(f"{fn}({n-1}wav,{dest.stat().st_size/(1024*1024):.1f}MB)")

local_p2 = sorted(CHUNKS_LOCAL.glob("chunk_p2_*.tar.gz"))
print(f"CHUNKS_LOCAL_P2={len(local_p2)}/{len(chunks)} NEW_PULLED={pulled}", flush=True)
if "PART2_DONE!" in text:
    print("STATUS=DONE", flush=True)
else:
    print("STATUS=RUNNING", flush=True)
