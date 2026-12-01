# Owner-bound coroutine scopes

Status: implemented 2026-11-30 (`agent/owner-scope`). ROADMAP "App structure & code health", step 3.

## Problem

Crow has `resource` and `action` for async work that produces a value. Work that doesn't (streaming a reply, a debounce, a polling loop, a fire-and-forget save) has no home, so every caller builds its own scope and its own cancellation:

- Crow Chat counts "stream generations" and keeps a cancel handle by hand (`ChatState.kt`, `streamGeneration`, `activeHandle`).
- `NavHost` makes `CoroutineScope(Dispatchers.Crow + Job())` for its timers (`Navigation.kt:717`); crow-state, crow-guide, crow-lens toasts, crow-image and crow-query each make another.
- Forgetting to cancel one leaks work past its screen and writes into disposed UI.

## Design

**1. Every `Owner` has a scope, made on first use** (`crow-signals`):

```kotlin
public abstract class Owner {
    public val coroutineScope: CoroutineScope      // member, like `active`; lazy, stored in OwnerExt
}
public fun currentCoroutineScope(): CoroutineScope // the current owner's; throws NoOwnerException outside one
```

- **Context:** `SupervisorJob() + Dispatchers.Crow + a handler`. `Dispatchers.Crow` resumes inside a flush, so whatever the coroutine writes is applied and reacted to in the same flush, as with `resource` and `action`. Blocking work uses `withContext(Dispatchers.IO)`.
- **Lifetime:** cancelled in `disposeChildrenAndCleanups()`, after the children are disposed and before the owner's own cleanups run, then dropped. That one place covers both `dispose()` and a computation re-running (effects, derived values and resources re-run through it without being disposed). The jobs are *marked* cancelled before cleanups run; a suspended `finally` runs on a later flush, and `Dispatchers.IO` work stops cooperatively.
- **Disposed owners:** reading the scope of a disposed owner returns one shared, already-cancelled scope, so `launch` is a no-op and nothing is allocated.
- **Errors:** the handler never calls `handleError` directly: a failure can surface off the graph thread (after `withContext(IO)`, or an `UNDISPATCHED` start), outside a flush, or inside a tracking scope. It queues `{ handleError(route, t) }` on `Runtime.tasks` and requests a flush, so the error is routed on the graph thread inside a flush with no observer. `route` is the owner, or `null` once the owner is disposed (its `parent` is gone): a failure from dead UI, such as a throwing `finally`, has no live boundary and is reported as uncaught (thrown out of `flush()`; a crash on Android) rather than dropped. A supervisor job keeps one failed child from cancelling its siblings. `CancellationException` is not an error.
- **Cost:** nothing until first use: no job, no handler, no field beyond the existing `OwnerExt`.
- **Threading:** a UI owner's scope is read first on the graph thread (at mount, like other owner lookups); `OwnerExt` isn't synchronized. Launching from the scope is safe from any thread. The process owner is the exception, see 3.

In `@Ui` code the scope is captured at mount, never looked up in a click handler (there is no current owner there):

```kotlin
@Ui fun SaveButton(doc: Doc) {
    val scope = currentCoroutineScope()
    Button(onClick = { scope.launch { doc.save() } }) { Text("Save") }
}
```

**2. `StateHolder` gets its own** (`crow-inject`):

```kotlin
public abstract class StateHolder : AutoCloseable {
    protected val holderScope: CoroutineScope      // lazy; SupervisorJob() + Dispatchers.Crow + handler
    final override fun close() { /* once: cancel holderScope, then */ onCleared() }
}
```

- It is not a child of a UI owner: a holder outlives its UI while its screen is dormant or unmounted below `keepAlive`. Generated graphs close holders (reverse topological order) before disposing the screen's owner; `close()` cancels the scope, then calls `onCleared()`.
- `close()` becomes idempotent. Nothing is allocated if the scope is never read, and reading it during or after `close()` returns a cancelled scope.
- **Built on `detachedRoot`:** the holder's scope is a detached root owner's `coroutineScope`, and `close()` disposes that owner, so `crow-inject` needs no new `crow-signals` API. **Changed while building:** like every owner, it is read on the graph thread rather than behind a lock; generated graphs create and close holders there, and so do JVM tests.
- Uncaught failures take the same queued path with no boundary (`handleError(null, t)`): thrown out of `flush()`, so a JVM test fails instead of printing to stderr, and a crash on Android. Work that can fail expectedly catches its errors and puts them in a signal the screen renders.
- Named `holderScope`, not `coroutineScope`, so a subclass calling kotlinx's `coroutineScope { }` reads unambiguously.

**3. The process: no new API, but created eagerly.** `processHost.owner.coroutineScope` is the process scope. `ProcessHost` is used from background threads (workers, receivers), so `AndroidProcessHost.attach()` and `TestProcessHost` create it under their existing lock when the process owner is made, and it is published safely; no thread ever lazily initializes the process owner's `OwnerExt`.

**4. Tests drain on close.** `HeadlessApp.close()` and `TestProcessHost.close()` flush after disposing their owner, so cancelled jobs' `finally` blocks run in that test, not in the next one's first flush.

## What it replaces

- **Chat** (in the Chat refactor): `TurnRunner` keeps one `Job`, cancels it to stop or replace a stream, and launches on its holder's `coroutineScope`. The generation counter and the cancel handle go.
- **`NavHost` timers:** `navHost` shares its caller's owner, so it must neither cancel that scope nor create it when unused. It keeps the owner (`currentOwner()`), reads `owner.coroutineScope` only when a hold actually starts, and cancels only its own `holdJob`.
- **Others stay for now:** crow-system's process scope logs failures instead of throwing (a background wake-up mustn't crash the app), and crow-query, crow-image, crow-guide, crow-lens and crow-state own scopes whose lifetime isn't an owner's. Each moves only if it gets simpler.

## Not doing

- **No `launch { }` that finds the owner by itself.** In a click handler there is no current owner, so it would fail exactly where people call it. Capturing the scope at mount is one line and always right.
- **No scope on `ProcessHost`** (`owner.coroutineScope` already is one) and no dispatcher choice (always `Dispatchers.Crow`; switch inside with `withContext`).
- **No `Flow` collection helpers.** `scope.launch { flow.collect { ... } }` is enough; signals are the reactive type in Crow.
- **No virtual time yet.** `Dispatchers.Crow` doesn't implement `Delay`, so `delay()` waits on the wall clock even in `headless { }`, where frames advance a virtual clock. Making headless `delay()` follow `frame(dt)` is a follow-up, needed before debounces and polling are tested headlessly.

## Tests

- Disposing an owner marks its jobs cancelled before its cleanups run; re-running an effect, derived value or resource cancels the previous run's jobs; a disposed owner's scope launches nothing and allocates nothing.
- An uncaught failure reaches the nearest `Errored` boundary on the graph thread, whether it surfaces inside a flush, outside one (an `UNDISPATCHED` start in a click), off the graph thread (after `withContext(IO)`), or inside a tracking scope; with no boundary, or from a disposed owner, it is thrown out of `flush()`. A sibling keeps running; cancellation reaches no boundary.
- A write after a suspension is applied in the flush that resumes it.
- No `OwnerExt` or `Job` is allocated for an owner whose scope is never read (allocation-counting test, as other perf guards do).
- `StateHolder`: `close()` cancels before `onCleared()` and is idempotent; reading `holderScope` after `close()` gives a cancelled scope; an uncaught failure fails the test; a dormant screen's holder keeps running; popping the entry cancels it.
- The process scope is created at attach; concurrent `getOrPut` and scope use from background threads lose no cleanups.
- `HeadlessApp.close()` runs cancelled jobs' `finally` blocks before returning.
- Property test: random trees of owners with launched jobs, disposed and re-run in random order: no job outlives its owner's current run, and every job of a live run still runs.

Reviewed by Gemini (2026-11-30): [reviews/owner-scope.md](reviews/owner-scope.md).
