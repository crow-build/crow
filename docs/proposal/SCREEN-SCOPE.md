# Proposal: a `Screen` scope under every navigator

Status: design, 2026-11-30 (Claude), revised after Gemini's review the same day ([reviews/screen-scope.md](reviews/screen-scope.md)); ready to build. Closes the last "Router and inject gaps" item on the ROADMAP (from [reviews/app-structure.md](reviews/app-structure.md)).

## The problem

Only `InjectedNavHost` gives a screen its own `Screen`-scoped graph (one per back-stack entry, kept while the entry is on the stack, closed when it leaves). Screens under `NavHost` and file-route pages under `RouterHost` can call `inject<T>()`, but only for `App`/`Host`/keyed bindings: a `@Scoped(Screen) class UserState(route: …) : StateHolder()` has nowhere to live. So an app that wants file routes and deep links (Raven's notification deep links and approval screens, R5–R8) must give up per-screen holders, and an app that wants holders must give up file routes. APP-STRUCTURE.md's lifetime ladder has a hole in it.

## Design

### 1. Per-entry retained values in `crow-runtime` (any navigator)

`InjectedNavHost`'s `ScreenGraphs` (made on an entry's first mount, kept while the entry is on the stack or in forward history, closed once it has left and no UI of it is mounted) is not about injection; it's the lifetime of a back-stack entry. It moves into `navHost` as a small public primitive:

```kotlin
/** A value kept for the current back-stack entry: made on first use, closed after the entry leaves and its UI is gone. */
public fun <T : AutoCloseable> retainedInEntry(key: Any, create: () -> T): T
```

- Under a `navHost` entry, `create` runs under its own child owner of the navHost's owner, with the entry's saved-key prefix. Values close after every screen's UI and exit ghost (inside navHost's own cleanup, after the mounted entries), once the entry has left `entries` **and** `forwardEntries` (so `clearForwardHistory()` releases them too).
- Outside a navHost, the value gets its own child owner and is closed with the calling UI.
- `crow-inject`'s `ScreenGraphs` and `LocalScreenGraphRequest` are deleted. `obtainScreenGraph` uses `retainedInEntry` only for an entry's own screen graph (a `LocalScreenGraphEntry` guard); an inline screen inside the same entry gets a mount-scoped graph, as today.

### 2. `LocalEntryScope`: the hook a DI host fills

```kotlin
/** Wraps each navigator entry's content; a DI host (InjectHost) installs it to give every screen a Screen graph. */
public val LocalEntryScope: Context<((route: Any, scope: UiScope, mount: (UiScope) -> Unit) -> Unit)?>
```

- `NavHost` calls it around each entry's content. `RouterHost` calls it in `RoutePageBody` with the page's route, read untracked: a holder gets the route the page opened with, and query changes in place don't rebuild it (documented). `RouterHost`'s stacks call `navHost` directly, so tabs layouts and not-found pages get no screen graph. `crow-router` still doesn't depend on `crow-inject`, and nothing in `crow-codegen`, `crow-build` or `build-logic` changes.
- `InjectHost` installs it. At each entry mount it reads `LocalCrowGraph.current` (so a `ScopeHost` or `Overrides` in between counts), obtains the entry's screen graph with `createScreenGraph(route, owner, uiParent)`, and puts it in `LocalCrowGraph` around the content. Without `InjectHost` nothing is wrapped and nothing costs.
- `@Ui fun ScreenScope(@Once route: Any, @Once content: @Ui () -> Unit)` stays public for previews, tests and custom hosts.

### 3. The route-agnostic screen graph (`crow-compiler`)

- `CrowGraph.createScreenGraph(route: Any, owner: Owner, uiParent: CrowGraph)`, delegated up like `createKeyedScope`.
- One `buildScreenGraphClass(screen: IrScreenDef?)`: `null` emits the dynamic screen graph with every `Screen` binding and every unscoped binding the root can't resolve; `resolve` answers the bound route itself; `canOverrideInSubtree` is false for those; a route dependency calls `requireScreenRoute(route, Expected::class, "UserState")`, whose message names the binding, the expected and the actual route.
- **`CR2001` stays at compile time.** An unresolved dependency of a `Screen` binding is taken as the screen's route only when its type implements `crow.router.Route`, matches an `@Inject @Ui` screen's route, or the parameter is named `route` (at most one route type per binding); anything else is `CR2001`, with a hint. `CR2006` covers `@Page @Ui` functions too.

### 4. Pages read holders with `inject<T>()`

`@Page` parameters stay the URL contract; the generator and scanner don't change:

```kotlin
// src/main/routes/users/_id.kt
@Page @Ui
fun UserPage(id: Long, tab: String = "posts") {
    val state = inject<UserState>()
    …
}

@Inject @Scoped(Screen::class)
class UserState(route: Routes.Users.Id, repo: UserRepository) : StateHolder() { … }
```

`state` lives as long as this page's entry, survives the page being dormant in a tab or unmounted below `keepAlive`, and is cleared when the page leaves. Plain `NavHost` screens under `InjectHost` get the same.

### What this doesn't do

- No injected `@Page` parameters: `= inject()` would trip `CR1001` and prop lowering, and break across modules (the review's §4).
- No change to `InjectedNavHost`'s screens or registry.
- No design system involvement; nothing Android: all of it is pure JVM (`crow-runtime`, `crow-router`, `crow-inject`, `crow-compiler`).

## Slices

1. `retainedInEntry` and `LocalEntryScope` in `crow-runtime`; `crow-inject` on top of them; `RouterHost` wired. **Retention done 2026-11-30** (`retainedInEntry` under every `navHost`, `crow-inject`'s `ScreenGraphs` deleted, the inline-screen guard; a 300-seed property test with held exit animations); `LocalEntryScope` moves to slice 2, where `InjectHost` fills it. The existing lifecycle fuzz stays green untouched; a new property test covers `clearForwardHistory` and `keepAlive` 0–3 (every value closes exactly once, after its UI, never while its entry is on the stack or in forward history).
2. **Done 2026-12-05.** `crow-compiler`: `createScreenGraph`, the dynamic screen graph, the `CR2001`/`CR2006` rules, `ScreenScope`, `InjectHost` installing the hook. Tests: `NavHost` + `InjectHost` with `ScopeHost` and `Overrides`; a wrong route type gives the run-time message; a forgotten binding is still `CR2001`.
3. **Done 2026-12-05** (`RouterHost`'s stacks now call `navHost`, so only pages get the hook; `createScreenGraph` returns null when nothing is `Screen`-scoped). End to end: `RouterHost` + `InjectHost` (tabs, `keepAlive`, `updateQuery`, `_error`), `RouterHost` without `InjectHost`, and the e1 file-routes demo using a `Screen` holder headlessly.
