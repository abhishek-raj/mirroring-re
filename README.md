# mirroring-re

Tools that speak the screen-mirroring protocol used by the Sagetech "Mirroring"
app (`com.sagetech.mirroringapp`) and compatible car head units, so the HUD can
be driven without the vendor app.

The head unit joins the phone's hotspot and connects to TCP port 28329 on its
gateway. Close the Mirroring app first so the port is free.

## Protocol summary

- Frame: `u32 LE total length` (includes the 4 length bytes), then a 4-char
  token stored byte-reversed (`MIRR` is sent as `RRIM`), `u32 magic`,
  `u32 value`, body. A zero-length frame is a keepalive; echo it back.
- `SYNC`: HUD sends version/softVer/vid/pid; reply with version 2.
- `MIRR`/`STAR`: HUD requests `w u16, h u16, bitrate u32, fps u32`; reply with
  the chosen video size, bitrate and screen size, then stream.
- `MIRR`/`VDAT`: `timestamp u32, angle u32, len u32, Annex-B H.264`. First
  packet is SPS+PPS, then one access unit per packet. The HUD also sends empty
  `VDAT` about once a second; ignore it.
- Tested HUD: SYNC version 3, requests 1280x720 @ 30 fps, 2 Mbps.

## Tools

| Path | What it does |
| --- | --- |
| `hud-test/hud_test.py` | Phone (Termux) sender that loops a test clip. Renders a labelled color-bar clip at the size the HUD asks for (`--size` to force, `--clip` for your own 1280x720 Annex-B file, `--pregen` to prebuild). Requests are logged to `hud_requests.log`. |
| `hud-dash/hud_dash.py` | Phone (Termux) live dashboard: clock, GPS speed and an OpenStreetMap view. Auto-zooms by speed; Zoom −/Auto/Zoom + buttons in a phone notification. `--fake LAT,LON`, `--zoom N`, `--preview out.png`. |
| `windows-sender/hud_sender.py` | Windows desktop sender (ffmpeg `gdigrab` + libx264). Untested against the HUD. |

Each script has `--self-test`.

## Requirements

- Python 3, ffmpeg (with libx264).
- `hud_dash.py`: Pillow (`pkg install python-pillow`), the Termux:API app with
  location permission and `pkg install termux-api`.

Map data © OpenStreetMap contributors. Tiles are fetched from
`tile.openstreetmap.org` and cached in `~/.cache/hud-dash/tiles`; keep usage
light per the OSM tile policy.
