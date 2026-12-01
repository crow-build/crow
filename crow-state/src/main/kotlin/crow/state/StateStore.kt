package crow.state

import crow.signals.Disposable
import crow.signals.Owner
import crow.signals.currentOwner
import crow.signals.onCleanup
import crow.signals.runWithOwner
import crow.signals.untrack

/**
 * Intercepts intents dispatched to a [StateStore] before and/or after [StateStore.handle].
 *
 * Middleware may inspect, log, transform, suppress, or wrap intents around [next].
 */
public fun interface StoreMiddleware<I> {
    /** Intercepts [intent]; call `next(intent)` to continue down the chain to the store handler. */
    public fun intercept(intent: I, next: (I) -> Unit)
}

/**
 * Fine-grained reactive store with unidirectional intent dispatch, composable middleware, opt-in
 * [UndoHistory], and automatic [Owner] / [AutoCloseable] lifecycle integration.
 *
 * Subclasses keep real `Signal`, `Derived`, `saved(...)`, and `Action` properties directly on the
 * class so UI nodes subscribe only to the exact fields they read (zero monolithic state-copy
 * storms). If created inside an active Crow [Owner] (for example a screen scope or `CrowGraph`),
 * the store automatically disposes when that owner tears down; it also implements [AutoCloseable]
 * so DI graphs close it deterministically in reverse dependency order.
 */
public abstract class StateStore<I> : Disposable, AutoCloseable {
    private val owner: Owner? = currentOwner()
    private val middlewares = ArrayList<StoreMiddleware<I>>()
    private val pendingIntents = ArrayDeque<I>()
    private val ownedDisposables = ArrayList<Disposable>()
    private var dispatching = false
    private var disposed = false

    init {
        owner?.let {
            runWithOwner(it) {
                onCleanup { dispose() }
            }
        }
    }

    /** `true` once [dispose] or [close] has run. */
    public val isDisposed: Boolean
        get() = disposed

    /**
     * Handles a single [intent] synchronously on the graph thread. All signal writes performed here
     * become visible together on the next reactive `flush()`.
     */
    protected abstract fun handle(intent: I)

    /**
     * Optional cleanup hook invoked once when this store is disposed (either via its enclosing
     * [Owner], [dispose], or [close]).
     */
    protected open fun onCleared() {}

    /**
     * Registers [middleware] to intercept subsequent [dispatch] calls in registration order.
     * Returns a [Disposable] that removes the middleware immediately.
     */
    public fun use(middleware: StoreMiddleware<I>): Disposable {
        if (disposed) return Disposable {}
        middlewares.add(middleware)
        return Disposable { middlewares.remove(middleware) }
    }

    /**
     * Dispatches [intent] synchronously through the middleware chain into [handle], untracked.
     *
     * All signal writes triggered during a dispatch accumulate in the same reactive batch until the
     * next `flush()`. Reentrant calls to [dispatch] from inside a middleware or [handle] are queued
     * FIFO and drained before the outer [dispatch] returns, preventing half-applied state from
     * being observed. Calls after [dispose] are ignored.
     */
    public fun dispatch(intent: I) {
        if (disposed) return
        if (dispatching) {
            pendingIntents.addLast(intent)
            return
        }
        dispatching = true
        try {
            untrack {
                dispatchOne(intent)
                while (!disposed && pendingIntents.isNotEmpty()) {
                    dispatchOne(pendingIntents.removeFirst())
                }
            }
        } finally {
            dispatching = false
        }
    }

    private fun dispatchOne(intent: I) {
        if (disposed) return
        if (middlewares.isEmpty()) {
            handle(intent)
            return
        }
        val snapshot = middlewares.toTypedArray()
        fun invokeAt(index: Int, current: I) {
            if (disposed) return
            if (index >= snapshot.size) {
                handle(current)
            } else {
                snapshot[index].intercept(current) { nextIntent ->
                    invokeAt(index + 1, nextIntent)
                }
            }
        }
        invokeAt(0, intent)
    }

    /**
     * Creates a bounded [UndoHistory] scoped to this store. Its buffers are automatically cleared
     * when this store is disposed.
     */
    protected fun <S> undoHistory(
        capacity: Int = 50,
        snapshot: () -> S,
        restore: (S) -> Unit,
    ): UndoHistory<S> {
        val history = UndoHistory(capacity = capacity, snapshot = snapshot, restore = restore)
        ownedDisposables.add(Disposable { history.clear() })
        return history
    }

    /**
     * Creates a [TimeTravelController] scoped to this store. Its entries are cleared when this
     * store is disposed.
     */
    protected fun <S> timeTravel(
        capacity: Int = 100,
        clock: MachineClock = SystemMachineClock,
        restore: (S) -> Unit,
    ): TimeTravelController<S> {
        val controller = TimeTravelController(capacity = capacity, clock = clock, restore = restore)
        ownedDisposables.add(Disposable { controller.clear() })
        return controller
    }

    /** Disposes this store, detaching all middleware and running [onCleared] once. Idempotent. */
    override fun dispose() {
        if (disposed) return
        disposed = true
        pendingIntents.clear()
        middlewares.clear()
        for (i in ownedDisposables.indices.reversed()) {
            ownedDisposables[i].dispose()
        }
        ownedDisposables.clear()
        onCleared()
    }

    /** Alias for [dispose] so DI graphs and `use { }` blocks close the store cleanly. */
    override fun close() {
        dispose()
    }
}
