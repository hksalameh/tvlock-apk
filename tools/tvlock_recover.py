#!/usr/bin/env python3
"""TV Lock owner recovery tool (runs on the trusted home server only).

  tvlock_recover.py enroll SERIAL --pin-file FILE   register a recovery code (needs the current PIN once)
  tvlock_recover.py reset  SERIAL [--pin-file FILE]  set a new PIN (random 6 digits if no file) and rotate the code
  tvlock_recover.py status SERIAL

Needs BOTH: authorized ADB to the TV AND the recovery code stored here (chmod 600).
The code and PINs are never printed. Reset PINs are saved to ~/tvlock-recovery/pins/ (chmod 600)."""
import os, sys, secrets, subprocess, re
PKG = "com.smartcodejo.tvlock"
BASE = os.path.expanduser("~/tvlock-recovery")
CODES, PINS = f"{BASE}/codes", f"{BASE}/pins"
for d in (BASE, CODES, PINS): os.makedirs(d, mode=0o700, exist_ok=True)

def bcast(serial, action, **extras):
    cmd = ["adb", "-s", serial, "shell", "am", "broadcast", "-a", f"com.smartcodejo.tvlock.{action}", "-n", f"{PKG}/.ProvisionReceiver"]
    for k, v in extras.items(): cmd += ["--es", k, v]
    out = subprocess.run(cmd, capture_output=True, text=True).stdout
    m = re.search(r'data="([^"]*)"', out)
    return m.group(1) if m else "NO-RESULT"

def save(path, text):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f: f.write(text + "\n")

def arg(name):
    return sys.argv[sys.argv.index(name) + 1] if name in sys.argv else None

def main():
    if len(sys.argv) < 3: sys.exit(__doc__)
    cmd, serial = sys.argv[1], sys.argv[2]
    tag = serial.replace(":", "_")
    codef = f"{CODES}/{tag}.code"
    if cmd == "status":
        print(bcast(serial, "ADB_STATUS")); return
    if cmd == "enroll":
        pf = arg("--pin-file")
        if not pf: sys.exit("--pin-file required")
        if os.path.exists(codef): sys.exit("already enrolled here; use reset")
        code = secrets.token_hex(32)
        save(codef + ".pending", code)
        r = bcast(serial, "ADB_RECOVERY_ENROLL", current_pin=open(pf).read().strip(), recovery_code=code)
        if r.startswith("PASS"): os.rename(codef + ".pending", codef)
        else: os.remove(codef + ".pending")
        print(r); return
    if cmd == "reset":
        if not os.path.exists(codef): sys.exit("no recovery code for this TV on this server")
        code = open(codef).read().strip()
        pf = arg("--pin-file")
        pin = open(pf).read().strip() if pf else "".join(secrets.choice("0123456789") for _ in range(6))
        nxt = secrets.token_hex(32)
        save(codef + ".next", nxt)
        r = bcast(serial, "ADB_RECOVERY_RESET", recovery_code=code, new_pin=pin, next_recovery_code=nxt)
        if r.startswith("PASS"):
            os.replace(codef + ".next", codef)
            if not pf: save(f"{PINS}/{tag}.pin", pin)
        else: os.remove(codef + ".next")
        print(r); return
    sys.exit(__doc__)
main()
