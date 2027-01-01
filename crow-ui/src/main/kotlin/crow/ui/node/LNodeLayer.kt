package crow.ui.node

import crow.ui.node.LNode.Companion.F_DRAWN
import crow.ui.node.LNode.Companion.F_HAS_BG
import crow.ui.node.LNode.Companion.F_PROMOTE
import kotlin.math.roundToInt

// Layer state other code reads or sets without drawing. The drawing is in LNodeDraw.kt.

/** The translation this node's layer draws it at (layer phase: no layout sees it). */
internal val LNode.layerTranslationX: Float
    get() = extOrNull?.takeIf { it.hasLayerProps }?.layerTx ?: 0f

internal val LNode.layerTranslationY: Float
    get() = extOrNull?.takeIf { it.hasLayerProps }?.layerTy ?: 0f

/** The layer's 2D Z-rotation in degrees (0 if never set). */
internal val LNode.layerRotation: Float
    get() = extOrNull?.takeIf { it.hasLayerProps }?.layerRotation ?: 0f

/** The layer's 3D X-rotation in degrees (0 if never set). */
internal val LNode.layerRotationX: Float
    get() = extOrNull?.takeIf { it.hasLayerProps }?.layerRotationX ?: 0f

/** The layer's 3D Y-rotation in degrees (0 if never set). */
internal val LNode.layerRotationY: Float
    get() = extOrNull?.takeIf { it.hasLayerProps }?.layerRotationY ?: 0f

/** Density-normalized camera distance for 3D rotations (default 8f). */
internal val LNode.layerCameraDistance: Float
    get() = extOrNull?.takeIf { it.hasLayerProps }?.layerCameraDistance ?: 8f

/** Normalized horizontal transform pivot (`0f..1f`, default `0.5f`). */
internal val LNode.layerPivotX: Float
    get() = extOrNull?.takeIf { it.hasLayerProps }?.layerPivotX ?: 0.5f

/** Normalized vertical transform pivot (`0f..1f`, default `0.5f`). */
internal val LNode.layerPivotY: Float
    get() = extOrNull?.takeIf { it.hasLayerProps }?.layerPivotY ?: 0.5f

/**
 * Dynamic layer corner clip radii in px, resolved to physical left/right using
 * [effectiveRtl][LNode.effectiveRtl].
 */
internal val LNode.layerCornerTopLeft: Float
    get() =
        extOrNull
            ?.takeIf { it.hasLayerProps }
            ?.let { if (effectiveRtl()) it.layerCornerTopEnd else it.layerCornerTopStart } ?: 0f

internal val LNode.layerCornerTopRight: Float
    get() =
        extOrNull
            ?.takeIf { it.hasLayerProps }
            ?.let { if (effectiveRtl()) it.layerCornerTopStart else it.layerCornerTopEnd } ?: 0f

internal val LNode.layerCornerBottomRight: Float
    get() =
        extOrNull
            ?.takeIf { it.hasLayerProps }
            ?.let { if (effectiveRtl()) it.layerCornerBottomStart else it.layerCornerBottomEnd }
            ?: 0f

internal val LNode.layerCornerBottomLeft: Float
    get() =
        extOrNull
            ?.takeIf { it.hasLayerProps }
            ?.let { if (effectiveRtl()) it.layerCornerBottomEnd else it.layerCornerBottomStart }
            ?: 0f

/** Layer-phase scrim overlay alpha (`0f..1f`) and ARGB tint. */
internal val LNode.layerScrimAlpha: Float
    get() = extOrNull?.takeIf { it.hasLayerProps }?.layerScrimAlpha ?: 0f

internal val LNode.layerScrimColor: Int
    get() = extOrNull?.takeIf { it.hasLayerProps }?.layerScrimColor ?: 0xFF000000.toInt()

/**
 * Dynamic layer-phase elevation shadow (px), leading-edge shadow alpha (`0f..1f`), and sibling
 * z-index.
 */
internal val LNode.layerShadowElevation: Float
    get() = extOrNull?.takeIf { it.hasLayerProps }?.layerShadowElevation ?: 0f

internal val LNode.layerEdgeShadowAlpha: Float
    get() = extOrNull?.takeIf { it.hasLayerProps }?.layerEdgeShadowAlpha ?: 0f

internal val LNode.layerZIndex: Float
    get() = extOrNull?.takeIf { it.hasLayerProps }?.layerZIndex ?: 0f

/**
 * Whether this node's layer is scaled or rotated (glass beneath can't follow it: the backdrop is
 * drawn untransformed).
 */
internal val LNode.hasLayerScale: Boolean
    get() =
        extOrNull
            ?.takeIf { it.hasLayerProps }
            ?.let {
                it.layerScaleX != 1f ||
                    it.layerScaleY != 1f ||
                    it.layerRotation != 0f ||
                    it.layerRotationX != 0f ||
                    it.layerRotationY != 0f
            } ?: false

internal val LNode.isLayerInvisible: Boolean
    get() {
        val e = extOrNull ?: return false
        return e.concealed || (e.hasLayerProps && e.layerAlpha <= 0.001f)
    }

/**
 * Not drawn, though everything else about the node goes on as before: its place in the layout, its
 * focus and semantics. An overlay that takes its anchor's place ([crow.ui.OverlayPlacement]) sets
 * it on the anchor meanwhile; unlike a layer alpha of 0, it leaves the app's own alpha alone.
 */
internal var LNode.isConcealed: Boolean
    get() = extOrNull?.concealed ?: false
    set(value) {
        if (isConcealed == value) return
        ext().concealed = value
        invalidateEnclosing(this)
    }

/**
 * The placement offset (px) this node is drawn *and hit-tested* at, on top of where layout put it
 * ([setPlacementOffset][LNode.setPlacementOffset]); unlike [layerTranslationX], input and
 * accessibility follow it.
 */
internal val LNode.offsetX: Int
    get() = extOrNull?.placeDx ?: 0

internal val LNode.offsetY: Int
    get() = extOrNull?.placeDy ?: 0

/**
 * Where drawing moves this node beyond [offsetX]/[offsetY]: its layer translation. Touch targeting
 * subtracts it so input lands where the node is drawn (a pager slides its pages with it; ignoring
 * it let a mounted, off-screen page take the visible page's taps and drags).
 */
internal val LNode.layerDx: Int
    get() = extOrNull?.let { (it.layerTx + it.boundsTx).roundToInt() } ?: 0

internal val LNode.layerDy: Int
    get() = extOrNull?.let { (it.layerTy + it.boundsTy).roundToInt() } ?: 0

/**
 * Adds custom drawing to this node: [behind] (after the background, or under it when the drawing
 * came first in the modifier chain; several are drawn in chain order) or [withContent] (around its
 * content and children; one per node), in its box at [stage] of the chain. All of a node's blocks
 * are tracked by one reaction, made on first use by [makeReaction] in the mounting owner (so it is
 * disposed with the node): what they read re-records only this node.
 */
internal fun LNode.setDraw(
    behind: (crow.ui.DrawScope.() -> Unit)?,
    withContent: (crow.ui.ContentDrawScope.() -> Unit)?,
    stage: Int,
    density: Float,
    owner: crow.signals.Owner? = crow.signals.currentOwner(),
    makeReaction: () -> crow.signals.Reaction,
) {
    val e = ext()
    val mountOwner = crow.signals.currentOwner()
    val drawOwner = owner ?: mountOwner
    if (e.nodeOwner == null) e.nodeOwner = mountOwner ?: drawOwner
    if (behind != null) {
        val belowBackground =
            !has(F_HAS_BG) && background == 0 && !e.hasGradient && e.brushBackground == null
        (e.drawEntries ?: ArrayList<DrawEntry>(1).also { e.drawEntries = it }).add(
            DrawBlock(behind, stage, belowBackground, has(LNode.F_CLIP), drawOwner)
        )
    }
    if (withContent != null) {
        require(e.drawWithContent == null) {
            "One drawWithContent per node: draw both parts in one block"
        }
        e.drawWithContent = withContent
        e.drawWithContentOwner = drawOwner
        e.contentStage = stage
    }
    e.drawDensity = density
    if (e.drawReaction == null) e.drawReaction = makeReaction()
    invalidateDraw()
}

/** Whether an [crow.ui.Indication] has already been installed on this node. */
internal val LNode.hasIndication: Boolean
    get() = extOrNull?.indication != null

/**
 * Installs [indication] with its per-node [state] at [stage] of the modifier chain, drawn in this
 * node's tracked draw pass over the background and under the content (see `drawSelfBody`).
 */
internal fun LNode.setIndication(
    indication: crow.ui.Indication,
    state: crow.ui.InteractionState,
    stage: Int,
    density: Float,
    makeReaction: () -> crow.signals.Reaction,
) {
    val e = ext()
    val owner = crow.signals.currentOwner()
    e.indicationOwner = owner
    if (e.handlerOwner == null) e.handlerOwner = owner
    e.interactionState?.pause()
    e.indication = indication
    e.interactionState = state
    e.indicationStage = stage
    e.drawDensity = density
    if (e.drawReaction == null) e.drawReaction = makeReaction()
    invalidateDraw()
}

/**
 * Sets a [crow.ui.Brush] background on this node. When [alwaysTrack] is true or [brush] is a
 * [crow.ui.ShaderBrush], ensures the node's single draw reaction exists (created in the mounting
 * owner by [makeReaction]) so `uniforms` reads re-record only this node.
 */
internal fun LNode.setBrushBackground(
    brush: crow.ui.Brush,
    makeReaction: () -> crow.signals.Reaction,
    alwaysTrack: Boolean,
) {
    val e = ext()
    if (e.nodeOwner == null) e.nodeOwner = crow.signals.currentOwner()
    val changed = e.brushBackground !== brush
    e.brushBackground = brush
    if ((alwaysTrack || brush is crow.ui.ShaderBrush) && e.drawReaction == null) {
        e.drawReaction = makeReaction()
    }
    if (changed && has(F_DRAWN)) invalidateDraw()
}

/** Lazily allocates this node's per-node shader cache (gradients and AGSL RuntimeShaders). */
internal fun LNode.obtainShaderCache(): PlatformShaderCache {
    val e = ext()
    return e.shaderCache ?: createPlatformShaderCache(this).also { e.shaderCache = it }
}

/** This node's shader cache, or null if no brush has been drawn on it yet. */
internal val LNode.shaderCache: PlatformShaderCache?
    get() = extOrNull?.shaderCache

/**
 * Applies an additive layer-phase bounds translation ([tx], [ty]) in pixels without clobbering user
 * `Modifier.graphicsLayer` properties (`alpha`, `scaleX`, `rotation`, `translationX`, etc.).
 */
internal fun LNode.setBoundsTranslation(tx: Float, ty: Float) {
    val e = extOrNull
    if (e == null && tx == 0f && ty == 0f) return
    val extObj = ext()
    if (
        extObj.boundsTx == tx &&
            extObj.boundsTy == ty &&
            (extObj.hasLayerProps || (tx == 0f && ty == 0f))
    )
        return
    extObj.boundsTx = tx
    extObj.boundsTy = ty
    if (tx != 0f || ty != 0f) extObj.hasLayerProps = true
    if (supportsHardwareLayers()) {
        val l = extObj.layer
        if (l != null) {
            applyPlatformLayerProperties(this, l, extObj)
            hostOf(this)?.let { it.hostInvalidateLayers(isInOverlayLayer(it)) }
            return
        }
        if (tx != 0f || ty != 0f) set(F_PROMOTE, true)
    }
    invalidateEnclosing(this)
}

/**
 * Applies a platform `android.graphics.RenderEffect` (API 31+, such as a custom AGSL
 * `RuntimeShader` post-processing effect) to this node's hardware layer, or clears it when `null`.
 */
internal fun LNode.setLayerRenderEffect(effect: Any?) {
    val existing = extOrNull
    if (existing == null && effect == null) return
    val e = ext()
    if (e.layerRenderEffect === effect && (e.hasLayerProps || effect == null)) return
    e.layerRenderEffect = effect
    if (effect != null) e.hasLayerProps = true
    if (supportsHardwareLayers()) {
        val l = e.layer
        if (l != null) {
            applyPlatformLayerProperties(this, l, e)
            hostOf(this)?.let { it.hostInvalidateLayers(isInOverlayLayer(it)) }
            return
        }
        if (effect != null) set(F_PROMOTE, true)
    }
    invalidateEnclosing(this)
}

/** Current hardware layer Gaussian blur radius in pixels (`0f` when none). */
internal val LNode.layerBlurRadiusPx: Float
    get() = extOrNull?.layerBlurRadiusPx ?: 0f

/**
 * Offset or clip changed: a RenderNode property update when the node has a layer, else it gets one.
 */
internal fun LNode.layerGeometryChanged(e: NodeExt) {
    if (!e.hasLayerProps) {
        // Identity layer properties: the node now draws through the transformed paths.
        e.hasLayerProps = true
        e.layerAlpha = 1f
        e.layerTx = 0f
        e.layerTy = 0f
        e.layerScaleX = 1f
        e.layerScaleY = 1f
        e.layerRotation = 0f
    }
    // No accessibility event per frame: what moves a node every frame is a scroll, which
    // already reports itself (TalkBack re-reads bounds after a scroll event).
    if (supportsHardwareLayers()) {
        val l = e.layer
        if (l != null) {
            applyPlatformLayerProperties(this, l, e)
            hostOf(this)?.let { it.hostInvalidateLayers(isInOverlayLayer(it)) }
            return
        }
        set(F_PROMOTE, true)
    }
    invalidateEnclosing(this)
}

/** This node's glass surface, if it is one. */
internal val LNode.glassSurface: PlatformGlassSurface?
    get() = extOrNull?.glass

/** Makes this node a glass surface, or a plain one again with null (see GlassEngine). */
internal fun LNode.setGlass(surface: PlatformGlassSurface?) {
    val e = ext()
    if (e.glass === surface) return
    addGlassBelow((if (surface != null) 1 else 0) - (if (e.glass != null) 1 else 0))
    e.glass = surface
    invalidateDraw()
}

/**
 * Writes the 2D transform drawing applies to this node and its subtree on top of its placement into
 * [out] as `[translationX, translationY, scaleX, scaleY, rotationDegrees, pivotX, pivotY]` (pivot
 * in px from the node's origin), exactly as `LNodeDraw` applies it. Returns `true` when the layer
 * also rotates in 3D (X/Y rotation), which no 2D bound describes. Agent screenshot masks use it so
 * a secret drawn elsewhere by an animation or `graphicsLayer` is still covered.
 */
internal fun LNode.layerDrawTransform(out: FloatArray): Boolean {
    val e = extOrNull?.takeIf { it.hasLayerProps }
    if (e == null) {
        out[0] = 0f
        out[1] = 0f
        out[2] = 1f
        out[3] = 1f
        out[4] = 0f
        out[5] = 0f
        out[6] = 0f
        return false
    }
    out[0] = e.layerTx + e.boundsTx
    out[1] = e.layerTy + e.boundsTy
    out[2] = e.layerScaleX
    out[3] = e.layerScaleY
    out[4] = e.layerRotation
    out[5] = measuredWidth * e.layerPivotX
    out[6] = measuredHeight * e.layerPivotY
    return e.layerRotationX != 0f || e.layerRotationY != 0f
}

/**
 * Something drawn at its stage of the modifier chain, over the node's own background or under it.
 */
internal sealed class DrawEntry(
    @JvmField var stage: Int,
    @JvmField val belowBackground: Boolean,
    /** Whether a `clip` came before it in the chain, so it is clipped (one after it isn't). */
    @JvmField val clipped: Boolean,
)

/** One `drawBehind` block (see [LNode.setDraw]). */
internal class DrawBlock(
    val block: crow.ui.DrawScope.() -> Unit,
    stage: Int,
    belowBackground: Boolean,
    clipped: Boolean,
    val owner: crow.signals.Owner? = null,
) : DrawEntry(stage, belowBackground, clipped)

/**
 * A background or border after a node's first one. The first is stored in the node's own fields,
 * which is all most nodes need; each later one is an object like this with its own shape and place
 * in the chain, so `border(2.dp, ring).padding(4.dp).border(1.dp, edge)` draws both, as in Compose.
 * Its color binds to it as the first one's binds to the node ([applyInt]).
 */
internal class StackedPaint(
    private val node: LNode,
    stage: Int,
    clipped: Boolean,
    @JvmField var shape: Int,
    /** Logical corner radii (start/end), for [LNode.SHAPE_ROUNDED]. */
    @JvmField var radii: FloatArray?,
    /** The stroke's width in px, or 0 for a fill. */
    @JvmField var strokeWidth: Float,
) : DrawEntry(stage, belowBackground = false, clipped), crow.signals.IntBindable {
    @JvmField var color: Int = 0
    @JvmField var brush: crow.ui.Brush? = null

    override fun applyInt(slot: Int, value: Int) {
        if (color == value) return
        color = value
        node.invalidateDraw()
    }

    /** Replaces a border's stroke (a style whose states change its width or shape). */
    fun setStroke(widthPx: Float, color: Int, shape: Int, radii: FloatArray?) {
        strokeWidth = widthPx
        this.color = color
        this.shape = shape
        this.radii = radii
        node.invalidateDraw()
    }

    fun setBrush(value: crow.ui.Brush) {
        if (brush === value) return
        brush = value
        node.invalidateDraw()
    }
}

/** Adds a background over the node's first one, at [stage] of the chain (see [StackedPaint]). */
internal fun LNode.stackBackground(stage: Int, shape: Int, radii: FloatArray?): StackedPaint {
    val paint = StackedPaint(this, stage, has(LNode.F_CLIP), shape, radii, strokeWidth = 0f)
    val e = ext()
    (e.drawEntries ?: ArrayList<DrawEntry>(1).also { e.drawEntries = it }).add(paint)
    return paint
}

/** Adds a border inside the node's first one, at [stage] of the chain (see [StackedPaint]). */
internal fun LNode.stackBorder(
    stage: Int,
    widthPx: Float,
    shape: Int,
    radii: FloatArray?,
): StackedPaint {
    val paint = StackedPaint(this, stage, has(LNode.F_CLIP), shape, radii, widthPx)
    val e = ext()
    (e.stackedBorders ?: ArrayList<StackedPaint>(1).also { e.stackedBorders = it }).add(paint)
    return paint
}

/** Makes sure what this node's drawing reads is tracked by one reaction, made by [makeReaction]. */
internal fun LNode.ensureDrawReaction(makeReaction: () -> crow.signals.Reaction) {
    val e = ext()
    if (e.nodeOwner == null) e.nodeOwner = crow.signals.currentOwner()
    if (e.drawReaction == null) e.drawReaction = makeReaction()
}
