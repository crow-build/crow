"""Draw the Crow profile and channel variants. Run with Python and librsvg."""
from pathlib import Path
from subprocess import run

ROOT = Path(__file__).resolve().parents[1]
# Draw on a 100-unit square. Swept nape feathers lead into the C.
# The pupil is an island of ink inside the brow cutout.
def profile(contour):
    return f'<path fill-rule="evenodd" transform="scale(.48)" d="{contour}"/>'


MARK = profile(
    "M24 10C41 2 64 0 74 15C88 19 97 27 99 39C87 34 75 35 66 42C58 31 39 34 33 48C27 63 40 78 55 78C64 78 72 74 79 67L88 77C66 105 22 101 14 67Q12 75 15 83C5 72 4 56 16 41Q6 46 1 58C1 42 11 29 23 22Q14 21 6 27Q16 12 36 12Q30 10 24 10Z"
    "M41 14C52 13 60 19 69 21C64 30 52 31 50 20Q48 17 41 14ZM57 19C56 26 62 26 64 21.7Z"
    "M65 30Q72 25 75 25C80 25 87 29 91 32Q78 28 65 30Z"
)
# Keep two broad feather tips and open the eye for small tab icons.
COMPACT = profile(
    "M9 27C18 11 31 4 47 4Q64 4 74 16Q95 22 99 40Q79 34 66 44C55 29 31 38 31 56C31 77 57 88 78 66L89 77C56 117 0 88 9 49L1 57Q3 34 28 22Z"
    "M41 14Q51 12 69 21Q57 37 49 20ZM65 32Q76 20 91 34Q78 30 65 32Z"
)


def save(name, body, sizes=(), compact=None):
    path = ROOT / f"{name}.svg"
    path.write_text(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 48 48">{body}</svg>\n')
    for size in sizes:
        artwork = path.read_text()
        if compact and size <= 32:
            artwork = artwork.replace(MARK, compact)
        run(["rsvg-convert", "-w", str(size), "-o", str(ROOT / f"{name}-{size}.png")],
            input=artwork, text=True, check=True)


for suffix, ink, light, fill in [
    ("", "#171815", "#FAF8F2", "#FF693F"),
    ("-rc", "#17499E", "#9BBCF7", "#92B7FF"),
    ("-preview", "#814700", "#FFC25C", "#FFC25C"),
]:
    sizes = () if suffix else (64, 512)
    save("crow" + suffix, f'<g fill="{ink}">{MARK}</g>', sizes)
    save("crow" + suffix + "-dark", f'<g fill="{light}">{MARK}</g>', sizes)
    icon = f'<rect fill="{fill}" width="48" height="48" rx="10"/><g fill="#171815" transform="translate(3 3) scale(.875)">{MARK}</g>'
    save("crow" + suffix + "-icon", icon, (32, 180) if suffix else (16, 32, 64, 180, 192, 512, 1024), compact=COMPACT)
    save("favicon" + suffix, icon.replace(MARK, COMPACT))

# Custom outlines keep the lockup independent of font availability.
LETTERS = """<path d="M82 16a12 12 0 1 0 0 16" stroke-width="6.6" stroke="currentColor" fill="none"/>
<path d="M88 17h6v3q3-4 8-3v6q-8-1-8 7v9h-6Z"/>
<path fill-rule="evenodd" d="M114 16a12 12 0 1 0 .01 0Zm0 5.5a5.9 6.5 0 1 0 .01 0Z"/>
<path d="M125 17h6.6l3.8 14 4-14h5.6l4 14 3.8-14h6.6L152 39h-5.8l-4-13-4 13h-5.8Z"/>"""
for suffix, color in [("", "#171815"), ("-dark", "#FAF8F2")]:
    (ROOT / f"crow-wordmark{suffix}.svg").write_text(
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 161 48" color="{color}" fill="currentColor">'
        f'<title>Crow</title>{MARK}{LETTERS}</svg>\n'
    )
