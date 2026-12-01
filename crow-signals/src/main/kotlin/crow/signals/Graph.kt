package crow.signals

import kotlin.jvm.JvmField

// The dependency graph.
//
// Algorithm: push-pull with version stamps.
// - Push: a signal write bumps the signal's version and marks every transitive subscriber
//   STALE ("maybe out of date"). Marking stops at nodes that are already STALE, which is valid
//   because of the invariant: if a node is STALE, all of its subscribers are STALE too.
//   Effects reached by marking are queued for the next flush.
// - Pull: reading a node refreshes it first. A STALE node walks its dependencies in the order
//   they were read, refreshing each one and comparing its version with the version recorded on
//   the edge. The first mismatch triggers a recompute; if none mismatch, the node is clean
//   without recomputing. Recomputing only bumps the node's version when the value actually
//   changed (equality cut-off), so unchanged results stop propagation.
// This is glitch-free (no computation ever sees a mix of old and new values) and minimal
// (each derived recomputes at most once per change, diamonds included).
//
// Derived values that are not kept alive by an owner (lazy, or created with no owner) only link
// into their sources' subscriber lists while something subscribes to them. While unsubscribed
// they revalidate on read through the global version and edge versions, so a derived value that
// nobody observes never leaks through its sources.

internal const val STALE = 1
internal const val RUNNING = 1 shl 1
internal const val DISPOSED = 1 shl 2
internal const val QUEUED = 1 shl 3
internal const val HAS_VALUE = 1 shl 4
internal const val SUBSCRIBED = 1 shl 5

/** [Owner.dispose] has run (kept apart from [DISPOSED], which computations set in onDispose). */
internal const val OWNER_DISPOSED = 1 shl 6

/** A [ReactionNode] that runs in the render phase. */
internal const val RENDER = 1 shl 7

/** A [ReactionNode] whose body is due in the current flush. */
internal const val BODY_PENDING = 1 shl 8

/**
 * The owner is inactive: itself ([INACTIVE_SELF]) or through an ancestor. Effect bodies and
 * onSettled wait.
 */
internal const val INACTIVE = 1 shl 9

/** The owner was made inactive itself (not just through an ancestor); deferred work parks here. */
internal const val INACTIVE_SELF = 1 shl 10

/** The computation read a value that isn't ready during its last run (see [NotReady]). */
internal const val NOT_READY = 1 shl 11

/** A not-ready reaction counted by its [LoadingBoundary]. */
internal const val BLOCKED = 1 shl 12

/** A reaction whose current output was computed in the committed view (created while held). */
internal const val RAN_COMMITTED = 1 shl 13

/** An edge from a source (dependency) to a computation (subscriber). */
internal class Link(
    @JvmField val dep: Source,
    @JvmField val sub: Computation,
    @JvmField var version: Int,
) {
    @JvmField var prevDep: Link? = null
    @JvmField var nextDep: Link? = null
    @JvmField var prevSub: Link? = null
    @JvmField var nextSub: Link? = null
}

/** Something a computation can depend on: a signal or a derived value. */
internal interface Source {
    var subsHead: Link?
    var subsTail: Link?

    /** Bumped every time the value changes. */
    val version: Int

    /**
     * Brings the value up to date (recomputing or restarting if a dependency changed). No-op for
     * signals.
     */
    fun bringUpToDate()

    fun onFirstSubscriber()

    fun onLastSubscriberRemoved()
}

/** A node that tracks dependencies while it runs: a derived value or an effect. */
internal abstract class Computation(parent: Owner?) : Owner(parent) {
    @JvmField var depsHead: Link? = null

    /** While running: the last dependency confirmed in this run (the tracking cursor). */
    @JvmField var depsTail: Link? = null

    /** Creation order; effects run in this order within a flush phase. */
    @JvmField val id: Long = Runtime.nextId++

    /** Whether this computation's edges are linked into its sources' subscriber lists. */
    abstract val subscribesToDeps: Boolean

    /** Called the first time this node is marked STALE since it was last clean. */
    abstract fun onStale()

    /** Refreshes dependencies in read order and reports whether any of them changed. */
    fun depsChanged(): Boolean {
        var link = depsHead
        while (link != null) {
            val dep = link.dep
            dep.bringUpToDate()
            if (dep.version != link.version) return true
            link = link.nextDep
        }
        return false
    }

    /** Drops every dependency after the tracking cursor (the ones not read in the latest run). */
    fun removeDepsAfterCursor() {
        val tail = depsTail
        var link: Link?
        if (tail == null) {
            link = depsHead
            depsHead = null
        } else {
            link = tail.nextDep
            tail.nextDep = null
        }
        val subscribed = subscribesToDeps
        while (link != null) {
            val next = link.nextDep
            if (subscribed) unsubscribe(link)
            link.prevDep = null
            link.nextDep = null
            link = next
        }
    }

    /** Makes the next [depsChanged] report a change, forcing a re-run. */
    fun invalidateDeps() {
        var link = depsHead
        while (link != null) {
            link.version = -1
            link = link.nextDep
        }
    }

    fun unlinkAllDeps() {
        depsTail = null
        removeDepsAfterCursor()
    }

    fun subscribeAllDeps() {
        var link = depsHead
        while (link != null) {
            subscribe(link)
            link = link.nextDep
        }
    }

    fun unsubscribeAllDeps() {
        var link = depsHead
        while (link != null) {
            unsubscribe(link)
            link = link.nextDep
        }
    }
}

/** Records that the running computation read [source]. Call after refreshing the source. */
internal fun trackRead(source: Source) {
    val sub = Runtime.observer ?: return
    val prev = sub.depsTail
    val next = if (prev == null) sub.depsHead else prev.nextDep
    if (next != null && next.dep === source) {
        // Same dependency in the same position as last run: reuse the edge.
        next.version = source.version
        sub.depsTail = next
        return
    }
    if (prev != null && prev.dep === source) {
        // Read twice in a row.
        prev.version = source.version
        return
    }
    val link = Link(source, sub, source.version)
    link.prevDep = prev
    link.nextDep = next
    if (prev == null) sub.depsHead = link else prev.nextDep = link
    if (next != null) next.prevDep = link
    sub.depsTail = link
    if (sub.subscribesToDeps) subscribe(link)
}

internal fun subscribe(link: Link) {
    val dep = link.dep
    val tail = dep.subsTail
    link.prevSub = tail
    link.nextSub = null
    if (tail == null) {
        dep.subsHead = link
        dep.subsTail = link
        dep.onFirstSubscriber()
    } else {
        tail.nextSub = link
        dep.subsTail = link
    }
}

internal fun unsubscribe(link: Link) {
    val dep = link.dep
    val p = link.prevSub
    val n = link.nextSub
    if (p == null) dep.subsHead = n else p.nextSub = n
    if (n == null) dep.subsTail = p else n.prevSub = p
    link.prevSub = null
    link.nextSub = null
    if (dep.subsHead == null) dep.onLastSubscriberRemoved()
}

internal fun notifySubscribers(source: Source) {
    var link = source.subsHead
    while (link != null) {
        val sub = link.sub
        if (sub.flags and STALE == 0) {
            sub.flags = sub.flags or STALE
            sub.onStale()
        }
        link = link.nextSub
    }
}

/** Number of computations currently subscribed to [source]. For tests and devtools. */
internal fun subscriberCount(source: Source): Int {
    var count = 0
    var link = source.subsHead
    while (link != null) {
        count++
        link = link.nextSub
    }
    return count
}
