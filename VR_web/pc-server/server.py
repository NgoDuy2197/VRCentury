#!/usr/bin/env python3
"""
VR Century desktop server.

Captures the Windows desktop with ffmpeg, captures the speakers with WASAPI
loopback, sends both to the phone over one TCP socket, and injects the mouse /
keyboard / gamepad input coming back.

Protocol
--------
  client -> server : one JSON line   {"v":3,"w":1600,"h":900,"fps":60,"mbps":12,
                                      "input":true,"audio":true,"udp":51234}
                     then framed control messages: [4-byte BE length][utf-8 json]
                     ("udp" is the UDP port the phone listens on for video; leave
                      it out or send 0 to get video on the TCP socket instead)

  server -> client : one JSON line   {"ok":true,"w":..,"h":..,"fps":..,"framed":true,
                                      "au":true,"udp":true,"udp_sid":4711,
                                      "audio_on":true,"audio_rate":48000,"audio_ch":2,
                                      "audio_backend":"wasapi","audio_note":"..."}
                     then a stream of packets on the TCP socket:
                         [1 byte type][4-byte BE length][payload]
                         type 1 = video, ONE complete H.264 access unit, Annex-B
                                  (only when video is not going over UDP)
                         type 2 = audio, PCM signed 16-bit little endian, interleaved

  video over UDP   : every datagram is [16-byte header][up to 1200 bytes of the frame]
                         u8  0x56          u8  flags (bit0 = keyframe)
                         u16 session id    u32 packet sequence number
                         u32 frame number  u16 index in frame   u16 packets in frame
                     The phone asks for lost datagrams again over the TCP control
                     channel: {"t":"nack","s":[seq, seq, ...]}  and sends
                     {"t":"ping"} twice a second so a vanished phone is noticed.

Discovery: answers UDP "VRCENTURY?" broadcasts on port 47811.

Video needs ffmpeg (PATH or .\bin\ffmpeg.exe).
Audio needs pyaudiowpatch (pip install pyaudiowpatch) - no driver, no Stereo Mix.
"""

import argparse
import collections
import ctypes
import json
import os
import platform
import random
import re
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time

IS_WINDOWS = platform.system() == "Windows"

DEFAULT_PORT = 47810
DISCOVERY_PORT = 47811

PKT_VIDEO = 1
PKT_AUDIO = 2

AUDIO_RATE = 48000
AUDIO_CHANNELS = 2
AUDIO_CHUNK = 960          # frames per packet -> 20 ms at 48 kHz

# --------------------------------------------------------------------------
# Windows input injection (ctypes / SendInput)
# --------------------------------------------------------------------------

if IS_WINDOWS:
    user32 = ctypes.WinDLL("user32", use_last_error=True)

    ULONG_PTR = ctypes.c_ulonglong if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_ulong

    class MOUSEINPUT(ctypes.Structure):
        _fields_ = [("dx", ctypes.c_long), ("dy", ctypes.c_long),
                    ("mouseData", ctypes.c_ulong), ("dwFlags", ctypes.c_ulong),
                    ("time", ctypes.c_ulong), ("dwExtraInfo", ULONG_PTR)]

    class KEYBDINPUT(ctypes.Structure):
        _fields_ = [("wVk", ctypes.c_ushort), ("wScan", ctypes.c_ushort),
                    ("dwFlags", ctypes.c_ulong), ("time", ctypes.c_ulong),
                    ("dwExtraInfo", ULONG_PTR)]

    class HARDWAREINPUT(ctypes.Structure):
        _fields_ = [("uMsg", ctypes.c_ulong), ("wParamL", ctypes.c_ushort),
                    ("wParamH", ctypes.c_ushort)]

    class INPUT_UNION(ctypes.Union):
        _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]

    class INPUT(ctypes.Structure):
        _fields_ = [("type", ctypes.c_ulong), ("u", INPUT_UNION)]

    INPUT_MOUSE, INPUT_KEYBOARD = 0, 1
    MOUSEEVENTF_MOVE = 0x0001
    MOUSEEVENTF_ABSOLUTE = 0x8000
    MOUSEEVENTF_VIRTUALDESK = 0x4000
    MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP = 0x0002, 0x0004
    MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP = 0x0008, 0x0010
    MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP = 0x0020, 0x0040
    MOUSEEVENTF_WHEEL = 0x0800
    KEYEVENTF_KEYUP = 0x0002
    KEYEVENTF_UNICODE = 0x0004

    def _send(*inputs):
        n = len(inputs)
        arr = (INPUT * n)(*inputs)
        user32.SendInput(n, ctypes.byref(arr), ctypes.sizeof(INPUT))

    def mouse_move_rel(dx, dy):
        mi = MOUSEINPUT(int(dx), int(dy), 0, MOUSEEVENTF_MOVE, 0, 0)
        _send(INPUT(INPUT_MOUSE, INPUT_UNION(mi=mi)))

    def mouse_move_abs(x, y):
        sw = user32.GetSystemMetrics(78)     # SM_CXVIRTUALSCREEN
        sh = user32.GetSystemMetrics(79)     # SM_CYVIRTUALSCREEN
        ox = user32.GetSystemMetrics(76)     # SM_XVIRTUALSCREEN
        oy = user32.GetSystemMetrics(77)
        nx = int((x - ox) * 65535 / max(1, sw - 1))
        ny = int((y - oy) * 65535 / max(1, sh - 1))
        mi = MOUSEINPUT(nx, ny, 0,
                        MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK, 0, 0)
        _send(INPUT(INPUT_MOUSE, INPUT_UNION(mi=mi)))

    def mouse_button(button, down):
        flags = {
            1: (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP),
            2: (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP),
            3: (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP),
        }.get(button)
        if not flags:
            return
        mi = MOUSEINPUT(0, 0, 0, flags[0] if down else flags[1], 0, 0)
        _send(INPUT(INPUT_MOUSE, INPUT_UNION(mi=mi)))

    def mouse_wheel(amount):
        mi = MOUSEINPUT(0, 0, ctypes.c_ulong(int(amount) & 0xFFFFFFFF).value,
                        MOUSEEVENTF_WHEEL, 0, 0)
        _send(INPUT(INPUT_MOUSE, INPUT_UNION(mi=mi)))

    def key_vk(vk, down):
        ki = KEYBDINPUT(vk, 0, 0 if down else KEYEVENTF_KEYUP, 0, 0)
        _send(INPUT(INPUT_KEYBOARD, INPUT_UNION(ki=ki)))

    def type_text(text):
        for ch in text:
            code = ord(ch)
            for up in (False, True):
                ki = KEYBDINPUT(0, code, KEYEVENTF_UNICODE | (KEYEVENTF_KEYUP if up else 0), 0, 0)
                _send(INPUT(INPUT_KEYBOARD, INPUT_UNION(ki=ki)))
            time.sleep(0.002)

    def monitors():
        """Returns [(x, y, w, h), ...] in virtual-desktop coordinates."""
        out = []

        class RECT(ctypes.Structure):
            _fields_ = [("left", ctypes.c_long), ("top", ctypes.c_long),
                        ("right", ctypes.c_long), ("bottom", ctypes.c_long)]

        MonitorEnumProc = ctypes.WINFUNCTYPE(ctypes.c_int, ctypes.c_void_p,
                                             ctypes.c_void_p, ctypes.POINTER(RECT),
                                             ctypes.c_void_p)

        def cb(hmon, hdc, lprect, data):
            r = lprect.contents
            out.append((r.left, r.top, r.right - r.left, r.bottom - r.top))
            return 1

        user32.EnumDisplayMonitors(0, 0, MonitorEnumProc(cb), 0)
        return out or [(0, 0, user32.GetSystemMetrics(0), user32.GetSystemMetrics(1))]

    def set_dpi_aware():
        try:
            ctypes.windll.shcore.SetProcessDpiAwareness(2)
        except Exception:
            try:
                user32.SetProcessDPIAware()
            except Exception:
                pass

else:  # non-Windows: capture still works, input injection does not
    def mouse_move_rel(dx, dy): pass
    def mouse_move_abs(x, y): pass
    def mouse_button(button, down): pass
    def mouse_wheel(amount): pass
    def key_vk(vk, down): pass
    def type_text(text): pass
    def monitors(): return [(0, 0, 1920, 1080)]
    def set_dpi_aware(): pass


# --------------------------------------------------------------------------
# Android keycode -> Windows virtual key
# --------------------------------------------------------------------------

ANDROID_TO_VK = {
    7: 0x30, 8: 0x31, 9: 0x32, 10: 0x33, 11: 0x34,
    12: 0x35, 13: 0x36, 14: 0x37, 15: 0x38, 16: 0x39,
    62: 0x20,    # space
    66: 0x0D,    # enter
    67: 0x08,    # backspace
    111: 0x1B,   # escape
    61: 0x09,    # tab
    19: 0x26, 20: 0x28, 21: 0x25, 22: 0x27,   # dpad up/down/left/right
    59: 0xA0, 60: 0xA1,   # shift left/right
    113: 0xA2, 114: 0xA3, # ctrl left/right
    57: 0xA4, 58: 0xA5,   # alt left/right
    92: 0x21, 93: 0x22,   # page up/down
    122: 0x24, 123: 0x23, # home/end
    112: 0x2E,            # forward delete
}
for _i in range(29, 55):          # KEYCODE_A .. KEYCODE_Z
    ANDROID_TO_VK[_i] = 0x41 + (_i - 29)
for _i in range(131, 143):        # F1 .. F12
    ANDROID_TO_VK[_i] = 0x70 + (_i - 131)


# --------------------------------------------------------------------------
# Gamepad -> keyboard/mouse mapping
# --------------------------------------------------------------------------

DEFAULT_PAD_MAP = {
    "left_stick": {"up": 0x57, "down": 0x53, "left": 0x41, "right": 0x44},  # WASD
    "right_stick_mouse_speed": 22.0,
    "deadzone": 0.18,
    "buttons": {
        "0": 0x20, "1": 0x11, "2": 0x52, "3": 0x45,
        "4": 0x51, "5": 0x46, "6": 0x09, "7": 0x1B,
        "8": 0x10, "9": 0x43,
        "10": 0x26, "11": 0x28, "12": 0x25, "13": 0x27,
    },
    "triggers": {"left_mouse_button": 2, "right_mouse_button": 1},
}


def load_pad_map(path):
    if path and os.path.isfile(path):
        try:
            with open(path, "r", encoding="utf-8") as f:
                data = json.load(f)
            merged = dict(DEFAULT_PAD_MAP)
            merged.update(data)
            return merged
        except Exception as e:
            print("[pad] failed to read %s: %s" % (path, e))
    return DEFAULT_PAD_MAP


class PadState:
    """Turns the phone's gamepad reports into held keys and mouse motion."""

    def __init__(self, pad_map, enabled):
        self.map = pad_map
        self.enabled = enabled
        self.lx = self.ly = self.rx = self.ry = 0.0
        self.lt = self.rt = 0.0
        self.buttons = 0
        self.held = set()
        self.trigger_down = {1: False, 2: False}
        self.lock = threading.Lock()
        self.running = False

    def update(self, msg):
        with self.lock:
            self.lx = float(msg.get("lx", 0))
            self.ly = float(msg.get("ly", 0))
            self.rx = float(msg.get("rx", 0))
            self.ry = float(msg.get("ry", 0))
            self.lt = float(msg.get("lt", 0))
            self.rt = float(msg.get("rt", 0))
            self.buttons = int(msg.get("b", 0))

    def start(self):
        if not self.enabled:
            return
        self.running = True
        threading.Thread(target=self._loop, daemon=True).start()

    def stop(self):
        self.running = False
        for vk in list(self.held):
            key_vk(vk, False)
        self.held.clear()
        for b, down in self.trigger_down.items():
            if down:
                mouse_button(b, False)
        self.trigger_down = {1: False, 2: False}

    def _hold(self, vk, want):
        if want and vk not in self.held:
            key_vk(vk, True)
            self.held.add(vk)
        elif not want and vk in self.held:
            key_vk(vk, False)
            self.held.discard(vk)

    def _loop(self):
        dz = float(self.map.get("deadzone", 0.18))
        speed = float(self.map.get("right_stick_mouse_speed", 22.0))
        sticks = self.map.get("left_stick", {})
        btns = self.map.get("buttons", {})
        trig = self.map.get("triggers", {})

        while self.running:
            with self.lock:
                lx, ly, rx, ry = self.lx, self.ly, self.rx, self.ry
                lt, rt, buttons = self.lt, self.rt, self.buttons

            self._hold(sticks.get("up", 0x57), ly < -dz)
            self._hold(sticks.get("down", 0x53), ly > dz)
            self._hold(sticks.get("left", 0x41), lx < -dz)
            self._hold(sticks.get("right", 0x44), lx > dz)

            for idx_str, vk in btns.items():
                self._hold(vk, bool(buttons & (1 << int(idx_str))))

            lb = trig.get("left_mouse_button", 2)
            rb = trig.get("right_mouse_button", 1)
            for value, button in ((lt, lb), (rt, rb)):
                want = value > 0.5
                if want != self.trigger_down.get(button, False):
                    mouse_button(button, want)
                    self.trigger_down[button] = want

            if abs(rx) > dz or abs(ry) > dz:
                mouse_move_rel(rx * speed, ry * speed)

            time.sleep(1 / 60.0)


# --------------------------------------------------------------------------
# Audio capture
# --------------------------------------------------------------------------

class AudioProbe:
    """
    Works out how (or whether) the desktop sound can be captured.

    Preference order:
      1. WASAPI loopback via pyaudiowpatch - records whatever the speakers play,
         needs no driver, no Stereo Mix, no configuration at all.
      2. A DirectShow capture device that looks like a loopback
         (Stereo Mix / VB-Cable / virtual-audio-capturer), driven by ffmpeg.
      3. Nothing - the server says so loudly and streams video only.
    """

    LOOPBACK_HINTS = ("stereo mix", "stereomix", "what u hear", "wave out",
                      "cable output", "vb-audio", "virtual-audio-capturer",
                      "loopback", "mix stereo")

    def __init__(self, ffmpeg, preference="auto"):
        self.ffmpeg = ffmpeg
        self.preference = preference
        self.backend = "none"
        self.device = None
        self.rate = AUDIO_RATE
        self.channels = AUDIO_CHANNELS
        self.note = ""
        self.hint = ""

    def probe(self):
        if self.preference == "off":
            self.backend = "none"
            self.note = "disabled with --audio off"
            return self

        if self.preference in ("auto", "wasapi") and IS_WINDOWS:
            if self._try_wasapi():
                return self
            if self.preference == "wasapi":
                self.note = "pyaudiowpatch not usable"
                self.hint = self._install_hint()
                return self

        if self.preference not in ("auto", "wasapi"):
            self.backend = "dshow"
            self.device = self.preference
            self.note = "DirectShow device requested on the command line"
            return self

        name = self._find_dshow_loopback()
        if name:
            self.backend = "dshow"
            self.device = name
            self.note = "DirectShow loopback device found"
            return self

        self.backend = "none"
        self.note = "no loopback capture available"
        self.hint = self._install_hint()
        return self

    def _try_wasapi(self):
        try:
            import pyaudiowpatch as pa
        except ImportError:
            return False
        try:
            p = pa.PyAudio()
            try:
                dev = p.get_default_wasapi_loopback()
            finally:
                p.terminate()
        except Exception as e:
            self.note = "WASAPI loopback probe failed: %s" % e
            return False
        if not dev:
            return False
        self.backend = "wasapi"
        self.device = dev
        self.rate = int(dev.get("defaultSampleRate") or AUDIO_RATE)
        self.channels = min(2, int(dev.get("maxInputChannels") or 2)) or 2
        self.note = "WASAPI loopback of '%s'" % dev.get("name", "default output")
        return True

    def _find_dshow_loopback(self):
        if not IS_WINDOWS or not self.ffmpeg:
            return None
        try:
            proc = subprocess.run(
                [self.ffmpeg, "-hide_banner", "-list_devices", "true", "-f", "dshow", "-i", "dummy"],
                capture_output=True, timeout=20,
                creationflags=0x08000000 if IS_WINDOWS else 0)
            text = (proc.stderr or b"").decode("utf-8", "replace")
        except Exception:
            return None
        devices = re.findall(r'"([^"]+)"\s*\(audio\)', text)
        for d in devices:
            low = d.lower()
            if any(h in low for h in self.LOOPBACK_HINTS):
                return d
        return None

    @staticmethod
    def _install_hint():
        return ("run:  pip install pyaudiowpatch     "
                "(captures the speakers directly, no driver needed)\n"
                "        or enable 'Stereo Mix' in Sound settings > Recording "
                "> right-click > Show Disabled Devices,\n"
                "        or install VB-Audio Virtual Cable.")


class AudioSource:
    """Produces raw PCM s16le chunks from whichever backend the probe picked."""

    def __init__(self, probe, ffmpeg):
        self.probe = probe
        self.ffmpeg = ffmpeg
        self.stream = None
        self.pyaudio = None
        self.proc = None
        self.running = False
        # Guards every native PortAudio call. Closing a WASAPI stream while the
        # pump thread was inside read() used to take the whole process down with
        # a segfault (exit 139), which looked to the user like "the server just
        # died after I disconnected".
        self._lock = threading.Lock()

    @property
    def enabled(self):
        return self.probe.backend != "none"

    def start(self):
        if not self.enabled:
            return False
        if self.probe.backend == "wasapi":
            return self._start_wasapi()
        return self._start_dshow()

    def _start_wasapi(self):
        import pyaudiowpatch as pa
        dev = self.probe.device
        self.pyaudio = pa.PyAudio()
        self.stream = self.pyaudio.open(
            format=pa.paInt16,
            channels=self.probe.channels,
            rate=self.probe.rate,
            input=True,
            input_device_index=dev["index"],
            frames_per_buffer=AUDIO_CHUNK)
        self.running = True
        return True

    def _start_dshow(self):
        cmd = [self.ffmpeg, "-hide_banner", "-loglevel", "error",
               "-f", "dshow", "-audio_buffer_size", "40",
               "-i", "audio=%s" % self.probe.device,
               "-ac", str(self.probe.channels), "-ar", str(self.probe.rate),
               "-f", "s16le", "-"]
        self.proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                     bufsize=0,
                                     creationflags=0x08000000 if IS_WINDOWS else 0)
        self.running = True
        return True

    def read(self):
        """
        One chunk of PCM. b"" means "nothing right now, ask again" and None means
        the source is finished.

        WASAPI loopback produces NOTHING while the speakers are idle - it is not
        an error, it is silence at the driver level. The old code blocked in
        read() and treated a failed read as fatal, so connecting while the PC
        happened to be quiet killed the audio pump for the whole session: start
        a song afterwards and it stayed silent forever. Polling
        get_read_available() instead keeps the pump alive through quiet spells
        and lets stop() take the lock promptly.
        """
        if not self.running:
            return None
        if self.stream is not None:
            with self._lock:
                if not self.running or self.stream is None:
                    return None
                try:
                    if self.stream.get_read_available() < AUDIO_CHUNK:
                        return b""
                    return self.stream.read(AUDIO_CHUNK, exception_on_overflow=False)
                except Exception as e:
                    print("[audio] read failed: %s" % e, flush=True)
                    return b""
        if self.proc is not None:
            try:
                want = AUDIO_CHUNK * self.probe.channels * 2
                data = self.proc.stdout.read(want)
                return data or None
            except Exception:
                return None
        return None

    def stop(self):
        self.running = False
        with self._lock:
            if self.stream is not None:
                try:
                    self.stream.stop_stream()
                    self.stream.close()
                except Exception:
                    pass
                self.stream = None
            if self.pyaudio is not None:
                try:
                    self.pyaudio.terminate()
                except Exception:
                    pass
                self.pyaudio = None
        if self.proc is not None:
            try:
                self.proc.kill()
            except Exception:
                pass
            self.proc = None


# --------------------------------------------------------------------------
# ffmpeg video capture
# --------------------------------------------------------------------------

def app_dir():
    """Folder the program lives in - the exe folder once PyInstaller has frozen it."""
    if getattr(sys, "frozen", False):
        return os.path.dirname(os.path.abspath(sys.executable))
    return os.path.dirname(os.path.abspath(__file__))


def find_ffmpeg(explicit=None):
    if explicit and os.path.isfile(explicit):
        return explicit
    here = app_dir()
    for candidate in (os.path.join(here, "bin", "ffmpeg.exe" if IS_WINDOWS else "ffmpeg"),
                      os.path.join(here, "ffmpeg.exe" if IS_WINDOWS else "ffmpeg")):
        if os.path.isfile(candidate):
            return candidate
    return shutil.which("ffmpeg")


def ffmpeg_has(ffmpeg, kind, name):
    """True when this ffmpeg build lists `name` under -filters / -encoders."""
    if not ffmpeg:
        return False
    try:
        out = subprocess.run([ffmpeg, "-hide_banner", "-" + kind],
                             capture_output=True, text=True, timeout=20)
        return (" " + name + " ") in (out.stdout or "") or (" " + name + "\n") in (out.stdout or "")
    except Exception:
        return False


def probe_capture(ffmpeg, log=print):
    """
    Which capture path this machine can actually use.

    gdigrab is GDI BitBlt: it copies the whole desktop through the CPU, and on a
    1600x900 desktop it measures ~51 fps at 0.99x speed - meaning it is already
    at its ceiling and any hiccup drops frames. ddagrab is the Desktop
    Duplication API: the copy happens on the GPU, and the same machine holds 57
    fps at 1.00x with a fraction of the CPU. That is the difference between
    "60 fps requested" and 60 fps delivered.

    Verified by running it, not by reading a feature list: a build can list the
    filter and still fail on a machine with no D3D11 device or a locked session.
    """
    if not IS_WINDOWS or not ffmpeg:
        return "x11grab" if not IS_WINDOWS else "gdigrab"
    if not ffmpeg_has(ffmpeg, "filters", "ddagrab"):
        log("capture: ddagrab not in this ffmpeg build, using gdigrab")
        return "gdigrab"
    try:
        test = [ffmpeg, "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "ddagrab=output_idx=0:framerate=30,hwdownload,format=bgra",
                "-frames:v", "4", "-f", "null", "-"]
        r = subprocess.run(test, capture_output=True, text=True, timeout=25,
                           creationflags=0x08000000 if IS_WINDOWS else 0)
        if r.returncode == 0:
            log("capture: ddagrab (Desktop Duplication, GPU) - the fast path")
            return "ddagrab"
        log("capture: ddagrab failed here (%s), using gdigrab"
            % (r.stderr or "").strip().splitlines()[-1:] or "?")
    except Exception as e:
        log("capture: ddagrab test failed (%s), using gdigrab" % e)
    return "gdigrab"


def probe_encoder(ffmpeg, want, log=print):
    """
    Picks the video encoder. `want` is auto / x264 / nvenc / qsv / amf.

    A hardware encoder takes the load off the CPU entirely, but the phone
    decodes with MediaCodec and needs a plain baseline-ish Annex-B stream with
    the headers repeated in band, so anything picked here is set up for that -
    and it is tested before it is trusted.
    """
    order = {
        "auto": ["h264_nvenc", "h264_qsv", "h264_amf", "libx264"],
        "nvenc": ["h264_nvenc", "libx264"],
        "qsv": ["h264_qsv", "libx264"],
        "amf": ["h264_amf", "libx264"],
        "x264": ["libx264"],
    }.get((want or "auto").lower(), ["libx264"])

    for enc in order:
        if enc == "libx264":
            log("encoder: libx264 (CPU, ultrafast)")
            return enc
        if not ffmpeg_has(ffmpeg, "encoders", enc):
            continue
        try:
            # Tested with the exact options a session will use: an encoder
            # that exists but rejects one of the low-latency switches would
            # otherwise pass here and fail on the first real connection.
            test = [ffmpeg, "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "color=c=black:s=640x360:r=30",
                    "-frames:v", "8", "-pix_fmt", "nv12"] \
                   + encoder_args(enc, 30, 4) + ["-f", "null", "-"]
            r = subprocess.run(test, capture_output=True, text=True, timeout=30,
                               creationflags=0x08000000 if IS_WINDOWS else 0)
            if r.returncode == 0:
                log("encoder: %s (hardware)" % enc)
                return enc
        except Exception:
            pass
    log("encoder: libx264 (CPU, ultrafast)")
    return "libx264"


def encoder_args(encoder, fps, mbps):
    """
    Encoder options, every one of them chosen for latency first.

    The rate-control buffer is three frames' worth of bits. The largest frame
    the encoder may emit - in practice every keyframe - has to cross the link in
    one burst, and on a slow link that burst is a stall: at 25 Mbps the old
    1/8 s buffer allowed a 390 KB keyframe, 325 datagrams, which a 2.4 GHz
    phone link carrying ~39 Mbps needs 80 ms to deliver while every later frame
    waits behind it. Three frames is 156 KB.

    libx264: -tune zerolatency already means sliced threads, and that must be
    left alone. The old command line added sliced-threads=0, which silently
    switched x264 to FRAME threading - and frame threading holds back
    (threads - 1) frames before the first one comes out. Measured on a 12-thread
    CPU at 1600x900@60: 240 ms of delay from that one option. Sliced threads
    mean several slices per picture, which is fine now that the phone is handed
    whole access units instead of loose NAL units.
    """
    rate = ["-b:v", "%dM" % mbps, "-maxrate", "%dM" % mbps,
            "-bufsize", "%dk" % max(300, mbps * 1000 * 3 // fps)]
    # A keyframe every second. When a frame is lost for good the picture can
    # only resume at the next keyframe, so this interval is the longest freeze
    # there can be - and with keyframes capped at three frames' worth of bits
    # one per second costs about 5% of the bitrate.
    gop = fps

    if encoder == "libx264":
        args = ["-c:v", "libx264",
                "-preset", "ultrafast",
                "-tune", "zerolatency",
                "-profile:v", "baseline",
                "-pix_fmt", "yuv420p",
                "-x264-params",
                "keyint=%d:min-keyint=%d:scenecut=0" % (gop, gop)] + rate
    elif encoder == "h264_nvenc":
        args = ["-c:v", "h264_nvenc", "-preset", "p1", "-tune", "ull",
                "-rc", "cbr", "-zerolatency", "1", "-delay", "0",
                "-profile:v", "baseline", "-forced-idr", "1"] + rate
    elif encoder == "h264_qsv":
        # async_depth defaults to 4, i.e. four frames queued inside the encoder.
        args = ["-c:v", "h264_qsv", "-preset", "veryfast", "-async_depth", "1",
                "-look_ahead", "0", "-profile:v", "baseline"] + rate
    elif encoder == "h264_amf":
        # async_depth defaults to 16 here; "higher values increase output latency".
        args = ["-c:v", "h264_amf", "-usage", "ultralowlatency", "-quality", "speed",
                "-rc", "cbr", "-latency", "1", "-async_depth", "1",
                "-profile:v", "baseline"] + rate
    else:
        args = ["-c:v", encoder] + rate

    return args + ["-bf", "0", "-g", str(gop)]


# FLV, not raw H.264, and only as far as the pipe to this process: a raw
# Annex-B stream has no end-of-frame marker, so the reader cannot know a
# picture is complete until the NEXT one starts - a whole frame interval of
# delay built into the format. FLV tags carry their length, so a frame is
# forwarded the moment its last byte leaves the encoder.
MUX_ARGS = ["-an", "-flush_packets", "1", "-flvflags", "no_duration_filesize",
            "-f", "flv", "-"]


def build_ffmpeg_cmd(ffmpeg, region, out_w, out_h, fps, mbps, show_cursor,
                     capture="gdigrab", encoder="libx264"):
    x, y, w, h = region
    w -= w % 2
    h -= h % 2
    cmd = [ffmpeg, "-hide_banner", "-loglevel", "warning"]

    scaled = (out_w != w or out_h != h)

    if capture == "ddagrab":
        # The WHOLE chain lives inside the capture graph, download included, and
        # the queue behind it holds one frame.
        #
        # It used to be "-i ddagrab  -vf hwdownload,...": capture in one thread,
        # download in another. The download then had to wait for the capture
        # thread, which sits inside the Desktop Duplication call most of every
        # frame interval - so it managed about 70 fps flat out, the queue between
        # the two stayed full, and every picture was 150-200 ms old before the
        # encoder ever saw it (measured: median 145 ms behind the freshest frame).
        # In one thread there is nothing to wait for and nothing to queue: the
        # same measurement gives 13 ms. If the machine cannot keep up, the capture
        # simply happens a little later and grabs whatever the desktop looks like
        # THEN - a skipped frame, never an old one.
        chain = ["ddagrab=output_idx=0:framerate=%d:draw_mouse=%d"
                 % (fps, 1 if show_cursor else 0),
                 "hwdownload", "format=bgra"]
        if scaled:
            chain.append("scale=%d:%d:flags=bilinear" % (out_w, out_h))
        chain.append("format=nv12" if encoder != "libx264" else "format=yuv420p")
        cmd += ["-thread_queue_size", "1", "-f", "lavfi", "-i", ",".join(chain)]
    elif capture == "pattern":
        # Diagnostic source: a full-motion, hard-to-compress picture generated
        # in real time. Every frame is as large as the bitrate allows, which is
        # what playing a video full screen does to the stream - without needing
        # anything on the real desktop.
        # No initial burst: -re otherwise releases the first half second of
        # frames at once, which a real capture never does.
        cmd += ["-re", "-readrate_initial_burst", "0", "-f", "lavfi", "-i",
                "testsrc2=s=%dx%d:r=%d,noise=alls=24:allf=t,format=%s"
                % (out_w, out_h, fps, "nv12" if encoder != "libx264" else "yuv420p")]
    elif capture == "gdigrab":
        cmd += ["-f", "gdigrab", "-framerate", str(fps),
                "-draw_mouse", "1" if show_cursor else "0",
                "-offset_x", str(x), "-offset_y", str(y),
                "-video_size", "%dx%d" % (w, h),
                # 32M of probing is a second of startup for nothing: the format
                # of a desktop grab is never in doubt.
                "-probesize", "2M", "-i", "desktop"]
        if scaled:
            cmd += ["-vf", "scale=%d:%d:flags=bilinear" % (out_w, out_h)]
    else:
        cmd += ["-f", "x11grab", "-framerate", str(fps),
                "-video_size", "%dx%d" % (w, h),
                "-i", ":0.0+%d,%d" % (x, y)]
        if scaled:
            cmd += ["-vf", "scale=%d:%d:flags=bilinear" % (out_w, out_h)]

    return cmd + encoder_args(encoder, fps, mbps) + MUX_ARGS


# --------------------------------------------------------------------------
# Frames out of ffmpeg, frames onto the network
# --------------------------------------------------------------------------

START_CODE = b"\x00\x00\x00\x01"


class FlvDemux:
    """
    Turns the FLV byte stream on ffmpeg's stdout into complete H.264 access
    units in Annex-B form, each one available the instant its last byte is read.

    Keyframes get SPS/PPS put in front of them (taken from the stream's AVC
    configuration record) so the phone can start, or restart, on any keyframe.
    """

    def __init__(self):
        self.buf = bytearray()
        self.header_done = False
        self.config = b""          # SPS + PPS, Annex-B
        self.nal_len = 4

    def feed(self, data):
        """Returns [(access_unit_bytes, is_keyframe), ...] completed by `data`."""
        out = []
        buf = self.buf
        buf += data
        pos = 0
        if not self.header_done:
            if len(buf) < 13:
                return out
            # 9-byte file header (its real size is stored in it) + PreviousTagSize0
            pos = int.from_bytes(buf[5:9], "big") + 4
            if len(buf) < pos:
                return out
            self.header_done = True
        n = len(buf)
        while n - pos >= 11:
            size = int.from_bytes(buf[pos + 1:pos + 4], "big")
            end = pos + 11 + size + 4
            if n < end:
                break
            if buf[pos] == 9 and size >= 5:
                au = self._video(buf, pos + 11, size)
                if au is not None:
                    out.append(au)
            pos = end
        if pos:
            del buf[:pos]
        return out

    def _video(self, buf, off, size):
        first = buf[off]
        if first & 0x80 or (first & 0x0F) != 7:        # enhanced-FLV or not AVC
            return None
        key = (first >> 4) == 1
        kind = buf[off + 1]
        body = buf[off + 5:off + size]
        if kind == 0:
            self._config(bytes(body))
            return None
        if kind != 1 or not body:
            return None

        length = self.nal_len
        if length == 4:
            # Same width as a start code: overwrite the length fields in place.
            i, n = 0, len(body)
            first_type = body[4] & 0x1F if n > 4 else 0
            while i + 4 <= n:
                step = int.from_bytes(body[i:i + 4], "big")
                body[i:i + 4] = START_CODE
                i += 4 + step
            au = body
        else:
            au = bytearray()
            i, n = 0, len(body)
            first_type = body[length] & 0x1F if n > length else 0
            while i + length <= n:
                step = int.from_bytes(body[i:i + length], "big")
                au += START_CODE
                au += body[i + length:i + length + step]
                i += length + step
        if key and self.config and first_type != 7:
            return self.config + bytes(au), True
        return bytes(au), key

    def _config(self, rec):
        """AVCDecoderConfigurationRecord -> Annex-B SPS + PPS."""
        try:
            self.nal_len = (rec[4] & 3) + 1
            out = bytearray()
            pos = 6
            for _ in range(rec[5] & 0x1F):
                ln = int.from_bytes(rec[pos:pos + 2], "big")
                out += START_CODE + rec[pos + 2:pos + 2 + ln]
                pos += 2 + ln
            count = rec[pos]
            pos += 1
            for _ in range(count):
                ln = int.from_bytes(rec[pos:pos + 2], "big")
                out += START_CODE + rec[pos + 2:pos + 2 + ln]
                pos += 2 + ln
            self.config = bytes(out)
        except IndexError:
            pass


class UdpVideo:
    """
    Video frames as UDP datagrams, sent to the port the phone named in its hello.

    Why not the TCP socket: TCP delivers in order or not at all, so one lost
    Wi-Fi frame stalls every picture behind it until the retransmission lands,
    and a backlog once formed is never dropped - it is played out late. Here a
    late picture is simply the newest one, and the only things ever sent twice
    are the exact datagrams the phone reports missing.

    The socket is bound to the local address the phone connected to. With Wi-Fi
    and a USB-tethering adapter both up, that is what keeps the video on the
    same link as the control connection instead of wherever the default route
    points.
    """

    HEADER = struct.Struct(">BBHIIHH")
    MAGIC = 0x56
    PAYLOAD = 1200            # + 16 header + 28 IP/UDP: well inside a 1500 MTU
    RING = 4096               # datagrams kept for retransmission (~1.5 s at 25 Mbps)
    BURST = 64                # datagrams between breaths when a frame is large

    # Re-sending is rationed, because un-rationed it is how the stream kills
    # its own link. Measured on a phone on 2.4 GHz at 25 Mbps: the phone asked
    # for each missing datagram every 8 ms, the answer needed 20-40 ms to
    # arrive, so every loss was answered several times over; the copies filled
    # the link, more was lost, more was asked for - 4400 re-sent datagrams a
    # second on top of 2640 new ones, on a link that carries about 4000.
    RESEND_GAP = 0.015        # the same datagram at most once per 15 ms
    RESEND_SHARE = 0.25       # and all re-sends together at most 25% of the stream
    RESEND_BURST = 300.0      # ...with room to repair one whole keyframe at once

    def __init__(self, local_ip, peer_ip, peer_port):
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 4 << 20)
        except OSError:
            pass
        try:
            self.sock.bind((local_ip, 0))
        except OSError:
            pass
        self.sock.connect((peer_ip, peer_port))
        self.local = self.sock.getsockname()
        self.sid = random.randint(1, 0xFFFF)
        self.seq = 0
        self.frame = 0
        self.ring = {}
        self.order = collections.deque()
        self.resent_at = {}
        self.budget = self.RESEND_BURST
        self.lock = threading.Lock()
        self.sent = 0
        self.resent = 0
        self.refused = 0
        self.errors = 0

    def send_frame(self, au, key):
        size = self.PAYLOAD
        count = (len(au) + size - 1) // size
        if count <= 0 or count > 0xFFFF:
            return
        view = memoryview(au)
        pack = self.HEADER.pack
        flags = 1 if key else 0
        seq = self.seq
        packets = [pack(self.MAGIC, flags, self.sid, (seq + i) & 0xFFFFFFFF,
                        self.frame, i, count) + view[i * size:(i + 1) * size]
                   for i in range(count)]
        with self.lock:
            ring, order = self.ring, self.order
            for i, p in enumerate(packets):
                s = (seq + i) & 0xFFFFFFFF
                ring[s] = p
                order.append(s)
            while len(order) > self.RING:
                old = order.popleft()
                ring.pop(old, None)
                self.resent_at.pop(old, None)
            self.budget = min(self.RESEND_BURST, self.budget + count * self.RESEND_SHARE)
        self.seq = (seq + count) & 0xFFFFFFFF
        self.frame = (self.frame + 1) & 0xFFFFFFFF

        send = self.sock.send
        for i, p in enumerate(packets):
            try:
                send(p)
            except OSError:
                self.errors += 1
            # A keyframe is hundreds of datagrams. Handing them to the driver
            # in one go is how the first ones push the last ones out of a queue.
            if i % self.BURST == self.BURST - 1 and i + 1 < count:
                time.sleep(0.0005)
        self.sent += count

    def resend(self, seqs):
        now = time.monotonic()
        packets = []
        with self.lock:
            for s in seqs[:512]:
                try:
                    s = int(s) & 0xFFFFFFFF
                except (TypeError, ValueError):
                    continue
                p = self.ring.get(s)
                if p is None:
                    continue
                if self.budget < 1.0 or now - self.resent_at.get(s, 0.0) < self.RESEND_GAP:
                    self.refused += 1
                    continue
                self.budget -= 1.0
                self.resent_at[s] = now
                packets.append(p)
        for p in packets:
            try:
                self.sock.send(p)
                self.resent += 1
            except OSError:
                self.errors += 1

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


# --------------------------------------------------------------------------
# Session
# --------------------------------------------------------------------------

class Session:
    def __init__(self, conn, addr, cfg):
        self.conn = conn
        self.addr = addr
        self.cfg = cfg
        self.proc = None
        self.running = True
        self.pad = None
        self.audio = None
        self.udp = None
        self.allow_input = False
        self.last_rx = time.monotonic()
        self.region = cfg["region"]
        self.send_lock = threading.Lock()

    def log(self, *a):
        print("[%s]" % (self.addr[0],), *a, flush=True)

    # ---- framing --------------------------------------------------------

    def send_packet(self, ptype, payload):
        header = struct.pack(">BI", ptype, len(payload))
        with self.send_lock:
            self.conn.sendall(header + payload)

    # ---- lifecycle ------------------------------------------------------

    def run(self):
        try:
            hello = self.read_line()
            if not hello:
                return
            try:
                req = json.loads(hello)
            except Exception:
                req = {}
            w = int(req.get("w", 1600))
            h = int(req.get("h", 900))
            fps = max(15, min(120, int(req.get("fps", 60))))
            # 25 Mbps by default, not 12: this is a LAN, and 1600x900 at 60 fps
            # through an ultrafast baseline encoder needs the headroom or it
            # comes out soft and blocky on movement.
            mbps = max(2, min(120, int(req.get("mbps", 25))))
            allow_input = bool(req.get("input", True)) and not self.cfg["no_input"]
            self.allow_input = allow_input
            want_audio = bool(req.get("audio", True))
            try:
                udp_port = int(req.get("udp", 0) or 0)
            except (TypeError, ValueError):
                udp_port = 0
            if self.cfg.get("no_udp") or not 0 < udp_port < 65536:
                udp_port = 0

            w -= w % 2
            h -= h % 2
            self.log("client wants %dx%d @%dfps %dMbps input=%s audio=%s video=%s"
                     % (w, h, fps, mbps, allow_input, want_audio,
                        "udp:%d" % udp_port if udp_port else "tcp"))

            ffmpeg = self.cfg["ffmpeg"]
            if not ffmpeg:
                self.conn.sendall(b'{"ok":false,"error":"ffmpeg not found"}\n')
                return

            probe = self.cfg["audio_probe"]
            audio_on = want_audio and probe.backend != "none"

            if udp_port:
                try:
                    self.udp = UdpVideo(self.conn.getsockname()[0], self.addr[0], udp_port)
                    self.log("video: UDP %s:%d -> %s:%d"
                             % (self.udp.local[0], self.udp.local[1], self.addr[0], udp_port))
                except OSError as e:
                    self.log("video: UDP socket failed (%s), using TCP" % e)
                    self.udp = None

            reply = {
                "ok": True, "w": w, "h": h, "fps": fps, "framed": True,
                # every video packet is one complete access unit
                "au": True,
                "udp": self.udp is not None,
                "udp_sid": self.udp.sid if self.udp else 0,
                "audio_on": audio_on,
                "audio_rate": probe.rate,
                "audio_ch": probe.channels,
                "audio_backend": probe.backend,
                "audio_note": probe.note,
            }
            # Compact separators on purpose: older phone builds look for the
            # literal text "audio_on":true, which the default ", " / ": " never
            # produced - so the sound this server captured was never played.
            self.conn.sendall((json.dumps(reply, separators=(",", ":")) + "\n").encode("utf-8"))

            cmd = build_ffmpeg_cmd(ffmpeg, self.region, w, h, fps, mbps, self.cfg["cursor"],
                                   self.cfg.get("capture", "gdigrab"),
                                   self.cfg.get("encoder", "libx264"))
            self.log("ffmpeg:", " ".join(cmd))
            creationflags = 0x08000000 if IS_WINDOWS else 0     # CREATE_NO_WINDOW
            self.proc = subprocess.Popen(cmd, stdout=subprocess.PIPE,
                                         stderr=subprocess.PIPE, bufsize=0,
                                         creationflags=creationflags)
            threading.Thread(target=self.pump_stderr, daemon=True).start()

            if audio_on:
                self.audio = AudioSource(probe, ffmpeg)
                try:
                    self.audio.start()
                    threading.Thread(target=self.pump_audio, daemon=True).start()
                    self.log("audio: streaming via %s @ %d Hz x%d"
                             % (probe.backend, probe.rate, probe.channels))
                except Exception as e:
                    self.log("audio failed to start:", e)
                    self.audio = None
            else:
                self.log("audio: not streaming (%s)" % probe.note)

            if allow_input:
                self.pad = PadState(self.cfg["pad_map"], True)
                self.pad.start()
            # Always read the control channel, input allowed or not: it also
            # carries the retransmission requests and the phone's heartbeat.
            threading.Thread(target=self.read_input, daemon=True).start()
            if self.udp:
                threading.Thread(target=self.watchdog, daemon=True).start()

            self.pump_video()
        except (ConnectionResetError, BrokenPipeError, OSError) as e:
            self.log("connection ended:", e)
        finally:
            self.close()

    def read_line(self):
        buf = b""
        while b"\n" not in buf and len(buf) < 4096:
            chunk = self.conn.recv(1)
            if not chunk:
                return None
            buf += chunk
        return buf.decode("utf-8", "replace").strip()

    def pump_stderr(self):
        for raw in iter(self.proc.stderr.readline, b""):
            line = raw.decode("utf-8", "replace").strip()
            if line:
                self.log("ffmpeg:", line)

    def pump_video(self):
        out = self.proc.stdout
        demux = FlvDemux()
        udp = self.udp
        while self.running:
            data = out.read(1 << 18)
            if not data:
                break
            for au, key in demux.feed(data):
                if udp:
                    udp.send_frame(au, key)
                else:
                    self.send_packet(PKT_VIDEO, au)

    def watchdog(self):
        """
        UDP has no connection to break, so a phone that walked out of range
        would be streamed at forever while holding the only client slot. The
        phone pings twice a second; five seconds of silence ends the session.
        """
        last_report = time.monotonic()
        shown = (0, 0)
        while self.running:
            time.sleep(0.5)
            now = time.monotonic()
            if now - self.last_rx > 5.0:
                self.log("no heartbeat from the phone for 5 s - ending the session")
                self.stop_stream()
                return
            udp = self.udp
            if udp and now - last_report >= 10.0:
                last_report = now
                if (udp.sent, udp.resent) != shown:
                    ds, dr = udp.sent - shown[0], udp.resent - shown[1]
                    self.log("udp: last 10 s %d datagrams, %d re-sent (%.1f%%) | total %d, "
                             "%d re-sent, %d requests refused%s"
                             % (ds, dr, 100.0 * dr / max(1, ds), udp.sent, udp.resent,
                                udp.refused,
                                ", %d send errors" % udp.errors if udp.errors else ""))
                    shown = (udp.sent, udp.resent)

    def stop_stream(self):
        """Ends the session from any thread: killing ffmpeg unblocks pump_video."""
        self.running = False
        proc = self.proc
        if proc:
            try:
                proc.kill()
            except Exception:
                pass

    def pump_audio(self):
        while self.running and self.audio is not None:
            data = self.audio.read()
            if data is None:
                break                       # source really is gone
            if not data:
                time.sleep(0.004)           # speakers idle: wait, do not give up
                continue
            try:
                self.send_packet(PKT_AUDIO, data)
            except OSError:
                break

    # ---- input ----------------------------------------------------------

    def read_input(self):
        sock = self.conn
        while self.running:
            head = self.recv_exact(sock, 4)
            if not head:
                break
            (length,) = struct.unpack(">I", head)
            if length <= 0 or length > 1 << 20:
                break
            body = self.recv_exact(sock, length)
            if not body:
                break
            self.last_rx = time.monotonic()
            try:
                msg = json.loads(body.decode("utf-8"))
            except Exception:
                continue
            if isinstance(msg, dict):
                self.handle_input(msg)
        # The phone hung up. With video on UDP nothing else would ever notice.
        if self.running:
            self.stop_stream()

    @staticmethod
    def recv_exact(sock, n):
        buf = b""
        while len(buf) < n:
            try:
                chunk = sock.recv(n - len(buf))
            except OSError:
                return None
            if not chunk:
                return None
            buf += chunk
        return buf

    def handle_input(self, msg):
        t = msg.get("t")
        try:
            if t == "nack":
                seqs = msg.get("s")
                if self.udp and isinstance(seqs, list):
                    self.udp.resend(seqs)
                return
            if t == "ping" or not self.allow_input:
                return
            if t == "m":
                mouse_move_rel(msg.get("dx", 0), msg.get("dy", 0))
            elif t == "ma":
                x, y, w, h = self.region
                mouse_move_abs(x + float(msg.get("x", 0)) * w,
                               y + float(msg.get("y", 0)) * h)
            elif t == "mb":
                mouse_button(int(msg.get("b", 1)), bool(msg.get("d", False)))
            elif t == "w":
                mouse_wheel(int(msg.get("a", 0)) * 12)
            elif t == "k":
                vk = ANDROID_TO_VK.get(int(msg.get("k", 0)))
                if vk:
                    key_vk(vk, bool(msg.get("d", False)))
            elif t == "text":
                type_text(str(msg.get("s", "")))
            elif t == "pad":
                if self.pad:
                    self.pad.update(msg)
        except Exception as e:
            self.log("input failed:", e)

    def close(self):
        self.running = False
        if self.pad:
            self.pad.stop()
        if self.audio:
            self.audio.stop()
        if self.proc:
            try:
                self.proc.kill()
            except Exception:
                pass
        if self.udp:
            self.log("udp: %d datagrams sent, %d re-sent on request, %d requests refused"
                     % (self.udp.sent, self.udp.resent, self.udp.refused))
            self.udp.close()
        try:
            self.conn.close()
        except Exception:
            pass
        self.log("session closed")


# --------------------------------------------------------------------------
# Discovery + main
# --------------------------------------------------------------------------

def discovery_thread(port, name):
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(("", DISCOVERY_PORT))
    except OSError as e:
        print("[discovery] disabled: %s" % e)
        return
    payload = json.dumps({"name": name, "port": port}).encode("utf-8")
    while True:
        try:
            data, addr = s.recvfrom(256)
            if data.strip().startswith(b"VRCENTURY"):
                s.sendto(payload, addr)
        except OSError:
            break


NIC_QUERY = (
    "Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -notlike '127.*' "
    "-and $_.IPAddress -notlike '169.254.*' } | ForEach-Object { "
    "$a = Get-NetAdapter -InterfaceIndex $_.InterfaceIndex -ErrorAction SilentlyContinue; "
    "$i = Get-NetIPInterface -InterfaceIndex $_.InterfaceIndex -AddressFamily IPv4 "
    "-ErrorAction SilentlyContinue; "
    "[pscustomobject]@{ip=$_.IPAddress; idx=$_.InterfaceIndex; alias=$_.InterfaceAlias; "
    "desc=[string]$a.InterfaceDescription; metric=[int]$i.InterfaceMetric; "
    "status=[string]$a.Status} } | ConvertTo-Json -Compress"
)

# Names Windows gives a phone that is sharing its connection over the cable.
# Deliberately not just "usb": a USB Ethernet dongle is an ordinary LAN card.
USB_HINTS = ("remote ndis", "rndis", "usbncm", "ncm host", "internet sharing",
             "tether", "android", "mobile device ethernet")
VIRTUAL_HINTS = ("hyper-v", "vethernet", "vmware", "virtualbox", "wsl", "loopback",
                 "tap-", "wintun", "wireguard", "vpn", "bluetooth")


def nic_kind(desc, alias):
    """usb / hotspot / wifi / virtual / lan, from the adapter's own description."""
    text = ("%s %s" % (desc, alias)).lower()
    if any(h in text for h in VIRTUAL_HINTS):
        return "virtual"
    if "wi-fi direct" in text:
        return "hotspot"                 # Windows Mobile Hotspot: this PC is the AP
    if any(h in text for h in ("wi-fi", "wifi", "wireless", "802.11", "wlan")):
        return "wifi"
    if any(h in text for h in USB_HINTS):
        return "usb"
    return "lan"


def list_nics():
    """
    [{ip, idx, alias, desc, metric, kind}, ...] for every live IPv4 address.

    The phone can reach this PC over more than one link at once (Wi-Fi and a
    USB-tethering adapter), and which address gets typed into the app decides
    which link carries the video. Empty when the query cannot be run.
    """
    if not IS_WINDOWS:
        return []
    try:
        r = subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-Command", NIC_QUERY],
                           capture_output=True, text=True, timeout=20,
                           creationflags=0x08000000)
        data = json.loads(r.stdout or "[]")
    except Exception:
        return []
    if isinstance(data, dict):
        data = [data]
    out = []
    for d in data:
        if not isinstance(d, dict) or not d.get("ip"):
            continue
        if d.get("status") and d["status"] != "Up":
            continue
        d["kind"] = nic_kind(d.get("desc") or "", d.get("alias") or "")
        out.append(d)
    order = {"usb": 0, "hotspot": 1, "wifi": 2, "lan": 3, "virtual": 4}
    out.sort(key=lambda d: order.get(d["kind"], 9))
    return out


NIC_LABEL = {
    "usb": "USB CABLE (phone's USB tethering) - the fastest link, no radio in it",
    "hotspot": "this PC's Mobile Hotspot - the phone joins it directly",
    "wifi": "Wi-Fi through the router - use the 5 GHz band",
    "lan": "wired LAN",
    "virtual": "virtual adapter - usually not a way to the phone",
}


def print_network(nics, fallback_ips):
    if not nics:
        for ip in fallback_ips:
            print("   -> enter this IP in the phone app:  %s" % ip)
        return
    print(" network   : enter ONE of these in the phone app (or let it search):")
    for n in nics:
        print("   -> %-15s  %s" % (n["ip"], NIC_LABEL.get(n["kind"], n["kind"])))
        print("      %s  [%s]  metric %s" % (n.get("alias", "?"), n.get("desc", "?"),
                                              n.get("metric", "?")))
    usb = [n for n in nics if n["kind"] == "usb"]
    wifi = [n for n in nics if n["kind"] == "wifi"]
    for u in usb:
        if any(int(u.get("metric") or 0) <= int(w.get("metric") or 0) for w in wifi):
            print(" !! USB adapter '%s' has metric %s, not above the Wi-Fi adapter's."
                  % (u.get("alias"), u.get("metric")))
            print("    Windows may now send this PC's own Internet traffic through the phone")
            print("    (mobile data used up, Wi-Fi sessions dropped).")
            print("    Run  usb-cable-setup.bat  once: it raises that metric to 100.")


def raise_timer_resolution():
    """
    1 ms timer ticks for this process. The default tick is 15.6 ms, which turns
    the sub-millisecond breath between datagram bursts, and the 4 ms audio poll,
    into waits several times longer than asked for.
    """
    if IS_WINDOWS:
        try:
            ctypes.WinDLL("winmm").timeBeginPeriod(1)
        except Exception:
            pass


def local_ips():
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ips.add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except OSError:
        pass
    return sorted(i for i in ips if not i.startswith("127."))


def main():
    ap = argparse.ArgumentParser(description="VR Century desktop streaming server")
    ap.add_argument("--port", type=int, default=DEFAULT_PORT)
    ap.add_argument("--monitor", type=int, default=0, help="monitor index (0 = primary)")
    ap.add_argument("--region", default="", help="custom capture region x,y,w,h")
    ap.add_argument("--ffmpeg", default="", help="path to ffmpeg")
    ap.add_argument("--encoder", default="x264",
                    help="video encoder: x264 (default, safest) | auto | nvenc | qsv | amf")
    ap.add_argument("--capture", default="auto",
                    help="screen capture: auto (default) | ddagrab | gdigrab | "
                         "pattern (moving test picture, for link testing)")
    ap.add_argument("--no-udp", action="store_true",
                    help="send video on the TCP socket even when the phone offers UDP")
    ap.add_argument("--no-input", action="store_true", help="stream only, ignore remote input")
    ap.add_argument("--no-cursor", action="store_true", help="do not draw the mouse cursor")
    ap.add_argument("--audio", default="auto",
                    help="auto (default) | off | wasapi | a DirectShow device name")
    ap.add_argument("--list-audio", action="store_true",
                    help="show what the audio probe found and exit")
    ap.add_argument("--pad-map", default="gamepad_map.json")
    args = ap.parse_args()

    set_dpi_aware()
    raise_timer_resolution()

    ffmpeg = find_ffmpeg(args.ffmpeg or None)
    probe = AudioProbe(ffmpeg, args.audio).probe()
    capture = args.capture.lower()
    if capture == "auto":
        capture = probe_capture(ffmpeg)
    encoder = probe_encoder(ffmpeg, args.encoder)

    if args.list_audio:
        print("audio backend : %s" % probe.backend)
        print("detail        : %s" % probe.note)
        if probe.hint:
            print(probe.hint)
        sys.exit(0)

    if not ffmpeg:
        print("ERROR: ffmpeg not found. Put ffmpeg.exe in .\\bin\\ or install it on PATH.")
        print("       run-server.bat can download it for you.")
        sys.exit(2)

    mons = monitors()
    if args.region:
        try:
            region = tuple(int(v) for v in args.region.split(","))
            assert len(region) == 4
        except Exception:
            print("ERROR: --region must be x,y,w,h")
            sys.exit(2)
    else:
        idx = max(0, min(len(mons) - 1, args.monitor))
        region = mons[idx]

    pad_map_path = args.pad_map
    if not os.path.isabs(pad_map_path):
        pad_map_path = os.path.join(app_dir(), pad_map_path)

    cfg = {
        "ffmpeg": ffmpeg,
        "capture": capture,
        "encoder": encoder,
        "region": region,
        "no_input": args.no_input or not IS_WINDOWS,
        "no_udp": args.no_udp,
        "cursor": not args.no_cursor,
        "audio_probe": probe,
        "pad_map": load_pad_map(pad_map_path),
    }

    print("=" * 68)
    print(" VR CENTURY - desktop server")
    print("=" * 68)
    print(" ffmpeg    : %s" % ffmpeg)
    print(" capture   : %s" % capture)
    print(" encoder   : %s" % encoder)
    print(" monitors  : %s" % (mons,))
    print(" capturing : x=%d y=%d %dx%d" % region)
    print(" input     : %s" % ("disabled" if cfg["no_input"] else "enabled"))
    if probe.backend == "none":
        print(" AUDIO     : NOT AVAILABLE - the phone will get video only")
        print("             reason: %s" % probe.note)
        for line in probe.hint.splitlines():
            print("             %s" % line)
    else:
        print(" audio     : %s, %d Hz x%d ch" % (probe.backend, probe.rate, probe.channels))
        print("             %s" % probe.note)
    print(" video     : %s" % ("TCP only (--no-udp)" if args.no_udp
                               else "UDP + re-send on request (TCP if the phone cannot)"))
    print(" port      : %d" % args.port)
    print_network(list_nics(), local_ips())
    print("=" * 68)

    threading.Thread(target=discovery_thread, args=(args.port, socket.gethostname()),
                     daemon=True).start()

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", args.port))
    srv.listen(2)
    print("waiting for the phone... (Ctrl+C to stop)")

    try:
        while True:
            conn, addr = srv.accept()
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            # Keepalive so a phone that vanished (screen off, app killed) is
            # noticed instead of holding the single client slot forever.
            conn.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
            if IS_WINDOWS:
                try:
                    # first probe after 5 s idle, then every second: the Windows
                    # default is two hours.
                    conn.ioctl(socket.SIO_KEEPALIVE_VALS, (1, 5000, 1000))
                except (OSError, AttributeError):
                    pass
            print("[%s] connected" % addr[0])
            Session(conn, addr, cfg).run()      # one client at a time
            print("waiting for the phone...")
    except KeyboardInterrupt:
        print("\nbye")
    finally:
        srv.close()


if __name__ == "__main__":
    main()
