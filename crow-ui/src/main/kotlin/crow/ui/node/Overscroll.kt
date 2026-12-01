package crow.ui.node

import android.annotation.TargetApi
import android.content.Context
import android.graphics.Canvas
import android.graphics.RenderNode
import android.os.Build
import android.widget.EdgeEffect
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Platform [EdgeEffect] pair (start and end) for a single scroll container, isolating Android's
 * overscroll calls behind one seam.
 *
 * On API 31+ with hardware acceleration, content is recorded into a dedicated [RenderNode] while
 * overscroll is active so [EdgeEffect.draw] stretches only this container's viewport and never
 * leaks onto the enclosing host recording. Below API 31 (or on software canvases), [EdgeEffect]
 * draws its glow arc over the clipped children.
 */
internal class OverscrollEffect(context: Context) {
    internal val startEdge: EdgeEffect = EdgeEffect(context)
    internal val endEdge: EdgeEffect = EdgeEffect(context)

    /** True while either edge is stretched, glowing, or animating back to rest. */
    val isActive: Boolean
        get() = !startEdge.isFinished || !endEdge.isFinished

    /** True while either edge holds a non-zero stretch distance (API 31+). */
    val isStretched: Boolean
        get() =
            Build.VERSION.SDK_INT >= 31 &&
                (edgeDistance(startEdge) != 0f || edgeDistance(endEdge) != 0f)

    /** Stops an in-progress spring-back at its current distance so a touch catches it (API 31+). */
    fun catchStretch(crossFraction: Float, horizontal: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        var caught = false
        if (edgeDistance(startEdge) != 0f) {
            pullDistance(startEdge, 0f, startDisplacement(crossFraction, horizontal))
            caught = true
        }
        if (edgeDistance(endEdge) != 0f) {
            pullDistance(endEdge, 0f, endDisplacement(crossFraction, horizontal))
            caught = true
        }
        return caught
    }

    /**
     * Unwinds an active stretch opposing [deltaPx] before scrolling (API 31+). Returns the portion
     * of [deltaPx] consumed (same sign as [deltaPx], clamped to avoid float-rounding sign flips).
     */
    fun consumeDelta(
        deltaPx: Float,
        mainSize: Int,
        crossFraction: Float,
        horizontal: Boolean,
    ): Float {
        if (Build.VERSION.SDK_INT < 31 || mainSize <= 0 || deltaPx == 0f) return 0f
        if (deltaPx > 0f && edgeDistance(startEdge) > 0f) {
            val consumedFraction =
                pullDistance(
                    startEdge,
                    -deltaPx / mainSize,
                    startDisplacement(crossFraction, horizontal),
                )
            return (-consumedFraction * mainSize).coerceIn(0f, deltaPx)
        }
        if (deltaPx < 0f && edgeDistance(endEdge) > 0f) {
            val consumedFraction =
                pullDistance(
                    endEdge,
                    deltaPx / mainSize,
                    endDisplacement(crossFraction, horizontal),
                )
            return (consumedFraction * mainSize).coerceIn(deltaPx, 0f)
        }
        return 0f
    }

    /**
     * Pulls the start edge ([deltaPx] < 0) or end edge ([deltaPx] > 0) by `|deltaPx| / mainSize`.
     */
    fun pull(deltaPx: Float, width: Int, height: Int, crossFraction: Float, horizontal: Boolean) {
        val mainSize = if (horizontal) width else height
        if (width <= 0 || height <= 0 || deltaPx == 0f) return
        if (deltaPx < 0f) {
            setEdgeSize(startEdge, width, height, horizontal)
            val d = -deltaPx / mainSize
            val disp = startDisplacement(crossFraction, horizontal)
            if (Build.VERSION.SDK_INT >= 31) pullDistance(startEdge, d, disp)
            else startEdge.onPull(d, disp)
        } else {
            setEdgeSize(endEdge, width, height, horizontal)
            val d = deltaPx / mainSize
            val disp = endDisplacement(crossFraction, horizontal)
            if (Build.VERSION.SDK_INT >= 31) pullDistance(endEdge, d, disp)
            else endEdge.onPull(d, disp)
        }
    }

    /** Absorbs a fling hitting the start ([direction] < 0) or end ([direction] > 0) edge. */
    fun absorb(
        direction: Int,
        velocityPxPerSec: Float,
        width: Int,
        height: Int,
        horizontal: Boolean,
    ) {
        val v = abs(velocityPxPerSec).roundToInt()
        if (v <= 0 || width <= 0 || height <= 0) return
        if (direction < 0) {
            setEdgeSize(startEdge, width, height, horizontal)
            startEdge.onAbsorb(v)
        } else if (direction > 0) {
            setEdgeSize(endEdge, width, height, horizontal)
            endEdge.onAbsorb(v)
        }
    }

    private fun setEdgeSize(edge: EdgeEffect, width: Int, height: Int, horizontal: Boolean) {
        if (horizontal) edge.setSize(height, width) else edge.setSize(width, height)
    }

    /**
     * Releases any active edge so it springs back (or fades out). Returns true if any was active.
     */
    fun release(): Boolean {
        var released = false
        if (!startEdge.isFinished) {
            startEdge.onRelease()
            released = true
        }
        if (!endEdge.isFinished) {
            endEdge.onRelease()
            released = true
        }
        return released
    }

    /**
     * Records [drawChildren] into an isolated [RenderNode] sized to [width] × [height], applies the
     * active edge effect(s) to that recording, and draws it at ([boxLeft], [boxTop]). Returns true
     * if another animation frame is needed.
     */
    @TargetApi(31)
    inline fun drawStretched(
        canvas: Canvas,
        boxLeft: Float,
        boxTop: Float,
        width: Int,
        height: Int,
        horizontal: Boolean,
        drawChildren: (Canvas) -> Unit,
    ): Boolean {
        val layer = obtainStretchLayer(width, height)
        val rc = layer.beginRecording()
        val needsMore: Boolean
        try {
            drawChildren(rc)
            needsMore = drawEdges(rc, width, height, horizontal)
        } finally {
            layer.endRecording()
        }
        canvas.save()
        canvas.translate(boxLeft, boxTop)
        canvas.drawRenderNode(layer)
        canvas.restore()
        return needsMore
    }

    @TargetApi(31)
    internal fun obtainStretchLayer(width: Int, height: Int): RenderNode {
        // A new node every frame the effect is active: EdgeEffect.draw *merges* its stretch into
        // the node it draws on, and the call that resets it (RenderNode.clearStretch, which View
        // makes before each recording) isn't public. Reusing one node piled every frame's stretch
        // onto the last, so repeated pulls stretched content to twice its height and it recovered
        // slowly. One small node per frame, only during a pull or spring-back.
        val layer = RenderNode("crow-overscroll")
        layer.clipToBounds = true
        layer.setPosition(0, 0, width, height)
        return layer
    }

    /**
     * Draws active edge effects into [canvas] assuming `(0, 0)..(width, height)` is the container's
     * viewport. Returns true if another animation frame is needed.
     */
    internal fun drawEdges(canvas: Canvas, width: Int, height: Int, horizontal: Boolean): Boolean {
        var needsMore = false
        if (!startEdge.isFinished) {
            val saved = canvas.save()
            if (horizontal) {
                canvas.translate(0f, height.toFloat())
                canvas.rotate(270f)
                startEdge.setSize(height, width)
            } else {
                startEdge.setSize(width, height)
            }
            if (startEdge.draw(canvas)) needsMore = true
            canvas.restoreToCount(saved)
        }
        if (!endEdge.isFinished) {
            val saved = canvas.save()
            if (horizontal) {
                canvas.translate(width.toFloat(), 0f)
                canvas.rotate(90f)
                endEdge.setSize(height, width)
            } else {
                canvas.translate(width.toFloat(), height.toFloat())
                canvas.rotate(180f)
                endEdge.setSize(width, height)
            }
            if (endEdge.draw(canvas)) needsMore = true
            canvas.restoreToCount(saved)
        }
        return needsMore
    }

    private fun startDisplacement(crossFraction: Float, horizontal: Boolean): Float =
        if (horizontal) 1f - crossFraction else crossFraction

    private fun endDisplacement(crossFraction: Float, horizontal: Boolean): Float =
        if (horizontal) crossFraction else 1f - crossFraction

    @TargetApi(31) private fun edgeDistance(edge: EdgeEffect): Float = edge.distance

    @TargetApi(31)
    private fun pullDistance(edge: EdgeEffect, deltaDistance: Float, displacement: Float): Float =
        edge.onPullDistance(deltaDistance, displacement)
}
