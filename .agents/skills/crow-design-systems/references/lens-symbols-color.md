# Crow Lens (`crow-lens`), Symbols (`crow-symbols`) & Color (`crow-color`) Reference

Packages: `crow.lens` (`:crow-lens`), `crow.ui` (glass & `Icon`), `crow.symbols.*` (`:crow-symbols`), `crow.color` (`:crow-color`, platform-free).

## Liquid Glass Engine (`crow.ui`) & Lens Design System (`crow.lens`)

### Core Zero-Wiring Glass Engine (`crow.ui`)
- **Zero-wiring:** No backdrop-capture source modifiers required; the renderer automatically samples what is beneath.
- `Modifier.glass(style = GlassStyle.Regular, shape = RoundedCornerShape(24.dp), id = null, tone = null)` and reactive `Modifier.glass(style = { ... }, shape = ..., id = null, tone = null)` (updates shader, blur, tint, rim, and shadow in place with zero remounting whenever theme/accent/material signals change).
  - Presets: `GlassStyle.Regular`, `GlassStyle.Clear`, `GlassStyle.Frosted`, `GlassStyle.Lens`.
  - Key fields: `blur`, `refractionHeight`, `refractionAmount`, `depth`, `dispersion`, `saturation`, `tint`, `rim`, `rimWidth`, `lightAngle`, `fresnel`, `shadow: GlassShadow?`, `fallback: Int`, `interactive: Boolean`, `continuousCorners: Boolean`.
  - API behavior: API 33+ = full AGSL SDF lens + refraction + blur; API 31–32 = blur + vibrancy + tint + rim; < API 31 or software/headless = `fallback` fill + rim.
- `GlassGroup(modifier, style = GlassStyle.Regular, spacing = 16.dp) { ... }` and reactive `GlassGroup(style = { ... }, modifier, spacing = 16.dp) { ... }` — merges glass members closer than `spacing` in a single pass with spring morphing via `id`.
- `GlassTone(initialLuminance = 0.5f)` — adaptive label luminance (`prefersDarkContent` switches dark > `0.6f`, light < `0.45f`); set `LocalSurfaceTone(0.1f) { ... }` to skip window sampling when surface luminance is known.
- `Modifier.scrollEdgeEffect(edge = ScrollEdge.Top, blur = 10.dp) { tintColor }` (`Top` | `Bottom`).

### Lens & Liquid Glass Design Rules (Mandatory)
- **Always floating, never bar backgrounds:** Top chrome (back + title, actions) and bottom chrome (`TabBar`) float as discrete Liquid Glass elements over scrolling content. Never put a full-width solid or blurred background slab behind a top bar.
- **Shape rule (1 element vs >1 elements):**
  - **Small single-element glass controls** (single icon button, compact `%` badge, FAB/orb): use **`CircleShape`**.
  - **Multi-element or wider glass containers** (`[← Back + Title]`, `[Logo + Title]`, labeled pills, grouped chrome): use **rounded corners** (`RoundedCornerShape(16.dp)`–`18.dp`), **not** `CircleShape` and **not** `999.dp` circle-ended capsules.
- **Never chain `.clip(...)` on a `.glass(...)` node:** The glass shader already masks its continuous squircle outline and draws its drop shadow + interactive press swell outside layout bounds; `.clip(...)` crops corners, shadow, and swell.
- **Always use reactive `style = { ... }` for dynamic glass:** Any `.glass(...)`, `.balloonGlass(...)`, or `GlassGroup(...)` that reads `Lens.colors.accent`, `Lens.colors.dark`, or preset signals MUST use the lambda overload so live theme/preset changes update in place.
- **`GlassGroup` shares one style:** Do not put an accent-tinted `LensGlass.prominent(...)` pill inside a `LensGlass.Control` `GlassGroup` expecting a different tint; keep independently tinted pills outside `GlassGroup`.

### Lens Design System (`crow.lens` — Restrained shadcn × Tactile Liquid Glass)
```kotlin
LensTheme(dark = systemDarkTheme().value, accent = LensColors.Blue, glass = LensGlassAppearance.Liquid) {
    // Lens.colors exposes restrained neutral zinc surfaces + crisp hairline borders
    // (background, surface, card, muted, mutedForeground, primary, secondary, destructive,
    // border, ring, accent, onAccent, label, secondaryLabel, groupedBackground, separator).
    // Lens.typography: 11 typographic roles (largeTitle, title1..3, headline, body, callout, subheadline, footnote, caption1..2)
    // Lens.glass.chrome / Lens.glass.control: the theme's floating glass, following the picked
    // LensGlassAppearance (Liquid | Frosted | Clear) and dark mode. Read them inside a
    // glass(style = { … }) lambda; every Lens bar, toolbar and glass button already does.
    // LensGlass: the fixed presets (Chrome, Control, Lens, Panel, PanelDark, prominent(color))
    // LensRadius: sm(8), md(12), lg(16), xl(22), xxl(28), concentric(outer, inset)
    // LensMotion: smooth(350ms), snappy(250ms b=0.15), bouncy(400ms b=0.3)
}
```
Note: `LensTheme` does **not** set `LocalIndication` (uses glass & spring feedback instead of Material ripples). For a bespoke brand system, build on the unstyled bases (`ButtonBase`, `SwitchBase`, …) with `style { }`.

| Category | Lens Components (`crow.lens`) |
|---|---|
| **Buttons** | `Button(variant = Default\|Secondary\|Destructive\|Outline\|Ghost\|Link\|Glass\|GlassProminent, size = Sm\|Md\|Lg\|IconSm\|Icon\|IconLg)` (round icon buttons: 36, 44, 52 dp). Shape rule: icon-only = circle; text (± icon) = rounded corners (12/18/22 dp), never semicircle ends; `ToolbarTitle`, `SegmentedControl` and `Badge` follow it too (bars like `TabBar` and fields like `SearchField` keep their capsules) |
| **Chrome & Nav** | `LensScaffold`, `NavigationBar`, `TabBar(items: List<TabItem>, selected, onSelect, modifier, action, navigationBarInsets = true)` (`TabItem(label, icon: Symbol)`; floats itself 16 dp from the sides and 10 dp above the navigation bar, so don't pad it), `Tabs` / `TabList` / `TabTrigger` / `TabContent`, `Toolbar`, `ToolbarButton`, `ToolbarTitle`, `Sheet` |
| **Content** | `Accordion` / `AccordionItem`, `Badge` (`Default\|Secondary\|Destructive\|Outline`), `Card`, `CardTitle`, `CardDescription`, `IconTile(symbol, tint)`, `ListGroup`, `ListRow`, `Skeleton`, `Empty(icon, title, description, actions = { … })` (shadcn's empty state; put the condition inside `actions`) |
| **Controls & Gestures** | `Switch`, `SegmentedControl`, `Checkbox`, `RadioGroup`, `RadioItem`, `Slider`, `RangeSlider`, `Stepper`, `ProgressBar`, `ActivityIndicator`, `PullToRefreshBox`, `SwipeToDismissRow` |
| **Fields** | `Input`, `TextArea`, `SearchField`, `ListTextField`, `OtpInput` *(all have `TextState` + `Signal<String>` overloads)* |
| **Overlays & Toasts** | `AlertDialog`, `Menu`/`MenuItem`/`MenuDivider`, `Popover`, `Balloon`, `Toaster`/`ToasterState` (`toast`, `success`, `error`, `promise`, `dismiss`, `dismissAll`) |

---

## Symbols & Icons (`crow.ui` + `crow-symbols`)

```kotlin
import crow.symbols.Symbols
import crow.symbols.rounded.Favorite

Icon(
    symbol = Symbols.Rounded.Favorite, // live prop (spring replace transition)
    size = 24.dp,
    tint = Lens.colors.accent,         // live prop; defaults to LocalContentColor
    style = if (liked) SymbolStyle.Filled else SymbolStyle.Regular, // weight/fill/grade spring-animated!
    effect = SymbolEffect.Bounce,      // one-shot: Bounce|Wiggle|Spin; continuous: Pulse|Breathe
    trigger = likeCount,               // replays one-shot effect on every post-mount change
    active = isPulsing,                // drives continuous effects
    contentDescription = "Favorite",   // null if decorative
)
```
- **3,893 Material Symbols × 3 styles:** `crow.symbols.rounded.*`, `crow.symbols.outlined.*`, `crow.symbols.sharp.*` (numeric names prefixed with `_`, e.g., `_10k`). Lazy getters allow R8 tree-shaking.
- **Custom SVGs/vectors:** `svgSymbol(svgString, name)` (parses `path`, `circle`, `ellipse`, `rect`, `line`, `polyline`, `polygon`) or `vectorSymbol(name, pathData)`.
- **`SymbolStyle` presets:** `Regular` (400), `Light` (300), `Medium` (500), `Bold` (700), `Filled` (`fill = 1f`), `Soft` (`weight = 450f, soft = true`).
- **Build-time variable font subsetting (shrinks ~15 MB fonts to ~100–200 KB):**
  1. Ensure variable fonts exist (`gradle :crow-symbols:downloadSymbolFonts`).
  2. In Android app `build.gradle.kts`: `apply(from = rootProject.file("gradle/symbol-fonts.gradle.kts"))`.
  3. Automatically runs `subset<Variant>SymbolFonts` (ASM scans bytecode for `Symbols.*` calls). For dynamic/reflective usage, keep glyphs with `@KeepSymbols(Symbols.Style.Rounded, "home", "star")` or `symbolFonts { keep("rounded", "home", "MusicNote") }`.

---

## Perceptual Color Engine (`crow.color`, platform-free)

```kotlin
// OKLab / OKLCH spaces & gamut-safe blending:
val oklch = 0xFF6750A4.toInt().toOklch()
val lighter = oklch.withLightness(0.75f).rotateHue(20f).toArgb()
val blended = blendOklab(startArgb, endArgb, 0.5f)
val ramp = ColorRamp(listOf(c1, c2, c3)).sample(0.35f)

// WCAG 2.x & APCA (WCAG 3) contrast + automatic lightness solver:
val ratio = ColorContrast.wcagRatio(fg, bg) // WCAG_AA = 4.5f, WCAG_AA_LARGE = 3.0f, WCAG_AAA = 7.0f
val apcaLc = ColorContrast.apcaContrast(textArgb, bgArgb)
val readableFg = ColorContrast.ensureContrast(fg, bg, minRatio = ColorContrast.WCAG_AA)
val onBg = ColorContrast.bestOnColor(bg)

// Design-system-agnostic dynamic palettes & color harmonies:
val palette = DynamicPalette.fromSeed(seedArgb, dark = isDark, style = PaletteStyle.Expressive) // Tonal|Vibrant|Expressive|Neutral|Monochrome
val tones = TonalPalette.fromArgb(seedArgb).tone(40) // 0..100
val triad = ColorHarmonies.triadic(seedArgb) // also complementary, analogous, splitComplementary, tetradic

// Artwork extraction (run off main thread on ARGB IntArray pixels):
val extracted = ImagePaletteExtractor.extract(pixels, width, height)
val artPalette = extracted.toDynamicPalette(dark = isDark) // swatches, dominant, vibrant, muted, seedColor
```
