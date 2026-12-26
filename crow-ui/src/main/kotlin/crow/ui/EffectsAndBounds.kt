package crow.ui

import android.annotation.TargetApi
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import crow.motion.Animatable
import crow.motion.Spring
import crow.signals.Lane
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.ui.node.LNode
import crow.ui.node.TransformHandler
import crow.ui.node.setBoundsTranslation
import crow.ui.node.setLayerRenderEffect
import crow.ui.node.setTransformHandler

// --- Hardware Layer Blur & AGSL Subtree Content Shaders (API 31+ RenderEffect) --------------

internal class BlurModifier(
    outer: Modifier,
    private val radiusProvider: () -> Dp,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        renderEffect({ radiusProvider().value }) { dpValue, _ ->
            val px = if (dpValue > 0f) dpValue * env.density else 0f
            node.setLayerBlur(px)
        }
    }
}

/**
 * Applies a hardware GPU Gaussian blur of [radius] (API 31+ `RenderEffect.createBlurEffect`) to
 * this node and its subtree in the layer phase with zero relayout or subtree re-recording. On API
 * 26–30 this modifier is a safe no-op.
 */
public fun Modifier.blur(radius: Dp): Modifier = BlurModifier(this) { radius }

/**
 * Applies a live/animated hardware GPU Gaussian blur whose [radius] lambda is tracked reactively
 * (for example driven by a `crow-motion` spring) with zero relayout or subtree re-recording.
 */
public fun Modifier.blur(radius: () -> Dp): Modifier = BlurModifier(this, radius)

@TargetApi(33)
private object ContentShaderApi33 {
    fun createShader(agsl: String): Any? = runCatching { RuntimeShader(agsl) }.getOrNull()

    fun createEffect(shader: Any, contentUniform: String): Any? = runCatching {
        RenderEffect.createRuntimeShaderEffect(shader as RuntimeShader, contentUniform)
    }
        .getOrNull()
}

internal class ContentShaderModifier(
    outer: Modifier,
    private val agsl: String,
    private val contentUniform: String,
    private val uniforms: ShaderUniforms.() -> Unit,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        if (Build.VERSION.SDK_INT < 33) return
        val shader = ContentShaderApi33.createShader(agsl) ?: return
        val scope = ShaderUniforms()
        val sizeSignal = externalSignal(0L, lane = Lane.Immediate)
        node.onSizeChanged { w, h ->
            sizeSignal.value = (w.toLong() shl 32) or (h.toLong() and 0xFFFFFFFFL)
        }
        renderEffect({
            val packed = sizeSignal.value
            val w = (packed ushr 32).toInt().let { if (it > 0) it else node.measuredWidth }
            val h = packed.toInt().let { if (it > 0) it else node.measuredHeight }
            if (w <= 0 || h <= 0) return@renderEffect null
            scope.width = w.toFloat()
            scope.height = h.toFloat()
            scope.runtimeShader = shader
            try {
                scope.uniforms()
            } finally {
                scope.runtimeShader = null
            }
            ContentShaderApi33.createEffect(shader, contentUniform)
        }) { effect, _ ->
            node.setLayerRenderEffect(effect)
        }
        onCleanup { node.setLayerRenderEffect(null) }
    }
}

/**
 * Applies a custom Android AGSL `RuntimeShader` as a post-processing `RenderEffect` over this
 * node's rendered subtree on API 33+ (Android 13+).
 *
 * The AGSL source must declare `uniform shader <contentUniform>;` (default `"content"`). Any signal
 * reads inside [uniforms] re-apply the shader purely in the layer phase at 120 Hz without
 * re-measuring or re-recording children. Safe no-op on API < 33.
 */
public fun Modifier.contentShader(
    agsl: String,
    contentUniform: String = "content",
    uniforms: ShaderUniforms.() -> Unit = {},
): Modifier = ContentShaderModifier(this, agsl, contentUniform, uniforms)

// --- Layer-Phase Bounds Position Animation (animateBounds) ----------------------------------

/**
 * Lets the owner of a node steer its [Modifier.animateBounds]: [absorbWhile] makes placement shifts
 * apply at once (a reorder drag already moves the item under the finger), and [springFrom] starts
 * the spring from an offset (a dropped item settling into its slot).
 */
internal class BoundsAnimationControl(@JvmField val absorbWhile: () -> Boolean) {
    internal var kick: ((dx: Float, dy: Float) -> Unit)? = null

    /** Offsets the node by ([dx], [dy]) now and springs it back to its layout position. */
    fun springFrom(dx: Float, dy: Float) {
        kick?.invoke(dx, dy)
    }
}

internal class AnimateBoundsModifier(
    outer: Modifier,
    private val spring: Spring,
    private val control: BoundsAnimationControl? = null,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val owner = crow.signals.currentOwner()
        val animX = Animatable(0f, threshold = 0.5f)
        val animY = Animatable(0f, threshold = 0.5f)
        var initialized = false
        var lastX = 0
        var lastY = 0

        fun kick(dx: Float, dy: Float) {
            val startX = animX.peek() + dx
            val startY = animY.peek() + dy
            animX.snapTo(startX, velocity = animX.velocity)
            animY.snapTo(startY, velocity = animY.velocity)
            // Apply immediately in this frame so there is zero 1-frame jump before the next flush.
            node.setBoundsTranslation(startX, startY)
            animX.animateTo(0f, spring)
            animY.animateTo(0f, spring)
        }
        control?.kick = ::kick

        node.onPlaced { x, y, _, _ ->
            if (!initialized) {
                initialized = true
                lastX = x
                lastY = y
                return@onPlaced
            }
            val dx = lastX - x
            val dy = lastY - y
            lastX = x
            lastY = y
            if (owner != null && !owner.isActive) return@onPlaced
            if (control != null && control.absorbWhile()) return@onPlaced
            if (dx != 0 || dy != 0) kick(dx.toFloat(), dy.toFloat())
        }

        if (owner != null) {
            node.captureNodeOwner(owner)
            renderEffect({ owner.active.value }) { active, prev ->
                if (!active && prev == true) {
                    if (animX.isRunning) animX.snapTo(0f)
                    if (animY.isRunning) animY.snapTo(0f)
                    node.setBoundsTranslation(0f, 0f)
                }
            }
        }

        renderEffect({
            val tx = animX.value
            val ty = animY.value
            (tx.toRawBits().toLong() shl 32) or (ty.toRawBits().toLong() and 0xFFFFFFFFL)
        }) { packed, prev ->
            val tx = Float.fromBits((packed ushr 32).toInt())
            val ty = Float.fromBits(packed.toInt())
            if (prev == null && tx == 0f && ty == 0f) return@renderEffect
            node.setBoundsTranslation(tx, ty)
        }

        onCleanup {
            control?.kick = null
            if (animX.isRunning) animX.snapTo(0f)
            if (animY.isRunning) animY.snapTo(0f)
            node.setBoundsTranslation(0f, 0f)
        }
    }
}

/**
 * Animates position changes of this node smoothly in the hardware layer phase on [spring] whenever
 * layout places it at a new coordinate (for example when items reorder, insert, or toggle
 * visibility in a `Column`, `Row`, `FlowRow`, or `LazyColumn`).
 *
 * Runs strictly via `RenderNode` translation with zero extra layout passes per animation frame.
 */
public fun Modifier.animateBounds(spring: Spring = Spring.Default): Modifier =
    AnimateBoundsModifier(this, spring)

// --- Multi-Touch Transform Gestures (Pinch-to-Zoom, Pan, Rotate) ----------------------------

/**
 * Consumer of multi-touch pinch-to-zoom, 2-finger pan, and rotation deltas for
 * [Modifier.transformable].
 */
public interface TransformableState {
    /**
     * Receives incremental multi-touch deltas on the UI thread:
     * - [zoomChange]: multiplicative scale ratio (`1f` = no zoom change, `> 1f` = zoom in).
     * - [panChange]: 2-finger centroid movement in pixels.
     * - [rotationChange]: clockwise rotation delta in degrees.
     */
    public fun onTransformation(zoomChange: Float, panChange: Offset, rotationChange: Float)
}

/**
 * Creates a [TransformableState] forwarding multi-touch pinch, pan, and rotation deltas to
 * [onTransformation].
 */
public fun TransformableState(
    onTransformation: (zoomChange: Float, panChange: Offset, rotationChange: Float) -> Unit
): TransformableState =
    object : TransformableState {
        override fun onTransformation(zoomChange: Float, panChange: Offset, rotationChange: Float) {
            onTransformation(zoomChange, panChange, rotationChange)
        }
    }

internal class TransformableModifier(
    outer: Modifier,
    private val state: TransformableState,
    private val lockRotationOnZoomPan: Boolean,
    private val enabled: Boolean,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.setTransformHandler(
            TransformHandler(
                onTransform = state::onTransformation,
                lockRotationOnZoomPan = lockRotationOnZoomPan,
                enabled = enabled,
            )
        )
    }
}

/**
 * Recognizes multi-touch pinch-to-zoom, two-finger pan, and rotation gestures on this node and
 * feeds incremental deltas into [state] on the UI thread (ideal for photo/video lightboxes and
 * zoomable canvases).
 *
 * When [lockRotationOnZoomPan] is `true`, [TransformableState.onTransformation] always receives
 * `0f` for `rotationChange` so image zoomers stay level while zooming and panning.
 */
public fun Modifier.transformable(
    state: TransformableState,
    lockRotationOnZoomPan: Boolean = false,
    enabled: Boolean = true,
): Modifier = TransformableModifier(this, state, lockRotationOnZoomPan, enabled)
