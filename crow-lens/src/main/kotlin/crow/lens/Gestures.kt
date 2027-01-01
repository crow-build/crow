package crow.lens

import crow.motion.animateFloat
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.renderEffect
import crow.signals.untrack
import crow.symbols.Symbols
import crow.symbols.rounded.Archive
import crow.symbols.rounded.Delete
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Canvas
import crow.ui.ContinuousCornerShape
import crow.ui.Dp
import crow.ui.HapticType
import crow.ui.Icon
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.PullToRefreshBase
import crow.ui.PullToRefreshState
import crow.ui.SwipeToDismissBase
import crow.ui.SwipeToDismissState
import crow.ui.SwipeToDismissValue
import crow.ui.background
import crow.ui.clip
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.hapticFeedback
import crow.ui.layoutDirection
import crow.ui.padding
import crow.ui.size

/**
 * Tactile swipe-to-dismiss row built strictly on core's headless [SwipeToDismissBase].
 *
 * Reveals restrained semantic action trays behind the row while swiping (green archive tray on
 * start-to-end swipes, destructive crimson delete tray on end-to-start swipes by default), scaling
 * action icons strictly in the layer phase with zero relayout. Exposes TalkBack custom dismiss
 * actions automatically through core.
 */
@Ui
public fun SwipeToDismissRow(
    @Once state: SwipeToDismissState = SwipeToDismissState(),
    @Once modifier: Modifier = Modifier,
    @Once enableDismissFromStartToEnd: Boolean = true,
    @Once enableDismissFromEndToStart: Boolean = true,
    @Once dismissLabel: String = "Dismiss",
    @Once onDismissed: ((SwipeToDismissValue) -> Unit)? = null,
    @Once startBackground: (@Ui (SwipeToDismissState) -> Unit)? = null,
    @Once endBackground: (@Ui (SwipeToDismissState) -> Unit)? = null,
    content: @Ui () -> Unit,
) {
    // A row that can go on its own is a card: the tray shows from under one.
    val trayShape = ContinuousCornerShape(LensRadius.lg)
    val layoutDir = layoutDirection()
    val haptics = hapticFeedback()
    renderEffect({ state.targetValue }) { _, previous ->
        // The finger feels where letting go starts, or stops, taking the row away.
        if (previous != null && untrack { state.anchoredState.isDragging }) {
            haptics.perform(HapticType.Selection)
        }
    }
    SwipeToDismissBase(
        state = state,
        modifier = modifier.fillMaxWidth(),
        enableDismissFromStartToEnd = enableDismissFromStartToEnd,
        enableDismissFromEndToStart = enableDismissFromEndToStart,
        dismissLabel = dismissLabel,
        onDismissed = onDismissed,
        backgroundContent = { s ->
            val swipeDirection = derived {
                val o = s.offset
                val rtl = layoutDir.value == LayoutDirection.Rtl
                when {
                    o == 0f -> SwipeToDismissValue.Settled
                    (o > 0f) != rtl -> SwipeToDismissValue.StartToEnd
                    else -> SwipeToDismissValue.EndToStart
                }
            }
            when {
                swipeDirection.value == SwipeToDismissValue.StartToEnd ->
                    if (startBackground != null) {
                        startBackground(s)
                    } else {
                        Box(
                            Modifier.fillMaxSize()
                                .clip(trayShape)
                                .background(Lens.colors.green, trayShape)
                                .padding(horizontal = 20.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            SwipeTrayIcon(s, Symbols.Rounded.Archive)
                        }
                    }
                swipeDirection.value == SwipeToDismissValue.EndToStart ->
                    if (endBackground != null) {
                        endBackground(s)
                    } else {
                        Box(
                            Modifier.fillMaxSize()
                                .clip(trayShape)
                                .background(Lens.colors.destructive, trayShape)
                                .padding(horizontal = 20.dp),
                            contentAlignment = Alignment.CenterEnd,
                        ) {
                            SwipeTrayIcon(s, Symbols.Rounded.Delete)
                        }
                    }
            }
        },
        content = content,
    )
}

@Ui
private fun SwipeTrayIcon(@Once state: SwipeToDismissState, @Once symbol: crow.ui.Symbol) {
    // Grown: letting go now takes the row away.
    val size =
        animateFloat(LensMotion.bouncy) {
            if (state.targetValue == SwipeToDismissValue.Settled) 0.8f else 1.15f
        }
    Box(
        Modifier.graphicsLayer {
            scale = size.value
            alpha = (state.progress * 5f).coerceIn(0f, 1f)
        }
    ) {
        LocalContentColor(derived { 0xFFFFFFFF.toInt() }) {
            Icon(symbol, size = 22.dp)
        }
    }
}

/**
 * Pull-to-refresh for any vertically scrollable child (`LazyColumn`, `VerticalScroll`), built on
 * core's headless [PullToRefreshBase].
 *
 * The content moves down with the finger and a spinner fills in, spoke by spoke, in the gap. Once
 * it is full the phone ticks: letting go now refreshes, and the content stays lower with the
 * spinner turning until [isRefreshing] is false again.
 */
@Ui
public fun PullToRefreshBox(
    isRefreshing: Boolean,
    @Once onRefresh: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once state: PullToRefreshState = PullToRefreshState(),
    @Once threshold: Dp = 80.dp,
    content: @Ui () -> Unit,
) {
    val density = displayDensity()
    PullToRefreshBase(
        isRefreshing = isRefreshing,
        onRefresh = onRefresh,
        modifier = modifier,
        state = state,
        contentAlignment = Alignment.TopCenter,
        threshold = threshold,
        settleSpring = LensMotion.smooth,
        pushesContent = true,
        indicator = { s ->
            val armed = derived { s.distanceFraction >= 1f }
            val size = animateFloat(LensMotion.bouncy) { if (armed.value) 1f else 0.8f }
            Box(
                Modifier.size(PullSpinnerSize).graphicsLayer {
                    // In the middle of the gap the pull opens above the content.
                    val f = s.distanceFraction.coerceAtLeast(0f)
                    translationY = (f * threshold.value - PullSpinnerSize.value) / 2f * density
                    scale = size.value
                    alpha = (f * 4f - 1f).coerceIn(0f, 1f)
                }
            ) {
                if (isRefreshing) {
                    ActivityIndicator(size = PullSpinnerSize)
                } else {
                    Canvas(Modifier.size(PullSpinnerSize)) {
                        val filled = s.distanceFraction * SpinnerSpokes
                        drawSpokes(Lens.colors.secondaryLabel) { spoke ->
                            (filled - spoke).coerceIn(0f, 1f)
                        }
                    }
                }
            }
        },
        content = content,
    )
}

private val PullSpinnerSize = 28.dp
