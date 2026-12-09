package crow.motion

/**
 * Low-level motion SPI for framework modules such as `crow-agent-bridge` and `crow-ui`.
 *
 * Opt-in is required at error level so ordinary app code does not depend on animation lifecycle
 * callbacks directly.
 */
@RequiresOptIn(
    message = "Low-level crow-motion SPI for framework modules; not part of the stable app API.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
public annotation class CrowMotionSpi

/**
 * Observer notified on the UI/graph thread whenever a finite spring animation starts, retargets
 * while already running (`running = true`), or finishes/snaps (`running = false`).
 */
@CrowMotionSpi
public fun interface MotionObserver {
    /**
     * Called when finite animation instance [token] starts or retargets (`running = true`) or
     * stops (`running = false`).
     *
     * [retarget] is `true` when [token] was already running before this event. An observer that
     * attributes animations to a cause (the agent bridge's settle window) needs it to tell an
     * animation it saw start from one that was in flight before it began watching.
     */
    public fun onMotionEvent(token: Any, running: Boolean, retarget: Boolean)
}

/**
 * Zero-overhead finite-animation observation hook used by `crow-agent-bridge` to wait for springs
 * triggered during an agent step (including retargets of already-running springs and
 * `NodeAnimations` in `crow-ui`).
 *
 * When no observers are registered, [report] returns after a single empty-list check with zero
 * allocation.
 */
@CrowMotionSpi
public object MotionSpi {
    private val observers = ArrayList<MotionObserver>(0)

    /** `true` when at least one [MotionObserver] is currently registered. */
    public val hasObservers: Boolean
        get() = observers.isNotEmpty()

    /**
     * Registers [observer] to receive finite animation events on the UI/graph thread. Returns a
     * handle that unregisters [observer] when invoked.
     */
    public fun observe(observer: MotionObserver): () -> Unit {
        observers.add(observer)
        var disposed = false
        return {
            if (!disposed) {
                disposed = true
                observers.remove(observer)
            }
        }
    }

    /**
     * Reports that finite animation [token] started or retargeted (`running = true`) or stopped /
     * snapped (`running = false`); [retarget] says it was already running before a `running = true`
     * event. Must be called on the UI/graph thread.
     */
    public fun report(token: Any, running: Boolean, retarget: Boolean = false) {
        if (observers.isEmpty()) return
        val snapshot = observers.toTypedArray()
        for (i in snapshot.indices) {
            snapshot[i].onMotionEvent(token, running, retarget)
        }
    }
}
