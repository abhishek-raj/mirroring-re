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
  `VDAT` about once a second; ignore it. `angle` 0 makes the HUD treat the
  source as a portrait phone, which limits Bluetooth touch to a centred strip;
  90 gives full-screen touch in portrait coordinates.
- Tested HUD: SYNC version 3, requests 1280x720 @ 30 fps, 2 Mbps.

## Tools

| Path | What it does |
| --- | --- |
| `hud-test/hud_test.py` | Phone (Termux) sender that loops a test clip. Renders a labelled color-bar clip at the size the HUD asks for (`--size` to force, `--clip` for your own 1280x720 Annex-B file, `--pregen` to prebuild). Requests are logged to `hud_requests.log`. |
| `hud-dash/hud_dash.py` | Phone (Termux) live dashboard: clock, GPS speed and an OpenStreetMap view. Auto-zooms by speed; Zoom −/Auto/Zoom + buttons in a phone notification. Shows the playing song from the media notification (`--no-music` to disable). `--fake LAT,LON`, `--zoom N`, `--preview out.png`. |
| `hud-dash/run.sh` | Everyday launcher for `hud_dash.py`: restarts it if it exits unexpectedly. Stop with Ctrl+C. |
| `hud-android/` | Native Android app (HUD Dash) with the same dashboard plus turn-by-turn navigation, no Termux needed. Uses the HUD's Bluetooth touch panel for the map. See [Android app](#android-app-hud-android). |
| `hud-dash/fake_hud.py` | Pretends to be the HUD and records a sender's stream to MP4 (`--port`, `--seconds`, `--out`) to preview it on the phone. |
| `windows-sender/hud_sender.py` | Windows desktop sender (ffmpeg `gdigrab` + low-latency libx264, ~100 ms capture-to-decode locally). `--monitor` captures a single display; capture restarts by itself after UAC prompts or the lock screen. |
| `windows-sender/hud_virtual_display.py` | Creates a virtual monitor at the HUD's resolution (Parsec Virtual Display Driver) and keeps it alive. |
| `windows-sender/hud_touch.py` | Uses the HUD's Bluetooth touch panel as touch input on the streamed monitor (`--monitor`, `--calibrate`, `--dump`). |
| `windows-sender/fix_touch_descriptor.ps1` | One-byte fix for the HUD's Bluetooth HID descriptor in Windows' cache (Code 10). |

Each Python script has `--self-test`. For the full Windows setup, see
[Windows: use the HUD as a touchscreen monitor](#windows-use-the-hud-as-a-touchscreen-monitor).

## Windows: use the HUD as a touchscreen monitor

The Windows tools turn the HUD into an extra Windows monitor at its native
resolution, with its touch panel working as a touchscreen. Nothing on the
HUD is modified.

```
Windows PC                                         HUD
 hud_virtual_display.py  -> virtual monitor (1280x720)
 hud_sender.py           -> captures it, H.264  --Wi-Fi TCP 28329-->  video
 hud_touch.py            <- touch reports       <--Bluetooth HID----  touch panel
                         -> Windows touch input on that monitor
```

Tested on Windows 11 with a unit that requests 1280x720 @ 30 fps.

### Windows requirements

- Windows 10/11 with Wi-Fi that supports **Mobile hotspot**, and Bluetooth.
- Python 3 (`py -3`; on some machines plain `python` is Python 2). No extra
  packages.
- ffmpeg with libx264 on PATH: `winget install Gyan.FFmpeg`, then open a new
  terminal.
- [Parsec Virtual Display Driver](https://builds.parsec.app/vdd/parsec-vdd-0.45.0.0.exe)
  0.45 (installer needs admin). Only needed for a separate HUD monitor.
- Administrator rights once, for the Bluetooth descriptor fix.

All commands below run from the repository root in PowerShell.

### One-time setup

**1. Connect the HUD's Wi-Fi to the PC.** Turn on Settings > Network &
internet > Mobile hotspot. Set its name and password to the ones the HUD
connects to (the phone hotspot it was used with), or join this hotspot from
the HUD. The PC is then `192.168.137.1` and the HUD connects to it on TCP
port 28329. Allow Python through Windows Firewall when asked.

**2. Pair the HUD over Bluetooth.** Settings > Bluetooth & devices > Add
device. The tested unit appears as `CarKit-XXXX`. Note its Bluetooth address:
Device Manager > Bluetooth > the device > Properties > Details > "Bluetooth
device address" (for example `414288002DA8`).

**3. Fix the touch descriptor.** Out of the box, Device Manager shows
"Bluetooth HID Device" with **Code 10**: *"The HID Report Descriptor failed
validation. A non constant main item was declared without a corresponding
usage."* With the HUD on and connected, in an **elevated** PowerShell:

```powershell
powershell -ExecutionPolicy Bypass -File windows-sender\fix_touch_descriptor.ps1 -Address 41:42:88:00:2D:A8
```

It should print `...\00010006 patched at byte 283` (or `already patched`)
and the device should show `OK`. "HID-compliant touch screen" and
"HID-compliant consumer control device" then appear under Human Interface
Devices. Backups are kept in `%LOCALAPPDATA%\mirroring-re`; add `-Restore`
to undo. Re-run it if you remove and pair the HUD again.

**4. Calibrate touch.** Do the "Daily use" steps 1 and 2 below so the HUD
shows the virtual monitor, then:

```powershell
py -3 windows-sender\hud_touch.py --monitor DISPLAY22 --calibrate
```

Three white crosses appear on the HUD one after another (near top-left,
centre, near bottom-right). Tap the centre of each and lift. The result is
saved to `%USERPROFILE%\.hud_touch.json`. If a tap is ignored, tap again: the
first touch after the HUD reconnects can be lost.

### Daily use

Run each in its own terminal, in this order, and leave them running:

```powershell
# 1. Virtual HUD monitor. Prints its name, e.g. DISPLAY22.
py -3 windows-sender\hud_virtual_display.py

# 2. Video. Start before (or while) the HUD powers up; it reconnects by itself.
py -3 windows-sender\hud_sender.py --bind 192.168.137.1 --monitor DISPLAY22

# 3. Touch.
py -3 windows-sender\hud_touch.py --monitor DISPLAY22
```

Use the name printed by step 1; `hud_sender.py --list-monitors` lists all
monitors. Move windows onto the HUD monitor with the mouse or Win+Shift+Arrow.
Ctrl+C in the first terminal removes the virtual monitor.

Options:

- `hud_virtual_display.py --width W --height H` for a HUD that asks for
  another size (the sender log shows `start WxH`).
- `hud_sender.py` without `--monitor` mirrors the whole desktop instead, and
  `--monitor primary` mirrors the main screen. `--bitrate` overrides the
  HUD's requested bitrate.
- `hud_touch.py --dump` prints raw touch reports instead of injecting them.

### How it works

- **Virtual monitor.** The Parsec driver adds a display on request and
  removes it if its owner stops pinging it for about 100 ms, so
  `hud_virtual_display.py` must keep running. The new monitor goes to the
  right of the others, and existing monitors are put back if Windows shifts
  them.
- **Capture.** ffmpeg `gdigrab` captures only that monitor (Desktop
  Duplication, `ddagrab`, cannot see the Parsec display). x264 runs
  `ultrafast`/`zerolatency` with one slice per frame and a small VBV buffer.
  Output goes through FLV so each frame is sent the moment it's encoded, one
  access unit per `VDAT` packet. Capture-to-decode measured about 100 ms on
  the PC (down from about 1.4 s with default settings). If capture stops
  (UAC prompts and the lock screen block `gdigrab`), ffmpeg is restarted.
- **Descriptor fix.** The HUD's HID descriptor declares 5 padding bits in
  its media-key collection as Data (`81 02`) instead of Constant
  (`81 03`), which Windows rejects. Windows reads the descriptor from its
  cached SDP record in
  `HKLM\SYSTEM\CurrentControlSet\Services\BTHPORT\Parameters\Devices\<address>\(Dynamic)CachedServices`,
  so fixing that one byte there is enough.
- **Touch bridge.** Even after the fix, Windows won't use the panel as a
  system touchscreen, because it never answers the Contact Count Maximum
  feature request. Its input reports still arrive, so `hud_touch.py` reads
  them from user mode and replays them with `InjectTouchInput` on the chosen
  monitor. No driver is installed.
- **Touch area.** The HUD treats the sender as a phone. With `VDAT`
  `angle` 0 it assumes a portrait phone letterboxed in the middle and only
  forwards touches inside that strip (about 30% of the width). So
  `hud_sender.py` sends `--angle 90` (landscape) by default. The whole screen
  then reports touches, in portrait coordinates that `hud_touch.py --angle
  90` (also the default) rotates back. The two `--angle` values must match.
- **Calibration.** The panel is compressed near its edges, and its right edge
  stops at about 1010 of 1024. Calibration is piecewise-linear through the
  three taps, with the last 16 units at each end mapped to the screen edge.

### Troubleshooting

| Symptom | Fix |
| --- | --- |
| HUD never connects | Check the HUD is on the hotspot (Settings > Mobile hotspot lists it), use `--bind 192.168.137.1`, and allow Python on TCP 28329 in the firewall. Close anything else listening on 28329. |
| HUD shows the wrong screen or a black picture | Start `hud_virtual_display.py` first and pass the name it prints to `--monitor`. Names change when the display is recreated. |
| Picture freezes | The sender restarts capture after UAC or lock screen; if the HUD is still frozen, restart the sender. |
| Device Manager shows Code 10 again | The HUD was paired again; re-run `fix_touch_descriptor.ps1`. |
| `No Bluetooth HID touch screen found` | The HUD isn't connected over Bluetooth, or the descriptor fix isn't applied. |
| Touch does nothing | Touch only works while video is streaming; start the sender first. Check reports arrive with `--dump`. |
| Touch only works in the middle of the screen | Sender and touch bridge `--angle` differ, or an old sender is running; use the defaults for both. |
| Touch lands offset | Re-run `--calibrate`, and again whenever the HUD monitor's resolution changes. |
| Virtual display disappears | `hud_virtual_display.py` was stopped; restart it, then restart the sender and touch bridge with the new name. |

## Requirements

- Python 3, ffmpeg (with libx264).
- Windows tools: see [Windows requirements](#windows-requirements).
- `hud_dash.py`: Pillow (`pkg install python-pillow`), the Termux:API app with
  location permission and `pkg install termux-api`. For the song display, give
  Termux:API notification access; only media-playback notifications are read.

Map data © OpenStreetMap contributors. Tiles are fetched from
`tile.openstreetmap.org` and cached in `~/.cache/hud-dash/tiles`; keep usage
light per the OSM tile policy.

## Android app (`hud-android`)

HUD Dash is a native app (Android 14+) that streams the dashboard (clock, GPS
speed, map, now playing) to the HUD.

```sh
cd hud-android && ./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Setup in the app:

- **Location**: speed, map position and auto zoom.
- **Song display** (optional): notification access. Only the media player's
  title and artist are read, never notifications. With HUD touch on, the
  ⏮ ⏯ ⏭ buttons under the song control the player.
- **HUD touch** (optional): turn on the "HUD Dash touch" accessibility
  service. It reads no screen content. If Android says the setting is
  restricted (sideloaded app), open App info, tap ⋮ → Allow restricted
  settings, then try again.

Tap **Start dashboard**, then switch the HUD on. The app listens on port 28329
like Mirroring and `hud_dash.py`, so only one of them can run at a time.
**Quit** (in the app or the notification) stops the stream, GPS, navigation
and voice and closes the app, for example if the phone gets hot.

### Navigation

- **Set a destination:** search in the Navigate card, or share a place from
  Google Maps (Share → HUD Dash). `geo:` and `google.navigation:` links work
  too.
- **Search is nearby first:** it looks within about 10 km of you, then about
  50 km, then everywhere, and lists the nearest results first. Category words
  such as "fuel", "hospital" or "restaurant" find places of that kind nearby.
- **On the HUD:**
  - a turn arrow, the distance to the turn, the instruction and the street;
  - the route line on the map;
  - remaining distance, time and arrival.
- **Voice prompts:** spoken through text-to-speech, lowering music while
  they play. Turn them off in Options.
- **Rerouting:** happens automatically when you leave the route.
- **Ending:** navigation ends on arrival. You can also end it from the app,
  the notification, or the ✕ on the HUD (tap twice).
- **Servers and privacy:**
  - Place search uses OpenStreetMap Nominatim; routes use the public OSRM
    server. Both are free and ask for light use, and there is no traffic data.
  - Each request sends your position and the destination to those servers.
  - Resolving a `maps.app.goo.gl` short link sends one request to Google.

### HUD touch and the phone screen

Android can't route an external touchscreen to a different display without
adb or root. A normal app also can't capture one touchscreen and leave the
other alone. While the HUD streams, the app captures all touch:

- **Default**: phone touch is paused. A toast says so. Hold volume-down to
  turn HUD touch off and on.
- **Auto-switch touch** (Options): touching the phone hands touch back to
  the phone. The app returns to HUD touch after 10 s without a phone touch,
  or when the screen turns off. The first phone tap only switches modes, so
  tap again. Touching the HUD switches straight back. That first HUD touch
  also lands on the phone screen, because the gesture had already started.

## Everyday use (`hud-dash`)

```sh
cd hud-dash && ./run.sh        # Ctrl+C to quit
```

- Holds a Termux wake lock while running (`--no-wake-lock` to skip) and logs
  to `hud-dash/dash.log` (capped at 1 MB, previous kept as `dash.log.1`).
- If the car is switched off, the HUD connection is dropped after 20 s of
  silence; when it comes back its new connection replaces any stale one.
- Termux:API 0.53 leaks a GPS listener every time a `termux-location -r once`
  call is abandoned, and crashes after enough of them. The dashboard
  therefore keeps one request per provider in flight and never kills it, and
  backs off when Termux:API returns nothing (shown on the HUD as "Termux:API
  not answering"). Notification reads for the song back off the same way.

