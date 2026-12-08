package crow.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import crow.runtime.LocalProcessHost
import crow.signals.untrack
import crow.ui.node.SymbolFonts
import crow.ui.node.androidContext
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/** Default adaptive icon canvas size in pixels (`108 dp` at `2×` / xhdpi density). */
public const val ADAPTIVE_ICON_DEFAULT_SIZE_PX: Int = 216

/** Maximum density-scaled adaptive icon size in pixels (`108 dp` at `3×` / xxhdpi density). */
public const val ADAPTIVE_ICON_MAX_SIZE_PX: Int = 324

private const val ADAPTIVE_CANVAS_DP: Float = 108f
private const val ADAPTIVE_SYMBOL_DP: Float = 48f

/**
 * Returns the recommended adaptive icon bitmap dimension in pixels for [density]: `108 dp` scaled
 * by [density] and clamped to `216..324` px so icons stay sharp on lower-density screens without
 * inflating Binder IPC payloads on high-density devices.
 *
 * Use when sizing bitmaps passed to `Icon.createWithAdaptiveBitmap`, [VectorSymbol.toAdaptiveIconPng],
 * or [Bitmap.toAdaptiveIconPng] to match the current display density.
 *
 * @param density Display density multiplier (`resources.displayMetrics.density`); must be positive
 *   and finite.
 */
public fun adaptiveIconSizePx(density: Float): Int {
    require(density.isFinite() && density > 0f) {
        "Adaptive icon density must be positive and finite: $density"
    }
    return (ADAPTIVE_CANVAS_DP * density)
        .roundToInt()
        .coerceIn(ADAPTIVE_ICON_DEFAULT_SIZE_PX, ADAPTIVE_ICON_MAX_SIZE_PX)
}

/**
 * Rasterizes this [VectorSymbol] onto an `ARGB_8888` Android adaptive icon [Bitmap] ([sizePx] ×
 * [sizePx], representing the 108 dp adaptive canvas).
 *
 * Fills the entire 108 dp bleed canvas with [background] so launcher masks (circle, squircle,
 * rounded square) never show white borders, and centers the symbol at `48 dp` (`sizePx * 48 / 108`)
 * inside the 72 dp guaranteed safe zone using the same variable-font glyph (`SymbolFonts`) and
 * vector-path (`SvgPath`) fallback pipeline as [Icon].
 *
 * When [context] is provided (or resolved automatically from `LocalProcessHost.current`), a
 * font-backed symbol renders from its packaged variable font with [style]'s axes whenever the font
 * asset exists and retains an outline for the glyph (and [SymbolStyle.soft] is `false`); otherwise
 * rendering falls back cleanly to the symbol's vector [VectorSymbol.layers].
 *
 * **Threading:** Pure CPU/Canvas rasterization; safe to call off the UI thread (for example on
 * `Dispatchers.Default`) as well as on the main thread.
 *
 * @param tint ARGB foreground color applied to the symbol.
 * @param background ARGB fill color painted across the full 108 dp adaptive canvas.
 * @param sizePx Square output bitmap dimension in pixels (defaults to
 *   [ADAPTIVE_ICON_DEFAULT_SIZE_PX]).
 * @param style Optical weight, fill, grade, and softness applied to the symbol.
 * @param context Optional Android `Context` used to load packaged variable-font assets; when
 *   `null`, falls back to the active `LocalProcessHost`'s application context if present, or
 *   renders from vector paths directly.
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

/**
 * Rasterizes this [VectorSymbol] into a PNG-encoded Android adaptive icon ([sizePx] × [sizePx])
 * ready to pass to `ShortcutIcon.AdaptiveImage`.
 *
 * Use when building dynamic or pinned app shortcuts from a [VectorSymbol] without pulling UI types
 * into `crow-system`'s public API. See [toAdaptiveIconBitmap] for geometry (108 dp bleed, 48 dp
 * symbol centered in the 72 dp safe zone), variable-font glyph vs vector fallback rules, and thread
 * safety.
 *
 * @param tint ARGB foreground color applied to the symbol.
 * @param background ARGB fill color painted across the full 108 dp adaptive canvas.
 * @param sizePx Square output bitmap dimension in pixels (defaults to
 *   [ADAPTIVE_ICON_DEFAULT_SIZE_PX]).
 * @param style Optical weight, fill, grade, and softness applied to the symbol.
 * @param context Optional Android `Context` used to load packaged variable-font assets.
 */
public fun VectorSymbol.toAdaptiveIconPng(
    tint: Int,
    background: Int,
    sizePx: Int = ADAPTIVE_ICON_DEFAULT_SIZE_PX,
    style: SymbolStyle = SymbolStyle.Regular,
    context: Context? = null,
): ByteArray {
    val bitmap =
        toAdaptiveIconBitmap(
            tint = tint,
            background = background,
            sizePx = sizePx,
            style = style,
            context = context,
        )
    return try {
        bitmap.compressToAdaptivePng()
    } finally {
        bitmap.recycle()
    }
}

/**
 * Center-crops this [Bitmap] full-bleed into a square `ARGB_8888` adaptive icon [Bitmap]
 * ([sizePx] × [sizePx]), covering the entire 108 dp adaptive canvas so launcher masks have zero
 * white borders.
 *
 * Hardware-backed bitmaps (such as default `crow-image` decodes on API 26+) are safely copied to a
 * software `ARGB_8888` bitmap before cropping. Always returns a newly allocated [Bitmap]
 * independent of the receiver so callers can recycle or cache it without mutating cached
 * `crow-image` bitmaps. Safe to call off the UI thread.
 *
 * @param sizePx Square output bitmap dimension in pixels (defaults to
 *   [ADAPTIVE_ICON_DEFAULT_SIZE_PX]).
 */
public fun Bitmap.toAdaptiveIconBitmap(
    sizePx: Int = ADAPTIVE_ICON_DEFAULT_SIZE_PX,
): Bitmap {
    require(sizePx > 0) { "Adaptive icon sizePx must be positive: $sizePx" }
    require(!isRecycled && width > 0 && height > 0) {
        "Source bitmap must be non-recycled with positive dimensions (${width}x$height)"
    }
    val readable =
        if (config == Bitmap.Config.HARDWARE) {
            copy(Bitmap.Config.ARGB_8888, false)
                ?: throw IllegalStateException(
                    "Failed to copy hardware bitmap to software ARGB_8888"
                )
        } else {
            this
        }
    try {
        val srcW = readable.width
        val srcH = readable.height
        val cropSide = minOf(srcW, srcH)
        val left = (srcW - cropSide) / 2
        val top = (srcH - cropSide) / 2
        // Crop non-square sources to an exact square before bilinear scaling so API 26-28 Skia
        // never bleeds outer cropped-out pixels across the srcRect boundary.
        val square =
            if (srcW == srcH) {
                readable
            } else {
                Bitmap.createBitmap(readable, left, top, cropSide, cropSide)
            }
        try {
            val srcRect = Rect(0, 0, square.width, square.height)
            val dstRect = Rect(0, 0, sizePx, sizePx)
            val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(square, srcRect, dstRect, paint)
            return out
        } finally {
            if (square !== readable) square.recycle()
        }
    } finally {
        if (readable !== this) readable.recycle()
    }
}

/**
 * Center-crops this [Bitmap] full-bleed into a PNG-encoded Android adaptive icon ([sizePx] ×
 * [sizePx]) ready to pass to `ShortcutIcon.AdaptiveImage`.
 *
 * Handles hardware-backed `crow-image` bitmaps without mutating or recycling the receiver. Safe to
 * call off the UI thread.
 *
 * @param sizePx Square output bitmap dimension in pixels (defaults to
 *   [ADAPTIVE_ICON_DEFAULT_SIZE_PX]).
 */
public fun Bitmap.toAdaptiveIconPng(
    sizePx: Int = ADAPTIVE_ICON_DEFAULT_SIZE_PX,
): ByteArray {
    val cropped = toAdaptiveIconBitmap(sizePx)
    return try {
        cropped.compressToAdaptivePng()
    } finally {
        cropped.recycle()
    }
}

internal fun Bitmap.compressToAdaptivePng(): ByteArray {
    val out = ByteArrayOutputStream()
    check(compress(Bitmap.CompressFormat.PNG, 100, out)) {
        "Failed to compress adaptive icon bitmap to PNG"
    }
    return out.toByteArray()
}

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
