package crow.ui.node

import android.graphics.Canvas
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Path
import crow.ui.SymbolLayer
import crow.ui.VectorSymbol

private val iconVectorPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
private val iconGlyphPaint = Paint(Paint.ANTI_ALIAS_FLAG)
private val iconGlyphChars = CharArray(2)
private val ICON_OPTICAL_SIZES = intArrayOf(20, 24, 40, 48)

/**
 * Draws a vector symbol scaled into its box, tinted, with the transforms a symbol effect writes
 * (scale, rotation, alpha, lift) and a cross-transition from the previous symbol when it changes.
 * Everything here is draw phase: an effect or a replacement re-records this node's layer only.
 */
internal class IconNode(
    private val sizePx: Int,
    private val context: android.content.Context,
    private val sizeDp: Float,
) : LNode(BOX) {
    public var symbol: VectorSymbol? = null
    public var previous: VectorSymbol? = null

    /** Replacement progress, 0 (all previous) to 1 (all current). */
    public var replace: Float = 1f
    public var tint: Int = 0xFF000000.toInt()

    /** Extra outline, in viewport units: how a heavier weight is drawn for vectors. */
    public var embolden: Float = 0f

    /** Rounds every corner (the soft style), in viewport units; 0 for none. */
    public var softness: Float = 0f
    /** The variable-font axes, drawn when the symbol comes from a font. */
    public var axisWeight: Float = 400f
    public var axisFill: Float = 0f
    public var axisGrade: Float = 0f
    public var effectScale: Float = 1f
    public var effectRotation: Float = 0f
    public var effectAlpha: Float = 1f
    public var effectLift: Float = 0f

    private var corner: CornerPathEffect? = null
    private var cornerRadius = -1f

    init {
        width = sizePx
        height = sizePx
    }

    override fun intrinsicContentWidth(max: Boolean, maxHeight: Int): Int = sizePx

    override fun intrinsicContentHeight(max: Boolean, maxWidth: Int): Int = sizePx

    override fun measureContent(maxWidth: Int, maxHeight: Int) {
        contentWidth = sizePx
        contentHeight = sizePx
    }

    override fun drawContent(canvas: Canvas, ox: Float, oy: Float) {
        val current = symbol ?: return
        val left = ox + contentInsetLeft
        val top = oy + contentInsetTop
        val box =
            minOf(
                    measuredWidth - contentInsetLeft - contentInsetRight,
                    measuredHeight - contentInsetTop - contentInsetBottom,
                )
                .toFloat()
        if (box <= 0f || effectAlpha <= 0f) return
        val count = canvas.save()
        canvas.translate(left + box / 2f, top + box / 2f + effectLift * box)
        if (effectRotation != 0f) canvas.rotate(effectRotation)
        if (effectScale != 1f) canvas.scale(effectScale, effectScale)
        val prev = previous
        if (prev != null && replace < 1f) {
            // The old symbol shrinks and fades as the new one grows in from smaller, like a blur
            // swap.
            drawSymbol(canvas, prev, box, 1f - 0.35f * replace, (1f - replace).coerceIn(0f, 1f))
            drawSymbol(canvas, current, box, 0.65f + 0.35f * replace, replace.coerceIn(0f, 1f))
        } else {
            drawSymbol(canvas, current, box, 1f, 1f)
        }
        canvas.restoreToCount(count)
    }

    private fun drawSymbol(
        canvas: Canvas,
        s: VectorSymbol,
        box: Float,
        scale: Float,
        alpha: Float,
    ) {
        if (alpha <= 0.004f) return
        val mirror = s.autoMirrored && effectiveRtl()
        val glyph = s.glyph
        // The soft style rounds and plumps outlines: a vector's job (a font's glyphs are fixed
        // fills).
        val face =
            if (glyph != null && softness <= 0f) SymbolFonts.typeface(context, glyph.fontAsset)
            else null
        // A glyph the build's subsetter left out draws blank: draw the vector instead (and say so).
        if (glyph != null && face != null && SymbolFonts.hasOutline(context, face, glyph, s.name)) {
            if (mirror) {
                val mc = canvas.save()
                canvas.scale(-1f, 1f)
                drawGlyph(canvas, glyph.codepoint, face, box * scale, alpha)
                canvas.restoreToCount(mc)
            } else {
                drawGlyph(canvas, glyph.codepoint, face, box * scale, alpha)
            }
            return
        }
        val k = box / maxOf(s.viewportWidth, s.viewportHeight) * scale
        val count = canvas.save()
        canvas.scale(if (mirror) -k else k, k)
        canvas.translate(-s.viewportWidth / 2f, -s.viewportHeight / 2f)
        val soft = softness * s.unit
        if (soft != cornerRadius) {
            cornerRadius = soft
            corner = if (soft > 0f) CornerPathEffect(soft) else null
        }
        val paint = iconVectorPaint
        paint.pathEffect = corner
        try {
            for (layer in s.layers) drawLayer(canvas, s, layer, alpha)
        } finally {
            if (corner != null) paint.pathEffect = null
            canvas.restoreToCount(count)
        }
    }

    private var axesKey: String? = null
    private var glyphFace: android.graphics.Typeface? = null
    private var cachedGlyphTypeface: android.graphics.Typeface? = null

    /**
     * A symbol from its variable font: the em square is the icon's box, sitting on the baseline.
     * Axes are quantized (fill in 50ths, the others in whole steps) so an animation reuses a
     * bounded set of font instances instead of making one per frame.
     */
    private fun drawGlyph(
        canvas: Canvas,
        codepoint: Int,
        face: android.graphics.Typeface,
        box: Float,
        alpha: Float,
    ) {
        val p = iconGlyphPaint
        p.textSize = box
        // Coarse axes and a bounded cache of font instances (Gemini's review): an animation walks a
        // few dozen instances at most, never one per frame.
        var opsz = 24
        var bestDiff = Float.MAX_VALUE
        for (candidate in ICON_OPTICAL_SIZES) {
            val diff = kotlin.math.abs(candidate - sizeDp)
            if (diff < bestDiff) {
                bestDiff = diff
                opsz = candidate
            }
        }
        val key =
            "'FILL' ${Math.round(axisFill * 20f) / 20f}, 'wght' ${Math.round(axisWeight / 25f) * 25}, 'GRAD' ${Math.round(axisGrade / 25f) * 25}, 'opsz' $opsz"
        if (key != axesKey || face !== glyphFace) {
            axesKey = key
            glyphFace = face
            cachedGlyphTypeface = SymbolFonts.instance(face, key)
        }
        p.typeface = cachedGlyphTypeface
        val a = ((tint ushr 24) * alpha).toInt().coerceIn(0, 255)
        p.color = (tint and 0x00FFFFFF) or (a shl 24)
        p.pathEffect = if (softness > 0f) CornerPathEffect(box * 0.03f) else null
        val n = Character.toChars(codepoint, iconGlyphChars, 0)
        try {
            canvas.drawText(iconGlyphChars, 0, n, -box / 2f, box / 2f, p)
        } finally {
            if (softness > 0f) p.pathEffect = null
        }
    }

    private fun drawLayer(canvas: Canvas, s: VectorSymbol, layer: SymbolLayer, alpha: Float) {
        val paint = iconVectorPaint
        val path: Path = layer.path().platform
        val a = ((tint ushr 24) * alpha * layer.opacity).toInt().coerceIn(0, 255)
        paint.color = (tint and 0x00FFFFFF) or (a shl 24)
        val extra = embolden * s.unit
        when {
            layer.stroke -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = layer.strokeWidth + extra * 2f
            }
            extra > 0f || softness > 0f -> {
                // A heavier weight (or a softer outline) grows the shape by stroking its edge too.
                paint.style = Paint.Style.FILL_AND_STROKE
                paint.strokeWidth = extra * 2f + if (softness > 0f) s.unit * 0.6f else 0f
            }
            else -> paint.style = Paint.Style.FILL
        }
        canvas.drawPath(path, paint)
    }
}

/**
 * Symbol fonts packaged as app assets, loaded once per process (null when the app doesn't ship
 * one).
 */
internal object SymbolFonts {
    private val lock = Any()
    private val faces = HashMap<String, Any>() // asset path -> Typeface, or MISSING
    private val MISSING = Any()

    fun typeface(context: android.content.Context, asset: String): android.graphics.Typeface? {
        synchronized(lock) {
            val known = faces[asset]
            if (known != null) return known as? android.graphics.Typeface
        }
        val face =
            try {
                context.assets.open(asset).close()
                android.graphics.Typeface.createFromAsset(context.assets, asset)
            } catch (_: java.io.IOException) {
                null
            }
        synchronized(lock) {
            val existing = faces[asset]
            if (existing != null) return existing as? android.graphics.Typeface
            faces[asset] = face ?: MISSING
        }
        return face
    }

    /** (asset, codepoint) pairs checked, and whether each has an outline: once per process. */
    private val outlines = HashMap<Long, Boolean>()
    private val probe = Paint()
    private val probePath = android.graphics.Path()

    /**
     * Whether [glyph] has an outline in [face]: Crow's build subsets symbol fonts to the symbols
     * the app's bytecode names, keeping glyph ids and the cmap but emptying the rest, so a symbol
     * reached some other way (from a name at runtime, a library compiled without it) maps to an
     * empty glyph. `Paint.hasGlyph` still says yes for those; the glyph's path is what's empty.
     * Debug builds log each missing symbol once, with how to keep it.
     */
    fun hasOutline(
        context: android.content.Context,
        face: android.graphics.Typeface,
        glyph: crow.ui.SymbolGlyph,
        name: String,
    ): Boolean {
        val key =
            (glyph.fontAsset.hashCode().toLong() shl 32) or
                (glyph.codepoint.toLong() and 0xFFFFFFFFL)
        val has =
            synchronized(lock) {
                outlines[key]?.let {
                    return it
                }
                probe.typeface = face
                probe.textSize = 48f
                val chars = Character.toChars(glyph.codepoint)
                probePath.reset()
                probe.getTextPath(chars, 0, chars.size, 0f, 48f, probePath)
                val outlinePresent = !probePath.isEmpty
                outlines[key] = outlinePresent
                outlinePresent
            }
        if (
            !has &&
                context.applicationInfo.flags and
                    android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        ) {
            val style =
                glyph.fontAsset.substringAfterLast('/').substringBefore('.').replaceFirstChar {
                    it.uppercase()
                }
            android.util.Log.w(
                "CrowSymbols",
                "Symbol $name isn't in ${glyph.fontAsset} (subset to the symbols the build saw used), so its vector is drawn. " +
                    "If it's picked at runtime, keep it: @KeepSymbols(Symbols.Style.$style, \"$name\") or symbolFonts { keep(\"${style.lowercase()}\", \"$name\") }.",
            )
        }
        return has
    }

    private val scratch = Paint()
    private val instances =
        object :
            LinkedHashMap<Pair<android.graphics.Typeface, String>, android.graphics.Typeface>(
                64,
                0.75f,
                true,
            ) {
            override fun removeEldestEntry(
                eldest:
                    MutableMap.MutableEntry<
                        Pair<android.graphics.Typeface, String>,
                        android.graphics.Typeface,
                    >?
            ): Boolean = size > 48
        }

    /**
     * [base] at the variation [settings], from a 48-entry LRU (a font instance is native memory and
     * a glyph atlas).
     */
    fun instance(base: android.graphics.Typeface, settings: String): android.graphics.Typeface {
        val key = base to settings
        synchronized(lock) {
            instances[key]?.let {
                return it
            }
            scratch.typeface = base
            scratch.fontVariationSettings = settings
            val derived = scratch.typeface ?: base
            instances[key] = derived
            return derived
        }
    }

    /** Clears cached typefaces and outline checks for isolated unit tests. */
    internal fun clearCachesForTest() {
        synchronized(lock) {
            faces.clear()
            outlines.clear()
            instances.clear()
        }
    }
}
