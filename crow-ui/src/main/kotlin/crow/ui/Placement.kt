package crow.ui

import crow.ui.node.LNode
import kotlin.math.roundToInt

internal class OffsetModifier(outer: Modifier, private val block: () -> Offset) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        // Tracked like graphicsLayer's block: what it reads re-runs it, and only the node's
        // RenderNode translation changes. Rounded to whole pixels so text stays crisp and hit
        // testing matches what is drawn exactly.
        crow.signals.renderEffect({ block().packed }) { packed, prev ->
            if (packed != prev) {
                val o = Offset(packed)
                node.setPlacementOffset(o.x.roundToInt(), o.y.roundToInt())
            }
        }
    }
}

/**
 * Translates the node by the [Offset] (in pixels, rounded to whole pixels) returned by [block]
 * relative to its layout position (RFC §8.2).
 *
 * Unlike [Modifier.graphicsLayer] translation, hit testing and accessibility bounds follow the
 * visual offset, so a moved interactive node still receives touches where it is drawn. [block] is
 * tracked in a render effect scoped to the owning node's owner and writes only the layer/placement
 * offset: following a scroll or animation triggers no re-measure and no display-list re-record.
 *
 * ```kotlin
 * Box(Modifier.offset { Offset(0f, -bar.offset) }) { … } // slides up as a bar collapses
 * ```
 */
public fun Modifier.offset(block: () -> Offset): Modifier = OffsetModifier(this, block)

/**
 * Mutable inset distances (in pixels) configured inside [Modifier.clipInsets].
 *
 * All four sides reset to `0f` before each evaluation of the [Modifier.clipInsets] block and are
 * rounded to non-negative whole pixels clamped to `[0, 65535]`.
 */
public class ClipInsetsScope internal constructor() {
    /** Pixels clipped from the left edge. */
    public var left: Float = 0f

    /** Pixels clipped from the top edge. */
    public var top: Float = 0f

    /** Pixels clipped from the right edge. */
    public var right: Float = 0f

    /** Pixels clipped from the bottom edge. */
    public var bottom: Float = 0f

    /**
     * Radius (px) of the clipped area's corners, clamped to half its shorter side: a panel revealed
     * from a round button. It takes the place of the corners of the same node's
     * [Modifier.graphicsLayer]; hit testing keeps to the rectangle.
     */
    public var cornerRadius: Float = 0f

    private var lastLeft = 0f
    private var lastTop = 0f
    private var lastRight = 0f
    private var lastBottom = 0f
    private var lastRadius = 0f
    private var version = 0

    /** Runs [block] from no clip; returns a number that differs whenever the result does. */
    internal fun evaluate(block: ClipInsetsScope.() -> Unit): Int {
        left = 0f
        top = 0f
        right = 0f
        bottom = 0f
        cornerRadius = 0f
        block()
        left = side(left)
        top = side(top)
        right = side(right)
        bottom = side(bottom)
        cornerRadius = if (cornerRadius > 0f) cornerRadius else 0f // NaN too
        if (
            left != lastLeft ||
                top != lastTop ||
                right != lastRight ||
                bottom != lastBottom ||
                cornerRadius != lastRadius
        ) {
            lastLeft = left
            lastTop = top
            lastRight = right
            lastBottom = bottom
            lastRadius = cornerRadius
            version = (version + 1) and 0x7F // small, so boxing it allocates nothing
        }
        return version
    }

    /** A whole, non-negative number of pixels. */
    private fun side(v: Float): Float = if (v > 0f) v.roundToInt().coerceAtMost(0xFFFF).toFloat() else 0f
}

internal class ClipInsetsModifier(outer: Modifier, private val block: ClipInsetsScope.() -> Unit) :
    Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val scope = ClipInsetsScope()
        crow.signals.renderEffect({ scope.evaluate(block) }) { version, prev ->
            if (version != prev)
                node.setLayerClip(
                    scope.left.roundToInt(),
                    scope.top.roundToInt(),
                    scope.right.roundToInt(),
                    scope.bottom.roundToInt(),
                    scope.cornerRadius,
                )
        }
    }
}

/**
 * Clips the node's drawing and hit testing to its bounds inset by the pixel distances set in
 * [block] (for example, a collapsing bar cropped to its visible height or a swipe reveal; RFC
 * §8.2).
 *
 * [block] is tracked in a render effect scoped to the node's owner and updates only a layer-phase
 * `RenderNode` clip property: no re-measure and no display-list re-record occur when insets change.
 *
 * ```kotlin
 * Column(Modifier.clipInsets { bottom = bar.offset }) { … }
 * ```
 */
public fun Modifier.clipInsets(block: ClipInsetsScope.() -> Unit): Modifier =
    ClipInsetsModifier(this, block)
