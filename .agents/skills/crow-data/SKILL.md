---
name: crow-data
description: >-
  Manage async data, server caching, local reactive persistence, schema validation,
  reactive forms, saved state, and dependency injection in Crow: resource, Loading,
  Errored, action, optimistic, until, crow-query (query, infiniteQuery, QueryClient,
  TestQueryClock, prefetch, invalidation), crow-store (ReactiveStore, StoreCodec, StoreCollection,
  StoreIndex, FileStoreBackend WAL/ACID, StoreMigration), crow-schema (Zod-style
  Schemas, FormState, FieldState, JSON Schema), crow-inject (@AppGraph, @Inject,
  @Scoped, @Provides, @ContributesBinding, @KeyedScope, @ScopeKey, @InScope,
  StateHolder, CrowGraph, InjectedNavHost, createGraph, InjectHost, ScopeHost,
  Overrides, CR2001-CR2007), crow-state (StateMachine statecharts, toMermaid,
  parallelStateMachine, StateStore, UndoHistory, TimeTravelController, TestMachineClock),
  and saved/savedState/Saver. Use whenever fetching network data, persisting local
  state, modeling statecharts or undo/time-travel, validating forms, or wiring DI
  graphs in Crow.
license: Apache-2.0
metadata:
  framework: crow
  version: "0.1.2"
---

# Crow Data, Async, Persistence, Validation & DI

`crow-signals`, `crow-query`, `crow-state`, `crow-schema`, and `crow-inject` are plain JVM (zero `android.*`; `checkCorePurity` guards the ones host tools load). `crow-store` is an Android library because its encrypted `SecretStore` (`openSecretStore(context)`, or `ProcessHost.secrets` in crow-ui) needs `AndroidKeyStore`; its reactive store API is the same.

## Choosing the Right Primitive

| Need | Use | Module / Package |
|---|---|---|
| Ephemeral UI state | `var x by signal(...)` | `crow.signals` |
| UI state surviving Android process death | `var x by saved(...)` (compiler-keyed) or `savedState("key", ...)` + `Saver<T>` | `crow.runtime` |
| One-off reactive async load | `resource { ... }` + `Errored { Loading { ... } }` | `crow.signals` / `crow.runtime` |
| Server data with caching, dedup, retries, pagination | `query(...)` / `infiniteQuery(...)` + `QueryClient` | `crow.query` |
| Mutations with atomic rollback & zero-flicker optimistic UI | `action { ... }` + `optimistic(...)` / `Query.optimistic(...)` | `crow.signals` / `crow.query` |
| Async work that yields no value (streams, debounce, polling), cancelled with its owner | `StateHolder.holderScope`, or `currentCoroutineScope()` captured at mount; never a hand-made `CoroutineScope` | `crow.inject` / `crow.signals` |
| Durable local documents, preferences, O(1) indexed queries | `ReactiveStore` (`openFileStore` / `InMemoryStoreBackend`), `StoreCollection`, `StoreIndex` | `crow.store` |
| Type-safe validation, coercion, JSON Schema, reactive forms | `Schemas.*`, `FormState`, `FieldState` | `crow.schema` |
| Compile-time DI & injected screens (App → Host → Screen / `@KeyedScope`) | `@AppGraph`, `@Inject`, `@Scoped`, `@Provides`, `@ContributesBinding`, `@KeyedScope`, `StateHolder`, `InjectHost` (a `Screen` graph per `NavHost` screen and file-route page), `ScopeHost`, `Overrides`, `InjectedNavHost`, `ScreenScope` | `crow.inject` |
| Explicit statecharts, guarded transitions, undo/redo, time-travel | `stateMachine`, `parallelStateMachine`, `toMermaid()`, `StateStore`, `UndoHistory`, `TimeTravelController`, `TestMachineClock` | `crow.state` |

## Core Patterns at a Glance

### 1. Server Data & Optimistic Mutations (`crow.query` + `action`)
```kotlin
val ShowDetails = query(QueryPolicy(staleTime = 5.minutes)) { key: DetailsKey ->
    key.api.fetchShow(key.id)
}

@Inject @Ui fun ShowScreen(@Once route: DetailsRoute, @Once api: TvShowApi, @Once client: QueryClient) {
    val details = ShowDetails { DetailsKey(api, route.id) }
    val favorite = action { isFav: Boolean ->
        ShowDetails.optimistic(DetailsKey(api, route.id), client) { it.copy(favorited = isFav) }
        api.setFavorite(route.id, isFav)
        ShowDetails.invalidate(DetailsKey(api, route.id), client).await() // lifts overlay atomically with truth
    }

    Errored(fallback = { err, retry -> RetryView(err, retry) }) {
        Loading(fallback = { Skeleton() }) {
            // details.value suspends Loading on first load; background revalidation sets details.isFetching without holding
            ShowBody(details.value, refreshing = details.isFetching, onToggle = { favorite(!details.value.favorited) })
        }
    }
}
```

### 2. Local Reactive Store (`crow.store`)
```kotlin
val store = openFileStore(File(context.filesDir, "crow-store/app.cstore"), schemaVersion = 1)
val brews = store.collection("brews", idOf = { it.id.toString() }, codec = BrewCodec)
val byBean = brews.index("byBean") { it.beanId } // O(1) per-bucket signal

store.transaction {
    brews.upsert(newBrew, prepend = true)
    store.set(LastBrewIdKey, newBrew.id)
}
```

### 3. Reactive Form Validation (`crow.schema`)
```kotlin
val form = FormState(mode = ValidationMode.OnTouched)
onCleanup { form.dispose() } // cancels in-flight async validators
val email = form.field("email", "", Schemas.string().trim().email("Enter a valid email"))
// Bind TextField + update via email.setValue(next) / email.onBlur(); submit via form.submit { ... }
```

### 4. Compile-Time Scoped DI & Injected Screens (`crow.inject` v1)
```kotlin
@ContributesBinding(App::class) @Inject class RealApi : Api
@Provides(App::class) fun queryClient(): QueryClient = QueryClient()
@Inject @Scoped(Screen::class) class DetailsModel(val route: DetailsRoute, val api: Api) : StateHolder() {
    var showShiny by saved(false) // structurally keyed to the back-stack entry
}
@Inject @Ui fun DetailsScreen(@Once route: DetailsRoute, @Once model: DetailsModel) { /* ... */ }
@AppGraph(inputs = [AppConfig::class]) interface AppRoot { val api: Api }

// Root: val graph = createGraph<AppRoot>(config); InjectHost(graph) { InjectedNavHost(stack) }
// Tests: createGraph<AppRoot>(config) { replace<Api>(FakeApi()) }
```

## Critical Footguns to Avoid

- **Reading `LocalQueryClient.current` inside `onClick`:** Capture `val client = LocalQueryClient.current` at mount (or inject `QueryClient` into the `@Inject @Ui` screen) and pass `client` into `prefetch`/`invalidate`/`set`/`optimistic`.
- **`Loading` never re-shows its fallback after initial reveal:** Subsequent reloads or uncached key switches hold the previous view (`isTransitionPending == true`). Use `details.isFetching` for inline refresh indicators.
- **`OptimisticSignal.set` / `Query.optimistic` outside `action { }`:** Throws `IllegalStateException`. Always call inside `action { }`.
- **Forgetting disk flush on background (`crow-store`):** `FileStoreBackend` defaults to `asyncWrites = true`. Wire `effect({ process.isForeground.value }) { fg, prev -> if (!fg && prev == true) store.flushDisk() }` and `onCleanup { store.close() }` on `process.owner`.
- **Writing `field.value.value = ...` instead of `field.setValue(...)`:** Direct writes bypass clearing `externalError` and triggering `asyncValidator`. Always call `field.setValue(...)` and register `onCleanup { form.dispose() }`.
- **Overriding `App`/`Host` bindings inside `Overrides { }` (`CR2006`):** `Overrides` rejects replacing any binding scoped at or above the boundary. Override `App` singletons in `createGraph<G>(...) { replace<T>(fake) }`, or leave bindings unscoped (`@Provides` / unscoped `@Inject`) for subtree `Overrides`.
- **Key isolation in `crow-query`:** Include test-swappable dependencies (or unique env keys) in query keys if a `QueryClient` is shared, or create a fresh `QueryClient()` per test graph.

## Progressive Disclosure — Load Only What You Need

- **Async `resource`, `Loading`/`Errored`, `action`/`optimistic`/`until`, `savedState` & vault, and `crow-query`:** Read [references/async-and-query.md](references/async-and-query.md)
- **`crow-store` (codecs, transactions, WAL/CRC32, indexes, migrations) and `crow-schema` (validators, forms, JSON Schema):** Read [references/store-and-schema.md](references/store-and-schema.md)
- **`crow-inject` K2 compiler DI API (`@AppGraph`, `@Inject`, `@Scoped`, `@Provides`, `@ContributesBinding`, `@KeyedScope`, `@ScopeKey`, `@InScope`, `StateHolder`, `ScopeHost`, `Overrides`, `InjectedNavHost`, `CR2001`–`CR2007`):** Read [references/inject.md](references/inject.md)
- **`crow-state` (hierarchical/parallel `StateMachine` statecharts, `toMermaid()`, `StateStore`, `UndoHistory`, `TimeTravelController`, `TestMachineClock`):** Read [references/state.md](references/state.md)
