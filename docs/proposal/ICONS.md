# Design: icons and symbols

Status: **v2 built** (2026-11-23): vectors plus Material Symbols' variable fonts. Requested by the owner: "Material icons completely, a modified cute version as our own pack, and adopting other top icon packs; nothing sloppy." Gemini's review is pending (the agy CLI was blocked).

## Prior art and goals

| | Strength | Trade-offs for Crow |
|---|---|---|
| **Compose `material-icons-extended`** | Every Material Icon as an `ImageVector`, tree-shaken by R8 | Covers classic Material Icons rather than variable Material Symbols; five fixed styles without variable weight/fill/grade axes or symbol effects; large artifact size |
| **SF Symbols** (Apple) | Weights, scales, variable color, symbol effects (bounce, pulse, wiggle, replace), a coherent system | Apple-only and not licensable for Android |
| **Icon fonts / Lucide / Phosphor** | Big, consistent sets | Each with its own runtime and conventions |

## v1

- **Core (`crow-ui`):** `Icon(symbol, size, tint, style, effect, trigger, active, contentDescription)`, drawn by an `IconNode` in the draw phase. `VectorSymbol` holds layers of SVG path data (filled or stroked, with opacity), parsed once by a complete SVG path parser (all commands, arcs, compact numbers). `svgSymbol(svg)` imports SVG files from any set (path, circle, ellipse, rect, line, polyline, polygon; root attributes inherited, as Lucide, Tabler and Feather set them).
- **Live everything:** changing the symbol plays a replace transition (the old one shrinks out as the new springs in); changing the weight thickens or thins the line on a spring; tint follows the content color.
- **Symbol effects**, SF Symbols' idea: `Bounce`, `Wiggle`, `Spin` play once per `trigger` change; `Pulse` and `Breathe` loop while `active`.
- **Crow's soft style** (`SymbolStyle.Soft`) for any symbol of any set: every corner rounded and the line a little plumper, derived automatically, so the "cute pack" covers all 3,893 symbols and everything imported.
- **Material Symbols (`crow-symbols`):** all 3,893 symbols in Outlined, Rounded and Sharp, vendored as compressed path data (2.6 MB) and generated into one getter per symbol at build time (`Symbols.Rounded.Home`), so R8 keeps only what an app uses. Compiles in under a minute.
- **Used by Lens:** `TabItem`, `IconTile`, `MenuItem` and list chevrons take symbols; the tab bar bolds and bounces the selected symbol.

## v2: the variable fonts (2026-11-23)

- **Real axes.** Material Symbols' variable fonts (FILL 0–1, wght 100–700, GRAD −50–200, opsz 20–48) are in: every symbol carries its glyph next to its vector (`SymbolGlyph`), and `Icon` draws from the font when the app ships it, so `SymbolStyle(fill, weight, grade)` is real and animates on springs (a heart filling when liked, a selected tab filling, thin weights the vectors couldn't draw); optical size follows the icon's size. Axes are quantized so an animation reuses a bounded set of font instances. Without the font, the vector draws (no fill).
- **Fonts out of git, reproducibly.** `crow-symbols/fonts/*.ttf` (35 MB) are ignored; `fonts/SHA256SUMS` is committed and `:crow-symbols:downloadSymbolFonts` fetches them from Google's repository and checks them. `data/codepoints.txt` (one name → codepoint table for all styles) is committed and drives generation.
- **Apps ship only what they use.** `gradle/symbol-fonts.gradle.kts`, applied by an app, scans its sources and those of the project modules it depends on for `Symbols.Style.Name` references and packs subset fonts into its assets: a self-contained subsetter (no fontTools) that empties unused glyphs and their variations while keeping glyph IDs stable, drops the ligature table and glyph names, and recomputes checksums. The e1 demo: Rounded 14.9 MB → 182 KB for 28 symbols, Outlined and Sharp → about 140 KB for 6 each, all axes intact.
- Seen on the owner's phone (Android 13): glyphs from the subset fonts, the liked heart and the selected tab filled, Thin weight, the fill animating across six symbols. Fixed there: variation settings swap the paint's typeface, so resetting it per draw lost the axes.

Known: at the thinnest weights a faint seam can show inside some filled glyphs. Most of a subset's remaining size is per-glyph bookkeeping for all 6,653 slots (cmap, loca, gvar offsets, hmtx); renumbering glyphs would take a small subset to about 20 KB.

## Next

- Renumbered subsets (smaller), and the scan replaced by R8's output once Crow's Gradle plugin exists (exact, including symbols chosen at runtime by name).
- The 421 font-only symbols (no vector in the SDK) as glyph-only symbols.
- A build-time SVG importer (typed symbols from a folder of SVGs; runtime `svgSymbol` already works).
- More effects: variable color (layers lighting in sequence), appear and disappear, a fill sweep.

## Decisions after review (Gemini, 2026-11-23)

Binding:
1. **A bounded font-instance cache:** axes quantized coarsely (fill in 20ths, weight and grade in steps of 25, optical size snapped to 20, 24, 40, 48) and a 48-entry LRU of derived typefaces, so animations never create unbounded native font instances. ✅ done.
2. **An explicit vector/font contract:** `SymbolStyle.Soft`, stroke animations and multi-layer effects draw from vectors; fill, weight, grade and optical size from the font. ✅ Soft now draws from vectors.
3. **Scan compiled bytecode (ASM) instead of source text**, across the app and its dependencies (works for prebuilt AARs, aliased imports and debug builds), with `@KeepSymbols` for symbols chosen by name; a missing glyph warns loudly in debug instead of silently falling back. ASM bytecode scanning, `@KeepSymbols` and `symbolFonts { keep(...) }` are built; the draw-time debug warning awaits a core hook in `crow-ui`'s `IconNode`.
4. **Renumbered subsets** only behind CI validation (`ots-sanitize` and render diffs against `hb-subset` over every symbol and the axis corners).
5. **RTL auto-mirroring** for directional symbols (`autoMirrored`).
6. **Optical alignment with text** (an icon next to a label follows its weight and centers on its cap height).
7. Variable fonts from API 28 (vectors below).
