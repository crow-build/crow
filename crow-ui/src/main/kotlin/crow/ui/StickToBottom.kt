package crow.ui

import crow.motion.Spring
import crow.signals.Lane
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.untrack
import crow.ui.node.LNode
import crow.ui.node.addNestedScrollConnection

/**
 * Reactive scroll-pinning primitive (ui-sdk's `createStickToBottom`) over [LazyListState] for
 * streaming chat conversations, live logs, and activity feeds.
 *
 * While [isStuck] is `true`, newly appended items, height growth of the last item (such as
 * streaming assistant text wrapping to new lines), and viewport shrinks (such as the IME keyboard
 * animating open) keep the list anchored to its bottom edge. Scrolling upward toward older items
 * immediately releases [isStuck] so the user can read history undisturbed; scrolling back down
 * within [thresholdPx] of the bottom edge or calling [jumpToBottom] re-engages sticky following.
 *
 * Attach via [Modifier.stickToBottom] on the [LazyColumn] (or an enclosing container):
 * ```kotlin
 * val listState = LazyListState()
 * val stickToBottom = StickToBottomState(listState)
 * LazyColumn(Modifier.fillMaxSize().stickToBottom(stickToBottom), state = listState) { ... }
 * ```
 *
 * All state properties and actions must be accessed on the UI thread.
 *
 * @param listState The [LazyListState] driven and observed by this controller.
 * @param initialStuck Whether the list begins pinned to the bottom edge.
 * @param thresholdPx Maximum distance in pixels from the bottom edge that still counts as "at
 *   bottom" when the user scrolls back down (clamped to `>= 0`).
 * @param reverseLayout Set to `true` when the attached [LazyColumn] uses `reverseLayout = true`
 *   (newest item at index `0` anchored to the bottom edge).
 */
public class StickToBottomState(
    public val listState: LazyListState,
    initialStuck: Boolean = true,
    thresholdPx: Int = DEFAULT_THRESHOLD_PX,
    public val reverseLayout: Boolean = false,
) {
    /** Distance threshold in pixels from the bottom edge used to re-engage sticking. */
    public val thresholdPx: Int = thresholdPx.coerceAtLeast(0)

    private val stuckSignal = externalSignal(initialStuck, lane = Lane.Immediate)

    private var jumping = false
    private var scrollingTowardBottom = false
    private var hasPrevLayout = false
    private var prevFirstIndex = 0
    private var prevFirstOffset = 0
    private var prevTotalCount = 0
    private var prevViewportEnd = 0

    /**
     * `true` while the list automatically follows newly appended items and growth of the last item.
     * Tracked (`Lane.Immediate`), so a floating "jump to latest" button reading it updates in the
     * layer phase without re-measuring the list.
     */
    public val isStuck: Boolean
        get() = stuckSignal.value

    /** Untracked snapshot of [isStuck] for event handlers and gesture callbacks. */
    public fun peekIsStuck(): Boolean = stuckSignal.peek()

    /**
     * Re-engages sticky following and scrolls to the bottom of the list (smoothly on [spring] when
     * [animate] is `true`, or immediately when `false`).
     */
    public fun jumpToBottom(animate: Boolean = true, spring: Spring = Spring.Default) {
        scrollingTowardBottom = false
        if (!stuckSignal.peek()) stuckSignal.value = true
        val info = untrack { listState.layoutInfo }
        if (info.totalItemsCount <= 0) {
            jumping = false
            listState.requestRelayout()
            return
        }
        val dist = distanceFromBottomPx(info)
        if (dist <= 0) {
            jumping = false
            listState.requestRelayout()
            return
        }
        if (animate) {
            jumping = true
            if (reverseLayout) {
                listState.animateScrollToItem(0, 0, spring)
            } else {
                listState.scrollToEnd(animate = true, spring = spring)
            }
            if (!untrack { listState.isScrollAnimationRunning }) {
                jumping = false
            }
        } else {
            jumping = false
            scrollBottomImmediate()
        }
    }

    /**
     * Releases sticky following without changing the current scroll position (for example, before
     * jumping programmatically to an older message).
     */
    public fun unstick() {
        jumping = false
        scrollingTowardBottom = false
        if (stuckSignal.peek()) stuckSignal.value = false
    }

    /**
     * [NestedScrollConnection] observing user drags and flings away from and back toward the bottom
     * edge. Installed automatically by [Modifier.stickToBottom].
     */
    public val nestedScrollConnection: NestedScrollConnection =
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val draggingAway = if (reverseLayout) available.y < 0f else available.y > 0f
                val draggingToward = if (reverseLayout) available.y > 0f else available.y < 0f
                if (draggingAway) {
                    jumping = false
                    scrollingTowardBottom = false
                    if (source == NestedScrollSource.Drag && stuckSignal.peek()) {
                        val canScrollAway =
                            if (reverseLayout) {
                                untrack { listState.canScrollForward }
                            } else {
                                untrack { listState.canScrollBackward }
                            }
                        if (canScrollAway) {
                            stuckSignal.value = false
                        }
                    }
                } else if (draggingToward) {
                    scrollingTowardBottom = true
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                val movedAway = if (reverseLayout) consumed.y < 0f else consumed.y > 0f
                val movedToward =
                    if (reverseLayout) (consumed.y > 0f || available.y > 0f)
                    else (consumed.y < 0f || available.y < 0f)
                if (movedAway) {
                    // Content actually scrolled upward toward older messages: stop following.
                    jumping = false
                    scrollingTowardBottom = false
                    if (stuckSignal.peek()) stuckSignal.value = false
                } else if (movedToward) {
                    scrollingTowardBottom = true
                    if (!stuckSignal.peek()) {
                        val dist = distanceFromBottomPx(untrack { listState.layoutInfo })
                        if (dist <= this@StickToBottomState.thresholdPx) {
                            scrollingTowardBottom = false
                            stuckSignal.value = true
                        }
                    }
                }
                return Offset.Zero
            }

            override fun onPreFling(available: Velocity): Velocity {
                val flingingAway = if (reverseLayout) available.y < 0f else available.y > 0f
                val flingingToward = if (reverseLayout) available.y > 0f else available.y < 0f
                if (flingingAway) {
                    scrollingTowardBottom = false
                } else if (flingingToward) {
                    scrollingTowardBottom = true
                }
                return Velocity.Zero
            }
        }

    internal fun attach(): () -> Unit {
        hasPrevLayout = false
        listState.stickPinToEnd = { stuckSignal.peek() && !jumping && !reverseLayout }
        listState.stickPreserveAnchor = !reverseLayout
        listState.onProgrammaticScroll = { toEnd, index, offset ->
            val targetingBottom = toEnd || (reverseLayout && index == 0 && offset == 0)
            if (!targetingBottom) unstick()
        }
        listState.onScrollAnimationCancelled = {
            if (jumping) {
                jumping = false
                val dist = distanceFromBottomPx(untrack { listState.layoutInfo })
                if (dist > thresholdPx) {
                    stuckSignal.value = false
                }
            }
        }
        if (stuckSignal.peek() && !reverseLayout) {
            listState.requestRelayout()
        }
        renderEffect({ listState.layoutInfo }) { info, _ ->
            onLayoutUpdated(info)
        }
        return {
            jumping = false
            scrollingTowardBottom = false
            hasPrevLayout = false
            listState.stickPinToEnd = null
            listState.stickPreserveAnchor = false
            listState.onProgrammaticScroll = null
            listState.onScrollAnimationCancelled = null
        }
    }

    private fun onLayoutUpdated(info: LazyListLayoutInfo) {
        val dist = distanceFromBottomPx(info)
        val firstIdx = untrack { listState.firstVisibleItemIndex }
        val firstOff = untrack { listState.firstVisibleItemScrollOffset }

        if (jumping && !untrack { listState.isScrollAnimationRunning }) {
            jumping = false
            if (dist > thresholdPx) {
                // Animated jump was interrupted (for example, by a touch-down) before reaching
                // bottom.
                stuckSignal.value = false
            }
        }

        if (hasPrevLayout && stuckSignal.peek() && !jumping && dist > thresholdPx) {
            val movedAwayFromBottom =
                if (reverseLayout) {
                    info.totalItemsCount >= prevTotalCount &&
                        info.viewportEndOffset == prevViewportEnd &&
                        (firstIdx > prevFirstIndex ||
                            (firstIdx == prevFirstIndex && firstOff > prevFirstOffset))
                } else {
                    info.totalItemsCount >= prevTotalCount &&
                        info.viewportEndOffset == prevViewportEnd &&
                        (firstIdx < prevFirstIndex ||
                            (firstIdx == prevFirstIndex && firstOff < prevFirstOffset))
                }
            if (movedAwayFromBottom) {
                scrollingTowardBottom = false
                stuckSignal.value = false
            }
        }

        prevFirstIndex = firstIdx
        prevFirstOffset = firstOff
        prevTotalCount = info.totalItemsCount
        prevViewportEnd = info.viewportEndOffset
        hasPrevLayout = true

        if (stuckSignal.peek()) {
            if (dist == 0) {
                jumping = false
            } else if (!jumping) {
                scrollBottomImmediate()
            }
        } else if (scrollingTowardBottom && dist <= thresholdPx) {
            scrollingTowardBottom = false
            stuckSignal.value = true
        }
    }

    private fun scrollBottomImmediate() {
        if (reverseLayout) {
            listState.scrollToItem(0, 0)
        } else {
            listState.scrollToEnd(animate = false)
        }
    }

    internal fun distanceFromBottomPx(info: LazyListLayoutInfo): Int {
        if (info.totalItemsCount <= 0 || info.visibleItems.isEmpty()) return 0
        if (reverseLayout) {
            if (!untrack { listState.canScrollBackward }) return 0
            val idx = untrack { listState.firstVisibleItemIndex }
            if (idx > 0) return Int.MAX_VALUE
            return untrack { listState.firstVisibleItemScrollOffset }.coerceAtLeast(0)
        }
        if (!untrack { listState.canScrollForward }) return 0
        val lastVisible = info.visibleItems.last()
        if (lastVisible.index < info.totalItemsCount - 1) return Int.MAX_VALUE
        val contentBottom = lastVisible.offset + lastVisible.size
        val restingBottom = info.viewportEndOffset - info.afterContentPadding
        return (contentBottom - restingBottom).coerceAtLeast(0)
    }

    public companion object {
        /** Default bottom-edge snap tolerance in pixels. */
        public const val DEFAULT_THRESHOLD_PX: Int = 24
    }
}

/**
 * Attaches [state] to this [LazyColumn] (or an enclosing container) so user scrolling releases and
 * re-engages sticky bottom following while appended items, streaming last-item growth, and IME
 * viewport shrinks keep the newest content pinned to the bottom. Detaches automatically on owner
 * cleanup.
 */
public fun Modifier.stickToBottom(state: StickToBottomState): Modifier =
    StickToBottomModifier(this, state)

private class StickToBottomModifier(
    outer: Modifier,
    private val state: StickToBottomState,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.addNestedScrollConnection(state.nestedScrollConnection)
        val detach = state.attach()
        onCleanup(detach)
    }
}
