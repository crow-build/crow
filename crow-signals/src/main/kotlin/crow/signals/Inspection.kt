@file:OptIn(SignalInspection::class)

package crow.signals

import kotlin.jvm.JvmField
import kotlin.time.TimeSource

/**
 * Marks APIs for tests and devtools that look inside the reactive graph. They're stable in what
 * they report but cost a walk per call, so they're kept out of app code by an explicit opt-in.
 */
@RequiresOptIn(
    message = "Inspects the reactive graph: for tests and devtools, not app logic.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
public annotation class SignalInspection

/**
 * Cold-path observation hook for reactive graph devtools, live inspectors, and `.crow-trace`
 * recorders (`TOOLING.md §3.2`).
 *
 * Hooks are invoked ONLY on cold paths (node creation, disposal, signal writes after equality
 * cut-off, `LocalGraph.markDirty`, and flush boundaries) — **never** inside `Signal.value` or
 * primitive signal read hot paths. When no inspector is installed (default and release builds),
 * every check compiles to a single `null` field check with zero boxing and zero allocations.
 */
@SignalInspection
public interface SignalInspector {
    /** Called when an [Owner] (scope, derived, reaction, resource, or local graph) is created. */
    public fun onOwnerCreated(owner: Owner, parent: Owner?) {}

    /** Called when an [Owner] is disposed. */
    public fun onOwnerDisposed(owner: Owner) {}

    /** Called when a signal (boxed or primitive) is created under [owner]. */
    public fun onSignalCreated(signal: Read<*>, owner: Owner?) {}

    /** Called when a signal's value actually changes (after equality cut-off). */
    public fun onSignalWrite(signal: Read<*>, oldValue: Any?, newValue: Any?) {}

    /** Called when a compiled `LocalGraph` marks one or more local slots dirty. */
    public fun onLocalGraphDirty(graph: Owner, mask: Long) {}

    /** Called when [flush] begins draining queued work. */
    public fun onFlushStart() {}

    /**
     * Called when [flush] finishes draining queued work with total [rounds] and [durationNanos].
     */
    public fun onFlushEnd(rounds: Int, durationNanos: Long) {}
}

@JvmField internal var activeSignalInspector: SignalInspector? = null

/** The currently installed cold-path [SignalInspector], or `null` when inspection is disabled. */
@SignalInspection
public val currentSignalInspector: SignalInspector?
    get() = activeSignalInspector

/** Installs [inspector] as the active cold-path reactive graph hook. */
@SignalInspection
public fun installSignalInspector(inspector: SignalInspector) {
    activeSignalInspector = inspector
}

/** Uninstalls the active [SignalInspector], restoring zero-overhead default execution. */
@SignalInspection
public fun uninstallSignalInspector() {
    activeSignalInspector = null
}

/**
 * How many computations (effects, deriveds, UI bindings) read [read] right now. A leak test asserts
 * 0 after mounting and disposing a screen many times: anything left is a binding that outlived its
 * scope. A [Read] that isn't a graph node (a plain lambda wrapper) has none.
 */
@SignalInspection
public fun subscriberCount(read: Read<*>): Int = (read as? Source)?.let(::subscriberCount) ?: 0

/** Returns the parent [Owner] of [owner], or `null` for a root or disposed owner. */
@SignalInspection public fun parentOwnerOf(owner: Owner): Owner? = owner.parent

/** Returns the reactive sources currently depended on by [owner] (empty for non-computations). */
@SignalInspection
public fun dependenciesOf(owner: Owner): List<Read<*>> {
    val comp = owner as? Computation ?: return emptyList()
    var link = comp.depsHead ?: return emptyList()
    val out = ArrayList<Read<*>>(4)
    while (true) {
        (link.dep as? Read<*>)?.let { out.add(it) }
        link = link.nextDep ?: break
    }
    return out
}

/** Returns the current change version of [read], or `0` if [read] is not a graph source. */
@SignalInspection public fun versionOf(read: Read<*>): Int = (read as? Source)?.version ?: 0

/** Returns a stable diagnostic kind name for a reactive graph node or owner. */
@SignalInspection
public fun nodeKindOf(node: Any): String =
    when (node) {
        is IntSignalNode -> "IntSignal"
        is LongSignalNode -> "LongSignal"
        is FloatSignalNode -> "FloatSignal"
        is DoubleSignalNode -> "DoubleSignal"
        is BooleanSignalNode -> "BooleanSignal"
        is SignalNode<*> -> "Signal"
        is DerivedNode<*> -> "Derived"
        is ResourceNode<*, *> -> "Resource"
        is TrackingReaction -> "Reaction"
        is EffectNode<*> -> if (node.flags and RENDER != 0) "RenderEffect" else "Effect"
        is BindingNode<*> -> "Binding"
        is IntBindingNode -> "IntBinding"
        is LoadingBoundary -> "LoadingBoundary"
        is LocalGraph -> "LocalGraph"
        else -> "Scope"
    }

// --- Internal cold-path dispatch helpers (single null check; zero boxing / allocation when null)
// ---

internal fun inspectOwnerCreated(owner: Owner, parent: Owner?) {
    activeSignalInspector?.onOwnerCreated(owner, parent)
}

internal fun inspectOwnerDisposed(owner: Owner) {
    activeSignalInspector?.onOwnerDisposed(owner)
}

internal fun inspectSignalCreated(signal: Read<*>) {
    activeSignalInspector?.onSignalCreated(signal, Runtime.owner)
}

internal inline fun inspectSignalWrite(
    signal: Read<*>,
    oldValue: () -> Any?,
    newValue: () -> Any?,
) {
    val insp = activeSignalInspector ?: return
    insp.onSignalWrite(signal, oldValue(), newValue())
}

internal fun inspectLocalGraphDirty(graph: Owner, mask: Long) {
    activeSignalInspector?.onLocalGraphDirty(graph, mask)
}

internal fun inspectFlushStart(): TimeSource.Monotonic.ValueTimeMark? {
    val insp = activeSignalInspector ?: return null
    insp.onFlushStart()
    return TimeSource.Monotonic.markNow()
}

internal fun inspectFlushEnd(mark: TimeSource.Monotonic.ValueTimeMark?, rounds: Int) {
    if (mark == null) return
    activeSignalInspector?.onFlushEnd(rounds, mark.elapsedNow().inWholeNanoseconds)
}
