# Hot reload keeps screen state holders

Status: maintainer proposal, 2026-12-02, for Gemini's review before building.

## The problem

Crow's app guidance ([APP-STRUCTURE.md](../APP-STRUCTURE.md), the `crow-app` skill) puts a screen's state and logic in a plain class created in the `@Ui` function:

```kotlin
@Ui
fun HomeScreen() {
    val counter = Counter() // class Counter { var count by signal(0) ... }
    Text("Count: ${counter.count}")
    ButtonBase(onClick = counter::increment) { Text("Increment") }
}
```

`crow new` writes exactly this. Hot reload keeps local `signal`s and six framework controllers (`TextState`, `BackStack`, `ScrollState`, `LazyListState`, `LazyGridState`, `PagerState`), but not `Counter`: the reloaded body builds a new one. Checked on rc.2 with the emulator: tap three times, change the button's label, and the count is back to 0. The first edit a new user makes resets their state, while the docs promise it is kept.

## Proposal

**A local `val` in a `@Ui` function body initialized by a constructor call keeps its instance across reloads**, unless the reload changed what it would construct.

1. **Compiler (`HotReloadLowering`, pre-UI pass):** for `val x = C(args)` directly in a `@Ui` function's body (not in a lambda or a nested function), rewrite the initializer to `HotRegistry.hotRetain(key, C::class) { C(args) }`. The key is the variable's name plus a fingerprint of the initializer's IR (the constructor and its argument expressions, without source offsets). The six controllers keep today's rewrite, which applies wherever they're constructed.
2. **What resets it:**
   - Editing the initializer (`Counter()` to `Counter(start = 5)`): the fingerprint changes, so the key does too, and a new instance is built.
   - Editing the class: a reloaded `Counter` is a new class, `isInstance` fails in `hotRetain`, and a new instance is built (already how `hotRetain` works).
   - Removing the declaration: the unclaimed instance is dropped, and closed if `AutoCloseable` (already how `hotRetain` works).
3. **Runtime guard (`HotRegistry.hotRetain`):** an object whose constructor registered effects or cleanups on the component's owner must not outlive that owner, or its effects are dead after the reload. `hotRetain` runs the factory under a child owner of the current one and checks it afterwards. If the child owner gained children or cleanups, the object is owner-bound: it keeps its child owner (so its lifetime is the component's, as today) and is never carried into a reload, so it's rebuilt as today. Otherwise the empty child owner is disposed and the object is retainable.
4. **Excluded at compile time:** `android.view.View` subclasses (a retained view still has its old parent), and classes from `kotlin.*` and `java.*` (values like `StringBuilder()`, which aren't state holders and would only surprise).

Release builds are untouched: the lowering only runs with `hotReload = true`.

## Why this rule

- **It matches where state lives.** The guidance says screen state goes in a plain class; hot reload should keep exactly that, the way it keeps local signals.
- **It matches what users already expect.** Compose's Live Edit keeps `remember { Counter() }` until the code inside the `remember` changes; React Fast Refresh keeps hook state until the hook changes. Crow has no `remember` because the body runs once per mount, so the local `val` is the slot.
- **No new API.** A `retain { }` wrapper would teach every new user a hot-reload-only concept.

## Alternatives

- **Only classes declared in the project:** the obvious filter, but it doesn't work. On device, `crow dev` compiles only the changed files against the cached classes of the rest, so a project class declared in another file looks external to the compiler.
- **Change the starter instead** (local signals, or the state in DI): it fixes the first impression and nothing else, and contradicts the guidance.
- **Keep everything constructed in a `@Ui` body, lambdas included:** a click handler that builds `Item()` would get the same item back; the rule must be the local `val` slot.

## Tests

- `HotReloadLoweringTest`: a `Counter` from a parent class loader survives a body edit with its count; changing its constructor arguments resets it; a reloaded `Counter` class resets it; a holder whose constructor calls `effect { }` is rebuilt and its effect still runs after the reload; a `val` in a lambda isn't retained; release mode emits no `hotRetain`.
- `HotReloadTest` (runtime): the owner guard, both outcomes.
- On the emulator with an rc build: the `crow new` starter keeps its count through a label edit.

## Open questions for review

1. Is "the constructor registered on the current owner" the right test for owner-bound objects, or can an object bind to the component's lifetime in ways it misses (a coroutine scope captured from `currentCoroutineScope()`, a context read)?
2. Is an IR-dump fingerprint stable enough across compiles of the same source (synthetic names, lambda numbering), or does it need its own structural hash?
3. Should the rule also cover `val x = factory()` calls (not constructors), as Compose's `remember` would? The proposal says no: a function call may return shared or fresh objects, and the compiler can't tell.
