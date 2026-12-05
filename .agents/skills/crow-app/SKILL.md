---
name: crow-app
description: >-
  Crow app architecture: feature packages, <feature>.internal, import rules
  (UI never imports backends; state/data never import android.*, crow.ui, design
  systems), state lifetime ladder (signal, saved, StateHolder, @KeyedScope session,
  @Scoped(App) from @CrowApplication), one signal per field vs copied UiState,
  logic in plain classes, testable @AppGraph root, owned work (holderScope,
  currentCoroutineScope), InjectedNavHost vs NavHost vs file routes, anti-patterns,
  crow lint (CL1001-CL1004), flavors, typed CrowConfig, ${env:VAR} values and CI
  version overrides. Use when starting an app, adding a feature, deciding where state
  lives, splitting a god object or huge screen, adding build variants or config, or
  reviewing app architecture.
license: Apache-2.0
metadata:
  framework: crow
  version: "0.1.2"
---

# Structuring a Crow App

Crow has no architecture module: signals, `crow-inject`, `crow-query`, `crow-store` and the navigators are the structure. These rules say how to combine them. Each says why, so you can tell when it doesn't apply.

## 1. Packages by feature

- Up to ~3 screens, one package. Past that, package by **feature** (`chat/`, `threads/`, `settings/`), plus `data/` (shared state and storage) and `chrome/` (app-wide UI). Not `ui/`, `state/`, `model/`.
- A feature's surface (routes, screens, an interface) sits at the top of its package; everything else in `<feature>.internal`. Kotlin `internal` hides nothing inside one module, a package name can be linted.
- No Gradle module per feature: crow-build compiles incrementally; modules only cost wiring.

## 2. Import rules

1. Features import each other's top level only; shared code comes from `data/` or `chrome/`.
2. UI never imports a backend (HTTP client, database, SDK): screens read holders and repositories, so they render with fakes.
3. State and data never import `android.*`, `crow.ui` or a design system (`crow.material3`, `crow.lens`). They take plain interfaces (`SecretStore`, a data directory, a backend) bound once at the root. Then they run in plain JVM tests.
4. Logic (parsers, reducers, schedulers) imports no UI.

A file with an `@Ui` function is UI; everything else is state, data or logic.

## 3. Where state lives (lowest rung that outlives what it must)

| Lives as long as | Use |
|---|---|
| the component is mounted | `var x by signal(...)` in `@Ui` |
| the screen, across process death | `var x by saved(...)` in `@Ui` |
| the back-stack entry, shared by its parts | `@Inject @Scoped(Screen::class) class XState : StateHolder()` with `saved(...)` inside (needs `InjectedNavHost`) |
| a signed-in session | `@KeyedScope` + `@ScopeKey` + `@InScope`, hosted by `ScopeHost` |
| the process | `@Scoped(App::class)` in the graph built by `@CrowApplication` |

- **Never create the graph, repositories or clients in `@Ui fun App()`**: it re-runs on activity recreation. `@CrowApplication fun createAppGraph(process: ProcessHost): AppGraphX = createGraph<AppGraphX>(process)` and `@CrowApp @Ui fun App(@Once graph: AppGraphX)`.
- A `StateHolder` is optional: only when several components share state, or it must survive unmounting below `keepAlive`.
- `query(...)` descriptors are top-level `val`s; the `QueryClient` lives on `App` (or the session scope for per-account data), provided through `LocalQueryClient`.

## 4. State shape

- **One signal per field**, never one `UiState` data class + `.copy()` (every copy notifies every reader). Exception: parts that must change together, e.g. a sealed `SignedOut` / `SignedIn(user, token)`.
- Derived values are `val x by { ... }`, never a second signal kept in sync by hand.
- Pass `Read<T>` (or the live item) **through containers**, read it at the leaf; reusable leaf components still take plain values (the compiler makes params live).
- Actions are plain methods (`send()`, `rename()`), not an event `sealed class` and a reducer.

## 5. Async, errors, forms

- Reads: `resource { }` or a `crow-query` query, under `Loading { }` / `Errored { }`. No hand-written `isLoading`/`error` signals.
- Writes: `action { }` (`isPending`, `error`, rollback, cancelled with its owner).
- Work that yields no value (stream, debounce, polling): `holderScope.launch { }` in a `StateHolder`; in `@Ui`, `val scope = currentCoroutineScope()` (`import crow.signals.currentCoroutineScope`) at mount, `scope.launch { }` in handlers. Never a hand-made `CoroutineScope`. Uncaught failures reach the nearest `Errored`.
- Validated multi-field input: `crow-schema` `FormState`.

## 6. Logic, root, ownership

- Rules (parsing a stream, merging, retry delays, ordering) live in plain classes: no signals, no `@Ui`, no I/O. Invariants get property tests.
- Everything that varies between runs (clock, IDs, stores, backends) comes from the graph. Tests and previews: `createGraph<G>(TestProcessHost()) { replace<Api>(FakeApi()) }.use { ... }`.
- Everything registered is owned: `onCleanup { }` in `@Ui`, `onCleared()` / `holderScope` in holders. Prove it: after a screen is gone, `subscriberCount(signal) == 0`.

## 7. Navigation

- Typed routes (`NavHost`, `InjectedNavHost`) and file routes (`build.crow.routes`, `RouterHost`) are both fine; file routes aren't mandatory. Keep typed routes for custom transitions, gestures, a pager-first home.
- Every navigator gives each entry a `Screen` graph under `InjectHost`: `InjectedNavHost` for `@Inject @Ui` screens (holders as parameters), `NavHost` screens and `RouterHost` pages through `inject<XState>()`. A holder's route parameter must be a `crow.router.Route`, an `@Inject @Ui` screen's route, or named `route` (else `CR2001`). File-route holders keep the route the page opened with. `ScreenScope(route) { }` for previews/tests. All three take `transitionFor = { below, above -> … }`.

## 8. Size and anti-patterns

- No line limit: split a file when it does more than one job, by responsibility.
- Don't: one `UiState` + `.copy()`; a `StateHolder` or use case per screen by rule; Gradle feature modules; "always hoist" at every level; graph or clients created in `@Ui fun App()`; `Context`/`crow.ui`/design-system types in state and data; hard line limits; mandatory file routes.

## 9. Checking the rules: `crow lint`

`crow lint` (Gradle: `crowLint`) enforces §1–2 from imports alone, in milliseconds, plus the compiler's `CR3001`–`CR3005` warnings:

| Rule | Severity | Flags |
|---|---|---|
| `CL1001` | error | a feature importing another feature's `.internal` package (only your app's packages) |
| `CL1002` | error | an `@Ui` file importing `HttpURLConnection`, `HttpsURLConnection`, `okhttp3`, `java.sql`, `android.database.sqlite` |
| `CL1003` | error | a `data`/`state`/`model` package file (no `@Ui`) importing `android.*`, `crow.ui`, `crow.lens`, `crow.material3` |
| `CL1004` | warning | a file over 600 lines (`--max-lines`); a nudge to split by responsibility, not a limit |

`--strict` fails on warnings too; `--json` for tools. Suppress deliberately: `// crow-lint:disable CL1001` on or above the line, `// crow-lint:disable-file CL1004` for a file. Run it before handing work back.

## 10. Variants and config (`crow.jsonc`)

- Values code needs go under `"config"`; Crow generates `<package>.CrowConfig` (`const val`s plus `APPLICATION_ID`, `VERSION_NAME`, `VERSION_CODE`, `FLAVOR`, `IS_DEBUG`). Read `CrowConfig.X`; never hand-write `BuildConfig` or string constants for it. When tests need other values, pass them in from the graph instead of reading `CrowConfig` deep in logic.
- Variants (`free`/`pro`, `staging`/`prod`) are `"flavors"` (one dimension) with optional `"defaultFlavor"`; select with `--flavor` on `crow build/run/dev/lint`. Flavor `config` and `dependencies` merge over the base; `src/<flavor>/kotlin|res|assets` add to `src/main`. Prefer a `config` flag over `if (CrowConfig.FLAVOR == "pro")`.
- CI values: `"${env:API_URL}"` (fails if unset) or `"${env:API_URL:-https://default}"` in any manifest string; `--version-code`/`--version-name` (Gradle `-Pcrow.versionCode`/`-Pcrow.versionName`) per build; per-flavor signing via `android.signingEnvPrefix`.
- Full guide: https://crow.build/docs/app/flavors-and-config

Reference app: Raven (`apps/raven`, formerly Crow Chat), laid out this way. Full guide with rationale: `docs/APP-STRUCTURE.md` in the Crow repo.
