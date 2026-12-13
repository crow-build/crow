package crow.signals

import kotlin.jvm.JvmField
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel

/** Something that can be torn down (an effect, binding, owner, or scheduled task). */
public fun interface Disposable {
    /** Releases resources and unsubscribes from the reactive graph. Idempotent. */
    public fun dispose()
}

/**
 * A node in the ownership tree (RFC §5.6).
 *
 * Owners define lifetime, context scoping, error boundaries, and activity state. Disposing an owner
 * disposes its children first (most recent first), then runs its own cleanups (most recent first),
 * matching Solid 2.0's unwind order. Computations ([derived] values and [effect]s) are owners too:
 * everything they create while running is disposed before they run again.
 *
 * **Memory layout:** Most owners are leaves (bindings, effects) with no children, cleanups,
 * context, or error handler. Those rare fields live in an internal extension object allocated on
 * first use, so a leaf owner costs only an object header, three references, and one flags word.
 *
 * **Threading:** All methods and properties are confined to the graph thread.
 */
public abstract class Owner internal constructor(parent: Owner?) : Disposable {
    internal var parent: Owner? = null
    private var prevSibling: Owner? = null
    private var nextSibling: Owner? = null
    private var ext: OwnerExt? = null

    /** Bit flags: [OWNER_DISPOSED] here, plus each subclass's own state bits (see Graph.kt). */
    @JvmField internal var flags: Int = 0

    init {
        if (parent != null) {
            if (parent.flags and (INACTIVE or OWNER_DISPOSED) != 0) flags = INACTIVE
            parent.appendChild(this)
        }
        inspectOwnerCreated(this, parent)
    }

    /** `true` once [dispose] has run. Untracked; read on the graph thread. */
    public val isDisposed: Boolean
        get() = flags and OWNER_DISPOSED != 0

    /**
     * Whether this owner is active (RFC §5.6): not disposed, and neither it nor any ancestor was
     * made inactive. Inside an inactive owner, bindings and render effects keep running, but effect
     * bodies and [onSettled] callbacks wait until it becomes active again. Hosts drive this (a
     * screen that is not visible, or content under a [LoadingBoundary] that is not revealed yet).
     *
     * Untracked; read on the graph thread. For reactive observation of activation changes, read
     * [active].
     */
    public val isActive: Boolean
        get() = flags and (INACTIVE or OWNER_DISPOSED) == 0

    /**
     * Reactive view of [isActive]: `true` while this owner is live and neither it nor any ancestor
     * is inactive; becomes `false` when deactivated or disposed.
     *
     * Lazily backed by an immediate-lane external signal on this owner's extension block, so owners
     * whose activation is never observed pay zero allocation or update cost. Use from effects, back
     * dispatchers, query revalidation, and animations that should pause while dormant.
     */
    public val active: Read<Boolean>
        get() {
            ext?.activeSignal?.let { return it }
            if (flags and OWNER_DISPOSED != 0) return DisposedActiveRead
            val e = ext()
            return SignalNode(
                    initial = isActive,
                    equality = Equality.Structural,
                    ownedWrite = true,
                    immediate = true,
                    external = true,
                )
                .also { e.activeSignal = it }
        }

    /**
     * Coroutines that live as long as this owner: for work that yields no value (a stream, a
     * debounce, polling), where `resource` and `action` don't fit (`docs/proposal/OWNER-SCOPE.md`).
     *
     * Made on first read (`SupervisorJob` + [kotlinx.coroutines.Dispatchers.Crow]) and cancelled
     * when this owner is disposed or, for a computation, before it re-runs: after its children are
     * disposed, before its own cleanups run. An uncaught failure goes to the nearest error boundary
     * above this owner, on the graph thread; with none (or once this owner is disposed) it is
     * thrown out of [flush]. A disposed owner returns an already-cancelled scope.
     *
     * Read it on the graph thread (at mount); launching from it is safe from any thread. In `@Ui`
     * code, capture it with [currentCoroutineScope] while mounting before using it in coroutines or
     * unowned callbacks.
     */
    public val coroutineScope: CoroutineScope
        get() {
            if (flags and OWNER_DISPOSED != 0) return CancelledScope
            val e = ext()
            return e.coroutineScope ?: OwnerCoroutineScope(this).also { e.coroutineScope = it }
        }

    /** Makes this owner (and everything under it) inactive or active again. See [isActive]. */
    public fun setActive(active: Boolean) {
        if (flags and OWNER_DISPOSED != 0) return
        if (active) {
            if (flags and INACTIVE_SELF == 0) return
            flags = flags and INACTIVE_SELF.inv()
            if (parent?.let { it.flags and (INACTIVE or OWNER_DISPOSED) != 0 } == true)
                return // still inactive through an ancestor
            activateTree()
        } else {
            if (flags and INACTIVE_SELF != 0) return
            flags = flags or INACTIVE_SELF
            deactivateTree()
        }
    }

    private fun deactivateTree() {
        flags = flags or INACTIVE
        ext?.activeSignal?.value = false
        var child = ext?.firstChild
        while (child != null) {
            if (child.flags and INACTIVE == 0) child.deactivateTree()
            child = child.nextSibling
        }
    }

    private fun activateTree() {
        flags = flags and INACTIVE.inv()
        ext?.activeSignal?.value = true
        ext?.deferred?.let { list ->
            ext!!.deferred = null
            for (item in list) {
                when (item) {
                    is ReactionNode -> if (item.flags and DISPOSED == 0) item.enqueue()
                    is SettledEntry -> Runtime.settledQueue.add(item)
                }
            }
            Runtime.requestFlush()
        }
        var child = ext?.firstChild
        while (child != null) {
            if (child.flags and (INACTIVE_SELF or OWNER_DISPOSED) == 0) child.activateTree()
            child = child.nextSibling
        }
    }

    /**
     * Parks work that must wait for this inactive owner to become active (an effect body, an
     * onSettled entry).
     */
    internal fun defer(item: Any) {
        var owner: Owner = this
        while (owner.flags and INACTIVE_SELF == 0) owner = owner.parent ?: break
        val e = owner.ext()
        val list = e.deferred ?: ArrayList<Any>(2).also { e.deferred = it }
        list.add(item)
    }

    private fun ext(): OwnerExt = ext ?: OwnerExt().also { ext = it }

    internal var errorHandler: ((Throwable) -> Unit)?
        get() = ext?.errorHandler
        set(value) {
            ext().errorHandler = value
        }

    private fun appendChild(child: Owner) {
        child.parent = this
        val e = ext()
        val tail = e.lastChild
        child.prevSibling = tail
        if (tail == null) e.firstChild = child else tail.nextSibling = child
        e.lastChild = child
    }

    private fun removeChild(child: Owner) {
        val e = ext ?: return
        val p = child.prevSibling
        val n = child.nextSibling
        if (p == null) e.firstChild = n else p.nextSibling = n
        if (n == null) e.lastChild = p else n.prevSibling = p
        child.prevSibling = null
        child.nextSibling = null
    }

    @Suppress("UNCHECKED_CAST")
    internal fun addCleanup(cleanup: () -> Unit) {
        val e = ext()
        when (val cur = e.cleanups) {
            null -> e.cleanups = cleanup
            is ArrayList<*> -> (cur as ArrayList<() -> Unit>).add(cleanup)
            else -> {
                val list = ArrayList<() -> Unit>(2)
                list.add(cur as () -> Unit)
                list.add(cleanup)
                e.cleanups = list
            }
        }
    }

    /**
     * Disposes all children and runs all cleanups, keeping this owner alive. Used before a
     * computation re-runs.
     */
    @Suppress("UNCHECKED_CAST")
    internal fun disposeChildrenAndCleanups() {
        val e = ext ?: return
        var child = e.lastChild
        while (child != null) {
            val prev = child.prevSibling
            child.dispose()
            child = prev
        }
        // Jobs are marked cancelled before this owner's cleanups run (OWNER-SCOPE.md); a
        // re-running computation gets a fresh scope on its next read.
        e.coroutineScope?.let { scope ->
            e.coroutineScope = null
            scope.cancel()
        }
        val stored = e.cleanups ?: return
        e.cleanups = null
        if (stored is ArrayList<*>) {
            val list = stored as ArrayList<() -> Unit>
            for (i in list.indices.reversed()) {
                try {
                    list[i]()
                } catch (t: Throwable) {
                    handleError(this, t)
                }
            }
        } else {
            try {
                (stored as () -> Unit)()
            } catch (t: Throwable) {
                handleError(this, t)
            }
        }
    }

    /**
     * Disposes this owner and its entire subtree: children are disposed first (most recent first),
     * then cleanups run (most recent first), and this owner detaches from its parent. Idempotent;
     * call on the graph thread.
     */
    override fun dispose() {
        if (flags and OWNER_DISPOSED != 0) return
        flags = flags or OWNER_DISPOSED
        ext?.activeSignal?.value = false
        disposeChildrenAndCleanups()
        onDispose()
        ext?.deferred = null
        parent?.removeChild(this)
        parent = null
        inspectOwnerDisposed(this)
    }

    internal open fun onDispose() {}
}

/** The rarely used part of an [Owner], allocated on first use. */
internal class OwnerExt {
    @JvmField var firstChild: Owner? = null
    @JvmField var lastChild: Owner? = null
    /** Either a single `() -> Unit` cleanup or an `ArrayList<() -> Unit>` when >= 2 are added. */
    @JvmField var cleanups: Any? = null
    @JvmField var errorHandler: ((Throwable) -> Unit)? = null

    /**
     * Work waiting for this owner to become active: effects with a pending body, settled entries.
     */
    @JvmField var deferred: ArrayList<Any>? = null

    /** Lazy immediate signal backing [Owner.active], allocated only when observed. */
    @JvmField var activeSignal: SignalNode<Boolean>? = null

    /** The scope behind [Owner.coroutineScope], made on first read and dropped when cancelled. */
    @JvmField var coroutineScope: CoroutineScope? = null
}

internal class ScopeOwner(parent: Owner?) : Owner(parent)

/**
 * Lightweight [Owner] carrying a single [Context] key/value pair directly without allocating an
 * [OwnerExt] or `Collections.SingletonMap`.
 */
internal class ContextOwner(
    parent: Owner?,
    @JvmField val contextKey: Context<*>,
    @JvmField val contextValue: Any?,
) : Owner(parent)

/** Constant false [Read] returned by [Owner.active] for disposed owners that were never observed. */
private object DisposedActiveRead : Read<Boolean> {
    override val value: Boolean
        get() = false

    override fun peek(): Boolean = false
}
