# Crow — A fine-grained reactive UI framework for Android

> **Status:** Proposal · **v3.1 — frozen for Phase 0** (after review rounds 1–4; reviewer verdict: "APPROVED — freeze v3.1 and start Phase 0") · 2026-11-20
> **License (intended):** Apache-2.0
> **One line:** Write code that looks like Jetpack Compose. Get the runtime model of Solid 2.0, compiled ahead-of-time by Kotlin. Never think about recomposition, stability, `remember`, ViewModels, configuration changes or process death again.
> **History:** v1 · v2 · v3 · reviews in reviews/ · change log in [Appendix C](#appendix-c--review-log)

---

## 0. TL;DR

Crow is an Android-native UI framework that **keeps the Compose authoring style** — `@Ui fun`, `Column { }`, `Modifier.padding()`, Material component names — and **replaces the engine underneath**:

| | Jetpack Compose | Crow |
|---|---|---|
| Execution model | Functions re-execute ("recompose"); the runtime skips what it can prove unchanged | **Components run once.** Only the exact bindings that read changed state re-run |
| Unit of update | Restartable function scope | **One property of one node**, in the cheapest render phase |
| Reactivity | Snapshot state + positional memoization (slot/link table) | **Signals** with Solid 2.0 semantics — and **compiled away** for component-local state (§6.3) |
| Stability | `@Stable`, `@Immutable`, strong skipping, compiler reports | **Not a concept** |
| `remember`, `derivedStateOf`, `rememberUpdatedState` | Required, error-prone | **Gone.** `val x by { … }` is derived; a bare reactive read in a `val` is a compile error; props are always current |
| Read deferral (`offset { }`, `graphicsLayer { }`) | Manual, expert-only | **Automatic and phase-precise** |
| Config changes | Activity recreated by default | **Not recreated by default; when the OS forces it, the whole runtime survives anyway** |
| Process death | `rememberSaveable` + `Saver`, runtime crashes, ~1 MB Binder limit | **`savedState()` checked at compile time**, named keys, SIGKILL-safe vault, no size cap |
| ViewModel | Required to survive rotation | **Unnecessary.** Plain classes scoped to any subtree / destination / graph / app |
| Async | `LaunchedEffect` + `produceState` + `collectAsState` + loading flags | **Async is part of the graph**: `resource { }`, `Loading { }`, `isPending`, transactional actions, optimistic state, automatic cancellation |
| Heavy mounts | Pausable composition (1.8+) | **Mounting is a transition**: time-sliced, held, revealed atomically (§7.4) |
| Lists | `LazyColumn` reuses slots but **recomposes** them | Reuse = **rebind props + reset local state** in a few field writes |
| Text input | `TextFieldState` (good, recent) | `TextState` with the same IME-correct buffer model, reactive and saved by default |
| Design system | Material is the default component set; deep customization often copies component code | **Unstyled components + style engine**; Material 3 Expressive is one skin |
| Previews / tests | Layoutlib / Robolectric | **Pure-JVM headless engine** for previews & structural tests; device goldens for pixels |
| Hot reload | Live Edit (limited) | **State-preserving hot reload** designed in from day one |
| Machine access | UI Automator / semantics | **Crow Inspector Protocol** (MCP-compatible) for agents, CI and IDEs |

Crow's goal is measurable improvements over Compose on update cost, scroll smoothness, memory, startup, and APK size — measured publicly, on real devices, against well-configured Jetpack Compose.

---

## 1. Why another UI framework

Jetpack Compose was a generational leap over Android Views. It chose a recomposition model — *re-execute functions and memoize positionally* — which involves trade-offs that Crow explores a different answer to:

1. **Per-property updates instead of function recomposition.** In a recomposition model, a changed `Int` re-executes a function scope, re-evaluates arguments, compares parameters, and walks the slot table; strong skipping, stability inference, and compiler metrics reduce that work. Crow binds signals directly to individual node properties instead.
2. **Compile-time reactive semantics.** Questions like "why did this recompose?", "is this lambda stable?", or "should this use `derivedStateOf`?" stem from function re-execution. Crow's run-once model replaces them with `by { }` derivations and compile-time checks (`CR1001`–`CR1003`).
3. **Phase-precise updates by default.** Deferring reads to layout/draw (`Modifier.offset { }`, `graphicsLayer { }`) is opt-in in recomposition models; Crow's bindings target the cheapest render phase automatically.
4. **Built-in ownership and saved state.** Rather than coordinating `Activity` recreation, `ViewModel`, `rememberSaveable`, `Saver`, and `SavedStateHandle`, Crow handles configuration changes, owner lifetimes, and saved state directly in its runtime.
5. **Material is welded on.** Real design systems copy-paste Material sources to change a state layer.
6. **Tooling is slow.** Previews need layoutlib; UI tests need an emulator or Robolectric.

On the web, **SolidJS** proved — and **Solid 2.0** (released 2026-11-17) refined — a different model: components run once; signals form a dependency graph; the compiler turns template expressions into tiny effects that write straight into the native tree. Solid 2.0 adds what Android apps desperately need: **async as a graph citizen, split effects, transactional actions, optimistic state, and `Loading`/`Errored` boundaries**.

Kotlin is *better suited* to this model than JavaScript:

- **Coroutines** carry transaction context in `CoroutineContext` (Solid's RFCs cite the lack of JS `AsyncContext`) and **cancel superseded async work automatically**.
- **A static type system plus a K2 compiler plugin** can do what no JS compiler can: compile component-local reactive graphs into plain fields and bitmasks (§6.3), specialize primitives, prove purity, check persistence types, and enforce reactive rules as compile errors.
- **Delegated properties** make signals invisible: `var count by signal(0)`; `count++`.

**Crow = Compose's surface + Solid 2.0's semantics + Kotlin's compiler and coroutines + an Android-native render engine + an answer to every Android lifecycle pain.**

---

## 2. Design laws

Ranked. When two conflict, the higher one wins.

1. **Correct by construction.** The easy path is the right path. Mistakes are compile errors with quick-fixes, not runtime surprises.
2. **Run once, update precisely.** Component code runs once per mount. A state change touches the minimum: one node property, in the cheapest phase (layer < draw < placement < layout < structure).
3. **Compose-familiar, not Compose-compatible.** A Compose developer reads Crow code with zero training. Names and shapes carry over; semantics improve.
4. **The platform disappears.** No recreation-driven architecture, no ViewModel, no Bundles, no `Saver`s, no lifecycle-aware collection boilerplate.
5. **Async is not an afterthought.** Loading, errors, pending, optimistic, cancellation, retries, *and mounting itself* are graph semantics.
6. **Performance is a feature with a test suite.** Every claim has a benchmark in CI on real devices; regressions block merge.
7. **Headless first, beautiful by default.**
8. **Inspectable by humans and machines.** Every update can answer "who wrote what, why did this change, what did it cost" — in an overlay and over a protocol.
9. **Escape hatches are explicit and typed.**
10. **Pure-JVM core, Android-native UI.** Non-UI core modules stay pure Kotlin/JVM (zero Android dependency, millisecond unit tests); UI targets Android natively (see [VISION.md](../VISION.md)).

---

## 3. A taste of Crow

### 3.1 Counter

```kotlin
@Ui
fun Counter() {
    var count by signal(0)                      // runs once — no remember
    val doubled by { count * 2 }                // derived (§6.5); `val d = count * 2` is a compile error

    Column(Modifier.padding(16.dp)) {
        Text("Count: $count, doubled: $doubled") // only this text node updates
        Button(onClick = { count++ }) { Text("+1") }
    }
}
```

`Counter()` runs **once**. Because `count` and `doubled` never escape the component, the compiler turns them into two `int` fields and dirty bits on a generated state object (§6.3) — no signal objects, no edges, no boxing. Clicking sets a bit and enqueues the component; at flush, one string template runs and, if the measured width is unchanged, one draw.

### 3.2 Ordinary Kotlin, reactive where it matters

```kotlin
@Ui
fun Inbox(user: User?, messages: List<Message>) {
    if (user == null) {
        SignInPrompt()
        return                                  // top-level guard: the rest of the body is the else-branch
    }
    val greeting by { "Hi ${user.name}" }      // smart cast holds: user is a narrowed, frozen-on-exit getter
    Text(greeting)
    For(messages, key = { it.id }) { m ->       // m: the current Message for this key (reactive)
        MessageRow(m)
    }
}
```

- `if`/`when` in UI position become reactive branches; a top-level early-`return` guard is lowered to `else`.
- Smart casts are **sound**: inside the branch, `user` is a compiler-synthesized narrowed getter that keeps its last value satisfying the condition — including during an exit animation (§7.3).
- Lists use an explicit `For` (Kotlin `for` loops that emit UI are a compile error with a one-click fix, §6.6). `m` reads the *latest* item for its key, so an immutable `Message` replaced by a new instance with the same `id` updates in place.

### 3.3 State that survives everything

```kotlin
@Ui
fun SearchScreen() {
    val query = textState(saved = true)                 // IME-correct buffer, process-death safe
    val results = resource { api.search(query.text) }  // async derived; cancels and re-runs on change

    Column {
        SearchField(query)
        Loading(fallback = { ResultsSkeleton() }) {
            if (results.isPending) LinearProgress()  // "updating…" without hiding results
            LazyColumn { items(results(), key = { it.id }) { r -> ResultRow(r) } }
        }
    }
}
```

### 3.4 A state holder instead of a ViewModel

```kotlin
class Todos(private val api: TodoApi) : StateHolder() {
    val list = optimisticList(source = resource { api.todos() }, key = Todo::id)
    val remaining by derived { list.count { !it.done } }

    val add = action { title: String ->
        list.optimistic { add(Todo(id = tempId(), title = title)) }   // shows instantly
        api.add(title)                                                  // suspend, cancellable
        refresh(list).await()                                           // reconcile with truth
    }                                                                   // failure ⇒ auto-revert
}

@Reactive data class Todo(val id: String, var title: String, var done: Boolean = false)

@Ui
fun TodoScreen(todos: Todos = scoped { Todos(inject()) }) {   // lives as long as the destination
    val draft = textState(saved = true)
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text("${todos.remaining} left", style = Type.titleLarge)
        Row {
            TextField(draft, Modifier.weight(1f))
            Button(onClick = { todos.add(draft.text); draft.clear() },
                   enabled = draft.text.isNotBlank() && !todos.add.isPending) { Text("Add") }
        }
        Loading(fallback = { Spinner() }) {
            LazyColumn {
                items(todos.list, key = { it.id }) { todo ->
                    Row(Modifier.clickable { todo.done = !todo.done }) {  // one checkbox updates
                        Checkbox(checked = todo.done)
                        Text(todo.title)
                    }
                }
            }
        }
    }
}
```

### 3.5 Navigation with typed, suspendable results

```kotlin
@Serializable data object Home : Route
@Serializable data class Profile(val userId: String) : Route
@Serializable data object PickPhoto : Route.ForResult<Uri>

@Ui
fun App() = CrowTheme {
    NavHost(start = Home) {
        screen<Home> { HomeScreen() }
        screen<Profile> { route -> ProfileScreen(route.userId) }
        sheet<PickPhoto> { PhotoPicker(onPicked = { finish(it) }) }
    }
}

// anywhere:
val nav = navigator()
Button(onClick = { launch { nav.navigateForResult(PickPhoto)?.let(::upload) } }) { Text("Upload") }
```

---

## 4. Architecture

```
┌──────────────────────────────────────────────────────────────────────────────┐
│ crow-material3 │ crow-cupertino │ your design system                     │ skins
├──────────────────────────────────────────────────────────────────────────────┤
│ crow-components (headless: behavior + a11y + state) │ crow-style          │
├──────────────────────────────────────────────────────────────────────────────┤
│ crow-navigation │ crow-motion │ crow-query │ crow-image │ crow-forms│
├──────────────────────────────────────────────────────────────────────────────┤
│ crow-foundation: layouts, lazy, scroll, gestures, text, text input, focus  │
├──────────────────────────────────────────────────────────────────────────────┤
│ crow-render (the engine): node tree, fused modifiers, measure/layout, draw,  │
│      layers, input arena, semantics, frame scheduler, (compositor mode)      │
├───────────────────────────────┬──────────────────────────────────────────────┤
│ crow-runtime: owners,       │ crow-state: savedState / persistedState,   │
│ components, control flow,     │ vault, scoped holders, retained runtime      │
│ mounting transitions, context │                                              │
├───────────────────────────────┴──────────────────────────────────────────────┤
│ crow-signals (pure JVM, zero deps): signals, derived, resources, effects,  │
│        actions, optimistic, @Reactive objects, boundaries, owner activity    │
├──────────────────────────────────────────────────────────────────────────────┤
│ crow-compiler (K2 FIR + IR) │ crow-gradle-plugin │ Crow Studio │ PIP    │
├──────────────────────────────────────────────────────────────────────────────┤
│ Backend:  android (RenderNode/HWUI, AccessibilityNodeInfo, IME, autofill)    │
│           + crow-ui-test (Robolectric NATIVE headless tests & PNGs)       │
└──────────────────────────────────────────────────────────────────────────────┘
```

---

## 5. `crow-signals` — the reactive core

A Kotlin re-engineering of **Solid 2.0's reactive semantics** (`@solidjs/signals` 2.0.x). We adopt Solid's hard-won rules and deviate only where Kotlin lets us do better (§5.11). This module is the *dynamic* graph; the compiler (§6.3) erases most of it for component-local state while keeping semantics identical.

### 5.1 Primitives

```kotlin
// Sources (primitive-specialized: IntSignal, LongSignal, FloatSignal, BooleanSignal; value classes map to their carrier)
fun <T> signal(initial: T, equality: Equality<T> = Equality.Structural): Signal<T>
fun <T> signal(derive: (prev: T?) -> T): Signal<T>               // writable derived (Solid 2.0 function form)

// Derivations
fun <T> derived(lazy: Boolean = false, equality: Equality<T> = Equality.Structural, compute: () -> T): Derived<T>
fun <T> resource(loadingValue: T? = null, compute: suspend ResourceScope.() -> T): Resource<T>
fun <K, T> resource(key: () -> K, loadingValue: T? = null, fetch: suspend ResourceScope.(K) -> T): Resource<T>
fun <T> Flow<T>.toSignal(initial: T): Read<T>                     // collects only while owner is active
fun <T> Flow<T>.toResource(): Resource<T>                          // not ready until first emission

// Effects (split, Solid 2.0 style)
fun <T> effect(track: () -> T, run: EffectScope.(value: T, prev: T?) -> Unit)
fun onSettled(block: SettledScope.() -> Unit)                      // replaces onMount
fun onCleanup(block: () -> Unit)

// Mutations
fun <A, R> action(block: suspend ActionScope.(A) -> R): Action<A, R>   // transactional
fun <T> optimistic(source: Read<T>): OptimisticSignal<T>
fun refresh(target: Refreshable): Deferred<Unit>
fun affects(target: Any, key: String? = null)
suspend fun <T : Any> until(timeout: Duration? = null, predicate: () -> T?): T
suspend fun <T> resolve(read: () -> T): T

// Structure
fun <T> root(block: (dispose: () -> Unit) -> T): T
fun <T> untrack(block: () -> T): T
fun flush() ; fun <T> flush(block: () -> T): T
```

`Read<T>` exposes `.value` (tracked), `.peek()` (untracked), and `invoke()`. `Resource<T> : Read<T>` adds `isPending`, `latest`, `error`, `refresh()`, `await()`.

### 5.2 Graph algorithm

- **Push-pull hybrid with a height-ordered heap** (the engine Solid 2.0 kept after benchmarking alternatives): writes push *dirty/check* marks; recomputation pulls in height order; **glitch-free** and **minimal** (diamonds recompute once; equal results cut propagation).
- Equality cut-off by default (`Structural`), overridable (`Referential`, `Never`, custom).
- `lazy = true` derived values autodispose when unobserved; `unobserved` callbacks release resources.
- **Edges carry a version stamp** so recompute re-validates unchanged dependencies without unlink/relink (alien-signals / r3 technique).

### 5.3 Memory layout on ART (realistic budgets)

ART on arm64: 8 B header, 4 B compressed references, 8 B alignment.

| Object | Budget | Notes |
|---|---|---|
| Dynamic signal (ref) | 32 B | `value, config(bits), subsHead, subsTail, ext` + equality in config/static |
| Primitive signal | 32 B | unboxed `int`/`long`/`float` field, no boxing on write |
| Derived | 56–64 B + lambda | hot fields only; async/error/optimistic/lane state in a lazily allocated `ext` |
| Edge | 40 B | src, dst, 4 list links, version |
| **Component-local state (compiled, §6.3)** | **0 B per signal** | fields on one generated object per component instance |

- **No object pools.** ART's TLAB bump allocation makes short-lived edges cheap; pools would promote them to old-gen, add write barriers and risk retention leaks.
- Presence bits in one `config` int keep hot paths monomorphic; cold machinery lives off the node (transplanting Solid's §11b/§12 findings).
- The real lever is not shaving bytes from dynamic nodes — it is **not creating them** (§6.3, §6.4).

### 5.4 Read semantics: two consistent views

v1 proposed "untracked reads see writes, tracked reads see committed values". Review round 1 showed this breaks glitch-freedom (`a = 2; b == a * 2` could fail). v2:

- **Writes apply immediately to the source** and push dirty marks downstream (O(edges), no recomputation).
- **Every read is fresh and glitch-free**: reading a `derived` that is dirty pulls it on demand. `a = 2; check(b == 4)` holds in a click handler.
- **Reactions are batched**: bindings and effect `run` halves execute at flush (§5.5), once, in a consistent state.
- **Async holds create a second view.** While a transition is held (a write caused async work that hasn't landed), the **screen** keeps showing the *committed view* (the old consistent frame). Code that is not reacting to the screen — coroutines, actions, plain functions — reads the *latest view*: new writes, with resources at their **latest settled** value. A resource therefore *lags its inputs* in the latest view until it lands; `resource.await()` returns the value for the current inputs, `resource.isPending` says it is lagging.
- **Handlers run in the view the user saw.** An input event delivered to a node that belongs to a held frame runs its handler in that frame's **committed view plus the handler's own writes**: reads see exactly what was on screen, and a value the handler wrote reads back as written (read-your-writes holds inside the handler). Writes start a new update on top of the latest view. Tapping "Archive all" on a held Inbox archives the Inbox, never the Trash tab whose data hasn't arrived.
- **Read-modify-writes always apply to the latest value.** `page++`, `count += 1`, `signal.update { }` — and **any write whose right-hand side reads the same signal** (`page = page + 1`, `flag = !flag`, `page = (page + 1).coerceAtMost(max)`) — are lowered (before delegate desugaring) to an atomic update of the *latest* value, so tapping "Next" twice while page 2 is still loading goes to page 3 — no dropped taps. A separate plain read of the same signal in that handler still sees the committed value (`val shown = page` is what was on screen); devtools flag handlers that mix the two, and E3 (§23.1) fuzzes these cases. Only *data reads* (what the user is looking at) are pinned to the committed view. `latest { }` and `committed { }` scopes make the choice explicit anywhere.
- **The immediate lane.** State owned by direct manipulation — `TextState`, scroll and pager positions, drag offsets, focus, the visual state of toggles — lives in an *immediate lane* that is **never held**: what the user types or drags is on screen at once even while data downstream of it is in flight. Any signal can opt in: `signal(x, lane = Lane.Immediate)`.
- **One binding, one view.** A binding is always evaluated in exactly one view. If any of its dependencies is held, the *whole* binding renders in the committed view — immediate-lane values included, at the snapshot captured **when that particular transition started** (kept only while it is active; unrelated immediate-lane state is never frozen). So `Text("${results().size} results for '${query.text}'")` shows "42 results for 'apple'" until the "banana" results land, while the text field itself, which reads only `query`, updates on every keystroke. `resource.settledKey` exposes the inputs that produced the visible value.
- Within a binding the two views are never mixed; across bindings, immediate-lane UI may legitimately be ahead of held UI. Outside holds the views are identical. `latest(x)` lets UI deliberately read ahead.
- Inside an `action`, code reads the action's own view (its writes and optimistic overlays); `until { }` reads the authoritative view (overlays excluded), exactly as in Solid 2.0.

### 5.5 Scheduling

- A write schedules a flush as an **asynchronous `Message`** (`Handler.createAsync` on API 28+, `Message.setAsynchronous(true)` on 26–27) — async messages pass the sync barrier `ViewRootImpl` posts while a traversal is pending, and queue at normal position so input and lifecycle messages are not starved.
- **Every Choreographer frame starts with a flush** (before animation, layout, draw), so a frame never renders stale state.
- **Crow's input dispatcher flushes synchronously** after each event's handlers: input → updated nodes in the same frame.
- `Dispatchers.Crow` (= `Main.immediate` + flush after resumption) is the default for owner-scoped coroutines.
- **Cascade guard:** a flush that re-triggers itself more than N times (default 100) aborts with a diagnostic naming the cycle (attribution engine, §19).
- `flush()` / `flush { }` apply immediately **and complete any pending budgeted mounts synchronously** (§7.4) — so `show = true; flush(); field.requestFocus()` and `scrollToItem()` always work.

Frames are decoupled from flushes: flushes update the graph and mark render dirty sets; the frame callback runs *animation → layout → draw → layer* only for dirty nodes.

### 5.6 Ownership & activity

Every computation has an **owner**; owners form a tree that defines disposal (children first, LIFO cleanups) and context. `root { }` inside an owner is owned by its parent; global lifetime is explicit (`detachedRoot { }`).

Owners carry a platform-agnostic **activity state** (`Active`, `Inactive`, `Disposed`) inherited down the tree and driven by hosts (Activity ≥ STARTED, nav destination visible, lazy item on screen, hidden `Loading` content, background tab). `toSignal()`, `whileActive { }`, polling resources and animations pause when their owner is inactive. This lives in `crow-signals`, not in Android code.

### 5.7 Effects and the rules of writing

- **Split effects:** `effect(track = { … }) { value, prev -> … }`. All `track` halves of a flush run before any `run` half; `run` is untracked; cleanups via `onCleanup` in `EffectScope`. Effects never compare values — put a `derived` in front to dedupe.
- **Writes in owned scope are errors** — in component bodies, `derived`, `track`, and resource tracking phases. Compile-time error where provable (FIR), dev-mode runtime check otherwise. Opt-out: `signal(x, ownedWrite = true)`.
- **Bindings** (compiler-generated render effects) run in the render phase of the flush.

### 5.8 Async: resources

**Tracking and threading.** A resource's tracking happens on the graph thread:

- `resource { … }` starts on `Dispatchers.Crow`; reactive reads **before the first suspension point** are tracked (Solid's "tracked until first `await`"). Reads after suspension are untracked snapshots — the compiler warns when it can see one, with a fix to hoist the read.
- `resource(key = { userId }) { id -> api.user(id) }` is the explicit split form: `key` is tracked synchronously; `fetch` is free to run anywhere (`withContext(IO)`).
- Inside a resource, reading another `Resource` that is not ready makes this resource not ready too (it re-runs when the dependency lands); `other.await()` suspends explicitly.
- **Superseded runs are cancelled** (structured concurrency); the visible value is kept until its replacement lands.

**Not-ready propagation without fragile exceptions.** Reading a not-ready resource inside a *synchronous* tracked computation (binding, `derived`) must unwind that computation. Crow makes it robust against Kotlin's `runCatching`/`catch (Throwable)` habit in two layers:

1. **The tracking context is authoritative.** Before unwinding, the read marks the running computation *not ready*. Whatever user code does with the exception, the runtime discards the result and routes the computation to the nearest `Loading` boundary.
2. **The compiler re-throws for you.** Inside tracked lambdas, IR lowering inserts `if (e is NotReady) throw e` at the top of every `catch` that can catch it (and wraps `runCatching`), so control flow stays intact. Unwinding uses a preallocated, stackless `NotReady` (no stack trace cost).

**`Loading` semantics.** Content under a `Loading` that shows its fallback is **mounted, measured and laid out but not revealed**: bindings run and resources start; the subtree's owner is *Inactive* (§5.6), so `onSettled`, effect `run` halves, input, `NativeView` attachment and image reveal are deferred until reveal. After first reveal, changes hold the old content (`isPending` = true) instead of re-showing the fallback, unless `Loading(on = …)` re-arms it (Solid 2.0). `loadingValue` declares a first paint with provisional data instead of a fallback.

`Errored(fallback = { error, retry -> … })` catches errors from computations beneath it.

### 5.9 Actions & optimistic updates

`action { }` wraps a `suspend` block in a **transaction** carried in `CoroutineContext`: every write inside — across suspension points, `withContext`, `async` — commits atomically when the action completes; optimistic overlays revert if it fails or is cancelled.

```kotlin
val rename = action { (todo, text): Pair<Todo, String> ->
    list.optimistic { todo.title = text }   // shows immediately
    affects(todo, "updatedAt")              // this slot reads as pending
    api.rename(todo.id, text)
    refresh(list).await()
}
rename.isPending ; rename.error ; rename.cancel()
```

`until { messages.any { it.clientId == id } }` holds the transaction open until a live source (socket, Room `Flow`, Firestore) confirms; your own optimistic overlay can never satisfy your own acknowledgement.

### 5.10 Reactive objects and collections

```kotlin
@Reactive data class Address(var city: String, var zip: String)
@Reactive data class User(val id: String, var name: String, var address: Address, val tags: ReactiveList<String>)
```

- The K2 plugin keeps every `var` as a **plain backing field** until it is first read in a tracked context; then a compact per-object subscriber table is allocated (one table per object, not one signal per field). Untouched objects cost nothing extra.
- Getters check "is anyone tracking?" first, so debuggers, `toString()` and Java callers stay fast and side-effect free. Java sees ordinary getters/setters.
- `ReactiveList` / `ReactiveMap` / `ReactiveSet`: per-index, per-key and size tracking; `move`, `swap`, structural ops.
- `reconcile(fromImmutable, key = { it.id })` diffs immutable server data into the graph touching only changed leaves; `snapshot(x)` → generated immutable `Frozen` type; `deep(x)` → tracked deep read; `projection { draft -> }` → derived reactive object (Solid `createProjection`); `optimisticList` / `optimistic(obj)` → overlays.

### 5.11 Threading

- A graph is **confined to one thread** (the UI graph to main). Hot paths are lock-free.
- `signal.set()` from any thread is safe: off-thread writes go through a lock-free MPSC queue applied at the next flush (per-thread order preserved). The compiler warns when it sees an off-thread write in UI code.
- **Background graphs are first-class.** A `@Background` state holder runs its derived graph (derived values, resources) on a dedicated worker thread and **publishes immutable snapshots** to the UI graph. The `reconcile` diff is computed on the worker; only the resulting patch is applied on main, touching only changed leaves. Its `var` inputs are **owned by the UI graph** (UI reads its own writes immediately; the worker receives input snapshots), and an FIR check requires every published output to be deeply immutable (`Frozen`, `val`-only data classes, persistent collections), so no mutable object ever crosses threads. Filtering or sorting 50k items, fuzzy search and diffing move off main without `flowOn` + `combine` + `stateIn` plumbing:
  ```kotlin
  @Background class SearchIndex(private val db: Db) : StateHolder() {
      var query by signal("")
      val hits by { db.all().fuzzyFilter(query).take(200) }   // runs on the holder's thread
  }
  // UI: index.hits reads the latest published snapshot; isPending while a newer one is computing
  ```
  Reads of outputs from UI see the last published snapshot (consistent, never torn); `isPending` is true while a newer one is being computed.
- Work that is genuinely thread-safe runs off main: text shaping, image decode, JSON/diffing, `reconcile` preparation (§8.7).

### 5.12 Deliberate deviations from Solid 2.0

| Solid 2.0 | Crow | Why |
|---|---|---|
| After a write, reads return the committed value until flush | Reads are fresh and glitch-free (pull); only reactions are batched; async holds give two consistent views; handlers run in the view the user saw; an immediate lane for direct manipulation (§5.4) | Sequential Kotlin code must read its own writes, and taps must act on what was on screen |
| Default equality `===` | `Structural` (`==`) | Data classes; Compose's default |
| Generator `action` | `suspend` + `CoroutineContext` transaction | Native language support |
| `AbortController` by hand | Automatic coroutine cancellation | Structured concurrency |
| Runtime throws for owned writes; dev warnings for strict reads | Compile errors / warnings with quick-fixes | Law 1 |
| Proxy stores | `@Reactive` classes, lazy per-object tables | No proxies on JVM; faster anyway |
| Everything is a runtime graph | **Component-local graphs compiled to fields + bitmasks** | A static type system makes it possible |

---

## 6. `crow-compiler` — the K2 plugin

Shipped and versioned with the Gradle plugin, tested against every Kotlin release including EAPs.

### 6.1 Components

`@Ui fun Foo(a: A, b: B, onX: () -> Unit, content: @Ui () -> Unit)` gets a hidden `UiScope` (a context parameter where available). There is **no slot table, no groups, no `$changed` bitmasks, no restart lambdas.**

### 6.2 The prop ABI

Parameters of `@Ui` functions **and of functions marked `@Props`** (all modifier factories, style builders, and anything users opt in) are *props*: the callee reads them through getters.

| Argument expression | Passed as | Cost |
|---|---|---|
| literal, `const`, enum entry, `object`, provably static `val` | static value in the call | zero |
| function type (`onClick = { … }`), `@Ui` lambda | as-is (never reactive) | zero |
| a single reactive read (`count`, `user.name`) | reference to the source slot (no lambda) | one pointer |
| anything else (`"Hi $name"`, `a + b`) | getter lambda | one lambda (often merged, §6.4) |

- **Dual-slot ABI (zero allocation for static arguments).** Each prop parameter lowers to two JVM parameters: the raw value and a nullable getter. `@Ui fun Badge(alpha: Float)` becomes `Badge(alpha: Float, alpha$p: FloatProp?, $scope)`. A static call passes `(0.5f, null)` — no wrapper, no boxing; a dynamic call passes `(0f, getter)`. The callee reads `alpha$p?.get() ?: alpha` (one null check, branch-predicted). Reference-typed props use `(raw: T?, prop: Prop<T>?)` the same way.
- **Only reactive value props get a second slot.** Function-typed params, `@Ui` lambdas and `@Once` params are single-slot. Wide non-inlined signatures (more than 8 reactive props — think Material `Text` or `TextField` with ~20 parameters) lower to a packed **`PropBag`**: one generated arg object with raw primitive fields plus a getter bitmask, avoiding 40+ JVM argument slots, register spills and bloated DEX call sites. Because components run once, this is a *mount-time* cost only; updates never go through the call. `@InlineUi` components bypass the ABI entirely. The crossover point (8) is a Phase 0 measurement (§23).
- **Primitive specialization:** getters for `Int`, `Long`, `Float`, `Double`, `Boolean` and value classes over them (`Dp`, `Color`, `TextUnit`, `Offset`, `Size`, …) are specialized interfaces (`FloatProp.get(): Float`) — **no boxing on any update path**. (Generic `@Ui fun <T>` props box like any Kotlin generic; documented, and the IDE marks them.)
- **Modifiers are props too.** `Modifier.alpha(a)` is a `@Props` factory: `a` is captured as a getter wherever the expression appears (`val m = Modifier.alpha(a)` included); the element binds `a` to the layer phase. Modifier extensions built from built-ins need nothing; only low-level custom modifier factories opt in with `@Props` (so the annotation does not spread through app code).
- **No stale closures:** an `onClick` that reads a prop always sees its current value. `rememberUpdatedState` has no reason to exist.
- `@Once` on a parameter opts it out (`initialValue`, `seed`).

### 6.3 Static reactive compilation ("compiled-away signals")

For each component the compiler builds the **local reactive graph**: `signal`, `savedState`, `val x by { }` (§6.5), `derived`, and bindings defined in the body. Every local node that **does not escape** (not passed as a `Read`/`Signal` object, not stored, not captured by an escaping lambda other than event handlers that only write/read it) is compiled into:

- one generated `State` class per component with **unboxed fields** for values,
- a **dirty bitmask** (`Int`/`Long` words) for invalidation,
- a generated `update(mask)` that recomputes exactly the affected local deriveds and node properties in a topological order computed at compile time.

```kotlin
// Source
@Ui fun Counter() { var count by signal(0); val doubled by { count * 2 }; Text("$count / $doubled") }

// Generated (sketch)
class Counter$State(scope: UiScope) : LocalGraph(scope, height = 1) {
    var count = 0; var doubled = 0
    val text0 = scope.text()
    fun setCount(v: Int) {
        if (!onGraphThread()) return postWrite { setCount(v) }   // cached thread ref check, MPSC fallback (§5.11)
        if (ext != null) return ext.write(SLOT_COUNT, v)          // inside an action / held transition
        if (v == count) return
        count = v; markDirty(SLOT_COUNT)                          // sets bits + enqueues this once; never runs bindings
    }
    override fun update(mask: Int) {                              // called by the flush, in heap order
        if (mask and SLOT_COUNT != 0) doubled = count * 2
        if (mask and (SLOT_COUNT or SLOT_DOUBLED) != 0) text0.setText("$count / $doubled")
    }
}
```

Rules that keep compiled graphs exactly equivalent to dynamic ones:

1. **Writes never run reactions.** A setter sets a field and dirty bits and enqueues the `LocalGraph` once; `update(mask)` runs at flush. Two writes in one handler (`first = "Ada"; last = "Lovelace"`) produce one update.
2. **One heap.** A `LocalGraph` is a node in the global height-ordered heap. A local derived that also reads dynamic sources (props, `@Reactive` objects, resources) keeps its cached value as a field but is registered as a heap entry with its own height, so cross-graph ordering stays glitch-free.
3. **Slots, not signals, for children.** A local value read by a child through a prop is passed as `(localGraph, slotId)`; the `LocalGraph` lazily allocates one `subs: Array<Edge?>` indexed by slot. Only values that truly escape (stored, returned, captured by an escaping non-handler lambda) are materialized as dynamic nodes.
4. **Cold promotion for transactions.** Inside an `action` or a held transition a field can't hold both a committed and a pending value, so touched slots are promoted into a lazily allocated `ext: LocalGraphExt` (null for 99% of instances) that carries per-slot committed/pending/optimistic values.
5. **Debuggable.** Debug builds emit `slotNames` / `readSlot` / `writeSlot` tables, so devtools render compiled slots as virtual nodes and hot reload transfers state by `(name, type)` across recompiled `State` classes. Stripped in release.
6. **Opt-out.** `@Dynamic` on a component forces the dynamic graph (for debugging or differential testing, §22).

This is what makes Crow's creation and memory targets (§20) achievable: the ~80% of state that is component-local costs **zero signal objects, zero edges, zero boxing, zero lambdas**.

### 6.4 Binding fusion, intrinsic modifiers, static blueprints

- **Binding fusion:** dynamic properties of one node are fused into one binding with per-property previous-value diffs → one graph node per *node*, not per property. Fusion never crosses a phase **or a lane**: a property that reads only immediate-lane state (`Modifier.offset(dragX)`) is never fused with one that can read held data (`background(if (results().isEmpty()) Red else Blue)`), so a pending fetch can never freeze a drag.
- **Intrinsic modifiers:** built-in modifiers (`padding`, `size`/`fill*`, `offset`, `background`, `border`, `clip`, `alpha`, `graphicsLayer` props, `clickable`, `semantics`, …) are stored as **packed fields on `LNode`** with flag bits, not as linked node objects. Literal chains at a call site are fused at compile time; a `Modifier` value passed through an opaque parameter is fused **when applied** to the node (intrinsic elements recognized and unpacked, the rest kept in a `Modifier.Node`-style overflow chain). Trivial single-child wrappers (`Box(Modifier.padding(16.dp)) { Text(…) }`) fold into their child.
- **Cross-component inlining (wrapper collapse):** design systems nest 4–6 wrappers (`PrimaryButton → ButtonBase → Surface → Box → Text`). Small components marked `@InlineUi` (all Crow foundation/components/skins, and any user component that opts in) have their IR inlined at call sites across modules, so a whole `PrimaryButton` becomes **one `LocalGraph` and two `LNode`s** — no intermediate owners, prop relays or state objects. Components with no state and no owner-requiring calls get **owner elision** even without inlining.
- **Static blueprints:** subtrees with no dynamic inputs compile into compact data tables (`IntArray`/`LongArray` + constant pools) that Crow UI inflates in a tight loop — instead of hundreds of lambda classes that bloat DEX and slow class verification. Dynamic slots in a blueprint are patched by the component's `State`.
- **Phase annotations:** node properties are declared `@Layer`, `@Draw`, `@Placement`, `@Layout`, `@Semantics`; generated code writes straight into that phase's dirty set.

### 6.5 Derived `val`s: explicit, terse, and impossible to get wrong

Component bodies run once, so `val name = user?.name ?: "Guest"` would silently freeze. v2 tried to infer reactivity from purity; round 2 showed that reinvents `@Stable` as `@Pure` and creates a "snapshot surprise" (`val startedAt = tick` silently becoming reactive). v3 rule — explicit, with the compiler as a safety net:

```kotlin
var count by signal(0)
val doubled by { count * 2 }           // derived: always current
val initial = untrack { count }        // deliberate one-time snapshot
val label by derived(equality = Referential) { format(count) }   // derived with options
val broken = count * 2                 // COMPILE ERROR CR1001 → quick-fixes: `by { … }` / `untrack { … }`
```

- `val x by { expr }` is valid Kotlin with **no compiler at all**: `crow-signals` defines `operator fun <T> (() -> T).provideDelegate(…)` (in owner/holder scope), which creates a real `Derived<T>` with the default structural equality cut-off. Behavior — memoization, equality cut-off in front of effects, evaluation count — is therefore **identical with or without the compiler plugin** (plain JVM unit tests of a `StateHolder` included). The compiler only *optimizes* it into a compiled-away slot (§6.3), and inlines a trivial single-consumer expression only when that is provably observationally equivalent. Correctness never depends on the optimizer, and differential testing (§22) compares like with like.
- A **bare reactive read** in a `val` initializer inside a `@Ui` body or a `StateHolder` property initializer is **compile error CR1001**, with the two quick-fixes. No purity analysis, no annotations, no surprises in either direction.
- A `val` that reads no reactive state is an ordinary `val`.

### 6.6 Control-flow lowering

In UI-emitting position only:

- `if/else`, `when` → reactive branches with a tracked condition. Each branch is an owner.
- **Smart casts are preserved soundly:** for every smart-cast *subject* in a branch condition — bare names and stable paths alike (`if (user != null && user.address != null)`, `when (val s = state.current) { is Loaded -> }`) — the compiler synthesizes a narrowed getter inside the branch that returns the current value while the condition holds and the **last value that satisfied it** once the branch starts leaving (exit animation, §7.3). No NPE, no `ClassCastException`.
- **Early `return` works as a guard**: `if (cond) { …; return }` (or a `when` branch ending in `return`, also nested inside another branch). The rest of the body lowers to that guard's `else` (implemented 2026-12-02, `GuardClauses`). A `return` that isn't the last step of its path inside a reactive branch (in a loop, say) is a compile error, CR1004. Because everything after a guard lives in the guard's `else` owner, state declared after the guard resets when the guard flips; a planned info diagnostic (CR1104, "move `signal()` above the guard to keep it") and IDE shading of the guarded region are not built yet.
- `x?.let { … }` in UI position → `Show(when = x) { narrowed -> … }`.
- **Kotlin `for`/`while` that emits UI is a compile error** with a one-click fix to `For(items, key = …) { item -> }`. Loops imply imperative semantics (`break`, `continue`, accumulators) that a keyed reactive list cannot honor; an explicit `For` makes the per-key reactive item visible. (`Repeat(count) { i -> }` covers index loops.)
- Non-emitting statements keep normal Kotlin semantics (run once); §6.5 makes the one dangerous case — a frozen reactive read — a compile error.

### 6.7 Static guarantees (FIR checkers)

| Check | Severity |
|---|---|
| Signal write in component body / `derived` / `track` / resource tracking phase | error (+ fix) |
| Bare reactive read in a `val` initializer (CR1001) | **error** (+ fixes: `by { }` / `untrack { }`) |
| `return` in the middle of a reactive branch (CR1004; guards are rewritten) | error (+ fix: restructure) |
| `Image`/`Icon`/`IconButton` without `contentDescription` (or explicit `decorative = true`) | warning |
| `clickable` with a static size < 48 dp and no touch-target expansion | warning |
| Nested `clickable`s / same-direction nested scroll with unbounded constraints (Compose's classic `LazyColumn` in `verticalScroll` crash) where statically visible | error |
| Reactive read after a suspension point inside `resource { }` | warning (+ fix: hoist / use key form) |
| `savedState()` / `persistedState()` with a non-serializable type | **error** |
| `savedState()` without a stable name (not a delegated property, no explicit key) | error |
| UI-emitting `for`/`while` | error (+ fix: `For`) |
| `catch` that could swallow `NotReady` in a tracked lambda | rewritten automatically; info |
| `@Ui` call outside `@Ui` context | error |
| Holding an `Activity`/`View` `Context` in a signal, holder or saved state | error (leak + recreation hazard) |
| Mutable value published from a `@Background` holder | error |
| Off-main-thread write from UI code (when visible) | warning |
| Blocking I/O in `derived` / bindings (`@Blocking` + heuristics) | warning |

### 6.8 Stable keys

Keys identify state across saves, hot reloads and devtools. They are **name-based, not ordinal-based** (ordinals shift on edits):

`key = (declaring FQN, declaration name, structural path)`

- declaration name = the delegated property name (`var draft by savedState("")` → `draft`) or an explicit `key =`.
- structural path = branch identity (condition site + branch index), `For`/lazy item keys, and **caller declaration names for hooks**: a function that (transitively) allocates saved state is recorded as *state-allocating* in its metadata; each call to it must be assigned to a named `val`/property or wrapped in `key("…") { }`, and its keys are scoped under that name. So `val a = useCounter(); val b = useCounter()` produce `…/a/count` and `…/b/count` — no collision.
- Renaming a property is a key change; the IDE refactoring offers `@MigratedFrom("oldName")`.

---

## 7. `crow-runtime` — components, control flow, lifetime

### 7.1 Components and hooks

- Components are plain functions that create nodes and bindings into the current parent; children lambdas run once inside the parent's scope; layout containers are `inline`.
- **Hooks are just functions.** No rules of hooks: create signals in loops, conditionals, helpers, classes. Anything needing an owner takes it from the ambient scope.

### 7.2 Control flow primitives

What the compiler lowers to, also callable directly: `Show`, `Switch/Match`, `For`, `Repeat`, `Reveal` (coordinated reveal of sibling `Loading`s), `Dynamic` (component chosen by value), `Portal` (overlay/window layer), `Island` (sub-root with its own frame budget and error boundary).

### 7.3 Logical vs. visual disposal

When a branch, list item or destination leaves:

1. **Logical disposal, immediately:** coroutines cancelled, effects and resources disposed, input disabled, focus released, semantics removed, saved-state keys **detached** (a re-entering instance owns them), holders released.
2. **Visual disposal, later:** if any node has an exit transition (`Modifier.exit(…)`, shared element, nav transition), its `LNode`s stay alive as a **ghost** until the animation ends. In a ghost, **reactive bindings are frozen** at their last values (narrowed getters frozen, §6.6), while **animation drivers stay live**: exit progress, `drawBehind` blocks reading it, and shared-element trackers following the incoming screen's moving target bounds. Ghosts are input-inert and invisible to accessibility.

Rapid `false → true` re-entry creates a fresh instance next to the exiting ghost; only the live instance owns state. Tapping a fading "Delete" button cannot double-fire.

### 7.4 Mounting is a transition

Mounting a large branch (a new screen, a new lazy item type, a tab) can take longer than a 8.3 ms frame. In Crow, **mounting is just another async source** in the Solid 2.0 transition model:

- A branch switch whose mount exceeds the frame budget **yields at component boundaries** and continues in following frames into a **detached subtree**.
- Until it completes, the old content stays on screen (held, `isPending` = true) — exactly like a pending resource — then the new subtree is **committed atomically**. Inside a `Loading`, an unfinished mount shows the fallback like any not-ready read.
- Budgets come from the frame clock (`deadline = vsync + budget`), and idle time between frames is used to **pre-mount** predicted content (next lazy items, the likely next destination on `nav.prefetch(...)`).

Contracts:

- **Two kinds of mount transitions.** *Navigation-shaped* (destination changes, destructive flows): the leaving content becomes **input-inert immediately** at the start, so a user can't double-tap "Checkout" during a 30 ms mount. *Swap-shaped* (tabs, filters, `when` on a selector): the old content stays interactive (handlers run in its committed view, §5.4), and a newer trigger **cancels** the in-flight detached mount — partial work is discarded with zero live-tree mutation.
- **Focus** never moves into a detached subtree; it transfers atomically at commit. **Accessibility** never sees detached nodes; one content-changed event is emitted at commit.
- **First paint never blanks:** a mount with no previous frame to hold (first frame of a screen, first `WithConstraints` resolution) completes synchronously in that frame. Budgeting applies only when there is something to hold.
- `flush()` forces pending mounts to complete synchronously (§5.5); tests use `awaitIdle()`.

This matches Compose's pausable composition and goes further: the yield, hold and reveal are the *same* mechanism users already know from async data.

### 7.5 Context

`val Theme = contextOf<Theme>()`; provide with `Theme(value) { … }`; read with `Theme.current` (reactive when the provided value is). Default-less contexts throw a descriptive error when missing.

### 7.6 Lifecycle

Owner-shaped: `onSettled { }` (first committed frame of this subtree), `onCleanup { }`, `whileActive { suspend … }` (runs while the owner is active: host ≥ STARTED, destination visible, item on screen), `whileVisible { }` (≥ 1 px on screen), `launch { }` (owner-scoped coroutine).

---

## 8. `crow-render` ("Crow UI") — the engine

Crow owns its render tree. Building on Compose UI's `LayoutNode` would tie us to `@InternalComposeUiApi`, the snapshot observer, and Compose's heap/APK cost — invalidating the Phase 0 performance gate. We do take Compose's battle-tested *algorithms* (constraint protocol, lookahead, `Modifier.Node` semantics for custom modifiers).

### 8.1 Node tree

- One `CrowHostView` per window keeps IME, a11y, autofill, insets and View interop working without hacks.
- `LNode`: measure policy, **packed intrinsic-modifier fields** (§6.4), optional custom modifier chain, optional layer, children. Hot data (dirty flags, cached constraints/sizes) in packed `long`s.

### 8.2 Phases and dirty sets

`structure → layout → placement → draw → layer → semantics`; each binding writes to the cheapest phase that can express it:

- **Layer** (alpha, transforms, clip, elevation, render effects) → `RenderNode` setters; no re-record.
- **Draw** (colors, brushes, paths) → re-record that node's display list only.
- **Placement** → re-place, no measure.
- **Layout** → re-measure up to the nearest **relayout boundary** (automatic when constraints are tight or size is fixed).
- **Semantics** → diffed lazily, only when an a11y service, test, autofill or PIP client is attached.

### 8.3 Layout protocol

Compose's single-pass constraints, intrinsics on request, alignment lines, `Modifier.layout` and custom `Layout` — plus:

- **Per-node measure cache keyed by constraints.**
- **Lookahead** built in (shared elements, animated bounds, adaptive transitions).
- **Container queries without subcomposition:** `WithConstraints { c -> if (c.maxWidth > 600.dp) Wide() else Narrow() }` is a reactive branch on a size slot written during layout. The **first** resolution mounts synchronously inside layout (like `SubcomposeLayout`, so no blank frame); later switches (resize, fold/unfold) mount within the frame when they fit the budget, otherwise as a held transition (§7.4).
- **Incremental linear layout:** `Column`/`Row`/`Flex` keep per-child main-axis offsets as prefix sums with a dirty index. Resizing or removing child *k* re-measures only *k* and shifts the tail with **placement-only** updates; long containers group children into placement chunks with their own layer, so a tail shift is O(chunks) RenderNode translation writes rather than O(children).

### 8.4 Drawing

RenderNode per layer (API 29+, hidden-API fallback 26–28, as Compose does); `DrawScope`-compatible canvas DSL; `RuntimeShader`/AGSL, blend modes, blur/render effects, mesh gradients. Draw-phase bindings read animated values during the draw pass only.

### 8.5 Input

- **Gesture arenas** (Flutter-style) for deterministic resolution between tap, long-press, drag, nested scroll and transform recognizers; the raw coroutine pointer API stays available.
- Unified **nested scroll** (consumption, fling, stretch overscroll).
- **Focus system** for keyboard, D-pad, rotary, TV: groups, traversal, restoration, focus-visible state.
- Stylus (hover, tilt, pressure, handwriting into text fields), mouse, trackpad.

### 8.6 Frame pipeline

```
vsync ─▶ flush ─▶ mount slices (budgeted) ─▶ animations ─▶ layout(dirty) ─▶ draw(dirty) ─▶ layers ─▶ RenderThread
                                                         idle time ─▶ pre-mount / prefetch / text shaping
```

### 8.7 Threading

- Graph, structure, layout, and all user component code: **main thread** (deterministic). Off-main component setup was cut after review (it would race the single-threaded graph and user code).
- **Off main:** text shaping and measurement (`PrecomputedText`/`MeasuredText` on a background pool, keyed cache), image decoding sized to layout, diff preparation, `@Background` holders (§5.11), vault compaction (§14.2). Vault *serialization* stays on main (§14.2).
- **Layer pass (all API levels):** layer-phase animations and scroll-linked effects run as a zero-allocation pass of primitive `RenderNode` setters at the start of draw (< 0.1 ms on main for typical screens).
- **Compositor mode (experimental, API 34+, Phase 3):** layer-phase properties are plain data, not code, so they can be driven from a **Crow compositor thread**: springs, decays and scroll-linked expressions (`scroll.offset → translationY/alpha/scale`) are compiled into allocation-free *motion expressions* evaluated off main, keeping scrolling and transitions at 120 Hz while main stalls on GC or SDK work. Implementation: Crow-owned `HardwareRenderer` + `SurfaceControl`, frame-synchronized with IME and popups via `SurfaceSyncGroup` (API 34+; earlier versions tear against `WindowInsetsAnimation` and `PopupWindow`s, and `SurfaceControlViewHost` has OEM bugs in touch routing and a11y). Enabled only for full-screen, scroll-heavy surfaces without overlapping `NativeView`s, and only once it beats the layer pass on benchmarks.

### 8.8 Semantics & accessibility

Full semantics tree (roles, states, actions, live regions, collection info, traversal groups) feeding `AccessibilityNodeInfo`, autofill, tests and PIP. Headless components are accessible by default. What can be caught statically is caught **at compile time** (missing `contentDescription`, static touch targets < 48 dp, nested clickables — §6.7); dev-mode **a11y audits** catch the rest at runtime (contrast, dynamic sizes, focus traps).

---

## 9. `crow-foundation`

- **Layouts:** `Box`, `Row`, `Column` (Compose-identical), `Stack`, `Flex` (full flexbox), `Grid` (tracks, fractions, spans, auto-placement, named areas), `FlowRow/FlowColumn`, `Anchors` (ConstraintLayout-style relations), `AspectRatio`, `Spacer`, `Shell` (insets-aware app frame).
- **Scroll:** `Scroll`, `Pager`, `Carousel`, snapping, overscroll; `scroll.offset` is a layer-phase source — collapsing toolbars are jank-free by construction (and compositor-eligible, §8.7).
- **Insets:** `Modifier.safeArea()`, `imePadding()`, animated IME insets, edge-to-edge default, cutouts, hinges (`Env.posture`).
- **Gestures:** `clickable`, `combinedClickable`, `draggable`, `anchoredDraggable`, `transformable`, `pullToRefresh` — all on the arena.

---

## 10. Text and text input

**Text:** spans (`RichText` builder, `AnnotatedString`-compatible), inline content, accessible links, hyphenation, line-break strategies, variable font axes (animatable), fallback, EmojiCompat, selection, `autoSize`. Off-main shaping with a process-wide cache keyed by (text, style, width).

**Text input — v1 over-claimed; v2 is built on the model that actually works with IMEs.** Out-of-process IMEs keep a shadow buffer with selection and a composing span; a controlled `String` API cannot stay in sync with them once the app filters, masks or rewrites text. So:

- **`TextState`** is the source of truth: `text`, `selection`, `composition`, an edit-command log, undo/redo — a `@Reactive` object (fine-grained: a binding reading only `text.length` doesn't update on cursor moves). It syncs with `InputConnection` through batch edits (`beginBatchEdit`/`endBatchEdit`), applying IME commands directly to the buffer — the same model as Compose's `TextFieldState`, which got this right.
- **Transformations, not callbacks:** `inputTransformation` (filter, mask, max length, uppercase) edits the buffer *before* commit and reports minimal changes to the IME; `outputTransformation` (phone formatting, grouping) is display-only with offset mapping. Filtering never restarts input.
- **Programmatic edits** (`state.edit { replace(0, 3, "abc") }`, `state.setText(...)`) are diffed into minimal replace commands; input is restarted only when an edit overlaps the active composing region.
- `TextState` lives in the **immediate lane** (§5.4): typing is never held behind async work it triggers.
- `textState(saved = true)` survives process death with selection. For simple forms, `TextField(name)` also accepts a `Signal<String>` object (`val name = signal("")`, not a delegated `var`) as a convenience two-way binding built on an internal `TextState`; external writes to the signal become diffed edits, and filtering must use `inputTransformation` (an `onValueChange`-style rewrite is not offered, by design).
- Autofill, password managers, stylus handwriting, rich content insertion, secure input, `KeyboardOptions`/`KeyboardActions` parity.

---

## 11. Lists, images, heavy content

### 11.1 Lazy layouts

`LazyColumn`, `LazyRow`, `LazyGrid`, `LazyStaggeredGrid`, `LazyFlow`; Compose's DSL (`item`, `items(key, contentType)`, `stickyHeader`).

**Reuse contract** (fixing the recycled-ViewHolder bug found in review):

1. **Rebind props:** the item prop slot points to the new item — bindings whose values differ update; others don't run.
2. **Reset local state across the whole item subtree:** each slot keeps a flat list of the resettable `State` objects of *every* component inside the item (including nested children such as an `ExpandableText`'s `expanded` or a carousel's `page`). On rebind, each resets its local signals to initial values and cancels/restarts item-scoped coroutines and resources for the new key; branches whose conditions now differ swap as usual. Field writes only — no reallocation of nodes or bindings. Dynamic owners that can't reset in place are disposed and re-mounted (rare, reported in devtools). **Transitions are suppressed during a reset:** branches that close are disposed logically *and* visually at once (no exit ghost from the previous item can stay attached to the recycled row), and branches that open skip their enter animation.
3. **Rehydrate keyed state:** item `savedState` and `rememberedState` (survives scroll-off but not process death) are restored by **item key** from the list's state map. The map is bounded (LRU, default 500 items / 256 KB, configurable per list) and saved with the list.

Plus: contentType pools; budgeted pre-mount in idle time (§7.4); off-main text shaping for upcoming items; size estimation for scrollbars and `scrollToItem`; **anchor preservation** on prepend (chat, timelines); built-in **paging** with placeholders and prepend/append `Loading` states; `animateItem()` on by default.

### 11.2 Images (`crow-image`)

`Image(url | resource | painter)` with memory + disk caches, request coalescing, decode sized to the measured box, hardware bitmaps, crossfade, thumbhash placeholders, animated WebP/AVIF/GIF, SVG. Images can participate in a `Loading` reveal **only when their size doesn't depend on the bitmap** (fixed size or `aspectRatio`) or after a header-only decode provides intrinsic size — no layout deadlock. Pluggable fetchers (OkHttp/Ktor); Coil interop.

---

## 12. `crow-motion`

- **Springs by default**, interruptible, velocity-preserving: `val x by animated(target, spring())`. The animation writes into the cheapest phase its consumer allows (layer for transforms/alpha, draw for colors, layout only for size).
- **Per-frame animation bypasses the reactive graph**; the graph flushes only on target changes. Layer animations are compositor-eligible (§8.7).
- **Enter/exit on any node** — `Box(Modifier.enter(fadeIn() + slideIn()).exit(fadeOut()))` — under `if`, `when`, `For`, lazy lists and navigation, built on logical/visual disposal (§7.3).
- `animateBounds()`, `sharedElement(key)` (across branches, lists and destinations), `animateItem()`; gesture-driven springs, fling decay, predictive-back progress as a source; `sequence { }`, `stagger(30.ms)`, keyframes, path motion; Material 3 Expressive `MotionScheme`.

---

## 13. Styling & design system

### 13.1 Headless components (`crow-components`)

Behavior, state machine, keyboard/focus, accessibility and semantics, no visuals: `ButtonBase`, `Toggle`, `Checkbox`, `RadioGroup`, `Switch`, `Slider`/`RangeSlider`, `TextFieldBase`, `Select`, `Combobox`, `Menu`, `ContextMenu`, `Tooltip`, `Popover`, `Dialog`, `Sheet` (detents), `Tabs`, `Accordion`, `Tree`, date/time picker logic, `Toast` queue, `Carousel`, `SegmentedControl`, `Stepper`. Each exposes **interaction-state sources** (`pressed`, `hovered`, `focused`, `focusVisible`, `dragged`, `selected`, `disabled`, `error`) and slots.

### 13.2 Style engine (`crow-style`)

```kotlin
val Primary = style {
    background(Tokens.primary); contentColor(Tokens.onPrimary)
    shape(Tokens.shapeFull); padding(horizontal = 24.dp, vertical = 10.dp)
    pressed { scale(0.96f); background(Tokens.primary.pressed) }    // animated via MotionScheme
    focusVisible { outline(2.dp, Tokens.focusRing) }
    disabled { alpha(0.38f) }
    variant(Size.Small) { padding(horizontal = 16.dp, vertical = 6.dp) }
}
ButtonBase(onClick = save, style = Primary) { Text("Save") }
```

Styles are composable values (`Primary + Elevated`), variant- and state-aware, token-driven, and compile to phase-typed bindings into intrinsic modifier fields. **Tokens are sources**: theme, dynamic color, contrast or density changes update only bindings that read changed tokens.

### 13.3 Skins

- **`crow-material3`**: the complete Material 3 (+ Expressive) catalog with Compose-identical names and parameters, dynamic color, motion scheme, state layers/ripples — every component a styled headless component. **Customize by overriding a style, never by forking source.**
- A second reference skin proves the headless layer isn't secretly Material-shaped.
- Design-token import from Figma variables / W3C Design Tokens JSON → generated `Tokens` (Gradle task).

---

## 14. State that never dies

### 14.1 Configuration changes: fast path + retained runtime

- **Fast path:** the Gradle plugin declares every `configChanges` flag the compile SDK knows on Crow activities. Configuration is reactive — `Env.locale`, `layoutDirection`, `density`, `fontScale`, `uiMode`, `windowSize` (+ size classes), `orientation`, `posture`, `keyboard` — and `str(R.string.x)`, drawables and other resource reads are bindings. On change, Crow rebuilds configuration contexts, invalidates resource/drawable caches, re-binds exactly what read changed values, and notifies hosted Views.
- **When the OS recreates anyway** (flags added by newer platform versions, OEM modes, desktop windowing, external displays, third-party code calling `recreate()`): the **reactive and logical runtime is retained** across the Activity instance through the non-configuration-instance channel — owner tree, signals, `LocalGraph`s, holders, `TextState`s, navigation stack and the *logical* `LNode` tree. Everything bound to the old Activity or window lives behind a re-attachable **`HostBridge`** and is rebuilt:
  - `CrowHostView` detaches; all `RenderNode` display lists and layout/measure caches are invalidated (density, gamut and size may differ);
  - `Portal` windows (dialogs, popups, sheets, tooltips) are torn down and re-created on the new window token (no `BadTokenException`);
  - Activity-bound `NativeView`s and `ComposeIsland`s are disposed and re-created through their factories (no leaked `Activity`);
  - `InputConnection`, `AutofillManager` sessions, `OnBackPressedDispatcher` callbacks, `ActivityResultRegistry` launchers and permission requests are re-registered (pending results are routed by saved request keys);
  - focus and IME visibility are restored.
  Context-bound objects are never stored in state (FIR error, §6.7), so re-attachment is safe. A forced recreation costs about a re-layout and re-draw, not a cold rebuild.
- Correctness never depends on the fast path: if the runtime cannot be retained (process death), the vault restores (§14.2).

### 14.2 Process death, solved

- **`savedState(initial)`** survives process death; **name-keyed** (§6.8); type-checked at compile time (primitives, `@Serializable`, `Parcelable`, `@Reactive`, enums, collections of those).
- **The State Vault (SIGKILL-safe):**
  - Serialization happens **on main**, where the graph lives: dirty entries are pre-serialized in **idle frame time**, and in `onSaveInstanceState` Crow **synchronously** serializes whatever is still dirty and appends everything pending with `write()` to a per-host-instance vault file in app-private storage. Data in the kernel page cache survives an `lmkd` SIGKILL; no `fsync` is needed on this path. Typical cost: microseconds to low milliseconds (dirty entries only, generated serializers).
  - The file is an append-only log with per-record checksums; a torn tail is discarded. **Compaction** runs on a background thread into a *new* file and swaps it in with an atomic rename under a mutex shared with the save path.
  - The **Bundle** carries the vault id + generation + checksum, plus an inline copy of small critical state (navigation back stack, ≤ 16 KB total) so restoration degrades gracefully even if the file is lost.
  - **No `TransactionTooLargeException`, no size cap.**
  - **Garbage collection is deterministic and multi-task safe:** each file records `Settings.Global.BOOT_COUNT` — saved instance state does not survive a reboot, so files from earlier boots are purged at startup; a host's file is deleted immediately when it finishes for good (`isFinishing && !isChangingConfigurations`); a TTL plus count/size LRU bounds whatever remains (e.g., tasks swiped away from Recents while the process was dead). Nothing is deleted merely because another activity cold-started.
  - Optional encryption at rest.
- Restoration is structural: when a branch, destination or list item re-mounts after process death, its saved state rehydrates by key. **Saved by default:** navigation back stacks, lazy list positions, `textState(saved = true)` contents and selection, pager pages, sheet detents, tab selections.
- **`persistedState(key, default)`** — durable across app restarts (DataStore-backed) and reactive: `var theme by persistedState("theme", ThemeMode.System)`.
- **Process-death simulator:** one tap in the overlay (or `simulateProcessDeath()` in tests, or a PIP command) kills and restores the process.

### 14.3 Scoped state holders (replace ViewModels)

```kotlin
class Checkout(private val cart: CartRepository) : StateHolder() {
    var coupon by savedState("")
    val quote = resource { cart.quote(coupon) }
    val pay = action { method: PaymentMethod -> cart.pay(method) }
}

@Ui fun CheckoutScreen() {
    val checkout = scoped { Checkout(inject()) }                    // destination scope by default
    val cart = scoped(Scope.Graph) { CartSession(inject()) }       // shared across a nav graph
}
```

- **Any plain class can be scoped** with `scoped { }`; `StateHolder` is an optional base giving `savedState` (keyed by property name), `launch`, `onCleared`. Lifetime = an owner scope (subtree, destination, graph, app).
- Built-in tiny DI (`provide { CartRepository(get()) }`) with Hilt / Koin / kotlin-inject adapters.
- Testable as plain classes: `Checkout(FakeCart()).pay(Card)` + `resolve { }`.

---

## 15. Data: `crow-query`

Server-state cache on signals (TanStack Query's best ideas, signal-native):

```kotlin
val user = query(UserKey(id)) { api.user(id) }
val update = mutation { u: User -> api.update(u) } invalidates { UserKey(it.id) }
```

Keyed caching with structural sharing (`reconcile` into `@Reactive` graphs), stale times, refetch on focus/reconnect, retries with backoff, **persisted offline mutation queue** (WorkManager replay), optimistic updates through `action`, navigation prefetch, devtools cache inspector.

---

## 16. Navigation

- **Typed routes** (`@Serializable`); the back stack is a **user-owned `ReactiveList<Route>`**.
- Destinations: `screen`, `dialog`, `sheet`, `overlay`; nested graphs; **adaptive scenes** (list-detail, supporting pane, multi-pane) over the same back stack.
- **Results are suspend calls**: `nav.navigateForResult(PickPhoto)`; the pending result slot is saved across process death.
- Deep links / App Links from route annotations (`@DeepLink("app://profile/{userId}")`), manifest entries generated by the Gradle plugin.
- Predictive back, shared elements, per-destination transitions; `nav.prefetch(route)` pre-mounts in idle time (§7.4) and prefetches queries.
- Each destination is an owner: its holders and saved state live and die with it.

---

## 17. Platform integration

- **Permissions** as reactive values with suspend requests; rationale and "permanently denied → settings" flows built in.
- **Activity results** as suspend functions, process-death safe.
- **Window** sources (multi-window, PiP, foldables, desktop windowing), haptics, system bars, splash, edge-to-edge, per-app language.
- **View interop** both ways: `NativeView(factory, update)` and `CrowView`.
- Later phases: Glance-style widgets (Crow components → RemoteViews), Wear OS, TV, Android Auto.

---

## 18. Interop & migration from Compose

- **Compose inside Crow:** `ComposeIsland { ExistingComposable() }` (Crow tokens bridged to `MaterialTheme`).
- **Crow inside Compose:** `CrowContent { CrowScreen() }` — migrate screen by screen.
- **State bridges:** `Signal ⇄ State`, `Flow/StateFlow ⇄ Signal`, `LiveData → Signal`.
- **Navigation interop** with Navigation Compose / Navigation 3.
- **Automated migration** (IDE actions + OpenRewrite recipes): `remember { mutableStateOf(x) }` → `signal(x)`, `rememberSaveable` → `savedState`, `derivedStateOf` → `val x by { }` / `derived`, `LaunchedEffect(k)` → `effect(track = { k })` or `resource(key = { k })`, `collectAsStateWithLifecycle()` → `toSignal()`, `ViewModel` → `StateHolder` + `scoped`, `CompositionLocal` → context, `BasicTextField(TextFieldState)` → `TextField(TextState)`, `@Composable` → `@Ui`. Unconvertible patterns get TODOs with explanations.

---

## 19. Tooling — Crow Studio & PIP

- **IDE plugin:** live FIR diagnostics; gutter marks for bindings and their phase, compiled-away vs. dynamic nodes, derived `val`s, guarded regions after early returns, lowered branches; "what does this depend on" navigation; migration actions.
- **Headless verification in milliseconds, no emulator required** via `crow-ui-test` (Robolectric NATIVE Skia/Minikin graphics) for structural/layout tests, semantics dumps, and PNG snapshots, plus sub-second real-device hot reload (`crow dev`).
- **Rendering fidelity is explicit:** headless Robolectric NATIVE PNGs cover layout, text shaping, and behavioral tests; **GPU effects (AGSL Liquid Glass, HWUI elevation shadows) and pixel-exact goldens run on real Android** (emulator or device).
- **State-preserving hot reload (Crow Live):** changed component bodies swap in dev builds; affected owners re-mount and rehydrate by name-based keys (§6.8) — screen, scroll, inputs and back stack survive. Target: edit → pixels < 1 s on device.
- **Devtools:** reactive graph explorer (compiled-away nodes shown as virtual nodes), **"why did this update?"** (Solid 2.0's attribution engine ported), phase heatmap, Perfetto tracks, time-travel of writes, action/transaction log, optimistic overlay viewer, query cache, vault inspector, process-death simulator, a11y audit.
- **Crow Inspector Protocol (PIP):** dev and test builds expose the semantics tree, the reactive graph, stable keys and actions over a local, authenticated, structured RPC with an **MCP-compatible** adapter. Agents, CI fuzzers and IDE assistants can query exact state, fire semantic actions, write signals, simulate process death, record traces and assert invariants deterministically. Off in release builds.
- **Production time-travel traces (`.crow-trace`, opt-in):** because Crow owns input dispatch, signal writes, resource results and actions, beta/dogfood builds can keep a 60-second ring buffer (structure + redacted values; **text content and anything marked `@Sensitive` are redacted by default**) and attach a ~20 KB trace to crash and bug reports. Crow Studio — or an agent over PIP — replays it frame by frame against the same build. Off unless the app enables it; never in release builds by default.
- **Testing (`crow-test`)**, JVM by default:
  ```kotlin
  @Test fun addsTodo() = crowTest {
      setContent { TodoScreen(Todos(FakeApi())) }
      onNode(hasText("Add")).assertIsNotEnabled()
      onNode(hasSetTextAction()).performTextInput("Milk")
      onNode(hasText("Add")).performClick()
      awaitIdle()                       // drains graph, resources, mounts, animations (virtual time)
      onNode(hasText("Milk")).assertExists()
      simulateProcessDeath()
      onNode(hasText("Milk")).assertExists()
  }
  ```
- **Diagnostics with fixes:** every warning has a code (`CR1012`), a docs page, and where possible a quick-fix.

---

## 20. Performance

### 20.1 Where Crow wins, and the risk area

| Workload | Compose cost | Crow cost |
|---|---|---|
| Update one value read by one text | re-execute scope, compare args, slot-table walk, apply | set field + bit, run one getter, write one node property |
| Animate alpha/offset | correct only with lambda modifiers | layer property write per frame, always (compositor-eligible) |
| Scroll a reused list item | recompose item content | rebind changed props + reset local fields |
| Theme switch | recompose readers of `MaterialTheme` | re-run bindings reading changed tokens (draw re-record still needed) |
| **Initial creation** | slot/link table inserts + node creation | node creation + bindings — **the risk area** |

Creation is where fine-grained systems pay. Crow's answer is structural, not incremental: **compiled-away local graphs (§6.3), intrinsic modifiers, wrapper collapse, static blueprints and binding fusion (§6.4), the dual-slot primitive ABI (§6.2)**, budgeted mounting (§7.4), and baseline + startup profiles shipped in every artifact.

### 20.2 Targets (gates, not marketing)

Against the then-current stable Compose **best configuration** (strong skipping, link-table composer, pausable composition, R8 full mode, baseline profiles), on Pixel 8a, Pixel 6a and an Android Go device. Two metrics are reported for each: **framework time** (UI-thread CPU attributable to the toolkit) and **frame time** (end-to-end, includes RenderThread/GPU).

| Benchmark | Framework time | Frame time |
|---|---|---|
| Update 1 of 1,000 rows | ≥ 8× faster | ≥ 3× faster |
| Update every 10th of 1,000 rows | ≥ 4× | ≥ 2× |
| Create 1,000 rows | ≤ 1.0× (parity or better) | ≤ 1.0× |
| Swap 2 rows | ≥ 5× | ≥ 3× |
| Remove 1 of 1,000 rows | ≥ 5× (incremental linear layout, §8.3) | ≥ 2× |
| Complex feed fling @120 Hz | — | ≥ 50% fewer janky frames |
| Typing: UI-thread work per keystroke | ≤ 0.5× | (end-to-end p95 latency reported, not gated — IME IPC dominates) |
| Theme / dark-mode switch | ≥ 8× | ≥ 2× |
| Rotation → first frame | vs. default Compose: ≥ 10×; vs. no-recreate Compose: ≥ 1.5× | |
| Forced recreation → first frame (retained runtime) | vs. default Compose: ≥ 5× | |
| Cold start TTID, hello world | — | ≤ 0.75× |
| Cold start, real-app sample: toolkit share of TTID | ≤ 0.7× | (total reported) |
| Retained heap per 1,000 nodes | ≤ 0.8× | |
| APK delta (runtime + foundation + M3, R8) | ≤ 0.7× | |

### 20.3 Protocol

`crow-bench` (open source): identical apps in Views, Compose and Crow; Macrobenchmark + Perfetto; locked clocks; median of N runs; public dashboards; **any regression > 3% on a gate blocks merge.** Compose configurations are reviewed by external Compose experts to avoid strawmen.

---

## 21. Architecture Boundaries (Android-Only UI, Pure-JVM Core)

> **Superseded by [VISION.md](../VISION.md):** Crow is unapologetically Android-only for UI — no KMP build matrix, no desktop/iOS/web UI targets, and no `expect`/`actual` renderer abstraction. A module that needs Android is an Android library and every other module is plain `kotlin("jvm")`; the modules host tools load (`crow-signals`, `crow-runtime`, `crow-state`, `crow-schema`, `crow-inject`) must stay JVM (`checkCorePurity`), while `crow-ui` and optional skins target Android natively.

---

## 22. Engineering & open source

- Monorepo, Gradle, Kotlin 2.x K2-only; modules as in §4. `minSdk 26`, optimal paths on API 29+.
- Explicit API mode, binary-compatibility validation, `@ExperimentalCrowApi`, semver, deprecation cycles.
- **Quality bar:** the reactive core is verified by **differential testing** — random graphs × random write sequences, compiled (§6.3) vs. dynamic (§5) vs. a naive reference evaluator must agree — plus Solid 2.0's scenario catalog ported as conformance tests; property-based tests; fuzzed layout; screenshot tests; benchmarks as tests.
- Docs as a product: interactive tutorial, "Crow for Compose developers", concept docs mirroring Solid's rule documents, cookbook.
- Governance: RFC process (this is RFC-0001), public roadmap, DCO (no CLA), Apache-2.0.

---

## 23. Roadmap with kill/go gates

| Phase | Scope | Exit gate |
|---|---|---|
| **0 · Proof** | signals core; compiler: dual-slot prop ABI + primitive specialization, control flow + sound smart casts, derived `val`s + CR1001, **compiled-away local graphs**, fusion, `@InlineUi`; minimal Crow UI (Box/Row/Column/Text/clickable, intrinsic modifiers); Android backend + headless Robolectric tests; bench harness | Framework-time update ≥ 4× Compose; **creation ≤ 1.0× Compose**; heap ≤ 1.0×; compiler green on Kotlin EAP. **If not met: stop or pivot.** |
| **1 · Spark** | full layout, text + `TextState`, lazy lists + reuse contract, gestures/scroll, insets, focus, a11y, motion core, budgeted mounting, vault + retained runtime, holders, Compose/View interop, crow-test, PIP core | Open-source sample app at parity; all §20 gates except APK/startup |
| **2 · Beam** | headless components, style engine, Material 3 Expressive, navigation, query, image, devtools, previews | M3 catalog parity; migration recipes for top 20 Compose patterns; external beta |
| **3 · Laser** | hot reload, IDE plugin, forms, paging, widgets, migration tooling, docs site, compositor mode (experimental) | 1.0: API freeze; all §20 gates green |
| **4 · Ecosystem** | Wear OS, Android TV, Android Auto, tablet/foldable polish | per-form-factor gates |

### 23.1 Phase 0: the three experiments that run first

These are the riskiest assumptions in the design. Each has a confirm gate and a pre-decided pivot, so the result is a decision rather than an argument.

| # | Experiment | Setup | Confirm | Pivot if |
|---|---|---|---|---|
| **E1** | **Creation cost & heap** — compiled `LocalGraph` + intrinsic modifiers + blueprints vs. link-table Compose | Macrobenchmark + Perfetto + `hprof` retained heap on Pixel 6a and an Android Go device (R8 full, baseline profiles, locked clocks); 1,000 realistic rows (Row, avatar Box, 2 Texts, IconButton, 2 local signals, 1 derived, 4 modifiers, clickable), with and without `@InlineUi` | creation framework time ≤ 0.9×, frame time ≤ 1.0×, retained heap ≤ 0.85× | creation > 1.15× or heap > 1.05× → if `LNode` dominates the heap dump, move hot fields to flat SoA arrays; if `LocalGraph`s/lambdas dominate, widen static blueprints |
| **E2** | **Prop ABI, `@InlineUi`, DEX and call sites** under the K2 plugin | Synthetic 150-component M3-shaped catalog + 30-screen app, R8 full, on Kotlin stable **and** latest EAP; measure DEX method count, APK size, class loads and TTID on Android Go, call overhead on 4- vs. 18-param components | APK delta ≤ 0.75×, DEX methods ≤ 0.8×, zero IR-verifier failures on EAP | dual-slot + `$default` > 1.0× Compose DEX, or > 15% mount-call overhead on wide signatures → lower the `PropBag` threshold or make it the default for non-inline calls |
| **E3** | **Differential fuzzing** of compiled `LocalGraph` vs. dynamic heap vs. a naive reference evaluator | 100,000 random graphs mixing compiled locals, dynamic props, `@Reactive` objects, diamonds, resource holds, action commits/reverts, immediate-lane writes, off-thread writes; plus the ported Solid 2.0 conformance suite | 0 divergences across 100k seeds; 100% conformance | any divergence that needs a fragile special case → narrow escape analysis and fall back to dynamic nodes earlier; glitch-freedom is never traded for speed |

---

## 24. Risks & mitigations

| Risk | Mitigation |
|---|---|
| K2 IR plugin APIs are unstable | Thin IR layer, Kotlin EAP CI matrix, work with JetBrains on extension points |
| Static reactive compilation is complex and must match dynamic semantics exactly | Differential testing (§22); compiler can always fall back to dynamic nodes per component (`@Dynamic`) |
| Cross-module `@InlineUi` inlining increases code size or breaks binary compatibility | Size budget per inlined component; inlining only for components marked `@InlineUi` with ABI-checked bodies; R8 + size dashboards |
| "Handlers run in the view the user saw" surprises code that expects the latest value | `latest { }` escape hatch; devtools mark handlers that ran in a committed view; only applies while a hold is active |
| Owning a render engine (text, IME, a11y) is huge | Platform text, IME and a11y on Android; proven designs (Modifier.Node, relayout boundaries, gesture arenas, `TextFieldState` model) |
| Ecosystem gap vs Compose | Two-way interop from Phase 1; migration tooling; M3 parity |
| Retaining runtime across forced recreation leaks contexts | FIR ban on context in state; `Env.context` indirection; leak tests in CI |
| Vault write cost in `onSaveInstanceState` on huge state | Dirty-only appends, generated serializers, size telemetry and dev warnings |
| Compositor mode complicates IME/a11y/View interop | Experimental, off by default, gated by benchmarks |

---

## 25. Resolved questions

**Round 1:** Q1 read semantics → pull-on-read + two consistent views (§5.4). Q2 lowering → `if`/`when` lowered with sound smart casts; loops explicit `For` (§6.6). Q3 engine → fully custom Crow UI from day 0 (§8). Q4 off-main setup → cut; budgeted mounting + idle pre-mount instead (§7.4, §8.7). Q5 → `@Reactive` via compiler with lazy per-object tables (§5.10). Q6 naming → `resource`, `savedState`/`persistedState`, `StateHolder` + `scoped`; `signal`, `derived`, `@Ui` kept.

**Round 2:** R1 purity-inferred `val`s → cut; explicit `val x by { }` + compile error CR1001 (§6.5). R2 compiled graphs → batched writes, one global heap, slots for children, cold `ext` promotion, debug slot tables (§6.3). R3 mount transitions → navigation-shaped (leaving content inert) vs. swap-shaped (cancellable), atomic focus/a11y commit, no blank first paint (§7.4). R4 forced recreation → retain logical runtime only, rebuild window-bound objects through `HostBridge` (§14.1). R5 compositor mode → API 34+ only, behind benchmarks; layer pass everywhere else (§8.7).

**Round 3:** all seven round-2 blockers resolved; five errata applied as v3.1 (§5.4 handler overlay and latest-based read-modify-writes; one binding, one view; `provideDelegate`-backed `val x by { }`; `PropBag` for wide signatures; no ghosts on lazy recycle; immutable `@Background` outputs). Verdict: start Phase 0 (§23.1).

**Remaining open items are Phase 0 measurements, not paper design:** the real creation cost of `LocalGraph` vs. the link-table composer on ART; how much `@InlineUi` buys on real design systems; dual-slot ABI cost in deep component trees; vault save latency on Android Go devices.

---

## Appendix A — Compose → Crow cheat sheet

| Compose | Crow |
|---|---|
| `@Composable` | `@Ui` |
| `remember { mutableStateOf(x) }` | `signal(x)` |
| `rememberSaveable { … }` + `Saver` | `savedState(x)` (compile-checked) |
| `derivedStateOf { }` | `val x by { … }`, or `derived { }` with options |
| `rememberUpdatedState(x)` | — (props are always current) |
| `LaunchedEffect(k) { }` | `effect(track = { k }) { launch { } }` or `resource(key = { k }) { }` |
| `DisposableEffect` | `onCleanup { }` |
| `SideEffect` | `onSettled { }` / `effect` |
| `produceState` | `resource { }` |
| `collectAsStateWithLifecycle()` | `flow.toSignal(initial)` |
| `CompositionLocalProvider` | `Context(value) { }` |
| `items(list, key)` / `for` + `key` | `For(list, key) { }` / lazy `items(list, key)` |
| `AnimatedVisibility` | `if` + `Modifier.enter/exit` |
| `Modifier.offset { }` / `graphicsLayer { }` | `Modifier.offset(x)` / `.alpha(a)` (automatic phase) |
| `SubcomposeLayout` / `BoxWithConstraints` | `WithConstraints` |
| `ViewModel` + `SavedStateHandle` | `StateHolder` + `savedState`, via `scoped { }` |
| `hiltViewModel()` | `scoped { T(inject()) }` |
| `BasicTextField(TextFieldState)` | `TextField(TextState)` |
| `@Stable` / `@Immutable` | — |
| `MaterialTheme.colorScheme.primary` | `Tokens.primary` |

## Appendix B — Glossary

**Binding:** compiler-generated render effect writing one node's dynamic properties. **Compiled-away node:** a local signal/derived turned into a field + dirty bit. **Owner:** lifetime/context/activity scope. **Held frame / committed view:** the consistent visible state kept while async work or a mount is in flight. **Latest view:** what imperative code reads during a hold. **Relayout boundary:** a node whose size can't change. **Ghost:** a logically disposed subtree kept visually alive for an exit animation. **Vault:** the SIGKILL-safe saved-state store. **PIP:** Crow Inspector Protocol.

## Appendix C — Review log

**Round 1 (Gemini 4 Neon High)** — full review. Accepted: sound smart casts via narrowed frozen getters; modifier factories as `@Props`; primitive specialization; `TextState`-based input (v1 over-claimed IME correctness); async-message + frame-start flushing (v1's `postAtFrontOfQueue` is blocked by sync barriers); synchronous SIGKILL-safe vault writes and task-aware GC (v1's debounced write-behind lost data); cut off-main component setup; config changes as a fast path plus retained runtime; realistic ART memory budgets, no pooling; pull-on-read semantics; compiler-enforced `NotReady` re-throw with authoritative tracking flags; resource tracking until first suspension + key form; `Loading` content deferred side effects; early-return lowering; explicit `For`; reuse contract with local state reset; logical vs. visual disposal; name-based keys and bounded per-list item state; owner activity state in the core; image reveal rules; compiled-away local graphs; intrinsic modifiers; static blueprints; budgeted mounting; compositor mode (experimental); PIP; explicit rendering-fidelity policy; renamed `load`/`saved`/`Store`; restated performance targets with framework vs. frame time.
Author's additions beyond the review: Gemini flagged the "frozen `val`" cliff without prescribing a fix — v2 made pure `val`s reactive (§6.5; replaced in v3); mounting unified with the async transition model (§7.4); retained runtime across forced recreation (§14.1); differential testing of compiled vs. dynamic graphs (§22).
Not adopted as proposed: Gemini suggested an `mmap` ring file for the vault; v2 uses plain synchronous `write()` of dirty entries (same SIGKILL guarantee via the page cache, simpler, no fixed-size ring).

**Round 2 (Gemini 4 Neon High)** — full review. Verified fixed: scheduling, off-main setup removal, ART budgets, `NotReady` handling, ghost/re-entry disposal, owner activity, image deadlock. Accepted: v2's purity-inferred reactive `val`s were wrong (snapshot surprise; `@Pure` would become the new `@Stable`) → explicit `val x by { }` + compile error (§6.5); `LocalGraph` writes batched through the flush, registered in the global heap, thread-checked, with cold `ext` promotion for transactions (§6.3); dual-slot zero-allocation prop ABI (§6.2); fixed the non-compiling `SearchField(state = query)` example (§3.3, §10); `HostBridge` for forced recreation (§14.1); `BOOT_COUNT` + finish-delete + TTL vault GC, main-thread serialization with background compaction (§14.2); caller-scoped hook keys (§6.8); whole-subtree item reset (§11.1); top-level-only early `return` (§6.6); compound smart-cast subjects (§6.6); ghost animation drivers stay live (§7.3); mount transition contracts, `flush()` completes mounts, synchronous first paint for `WithConstraints` (§7.4, §8.3); compositor mode gated to API 34+ (§8.7); `Message.setAsynchronous` on API 26–27 (§5.5); `@Props` limited to low-level factories and modifier fusion at application time (§6.2, §6.4). Ambition accepted: `@InlineUi` wrapper collapse (§6.4), incremental linear layout (§8.3), `@Background` state holders (§5.11), `.crow-trace` (§19), compile-time a11y and layout lint (§6.7).
Author's changes beyond the review: instead of only a `committed { }` escape hatch for the "Archive all on a held Inbox" hazard, **handlers run in the view the user saw** by construction, and direct-manipulation state lives in a never-held **immediate lane** (§5.4); `val x by { }` is correct without the compiler and only *memoized* by it (§6.5).

**Round 3 (Gemini 4 Neon High)** — full review. All seven round-2 blockers marked RESOLVED; verdict **"YES — v3 is solid enough to start Phase 0."** Errata applied as v3.1: handler view = committed view + the handler's own writes (§5.4); read-modify-writes (`page++`, `update { }`) always apply to the latest value — the author's by-construction answer to the reviewer's "dropped second tap" case, instead of documenting a `latest { }` requirement; **one binding, one view**, so immediate-lane values never tear against held data inside a binding, plus `resource.settledKey` (§5.4); `val x by { }` backed by `provideDelegate` creating a real `Derived` so compiled and uncompiled behavior are identical (§6.5); `PropBag` for wide non-inline signatures (§6.2); transitions and ghosts suppressed during lazy recycle reset (§11.1); `@Background` inputs owned by the UI graph, immutable published outputs enforced by FIR, reconcile diff on the worker (§5.11, §6.7). Phase 0 experiments E1–E3 adopted from the review (§23.1).

**Round 4 (Gemini 4 Neon High)** — final check. All five errata CONFIRMED; verdict **"APPROVED — freeze v3.1 and start Phase 0."** Last two fixes applied: any self-referential write (`flag = !flag`, `page = page + 1`), not just `++`/`+=`, is lowered to a latest-based atomic update (the reviewer proposed documenting `update { }`; the compiler handles it instead) (§5.4); binding fusion never crosses lanes, and immediate-lane snapshots are scoped per held transition (§5.4, §6.4).
