# Design: `Layout`, a public custom-layout primitive

Status: maintainer design, 2026-11-29; revised after review the same day (five blockers fixed: tracked-scope writes, placement-only invalidation, anchors, unplaced children, content-box coordinates). `ScaffoldBase` is the one unstyled component that can't be built from public API, because core has no way to measure and place children yourself.

## Why

Box, Row, Column, FlowRow and the lazy containers cover most screens, but not all of them:
- a scaffold that measures its bars before its content;
- a chat bubble whose timestamp wraps under the last line only when it doesn't fit;
- a staggered grid, a radial menu, a sliver header.

Compose has `Layout`. Today Crow's own components reach for an internal `LNode` subclass (`ScaffoldNode`, `AnimatedContent`'s nodes) and apps can't. VISION puts building blocks first, and an app can't build what core won't let it lay out.

ui-sdk has no answer here: layout belongs to CSS on the web. So the API follows Compose's shape, which agents and Compose users already know, adapted to Crow UI's model: max constraints only, separate measure and place passes, and measurement caching.

## API

Compose's names, which agents and Compose users already know. Crow UI's max-only constraints are passed as two ints.

```kotlin
@Ui
public fun Layout(
    @Once modifier: Modifier = Modifier,
    @Once measurePolicy: MeasureScope.(measurables: List<Measurable>, maxWidth: Int, maxHeight: Int) -> MeasureResult,
    content: @Ui () -> Unit,
)

/** Unbounded (a `maxHeight` inside a vertical scroll). */
public const val UnboundedSize: Int = Int.MAX_VALUE   // == LNode.INFINITE

public class MeasureScope internal constructor(...) {
    public val isRtl: Boolean
    public val density: Float
    public fun Dp.roundToPx(): Int
    /** Ends measurement: the content size, and how to place (runs in the place pass). */
    public fun layout(width: Int, height: Int, placementBlock: PlacementScope.() -> Unit): MeasureResult
}

public class Measurable internal constructor(...) {
    /** `exactWidth`: take exactly [maxWidth] (what weighted Row children get), so a WRAP child fills a cell. */
    public fun measure(maxWidth: Int, maxHeight: Int, exactWidth: Boolean = false): Placeable
    public val layoutId: Any?                              // Modifier.layoutId; outermost wins, as in Compose
    public fun minIntrinsicWidth(height: Int): Int         // + maxIntrinsicWidth, min/maxIntrinsicHeight
}

public class Placeable internal constructor(...) {
    public val width: Int
    public val height: Int
}

public class PlacementScope internal constructor(...) {
    /** The real content box (it can be larger than layout()'s size under fillMaxSize / size / sizeIn). */
    public val width: Int
    public val height: Int
    public val isRtl: Boolean
    public fun Dp.roundToPx(): Int
    public fun Placeable.place(x: Int, y: Int)            // physical, inside the content box
    public fun Placeable.placeRelative(x: Int, y: Int)    // start-relative: mirrored against the real content width in RTL
}

public fun Modifier.layoutId(id: Any): Modifier
```

Example: a chat bubble that puts the time beside the text when it fits, else below it.

```kotlin
Layout(measurePolicy = { (text, time), maxW, maxH ->
    val t = text.measure(maxW, maxH)
    val s = time.measure(maxW, maxH)
    val beside = t.width + s.width <= maxW
    val w = if (beside) t.width + s.width else max(t.width, s.width)
    val h = if (beside) max(t.height, s.height) else t.height + s.height
    layout(w, h) {
        t.placeRelative(0, 0)
        s.placeRelative(width - s.width, height - s.height)
    }
}) { Text(message); Text(time, style = caption) }
```

## Rules

1. **Integration with the node tree.**
   - `Layout` creates one `LNode` that overrides `measureContent` (it runs the policy, keeps the placement block and sets the content size) and places its own children (`placesOwnChildren` → `placeCustomChildren`).
   - Modifiers on `Layout` (padding, size, background, clickable, scroll) work exactly as on a Box, because they're the node's layout chain around the content.
   - Placement is offset by the content inset (`left`, `top` of `placeCustomChildren`), and children are placed with `placeInternal(rtl)`: one direction lookup per pass, as `FlowNode` does.
2. **Measurables are the real children only.** Region anchors (`If`, `For`, `Switch`), hidden and dormant nodes are excluded, the same set `isExcludedFromArrangement` excludes, so `measurables[0]` is the first visible child. Anchors are still placed (silently) so the tree stays consistent. The list is reused across measures. Each `Placeable` is cached per child, so there's no allocation per measure after the first. A pass counter makes placing a `Placeable` from an earlier pass, or one not measured in this pass, throw with the child's index.
3. **Unplaced children don't exist on screen.**
   - Crow UI draws and hit-tests every child (unlike Compose).
   - So a child that is measured or present but not placed in a pass is not drawn, not hit-tested and not in accessibility for that pass. It's tracked in `NodeExt`, because the flag bits are full, and checked wherever `F_HIDDEN` is.
   - This is what an overflow toolbar needs: it measures everything and places what fits.
4. **The policy and the placement block are read-only tracked scopes.**
   - Each runs in a crow-signals `reaction` (as draw blocks do). A signal the policy reads changes → `invalidateLayout()`. Same for the placement block in v1 (see 6).
   - **Child measurement runs outside the reaction:** `Measurable.measure` wraps the child's `LNode.measure` in `runWithOwner(null) { latest { … } }`, so a child's measure hooks and callbacks neither subscribe the parent nor throw on writes. Placement calls are recorded inside the block and applied after `track` returns, for the same reason.
   - **Writing a signal inside the policy or the block isn't allowed** (it throws, like a write in a derived value), and the KDoc says so.
   - A layout that must publish a measured size (the scaffold's bar heights) writes an `externalSignal(…, lane = Lane.Immediate)`: an external write is allowed, and the immediate lane isn't held by transitions, so content measured later in the same pass reads the fresh value. Document this as the pattern.
5. **Scroll axes.** As `measureContent` does today, a `Layout` with `verticalScroll` / `horizontalScroll` passes `UnboundedSize` on the scrolled axis.
6. **Placement-only invalidation is out of v1.**
   - The place pass runs only from the host's `onMeasure`, and the node flags are full. Doing it properly needs a host-level pending-place queue, drained in `onMeasure` before the accessibility update.
   - v1 invalidates layout for a placement read. That's correct and cheap enough: ancestors re-measure with the same constraints, and clean siblings are cached.
   - The pending-place queue is a follow-up on the ROADMAP, measured before and after.
7. **Intrinsics.** By default they're the max over the measurables, like a Box. v1 doesn't take an `intrinsics` parameter; the KDoc says so.
8. **Child modifiers.** `layoutId` is outermost-wins (set it only if unset; `applyTo` runs outer to inner). `weight` and `align` mean nothing inside a `Layout`, and the KDoc says so. Draw order is content order, not placement order.
9. **Allocation guard.** An animated `graphicsLayer` inside a `Layout` costs no measure and no allocation per frame.

## Proof

- **`ScaffoldBase` is rebuilt on `Layout`** (slots by `layoutId`), and `ScaffoldNode` is deleted. Every existing Scaffold test, in core and in both design systems, passes **unchanged**. Specifics:
  - **Default size:** it fills its bounds by default without breaking a caller's `size(…)`. Don't prepend `fillMaxSize()`, because a FILL size op locks min to max. Instead, `layout(maxW, maxH)` when bounded.
  - **Bar heights:** published through immediate-lane external signals (rule 4).
  - **`ScaffoldPadding`:** reads `layoutDirection()` and `displayDensity()` live.
  - **FAB:** placed with `place` using `isRtl` and the physical insets itself, because insets are physical.
  - **No `UiNodeScope`:** it uses `windowInsets()`. If `ScrollCoordinator.mount` needs the env, the coordinator gets it through its own internals (its first attached node): the coordinator is the scaffold's own primitive.
- **App-side proof, in crow-ui-test** (public API only): the chat-bubble layout above, measured in LTR and RTL with known text widths, plus a reactive case (a signal read only in `layout { }` re-places without re-measuring; one read in `measure` re-measures).

## Not in v1

- Lookahead and intermediate layouts (Compose's `LookaheadScope`): `animateBounds` and shared elements already cover the motion cases.
- Placement-only invalidation (rule 6).
- `AnimatedContent`'s nodes: they still need internal hooks (`deferAfterMeasure`, animated clipping), so they aren't part of v1's proof.
- Subcomposition (Compose's `SubcomposeLayout`, composing children during measure): Crow's lazy containers handle the real need. Revisit only with a concrete case.
