package crow.ui

import crow.ui.node.LNode
import crow.ui.node.addNestedScrollConnection
import kotlin.jvm.JvmInline

private fun packFloats(x: Float, y: Float): Long {
    val nx = if (x == 0f) 0f else x
    val ny = if (y == 0f) 0f else y
    return (nx.toRawBits().toLong() shl 32) or (ny.toRawBits().toLong() and 0xFFFFFFFFL)
}

private fun unpackFloat1(packed: Long): Float = Float.fromBits((packed shr 32).toInt())

private fun unpackFloat2(packed: Long): Float = Float.fromBits((packed and 0xFFFFFFFFL).toInt())

/**
 * A 2D scroll delta or position in pixels, packed into a single [Long] so nested scroll dispatch
 * allocates nothing per move event or fling frame (RFC §8.5).
 *
 * Signs follow screen coordinates: positive [x] is rightward (content/finger moving right),
 * positive [y] is downward (content/finger moving down).
 *
 * @param packed Bit-packed `(x, y)` pair (`x` in upper 32 bits, `y` in lower 32 bits).
 */
@JvmInline
public value class Offset(public val packed: Long) {
    /** Horizontal component in px. */
    public val x: Float
        get() = unpackFloat1(packed)

    /** Vertical component in px. */
    public val y: Float
        get() = unpackFloat2(packed)

    /** Returns the component-wise sum of this offset and [other]. */
    public operator fun plus(other: Offset): Offset = Offset(x + other.x, y + other.y)

    /** Returns the component-wise difference of this offset minus [other]. */
    public operator fun minus(other: Offset): Offset = Offset(x - other.x, y - other.y)

    /** Returns the negated offset `(-x, -y)`. */
    public operator fun unaryMinus(): Offset = Offset(-x, -y)

    /** Returns a copy of this offset with optionally replaced [x] or [y] components. */
    public fun copy(x: Float = this.x, y: Float = this.y): Offset = Offset(x, y)

    override fun toString(): String = "Offset($x, $y)"

    /** Common [Offset] constants. */
    public companion object {
        /** Zero offset: `(0f, 0f)`. */
        public val Zero: Offset = Offset(0L)
    }
}

/** Creates an [Offset] of ([x], [y]) px. */
public fun Offset(x: Float, y: Float): Offset = Offset(packFloats(x, y))

/**
 * A 2D velocity in pixels per second, packed into a single [Long] so fling hand-off allocates
 * nothing (RFC §8.5).
 *
 * Positive [x] is rightward, positive [y] is downward.
 *
 * @param packed Bit-packed `(x, y)` pair (`x` in upper 32 bits, `y` in lower 32 bits).
 */
@JvmInline
public value class Velocity(public val packed: Long) {
    /** Horizontal velocity in px/s. */
    public val x: Float
        get() = unpackFloat1(packed)

    /** Vertical velocity in px/s. */
    public val y: Float
        get() = unpackFloat2(packed)

    /** Returns the component-wise sum of this velocity and [other]. */
    public operator fun plus(other: Velocity): Velocity = Velocity(x + other.x, y + other.y)

    /** Returns the component-wise difference of this velocity minus [other]. */
    public operator fun minus(other: Velocity): Velocity = Velocity(x - other.x, y - other.y)

    /** Returns the negated velocity `(-x, -y)`. */
    public operator fun unaryMinus(): Velocity = Velocity(-x, -y)

    /** Returns a copy of this velocity with optionally replaced [x] or [y] components. */
    public fun copy(x: Float = this.x, y: Float = this.y): Velocity = Velocity(x, y)

    override fun toString(): String = "Velocity($x, $y)"

    /** Common [Velocity] constants. */
    public companion object {
        /** Zero velocity: `(0f, 0f)`. */
        public val Zero: Velocity = Velocity(0L)
    }
}

/** Creates a [Velocity] of ([x], [y]) px/s. */
public fun Velocity(x: Float, y: Float): Velocity = Velocity(packFloats(x, y))

/** What produced a nested scroll delta: direct finger movement ([Drag]) or momentum ([Fling]). */
public enum class NestedScrollSource {
    /** Direct pointer movement during a touch drag. */
    Drag,

    /** Momentum scroll frames driven by the fling scroller after pointer release. */
    Fling,
}

/**
 * Intercepts scroll deltas and fling velocities from scrollable descendants (RFC §8.5), matching
 * Compose's `NestedScrollConnection` model and sign conventions so Compose patterns (collapsing
 * headers, pull-to-refresh, bottom sheets) port directly.
 *
 * Per scroll delta, dispatch runs in three steps before overscroll:
 * 1. Ancestors' [onPreScroll] (outermost first).
 * 2. The innermost scrollable container.
 * 3. Ancestors' [onPostScroll] (innermost first) with what is left, and only then overscroll on the
 *    innermost container if unconsumed delta remains.
 *
 * For flings, [onPreFling] runs synchronously when the finger lifts (outermost first), subtracting
 * what ancestors consume from the child's initial fling velocity. Each frame of the fling then
 * dispatches its delta through [onPreScroll] and [onPostScroll] with [NestedScrollSource.Fling].
 * When the fling reaches an end or settles, [onPostFling] runs once (innermost first) with the
 * velocity consumed so far and the velocity remaining at that moment; only velocity still left
 * after all ancestors decline feeds the innermost container's overscroll absorb.
 */
public interface NestedScrollConnection {
    /**
     * Called before the scrollable child consumes [available] px (outermost ancestor first). Return
     * the portion of [available] consumed by this connection.
     */
    public fun onPreScroll(available: Offset, source: NestedScrollSource): Offset = Offset.Zero

    /**
     * Called after the scrollable child (and inner ancestors) consumed [consumed] px, leaving
     * [available] px unconsumed (innermost ancestor first). Return the portion of [available]
     * consumed by this connection.
     */
    public fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset = Offset.Zero

    /**
     * Called synchronously when a drag lifts with [available] px/s before the child starts its
     * fling (outermost ancestor first). Return the velocity consumed by this connection.
     */
    public fun onPreFling(available: Velocity): Velocity = Velocity.Zero

    /**
     * Called once when the child's fling ends or hits a hard stop after consuming [consumed] px/s
     * with [available] px/s left over (innermost ancestor first). Return the velocity consumed; any
     * velocity still left after all ancestors decline is absorbed by the innermost scroller's
     * overscroll effect.
     */
    public fun onPostFling(consumed: Velocity, available: Velocity): Velocity = Velocity.Zero
}

internal class NestedScrollModifier(
    outer: Modifier,
    private val connection: NestedScrollConnection,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.addNestedScrollConnection(connection)
    }
}

/**
 * Attaches [connection] to this node so it participates in nested scroll and fling gestures from
 * scrollable descendants (or from this node itself when applied to a scroll container; RFC §8.5).
 *
 * Multiple [Modifier.nestedScroll] modifiers on the same node participate in chain order:
 * outer-to-inner for [NestedScrollConnection.onPreScroll] and [NestedScrollConnection.onPreFling],
 * and inner-to-outer for [NestedScrollConnection.onPostScroll] and
 * [NestedScrollConnection.onPostFling]. Callbacks run on the UI thread.
 */
public fun Modifier.nestedScroll(connection: NestedScrollConnection): Modifier =
    NestedScrollModifier(this, connection)
