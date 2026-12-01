package crow.material3

import crow.color.withAlpha
import crow.motion.Spring
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.OverlayQueueState
import crow.runtime.QueueResult
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.derived
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.style.Style
import crow.style.style
import crow.ui.Alignment
import crow.ui.AnchoredDraggableState
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.DraggableAnchors
import crow.ui.LiveRegion
import crow.ui.LocalContentColor
import crow.ui.LocalOverlay
import crow.ui.LocalTextStyle
import crow.ui.Modifier
import crow.ui.Orientation
import crow.ui.Overlay
import crow.ui.OverlayPlacement
import crow.ui.OverlayProperties
import crow.ui.Row
import crow.ui.Shape
import crow.ui.StrokeCap
import crow.ui.Text
import crow.ui.Unspecified
import crow.ui.anchoredDraggable
import crow.ui.consumeTouches
import crow.ui.contentDescription
import crow.ui.defaultMinSize
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.minimumTouchTarget
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.safeDrawingPadding
import crow.ui.semantics
import crow.ui.size
import crow.ui.timeoutScaler
import crow.ui.weight
import crow.ui.widthIn
import crow.ui.wrapContentSize
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay as coroutineDelay

/**
 * How long a snackbar stays on screen before timing out.
 *
 * Finite durations are scaled by Android's `AccessibilityManager.getRecommendedTimeoutMillis` when
 * displayed inside [SnackbarHost], honoring the user's "Time to take action" setting.
 */
public enum class SnackbarDuration {
    /** Brief display (4 seconds before accessibility scaling). */
    Short,

    /** Extended display (10 seconds before accessibility scaling). */
    Long,

    /** Stays visible until explicitly dismissed or its action is invoked. */
    Indefinite,
}

/** Outcome returned by [SnackbarHostState.showSnackbar]. */
public enum class SnackbarResult {
    /**
     * The snackbar timed out, was swiped away, closed via its dismiss icon, or dismissed
     * programmatically.
     */
    Dismissed,

    /** The snackbar's action button was tapped. */
    ActionPerformed,
}

/**
 * Immutable visual specification of a single snackbar shown through [SnackbarHostState].
 *
 * Implement this interface to attach extra domain data (such as an icon or severity) to custom
 * snackbars rendered by [SnackbarHost]'s `snackbar` slot.
 */
public interface SnackbarVisuals {
    /** Primary text explaining what happened. */
    public val message: String

    /** Optional label for an action button (for example, `"Undo"` or `"Retry"`). */
    public val actionLabel: String?

    /** Whether to display a trailing close (`×`) button to dismiss the snackbar. */
    public val withDismissAction: Boolean

    /** Display duration before automatic dismissal. */
    public val duration: SnackbarDuration
}

/**
 * Handle to a snackbar currently managed by [SnackbarHostState].
 *
 * Calling [performAction] or [dismiss] targets this specific snackbar instance, so a late tap or
 * swipe on an exiting snackbar can never dismiss the next item in the queue.
 */
public interface SnackbarData {
    /** Visual parameters for rendering this snackbar. */
    public val visuals: SnackbarVisuals

    /**
     * Completes the suspending [SnackbarHostState.showSnackbar] call with
     * [SnackbarResult.ActionPerformed].
     */
    public fun performAction()

    /**
     * Completes the suspending [SnackbarHostState.showSnackbar] call with
     * [SnackbarResult.Dismissed].
     */
    public fun dismiss()
}

private data class DefaultSnackbarVisuals(
    override val message: String,
    override val actionLabel: String?,
    override val withDismissAction: Boolean,
    override val duration: SnackbarDuration,
) : SnackbarVisuals

/**
 * State controller for [SnackbarHost], backed by a FIFO [OverlayQueueState] so at most one snackbar
 * is shown at a time.
 *
 * Construct one per screen or scaffold and pass it to [SnackbarHost]. Calling [showSnackbar]
 * suspends until the snackbar is dismissed, times out, or the caller's coroutine is cancelled.
 *
 * @param timeoutScaler optional duration scaler; when `null`, [SnackbarHost] attaches the host's
 *   accessibility timeout scaler (`androidTimeoutScaler` on Android) on mount.
 * @param delay suspension function used for timeouts; defaults to `kotlinx.coroutines.delay` and
 *   can be replaced with a virtual clock in tests.
 */
public class SnackbarHostState(
    timeoutScaler: ((duration: Duration, hasControls: Boolean) -> Duration)? = null,
    delay: suspend (Duration) -> Unit = { coroutineDelay(it) },
) {
    internal val queue: OverlayQueueState<SnackbarData> =
        OverlayQueueState(
            timeoutScaler = timeoutScaler,
            delay = delay,
        )

    /** The snackbar currently on screen, or `null` when idle. Tracked signal read. */
    public val currentSnackbarData: SnackbarData?
        get() = queue.current.value

    /**
     * Enqueues a snackbar with [message] and suspends until it finishes showing.
     *
     * Defaults to [SnackbarDuration.Short] when [actionLabel] is `null`, and
     * [SnackbarDuration.Indefinite] when an action is provided (matching Compose Material 3).
     */
    public suspend fun showSnackbar(
        message: String,
        actionLabel: String? = null,
        withDismissAction: Boolean = false,
        duration: SnackbarDuration =
            if (actionLabel == null) {
                SnackbarDuration.Short
            } else {
                SnackbarDuration.Indefinite
            },
    ): SnackbarResult =
        showSnackbar(
            DefaultSnackbarVisuals(
                message = message,
                actionLabel = actionLabel,
                withDismissAction = withDismissAction,
                duration = duration,
            )
        )

    /** Enqueues a snackbar described by [visuals] and suspends until it finishes showing. */
    public suspend fun showSnackbar(visuals: SnackbarVisuals): SnackbarResult {
        lateinit var data: SnackbarData
        data =
            object : SnackbarData {
                override val visuals: SnackbarVisuals = visuals

                override fun performAction() {
                    queue.dismiss(data, QueueResult.ActionPerformed)
                }

                override fun dismiss() {
                    queue.dismiss(data, QueueResult.Dismissed)
                }
            }
        val rawDuration: Duration? =
            when (visuals.duration) {
                SnackbarDuration.Short -> SnackbarDefaults.ShortDuration
                SnackbarDuration.Long -> SnackbarDefaults.LongDuration
                SnackbarDuration.Indefinite -> null
            }
        val hasControls = visuals.actionLabel != null || visuals.withDismissAction
        return when (queue.show(data, rawDuration, hasControls = hasControls)) {
            QueueResult.ActionPerformed -> SnackbarResult.ActionPerformed
            QueueResult.Dismissed,
            QueueResult.TimedOut -> SnackbarResult.Dismissed
        }
    }
}

/** Material 3 tokens and defaults for [Snackbar] and [SnackbarHost]. */
public object SnackbarDefaults {
    internal val ShortDuration: Duration = 4_000.milliseconds
    internal val LongDuration: Duration = 10_000.milliseconds

    /** Default container shape (`extraSmall`, 4 dp rounded corners per M3 spec). */
    public val shape: Shape
        get() = MaterialTheme.shapes.extraSmall

    /**
     * Default container color (`inverseSurface`). Read inside a tracked scope to follow theme
     * switches.
     */
    public val color: Int
        get() = MaterialTheme.colorScheme.inverseSurface

    /** Default message and icon color (`inverseOnSurface`). */
    public val contentColor: Int
        get() = MaterialTheme.colorScheme.inverseOnSurface

    /** Default action button text color (`inversePrimary`). */
    public val actionColor: Int
        get() = MaterialTheme.colorScheme.inversePrimary

    /** Default action button content color (`inversePrimary`). */
    public val actionContentColor: Int
        get() = MaterialTheme.colorScheme.inversePrimary

    /** Default close icon color (`inverseOnSurface`). */
    public val dismissActionContentColor: Int
        get() = MaterialTheme.colorScheme.inverseOnSurface

    /** Action button style inside a Material 3 [Snackbar]. */
    public val ActionButtonStyle: Style = style {
        shape(crow.ui.RoundedCornerShape(20.dp))
        padding(horizontal = 12.dp, vertical = 10.dp)
        textStyle(crow.ui.TextStyle(fontSizeSp = 14f, fontWeight = crow.ui.FontWeight.Medium))
        contentColor { MaterialTheme.colorScheme.inversePrimary }
        hovered { overlay { MaterialTheme.colorScheme.inversePrimary.withAlpha(0.08f) } }
        focused { overlay { MaterialTheme.colorScheme.inversePrimary.withAlpha(0.10f) } }
        pressed { overlay { MaterialTheme.colorScheme.inversePrimary.withAlpha(0.10f) } }
    }

    /** Dismiss icon button style inside a Material 3 [Snackbar]. */
    internal val DismissButtonStyle: Style = style {
        shape(crow.ui.RoundedCornerShape(24.dp))
        hovered { overlay { MaterialTheme.colorScheme.inverseOnSurface.withAlpha(0.08f) } }
        focused { overlay { MaterialTheme.colorScheme.inverseOnSurface.withAlpha(0.10f) } }
        pressed { overlay { MaterialTheme.colorScheme.inverseOnSurface.withAlpha(0.10f) } }
    }
}

private enum class SnackbarSwipeValue {
    DismissedStart,
    Settled,
    DismissedEnd,
}

private val SnackbarOverlayProperties: OverlayProperties =
    OverlayProperties(
        modal = false,
        dismissOnBack = false,
        dismissOnOutsideTap = false,
        consumeOutsideTaps = false,
        dismissOnEscape = false,
        tier = crow.ui.OverlayTier.ToastOrSnackbar,
    )

/**
 * Displays queued snackbars managed by [hostState] in a non-modal [Overlay] anchored at the bottom
 * of the safe drawing area (automatically rising above navigation bars and the keyboard).
 *
 * On mount, if [hostState] has no custom timeout scaler, attaches the host's accessibility timeout
 * scaler (`androidTimeoutScaler` on Android) so "Time to take action" scales finite snackbar
 * durations. Touches outside the snackbar pass through to the screen below. When [swipeToDismiss]
 * is enabled, dragging a snackbar horizontally past the threshold or flinging it dismisses it in
 * the layer phase without relayout.
 *
 * Pass extra bottom padding in [modifier] when positioning above a FAB or bottom navigation bar
 * (for example, inside a [Scaffold]).
 *
 * @param hostState [SnackbarHostState] queue driving which snackbar is shown (`@Once`).
 * @param modifier Modifier applied to the positioned snackbar wrapper (`@Once`).
 * @param swipeToDismiss Whether horizontal swipe gestures dismiss the current snackbar (`@Once`).
 * @param snackbar Renderer slot for each active [SnackbarData]; defaults to [Snackbar] (`@Once`).
 */
@Ui
public fun SnackbarHost(
    @Once hostState: SnackbarHostState,
    @Once modifier: Modifier = Modifier,
    @Once swipeToDismiss: Boolean = true,
    @Once snackbar: @Ui (SnackbarData) -> Unit = { data -> Snackbar(data) },
) {
    if (hostState.queue.timeoutScaler == null) {
        hostState.queue.timeoutScaler = timeoutScaler()
    }
    val density = displayDensity()

    // Retain the last non-null snackbar so Overlay's exit spring can animate it out cleanly.
    var displayed by signal<SnackbarData?>(null)
    renderEffect({ hostState.currentSnackbarData }) { current, _ ->
        if (current != null) {
            displayed = current
        }
    }

    Overlay(
        open = hostState.currentSnackbarData != null,
        onDismissRequest = { displayed?.dismiss() },
        properties = SnackbarOverlayProperties,
        placement = OverlayPlacement.Window,
    ) {
        val overlay = LocalOverlay.current
        Box(
            Modifier.fillMaxSize()
                .safeDrawingPadding()
                .wrapContentSize(Alignment.BottomCenter)
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .then(modifier)
        ) {
            // Keyed by SnackbarData identity so each promoted snackbar mounts with a fresh
            // AnchoredDraggableState at Settled rather than inheriting the prior item's swipe
            // offset.
            For(listOfNotNull(displayed), key = { it }) { data ->
                val swipeState =
                    AnchoredDraggableState(
                        initialValue = SnackbarSwipeValue.Settled,
                        positionalThreshold = { totalDistance -> totalDistance * 0.4f },
                        velocityThreshold = { 500f },
                        spring = Spring.Snappy,
                    )
                renderEffect({ swipeState.settledValue }) { settled, prev ->
                    if (prev != null && settled != SnackbarSwipeValue.Settled) {
                        data.dismiss()
                    }
                }
                Box(
                    Modifier.widthIn(max = 600.dp)
                        .fillMaxWidth()
                        .consumeTouches()
                        .onSizeChanged { w, _ ->
                            if (w > 0) {
                                val dist = w.toFloat()
                                swipeState.updateAnchors(
                                    DraggableAnchors {
                                        SnackbarSwipeValue.DismissedStart at -dist
                                        SnackbarSwipeValue.Settled at 0f
                                        SnackbarSwipeValue.DismissedEnd at dist
                                    }
                                )
                            }
                        }
                        .then(
                            if (swipeToDismiss) {
                                Modifier.anchoredDraggable(
                                    state = swipeState,
                                    orientation = Orientation.Horizontal,
                                    applyTranslation = false,
                                )
                            } else {
                                Modifier
                            }
                        )
                        .graphicsLayer {
                            val p = (overlay?.progress?.value ?: 1f).coerceIn(0f, 1f)
                            val dx = swipeState.offset.let { if (it.isNaN()) 0f else it }
                            val swipeFade =
                                maxOf(
                                    swipeState.progress(
                                        SnackbarSwipeValue.Settled,
                                        SnackbarSwipeValue.DismissedStart,
                                    ),
                                    swipeState.progress(
                                        SnackbarSwipeValue.Settled,
                                        SnackbarSwipeValue.DismissedEnd,
                                    ),
                                )
                            translationX = dx
                            translationY = (1f - p) * 24f * density
                            alpha = (p * (1f - swipeFade * 0.85f)).coerceIn(0f, 1f)
                        }
                ) {
                    snackbar(data)
                }
            }
        }
    }
}

/**
 * Material 3 snackbar bound to [snackbarData]: displays [SnackbarVisuals.message], an optional
 * action button wired to [SnackbarData.performAction], and an optional close icon wired to
 * [SnackbarData.dismiss].
 *
 * Marks its message container with [LiveRegion.Polite] so screen readers announce the snackbar
 * without moving accessibility focus. All color parameters are live and default to [Unspecified],
 * following [SnackbarDefaults] across in-place theme switches.
 *
 * @param snackbarData Active [SnackbarData] handle supplied by [SnackbarHost] (live).
 * @param modifier Modifier applied to the snackbar [Surface] (`@Once`).
 * @param actionOnNewLine Places the action button on a second line below the message when `true`
 *   (`@Once`).
 * @param shape Container shape; defaults to [SnackbarDefaults.shape] (`@Once`).
 * @param containerColor Container ARGB color, or [Unspecified] for `inverseSurface` (live).
 * @param contentColor Message ARGB color, or [Unspecified] for `inverseOnSurface` (live).
 * @param actionColor Action button text ARGB color override (takes precedence over
 *   [actionContentColor]) (live).
 * @param actionContentColor Action slot [LocalContentColor] ARGB color, or [Unspecified] for
 *   `inversePrimary` (live).
 * @param dismissActionContentColor Close icon ARGB color, or [Unspecified] for `inverseOnSurface`
 *   (live).
 */
@Ui
public fun Snackbar(
    snackbarData: SnackbarData,
    @Once modifier: Modifier = Modifier,
    @Once actionOnNewLine: Boolean = false,
    @Once shape: Shape = SnackbarDefaults.shape,
    containerColor: Int = Unspecified,
    contentColor: Int = Unspecified,
    actionColor: Int = Unspecified,
    actionContentColor: Int = Unspecified,
    dismissActionContentColor: Int = Unspecified,
) {
    val actionLabel by { snackbarData.visuals.actionLabel }
    val withDismiss by { snackbarData.visuals.withDismissAction }
    val resolvedActionColor by {
        when {
            actionColor != Unspecified -> actionColor
            actionContentColor != Unspecified -> actionContentColor
            else -> MaterialTheme.colorScheme.inversePrimary
        }
    }
    val resolvedDismissColor by {
        if (dismissActionContentColor != Unspecified) {
            dismissActionContentColor
        } else {
            MaterialTheme.colorScheme.inverseOnSurface
        }
    }

    SnackbarLayout(
        modifier = modifier,
        action = {
            if (actionLabel != null) {
                ButtonBase(
                    onClick = { snackbarData.performAction() },
                    modifier = Modifier.minimumTouchTarget(),
                    style = SnackbarDefaults.ActionButtonStyle,
                ) {
                    Text(
                        actionLabel ?: "",
                        color = resolvedActionColor,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        },
        dismissAction = {
            if (withDismiss) {
                SnackbarDismissButton(
                    color = resolvedDismissColor,
                    onClick = { snackbarData.dismiss() },
                )
            }
        },
        hasAction = { actionLabel != null },
        hasDismissAction = { withDismiss },
        actionOnNewLine = actionOnNewLine,
        shape = shape,
        containerColor = containerColor,
        contentColor = contentColor,
        actionContentColor = actionContentColor,
        dismissActionContentColor = dismissActionContentColor,
    ) {
        Text(
            snackbarData.visuals.message,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/**
 * Low-level Material 3 snackbar container with explicit [content], [action], and [dismissAction]
 * slots.
 *
 * Uses `inverseSurface` / `inverseOnSurface`, 4 dp rounded corners (`extraSmall`), 6 dp shadow
 * elevation, a 48 dp minimum height (68 dp when [actionOnNewLine] is `true` and [action] is
 * non-null), and a polite accessibility live region ([LiveRegion.Polite]) on the message container.
 *
 * @param modifier Modifier applied to the snackbar [Surface] (`@Once`).
 * @param action Optional action button slot (`@Once`).
 * @param dismissAction Optional dismiss icon slot (`@Once`).
 * @param actionOnNewLine Places [action] on a second line below [content] when `true` (`@Once`).
 * @param shape Container shape; defaults to [SnackbarDefaults.shape] (`@Once`).
 * @param containerColor Container ARGB color, or [Unspecified] for `inverseSurface` (live).
 * @param contentColor Message ARGB color, or [Unspecified] for `inverseOnSurface` (live).
 * @param actionContentColor Action slot [LocalContentColor] ARGB color, or [Unspecified] for
 *   `inversePrimary` (live).
 * @param dismissActionContentColor Dismiss slot [LocalContentColor] ARGB color, or [Unspecified]
 *   for `inverseOnSurface` (live).
 * @param content Message content slot styled with `MaterialTheme.typography.bodyMedium`.
 */
@Ui
public fun Snackbar(
    @Once modifier: Modifier = Modifier,
    @Once action: (@Ui () -> Unit)? = null,
    @Once dismissAction: (@Ui () -> Unit)? = null,
    @Once actionOnNewLine: Boolean = false,
    @Once shape: Shape = SnackbarDefaults.shape,
    containerColor: Int = Unspecified,
    contentColor: Int = Unspecified,
    actionContentColor: Int = Unspecified,
    dismissActionContentColor: Int = Unspecified,
    content: @Ui () -> Unit,
) {
    SnackbarLayout(
        modifier = modifier,
        action = action,
        dismissAction = dismissAction,
        hasAction = { action != null },
        hasDismissAction = { dismissAction != null },
        actionOnNewLine = actionOnNewLine,
        shape = shape,
        containerColor = containerColor,
        contentColor = contentColor,
        actionContentColor = actionContentColor,
        dismissActionContentColor = dismissActionContentColor,
        content = content,
    )
}

@Ui
private fun SnackbarLayout(
    @Once modifier: Modifier,
    @Once action: (@Ui () -> Unit)?,
    @Once dismissAction: (@Ui () -> Unit)?,
    @Once hasAction: () -> Boolean,
    @Once hasDismissAction: () -> Boolean,
    @Once actionOnNewLine: Boolean,
    @Once shape: Shape,
    containerColor: Int,
    contentColor: Int,
    actionContentColor: Int,
    dismissActionContentColor: Int,
    content: @Ui () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val bg by { if (containerColor == Unspecified) scheme.inverseSurface else containerColor }
    val fg by { if (contentColor == Unspecified) scheme.inverseOnSurface else contentColor }
    val actFg: Read<Int> = derived {
        if (actionContentColor == Unspecified) scheme.inversePrimary else actionContentColor
    }
    val dismissFg: Read<Int> = derived {
        if (dismissActionContentColor == Unspecified) scheme.inverseOnSurface
        else dismissActionContentColor
    }
    val twoLine = derived { actionOnNewLine && hasAction() }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = bg,
        contentColor = fg,
        shadowElevation = 6.dp,
    ) {
        LocalTextStyle(typography.bodyMedium) {
            if (twoLine.value) {
                Column(
                    Modifier.fillMaxWidth()
                        .defaultMinSize(minHeight = 68.dp)
                        .padding(start = 16.dp, top = 14.dp, end = 8.dp, bottom = 6.dp)
                ) {
                    Box(
                        Modifier.fillMaxWidth().padding(end = 8.dp, bottom = 8.dp).semantics(
                            mergeDescendants = true
                        ) {
                            liveRegion = LiveRegion.Polite
                        }
                    ) {
                        content()
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (action != null) {
                            LocalContentColor(actFg) { action() }
                        }
                        if (dismissAction != null && hasDismissAction()) {
                            LocalContentColor(dismissFg) { dismissAction() }
                        }
                    }
                }
            } else {
                Row(
                    Modifier.fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .padding(
                            start = 16.dp,
                            top = 6.dp,
                            end = 8.dp,
                            bottom = 6.dp,
                        ),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.weight(1f)
                            .padding(end = 8.dp, top = 8.dp, bottom = 8.dp)
                            .semantics(mergeDescendants = true) { liveRegion = LiveRegion.Polite }
                    ) {
                        content()
                    }
                    if (hasAction() || hasDismissAction()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (action != null && hasAction()) {
                                LocalContentColor(actFg) { action() }
                            }
                            if (dismissAction != null && hasDismissAction()) {
                                LocalContentColor(dismissFg) { dismissAction() }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Ui
private fun SnackbarDismissButton(
    color: Int,
    @Once onClick: () -> Unit,
) {
    ButtonBase(
        onClick = onClick,
        style = SnackbarDefaults.DismissButtonStyle,
        modifier =
            Modifier.size(48.dp).contentDescription("Dismiss").drawBehind {
                val cx = width * 0.5f
                val cy = height * 0.5f
                val half = 6.dp.toPx()
                val stroke = 2.dp.toPx()
                drawLine(color, cx - half, cy - half, cx + half, cy + half, stroke, StrokeCap.Round)
                drawLine(color, cx + half, cy - half, cx - half, cy + half, stroke, StrokeCap.Round)
            },
    ) {}
}
