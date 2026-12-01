# Review: a `Screen` scope under every navigator

Gemini (gemini-4-neon), 2026-11-30, reviewing [SCREEN-SCOPE.md](../SCREEN-SCOPE.md) on `agent/router-gaps`.

**Verdict: revise before implementing.** Putting per-entry retention (`retainedInEntry`) in `crow-runtime` and generating one route-agnostic screen graph per `@AppGraph` is the right foundation and stays 100% pure JVM with zero design-system involvement. However, the current draft has four concrete bugs against the codebase (`createScreenGraph` breaks `KeyedScope`/`Overrides`, `CR2001` silently degrades to runtime crashes on `Screen` holders, `= inject()` page parameters hit `CR1001` and a cross-module ABI wall, and dropping `LocalScreenGraphRequest(null)` causes `ScreenGraphKey` collisions), and its codegen-side `ScreenScope` wrapping is over-built: a 3-line `LocalEntryScope` hook in `crow-runtime` removes all five build-tool/codegen plumbing sites **and** gives plain `NavHost` screens `Screen` scope automatically with zero manual wrapping.

---

## Answers to the four questions

### 1. Entry lifetime in `crow-runtime` vs `crow-inject`?

**`crow-runtime` is right.**

- Module boundaries require it: `crow-router/build.gradle.kts:15` and `crow-inject/build.gradle.kts:15` both depend only on `:crow-runtime` and stay independent of each other. Keeping retention in `crow-inject` would force either a `crow-router -> crow-inject` dependency (making DI mandatory for file routes) or a third glue module (violating `VISION.md` §2.5), **and** would still leave plain `NavHost` (`crow-runtime/src/main/kotlin/crow/runtime/Navigation.kt:1158`, used by `apps/chat` and `apps/showcase`) without per-entry retention.
- `ScreenGraphs` (`crow-inject/src/main/kotlin/crow/inject/CrowGraph.kt:300-352`) is pure entry lifecycle—it only needs `BackStack`, `Owner`, and `LocalSavedKeyPrefix`. Moving it into `navHost` (`Navigation.kt:697`) deletes ~55 lines from `CrowGraph.kt`, unifies `NavHost` / `InjectedNavHost` / `RouterHost` in one place, and gives non-DI apps a single primitive for entry-scoped `AutoCloseable` state (and can later cover `tabSetHost` in `TabSet.kt:274` across `maxAlive` eviction).

### 2. Is a route-agnostic screen graph feasible without duplicating the builder, and what is the code-size cost?

**Yes—one unified builder, and the code-size cost is small (smaller than today's per-screen graphs).**

- `buildScreenGraphClass` (`crow-compiler/src/main/kotlin/crow/compiler/inject/InjectLowering.kt:1162-1418`) already emits slots, getters, `resolve`, `canOverrideInSubtree`, and `close` for every route-less `@Scoped(Screen)` binding in every `@Inject @Ui` screen (`InjectLowering.kt:1203-1210`). Parameterizing `buildScreenGraphClass` on `screen: IrScreenDef?` (null = route-agnostic `ScreenImpl$Dynamic`) requires ~30 lines of conditional logic instead of duplicating the 255-line builder:
  - `_route` field type is `Any` instead of `screen.routeType`.
  - `invokeScreen()` is omitted when `screen == null`.
  - Route deps call a single runtime helper `requireScreenRoute(_route, Expected::class, "UserState")` instead of inlining error-formatting IR into every getter.
- **Cost for an app with $N = 30$ `@Scoped(Screen)` bindings:** one class total (not $S$ classes), $N$ `@Volatile` fields (~120 B per live back-stack entry; ~600 B for a 5-deep stack), $N$ getters (~2–3 KB DEX total), one `when (key)` in `resolve`, and one `closeSlots` array where unused slots hold `UninitializedSlot` and are skipped by a single `!==` check (`CrowGraph.kt:404`). By contrast, `InjectLowering.kt:1203-1210` currently duplicates all route-less `Screen` bindings across *every* `@Inject @Ui` screen ($O(S \times H)$).

### 3. Is the run-time route check acceptable, or is there a compile-time way?

**The run-time route-type check is necessary and acceptable for `ScreenScope`, *only if* we fix the `CR2001` hole first.**

- Why full compile-time route checking isn't general: even though generated `Routes.kt` is in the same compilation as `@AppGraph`, `inject<UserState>()` can live inside any child `@Ui` component called by a `@Page` or `NavHost` screen (`UserHeader()`), or behind a sealed `AppRoute` base in a helper. FIR does not do whole-program UI call-graph reachability, and `CrowInjectCheckers.kt:459-462` shows FIR runs per-file without guaranteed cross-file visit order.
- What *can* be checked at compile time:
  1. **Real missing bindings (`CR2001`) must still fail at compile time** (see Must-Fix #2 below—right now they silently do not!).
  2. Optionally, `InjectCallChecker` (`CrowInjectCheckers.kt:944`) can check `inject<T>()` calls that appear *lexically* inside `ScreenScope<R>(route) { ... }` when `T` is a `@Scoped(Screen)` class with a known route dependency incompatible with `R`. That is cheap (~15 lines) without pretending to do whole-program analysis.

### 4. Is `= inject()` the right way to mark an injected page parameter, vs `@Injected` or `inject<T>()` in the body?

**Read `val state = inject<UserState>()` in the body; do *not* add `= inject()` parameter skipping to `RoutesGenerator` (and do *not* add `@Injected`).**

- **Why `= inject()` breaks against Crow's compiler:**
  1. **Trips `CR1001` on every `val x = state.foo`:** `@Page @Ui fun UserPage(id: Long, state: UserState = inject())` is *not* `@Inject @Ui`. In `crow-compiler/src/main/kotlin/crow/compiler/fir/CrowFirCheckers.kt:295-310`, every non-`@Once` parameter of a non-`@Inject` `@Ui` function (other than `Read`, `Function`, or `@Props`) is flagged as reactive—so `val messages = state.messages` (`APP-STRUCTURE.md:66`) fails to compile with `CR1001` unless the user also remembers `@Once`.
  2. **Emits needless dual-slot prop code:** `crow-compiler/src/main/kotlin/crow/compiler/UiScopeLowering.kt:375-382` (`isPropCandidate`) adds a `state$p: Prop<UserState>?` parameter and rewrites every read of `state` to `readProp(state$p, state)` (`UiScopeLowering.kt:1654-1656`).
  3. **Cannot be auto-`@Once`'d safely across modules:** `UiScopeLowering.stubFor` (`UiScopeLowering.kt:461-487`) builds cross-module call stubs from Kotlin metadata, which does **not** carry default-value expressions—only a `hasDefaultValue` bit. Skipping prop lowering by inspecting `= inject()` in IR would produce mismatched JVM signatures (`NoSuchMethodError`) across module or test compilation boundaries.
  4. **Fragile text matching in `KotlinScanner`:** matching `inject()` by tokens (`KotlinScanner.kt:414-425`) misses `inject<UserState>()`, `crow.inject.inject()`, and `injectQualified<UserState, Q>()`.
- **Why `@Injected` is worse:** it adds a new annotation with unclear module ownership (`crow-router` cannot depend on `crow-inject`), forces `RoutesGenerator` to emit `crow.inject.inject()` calls (and still cannot handle `@Qualifier` without type resolution), and breaks calling `UserPage(id = 5)` directly in tests without passing `state`.
- **Why `val state = inject<UserState>()` in the body wins:**
  - Zero changes to `KotlinScanner.kt` and `RoutesGenerator.kt`; `@Page` parameters remain strictly the URL contract.
  - Zero `CR1001` / prop-lowering overhead (`val state = inject<UserState>()` is a plain local `val`, not a `@Ui` parameter).
  - Works uniformly with `injectQualified<T, Q>()`, matches `ProjectScaffolder.kt:382,457` and plain `NavHost` screens (`APP-STRUCTURE.md:129`).
  - Testing/previews already work via `createGraph<G>(...) { replace<Repo>(fake) }` or `Overrides({ replace<UserState>(fake) }) { ScreenScope(Routes.Users.Id(5)) { UserPage(5) } }` (`INJECT.md` §3, `APP-STRUCTURE.md` §7). If a page truly wants a plain constructor-style test overload, a 1-line `UserPageContent(id, tab, state)` split is plain Kotlin.

---

## Must-fix bugs and gaps in the proposal

### 1. `CrowGraph.createScreenGraph` is missing `uiParent: CrowGraph` (breaks `@KeyedScope` and `Overrides`)

- **Where:** `SCREEN-SCOPE.md:38`, `CrowGraph.kt:153-160, 451-467`, `InjectLowering.kt:822-823, 900, 953`.
- **What breaks:** When `ScreenScope` runs under `ScopeHost(Session::class)` or `Overrides { replace<UserState>(fake) }`, `LocalCrowGraph.current` is `KeyedScopeImpl$Session` or `OverrideCrowGraph`, whose `createScreenGraph` delegates up to `MyGraph.CrowImpl`. Without `uiParent`, `CrowImpl` sets the new screen graph's `_parent` to `this` (`CrowImpl`), **skipping every `KeyedScope` and `Overrides` layer in between**: `@InScope(Session)` bindings crash with `No binding` and `Overrides` replacements are silently ignored.
- **Fix:** Match `createKeyedScope` (`CrowGraph.kt:158`):
  ```kotlin
  public fun createScreenGraph(route: Any, owner: Owner, uiParent: CrowGraph): CrowGraph =
      parent?.createScreenGraph(route, owner, uiParent)
          ?: throw IllegalStateException("No screen graph registered in $this")
  ```
  Also add `createScreenGraph` to `CROW_GRAPH_FN_NAMES` and `generateFunctions` in `crow-compiler/src/main/kotlin/crow/compiler/inject/CrowInjectDeclarationGenerator.kt:300-361, 388` so `CrowImpl` actually declares the override in FIR.

### 2. `CR2001` silently turns forgotten dependencies on `@Scoped(Screen)` holders into runtime crashes

- **Where:** `SCREEN-SCOPE.md:40`, `crow-compiler/src/main/kotlin/crow/compiler/inject/CrowInjectCheckers.kt:613-644, 797`.
- **What breaks:** `SCREEN-SCOPE.md:40` claims "`CR2001`–`CR2007` still check the graph's closure." Today, Step 5 (`CrowInjectCheckers.kt:625-629` and `797`) **skips every unresolved non-default dependency** of a `Screen`/`Subtree` binding, assuming Step 7 (`664-691`) will catch real missing bindings on every `@Inject @Ui` screen. Holders used only under `RouterHost` or plain `NavHost` are **never** visited by Step 7. So:
  ```kotlin
  @Inject @Scoped(Screen::class)
  class UserState(route: Routes.Users.Id, missing: ForgottenRepo) : StateHolder()
  ```
  passes FIR with **zero errors**, and `InjectLowering` cannot tell `ForgottenRepo` apart from a route type—either crashing IR or emitting `requireScreenRoute(route, ForgottenRepo::class, "UserState")` at runtime!
- **Fix:** Tighten Step 5 (`CrowInjectCheckers.kt:613-644`) so an unresolved non-default dependency of a `@Scoped(Screen)` (or `Unscoped` reached from it) binding is treated as a route **only when**:
  1. its type implements `crow.router.Route` (checked via `collectAllSupertypeClassIds`, `CrowInjectCheckers.kt:1135`), **or**
  2. its key matches an `@Inject @Ui` screen's `routeKey`, **or**
  3. its parameter is named `route` (matching `CrowInjectCheckers.kt:755`, `APP-STRUCTURE.md:61`, `INJECT.md:43`, and `SCREEN-SCOPE.md:53`)—and at most one distinct route type per `Screen` binding closure.
  Everything else reports `CR2001` at compile time (with a hint: *"if this is a screen route, name the parameter `route` or implement `crow.router.Route`"*). Use the exact same rule in `InjectLowering` when deciding which dep gets `requireScreenRoute`.
- Also update `CR2006` (`CrowInjectCheckers.kt:1010-1012`) to treat `@Page @Ui` functions (`AnnotationRetention.SOURCE`, visible in FIR) the same as `@Inject @Ui` so `Overrides { replace<ScreenHolder>(...) }` inside a `@Page` fails at compile time as well as runtime.

### 3. The route-agnostic screen graph misses `Unscoped` bindings, `resolve(route)`, and `canOverrideInSubtree`

- **Where:** `SCREEN-SCOPE.md:38`, `InjectLowering.kt:1203-1215, 1360-1403, 1880-1891`.
- **What breaks:**
  1. `rootResolvableUnscoped` (`InjectLowering.kt:1880-1891`) excludes every `@Inject` / `@Provides` unscoped binding that transitively depends on a `Screen` holder, a `KeyedScope` binding, or a route (e.g., an unscoped presenter over a `Screen` holder—already tested for `@Inject @Ui` in `InjectLoweringTest.kt:846`). If `ScreenImpl$Dynamic` only includes `b.scope == InjectIds.Screen` (as `SCREEN-SCOPE.md:38` says), any `Screen` holder depending on an unscoped helper—or any screen calling `inject<DetailsPresenter>()`—fails in IR or at runtime.
  2. `resolve(key)` on `ScreenImpl$Dynamic` must also satisfy `inject<Routes.Users.Id>()` (the bound route itself, e.g., by checking `key == _route::class.qualifiedName` before delegating to `_parent.resolve(key)`), otherwise `inject<MyRoute>()` fails inside `ScreenScope` even though it works in `InjectedNavHost` (`InjectLowering.kt:1362-1365`).
  3. `canOverrideInSubtree(key)` must return `false` for every `Screen`-scoped binding (and the bound route), matching `InjectLowering.kt:1392-1402`.
- **Fix:** Include all `Screen`-scoped bindings **plus** all unscoped bindings not in `rootResolvableUnscoped(plan)` (filtering out any whose deps are unsatisfied outside `KeyedScope`/route) in `ScreenImpl$Dynamic`, and emit the route match in `resolve` and `canOverrideInSubtree`.

### 4. Deleting `LocalScreenGraphRequest(null)` breaks inline/nested `ScreenScope` or `routes.mount`

- **Where:** `SCREEN-SCOPE.md:27`, `CrowGraph.kt:365-372, 425-436`, `InjectLowering.kt:1097`.
- **What breaks:** Today `mountInjectedScreen` (`CrowGraph.kt:431`) sets `LocalScreenGraphRequest(null)` so that an inline sub-screen mounted inside a screen (outside a nested `navHost`) gets its own mount-scoped graph rather than colliding with the enclosing entry's graph. Replacing `obtainScreenGraph` with a bare `retainedInEntry(ScreenGraphKey, create)` removes that guard: an inline `ScreenScope(routeB)` or `routes.mount(routeB, ...)` inside Screen A hits `ScreenGraphKey` in Screen A's entry map, silently returns Screen A's graph (with `routeA` bound!), and crashes `irCast(..., ScreenImpl$B)` at `InjectLowering.kt:1097` with `ClassCastException`.
- **Note:** Clearing `LocalEntryRetention(null)` would break user calls to `retainedInEntry(myKey)` inside a screen!
- **Fix:** Keep `LocalEntryRetention` set for the whole entry, and have `crow-inject` track `private val LocalScreenGraphEntry: Context<NavEntry<*>?> = contextOf(null)`. `obtainScreenGraph` uses `retainedInEntry(ScreenGraphKey, create)` **only when** `val entry = untrack { CurrentEntry.current }; entry != null && untrack { LocalScreenGraphEntry.current } !== entry`, and installs `LocalScreenGraphEntry(entry)` around the screen's UI. A nested `NavHost` sets a new `CurrentEntry` (`innerEntry !== outerEntry`), so it still retains its own graph; an inline `ScreenScope` inside the same entry falls back to a fresh mount-scoped graph; user `retainedInEntry(otherKey)` inside any screen keeps working.

### 5. `retainedInEntry` lifecycle edge cases: `clearForwardHistory()` leak, cleanup order, and fallback owner

- **Where:** `Navigation.kt:262-275, 1077, 1118-1127`, `CrowGraph.kt:284-286, 365-372`, `crow-signals/src/main/kotlin/crow/signals/Owner.kt:17, 217`.
- **What breaks:**
  1. **Forward-history leak:** `BackStack.clearForwardHistory()` (`Navigation.kt:262-275`) mutates only `forwardList.value`, **not** `stack.entries`. Both `InjectedNavHost` (`CrowGraph.kt:286`) and `navHost` (`Navigation.kt:1077`) only observe `stack.entries`. Calling `clearForwardHistory()` leaves retained values for popped forward entries alive until `navHost` disposes. **Fix:** in `navHost`'s retention cleanup effect, observe both `stack.entries` and `stack.forwardEntries` (`renderEffect({ stack.entries to stack.forwardEntries })` or a separate lightweight effect reading `stack.forwardEntries`).
  2. **Cleanup order on host disposal:** `Owner` runs cleanups LIFO (`Owner.kt:17`). In `navHost` (`Navigation.kt:1118-1127`), call `retained.closeAll()` **inside `navHost`'s `onCleanup` *after* disposing `mounted.values` and `ghosts`** (not registered after `navHost`'s `onCleanup`), guaranteeing retained holders always close *after* every screen's UI.
  3. **Outside-`navHost` fallback owner:** `CrowGraph.kt:368-370` runs `create()` on the caller's `currentOwner()`, and `closeSlots` (`CrowGraph.kt:413`) calls `owner.dispose()`—disposing the caller's owner if the retained value is closed early or has sibling cleanups. Have `retainedInEntry`'s outside-`navHost` fallback create a child `root` for `create()` (closing value then disposing that child root in `onCleanup`), so it matches the inside-`navHost` contract (`currentOwner()` is the retained value's own owner).

### 6. Under-specified: `RouterHost` in-place query updates (`updateQuery`) and `RouterHost` without `InjectHost`

- **Where:** `SCREEN-SCOPE.md:44`, `Router.kt:19-35, 211-222`, `RoutesGenerator.kt:580, 591`.
- **Two traps:**
  1. **Live query params vs initial route snapshot:** `PageNode.live` (`Router.kt:28`) is a `Signal<Route>` updated in place by `router.updateQuery(...)`. Because `ScreenScope` takes `@Once route: Any` and retains the graph for the entry's lifetime, a `StateHolder(route: Routes.Users.Id)` receives the **initial** route (path params + initial query) and does **not** see later query updates unless updated explicitly (or given `Read<R>`). Document this clearly in KDoc and read `untrack { node.route }` (not a tracked `route.value`) when creating the screen graph.
  2. **`RouterHost` without `InjectHost`:** If `RoutesGenerator` wraps every page in `ScreenScope(...)` whenever `crow-inject` is on the classpath, any app or headless test (`benchmarks/e1`, previews) that has `crow-inject` on the classpath and mounts `RouterHost(router)` without `InjectHost(graph)` will crash immediately if `ScreenScope` throws on `LocalCrowGraph.current == null`. (This disappears completely under the simpler design below.)

---

## A simpler design that meets the same goal (zero glue, zero codegen plumbing)

`SCREEN-SCOPE.md` §3 proposes plumbing a `hasInject: Boolean` flag through **five** codegen entry points (`build-logic/src/main/kotlin/crow/routes/gradle/RoutesPlugin.kt:131`, `build-logic/src/main/kotlin/crow/app/gradle/CrowAppPlugin.kt:476`, `crow-build/src/main/kotlin/crow/build/android/AndroidBuildPipeline.kt:181, 563`, `crow-build/src/main/kotlin/crow/build/android/TestRunner.kt:600`, `crow-build/src/main/kotlin/crow/build/lsp/CrowLspServer.kt:427`)—including standalone Gradle projects like `benchmarks/e1/build.gradle.kts:5` that have no `crow.jsonc`—just to emit `crow.inject.ScreenScope(route.value) { ... }` in `Routes.kt`, while still forcing plain `NavHost` users (`apps/chat/src/main/kotlin/crow/chat/ChatApp.kt:124`) to write `ScreenScope(route) { ... }` manually in every `when` branch.

**We can eliminate all of that with one context hook in `crow-runtime`:**

1. **In `crow-runtime` (`Navigation.kt`):**
   - Add `retainedInEntry(key, create)` inside `navHost` (with the fixes in Must-Fix #5).
   - Add a 1-line hook context:
     ```kotlin
     /** Optional per-entry wrapper installed by a DI host (e.g. `InjectHost`) to bind a screen scope. */
     public val LocalEntryScope: Context<((route: Any, scope: UiScope, mount: (UiScope) -> Unit) -> Unit)?> = contextOf(null)
     ```
   - In `NavHost` (`Navigation.kt:1166-1171`), if `val wrap = untrack { LocalEntryScope.current }` is non-null, call `wrap(entry.route, scope) { inner -> invokeUi({ content(entry.route) }, inner) }`.
2. **In `crow-router` (`RouterHost.kt`):**
   - Change `RouteStackHost` (`RouterHost.kt:126`) to call `navHost(...)` directly instead of `NavHost(...)` (so `TabsNode` and `NotFoundNode` aren't wrapped with bogus `RouteNode` screen graphs).
   - In `RoutePageBody` (`RouterHost.kt:199-205`), if `val wrap = untrack { LocalEntryScope.current }` is non-null, call `wrap(untrack { node.route }, scope) { inner -> node.spec.render(node.live, inner) }` (inside `Errored` when `_error.kt` exists).
   - `crow-router` still has **zero** dependency on `crow-inject`.
3. **In `crow-inject` (`CrowGraph.kt`):**
   - `InjectHost(graph)` (`CrowGraph.kt:224`) provides `LocalEntryScope(::mountEntryScreenScope)` alongside `LocalCrowGraph(graph)`. `mountEntryScreenScope` reads `LocalCrowGraph.current` **dynamically at entry mount time** (picking up any intervening `ScopeHost` or `Overrides`), obtains the entry's screen graph via `obtainScreenGraph { parent.createScreenGraph(route, currentOwner()!!, parent) }` (guarded by `LocalScreenGraphEntry`, Must-Fix #4), and installs `LocalCrowGraph(screenGraph)` around `mount(scope)`.
   - Keep `@Ui public fun ScreenScope(@Once route: Any, @Once content: @Ui () -> Unit)` as a small public helper (calling the exact same function, throwing if `LocalCrowGraph.current == null`) for isolated previews, headless unit tests without a `NavHost`, and custom hosts (`PanelsHost`, `TabSetHost`).
   - `InjectedNavHost` (`CrowGraph.kt:287`) already calls `navHost(...)` directly and uses `routes.mount(...)`, so it is completely unaffected.
4. **In `crow-codegen` / `crow-build` / `build-logic`:**
   - **Zero changes.** `KotlinScanner`, `RoutesGenerator`, `RoutesPlugin`, `CrowAppPlugin`, `AndroidBuildPipeline`, `TestRunner`, and `CrowLspServer` stay untouched. `checkBuildParity` cannot drift. Hand-written `RouteTable`s in tests also get `Screen` scope for free. `RouterHost` without `InjectHost` has zero overhead and never crashes. And plain `NavHost` apps (`apps/chat`) get per-entry `Screen` scope automatically without wrapping every `when` branch.

---

## Revised slices

1. **`crow-runtime` + `crow-inject` entry retention:** add `retainedInEntry` (handling `clearForwardHistory`, LIFO close after UI/ghosts, child `root` fallback) and `LocalEntryScope` in `Navigation.kt`; delete `ScreenGraphs` and `LocalScreenGraphRequest` in `CrowGraph.kt`, replacing with `retainedInEntry` + `LocalScreenGraphEntry`; wire `NavHost` and `RouterHost` (`RouteStackHost` -> `navHost`, `RoutePageBody` -> `LocalEntryScope`). Keep existing 100-seed fuzz test green and add a `clearForwardHistory` + `keepAlive` property test.
2. **`crow-compiler` + `crow-inject` dynamic screen graph:** add `createScreenGraph(route, owner, uiParent)` to `CrowGraph` and `CrowInjectDeclarationGenerator`; unify `buildScreenGraphClass(screen: IrScreenDef?)` to emit `ScreenImpl$Dynamic` (with non-root unscoped bindings, `resolve(route)`, `canOverrideInSubtree`, `requireScreenRoute`); fix `CrowInjectCheckers` Step 5 so genuine missing bindings on `@Scoped(Screen)` holders still fail `CR2001` (and `@Page` fails `CR2006`); expose `ScreenScope` and install `LocalEntryScope` in `InjectHost`.
3. **End-to-end verification:** tests for `NavHost` + `InjectHost` (with `ScopeHost` and `Overrides`), `RouterHost` + `InjectHost` (tabs, `keepAlive`, `updateQuery`, `_error.kt`, and `RouterHost` without `InjectHost`), `ScreenScope` in isolated preview/test, and updating `benchmarks/e1`'s file-routes demo to use a `@Scoped(Screen)` holder headlessly.
