---
name: crow-navigation
description: >-
  Build navigation, file-based routing, route transitions, shared elements, predictive
  back, overlays, sheets, dialogs, popups, tooltips, and guided tours in Crow:
  build.crow.routes plugin (@Page, @Layout, @TabsLayout, routeConfig, _layout, _group_*,
  _id, __path, _error, _not_found, Router, RouterHost, Link), imperative BackStack and
  NavHost (ModalRoute, ResultRoute, keepAlive, onBack, NavTransition, sharedElement,
  sharedContainer, ContainerTransformNavTransition),
  Overlay primitives (DialogBase, PopupBase, SheetBase, BalloonBase, TooltipBase,
  SpotlightScrim, AnchorRef, OverlayQueueState), and crow-guide (Tip, TipCenter,
  InlineTip, TipBalloon, tour, TourController, TourHost). Use whenever structuring
  screens, routes, deep links, sheets, modals, popovers, or onboarding tours in Crow.
license: Apache-2.0
metadata:
  framework: crow
  version: "0.1.3"
---

# Crow Navigation, Overlays & Guided Tours

Crow provides two composable navigation layers over the same `BackStack` + `NavHost` + predictive-back engine, plus a unified `Overlay` primitive and `crow-guide` onboarding system.

## Choosing Your Navigation Approach

| Need | Use | Module / Plugin |
|---|---|---|
| Multi-screen app with typed URLs, tabs, deep links, guards, query params | **File-based routing:** `id("build.crow.routes")` + `Router` + `RouterHost` | `crow.router` + `build.crow.routes` |
| Custom stack, modal result routes (`ResultRoute<T>`), or embedded mini-flows | **Imperative stack:** `BackStack<R>` + `savedBackStack` + `NavHost` | `crow.runtime` |
| Dialogs, popups, bottom sheets, balloons, tooltips, spotlights, snackbars | **`Overlay` primitive** & unstyled bases (`DialogBase`, `PopupBase`, `SheetBase`, `BalloonBase`, `TooltipBase`, `SpotlightScrim`) | `crow.ui` |
| Rule-driven contextual tips & multi-step cross-screen spotlight tours | **`crow-guide`:** `TipCenter`, `InlineTip`, `TipBalloon`, `TourController`, `TourHost` | `crow.guide` |

## File-Based Routing (`build.crow.routes`) Cheat Sheet

Place lowercase route files in `src/main/kotlin/<namespace>/routes/` (files starting with an **uppercase** letter are skipped as helpers).

| File / Folder | Generated URL | Generated `Routes` Type | Role |
|---|---|---|---|
| `_layout.kt` | — | Wraps app or tab stack | `@Layout @Ui fun(content)` or `@TabsLayout("a", "b") @Ui fun(@Once tabs: TabsScope)` |
| `_group_main/` | *(omitted)* | *(omitted from namespace)* | Groups tabs/screens without affecting URL or class path |
| `brews.kt` / `index.kt` | `/brews` / `/` | `Routes.Brews` / `Routes.Index` | Static page (`@Page @Ui fun ...`) |
| `brew/_id.kt` | `/brew/{id}` | `Routes.Brew.Id(id: Int, ...)` | Path param (`id` = identity) + optional query params (live props!) |
| `docs/__path.kt` | `/docs/{path...}` | `Routes.Docs.Path(path: List<String>)` | Catch-all rest param (files only, last segment) |
| `_error.kt` | — | Ancestor `Errored` boundary | `@Ui fun(error: Throwable, retry: () -> Unit)` *(no `@Page`)* |
| `_not_found.kt` | — | Unmatched URL fallback | `@Ui fun(url: String)` or `@Ui fun()` *(no `@Page`)* |

- **Path params** = route identity (non-null, no default, `String`/`Int`/`Long`/`Boolean`/`enum` only — no `Float`/`Double`).
- **Query params** = live props updated in place via `router.updateQuery<Routes.X> { it.copy(tab = ...) }` (must have compile-time literal/enum default or be nullable defaulting to `null`).
- **Page config:** one non-private top-level `val cfg = routeConfig<Routes.X> { presentation = ...; stack = ...; deepLink = true; parent = { ... }; guard = { ... }; tab { ... } }`.

## Overlay Z-Order & Back Precedence (`OverlayTier`)

Overlays share the host's overlay layer in strict tier order (higher tiers render above and intercept back/Escape first):

1. `OverlayTier.SheetOrDialog` (default)
2. `OverlayTier.SpotlightOrTour`
3. `OverlayTier.BalloonOrTooltip`
4. `OverlayTier.ToastOrSnackbar`

## Critical Footguns to Avoid

- **Calling `router()` or `currentEntry()` inside `onClick`:** Both read ambient `Context` and require an active `Owner`. Capture `val router = router()` or `val entry = currentEntry()` at component mount time.
- **Only `open` is live on `Overlay`:** Every other `Overlay` parameter (`onDismissRequest`, `properties`, `placement`, `scrim`, `content`) is `@Once`. Read signals inside `content` or lambdas.
- **Caching content during `Overlay` exit spring:** `Overlay` keeps content mounted as an inert exit ghost while `open == false`. Cache the last non-null payload (e.g., `lastVisible` signal) so exit animations don't flash blank.
- **One live node per `AnchorRef`:** Attaching the same `AnchorRef` to two mounted nodes (e.g., across list items) throws `IllegalStateException`. Allocate one `AnchorRef()` per anchor item.
- **`Presentation.Sheet` with `RouterHost`:** Do not hand-wire `router.dismiss()` to close a single sheet (`router.dismiss()` closes every modal on `router.root`, and programmatic pops without `onRouteExit` snap instead of animating). Use `LensSheetPresenter(content = content)` (`crow.lens`), `ModalBottomSheetPresenter(content = content)` (`crow.material3`), or `val state = routeSheetState(); SheetBase(state, onDismissRequest = { state.hide() }) { content() }` (`crow.ui`) inside `RouterHost(present = ...)`.
- **`@Layout` placement & `deepLink` default in `build.crow.routes`:** v1 `@Layout` is only allowed at root `routes/_layout.kt` or directly inside a tab folder. `deepLink` defaults to `false` (opt in via `routeConfig { deepLink = true; parent = { ... } }`).
- **`TipCenter` defaults in tests:** `maxTipsPerSession = 1` and `quietWindowMs = 600L` by default — override these (or set `TipOverride.ShowAll` / `HideAll`) and pass a test `CoroutineDispatcher` to `TourController` in unit tests.

## Progressive Disclosure — Load Only What You Need

- **File-based routing (`build.crow.routes`, `Router`, `RouterHost`, `Link`), `BackStack`/`NavHost`, predictive back, transitions & `sharedElement`:** Read [references/file-routing-and-navhost.md](references/file-routing-and-navhost.md)
- **`Overlay`, `DialogBase`, `PopupBase`, `SheetBase`, `BalloonBase`, `TooltipBase`, `SpotlightScrim`, `OverlayQueueState`, and `crow-guide` tips & tours:** Read [references/overlays-and-guides.md](references/overlays-and-guides.md)
