package crow.state

import crow.runtime.Saver
import crow.runtime.savedState
import crow.signals.Crow
import crow.signals.Disposable
import crow.signals.Owner
import crow.signals.Read
import crow.signals.Signal
import crow.signals.currentOwner
import crow.signals.detachedRoot
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.signal
import crow.signals.untrack
import kotlin.reflect.KClass
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Marker annotation scoping the [stateMachine] DSL so outer builder receivers do not leak in. */
@DslMarker public annotation class StateMachineDsl

/**
 * Receiver passed to transition guards, exposing the narrowed [current] state while keeping guards
 * pure and untracked.
 */
public class GuardScope<out CS>
internal constructor(
    /** The active state narrowed to the enclosing `state<CS>` block. */
    public val current: CS
)

/**
 * Receiver passed to transition, timer, and invoked-service completion handlers.
 *
 * Call [transitionTo] to perform an external SCXML transition (exiting exited states, updating the
 * state signal, and entering target states) or [stay] to update the state signal in place without
 * exiting/re-entering the current state.
 */
public class TransitionScope<S : Any, out CS : S>
internal constructor(
    /** The active state narrowed to the enclosing `state<CS>` block. */
    public val current: CS
) {
    internal var outcome: Outcome<S>? = null

    /**
     * Requests an external transition to [next] (re-entering the leaf state on self-transitions).
     */
    public fun transitionTo(next: S) {
        outcome = Outcome(next = next, external = true)
    }

    /**
     * Performs an internal transition: updates the state signal to [next] without cancelling
     * invoked services, cancelling `after(...)` timers, or running `onExit` / `onEntry`.
     */
    public fun stay(next: S = current) {
        outcome = Outcome(next = next, external = false)
    }

    internal class Outcome<S : Any>(val next: S, val external: Boolean)
}

/**
 * Coroutine scope provided to `invoke { ... }` async services on a state.
 *
 * The scope is cancelled atomically the instant the owning state exits or the [StateMachine] is
 * disposed.
 */
public class InvokeScope<out CS>
internal constructor(
    /** The state value active when this service started. */
    public val current: CS,
    scope: CoroutineScope,
) : CoroutineScope by scope

internal class TransitionRule<S : Any, E : Any>(
    val eventClass: KClass<out E>,
    val eventName: String,
    val guardLabel: String?,
    val targetName: String?,
    val guard: ((S, E) -> Boolean)?,
    val action: (TransitionScope<S, S>, E) -> Unit,
)

internal class AfterRule<S : Any>(
    val duration: Duration,
    val pauseWhenInactive: Boolean,
    val label: String?,
    val targetName: String?,
    val action: (TransitionScope<S, S>) -> Unit,
)

internal class InvokeRule<S : Any>(
    val id: String,
    val doneTargetName: String?,
    val errorTargetName: String?,
    val launch:
        (
            state: S,
            scope: CoroutineScope,
            onResult: (TransitionScope<S, S>.() -> Unit) -> Unit,
        ) -> Unit,
)

internal class StateDef<S : Any, E : Any>(
    val stateClass: KClass<out S>,
    val name: String,
    val parent: StateDef<S, E>?,
) {
    val children = ArrayList<StateDef<S, E>>()
    val transitions = ArrayList<TransitionRule<S, E>>()
    val onEntries = ArrayList<(S) -> Unit>()
    val onExits = ArrayList<(S) -> Unit>()
    val afterRules = ArrayList<AfterRule<S>>()
    val invokeRules = ArrayList<InvokeRule<S>>()

    fun ancestorChain(): List<StateDef<S, E>> {
        val reversed = ArrayList<StateDef<S, E>>()
        var cur: StateDef<S, E>? = this
        while (cur != null) {
            reversed.add(cur)
            cur = cur.parent
        }
        reversed.reverse()
        return reversed
    }
}

/** DSL builder for a single state [CS] (or compound parent state) inside [stateMachine]. */
@StateMachineDsl
public class StateBuilder<S : Any, E : Any, CS : S>
internal constructor(
    private val def: StateDef<S, E>,
    private val allDefs: MutableList<StateDef<S, E>>,
) {
    /**
     * Registers a callback that runs inside the state's fresh child [Owner] whenever this state is
     * entered (outermost-first). Any `effect`, `onCleanup`, or resource created inside [block]
     * disposes atomically when this state exits.
     */
    public fun onEntry(block: (CS) -> Unit) {
        @Suppress("UNCHECKED_CAST") // Invoked only when the active state is an instance of CS.
        def.onEntries.add { state -> block(state as CS) }
    }

    /**
     * Registers a callback that runs untracked whenever this state is exited (innermost-first),
     * right after this state's invoked services and `after(...)` timers have been cancelled.
     */
    public fun onExit(block: (CS) -> Unit) {
        @Suppress("UNCHECKED_CAST") // Invoked only when the exiting state is an instance of CS.
        def.onExits.add { state -> block(state as CS) }
    }

    /**
     * Registers a transition handler for events of type [EV] (including subtypes of [EV]).
     *
     * If [guard] is supplied, it runs pure and untracked before any exit/entry work; if it returns
     * `false`, the machine continues checking subsequent rules and parent states. Pass [target]
     * optionally to annotate static target edges in [StateMachine.toMermaid].
     */
    public inline fun <reified EV : E> on(
        guardLabel: String? = null,
        noinline guard: (GuardScope<CS>.(EV) -> Boolean)? = null,
        target: KClass<out S>? = null,
        noinline action: TransitionScope<S, CS>.(EV) -> Unit,
    ) {
        onClass(
            eventClass = EV::class,
            guardLabel = guardLabel,
            guard = guard,
            target = target,
            action = action,
        )
    }

    /**
     * Non-inline registration backing [on] for explicit [KClass] event dispatch without reflection.
     */
    @PublishedApi
    internal fun <EV : E> onClass(
        eventClass: KClass<EV>,
        guardLabel: String? = null,
        guard: (GuardScope<CS>.(EV) -> Boolean)? = null,
        target: KClass<out S>? = null,
        action: TransitionScope<S, CS>.(EV) -> Unit,
    ) {
        val guardFn: ((S, E) -> Boolean)? = guard?.let { g ->
            { state, event ->
                @Suppress("UNCHECKED_CAST") // Dispatched only when state is CS and event is EV.
                g(GuardScope(state as CS), event as EV)
            }
        }
        val actionFn: (TransitionScope<S, S>, E) -> Unit = { scope, event ->
            @Suppress("UNCHECKED_CAST") // Dispatched only when scope.current is CS and event is EV.
            action(scope as TransitionScope<S, CS>, event as EV)
        }
        val effectiveGuardLabel =
            when {
                guardLabel != null -> guardLabel
                guard != null -> "guard"
                else -> null
            }
        def.transitions.add(
            TransitionRule(
                eventClass = eventClass,
                eventName = eventClass.simpleName ?: "Event",
                guardLabel = effectiveGuardLabel,
                targetName = target?.simpleName,
                guard = guardFn,
                action = actionFn,
            )
        )
    }

    /**
     * Schedules a delayed transition that fires after [duration] while this state remains active.
     *
     * Cancelled automatically if the state exits or the machine disposes. When [pauseWhenInactive]
     * is `true`, the timer observes the owning `Owner.active` signal, pausing while dormant and
     * resuming for the exact remaining time when reactivated.
     */
    public fun after(
        duration: Duration,
        pauseWhenInactive: Boolean = false,
        target: KClass<out S>? = null,
        label: String? = null,
        action: TransitionScope<S, CS>.() -> Unit,
    ) {
        def.afterRules.add(
            AfterRule(
                duration = duration,
                pauseWhenInactive = pauseWhenInactive,
                label = label,
                targetName = target?.simpleName,
                action = { scope ->
                    @Suppress("UNCHECKED_CAST") // Fired only while state is CS.
                    action(scope as TransitionScope<S, CS>)
                },
            )
        )
    }

    /**
     * Launches an async service owned by this state's child [Owner] upon entry.
     *
     * The coroutine starts on `Dispatchers.Crow` up to its first suspension and is cancelled
     * atomically if this state exits or the machine disposes. Results or errors from a cancelled or
     * superseded entry are discarded and never invoke [onDone] or [onError].
     */
    public fun <R> invoke(
        id: String = "service",
        run: suspend InvokeScope<CS>.() -> R,
        onDone: TransitionScope<S, CS>.(R) -> Unit = {},
        onError: TransitionScope<S, CS>.(Throwable) -> Unit = {},
        doneTarget: KClass<out S>? = null,
        errorTarget: KClass<out S>? = null,
    ) {
        def.invokeRules.add(
            InvokeRule(
                id = id,
                doneTargetName = doneTarget?.simpleName,
                errorTargetName = errorTarget?.simpleName,
                launch = { state, scope, deliver ->
                    @Suppress("UNCHECKED_CAST") // Started only while active state is CS.
                    val invokeScope = InvokeScope(state as CS, scope)
                    val job = scope.coroutineContext[Job]
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        var hasResult = false
                        var resultValue: Any? = null
                        var caughtError: Throwable? = null
                        try {
                            resultValue = invokeScope.run()
                            hasResult = true
                        } catch (c: CancellationException) {
                            if (job?.isCancelled == true) return@launch
                            caughtError = c
                        } catch (t: Throwable) {
                            caughtError = t
                        }
                        if (job?.isCancelled == true) return@launch
                        if (hasResult) {
                            @Suppress(
                                "UNCHECKED_CAST"
                            ) // resultValue was produced by invokeScope.run(): R.
                            val typed = resultValue as R
                            deliver {
                                @Suppress(
                                    "UNCHECKED_CAST"
                                ) // Guarded by active state check before deliver runs.
                                onDone(this as TransitionScope<S, CS>, typed)
                            }
                        } else if (caughtError != null) {
                            val err = caughtError
                            deliver {
                                @Suppress(
                                    "UNCHECKED_CAST"
                                ) // Guarded by active state check before deliver runs.
                                onError(this as TransitionScope<S, CS>, err)
                            }
                        }
                    }
                },
            )
        )
    }

    /**
     * Declares a nested substate [SUB] inside this compound parent state [CS].
     *
     * Transitions between sibling substates keep this parent state active (its `Owner`, `invoke`,
     * and `after` timers stay alive). Transitions exiting the parent unwind substates
     * innermost-first before exiting the parent.
     */
    public inline fun <reified SUB : CS> state(noinline build: StateBuilder<S, E, SUB>.() -> Unit) {
        registerSubstate(SUB::class, build)
    }

    @PublishedApi
    internal fun <SUB : CS> registerSubstate(
        stateClass: KClass<SUB>,
        build: StateBuilder<S, E, SUB>.() -> Unit,
    ) {
        val child =
            StateDef<S, E>(
                stateClass = stateClass,
                name = stateClass.simpleName ?: "State",
                parent = def,
            )
        def.children.add(child)
        allDefs.add(child)
        StateBuilder<S, E, SUB>(child, allDefs).apply(build)
    }
}

/** Top-level DSL builder for [stateMachine]. */
@StateMachineDsl
public class StateMachineBuilder<S : Any, E : Any> internal constructor() {
    internal val topLevelDefs: ArrayList<StateDef<S, E>> = ArrayList()
    internal val allDefs: ArrayList<StateDef<S, E>> = ArrayList()

    /** Registers a top-level state (or sealed parent state) [CS] and its handlers. */
    public inline fun <reified CS : S> state(noinline build: StateBuilder<S, E, CS>.() -> Unit) {
        registerState(CS::class, build)
    }

    @PublishedApi
    internal fun <CS : S> registerState(
        stateClass: KClass<CS>,
        build: StateBuilder<S, E, CS>.() -> Unit,
    ) {
        val def =
            StateDef<S, E>(
                stateClass = stateClass,
                name = stateClass.simpleName ?: "State",
                parent = null,
            )
        topLevelDefs.add(def)
        allDefs.add(def)
        StateBuilder<S, E, CS>(def, allDefs).apply(build)
    }
}

/**
 * Typed, reflection-free, [Owner]-scoped hierarchical statechart built on Crow signals.
 *
 * Implements [Read] so passing a [StateMachine] into a `@Ui` function requires no `@Once` wrapper
 * and reading [value] or [stateSignal] participates directly in Crow's fine-grained tracking and
 * `CR1001` freeze checks.
 *
 * Every entered state owns a fresh child [Owner] (cancelled atomically on state exit or machine
 * disposal). Transitions follow exact SCXML order:
 * 1. Evaluate guards (pure, untracked) innermost-first.
 * 2. Cancel invoked services & `after(...)` timers of exited states (innermost-first).
 * 3. Run `onExit` actions and dispose exited state `Owner`s (innermost-first).
 * 4. Update the reactive state signal.
 * 5. Create child `Owner`s, run `onEntry` actions, and launch `invoke(...)` & `after(...)` for
 *    entered states (outermost-first).
 */
public class StateMachine<S : Any, E : Any>
internal constructor(
    initial: S,
    private val topLevelDefs: List<StateDef<S, E>>,
    private val allDefs: List<StateDef<S, E>>,
    private val clock: MachineClock,
    saver: Saver<S>?,
    savedKey: String?,
) : Read<S>, Disposable {
    private class ActiveState<S : Any, E : Any>(
        val def: StateDef<S, E>,
        val stateOwner: Owner,
        val servicesOwner: Owner,
        val entryGeneration: Long,
    )

    private sealed interface PendingOp<S : Any, E : Any> {
        class Event<S : Any, E : Any>(val event: E) : PendingOp<S, E>

        class AsyncOutcome<S : Any, E : Any>(
            val active: ActiveState<S, E>,
            val run: TransitionScope<S, S>.() -> Unit,
        ) : PendingOp<S, E>
    }

    private val parentOwner: Owner? = currentOwner()
    private val machineOwner: Owner =
        if (parentOwner != null) {
            runWithOwner(parentOwner) {
                root { checkNotNull(currentOwner()) { "root { } must have an active owner" } }
            }
        } else {
            detachedRoot {
                checkNotNull(currentOwner()) { "detachedRoot { } must have an active owner" }
            }
        }

    private val _state: Signal<S>
    private val initialStateName: String = initial::class.simpleName ?: "Initial"
    private val exactDefs: Map<KClass<out S>, StateDef<S, E>>
    private val activeStates = ArrayList<ActiveState<S, E>>()
    private val pendingOps = ArrayDeque<PendingOp<S, E>>()
    private var entryGeneration: Long = 0L
    private var inStep = false
    private var disposed = false

    init {
        val map = HashMap<KClass<out S>, StateDef<S, E>>(allDefs.size)
        for (def in allDefs) {
            map[def.stateClass] = def
        }
        exactDefs = map

        _state =
            runWithOwner(machineOwner) {
                if (saver != null) {
                    savedState(savedKey ?: DEFAULT_SAVED_KEY, initial, saver)
                } else {
                    signal(initial)
                }
            }

        // Tie machine disposal to parentOwner disposal so disposed flag and activeStates clean up
        // too.
        parentOwner?.let { p ->
            runWithOwner(p) {
                onCleanup { dispose() }
            }
        }

        // Enter initial (or restored) state immediately inside a step so reentrant ops queue
        // cleanly.
        val startingState = _state.peek()
        inStep = true
        try {
            untrack {
                enterStates(resolveChain(startingState), startingState)
                drainPending()
            }
        } finally {
            inStep = false
        }
    }

    /**
     * Reactive [Read] of the current state (for explicit `.value` tracking or passing to helpers).
     */
    public val stateSignal: Read<S>
        get() = _state

    /**
     * Current state value (tracked when read inside a reactive scope).
     *
     * Convenient for subjectless `when { machine.state is ... }` branches and expression-position
     * `when (val s = machine.state) { ... }` inside `@Ui` arguments.
     */
    public val state: S
        get() = _state.value

    /** Same as [state]; implements [Read] so `StateMachine` is recognized as a reactive carrier. */
    override val value: S
        get() = _state.value

    /** Reads the current state without subscribing the active tracking scope. */
    override fun peek(): S = _state.peek()

    /** `true` once [dispose] has run (or the enclosing [Owner] was disposed). */
    public val isDisposed: Boolean
        get() = disposed || machineOwner.isDisposed

    /**
     * Sends [event] to the machine synchronously inside the current reactive batch.
     *
     * Returns `true` if a matching transition rule (with passing guard) handled [event], or `false`
     * if the machine is disposed or no rule matched. Reentrant calls from inside `onEntry`,
     * `onExit`, or a synchronous `invoke` are queued FIFO and processed before the outer call
     * completes.
     */
    public fun send(event: E): Boolean {
        if (isDisposed) return false
        if (inStep) {
            pendingOps.addLast(PendingOp.Event(event))
            return true
        }
        inStep = true
        return try {
            untrack {
                val handled = processEvent(event)
                drainPending()
                handled
            }
        } finally {
            inStep = false
        }
    }

    /**
     * Exports a valid Mermaid `stateDiagram-v2` diagram from this machine's registered states,
     * nested substates, event transitions, guards, `after(...)` timers, and `invoke(...)` services.
     */
    public fun toMermaid(): String = buildString {
        appendLine("stateDiagram-v2")
        appendLine("    [*] --> $initialStateName")
        appendMermaidDefs(this, topLevelDefs, indent = "    ")
    }
        .trimEnd()

    internal fun appendMermaidBody(out: StringBuilder, indent: String) {
        out.appendLine("${indent}[*] --> $initialStateName")
        appendMermaidDefs(out, topLevelDefs, indent)
    }

    /**
     * Disposes this machine, cancelling all active invoked services, `after(...)` timers, state
     * `Owner`s, and saved-state registrations. Idempotent.
     */
    override fun dispose() {
        if (disposed) return
        disposed = true
        pendingOps.clear()
        for (i in activeStates.indices.reversed()) {
            activeStates[i].servicesOwner.dispose()
        }
        activeStates.clear()
        machineOwner.dispose()
    }

    private fun drainPending() {
        while (!isDisposed && pendingOps.isNotEmpty()) {
            when (val op = pendingOps.removeFirst()) {
                is PendingOp.Event -> processEvent(op.event)
                is PendingOp.AsyncOutcome -> processAsyncOutcome(op.active, op.run)
            }
        }
    }

    private fun processEvent(event: E): Boolean {
        if (isDisposed) return false
        val currentState = _state.peek()
        // Walk innermost-first so child states take precedence over parent states.
        for (i in activeStates.indices.reversed()) {
            val def = activeStates[i].def
            val matched = findMatchingRule(def, currentState, event)
            if (matched != null) {
                val scope = TransitionScope<S, S>(currentState)
                matched.action(scope, event)
                val outcome = scope.outcome
                if (outcome != null) {
                    applyTransition(outcome.next, outcome.external)
                }
                return true
            }
        }
        return false
    }

    private fun findMatchingRule(
        def: StateDef<S, E>,
        currentState: S,
        event: E,
    ): TransitionRule<S, E>? {
        val exactEventClass = event::class
        // Pass 1: exact event KClass match takes precedence over supertype event handlers.
        for (rule in def.transitions) {
            if (rule.eventClass == exactEventClass) {
                val guard = rule.guard
                if (guard == null || guard(currentState, event)) return rule
            }
        }
        // Pass 2: supertype event handlers (sealed event hierarchies).
        for (rule in def.transitions) {
            if (rule.eventClass != exactEventClass && rule.eventClass.isInstance(event)) {
                val guard = rule.guard
                if (guard == null || guard(currentState, event)) return rule
            }
        }
        return null
    }

    private fun deliverAsyncOutcome(
        active: ActiveState<S, E>,
        run: TransitionScope<S, S>.() -> Unit,
    ) {
        if (isDisposed || active.servicesOwner.isDisposed) return
        if (inStep) {
            pendingOps.addLast(PendingOp.AsyncOutcome(active, run))
            return
        }
        inStep = true
        try {
            untrack {
                processAsyncOutcome(active, run)
                drainPending()
            }
        } finally {
            inStep = false
        }
    }

    private fun processAsyncOutcome(
        active: ActiveState<S, E>,
        run: TransitionScope<S, S>.() -> Unit,
    ) {
        if (isDisposed || active.servicesOwner.isDisposed) return
        if (activeStates.none { it === active && it.entryGeneration == active.entryGeneration })
            return
        val currentState = _state.peek()
        val scope = TransitionScope<S, S>(currentState)
        scope.run()
        val outcome = scope.outcome ?: return
        applyTransition(outcome.next, outcome.external)
    }

    private fun applyTransition(nextState: S, external: Boolean) {
        if (isDisposed) return
        val oldState = _state.peek()
        if (!external) {
            _state.value = nextState
            return
        }

        val newChain = resolveChain(nextState)
        var lca = 0
        while (
            lca < activeStates.size &&
                lca < newChain.size &&
                activeStates[lca].def === newChain[lca]
        ) {
            lca++
        }
        // External self-transition to the same leaf state exits and re-enters that leaf while
        // keeping its enclosing compound ancestors alive.
        if (lca == activeStates.size && lca == newChain.size && lca > 0) {
            lca--
        }

        val exited = ArrayList<ActiveState<S, E>>(activeStates.size - lca)
        for (i in lca until activeStates.size) {
            exited.add(activeStates[i])
        }

        // 1. Cancel invoked services & after(...) timers of exited states (innermost-first).
        for (i in exited.indices.reversed()) {
            exited[i].servicesOwner.dispose()
        }

        // 2. Run onExit actions of exited states (innermost-first).
        for (i in exited.indices.reversed()) {
            for (exitFn in exited[i].def.onExits) {
                exitFn(oldState)
            }
        }

        // Dispose exited state Owners (innermost-first) to tear down effects/cleanups from onEntry.
        for (i in exited.indices.reversed()) {
            exited[i].stateOwner.dispose()
        }

        // Remove exited states from activeStates.
        while (activeStates.size > lca) {
            activeStates.removeAt(activeStates.lastIndex)
        }

        // 3. Update state signal.
        _state.value = nextState

        // 4. Enter new states (outermost-first): child Owner, onEntry, invoke(...), after(...).
        val toEnter = if (lca < newChain.size) newChain.subList(lca, newChain.size) else emptyList()
        enterStates(toEnter, nextState)
    }

    private fun enterStates(defs: List<StateDef<S, E>>, stateValue: S) {
        for (def in defs) {
            if (isDisposed) return
            val parent = activeStates.lastOrNull()?.stateOwner ?: machineOwner
            val stateOwner =
                runWithOwner(parent) {
                    root { checkNotNull(currentOwner()) { "root { } must have an active owner" } }
                }
            val servicesOwner =
                runWithOwner(stateOwner) {
                    root { checkNotNull(currentOwner()) { "root { } must have an active owner" } }
                }
            val active =
                ActiveState(
                    def = def,
                    stateOwner = stateOwner,
                    servicesOwner = servicesOwner,
                    entryGeneration = ++entryGeneration,
                )
            activeStates.add(active)

            runWithOwner(stateOwner) {
                for (entryFn in def.onEntries) {
                    entryFn(stateValue)
                }
            }

            startInvokes(active, stateValue)
            startTimers(active, stateValue)
        }
    }

    private fun startInvokes(active: ActiveState<S, E>, stateValue: S) {
        if (active.def.invokeRules.isEmpty() || active.servicesOwner.isDisposed) return
        for (rule in active.def.invokeRules) {
            if (active.servicesOwner.isDisposed) return
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Crow + job)
            runWithOwner(active.servicesOwner) {
                onCleanup { job.cancel() }
            }
            rule.launch(stateValue, scope) { callback ->
                deliverAsyncOutcome(active, callback)
            }
        }
    }

    private fun startTimers(active: ActiveState<S, E>, stateValue: S) {
        if (active.def.afterRules.isEmpty() || active.servicesOwner.isDisposed) return
        for (rule in active.def.afterRules) {
            if (active.servicesOwner.isDisposed) return
            scheduleAfterRule(active, rule)
        }
    }

    private fun scheduleAfterRule(active: ActiveState<S, E>, rule: AfterRule<S>) {
        var remainingMs = rule.duration.inWholeMilliseconds.coerceAtLeast(0L)
        var startedAtMs = clock.nowMs()
        var timerHandle: Disposable? = null
        var fired = false

        fun cancelTimer() {
            timerHandle?.dispose()
            timerHandle = null
        }

        fun armTimer() {
            if (fired || active.servicesOwner.isDisposed || isDisposed) return
            cancelTimer()
            startedAtMs = clock.nowMs()
            timerHandle =
                clock.schedule(remainingMs.milliseconds) {
                    timerHandle = null
                    if (fired || active.servicesOwner.isDisposed || isDisposed) return@schedule
                    if (rule.pauseWhenInactive && !active.stateOwner.isActive) {
                        // Owner became inactive before a flush paused the renderEffect; hold until
                        // active.
                        remainingMs = 0L
                        return@schedule
                    }
                    fired = true
                    deliverAsyncOutcome(active) {
                        rule.action(this)
                    }
                }
        }

        runWithOwner(active.servicesOwner) {
            onCleanup { cancelTimer() }
            if (rule.pauseWhenInactive) {
                var wasActive = false
                // renderEffect (not effect) runs even while transitioning into an inactive owner.
                renderEffect({ active.stateOwner.active.value }) { nowActive, _ ->
                    if (fired || active.servicesOwner.isDisposed || isDisposed) return@renderEffect
                    if (nowActive && !wasActive) {
                        wasActive = true
                        armTimer()
                    } else if (!nowActive && wasActive) {
                        wasActive = false
                        cancelTimer()
                        val elapsed = (clock.nowMs() - startedAtMs).coerceAtLeast(0L)
                        remainingMs = (remainingMs - elapsed).coerceAtLeast(0L)
                    }
                }
            } else {
                armTimer()
            }
        }
    }

    /**
     * Resolves the ordered active state chain `[outermost, ..., innermost]` for [stateValue] using
     * zero reflection (`KClass` exact lookup + `isInstance` matching).
     */
    private fun resolveChain(stateValue: S): List<StateDef<S, E>> {
        val exact = exactDefs[stateValue::class]
        val result = ArrayList<StateDef<S, E>>()

        if (exact != null) {
            val explicitChain = exact.ancestorChain()
            val explicitSet = explicitChain.toHashSet()
            // Include any flat supertype state<Parent> blocks registered outside the nested chain.
            for (def in topLevelDefs) {
                if (
                    def !in explicitSet &&
                        def.stateClass != exact.stateClass &&
                        def.stateClass.isInstance(stateValue)
                ) {
                    result.add(def)
                }
            }
            result.addAll(explicitChain)
            return result
        }

        // No exact match registered for stateValue::class; collect deepest matching supertype
        // states.
        val matching = allDefs.filter { it.stateClass.isInstance(stateValue) }
        if (matching.isEmpty()) return emptyList()
        val matchingSet = matching.toHashSet()
        for (def in matching) {
            val hasMatchingChild = def.children.any { it in matchingSet }
            if (!hasMatchingChild) {
                for (ancestor in def.ancestorChain()) {
                    if (ancestor !in result) result.add(ancestor)
                }
            }
        }
        return result
    }

    private companion object {
        const val DEFAULT_SAVED_KEY = "crow.state.StateMachine"

        fun <S : Any, E : Any> appendMermaidDefs(
            out: StringBuilder,
            defs: List<StateDef<S, E>>,
            indent: String,
        ) {
            for (def in defs) {
                if (def.children.isNotEmpty()) {
                    out.appendLine("${indent}state ${def.name} {")
                    appendMermaidDefs(out, def.children, "$indent    ")
                    out.appendLine("$indent}")
                }
                for (rule in def.transitions) {
                    val guardSuffix = if (rule.guardLabel != null) " [${rule.guardLabel}]" else ""
                    if (rule.targetName != null) {
                        out.appendLine(
                            "$indent${def.name} --> ${rule.targetName} : ${rule.eventName}$guardSuffix"
                        )
                    } else {
                        out.appendLine("$indent${def.name} : on ${rule.eventName}$guardSuffix")
                    }
                }
                for (after in def.afterRules) {
                    val afterText = after.label ?: "after ${after.duration}"
                    if (after.targetName != null) {
                        out.appendLine("$indent${def.name} --> ${after.targetName} : $afterText")
                    } else {
                        out.appendLine("$indent${def.name} : $afterText")
                    }
                }
                for (inv in def.invokeRules) {
                    out.appendLine("$indent${def.name} : invoke ${inv.id}")
                    if (inv.doneTargetName != null) {
                        out.appendLine(
                            "$indent${def.name} --> ${inv.doneTargetName} : onDone(${inv.id})"
                        )
                    }
                    if (inv.errorTargetName != null) {
                        out.appendLine(
                            "$indent${def.name} --> ${inv.errorTargetName} : onError(${inv.id})"
                        )
                    }
                }
            }
        }
    }
}

/**
 * Builds and starts a reactive, [Owner]-scoped [StateMachine].
 *
 * When [saver] is provided and a `LocalSavedState` registry is active, the machine automatically
 * restores its previous state across process death (falling back to [initial] if absent or invalid)
 * and registers its live state under [savedKey].
 */
public fun <S : Any, E : Any> stateMachine(
    initial: S,
    saver: Saver<S>? = null,
    savedKey: String? = null,
    clock: MachineClock = SystemMachineClock,
    build: StateMachineBuilder<S, E>.() -> Unit,
): StateMachine<S, E> {
    val builder = StateMachineBuilder<S, E>().apply(build)
    return StateMachine(
        initial = initial,
        topLevelDefs = builder.topLevelDefs.toList(),
        allDefs = builder.allDefs.toList(),
        clock = clock,
        saver = saver,
        savedKey = savedKey,
    )
}
