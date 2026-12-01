package crow.ui

import crow.motion.Animatable
import crow.motion.Spring
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.signal
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

/** Direction in which a top card of [CardDeck] was swiped off the deck. */
public enum class SwipeDirection {
    /** Swiped toward the start / left (e.g., pass / archive). */
    Left,

    /** Swiped toward the end / right (e.g., like / approve). */
    Right,
}

/**
 * Reactive state for a swipeable [CardDeck] (Appyx `CardsVisualisation`-inspired, built on Crow
 * signals and velocity-continuous analytic springs; NAVIGATION-MOTION.md §5).
 *
 * Tracks the active [currentIndex], supports programmatic [swipe] and spring-animated [undo], and
 * notifies [onSwiped] whenever a card commits off the deck.
 *
 * @param T Item type displayed by each card.
 * @param items Initial ordered list of cards (index `0` starts on top).
 * @param initialIndex Starting top card index (default `0`).
 * @param onSwiped Optional callback invoked when a card is swiped off in [SwipeDirection].
 */
public class DeckState<T>(
    items: List<T>,
    initialIndex: Int = 0,
    public val onSwiped: ((item: T, direction: SwipeDirection) -> Unit)? = null,
) {
    private val itemsSignal = signal(items)
    private val indexSignal = signal(initialIndex.coerceIn(0, items.size))
    private val history = ArrayList<SwipeDirection>()

    /** Current deck items. Tracked. */
    public val items: List<T>
        get() = itemsSignal.value

    /** Index of the current top card (`items.size` when the deck is exhausted). Tracked. */
    public val currentIndex: Int
        get() = indexSignal.value

    /** Remaining number of unswiped cards. Tracked. */
    public val remainingCount: Int
        get() = (items.size - currentIndex).coerceAtLeast(0)

    /** The current top item, or `null` if the deck is empty. Tracked. */
    public val topItem: T?
        get() = items.getOrNull(currentIndex)

    /** `true` if [undo] can bring back the last swiped card. Tracked. */
    public val canUndo: Boolean
        get() = currentIndex > 0 && history.isNotEmpty()

    internal val topDragX: Animatable = Animatable(0f, threshold = 0.5f)
    internal val topDragY: Animatable = Animatable(0f, threshold = 0.5f)
    internal val topTouchRatioY: crow.signals.Signal<Float> = signal(0.5f)
    internal var cardWidthPx: Float = 360f
    internal var animatingSwipe: Boolean = false
    internal var swipeToken: Long = 0L

    /**
     * Programmatically swipes the top card in [direction] using [spring], advancing [currentIndex]
     * and firing [onSwiped]. Returns `false` if the deck is empty.
     */
    public fun swipe(
        direction: SwipeDirection,
        spring: Spring = Spring(340.milliseconds),
    ): Boolean {
        val idx = indexSignal.peek()
        val list = itemsSignal.peek()
        if (idx >= list.size || animatingSwipe) return false
        val item = list[idx]
        animatingSwipe = true
        val token = ++swipeToken
        val targetX =
            (if (direction == SwipeDirection.Right) 1f else -1f) *
                cardWidthPx *
                SWIPE_EXIT_MULTIPLIER
        topDragX.animateTo(targetX, spring) { finished ->
            if (finished && swipeToken == token) {
                commitAdvance(item, direction)
            } else if (swipeToken == token) {
                animatingSwipe = false
            }
        }
        return true
    }

    /**
     * Brings the most recently swiped card back onto the top of the deck with a spring flight from
     * the side it exited. Returns `false` if there is nothing to undo.
     */
    public fun undo(spring: Spring = Spring(360.milliseconds, bounce = 0.12f)): Boolean {
        val idx = indexSignal.peek()
        if (idx <= 0 || history.isEmpty() || animatingSwipe) return false
        val lastDir = history.removeAt(history.lastIndex)
        val startX =
            (if (lastDir == SwipeDirection.Right) 1f else -1f) * cardWidthPx * SWIPE_EXIT_MULTIPLIER
        topDragX.snapTo(startX)
        topDragY.snapTo(0f)
        indexSignal.value = idx - 1
        topDragX.animateTo(0f, spring)
        return true
    }

    /** Replaces the deck's items and resets [currentIndex] to `0`. */
    public fun reset(nextItems: List<T>) {
        history.clear()
        animatingSwipe = false
        topDragX.snapTo(0f)
        topDragY.snapTo(0f)
        itemsSignal.value = nextItems
        indexSignal.value = 0
    }

    internal fun commitAdvance(item: T, direction: SwipeDirection) {
        animatingSwipe = false
        history += direction
        indexSignal.value = indexSignal.peek() + 1
        topDragX.snapTo(0f)
        topDragY.snapTo(0f)
        onSwiped?.invoke(item, direction)
    }

    internal companion object {
        const val SWIPE_EXIT_MULTIPLIER = 1.45f
    }
}

/**
 * Interactive swipeable card stack displaying up to [visibleDepth] cards simultaneously in pure
 * hardware layers (zero recomposition per drag frame; NAVIGATION-MOTION.md §5).
 *
 * - Grabbing near the top vs. bottom of the top card tilts it naturally (touch-Y torque, inspired
 *   by Appyx's `CardsVisualisation`).
 * - Behind cards rise, scale up, and lighten in 1:1 lockstep with horizontal drag progress.
 * - Release decisions use velocity-projected [settle] physics, handing exact release velocity into
 *   analytic springs.
 */
private data class IndexedDeckCard<T>(val index: Int, val item: T)

@Ui
public fun <T> CardDeck(
    @Once state: DeckState<T>,
    modifier: Modifier = Modifier,
    @Once visibleDepth: Int = 3,
    @Once stepOffsetDp: Float = 12f,
    @Once stepScale: Float = 0.055f,
    @Once maxRotationDeg: Float = 18f,
    @Once depthScrim: Float = 0.10f,
    @Once
    settle: SettlePolicy =
        SettlePolicy(distanceThreshold = 0.35f, velocityThresholdDpPerSec = 500f),
    @Once emptyContent: @Ui () -> Unit = {},
    card: @Ui (item: T) -> Unit,
) {
    require(visibleDepth >= 1) { "visibleDepth must be >= 1, was $visibleDepth" }
    val density = displayDensity()
    var deckWidthPx = 360f
    var deckHeightPx = 520f

    val dragState = DraggableState { delta ->
        if (!state.animatingSwipe && state.currentIndex < state.items.size) {
            state.topDragX.snapTo(state.topDragX.peek() + delta)
        }
    }

    // Keyed visible slice (back-to-front) so cards stay mounted as they promote from depth 2 -> 1
    // -> 0.
    val visibleCards = derived {
        val list = state.items
        val topIdx = state.currentIndex
        if (topIdx >= list.size) {
            emptyList()
        } else {
            val endIdx = minOf(list.lastIndex, topIdx + visibleDepth - 1)
            val out = ArrayList<IndexedDeckCard<T>>(endIdx - topIdx + 1)
            for (i in endIdx downTo topIdx) {
                out += IndexedDeckCard(i, list[i])
            }
            out
        }
    }

    Box(
        modifier =
            modifier
                .onSizeChanged { w, h ->
                    if (w > 0) {
                        deckWidthPx = w.toFloat()
                        state.cardWidthPx = deckWidthPx
                    }
                    if (h > 0) deckHeightPx = h.toFloat()
                }
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    onDragStarted = { start ->
                        val ratio = (start.y / deckHeightPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                        state.topTouchRatioY.value = ratio
                    },
                    onDragStopped = { velocity ->
                        val idx = state.currentIndex
                        val list = state.items
                        if (idx >= list.size || state.animatingSwipe) return@draggable
                        val x = state.topDragX.peek()
                        val dirSign =
                            if (x != 0f) (if (x > 0f) 1f else -1f)
                            else (if (velocity >= 0f) 1f else -1f)
                        val progress = (abs(x) / deckWidthPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                        val shouldCommit =
                            settle.shouldCommit(
                                progress = progress,
                                velocityPxPerSec = velocity * dirSign,
                                spanPx = deckWidthPx,
                                density = density,
                            )
                        if (shouldCommit) {
                            val dir =
                                if (dirSign >= 0f) SwipeDirection.Right else SwipeDirection.Left
                            val item = list[idx]
                            state.animatingSwipe = true
                            val token = ++state.swipeToken
                            state.topDragX.snapTo(x, velocity)
                            val exitX = dirSign * deckWidthPx * DeckState.SWIPE_EXIT_MULTIPLIER
                            state.topDragX.animateTo(exitX, settle.commitSpring) { finished ->
                                if (finished && state.swipeToken == token) {
                                    state.commitAdvance(item, dir)
                                } else if (state.swipeToken == token) {
                                    state.animatingSwipe = false
                                }
                            }
                        } else {
                            state.topDragX.snapTo(x, velocity)
                            state.topDragX.animateTo(0f, settle.cancelSpring)
                        }
                    },
                )
    ) {
        if (state.currentIndex >= state.items.size) {
            emptyContent()
        } else {
            For(each = visibleCards.value, key = { it.index }) { entry ->
                Box(
                    Modifier.fillMaxSize().graphicsLayer {
                        val depthSlot = (entry.index - state.currentIndex).coerceAtLeast(0)
                        val dragX = state.topDragX.value
                        val dragProgress =
                            (abs(dragX) / deckWidthPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                        if (depthSlot == 0) {
                            translationX = dragX
                            translationY = state.topDragY.value
                            // Touch-Y leverage: grabbing near top rotates slightly stronger than
                            // bottom.
                            val torque = 1.25f - state.topTouchRatioY.value * 0.5f
                            rotation =
                                (dragX / deckWidthPx.coerceAtLeast(1f)) * maxRotationDeg * torque
                            zIndex = visibleDepth.toFloat()
                        } else {
                            val liveDepth = (depthSlot.toFloat() - dragProgress).coerceAtLeast(0f)
                            val s = (1f - liveDepth * stepScale).coerceAtLeast(0.75f)
                            scaleX = s
                            scaleY = s
                            transformOriginX = 0.5f
                            transformOriginY = 0f
                            translationY = liveDepth * stepOffsetDp * density
                            scrimAlpha = (liveDepth * depthScrim).coerceIn(0f, 0.45f)
                            zIndex = (visibleDepth - depthSlot).toFloat()
                        }
                    }
                ) {
                    card(entry.item)
                }
            }
        }
    }
}
