"""Runs anywhere: telemetry offsets, protocol checks and link-loss safety, without a gamepad driver."""
import os, struct, sys, time, unittest
sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "receiver"))
import f1_receiver as r


def game_packet(fmt, pid, car, put):
    cars = {2025: 22, 2026: 24}[fmt]
    size = {2025: {2: 1285, 6: 1352, 7: 1239}, 2026: {2: 1399, 6: 1448, 7: 1445}}[fmt][pid]   # EA's stated sizes
    d = bytearray(size)
    struct.pack_into("<HBBBBBQfIIBB", d, 0, fmt, 25, 1, 0, 1, pid, 1, 0.0, 0, 0, car, 255)
    stride = r.Telemetry.STRIDE[fmt][pid]
    assert 29 + stride * cars <= size
    put(d, 29 + stride * car)
    return bytes(d)


def tele(fmt, car=3):
    def speed(d, o): struct.pack_into("<HfffBbHBB", d, o, 312, 1.0, -0.2, 0.0, 0, 8, 11750, 1, 87)
    def status(d, o):
        struct.pack_into("<BBBBBfffHHBBHBBBbfff", d, o, 0, 0, 1, 55, 0, 20., 110., 5., 13000, 4000, 8, 1, 120, 16, 16, 4, 0, 1., 1., 3_000_000.)
    def lap(d, o):
        struct.pack_into("<II", d, o, 81234, 45678); d[o + 32] = 4; d[o + 33] = 12
    return [game_packet(fmt, 6, car, speed), game_packet(fmt, 7, car, status), game_packet(fmt, 2, car, lap)]


def state(seq, values=(0x1000, 0, 255, 16000, 0, 0, 0), link=1):
    return r.STATE.pack(r.MAGIC, r.VER, r.T_STATE, seq, *values, link, 0)


class Tests(unittest.TestCase):
    def test_telemetry_both_formats(self):
        for fmt in (2025, 2026):
            t = r.Telemetry()
            for d in tele(fmt):
                self.assertTrue(t.feed(d))
            self.assertEqual((t.speed, t.gear, t.rpm, t.drs, t.rev), (312, 8, 11750, 1, 87))
            self.assertEqual((t.drs_allowed, t.ers, t.pos, t.lap, t.lap_ms, t.last_ms), (1, 75, 4, 12, 45678, 81234))

    def test_bad_data_ignored(self):
        t, h = r.Telemetry(), r.Hub(r.DryPad)
        for d in (b"", b"x" * 5, b"\0" * 60, tele(2025)[0][:100]):
            self.assertFalse(t.feed(d))
            self.assertFalse(h.packet(("a",), d))

    def test_old_packets_and_second_phone(self):
        h = r.Hub(r.DryPad)
        self.assertTrue(h.packet(("a",), state(10)))
        h.packet(("a",), state(9, (0, 0, 0, 0, 0, 0, 0)))
        self.assertEqual(h.pad.last[2], 255)
        self.assertFalse(h.packet(("b",), state(50, (0, 0, 9, 0, 0, 0, 0))))
        self.assertEqual(h.pad.last[2], 255)

    def test_mode_filter(self):
        h = r.Hub(r.DryPad, r.MODE_USB)
        self.assertFalse(h.packet(("a",), state(1, link=1)))
        self.assertTrue(h.packet(("a",), state(1, link=2)))

    def test_throttle_released_when_link_drops(self):
        import threading
        h = r.Hub(r.DryPad)
        threading.Thread(target=h.watchdog, daemon=True).start()
        h.packet(("a",), state(1))
        time.sleep(0.2); self.assertEqual(h.pad.last[2], 255)
        time.sleep(0.4); self.assertEqual(h.pad.last, r.NEUTRAL)
        time.sleep(2); self.assertFalse(h.active); self.assertIsNone(h.key)

    def test_stream_reassembly(self):
        h = r.Hub(r.DryPad)
        blob = b"".join(bytes([r.STATE.size]) + state(i, (0, 0, i, 0, 0, 0, 0)) for i in range(1, 21))
        pieces = [blob[i:i + 7] for i in range(0, len(blob), 7)] + [b""]
        sent = []
        self.assertTrue(r.run_stream(h, ("s",), lambda: pieces.pop(0), sent.append))
        self.assertEqual(h.pad.last[2], 20)
        self.assertEqual(sent[0][0], r.FEEDBACK.size)


if __name__ == "__main__":
    unittest.main(verbosity=2)
