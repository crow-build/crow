package crow.ui

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Lane
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.onCleanup
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * State holder for [TooltipBase] and [Modifier.tooltipTrigger] (RFC §13.1).
 *
 * [isVisible] is backed by an immediate-lane signal so showing or hiding a tooltip is never held
 * behind an async transition and updates cleanly from input and timer callbacks on the UI thread.
 * Calling [show] reveals the tooltip and, unless `persistent` or [isPersistent] is `true`,
 * schedules automatic dismissal on the main looper after `timeout` scaled by `timeoutScaler` (which
 * delegates to the host accessibility timeout scaler when created via [tooltipState] or attached by
 * [TooltipBase]).
 *
 * @param initialVisible Whether the tooltip starts visible.
 * @param timeout Base auto-dismiss duration for non-persistent [show] calls (such as long press).
 * @param timeoutScaler Optional duration scaler (for example, `androidTimeoutScaler` or a test
 *   override); when `null`, [TooltipBase] attaches the host's [timeoutScaler] on mount.
 * @param hasControls Whether the tooltip contains interactive controls (passed to `timeoutScaler`
 *   so Android's "Time to take action" accessibility setting extends the timeout when appropriate).
 */
public class TooltipState(
    initialVisible: Boolean = false,
    public val timeout: Duration = DEFAULT_TIMEOUT,
    timeoutScaler: ((duration: Duration, hasControls: Boolean) -> Duration)? = null,
    /**
     * Whether the tooltip contains interactive controls (forwarded to `timeoutScaler` so Android's
     * "Time to take action" accessibility setting extends the timeout). Mutable so components like
     * rich tooltips can enable it without replacing `timeoutScaler`.
     */
    public var hasControls: Boolean = false,
) {
    private val visibleSignal = externalSignal(initialVisible, lane = Lane.Immediate)
    private var cancelAutoDismiss: (() -> Unit)? = null

    /**
     * When `true`, even non-persistent [show] calls (such as long-press) stay visible until
     * [dismiss] is called. Configured automatically by `TooltipBase(persistent = true)`.
     */
    public var isPersistent: Boolean = false

    /**
     * Optional platform timeout scaler; defaults to the host's [timeoutScaler] when created via
     * [tooltipState] or attached by [TooltipBase].
     */
    public var timeoutScaler: ((duration: Duration, hasControls: Boolean) -> Duration)? =
        timeoutScaler

    /** Whether the tooltip is currently visible. Tracked. */
    public val isVisible: Boolean
        get() = visibleSignal.value

    /**
     * Shows the tooltip on the UI thread. When [persistent] and [isPersistent] are both `false`
     * (the default, used by long-press and programmatic triggers), schedules auto-dismissal after
     * [TooltipState.timeout] scaled by [TooltipState.timeoutScaler]; otherwise the tooltip remains
     * visible until [dismiss] is called.
     */
    public fun show(persistent: Boolean = false) {
        cancelPendingTimeout()
        if (!persistent && !isPersistent) {
            val effective = timeoutScaler?.invoke(timeout, hasControls) ?: timeout
            if (effective <= Duration.ZERO) {
                if (visibleSignal.peek()) visibleSignal.value = false
                return
            }
            visibleSignal.value = true
            if (effective.isFinite()) {
                cancelAutoDismiss =
                    UiThread.postDelayed(effective.inWholeMilliseconds) {
                        cancelAutoDismiss = null
                        dismiss()
                        flush()
                    }
            }
        } else {
            visibleSignal.value = true
        }
    }

    /** Hides the tooltip and cancels any pending auto-dismiss timer. */
    public fun dismiss() {
        cancelPendingTimeout()
        if (visibleSignal.peek()) visibleSignal.value = false
    }

    internal fun cancelPendingTimeout() {
        cancelAutoDismiss?.invoke()
        cancelAutoDismiss = null
    }

    /** Constants for [TooltipState]. */
    public companion object {
        /** Default base duration before a non-persistent tooltip auto-dismisses. */
        public val DEFAULT_TIMEOUT: Duration = 1500.milliseconds
    }
}

/**
 * Creates a [TooltipState] configured with Android's accessibility timeout scaler from the host's
 * application context.
 */
@Ui
public fun tooltipState(
    initialVisible: Boolean = false,
    timeout: Duration = TooltipState.DEFAULT_TIMEOUT,
    hasControls: Boolean = false,
): TooltipState =
    TooltipState(
        initialVisible = initialVisible,
        timeout = timeout,
        timeoutScaler = timeoutScaler(),
        hasControls = hasControls,
    )

/**
 * Wires long press, pointer hover, and keyboard focus on this node to [state] (any node: a control,
 * or a plain icon, which then takes keyboard focus):
 * - **Long press** calls [TooltipState.show] with its accessibility-scaled auto-dismiss timeout.
 * - **Hover enter / exit** shows the tooltip persistently while hovered and hides it on exit
 *   (unless still keyboard-focused).
 * - **Keyboard focus** (focus-visible traversal) shows the tooltip persistently while focused and
 *   hides it when focus leaves (unless still hovered).
 *
 * Built strictly from public additive modifiers ([Modifier.onLongPress], [Modifier.focusable],
 * [Modifier.onHoverChanged], [Modifier.onFocusVisibleChanged], and [Modifier.custom]) so it never
 * detaches a control's own [crow.style.Interaction] or makes a plain icon clickable.
 */
public fun Modifier.tooltipTrigger(state: TooltipState): Modifier = custom {
    var hovered = false
    var keyboardFocused = false
    apply(
        Modifier.onLongPress { state.show(persistent = false) }
            // Keyboard users reach the tooltip by focusing its trigger, so a plain icon takes focus
            // too.
            .focusable()
            .onHoverChanged { isHovered ->
                if (isHovered == hovered) return@onHoverChanged
                hovered = isHovered
                if (isHovered) {
                    state.show(persistent = true)
                } else if (!keyboardFocused) {
                    state.dismiss()
                }
            }
            .onFocusVisibleChanged { active ->
                if (active == keyboardFocused) return@onFocusVisibleChanged
                keyboardFocused = active
                if (active) {
                    state.show(persistent = true)
                } else if (!hovered) {
                    state.dismiss()
                }
            }
    )
    onDetach {
        if (hovered || keyboardFocused) {
            hovered = false
            keyboardFocused = false
            state.dismiss()
        }
        state.cancelPendingTimeout()
    }
}

/**
 * Headless tooltip overlay (RFC §13.1): displays [content] anchored to [anchor] while [state] is
 * visible, positioned above the anchor and centered horizontally by default (flipping below when
 * room is insufficient).
 *
 * Built on [PopupBase] with non-modal properties: outside taps dismiss the tooltip while still
 * reaching content underneath (`consumeOutsideTaps = false`), back/Escape dismiss it, and focus is
 * left undisturbed ([FocusPolicy.None]). Attach [Modifier.anchor] and [Modifier.tooltipTrigger] to
 * the anchor node.
 *
 * All parameters are `@Once` and read at mount on the UI thread. When [persistent] or [hasControls]
 * is `true`, updates [TooltipState.isPersistent] / [TooltipState.hasControls] for the lifetime of
 * this component and restores their prior values (and cancels any pending timeout) on owner
 * cleanup.
 */
@Ui
public fun TooltipBase(
    @Once state: TooltipState,
    @Once anchor: AnchorRef,
    @Once side: PopupSide = PopupSide.Above,
    @Once alignment: PopupAlignment = PopupAlignment.Center,
    @Once gap: Dp = 4.dp,
    @Once paneTitle: String? = null,
    @Once persistent: Boolean = false,
    @Once hasControls: Boolean = false,
    @Once content: @Ui () -> Unit,
) {
    if (state.timeoutScaler == null) state.timeoutScaler = timeoutScaler()
    val previousPersistent = state.isPersistent
    val previousHasControls = state.hasControls
    if (persistent) state.isPersistent = true
    if (hasControls) state.hasControls = true
    onCleanup {
        state.isPersistent = previousPersistent
        state.hasControls = previousHasControls
        state.cancelPendingTimeout()
    }
    PopupBase(
        open = state.isVisible,
        anchor = anchor,
        onDismissRequest = { state.dismiss() },
        side = side,
        alignment = alignment,
        gap = gap,
        properties =
            OverlayProperties(
                modal = false,
                dismissOnBack = true,
                dismissOnOutsideTap = true,
                consumeOutsideTaps = false,
                dismissOnEscape = true,
                focusPolicy = FocusPolicy.None,
                paneTitle = paneTitle,
                tier = OverlayTier.BalloonOrTooltip,
            ),
        content = content,
    )
}
