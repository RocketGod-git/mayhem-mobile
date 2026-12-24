#!/usr/bin/env python3
# CrowLink bench: verify the firmware on the attached Evil Crow RF V2 over USB serial.
#   python bench.py probe                 - boot banner + PING + INFO (both CC1101 present?)
#   python bench.py rx [secs] [mhz]       - capture raw OOK on radio 0 (default 433.92) for secs
#   python bench.py replay "<signed us>"  - TX a timing list on radio 1 at max power
#   python bench.py duplex [secs]         - RX on radio 0 while ready to TX on radio 1
import sys, time, serial

PORT = "COM23"
BAUD = 115200

def open_port():
    sp = serial.Serial(PORT, BAUD, timeout=0.2)
    time.sleep(0.3)
    return sp

def drain(sp, secs, echo=True, want=None):
    end = time.time() + secs
    got = []
    buf = b""
    while time.time() < end:
        buf += sp.read(4096)
        while b"\n" in buf:
            ln, buf = buf.split(b"\n", 1)
            s = ln.decode(errors="replace").strip()
            if not s:
                continue
            got.append(s)
            if echo:
                print(s if len(s) < 200 else s[:200] + f" ...[{len(s)} chars]")
            if want and s.startswith(want):
                return got
    return got

def cmd(sp, c, wait=0.6, echo=True):
    sp.write((c + "\n").encode())
    sp.flush()
    return drain(sp, wait, echo=echo)

def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else "probe"
    sp = open_port()
    print(f"# open {PORT} @ {BAUD}")
    drain(sp, 1.0)  # catch any boot banner

    if mode == "probe":
        cmd(sp, "PING")
        cmd(sp, "INFO")
        cmd(sp, "RSSI 0")
        cmd(sp, "RSSI 1")
    elif mode == "rx":
        secs = int(sys.argv[2]) if len(sys.argv) > 2 else 20
        mhz = float(sys.argv[3]) if len(sys.argv) > 3 else 433.92
        hz = int(mhz * 1_000_000)
        cmd(sp, f"CFG 0 f={hz} mod=ASK drate=5000 rxbw=203 pa=max")
        cmd(sp, "RX 0")
        print(f"# listening {secs}s on radio 0 @ {mhz} MHz - press a 433 fob near the board")
        caps = [s for s in drain(sp, secs) if s.startswith("RX 0 ")]
        print(f"# captured {len(caps)} burst(s)")
        cmd(sp, "RXSTOP 0")
    elif mode == "replay":
        lst = sys.argv[2] if len(sys.argv) > 2 else "+400 -400 +400 -400"
        hz = int((float(sys.argv[3]) if len(sys.argv) > 3 else 433.92) * 1_000_000)
        cmd(sp, f"CFG 1 f={hz} mod=ASK drate=5000 rxbw=203 pa=max")
        cmd(sp, f"TXRAW 1 reps=5 {lst}", wait=2.0)
    elif mode == "duplex":
        secs = int(sys.argv[2]) if len(sys.argv) > 2 else 15
        cmd(sp, "CFG 0 f=433920000 mod=ASK drate=5000 rxbw=203 pa=max")
        cmd(sp, "CFG 1 f=433920000 mod=ASK pa=max")
        cmd(sp, "RX 0")
        cmd(sp, "TXRAW 1 reps=3 +400 -400 +400 -400 +800 -800", wait=1.5)
        print(f"# RX on 0 kept running through TX on 1; listening {secs}s more")
        drain(sp, secs)
        cmd(sp, "RXSTOP 0")
    sp.close()

if __name__ == "__main__":
    main()
