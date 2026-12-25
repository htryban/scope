#!/usr/bin/env python3
"""Generates the app icons from docs/icon.png (the original artwork, corners transparent). Needs Pillow and numpy.

The artwork is used as it is. Only its outer rim is bent slightly, towards the corners, so that the gold border runs
along the launcher's own outline instead of being cut off by it.
"""
import math
from pathlib import Path

import numpy as np
from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
RES = ROOT / "app/src/main/res"
art = Image.open(ROOT / "docs/icon.png").convert("RGBA")
TURN = np.linspace(-math.pi, math.pi, 1441)  # directions from the centre


def squircle(steps=24):
    """The launcher mask of the phone this is made for (android:string/config_icon_mask), as points around (0, 0), -1..1."""
    curves = [
        ((41.8, 0), (47, 0), (53, 0), (58.2, 0)), ((58.2, 0), (72.1, 0), (77.6, 1.5), (83, 4.4)),
        ((83, 4.4), (88.4, 7.3), (92.7, 11.6), (95.6, 17)), ((95.6, 17), (98.5, 22.4), (100, 28), (100, 41.7)),
        ((100, 41.7), (100, 47), (100, 53), (100, 58.1)), ((100, 58.1), (100, 71.8), (98.5, 77.4), (95.6, 82.8)),
        ((95.6, 82.8), (92.7, 88.2), (88.4, 92.5), (83, 95.4)), ((83, 95.4), (77.6, 98.3), (72, 100), (58.3, 100)),
        ((58.3, 100), (53, 100), (47, 100), (41.8, 100)), ((41.8, 100), (28, 100), (22.5, 98.5), (17.1, 95.6)),
        ((17.1, 95.6), (11.7, 92.7), (7.4, 88.5), (4.4, 83.1)), ((4.4, 83.1), (1.5, 77.7), (0, 72), (0, 58.3)),
        ((0, 58.3), (0, 53), (0, 47), (0, 41.9)), ((0, 41.9), (0, 28.1), (1.5, 22.6), (4.4, 17.2)),
        ((4.4, 17.2), (7.3, 11.8), (11.6, 7.4), (17, 4.5)), ((17, 4.5), (22.4, 1.6), (28.1, 0), (41.8, 0)),
    ]
    out = []
    for a, b, c, d in curves:
        for i in range(steps):
            t, u = i / steps, 1 - i / steps
            out.append([(u**3 * a[k] + 3 * u * u * t * b[k] + 3 * u * t * t * c[k] + t**3 * d[k]) / 50 - 1 for k in (0, 1)])
    return np.array(out)


def mask_edge():
    p = squircle()
    a, r = np.arctan2(p[:, 1], p[:, 0]), np.hypot(p[:, 0], p[:, 1])
    o = np.argsort(a)
    return np.interp(TURN, a[o], r[o], period=2 * math.pi)


def art_edge():
    """Distance from the centre to the card's edge, for every direction, half the image's width being 1."""
    solid, half = np.asarray(art.getchannel("A")) > 250, art.width / 2
    k = np.arange(1.45, 0.8, -0.0005)
    out = []
    for a in TURN:
        x, y = ((k * f(a) + 1) * half for f in (math.cos, math.sin))
        inside = (x >= 0) & (y >= 0) & (x < art.width) & (y < art.height)
        hit = inside.copy()
        hit[inside] = solid[y[inside].astype(int), x[inside].astype(int)]
        out.append(k[hit.argmax()])
    ring = np.array(out)[:-1]
    ring = sum(np.roll(ring, i) for i in range(-3, 4)) / 7
    return np.append(ring, ring[0]) - 0.002


def full_bleed(size, visible):
    """size x size, the mask showing the middle `visible` pixels; the border's color goes on outside the outline."""
    s, half = size * 3, visible * 1.5
    y, x = (np.mgrid[0:s, 0:s] + 0.5 - s / 2) / half
    r, a = np.hypot(x, y), np.arctan2(y, x)
    mask, card = np.interp(a, TURN, mask_edge()), np.interp(a, TURN, art_edge())
    k = np.minimum(r / mask, 1)
    t = np.clip((k - 0.7) / 0.3, 0, 1)
    bend = 1 + (card / mask - 1) * t * t * (3 - 2 * t)
    from_centre = k * mask * bend
    u = np.clip((from_centre * np.cos(a) + 1) * art.width / 2 - 0.5, 0, art.width - 1.001)
    v = np.clip((from_centre * np.sin(a) + 1) * art.height / 2 - 0.5, 0, art.height - 1.001)
    px = np.asarray(art.convert("RGB"), float)
    i, j = u.astype(int), v.astype(int)
    fu, fv = (u - i)[..., None], (v - j)[..., None]
    out = (px[j, i] * (1 - fu) + px[j, i + 1] * fu) * (1 - fv) + (px[j + 1, i] * (1 - fu) + px[j + 1, i + 1] * fu) * fv
    return Image.fromarray(out.round().astype("uint8")).resize((size, size), Image.LANCZOS)


def monochrome(size, width):
    """The lettering and the lens in white, for themed icons: what is lighter than the card behind them."""
    w, h = art.size
    word = art.convert("RGB").crop((round(w * 0.06), round(h * 0.33), round(w * 0.94), round(h * 0.67)))
    alpha = word.getchannel("G").point(lambda v: max(0, min(255, (v - 48) * 4)))
    alpha = alpha.resize((width, round(width * word.height / word.width)), Image.LANCZOS)
    out = Image.new("RGBA", (size, size), (255, 255, 255, 0))
    full = Image.new("L", (size, size), 0)
    full.paste(alpha, ((size - alpha.width) // 2, (size - alpha.height) // 2))
    out.putalpha(full)
    return out


def save(img, name, **options):
    path = RES / name
    path.parent.mkdir(parents=True, exist_ok=True)
    img.save(path, **options)
    print(name, img.size, path.stat().st_size // 1024, "KB")


# Adaptive icon: 108dp layers at xxxhdpi (432 px), of which the launcher shows the middle 72dp (288 px)
save(full_bleed(432, 288), "drawable-xxxhdpi/ic_launcher_art.png", optimize=True)
save(monochrome(432, 250), "drawable-xxxhdpi/ic_launcher_mono.png", optimize=True)
# The same, larger, for the start screen
save(full_bleed(1080, 720), "drawable-nodpi/splash_art.webp", quality=92, method=6)
