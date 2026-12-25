"""Draw the Crow profile and channel variants. Run with Python and librsvg."""
from pathlib import Path
from subprocess import run

ROOT = Path(__file__).resolve().parents[1]
# Drawn on a 100-unit square: one stroke from bill to crown to wingtip, then a second blade for
# the body. The gap between them is the only interior line. The eye is a hole, never a white dot.
def profile(contour, place="translate(1 .54) scale(.46)"):
    return f'<path fill-rule="evenodd" transform="{place}" d="{contour}"/>'


MARK = profile(
    "M100 34C94 26 87 21 78.5 17.5C70 14 66 6.5 53 6.5C23 6.5 37 46 0 88"
    "C30 78 49 62 54 41C57 61 42 82 17 97C53 92 75 75 75 53C75 47 74 43 72 38.5C83 38 92 36.5 100 34Z"
    "M60.2 22.5a3.3 3.3 0 1 0 6.6 0a3.3 3.3 0 1 0-6.6 0Z"
)
# At 32 px and below: a larger bird with a larger eye and a wider gap, so both stay visible.
COMPACT = profile(
    "M100 35C94 26 87 20 79 16.5C71 13 66 5 53 5C21 5 35 45 0 85"
    "C27 77 46 62 51 43C55 63 43 83 19 98C56 94 78 77 78 54C78 48 77 45 75 41C85 40 93 38 100 35Z"
    "M55.7 23.5a5.8 5.8 0 1 0 11.6 0a5.8 5.8 0 1 0-11.6 0Z",
    place="translate(-4 -4.8) scale(.56)",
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
    icon = f'<rect fill="{fill}" width="48" height="48" rx="10"/><g fill="#171815" transform="translate(6.5 6.5) scale(.73)">{MARK}</g>'
    save("crow" + suffix + "-icon", icon, (32, 180) if suffix else (16, 32, 64, 180, 192, 512, 1024), compact=COMPACT)
    save("favicon" + suffix, icon.replace(MARK, COMPACT))

# "Crow" in Geist at weight 640, tracked -22, outlined so the lockup needs no font (1000 units/em).
LETTERS = (
    '<path transform="translate(54.5 36.8) scale(.036)" d="'
    'M373 16Q276 16 202 -28Q127 -73 85 -155Q43 -238 43 -354Q43 -468 84 -551Q125 -635 199 '
    '-680Q274 -726 375 -726Q512 -726 588 -658Q664 -590 687 -467L542 -460Q529 -529 488 '
    '-568Q446 -607 375 -607Q316 -607 274 -576Q231 -545 209 -488Q186 -431 186 -354Q186 -276 '
    '209 -220Q232 -163 275 -133Q317 -103 374 -103Q450 -103 492 -145Q534 -188 545 -262L690 '
    '-255Q676 -171 636 -110Q596 -49 530 -17Q464 16 373 16Z M765 0L765 -535L894 -535L899 '
    '-384L888 -386Q901 -465 934 -500Q967 -535 1025 -535L1074 -535L1074 -419L1025 -419Q983 '
    '-419 956 -408Q929 -396 916 -371Q902 -346 902 -305L902 0Z M1355 12Q1275 12 1215 -22Q1155 '
    '-57 1122 -120Q1089 -183 1089 -267Q1089 -352 1122 -415Q1155 -477 1215 -512Q1275 -547 1355 '
    '-547Q1435 -547 1495 -512Q1555 -477 1588 -415Q1621 -352 1621 -267Q1621 -183 1588 '
    '-120Q1555 -57 1495 -22Q1435 12 1355 12ZM1355 -96Q1415 -96 1447 -141Q1480 -186 1480 '
    '-267Q1480 -348 1447 -393Q1415 -438 1355 -438Q1296 -438 1263 -393Q1230 -348 1230 '
    '-267Q1230 -186 1263 -141Q1296 -96 1355 -96Z M1790 0L1630 -535L1769 -535L1868 -156L1972 '
    '-535L2088 -535L2192 -156L2292 -535L2431 -535L2271 0L2133 0L2030 -349L1927 0Z '
    '"/>'
)
for suffix, color in [("", "#171815"), ("-dark", "#FAF8F2")]:
    (ROOT / f"crow-wordmark{suffix}.svg").write_text(
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 143 48" fill="{color}">'
        f'<title>Crow</title>{MARK}{LETTERS}</svg>\n'
    )
