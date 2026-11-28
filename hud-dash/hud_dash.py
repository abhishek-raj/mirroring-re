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
import traceback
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
HERE = os.path.dirname(os.path.abspath(__file__))
CONTROL = os.path.join(HERE, ".control")
NOTIFY_ID = "hud-dash"
TILE_URL = "https://tile.openstreetmap.org/{z}/{x}/{y}.png"
USER_AGENT = "hud-dash/0.1 (personal in-car display prototype)"
TILE_DIR = os.path.expanduser("~/.cache/hud-dash/tiles")
HUD_TIMEOUT = 20.0   # the HUD sends something about every second
GPS_PREFER = 10.0    # a GPS fix this fresh is kept over a network fix
NO_FIX_AFTER = 30.0  # show "is Location on?" after this long without a fix
REQUEST_STUCK = 1800  # only then give up on a pending termux-location call
MUSIC_POLL = 5.0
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


_log_lock = threading.Lock()
LOG_FILE = None
LOG_MAX = 1024 * 1024


def log(msg):
    line = time.strftime("%H:%M:%S") + "  " + msg
    with _log_lock:
        print(line, flush=True)
        if LOG_FILE:
            try:
                if os.path.exists(LOG_FILE) and os.path.getsize(LOG_FILE) > LOG_MAX:
                    os.replace(LOG_FILE, LOG_FILE + ".1")
                with open(LOG_FILE, "a") as f:
                    f.write(time.strftime("%Y-%m-%d ") + line + "\n")
            except OSError:
                pass


def guarded(name, fn):
    """Run fn forever; if it raises, log the traceback and start it again."""
    while True:
        try:
            fn()
            return
        except Exception:
            log("%s crashed, restarting in 5 s:\n%s" % (name, traceback.format_exc().rstrip()))
            time.sleep(5)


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


# ---------------------------------------------------------------- Termux:API

def api_call(cmd, limit):
    """Run a Termux:API command and return its stdout (b"" if it failed).

    The call is left to finish on its own: killing the client does not cancel
    the request inside Termux:API (see Location), so it is only killed after
    `limit` seconds as a last resort. It runs in its own session so Ctrl+C
    doesn't kill it either; it exits by itself once Termux:API answers.
    """
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                            start_new_session=True)
    try:
        return proc.communicate(timeout=limit)[0]
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.communicate()
        log("%s gave no answer in %d s; killed it" % (cmd[0], limit))
        return b""


def api_quiet(cmd):
    """Fire-and-check a small Termux command; True if it ran."""
    try:
        subprocess.run(cmd, timeout=10, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        return True
    except (OSError, subprocess.SubprocessError):
        return False


def backoff(failures, base, cap):
    return min(cap, base * 2 ** min(failures, 10))


# ---------------------------------------------------------------- location

class Location(threading.Thread):
    """Latest position from `termux-location -r once`.

    In Termux:API 0.53 a `once` request registers a listener and blocks until
    a fix arrives; killing the client does not remove it. Retrying on a
    timeout therefore leaks a thread and a GPS listener inside Termux:API each
    time until the app crashes and location stops working. So each provider
    has at most one request in flight, and it is allowed to finish. (`-r
    updates` is unusable: it crashes after the first fix.)
    """

    CMD = "termux-location"

    def __init__(self, fake=None):
        super().__init__(daemon=True)
        self.lock = threading.Lock()
        self.fix = None
        self.updated = 0.0
        self.error = None
        self.api_down = False
        self.started = time.time()
        self.fake = fake
        if fake:
            self.fix = {"latitude": fake[0], "longitude": fake[1], "speed": 0.0,
                        "bearing": 0.0, "accuracy": 0.0, "provider": "fake"}
            self.updated = time.time()

    @property
    def no_fix(self):
        return self.fix is None and time.time() - self.started > NO_FIX_AFTER

    def get(self):
        with self.lock:
            return (dict(self.fix) if self.fix else None), self.updated

    def _set(self, fix, provider):
        """Store a termux-location reply; True if it held a position."""
        err = fix.get("error") or fix.get("API_ERROR")
        if err:
            if err != self.error:
                self.error = err
                log("termux-location (%s): %s" % (provider, err))
            return False
        try:
            fix["latitude"] = float(fix["latitude"])
            fix["longitude"] = float(fix["longitude"])
        except (KeyError, TypeError, ValueError):
            return False
        fix["provider"] = fix.get("provider") or provider
        self.error = None
        with self.lock:
            if (provider != "gps" and self.fix and self.fix.get("provider") == "gps"
                    and time.time() - self.updated < GPS_PREFER):
                return True
            self.fix = fix
            self.updated = time.time()
        return True

    def _request(self, provider):
        out = api_call([self.CMD, "-p", provider, "-r", "once"], REQUEST_STUCK)
        if not out.strip():
            return None
        try:
            fix = json.loads(out)
        except ValueError:
            return None
        return fix if isinstance(fix, dict) else None

    def _worker(self, provider, every):
        failures = 0
        while True:
            t0 = time.monotonic()
            try:
                fix = self._request(provider)
            except OSError as exc:
                log("%s unavailable (%s); is termux-api installed?" % (self.CMD, exc))
                time.sleep(60)
                continue
            if fix is None:
                # Empty reply: Termux:API crashed or was restarted. It comes
                # back by itself; retry slowly so we don't make it worse.
                failures += 1
                self.api_down = failures >= 2
                if failures in (1, 3) or failures % 20 == 0:
                    log("termux-location (%s) returned nothing (%d in a row)" % (provider, failures))
                time.sleep(backoff(failures, 1, 60))
                continue
            if failures >= 3:
                log("termux-location (%s) is answering again" % provider)
            failures = 0
            self.api_down = False
            if self._set(fix, provider):
                time.sleep(max(0.0, every - (time.monotonic() - t0)))
            else:
                time.sleep(10)

    def run(self):
        if self.fake:
            return
        threading.Thread(target=guarded, args=("network location", lambda: self._worker("network", 10)),
                         daemon=True).start()
        guarded("GPS location", lambda: self._worker("gps", 1))


# ---------------------------------------------------------------- now playing

def pick_now_playing(notifications):
    """(title, artist) from a termux-notification-list result, or None.

    Only media-playback notifications are considered; everything else
    (messages etc.) is ignored and never stored.
    """
    if not isinstance(notifications, list):
        return None
    for n in notifications:
        if not isinstance(n, dict):
            continue
        hint = ("%s %s" % (n.get("group") or "", n.get("tag") or "")).lower()
        title, artist = n.get("title"), n.get("content")
        if isinstance(title, str) and title.strip() and any(h in hint for h in MEDIA_HINTS):
            return title.strip(), artist.strip() if isinstance(artist, str) else ""
    return None


class NowPlaying(threading.Thread):
    """Polls `termux-notification-list` for the media notification.

    When Termux:API's notification listener is disconnected (after it was
    restarted, or access was revoked) every call crashes the app and prints
    nothing, so failures back off to one try every few minutes.
    """

    CMD = "termux-notification-list"

    def __init__(self):
        super().__init__(daemon=True)
        self.track = None
        self.last_ok = time.time()

    def _poll(self):
        out = api_call([self.CMD], 60)
        if not out.strip():
            raise ValueError("no output")
        return pick_now_playing(json.loads(out))

    def _loop(self):
        failures = 0
        while True:
            try:
                self.track = self._poll()
                self.last_ok = time.time()
                if failures >= 2:
                    log("now playing: notification list is back")
                failures = 0
            except (OSError, ValueError) as exc:
                failures += 1
                if failures == 2:
                    log("now playing: notification list failing (%s); is notification "
                        "access on for Termux:API? backing off" % exc)
                if time.time() - self.last_ok > MUSIC_STALE:
                    self.track = None
            time.sleep(MUSIC_POLL if failures < 2 else backoff(failures, MUSIC_POLL, 300))

    def run(self):
        guarded("now playing", self._loop)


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
            try:
                subprocess.run(["termux-notification-remove", NOTIFY_ID], timeout=10,
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            except (OSError, subprocess.SubprocessError):
                pass

    def _loop(self):
        shown = None
        while True:
            self._poll_control()
            self._update_auto()
            if self.notify and self.label() != shown:
                shown = self.label()
                self._post()
                log(shown)
            time.sleep(0.3)

    def run(self):
        guarded("zoom", self._loop)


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

    def _loop(self):
        failures = 0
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
                if failures >= 3:
                    log("map tiles downloading again")
                failures = 0
            except OSError as exc:
                failures += 1
                if failures <= 3 or failures % 50 == 0:
                    log("tile %d/%d/%d failed: %s" % (z, x, y, exc))
                time.sleep(backoff(failures, 1, 30))
            finally:
                self.pending.discard((z, x, y))

    def run(self):
        guarded("tiles", self._loop)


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
        self.render_error = None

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
        """Current frame as RGB bytes; never raises (a bad frame must not stop the video)."""
        try:
            return self._render()
        except Exception:
            err = traceback.format_exc().rstrip()
            if err != self.render_error:
                self.render_error = err
                log("render failed, showing the last good frame:\n" + err)
            self.frame_key = None
            return self.frame_bytes or bytes(W * H * 3)

    def _render(self):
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
            if self.location.api_down:
                msg = "Termux:API not answering \u2013 retrying"
            elif self.location.error:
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

    live = set()  # running pipelines, so shutdown can stop their ffmpeg

    def __init__(self, dash, send, on_fail=None):
        self.dash = dash
        self.send = send
        self.on_fail = on_fail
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
        # Own session: Ctrl+C in the terminal must not kill it mid-stream.
        self.proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                     start_new_session=True)
        Pipeline.live.add(self)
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
        except (BrokenPipeError, OSError, ValueError) as exc:
            self._failed("encoder input: %s" % exc)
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
                    self._failed("ffmpeg exited (%s)" % self.proc.poll())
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
        except (BrokenPipeError, ConnectionError, OSError) as exc:
            self._failed("sending to the HUD: %s" % exc)
        finally:
            self.close()

    def _failed(self, why):
        """Unexpected end while streaming: drop the HUD so it reconnects and
        gets a fresh encoder."""
        if self.stop.is_set():
            return
        log("stream stopped (%s); dropping the HUD so it reconnects" % why)
        self.close()
        if self.on_fail:
            self.on_fail()

    def close(self):
        self.stop.set()
        Pipeline.live.discard(self)
        if self.proc.poll() is None:
            self.proc.kill()
        try:
            self.proc.wait(5)
        except subprocess.TimeoutExpired:
            pass


# ---------------------------------------------------------------- server

def session(conn, dash):
    lock = threading.Lock()
    pipe = None

    def send(data):
        with lock:
            conn.sendall(video_packet(data))

    def drop():
        try:
            conn.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass

    # The HUD talks about once a second; silence means it is gone (car off,
    # Wi-Fi lost) and the socket would otherwise hang for many minutes.
    conn.settimeout(HUD_TIMEOUT)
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
                pipe = Pipeline(dash, send, drop)
            else:
                log("unhandled, head %s" % body[:16].hex())
    except socket.timeout:
        log("HUD silent for %d s; dropping it" % HUD_TIMEOUT)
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
    srv.listen(4)
    log("waiting for the HUD on %s:%d" % (bind, port))
    current = None  # (conn, thread) of the session being served

    def run_session(conn):
        try:
            session(conn, dash)
        except Exception:
            log("session crashed:\n" + traceback.format_exc().rstrip())
        finally:
            conn.close()

    while True:
        try:
            conn, addr = srv.accept()
        except OSError as exc:
            log("accept failed: %s" % exc)
            time.sleep(1)
            continue
        log("HUD connected from %s:%d" % addr)
        # A new connection means the old one is dead (the HUD reconnects
        # after a restart); end it so only one encoder runs.
        if current and current[1].is_alive():
            log("replacing the previous HUD connection")
            try:
                current[0].shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            current[1].join(10)
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        t = threading.Thread(target=run_session, args=(conn,), daemon=True)
        t.start()
        current = (conn, t)
        if once:
            t.join()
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
    test_robustness(dash)
    print("self-test ok (%d packets)" % len(payloads))


def handshake(port):
    c = socket.create_connection(("127.0.0.1", port), timeout=5)
    c.sendall(frame("SYNC", 1, 0, u16(3) + u16(1) + u16(2) + u16(1) + u16(0)))
    read_frame(c)
    c.sendall(frame("MIRR", 2, 0, token_wire("STAR") + u16(1280) + u16(720) + u32(2097152) + u32(30)))
    read_frame(c)
    return c


def gets_video(c):
    for _ in range(5):
        item = read_frame(c)
        if item and item[3][0:4][::-1] == b"VDAT":
            return True
    return False


def closed_by_server(c, wait):
    c.settimeout(wait)
    try:
        while c.recv(65536):
            pass
        return True
    except (socket.timeout, ConnectionError):
        return False


def test_robustness(dash):
    global HUD_TIMEOUT
    import tempfile
    tmp = tempfile.mkdtemp()
    starts = os.path.join(tmp, "starts")

    def stub(body):
        path = os.path.join(tmp, "stub%d" % len(os.listdir(tmp)))
        with open(path, "w") as f:
            f.write("#!/bin/sh\necho x >> %s\n%s\n" % (starts, body))
        os.chmod(path, 0o755)
        return path

    # A slow fix is waited for, never retried in parallel.
    loc = Location()
    loc.CMD = stub('sleep 2; echo \'{"latitude": 1.5, "longitude": 2.5, "speed": 3}\'')
    threading.Thread(target=loc._worker, args=("gps", 60), daemon=True).start()
    time.sleep(1.5)
    assert open(starts).read().count("x") == 1 and loc.fix is None
    time.sleep(1.5)
    assert loc.fix and loc.fix["latitude"] == 1.5 and loc.fix["provider"] == "gps"
    # A fresh GPS fix wins over network; a stale one doesn't.
    assert loc._set({"latitude": 9, "longitude": 9}, "network") and loc.fix["latitude"] == 1.5
    loc.updated -= GPS_PREFER
    loc._set({"latitude": 9, "longitude": 9}, "network")
    assert loc.fix["provider"] == "network"
    assert not loc._set({"API_ERROR": "Failed to get location"}, "gps")
    # Termux:API dead (empty replies): flagged, retried with backoff.
    os.remove(starts)
    dead = Location()
    dead.CMD = stub("true")
    threading.Thread(target=dead._worker, args=("gps", 1), daemon=True).start()
    time.sleep(3.5)
    assert dead.api_down and open(starts).read().count("x") <= 3
    assert len(Dashboard(dead, dash.tiles, dash.zoom).render()) == W * H * 3
    # Music: bad shapes are ignored, failures keep the last song for a while.
    assert pick_now_playing({"x": 1}) is None
    assert pick_now_playing([None, {"group": "Playback", "title": 5}]) is None
    music = NowPlaying()
    music.CMD = stub("true")
    music.track = ("Song", "Artist")
    try:
        music._poll()
        raise AssertionError("empty output must fail")
    except ValueError:
        pass
    # A broken render shows the last good frame instead of stopping the video.
    good = dash.render()
    loc_get, dash.location.get = dash.location.get, None
    dash.frame_key = None
    assert dash.render() == good
    dash.location.get = loc_get
    # Server: a reconnect replaces a dead connection; a silent HUD is dropped.
    HUD_TIMEOUT = 2.0
    probe = socket.socket()
    probe.bind(("127.0.0.1", 0))
    port = probe.getsockname()[1]
    probe.close()
    threading.Thread(target=serve, args=("127.0.0.1", port, dash), daemon=True).start()
    time.sleep(0.3)
    old = handshake(port)
    assert gets_video(old)
    new = handshake(port)
    assert gets_video(new) and closed_by_server(old, 5)
    assert closed_by_server(new, HUD_TIMEOUT + 5)
    old.close()
    new.close()
    HUD_TIMEOUT = 20.0
    for pipe in list(Pipeline.live):
        pipe.close()
    import shutil
    shutil.rmtree(tmp)


def main():
    p = argparse.ArgumentParser(description="Clock + map dashboard for the car HUD")
    p.add_argument("--bind", default="0.0.0.0")
    p.add_argument("--port", type=int, default=PORT)
    p.add_argument("--zoom", type=int, help="fixed zoom (%d-%d); default is auto by speed" % (MIN_ZOOM, MAX_ZOOM))
    p.add_argument("--fake", help="fixed position LAT,LON instead of GPS")
    p.add_argument("--no-music", action="store_true",
                   help="don't show the playing song (needs Termux:API notification access)")
    p.add_argument("--log", default=os.path.join(HERE, "dash.log"),
                   help="also log to this file, capped at 1 MB (default: %(default)s; '' to disable)")
    p.add_argument("--no-wake-lock", action="store_true",
                   help="don't hold a Termux wake lock (the phone may pause the stream when idle)")
    p.add_argument("--preview", metavar="PNG", help="render one frame to a PNG and exit")
    p.add_argument("--self-test", action="store_true")
    args = p.parse_args()
    if args.self_test:
        self_test()
        return
    global LOG_FILE
    if not args.preview:
        LOG_FILE = args.log or None
    fake = tuple(float(v) for v in args.fake.split(",")) if args.fake else None
    loc = Location(fake)
    loc.start()
    tiles = Tiles()
    tiles.start()
    zoom = Zoom(loc, args.zoom, notify=not args.preview)
    zoom.start()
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
    stop = threading.Event()
    result = []
    signal.signal(signal.SIGINT, lambda *_: stop.set())
    signal.signal(signal.SIGTERM, lambda *_: stop.set())
    wake = not args.no_wake_lock and api_quiet(["termux-wake-lock"])
    server = threading.Thread(target=lambda: result.append(serve(args.bind, args.port, dash)),
                              daemon=True)
    server.start()
    log("running; press Ctrl+C to stop")
    while not stop.wait(1) and server.is_alive():
        pass
    log("stopping")
    for pipe in list(Pipeline.live):
        pipe.close()
    zoom.remove_notification()
    if wake:
        api_quiet(["termux-wake-unlock"])
    sys.stdout.flush()
    # Daemon threads may be blocked in Termux:API calls; don't wait for them.
    os._exit(result[0] if result else 0)


if __name__ == "__main__":
    main()
