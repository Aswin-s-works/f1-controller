"""
F1 Phone Controller - Windows receiver.

Takes controller data from the Android app over Wi-Fi, USB or Bluetooth and
feeds a virtual Xbox 360 gamepad (ViGEmBus), which F1 25 sees as a real pad.
Also reads the game's UDP telemetry and sends it back to the phone dashboard.

Python 3.8+, standard library only. Works fully offline.
    python f1_receiver.py                 window
    python f1_receiver.py --headless      console only
"""
import argparse
import ctypes
import glob
import os
import queue
import select
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time

WINDOWS = sys.platform == "win32"

# ------------------------------------------------------------------ protocol
PHONE_PORT = 47830      # phone listens here (UDP)
PC_PORT = 47831         # this program (UDP)
ADB_PORT = 47832        # phone listens on loopback (TCP), reached by adb forward
GAME_PORT = 20777       # F1 25 telemetry
BT_UUID = "7d1f6a52-25f1-4c0e-9b1a-0f1c25c0a7e1"

MAGIC = b"FC"
VER = 1
T_BEACON, T_FEEDBACK, T_STATE, T_BYE = 1, 2, 3, 4
MODE_AUTO, MODE_WIFI, MODE_USB, MODE_BT = 0, 1, 2, 3
MODE_NAMES = ["Auto", "Wi-Fi", "USB", "Bluetooth"]

HEAD = struct.Struct("<2sBB")
BEACON = struct.Struct("<2sBBB16s")
STATE = struct.Struct("<2sBBIHBBhhhhBB")
FEEDBACK = struct.Struct("<2sBBIHBBBbHHBBBBII")

NEUTRAL = (0, 0, 0, 0, 0, 0, 0)
HOLD_TIMEOUT = 0.4      # no data this long: release every control
LINK_TIMEOUT = 2.0      # no data this long: search again


def resource(*parts):
    base = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__)))
    return os.path.join(base, *parts)


# ------------------------------------------------------------ virtual gamepad
class XusbReport(ctypes.Structure):
    _fields_ = [("buttons", ctypes.c_ushort), ("lt", ctypes.c_ubyte), ("rt", ctypes.c_ubyte),
                ("lx", ctypes.c_short), ("ly", ctypes.c_short),
                ("rx", ctypes.c_short), ("ry", ctypes.c_short)]


class DryPad:
    """Stand-in used for testing without the driver."""
    ready = True
    error = ""

    def __init__(self, on_rumble):
        self.last = NEUTRAL

    def open(self):
        return True

    def update(self, values):
        self.last = values

    def close(self):
        pass


class VigemPad:
    OK = 0x20000000
    BUS_NOT_FOUND = 0xE0000001

    def __init__(self, on_rumble):
        self.ready = self.missing = False
        self.error = ""
        self._lock = threading.Lock()
        self._client = self._target = None
        self._dll = dll = ctypes.CDLL(resource("vigem", "ViGEmClient.dll"))
        vp = ctypes.c_void_p
        cb = ctypes.CFUNCTYPE(None, vp, vp, ctypes.c_ubyte, ctypes.c_ubyte, ctypes.c_ubyte, vp)
        dll.vigem_alloc.restype = vp
        dll.vigem_free.argtypes = [vp]
        dll.vigem_connect.argtypes = [vp]
        dll.vigem_connect.restype = ctypes.c_uint
        dll.vigem_disconnect.argtypes = [vp]
        dll.vigem_target_x360_alloc.restype = vp
        dll.vigem_target_free.argtypes = [vp]
        dll.vigem_target_add.argtypes = [vp, vp]
        dll.vigem_target_add.restype = ctypes.c_uint
        dll.vigem_target_remove.argtypes = [vp, vp]
        dll.vigem_target_remove.restype = ctypes.c_uint
        dll.vigem_target_x360_update.argtypes = [vp, vp, XusbReport]
        dll.vigem_target_x360_update.restype = ctypes.c_uint
        dll.vigem_target_x360_register_notification.argtypes = [vp, vp, cb, vp]
        dll.vigem_target_x360_register_notification.restype = ctypes.c_uint
        self._cb = cb(lambda c, t, large, small, led, user: on_rumble(large, small))

    def open(self):
        with self._lock:
            if self.ready:
                return True
            client = self._dll.vigem_alloc()
            err = self._dll.vigem_connect(client)
            if err != self.OK:
                self._dll.vigem_free(client)
                self.missing = err == self.BUS_NOT_FOUND
                self.error = ("driver not installed" if self.missing
                              else "driver error 0x%08X" % err)
                return False
            self.missing = False
            target = self._dll.vigem_target_x360_alloc()
            err = self._dll.vigem_target_add(client, target)
            if err != self.OK:
                self._dll.vigem_target_free(target)
                self._dll.vigem_disconnect(client)
                self._dll.vigem_free(client)
                self.error = "Windows could not add the gamepad (0x%08X). Restart the laptop." % err
                return False
            self._dll.vigem_target_x360_register_notification(client, target, self._cb, None)
            self._client, self._target = client, target
            self.error = ""
            self.ready = True
            return True

    def update(self, values):
        with self._lock:
            if self.ready:
                self._dll.vigem_target_x360_update(self._client, self._target, XusbReport(*values))

    def close(self):
        with self._lock:
            if self.ready:
                self.ready = False
                self._dll.vigem_target_remove(self._client, self._target)
                self._dll.vigem_target_free(self._target)
                self._dll.vigem_disconnect(self._client)
                self._dll.vigem_free(self._client)


# --------------------------------------------------------------- F1 telemetry
class Telemetry:
    """Player-car values from F1 25 (both "2025" and "2026" UDP formats)."""
    HEADER = 29
    # packet id -> bytes per car, by UDP format
    STRIDE = {2025: {2: 57, 6: 60, 7: 55}, 2026: {2: 57, 6: 59, 7: 59},
              2024: {2: 57, 6: 60, 7: 55}}
    ERS_MAX = 4_000_000.0

    def __init__(self):
        self.seen = 0.0
        self.speed = self.gear = self.rpm = self.rev = self.drs = 0
        self.drs_allowed = self.limiter = self.ers = 0
        self.pos = self.lap = self.lap_ms = self.last_ms = 0

    @property
    def live(self):
        return time.monotonic() - self.seen < 2.0

    def feed(self, d):
        if len(d) < self.HEADER:
            return False
        fmt = struct.unpack_from("<H", d, 0)[0]
        pid, car = d[6], d[27]
        stride = self.STRIDE.get(fmt, {}).get(pid)
        if not stride:
            return False
        o = self.HEADER + stride * car
        if len(d) < o + stride:
            return False
        if pid == 6:
            self.speed = struct.unpack_from("<H", d, o)[0]
            self.gear, self.rpm, self.drs, self.rev = struct.unpack_from("<bHBB", d, o + 15)
        elif pid == 7:
            self.limiter = d[o + 4]
            self.drs_allowed = d[o + 22]
            self.ers = int(max(0, min(100, struct.unpack_from("<f", d, o + 37)[0] / self.ERS_MAX * 100)))
        else:
            self.last_ms, self.lap_ms = struct.unpack_from("<II", d, o)
            self.pos, self.lap = d[o + 32], d[o + 33]
        self.seen = time.monotonic()
        return True


# ------------------------------------------------------------------------ hub
class Hub:
    """Shared state: newest controller data in, gamepad + feedback out."""

    def __init__(self, pad_class, mode=MODE_AUTO, phone_ip=""):
        self.mode = mode
        self.phone_ip = phone_ip
        self.lock = threading.Lock()
        self.rumble = (0, 0)
        self.rumble_rev = 0
        self.tele = Telemetry()
        self.running = True
        self.values = NEUTRAL
        self.key = None
        self.link_name = ""
        self.seq = 0
        self.last_rx = 0.0
        self.rate = 0
        self._count = 0
        self._rate_t = time.monotonic()
        self._held = False
        self.log_q = queue.Queue()
        self.echo = False
        self.pad = pad_class(self._on_rumble)

    def log(self, text):
        self.log_q.put(text)
        if self.echo:
            print(text, flush=True)

    def _on_rumble(self, large, small):
        self.rumble = (large, small)
        self.rumble_rev += 1

    @property
    def active(self):
        return self.key is not None and time.monotonic() - self.last_rx < LINK_TIMEOUT

    def allows(self, link):
        return self.mode in (MODE_AUTO, link)

    def set_mode(self, mode):
        self.mode = mode
        self.release()

    def release(self):
        with self.lock:
            self.key = None
            self.link_name = ""
            self.values = NEUTRAL
        self.pad.update(NEUTRAL)

    def packet(self, key, data):
        """Handle one packet from the phone. Returns True if this link is in use."""
        if len(data) < HEAD.size:
            return False
        magic, ver, kind = HEAD.unpack_from(data)
        if magic != MAGIC or ver != VER:
            return False
        if kind == T_BYE:
            if key == self.key:
                self.log("Phone app closed or paused")
                self.release()
            return False
        if kind != T_STATE or len(data) < STATE.size:
            return False
        f = STATE.unpack_from(data)
        seq, values, link = f[3], f[4:11], f[11]
        if not 1 <= link <= 3 or not self.allows(link):
            return False
        now = time.monotonic()
        with self.lock:
            idle = now - self.last_rx
            if key != self.key:
                if self.key is not None and idle < 0.3:
                    return False
                self.key = key
                self.link_name = MODE_NAMES[link]
                self.log("Connected by " + self.link_name)
            elif idle < 0.3 and 0 < ((self.seq - seq) & 0xFFFFFFFF) < 1000:
                return True         # late duplicate, a newer one was used already
            self.seq, self.last_rx, self.values = seq, now, values
            self._held = False
            self._count += 1
            if now - self._rate_t >= 1:
                self.rate = round(self._count / (now - self._rate_t))
                self._count, self._rate_t = 0, now
        self.pad.update(values)
        return True

    def feedback(self):
        t = self.tele
        live = t.live
        flags = (1 if live else 0) | (2 if t.drs else 0) | (4 if t.drs_allowed else 0) | (8 if t.limiter else 0)
        age = min(65535, int((time.monotonic() - self.last_rx) * 1000))
        u8 = lambda v: max(0, min(255, v))
        return FEEDBACK.pack(MAGIC, VER, T_FEEDBACK, self.seq, age, self.rumble[0], self.rumble[1], flags,
                             t.gear, t.speed, t.rpm, u8(t.rev), t.ers, t.pos, t.lap, t.lap_ms, t.last_ms)

    def watchdog(self):
        """Never leave the throttle stuck if the link drops."""
        while self.running:
            time.sleep(0.05)
            if self.key is None:
                continue
            idle = time.monotonic() - self.last_rx
            if idle > LINK_TIMEOUT:
                self.log("Link lost, searching again")
                self.release()
            elif idle > HOLD_TIMEOUT and not self._held:
                self._held = True
                self.pad.update(NEUTRAL)

    def pad_opener(self):
        told, wait = "", 1.5
        while self.running:
            if not self.pad.ready:
                if self.pad.open():
                    self.log("Virtual Xbox 360 controller is ready")
                elif self.pad.error != told:
                    told = self.pad.error
                    self.log("Virtual gamepad: " + told)
                # Asking again and again for a pad that Windows cannot set up would clog its device list
                wait = 1.5 if self.pad.missing else min(60, wait * 4)
            time.sleep(wait)


class FeedbackClock:
    """Sends at 30 Hz, and at once when the rumble changes."""

    def __init__(self, hub):
        self.hub, self.next, self.rev = hub, 0.0, -1

    def due(self):
        now = time.monotonic()
        if now >= self.next or self.rev != self.hub.rumble_rev:
            self.next, self.rev = now + 1 / 30, self.hub.rumble_rev
            return True
        return False


# ------------------------------------------------- Wi-Fi and USB tethering
def local_ips():
    ips = set()
    try:
        ips.update(socket.gethostbyname_ex(socket.gethostname())[2])
    except OSError:
        pass
    try:                                # address of the default route; sends nothing
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("192.0.2.1", 9))
        ips.add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    return {ip for ip in ips if not ip.startswith("127.")}


def udp_link(hub):
    """The PC speaks first, so replies pass the firewall as answers."""
    socks = {}
    name = socket.gethostname().encode("utf-8")[:16]
    next_beacon = next_scan = 0.0
    clock = FeedbackClock(hub)
    while hub.running:
        now = time.monotonic()
        if now >= next_scan:
            next_scan = now + 2
            ips = local_ips()
            for ip in list(socks):
                if ip not in ips:
                    socks.pop(ip).close()
            for ip in ips - set(socks):
                try:
                    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                    s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                    s.bind((ip, PC_PORT))
                    s.setblocking(False)
                    socks[ip] = s
                except OSError as e:
                    hub.log("Cannot use network %s: %s" % (ip, e))
        if now >= next_beacon and hub.mode != MODE_BT:
            next_beacon = now + 0.5
            msg = BEACON.pack(MAGIC, VER, T_BEACON, hub.mode, name)
            for s in socks.values():
                for dest in ("255.255.255.255", hub.phone_ip):
                    if dest:
                        try:
                            s.sendto(msg, (dest, PHONE_PORT))
                        except OSError:
                            pass
        if not socks:
            time.sleep(0.2)
            continue
        try:
            ready = select.select(list(socks.values()), [], [], 0.01)[0]
        except (OSError, ValueError):
            next_scan = 0
            continue
        for s in ready:
            for _ in range(32):
                try:
                    data, addr = s.recvfrom(256)
                except BlockingIOError:
                    break
                except OSError:
                    continue            # e.g. "port unreachable" reported by Windows
                hub.packet(("udp", s, addr), data)
        key = hub.key
        if key and key[0] == "udp" and clock.due():
            try:
                key[1].sendto(hub.feedback(), key[2])
            except OSError:
                pass


# ----------------------------------------------------- framed streams (USB/BT)
def run_stream(hub, key, recv, send, answer_all=False):
    """Frames are one length byte + packet. recv returns None on timeout, b'' at the end.

    answer_all replies to every read. Over adb's TCP relay this carries the acknowledgement
    at once; waiting for it would hold new data back to about 30 updates a second.
    """
    buf = b""
    clock = FeedbackClock(hub)
    started = last = time.monotonic()
    got = False
    while hub.running:
        chunk = recv()
        now = time.monotonic()
        if chunk == b"":
            return got
        if chunk:
            last = now
            buf += chunk
            frames = []
            while buf and len(buf) > buf[0]:
                frames.append(buf[1:1 + buf[0]])
                buf = buf[1 + buf[0]:]
            for fr in frames[-1:] if len(frames) > 1 and fr_is_state(frames) else frames:
                if hub.packet(key, fr):
                    got = True
        if now - last > LINK_TIMEOUT or (got and hub.key != key) or (not got and now - started > 2):
            return got
        if got and (clock.due() or (answer_all and chunk)):
            m = hub.feedback()
            send(bytes([len(m)]) + m)
    return got


def fr_is_state(frames):
    return all(len(f) > 3 and f[3] == T_STATE for f in frames)


def find_adb():
    here = os.path.dirname(os.path.abspath(sys.executable if getattr(sys, "frozen", False) else __file__))
    options = [os.path.join(here, "adb.exe"), os.path.join(here, "platform-tools", "adb.exe"), shutil.which("adb"),
               os.path.join(os.environ.get("LOCALAPPDATA", ""), "Android", "Sdk", "platform-tools", "adb.exe")]
    return next((p for p in options if p and os.path.isfile(p)), None)


def adb_link(hub):
    """Optional USB route when adb is installed and USB debugging is on."""
    adb = find_adb()
    if not adb:
        return
    flags = {"creationflags": 0x08000000} if WINDOWS else {}

    def run(*args):
        return subprocess.run([adb, *args], capture_output=True, text=True, timeout=10, **flags).stdout

    while hub.running:
        time.sleep(1.5)
        if hub.active or not hub.allows(MODE_USB):
            continue
        s = None
        try:
            if not any(l.endswith("\tdevice") for l in run("devices").splitlines()):
                continue
            run("forward", "tcp:%d" % ADB_PORT, "tcp:%d" % ADB_PORT)
            s = socket.create_connection(("127.0.0.1", ADB_PORT), 2)
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            s.settimeout(0.02)

            def recv():
                try:
                    return s.recv(1024)
                except socket.timeout:
                    return None

            run_stream(hub, ("adb",), recv, s.sendall, answer_all=True)
        except (OSError, subprocess.SubprocessError):
            pass
        finally:
            if s:
                s.close()


# ------------------------------------------------------------------ Bluetooth
class BtDeviceInfo(ctypes.Structure):
    _fields_ = [("size", ctypes.c_uint32), ("address", ctypes.c_uint64), ("cod", ctypes.c_uint32),
                ("connected", ctypes.c_int), ("remembered", ctypes.c_int), ("authenticated", ctypes.c_int),
                ("seen", ctypes.c_uint16 * 8), ("used", ctypes.c_uint16 * 8), ("name", ctypes.c_uint16 * 248)]


class BtSearch(ctypes.Structure):
    _fields_ = [("size", ctypes.c_uint32), ("authenticated", ctypes.c_int), ("remembered", ctypes.c_int),
                ("unknown", ctypes.c_int), ("connected", ctypes.c_int), ("inquiry", ctypes.c_int),
                ("timeout", ctypes.c_ubyte), ("radio", ctypes.c_void_p)]


class SockaddrBth(ctypes.Structure):
    _pack_ = 1
    _fields_ = [("family", ctypes.c_uint16), ("address", ctypes.c_uint64),
                ("uuid", ctypes.c_ubyte * 16), ("port", ctypes.c_uint32)]


def paired_phones():
    api = ctypes.WinDLL("bthprops.cpl")
    api.BluetoothFindFirstDevice.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
    api.BluetoothFindFirstDevice.restype = ctypes.c_void_p
    api.BluetoothFindNextDevice.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
    api.BluetoothFindDeviceClose.argtypes = [ctypes.c_void_p]
    q = BtSearch(ctypes.sizeof(BtSearch), 1, 1, 0, 1, 0, 0, None)
    d = BtDeviceInfo(size=ctypes.sizeof(BtDeviceInfo))
    out = []
    h = api.BluetoothFindFirstDevice(ctypes.byref(q), ctypes.byref(d))
    while h:
        if (d.cod >> 8) & 0x1F == 2:      # major device class: phone
            out.append((d.address, bytes(d.name).decode("utf-16-le", "ignore").split("\0")[0]))
        if not api.BluetoothFindNextDevice(h, ctypes.byref(d)):
            api.BluetoothFindDeviceClose(h)
            break
    return out


def bt_link(hub):
    if not WINDOWS:
        return
    import uuid
    ws = ctypes.WinDLL("ws2_32")
    ws.socket.restype = ctypes.c_size_t
    ws.connect.argtypes = [ctypes.c_size_t, ctypes.c_void_p, ctypes.c_int]
    ws.recv.argtypes = [ctypes.c_size_t, ctypes.c_char_p, ctypes.c_int, ctypes.c_int]
    ws.send.argtypes = [ctypes.c_size_t, ctypes.c_char_p, ctypes.c_int, ctypes.c_int]
    ws.setsockopt.argtypes = [ctypes.c_size_t, ctypes.c_int, ctypes.c_int, ctypes.c_void_p, ctypes.c_int]
    ws.closesocket.argtypes = [ctypes.c_size_t]
    told = ""
    while hub.running:
        time.sleep(1)
        if hub.active or not hub.allows(MODE_BT):
            continue
        try:
            phones = paired_phones()
        except OSError:
            phones = []
        if hub.mode == MODE_BT:
            note = ("Trying Bluetooth: " + ", ".join(n for _, n in phones) if phones
                    else "No paired phone found. Pair it in Windows Bluetooth settings first.")
            if note != told:
                told = note
                hub.log(note)
        for address, name in phones:
            if hub.active or not hub.running:
                break
            s = ws.socket(32, 1, 3)                     # AF_BTH, SOCK_STREAM, RFCOMM
            if s == ctypes.c_size_t(-1).value:
                break
            try:
                sa = SockaddrBth(32, address, (ctypes.c_ubyte * 16)(*uuid.UUID(BT_UUID).bytes_le), 0)
                if ws.connect(s, ctypes.byref(sa), ctypes.sizeof(sa)) != 0:
                    continue
                ms = ctypes.c_uint32(20)
                ws.setsockopt(s, 0xFFFF, 0x1006, ctypes.byref(ms), 4)   # receive timeout
                box = ctypes.create_string_buffer(1024)

                def recv():
                    n = ws.recv(s, box, 1024, 0)
                    if n > 0:
                        return box.raw[:n]
                    return None if n < 0 and ws.WSAGetLastError() == 10060 else b""

                run_stream(hub, ("bt", address), recv, lambda m: ws.send(s, m, len(m), 0))
            finally:
                ws.closesocket(s)


# ---------------------------------------------------------------- game telemetry
def telemetry_link(hub):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.settimeout(0.5)
    try:
        s.bind(("127.0.0.1", GAME_PORT))
    except OSError:
        hub.log("Port 20777 is used by another program, so the phone dashboard stays empty")
        return
    live = False
    while hub.running:
        try:
            hub.tele.feed(s.recv(4096))
        except socket.timeout:
            pass
        except OSError:
            time.sleep(0.1)
        if hub.tele.live != live:
            live = not live
            hub.log("F1 25 telemetry " + ("is live" if live else "stopped"))


def start(hub):
    if WINDOWS:
        k = ctypes.WinDLL("kernel32")
        k.GetCurrentProcess.restype = ctypes.c_void_p
        k.SetPriorityClass.argtypes = [ctypes.c_void_p, ctypes.c_uint32]
        k.SetPriorityClass(k.GetCurrentProcess(), 0x80)     # high, so the game cannot starve it
        ctypes.WinDLL("winmm").timeBeginPeriod(1)
    for fn in (udp_link, adb_link, bt_link, telemetry_link):
        threading.Thread(target=fn, args=(hub,), daemon=True, name=fn.__name__).start()
    for fn in (hub.watchdog, hub.pad_opener):
        threading.Thread(target=fn, daemon=True).start()


# --------------------------------------------------------------------- window
def window(hub):
    import tkinter as tk
    BG, CARD, FG, DIM, RED, GREEN, BLUE = "#101216", "#1a1d24", "#f2f4f8", "#8b93a3", "#ff3b3b", "#2bd576", "#38a1ff"
    root = tk.Tk()
    root.title("F1 Phone Controller")
    root.configure(bg=BG)
    root.resizable(False, False)
    font = lambda size, weight="normal": ("Segoe UI", size, weight)

    tk.Label(root, text="F1 Phone Controller", bg=BG, fg=FG, font=font(16, "bold")).pack(anchor="w", padx=18, pady=(14, 0))
    status = tk.Label(root, bg=BG, fg=DIM, font=font(11), anchor="w", justify="left")
    status.pack(fill="x", padx=18)

    cv = tk.Canvas(root, width=460, height=120, bg=CARD, highlightthickness=0)
    cv.pack(padx=18, pady=10)
    cv.create_text(20, 22, text="Steering", fill=DIM, anchor="w", font=font(9))
    cv.create_rectangle(90, 14, 440, 30, fill=BG, width=0)
    steer = cv.create_rectangle(265, 14, 265, 30, fill=BLUE, width=0)
    cv.create_text(20, 54, text="Throttle", fill=DIM, anchor="w", font=font(9))
    cv.create_rectangle(90, 46, 440, 62, fill=BG, width=0)
    thr = cv.create_rectangle(90, 46, 90, 62, fill=GREEN, width=0)
    cv.create_text(20, 86, text="Brake", fill=DIM, anchor="w", font=font(9))
    cv.create_rectangle(90, 78, 440, 94, fill=BG, width=0)
    brk = cv.create_rectangle(90, 78, 90, 94, fill=RED, width=0)
    info = cv.create_text(440, 108, text="", fill=DIM, anchor="e", font=font(9))

    row = tk.Frame(root, bg=BG)
    row.pack(fill="x", padx=18)
    tk.Label(row, text="Connect by", bg=BG, fg=DIM, font=font(10)).pack(side="left")
    mode = tk.IntVar(value=hub.mode)
    for i, n in enumerate(MODE_NAMES):
        tk.Radiobutton(row, text=n, value=i, variable=mode, command=lambda: hub.set_mode(mode.get()), bg=BG, fg=FG,
                       selectcolor=CARD, activebackground=BG, activeforeground=FG, font=font(10)).pack(side="left", padx=4)

    row = tk.Frame(root, bg=BG)
    row.pack(fill="x", padx=18, pady=(6, 0))
    tk.Label(row, text="Phone IP (only if it is not found by itself)", bg=BG, fg=DIM, font=font(10)).pack(side="left")
    ip = tk.StringVar(value=hub.phone_ip)

    def ip_changed(*_):
        text = ip.get().strip()
        try:
            socket.inet_aton(text)
            hub.phone_ip = text if text.count(".") == 3 else ""
        except OSError:
            hub.phone_ip = ""
    ip.trace_add("write", ip_changed)
    tk.Entry(row, textvariable=ip, width=16, bg=CARD, fg=FG, insertbackground=FG, relief="flat", font=font(10)).pack(side="right")

    def install():
        files = glob.glob(resource("vigem", "ViGEmBus_*.exe")) or [resource("vigem", "ViGEmBusSetup_x64.msi")]
        os.startfile(files[0])
    drv = tk.Button(root, text="Install gamepad driver (needed once)", command=install, bg=RED, fg="white",
                    relief="flat", font=font(11, "bold"), pady=6)

    log = tk.Text(root, height=7, width=64, bg=CARD, fg=DIM, relief="flat", font=("Consolas", 9), state="disabled")
    log.pack(padx=18, pady=(10, 16))

    def tick():
        b = hub.values
        cv.coords(steer, 265, 14, 265 + 175 * b[3] / 32768, 30)
        cv.coords(thr, 90, 46, 90 + 350 * b[2] / 255, 62)
        cv.coords(brk, 90, 78, 90 + 350 * b[1] / 255, 94)
        if hub.active:
            status.config(text="Phone connected by " + hub.link_name, fg=GREEN)
            cv.itemconfig(info, text="%d updates/s" % hub.rate)
        else:
            status.config(text="Searching for the phone. Open the F1 Controller app on it.", fg=DIM)
            cv.itemconfig(info, text="")
        if hub.pad.ready:
            drv.pack_forget()
        elif not drv.winfo_ismapped():
            drv.pack(fill="x", padx=18, pady=(10, 0), before=log)
        while not hub.log_q.empty():
            log.config(state="normal")
            log.insert("end", time.strftime("%H:%M:%S  ") + hub.log_q.get() + "\n")
            log.see("end")
            log.config(state="disabled")
        root.after(50, tick)
    tick()
    root.mainloop()


def main():
    ap = argparse.ArgumentParser(description="F1 Phone Controller receiver")
    ap.add_argument("--headless", action="store_true", help="no window")
    ap.add_argument("--dry", action="store_true", help="no virtual gamepad, for testing")
    ap.add_argument("--phone", default="", help="phone IP address")
    ap.add_argument("--mode", choices=["auto", "wifi", "usb", "bt"], default="auto")
    a = ap.parse_args()
    if not WINDOWS and not a.dry:
        sys.exit("The virtual gamepad needs Windows. Use --dry to test the connection.")
    hub = Hub(DryPad if a.dry else VigemPad, ["auto", "wifi", "usb", "bt"].index(a.mode), a.phone)
    hub.echo = a.headless and sys.stdout is not None
    start(hub)
    try:
        if a.headless:
            while True:
                time.sleep(1)
        else:
            window(hub)
    except KeyboardInterrupt:
        pass
    finally:
        hub.running = False
        hub.pad.close()


if __name__ == "__main__":
    main()
