#!/usr/bin/env python3
"""3-min keepalive + log download + automatic step-1000/2000 preview pull for Phase 1A MeloTTS."""
import os
import subprocess
import sys
from pathlib import Path

_VF_ROOT = Path(__file__).resolve().parent.parent
if str(_VF_ROOT) not in sys.path:
    sys.path.insert(0, str(_VF_ROOT))
from paths import get_voice_root

COLAB = os.path.expanduser("~/.local/bin/colab")
SESS = sys.argv[1] if len(sys.argv) > 1 else "vf-l4-session"
LOCAL_OUT = get_voice_root() / "melo_v1"
LOCAL_OUT.mkdir(parents=True, exist_ok=True)
LOG_DST = LOCAL_OUT / "train_melo_remote.log"

# 1. Kernel keepalive (strict 35s timeout prevents idle reclamation)
try:
    kp = subprocess.run(
        [COLAB, "exec", "-s", SESS, "--timeout", "20"],
        input='print("KA_OK")\n',
        capture_output=True,
        text=True,
        timeout=35,
    )
    msg = (kp.stdout or kp.stderr).strip().splitlines()[-1][:80] if (kp.stdout or kp.stderr).strip() else "OK"
    print("KEEPALIVE:", msg, flush=True)
except Exception as e:
    print("KEEPALIVE_WARN:", e, flush=True)

# 2. Download remote log via HTTP
try:
    subprocess.run(
        [COLAB, "download", "-s", SESS, "/content/melo_work/train_melo.log", str(LOG_DST)],
        check=True,
        timeout=60,
    )
except Exception as e:
    print("LOG_DL_WARN:", e, flush=True)
    sys.exit(0)

text = LOG_DST.read_text(errors="replace")
lines = [l for l in text.splitlines() if "[Melo-VF" in l]
for l in lines[-6:]:
    print("LOG:", l, flush=True)

# 3. Auto-pull preview WAVs if generated
for tag in ("preview_step1000", "preview_step2000", "preview_step2600"):
    if tag in text:
        dst_dir = LOCAL_OUT / tag
        if not (dst_dir / "C02.wav").exists():
            dst_dir.mkdir(parents=True, exist_ok=True)
            for pid in ("A01", "B01", "C02"):
                try:
                    subprocess.run(
                        [
                            COLAB,
                            "download",
                            "-s",
                            SESS,
                            f"/content/melo_work/out/{tag}/{pid}.wav",
                            str(dst_dir / f"{pid}.wav"),
                        ],
                        check=True,
                        timeout=60,
                    )
                except Exception as e:
                    print(f"PREVIEW_DL_WARN {tag}/{pid}: {e}", flush=True)
            print(f"PULLED_PREVIEW={dst_dir}", flush=True)

if "PHASE1A_TRAIN_AND_EXPORT_DONE!" in text:
    print("STATUS=DONE", flush=True)
elif "MELO_ABORT_" in text or "Traceback (most recent call last):" in text:
    print("STATUS=ERROR", flush=True)
else:
    print("STATUS=RUNNING", flush=True)
