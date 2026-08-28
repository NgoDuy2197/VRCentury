#!/usr/bin/env python3
"""
Draws the VR Century icon and writes every size the two builds need.

  android-app/app/src/main/res/mipmap-*/ic_launcher.png   (+ round, + foreground)
  pc-server/icon.ico

The mark is a pair of stereo lenses inside a headset shell - the same two-circle
motif the user sees through the phone - on the app's dark navy, in its accent blue.

Run:  .venv\\Scripts\\python tools\\make-icons.py
Needs Pillow.
"""

import os
import sys

try:
    from PIL import Image, ImageDraw
except ImportError:
    print("Pillow is required:  python -m pip install pillow")
    sys.exit(2)

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "android-app", "app", "src", "main", "res")
PC = os.path.join(ROOT, "pc-server")

BG_DARK = (11, 14, 20, 255)        # #0B0E14
BG_DEEP = (20, 26, 38, 255)        # #141A26
ACCENT = (78, 161, 255, 255)       # #4EA1FF
ACCENT_DIM = (35, 90, 150, 255)
GLOW = (120, 190, 255, 255)
STRAP = (38, 49, 74, 255)          # #26314A


def rounded_rect(draw, box, radius, fill):
    draw.rounded_rectangle(box, radius=radius, fill=fill)


def draw_mark(size, with_background=True, inset=0.0):
    """Renders the icon at the given pixel size. inset shrinks the mark itself."""
    ss = 4                                   # supersample for clean edges
    S = size * ss
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)

    if with_background:
        rounded_rect(d, (0, 0, S - 1, S - 1), radius=int(S * 0.22), fill=BG_DARK)
        # subtle inner panel so the mark does not float on a flat slab
        pad = S * 0.06
        rounded_rect(d, (pad, pad, S - pad, S - pad), radius=int(S * 0.18), fill=BG_DEEP)

    scale = 1.0 - inset
    cx, cy = S / 2, S / 2

    def px(v):
        return cx + (v - 0.5) * S * scale

    def py(v):
        return cy + (v - 0.5) * S * scale

    # headset shell
    shell = (px(0.13), py(0.30), px(0.87), py(0.70))
    rounded_rect(d, shell, radius=int(S * 0.11 * scale), fill=STRAP)

    # head strap stubs on both sides
    sw = S * 0.045 * scale
    d.rectangle((px(0.04), py(0.44), px(0.14), py(0.56)), fill=STRAP)
    d.rectangle((px(0.86), py(0.44), px(0.96), py(0.56)), fill=STRAP)

    # the two lenses: the whole point of the app
    lens_r = 0.135 * scale
    for ox in (0.335, 0.665):
        box = (px(ox - lens_r), py(0.5 - lens_r), px(ox + lens_r), py(0.5 + lens_r))
        d.ellipse(box, fill=ACCENT_DIM)
        inner = lens_r * 0.66
        d.ellipse((px(ox - inner), py(0.5 - inner), px(ox + inner), py(0.5 + inner)),
                  fill=ACCENT)
        spec = lens_r * 0.26
        d.ellipse((px(ox - spec - 0.035), py(0.5 - spec - 0.035),
                   px(ox + spec - 0.035), py(0.5 + spec - 0.035)), fill=GLOW)

    # nose notch between the lenses
    d.polygon([(px(0.5), py(0.60)), (px(0.465), py(0.71)), (px(0.535), py(0.71))],
              fill=BG_DEEP if with_background else (0, 0, 0, 0))

    # 360-degree arc above, hinting at the head tracking
    aw = int(S * 0.022 * scale)
    d.arc((px(0.20), py(0.12), px(0.80), py(0.46)), start=200, end=340,
          fill=ACCENT, width=aw)

    return img.resize((size, size), Image.LANCZOS)


def write_android():
    densities = {
        "mipmap-mdpi": 48,
        "mipmap-hdpi": 72,
        "mipmap-xhdpi": 96,
        "mipmap-xxhdpi": 144,
        "mipmap-xxxhdpi": 192,
    }
    for folder, size in densities.items():
        out = os.path.join(RES, folder)
        os.makedirs(out, exist_ok=True)
        draw_mark(size).save(os.path.join(out, "ic_launcher.png"))
        draw_mark(size).save(os.path.join(out, "ic_launcher_round.png"))
        # Adaptive-icon foreground: no background, mark inset so the system mask
        # can crop to any shape without clipping it.
        fg = int(size * 108 / 48) if size == 48 else int(size * 2.25)
        draw_mark(fg, with_background=False, inset=0.34).save(
            os.path.join(out, "ic_launcher_foreground.png"))
        print("  %s/ic_launcher.png (%dpx)" % (folder, size))

    anydpi = os.path.join(RES, "mipmap-anydpi-v26")
    os.makedirs(anydpi, exist_ok=True)
    xml = ('<?xml version="1.0" encoding="utf-8"?>\n'
           '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
           '    <background android:drawable="@color/ic_launcher_background" />\n'
           '    <foreground android:drawable="@mipmap/ic_launcher_foreground" />\n'
           '</adaptive-icon>\n')
    for name in ("ic_launcher.xml", "ic_launcher_round.xml"):
        with open(os.path.join(anydpi, name), "w", encoding="utf-8") as f:
            f.write(xml)

    values = os.path.join(RES, "values")
    os.makedirs(values, exist_ok=True)
    with open(os.path.join(values, "ic_launcher_background.xml"), "w", encoding="utf-8") as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n'
                '<resources>\n'
                '    <color name="ic_launcher_background">#0B0E14</color>\n'
                '</resources>\n')
    print("  mipmap-anydpi-v26 adaptive icon")


def write_ico():
    sizes = [16, 24, 32, 48, 64, 128, 256]
    images = [draw_mark(s) for s in sizes]
    path = os.path.join(PC, "icon.ico")
    images[-1].save(path, format="ICO", sizes=[(s, s) for s in sizes])
    print("  pc-server/icon.ico (%s)" % ", ".join(str(s) for s in sizes))
    draw_mark(256).save(os.path.join(PC, "icon.png"))


if __name__ == "__main__":
    print("Writing Android launcher icons:")
    write_android()
    print("Writing Windows icon:")
    write_ico()
    print("Done.")
