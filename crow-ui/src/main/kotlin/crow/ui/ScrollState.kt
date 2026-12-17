package crow.ui

import crow.motion.Animatable
import crow.motion.Spring
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Owner
import crow.signals.Signal
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.runWithOwner
import crow.ui.node.LNode
import kotlin.math.roundToInt

/**
 * Readable and drivable scroll state for [VerticalScroll] and [HorizontalScroll] (RFC §9).
 *
 * [value] and [maxValue] are immediate-lane signals: reading them inside [Modifier.graphicsLayer]
 * or a color binding updates only the layer or draw phase without re-measuring or remounting.
 *
 * [scrollTo] jumps immediately (cancelling any active fling or scroll animation), and
 * [animateScrollTo] springs smoothly via `crow-motion` and yields immediately to a user touch.
 * Calling [scrollTo] or [animateScrollTo] must happen on the UI thread; attachment cleans up
 * automatically when the scroll container's owner disposes.
 *
 * @param initial Initial scroll offset in pixels (clamped to `>= 0`), applied once the scroll
 *   container establishes [maxValue].
 */
public class ScrollState(initial: Int = 0) {
    private val clampedInitial = initial.coerceAtLeast(0)
    private var valueState: Int = clampedInitial
    private var maxValueState: Int = 0
    private var valueSignal: Signal<Int>? = null
    private var maxValueSignal: Signal<Int>? = null
    private var anim: Animatable? = null
    private var attachOwner: Owner? = null
    private var animBoundOwner: Owner? = null

    private var node: LNode? = null
    private var horizontal: Boolean = false
    private var pendingScrollTo: Int? = if (clampedInitial > 0) clampedInitial else null
    private var isAnimating: Boolean = false

    private fun setValue(next: Int) {
        if (valueState == next && valueSignal == null) return
        valueState = next
        valueSignal?.value = next
    }

    private fun setMaxValue(next: Int) {
        if (maxValueState == next && maxValueSignal == null) return
        maxValueState = next
        maxValueSignal?.value = next
    }

    private fun ensureAnim(): Animatable {
        val a = anim ?: Animatable(valueState.toFloat(), threshold = 0.5f).also { anim = it }
        bindAnimIfAttached(a)
        return a
    }

    private fun bindAnimIfAttached(a: Animatable) {
        val owner = attachOwner ?: return
        if (animBoundOwner === owner || owner.isDisposed) return
        animBoundOwner = owner
        runWithOwner(owner) {
            renderEffect({ a.value }) { animatedPx, previous ->
                if (previous != null && isAnimating) {
                    val attached = node ?: return@renderEffect
                    setNodeScroll(attached, animatedPx.roundToInt().coerceIn(0, nodeMax(attached)))
                }
            }
        }
    }

    /** Current scroll offset in pixels (`0..maxValue`). Tracked. */
    public val value: Int
        get() =
            (valueSignal
                    ?: externalSignal(valueState, Equality.Structural, Lane.Immediate).also {
                        valueSignal = it
                    })
                .value

    /** Maximum scroll offset in pixels (content size minus viewport size, `>= 0`). Tracked. */
    public val maxValue: Int
        get() =
            (maxValueSignal
                    ?: externalSignal(maxValueState, Equality.Structural, Lane.Immediate).also {
                        maxValueSignal = it
                    })
                .value

    /** True while an [animateScrollTo] spring is in flight. Tracked. */
    public val isScrollInProgress: Boolean
        // Only the Animatable, so an observer sees a later animation start; the effect that moves
        // the node is bound by animateScrollTo, never from a getter that may run inside a derived.
        get() =
            (anim ?: Animatable(valueState.toFloat(), threshold = 0.5f).also { anim = it })
                .isRunning

    /**
     * Jumps immediately to [px] (clamped to `0..maxValue`), cancelling any active fling or running
     * [animateScrollTo]. If called before the container's first layout, the offset is applied as
     * soon as layout establishes [maxValue].
     */
    public fun scrollTo(px: Int) {
        val target = px.coerceAtLeast(0)
        stopAnimation()
        val n = node
        if (n == null) {
            pendingScrollTo = target
            setValue(target)
            return
        }
        n.cancelHostFling()
        val max = nodeMax(n)
        if (max == 0 && target > 0) {
            // Container hasn't laid out scrollable content yet; apply once maxValue becomes > 0.
            pendingScrollTo = target
            return
        }
        pendingScrollTo = null
        setNodeScroll(n, target.coerceIn(0, max))
    }

    /**
     * Animates the scroll offset to [px] (clamped to `0..maxValue`) using [spring] on
     * `crow-motion`. Cancels any active fling and yields immediately if the user touches the scroll
     * container. Lands exactly on the clamped target when the spring settles.
     */
    public fun animateScrollTo(px: Int, spring: Spring = Spring.Default) {
        val n = node
        if (n == null) {
            scrollTo(px)
            return
        }
        n.cancelHostFling()
        val max = nodeMax(n)
        if (max == 0 && px > 0) {
            pendingScrollTo = px.coerceAtLeast(0)
            return
        }
        pendingScrollTo = null
        val target = px.coerceIn(0, max)
        val start = nodeScroll(n)
        if (start == target) {
            stopAnimation()
            return
        }
        val a = ensureAnim()
        isAnimating = false
        a.snapTo(start.toFloat())
        isAnimating = true
        a.animateTo(target.toFloat(), spring) { finished ->
            isAnimating = false
            if (finished) {
                val attached = node
                if (attached != null) {
                    setNodeScroll(attached, target.coerceIn(0, nodeMax(attached)))
                }
            }
        }
    }

    /**
     * Attaches this state to a [VerticalScroll] or [HorizontalScroll] node within the current
     * owner.
     */
    @PublishedApi
    internal fun attach(scrollNode: LNode) {
        node?.setScrollStateHooks(null, null)
        node = scrollNode
        attachOwner = currentOwner()
        horizontal = scrollNode.offsetsChildrenX
        scrollNode.setScrollStateHooks(
            onChange = ::onNodeScrollChanged,
            onTouchInterrupt = ::interruptByTouch,
        )
        val currentMax = nodeMax(scrollNode)
        setMaxValue(currentMax)
        val pending = pendingScrollTo
        if (pending != null && currentMax > 0) {
            val target = pending.coerceIn(0, currentMax)
            pendingScrollTo = null
            setNodeScroll(scrollNode, target)
        } else {
            setValue(nodeScroll(scrollNode))
        }
        anim?.let { bindAnimIfAttached(it) }
        onCleanup { detach(scrollNode) }
    }

    private fun detach(scrollNode: LNode) {
        if (node !== scrollNode) return
        stopAnimation()
        scrollNode.setScrollStateHooks(null, null)
        node = null
        attachOwner = null
        animBoundOwner = null
    }

    private fun onNodeScrollChanged(v: Int, max: Int) {
        setMaxValue(max)
        val pending = pendingScrollTo
        if (pending != null && max > 0) {
            pendingScrollTo = null
            val n = node
            if (n != null) {
                val target = pending.coerceIn(0, max)
                if (target != v) {
                    setNodeScroll(n, target)
                    return
                }
            }
        }
        setValue(v)
    }

    private fun interruptByTouch(): Boolean {
        if (!isAnimating) return false
        stopAnimation()
        return true
    }

    private fun stopAnimation() {
        val wasAnimating = isAnimating
        isAnimating = false
        val a = anim ?: return
        if (wasAnimating) {
            val current = node?.let(::nodeScroll) ?: valueState
            a.snapTo(current.toFloat())
        }
    }

    private fun nodeScroll(n: LNode): Int = if (horizontal) n.scrollX else n.scrollY

    private fun nodeMax(n: LNode): Int = if (horizontal) n.maxScrollX else n.maxScrollY

    private fun setNodeScroll(n: LNode, px: Int) {
        if (horizontal) n.scrollX = px else n.scrollY = px
        setValue(nodeScroll(n))
    }
}

/**
 * Requests that every enclosing [VerticalScroll] and [HorizontalScroll] container scroll just
 * enough to make the node attached via [Modifier.bringIntoViewRequester] visible (RFC §9). Note:
 * lazy containers ([LazyColumn], [LazyRow], [LazyVerticalGrid]) are not scrolled by this requester.
 *
 * Attach one requester to a single node (detaches automatically on owner cleanup):
 * ```kotlin
 * val requester = BringIntoViewRequester()
 * Box(Modifier.bringIntoViewRequester(requester)) { … }
 * // later, e.g. on focus or click (UI thread):
 * requester.bringIntoView()
 * ```
 */
public class BringIntoViewRequester {
    internal var node: LNode? = null

    /**
     * Scrolls every enclosing [VerticalScroll] and [HorizontalScroll] from innermost to outermost
     * by the minimum distance needed so the attached node's bounds lie inside each viewport
     * (cancelling any active fling or scroll animation). Must be called on the UI thread; does
     * nothing if not attached.
     */
    public fun bringIntoView() {
        val target = node ?: return
        bringNodeIntoView(target)
    }
}

/** Scrolls every enclosing [VerticalScroll] and [HorizontalScroll] container to reveal [target]. */
internal fun bringNodeIntoView(target: LNode) {
    var left = 0
    var top = 0
    var right = target.measuredWidth
    var bottom = target.measuredHeight
    var child = target
    var parent = target.parent
    while (parent != null) {
        left += child.x
        right += child.x
        top += child.y
        bottom += child.y
        if (parent.offsetsChildrenY) {
            val viewTop = parent.scrollY
            val viewBottom = viewTop + parent.measuredHeight
            val dy = minimalScrollDelta(top, bottom, viewTop, viewBottom)
            if (dy != 0) {
                parent.cancelHostFling()
                parent.interruptScrollAnimation()
                parent.scrollY = parent.scrollY + dy
            }
            // Translate target rect into this container's visible viewport coordinates
            // before walking into outer enclosing containers.
            val applied = parent.scrollY
            top -= applied
            bottom -= applied
        }
        if (parent.offsetsChildrenX) {
            val rtl = parent.effectiveRtl()
            val viewLeft = parent.childScrollOffsetX
            val viewRight = viewLeft + parent.measuredWidth
            val dx = minimalScrollDelta(left, right, viewLeft, viewRight, preferEnd = rtl)
            if (dx != 0) {
                parent.cancelHostFling()
                parent.interruptScrollAnimation()
                parent.scrollX = if (rtl) parent.scrollX - dx else parent.scrollX + dx
            }
            val applied = parent.childScrollOffsetX
            left -= applied
            right -= applied
        }
        child = parent
        parent = parent.parent
    }
}

private fun minimalScrollDelta(
    start: Int,
    end: Int,
    viewStart: Int,
    viewEnd: Int,
    preferEnd: Boolean = false,
): Int {
    val oversized = end - start > viewEnd - viewStart
    return when {
        start < viewStart && end > viewEnd -> 0
        start < viewStart -> if (oversized && preferEnd) end - viewEnd else start - viewStart
        end > viewEnd -> if (oversized && !preferEnd) start - viewStart else end - viewEnd
        else -> 0
    }
}

/**
 * Attaches [requester] to this node so calling [BringIntoViewRequester.bringIntoView] scrolls all
 * enclosing scroll containers just enough to bring this node into view.
 */
public fun Modifier.bringIntoViewRequester(requester: BringIntoViewRequester): Modifier =
    BringIntoViewModifier(this, requester)

private class BringIntoViewModifier(
    outer: Modifier,
    private val requester: BringIntoViewRequester,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        requester.node = node
        onCleanup {
            if (requester.node === node) requester.node = null
        }
    }
}

/**
 * Makes this container vertically scrollable (Compose's `Modifier.verticalScroll`), driven and
 * observed by [state]. Requires a bounded incoming height (for example `Modifier.fillMaxSize()`,
 * `Modifier.weight(1f)`, or `Modifier.height(...)`).
 *
 * Configures the container [LNode] directly with zero extra wrapper nodes, preserving the
 * container's own `verticalArrangement`, `horizontalAlignment`, padding, background, and borders.
 *
 * @param state Scroll state tracking offset and maximum scroll distance.
 * @param enabled When `false`, user drag, fling, wheel, and accessibility scrolling are disabled
 *   while programmatic [ScrollState.scrollTo] / [ScrollState.animateScrollTo] still work.
 */
public fun Modifier.verticalScroll(
    state: ScrollState = ScrollState(),
    enabled: Boolean = true,
): Modifier = ScrollContainerModifier(this, state, horizontal = false, enabled = enabled)

/**
 * Makes this container horizontally scrollable (Compose's `Modifier.horizontalScroll`), driven and
 * observed by [state]. Requires a bounded incoming width (for example `Modifier.fillMaxWidth()`,
 * `Modifier.weight(1f)`, or `Modifier.width(...)`).
 *
 * Configures the container [LNode] directly with zero extra wrapper nodes, preserving the
 * container's own `horizontalArrangement`, `verticalAlignment`, padding, background, and borders.
 *
 * @param state Scroll state tracking offset and maximum scroll distance.
 * @param enabled When `false`, user drag, fling, wheel, and accessibility scrolling are disabled
 *   while programmatic [ScrollState.scrollTo] / [ScrollState.animateScrollTo] still work.
 */
public fun Modifier.horizontalScroll(
    state: ScrollState = ScrollState(),
    enabled: Boolean = true,
): Modifier = ScrollContainerModifier(this, state, horizontal = true, enabled = enabled)

private class ScrollContainerModifier(
    outer: Modifier,
    private val state: ScrollState,
    private val horizontal: Boolean,
    private val enabled: Boolean,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.enableScroll(horizontal = horizontal, enabled = enabled)
        state.attach(node)
    }
}
