# Crow Statecharts, Store, Undo & Time-Travel (`crow-state`) Reference

Package: `crow.state` (`:crow-state`, pure JVM — zero `android.*` dependencies; runs directly under `crow test`).

Reach for `crow-state` when explicit legal states, guarded transitions, state-scoped auto-cancelling async work/timers, undo/redo, or snapshot time-travel beat plain signals. For ordinary screen state, plain `signal`s on a component or `StateHolder` are simpler.

## 1. Hierarchical Statecharts (`stateMachine`)

Model states and events as `sealed interface`s. `StateMachine<S, E>` implements `Read<S>` and `Disposable` — pass it directly into `@Ui` functions (no `@Once` wrapper needed) and read `machine.value` or `machine.state` (tracked) or `machine.peek()` (untracked).

```kotlin
import crow.state.StateMachine
import crow.state.stateMachine
import kotlin.time.Duration.Companion.seconds

sealed interface UploadState {
    data object Idle : UploadState
    data class Uploading(val file: String) : UploadState
    data class Done(val file: String, val url: String) : UploadState
    data class Failed(val file: String, val reason: String) : UploadState
}
sealed interface UploadEvent {
    data class Start(val file: String) : UploadEvent
    data object Cancel : UploadEvent
    data object Retry : UploadEvent
}

fun createUploadMachine(upload: suspend (String) -> String): StateMachine<UploadState, UploadEvent> =
    stateMachine(initial = UploadState.Idle) {
        state<UploadState.Idle> {
            on<UploadEvent.Start>(guardLabel = "non-blank", guard = { it.file.isNotBlank() }, target = UploadState.Uploading::class) { ev ->
                transitionTo(UploadState.Uploading(ev.file))
            }
        }
        state<UploadState.Uploading> {
            invoke(
                id = "upload",
                run = { upload(current.file) },
                onDone = { url -> transitionTo(UploadState.Done(current.file, url)) },
                onError = { err -> transitionTo(UploadState.Failed(current.file, err.message ?: "Error")) },
                doneTarget = UploadState.Done::class,
                errorTarget = UploadState.Failed::class,
            )
            after(30.seconds, pauseWhenInactive = true, target = UploadState.Failed::class) {
                transitionTo(UploadState.Failed(current.file, "Timed out"))
            }
            on<UploadEvent.Cancel>(target = UploadState.Idle::class) { transitionTo(UploadState.Idle) }
        }
        state<UploadState.Failed> {
            on<UploadEvent.Retry>(target = UploadState.Uploading::class) { transitionTo(UploadState.Uploading(current.file)) }
        }
    }
```

### SCXML Semantics & Lifecycle
- **Transition order:** (1) Evaluate `guard`s (pure, untracked) innermost-first (`exact KClass` before supertype event handlers); (2) Cancel `invoke(...)` coroutines & `after(...)` timers on exited states innermost-first; (3) Run `onExit` and dispose exited state `Owner`s innermost-first; (4) Update the reactive state signal; (5) Create child `Owner`s, run `onEntry`, and launch `invoke(...)` / `after(...)` outermost-first.
- **External vs. internal transitions:** `transitionTo(next)` runs exit/entry (re-entering the leaf on self-transitions while keeping enclosing compound parent states alive). `stay(next = current)` updates state payload in place without restarting `invoke(...)` or `after(...)` or running `onExit`/`onEntry`.
- **Compound states:** Nest `state<SubState> { ... }` inside a parent `state<ParentState> { ... }`. Sibling transitions keep the parent `Owner`, `invoke`, and `after` alive.
- **Dormancy-aware timers:** `after(duration, pauseWhenInactive = true)` tracks `Owner.active` — pauses when a screen becomes dormant on a back stack and resumes for the exact remaining milliseconds.
- **Saved state:** Pass `saver: Saver<S>` (and optional `savedKey`) to `stateMachine(...)` to restore/persist across process death via `LocalSavedState`.
- **Owner-scoped disposal:** When created inside an active Crow `Owner`, `StateMachine` registers `onCleanup { dispose() }` automatically; otherwise call `machine.dispose()`.
- **Mermaid export:** `machine.toMermaid()` outputs a valid `stateDiagram-v2` diagram from registered states, nested substates, `on(...)` transitions (annotate `target = NextState::class` / `guardLabel` for edge arrows), `after(...)` timers, and `invoke(...)` services (`doneTarget`/`errorTarget`).

## 2. Parallel Orthogonal Regions (`parallelStateMachine` / `parallel`)

```kotlin
import crow.state.RegionKey
import crow.state.parallelStateMachine

val netKey = RegionKey<Net>("net")
val syncKey = RegionKey<Sync>("sync")
val machine = parallelStateMachine<AppEvent>("App") {
    region(netKey, initial = Net.Online) { /* ... */ }
    region(syncKey, initial = Sync.Idle) { /* ... */ }
}
val netState: Read<Net> = machine.stateOf(netKey)        // fine-grained per-region Read
val pair: Read<Pair<Net, Sync>> = machine.project(netKey, syncKey)
val custom: Read<String> = machine.project { "${this[netKey]}:${this[syncKey]}" }
val allStates: Read<Map<String, Any>> = machine.states   // lazy combined map
machine.send(AppEvent.LostNet)                           // dispatches synchronously to all regions
val diagram: String = machine.toMermaid()                // composite diagram with `--` dividers
```

## 3. `StateStore`, `UndoHistory`, `TimeTravelController` & `TestMachineClock`

- **`StateStore<I>`:** Abstract `Disposable` + `AutoCloseable` unidirectional store with `protected abstract fun handle(intent: I)`, `dispatch(intent)` (FIFO reentrant queueing, untracked), `use(StoreMiddleware<I>): Disposable`, `protected open fun onCleared()`, plus protected helpers `undoHistory(...)` and `timeTravel(...)` whose buffers clear on disposal. Keep individual `Signal` / `Derived` fields on the subclass (never a monolithic copied `UiState`).
- **`UndoHistory<S>`:** O(1) bounded ring buffer (`undoHistory(capacity = 50, snapshot = { ... }, restore = { ... })`). Call `record(label)` **before** mutating state; `undo()` / `redo()` return `Boolean`. Reactive reads: `canUndo`, `canRedo`, `undoCount`, `redoCount`, `lastUndoLabel`, `lastRedoLabel`.
- **`TimeTravelController<S>`:** Bounded timeline (`capacity = 100`, `clock: MachineClock = SystemMachineClock`, `restore: (S) -> Unit`). `record(label, snapshot)`, `stepBack()`, `stepForward()`, `jumpTo(index)`, `clear()`, and `recordingMiddleware(snapshot, labelOf)` for `StateStore.use(...)`. Reactive reads: `entries: Read<List<TimeTravelEntry<S>>>`, `currentIndex`, `canStepBack`, `canStepForward`.
- **`TestMachineClock(initialTimeMs = 0L)`:** Deterministic `MachineClock` for unit tests (`advanceBy(duration)`, `advanceTo(targetMs)`, `pendingCount`). Pass as `clock = testClock` to `stateMachine(...)`, `parallelStateMachine(...)`, or `TimeTravelController(...)`.

## Exact Entry-Point Signatures (`crow.state`)

Generated from `crow-state/src/main/kotlin/crow/state` (`validate_skills.py` checks for drift; `--fix-signatures` rewrites).

<!-- state-signatures:start -->
```kotlin
interface MachineClock
    fun nowMs(): Long
    fun schedule(delay: Duration, onFire: () -> Unit): Disposable
class TestMachineClock(initialTimeMs: Long = 0L)
    fun advanceBy(duration: Duration)
    fun advanceTo(targetMs: Long)
fun <E : Any> parallelStateMachine(name: String = "Parallel", clock: MachineClock = SystemMachineClock, savedKey: String? = null, build: ParallelStateMachineBuilder<E>.() -> Unit): ParallelStateMachine<E>
fun <E : Any> parallel(name: String = "Parallel", clock: MachineClock = SystemMachineClock, savedKey: String? = null, build: ParallelStateMachineBuilder<E>.() -> Unit): ParallelStateMachine<E>
class ParallelStateMachineBuilder<E : Any>
    fun <S : Any> region(name: String, initial: S, saver: Saver<S>? = null, build: StateMachineBuilder<S, E>.() -> Unit): RegionKey<S>
    fun <S : Any> region(key: RegionKey<S>, initial: S, saver: Saver<S>? = null, build: StateMachineBuilder<S, E>.() -> Unit): RegionKey<S>
class ParallelStateMachine<E : Any>
    fun <S : Any> machine(key: RegionKey<S>): StateMachine<S, E>
    fun <S : Any> stateOf(key: RegionKey<S>): Read<S>
    fun <A : Any, B : Any> project(a: RegionKey<A>, b: RegionKey<B>): Read<Pair<A, B>>
    fun <A : Any, B : Any, C : Any> project(a: RegionKey<A>, b: RegionKey<B>, c: RegionKey<C>): Read<Triple<A, B, C>>
    fun <R> project(combine: RegionReader.() -> R): Read<R>
    fun send(event: E): Boolean
    fun toMermaid(): String
fun <S : Any, E : Any> stateMachine(initial: S, saver: Saver<S>? = null, savedKey: String? = null, clock: MachineClock = SystemMachineClock, build: StateMachineBuilder<S, E>.() -> Unit): StateMachine<S, E>
class TransitionScope<S : Any, out CS : S>
    fun transitionTo(next: S)
    fun stay(next: S = current)
class StateBuilder<S : Any, E : Any, CS : S>
    fun onEntry(block: (CS) -> Unit)
    fun onExit(block: (CS) -> Unit)
    fun <reified EV : E> on(guardLabel: String? = null, guard: (GuardScope<CS>.(EV) -> Boolean)? = null, target: KClass<out S>? = null, action: TransitionScope<S, CS>.(EV) -> Unit)
    fun after(duration: Duration, pauseWhenInactive: Boolean = false, target: KClass<out S>? = null, label: String? = null, action: TransitionScope<S, CS>.() -> Unit)
    fun <R> invoke(id: String = "service", run: suspend InvokeScope<CS>.() -> R, onDone: TransitionScope<S, CS>.(R) -> Unit = {}, onError: TransitionScope<S, CS>.(Throwable) -> Unit = {}, doneTarget: KClass<out S>? = null, errorTarget: KClass<out S>? = null)
    fun <reified SUB : CS> state(build: StateBuilder<S, E, SUB>.() -> Unit)
class StateMachine<S : Any, E : Any>
    fun send(event: E): Boolean
    fun toMermaid(): String
abstract class StateStore<I>
    fun use(middleware: StoreMiddleware<I>): Disposable
    fun dispatch(intent: I)
class TimeTravelController<S>(val capacity: Int = 100, val clock: MachineClock = SystemMachineClock, val restore: (S) -> Unit)
    fun record(label: String, snapshot: S)
    fun jumpTo(index: Int): Boolean
    fun stepBack(): Boolean
    fun stepForward(): Boolean
    fun clear()
    fun <I> recordingMiddleware(snapshot: () -> S, labelOf: (I) -> String = { it.toString() }): StoreMiddleware<I>
fun <S> undoHistory(capacity: Int = 50, snapshot: () -> S, restore: (S) -> Unit): UndoHistory<S>
class UndoHistory<S>(val capacity: Int = 50, val snapshot: () -> S, val restore: (S) -> Unit)
    fun record(label: String = "")
    fun undo(): Boolean
    fun redo(): Boolean
    fun clear()
```
<!-- state-signatures:end -->
