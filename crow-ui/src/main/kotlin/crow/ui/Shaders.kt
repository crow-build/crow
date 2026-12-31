package crow.ui

import android.annotation.TargetApi
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.View
import crow.motion.Motion
import crow.runtime.Props
import crow.runtime.liveProp
import crow.signals.Disposable
import crow.signals.Owner
import crow.signals.Prop
import crow.signals.reaction
import crow.signals.renderEffect
import crow.signals.runWithOwner
import crow.signals.untrack
import crow.ui.node.LNode
import crow.ui.node.PlatformHost
import crow.ui.node.anchorSurface
import crow.ui.node.ensureDrawReaction
import crow.ui.node.hostBeforeDraw
import crow.ui.node.obtainShaderCache
import crow.ui.node.setBrushBackground
import crow.ui.node.visibleBoundsInRoot
import kotlin.math.max

internal val TileMode.platform: Shader.TileMode
    get() =
        when (this) {
            TileMode.Clamp -> Shader.TileMode.CLAMP
            TileMode.Repeat -> Shader.TileMode.REPEAT
            TileMode.Mirror -> Shader.TileMode.MIRROR
        }

internal fun setPlatformShaderFloat(shader: Any, name: String, value: Float) {
    AgslApi33.setFloat(shader, name, value)
}

internal fun setPlatformShaderFloat2(shader: Any, name: String, x: Float, y: Float) {
    AgslApi33.setFloat2(shader, name, x, y)
}

internal fun setPlatformShaderFloat3(shader: Any, name: String, x: Float, y: Float, z: Float) {
    AgslApi33.setFloat3(shader, name, x, y, z)
}

internal fun setPlatformShaderFloat4(
    shader: Any,
    name: String,
    x: Float,
    y: Float,
    z: Float,
    w: Float,
) {
    AgslApi33.setFloat4(shader, name, x, y, z, w)
}

internal fun setPlatformShaderFloatArray(shader: Any, name: String, values: FloatArray) {
    AgslApi33.setFloatArray(shader, name, values)
}

internal fun setPlatformShaderInt(shader: Any, name: String, value: Int) {
    AgslApi33.setInt(shader, name, value)
}

internal fun setPlatformShaderInt2(shader: Any, name: String, x: Int, y: Int) {
    AgslApi33.setInt2(shader, name, x, y)
}

internal fun setPlatformShaderInt3(shader: Any, name: String, x: Int, y: Int, z: Int) {
    AgslApi33.setInt3(shader, name, x, y, z)
}

internal fun setPlatformShaderInt4(shader: Any, name: String, x: Int, y: Int, z: Int, w: Int) {
    AgslApi33.setInt4(shader, name, x, y, z, w)
}

internal fun setPlatformShaderIntArray(shader: Any, name: String, values: IntArray) {
    AgslApi33.setIntArray(shader, name, values)
}

internal fun setPlatformShaderColor(shader: Any, name: String, argb: Int) {
    AgslApi33.setColor(shader, name, argb)
}

internal class BrushBackgroundModifier(
    outer: Modifier,
    private val brush: Brush,
    private val brushProp: Prop<Brush>?,
    private val shape: Shape,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val stage = node.anchorSurface()
        val makeReaction = { reaction { node.invalidateDraw() } }
        if (node.has(LNode.F_HAS_BG)) {
            val paint = stackBackground(node, env, stage, shape)
            // A shader's uniforms are read while drawing, so the draw must be tracked.
            if (brushProp != null || brush is ShaderBrush) node.ensureDrawReaction(makeReaction)
            if (brushProp == null) paint.setBrush(brush)
            else renderEffect({ brushProp.get() }) { b, _ -> paint.setBrush(b) }
            return
        }
        applyShape(node, env, shape)
        node.markBackground(stage)
        if (brushProp == null) {
            node.setBrushBackground(brush, makeReaction, alwaysTrack = false)
        } else {
            val initial = untrack { brushProp.get() }
            // Ensure the node's drawReaction is created in the mounting owner even if the initial
            // brush is a SolidColor and later switches to a ShaderBrush.
            node.setBrushBackground(initial, makeReaction, alwaysTrack = true)
            renderEffect({ brushProp.get() }) { b, _ ->
                node.setBrushBackground(b, makeReaction, alwaysTrack = false)
            }
        }
    }
}

/**
 * Fills the node's box with [brush] in [shape] (draw phase; RFC §8.4).
 *
 * [brush] is a live `@Props` parameter: changing it redraws in the draw phase without remounting
 * (while [shape] is read once at mount). When [brush] is a [ShaderBrush], its `uniforms` block runs
 * in the node's tracked draw pass so animated or reactive uniforms re-record only this node.
 */
@Props
public fun Modifier.background(brush: Brush, shape: Shape = Shape.Rectangle): Modifier =
    BrushBackgroundModifier(this, brush, liveProp(brush), shape)

// --- Per-node shader cache and uTime clock ---------------------------------------------------

/**
 * Isolates all `android.graphics.RuntimeShader` references so pre-API 33 class verification never
 * attempts to resolve `RuntimeShader`.
 */
@TargetApi(33)
private object AgslApi33 {
    fun create(agsl: String): Shader = RuntimeShader(agsl)

    fun setFloat(shader: Any, name: String, value: Float) {
        (shader as RuntimeShader).setFloatUniform(name, value)
    }

    fun setFloat2(shader: Any, name: String, x: Float, y: Float) {
        (shader as RuntimeShader).setFloatUniform(name, x, y)
    }

    fun setFloat3(shader: Any, name: String, x: Float, y: Float, z: Float) {
        (shader as RuntimeShader).setFloatUniform(name, x, y, z)
    }

    fun setFloat4(shader: Any, name: String, x: Float, y: Float, z: Float, w: Float) {
        (shader as RuntimeShader).setFloatUniform(name, x, y, z, w)
    }

    fun setFloatArray(shader: Any, name: String, values: FloatArray) {
        (shader as RuntimeShader).setFloatUniform(name, values)
    }

    fun setInt(shader: Any, name: String, value: Int) {
        (shader as RuntimeShader).setIntUniform(name, value)
    }

    fun setInt2(shader: Any, name: String, x: Int, y: Int) {
        (shader as RuntimeShader).setIntUniform(name, x, y)
    }

    fun setInt3(shader: Any, name: String, x: Int, y: Int, z: Int) {
        (shader as RuntimeShader).setIntUniform(name, x, y, z)
    }

    fun setInt4(shader: Any, name: String, x: Int, y: Int, z: Int, w: Int) {
        (shader as RuntimeShader).setIntUniform(name, x, y, z, w)
    }

    fun setIntArray(shader: Any, name: String, values: IntArray) {
        (shader as RuntimeShader).setIntUniform(name, values)
    }

    fun setColor(shader: Any, name: String, argb: Int) {
        val rs = shader as RuntimeShader
        try {
            rs.setColorUniform(name, argb)
        } catch (_: IllegalArgumentException) {
            // Plain `uniform half4`/`float4` without `layout(color)` (e.g. SkSL / Robolectric).
            val a = ((argb ushr 24) and 0xFF) / 255f
            val r = ((argb ushr 16) and 0xFF) / 255f
            val g = ((argb ushr 8) and 0xFF) / 255f
            val b = (argb and 0xFF) / 255f
            rs.setFloatUniform(name, r, g, b, a)
        }
    }
}

/**
 * Per-node cache of platform [Shader] instances (gradients and `RuntimeShader`s) plus the node's
 * `uTime` clock state. Lives lazily in `NodeExt` so nodes without brushes pay nothing.
 */
internal class NodeShaderCache(private val node: LNode) {
    private class Entry(
        val brush: Brush,
        var width: Float,
        var height: Float,
        var shader: Shader,
    )

    private var entries: ArrayList<Entry>? = null
    private val uniforms = ShaderUniforms()
    internal var timer: ShaderTimer? = null

    /** Applies [brush] to [paint] for a local drawing area of [width] × [height] px. */
    fun applyTo(
        paint: Paint,
        brush: Brush,
        width: Float,
        height: Float,
        hardwareAccelerated: Boolean,
    ) {
        when (brush) {
            is SolidColor -> {
                paint.shader = null
                paint.color = brush.color
            }
            is LinearGradient -> {
                paint.color = OPAQUE_BLACK
                paint.shader = obtainLinear(brush, width, height)
            }
            is RadialGradient -> {
                paint.color = OPAQUE_BLACK
                paint.shader = obtainRadial(brush, width, height)
            }
            is SweepGradient -> {
                paint.color = OPAQUE_BLACK
                paint.shader = obtainSweep(brush, width, height)
            }
            is ShaderBrush -> {
                // RuntimeShader requires API 33+ and a hardware-accelerated Canvas (software
                // canvases throw IllegalArgumentException if given a RuntimeShader).
                if (Build.VERSION.SDK_INT < 33 || !hardwareAccelerated) {
                    applyTo(paint, brush.fallback, width, height, hardwareAccelerated)
                    return
                }
                val shader = obtainRuntime(brush)
                if (brush.hasTimeUniform) {
                    val t = timer ?: ShaderTimer(node).also { timer = it }
                    AgslApi33.setFloat(shader, "uTime", t.elapsedSeconds)
                    t.onDrawn()
                }
                val u = uniforms
                u.width = width
                u.height = height
                u.runtimeShader = shader
                try {
                    brush.uniforms.invoke(u)
                } finally {
                    u.runtimeShader = null
                }
                paint.color = OPAQUE_BLACK
                paint.shader = shader
            }
        }
    }

    /** Returns the cached platform [Shader] for [brush] on this node, or null if not yet drawn. */
    internal fun cachedShader(brush: Brush): Shader? = findEntry(brush)?.shader

    /** Pauses this node's `uTime` timer (node disposed or animations cancelled). */
    fun pause() {
        val t = timer ?: return
        t.dispose()
        ShaderClock.remove(t)
    }

    private fun findEntry(brush: Brush): Entry? {
        val list = entries ?: return null
        val byIdentity = brush is ShaderBrush
        for (i in 0 until list.size) {
            val e = list[i]
            if (if (byIdentity) e.brush === brush else e.brush == brush) return e
        }
        return null
    }

    private fun storeEntry(brush: Brush, width: Float, height: Float, shader: Shader): Shader {
        val list = entries ?: ArrayList<Entry>(2).also { entries = it }
        // Bound per-node shader entries so animated/dynamic brushes never leak native Shaders.
        if (list.size >= MAX_CACHED_SHADERS) list.removeAt(0)
        list.add(Entry(brush, width, height, shader))
        return shader
    }

    private fun obtainLinear(brush: LinearGradient, width: Float, height: Float): Shader {
        val existing = findEntry(brush)
        if (
            existing != null &&
                (!brush.dependsOnSize || (existing.width == width && existing.height == height))
        ) {
            return existing.shader
        }
        val sx = resolveCoord(brush.startX, width)
        val sy = resolveCoord(brush.startY, height)
        val ex = resolveCoord(brush.endX, width)
        val ey = resolveCoord(brush.endY, height)
        val shader =
            android.graphics.LinearGradient(
                sx,
                sy,
                ex,
                ey,
                brush.colorArray,
                brush.stopArray,
                brush.tileMode.platform,
            )
        if (existing != null) {
            existing.width = width
            existing.height = height
            existing.shader = shader
            return shader
        }
        return storeEntry(brush, width, height, shader)
    }

    private fun obtainRadial(brush: RadialGradient, width: Float, height: Float): Shader {
        val existing = findEntry(brush)
        if (
            existing != null &&
                (!brush.dependsOnSize || (existing.width == width && existing.height == height))
        ) {
            return existing.shader
        }
        val cx = if (brush.centerX.isFinite()) brush.centerX else width * 0.5f
        val cy = if (brush.centerY.isFinite()) brush.centerY else height * 0.5f
        val r =
            (if (brush.radius.isFinite()) brush.radius else max(width, height) * 0.5f)
                .coerceAtLeast(MIN_RADIUS)
        val shader =
            android.graphics.RadialGradient(
                cx,
                cy,
                r,
                brush.colorArray,
                brush.stopArray,
                brush.tileMode.platform,
            )
        if (existing != null) {
            existing.width = width
            existing.height = height
            existing.shader = shader
            return shader
        }
        return storeEntry(brush, width, height, shader)
    }

    private fun obtainSweep(brush: SweepGradient, width: Float, height: Float): Shader {
        val existing = findEntry(brush)
        if (
            existing != null &&
                (!brush.dependsOnSize || (existing.width == width && existing.height == height))
        ) {
            return existing.shader
        }
        val cx = if (brush.centerX.isFinite()) brush.centerX else width * 0.5f
        val cy = if (brush.centerY.isFinite()) brush.centerY else height * 0.5f
        val shader =
            android.graphics.SweepGradient(
                cx,
                cy,
                brush.colorArray,
                brush.stopArray,
            )
        if (existing != null) {
            existing.width = width
            existing.height = height
            existing.shader = shader
            return shader
        }
        return storeEntry(brush, width, height, shader)
    }

    private fun obtainRuntime(brush: ShaderBrush): Shader {
        val existing = findEntry(brush)
        if (existing != null) return existing.shader
        return storeEntry(brush, 0f, 0f, AgslApi33.create(brush.agsl))
    }

    private fun resolveCoord(coord: Float, size: Float): Float =
        if (coord.isFinite()) coord else size

    private companion object {
        const val OPAQUE_BLACK = 0xFF000000.toInt()
        const val MIN_RADIUS = 0.001f
        const val MAX_CACHED_SHADERS = 8
    }
}

/**
 * Configures [paint] for [brush] using [node]'s per-node shader cache (or a direct fallback if
 * unowned).
 */
internal fun applyBrushToPaint(
    node: LNode?,
    paint: Paint,
    brush: Brush,
    width: Float,
    height: Float,
    hardwareAccelerated: Boolean,
) {
    if (brush is SolidColor) {
        paint.shader = null
        paint.color = brush.color
        return
    }
    if (node != null) {
        node.obtainShaderCache().applyTo(paint, brush, width, height, hardwareAccelerated)
        return
    }
    // Unowned DrawScope fallback (should not happen during normal LNode draws).
    when (brush) {
        is LinearGradient -> {
            val sx = if (brush.startX.isFinite()) brush.startX else width
            val sy = if (brush.startY.isFinite()) brush.startY else height
            val ex = if (brush.endX.isFinite()) brush.endX else width
            val ey = if (brush.endY.isFinite()) brush.endY else height
            paint.color = 0xFF000000.toInt()
            paint.shader =
                android.graphics.LinearGradient(
                    sx,
                    sy,
                    ex,
                    ey,
                    brush.colorArray,
                    brush.stopArray,
                    brush.tileMode.platform,
                )
        }
        is RadialGradient -> {
            val cx = if (brush.centerX.isFinite()) brush.centerX else width * 0.5f
            val cy = if (brush.centerY.isFinite()) brush.centerY else height * 0.5f
            val r =
                (if (brush.radius.isFinite()) brush.radius else max(width, height) * 0.5f)
                    .coerceAtLeast(0.001f)
            paint.color = 0xFF000000.toInt()
            paint.shader =
                android.graphics.RadialGradient(
                    cx,
                    cy,
                    r,
                    brush.colorArray,
                    brush.stopArray,
                    brush.tileMode.platform,
                )
        }
        is SweepGradient -> {
            val cx = if (brush.centerX.isFinite()) brush.centerX else width * 0.5f
            val cy = if (brush.centerY.isFinite()) brush.centerY else height * 0.5f
            paint.color = 0xFF000000.toInt()
            paint.shader = android.graphics.SweepGradient(cx, cy, brush.colorArray, brush.stopArray)
        }
        is ShaderBrush ->
            applyBrushToPaint(null, paint, brush.fallback, width, height, hardwareAccelerated)
        is SolidColor -> Unit
    }
}

/**
 * Tracks elapsed `uTime` seconds for a single [LNode] drawing a time-driven [ShaderBrush]. Advances
 * on [Motion.clock] while the node is shown, not dormant, and on screen, and pauses cleanly
 * otherwise.
 *
 * On screen means some of the node is inside its window and every clipping ancestor (a scroll
 * container scrolled past it, a screen sliding out). An animated node usually has its own layer,
 * which scrolling only moves and never re-records, so a timer that paused off screen can't count on
 * drawing again to wake up: it parks on the host's before-draw hooks instead and re-arms on the
 * first frame the node is back in view.
 */
internal class ShaderTimer(internal val node: LNode) {
    internal var elapsedSeconds: Float = 0f
        private set

    private var lastFrameNanos: Long = -1L
    private var drawnRoot: LNode? = null
    private var subscribedOwner: Owner? = null
    private var ownerSubscription: Disposable? = null
    private var parkedOn: PlatformHost? = null
    private val bounds = IntArray(4)
    private val wakeWhenVisible: () -> Unit = {
        val host = parkedOn
        if (host == null || drawnRoot?.host !== host) {
            unpark() // detached from the host it parked on: nothing left to wake for
        } else if (isShownAndActive() && isOnScreen()) {
            unpark()
            ShaderClock.arm(this)
            node.invalidateDraw()
        }
    }

    fun onDrawn() {
        val root = rootOf(node)
        drawnRoot = root
        ensureOwnerSubscription()
        when {
            !isShownAndActive() -> pause()
            !isOnScreen() -> pauseUntilVisible()
            else -> {
                unpark()
                ShaderClock.arm(this)
            }
        }
    }

    /**
     * Whether any of the node is visible in its window, after the scroll offsets, layer translations
     * and clips of its ancestors (see [visibleBoundsInRoot]).
     */
    fun isOnScreen(): Boolean {
        val root = drawnRoot ?: return false
        if (!node.visibleBoundsInRoot(bounds)) return false
        return bounds[2] > 0 &&
            bounds[3] > 0 &&
            bounds[0] < root.measuredWidth &&
            bounds[1] < root.measuredHeight
    }

    /** Stops advancing and waits, on the host's before-draw hooks, for the node to come into view. */
    fun pauseUntilVisible() {
        pause()
        if (parkedOn != null) return
        val host = drawnRoot?.host ?: return
        parkedOn = host
        host.hostBeforeDraw += wakeWhenVisible
    }

    private fun unpark() {
        val host = parkedOn ?: return
        parkedOn = null
        host.hostBeforeDraw -= wakeWhenVisible
    }

    private fun ensureOwnerSubscription() {
        val owner = node.resolvedOwner() ?: return
        if (owner === subscribedOwner || owner.isDisposed) return
        ownerSubscription?.dispose()
        subscribedOwner = owner
        runWithOwner(owner) {
            ownerSubscription =
                // Pausing needs nothing here: every tick checks isShownAndActive(). Waking does,
                // since a parked timer only re-arms when its node draws again.
                renderEffect({ owner.active.value }) { active, prev ->
                    if (active && prev == false && drawnRoot != null && isShownAndActive()) {
                        if (isOnScreen()) {
                            ShaderClock.arm(this@ShaderTimer)
                            node.invalidateDraw()
                        } else {
                            pauseUntilVisible()
                        }
                    }
                }
        }
    }

    fun isShownAndActive(): Boolean {
        var cur: LNode? = node
        var root: LNode? = null
        while (cur != null) {
            if (cur.isDormant || cur.isHidden || cur.isUnplaced) return false
            val o = cur.directOwner()
            if (o != null && !o.isActive) return false
            val p = cur.parent
            if (p == null) root = cur
            cur = p
        }
        if (root == null || root !== drawnRoot) return false
        val h = root.host
        if (h != null && (h.root !== root || h.visibility != View.VISIBLE)) return false
        return true
    }

    fun advance(frameNanos: Long) {
        val dt =
            if (lastFrameNanos < 0L) {
                FRAME_SECONDS
            } else {
                ((frameNanos - lastFrameNanos) / 1e9).coerceIn(0.0, MAX_STEP_SECONDS)
            }
        lastFrameNanos = frameNanos
        elapsedSeconds += (dt * Motion.timeScale).toFloat()
    }

    fun pause() {
        lastFrameNanos = -1L
    }

    fun dispose() {
        pause()
        unpark()
        ownerSubscription?.dispose()
        ownerSubscription = null
        subscribedOwner = null
    }

    private fun rootOf(from: LNode): LNode {
        var cur = from
        while (true) cur = cur.parent ?: return cur
    }

    private companion object {
        const val FRAME_SECONDS = 1.0 / 60.0
        const val MAX_STEP_SECONDS = 0.1
    }
}

/**
 * Drives `uTime` updates for all visible, non-dormant shader nodes from [Motion.clock] with a
 * single shared frame request. Each tick advances active timers and invalidates their nodes; a
 * timer re-arms only when its node actually draws again, so hidden, dormant, or detached nodes stop
 * requesting frames immediately.
 */
internal object ShaderClock {
    private val armed = LinkedHashSet<ShaderTimer>()
    private val scratch = ArrayList<ShaderTimer>()
    /**
     * The clock a frame was requested from, until it ticks (a swapped clock gets its own request).
     */
    private var requestedOn: crow.motion.FrameClock? = null

    internal val hasArmed: Boolean
        get() = armed.isNotEmpty()

    fun arm(timer: ShaderTimer) {
        armed += timer
        request()
    }

    fun remove(timer: ShaderTimer) {
        armed.remove(timer)
    }

    /** Drops and pauses any armed timers whose nodes became dormant, hidden, or detached. */
    fun pruneInactive() {
        if (armed.isEmpty()) return
        val it = armed.iterator()
        while (it.hasNext()) {
            val t = it.next()
            if (!t.isShownAndActive()) {
                t.pause()
                it.remove()
            }
        }
    }

    private fun request() {
        if (armed.isEmpty()) return
        val clock = Motion.clock ?: return
        if (Motion.timeScale <= 0f) return
        if (requestedOn === clock) return
        requestedOn = clock
        clock.requestFrame(::tick)
    }

    private fun tick(frameNanos: Long) {
        requestedOn = null
        if (armed.isEmpty()) return
        scratch.clear()
        scratch.addAll(armed)
        armed.clear()
        for (i in 0 until scratch.size) {
            val timer = scratch[i]
            if (!timer.isShownAndActive()) {
                timer.pause()
            } else if (!timer.isOnScreen()) {
                // Scrolled or slid out of view: no frames until it comes back.
                timer.pauseUntilVisible()
            } else {
                timer.advance(frameNanos)
                timer.node.invalidateDraw()
            }
        }
        scratch.clear()
        // Do not request another frame here: each invalidated node re-arms when it actually draws.
    }

    /** Test support: clear any pending shader timers between tests. */
    internal fun reset() {
        for (t in armed) t.pause()
        armed.clear()
        scratch.clear()
        requestedOn = null
    }
}
