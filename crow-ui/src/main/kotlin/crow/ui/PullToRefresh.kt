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
 * The pull follows the finger at [dragMultiplier] until it is far enough to refresh, which the
 * phone ticks for, and gives less and less past that. A pull can be pushed back before letting go,
 * and a settling one caught. It draws nothing itself: design systems render their own indicator in
 * [indicator].
 *
 * @param pushesContent Whether the content moves down with the pull and stays [threshold] lower
 *   while refreshing, with the indicator in the gap this opens. Scrolling on meanwhile closes the
 *   gap first, so nothing stays out of reach below. Otherwise the indicator moves over the content.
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
    @Once pushesContent: Boolean = false,
    indicator: @Ui (state: PullToRefreshState) -> Unit,
    content: @Ui () -> Unit,
) {
    val density = displayDensity()
    val haptics = hapticFeedback()
    val thresholdPx = (threshold.value * density).coerceAtLeast(1f)
    val safeMultiplier = dragMultiplier.coerceIn(0.05f, 1f)
    // What the finger pulled, in px of the indicator's way; `state` shows it with the resistance.
    var pulled = 0f

    fun fractionOf(pull: Float): Float {
        val fraction = pull / thresholdPx
        return if (fraction <= 1f) fraction else 1f + stretch(fraction - 1f, give = 1f)
    }

    fun show(pull: Float) {
        val armed = pulled >= thresholdPx
        pulled = pull
        state.snapTo(fractionOf(pull))
        if (!armed && pull >= thresholdPx) haptics.perform(HapticType.Selection)
    }

    /** Takes up a pull that was on its way back, where it is. */
    fun catchPull() {
        if (pulled > 0f) return
        val fraction = state.peekDistanceFraction()
        if (fraction <= 0f) return
        pulled =
            thresholdPx * if (fraction <= 1f) fraction else 1f + unstretch(fraction - 1f, give = 1f)
    }

    renderEffect({ isRefreshing }) { refreshing, previous ->
        pulled = 0f
        when {
            !refreshing -> if (previous != null) state.animateToHidden(settleSpring)
            previous == null -> state.snapTo(1f)
            else -> state.animateToThreshold(settleSpring)
        }
    }
    onCleanup { state.stop() }

    fun settlePull() {
        val triggered = pulled >= thresholdPx
        pulled = 0f
        if (triggered) onRefresh()
        if (triggered && isRefreshing) state.animateToThreshold(settleSpring)
        else state.animateToHidden(settleSpring)
    }

    val connection =
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y >= 0f) return Offset.Zero
                if (isRefreshing) {
                    if (!pushesContent) return Offset.Zero
                    val gap = state.peekDistanceFraction() * thresholdPx
                    if (gap <= 0f) return Offset.Zero
                    val taken = maxOf(available.y, -gap)
                    state.snapTo((gap + taken) / thresholdPx)
                    return Offset(0f, taken)
                }
                if (source != NestedScrollSource.Drag) return Offset.Zero
                if (pushesContent) catchPull()
                if (pulled <= 0f) return Offset.Zero
                val next = (pulled + available.y * safeMultiplier).coerceAtLeast(0f)
                val consumedY = (next - pulled) / safeMultiplier
                show(next)
                return Offset(0f, consumedY)
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source != NestedScrollSource.Drag || available.y <= 0f) return Offset.Zero
                if (isRefreshing) {
                    // Back at the top: the gap a scroll closed opens again.
                    if (!pushesContent) return Offset.Zero
                    val gap = state.peekDistanceFraction() * thresholdPx
                    val taken = minOf(available.y, thresholdPx - gap)
                    if (taken <= 0f) return Offset.Zero
                    state.snapTo((gap + taken) / thresholdPx)
                    return Offset(0f, taken)
                }
                catchPull()
                show(pulled + available.y * safeMultiplier)
                return Offset(0f, available.y)
            }

            override fun onPreFling(available: Velocity): Velocity {
                if (!isRefreshing && pulled > 0f && available.y < 0f) settlePull()
                return Velocity.Zero
            }

            override fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (isRefreshing || pulled <= 0f) return Velocity.Zero
                settlePull()
                return if (available.y > 0f) Velocity(0f, available.y) else Velocity.Zero
            }
        }

    Box(
        modifier = modifier.clip(Shape.Rectangle).nestedScroll(connection),
        contentAlignment = contentAlignment,
    ) {
        if (pushesContent) {
            Box(Modifier.graphicsLayer { translationY = state.distanceFraction * thresholdPx }) {
                content()
            }
        } else {
            content()
        }
        indicator(state)
    }
}
