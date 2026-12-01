# Proposal: `RangeSliderBase` Hardening & Material 3 / Lens `RangeSlider`

Status: proposal (ready for maintainer review) · Modules: `:crow-ui` (`crow.ui.RangeSliderBase`), `:crow-material3` (`crow.material3.RangeSlider`), `:crow-lens` (`crow.lens.RangeSlider`)

---

## 1. Current state (verified in code)

`crow.ui.RangeSliderBase` **already exists** in [crow-ui/src/main/kotlin/crow/ui/Slider.kt](../../crow-ui/src/main/kotlin/crow/ui/Slider.kt#L242-L524) and is exported in `crow-ui`'s public ABI, with one basic drag test in `SliderBaseTest.kt`. Neither `crow-material3` nor `crow-lens` exposes `RangeSlider` yet.

Three concrete core gaps remain in `RangeSliderBase` before shipping skins on top of it:

| Gap | Current behavior in `Slider.kt` | Required fix |
|---|---|---|
| **1. Coincident-thumb edge deadlock** (`Slider.kt:411-417`) | Resolves tie immediately on `onDragStarted` (`if (touchValue <= curStart) 0 else 1`). If both thumbs sit at `0f` and the user touches at/left of `0f` then drags right, `activeThumb` locks to `0` (`start`), which is clamped `<= curEnd (0f)` and **cannot move**. Symmetric deadlock at `1f`. | When `curStart == curEnd` (or within touch-slop epsilon), set `activeThumb = -1` (pending) in `onDragStarted` and defer thumb selection until the **first non-zero horizontal delta** (`dx < 0` → `start` if `curStart > valueRange.start`; `dx > 0` → `end` if `curEnd < valueRange.endInclusive`; accounting for RTL mirroring). |
| **2. Static accessibility bounds** (`Slider.kt:476-483, 512-519`) | `Modifier.rangeSemantics` (`Toggles.kt:175`) takes `@Once min: Float, max: Float`, so both thumbs report the full `valueRange` to TalkBack/VoiceOver instead of clamping start's max to `end` and end's min to `start`, and neither thumb carries a default role/label distinguishing start vs end. | Add a live-bounds overload (or dynamic `range: () -> ClosedFloatingPointRange<Float>`) on `Modifier.rangeSemantics` so TalkBack/VoiceOver reports `valueRange.start..end` for the start thumb and `start..valueRange.endInclusive` for the end thumb, plus optional `startContentDescription`/`endContentDescription` parameters. |
| **3. Test coverage** | Only 1 unit test (`rangeSliderBaseDragsNearestThumbWithoutCrossingAndSupportsSteps`). | Add full test matrix: coincident thumbs at `0f`, `0.5f`, and `1f` dragging both directions; keyboard navigation (`Tab` between thumbs, arrows, `Home`/`End`, `PageUp`/`PageDown`); RTL drag & key inversion; live `enabled` toggle mid-drag; `rangeSemantics` a11y adjustment; zero layout requests during drag (`layoutPasses == 0`); and `subscriberCount` leak checks. |

---

## 2. Skin specifications (Material 3 & Lens)

### Material 3 (`crow.material3.RangeSlider`)
Matches the Material 3 2024 expressive slider spec already implemented by `crow.material3.Slider` (`Sliders.kt`):
- **Signature:** mirrors `Slider`, replacing `value: Float` / `onValueChange: (Float) -> Unit` with `value: ClosedFloatingPointRange<Float>` / `onValueChange: (ClosedFloatingPointRange<Float>) -> Unit`, sharing `SliderColors` and `SliderDefaults`, plus `startInteraction` / `endInteraction` and optional `valueLabel: ((Float) -> String)?`.
- **Track geometry (draw-phase only, 0 layout per frame):**
  - Left inactive segment (`0f .. startFraction`, outer pill cap, inner 2 dp corner next to 6 dp handle gap)
  - Middle active segment (`startFraction .. endFraction`, 2 dp inner corners flanking both 6 dp handle gaps, stop dots at step ticks)
  - Right inactive segment (`endFraction .. 1f`, inner 2 dp corner, outer pill cap)
- **Handles & value bubbles:**
  - Two independent 4×44 dp vertical handles that each narrow to 2 dp independently when pressed/dragged (`startInteraction` / `endInteraction`).
  - Dual independent `PopupBase` value-indicator pills anchored via per-thumb `AnchorRef` when `valueLabel != null`, shown only while that thumb is pressed/dragged/focused.
  - Zero recomposition, zero layout invalidation during drag (verified via `HeadlessApp` frame assertions).

### Lens (`crow.lens.RangeSlider`)
Matches `crow.lens.Slider` (Apple HIG × Liquid Glass):
- Continuous 4 dp track with active accent highlight between `startFraction` and `endFraction` and optional tick notches.
- Two glass pill thumbs with interactive swell (`GlassStyle`) bound to `startInteraction` and `endInteraction`.
- Full keyboard focus ring + hover state + TalkBack range actions.

---

## 3. Execution plan

1. **Core fix (`:crow-ui`):** Fix coincident-thumb deferred selection + RTL check in `RangeSliderBase`, add live-range `rangeSemantics` overload (updating `crow-ui` ABI dump cleanly), and land the full `SliderBaseTest` matrix.
2. **Material 3 skin (`:crow-material3`):** Implement `RangeSlider` in `Sliders.kt`, add `crow-ui-test` headless interaction + a11y + zero-layout tests, and add a demo in `:apps:showcase`.
3. **Lens skin (`:crow-lens`):** Implement `RangeSlider` on `RangeSliderBase` for Android with headless tests.
