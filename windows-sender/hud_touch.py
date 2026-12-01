#!/usr/bin/env python3
"""Turn the HUD's Bluetooth touch panel into touch input on one Windows monitor.

The HUD pairs as a Bluetooth HID touch screen, but Windows will not use it
as a system digitizer: the panel does not answer the Contact Count Maximum
feature request. Its input reports still arrive, so this reads them from
user mode and replays them with InjectTouchInput on the chosen monitor
(normally the one hud_sender.py streams). No driver is needed.

Windows also rejects the panel's HID descriptor outright (Code 10) until the
cached copy is fixed with fix_touch_descriptor.ps1; see README.md.

The HUD treats the sender as a phone. With VDAT angle 0 it assumes portrait and
only forwards touches inside a centred portrait-sized strip; hud_sender.py
therefore sends angle 90, and touches then arrive in portrait coordinates,
which --angle 90 (the default) rotates back. Run --calibrate once on the HUD.
"""

import argparse
import ctypes
import json
import os
import queue
import sys
import threading
import time
from ctypes import wintypes

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from hud_sender import monitor_region  # noqa: E402

# Report 1: [id][tip:1 in-range:1 pad:6][contact id][x u16][y u16][count]
TOUCH_REPORT_ID = 1
LOGICAL_MAX = 1024
# The panel stops short of its logical limits at the physical edges (about
# 1010 on the right), so this many units inside each limit is the screen edge.
EDGE = 16
REFRESH = 0.05

PT_TOUCH = 2
FLAG_INRANGE = 0x2
FLAG_INCONTACT = 0x4
FLAG_DOWN = 0x10000
FLAG_UPDATE = 0x20000
FLAG_UP = 0x40000


def parse_report(report, angle=0):
    """Return (touching, x, y) in landscape panel units, or None for other reports.

    With hud_sender.py --angle 90 the HUD accepts touches across the whole
    screen but reports them in portrait phone coordinates, so rotate back.
    """
    if len(report) < 7 or report[0] != TOUCH_REPORT_ID:
        return None
    x = int.from_bytes(report[3:5], "little")
    y = int.from_bytes(report[5:7], "little")
    if angle == 90:
        x, y = y, LOGICAL_MAX - x
    return bool(report[1] & 1), x, y


def to_screen(x, y, region, cal=None):
    """Map panel units to a pixel; cal = (x points, y points) of (raw, fraction)."""
    left, top, width, height = region
    xs, ys = cal or (FULL_RANGE, FULL_RANGE)
    fx = min(max(fraction(x, xs), 0.0), 1.0)
    fy = min(max(fraction(y, ys), 0.0), 1.0)
    return (left + round(fx * (width - 1)), top + round(fy * (height - 1)))


FULL_RANGE = ((0, 0.0), (LOGICAL_MAX, 1.0))


def fraction(raw, points):
    """Piecewise-linear screen fraction for a raw value.

    The panel is compressed near its edges, so one straight line through two
    taps cannot reach the screen edges. Taps near both edges and the middle,
    plus the panel limits pinned to the screen edges, keep every pixel reachable.
    """
    rising = points[-1][1] > points[0][1]
    if points[0][0] > EDGE:
        points = ((EDGE, 0.0 if rising else 1.0),) + tuple(points)
    if points[-1][0] < LOGICAL_MAX - EDGE:
        points = tuple(points) + ((LOGICAL_MAX - EDGE, 1.0 if rising else 0.0),)
    for (r0, f0), (r1, f1) in zip(points, points[1:]):
        if raw <= r1:
            break
    return f0 + (raw - r0) * (f1 - f0) / (r1 - r0)


def axis_points(raws, fracs):
    points = sorted(zip(raws, fracs))
    if any(a[0] == b[0] for a, b in zip(points, points[1:])):
        raise ValueError("calibration taps were at the same position")
    if [f for _, f in points] not in (sorted(fracs), sorted(fracs, reverse=True)):
        raise ValueError("calibration taps are out of order; tap each target")
    return tuple(points)


def load_calibration(path):
    try:
        with open(path) as f:
            cal = json.load(f)
    except FileNotFoundError:
        return None
    if "x" not in cal:
        print("ignoring old calibration format; run --calibrate again", file=sys.stderr)
        return None
    return tuple(tuple((float(r), float(f)) for r, f in cal[k]) for k in ("x", "y"))


class PointerInfo(ctypes.Structure):
    _fields_ = [
        ("pointerType", wintypes.DWORD), ("pointerId", ctypes.c_uint32),
        ("frameId", ctypes.c_uint32), ("pointerFlags", ctypes.c_uint32),
        ("sourceDevice", wintypes.HANDLE), ("hwndTarget", wintypes.HWND),
        ("ptPixelLocation", wintypes.POINT),
        ("ptHimetricLocation", wintypes.POINT),
        ("ptPixelLocationRaw", wintypes.POINT),
        ("ptHimetricLocationRaw", wintypes.POINT),
        ("dwTime", wintypes.DWORD), ("historyCount", ctypes.c_uint32),
        ("InputData", ctypes.c_int32), ("dwKeyStates", wintypes.DWORD),
        ("PerformanceCount", ctypes.c_uint64),
        ("ButtonChangeType", ctypes.c_int),
    ]


class PointerTouchInfo(ctypes.Structure):
    _fields_ = [
        ("pointerInfo", PointerInfo), ("touchFlags", ctypes.c_uint32),
        ("touchMask", ctypes.c_uint32), ("rcContact", wintypes.RECT),
        ("rcContactRaw", wintypes.RECT), ("orientation", ctypes.c_uint32),
        ("pressure", ctypes.c_uint32),
    ]


class HidAttributes(ctypes.Structure):
    _fields_ = [("Size", wintypes.ULONG), ("VendorID", wintypes.USHORT),
                ("ProductID", wintypes.USHORT), ("VersionNumber", wintypes.USHORT)]


class HidCaps(ctypes.Structure):
    _fields_ = [("Usage", wintypes.USHORT), ("UsagePage", wintypes.USHORT),
                ("InputReportByteLength", wintypes.USHORT),
                ("OutputReportByteLength", wintypes.USHORT),
                ("FeatureReportByteLength", wintypes.USHORT),
                ("Reserved", wintypes.USHORT * 17),
                ("Counts", wintypes.USHORT * 10)]


class Guid(ctypes.Structure):
    _fields_ = [("a", wintypes.DWORD), ("b", wintypes.WORD),
                ("c", wintypes.WORD), ("d", ctypes.c_ubyte * 8)]


class InterfaceData(ctypes.Structure):
    _fields_ = [("cbSize", wintypes.DWORD), ("guid", Guid),
                ("flags", wintypes.DWORD), ("reserved", ctypes.c_size_t)]


def touch_screens():
    """Yield (path, input report length) for Bluetooth HID touch screens."""
    hid = ctypes.WinDLL("hid")
    setup = ctypes.WinDLL("setupapi", use_last_error=True)
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    setup.SetupDiGetClassDevsW.restype = ctypes.c_void_p
    setup.SetupDiGetClassDevsW.argtypes = [
        ctypes.POINTER(Guid), wintypes.LPCWSTR, wintypes.HWND, wintypes.DWORD]
    setup.SetupDiEnumDeviceInterfaces.argtypes = [
        ctypes.c_void_p, ctypes.c_void_p, ctypes.POINTER(Guid),
        wintypes.DWORD, ctypes.POINTER(InterfaceData)]
    setup.SetupDiGetDeviceInterfaceDetailW.argtypes = [
        ctypes.c_void_p, ctypes.POINTER(InterfaceData), ctypes.c_void_p,
        wintypes.DWORD, ctypes.POINTER(wintypes.DWORD), ctypes.c_void_p]
    setup.SetupDiDestroyDeviceInfoList.argtypes = [ctypes.c_void_p]
    kernel.CreateFileW.restype = wintypes.HANDLE
    kernel.CreateFileW.argtypes = [
        wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, ctypes.c_void_p,
        wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE]
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    hid.HidD_GetPreparsedData.argtypes = [
        wintypes.HANDLE, ctypes.POINTER(ctypes.c_void_p)]
    hid.HidD_FreePreparsedData.argtypes = [ctypes.c_void_p]
    hid.HidP_GetCaps.argtypes = [ctypes.c_void_p, ctypes.POINTER(HidCaps)]

    guid = Guid()
    hid.HidD_GetHidGuid(ctypes.byref(guid))
    info = setup.SetupDiGetClassDevsW(ctypes.byref(guid), None, None, 0x12)
    if info in (None, ctypes.c_void_p(-1).value):
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        index = 0
        while True:
            data = InterfaceData()
            data.cbSize = ctypes.sizeof(data)
            if not setup.SetupDiEnumDeviceInterfaces(
                    info, None, ctypes.byref(guid), index, ctypes.byref(data)):
                return
            index += 1
            need = wintypes.DWORD()
            setup.SetupDiGetDeviceInterfaceDetailW(
                info, ctypes.byref(data), None, 0, ctypes.byref(need), None)
            detail = ctypes.create_string_buffer(need.value)
            ctypes.cast(detail, ctypes.POINTER(wintypes.DWORD))[0] = (
                8 if ctypes.sizeof(ctypes.c_void_p) == 8 else 6)
            if not setup.SetupDiGetDeviceInterfaceDetailW(
                    info, ctypes.byref(data), detail, need, None, None):
                continue
            path = ctypes.wstring_at(ctypes.addressof(detail) + 4)
            if "{00001124-" not in path.lower():
                continue
            handle = kernel.CreateFileW(path, 0, 3, None, 3, 0, None)
            if handle in (None, ctypes.c_void_p(-1).value):
                continue
            try:
                parsed = ctypes.c_void_p()
                if not hid.HidD_GetPreparsedData(handle, ctypes.byref(parsed)):
                    continue
                caps = HidCaps()
                try:
                    ok = hid.HidP_GetCaps(parsed, ctypes.byref(caps)) == 0x110000
                finally:
                    hid.HidD_FreePreparsedData(parsed)
                if ok and (caps.UsagePage, caps.Usage) == (0x0D, 0x04):
                    yield path, caps.InputReportByteLength
            finally:
                kernel.CloseHandle(handle)
    finally:
        setup.SetupDiDestroyDeviceInfoList(info)


def read_reports(path, length, out):
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel.CreateFileW.restype = wintypes.HANDLE
    kernel.CreateFileW.argtypes = [
        wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, ctypes.c_void_p,
        wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE]
    kernel.ReadFile.argtypes = [
        wintypes.HANDLE, ctypes.c_void_p, wintypes.DWORD,
        ctypes.POINTER(wintypes.DWORD), ctypes.c_void_p]
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    buf = ctypes.create_string_buffer(length)
    got = wintypes.DWORD()
    # Reopen after errors (sleep/resume, re-pair) instead of ending the bridge.
    while True:
        handle = kernel.CreateFileW(path, 0x80000000, 3, None, 3, 0, None)
        if handle in (None, ctypes.c_void_p(-1).value):
            time.sleep(2)
            continue
        try:
            while kernel.ReadFile(handle, buf, length, ctypes.byref(got), None):
                out.put(buf.raw[:got.value])
            print("touch panel read failed (%s); reopening" % ctypes.WinError(
                ctypes.get_last_error()), file=sys.stderr)
        finally:
            kernel.CloseHandle(handle)
        time.sleep(2)


class Injector:
    def __init__(self):
        self.user32 = ctypes.WinDLL("user32", use_last_error=True)
        self.user32.InjectTouchInput.argtypes = [
            ctypes.c_uint32, ctypes.POINTER(PointerTouchInfo)]
        if not self.user32.InitializeTouchInjection(1, 1):
            raise ctypes.WinError(ctypes.get_last_error())

    def send(self, flags, point):
        info = PointerTouchInfo()
        info.pointerInfo.pointerType = PT_TOUCH
        info.pointerInfo.pointerFlags = flags
        info.pointerInfo.ptPixelLocation.x, info.pointerInfo.ptPixelLocation.y = point
        if not self.user32.InjectTouchInput(1, ctypes.byref(info)):
            raise ctypes.WinError(ctypes.get_last_error())


def open_panel(monitor):
    if hasattr(ctypes.windll.user32, "SetProcessDpiAwarenessContext"):
        ctypes.windll.user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4))
    region = monitor_region(monitor)
    found = list(touch_screens())
    if not found:
        sys.exit("No Bluetooth HID touch screen found. Is the HUD connected "
                 "and its descriptor fixed? (see README.md)")
    path, length = found[0]
    print("touch panel: %s" % path, file=sys.stderr)
    print("target %s: %s" % (monitor, region), file=sys.stderr)
    reports = queue.Queue()
    threading.Thread(target=read_reports, args=(path, length, reports),
                     daemon=True).start()
    return region, reports


def calibrate(args):
    """Show two targets on the monitor and record where the panel reports them."""
    import tkinter as tk

    region, reports = open_panel(args.monitor)
    left, top, width, height = region
    targets = [(0.05, 0.05), (0.5, 0.5), (0.95, 0.95)]
    taps = []
    samples = []
    root = tk.Tk()
    root.overrideredirect(True)
    root.attributes("-topmost", True)
    root.geometry("%dx%d+%d+%d" % (width, height, left, top))
    canvas = tk.Canvas(root, bg="black", highlightthickness=0)
    canvas.pack(fill="both", expand=True)

    def draw():
        canvas.delete("all")
        fx, fy = targets[len(taps)]
        x, y = fx * width, fy * height
        canvas.create_line(x - 40, y, x + 40, y, fill="white", width=3)
        canvas.create_line(x, y - 40, x, y + 40, fill="white", width=3)
        canvas.create_text(width / 2, height / 2, fill="white",
                           font=("Segoe UI", 24),
                           text="Tap the centre of the cross (%d/%d)" % (len(taps) + 1, len(targets)))

    def poll():
        while True:
            try:
                item = reports.get_nowait()
            except queue.Empty:
                break
            if isinstance(item, Exception):
                root.destroy()
                raise item
            parsed = parse_report(item, args.angle)
            if parsed is None:
                continue
            touching, x, y = parsed
            if touching:
                samples.append((x, y))
            elif samples:
                xs, ys = sorted(s[0] for s in samples), sorted(s[1] for s in samples)
                taps.append((xs[len(xs) // 2], ys[len(ys) // 2]))
                print("target %d: raw %s" % (len(taps), taps[-1]), file=sys.stderr)
                samples.clear()
                if len(taps) == len(targets):
                    root.destroy()
                    return
                draw()
        root.after(10, poll)

    draw()
    root.after(10, poll)
    root.mainloop()
    if len(taps) != len(targets):
        sys.exit("calibration cancelled")
    cal = {
        "x": axis_points([t[0] for t in taps], [t[0] for t in targets]),
        "y": axis_points([t[1] for t in taps], [t[1] for t in targets]),
    }
    with open(args.calibration, "w") as f:
        json.dump(cal, f, indent=2)
    print("calibration x %s, y %s; saved %s" % (cal["x"], cal["y"], args.calibration),
          file=sys.stderr)


def bridge(args):
    cal = load_calibration(args.calibration)
    print("calibration: %s" % (cal, ) if cal else
          "calibration: none (full 0-%d range)" % LOGICAL_MAX, file=sys.stderr)
    region, reports = open_panel(args.monitor)
    injector = None if args.dump else Injector()
    down = None
    while True:
        try:
            item = reports.get(timeout=REFRESH)
        except queue.Empty:
            # Injected contacts are cancelled if they are not refreshed.
            if down and injector:
                injector.send(FLAG_INRANGE | FLAG_INCONTACT | FLAG_UPDATE, down)
            continue
        if isinstance(item, Exception):
            raise item
        if args.dump:
            print(item.hex(" "), file=sys.stderr)
        parsed = parse_report(item, args.angle)
        if parsed is None:
            continue
        touching, x, y = parsed
        point = to_screen(x, y, region, cal)
        if injector is None:
            continue
        if touching:
            flags = FLAG_INRANGE | FLAG_INCONTACT
            if not down:
                print("down raw (%d, %d) -> %s" % (x, y, point), file=sys.stderr)
            injector.send(flags | (FLAG_UPDATE if down else FLAG_DOWN), point)
            down = point
        elif down:
            print("up   raw (%d, %d) -> %s" % (x, y, down), file=sys.stderr)
            injector.send(FLAG_UP, down)
            down = None


def self_test():
    assert ctypes.sizeof(PointerTouchInfo) == (144 if ctypes.sizeof(ctypes.c_void_p) == 8 else 136)
    assert parse_report(bytes.fromhex("01 03 00 00 02 00 04 01")) == (True, 512, 1024)
    assert parse_report(bytes.fromhex("01 02 00 00 02 00 04 00")) == (False, 512, 1024)
    assert parse_report(bytes.fromhex("02 01")) is None
    # angle 90: left edge is raw y 0, top edge is raw x 1024
    assert parse_report(bytes.fromhex("01 01 00 00 04 00 00 01"), 90) == (True, 0, 0)
    assert parse_report(bytes.fromhex("01 01 00 00 00 00 04 01"), 90) == (True, 1024, 1024)
    region = (3840, 0, 1280, 720)
    assert to_screen(0, 0, region) == (3840, 0)
    assert to_screen(512, 512, region) == (3840 + 640, 360)
    assert to_screen(1024, 1024, region) == (3840 + 1279, 719)
    assert to_screen(2000, -5, region) == (3840 + 1279, 0)
    # Compressed edges: 5%/50%/95% taps at raw 150/512/900 still reach the edges.
    xs = axis_points([150, 512, 900], [0.05, 0.5, 0.95])
    assert fraction(150, xs) == 0.05 and fraction(512, xs) == 0.5
    assert fraction(900, xs) == 0.95 and round(fraction(331, xs), 6) == 0.275
    assert 0 < fraction(118, xs) < 0.05
    assert fraction(EDGE, xs) == 0.0 and fraction(LOGICAL_MAX - EDGE, xs) == 1.0
    inverted = axis_points([900, 512, 150], [0.05, 0.5, 0.95])
    assert to_screen(150, 900, region, (xs, inverted)) == (3840 + 64, 36)
    assert to_screen(LOGICAL_MAX - EDGE, EDGE, region, (xs, inverted)) == (3840 + 1279, 719)
    for raws in ([5, 5, 900], [150, 900, 512]):
        try:
            axis_points(raws, [0.05, 0.5, 0.95])
        except ValueError:
            pass
        else:
            raise AssertionError("bad taps should fail: %s" % raws)
    print("self-test ok")


def main():
    p = argparse.ArgumentParser(description="Use the HUD's Bluetooth touch panel as touch input on a Windows monitor")
    p.add_argument("--monitor", default="primary", help="DISPLAYn to map touches onto (see hud_sender.py --list-monitors)")
    p.add_argument("--angle", type=int, choices=(0, 90), default=90,
                   help="must match hud_sender.py --angle (default 90)")
    p.add_argument("--dump", action="store_true", help="print raw reports instead of injecting touches")
    p.add_argument("--calibrate", action="store_true", help="tap two on-screen targets to map the panel onto the monitor")
    p.add_argument("--calibration", default=os.path.join(os.path.expanduser("~"), ".hud_touch.json"),
                   help="calibration file (default: %(default)s)")
    p.add_argument("--self-test", action="store_true")
    args = p.parse_args()
    if args.self_test:
        self_test()
        return
    try:
        monitor_region(args.monitor)
    except (ValueError, OSError) as exc:
        p.error(str(exc))
    if args.calibrate:
        calibrate(args)
        return
    bridge(args)


if __name__ == "__main__":
    main()
