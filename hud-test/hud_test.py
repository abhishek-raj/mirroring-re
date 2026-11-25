#!/usr/bin/env python3
"""Phone-side test sender for the Sagetech HUD.

Listens on TCP 28329, the port the head unit dials on the hotspot gateway.
On STAR it loops a hardcoded color-bar clip instead of capturing the screen.
Close the Mirroring app first so this process can bind the port.
"""

import argparse
import os
import shutil
import subprocess
import socket
import struct
import sys
import threading
import time

PORT = 28329
FPS = 30
VIDEO_W = 1280
VIDEO_H = 720
BITRATE = 2000000
START = b"\x00\x00\x00\x01"
HERE = os.path.dirname(os.path.abspath(__file__))
CLIP = os.path.join(HERE, "test.h264")
CLIP_DIR = os.path.join(HERE, "clips")
REQUEST_LOG = os.path.join(HERE, "hud_requests.log")
PRESETS = ["800x480", "1024x576", "1024x600", "1280x480", "1280x720", "1920x720", "1920x1080"]
FONTS = [
    os.path.join(os.environ.get("PREFIX", "/data/data/com.termux/files/usr"), "share/fonts/TTF/DejaVuSans-Bold.ttf"),
    "/system/fonts/DroidSans-Bold.ttf",
    "/system/fonts/Roboto-Regular.ttf",
]


def token_wire(name):
    return name.encode("ascii")[::-1]


def u32(n):
    return struct.pack("<I", n & 0xFFFFFFFF)


def u16(n):
    return struct.pack("<H", n & 0xFFFF)


def frame(name, magic, value, body=b""):
    payload = token_wire(name) + u32(magic) + u32(value) + body
    return u32(4 + len(payload)) + payload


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


def load_clip(path):
    nals, _ = split_nals(open(path, "rb").read(), final=True)
    sps = pps = None
    units = []
    cur = []
    for nal in nals:
        kind = nal[0] & 0x1F
        if kind == 7:
            sps = START + nal
        elif kind == 8:
            pps = START + nal
        if kind == 9:
            if cur:
                units.append(b"".join(cur))
                cur = []
            continue
        cur.append(START + nal)
    if cur:
        units.append(b"".join(cur))
    if not sps or not pps or not units:
        raise RuntimeError("test clip is missing SPS, PPS, or frames")
    return sps + pps, units


def parse_size(text):
    w, h = text.lower().split("x")
    return int(w), int(h)


def clip_path(w, h):
    return os.path.join(CLIP_DIR, "bars_%dx%d.h264" % (w, h))


def make_clip(w, h):
    """Render a 2 s color-bar clip with its resolution burned in; cached."""
    path = clip_path(w, h)
    if os.path.exists(path):
        return path
    if not shutil.which("ffmpeg"):
        return None
    os.makedirs(CLIP_DIR, exist_ok=True)
    vf = []
    font = next((f for f in FONTS if os.path.exists(f)), None)
    if font:
        size = max(16, h // 8)
        vf.append("drawtext=fontfile=%s:text='%dx%d':fontsize=%d:fontcolor=white:box=1:"
                  "boxcolor=black@0.6:x=(w-tw)/2:y=(h-th)/2" % (font, w, h, size))
        vf.append("drawtext=fontfile=%s:text='frame %%{n}':fontsize=%d:fontcolor=yellow:"
                  "x=10:y=h-th-10" % (font, max(12, h // 20)))
    cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
           "-f", "lavfi", "-i", "testsrc2=size=%dx%d:rate=%d:duration=2" % (w, h, FPS)]
    if vf:
        cmd += ["-vf", ",".join(vf)]
    cmd += ["-c:v", "libx264", "-profile:v", "baseline", "-pix_fmt", "yuv420p",
            "-bf", "0", "-g", str(FPS), "-b:v", str(BITRATE),
            "-x264-params", "repeat-headers=1:aud=1", "-f", "h264", path + ".tmp"]
    try:
        subprocess.run(cmd, check=True, timeout=120)
    except (subprocess.SubprocessError, OSError) as exc:
        log("ffmpeg failed for %dx%d: %s" % (w, h, exc))
        return None
    os.replace(path + ".tmp", path)
    return path


def pick_size(req_w, req_h, forced):
    """Choose what to send: forced size, else the HUD's request if sane, else 1280x720."""
    if forced:
        return forced
    if 64 <= req_w <= 4096 and 64 <= req_h <= 4096:
        return req_w & ~1, req_h & ~1
    return VIDEO_W, VIDEO_H


class ClipCache:
    def __init__(self, default):
        self.clips = {(VIDEO_W, VIDEO_H): default}

    def get(self, w, h):
        if (w, h) not in self.clips:
            path = make_clip(w, h)
            if path is None:
                log("no clip for %dx%d, falling back to %dx%d" % (w, h, VIDEO_W, VIDEO_H))
                return VIDEO_W, VIDEO_H, self.clips[(VIDEO_W, VIDEO_H)]
            self.clips[(w, h)] = load_clip(path)
        return w, h, self.clips[(w, h)]


def record_request(text):
    with open(REQUEST_LOG, "a") as f:
        f.write(time.strftime("%Y-%m-%d %H:%M:%S  ") + text + "\n")


def reply_start(magic, w=VIDEO_W, h=VIDEO_H):
    body = (
        token_wire("STAR")
        + u16(w) + u16(h) + u32(BITRATE)
        + u16(w) + u16(h)
        + u32(0) + u32(0)
    )
    return frame("MIRR", magic, 0, body)


def video_packet(data):
    body = token_wire("VDAT") + u32(int(time.time() * 1000)) + u32(0) + u32(len(data)) + data
    return frame("MIRR", int(time.time() * 1000) & 0xFFFFFFFF, 0, body)


class Stream(threading.Thread):
    def __init__(self, conn, lock, csd, units):
        super().__init__(daemon=True)
        self.conn = conn
        self.lock = lock
        self.csd = csd
        self.units = units
        self.stop = threading.Event()
        self.frames = 0

    def run(self):
        try:
            with self.lock:
                self.conn.sendall(video_packet(self.csd))
            nxt = time.monotonic()
            i = 0
            while not self.stop.is_set():
                with self.lock:
                    self.conn.sendall(video_packet(self.units[i % len(self.units)]))
                self.frames += 1
                i += 1
                nxt += 1.0 / FPS
                delay = nxt - time.monotonic()
                if delay > 0:
                    self.stop.wait(delay)
                else:
                    nxt = time.monotonic()
        except (BrokenPipeError, ConnectionError, OSError):
            self.stop.set()

    def close(self):
        self.stop.set()


def log(msg):
    print(time.strftime("%H:%M:%S") + "  " + msg, flush=True)


def session(conn, cache, forced=None):
    lock = threading.Lock()
    stream = None
    try:
        while True:
            item = read_frame(conn)
            if item is None:
                log("HUD closed the connection")
                break
            name, magic, value, body = item
            if name == "KEEP":
                with lock:
                    conn.sendall(b"\x00\x00\x00\x00")
                continue
            if name == "MIRR" and body[0:4][::-1] == b"VDAT":
                continue
            log("rx %s  magic=%08x  %d bytes" % (name, magic, len(body)))
            if name == "SYNC":
                version = struct.unpack_from("<H", body)[0] if len(body) >= 2 else 0
                log("sync version %d, replying v2" % version)
                record_request("SYNC version=%d body=%s" % (version, body.hex()))
                with lock:
                    conn.sendall(frame("SYNC", magic, magic, u16(2) + u16(0) + u16(1) + u16(1) + u32(0)))
            elif name == "LIVE":
                with lock:
                    conn.sendall(frame("LIVE", magic, magic, u32(1)))
            elif name == "MIRR" and len(body) >= 4 and body[0:4][::-1] == b"STAR":
                req_w = req_h = 0
                if len(body) >= 16:
                    req_w, req_h, bitrate, fps = struct.unpack_from("<HHii", body, 4)
                    log("HUD asked %dx%d @ %d fps, %d bps" % (req_w, req_h, fps, bitrate))
                    record_request("STAR %dx%d fps=%d bitrate=%d body=%s"
                                   % (req_w, req_h, fps, bitrate, body.hex()))
                else:
                    record_request("STAR short body=%s" % body.hex())
                w, h, (csd, units) = cache.get(*pick_size(req_w, req_h, forced))
                log("sending test bars %dx%d" % (w, h))
                with lock:
                    conn.sendall(reply_start(magic, w, h))
                if stream:
                    stream.close()
                stream = Stream(conn, lock, csd, units)
                stream.start()
            elif name == "TCP_":
                log("ignoring TCP relay request")
            else:
                log("unhandled, head %s" % body[:16].hex())
    except (ConnectionError, ValueError, OSError) as exc:
        log("session ended: %s" % exc)
    finally:
        if stream:
            stream.close()
            log("sent %d frames" % stream.frames)


def serve(bind, port, cache, forced=None, once=False):
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        srv.bind((bind, port))
    except OSError as exc:
        log("cannot bind %s:%d (%s)" % (bind, port, exc))
        log("close Mirroring first: am force-stop com.sagetech.mirroringapp")
        return 1
    srv.listen(1)
    log("waiting for the HUD on %s:%d" % (bind, port))
    log("hotspot on, Mirroring app closed. Clip is color bars, not the desktop.")
    while True:
        conn, addr = srv.accept()
        log("HUD connected from %s:%d" % addr)
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        try:
            session(conn, cache, forced)
        finally:
            conn.close()
        if once:
            return 0


def self_test():
    global REQUEST_LOG
    REQUEST_LOG = os.devnull
    csd, units = load_clip(CLIP)
    assert csd.startswith(START)
    assert [n[0] & 0x1F for n in split_nals(csd, True)[0]] == [7, 8]
    assert all(any(n[0] & 0x1F in (1, 5) for n in split_nals(u, True)[0]) for u in units)
    assert len(units) >= 30
    probe = socket.socket()
    probe.bind(("127.0.0.1", 0))
    port = probe.getsockname()[1]
    probe.close()
    holder = {}

    def run():
        holder["rc"] = serve("127.0.0.1", port, ClipCache((csd, units)), once=True)

    server = threading.Thread(target=run, daemon=True)
    server.start()
    client = socket.socket()
    for _ in range(50):
        try:
            client.connect(("127.0.0.1", port))
            break
        except ConnectionRefusedError:
            time.sleep(0.05)
    else:
        raise SystemExit("server did not start")
    client.sendall(frame("SYNC", 0x42, 0, u16(2) + u16(0) + u16(1) + u16(1) + u32(0)))
    name, magic, value, body = read_frame(client)
    assert (name, magic, value) == ("SYNC", 0x42, 0x42), (name, magic, value)
    assert struct.unpack_from("<H", body)[0] == 2
    client.sendall(frame("MIRR", 0x99, 0, token_wire("STAR") + u16(800) + u16(480) + u32(4000000) + u32(30)))
    name, magic, value, body = read_frame(client)
    assert name == "MIRR" and body[0:4][::-1] == b"STAR"
    w, h = struct.unpack_from("<HH", body, 4)
    expect = (800, 480) if shutil.which("ffmpeg") else (VIDEO_W, VIDEO_H)
    assert (w, h) == expect, (w, h)
    seen = 0
    deadline = time.time() + 3
    while seen < 5 and time.time() < deadline:
        item = read_frame(client)
        assert item and item[0] == "MIRR" and item[3][0:4][::-1] == b"VDAT"
        (n,) = struct.unpack_from("<I", item[3], 12)
        payload = item[3][16:16 + n]
        assert payload.startswith(START)
        seen += 1
    client.close()
    server.join(5)
    assert seen >= 5
    print("self-test ok (%d frames, %d access units)" % (seen, len(units)))


def main():
    p = argparse.ArgumentParser(description="Send a test clip to the car HUD")
    p.add_argument("--bind", default="0.0.0.0")
    p.add_argument("--port", type=int, default=PORT)
    p.add_argument("--size", help="always send this size, e.g. 800x480, whatever the HUD asks")
    p.add_argument("--clip", help="loop this 1280x720 Annex-B .h264 file instead of color bars")
    p.add_argument("--pregen", action="store_true", help="render clips for common sizes and exit")
    p.add_argument("--self-test", action="store_true")
    args = p.parse_args()
    if args.self_test:
        self_test()
        return
    if args.pregen:
        for size in PRESETS:
            path = make_clip(*parse_size(size))
            log("%s -> %s" % (size, path or "FAILED"))
        return
    forced = parse_size(args.size) if args.size else None
    cache = ClipCache(load_clip(args.clip or CLIP))
    if args.clip and not forced:
        forced = (VIDEO_W, VIDEO_H)
    log("requests are logged to %s" % REQUEST_LOG)
    if forced:
        log("forcing %dx%d" % forced)
    sys.exit(serve(args.bind, args.port, cache, forced) or 0)


if __name__ == "__main__":
    main()
