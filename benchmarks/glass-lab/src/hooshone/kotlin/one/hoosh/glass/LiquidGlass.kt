package one.hoosh.glass

import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/**
 * How a glass surface looks. The defaults are the chrome look: light blur, a strong lens, a thin
 * rim.
 */
@Immutable
data class GlassStyle(
    /** Blur of the backdrop inside the surface. */
    val blur: Dp = 4.dp,
    /** How far in from the edge the lens bends the backdrop. */
    val refractionHeight: Dp = 16.dp,
    /** How far the backdrop is pulled inward at the very edge. */
    val refractionAmount: Dp = 32.dp,
    /** Bends toward the centre too, for a domed surface (buttons, the navigation pill). */
    val depth: Boolean = false,
    /** Chromatic dispersion at the rim, 0 for none: costs two extra samples per pixel. */
    val dispersion: Float = 0f,
    val saturation: Float = 1.5f,
    /** Mixed over the glass; its alpha is how much. */
    val tint: Color = Color.Unspecified,
    /** The specular rim; its alpha is its strength. */
    val rim: Color = Color.White.copy(alpha = 0.5f),
    val rimWidth: Dp = 0.75.dp,
    /** Light direction for the rim, in degrees (0 = from the right, 90 = from below). */
    val lightAngle: Float = 45f,
    val shadow: GlassShadow? = GlassShadow(),
)

@Immutable
data class GlassShadow(
    val radius: Dp = 24.dp,
    val offset: DpOffset = DpOffset(0.dp, 4.dp),
    val color: Color = Color.Black.copy(alpha = 0.12f),
)

/**
 * Liquid Glass over [backdrop], in [shape] (rounded corners; a pill is 50%). Draw the surface's own
 * content (icons, text) as this composable's children: they sit on the glass.
 *
 * Android 13+: refraction, blur, vibrancy, tint and the rim in one shader pass after the blur.
 * Android 12: blur and vibrancy, with the tint and rim drawn over. Android 8–11: the tint alone,
 * made nearly opaque so content stays readable.
 */
fun Modifier.liquidGlass(
    backdrop: GlassBackdrop,
    shape: CornerBasedShape,
    style: GlassStyle = GlassStyle(),
): Modifier {
    val shadow = style.shadow
    return this.then(
            if (shadow != null) {
                Modifier.dropShadow(
                    shape,
                    Shadow(radius = shadow.radius, color = shadow.color, offset = shadow.offset),
                )
            } else {
                Modifier
            }
        )
        .then(LiquidGlassElement(backdrop, shape, style))
}

private data class LiquidGlassElement(
    val backdrop: GlassBackdrop,
    val shape: CornerBasedShape,
    val style: GlassStyle,
) : ModifierNodeElement<LiquidGlassNode>() {
    override fun create() = LiquidGlassNode(backdrop, shape, style)

    override fun update(node: LiquidGlassNode) {
        node.backdrop = backdrop
        if (node.shape != shape) {
            node.shape = shape
            node.stale = true
        }
        if (node.style != style) {
            node.style = style
            node.stale = true
        }
        node.invalidateDraw()
    }
}

private val effectsSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
private val shaderSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

private class LiquidGlassNode(
    var backdrop: GlassBackdrop,
    var shape: CornerBasedShape,
    var style: GlassStyle,
) : Modifier.Node(), DrawModifierNode, GlobalPositionAwareModifierNode {

    private var layer: GraphicsLayer? = null
    private var position: Offset? = null
    private var shader: RuntimeShader? = null
    private var shaderDispersion = false

    // What the current render effect was built for. Scrolling content under the glass changes none
    // of
    // it, so a frame normally allocates nothing here: the effect, radii and padding are reused.
    var stale = true
    private var builtSize = Size.Unspecified
    private var builtDensity = 0f
    private var builtDirection: LayoutDirection? = null
    private var radii = FloatArray(4)
    private var pad = 0

    override fun onAttach() {
        if (effectsSupported) layer = requireGraphicsContext().createGraphicsLayer()
    }

    override fun onDetach() {
        layer?.let { requireGraphicsContext().releaseGraphicsLayer(it) }
        layer = null
        shader = null
        stale = true
        position = null
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (!coordinates.isAttached) return
        val p = coordinates.positionInWindow()
        if (p != position) {
            position = p
            invalidateDraw()
        }
    }

    override fun ContentDrawScope.draw() {
        val origin = backdrop.origin
        val position = position
        val layer = layer
        if (origin == null || position == null || layer == null) {
            drawFallback()
            drawContent()
            return
        }
        if (
            stale ||
                size != builtSize ||
                density != builtDensity ||
                layoutDirection != builtDirection
        ) {
            stale = false
            builtSize = size
            builtDensity = density
            builtDirection = layoutDirection
            radii = cornerRadii(shape, size, this, layoutDirection)
            // Room for the blur to read real backdrop past the edge. The lens samples inward, so
            // only the
            // blur needs it, and 1.5× its radius holds nearly all of its weight: every padded pixel
            // is
            // blurred and shaded, so more is GPU time for nothing.
            pad = ceil(style.blur.toPx() * 1.5f).toInt()
            buildEffect(layer, radii, pad)
        }
        val radii = radii
        val pad = pad
        layer.topLeft = IntOffset(-pad, -pad)
        layer.record(
            IntSize(ceil(size.width).toInt() + pad * 2, ceil(size.height).toInt() + pad * 2)
        ) {
            // Past the recorded content's edge (its page sliding away in a pager) is the canvas,
            // not black.
            if (backdrop.background.alpha > 0f) drawRect(backdrop.background)
            translate(pad + origin.x - position.x, pad + origin.y - position.y) {
                drawLayer(backdrop.layer)
            }
        }
        drawLayer(layer)
        if (!shaderSupported) drawTintAndRim(radii)
        drawContent()
    }

    private fun ContentDrawScope.buildEffect(layer: GraphicsLayer, radii: FloatArray, pad: Int) {
        val blurPx = style.blur.toPx()
        val blur =
            if (blurPx > 0f)
                android.graphics.RenderEffect.createBlurEffect(
                    blurPx,
                    blurPx,
                    Shader.TileMode.CLAMP,
                )
            else null
        if (shaderSupported) {
            val shader = shader(style.dispersion > 0f)
            configure(shader, size, radii, pad)
            val lens = android.graphics.RenderEffect.createRuntimeShaderEffect(shader, "content")
            layer.renderEffect =
                (if (blur != null) android.graphics.RenderEffect.createChainEffect(lens, blur)
                    else lens)
                    .asComposeRenderEffect()
            layer.clip = true
        } else {
            // Android 12: no runtime shaders. Blur and vibrancy, clipped to the shape.
            val vibrancy =
                android.graphics.RenderEffect.createColorFilterEffect(
                    saturationFilter(style.saturation)
                )
            layer.renderEffect =
                (if (blur != null) android.graphics.RenderEffect.createChainEffect(vibrancy, blur)
                    else vibrancy)
                    .asComposeRenderEffect()
            // Round-rect outlines are the ones Android 12 can clip to: one radius, the largest
            // corner's.
            layer.setRoundRectOutline(Offset(pad.toFloat(), pad.toFloat()), size, radii.max())
            layer.clip = true
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun shader(dispersion: Boolean): RuntimeShader {
        val current = shader
        if (current != null && shaderDispersion == dispersion) return current
        shaderDispersion = dispersion
        return RuntimeShader(if (dispersion) LiquidGlassDispersionShader else LiquidGlassShader)
            .also { shader = it }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun Density.configure(shader: RuntimeShader, size: Size, radii: FloatArray, pad: Int) {
        val s = style
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("offset", pad.toFloat(), pad.toFloat())
        shader.setFloatUniform("cornerRadii", radii)
        shader.setFloatUniform("refractionHeight", s.refractionHeight.toPx().coerceAtLeast(1f))
        shader.setFloatUniform("refractionAmount", s.refractionAmount.toPx())
        shader.setFloatUniform("depth", if (s.depth) 1f else 0f)
        shader.setFloatUniform("saturation", s.saturation)
        val tint = if (s.tint == Color.Unspecified) Color.Transparent else s.tint
        shader.setColorUniform("tint", tint.toArgb())
        shader.setColorUniform("rimColor", s.rim.toArgb())
        shader.setFloatUniform("rimWidth", s.rimWidth.toPx().coerceAtLeast(0.5f))
        val angle = Math.toRadians(s.lightAngle.toDouble())
        shader.setFloatUniform("light", cos(angle).toFloat(), sin(angle).toFloat())
        if (shaderDispersion) shader.setFloatUniform("dispersion", s.dispersion)
    }

    /** Android 12 draws the tint and rim over the blurred layer; earlier versions only the tint. */
    private fun ContentDrawScope.drawTintAndRim(radii: FloatArray) {
        val outline = roundOutline(radii)
        if (style.tint != Color.Unspecified) drawOutline(outline, style.tint)
        if (style.rim.alpha > 0f)
            drawOutline(
                outline,
                style.rim.copy(alpha = style.rim.alpha * 0.5f),
                style = Stroke(style.rimWidth.toPx()),
            )
    }

    private fun ContentDrawScope.drawFallback() {
        val radii = cornerRadii(shape, size, this, layoutDirection)
        if (effectsSupported && layer != null) {
            // Nothing recorded to show through (the source is off screen, or not laid out yet): the
            // glass
            // as it looks over a plain canvas, so it never vanishes and leaves its content bare.
            drawOutline(roundOutline(radii), backdrop.background)
            drawTintAndRim(radii)
            return
        }
        val tint =
            if (style.tint == Color.Unspecified) Color.Black.copy(alpha = 0.6f) else style.tint
        drawOutline(roundOutline(radii), tint.copy(alpha = maxOf(tint.alpha, 0.88f)))
    }

    private fun ContentDrawScope.roundOutline(radii: FloatArray) =
        Outline.Rounded(
            RoundRect(
                left = 0f,
                top = 0f,
                right = size.width,
                bottom = size.height,
                topLeftCornerRadius = CornerRadius(radii[0]),
                topRightCornerRadius = CornerRadius(radii[1]),
                bottomRightCornerRadius = CornerRadius(radii[2]),
                bottomLeftCornerRadius = CornerRadius(radii[3]),
            )
        )
}

/** Top-left, top-right, bottom-right, bottom-left, in pixels, mirrored for right-to-left. */
private fun cornerRadii(
    shape: CornerBasedShape,
    size: Size,
    density: Density,
    layoutDirection: LayoutDirection,
): FloatArray {
    val max = size.minDimension / 2f
    val ltr = layoutDirection == LayoutDirection.Ltr
    val start = shape.topStart.toPx(size, density)
    val end = shape.topEnd.toPx(size, density)
    val bottomEnd = shape.bottomEnd.toPx(size, density)
    val bottomStart = shape.bottomStart.toPx(size, density)
    return floatArrayOf(
        (if (ltr) start else end).coerceAtMost(max),
        (if (ltr) end else start).coerceAtMost(max),
        (if (ltr) bottomEnd else bottomStart).coerceAtMost(max),
        (if (ltr) bottomStart else bottomEnd).coerceAtMost(max),
    )
}

private fun saturationFilter(saturation: Float): android.graphics.ColorFilter {
    val inv = 1f - saturation
    val r = 0.2126f * inv
    val g = 0.7152f * inv
    val b = 0.0722f * inv
    return android.graphics.ColorMatrixColorFilter(
        floatArrayOf(
            r + saturation,
            g,
            b,
            0f,
            0f,
            r,
            g + saturation,
            b,
            0f,
            0f,
            r,
            g,
            b + saturation,
            0f,
            0f,
            0f,
            0f,
            0f,
            1f,
            0f,
        )
    )
}
