package crow.material3

import crow.motion.Spring
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.DefaultPullToRefreshSpring
import crow.ui.Dp
import crow.ui.Modifier
import crow.ui.PullToRefreshBase
import crow.ui.Shape
import crow.ui.Unspecified
import crow.ui.align
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.graphicsLayer
import crow.ui.size

/**
 * State of a [PullToRefreshBox]: tracks how far the user has pulled relative to the refresh
 * threshold and drives the indicator's settling springs.
 *
 * Typealias to the headless [crow.ui.PullToRefreshState] in `crow-ui`.
 */
public typealias PullToRefreshState = crow.ui.PullToRefreshState

/** Default measurements, tokens, and indicator for Material 3 [PullToRefreshBox]. */
public object PullToRefreshDefaults {
    /** Effective pull distance required to trigger a refresh (Material 3 spec: 80 dp). */
    public val PositionalThreshold: Dp = 80.dp

    /** Diameter of the circular indicator container (Material 3 spec: 40 dp). */
    public val IndicatorContainerSize: Dp = 40.dp

    /** Shadow elevation of the circular indicator container (Material 3 spec: 3 dp). */
    public val Elevation: Dp = 3.dp

    /** Default shape of the indicator container (a full circle). */
    public val shape: Shape = Shape.Circle

    /** Spring used when the indicator settles back to rest or to the refreshing position. */
    public val SettleSpring: Spring = DefaultPullToRefreshSpring

    /**
     * Default container color of the indicator (`surfaceContainerHigh`). Read inside a tracked
     * scope to follow live theme switches.
     */
    public val containerColor: Int
        get() = MaterialTheme.colorScheme.surfaceContainerHigh

    /**
     * Default foreground color of the progress spinner (`primary`). Read inside a tracked scope to
     * follow live theme switches.
     */
    public val indicatorColor: Int
        get() = MaterialTheme.colorScheme.primary

    /**
     * Resistance factor applied to raw drag distance before comparing with [PositionalThreshold].
     */
    internal const val DragMultiplier: Float = 0.5f

    /**
     * Maximum determinate arc fraction while pulling (80% of a full circle, leaving an open gap).
     */
    internal const val MaxPullProgress: Float = 0.8f

    /**
     * The default Material 3 pull-to-refresh indicator: a circular elevated [Surface] containing a
     * determinate [CircularProgressIndicator] while pulling and an indeterminate one while
     * [isRefreshing] is `true`.
     *
     * Translation, scale, and alpha are driven strictly in the layer phase via
     * `Modifier.graphicsLayer`, and the spinner's arc is drawn in `Canvas`, so pulling and
     * springing back trigger zero re-layouts.
     *
     * @param state Shared [PullToRefreshState] supplying `distanceFraction` (`@Once`).
     * @param isRefreshing Whether a refresh is actively in progress (live).
     * @param modifier Modifier applied to the indicator surface (`@Once`).
     * @param containerColor Container ARGB color, or [Unspecified] for `surfaceContainerHigh`
     *   (live).
     * @param color Spinner ARGB color, or [Unspecified] for `primary` (live).
     * @param threshold Pull distance threshold matching the enclosing [PullToRefreshBox] (`@Once`).
     * @param elevation Shadow elevation of the circular indicator surface (`@Once`).
     */
    @Ui
    public fun Indicator(
        @Once state: PullToRefreshState,
        isRefreshing: Boolean,
        @Once modifier: Modifier = Modifier,
        containerColor: Int = Unspecified,
        color: Int = Unspecified,
        @Once threshold: Dp = PositionalThreshold,
        @Once elevation: Dp = Elevation,
    ) {
        val scheme = MaterialTheme.colorScheme
        val density = displayDensity()
        val thresholdPx = threshold.value * density
        val containerSizePx = IndicatorContainerSize.value * density

        val layerModifier =
            modifier.size(IndicatorContainerSize).graphicsLayer {
                val d = state.distanceFraction.coerceAtLeast(0f)
                translationY = indicatorOffsetPx(d, thresholdPx, containerSizePx)
                val s = indicatorScale(d, isRefreshing)
                scaleX = s
                scaleY = s
                alpha = d.coerceIn(0f, 1f)
            }

        Surface(
            modifier = layerModifier,
            shape = shape,
            color =
                if (containerColor == Unspecified) scheme.surfaceContainerHigh else containerColor,
            shadowElevation = elevation,
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val resolvedColor by { if (color == Unspecified) scheme.primary else color }
                if (isRefreshing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(SpinnerSize),
                        color = resolvedColor,
                        strokeWidth = SpinnerStrokeWidth,
                    )
                } else {
                    CircularProgressIndicator(
                        progress = {
                            (state.distanceFraction * MaxPullProgress).coerceIn(0f, MaxPullProgress)
                        },
                        modifier = Modifier.size(SpinnerSize),
                        color = resolvedColor,
                        trackColor = 0,
                        strokeWidth = SpinnerStrokeWidth,
                    )
                }
            }
        }
    }
}

private val SpinnerSize: Dp = 24.dp
private val SpinnerStrokeWidth: Dp = 2.5f.dp

/**
 * Computes the indicator's vertical `translationY` in px for a normalized [distanceFraction].
 *
 * At `0f`, the indicator rests completely above the top edge (`-containerSizePx`). Up to `1f` it
 * travels linearly to `thresholdPx - containerSizePx`; past `1f` it follows Material 3's quadratic
 * tension curve so over-pulling feels elastic and saturates smoothly at `2 * thresholdPx`.
 */
internal fun indicatorOffsetPx(
    distanceFraction: Float,
    thresholdPx: Float,
    containerSizePx: Float,
): Float {
    val d = distanceFraction.coerceAtLeast(0f)
    val base = d.coerceAtMost(1f) * thresholdPx
    val overshoot = (d - 1f).coerceIn(0f, 2f)
    val tensionPercent = overshoot - (overshoot * overshoot) / 4f
    val extra = thresholdPx * tensionPercent
    return base + extra - containerSizePx
}

/**
 * Computes the indicator's uniform scale for [distanceFraction] and [isRefreshing]: scales from
 * `0.2f` to `1f` as the user pulls in, stays `0f` when fully hidden, and shrinks smoothly with
 * [distanceFraction] while dismissing after a refresh.
 */
internal fun indicatorScale(distanceFraction: Float, isRefreshing: Boolean): Float {
    val d = distanceFraction.coerceAtLeast(0f)
    if (d <= 0f) return 0f
    return if (isRefreshing) d.coerceIn(0f, 1f) else 0.2f + 0.8f * d.coerceAtMost(1f)
}

/**
 * A Material 3 pull-to-refresh container wrapping a vertically scrollable child (`VerticalScroll`
 * or `LazyColumn`).
 *
 * Attaches a [crow.ui.NestedScrollConnection] that intercepts downward overscroll the child list does not
 * consume (`onPostScroll`), lets upward drags retract the pulled indicator before scrolling the
 * list (`onPreScroll`), and settles the indicator when the gesture ends (`onPreFling` /
 * `onPostFling`). Pulling past [threshold] invokes [onRefresh] and springs the indicator to the
 * resting refresh position while [isRefreshing] is `true`; releasing below [threshold] (or flipping
 * [isRefreshing] back to `false`) springs the indicator smoothly out of view. Any running spring is
 * stopped on owner cleanup.
 *
 * Clips to its bounds so the hidden indicator rests cleanly above the top edge without bleeding
 * over sibling headers. All pull and settle motion runs in the layer/draw phase with zero
 * re-layouts.
 *
 * @param isRefreshing Whether a refresh operation is currently running (live).
 * @param onRefresh Invoked when the user releases a pull past [threshold] (`@Once`).
 * @param modifier Modifier applied to the outer container (`@Once`).
 * @param state Hoisted [PullToRefreshState] tracking pull fraction and settle springs (`@Once`).
 * @param contentAlignment Alignment of [content] within the box (`@Once`).
 * @param threshold Effective pull distance required to trigger [onRefresh] (`@Once`).
 * @param indicator Indicator slot rendered on top of [content]; defaults to
 *   [PullToRefreshDefaults.Indicator] aligned to `Alignment.TopCenter`.
 * @param content Vertically scrollable child content.
 */
@Ui
public fun PullToRefreshBox(
    isRefreshing: Boolean,
    @Once onRefresh: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once state: PullToRefreshState = PullToRefreshState(),
    @Once contentAlignment: Alignment = Alignment.TopStart,
    @Once threshold: Dp = PullToRefreshDefaults.PositionalThreshold,
    indicator: @Ui () -> Unit = {
        PullToRefreshDefaults.Indicator(
            state = state,
            isRefreshing = isRefreshing,
            modifier = Modifier.align(Alignment.TopCenter),
            threshold = threshold,
        )
    },
    content: @Ui () -> Unit,
) {
    PullToRefreshBase(
        isRefreshing = isRefreshing,
        onRefresh = onRefresh,
        modifier = modifier,
        state = state,
        contentAlignment = contentAlignment,
        threshold = threshold,
        dragMultiplier = PullToRefreshDefaults.DragMultiplier,
        settleSpring = PullToRefreshDefaults.SettleSpring,
        indicator = { _ -> indicator() },
        content = content,
    )
}
