# Design: gestural navigation, spatial transitions and adaptive panels

Status: **approved v1** (2026-11-25) — deep-dive synthesis of **Appyx 2.x** (`bumble-tech/appyx`, branch `2.x`), **Decompose** (`arkivanov/Decompose`), **Apple UIKit/SwiftUI**, and **Material 3 Predictive Back**, engineered for Crow's zero-recomposition layer engine (`crow-runtime`, `crow-motion`, `crow-router`, `crow-ui`).

## Decisions (approved 2026-11-25)

1. **Core stays strictly neutral (`checkCoreIndependence`):** all layer primitives (`cornerRadii`, `scrimAlpha`, `edgeShadowAlpha`, `rotationX/Y`, `cameraDistance`, `zIndex`), `BackEvent`, `DisplayCorners`, `SpatialTransition`, `NavGesture`, `SettlePolicy`, `PanelState`, and `TabSet` live neutrally in core (`crow-runtime`, `crow-router`, `crow-ui`). Skins (`crow-lens`, `crow-material3`) only alias presets and pick their own defaults (`crow-lens` defaults to `CupertinoSlideTransition` / glass-friendly motion; `crow-material3` defaults to `MaterialPredictiveTransition`).
2. **Clean pre-1.0 APIs (no deprecation bridges):** `BackPreview.progress(event: BackEvent)` and `BackDispatcher.gestureProgress(event: BackEvent)` replace the `Float`-only overloads directly.
3. **Standard Crow delivery:** landed on an isolated `agent/navigation-motion` worktree in phased commits with full unit/property tests, ABI dumps (`updateApi`), invariant checks, and release APK verification.

---

## 1. Prior art (direct code audit)

| System | Strengths Crow learns from | Trade-offs Crow avoids |
|---|---|---|
| **Appyx 2.x** (`appyx-interactions`, `appyx-components`) | Treats navigation as a **continuous, gesture-drivable spatial state machine** (`BackStackParallax` iOS slide with leading-edge shadow + black `ColorOverlay` scrim; `BackStack3D` showing `N` screens deep receding as you pull down; `CardsVisualisation` with touch-Y torque; `SpotlightStack3D` / `SpotlightSliderRotation`; continuous multi-segment scrubbing via `DragProgressController`; child-readable `LocalMotionProperties` / `HeroProgress`). | **Multi-class transition setup:** defining one transition takes 7+ classes (`TargetUiState`, `@MutableUiStateSpecs` KSP codegen, `BaseVisualisation`, `BackStackModel`, `Operation`, `GestureFactory`, `Node`/`ParentNode`). **Per-frame recomposition cost:** `Shadow`, `ColorOverlay`, `RoundedCorners`, and `RotationY` all use `Modifier.composed { renderValueFlow.collectAsState().value }`, triggering Compose recomposition and modifier allocation each frame. **Settle velocity reset:** `AnimatedProgressController.settle()` passes `cancelVelocity = true`, discarding finger velocity on release. **Broad horizontal drag capture:** `BackStackParallax.Gestures` grabs horizontal drags anywhere, which can conflict with horizontal scrollers/pagers. |
| **Decompose** (`decompose`, `extensions-compose`) | **Multi-shape navigation** over one engine (`ChildStack`, `ChildSlot`, `ChildPages`, `ChildPanels`, `ChildItems`). **Adaptive `ChildPanels`** (`SINGLE` ↔ `DUAL` ↔ `TRIPLE`) switches layouts on window resize without tearing down child instances. **3-state lifecycle** (`CREATED` / `STARTED` / `RESUMED`). **`BackEvent(progress, swipeEdge, touchX, touchY)`** + Android 12+ hardware bezel **`WindowInsets.getRoundedCorner`** matching in `AndroidPredictiveBackAnimatableV2`. Cross-platform `PredictiveBackGestureOverlay`. **Atomic arbitrary stack transforms** (`navigate { ... }`) with full-list identity diffing. **Crash-proof deserialization** and bidirectional web history. | **Explicit context threading:** `ComponentContext` is passed through every constructor alongside factories and `onOutput` callbacks. **Unique-config stack constraint:** pushing the same route twice (`Profile(1) → Followers → Profile(1)`) requires distinct keys (such as UUIDs). Uses `InstanceKeeper` for config changes, `Lifecycle.Callbacks`, custom `Value<T>`, and Bundle-backed `StateKeeper` (subject to Android's 1 MB Binder limit). Predictive back animators use `Modifier.composed` and non-lambda `graphicsLayer(...)` to work around Compose bug #877. |
| **Apple UIKit / SwiftUI** (`UINavigationController`, `UISheetPresentationController`) | The gold standard of tactile feel: 1:1 edge-swipe back, soft leading-edge drop shadow over a darkened (never alpha-washed) parallax screen, stacked modal card sheets matching physical bezel corner radii, velocity-projected commit/cancel (a quick flick at 12% distance commits), catchable mid-flight springs, and boundary rubber-banding. | Apple-only; custom interactive transitions (`UIViewControllerInteractiveTransitioning`) are verbose and imperative. |
| **Crow before this proposal** | Zero recomposition, `NavEntry.id` (duplicate routes work natively), layer-phase `NavTransition`, velocity-continuous analytic `Spring`, held pushes (`150 ms` transition hold), durable process-death `resultLauncher`, file-based `crow.routes`, and encrypted `Vault`. | Five concrete gaps: (1) `BackPreview.progress(fraction: Float)` in `Back.kt` drops `swipeEdge` and `touchY`. (2) `SlideOverTransition` in `Transitions.kt` dims via layer `alpha` instead of a scrim, and lacks leading-edge shadow & interactive swipe-back. (3) `LayerScope` lacks dynamic `cornerRadii`, `scrimAlpha`, `edgeShadowAlpha`, `rotationX/Y`, `cameraDistance`, and `zIndex`. (4) `NavHost` only exposes 1 covered screen (no `visibleDepth = N` card stacks), and `BackStack.set` only preserves matching prefixes. (5) No adaptive `Panels` (`Single`/`Dual`/`Triple`), no dynamic `TabSet` (`ChildItems`), no Forward history, and `BackStack.restore` uses unchecked casts. |

**Crow's design goals:**
1. **Zero recomposition and zero allocations per transition frame** — 100% hardware layer phase (`RenderNode` on Android).
2. **True physical continuity** — every gesture projects velocity on release, hands exact release velocity into Crow's analytic `Spring`, and is catchable mid-flight with zero discontinuity.
3. **Concise declarative DSL, zero KSP** — express transitions with a single pure layer-pose function and composable presets instead of multiple generated classes.
4. **Zero-teardown adaptivity** — resizing a window or unfolding a device between single-, dual-, and triple-pane layouts never destroys a mounted `Owner` or `StateHolder`.

---

## 2. Architecture overview

```mermaid
flowchart TD
    subgraph Core["Pure-JVM Core (crow-signals / crow-runtime / crow-router)"]
        BS["BackStack + transform() / bringToFront() / insertBelow()"]
        PS["PanelState (Single / Dual / Triple)"]
        TS["TabSet (Dynamic Keyed Workspace Items)"]
        BE["BackDispatcher + BackEvent (edge, touchXY, velocity)"]
        OW["Owner Visibility (Hidden / Visible / Focused)"]
        NT["NavTransition v2 (visibleDepth, seek(BackEvent), pose)"]
    end

    subgraph Motion["Physics & Gestures (crow-motion / crow-ui)"]
        SP["Analytic Spring + SettlePolicy (Velocity Projection)"]
        IG["InteractiveNavGesture (GestureZone + NestedScroll Handoff)"]
        LP["LocalNavProgress (Immediate-Lane Signal)"]
        SE["Seekable SharedElement + ContainerTransform"]
    end

    subgraph Render["Zero-Recomposition Layer Engine (crow-ui)"]
        LN["LNode Layer Props: cornerRadii, scrim, edgeShadow, rotX/Y, cameraDist, zIndex"]
        DC["DisplayCorners Signal (Hardware Bezel Radii)"]
    end

    BS --> NT
    PS --> NT
    TS --> OW
    BE --> NT
    IG --> SP
    SP --> NT
    NT --> LP
    NT --> SE
    NT --> LN
    DC --> LN
```

---

## 3. Layer-phase graphics primitives (`crow-ui`)

Extend `LayerScope` (`Modifier.kt`) and `LNode.setLayerProperties` (`LNode.kt`) with six neutral hardware-layer properties:

```kotlin
public class LayerScope internal constructor() {
    // Existing
    public var alpha: Float = 1f
    public var scaleX: Float = 1f
    public var scaleY: Float = 1f
    public var translationX: Float = 0f
    public var translationY: Float = 0f
    public var rotation: Float = 0f // rotationZ
    public var transformOriginX: Float = 0.5f
    public var transformOriginY: Float = 0.5f

    // New — all layer-phase, zero re-record, zero relayout
    public var rotationX: Float = 0f                // degrees (3D tilt / flip)
    public var rotationY: Float = 0f                // degrees (3D cube / coverflow / book)
    public var cameraDistance: Float = 8f           // density-normalized perspective depth
    public var cornerRadii: CornerRadii = CornerRadii.Zero // per-corner dynamic clip (px)
    public var scrimAlpha: Float = 0f               // opaque-preserving dim overlay (0..1)
    public var scrimColor: Int = 0xFF000000.toInt() // ARGB tint for scrim overlay
    public var shadowElevation: Float = 0f          // elevation shadow (px)
    public var edgeShadowAlpha: Float = 0f          // leading-edge gradient shadow (0..1)
    public var zIndex: Float = 0f                   // sibling draw-order override during motion
}
```

- **`scrimAlpha` / `scrimColor`:** replaces alpha-wash dimming so covered screens darken cleanly without bleeding what sits behind them, drawn in the host's layer pass with zero child re-recording.
- **`edgeShadowAlpha` + `shadowElevation`:** draws a soft leading-edge linear gradient shadow along a sliding screen's leading edge (24 dp wide, tapering smoothly) plus hardware elevation shadows for floating cards/sheets.
- **`cornerRadii` + `DisplayCorners` (`AppHost.displayCorners: Read<DisplayCorners>`):** on Android 12+, reads physical screen bezel radii via `WindowInsets.getRoundedCorner(POSITION_*)`; on older APIs defaults to `DisplayCorners.Zero`. Applied via `RenderNode.setOutline(Outline.setRoundRect(...))` + `clipToOutline` (zero re-record!).
- **`rotationX`, `rotationY`, `cameraDistance`:** mapped directly to `RenderNode.setRotationX/Y/CameraDistance` on Android.
- **`zIndex`:** sorts sibling draw order during layer-only frames without mutating `LNode` child lists.

---

## 4. Unified gestural transition engine (`NavTransition` v2)

### 4.1 Rich pure-JVM `BackEvent` (`crow.runtime.Back.kt`)

```kotlin
public enum class BackEdge { Start, End, Top, Bottom, None }

public data class BackEvent(
    /** Linear 0..1 progress tied 1:1 to finger displacement (never lags behind thumb). */
    public val progress: Float,
    /** Platform-eased progress when supplied by the OS (e.g. Android 14+ BackEvent.progress). */
    public val systemProgress: Float = progress,
    /** Edge where the gesture originated (resolved for RTL by the host). */
    public val edge: BackEdge = BackEdge.Start,
    /** Current pointer X in host pixels. */
    public val touchX: Float = 0f,
    /** Current pointer Y in host pixels. */
    public val touchY: Float = 0f,
    /** Initial touch-down X in host pixels. */
    public val startX: Float = 0f,
    /** Initial touch-down Y in host pixels. */
    public val startY: Float = 0f,
    /** Instantaneous smoothed pointer velocity along X (px/s). */
    public val velocityX: Float = 0f,
    /** Instantaneous smoothed pointer velocity along Y (px/s). */
    public val velocityY: Float = 0f,
)
```

`BackDispatcher.startGesture(event: BackEvent? = null)`, `BackDispatcher.gestureProgress(event: BackEvent)`, `BackPreview.progress(event: BackEvent)`, and `NavTransition.seek(region, change, modal, event: BackEvent)` carry the full event cleanly with no deprecated float shims.

### 4.2 Interactive navigation gestures (`NavGesture`)

- **`GestureZone`:** `Edge(width = 28.dp)`, `FullScreen`, or custom `GestureZone { x, y, w, h -> ... }`.
- **Nested scroll cooperation:** `Edge` touches claim priority immediately; `FullScreen` gestures cooperate with `NestedScrollConnection`, letting inner scrollers scroll normally and seamlessly handing off unconsumed overscroll at offset `0` into dragging the screen with zero finger lift.

### 4.3 Velocity-projected `SettlePolicy` & mid-flight catching

```kotlin
public data class SettlePolicy(
    public val distanceThreshold: Float = 0.38f,
    public val velocityThresholdDpPerSec: Float = 450f,
    public val projectionSeconds: Float = 0.12f,
    public val commitSpring: Spring = Spring(340.milliseconds, bounce = 0f),
    public val cancelSpring: Spring = Spring(300.milliseconds, bounce = 0f),
)
```

1. **Flick commit / flick cancel:** brisk flicks commit even at low travel; dragging past 50% and flicking back cancels cleanly.
2. **Zero velocity discontinuity:** release velocity feeds directly into `Animatable.snapTo(current, velocity)` → `animateTo(target, spring)`.
3. **Mid-flight catch:** touching down while a settle spring is moving grabs the screen at its live progress with zero jump.

### 4.4 Multi-depth visibility & declarative `spatialTransition { }` DSL

`NavTransition` exposes `visibleDepth: Int` (default `1`) and `gesture: NavGesture`. When `visibleDepth > 1`, `NavHost` renders the top `visibleDepth + 1` entries (with non-top entries inert and excluded from TalkBack) and supplies a continuous `depth: Float` coordinate (`0f` = active top, `1f..N` = covered behind, `-1f..0f` = entering/exiting):

```kotlin
public fun StackedCardsTransition(
    visibleDepth: Int = 3,
    cardCornerDp: Float = 16f,
    stepOffsetDp: Float = 14f,
    stepScale: Float = 0.055f,
    spring: Spring = Spring(380.milliseconds),
): NavTransition = spatialTransition(
    visibleDepth = visibleDepth,
    spring = spring,
    gesture = NavGesture.Drag(Orientation.Vertical, zone = GestureZone.FullScreen, cooperateWithScroll = true),
) { p ->
    val cornerPx = cardCornerDp * p.density
    if (p.depth < 0f) {
        translationY = -p.depth * p.heightPx
        cornerRadii = CornerRadii.uniform(cornerPx)
        shadowElevation = 24f * p.density
        zIndex = 10f
    } else {
        val d = p.depth
        scale = (1f - d * stepScale).coerceAtLeast(0.82f)
        transformOriginY = 0f
        translationY = -d * stepOffsetDp * p.density
        cornerRadii = lerp(p.displayCorners, CornerRadii.uniform(cornerPx), d.coerceIn(0f, 1f))
        scrimAlpha = (d * 0.14f).coerceIn(0f, 0.45f)
        alpha = (1f - (d - (visibleDepth - 1)).coerceAtLeast(0f)).coerceIn(0f, 1f)
        zIndex = -d
    }
}
```

### 4.5 Child-readable transition progress, seekable shared elements & per-route pairing

- **`navDepth(): Read<Float>`:** immediate-lane signal read inside `Modifier.graphicsLayer { ... }` so app bar titles, FABs, and hero views choreograph with the transition at 0 recompositions.
- **Seekable `sharedElement` & `ContainerTransformNavTransition`:** matched `Modifier.sharedElement(key)` flights scale uniformly with a centered crop (`s = max(rect.w / w, rect.h / h)`) inside a morphing rounded clip and seek interactively with `BackEvent.progress`; `Modifier.sharedContainer(key, cornerRadius)` + `ContainerTransformNavTransition` morphs a card into a full screen in one zero-allocation overlay pass — scaling both source and arriving content uniformly to container width (never stretching), interpolating corner radii from the card's radius to physical `DisplayCorners`, fading the arriving screen in over `[0, fadeEnd]` (`FADE_MODE_IN`) over a stationary scrim-dimmed screen, and re-resolving live source bounds on pop and predictive back (see [CONTAINER-TRANSFORM.md](CONTAINER-TRANSFORM.md)).
- **Per-route & per-pair transitions:** `routeConfig { transition = ... }`, `router.push(route, transition = ...)`, and `NavHost(transition = { from, to -> ... })`.

---

## 5. Signature built-in transitions catalogue

All presets live neutrally in `crow-ui`; skins alias and choose defaults:
- **`CupertinoSlideTransition`** (default in `crow-lens`): full-width slide, 24 dp leading-edge shadow, 30% covered parallax, 18% black scrim (never alpha wash), RTL-mirrored, start-edge swipe + velocity projection.
- **`MaterialPredictiveTransition`** (default in `crow-material3`): authentic M3 predictive back using `BackEvent(progress, edge, touchY)` + physical `DisplayCorners` bezel matching, 0.90× scale, edge-aware X shift, touchY vertical tracking, 25% underlying scrim.
- **`StackedCardsTransition`**: `visibleDepth = 3` receding stacked deck with scroll-cooperating pull-down dismiss.
- **`ContainerTransformNavTransition`**: single-overlay uniform-scale card-to-screen container morph (`Modifier.sharedContainer(key, cornerRadius)`) with rounded-clip interpolation to `DisplayCorners`, `FADE_MODE_IN`, and seekable live-source predictive back.
- **`Cube3DTransition`** & **`DepthZoomTransition`**: 3D perspective (`rotationY` + `cameraDistance`) and Z-depth zoom spatial presets.
- **`CardDeck` (`DeckState<T>`)**: standalone swipeable card deck component with touch-Y torque, directional commit, and spring undo.

---

## 6. Structural navigation upgrades (from Decompose)

1. **Adaptive Multi-Pane Navigation (`PanelState`, `PanelsHost`, `@SplitLayout`):** Main (required) / Detail (optional) / Extra (optional) with reactive `PanelMode` (`Single`, `Dual`, `Triple`). Switching modes on window resize or fold/unfold **never destroys or remounts** any panel's `Owner` or `StateHolder`. Mode-aware `BackDispatcher` pops `Extra → Detail → Main` with predictive back in `Single` mode and respects side-by-side panes in `Dual`/`Triple`.
2. **Atomic Arbitrary Stack Transforms & Hardened Restoration (`BackStack`):**
   - `BackStack.transform { entries -> ... }` preserves surviving `NavEntry` instances (`Owner`, `StateHolder`, saved-state prefix) regardless of index changes (reordering or inserting parents beneath an active screen), while preserving `NavEntry.id` so duplicate routes still work natively.
   - `BackStack.bringToFront(predicate, create)` and `BackStack.insertBelow(anchor, route)` built directly on `transform`.
   - Hardened `BackStack.restore` and `Router.restore` catch corrupt/schema-drifted entries per-entry and report via optional `onRestoreError`, guaranteeing app updates never boot-loop.
3. **Three-State Visibility (`Hidden` / `Visible` / `Focused`):** Reactive `routeVisibility()` distinguishing covered/dormant screens (`Hidden`), visible-but-unfocused screens behind sheets or in unfocused multi-window panes (`Visible`), and the interactive focused destination (`Focused`).
4. **Dynamic Keyed Tabs (`TabSet<K, R>`) & Forward History:** Dynamic user-opened tabs/documents with per-item `Owner` and `Visibility` for tablets and multi-document Android apps, plus opt-in `forwardHistory`.
5. **Pure Headless Flow Testing (`TestNavRuntime`):** Zero-UI pure-JVM harness in `:crow-ui-test` (kept out of production `crow-runtime`) driving `Router`, `BackStack`, `PanelState`, `TabSet`, `@Scoped(Screen::class) StateHolder`s, `BackEvent` sequences, and `simulateProcessDeath()`.

---

## 7. What Crow explicitly rejects

| Pattern | Verdict | Reason |
|---|---|---|
| Appyx `Node`/`ParentNode` RIBs tree & 7-class KSP transitions | **Reject** | `@Ui` + `Owner` + `crow-inject` + `spatialTransition { }` deliver more power with a fraction of the code. |
| Appyx `Modifier.composed { flow.collectAsState() }` per property | **Reject** | Defeats zero-recomposition; every property writes to hardware layers. |
| Appyx `cancelVelocity = true` on settle | **Reject** | Breaks physical continuity; analytic springs inherit exact release velocity. |
| Decompose `ComponentContext` constructor plumbing | **Reject** | `Owner` + ambient `Context` + `@Inject @Ui` eliminate manual plumbing. |
| Decompose unique-configuration stack rule | **Reject** | `NavEntry.id` natively supports duplicate routes. |
| Decompose `InstanceKeeper`, `Value<T>`, `Lifecycle.Callbacks`, Binder-only `StateKeeper` | **Reject** | Superseded by `StateHolder`, `crow-signals`, `effect`/`onCleanup`, and `Vault`. |

---

## 8. Phased rollout plan

| Phase | Scope | Modules |
|---|---|---|
| **Phase A — Core Primitives & Hardening** | Pure-JVM `BackEvent` + `BackEdge` in `BackDispatcher`/`BackPreview`/`NavTransition`; `DisplayCorners` on `AppHost` (Android 12+ hardware bezel radii); `LNode` layer extensions (`cornerRadii`, `scrimAlpha`/`scrimColor`, `edgeShadowAlpha`, `shadowElevation`, `rotationX/Y`, `cameraDistance`, `zIndex`); `BackStack.transform` / `bringToFront` / `insertBelow`; crash-proof `BackStack.restore` & `Router.restore`. | `crow-runtime`, `crow-router`, `crow-ui` |
| **Phase B — Gestural Spatial Engine & Signature Transitions** | `visibleDepth` in `NavHost`; `spatialTransition { }` DSL; `NavGesture` (`GestureZone` + `NestedScrollConnection` handoff); `SettlePolicy` velocity projection + mid-flight catch; `navDepth()`; seekable `sharedElement` + `ContainerTransformTransition`; presets (`CupertinoSlide`, `MaterialPredictive`, `StackedCards`, `Cube3D`, `DepthZoom`, `CardDeck`); per-route & per-pair transition resolution; `crow-lens` / `crow-material3` defaults. | `crow-runtime`, `crow-motion`, `crow-router`, `crow-ui`, `crow-lens`, `crow-material3` |
| **Phase C — Adaptive Panels, Tabs & Forward History** | `PanelState` + `PanelsHost` + `@SplitLayout`; `Visibility` (`Hidden`/`Visible`/`Focused`); `TabSet`; bidirectional Forward history; `TestNavRuntime` (`:crow-ui-test`). | `crow-runtime`, `crow-router`, `build-logic`, `crow-ui`, `crow-ui-test`, `crow-inject` |
