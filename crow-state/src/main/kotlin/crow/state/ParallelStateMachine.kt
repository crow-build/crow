package crow.state

import crow.runtime.Saver
import crow.runtime.savedKey
import crow.signals.Disposable
import crow.signals.Owner
import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.derived
import crow.signals.detachedRoot
import crow.signals.onCleanup
import crow.signals.root
import crow.signals.runWithOwner

/** Strongly-typed handle identifying one orthogonal region inside a [ParallelStateMachine]. */
public class RegionKey<S : Any>(
    /** Unique name of this region within its enclosing [ParallelStateMachine]. */
    public val name: String
) {
    override fun toString(): String = "RegionKey($name)"
}

/**
 * Reader scope passed to [ParallelStateMachine.project] to derive combined reactive views across
 * multiple regions.
 */
public class RegionReader internal constructor(private val machine: ParallelStateMachine<*>) {
    /** Reads the current state of [key] (tracked). */
    public operator fun <S : Any> get(key: RegionKey<S>): S = machine.stateOf(key).value
}

/** DSL builder for [parallelStateMachine] / [parallel]. */
@StateMachineDsl
public class ParallelStateMachineBuilder<E : Any>
internal constructor(
    private val machineOwner: Owner,
    private val clock: MachineClock,
    private val keyPrefix: String,
) {
    internal val regions = LinkedHashMap<String, StateMachine<*, E>>()

    /**
     * Registers an orthogonal region named [name] with its own state type [S] and returns a typed
     * [RegionKey] for reading its reactive projection.
     */
    public fun <S : Any> region(
        name: String,
        initial: S,
        saver: Saver<S>? = null,
        build: StateMachineBuilder<S, E>.() -> Unit,
    ): RegionKey<S> = region(RegionKey(name), initial, saver, build)

    /** Registers an orthogonal region identified by a pre-created [key]. */
    public fun <S : Any> region(
        key: RegionKey<S>,
        initial: S,
        saver: Saver<S>? = null,
        build: StateMachineBuilder<S, E>.() -> Unit,
    ): RegionKey<S> {
        require(key.name !in regions) { "Duplicate parallel region '${key.name}'" }
        val childMachine =
            runWithOwner(machineOwner) {
                savedKey("$keyPrefix/${key.name}") {
                    stateMachine(
                        initial = initial,
                        saver = saver,
                        savedKey = key.name,
                        clock = clock,
                        build = build,
                    )
                }
            }
        regions[key.name] = childMachine
        return key
    }
}

/**
 * Orthogonal parallel statechart composed of multiple independent [StateMachine] regions that share
 * a single [Owner] lifetime and receive combined [send] dispatches synchronously.
 *
 * Each region keeps its own typed reactive state projection via [stateOf], and combined projections
 * ([project], [states]) compute lazily and glitch-free through Crow's signal graph.
 */
public class ParallelStateMachine<E : Any>
internal constructor(
    public val name: String,
    private val parentOwner: Owner?,
    private val machineOwner: Owner,
    private val regions: LinkedHashMap<String, StateMachine<*, E>>,
) : Disposable {
    private var disposed = false

    init {
        parentOwner?.let { p ->
            runWithOwner(p) {
                onCleanup { dispose() }
            }
        }
    }

    /** Registered region names in declaration order. */
    public val regionNames: List<String> = regions.keys.toList()

    /** `true` once [dispose] has run (or the enclosing [Owner] was disposed). */
    public val isDisposed: Boolean
        get() = disposed || machineOwner.isDisposed

    /**
     * Reactive map projection (`regionName -> currentState`) updated whenever any region changes.
     *
     * Lazy so callers who only observe individual regions via [stateOf] pay zero overhead.
     */
    public val states: Read<Map<String, Any>> =
        derived(lazy = true) {
            val out = LinkedHashMap<String, Any>(regions.size)
            for ((regionName, machine) in regions) {
                out[regionName] = machine.state
            }
            out
        }

    /** Returns the underlying [StateMachine] for [key]. */
    @Suppress("UNCHECKED_CAST") // RegionKey<S> was returned when registering StateMachine<S, E>.
    public fun <S : Any> machine(key: RegionKey<S>): StateMachine<S, E> =
        regions[key.name] as? StateMachine<S, E>
            ?: throw IllegalArgumentException("No parallel region named '${key.name}' in '$name'")

    /** Returns the fine-grained reactive [Read] for the region identified by [key]. */
    public fun <S : Any> stateOf(key: RegionKey<S>): Read<S> = machine(key).stateSignal

    /** Creates a lazy reactive [Pair] projection combining regions [a] and [b]. */
    public fun <A : Any, B : Any> project(
        a: RegionKey<A>,
        b: RegionKey<B>,
    ): Read<Pair<A, B>> =
        derived(lazy = true) {
            stateOf(a).value to stateOf(b).value
        }

    /** Creates a lazy reactive [Triple] projection combining regions [a], [b], and [c]. */
    public fun <A : Any, B : Any, C : Any> project(
        a: RegionKey<A>,
        b: RegionKey<B>,
        c: RegionKey<C>,
    ): Read<Triple<A, B, C>> =
        derived(lazy = true) {
            Triple(stateOf(a).value, stateOf(b).value, stateOf(c).value)
        }

    /** Creates a lazy reactive projection combining arbitrary regions via [combine]. */
    public fun <R> project(combine: RegionReader.() -> R): Read<R> {
        val reader = RegionReader(this)
        return derived(lazy = true) { reader.combine() }
    }

    /**
     * Dispatches [event] synchronously to every region in declaration order within a single
     * reactive batch. Returns `true` if at least one region handled [event].
     */
    public fun send(event: E): Boolean {
        if (isDisposed) return false
        var anyHandled = false
        for (machine in regions.values) {
            if (isDisposed) break
            if (machine.send(event)) {
                anyHandled = true
            }
        }
        return anyHandled
    }

    /**
     * Exports a valid Mermaid `stateDiagram-v2` parallel composite state diagram separated by `--`
     * orthogonal dividers.
     */
    public fun toMermaid(): String = buildString {
        appendLine("stateDiagram-v2")
        appendLine("    state $name {")
        var first = true
        for ((regionName, machine) in regions) {
            if (!first) {
                appendLine("        --")
            }
            first = false
            appendLine("        state $regionName {")
            machine.appendMermaidBody(this, indent = "            ")
            appendLine("        }")
        }
        append("    }")
    }

    /** Disposes every region and tears down the shared [Owner]. Idempotent. */
    override fun dispose() {
        if (disposed) return
        disposed = true
        for (machine in regions.values.toList().asReversed()) {
            machine.dispose()
        }
        machineOwner.dispose()
    }
}

/**
 * Builds and starts a [ParallelStateMachine] with orthogonal [ParallelStateMachineBuilder.region]
 * sub-machines sharing a single [Owner] lifetime.
 */
public fun <E : Any> parallelStateMachine(
    name: String = "Parallel",
    clock: MachineClock = SystemMachineClock,
    savedKey: String? = null,
    build: ParallelStateMachineBuilder<E>.() -> Unit,
): ParallelStateMachine<E> {
    val parentOwner = currentOwner()
    val machineOwner =
        if (parentOwner != null) {
            runWithOwner(parentOwner) {
                root { checkNotNull(currentOwner()) { "root { } must have an active owner" } }
            }
        } else {
            detachedRoot {
                checkNotNull(currentOwner()) { "detachedRoot { } must have an active owner" }
            }
        }
    val builder =
        ParallelStateMachineBuilder<E>(
                machineOwner = machineOwner,
                clock = clock,
                keyPrefix = savedKey ?: name,
            )
            .apply(build)
    return ParallelStateMachine(
        name = name,
        parentOwner = parentOwner,
        machineOwner = machineOwner,
        regions = builder.regions,
    )
}

/** Concise alias for [parallelStateMachine] matching the `parallel { region(...) }` DSL form. */
public fun <E : Any> parallel(
    name: String = "Parallel",
    clock: MachineClock = SystemMachineClock,
    savedKey: String? = null,
    build: ParallelStateMachineBuilder<E>.() -> Unit,
): ParallelStateMachine<E> =
    parallelStateMachine(
        name = name,
        clock = clock,
        savedKey = savedKey,
        build = build,
    )
