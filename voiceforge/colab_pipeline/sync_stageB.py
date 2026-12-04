#!/usr/bin/env python3
"""2-min keepalive + HTTP log sync for Stage B 3-speaker + True BERT training."""
import os, subprocess, sys
from pathlib import Path

COLAB = os.path.expanduser("~/.local/bin/colab")
SESS = sys.argv[1] if len(sys.argv) > 1 else "vf-l4-melo3b2-03"
LOCAL_LOG = Path(os.environ.get("VOICEFORGE_DATA_DIR", str(Path(__file__).resolve().parents[3] / "voiceforge_data"))) / "output/melo_3spk_bert/train_stageB_remote.log"
LOCAL_LOG.parent.mkdir(parents=True, exist_ok=True)

# 1. Kernel keepalive (strict 30s timeout)
try:
    kp = subprocess.run([COLAB, "exec", "-s", SESS, "--timeout", "18"], input='print("KA_OK")\n', capture_output=True, text=True, timeout=30)
    out = (kp.stdout or kp.stderr).strip()
    print("KEEPALIVE:", out.splitlines()[-1][:80] if out else "OK", flush=True)
except Exception as e:
    print("KEEPALIVE_WARN:", e, flush=True)

# 2. Download log via HTTP
subprocess.run([COLAB, "download", "-s", SESS, "/content/stageB_work/train_stageB.log", str(LOCAL_LOG)], check=True, timeout=45)
text = LOCAL_LOG.read_text(errors="replace")
melo_lines = [l for l in text.splitlines() if "[Melo3Spk-BERT" in l]
for l in melo_lines[-6:]:
    print(" ", l, flush=True)
if not melo_lines:
    for l in text.splitlines()[-6:]:
        print(" ", l, flush=True)

if "STAGE_B_TRAIN_AND_EXPORT_DONE!" in text:
    print("STATUS=DONE", flush=True)
elif "Traceback (most recent call last):" in text or "MELO_ABORT_" in text:
    print("STATUS=ERROR", flush=True)
    for l in text.splitlines()[-15:]:
        print("  ERR:", l, flush=True)
else:
    print("STATUS=RUNNING", flush=True)
