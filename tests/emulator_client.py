import os, re, socket, subprocess, sys, threading, time
sys.path.insert(0, os.path.dirname(__file__))
from test_protocol import r, tele


def adb(*a): return subprocess.run(["adb", *a], capture_output=True, text=True).stdout
def shot(n): open("out/" + n, "wb").write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True).stdout)
def check(n, ok, extra=""): print(("PASS " if ok else "FAIL ") + n, extra, flush=True)


hub = r.Hub(r.DryPad, r.MODE_USB); hub.echo = True
r.start(hub)
t0 = time.time()
while not hub.active and time.time() - t0 < 30: time.sleep(.2)
check("app connects to the receiver", hub.active, hub.link_name)
time.sleep(2); check("update rate", hub.rate > 60, hub.rate)
W, H = sorted(map(int, re.findall(r"(\d+)x(\d+)", adb("shell", "wm", "size"))[-1]), reverse=True)
print("screen", W, H)


def hold(fx, fy, ms=1500, fx2=None, fy2=None):
    x, y = int(fx * W), int(fy * H)
    x2, y2 = int((fx2 or fx) * W), int((fy2 or fy) * H)
    t = threading.Thread(target=adb, args=("shell", "input", "swipe", str(x), str(y), str(x2), str(y2), str(ms)))
    seen = [0, 0, 0, 0, 0]; t.start()
    while t.is_alive():
        b, lt, rt, lx = hub.pad.last[:4]
        seen[0] |= b; seen[1] = max(seen[1], lt); seen[2] = max(seen[2], rt); seen[3] = max(seen[3], lx); seen[4] = min(seen[4], lx)
        time.sleep(.004)
    time.sleep(.2); return seen


s = hold(.92, .45); check("throttle full", s[2] == 255, s)
s = hold(.92, .80); check("throttle partial", 20 < s[2] < 200, s)
s = hold(.07, .45); check("brake full", s[1] == 255, s)
check("pedals release", hub.pad.last[1:3] == (0, 0), hub.pad.last)
for n, x, y, bit in [("gear up", .22, .7, 0x1000), ("gear down", .78, .7, 0x4000), ("DRS", .07, .18, 0x8000), ("ERS", .92, .18, 0x2000),
                     ("pause", .77, .26, 0x10), ("rewind", .35, .9, 0x20), ("camera", .65, .66, 0x200), ("d-pad up", .5, .62, 1), ("d-pad left", .44, .77, 4)]:
    s = hold(x, y, 60); check(n, s[0] == bit, hex(s[0]))
adb("shell", "input", "keyevent", "24")
for name, acc, sign in [("level", "9.81:0:0", 0), ("tilt right", "6.94:6.94:0", 1), ("tilt left", "6.94:-6.94:0", -1)]:
    adb("emu", "sensor", "set", "acceleration", acc); time.sleep(3)
    lx = hub.pad.last[3]; check("steer " + name, abs(lx) < 4000 if sign == 0 else lx * sign > 8000, lx)
adb("emu", "sensor", "set", "acceleration", "8.5:4.2:0")
feed = True
def game():
    g = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    while feed:
        for d in tele(2026): g.sendto(d, ("127.0.0.1", r.GAME_PORT))
        time.sleep(.02)
threading.Thread(target=game, daemon=True).start()
time.sleep(1); threading.Thread(target=hold, args=(.92, .6, 4000)).start(); time.sleep(2); shot("2_race.png"); time.sleep(3)
hold(.22, .1, 60); time.sleep(1); shot("3_pad.png")
s = hold(.10, .43, 1200, .19, .43); check("pad page left stick", s[3] > 30000, s)
hold(.45, .1, 60); hold(.77, .1, 60); time.sleep(2); shot("4_settings.png")
hub.running = False
