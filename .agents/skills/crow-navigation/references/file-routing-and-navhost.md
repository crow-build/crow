# Crow File-Based Routing, `NavHost`, Transitions & Predictive Back Reference

Packages: `crow.router` (`:crow-router`), `crow.runtime` (`:crow-runtime`), `crow.ui` (`:crow-ui`), Gradle plugin `id("build.crow.routes")`.

## File-Based Routing (`build.crow.routes` + `crow.router`)

### Gradle Setup
```kotlin
plugins {
    alias(libs.plugins.android.application)
    id("build.crow.routes")
}
dependencies {
    implementation(project(":crow-router"))
}
crowRoutes {
    // Defaults: packageName = "${android.namespace}.routes"
    //           routesDir   = src/main/kotlin/<packageName>/ (falls back to src/main/routes)
}
```
Runs cacheable `generateRoutes` task producing `Routes` (`object Routes`, nested route data objects/classes, and `Routes.table: RouteTable`). Combine feature modules via `appTable + featureTable`.

### Route Config & Pages
```kotlin
// src/main/kotlin/my/app/routes/brew/_id.kt
package my.app.routes.brew

val brewDetailConfig = routeConfig<Routes.Brew.Id> {
    stack = RouteStack.ActiveTab     // Own (default) | ActiveTab | Root
    presentation = Presentation.Push // Push (default) | Sheet | Dialog | FullScreen (non-Push always on Root)
    deepLink = true                  // opt-in! Router.open() rejects routes unless true
    parent = { Routes.Brews }        // synthetic parent chain for cold deep links (up to 16 hops)
    guard = { auth.isSignedIn }      // reactive! flipping false prunes entries & navigates to onDenied
}

@Page @Ui fun BrewDetailScreen(id: Int, section: BrewSection = BrewSection.Recipe) {
    val router = router() // capture at mount!
    // Update query param in place without remounting:
    // router.updateQuery<Routes.Brew.Id> { it.copy(section = BrewSection.Notes) }
}
```
- **Tab layout (`_group_main/_layout.kt`):**
  ```kotlin
  @TabsLayout("brews", "beans", "studio")
  @Ui fun MainTabsLayout(@Once tabs: TabsScope) {
      // tabs.tabs: List<TabSpec>, tabs.selected: Int, tabs.reselections: Int, tabs.select(index)
      Box(Modifier.fillMaxSize()) {
          SelectedTab(tabs) // lazily mounts each tab on first visit & keeps dormant tabs alive
          MyTabBar(selected = tabs.selected, onSelect = { tabs.select(it) })
      }
  }
  ```
  - Each tab root (`brews.kt` or `brews/index.kt`) must not require parameters and configures tab metadata via `routeConfig<Routes.Brews> { tab { title = "Brews"; icon = Symbols.Rounded.LocalCafe; badge = { countOrNull } } }`.
- **Naming constraints:** `[a-z][a-z0-9_]*` only (`_` → `-` in URLs, PascalCase in `Routes`). Uppercase files are ignored. Cannot have both `users.kt` and `users/...` (use `users/index.kt`). Parameter cannot be named `url`.

### `Router`, `RouterHost` & `Link`
```kotlin
val router = Router(
    table = Routes.table,
    tabsBack = TabsBack.InitialTab, // InitialTab (Android default) | None (iOS)
    ready = { isSessionLoaded },    // Router.open() queues deep links while false
    beforeEnter = { to, from -> NavDecision.Allow }, // Allow | Cancel | Redirect(target) (max 8 hops)
    onDenied = { denied -> Routes.Login },
)

RouterHost(
    router = router,
    key = "router",
    transition = SlideNavTransition(),
    // Per change, given the route below and the route above (a pop asks with the push's pair);
    // null falls back to the page's routeConfig { transition }, then `transition`.
    transitionFor = { below, above -> if (below is Routes.Gallery && above is Routes.Photo) viewer else null },
    handleDeepLinks = true,
    splash = { SplashScreen() },
    present = { presentation, content ->
        when (presentation) {
            Presentation.Sheet -> LensSheetPresenter(content = content) // or ModalBottomSheetPresenter, or routeSheetState() + SheetBase
            else -> content()
        }
    },
)
```
- **Which links reach the app:** list them in `crow.jsonc` `android.deepLinks` (`["crow://brew", "https://example.com/app"]`, `scheme://host[/path]`, needs `@CrowApp`). Each becomes a `VIEW` + `BROWSABLE` intent filter on the generated activity (`https` ones with `autoVerify`); no hand-written `AndroidManifest.xml`. `RouterHost(handleDeepLinks = true)` or `LocalAppHost.current.onDeepLink { }` then receives them.
- **Router verbs:** `push(route)` (dedupes identical top double-tap), `navigate(route)` (switches tab / pops to root / updates top in place / pushes), `navigate(url)` (internal; falls back to `_not_found`), `replace(route)`, `back()`, `popTo(route)`, `dismiss()` (closes modal flow from first `ModalPageNode` on `root`), `updateQuery<R> { it.copy(...) }` (throws if identity changes), `open(url, cold = false)` (external deep link; `crow://brew/5` maps host as first segment `/brew/5`; `https://host/brew/5` strips host), `flushPending()`.
- **Tracked helpers:** `router.current`, `router.canGoBack`, `isRouteFocused()` (tracked).
- **`Link` (`crow.ui`):** `Link(Routes.Settings, replace = false) { Text("Settings") }` (adds `ROLE_LINK` semantics).

---

## Imperative `BackStack` & `NavHost` (`crow.runtime`)

```kotlin
sealed interface Route {
    data object Home : Route
    data class Details(val id: Int) : Route
    data class RateModal(val id: Int) : Route, ModalRoute, ResultRoute<Int>
}

val stack = savedBackStack("app_nav", Route.Home, RouteSaver)
NavHost(stack = stack, keepAlive = 2, hold = 150.milliseconds) { route ->
    when (route) {
        Route.Home -> HomeScreen()
        is Route.Details -> DetailsScreen(route.id)
        is Route.RateModal -> RateModalScreen(route.id)
    }
}
```
- **`BackStack<R>`:** tracked `entries`, `top`, `canPop`; verbs `push`, `pop`, `replace`, `popTo(inclusive, predicate)`, `set(routes)`, `retain(keep)`.
- **Results across screens:**
  - Durable (survives screen remount, matched by creation order):
    ```kotlin
    val launchRate = stack.resultLauncher<Int> { rating -> if (rating != null) saveRating(rating) }
    // Inside RateModalScreen (capture entry at mount!):
    val entry = currentEntry()
    // On submit/cancel: entry.finish(picked) or entry.finish(null)
    ```
  - Ephemeral coroutine: `val result = stack.pushForResult(Route.RateModal(id))`.
- **Dormancy & hold:** Up to `keepAlive` covered entries stay mounted & dormant (`owner.isActive == false`); deeper ones unmount and remount with their `savedState` values (and, under `InjectHost`, the same screen `StateHolder`s, for `NavHost` screens and `RouterHost` pages too). Unready pushed screens hold the previous screen (inert) for up to `hold` (`150.milliseconds`) before revealing.

## Transitions, Shared Elements & Predictive Back (`crow.ui`, `crow.runtime`)

- **Built-in `NavTransition`s** (layer-phase, seekable for predictive back, velocity-continuous, fly shared elements):
  - `SlideNavTransition(spring = Spring.Calm)` (default: 25% parallax; modals fade + 0.94 scale)
  - `SlideOverTransition(parallax = 0.30f, coveredDim = 0.30f)`
  - `SharedAxisTransition(axis = SharedAxis.X /* X|Y|Z */, slideDistanceDp = 30f)`
  - `FadeThroughTransition(initialScale = 0.92f)`
  - `FadeTransition()`, `ScaleTransition(initialScale = 0.92f, coveredScale = 0.96f)`
  - `CupertinoSlideTransition()`, `MaterialPredictiveTransition()`, `StackedCardsTransition()`, `Cube3DTransition()`, `DepthZoomTransition()`
  - `ContainerTransformNavTransition(spring = Spring.Calm, sharedKey = null, scrimColor = 0x52000000, containerColor = 0xFFFFFFFF.toInt(), fadeEnd = 0.3f, fallbackScale = 0.88f)` — single zero-allocation overlay pass that morphs a source container (`Modifier.sharedContainer`) into the destination screen with uniform width-fit scaling (never stretching), rounded-clip interpolation to physical `DisplayCorners`, `FADE_MODE_IN` over `[0, fadeEnd]`, and live source re-resolution on pop and predictive back.
- **Shared elements & containers:**
  - `Modifier.sharedElement(key)` — flies matching unique-per-screen nodes across transitions with uniform centered-crop scaling inside a morphing rounded clip (never stretching differing aspect ratios). Copies kept off screen on the same screen (a pager's neighbour pages) are fine: the most visible one flies. Give the destination node the content's real shape (for an image viewer, `Modifier.aspectRatio(imageRatio)` centered, not `fillMaxSize`), so the morph has no letterbox jump.
  - Photo-viewer pattern: `spatialTransition(visibleDepth = 2, gesture = NavGesture.Drag(Orientation.Vertical, zone = GestureZone.FullScreen), sharedFollowsDrag = true) { p -> if (p.depth < 0f) alpha = 1f + p.depth }` via `NavHost(transitionFor = …)`, plus `Modifier.interactiveNavGesture(thatTransition)` on the viewer: the screen below stays drawn, the backdrop fades, and a drag carries the image with the finger, then flies it home or springs it back.
  - `Modifier.sharedContainer(key, cornerRadius = Dp.Unspecified)` — marks a card, row, or FAB as a container-transform source/target; anchors its visual surface stage (excluding outer padding/margins) and infers corner radii from the node's own clip/background shape when `cornerRadius` is unspecified.
- **Predictive back (`crow.runtime`):**
  ```kotlin
  onBack(
      enabled = { isExpanded },
      preview = {
          object : BackPreview {
              override fun progress(fraction: Float) { dragProgress.value = fraction }
              override fun cancel() { dragProgress.value = 0f }
              override fun commit() { isExpanded = false }
          }
      },
  ) { isExpanded = false }
  ```
  Automatically unregisters on owner cleanup and deactivates when the owner is dormant. Higher `BackLayer.order` always wins (`0L` base screen < `1L` modal route < overlay tiers).
- **Headless navigation flow tests:** Use `crow.runtime.TestNavRuntime` from `:crow-runtime-test` (`"build.crow:crow-runtime-test": "bom"` in `testDependencies`, or `testImplementation(project(":crow-runtime-test"))`) to drive `BackStack`, `PanelState`, `TabSet`, predictive `scrubBack(...)`, and `simulateProcessDeath { ... }` on the plain JVM under `crow test` without Robolectric.
