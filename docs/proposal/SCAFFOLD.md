# Design: scaffold and scroll choreography

Status: **v2 after Gemini's review** (2026-11-22). §0's decisions are binding and supersede §2–§7 where they differ. Design goal: a flexible Scaffold with composable scroll behaviors (pinning, collapsing, floating, and parallax) built on Crow's layer phase, learning from Compose Material's `Scaffold` and Flutter's slivers.

## 0. Decisions (after review)

Gemini found one fatal flaw in v1: gluing content under a bar by translating it and laying it out taller lies to layout (a short list can't scroll and its end is unreachable, a centered empty state sits off center, scrollbars, overscroll and keyboard avoidance measure the wrong viewport). The replacement is simpler and strictly better.

1. **Overlay + coupled scroll, the only model.** Content is laid out at its true bounds; bars are drawn over it; content gets constant padding equal to the parts' *expanded* sizes (it changes only when a part's size does, never per frame). Parts never consume scroll: they follow the content's **exact scroll position** `s` (read from the scrollable itself), so item 0 stays glued to the bar's edge at every frame because a part's hidden amount never exceeds `s`. Programmatic scrolls, restored positions and tab switches all just work, since the state is a function of the position.
2. **Two-stage parts.** A part's hidden amount is `collapse + float`: `collapse = min(collapseRange, s)` is position-driven; `float` in `0..floatRange` follows scroll *deltas* (hides toward the end, returns toward the start) and is clamped so the total never exceeds `s`. Presets, in core with neutral names: `Pinned` (0, 0), `ScrollAway` (all, 0), `Collapsible(min)` (expanded − min, 0), `Floating` (0, all), `FloatingCollapsible(min)` (expanded − min, min). Material's names map one to one (exitUntilCollapsed is `Collapsible`, enterAlways is `Floating`, enterAlwaysCollapsed is `FloatingCollapsible`); no wrappers.
3. **Stacking per edge.** Parts on an edge form an ordered stack: each is offset by the hidden amounts of those before it, and the collapse budget `s` is spent from the outermost part inward (a toolbar hides, then the tab row below it pins at the top). Bottom-edge parts (navigation bar, mini player, FAB) only float, by deltas, never clamped by `s`.
4. **Scrollables report directly.** The coordinator follows the *active* scrollable (the last one that scrolled vertically under it: tabs and pagers switch naturally, and the bar animates to the new tab's position) through an internal node hook: exact offset for `VerticalScroll`, and for lazy lists exact while item 0 is placed and "past every range" otherwise (true because the content padding is at least the expanded size). Horizontal scrolls are ignored. Deltas are a fallback only for foreign views.
5. **Snap is a scroll.** A position-driven part left half collapsed settles by *animating the content's scroll* to the nearer end (iOS large titles do this), velocity-aware (a flick beyond 400 dp/s picks its direction); floats settle with a spring started from the release velocity. A touch down cancels any settle immediately.
6. **Clip with outlines; accessibility settles.** `clipInsets` also clips the layer's outline (shadows and rounded corners follow the cut). Accessibility bounds are not pushed per frame (the scroll event already makes TalkBack re-read); a part clipped to nothing is not exposed.
7. **Overscroll precedence** (when they exist): part expansion, then pull to refresh, then a part's stretch, then the container's stretch effect.
8. **One general in-content primitive:** `Modifier.scrollEffect { m -> … }` with the node's position in its scroll viewport (offset, size, viewport size, progress), tracked in the layer phase. `parallax` is built on it and clips itself to its own slot. Pinned and sticky items belong to the lazy DSL (they must stay mounted while pinned) and come with it.
9. **Scaffold slots:** `navigation` (adaptive chrome: bar, rail, drawer) is separate from `bottomBar` (content-scoped: a mini player or contextual actions, stacking above the navigation bar on compact windows). Floating parts (FAB, snackbars, a floating toolbar) don't change content's padding. An empty slot takes no insets. Each slot has an IME policy: navigation stays behind the keyboard, a composer bar, the FAB and snackbars ride above it. The coordinator exposes `isAtStart`, `scrollDirection` and `isScrolling`, so an extended FAB shrinks while scrolling toward the end with no wiring. Drawer and bottom-sheet slots come after `sheet-base` and `drag-gestures`.
10. **List-detail and supporting-pane scaffolds** get their own design later, on per-pane `ScaffoldBase`s.

Rejected: dropping hit-test culling at parent bounds so offset children can be tapped outside their parent (it costs every touch and Compose culls the same way; the scaffold keeps its parts inside its own bounds).

### Built in this round (2026-11-22)

- `Modifier.offset { }` and `Modifier.clipInsets { }` (RenderNode properties that hit testing, accessibility, anchors and the harness follow); every drag release reaches pre- and post-fling.
- `PaddingValues` and `Modifier.padding(values)`; `contentPadding` on `LazyColumn`/`LazyRow` (items scroll through it; the layout reports its exact offset while item 0 is placed); measure-time hooks so a scaffold's bar sizes reach content padding in the same layout pass.
- `ScrollBehavior` with the five presets, `ScrollCoordinator` (active scrollable from the host, exact position read before each draw, edge stacks, velocity-aware settle that scrolls the content, touch-down cancel), `Modifier.collapsible`, `ScrollCoordination`, `LocalScrollCoordinator`.
- `ScaffoldBase` (bars measured before content, inset distribution, FAB and snackbars above the bottom bar and keyboard, riding a hiding bar) and Material's `Scaffold`, `TopAppBar`/`CenterAlignedTopAppBar` with `scrollBehavior`, `MediumTopAppBar`, `LargeTopAppBar`, `NavigationBar(scrollBehavior)`, `expandedByScroll()`.
- Tests: `OffsetAndClipTest` (2), `ScrollChoreographyTest` (7: glue at every position, short lists, floating, settle, taps on the visible part only, edge stacking, bottom floats). Demo: "Open scaffold" in the e1 demo; headless renders `scaffold`, `scaffold-scrolled`, `scaffold-back`.

Not yet: `scrollEffect`/`parallax`, pinned items (lazy DSL), outline clipping for shadows, smooth reconciliation on tab switches, stretch, IME policy per slot beyond the FAB, `NavigationSuite`, drawer and sheet slots.

## 1. What the best alternatives do, and where each falls short

| | Strength | Weakness we fix |
|---|---|---|
| **Compose `Scaffold`** | Simple slots; `PaddingValues` for content | Only measures slots. Bars collapse by *changing height*, so every scroll frame re-measures the bar and re-lays out the list through its changed `contentPadding`. Scroll behaviors need manual `Modifier.nestedScroll(behavior.nestedScrollConnection)` on the right node; forget it and nothing happens. Three behaviors, top bar only (bottom bar hiding is a separate API, FAB hiding is hand-rolled). No adaptive navigation (a separate `NavigationSuiteScaffold`). Insets: each slot guesses its own; a bar inside `content` double-pads |
| **Android `CoordinatorLayout` + `AppBarLayout`** | Rich flags (`scroll`, `enterAlways`, `enterAlwaysCollapsed`, `exitUntilCollapsed`, `snap`), parallax and pinned children in `CollapsingToolbarLayout`, translation instead of relayout | XML flags combine in confusing ways; behaviors are classes with reflection; nested lists break; no state you can read (only an offset listener); no RTL/insets story |
| **Flutter slivers** (`SliverAppBar`, `SliverPersistentHeader`) | The most general: `floating`, `pinned`, `snap`, `stretch`, any header that builds from its shrink offset | Everything must be a sliver inside one `CustomScrollView`; a plain `ListView` can't drive an app bar; headers rebuild per frame |
| **SwiftUI / UIKit** | Large titles that collapse into the bar, translucent bars over content, stretch on overscroll, toolbar hiding on swipe | Fixed choreography (one large-title style), little customization |

**Our bar:** every behavior of all four, driven by any scrollable (lazy or not, nested or not), with **zero layout passes per scroll frame** (only layer properties change: translation, clip, alpha), with no wiring (the scaffold connects content to bars), and with the state readable as signals so any part of any bar can choreograph itself in the layer phase.

## 2. Two node capabilities (core, `LNode`)

Choreography needs to move and cut nodes every frame without layout, *and keep them interactive* (a pinned tab row must be tappable where it is drawn; `graphicsLayer` translation is visual only):

1. **Placement offset** (`Modifier.offset { Offset(x, y) }`, Compose's lambda `offset`): the node draws *and hit-tests* at its laid-out position plus the offset. The lambda is tracked like `graphicsLayer`'s and runs in the layer phase. Implemented as the node's RenderNode translation (added to any `graphicsLayer` translation), so a change re-records nothing; hit testing, accessibility bounds, anchors (`visibleBoundsInRoot`) and the test harness include it.
2. **Layer clip** (`Modifier.clipInsets { Insets(l, t, r, b) }`): the node draws and hit-tests only inside its bounds minus the insets, as a RenderNode clip rect (no re-record). A collapsing bar is clipped to its visible height.

Both are public, neutral, and useful beyond scrolling (drag to dismiss, reveal animations, swipe actions).

## 3. Collapsible parts: `ScrollBehavior`

A **behavior** is a small state machine over one number, `offset` in `0..range` px (how much of the part is currently hidden or collapsed), driven by the nested scroll deltas of whatever scrolls under the coordinator. It exposes signals:

```kotlin
public abstract class ScrollBehavior {
    public val offset: Float          // px hidden/collapsed, 0..range; a signal
    public val range: Float           // px it can collapse; set by the part from its measured size (a signal)
    public val fraction: Float        // offset / range (0 expanded, 1 collapsed); a signal
    public val contentScrolled: Boolean // the content under it is not at its start (M3's tonal bar change); a signal
    public val stretch: Float         // px of overscroll pull at the start, when stretch is on; a signal
    public fun expand(animate: Boolean = true); public fun collapse(animate: Boolean = true)
}

// The catalogue (constructors, so `val top = ExitUntilCollapsed()` in a component that runs once):
Pinned()                                  // never moves; tracks contentScrolled (for elevation/color)
EnterAlways(snap = true)                  // hides as content scrolls toward the end, returns on any scroll back (Flutter floating)
ExitUntilCollapsed(snap = true, stretch = false) // collapses to its min height, expands only when content is back at its start
EnterAlwaysCollapsed(snap = true)         // returns collapsed on any scroll back, fully expands only at the start
ScrollAway()                              // moves 1:1 with content, returns only at the start (Material "scroll")
```

The math is Compose's and AppBarLayout's, made exact and complete:
- **Pre-scroll** (content about to scroll toward its end): an expanded part collapses first and consumes the delta (the content doesn't move until the part is done), so the part's visible edge and the content stay glued.
- **Post-scroll** (content scrolled toward its start and has leftover, i.e. it reached its start): `ExitUntilCollapsed` and `ScrollAway` expand from the leftover. `EnterAlways` expands from *pre*-scroll toward the start.
- **Flings:** a fling toward the end collapses the part with the fling's velocity (decay), hands the rest to the content; a fling toward the start that reaches the content's start expands the part with what's left (no dead stop at the top, which Compose has).
- **Snap:** when a gesture or fling ends with the part partly collapsed, it settles to the nearer end with a spring that starts from the gesture's velocity (the same handoff predictive back now uses).
- **Stretch:** with `stretch = true`, overscroll pull at the content's start goes to the part instead of the content's stretch effect (iOS large titles, Flutter `stretch`); `stretch` springs back on release.
- **Saved:** `offset` is saved with the screen (`savedState`), so rotating or process death restores a collapsed bar over a scrolled list, which Compose loses unless you hand-write a saver.
- **Accessibility and keyboard:** when focus (keyboard or TalkBack) lands in a hidden or collapsed part, the part expands; a collapsed part is never removed from the tree.

**Range** comes from the part itself: `Modifier.collapsible(behavior, minHeight = 64.dp)` sets `range = measuredHeight - minHeight - (insets the part pads by)` after layout, so a bar's status-bar strip never collapses. It also clips the part to its visible height (`clipInsets`) and offsets it (`offset`) depending on `edge`:

```kotlin
Modifier.collapsible(behavior, edge = Edge.Top, mode = CollapseMode.Shrink /* or Slide */, minHeight = 0.dp)
```
- `Shrink`: the part stays put and its bottom edge moves up (clip); children choreograph themselves from `fraction`. Large and medium top bars.
- `Slide`: the whole part translates out (bottom bars, FABs, floating search bars).

## 4. The coordinator

`ScrollCoordinator` is the single nested scroll connection for a region. It holds behaviors by edge, consumes deltas for them in a fixed order (top parts collapse before bottom parts hide; expanding runs in reverse), and **glues** the content to the visible edges of the parts: the content node gets an `offset` equal to the top part's offset, and is laid out taller by the top part's range so its bottom never shows a gap. No relayout per frame.

```kotlin
ScrollCoordination(Modifier.fillMaxSize()) {   // standalone; Scaffold has one built in
    Header(Modifier.collapsible(top, minHeight = 56.dp))
    LazyColumn(Modifier.coordinatedContent()) { … }   // the part that gets glued (Scaffold marks its content slot)
}
```

Parts register through a context (`LocalScrollCoordinator`), so a bar deep inside a slot works, and two coordinators nest (a list-detail pane each with its own bar).

## 5. Inside the content: parallax, pinned, fade

For parts that live *in* the scrolling content (a hero image, a tab row that sticks, a section header):

```kotlin
VerticalScroll {
    Column {
        Image(hero, Modifier.parallax(0.5f))               // moves at half the scroll speed, clipped by the scroller
        TabRow(Modifier.pinned())                           // scrolls with content until it reaches the top, then sticks (stacked under earlier pinned parts)
        Text("…", Modifier.scrollFade(start = 0.dp, end = 120.dp)) // alpha from its distance to the viewport's start
        …
    }
}
```

They read their scroll container's offset in the layer phase (scroll containers notify registered parts on every offset change; no signal write per frame unless someone reads `ScrollState.value`). Pinned parts are drawn and hit-tested above their siblings. Lazy lists get the same through their DSL (`stickyHeader { }`, `item(Modifier.parallax())`) once the lazy DSL lands.

## 6. Scaffold v2

Headless `ScaffoldBase` in core (no colors), skinned as Material's `Scaffold`:

```kotlin
Scaffold(
    topBar = { LargeTopAppBar(title = { Text("Inbox") }, scrollBehavior = ExitUntilCollapsed()) },
    bottomBar = { NavigationBar(scrollBehavior = EnterAlways()) { … } },
    floatingActionButton = { ExtendedFab("Compose", Icons.Edit, expanded = { !list.isScrolling }) },
    fabPosition = FabPosition.End,           // End, Center, EndOverlay (docked in the bottom bar)
    snackbarHost = { SnackbarHost(snackbars) },
    navigation = NavigationSuite(items) { … } // bar on compact, rail on medium, permanent drawer on expanded windows
) { padding -> LazyColumn(contentPadding = padding) { … } }
```

What it does that no scaffold does:
1. **Insets are distributed, never guessed.** Each slot takes the insets on the edges it touches (top bar: status bar and cutout; bottom bar: navigation bar; rail: the start edge; FAB and snackbar: what's left beside them, plus the keyboard), and content gets `padding`, a signal of the remaining insets plus the slots' sizes, read in content's layout. A bar placed inside content doesn't double-pad: `LocalConsumedInsets` tells it what's taken.
2. **Scroll behaviors connect themselves:** a bar given a `scrollBehavior` registers it with the scaffold's coordinator; the content slot is coordinated content. Nothing to wire.
3. **The FAB and snackbars cooperate:** the FAB moves above a showing snackbar (animated, in the layer phase), hides with its own behavior, and an extended FAB shrinks to its icon while content scrolls (`expanded` is a signal).
4. **Adaptive navigation** by window size class (compact/medium/expanded, a signal): `NavigationSuite` renders a bottom bar, a rail or a permanent drawer from one item list, and the content's insets follow.
5. **Edge to edge by default**, with translucent bars possible (content scrolls under a blurred bar: the bar's background can be a backdrop shader once shaders v2 lands).
6. **Variants:** `ListDetailScaffold` (two panes on wide windows, one with a push on compact, predictive back between them) and `SupportingPaneScaffold`, both on the same base, each pane with its own coordinator.

## 7. Implementation order

1. `LNode` placement offset and layer clip; `Modifier.offset { }`, `Modifier.clipInsets { }`; hit test, accessibility, anchor and harness bounds include them. Tests: tapping a translated node; RenderNode path re-records nothing.
2. `ScrollBehavior` and the catalogue as pure state machines (portable math, JVM property tests: offset always in range; content and part stay glued; reversibility; fling handoff conserves distance).
3. `ScrollCoordinator`, `collapsible`, `coordinatedContent`; headless tests with a real list.
4. `parallax`, `pinned`, `scrollFade` in scroll containers; scroll-offset listeners on scroll nodes.
5. `ScaffoldBase` (slots, inset distribution, FAB/snackbar choreography); Material `Scaffold`, `MediumTopAppBar`, `LargeTopAppBar` collapsing with the M3 spec (title cross-fade, tonal elevation on `contentScrolled`), `NavigationBar` hiding, extended FAB.
6. Demo screen and headless renders at several scroll positions; then `NavigationSuite`, list-detail, drawer (with the queued `drag-gestures`).

## 8. Open questions for review

1. Glue by translation (content laid out taller by the top range) vs. overlay (content padded by the expanded bar, bar collapses over it, as iOS). Translation keeps the first item under the bar's edge at every frame; overlay allows translucent bars over content. Proposal: glue by default, `ScaffoldBase(contentUnderBars = true)` for the translucent style, where the bar's offset is applied to content's top padding without relayout (the scroller reads an offset at its start).
2. Should behaviors live in `crow-ui` core (neutral) with the Material catalogue names, or should core expose only the machine and Material name the presets? Proposal: core, since iOS and custom skins need the same five.
3. `EnterAlways` at the end of a list: with glue-by-translation, re-entering at the very end covers the last `range` px until the user scrolls on (CoordinatorLayout's behavior). Acceptable, or should the coordinator shorten the glued content at the end?
