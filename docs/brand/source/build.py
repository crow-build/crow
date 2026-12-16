"""Draw the Crow profile and channel variants. Run with Python and librsvg."""
from pathlib import Path
from subprocess import run

ROOT = Path(__file__).resolve().parents[1]
# The top terminal forms the crown. The lower mandible and the eye
# remain open in one ink, including when the mark is reversed.
MARK = """<path fill-rule="evenodd" d="M47 21Q45 13 37 10C30 0 16-1 7 9A22 22 0 1 0 43 33L32 27A10 10 0 1 1 25 14L19 20L31 18L41 22L33 15ZM26 10a2.25 2.25 0 1 0 4.5 0a2.25 2.25 0 1 0-4.5 0Z"/>"""


def save(name, body, sizes=()):
    path = ROOT / f"{name}.svg"
    path.write_text(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 48 48">{body}</svg>\n')
    for size in sizes:
        run(["rsvg-convert", "-w", str(size), str(path), "-o", str(ROOT / f"{name}-{size}.png")], check=True)


for suffix, ink, light, fill in [
    ("", "#171815", "#FAF8F2", "#FF693F"),
    ("-rc", "#17499E", "#9BBCF7", "#92B7FF"),
    ("-preview", "#814700", "#FFC25C", "#FFC25C"),
]:
    sizes = () if suffix else (64, 512)
    save("crow" + suffix, f'<g fill="{ink}">{MARK}</g>', sizes)
    save("crow" + suffix + "-dark", f'<g fill="{light}">{MARK}</g>', sizes)
    icon = f'<rect fill="{fill}" width="48" height="48" rx="10"/><g fill="#171815" transform="translate(3 3) scale(.875)">{MARK}</g>'
    save("crow" + suffix + "-icon", icon, (32, 180) if suffix else (16, 32, 64, 180, 192, 512, 1024))
    save("favicon" + suffix, icon)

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
