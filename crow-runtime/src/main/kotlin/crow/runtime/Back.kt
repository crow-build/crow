package crow.runtime

import crow.signals.Equality
import crow.signals.Owner
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.onCleanup
import crow.signals.runWithOwner
import crow.signals.signal
import crow.signals.untrack

/** Screen edge where a predictive back or interactive navigation gesture originated. */
public enum class BackEdge {
    /** Leading edge (left in LTR, right in RTL). */
    Start,

    /** Trailing edge (right in LTR, left in RTL). */
    End,

    /** Top edge. */
    Top,

    /** Bottom edge. */
    Bottom,

    /** Non-edge gesture (keyboard, full-screen drag, or button). */
    None,
}

/**
 * Pure-JVM geometry and kinematics snapshot of an in-progress back or interactive navigation
 * gesture (NAVIGATION-MOTION.md §4.1).
 *
 * Carries both linear 1:1 finger travel ([progress]) and optional OS-eased progress
 * ([systemProgress]), plus edge, pointer coordinates, and smoothed velocity so Material 3
 * predictive back, edge-swipe parallax, and vertical card-stack transitions all run from one
 * platform-free event stream.
 *
 * @param progress Linear normalized travel in `0f..1f` tied 1:1 to pointer displacement.
 * @param systemProgress Platform-eased progress in `0f..1f` when supplied by the OS (defaults to
 *   [progress]).
 * @param edge Edge where the gesture originated (resolved for RTL by the host).
 * @param touchX Current pointer X in host pixels.
 * @param touchY Current pointer Y in host pixels.
 * @param startX Initial pointer-down X in host pixels.
 * @param startY Initial pointer-down Y in host pixels.
 * @param velocityX Smoothed horizontal pointer velocity in pixels per second.
 * @param velocityY Smoothed vertical pointer velocity in pixels per second.
 */
public data class BackEvent(
    public val progress: Float,
    public val systemProgress: Float = progress,
    public val edge: BackEdge = BackEdge.Start,
    public val touchX: Float = 0f,
    public val touchY: Float = 0f,
    public val startX: Float = 0f,
    public val startY: Float = 0f,
    public val velocityX: Float = 0f,
    public val velocityY: Float = 0f,
)

/**
 * Dispatches system back events and predictive back gestures to registered [onBack] handlers (RFC
 * §16, NAVIGATION-MOTION.md §4.1).
 *
 * A host creates one dispatcher per window, provides it via [LocalBack], and calls [dispatch] on a
 * back press or [startGesture] / [gestureProgress] / [cancelGesture] / [commitGesture] during an
 * Android 14+ predictive back or in-app edge-swipe gesture (Crow UI registers its platform back
 * callback while [hasHandler] is `true`).
 *
 * Handlers belong to the [Owner] that registered them: they unregister automatically when that
 * owner is disposed and are skipped while that owner is inactive (so covered screens do not
 * intercept back). Among live handlers in the topmost [BackLayer], the one registered last
 * (innermost) wins.
 *
 * **Threading:** Confined to the UI/graph thread.
 */
public class BackDispatcher {
    private val handlers = ArrayList<Handler>()
    private val version = signal(0, Equality.Structural)

    private class Handler(
        val owner: Owner?,
        val layer: BackLayer?,
        val gate: Read<Boolean>?,
        val enabled: () -> Boolean,
        val preview: (() -> BackPreview?)?,
        val handle: () -> Unit,
    )

    /** The handler a back gesture in progress will go to, and its preview. */
    private var gestureHandler: Handler? = null
    private var gesturePreview: BackPreview? = null

    /** `true` while a predictive back or interactive edge-swipe gesture is currently active. */
    public val isGestureInProgress: Boolean
        get() = gestureHandler != null

    /**
     * `true` if at least one active, enabled handler would consume a back press right now.
     *
     * Tracked against handler registration/unregistration, each handler's [Owner.active] state (so
     * covering/revealing screens and revealing a [crow.signals.LoadingBoundary] update observers),
     * and signals read by handlers' `enabled` predicates.
     */
    public val hasHandler: Boolean
        get() {
            version.value
            return handlers.any { it.isLive(track = true) }
        }

    /**
     * The handler back goes to: in the topmost [BackLayer] that has a live handler, the one
     * registered last. Layers keep an overlay's handlers above the screen's even when the screen
     * registers more later (a list item mounting under an open dialog).
     */
    private fun target(): Handler? = untrack {
        var best: Handler? = null
        for (h in handlers) {
            if (!h.isLive(track = false)) continue
            if (best == null || (h.layer?.order ?: 0L) >= (best.layer?.order ?: 0L)) best = h
        }
        best
    }

    /** Sends a back press to the innermost live handler. Returns false when none consumed it. */
    public fun dispatch(): Boolean {
        val handler = target() ?: return false
        handler.invokeWithOwner { handler.handle() }
        return true
    }

    /**
     * A predictive back gesture started (Android 14+ or interactive edge swipe). The innermost live
     * handler is chosen now and keeps the gesture to its end; if it offers a preview, [event] (when
     * non-null) and subsequent [gestureProgress] calls drive it. Returns false when no handler
     * would consume back.
     */
    public fun startGesture(event: BackEvent? = null): Boolean {
        cancelGesture()
        val handler = target() ?: return false
        gestureHandler = handler
        val preview = handler.preview?.let { factory -> handler.invokeWithOwner { factory() } }
        gesturePreview = preview
        if (event != null && preview != null) {
            preview.progress(clampEvent(event))
        }
        return true
    }

    /**
     * The gesture moved: delivers [event] (with progress clamped to `0f..1f`) to the active
     * preview.
     */
    public fun gestureProgress(event: BackEvent) {
        gesturePreview?.progress(clampEvent(event))
    }

    private fun clampEvent(event: BackEvent): BackEvent {
        val p = if (event.progress.isNaN()) 0f else event.progress.coerceIn(0f, 1f)
        val sp = if (event.systemProgress.isNaN()) 0f else event.systemProgress.coerceIn(0f, 1f)
        return if (p == event.progress && sp == event.systemProgress) event
        else event.copy(progress = p, systemProgress = sp)
    }

    /** The user let go without going back: the preview returns to how things were. */
    public fun cancelGesture() {
        val preview = gesturePreview
        gestureHandler = null
        gesturePreview = null
        preview?.cancel()
    }

    /**
     * The user let go and goes back: the handler handles it, as a back press, continuing from where
     * the preview left things. Without a gesture in progress this is [dispatch].
     */
    public fun commitGesture(): Boolean {
        val handler = gestureHandler ?: return dispatch()
        val preview = gesturePreview
        gestureHandler = null
        gesturePreview = null
        preview?.commit()
        handler.invokeWithOwner { handler.handle() }
        return true
    }

    private inline fun <T> Handler.invokeWithOwner(crossinline block: () -> T): T {
        val o = owner
        return if (o != null && !o.isDisposed) runWithOwner(o) { block() } else block()
    }

    private fun Handler.isLive(track: Boolean): Boolean {
        val active = owner == null || if (track) owner.active.value else owner.isActive
        val open = gate == null || if (track) gate.value else gate.peek()
        return active && open && enabled()
    }

    internal fun register(
        owner: Owner?,
        enabled: () -> Boolean,
        preview: (() -> BackPreview?)?,
        handle: () -> Unit,
    ) {
        val handler =
            Handler(owner, LocalBackLayer.current, LocalBackGate.current, enabled, preview, handle)
        handlers += handler
        version.value = version.peek() + 1
        if (owner != null) {
            onCleanup {
                if (gestureHandler === handler) cancelGesture()
                handlers.remove(handler)
                version.value = version.peek() + 1
            }
        }
    }
}

/**
 * What a back handler shows while a predictive back gesture is in progress (RFC §16,
 * NAVIGATION-MOTION.md §4.1): the screen below peeking in as the user swipes. The handler itself
 * runs only if the gesture commits.
 */
public interface BackPreview {
    /**
     * The gesture updated to [event] (progress in `0f..1f`, plus edge, touch coordinates, and
     * velocity).
     */
    public fun progress(event: BackEvent)

    /** The gesture was abandoned: return to how things were. */
    public fun cancel()

    /** The gesture commits; the handler runs right after (and continues from the preview). */
    public fun commit() {}
}

/**
 * A priority band of back handlers stacked above the base screen layer (provided via
 * [LocalBackLayer]).
 *
 * Handlers registered under a higher `order` receive back events before any handler in a lower
 * layer, regardless of registration order. Overlays create one layer per open overlay so a dialog
 * retains back precedence even if the screen underneath mounts new handlers while the dialog is
 * open.
 *
 * @param order Monotonic stacking order; higher values take precedence over lower ones (`0` is the
 *   screen's base layer).
 */
public class BackLayer(public var order: Long)

/**
 * Whether back handlers registered here may take back right now (null: always). A [NavHost] opens
 * it only for the screen in focus: a covered screen that stays visible (under a [ModalRoute], or a
 * transition that shows several layers) keeps running, but its handlers must not take a back press
 * meant for the screen on top.
 */
internal val LocalBackGate: crow.signals.Context<Read<Boolean>?> = contextOf(null)

/** The [BackLayer] handlers registered here belong to (null: the screen's, below every layer). */
public val LocalBackLayer: crow.signals.Context<BackLayer?> = contextOf(null)

/** The window's [BackDispatcher], provided by the host. */
public val LocalBack: crow.signals.Context<BackDispatcher?> = contextOf(null)

/**
 * Handles system back while [enabled] is true and the calling owner is active: registered for as
 * long as the calling owner lives. Handlers registered later (inner content) win. [enabled] is read
 * when a back press arrives, so it can read state.
 */
public fun onBack(enabled: () -> Boolean = { true }, handle: () -> Unit) {
    val dispatcher =
        LocalBack.current
            ?: throw IllegalStateException(
                "onBack needs a BackDispatcher: the host provides one (LocalBack)"
            )
    dispatcher.register(currentOwner(), enabled, preview = null, handle)
}

/**
 * Like [onBack], with a [preview] for predictive back: when a back gesture starts and this handler
 * would get it, [preview] is called and the gesture's progress drives what it returns (null: no
 * preview this time). [handle] runs only if the gesture commits, or on a plain back press.
 */
public fun onBack(
    enabled: () -> Boolean = { true },
    preview: () -> BackPreview?,
    handle: () -> Unit,
) {
    val dispatcher =
        LocalBack.current
            ?: throw IllegalStateException(
                "onBack needs a BackDispatcher: the host provides one (LocalBack)"
            )
    dispatcher.register(currentOwner(), enabled, preview, handle)
}
