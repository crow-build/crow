package crow.material3

import crow.color.withAlpha
import crow.motion.Spring
import crow.motion.animateFloat
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.OverlayQueueState
import crow.runtime.QueueResult
import crow.runtime.Ui
import crow.signals.Lane
import crow.signals.Read
import crow.signals.externalSignal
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
import crow.ui.LocalOverlay
import crow.ui.Modifier
import crow.ui.Orientation
import crow.ui.Overlay
import crow.ui.OverlayPlacement
import crow.ui.OverlayProperties
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Shape
import crow.ui.StrokeCap
import crow.ui.Text
import crow.ui.Unspecified
import crow.ui.anchoredDraggable
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.consumeTouches
import crow.ui.contentDescription
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.minimumTouchTarget
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.safeDrawingPadding
import crow.ui.semantics
import crow.ui.size
import crow.ui.timeoutScaler
import crow.ui.weight
import crow.ui.width
import crow.ui.widthIn
import crow.ui.wrapContentSize
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay as coroutineDelay

/**
 * How long an in-app notification banner stays on screen before automatically dismissing.
 *
 * Finite durations are scaled by Android's `AccessibilityManager.getRecommendedTimeoutMillis` when
 * displayed inside [NotificationBannerHost].
 */
public enum class NotificationBannerDuration {
    /** Brief display (4 seconds before accessibility scaling). */
    Short,

    /** Extended display (8 seconds before accessibility scaling). */
    Long,

    /** Stays visible until swiped up, dismissed, or actioned. */
    Indefinite,
}

/** Outcome returned by [NotificationBannerHostState.showBanner]. */
public enum class NotificationBannerResult {
    /** Dismissed by timeout, swipe-up, close button, or programmatic dismissal. */
    Dismissed,

    /** The banner's action button was tapped. */
    ActionPerformed,
}

/**
 * Immutable content of an in-app notification banner shown by [NotificationBannerHostState].
 *
 * [NotificationBannerVisuals.detail] is revealed when the user taps the banner (or stack) to expand
 * it.
 */
public interface NotificationBannerVisuals {
    /** Short headline shown in both collapsed and expanded states. */
    public val title: String

    /** Optional supporting line shown below [NotificationBannerVisuals.title]. */
    public val message: String?

    /** Optional extended body revealed when the banner is expanded on tap. */
    public val detail: String?

    /** Optional primary action button label (for example, `"Open"` or `"Reply"`). */
    public val actionLabel: String?

    /** Display duration before automatic dismissal. */
    public val duration: NotificationBannerDuration
}

/**
 * Handle to an active notification banner managed by [NotificationBannerHostState].
 *
 * Calling [NotificationBannerData.performAction] or [NotificationBannerData.dismiss] targets this
 * specific banner entry only.
 */
public interface NotificationBannerData {
    /** Unique monotonic identifier used as the keyed identity in the banner stack. */
    public val id: Long

    /** Visual parameters for rendering this banner. */
    public val visuals: NotificationBannerVisuals

    /**
     * Completes the suspending [NotificationBannerHostState.showBanner] call with
     * [NotificationBannerResult.ActionPerformed].
     */
    public fun performAction()

    /**
     * Completes the suspending [NotificationBannerHostState.showBanner] call with
     * [NotificationBannerResult.Dismissed].
     */
    public fun dismiss()
}

private data class DefaultNotificationBannerVisuals(
    override val title: String,
    override val message: String?,
    override val detail: String?,
    override val actionLabel: String?,
    override val duration: NotificationBannerDuration,
) : NotificationBannerVisuals

/**
 * State controller for [NotificationBannerHost], stacking active in-app notifications with the
 * newest on top (up to `maxVisible`, defaulting to 3).
 *
 * Each banner's lifecycle, accessibility-scaled timeout, and coroutine cancellation are backed by
 * [OverlayQueueState] so banners share the exact timeout and cancellation guarantees of
 * [SnackbarHostState] while allowing multiple concurrent notifications to stack visually. Active
 * banners are published on [Lane.Immediate] so notifications are never held back by navigation or
 * resource transitions.
 *
 * @property maxVisible Maximum number of banners rendered simultaneously (at least 1).
 * @param maxVisible Maximum number of banners rendered simultaneously (must be at least 1; defaults
 *   to 3).
 * @param timeoutScaler Optional duration scaler; when `null`, [NotificationBannerHost] attaches the
 *   host's accessibility timeout scaler (`androidTimeoutScaler` on Android) on mount.
 * @param delay Suspension function used for timeouts; defaults to `kotlinx.coroutines.delay` and
 *   can be replaced with a virtual clock in tests.
 */
public class NotificationBannerHostState(
    public val maxVisible: Int = NotificationBannerDefaults.MaxVisible,
    timeoutScaler: ((duration: Duration, hasControls: Boolean) -> Duration)? = null,
    private val delay: suspend (Duration) -> Unit = { coroutineDelay(it) },
) {
    init {
        require(maxVisible >= 1) { "maxVisible must be at least 1, was $maxVisible" }
    }

    internal var timeoutScaler: ((duration: Duration, hasControls: Boolean) -> Duration)? =
        timeoutScaler

    // Immediate lane so notifications are never held back by navigation/resource transitions;
    // external so actions can post banners even on failure.
    private val _banners =
        externalSignal<List<NotificationBannerData>>(emptyList(), lane = Lane.Immediate)
    private val entryQueues = HashMap<Long, OverlayQueueState<NotificationBannerData>>()
    private var nextId = 1L

    /** All active banners, ordered newest first (index 0 is on top). */
    public val banners: Read<List<NotificationBannerData>>
        get() = _banners

    /** The up-to-`maxVisible` banners currently displayed, newest first. Tracked signal read. */
    public val visibleBanners: List<NotificationBannerData>
        get() = _banners.value.take(maxVisible)

    /** Whether the banner stack is expanded (toggled when the user taps a banner). */
    public var isExpanded: Boolean by signal(false)
        private set

    /** Toggles [isExpanded] between stacked (collapsed) and expanded states. */
    public fun toggleExpanded() {
        if (_banners.peek().isNotEmpty()) {
            isExpanded = !isExpanded
        }
    }

    /** Collapses an expanded banner stack back into its stacked presentation. */
    public fun collapse() {
        isExpanded = false
    }

    /**
     * Shows an in-app notification banner at the top of the stack and suspends until it is
     * dismissed, times out, or its caller's coroutine is cancelled.
     */
    public suspend fun showBanner(
        title: String,
        message: String? = null,
        detail: String? = null,
        actionLabel: String? = null,
        duration: NotificationBannerDuration = NotificationBannerDuration.Short,
    ): NotificationBannerResult =
        showBanner(
            DefaultNotificationBannerVisuals(
                title = title,
                message = message,
                detail = detail,
                actionLabel = actionLabel,
                duration = duration,
            )
        )

    /**
     * Shows an in-app notification banner described by [visuals] and suspends until it finishes.
     */
    public suspend fun showBanner(visuals: NotificationBannerVisuals): NotificationBannerResult {
        val entryQueue =
            OverlayQueueState<NotificationBannerData>(
                timeoutScaler = timeoutScaler,
                delay = delay,
            )
        val entryId = nextId++
        lateinit var data: NotificationBannerData
        data =
            object : NotificationBannerData {
                override val id: Long = entryId
                override val visuals: NotificationBannerVisuals = visuals

                override fun performAction() {
                    entryQueue.dismiss(data, QueueResult.ActionPerformed)
                }

                override fun dismiss() {
                    entryQueue.dismiss(data, QueueResult.Dismissed)
                }
            }
        entryQueues[entryId] = entryQueue
        // Newest on top (index 0).
        _banners.value = listOf(data) + _banners.peek()
        val rawDuration: Duration? =
            when (visuals.duration) {
                NotificationBannerDuration.Short -> NotificationBannerDefaults.ShortDuration
                NotificationBannerDuration.Long -> NotificationBannerDefaults.LongDuration
                NotificationBannerDuration.Indefinite -> null
            }
        val hasControls = visuals.actionLabel != null || visuals.detail != null
        return try {
            when (entryQueue.show(data, rawDuration, hasControls = hasControls)) {
                QueueResult.ActionPerformed -> NotificationBannerResult.ActionPerformed
                QueueResult.Dismissed,
                QueueResult.TimedOut -> NotificationBannerResult.Dismissed
            }
        } finally {
            entryQueues.remove(entryId)
            val remaining = _banners.peek().filterNot { it.id == entryId }
            _banners.value = remaining
            if (remaining.isEmpty()) {
                isExpanded = false
            }
        }
    }

    /** Dismisses every currently active notification banner. */
    public fun dismissAll() {
        val snapshot = entryQueues.values.toList()
        for (entryQueue in snapshot) {
            entryQueue.dismiss(QueueResult.Dismissed)
        }
    }
}

/** Material 3 tokens and defaults for [NotificationBanner] and [NotificationBannerHost]. */
public object NotificationBannerDefaults {
    /** Maximum number of banners stacked visually at once. */
    public const val MaxVisible: Int = 3

    internal val ShortDuration: Duration = 4_000.milliseconds
    internal val LongDuration: Duration = 8_000.milliseconds

    /** Default banner shape (`large`, 16 dp rounded corners). */
    public val shape: Shape
        get() = MaterialTheme.shapes.large

    /** Default banner container color (`surfaceContainerHigh`). */
    public val containerColor: Int
        get() = MaterialTheme.colorScheme.surfaceContainerHigh

    /** Default banner title and icon color (`onSurface`). */
    public val contentColor: Int
        get() = MaterialTheme.colorScheme.onSurface

    /** Default banner supporting text color (`onSurfaceVariant`). */
    public val secondaryContentColor: Int
        get() = MaterialTheme.colorScheme.onSurfaceVariant

    /** Default banner action text color (`primary`). */
    public val actionColor: Int
        get() = MaterialTheme.colorScheme.primary

    /** Action button style inside a [NotificationBanner]. */
    public val ActionButtonStyle: Style = style {
        shape(RoundedCornerShape(20.dp))
        padding(horizontal = 12.dp, vertical = 6.dp)
        textStyle(crow.ui.TextStyle(fontSizeSp = 14f, fontWeight = crow.ui.FontWeight.Medium))
        contentColor { MaterialTheme.colorScheme.primary }
        hovered { overlay { MaterialTheme.colorScheme.primary.withAlpha(0.08f) } }
        focused { overlay { MaterialTheme.colorScheme.primary.withAlpha(0.10f) } }
        pressed { overlay { MaterialTheme.colorScheme.primary.withAlpha(0.10f) } }
    }

    internal val DismissButtonStyle: Style = style {
        shape(RoundedCornerShape(18.dp))
        hovered { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.08f) } }
        focused { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
        pressed { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
    }
}

private enum class BannerSwipeValue {
    Dismissed,
    Settled,
}

private val BannerOverlayProperties: OverlayProperties =
    OverlayProperties(
        modal = false,
        dismissOnBack = false,
        dismissOnOutsideTap = false,
        consumeOutsideTaps = false,
        dismissOnEscape = false,
        tier = crow.ui.OverlayTier.ToastOrSnackbar,
    )

/**
 * Displays stacking in-app notification banners managed by [hostState] in a non-modal [Overlay]
 * anchored at the top of the safe drawing area (below the status bar and display cutout).
 *
 * Up to `maxVisible` (default 3) banners stack with the newest on top. On mount, if [hostState] has
 * no custom timeout scaler, attaches the host's accessibility timeout scaler
 * (`androidTimeoutScaler` on Android) so accessibility timeout settings apply automatically.
 * Tapping a banner expands the stack (and reveals any [NotificationBannerVisuals.detail]) into a
 * vertical list; tapping again collapses it. Swiping a banner upward dismisses it with velocity
 * handoff in the layer phase. Touches outside the banners pass straight through to the app below.
 *
 * @param hostState [NotificationBannerHostState] managing active banners and expand state
 *   (`@Once`).
 * @param modifier Modifier applied to the positioned banner wrapper (`@Once`).
 * @param swipeToDismiss Whether upward swipe gestures dismiss individual banners (`@Once`).
 * @param banner Renderer slot for each visible banner (`@Once`).
 */
@Ui
public fun NotificationBannerHost(
    @Once hostState: NotificationBannerHostState,
    @Once modifier: Modifier = Modifier,
    @Once swipeToDismiss: Boolean = true,
    @Once
    banner:
        @Ui
        (
            data: NotificationBannerData,
            expanded: Boolean,
            stackCount: Int,
            onTap: () -> Unit,
        ) -> Unit =
        { data, expanded, stackCount, onTap ->
            NotificationBanner(
                bannerData = data,
                expanded = expanded,
                stackCount = stackCount,
                onTap = onTap,
            )
        },
) {
    if (hostState.timeoutScaler == null) {
        hostState.timeoutScaler = timeoutScaler()
    }
    val density = displayDensity()

    // Keep the last non-empty visible slice during Overlay's exit spring so the final banner
    // slides and fades out smoothly rather than vanishing immediately.
    var displayed by signal<List<NotificationBannerData>>(emptyList())
    renderEffect({ hostState.visibleBanners }) { visible, _ ->
        if (visible.isNotEmpty()) {
            displayed = visible
        }
    }

    Overlay(
        open = hostState.banners.value.isNotEmpty(),
        onDismissRequest = { hostState.dismissAll() },
        properties = BannerOverlayProperties,
        placement = OverlayPlacement.Window,
    ) {
        val overlay = LocalOverlay.current
        val scheme = MaterialTheme.colorScheme
        Box(
            Modifier.fillMaxSize()
                .safeDrawingPadding()
                .wrapContentSize(Alignment.TopCenter)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .then(modifier)
        ) {
            Box(
                Modifier.widthIn(max = 560.dp).fillMaxWidth().graphicsLayer {
                    val p = (overlay?.progress?.value ?: 1f).coerceIn(0f, 1f)
                    translationY = -(1f - p) * 32f * density
                    alpha = p
                }
            ) {
                if (hostState.isExpanded) {
                    Column(Modifier.fillMaxWidth()) {
                        For(displayed, key = { it.id }) { data ->
                            Box(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                                SwipeableBannerItem(
                                    data = data,
                                    depth = 0,
                                    density = density,
                                    swipeToDismiss = swipeToDismiss,
                                ) {
                                    banner(data, true, 1) { hostState.toggleExpanded() }
                                }
                            }
                        }
                        if (hostState.banners.value.size > hostState.maxVisible) {
                            val overflow by { hostState.banners.value.size - hostState.maxVisible }
                            Row(
                                Modifier.fillMaxWidth().padding(top = 2.dp),
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = scheme.surfaceContainerHighest,
                                    contentColor = scheme.onSurfaceVariant,
                                    shadowElevation = 2.dp,
                                    modifier =
                                        Modifier.consumeTouches().clickable {
                                            hostState.dismissAll()
                                        },
                                ) {
                                    Text(
                                        "+$overflow more · Clear all",
                                        style = MaterialTheme.typography.labelMedium,
                                        modifier =
                                            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }
                    }
                } else {
                    // Draw back-to-front (oldest first, newest last) so index 0 sits on top
                    // and receives taps and vertical swipe gestures first.
                    Box(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
                        For(displayed.asReversed(), key = { it.id }) { data ->
                            val depth by {
                                displayed.indexOfFirst { it.id == data.id }.coerceAtLeast(0)
                            }
                            val stackCount by {
                                if (depth == 0) hostState.banners.value.size else 1
                            }
                            SwipeableBannerItem(
                                data = data,
                                depth = depth,
                                density = density,
                                swipeToDismiss = swipeToDismiss,
                            ) {
                                banner(data, false, stackCount) { hostState.toggleExpanded() }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Ui
private fun SwipeableBannerItem(
    data: NotificationBannerData,
    depth: Int,
    @Once density: Float,
    @Once swipeToDismiss: Boolean,
    content: @Ui () -> Unit,
) {
    val swipeState =
        AnchoredDraggableState(
            initialValue = BannerSwipeValue.Settled,
            positionalThreshold = { totalDistance -> totalDistance * 0.35f },
            velocityThreshold = { 450f },
            spring = Spring.Snappy,
        )
    renderEffect({ swipeState.settledValue }) { settled, prev ->
        if (prev != null && settled == BannerSwipeValue.Dismissed) {
            data.dismiss()
        }
    }

    val animatedDepth = animateFloat(spring = Spring.Default) { depth.toFloat() }

    Box(
        Modifier.fillMaxWidth()
            .consumeTouches()
            .onSizeChanged { _, h ->
                if (h > 0) {
                    val dismissDistance = maxOf(h.toFloat(), 72f * density)
                    swipeState.updateAnchors(
                        DraggableAnchors {
                            BannerSwipeValue.Dismissed at -dismissDistance
                            BannerSwipeValue.Settled at 0f
                        }
                    )
                }
            }
            .then(
                if (swipeToDismiss) {
                    Modifier.anchoredDraggable(
                        state = swipeState,
                        orientation = Orientation.Vertical,
                        applyTranslation = false,
                    )
                } else {
                    Modifier
                }
            )
            .graphicsLayer {
                val d = animatedDepth.value.coerceAtLeast(0f)
                val dy = swipeState.offset.let { if (it.isNaN()) 0f else it }
                val swipeProgress =
                    swipeState.progress(BannerSwipeValue.Settled, BannerSwipeValue.Dismissed)
                val stackScale = (1f - d * 0.045f).coerceAtLeast(0.85f)
                val stackAlpha = (1f - d * 0.14f).coerceAtLeast(0.68f)
                translationY = dy + d * 10f * density
                scaleX = stackScale
                scaleY = stackScale
                alpha = (stackAlpha * (1f - swipeProgress * 0.85f)).coerceIn(0f, 1f)
            }
    ) {
        content()
    }
}

/**
 * Material 3 in-app notification banner card rendered inside [NotificationBannerHost].
 *
 * Displays a leading accent indicator, [NotificationBannerVisuals.title], optional
 * [NotificationBannerVisuals.message], an optional stack count badge when [stackCount] > 1 and
 * collapsed, an optional [NotificationBannerVisuals.detail] section when [expanded] is `true`, an
 * optional action button, and a close button. Marks itself with [LiveRegion.Polite] and a
 * collapsed/expanded `stateDescription` so screen readers announce incoming notifications without
 * interrupting speech or moving focus.
 *
 * @param bannerData Active [NotificationBannerData] handle (live).
 * @param expanded Whether the banner is expanded to reveal [NotificationBannerVisuals.detail]
 *   (live).
 * @param stackCount Total number of stacked banners when collapsed; shows `+N` badge when `> 1`
 *   (live).
 * @param onTap Invoked when the banner card is tapped (`@Once`).
 * @param modifier Modifier applied to the banner [Surface] (`@Once`).
 * @param shape Container shape; defaults to [NotificationBannerDefaults.shape] (`@Once`).
 * @param containerColor Container ARGB color, or [Unspecified] for `surfaceContainerHigh` (live).
 * @param contentColor Primary text ARGB color, or [Unspecified] for `onSurface` (live).
 * @param actionColor Action button text ARGB color, or [Unspecified] for `primary` (live).
 */
@Ui
public fun NotificationBanner(
    bannerData: NotificationBannerData,
    expanded: Boolean = false,
    stackCount: Int = 1,
    @Once onTap: () -> Unit = {},
    @Once modifier: Modifier = Modifier,
    @Once shape: Shape = NotificationBannerDefaults.shape,
    containerColor: Int = Unspecified,
    contentColor: Int = Unspecified,
    actionColor: Int = Unspecified,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val bg by { if (containerColor == Unspecified) scheme.surfaceContainerHigh else containerColor }
    val fg by { if (contentColor == Unspecified) scheme.onSurface else contentColor }
    val secondaryFg by { scheme.onSurfaceVariant }
    val resolvedActionFg by { if (actionColor == Unspecified) scheme.primary else actionColor }
    val message by { bannerData.visuals.message }
    val detail by { bannerData.visuals.detail }
    val actionLabel by { bannerData.visuals.actionLabel }

    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .border(1.dp, scheme.outlineVariant, shape)
                .clickable { onTap() }
                .semantics(mergeDescendants = true) {
                    liveRegion = LiveRegion.Polite
                    stateDescription { if (expanded) "Expanded" else "Collapsed" }
                },
        shape = shape,
        color = bg,
        contentColor = fg,
        shadowElevation = 6.dp,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(start = 14.dp, top = 12.dp, end = 8.dp, bottom = 8.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.padding(end = 10.dp)
                            .size(10.dp)
                            .background(scheme.primary, RoundedCornerShape(5.dp))
                    )
                    Column(Modifier.weight(1f)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                bannerData.visuals.title,
                                style = typography.titleMedium,
                                color = fg,
                                modifier = Modifier.weight(1f),
                            )
                            if (!expanded && stackCount > 1) {
                                Box(
                                    Modifier.padding(start = 8.dp)
                                        .background(
                                            scheme.secondaryContainer,
                                            RoundedCornerShape(10.dp),
                                        )
                                        .padding(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        "+${stackCount - 1}",
                                        style = typography.labelMedium,
                                        color = scheme.onSecondaryContainer,
                                    )
                                }
                            }
                        }
                        if (message != null) {
                            Text(
                                message ?: "",
                                style = typography.bodyMedium,
                                color = secondaryFg,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                }
                BannerDismissButton(
                    color = secondaryFg,
                    onClick = { bannerData.dismiss() },
                )
            }

            if (expanded && detail != null) {
                Text(
                    detail ?: "",
                    style = typography.bodyMedium,
                    color = fg,
                    modifier = Modifier.padding(start = 20.dp, top = 8.dp, end = 8.dp),
                )
            }

            if (actionLabel != null) {
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp, end = 4.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ButtonBase(
                        onClick = { bannerData.performAction() },
                        modifier = Modifier.minimumTouchTarget(),
                        style = NotificationBannerDefaults.ActionButtonStyle,
                    ) {
                        Text(
                            actionLabel ?: "",
                            color = resolvedActionFg,
                            style = typography.labelLarge,
                        )
                    }
                }
            }

            // Subtle bottom drag handle hinting swipe-up-to-dismiss.
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                Box(
                    Modifier.width(32.dp)
                        .height(3.dp)
                        .background(
                            scheme.onSurfaceVariant.withAlpha(0.32f),
                            RoundedCornerShape(2.dp),
                        )
                )
            }
        }
    }
}

@Ui
private fun BannerDismissButton(
    color: Int,
    @Once onClick: () -> Unit,
) {
    ButtonBase(
        onClick = onClick,
        style = NotificationBannerDefaults.DismissButtonStyle,
        modifier =
            Modifier.size(36.dp)
                .minimumTouchTarget()
                .contentDescription("Dismiss notification")
                .drawBehind {
                    val cx = width * 0.5f
                    val cy = height * 0.5f
                    val half = 5.dp.toPx()
                    val stroke = 1.75f.dp.toPx()
                    drawLine(
                        color,
                        cx - half,
                        cy - half,
                        cx + half,
                        cy + half,
                        stroke,
                        StrokeCap.Round,
                    )
                    drawLine(
                        color,
                        cx + half,
                        cy - half,
                        cx - half,
                        cy + half,
                        stroke,
                        StrokeCap.Round,
                    )
                },
    ) {}
}
