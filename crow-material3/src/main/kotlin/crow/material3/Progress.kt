package crow.material3

import crow.color.withAlpha
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Canvas
import crow.ui.Dp
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Shape
import crow.ui.Stroke
import crow.ui.StrokeCap
import crow.ui.Unspecified
import crow.ui.background
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.layoutDirection
import crow.ui.loopingPhase
import crow.ui.node.LNode
import crow.ui.onSizeChanged
import crow.ui.rangeSemantics
import crow.ui.semantics
import crow.ui.size
import kotlin.time.Duration.Companion.milliseconds

/** Default measurements and tokens for Material 3 progress indicators. */
public object ProgressIndicatorDefaults {
    /** Default height of a [LinearProgressIndicator] track (Material 3 spec: 4 dp). */
    public val LinearIndicatorHeight: Dp = 4.dp

    /** Default track shape of a [LinearProgressIndicator] (rounded caps at 4 dp height). */
    public val LinearTrackShape: Shape = RoundedCornerShape(2.dp)

    /**
     * Default active indicator color (`primary`). Read inside a tracked scope to follow theme
     * switches.
     */
    public val linearColor: Int
        get() = MaterialTheme.colorScheme.primary

    /**
     * Default track color (`primary` at 24% alpha). Translucent so a 0% track keeps at least
     * ~1.35:1 contrast over every surface container role (including `surfaceContainerHighest` on
     * filled cards, where opaque `secondaryContainer` collides at 1.00:1) across baseline and
     * dynamic light/dark schemes. Read inside a tracked scope to follow theme switches.
     */
    public val linearTrackColor: Int
        get() = MaterialTheme.colorScheme.primary.withAlpha(TRACK_ALPHA)

    /**
     * Default circular active indicator color (`primary`). Read inside a tracked scope to follow
     * theme switches.
     */
    public val circularColor: Int
        get() = MaterialTheme.colorScheme.primary

    /**
     * Default circular determinate track color (`primary` at 24% alpha). Read inside a tracked
     * scope to follow theme switches.
     */
    public val circularDeterminateTrackColor: Int
        get() = MaterialTheme.colorScheme.primary.withAlpha(TRACK_ALPHA)

    internal const val TRACK_ALPHA: Float = 0.24f
}

private val IndeterminatePeriod = 1600.milliseconds
internal const val REDUCED_MOTION_PHASE: Float = 0.35f

/** Clamps a progress reading to `0f..1f`, mapping `NaN` to `0f`. */
internal fun clampProgress(value: Float): Float = if (value.isNaN()) 0f else value.coerceIn(0f, 1f)

/**
 * Horizontal scale for a full-width bar representing the normalized segment `[start, end]`. Paired
 * with [segmentTranslationX] inside `Modifier.graphicsLayer` so progress updates stay in the layer
 * phase with no re-layout or re-record.
 */
internal fun segmentScaleX(start: Float, end: Float): Float {
    val s = start.coerceIn(0f, 1f)
    val e = end.coerceIn(s, 1f)
    return e - s
}

/**
 * Horizontal translation (in px) that places a center-pivoted full-width bar scaled by
 * [segmentScaleX] onto `[start * trackWidthPx, end * trackWidthPx]`.
 */
internal fun segmentTranslationX(start: Float, end: Float, trackWidthPx: Float): Float {
    val s = start.coerceIn(0f, 1f)
    val e = end.coerceIn(s, 1f)
    return ((s + e) * 0.5f - 0.5f) * trackWidthPx
}

/** Cubic ease-in-out ramp over `[start, end]`, clamped to `0f..1f`. */
internal fun smoothWindow(phase: Float, start: Float, end: Float): Float {
    val t = ((phase - start) / (end - start)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal fun indeterminateBar1Tail(phase: Float): Float = smoothWindow(phase, 0.18f, 0.74f)

internal fun indeterminateBar1Head(phase: Float): Float = smoothWindow(phase, 0.00f, 0.52f)

internal fun indeterminateBar2Tail(phase: Float): Float = smoothWindow(phase, 0.62f, 1.00f)

internal fun indeterminateBar2Head(phase: Float): Float = smoothWindow(phase, 0.42f, 0.90f)

/**
 * A determinate Material 3 linear progress indicator: fills [progress] (`0f..1f`, clamped; `NaN`
 * treated as `0f`) of the track from start to end.
 *
 * [progress] is read inside `Modifier.graphicsLayer` and `Modifier.rangeSemantics`, so animating it
 * (for example with `animateFloat`) updates only the indicator's layer transform without re-layout
 * or re-recording. Both [color] and [trackColor] are live and default to [Unspecified], following
 * [ProgressIndicatorDefaults.linearColor] and [ProgressIndicatorDefaults.linearTrackColor] across
 * in-place theme switches.
 *
 * @param progress Lambda returning the current fraction in `0f..1f` (`@Once`, read reactively).
 * @param modifier Modifier applied to the outer container (`@Once`).
 * @param color Active bar ARGB color, or [Unspecified] for `primary` (live).
 * @param trackColor Track ARGB color, or [Unspecified] for `primary` at 24% alpha (live).
 * @param height Track height (`@Once`). Defaults to
 *   [ProgressIndicatorDefaults.LinearIndicatorHeight].
 * @param trackShape Clip and background shape of the track (`@Once`). Defaults to
 *   [ProgressIndicatorDefaults.LinearTrackShape].
 */
@Ui
public fun LinearProgressIndicator(
    @Once progress: () -> Float,
    @Once modifier: Modifier = Modifier,
    color: Int = Unspecified,
    trackColor: Int = Unspecified,
    @Once height: Dp = ProgressIndicatorDefaults.LinearIndicatorHeight,
    @Once trackShape: Shape = ProgressIndicatorDefaults.LinearTrackShape,
) {
    val scheme = MaterialTheme.colorScheme
    val dir = layoutDirection()
    var trackWidthPx by signal(0f)
    Box(modifier) {
        Box(
            Modifier.fillMaxWidth()
                .height(height)
                .clip(trackShape)
                .background(
                    if (trackColor == Unspecified)
                        scheme.primary.withAlpha(ProgressIndicatorDefaults.TRACK_ALPHA)
                    else trackColor,
                    trackShape,
                )
                .onSizeChanged { w, _ -> trackWidthPx = w.toFloat() }
                .rangeSemantics(min = 0f, max = 1f) { clampProgress(progress()) }
        ) {
            Box(
                Modifier.fillMaxSize()
                    .graphicsLayer {
                        val p = clampProgress(progress())
                        val tx = segmentTranslationX(0f, p, trackWidthPx)
                        scaleX = segmentScaleX(0f, p)
                        translationX = if (dir.value == LayoutDirection.Rtl) -tx else tx
                        alpha = if (p <= 0f) 0f else 1f
                    }
                    .background(if (color == Unspecified) scheme.primary else color)
            )
        }
    }
}

/**
 * An indeterminate Material 3 linear progress indicator: two bars sweep continuously across the
 * track, driven by a single `crow-motion` [crow.motion.Animatable] whose value is read only in layer-phase
 * `graphicsLayer` bindings (no re-layout, no re-recording, and at most one animated value per
 * frame). The animation loop stops automatically on owner disposal (`onCleanup`), and under reduced
 * motion (`Motion.timeScale <= 0f` or no [crow.motion.Motion.clock]) freezes at a visible static phase.
 *
 * Exposes [LNode.ROLE_PROGRESS] without a `RangeInfo` so accessibility services announce it as an
 * indeterminate progress indicator without per-frame semantics churn.
 *
 * @param modifier Modifier applied to the outer container (`@Once`).
 * @param color Active bar ARGB color, or [Unspecified] for `primary` (live).
 * @param trackColor Track ARGB color, or [Unspecified] for `primary` at 24% alpha (live).
 * @param height Track height (`@Once`). Defaults to
 *   [ProgressIndicatorDefaults.LinearIndicatorHeight].
 * @param trackShape Clip and background shape of the track (`@Once`). Defaults to
 *   [ProgressIndicatorDefaults.LinearTrackShape].
 */
@Ui
public fun LinearProgressIndicator(
    @Once modifier: Modifier = Modifier,
    color: Int = Unspecified,
    trackColor: Int = Unspecified,
    @Once height: Dp = ProgressIndicatorDefaults.LinearIndicatorHeight,
    @Once trackShape: Shape = ProgressIndicatorDefaults.LinearTrackShape,
) {
    val scheme = MaterialTheme.colorScheme
    val dir = layoutDirection()
    var trackWidthPx by signal(0f)
    val phase =
        loopingPhase(period = IndeterminatePeriod, reducedMotionPhase = REDUCED_MOTION_PHASE)

    Box(modifier) {
        Box(
            Modifier.fillMaxWidth()
                .height(height)
                .clip(trackShape)
                .background(
                    if (trackColor == Unspecified)
                        scheme.primary.withAlpha(ProgressIndicatorDefaults.TRACK_ALPHA)
                    else trackColor,
                    trackShape,
                )
                .onSizeChanged { w, _ -> trackWidthPx = w.toFloat() }
                .semantics { role = LNode.ROLE_PROGRESS }
        ) {
            // Primary sweeping bar.
            Box(
                Modifier.fillMaxSize()
                    .graphicsLayer {
                        val p = phase.value
                        val tail = indeterminateBar1Tail(p)
                        val head = indeterminateBar1Head(p)
                        val s = segmentScaleX(tail, head)
                        val tx = segmentTranslationX(tail, head, trackWidthPx)
                        scaleX = s
                        translationX = if (dir.value == LayoutDirection.Rtl) -tx else tx
                        alpha = if (s <= 0f) 0f else 1f
                    }
                    .background(if (color == Unspecified) scheme.primary else color)
            )
            // Secondary trailing bar.
            Box(
                Modifier.fillMaxSize()
                    .graphicsLayer {
                        val p = phase.value
                        val tail = indeterminateBar2Tail(p)
                        val head = indeterminateBar2Head(p)
                        val s = segmentScaleX(tail, head)
                        val tx = segmentTranslationX(tail, head, trackWidthPx)
                        scaleX = s
                        translationX = if (dir.value == LayoutDirection.Rtl) -tx else tx
                        alpha = if (s <= 0f) 0f else 1f
                    }
                    .background(if (color == Unspecified) scheme.primary else color)
            )
        }
    }
}

/** Material 3's circular indicator: 40 dp, a 4 dp stroke. */
private val CircularIndicatorSize: Dp = 40.dp
private val CircularStrokeWidth: Dp = 4.dp

/**
 * A determinate Material 3 circular progress indicator (default 40 × 40 dp): draws an arc from 12
 * o'clock covering [progress] (`0f..1f`, clamped; `NaN` treated as `0f`) over a full track ring.
 *
 * Drawn inside [Canvas] (draw phase), which tracks what it reads: animating [progress] re-records
 * only this indicator's drawing each frame (no re-layout, no remount). Exposes determinate range
 * semantics (`0f..1f`). [color] and [trackColor] are live and default to
 * [ProgressIndicatorDefaults.circularColor] and
 * [ProgressIndicatorDefaults.circularDeterminateTrackColor], following live theme switches.
 *
 * @param progress Lambda returning the current fraction in `0f..1f` (`@Once`, read reactively).
 * @param modifier Modifier applied to the 40 × 40 dp canvas (`@Once`).
 * @param color Active arc ARGB color, or [Unspecified] for `primary` (live).
 * @param trackColor Background ring ARGB color, or [Unspecified] for `primary` at 24% alpha (live).
 * @param strokeWidth Arc stroke thickness (`@Once`). Defaults to `4.dp`.
 */
@Ui
public fun CircularProgressIndicator(
    @Once progress: () -> Float,
    @Once modifier: Modifier = Modifier,
    color: Int = Unspecified,
    trackColor: Int = Unspecified,
    @Once strokeWidth: Dp = CircularStrokeWidth,
) {
    val scheme = MaterialTheme.colorScheme
    val strokes = StrokeCache()
    Canvas(
        modifier.size(CircularIndicatorSize).rangeSemantics(min = 0f, max = 1f) {
            clampProgress(progress())
        }
    ) {
        val px = strokeWidth.toPx()
        val inset = px * 0.5f
        drawArc(
            if (trackColor == Unspecified)
                scheme.primary.withAlpha(ProgressIndicatorDefaults.TRACK_ALPHA)
            else trackColor,
            0f,
            360f,
            useCenter = false,
            left = inset,
            top = inset,
            right = width - inset,
            bottom = height - inset,
            style = strokes.track(px),
        )
        val p = clampProgress(progress())
        if (p > 0f) {
            drawArc(
                if (color == Unspecified) scheme.primary else color,
                -90f,
                360f * p,
                useCenter = false,
                left = inset,
                top = inset,
                right = width - inset,
                bottom = height - inset,
                style = strokes.indicator(px),
            )
        }
    }
}

/**
 * An indeterminate Material 3 circular progress indicator (default 40 × 40 dp): an arc that grows,
 * shrinks, and rotates continuously, driven by a single `crow-motion` [crow.motion.Animatable] read only in the
 * draw-phase [Canvas] block (no re-layout). Stops automatically on owner disposal (`onCleanup`) and
 * freezes at a visible static arc under reduced motion (`Motion.timeScale <= 0f` or no
 * [crow.motion.Motion.clock]).
 *
 * Exposes [LNode.ROLE_PROGRESS] without a `RangeInfo` so accessibility services announce it as
 * indeterminate.
 *
 * @param modifier Modifier applied to the 40 × 40 dp canvas (`@Once`).
 * @param color Active arc ARGB color, or [Unspecified] for `primary` (live).
 * @param strokeWidth Arc stroke thickness (`@Once`). Defaults to `4.dp`.
 */
@Ui
public fun CircularProgressIndicator(
    @Once modifier: Modifier = Modifier,
    color: Int = Unspecified,
    @Once strokeWidth: Dp = CircularStrokeWidth,
) {
    val scheme = MaterialTheme.colorScheme
    val phase =
        loopingPhase(period = IndeterminatePeriod, reducedMotionPhase = REDUCED_MOTION_PHASE)
    val strokes = StrokeCache()
    Canvas(modifier.size(CircularIndicatorSize).semantics { role = LNode.ROLE_PROGRESS }) {
        val px = strokeWidth.toPx()
        val inset = px * 0.5f
        val p = phase.value
        // The head leads in the first half of the cycle, the tail catches up in the second; the
        // whole arc turns 1.5 times per cycle, so the gap moves around the ring.
        val head = smoothWindow(p, 0f, 0.5f)
        val tail = smoothWindow(p, 0.5f, 1f)
        val sweep = 20f + 250f * (head - tail)
        val start = -90f + 540f * p + 250f * tail
        drawArc(
            if (color == Unspecified) scheme.primary else color,
            start,
            sweep,
            useCenter = false,
            left = inset,
            top = inset,
            right = width - inset,
            bottom = height - inset,
            style = strokes.indicator(px),
        )
    }
}

/**
 * The two strokes an indicator draws with, made once per width (its draw block runs every frame).
 */
private class StrokeCache {
    private var track: Stroke? = null
    private var indicator: Stroke? = null

    fun track(width: Float): Stroke =
        track?.takeIf { it.width == width } ?: Stroke(width).also { track = it }

    fun indicator(width: Float): Stroke =
        indicator?.takeIf { it.width == width }
            ?: Stroke(width, StrokeCap.Round).also { indicator = it }
}
