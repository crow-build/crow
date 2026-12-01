package crow.signals

import kotlin.jvm.JvmField

/**
 * Which update lane a signal belongs to (RFC §5.4).
 *
 * [Default] signals take part in transitions: when a write makes a resource that is already showing
 * a value load again, the write is *held* together with the resource, and everything on screen that
 * depends on them keeps showing the committed (previous, consistent) view until the new data lands.
 * [Immediate] signals are never held: state owned by direct manipulation (text being typed, scroll
 * and drag positions, toggles' visual state) is on screen at once, even while data downstream of it
 * is in flight.
 */
public enum class Lane {
    /** Participates in held transitions (the default for app state). */
    Default,

    /**
     * Never held by transitions; updates show immediately (direct manipulation, motion, UI chrome).
     */
    Immediate,
}

/**
 * Reads [block] in the *committed view*: what is on screen while a transition is held (held values
 * at their state before the transition). Outside a transition it is the same as reading normally.
 */
public fun <T> committed(block: () -> T): T = inView(View.Committed, block)

/**
 * Reads [block] in the *latest view*: new writes, and resources at their latest settled value. The
 * default.
 */
public fun <T> latest(block: () -> T): T = inView(View.Latest, block)

/**
 * Runs an input handler in the view the user saw (RFC §5.4): reads see the committed view (what was
 * on screen when the user acted), except signals the handler itself wrote, which read back as
 * written. Its writes apply to the latest values as usual. Tapping "Archive all" on a held inbox
 * archives the inbox the user was looking at, not data that hasn't been shown yet.
 *
 * Hosts wrap input dispatch in this; outside a held transition it is just [block].
 */
public fun <T> handlerView(block: () -> T): T {
    if (Runtime.transition == null) return block()
    val prevWrites = Runtime.handlerWrites
    Runtime.handlerWrites = HashSet()
    try {
        return inView(View.Committed, block)
    } finally {
        Runtime.handlerWrites = prevWrites
    }
}

/**
 * `true` while a transition is currently held (some write is waiting for async data before it is
 * shown). Tracked on [Lane.Immediate] (never held by the transition it reports), so reading it in
 * UI, a derived, or an effect updates automatically when a transition starts or commits.
 */
public val isTransitionPending: Boolean
    get() {
        Runtime.transitionPending.value
        return Runtime.transition != null
    }

internal enum class View {
    Latest,
    Committed,

    /** Real data only: no optimistic overlays, no staged writes of the running action ([until]). */
    Authoritative,
}

internal inline fun <T> inView(view: View, block: () -> T): T {
    val prev = Runtime.view
    Runtime.view = view
    try {
        return block()
    } finally {
        Runtime.view = prev
    }
}

/**
 * A held transition (RFC §5.4). There is at most one: overlapping async updates join it, and it
 * commits when nothing in it is pending any more (Solid 2.0's entanglement).
 *
 * The committed view is kept copy-on-write: [committed] holds the first old value of every node
 * that changed since the transition started (or in the batch that started it). Nodes not in it are
 * unchanged, so their current value is the committed one.
 */
internal class Transition {
    /** Node → its value when the transition started. */
    @JvmField val committed = HashMap<Any, Any?>()

    /**
     * Sources whose new values wait for the transition: its pending resources and the writes that
     * caused them.
     */
    @JvmField val held = HashSet<Any>()

    /** Resources still loading for this transition. */
    @JvmField val pending = HashSet<ResourceNode<*, *>>()

    /**
     * Reactions that depend on held sources: they keep their committed output and run at commit.
     */
    @JvmField val deferred = LinkedHashSet<ReactionNode>()

    /**
     * Derived node → whether it (transitively) depends on a held source. Cleared every flush round.
     */
    @JvmField val heldMemo = HashMap<Any, Boolean>()

    fun record(node: Any, old: Any?) {
        if (!committed.containsKey(node)) committed[node] = old
    }
}

/**
 * Records [node]'s value before a change: in the batch log (writes since the last flush, which
 * become held if they start a transition) and, while a transition is held, in its committed view.
 */
internal fun recordOld(node: Any, old: Any?) {
    Runtime.batchNodes.add(node)
    Runtime.batchOld.add(old)
    Runtime.transition?.record(node, old)
}

/** The committed value of [node] if a transition holds a different one, else [NoValue]. */
internal fun committedValueOf(node: Any): Any? {
    val t = Runtime.transition ?: return NoValue
    val map = t.committed
    return if (map.containsKey(node)) map[node] else NoValue
}

internal object NoValue

/** Clears the batch log at the end of a flush. */
internal fun endBatch() {
    Runtime.batchNodes.clear()
    Runtime.batchOld.clear()
}

/**
 * [resource], which already shows a value, started loading again: hold it, together with the
 * default-lane writes of this batch, in the (possibly new) transition.
 */
internal fun beginHold(resource: ResourceNode<*, *>) {
    val t =
        Runtime.transition
            ?: Transition().also {
                Runtime.transition = it
                Runtime.transitionPending.value = true
            }
    val nodes = Runtime.batchNodes
    val old = Runtime.batchOld
    for (i in nodes.indices) {
        val node = nodes[i]
        t.record(node, old[i])
        if (node is StagedSignal && !node.immediate) t.held.add(node)
    }
    t.held.add(resource)
    t.pending.add(resource)
    t.heldMemo.clear()
}

/** [resource] finished (settled, failed, or was disposed): it no longer holds the transition. */
internal fun endHold(resource: ResourceNode<*, *>) {
    val t = Runtime.transition ?: return
    if (t.pending.remove(resource))
        Runtime.requestFlush() // the flush commits once nothing is pending
}

/**
 * Commits the transition if nothing in it is pending: the committed view becomes the latest one,
 * and every deferred reaction runs. Called by the flush at a quiet point, so a resource that lands
 * and immediately starts another one keeps the transition open (no intermediate frame).
 */
internal fun commitIfSettled(): Boolean {
    val t = Runtime.transition ?: return false
    if (t.pending.isNotEmpty()) return false
    Runtime.transition = null
    Runtime.transitionPending.value = false
    for (r in t.deferred) {
        if (r.flags and DISPOSED != 0) continue
        if (r.flags and RAN_COMMITTED != 0) {
            // Its output came from the committed view: run it again in the (now equal) latest view.
            r.flags = r.flags and RAN_COMMITTED.inv()
            r.invalidateDeps()
        }
        r.flags = r.flags or STALE
        r.enqueue()
    }
    return true
}

/**
 * Whether [reaction] depends on something the transition holds (so it must not show new values
 * yet).
 */
internal fun isHeld(reaction: Computation): Boolean {
    val t = Runtime.transition ?: return false
    var link = reaction.depsHead
    while (link != null) {
        if (t.isHeldSource(link.dep)) return true
        link = link.nextDep
    }
    return false
}

private fun Transition.isHeldSource(source: Source): Boolean {
    if (source in held) return true
    if (source !is DerivedNode<*>) return false
    heldMemo[source]?.let {
        return it
    }
    heldMemo[source] = false // cycles can't happen in a valid graph; this also guards against them
    var result = false
    var link = source.depsHead
    while (link != null) {
        if (isHeldSource(link.dep)) {
            result = true
            break
        }
        link = link.nextDep
    }
    heldMemo[source] = result
    return result
}
