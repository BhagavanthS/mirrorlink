#!/usr/bin/env python3
"""Lightweight macOS mouse/scroll injector using stdlib ctypes + CoreGraphics (no Quartz pip package needed)."""
import ctypes
import ctypes.util
import json
import sys


class CGPoint(ctypes.Structure):
    _fields_ = [("x", ctypes.c_double), ("y", ctypes.c_double)]


cg = ctypes.CDLL(ctypes.util.find_library("CoreGraphics"))
cf = ctypes.CDLL(ctypes.util.find_library("CoreFoundation"))

cg.CGEventCreate.argtypes = [ctypes.c_void_p]
cg.CGEventCreate.restype = ctypes.c_void_p

cg.CGEventGetLocation.argtypes = [ctypes.c_void_p]
cg.CGEventGetLocation.restype = CGPoint

cg.CGEventCreateMouseEvent.argtypes = [ctypes.c_void_p, ctypes.c_uint32, CGPoint, ctypes.c_uint32]
cg.CGEventCreateMouseEvent.restype = ctypes.c_void_p

cg.CGEventCreateScrollWheelEvent.argtypes = [
    ctypes.c_void_p, ctypes.c_uint32, ctypes.c_uint32, ctypes.c_int32, ctypes.c_int32
]
cg.CGEventCreateScrollWheelEvent.restype = ctypes.c_void_p

cg.CGEventPost.argtypes = [ctypes.c_uint32, ctypes.c_void_p]
cg.CGEventPost.restype = None

cf.CFRelease.argtypes = [ctypes.c_void_p]
cf.CFRelease.restype = None

K_HID_TAP = 0
K_LEFT_DOWN = 1
K_LEFT_UP = 2
K_RIGHT_DOWN = 3
K_RIGHT_UP = 4
K_MOUSE_MOVED = 5
K_BTN_LEFT = 0
K_BTN_RIGHT = 1
K_SCROLL_UNIT_PIXEL = 0


def get_cursor():
    ev = cg.CGEventCreate(None)
    pos = cg.CGEventGetLocation(ev)
    cf.CFRelease(ev)
    return pos


def move_rel(dx, dy):
    pos = get_cursor()
    target = CGPoint(max(0.0, pos.x + dx), max(0.0, pos.y + dy))
    ev = cg.CGEventCreateMouseEvent(None, K_MOUSE_MOVED, target, K_BTN_LEFT)
    cg.CGEventPost(K_HID_TAP, ev)
    cf.CFRelease(ev)


def click(right=False):
    pos = get_cursor()
    down_t = K_RIGHT_DOWN if right else K_LEFT_DOWN
    up_t = K_RIGHT_UP if right else K_LEFT_UP
    btn = K_BTN_RIGHT if right else K_BTN_LEFT
    ev_d = cg.CGEventCreateMouseEvent(None, down_t, pos, btn)
    ev_u = cg.CGEventCreateMouseEvent(None, up_t, pos, btn)
    cg.CGEventPost(K_HID_TAP, ev_d)
    cg.CGEventPost(K_HID_TAP, ev_u)
    cf.CFRelease(ev_d)
    cf.CFRelease(ev_u)


def scroll(dy, dx=0):
    ev = cg.CGEventCreateScrollWheelEvent(None, K_SCROLL_UNIT_PIXEL, 2, int(dy), int(dx))
    cg.CGEventPost(K_HID_TAP, ev)
    cf.CFRelease(ev)


def main():
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            cmd = json.loads(line)
            action = cmd.get("action")
            if action == "move":
                move_rel(float(cmd.get("dx", 0)), float(cmd.get("dy", 0)))
            elif action == "click":
                click(bool(cmd.get("right", False)))
            elif action == "scroll":
                scroll(int(cmd.get("dy", 0)), int(cmd.get("dx", 0)))
        except Exception as exc:
            print(f"ERR:{exc}", file=sys.stderr, flush=True)


if __name__ == "__main__":
    main()
