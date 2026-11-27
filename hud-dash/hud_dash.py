#!/usr/bin/env python3
"""Live dashboard for the Sagetech HUD: clock, speed and an OpenStreetMap view.

Frames are drawn with Pillow, encoded by ffmpeg and served on TCP 28329 with
the same protocol as hud-test/hud_test.py. Turn the hotspot on and close the
Mirroring app first. Position comes from termux-location (Termux:API).
"""

import argparse
import json
import math
import os
import queue
import signal
import socket
import struct
import subprocess
import sys
import threading
import time
import urllib.request

from PIL import Image, ImageDraw, ImageFont

PORT = 28329
W, H = 1280, 720
FPS = 15
BITRATE = 2000000
START = b"\x00\x00\x00\x01"
PANEL_W = 440
MAP_W, MAP_H = W - PANEL_W, H
ZOOM = 16
MIN_ZOOM, MAX_ZOOM = 10, 19
AUTO_HOLD = 4.0
CONTROL = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".control")
NOTIFY_ID = "hud-dash"
TILE_URL = "https://tile.openstreetmap.org/{z}/{x}/{y}.png"
USER_AGENT = "hud-dash/0.1 (personal in-car display prototype)"
TILE_DIR = os.path.expanduser("~/.cache/hud-dash/tiles")
MUSIC_POLL = 3.0
MUSIC_STALE = 120.0
# Notification groups/tags used by media-player notifications (YouTube Music
# uses "PlaybackNotificationsGroup").
MEDIA_HINTS = ("playback", "media", "player", "nowplaying", "now_playing")
PREFIX = os.environ.get("PREFIX", "/data/data/com.termux/files/usr")
FONTS = [
    os.path.join(PREFIX, "share/fonts/TTF/DejaVuSans-Bold.ttf"),
    "/system/fonts/DroidSans-Bold.ttf",
    "/system/fonts/Roboto-Regular.ttf",
]


def log(msg):
    print(time.strftime("%H:%M:%S") + "  " + msg, flush=True)


# ---------------------------------------------------------------- protocol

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


def reply_start(magic):
    body = (token_wire("STAR") + u16(W) + u16(H) + u32(BITRATE)
            + u16(W) + u16(H) + u32(0) + u32(0))
    return frame("MIRR", magic, 0, body)


def video_packet(data):
    now = int(time.time() * 1000)
    body = token_wire("VDAT") + u32(now) + u32(0) + u32(len(data)) + data
    return frame("MIRR", now & 0xFFFFFFFF, 0, body)


def split_nals(buf, final=False):
    """Split Annex-B data on 3- or 4-byte start codes; return (nals, rest)."""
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


# ---------------------------------------------------------------- location

class Location(threading.Thread):
    """Keeps the latest fix by polling `termux-location -r once`."""

    def __init__(self, fake=None):
        super().__init__(daemon=True)
        self.lock = threading.Lock()
        self.fix = None
        self.updated = 0.0
        self.error = None
        self.no_fix = False
        self.fake = fake
        if fake:
            self.fix = {"latitude": fake[0], "longitude": fake[1], "speed": 0.0,
                        "bearing": 0.0, "accuracy": 0.0, "provider": "fake"}
            self.updated = time.time()

    def get(self):
        with self.lock:
            return (dict(self.fix) if self.fix else None), self.updated

    def _set(self, fix):
        if "error" in fix and self.error != fix["error"]:
            self.error = fix["error"]
            log("termux-location: %s" % self.error)
        if "latitude" in fix and "longitude" in fix:
            with self.lock:
                self.fix = fix
                self.updated = time.time()

    def _once(self, provider, timeout):
        """One fix; True if it produced a position."""
        try:
            out = subprocess.run(["termux-location", "-p", provider, "-r", "once"],
                                 capture_output=True, timeout=timeout).stdout
            fix = json.loads(out or b"{}")
        except subprocess.TimeoutExpired:
            return False
        except (subprocess.SubprocessError, ValueError):
            return False
        self._set(fix)
        if "latitude" in fix:
            self.no_fix = False
            return True
        return False

    def run(self):
        # Poll single fixes: `-r updates` in Termux:API 0.53 dies after the
        # first fix ("JSON must have only one top-level value") and never exits.
        if self.fake:
            return
        try:
            self._once("network", 20)
        except OSError as exc:
            log("termux-location unavailable: %s" % exc)
            return
        gps_misses = 0
        while True:
            if self._once("gps", 15):
                gps_misses = 0
                time.sleep(0.5)
                continue
            gps_misses += 1
            if gps_misses == 1 or gps_misses % 10 == 0:
                log("no GPS fix (%d tries), using network location" % gps_misses)
            if not self._once("network", 15) and not self.no_fix:
                self.no_fix = True
                log("no location from GPS or network; is Location switched on?")
            time.sleep(2)


# ---------------------------------------------------------------- now playing

def pick_now_playing(notifications):
    """(title, artist) from a termux-notification-list result, or None.

    Only media-playback notifications are considered; everything else
    (messages etc.) is ignored and never stored.
    """
    for n in notifications:
        hint = ("%s %s" % (n.get("group") or "", n.get("tag") or "")).lower()
        if n.get("title") and any(h in hint for h in MEDIA_HINTS):
            return n["title"], n.get("content") or ""
    return None


class NowPlaying(threading.Thread):
    """Polls `termux-notification-list` for the media notification."""

    def __init__(self):
        super().__init__(daemon=True)
        self.track = None

    def run(self):
        # termux-notification-list sometimes prints nothing or hangs; keep the
        # last song through such failures and back off instead of clearing it.
        failures = 0
        while True:
            try:
                out = subprocess.run(["termux-notification-list"], capture_output=True,
                                     timeout=10).stdout
                if not out.strip():
                    raise ValueError("empty output")
                self.track = pick_now_playing(json.loads(out))
                if failures >= 3:
                    log("now playing: notification list is back")
                failures = 0
            except (OSError, subprocess.SubprocessError, ValueError) as exc:
                failures += 1
                if failures == 3:
                    log("now playing: notification list failing (%s)" % exc)
                if failures * MUSIC_POLL >= MUSIC_STALE:
                    self.track = None
            time.sleep(MUSIC_POLL if failures < 3 else MUSIC_POLL * 3)


# ---------------------------------------------------------------- zoom

def speed_zoom(kmh):
    if kmh < 25:
        return 17
    if kmh < 55:
        return 16
    if kmh < 90:
        return 15
    return 14


class Zoom(threading.Thread):
    """Speed-based zoom plus a manual offset from notification buttons.

    Buttons append "in", "out" or "auto" to CONTROL; this thread consumes it.
    """

    def __init__(self, location, fixed=None, notify=True):
        super().__init__(daemon=True)
        self.location = location
        self.auto_on = fixed is None
        self.auto = fixed if fixed is not None else ZOOM
        self.offset = 0
        self.notify = notify
        self.candidate = None
        self.since = 0.0

    @property
    def value(self):
        return max(MIN_ZOOM, min(MAX_ZOOM, self.auto + self.offset))

    def label(self):
        if not self.auto_on:
            return "zoom %d" % self.value
        if self.offset:
            return "zoom %d (auto %+d)" % (self.value, self.offset)
        return "zoom %d (auto)" % self.value

    def command(self, cmd):
        if cmd == "in" and self.value < MAX_ZOOM:
            self.offset += 1
        elif cmd == "out" and self.value > MIN_ZOOM:
            self.offset -= 1
        elif cmd == "auto":
            self.offset = 0

    def _poll_control(self):
        work = CONTROL + ".work"
        try:
            os.replace(CONTROL, work)
        except FileNotFoundError:
            return
        with open(work) as f:
            for line in f:
                self.command(line.strip())
        os.remove(work)

    def _update_auto(self):
        if not self.auto_on:
            return
        fix, _ = self.location.get()
        if not fix or fix.get("speed") is None:
            return
        target = speed_zoom(fix["speed"] * 3.6)
        now = time.monotonic()
        if target == self.auto:
            self.candidate = None
        elif target != self.candidate:
            self.candidate, self.since = target, now
        elif now - self.since >= AUTO_HOLD:
            self.auto, self.candidate = target, None

    def _post(self):
        q = "'%s'" % CONTROL
        cmd = ["termux-notification", "--id", NOTIFY_ID, "--ongoing", "--alert-once",
               "--priority", "high", "--icon", "map",
               "--title", "HUD dashboard", "--content", self.label(),
               "--button1", "Zoom \u2212", "--button1-action", "echo out >> " + q,
               "--button2", "Auto", "--button2-action", "echo auto >> " + q,
               "--button3", "Zoom +", "--button3-action", "echo in >> " + q]
        try:
            subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        except OSError:
            self.notify = False

    def remove_notification(self):
        if self.notify:
            subprocess.run(["termux-notification-remove", NOTIFY_ID],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def run(self):
        shown = None
        while True:
            self._poll_control()
            self._update_auto()
            if self.notify and self.label() != shown:
                shown = self.label()
                self._post()
                log(shown)
            time.sleep(0.3)


# ---------------------------------------------------------------- map tiles

class Tiles(threading.Thread):
    """Disk and memory cache for OSM tiles, fetched politely one at a time."""

    def __init__(self, offline=False):
        super().__init__(daemon=True)
        self.mem = {}
        self.pending = set()
        self.q = queue.Queue()
        self.offline = offline
        self.version = 0
        os.makedirs(TILE_DIR, exist_ok=True)

    def path(self, z, x, y):
        return os.path.join(TILE_DIR, str(z), str(x), "%d.png" % y)

    def get(self, z, x, y):
        key = (z, x, y)
        if key in self.mem:
            return self.mem[key]
        p = self.path(z, x, y)
        if os.path.exists(p):
            try:
                img = Image.open(p).convert("RGB")
                self._remember(key, img)
                return img
            except OSError:
                os.remove(p)
        if not self.offline and key not in self.pending:
            self.pending.add(key)
            self.q.put(key)
        return None

    def _remember(self, key, img):
        if len(self.mem) > 200:
            self.mem.clear()
        self.mem[key] = img

    def run(self):
        while True:
            z, x, y = self.q.get()
            p = self.path(z, x, y)
            try:
                req = urllib.request.Request(TILE_URL.format(z=z, x=x, y=y),
                                             headers={"User-Agent": USER_AGENT})
                data = urllib.request.urlopen(req, timeout=15).read()
                os.makedirs(os.path.dirname(p), exist_ok=True)
                with open(p + ".tmp", "wb") as f:
                    f.write(data)
                os.replace(p + ".tmp", p)
                self.version += 1
            except OSError as exc:
                log("tile %d/%d/%d failed: %s" % (z, x, y, exc))
                time.sleep(2)
            finally:
                self.pending.discard((z, x, y))


def world_px(lat, lon, z):
    n = 256 * (2 ** z)
    lat = max(-85.0, min(85.0, lat))
    x = (lon + 180.0) / 360.0 * n
    r = math.radians(lat)
    y = (1.0 - math.log(math.tan(r) + 1.0 / math.cos(r)) / math.pi) / 2.0 * n
    return x, y


# ---------------------------------------------------------------- renderer

def load_font(size):
    for f in FONTS:
        if os.path.exists(f):
            return ImageFont.truetype(f, size)
    return ImageFont.load_default()


class Dashboard:
    def __init__(self, location, tiles, zoom, music=None):
        self.location = location
        self.tiles = tiles
        self.zoom = zoom
        self.music = music
        self.f_clock = load_font(120)
        self.f_big = load_font(96)
        self.f_mid = load_font(36)
        self.f_song = load_font(28)
        self.f_small = load_font(22)
        self.map_key = None
        self.map_img = None
        self.frame_key = None
        self.frame_bytes = None

    def _map(self, fix):
        if not fix:
            return None
        z = self.zoom.value
        cx, cy = world_px(fix["latitude"], fix["longitude"], z)
        key = (int(cx), int(cy), z, self.tiles.version)
        if key == self.map_key:
            return self.map_img
        img = Image.new("RGB", (MAP_W, MAP_H), (40, 40, 48))
        left, top = cx - MAP_W / 2, cy - MAP_H / 2
        n = 2 ** z
        for ty in range(int(top // 256), int((top + MAP_H) // 256) + 1):
            if not 0 <= ty < n:
                continue
            for tx in range(int(left // 256), int((left + MAP_W) // 256) + 1):
                tile = self.tiles.get(z, tx % n, ty)
                if tile is not None:
                    img.paste(tile, (int(tx * 256 - left), int(ty * 256 - top)))
        self.map_key, self.map_img = key, img
        return img

    def _marker(self, d, fix):
        cx, cy = PANEL_W + MAP_W // 2, MAP_H // 2
        speed = fix.get("speed") or 0.0
        if speed > 1.0 and fix.get("bearing") is not None:
            a = math.radians(fix["bearing"])
            pts = []
            for ang, r in ((0, 30), (140, 22), (180, 8), (220, 22)):
                t = a + math.radians(ang)
                pts.append((cx + r * math.sin(t), cy - r * math.cos(t)))
            d.polygon(pts, fill=(30, 120, 255), outline=(255, 255, 255), width=3)
        else:
            d.ellipse((cx - 14, cy - 14, cx + 14, cy + 14), fill=(30, 120, 255),
                      outline=(255, 255, 255), width=4)

    def _fit(self, d, text, font, width):
        if d.textlength(text, font=font) <= width:
            return text
        while text and d.textlength(text + "\u2026", font=font) > width:
            text = text[:-1]
        return text.rstrip() + "\u2026"

    def _track(self, d, track):
        title, artist = track
        d.line((40, 628, PANEL_W - 40, 628), fill=(60, 65, 80), width=2)
        d.text((40, 662), "\u266b", font=self.f_song, fill=(120, 220, 140), anchor="lm")
        d.text((80, 662), self._fit(d, title, self.f_song, PANEL_W - 120),
               font=self.f_song, fill=(255, 255, 255), anchor="lm")
        if artist:
            d.text((80, 698), self._fit(d, artist, self.f_small, PANEL_W - 120),
                   font=self.f_small, fill=(170, 180, 200), anchor="lm")

    def render(self):
        fix, updated = self.location.get()
        now = time.localtime()
        age = int(time.time() - updated) if fix else -1
        mkey = None
        if fix:
            mkey = (round(fix["latitude"], 6), round(fix["longitude"], 6),
                    round(fix.get("speed") or 0, 1), round(fix.get("bearing") or 0))
        track = self.music.track if self.music else None
        key = (time.strftime("%H%M%S", now), mkey, self.tiles.version, age // 10,
               self.zoom.label(), track)
        if key == self.frame_key:
            return self.frame_bytes

        img = Image.new("RGB", (W, H), (12, 14, 20))
        d = ImageDraw.Draw(img)
        mp = self._map(fix)
        if mp is not None:
            img.paste(mp, (PANEL_W, 0))
            self._marker(d, fix)
            d.text((W - 10, H - 8), "\u00a9 OpenStreetMap contributors",
                   font=self.f_small, fill=(20, 20, 20), anchor="rd")
            zl = self.zoom.label()
            box = d.textbbox((W - 12, 12), zl, font=self.f_small, anchor="rt")
            d.rectangle((box[0] - 8, box[1] - 6, box[2] + 8, box[3] + 6), fill=(12, 14, 20))
            d.text((W - 12, 12), zl, font=self.f_small, fill=(200, 210, 230), anchor="rt")
        else:
            msg = "waiting for location\u2026"
            if self.location.error:
                msg = "location permission needed"
            elif self.location.no_fix:
                msg = "no location \u2013 is Location on?"
            d.text((PANEL_W + MAP_W // 2, H // 2), msg, font=self.f_mid,
                   fill=(200, 200, 200), anchor="mm")

        d.text((PANEL_W // 2, 140), time.strftime("%H:%M", now), font=self.f_clock,
               fill=(255, 255, 255), anchor="mm")
        d.text((PANEL_W // 2, 245), time.strftime("%a %d %b  :%S", now), font=self.f_mid,
               fill=(170, 180, 200), anchor="mm")
        d.line((40, 300, PANEL_W - 40, 300), fill=(60, 65, 80), width=2)
        if fix:
            kmh = (fix.get("speed") or 0.0) * 3.6
            d.text((PANEL_W // 2, 400), "%d" % round(kmh), font=self.f_big,
                   fill=(120, 220, 140), anchor="mm")
            d.text((PANEL_W // 2, 470), "km/h", font=self.f_mid, fill=(170, 180, 200), anchor="mm")
            d.text((PANEL_W // 2, 560), "%.5f, %.5f" % (fix["latitude"], fix["longitude"]),
                   font=self.f_small, fill=(170, 180, 200), anchor="mm")
            status = "%s \u00b1%dm" % (fix.get("provider", "?"), round(fix.get("accuracy") or 0))
            if age >= 10:
                status += "  (%ds old)" % age
            d.text((PANEL_W // 2, 600), status, font=self.f_small,
                   fill=(220, 160, 80) if age >= 10 else (120, 130, 150), anchor="mm")
        else:
            d.text((PANEL_W // 2, 420), "no GPS fix", font=self.f_mid,
                   fill=(220, 160, 80), anchor="mm")
        if track:
            self._track(d, track)

        self.frame_key, self.frame_bytes = key, img.tobytes()
        return self.frame_bytes


# ---------------------------------------------------------------- encoder

class Pipeline:
    """Dashboard frames -> ffmpeg (H.264) -> one VDAT packet per access unit."""

    def __init__(self, dash, send):
        self.dash = dash
        self.send = send
        self.stop = threading.Event()
        self.frames = 0
        cmd = [
            "ffmpeg", "-hide_banner", "-loglevel", "error",
            "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", "%dx%d" % (W, H), "-r", str(FPS), "-i", "-",
            "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
            "-profile:v", "baseline", "-pix_fmt", "yuv420p", "-bf", "0",
            "-g", str(FPS), "-b:v", str(BITRATE), "-maxrate", str(BITRATE),
            "-bufsize", str(BITRATE),
            "-x264-params", "repeat-headers=1:aud=1:sliced-threads=0",
            "-f", "h264", "-",
        ]
        self.proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        threading.Thread(target=self._feed, daemon=True).start()
        threading.Thread(target=self._drain, daemon=True).start()

    def _feed(self):
        nxt = time.monotonic()
        try:
            while not self.stop.is_set():
                self.proc.stdin.write(self.dash.render())
                nxt += 1.0 / FPS
                delay = nxt - time.monotonic()
                if delay > 0:
                    self.stop.wait(delay)
                else:
                    nxt = time.monotonic()
        except (BrokenPipeError, OSError, ValueError):
            pass
        finally:
            self.close()

    def _drain(self):
        buf = b""
        sps = None
        sent_csd = False
        au = []
        try:
            while not self.stop.is_set():
                chunk = self.proc.stdout.read1(65536)
                if not chunk:
                    break
                buf += chunk
                nals, buf = split_nals(buf)
                for nal in nals:
                    kind = nal[0] & 0x1F
                    if kind == 9:
                        if au and sent_csd and any(n[0] & 0x1F in (1, 5) for n in au):
                            self.send(b"".join(START + n for n in au))
                            self.frames += 1
                        au = []
                        continue
                    if kind == 7:
                        sps = START + nal
                    elif kind == 8 and sps and not sent_csd:
                        self.send(sps + START + nal)
                        sent_csd = True
                    au.append(nal)
        except (BrokenPipeError, ConnectionError, OSError):
            pass
        finally:
            self.close()

    def close(self):
        self.stop.set()
        if self.proc.poll() is None:
            self.proc.kill()


# ---------------------------------------------------------------- server

def session(conn, dash):
    lock = threading.Lock()
    pipe = None

    def send(data):
        with lock:
            conn.sendall(video_packet(data))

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
                with lock:
                    conn.sendall(frame("SYNC", magic, magic, u16(2) + u16(0) + u16(1) + u16(1) + u32(0)))
            elif name == "LIVE":
                with lock:
                    conn.sendall(frame("LIVE", magic, magic, u32(1)))
            elif name == "MIRR" and body[0:4][::-1] == b"STAR":
                if len(body) >= 16:
                    rw, rh, rb, rf = struct.unpack_from("<HHii", body, 4)
                    log("HUD asked %dx%d @ %d fps, %d bps; sending dashboard %dx%d @ %d fps"
                        % (rw, rh, rf, rb, W, H, FPS))
                with lock:
                    conn.sendall(reply_start(magic))
                if pipe:
                    pipe.close()
                pipe = Pipeline(dash, send)
            else:
                log("unhandled, head %s" % body[:16].hex())
    except (ConnectionError, ValueError, OSError) as exc:
        log("session ended: %s" % exc)
    finally:
        if pipe:
            pipe.close()
            log("sent %d frames" % pipe.frames)


def serve(bind, port, dash, once=False):
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        srv.bind((bind, port))
    except OSError as exc:
        log("cannot bind %s:%d (%s); is Mirroring or hud_test.py running?" % (bind, port, exc))
        return 1
    srv.listen(1)
    log("waiting for the HUD on %s:%d" % (bind, port))
    while True:
        conn, addr = srv.accept()
        log("HUD connected from %s:%d" % addr)
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        try:
            session(conn, dash)
        finally:
            conn.close()
        if once:
            return 0


# ---------------------------------------------------------------- tests

def self_test():
    loc = Location(fake=(51.5007, -0.1246))
    zoom = Zoom(loc, notify=False)
    assert zoom.value == 16
    loc.fix["speed"] = 100 / 3.6
    zoom._update_auto()
    assert zoom.value == 16
    zoom.since -= AUTO_HOLD
    zoom._update_auto()
    assert zoom.value == 14
    for cmd in ("in", "in", "in"):
        zoom.command(cmd)
    assert zoom.value == 17 and zoom.label() == "zoom 17 (auto +3)"
    zoom.command("auto")
    assert zoom.value == 14
    for _ in range(20):
        zoom.command("out")
    assert zoom.value == MIN_ZOOM
    zoom.command("auto")
    loc.fix["speed"] = 0.0
    assert pick_now_playing([
        {"packageName": "com.whatsapp", "group": "group_key_messages", "title": "Bob", "content": "hi"},
        {"packageName": "x.music", "group": "", "tag": "FRESH_MUSIC", "title": "New", "content": "x"},
        {"packageName": "x.music", "group": "PlaybackNotificationsGroup", "tag": "",
         "title": "Die Young", "content": "Ke$ha"},
    ]) == ("Die Young", "Ke$ha")
    assert pick_now_playing([{"group": "group_key_messages", "title": "Bob"}]) is None
    music = NowPlaying()
    music.track = ("A very long song title that will not fit in the panel", "Artist")
    dash = Dashboard(loc, Tiles(offline=True), zoom, music)
    assert len(dash.render()) == W * H * 3
    probe = socket.socket()
    probe.bind(("127.0.0.1", 0))
    port = probe.getsockname()[1]
    probe.close()
    server = threading.Thread(target=serve, args=("127.0.0.1", port, dash, True), daemon=True)
    server.start()
    client = socket.socket()
    for _ in range(50):
        try:
            client.connect(("127.0.0.1", port))
            break
        except ConnectionRefusedError:
            time.sleep(0.05)
    client.sendall(frame("SYNC", 0x42, 0, u16(3) + u16(1) + u16(2) + u16(1) + u16(0)))
    assert read_frame(client)[:3] == ("SYNC", 0x42, 0x42)
    client.sendall(frame("MIRR", 0x99, 0, token_wire("STAR") + u16(1280) + u16(720) + u32(2097152) + u32(30)))
    name, _, _, body = read_frame(client)
    assert name == "MIRR" and body[0:4][::-1] == b"STAR"
    payloads = []
    deadline = time.time() + 10
    while len(payloads) < 20 and time.time() < deadline:
        _, _, _, body = read_frame(client)
        assert body[0:4][::-1] == b"VDAT"
        (n,) = struct.unpack_from("<I", body, 12)
        payloads.append(body[16:16 + n])
    client.close()
    server.join(5)
    assert len(payloads) >= 20, len(payloads)
    assert [n[0] & 0x1F for n in split_nals(payloads[0], True)[0]] == [7, 8]
    assert all(any(n[0] & 0x1F in (1, 5) for n in split_nals(p, True)[0]) for p in payloads[1:])
    print("self-test ok (%d packets)" % len(payloads))


def main():
    p = argparse.ArgumentParser(description="Clock + map dashboard for the car HUD")
    p.add_argument("--bind", default="0.0.0.0")
    p.add_argument("--port", type=int, default=PORT)
    p.add_argument("--zoom", type=int, help="fixed zoom (%d-%d); default is auto by speed" % (MIN_ZOOM, MAX_ZOOM))
    p.add_argument("--fake", help="fixed position LAT,LON instead of GPS")
    p.add_argument("--no-music", action="store_true",
                   help="don't show the playing song (needs Termux:API notification access)")
    p.add_argument("--preview", metavar="PNG", help="render one frame to a PNG and exit")
    p.add_argument("--self-test", action="store_true")
    args = p.parse_args()
    if args.self_test:
        self_test()
        return
    fake = tuple(float(v) for v in args.fake.split(",")) if args.fake else None
    loc = Location(fake)
    loc.start()
    tiles = Tiles()
    tiles.start()
    zoom = Zoom(loc, args.zoom, notify=not args.preview)
    zoom.start()
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    music = None
    if not args.no_music:
        music = NowPlaying()
        music.start()
    dash = Dashboard(loc, tiles, zoom, music)
    if args.preview:
        deadline = time.time() + 45
        while time.time() < deadline:
            dash.render()
            if loc.get()[0] and dash.map_img is not None and not tiles.pending and tiles.q.empty():
                break
            time.sleep(0.5)
        dash.frame_key = None
        dash.map_key = None
        Image.frombytes("RGB", (W, H), dash.render()).save(args.preview)
        log("wrote %s" % args.preview)
        return
    try:
        rc = serve(args.bind, args.port, dash)
    finally:
        zoom.remove_notification()
    sys.exit(rc or 0)


if __name__ == "__main__":
    main()
