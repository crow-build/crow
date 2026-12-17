package crow.signals

/**
 * Thrown by a read of an async value that has nothing to show yet (a resource still loading its
 * first value, RFC §5.8), to unwind the computation that read it.
 *
 * Don't rely on catching it, and don't worry if your code catches it by accident (`runCatching`,
 * `catch (e: Throwable)`): before throwing, the read marks the running computation *not ready*, and
 * the runtime discards whatever that computation produced and waits for the value. A not-ready
 * binding or effect keeps its previous output and registers with the nearest [LoadingBoundary]; a
 * not-ready [derived] value passes the state on to whoever reads it.
 *
 * One preallocated instance: its stack trace is meaningless.
 */
public object NotReady :
    RuntimeException("Not ready: this computation read an async value that has not loaded yet")

/**
 * Marks the running computation not ready and unwinds it. Reads of values that aren't ready call
 * this.
 */
internal fun notReady(source: Read<*>): Nothing {
    Runtime.observer?.let { it.flags = it.flags or NOT_READY }
    Runtime.notReadySource = source
    throw NotReady
}

/**
 * The value whose read threw the last [NotReady], cleared by this call. Lets code that catches
 * [NotReady] outside a computation (building UI under a `Loading`) wait for that value and retry.
 */
public fun takeNotReadySource(): Read<*>? {
    val source = Runtime.notReadySource
    Runtime.notReadySource = null
    return source
}

/**
 * A loading boundary (RFC §5.8 `Loading`), at the level of the reactive core.
 *
 * Content created inside it is mounted but not *revealed* while anything in it is not ready:
 * bindings and render effects run (so nodes are built and resources start), but the content's owner
 * is inactive, so effect bodies and [onSettled] callbacks wait. When the last not-ready computation
 * becomes ready, the boundary reveals: [isLoading] turns false and the deferred work runs, in the
 * same flush. After the first reveal the boundary never goes back to loading: content that becomes
 * not ready again keeps showing its previous output, and [isPending] is true until it is ready.
 *
 * The UI's `Loading { }` component shows its fallback while [isLoading] is true.
 */
public class LoadingBoundary internal constructor(parent: Owner?) : Owner(parent) {
    // Immediate lane: a boundary's own state is never held by a transition. Signals allocate
    // lazily on first tracked observation so screens without loading UI pay zero signal setup.
    private var loadingValue = false
    private var pendingValue = false
    private var loadingSignal: SignalNode<Boolean>? = null
    private var pendingSignal: SignalNode<Boolean>? = null
    private var loadingRead: Read<Boolean>? = null
    private var pendingRead: Read<Boolean>? = null
    private var blocked = 0
    private var revealed = false
    private var revealQueued = false

    /** `true` until the content first becomes ready. Tracked on the immediate lane. */
    public val isLoading: Read<Boolean>
        get() = loadingRead ?: BoundaryRead(this, pending = false).also { loadingRead = it }

    /**
     * `true` after the first reveal while some content is not ready again (the previous output
     * remains visible). Tracked on the immediate lane.
     */
    public val isPending: Read<Boolean>
        get() = pendingRead ?: BoundaryRead(this, pending = true).also { pendingRead = it }

    /** Whether the content has been revealed at least once. Untracked; read on the graph thread. */
    public val isRevealed: Boolean
        get() = revealed

    internal fun readLoading(): Boolean {
        val sig = loadingSignal
        if (sig != null) return sig.value
        if (Runtime.observer == null) return loadingValue
        return SignalNode(loadingValue, Equality.Structural, ownedWrite = true, immediate = true)
            .also { loadingSignal = it }
            .value
    }

    internal fun peekLoading(): Boolean = loadingSignal?.peek() ?: loadingValue

    internal fun readPending(): Boolean {
        val sig = pendingSignal
        if (sig != null) return sig.value
        if (Runtime.observer == null) return pendingValue
        return SignalNode(pendingValue, Equality.Structural, ownedWrite = true, immediate = true)
            .also { pendingSignal = it }
            .value
    }

    internal fun peekPending(): Boolean = pendingSignal?.peek() ?: pendingValue

    private fun setLoading(next: Boolean) {
        if (loadingValue == next && loadingSignal == null) return
        loadingValue = next
        loadingSignal?.writeCommitted(next)
    }

    private fun setPending(next: Boolean) {
        if (pendingValue == next && pendingSignal == null) return
        pendingValue = next
        pendingSignal?.writeCommitted(next)
    }

    internal fun block() {
        if (++blocked != 1) return
        if (revealed) setPending(true) else setLoading(true)
    }

    internal fun unblock() {
        if (--blocked != 0) return
        if (revealed) {
            setPending(false)
        } else if (!revealQueued) {
            revealQueued = true
            Runtime.revealQueue.add(this)
            Runtime.requestFlush()
        }
    }

    /**
     * Reveals the content if nothing in it is waiting. Runs during a flush, or right after
     * creation.
     */
    internal fun reveal() {
        revealQueued = false
        if (blocked != 0 || revealed || isDisposed) return
        revealed = true
        setLoading(false)
        setActive(true)
    }
}

private class BoundaryRead(
    private val boundary: LoadingBoundary,
    private val pending: Boolean,
) : Read<Boolean> {
    override val value: Boolean
        get() = if (pending) boundary.readPending() else boundary.readLoading()

    override fun peek(): Boolean =
        if (pending) boundary.peekPending() else boundary.peekLoading()
}

/**
 * Runs [block] inside a new [LoadingBoundary] and returns its result. If nothing in [block] is
 * waiting for a value, the content is revealed at once; otherwise when it becomes ready.
 */
public fun <T> loadingBoundary(block: (boundary: LoadingBoundary) -> T): T {
    val boundary = LoadingBoundary(Runtime.owner)
    boundary.setActive(false)
    val result = runIn(boundary) { block(boundary) }
    boundary.reveal()
    return result
}
