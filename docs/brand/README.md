# Crow brand

The mark is the founder's cartoon crow (chosen 2026-12-01), traced to vector as flat tone layers. [source/crow.png](source/crow.png) is the master drawing and [source/build.py](source/build.py) rebuilds every file below from it: change the drawing or the script, never the SVGs by hand.

| File | Use |
|---|---|
| [crow.svg](crow.svg) | The mark on light backgrounds. README, site header, hero and footer in light mode. |
| [crow-dark.svg](crow-dark.svg) | The same crow with a paper border, for dark backgrounds (a dark crow alone disappears there). |
| [favicon.svg](favicon.svg) | The crow in a light browser theme; with a thicker border in a dark one, so it survives 16 px. |
| [crow-icon.svg](crow-icon.svg) | The app icon: the crow on a lime rounded square. Org avatar, plugin icon, PWA. |
| `crow-preview*.svg`, `favicon-preview.svg` (amber) and `crow-rc*.svg`, `favicon-rc.svg` (blueprint blue) | The same marks recolored for the pre-release sites only (header, tab and API pages): amber on preview.crow.build (`main`), blue on rc.crow.build (release candidates), so nobody mistakes either for the released site. Never on crow.build, in the README or in apps. |
| `crow-icon-{16,32,64,180,192,512,1024}.png`, `crow-{64,512}.png`, `crow-dark-{64,512}.png`, `crow-{preview,rc}-icon-{32,180}.png` | Rendered by the build script with `rsvg-convert`. |

An app's launcher icon (adaptive: lime background, the crow inside the 66 dp safe zone) and its splash mark come from [source/android_icons.py](source/android_icons.py): `python3 docs/brand/source/android_icons.py apps/<app>/src/main/res`.

## Colors

| Role | Value |
|---|---|
| Ink | `#0B0B0C` |
| Paper | `#FAFAF7` |
| Lime (fill, and accent on dark) | `#C6F432` |
| Lime on paper (text, links, lines) | `#4D6A00` |
| Crow tones (outline, body, highlight, beak shine) | `#08070D`, `#1B1A25`, `#393747`, `#7A7890` |

Lime is an accent and never part of the crow itself; on paper it is a fill with ink on top and a 1 px ink border, never a thin line. Full rules: [docs/proposal/SITE.md](../proposal/SITE.md) §5.

## Words

- Name: **Crow**. The site is `https://crow.build`, the GitHub organization `crow-build`, the Maven group `build.crow`.
- Tagline: *Native Android apps, built precisely.*
- One line: *A Kotlin framework for native Android: a UI that updates only what changed, everything an app needs, and a fast loop on your phone.*
