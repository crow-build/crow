package crow.runtime

import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.externalSignal
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay as coroutineDelay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** How an item shown through [OverlayQueueState.show] finished. */
public enum class QueueResult {
    /** Dismissed by the user (for example, swipe or close) or by [OverlayQueueState.dismiss]. */
    Dismissed,

    /** The item's action was invoked (passed to [OverlayQueueState.dismiss]). */
    ActionPerformed,

    /** The item's display duration elapsed without being dismissed. */
    TimedOut,
}

/**
 * A FIFO queue for transient overlays (snackbars, banners, toasts) that shows one item at a time.
 *
 * Callers suspend in [show] until their item is dismissed, times out, or the caller's coroutine is
 * cancelled. Cancelling a waiting caller removes its item from the queue without disturbing the
 * item on screen; cancelling the active caller dismisses the active item and advances to the next
 * queued one.
 *
 * [current] is an immediate-lane external signal so UI hosts can observe it without a transition
 * holding it back and actions can enqueue feedback even when they fail.
 *
 * @param timeoutScaler Optional platform scaler (on Android, `androidTimeoutScaler(context)` backed
 *   by `AccessibilityManager.getRecommendedTimeoutMillis`). May also be assigned later via the
 *   [OverlayQueueState.timeoutScaler] property when constructed outside a UI scope (for example, in
 *   a DI graph).
 * @param delay Suspension function used for timeouts; defaults to `kotlinx.coroutines.delay` and
 *   can be replaced with a deterministic clock in tests.
 */
public class OverlayQueueState<T>(
    timeoutScaler: ((duration: Duration, hasControls: Boolean) -> Duration)? = null,
    private val delay: suspend (Duration) -> Unit = { coroutineDelay(it) },
) {
    private class Entry<T>(val item: T) {
        val ready: CompletableDeferred<Unit> = CompletableDeferred()
        val outcome: CompletableDeferred<QueueResult> = CompletableDeferred()
    }

    // Immediate lane so transient feedback is never held by a navigation/resource transition;
    // external so actions can show feedback that isn't rolled back; referential equality so two
    // distinct items with equal fields still notify observers when one replaces the other.
    private val _current =
        externalSignal<T?>(null, equality = Equality.Referential, lane = Lane.Immediate)

    private var active: Entry<T>? = null
    private val pending = ArrayDeque<Entry<T>>()

    /**
     * Scales finite display durations before timing out. On Android, hosts set this to
     * `androidTimeoutScaler(appContext())` when none was supplied at construction.
     */
    public var timeoutScaler: ((duration: Duration, hasControls: Boolean) -> Duration)? =
        timeoutScaler

    /** The item currently showing, or `null` when the queue is empty. */
    public val current: Read<T?>
        get() = _current

    /**
     * Enqueues [item] and suspends until it finishes showing.
     *
     * Items are shown one at a time in FIFO order. Once [item] becomes [current]:
     * - If [duration] is `null` or infinite (or scaled to infinite by [timeoutScaler]), it stays
     *   shown until [dismiss] is called or the caller's coroutine is cancelled.
     * - Otherwise it completes with [QueueResult.TimedOut] after the scaled duration elapses unless
     *   [dismiss] is called first.
     *
     * Cancelling the caller's coroutine while queued removes [item] silently; cancelling while
     * active dismisses it and promotes the next queued item.
     *
     * @param hasControls whether the overlay contains interactive controls (such as an action or
     *   close button), passed to [timeoutScaler] so accessibility timing settings apply accurately.
     */
    public suspend fun show(
        item: T,
        duration: Duration? = null,
        hasControls: Boolean = false,
    ): QueueResult {
        coroutineContext.ensureActive()
        val entry = Entry(item)
        enqueue(entry)
        try {
            entry.ready.await()
            if (entry.outcome.isCompleted) return entry.outcome.await()
            val effectiveDuration = resolveDuration(duration, hasControls)
            return if (effectiveDuration == null || effectiveDuration.isInfinite()) {
                entry.outcome.await()
            } else {
                coroutineScope {
                    // UNDISPATCHED so a deterministic test clock registers the timer before show()
                    // suspends on outcome.await().
                    val timer =
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            delay(effectiveDuration)
                            completeActive(entry, QueueResult.TimedOut)
                        }
                    try {
                        entry.outcome.await()
                    } finally {
                        timer.cancel()
                    }
                }
            }
        } finally {
            // If show() exits via cancellation (or an error in timeoutScaler/delay) before the
            // entry was completed, detach it and advance the queue so later callers never stall.
            if (!entry.outcome.isCompleted) {
                cancelEntry(entry)
            }
        }
    }

    /**
     * Dismisses the currently showing item with [result] and promotes the next queued item, if any.
     * Does nothing when no item is currently showing.
     */
    public fun dismiss(result: QueueResult = QueueResult.Dismissed) {
        val currentActive = active ?: return
        completeActive(currentActive, result)
    }

    /**
     * Dismisses a specific [item] with [result] if it is currently showing or queued; does nothing
     * if [item] is no longer in the queue. Use this from overlay callbacks (such as an action or
     * swipe gesture on an exiting overlay) so a late event can never dismiss the next item.
     */
    public fun dismiss(item: T, result: QueueResult) {
        val currentActive = active
        if (currentActive != null && currentActive.item === item) {
            completeActive(currentActive, result)
            return
        }
        val refIndex = pending.indexOfFirst { it.item === item }
        if (refIndex >= 0) {
            val entry = pending.removeAt(refIndex)
            entry.outcome.complete(result)
            entry.ready.complete(Unit)
            return
        }
        if (currentActive != null && currentActive.item == item) {
            completeActive(currentActive, result)
            return
        }
        val eqIndex = pending.indexOfFirst { it.item == item }
        if (eqIndex >= 0) {
            val entry = pending.removeAt(eqIndex)
            entry.outcome.complete(result)
            entry.ready.complete(Unit)
        }
    }

    private fun resolveDuration(duration: Duration?, hasControls: Boolean): Duration? {
        if (duration == null) return null
        if (duration.isInfinite()) return Duration.INFINITE
        val scaled = timeoutScaler?.invoke(duration, hasControls) ?: duration
        return when {
            scaled.isInfinite() -> Duration.INFINITE
            scaled < Duration.ZERO -> Duration.ZERO
            else -> scaled
        }
    }

    private fun enqueue(entry: Entry<T>) {
        if (active == null) {
            active = entry
            entry.ready.complete(Unit)
            _current.value = entry.item
        } else {
            pending.addLast(entry)
        }
    }

    private fun completeActive(entry: Entry<T>, result: QueueResult) {
        if (active !== entry) return
        active = null
        entry.outcome.complete(result)
        promoteNext()
    }

    private fun cancelEntry(entry: Entry<T>) {
        if (active === entry) {
            active = null
            promoteNext()
        } else {
            pending.remove(entry)
        }
    }

    private fun promoteNext() {
        val next = pending.removeFirstOrNull()
        if (next != null) {
            active = next
            next.ready.complete(Unit)
            _current.value = next.item
        } else {
            _current.value = null
        }
    }
}
