"""Rebuilds every Crow mark in docs/brand from source/crow.png.

The drawing is flat cartoon art, so it traces as a stack of tone layers: each layer is
"every pixel lighter than a threshold", cleaned up and traced with potrace, then painted
on top of the darker ones. Needs `potrace` and `rsvg-convert` (brew install potrace
librsvg) and Python with pillow, numpy and scipy. Run from anywhere:

    python3 docs/brand/source/build.py
"""

import re
import subprocess
from pathlib import Path

import numpy as np
from PIL import Image, ImageFilter
from scipy import ndimage

BRAND = Path(__file__).resolve().parent.parent
SOURCE = BRAND / "source" / "crow.png"

# (luminance threshold, fill, smallest kept area in px, cleanup radius); 0 = the silhouette.
LAYERS = [
    (0, "#08070D", 400, 3),  # outline
    (10, "#121119", 3000, 4),  # deep shade: lower beak, under the wing
    (21, "#1B1A25", 3000, 6),  # body
    (45, "#393747", 3000, 5),  # crest, wing and beak highlights
    (95, "#7A7890", 150, 3),  # beak shine
    (200, "#FAF8F8", 150, 2),  # eye
]
PAPER = "#FAFAF7"
LIME = "#C6F432"
BORDER = 40  # light border on dark backgrounds, in traced px (the crow is ~1300 wide)
BORDER_SMALL = 70  # thicker for the favicon, where a thin border vanishes
# The pre-release sites recolor the crow so a tab or header shows at a glance that it isn't the
# released site (the founder, 2026-12-03): amber on preview.crow.build (main), blueprint blue on
# rc.crow.build (release candidates). The eye stays white.
VARIANT_TONES = {
    "preview": {
        "#08070D": "#3A1E00",
        "#121119": "#5C3200",
        "#1B1A25": "#8A4B00",
        "#393747": "#D27A00",
        "#7A7890": "#FFC25C",
    },
    "rc": {
        "#08070D": "#0B1F4D",
        "#121119": "#123172",
        "#1B1A25": "#1A46A3",
        "#393747": "#3D74DB",
        "#7A7890": "#9BBCF7",
    },
}


def clean(mask, radius, min_area):
    size = 2 * radius + 1
    img = Image.fromarray(mask.astype(np.uint8) * 255)
    img = img.filter(ImageFilter.MaxFilter(size)).filter(ImageFilter.MinFilter(size))
    img = img.filter(ImageFilter.MinFilter(size)).filter(ImageFilter.MaxFilter(size))
    mask = np.asarray(img) > 127
    for holes in (False, True):  # drop specks, then fill pinholes
        target = ~mask if holes else mask
        labels, n = ndimage.label(target)
        sizes = ndimage.sum(target, labels, range(1, n + 1))
        small = np.isin(labels, [i + 1 for i, s in enumerate(sizes) if s < min_area])
        mask = (mask | small) if holes else (mask & ~small)
    return mask


def trace(mask, tmp):
    Image.fromarray(np.where(mask, 0, 255).astype(np.uint8)).convert("1").save(tmp)
    svg = subprocess.run(
        ["potrace", str(tmp), "-b", "svg", "--flat", "-t", "40", "-a", "1.1", "-O", "0.6", "-o", "-"],
        capture_output=True,
        text=True,
        check=True,
    ).stdout
    transform = re.search(r'<g transform="([^"]+)"', svg).group(1)
    return transform, " ".join(" ".join(re.findall(r' d="([^"]+)"', svg)).split())


def main():
    im = Image.open(SOURCE).convert("RGBA")
    im = im.resize((im.width * 2, im.height * 2), Image.LANCZOS)
    a = np.asarray(im).astype(float)
    lum = Image.fromarray((0.2126 * a[..., 0] + 0.7152 * a[..., 1] + 0.0722 * a[..., 2]).astype(np.uint8))
    lum = np.asarray(lum.filter(ImageFilter.MedianFilter(7)).filter(ImageFilter.GaussianBlur(1.5))).astype(float)
    alpha = np.asarray(Image.fromarray(a[..., 3].astype(np.uint8)).filter(ImageFilter.GaussianBlur(1.5))) > 128

    tmp = BRAND / "source" / ".layer.pbm"
    layers, silhouette = [], None
    for threshold, fill, min_area, radius in LAYERS:
        mask = clean(alpha if threshold == 0 else alpha & (lum > threshold), radius, min_area)
        if threshold == 0:
            silhouette = mask
        layers.append((fill, *trace(mask, tmp)))
    tmp.unlink()

    ys, xs = np.nonzero(silhouette)
    x0, y0, x1, y1 = xs.min(), ys.min(), xs.max() + 1, ys.max() + 1
    crow = "".join(f'<path fill="{f}" transform="{t}" d="{d}"/>' for f, t, d in layers)
    _, sil_t, sil_d = layers[0]

    def halo(width):
        # Stroke the silhouette: potrace units are 10x, and half a stroke lies outside.
        return (
            f'<path fill="{PAPER}" stroke="{PAPER}" stroke-width="{2 * width * 10}" '
            f'stroke-linejoin="round" transform="{sil_t}" d="{sil_d}"/>'
        )

    def box(pad, square=False):
        x, y, w, h = x0 - pad, y0 - pad, x1 - x0 + 2 * pad, y1 - y0 + 2 * pad
        if square:
            side = max(w, h)
            x, y, w, h = x - (side - w) / 2, y - (side - h) / 2, side, side
        return f"{x:g} {y:g} {w:g} {h:g}"

    def svg(view_box, body):
        return f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="{view_box}">{body}</svg>\n'

    # App icon: the crow on a lime rounded square, filling ~72% of it.
    side = max(x1 - x0, y1 - y0) / 0.72
    ix, iy = (x0 + x1 - side) / 2, (y0 + y1 - side) / 2

    def marks(prefix, favicon, art):
        return {
            f"{prefix}.svg": svg(box(0), art),
            f"{prefix}-dark.svg": svg(box(BORDER), halo(BORDER) + art),
            favicon: svg(
                box(BORDER_SMALL, square=True),
                "<style>.d{display:none}@media (prefers-color-scheme:dark){.l{display:none}.d{display:inline}}</style>"
                f'<g class="l">{art}</g><g class="d">{halo(BORDER_SMALL)}{art}</g>',
            ),
            f"{prefix}-icon.svg": svg(
                f"{ix:g} {iy:g} {side:g} {side:g}",
                f'<rect x="{ix:g}" y="{iy:g}" width="{side:g}" height="{side:g}" rx="{side * 0.226:g}" fill="{LIME}"/>{art}',
            ),
        }

    out = marks("crow", "favicon.svg", crow)
    for variant, tones in VARIANT_TONES.items():
        art = "".join(f'<path fill="{tones.get(f, f)}" transform="{t}" d="{d}"/>' for f, t, d in layers)
        out.update(marks(f"crow-{variant}", f"favicon-{variant}.svg", art))
    for name, text in out.items():
        (BRAND / name).write_text(text)

    renders = {
        "crow-icon.svg": [16, 32, 64, 180, 192, 512, 1024],
        "crow.svg": [64, 512],
        "crow-dark.svg": [64, 512],
        **{f"crow-{variant}-icon.svg": [32, 180] for variant in VARIANT_TONES},
    }
    for name, widths in renders.items():
        for w in widths:
            png = BRAND / f"{name.removesuffix('.svg')}-{w}.png"
            subprocess.run(["rsvg-convert", "-w", str(w), str(BRAND / name), "-o", str(png)], check=True)
    print("built", ", ".join(out), "and their PNGs")


if __name__ == "__main__":
    main()
