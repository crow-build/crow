# Crow Scoped Dependency Injection (`crow-inject`) Reference

Package: `crow.inject` (`:crow-inject`, platform-free).
Compiler plugin: `:crow-compiler` (K2 FIR validation `CR2001`–`CR2007` + direct-call IR codegen, zero KSP/kapt).

## Scope Hierarchy

```text
App (process — Application.onCreate / main)
 ├── @KeyedScope(parent = App::class) (e.g. Session — rebuilt on @ScopeKey change)
 └── Host (Activity / window)
      ├── Flow (nested navigator / feature flow)
      └── Screen (one back-stack entry; binds route automatically)
           └── Subtree (Overrides)
```
- Built-in scopes: `App`, `Host`, `Flow`, `Screen`, `Subtree`, plus `Unscoped` (factory: new instance per injection).

---

## Compiler-Powered `crow-inject` API

### Core Annotations & Types

| Declaration | Purpose |
|---|---|
| `@AppGraph(scope = App::class, inputs = [...])` | Marks a root graph `interface`. The compiler automatically adds `CrowGraph` (and `AutoCloseable`) as a supertype, aggregates all visible contributions (in-module and cross-module via `crow.inject.hints`), validates the closed world, and generates `CrowImpl`. |
| `@Inject` | On a class (primary ctor), a specific constructor (at most one), or an `@Inject @Ui` screen function. `javax.inject.Inject` and `jakarta.inject.Inject` are also accepted on classes/constructors. |
| `@Scoped(Scope::class)` | Caches one lazily initialized, thread-safe instance per graph of that scope. `AutoCloseable` / `StateHolder` instances close in compile-time reverse topological order when the scope graph closes. |
| `@Provides(scope = Unscoped::class)` | Top-level or `object`-member provider function for third-party types or custom construction. Default parameter values act as optional bindings. |
| `@ContributesBinding(scope, boundType = Unit::class)` | Binds an `@Inject` class (or `object`) to its single direct supertype (or explicit `boundType`) across module boundaries. |
| `@Qualifier` | Meta-annotation for distinguishing multiple bindings of the same type (`javax.inject.Qualifier` and `jakarta.inject.Qualifier` also recognized). |
| `@KeyedScope(parent = App::class)` | Applied to an `object` to declare a reactive keyed scope (e.g. `Session`). |
| `@ScopeKey(Session::class)` | Marks a function computing the reactive key for a `@KeyedScope`; parameters are injected from the parent graph. |
| `@InScope(Session::class)` | Declares that an `@Inject @Ui` screen (or holder) requires that `@KeyedScope` above it so the compiler allows injecting its bindings. |
| `StateHolder` | Abstract `AutoCloseable` base class for scoped UI state holders (Crow's ViewModel replacement). Override `protected open fun onCleared()`. |
| `async { ... }: Async<T>` | Creates an `Async<T>` (`Resource<T>`) owned by the graph's `Owner` inside `@Provides` (read `.value` under `Loading`, or `.await()` off-UI). |

### End-to-End Example

```kotlin
// 1. Interface + cross-module implementation contribution
interface PokemonRepository {
    suspend fun page(index: Int): List<Pokemon>
    suspend fun info(name: String): PokemonInfo
}

@ContributesBinding(App::class)
@Inject
class PokeApiRepository : PokemonRepository { /* ... */ }

// 2. Third-party & async providers + qualifiers
@Qualifier annotation class BaseUrl
@Provides(App::class) @BaseUrl fun baseUrl(): String = "https://pokeapi.co/api/v2"
@Provides(App::class) fun queryClient(): QueryClient = QueryClient()
@Provides(App::class) fun database(ctx: AppContext): Async<AppDb> = async { AppDb.open(ctx) }

// 3. Screen-scoped StateHolder (lives as long as its back-stack entry, even unmounted below keepAlive; structurally keyed saved state; cleared once the entry leaves)
@Inject
@Scoped(Screen::class)
class DetailsModel(
    val route: Details,
    val repo: PokemonRepository,
    val client: QueryClient,
) : StateHolder() {
    var showShiny by saved(false) // keyed under the entry's SavedStateRegistry prefix + binding key
    override fun onCleared() { /* runs after DetailsScreen UI cleanups finish */ }
}

// 4. @Inject @Ui screens — auto-registered in RouteScreenRegistry (no manual `when (route)`)
@Inject @Ui
internal fun DetailsScreen(@Once route: Details, @Once model: DetailsModel) {
    val stack = navigator<AppRoute>()
    // Read model.details.value under Errored { Loading { ... } }
}

// 5. Root @AppGraph interface (compiler adds CrowGraph supertype automatically)
@AppGraph(inputs = [ThemeState::class])
interface PokedexGraph {
    val queryClient: QueryClient
    val theme: ThemeState
    val repository: PokemonRepository
}

// 6. Process root (e.g. Application.onCreate) & UI host
val graph: PokedexGraph = createGraph<PokedexGraph>(theme)
// In UI:
InjectHost(graph) {
    InjectedNavHost(stack) // dispatches every @Inject @Ui screen via graph.routes
}
```

### Keyed Scopes (`@KeyedScope` + `@ScopeKey` + `ScopeHost`)

```kotlin
@KeyedScope(parent = App::class)
object Session

@ScopeKey(Session::class)
fun sessionKey(auth: AuthState): String? = auth.currentUser.value?.id

@Inject @Scoped(Session::class)
class SessionRepo(val auth: AuthState) : StateHolder()

@InScope(Session::class)
@Inject @Ui
fun ProfileScreen(@Once route: ProfileRoute, @Once repo: SessionRepo) { /* ... */ }

// Mount in UI: when sessionKey changes, UI unmounts FIRST, then old Session graph closes.
InjectHost(appGraph) {
    ScopeHost(Session::class) {
        InjectedNavHost(sessionStack)
    }
}
```

### Escape Hatch (`inject<T>()`) & Testing (`createGraph` Replacements)

```kotlin
// Non-screen UI helper escape hatch (compiler rewrites to canonical type key, preserving generics/nullability):
val repo = inject<PokemonRepository>()
val baseUrl = injectQualified<String, BaseUrl>()

// Two-line test / preview graph with type-checked fakes (all dependents see FakePokemonRepository):
val testGraph = createGraph<PokedexGraph>(theme) {
    replace<PokemonRepository>(FakePokemonRepository())
    replaceQualified<String, BaseUrl>("http://localhost")
}
// Subtree overrides (only unscoped or strictly deeper-scoped bindings; ancestor scopes fail CR2006):
Overrides({ replace<String>("Preview Banner") }) { Banner() }
```

### `Lazy<T>`, `() -> T`, and Disposal Order

- Inject `Lazy<T>` or `() -> T` to defer construction or break intentional dependency cycles (`CR2003` allows cycles broken by `Lazy<T>` or `() -> T`).
- **Reverse topological disposal:** `CrowGraph.close()` computes reverse topological order at compile time (dependents close before their dependencies, even across `Lazy<T>` and unscoped intermediaries) and disposes `graph.owner` last.
- **UI-first teardown:** `InjectedNavHost` (`mountInjectedScreen`) and `ScopeHost` register `onCleanup { graph.close() }` *before* mounting child UI, so every UI cleanup runs strictly before `StateHolder.onCleared()` and `AutoCloseable.close()`.
- **Thread safety:** Scoped slots use double-checked locking (`@Volatile` fast path with pointer identity `!== UninitializedSlot` + `InjectLock` cold path); post-close reads throw `IllegalStateException`.

### Compiler Diagnostics (`CR2001`–`CR2007`)

| Code | Meaning | Fix |
|---|---|---|
| `CR2001` | Missing binding (prints full dependency chain) | Add `@Inject`, `@Provides`, `@ContributesBinding`, default param value, or `@AppGraph(inputs = [...])` |
| `CR2002` | Duplicate binding for `(Type, Qualifier)` or duplicate `@Inject @Ui` screen for the same route type | Remove duplicate or distinguish with a `@Qualifier` |
| `CR2003` | Dependency cycle not broken by `Lazy<T>` or `() -> T` | Wrap one edge in `Lazy<T>` or `() -> T` |
| `CR2004` | Scope violation (longer-lived scope depends on shorter-lived or missing `@InScope` keyed scope) | Move dependency to an enclosing scope or annotate screen with `@InScope(...)` |
| `CR2005` | Invalid `@ContributesBinding` (missing `@Inject`, invalid scope, ambiguous/mismatched supertype) | Add `@Inject` (or make `object`) and specify `boundType = ...` if multiple supertypes |
| `CR2006` | Invalid `Overrides` replacing an ancestor-scoped binding (e.g. `App`/`Host`) | Replace via `createGraph<G>(...) { replace<T>(fake) }` instead, or make binding unscoped |
| `CR2007` | Malformed declaration (`@AppGraph` on non-interface, multiple `@Inject` ctors, `@KeyedScope` on non-object, `@Inject` on non-`@Ui` function) | Fix annotation placement/target |

---

### Runtime Notes & Gotchas

1. **Unscoped `AutoCloseable` cleanup:** Graphs do **not** close `AutoCloseable` instances returned by unscoped `@Provides` or unscoped `@Inject` classes; close them manually if needed (or scope them with `@Scoped(...)`).
2. **Screen parameter visibility & `@Once`:** Mark `@Inject @Ui` screens `internal` or `public` (not `private`) so the generated `RouteScreenRegistry` can invoke them, and mark immutable injected parameters `@Once` to avoid unnecessary reactive prop thunks.
3. **Screen graphs under every navigator:** under `InjectHost`, each `NavHost` screen and each file-route page (`RouterHost`) gets its own `Screen` graph, kept with its back-stack entry (`LocalEntryScope`, filled by `InjectHost`). Read holders with `inject<XState>()`. An unbound dependency of a `Screen` holder is the screen's route only if its type implements `crow.router.Route`, matches an `@Inject @Ui` screen's route, or the parameter is named `route` (at most one); else `CR2001`. A holder whose route isn't this entry's comes from the nearest enclosing screen's graph (nested navigators); with none, it throws naming holder, expected and actual route. File-route holders keep the route the page opened with (query updates don't rebuild them); tabs layouts and not-found pages get none. `ScreenScope(route) { }` for previews/tests; `CR2006` also covers `@Page @Ui` functions.
4. **Route parameter detection:** `@Inject @Ui` screens identify their route parameter by name `route` (preferred) or as the first unbound non-default parameter. Use `navigator<MyRoute>()` inside screens to access the enclosing `InjectedNavHost`'s `BackStack`.
5. **`@InScope` on screen holders:** If a `@Scoped(Screen::class)` `StateHolder` injects bindings from a `@KeyedScope` (such as `Session`), annotate both the holder and every `@Inject @Ui` screen that injects it with `@InScope(Session::class)`.
