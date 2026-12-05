#!/usr/bin/env python3
"""Draw the ZLink app icon (lab flasks) for iOS and Android.

Usage: python3 tools/make_app_icon.py [--preview out.png]
Writes:
  ios/ZedLink/Assets.xcassets/AppIcon.appiconset/AppIcon.png        1024, opaque
  android/app/src/main/res/drawable-*dpi/ic_launcher_foreground.png adaptive foreground
  android/app/src/main/res/mipmap-*dpi/ic_launcher.png              legacy full icon
The adaptive background is the vector gradient in drawable/ic_launcher_background.xml.
"""
import argparse
import math
from pathlib import Path

from PIL import Image, ImageChops, ImageDraw, ImageFilter

ROOT = Path(__file__).resolve().parent.parent
SS = 4  # supersampling
BG_TOP = (22, 27, 48)
BG_BOTTOM = (6, 8, 16)
GLASS = (236, 242, 255)
TEAL_TOP = (64, 240, 190)
TEAL_BOTTOM = (16, 150, 220)
VIOLET_TOP = (196, 120, 255)
VIOLET_BOTTOM = (110, 60, 230)


def lerp(a, b, t):
    return tuple(round(x + (y - x) * t) for x, y in zip(a, b))


def vgradient(size, top, bottom, y0=0, y1=None):
    w, h = size
    y1 = h if y1 is None else y1
    col = Image.new("RGB", (1, h))
    for y in range(h):
        t = min(1, max(0, (y - y0) / max(1, y1 - y0)))
        col.putpixel((0, y), lerp(top, bottom, t))
    return col.resize((w, h))


def rounded_poly(points, r, steps=12):
    """Polygon with corners rounded by quadratic arcs of radius r."""
    out = []
    n = len(points)
    for i in range(n):
        p0, p1, p2 = points[i - 1], points[i], points[(i + 1) % n]
        def toward(a, b, d):
            dx, dy = b[0] - a[0], b[1] - a[1]
            l = math.hypot(dx, dy)
            d = min(d, l / 2)
            return (a[0] + dx / l * d, a[1] + dy / l * d)
        a = toward(p1, p0, r)
        b = toward(p1, p2, r)
        for s in range(steps + 1):
            t = s / steps
            x = (1 - t) ** 2 * a[0] + 2 * (1 - t) * t * p1[0] + t * t * b[0]
            y = (1 - t) ** 2 * a[1] + 2 * (1 - t) * t * p1[1] + t * t * b[1]
            out.append((x, y))
    return out


def mask_of(size, draw_fn):
    m = Image.new("L", size, 0)
    draw_fn(ImageDraw.Draw(m))
    return m


def paste_fill(canvas, mask, fill):
    if isinstance(fill, tuple):
        fill = Image.new("RGB", canvas.size, fill)
    canvas.paste(fill, (0, 0), mask)


def erlenmeyer(cx, top, bottom, neck_w, base_w, neck_h):
    """Outline points of an Erlenmeyer flask (without lip)."""
    return [
        (cx - neck_w / 2, top),
        (cx + neck_w / 2, top),
        (cx + neck_w / 2, top + neck_h),
        (cx + base_w / 2, bottom),
        (cx - base_w / 2, bottom),
        (cx - neck_w / 2, top + neck_h),
    ]


def draw_symbol(size, scale, ox, oy):
    """Flasks on a transparent layer. Coordinates are in a 1024 design space."""
    S = lambda v: v * scale
    P = lambda x, y: (ox + x * scale, oy + y * scale)
    layer = Image.new("RGBA", size, (0, 0, 0, 0))
    stroke = S(26)

    # --- small round-bottom flask (back, right) ---
    rcx, rcy, rr = 690, 650, 150
    rneck_w, rneck_top = 88, 330
    def round_shape(d, grow=0):
        d.ellipse([*P(rcx - rr - grow, rcy - rr - grow), *P(rcx + rr + grow, rcy + rr + grow)], fill=255)
        d.rectangle([*P(rcx - rneck_w / 2 - grow, rneck_top - grow), *P(rcx + rneck_w / 2 + grow, rcy)], fill=255)
    outer = mask_of(size, lambda d: round_shape(d, 13))
    inner = mask_of(size, lambda d: round_shape(d, -13))
    liquid_r = ImageChops.multiply(inner, mask_of(size, lambda d: d.rectangle([*P(0, rcy - 25), *P(1024, 1024)], fill=255)))
    glass_r = ImageChops.subtract(outer, inner)

    # --- Erlenmeyer flask (front, left) ---
    ecx, etop, ebot = 430, 250, 830
    pts = erlenmeyer(ecx, etop, ebot, 132, 500, 190)
    def erl(d, grow=0):
        g = grow
        p = [(x, y) for x, y in pts]
        # grow by offsetting: approximate by scaling about centroid of body
        p = [
            (p[0][0] - g, p[0][1]), (p[1][0] + g, p[1][1]),
            (p[2][0] + g, p[2][1]), (p[3][0] + g * 1.25, p[3][1] + g),
            (p[4][0] - g * 1.25, p[4][1] + g), (p[5][0] - g, p[5][1]),
        ]
        d.polygon([P(*q) for q in rounded_poly(p, 46 + g)], fill=255)
    e_outer = mask_of(size, lambda d: erl(d, 13))
    e_inner = mask_of(size, lambda d: erl(d, -13))
    lip = mask_of(size, lambda d: d.rounded_rectangle([*P(ecx - 96, etop - 34), *P(ecx + 96, etop + 6)], radius=S(18), fill=255))
    rlip = mask_of(size, lambda d: d.rounded_rectangle([*P(rcx - 64, rneck_top - 30), *P(rcx + 64, rneck_top + 6)], radius=S(15), fill=255))
    e_glass = ImageChops.lighter(ImageChops.subtract(e_outer, e_inner), lip)
    liq_top = 560
    wave = mask_of(size, lambda d: d.polygon(
        [P(x, liq_top + 14 * math.sin(x / 1024 * math.tau * 2.2)) for x in range(0, 1025, 8)] + [P(1024, 1024), P(0, 1024)], fill=255))
    e_liquid = ImageChops.multiply(e_inner, wave)

    # knock the back flask out where the front flask sits (with a gap)
    gap = mask_of(size, lambda d: erl(d, 34))
    keep = ImageChops.invert(gap)
    glass_r = ImageChops.multiply(ImageChops.lighter(glass_r, rlip), keep)
    liquid_r = ImageChops.multiply(liquid_r, keep)

    # glows
    glow = Image.new("RGBA", size, (0, 0, 0, 0))
    glow.paste((60, 230, 200, 150), (0, 0), e_liquid)
    glow.paste((170, 100, 255, 120), (0, 0), liquid_r)
    glow = glow.filter(ImageFilter.GaussianBlur(S(60)))
    layer = Image.alpha_composite(layer, glow)

    def put(mask, rgb_img):
        rgba = rgb_img.convert("RGBA")
        rgba.putalpha(mask)
        nonlocal layer
        layer = Image.alpha_composite(layer, rgba)

    put(liquid_r, vgradient(size, VIOLET_TOP, VIOLET_BOTTOM, oy + S(rcy - 30), oy + S(rcy + rr)))
    put(glass_r, Image.new("RGB", size, GLASS))
    put(e_liquid, vgradient(size, TEAL_TOP, TEAL_BOTTOM, oy + S(liq_top), oy + S(ebot)))
    # highlight streak on the glass
    hl = mask_of(size, lambda d: d.line([P(ecx - 150, 760), P(ecx - 50, 520)], fill=150, width=round(S(18))))
    hl = ImageChops.multiply(hl, e_inner)
    put(hl, Image.new("RGB", size, (255, 255, 255)))
    put(e_glass, Image.new("RGB", size, GLASS))

    # bubbles
    bubbles = [(400, 700, 22), (470, 630, 14), (360, 610, 11), (455, 470, 16), (420, 370, 12),
               (470, 200, 18), (395, 120, 12), (700, 600, 13), (668, 420, 10), (712, 250, 14)]
    for bx, by, br in bubbles:
        inside_liquid = by > liq_top and abs(bx - ecx) < 200 or (bx > 600 and by > rcy - 25)
        m = mask_of(size, lambda d: d.ellipse([*P(bx - br, by - br), *P(bx + br, by + br)], fill=255))
        if inside_liquid:
            hole = mask_of(size, lambda d: d.ellipse([*P(bx - br + 6, by - br + 6), *P(bx + br - 6, by + br - 6)], fill=255))
            m = ImageChops.subtract(m, hole)
            put(m, Image.new("RGB", size, (235, 255, 250)))
        else:
            col = (120, 250, 210) if bx < 600 else (205, 160, 255)
            put(m, Image.new("RGB", size, col))
    return layer


def background(size):
    bg = vgradient(size, BG_TOP, BG_BOTTOM).convert("RGBA")
    w, h = size
    halo = Image.new("RGBA", size, (0, 0, 0, 0))
    ImageDraw.Draw(halo).ellipse([w * 0.18, h * 0.25, w * 0.82, h * 0.95], fill=(40, 90, 140, 90))
    return Image.alpha_composite(bg, halo.filter(ImageFilter.GaussianBlur(w * 0.12)))


def render_full(px):
    big = max(px, 256) * SS
    size = (big, big)
    img = Image.alpha_composite(background(size), draw_symbol(size, big / 1024, 0, big * 25 / 1024))
    return img.convert("RGB").resize((px, px), Image.LANCZOS)


def render_foreground(px):
    """Adaptive icon foreground: 108dp canvas, art inside the 66dp safe zone."""
    big = max(px, 432) * SS  # small sizes trip Pillow's rounded_rectangle
    size = (big, big)
    art = big * 72 / 108  # design square, flasks stay within ~66dp
    off = (big - art) / 2
    layer = draw_symbol(size, art / 1024, off, off + art * 25 / 1024)
    return layer.resize((px, px), Image.LANCZOS)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--preview")
    a = ap.parse_args()
    if a.preview:
        render_full(1024).save(a.preview)
        return
    render_full(1024).save(ROOT / "ios/ZedLink/Assets.xcassets/AppIcon.appiconset/AppIcon.png", optimize=True)
    res = ROOT / "android/app/src/main/res"
    for name, mult in [("mdpi", 1), ("hdpi", 1.5), ("xhdpi", 2), ("xxhdpi", 3), ("xxxhdpi", 4)]:
        d = res / f"drawable-{name}"
        d.mkdir(exist_ok=True)
        render_foreground(round(108 * mult)).save(d / "ic_launcher_foreground.png", optimize=True)
        icon = render_full(round(48 * mult))
        mask = Image.new("L", icon.size, 0)
        ImageDraw.Draw(mask).rounded_rectangle([0, 0, icon.width - 1, icon.height - 1], radius=icon.width * 0.22, fill=255)
        out = icon.convert("RGBA")
        out.putalpha(mask)
        out.save(res / f"mipmap-{name}/ic_launcher.png", optimize=True)


if __name__ == "__main__":
    main()
