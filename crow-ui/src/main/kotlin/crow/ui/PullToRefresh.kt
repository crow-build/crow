package crow.ui

import crow.motion.Animatable
import crow.motion.Spring
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.onCleanup
import crow.signals.renderEffect
import kotlin.time.Duration.Companion.milliseconds

/**
 * Headless pull-to-refresh state shared across all Crow design systems (`crow-material3`,
 * `crow-lens`, and custom design systems).
 *
 * [distanceFraction] is backed by a `crow-motion` [Animatable] (immediate-lane signal), so reading
 * it inside `Modifier.graphicsLayer` or a `Canvas` draw block updates only the layer or draw phase
 * without re-measuring or remounting content.
 */
public class PullToRefreshState {
    private val animatable = Animatable(0f, threshold = 0.001f)

    /**
     * Pull distance as a fraction of the refresh threshold: `0f` when hidden at rest, `1f` at the
     * threshold (and while refreshing), and `> 1f` when over-pulled past the threshold. Tracked.
     */
    public val distanceFraction: Float
        get() = animatable.value

    /** `true` while [distanceFraction] is animating toward rest or the refreshing position. */
    public val isAnimating: Boolean
        get() = animatable.isRunning

    /** Untracked snapshot of [distanceFraction] for gesture handlers. */
    public fun peekDistanceFraction(): Float = animatable.peek()

    /** Animates [distanceFraction] to `1f` (the resting refreshing position) on [spring]. */
    public fun animateToThreshold(spring: Spring = DefaultPullToRefreshSpring) {
        animatable.animateTo(1f, spring)
    }

    /** Animates [distanceFraction] to `0f` (hidden at rest) on [spring]. */
    public fun animateToHidden(spring: Spring = DefaultPullToRefreshSpring) {
        animatable.animateTo(0f, spring)
    }

    /**
     * Immediately sets [distanceFraction] to [targetValue] (clamped `>= 0f`) and stops any spring.
     */
    public fun snapTo(targetValue: Float) {
        animatable.snapTo(targetValue.coerceAtLeast(0f))
    }

    /** Stops any running spring at its target when the owning component is disposed. */
    internal fun stop() {
        if (animatable.isRunning) animatable.snapTo(animatable.target)
    }
}

/** Default settle spring used by [PullToRefreshState] and [PullToRefreshBase]. */
public val DefaultPullToRefreshSpring: Spring = Spring(duration = 300.milliseconds, bounce = 0f)

/**
 * Headless pull-to-refresh container wrapping any vertically scrollable child (`VerticalScroll` or
 * `LazyColumn`).
 *
 * Provides the nested-scroll pull gesture, resistance multiplier, catchable mid-flight settle
 * springs, and `isRefreshing` synchronization with zero opinionated visual chrome — design systems
 * render their own indicator in [indicator].
 */
@Ui
public fun PullToRefreshBase(
    isRefreshing: Boolean,
    @Once onRefresh: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once state: PullToRefreshState = PullToRefreshState(),
    @Once contentAlignment: Alignment = Alignment.TopStart,
    @Once threshold: Dp = 80.dp,
    @Once dragMultiplier: Float = 0.5f,
    @Once settleSpring: Spring = DefaultPullToRefreshSpring,
    indicator: @Ui (state: PullToRefreshState) -> Unit,
    content: @Ui () -> Unit,
) {
    val density = displayDensity()
    val thresholdPx = (threshold.value * density).coerceAtLeast(1f)
    val safeMultiplier = dragMultiplier.coerceIn(0.05f, 1f)
    var distancePulled = 0f

    renderEffect({ isRefreshing }) { refreshing, previous ->
        if (previous == null) {
            if (refreshing) {
                distancePulled = thresholdPx / safeMultiplier
                state.snapTo(1f)
            }
        } else if (refreshing) {
            distancePulled = thresholdPx / safeMultiplier
            state.animateToThreshold(settleSpring)
        } else {
            distancePulled = 0f
            state.animateToHidden(settleSpring)
        }
    }
    onCleanup { state.stop() }

    fun settlePull(): Boolean {
        val adjusted = distancePulled * safeMultiplier
        val triggered = adjusted >= thresholdPx
        if (triggered) {
            onRefresh()
            if (isRefreshing) {
                distancePulled = thresholdPx / safeMultiplier
                state.animateToThreshold(settleSpring)
            } else {
                distancePulled = 0f
                state.animateToHidden(settleSpring)
            }
        } else {
            distancePulled = 0f
            state.animateToHidden(settleSpring)
        }
        return triggered
    }

    val connection =
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.Drag || isRefreshing) return Offset.Zero
                if (available.y < 0f && distancePulled > 0f) {
                    val next = (distancePulled + available.y).coerceAtLeast(0f)
                    val consumedY = next - distancePulled
                    distancePulled = next
                    state.snapTo(distancePulled * safeMultiplier / thresholdPx)
                    return Offset(0f, consumedY)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source != NestedScrollSource.Drag || isRefreshing) return Offset.Zero
                if (available.y > 0f) {
                    if (distancePulled == 0f) {
                        val currentFraction = state.peekDistanceFraction()
                        if (currentFraction > 0f) {
                            distancePulled = currentFraction * thresholdPx / safeMultiplier
                        }
                    }
                    distancePulled += available.y
                    state.snapTo(distancePulled * safeMultiplier / thresholdPx)
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override fun onPreFling(available: Velocity): Velocity {
                if (!isRefreshing && distancePulled > 0f && available.y < 0f) {
                    settlePull()
                }
                return Velocity.Zero
            }

            override fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (isRefreshing || distancePulled <= 0f) return Velocity.Zero
                settlePull()
                return if (available.y > 0f) Velocity(0f, available.y) else Velocity.Zero
            }
        }

    Box(
        modifier = modifier.clip(Shape.Rectangle).nestedScroll(connection),
        contentAlignment = contentAlignment,
    ) {
        content()
        indicator(state)
    }
}
