package crow.lens

import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.symbols.Symbols
import crow.symbols.rounded.Archive
import crow.symbols.rounded.Delete
import crow.symbols.rounded.Refresh
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Dp
import crow.ui.Icon
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.PullToRefreshBase
import crow.ui.PullToRefreshState
import crow.ui.RoundedCornerShape
import crow.ui.SwipeToDismissBase
import crow.ui.SwipeToDismissState
import crow.ui.SwipeToDismissValue
import crow.ui.background
import crow.ui.border
import crow.ui.clip
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.graphicsLayer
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
    val trayShape = RoundedCornerShape(LensRadius.md)
    val layoutDir = layoutDirection()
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
    Box(
        Modifier.graphicsLayer {
            val p = state.progress.coerceIn(0f, 1f)
            scale = 0.8f + 0.25f * p
            alpha = (0.35f + 0.65f * p).coerceIn(0f, 1f)
        }
    ) {
        LocalContentColor(derived { 0xFFFFFFFF.toInt() }) {
            Icon(symbol, size = 22.dp)
        }
    }
}

/**
 * Tactile Liquid Glass pull-to-refresh container built strictly on core's headless
 * [PullToRefreshBase].
 *
 * Wraps any vertically scrollable child (`LazyColumn`, `VerticalScroll`) and slides a floating
 * circular Liquid Glass indicator pill strictly in the layer phase (`Modifier.graphicsLayer`),
 * transitioning seamlessly to [ActivityIndicator] while [isRefreshing] is `true`.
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
        indicator = { s ->
            // Outer Box drives layer-only translation/scale/alpha; inner Box draws the glass pill.
            Box(
                Modifier.graphicsLayer {
                    val f = s.distanceFraction.coerceAtLeast(0f)
                    val clamped = f.coerceAtMost(1.35f)
                    translationY = (-48f + clamped * 64f) * density
                    scale = if (isRefreshing) 1f else (0.72f + 0.28f * f.coerceIn(0f, 1f))
                    alpha = if (isRefreshing) 1f else (f * 2.2f).coerceIn(0f, 1f)
                },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(40.dp)
                        .glass({ Lens.glass.control }, CircleShape)
                        .border(0.5f.dp, Lens.colors.border, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isRefreshing) {
                        ActivityIndicator(size = 20.dp, color = Lens.colors.foreground)
                    } else {
                        Box(
                            Modifier.graphicsLayer {
                                rotation = (s.distanceFraction.coerceIn(0f, 1.5f) * 240f)
                            }
                        ) {
                            Icon(
                                Symbols.Rounded.Refresh,
                                size = 20.dp,
                                tint = Lens.colors.foreground,
                            )
                        }
                    }
                }
            }
        },
        content = content,
    )
}
