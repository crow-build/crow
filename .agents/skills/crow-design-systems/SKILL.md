---
name: crow-design-systems
description: >-
  Style and theme Crow apps using the crow-style engine, unstyled components, Material 3
  (crow-material3), shadcn × tactile Liquid Glass Lens (crow-lens), Material Symbols icons (crow-symbols), perceptual OKLCH color & contrast
  (crow-color), and TalkBack semantics. Covers style { } state blocks, + composition,
  Interaction bitmask, ButtonBase/ToggleBase/SwitchBase/CheckboxBase/RadioButtonBase/
  PullToRefreshBase/SwipeToDismissBase/SelectionGroupState/DisclosureBase, Indication/ripple,
  48-role ColorScheme.applyFrom, Scaffold, NavigationSuiteScaffold, GlassStyle/GlassGroup,
  Icon/SymbolEffect/symbolFonts subsetting, DynamicPalette/ImagePaletteExtractor, and
  Modifier.semantics. Use whenever theming, styling, picking components, adding icons/glass/
  colors, or auditing accessibility.
license: Apache-2.0
metadata:
  framework: crow
  version: "0.1.3"
---

# Crow Design Systems, Styling, Icons, Color & Accessibility

In Crow, design systems are **optional** (`crow-material3`, `crow-lens`) layered strictly over core's unstyled bases (`crow.ui.*`) and style engine (`crow.style.*`). Core never imports a design system, and themes switch live with **zero remounts**.


## Layers (ui-sdk's terms)

1. **Behaviors** — logic with no node: `Interaction`, `Modifier.interaction`, `.clickable`, `.draggable`, `.transformable`, `.rovingFocus`, `.rovingItem`, `Indication`, nested scroll, `AnchorRef` placement.
2. **Primitives** — state with its actions: `SelectionGroupState`, `RovingFocusState`, `TypeaheadState`, `DisclosureState`, `SwipeToDismissState`, `OverlayQueueState`, `BalloonState`.
3. **Unstyled components** — the `*Base` functions (`ButtonBase`, `ToggleBase`, `SwitchBase`, `SliderBase`, `DialogBase`, `PopupBase`, `SheetBase`, `BalloonBase`): node, role, states, focus, accessibility; no look.
4. **Design systems** — `crow-material3`, `crow-lens`, or your own: style the unstyled components. Independent libraries, not interchangeable skins.

"Headless" in Crow means rendering without a device (tests), never "unstyled".

## Choosing Your Layer

| Goal | Use | Package |
|---|---|---|
| Custom brand UI or reusable styled component | `style { }` + `+` + unstyled `ButtonBase` / `ToggleBase` / `SwitchBase` / `CheckboxBase` / `RadioButtonBase` / `SliderBase` / `PullToRefreshBase` / `SwipeToDismissBase` / `SelectionGroupState` / `DisclosureBase` | `crow.style`, `crow.ui` |
| Standard Android Material 3 app | `MaterialTheme` + `crow-material3` components (48-role live `ColorScheme`, `Scaffold`, `NavigationSuiteScaffold`, `ModalBottomSheet`, etc.) | `crow.material3` |
| Restrained shadcn × tactile Liquid Glass app | `LensTheme` + `crow-lens` components (`Accordion`, `Tabs`, `SwipeToDismissRow`, `PullToRefreshBox`, `Skeleton`, `Button`, `Card`, `Sheet`, `Popover`, `Toaster`) + `Modifier.glass` / `GlassGroup` / `scrollEdgeEffect` | `crow.lens`, `crow.ui` |
| Variable-font icons & micro-animations | `Icon(Symbols.Rounded.Home, style = ..., effect = ...)` + `gradle/symbol-fonts.gradle.kts` subsetting | `crow.ui`, `crow.symbols.*` |
| Perceptual color math, WCAG/APCA contrast, artwork palettes | `OklchColor`, `ColorContrast`, `DynamicPalette`, `ImagePaletteExtractor` | `crow.color` |
| TalkBack screen-reader support | `Modifier.semantics`, `clearAndSetSemantics`, `contentDescription`, `rangeSemantics` | `crow.ui` |

## Core Styling Rules (`crow.style`)

```kotlin
// Top-level Style value: ALWAYS use lambda color overloads so theme switches track live!
val PillStyle = style {
    shape(CircleShape)
    padding(horizontal = 16.dp, vertical = 10.dp)
    background { MaterialTheme.colorScheme.primaryContainer }
    contentColor { MaterialTheme.colorScheme.onPrimaryContainer }
    textStyle(TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.Medium)) // base block ONLY!
    pressed { scale(0.96f); overlay { MaterialTheme.colorScheme.onPrimaryContainer.withAlpha(0.12f) } }
    disabled { alpha(0.38f) }
}

// Deep-merge overrides with `+`:
val DangerPill = PillStyle + style { background { MaterialTheme.colorScheme.errorContainer } }
```

- **Fixed state precedence (lowest → highest):** `selected` < `error` < `hovered` < `focused` < `focusVisible` < `dragged` < `pressed` < `disabled`.
- **Automatic phase routing:** Colors interpolate in premultiplied **OKLab** (draw phase); `alpha`/`elevation`/`scale`/`offset` run in **layer phase**; `padding` snaps in layout phase. Nothing animates on frame 0.
- **Share one `Interaction`** across parent and child nodes (e.g., switch track + thumb) so children animate with parent state.

## Critical Footguns to Avoid

- **Constant `Int` colors in top-level `val MyStyle = style { ... }`:** Constant colors freeze at initialization. Use `background { ... }`, `overlay { ... }`, `border(1.dp) { ... }`, and `contentColor { ... }` lambdas whenever reading theme tokens.
- **`textStyle(...)` inside state blocks:** Throws `IllegalArgumentException` — `textStyle` is only valid in the base `style { }` block.
- **Per-node state on shared `Indication` instances:** Never store animation state on a shared `Indication` object — use `state.indicationData`. Always stop calling `state.requestFrame()` when settled or `HeadlessApp.settle()` will time out.
- **Combining `Modifier.style` and `Modifier.graphicsLayer` on the same node:** Layer properties overwrite each other; wrap in an outer `Box` when combining both.
- **Vector fallback in `crow-symbols`:** If variable `.ttf` fonts (`:crow-symbols:downloadSymbolFonts`) aren't present or `symbol-fonts.gradle.kts` isn't applied, `Icon` falls back to vector paths which ignore `fill` and `grade` axes.
- **`LocalMotionScheme` & root `LocalTextStyle`:** Read once at mount in `MaterialTheme` (unlike `ColorScheme` and `Typography` roles which update live via `applyFrom`).
- **Software/headless glass rendering:** `Modifier.glass` uses real AGSL refraction + blur on API 33+ HWUI, blur/rim on API 31–32, and `GlassStyle.fallback` + rim below API 31 or in headless Robolectric `png()` tests.
- **Liquid Glass / Lens rules:** Top chrome always floats as glass shapes (never a full-width bar/blur bg); small 1-element controls use `CircleShape`, while text and multi-element glass pills use `LensRadius` corners at about a third of the height (44 dp → `LensRadius.md`), bars/fields/tracks use `LensShape.Capsule`, never a literal radius or `999.dp`; NEVER chain `.clip(...)` on a `.glass(...)` node (it crops continuous corners, drop shadow, and press swell); use reactive `style = { ... }` for live theme/preset changes.

## Progressive Disclosure — Load Only What You Need

- **`crow.style` (`Interaction`, `MotionScheme`, `StyleScope`), unstyled bases, `Indication`, and TalkBack `Modifier.semantics`:** Read [references/style-engine-and-a11y.md](references/style-engine-and-a11y.md)
- **Material 3 (`crow-material3`: 48-role `ColorScheme`, `Typography`, `MaterialTheme`, `ripple`, complete component catalog, `Scaffold`, `NavigationSuiteScaffold`):** Read [references/material3.md](references/material3.md)
- **Lens Liquid Glass (`crow-lens` + `crow.ui.glass`/`GlassGroup`), `crow-symbols` & font subsetting, and `crow-color` (OKLab/OKLCH, WCAG/APCA, artwork extraction):** Read [references/lens-symbols-color.md](references/lens-symbols-color.md)
- **Lens agent chat components (`crow-lens-agent`) and Markdown styling (`MarkdownStyle`, `LocalMarkdownStyle`):** Read the `crow-core` skill's `references/markdown-and-agent-ui.md`. A design system for agent UI wraps the `crow-agent-ui` `*Base` behaviors the same way Lens wraps them.
