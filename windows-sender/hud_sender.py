#!/usr/bin/env python3
"""Replace the Android mirroring app as the screen sender for a Sagetech HUD.

The head unit connects in (it does not wait to be dialed) and speaks protocol
v2: little-endian length prefix, 4-character tokens stored reversed on the
wire. This process listens on TCP 28329, answers SYNC / LIVE / STAR, and
streams an H.264 capture of the Windows desktop.

It does not implement the USB TCP relay. Run it on the machine the HUD
actually connects to (the hotspot gateway), with the Android app closed so
it is not also bound to this port.

Requires ffmpeg on PATH for capture. --no-video only logs the handshake,
which is the right first test in the car.
Use --list-monitors and --monitor DISPLAYn to capture only one monitor.
"""

import argparse
import os
import socket
import struct
import subprocess
import sys
import threading
import time

PORT = 28329
START = b"\x00\x00\x00\x01"


def token_wire(name):
    return name.encode("ascii")[::-1]


def u32(n):
    return struct.pack("<I", n & 0xFFFFFFFF)


def u16(n):
    return struct.pack("<H", n & 0xFFFF)


def frame(name, magic, value, body=b""):
    payload = token_wire(name) + u32(magic) + u32(value) + body
    total = 4 + len(payload)
    return u32(total) + payload


def read_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return buf


def read_frame(sock):
    hdr = read_exact(sock, 4)
    if hdr is None:
        return None
    if hdr == b"\x00\x00\x00\x00":
        return ("KEEP", 0, 0, b"")
    (length,) = struct.unpack("<I", hdr)
    if length < 16 or length > 8 * 1024 * 1024:
        raise ValueError("bad length %s" % length)
    rest = read_exact(sock, length - 4)
    if rest is None:
        return None
    name = rest[0:4][::-1].decode("ascii", "replace")
    magic, value = struct.unpack_from("<II", rest, 4)
    return (name, magic, value, rest[12:])


def even(n, default, limit):
    if n <= 0 or n > limit:
        n = default
    if n % 2:
        n -= 1
    return max(16, n)


def screen_size():
    if sys.platform != "win32":
        return (1920, 1080)
    import ctypes
    user32 = ctypes.windll.user32
    return (user32.GetSystemMetrics(0), user32.GetSystemMetrics(1))


def monitors():
    if sys.platform != "win32":
        raise ValueError("monitor selection requires Windows")
    import ctypes
    from ctypes import wintypes

    class MonitorInfo(ctypes.Structure):
        _fields_ = [
            ("size", wintypes.DWORD),
            ("monitor", wintypes.RECT),
            ("work", wintypes.RECT),
            ("flags", wintypes.DWORD),
            ("device", wintypes.WCHAR * 32),
        ]

    user32 = ctypes.WinDLL("user32", use_last_error=True)
    user32.SetProcessDPIAware()
    callback_type = ctypes.WINFUNCTYPE(
        wintypes.BOOL, wintypes.HMONITOR, wintypes.HDC,
        ctypes.POINTER(wintypes.RECT), wintypes.LPARAM)
    user32.GetMonitorInfoW.argtypes = [
        wintypes.HMONITOR, ctypes.POINTER(MonitorInfo)]
    user32.EnumDisplayMonitors.argtypes = [
        wintypes.HDC, ctypes.POINTER(wintypes.RECT),
        callback_type, wintypes.LPARAM]
    found = []
    errors = []

    def collect(handle, dc, rect, data):
        info = MonitorInfo()
        info.size = ctypes.sizeof(info)
        if not user32.GetMonitorInfoW(handle, ctypes.byref(info)):
            errors.append(ctypes.WinError(ctypes.get_last_error()))
            return False
        r = info.monitor
        found.append((info.device, (r.left, r.top, r.right - r.left,
                                   r.bottom - r.top), bool(info.flags & 1)))
        return True

    if not user32.EnumDisplayMonitors(None, None, callback_type(collect), 0):
        if errors:
            raise errors[0]
        raise ctypes.WinError(ctypes.get_last_error())
    return found


def monitor_region(name):
    for device, region, primary in monitors():
        if (name.lower() == device.rsplit("\\", 1)[-1].lower()
                or name.lower() == device.lower()
                or (name.lower() == "primary" and primary)):
            return region
    raise ValueError("monitor not found: %s (use --list-monitors)" % name)


def split_nals(buf, final=False):
    """Split Annex-B data on 3- or 4-byte start codes.

    Returns (nals, rest); rest starts at the last unfinished start code.
    """
    nals = []
    pos = buf.find(b"\x00\x00\x01")
    if pos < 0:
        return nals, (b"" if final else buf[-3:])
    while True:
        nxt = buf.find(b"\x00\x00\x01", pos + 3)
        if nxt < 0:
            if final:
                nal = buf[pos + 3:].rstrip(b"\x00")
                if nal:
                    nals.append(nal)
                return nals, b""
            return nals, buf[pos - 1 if pos and buf[pos - 1] == 0 else pos:]
        end = nxt - 1 if buf[nxt - 1] == 0 else nxt
        nal = buf[pos + 3:end]
        if nal:
            nals.append(nal)
        pos = nxt


def read_stream(stream, n):
    buf = b""
    while len(buf) < n:
        chunk = stream.read(n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return buf


def read_flv_video(stream):
    """Yield ("config", (sps, pps)) and ("frame", [nal, ...]) from FLV H.264.

    Each FLV video tag holds exactly one access unit.
    """
    header = read_stream(stream, 9)
    if header is None:
        return
    if header[:3] != b"FLV":
        raise ValueError("ffmpeg output is not FLV")
    (offset,) = struct.unpack(">I", header[5:9])
    if read_stream(stream, offset - 9 + 4) is None:
        return
    length_size = 4
    while True:
        tag = read_stream(stream, 11)
        if tag is None:
            return
        size = int.from_bytes(tag[1:4], "big")
        body = read_stream(stream, size + 4)
        if body is None:
            return
        body = body[:size]
        if tag[0] != 9 or len(body) < 5 or body[0] & 0x0F != 7:
            continue
        payload = body[5:]
        if body[1] == 0:
            length_size = (payload[4] & 3) + 1
            pos = 5
            sets = []
            for mask in (0x1F, 0xFF):
                count = payload[pos] & mask
                pos += 1
                items = []
                for _ in range(count):
                    (n,) = struct.unpack_from(">H", payload, pos)
                    items.append(payload[pos + 2:pos + 2 + n])
                    pos += 2 + n
                sets.append(items)
            if sets[0] and sets[1]:
                yield "config", (sets[0][0], sets[1][0])
        elif body[1] == 1:
            nals = []
            pos = 0
            while pos + length_size <= len(payload):
                n = int.from_bytes(payload[pos:pos + length_size], "big")
                nals.append(payload[pos + length_size:pos + length_size + n])
                pos += length_size + n
            yield "frame", nals


class Encoder(threading.Thread):
    def __init__(self, send_video, width, height, fps, bitrate, capture=None):
        super().__init__(daemon=True)
        self.send_video = send_video
        self.width = width
        self.height = height
        self.fps = fps
        self.bitrate = bitrate
        self.capture = capture
        self.proc = None
        self.csd = None
        self.restart_delay = 1.0
        self.stop = threading.Event()

    def _spawn(self, cmd):
        return subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)

    def command(self):
        capture_options = []
        if self.capture:
            x, y, width, height = self.capture
            capture_options = [
                "-offset_x", str(x), "-offset_y", str(y),
                "-video_size", "%dx%d" % (width, height),
            ]
        # zerolatency drops x264's lookahead; one thread keeps a single slice
        # per frame without frame-thread delay. The small VBV buffer stops rate
        # control from queueing up to a second of video. FLV marks the end of
        # each frame, so it can be sent without waiting for the next one.
        return [
            "ffmpeg", "-hide_banner", "-loglevel", "error",
            "-fflags", "nobuffer",
            "-f", "gdigrab", "-framerate", str(self.fps),
        ] + capture_options + [
            "-i", "desktop",
            "-vf", "scale=%d:%d:force_original_aspect_ratio=decrease,pad=%d:%d:(ow-iw)/2:(oh-ih)/2" % (
                self.width, self.height, self.width, self.height),
            "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
            "-profile:v", "baseline", "-pix_fmt", "yuv420p",
            "-bf", "0", "-g", str(self.fps), "-keyint_min", str(self.fps),
            "-b:v", str(self.bitrate), "-maxrate", str(self.bitrate),
            "-bufsize", str(max(1, self.bitrate // max(1, self.fps) * 4)),
            "-x264-params", "repeat-headers=1:sliced-threads=0:threads=1",
            "-flush_packets", "1",
            "-f", "flv", "-flvflags", "no_duration_filesize", "-",
        ]

    def run(self):
        # gdigrab fails while the secure desktop (UAC, lock screen) is shown,
        # so restart capture instead of leaving the HUD on a frozen frame.
        self.csd = None
        try:
            while not self.stop.is_set():
                try:
                    self.proc = self._spawn(self.command())
                except FileNotFoundError:
                    print("ffmpeg not on PATH; handshake only", file=sys.stderr)
                    return
                self._stream()
                if self.restart_delay is None or self.stop.wait(self.restart_delay):
                    break
                print("capture stopped; restarting ffmpeg", file=sys.stderr)
        finally:
            self.close()

    def _stream(self):
        threading.Thread(target=self._drain_stderr, daemon=True).start()
        try:
            for kind, data in read_flv_video(self.proc.stdout):
                if self.stop.is_set():
                    break
                if kind == "config":
                    if self.csd is None:
                        self.send_video(START + data[0] + START + data[1])
                    self.csd = data
                    continue
                csd = self.csd
                nals = [n for n in data if n and n[0] & 0x1F != 9]
                kinds = {n[0] & 0x1F for n in nals}
                if csd is None or not kinds & {1, 5}:
                    continue
                if 5 in kinds and 7 not in kinds:
                    nals = list(csd) + nals
                self.send_video(b"".join(START + n for n in nals))
        finally:
            if self.proc.poll() is None:
                self.proc.kill()

    def _drain_stderr(self):
        for line in self.proc.stderr:
            sys.stderr.write(line.decode("utf-8", "replace"))

    def close(self):
        self.stop.set()
        if self.proc and self.proc.poll() is None:
            self.proc.kill()


def reply_start(magic, video_w, video_h, bitrate, screen_w, screen_h):
    body = (
        token_wire("STAR")
        + u16(video_w) + u16(video_h)
        + u32(bitrate)
        + u16(screen_w) + u16(screen_h)
        + u32(0) + u32(0)
    )
    return frame("MIRR", magic, 0, body)


def video_packet(data, angle=0):
    body = token_wire("VDAT") + u32(int(time.time() * 1000)) + u32(angle) + u32(len(data)) + data
    return frame("MIRR", int(time.time() * 1000) & 0xFFFFFFFF, 0, body)


def serve(conn, args):
    encoder = None
    lock = threading.Lock()

    def send_video(data):
        pkt = video_packet(data, args.angle)
        with lock:
            conn.sendall(pkt)

    try:
        while True:
            item = read_frame(conn)
            if item is None:
                print("HUD closed", file=sys.stderr)
                break
            name, magic, value, body = item
            if name == "KEEP":
                with lock:
                    conn.sendall(b"\x00\x00\x00\x00")
                continue
            print("rx %s magic=%08x value=%d body=%d" % (name, magic, value, len(body)), file=sys.stderr)
            if name == "SYNC":
                version = struct.unpack_from("<H", body)[0] if len(body) >= 2 else 0
                print("  sync version %d" % version, file=sys.stderr)
                pkt = frame("SYNC", magic, magic, u16(2) + u16(0) + u16(1) + u16(1) + u32(0))
                with lock:
                    conn.sendall(pkt)
            elif name == "LIVE":
                pkt = frame("LIVE", magic, magic, u32(1))
                with lock:
                    conn.sendall(pkt)
            elif name == "MIRR" and len(body) >= 4 and body[0:4][::-1] == b"STAR":
                if len(body) >= 16:
                    w, h, bitrate, fps = struct.unpack_from("<HHII", body, 4)
                else:
                    w, h, bitrate, fps = 1280, 720, 8000000, 30
                if w >= 0x8000:
                    w -= 0x10000
                if h >= 0x8000:
                    h -= 0x10000
                vw = even(w, 1280, 1920)
                vh = even(h, 720, 1080)
                if args.bitrate:
                    bitrate = args.bitrate
                elif bitrate <= 0 or bitrate > 20000000:
                    bitrate = 8000000
                if fps <= 0 or fps > 60:
                    fps = 30
                capture = monitor_region(args.monitor) if args.monitor else None
                sw, sh = capture[2:] if capture else screen_size()
                print("  start %dx%d @ %dfps %dbps (screen %dx%d)" % (vw, vh, fps, bitrate, sw, sh), file=sys.stderr)
                if capture:
                    print("  capture %s: %s" % (args.monitor, capture), file=sys.stderr)
                with lock:
                    conn.sendall(reply_start(magic, vw, vh, bitrate, sw, sh))
                if args.no_video:
                    continue
                if encoder:
                    encoder.close()
                encoder = Encoder(send_video, vw, vh, fps, bitrate, capture)
                encoder.start()
            elif name == "TCP_":
                print("  ignoring TCP relay request", file=sys.stderr)
    except (ConnectionError, ValueError, OSError) as exc:
        print("session ended: %s" % exc, file=sys.stderr)
    finally:
        if encoder:
            encoder.close()


def self_test():
    from unittest.mock import patch

    sample_monitors = [
        (r"\\.\DISPLAY3", (-1280, -141, 1280, 720), False),
        (r"\\.\DISPLAY1", (0, 0, 1920, 1080), True),
    ]
    with patch(__name__ + ".monitors", return_value=sample_monitors):
        assert monitor_region("display3") == (-1280, -141, 1280, 720)
        assert monitor_region(r"\\.\DISPLAY3") == (-1280, -141, 1280, 720)
        assert monitor_region("primary") == (0, 0, 1920, 1080)
        try:
            monitor_region("DISPLAY999")
        except ValueError:
            pass
        else:
            raise AssertionError("missing monitor should fail")
    enc = Encoder(lambda data: None, 1280, 720, 30, 2000000,
                  capture=(-1280, -141, 1280, 720))
    command = enc.command()
    capture_at = command.index("-offset_x")
    assert command[capture_at:capture_at + 6] == [
        "-offset_x", "-1280", "-offset_y", "-141", "-video_size", "1280x720"]
    assert capture_at + 6 == command.index("-i")
    assert "-offset_x" not in Encoder(
        lambda data: None, 1280, 720, 30, 2000000).command()
    pkt = reply_start(0x11111111, 1280, 720, 8000000, 1920, 1080)
    (length,) = struct.unpack_from("<I", pkt)
    assert length == len(pkt)
    assert pkt[4:8] == b"RRIM"
    assert pkt[16:20] == b"RATS"
    w, h, br, sw, sh, phone, bframe = struct.unpack_from("<HHIHHII", pkt, 20)
    assert (w, h, br, sw, sh, phone, bframe) == (1280, 720, 8000000, 1920, 1080, 0, 0)
    sync = frame("SYNC", 7, 7, u16(2) + u16(0) + u16(1) + u16(1) + u32(0))
    assert sync[4:8] == b"CNYS"
    assert struct.unpack_from("<H", sync, 16)[0] == 2
    sample = START + b"\x67\x42" + START + b"\x68\xce" + b"\x00\x00\x01\x65\x88" + START
    nals, rest = split_nals(sample)
    assert nals == [b"\x67\x42", b"\x68\xce", b"\x65\x88"]
    assert rest == START

    import io
    import shutil

    def replay(flv):
        class Proc:
            stdout = io.BytesIO(flv)
            stderr = []

            def poll(self):
                return 0

        sent = []
        enc = Encoder(sent.append, 1280, 720, 30, 2000000)
        enc._spawn = lambda cmd: Proc()
        enc.restart_delay = None
        enc.run()
        return sent

    def tag(kind, body):
        return (bytes([kind]) + len(body).to_bytes(3, "big") + bytes(7)
                + body + (11 + len(body)).to_bytes(4, "big"))

    def avcc(*nals):
        return b"".join(len(n).to_bytes(4, "big") + n for n in nals)

    sps, pps = b"\x67\x42\x00\x1f", b"\x68\xce\x38\x80"
    config = (b"\x01\x42\x00\x1f\xff\xe1" + len(sps).to_bytes(2, "big") + sps
              + b"\x01" + len(pps).to_bytes(2, "big") + pps)
    flv = (b"FLV\x01\x01" + (9).to_bytes(4, "big") + bytes(4)
           + tag(18, b"\x02")
           + tag(9, b"\x17\x00\x00\x00\x00" + config)
           + tag(9, b"\x17\x01\x00\x00\x00" + avcc(
               b"\x09\xf0", b"\x06\x05", b"\x65\x88", b"\x65\x99"))
           + tag(9, b"\x27\x01\x00\x00\x00" + avcc(b"\x09\xf0", b"\x41\x9a")))
    assert replay(flv) == [
        START + sps + START + pps,
        START + sps + START + pps + START + b"\x06\x05"
        + START + b"\x65\x88" + START + b"\x65\x99",
        START + b"\x41\x9a",
    ]
    runs = []

    def respawn(cmd):
        runs.append(cmd)
        if len(runs) == 3:
            restarted.stop.set()
        return type("Proc", (), {"stdout": io.BytesIO(flv), "stderr": [],
                                 "poll": lambda self: 0})()

    sent = []
    restarted = Encoder(sent.append, 1280, 720, 30, 2000000)
    restarted._spawn = respawn
    restarted.restart_delay = 0
    restarted.run()
    # Later runs continue the stream without another config packet.
    assert len(runs) == 3 and len(sent) == 5, (len(runs), len(sent))
    clip = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "hud-test", "test.h264")
    if os.path.exists(clip) and shutil.which("ffmpeg"):
        flv = subprocess.run([
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-r", "30",
            "-f", "h264", "-i", clip, "-c", "copy",
            "-f", "flv", "-flvflags", "no_duration_filesize", "-",
        ], stdout=subprocess.PIPE, check=True).stdout
        sent = replay(flv)
        assert [n[0] & 0x1F for n in split_nals(sent[0], True)[0]] == [7, 8]
        assert len(sent) == 61, len(sent)
        for pkt in sent[1:]:
            kinds = [n[0] & 0x1F for n in split_nals(pkt, True)[0]]
            assert 9 not in kinds
            assert sum(k in (1, 5) for k in kinds) == 1, kinds
        print("clip replay: csd + %d frames" % (len(sent) - 1))
    print("self-test ok")


def main():
    p = argparse.ArgumentParser(description="Send the Windows desktop to a Sagetech HUD")
    p.add_argument("--bind", default="0.0.0.0")
    p.add_argument("--port", type=int, default=PORT)
    p.add_argument("--bitrate", type=int, default=0, help="override HUD bitrate, bits/sec")
    p.add_argument("--angle", type=int, default=90,
                   help="VDAT orientation; 90 = landscape, so the HUD accepts touches on the whole "
                        "screen (0 limits touch to a portrait-phone strip in the middle)")
    p.add_argument("--no-video", action="store_true", help="handshake only, do not capture")
    p.add_argument("--list-monitors", action="store_true", help="list Windows monitor names and capture rectangles")
    p.add_argument("--monitor", help="capture only DISPLAYn (or primary), including a virtual monitor")
    p.add_argument("--self-test", action="store_true")
    args = p.parse_args()
    if args.self_test:
        self_test()
        return
    if args.list_monitors:
        for device, region, primary in monitors():
            print("%s: %dx%d at (%d, %d)%s" % (
                device, region[2], region[3], region[0], region[1],
                " primary" if primary else ""))
        return
    if args.monitor:
        try:
            monitor_region(args.monitor)
        except (ValueError, OSError) as exc:
            p.error(str(exc))
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((args.bind, args.port))
    srv.listen(1)
    print("listening on %s:%d" % (args.bind, args.port), file=sys.stderr)
    while True:
        conn, addr = srv.accept()
        print("HUD %s:%d" % addr, file=sys.stderr)
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        try:
            serve(conn, args)
        finally:
            conn.close()


if __name__ == "__main__":
    main()
