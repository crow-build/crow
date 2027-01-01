package crow.ui.node

import android.annotation.TargetApi
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.RenderNode
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * How far the layer being recorded draws, noted by everything that draws into it.
 *
 * Android repaints the bounds of a RenderNode that changed, and the whole window for one that isn't
 * clipped to its bounds. A node may draw past its box (a stroke, a glow, a letter's tail), so its
 * layer can be clipped only when its bounds are known to hold all of it: then a switch repaints the
 * switch, not the screen. Whoever draws something nobody can bound (an app's own calls on the
 * platform canvas, the platform's shadows) says [unknown], and the layer stays unclipped.
 *
 * Main thread only, like all drawing. Rectangles may be too large, never too small.
 */
internal class DrawReach {
    /** The node whose layer is recorded, or null for a recording that is bounded anyway. */
    var owner: LNode? = null
        private set

    /** Everything drawn so far, in the owner's coordinates; meaningless once not [isKnown]. */
    var left = 0f
        private set

    var top = 0f
        private set

    var right = 0f
        private set

    var bottom = 0f
        private set

    var isKnown = true
        private set

    /**
     * Set while what draws is clipped by a RenderNode of its own (a chunk, a stretched list): what
     * it reaches is that node's bounds, whatever is inside.
     */
    var isMuted = false

    /**
     * Set while the canvas has a transform that drawing code doesn't know of (an app's `rotate { }`
     * around `drawContent()`): rectangles then go through the canvas's matrix.
     */
    var isTransformed = false

    private var offsetX = 0f
    private var offsetY = 0f
    private var clips = FloatArray(4 * 4)

    /** How many clips are in effect; see [pushClip] and [popClips]. */
    var clipCount = 0
        private set

    val isClipped: Boolean
        get() = clipCount > 0

    /** Whether anyone asks: false lets a caller skip working out its rectangle. */
    val isCounting: Boolean
        get() = isKnown && !isMuted

    private fun start(owner: LNode?, width: Float, height: Float, offsetX: Float, offsetY: Float) {
        this.owner = owner
        left = 0f
        top = 0f
        right = width
        bottom = height
        this.offsetX = offsetX
        this.offsetY = offsetY
        isKnown = true
        isMuted = owner == null
        isTransformed = false
        clipCount = 0
    }

    /** Something draws in this rectangle, in the coordinates nodes draw at. */
    fun add(canvas: Canvas, l: Float, t: Float, r: Float, b: Float) {
        if (!isCounting) return
        if (isTransformed) addLocal(canvas, l, t, r, b) else union(l, t, r, b)
    }

    /** Something draws in this rectangle, in the coordinates [canvas] has now. */
    fun addLocal(canvas: Canvas, l: Float, t: Float, r: Float, b: Float) {
        if (!isCounting) return
        val m = mapped(canvas, l, t, r, b)
        union(m.left, m.top, m.right, m.bottom)
    }

    /** Something draws, and nobody knows where: as far as the clip lets it. */
    fun unknown() {
        if (!isCounting) return
        if (clipCount == 0) {
            isKnown = false
            return
        }
        val at = (clipCount - 1) * 4
        val l = clips[at]
        val t = clips[at + 1]
        val r = clips[at + 2]
        val b = clips[at + 3]
        // A clip that is endless itself bounds nothing.
        if (isNear(l) && isNear(t) && isNear(r) && isNear(b)) union(l, t, r, b) else isKnown = false
    }

    private fun isNear(at: Float): Boolean = abs(at) < FAR // false for NaN too

    /** What draws from now on is clipped to this rectangle, until [popClips]. */
    fun pushClip(canvas: Canvas, l: Float, t: Float, r: Float, b: Float) {
        if (!isCounting) return
        val at = clipCount * 4
        if (at == clips.size) clips = clips.copyOf(at * 2)
        if (isTransformed) {
            val m = mapped(canvas, l, t, r, b)
            m.copyInto(at)
        } else {
            clips[at] = l
            clips[at + 1] = t
            clips[at + 2] = r
            clips[at + 3] = b
        }
        if (at > 0) {
            clips[at] = max(clips[at], clips[at - 4])
            clips[at + 1] = max(clips[at + 1], clips[at - 3])
            clips[at + 2] = min(clips[at + 2], clips[at - 2])
            clips[at + 3] = min(clips[at + 3], clips[at - 1])
        }
        clipCount++
    }

    private fun RectF.copyInto(at: Int) {
        clips[at] = left
        clips[at + 1] = top
        clips[at + 2] = right
        clips[at + 3] = bottom
    }

    /** Back to the [count] clips there were ([clipCount] before the [pushClip]). */
    fun popClips(count: Int) {
        if (count < clipCount) clipCount = count
    }

    /** Whether nodes draw on [canvas] where they think they do. */
    fun isPlain(canvas: Canvas): Boolean {
        @Suppress("DEPRECATION") canvas.getMatrix(matrix)
        matrix.getValues(values)
        return values[Matrix.MSCALE_X] == 1f &&
            values[Matrix.MSCALE_Y] == 1f &&
            values[Matrix.MSKEW_X] == 0f &&
            values[Matrix.MSKEW_Y] == 0f &&
            abs(values[Matrix.MTRANS_X] - offsetX) < 0.01f &&
            abs(values[Matrix.MTRANS_Y] - offsetY) < 0.01f
    }

    private fun mapped(canvas: Canvas, l: Float, t: Float, r: Float, b: Float): RectF {
        // Deprecated because a canvas handed to a View may come with any matrix. This one is ours:
        // its recording began with none.
        @Suppress("DEPRECATION") canvas.getMatrix(matrix)
        rect.set(min(l, r), min(t, b), max(l, r), max(t, b))
        matrix.mapRect(rect)
        rect.offset(-offsetX, -offsetY)
        return rect
    }

    private fun union(l: Float, t: Float, r: Float, b: Float) {
        // Not a number, or endless: nothing a layer's size could follow.
        if (!(isNear(l) && isNear(t) && isNear(r) && isNear(b))) return unknown()
        var cl = l
        var ct = t
        var cr = r
        var cb = b
        if (clipCount > 0) {
            val at = (clipCount - 1) * 4
            cl = max(cl, clips[at])
            ct = max(ct, clips[at + 1])
            cr = min(cr, clips[at + 2])
            cb = min(cb, clips[at + 3])
            if (!(cl < cr && ct < cb)) return
        }
        if (cl < left) left = cl
        if (ct < top) top = ct
        if (cr > right) right = cr
        if (cb > bottom) bottom = cb
    }

    companion object {
        private const val FAR = 16_000f
        private val matrix = Matrix()
        private val values = FloatArray(9)
        private val rect = RectF()
        private val pool = ArrayList<DrawReach>()
        private var depth = 0

        /**
         * The recording in progress, or null when nobody asks (a software canvas, a glass backdrop,
         * an overlay drawn straight into the window).
         */
        @JvmField var current: DrawReach? = null

        /** Starts a recording; give what this returns and the previous [current] to [end]. */
        fun begin(
            owner: LNode?,
            width: Float,
            height: Float,
            offsetX: Float,
            offsetY: Float,
        ): DrawReach {
            if (depth == pool.size) pool.add(DrawReach())
            val reach = pool[depth++]
            reach.start(owner, width, height, offsetX, offsetY)
            current = reach
            return reach
        }

        fun end(reach: DrawReach, previous: DrawReach?) {
            depth--
            reach.owner = null
            current = previous
        }

        /** Runs [block] with everything it draws clipped by its own RenderNode. */
        inline fun muted(block: () -> Unit) {
            val reach = current
            val was = reach?.isMuted ?: true
            reach?.isMuted = true
            try {
                block()
            } finally {
                reach?.isMuted = was
            }
        }
    }
}

/** What a layer knows of its own reach (see [DrawReach]); one per node with a layer. */
internal class LayerReach {
    /**
     * Room around the node's box in the layer's bounds, as recorded. At least [SPARE], except where
     * the layer may not grow: a clip has hard edges, so what ends right at it would lose its smooth
     * ones while anything around it is scaled.
     */
    @JvmField var left = 0

    @JvmField var top = 0

    @JvmField var right = 0

    @JvmField var bottom = 0

    /** The room the next recording gives it. */
    @JvmField var nextLeft = SPARE

    @JvmField var nextTop = SPARE

    @JvmField var nextRight = SPARE

    @JvmField var nextBottom = SPARE

    /** Counts recordings: a child drawn in an earlier one ([parentRecording]) counts no more. */
    @JvmField var recording = 0

    /** The recording fitted the bounds it had. */
    @JvmField var isFitting = false

    /** How many layers drawn in this one reach past its bounds now, or nobody knows how far. */
    @JvmField var strays = 0

    /** The bounds hold everything drawn, so the layer may be clipped to them. */
    fun isBounded(e: NodeExt): Boolean = isFitting && strays == 0 || e.cutsAtBounds

    /**
     * Recording it once more would bound it: worth it once it moves, or something beside it does;
     * never on a screen's first drawing.
     */
    @JvmField var wantsRecording = false

    /** The layers drawn in this one that [wantsRecording], until something here moves. */
    @JvmField var short: ArrayList<LNode>? = null

    /** The node whose unclipped recording draws this layer at ([x], [y]), if there is one. */
    @JvmField var parent: LNode? = null

    @JvmField var parentRecording = 0

    @JvmField var x = 0f

    @JvmField var y = 0f

    /** Drawn there under a transform that isn't known here: any move counts as straying. */
    @JvmField var isLoose = false

    /** Where it was drawn in its parent's box at [seenAt] (see [GlassChanges]). */
    @JvmField val seen = FloatArray(4)

    @JvmField var seenAt = GlassChanges.NEVER

    /** Counted in the parent's [strays]. */
    @JvmField var isStray = false

    /** Compares what a recording of a [width] × [height] node reached with the room it had. */
    fun noteNeed(reach: DrawReach, width: Int, height: Int) {
        val l = room(-reach.left)
        val t = room(-reach.top)
        val r = room(reach.right - width)
        val b = room(reach.bottom - height)
        isFitting = l <= left && t <= top && r <= right && b <= bottom
        wantsRecording = !isFitting
        // What grows is usually on its way: once it is drawn again and again, get ahead of it.
        val moves = recording > 1
        nextLeft = next(l, left, moves)
        nextTop = next(t, top, moves)
        nextRight = next(r, right, moves)
        nextBottom = next(b, bottom, moves)
    }

    /**
     * A child needs these bounds: the next recording has the room, and some ahead. False if that
     * takes more than [most] pixels: repainting so much isn't worth following it.
     */
    fun makeRoom(bounds: FloatArray, width: Int, height: Int, most: Float): Boolean {
        val l = bounds[0]
        val t = bounds[1]
        val r = bounds[2]
        val b = bounds[3]
        val area = (max(r, width.toFloat()) - min(l, 0f)) * (max(b, height.toFloat()) - min(t, 0f))
        if (!(area <= most)) return false // also when it isn't a number
        nextLeft = max(nextLeft, next(room(-l), left, moves = true))
        nextTop = max(nextTop, next(room(-t), top, moves = true))
        nextRight = max(nextRight, next(room(r - width), right, moves = true))
        nextBottom = max(nextBottom, next(room(b - height), bottom, moves = true))
        return true
    }

    /** Whether a child drawn to [bounds] is inside these, with the pixel to spare. */
    fun holds(bounds: FloatArray, width: Int, height: Int): Boolean =
        bounds[0] >= SPARE - left &&
            bounds[1] >= SPARE - top &&
            bounds[2] <= width + right - SPARE &&
            bounds[3] <= height + bottom - SPARE

    private fun room(past: Float): Int = max(0, ceil(past - 0.01f).toInt()) + SPARE

    /** In steps, and not given back at once, so a moving edge doesn't change it every frame. */
    private fun next(need: Int, has: Int, moves: Boolean): Int {
        if (need <= has && has <= 2 * need + SLACK) return has
        if (need == SPARE) return SPARE
        val want = if (moves && need > has) need + min(need / 2, AHEAD) else need
        return (want + STEP - 1) / STEP * STEP
    }

    companion object {
        const val SPARE = 1
        private const val STEP = 8
        private const val SLACK = 64
        private const val AHEAD = 48
    }
}

/**
 * Whether this layer's bounds may grow past the node's box. Not where the box itself matters: an
 * app's shader effect counts its coordinates from there, a blur repeats the pixels at its edge, and
 * an offscreen layer is cut there.
 */
private val NodeExt.mayGrow: Boolean
    get() = !layerOffscreen && layerRenderEffect == null && layerBlurRadiusPx <= 0f

/**
 * Whether Android draws this layer into a picture of its size first: nothing is drawn past that.
 */
private val NodeExt.cutsAtBounds: Boolean
    get() = layerRenderEffect == null && (layerOffscreen || layerBlurRadiusPx > 0f)

/**
 * How far past its bounds the layer puts a blur or a shadow, or not a number if nobody knows (a
 * shader effect, a turn in depth). Android repaints all of the nearest clipped layer around one
 * that has either, so that layer needs the room.
 */
private fun LNode.spill(e: NodeExt): Float {
    if (e.layerRenderEffect != null || e.layerRotationX != 0f || e.layerRotationY != 0f)
        return Float.NaN
    val z = e.elevation + e.layerShadowElevation
    if (e.layerBlurRadiusPx <= 0f && z <= 0f) return 0f
    return BLUR_SPILL * e.layerBlurRadiusPx + if (z > 0f) shadowSpill(z) else 0f
}

/**
 * Android's light hangs 500 dp over the window's top and is 800 dp across: a shadow is its caster
 * seen from there, moved by up to the window's size and blurred by up to the light's.
 */
private fun LNode.shadowSpill(z: Float): Float {
    val metrics = hostOf(this)?.resources?.displayMetrics ?: return Float.NaN
    val far = max(metrics.widthPixels, metrics.heightPixels)
    val above = LIGHT_HEIGHT_DP * metrics.density - z
    if (above < z) return Float.NaN
    return 2f + 1.25f * z * (LIGHT_RADIUS_DP * metrics.density + far) / above
}

/** Whether what the layer puts on screen ends at its bounds: no shadow or blur around it. */
private val NodeExt.endsAtBounds: Boolean
    get() =
        layerRenderEffect == null &&
            layerBlurRadiusPx <= 0f &&
            elevation <= 0f &&
            layerShadowElevation <= 0f &&
            layerRotationX == 0f &&
            layerRotationY == 0f

/** Clips [l] to its bounds if they hold all this node draws, so only they are repainted. */
@TargetApi(29)
internal fun LNode.syncLayerClip(l: RenderNode, e: NodeExt) {
    l.setClipToBounds(
        e.mayGrow &&
            e.layerReach?.isBounded(e) == true &&
            e.endsAtBounds &&
            l.width.toFloat() * l.height <= mostWorth()
    )
}

/** Sets the room the next recording of this layer has around the node's box. */
internal fun prepareLayerReach(e: NodeExt): LayerReach {
    val r = e.layerReach ?: LayerReach().also { e.layerReach = it }
    val grows = e.mayGrow
    r.recording++
    r.strays = 0 // those it still draws report again
    r.short?.clear()
    r.left = if (grows) r.nextLeft else 0
    r.top = if (grows) r.nextTop else 0
    r.right = if (grows) r.nextRight else 0
    r.bottom = if (grows) r.nextBottom else 0
    return r
}

/**
 * Takes what [reach] found while this node's layer was recorded. True if it ran out of room though
 * it was given some before: it is animated, so it is recorded once more now, for this very frame.
 */
@TargetApi(29)
internal fun LNode.finishLayerReach(
    l: RenderNode,
    e: NodeExt,
    reach: DrawReach,
    isRepeat: Boolean,
): Boolean {
    val r = e.layerReach ?: return false
    if (reach.isKnown) {
        r.noteNeed(reach, measuredWidth, measuredHeight)
        if (r.wantsRecording) {
            val area = (reach.right - reach.left) * (reach.bottom - reach.top)
            if (!(area <= mostWorth())) r.wantsRecording = false
        }
    } else {
        r.wantsRecording = false
        r.isFitting = false
    }
    if (r.wantsRecording && r.recording > 1 && !isRepeat && e.mayGrow) return true
    syncLayerClip(l, e)
    checkReachOfParent(e, r)
    return false
}

/** Tells the recording in progress ([into]) how far this layer, drawn at ([ox], [oy]), reaches. */
@TargetApi(29)
internal fun LNode.addLayerReach(
    into: DrawReach,
    canvas: Canvas,
    e: NodeExt,
    ox: Float,
    oy: Float,
) {
    val r = e.layerReach ?: return into.unknown()
    val p = into.owner
    val pr = p?.extOrNull?.layerReach
    // A clip around it bounds it wherever it moves; so does a RenderNode of its own (muted).
    if (pr == null || into.isMuted || into.isClipped) {
        r.parent = null
        into.unknown()
        return
    }
    r.parent = p
    r.parentRecording = pr.recording
    r.x = ox
    r.y = oy
    r.isLoose = into.isTransformed
    r.isStray = true
    if (r.isBounded(e)) {
        drawnBounds(e, r, boundsScratch) // not a number when its effects have no known end
        val b = boundsScratch
        if (!(b[0] + b[1] + b[2] + b[3]).isNaN()) {
            // Past the bounds or not: the recording as a whole finds out, and gets the room.
            into.add(canvas, b[0], b[1], b[2], b[3])
            r.isStray = false
        }
    }
    if (!r.isStray) return
    pr.strays++
    if (r.wantsRecording) {
        (pr.short ?: ArrayList<LNode>(2).also { pr.short = it }).add(this)
        // Drawn again, so something is going on in there.
        if (pr.recording > 1) pr.recordShort()
    }
}

/** Gives the layers drawn in this one that lack only room what they need, before the frame. */
private fun LayerReach.recordShort() {
    val list = short ?: return
    for (i in list.indices) {
        val n = list[i]
        val r = n.extOrNull?.layerReach ?: continue
        if (!r.wantsRecording || r.parentRecording != recording || !n.ext().mayGrow) continue
        r.wantsRecording = false
        queueForRoom(n)
    }
    list.clear()
}

/** Recorded before the frame is drawn, and clipped from then on. */
private fun queueForRoom(node: LNode) {
    node.queueLayerDirty(node)?.isRoomNeeded = true
}

/**
 * This layer moved or was recorded differently: whether its parent's layer still holds it decides
 * whether that one can be clipped to its bounds.
 */
internal fun LNode.checkReachOfParent(e: NodeExt, r: LayerReach) {
    val p = r.parent ?: return
    val pe = p.extOrNull ?: return
    val pr = pe.layerReach ?: return
    if (pr.recording != r.parentRecording) return
    var strays = true
    if (r.isBounded(e) && !r.isLoose) {
        drawnBounds(e, r, boundsScratch)
        val b = boundsScratch
        val w = p.measuredWidth
        val h = p.measuredHeight
        strays = !pr.holds(b, w, h)
        if (
            strays &&
                !p.has(LNode.F_LAYER_DIRTY) &&
                pe.mayGrow &&
                pr.makeRoom(b, w, h, p.mostWorth())
        )
            queueForRoom(p)
    }
    if (strays != r.isStray) {
        val was = pr.isBounded(pe)
        r.isStray = strays
        pr.strays += if (strays) 1 else -1
        if (pr.isBounded(pe) != was) {
            val l = pe.layer
            if (l != null && supportsHardwareLayers()) syncLayerClip(l, pe)
            p.checkReachOfParent(pe, pr)
        }
    }
    if (!pr.isBounded(pe)) {
        // Something moves in there, and only room is missing: now it's worth recording.
        pr.recordShort()
        if (pr.wantsRecording && pe.mayGrow) {
            pr.wantsRecording = false
            queueForRoom(p)
        }
    }
}

/**
 * The most pixels worth keeping a repaint to, half the window. Near all of it, a partial repaint is
 * slower than a full one: the GPU has to load the picture it keeps first
 * (docs/benchmarks/repaint-sd695-2027-01-01).
 */
private fun LNode.mostWorth(): Float {
    val host = hostOf(this) ?: return 0f
    return host.width.toFloat() * host.height * 0.5f
}

/** A RenderNode property of this node's layer changed: nothing to record, unless it pays off. */
internal fun LNode.layerMoved() {
    val e = extOrNull
    val r = e?.layerReach
    if (e != null && r != null) {
        checkReachOfParent(e, r)
        val grown = r.left or r.top or r.right or r.bottom
        if (if (e.mayGrow) r.wantsRecording else grown != 0) {
            r.wantsRecording = false
            queueForRoom(this)
        }
    }
    hostOf(this)?.invalidateLayersOf(this)
}

/** Where the layer, its blur and its shadow are drawn in the recording that draws it. */
private fun LNode.drawnBounds(e: NodeExt, r: LayerReach, out: FloatArray) {
    ownBounds(r, out)
    throughLayer(e, r.x, r.y, out)
}

/** What this node's layer holds, around its box. */
private fun LNode.ownBounds(r: LayerReach, out: FloatArray) {
    // Without the pixel to spare, or each layer around another would need one more.
    out[0] = -max(0, r.left - LayerReach.SPARE).toFloat()
    out[1] = -max(0, r.top - LayerReach.SPARE).toFloat()
    out[2] = (measuredWidth + max(0, r.right - LayerReach.SPARE)).toFloat()
    out[3] = (measuredHeight + max(0, r.bottom - LayerReach.SPARE)).toFloat()
}

/**
 * Where this layer, its blur and its shadow are drawn in its parent's box, or false if nobody
 * knows.
 */
internal fun LNode.boundsInParent(e: NodeExt, r: LayerReach, out: FloatArray): Boolean {
    if (!r.isBounded(e)) return false
    ownBounds(r, out)
    return toParent(out)
}

/** Maps [bounds] from [node]'s box to the root's; false if something on the way is unknown. */
internal fun mapToRoot(node: LNode?, bounds: FloatArray): Boolean {
    var n = node ?: return false
    while (true) {
        // The app's own drawing around the content, or a stretched list, can put it anywhere.
        if (n.extOrNull?.drawWithContent != null || n.isOverscrollStretched) return false
        if (!n.toParent(bounds)) return false
        n = n.parent ?: return n.host != null
    }
}

private fun LNode.toParent(bounds: FloatArray): Boolean {
    var px = x.toFloat()
    var py = y.toFloat()
    parent?.let {
        if (it.offsetsChildrenX) px -= it.childScrollOffsetX
        if (it.offsetsChildrenY) py -= it.scrollY
    }
    val e = extOrNull
    if (e != null) throughLayer(e, px, py, bounds)
    else {
        bounds[0] += px
        bounds[1] += py
        bounds[2] += px
        bounds[3] += py
    }
    return !(bounds[0] + bounds[1] + bounds[2] + bounds[3]).isNaN()
}

/** Maps [bounds] from this node's box to where its layer, drawn at ([x], [y]), puts them. */
private fun LNode.throughLayer(e: NodeExt, x: Float, y: Float, bounds: FloatArray) {
    var l = bounds[0]
    var t = bounds[1]
    var right = bounds[2]
    var b = bounds[3]
    var dx = x
    var dy = y
    var spare = 0f // none when it's upright: a child flush with its parent's edge is inside it
    if (e.hasLayerProps) {
        dx += e.layerTx + e.boundsTx + e.placeDx
        dy += e.layerTy + e.boundsTy + e.placeDy
        val px = measuredWidth * e.layerPivotX
        val py = measuredHeight * e.layerPivotY
        val x0 = (l - px) * e.layerScaleX
        val x1 = (right - px) * e.layerScaleX
        val y0 = (t - py) * e.layerScaleY
        val y1 = (b - py) * e.layerScaleY
        l = min(x0, x1)
        right = max(x0, x1)
        t = min(y0, y1)
        b = max(y0, y1)
        if (e.layerRotation != 0f) {
            val a = Math.toRadians(e.layerRotation.toDouble()).toFloat()
            val c = cos(a)
            val s = sin(a)
            val minX = min(l * c, right * c) + min(-t * s, -b * s)
            val maxX = max(l * c, right * c) + max(-t * s, -b * s)
            val minY = min(l * s, right * s) + min(t * c, b * c)
            val maxY = max(l * s, right * s) + max(t * c, b * c)
            spare = 1f // slanted edges are smoothed, and sines are rounded
            l = minX
            right = maxX
            t = minY
            b = maxY
        }
        dx += px
        dy += py
    }
    spare += spill(e)
    bounds[0] = l + dx - spare
    bounds[1] = t + dy - spare
    bounds[2] = right + dx + spare
    bounds[3] = b + dy + spare
}

private val boundsScratch = FloatArray(4)

/** A Gaussian is invisible past three sigmas, and a blur's sigma is 0.58 of its radius. */
private const val BLUR_SPILL = 2f

private const val LIGHT_HEIGHT_DP = 500f
private const val LIGHT_RADIUS_DP = 800f

/**
 * Marks [l] as changed without changing it, so Android repaints all of it: for a change in what it
 * draws by reference, which a blur or a shader carries further than where it happened.
 */
@TargetApi(29)
internal fun touchLayer(l: RenderNode) {
    l.setAmbientShadowColor(if (l.ambientShadowColor == BLACK) ALMOST_BLACK else BLACK)
}

private const val BLACK = 0xFF000000.toInt()
private const val ALMOST_BLACK = 0xFF000001.toInt()
