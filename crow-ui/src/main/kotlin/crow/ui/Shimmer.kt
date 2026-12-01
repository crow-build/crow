package crow.ui

import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import crow.runtime.Props
import crow.runtime.isLiveProp
import crow.signals.untrack
import crow.ui.node.LNode
import crow.ui.node.TextFieldNode
import crow.ui.node.TextNode
import kotlin.math.max
import kotlin.time.Duration.Companion.milliseconds

private val SHIMMER_PERIOD = 2000.milliseconds
private val SHIMMER_STOPS = floatArrayOf(0f, 0.5f, 1f)
private const val SHIMMER_BAND_WIDTH_FRACTION = 0.45f
private const val SHIMMER_MIN_BAND_HEIGHT_MULT = 2.5f
private const val SHIMMER_OPAQUE_BLACK = 0xFF000000.toInt()
private const val SHIMMER_NON_ZERO_EPSILON = 1e-4f

/**
 * Animates a highlight band sweeping endlessly across a [Text]'s glyphs every 2 seconds (draw phase
 * only, zero re-measure, zero per-frame allocations after warm-up).
 *
 * The highlight color is derived automatically from the text's live effective color (`Text(color)`,
 * `TextStyle.color`, or [LocalContentColor]). The sweep travels left-to-right in LTR and
 * right-to-left in RTL, pauses while the owning scope is inactive, and stops (drawing plain text
 * with no scheduled frames) when [enabled] is `false` or reduced motion / zero animator duration
 * scale is active.
 *
 * [enabled] is live (`@Props`): toggling it switches cleanly between shimmering and plain text in
 * place without remounting or re-measuring.
 *
 * Meant for single-line labels ("Thinking", "Generating image"), which allocate nothing per frame.
 * Wrapped text works too but costs about 300 B per frame: moving a shader on Android re-creates its
 * native instance.
 */
@Props
public fun Modifier.shimmer(enabled: Boolean = true): Modifier =
    ShimmerModifier(
        outer = this,
        initialEnabled = untrack { enabled },
        liveEnabled =
            if (isLiveProp(enabled)) {
                { enabled }
            } else {
                null
            },
    )

private class ShimmerModifier(
    outer: Modifier,
    private val initialEnabled: Boolean,
    private val liveEnabled: (() -> Boolean)?,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val target = (node as? TextNode) ?: (node as? TextFieldNode)?.textNode ?: return
        val enabledCheck =
            liveEnabled
                ?: if (initialEnabled) null
                else {
                    // Statically disabled: attach nothing and schedule no frames.
                    return
                }
        val runner =
            attachLoopingPhase(
                period = SHIMMER_PERIOD,
                reducedMotionPhase = -1f,
                enabled = enabledCheck,
                onTick = { target.invalidateDraw() },
            )
        target.setShimmer(TextShimmerState(runner))
    }
}

/**
 * Per-node shimmer shader state attached to a [TextNode] by [Modifier.shimmer].
 *
 * Caches a single `android.graphics.LinearGradient` for the current `(baseColor, bandWidth)` and
 * translates it on every frame via a pre-allocated [Matrix] (`Shader.setLocalMatrix`), allocating
 * zero bytes per frame in steady state.
 */
internal class TextShimmerState(internal val runner: LoopingPhaseRunner) {
    private val colors = IntArray(3)
    private val matrix = Matrix()
    private var cachedColor: Int = 0
    private var cachedBandWidth: Float = -1f
    private var cachedShader: android.graphics.LinearGradient? = null

    private fun obtainShader(baseColor: Int, bandW: Float): android.graphics.LinearGradient {
        val existing = cachedShader
        if (existing != null && cachedColor == baseColor && cachedBandWidth == bandW) {
            return existing
        }
        val highlight = deriveShimmerHighlight(baseColor)
        colors[0] = baseColor
        colors[1] = highlight
        colors[2] = baseColor
        val shader =
            android.graphics.LinearGradient(
                0f,
                0f,
                bandW,
                0f,
                colors,
                SHIMMER_STOPS,
                Shader.TileMode.CLAMP,
            )
        cachedShader = shader
        cachedColor = baseColor
        cachedBandWidth = bandW
        return shader
    }

    /**
     * Fast path for single-line `drawTextRun`: binds the cached [android.graphics.LinearGradient]
     * without mutating its `localMatrix` (avoiding Android's `discardNativeInstance` and
     * `NativeAllocationRegistry` cleaner churn) and returns the horizontal translation `tx` to
     * apply to the canvas while offsetting the draw X by `-tx`. Returns [Float.NaN] when disabled
     * or in reduced motion.
     */
    fun applyForCanvasTranslate(
        paint: Paint,
        baseColor: Int,
        width: Float,
        height: Float,
        isRtl: Boolean,
    ): Float {
        val phase = runner.activePhase
        if (phase < 0f || width <= 0f || height <= 0f) return Float.NaN
        val bandW = max(width * SHIMMER_BAND_WIDTH_FRACTION, height * SHIMMER_MIN_BAND_HEIGHT_MULT)
        val shader = obtainShader(baseColor, bandW)
        val travel = width + bandW
        val tx = if (isRtl) width - phase * travel else -bandW + phase * travel
        paint.color = SHIMMER_OPAQUE_BLACK
        paint.shader = shader
        return tx
    }

    /**
     * Configures [paint] with the translated shimmer gradient for `StaticLayout` / multi-line text
     * of [width] × [height] px (shifted horizontally by [contentOffsetX] in the current canvas
     * coordinate space). Returns `true` when the shimmer was applied, or `false` when disabled / in
     * reduced motion so the caller draws plain text (or any underlying `TextStyle.brush`).
     */
    fun applyTo(
        paint: Paint,
        baseColor: Int,
        width: Float,
        height: Float,
        isRtl: Boolean,
        contentOffsetX: Float = 0f,
    ): Boolean {
        val phase = runner.activePhase
        if (phase < 0f || width <= 0f || height <= 0f) return false
        val bandW = max(width * SHIMMER_BAND_WIDTH_FRACTION, height * SHIMMER_MIN_BAND_HEIGHT_MULT)
        val shader = obtainShader(baseColor, bandW)
        val travel = width + bandW
        val rawTx = if (isRtl) width - phase * travel else -bandW + phase * travel
        val tx = rawTx + contentOffsetX
        // Keep the matrix non-identity so Android's Shader.setLocalMatrix mutates its internal
        // mLocalMatrix in place instead of nulling and reallocating it when tx crosses 0.
        matrix.setTranslate(if (tx == 0f) SHIMMER_NON_ZERO_EPSILON else tx, 0f)
        shader.setLocalMatrix(matrix)
        paint.color = SHIMMER_OPAQUE_BLACK
        paint.shader = shader
        return true
    }
}

/**
 * Derives a highlight color from [baseColor] while preserving its alpha channel.
 *
 * Dark, muted, and colored text lifts toward white so a bright gleam sweeps across the glyphs.
 * Already-white or very bright text (`luminance >= 0.82`) dips toward a cooler mid-tone so the
 * sweep remains clearly legible instead of washing out to uniform white.
 */
internal fun deriveShimmerHighlight(baseColor: Int): Int {
    val a = (baseColor ushr 24) and 0xFF
    val r = (baseColor ushr 16) and 0xFF
    val g = (baseColor ushr 8) and 0xFF
    val b = baseColor and 0xFF
    val lum = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
    return if (lum < 0.82f) {
        val t = (0.65f + lum * 0.30f).coerceIn(0.65f, 0.90f)
        val hr = (r + (255 - r) * t + 0.5f).toInt().coerceIn(0, 255)
        val hg = (g + (255 - g) * t + 0.5f).toInt().coerceIn(0, 255)
        val hb = (b + (255 - b) * t + 0.5f).toInt().coerceIn(0, 255)
        (a shl 24) or (hr shl 16) or (hg shl 8) or hb
    } else {
        val keep = 0.55f
        val hr = (r * keep + 0.5f).toInt().coerceIn(0, 255)
        val hg = (g * keep + 0.5f).toInt().coerceIn(0, 255)
        val hb = (b * keep + 0.5f).toInt().coerceIn(0, 255)
        (a shl 24) or (hr shl 16) or (hg shl 8) or hb
    }
}
