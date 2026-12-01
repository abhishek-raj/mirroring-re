#!/usr/bin/env python3
"""Create a virtual monitor for the HUD with the Parsec Virtual Display Driver.

The HUD then shows its own extended Windows desktop at its native resolution
instead of a scaled copy of a physical screen. Install the driver first
(see README.md). The driver removes a display about 100 ms after its owner
stops pinging it, so keep this running; Ctrl+C removes the display.

The new monitor is placed to the right of the existing ones, which are put
back where they were if Windows moves them when it appears.
"""

import argparse
import ctypes
import os
import sys
import threading
import time
import uuid
from ctypes import wintypes

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from hud_sender import monitors  # noqa: E402

PARSEC_INTERFACE = uuid.UUID("00b41627-04c4-429e-a26e-0265cf50c8fa")
IOCTL_ADD = 0x22E004
IOCTL_REMOVE = 0x22A008
IOCTL_UPDATE = 0x22A00C
IOCTL_VERSION = 0x22E010
DM_POSITION = 0x20
DM_SIZE_AND_RATE = 0x80000 | 0x100000 | 0x400000
CDS_UPDATEREGISTRY = 0x1
CDS_NORESET = 0x10000000
CDS_SET_PRIMARY = 0x10
DISPLAY_ATTACHED = 0x1
DISPLAY_PRIMARY = 0x4


class Overlapped(ctypes.Structure):
    _fields_ = [
        ("internal", ctypes.c_size_t), ("internal_high", ctypes.c_size_t),
        ("offset", wintypes.DWORD), ("offset_high", wintypes.DWORD),
        ("event", wintypes.HANDLE),
    ]


class DisplayDevice(ctypes.Structure):
    _fields_ = [
        ("size", wintypes.DWORD), ("name", wintypes.WCHAR * 32),
        ("description", wintypes.WCHAR * 128), ("flags", wintypes.DWORD),
        ("id", wintypes.WCHAR * 128), ("key", wintypes.WCHAR * 128),
    ]


class DevMode(ctypes.Structure):
    _fields_ = [
        ("name", wintypes.WCHAR * 32), ("spec", wintypes.WORD),
        ("driver", wintypes.WORD), ("size", wintypes.WORD),
        ("extra", wintypes.WORD), ("fields", wintypes.DWORD),
        ("x", wintypes.LONG), ("y", wintypes.LONG),
        ("orientation", wintypes.DWORD), ("fixed_output", wintypes.DWORD),
        ("color", wintypes.SHORT), ("duplex", wintypes.SHORT),
        ("y_resolution", wintypes.SHORT), ("tt_option", wintypes.SHORT),
        ("collate", wintypes.SHORT), ("form", wintypes.WCHAR * 32),
        ("log_pixels", wintypes.WORD), ("bits", wintypes.DWORD),
        ("width", wintypes.DWORD), ("height", wintypes.DWORD),
        ("flags", wintypes.DWORD), ("frequency", wintypes.DWORD),
        ("icm_method", wintypes.DWORD), ("icm_intent", wintypes.DWORD),
        ("media_type", wintypes.DWORD), ("dither_type", wintypes.DWORD),
        ("reserved1", wintypes.DWORD), ("reserved2", wintypes.DWORD),
        ("pan_width", wintypes.DWORD), ("pan_height", wintypes.DWORD),
    ]


class ParsecDriver:
    def __init__(self):
        self.kernel = k = ctypes.WinDLL("kernel32", use_last_error=True)
        k.CreateFileW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD,
                                  ctypes.c_void_p, wintypes.DWORD, wintypes.DWORD,
                                  wintypes.HANDLE]
        k.CreateFileW.restype = wintypes.HANDLE
        k.CreateEventW.argtypes = [ctypes.c_void_p, wintypes.BOOL, wintypes.BOOL,
                                   wintypes.LPCWSTR]
        k.CreateEventW.restype = wintypes.HANDLE
        k.CloseHandle.argtypes = [wintypes.HANDLE]
        k.DeviceIoControl.argtypes = [
            wintypes.HANDLE, wintypes.DWORD, ctypes.c_void_p, wintypes.DWORD,
            ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(wintypes.DWORD),
            ctypes.POINTER(Overlapped)]
        k.GetOverlappedResultEx.argtypes = [
            wintypes.HANDLE, ctypes.POINTER(Overlapped),
            ctypes.POINTER(wintypes.DWORD), wintypes.DWORD, wintypes.BOOL]
        cfg = ctypes.WinDLL("cfgmgr32")
        guid = (ctypes.c_byte * 16).from_buffer_copy(PARSEC_INTERFACE.bytes_le)
        size = wintypes.ULONG()
        if cfg.CM_Get_Device_Interface_List_SizeW(ctypes.byref(size), ctypes.byref(guid), None, 0):
            raise RuntimeError("cannot enumerate display drivers")
        paths = ctypes.create_unicode_buffer(size.value)
        if (cfg.CM_Get_Device_Interface_ListW(ctypes.byref(guid), None, paths, size, 0)
                or not paths.value):
            raise RuntimeError("Parsec Virtual Display Driver not found; install it first "
                               "(see README.md)")
        self.handle = k.CreateFileW(paths.value, 0xC0000000, 3, None, 3, 0x40000080, None)
        if self.handle in (None, ctypes.c_void_p(-1).value):
            raise ctypes.WinError(ctypes.get_last_error())
        self.lock = threading.Lock()

    def ioctl(self, code, payload=b""):
        k = self.kernel
        with self.lock:
            data = ctypes.create_string_buffer(payload, 32)
            out = wintypes.DWORD()
            got = wintypes.DWORD()
            ov = Overlapped()
            ov.event = k.CreateEventW(None, True, False, None)
            try:
                if (not k.DeviceIoControl(self.handle, code, data, 32, ctypes.byref(out), 4,
                                          ctypes.byref(got), ctypes.byref(ov))
                        and ctypes.get_last_error() != 997):
                    raise ctypes.WinError(ctypes.get_last_error())
                if not k.GetOverlappedResultEx(self.handle, ctypes.byref(ov),
                                               ctypes.byref(got), 5000, False):
                    raise ctypes.WinError(ctypes.get_last_error())
                return out.value
            finally:
                k.CloseHandle(ov.event)

    def close(self):
        self.kernel.CloseHandle(self.handle)


user32 = ctypes.WinDLL("user32", use_last_error=True)
user32.EnumDisplayDevicesW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD,
                                       ctypes.POINTER(DisplayDevice), wintypes.DWORD]
user32.EnumDisplaySettingsW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD,
                                        ctypes.POINTER(DevMode)]
user32.ChangeDisplaySettingsExW.argtypes = [wintypes.LPCWSTR, ctypes.POINTER(DevMode),
                                            wintypes.HWND, wintypes.DWORD, ctypes.c_void_p]
user32.ChangeDisplaySettingsExW.restype = wintypes.LONG


def display_mode(device, index=0xFFFFFFFF):
    mode = DevMode()
    mode.size = ctypes.sizeof(mode)
    return mode if user32.EnumDisplaySettingsW(device, index, ctypes.byref(mode)) else None


def attached_displays():
    """{name: (x, y, primary, is_parsec)} for every active display."""
    found = {}
    index = 0
    while True:
        dev = DisplayDevice()
        dev.size = ctypes.sizeof(dev)
        if not user32.EnumDisplayDevicesW(None, index, ctypes.byref(dev), 0):
            return found
        index += 1
        mode = display_mode(dev.name)
        if dev.flags & DISPLAY_ATTACHED and mode:
            found[dev.name] = (mode.x, mode.y, bool(dev.flags & DISPLAY_PRIMARY),
                               "parsec" in dev.description.lower())


def right_of(rects):
    """Top-left for a new monitor placed right of all (x, y, w, h), top-aligned."""
    if not rects:
        return 0, 0
    right = max(x + w for x, y, w, h in rects)
    top = min(y for x, y, w, h in rects if x + w == right)
    return right, top


def set_layout(virtual, width, height, refresh, before):
    best = None
    index = 0
    while True:
        mode = display_mode(virtual, index)
        if mode is None:
            break
        if (mode.width, mode.height) == (width, height):
            if best is None or mode.frequency == refresh:
                best = mode
        index += 1
    if best is None:
        raise RuntimeError("the virtual display has no %dx%d mode" % (width, height))
    others = [r for d, r, _ in monitors() if d != virtual]
    best.x, best.y = right_of(others)
    best.fields |= DM_POSITION
    flags = CDS_UPDATEREGISTRY | CDS_NORESET
    if user32.ChangeDisplaySettingsExW(virtual, ctypes.byref(best), None, flags, None):
        raise RuntimeError("could not set %dx%d on %s" % (width, height, virtual))
    # Windows may shift the other monitors when one is added; put them back.
    for name, (x, y, primary, _) in before.items():
        mode = display_mode(name)
        if mode and (mode.x, mode.y) != (x, y):
            mode.x, mode.y, mode.fields = x, y, DM_POSITION
            user32.ChangeDisplaySettingsExW(name, ctypes.byref(mode), None,
                                            flags | (CDS_SET_PRIMARY if primary else 0), None)
    if user32.ChangeDisplaySettingsExW(None, None, None, 0, None):
        raise RuntimeError("could not apply the display layout")
    return best.x, best.y, best.frequency


def run(args):
    before = attached_displays()
    driver = ParsecDriver()
    print("Parsec driver version %d" % driver.ioctl(IOCTL_VERSION), file=sys.stderr)
    stop = threading.Event()

    def keepalive():
        while not stop.wait(0.05):
            driver.ioctl(IOCTL_UPDATE)

    index = driver.ioctl(IOCTL_ADD)
    driver.ioctl(IOCTL_UPDATE)
    pinger = threading.Thread(target=keepalive, daemon=True)
    pinger.start()
    try:
        virtual = None
        for _ in range(100):
            new = [d for d, (_, _, _, parsec) in attached_displays().items()
                   if parsec and d not in before]
            if new:
                virtual = new[0]
                break
            time.sleep(0.1)
        if virtual is None:
            raise RuntimeError("the virtual display did not appear")
        x, y, hz = set_layout(virtual, args.width, args.height, args.refresh, before)
        name = virtual.rsplit("\\", 1)[-1]
        print("HUD monitor %s: %dx%d @ %d Hz at (%d, %d)" % (
            name, args.width, args.height, hz, x, y), file=sys.stderr)
        print("use: hud_sender.py --monitor %s, hud_touch.py --monitor %s" % (name, name),
              file=sys.stderr)
        print("keep this running; Ctrl+C removes the display", file=sys.stderr)
        while pinger.is_alive():
            time.sleep(0.5)
        raise RuntimeError("lost contact with the display driver")
    except KeyboardInterrupt:
        pass
    finally:
        stop.set()
        pinger.join()
        driver.ioctl(IOCTL_REMOVE, index.to_bytes(2, "big"))
        driver.close()
        print("virtual display removed", file=sys.stderr)


def self_test():
    assert ctypes.sizeof(DevMode) == 220
    assert right_of([]) == (0, 0)
    assert right_of([(0, 0, 1920, 1080), (1920, -141, 1920, 1080)]) == (3840, -141)
    assert right_of([(-1920, 0, 1920, 1080), (0, 200, 2560, 1440)]) == (2560, 200)
    print("self-test ok")


def main():
    p = argparse.ArgumentParser(description="Create a virtual HUD monitor (Parsec VDD)")
    p.add_argument("--width", type=int, default=1280, help="HUD width (default 1280)")
    p.add_argument("--height", type=int, default=720, help="HUD height (default 720)")
    p.add_argument("--refresh", type=int, default=60, help="preferred refresh rate")
    p.add_argument("--self-test", action="store_true")
    args = p.parse_args()
    if args.self_test:
        self_test()
        return
    if hasattr(user32, "SetProcessDpiAwarenessContext"):
        user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4))
    run(args)


if __name__ == "__main__":
    main()
