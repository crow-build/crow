package crow.ui

import crow.motion.Animatable
import crow.motion.Spring
import crow.runtime.BackEvent
import crow.runtime.BackPreview
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.runtime.keyedList
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Owner
import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.derived
import crow.signals.externalSignal
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.ui.node.pagerCount
import crow.ui.node.pagerCurrentPage
import crow.ui.node.pagerLabelProvider
import crow.ui.node.pagerSelectPage
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Default configuration constants for [HorizontalPager] and [VerticalPager]. */
public object PagerDefaults {
    /**
     * Crisp, critically-damped snap spring for page settling and [PagerState.animateScrollToPage].
     */
    public val SnapSpring: Spring = Spring.Snappy

    /**
     * Minimum release velocity (in dp/s) that flings to the next/previous page even under 50% drag.
     */
    public val FlingVelocityThreshold: Dp = 280.dp
}

/**
 * Reactive scroll and snapping state for [HorizontalPager] and [VerticalPager].
 *
 * Every read property ([currentPage], [settledPage], [targetPage], [currentPageOffsetFraction],
 * [isScrollInProgress], [canScrollBackward], [canScrollForward], [offsetForPage]) is backed by
 * immediate-lane signals so page indicators, parallax layers, and carousel scaling animations run
 * entirely in the layer/draw phase with zero relayouts per frame.
 *
 * @param initialPage Zero-based page shown on first mount (clamped into `0 until pageCount`).
 * @param pageCountProvider Reactive provider returning the total number of pages (`>= 0`).
 */
public class PagerState(
    initialPage: Int = 0,
    private val pageCountProvider: () -> Int,
) {
    /** Convenience constructor for a fixed [pageCount]. */
    public constructor(initialPage: Int = 0, pageCount: Int) : this(initialPage, { pageCount })

    private val clampedInit: Int = initialPage.coerceAtLeast(0)

    // Continuous page position in page units (e.g. 0.0f = page 0 centered, 1.3f = 30% from page 1
    // to 2).
    private val positionAnim: Animatable = Animatable(clampedInit.toFloat(), threshold = 0.001f)
    private val draggingSignal = externalSignal(false, Equality.Structural, Lane.Immediate)
    private val settledPageSignal = externalSignal(clampedInit, Equality.Structural, Lane.Immediate)
    private val targetPageSignal = externalSignal(clampedInit, Equality.Structural, Lane.Immediate)
    private var settleGeneration: Int = 0

    // Layout stride (page main-axis size + pageSpacing) in px, updated by Pager layout.
    internal val stridePxSignal = externalSignal(0f, Equality.Structural, Lane.Immediate)
    internal var stridePx: Float
        get() = stridePxSignal.peek()
        set(value) {
            stridePxSignal.value = value
        }

    internal var density: Float = 1f

    /** Total number of pages reported by [pageCountProvider] (clamped `>= 0`). Tracked. */
    public val pageCount: Int
        get() = pageCountProvider().coerceAtLeast(0)

    /**
     * Continuous scroll position in page units (`0f` = page 0 centered, `1.25f` = 25% past page 1
     * toward page 2; may briefly go slightly outside `0f..(pageCount - 1)` during edge
     * rubber-band). Tracked on the immediate lane for 1:1 drag-coupled animations.
     */
    public val scrollPosition: Float
        get() = positionAnim.value

    /** Continuous position alias used internally by [PagerCore]. */
    internal val continuousPage: Float
        get() = positionAnim.value

    /**
     * Index of the page closest to the viewport center (`0 until pageCount`, or `0` when empty).
     * Tracked on the immediate lane.
     */
    public val currentPage: Int
        get() {
            val count = pageCount
            if (count <= 0) return 0
            return positionAnim.value.roundToInt().coerceIn(0, count - 1)
        }

    /**
     * Index of the last page the pager settled on (updates when a drag or [animateScrollToPage]
     * finishes, or immediately on [scrollToPage]). Tracked.
     */
    public val settledPage: Int
        get() {
            val count = pageCount
            if (count <= 0) return 0
            return settledPageSignal.value.coerceIn(0, count - 1)
        }

    /**
     * Destination page of an in-flight [animateScrollToPage] or snap settle, or [currentPage] when
     * idle or dragging. Tracked.
     */
    public val targetPage: Int
        get() {
            val count = pageCount
            if (count <= 0) return 0
            return if (positionAnim.isRunning) {
                targetPageSignal.value.coerceIn(0, count - 1)
            } else {
                currentPage
            }
        }

    /**
     * Offset of [currentPage] from the viewport center as a fraction of one page stride, in
     * `-0.5f..0.5f` (positive when scrolled past [currentPage] toward the next page, negative when
     * scrolled toward the previous page; may exceed `±0.5f` slightly during edge rubber-banding).
     * Tracked on the immediate lane.
     */
    public val currentPageOffsetFraction: Float
        get() {
            val count = pageCount
            if (count <= 0) return 0f
            val cur = positionAnim.value
            val nearest = cur.roundToInt().coerceIn(0, count - 1)
            return cur - nearest
        }

    /**
     * Signed distance of [page] from the current scroll position in page units (`scrollPosition -
     * page`): `0f` when [page] is centered, `-1f` when [page] is one page ahead, `+1f` when [page]
     * is one page behind. Tracked on the immediate lane — ideal for `Modifier.graphicsLayer`
     * parallax and carousel scaling without relayouts.
     */
    public fun offsetForPage(page: Int): Float = positionAnim.value - page

    /**
     * Centeredness of [page] in `0f..1f`: `1f` when [page] is centered, falling linearly to `0f`
     * when a full page away. Tracked on the immediate lane — ideal for smoothly morphing indicator
     * pills, labels, and card highlights in lockstep with the user's drag.
     */
    public fun indicatorProgress(page: Int): Float =
        (1f - abs(positionAnim.value - page)).coerceIn(0f, 1f)

    /**
     * Evaluates an interactive cross-page interpolation driven 1:1 by the user's drag position
     * between adjacent pages.
     *
     * While dragging between page `k` and `k + 1`, [interpolate] receives `fromPage = k`, `toPage =
     * k + 1`, and `fraction` in `0f..1f`. Indices are clamped cleanly at the edges so overscroll
     * rubber-banding never passes out-of-bounds page indices. Tracked on the immediate lane.
     */
    public fun <T> betweenPages(
        interpolate: (fromPage: Int, toPage: Int, fraction: Float) -> T
    ): T {
        val count = pageCount
        if (count <= 0) return interpolate(0, 0, 0f)
        val maxPage = count - 1
        val clamped = positionAnim.value.coerceIn(0f, maxPage.toFloat())
        val from = floor(clamped).toInt().coerceIn(0, maxPage)
        val to = ceil(clamped).toInt().coerceIn(0, maxPage)
        val fraction = if (from == to) 0f else (clamped - from).coerceIn(0f, 1f)
        return interpolate(from, to, fraction)
    }

    /**
     * Smoothly interpolates an ARGB color between adjacent pages in lockstep with the user's drag
     * position (e.g. morphing a backdrop, toolbar, or indicator tint while swiping between pages).
     * Tracked on the immediate lane.
     */
    public fun interpolateColor(colorForPage: (page: Int) -> Int): Int =
        betweenPages { from, to, fraction ->
            val c1 = colorForPage(from)
            if (from == to || fraction <= 0f) return@betweenPages c1
            val c2 = colorForPage(to)
            if (fraction >= 1f) return@betweenPages c2
            lerpArgb(c1, c2, fraction)
        }

    /** `true` while the user is dragging or a snap/programmatic spring is in flight. Tracked. */
    public val isScrollInProgress: Boolean
        get() = draggingSignal.value || positionAnim.isRunning

    /** `true` when there is a previous page to scroll toward. Tracked. */
    public val canScrollBackward: Boolean
        get() = pageCount > 1 && positionAnim.value > 0.001f

    /** `true` when there is a next page to scroll toward. Tracked. */
    public val canScrollForward: Boolean
        get() {
            val count = pageCount
            return count > 1 && positionAnim.value < (count - 1) - 0.001f
        }

    /**
     * Jumps immediately to [page] (plus optional [pageOffsetFraction] in `-0.5f..0.5f`), cancelling
     * any in-flight drag settle or animation.
     */
    public fun scrollToPage(page: Int, pageOffsetFraction: Float = 0f) {
        val count = untrack { pageCount }
        if (count <= 0) return
        val clampedPage = page.coerceIn(0, count - 1)
        val clampedOffset = pageOffsetFraction.coerceIn(-0.5f, 0.5f)
        val dest = (clampedPage + clampedOffset).coerceIn(0f, (count - 1).toFloat())
        settleGeneration++
        draggingSignal.value = false
        positionAnim.snapTo(dest)
        targetPageSignal.value = clampedPage
        settledPageSignal.value = clampedPage
    }

    /**
     * Smoothly animates to [page] (plus optional [pageOffsetFraction] in `-0.5f..0.5f`) using
     * [spring] on `crow-motion`. Yields immediately if the user grabs the pager.
     */
    public fun animateScrollToPage(
        page: Int,
        pageOffsetFraction: Float = 0f,
        spring: Spring = PagerDefaults.SnapSpring,
    ) {
        val count = untrack { pageCount }
        if (count <= 0) return
        val clampedPage = page.coerceIn(0, count - 1)
        val clampedOffset = pageOffsetFraction.coerceIn(-0.5f, 0.5f)
        val dest = (clampedPage + clampedOffset).coerceIn(0f, (count - 1).toFloat())
        draggingSignal.value = false
        targetPageSignal.value = clampedPage
        val gen = ++settleGeneration
        if (abs(dest - positionAnim.peek()) <= 0.001f) {
            positionAnim.snapTo(dest)
            settledPageSignal.value = clampedPage
            return
        }
        positionAnim.animateTo(dest, spring) { finished ->
            if (finished && gen == settleGeneration) {
                settledPageSignal.value = clampedPage
            }
        }
    }

    /**
     * Creates a [BackPreview] that scrubs the pager continuously from its current page toward
     * [targetPage] during a predictive back gesture, springing back on cancel and carrying the
     * gesture's velocity into the subsequent [animateScrollToPage] on commit.
     *
     * Returns `null` when the pager is empty or already at [targetPage]. Pair with
     * [crow.runtime.onBack] to let predictive back animate a multi-page shell back to its home
     * page.
     */
    public fun backPreview(
        targetPage: Int,
        spring: Spring = PagerDefaults.SnapSpring,
    ): BackPreview? {
        val count = untrack { pageCount }
        if (count <= 0) return null
        val dest = targetPage.coerceIn(0, count - 1)
        val startPos = positionAnim.peek()
        if (abs(startPos - dest.toFloat()) <= 0.001f) return null

        settleGeneration++
        positionAnim.snapTo(startPos)
        draggingSignal.value = true
        var lastSpeedPxPerSec = 0f

        return object : BackPreview {
            override fun progress(event: BackEvent) {
                val p = event.progress.coerceIn(0f, 1f)
                lastSpeedPxPerSec = abs(event.velocityX)
                val next = startPos + (dest.toFloat() - startPos) * p
                positionAnim.snapTo(next)
            }

            override fun cancel() {
                draggingSignal.value = false
                val curCount = untrack { pageCount }
                if (curCount <= 0) return
                val backTo = startPos.roundToInt().coerceIn(0, curCount - 1)
                targetPageSignal.value = backTo
                val gen = ++settleGeneration
                positionAnim.animateTo(backTo.toFloat(), spring) { finished ->
                    if (finished && gen == settleGeneration) {
                        settledPageSignal.value = backTo
                    }
                }
            }

            override fun commit() {
                draggingSignal.value = false
                val stride = stridePx
                val dir = if (dest.toFloat() >= startPos) 1f else -1f
                val pageVel =
                    if (stride > 0f) (lastSpeedPxPerSec / stride).coerceIn(0f, 12f) * dir else 0f
                positionAnim.snapTo(positionAnim.peek(), velocity = pageVel)
            }
        }
    }

    internal fun clampToPageCount(count: Int) {
        if (count <= 0) {
            if (positionAnim.peek() != 0f) positionAnim.snapTo(0f)
            if (settledPageSignal.peek() != 0) settledPageSignal.value = 0
            if (targetPageSignal.peek() != 0) targetPageSignal.value = 0
            return
        }
        val maxPage = count - 1
        val cur = positionAnim.peek()
        if (cur < 0f || cur > maxPage.toFloat()) {
            val clamped = cur.coerceIn(0f, maxPage.toFloat())
            positionAnim.snapTo(clamped)
        }
        val clampedInt = positionAnim.peek().roundToInt().coerceIn(0, maxPage)
        if (settledPageSignal.peek() > maxPage) settledPageSignal.value = clampedInt
        if (targetPageSignal.peek() > maxPage) targetPageSignal.value = clampedInt
    }

    internal fun onDragStart() {
        settleGeneration++
        if (positionAnim.isRunning) {
            positionAnim.snapTo(positionAnim.peek())
        }
        draggingSignal.value = true
    }

    internal fun onDragDelta(deltaPx: Float): Float {
        val stride = stridePx
        val count = untrack { pageCount }
        if (stride <= 0f || count <= 0) return 0f
        val maxPage = (count - 1).toFloat()
        val cur = positionAnim.peek()
        // Swiping left (negative deltaPx) advances page index (positive page delta). The edges are
        // hard stops: there is nothing beyond the first or last page to reveal.
        val next = (cur - deltaPx / stride).coerceIn(0f, maxPage)
        positionAnim.snapTo(next)
        return (cur - next) * stride
    }

    internal fun onNestedPreScrollDelta(deltaPx: Float, startPage: Float): Float {
        val stride = stridePx
        if (stride <= 0f || deltaPx == 0f) return 0f
        val cur = positionAnim.peek()
        val displacement = cur - startPage
        if (abs(displacement) <= 0.0001f) return 0f
        return when {
            displacement > 0f && deltaPx > 0f -> {
                val consumed = deltaPx.coerceAtMost(displacement * stride)
                positionAnim.snapTo((cur - consumed / stride).coerceAtLeast(startPage))
                consumed
            }
            displacement < 0f && deltaPx < 0f -> {
                val consumed = (-deltaPx).coerceAtMost(-displacement * stride)
                positionAnim.snapTo((cur + consumed / stride).coerceAtMost(startPage))
                -consumed
            }
            else -> 0f
        }
    }

    internal fun cancelNestedDragAt(startPage: Float) {
        draggingSignal.value = false
        positionAnim.snapTo(startPage)
    }

    internal fun onDragStop(velocityPxPerSec: Float, spring: Spring) {
        draggingSignal.value = false
        val stride = stridePx
        val count = untrack { pageCount }
        if (count <= 0) return
        val maxPage = count - 1
        val cur = positionAnim.peek()
        val thresholdPx = PagerDefaults.FlingVelocityThreshold.value * density
        // Positive velocityPxPerSec means dragging right/down (toward previous page).
        val target =
            when {
                cur < 0f -> 0
                cur > maxPage.toFloat() -> maxPage
                velocityPxPerSec <= -thresholdPx -> ceil(cur).toInt().coerceIn(0, maxPage)
                velocityPxPerSec >= thresholdPx -> floor(cur).toInt().coerceIn(0, maxPage)
                else -> cur.roundToInt().coerceIn(0, maxPage)
            }
        val pageVelocity = if (stride > 0f) (-velocityPxPerSec / stride).coerceIn(-12f, 12f) else 0f
        positionAnim.snapTo(cur, velocity = pageVelocity)
        targetPageSignal.value = target
        val gen = ++settleGeneration
        positionAnim.animateTo(target.toFloat(), spring) { finished ->
            if (finished && gen == settleGeneration) {
                settledPageSignal.value = target
            }
        }
    }
}

private fun lerpArgb(start: Int, end: Int, fraction: Float): Int {
    val t = fraction.coerceIn(0f, 1f)
    val a1 = (start ushr 24) and 0xFF
    val r1 = (start ushr 16) and 0xFF
    val g1 = (start ushr 8) and 0xFF
    val b1 = start and 0xFF
    val a2 = (end ushr 24) and 0xFF
    val r2 = (end ushr 16) and 0xFF
    val g2 = (end ushr 8) and 0xFF
    val b2 = end and 0xFF
    val a = (a1 + (a2 - a1) * t).roundToInt().coerceIn(0, 255)
    val r = (r1 + (r2 - r1) * t).roundToInt().coerceIn(0, 255)
    val g = (g1 + (g2 - g1) * t).roundToInt().coerceIn(0, 255)
    val b = (b1 + (b2 - b1) * t).roundToInt().coerceIn(0, 255)
    return (a shl 24) or (r shl 16) or (g shl 8) or b
}

/**
 * Scope provided to each page of [HorizontalPager] and [VerticalPager].
 *
 * Exposes live, immediate-lane drag metrics ([pageOffset], [absoluteOffset], [pageProgress]) and
 * zero-relayout layer-phase transition modifiers ([pagerScale], [pagerParallax], [pagerDepth],
 * [pagerTilt], [pagerTransition]) that stay coupled 1:1 to the user's finger during drag and spring
 * settle.
 */
public class PagerPageScope
internal constructor(
    /** Zero-based index of this page. */
    public val page: Int,
    /** Axis along which the enclosing pager scrolls. */
    public val orientation: Orientation,
    private val state: PagerState,
    private val layoutDir: Read<LayoutDirection>,
) {
    /**
     * Signed distance of this page from the viewport center in page units (`scrollPosition -
     * page`): `0f` when centered, `-1f` when one page ahead, `+1f` when one page behind. Tracked on
     * the immediate lane.
     */
    public val pageOffset: Float
        get() = state.offsetForPage(page)

    /** Unsigned distance of this page from the viewport center (`abs(pageOffset)`). Tracked. */
    public val absoluteOffset: Float
        get() = abs(pageOffset)

    /**
     * Centeredness of this page in `0f..1f`: `1f` when centered, falling linearly to `0f` when a
     * full page away. Tracked on the immediate lane.
     */
    public val pageProgress: Float
        get() = state.indicatorProgress(page)

    /**
     * Scales and fades this node in lockstep with the user's drag position, running strictly in the
     * layer phase (zero relayouts per frame).
     */
    public fun Modifier.pagerScale(
        minScale: Float = 0.88f,
        minAlpha: Float = 0.65f,
    ): Modifier = graphicsLayer {
        val p = pageProgress
        val s = minScale + (1f - minScale) * p
        scaleX = s
        scaleY = s
        alpha = minAlpha + (1f - minAlpha) * p
    }

    /**
     * Shifts this node along the pager axis at [factor] of the page's travel during drag for 1:1
     * finger-coupled parallax (e.g. hero artwork or floating foreground badges), running strictly
     * in the layer phase.
     */
    public fun Modifier.pagerParallax(factor: Float = 0.35f): Modifier = graphicsLayer {
        val shift = pageOffset.coerceIn(-1.5f, 1.5f) * state.stridePxSignal.value * factor
        if (orientation == Orientation.Horizontal) {
            translationX = if (layoutDir.value == LayoutDirection.Rtl) -shift else shift
        } else {
            translationY = shift
        }
    }

    /**
     * Applies an interactive depth-stack transition: as the user drags forward to the next page,
     * this outgoing page stays centered behind while receding in scale and opacity as the incoming
     * page slides smoothly over it; dragging back reverses the motion 1:1.
     */
    public fun Modifier.pagerDepth(
        minScale: Float = 0.85f,
        minAlpha: Float = 0.35f,
    ): Modifier = graphicsLayer {
        val off = pageOffset
        if (off > 0f) {
            val t = off.coerceIn(0f, 1f)
            val s = 1f - (1f - minScale) * t
            scaleX = s
            scaleY = s
            alpha = 1f - (1f - minAlpha) * t
            val counter = off * state.stridePxSignal.value
            if (orientation == Orientation.Horizontal) {
                translationX = if (layoutDir.value == LayoutDirection.Rtl) -counter else counter
            } else {
                translationY = counter
            }
        }
    }

    /**
     * Tilts this node interactively in degrees coupled 1:1 to [pageOffset] (fan / card deck feel),
     * rotating around `(0.5f, pivotY)` in the layer phase.
     */
    public fun Modifier.pagerTilt(
        maxDegrees: Float = 10f,
        pivotY: Float = 1f,
    ): Modifier = graphicsLayer {
        val clamped = pageOffset.coerceIn(-1.5f, 1.5f)
        transformOriginX = 0.5f
        transformOriginY = pivotY
        val rtl = orientation == Orientation.Horizontal && layoutDir.value == LayoutDirection.Rtl
        rotation = if (rtl) clamped * maxDegrees else -clamped * maxDegrees
    }

    /**
     * Custom interactive drag-driven layer transform: [block] runs on every drag and spring frame
     * in the layer phase with [pageOffset] passed directly into [LayerScope].
     */
    public fun Modifier.pagerTransition(block: LayerScope.(pageOffset: Float) -> Unit): Modifier =
        graphicsLayer {
            block(pageOffset)
        }
}

/**
 * A horizontally swipeable, lazily mounted pager with velocity-continuous `crow-motion` snapping
 * and layer-phase interactive page transforms (zero relayouts during drag or settle).
 *
 * Only pages intersecting the viewport plus [beyondViewportPageCount] neighbors on each side are
 * mounted at any time; off-range pages are disposed cleanly with their child owners. Combine with
 * [contentPadding] and [pageSpacing] to build peeking hero carousels, use [PagerPageScope]'s
 * built-in [PagerPageScope.pagerScale], [PagerPageScope.pagerParallax],
 * [PagerPageScope.pagerDepth], [PagerPageScope.pagerTilt], or [PagerPageScope.pagerTransition]
 * modifiers for 1:1 drag-driven animations, and use [PagerState.betweenPages] /
 * [PagerState.interpolateColor] to animate external headers, backdrops, and indicators smoothly
 * between pages.
 *
 * @param state Controls and observes the active page, offset fraction, and animations.
 * @param modifier Modifier applied to the outer clipped pager viewport.
 * @param contentPadding Padding around the active page slot; adjacent pages peek into this area.
 * @param pageSpacing Gap between adjacent pages along the horizontal axis.
 * @param beyondViewportPageCount Number of extra pages kept mounted on each side of the visible
 *   pages (`1` by default so adjacent pages are ready before the user drags).
 * @param userScrollEnabled Whether touch drags and keyboard arrow keys turn pages.
 * @param snapSpring Spring used when snapping after a drag release.
 * @param key Optional stable key per page index (defaults to the page index itself).
 * @param pageContent `@Ui` content rendered inside [PagerPageScope] for each mounted page index.
 */
@Ui
public fun HorizontalPager(
    @Once state: PagerState,
    @Once modifier: Modifier = Modifier,
    @Once contentPadding: PaddingValues = PaddingValues(0.dp),
    @Once pageSpacing: Dp = 0.dp,
    @Once beyondViewportPageCount: Int = 1,
    userScrollEnabled: Boolean = true,
    @Once snapSpring: Spring = PagerDefaults.SnapSpring,
    @Once key: ((page: Int) -> Any)? = null,
    @Once pageLabels: ((page: Int) -> String)? = null,
    pageContent: @Ui PagerPageScope.(page: Int) -> Unit,
) {
    PagerCore(
        state = state,
        orientation = Orientation.Horizontal,
        modifier = modifier,
        contentPadding = contentPadding,
        pageSpacing = pageSpacing,
        beyondViewportPageCount = beyondViewportPageCount,
        userScrollEnabled = userScrollEnabled,
        snapSpring = snapSpring,
        key = key,
        pageLabels = pageLabels,
        pageContent = pageContent,
    )
}

/**
 * A vertically swipeable, lazily mounted pager with velocity-continuous `crow-motion` snapping and
 * layer-phase interactive page transforms (zero relayouts during drag or settle).
 *
 * See [HorizontalPager] for full parameter and performance details.
 */
@Ui
public fun VerticalPager(
    @Once state: PagerState,
    @Once modifier: Modifier = Modifier,
    @Once contentPadding: PaddingValues = PaddingValues(0.dp),
    @Once pageSpacing: Dp = 0.dp,
    @Once beyondViewportPageCount: Int = 1,
    userScrollEnabled: Boolean = true,
    @Once snapSpring: Spring = PagerDefaults.SnapSpring,
    @Once key: ((page: Int) -> Any)? = null,
    @Once pageLabels: ((page: Int) -> String)? = null,
    pageContent: @Ui PagerPageScope.(page: Int) -> Unit,
) {
    PagerCore(
        state = state,
        orientation = Orientation.Vertical,
        modifier = modifier,
        contentPadding = contentPadding,
        pageSpacing = pageSpacing,
        beyondViewportPageCount = beyondViewportPageCount,
        userScrollEnabled = userScrollEnabled,
        snapSpring = snapSpring,
        key = key,
        pageLabels = pageLabels,
        pageContent = pageContent,
    )
}

@Ui
private fun PagerCore(
    @Once state: PagerState,
    @Once orientation: Orientation,
    @Once modifier: Modifier,
    @Once contentPadding: PaddingValues,
    @Once pageSpacing: Dp,
    @Once beyondViewportPageCount: Int,
    userScrollEnabled: Boolean,
    @Once snapSpring: Spring,
    @Once key: ((page: Int) -> Any)?,
    @Once pageLabels: ((page: Int) -> String)?,
    pageContent: @Ui PagerPageScope.(page: Int) -> Unit,
) {
    val density = displayDensity()
    state.density = density
    val dir = layoutDirection()
    val spacingPx = pageSpacing.value * density
    var pageMainPx by signal(0f)

    // Keep state clamped whenever the reactive pageCount shrinks or grows.
    renderEffect({ state.pageCount }) { count, _ ->
        state.clampToPageCount(count)
    }

    val horizontal = orientation == Orientation.Horizontal
    fun isRtlHorizontal(): Boolean = horizontal && untrack { dir.value == LayoutDirection.Rtl }

    val dragState =
        object : DraggableState {
            override fun dispatchRawDelta(delta: Float): Float {
                val rtl = isRtlHorizontal()
                val consumed = state.onDragDelta(if (rtl) -delta else delta)
                return if (rtl) -consumed else consumed
            }
        }

    var pagerDraggingOwn = false
    var nestedDragging = false
    var nestedStartPage = 0f

    val nestedScrollConnection =
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (!nestedDragging || pagerDraggingOwn || source != NestedScrollSource.Drag)
                    return Offset.Zero
                if (!untrack { userScrollEnabled }) return Offset.Zero
                val axisDelta = if (horizontal) available.x else available.y
                val rtl = isRtlHorizontal()
                val logicalConsumed =
                    state.onNestedPreScrollDelta(
                        if (rtl) -axisDelta else axisDelta,
                        nestedStartPage,
                    )
                val consumed = if (rtl) -logicalConsumed else logicalConsumed
                if (consumed != 0f && abs(state.continuousPage - nestedStartPage) <= 0.0005f) {
                    nestedDragging = false
                    state.cancelNestedDragAt(nestedStartPage)
                }
                return if (horizontal) Offset(consumed, 0f) else Offset(0f, consumed)
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (pagerDraggingOwn || source != NestedScrollSource.Drag) return Offset.Zero
                if (!untrack { userScrollEnabled }) return Offset.Zero
                val axisDelta = if (horizontal) available.x else available.y
                if (axisDelta == 0f) return Offset.Zero
                val rtl = isRtlHorizontal()
                val logicalDelta = if (rtl) -axisDelta else axisDelta
                if (!nestedDragging) {
                    val canMove =
                        if (logicalDelta < 0f) untrack { state.canScrollForward }
                        else untrack { state.canScrollBackward }
                    if (!canMove) return Offset.Zero
                    nestedDragging = true
                    nestedStartPage = state.continuousPage
                    state.onDragStart()
                }
                val logicalConsumed = state.onDragDelta(logicalDelta)
                val physConsumed = if (rtl) -logicalConsumed else logicalConsumed
                return if (horizontal) Offset(physConsumed, 0f) else Offset(0f, physConsumed)
            }

            override fun onPreFling(available: Velocity): Velocity {
                if (!nestedDragging) return Velocity.Zero
                nestedDragging = false
                val vel = if (horizontal) available.x else available.y
                val rtl = isRtlHorizontal()
                state.onDragStop(if (rtl) -vel else vel, snapSpring)
                return if (horizontal) Velocity(vel, 0f) else Velocity(0f, vel)
            }

            override fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (!nestedDragging) return Velocity.Zero
                nestedDragging = false
                val vel = if (horizontal) available.x else available.y
                val rtl = isRtlHorizontal()
                state.onDragStop(if (rtl) -vel else vel, snapSpring)
                return if (horizontal) Velocity(vel, 0f) else Velocity(0f, vel)
            }
        }

    onCleanup {
        if (nestedDragging) {
            nestedDragging = false
            state.onDragStop(0f, snapSpring)
        }
    }

    val visiblePages = derived {
        val count = state.pageCount
        if (count <= 0) {
            emptyList()
        } else {
            val pos = state.continuousPage.coerceIn(0f, (count - 1).toFloat())
            val beyond = beyondViewportPageCount.coerceAtLeast(0)
            val start = (floor(pos).toInt() - beyond).coerceAtLeast(0)
            val end = (ceil(pos).toInt() + beyond).coerceAtMost(count - 1)
            (start..end).toList()
        }
    }

    Box(
        modifier
            .clip(RectangleShape)
            .nestedScroll(nestedScrollConnection)
            .draggableDynamic(
                state = dragState,
                orientation = orientation,
                enabled = { userScrollEnabled },
                onDragStarted = {
                    pagerDraggingOwn = true
                    state.onDragStart()
                },
                onDragStopped = { velocity ->
                    pagerDraggingOwn = false
                    val rtl = isRtlHorizontal()
                    state.onDragStop(if (rtl) -velocity else velocity, snapSpring)
                },
            )
            .onKeyEvent { event ->
                if (!userScrollEnabled || !event.isActionDown) return@onKeyEvent false
                val rtl = isRtlHorizontal()
                val forwardKey = if (rtl) KeyCodes.DPAD_LEFT else KeyCodes.DPAD_RIGHT
                val backwardKey = if (rtl) KeyCodes.DPAD_RIGHT else KeyCodes.DPAD_LEFT
                when {
                    horizontal && event.platformKeyCode == forwardKey && state.canScrollForward -> {
                        state.animateScrollToPage(state.currentPage + 1, spring = snapSpring)
                        true
                    }
                    horizontal &&
                        event.platformKeyCode == backwardKey &&
                        state.canScrollBackward -> {
                        state.animateScrollToPage(state.currentPage - 1, spring = snapSpring)
                        true
                    }
                    !horizontal &&
                        event.platformKeyCode == KeyCodes.DPAD_DOWN &&
                        state.canScrollForward -> {
                        state.animateScrollToPage(state.currentPage + 1, spring = snapSpring)
                        true
                    }
                    !horizontal &&
                        event.platformKeyCode == KeyCodes.DPAD_UP &&
                        state.canScrollBackward -> {
                        state.animateScrollToPage(state.currentPage - 1, spring = snapSpring)
                        true
                    }
                    else -> false
                }
            }
            .semantics {
                role = Role.Pager
                action("Next page", available = { state.canScrollForward }) {
                    state.animateScrollToPage(state.currentPage + 1, spring = snapSpring)
                    true
                }
                action("Previous page", available = { state.canScrollBackward }) {
                    state.animateScrollToPage(state.currentPage - 1, spring = snapSpring)
                    true
                }
            }
            .then(
                PagerSemanticsModifier(
                    outer = Modifier,
                    state = state,
                    userScrollEnabled = { userScrollEnabled },
                    snapSpring = snapSpring,
                    pageLabels = pageLabels,
                )
            )
    ) {
        // Inner padded slot establishes the exact page size while allowing adjacent pages to peek
        // into the outer clipped viewport's contentPadding region.
        Box(
            Modifier.fillMaxSize().padding(contentPadding).onSizeChanged { w, h ->
                val main = if (horizontal) w.toFloat() else h.toFloat()
                pageMainPx = main
                state.stridePx = (main + spacingPx).coerceAtLeast(1f)
            }
        ) {
            MountedPages(
                visiblePages.value,
                key = { page -> key?.invoke(page) ?: page },
                exists = { page -> page < state.pageCount },
            ) { page ->
                val pageScope =
                    PagerPageScope(
                        page = page,
                        orientation = orientation,
                        state = state,
                        layoutDir = dir,
                    )
                lateinit var pageOwner: Owner
                Box(
                    Modifier.fillMaxSize()
                        // Neighbours stay mounted for swiping but are off screen: a screen reader
                        // must only reach the page the user sees (their layout bounds overlap it).
                        .semantics { hidden { page != state.currentPage } }
                        .graphicsLayer {
                            val stride = pageMainPx + spacingPx
                            val offsetPx = (page - state.continuousPage) * stride
                            if (horizontal) {
                                translationX =
                                    if (dir.value == LayoutDirection.Rtl) -offsetPx else offsetPx
                            } else {
                                translationY = offsetPx
                            }
                        }
                ) {
                    val uiScope = currentUiScope()
                    root {
                        pageOwner = currentOwner()!!
                        pageOwner.setActive(isPageActive(state, page))
                        invokeUi({ pageScope.pageContent(page) }, uiScope)
                    }
                }
                renderEffect({ isPageActive(state, page) }) { active, _ ->
                    pageOwner.setActive(active)
                }
            }
        }
    }
}

/** `For`, but a page swiped out of the mounted window keeps its saved values for its return. */
@Ui
private fun MountedPages(
    pages: List<Int>,
    @Once key: (page: Int) -> Any?,
    @Once exists: (page: Int) -> Boolean,
    content: @Ui (page: Int) -> Unit,
) {
    keyedList(currentUiScope(), { pages }, { _, page -> key(page) }, mayReturn = exists) { page, scope ->
        invokeUi({ content(page.value) }, scope)
    }
}

private fun isPageActive(state: PagerState, page: Int): Boolean {
    val count = state.pageCount
    if (count <= 0) return false
    val pos = state.continuousPage.coerceIn(0f, (count - 1).toFloat())
    return page == state.currentPage ||
        page == state.targetPage ||
        abs(pos - page) < 1f - 1e-4f
}

private class PagerSemanticsModifier(
    outer: Modifier,
    private val state: PagerState,
    private val userScrollEnabled: () -> Boolean,
    private val snapSpring: Spring,
    private val pageLabels: ((page: Int) -> String)?,
) : Modifier(outer) {
    override fun applySelf(node: crow.ui.node.LNode, env: UiEnv) {
        node.pagerLabelProvider = pageLabels
        node.pagerSelectPage = { page ->
            val count = untrack { state.pageCount }
            if (!untrack { userScrollEnabled() } || page !in 0 until count) {
                false
            } else {
                state.animateScrollToPage(page, spring = snapSpring)
                true
            }
        }
        renderEffect({ state.pageCount to state.currentPage }) { (count, cur), _ ->
            node.pagerCount = count
            node.pagerCurrentPage = cur
        }
    }
}
