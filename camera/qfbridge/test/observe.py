import os, pty, socket, threading, time, subprocess, sys, select, struct
ROOT = "/home/claude/bridge/harness/qroot"
BIN = sys.argv[1] if len(sys.argv) > 1 else ROOT + "/usr/bin/masinaclient"
def crc8(b):
    c = 0
    for x in b:
        c ^= x
        for _ in range(8): c = ((c << 1) ^ 0xD5) & 0xFF if c & 0x80 else (c << 1) & 0xFF
    return c
def frame(t, payload): body = bytes([t]) + payload; return bytes([0xC8, len(body) + 1]) + body + bytes([crc8(body)])
def channels(us):  # 16 channels in microseconds -> CRSF 0x16
    bits = 0; n = 0; out = bytearray()
    for v in us:
        t = int(round((v - 1500) * 8 / 5 + 992)); bits |= (t & 0x7FF) << n; n += 11
    return frame(0x16, bits.to_bytes(22, "little"))
m, s = pty.openpty(); slave = os.ttyname(s)
lnk = ROOT + "/dev/ttyS2"
if os.path.lexists(lnk): os.remove(lnk)
os.symlink(slave, lnk)
t0 = time.time(); log = []
def L(*a): log.append("%7.3f " % (time.time() - t0) + " ".join(str(x) for x in a))
def udp(port):
    so = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); so.bind(("10.99.0.1", port)); so.settimeout(0.2)
    while time.time() - t0 < DUR:
        try: d, a = so.recvfrom(2048)
        except socket.timeout: continue
        L("UDP->station:%d from %s len %d:" % (port, a, len(d)), d[:80].hex() if port == 2223 and not d.startswith(b"INIT") else repr(d[:120]))
uart_writes = []
def uart():
    buf = b""; last = None
    while time.time() - t0 < DUR:
        r, _, _ = select.select([m], [], [], 0.1)
        if not r: continue
        d = os.read(m, 4096); uart_writes.append((time.time() - t0, d))
DUR = float(os.environ.get("DUR", "12"))
for p in (2223, 2224): threading.Thread(target=udp, args=(p,), daemon=True).start()
threading.Thread(target=uart, daemon=True).start()
proc = subprocess.Popen(["ip", "netns", "exec", "cam", "qemu-arm", "-L", ROOT, BIN], stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
threading.Thread(target=lambda: [L("camera stdout:", l.decode(errors="replace").rstrip()) for l in proc.stdout], daemon=True).start()
time.sleep(1.5)
# FC -> camera: telemetry frames into the serial port (battery + attitude), 3 times
for i in range(3):
    os.write(m, frame(0x08, bytes(8)) + frame(0x1E, bytes(6))); time.sleep(0.1)
L("fed 3x (battery+attitude) frames on the FC side")
st = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
ch = [1500, 1500, 1000, 1500, 2000, 1000, 1000, 1000] + [1500] * 8
f = channels(ch); L("station frame", len(f), f.hex())
L("station sends 2 s @50 Hz")
for i in range(100): st.sendto(f, ("10.99.0.2", 2223)); time.sleep(0.02)
L("station stops"); time.sleep(0.5)
st.sendto(f[:20], ("10.99.0.2", 2223)); L("station sends a 20-byte packet")
bad = bytearray(f); bad[-1] ^= 0xFF; st.sendto(bytes(bad), ("10.99.0.2", 2223)); L("station sends a frame with a bad checksum")
tf = frame(0x08, bytes(range(8))); os.write(m, tf[:5]); time.sleep(0.05); os.write(m, tf[5:]); L("FC sends one battery frame split across two writes")
time.sleep(DUR - (time.time() - t0) - 0.3)
proc.kill()
L("uart chunks captured:", len(uart_writes), "bytes", sum(len(d) for _, d in uart_writes))
# summarise UART writes: group by content
prev = None; start = None; count = 0
def flush():
    if prev is not None: L("UART->FC %.3f..%.3f  x%d  len %d  %s" % (start, last_t, count, len(prev), prev.hex()))
for t, d in uart_writes:
    if d != prev: flush(); prev, start, count = d, t, 0
    count += 1; last_t = t
flush()
log.sort(key=lambda x: float(x.split()[0]))
print("\n".join(log))
