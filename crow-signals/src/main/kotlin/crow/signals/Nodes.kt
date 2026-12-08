package crow.signals

/**
 * Internal contract shared by [SignalNode] and primitive signal nodes for action staging and
 * transition holding.
 */
internal interface StagedSignal : Source {
    val immediate: Boolean

    fun writeCommitted(value: Any?)
}

internal class SignalNode<T>(
    initial: T,
    private val equality: Equality<T>,
    private val ownedWrite: Boolean,
    /** [Lane.Immediate]: never held by a transition. */
    override val immediate: Boolean = false,
    /** Mirrors state outside the graph ([externalSignal]): writes are never staged by an action. */
    private val external: Boolean = false,
) : StagedSignal, Signal<T>, Prop<T> {
    override var subsHead: Link? = null
    override var subsTail: Link? = null
    override var version: Int = 0
        private set

    private var current: T = initial

    init {
        inspectSignalCreated(this)
    }

    override var value: T
        get() {
            trackRead(this)
            return read()
        }
        set(value) = write(value)

    override fun peek(): T = read()

    @Suppress("UNCHECKED_CAST")
    private fun read(): T {
        val tx = Runtime.currentAction
        if (tx != null && Runtime.view !== View.Authoritative) {
            // Inside an action: it reads its own staged writes.
            val staged = tx.stagedValue(this)
            if (staged !== NoValue) return staged as T
        }
        return if (Runtime.view === View.Committed) committed() else current
    }

    @Suppress("UNCHECKED_CAST")
    private fun committed(): T {
        if (Runtime.handlerWrites?.contains(this) == true) return current // the handler's own write
        val c = committedValueOf(this)
        return if (c === NoValue) current else c as T
    }

    override fun set(value: T) = write(value)

    /** Reads [value], so [propOf] can pass this signal to a reference prop as is. */
    override fun get(): T = value

    override fun update(transform: (T) -> T) = write(transform(peekLatest()))

    /**
     * The latest value, including the running action's staged write (what read-modify-writes build
     * on).
     */
    @Suppress("UNCHECKED_CAST")
    private fun peekLatest(): T {
        val tx = Runtime.currentAction ?: return current
        val staged = tx.stagedValue(this)
        return if (staged === NoValue) current else staged as T
    }

    private fun write(newValue: T) {
        val tx = Runtime.currentAction
        if (tx != null && !external) {
            // Inside an action: staged until the action commits (RFC §5.9).
            tx.staged[this] = newValue
            return
        }
        writeCommitted(newValue)
    }

    /** Applies a write to the graph (a direct write, or an action's staged write at commit). */
    @Suppress("UNCHECKED_CAST")
    override fun writeCommitted(value: Any?) {
        val newValue = value as T
        checkWriteAllowed(ownedWrite)
        Runtime.handlerWrites?.add(this)
        if (equality.areEqual(current, newValue)) return
        val prev = current
        recordOld(this, prev)
        current = newValue
        version++
        Runtime.globalVersion++
        inspectSignalWrite(this, { prev }, { newValue })
        notifySubscribers(this)
        Runtime.requestFlush()
    }

    override fun bringUpToDate() {}

    override fun onFirstSubscriber() {}

    override fun onLastSubscriberRemoved() {}

    override fun toString(): String = "Signal($current)"
}

internal class DerivedNode<T>(
    parent: Owner?,
    private val compute: () -> T,
    private val equality: Equality<T>,
    /**
     * Owned, non-lazy derived values stay subscribed to their sources for their owner's lifetime.
     */
    private val keepAlive: Boolean,
) : Computation(parent), Source, Derived<T>, Prop<T> {
    override var subsHead: Link? = null
    override var subsTail: Link? = null
    override var version: Int = 0
        private set

    private var cached: Any? = null
    private var error: Throwable? = null

    /** For unsubscribed nodes: the global version at which this node was last known to be fresh. */
    private var validAt: Int = -1

    init {
        if (keepAlive) flags = flags or SUBSCRIBED
    }

    override val subscribesToDeps: Boolean
        get() = flags and SUBSCRIBED != 0

    /** Reads [value], so [propOf] can pass this derived value to a reference prop as is. */
    override fun get(): T = value

    override val value: T
        get() {
            if (Runtime.view === View.Committed && Runtime.transition != null) {
                trackRead(this)
                return committedValue()
            }
            if (readsStagedWrites()) {
                trackRead(this)
                return computeUncached()
            }
            bringUpToDate()
            trackRead(this)
            return current()
        }

    override fun peek(): T {
        if (Runtime.view === View.Committed && Runtime.transition != null) return committedValue()
        if (readsStagedWrites()) return computeUncached()
        bringUpToDate()
        return current()
    }

    /**
     * The value in the committed view, never recomputing the cache: the recorded old value if it
     * changed during the transition; else the cached value (a recompute would have recorded the old
     * one, so even a stale cache is the committed value); else computed now, uncached.
     */
    @Suppress("UNCHECKED_CAST")
    private fun committedValue(): T {
        val c = committedValueOf(this)
        if (c !== NoValue) return c as T
        if (flags and HAS_VALUE != 0) return current()
        return computeUncached()
    }

    /**
     * Inside an action with staged writes, the cache (the graph's view) is not what the action
     * sees.
     */
    private fun readsStagedWrites(): Boolean {
        val tx = Runtime.currentAction ?: return false
        return tx.hasStagedWrites && Runtime.view !== View.Authoritative
    }

    private fun computeUncached(): T {
        val prevObserver = Runtime.observer
        Runtime.observer = null
        try {
            return compute()
        } finally {
            Runtime.observer = prevObserver
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun current(): T {
        error?.let { if (it === NotReady) notReady(this) else throw it }
        return cached as T
    }

    override fun bringUpToDate() {
        val f = flags
        if (f and DISPOSED != 0) {
            check(f and HAS_VALUE != 0) { "Derived value was disposed before it was ever computed" }
            return
        }
        if (f and RUNNING != 0) throw ReactiveCycleException("Derived value depends on itself")
        if (f and HAS_VALUE == 0) {
            recompute()
            return
        }
        if (f and SUBSCRIBED != 0) {
            if (f and STALE == 0) return
        } else if (validAt == Runtime.globalVersion) {
            return
        }
        flags = flags or RUNNING
        val changed =
            try {
                depsChanged()
            } finally {
                flags = flags and RUNNING.inv()
            }
        if (changed) {
            recompute()
        } else {
            flags = flags and STALE.inv()
            validAt = Runtime.globalVersion
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun recompute() {
        disposeChildrenAndCleanups()
        val prevObserver = Runtime.observer
        val prevOwner = Runtime.owner
        Runtime.observer = this
        Runtime.owner = this
        depsTail = null
        flags = (flags or RUNNING) and NOT_READY.inv()
        var newValue: Any? = null
        var newError: Throwable? = null
        try {
            newValue = compute()
        } catch (t: Throwable) {
            newError = t
        } finally {
            Runtime.observer = prevObserver
            Runtime.owner = prevOwner
            flags = flags and RUNNING.inv()
            removeDepsAfterCursor()
        }
        // Not ready is authoritative: whatever the computation returned (it may have caught
        // NotReady), it waits.
        if (flags and NOT_READY != 0) newError = NotReady
        val hadValue = flags and HAS_VALUE != 0
        flags = (flags or HAS_VALUE) and STALE.inv()
        validAt = Runtime.globalVersion
        if (newError != null) {
            if (error !== newError) {
                if (hadValue && error == null) recordOld(this, cached)
                error = newError
                cached = null
                version++
            }
        } else {
            val changed =
                !hadValue || error != null || !equality.areEqual(cached as T, newValue as T)
            if (changed) {
                if (hadValue && error == null) recordOld(this, cached)
                error = null
                cached = newValue
                version++
            }
            error = null
        }
    }

    override fun onStale() = notifySubscribers(this)

    override fun onFirstSubscriber() {
        if (flags and SUBSCRIBED != 0) return
        flags = flags or SUBSCRIBED
        subscribeAllDeps()
    }

    override fun onLastSubscriberRemoved() {
        if (keepAlive || flags and SUBSCRIBED == 0) return
        flags = flags and (SUBSCRIBED or STALE).inv()
        validAt = -1
        unsubscribeAllDeps()
    }

    override fun onDispose() {
        unlinkAllDeps()
        flags = (flags or DISPOSED) and SUBSCRIBED.inv()
    }

    override fun toString(): String = "Derived(${if (error != null) "error=$error" else cached})"
}

/**
 * A reaction: something the flush runs when its dependencies change. Subclasses provide the tracked
 * half ([compute]) and the untracked half ([apply]). Render reactions run in the render phase;
 * others after all tracked halves of the flush (split effects).
 */
internal abstract class ReactionNode(parent: Owner, render: Boolean) : Computation(parent) {
    init {
        if (render) flags = flags or RENDER
    }

    var bodyPending: Boolean
        get() = flags and BODY_PENDING != 0
        set(value) {
            flags = if (value) flags or BODY_PENDING else flags and BODY_PENDING.inv()
        }

    override val subscribesToDeps: Boolean
        get() = true

    override fun onStale() = enqueue()

    fun enqueue() {
        if (flags and QUEUED != 0) return
        flags = flags or QUEUED
        if (flags and RENDER != 0) Runtime.renderQueue.add(this) else Runtime.effectQueue.add(this)
        Runtime.requestFlush()
    }

    /** The tracked half: reads dependencies and stores the value for [apply]. */
    protected abstract fun compute()

    /** The untracked half: acts on the value [compute] stored. */
    protected abstract fun apply()

    /**
     * Runs the tracking half. Returns false if it threw (the error is routed to the owner chain).
     */
    fun runTrack(): Boolean {
        disposeChildrenAndCleanups()
        val prevObserver = Runtime.observer
        val prevOwner = Runtime.owner
        Runtime.observer = this
        Runtime.owner = this
        depsTail = null
        flags = (flags or RUNNING) and NOT_READY.inv()
        var error: Throwable? = null
        try {
            compute()
        } catch (t: Throwable) {
            error = t
        } finally {
            Runtime.observer = prevObserver
            Runtime.owner = prevOwner
            flags = flags and (RUNNING or STALE).inv()
            removeDepsAfterCursor()
        }
        // Not ready is authoritative, even if user code caught NotReady: keep the previous
        // output and wait (the dependency that wasn't ready wakes this up when it is).
        if (error === NotReady) flags = flags or NOT_READY
        if (flags and NOT_READY != 0) {
            setBlocked(true)
            return false
        }
        setBlocked(false)
        if (error != null) {
            handleError(this, error)
            return false
        }
        return true
    }

    /**
     * The first run, at creation. During a held transition, a reaction that turns out to depend on
     * held sources runs again in the committed view, so it shows one consistent view (what the rest
     * of the screen shows), and runs once more when the transition commits.
     */
    fun firstRun(): Boolean {
        if (!runTrack()) return false
        val t = Runtime.transition ?: return true
        if (!isHeld(this)) return true
        if (!inView(View.Committed) { runTrack() }) return false
        flags = flags or RAN_COMMITTED
        t.deferred.add(this)
        return true
    }

    /**
     * Disposes this reaction if its first run read no reactive source: nothing can ever make it run
     * again, so keeping it only costs memory. (Not for not-ready runs: those wait for a source.)
     */
    fun dropIfConstant() {
        if (depsHead == null && flags and NOT_READY == 0) dispose()
    }

    /**
     * Counts this reaction as waiting (or no longer waiting) with the nearest [LoadingBoundary].
     */
    private fun setBlocked(blocked: Boolean) {
        if ((flags and BLOCKED != 0) == blocked) return
        flags = if (blocked) flags or BLOCKED else flags and BLOCKED.inv()
        var owner = parent
        while (owner != null && owner !is LoadingBoundary) owner = owner.parent
        val boundary = owner ?: return
        if (blocked) boundary.block() else boundary.unblock()
    }

    /** Re-runs the tracking half if any dependency changed. Returns true if the body should run. */
    fun refreshTrack(): Boolean {
        if (flags and DISPOSED != 0 || flags and STALE == 0) return false
        val changed = depsChanged()
        flags = flags and STALE.inv()
        return changed && runTrack()
    }

    fun runBody() {
        bodyPending = false
        if (flags and DISPOSED != 0) return
        val prevObserver = Runtime.observer
        val prevOwner = Runtime.owner
        Runtime.observer = null
        Runtime.owner = null
        try {
            apply()
        } catch (t: Throwable) {
            handleError(this, t)
        } finally {
            Runtime.observer = prevObserver
            Runtime.owner = prevOwner
        }
    }

    override fun onDispose() {
        setBlocked(false)
        unlinkAllDeps()
        flags = flags or DISPOSED
    }
}

/**
 * A split effect with lambdas. It is its own [EffectScope], so it needs no separate scope object.
 */
internal class EffectNode<T>(
    parent: Owner,
    private val track: () -> T,
    private val body: EffectScope.(value: T, prev: T?) -> Unit,
    render: Boolean,
) : ReactionNode(parent, render), EffectScope {
    private var current: Any? = null
    private var lastRun: Any? = null
    private var hasRun = false
    private var bodyCleanups: ArrayList<() -> Unit>? = null

    override fun compute() {
        current = track()
    }

    @Suppress("UNCHECKED_CAST")
    override fun apply() {
        runBodyCleanups()
        val value = current as T
        val prev = if (hasRun) lastRun as T else null
        lastRun = value
        hasRun = true
        body(value, prev)
    }

    override fun onCleanup(cleanup: () -> Unit) {
        val list = bodyCleanups ?: ArrayList<() -> Unit>(1).also { bodyCleanups = it }
        list.add(cleanup)
    }

    private fun runBodyCleanups() {
        val list = bodyCleanups ?: return
        bodyCleanups = null
        for (i in list.indices.reversed()) {
            try {
                list[i]()
            } catch (t: Throwable) {
                handleError(this, t)
            }
        }
    }

    override fun onDispose() {
        super.onDispose()
        runBodyCleanups()
    }
}

/**
 * A [Reaction]: tracks reads made in [track], outside the flush, in the committed view (what the
 * screen shows). When a dependency changes, the flush runs [apply] once, which reports the
 * invalidation; until the next [track], further changes aren't reported ([onStale] ignores them),
 * but the edges stay linked, so the next [track] reuses them in place instead of relinking every
 * source per frame of an animation.
 */
internal class TrackingReaction(parent: Owner, private val onInvalidate: () -> Unit) :
    ReactionNode(parent, render = true), Reaction {
    /**
     * Reported since the last [track]: nothing has drawn the change yet, so there is nothing more
     * to report.
     */
    private var invalidated = false

    override fun onStale() {
        if (!invalidated) enqueue()
    }

    /**
     * Keeps every dependency (the flush's re-run reads nothing, and the next [track] refreshes
     * them).
     */
    override fun compute() {
        var link = depsHead
        while (link?.nextDep != null) link = link.nextDep
        depsTail = link
    }

    override fun apply() {
        invalidated = true
        onInvalidate()
    }

    override fun <T> track(block: () -> T): T {
        // Drawn after its owner went away (an exit ghost fading out): draw, untracked.
        if (flags and DISPOSED != 0) return untrack(block)
        check(flags and RUNNING == 0) { "track() is not reentrant" }
        // The block runs with this reaction as owner (so context reads resolve in draw blocks):
        // like a computation re-running, whatever the previous track created goes first.
        disposeChildrenAndCleanups()
        invalidated = false
        flags = flags and STALE.inv() // a write during the block marks it again
        val prevObserver = Runtime.observer
        val prevOwner = Runtime.owner
        Runtime.observer = this
        Runtime.owner = this
        depsTail = null
        flags = flags or RUNNING
        var completed = false
        try {
            val result = inView(View.Committed) { block() }
            completed = true
            return result
        } finally {
            Runtime.observer = prevObserver
            Runtime.owner = prevOwner
            flags = flags and RUNNING.inv()
            // A block that threw keeps what it read before too: a change there may fix it.
            if (completed) removeDepsAfterCursor()
            if (completed) joinHeldTransition()
        }
    }

    /**
     * A block that read a source a transition holds drew the committed value; it must hear about
     * the commit even if the write's own invalidation already happened before it ran.
     */
    private fun joinHeldTransition() {
        val t = Runtime.transition ?: return
        if (!isHeld(this)) return
        flags = flags or RAN_COMMITTED
        t.deferred.add(this)
    }
}

/** Scope of an effect body. */
public interface EffectScope {
    /** Registers [cleanup] to run before the body runs again and when the effect is disposed. */
    public fun onCleanup(cleanup: () -> Unit)
}

/** Binds a prop getter to a target slot: one node, no lambdas (see [bind]). */
@OptIn(GeneratedCodeApi::class)
internal class BindingNode<T>(
    parent: Owner,
    private val source: Prop<T>,
    private val target: Bindable<T>,
    private val slot: Int,
) : ReactionNode(parent, render = true) {
    private var value: Any? = null

    override fun compute() {
        value = source.get()
    }

    @Suppress("UNCHECKED_CAST")
    override fun apply() {
        val v = value as T
        value = null // only needed between the two halves; don't keep it alive
        target.apply(slot, v)
    }
}

/** [BindingNode] for `Int` values, without boxing. */
@OptIn(GeneratedCodeApi::class)
internal class IntBindingNode(
    parent: Owner,
    private val source: IntProp,
    private val target: IntBindable,
    private val slot: Int,
) : ReactionNode(parent, render = true) {
    private var value: Int = 0

    override fun compute() {
        value = source.get()
    }

    override fun apply() = target.applyInt(slot, value)
}

internal fun checkWriteAllowed(ownedWrite: Boolean) {
    if (ownedWrite) return
    if (Runtime.observer != null) {
        throw ReactiveWriteInOwnedScopeException(
            "A signal was written while a derived value or an effect's track function was running. " +
                "Write from an event handler or an effect body, or derive the value instead. " +
                "If this signal really needs it, create it with ownedWrite = true."
        )
    }
}
