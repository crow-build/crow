package crow.ui.node

import android.annotation.TargetApi
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import kotlin.math.max
import kotlin.math.min

private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
private val layerOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
private val layerEdgeShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
// Opaque: a new Outline has alpha 0, and the platform casts no shadow from a transparent outline.
// `setEmpty` keeps the alpha, so setting it once is enough.
private val scratchOutline = Outline().apply { alpha = 1f }
private val scratchPath = Path()
private val scratchClipRect = Rect()
private val scratchRadii = FloatArray(CORNERS)
private val scratchLayerRadii = FloatArray(8)
private val zeroRadii = FloatArray(8)
private val overscrollOrigin = IntArray(2)
private val viewportScratch = IntArray(4)
private var scrollClipActive = false
private var scrollClipTop = 0f
private var scrollClipBottom = 0f
private const val EDGE_SHADOW_DP = 24f

// --- Overscroll (Android EdgeEffect) --------------------------------------------------------

/** Overscroll effect for this scroll container, or null until first pulled or absorbed. */
internal val LNode.overscroll: OverscrollEffect?
    get() = extOrNull?.overscroll

/** Whether this scroll container currently holds a non-zero stretch distance (API 31+). */
internal val LNode.isOverscrollStretched: Boolean
    get() = extOrNull?.overscroll?.isStretched == true

/**
 * Stops an in-progress stretch spring-back at its current distance so a touch catches it (API 31+).
 * Returns true if a stretch was caught.
 */
internal fun LNode.catchOverscroll(crossRootPos: Float): Boolean {
    val os = extOrNull?.overscroll ?: return false
    if (!os.isStretched) return false
    val caught = os.catchStretch(overscrollCrossFraction(crossRootPos), scrollsHorizontally)
    if (caught) invalidateDraw()
    return caught
}

/**
 * Unwinds an active stretch opposing [deltaPx] (API 31+) before scrolling. Returns the portion of
 * [deltaPx] consumed by unwinding.
 */
internal fun LNode.consumeOverscroll(deltaPx: Float, crossRootPos: Float): Float {
    val os = extOrNull?.overscroll ?: return 0f
    if (!os.isStretched) return 0f
    val consumed =
        os.consumeDelta(
            deltaPx,
            overscrollMainSize(),
            overscrollCrossFraction(crossRootPos),
            scrollsHorizontally,
        )
    if (consumed != 0f) invalidateDraw()
    return consumed
}

/** Feeds unconsumed drag [deltaPx] past an end into this container's [OverscrollEffect]. */
internal fun LNode.pullOverscroll(context: Context, deltaPx: Float, crossRootPos: Float) {
    val v = viewportScratch
    scrollViewport(v)
    val boxW = v[2] - v[0]
    val boxH = v[3] - v[1]
    if (boxW <= 0 || boxH <= 0 || deltaPx == 0f) return
    val os = obtainOverscroll(context)
    os.pull(deltaPx, boxW, boxH, overscrollCrossFraction(crossRootPos), scrollsHorizontally)
    invalidateDraw()
}

/**
 * Feeds a fling hitting an end ([direction] < 0 for start, > 0 for end) into
 * [android.widget.EdgeEffect.onAbsorb].
 */
internal fun LNode.absorbOverscroll(context: Context, direction: Int, velocityPxPerSec: Float) {
    val v = viewportScratch
    scrollViewport(v)
    val boxW = v[2] - v[0]
    val boxH = v[3] - v[1]
    if (
        direction == 0 ||
            velocityPxPerSec.isNaN() ||
            velocityPxPerSec <= 0f ||
            boxW <= 0 ||
            boxH <= 0
    )
        return
    val os = obtainOverscroll(context)
    os.absorb(direction, velocityPxPerSec, boxW, boxH, scrollsHorizontally)
    invalidateDraw()
}

/** Releases any active overscroll edge so it springs back (or fades out). */
internal fun LNode.releaseOverscroll() {
    val os = extOrNull?.overscroll ?: return
    if (os.release()) invalidateDraw()
}

private fun LNode.obtainOverscroll(context: Context): OverscrollEffect {
    val e = ext()
    return e.overscroll ?: OverscrollEffect(context).also { e.overscroll = it }
}

private fun LNode.overscrollMainSize(): Int {
    val v = viewportScratch
    scrollViewport(v)
    return if (scrollsHorizontally) v[2] - v[0] else v[3] - v[1]
}

private fun LNode.overscrollCrossFraction(crossRootPos: Float): Float {
    val origin = overscrollOrigin
    positionInRoot(origin)
    val v = viewportScratch
    scrollViewport(v)
    return if (scrollsHorizontally) {
        val boxH = v[3] - v[1]
        if (boxH > 0) ((crossRootPos - origin[1] - v[1]) / boxH).coerceIn(0f, 1f) else 0.5f
    } else {
        val boxW = v[2] - v[0]
        if (boxW > 0) ((crossRootPos - origin[0] - v[0]) / boxW).coerceIn(0f, 1f) else 0.5f
    }
}

// --- RenderNode layers & Android Canvas drawing ---------------------------------------------

/** The corner radius (px) of [node]'s layer clip as drawn: at most half the clip's shorter side. */
private fun NodeExt.clipRadiusFor(node: LNode): Float {
    if (!hasLayerClip || layerClipRadius <= 0f) return 0f
    val w = node.measuredWidth - layerClipLeft - layerClipRight
    val h = node.measuredHeight - layerClipTop - layerClipBottom
    return min(layerClipRadius, min(w, h) / 2f).coerceAtLeast(0f)
}

/** Clips [canvas] to this layer clip of [node], drawn at ([ox], [oy]). */
private fun NodeExt.clipCanvas(canvas: Canvas, node: LNode, ox: Float, oy: Float) {
    if (!hasLayerClip) return
    val l = ox + layerClipLeft
    val t = oy + layerClipTop
    val r = ox + node.measuredWidth - layerClipRight
    val b = oy + node.measuredHeight - layerClipBottom
    val radius = clipRadiusFor(node)
    if (radius <= 0f) {
        canvas.clipRect(l, t, r, b)
    } else {
        val path = scratchClipPath
        path.reset()
        path.addRoundRect(l, t, r, b, radius, radius, android.graphics.Path.Direction.CW)
        canvas.clipPath(path)
    }
}

private val scratchClipPath = android.graphics.Path()

@TargetApi(29)
internal fun LNode.applyLayerPropertiesAndroid(l: RenderNode, e: NodeExt) {
    if (!e.hasLayerProps) return
    val roomLeft = e.layerReach?.left ?: 0 // the layer's origin is this far outside the node's box
    val roomTop = e.layerReach?.top ?: 0
    l.setUseCompositingLayer(e.layerOffscreen, null)
    l.setAlpha(e.layerAlpha)
    l.setTranslationX(e.layerTx + e.boundsTx + e.placeDx)
    l.setTranslationY(e.layerTy + e.boundsTy + e.placeDy)
    if (e.hasLayerClip) {
        val r = scratchClipRect
        r.set(
            e.layerClipLeft,
            e.layerClipTop,
            measuredWidth - e.layerClipRight,
            measuredHeight - e.layerClipBottom,
        )
        r.offset(roomLeft, roomTop)
        l.setClipRect(r) // copied by the RenderNode
    } else {
        l.setClipRect(null)
    }
    l.setScaleX(e.layerScaleX)
    l.setScaleY(e.layerScaleY)
    l.setRotationZ(e.layerRotation)
    l.setRotationX(e.layerRotationX)
    l.setRotationY(e.layerRotationY)
    val density = hostOf(this)?.resources?.displayMetrics?.density ?: e.drawDensity
    l.setCameraDistance(e.layerCameraDistance * 160f * density)
    l.setPivotX(roomLeft + measuredWidth * e.layerPivotX)
    l.setPivotY(roomTop + measuredHeight * e.layerPivotY)

    val totalElevation = e.elevation + e.layerShadowElevation
    l.setElevation(totalElevation)
    val clipRadius = e.clipRadiusFor(this)
    if (clipRadius > 0f) {
        val outline = scratchOutline
        outline.setEmpty()
        outline.setRoundRect(scratchClipRect, clipRadius)
        l.setOutline(outline)
        l.setClipToOutline(true)
    } else if (e.hasLayerCorners && measuredWidth > 0 && measuredHeight > 0) {
        val rtl = effectiveRtl()
        val tl = if (rtl) e.layerCornerTopEnd else e.layerCornerTopStart
        val tr = if (rtl) e.layerCornerTopStart else e.layerCornerTopEnd
        val br = if (rtl) e.layerCornerBottomStart else e.layerCornerBottomEnd
        val bl = if (rtl) e.layerCornerBottomEnd else e.layerCornerBottomStart
        val outline = scratchOutline
        outline.setEmpty()
        if (tl == tr && tr == br && br == bl) {
            outline.setRoundRect(0, 0, measuredWidth, measuredHeight, tl)
        } else {
            val r = scratchLayerRadii
            r[0] = tl
            r[1] = tl
            r[2] = tr
            r[3] = tr
            r[4] = br
            r[5] = br
            r[6] = bl
            r[7] = bl
            val path =
                roundedPath(
                    0f,
                    0f,
                    measuredWidth.toFloat(),
                    measuredHeight.toFloat(),
                    r,
                    physical = true,
                )
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= 30) outline.setPath(path) else outline.setConvexPath(path)
        }
        outline.offset(roomLeft, roomTop)
        l.setOutline(outline)
        l.setClipToOutline(true)
    } else if (
        e.layerShadowElevation > 0f && e.elevation <= 0f && measuredWidth > 0 && measuredHeight > 0
    ) {
        val outline = scratchOutline
        outline.setEmpty()
        outline.setRect(0, 0, measuredWidth, measuredHeight)
        outline.offset(roomLeft, roomTop)
        l.setOutline(outline)
        l.setClipToOutline(false)
    } else if (e.elevation > 0f) {
        l.setClipToOutline(false)
        applyStaticElevationOutline(l, e)
    } else {
        l.setClipToOutline(false)
        l.setOutline(null)
    }
    if (Build.VERSION.SDK_INT >= 31) {
        val customEffect = e.layerRenderEffect as? android.graphics.RenderEffect
        val blurEffect: android.graphics.RenderEffect? =
            if (e.layerBlurRadiusPx > 0f) {
                if (e.cachedBlurEffect != null && e.cachedBlurRadiusPx == e.layerBlurRadiusPx) {
                    e.cachedBlurEffect as android.graphics.RenderEffect
                } else {
                    android.graphics.RenderEffect.createBlurEffect(
                            e.layerBlurRadiusPx,
                            e.layerBlurRadiusPx,
                            Shader.TileMode.CLAMP,
                        )
                        .also {
                            e.cachedBlurRadiusPx = e.layerBlurRadiusPx
                            e.cachedBlurEffect = it
                        }
                }
            } else {
                e.cachedBlurRadiusPx = 0f
                e.cachedBlurEffect = null
                null
            }
        val combined =
            when {
                customEffect != null && blurEffect != null ->
                    android.graphics.RenderEffect.createChainEffect(customEffect, blurEffect)
                customEffect != null -> customEffect
                else -> blurEffect
            }
        l.setRenderEffect(combined)
    }
    syncLayerClip(l, e)
}

@TargetApi(29)
private fun LNode.applyStaticElevationOutline(l: RenderNode, e: NodeExt) {
    val outline = scratchOutline
    outline.setEmpty()
    val stage = if (e.shadowStage >= 0) e.shadowStage else e.bgStage
    val ml = stageLeft(e, stage).toFloat()
    val mt = stageTop(e, stage).toFloat()
    val mr = stageRight(e, stage).toFloat()
    val mb = stageBottom(e, stage).toFloat()
    when (backgroundShape) {
        LNode.SHAPE_CIRCLE -> outline.setOval(ml.toInt(), mt.toInt(), mr.toInt(), mb.toInt())
        LNode.SHAPE_ROUNDED -> {
            // A soft shadow can't tell a continuous corner from an arc (they differ by about one
            // percent of the radius), and Android casts a round rectangle's much faster.
            val even = e.evenCornerRadius
            if (even > 0f) {
                outline.setRoundRect(
                    ml.toInt(),
                    mt.toInt(),
                    mr.toInt(),
                    mb.toInt(),
                    even,
                )
            } else {
                @Suppress("DEPRECATION")
                if (Build.VERSION.SDK_INT >= 30) outline.setPath(roundedPath(ml, mt, mr, mb))
                else outline.setConvexPath(roundedPath(ml, mt, mr, mb))
            }
        }
        else -> outline.setRect(ml.toInt(), mt.toInt(), mr.toInt(), mb.toInt())
    }
    e.layerReach?.let { outline.offset(it.left, it.top) }
    l.setOutline(outline)
}

/** Re-records this node's layer if it is dirty and active. Called by the host before drawing. */
@TargetApi(29)
internal fun LNode.recordLayerIfDirty() {
    val l = extOrNull?.layer ?: return
    if (!has(LNode.F_LAYER_DIRTY)) return
    // Never record a hidden or dormant layer (e.g. a tab just made dormant at 0x0): keep
    // F_LAYER_DIRTY set so it records cleanly at its fresh layout size when it wakes.
    if (isUnshownInTree()) return
    recordLayer(l)
}

@TargetApi(29)
private fun LNode.recordLayer(l: RenderNode, isRepeat: Boolean = false) {
    set(LNode.F_LAYER_DIRTY, false)
    activeMountProbe?.onLayerRecorded(this)
    val reachOfLayer = prepareLayerReach(ext())
    val roomLeft = reachOfLayer.left
    val roomTop = reachOfLayer.top
    l.setPosition(
        -roomLeft,
        -roomTop,
        measuredWidth + reachOfLayer.right,
        measuredHeight + reachOfLayer.bottom,
    )
    // Property setters update the live RenderNode immediately. Only a new recording needs
    // to reapply size-dependent pivots, clipping and outlines, even when its parent stays clean.
    val e = ext()
    if (e.hasLayerProps) {
        applyLayerPropertiesAndroid(l, e)
    } else {
        l.setElevation(e.elevation)
        if (e.elevation > 0f) applyStaticElevationOutline(l, e)
    }
    val c = l.beginRecording()
    if (roomLeft != 0 || roomTop != 0) c.translate(roomLeft.toFloat(), roomTop.toFloat())
    val replaying = GlassSurface.pauseReplay()
    val prevClipActive = scrollClipActive
    scrollClipActive = false
    val outer = DrawReach.current
    val reach =
        DrawReach.begin(
            this,
            measuredWidth.toFloat(),
            measuredHeight.toFloat(),
            roomLeft.toFloat(),
            roomTop.toFloat(),
        )
    val isShort: Boolean
    try {
        drawSelf(c, 0f, 0f)
        isShort = finishLayerReach(l, e, reach, isRepeat)
    } finally {
        DrawReach.end(reach, outer)
        scrollClipActive = prevClipActive
        GlassSurface.resumeReplay(replaying)
        l.endRecording()
    }
    if (isShort) recordLayer(l, isRepeat = true)
}

/**
 * Draws this node and its subtree at ([ox], [oy]) into [canvas].
 *
 * Leaf content is drawn at absolute coordinates, so no save/translate/restore is recorded per node;
 * only clipping containers, chunks and layers save.
 */
internal fun LNode.draw(canvas: Canvas, ox: Float, oy: Float) {
    if (has(LNode.F_HIDDEN) || has(LNode.F_DORMANT) || isUnplaced || isConcealed) return
    set(LNode.F_DRAWN, true)
    // Replayed into a glass backdrop with glass inside: drawn here, never through (or into)
    // its layer, so the frost standing in for that glass stays in the backdrop.
    val replay = glassBelow > 0 && GlassSurface.replayingBackdrop
    if (GlassSurface.replayingBackdrop && glassBelow == 0) promoteForBackdrop()
    if (
        !replay &&
            Build.VERSION.SDK_INT >= 29 &&
            canvas.isHardwareAccelerated &&
            ((has(LNode.F_PROMOTE) && !isRedundantLayerWrapper()) || extOrNull?.layer != null)
    ) {
        drawLayer(canvas, ox, oy)
        return
    }
    val e = extOrNull
    if (e != null && e.hasLayerProps) {
        drawTransformed(canvas, ox, oy, e)
        return
    }
    drawSelf(canvas, ox, oy)
}

/**
 * True when this node is a bare container (such as a lazy item wrapper or a `NavHost` container
 * box) that paints nothing itself and whose visible non-anchor children all own hardware layers:
 * wrapping them in another [RenderNode] doubles native layer memory and recording work without
 * reducing draw recordings.
 */
private fun LNode.isRedundantLayerWrapper(): Boolean {
    if (kind != LNode.BOX && kind != LNode.COLUMN && kind != LNode.ROW) return false
    if (background != 0 || has(LNode.F_CLIP)) return false
    val list = children ?: return false
    val e = extOrNull
    if (e != null && (e.visual != null || e.layerExt?.extra != null || e.indication != null)) {
        return false
    }
    var drawnChildren = 0
    for (i in 0 until list.size) {
        val c = list[i]
        if (c.isAnchor || c.has(LNode.F_HIDDEN) || c.has(LNode.F_DORMANT) || c.isUnplaced) {
            continue
        }
        if (!c.has(LNode.F_PROMOTE) && c.extOrNull?.layer == null) return false
        drawnChildren++
    }
    return drawnChildren > 0
}

/**
 * Releases native HWUI display lists held by this node and its descendants immediately upon
 * removal/eviction (rather than waiting for GC finalizers to free pinned bitmaps and shaders).
 */
internal fun LNode.discardLayers() {
    if (Build.VERSION.SDK_INT >= 29) {
        val le = extOrNull?.layerExt
        if (le != null) {
            le.layer?.let {
                it.discardDisplayList()
                le.layer = null
            }
            le.reach = null // it holds the node that drew this layer
            le.extra?.let { extra ->
                extra.replayLayer?.let {
                    it.discardDisplayList()
                    extra.replayLayer = null
                }
                extra.chunks?.let { chunks ->
                    for (i in chunks.indices) {
                        chunks[i]?.discardDisplayList()
                        chunks[i] = null
                    }
                    extra.chunks = null
                }
            }
        }
        if (this is TextNode) discardDynamicDrawChunks()
    }
    val list = children ?: return
    for (i in 0 until list.size) {
        list[i].discardLayers()
    }
}

/** Layer properties without a RenderNode (before API 29, or a software canvas). */
private fun LNode.drawTransformed(canvas: Canvas, ox: Float, oy: Float, e: NodeExt) {
    if (e.layerAlpha <= 0f) return
    val saved = canvas.save()
    val reach = DrawReach.current
    val wasTransformed = reach?.isTransformed ?: false
    reach?.isTransformed = true
    if (e.layerEdgeShadowAlpha > 0f) reach?.unknown()
    canvas.translate(e.layerTx + e.boundsTx + e.placeDx, e.layerTy + e.boundsTy + e.placeDy)
    e.clipCanvas(canvas, this, ox, oy)
    val pivotX = ox + measuredWidth * e.layerPivotX
    val pivotY = oy + measuredHeight * e.layerPivotY
    canvas.scale(e.layerScaleX, e.layerScaleY, pivotX, pivotY)
    if (e.layerRotation != 0f) canvas.rotate(e.layerRotation, pivotX, pivotY)
    if (e.layerEdgeShadowAlpha > 0f) drawLayerEdgeShadow(canvas, ox, oy, e)
    if (e.hasLayerCorners) {
        val rtl = effectiveRtl()
        val tl = if (rtl) e.layerCornerTopEnd else e.layerCornerTopStart
        val tr = if (rtl) e.layerCornerTopStart else e.layerCornerTopEnd
        val br = if (rtl) e.layerCornerBottomStart else e.layerCornerBottomEnd
        val bl = if (rtl) e.layerCornerBottomEnd else e.layerCornerBottomStart
        val r = scratchLayerRadii
        r[0] = tl
        r[1] = tl
        r[2] = tr
        r[3] = tr
        r[4] = br
        r[5] = br
        r[6] = bl
        r[7] = bl
        canvas.clipPath(
            roundedPath(ox, oy, ox + measuredWidth, oy + measuredHeight, r, physical = true)
        )
    }
    if (e.layerAlpha < 1f)
        canvas.saveLayerAlpha(
            ox,
            oy,
            ox + measuredWidth,
            oy + measuredHeight,
            (e.layerAlpha * 255).toInt(),
        )
    drawSelf(canvas, ox, oy)
    if (e.layerScrimAlpha > 0f) {
        if (!e.hasLayerCorners && e.hasCornerRadii) {
            val s = canvas.save()
            canvas.clipPath(roundedPath(ox, oy, ox + measuredWidth, oy + measuredHeight))
            drawLayerScrim(canvas, ox, oy, e)
            canvas.restoreToCount(s)
        } else {
            drawLayerScrim(canvas, ox, oy, e)
        }
    }
    canvas.restoreToCount(saved)
    reach?.isTransformed = wasTransformed
}

@TargetApi(29)
private fun LNode.drawLayer(canvas: Canvas, ox: Float, oy: Float) {
    val e = ext()
    val l =
        e.layer
            ?: RenderNode("crow-layer").also {
                // Drawn the same with or without a layer: a node's drawing (a stroke on its edge, a
                // glow) isn't cut at its bounds just because it got promoted to a layer.
                it.setClipToBounds(false)
                e.layer = it
                set(LNode.F_LAYER_DIRTY, true)
            }
    // The renderer frees the display list of a RenderNode that leaves the drawn tree (a dormant
    // or hidden subtree, a scrolled-away chunk): record it again then, not just when dirty.
    if (has(LNode.F_LAYER_DIRTY) || !l.hasDisplayList() || !layerMatchesSize(l, this))
        recordLayer(l)
    DrawReach.current?.let {
        addLayerReach(it, canvas, e, ox, oy)
        // Cast past the layer, or drawn beside it: this recording's bounds can't hold them.
        if (e.layerEdgeShadowAlpha > 0f) it.unknown()
    }
    canvas.save()
    canvas.translate(ox, oy)
    if (e.layerEdgeShadowAlpha > 0f) {
        val edgeSaved = canvas.save()
        canvas.translate(e.layerTx + e.boundsTx + e.placeDx, e.layerTy + e.boundsTy + e.placeDy)
        val px = measuredWidth * e.layerPivotX
        val py = measuredHeight * e.layerPivotY
        canvas.scale(e.layerScaleX, e.layerScaleY, px, py)
        if (e.layerRotation != 0f) canvas.rotate(e.layerRotation, px, py)
        drawLayerEdgeShadow(canvas, 0f, 0f, e)
        canvas.restoreToCount(edgeSaved)
    }
    val elevated = (e.elevation + e.layerShadowElevation) > 0f
    if (elevated) canvas.enableZ() // shadows are cast where Z is enabled
    canvas.drawRenderNode(l)
    if (elevated) canvas.disableZ()
    if (e.layerScrimAlpha > 0f && e.layerAlpha > 0f) {
        val scrimSaved = canvas.save()
        canvas.translate(e.layerTx + e.boundsTx + e.placeDx, e.layerTy + e.boundsTy + e.placeDy)
        e.clipCanvas(canvas, this, 0f, 0f)
        val px = measuredWidth * e.layerPivotX
        val py = measuredHeight * e.layerPivotY
        canvas.scale(e.layerScaleX, e.layerScaleY, px, py)
        if (e.layerRotation != 0f) canvas.rotate(e.layerRotation, px, py)
        drawLayerScrim(canvas, 0f, 0f, e, drawCorners = true)
        canvas.restoreToCount(scrimSaved)
    }
    canvas.restore()
}

private fun LNode.drawLayerScrim(
    canvas: Canvas,
    ox: Float,
    oy: Float,
    e: NodeExt,
    drawCorners: Boolean = false,
) {
    val alpha = (e.layerScrimAlpha * e.layerAlpha).coerceIn(0f, 1f)
    if (alpha <= 0f || measuredWidth <= 0 || measuredHeight <= 0) return
    val baseA = (e.layerScrimColor ushr 24) / 255f
    val finalA = (alpha * baseA * 255f).toInt().coerceIn(0, 255)
    if (finalA == 0) return
    layerOverlayPaint.color = (finalA shl 24) or (e.layerScrimColor and 0x00FFFFFF)
    val right = ox + measuredWidth
    val bottom = oy + measuredHeight
    // Software already clips the content and scrim together. On hardware the scrim is a
    // separate draw above the RenderNode, so fill its shape directly without a path clip.
    if (drawCorners && e.hasLayerCorners) {
        val radius = e.layerCornerTopStart
        if (
            radius == e.layerCornerTopEnd &&
                radius == e.layerCornerBottomEnd &&
                radius == e.layerCornerBottomStart
        ) {
            canvas.drawRoundRect(ox, oy, right, bottom, radius, radius, layerOverlayPaint)
            return
        }
        val r = scratchLayerRadii
        r[0] = radius
        r[1] = radius
        r[2] = e.layerCornerTopEnd
        r[3] = e.layerCornerTopEnd
        r[4] = e.layerCornerBottomEnd
        r[5] = e.layerCornerBottomEnd
        r[6] = e.layerCornerBottomStart
        r[7] = e.layerCornerBottomStart
        canvas.drawPath(roundedPath(ox, oy, right, bottom, r), layerOverlayPaint)
    } else if (drawCorners && e.hasCornerRadii) {
        val uniform = if (e.cornerRadii == null) e.uniformCornerRadius else 0f
        if (uniform > 0f) {
            canvas.drawRoundRect(ox, oy, right, bottom, uniform, uniform, layerOverlayPaint)
        } else {
            canvas.drawPath(roundedPath(ox, oy, right, bottom), layerOverlayPaint)
        }
    } else {
        canvas.drawRect(ox, oy, right, bottom, layerOverlayPaint)
    }
}

private fun LNode.drawLayerEdgeShadow(canvas: Canvas, ox: Float, oy: Float, e: NodeExt) {
    val alpha = (e.layerEdgeShadowAlpha * e.layerAlpha).coerceIn(0f, 1f)
    if (alpha <= 0f || measuredWidth <= 0 || measuredHeight <= 0) return
    val density = hostOf(this)?.resources?.displayMetrics?.density ?: e.drawDensity
    val shadowW = EDGE_SHADOW_DP * density
    val rtl = effectiveRtl()
    val edgeColor = ((alpha * 255f).toInt().coerceIn(0, 255) shl 24)
    val x0 = if (rtl) ox + measuredWidth else ox - shadowW
    val x1 = if (rtl) ox + measuredWidth + shadowW else ox
    val startColor = if (rtl) edgeColor else 0x00000000
    val endColor = if (rtl) 0x00000000 else edgeColor
    layerEdgeShadowPaint.shader =
        LinearGradient(x0, oy, x1, oy, startColor, endColor, Shader.TileMode.CLAMP)
    // On under the layer, where its rounded corners leave something to see.
    val under = maxOf(e.layerCornerTopStart, e.layerCornerBottomStart)
    canvas.drawRect(
        if (rtl) x0 - under else x0,
        oy,
        if (rtl) x1 else x1 + under,
        oy + measuredHeight,
        layerEdgeShadowPaint,
    )
    layerEdgeShadowPaint.shader = null
}

/**
 * A rounded-rect path. [radii] are logical (start/end, as a shape declares them) unless [physical]:
 * logical radii flip horizontally in RTL; callers that already resolved them (graphics-layer
 * corners) pass `physical = true` so they aren't flipped twice.
 */
private fun LNode.roundedPath(
    l: Float,
    t: Float,
    r: Float,
    b: Float,
    radii: FloatArray? = extOrNull?.cornerRadii,
    physical: Boolean = false,
): Path {
    val path = scratchPath
    path.reset()
    if (radii == null) {
        val u = extOrNull?.uniformCornerRadius ?: 0f
        if (u > 0f) {
            path.addRoundRect(l, t, r, b, u, u, Path.Direction.CW)
        } else {
            path.addRoundRect(l, t, r, b, zeroRadii, Path.Direction.CW)
        }
        return path
    }
    val resolved =
        if (!physical && effectiveRtl() && (radii[0] != radii[2] || radii[4] != radii[6])) {
            val dst = scratchRadii
            dst[0] = radii[2]
            dst[1] = radii[3]
            dst[2] = radii[0]
            dst[3] = radii[1]
            dst[4] = radii[6]
            dst[5] = radii[7]
            dst[6] = radii[4]
            dst[7] = radii[5]
            dst.setSmoothness(radii.smoothness)
            dst
        } else {
            radii
        }
    path.addCorners(l, t, r, b, resolved)
    return path
}

/**
 * Draws this node and its subtree at ([ox], [oy]), ignoring its layer properties (shared-element
 * overlays draw this).
 */
internal fun LNode.drawSelf(canvas: Canvas, ox: Float, oy: Float) {
    val e = extOrNull
    // What clear glass sees may read other signals than the screen's drawing: each keeps its own.
    val reaction =
        if (e == null) null
        else (if (GlassSurface.replayingLive) e.throughGlassReaction else null) ?: e.drawReaction
    if (e == null || reaction == null) return drawSelfBody(canvas, ox, oy)
    // One tracked pass per draw covers every draw block of the node (tracking twice would make
    // the second run forget what the first read). The pass lambda is made once per node.
    e.passCanvas = canvas
    e.passX = ox
    e.passY = oy
    val pass =
        e.drawPass
            ?: {
                val c = e.passCanvas
                if (c != null) drawSelfBody(c, e.passX, e.passY)
            }
                .also { e.drawPass = it }
    try {
        reaction.track(pass)
    } finally {
        e.passCanvas = null
    }
}

private fun LNode.drawSelfBody(canvas: Canvas, ox: Float, oy: Float) {
    activeMountProbe?.onDrawSelf(this)
    val e = extOrNull
    val entries = e?.drawEntries
    // Drawings placed before the background in the chain are under it (Compose's order).
    val clipped = has(LNode.F_CLIP)
    var clipSaved = false
    val reach = DrawReach.current
    val clips = reach?.clipCount ?: 0
    reach?.add(canvas, ox, oy, ox + measuredWidth, oy + measuredHeight)
    if (entries != null)
        for (i in entries.indices) if (entries[i].belowBackground) {
            val inClip = clipped && entries[i].clipped // a clip before it in the chain holds it
            if (inClip) saveAndClip(canvas, ox, oy, e)
            drawEntry(canvas, ox, oy, e, entries[i])
            if (inClip) {
                canvas.restore()
                reach?.popClips(clips)
            }
        }
    if (clipped && e != null && e.clipBeforeBackground) {
        clipSaved = true
        saveAndClip(canvas, ox, oy, e)
    }
    drawBackgroundAndOverlay(canvas, ox, oy, e)
    if (e?.indication != null) drawIndication(canvas, ox, oy, e)
    if (entries != null)
        for (i in entries.indices) if (!entries[i].belowBackground && !entries[i].clipped)
            drawEntry(canvas, ox, oy, e, entries[i])
    if (clipped && !clipSaved && e != null) {
        clipSaved = true
        saveAndClip(canvas, ox, oy, e)
    }
    if (entries != null)
        for (i in entries.indices) if (!entries[i].belowBackground && entries[i].clipped)
            drawEntry(canvas, ox, oy, e, entries[i])
    val withContent = e?.drawWithContent
    if (withContent != null) {
        val scope =
            e.contentDrawScope ?: crow.ui.ContentDrawScope().also { e.contentDrawScope = it }
        scope.drawer = this
        scope.contentX = ox
        scope.contentY = oy
        drawCustom(canvas, ox, oy, e, e.contentStage, scope, e.drawWithContentOwner) {
            withContent(scope)
        }
    } else {
        // drawContent runs tracked so leaf nodes (e.g. TextNode with a ShaderBrush) observe
        // draw-phase signal reads; children are untracked inside drawContentAndChildren.
        drawContentAndChildren(canvas, ox, oy)
    }
    // Each border is over everything inside it, so the innermost (the last in the chain) is first.
    val borders = e?.stackedBorders
    if (borders != null)
        for (i in borders.indices.reversed()) {
            val border = borders[i]
            if (clipSaved && !border.clipped) {
                canvas.restore()
                reach?.popClips(clips)
                clipSaved = false
            }
            if (border.color != 0)
                strokeShape(
                    canvas,
                    ox,
                    oy,
                    e,
                    border.stage,
                    border.strokeWidth,
                    border.color,
                    border.shape,
                    border.radii,
                )
        }
    if (clipSaved && e != null && !e.clipBeforeBorder) {
        canvas.restore()
        reach?.popClips(clips)
        clipSaved = false
    }
    if (e != null && e.borderWidth > 0f && e.borderColor != 0) {
        strokeShape(
            canvas,
            ox,
            oy,
            e,
            e.borderStage,
            e.borderWidth,
            e.borderColor,
            e.borderShape,
            e.borderRadii,
        )
    }
    if (clipSaved) {
        canvas.restore()
        reach?.popClips(clips)
    }
}

/** A node to draw without its background color: something else draws that, in another shape. */
internal var groundless: LNode? = null

/** A node to draw without corners of its own: what it is drawn into has the corners. */
internal var squared: LNode? = null

/** The background's shape as it is drawn now, see [squared]. */
private val LNode.drawnBackgroundShape: Int
    get() = if (squared === this) LNode.SHAPE_RECT else backgroundShape

/**
 * The node's background (color, gradient or brush) and its interaction overlay color, in its shape.
 */
private fun LNode.drawBackgroundAndOverlay(canvas: Canvas, ox: Float, oy: Float, e: NodeExt?) {
    e?.glass?.draw(canvas, ox, oy, this) // glass is the backmost thing a node paints
    val gradient = e != null && e.hasGradient
    val brushBg = e?.brushBackground
    if ((background != 0 && groundless !== this) || gradient || brushBg != null) {
        val paint = backgroundPaint
        val stage = e?.bgStage ?: -1
        val l = ox + stageLeft(e, stage)
        val t = oy + stageTop(e, stage)
        val r = ox + stageRight(e, stage)
        val b = oy + stageBottom(e, stage)
        DrawReach.current?.add(canvas, l, t, r, b)
        if (brushBg != null) {
            val w = r - l
            val h = b - t
            // Translate so local (0..w, 0..h) matches AGSL fragCoord and DrawScope gradients.
            crow.ui.applyBrushToPaint(this, paint, brushBg, w, h, canvas.isHardwareAccelerated)
            val count = canvas.save()
            canvas.translate(l, t)
            try {
                when (drawnBackgroundShape) {
                    LNode.SHAPE_CIRCLE -> canvas.drawOval(0f, 0f, w, h, paint)
                    LNode.SHAPE_ROUNDED -> {
                        val u = if (e?.cornerRadii == null) e?.uniformCornerRadius ?: 0f else 0f
                        if (u > 0f) canvas.drawRoundRect(0f, 0f, w, h, u, u, paint)
                        else canvas.drawPath(roundedPath(0f, 0f, w, h), paint)
                    }
                    else -> canvas.drawRect(0f, 0f, w, h, paint)
                }
            } finally {
                canvas.restoreToCount(count)
                paint.shader = null
            }
        } else {
            if (gradient) {
                paint.color = 0xFF000000.toInt()
                paint.shader =
                    LinearGradient(
                        0f,
                        t,
                        0f,
                        b,
                        e.gradientTop,
                        e.gradientBottom,
                        Shader.TileMode.CLAMP,
                    )
            } else {
                paint.color = background
            }
            when (drawnBackgroundShape) {
                LNode.SHAPE_CIRCLE -> canvas.drawOval(l, t, r, b, paint)
                LNode.SHAPE_ROUNDED -> {
                    val u = if (e?.cornerRadii == null) e?.uniformCornerRadius ?: 0f else 0f
                    if (u > 0f) canvas.drawRoundRect(l, t, r, b, u, u, paint)
                    else canvas.drawPath(roundedPath(l, t, r, b), paint)
                }
                else -> canvas.drawRect(l, t, r, b, paint)
            }
            paint.shader = null
        }
    }
    val layer = e?.overlayColor ?: 0
    if (layer ushr 24 != 0) {
        val paint = backgroundPaint
        paint.color = layer
        val stage = e?.bgStage ?: -1 // over the background, wherever the chain put it
        val l = ox + stageLeft(e, stage)
        val t = oy + stageTop(e, stage)
        val r = ox + stageRight(e, stage)
        val b = oy + stageBottom(e, stage)
        DrawReach.current?.add(canvas, l, t, r, b)
        when (drawnBackgroundShape) {
            LNode.SHAPE_CIRCLE -> canvas.drawOval(l, t, r, b, paint)
            LNode.SHAPE_ROUNDED -> {
                val u = if (e?.cornerRadii == null) e?.uniformCornerRadius ?: 0f else 0f
                if (u > 0f) canvas.drawRoundRect(l, t, r, b, u, u, paint)
                else canvas.drawPath(roundedPath(l, t, r, b), paint)
            }
            else -> canvas.drawRect(l, t, r, b, paint)
        }
    }
}

/**
 * Gives this node its own layer so a glass backdrop draws it by reference (one call, not its whole
 * subtree, each frame). The recording that drew it inline is re-recorded once, so later changes
 * inside it, which then dirty only its layer, show in the main tree too.
 */
internal fun LNode.promoteForBackdrop() {
    if (Build.VERSION.SDK_INT < 29 || extOrNull?.layer != null || has(LNode.F_PROMOTE)) return
    set(LNode.F_PROMOTE, true)
    invalidateEnclosing(this)
}

/**
 * Draws what this node paints *under* its child [stop] (its background, its behind-drawings and
 * content, and its children before [stop], clipped and scrolled as the node draws them), and writes
 * where [stop] is drawn into [out] (x, y). What a glass surface refracts (see GlassEngine). Leaves
 * any clip it set on [canvas]: the caller restores to its save count.
 */
internal fun LNode.drawBeneathChild(
    canvas: Canvas,
    ox: Float,
    oy: Float,
    stop: LNode,
    out: FloatArray,
    clipL: Float = Float.NEGATIVE_INFINITY,
    clipT: Float = Float.NEGATIVE_INFINITY,
    clipR: Float = Float.POSITIVE_INFINITY,
    clipB: Float = Float.POSITIVE_INFINITY,
): Boolean {
    val e = extOrNull
    val entries = e?.drawEntries
    if (entries != null)
        for (i in entries.indices) if (entries[i].belowBackground)
            drawEntry(canvas, ox, oy, e, entries[i])
    if (has(LNode.F_CLIP) && e != null && e.clipBeforeBackground) saveAndClip(canvas, ox, oy, e)
    drawBackgroundAndOverlay(canvas, ox, oy, e)
    if (e?.indication != null) drawIndication(canvas, ox, oy, e)
    if (entries != null)
        for (i in entries.indices) if (!entries[i].belowBackground && !entries[i].clipped)
            drawEntry(canvas, ox, oy, e, entries[i])
    if (has(LNode.F_CLIP) && e != null && !e.clipBeforeBackground) saveAndClip(canvas, ox, oy, e)
    if (entries != null)
        for (i in entries.indices) if (!entries[i].belowBackground && entries[i].clipped)
            drawEntry(canvas, ox, oy, e, entries[i])
    if (e?.drawWithContent == null) crow.signals.untrack { drawContent(canvas, ox, oy) }
    var sx = ox
    var sy = oy
    if (isScrollContainer || kind == LNode.TEXT_FIELD) {
        val v = viewportScratch
        scrollViewport(v)
        canvas.save()
        canvas.clipRect(ox + v[0], oy + v[1], ox + v[2], oy + v[3])
        if (offsetsChildrenX) sx -= childScrollOffsetX
        if (offsetsChildrenY) sy -= scrollY
    }
    var drewInline = false
    val list = children
    if (list != null) {
        crow.signals.untrack {
            for (c in list) {
                if (c === stop) break
                val cx = sx + c.x
                val cy = sy + c.y
                if (
                    c.glassBelow > 0 && Build.VERSION.SDK_INT >= 29 && canvas.isHardwareAccelerated
                ) {
                    // Any glass-containing sibling (replayed or culled) depends on geometry and
                    // layer visibility, so layer-only updates must still re-record the backdrop.
                    drewInline = true
                    if (c.intersectsBackdrop(cx, cy, clipL, clipT, clipR, clipB)) {
                        c.drawReplayed(canvas, cx, cy)
                    }
                } else {
                    if (c.extOrNull?.layer == null) drewInline = true
                    c.draw(canvas, cx, cy)
                }
            }
        }
    }
    out[0] = sx + stop.x
    out[1] = sy + stop.y
    return drewInline
}

/**
 * Whether this node or any descendant can paint inside the backdrop rectangle `[clipL, clipT,
 * clipR, clipB]` (in root coordinates), given layout origin `([ox], [oy])`. Conservative: returns
 * `true` for any custom draw lambda, non-translation layer transform, or shadow/blur/shader effect
 * that may paint outside layout bounds. Lets [drawBeneathChild] skip replaying disjoint
 * glass-containing siblings (e.g. a top bar when recording a bottom bar's backdrop).
 */
private fun LNode.intersectsBackdrop(
    ox: Float,
    oy: Float,
    clipL: Float,
    clipT: Float,
    clipR: Float,
    clipB: Float,
): Boolean {
    if (has(LNode.F_HIDDEN) || has(LNode.F_DORMANT) || isUnplaced || isLayerInvisible) return false
    val e = extOrNull
    val x = ox + offsetX + layerTranslationX + (e?.takeIf { it.hasLayerProps }?.boundsTx ?: 0f)
    val y = oy + offsetY + layerTranslationY + (e?.takeIf { it.hasLayerProps }?.boundsTy ?: 0f)
    if (e != null) {
        if (
            hasLayerScale ||
                e.drawEntries != null ||
                e.drawWithContent != null ||
                e.indication != null ||
                e.elevation > 0f ||
                e.layerShadowElevation > 0f ||
                e.layerBlurRadiusPx > 0f ||
                e.layerRenderEffect != null ||
                e.layerScrimAlpha > 0f ||
                e.layerEdgeShadowAlpha > 0f
        ) {
            return true
        }
    }
    val w = measuredWidth.toFloat()
    val h = measuredHeight.toFloat()
    val pad = e?.glass?.margin?.toFloat() ?: 0f
    val overlapsSelf =
        x + w + pad > clipL && x - pad < clipR && y + h + pad > clipT && y - pad < clipB
    val paintsSelf =
        background != 0 ||
            (kind != LNode.BOX && kind != LNode.ROW && kind != LNode.COLUMN) ||
            (e != null &&
                (e.glass != null ||
                    e.hasGradient ||
                    e.brushBackground != null ||
                    e.overlayColor != 0 ||
                    (e.borderWidth > 0f && e.borderColor != 0) ||
                    e.stackedBorders != null))
    if (paintsSelf && overlapsSelf) return true
    if ((has(LNode.F_CLIP) || isScrollContainer) && !overlapsSelf) return false
    val list = children ?: return false
    var sx = x
    var sy = y
    if (offsetsChildrenX) sx -= childScrollOffsetX
    if (offsetsChildrenY) sy -= scrollY
    for (i in list.indices) {
        val c = list[i]
        if (c.intersectsBackdrop(sx + c.x, sy + c.y, clipL, clipT, clipR, clipB)) return true
    }
    return false
}

/**
 * Draws a subtree with glass inside into a backdrop from its replay recording: the subtree as a
 * backdrop sees it (glass as frost), recorded at most once per content change and shared by every
 * glass above it, so n stacked glass surfaces replay each other n times a change, not n² / 2.
 */
@TargetApi(29)
private fun LNode.drawReplayed(canvas: Canvas, ox: Float, oy: Float) {
    if (has(LNode.F_HIDDEN) || has(LNode.F_DORMANT) || isUnplaced) return
    // Seen through clear glass the glass inside draws as it is: not the recording that frost
    // shares.
    if (GlassSurface.replayingLive) return draw(canvas, ox, oy)
    val e = ext()
    val r =
        e.replayLayer
            ?: RenderNode("crow-glass-replay").also {
                it.setClipToBounds(false) // as drawn inline: nothing is cut at the node's bounds
                e.replayLayer = it
            }
    val generation = GlassSurface.replayGeneration
    if (
        e.replayGeneration != generation ||
            !r.hasDisplayList() ||
            r.width != measuredWidth ||
            r.height != measuredHeight
    ) {
        e.replayGeneration = generation
        r.setPosition(0, 0, measuredWidth, measuredHeight)
        val c = r.beginRecording()
        val prevClipActive = scrollClipActive
        scrollClipActive = false
        try {
            draw(c, 0f, 0f)
        } finally {
            scrollClipActive = prevClipActive
            r.endRecording()
        }
    }
    canvas.save()
    canvas.translate(ox, oy)
    canvas.drawRenderNode(r)
    canvas.restore()
}

private fun LNode.drawEntry(canvas: Canvas, ox: Float, oy: Float, e: NodeExt, entry: DrawEntry) {
    when (entry) {
        is DrawBlock -> {
            val scope = e.drawScope ?: crow.ui.DrawScope().also { e.drawScope = it }
            drawCustom(canvas, ox, oy, e, entry.stage, scope, entry.owner) { entry.block(it) }
        }
        is StackedPaint -> fillStacked(canvas, ox, oy, e, entry)
    }
}

/** Draws a background after the node's first one (see [StackedPaint]). */
private fun LNode.fillStacked(
    canvas: Canvas,
    ox: Float,
    oy: Float,
    e: NodeExt,
    fill: StackedPaint,
) {
    val brush = fill.brush
    if (brush == null && fill.color == 0) return
    val paint = backgroundPaint
    val left = ox + stageLeft(e, fill.stage)
    val top = oy + stageTop(e, fill.stage)
    val w = ox + stageRight(e, fill.stage) - left
    val h = oy + stageBottom(e, fill.stage) - top
    DrawReach.current?.add(canvas, left, top, left + w, top + h)
    if (brush != null)
        crow.ui.applyBrushToPaint(this, paint, brush, w, h, canvas.isHardwareAccelerated)
    else paint.color = fill.color
    // Local coordinates, as for the first background: a brush starts at the box's corner.
    val count = canvas.save()
    canvas.translate(left, top)
    try {
        when (fill.shape) {
            LNode.SHAPE_CIRCLE -> canvas.drawOval(0f, 0f, w, h, paint)
            LNode.SHAPE_ROUNDED -> canvas.drawPath(roundedPath(0f, 0f, w, h, fill.radii), paint)
            else -> canvas.drawRect(0f, 0f, w, h, paint)
        }
    } finally {
        canvas.restoreToCount(count)
        paint.shader = null
    }
}

private fun LNode.drawIndication(canvas: Canvas, ox: Float, oy: Float, e: NodeExt) {
    val ind = e.indication ?: return
    val state = e.interactionState ?: return
    val scope = e.drawScope ?: crow.ui.DrawScope().also { e.drawScope = it }
    val s = e.indicationStage
    state.stageOffsetX = stageLeft(e, s).toFloat()
    state.stageOffsetY = stageTop(e, s).toFloat()
    drawCustom(canvas, ox, oy, e, s, scope, e.indicationOwner ?: e.handlerOwner) {
        ind.draw(it, state)
    }
}

/**
 * Clips [canvas] (already translated to the indication's local box) to this node's shape, reusing
 * [scratchPath].
 */
internal fun LNode.clipCanvasToShape(canvas: Canvas, width: Float, height: Float) {
    when (backgroundShape) {
        LNode.SHAPE_CIRCLE -> {
            val p = scratchPath
            p.reset()
            p.addOval(0f, 0f, width, height, Path.Direction.CW)
            canvas.clipPath(p)
        }
        LNode.SHAPE_ROUNDED -> canvas.clipPath(roundedPath(0f, 0f, width, height))
        else -> canvas.clipRect(0f, 0f, width, height)
    }
}

private inline fun LNode.drawCustom(
    canvas: Canvas,
    ox: Float,
    oy: Float,
    e: NodeExt,
    s: Int,
    scope: crow.ui.DrawScope,
    owner: crow.signals.Owner?,
    crossinline block: (crow.ui.DrawScope) -> Unit,
) {
    val l = ox + stageLeft(e, s)
    val t = oy + stageTop(e, s)
    scope.originX = l
    scope.originY = t
    scope.node = this
    scope.canvasOrNull = canvas
    scope.width = (stageRight(e, s) - stageLeft(e, s)).toFloat()
    scope.height = (stageBottom(e, s) - stageTop(e, s)).toFloat()
    scope.density = e.drawDensity
    scope.isRtl = effectiveRtl()
    val count = canvas.save()
    canvas.translate(l, t)
    val prevClipActive = scrollClipActive
    scrollClipActive = false
    try {
        if (owner != null && !owner.isDisposed && crow.signals.currentOwner() !== owner) {
            crow.signals.withContextOwner(owner) { block(scope) }
        } else {
            block(scope)
        }
    } finally {
        scrollClipActive = prevClipActive
        canvas.restoreToCount(count)
        scope.canvasOrNull = null // no scope keeps a recording canvas alive after its draw
        scope.node = null
    }
}

/** The node's own content (text, image) and its children: what `drawContent()` draws. */
internal fun LNode.drawContentAndChildren(canvas: Canvas, ox: Float, oy: Float) {
    val e = extOrNull
    drawContent(canvas, ox, oy)
    val list = children
    if (list != null) {
        // Children track their own drawing; nothing they read belongs to this node's draw reaction.
        crow.signals.untrack {
            when {
                isScrollContainer -> {
                    // Copied out of the shared scratch before children draw (nested scrollers reuse
                    // it).
                    val v = viewportScratch
                    scrollViewport(v)
                    val viewLeft = v[0]
                    val viewTop = v[1]
                    val boxLeft = ox + viewLeft
                    val boxTop = oy + viewTop
                    val boxW = v[2] - viewLeft
                    val boxH = v[3] - viewTop
                    val os = e?.overscroll
                    val prevClipActive = scrollClipActive
                    val prevClipTop = scrollClipTop
                    val prevClipBottom = scrollClipBottom
                    val reach = DrawReach.current
                    val clips = reach?.clipCount ?: 0
                    reach?.add(canvas, boxLeft, boxTop, boxLeft + boxW, boxTop + boxH)
                    reach?.pushClip(canvas, boxLeft, boxTop, boxLeft + boxW, boxTop + boxH)
                    if (os != null && os.isActive && boxW > 0 && boxH > 0) {
                        val needsMore =
                            if (Build.VERSION.SDK_INT >= 31 && canvas.isHardwareAccelerated) {
                                os.drawStretched(
                                    canvas,
                                    boxLeft,
                                    boxTop,
                                    boxW,
                                    boxH,
                                    scrollsHorizontally,
                                ) { rc ->
                                    // Plain scroll containers offset their children here; lazy
                                    // lists
                                    // place their children at already-scrolled positions.
                                    val sx = -viewLeft.toFloat() - childScrollOffsetX
                                    val sy =
                                        -viewTop.toFloat() - (if (offsetsChildrenY) scrollY else 0)
                                    scrollClipActive = true
                                    scrollClipTop = 0f
                                    scrollClipBottom = boxH.toFloat()
                                    try {
                                        DrawReach.muted { drawScrollChildren(rc, list, sx, sy) }
                                    } finally {
                                        scrollClipActive = prevClipActive
                                        scrollClipTop = prevClipTop
                                        scrollClipBottom = prevClipBottom
                                    }
                                }
                            } else {
                                canvas.save()
                                canvas.clipRect(boxLeft, boxTop, boxLeft + boxW, boxTop + boxH)
                                val sx = ox - childScrollOffsetX
                                val sy = oy - (if (offsetsChildrenY) scrollY else 0)
                                scrollClipActive = true
                                scrollClipTop =
                                    if (prevClipActive) max(prevClipTop, boxTop) else boxTop
                                scrollClipBottom =
                                    if (prevClipActive) min(prevClipBottom, boxTop + boxH)
                                    else boxTop + boxH
                                try {
                                    drawScrollChildren(canvas, list, sx, sy)
                                } finally {
                                    scrollClipActive = prevClipActive
                                    scrollClipTop = prevClipTop
                                    scrollClipBottom = prevClipBottom
                                }
                                canvas.translate(boxLeft, boxTop)
                                val more = os.drawEdges(canvas, boxW, boxH, scrollsHorizontally)
                                canvas.restore()
                                more
                            }
                        if (needsMore) invalidateDraw()
                    } else {
                        canvas.save()
                        canvas.clipRect(boxLeft, boxTop, boxLeft + boxW, boxTop + boxH)
                        // Plain scroll containers offset their children here; lazy lists
                        // place their children at already-scrolled positions.
                        val sx = ox - childScrollOffsetX
                        val sy = oy - (if (offsetsChildrenY) scrollY else 0)
                        scrollClipActive = true
                        scrollClipTop = if (prevClipActive) max(prevClipTop, boxTop) else boxTop
                        scrollClipBottom =
                            if (prevClipActive) min(prevClipBottom, boxTop + boxH)
                            else boxTop + boxH
                        try {
                            drawScrollChildren(canvas, list, sx, sy)
                        } finally {
                            scrollClipActive = prevClipActive
                            scrollClipTop = prevClipTop
                            scrollClipBottom = prevClipBottom
                        }
                        canvas.restore()
                    }
                    reach?.popClips(clips)
                }
                kind == LNode.TEXT_FIELD -> {
                    canvas.save()
                    val v = viewportScratch
                    scrollViewport(v)
                    canvas.clipRect(ox + v[0], oy + v[1], ox + v[2], oy + v[3])
                    val reach = DrawReach.current
                    val clips = reach?.clipCount ?: 0
                    reach?.pushClip(canvas, ox + v[0], oy + v[1], ox + v[2], oy + v[3])
                    for (i in 0 until list.size) {
                        val c = list[i]
                        c.draw(canvas, ox + c.x, oy + c.y)
                    }
                    reach?.popClips(clips)
                    canvas.restore()
                }
                kind == LNode.COLUMN &&
                    list.size > LNode.CHUNK_SIZE &&
                    Build.VERSION.SDK_INT >= 29 &&
                    canvas.isHardwareAccelerated &&
                    !(glassBelow > 0 && GlassSurface.replayingBackdrop) &&
                    !hasCustomChildZIndex(list) -> drawChunked(canvas, list, ox, oy)
                else -> drawChildrenInZOrder(canvas, list, ox, oy)
            }
        }
    }
}

private fun LNode.drawScrollChildren(
    canvas: Canvas,
    list: ArrayList<LNode>,
    sx: Float,
    sy: Float,
) {
    if (
        kind == LNode.SCROLL &&
            !offsetsChildrenX &&
            list.size > LNode.CHUNK_SIZE &&
            Build.VERSION.SDK_INT >= 29 &&
            canvas.isHardwareAccelerated &&
            !(glassBelow > 0 && GlassSurface.replayingBackdrop) &&
            !hasCustomChildZIndex(list)
    ) {
        drawChunked(canvas, list, sx, sy)
    } else {
        for (i in 0 until list.size) {
            val c = list[i]
            c.draw(canvas, sx + c.x, sy + c.y)
        }
    }
}

private fun hasCustomChildZIndex(list: List<LNode>): Boolean {
    for (i in list.indices) if (list[i].layerZIndex != 0f) return true
    return false
}

private fun drawChildrenInZOrder(canvas: Canvas, list: List<LNode>, ox: Float, oy: Float) {
    if (!hasCustomChildZIndex(list)) {
        for (i in list.indices) {
            val c = list[i]
            c.draw(canvas, ox + c.x, oy + c.y)
        }
        return
    }
    val ordered = list.sortedBy { it.layerZIndex }
    for (i in ordered.indices) {
        val c = ordered[i]
        c.draw(canvas, ox + c.x, oy + c.y)
    }
}

private fun LNode.saveAndClip(canvas: Canvas, ox: Float, oy: Float, e: NodeExt) {
    canvas.save()
    val l: Float
    val t: Float
    val r: Float
    val b: Float
    if (e.layoutChain != null && e.clipStage >= 0) {
        val s = e.clipStage
        l = ox + stageLeft(e, s)
        t = oy + stageTop(e, s)
        r = ox + stageRight(e, s)
        b = oy + stageBottom(e, s)
    } else {
        l = ox + marginLeft + e.clipInsetLeft
        t = oy + marginTop + e.clipInsetTop
        r = ox + measuredWidth - marginRight - e.clipInsetRight
        b = oy + measuredHeight - marginBottom - e.clipInsetBottom
    }
    DrawReach.current?.pushClip(canvas, l, t, r, b)
    when (if (squared === this) LNode.SHAPE_RECT else e.clipShape) {
        LNode.SHAPE_CIRCLE -> {
            val path = scratchPath
            path.reset()
            path.addOval(l, t, r, b, Path.Direction.CW)
            canvas.clipPath(path)
        }
        LNode.SHAPE_ROUNDED -> canvas.clipPath(roundedPath(l, t, r, b, e.clipRadii))
        else -> canvas.clipRect(l, t, r, b)
    }
}

/**
 * Strokes one border, [sw] px wide and inside the box at [stage]: the node's own or a stacked one.
 */
private fun LNode.strokeShape(
    canvas: Canvas,
    ox: Float,
    oy: Float,
    e: NodeExt,
    stage: Int,
    sw: Float,
    color: Int,
    shape: Int,
    radii: FloatArray?,
) {
    val half = sw * 0.5f
    val l = ox + stageLeft(e, stage) + half
    val t = oy + stageTop(e, stage) + half
    val r = ox + stageRight(e, stage) - half
    val b = oy + stageBottom(e, stage) - half
    if (r <= l || b <= t) return
    DrawReach.current?.add(canvas, l - sw, t - sw, r + sw, b + sw)
    val paint = borderPaint
    paint.color = color
    paint.strokeWidth = sw
    when (shape) {
        LNode.SHAPE_CIRCLE -> canvas.drawOval(l, t, r, b, paint)
        LNode.SHAPE_ROUNDED -> {
            val src = radii
            val dst = scratchRadii
            if (src != null) {
                if (effectiveRtl()) {
                    dst[0] = max(0f, src[2] - half)
                    dst[1] = max(0f, src[3] - half)
                    dst[2] = max(0f, src[0] - half)
                    dst[3] = max(0f, src[1] - half)
                    dst[4] = max(0f, src[6] - half)
                    dst[5] = max(0f, src[7] - half)
                    dst[6] = max(0f, src[4] - half)
                    dst[7] = max(0f, src[5] - half)
                } else {
                    for (i in 0 until 8) dst[i] = max(0f, src[i] - half)
                }
            } else {
                dst.fill(0f)
            }
            val path = scratchPath
            path.reset()
            dst.setSmoothness(src?.smoothness ?: 0f)
            path.addCorners(l, t, r, b, dst)
            canvas.drawPath(path, paint)
        }
        else -> canvas.drawRect(l, t, r, b, paint)
    }
}

/**
 * Long columns record children in chunks of [LNode.CHUNK_SIZE], each in its own RenderNode (RFC
 * §8.3).
 */
@TargetApi(29)
private fun LNode.drawChunked(canvas: Canvas, list: ArrayList<LNode>, ox: Float, oy: Float) {
    val e = ext()
    val count = (list.size + LNode.CHUNK_SIZE - 1) / LNode.CHUNK_SIZE
    var nodes = e.chunks
    var dirty = e.chunkDirty
    if (
        nodes == null ||
            dirty == null ||
            nodes.size != count ||
            e.chunksStale ||
            e.chunkWidth != measuredWidth
    ) {
        nodes = arrayOfNulls(count)
        dirty = BooleanArray(count) { true }
        e.chunks = nodes
        e.chunkDirty = dirty
        e.chunkWidth = measuredWidth
        e.chunksStale = false
    }
    for (k in 0 until count) {
        val first = k * LNode.CHUNK_SIZE
        val last = min(list.size, first + LNode.CHUNK_SIZE) - 1
        val top = list[first].y
        val bottom = list[last].y + list[last].measuredHeight
        // Each chunk RenderNode clips to (0, 0, measuredWidth, bottom - top), so a chunk entirely
        // outside an enclosing scroll container's clip rect cannot paint any visible pixel. Skip
        // recording it until scrolled into view.
        if (scrollClipActive && (oy + bottom <= scrollClipTop || oy + top >= scrollClipBottom)) {
            continue
        }
        val node = nodes[k] ?: RenderNode("crow-chunk").also { nodes[k] = it }
        if (dirty[k] || !node.hasDisplayList() || node.height != bottom - top) {
            // Only chunks whose content changed are re-recorded; the rest just move.
            dirty[k] = false
            activeMountProbe?.onChunkRecorded(this)
            node.setPosition(0, 0, measuredWidth, bottom - top)
            val chunkCanvas = node.beginRecording()
            val prevClipActive = scrollClipActive
            scrollClipActive = false
            try {
                DrawReach.muted {
                    for (i in first..last) {
                        val c = list[i]
                        c.draw(chunkCanvas, c.x.toFloat(), (c.y - top).toFloat())
                    }
                }
            } finally {
                scrollClipActive = prevClipActive
                node.endRecording()
            }
        }
        DrawReach.current?.add(canvas, ox, oy + top, ox + measuredWidth, oy + bottom)
        canvas.save()
        canvas.translate(ox, oy + top)
        canvas.drawRenderNode(node)
        canvas.restore()
    }
}
