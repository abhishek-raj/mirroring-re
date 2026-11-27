#!/usr/bin/env python3
"""Pretend to be the car HUD: connect to a sender, record the stream to MP4.

Example:
    python3 hud_dash.py --bind 127.0.0.1 --port 28330 &
    python3 fake_hud.py --port 28330 --seconds 20 --out dash.mp4
"""

import argparse
import os
import socket
import struct
import subprocess
import time

from hud_dash import frame, read_frame, token_wire, u16, u32


def main():
    p = argparse.ArgumentParser(description="Record a HUD sender's stream to a video file")
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=28329)
    p.add_argument("--seconds", type=float, default=20)
    p.add_argument("--fps", type=int, default=15, help="frame rate of the sender")
    p.add_argument("--out", default="hud_view.mp4")
    args = p.parse_args()

    sock = None
    for _ in range(50):
        try:
            sock = socket.create_connection((args.host, args.port), timeout=10)
            break
        except OSError:
            time.sleep(0.2)
    if sock is None:
        raise SystemExit("no sender on %s:%d" % (args.host, args.port))

    sock.sendall(frame("SYNC", 1, 0, u16(3) + u16(1) + u16(2) + u16(1) + u16(0)))
    sock.sendall(frame("MIRR", 2, 0, token_wire("STAR") + u16(1280) + u16(720)
                       + u32(2097152) + u32(30)))
    raw = args.out + ".h264"
    packets = 0
    deadline = time.time() + args.seconds
    with open(raw, "wb") as f:
        while time.time() < deadline:
            item = read_frame(sock)
            if item is None:
                break
            name, _, _, body = item
            if name == "KEEP":
                sock.sendall(b"\x00\x00\x00\x00")
            elif name == "MIRR" and body[0:4][::-1] == b"VDAT":
                (n,) = struct.unpack_from("<I", body, 12)
                f.write(body[16:16 + n])
                packets += 1
    sock.close()
    subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                    "-r", str(args.fps), "-f", "h264", "-i", raw,
                    "-c", "copy", "-movflags", "+faststart", args.out], check=True)
    os.remove(raw)
    print("recorded %d packets to %s" % (packets, args.out))


if __name__ == "__main__":
    main()
