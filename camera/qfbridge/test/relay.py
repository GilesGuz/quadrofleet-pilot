"""Serial wire between the emulated camera (/dev/ttyS2 -> pty) and INAV SITL's receiver port (tcp 5762)."""
import os, pty, socket, select, time, sys
ROOT = "/home/claude/bridge/harness/qroot"
m, s = pty.openpty(); lnk = ROOT + "/dev/ttyS2"
if os.path.lexists(lnk): os.remove(lnk)
os.symlink(os.ttyname(s), lnk)
print("pty", os.ttyname(s), flush=True)
toFc = 0; fromFc = 0; t0 = time.time()
while True:
    try:
        c = socket.create_connection(("127.0.0.1", 5762), timeout=1); c.setblocking(False)
    except OSError:
        end = time.time() + 0.3                                       # drop while INAV is down, then retry
        while time.time() < end:
            if select.select([m], [], [], 0.05)[0]: os.read(m, 4096)
        continue
    while True:
        r, _, _ = select.select([m, c], [], [], 0.5)
        if time.time() - t0 > getattr(sys, "_next", 0):
            sys._next = time.time() - t0 + 5; print("%5.1f connected, to FC %d bytes, from FC %d" % (time.time() - t0, toFc, fromFc), flush=True)
        try:
            if m in r: d = os.read(m, 4096); c.sendall(d); toFc += len(d)
            if c in r:
                d = c.recv(4096)
                if not d: break
                os.write(m, d); fromFc += len(d)
        except OSError:
            break
    c.close()
