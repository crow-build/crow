package crow.ui

import crow.motion.Animatable
import crow.motion.Spring
import crow.runtime.LazyItems
import crow.runtime.Once
import crow.runtime.SavedItems
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.runtime.isLiveProp
import crow.runtime.savedItems
import crow.signals.Lane
import crow.signals.Owner
import crow.signals.Read
import crow.signals.Signal
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.signal
import crow.signals.untrack
import crow.ui.node.LNode
import crow.ui.node.LazyGridNode
import crow.ui.node.LazyListNode
import crow.ui.node.PlatformHost
import crow.ui.node.addMeasureHook
import crow.ui.node.discardLayers
import crow.ui.node.hostBeforeDraw
import crow.ui.node.hostTouchDownHooks
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Layout information for one visible item in a [LazyColumn] or [LazyRow] (RFC §11.1).
 *
 * @param index Zero-based index of the item in the list.
 * @param key Stable key produced for the item (or its index when no `key` selector was given).
 * @param offset Item start along the scroll axis relative to the viewport start in px (negative
 *   when partially scrolled past the start).
 * @param size Measured main-axis size of the item in px.
 */
public class LazyListItemInfo
internal constructor(
    public val index: Int,
    public val key: Any?,
    public val offset: Int,
    public val size: Int,
) {
    override fun equals(other: Any?): Boolean =
        other is LazyListItemInfo &&
            index == other.index &&
            key == other.key &&
            offset == other.offset &&
            size == other.size

    override fun hashCode(): Int {
        var r = index
        r = 31 * r + (key?.hashCode() ?: 0)
        r = 31 * r + offset
        r = 31 * r + size
        return r
    }

    override fun toString(): String =
        "LazyListItemInfo(index=$index, key=$key, offset=$offset, size=$size)"
}

/**
 * Snapshot of a [LazyColumn] or [LazyRow]'s layout as of the most recent layout pass.
 *
 * Reading [LazyListState.layoutInfo] is tracked; observers re-run without re-measuring siblings
 * when read in the layer or draw phase.
 */
public class LazyListLayoutInfo
internal constructor(
    /** Items currently intersecting the viewport, in index order. */
    public val visibleItems: List<LazyListItemInfo>,
    /** Total number of items in the list. */
    public val totalItemsCount: Int,
    /** Start of the viewport along the scroll axis (0 px). */
    public val viewportStartOffset: Int,
    /** End of the viewport along the scroll axis (viewport size in px). */
    public val viewportEndOffset: Int,
    /** Main-axis content padding before the first item, in px. */
    public val beforeContentPadding: Int,
    /** Main-axis content padding after the last item, in px. */
    public val afterContentPadding: Int,
) {
    override fun equals(other: Any?): Boolean =
        other is LazyListLayoutInfo &&
            totalItemsCount == other.totalItemsCount &&
            viewportStartOffset == other.viewportStartOffset &&
            viewportEndOffset == other.viewportEndOffset &&
            beforeContentPadding == other.beforeContentPadding &&
            afterContentPadding == other.afterContentPadding &&
            visibleItems == other.visibleItems

    override fun hashCode(): Int {
        var r = visibleItems.hashCode()
        r = 31 * r + totalItemsCount
        r = 31 * r + viewportStartOffset
        r = 31 * r + viewportEndOffset
        r = 31 * r + beforeContentPadding
        r = 31 * r + afterContentPadding
        return r
    }

    internal companion object {
        val Empty: LazyListLayoutInfo = LazyListLayoutInfo(emptyList(), 0, 0, 0, 0, 0)
    }
}

/**
 * Scroll position and layout state of a [LazyColumn] or [LazyRow], readable reactively and drivable
 * programmatically on the UI thread (RFC §11.1).
 *
 * [firstVisibleItemIndex], [firstVisibleItemScrollOffset], [canScrollBackward], [canScrollForward],
 * and [layoutInfo] are tracked reads backed by immediate-lane signals. They publish after each
 * layout pass and flush before draw so layer-phase readers (such as a back-to-top button or
 * elevating top bar) update in the same frame with zero re-measures. Hooks detach automatically
 * when the list's owner disposes.
 *
 * @param initialFirstVisibleItemIndex Initial first visible item index (clamped to `>= 0`).
 * @param initialFirstVisibleItemScrollOffset Initial scroll offset in px past the first visible
 *   item.
 */
public class LazyListState(
    initialFirstVisibleItemIndex: Int = 0,
    initialFirstVisibleItemScrollOffset: Int = 0,
) {
    internal var node: LazyListNode? = null
    private var host: PlatformHost? = null
    private var pendingIndex: Int =
        if (initialFirstVisibleItemIndex > 0 || initialFirstVisibleItemScrollOffset != 0)
            initialFirstVisibleItemIndex
        else -1
    private var pendingOffset: Int = initialFirstVisibleItemScrollOffset

    private var firstIndexValue: Int = initialFirstVisibleItemIndex.coerceAtLeast(0)
    private var firstOffsetValue: Int = initialFirstVisibleItemScrollOffset
    private var canBackwardValue: Boolean = false
    private var canForwardValue: Boolean = false
    private var layoutVersionValue: Int = 0
    private var firstIndexSignal: Signal<Int>? = null
    private var firstOffsetSignal: Signal<Int>? = null
    private var canBackwardSignal: Signal<Boolean>? = null
    private var canForwardSignal: Signal<Boolean>? = null
    private var layoutVersionSignal: Signal<Int>? = null
    private var cachedLayoutInfo: LazyListLayoutInfo? = null
    private var needsFlush = false

    // Smooth programmatic scroll animation driven by crow-motion springs (allocated lazily on
    // first animated scroll or isScrollAnimationRunning observation).
    private var scrollAnim: Animatable? = null
    private var attachOwner: Owner? = null
    private var animBoundToOwner: Owner? = null
    private var animApplied = 0
    private var animActive = false
    private var animGeneration = 0
    private var animTargetIndex = 0
    private var animTargetOffset = 0
    private var animToEnd = false
    private var animSpring: Spring = Spring.Default
    private var suppressProgrammaticNotify = false

    private fun ensureScrollAnim(): Animatable {
        val anim = scrollAnim ?: Animatable(0f, threshold = 0.5f).also { scrollAnim = it }
        bindScrollAnimIfAttached(anim)
        return anim
    }

    private fun bindScrollAnimIfAttached(anim: Animatable) {
        val owner = attachOwner ?: return
        if (animBoundToOwner === owner || owner.isDisposed) return
        animBoundToOwner = owner
        runWithOwner(owner) {
            renderEffect({ anim.value }) { v, _ ->
                if (!animActive) return@renderEffect
                val n = this@LazyListState.node ?: return@renderEffect
                val whole = v.roundToInt()
                val step = whole - animApplied
                if (step != 0) {
                    animApplied = whole
                    n.scrollLayoutBy(step)
                }
            }
        }
    }

    // Internal coordination hooks wired by StickToBottomState.
    internal var stickPinToEnd: (() -> Boolean)? = null
    internal var stickPreserveAnchor: Boolean = false
    internal var onProgrammaticScroll: ((toEnd: Boolean, index: Int, offset: Int) -> Unit)? = null
    internal var onScrollAnimationCancelled: (() -> Unit)? = null

    private val beforeDrawHook: () -> Unit = {
        if (needsFlush) {
            needsFlush = false
            flush()
        }
    }

    private val touchDownHook: () -> Unit = {
        cancelAnimation()
    }

    /**
     * Index of the first visible item. Tracked; updates in the same frame without re-measuring
     * siblings.
     */
    public val firstVisibleItemIndex: Int
        get() {
            val s =
                firstIndexSignal
                    ?: externalSignal(firstIndexValue, lane = Lane.Immediate).also {
                        firstIndexSignal = it
                    }
            return s.value
        }

    /** How far the first visible item is scrolled past the padded start, in px. Tracked. */
    public val firstVisibleItemScrollOffset: Int
        get() {
            val s =
                firstOffsetSignal
                    ?: externalSignal(firstOffsetValue, lane = Lane.Immediate).also {
                        firstOffsetSignal = it
                    }
            return s.value
        }

    /** True when the list can scroll toward its start. Tracked. */
    public val canScrollBackward: Boolean
        get() {
            val s =
                canBackwardSignal
                    ?: externalSignal(canBackwardValue, lane = Lane.Immediate).also {
                        canBackwardSignal = it
                    }
            return s.value
        }

    /** True when the list can scroll toward its end. Tracked. */
    public val canScrollForward: Boolean
        get() {
            val s =
                canForwardSignal
                    ?: externalSignal(canForwardValue, lane = Lane.Immediate).also {
                        canForwardSignal = it
                    }
            return s.value
        }

    /** True when the list is positioned at its end (no more items forward). Tracked. */
    public val isAtEnd: Boolean
        get() = !canScrollForward

    /**
     * True while a programmatic scroll animation (`animateScrollToItem` / `scrollToEnd(animate =
     * true)`) is actively running. Unlike user drag/fling tracking, this reflects programmatic
     * animations only. Tracked.
     */
    public val isScrollAnimationRunning: Boolean
        get() = ensureScrollAnim().isRunning

    /**
     * Scrolls directly (or animates on [spring] when [animate] is `true`) to the very end of the
     * item sequence (the bottom of index `count - 1`, even when the last item is taller than the
     * viewport). For `reverseLayout = true` chat lists where the newest message is at index `0`,
     * use `scrollToItem(0)` / `animateScrollToItem(0)` instead.
     */
    public fun scrollToEnd(animate: Boolean = false, spring: Spring = Spring.Default) {
        val n = node ?: return
        val count = n.items?.count ?: return
        if (count <= 0) return
        val last = count - 1
        if (animate) {
            animateScrollToItemInternal(last, offset = 0, spring = spring, toEnd = true)
        } else {
            suppressProgrammaticNotify = true
            try {
                scrollToItem(last, Int.MAX_VALUE / 4)
            } finally {
                suppressProgrammaticNotify = false
            }
            onProgrammaticScroll?.invoke(true, last, Int.MAX_VALUE / 4)
        }
    }

    /**
     * Snapshot of the currently visible items and viewport metrics. Tracked; lazily built on read.
     */
    public val layoutInfo: LazyListLayoutInfo
        get() {
            val s =
                layoutVersionSignal
                    ?: externalSignal(layoutVersionValue, lane = Lane.Immediate).also {
                        layoutVersionSignal = it
                    }
            s.value // tracked
            return cachedLayoutInfo ?: buildLayoutInfo().also { cachedLayoutInfo = it }
        }

    /**
     * Shows item [index] at the padded start, scrolled [offset] px past it (clamped at the ends).
     */
    public fun scrollToItem(index: Int, offset: Int = 0) {
        if (!suppressProgrammaticNotify) {
            onProgrammaticScroll?.invoke(false, index, offset)
        }
        cancelAnimation()
        val n = node
        if (n == null) {
            pendingIndex = index
            pendingOffset = offset
            val clamped = index.coerceAtLeast(0)
            if (firstIndexValue != clamped) {
                firstIndexValue = clamped
                firstIndexSignal?.value = clamped
            }
            if (firstOffsetValue != offset) {
                firstOffsetValue = offset
                firstOffsetSignal?.value = offset
            }
            return
        }
        n.layout.scrollTo(index, offset)
        n.invalidateLayout()
    }

    /** Requests a layout pass on the attached [LazyListNode] without modifying scroll offsets. */
    internal fun requestRelayout() {
        node?.invalidateLayout()
    }

    /**
     * Smoothly scrolls item [index] to [offset] px past the padded start on [spring], landing
     * exactly at the target. Interrupted immediately by a touch or another scroll call.
     */
    public fun animateScrollToItem(index: Int, offset: Int = 0, spring: Spring = Spring.Default) {
        onProgrammaticScroll?.invoke(false, index, offset)
        animateScrollToItemInternal(index, offset, spring, toEnd = false)
    }

    private fun animateScrollToItemInternal(
        index: Int,
        offset: Int,
        spring: Spring,
        toEnd: Boolean,
    ) {
        cancelAnimation()
        val n = node
        if (n == null || n.layout.placed.isEmpty()) {
            scrollToItem(index, if (toEnd) Int.MAX_VALUE / 4 else offset)
            return
        }
        val count = n.items?.count ?: 0
        if (count == 0) return
        val targetIndex = index.coerceIn(0, count - 1)
        val layout = n.layout
        val placed = layout.placed

        val delta: Int
        val existing = placed.firstOrNull { it.index == targetIndex }
        if (existing != null) {
            delta =
                if (toEnd) {
                    (existing.offset + existing.size) - (n.lastViewportSize - layout.padEnd)
                } else {
                    existing.offset - layout.padStart + offset
                }
        } else {
            var sumSize = 0
            for (p in placed) sumSize += p.size
            val avgSize = maxOf(1, sumSize / placed.size)
            val viewport = n.lastViewportSize.coerceAtLeast(1)
            val itemsInTwoViewports = maxOf(1, (viewport * 2) / avgSize)
            val currentIndex = layout.firstVisibleIndex
            val distanceItems = abs(targetIndex - currentIndex)
            if (distanceItems > itemsInTwoViewports + 1) {
                val jumpIndex =
                    (if (targetIndex > currentIndex) targetIndex - itemsInTwoViewports
                        else targetIndex + itemsInTwoViewports)
                        .coerceIn(0, count - 1)
                layout.scrollTo(jumpIndex, 0)
                delta = (targetIndex - jumpIndex) * avgSize + offset
            } else {
                delta = (targetIndex - currentIndex) * avgSize - layout.firstVisibleOffset + offset
            }
        }

        if (delta == 0 || (delta > 0 && layout.atEnd) || (delta < 0 && layout.atStart)) {
            if (toEnd) {
                if (!layout.atEnd) {
                    layout.scrollTo(targetIndex, Int.MAX_VALUE / 4)
                    n.invalidateLayout()
                }
            } else if (
                layout.firstVisibleIndex != targetIndex || layout.firstVisibleOffset != offset
            ) {
                layout.scrollTo(targetIndex, offset)
                n.invalidateLayout()
            }
            return
        }

        val anim = ensureScrollAnim()
        animTargetIndex = targetIndex
        animTargetOffset = offset
        animToEnd = toEnd
        animSpring = spring
        animApplied = 0
        anim.snapTo(0f)
        animActive = true
        val gen = ++animGeneration
        anim.animateTo(delta.toFloat(), spring) { finished ->
            onAnimationEnd(gen, finished)
        }
    }

    internal fun attach(node: LazyListNode, env: UiEnv) {
        this.node = node
        this.attachOwner = currentOwner()
        node.onBeforeLayout = ::syncBeforeLayout
        node.onLayoutUpdated = ::syncFromLayout
        if (pendingIndex >= 0) {
            node.layout.scrollTo(pendingIndex, pendingOffset)
            pendingIndex = -1
        }
        val h = env.overlays?.view
        this.host = h
        h?.let {
            it.hostBeforeDraw += beforeDrawHook
            it.hostTouchDownHooks += touchDownHook
        }
        scrollAnim?.let { bindScrollAnimIfAttached(it) }
    }

    internal fun detach(node: LazyListNode) {
        if (this.node !== node) return
        cancelAnimation()
        node.onBeforeLayout = null
        node.onLayoutUpdated = null
        node.layout.pinToEnd = false
        node.layout.preserveAnchor = false
        host?.let {
            it.hostBeforeDraw -= beforeDrawHook
            it.hostTouchDownHooks -= touchDownHook
        }
        host = null
        attachOwner = null
        animBoundToOwner = null
        this.node = null
    }

    private fun syncBeforeLayout() {
        val n = node ?: return
        n.layout.pinToEnd = stickPinToEnd?.invoke() == true
        n.layout.preserveAnchor = stickPreserveAnchor
    }

    private fun syncFromLayout() {
        val n = node ?: return
        val l = n.layout
        var wrote = false
        if (firstIndexValue != l.firstVisibleIndex) {
            firstIndexValue = l.firstVisibleIndex
            firstIndexSignal?.let {
                it.value = l.firstVisibleIndex
                wrote = true
            }
        }
        if (firstOffsetValue != l.firstVisibleOffset) {
            firstOffsetValue = l.firstVisibleOffset
            firstOffsetSignal?.let {
                it.value = l.firstVisibleOffset
                wrote = true
            }
        }
        val backward = !l.atStart
        if (canBackwardValue != backward) {
            canBackwardValue = backward
            canBackwardSignal?.let {
                it.value = backward
                wrote = true
            }
        }
        val forward = !l.atEnd
        if (canForwardValue != forward) {
            canForwardValue = forward
            canForwardSignal?.let {
                it.value = forward
                wrote = true
            }
        }
        cachedLayoutInfo = null
        layoutVersionValue++
        layoutVersionSignal?.let {
            it.value = layoutVersionValue
            wrote = true
        }
        if (wrote) needsFlush = true
        refineAnimationIfNeeded(n)
    }

    private fun refineAnimationIfNeeded(n: LazyListNode) {
        if (!animActive) return
        val anim = scrollAnim ?: return
        val l = n.layout
        val targetItem = l.placed.firstOrNull { it.index == animTargetIndex }
        if (targetItem != null) {
            val exactRemaining =
                if (animToEnd) {
                    (targetItem.offset + targetItem.size) - (n.lastViewportSize - l.padEnd)
                } else {
                    targetItem.offset - l.padStart + animTargetOffset
                }
            if ((exactRemaining > 0 && l.atEnd) || (exactRemaining < 0 && l.atStart)) {
                cancelAnimation()
                return
            }
            val currentRemaining = anim.target - animApplied
            if (abs(currentRemaining - exactRemaining) > 1f) {
                val gen = ++animGeneration
                anim.animateTo(animApplied + exactRemaining.toFloat(), animSpring) { finished ->
                    onAnimationEnd(gen, finished)
                }
            }
        } else if (
            (anim.target > animApplied && l.atEnd) ||
                (anim.target < animApplied && l.atStart)
        ) {
            cancelAnimation()
        }
    }

    private fun onAnimationEnd(gen: Int, finished: Boolean) {
        if (gen != animGeneration) return
        val toEnd = animToEnd
        animActive = false
        animToEnd = false
        if (!finished) return
        val n = node ?: return
        val count = n.items?.count ?: 0
        if (count == 0) return
        val clamped = animTargetIndex.coerceIn(0, count - 1)
        if (toEnd) {
            if (!n.layout.atEnd) {
                n.layout.scrollTo(clamped, Int.MAX_VALUE / 4)
                n.invalidateLayout()
            }
        } else if (
            n.layout.firstVisibleIndex != clamped || n.layout.firstVisibleOffset != animTargetOffset
        ) {
            n.layout.scrollTo(clamped, animTargetOffset)
            n.invalidateLayout()
        }
    }

    private fun cancelAnimation() {
        val anim = scrollAnim
        val wasRunning = animActive || (anim?.isRunning == true)
        if (!wasRunning) return
        animGeneration++
        animActive = false
        animToEnd = false
        if (anim != null && anim.isRunning) anim.snapTo(anim.peek())
        onScrollAnimationCancelled?.invoke()
    }

    private fun buildLayoutInfo(): LazyListLayoutInfo {
        val n = node ?: return LazyListLayoutInfo.Empty
        val l = n.layout
        val viewport = n.lastViewportSize
        val placed = l.placed
        val visible = ArrayList<LazyListItemInfo>(placed.size)
        for (p in placed) {
            if (p.offset + p.size > 0 && p.offset < viewport) {
                visible.add(LazyListItemInfo(p.index, p.key, p.offset, p.size))
            }
        }
        return LazyListLayoutInfo(
            visibleItems = visible,
            totalItemsCount = n.items?.count ?: 0,
            viewportStartOffset = 0,
            viewportEndOffset = viewport,
            beforeContentPadding = l.padStart,
            afterContentPadding = l.padEnd,
        )
    }
}

/**
 * A vertically scrolling list that mounts only visible (and near-viewport) items (RFC §11.1).
 *
 * Each visible item mounts once in its own child owner, pauses its effects while kept off screen,
 * and disposes when scrolled well out of view. Items are identified by [key] (index by default; key
 * by a stable ID, not the item value itself; duplicate keys throw [IllegalArgumentException]): when
 * [items] updates, kept keys receive their new value as a live prop and update in place, and
 * insertions above the first visible item preserve the visible anchor.
 *
 * [items] is live; [modifier], [state], and [contentPadding] are `@Once` (though [contentPadding]
 * reads remain reactive in the layout phase). Requires a bounded incoming height (for example,
 * [Modifier.fillMaxSize], [Modifier.height], or [Modifier.weight]). Must be called on the UI thread
 * inside a `@Ui` scope; owner cleanup detaches [state] and disposes all item owners.
 */
@Ui
public fun <T> LazyColumn(
    items: List<T>,
    key: ((T) -> Any?)? = null,
    @Once modifier: Modifier = Modifier,
    @Once state: LazyListState = LazyListState(),
    @Once contentPadding: PaddingValues = NoPadding,
    @Once reverseLayout: Boolean = false,
    content: @Ui (item: T) -> Unit,
) {
    val scope = currentUiScope() as UiNodeScope
    val node = LazyListNode(horizontal = false, reverseLayout = reverseLayout)
    emit(scope, node, modifier)
    bindContentPadding(node, scope.env, contentPadding, node::setContentPadding)
    val live = isLiveProp(items)
    val adapter =
        if (isLiveProp(items)) {
            LazyAdapter<T>(
                node,
                node.nodes,
                node::measureItem,
                "LazyColumn",
                fillCrossWidth = true,
                liveItems = true,
                scope.env,
                currentOwner(),
                wrapperKind = LNode.COLUMN,
                mountLive = { item, itemScope -> invokeUi({ content(item.value) }, itemScope) },
                mountStatic = null,
            )
        } else {
            // A static list never changes: each item gets its value as a plain value (no signal or
            // bindings).
            LazyAdapter<T>(
                node,
                node.nodes,
                node::measureItem,
                "LazyColumn",
                fillCrossWidth = true,
                liveItems = false,
                scope.env,
                currentOwner(),
                wrapperKind = LNode.COLUMN,
                mountLive = null,
                mountStatic = { value, itemScope -> invokeUi({ content(value) }, itemScope) },
            )
        }
    node.items = adapter
    state.attach(node, scope.env)
    if (live) {
        renderEffect({ items }) { list, _ -> adapter.update(list, key) }
    } else {
        adapter.update(untrack { items }, key)
    }
    onCleanup {
        state.detach(node)
        adapter.disposeAll()
    }
}

/**
 * A horizontally scrolling list that mounts only visible (and near-viewport) items (RFC §11.1).
 *
 * Mirrors [LazyColumn] along the horizontal axis: each visible item mounts once in its own child
 * owner and disposes when scrolled well out of view. Items are identified by [key] (index by
 * default; key by a stable ID; duplicate keys throw [IllegalArgumentException]): kept keys receive
 * updated values as live props in place, and insertions before the first visible item preserve the
 * visible anchor.
 *
 * [items] is live; [modifier], [state], and [contentPadding] are `@Once` (though [contentPadding]
 * reads remain reactive in the layout phase). Requires a bounded width (for example,
 * [Modifier.fillMaxWidth], [Modifier.width], or [Modifier.weight]); without an explicit height it
 * wraps its tallest placed item. Must be called on the UI thread inside a `@Ui` scope; owner
 * cleanup detaches [state] and disposes all item owners.
 */
@Ui
public fun <T> LazyRow(
    items: List<T>,
    key: ((T) -> Any?)? = null,
    @Once modifier: Modifier = Modifier,
    @Once state: LazyListState = LazyListState(),
    @Once contentPadding: PaddingValues = NoPadding,
    @Once reverseLayout: Boolean = false,
    content: @Ui (item: T) -> Unit,
) {
    val scope = currentUiScope() as UiNodeScope
    val node = LazyListNode(horizontal = true, reverseLayout = reverseLayout)
    emit(scope, node, modifier)
    bindContentPadding(node, scope.env, contentPadding, node::setContentPadding)
    val live = isLiveProp(items)
    val adapter =
        if (isLiveProp(items)) {
            LazyAdapter<T>(
                node,
                node.nodes,
                node::measureItem,
                "LazyRow",
                fillCrossWidth = false,
                liveItems = true,
                scope.env,
                currentOwner(),
                wrapperKind = LNode.ROW,
                mountLive = { item, itemScope -> invokeUi({ content(item.value) }, itemScope) },
                mountStatic = null,
            )
        } else {
            // A static list never changes: each item gets its value as a plain value (no signal or
            // bindings).
            LazyAdapter<T>(
                node,
                node.nodes,
                node::measureItem,
                "LazyRow",
                fillCrossWidth = false,
                liveItems = false,
                scope.env,
                currentOwner(),
                wrapperKind = LNode.ROW,
                mountLive = null,
                mountStatic = { value, itemScope -> invokeUi({ content(value) }, itemScope) },
            )
        }
    node.items = adapter
    state.attach(node, scope.env)
    if (live) {
        renderEffect({ items }) { list, _ -> adapter.update(list, key) }
    } else {
        adapter.update(untrack { items }, key)
    }
    onCleanup {
        state.detach(node)
        adapter.disposeAll()
    }
}

internal val NoPadding: PaddingValues = PaddingValues()

/**
 * Follows [padding] in the lazy container's layout phase: items scroll through the main-axis sides
 * and rest inside them at the ends; the cross-axis sides inset every item.
 */
internal fun bindContentPadding(
    node: LNode,
    env: UiEnv,
    padding: PaddingValues,
    apply: (left: Int, top: Int, right: Int, bottom: Int) -> Unit,
) {
    if (padding === NoPadding) return
    val px = {
        packPadding(
            env.px(padding.start.value),
            env.px(padding.top.value),
            env.px(padding.end.value),
            env.px(padding.bottom.value),
        )
    }
    val pull = {
        val p = untrack(px)
        apply(paddingSide(p, 0), paddingSide(p, 1), paddingSide(p, 2), paddingSide(p, 3))
    }
    pull()
    node.addMeasureHook(pull) // fresh in the pass that computed it (see LNode.addMeasureHook)
    renderEffect(px) { p, _ ->
        apply(paddingSide(p, 0), paddingSide(p, 1), paddingSide(p, 2), paddingSide(p, 3))
    }
}

/**
 * Layout information for one visible item in a [LazyVerticalGrid] (RFC §11.1).
 *
 * @param index Zero-based index of the item in the grid.
 * @param key Stable key produced for the item (or its index when no `key` selector was given).
 * @param line Zero-based row (line) index.
 * @param column Zero-based column index within the line.
 * @param offset Item top along the scroll axis relative to the viewport start in px.
 * @param crossOffset Item left offset across the grid in px.
 * @param size Measured height of the item in px.
 * @param crossSize Measured column width of the item in px.
 */
public class LazyGridItemInfo
internal constructor(
    public val index: Int,
    public val key: Any?,
    public val line: Int,
    public val column: Int,
    public val offset: Int,
    public val crossOffset: Int,
    public val size: Int,
    public val crossSize: Int,
) {
    override fun equals(other: Any?): Boolean =
        other is LazyGridItemInfo &&
            index == other.index &&
            key == other.key &&
            line == other.line &&
            column == other.column &&
            offset == other.offset &&
            crossOffset == other.crossOffset &&
            size == other.size &&
            crossSize == other.crossSize

    override fun hashCode(): Int {
        var r = index
        r = 31 * r + (key?.hashCode() ?: 0)
        r = 31 * r + line
        r = 31 * r + column
        r = 31 * r + offset
        r = 31 * r + crossOffset
        r = 31 * r + size
        r = 31 * r + crossSize
        return r
    }

    override fun toString(): String =
        "LazyGridItemInfo(index=$index, key=$key, line=$line, column=$column, offset=$offset, crossOffset=$crossOffset, size=$size, crossSize=$crossSize)"
}

/**
 * Snapshot of a [LazyVerticalGrid]'s layout as of the most recent layout pass.
 *
 * Reading [LazyGridState.layoutInfo] is tracked; observers re-run without re-measuring siblings
 * when read in the layer or draw phase.
 */
public class LazyGridLayoutInfo
internal constructor(
    /** Items currently intersecting the viewport, in index order. */
    public val visibleItems: List<LazyGridItemInfo>,
    /** Total number of items in the grid. */
    public val totalItemsCount: Int,
    /** Start of the viewport along the scroll axis (0 px). */
    public val viewportStartOffset: Int,
    /** End of the viewport along the scroll axis (viewport size in px). */
    public val viewportEndOffset: Int,
    /** Main-axis content padding before the first line, in px. */
    public val beforeContentPadding: Int,
    /** Main-axis content padding after the last line, in px. */
    public val afterContentPadding: Int,
) {
    override fun equals(other: Any?): Boolean =
        other is LazyGridLayoutInfo &&
            totalItemsCount == other.totalItemsCount &&
            viewportStartOffset == other.viewportStartOffset &&
            viewportEndOffset == other.viewportEndOffset &&
            beforeContentPadding == other.beforeContentPadding &&
            afterContentPadding == other.afterContentPadding &&
            visibleItems == other.visibleItems

    override fun hashCode(): Int {
        var r = visibleItems.hashCode()
        r = 31 * r + totalItemsCount
        r = 31 * r + viewportStartOffset
        r = 31 * r + viewportEndOffset
        r = 31 * r + beforeContentPadding
        r = 31 * r + afterContentPadding
        return r
    }

    internal companion object {
        val Empty: LazyGridLayoutInfo = LazyGridLayoutInfo(emptyList(), 0, 0, 0, 0, 0)
    }
}

/**
 * Scroll position and layout state of a [LazyVerticalGrid], readable reactively and drivable
 * programmatically on the UI thread (RFC §11.1).
 *
 * [firstVisibleItemIndex], [firstVisibleItemScrollOffset], [canScrollBackward], [canScrollForward],
 * and [layoutInfo] are tracked reads backed by immediate-lane signals. They publish after each
 * layout pass and flush before draw so layer-phase readers update in the same frame with zero
 * re-measures. Hooks detach automatically when the grid's owner disposes.
 *
 * @param initialFirstVisibleItemIndex Initial first visible item index (clamped to `>= 0`).
 * @param initialFirstVisibleItemScrollOffset Initial scroll offset in px past the first visible
 *   line.
 */
public class LazyGridState(
    initialFirstVisibleItemIndex: Int = 0,
    initialFirstVisibleItemScrollOffset: Int = 0,
) {
    internal var node: LazyGridNode? = null
    private var host: PlatformHost? = null
    private var pendingIndex: Int =
        if (initialFirstVisibleItemIndex > 0 || initialFirstVisibleItemScrollOffset != 0)
            initialFirstVisibleItemIndex
        else -1
    private var pendingOffset: Int = initialFirstVisibleItemScrollOffset

    private var firstIndexValue: Int = initialFirstVisibleItemIndex.coerceAtLeast(0)
    private var firstOffsetValue: Int = initialFirstVisibleItemScrollOffset
    private var canBackwardValue: Boolean = false
    private var canForwardValue: Boolean = false
    private var layoutVersionValue: Int = 0
    private var firstIndexSignal: Signal<Int>? = null
    private var firstOffsetSignal: Signal<Int>? = null
    private var canBackwardSignal: Signal<Boolean>? = null
    private var canForwardSignal: Signal<Boolean>? = null
    private var layoutVersionSignal: Signal<Int>? = null
    private var cachedLayoutInfo: LazyGridLayoutInfo? = null
    private var needsFlush = false

    private var scrollAnim: Animatable? = null
    private var attachOwner: Owner? = null
    private var animBoundToOwner: Owner? = null
    private var animApplied = 0
    private var animActive = false
    private var animGeneration = 0
    private var animTargetIndex = 0
    private var animTargetOffset = 0
    private var animSpring: Spring = Spring.Default

    private fun ensureScrollAnim(): Animatable {
        val anim = scrollAnim ?: Animatable(0f, threshold = 0.5f).also { scrollAnim = it }
        bindScrollAnimIfAttached(anim)
        return anim
    }

    private fun bindScrollAnimIfAttached(anim: Animatable) {
        val owner = attachOwner ?: return
        if (animBoundToOwner === owner || owner.isDisposed) return
        animBoundToOwner = owner
        runWithOwner(owner) {
            renderEffect({ anim.value }) { v, _ ->
                if (!animActive) return@renderEffect
                val n = this@LazyGridState.node ?: return@renderEffect
                val whole = v.roundToInt()
                val step = whole - animApplied
                if (step != 0) {
                    animApplied = whole
                    n.scrollBy(step)
                }
            }
        }
    }

    private val beforeDrawHook: () -> Unit = {
        if (needsFlush) {
            needsFlush = false
            flush()
        }
    }

    private val touchDownHook: () -> Unit = {
        cancelAnimation()
    }

    /** Index of the first item in the first visible line. Tracked. */
    public val firstVisibleItemIndex: Int
        get() {
            val s =
                firstIndexSignal
                    ?: externalSignal(firstIndexValue, lane = Lane.Immediate).also {
                        firstIndexSignal = it
                    }
            return s.value
        }

    /** How far the first visible line is scrolled past the padded top, in px. Tracked. */
    public val firstVisibleItemScrollOffset: Int
        get() {
            val s =
                firstOffsetSignal
                    ?: externalSignal(firstOffsetValue, lane = Lane.Immediate).also {
                        firstOffsetSignal = it
                    }
            return s.value
        }

    /** True when the grid can scroll toward the top. Tracked. */
    public val canScrollBackward: Boolean
        get() {
            val s =
                canBackwardSignal
                    ?: externalSignal(canBackwardValue, lane = Lane.Immediate).also {
                        canBackwardSignal = it
                    }
            return s.value
        }

    /** True when the grid can scroll toward the bottom. Tracked. */
    public val canScrollForward: Boolean
        get() {
            val s =
                canForwardSignal
                    ?: externalSignal(canForwardValue, lane = Lane.Immediate).also {
                        canForwardSignal = it
                    }
            return s.value
        }

    /**
     * Snapshot of the currently visible items and viewport metrics. Tracked; lazily built on read.
     */
    public val layoutInfo: LazyGridLayoutInfo
        get() {
            val s =
                layoutVersionSignal
                    ?: externalSignal(layoutVersionValue, lane = Lane.Immediate).also {
                        layoutVersionSignal = it
                    }
            s.value // tracked
            return cachedLayoutInfo ?: buildLayoutInfo().also { cachedLayoutInfo = it }
        }

    /**
     * Shows the line containing item [index] at the padded top, scrolled [offset] px past it
     * (clamped at the ends).
     */
    public fun scrollToItem(index: Int, offset: Int = 0) {
        cancelAnimation()
        val n = node
        if (n == null) {
            pendingIndex = index
            pendingOffset = offset
            val clamped = index.coerceAtLeast(0)
            if (firstIndexValue != clamped) {
                firstIndexValue = clamped
                firstIndexSignal?.value = clamped
            }
            if (firstOffsetValue != offset) {
                firstOffsetValue = offset
                firstOffsetSignal?.value = offset
            }
            return
        }
        n.layout.scrollTo(index, offset)
        n.invalidateLayout()
    }

    /**
     * Smoothly scrolls the line containing item [index] to [offset] px past the padded top on
     * [spring], landing exactly at the target. Interrupted immediately by a touch or another scroll
     * call.
     */
    public fun animateScrollToItem(index: Int, offset: Int = 0, spring: Spring = Spring.Default) {
        cancelAnimation()
        val n = node
        if (n == null || n.layout.placed.isEmpty()) {
            scrollToItem(index, offset)
            return
        }
        val count = n.items?.count ?: 0
        if (count == 0) return
        val targetIndex = index.coerceIn(0, count - 1)
        val layout = n.layout
        val cols = layout.columns
        val targetLine = targetIndex / cols
        val targetLineFirstItem = targetLine * cols
        val placed = layout.placed

        val delta: Int
        val existing = placed.firstOrNull { it.line == targetLine }
        if (existing != null) {
            delta = existing.offset - layout.padStart + offset
        } else {
            var sumLineSlots = 0
            var lineCount = 0
            var lastLine = -1
            for (p in placed) {
                if (p.line != lastLine) {
                    lastLine = p.line
                    sumLineSlots += p.lineSize + layout.verticalSpacing
                    lineCount++
                }
            }
            val avgLineSlot = maxOf(1, if (lineCount > 0) sumLineSlots / lineCount else 1)
            val viewport = n.lastViewportSize.coerceAtLeast(1)
            val linesInTwoViewports = maxOf(1, (viewport * 2) / avgLineSlot)
            val currentLine = layout.firstVisibleIndex / cols
            val distanceLines = abs(targetLine - currentLine)
            if (distanceLines > linesInTwoViewports + 1) {
                val jumpLine =
                    if (targetLine > currentLine) targetLine - linesInTwoViewports
                    else targetLine + linesInTwoViewports
                val jumpIndex = (jumpLine * cols).coerceIn(0, count - 1)
                layout.scrollTo(jumpIndex, 0)
                delta = (targetLine - jumpLine) * avgLineSlot + offset
            } else {
                delta =
                    (targetLine - currentLine) * avgLineSlot - layout.firstVisibleOffset + offset
            }
        }

        if (delta == 0 || (delta > 0 && layout.atEnd) || (delta < 0 && layout.atStart)) {
            if (
                layout.firstVisibleIndex != targetLineFirstItem ||
                    layout.firstVisibleOffset != offset
            ) {
                layout.scrollTo(targetIndex, offset)
                n.invalidateLayout()
            }
            return
        }

        val anim = ensureScrollAnim()
        animTargetIndex = targetIndex
        animTargetOffset = offset
        animSpring = spring
        animApplied = 0
        anim.snapTo(0f)
        animActive = true
        val gen = ++animGeneration
        anim.animateTo(delta.toFloat(), spring) { finished ->
            onAnimationEnd(gen, finished)
        }
    }

    internal fun attach(node: LazyGridNode, env: UiEnv) {
        this.node = node
        this.attachOwner = currentOwner()
        node.onLayoutUpdated = ::syncFromLayout
        if (pendingIndex >= 0) {
            node.layout.scrollTo(pendingIndex, pendingOffset)
            pendingIndex = -1
        }
        val h = env.overlays?.view
        this.host = h
        h?.let {
            it.hostBeforeDraw += beforeDrawHook
            it.hostTouchDownHooks += touchDownHook
        }
        scrollAnim?.let { bindScrollAnimIfAttached(it) }
    }

    internal fun detach(node: LazyGridNode) {
        if (this.node !== node) return
        cancelAnimation()
        node.onLayoutUpdated = null
        host?.let {
            it.hostBeforeDraw -= beforeDrawHook
            it.hostTouchDownHooks -= touchDownHook
        }
        host = null
        attachOwner = null
        animBoundToOwner = null
        this.node = null
    }

    private fun syncFromLayout() {
        val n = node ?: return
        val l = n.layout
        var wrote = false
        if (firstIndexValue != l.firstVisibleIndex) {
            firstIndexValue = l.firstVisibleIndex
            firstIndexSignal?.let {
                it.value = l.firstVisibleIndex
                wrote = true
            }
        }
        if (firstOffsetValue != l.firstVisibleOffset) {
            firstOffsetValue = l.firstVisibleOffset
            firstOffsetSignal?.let {
                it.value = l.firstVisibleOffset
                wrote = true
            }
        }
        val backward = !l.atStart
        if (canBackwardValue != backward) {
            canBackwardValue = backward
            canBackwardSignal?.let {
                it.value = backward
                wrote = true
            }
        }
        val forward = !l.atEnd
        if (canForwardValue != forward) {
            canForwardValue = forward
            canForwardSignal?.let {
                it.value = forward
                wrote = true
            }
        }
        cachedLayoutInfo = null
        layoutVersionValue++
        layoutVersionSignal?.let {
            it.value = layoutVersionValue
            wrote = true
        }
        if (wrote) needsFlush = true
        refineAnimationIfNeeded(n)
    }

    private fun refineAnimationIfNeeded(n: LazyGridNode) {
        if (!animActive) return
        val anim = scrollAnim ?: return
        val l = n.layout
        val targetLine = animTargetIndex / l.columns
        val targetItem = l.placed.firstOrNull { it.line == targetLine }
        if (targetItem != null) {
            val exactRemaining = targetItem.offset - l.padStart + animTargetOffset
            if ((exactRemaining > 0 && l.atEnd) || (exactRemaining < 0 && l.atStart)) {
                cancelAnimation()
                return
            }
            val currentRemaining = anim.target - animApplied
            if (abs(currentRemaining - exactRemaining) > 1f) {
                val gen = ++animGeneration
                anim.animateTo(animApplied + exactRemaining.toFloat(), animSpring) { finished ->
                    onAnimationEnd(gen, finished)
                }
            }
        } else if (
            (anim.target > animApplied && l.atEnd) ||
                (anim.target < animApplied && l.atStart)
        ) {
            cancelAnimation()
        }
    }

    private fun onAnimationEnd(gen: Int, finished: Boolean) {
        if (gen != animGeneration) return
        animActive = false
        if (!finished) return
        val n = node ?: return
        val count = n.items?.count ?: 0
        if (count == 0) return
        val clamped = animTargetIndex.coerceIn(0, count - 1)
        val targetLineFirstItem = (clamped / n.layout.columns) * n.layout.columns
        if (
            n.layout.firstVisibleIndex != targetLineFirstItem ||
                n.layout.firstVisibleOffset != animTargetOffset
        ) {
            n.layout.scrollTo(clamped, animTargetOffset)
            n.invalidateLayout()
        }
    }

    private fun cancelAnimation() {
        val anim = scrollAnim
        if (!animActive && (anim?.isRunning != true)) return
        animGeneration++
        animActive = false
        if (anim != null && anim.isRunning) anim.snapTo(anim.peek())
    }

    private fun buildLayoutInfo(): LazyGridLayoutInfo {
        val n = node ?: return LazyGridLayoutInfo.Empty
        val l = n.layout
        val viewport = n.lastViewportSize
        val placed = l.placed
        val visible = ArrayList<LazyGridItemInfo>(placed.size)
        for (p in placed) {
            if (p.offset + p.size > 0 && p.offset < viewport) {
                visible.add(
                    LazyGridItemInfo(
                        p.index,
                        p.key,
                        p.line,
                        p.column,
                        p.offset,
                        p.crossOffset,
                        p.size,
                        p.crossSize,
                    )
                )
            }
        }
        return LazyGridLayoutInfo(
            visibleItems = visible,
            totalItemsCount = n.items?.count ?: 0,
            viewportStartOffset = 0,
            viewportEndOffset = viewport,
            beforeContentPadding = l.padStart,
            afterContentPadding = l.padEnd,
        )
    }
}

/**
 * A vertically scrolling fixed-column grid that mounts only visible (and near-viewport) items (RFC
 * §11.1).
 *
 * Items are grouped into lines of [columns] equal-width columns (available width minus
 * [horizontalSpacing] gaps, divided by [columns]) with [verticalSpacing] between lines; each line's
 * height matches its tallest item. Each visible item mounts once in its own child owner and
 * disposes when scrolled well out of view. Items are identified by [key] (index by default; key by
 * a stable ID; duplicate keys throw [IllegalArgumentException]): kept keys receive updated values
 * as live props in place.
 *
 * [items] is live; [columns], [modifier], [horizontalSpacing], [verticalSpacing], [state], and
 * [contentPadding] are `@Once` (though [contentPadding] reads remain reactive in the layout phase).
 * Requires a bounded height (for example, [Modifier.fillMaxSize], [Modifier.height], or
 * [Modifier.weight]). Must be called on the UI thread inside a `@Ui` scope; owner cleanup detaches
 * [state] and disposes all item owners.
 */
@Ui
public fun <T> LazyVerticalGrid(
    items: List<T>,
    @Once columns: Int,
    key: ((T) -> Any?)? = null,
    @Once modifier: Modifier = Modifier,
    @Once horizontalSpacing: Dp = 0.dp,
    @Once verticalSpacing: Dp = 0.dp,
    @Once state: LazyGridState = LazyGridState(),
    @Once contentPadding: PaddingValues = NoPadding,
    content: @Ui (item: T) -> Unit,
) {
    val scope = currentUiScope() as UiNodeScope
    val node =
        LazyGridNode(
            columns = columns,
            horizontalSpacingPx = scope.env.px(horizontalSpacing),
            verticalSpacingPx = scope.env.px(verticalSpacing),
        )
    emit(scope, node, modifier)
    bindContentPadding(node, scope.env, contentPadding, node::setContentPadding)
    val live = isLiveProp(items)
    val adapter =
        if (isLiveProp(items)) {
            LazyAdapter<T>(
                node,
                node.nodes,
                node::measureItem,
                "LazyVerticalGrid",
                fillCrossWidth = true,
                liveItems = true,
                scope.env,
                currentOwner(),
                wrapperKind = LNode.BOX,
                mountLive = { item, itemScope -> invokeUi({ content(item.value) }, itemScope) },
                mountStatic = null,
            )
        } else {
            // A static list never changes: each item gets its value as a plain value (no signal or
            // bindings).
            LazyAdapter<T>(
                node,
                node.nodes,
                node::measureItem,
                "LazyVerticalGrid",
                fillCrossWidth = true,
                liveItems = false,
                scope.env,
                currentOwner(),
                wrapperKind = LNode.BOX,
                mountLive = null,
                mountStatic = { value, itemScope -> invokeUi({ content(value) }, itemScope) },
            )
        }
    node.items = adapter
    state.attach(node, scope.env)
    if (live) {
        renderEffect({ items }) { list, _ -> adapter.update(list, key) }
    } else {
        adapter.update(untrack { items }, key)
    }
    onCleanup {
        state.detach(node)
        adapter.disposeAll()
    }
}

// The container moves these wrappers every scroll frame. Record each mounted item once in
// local coordinates so moving it only replays its display list. The normal layer path handles
// child invalidations and size changes, and still draws inline on software and before API 29.
//
// A list's wrapper stacks what the item emits along the list; a grid's cell overlays it.
internal fun lazyItemWrapper(fillCrossWidth: Boolean, kind: Int): LNode =
    LNode(kind).apply {
        if (fillCrossWidth) width = LNode.FILL
        set(LNode.F_PROMOTE, true)
    }

/** Mounts a lazy container's items on demand, keyed, each in its own owner and wrapper node. */
private class LazyAdapter<T>(
    private val container: LNode,
    private val nodes: HashMap<Any?, LNode>,
    private val measureItem: (LNode, Int) -> Int,
    private val componentName: String,
    private val fillCrossWidth: Boolean,
    private val liveItems: Boolean,
    private val env: UiEnv,
    private val parent: Owner?,
    private val wrapperKind: Int,
    private val mountLive: ((item: Read<T>, scope: UiNodeScope) -> Unit)?,
    private val mountStatic: ((item: T, scope: UiNodeScope) -> Unit)?,
) : LazyItems {
    private val saved: SavedItems? = savedItems()
    private val itemParent: Owner? =
        runWithOwner(parent) {
            if (LocalLazyItemInserted.current == false) parent
            else LocalLazyItemInserted(false) { currentOwner() }
        }
    private var values: List<T> = emptyList()
    private var hasKeySelector: Boolean = false
    private var keys: Array<Any?> = emptyArray()
    private var indexByKey: HashMap<Any?, Int>? = null
    private val mounted = HashMap<Any?, Mounted<T>>()
    private val insertions = LazyInsertions()

    private class Mounted<T>(
        val node: LNode,
        val item: Signal<T>?,
        val owner: Owner,
    )

    fun update(values: List<T>, key: ((T) -> Any?)?) {
        val record = insertions.beginUpdate()
        if (key == null) {
            val prevSize = this.values.size
            val prevMap = indexByKey
            if (record) {
                if (prevMap != null) {
                    for (i in values.indices) {
                        if (!prevMap.containsKey(i)) insertions.add(i)
                    }
                } else {
                    for (i in prevSize until values.size) insertions.add(i)
                }
            }
            hasKeySelector = false
            keys = emptyArray()
            indexByKey = null
            this.values = values
            if (liveItems) {
                for ((k, m) in mounted) {
                    val idx = (k as? Int)?.takeIf { it in values.indices } ?: continue
                    m.item?.value = values[idx]
                }
            }
        } else {
            val nextKeys = arrayOfNulls<Any?>(values.size)
            val previous = indexByKey
            val prevWasIndex = !hasKeySelector && this.values.isNotEmpty()
            val prevSize = this.values.size
            val cap = if (values.isEmpty()) 0 else ((values.size / 0.75f).toInt() + 1)
            val next = HashMap<Any?, Int>(cap)
            for ((i, v) in values.withIndex()) {
                val k = key(v)
                next.put(k, i)?.let { j ->
                    throw IllegalArgumentException(
                        "$componentName: duplicate key '$k' at indices $j and $i"
                    )
                }
                nextKeys[i] = k
                if (record) {
                    val existed =
                        if (previous != null) previous.containsKey(k)
                        else prevWasIndex && (k is Int && k in 0 until prevSize)
                    if (!existed) insertions.add(k)
                }
            }
            hasKeySelector = true
            indexByKey = next
            this.values = values
            this.keys = nextKeys
            if (liveItems) {
                for ((k, m) in mounted) next[k]?.let { m.item?.value = values[it] }
            }
        }
        saved?.retain { indexOf(it) >= 0 }
        container.invalidateLayout()
    }

    override val count: Int
        get() = values.size

    override fun key(index: Int): Any? = if (hasKeySelector) keys[index] else index

    override fun indexOf(key: Any?): Int =
        if (hasKeySelector) {
            indexByKey?.get(key) ?: -1
        } else {
            (key as? Int)?.takeIf { it in values.indices } ?: -1
        }

    override fun measure(index: Int, crossSize: Int): Int {
        val k = key(index)
        val m = mounted[k] ?: mountItem(index, k)
        return measureItem(m.node, crossSize)
    }

    private fun mountItem(index: Int, key: Any?): Mounted<T> {
        // Mounted while the container is measured: the host flushed before measuring and no other
        // mount is in progress, so the item builds from a scope of its own at depth 0.
        val wrapper = lazyItemWrapper(fillCrossWidth, wrapperKind)
        container.append(wrapper)
        nodes[key] = wrapper
        val itemSignal = if (liveItems) signal(values[index]) else null
        lateinit var owner: Owner
        val inserted = insertions.isInserted(key)
        fun mount() {
            // Runs inside the item's newly created Owner.
            owner = currentOwner()!!
            val itemScope = UiNodeScope(wrapper, env, null, null, 0)
            if (inserted) {
                LocalLazyItemInserted(true) {
                    if (itemSignal != null) {
                        mountLive?.invoke(itemSignal, itemScope)
                    } else {
                        mountStatic?.invoke(values[index], itemScope)
                    }
                }
            } else if (itemSignal != null) {
                mountLive?.invoke(itemSignal, itemScope)
            } else {
                mountStatic?.invoke(values[index], itemScope)
            }
        }
        runWithOwner(itemParent) {
            if (saved != null) saved.item(key) { mount() } else root { mount() }
        }
        return Mounted(wrapper, itemSignal, owner).also { mounted[key] = it }
    }

    override fun isMounted(index: Int): Boolean = key(index) in mounted

    // An item kept mounted off-screen pauses: its effect bodies wait until it is visible again.
    override fun setVisible(key: Any?, visible: Boolean) {
        mounted[key]?.owner?.setActive(visible)
    }

    override fun retainOnly(keep: Set<Any?>) {
        val iterator = mounted.entries.iterator()
        while (iterator.hasNext()) {
            val (k, m) = iterator.next()
            if (k in keep) continue
            // Scrolled away, not removed: its saved values wait for it to mount again.
            if (saved != null && !closing && indexOf(k) >= 0) saved.keep(k)
            m.owner.dispose()
            container.remove(m.node)
            m.node.discardLayers()
            nodes.remove(k)
            iterator.remove()
        }
        insertions
            .endLayout() // called once per layout pass: later mounts are scrolls, not insertions
    }

    private var closing = false

    fun disposeAll() {
        closing = true
        retainOnly(emptySet())
    }
}
