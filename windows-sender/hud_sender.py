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


class Encoder(threading.Thread):
    def __init__(self, send_video, width, height, fps, bitrate):
        super().__init__(daemon=True)
        self.send_video = send_video
        self.width = width
        self.height = height
        self.fps = fps
        self.bitrate = bitrate
        self.proc = None
        self.stop = threading.Event()

    def _spawn(self, cmd):
        return subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)

    def run(self):
        cmd = [
            "ffmpeg", "-hide_banner", "-loglevel", "error",
            "-f", "gdigrab", "-framerate", str(self.fps), "-i", "desktop",
            "-vf", "scale=%d:%d:force_original_aspect_ratio=decrease,pad=%d:%d:(ow-iw)/2:(oh-ih)/2" % (
                self.width, self.height, self.width, self.height),
            "-c:v", "libx264", "-profile:v", "baseline", "-pix_fmt", "yuv420p",
            "-bf", "0", "-g", str(self.fps), "-keyint_min", str(self.fps),
            "-b:v", str(self.bitrate), "-maxrate", str(self.bitrate),
            "-bufsize", str(self.bitrate),
            "-x264-params", "repeat-headers=1:aud=1",
            "-f", "h264", "-",
        ]
        try:
            self.proc = self._spawn(cmd)
        except FileNotFoundError:
            print("ffmpeg not on PATH; handshake only", file=sys.stderr)
            return
        threading.Thread(target=self._drain_stderr, daemon=True).start()
        buf = b""
        sps = pps = None
        sent_csd = False
        prefix = b""
        try:
            while not self.stop.is_set():
                chunk = self.proc.stdout.read1(65536)
                if not chunk:
                    break
                buf += chunk
                nals, buf = split_nals(buf)
                for nal in nals:
                    kind = nal[0] & 0x1F
                    raw = START + nal
                    if kind == 9:
                        continue
                    if kind == 7:
                        sps = raw
                    elif kind == 8:
                        pps = raw
                        if sps and not sent_csd:
                            self.send_video(sps + pps)
                            sent_csd = True
                    if kind in (1, 5):
                        if sent_csd:
                            self.send_video(prefix + raw)
                        prefix = b""
                    else:
                        prefix += raw
        finally:
            self.close()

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
        pkt = video_packet(data)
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
                sw, sh = screen_size()
                print("  start %dx%d @ %dfps %dbps (screen %dx%d)" % (vw, vh, fps, bitrate, sw, sh), file=sys.stderr)
                with lock:
                    conn.sendall(reply_start(magic, vw, vh, bitrate, sw, sh))
                if args.no_video:
                    continue
                if encoder:
                    encoder.close()
                encoder = Encoder(send_video, vw, vh, fps, bitrate)
                encoder.start()
            elif name == "TCP_":
                print("  ignoring TCP relay request", file=sys.stderr)
    except (ConnectionError, ValueError, OSError) as exc:
        print("session ended: %s" % exc, file=sys.stderr)
    finally:
        if encoder:
            encoder.close()


def self_test():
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
    clip = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "hud-test", "test.h264")
    if os.path.exists(clip):
        data = open(clip, "rb").read()

        class Feed:
            pos = 0

            def read1(self, n):
                out = data[self.pos:self.pos + 4096]
                self.pos += 4096
                return out

        class Proc:
            stdout = Feed()
            stderr = []

            def poll(self):
                return 0

        sent = []
        enc = Encoder(sent.append, 1280, 720, 30, 2000000)
        enc._spawn = lambda cmd: Proc()
        enc.run()
        assert [n[0] & 0x1F for n in split_nals(sent[0], True)[0]] == [7, 8]
        assert len(sent) == 60, len(sent)
        assert all(n[0] & 0x1F != 9 for pkt in sent for n in split_nals(pkt, True)[0])
        print("clip replay: csd + %d frames" % (len(sent) - 1))
    print("self-test ok")


def main():
    p = argparse.ArgumentParser(description="Send the Windows desktop to a Sagetech HUD")
    p.add_argument("--bind", default="0.0.0.0")
    p.add_argument("--port", type=int, default=PORT)
    p.add_argument("--bitrate", type=int, default=0, help="override HUD bitrate, bits/sec")
    p.add_argument("--no-video", action="store_true", help="handshake only, do not capture")
    p.add_argument("--self-test", action="store_true")
    args = p.parse_args()
    if args.self_test:
        self_test()
        return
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
