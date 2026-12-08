# Proposal: Core Reactive & Compiler Completion

Status: design audit, 2026-12-08 · Closes ROADMAP Phase 1 "Core reactive & compiler completion" (`docs/ROADMAP.md:97`) · Touches: `crow-signals`, `crow-runtime`, `crow-motion`, `crow-query`, `crow-ui`, `crow-compiler`, `docs/benchmarks/E2.md`

---

## 1. Audit Summary

Most of the headline work in `docs/ROADMAP.md:97` has already landed in the tree. What remains is closing specific gaps, fixing two subtle runtime/lint contradictions, and re-measuring E2 now that primitive signals and `uiIf` are shipped.

| ROADMAP item | Shipped | Missing |
|---|---|---|
| Observable `Owner` activation signal (`BackDispatcher.hasHandler`, `crow-query` resume, dormant animation pausing) | `Owner.active`, `BackDispatcher.hasHandler`, `WindowStateModel`, `QueryObserver`, `animateFloat`, `animateBounds`, `loopingPhase`, `ImageNode`; `NavHost`/`Panels`/`TabSet`/`Lazy`/`LoadingBoundary`/`Errored` call `setActive` | `CrowActivity` backgrounding (`onStop`/`onStart`) never toggles `rootOwner.setActive`; `Pager` neighbor pages stay active; `NodeAnimator`, `ShaderTimer`, and `IndicationClock` ignore `Owner.active`; `Owner.dispose()` leaves `activeSignal = true`; no owner-bound `Animatable` helper |
| Owner-aware context lookup in `drawBehind` and click handlers | `LNode.setDraw`/`setIndication` capture owner; `LNode.invokeHandler`, `DragHandler`, `Drag2DHandler`, `TransformHandler` wrap in `runWithOwner` | `LNodeDraw.drawCustom` skips `entry.owner` during reactive redraws (`currentOwner() != null`); modifiers capture owner at `applySelf` instead of creation and `NodeExt` shares one `handlerOwner`; `BackDispatcher` skips `runWithOwner`; `CR3002` and KDoc contradict runtime behavior |
| Unboxed `Int` signals / direct pass-through (E2 `< 0.75×` code-size gate) | `IntSignal`..`BooleanSignal`, `directSignalProp`, 1-branch `uiIf`, static-path `rawReads` fix, `generate.py` updated to `IntSignal`, `app_code.py` facade fix | E2 has not been re-measured in `docs/benchmarks/E2.md` since these landed; Android Go cold-start TTID unmeasured; reference `Read<T>` has no direct pass-through; contingency single `ThunkTable` not yet built |

---

## 2. Observable `Owner` Activation Signal

### 2.1 Already done

- **`crow-signals`:** `Owner.active: Read<Boolean>` is lazily allocated on `OwnerExt` as an immediate-lane external signal and updated during `deactivateTree()` / `activateTree()` (`crow-signals/src/main/kotlin/crow/signals/Owner.kt:67-79, 116-144, 258`; tested in `LoadingBoundaryTest.kt:176-192`, `ReactionTest.kt:196-208`).
- **`BackDispatcher.hasHandler`:** Tracks `owner.active.value` (`crow-runtime/src/main/kotlin/crow/runtime/Back.kt:106-110, 188-192`) and drives `CrowView.setWantsBack` (`crow-ui/src/main/kotlin/crow/ui/AndroidComponents.kt:121`; tested in `BackLayerTest.kt:63-67`). `WindowStateModel` also tracks `owner.active.value` for bars, orientation, keep-screen-on, secure, and PiP (`crow-runtime/src/main/kotlin/crow/runtime/AppHost.kt:531, 553, 560, 564, 570`; tested in `AppHostTest.kt:64-211`).
- **`crow-query` resume revalidation:** `QueryObserver` observes `owner.active.value` and calls `entry?.revalidateIfShown()` on `false -> true` (`crow-query/src/main/kotlin/crow/query/Query.kt:205-207`, `Entry.kt:145-147`; tested in `QueryTest.kt:427-445`). `InfiniteObserver` delegates to `QueryObserver` (`InfiniteQuery.kt:57`), so paginated queries get it too.
- **Dormant animation pausing:** `animateFloat` snaps when `owner.active.value` flips `true -> false` and skips starting when `!owner.isActive` (`crow-motion/src/main/kotlin/crow/motion/Animatable.kt:228, 232-236`; `MotionTest.kt:312-325`). `Modifier.animateBounds` (`crow-ui/src/main/kotlin/crow/ui/EffectsAndBounds.kt:154, 159-167`; `HandlerOwnerContextTest.kt:314-352`), `loopingPhase` (`crow-ui/src/main/kotlin/crow/ui/LoopingPhase.kt:67`; `LoopingPhaseTest.kt:70-82`), and `ImageNode` animated drawables (`crow-ui/src/main/kotlin/crow/ui/node/ImageNode.kt:206`; `ImageNodeTest.kt:189-194`) all honor `owner.active` / `owner.isActive`.
- **Containers driving `setActive`:** `NavHost` (`Navigation.kt:930, 945, 1119, 1134`), `Panels` (`Panels.kt:539, 610`), `TabSet` (`TabSet.kt:387`), `LazyColumn`/`LazyRow`/`LazyVerticalGrid` (`Lazy.kt:1248`, `LazyDsl.kt:905`), `LoadingBoundary` (`Async.kt:100, 110`), and `Errored` (`Boundaries.kt:141`).

### 2.2 Missing & minimal design

1. **Activity backgrounding (`crow-ui`, `crow-query`):** `CrowActivity.onStart()` / `onStop()` (`crow-ui/src/main/kotlin/crow/ui/node/CrowActivity.kt:294-317`) updates `androidHost.setLifecycle(HostLifecycle.Background / Inactive / Active)` but never calls `rootOwner?.setActive(false/true)`. Backgrounding the app therefore does not pause `animateFloat`, `loopingPhase`, `animateBounds`, or `ImageNode` drawables via `Owner.active`.
   - **Design:** In `CrowActivity.onStop()` call `rootOwner?.setActive(false)` before `flush()`, and in `CrowActivity.onStart()` call `rootOwner?.setActive(true)` before `flush()`. Do **not** deactivate on `onPause()` (`HostLifecycle.Inactive`), because split-screen, PiP, and system dialogs keep the window visible.
   - **`crow-query` interaction:** Today `QueryObserver` (`Query.kt:205-207`) calls `entry?.revalidateIfShown()` unconditionally on `owner.active: false -> true`, while `QueryClient.onForeground()` (`QueryClient.kt:93-96`) checks `entry.query.policy.revalidateOnForeground`. Once `CrowActivity.onStop()` deactivates `rootOwner`, returning to foreground would trigger `QueryObserver` even for queries with `revalidateOnForeground = false`, and apps that also call `QueryClient.onForeground()` (`apps/showcase/src/main/kotlin/crow/showcase/ShowcaseGraph.kt:51`, `benchmarks/pokedex-crow/src/main/kotlin/crow/pokedex/MainActivity.kt:35`) would rely on deduplication. Add a `QueryPolicy.revalidateOnResume: Boolean = true` (or gate `QueryObserver`'s `owner.active` callback on `def.policy.revalidateOnForeground` when the root reactivates — see Open Decisions). `crow-query` stays plain JVM with zero `android.*` imports.

2. **Off-screen `Pager` neighbor pages (`crow-ui`):** `HorizontalPager` / `VerticalPager` (`crow-ui/src/main/kotlin/crow/ui/Pager.kt:741, 833`) renders `beyondViewportPageCount` neighbor pages through `For(visiblePages.value)` without toggling `owner.setActive(...)`. Off-screen neighbors keep ticking `loopingPhase` / `animateFloat` and keep `onBack` handlers live.
   - **Design:** Wrap each mounted pager page in a child `root` whose `owner.setActive(pageIndex == currentPage || isScrollingToOrShowing(pageIndex))` tracks visibility, matching `Lazy.kt:1248` and `TabSet.kt:387`. No new public API.

3. **Three `crow-ui` animation drivers ignore `Owner.active`:**
   - `NodeAnimator.tick()` (`crow-ui/src/main/kotlin/crow/ui/node/NodeAnimations.kt:103`) checks `node.isInactiveInTree()` (`LNode.kt:3830-3837`), which checks only `F_HIDDEN | F_DORMANT | isUnplaced` — not `Owner.isActive`. That is why `HandlerOwnerContextTest.kt:342-343` had to set both `owner.setActive(false)` and `targetNode.isDormant = true`.
   - `ShaderTimer.isShownAndActive()` (`crow-ui/src/main/kotlin/crow/ui/Shaders.kt:399-412`) and `InteractionState.isShownAndActive()` (`crow-ui/src/main/kotlin/crow/ui/Indication.kt:268-281`) likewise check only node dormancy/visibility, not `Owner.active`.
   - **Design:** Store the mounting `Owner?` on `NodeExt` (reusing `handlerOwner` or `indicationOwner` where present; one nullable field `nodeOwner: Owner?` on `NodeExt` when a node starts an animation/shader/indication). Have `LNode.isInactiveInTree()`, `ShaderTimer.isShownAndActive()`, and `InteractionState.isShownAndActive()` also return `false` / inactive when `owner != null && (owner.isDisposed || !owner.isActive)`. Subscribe `ShaderTimer` to `owner.active` (via an owner-scoped `renderEffect`) so returning from an inactive owner resumes `uTime` without requiring an unrelated redraw. No public API change.

4. **`Owner.dispose()` and `activeSignal` (`crow-signals`, plain JVM):** `Owner.dispose()` (`crow-signals/src/main/kotlin/crow/signals/Owner.kt:231-239`) sets `OWNER_DISPOSED` without setting `ext?.activeSignal?.value = false`. Any external observer reading `owner.active.value` (e.g., `WindowStateModel`, `AppHost.kt:531`) must separately check `!owner.isDisposed`.
   - **Design:** In `Owner.dispose()`, after `flags = flags or OWNER_DISPOSED`, set `ext?.activeSignal?.value = false` and clear `ext?.activeSignal = null` after notifying (or keep it `false` with zero further writes) so `owner.active.value` is guaranteed `false` once disposed. Keep `isActive` returning `flags and (INACTIVE or OWNER_DISPOSED) == 0` so `isActive` and `active.value` never disagree.

5. **Owner-bound `Animatable` helper (`crow-motion`, plain JVM):** Raw `Animatable` (`crow-motion/src/main/kotlin/crow/motion/Animatable.kt:57-67`) is unowned by design, so call sites using it directly (`crow-lens/Toasts.kt:585`, `crow-material3/SegmentedButtons.kt:160`, `crow-material3/Tabs.kt:440`) do not automatically snap on owner dormancy or disposal.
   - **Design:** Add one explicit-API extension in `crow-motion` (`Animatable.kt`, pure JVM):
     ```kotlin
     /**
      * Binds this [Animatable] to [owner]: snaps to [target] when [owner] becomes inactive or is
      * disposed, and prevents starting new frames while inactive. Defaults to [currentOwner].
      */
     public fun Animatable.bindToOwner(owner: Owner? = currentOwner()): Animatable
     ```
     Uses `owner.active.value` in a `renderEffect` plus `onCleanup { snapTo(target) }`, matching `animateFloat` (`Animatable.kt:228-237`). Existing raw `Animatable` behavior is unchanged; design systems adopt `bindToOwner()` without touching internals (`checkDesignSystemHygiene`).

---

## 3. Owner-Aware Context Lookup in `drawBehind` and Click Handlers

### 3.1 Already done

- `LNode.setDraw` (`LNode.kt:2451-2478`) captures `drawOwner = currentOwner()` onto each `DrawEntry` and `drawWithContentOwner`. `LNode.setIndication` (`LNode.kt:2488-2505`) captures `indicationOwner`.
- `LNode.setClickHandler`, `clickable`, `setCombinedClickOptions`, and `captureHandlerOwner` (`LNode.kt:2965-3010`) capture `handlerOwner`, and `LNode.invokeHandler` (`LNode.kt:3018-3025`) wraps clicks, long/double clicks, key, focus, press, hover, layout callbacks (`onSizeChanged`, `onPlaced`, `onGloballyPositioned`), accessibility actions, and IME actions in `runWithOwner(owner) { handlerView { ... } }`.
- `DragHandler`, `Drag2DHandler`, and `TransformHandler` (`LNode.kt:5909-5936, 6221`) capture their own `owner` and wrap in `runWithOwner(o)`.
- Verified in `crow-ui/src/test/kotlin/crow/ui/node/HandlerOwnerContextTest.kt:56-310`.

### 3.2 Missing & minimal design

1. **`LNodeDraw.drawCustom` skips `entry.owner` during reactive redraws (`crow-signals`, `crow-ui`):**
   At `crow-ui/src/main/kotlin/crow/ui/node/LNodeDraw.kt:823`:
   ```kotlin
   if (crow.signals.currentOwner() == null && owner != null && !owner.isDisposed) {
       crow.signals.runWithOwner(owner) { block(scope) }
   } else {
       block(scope)
   }
   ```
   This guard exists because `runWithOwner` (`crow-signals/src/main/kotlin/crow/signals/Api.kt:211, 372-383`) clears `Runtime.observer = null`, which would break signal tracking inside `drawReaction.track { ... }`. The unintended consequence: during normal reactive draws, `currentOwner()` is `drawReaction` (non-null), so `entry.owner` is **ignored**. Every `drawBehind`, `drawWithContent`, and `indication` on a node sees only the context of whichever block created `drawReaction` first; `entry.owner` only works during untracked backdrop replay (`GlassEngine`, `HandlerOwnerContextTest.kt:205`).
   - **Design:** Add a tracking-preserving helper in `crow-signals` (`Api.kt`, plain JVM):
     ```kotlin
     /**
      * Runs [block] with [owner] as the active context owner while preserving the current reactive
      * tracking observer (unlike [runWithOwner], which runs untracked).
      */
     public inline fun <T> withContextOwner(owner: Owner?, block: () -> T): T
     ```
     Implementation swaps only `Runtime.owner` via `@PublishedApi internal fun swapOwner(owner: Owner?): Owner?` in `try/finally`, leaving `Runtime.observer` untouched. In `LNodeDraw.drawCustom`, replace the `currentOwner() == null` check with:
     ```kotlin
     if (owner != null && !owner.isDisposed && crow.signals.currentOwner() !== owner) {
         crow.signals.withContextOwner(owner) { block(scope) }
     } else {
         block(scope)
     }
     ```
     Zero allocations, preserves `drawReaction` tracking, and restores the exact per-entry owner on every draw and redraw.

2. **Modifier owner capture timing & single `handlerOwner` slot (`crow-ui`):**
   - `Modifier.drawBehind` (`crow-ui/src/main/kotlin/crow/ui/Draw.kt:393`), `Modifier.drawWithContent` (`Draw.kt:402`), and `Modifier.clickable` (`crow-ui/src/main/kotlin/crow/ui/Modifier.kt:489`) capture `currentOwner()` inside `applySelf` (`LNode.kt:2459, 2975`), not when the modifier is constructed. Passing `Modifier.clickable { LocalX.current }` or `Modifier.drawBehind { LocalX.current }` from a caller into a component that overrides `LocalX` around its root `Box(modifier)` resolves the component's `LocalX` instead of the caller's.
   - `NodeExt` keeps only one `handlerOwner` (`LNode.kt:5946`). `LNode.clickable` unconditionally overwrites it (`LNode.kt:2975`), whereas `setCombinedClickOptions` (`LNode.kt:2991`), `setIndication` (`LNode.kt:2498`), `onKeyEvent` (`LNode.kt:3628`), and `onFocusChanged` (`LNode.kt:3605`) use `if (e.handlerOwner == null)`. Mixing modifiers from two owners on one node routes one handler through the wrong owner.
   - **Design:** Capture `val owner: Owner? = currentOwner()` at `DrawModifier` and `ClickableModifier` / `CombinedClickableModifier` construction (falling back to `currentOwner()` in `applySelf` if constructed outside an owner, e.g. as a constant). Pass `drawOwner` into `LNode.setDraw` (already stored per `DrawEntry`, zero new `NodeExt` fields). For click handlers, store `clickOwner: Owner?` (or bind `onClick` with its owner when it differs from `e.handlerOwner`) so `clickable` never clobbers `onKeyEvent`/`onSizeChanged`'s owner and vice versa.

3. **`BackDispatcher` skips `runWithOwner` (`crow-runtime`, plain JVM):**
   `BackDispatcher.Handler` already stores `val owner: Owner?` (`crow-runtime/src/main/kotlin/crow/runtime/Back.kt:83`), yet `dispatch()` (`Back.kt:129`), `startGesture()` (`Back.kt:143`), and `commitGesture()` (`Back.kt:184`) invoke `handler.handle()` and `handler.preview?.invoke()` without `runWithOwner`.
   - **Design:** Wrap `handler.handle()` and `handler.preview?.invoke()` in a private `Handler.invoke { ... }` helper using `if (owner != null && !owner.isDisposed) runWithOwner(owner) { block() } else block()`, matching `LNode.invokeHandler`.

4. **Align `CR3002` lint rule and KDoc (`crow-compiler`, `crow-router`, `crow-query`, `crow-signals`):**
   `CrowFirCheckers.kt:197-199, 1012-1052` (tested in `CrowLintDiagnosticsTest.kt:141-185`) still emits `[CR3002] ... where no UI owner is active` on every non-`@Ui` lambda inside `@Ui` — including `Modifier.drawBehind`, `Modifier.drawWithContent`, `Modifier.clickable`, and `onBack` — directly contradicting `LNode.kt:3015` ("so context lookups such as `router()` or `LocalQueryClient.current` work inside event handlers without capturing"). Meanwhile `RouterHost.kt:38-45` and `QueryClient.kt:147-148` still tell users not to read context in click handlers.
   - **Design:**
     - Add `drawBehind`, `drawWithContent`, `Canvas`, `clickable`, `combinedClickable`, `onKeyEvent`, `onSizeChanged`, `onPlaced`, `onGloballyPositioned`, and `onBack` (known owner-restoring APIs in `crow.ui` and `crow.runtime`) to `CrowIds.ownerPreservingCallables` in `CrowFirCheckers.kt` so `CR3002` stops false-positiving on them.
     - Keep `CR3002` active for arbitrary user/third-party lambdas, coroutines (`launch { ... }`), and plain `Button(onClick = { ... })` parameters only if we cannot guarantee the callee wraps them — or document that any `@Ui` callback routed to `LNode.invokeHandler` is safe while coroutines / unowned callbacks must capture at mount (see Open Decisions). Update KDoc on `RouterHost.kt:38-45` and `QueryClient.kt:147-148` to match.

---

## 4. Unboxed `Int` Signals & Direct Pass-Through (E2 `< 0.75×` Gate)

### 4.1 Already done & current recorded numbers

- **Runtime (`crow-signals`, plain JVM):** `IntSignal`, `LongSignal`, `FloatSignal`, `DoubleSignal`, `BooleanSignal` and their `*SignalNode` implementations, factories (`intSignal`, etc.), and delegates already exist (`crow-signals/src/main/kotlin/crow/signals/PrimitiveSignals.kt:15-658`), implementing `IntProp`..`BooleanProp` (`Props.kt:16-43`; tested in `PrimitiveSignalsTest.kt`).
- **Compiler (`crow-compiler`, plain JVM):**
  - `directSignalProp` + `isStableSignalRef` pass bare `state.intValue` / `flag.booleanValue` directly as `IntProp`/`BooleanProp` with zero `IntTable`/`IntSlot` (`crow-compiler/src/main/kotlin/crow/compiler/UiScopeLowering.kt:1124-1185, 1787, 2355-2356, 2641-2647`; tested in `E2OptimizationTest.kt:71-111, 296-379`).
  - 1-branch `uiIf` (`uiIfDirect`, `uiIfProp`) removes `uiSwitch` selector lambdas (`UiScopeLowering.kt:235-245, 2305-2380`; `E2OptimizationTest.kt:114-215`).
  - Dead `readProp` check on the conditional-liveness static path is fixed (`UiScopeLowering.kt:2659-2668`; `E2OptimizationTest.kt:218-259`).
  - Local `var n by intSignal(0)` lowers into `LocalGraph` (`UiScopeLowering.kt:1060-1068, 1113-1118`; `E2OptimizationTest.kt:262-293`).
- **E2 harness (`benchmarks/e2/`):** `benchmarks/e2/generate.py:135-144` already emits `state: IntSignal` and `state.intValue`, and `benchmarks/e2/app_code.py:24, 51` already excludes R8-merged framework methods in `e2.app.ScreensKt`/`ComponentsKt`.
- **Recorded E2 numbers (pre-`IntSignal`, `docs/benchmarks/E2.md:3, 79-81, 100-106` & `docs/research/code-size.md:5, 86-87`):**
  - **35% dynamic (gate ratio):** Crow **270.2 KB** (**266.7 KB** excl. merged framework) vs Compose **339.7 KB** = **0.795×** (**0.785×**); **570** (**554**) methods vs **493** = **1.16×**; **166** app classes vs **140** = **1.19×**. (10% dynamic: **0.63×**; 60% dynamic: **0.89×**.)
  - **Gates:** DEX bytes `≤ 0.75×` (not yet recorded as crossed), app classes `≤ 1.0×` (restated gate, currently 1.19×), original methods `≤ 0.8×` (reported, currently 1.16×), cold-start TTID `≤ 0.8×` on Android Go (Snapdragon 695 measured at **0.78–0.79×** in `E2.md:68-69`; Android Go unmeasured).
  - **Projection in `docs/research/code-size.md:16, 162, 179`:** `IntSignal` + `directSignalProp` alone was projected at **−23–28 KB** structural (**−43–48 KB** on E2 with `onClick` R8 parity) → **~0.65–0.67×** Compose, well under `0.75×`, plus `uiIf` (**−3.4 KB, −7 classes**) and static `readProp` fix (**−1–2 KB**). **None of these post-landing measurements are recorded yet in `docs/benchmarks/E2.md`.**

### 4.2 Missing & minimal design

1. **Baseline re-measurement of shipped E2 (before writing any new compiler code):**
   Run `benchmarks/e2/sweep.sh` and `benchmarks/e2/breakdown.py` on current `main` (rebuilding `e2-crow` with `--rerun-tasks` per `AGENTS.md`) to measure the exact current DEX bytes, method count, and app-class count against Compose, and record them in `docs/benchmarks/E2.md`.

2. **Direct pass-through for reference `Read<T>` / `Signal<T>` (`crow-signals`, `crow-compiler`, plain JVM):**
   Today `Read<out T>` (`crow-signals/src/main/kotlin/crow/signals/Read.kt:12-21`) does not extend `Prop<T>` (`Props.kt:10-13`), and `directSignalProp` (`UiScopeLowering.kt:1154-1185`) returns `null` for `Prop<T>`. Passing a bare `title.value` (on `Signal<String>` or `Derived<String>`) to a `@Ui` `String` parameter still allocates a `RefTable` entry + `RefSlot` (or a standalone `Prop<String>` lambda).
   - **Design:**
     - In `crow-signals/src/main/kotlin/crow/signals/Read.kt`: make `public interface Read<out T> : Prop<T>` with a default `override fun get(): T = value`. `IntSignal`..`BooleanSignal` already implement `IntProp`..`BooleanProp` whose `get()` returns a primitive; Kotlin merges `get(): Int` from `Prop<Int>` and `IntProp` into one override and emits a bridge (`get()Ljava/lang/Object;` beside `get()I`), which should be legal, but CC4 must prove it compiles under explicit API and passes `checkApi` before anything depends on it. Fallback if it doesn't: only `SignalNode<T>` and `DerivedNode<T>` implement `Prop<T>`.
     - In `UiScopeLowering.kt:1154-1185`: extend `directSignalProp` so when `getterClass == refProp` and `arg` is `<get-value>` or `invoke()` on a stable non-null `Read<T>` whose type is assignable to the getter's `Prop<T>` type argument, return `recv` directly (eliminating `RefTable` + `RefSlot` for all bare reference reads in real apps).

3. **Contingency E2 lever — single combined `ThunkTable` per UI function (`crow-signals`, `crow-compiler`):**
   Only if step 1 + 2 do not clear `≤ 0.75×` (or to reduce register pressure in `Screen*` / move toward the `≤ 1.0×` app-class gate): replace the up-to-five `$tableRef`/`$tableInt`/`$tableFloat`/`$tableBoolean`/`$tableLong` local variables (`UiScopeLowering.kt:1898-1910`) with one `@GeneratedCodeApi public interface ThunkTable` (default methods throwing `UnsupportedOperationException`, implemented by one anonymous/local table per UI function when total dynamic entries ≥ 2 across all kinds). Frees 4 live registers across call sites (`docs/research/code-size.md:181-184`). Must be verified with `breakdown.py --disassemble` under R8 because R8's register allocator and horizontal class merging can regress on shape changes (`E2.md:96`).

---

## 5. Build Slices, Tests & Measurement Plan

All slices keep `crow-signals`, `crow-runtime`, `crow-motion`, `crow-query`, and `crow-compiler` strictly plain JVM (`checkCorePurity`) and free of design-system imports (`checkCoreIndependence`, `checkDesignSystemHygiene`). Any public API change updates `<module>/api/*.api` via `gradle updateApi`. After any `crow-compiler` edit, rebuild dependent modules and APKs with `--rerun-tasks`.

| Slice | Scope & Modules | Tests (unit + property) |
|---|---|---|
| **CC1** | `Owner.dispose()` clears `activeSignal` + `isActive` (`crow-signals`); `Animatable.bindToOwner` (`crow-motion`); `BackDispatcher` restores `handler.owner` (`crow-runtime`) | Unit tests in `crow-signals`, `crow-motion`, `crow-runtime`; **property test** over random trees of `Owner` (`setActive`, nested `setActive`, `dispose` in arbitrary orders) asserting `owner.isActive == owner.active.peek() == (!owner.isDisposed && ancestorsActive)` and zero subscriber leaks after disposal |
| **CC2** | `CrowActivity.onStop`/`onStart` toggles `rootOwner.setActive` (`crow-ui`); `QueryObserver` foreground/resume policy alignment (`crow-query`); `Pager` neighbor page deactivation (`crow-ui`); `NodeAnimator` + `ShaderTimer` + `IndicationClock` respect `Owner.active` (`crow-ui`) | Headless `crow-ui-test` tests for `NodeAnimator`/`ShaderTimer`/`IndicationClock` pausing on `owner.setActive(false)` **without** setting `isDormant`, `Pager` neighbor page deactivation/reactivation, and `CrowActivity` Robolectric `onStop`/`onStart` pausing `loopingPhase` & `animateFloat`; `crow-query` tests for `revalidateOnForeground = false` under root deactivation |
| **CC3** | `withContextOwner` in `crow-signals`; `LNodeDraw.drawCustom` per-entry owner during reactive redraws; modifier construction-time owner capture + separate `clickOwner` (`crow-ui`); align `CR3002` + KDoc (`crow-compiler`, `crow-router`, `crow-query`) | `crow-signals` unit + **property test** verifying `withContextOwner` preserves arbitrary nested `Runtime.observer` stacks across exceptions and returns; `HandlerOwnerContextTest` extended with two `drawBehind` entries under distinct `LocalTag` overrides during reactive redraw + caller-vs-child context override on `Modifier.clickable`/`drawBehind`; `CrowLintDiagnosticsTest` updated for `CR3002` |
| **CC4** | Re-measure E2 as shipped (`sweep.sh`, `breakdown.py`) and record in `docs/benchmarks/E2.md`; add reference `Read<T>` direct pass-through (`crow-signals`, `crow-compiler`) and re-measure | `E2OptimizationTest` verifying bare `Signal<String>.value` / `Derived<String>.value` emits zero `RefSlot`/`RefTable` (plus `open val` negative test); `PrimitiveSignalsTest` confirming `IntSignal` + `Read<Int> : Prop<Int>` has no JVM bridge conflict; mutation test breaking `directSignalProp` |
| **CC5** | *(Contingency, only if CC4 misses `≤ 0.75×` or to pursue `≤ 1.0×` app classes)*: single combined `ThunkTable` (`crow-signals`, `crow-compiler`) + real-device TTID run | `E2OptimizationTest` + full `crow-compiler:test` + `e2-crow` `breakdown.py` R8 register-allocation check |

### Measurement plan (real-device requirements per `AGENTS.md`)

1. **Host DEX / code-size measurements (reproducible without a device):**
   - `benchmarks/e2/sweep.sh` (10%, 35%, 60% dynamic, `measure` R8 full-mode APKs built with `--rerun-tasks`) + `benchmarks/e2/breakdown.py <apk> --disassemble`.
   - Record Crow vs Compose app-code bytes, methods, app classes, and whole APK size in `docs/benchmarks/E2.md`.
2. **Real-device measurements (required before claiming TTID or runtime wins):**
   - **Snapdragon 695 phone (existing baseline device):** `benchmarks/e2/ttid.sh 21 0` (21 interleaved cold starts, `-m verify` and `-m speed-profile`), committing raw `.jsonl` under `docs/benchmarks/`.
   - **Android Go gate device (required to close the RFC `TTID ≤ 0.8×` gate):** same `ttid.sh 21 0` protocol on a real Android Go device (or Firebase Test Lab low-RAM phone per `docs/ROADMAP.md:60`), committing raw `.jsonl` under `docs/benchmarks/`.
   - **Visual/emulator check for CC2/CC3:** verify `apps/showcase` on an Android emulator/device across background→foreground resume (animations pause and resume cleanly, no stuck splash or dead back button) and `Pager` swipe.

---

## 6. Open Decisions for Review

1. **`CrowActivity.onStop()` → `rootOwner.setActive(false)` vs `QueryPolicy.revalidateOnForeground`:** When `rootOwner` reactivates on `onStart()`, `QueryObserver`'s `owner.active` effect fires. Should `QueryObserver` check `def.policy.revalidateOnForeground` for **all** `owner.active` resumes (simplest: one policy flag), or add `QueryPolicy.revalidateOnResume: Boolean = true` / distinguish root-foreground from screen-reveal?
2. **`CR3002` scope after owner restoration:** Exempting `Modifier.drawBehind`, `Modifier.drawWithContent`, `Modifier.clickable`, `Modifier.combinedClickable`, `Modifier.onKeyEvent`, `onSizeChanged`/`onPlaced`/`onGloballyPositioned`, and `onBack` removes false positives on core APIs. Should `CR3002` **keep** warning on `Button(onClick = { router().push(...) })` (because FIR cannot prove an arbitrary `@Ui` function routes `onClick` through `LNode.invokeHandler`, and design systems could defer or run it in a coroutine), or should `crow-compiler` also recognize an opt-in `@OwnerPreserving` parameter annotation on `ButtonBase` / `Button`?
3. **Contingency CC5 (`ThunkTable`):** Defer CC5 until CC4's real `sweep.sh` numbers are recorded — if `IntSignal` + `directSignalProp` + `uiIf` + `Read<T>` pass-through already land at `~0.65×`, is the `≤ 1.0×` app-class gate worth tackling now or deferring to Phase 2?

## 7. Decisions (Claude review, 2026-12-08)

1. **One flag.** `QueryObserver` checks `revalidateOnForeground` for every `owner.active` resume, app foreground and screen reveal alike; no `revalidateOnResume`. Document it on `QueryPolicy`. Apps that still call `QueryClient.onForeground()` rely on the existing deduplication.
2. **CR3002:** CC3 exempts only the core owner-restoring APIs listed in §3.2 item 4. Whether arbitrary `@Ui` callbacks such as `Button(onClick)` need an `@OwnerPreserving` annotation is decided after CC3 by counting the `CR3002` warnings left in `apps/showcase` and `apps/raven`.
3. **CC5 waits** for CC4's measured E2 numbers. The `≤ 1.0×` app-class gate moves to Phase 2 unless CC4 lands close to it.
   **Outcome (CC4, 2026-12-08):** E2 at 35% dynamic is 0.683× Compose in DEX bytes (gate met), 1.06× in methods and 1.12× in app classes ([E2.md](../benchmarks/E2.md)). Not close to `≤ 1.0×`, so CC5 moves to Phase 2. `Read<T>` could not extend `Prop<T>` (it would box every `IntProp` read); CC4 shipped the fallback: `SignalNode`/`DerivedNode` implement `Prop<T>` and the compiler passes `propOf(read)`.
4. **Order:** CC1 → CC2 → CC3 → CC4. CC2's `CrowActivity.onStop` change affects every app, so it gets an emulator check of `apps/showcase` and Raven (background, foreground, animations, back) before merge.
