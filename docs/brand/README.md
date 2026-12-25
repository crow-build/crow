# Crow identity

[The mark](crow.svg) is a perched crow in two blades. One runs from the bill over the crown to the wingtip, the other is the body, and the gap between them is the only interior line. The bill is as long as the head and continues the brow, which is what separates a crow from a songbird. The eye is a plain round hole. Keep the outline smooth: no feather spikes and no brow over the eye. Draw from the SVG master in [build.py](source/build.py). Run `python3 docs/brand/source/build.py` with librsvg installed to reproduce the vector family and PNG exports.

| Surface | Asset |
| --- | --- |
| Light paper or GitHub README | [Ink](crow.svg) or [wordmark](crow-wordmark.svg) |
| Dark canvas | [Paper](crow-dark.svg) or [reversed wordmark](crow-wordmark-dark.svg) |
| Tab or avatar | [Compact icon](crow-icon.svg), [favicon](favicon.svg) or `crow-icon-{16,32,64,180,192,512,1024}.png` |
| Release candidate or development docs | Blue `-rc` or amber `-preview` variants plus a visible channel label |

Allow at least the height of the eye around the mark. At 32 px and below use the favicon cut, which enlarges the bird, the eye and the gap. Keep the cutouts transparent. Keep the sun and the illustrated bird out of small icons. The [flight print](../../site/public/flight.svg) belongs on wide canvases and social previews.

The wordmark is Geist at weight 640, outlined for portability. Live navigation sets Crow in Geist with close spacing. Set headings in Geist at 620 weight, long text at normal weight and commands in Geist Mono. The site uses an 8 px spacing rhythm, 1 px rules and a wide outer margin. Copy actions and small utilities can use tighter steps.

| Role | Value |
| --- | --- |
| Ink, dark canvas | `#171815` |
| Paper, reversed text | `#FAF8F2` |
| Sun and decorative registration marks | `#FF6036` |
| Links on paper | `#A93312` |
| Links on ink | `#FF855F` |

The saturated orange is for large shapes and ink-backed labels. Keep paragraph links underlined. Test token combinations with `npm run check:contrast` in `site/`. Motion is brief, responds to a change in state or explains an interaction, and settles immediately under reduced motion. See [the site guide](../../site/README.md) for generation and verification.

The native launcher exporter remains available for apps that opt in. Site builds never edit app resources.
