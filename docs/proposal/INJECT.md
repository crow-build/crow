# Proposal: UI-integrated compile-time dependency injection (`crow-inject`)

Status: **v2, after Gemini's review** (2026-11-22; review and decisions). Replaces the RFC's "built-in tiny DI with adapters" (§14.3). Module: `crow-inject` (`crow-inject` after the rename).

## 1. Prior art, stated fairly

| Tool | Best at | Trade-offs for Crow |
|---|---|---|
| **Metro** (K2 compiler plugin) | Compile-time validation in FIR with actionable errors; no KSP; builds ~4× faster than Dagger on KSP; graph creation ~0.1 ms on Android (its benchmarks); one `@DependencyGraph` per app aggregating `@ContributesBinding`/`@ContributesTo`/multibindings across modules; graph extensions; assisted, member and top-level function injection; optional dependencies as Kotlin default values; experimental suspend providers; dynamic graphs and `replaces` for tests; Dagger/kotlin-inject/Guice interop; every Kotlin target | Framework-agnostic, so UI lifetimes, routes, saved state, loading, and previews are wired separately by the app |
| **Dagger / Hilt** | Proven at huge scale; standard components for every Android entry point (Application, Activity, Service, Worker) | Relies on kapt/KSP code generation and ViewModel-oriented component wiring |
| **kotlin-inject (+ anvil)** | Plain Kotlin, KSP, multiplatform, cross-module merging with kotlin-inject-anvil | Relies on KSP; separate from UI owner lifetimes |
| **Koin** | The friendliest API; no build step | Errors at run time (unless `verify()`/annotations); not a performance problem in practice, a safety one |

Inspired by Metro's K2 FIR validation and Dagger/Hilt's scoped components, Crow integrates DI directly into its UI owner tree:

1. **Screens are injected.** `@Inject @Ui fun DetailsScreen(route: DetailsRoute, model: DetailsModel)`: the navigator constructs the screen's graph from the route, injects the parameters, scopes the holders to that back-stack entry (dormant screens and screens unmounted below `keepAlive` keep them), restores their saved state after process death, and disposes them when the entry leaves. No ViewModel, no `SavedStateHandle`, no `hiltViewModel()`, no factory.
2. **Async dependencies wait like data.** An `Async<T>` binding (a resource) is read under the nearest `Loading` boundary with transitions holding the previous screen and failures reaching `Errored`, with nothing to call by hand.
3. **Keyed scopes.** A session scope keyed by the signed-in user is rebuilt, with the UI under it remounted, when the user changes: logout can't leak the previous user's objects.
4. **Previews and tests in two lines.** A preview or test renders any screen with fakes, checked against the real binding types, on the JVM with the headless harness; no test runner, no Hilt rules.
5. **One compiler.** The plugin that compiles Crow UI also validates and generates the graph: no KSP, no kapt, no second plugin.

## 2. What it looks like

```kotlin
// The app graph: created once per process, in Application (so workers, services and widgets have it).
@AppGraph interface Graph            // aggregates every contribution to the App scope it can see

class PokedexApp : Application() {
    val graph = createGraph<Graph>(this)
}

// Constructor injection; interfaces bound on the implementation (FIR-friendly, as Metro does).
@Inject class PokemonRepository(private val api: PokemonApi, private val db: Async<PokedexDb>)
@ContributesBinding(App) @Inject class KtorPokemonApi(private val http: HttpClient) : PokemonApi

// Third-party types: provider functions.
@Provides(App) fun httpClient(): HttpClient = HttpClient(OkHttp)

// Async: an explicit Async<T>, opened off the main thread, read under Loading.
@Provides(App) fun database(context: AppContext): Async<PokedexDb> = async { PokedexDb.open(context) }

// A screen-scoped holder: one per back-stack entry, its saved state keyed by the entry.
@Inject @Scoped(Screen) class DetailsModel(private val repo: PokemonRepository, route: DetailsRoute) : StateHolder() {
    var showShiny by savedState(false)
    val pokemon = resource { repo.pokemon(route.id) }
}

// The screen itself is the injection point; the navigator supplies the route.
@Inject @Ui fun DetailsScreen(route: DetailsRoute, model: DetailsModel) {
    Loading(fallback = { Spinner() }) { PokemonCard(model.pokemon.value, shiny = model.showShiny) }
}

// Wiring the UI: the host takes the graph; NavHost finds each route's injected screen.
setContent(app.graph) { NavHost(backStack) }
```

## 3. Semantics

**Graph roots are explicit, contributions aren't.** An app declares one `@AppGraph` interface (tests and previews may declare their own); every `@Inject` constructor, `@Provides` function and `@ContributesBinding` class contributing to `App` is aggregated into it across modules, as Metro and Anvil do. The root is where the compiler closes the world: missing bindings, duplicates and scope errors are reported when it compiles, naming the dependency chain and the injection site.

**Scopes and lifetimes.**
- `App`: the process (created in `Application.onCreate`, or `main`). Workers, services, receivers and widgets get bindings from `app.graph`.
- `Host`: one `setContent` window (multi-window has several).
- `Screen`: one back-stack entry. Each `@Inject @Ui` screen function gets its own generated **screen graph** (a graph extension of its parent) with its route bound, so a screen injects exactly its route type; a holder that needs a route can only be injected into a screen with that route (a compile error otherwise).
- `Flow`: a nested `NavHost`, shared by its screens.
- **Keyed scopes**: `@KeyedScope(parent = App) object Session` with a key provided by a binding (`@ScopeKey(Session) fun sessionKey(auth: Auth) = auth.user.value?.id`). A keyed scope is always a UI boundary (`ScopeHost(Session) { NavHost(…) }`): a new key remounts the subtree first, then closes the old scope's instances, so no mounted UI can hold a closed object. Screens that need the session declare it (`@InScope(Session)`), and the compiler checks their graphs extend it.

**Async.** No transparent `suspend` bindings: a binding that can't be built synchronously has type `Async<T>` (a `Resource<T>`), so construction stays synchronous, the place that waits is explicit (`db.value` under `Loading`), cancellation follows the owner that reads it, and non-UI code awaits it (`db.await()`).

**Overrides.**
- Previews and tests build a graph with replacements: `createGraph<Graph>(context) { replace<PokemonApi>(FakeApi()) }` (type-checked; dependents are rebuilt because the graph is new).
- Inside a running UI, `Overrides { replace<SearchHistory>(…) }` may only replace bindings scoped at or below the boundary (`Screen`, `Flow`, `Subtree`), where nothing was cached yet; replacing an `App` binding there is a compile error.

**Resolution.**
- Screen parameters and holder constructors are resolved at compile time into direct calls through generated graph classes (the primary path).
- `inject<T>()` in UI is an escape hatch for code that isn't a screen: it finds the nearest graph through the owner chain and calls a typed accessor; missing bindings are still compile errors at the root, and calling it where the scope can't exist fails at run time with the chain spelled out.

**Disposal.** In reverse dependency (topological) order, creation order breaking ties; `AutoCloseable` and `StateHolder.onCleared` run after the scope's UI is gone.

**Saved state.** Keys are structural: entry id (screens), the flow's path (flows), the subtree's structural key (RFC §6.8) for `Subtree` scopes, plus the binding's type and qualifier, so two instances of a holder never collide.

**Threads.** Scoped getters are safe from any thread (one slot per binding, initialized once, under the scope's lock for bindings with dependencies, so creation order is deterministic per scope).

## 4. What Crow adds that the others can't express

- **`NavHost` without a `when`:** routes map to their `@Inject @Ui` screens through a generated registry, so adding a screen is writing the function.
- **Preview graphs:** `@PreviewGraph` declares fakes once; every screen preview resolves through it.
- **Owner-aware inspector and reports:** live instances per owner; `gradle injectReport` prints the graph per scope, unused bindings and startup construction.
- **Hot reload:** scoped instances move to the new code by binding identity (Phase 2).

## 5. Performance and build targets

Measured by us, Metro and Crow on the same app and device (an E3 benchmark, method like E1/E2): graph creation at or below Metro's; screen-graph creation (per navigation) under 20 µs for a typical screen; code size per binding at or below Metro's; build time no slower than Metro's, and incremental changes to one `@Inject` class recompile that file plus the graph root.

## 6. Interop and migration

`javax.inject`/`jakarta.inject` `@Inject` accepted; a Metro or Hilt graph can provide bindings to Crow during migration; recipes for `hiltViewModel()` → injected screen, `koinInject()` → screen parameters.

## 7. v1 scope and plan

v1, deliberately cut to what proves the differentiators:
1. **Runtime** (*done, folded into the compiler path*): graphs on owners (`CrowGraph`), `App`/`Host`/`Screen`/`Flow`/keyed scopes (`@KeyedScope` + `ScopeHost`), `Async<T>`, `createGraph<G> { replace<T>(...) }` and subtree `Overrides` with their rules, compile-time reverse-topological disposal, structural saved-state keys. The initial hand-written prototype (`Graph`/`Bindings`/`Key`/`ScreenScope`/`KeyedScopeHost`) used to validate semantics before the compiler existed has been removed so `crow-inject` ships a single DI runtime; its guarantees and property tests (random DAGs/scope trees, random key changes and navigation: no instance outlives its scope, none is built twice, disposal never touches a dependent before its dependency) now run directly on compiler-generated `CrowGraph`s and `crow-inject` runtime tests.
2. **Compiler** (*done*): `@AppGraph` roots, `@Inject` constructors, `@Provides`, `@ContributesBinding`, qualifiers, `Lazy`/`Provider`, injected screens and the route registry; FIR diagnostics (`CR2001`–`CR2007`); IR codegen; cross-module hints with lookup tracking for incremental builds.
3. **Pokédex on it** (*done*); E3 vs Metro, Hilt and Koin.

Later: multibindings, assisted factories beyond routes, member injection, interop bridges, preview graphs, the report and inspector.
