"""Fake Nikon camera that speaks PTP/IP on localhost:15740, for testing the app's camera code on a PC.

Usage: python3 fake_camera.py [mode]   (mode: 1=M 2=P 3=A 4=S, default 1)
Prints each property the client sets, as JSON lines, then exits after one session.
"""
import json
import socket
import struct
import sys
import threading
import time

MODE = int(sys.argv[1]) if len(sys.argv) > 1 else 1
U8, U16, U32 = 0x0002, 0x0004, 0x0006
FMT = {0x0001: "<b", U8: "<B", U16: "<H", U32: "<I"}

ISO = [100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400]
FNUM = [180, 200, 220, 250, 280, 320, 350, 400, 450, 500, 560, 630, 710, 800, 900, 1000, 1100, 1300, 1400, 1600, 1800, 2000, 2200]
# shutter times in 1/10000 s, as Nikon reports them, plus Bulb and Time
SHUT = sorted(max(1, round(10000 * (1 / float(n[2:]) if n.startswith("1/") else float(n)))) for n in ['30', '25', '20', '15', '13', '10', '8', '6', '5', '4', '3', '2.5', '2', '1.6', '1.3', '1', '0.8', '0.6', '1/2', '1/2.5', '1/3', '1/4', '1/5', '1/6', '1/8', '1/10', '1/13', '1/15', '1/20', '1/25', '1/30', '1/40', '1/50', '1/60', '1/80', '1/100', '1/125', '1/160', '1/200', '1/250', '1/320', '1/400', '1/500', '1/640', '1/800', '1/1000', '1/1250', '1/1600', '1/2000', '1/2500', '1/3200', '1/4000', '1/5000', '1/6400', '1/8000']) + [0xFFFFFFFD, 0xFFFFFFFF]
WB = [2, 4, 5, 6, 7, 0x8010, 0x8011, 0x8012, 0x8013]

props = {
    0x500E: [U16, MODE, False, None],
    0x500F: [U16, 400, True, ISO],
    0x5007: [U16, 560, True, FNUM],
    0x500D: [U32, 1250, True, SHUT],
    0x5005: [U16, 2, True, WB],
    0xD054: [U8, 1, True, None],
    # lens: Tamron 18-400 at 135 mm
    0x5008: [U32, 13500, False, None],
    0xD1B1: [0x0001, -30, False, None],  # light meter, INT8 in 1/12 EV: -2.5 EV
    0xD1A4: [U32, 0, False, None],      # live view prohibit condition
    0xD0E3: [U32, 1800, False, None],
    0xD0E4: [U32, 40000, False, None],
    0xD0E5: [U16, 350, False, None],
    0xD0E6: [U16, 630, False, None],
}
log = []
live = {}
busy_once = {"done": False}


def recv_exact(s, n):
    b = b""
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c:
            raise EOFError
        b += c
    return b


def recv_packet(s):
    ln, typ = struct.unpack("<II", recv_exact(s, 8))
    return typ, recv_exact(s, ln - 8)


def send_packet(s, typ, payload=b""):
    s.sendall(struct.pack("<II", len(payload) + 8, typ) + payload)


def prop_desc(code):
    t, cur, rw, enum = props[code]
    f = FMT[t]
    b = struct.pack("<HHB", code, t, 1 if rw else 0) + struct.pack(f, cur) + struct.pack(f, cur)
    if enum:
        b += struct.pack("<BH", 2, len(enum)) + b"".join(struct.pack(f, v) for v in enum)
    else:
        b += struct.pack("<B", 0)
    return b


OBJECTS = {0x10000001: (0x3001, "DCIM"), 0x10000002: (0x3001, "100D7100"), 0x20000015: (0x3801, "DSC_0021.JPG"),
           0x20000016: (0x3801, "DSC_0022.JPG"), 0x20000017: (0xB101, "DSC_0023.NEF"), 0x20000018: (0x3801, "DSC_0023.JPG"),
           0x30000001: (0x3001, "101D7100")}
DATES = {"DSC_0023.NEF": "20261214T181000", "DSC_0023.JPG": "20261214T181000"}
MODEL = sys.argv[2] if len(sys.argv) > 2 else "D7100"


def ptp_str(t):
    if not t:
        return b"\x00"
    t += "\x00"
    return bytes([len(t)]) + t.encode("utf-16le")


def u16_array(vals):
    return struct.pack("<I", len(vals)) + b"".join(struct.pack("<H", v) for v in vals)


def device_info():
    return (struct.pack("<HIH", 100, 0x0A, 100) + ptp_str("microsoft.com: 1.0") + struct.pack("<H", 0)
            + u16_array([0x1001, 0x1002, 0x1003, 0x1014, 0x1016, 0x100E, 0x9207, 0x9201, 0x9202, 0x9203, 0x9205, 0x90C1]) + u16_array([0x4002])
            + u16_array(sorted(props)) + u16_array([0x3801]) + u16_array([0x3801])
            + ptp_str("Nikon Corporation") + ptp_str(MODEL) + ptp_str("V1.00") + ptp_str("1234567"))


def respond(s, code, tid):
    send_packet(s, 7, struct.pack("<HI", code, tid))


def send_data(s, tid, data):
    send_packet(s, 9, struct.pack("<IQ", tid, len(data)))
    send_packet(s, 12, struct.pack("<I", tid) + data)


def main():
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 15740))
    srv.listen(2)
    print("ready", flush=True)
    cmd, _ = srv.accept()
    typ, p = recv_packet(cmd)
    assert typ == 1, typ
    name = p[16:-4].decode("utf-16le").rstrip("\x00")
    send_packet(cmd, 2, struct.pack("<I", 7) + b"\x11" * 16 + "D7100\x00".encode("utf-16le") + struct.pack("<I", 0x10000))
    evt, _ = srv.accept()
    typ, p = recv_packet(evt)
    assert typ == 3 and struct.unpack("<I", p)[0] == 7
    send_packet(evt, 4)
    # like a Nikon: nothing works until the client probes the event channel
    typ, _ = recv_packet(evt)
    assert typ == 13, "client must send a probe request on the event channel"
    send_packet(evt, 14)
    # keep-alive probe on the event channel; the client must answer it
    send_packet(evt, 13)
    probe = {}
    threading.Thread(target=lambda: probe.update(ans=recv_packet(evt)[0]), daemon=True).start()

    while True:
        try:
            typ, p = recv_packet(cmd)
        except EOFError:
            break
        assert typ == 6, typ
        phase, op, tid = struct.unpack("<IHI", p[:10])
        params = struct.unpack("<%dI" % ((len(p) - 10) // 4), p[10:])
        if op == 0x1001:
            send_data(cmd, tid, device_info())
            respond(cmd, 0x2001, tid)
        elif op == 0x1002:
            assert params[0] in (7, 1), params
            opened = time.time()
            respond(cmd, 0x2001, tid)
        elif op == 0x1004:
            send_data(cmd, tid, struct.pack("<II", 1, 0x00010001))
            respond(cmd, 0x2001, tid)
        elif op == 0x1007:
            assert params[0] == 0x00010001, params
            send_data(cmd, tid, struct.pack("<I", len(OBJECTS)) + b"".join(struct.pack("<I", h) for h in OBJECTS))
            respond(cmd, 0x2001, tid)
        elif op == 0x1008:
            fmt, oname = OBJECTS[params[0]]
            info = struct.pack("<IHHIHI", 0x00010001, fmt, 0, 1000, 0x3801, 100) + struct.pack("<5I", 160, 120, 6000, 4000, 24)
            info += struct.pack("<IHII", 0, 1 if fmt == 0x3001 else 0, 0, 0) + ptp_str(oname) + ptp_str(DATES.get(oname, "20261214T170000")) + ptp_str("") + ptp_str("")
            send_data(cmd, tid, info)
            respond(cmd, 0x2001, tid)
        elif op == 0x9207:
            assert params == (0xFFFFFFFE, 0), params
            log.append({"captured": True})
            respond(cmd, 0x2001, tid)
        elif op == 0x9201:
            live["on"] = True
            respond(cmd, 0x2019, tid)  # busy at first, like a real body
        elif op == 0x90C8:
            respond(cmd, 0x2001, tid)
        elif op == 0x9203:
            if not live.get("on"):
                respond(cmd, 0xA00B, tid)
                continue
            live["frames"] = live.get("frames", 0) + 1
            send_data(cmd, tid, struct.pack(">HHHHHH", 640, 424, 6000, 4000, 640, 424) + b"\x00" * 372 + b"\xff\xd8FRAME%d\xff\xd9" % live["frames"])
            respond(cmd, 0x2001, tid)
        elif op == 0x9205:
            log.append({"af_area": list(params)})
            respond(cmd, 0x2001, tid)
        elif op == 0x90C1:
            log.append({"af_drive": True})
            respond(cmd, 0x2001, tid)
        elif op == 0x9202:
            live["on"] = False
            log.append({"live_frames": live.get("frames", 0)})
            respond(cmd, 0x2001, tid)
        elif op == 0x90C4:
            send_data(cmd, tid, b"\xff\xd8LARGE-" + OBJECTS[params[0]][1].encode() + b"\xff\xd9")
            log.append({"thumb": OBJECTS[params[0]][1]})
            respond(cmd, 0x2001, tid)
        elif op == 0x1003:
            assert time.time() - opened >= 0.99, "closed the session too soon"
            respond(cmd, 0x2001, tid)
            break
        elif op == 0x1014:
            if params[0] in props:
                send_data(cmd, tid, prop_desc(params[0]))
                respond(cmd, 0x2001, tid)
            else:
                respond(cmd, 0x200A, tid)
        elif op == 0x1016:
            t1, _ = recv_packet(cmd)
            t2, d = recv_packet(cmd)
            assert t1 == 9 and t2 == 12, (t1, t2)
            code = params[0]
            t, cur, rw, enum = props[code]
            val = struct.unpack(FMT[t], d[4:])[0]
            if not busy_once["done"]:
                busy_once["done"] = True
                respond(cmd, 0x2019, tid)
                continue
            if enum and val not in enum:
                respond(cmd, 0x201C, tid)
                continue
            props[code][1] = val
            log.append({"prop": hex(code), "value": val})
            respond(cmd, 0x2001, tid)
        else:
            respond(cmd, 0x2005, tid)
    print(json.dumps({"client": name, "set": log, "probe_answered": probe.get("ans") == 14}), flush=True)


main()
