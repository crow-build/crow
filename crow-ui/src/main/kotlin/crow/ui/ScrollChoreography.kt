package crow.ui

import crow.motion.Animatable
import crow.motion.Spring
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.Owner
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.signal
import crow.signals.untrack
import crow.ui.node.LNode
import crow.ui.node.PlatformHost
import crow.ui.node.addNestedScrollConnection
import crow.ui.node.hostBeforeDraw
import crow.ui.node.hostInvalidate
import crow.ui.node.hostTouchDownHooks
import kotlin.math.min
import kotlin.math.roundToInt

// Scroll choreography (docs/proposal/SCAFFOLD.md §0): parts of a screen (bars, headers, a FAB)
// react to the content scrolling under them. Content is laid out at its true size and padded by
// the parts' expanded sizes; the parts are drawn over it and never take scroll from it. Each part
// hides `collapse + float` px: the collapse follows the content's exact scroll position, the float
// follows scroll deltas, and their total never exceeds the scroll position, so the first item stays
// glued to the edge of the bars at every frame. Everything is applied in the layer phase.

/** Direction in which coordinated scrollable content last moved. */
public enum class ScrollDirection {
    /** Content has not scrolled yet. */
    None,

    /** Content scrolled back toward its start (top). */
    TowardStart,

    /** Content scrolled forward toward its end (bottom). */
    TowardEnd,
}

/** Edge of a coordinated region ([ScaffoldBase] or [ScrollCoordination]) on which a part sits. */
public enum class Edge {
    /** Top edge (for example, top app bar or tab strip). */
    Top,

    /** Bottom edge (for example, bottom navigation bar or toolbar). */
    Bottom,
}

/** Visual collapse behavior for a top-edge part registered with [Modifier.collapsible] (RFC §9). */
public enum class CollapseMode {
    /**
     * Stays anchored at the top and clips its bottom edge inward as it collapses; children can
     * choreograph from [ScrollBehavior.collapsedFraction].
     */
    Shrink,

    /**
     * Slides upward as a rigid unit, clipping off at the top where it would overlap preceding
     * parts.
     */
    Slide,
}

/**
 * Defines how a coordinated chrome part reacts to vertical scrolling beneath it (RFC §8.7 & §9):
 * collapsing with scroll position, floating away/back with scroll direction, or both.
 *
 * Create one instance per part (`val bar = Collapsible()`), attach it with [Modifier.collapsible]
 * (or a design system's `scrollBehavior` parameter), and read its signal-backed properties in any
 * phase on the UI thread (layer-phase reads re-measure and re-record nothing).
 *
 * | Preset                | Collapses with position | Floats with direction | Common pattern       |
 * |-----------------------|-------------------------|-----------------------|----------------------|
 * | [Pinned]              | no                      | no                    | pinned               |
 * | [ScrollAway]          | all of it               | no                    | scroll               |
 * | [Collapsible]         | down to its minimum     | no                    | exitUntilCollapsed   |
 * | [Floating]            | no                      | all of it             | enterAlways          |
 * | [FloatingCollapsible] | down to its minimum     | its minimum           | enterAlwaysCollapsed |
 *
 * When `snap` is `true`, a part left partially hidden when a gesture ends settles to the nearer
 * endpoint (or in the flick direction): collapses settle by scrolling content smoothly, and floats
 * settle on a spring carrying release velocity.
 *
 * @param snap Whether partially hidden offsets snap to fully expanded or collapsed on gesture
 *   release.
 */
public abstract class ScrollBehavior internal constructor(public val snap: Boolean) {
    internal abstract fun collapseRange(expanded: Float, min: Float): Float

    internal abstract fun floatRange(expanded: Float, min: Float): Float

    private val collapsedPx = signal(0f)
    private val floatedPx = signal(0f)
    private val collapseMax = signal(0f)
    private val floatMax = signal(0f)
    private val under = signal(false)

    /**
     * The float state, px: moved by scroll deltas, settled by a spring. Clamped by the coordinator
     * each frame.
     */
    internal val float = Animatable(0f, threshold = 0.5f)

    /** The float range as of the last frame (deltas between frames are clamped by it). */
    internal var lastFloatRange = 0f

    /** Px of the part hidden right now: its collapse plus its float. */
    public val offset: Float
        get() = collapsedPx.value + floatedPx.value

    /** Px of [offset] that comes from collapsing with the content's position. */
    public val collapseOffset: Float
        get() = collapsedPx.value

    /** Px of [offset] that comes from floating away with the scroll direction. */
    public val floatOffset: Float
        get() = floatedPx.value

    /** How far the part can hide, px: its collapse range plus its float range. */
    public val range: Float
        get() = collapseMax.value + floatMax.value

    /** [offset] over [range]: 0 fully shown, 1 fully hidden. */
    public val fraction: Float
        get() = range.let { if (it <= 0f) 0f else offset / it }

    /**
     * How collapsed the part is, 0 expanded to 1 at its minimum: what a large title's choreography
     * reads.
     */
    public val collapsedFraction: Float
        get() = collapseMax.value.let { if (it <= 0f) 0f else collapsedPx.value / it }

    /** How far the part has floated away, 0 to 1. */
    public val floatedFraction: Float
        get() = floatMax.value.let { if (it <= 0f) 0f else floatedPx.value / it }

    /**
     * Whether content is currently scrolled beneath this part (past the start for a top part, or
     * able to scroll further for a bottom part; commonly used to elevate or tint overlapping bars).
     * Tracked.
     */
    public val contentUnder: Boolean
        get() = under.value

    internal fun publish(
        collapse: Float,
        floated: Float,
        cMax: Float,
        fMax: Float,
        contentUnder: Boolean,
    ) {
        if (collapsedPx.peek() != collapse) collapsedPx.value = collapse
        if (floatedPx.peek() != floated) floatedPx.value = floated
        if (collapseMax.peek() != cMax) collapseMax.value = cMax
        if (floatMax.peek() != fMax) floatMax.value = fMax
        if (under.peek() != contentUnder) under.value = contentUnder
    }
}

/** Never moves; still reports [ScrollBehavior.contentUnder] (for a tone change). */
public class Pinned : ScrollBehavior(snap = false) {
    override fun collapseRange(expanded: Float, min: Float): Float = 0f

    override fun floatRange(expanded: Float, min: Float): Float = 0f
}

/** Scrolls away with the content and comes back only when the content is back at its start. */
public class ScrollAway(snap: Boolean = false) : ScrollBehavior(snap) {
    override fun collapseRange(expanded: Float, min: Float): Float = expanded

    override fun floatRange(expanded: Float, min: Float): Float = 0f
}

/**
 * Collapses with the content down to its minimum height, and expands as the content returns to its
 * start.
 */
public class Collapsible(snap: Boolean = true) : ScrollBehavior(snap) {
    override fun collapseRange(expanded: Float, min: Float): Float = maxOf(0f, expanded - min)

    override fun floatRange(expanded: Float, min: Float): Float = 0f
}

/**
 * Hides as the content scrolls toward its end and comes back as soon as it scrolls back, anywhere.
 */
public class Floating(snap: Boolean = true) : ScrollBehavior(snap) {
    override fun collapseRange(expanded: Float, min: Float): Float = 0f

    override fun floatRange(expanded: Float, min: Float): Float = expanded
}

/**
 * Collapses with the content down to its minimum, then hides; scrolling back brings it back at its
 * minimum anywhere, and it expands fully only at the content's start.
 */
public class FloatingCollapsible(snap: Boolean = true) : ScrollBehavior(snap) {
    override fun collapseRange(expanded: Float, min: Float): Float = maxOf(0f, expanded - min)

    override fun floatRange(expanded: Float, min: Float): Float = minOf(min, expanded)
}

/** One part registered with a coordinator. */
internal class ChoreographyPart(
    val behavior: ScrollBehavior,
    val edge: Edge,
    val mode: CollapseMode,
    val minPx: Int,
    val keepInsets: WindowInsetsType?,
    val node: LNode,
    val env: UiEnv,
) {
    var collapseLimit = 0f
    var hidden = 0f
    var collapse = 0f
    var floatAmount = 0f
    val position = IntArray(2)

    /** The part's size along the scroll axis that can hide: all of it, less the insets it keeps. */
    fun expanded(): Float {
        val kept =
            keepInsets?.let { if (edge == Edge.Top) env.insets.top(it) else env.insets.bottom(it) }
                ?: 0
        return maxOf(0, node.measuredHeight - kept).toFloat()
    }
}

/**
 * Coordinates the parts of a region with whatever scrolls vertically inside it: one nested scroll
 * connection for the region, the scrollable that is scrolling (tabs and pagers switch naturally),
 * and the parts on each edge as ordered stacks (a toolbar hides, then the tab row below it rises to
 * the top). A `Scaffold` has one; [ScrollCoordination] makes one for any layout.
 *
 * Its own state is signals too: [isAtStart], [scrollDirection] and [isScrolling] (an extended FAB
 * shrinks while scrolling toward the end with no wiring), and [topOffset]/[bottomOffset], what the
 * edges' stacks hide right now (a FAB rides on the bottom bar with them).
 */
public class ScrollCoordinator : NestedScrollConnection {
    private val parts = ArrayList<ChoreographyPart>()
    private val partsVersion = signal(0)
    private var active: LNode? = null
    internal var region: LNode? = null
    private var view: PlatformHost? = null
    private var owner: Owner? = null
    private var density = 1f

    private val atStart = signal(true)
    private val direction = signal(ScrollDirection.None)
    private val scrolling = signal(false)
    private val topHidden = signal(0f)
    private val bottomHidden = signal(0f)

    /** Whether the content is at its start (nothing scrolled). */
    public val isAtStart: Boolean
        get() = atStart.value

    /** Which way the content last scrolled. */
    public val scrollDirection: ScrollDirection
        get() = direction.value

    /** Whether a gesture or fling is moving the content right now. */
    public val isScrolling: Boolean
        get() = scrolling.value

    private val reading = signal(false)
    private var travel = 0f

    /**
     * Whether the person is scrolling on through the content, as opposed to looking for the way
     * back: what a bar that gets out of the way while reading follows. Unlike [scrollDirection] it
     * is steady under a trembling finger: it takes some travel one way to change it. It is off at
     * the content's start, and from [showBars] on until the next scroll onward.
     */
    public val isReading: Boolean
        get() = reading.value

    /** Brings back bars that follow [isReading], as a tap on a minimized one does. */
    public fun showBars() {
        travel = 0f
        if (reading.peek()) reading.value = false
    }

    private fun travelled(dy: Float) {
        if (travel != 0f && (dy < 0f) != (travel < 0f)) travel = 0f
        travel += dy
        val enough = READING_TRAVEL_DP * density
        if (travel <= -enough && !reading.peek()) reading.value = true
        else if (travel >= enough && reading.peek()) reading.value = false
    }

    /** Px the top edge's parts hide right now, all together. */
    public val topOffset: Float
        get() = topHidden.value

    /** Px the bottom edge's parts hide right now, all together. */
    public val bottomOffset: Float
        get() = bottomHidden.value

    // A settle that scrolls the content (a collapse snapping to an end).
    private val settle = Animatable(0f, threshold = 0.5f)
    private var settleTarget: LNode? = null
    private var settleApplied = 0
    private var releaseVelocity = 0f
    private var pendingSettle = Float.NaN

    internal fun register(part: ChoreographyPart) {
        parts += part
        partsVersion.value = partsVersion.peek() + 1
    }

    internal fun unregister(part: ChoreographyPart) {
        parts.remove(part)
        val float = part.behavior.float
        if (float.isRunning) float.snapTo(float.peek())
        if (parts.isEmpty()) {
            pendingSettle = Float.NaN
            if (settle.isRunning) settle.snapTo(settle.peek())
            settleTarget = null
        }
        partsVersion.value = partsVersion.peek() + 1
    }

    /**
     * Starts coordinating on the host view of `env`: registers pre-draw and touch hooks cleaned up
     * with the current owner.
     */
    internal fun mount(env: UiEnv) {
        val host = env.overlays?.view ?: return
        if (view === host) return
        view = host
        density = env.density
        owner = currentOwner()
        host.hostBeforeDraw += ::tick
        host.hostTouchDownHooks += ::touchDown
        // Floats and settles animate outside any scroll: a frame each time one moves.
        renderEffect({
            partsVersion.value
            var sum = settle.value
            for (p in parts) sum += p.behavior.float.value
            sum
        }) { _, prev ->
            if (prev != null) host.hostInvalidate()
        }
        // A settle scrolls the content by what the animation moved since the last frame.
        renderEffect({ settle.value }) { v, _ ->
            val target = settleTarget ?: return@renderEffect
            val whole = v.roundToInt()
            val delta = whole - settleApplied
            if (delta != 0) {
                target.scrollBy(delta)
                settleApplied = whole
            }
        }
        onCleanup {
            host.hostBeforeDraw -= ::tick
            host.hostTouchDownHooks -= ::touchDown
            view = null
        }
    }

    /**
     * Internal hook called by the host view when a scrollable node begins scrolling so this
     * coordinator tracks the active vertical scrollable (switching naturally across tabs/pagers).
     */
    internal fun onScrollSource(node: LNode, horizontal: Boolean) {
        if (!horizontal) active = node
    }

    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        val dy = consumed.y // the content's own movement (Compose sign: negative toward the end)
        if (dy != 0f) {
            for (p in parts) {
                val b = p.behavior
                if (b.lastFloatRange <= 0f) continue
                val next = (b.float.peek() - dy).coerceIn(0f, b.lastFloatRange)
                if (next != b.float.peek()) b.float.snapTo(next)
            }
            travelled(dy)
            val dir = if (dy < 0f) ScrollDirection.TowardEnd else ScrollDirection.TowardStart
            if (direction.peek() != dir) direction.value = dir
            if (!scrolling.peek()) scrolling.value = true
            view?.hostInvalidate()
        }
        return Offset.Zero
    }

    override fun onPreFling(available: Velocity): Velocity {
        releaseVelocity = available.y
        return Velocity.Zero
    }

    override fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        if (scrolling.peek()) scrolling.value = false
        // A release without a fling settles by its velocity; after a fling, by the nearer end.
        val v = if (consumed.y == 0f) releaseVelocity else 0f
        releaseVelocity = 0f
        // Settled at the next frame: a lazy list applies the last move at its next layout, and
        // the parts' state is read from positions before each draw.
        pendingSettle = v
        view?.hostInvalidate()
        return Velocity.Zero
    }

    private fun touchDown() {
        pendingSettle = Float.NaN
        if (settle.isRunning) settle.snapTo(settle.peek())
        settleTarget = null
        for (p in parts) {
            val f = p.behavior.float
            if (f.isRunning) f.snapTo(f.peek())
        }
    }

    /**
     * Parts left partly hidden settle: floats with a spring, collapses by scrolling the content.
     */
    private fun settleParts(velocity: Float) {
        // velocity: Compose sign, px/s (positive toward the start). A flick past 400 dp/s picks the
        // way.
        val flick = 400f * density
        val towardEnd = velocity < -flick
        val towardStart = velocity > flick
        for (p in parts) {
            val b = p.behavior
            if (!b.snap) continue
            val fMax = b.lastFloatRange
            val f = b.float.peek()
            if (fMax > 0f && f > 0.5f && f < fMax - 0.5f) {
                val target =
                    when {
                        towardEnd -> fMax
                        towardStart -> 0f
                        else -> if (f > fMax / 2) fMax else 0f
                    }
                b.float.snapTo(f, -velocity) // offset units: hiding is positive
                b.float.animateTo(target, Spring.Default)
            }
        }
        // Collapses are position-driven: settle the outermost partly collapsed top part by
        // scrolling.
        val source = active ?: return
        for (p in stack(Edge.Top)) {
            val b = p.behavior
            if (!b.snap) continue
            val cMax = b.collapseRange(p.expanded(), p.minPx.toFloat())
            val c = p.collapse
            if (cMax > 0f && c > 0.5f && c < cMax - 0.5f) {
                val toEnd =
                    when {
                        towardEnd -> true
                        towardStart -> false
                        else -> c > cMax / 2
                    }
                val delta = if (toEnd) cMax - c else -c
                settleTarget = source
                settleApplied = 0
                settle.snapTo(0f)
                settle.animateTo(delta, Spring.Default)
                break
            }
            if (c < cMax - 0.5f) break // an inner part can't settle before this one is done
        }
    }

    private companion object {
        /** More than a resting finger trembles, less than it takes to notice a delay. */
        const val READING_TRAVEL_DP = 16f
    }

    private val topScratch = ArrayList<ChoreographyPart>()
    private val bottomScratch = ArrayList<ChoreographyPart>()

    // A single bar on an edge needs no root coordinates or sort.
    private fun stack(edge: Edge): ArrayList<ChoreographyPart> {
        val result = if (edge == Edge.Top) topScratch else bottomScratch
        result.clear()
        for (i in parts.indices) {
            val part = parts[i]
            if (part.edge == edge) result += part
        }
        if (result.size > 1) {
            for (i in result.indices) {
                val part = result[i]
                part.node.positionInRoot(part.position)
            }
            if (edge == Edge.Top) result.sortBy { it.position[1] }
            else result.sortByDescending { it.position[1] }
        }
        return result
    }

    /** The content's scrollable: the one scrolling, or the first vertical one in the region. */
    private fun source(): LNode? {
        val a = active
        if (a != null && isAttached(a)) return a
        active = null
        return region?.let { firstVerticalScrollable(it) }?.also { active = it }
    }

    /** Before each draw: the parts follow the content's position, in the frame it moved. */
    private fun tick() {
        val src = source()
        val s = (src?.scrollOffsetFromStart() ?: 0).toFloat()
        val start = s <= 0.5f
        if (atStart.peek() != start) atStart.value = start
        if (start && reading.peek()) showBars()
        // Top: the collapse budget is the scroll position, spent from the edge inward, then floats.
        val top = stack(Edge.Top)
        var budget = s
        for (i in top.indices) {
            val p = top[i]
            val b = p.behavior
            val expanded = p.expanded()
            p.collapseLimit = b.collapseRange(expanded, p.minPx.toFloat())
            b.lastFloatRange = b.floatRange(expanded, p.minPx.toFloat())
            p.collapse = min(p.collapseLimit, budget)
            budget -= p.collapse
        }
        for (i in top.indices) {
            val p = top[i]
            val b = p.behavior
            val f = b.float.peek().coerceIn(0f, b.lastFloatRange)
            p.floatAmount = min(f, budget)
            budget -= p.floatAmount
            // Never keep more float than can show: at the content's start the part is back.
            if (p.floatAmount < b.float.peek() - 0.01f && !b.float.isRunning)
                b.float.snapTo(p.floatAmount)
        }
        var cumulative = 0f
        for (i in top.indices) {
            val p = top[i]
            p.hidden = p.collapse + p.floatAmount
            val before = cumulative.roundToInt()
            val hidden = p.hidden.roundToInt()
            when (p.mode) {
                CollapseMode.Shrink -> {
                    p.node.setPlacementOffset(0, -before)
                    p.node.setLayerClip(0, 0, 0, hidden)
                }
                CollapseMode.Slide -> {
                    p.node.setPlacementOffset(0, -before - hidden)
                    p.node.setLayerClip(0, hidden, 0, 0)
                }
            }
            val b = p.behavior
            b.publish(
                p.collapse,
                p.floatAmount,
                p.collapseLimit,
                b.lastFloatRange,
                s > 0.5f,
            )
            cumulative += p.hidden
        }
        // Bottom: floats only, never limited by the position; each rides on the ones below it.
        val bottom = stack(Edge.Bottom)
        val canScrollOn = bottom.isNotEmpty() && src?.canScroll(1) == true
        var below = 0f
        for (i in bottom.indices) {
            val p = bottom[i]
            val b = p.behavior
            val expanded = p.expanded()
            val fMax =
                b.floatRange(expanded, p.minPx.toFloat()) +
                    b.collapseRange(expanded, p.minPx.toFloat())
            b.lastFloatRange = fMax
            p.floatAmount = b.float.peek().coerceIn(0f, fMax)
            p.hidden = p.floatAmount
            p.node.setPlacementOffset(0, (below + p.hidden).roundToInt())
            b.publish(0f, p.floatAmount, 0f, fMax, canScrollOn)
            below += p.hidden
        }
        if (topHidden.peek() != cumulative) topHidden.value = cumulative
        if (bottomHidden.peek() != below) bottomHidden.value = below
        if (!pendingSettle.isNaN()) {
            val v = pendingSettle
            pendingSettle = Float.NaN
            settleParts(v)
        }
        // What read the new state (a title's fade, a FAB riding the bar) applies in this frame.
        flush()
    }

    private fun isAttached(node: LNode): Boolean {
        var n: LNode = node
        while (true) n = n.parent ?: return n.host != null && !node.isDormant
    }

    private fun firstVerticalScrollable(node: LNode): LNode? {
        if (node.isScrollContainer && !node.scrollsHorizontally && node !== region) return node
        for (i in 0 until node.childCount) {
            val c = node.child(i)
            if (c.isHidden || c.isDormant || c.isUnplaced) continue
            firstVerticalScrollable(c)?.let {
                return it
            }
        }
        return null
    }
}

/** The coordinator of the region this is in (a scaffold's, or a [ScrollCoordination]'s), if any. */
public val LocalScrollCoordinator: Context<ScrollCoordinator?> = contextOf(null)

internal class CoordinatorRegionModifier(
    outer: Modifier,
    private val coordinator: ScrollCoordinator,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        coordinator.region = node
        node.addNestedScrollConnection(coordinator)
        coordinator.mount(env)
    }
}

/**
 * Makes this node the region [coordinator] coordinates: its nested scroll, and where it finds the
 * content's scrollable.
 */
internal fun Modifier.coordinatorRegion(coordinator: ScrollCoordinator): Modifier =
    CoordinatorRegionModifier(this, coordinator)

/**
 * A region whose parts react to the content scrolling inside it, for layouts other than a scaffold:
 * put collapsible parts and a scrollable in [content] (a `Box` stacks them: pad the scrollable's
 * content by the parts' sizes so its first item starts below them).
 */
@Ui
public fun ScrollCoordination(
    @Once modifier: Modifier = Modifier,
    @Once coordinator: ScrollCoordinator = ScrollCoordinator(),
    content: @Ui () -> Unit,
) {
    Box(modifier.coordinatorRegion(coordinator)) {
        LocalScrollCoordinator(coordinator) { content() }
    }
}

internal class CollapsibleModifier(
    outer: Modifier,
    private val behavior: ScrollBehavior,
    private val edge: Edge,
    private val mode: CollapseMode,
    private val minHeight: Dp,
    private val keepInsets: WindowInsetsType?,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val coordinator = untrack { LocalScrollCoordinator.current } ?: return
        val part = ChoreographyPart(behavior, edge, mode, env.px(minHeight), keepInsets, node, env)
        coordinator.register(part)
        onCleanup { coordinator.unregister(part) }
    }
}

/**
 * Makes this node participate in vertical scroll choreography with [behavior] on [edge] of the
 * enclosing [LocalScrollCoordinator] ([ScaffoldBase] or [ScrollCoordination]; RFC §9).
 *
 * The node collapses no smaller than [minHeight], preserving any [keepInsets] strip (so a top bar's
 * status-bar inset never collapses). Offsets and clips update in the layer phase with hit testing
 * following the visual position. Configuration parameters are read once at mount; the part
 * unregisters automatically when its owner disposes. Outside a coordinated region, this modifier is
 * a no-op.
 */
public fun Modifier.collapsible(
    behavior: ScrollBehavior,
    edge: Edge = Edge.Top,
    mode: CollapseMode = CollapseMode.Shrink,
    minHeight: Dp = 0.dp,
    keepInsets: WindowInsetsType? = null,
): Modifier = CollapsibleModifier(this, behavior, edge, mode, minHeight, keepInsets)
