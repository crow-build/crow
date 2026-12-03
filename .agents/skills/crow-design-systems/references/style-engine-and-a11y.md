# Crow Style Engine, Unstyled Bases, Indication & Accessibility Reference

Packages: `crow.style`, `crow.ui`, `crow.ui.node.LNode` (all in `:crow-ui`).

## Style Engine (`crow.style`)

### `Interaction` Bitmask
Single `Lane.Immediate` `externalSignal(0)` per interactive node:
- Flags: `PRESSED`, `FOCUSED`, `FOCUS_VISIBLE`, `HOVERED`, `DRAGGED`, `SELECTED`, `DISABLED`, `ERROR`.
- API: `state: Int` (tracked), `has(flag): Boolean` (tracked), `set(flag, on: Boolean)`.
- Wire touch/hover/focus via `Modifier.interaction(interaction)` (suppresses `PRESSED`/`HOVERED` while `DISABLED`, and mirrors `DISABLED` live onto the node's focusability and TalkBack disabled state, releasing focus if held).

### `MotionScheme`
- `MotionScheme(spatial: Spring, effects: Spring)` — presets: `MotionScheme.Standard` (350ms / 200ms), `MotionScheme.Bouncy` (400ms b=0.25 / 200ms).
- Ambient: `LocalMotionScheme: Context<MotionScheme>` (default `Standard`, read `@Once` at mount).

### `Style` & `StylePropsScope`
- Build with `style { ... }`, merge deeply with `base + override`, apply with `Modifier.style(style, interaction)`.
- **Draw phase** (`effects` OKLab spring for colors; snap for border width/shape):
  - `background(color)` / `background { color }`
  - `overlay(color)` / `overlay { color }` (neutral name for state layer)
  - `border(width, color)` / `border(width) { color }`
  - `shape(shape)`
- **Layer phase** (zero relayout/redraw):
  - `alpha(Float)` (`effects`), `elevation(Dp)` (`effects`)
  - `scale(Float)` (`spatial`), `offset(x = 0.dp, y = 0.dp)` (`spatial`)
- **Layout phase** (snaps): `padding(all)` / `padding(horizontal, vertical)`.
- **Content cascade** (applied by unstyled bases to `LocalContentColor`/`LocalTextStyle`, NOT by `Modifier.style`):
  - `contentColor(color)` / `contentColor { color }` (read via `style.contentColor(interaction): Read<Int>`)
  - `textStyle(TextStyle)` (**base block only** — throws `IllegalArgumentException` in any state block).
- **State precedence (lowest → highest):** `selected` < `error` < `hovered` < `focused` < `focusVisible` < `dragged` < `pressed` < `disabled`.

## Unstyled Components (Bases) (`crow.ui`)

| Component | Key Signature & Behavior |
|---|---|
| `ButtonBase` | `ButtonBase(onClick, modifier, style, enabled = true, interaction = Interaction()) { ... }` — `Role.Button`, cascades `LocalContentColor` & `LocalTextStyle`, honors `LocalIndication` |
| `ToggleBase` | `ToggleBase(checked, onCheckedChange, modifier, style, enabled, interaction, role = Role.Switch) { ... }` — `Role.Tab` (tabs) sets `node.selected`; other roles set `node.checked` |
| `SwitchBase` | `SwitchBase(checked, onCheckedChange, modifier, style, enabled, interaction) { ... }` |
| `CheckboxBase` | `CheckboxBase(checked, onCheckedChange, modifier, style, enabled, interaction) { ... }` |
| `RadioButtonBase` | `RadioButtonBase(selected, onClick, modifier, style, enabled, interaction) { ... }` |
| `RadioGroup` | `RadioGroup(modifier) { ... }` (`Column` with `ROLE_RADIO_GROUP`) |
| `SliderBase` / `RangeSliderBase` | Drag-to-seek (`startDragImmediately`), `ROLE_SLIDER` adjustable range semantics |

## RTL in Components

- Style `offset(x)` is physical: put direction-dependent motion in the component (`val dir = layoutDirection()`, sign from `dir.value`), as M3 `Switch` does with `SwitchDefaults.Thumb` visual-only.
- Directional icons: `VectorSymbol.autoMirrored` (Material Symbols marks arrows, chevrons, send, undo/redo, list icons); `vectorSymbol(..., autoMirrored = true)` / `svgSymbol(..., autoMirrored = true)` for your own.

## Custom `Indication` (`crow.ui`)

```kotlin
val CustomGlow = object : Indication {
    override fun draw(scope: DrawScope, state: InteractionState) {
        if (state.isPressed) {
            state.clipToShape(scope) { drawRect(color = state.contentColor.withAlpha(0.14f)) }
        }
    }
}
// Apply directly (also wires interaction) or suppress LocalIndication with Indication.None:
Modifier.indication(interaction, Indication.None)
```
- `LocalIndication: Context<Indication?>` (default `null` in core; `MaterialTheme` sets `ripple()`).
- `InteractionState` tracked fields: `isPressed`, `isHovered`, `isFocused`, `isFocusVisible`, `isDragged`, `isSelected`, `isDisabled`, `pressX`, `pressY`, `hasPressPosition`, `timeSeconds`, `pressStartTime`, `pressEndTime`, `pressCount` (catches sub-frame taps), `contentColor`, per-node scratch slot `var indicationData: Any?`, `requestFrame()`, `clipToShape(scope) { ... }`.

## Accessibility / TalkBack Semantics (`crow.ui`)

```kotlin
Box(
    Modifier.semantics(mergeDescendants = true) {
        heading()
        contentDescription { "Order total: ${total.value}" } // live; static: contentDescription = "Total"
        stateDescription { if (paid.value) "Paid" else "Pending" }
        hidden { collapsed.value } // live or static `hidden = true`: omits node + subtree from TalkBack while drawn
        liveRegion = LiveRegion.Polite // None | Polite | Assertive
        role = Role.Button
        onLongClick(label = "Copy total") { copyTotal() }
        action("Archive", available = { canArchive.value }) { archive(); true }
        // Also: expand(...), collapse(...), dismiss(...)
    },
) { ... }
```
- **Shorthand:** `Modifier.contentDescription("Delete")` (a `String?`: static, or live when the expression reads signals), `Modifier.semanticsRole(Role.ProgressIndicator)`. Roles: `Role.Button`, `Checkbox`, `Switch`, `RadioButton`, `Tab`, `RadioGroup`, `ProgressIndicator`, `Slider`, `Link` (also for `ToggleBase(role = Role.Tab)`).
- **Hide decorative subtrees / replace semantics:** `Modifier.clearAndSetSemantics {}` (clears outer semantics, hides descendants, ignores later semantics modifiers); `SemanticsScope.hidden = true` / `hidden { ... }` omits a node and its subtree from TalkBack (including live toggles such as collapsing app bar duplicate titles) without changing drawing or layout.
- **Minimum touch target:** `Modifier.minimumTouchTarget(size = 48.dp)` expands hit testing and TalkBack bounds centered on small controls without altering layout or visual size; overlapping expanded targets resolve to the nearest real bounds.
- **Adjustable & progress ranges:** `Modifier.rangeSemantics(min = 0f, max = 100f, step = 5f, onSetValue = { v -> ... }) { current.value }` (`onSetValue != null` → `Role.Slider`; `null` → `Role.ProgressIndicator`).
- **Roles (`Role` / `LNode`):** `Role.None`, `Role.Button`, `Role.Checkbox`, `Role.Switch`, `Role.RadioButton`, `Role.Tab`, `Role.TabList`, `Role.RadioGroup`, `Role.ProgressIndicator`, `Role.Slider`, `Role.Link` (`LNode.ROLE_*`).
- **Automatic merging:** Clickable nodes merge non-interactive descendant text/descriptions (so an icon-only `IconButton` inherits its child `Icon`'s `contentDescription`), while nested clickables remain separate TalkBack targets. Dormant, hidden, and inert overlay subtrees are automatically excluded.
