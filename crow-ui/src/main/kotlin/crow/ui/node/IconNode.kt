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

/** The blur the symbol being drawn has while it is replaced. Main thread, like the paints. */
private var replaceBlurPx = 0f

/** When the old symbol is gone and the new one starts, in the replacement's progress. */
private const val REPLACE_OUT = 0.55f
private const val REPLACE_IN = 0.3f
private const val REPLACE_STEPS = 12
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
    /**
     * Cold animation, custom axis, soft-corner, and font-variation cache state allocated lazily so
     * static regular icons stay compact.
     */
    private class IconExt {
        var previous: VectorSymbol? = null
        var replace: Float = 1f
        var embolden: Float = 0f
        var softness: Float = 0f
        var axisWeight: Float = 400f
        var axisFill: Float = 0f
        var axisGrade: Float = 0f
        var effectScale: Float = 1f
        var effectRotation: Float = 0f
        var effectAlpha: Float = 1f
        var effectLift: Float = 0f
        var corner: CornerPathEffect? = null
        var cornerRadius: Float = -1f
        var axesKey: String? = null
        var glyphFace: android.graphics.Typeface? = null
        var cachedGlyphTypeface: android.graphics.Typeface? = null
    }

    private var iconExt: IconExt? = null

    private fun iconExt(): IconExt = iconExt ?: IconExt().also { iconExt = it }

    public var symbol: VectorSymbol? = null
    public var tint: Int = 0xFF000000.toInt()

    public var previous: VectorSymbol?
        get() = iconExt?.previous
        set(value) {
            if (value == null && iconExt == null) return
            iconExt().previous = value
        }

    /** Replacement progress, 0 (all previous) to 1 (all current). */
    public var replace: Float
        get() = iconExt?.replace ?: 1f
        set(value) {
            if (value == 1f && iconExt == null) return
            iconExt().replace = value
        }

    /** Extra outline, in viewport units: how a heavier weight is drawn for vectors. */
    public var embolden: Float
        get() = iconExt?.embolden ?: 0f
        set(value) {
            if (value == 0f && iconExt == null) return
            iconExt().embolden = value
        }

    /** Rounds every corner (the soft style), in viewport units; 0 for none. */
    public var softness: Float
        get() = iconExt?.softness ?: 0f
        set(value) {
            if (value == 0f && iconExt == null) return
            iconExt().softness = value
        }

    /** The variable-font axes, drawn when the symbol comes from a font. */
    public var axisWeight: Float
        get() = iconExt?.axisWeight ?: 400f
        set(value) {
            if (value == 400f && iconExt == null) return
            iconExt().axisWeight = value
        }

    public var axisFill: Float
        get() = iconExt?.axisFill ?: 0f
        set(value) {
            if (value == 0f && iconExt == null) return
            iconExt().axisFill = value
        }

    public var axisGrade: Float
        get() = iconExt?.axisGrade ?: 0f
        set(value) {
            if (value == 0f && iconExt == null) return
            iconExt().axisGrade = value
        }

    public var effectScale: Float
        get() = iconExt?.effectScale ?: 1f
        set(value) {
            if (value == 1f && iconExt == null) return
            iconExt().effectScale = value
        }

    public var effectRotation: Float
        get() = iconExt?.effectRotation ?: 0f
        set(value) {
            if (value == 0f && iconExt == null) return
            iconExt().effectRotation = value
        }

    public var effectAlpha: Float
        get() = iconExt?.effectAlpha ?: 1f
        set(value) {
            if (value == 1f && iconExt == null) return
            iconExt().effectAlpha = value
        }

    public var effectLift: Float
        get() = iconExt?.effectLift ?: 0f
        set(value) {
            if (value == 0f && iconExt == null) return
            iconExt().effectLift = value
        }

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
        val ie = iconExt
        val effAlpha = ie?.effectAlpha ?: 1f
        if (box <= 0f || effAlpha <= 0f) return
        val effLift = ie?.effectLift ?: 0f
        val effRot = ie?.effectRotation ?: 0f
        val effScale = ie?.effectScale ?: 1f
        val count = canvas.save()
        canvas.translate(left + box / 2f, top + box / 2f + effLift * box)
        if (effRot != 0f) canvas.rotate(effRot)
        if (effScale != 1f) canvas.scale(effScale, effScale)
        val prev = ie?.previous
        val rep = ie?.replace ?: 1f
        if (prev != null) {
            // The old symbol is mostly gone before the new one shows: two outlines drawn over each
            // other read as a third symbol. The blur hides where they meet.
            val out = (rep / REPLACE_OUT).coerceIn(0f, 1f)
            val into = ((rep - REPLACE_IN) / (1f - REPLACE_IN)).coerceAtLeast(0f)
            drawReplaced(canvas, prev, box, out)
            drawReplaced(canvas, current, box, 1f - into)
        } else {
            drawSymbol(canvas, current, box, 1f, 1f)
        }
        canvas.restoreToCount(count)
    }

    /** Draws [s] [away] from being there: 0 as it is, 1 gone (small, blurred and clear). */
    private fun drawReplaced(canvas: Canvas, s: VectorSymbol, box: Float, away: Float) {
        val gone = away.coerceIn(0f, 1f)
        val step = Math.round(gone * REPLACE_STEPS) / REPLACE_STEPS.toFloat()
        replaceBlurPx = box * 0.12f * step
        try {
            // Past its place on a bouncy spring ([away] below 0) it is a little larger.
            drawSymbol(canvas, s, box, 1f - 0.5f * away, 1f - gone * gone)
        } finally {
            replaceBlurPx = 0f
        }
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
        val softVal = iconExt?.softness ?: 0f
        // The soft style rounds and plumps outlines: a vector's job (a font's glyphs are fixed
        // fills).
        val face =
            if (glyph != null && softVal <= 0f) SymbolFonts.typeface(context, glyph.fontAsset)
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
        // A mask filter scales with the canvas.
        iconVectorPaint.maskFilter = TextChange.blur(replaceBlurPx / k)
        iconBlurRadius = replaceBlurPx / k
        val count = canvas.save()
        canvas.scale(if (mirror) -k else k, k)
        canvas.translate(-s.viewportWidth / 2f, -s.viewportHeight / 2f)
        val soft = softVal * s.unit
        val cornerEffect: CornerPathEffect? =
            if (soft > 0f || iconExt != null) {
                val ie = iconExt()
                if (soft != ie.cornerRadius) {
                    ie.cornerRadius = soft
                    ie.corner = if (soft > 0f) CornerPathEffect(soft) else null
                }
                ie.corner
            } else {
                null
            }
        val paint = iconVectorPaint
        paint.pathEffect = cornerEffect
        try {
            val layers = s.layers
            for (i in 0 until layers.size) drawLayer(canvas, s, layers[i], alpha)
        } finally {
            if (cornerEffect != null) paint.pathEffect = null
            paint.maskFilter = null
            canvas.restoreToCount(count)
        }
    }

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
        val ie = iconExt()
        val key =
            "'FILL' ${Math.round(ie.axisFill * 20f) / 20f}, 'wght' ${Math.round(ie.axisWeight / 25f) * 25}, 'GRAD' ${Math.round(ie.axisGrade / 25f) * 25}, 'opsz' $opsz"
        if (key != ie.axesKey || face !== ie.glyphFace) {
            ie.axesKey = key
            ie.glyphFace = face
            ie.cachedGlyphTypeface = SymbolFonts.instance(face, key)
        }
        p.typeface = ie.cachedGlyphTypeface
        val a = ((tint ushr 24) * alpha).toInt().coerceIn(0, 255)
        p.color = (tint and 0x00FFFFFF) or (a shl 24)
        p.pathEffect = if (ie.softness > 0f) CornerPathEffect(box * 0.03f) else null
        val n = Character.toChars(codepoint, iconGlyphChars, 0)
        p.maskFilter = TextChange.blur(replaceBlurPx)
        // A symbol fills its em square; a heavy one may lean out a little.
        val half = box * 0.62f + BLUR_REACH * replaceBlurPx
        DrawReach.current?.addLocal(canvas, -half, -half, half, half)
        try {
            canvas.drawText(iconGlyphChars, 0, n, -box / 2f, box / 2f, p)
        } finally {
            if (ie.softness > 0f) p.pathEffect = null
            p.maskFilter = null
        }
    }

    private fun drawLayer(canvas: Canvas, s: VectorSymbol, layer: SymbolLayer, alpha: Float) {
        val paint = iconVectorPaint
        val path: Path = layer.path().platform
        val a = ((tint ushr 24) * alpha * layer.opacity).toInt().coerceIn(0, 255)
        paint.color = (tint and 0x00FFFFFF) or (a shl 24)
        val ie = iconExt
        val extra = (ie?.embolden ?: 0f) * s.unit
        val softVal = ie?.softness ?: 0f
        when {
            layer.stroke -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = layer.strokeWidth + extra * 2f
            }
            extra > 0f || softVal > 0f -> {
                // A heavier weight (or a softer outline) grows the shape by stroking its edge too.
                paint.style = Paint.Style.FILL_AND_STROKE
                paint.strokeWidth = extra * 2f + if (softVal > 0f) s.unit * 0.6f else 0f
            }
            else -> paint.style = Paint.Style.FILL
        }
        val reach = DrawReach.current
        if (reach != null && reach.isCounting) {
            val b = iconPathBounds
            @Suppress("DEPRECATION") path.computeBounds(b, true)
            // A pointed join reaches up to four times its stroke's half width.
            val past =
                (if (paint.style == Paint.Style.FILL) 0f else paint.strokeWidth * 2f) +
                    (if (paint.maskFilter == null) 0f else BLUR_REACH * iconBlurRadius)
            reach.addLocal(canvas, b.left - past, b.top - past, b.right + past, b.bottom + past)
        }
        canvas.drawPath(path, paint)
    }
}

private val iconPathBounds = android.graphics.RectF()

/** The blur of the vector being drawn, in its own units. */
private var iconBlurRadius = 0f

/** A Gaussian is invisible past three sigmas; a mask filter's sigma is 0.58 of its radius. */
private const val BLUR_REACH = 2f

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
