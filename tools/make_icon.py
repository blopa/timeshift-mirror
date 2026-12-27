#!/usr/bin/env python3
"""Generates the launcher icon (res/mipmap-*) in Musclog's Scope Plated style.

A lime chamfered slab on an olive hard-offset plate, a "10s" sticker wordmark (white
fill, black outline, extruded plate) and a small "MIRROR" chip, over Scope's near-black
backdrop. Needs Pillow; run from anywhere:  python3 tools/make_icon.py

Output: res/mipmap-<density>/ic_launcher.png            legacy square icon (API < 26)
        res/mipmap-<density>/ic_launcher_foreground.png adaptive foreground (API 26+)
        res/mipmap-<density>/ic_launcher_background.png adaptive background (API 26+)
        res/mipmap-anydpi-v26/ic_launcher.xml
"""
import os
import random

from PIL import Image, ImageDraw, ImageFont

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
FONT = os.path.join(ROOT, "assets", "fonts", "Rubik-ExtraBoldItalic.ttf")
RES = os.path.join(ROOT, "res")

# Scope (dark) tones, from Musclog's theme.skin.js.
BASE = (10, 10, 10)
LIME = (200, 247, 54)
PLATE = (79, 101, 17)
INK = (10, 10, 10)
CHIP = (237, 241, 224)
WHITE = (255, 255, 255)

CANVAS = 1024
SS = 2                      # supersampling factor for anti-aliasing
SLAB = (244, 274, 516, 456, 54)   # x, y, w, h, chamfer
PLATE_OFFSET = 30
OUTLINE = 12
ART_CENTRE = (244 + (516 + PLATE_OFFSET) / 2, 274 + (456 + PLATE_OFFSET) / 2)

# Android density -> (legacy launcher px, adaptive layer px = 108 dp)
DENSITIES = {
    "mdpi": (48, 108),
    "hdpi": (72, 162),
    "xhdpi": (96, 216),
    "xxhdpi": (144, 324),
    "xxxhdpi": (192, 432),
}


def chamfered(x, y, w, h, c):
    return [(x + c, y), (x + w - c, y), (x + w, y + c), (x + w, y + h - c),
            (x + w - c, y + h), (x + c, y + h), (x, y + h - c), (x, y + c)]


def poly(draw, pts, fill, outline, width, dx=0, dy=0):
    p = [((x + dx) * SS, (y + dy) * SS) for x, y in pts]
    draw.polygon(p, fill=fill)
    draw.line(p + [p[0], p[1]], fill=outline, width=int(width * SS), joint="curve")


def sticker(draw, x, baseline, text, font, depth, stroke):
    """White text with a black outline and an olive extrusion down and to the right."""
    for i in range(depth, 0, -1):
        draw.text(((x + i) * SS, (baseline + i) * SS), text, font=font, anchor="ls",
                  fill=PLATE, stroke_width=stroke * SS, stroke_fill=PLATE)
    draw.text((x * SS, baseline * SS), text, font=font, anchor="ls",
              fill=INK, stroke_width=stroke * SS, stroke_fill=INK)
    draw.text((x * SS, baseline * SS), text, font=font, anchor="ls", fill=WHITE)


def fitted_font(text, width):
    ref = ImageFont.truetype(FONT, 200)
    return ImageFont.truetype(FONT, int(200 * width * SS / ref.getlength(text)))


def art():
    """The artwork on a transparent 1024-unit canvas, rendered at SS x."""
    img = Image.new("RGBA", (CANVAS * SS, CANVAS * SS), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    x, y, w, h, c = SLAB
    slab = chamfered(x, y, w, h, c)
    poly(d, slab, PLATE, INK, OUTLINE, PLATE_OFFSET, PLATE_OFFSET)
    poly(d, slab, LIME, INK, OUTLINE)

    centre = x + w / 2
    word = "10s"
    wf = fitted_font(word, 420)
    cap = wf.getbbox("1", anchor="ls")[1] * -1 / SS          # cap height in canvas units
    chip_h, gap = 76, 40
    top = y + (h - (cap + gap + chip_h)) / 2
    baseline = top + cap
    left = centre - wf.getlength(word) / SS / 2
    sticker(d, left, baseline, word, wf, depth=9, stroke=8)

    chip_text = "MIRROR"
    cf = fitted_font(chip_text, 300)
    cw = cf.getlength(chip_text) / SS
    chip = chamfered(centre - cw / 2 - 24, baseline + gap, cw + 48, chip_h, 12)
    poly(d, chip, PLATE, INK, 10, 12, 12)
    poly(d, chip, CHIP, INK, 10)
    ccap = cf.getbbox("M", anchor="ls")[1] * -1 / SS
    d.text((centre * SS, (baseline + gap + chip_h / 2 + ccap / 2) * SS), chip_text,
           font=cf, anchor="ms", fill=INK)
    return img


def backdrop():
    """Scope's near-black surface with a sparse scatter of faint lime line art."""
    img = Image.new("RGBA", (CANVAS * SS, CANVAS * SS), BASE + (255,))
    marks = Image.new("RGBA", img.size, (0, 0, 0, 0))      # drawn apart, then composited
    d = ImageDraw.Draw(marks)
    rnd = random.Random(7)
    cell = CANVAS / 5
    for r in range(5):
        for col in range(5):
            if rnd.random() < 0.35:
                continue
            x = (col + 0.2 + 0.6 * rnd.random()) * cell
            y = (r + 0.2 + 0.6 * rnd.random()) * cell
            kind = rnd.randrange(3)
            if kind == 0:   # zigzag
                pts = [((x + i * 22) * SS, (y + (0 if i % 2 == 0 else -22)) * SS) for i in range(6)]
                d.line(pts, fill=LIME + (60,), width=8 * SS, joint="curve")
            elif kind == 1:  # ring
                rad = 18
                d.ellipse([(x - rad) * SS, (y - rad) * SS, (x + rad) * SS, (y + rad) * SS],
                          outline=(154, 154, 154, 70), width=7 * SS)
            else:           # dots
                for i in range(3):
                    cx = x + i * 28
                    d.ellipse([(cx - 7) * SS, (y - 7) * SS, (cx + 7) * SS, (y + 7) * SS],
                              fill=(214, 250, 94, 70))
    img.alpha_composite(marks)
    return img


def place(layer, size, scale):
    """Scale the 1024 canvas by `scale` and crop `size` px around the art's centre."""
    full = round(size * scale)
    scaled = layer.resize((full, full), Image.LANCZOS)
    k = full / CANVAS
    left = round(ART_CENTRE[0] * k - size / 2)
    top = round(ART_CENTRE[1] * k - size / 2)
    return scaled.crop((left, top, left + size, top + size))   # out-of-range stays transparent


def main():
    artwork = art()
    pattern = backdrop()

    for name, (legacy, layer) in DENSITIES.items():
        folder = os.path.join(RES, "mipmap-" + name)
        os.makedirs(folder, exist_ok=True)

        # Adaptive layers: the art stays inside the 66 dp safe circle at scale 1.
        place(artwork, layer, 1.0).save(os.path.join(folder, "ic_launcher_foreground.png"))
        pattern.resize((layer, layer), Image.LANCZOS).convert("RGB") \
            .save(os.path.join(folder, "ic_launcher_background.png"))

        # Legacy square icon: rounded dark tile, art enlarged to fill it.
        tile = Image.new("RGBA", (legacy * SS, legacy * SS), (0, 0, 0, 0))
        mask = Image.new("L", tile.size, 0)
        ImageDraw.Draw(mask).rounded_rectangle([0, 0, tile.width - 1, tile.height - 1],
                                               radius=int(tile.width * 0.22), fill=255)
        tile.paste(pattern.resize(tile.size, Image.LANCZOS), (0, 0), mask)
        tile.alpha_composite(place(artwork, legacy * SS, 1.28))
        tile.resize((legacy, legacy), Image.LANCZOS).save(os.path.join(folder, "ic_launcher.png"))

    anydpi = os.path.join(RES, "mipmap-anydpi-v26")
    os.makedirs(anydpi, exist_ok=True)
    with open(os.path.join(anydpi, "ic_launcher.xml"), "w") as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n'
                '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
                '    <background android:drawable="@mipmap/ic_launcher_background"/>\n'
                '    <foreground android:drawable="@mipmap/ic_launcher_foreground"/>\n'
                '</adaptive-icon>\n')


if __name__ == "__main__":
    main()
