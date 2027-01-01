package crow.ui

import android.graphics.Path
import crow.runtime.DisplayCorners
import crow.ui.node.CORNERS
import crow.ui.node.LNode
import crow.ui.node.PlatformCanvas
import crow.ui.node.addCorners
import crow.ui.node.fillSurfaceBoundsInRoot
import crow.ui.node.fillVisualCornerRadiiPx
import crow.ui.node.layerDx
import crow.ui.node.layerDy
import crow.ui.node.platformDrawSelf
import crow.ui.node.setSmoothness
import crow.ui.node.smoothness
import kotlin.math.max

/**
 * Shared zero-allocation overlay drawing primitives used by [ContainerTransformNavTransition],
 * [SlideNavTransition]'s flights, [LayerTransitionEngine]'s flights, and [SpatialNavTransition]'s
 * seekable flights (docs/proposal/CONTAINER-TRANSFORM.md §3).
 *
 * All content is scaled **uniformly** (`scaleX == scaleY`); aspect-ratio changes are expressed
 * solely through a morphing rounded-rectangle clip path.
 */
internal object SharedTransitionDraw {
    /**
     * The node to fly for one shared key on a screen, among [nodes] that [inScreen] accepts, or
     * `null`. A key is meant to be unique on a screen, but a screen can keep copies mounted out of
     * sight: a pager's neighbour pages sit off screen through layer translation, in the same layout
     * spot as the page shown. Of several matches, the one showing most of itself in the host wins,
     * so the flight starts or lands where the user is looking.
     */
    fun pickNode(nodes: List<LNode>, env: UiEnv, inScreen: (LNode) -> Boolean): LNode? {
        var best: LNode? = null
        var bestArea = -1f
        val pos = IntArray(2)
        for (node in nodes) {
            if (!inScreen(node)) continue
            val area = visibleArea(node, env, pos)
            if (area > bestArea) {
                best = node
                bestArea = area
            }
        }
        return best
    }

    /** How much of [node] (px²) lies inside the host, counting layer translation up the tree. */
    private fun visibleArea(node: LNode, env: UiEnv, pos: IntArray): Float {
        node.positionInRoot(pos)
        var dx = 0
        var dy = 0
        var n: LNode? = node
        while (n != null) {
            dx += n.layerDx
            dy += n.layerDy
            n = n.parent
        }
        val left = (pos[0] + dx).coerceAtLeast(0)
        val top = (pos[1] + dy).coerceAtLeast(0)
        val right = (pos[0] + dx + node.measuredWidth).coerceAtMost(env.widthPx)
        val bottom = (pos[1] + dy + node.measuredHeight).coerceAtMost(env.heightPx)
        return if (right > left && bottom > top) (right - left).toFloat() * (bottom - top) else 0f
    }

    /** Linearly interpolates `[x, y, w, h]` from [start] to [end] at [t] into [out]. */
    fun lerpRect(start: FloatArray, end: FloatArray, t: Float, out: FloatArray) {
        out[0] = start[0] + (end[0] - start[0]) * t
        out[1] = start[1] + (end[1] - start[1]) * t
        out[2] = (start[2] + (end[2] - start[2]) * t).coerceAtLeast(0f)
        out[3] = (start[3] + (end[3] - start[3]) * t).coerceAtLeast(0f)
    }

    /** Linearly interpolates 8-float corner radii (`Path.addRoundRect` order) into [out]. */
    fun lerpRadii8(start: FloatArray, end: FloatArray, t: Float, out: FloatArray) {
        val clamped = t.coerceIn(0f, 1f)
        for (i in 0 until 8) {
            out[i] = (start[i] + (end[i] - start[i]) * clamped).coerceAtLeast(0f)
        }
        // A square end has no curve of its own: the corners keep the other end's all the way.
        val from = if (start.isSquare()) end.smoothness else start.smoothness
        val to = if (end.isSquare()) start.smoothness else end.smoothness
        out.setSmoothness(from + (to - from) * clamped)
    }

    private fun FloatArray.isSquare(): Boolean {
        for (i in 0 until 8) if (this[i] > 0f) return false
        return true
    }

    /**
     * Maps logical [DisplayCorners] into physical 8-float radii (`[tlX, tlY, trX, trY, brX, brY,
     * blX, blY]`) honoring [isRtl]. Allocation-free.
     */
    fun fillDisplayCornerRadiiPx(corners: DisplayCorners, isRtl: Boolean, outRadii: FloatArray) {
        val tl = (if (isRtl) corners.topEnd else corners.topStart).coerceAtLeast(0f)
        val tr = (if (isRtl) corners.topStart else corners.topEnd).coerceAtLeast(0f)
        val br = (if (isRtl) corners.bottomStart else corners.bottomEnd).coerceAtLeast(0f)
        val bl = (if (isRtl) corners.bottomEnd else corners.bottomStart).coerceAtLeast(0f)
        outRadii[0] = tl
        outRadii[1] = tl
        outRadii[2] = tr
        outRadii[3] = tr
        outRadii[4] = br
        outRadii[5] = br
        outRadii[6] = bl
        outRadii[7] = bl
        outRadii.setSmoothness(0f) // a display's corners are arcs
    }

    /**
     * Clips [canvas] to `[rect[0], rect[1], rect[0] + rect[2], rect[1] + rect[3]]` with per-corner
     * [radii], reusing [path] without allocating. Uses `clipRect` when all radii are zero.
     */
    fun clipRoundedRect(canvas: PlatformCanvas, path: Path, rect: FloatArray, radii: FloatArray) {
        val l = rect[0]
        val t = rect[1]
        val r = l + rect[2]
        val b = t + rect[3]
        var hasRadius = false
        for (i in 0 until 8) {
            if (radii[i] > 0f) {
                hasRadius = true
                break
            }
        }
        if (!hasRadius) {
            canvas.clipRect(l, t, r, b)
        } else {
            path.reset()
            path.addCorners(l, t, r, b, radii)
            canvas.clipPath(path)
        }
    }

    /**
     * Draws [node] uniformly scaled to match [containerRect]'s width (`s = containerRect.w /
     * surfaceW`), top-aligned at `(containerRect.x, containerRect.y)`, at [alpha].
     */
    fun drawNodeUniformFitWidth(
        canvas: PlatformCanvas,
        node: LNode,
        containerRect: FloatArray,
        surfaceW: Float,
        surfaceH: Float,
        insetX: Float,
        insetY: Float,
        alpha: Float,
    ) {
        if (surfaceW <= 0f || surfaceH <= 0f || containerRect[2] <= 0f || containerRect[3] <= 0f)
            return
        val clampedAlpha = alpha.coerceIn(0f, 1f)
        if (clampedAlpha <= 0f) return
        val s = containerRect[2] / surfaceW
        val saved = canvas.save()
        canvas.translate(containerRect[0], containerRect[1])
        canvas.scale(s, s)
        if (clampedAlpha < 1f) {
            canvas.saveLayerAlpha(
                0f,
                0f,
                surfaceW,
                surfaceH,
                (clampedAlpha * 255f + 0.5f).toInt().coerceIn(0, 255),
            )
        }
        node.platformDrawSelf(canvas, -insetX, -insetY)
        canvas.restoreToCount(saved)
    }

    /**
     * Draws all screen root [nodes] uniformly scaled to match [containerRect]'s width (`s =
     * containerRect.w / targetW`), top-aligned at `(containerRect.x, containerRect.y)`, compositing
     * them under one `saveLayerAlpha` when `alpha < 1f`.
     */
    fun drawNodesUniformFitWidth(
        canvas: PlatformCanvas,
        nodes: ArrayList<LNode>,
        containerRect: FloatArray,
        targetW: Float,
        targetH: Float,
        alpha: Float,
    ) {
        if (
            nodes.isEmpty() ||
                targetW <= 0f ||
                targetH <= 0f ||
                containerRect[2] <= 0f ||
                containerRect[3] <= 0f
        )
            return
        val clampedAlpha = alpha.coerceIn(0f, 1f)
        if (clampedAlpha <= 0f) return
        val s = containerRect[2] / targetW
        val saved = canvas.save()
        canvas.translate(containerRect[0], containerRect[1])
        canvas.scale(s, s)
        if (clampedAlpha < 1f) {
            canvas.saveLayerAlpha(
                0f,
                0f,
                targetW,
                targetH,
                (clampedAlpha * 255f + 0.5f).toInt().coerceIn(0, 255),
            )
        }
        for (i in 0 until nodes.size) {
            val n = nodes[i]
            if (!n.isAnchor && n.measuredWidth > 0 && n.measuredHeight > 0) {
                n.platformDrawSelf(canvas, n.x.toFloat(), n.y.toFloat())
            }
        }
        canvas.restoreToCount(saved)
    }

    /**
     * Draws [node] with uniform crop scale `s = max(containerRect.w / surfaceW, containerRect.h /
     * surfaceH)`, centered inside [containerRect], at [alpha]. Caller is responsible for clipping
     * [canvas] to [containerRect] with the interpolated corner radii.
     */
    fun drawNodeUniformCrop(
        canvas: PlatformCanvas,
        node: LNode,
        containerRect: FloatArray,
        surfaceW: Float,
        surfaceH: Float,
        insetX: Float,
        insetY: Float,
        alpha: Float,
    ) {
        if (surfaceW <= 0f || surfaceH <= 0f || containerRect[2] <= 0f || containerRect[3] <= 0f)
            return
        val clampedAlpha = alpha.coerceIn(0f, 1f)
        if (clampedAlpha <= 0f) return
        val s = max(containerRect[2] / surfaceW, containerRect[3] / surfaceH)
        val dx = (containerRect[2] - surfaceW * s) * 0.5f
        val dy = (containerRect[3] - surfaceH * s) * 0.5f
        val saved = canvas.save()
        canvas.translate(containerRect[0] + dx, containerRect[1] + dy)
        canvas.scale(s, s)
        if (clampedAlpha < 1f) {
            canvas.saveLayerAlpha(
                0f,
                0f,
                surfaceW,
                surfaceH,
                (clampedAlpha * 255f + 0.5f).toInt().coerceIn(0, 255),
            )
        }
        node.platformDrawSelf(canvas, -insetX, -insetY)
        canvas.restoreToCount(saved)
    }

    /**
     * Reads [node]'s visual surface bounds and corner radii into [outRect], [outInsets],
     * [outRadii].
     */
    fun captureNodeGeometry(
        node: LNode,
        env: UiEnv,
        posScratch: IntArray,
        outRect: FloatArray,
        outInsets: FloatArray,
        outRadii: FloatArray,
    ) {
        val meta = env.sharedContainers[node]
        val stage = meta?.stage ?: -1
        val explicitRadiusPx = meta?.cornerRadiusPx ?: Float.NaN
        node.fillSurfaceBoundsInRoot(stage, posScratch, outRect, outInsets)
        node.fillVisualCornerRadiiPx(explicitRadiusPx, outRect[2], outRect[3], outRadii)
    }
}

/**
 * Reusable zero-allocation renderer for a shared-element flight from [source] to [target].
 *
 * Interpolates bounds and corner radii across `[0f, 1f]`, clips with a reused [Path], and draws
 * both [source] and [target] with uniform crop scale (`s = max(rect.w / w, rect.h / h)`) centered
 * inside the interpolated rect so differing aspect ratios crop cleanly instead of stretching.
 */
internal class SharedFlightDrawer(
    private val env: UiEnv,
    private val source: LNode,
    private val target: LNode,
    private val startRect: FloatArray,
    startInsets: FloatArray,
    startRadii: FloatArray,
) {
    val currentRect: FloatArray = startRect.copyOf()
    val currentRadii: FloatArray = startRadii.copyOf()
    private val startInsets = startInsets.copyOf()
    private val startRadii = startRadii.copyOf()
    private val sourceRect = FloatArray(4)
    private val sourceInsets = FloatArray(2)
    private val endRect = FloatArray(4)
    private val endInsets = FloatArray(2)
    private val endRadii = FloatArray(CORNERS)
    private val posScratch = IntArray(2)
    private val clipPath = Path()

    init {
        val meta = env.sharedContainers[source]
        source.fillSurfaceBoundsInRoot(meta?.stage ?: -1, posScratch, sourceRect, sourceInsets)
        if (sourceRect[2] <= 0f || sourceRect[3] <= 0f) {
            sourceRect[2] = startRect[2]
            sourceRect[3] = startRect[3]
            sourceInsets[0] = this.startInsets[0]
            sourceInsets[1] = this.startInsets[1]
        }
    }

    /** Draws one frame of the flight at progress [t] into [canvas] with zero heap allocation. */
    fun draw(canvas: PlatformCanvas, t: Float) {
        SharedTransitionDraw.captureNodeGeometry(
            target,
            env,
            posScratch,
            endRect,
            endInsets,
            endRadii,
        )
        if (endRect[2] <= 0f || endRect[3] <= 0f) return
        SharedTransitionDraw.lerpRect(startRect, endRect, t, currentRect)
        if (currentRect[2] <= 0f || currentRect[3] <= 0f) return
        SharedTransitionDraw.lerpRadii8(startRadii, endRadii, t, currentRadii)

        val fade = (t * 2f - 0.5f).coerceIn(0f, 1f)
        val saved = canvas.save()
        SharedTransitionDraw.clipRoundedRect(canvas, clipPath, currentRect, currentRadii)
        // The arriving node fades in over the leaving one, which stays opaque until it's covered:
        // two half-transparent copies would let the background darken the middle of the flight.
        if (fade < 1f) {
            SharedTransitionDraw.drawNodeUniformCrop(
                canvas = canvas,
                node = source,
                containerRect = currentRect,
                surfaceW = sourceRect[2],
                surfaceH = sourceRect[3],
                insetX = sourceInsets[0],
                insetY = sourceInsets[1],
                alpha = 1f,
            )
        }
        if (fade > 0f) {
            SharedTransitionDraw.drawNodeUniformCrop(
                canvas = canvas,
                node = target,
                containerRect = currentRect,
                surfaceW = endRect[2],
                surfaceH = endRect[3],
                insetX = endInsets[0],
                insetY = endInsets[1],
                alpha = fade,
            )
        }
        canvas.restoreToCount(saved)
    }

    /**
     * Draws the element while it follows a drag: its starting rect scaled by [scale] about its
     * centre and moved by ([dx], [dy]), with its starting corners, showing [source] only.
     */
    fun drawFollowing(canvas: PlatformCanvas, dx: Float, dy: Float, scale: Float) {
        val w = startRect[2] * scale
        val h = startRect[3] * scale
        currentRect[0] = startRect[0] + (startRect[2] - w) / 2f + dx
        currentRect[1] = startRect[1] + (startRect[3] - h) / 2f + dy
        currentRect[2] = w
        currentRect[3] = h
        if (w <= 0f || h <= 0f) return
        for (i in 0 until 8) currentRadii[i] = startRadii[i] * scale
        val saved = canvas.save()
        SharedTransitionDraw.clipRoundedRect(canvas, clipPath, currentRect, currentRadii)
        SharedTransitionDraw.drawNodeUniformCrop(
            canvas = canvas,
            node = source,
            containerRect = currentRect,
            surfaceW = sourceRect[2],
            surfaceH = sourceRect[3],
            insetX = sourceInsets[0],
            insetY = sourceInsets[1],
            alpha = 1f,
        )
        canvas.restoreToCount(saved)
    }
}
