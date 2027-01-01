package crow.ui

import crow.runtime.BoundTo
import crow.runtime.IntrinsicModifier
import crow.runtime.Once
import crow.runtime.Props
import crow.runtime.liveIntProp
import crow.signals.IntBindable
import crow.signals.IntProp
import crow.signals.bindInt
import crow.signals.untrackOr
import crow.ui.node.LNode
import crow.ui.node.StackedPaint
import crow.ui.node.addAspectRatio
import crow.ui.node.addDefaultMinSize
import crow.ui.node.addIntrinsicHeight
import crow.ui.node.addIntrinsicWidth
import crow.ui.node.addOnGloballyPositioned
import crow.ui.node.addOnPlaced
import crow.ui.node.addOnSizeChanged
import crow.ui.node.addRelativePadding
import crow.ui.node.addRequiredSize
import crow.ui.node.addSizeIn
import crow.ui.node.addWrapContent
import crow.ui.node.anchorSurface
import crow.ui.node.cornersOf
import crow.ui.node.setBorderStage
import crow.ui.node.setClickStage
import crow.ui.node.setClickable
import crow.ui.node.setClipStage
import crow.ui.node.setGlobalPosStage
import crow.ui.node.setMinTouchTarget
import crow.ui.node.setPlacedStage
import crow.ui.node.setShadowStage
import crow.ui.node.setSizeChangedStage
import crow.ui.node.stackBackground
import crow.ui.node.stackBorder
import crow.ui.node.weightWraps
import kotlin.jvm.JvmField
import kotlin.jvm.JvmInline
import kotlin.math.roundToInt

/** Intrinsic measurement mode for [Modifier.width] and [Modifier.height] (RFC §8.3). */
public enum class IntrinsicSize {
    /**
     * Minimum size at which the subtree can still render its content properly (for example, the
     * widest breakable segment of text, the sum of children's minimum widths in a row, or the
     * widest child in a column or flow).
     */
    Min,

    /**
     * Preferred natural size without wrapping or clipping (for example, the full unwrapped line of
     * text, the sum of children's maximum widths in a row, or the widest child in a column).
     */
    Max,
}

/**
 * A length in density-independent pixels. Lengths add, scale and compare like numbers, so a size
 * can be written as what it's made of: `16.dp + 30.dp`, `gap * 2`, `if (width < 600.dp)`.
 * Arithmetic with [Unspecified] stays [Unspecified].
 *
 * @param value Magnitude in dp (or [Float.NaN] for [Unspecified]).
 */
@JvmInline
public value class Dp(public val value: Float) : Comparable<Dp> {
    /** The two lengths end to end. */
    public operator fun plus(other: Dp): Dp = Dp(value + other.value)

    /** What's left of this length after [other]. */
    public operator fun minus(other: Dp): Dp = Dp(value - other.value)

    /** This length in the other direction, for offsets. */
    public operator fun unaryMinus(): Dp = Dp(-value)

    /** This length [factor] times over. */
    public operator fun times(factor: Float): Dp = Dp(value * factor)

    /** This length [factor] times over. */
    public operator fun times(factor: Int): Dp = Dp(value * factor)

    /** One of [parts] equal parts of this length. */
    public operator fun div(parts: Float): Dp = Dp(value / parts)

    /** One of [parts] equal parts of this length. */
    public operator fun div(parts: Int): Dp = Dp(value / parts)

    /** How many times [other] fits in this length. */
    public operator fun div(other: Dp): Float = value / other.value

    /** Orders lengths by size. */
    override fun compareTo(other: Dp): Int = value.compareTo(other.value)

    /** Companion holding [Unspecified]. */
    public companion object {
        /** An unspecified [Dp] bound. */
        public val Unspecified: Dp = Dp(Float.NaN)
    }
}

/** Converts this [Int] to density-independent pixels ([Dp]). */
public val Int.dp: Dp
    get() = Dp(toFloat())

/** Converts this [Float] to density-independent pixels ([Dp]). */
public val Float.dp: Dp
    get() = Dp(this)

/** Converts this [Double] to density-independent pixels ([Dp]), so `1.5.dp` needs no `f`. */
public val Double.dp: Dp
    get() = Dp(toFloat())

/**
 * How content is aligned within available space (Compose's `Alignment`).
 *
 * Uses horizontal and vertical biases in `-1f..1f` (`-1f`: start/top, `0f`: center, `1f`:
 * end/bottom), matching Compose's `BiasAlignment` rounding. Start and End mirror automatically when
 * the host lays out right-to-left (RTL).
 */
public class Alignment
private constructor(
    internal val horizontalBias: Float,
    internal val verticalBias: Float,
    @PublishedApi internal val code: Int,
) {
    /**
     * Computes the horizontal offset in px for a child of [width] inside [spaceWidth], honoring
     * [rtl].
     */
    public fun alignX(width: Int, spaceWidth: Int, rtl: Boolean = false): Int {
        val bias = if (rtl) -horizontalBias else horizontalBias
        return ((spaceWidth - width) / 2f * (1f + bias)).roundToInt()
    }

    /** Computes the vertical offset in px for a child of [height] inside [spaceHeight]. */
    public fun alignY(height: Int, spaceHeight: Int): Int =
        ((spaceHeight - height) / 2f * (1f + verticalBias)).roundToInt()

    /**
     * Horizontal alignment within available width (Compose's `Alignment.Horizontal`); Start/End
     * mirror in RTL.
     */
    public class Horizontal
    internal constructor(
        internal val bias: Float,
        @PublishedApi internal val code: Int,
        @PublishedApi internal val arrangeKind: Int,
    ) {
        /** Computes the horizontal offset in px for [size] inside [space], honoring [rtl]. */
        public fun align(size: Int, space: Int, rtl: Boolean = false): Int {
            val resolved = if (rtl) -bias else bias
            return ((space - size) / 2f * (1f + resolved)).roundToInt()
        }
    }

    /** Vertical alignment within available height (Compose's `Alignment.Vertical`). */
    public class Vertical
    internal constructor(
        internal val bias: Float,
        @PublishedApi internal val code: Int,
        @PublishedApi internal val arrangeKind: Int,
    ) {
        /** Computes the vertical offset in px for [size] inside [space]. */
        public fun align(size: Int, space: Int): Int =
            ((space - size) / 2f * (1f + bias)).roundToInt()
    }

    /** Standard two-dimensional, vertical, and horizontal alignments. */
    public companion object {
        /** Top-start corner (mirrors horizontally in RTL). */
        public val TopStart: Alignment = Alignment(-1f, -1f, LNode.ALIGN_TOP_START)

        /** Top edge, horizontally centered. */
        public val TopCenter: Alignment = Alignment(0f, -1f, LNode.ALIGN_TOP_CENTER)

        /** Top-end corner (mirrors horizontally in RTL). */
        public val TopEnd: Alignment = Alignment(1f, -1f, LNode.ALIGN_TOP_END)

        /** Vertically centered on the start edge (mirrors horizontally in RTL). */
        public val CenterStart: Alignment = Alignment(-1f, 0f, LNode.ALIGN_CENTER_START)

        /** Centered on both axes. */
        public val Center: Alignment = Alignment(0f, 0f, LNode.ALIGN_CENTER)

        /** Vertically centered on the end edge (mirrors horizontally in RTL). */
        public val CenterEnd: Alignment = Alignment(1f, 0f, LNode.ALIGN_CENTER_END)

        /** Bottom-start corner (mirrors horizontally in RTL). */
        public val BottomStart: Alignment = Alignment(-1f, 1f, LNode.ALIGN_BOTTOM_START)

        /** Bottom edge, horizontally centered. */
        public val BottomCenter: Alignment = Alignment(0f, 1f, LNode.ALIGN_BOTTOM_CENTER)

        /** Bottom-end corner (mirrors horizontally in RTL). */
        public val BottomEnd: Alignment = Alignment(1f, 1f, LNode.ALIGN_BOTTOM_END)

        /** Aligned to the top edge vertically. */
        public val Top: Vertical = Vertical(-1f, LNode.ALIGN_TOP_START, LNode.ARRANGE_START)

        /** Centered vertically. */
        public val CenterVertically: Vertical =
            Vertical(0f, LNode.ALIGN_CENTER, LNode.ARRANGE_CENTER)

        /** Aligned to the bottom edge vertically. */
        public val Bottom: Vertical = Vertical(1f, LNode.ALIGN_BOTTOM_START, LNode.ARRANGE_END)

        /** Aligned to the horizontal start edge (mirrors in RTL). */
        public val Start: Horizontal = Horizontal(-1f, LNode.ALIGN_TOP_START, LNode.ARRANGE_START)

        /** Centered horizontally. */
        public val CenterHorizontally: Horizontal =
            Horizontal(0f, LNode.ALIGN_CENTER, LNode.ARRANGE_CENTER)

        /** Aligned to the horizontal end edge (mirrors in RTL). */
        public val End: Horizontal = Horizontal(1f, LNode.ALIGN_TOP_END, LNode.ARRANGE_END)
    }
}

/** Shapes for backgrounds, borders, clips, and shadows. */
public sealed class Shape {
    /** Sharp 90-degree rectangular corners. */
    public data object Rectangle : Shape()

    /** Fully circular or pill-rounded shape inscribed in the node's bounds. */
    public data object Circle : Shape()

    /**
     * Rectangle with individually rounded corners in dp.
     *
     * @param topStart Top-start corner radius in dp.
     * @param topEnd Top-end corner radius in dp.
     * @param bottomEnd Bottom-end corner radius in dp.
     * @param bottomStart Bottom-start corner radius in dp.
     * @param continuous Whether the edges ease into the corners as on iOS, instead of turning along
     *   a circle's arc; see [ContinuousCornerShape].
     */
    public data class Rounded(
        val topStart: Float,
        val topEnd: Float,
        val bottomEnd: Float,
        val bottomStart: Float,
        val continuous: Boolean = false,
    ) : Shape()
}

/** Alias for [Shape.Rectangle]. */
public val RectangleShape: Shape
    get() = Shape.Rectangle

/** Alias for [Shape.Circle]. */
public val CircleShape: Shape
    get() = Shape.Circle

/** Returns a [Shape.Rounded] with all four corners rounded by [radius]. */
public fun RoundedCornerShape(radius: Dp): Shape =
    Shape.Rounded(radius.value, radius.value, radius.value, radius.value)

/** Returns a [Shape.Rounded] with each corner radius specified individually. */
public fun RoundedCornerShape(
    topStart: Dp = 0.dp,
    topEnd: Dp = 0.dp,
    bottomEnd: Dp = 0.dp,
    bottomStart: Dp = 0.dp,
): Shape = Shape.Rounded(topStart.value, topEnd.value, bottomEnd.value, bottomStart.value)

/**
 * A rounded rectangle with the corners iOS draws: the edge starts to bend well before the corner,
 * so it flows into the curve instead of meeting an arc. It looks calmer than [RoundedCornerShape]
 * at the same radius, most of all on large surfaces such as cards and sheets. Use it anywhere a
 * shape goes: backgrounds, borders, clips and shadows. Material 3 asks for [RoundedCornerShape].
 */
public fun ContinuousCornerShape(radius: Dp): Shape =
    Shape.Rounded(radius.value, radius.value, radius.value, radius.value, continuous = true)

/** A [ContinuousCornerShape] with each corner radius specified individually. */
public fun ContinuousCornerShape(
    topStart: Dp = 0.dp,
    topEnd: Dp = 0.dp,
    bottomEnd: Dp = 0.dp,
    bottomStart: Dp = 0.dp,
): Shape =
    Shape.Rounded(
        topStart.value,
        topEnd.value,
        bottomEnd.value,
        bottomStart.value,
        continuous = true,
    )

/**
 * Vertical two-color linear gradient for [Modifier.background].
 *
 * @param top ARGB color at the top edge.
 * @param bottom ARGB color at the bottom edge.
 */
public data class VerticalGradient(val top: Int, val bottom: Int)

/** Writes [shape] into [node] as its background shape (radii in px). */
internal fun applyShape(node: LNode, env: UiEnv, shape: Shape) {
    when (shape) {
        Shape.Rectangle -> node.backgroundShape = LNode.SHAPE_RECT
        Shape.Circle -> node.backgroundShape = LNode.SHAPE_CIRCLE
        is Shape.Rounded ->
            node.setCornerRadii(
                env.px(shape.topStart).toFloat(),
                env.px(shape.topEnd).toFloat(),
                env.px(shape.bottomEnd).toFloat(),
                env.px(shape.bottomStart).toFloat(),
                shape.continuous,
            )
    }
}

/** The node shape constant of [shape] (`LNode.SHAPE_*`). */
private fun shapeKind(shape: Shape): Int =
    when (shape) {
        Shape.Rectangle -> LNode.SHAPE_RECT
        Shape.Circle -> LNode.SHAPE_CIRCLE
        is Shape.Rounded -> LNode.SHAPE_ROUNDED
    }

/** The corners of a rounded [shape] in px (see [cornersOf]); null for the other shapes. */
private fun shapeRadii(env: UiEnv, shape: Shape): FloatArray? {
    if (shape !is Shape.Rounded) return null
    return cornersOf(
        env.px(shape.topStart).toFloat(),
        env.px(shape.topEnd).toFloat(),
        env.px(shape.bottomEnd).toFloat(),
        env.px(shape.bottomStart).toFloat(),
        shape.continuous,
    )
}

/** Adds a background over the one [node] already has (see [crow.ui.node.StackedPaint]). */
internal fun stackBackground(node: LNode, env: UiEnv, stage: Int, shape: Shape): StackedPaint =
    node.stackBackground(stage, shapeKind(shape), shapeRadii(env, shape))

/**
 * An ordered chain of modifiers, Compose-style. Built-in modifiers are *intrinsic*: applying a
 * chain writes them into the node's packed fields (RFC §6.4) instead of keeping a chain of modifier
 * objects alive per node.
 *
 * Order matters as in Compose, applied outer to inner: `padding` before a size, background or click
 * target is an outer margin (unpainted, not clickable); after one, it is inner padding.
 *
 * Each modifier is one immutable object linking to the part of the chain outside it, so a chain can
 * be stored, shared between nodes and combined with [then]. (Inside inline containers the compiler
 * can also write a chain of built-ins straight into the node, with no objects at all.)
 *
 * Modifiers are reactive where it matters (RFC §6.2): a `@Props` factory such as [background]
 * receives a dynamic argument as a getter and binds it to the node when the chain is applied, so
 * `Modifier.background(if (liked) Red else Gray)` updates the node's color directly, with no re-run
 * and no new modifier. Parameters of type `Modifier` are therefore never wrapped in getters.
 */
@Props
public open class Modifier
internal constructor(
    /** The part of the chain applied before this one (outside it). */
    @JvmField internal val outer: Modifier?
) {
    init {
        crow.ui.node.activeMountProbe?.onModifierAllocated(this)
    }

    /** The empty modifier. */
    public companion object : Modifier(null)

    /** Applies this modifier alone. */
    internal open fun applySelf(node: LNode, env: UiEnv) {}

    /**
     * Whether this link writes accessibility/agent semantics rather than layout, drawing, or input
     * state, so composite containers (like DSL [LazyColumn]/[LazyRow]) can forward caller semantics
     * directly to their inner scrollable node without duplicating them on the layout wrapper.
     */
    internal open val isSemanticsLink: Boolean
        get() = false

    /**
     * Applies only the semantics (or only the non-semantics) links in this chain, outermost first.
     */
    internal open fun applyFiltered(node: LNode, env: UiEnv, semanticsOnly: Boolean) {
        outer?.applyFiltered(node, env, semanticsOnly)
        if (isSemanticsLink == semanticsOnly) {
            applySelf(node, env)
        }
    }

    /** Writes this chain into [node], outermost first. */
    @PublishedApi
    internal fun applyTo(node: LNode, env: UiEnv) {
        outer?.applyTo(node, env)
        applySelf(node, env)
    }

    /** This chain, then [other] inside it. */
    public infix fun then(other: Modifier): Modifier =
        when {
            other === Modifier -> this
            this === Modifier -> other
            else -> Combined(this, other)
        }

    private class Combined(private val first: Modifier, private val second: Modifier) :
        Modifier(null) {
        override fun applySelf(node: LNode, env: UiEnv) {
            first.applyTo(node, env)
            second.applyTo(node, env)
        }

        override fun applyFiltered(node: LNode, env: UiEnv, semanticsOnly: Boolean) {
            first.applyFiltered(node, env, semanticsOnly)
            second.applyFiltered(node, env, semanticsOnly)
        }
    }
}

internal class FilteredModifier(
    private val source: Modifier,
    private val semanticsOnly: Boolean,
) : Modifier(null) {
    override fun applySelf(node: LNode, env: UiEnv) {
        source.applyFiltered(node, env, semanticsOnly)
    }

    override fun applyFiltered(node: LNode, env: UiEnv, semanticsOnly: Boolean) {
        if (this.semanticsOnly == semanticsOnly) {
            source.applyFiltered(node, env, semanticsOnly)
        }
    }
}

internal fun Modifier.withoutSemantics(): Modifier =
    if (this === Modifier) Modifier else FilteredModifier(this, semanticsOnly = false)

internal fun Modifier.semanticsOnly(): Modifier =
    if (this === Modifier) Modifier else FilteredModifier(this, semanticsOnly = true)

// Intrinsic modifiers. Sizes are kept in dp as plain floats (no boxed `Dp`); NaN means unset.

internal class PaddingModifier(
    outer: Modifier,
    private val left: Float,
    private val top: Float,
    private val right: Float,
    private val bottom: Float,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) =
        applyPadding(node, env, left, top, right, bottom)
}

internal class SizeModifier(
    outer: Modifier,
    private val width: Float,
    private val height: Float,
    private val fillWidth: Boolean,
    private val fillHeight: Boolean,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) =
        applySize(node, env, width, height, fillWidth, fillHeight)
}

internal class WeightModifier(
    outer: Modifier,
    private val weight: Float,
    private val wrap: Boolean = false,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.weight = weight
        if (wrap) node.weightWraps = true
    }
}

internal class BackgroundModifier(
    outer: Modifier,
    private val color: Int,
    private val colorProp: IntProp?,
    private val shape: Shape,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        applyBackground(node, env, color, colorProp, shape)
    }
}

internal class ClickableModifier(
    outer: Modifier,
    private val onClick: () -> Unit,
    private val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) =
        applyClickableWithOwner(node, onClick, owner ?: crow.signals.currentOwner())
}

// Appliers: what each intrinsic modifier writes into a node. Shared by the modifier objects above
// and by chains the compiler fuses into direct calls.

@PublishedApi
internal fun applyPadding(
    node: LNode,
    env: UiEnv,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
) {
    // Applied at this position in the chain: before a size it adds to the outer size; after a size
    // it eats into the content (see LNode's box model and layout chain). Logical start/end resolve
    // against effectiveRtl() at layout time (symmetric horizontal padding stays on the fast path).
    node.addRelativePadding(env.px(left), env.px(top), env.px(right), env.px(bottom))
}

@PublishedApi
internal fun applySize(
    node: LNode,
    env: UiEnv,
    width: Float,
    height: Float,
    fillWidth: Boolean,
    fillHeight: Boolean,
) {
    val w = if (fillWidth) LNode.FILL else if (!width.isNaN()) env.px(width) else LNode.WRAP
    val h = if (fillHeight) LNode.FILL else if (!height.isNaN()) env.px(height) else LNode.WRAP
    node.addSize(w, h)
}

/**
 * Fills [node]'s box and returns what its color is bound to: the node, or for a second background
 * the paint stacked over the first. The compiler binds a component's own state to that result.
 */
@PublishedApi
internal fun applyBackground(
    node: LNode,
    env: UiEnv,
    color: Int,
    colorProp: IntProp?,
    shape: Shape,
): IntBindable {
    val stage = node.anchorSurface()
    if (node.has(LNode.F_HAS_BG)) {
        val paint = stackBackground(node, env, stage, shape)
        paint.color = if (colorProp == null) color else untrackOr(0) { colorProp.get() }
        if (colorProp != null) bindInt(colorProp, paint, LNode.SLOT_BACKGROUND)
        return paint
    }
    applyShape(node, env, shape)
    node.markBackground(stage)
    if (colorProp == null) {
        node.background = color
    } else {
        // Set the current color as the initial state, so the binding's first apply is a no-op
        // (it must not count as a change for layer promotion), then follow changes.
        node.background = untrackOr(0) { colorProp.get() }
        bindInt(colorProp, node, LNode.SLOT_BACKGROUND)
    }
    return node
}

@PublishedApi
internal fun applyClickable(node: LNode, onClick: () -> Unit): Unit =
    applyClickableWithOwner(node, onClick, crow.signals.currentOwner())

internal fun applyClickableWithOwner(
    node: LNode,
    onClick: () -> Unit,
    owner: crow.signals.Owner?,
) {
    val stage = node.anchorSurface()
    node.setClickable(onClick = onClick, owner = owner)
    node.setClickStage(stage)
}

// Factories. Each is fusable: its applier takes (node, env, <the same parameters>).

/**
 * Applies equal padding of [all] on all four sides at this point in the modifier chain (layout
 * phase).
 */
@IntrinsicModifier("fusePaddingAll")
public fun Modifier.padding(all: Dp): Modifier =
    PaddingModifier(this, all.value, all.value, all.value, all.value)

/**
 * Applies [horizontal] padding on the start/end sides and [vertical] padding on top/bottom (layout
 * phase).
 */
@IntrinsicModifier("fusePaddingHV")
public fun Modifier.padding(horizontal: Dp = 0.dp, vertical: Dp = 0.dp): Modifier =
    PaddingModifier(this, horizontal.value, vertical.value, horizontal.value, vertical.value)

/** Applies individual padding on [start], [top], [end], and [bottom] sides (layout phase). */
@IntrinsicModifier("fusePaddingSides")
public fun Modifier.padding(
    start: Dp = 0.dp,
    top: Dp = 0.dp,
    end: Dp = 0.dp,
    bottom: Dp = 0.dp,
): Modifier = PaddingModifier(this, start.value, top.value, end.value, bottom.value)

/** Sizes the node to fill the incoming maximum width (layout phase). */
@IntrinsicModifier("fuseFillMaxWidth")
public fun Modifier.fillMaxWidth(): Modifier =
    SizeModifier(this, Float.NaN, Float.NaN, fillWidth = true, fillHeight = false)

/**
 * Sizes the node to fill the incoming maximum height (layout phase).
 *
 * Inside a bounded [Column], an unweighted child with `fillMaxHeight()` acts as an implicit
 * `weight(1f)`: fixed-height siblings (including any placed after it, such as a footer) are
 * measured first, and filling/weighted children split the remaining height. Inside an unbounded
 * [Column] (for example inside a `VerticalScroll`), `fillMaxHeight()` has no finite bound and wraps
 * its content.
 */
public fun Modifier.fillMaxHeight(): Modifier =
    SizeModifier(this, Float.NaN, Float.NaN, fillWidth = false, fillHeight = true)

/**
 * Sizes the node to fill both incoming maximum width and height (layout phase).
 *
 * Inside a bounded [Column], an unweighted child with `fillMaxSize()` acts as an implicit
 * `weight(1f)` on the vertical axis: fixed-height siblings (including any placed after it, such as
 * a footer) are measured first, and filling/weighted children split the remaining height. Inside an
 * unbounded [Column] (for example inside a `VerticalScroll`), the vertical axis wraps its content.
 */
@IntrinsicModifier("fuseFillMaxSize")
public fun Modifier.fillMaxSize(): Modifier =
    SizeModifier(this, Float.NaN, Float.NaN, fillWidth = true, fillHeight = true)

/** Sets both width and height to [size] (clamped to incoming constraints; layout phase). */
@IntrinsicModifier("fuseSize")
public fun Modifier.size(size: Dp): Modifier =
    SizeModifier(this, size.value, size.value, fillWidth = false, fillHeight = false)

/** Sets [width] and [height] (clamped to incoming constraints; layout phase). */
@IntrinsicModifier("fuseSizeWH")
public fun Modifier.size(width: Dp, height: Dp): Modifier =
    SizeModifier(this, width.value, height.value, fillWidth = false, fillHeight = false)

/**
 * Gives the node a proportional share ([weight]) of its enclosing [Row] or [Column]'s remaining
 * main-axis space, filling its full share.
 */
@IntrinsicModifier("fuseWeight")
public fun Modifier.weight(weight: Float): Modifier = WeightModifier(this, weight)

/**
 * Gives the node a share of its row's or column's leftover space in proportion to [weight]. With
 * [fill] (the default, as in Compose) it takes its whole share; with `fill = false` the share is
 * only a maximum and the node wraps its content within it.
 */
public fun Modifier.weight(weight: Float, fill: Boolean): Modifier =
    WeightModifier(this, weight, wrap = !fill)

/**
 * Fills the node's box with [color] in [shape] (draw phase). [color] is live and binds directly to
 * the node's background slot when dynamic; [shape] is read once at mount.
 */
@Props
@IntrinsicModifier("fuseBackground")
public fun Modifier.background(color: Int, shape: Shape = Shape.Rectangle): Modifier =
    BackgroundModifier(this, color, liveIntProp(color), shape)

/**
 * Makes this node's box at this modifier stage a clickable, focusable target that invokes [onClick]
 * on the UI thread when activated by tap or keyboard/accessibility action.
 */
@IntrinsicModifier("fuseClickable")
public fun Modifier.clickable(onClick: () -> Unit): Modifier = ClickableModifier(this, onClick)

// Fused appliers: what the compiler calls instead of building the chain (see IntrinsicModifier).

@PublishedApi
internal fun fusePaddingAll(node: LNode, env: UiEnv, all: Dp): Unit =
    applyPadding(node, env, all.value, all.value, all.value, all.value)

@PublishedApi
internal fun fusePaddingHV(
    node: LNode,
    env: UiEnv,
    horizontal: Dp = 0.dp,
    vertical: Dp = 0.dp,
): Unit =
    applyPadding(node, env, horizontal.value, vertical.value, horizontal.value, vertical.value)

@PublishedApi
internal fun fusePaddingSides(
    node: LNode,
    env: UiEnv,
    start: Dp = 0.dp,
    top: Dp = 0.dp,
    end: Dp = 0.dp,
    bottom: Dp = 0.dp,
): Unit = applyPadding(node, env, start.value, top.value, end.value, bottom.value)

@PublishedApi
internal fun fuseFillMaxWidth(node: LNode, env: UiEnv): Unit =
    applySize(node, env, Float.NaN, Float.NaN, fillWidth = true, fillHeight = false)

@PublishedApi
internal fun fuseFillMaxSize(node: LNode, env: UiEnv): Unit =
    applySize(node, env, Float.NaN, Float.NaN, fillWidth = true, fillHeight = true)

@PublishedApi
internal fun fuseSize(node: LNode, env: UiEnv, size: Dp): Unit =
    applySize(node, env, size.value, size.value, fillWidth = false, fillHeight = false)

@PublishedApi
internal fun fuseSizeWH(node: LNode, env: UiEnv, width: Dp, height: Dp): Unit =
    applySize(node, env, width.value, height.value, fillWidth = false, fillHeight = false)

@PublishedApi
internal fun fuseWeight(node: LNode, @Suppress("UNUSED_PARAMETER") env: UiEnv, weight: Float) {
    node.weight = weight
}

@Props
@PublishedApi
internal fun fuseBackground(
    @Once node: LNode,
    @Once env: UiEnv,
    @BoundTo(LNode.SLOT_BACKGROUND) color: Int,
    shape: Shape = Shape.Rectangle,
): IntBindable = applyBackground(node, env, color, liveIntProp(color), shape)

@PublishedApi
internal fun fuseClickable(
    node: LNode,
    @Suppress("UNUSED_PARAMETER") env: UiEnv,
    onClick: () -> Unit,
): Unit = applyClickable(node, onClick)

// Shapes, gradients, shadows, fractional widths.

internal class GradientModifier(
    outer: Modifier,
    private val gradient: VerticalGradient,
    private val gradientProp: crow.signals.Prop<VerticalGradient>?,
    private val shape: Shape,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) =
        applyGradient(node, env, gradient, gradientProp, shape)
}

internal class ShadowModifier(
    outer: Modifier,
    private val elevation: Float,
    private val shape: Shape,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) = applyShadow(node, env, elevation, shape)
}

internal class FractionModifier(outer: Modifier, private val fraction: Float) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) = applyFraction(node, fraction)
}

@PublishedApi
internal fun applyGradient(
    node: LNode,
    env: UiEnv,
    gradient: VerticalGradient,
    gradientProp: crow.signals.Prop<VerticalGradient>?,
    shape: Shape,
) {
    val stage = node.anchorSurface()
    if (node.has(LNode.F_HAS_BG)) {
        val paint = stackBackground(node, env, stage, shape)
        if (gradientProp == null) {
            paint.setBrush(Brush.verticalGradient(listOf(gradient.top, gradient.bottom)))
        } else {
            crow.signals.renderEffect({ gradientProp.get() }) { g, _ ->
                paint.setBrush(Brush.verticalGradient(listOf(g.top, g.bottom)))
            }
        }
        return
    }
    applyShape(node, env, shape)
    node.markBackground(stage)
    if (gradientProp == null) {
        node.setVerticalGradient(gradient.top, gradient.bottom)
    } else {
        // Live: follow the gradient in the draw phase (a palette that arrives after mount).
        crow.signals.renderEffect({ gradientProp.get() }) { g, _ ->
            node.setVerticalGradient(g.top, g.bottom)
        }
    }
}

@PublishedApi
internal fun applyShadow(node: LNode, env: UiEnv, elevation: Float, shape: Shape) {
    val stage = node.anchorSurface()
    applyShape(node, env, shape)
    node.setShadowStage(stage)
    node.setElevation(env.px(elevation).toFloat())
}

@PublishedApi
internal fun applyFraction(node: LNode, fraction: Float) {
    node.addSize(LNode.FILL, LNode.WRAP, fraction.coerceIn(0f, 1f))
}

/**
 * Fills the node's box with a vertical [gradient] in [shape]. [gradient] is live (draw phase only).
 */
@Props
@IntrinsicModifier("fuseGradient")
public fun Modifier.background(
    gradient: VerticalGradient,
    shape: Shape = Shape.Rectangle,
): Modifier = GradientModifier(this, gradient, crow.runtime.liveProp(gradient), shape)

/** The platform's shadow (ambient and spot) of [elevation] under the node's [shape]. */
@IntrinsicModifier("fuseShadow")
public fun Modifier.shadow(elevation: Dp, shape: Shape = Shape.Rectangle): Modifier =
    ShadowModifier(this, elevation.value, shape)

/** Fills [fraction] of the available width. */
@IntrinsicModifier("fuseFillMaxWidthFraction")
public fun Modifier.fillMaxWidth(fraction: Float): Modifier = FractionModifier(this, fraction)

@Props
@PublishedApi
internal fun fuseGradient(
    @Once node: LNode,
    @Once env: UiEnv,
    gradient: VerticalGradient,
    shape: Shape = Shape.Rectangle,
): Unit = applyGradient(node, env, gradient, crow.runtime.liveProp(gradient), shape)

@PublishedApi
internal fun fuseShadow(
    node: LNode,
    env: UiEnv,
    elevation: Dp,
    shape: Shape = Shape.Rectangle,
): Unit = applyShadow(node, env, elevation.value, shape)

@PublishedApi
internal fun fuseFillMaxWidthFraction(
    node: LNode,
    @Suppress("UNUSED_PARAMETER") env: UiEnv,
    fraction: Float,
): Unit = applyFraction(node, fraction)

/** A fixed height; the width stays as it is. */
@IntrinsicModifier("fuseHeight")
public fun Modifier.height(height: Dp): Modifier =
    SizeModifier(this, Float.NaN, height.value, fillWidth = false, fillHeight = false)

/**
 * A height that follows what [height] reads (a collapsing header, a size animation): it changes in
 * the layout phase only, re-measuring this node and what depends on it, never remounting. Compose's
 * `height(…)` with a changing value, without recomposition:
 * ```
 * var header by signal(200f)
 * Box(Modifier.fillMaxWidth().height { header.dp }.background(primary))
 * ```
 */
public fun Modifier.height(height: () -> Dp): Modifier = LiveSizeModifier(this, null, height)

/** A width that follows what [width] reads, re-measuring only (see the live `height`). */
public fun Modifier.width(width: () -> Dp): Modifier = LiveSizeModifier(this, width, null)

/**
 * A size that follows what [width] and [height] read, re-measuring only (see the live `height`).
 */
public fun Modifier.size(width: () -> Dp, height: () -> Dp): Modifier =
    LiveSizeModifier(this, width, height)

internal class LiveSizeModifier(
    outer: Modifier,
    private val width: (() -> Dp)?,
    private val height: (() -> Dp)?,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val size = node.addDynamicSize()
        // One layout-phase binding; px packed in a Long so a size animation compares cheaply.
        crow.signals.renderEffect({
            val w = width?.let { env.px(it()) } ?: LNode.WRAP
            val h = height?.let { env.px(it()) } ?: LNode.WRAP
            (w.toLong() shl 32) or (h.toLong() and 0xFFFFFFFFL)
        }) { packed, _ ->
            size.set((packed shr 32).toInt(), packed.toInt())
        }
    }
}

/** A fixed width; the height stays as it is. */
@IntrinsicModifier("fuseWidth")
public fun Modifier.width(width: Dp): Modifier =
    SizeModifier(this, width.value, Float.NaN, fillWidth = false, fillHeight = false)

@PublishedApi
internal fun fuseHeight(node: LNode, env: UiEnv, height: Dp): Unit =
    applySize(node, env, Float.NaN, height.value, fillWidth = false, fillHeight = false)

@PublishedApi
internal fun fuseWidth(node: LNode, env: UiEnv, width: Dp): Unit =
    applySize(node, env, width.value, Float.NaN, fillWidth = false, fillHeight = false)

// Size constraints: widthIn, heightIn, sizeIn, defaultMinSize, requiredSize, wrapContentSize.

internal class SizeInModifier(
    outer: Modifier,
    private val minWidth: Float,
    private val minHeight: Float,
    private val maxWidth: Float,
    private val maxHeight: Float,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) =
        applySizeIn(node, env, minWidth, minHeight, maxWidth, maxHeight)
}

internal class DefaultMinSizeModifier(
    outer: Modifier,
    private val minWidth: Float,
    private val minHeight: Float,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) =
        applyDefaultMinSize(node, env, minWidth, minHeight)
}

internal class RequiredSizeModifier(
    outer: Modifier,
    private val width: Float,
    private val height: Float,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) = applyRequiredSize(node, env, width, height)
}

internal class WrapContentModifier(
    outer: Modifier,
    private val horizontal: Boolean,
    private val vertical: Boolean,
    private val horizontalBias: Float,
    private val verticalBias: Float,
    private val unbounded: Boolean,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) =
        applyWrapContent(node, horizontal, vertical, horizontalBias, verticalBias, unbounded)
}

private fun dpToConstraintPx(env: UiEnv, dp: Float): Int =
    when {
        dp.isNaN() -> LNode.UNSPECIFIED
        dp == Float.POSITIVE_INFINITY -> LNode.INFINITE
        else -> maxOf(0, env.px(dp))
    }

@PublishedApi
internal fun applySizeIn(
    node: LNode,
    env: UiEnv,
    minWidth: Float,
    minHeight: Float,
    maxWidth: Float,
    maxHeight: Float,
) {
    node.addSizeIn(
        minWidth = dpToConstraintPx(env, minWidth),
        maxWidth = dpToConstraintPx(env, maxWidth),
        minHeight = dpToConstraintPx(env, minHeight),
        maxHeight = dpToConstraintPx(env, maxHeight),
    )
}

@PublishedApi
internal fun applyDefaultMinSize(node: LNode, env: UiEnv, minWidth: Float, minHeight: Float) {
    node.addDefaultMinSize(
        minWidth = dpToConstraintPx(env, minWidth),
        minHeight = dpToConstraintPx(env, minHeight),
    )
}

@PublishedApi
internal fun applyRequiredSize(node: LNode, env: UiEnv, width: Float, height: Float) {
    node.addRequiredSize(
        width = dpToConstraintPx(env, width),
        height = dpToConstraintPx(env, height),
    )
}

@PublishedApi
internal fun applyWrapContent(
    node: LNode,
    horizontal: Boolean,
    vertical: Boolean,
    horizontalBias: Float,
    verticalBias: Float,
    unbounded: Boolean,
) {
    node.addWrapContent(horizontal, vertical, horizontalBias, verticalBias, unbounded)
}

/**
 * Constrains this node's width to lie between [min] and [max] (when specified), clamped to the
 * incoming constraints (Compose's `Modifier.widthIn`). Use this for minimum touch targets or fluid
 * widths that should stay within a range without overriding the parent's bounds.
 */
@IntrinsicModifier("fuseWidthIn")
public fun Modifier.widthIn(min: Dp = Dp.Unspecified, max: Dp = Dp.Unspecified): Modifier =
    SizeInModifier(
        this,
        minWidth = min.value,
        minHeight = Float.NaN,
        maxWidth = max.value,
        maxHeight = Float.NaN,
    )

/**
 * Constrains this node's height to lie between [min] and [max] (when specified), clamped to the
 * incoming constraints (layout phase). Use this for minimum row heights (such as list items) that
 * still grow when text wraps or font scale increases.
 */
@IntrinsicModifier("fuseHeightIn")
public fun Modifier.heightIn(min: Dp = Dp.Unspecified, max: Dp = Dp.Unspecified): Modifier =
    SizeInModifier(
        this,
        minWidth = Float.NaN,
        minHeight = min.value,
        maxWidth = Float.NaN,
        maxHeight = max.value,
    )

/**
 * Constrains this node's width and height to `[minWidth]..[maxWidth]` and
 * `[minHeight]..[maxHeight]` (for each specified bound), clamped to the incoming constraints
 * (Compose's `Modifier.sizeIn`).
 */
@IntrinsicModifier("fuseSizeIn")
public fun Modifier.sizeIn(
    minWidth: Dp = Dp.Unspecified,
    minHeight: Dp = Dp.Unspecified,
    maxWidth: Dp = Dp.Unspecified,
    maxHeight: Dp = Dp.Unspecified,
): Modifier = SizeInModifier(this, minWidth.value, minHeight.value, maxWidth.value, maxHeight.value)

/**
 * Sets a fallback minimum size ([minWidth], [minHeight]) that applies on each axis only when the
 * incoming minimum constraint is `0` (Compose's `Modifier.defaultMinSize`). Use this inside
 * reusable components so a caller's explicit size or minimum constraint wins over the component's
 * default minimum.
 */
@IntrinsicModifier("fuseDefaultMinSize")
public fun Modifier.defaultMinSize(
    minWidth: Dp = Dp.Unspecified,
    minHeight: Dp = Dp.Unspecified,
): Modifier = DefaultMinSizeModifier(this, minWidth.value, minHeight.value)

/**
 * Forces this node's width to [width] regardless of incoming constraints (Compose's
 * `Modifier.requiredWidth`). When [width] falls outside the incoming width bounds, the node reports
 * the clamped width to its parent and centers its content horizontally within it.
 */
@IntrinsicModifier("fuseRequiredWidth")
public fun Modifier.requiredWidth(width: Dp): Modifier =
    RequiredSizeModifier(this, width.value, Float.NaN)

/**
 * Forces this node's height to [height] regardless of incoming constraints (Compose's
 * `Modifier.requiredHeight`). When [height] falls outside the incoming height bounds, the node
 * reports the clamped height to its parent and centers its content vertically within it.
 */
@IntrinsicModifier("fuseRequiredHeight")
public fun Modifier.requiredHeight(height: Dp): Modifier =
    RequiredSizeModifier(this, Float.NaN, height.value)

/**
 * Forces this node to a [size] × [size] box regardless of incoming constraints (Compose's
 * `Modifier.requiredSize`), centering its content when incoming bounds disagree.
 */
@IntrinsicModifier("fuseRequiredSize")
public fun Modifier.requiredSize(size: Dp): Modifier =
    RequiredSizeModifier(this, size.value, size.value)

/**
 * Forces this node to [width] × [height] regardless of incoming constraints (Compose's
 * `Modifier.requiredSize`), centering its content on each axis where incoming bounds disagree.
 */
@IntrinsicModifier("fuseRequiredSizeWH")
public fun Modifier.requiredSize(width: Dp, height: Dp): Modifier =
    RequiredSizeModifier(this, width.value, height.value)

/**
 * Lets this node's content measure at its own width by relaxing the incoming minimum width to `0`
 * (and removing the maximum width when [unbounded] is `true`), then aligns the measured content
 * within the incoming width bounds using [align] (Compose's `Modifier.wrapContentWidth`).
 */
@IntrinsicModifier("fuseWrapContentWidth")
public fun Modifier.wrapContentWidth(
    align: Alignment.Horizontal = Alignment.CenterHorizontally,
    unbounded: Boolean = false,
): Modifier =
    WrapContentModifier(
        this,
        horizontal = true,
        vertical = false,
        horizontalBias = align.bias,
        verticalBias = 0f,
        unbounded = unbounded,
    )

/**
 * Lets this node's content measure at its own height by relaxing the incoming minimum height to `0`
 * (and removing the maximum height when [unbounded] is `true`), then aligns the measured content
 * within the incoming height bounds using [align] (Compose's `Modifier.wrapContentHeight`).
 */
@IntrinsicModifier("fuseWrapContentHeight")
public fun Modifier.wrapContentHeight(
    align: Alignment.Vertical = Alignment.CenterVertically,
    unbounded: Boolean = false,
): Modifier =
    WrapContentModifier(
        this,
        horizontal = false,
        vertical = true,
        horizontalBias = 0f,
        verticalBias = align.bias,
        unbounded = unbounded,
    )

/**
 * Lets this node's content measure at its own size by relaxing both incoming minimums to `0` (and
 * removing both maximums when [unbounded] is `true`), then aligns the measured content within the
 * incoming bounds using [align] (Compose's `Modifier.wrapContentSize`).
 */
@IntrinsicModifier("fuseWrapContentSize")
public fun Modifier.wrapContentSize(
    align: Alignment = Alignment.Center,
    unbounded: Boolean = false,
): Modifier =
    WrapContentModifier(
        this,
        horizontal = true,
        vertical = true,
        horizontalBias = align.horizontalBias,
        verticalBias = align.verticalBias,
        unbounded = unbounded,
    )

@PublishedApi
internal fun fuseWidthIn(
    node: LNode,
    env: UiEnv,
    min: Dp = Dp.Unspecified,
    max: Dp = Dp.Unspecified,
): Unit = applySizeIn(node, env, min.value, Float.NaN, max.value, Float.NaN)

@PublishedApi
internal fun fuseHeightIn(
    node: LNode,
    env: UiEnv,
    min: Dp = Dp.Unspecified,
    max: Dp = Dp.Unspecified,
): Unit = applySizeIn(node, env, Float.NaN, min.value, Float.NaN, max.value)

@PublishedApi
internal fun fuseSizeIn(
    node: LNode,
    env: UiEnv,
    minWidth: Dp = Dp.Unspecified,
    minHeight: Dp = Dp.Unspecified,
    maxWidth: Dp = Dp.Unspecified,
    maxHeight: Dp = Dp.Unspecified,
): Unit = applySizeIn(node, env, minWidth.value, minHeight.value, maxWidth.value, maxHeight.value)

@PublishedApi
internal fun fuseDefaultMinSize(
    node: LNode,
    env: UiEnv,
    minWidth: Dp = Dp.Unspecified,
    minHeight: Dp = Dp.Unspecified,
): Unit = applyDefaultMinSize(node, env, minWidth.value, minHeight.value)

@PublishedApi
internal fun fuseRequiredWidth(node: LNode, env: UiEnv, width: Dp): Unit =
    applyRequiredSize(node, env, width.value, Float.NaN)

@PublishedApi
internal fun fuseRequiredHeight(node: LNode, env: UiEnv, height: Dp): Unit =
    applyRequiredSize(node, env, Float.NaN, height.value)

@PublishedApi
internal fun fuseRequiredSize(node: LNode, env: UiEnv, size: Dp): Unit =
    applyRequiredSize(node, env, size.value, size.value)

@PublishedApi
internal fun fuseRequiredSizeWH(node: LNode, env: UiEnv, width: Dp, height: Dp): Unit =
    applyRequiredSize(node, env, width.value, height.value)

@PublishedApi
internal fun fuseWrapContentWidth(
    node: LNode,
    @Suppress("UNUSED_PARAMETER") env: UiEnv,
    align: Alignment.Horizontal = Alignment.CenterHorizontally,
    unbounded: Boolean = false,
): Unit =
    applyWrapContent(
        node,
        horizontal = true,
        vertical = false,
        horizontalBias = align.bias,
        verticalBias = 0f,
        unbounded = unbounded,
    )

@PublishedApi
internal fun fuseWrapContentHeight(
    node: LNode,
    @Suppress("UNUSED_PARAMETER") env: UiEnv,
    align: Alignment.Vertical = Alignment.CenterVertically,
    unbounded: Boolean = false,
): Unit =
    applyWrapContent(
        node,
        horizontal = false,
        vertical = true,
        horizontalBias = 0f,
        verticalBias = align.bias,
        unbounded = unbounded,
    )

@PublishedApi
internal fun fuseWrapContentSize(
    node: LNode,
    @Suppress("UNUSED_PARAMETER") env: UiEnv,
    align: Alignment = Alignment.Center,
    unbounded: Boolean = false,
): Unit =
    applyWrapContent(
        node,
        horizontal = true,
        vertical = true,
        horizontalBias = align.horizontalBias,
        verticalBias = align.verticalBias,
        unbounded = unbounded,
    )

// Layer properties (RFC §12).

/**
 * Mutable layer-phase properties configured inside [Modifier.graphicsLayer] (RFC §8.2 & §12,
 * NAVIGATION-MOTION.md §3).
 *
 * All properties reset to their identity defaults before each evaluation of the block. Updating any
 * of them runs purely in the hardware layer phase with zero layout passes and zero subtree
 * re-recording.
 */
public class LayerScope internal constructor() {
    /** Opacity, 0 to 1. */
    public var alpha: Float = 1f

    /** Horizontal scale about the transform origin. */
    public var scaleX: Float = 1f

    /** Vertical scale about the transform origin. */
    public var scaleY: Float = 1f

    /** Both scales at once. */
    public var scale: Float
        get() = scaleX
        set(value) {
            scaleX = value
            scaleY = value
        }

    /** Horizontal offset in px (the node keeps its place in layout). */
    public var translationX: Float = 0f

    /** Vertical offset in px. */
    public var translationY: Float = 0f

    /** 2D Z-axis rotation in degrees, clockwise about the transform origin. */
    public var rotation: Float = 0f

    /** 3D X-axis rotation in degrees about the transform origin (vertical tilt / flip). */
    public var rotationX: Float = 0f

    /** 3D Y-axis rotation in degrees about the transform origin (horizontal cube / flip). */
    public var rotationY: Float = 0f

    /**
     * Density-normalized perspective camera distance for 3D rotations ([rotationX], [rotationY]).
     * Defaults to [DEFAULT_CAMERA_DISTANCE] (`8f`, matching Android's 1280 dp hardware default).
     */
    public var cameraDistance: Float = DEFAULT_CAMERA_DISTANCE

    /**
     * Normalized horizontal pivot (`0f` = left, `0.5f` = center, `1f` = right) for scale and
     * rotation.
     */
    public var transformOriginX: Float = 0.5f

    /**
     * Normalized vertical pivot (`0f` = top, `0.5f` = center, `1f` = bottom) for scale and
     * rotation.
     */
    public var transformOriginY: Float = 0.5f

    /** Top-start corner clip radius in pixels (resolved for RTL). */
    public var cornerTopStart: Float = 0f

    /** Top-end corner clip radius in pixels (resolved for RTL). */
    public var cornerTopEnd: Float = 0f

    /** Bottom-end corner clip radius in pixels (resolved for RTL). */
    public var cornerBottomEnd: Float = 0f

    /** Bottom-start corner clip radius in pixels (resolved for RTL). */
    public var cornerBottomStart: Float = 0f

    /** Uniform corner clip radius in pixels across all four corners. */
    public var cornerRadius: Float
        get() = cornerTopStart
        set(value) {
            cornerTopStart = value
            cornerTopEnd = value
            cornerBottomEnd = value
            cornerBottomStart = value
        }

    /** Copies all four corner radii in pixels from [corners]. */
    public fun setCornerRadii(corners: crow.runtime.DisplayCorners) {
        cornerTopStart = corners.topStart
        cornerTopEnd = corners.topEnd
        cornerBottomEnd = corners.bottomEnd
        cornerBottomStart = corners.bottomStart
    }

    /**
     * Opaque-preserving dim overlay alpha (`0f..1f`) drawn over this layer without lowering the
     * layer's own [alpha] (so covered screens darken cleanly instead of bleeding through).
     */
    public var scrimAlpha: Float = 0f

    /** ARGB tint color used when [scrimAlpha] is greater than zero (default opaque black). */
    public var scrimColor: Int = DEFAULT_SCRIM_COLOR

    /**
     * Dynamic layer-phase elevation shadow in pixels (added on top of any static node elevation).
     */
    public var shadowElevation: Float = 0f

    /**
     * Soft leading-edge drop shadow alpha (`0f..1f`) cast outside this layer's leading edge (left
     * in LTR, right in RTL), used by parallax slide-over navigation transitions.
     */
    public var edgeShadowAlpha: Float = 0f

    /** Sibling draw-order override (`0f` = normal tree order; higher values draw on top). */
    public var zIndex: Float = 0f

    /**
     * Whether the layer draws straight into its parent ([CompositingStrategy.Auto]) or first into
     * its own offscreen buffer ([CompositingStrategy.Offscreen]), as Compose's `graphicsLayer`.
     */
    public var compositingStrategy: CompositingStrategy = CompositingStrategy.Auto

    /** Constants for [LayerScope]. */
    public companion object {
        /** Default density-normalized camera distance (`8f`). */
        public const val DEFAULT_CAMERA_DISTANCE: Float = 8f

        /** Default scrim overlay color (`0xFF000000`, opaque black). */
        public const val DEFAULT_SCRIM_COLOR: Int = 0xFF000000.toInt()
    }
}

internal class GraphicsLayerModifier(outer: Modifier, private val block: LayerScope.() -> Unit) :
    Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        // The block runs in one binding that tracks what it reads: an animation it reads re-runs
        // it once per frame, and the result goes to the layer (no re-record, no re-measure). The
        // tracked part only computes (it may run against a held transition's view and be thrown
        // away), so the scratch scope is reset each run and the result is copied out as a value;
        // the apply skips frames whose values didn't change.
        val scope = LayerScope()
        crow.signals.renderEffect({
            scope.alpha = 1f
            scope.scaleX = 1f
            scope.scaleY = 1f
            scope.translationX = 0f
            scope.translationY = 0f
            scope.rotation = 0f
            scope.rotationX = 0f
            scope.rotationY = 0f
            scope.cameraDistance = LayerScope.DEFAULT_CAMERA_DISTANCE
            scope.transformOriginX = 0.5f
            scope.transformOriginY = 0.5f
            scope.cornerTopStart = 0f
            scope.cornerTopEnd = 0f
            scope.cornerBottomEnd = 0f
            scope.cornerBottomStart = 0f
            scope.scrimAlpha = 0f
            scope.scrimColor = LayerScope.DEFAULT_SCRIM_COLOR
            scope.shadowElevation = 0f
            scope.edgeShadowAlpha = 0f
            scope.zIndex = 0f
            scope.compositingStrategy = CompositingStrategy.Auto
            scope.block()
            LayerValues(
                alpha = scope.alpha,
                tx = scope.translationX,
                ty = scope.translationY,
                sx = scope.scaleX,
                sy = scope.scaleY,
                rotation = scope.rotation,
                pivotX = scope.transformOriginX,
                pivotY = scope.transformOriginY,
                rotationX = scope.rotationX,
                rotationY = scope.rotationY,
                cameraDistance = scope.cameraDistance,
                cornerTS = scope.cornerTopStart,
                cornerTE = scope.cornerTopEnd,
                cornerBE = scope.cornerBottomEnd,
                cornerBS = scope.cornerBottomStart,
                scrimAlpha = scope.scrimAlpha,
                scrimColor = scope.scrimColor,
                shadowElevation = scope.shadowElevation,
                edgeShadowAlpha = scope.edgeShadowAlpha,
                zIndex = scope.zIndex,
                compositingStrategy = scope.compositingStrategy,
            )
        }) { v, prev ->
            if (v != prev) {
                node.setLayerProperties(
                    alpha = v.alpha,
                    translationX = v.tx,
                    translationY = v.ty,
                    scaleX = v.sx,
                    scaleY = v.sy,
                    rotation = v.rotation,
                    transformOriginX = v.pivotX,
                    transformOriginY = v.pivotY,
                    rotationX = v.rotationX,
                    rotationY = v.rotationY,
                    cameraDistance = v.cameraDistance,
                    cornerTopStart = v.cornerTS,
                    cornerTopEnd = v.cornerTE,
                    cornerBottomEnd = v.cornerBE,
                    cornerBottomStart = v.cornerBS,
                    scrimAlpha = v.scrimAlpha,
                    scrimColor = v.scrimColor,
                    shadowElevation = v.shadowElevation,
                    edgeShadowAlpha = v.edgeShadowAlpha,
                    zIndex = v.zIndex,
                    compositingStrategy = v.compositingStrategy,
                )
            }
        }
    }
}

/** One evaluation of a [Modifier.graphicsLayer] block (value equality skips unchanged frames). */
private data class LayerValues(
    val alpha: Float,
    val tx: Float,
    val ty: Float,
    val sx: Float,
    val sy: Float,
    val rotation: Float,
    val pivotX: Float,
    val pivotY: Float,
    val rotationX: Float,
    val rotationY: Float,
    val cameraDistance: Float,
    val cornerTS: Float,
    val cornerTE: Float,
    val cornerBE: Float,
    val cornerBS: Float,
    val scrimAlpha: Float,
    val scrimColor: Int,
    val shadowElevation: Float,
    val edgeShadowAlpha: Float,
    val zIndex: Float,
    val compositingStrategy: CompositingStrategy,
)

/**
 * How a [Modifier.graphicsLayer] layer reaches the screen.
 *
 * [Offscreen] draws the layer into its own buffer, then composites that buffer. The renderer keeps
 * the buffer while the layer's content is unchanged, so content that moves (a list scrolling under
 * a streaming reply) is redrawn as one image instead of re-running all of its drawing every frame.
 * It costs GPU memory for the buffer (width × height × 4 bytes) and one extra pass when the content
 * changes: use it for large, mostly static content that moves often, and switch it back to [Auto]
 * once that stops. The buffer is the node's size, so drawing outside the node's bounds is cut off
 * while it is [Offscreen].
 */
public enum class CompositingStrategy {
    /** Draws the layer directly into its parent's drawing; no extra buffer. */
    Auto,

    /** Draws the layer into its own cached offscreen buffer, then composites it. */
    Offscreen,
}

/**
 * Draws the node through its own layer with the opacity, scale, translation and rotation [block]
 * sets, as Compose's `graphicsLayer { }`. The renderer applies them when it draws: changing them,
 * even every frame from an animation, re-records and re-measures nothing. [block] is tracked:
 * ```
 * val fade by animateFloat { if (shown) 1f else 0f }
 * Box(Modifier.graphicsLayer { alpha = fade; scale = 0.9f + 0.1f * fade }) { … }
 * ```
 *
 * Layout and hit-testing ignore these properties (the node keeps its place).
 */
public fun Modifier.graphicsLayer(block: LayerScope.() -> Unit): Modifier =
    GraphicsLayerModifier(this, block)

// Shared elements (RFC §12).

/** Metadata attached to a node by [Modifier.sharedContainer]. */
internal class SharedContainerMeta(
    /**
     * Explicit corner radius in px, or [Float.NaN] to infer from the node's own clip/background
     * shape.
     */
    val cornerRadiusPx: Float,
    /**
     * Surface stage index anchored in the node's layout chain (`-1` when using flat margin bounds).
     */
    val stage: Int,
)

internal class SharedElementModifier(outer: Modifier, private val key: Any) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val list = env.sharedElements.getOrPut(key) { ArrayList(2) }
        list += node
        crow.signals.onCleanup {
            list.remove(node)
            if (list.isEmpty()) env.sharedElements.remove(key)
        }
    }
}

internal class SharedContainerModifier(
    outer: Modifier,
    private val key: Any,
    private val cornerRadius: Dp,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val stage = node.anchorSurface()
        val radiusPx =
            if (cornerRadius.value.isNaN()) {
                Float.NaN
            } else {
                env.px(cornerRadius).toFloat().coerceAtLeast(0f)
            }
        val list = env.sharedElements.getOrPut(key) { ArrayList(2) }
        list += node
        env.sharedContainers[node] = SharedContainerMeta(radiusPx, stage)
        crow.signals.onCleanup {
            env.sharedContainers.remove(node)
            list.remove(node)
            if (list.isEmpty()) env.sharedElements.remove(key)
        }
    }
}

/**
 * Marks this node as the same element as nodes with the same [key] on other screens: when the
 * router moves between two screens that both show it, it flies from its place on the screen being
 * left to its place on the screen arriving, scaling uniformly inside a morphing rounded clip on the
 * screen transition's spring (a grid card's artwork becoming the details screen's header). Back in
 * the middle of the flight turns it around from where it is.
 *
 * Keys must be unique on a screen (`"artwork-${pokemon.id}"`), except for copies kept out of sight
 * (a pager's neighbour pages): of several on one screen, the one showing most of itself flies. The
 * flight draws the arriving node's content, so the two should look alike (the same image, at two
 * sizes). Under a `spatialTransition(sharedFollowsDrag = true)` a dismiss drag carries the element
 * with the finger.
 */
public fun Modifier.sharedElement(key: Any): Modifier = SharedElementModifier(this, key)

internal class SplashTargetModifier(outer: Modifier) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        env.splashTargets += node
        crow.signals.onCleanup {
            env.splashTargets.remove(node)
        }
    }
}

/**
 * Marks this node as the landing target for Crow's splash screen shared-element exit (`SPLASH.md`
 * §3).
 *
 * When the launch splash exits with a static icon and this node is mounted with a non-zero visible
 * size, the splash icon flies from its visible circle (the icon canvas inset by a sixth on each
 * side) into this node's visual bounds and corner shape with a true crossfade while the splash
 * background dissolves. When no target is mounted or the target has zero size, Crow falls back to
 * the default spring exit.
 */
public fun Modifier.splashTarget(): Modifier = SplashTargetModifier(this)

/**
 * Marks this node as a container that can morph into a destination screen (and collapse back) under
 * [ContainerTransformNavTransition] — for example, a feed card, list row, or FAB.
 *
 * Registers the node in the shared-element registry under [key] (working with both
 * [ContainerTransformNavTransition]'s explicit `sharedKey` and automatic cross-screen key matching)
 * and anchors its visual surface stage so outer margins/padding before the card surface are
 * excluded from the morphing container rect.
 *
 * @param key Unique-per-screen identifier matching the source container with its destination
 *   screen.
 * @param cornerRadius Visual corner radius of this container in dp. Defaults to [Dp.Unspecified],
 *   which reads the node's own clip or background corner radii at draw time (falling back to
 *   `0.dp`).
 */
public fun Modifier.sharedContainer(key: Any, cornerRadius: Dp = Dp.Unspecified): Modifier =
    SharedContainerModifier(this, key, cornerRadius)

// Clip, border, onSizeChanged.

internal class ClipModifier(outer: Modifier, private val shape: Shape) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) = applyClip(node, env, shape)
}

internal class BorderModifier(
    outer: Modifier,
    private val width: Float,
    private val color: Int,
    private val colorProp: IntProp?,
    private val shape: Shape,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        applyBorder(node, env, width, color, colorProp, shape)
    }
}

internal class OnSizeChangedModifier(
    outer: Modifier,
    private val onSizeChanged: (width: Int, height: Int) -> Unit,
    private val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) =
        applyOnSizeChangedWithOwner(node, onSizeChanged, owner ?: crow.signals.currentOwner())
}

internal class OnPlacedModifier(
    outer: Modifier,
    private val onPlaced: (x: Int, y: Int, width: Int, height: Int) -> Unit,
    private val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) =
        applyOnPlacedWithOwner(node, onPlaced, owner ?: crow.signals.currentOwner())
}

internal class OnGloballyPositionedModifier(
    outer: Modifier,
    private val onGloballyPositioned: (rootX: Int, rootY: Int, width: Int, height: Int) -> Unit,
    private val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) =
        applyOnGloballyPositionedWithOwner(
            node,
            onGloballyPositioned,
            owner ?: crow.signals.currentOwner(),
        )
}

@PublishedApi
internal fun applyClip(node: LNode, env: UiEnv, shape: Shape) {
    val stage = node.anchorSurface()
    when (shape) {
        Shape.Rectangle -> node.setClip(LNode.SHAPE_RECT)
        Shape.Circle -> node.setClip(LNode.SHAPE_CIRCLE)
        is Shape.Rounded ->
            node.setClipRadii(
                env.px(shape.topStart).toFloat(),
                env.px(shape.topEnd).toFloat(),
                env.px(shape.bottomEnd).toFloat(),
                env.px(shape.bottomStart).toFloat(),
                shape.continuous,
            )
    }
    node.setClipStage(stage)
}

/** Replaces the stroke of a border [applyBorder] made: `target` is what it returned. */
internal fun writeBorder(
    target: IntBindable,
    node: LNode,
    env: UiEnv,
    width: Float,
    color: Int,
    shape: Shape,
) {
    if (target is StackedPaint)
        target.setStroke(
            env.px(width).toFloat(),
            color,
            shapeKind(shape),
            shapeRadii(env, shape),
        )
    else writeBorder(node, env, width, color, shape)
}

/** Sets a node's border stroke: `width` dp of `color` following `shape`. */
@PublishedApi
internal fun writeBorder(node: LNode, env: UiEnv, width: Float, color: Int, shape: Shape) {
    val widthPx = env.px(width).toFloat()
    when (shape) {
        Shape.Rectangle -> node.setBorder(widthPx, color, LNode.SHAPE_RECT)
        Shape.Circle -> node.setBorder(widthPx, color, LNode.SHAPE_CIRCLE)
        is Shape.Rounded ->
            node.setBorderRadii(
                widthPx,
                color,
                env.px(shape.topStart).toFloat(),
                env.px(shape.topEnd).toFloat(),
                env.px(shape.bottomEnd).toFloat(),
                env.px(shape.bottomStart).toFloat(),
                shape.continuous,
            )
    }
}

/**
 * Strokes a border and returns what its color is bound to: [node], or for a second border the paint
 * stacked inside the first (see [applyBackground]).
 */
internal fun applyBorder(
    node: LNode,
    env: UiEnv,
    width: Float,
    color: Int,
    colorProp: IntProp?,
    shape: Shape,
): IntBindable {
    val stage = node.anchorSurface()
    if (node.borderWidth > 0f) {
        val widthPx = env.px(width).toFloat()
        val paint = node.stackBorder(stage, widthPx, shapeKind(shape), shapeRadii(env, shape))
        paint.color = if (colorProp == null) color else untrackOr(0) { colorProp.get() }
        if (colorProp != null) bindInt(colorProp, paint, LNode.SLOT_BORDER)
        return paint
    }
    // Set the initial color directly on the node before attaching the binding so the first run is a
    // no-op
    // and does not count toward adaptive layer promotion.
    val initialColor = if (colorProp == null) color else untrackOr(0) { colorProp.get() }
    writeBorder(node, env, width, initialColor, shape)
    node.setBorderStage(stage)
    if (colorProp != null) {
        bindInt(colorProp, node, LNode.SLOT_BORDER)
    }
    return node
}

@PublishedApi
internal fun applyOnSizeChanged(
    node: LNode,
    onSizeChanged: (width: Int, height: Int) -> Unit,
): Unit = applyOnSizeChangedWithOwner(node, onSizeChanged, crow.signals.currentOwner())

internal fun applyOnSizeChangedWithOwner(
    node: LNode,
    onSizeChanged: (width: Int, height: Int) -> Unit,
    owner: crow.signals.Owner?,
) {
    val stage = node.anchorSurface()
    node.addOnSizeChanged(onSizeChanged, owner)
    node.setSizeChangedStage(stage)
}

@PublishedApi
internal fun applyOnPlaced(
    node: LNode,
    onPlaced: (x: Int, y: Int, width: Int, height: Int) -> Unit,
): Unit = applyOnPlacedWithOwner(node, onPlaced, crow.signals.currentOwner())

internal fun applyOnPlacedWithOwner(
    node: LNode,
    onPlaced: (x: Int, y: Int, width: Int, height: Int) -> Unit,
    owner: crow.signals.Owner?,
) {
    val stage = node.anchorSurface()
    node.addOnPlaced(onPlaced, owner)
    node.setPlacedStage(stage)
}

@PublishedApi
internal fun applyOnGloballyPositioned(
    node: LNode,
    onGloballyPositioned: (rootX: Int, rootY: Int, width: Int, height: Int) -> Unit,
): Unit =
    applyOnGloballyPositionedWithOwner(node, onGloballyPositioned, crow.signals.currentOwner())

internal fun applyOnGloballyPositionedWithOwner(
    node: LNode,
    onGloballyPositioned: (rootX: Int, rootY: Int, width: Int, height: Int) -> Unit,
    owner: crow.signals.Owner?,
) {
    val stage = node.anchorSurface()
    node.addOnGloballyPositioned(onGloballyPositioned, owner)
    node.setGlobalPosStage(stage)
}

/**
 * Clips this node's content and children to [shape] in the draw phase, at this modifier's place in
 * the chain order (as in Compose: a [background] before [clip] is not clipped; one after it is).
 */
@IntrinsicModifier("fuseClip")
public fun Modifier.clip(shape: Shape): Modifier = ClipModifier(this, shape)

/**
 * Draws a border stroke of [width] and [color] in [shape] inside the node's box, over the
 * background. [color] is live: it can change after mount (draw phase only).
 */
@Props
@IntrinsicModifier("fuseBorder")
public fun Modifier.border(
    @Once width: Dp,
    color: Int,
    @Once shape: Shape = RectangleShape,
): Modifier = BorderModifier(this, width.value, color, liveIntProp(color), shape)

/**
 * Calls [onSizeChanged] on the UI thread with the node's new size in px after a measure that
 * changed it (dispatched after placement, never during measure itself).
 */
@IntrinsicModifier("fuseOnSizeChanged")
public fun Modifier.onSizeChanged(onSizeChanged: (width: Int, height: Int) -> Unit): Modifier =
    OnSizeChangedModifier(this, onSizeChanged)

/**
 * Calls [onPlaced] on the UI thread with the node's position in its parent and size in px after
 * placement whenever any of them changes (dispatched after the frame's layout, never during measure
 * or placement).
 */
@IntrinsicModifier("fuseOnPlaced")
public fun Modifier.onPlaced(
    onPlaced: (x: Int, y: Int, width: Int, height: Int) -> Unit
): Modifier = OnPlacedModifier(this, onPlaced)

/**
 * Calls [onGloballyPositioned] on the UI thread with the node's position in the host (accounting
 * for ancestor scroll offsets) and size in px whenever any of them changes (dispatched after layout
 * or scroll, never during measure or placement; scrolling reports new global positions without
 * re-measuring).
 */
@IntrinsicModifier("fuseOnGloballyPositioned")
public fun Modifier.onGloballyPositioned(
    onGloballyPositioned: (rootX: Int, rootY: Int, width: Int, height: Int) -> Unit
): Modifier = OnGloballyPositionedModifier(this, onGloballyPositioned)

@PublishedApi
internal fun fuseClip(node: LNode, env: UiEnv, shape: Shape): Unit = applyClip(node, env, shape)

@Props
@PublishedApi
internal fun fuseBorder(
    @Once node: LNode,
    @Once env: UiEnv,
    @Once width: Dp,
    @BoundTo(LNode.SLOT_BORDER) color: Int,
    @Once shape: Shape = RectangleShape,
): IntBindable = applyBorder(node, env, width.value, color, liveIntProp(color), shape)

@PublishedApi
internal fun fuseOnSizeChanged(
    node: LNode,
    @Suppress("UNUSED_PARAMETER") env: UiEnv,
    onSizeChanged: (width: Int, height: Int) -> Unit,
): Unit = applyOnSizeChanged(node, onSizeChanged)

@PublishedApi
internal fun fuseOnPlaced(
    node: LNode,
    @Suppress("UNUSED_PARAMETER") env: UiEnv,
    onPlaced: (x: Int, y: Int, width: Int, height: Int) -> Unit,
): Unit = applyOnPlaced(node, onPlaced)

@PublishedApi
internal fun fuseOnGloballyPositioned(
    node: LNode,
    @Suppress("UNUSED_PARAMETER") env: UiEnv,
    onGloballyPositioned: (rootX: Int, rootY: Int, width: Int, height: Int) -> Unit,
): Unit = applyOnGloballyPositioned(node, onGloballyPositioned)

// Child alignment overrides: Modifier.align(...) for Box, Row/FlowRow, Column/FlowColumn.

internal class AlignBoxModifier(outer: Modifier, private val code: Int) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.setChildAlignBox(code)
    }
}

internal class AlignVerticalModifier(outer: Modifier, private val code: Int) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.setChildAlignVertical(code)
    }
}

internal class AlignHorizontalModifier(outer: Modifier, private val code: Int) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.setChildAlignHorizontal(code)
    }
}

/**
 * Aligns this child inside its enclosing [Box], overriding the box's `contentAlignment`. Start and
 * End mirror automatically in RTL layouts.
 */
@IntrinsicModifier("fuseAlignBox")
public fun Modifier.align(alignment: Alignment): Modifier = AlignBoxModifier(this, alignment.code)

/**
 * Aligns this child vertically inside its enclosing [Row] or [FlowRow], overriding the container's
 * vertical alignment.
 */
@IntrinsicModifier("fuseAlignVertical")
public fun Modifier.align(alignment: Alignment.Vertical): Modifier =
    AlignVerticalModifier(this, alignment.code)

/**
 * Aligns this child horizontally inside its enclosing [Column] or [FlowColumn], overriding the
 * container's horizontal alignment. Start and End mirror automatically in RTL layouts.
 */
@IntrinsicModifier("fuseAlignHorizontal")
public fun Modifier.align(alignment: Alignment.Horizontal): Modifier =
    AlignHorizontalModifier(this, alignment.code)

@PublishedApi
internal fun fuseAlignBox(
    node: LNode,
    @Suppress("UNUSED_PARAMETER") env: UiEnv,
    alignment: Alignment,
): Unit = node.setChildAlignBox(alignment.code)

@PublishedApi
internal fun fuseAlignVertical(
    node: LNode,
    @Suppress("UNUSED_PARAMETER") env: UiEnv,
    alignment: Alignment.Vertical,
): Unit = node.setChildAlignVertical(alignment.code)

@PublishedApi
internal fun fuseAlignHorizontal(
    node: LNode,
    @Suppress("UNUSED_PARAMETER") env: UiEnv,
    alignment: Alignment.Horizontal,
): Unit = node.setChildAlignHorizontal(alignment.code)

// Aspect ratio.

internal class AspectRatioModifier(
    outer: Modifier,
    private val ratio: Float,
    private val matchHeightConstraintsFirst: Boolean,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.addAspectRatio(ratio, matchHeightConstraintsFirst)
    }
}

/**
 * Sizes this node to match the given width-to-height [ratio] (`width / height`, must be `> 0`),
 * matching Compose's `Modifier.aspectRatio`.
 *
 * By default ([matchHeightConstraintsFirst] = `false`), tries incoming width constraints before
 * height constraints (ideal for `fillMaxWidth().aspectRatio(2f / 3f)` posters inside a column). Set
 * [matchHeightConstraintsFirst] to `true` when height is the primary constraint (for example
 * `height(120.dp).aspectRatio(16f / 9f, matchHeightConstraintsFirst = true)`).
 */
@IntrinsicModifier("fuseAspectRatio")
public fun Modifier.aspectRatio(
    ratio: Float,
    matchHeightConstraintsFirst: Boolean = false,
): Modifier {
    require(ratio > 0f && ratio.isFinite()) { "aspectRatio $ratio must be > 0 and finite" }
    return AspectRatioModifier(this, ratio, matchHeightConstraintsFirst)
}

@PublishedApi
internal fun fuseAspectRatio(
    node: LNode,
    @Suppress("UNUSED_PARAMETER") env: UiEnv,
    ratio: Float,
    matchHeightConstraintsFirst: Boolean = false,
) {
    require(ratio > 0f && ratio.isFinite()) { "aspectRatio $ratio must be > 0 and finite" }
    node.addAspectRatio(ratio, matchHeightConstraintsFirst)
}

// Intrinsic sizing: Modifier.width(IntrinsicSize) and Modifier.height(IntrinsicSize).

internal class IntrinsicSizeModifier(
    outer: Modifier,
    private val horizontal: Boolean,
    private val max: Boolean,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        if (horizontal) node.addIntrinsicWidth(max) else node.addIntrinsicHeight(max)
    }
}

/**
 * Sets this node's width to the minimum or maximum intrinsic width of its content (clamped to the
 * incoming constraints), then measures its content at that exact width (Compose's
 * `Modifier.width(IntrinsicSize)`). Use `Modifier.width(IntrinsicSize.Max)` on a wrapping column
 * (such as a dropdown menu) so `fillMaxWidth()` children share the width of the widest item.
 */
@IntrinsicModifier("fuseIntrinsicWidth")
public fun Modifier.width(intrinsicSize: IntrinsicSize): Modifier =
    IntrinsicSizeModifier(this, horizontal = true, max = intrinsicSize == IntrinsicSize.Max)

/**
 * Sets this node's height to the minimum or maximum intrinsic height of its content (clamped to the
 * incoming constraints), then measures its content at that exact height (RFC §8.3). Use
 * `Modifier.height(IntrinsicSize.Min)` on a [Row] so full-height dividers or backgrounds match the
 * tallest child.
 */
@IntrinsicModifier("fuseIntrinsicHeight")
public fun Modifier.height(intrinsicSize: IntrinsicSize): Modifier =
    IntrinsicSizeModifier(this, horizontal = false, max = intrinsicSize == IntrinsicSize.Max)

@PublishedApi
internal fun fuseIntrinsicWidth(
    node: LNode,
    env: UiEnv,
    intrinsicSize: IntrinsicSize,
): Unit = node.addIntrinsicWidth(intrinsicSize == IntrinsicSize.Max)

@PublishedApi
internal fun fuseIntrinsicHeight(
    node: LNode,
    env: UiEnv,
    intrinsicSize: IntrinsicSize,
): Unit = node.addIntrinsicHeight(intrinsicSize == IntrinsicSize.Max)

// Touch-target expansion without layout inflation: Modifier.minimumTouchTarget.

internal class MinimumTouchTargetModifier(
    outer: Modifier,
    private val size: Dp,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val px = env.px(size)
        if (px > 0) node.setMinTouchTarget(px)
    }
}

/**
 * Expands this node's pointer hit area and accessibility bounds to at least [size] × [size],
 * centered on the node's real bounds, without changing layout or drawing (Android's 48 dp
 * accessibility touch-target guideline).
 *
 * Apply to interactive controls whose visual geometry is smaller than 48 dp (such as checkboxes,
 * switches, chips, segmented buttons, sliders, and compact icon buttons) so they remain easy to tap
 * without distorting visual spacing. When two expanded touch targets overlap, the pointer goes to
 * the node whose real bounds are nearest.
 */
public fun Modifier.minimumTouchTarget(size: Dp = 48.dp): Modifier {
    require(size.value >= 0f && size.value.isFinite()) {
        "minimumTouchTarget size must be finite and >= 0: $size"
    }
    return MinimumTouchTargetModifier(this, size)
}
