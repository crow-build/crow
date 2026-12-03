# Proposal: 0.1.1 UI & DX Fixes

Status: **design proposal** (2026-12-03, Lane C1). Review by maintainer; decisions by founder; implementation follows in separate lanes.

**Maintainer review (2026-12-03):** line references and the spike results spot-checked against main 299e60a3; two corrections. (1) `Router.dismiss()` closing every modal is documented behavior ("the end of a modal flow", `Router.kt:234`); the bug is that the `crow-navigation` skill's sheet bridge uses it for one sheet. `routeSheetState` finishing only its own entry is the fix either way. (2) `focusController()` is already documented on the site (`ui/text-and-input.mdx:137,192`, `ui/insets-and-keyboard.mdx:107`); what's missing is the skills and the Compose map, so §4 is a skill and from-compose edit.

Six UI developer-experience items raised by the first real 0.1.0 apps (`docs/ROADMAP.md` 0.1.1 bullets): sheet presentation in `RouterHost`, `fillMaxSize()`/`fillMaxHeight()` in a bounded `Column`, FIR check for reactive reads in `@Once` arguments, `clearFocus()`, `TabSpec`/`LocalProcessHost` nullability, and the docs site's Recipes page.

---

## 1. Sheet presenter for `RouterHost`

### 1.1 Problem (with evidence)

Every app presenting `Presentation.Sheet` routes in `RouterHost` has to hand-write the same `SheetState` + `effect({ sheetState.isVisible })` + `router.dismiss()` bridge (`.agents/skills/crow-navigation/SKILL.md:66`). Even with that boilerplate, **both directions are broken today**:

1. **User-driven dismiss over-pops stacked modals.** `Router.dismiss()` (`crow-router/src/main/kotlin/crow/router/Router.kt:237-243`) pops from the *first* `ModalPageNode` on `router.root`, closing every stacked sheet/dialog at once instead of just the dismissed sheet (`RouterHost`'s own back handler uses `router.root.popTo(inclusive = true) { it === node }` at `RouterHost.kt:167`, and `NavEntry.finish()` at `crow-runtime/src/main/kotlin/crow/runtime/Navigation.kt:72-74` pops only that entry idempotently).
2. **Programmatic router pops never animate the sheet out.** When `router.back()`, `router.dismiss()`, or a reactive `guard` removes a `ModalPageNode`, `NavHost.reconcile()` (`Navigation.kt:885-922`) either:
   - disposes the entry immediately when `transition == null` → `Overlay`'s `onCleanup` calls `entry.unmount()` (`crow-ui/src/main/kotlin/crow/ui/Overlays.kt:380-383`) and the sheet vanishes in 1 frame; or
   - creates an exit ghost and runs `changeTransition.animate(m.region, ScreenChange.Exit, modal = true)` (`Navigation.kt:891-917`) on `m.region` — which is **empty**, because `SheetBase`'s `Overlay` mounts into `host.overlayLayerRoot` (`Overlays.kt:363-369, 735`). Meanwhile `m.owner.setActive(false)` pauses `effect { }` (`crow-signals/src/main/kotlin/crow/signals/Runtime.kt:275`), `SheetState.hide()` is never called, and `OverlayEntry.isBlocking` (`Overlays.kt:660-661`) keeps the screen below covered until `SlideNavTransition` finishes on the empty region and snaps the sheet out.

**Spike verified:** A throwaway Robolectric test (`DesignUi011SpikeTest.routerPopSnapsSheetOverlayWithoutExitAnimationToday`) confirmed both cases: with `transition = null`, `router.back()` removed `"Sheet Body"` in 1 frame; with `transition = SlideNavTransition()`, 1 frame after `router.back()` the overlay dump showed `"Sheet Body"` still frozen at `y = 422` (`844 * 0.5`, `SheetDetent.Medium`) with both the sheet and `"Home"` underneath marked `inert`, then snapping out on settle.

### 1.2 Options

| Option | Where shared piece lives | Trade-offs |
|---|---|---|
| **A. Core route-exit hook + `routeSheetState()` behavior + thin DS presenters (Recommended)** | `crow-runtime` (pure JVM `onRouteExit` hook on `NavHost` entry), `crow-ui` (`routeSheetState` behavior; `crow-ui` already has `api(project(":crow-router"))` at `crow-ui/build.gradle.kts:44`), one-line `@Ui` presenters in `crow-lens` and `crow-material3`. | Both directions animate cleanly; works with `transition = null` and `SlideNavTransition`; zero cross-DS dependency; pure-JVM `crow-router` and `crow-runtime` stay pure JVM (`checkCorePurity`); same `onRouteExit` hook later covers `Presentation.Dialog` (`DialogBase`) too. Small additive hook in `crow-runtime`. |
| **B. Delay stack removal inside `Router` until the sheet finishes hiding** | `crow-router` (`Router` pending-dismiss queue). | `router.current` lies for ~350 ms after `router.back()` / `router.dismiss()`, breaking guards, tests, and back-to-back navigation (`router.dismiss(); router.push(Next)`). `crow-router` still cannot import `SheetState` (JVM vs Android). |
| **C. Design-system-only wrapper (`effect` + `entry.finish()`) with no `NavHost` exit hook** | `crow-lens` and `crow-material3` only (duplicated bridge). | Fixes user drag/scrim/back dismiss, but programmatic `router.back()` / `router.dismiss()` / guard denial still freezes or snaps the sheet out without animating. |

### 1.3 Recommendation & API sketch

Choose **Option A**.

1. **`crow-runtime` (pure JVM, `Navigation.kt`):** Add a single-purpose exit-ownership hook for the current `NavHost` entry so overlay-backed modal routes can drive their own exit ghost:
   ```kotlin
   /**
    * Claims the exit animation of the enclosing [NavHost] entry (for overlay-backed modal routes
    * such as sheets and dialogs). When the entry leaves the stack, [NavHost] keeps it as an inert
    * exit ghost and invokes [exit] instead of running `NavTransition.animate` on its empty region;
    * calling `done()` disposes the entry.
    */
   public fun onRouteExit(exit: (done: () -> Unit) -> Unit)
   ```
   In `NavHost.reconcile()` (`Navigation.kt:891`): if `m.exitHandler != null` (even when `changeTransition == null`), add `m` to `ghosts`, mark `m.region.setInert(true)` and `m.owner.setActive(false)`, and invoke `m.exitHandler { if (ghosts.remove(m)) { m.dispose(); region.removeChild(m.region) } }`. In `Overlays.kt:660-661`, update `OverlayEntry.isBlocking` to also require `!siteInert` so the screen underneath becomes interactive immediately as the sheet slides away.

2. **`crow-ui` (core behavior, `Sheet.kt`):** One primitive that owns the two-way sync using `currentEntry()`, `renderEffect` (runs even while an exiting ghost's owner is inactive, unlike `effect`), and `onRouteExit`:
   ```kotlin
   /**
    * Creates and shows a [SheetState] synchronized with the enclosing [NavHost]/[RouterHost] entry:
    * dismissing by drag, scrim tap, Escape, or back pops only this entry once hidden; popping the
    * route programmatically slides the sheet down before disposing the entry.
    */
   public fun routeSheetState(
       detents: List<SheetDetent> = listOf(SheetDetent.Medium, SheetDetent.Large),
       dismissible: Boolean = true,
   ): SheetState
   ```
   Lifecycle inside `routeSheetState`:
   - `val entry = currentEntry()`; create `SheetState(detents, dismissible)` and call `state.show()`.
   - Track `var exitDone: (() -> Unit)? = null`.
   - `renderEffect({ state.isVisible }) { visible, prev -> if (!visible) { exitDone?.let { exitDone = null; it() } ?: if (prev == true && untrack { entry.isInStack }) entry.finish() } }`.
   - `onRouteExit { done -> if (!untrack { state.isVisible }) done() else { exitDone = done; state.hide() } }`.
   - Note on `SheetBase` back layer: `Overlay`'s back handler runs at `OverlayTier.SheetOrDialog` (`Overlays.kt:734`, `1L shl 48`), above `RouterHost`'s `MODAL_BACK_LAYER` (`1L`, `RouterHost.kt:211`), so predictive back already sinks the sheet via `overlay.backProgress` and commits through `onDismissRequest = { state.hide() }`.
   - Note on pop-before-first-layout: before anchors exist (`windowHeight == 0f`), `state.hide()` clears `pending = null` (`Sheet.kt:140`), making `state.isVisible` `false` synchronously so `done()` runs immediately with zero leaked ghost.

3. **Design systems (independent, zero cross-DS dependency):**
   - `crow-lens` (`crow/lens/Navigation.kt`):
     ```kotlin
     @Ui
     public fun LensSheetPresenter(
         @Once detents: List<SheetDetent> = listOf(SheetDetent.Medium, SheetDetent.Large),
         @Once dismissible: Boolean = true,
         @Once showGrabber: Boolean = true,
         @Once content: @Ui () -> Unit,
     ) {
         val state = routeSheetState(detents, dismissible)
         Sheet(state = state, onDismissRequest = { state.hide() }, showGrabber = showGrabber, content = content)
     }
     ```
   - `crow-material3` (`crow/material3/BottomSheets.kt`):
     ```kotlin
     @Ui
     public fun ModalBottomSheetPresenter(
         @Once detents: List<SheetDetent> = listOf(SheetDetent.Medium, SheetDetent.Large),
         @Once dismissible: Boolean = true,
         @Once dragHandle: (@Ui () -> Unit)? = { BottomSheetDefaults.DragHandle() },
         @Once content: @Ui () -> Unit,
     ) {
         val state = routeSheetState(detents, dismissible)
         ModalBottomSheet(onDismissRequest = { state.hide() }, sheetState = state, dragHandle = dragHandle, content = content)
     }
     ```
   - Call site in `RouterHost`:
     ```kotlin
     RouterHost(router, present = { p, content ->
         when (p) {
             Presentation.Sheet -> LensSheetPresenter(content = content)
             else -> content()
         }
     })
     ```
   - **Why a `@Ui` fun instead of returning a `@Ui (...) -> Unit` factory lambda:** `crow-compiler` lowers `@Ui` lambdas passed directly to function calls, not `@Ui` lambdas returned as values (`crow-router/src/main/kotlin/crow/router/Routes.kt:14-15`).
   - **Comparison with Compose:** Compose Navigation 2.x required `accompanist-navigation-material`'s `BottomSheetNavigator`; Navigation 3 uses a `SceneStrategy` / `DialogSceneStrategy`. Crow's `RouterHost(present = …)` + `routeSheetState()` matches Navigation 3's separation of stack state from presentation chrome while staying 100% signal-driven and keeping `crow-router` pure JVM.

### 1.4 Test plan (fails first)

1. **`crow-runtime` (`NavHostTest`):** Entry calling `onRouteExit { done -> savedDone = done }` stays alive as an inert ghost after `stack.pop()` even when `transition = null`, and disposes once `savedDone()` runs; disposing `NavHost` mid-exit cleans up the ghost with zero `subscriberCount` leaks.
2. **`crow-ui` (`SheetRouteTest`, headless):**
   - Dragging down / tapping scrim / pressing back animates `SheetBase` to hidden and pops *only* that sheet entry (a lower modal stays on `router.root`).
   - Calling `router.back()` or `router.dismiss()` starts `state.hide()`, moves the sheet downward across frames (`y` increases toward `windowHeight`), unblocks the screen below, and disposes the entry when settled.
   - Pushing and immediately calling `router.back()` before layout disposes synchronously without leaking a ghost.
3. **`crow-lens` & `crow-material3`:** One headless test each for `LensSheetPresenter` and `ModalBottomSheetPresenter` through `RouterHost`.

### 1.5 Risks & effort

- **Risks:** If a custom `onRouteExit` implementation forgets to call `done()`, the ghost stays until `NavHost` disposes (document clearly in KDoc; `routeSheetState` guarantees `done()` on `isVisible == false` and on `onCleanup`).
- **Effort:** **S–M** (~30 lines in `crow-runtime`, ~30 lines in `crow-ui`, ~15 lines each in `crow-lens` / `crow-material3`, plus tests and `gradle updateApi`).

---

## 2. `fillMaxSize()` / `fillMaxHeight()` in a bounded `Column`

### 2.1 Problem (with evidence)

In a bounded `Column` (e.g. `Column(Modifier.fillMaxSize()) { Header(); LazyColumn(Modifier.fillMaxSize()) }`), an unweighted child with `Modifier.fillMaxSize()` or `Modifier.fillMaxHeight()`:

1. **Gets `0 px` height (or wraps content)** for ordinary containers: `measureColumn` (`crow-ui/src/main/kotlin/crow/ui/node/LNode.kt:4235-4275`) measures every unweighted child with `c.measure(maxWidth, INFINITE)` (`LNode.kt:4253`). Inside `measureBox` (`LNode.kt:4078`) and `measureChain` (`LNode.kt:3814`), `height == FILL` only applies when `maxHeight != INFINITE`.
2. **Crashes scrollable children:** `LazyListNode.measureContent` (`crow-ui/src/main/kotlin/crow/ui/node/LazyListNode.kt:123-125`) throws `IllegalStateException("A lazy list needs a bounded height: give it a size, fillMaxSize() or weight()")` — even though its own error message recommends `fillMaxSize()`! `VerticalScroll` crashes similarly at `LNode.kt:3658-3660`.
3. **Asymmetry with `Row`:** `measureRow` (`LNode.kt:4300-4303`) already passes `if (maxWidth == INFINITE) INFINITE else max(0, maxWidth - used)` to unweighted children, so `Row(Modifier.fillMaxWidth()) { Icon(); Box(Modifier.fillMaxWidth()) }` already fills remaining width.

**Spike verified:** `DesignUi011SpikeTest.boundedColumnFillMaxSizeRepro` confirmed:
- `Column(Modifier.fillMaxSize()) { Box(height=50.dp); Box(Modifier.fillMaxSize()) }` → child height is **`0` px**.
- `Column(Modifier.fillMaxSize()) { Box(height=50.dp); LazyColumn(Modifier.fillMaxSize()) }` → throws **`IllegalStateException: A lazy list needs a bounded height: give it a size, fillMaxSize() or weight()`**.

### 2.2 The incremental relayout invariant (`LNode.kt:4101-4184`)

`LNode` maintains an **O(k) incremental linear layout fast path** (`remeasureDirtyChildren`, `LNode.kt:4143-4184`) for `isLinear` containers (`COLUMN` and `SCROLL`, `LNode.kt:4107-4108`):
- When a child invalidates layout, its parent `Column` adds only that child to `ext.dirtyChildren` while keeping `F_CHILDREN_CLEAN = true` (`LNode.kt:4129-4140`).
- On the next measure with `sameConstraints`, `remeasureDirtyChildren` re-measures **only** `dirtyChildren` with `c.measure(innerMaxW, INFINITE)` (`LNode.kt:4175`). If none changed `(measuredWidth, measuredHeight)`, nothing else moves and `remeasureDirtyChildren` returns `true` without touching the other `N - k` children (turning a 1-row edit in a 1,000-row column into 1 visit, `LNode.kt:4103-4105`).
- The shortcut explicitly **bails out (`return false`)** whenever `has(F_WEIGHTED_CHILDREN)` is `true` (`LNode.kt:4154`), because weighted children depend on every sibling's height to compute `remaining = max(0, maxHeight - used)`.
- Passing `INFINITE` to unweighted children keeps every unweighted child's constraint independent of sibling heights, preserving the O(k) invariant for unweighted columns.

### 2.3 Options

| Option | Semantics in bounded `Column` | Cost to incremental relayout | Compose parity |
|---|---|---|---|
| **A. Treat unweighted `fillMaxHeight()`/`fillMaxSize()` as implicit `weight(1f)` in pass 2 (Recommended)** | When `maxHeight != INFINITE` and `c.weight == 0f` and `c.fillsMaxHeight()`, defer `c` to pass 2 with effective weight `1f` (gets `remaining` height). Unbounded `Column` (inside `VerticalScroll`) unchanged (`fillMaxHeight()` stays wrap). | **Zero cost** for every column without filling children (including the 1,000-row column benchmark): `F_WEIGHTED_CHILDREN` stays `false`, O(k) fast path untouched. Columns *with* a filling child set `F_WEIGHTED_CHILDREN = true` (same as `weight(1f)` today); screen-level layout columns have 2–5 children and clean siblings still hit `LNode.kt:3669`'s `sameConstraints` cache in O(1). | Matches Compose for `Column { Header(); LazyColumn(Modifier.fillMaxSize()) }`. **Better** than Compose for `Column { Header(); LazyColumn(Modifier.fillMaxSize()); Footer() }` (Compose squishes `Footer` to 0 px; implicit `weight(1f)` measures `Footer` first and gives `LazyColumn` the middle!). Differs from Compose if someone mixes `fillMaxHeight()` + `weight(1f)` (splits 50/50 instead of starving `weight(1f)` to 0 px). |
| **B. Sequential bounded `max(0, maxHeight - used)` for all unweighted children (exact Compose)** | Pass `max(0, maxHeight - used)` to every unweighted child in pass 1 (like `measureRow`, `LNode.kt:4301`). | Must pass `c.lastMaxHeight` (`LNode.kt:124`) in `remeasureDirtyChildren` instead of `INFINITE`; still O(k) when dirty child keeps same height, but any non-scrolling bounded column whose children exceed `maxHeight` now **clips/squishes** trailing children to 0 px — a silent breaking change for existing Crow tests/screens, AND `LazyColumn(fillMaxSize()); Footer()` still squishes `Footer` to 0 px. | 100% Compose-identical (including Compose's `Footer`-squishing footgun). |
| **C. Keep `measureColumn` unchanged + runtime dev warning suggesting `weight(1f)`** | No layout change; log a warning when `c.fillsMaxHeight()` in a bounded `Column`. | Zero layout change. | Poor DX: `Column { Header(); LazyColumn(Modifier.fillMaxSize()) }` still crashes on day 1, contradicting `LazyListNode.kt:124`'s own message. |

### 2.4 Recommendation & implementation sketch

Choose **Option A**: treat unweighted children that fill height in a bounded `Column` as implicit `weight(1f)` in pass 2.

```kotlin
// On LNode (internal helper):
private fun fillsMaxHeight(): Boolean {
    val chain = ext?.layoutChain ?: return height == FILL
    for (i in 0 until chain.size) {
        when (val op = chain[i]) {
            is LayoutOp.Size -> when {
                op.height == FILL -> return true
                op.height >= 0 -> return false
            }
            is LayoutOp.DynamicSize -> when {
                op.height == FILL -> return true
                op.height >= 0 -> return false
            }
            is LayoutOp.RequiredSize -> if (op.height >= 0) return false
            is LayoutOp.SizeIn ->
                if (op.maxHeight != UNSPECIFIED && op.maxHeight != INFINITE) return false
            else -> Unit // Pad / DynamicPad only subtract from maxH; outer fill still applies
        }
    }
    return false
}

private fun effectiveColumnWeight(child: LNode, maxHeight: Int): Float =
    when {
        maxHeight == INFINITE || child.isExcludedFromArrangement -> 0f
        child.weight > 0f -> child.weight
        child.fillsMaxHeight() -> 1f
        else -> 0f
    }
```

Use `effectiveColumnWeight(c, maxHeight)` in `measureColumn` (`LNode.kt:4249, 4262`) and consistently in `intrinsicColumnWidth` (`LNode.kt:4685, 4694, 4702`). Also check `fillsWeightedHeight` (`LNode.kt:4090`): no change needed because the child already has `height == FILL` (and `maxHeight != INFINITE` in pass 2), so `measureBox` (`LNode.kt:4078`) and `measureChain` (`LNode.kt:3814`) naturally fill the pass-2 share.

Note: `fillMaxHeight()` has no `fraction` overload in Crow (`Modifier.kt:427, 432`), so there is no partial-fraction ambiguity. Document the intentional improvement over Compose (`Footer` after `fillMaxSize()` is preserved instead of squished to 0 px) in `Modifier.fillMaxSize`/`fillMaxHeight` KDoc and `site/content/docs/ui/layout.mdx`.

### 2.5 Test plan (fails first)

1. `Column(Modifier.fillMaxSize()) { Header(50.dp); Box(Modifier.fillMaxSize()) }` in 300×400 dp → child height is `350` px (currently fails: `0` px).
2. `Column(Modifier.fillMaxSize()) { Header(50.dp); LazyColumn(Modifier.fillMaxSize()) { ... } }` → mounts and scrolls in `350` px without throwing (currently crashes at `LazyListNode.kt:123`).
3. `Column(Modifier.fillMaxSize()) { Header(50.dp); Box(Modifier.padding(8.dp).fillMaxSize()); Footer(40.dp) }` → `layoutChain` child gets `310` px, `Footer` gets `40` px.
4. `VerticalScroll(Modifier.fillMaxSize()) { Column { Box(Modifier.fillMaxSize()) { Text("hi") } } }` → unbounded `Column` still wraps content (`height == text height`).
5. Regression: incremental relayout test on an unweighted 100-child `Column` asserts `F_WEIGHTED_CHILDREN == false` and only the dirty child is re-measured.
6. Run full `:crow-ui:testReleaseUnitTest`, `:crow-lens:testReleaseUnitTest`, `:crow-material3:testReleaseUnitTest` to verify zero existing screens depended on `fillMaxSize()` collapsing to 0 px in a bounded `Column`.

### 2.6 Risks & effort

- **Risks:** Low. Any existing screen that accidentally wrote `Modifier.fillMaxSize()` on a child inside a bounded `Column` will now actually fill the remaining height (which was almost certainly the author's intent; audit existing snapshot tests during implementation).
- **Effort:** **S** (~25 lines in `LNode.kt` + unit tests).

---

## 3. FIR diagnostic for reactive reads in `@Once` parameters (`CR1005`)

### 3.1 Problem (with evidence)

`CrowFirCheckers.kt` checks bare reactive reads in local `val` initializers (`CR1001`, `CrowFirCheckers.kt:80, 391-399`), signal writes in `@Ui` bodies (`CR1002`, `:83`), `@Ui` lambdas in fields (`CR1003`, `:88`), and `return` in reactive branches (`CR1004`, `:95`, reported by IR).

It does **not** check reactive reads passed directly to an `@Once` parameter of a `@Ui` or `@Props` call:
- `Button(onClick = ..., style = if (selected) SelectedStyle else IdleStyle)` (`crow-material3/Buttons.kt:108`: `@Once style: Style`)
- `Button(onClick = ..., variant = if (selected) ButtonVariant.Default else ButtonVariant.Outline)` (`crow-lens/Buttons.kt:155`: `@Once variant: ButtonVariant`)
- `Box(if (selected) Modifier.background(Blue) else Modifier.background(Gray))` (`crow-ui/Components.kt:675`: `@Once modifier: Modifier`)
- `Box(Modifier.style(if (selected) StyleA else StyleB))` (`Modifier.style` is not `@Props` at `crow-ui/src/main/kotlin/crow/style/Style.kt:429`, inside `@Once modifier`)
- `Box(Modifier.border(width = if (focused) 2.dp else 1.dp, color = borderCol))` (`Modifier.border` is `@Props`, yet `width` is `@Once` at `Modifier.kt:1517`!)

All five compile cleanly and **silently freeze** at mount-time values because `UiScopeLowering` does not wrap `@Once` parameters (or `@Props`-carrier parameters like `Modifier`, `UiScopeLowering.kt:454-466`) in live `Prop` getters. Meanwhile `CrowFirCheckers.kt:286` currently short-circuits the entire `FirFunctionCall` when `callee.hasAnnotation(CrowIds.Props)` without checking whether the specific argument maps to an `@Once` parameter like `Modifier.border(@Once width, ...)`.

### 3.2 Options

| Option | What it flags | Trade-offs |
|---|---|---|
| **A. General `@Once` argument checker (`CR1005` error) reusing `reactiveSource()` (Recommended)** | Any bare reactive read (local signal/derived, `Read.value`, or live `@Ui` prop) inside an argument mapped to an `@Once` parameter (or `@Props`-carrier parameter like `Modifier`) of a `@Ui` / `@Props` call in `Position.UiBody`, outside `@Props` live arguments, non-inline lambdas, `@Ui` lambdas, and `untrack { }`. | Catches conditional `Style`, `ButtonVariant`, `Modifier`, `Modifier.style(...)`, `Modifier.padding(if ...)`, `Modifier.border(width = ...)`, `Text(fontWeight = ...)`, AND `val s by { ... }; Button(style = s)` with **zero `crow-ui` class coupling** in pure-JVM `crow-compiler`. Escape hatch is identical to `CR1001`: `untrack { ... }`. |
| **B. Style-only syntactic check (`if`/`when` producing `Style`/`Modifier`)** | Only `FirWhenExpression` passed to `@Once` params typed `crow.style.Style` or `crow.ui.Modifier`. | Couples `crow-compiler` (`CrowIds`, `CrowFirCheckers.kt:149-181`) to `crow-ui` type names; misses `ButtonVariant`, `Shape`, `Dp`, `FontWeight`, and `val s by { ... }; Button(style = s)`. |
| **C. Ship Option A as a FIR warning (`CR30xx`) instead of an error (`CR1005`)** | Same detection as Option A, warning severity. | Lower migration friction if any app intentionally snapshots a signal into an `@Once` param without `untrack { }`, but inconsistent with `CR1001` (which is already an error for the exact same bug one line earlier in a `val`) and easy for agents/humans to ignore. |

### 3.3 Recommendation & FIR design

Choose **Option A**: add **`CR1005_REACTIVE_READ_IN_ONCE_ARG`** as a compile error right next to `CR1001`–`CR1004` (`CrowFirCheckers.kt:95`).

**Exact detection rule** (extending `position()` in `CrowFirCheckers.kt:252-297` into a single pass shared by `CR1001` and `CR1005`):
1. In `FirPropertyAccessExpressionChecker`, compute `val source = context.reactiveSource(expression) ?: return` (`CrowFirCheckers.kt:331-373`).
2. Walk `containingElements` upward tracking the immediate child expression `argNode` (just as `isUiLambda` already does at `CrowFirCheckers.kt:209-248`):
   - `FirAnonymousFunction`:
     - If `isUiLambda(el, i)` → stop: we are in a `@Ui` body. Report `CR1001` if `inVal`, else `CR1005` if `onceParam != null`.
     - If `el.inlineStatus != InlineStatus.Inline` → stop: live/deferred lambda (`onClick`, `graphicsLayer { }`, `style { background { ... } }`), **not flagged**.
   - `FirProperty`: same as today (`inVal = true` for non-delegated local `val`; delegates like `by signal(...)` or `by { ... }` return `Elsewhere`).
   - `FirFunctionCall`:
     - `untrack` / `untrackOr` / `getterIntrinsics` → stop, **not flagged**.
     - Resolve `param` for `argNode` in `el.resolvedArgumentMapping` (unwrapping `FirWrappedArgumentExpression`).
     - If `callee` is `@Ui` or `@Props` and `param != null`:
       - If `param.hasAnnotation(CrowIds.Once)` or `isPropsCarrier(param.returnType)` (e.g. `Modifier`, `UiScopeLowering.kt:465`): record `onceParam = param.name.asString()` (innermost wins) and keep walking up to verify we are in a `@Ui` body and not inside an outer non-inline lambda or `untrack`.
       - Else if `isLivePropParam(callee, param)` (same predicate as `isPropCandidate` at `UiScopeLowering.kt:454-466`): the compiler wraps this argument in a live `Prop` getter → stop, **not flagged**.
     - Note: if `argNode` is the `extensionReceiver` of a `@Props` call (e.g. `(if (a) Modifier.padding(4.dp) else Modifier).background(Blue)`), `param` is `null`, so the walk continues up to `Box`'s `@Once modifier` and **flags `a`**!
   - Named `FirFunction`:
     - If `@Ui` → report `CR1001` (if `inVal`) or `CR1005` (if `onceParam != null`).
     - Else → not in `@Ui`, **not flagged**.

**Diagnostic code & message (`CrowErrorMessages`, `CrowFirCheckers.kt:100-130`):**
```kotlin
val CR1005_REACTIVE_READ_IN_ONCE_ARG by error2<PsiElement, String, String>()
// Renderer:
"[CR1005] ''{0}'' is reactive, but parameter ''{1}'' is @Once (read once at mount), so it would never update. " +
    "Put the dynamic value inside a live block (e.g. style '{' background '{' ... '}' '}' or Modifier.background(...)), " +
    "branch outside the component (if (...) A() else B()), or wrap in ''untrack '{' ... '}''' to read it once on purpose."
```

**False-positive analysis & known boundaries:**
- **Not false-positived:**
  - `Modifier.background(if (selected) Blue else Gray)` → `color` is a live param of `@Props Modifier.background` → stops before `Box`'s `@Once modifier`.
  - `Button(onClick = { count++ })` / `Modifier.graphicsLayer { alpha = a }` / `style { background { if (selected) Blue else Gray } }` → all non-inline lambdas (`crow.style.style` is non-inline at `Style.kt:385`).
  - `TextField(value = textSignal)` → `Signal` object itself is excluded by `isReactiveClass` (`CrowFirCheckers.kt:358`).
  - `Box { Text(count.toString()) }` → `@Ui` lambda starts a new `UiBody` scope.
  - Intentional mount-time snapshot → `untrack { ... }` silences `CR1005`, identical to `CR1001`.
- **Genuine catches that may surface in existing code (audit before landing):**
  - Any existing call site passing a live prop of an outer `@Ui` function into a child's `@Once` parameter (e.g. `Text(s, fontWeight = weight)` where the outer function omitted `@Once` on `weight`) — these are real latent freeze bugs; add `@Once` on the outer param or `untrack { }` at the call site.
- **Known precision boundaries (honest limits, matching `CR1001`):**
  1. Custom getter properties on state objects (`state.isSelected` where `isSelected` is a member `var by signal(...)` on a `StateHolder` class rather than a local delegated signal or `Read.value`) are not recognized by `reactiveSource()` (`CrowFirCheckers.kt:336` requires `symbol.isLocal`).
  2. Reading a signal directly inside `style { if (active) padding(8.dp) }` (outside a `background { }` lambda) stops at `style`'s non-inline lambda `block` (`Style.kt:385`) and is not caught by `@Once` argument checking alone.
- **Comparison with Compose:** Compose has no `@Once` parameters because recomposition re-executes the call site on every state change. Crow's run-once model makes `@Once` parameters zero-overhead at runtime, so a compile-time error is essential to prevent silent freezes for Compose migrants.

### 3.4 Test plan (fails first)

In `crow-compiler` FIR diagnostic tests:
1. `Button(onClick = {}, style = if (active) StyleA else StyleB)` where `style` is `@Once` → fails with `CR1005` pointing at `active`.
2. `Box(if (active) Modifier.padding(4.dp) else Modifier.padding(8.dp))` → fails with `CR1005`.
3. `Box(Modifier.style(if (active) StyleA else StyleB))` → fails with `CR1005`.
4. `Box(Modifier.border(width = if (active) 2.dp else 1.dp, color = if (active) 1 else 2))` → fails with `CR1005` on `width`, does **not** flag `color`.
5. `val s by { if (active) StyleA else StyleB }; Button(onClick = {}, style = s)` → fails with `CR1005` on `s`.
6. Negative tests (must compile cleanly): `Box(Modifier.background(if (active) 1 else 2))`, `Button(onClick = {}, style = style { background { if (active) 1 else 2 } })`, `Button(onClick = {}, style = untrack { if (active) StyleA else StyleB })`, `if (active) Button(style = StyleA) else Button(style = StyleB)`, `TextField(value = mySignal)`.
7. Full repo compile (`--rerun-tasks` across all modules + `apps/showcase` + `apps/raven` + `benchmarks/*`) to verify zero false positives.

### 3.5 Risks & effort

- **Risks:** Minor churn if existing internal components forwarded non-`@Once` props into `@Once` params (good catches; fix by marking those outer params `@Once` or making the inner param live).
- **Effort:** **S–M** (~50 lines in `CrowFirCheckers.kt` + comprehensive compiler tests + full `--rerun-tasks` audit).

---

## 4. `clearFocus()`

### 4.1 Problem (with evidence)

**`clearFocus()` already exists and ships in `crow-ui` 0.1.0**, but is completely undocumented in skills and the docs site:
- `crow.ui.focusController()` + `FocusController.clearFocus()` (`crow-ui/src/main/kotlin/crow/ui/Focus.kt:146-169`, public ABI at `crow-ui/api/crow-ui.api:978-983`):
  ```kotlin
  val focus = focusController()       // captured once at mount
  // in onClick / effect / pager callback:
  focus.clearFocus()                  // calls host.focus.clearFocus() + host.hideSoftInput()
  ```
- Already used in `apps/raven/src/main/kotlin/crow/raven/RavenApp.kt:201-205` and verified headlessly in `PagerTest.kt:399-405` (and re-verified in our spike `DesignUi011SpikeTest.focusControllerClearsFocusHeadlessly`).
- For a single field, `FocusRequester.freeFocus()` also exists (`Focus.kt:123-126`).
- Tapping blank non-interactive space automatically calls `focus.clearFocus()` (`crow-ui/src/main/kotlin/crow/ui/node/CrowView.kt:1128`).
- **Why users and agents thought it was missing:** zero hits for `focusController` in `.agents/skills/` and `site/content/docs/`.
- **One real small gap:** `crow.ui.node.FocusManager` already implements `moveFocus(forward: Boolean): Boolean` (`crow-ui/src/main/kotlin/crow/ui/node/Focus.kt:117-132`), but `FocusController` only exposes `clearFocus()` today.

### 4.2 Options

| Option | API | Trade-offs |
|---|---|---|
| **A. Keep `focusController()` as the single API, document it everywhere, and expose `moveFocus` only if needed (Recommended)** | Keep `val focus = focusController(); focus.clearFocus()` (`Focus.kt:151-169`). Add `moveFocus(forward: Boolean = true): Boolean` only when a form user needs programmatic focus advance (or add the 1-line delegation now). | Zero new competing dialect (`API-ERGONOMICS.md` Rule 3); matches Crow's `@Ui fun` host-accessor pattern (`hapticFeedback()` at `PlatformUtils.kt:77`, `windowInsets()` at `Insets.kt:187`, `router()` at `RouterHost.kt:41`); compile-time `@Ui` guard prevents calling it inside `onClick`. |
| **B. Add Compose-style `LocalFocusManager.current.clearFocus()`** | Expose `LocalFocusManager: Context<FocusManager>` alongside `focusController()`. | Violates Crow's zero-competing-dialects rule, leaks `crow.ui.node.FocusManager` (which takes internal `LNode`), and invites the runtime crash of reading `LocalFocusManager.current` inside an `onClick` handler (contexts aren't readable outside mount/owner). |
| **C. Top-level `clearFocus()` function** | `@Ui fun clearFocus()` or global `clearFocus()`. | Cannot work in `onClick = { clearFocus() }` (outside `@Ui` / `UiNodeScope`) without a global static host reference (unsafe with multiple `CrowView`s or concurrent headless tests). |

### 4.3 Recommendation & API sketch

Choose **Option A**: **no new API needed for `clearFocus()`** — `focusController().clearFocus()` is already the smallest, safest, Crow-idiomatic API.
- **Comparison with Compose & `ui-sdk`:**
  - Compose uses `val focusManager = LocalFocusManager.current; focusManager.clearFocus()` (plus `moveFocus(FocusDirection)`). Crow departs intentionally from `Local*.current` for host handles (`focusController()`, `hapticFeedback()`, `windowInsets()`, `router()`) so `@Ui` enforces capturing the handle at mount rather than failing at runtime in click handlers.
  - `ui-sdk` relies on DOM focus (`activeElement.blur()`) and focus-scope primitives; Crow's `FocusController` is the Android-native equivalent bound to `CrowView`.
- **Optional 1-line addition on `FocusController`** (only if founder wants parity with Compose's `FocusManager.moveFocus` for multi-field forms):
  ```kotlin
  public fun moveFocus(forward: Boolean = true): Boolean =
      env.host?.focus?.moveFocus(forward) == true
  ```
- **Documentation fixes (the real root cause):**
  1. Add `LocalFocusManager.current.clearFocus()` → `val focus = focusController(); focus.clearFocus()` to the Compose → Crow map in `.agents/skills/crow-core/SKILL.md` and `site/content/docs/start/from-compose.mdx`.
  2. Document `focusController()` in `site/content/docs/ui/text-and-input.mdx`, `site/content/docs/ui/insets-and-keyboard.mdx`, and the new Recipes page (Recipe 5).

### 4.4 Test plan

- Already covered by `PagerTest.kt:399` (and verified in our spike). If `moveFocus` is added, add one headless test in `crow-ui` asserting `focus.moveFocus(forward = true)` moves focus from field 1 to field 2 and `focus.clearFocus()` clears it.
- Verify docs snippets compile via `gradle checkSiteSnippets`.

### 4.5 Risks & effort

- **Risks:** None (docs-only, or 1-line additive method if `moveFocus` is included).
- **Effort:** **S**.

---

## 5. Nullability surprises (`TabSpec.item.title` & `LocalProcessHost.current`)

### 5A. `TabSpec.item.title: String?`

#### 5A.1 Problem (with evidence)

In `crow-router/src/main/kotlin/crow/router/Routes.kt`:
- `TabSpec.item` is **non-null**, initialized to `TabItem()` (`Routes.kt:217`) and overwritten in `RouteTable.init` if the tab root page declared `routeConfig { tab { … } }` (`Routes.kt:269-271`).
- `TabItem.title` is **nullable** (`public var title: String? = null`, `Routes.kt:118`), alongside `icon: Any? = null` (`:124`) and `badge: (() -> String?)? = null` (`:127`).
- Every `@TabsLayout` therefore has to write `it.item.title ?: it.name` (even `RouterHost.kt:298`'s own KDoc does this), while `it.item?.title` triggers Kotlin's "unnecessary safe call" warning because `item` itself is non-null.

#### 5A.2 Options

| Option | Change | Migration cost |
|---|---|---|
| **A. Keep `TabItem.title: String?` (for icon-only tabs) + add non-null `TabSpec.label: String` (or `title: String`) (Recommended)** | Add `public val title: String get() = item.title ?: name` on `TabSpec`. Keep `TabItem.title: String? = null` symmetric with `icon: Any?` and `badge: (() -> String?)?`. | **Zero breaking change** (purely additive ABI in `crow-router`). Preserves distinguishing "user omitted title" (`null`) from "icon-only tab" (`""`). |
| **B. Change `TabItem.title` from `String?` to `String` (default `""`, filled with `tab.name` by `RouteTable.init` if unset)** | `TabItem.title: String` (non-null) with internal `titleExplicit` flag so `RouteTable.init` populates `tab.name` when not set in `routeConfig`. | **ABI break** in `crow-router` (`setTitle(String?)` → `setTitle(String)`). Callers writing `it.item.title ?: it.name` get a harmless Kotlin "useless Elvis" warning; anyone writing `title = null` fails to compile. |
| **C. Make `TabSpec.item` nullable (`TabItem?`)** | Only set when `routeConfig { tab { … } }` was declared. | **Worse** ergonomics (`it.item?.title ?: it.name` everywhere) and breaking ABI change. |

#### 5A.3 Recommendation & API sketch

Choose **Option A** (or Option B if the founder prefers fixing `spec.item.title` directly before 1.0):
```kotlin
// In crow.router.TabSpec (crow-router/src/main/kotlin/crow/router/Routes.kt):
public class TabSpec(...) {
    public var item: TabItem = TabItem()
        internal set

    /** Display label for this tab: [TabItem.title] if set, otherwise [name]. */
    public val title: String
        get() = item.title ?: name
}
```
Update `RouterHost.kt:298` KDoc and `crow-navigation` skill examples to use `it.title` (`TabBar(tabs.tabs.map { TabItem(it.title, it.item.icon as Symbol) }, ...)`).
- *Note for founder:* If you prefer zero ambiguity at `spec.item.title` itself over preserving `title == null` for icon-only tabs, **Option B** is equally small (~10 lines) and pre-1.0 migration cost is negligible (just Elvis warnings on `?: it.name`).

#### 5A.4 Test plan & effort

- Unit test in `crow-router` (`RouterTest` / `RouteTableTest`): tab without `routeConfig { tab { … } }` returns `tab.title == tab.name`; tab with `title = "Home"` returns `"Home"`.
- **Effort:** **S**.

---

### 5B. `LocalProcessHost.current: ProcessHost?` in `@Preview`

#### 5B.1 Problem (with evidence)

- `LocalProcessHost: Context<ProcessHost?> = contextOf(null)` (`crow-runtime/src/main/kotlin/crow/runtime/AppHost.kt:1016`).
- **Why it is legitimately nullable on the `Context`:**
  1. Legacy/plain `android.app.Application` hosts without `CrowApplication` have no `ProcessHost` (`CrowApplicationAndroidTest.kt:182` explicitly asserts `LocalProcessHost.current == null`).
  2. Optional core consumers (`Image.kt:44`, `PlatformUtils.kt:221`, `WallpaperColor.kt:96`) probe `LocalProcessHost.current` to share process-scoped caches when present and fall back cleanly when absent.
  3. `headless(...)` (`crow-ui-test/src/main/kotlin/crow/ui/test/Headless.kt:119, 129`) defaults `processHost = null` (`TestProcessHostTest.kt:95-97` asserts `LocalProcessHost.current == null`).
- **Why `@Preview` hit friction:** Unlike `LocalRouter` (paired with non-null `router()`, `RouterHost.kt:41-45`) and `CurrentEntry` (paired with non-null `currentEntry()`, `Navigation.kt:721-724`), `ProcessHost` has **no non-null `processHost()` accessor**, and nothing installs a default `ProcessHost` around `@Preview` functions. So any `@Preview` building an `@AppGraph(inputs = [ProcessHost::class])` has to write `LocalProcessHost.current ?: fallbackStub`.

#### 5B.2 Options

| Option | Change | Migration cost |
|---|---|---|
| **A. Keep `LocalProcessHost: Context<ProcessHost?>`, add non-null `processHost(): ProcessHost`, and auto-provide a preview `ProcessHost` in the `@Preview` runner (Recommended)** | 1. Add `public fun processHost(): ProcessHost` in `crow-runtime` (`AppHost.kt`), matching `router()` / `currentEntry()`.<br>2. When the `@Preview` runner (Lane C tooling proposal: `crow preview --out`) mounts a `@Preview`, wrap it in a fresh, scoped in-memory `ProcessHost` (closed when the preview ends). | **Zero breaking change** to `LocalProcessHost`, optional probes (`Image.kt`, `NetworkMonitor`, `WallpaperColor`), or existing tests (`CrowApplicationAndroidTest`, `TestProcessHostTest`). |
| **B. Make `LocalProcessHost` non-null (`Context<ProcessHost>`)** | Provide a global default or throwing default `ProcessHost`. | **Breaking ABI + behavior:** breaks `Image.kt:44`, `PlatformUtils.kt:221`, `WallpaperColor.kt:96`, `CrowApplicationAndroidTest.kt:182`, `ProcessHostTest.kt:77`, `TestProcessHostTest.kt:97`. A global singleton leaks `AutoCloseable` capabilities across tests (`AppHost.kt:1001-1003`); a throwing default breaks optional probes. |
| **C. Option A + also auto-install a scoped `TestProcessHost` by default in `headless()`** | `headless(processHost: ProcessHost? = defaultTestProcessHost)` where `HeadlessApp.close()` closes it if owned. | Convenient for `headless { MyApp() }`, but breaks `TestProcessHostTest.kt:95-97` unless tests explicitly pass `processHost = null`. Better kept explicit in tests and automatic in `@Preview`. |

#### 5B.3 Recommendation & API sketch

Choose **Option A**: keep `LocalProcessHost: Context<ProcessHost?>` for optional probes and legacy `Application` hosts, add the missing non-null accessor in `crow-runtime`, and make the `@Preview` host install a scoped `ProcessHost` automatically:

```kotlin
// In crow-runtime (crow/runtime/AppHost.kt):
/**
 * The [ProcessHost] of the enclosing [CrowApplication] or preview/test host, untracked.
 * Throws outside a host; read [LocalProcessHost.current] directly only for optional capabilities
 * that must degrade cleanly inside a plain Android `Application`.
 */
public fun processHost(): ProcessHost =
    untrack { LocalProcessHost.current }
        ?: throw IllegalStateException(
            "processHost() found no ProcessHost: use @CrowApp / CrowApplication, " +
                "or pass processHost = TestProcessHost() in tests"
        )
```

In `@Preview`:
```kotlin
@Preview
@Ui
fun HomePreview() {
    val graph = createGraph<AppGraph>(processHost()) { replace<Api>(FakeApi()) }
    InjectHost(graph) { HomeScreen() }
}
```
- **Comparison with Compose:** Mirrors Compose's split between nullable probes (`LocalInspectionMode`, optional composition locals) and non-null throwing locals (`LocalContext.current`), while following Crow's `@Ui`/accessor convention (`router()`, `currentEntry()`, `processHost()`).

#### 5B.4 Test plan & effort

- `crow-runtime` (`ProcessHostTest`): `processHost()` throws clear message when `LocalProcessHost.current == null`, returns the host when installed via `LocalProcessHost(host) { … }`, and is untracked.
- Preview runner test (in `crow preview` lane): a `@Preview` calling `processHost()` renders without null-guards and disposes its preview `ProcessHost` on close.
- **Risks:** None; strictly additive. **Effort:** **S**.

---

## 6. Docs site Recipes page outline

### 6.1 Problem (with evidence)

The docs site (`site/content/docs/ui/`, `site/content/docs/ui/meta.json`) explains individual primitives (`layout`, `insets-and-keyboard`, `lists-and-pagers`, `text-and-input`, `styling`, `design-systems/unstyled`), but has no copy-pasteable end-to-end recipes combining them. The first core-only tasks app (`docs/ROADMAP.md:61`) had to figure out five recurring patterns from scratch: tabs, check rows, progress, empty states, and a composer above the keyboard.

### 6.2 Options

| Option | Placement & scope | Trade-offs |
|---|---|---|
| **A. Single page `site/content/docs/ui/recipes.mdx` with core-only snippets + 1-line Lens/M3 callouts (Recommended)** | Placed in "Build UI" (`site/content/docs/ui/meta.json` after `styling`). Each recipe compiles under `gradle checkSiteSnippets` using only `crow-ui` + `crow-motion` + `crow-style`, with a short note linking to the ready-made `crow-lens` / `crow-material3` equivalent. | Serves both custom-UI builders (VISION Priority #1) and design-system users without duplicating every recipe 3×; every snippet is CI-compiled. |
| **B. Scatter snippets into existing pages** | Put tabs in `unstyled.mdx`, composer in `insets-and-keyboard.mdx`, etc. | Harder to browse or link as "how do I build X?"; agents and new users still have to stitch 3 pages together for a composer. |
| **C. Separate Lens and Material 3 recipe pages** | Duplicate recipes per design system. | High maintenance and violates core-first teaching. |

### 6.3 Recommendation: page outline, components, verified sketches & core gaps found

Add `site/content/docs/ui/recipes.mdx` (added to `site/content/docs/ui/meta.json`). Every snippet below was **compiled with `crow-compiler` and executed headlessly** in our throwaway spike `DesignUi011SpikeTest.allFiveRecipesCompileAndRenderHeadlessly` (`gradle :crow-ui:testReleaseUnitTest --tests crow.ui.DesignUi011SpikeTest`, passed).

| # | Recipe | Core components & behaviors used | Ready-made DS callout | Core gaps found while sketching |
|---|---|---|---|---|
| 1 | **Tabs** (`FilterTabs`) | `SelectionGroupState.single`, `SelectableItemBase(role = Role.Tab)`, `Row`, `style { selected { … } }`, reactive `when (tabs.selectedItem.value)` | `crow-lens`: `Tabs`/`TabList`/`TabTrigger`/`TabContent`; `crow-material3`: `PrimaryTabRow`/`Tab` | **Gap 1:** `Role` (`crow-ui/src/main/kotlin/crow/ui/Role.kt:12-42`) has `Role.Tab` and `Role.RadioGroup`, but **no `Role.TabList`** container role for TalkBack collection announcements. |
| 2 | **Check rows** (`CheckRow`) | `CheckboxBase` (wraps whole row for one merged TalkBack target + `minimumTouchTarget()`), shared `Interaction`, `animateFloat(Spring.Snappy)`, `Modifier.drawBehind` checkmark, `Text(buildAnnotatedText { withStyle(SpanStyle(strikethrough = checked)) { … } })` | `crow-lens`: `Checkbox(label = …)`; `crow-material3`: `Checkbox` | **Gap 2:** `TextStyle` (`crow-ui/src/main/kotlin/crow/ui/Components.kt:313-334`) has **no `strikethrough` / `textDecoration`** (`strikethrough` exists only on `SpanStyle` at `AnnotatedText.kt:56`), forcing a task row to build an `AnnotatedText` just to strike through a completed title. |
| 3 | **Progress** (`LinearProgress`) | `Box`, `Modifier.clip(CircleShape)`, `Modifier.rangeSemantics(min = 0f, max = 1f) { … }`, `animateFloat(Spring.Calm)`, `layoutDirection()`, `Modifier.graphicsLayer { transformOriginX = …; scaleX = … }` (zero-relayout layer phase) | `crow-lens`: `ProgressBar`; `crow-material3`: `LinearProgressIndicator` / `CircularProgressIndicator` | **Gap 3:** `Modifier.fillMaxWidth(fraction: Float)` (`Modifier.kt:612-613`) is `@Once`/non-`@Props` with no `() -> Float` overload, so `Box(Modifier.fillMaxWidth(progress))` silently freezes at mount.<br>**Gap 4:** No public unstyled `Spinner` / `ProgressIndicatorBase` in `crow-ui` (`crow.ui.node.SpinnerNode` is internal-style node code used by `AsyncImage` at `Image.kt:346`). *(Minor DS hygiene: `crow-lens/Controls2.kt:635` still writes `LNode.ROLE_PROGRESS` instead of public `Role.ProgressIndicator`.)* |
| 4 | **Empty states** (`EmptyTaskList`) | `LazyColumn`'s built-in `empty { … }` DSL (`LazyDsl.kt:156`), `Box(contentAlignment = Alignment.Center)`, `Column(Modifier.widthIn(max = 280.dp))`, `Text`, `ButtonBase` | `crow-lens`: `Empty(icon, title, description, actions)` | **None** in `LazyColumn.empty {}` itself. Outside a `LazyColumn`, centering an empty state under a header in a bounded `Column` hits **Topic 2** (`fillMaxSize()` → 0 px until Topic 2 lands). |
| 5 | **Composer above the keyboard** (`MessageComposer`) | `Column(Modifier.fillMaxSize().statusBarsPadding())`, `LazyColumn(Modifier.fillMaxWidth().weight(1f), reverseLayout = true)`, `Row(Modifier.navigationBarsPadding().imePadding())`, `TextField` + `TextState` (`KeyboardOptions(imeAction = ImeAction.Send)`, `onImeAction`), `ButtonBase`, `focusController()` (`focus.clearFocus()`) | `apps/raven` `ConversationScreen.kt:158-190` for floating glass composer + `stickToBottom` | **Gap 5 (minor):** `TextState` (`TextState.kt:316-325`) has `setText("")` rather than `clear()` (Compose `TextFieldState` has `clearText()`). Also surfaces **Topic 2** (`LazyColumn(Modifier.fillMaxSize())` crashes inside `Column`) and **Topic 4** (`focusController()` undocumented). |

**Sketch highlights (all 5 compiled & run headlessly in spike):**
- **Tabs:** `SelectableItemBase(item = id, state = tabs, modifier = Modifier.weight(1f).minimumTouchTarget(), style = TabStyle, role = Role.Tab)` inside a `Row`, paired with `when (tabs.selectedItem.value) { … }`.
- **Check row:** `CheckboxBase(checked, onCheckedChange, Modifier.fillMaxWidth().minimumTouchTarget(), interaction = interaction) { Row { Box(Modifier.size(20.dp).style(CheckBoxStyle, interaction).drawBehind { … }); Column(Modifier.weight(1f)) { Text(buildAnnotatedText { withStyle(SpanStyle(strikethrough = checked)) { append(title) } }); Text(subtitle) } } }`.
- **Progress:** `Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(track, CircleShape).rangeSemantics(0f, 1f) { animated.value }) { Box(Modifier.fillMaxSize().graphicsLayer { transformOriginX = if (dir.value == LayoutDirection.Rtl) 1f else 0f; scaleX = animated.value }.background(fill, CircleShape)) {} }`.
- **Empty state:** `LazyColumn(Modifier.fillMaxSize()) { items(…) { … }; empty { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Column(Modifier.widthIn(max = 280.dp), horizontalAlignment = Alignment.CenterHorizontally) { …; ButtonBase(…) } } } }`.
- **Composer above the keyboard:** `Column(Modifier.fillMaxSize().statusBarsPadding()) { LazyColumn(Modifier.fillMaxWidth().weight(1f), reverseLayout = true) { … }; Row(Modifier.fillMaxWidth().navigationBarsPadding().imePadding()) { TextField(state = draft, modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), onImeAction = { send(); true }); ButtonBase(onClick = { send() }, enabled = draft.text.isNotBlank()) { Text("Send") } } }` where `send()` calls `draft.setText("")` and `focus.clearFocus()`.

### 6.4 Test plan

1. Add `site/content/docs/ui/recipes.mdx` and wire it into `site/content/docs/ui/meta.json`.
2. Run `gradle checkSiteSnippets` — all 5 snippets must extract and compile cleanly through `crow-compiler` (fails first if any import or signature drifts).
3. Run `npm --prefix site run build` to verify Fumapress build, link validation, and contrast checks.

### 6.5 Risks & effort

- **Risks:** None to production code; the 5 core gaps identified above (`Role.TabList`, `TextStyle.strikethrough`, live `Modifier.fillMaxWidth { … }`, public `Spinner`/`ProgressIndicatorBase`, `TextState.clear()`) are small follow-ups that do not block publishing the page (every recipe already compiles and runs cleanly today).
- **Effort:** **S** for the docs page itself; each optional core gap is **S**.

---

## Verification performed for this proposal

- **Code reading:** Verified every line reference against current `agent/design-ui-0.1.1` checkout (`crow-router`, `crow-runtime`, `crow-ui`, `crow-lens`, `crow-material3`, `crow-compiler`, `crow-signals`, `crow-motion`, `crow-ui-test`, `apps/raven`, `site/`).
- **Throwaway Robolectric spike (`DesignUi011SpikeTest`, deleted before commit):** Executed `gradle :crow-ui:testReleaseUnitTest --tests crow.ui.DesignUi011SpikeTest` against Robolectric SDK 34:
  - `allFiveRecipesCompileAndRenderHeadlessly`: **passed** (all 5 recipes compiled with `crow-compiler`, rendered, and tab tap switched visible content).
  - `boundedColumnFillMaxSizeRepro`: **passed** (`Box(Modifier.fillMaxSize())` in bounded `Column` measured `0` px height; `LazyColumn(Modifier.fillMaxSize())` threw `IllegalStateException: A lazy list needs a bounded height: give it a size, fillMaxSize() or weight()`).
  - `focusControllerClearsFocusHeadlessly`: **passed** (`focusController().clearFocus()` cleared `host.focus.focused`).
  - `routerPopSnapsSheetOverlayWithoutExitAnimationToday`: confirmed `router.back()` with `transition = null` removed `"Sheet Body"` in 1 frame, and with `transition = SlideNavTransition()` left `"Sheet Body"` frozen at `y = 422` (`inert`) with `"Home"` also `inert` underneath during the empty-region exit ghost.
- **Unverified:** Full-repo compilation audit for `CR1005` false positives (requires implementing the FIR checker in a build lane and running `--rerun-tasks`).
