"""Writes an Android app's launcher icon and splash mark from the built brand SVGs.

The launcher icon is adaptive: an ember background color and the crow as the foreground, sized
to stay inside the 66 dp safe zone that every launcher mask keeps. The splash mark is the
light crow (the splash window is dark), padded so the platform's circular mask doesn't
clip it. Run `build.py` first if the drawing changed, then for each app:

    python3 docs/brand/source/android_icons.py apps/showcase/src/main/res
"""

import re
import subprocess
import sys
from pathlib import Path

BRAND = Path(__file__).resolve().parent.parent
EMBER = "#FF693F"
# Adaptive icons are 108 dp; launchers show at least the centered 66 dp circle. The crow's
# wingtip is its farthest point from the center: 51% of the canvas keeps it inside that circle.
FOREGROUND_FILL = 0.51
# The splash window shows the middle two thirds of its icon, as a circle: 55% keeps the crow inside.
SPLASH_FILL = 0.55
DENSITIES = {"mdpi": 1, "hdpi": 1.5, "xhdpi": 2, "xxhdpi": 3, "xxxhdpi": 4}


def padded(svg_name, fill, background=None, round_corners=None):
    """The brand SVG `svg_name` centered on a square canvas it fills to `fill`."""
    text = (BRAND / svg_name).read_text()
    x, y, w, h = map(float, re.search(r'viewBox="([^"]+)"', text).group(1).split())
    body = text[text.index(">") + 1 : text.rindex("</svg>")]
    side = max(w, h) / fill
    sx, sy = x + w / 2 - side / 2, y + h / 2 - side / 2
    under = ""
    if background == "circle":
        under = f'<circle cx="{sx + side / 2:g}" cy="{sy + side / 2:g}" r="{side / 2:g}" fill="{EMBER}"/>'
    elif background == "square":
        under = (
            f'<rect x="{sx:g}" y="{sy:g}" width="{side:g}" height="{side:g}" '
            f'rx="{side * (round_corners or 0):g}" fill="{EMBER}"/>'
        )
    return f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="{sx:g} {sy:g} {side:g} {side:g}">{under}{body}</svg>'


def render(svg_text, size, out):
    out.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(["rsvg-convert", "-w", str(size), "-h", str(size), "-o", str(out)], input=svg_text.encode(), check=True)


def main(res):
    res = Path(res)
    foreground = padded("crow.svg", FOREGROUND_FILL)
    # Legacy icons (pre-adaptive launchers): the brand's ember square and an ember circle.
    legacy_square = padded("crow.svg", 0.73, background="square", round_corners=0.226)
    legacy_round = padded("crow.svg", 0.64, background="circle")
    for name, scale in DENSITIES.items():
        render(foreground, round(108 * scale), res / f"mipmap-{name}" / "ic_launcher_foreground.png")
        render(legacy_square, round(48 * scale), res / f"mipmap-{name}" / "ic_launcher.png")
        render(legacy_round, round(48 * scale), res / f"mipmap-{name}" / "ic_launcher_round.png")
    adaptive = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
        '    <background android:drawable="@color/ic_launcher_background" />\n'
        '    <foreground android:drawable="@mipmap/ic_launcher_foreground" />\n'
        "</adaptive-icon>\n"
    )
    for name in ("ic_launcher.xml", "ic_launcher_round.xml"):
        (res / "mipmap-anydpi-v26").mkdir(parents=True, exist_ok=True)
        (res / "mipmap-anydpi-v26" / name).write_text(adaptive)
    (res / "values").mkdir(parents=True, exist_ok=True)
    (res / "values" / "ic_launcher_background.xml").write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n<resources>\n'
        f'    <color name="ic_launcher_background">{EMBER}</color>\n</resources>\n'
    )
    render(padded("crow-dark.svg", SPLASH_FILL), 432, res / "drawable-nodpi" / "crow_mark.png")
    print(f"wrote the launcher icon and splash mark into {res}")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("usage: android_icons.py <app res directory>")
    main(sys.argv[1])
