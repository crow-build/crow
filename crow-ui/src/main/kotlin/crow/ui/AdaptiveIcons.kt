package crow.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import crow.runtime.LocalProcessHost
import crow.signals.untrack
import crow.ui.node.SymbolFonts
import crow.ui.node.androidContext

/** `108 dp` at `2×`: Android's adaptive icon canvas at xhdpi. */
private const val ADAPTIVE_ICON_DEFAULT_SIZE_PX: Int = 216

private const val ADAPTIVE_CANVAS_DP: Float = 108f
private const val ADAPTIVE_SYMBOL_DP: Float = 48f

/**
 * Draws this [VectorSymbol] as an Android adaptive icon: a square `ARGB_8888` [Bitmap] of [sizePx]
 * standing for the 108 dp adaptive canvas.
 *
 * [background] fills the whole canvas, bleed included, so launcher masks (circle, squircle,
 * rounded square) never show an edge. The symbol is 48 dp, centered in the 72 dp safe zone, drawn
 * the way [Icon] draws it: from the packaged variable font with [style]'s axes when the font and
 * glyph are there (and [SymbolStyle.soft] is off), from the vector [VectorSymbol.layers] otherwise.
 *
 * Use it for app shortcut and notification icons; `crow-system`'s `ShortcutIcon.Symbol` calls it
 * off the main thread for you. Pure Canvas work, safe on any thread.
 *
 * @param tint ARGB color of the symbol.
 * @param background ARGB color of the whole canvas.
 * @param sizePx Side of the bitmap in pixels.
 * @param style Fill, weight, grade and softness of the symbol.
 * @param context Loads the symbol font from the app's assets; when `null`, the current
 *   `ProcessHost`'s context is used if there is one, else the vector paths.
 */
public fun VectorSymbol.toAdaptiveIconBitmap(
    tint: Int,
    background: Int,
    sizePx: Int = ADAPTIVE_ICON_DEFAULT_SIZE_PX,
    style: SymbolStyle = SymbolStyle.Regular,
    context: Context? = null,
): Bitmap =
    renderAdaptiveIconBitmap(
        tint = tint,
        background = background,
        sizePx = sizePx,
        style = style,
        context = context,
        resolveTypeface = SymbolFonts::typeface,
    )

internal fun VectorSymbol.renderAdaptiveIconBitmap(
    tint: Int,
    background: Int,
    sizePx: Int = ADAPTIVE_ICON_DEFAULT_SIZE_PX,
    style: SymbolStyle = SymbolStyle.Regular,
    context: Context? = null,
    resolveTypeface: (Context, String) -> Typeface? = SymbolFonts::typeface,
): Bitmap {
    require(sizePx > 0) { "Adaptive icon sizePx must be positive: $sizePx" }
    val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(background)
    val canvas = Canvas(bitmap)
    val box = sizePx * (ADAPTIVE_SYMBOL_DP / ADAPTIVE_CANVAS_DP)
    val saved = canvas.save()
    canvas.translate(sizePx / 2f, sizePx / 2f)

    val resolvedContext =
        context
            ?: untrack { LocalProcessHost.current }?.let { host ->
                runCatching { host.androidContext }.getOrNull()
            }
    val glyph = this.glyph
    val face =
        if (glyph != null && !style.soft && resolvedContext != null) {
            resolveTypeface(resolvedContext, glyph.fontAsset)
        } else {
            null
        }
    if (
        glyph != null &&
            face != null &&
            resolvedContext != null &&
            SymbolFonts.hasOutline(resolvedContext, face, glyph, name)
    ) {
        drawAdaptiveGlyph(canvas, glyph.codepoint, face, box, tint, style)
    } else {
        drawAdaptiveVector(canvas, this, box, tint, style)
    }

    canvas.restoreToCount(saved)
    return bitmap
}

private fun drawAdaptiveGlyph(
    canvas: Canvas,
    codepoint: Int,
    face: Typeface,
    box: Float,
    tint: Int,
    style: SymbolStyle,
) {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    paint.textSize = box
    // Optical size 48 matches the 48 dp symbol box inside Android's 72 dp adaptive safe zone.
    val variationKey =
        "'FILL' ${Math.round(style.fill * 20f) / 20f}, " +
            "'wght' ${Math.round(style.weight / 25f) * 25}, " +
            "'GRAD' ${Math.round(style.grade / 25f) * 25}, " +
            "'opsz' 48"
    paint.typeface = SymbolFonts.instance(face, variationKey)
    paint.color = tint
    val chars = Character.toChars(codepoint)
    canvas.drawText(chars, 0, chars.size, -box / 2f, box / 2f, paint)
}

private fun drawAdaptiveVector(
    canvas: Canvas,
    symbol: VectorSymbol,
    box: Float,
    tint: Int,
    style: SymbolStyle,
) {
    val maxViewport = maxOf(symbol.viewportWidth, symbol.viewportHeight)
    if (maxViewport <= 0f) return
    val k = box / maxViewport
    val count = canvas.save()
    canvas.scale(k, k)
    canvas.translate(-symbol.viewportWidth / 2f, -symbol.viewportHeight / 2f)
    val embolden = ((style.weight - 400f) / 300f).coerceAtLeast(0f) * 1.6f
    val softness = if (style.soft) 3.2f else 0f
    val soft = softness * symbol.unit
    val paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            pathEffect = if (soft > 0f) CornerPathEffect(soft) else null
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
    for (layer in symbol.layers) {
        val path = layer.path().platform
        val a = ((tint ushr 24) * layer.opacity).toInt().coerceIn(0, 255)
        paint.color = (tint and 0x00FFFFFF) or (a shl 24)
        val extra = embolden * symbol.unit
        when {
            layer.stroke -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = layer.strokeWidth + extra * 2f
            }
            extra > 0f || softness > 0f -> {
                paint.style = Paint.Style.FILL_AND_STROKE
                paint.strokeWidth = extra * 2f + if (softness > 0f) symbol.unit * 0.6f else 0f
            }
            else -> paint.style = Paint.Style.FILL
        }
        canvas.drawPath(path, paint)
    }
    canvas.restoreToCount(count)
}
