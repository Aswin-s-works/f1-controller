"""Runs the built EXE on Windows with a simulated phone and reads the pad through XInput, as a game does."""
import ctypes, os, socket, subprocess, sys, time
sys.path.insert(0, os.path.dirname(__file__))
from test_protocol import r, state, tele


class Pad(ctypes.Structure):
    _fields_ = [("n", ctypes.c_uint32), ("b", ctypes.c_uint16), ("lt", ctypes.c_ubyte), ("rt", ctypes.c_ubyte),
                ("lx", ctypes.c_int16), ("ly", ctypes.c_int16), ("rx", ctypes.c_int16), ("ry", ctypes.c_int16)]


xi = ctypes.WinDLL("xinput1_4")
ip = next(iter(r.local_ips()))
phone = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
phone.bind((ip, r.PHONE_PORT)); phone.settimeout(0.02)
print("phone on", ip, flush=True)
time.sleep(4)
proc = subprocess.Popen([sys.argv[1], "--headless", "--phone", ip])
fails = []


def check(name, ok, extra=""):
    print(("PASS " if ok else "FAIL ") + name, extra, flush=True)
    if not ok: fails.append(name)


try:
    pc, t0 = None, time.time()
    while not pc and time.time() - t0 < 60:
        try:
            d, a = phone.recvfrom(256)
            if d[3] == r.T_BEACON: pc = a
        except (socket.timeout, ConnectionResetError): pass
    check("receiver finds the phone", pc is not None)
    seq, fb, p = 0, None, Pad()

    def run(values, secs, game=()):
        global seq, fb
        end = time.time() + secs
        while time.time() < end:
            seq += 1
            phone.sendto(state(seq, values), pc)
            for g in game: gs.sendto(g, ("127.0.0.1", r.GAME_PORT))
            try:
                while True:
                    d, _ = phone.recvfrom(256)
                    if d[3] == r.T_FEEDBACK: fb = r.FEEDBACK.unpack(d)
            except (socket.timeout, ConnectionResetError): pass
        return next((i for i in range(4) if xi.XInputGetState(i, ctypes.byref(p)) == 0), None)
    gs = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)

    print("sending controls", flush=True)
    v = (0x1000 | 0x8000, 40, 200, -12345, 111, -222, 333)
    slot = run(v, 6)
    check("Windows sees an Xbox controller", slot is not None)
    got = (p.b, p.lt, p.rt, p.lx, p.ly, p.rx, p.ry)
    check("every control arrives exactly", got == v, got)
    lat = []
    for i in range(60):
        want = 1000 + i * 300
        seq += 1; t = time.perf_counter(); phone.sendto(state(seq, (0, 0, 0, want, 0, 0, 0)), pc)
        while p.lx != want and time.perf_counter() - t < .5: xi.XInputGetState(slot or 0, ctypes.byref(p))
        lat.append((time.perf_counter() - t) * 1000); time.sleep(.005)
    lat.sort(); check("receiver delay under 15 ms", lat[30] < 15, "median %.2f ms, worst %.2f ms" % (lat[30], lat[-1]))
    xi.XInputSetState(slot or 0, ctypes.byref((ctypes.c_uint16 * 2)(65535, 32768)))
    run(v, 1, tele(2025))
    check("rumble reaches the phone", fb and fb[5] > 200 and fb[6] > 100, fb)
    check("telemetry reaches the phone", fb and fb[7] & 7 == 7 and fb[8:13] == (8, 312, 11750, 87, 75), fb)
    time.sleep(.7); xi.XInputGetState(slot or 0, ctypes.byref(p))
    check("pedals release when the link drops", (p.rt, p.lt, p.lx, p.b) == (0, 0, 0, 0))
except Exception as e:
    check("no crash", False, repr(e))
finally:
    subprocess.run(["taskkill", "/F", "/T", "/PID", str(proc.pid)], capture_output=True)
sys.exit(1 if fails else 0)
