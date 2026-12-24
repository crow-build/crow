# Crow Signals, Runtime & Compiler Rules Reference

Packages: `crow.signals` (`:crow-signals`, platform-free), `crow.runtime` (`:crow-runtime`, platform-free), compiler plugin (`:crow-compiler`).

## Reactive Primitives (`crow.signals`)

| Primitive | Signature | Notes |
|---|---|---|
| `signal` | `signal(initial, equality = Equality.Structural, ownedWrite = false, lane = Lane.Default): Signal<T>` | Delegate with `var x by signal(0)`. `update { it + 1 }` reads latest view (incl. staged action writes). |
| `externalSignal` | `externalSignal(initial, equality = Equality.Structural, lane = Lane.Default): Signal<T>` | Always `ownedWrite = true`; never staged/rolled back by `action`. Use for host/clock/cache bridges (`Lane.Immediate` for animations/scroll). |
| `derived` | `derived(lazy = false, equality = Equality.Structural) { ... }` or `val x by { ... }` | Memoized; notifies dependents only when equality changes. |
| `effect` | `effect(track = { ... }) { value, prev -> onCleanup { ... } }: Disposable` | Requires active `Owner`. `run` executes **after** flush, untracked. Does **not** equality-dedupe. |
| `renderEffect` | `renderEffect(track = { ... }) { value, prev -> ... }: Disposable` | Runs immediately at creation and synchronously during flush render phase. |
| `reaction` | `reaction(onInvalidate = { ... }): Reaction` | Low-level tracked scope (`reaction.track { ... }`) used by draw/layout phases. |
| `untrack` / `untrackOr` | `untrack { ... }` / `untrackOr(ifNotReady) { ... }` | Reads without subscribing (`untrackOr` catches `NotReady`). |
| `flush` | `flush()` / `flush { ... }` | Batches multiple writes into a single graph propagation. |

### Reading Interfaces
- `Read<out T>`: `value` (tracked), `peek()` (untracked), `invoke()` (`= value`).
- `Signal<T> : Read<T>`: `var value`, `set(v)`, `update { ... }`.
- `Equality<T>`: `Equality.Structural`, `Equality.Referential`, `Equality.Never`.

### Ownership & Contexts (`crow.signals`)
- `root { dispose -> ... }` — creates a root `Owner`.
- `detachedRoot { dispose -> ... }` — creates an unparented `Owner` (must dispose manually).
- `currentOwner(): Owner?`, `runWithOwner(owner) { ... }`.
- `Owner`: `val active: Read<Boolean>`, `val isActive: Boolean`, `val isDisposed: Boolean`, `setActive(Boolean)`, `dispose()`.
- `onCleanup { ... }` — runs when enclosing `Owner` disposes (LIFO).
- `currentCoroutineScope(): CoroutineScope` (`import crow.signals.currentCoroutineScope`) — owner-bound coroutine scope captured at mount (never inside `onClick`); cancelled when the enclosing `Owner` disposes, and uncaught exceptions route to the nearest `Errored` boundary.
- `onSettled { ... }` — deferred until enclosing `LoadingBoundary` reveals.
- `catchErrors(onError = { ... }) { ... }` — reactive error trap.
- `Context<T>`:
  ```kotlin
  val LocalUser = contextOf<User>()          // no default → throws ContextNotFoundException if missing
  val LocalAccent = contextOf(0xFF007AFF)    // with default

  // Provide:
  LocalUser(user) { Child() }
  // Read (during mount, inside Owner):
  val user = LocalUser.current
  ```

### Transitions (`crow.signals`)
- `isTransitionPending: Boolean` — tracked on `Lane.Immediate` (never held).
- `committed { }`, `latest { }`, `handlerView { }` — inspect specific transaction views.

### Exceptions
`NoOwnerException`, `ContextNotFoundException`, `ReactiveCycleException`, `ReactiveWriteInOwnedScopeException`, `FlushCascadeException`, `NotReady`.

## UI Core & Control Flow (`crow.runtime`)

### Annotations
- `@Ui` — marks UI builder functions and `@Ui () -> Unit` lambda types.
- `@Once` — marks a `@Ui` parameter as static (read once at mount, no prop wrapper).
- `@Props` — marks functions/classes (like `Modifier` extensions) whose arguments accept live reactive expressions without triggering `CR1001`.
- `@OnceContent` — marks inline container lambdas that execute once in the caller's scope (`Box`, `Row`, `Column`).

### Keyed Lists (`For`)
```kotlin
@Ui fun <T> For(
    each: List<T>,
    key: ((T) -> Any?)? = null,
    content: @Ui (item: T) -> Unit,
)
```
- Entries move without rebuilding; changed items update in place via live `item` prop.
- Duplicate keys throw `IllegalArgumentException`. Always provide stable `key = { it.id }` when items reorder or insert.
- Supports primitive item types (`List<Int>`, etc.).

## Compiler-Keyed `saved()` (`crow.runtime` + `crow-compiler`)

```kotlin
var query by saved("")                            // key injected by crow-compiler: "<file>.<scope>#query"
var filter by saved(Filter.All)                   // enum overload (uses enumSaver automatically)
var model by saved(defaultModel, ModelSaver)      // custom Saver<T>
var explicit by savedState("custom_key", 0)       // manual key (works without compiler plugin)
```
- Wrap repeated instances of a component in `savedKey("tab_discover") { ... }` so they don't collide (`LocalSavedKeyPrefix` appends `"/tab_discover"`).
- `SavedCodec` directly encodes `null`, `Boolean`, `Int`, `Long`, `Float`, `Double`, `String`, `ByteArray`, `Enum`, `List`, `Set`, `Map`. Any other type requires a `Saver<T>(save = { ... }, restore = { ... })`.
- If two branches in the same function both declare `var x by saved(0)`, the compiler disambiguates them (`#x`, `#x#2`).
- Calling `saved(...)` without an explicit `key` and without the Crow compiler plugin throws `IllegalStateException`.

## Compiler FIR Checkers (`crow-compiler`)

1. **`CR1001` (`CR1001_REACTIVE_READ_IN_VAL`)**
   - Triggers on plain `val x = ...` reading a delegated reactive property (`by signal`/`by derived`/`by saved`; local, top-level, or on an object or class, also from another module), `.value` on any `Read` subtype (`Signal`, `Derived`, `Resource`, `Animatable`, `QueryResource`), or a non-`@Once` param of the enclosing `@Ui` function.
   - Exempt: `val x by { ... }`, `untrack { }`, `untrackOr(...) { }`, arguments to `@Props` functions, non-inline lambdas.
2. **`CR1002` (`CR1002_WRITE_IN_UI_BODY`)**
   - Triggers on mutating a reactive variable or `.value = ...` directly inside a `@Ui` body (including inside inline lambdas like `Box { count = 1 }`).
3. **`CR1003` (`CR1003_UI_LAMBDA_IN_FIELD`)**
   - Triggers on storing a `@Ui` function type in any class property or constructor parameter (even nested inside generics like `List<@Ui () -> Unit>`). Use a `@Ui` function parameter or a non-`@Ui` model/sealed class dispatched inside a `@Ui` `when`.
4. **`CR1004` (`CR1004_RETURN_IN_REACTIVE_BRANCH`)** (reported by the IR lowering)
   - Triggers on a `return` (or `return@label` from a `@Ui` lambda) in the middle of a branch whose condition is reactive, such as inside a `for` loop.
   - Not triggered by guard clauses: `if (cond) { ...; return }` (also nested, also `when` branches ending in `return`) is rewritten into if/else with the rest of the body in the other branch, so state declared after a guard resets when the guard flips.
   - `when (subject)` with a reactive subject (`when (val s = state.value) { is Loaded -> List(s.items) }`) is supported: it lowers to `uiWhen`; branches read the subject live and update in place while it stays in the same branch.
5. **`CR1005` (`CR1005_REACTIVE_READ_IN_ONCE_ARG`)**
   - Triggers on passing a bare reactive read (delegated signal/derived, `Read.value`, or live `@Ui` param) directly to an `@Once` parameter or `@Props`-carrier parameter (such as `Modifier`) of a `@Ui` or `@Props` call (for example `Button(style = if (active) A else B)`, `Box(if (active) Modifier.padding(4.dp) else Modifier.padding(8.dp))`, or `Modifier.border(width = if (active) 2.dp else 1.dp, ...)`).
   - Exempt: live `@Props` arguments (`Modifier.background(if (active) Red else Gray)`), non-inline lambdas (`style { background { ... } }`, `onClick = { ... }`), `@Ui` lambdas, `untrack { ... }`, and branching outside the component (`if (active) A() else B()`).
