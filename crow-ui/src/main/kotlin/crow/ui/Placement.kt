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
}

internal class ClipInsetsModifier(outer: Modifier, private val block: ClipInsetsScope.() -> Unit) :
    Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val scope = ClipInsetsScope()
        crow.signals.renderEffect({
            scope.left = 0f
            scope.top = 0f
            scope.right = 0f
            scope.bottom = 0f
            scope.block()
            packInsets(
                scope.left.roundToInt(),
                scope.top.roundToInt(),
                scope.right.roundToInt(),
                scope.bottom.roundToInt(),
            )
        }) { packed, prev ->
            if (packed != prev)
                node.setLayerClip(
                    insetAt(packed, 0),
                    insetAt(packed, 1),
                    insetAt(packed, 2),
                    insetAt(packed, 3),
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

// Four non-negative sides in one Long (16 bits each, clamped), so the effect compares one value.
private fun packInsets(left: Int, top: Int, right: Int, bottom: Int): Long =
    clampSide(left) or
        (clampSide(top) shl 16) or
        (clampSide(right) shl 32) or
        (clampSide(bottom) shl 48)

private fun clampSide(v: Int): Long = v.coerceIn(0, 0xFFFF).toLong()

private fun insetAt(packed: Long, index: Int): Int = ((packed ushr (16 * index)) and 0xFFFF).toInt()
