# Proposal: `crow-state` — Reactive Stores, Time Travel & Typed Statecharts

Status: proposal (ready for maintainer review) · Module: `:crow-state` (pure JVM, Android-ready) · Extends: [ROADMAP.md](../ROADMAP.md) ("State management and state machines")

---

## 1. Prior art, stated fairly

Crow's `Signal` + `Derived` + `Action` + `StateHolder` cover most local and screen state directly. Teams reach for a state library when they want **explicit state-transition rules**, **hierarchical/parallel state machines**, **undo/redo**, or **structured audit/DevTools traces**.

| Library | Best at | Crow's approach |
|---|---|---|
| **XState (TS)** | Hierarchical & parallel statecharts, guards, invoked services, visual diagrams | Kotlin type-safety with zero string event/state IDs; state is a native `Read<S>`, so `when (machine.state)` in `@Ui` updates fine-grained with zero wrapper hooks; invoked async services are native `Resource`/`Action`. |
| **Orbit MVI / MVIKotlin** | Unidirectional intent → reducer → state + side-effects, testable DSL | Supports **fine-grained field signals** *or* snapshot state with built-in undo/redo directly on Crow signals rather than requiring full-state copies or `StateFlow` adapters. |
| **KStateMachine / Tinder StateMachine** | Kotlin DSL for FSMs | Full `Owner`-scoped lifecycle (auto-cancels delayed transitions and invoked services on unmount), built-in `savedState` process-death restoration, `crow-inject` `@Scoped` compatibility, and Mermaid/DOT diagram export. |
| **Redux / Zustand** | Middleware, time-travel debugging, action log | Middleware & time-travel built directly onto Crow's synchronous signal graph and `flush()`, inspectable live in `crow inspect`. |

---

## 2. What it looks like

### A. Plain Signal Store with Actions, Middleware & Undo/Redo

```kotlin
@Inject @Scoped(ScreenScope::class)
class EditorStore(
    private val repo: DocumentRepo,
) : CrowStore<EditorIntent>() {
    // Fine-grained signals — each property updates only the exact node reading it.
    var title by saved("")
    var body by saved("")
    val wordCount by { body.split(Regex("\\s+")).count { it.isNotBlank() } }

    // Opt-in bounded undo/redo over chosen state slices (zero reflection).
    val history = undoHistory(
        capacity = 50,
        snapshot = { title to body },
        restore = { (t, b) -> title = t; body = b },
    )

    val save = action { _: Unit ->
        repo.save(title, body)
    }

    override fun handle(intent: EditorIntent) = when (intent) {
        is EditorIntent.EditTitle -> { history.record("Edit title"); title = intent.text }
        is EditorIntent.EditBody -> { history.record("Edit body"); body = intent.text }
        EditorIntent.Undo -> history.undo()
        EditorIntent.Redo -> history.redo()
        EditorIntent.Save -> { save(Unit); Unit }
    }
}
```

### B. Typed Hierarchical Statechart (`stateMachine`)

```kotlin
sealed interface CheckoutState {
    data object Idle : CheckoutState
    data class Reviewing(val coupon: String? = null) : CheckoutState
    data object Submitting : CheckoutState
    data class Confirmed(val orderId: String) : CheckoutState
    data class Failed(val reason: String) : CheckoutState
}

sealed interface CheckoutEvent {
    data object Start : CheckoutEvent
    data class ApplyCoupon(val code: String) : CheckoutEvent
    data object Submit : CheckoutEvent
    data object Retry : CheckoutEvent
    data object Cancel : CheckoutEvent
}

val checkout = stateMachine<CheckoutState, CheckoutEvent>(
    initial = CheckoutState.Idle,
    saver = checkoutSaver, // optional: survives process death automatically
) {
    state<CheckoutState.Idle> {
        on<CheckoutEvent.Start> { transitionTo(CheckoutState.Reviewing()) }
    }
    state<CheckoutState.Reviewing> {
        on<CheckoutEvent.ApplyCoupon>(guard = { it.code.length >= 4 }) { event ->
            transitionTo(current.copy(coupon = event.code))
        }
        on<CheckoutEvent.Submit> { transitionTo(CheckoutState.Submitting) }
    }
    state<CheckoutState.Submitting> {
        // Invoked async service: cancelled automatically if we leave Submitting or Owner disposes.
        invoke(
            run = { api.submitOrder() },
            onDone = { id -> transitionTo(CheckoutState.Confirmed(id)) },
            onError = { err -> transitionTo(CheckoutState.Failed(err.message ?: "Error")) },
        )
        // Delayed transition (uses Owner-scoped coroutine clock, testable deterministically).
        after(15.seconds) { transitionTo(CheckoutState.Failed("Timed out")) }
        on<CheckoutEvent.Cancel> { transitionTo(CheckoutState.Reviewing()) }
    }
    state<CheckoutState.Failed> {
        on<CheckoutEvent.Retry> { transitionTo(CheckoutState.Submitting) }
    }
}

// Directly reactive in UI:
@Ui fun CheckoutButton(machine: StateMachine<CheckoutState, CheckoutEvent>) {
    when (val s = machine.state) {
        is CheckoutState.Submitting -> CircularProgressIndicator()
        is CheckoutState.Confirmed -> Text("Order #${s.orderId}")
        else -> Button(onClick = { machine.send(CheckoutEvent.Submit) }) { Text("Pay") }
    }
}
```

---

## 3. Semantics

- **Pure JVM & Owner-bound:** `:crow-state` lives in the pure-JVM core layer (`checkCorePurity` clean) and depends only on `:crow-signals`, `:crow-runtime`, and `kotlinx-coroutines-core` (optional `:crow-schema` adapter in a separate extension or helper). Every `CrowStore`, `UndoHistory`, and `StateMachine` attaches to `currentOwner()` (or `StateHolder` lifecycle inside `CrowGraph`), so cleanups, delayed transitions, and invoked services cancel deterministically on disposal.
- **Threading & batching:** `dispatch(intent)` and `send(event)` run synchronously on the graph thread inside a single reactive batch; state updates become visible together on the next `flush()`, matching `Signal` and `Action` semantics.
- **No stringly-typed states or reflection:** `state<S>` matches by `KClass<S>` (with sealed-hierarchy parent matching for hierarchical compound states, e.g. `sealed interface Editing : EditorState` handling shared events for all `Editing` substates). Parallel regions use explicit `parallel { region("a") { ... }; region("b") { ... } }` with typed tuple/record projection signals.
- **Entry, exit & guard order (SCXML / XState semantics):** On transition `S1 → S2`, guards run first (pure, untracked). If accepted: (1) cancel invoked services and `after(...)` timers owned by exited states (innermost-first), (2) run `onExit` actions (innermost-first), (3) update `state` signal, (4) run `onEntry` actions (outermost-first) and start invoked services / `after(...)` timers under a fresh child `Owner` for the entered state.
- **Dormant awareness:** `after(...)` timers and optional invoked polling respect `Owner.active` when configured with `pauseWhenInactive = true`, pausing cleanly on covered screens.
- **Middleware & time travel:** `StoreMiddleware<I>` intercepts `(intent, next)` for logging, analytics, crash breadcrumbs, or DevTools event recording. `TimeTravelController` records `(timestamp, label, snapshot)` entries in a ring buffer and exposes `jumpTo(index)` / `stepBack()` / `stepForward()` for `crow inspect` and unit tests.
- **Process death (`savedState`) & `crow-schema` bridge:** `StateMachine` accepts an optional `Saver<S>` (from `crow-runtime`'s `SavedCodec`) to persist and restore its current state across Android process death; `crow-schema` integration provides `Schema<T>.toSaver(): Saver<T>` so validated state models save/restore with zero reflection and zero manual boilerplate.
- **Diagram export:** `machine.toMermaid(): String` outputs a valid Mermaid `stateDiagram-v2` graph straight from the registered transition table (states, events, guards, `after` timeouts, invoked services) — zero build-time codegen required.

---

## 4. What Crow adds that the others can't express

- **Fine-grained stores without selectors:** `CrowStore` properties are real `Signal`s and `Derived`s, so changing `title` updates only the `Text` bound to `title` without memoized `select()` wrappers or `distinctUntilChanged` chains.
- **`Owner`-driven statechart cancellation:** Every active state in a `StateMachine` owns a child `Owner`, so `invoke { }`, `after(...)`, `effect`, and `crow-query` observers created in a state dispose atomically the instant the machine exits that state.
- **First-class `crow-inject` & `savedState` fit:** `CrowStore` extends `StateHolder` (or integrates with `onCleanup`), so `@Scoped(ScreenScope::class)` and `LocalSavedKeyPrefix` work out of the box.

---

## 5. Performance and build targets

| Metric | Target |
|---|---|
| `StateMachine.send(event)` transition latency (no async invoke) | **≤ 1 µs** (zero reflection, O(depth) dispatch map lookup) |
| Allocation per `CrowStore` signal write (no undo/middleware) | **0 bytes** beyond the underlying `Signal` |
| `UndoHistory` memory | Bounded ring buffer (`capacity`), O(1) push/undo/redo |
| Core purity | Pure JVM (`checkCorePurity` clean, zero `android.*` imports) |

---

## 6. Interop and migration

- Completely optional module — apps that only need `signal()`, `derived()`, `action()`, and `StateHolder` never pull `:crow-state`.
- Existing `StateHolder` classes can adopt `UndoHistory` or embed a `StateMachine` incrementally as a property without rewriting the whole screen.
- `TestMachineClock` lets unit tests advance `after(...)` timers deterministically without real wall-clock delays.

---

## 7. v1 scope and plan

- **Phase S1 (Core primitives):** `CrowStore`, `StoreMiddleware`, `UndoHistory`, `StateMachine` (flat + sealed hierarchical states, guards, `onEntry`/`onExit`, `after`, `invoke`), `TestMachineClock`, `savedState` support, `toMermaid()`, and property-tested transition invariants (disposal order, zero leaks via `subscriberCount`).
- **Phase S2 (Parallel regions & DevTools):** `parallel` statechart regions, `TimeTravelController`, `crow-schema` `Schema.toSaver()` bridge, and `crow-live` hot-reload state-holder preservation hook.
- **Later:** Visual interactive statechart inspector pane inside `crow inspect` / IntelliJ plugin.
