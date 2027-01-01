# Crow Lens (`crow-lens`), Symbols (`crow-symbols`) & Color (`crow-color`) Reference

Packages: `crow.lens` (`:crow-lens`), `crow.ui` (glass & `Icon`), `crow.symbols.*` (`:crow-symbols`), `crow.color` (`:crow-color`, platform-free).

## Liquid Glass Engine (`crow.ui`) & Lens Design System (`crow.lens`)

### Core Zero-Wiring Glass Engine (`crow.ui`)
- **Zero-wiring:** No backdrop-capture source modifiers required; the renderer automatically samples what is beneath.
- `Modifier.glass(style = GlassStyle.Regular, shape = RoundedCornerShape(24.dp), id = null, tone = null)` and reactive `Modifier.glass(style = { ... }, shape = ..., id = null, tone = null)` (updates shader, blur, tint, rim, and shadow in place with zero remounting whenever theme/accent/material signals change).
  - Presets: `GlassStyle.Regular`, `GlassStyle.Clear`, `GlassStyle.Frosted`, `GlassStyle.Lens`.
  - Key fields: `blur`, `refractionHeight`, `refractionAmount`, `depth`, `dispersion`, `saturation`, `lift` (brightens dark parts beneath, for dark glass), `tint`, `rim`, `rimWidth`, `lightAngle`, `fresnel`, `shadow: GlassShadow?`, `fallback: Int`, `interactive: Boolean`, `continuousCorners: Boolean`.
  - API behavior: API 33+ = full AGSL SDF lens + refraction + blur; API 31–32 = blur + vibrancy + tint + rim; < API 31 or software/headless = `fallback` fill + rim.
- `GlassGroup(modifier, style = GlassStyle.Regular, spacing = 16.dp) { ... }` and reactive `GlassGroup(style = { ... }, modifier, spacing = 16.dp) { ... }` — merges glass members closer than `spacing` in a single pass with spring morphing via `id`.
- `GlassTone(initialLuminance = 0.5f)` — adaptive label luminance (`prefersDarkContent` switches dark > `0.6f`, light < `0.45f`); set `LocalSurfaceTone(0.1f) { ... }` to skip window sampling when surface luminance is known.
- `Modifier.scrollEdgeEffect(edge = ScrollEdge.Top, blur = 10.dp) { Lens.colors.groupedBackground }` (`Top` | `Bottom`); the trailing color lambda is required (the color content dissolves into, read live).

### Lens & Liquid Glass Design Rules (Mandatory)
- **Always floating, never bar backgrounds:** Top chrome (back + title, actions) and bottom chrome (`TabBar`) float as discrete Liquid Glass elements over scrolling content. Never put a full-width solid or blurred background slab behind a top bar.
- **Shape rule (1 element vs >1 elements):**
  - **Small single-element glass controls** (single icon button, compact `%` badge, FAB/orb): use **`CircleShape`**.
  - **Multi-element or wider glass containers** (`[← Back + Title]`, `[Logo + Title]`, labeled pills, grouped chrome): use **rounded corners** from `LensRadius` (about a third of the height: 32 dp → `sm`, 44 dp → `md`, 52 dp → `lg`), **not** `CircleShape` and **not** circle-ended capsules.
  - **Bars, fields, tracks, switches, grabbers:** `LensShape.Capsule`. Never a literal radius or `999.dp`: `LensShapeStandardTest` fails on one.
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
    // LensRadius: xs(8), sm(11), md(16), lg(22), xl(28), xxl(34), sheet(38), concentric(outer, inset)
    // LensShape.Capsule: fully round ends, only for bars, fields, tracks
    // LensMotion: smooth(350ms), snappy(250ms b=0.15), bouncy(400ms b=0.3)
}
```
Note: `LensTheme` does **not** set `LocalIndication` (uses glass & spring feedback instead of Material ripples). For a bespoke brand system, build on the unstyled bases (`ButtonBase`, `SwitchBase`, …) with `style { }`.

| Category | Lens Components (`crow.lens`) |
|---|---|
| **Buttons** | `Button(variant = Default\|Secondary\|Destructive\|Outline\|Ghost\|Link\|Glass\|GlassProminent, size = Sm\|Md\|Lg\|IconSm\|Icon\|IconLg)` (round icon buttons: 36, 44, 52 dp). Shape rule: icon-only = circle; text (± icon) = rounded corners (11/16/22 dp, `LensRadius.sm/md/lg`), never semicircle ends; `ToolbarTitle`, `SegmentedControl` and `Badge` follow it too (bars like `TabBar` and fields like `SearchField` keep their capsules) |
| **Chrome & Nav** | `LensScaffold`, `NavigationBar`, `TabBar(items: List<TabItem>, selected, onSelect, modifier, action, navigationBarInsets = true)` (`TabItem(label, icon: Symbol)`; floats itself 16 dp from the sides and 10 dp above the navigation bar, so don't pad it), `Tabs` / `TabList` / `TabTrigger` / `TabContent`, `Toolbar`, `ToolbarButton`, `ToolbarTitle`, `Sheet` |
| **Content** | `Accordion` / `AccordionItem`, `Badge` (`Default\|Secondary\|Destructive\|Outline`), `Card`, `CardTitle`, `CardDescription`, `IconTile(icon, color)`, `ListGroup`, `ListRow`, `Skeleton`, `Empty(icon, title, description, actions = { … })` (shadcn's empty state; put the condition inside `actions`) |
| **Controls & Gestures** | `Switch`, `SegmentedControl`, `Checkbox`, `RadioGroup`, `RadioItem`, `Slider`, `RangeSlider`, `Stepper`, `ProgressBar`, `ActivityIndicator`, `PullToRefreshBox`, `SwipeToDismissRow` |
| **Fields** | `Input`, `TextArea`, `SearchField`, `ListTextField`, `OtpInput` *(all have `TextState` + `Signal<String>` overloads)* |
| **Overlays & Toasts** | `AlertDialog`, `Menu`/`MenuItem`/`MenuDivider`, `Popover`, `Balloon`, `Toaster`/`ToasterState` (`toast`, `success`, `error`, `promise`, `dismiss`, `dismissAll`) |

- **Keyboard roving focus & typeahead:** `Tabs`/`TabList`, `SegmentedControl`, and `RadioGroup`/`RadioItem` collapse to one Tab stop with automatic selection-follows-focus, RTL horizontal mirroring, and typeahead; `TabBar` and `Menu` move focus with arrows/typeahead without auto-activating (`Enter`/`Space` activates; keyboard-opened `Menu` focuses its first enabled item and restores trigger focus on Escape); `Toolbar`/`ToolbarButton` collapses to one Tab stop remembering the last focused button (no typeahead).

Exact signatures (generated from `crow-lens/src`; `validate_skills.py` fails when they drift, `--fix-lens-signatures` rewrites them). Every parameter after the required ones has a default; the `@Once` marks are left out.

<!-- lens-signatures:start -->
```kotlin
fun Accordion(modifier: Modifier = Modifier, single: Boolean = false, content: @Ui () -> Unit)
fun AccordionItem(title: String, modifier: Modifier = Modifier, state: DisclosureState = DisclosureState(), divider: Boolean = true, interaction: Interaction = Interaction(), content: @Ui () -> Unit)
fun Button(onClick: () -> Unit, modifier: Modifier = Modifier, variant: ButtonVariant = ButtonVariant.Default, size: ButtonSize = ButtonSize.Md, enabled: Boolean = true, interaction: Interaction = Interaction(), content: @Ui () -> Unit)
fun TabBar(items: List<TabItem>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier, action: (@Ui () -> Unit)? = null, navigationBarInsets: Boolean = true, minimizeOnScroll: Boolean = false)
fun Toolbar(modifier: Modifier = Modifier, content: @Ui () -> Unit)
fun ToolbarButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, interaction: Interaction = Interaction(), content: @Ui () -> Unit)
fun ToolbarTitle(text: String, modifier: Modifier = Modifier)
fun ListGroup(modifier: Modifier = Modifier, header: String? = null, footer: String? = null, content: @Ui () -> Unit)
fun ListRow(title: String, modifier: Modifier = Modifier, subtitle: String? = null, onClick: (() -> Unit)? = null, leading: (@Ui () -> Unit)? = null, trailing: (@Ui () -> Unit)? = null, divider: Boolean = true)
fun SwitchRow(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier, subtitle: String? = null, enabled: Boolean = true, leading: (@Ui () -> Unit)? = null, divider: Boolean = true, interaction: Interaction = Interaction())
fun SelectRow(title: String, items: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier, subtitle: String? = null, enabled: Boolean = true, leading: (@Ui () -> Unit)? = null, divider: Boolean = true, interaction: Interaction = Interaction())
fun IconTile(icon: Symbol, color: Int)
fun Card(modifier: Modifier = Modifier, content: @Ui () -> Unit)
fun CardTitle(text: String)
fun CardDescription(text: String)
fun Badge(text: String, variant: BadgeVariant = BadgeVariant.Default, modifier: Modifier = Modifier)
fun Switch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, tint: Int? = null, interaction: Interaction = Interaction())
fun SegmentedControl(items: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier)
fun Slider(value: Float, onValueChange: (Float) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, valueRange: ClosedFloatingPointRange<Float> = 0f..1f, steps: Int = 0, onValueChangeFinished: (() -> Unit)? = null, interaction: Interaction = Interaction(), leading: (@Ui () -> Unit)? = null, trailing: (@Ui () -> Unit)? = null)
fun RangeSlider(value: ClosedFloatingPointRange<Float>, onValueChange: (ClosedFloatingPointRange<Float>) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, valueRange: ClosedFloatingPointRange<Float> = 0f..1f, steps: Int = 0, onValueChangeFinished: (() -> Unit)? = null, startInteraction: Interaction = Interaction(), endInteraction: Interaction = Interaction(), leading: (@Ui () -> Unit)? = null, trailing: (@Ui () -> Unit)? = null, startContentDescription: String? = "Range start", endContentDescription: String? = "Range end")
fun Stepper(value: Int, onValueChange: (Int) -> Unit, range: IntRange = 0..100, step: Int = 1, modifier: Modifier = Modifier, enabled: Boolean = true, interaction: Interaction = Interaction())
fun ProgressBar(progress: () -> Float, modifier: Modifier = Modifier, color: Int = Unspecified, trackColor: Int = Unspecified)
fun ProgressBar(modifier: Modifier = Modifier, color: Int = Unspecified, trackColor: Int = Unspecified)
fun ActivityIndicator(modifier: Modifier = Modifier, size: Dp = 20.dp, color: Int = Unspecified)
fun Checkbox(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, label: String? = null, interaction: Interaction = Interaction())
fun RadioGroup(modifier: Modifier = Modifier, content: @Ui () -> Unit)
fun RadioItem(selected: Boolean, onClick: () -> Unit, label: String? = null, modifier: Modifier = Modifier, enabled: Boolean = true, interaction: Interaction = Interaction(), description: String? = null)
fun Empty(icon: Symbol, title: String, description: String, modifier: Modifier = Modifier, actions: @Ui () -> Unit = {})
fun Input(state: TextState, modifier: Modifier = Modifier, placeholder: String? = null, enabled: Boolean = true, error: String? = null, leading: (@Ui () -> Unit)? = null, trailing: (@Ui () -> Unit)? = null, keyboardOptions: KeyboardOptions = KeyboardOptions(), onImeAction: ((ImeAction) -> Boolean)? = null, outputTransformation: OutputTransformation? = null, interaction: Interaction = Interaction())
fun Input(value: Signal<String>, modifier: Modifier = Modifier, placeholder: String? = null, enabled: Boolean = true, error: String? = null, leading: (@Ui () -> Unit)? = null, trailing: (@Ui () -> Unit)? = null, keyboardOptions: KeyboardOptions = KeyboardOptions(), onImeAction: ((ImeAction) -> Boolean)? = null, outputTransformation: OutputTransformation? = null, interaction: Interaction = Interaction())
fun TextArea(state: TextState, modifier: Modifier = Modifier, placeholder: String? = null, minLines: Int = 3, maxLines: Int = 6, enabled: Boolean = true, error: String? = null, keyboardOptions: KeyboardOptions = KeyboardOptions(), onImeAction: ((ImeAction) -> Boolean)? = null, interaction: Interaction = Interaction())
fun TextArea(value: Signal<String>, modifier: Modifier = Modifier, placeholder: String? = null, minLines: Int = 3, maxLines: Int = 6, enabled: Boolean = true, error: String? = null, keyboardOptions: KeyboardOptions = KeyboardOptions(), onImeAction: ((ImeAction) -> Boolean)? = null, interaction: Interaction = Interaction())
fun ListTextField(label: String, state: TextState, modifier: Modifier = Modifier, placeholder: String? = null, labelWidth: Dp = 96.dp, enabled: Boolean = true, trailing: (@Ui () -> Unit)? = null, divider: Boolean = true, keyboardOptions: KeyboardOptions = KeyboardOptions(), onImeAction: ((ImeAction) -> Boolean)? = null, outputTransformation: OutputTransformation? = null, interaction: Interaction = Interaction())
fun ListTextArea(label: String, state: TextState, modifier: Modifier = Modifier, placeholder: String? = null, minLines: Int = 2, maxLines: Int = 10, enabled: Boolean = true, divider: Boolean = false, keyboardOptions: KeyboardOptions = KeyboardOptions(), onImeAction: ((ImeAction) -> Boolean)? = null, interaction: Interaction = Interaction())
fun ListTextField(label: String, value: Signal<String>, modifier: Modifier = Modifier, placeholder: String? = null, labelWidth: Dp = 96.dp, enabled: Boolean = true, trailing: (@Ui () -> Unit)? = null, divider: Boolean = true, keyboardOptions: KeyboardOptions = KeyboardOptions(), onImeAction: ((ImeAction) -> Boolean)? = null, outputTransformation: OutputTransformation? = null, interaction: Interaction = Interaction())
fun SearchField(state: TextState, modifier: Modifier = Modifier, placeholder: String = "Search", enabled: Boolean = true, expandFrom: Any? = null, expanded: Signal<Boolean>? = null, cancelLabel: String = "Cancel", onCancel: (() -> Unit)? = null, keyboardOptions: KeyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), onImeAction: ((ImeAction) -> Boolean)? = null, interaction: Interaction = Interaction())
fun SearchField(value: Signal<String>, modifier: Modifier = Modifier, placeholder: String = "Search", enabled: Boolean = true, expandFrom: Any? = null, expanded: Signal<Boolean>? = null, cancelLabel: String = "Cancel", onCancel: (() -> Unit)? = null, keyboardOptions: KeyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), onImeAction: ((ImeAction) -> Boolean)? = null, interaction: Interaction = Interaction())
fun OtpInput(length: Int, value: Signal<String>, modifier: Modifier = Modifier, enabled: Boolean = true, error: String? = null, separatorAfter: Int = 0, separator: (@Ui () -> Unit)? = null, digitsOnly: Boolean = true, keyboardOptions: KeyboardOptions = KeyboardOptions(…), onImeAction: ((ImeAction) -> Boolean)? = null, onComplete: ((String) -> Unit)? = null, interaction: Interaction = Interaction())
fun OtpInput(state: TextState, length: Int = 6, modifier: Modifier = Modifier, enabled: Boolean = true, error: String? = null, separatorAfter: Int = 0, separator: (@Ui () -> Unit)? = null, digitsOnly: Boolean = true, keyboardOptions: KeyboardOptions = KeyboardOptions(…), onImeAction: ((ImeAction) -> Boolean)? = null, onComplete: ((String) -> Unit)? = null, interaction: Interaction = Interaction())
fun SwipeToDismissRow(state: SwipeToDismissState = SwipeToDismissState(), modifier: Modifier = Modifier, enableDismissFromStartToEnd: Boolean = true, enableDismissFromEndToStart: Boolean = true, dismissLabel: String = "Dismiss", onDismissed: ((SwipeToDismissValue) -> Unit)? = null, startBackground: (@Ui (SwipeToDismissState) -> Unit)? = null, endBackground: (@Ui (SwipeToDismissState) -> Unit)? = null, content: @Ui () -> Unit)
fun PullToRefreshBox(isRefreshing: Boolean, onRefresh: () -> Unit, modifier: Modifier = Modifier, state: PullToRefreshState = PullToRefreshState(), threshold: Dp = 80.dp, content: @Ui () -> Unit)
fun LensScaffold(modifier: Modifier = Modifier, topBar: @Ui () -> Unit = {}, bottomBar: @Ui () -> Unit = {}, content: @Ui (padding: PaddingValues) -> Unit)
fun NavigationBar(title: String, modifier: Modifier = Modifier, largeTitle: Boolean = true, leading: (@Ui () -> Unit)? = null, trailing: (@Ui () -> Unit)? = null, scrollBehavior: ScrollBehavior = Collapsible())
fun Sheet(state: SheetState, onDismissRequest: () -> Unit = { state.hide() }, showGrabber: Boolean = true, edgeToEdge: Boolean = false, content: @Ui () -> Unit)
fun LensSheetPresenter(detents: List<SheetDetent> = listOf(SheetDetent.Medium, SheetDetent.Large), dismissible: Boolean = true, showGrabber: Boolean = true, content: @Ui () -> Unit)
fun Menu(open: Boolean, anchor: AnchorRef, onDismissRequest: () -> Unit, alignment: PopupAlignment = PopupAlignment.End, coversAnchor: Boolean = true, content: @Ui () -> Unit)
fun MenuItem(label: String, onClick: () -> Unit, icon: Symbol? = null, destructive: Boolean = false, modifier: Modifier = Modifier, enabled: Boolean = true, selected: Boolean? = null, interaction: Interaction = Interaction())
fun MenuDivider()
fun AlertDialog(open: Boolean, onDismissRequest: () -> Unit, title: String, message: String, confirm: String, onConfirm: () -> Unit, dismiss: String? = "Cancel", destructive: Boolean = false)
fun Balloon(state: BalloonState, anchor: AnchorRef, side: PopupSide = PopupSide.Above, glass: Boolean = true, duration: kotlin.time.Duration? = null, content: @Ui () -> Unit)
fun Popover(open: Boolean, onDismissRequest: () -> Unit, anchor: AnchorRef, modifier: Modifier = Modifier, side: PopupSide = PopupSide.Below, alignment: PopupAlignment = PopupAlignment.Center, gap: Dp = 4.dp, arrow: Boolean = true, content: @Ui () -> Unit)
fun Skeleton(modifier: Modifier = Modifier, shape: Shape = ContinuousCornerShape(LensRadius.sm), color: Int = Unspecified)
fun Tabs(state: SelectionGroupState<String>, modifier: Modifier = Modifier, onValueChange: ((String) -> Unit)? = null, content: @Ui () -> Unit)
fun Tabs(defaultValue: String, modifier: Modifier = Modifier, onValueChange: ((String) -> Unit)? = null, content: @Ui () -> Unit)
fun TabList(modifier: Modifier = Modifier, content: @Ui () -> Unit)
fun TabTrigger(value: String, modifier: Modifier = Modifier, enabled: Boolean = true, interaction: Interaction = Interaction(), content: @Ui () -> Unit)
fun TabTrigger(value: String, label: String, modifier: Modifier = Modifier, enabled: Boolean = true, interaction: Interaction = Interaction())
fun TabContent(value: String, modifier: Modifier = Modifier, content: @Ui () -> Unit)
fun LensTheme(dark: Boolean = systemDarkTheme().value, accent: Int = LensColors.Blue, typography: LensTypography = LensTypography(), glass: LensGlassAppearance = LensGlassAppearance.Liquid, content: @Ui () -> Unit)
fun Toaster(state: ToasterState, position: ToastPosition = ToastPosition.Bottom, modifier: Modifier = Modifier)
```
<!-- lens-signatures:end -->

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
