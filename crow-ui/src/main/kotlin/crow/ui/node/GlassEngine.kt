package crow.ui.node

import android.annotation.TargetApi
import android.content.Context
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.PowerManager
import crow.ui.GlassStyle
import crow.ui.Shape
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// The glass engine (docs/proposal/LENS.md §2). A glass surface refracts whatever the renderer
// painted beneath it, with no source or backdrop wiring: before each frame the host's registry
// records, per surface, a backdrop RenderNode (a walk from the root drawing what lies under it,
// by reference), then updates the surface's shapes and its effect's uniforms.
//
// Every surface draws a set of shapes in one AGSL pass after the blur. A single glass node is one
// shape; a GlassGroup draws all its members' shapes with a smooth union, so shapes closer than the
// group's spacing melt into each other like liquid. Shapes move on springs: a member that moves or
// resizes morphs, a removed member shrinks away as a ghost, and a member appearing with the id of
// one that just left grows out of its ghost (a button becoming a toolbar). Pressing an
// interactive surface swells the pressed shape, gathers a highlight under the finger and stretches
// it toward a dragging finger; the specular light follows the device's tilt.

/** A float that follows its target on a slightly bouncy spring, stepped once per frame. */
// GlassSpring lives in crow-ui/src/main/kotlin/crow/ui/node/GlassSpring.kt.

/**
 * One shape a surface draws: a rounded rect on springs, in the surface's padded coordinates (px).
 */
internal class GlassShape(val member: GlassSurface?, val id: Any?) {
    val x = GlassSpring(0f)
    val y = GlassSpring(0f)
    val w = GlassSpring(0f)
    val h = GlassSpring(0f)
    val radii = FloatArray(4)
    var ghost = false
    var placed = false

    fun setTarget(l: Float, t: Float, width: Float, height: Float, snap: Boolean) {
        if (snap || !placed) {
            x.snap(l)
            y.snap(t)
            w.snap(width)
            h.snap(height)
            placed = true
        } else {
            x.target = l
            y.target = t
            w.target = width
            h.target = height
        }
    }

    fun copyFrom(other: GlassShape) {
        x.snap(other.x.value)
        y.snap(other.y.value)
        w.snap(other.w.value)
        h.snap(other.h.value)
        other.radii.copyInto(radii)
        placed = true
    }

    fun step(dt: Float): Boolean {
        var moving = x.step(dt)
        moving = y.step(dt) or moving
        // Shrinking away: critically damped, so a size never springs below 0 and pops back.
        moving = (if (w.target == 0f) w.step(dt, damping = 1f) else w.step(dt)) or moving
        moving = (if (h.target == 0f) h.step(dt, damping = 1f) else h.step(dt)) or moving
        return moving
    }

    fun contains(px: Float, py: Float): Boolean =
        px >= x.value && py >= y.value && px < x.value + w.value && py < y.value + h.value
}

/**
 * A glass surface on a node: a single surface, a group drawing its members, or a member drawn by
 * its group (API 33+; below that members draw themselves, unmerged).
 */
internal class GlassSurface(
    val node: LNode,
    style: GlassStyle,
    var shape: Shape,
    private val density: Float,
    val isGroup: Boolean = false,
    val group: GlassSurface? = null,
    val id: Any? = null,
    /** For a group: how close (px) shapes must be to melt together. */
    var spacing: Float = 0f,
    /**
     * A scroll edge effect instead of glass ([EDGE_TOP] or [EDGE_BOTTOM]): what scrolls under the
     * node is blurred toward that edge and faded into [edgeColor] (iOS 26's bars), with no lens.
     */
    val edge: Int = EDGE_NONE,
    val edgeColor: () -> Int = { 0 },
) {
    var style: GlassStyle = style
        set(value) {
            if (field == value) return
            // Tint, lighting and lens uniforms do not change the blur kernel. updateContent
            // checks the padded dimensions and shift separately after prepare recomputes them.
            if (
                field.blur != value.blur ||
                    field.diffusion != value.diffusion ||
                    field.diffusionRadius != value.diffusionRadius
            )
                contentW = -1
            field = value
            effectDirty = true
            shadowsDirty = true
            node.invalidateDraw()
        }

    /** The app's own scale of this surface's shape ([crow.ui.GlassMorphScope]), once it set one. */
    private var morphed = false
    private var morphX = 1f
    private var morphY = 1f
    private var morphDx = 0f
    private var morphDy = 0f
    private var morphRadius = Float.NaN
    private var morphDirty = false

    /** Scales the shape about its center, then moves it; returns whether that needs a frame. */
    fun morphTo(
        scaleX: Float,
        scaleY: Float,
        dx: Float = 0f,
        dy: Float = 0f,
        radius: Float = Float.NaN,
    ): Boolean {
        val changed =
            !morphed ||
                morphX != scaleX ||
                morphY != scaleY ||
                morphDx != dx ||
                morphDy != dy ||
                morphRadius.toRawBits() != radius.toRawBits()
        morphed = true
        morphX = scaleX
        morphY = scaleY
        morphDx = dx
        morphDy = dy
        morphRadius = radius
        if (changed) {
            (if (drawnByGroup) group else this)?.morphDirty = true
            // Before Android 12 (and in software) the shape is drawn in the node's own recording.
            if (Build.VERSION.SDK_INT < 31) node.invalidateDraw()
        }
        return changed
    }

    private var morphRoom = 0

    /**
     * How far past the node the morphed shape has reached (px). It only grows, in steps: a new
     * margin records the layers again, which a swelling shape mustn't do every frame.
     */
    private fun morphRoom(): Int {
        if (!morphed) return 0
        val past =
            max(
                node.measuredWidth * (morphX - 1f) / 2f + abs(morphDx),
                node.measuredHeight * (morphY - 1f) / 2f + abs(morphDy),
            )
        val step = MORPH_STEP * density
        // One step from the start: most morphs stay within it.
        val room = (ceil(max(1f, past / step)) * step).toInt()
        if (room > morphRoom) morphRoom = room
        return morphRoom
    }

    /** Clear glass shows the glass beneath it as it is, not as frost. */
    private val seesGlass: Boolean
        get() = edge == EDGE_NONE && style.blur.value <= 0f

    private val scatters: Boolean
        get() = edge == EDGE_NONE && style.diffusion > 0f && style.diffusionRadius.value > 0f

    private val bendsOutward: Boolean
        get() = !isGroup && style.refraction == crow.ui.GlassRefraction.Outward

    private var backdrop: Any? = null // RenderNode, typed loosely so old ART never resolves it here
    private var content: Any? = null
    private var blurred: Any? =
        null // the small layer holding the downscaled, blurred backdrop (regular and frosted glass)
    private var haze: Any? = null // the small layer holding the widely scattered backdrop
    private var contentScale = -1f

    /** Backing blur layer identity for headless checks without a hardware canvas. */
    internal val blurLayer: Any?
        get() = blurred

    @TargetApi(31)
    private fun backdropNode(): RenderNode =
        (backdrop as RenderNode?) ?: RenderNode("crow-glass-backdrop").also { backdrop = it }

    // RuntimeShaders (typed Any? so this class loads below API 33), each compiled at most once per
    // surface: a press or a second shape switches between them, and keeping both means a tap and
    // release reuse them instead of compiling two shaders on the UI thread once the prewarmed ones
    // run out.
    private var shader: Any? = null
    private var singleShader: Any? = null
    private val shadows =
        ArrayList<Any>(1) // the RenderNode of the shapes' one shadow, when there is one
    private var contentW = -1
    private var contentH = -1
    var margin = 0
        private set

    /**
     * The lens layer's own padding (Android 13+, not an edge): room for swelling, a lens reaching
     * past the far side and an arrow, never the blur's. The backdrop and the blur need [margin]
     * (they sample past the edge); the lens samples inward only, so its offscreen layer is the
     * shapes plus this. A bar padded by its blur radius was ~1.6x the pixels, a small round button
     * ~2.2x, filled every frame (docs/benchmarks/GLASS.md).
     */
    private var lensMargin = 0
    private var contentShift = -1

    /** How far the lens layer's origin sits inside the padded one (the shader's coordinates). */
    val lensShift: Int
        get() = margin - lensMargin

    /** The lens layer's size in px as last recorded (-1 before the first): for tests. */
    val lensLayerWidth: Int
        get() = contentW

    val lensLayerHeight: Int
        get() = contentH

    private var effectDirty = true
    private val at = FloatArray(2)
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    /**
     * Asks for the luminance of what's beneath this surface (sampled by the window's
     * [GlassToneSampler]).
     */
    var tone: crow.ui.GlassTone? = null

    /**
     * The tones to sample around this surface: its own, or its members' (a member's region is its
     * shape), each with its rectangle in the host's coordinates.
     */
    inline fun forEachToneRect(block: (crow.ui.GlassTone, Float, Float, Float, Float) -> Unit) {
        if (!positionInRoot(rootScratch)) return
        val x = rootScratch[0]
        val y = rootScratch[1]
        val t = tone
        if (t != null) {
            block(
                t,
                x + node.glassLeft,
                y + node.glassTop,
                x + node.glassRight,
                y + node.glassBottom,
            )
        }
        if (!isGroup) return
        for (s in shapes) {
            val mt = s.member?.tone ?: continue
            if (s.ghost) continue
            val l = x + s.x.value - margin
            val tp = y + s.y.value - margin
            block(mt, l, tp, l + s.w.value, tp + s.h.value)
        }
    }

    val rootScratch = FloatArray(2)

    /**
     * Where the node is drawn in the host (offsets, layer translations, scrolls), or false if
     * detached.
     */
    fun positionInRoot(out: FloatArray): Boolean {
        var x = 0f
        var y = 0f
        var n: LNode = node
        while (true) {
            if (n.isHidden || n.isDormant || n.isUnplaced || n.isLayerInvisible) return false
            val p = n.parent
            if (p == null) {
                if (n.host == null) return false
                out[0] = x + n.x
                out[1] = y + n.y
                return true
            }
            x += n.x + n.offsetX + n.layerTranslationX
            y += n.y + n.offsetY + n.layerTranslationY
            if (p.offsetsChildrenX) x -= p.childScrollOffsetX
            if (p.offsetsChildrenY) y -= p.scrollY
            n = p
        }
    }

    /**
     * The shapes this surface draws: its own (single), or its members' and their ghosts (group).
     */
    val shapes = ArrayList<GlassShape>(4)
    private val own: GlassShape? = if (isGroup) null else GlassShape(null, id).also { shapes += it }

    // Touch (padded local px) and the press, on springs.
    private var touchX = 0f
    private var touchY = 0f
    private var downX = 0f
    private var downY = 0f
    private var pressed: GlassShape? = null
    private val highlight = GlassSpring(0f)
    private val press = GlassSpring(0f)
    private val pullX = GlassSpring(0f)
    private val pullY = GlassSpring(0f)
    private var lightAngle = Float.NaN

    /**
     * A group draws its members in one pass where the platform runs shaders; below that they draw
     * themselves.
     */
    private val groupMerges: Boolean
        get() = Build.VERSION.SDK_INT >= 33

    /** A member its group draws (the shader path) draws nothing itself. */
    val drawnByGroup: Boolean
        get() = group != null && groupMerges

    /** Whether this surface or one of its members asked for its tone. */
    fun wantsTone(): Boolean = tone != null || (isGroup && shapes.any { it.member?.tone != null })

    /** Whether touches swell this surface (a member's go to its group when the group draws it). */
    val wantsTouch: Boolean
        get() = !drawnByGroup && style.interactive

    fun addMember(member: GlassSurface) {
        // A member with the id of one that just left grows out of its ghost.
        val ghost = shapes.firstOrNull { it.ghost && it.id != null && it.id == member.id }
        val s = GlassShape(member, member.id)
        if (ghost != null) {
            s.copyFrom(ghost)
            shapes[shapes.indexOf(ghost)] = s
        } else {
            shapes += s
        }
        node.invalidateDraw()
    }

    fun removeMember(member: GlassSurface) {
        val i = shapes.indexOfFirst { it.member === member }
        if (i < 0) return
        val s = shapes[i]
        // It shrinks into its center and is dropped once gone.
        val ghost = GlassShape(null, s.id)
        ghost.ghost = true
        ghost.copyFrom(s)
        ghost.setTarget(
            s.x.value + s.w.value / 2f,
            s.y.value + s.h.value / 2f,
            0f,
            0f,
            snap = false,
        )
        shapes[i] = ghost
        if (pressed === s) pressed = null
        node.invalidateDraw()
    }

    // --- Touch -------------------------------------------------------------------------------

    fun touchDown(x: Float, y: Float) {
        val px = x + margin
        val py = y + margin
        touchX = px
        touchY = py
        downX = px
        downY = py
        pressed = shapes.lastOrNull { !it.ghost && it.contains(px, py) }
        // A shape the app morphs shows the touch itself: no swell, no glow.
        if ((pressed?.member ?: this).morphed) return
        highlight.target = 1f
        press.target = 1f
    }

    fun touchMove(x: Float, y: Float) {
        touchX = x + margin
        touchY = y + margin
        // Pulled toward a dragging finger, elastically: the further, the less it gives.
        val maxPull = 8f * density
        pullX.target = maxPull * tanh((touchX - downX) / (60f * density))
        pullY.target = maxPull * tanh((touchY - downY) / (60f * density))
    }

    fun touchUp() {
        highlight.target = 0f
        press.target = 0f
        pullX.target = 0f
        pullY.target = 0f
    }

    private fun tanh(v: Float): Float {
        val e = exp(2f * v.coerceIn(-6f, 6f))
        return (e - 1f) / (e + 1f)
    }

    // --- Per frame ---------------------------------------------------------------------------

    /**
     * Before each frame (hardware path): the backdrop, the shapes' targets and springs, and the
     * effect's uniforms. Returns whether anything is still moving (another frame is needed).
     */
    @TargetApi(31) private var active = false
    private var recordedGeneration = -1L
    private var recordedStructGen = -1L
    private var recordedGx = Float.NaN
    private var recordedGy = Float.NaN
    private var recordedUntil: LNode? = null // where the recorded picture ends
    private var backdropDrewInline = true
    private var recordedW = -1
    private var recordedH = -1
    private var recordedMargin = -1
    private var shadowsDirty = true

    /**
     * A frame's first pass, for every surface before any backdrop is recorded (a backdrop that
     * replays another surface as frost needs that surface's shapes for this frame): where the
     * shapes are, one spring step, the light. Returns whether anything is still moving.
     */
    fun prepare(dt: Float, light: Float): Boolean {
        val w = node.measuredWidth
        val h = node.measuredHeight
        val wasActive = active
        active =
            !drawnByGroup && w > 0 && h > 0 && node.visibleRoot(includeMargins = true)?.host != null
        if (!active) return false
        if (!wasActive) {
            // Waking from dormant/hidden: HWUI may have discarded offscreen RenderNode display
            // lists
            // and compositing layers while off-tree. Force a clean re-record of backdrop, blur,
            // effect,
            // and shadow so glass never samples stale/freed GPU textures after a tab switch.
            recordedGeneration = -1L
            recordedStructGen = -1L
            backdropDrewInline = true
            contentW = -1
            effectDirty = true
            shadowsDirty = true
            blurred = null
            haze = null
            kept = null
            shadowNode = null
            shadows.clear()
            node.invalidateDraw()
        }
        val wasFrost = frostOnly
        frostOnly = scaledOnTheWay()
        if (frostOnly != wasFrost) node.invalidateDraw()
        // The arrow first: it sets the inset the shape is placed with.
        var arrowChanged = false
        val a = arrowSource?.invoke()
        if (a == null) {
            if (hasArrow) {
                hasArrow = false
                arrowChanged = true
            }
        } else if (!hasArrow || !a.contentEquals(arrow)) {
            a.copyInto(arrow)
            hasArrow = true
            arrowChanged = true
        }
        margin = computeMargin(w, h) // after the arrow: it may reach out of the node
        lensMargin =
            if (edge != EDGE_NONE || Build.VERSION.SDK_INT < 33) margin else computeLensMargin(w, h)
        var shapeMoving = updateShapes(w, h, dt) or arrowChanged
        shapeMoving = press.step(dt) or shapeMoving
        shapeMoving = pullX.step(dt, 300f, 0.6f) or shapeMoving
        shapeMoving = pullY.step(dt, 300f, 0.6f) or shapeMoving
        // The finger's glow only changes the effect: not the shadow, not the tone.
        val glowMoving = highlight.step(dt, 300f, 0.9f)
        if (edge == EDGE_NONE) {
            val angle = style.lightAngle + light
            if (angle != lightAngle) {
                lightAngle = angle
                effectDirty = true
            }
        }
        if (shapeMoving || morphDirty) {
            morphDirty = false // the app's animation asks for its own frames
            effectDirty = true
            shadowsDirty = true
            moved = true
            // Android 12 draws the tint and the rim in the node's own recording.
            if (Build.VERSION.SDK_INT < 33) node.invalidateDraw()
        }
        if (glowMoving) effectDirty = true
        return shapeMoving || glowMoving
    }

    /**
     * A balloon's arrow (node px: base start, base end, tip, tip radius), read each frame; the
     * glass and its shadow join it to the shape as one rounded triangle.
     */
    var arrowSource: (() -> FloatArray?)? = null

    /**
     * How far the surface's own shape is inset from the node (a balloon's body: room for its
     * arrow).
     */
    var inset: Float = 0f
    val arrow = FloatArray(7)
    var hasArrow = false
        private set

    /** Whether this frame moved the shapes (what the tone sampler cares about). */
    internal var moved = false
        private set

    /** What the backdrop covers in the root (left, top, right, bottom). */
    internal val backdropRegion = FloatArray(4)

    /** Where a change of this glass or its shadow shows: what it covers and covered last frame. */
    internal val changedRegion = FloatArray(4)
    private val coveredRegion = FloatArray(4)
    private var covers = false

    /** What is beneath, as of this frame. */
    internal val beneath = GlassBeneath()
    private var veilTint = IntArray(2)
    private var veilCount = 0

    /** What a change has to overlap to show: the backdrop, and all of the picture kept of it. */
    internal val watchedRegion = FloatArray(4)

    /** Whether the glass itself shows something else than last frame, changes beneath it aside. */
    internal var looksDifferent = false
        private set

    /**
     * Updates the regions and [beneath], between a frame's [prepare] and [render]; false while it
     * isn't drawn.
     */
    fun updateRegions(): Boolean {
        areRegionsNew = true
        val covered = covers
        coveredRegion.copyInto(changedRegion)
        covers = active && positionInRoot(rootScratch)
        looksDifferent = covers != covered
        if (!covers) return false
        val r = backdropRegion
        val x = rootScratch[0] - margin
        val y = rootScratch[1] - margin
        if (x != r[0] || y != r[1]) looksDifferent = true
        r[0] = x
        r[1] = y
        r[2] = rootScratch[0] + node.measuredWidth + margin
        r[3] = rootScratch[1] + node.measuredHeight + margin
        val reach = shadowReach()
        for (k in 0 until 4) {
            coveredRegion[k] = if (k < 2) r[k] - reach else r[k] + reach
            val now = coveredRegion[k]
            val was = if (covered) changedRegion[k] else now
            changedRegion[k] = if (k < 2) min(was, now) else max(was, now)
            val kept = if (isWide) picture[k] else r[k]
            watchedRegion[k] = if (k < 2) min(kept, r[k]) else max(kept, r[k])
        }
        beneath.find(node, canVeil = GlassEffects.blurScale(style, density) > 0f)
        val veils = beneath.veils
        if (veilTint.size < veils.size) veilTint = IntArray(veils.size)
        if (veilCount != veils.size) areVeilsNew = true
        veilCount = veils.size
        for (i in veils.indices) {
            val color = veils[i].veilColor()
            if (veilTint[i] != color) areVeilsNew = true
            veilTint[i] = color
        }
        if (areVeilsNew) looksDifferent = true
        return true
    }

    private var areVeilsNew = false
    private var areRegionsNew = false

    /**
     * How far the shadow reaches past the margin, at most (see [GlassEffects.setShadowUniforms]).
     */
    private fun shadowReach(): Float {
        val spec = style.shadow ?: return 0f
        // Android 12 has the platform's shadow, which falls by where the glass is in the window.
        if (Build.VERSION.SDK_INT < 33) return Float.POSITIVE_INFINITY
        return max(1f, spec.elevation.value * density * 1.4f) +
            spec.elevation.value * density * 0.4f
    }

    private var ownChanged = false

    /** Whether the last rendered frame moved the shapes (the tone is read once they rest). */
    internal var shapesMovedLast = false
        private set

    /**
     * The second pass: records the backdrop only when the tree's content changed since the last one
     * ([generation]), or the glass moved over it or changed its size (never for the light or a
     * highlight alone), then the effect and the shadow if they changed. When every sibling drawn
     * into the backdrop is already a hardware layer and only layers updated ([structGen] unchanged
     * and the surface did not move), HWUI picks up the updated layer display lists by reference
     * without re-recording the backdrop. None of that if nothing that changed [isSeen] through this
     * glass. Returns whether what's beneath or the shapes changed.
     */
    fun render(
        generation: Long,
        structGen: Long = generation,
        isSeen: Boolean = true,
    ): Boolean {
        if (!active) return false
        val shapesMoved = moved
        moved = false
        shapesMovedLast = shapesMoved
        if (frostOnly) {
            recordedGeneration = -1L // whatever changes meanwhile isn't followed
            return shapesMoved // drawn as frost: no backdrop, effect or shadow to keep
        }
        if (!isSeen && recordedGeneration >= 0L) {
            recordedGeneration = generation
        }
        val w = node.measuredWidth
        val h = node.measuredHeight
        if (!areRegionsNew) updateRegions() // rendered by itself, without the registry's passes
        areRegionsNew = false
        val isResized = w != recordedW || h != recordedH || margin != recordedMargin
        if (isResized) shadowsDirty = true
        val bdMissing = (backdrop as RenderNode?)?.hasDisplayList() != true
        val isCutElsewhere = recordedUntil !== (beneath.until ?: node)
        val isChanged = generation != recordedGeneration || isCutElsewhere || bdMissing
        val hasMoved =
            !positionInRoot(rootScratch) ||
                rootScratch[0] != recordedGx ||
                rootScratch[1] != recordedGy
        val wasWide = isWide
        chooseWidth(isChanged, hasMoved)
        val needsRecord =
            isCutElsewhere ||
                bdMissing ||
                isWide != wasWide ||
                (isChanged && (backdropDrewInline || structGen != recordedStructGen)) ||
                (if (isWide) !holdsBackdrop() else isResized || hasMoved)
        if (needsRecord) {
            recordBackdrop(w, h)
            recordedStructGen = structGen
        }
        recordedW = w
        recordedH = h
        recordedMargin = margin
        recordedGx = rootScratch[0]
        recordedGy = rootScratch[1]
        recordedGeneration = generation
        isPictureNew = needsRecord || isChanged
        val contentChanged = isPictureNew || hasMoved || areVeilsNew
        updateContent(w, h)
        if (contentChanged) repaintWhole()
        if (effectDirty) {
            effectDirty = false
            applyEffect()
        }
        if (
            (shadowNode as RenderNode?)?.hasDisplayList() == false ||
                shadows.any { !(it as RenderNode).hasDisplayList() }
        ) {
            shadowsDirty = true
        }
        // While the shadow changes on every frame a layer for it is only a detour, and a new one
        // for each size it goes through.
        keepShadow(!(shadowsDirty && wereShadowsDirty))
        wereShadowsDirty = shadowsDirty
        if (shadowsDirty) {
            shadowsDirty = false
            updateShadows()
        }
        return contentChanged || shapesMoved
    }

    /** Whether the last frame blurred the picture again, rather than keep or shift it. */
    internal var isPictureNew = true
        private set

    /**
     * Glass that moves over a still page (a sheet on its way up) shows the same picture, only
     * another part of it: blurred once for as far as the glass can get, it just slides along after.
     */
    internal var isWide = false
        private set

    /** What the recorded picture covers in the root (left, top, right, bottom). */
    internal val picture = FloatArray(4)
    private var isWideAcross = false
    private var isWideDown = false
    private var stillFrames = 0
    private var wideAfter = 1

    private fun chooseWidth(isChanged: Boolean, hasMoved: Boolean) {
        if (isChanged) {
            // The page lives: each of its frames would blur the whole window for nothing.
            if (isWide && stillFrames < WIDE_PATIENCE) {
                isWide = false
                wideAfter = WIDE_PATIENCE
            }
            stillFrames = 0
            if (!isWide) return
        } else stillFrames++
        if (GlassEffects.blurScale(style, density) <= 0f) isWide = false
        else if (!hasMoved) return
        else if (!isWide) {
            if (stillFrames < wideAfter) return
            isWideAcross = false
            isWideDown = false
            isWide = true
        }
        if (!isWide) return
        if (rootScratch[0] != recordedGx) isWideAcross = true
        if (rootScratch[1] != recordedGy) isWideDown = true
    }

    /** Whether the wide picture has all that shows through the glass where it is now. */
    private fun holdsBackdrop(): Boolean {
        val n = needed
        wideRegion(n)
        for (k in 0 until 4) if (if (k < 2) picture[k] > n[k] else picture[k] < n[k]) return false
        return true
    }

    private val needed = FloatArray(4)

    /** The glass's backdrop, and the whole window the way it moves. */
    private fun wideRegion(out: FloatArray) {
        var root = node
        while (true) root = root.parent ?: break
        val m = margin
        val r = backdropRegion
        out[0] = if (isWideAcross) -m.toFloat() else floor(r[0])
        out[1] = if (isWideDown) -m.toFloat() else floor(r[1])
        out[2] = if (isWideAcross) (root.measuredWidth + m).toFloat() else ceil(r[2])
        out[3] = if (isWideDown) (root.measuredHeight + m).toFloat() else ceil(r[3])
    }

    /**
     * Drawn as frost while it or an ancestor is scaled (a zoom transition, a dialog scaling in):
     * the backdrop is recorded unscaled and would tear against scaled glass (Gemini's v3 review).
     * An ancestor's alpha keeps live glass: frost would flash through every fade.
     */
    private var frostOnly = false

    private fun scaledOnTheWay(): Boolean {
        var n: LNode? = node
        while (n != null) {
            if (n.hasLayerScale) return true
            n = n.parent
        }
        return false
    }

    /** Whether something that changed before this frame shows through the glass. */
    internal var isSeen = true

    internal var isInOverlay = false

    /** Whether the surface took part in the last frame (visible, attached and inside its host). */
    internal val isActive: Boolean
        get() = active

    private fun computeMargin(w: Int, h: Int): Int {
        // The backdrop and the blur sample past the edge by the blur's radius.
        // The scattered light comes from further out: a bright thing nearing the glass already
        // glows
        // in it. That room is only ever drawn at the haze's low resolution.
        val wide =
            if (scatters) max(style.blur.value, style.diffusionRadius.value) else style.blur.value
        val blur = ceil(wide * density).toInt()
        return max(blur + arrowTip(w, h) + 1, computeLensMargin(w, h))
    }

    /** [margin] without the blur: what the lens itself can reach outside the node. */
    private fun computeLensMargin(w: Int, h: Int): Int {
        // Interactive shapes swell up to 5% total (2.5% per side) and pull up to 8 dp under the
        // finger.
        val swell = if (style.interactive) (max(w, h) * 0.025f + 8f * density).toInt() else 0
        // The app's own morph, of this shape or a group's largest.
        var morph = 0
        for (i in shapes.indices) morph = max(morph, (shapes[i].member ?: this).morphRoom())
        val amount = style.refractionAmount.value * density
        val reach =
            // A lip samples past the edge by its strength, the blue fringe furthest.
            if (bendsOutward) ceil(amount * (1f + 3f * style.dispersion)).toInt()
            // A lens stronger than the surface is wide can pull from past its far edge.
            else max(0f, amount - min(w, h)).toInt()
        return max(swell, morph + reach) + arrowTip(w, h) + 1
    }

    /** How far a balloon's arrow reaches out of the node: kept inside the drawn area. */
    private fun arrowTip(w: Int, h: Int): Int =
        if (!hasArrow) 0
        else
            ceil(max(max(-arrow[4], arrow[4] - w), max(-arrow[5], arrow[5] - h)) + arrow[6])
                .toInt()
                .coerceAtLeast(0)

    /** Where each shape should be, and one spring step toward it. */
    private fun updateShapes(w: Int, h: Int, dt: Float): Boolean {
        val m = margin.toFloat()
        if (own != null) {
            val ml = node.glassLeft.toFloat()
            val mt = node.glassTop.toFloat()
            val bw = (node.glassRight - node.glassLeft).coerceAtLeast(0).toFloat()
            val bh = (node.glassBottom - node.glassTop).coerceAtLeast(0).toFloat()
            val i = inset
            val tx = m + ml + i
            val ty = m + mt + i
            val tw = (bw - 2f * i).coerceAtLeast(0f)
            val th = (bh - 2f * i).coerceAtLeast(0f)
            // Snapped, not sprung: a change (a new size, a balloon's inset) is reported as movement
            // so the effect and the shadow follow it.
            val changed =
                own.x.value != tx || own.y.value != ty || own.w.value != tw || own.h.value != th
            own.setTarget(tx, ty, tw, th, snap = true)
            resolveRadii(shape, tw, th, own.radii)
            if (changed) ownChanged = true
        } else {
            for (s in shapes) {
                val member = s.member ?: continue
                val mn = member.node
                val ml = mn.glassLeft.toFloat()
                val mt = mn.glassTop.toFloat()
                val bw = (mn.glassRight - mn.glassLeft).coerceAtLeast(0).toFloat()
                val bh = (mn.glassBottom - mn.glassTop).coerceAtLeast(0).toFloat()
                if (isConcealedWithin(mn, node)) {
                    // Something else stands exactly where it was: it goes and comes back at once.
                    if (s.placed) ownChanged = true
                    s.setTarget(s.x.value, s.y.value, 0f, 0f, snap = true)
                    s.placed = false // so it snaps to its place when it comes back
                    continue
                }
                if (
                    bw <= 0f ||
                        bh <= 0f ||
                        mn.isHidden ||
                        mn.isDormant ||
                        mn.isUnplaced ||
                        !positionIn(mn, node, at)
                ) {
                    s.setTarget(
                        s.x.value + s.w.value / 2f,
                        s.y.value + s.h.value / 2f,
                        0f,
                        0f,
                        snap = false,
                    )
                    continue
                }
                s.setTarget(m + at[0] + ml, m + at[1] + mt, bw, bh, snap = false)
                resolveRadii(member.shape, bw, bh, s.radii)
            }
        }
        var moving = ownChanged
        ownChanged = false
        val it = shapes.iterator()
        while (it.hasNext()) {
            val s = it.next()
            if (s.step(dt)) moving = true
            if (s.ghost && s.w.value < 0.5f && s.h.value < 0.5f) it.remove()
        }
        return moving
    }

    private fun isConcealedWithin(child: LNode, ancestor: LNode): Boolean {
        var n: LNode? = child
        while (n != null && n !== ancestor) {
            if (n.isConcealed) return true
            n = n.parent
        }
        return false
    }

    /**
     * [child]'s top-left in [ancestor]'s coordinates, as drawn (offsets, layer translations,
     * scrolls).
     */
    private fun positionIn(child: LNode, ancestor: LNode, out: FloatArray): Boolean {
        var x = 0f
        var y = 0f
        var n: LNode = child
        while (n !== ancestor) {
            if (n.isHidden || n.isDormant || n.isUnplaced || n.isLayerInvisible) return false
            val p = n.parent ?: return false
            x += n.x + n.offsetX + n.layerTranslationX
            y += n.y + n.offsetY + n.layerTranslationY
            if (p.offsetsChildrenX) x -= p.childScrollOffsetX
            if (p.offsetsChildrenY) y -= p.scrollY
            n = p
        }
        out[0] = x
        out[1] = y
        return true
    }

    /**
     * Corner radii (px, TL TR BR BL), clamped to the size; continuous corners need a little more
     * radius.
     */
    private fun resolveRadii(s: Shape, w: Float, h: Float, out: FloatArray) {
        val max = min(w, h) / 2f
        val k = if (style.continuousCorners) CONTINUOUS_RADIUS else 1f
        when (s) {
            Shape.Rectangle -> out.fill(0f)
            Shape.Circle -> out.fill(max)
            is Shape.Rounded -> {
                val rtl = node.effectiveRtl()
                out[0] = min((if (rtl) s.topEnd else s.topStart) * density * k, max)
                out[1] = min((if (rtl) s.topStart else s.topEnd) * density * k, max)
                out[2] = min((if (rtl) s.bottomStart else s.bottomEnd) * density * k, max)
                out[3] = min((if (rtl) s.bottomEnd else s.bottomStart) * density * k, max)
            }
        }
    }

    @TargetApi(31)
    private fun recordBackdrop(w: Int, h: Int) {
        val m = margin
        val r = picture
        if (isWide) wideRegion(r)
        else {
            r[0] = rootScratch[0] - m
            r[1] = rootScratch[1] - m
            r[2] = r[0] + w + 2 * m
            r[3] = r[1] + h + 2 * m
        }
        val width = if (isWide) (r[2] - r[0]).toInt() else w + 2 * m
        val height = if (isWide) (r[3] - r[1]).toInt() else h + 2 * m
        val until = beneath.until ?: node
        val outerReach = DrawReach.current
        DrawReach.current = null // what's beneath isn't this recording's drawing
        val bd = backdropNode()
        bd.setPosition(0, 0, width, height)
        val canvas = bd.beginRecording()
        replayingBackdrop = true
        replayingLive = seesGlass
        try {
            val base = canvas.save()
            canvas.clipRect(0, 0, width, height)
            canvas.translate(-r[0], -r[1])
            backdropDrewInline = drawBefore(until, canvas, r)
            canvas.restoreToCount(base)
        } finally {
            replayingBackdrop = false
            replayingLive = false
            DrawReach.current = outerReach
            bd.endRecording()
        }
        recordedUntil = until
    }

    /**
     * Draws all that is painted before [until], in root coordinates and as far as [region] shows
     * it. Returns whether any of it was drawn inline rather than by reference to its layer.
     */
    internal fun drawBefore(until: LNode, canvas: Canvas, region: FloatArray): Boolean {
        val chain = pathScratch
        chain.clear()
        var n: LNode? = until
        while (n != null) {
            chain.add(n)
            n = n.parent
        }
        val root = chain.last()
        var ox = root.x.toFloat()
        var oy = root.y.toFloat()
        var drewInline = false
        var ancestorHasLayer = false
        try {
            for (i in chain.size - 1 downTo 1) {
                val p = chain[i]
                val c = chain[i - 1]
                // drawBeneathChild paints each ancestor's own background/drawings inline onto the
                // backdrop canvas; if that ancestor (or one above it) owns a hardware layer, its
                // draw invalidations route through hostInvalidateLayers without bumping structGen.
                if (p.extOrNull?.layer != null) ancestorHasLayer = true
                val r = region
                if (
                    p.drawBeneathChild(canvas, ox, oy, c, at, r[0], r[1], r[2], r[3]) ||
                        ancestorHasLayer
                )
                    drewInline = true
                ox = at[0] + c.offsetX + c.layerTranslationX
                oy = at[1] + c.offsetY + c.layerTranslationY
            }
        } finally {
            chain.clear()
        }
        return drewInline
    }

    /**
     * The content the effect runs on: the backdrop itself (no blur, full resolution: clear glass
     * and lenses), or the backdrop blurred at a fraction of its resolution in a small layer and
     * scaled back up (regular and frosted glass: a blurred image loses nothing at low resolution,
     * and the blur costs a quarter to a sixteenth as much). The lens then runs at full resolution
     * on top, so edges, the rim and refraction stay sharp.
     */
    @TargetApi(31)
    private fun updateContent(w: Int, h: Int) {
        val m = margin
        val bd = backdrop as RenderNode? ?: return
        val cn = (content as RenderNode?) ?: RenderNode("crow-glass").also { content = it }
        val scale = GlassEffects.blurScale(style, density)
        val bw = w + 2 * m
        val bh = h + 2 * m
        // The lens layer: the shapes plus their own padding, inside the backdrop's.
        val lm = lensMargin
        val shift = m - lm
        val cw = w + 2 * lm
        val ch = drawnHeight(h + 2 * lm, shift)
        // The blur reads as far below the lens as it does on the other sides.
        val sh = min(bh, ch + 2 * shift)
        val blurMissing = scale > 0f && (blurred as RenderNode?)?.hasDisplayList() != true
        val hazeMissing = scatters && (haze as RenderNode?)?.hasDisplayList() != true
        val pw = if (isWide) (picture[2] - picture[0]).toInt() else bw
        val ph = if (isWide) (picture[3] - picture[1]).toInt() else sh
        // Where the picture is in this layer: the glass slides over a wide one.
        val px = if (isWide) picture[0] - (recordedGx - m) else 0f
        val py = if (isWide) picture[1] - (recordedGy - m) else 0f
        val isPlacedAnew =
            contentW != cw || contentH != ch || contentShift != shift || !cn.hasDisplayList()
        val isBlurredAnew =
            contentW < 0 ||
                contentScale != scale ||
                blurredW != pw ||
                blurredH != ph ||
                blurMissing ||
                hazeMissing ||
                isWide != (kept != null) ||
                (kept as RenderNode?)?.hasDisplayList() == false
        if (!isPlacedAnew && !isBlurredAnew && !areVeilsNew && contentX == px && contentY == py)
            return
        areVeilsNew = false
        if (isBlurredAnew) {
            if (scale > 0f) recordBlur(bd, pw, ph, scale) else blurred = null
            if (scatters) recordHaze(bd, pw, ph) else haze = null
            if (isWide) recordKept(scale) else kept = null
        }
        contentW = cw
        contentH = ch
        contentShift = shift
        contentScale = scale
        contentX = px
        contentY = py
        blurredW = pw
        blurredH = ph
        cn.setPosition(0, 0, cw, ch)
        val rec = cn.beginRecording()
        val base = rec.save()
        rec.translate(px - shift, py - shift)
        val small = (kept ?: blurred) as RenderNode?
        if (small != null) {
            val unscaled = rec.save()
            rec.scale(1f / scale, 1f / scale)
            rec.drawRenderNode(small)
            rec.restoreToCount(unscaled)
        } else rec.drawRenderNode(bd)
        val scattered = haze as RenderNode?
        if (scattered != null && kept == null) {
            rec.scale(1f / HAZE_SCALE, 1f / HAZE_SCALE)
            rec.drawRenderNode(scattered)
        }
        rec.restoreToCount(base)
        // Where the picture is clear, so was the page under the veil: it stays clear.
        for (i in veilCount - 1 downTo 0) rec.drawColor(veilTint[i], BlendMode.SRC_ATOP)
        cn.endRecording()
        if (isPlacedAnew) {
            effectDirty = true
            node.invalidateDraw() // the node's recording places the content by its margin
        }
    }

    /**
     * The blur and the haze as one finished picture, for glass that slides over it. The renderer
     * keeps the result of a blur only as long as the same part of it shows, so sliding would blur
     * again on every frame; a plain layer it just draws from.
     */
    @TargetApi(31)
    private fun recordKept(scale: Float) {
        val small = blurred as RenderNode
        val layer = (kept as RenderNode?) ?: RenderNode("crow-glass-kept").also { kept = it }
        layer.setUseCompositingLayer(true, null)
        layer.setPosition(0, 0, small.width, small.height)
        val rec = layer.beginRecording()
        rec.drawRenderNode(small)
        (haze as RenderNode?)?.let {
            rec.scale(scale / HAZE_SCALE, scale / HAZE_SCALE)
            rec.drawRenderNode(it)
        }
        layer.endRecording()
    }

    private var kept: Any? = null // RenderNode, while the picture is wide

    private var contentX = 0f
    private var contentY = 0f
    private var blurredW = -1
    private var blurredH = -1

    /**
     * The backdrop [bd], drawn at [scale] and blurred at that size. No layer around it: a wrapper
     * costs a render pass and saves nothing (docs/benchmarks/GLASS.md).
     */
    @TargetApi(31)
    private fun recordBlur(bd: RenderNode, w: Int, h: Int, scale: Float) {
        val small = (blurred as RenderNode?) ?: RenderNode("crow-glass-blur").also { blurred = it }
        small.setPosition(0, 0, ceil(w * scale).toInt(), ceil(h * scale).toInt())
        small.setRenderEffect(GlassEffects.blur(style, density, scale))
        val sr = small.beginRecording()
        sr.scale(scale, scale)
        sr.drawRenderNode(bd)
        small.endRecording()
    }

    /**
     * How tall the lens layer has to be of its [full] height: down to the lowest shape as it is
     * drawn now. A sheet at half height is a tall node whose shape the app draws shorter
     * ([morphTo]); without this every frame of its drag would blur and bend the part below the
     * window too. In steps, because each new size allocates the layers again.
     */
    private fun drawnHeight(full: Int, shift: Int): Int {
        if (edge != EDGE_NONE) return full
        var bottom = 0f
        for (i in shapes.indices) {
            val r = swelled(shapes[i])
            bottom = max(bottom, r[1] + r[3])
        }
        return layerHeight(bottom - shift + lensMargin, full)
    }

    /**
     * The backdrop scattered wide ([GlassStyle.diffusion]), in its own small layer: an eighth of
     * the resolution loses nothing under a blur this wide and costs next to nothing. Drawn over the
     * sharper picture, its opacity is how much of the light scatters.
     */
    @TargetApi(31)
    private fun recordHaze(bd: RenderNode, w: Int, h: Int) {
        val layer = (haze as RenderNode?) ?: RenderNode("crow-glass-haze").also { haze = it }
        val sw = ceil(w * HAZE_SCALE).toInt()
        val sh = ceil(h * HAZE_SCALE).toInt()
        layer.setPosition(0, 0, sw, sh)
        val radius = max(0.5f, style.diffusionRadius.value * density * HAZE_SCALE)
        layer.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP))
        layer.setAlpha(style.diffusion.coerceIn(0f, 1f))
        layer.beginRecording().apply {
            scale(HAZE_SCALE, HAZE_SCALE)
            drawRenderNode(bd)
        }
        layer.endRecording()
    }

    /**
     * Whether the Android 13+ lens pass selects [GlassShaders.LiquidSingle] over
     * [GlassShaders.Liquid].
     */
    internal fun shouldUseSingleShader(): Boolean =
        shapes.size == 1 &&
            !bendsOutward &&
            !hasArrow &&
            style.dispersion <= 0f &&
            highlight.value <= 0.001f &&
            !shapes[0].ghost

    /** Last shader variant selected by [applyEffect] (`true` = single, `false` = full). */
    internal var selectedSingleShader: Boolean = false
        private set

    @TargetApi(31)
    private fun applyEffect() {
        val cn = content as RenderNode? ?: return
        if (edge != EDGE_NONE) {
            // The blur is in the content's small layer; here only the mask: fully blurred over the
            // half at the edge, fading to nothing across the other half (no lens).
            cn.setRenderEffect(
                GlassEffects.edgeMask(
                    edge == EDGE_TOP,
                    margin.toFloat(),
                    node.measuredHeight.toFloat(),
                )
            )
            cn.setClipToOutline(false)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && bendsOutward) {
            val rs = // only this line writes it, always with a RuntimeShader
                lipShader as RuntimeShader?
                    ?: RuntimeShader(GlassShaders.Lip).also { lipShader = it }
            GlassEffects.setLipUniforms(rs, this, style, density, lightAngle)
            cn.setRenderEffect(GlassEffects.lens(rs))
            cn.setClipToOutline(false)
        } else if (Build.VERSION.SDK_INT >= 33) {
            val useSingle = shouldUseSingleShader()
            // Set before obtaining: host tests can't compile the AGSL, but still read the choice.
            selectedSingleShader = useSingle
            // Safe casts: only this block writes these fields, always with a RuntimeShader.
            val rs =
                if (useSingle) {
                    singleShader as RuntimeShader?
                        ?: GlassShaders.obtainSingle().also { singleShader = it }
                } else {
                    shader as RuntimeShader? ?: GlassShaders.obtain().also { shader = it }
                }
            if (useSingle) {
                GlassEffects.setSingleUniforms(rs, this, style, density, lightAngle, press.value)
            } else {
                GlassEffects.setUniforms(
                    rs,
                    this,
                    style,
                    density,
                    lightAngle,
                    highlight.value,
                    press.value,
                    touchX,
                    touchY,
                )
            }
            cn.setRenderEffect(GlassEffects.lens(rs))
            cn.setClipToOutline(false)
        } else {
            // Android 12: the blurred content with vibrancy, clipped to the shape; tint and rim are
            // drawn over.
            cn.setRenderEffect(GlassEffects.vibrancy(style))
            val s = own ?: return
            val outline = Outline()
            path.reset()
            val r = swelled(s)
            path.addCorners(
                r[0],
                r[1],
                r[0] + r[2],
                r[1] + r[3],
                cornerArray(drawnRadii(s, r[2], r[3]), min(r[2], r[3]) / 2f),
            )
            outline.setPath(path)
            cn.setOutline(outline)
            cn.setClipToOutline(true)
        }
    }

    /**
     * The shadow. Android 13+: one shadow for all the shapes from the same field as the glass (a
     * paint shader drawn beside the effect, matching its squircles and the necks between shapes,
     * with no outline path and no backdrop margin). Android 12, where groups don't merge: the
     * platform's shadow under the surface's one rounded rectangle.
     */
    @TargetApi(31)
    private fun updateShadows() {
        if (edge != EDGE_NONE || style.shadow == null) {
            shadowShader = null
            shadowNode = null
            shadows.clear()
            return
        }
        if (Build.VERSION.SDK_INT >= 33) {
            val rs =
                (shadowShader as RuntimeShader?)
                    ?: GlassShaders.obtainShadow().also { shadowShader = it }
            hasShadow = GlassEffects.setShadowUniforms(rs, this, style, density, shadowBounds)
            // Its own node, re-recorded alone (a paint shader's uniforms are captured when it's
            // recorded): a moving shape doesn't re-record the glass node, nor its backdrop.
            val sn =
                (shadowNode as RenderNode?)
                    ?: GlassEffects.newShadowNode(isShadowKept).also { shadowNode = it }
            // Exactly as big as the shadow: the renderer's damage tracking follows a node's bounds.
            val l = floor(shadowBounds.left)
            val t = floor(shadowBounds.top)
            sn.setPosition(
                0,
                0,
                max(1, ceil(shadowBounds.right - l).toInt()),
                max(1, ceil(shadowBounds.bottom - t).toInt()),
            )
            sn.setTranslationX(l)
            sn.setTranslationY(t)
            val rec = sn.beginRecording()
            if (hasShadow) {
                rec.translate(-l, -t)
                shadowPaint.shader = rs
                drawAround(rec, l, t)
                shadowPaint.shader = null
            }
            sn.endRecording()
            // It moved out of what the node's recording has room for.
            if (hasShadow && !notedShadow.contains(shadowBounds)) node.invalidateDraw()
            return
        }
        val spec = style.shadow ?: return
        val s = own ?: return
        val sh =
            (shadows.firstOrNull() as RenderNode?)
                ?: RenderNode("crow-glass-shadow").also { shadows += it }
        val r = swelled(s)
        val w = max(1f, r[2])
        val h = max(1f, r[3])
        sh.setPosition(0, 0, ceil(w).toInt(), ceil(h).toInt())
        sh.setTranslationX(r[0] - margin)
        sh.setTranslationY(r[1] - margin)
        val outline = Outline()
        outline.alpha = 1f // 0 by default, which casts no shadow
        outline.setRoundRect(
            0,
            0,
            ceil(w).toInt(),
            ceil(h).toInt(),
            drawnRadii(s, w, h).max(),
        )
        sh.setOutline(outline)
        sh.setElevation(spec.elevation.value * density)
        sh.setAmbientShadowColor(spec.color)
        sh.setSpotShadowColor(spec.color)
        // An almost invisible fill: the renderer skips shadows for nodes that draw nothing.
        val rec = sh.beginRecording()
        paint.style = Paint.Style.FILL
        paint.color = 0x01000000
        rec.drawRect(0f, 0f, w, h, paint)
        sh.endRecording()
    }

    /** Whether the shadow has a layer of its own: drawn once, it costs nothing until it changes. */
    internal var isShadowKept = true
        private set

    private var wereShadowsDirty = false

    @TargetApi(31)
    private fun keepShadow(keep: Boolean) {
        if (isShadowKept == keep) return
        isShadowKept = keep
        (shadowNode as RenderNode?)?.setUseCompositingLayer(keep, null)
    }

    /**
     * Draws the shadow in [shadowBounds] ([l], [t] is their corner, in whole pixels), without the
     * middle of a single shape: there is none under the glass, and most of a sheet's is there.
     */
    private fun drawAround(canvas: Canvas, l: Float, t: Float) {
        val b = shadowBounds
        val hole = shadowHole
        if (!findShadowHole(l, t, hole)) {
            canvas.drawRect(b, shadowPaint)
            return
        }
        canvas.drawRect(b.left, b.top, b.right, hole.top, shadowPaint)
        canvas.drawRect(b.left, hole.top, hole.left, hole.bottom, shadowPaint)
        canvas.drawRect(hole.right, hole.top, b.right, hole.bottom, shadowPaint)
        canvas.drawRect(b.left, hole.bottom, b.right, b.bottom, shadowPaint)
    }

    /**
     * The part of a single shape where the shadow is surely nothing, whole pixels away from [l] and
     * [t] so that the pieces around it meet; false if there is none.
     */
    internal fun findShadowHole(l: Float, t: Float, out: android.graphics.RectF): Boolean {
        val s = shapes.singleOrNull()
        if (s == null || hasArrow) return false
        val r = swelled(s)
        // A round corner leaves out 0.293 of its radius on the diagonal, and any other corner less.
        // The shader shades the shape's last pixel, too.
        val inset = drawnRadii(s, r[2], r[3]).max() * 0.3f + 2f
        out.left = ceil(r[0] + inset - l) + l
        out.top = ceil(r[1] + inset - t) + t
        out.right = floor(r[0] + r[2] - inset - l) + l
        out.bottom = floor(r[1] + r[3] - inset - t) + t
        return out.right > out.left && out.bottom > out.top
    }

    private var lipShader: Any? = null // RuntimeShader for outward glass (Android 13+)
    private var shadowShader: Any? = null // RuntimeShader for the shadow (Android 13+)
    private var shadowNode: Any? = null // RenderNode drawing it, in padded coordinates
    private var hasShadow = false
    private val shadowBounds = android.graphics.RectF()
    private val shadowHole = android.graphics.RectF()
    private val shadowPaint = Paint().apply { isAntiAlias = false } // no seams in [drawAround]

    /** The shape as drawn: swollen when pressed and pulled toward a dragging finger. */
    fun swelled(s: GlassShape): FloatArray {
        val out = swellScratch
        var x = s.x.value
        var y = s.y.value
        var w = s.w.value
        var h = s.h.value
        val source = s.member ?: this
        if (source.morphed) {
            val nw = w * source.morphX
            val nh = h * source.morphY
            x += (w - nw) / 2f + source.morphDx
            y += (h - nh) / 2f + source.morphDy
            w = nw
            h = nh
        } else if (s === pressed || (pressed == null && own === s && press.value > 0.001f)) {
            val grow = 1f + 0.05f * press.value
            // Stretched along the drag: longer that way, a little thinner across.
            val sx = 1f + abs(pullX.value) / max(1f, w) * 0.8f
            val sy = 1f + abs(pullY.value) / max(1f, h) * 0.8f
            val nw = w * grow * sx / sqrt(sy)
            val nh = h * grow * sy / sqrt(sx)
            x += (w - nw) / 2f + pullX.value
            y += (h - nh) / 2f + pullY.value
            w = nw
            h = nh
        }
        out[0] = x
        out[1] = y
        out[2] = w
        out[3] = h
        return out
    }

    private val swellScratch = FloatArray(4)

    /**
     * [s]'s corner radii as drawn at [w] by [h] ([swelled]), clamped to that size so a shrinking
     * ghost stays round as it vanishes; a fully rounded shape (circle, capsule) stays fully rounded
     * as it swells and stretches, or the shader would draw it as a squircle (a rounded square). The
     * returned array is shared: read it before the next call.
     */
    fun drawnRadii(s: GlassShape, w: Float, h: Float): FloatArray {
        val out = radiiScratch
        val half = min(w, h) / 2f
        val own = (s.member ?: this).morphRadius
        if (!own.isNaN()) {
            val k = if (style.continuousCorners) CONTINUOUS_RADIUS else 1f
            out.fill(min(max(0f, own) * k, half))
            return out
        }
        val fullHalf = min(s.w.value, s.h.value) / 2f
        for (j in 0 until 4) out[j] =
            if (s.radii[j] >= fullHalf - 0.5f) half else min(s.radii[j], half)
        return out
    }

    private val radiiScratch = FloatArray(4)

    /** The radius (px) of the shape's roundest corner, as the app asked for it. */
    val cornerRadius: Float
        get() {
            val half =
                min(node.glassRight - node.glassLeft, node.glassBottom - node.glassTop)
                    .coerceAtLeast(0) / 2f
            return when (val s = shape) {
                Shape.Rectangle -> 0f
                Shape.Circle -> half
                is Shape.Rounded ->
                    min(
                        max(max(s.topStart, s.topEnd), max(s.bottomStart, s.bottomEnd)) * density,
                        half,
                    )
            }
        }

    // --- Drawing -----------------------------------------------------------------------------

    /** Draws the glass at ([ox], [oy]) in the node's recording, under the node's own children. */
    fun draw(canvas: Canvas, ox: Float, oy: Float, node: LNode) {
        val w = node.measuredWidth
        val h = node.measuredHeight
        if (w <= 0 || h <= 0) return
        if (Build.VERSION.SDK_INT >= 31 && canvas.isHardwareAccelerated) {
            if (drawnByGroup) return
            if (!active && !replayingBackdrop) return
            when {
                // Beneath other glass an edge is its fade alone (no nested blur), so the glass
                // above sees what surrounds it.
                edge != EDGE_NONE ->
                    if (replayingBackdrop) drawEdgeFade(canvas, ox, oy, w.toFloat(), h.toFloat())
                    else drawEdge(canvas, ox, oy, w, h)
                // Beneath clear glass: the glass itself, by reference to what it draws on screen.
                replayingLive && active && !frostOnly -> drawHardware(canvas, ox, oy, w, h)
                replayingBackdrop || frostOnly -> drawFrost(canvas, ox, oy)
                else -> drawHardware(canvas, ox, oy, w, h)
            }
        } else if (edge != EDGE_NONE) {
            drawEdgeFade(canvas, ox, oy, w.toFloat(), h.toFloat())
        } else if (!isGroup) {
            val ml = node.glassLeft.toFloat()
            val mt = node.glassTop.toFloat()
            val bw = (node.glassRight - node.glassLeft).coerceAtLeast(0).toFloat()
            val bh = (node.glassBottom - node.glassTop).coerceAtLeast(0).toFloat()
            if (bw > 0f && bh > 0f) {
                val r = FloatArray(4)
                resolveRadii(shape, bw, bh, r)
                // No frames of its own here: the shape is where the app's morph says.
                val w2 = bw * morphX
                val h2 = bh * morphY
                if (!morphRadius.isNaN()) r.fill(max(0f, morphRadius))
                for (i in r.indices) r[i] = min(r[i], min(w2, h2) / 2f)
                drawTintAndRim(
                    canvas,
                    ox + ml + (bw - w2) / 2f + morphDx,
                    oy + mt + (bh - h2) / 2f + morphDy,
                    w2,
                    h2,
                    r,
                    opaqueTint = true,
                )
            }
        }
    }

    @TargetApi(31)
    private fun drawHardware(canvas: Canvas, ox: Float, oy: Float, w: Int, h: Int) {
        val cn = content as RenderNode? ?: return // the first frame's hook hasn't run yet
        val sn = shadowNode as RenderNode?
        noteReach(canvas, ox, oy)
        if (sn != null && shadowShader != null) {
            canvas.save()
            canvas.translate(ox - margin, oy - margin)
            canvas.drawRenderNode(sn)
            canvas.restore()
        }
        if (shadows.isNotEmpty()) {
            canvas.save()
            canvas.translate(ox, oy)
            canvas.enableZ()
            for (sh in shadows) canvas.drawRenderNode(sh as RenderNode)
            canvas.disableZ()
            canvas.restore()
        }
        canvas.save()
        canvas.translate(ox - lensMargin, oy - lensMargin)
        canvas.drawRenderNode(cn)
        canvas.restore()
        if (Build.VERSION.SDK_INT < 33) {
            val s = own ?: return
            val r = swelled(s)
            drawTintAndRim(
                canvas,
                ox + r[0] - margin,
                oy + r[1] - margin,
                r[2],
                r[3],
                drawnRadii(s, r[2], r[3]),
                opaqueTint = false,
            )
        }
    }

    /**
     * Notes how far the glass and its shadow reach, with room for the shadow to move: it does so in
     * its own layer, without this node being recorded again.
     */
    private fun noteReach(canvas: Canvas, ox: Float, oy: Float) {
        val reach = DrawReach.current ?: return
        val l = ox - lensMargin
        val t = oy - lensMargin
        reach.add(canvas, l, t, l + contentW, t + contentH)
        if (shadows.isNotEmpty()) reach.unknown() // the platform's shadow (Android 12)
        notedShadow.set(shadowBounds)
        if (!hasShadow) return
        notedShadow.inset(-SHADOW_ROOM * density, -SHADOW_ROOM * density)
        val x = ox - margin
        val y = oy - margin
        reach.add(
            canvas,
            x + notedShadow.left,
            y + notedShadow.top,
            x + notedShadow.right,
            y + notedShadow.bottom,
        )
    }

    /** The shadow's bounds (padded coordinates) the node's recording was told of. */
    private val notedShadow = android.graphics.RectF()

    /**
     * What's beneath changed, in layers this glass draws by reference. The renderer repaints only
     * where those are, but a blur carries them further and a lens elsewhere: repaint all of it.
     */
    @TargetApi(31)
    private fun repaintWhole() {
        touchLayer(content as RenderNode? ?: return)
    }

    /**
     * The scroll edge effect: the blurred backdrop over the sharp content already on screen, opaque
     * at the edge and fading out across the node (a progressive blur from two levels, never a
     * variable blur), then [edgeColor] fading the same way. Content scrolling under a bar softens
     * and dissolves into the background instead of meeting a hard glass edge.
     */
    @TargetApi(31)
    private fun drawEdge(canvas: Canvas, ox: Float, oy: Float, w: Int, h: Int) {
        val cn = content as RenderNode? ?: return
        DrawReach.current?.add(canvas, ox, oy, ox + w, oy + h)
        canvas.save()
        canvas.clipRect(ox, oy, ox + w, oy + h)
        canvas.translate(ox - margin, oy - margin)
        canvas.drawRenderNode(cn)
        canvas.restore()
        drawEdgeFade(canvas, ox, oy, w.toFloat(), h.toFloat())
    }

    /**
     * The background color fading in toward the edge (all an edge draws without a platform blur).
     */
    private fun drawEdgeFade(canvas: Canvas, ox: Float, oy: Float, w: Float, h: Float) {
        val c = edgeColor()
        if (c ushr 24 == 0) return
        // The gradient is made in the node's own coordinates and kept until the color or size
        // changes.
        if (fadeColor != c || fadeH != h || fadeShader == null) {
            val clear = c and 0x00FFFFFF
            val top = edge == EDGE_TOP
            fadeShader =
                android.graphics.LinearGradient(
                    0f,
                    if (top) 0f else h,
                    0f,
                    if (top) h else 0f,
                    intArrayOf(c, clear or (((c ushr 24) * 0.55f).toInt() shl 24), clear),
                    floatArrayOf(0f, 0.45f, 1f),
                    Shader.TileMode.CLAMP,
                )
            fadeColor = c
            fadeH = h
        }
        canvas.save()
        canvas.translate(ox, oy)
        edgePaint.shader = fadeShader
        canvas.drawRect(0f, 0f, w, h, edgePaint)
        edgePaint.shader = null
        canvas.restore()
    }

    private var fadeShader: Shader? = null
    private var fadeColor = 0
    private var fadeH = -1f

    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /**
     * Glass seen through other glass, replayed as frost: its shapes filled with an opaque version
     * of its tint. Nesting stays one level deep (no effect computed inside another's backdrop), and
     * the glass above still sees a surface there. LNode replays subtrees with glass inside instead
     * of drawing their layers, so this never lands in a recording shown on screen.
     */
    private fun drawFrost(canvas: Canvas, ox: Float, oy: Float) {
        paint.style = Paint.Style.FILL
        paint.color = frostColor(style)
        for ((i, s) in shapes.withIndex()) {
            if (i >= MAX_SHAPES) break // as many as the glass draws
            val r = swelled(s)
            if (r[2] < 1f || r[3] < 1f) continue
            val l = ox + r[0] - margin
            val t = oy + r[1] - margin
            DrawReach.current?.add(canvas, l, t, l + r[2], t + r[3])
            path.reset()
            path.addCorners(
                l,
                t,
                l + r[2],
                t + r[3],
                cornerArray(drawnRadii(s, r[2], r[3]), min(r[2], r[3]) / 2f),
            )
            canvas.drawPath(path, paint)
        }
    }

    private fun drawTintAndRim(
        canvas: Canvas,
        ox: Float,
        oy: Float,
        w: Float,
        h: Float,
        r: FloatArray,
        opaqueTint: Boolean,
    ) {
        DrawReach.current?.add(canvas, ox, oy, ox + w, oy + h)
        path.reset()
        path.addCorners(ox, oy, ox + w, oy + h, cornerArray(r, min(w, h) / 2f))
        val fill = if (opaqueTint) style.fallback else style.tint
        if (fill ushr 24 != 0) {
            paint.style = Paint.Style.FILL
            paint.color = fill
            canvas.drawPath(path, paint)
        }
        if (style.rim ushr 24 != 0 && style.rimWidth.value > 0f) {
            val sw = style.rimWidth.value * density
            val half = sw / 2f
            path.reset()
            path.addCorners(
                ox + half,
                oy + half,
                ox + w - half,
                oy + h - half,
                cornerArray(r, min(w, h) / 2f, -half),
            )
            val rim = fallbackRim ?: FallbackRim().also { fallbackRim = it }
            canvas.drawPath(path, rim.stroke(ox, w, h, sw, style.rim))
        }
    }

    private var fallbackRim: FallbackRim? = null

    // Android 12 and software canvases have no lens shader. Overlay picks up the destination
    // color without a readback. Cache the gradient across backdrop-only changes.
    private class FallbackRim {
        private val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                xfermode = PorterDuffXfermode(PorterDuff.Mode.OVERLAY)
            }
        private var left = 0f
        private var width = 0f
        private var height = 0f
        private var color = 0

        fun stroke(x: Float, w: Float, h: Float, sw: Float, rim: Int): Paint {
            if (left != x || width != w || height != h || color != rim) {
                left = x
                width = w
                height = h
                color = rim
                val fade = (min(w, h) * 0.5f / w).coerceIn(0.05f, 0.5f)
                val clear = rim and 0x00FFFFFF
                paint.shader =
                    LinearGradient(
                        x,
                        0f,
                        x + w,
                        0f,
                        intArrayOf(clear, clear, rim, rim, clear, clear),
                        floatArrayOf(0f, fade * 0.2f, fade, 1f - fade, 1f - fade * 0.2f, 1f),
                        Shader.TileMode.CLAMP,
                    )
            }
            paint.strokeWidth = sw
            return paint
        }
    }

    private val corners = FloatArray(CORNERS)

    /** [r], the shaders' radii, for a path: [full] is the radius that makes a shape round. */
    private fun cornerArray(r: FloatArray, full: Float, inset: Float = 0f): FloatArray {
        var continuous = false
        for (i in 0 until 4) {
            val own = style.continuousCorners && r[i] < full - 0.5f
            if (own) continuous = true
            val v = max(0f, (if (own) r[i] / CONTINUOUS_RADIUS else r[i]) + inset)
            corners[i * 2] = v
            corners[i * 2 + 1] = v
        }
        corners.setSmoothness(if (continuous) 1f else 0f)
        return corners
    }

    companion object {
        private val pathScratch = ArrayList<LNode>(16)

        /**
         * True while a backdrop is recorded: glass drawn then is glass beneath glass (UI thread
         * only).
         */
        @JvmStatic
        var replayingBackdrop: Boolean = false
            private set

        /**
         * True while the backdrop recorded is a clear glass's: glass beneath it draws as it is, and
         * `drawThroughGlass` blocks draw what's seen through it (UI thread only).
         */
        @JvmStatic
        var replayingLive: Boolean = false
            private set

        /**
         * Pauses a replay while a glass-free node records its own layer: that recording is the one
         * the screen shows too, so nothing in it is replay-only. Returns the state for
         * [resumeReplay].
         */
        fun pauseReplay(): Boolean {
            val was = replayingBackdrop
            replayingBackdrop = false
            return was
        }

        fun resumeReplay(was: Boolean) {
            replayingBackdrop = was
        }

        /**
         * The host's content generation this frame's backdrops are recorded at: a subtree's replay
         * recording made at the same one is still what a backdrop would replay (UI thread only).
         */
        @JvmStatic
        var replayGeneration: Long = 0L
            internal set

        /**
         * The opaque stand-in for a style: its fallback frost, or for a dark tint (dark glass,
         * which a light frost would contradict) the tint's color, nearly opaque.
         */
        fun frostColor(style: GlassStyle): Int {
            val t = style.tint
            val lum =
                0.2126f * (t shr 16 and 0xFF) +
                    0.7152f * (t shr 8 and 0xFF) +
                    0.0722f * (t and 0xFF)
            return if (t ushr 24 >= 0x08 && lum < 128f) (0xE6 shl 24) or (t and 0xFFFFFF)
            else style.fallback
        }

        /** Shapes one surface draws at most (the shader's uniform arrays). */
        const val MAX_SHAPES = 8

        /** Room (dp) for a shadow to follow its shape before the node is recorded again. */
        private const val SHADOW_ROOM = 12f

        private const val HAZE_SCALE = 0.125f

        /** Frames without a change beneath that make a page still, once it turned out not to be. */
        private const val WIDE_PATIENCE = 8
        private const val MORPH_STEP = 6f
        private const val LAYER_STEP = 256

        /** [needed] px rounded up to a whole step, and never more than the [full] layer. */
        internal fun layerHeight(needed: Float, full: Int): Int =
            min(full, max(1, ceil(needed / LAYER_STEP).toInt()) * LAYER_STEP)

        /**
         * A continuous corner reaches further along its edges than an arc, so the shaders' curve
         * gets more radius. With an exponent of 2.5 this is the curve iOS draws
         * ([ContinuousCorners]) to within half a percent of the radius.
         */
        const val CONTINUOUS_RADIUS = 1.205f

        const val EDGE_NONE = 0
        const val EDGE_TOP = 1
        const val EDGE_BOTTOM = 2
    }
}

/**
 * Builds the platform effects. Isolated so pre-31/33 ART never resolves these classes elsewhere.
 */
@TargetApi(31)
internal object GlassEffects {
    /**
     * The resolution the backdrop is blurred at (a fraction of full), or 0 for no blur: clear glass
     * and lenses sample the sharp backdrop, regular glass blurs at half resolution, frosted glass
     * (a blur of 10 dp or more) at a quarter.
     */
    fun blurScale(style: GlassStyle, density: Float): Float {
        val dp = style.blur.value
        return when {
            dp < 1.5f -> 0f
            dp < 10f -> 0.5f
            else -> 0.25f
        }
    }

    /** The blur of a backdrop drawn at [scale] (its radius shrinks with it). */
    fun blur(style: GlassStyle, density: Float, scale: Float): RenderEffect {
        val r = max(0.5f, style.blur.value * density * scale)
        return RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP)
    }

    /**
     * A scroll edge's mask over its blurred content (in the content's padded coordinates: the node
     * spans [margin] to [margin] + [height]): opaque over the half at the edge, fading out across
     * the rest, so the blur dissolves into the sharp content beneath.
     */
    fun edgeMask(top: Boolean, margin: Float, height: Float): RenderEffect {
        val mid = margin + height * 0.5f
        val far = if (top) margin + height else margin
        val mask =
            android.graphics.LinearGradient(
                0f,
                mid,
                0f,
                far,
                0xFF000000.toInt(),
                0x00000000,
                Shader.TileMode.CLAMP,
            )
        return RenderEffect.createBlendModeEffect(
            RenderEffect.createOffsetEffect(0f, 0f), // the content itself
            RenderEffect.createShaderEffect(mask),
            android.graphics.BlendMode.DST_IN,
        )
    }

    /**
     * Vibrancy alone (Android 12, where there's no lens shader). A matrix can't lift dark parts
     * more than bright ones, so everything gets the lift of a middle gray.
     */
    fun vibrancy(style: GlassStyle): RenderEffect {
        val s = ColorMatrix().apply { setSaturation(style.saturation) }
        if (style.lift != 0f) {
            val k = 1f + style.lift * 0.5f
            s.postConcat(ColorMatrix().apply { setScale(k, k, k, 1f) })
        }
        return RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(s))
    }

    /**
     * The node the Android 13+ shadow is drawn in, with its own layer: the shader runs only when
     * the shadow is re-recorded (the shapes moved), and every other frame (content scrolling
     * beneath) composites the cached texture ([GlassSurface.isShadowKept]). Run on each frame it
     * cost ~1.25 ms of GPU time on a Snapdragon 695 (docs/benchmarks/GLASS.md).
     */
    @TargetApi(29)
    fun newShadowNode(isKept: Boolean): RenderNode =
        RenderNode("crow-glass-shadow").apply { setUseCompositingLayer(isKept, null) }

    /** The shape rectangles last written by [fillShapes] (x, y, w, h each). */
    internal val rects = FloatArray(GlassSurface.MAX_SHAPES * 4)
    private val radii = FloatArray(GlassSurface.MAX_SHAPES * 4)

    /**
     * The surface's shapes as drawn (swollen, ghosts shrinking) into the uniform arrays; returns
     * how many.
     */
    internal fun fillShapes(surface: GlassSurface, shift: Float): Int {
        rects.fill(0f)
        radii.fill(0f)
        var n = 0
        for (s in surface.shapes) {
            if (n >= GlassSurface.MAX_SHAPES) break
            val r = surface.swelled(s)
            if (r[2] < 0.5f || r[3] < 0.5f) continue
            rects[n * 4] = r[0] - shift
            rects[n * 4 + 1] = r[1] - shift
            rects[n * 4 + 2] = r[2]
            rects[n * 4 + 3] = r[3]
            surface.drawnRadii(s, r[2], r[3]).copyInto(radii, n * 4)
            n++
        }
        return n
    }

    /** The shapes' uniforms, the same for the lens and the shadow (`Field` in `GlassShaders`). */
    @TargetApi(33)
    private fun setShapeUniforms(
        rs: RuntimeShader,
        surface: GlassSurface,
        style: GlassStyle,
        shift: Float,
    ) {
        val n = fillShapes(surface, shift)
        rs.setFloatUniform("rects", rects)
        rs.setFloatUniform("radii", radii)
        rs.setFloatUniform("count", n.toFloat())
        rs.setFloatUniform("smoothing", max(0.001f, surface.spacing))
        rs.setFloatUniform("corner", if (style.continuousCorners) 2.5f else 2.0f)
        val m = surface.margin.toFloat() - shift
        val a = surface.arrow
        if (surface.hasArrow) {
            // Its sides go on into the body, as deep as the arrow is tall: ended on the body's
            // edge,
            // the base would be an edge of its own there, with a rim across the joint.
            rs.setFloatUniform(
                "arrowA",
                2f * a[0] - a[4] + m,
                2f * a[1] - a[5] + m,
                2f * a[2] - a[4] + m,
                2f * a[3] - a[5] + m,
            )
            rs.setFloatUniform("arrowB", a[4] + m, a[5] + m, a[6], 1f)
        } else {
            rs.setFloatUniform("arrowB", 0f, 0f, 0f, 0f)
        }
    }

    /**
     * The shadow's uniforms: the shapes, an offset down (the key light is above), a soft radius and
     * a strength from the style's [crow.ui.GlassShadow]; writes the area it covers (padded
     * coordinates) into [bounds]. Returns false when there's nothing to shade.
     */
    @TargetApi(33)
    fun setShadowUniforms(
        rs: RuntimeShader,
        surface: GlassSurface,
        style: GlassStyle,
        density: Float,
        bounds: android.graphics.RectF,
    ): Boolean {
        val spec = style.shadow ?: return false
        setShapeUniforms(rs, surface, style, shift = 0f) // the shadow node is in padded space
        val elevation = spec.elevation.value * density
        val radius = max(1f, elevation * 1.4f)
        val dy = elevation * 0.4f
        rs.setFloatUniform("offset", 0f, dy)
        rs.setFloatUniform("radius", radius)
        // The platform scales a shadow's alpha down about 4x; this matches its weight.
        val a = ((spec.color ushr 24) * 0.28f).toInt().coerceIn(0, 255)
        rs.setColorUniform("color", (spec.color and 0x00FFFFFF) or (a shl 24))
        var any = false
        var l = Float.MAX_VALUE
        var t = Float.MAX_VALUE
        var r = -Float.MAX_VALUE
        var b = -Float.MAX_VALUE
        var i = 0
        for (s in surface.shapes) {
            if (i >= GlassSurface.MAX_SHAPES) break
            val q = surface.swelled(s)
            if (q[2] < 0.5f || q[3] < 0.5f) continue
            i++
            any = true
            l = min(l, q[0])
            t = min(t, q[1])
            r = max(r, q[0] + q[2])
            b = max(b, q[1] + q[3])
        }
        if (!any) return false
        bounds.set(l - radius, t - radius + dy, r + radius, b + radius + dy)
        return true
    }

    @TargetApi(33)
    fun setUniforms(
        rs: RuntimeShader,
        surface: GlassSurface,
        style: GlassStyle,
        density: Float,
        lightAngle: Float,
        highlight: Float,
        press: Float,
        touchX: Float,
        touchY: Float,
    ) {
        // The lens layer is padded by its own margin: its coordinates are shifted from the shapes'.
        val shift = surface.lensShift.toFloat()
        setShapeUniforms(rs, surface, style, shift)
        rs.setFloatUniform("refractionHeight", max(1f, style.refractionHeight.value * density))
        // Pressed glass bends a little harder, as if it thickened.
        rs.setFloatUniform(
            "refractionAmount",
            style.refractionAmount.value * density * (1f + 0.25f * press),
        )
        rs.setFloatUniform("depth", style.depth)
        rs.setFloatUniform("dispersion", style.dispersion)
        rs.setFloatUniform("saturation", style.saturation)
        rs.setFloatUniform("lift", style.lift)
        rs.setColorUniform("tint", style.tint)
        // What shows where nothing was drawn beneath: the style's frost, translucent.
        rs.setColorUniform(
            "frost",
            (GlassSurface.frostColor(style) and 0x00FFFFFF) or (0x8C shl 24),
        )
        setEdgeUniforms(rs, style, density, lightAngle)
        rs.setFloatUniform("touch", touchX - shift, touchY - shift, highlight)
        rs.setFloatUniform("touchRadius", 56f * density)
    }

    @TargetApi(33)
    fun setSingleUniforms(
        rs: RuntimeShader,
        surface: GlassSurface,
        style: GlassStyle,
        density: Float,
        lightAngle: Float,
        press: Float,
    ) {
        val shift = surface.lensShift.toFloat()
        val n = fillShapes(surface, shift)
        if (n > 0) {
            rs.setFloatUniform("rect", rects[0], rects[1], rects[2], rects[3])
            rs.setFloatUniform("radii", radii[0], radii[1], radii[2], radii[3])
        } else {
            rs.setFloatUniform("rect", 0f, 0f, 0f, 0f)
            rs.setFloatUniform("radii", 0f, 0f, 0f, 0f)
        }
        rs.setFloatUniform("corner", if (style.continuousCorners) 2.5f else 2.0f)
        rs.setFloatUniform("refractionHeight", max(1f, style.refractionHeight.value * density))
        rs.setFloatUniform(
            "refractionAmount",
            style.refractionAmount.value * density * (1f + 0.25f * press),
        )
        rs.setFloatUniform("depth", style.depth)
        rs.setFloatUniform("saturation", style.saturation)
        rs.setFloatUniform("lift", style.lift)
        rs.setColorUniform("tint", style.tint)
        rs.setColorUniform(
            "frost",
            (GlassSurface.frostColor(style) and 0x00FFFFFF) or (0x8C shl 24),
        )
        setEdgeUniforms(rs, style, density, lightAngle)
    }

    /** The uniforms of `GlassShaders.Edge`. */
    @TargetApi(33)
    private fun setEdgeUniforms(
        rs: RuntimeShader,
        style: GlassStyle,
        density: Float,
        lightAngle: Float,
    ) {
        val rimWidth = max(0.01f, style.rimWidth.value * density)
        val innerReach = max(1f, (style.innerShadow?.elevation?.value ?: 0f) * density)
        rs.setFloatUniform("fresnel", style.fresnel)
        rs.setColorUniform("rimColor", style.rim)
        rs.setColorUniform("outline", style.outline)
        rs.setColorUniform("innerShade", style.innerShadow?.color ?: 0)
        rs.setFloatUniform("innerReach", innerReach)
        rs.setFloatUniform("rimWidth", rimWidth)
        rs.setFloatUniform("hairline", max(1f, HAIRLINE_DP * density))
        rs.setFloatUniform("outlineTop", outlineTop(style))
        rs.setFloatUniform(
            "flatDepth",
            maxOf(style.refractionHeight.value * density, rimWidth * 6f, innerReach * 1.6f),
        )
        val a = Math.toRadians(lightAngle.toDouble())
        rs.setFloatUniform("light", cos(a).toFloat(), sin(a).toFloat())
    }

    /** As wide as iOS's. */
    private const val HAIRLINE_DP = 0.5f

    /**
     * How much of its outline glass keeps at the top and bottom. On dark glass the light there is
     * enough to set it off, and a dark line would only dull it.
     */
    internal fun outlineTop(style: GlassStyle): Float =
        if (luminance(GlassSurface.frostColor(style)) < 0.5f) 0f else 0.27f

    /** The uniforms of [GlassShaders.Lip]. */
    @TargetApi(33)
    fun setLipUniforms(
        rs: RuntimeShader,
        surface: GlassSurface,
        style: GlassStyle,
        density: Float,
        lightAngle: Float,
    ) {
        fillShapes(surface, surface.lensShift.toFloat()) // zeroes when there's no shape to draw
        rs.setFloatUniform("rect", rects[0], rects[1], rects[2], rects[3])
        rs.setFloatUniform("radii", radii[0], radii[1], radii[2], radii[3])
        rs.setFloatUniform("corner", if (style.continuousCorners) 2.5f else 2.0f)
        rs.setFloatUniform("band", max(1f, style.refractionHeight.value * density))
        rs.setFloatUniform("amount", style.refractionAmount.value * density)
        rs.setFloatUniform("dispersion", style.dispersion)
        rs.setFloatUniform("saturation", style.saturation)
        rs.setFloatUniform("lift", style.lift)
        rs.setFloatUniform("fresnel", style.fresnel)
        rs.setColorUniform("tint", style.tint)
        rs.setColorUniform("rimColor", style.rim)
        rs.setColorUniform("outline", style.outline)
        rs.setColorUniform("innerShade", style.innerShadow?.color ?: 0)
        rs.setFloatUniform(
            "innerReach",
            max(1f, (style.innerShadow?.elevation?.value ?: 0f) * density),
        )
        rs.setFloatUniform("rimWidth", max(0.01f, style.rimWidth.value * density))
        val a = Math.toRadians(lightAngle.toDouble())
        rs.setFloatUniform("light", cos(a).toFloat(), sin(a).toFloat())
    }

    @TargetApi(33)
    fun lens(rs: RuntimeShader): RenderEffect =
        RenderEffect.createRuntimeShaderEffect(rs, "content")
}

/**
 * The light's direction offset from the device's tilt (degrees), low-passed: listening while any
 * glass is registered, never in battery saver or with animations turned off.
 */
internal class GlassLight(context: Context, private val onChange: () -> Unit) :
    SensorEventListener {
    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager?
    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager?
    private val resolver = context.contentResolver
    private var listening = false
    private var gx = 0f
    private var gy = 9.81f

    /** Degrees to add to each surface's light angle. */
    var offset: Float = 0f
        private set

    fun start() {
        if (listening || sensors == null) return
        if (power?.isPowerSaveMode == true) return
        val animScale =
            android.provider.Settings.Global.getFloat(
                resolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            )
        if (animScale == 0f) return
        val sensor =
            sensors.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                ?: return
        listening =
            sensors.registerListener(
                this,
                sensor,
                SAMPLING_US,
            ) // 25 Hz: the light drifts, it needn't track every frame
    }

    fun stop() {
        if (!listening) return
        sensors?.unregisterListener(this)
        listening = false
        offset = 0f
        gx = 0f
        gy = 9.81f
    }

    override fun onSensorChanged(event: SensorEvent) {
        // Low-passed: the light drifts with the hand, it doesn't jitter.
        gx += (event.values[0] - gx) * 0.12f
        gy += (event.values[1] - gy) * 0.12f
        // Lying flat, the in-plane gravity is noise and its angle would swing wildly: hold the
        // light.
        if (gx * gx + gy * gy < 2f) return
        val next =
            Math.toDegrees(kotlin.math.atan2(-gx.toDouble(), gy.toDouble()))
                .toFloat()
                .coerceIn(-70f, 70f) * 1.5f
        if (abs(next - offset) > 0.4f) {
            offset = next
            onChange()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private companion object {
        const val SAMPLING_US = 40_000
    }
}

/**
 * Glass surfaces on one host, the hook that brings them up to date before each frame, and their
 * touches.
 */
internal class GlassRegistry(private val host: CrowView) {
    private val surfaces = ArrayList<GlassSurface>()
    private var hooked = false
    private var lastNanos = 0L
    private val light = GlassLight(host.context) { host.invalidateEffects() }
    private var sampler: GlassToneSampler? = null

    private val changes = GlassChanges(host)
    private var unplaced = -1L
    private var mainUnplaced = -1L

    /** The surface taking the touch in progress, for its swell and highlight. */
    private var touched: GlassSurface? = null
    private val local = IntArray(2)
    private var downX = 0f
    private var downY = 0f
    private var localX = 0f
    private var localY = 0f

    fun add(surface: GlassSurface) {
        surfaces += surface
        if (!hooked) {
            hooked = true
            host.beforeDraw += ::frame
            host.glassTouches = this
            host.glassChanges = changes
            windowStateChanged()
            if (Build.VERSION.SDK_INT >= 33) GlassShaders.prewarm()
        }
        host.invalidate()
    }

    fun remove(surface: GlassSurface) {
        surfaces.remove(surface)
        if (touched === surface) touched = null
        if (surfaces.isEmpty() && hooked) {
            hooked = false
            host.beforeDraw -= ::frame
            host.glassTouches = null
            host.glassChanges = null
            windowStateChanged()
            sampler?.destroy()
            sampler = null
        }
    }

    /**
     * The tilt light listens only while this host has glass and its window is attached, visible and
     * focused (not behind a dialog, the shade or another app), so the sensor never runs for a
     * screen nobody sees.
     */
    fun windowStateChanged() {
        if (!host.isAttachedToWindow) {
            sampler?.destroy() // its thread and bitmap don't outlive the window
            sampler = null
        }
        // Scroll edges have no light: a screen with only those never starts the sensor.
        val shown =
            hooked &&
                host.isAttachedToWindow &&
                host.windowVisibility == android.view.View.VISIBLE &&
                host.hasWindowFocus() &&
                surfaces.any { it.edge == GlassSurface.EDGE_NONE }
        if (shown) light.start() else light.stop()
    }

    private fun frame() {
        if (Build.VERSION.SDK_INT < 31 || !host.isHardwareAccelerated) return
        val now = System.nanoTime()
        val dt = if (lastNanos == 0L) 1f / 60f else ((now - lastNanos) / 1e9f).coerceIn(0f, 0.05f)
        lastNanos = now
        var moving = false
        for (i in surfaces.indices) if (surfaces[i].prepare(dt, light.offset)) moving = true
        val mainGen = host.mainContentGeneration
        val allGen = host.contentGeneration
        val mainStruct = host.mainStructureGeneration
        val allStruct = host.structureGeneration
        GlassSurface.replayGeneration = allGen
        findSeen()
        var changed = false
        for (i in surfaces.indices) {
            val s = surfaces[i]
            val gen = if (s.isInOverlay) allGen else mainGen
            val structGen = if (s.isInOverlay) allStruct else mainStruct
            if (s.render(gen, structGen, s.isSeen)) changed = true
        }
        if (moving) host.requestEffectsFrame() else lastNanos = 0L
        // Sampled only when what's beneath (or the glass) moved: not for the light or a highlight.
        if (changed && surfaces.any { it.wantsTone() }) {
            val s = sampler ?: GlassToneSampler.Factory.create(host)?.also { sampler = it }
            s?.frameChanged(surfaces, surfaces.any { it.isActive && it.shapesMovedLast })
        }
    }

    /** Works out through which glass something that changed shows ([GlassSurface.isSeen]). */
    internal fun findSeen() {
        changes.begin()
        val isAnywhere = host.unplacedGeneration != unplaced
        val isAnywhereInMain = host.mainUnplacedGeneration != mainUnplaced
        unplaced = host.unplacedGeneration
        mainUnplaced = host.mainUnplacedGeneration
        for (i in surfaces.indices) {
            val s = surfaces[i]
            s.isInOverlay = s.node.isInOverlayLayer(host)
            val isDrawn = s.updateRegions()
            s.isSeen =
                !isDrawn ||
                    (if (s.isInOverlay) isAnywhere else isAnywhereInMain) ||
                    changes.reach(s.beneath.until ?: s.node, s.watchedRegion)
        }
        changes.end()
        // Glass over glass follows it, and what is over that follows both.
        var isSettled = false
        while (!isSettled) {
            isSettled = true
            for (lower in surfaces) {
                if (!lower.isActive) continue
                if (!(lower.isSeen || lower.moved || lower.looksDifferent)) continue
                for (upper in surfaces) {
                    if (
                        upper.isSeen ||
                            upper === lower ||
                            !GlassChanges.overlap(lower.changedRegion, 0, upper.watchedRegion) ||
                            !lower.node.isBeneath(upper.beneath.until ?: upper.node)
                    )
                        continue
                    upper.isSeen = true
                    isSettled = false
                }
            }
        }
    }

    /** Whether a touch is being followed by some glass. */
    val holding: Boolean
        get() = touched != null

    /**
     * A touch went down at ([x], [y]) on the host: the innermost interactive glass under it swells.
     * Returns whether one did.
     */
    fun touchDown(root: LNode, x: Int, y: Int): Boolean {
        val hit = root.nodeAt(x, y, local) { it.glassSurface?.wantsTouch == true } ?: return false
        val s = hit.glassSurface ?: return false
        touched = s
        downX = x.toFloat()
        downY = y.toFloat()
        localX = local[0].toFloat()
        localY = local[1].toFloat()
        s.touchDown(localX, localY)
        host.invalidateEffects()
        return true
    }

    fun touchMove(x: Float, y: Float) {
        val s = touched ?: return
        s.touchMove(localX + (x - downX), localY + (y - downY))
        host.invalidateEffects()
    }

    fun touchEnd() {
        val s = touched ?: return
        touched = null
        s.touchUp()
        host.invalidateEffects()
    }
}

/**
 * Liquid Glass in one pass after the platform blur, extending the owner's HooshOne shader to sets
 * of shapes: each a rounded rect with per-corner radii and continuous (superellipse-like) corners,
 * joined by a smooth union so shapes closer than `smoothing` px melt together. Then the lens
 * (within `refractionHeight` of the edge the backdrop is sampled further in along the normal, on a
 * circular profile; `depth` domes it toward the nearest shape's centre), optional dispersion,
 * vibrancy, tint, a thin Fresnel band, the rim lit by `light`, and a highlight gathered under the
 * finger. Normals come from the joined field's gradient, so merged shapes refract along their
 * joined outline. Coordinates are in the padded layer (the surface plus its margin on each side).
 */
internal object GlassShaders {
    private val ready = java.util.concurrent.ConcurrentLinkedQueue<Any>()
    private val readySingle = java.util.concurrent.ConcurrentLinkedQueue<Any>()
    private val readyShadows = java.util.concurrent.ConcurrentLinkedQueue<Any>()
    private val warming = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Compiles a few lens shaders on a background thread as soon as a host has glass, so the first
     * frames that show glass don't compile on the UI thread (each surface needs its own instance
     * for its uniforms).
     */
    @TargetApi(33)
    fun prewarm(count: Int = 4) {
        if (!warming.compareAndSet(false, true)) return
        Thread(
                {
                    repeat(count) {
                        readySingle.add(RuntimeShader(LiquidSingle))
                        ready.add(RuntimeShader(Liquid))
                        readyShadows.add(RuntimeShader(Shadow))
                    }
                },
                "crow-glass-prewarm",
            )
            .apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
                start()
            }
    }

    /** A compiled multi-shape lens shader: a prewarmed one if any is ready, else compiled now. */
    @TargetApi(33)
    fun obtain(): RuntimeShader = (ready.poll() as RuntimeShader?) ?: RuntimeShader(Liquid)

    /**
     * A compiled single-shape fast-path lens shader (no shape loop, arrow, dispersion, or touch).
     */
    @TargetApi(33)
    fun obtainSingle(): RuntimeShader =
        (readySingle.poll() as RuntimeShader?) ?: RuntimeShader(LiquidSingle)

    /** A compiled shadow shader, likewise. */
    @TargetApi(33)
    fun obtainShadow(): RuntimeShader =
        (readyShadows.poll() as RuntimeShader?) ?: RuntimeShader(Shadow)

    /** The shapes and their union (shared by the lens and the shadow): uniforms and functions. */
    const val Field: String =
        """
uniform float4 rects[8];
uniform float4 radii[8];
uniform float count;
uniform float smoothing;
uniform float corner;
uniform float4 arrowA; // a balloon's arrow: base start (xy), base end (zw)
uniform float4 arrowB; // its tip (xy), the tip's radius (z), on (w > 0.5)

float radiusAt(float2 p, float4 r) {
    if (p.x >= 0.0) return p.y <= 0.0 ? r.y : r.z;
    return p.y <= 0.0 ? r.x : r.w;
}

// One shape's signed distance (z) and its gradient (xy), analytically: no finite differences.
float3 sdgShape(float2 p, float4 rect, float4 r) {
    float2 hs = rect.zw * 0.5;
    float2 q0 = p - (rect.xy + hs);
    float2 sg = float2(q0.x >= 0.0 ? 1.0 : -1.0, q0.y >= 0.0 ? 1.0 : -1.0);
    float rad = min(radiusAt(q0, r), min(hs.x, hs.y));
    float2 q = abs(q0) - (hs - float2(rad));
    if (q.x > 0.0 || q.y > 0.0) {
        float2 m = max(q, 0.0);
        // corner = 2: circular arcs; larger: continuous, squircle-like corners (an Lp norm, whose
        // gradient points along m^(p-1)). Circles and capsules (a radius of half the short side)
        // stay round.
        float pw = rad >= min(hs.x, hs.y) - 0.5 ? 2.0 : corner;
        if (pw <= 2.0) {
            float len = length(m);
            return float3(sg * m / max(len, 1e-4), len - rad);
        }
        // p = 2.5, the only other corner: no pow of 0 along the straight edges, where m has a 0.
        float2 mp = m * sqrt(m);
        float len = pow(max(dot(mp, m), 1e-12), 0.4);
        return float3(sg * mp / max(length(mp), 1e-6), len - rad);
    }
    // Inside the straight part: the nearest edge.
    return q.x > q.y ? float3(sg.x, 0.0, q.x - rad) : float3(0.0, sg.y, q.y - rad);
}

// A triangle's signed distance (z) and gradient (xy): to the nearest of its edges.
float3 sdgTriangle(float2 p, float2 a, float2 b, float2 c) {
    float2 e0 = b - a, e1 = c - b, e2 = a - c;
    float2 v0 = p - a, v1 = p - b, v2 = p - c;
    float2 q0 = v0 - e0 * clamp(dot(v0, e0) / dot(e0, e0), 0.0, 1.0);
    float2 q1 = v1 - e1 * clamp(dot(v1, e1) / dot(e1, e1), 0.0, 1.0);
    float2 q2 = v2 - e2 * clamp(dot(v2, e2) / dot(e2, e2), 0.0, 1.0);
    float s = sign(e0.x * e2.y - e0.y * e2.x);
    float d0 = dot(q0, q0), d1 = dot(q1, q1), d2 = dot(q2, q2);
    float2 q = q0;
    float d = d0;
    if (d1 < d) { d = d1; q = q1; }
    if (d2 < d) { d = d2; q = q2; }
    float inside = min(min(s * (v0.x * e0.y - v0.y * e0.x), s * (v1.x * e1.y - v1.y * e1.x)), s * (v2.x * e2.y - v2.y * e2.x));
    float dist = sqrt(d) * (inside > 0.0 ? -1.0 : 1.0);
    float2 g = q / (dist == 0.0 ? 1e-4 : dist); // outward on both sides
    return float3(g, dist);
}

// The joined field: a C2 cubic smooth minimum over the shapes, carrying the gradient and the
// dome's centre with the exact blend weight (the derivative of the union), so both stay
// continuous through the neck between two shapes (the v2 seam was the nearest centre jumping and
// a finite-difference normal flipping there).
float3 field(float2 p, out float2 center) {
    float3 acc = float3(0.0, 0.0, 1e5);
    center = float2(0.0);
    float k = smoothing * 1.5; // melts at the same distance as v2's quadratic union
    for (int i = 0; i < 8; i++) {
        if (float(i) >= count) break; // a single surface evaluates one shape, not eight
        float3 di = sdgShape(p, rects[i], radii[i]);
        float2 ci = rects[i].xy + rects[i].zw * 0.5;
        float h = max(k - abs(acc.z - di.z), 0.0) / k;
        float w = 0.5 * h * h;
        float wi = acc.z < di.z ? w : 1.0 - w; // the new shape's share
        acc = float3(mix(acc.xy, di.xy, wi), min(acc.z, di.z) - h * h * h * k * (1.0 / 6.0));
        center = mix(center, ci, wi);
    }
    if (arrowB.w > 0.5) {
        // The arrow: a triangle inflated by its tip radius (rounded corners), joined to the body
        // with a small fillet, so the glass, its rim and its shadow treat it as one shape.
        float3 t = sdgTriangle(p, arrowA.xy, arrowA.zw, arrowB.xy);
        t.z -= arrowB.z;
        float ka = 6.0;
        float h = max(ka - abs(acc.z - t.z), 0.0) / ka;
        float w = 0.5 * h * h;
        float wi = acc.z < t.z ? w : 1.0 - w;
        acc = float3(mix(acc.xy, t.xy, wi), min(acc.z, t.z) - h * h * h * ka * (1.0 / 6.0));
    }
    return acc;
}

"""

    // The normal turns horizontal around each end, even for circles and merged shapes.
    // Use the already refracted, unpremultiplied sample before tint and vibrancy.
    const val Rim: String =
        """
float rimFacing(float2 n) {
    float y2 = n.y * n.y;
    return y2 * y2;
}

half3 rimLight(float2 n, float2 direction, half3 backdrop) {
    float lit = 0.65 + 0.35 * abs(dot(n, direction));
    return half(rimFacing(n) * lit) * (half3(0.28) + 0.72 * backdrop);
}
"""

    /**
     * What is drawn at the edge of inward glass, from the inside out: the soft shade of its own
     * thickness, a faint reflection, the rim's light, and the hairline. Measured on iOS 27 over
     * plain white, where nothing else shows that there is glass: the hairline goes all the way
     * round at a quarter of its strength and rises to all of it where the edge turns upright.
     */
    private const val Edge: String =
        Rim +
            """
uniform float fresnel;
layout(color) uniform half4 rimColor;
layout(color) uniform half4 outline;
layout(color) uniform half4 innerShade;
uniform float innerReach;
uniform float rimWidth;
uniform float hairline;
uniform float outlineTop;
uniform float flatDepth; // nothing of the edge reaches further in
uniform float2 light;

// How far down the shape lies that the shade is cast in: the light comes from above.
float2 shadeDrop() { return float2(0.0, innerReach * 0.6); }

// `deep` is how far in from the edge, `below` how far in from the edge of the dropped shape.
half3 edgeOn(half3 c, half3 backdrop, float2 n, float deep, float below) {
    float facing = rimFacing(n);
    if (innerShade.a > 0.0) {
        // Right under the lit rim there is none yet.
        float open = 1.0 - facing * (1.0 - smoothstep(0.0, innerReach * 0.5, deep));
        float shade = open * (1.0 - smoothstep(innerReach * 0.3, innerReach, below));
        c = mix(c, innerShade.rgb, innerShade.a * half(shade));
    }
    // Fresnel: a thin band at the very edge, mixed toward the light (glass over white stays clear).
    float edge = clamp(1.0 - deep / (rimWidth * 6.0), 0.0, 1.0);
    c = mix(c, half3(1.0), half(fresnel * edge * edge * edge * facing));
    float rim = clamp(1.0 - deep / rimWidth, 0.0, 1.0);
    c += rimColor.rgb * half(rimColor.a * rim) * rimLight(n, light, backdrop);
    // On top of the light, which would hide it: beside the hairline the rim is a line of its own.
    float line = clamp(hairline - deep + 0.5, 0.0, 1.0) * mix(outlineTop, 1.0, n.x * n.x);
    return mix(min(c, half3(1.0)), outline.rgb, outline.a * half(line));
}
"""

    const val Liquid: String =
        Field +
            Edge +
            """
uniform shader content;

uniform float refractionHeight;
uniform float refractionAmount;
uniform float depth;
uniform float dispersion;
uniform float saturation;
uniform float lift;
layout(color) uniform half4 tint;
layout(color) uniform half4 frost;
uniform float3 touch;
uniform float touchRadius;

half4 main(float2 coord) {
    float2 center;
    float3 f = field(coord, center);
    float sd = f.z;
    float coverage = clamp(0.5 - sd, 0.0, 1.0);
    if (coverage <= 0.0) return half4(0.0);

    // Fast path for flat interior pixels away from the refraction band, rim, and touch glow:
    // mathematically identical to the full path (pull = 0, edge = 0, rim = 0, glow = 0, coverage = 1).
    if (-sd > flatDepth && touch.z <= 0.001) {
        half4 s = content.eval(coord);
        half a = s.a + frost.a * (1.0 - s.a);
        half3 c = (s.rgb + frost.rgb * frost.a * (1.0 - s.a)) / max(a, 0.0001);
        half lum = dot(c, half3(0.2126, 0.7152, 0.0722));
        c = mix(half3(lum), c, half(saturation)) * half(1.0 + lift * (1.0 - lum));
        c = mix(c, tint.rgb, tint.a);
        c = clamp(c, half3(0.0), half3(1.0));
        return half4(c * a, a);
    }

    // Where the shapes' gradients cancel (deep in a neck) the normal is undefined: the lens fades
    // out there instead of flipping.
    float glen = length(f.xy);
    float2 normal = f.xy / max(glen, 1e-3);
    // The dome's slope vanishes at the centre (no singularity there on small round lenses).
    float2 toCenter = coord - center;
    float2 dome = toCenter / max(length(toCenter), refractionHeight);
    float2 b = normal + depth * dome;
    float2 bend = b / max(length(b), 1e-4);
    float inside = min(-sd, refractionHeight);
    float x = 1.0 - inside / refractionHeight;
    float2 pull = bend * (1.0 - sqrt(max(0.0, 1.0 - x * x))) * refractionAmount * smoothstep(0.0, 0.3, glen);

    half4 s = content.eval(coord - pull);
    if (dispersion > 0.0) {
        float2 spread = pull * dispersion;
        s.r = content.eval(coord - pull - spread).r;
        s.b = content.eval(coord - pull + spread).b;
    }
    // Where nothing was drawn beneath (a transparent window, a SurfaceView's hole) the glass is a
    // translucent frost, never opaque black: the backdrop composited over it.
    half a = s.a + frost.a * (1.0 - s.a);
    half3 c = (s.rgb + frost.rgb * frost.a * (1.0 - s.a)) / max(a, 0.0001);
    half3 backdrop = c;
    half lum = dot(c, half3(0.2126, 0.7152, 0.0722));
    c = mix(half3(lum), c, half(saturation)) * half(1.0 + lift * (1.0 - lum));
    c = mix(c, tint.rgb, tint.a);
    // The finger's highlight: a soft glow inside, brightest near the touch, stronger at the rim.
    float2 dt = coord - touch.xy;
    float glow = touch.z * exp(-dot(dt, dt) / (touchRadius * touchRadius));
    float edge = clamp(1.0 + sd / (rimWidth * 6.0), 0.0, 1.0);
    c = c + half3(glow * (0.14 + 0.45 * edge));
    float below = -sd;
    if (innerShade.a > 0.0) below = -field(coord - shadeDrop(), center).z;
    c = edgeOn(c, backdrop, normal, -sd, below);
    // Clamped before premultiplying: vibrancy can push saturated colors below 0, highlights above 1.
    c = clamp(c, half3(0.0), half3(1.0));
    return half4(c * a, a) * half(coverage);
}
"""

    /** One shape's signed distance (z) and gradient (xy), as in [Field]. */
    const val SingleShape: String =
        """
float radiusAt(float2 p, float4 r) {
    if (p.x >= 0.0) return p.y <= 0.0 ? r.y : r.z;
    return p.y <= 0.0 ? r.x : r.w;
}

float3 sdgShape(float2 p, float4 rect, float4 r, float corner) {
    float2 hs = rect.zw * 0.5;
    float2 q0 = p - (rect.xy + hs);
    float2 sg = float2(q0.x >= 0.0 ? 1.0 : -1.0, q0.y >= 0.0 ? 1.0 : -1.0);
    float rad = min(radiusAt(q0, r), min(hs.x, hs.y));
    float2 q = abs(q0) - (hs - float2(rad));
    if (q.x > 0.0 || q.y > 0.0) {
        float2 m = max(q, 0.0);
        float pw = rad >= min(hs.x, hs.y) - 0.5 ? 2.0 : corner;
        if (pw <= 2.0) {
            float len = length(m);
            return float3(sg * m / max(len, 1e-4), len - rad);
        }
        float2 mp = m * sqrt(m);
        float len = pow(max(dot(mp, m), 1e-12), 0.4);
        return float3(sg * mp / max(length(mp), 1e-6), len - rad);
    }
    return q.x > q.y ? float3(sg.x, 0.0, q.x - rad) : float3(0.0, sg.y, q.y - rad);
}
"""

    /**
     * Clear glass whose edge is a lip ([crow.ui.GlassRefraction.Outward]): within `band` of the
     * edge it shows what lies further out. The reach rises from nothing at the edge to `amount`
     * halfway and falls back to nothing where the flat middle begins, so an edge beneath it appears
     * twice, folded, before the picture straightens. The light splits into a spectrum, red reaching
     * least and blue most, and slides along the edge as it does: seven samples, three for each
     * color, so the colors run into each other instead of doubling the picture.
     */
    const val Lip: String =
        Rim +
            SingleShape +
            """
uniform float4 rect;
uniform float4 radii;
uniform float corner;
uniform shader content;

uniform float band;
uniform float amount;
uniform float dispersion;
uniform float saturation;
uniform float lift;
uniform float fresnel;
layout(color) uniform half4 tint;
layout(color) uniform half4 rimColor;
layout(color) uniform half4 outline;
layout(color) uniform half4 innerShade;
uniform float innerReach;
uniform float rimWidth;
uniform float2 light;

half4 main(float2 coord) {
    float3 f = sdgShape(coord, rect, radii, corner);
    float depth = -f.z;
    float coverage = clamp(0.5 + depth, 0.0, 1.0);
    if (coverage <= 0.0) return half4(0.0);

    half4 s;
    if (depth >= band) {
        s = content.eval(coord);
    } else {
        float rise = sin(3.14159265 * max(depth, 0.0) / band);
        float2 reach = f.xy * (rise * rise * amount);
        if (dispersion > 0.0) {
            // The slide along the edge is full strength across most of the lip.
            float u = max(depth, 0.0) / band;
            float slide = smoothstep(0.0, 0.25, u) * (1.0 - smoothstep(0.75, 1.0, u)) * amount;
            float2 split = (reach - 2.0 * slide * f.yx) * dispersion * 0.5;
            float2 at = coord + reach;
            half4 c3 = content.eval(at - split);
            half4 c4 = content.eval(at);
            half4 c5 = content.eval(at + split);
            s = c4;
            s.r = (content.eval(at - 3.0 * split).r + content.eval(at - 2.0 * split).r + c3.r) / 3.0;
            s.g = (c3.g + c4.g + c5.g) / 3.0;
            s.b = (c5.b + content.eval(at + 2.0 * split).b + content.eval(at + 3.0 * split).b) / 3.0;
        } else {
            s = content.eval(coord + reach);
        }
    }
    half3 c = s.rgb / max(s.a, 0.0001);
    half3 backdrop = c;
    half lum = dot(c, half3(0.2126, 0.7152, 0.0722));
    c = mix(half3(lum), c, half(saturation)) * half(1.0 + lift * (1.0 - lum));
    c = mix(c, tint.rgb, tint.a);
    if (innerShade.a > 0.0) {
        // The light comes from above: the glass's own edge shades it from the top, softly.
        float below = sdgShape(coord - float2(0.0, innerReach * 0.6), rect, radii, corner).z;
        c = mix(c, innerShade.rgb, innerShade.a * half(smoothstep(-innerReach, innerReach, below)));
    }
    float edge = clamp(1.0 - depth / (rimWidth * 6.0), 0.0, 1.0);
    c = mix(c, half3(1.0), half(fresnel * edge * edge * edge * rimFacing(f.xy)));
    float rim = clamp(1.0 - depth / rimWidth, 0.0, 1.0);
    c += rimColor.rgb * half(rimColor.a * rim) * rimLight(f.xy, light, backdrop);
    c = mix(c, outline.rgb, outline.a * half(rim));
    c = clamp(c, half3(0.0), half3(1.0));
    return half4(c * s.a, s.a) * half(coverage);
}
"""

    /**
     * Specialized single-shape lens shader: mathematically identical to [Liquid] when there is one
     * non-arrow shape with zero dispersion and zero touch glow, but compiles without the 8-shape
     * uniform array loop, triangle SDF, dispersion texture fetches, or touch exponential (lower GPU
     * register pressure and higher occupancy on mobile tiled GPUs).
     */
    const val LiquidSingle: String =
        Edge +
            SingleShape +
            """
uniform float4 rect;
uniform float4 radii;
uniform float corner;
uniform shader content;

uniform float refractionHeight;
uniform float refractionAmount;
uniform float depth;
uniform float saturation;
uniform float lift;
layout(color) uniform half4 tint;
layout(color) uniform half4 frost;

half4 main(float2 coord) {
    float3 f = sdgShape(coord, rect, radii, corner);
    float sd = f.z;
    float coverage = clamp(0.5 - sd, 0.0, 1.0);
    if (coverage <= 0.0) return half4(0.0);

    if (-sd > flatDepth) {
        half4 s = content.eval(coord);
        half a = s.a + frost.a * (1.0 - s.a);
        half3 c = (s.rgb + frost.rgb * frost.a * (1.0 - s.a)) / max(a, 0.0001);
        half lum = dot(c, half3(0.2126, 0.7152, 0.0722));
        c = mix(half3(lum), c, half(saturation)) * half(1.0 + lift * (1.0 - lum));
        c = mix(c, tint.rgb, tint.a);
        c = clamp(c, half3(0.0), half3(1.0));
        return half4(c * a, a);
    }

    float2 normal = f.xy;
    float2 bend = normal;
    if (depth != 0.0) {
        float2 center = rect.xy + rect.zw * 0.5;
        float2 toCenter = coord - center;
        float2 dome = toCenter / max(length(toCenter), refractionHeight);
        float2 b = normal + depth * dome;
        bend = b / max(length(b), 1e-4);
    }
    float inside = min(-sd, refractionHeight);
    float x = 1.0 - inside / refractionHeight;
    float2 pull = bend * (1.0 - sqrt(max(0.0, 1.0 - x * x))) * refractionAmount;

    half4 s = content.eval(coord - pull);
    half a = s.a + frost.a * (1.0 - s.a);
    half3 c = (s.rgb + frost.rgb * frost.a * (1.0 - s.a)) / max(a, 0.0001);
    half3 backdrop = c;
    half lum = dot(c, half3(0.2126, 0.7152, 0.0722));
    c = mix(half3(lum), c, half(saturation)) * half(1.0 + lift * (1.0 - lum));
    c = mix(c, tint.rgb, tint.a);
    float below = -sd;
    if (innerShade.a > 0.0) below = -sdgShape(coord - shadeDrop(), rect, radii, corner).z;
    c = edgeOn(c, backdrop, normal, -sd, below);
    c = clamp(c, half3(0.0), half3(1.0));
    return half4(c * a, a) * half(coverage);
}
"""

    /**
     * The group's one shadow, from the same field as the glass (its squircles and its necks), as a
     * paint shader drawn beside the effect: no backdrop margin, no outline path, no Z pass.
     */
    const val Shadow: String =
        Field +
            """
uniform float2 offset;
uniform float radius;
layout(color) uniform half4 color;

half4 main(float2 coord) {
    float2 c;
    // Skip the offset field evaluation completely for interior pixels covered by the glass.
    float sdSelf = field(coord, c).z;
    if (sdSelf <= -1.0) return half4(0.0);
    float sd = field(coord - offset, c).z;
    float a = 1.0 - smoothstep(-radius * 0.3, radius, sd);
    // Only outside the glass: translucent glass (frost over nothing) isn't darkened from below.
    a *= smoothstep(-1.0, 1.0, sdSelf);
    half alpha = color.a * half(a * a);
    return half4(color.rgb * alpha, alpha); // the color uniform is unpremultiplied
}
"""
}

/**
 * When the tone may be read. The copy waits for the GPU on the render thread (about 10 ms on a
 * Snapdragon 695), so it costs a moving screen a frame: it is made once the screen has been still
 * for a moment. While content keeps scrolling under glass at rest it is made four times a second,
 * the first time a quarter second in. While the glass itself moves (a menu opening, a sheet under
 * the finger) it waits for the glass to rest, a second at most.
 */
internal class TonePacer {
    private var lastSample = NEVER
    private var lastChange = NEVER
    private var changingSince = NEVER
    private var lastMove = NEVER
    private var movingSince = NEVER

    /** A frame changed what's beneath some glass; [moving]: some glass moved in it. */
    fun changed(now: Long, moving: Boolean) {
        if (now - lastChange > STILL) changingSince = now
        lastChange = now
        if (moving) {
            if (now - lastMove > STILL) movingSince = now
            lastMove = now
        }
    }

    /** When the next copy may be made, as things stand at [now]. */
    fun due(now: Long): Long {
        val still = lastChange + STILL
        val latest =
            if (now - lastMove <= STILL) movingSince + MOVING_MAX else changingSince + INTERVAL
        return maxOf(minOf(still, latest), lastSample + INTERVAL)
    }

    fun sampled(now: Long) {
        lastSample = now
    }

    companion object {
        /** Far enough back to be over, near enough not to overflow. */
        private const val NEVER = Long.MIN_VALUE / 2
        const val INTERVAL = 250_000_000L
        const val STILL = 50_000_000L
        const val MOVING_MAX = 1_000_000_000L
    }
}

/**
 * One luminance sampler per window (LENS.md §10 decision 4, §13 decision 3): how light the content
 * around each glass surface that asked for its tone is, from an asynchronous `PixelCopy` of the
 * frame the window last presented, scaled down to an eighth, read on a background thread, when
 * [TonePacer] says so and only after a frame changed what's beneath some glass. It shares nothing
 * with the window's renderer (no second renderer drawing live RenderNodes, no sync on the UI
 * thread). It measures a ring just outside each glass, never the glass itself, so a label changing
 * color on it can't feed back; the glass's tint is mixed in after.
 */
@TargetApi(31)
internal class GlassToneSampler(
    private val host: CrowView,
    private val window: android.view.Window,
) {
    private val thread = android.os.HandlerThread("crow-glass-tone").apply { start() }
    private val worker = android.os.Handler(thread.looper)
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val inFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var destroyed = false
    private var bitmap: android.graphics.Bitmap? = null
    private val pacer = TonePacer()
    private var trailing = false
    private var lastSurfaces: List<GlassSurface> = emptyList()
    private val loc = IntArray(2)
    private var pixels = IntArray(0) // the worker's scratch copy of the bitmap

    /** One tone to measure: its ring in the scaled copy's pixels, and the glass over it. */
    private class Request(
        val tone: crow.ui.GlassTone,
        val l: Int,
        val t: Int,
        val r: Int,
        val b: Int,
        val il: Int,
        val it: Int,
        val ir: Int,
        val ib: Int,
        val style: GlassStyle,
    )

    // Samples what the last changed frame left, once the pacer allows (no redraw needed).
    private val trailingSample = Runnable {
        trailing = false
        sampleWhenDue()
    }

    /** Called after a glass frame that changed what's beneath; [moving]: the glass itself moved. */
    fun frameChanged(surfaces: List<GlassSurface>, moving: Boolean) {
        lastSurfaces = surfaces
        pacer.changed(System.nanoTime(), moving)
        // Never from inside the frame: the copy would go ahead of the frame on the render thread.
        if (!trailing) {
            val now = System.nanoTime()
            sampleAfter(maxOf(pacer.due(now) - now, 0L))
        }
    }

    private fun sampleWhenDue() {
        val now = System.nanoTime()
        val wait = pacer.due(now) - now
        if (wait <= 0) sample(lastSurfaces) else sampleAfter(wait)
    }

    private fun sampleAfter(wait: Long) {
        trailing = true
        main.postDelayed(trailingSample, wait / 1_000_000 + 1)
    }

    private fun sample(surfaces: List<GlassSurface>) {
        if (destroyed || !host.isAttachedToWindow) return
        if (inFlight.get()) {
            if (!trailing) {
                trailing = true
                main.postDelayed(trailingSample, TonePacer.INTERVAL / 1_000_000)
            }
            return
        }
        val decor = window.peekDecorView() ?: return
        // A host in a dialog or popup has its own window: copying the activity's would measure
        // the wrong pixels. Such hosts keep their tones (or a LocalSurfaceTone).
        if (host.rootView !== decor) return
        val bw = maxOf(1, decor.width / SCALE)
        val bh = maxOf(1, decor.height / SCALE)
        val bmp =
            bitmap?.takeIf { it.width == bw && it.height == bh }
                ?: android.graphics.Bitmap.createBitmap(
                        bw,
                        bh,
                        android.graphics.Bitmap.Config.ARGB_8888,
                    )
                    .also { bitmap = it }
        // Each tone's ring, from host coordinates to the copy's (an immutable snapshot for the
        // worker).
        host.getLocationInWindow(loc)
        val ring = RING_DP * host.resources.displayMetrics.density
        val requests = ArrayList<Request>()
        for (s in surfaces) s.forEachToneRect { tone, l, t, r, b ->
            val x0 = loc[0] + l
            val y0 = loc[1] + t
            val x1 = loc[0] + r
            val y1 = loc[1] + b
            requests +=
                Request(
                    tone,
                    ((x0 - ring) / SCALE).toInt().coerceIn(0, bw),
                    ((y0 - ring) / SCALE).toInt().coerceIn(0, bh),
                    ((x1 + ring) / SCALE).toInt().coerceIn(0, bw),
                    ((y1 + ring) / SCALE).toInt().coerceIn(0, bh),
                    (x0 / SCALE).toInt(),
                    (y0 / SCALE).toInt(),
                    (x1 / SCALE).toInt(),
                    (y1 / SCALE).toInt(),
                    s.style,
                )
        }
        if (requests.isEmpty()) return
        pacer.sampled(System.nanoTime())
        inFlight.set(true)
        try {
            android.view.PixelCopy.request(
                window,
                bmp,
                { result ->
                    try {
                        if (result == android.view.PixelCopy.SUCCESS && !destroyed)
                            measure(bmp, requests)
                    } finally {
                        inFlight.set(false)
                    }
                },
                worker,
            )
        } catch (e: IllegalArgumentException) {
            inFlight.set(false) // the window has no surface yet (or no longer)
        }
    }

    /**
     * On the worker: each ring's mean luminance, the tint mixed in, posted back to the UI thread.
     */
    private fun measure(bmp: android.graphics.Bitmap, requests: List<Request>) {
        val values = FloatArray(requests.size)
        val bw = bmp.width
        val need = bw * bmp.height
        if (pixels.size < need) pixels = IntArray(need)
        val px = pixels
        bmp.getPixels(px, 0, bw, 0, 0, bw, bmp.height) // one copy, not a JNI call per pixel
        for ((i, q) in requests.withIndex()) {
            var sum = 0f
            var n = 0
            for (y in q.t until q.b) for (x in q.l until q.r) {
                if (x >= q.il && x < q.ir && y >= q.it && y < q.ib) continue // the glass itself
                val c = px[y * bw + x]
                sum +=
                    (0.2126f * (c shr 16 and 0xFF) +
                        0.7152f * (c shr 8 and 0xFF) +
                        0.0722f * (c and 0xFF)) / 255f
                n++
            }
            val around = if (n > 0) sum / n else 0.5f
            values[i] = seenThrough(q.style, around)
        }
        main.post {
            if (destroyed) return@post
            for (i in requests.indices) requests[i].tone.update(values[i])
        }
    }

    fun destroy() {
        destroyed = true
        main.removeCallbacks(trailingSample)
        thread
            .quitSafely() // a copy in flight finishes on the worker first; its results are dropped
    }

    private companion object {
        const val SCALE = 8
        const val RING_DP = 12f

        /** The window hosting [view], when its context is an activity's. */
        fun windowOf(view: android.view.View): android.view.Window? {
            var c: android.content.Context? = view.context
            while (c is android.content.ContextWrapper) {
                if (c is android.app.Activity) return c.window
                c = c.baseContext
            }
            return null
        }
    }

    internal object Factory {
        fun create(host: CrowView): GlassToneSampler? =
            windowOf(host)?.let { GlassToneSampler(host, it) }
    }
}

private fun luminance(c: Int): Float =
    (0.2126f * (c shr 16 and 0xFF) + 0.7152f * (c shr 8 and 0xFF) + 0.0722f * (c and 0xFF)) / 255f

/** How light glass of [style] looks over a page of luminance [beneath] (both 0 to 1). */
internal fun seenThrough(style: GlassStyle, beneath: Float): Float {
    val a = (style.tint ushr 24) / 255f
    val lifted = beneath * (1f + style.lift * (1f - beneath))
    return (lifted * (1f - a) + luminance(style.tint) * a).coerceIn(0f, 1f)
}
