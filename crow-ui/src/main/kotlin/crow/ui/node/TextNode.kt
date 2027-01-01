package crow.ui.node

import android.annotation.TargetApi
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.text.MeasuredText
import android.icu.text.Bidi
import android.os.Build
import android.text.BoringLayout
import android.text.DynamicLayout
import android.text.Layout
import android.text.Spannable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.AlignmentSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LineHeightSpan
import android.text.style.MetricAffectingSpan
import crow.signals.Bindable
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Immutable text styling descriptor shared across [TextNode] instances (one `TextPaint` per style,
 * not per node; RFC §10).
 *
 * The shared paint's color is updated to each node's effective [TextNode.color] right before
 * drawing, so nodes can override color individually and a color-only style swap skips re-shaping
 * and re-layout (see [TextNode.setStyle]). Main-thread only (worker threads in [ParallelShaper]
 * copy the paint into thread-local instances).
 *
 * @param sizePx Text size in pixels.
 * @param color Default ARGB text color, or [TextNode.COLOR_UNSPECIFIED] to inherit content color.
 * @param weight Font weight (`100`..`900`, default `400`; API 26–27 maps `>= 600` to bold).
 * @param align Horizontal paragraph alignment: [ALIGN_START], [ALIGN_CENTER], or [ALIGN_END].
 * @param lineHeightPx Explicit line height in pixels, or `<= 0f` to use natural font metrics.
 * @param letterSpacingEm Additional letter spacing in `em` units (`0f` for default).
 * @param strikethrough Draws a strikethrough line through glyphs when `true`.
 * @param monospace Uses the platform monospace typeface as the base family when `true`.
 */
public class TextNodeStyle
constructor(
    internal val sizePx: Float,
    internal val color: Int,
    internal val weight: Int = 400,
    internal val align: Int = ALIGN_START,
    internal val lineHeightPx: Float = 0f,
    internal val letterSpacingEm: Float = 0f,
    internal val strikethrough: Boolean = false,
    internal val monospace: Boolean = false,
) {
    internal val paint: TextPaint =
        TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            textSize = sizePx
            this.color = color
            if (letterSpacingEm != 0f) letterSpacing = letterSpacingEm
            if (strikethrough) isStrikeThruText = true
            val family =
                if (monospace) android.graphics.Typeface.MONOSPACE
                else android.graphics.Typeface.DEFAULT
            if (weight != 400) {
                typeface =
                    if (android.os.Build.VERSION.SDK_INT >= 28) {
                        android.graphics.Typeface.create(family, weight, false)
                    } else {
                        android.graphics.Typeface.create(
                            family,
                            if (weight >= 600) android.graphics.Typeface.BOLD
                            else android.graphics.Typeface.NORMAL,
                        )
                    }
            } else if (monospace) {
                typeface = family
            }
        }
    private val metrics: Paint.FontMetricsInt = paint.fontMetricsInt

    /** Natural height of one line without extra padding (matches `includeFontPadding = false`). */
    private val naturalLineHeight: Int = metrics.descent - metrics.ascent

    /** Whether an explicit line height was requested (overrides the font's natural metrics). */
    internal val hasCustomLineHeight: Boolean = lineHeightPx > 0f

    /**
     * Height of one line without extra padding (matches `includeFontPadding = false`), honoring
     * [lineHeightPx].
     */
    internal val lineHeight: Int =
        if (hasCustomLineHeight) ceil(lineHeightPx).toInt().coerceAtLeast(1) else naturalLineHeight

    /**
     * Distance from the top of the line to the baseline (vertically centered when
     * [hasCustomLineHeight]).
     */
    internal val baseline: Int = -metrics.ascent + (lineHeight - naturalLineHeight) / 2

    /** Shared paragraph span applying [lineHeight] to every line of a `StaticLayout`. */
    internal val lineHeightSpan: LineHeightSpan? =
        if (hasCustomLineHeight) CustomLineHeightSpan(lineHeight) else null

    internal val layoutAlignment: Layout.Alignment
        get() =
            when (align) {
                ALIGN_CENTER -> Layout.Alignment.ALIGN_CENTER
                ALIGN_END -> Layout.Alignment.ALIGN_OPPOSITE
                else -> Layout.Alignment.ALIGN_NORMAL
            }

    /**
     * Whether text shaped and laid out with [other] has the same glyphs and positions (only the
     * color may differ).
     */
    internal fun sameLayoutAs(other: TextNodeStyle): Boolean =
        sizePx == other.sizePx &&
            weight == other.weight &&
            align == other.align &&
            lineHeightPx == other.lineHeightPx &&
            letterSpacingEm == other.letterSpacingEm &&
            strikethrough == other.strikethrough &&
            monospace == other.monospace

    public companion object {
        /** Aligns lines to the start edge (maps to `Layout.Alignment.ALIGN_NORMAL`). */
        public const val ALIGN_START: Int = 0

        /**
         * Centers lines horizontally within the available width (`Layout.Alignment.ALIGN_CENTER`).
         */
        public const val ALIGN_CENTER: Int = 1

        /** Aligns lines to the end edge (`Layout.Alignment.ALIGN_OPPOSITE`). */
        public const val ALIGN_END: Int = 2
    }
}

/**
 * Applies an explicit line height in px to every line of a [StaticLayout], centering glyphs
 * vertically within the line box to match the single-line [MeasuredText] fast path.
 */
private class CustomLineHeightSpan(private val targetHeight: Int) : LineHeightSpan {
    override fun chooseHeight(
        text: CharSequence,
        start: Int,
        end: Int,
        spanstartv: Int,
        lineHeight: Int,
        fm: Paint.FontMetricsInt,
    ) {
        val originHeight = fm.descent - fm.ascent
        if (originHeight <= 0) return
        val diff = targetHeight - originHeight
        val topAdjust = diff / 2
        val bottomAdjust = diff - topAdjust
        fm.ascent -= topAdjust
        fm.descent += bottomAdjust
        fm.top = minOf(fm.top, fm.ascent)
        fm.bottom = maxOf(fm.bottom, fm.descent)
    }
}

/**
 * Text leaf node (RFC §10).
 *
 * Non-editable single-line text without newlines on API 29+ that fits within the measured width
 * measures plain LTR text directly through `Paint.getRunAdvance` (hitting Minikin's `LayoutCache`
 * without allocating a `CharArray` or native `MeasuredText`) and draws via `Canvas.drawTextRun` on
 * the `CharSequence`. Bidirectional text shapes once into a [MeasuredText] (released after hardware
 * recording to save memory). Multi-line text, editable text, and API 26–28 use `BoringLayout` or
 * `StaticLayout`.
 *
 * Color changes ([setColor], [setContentColor], or a color-only [setStyle]) invalidate the draw
 * phase only; text or metric changes invalidate layout. Main-thread only.
 *
 * @param text Initial text content.
 * @param style Initial [TextNodeStyle].
 */
public class TextNode constructor(text: CharSequence, style: TextNodeStyle) :
    LNode(TEXT), Bindable<CharSequence> {
    /** Current text content. Update via [setText] or [apply]. */
    public var text: CharSequence = text
        internal set

    /** The style the text is shaped, measured and (unless [setColor] overrides it) colored with. */
    public var style: TextNodeStyle = style
        internal set

    /** Maximum number of visible lines (always at least 1). */
    public var maxLines: Int = Int.MAX_VALUE
        internal set

    /**
     * Minimum number of lines whose height is reserved (always at least 1, capped by [maxLines]).
     */
    public var minLines: Int = 1
        internal set

    /** Whether text wraps at soft line breaks when it exceeds the available width. */
    public var softWrap: Boolean
        get() = (textFlags and TF_SOFT_WRAP) != 0
        internal set(value) = setTextFlag(TF_SOFT_WRAP, value)

    /**
     * Visual overflow behavior: [OVERFLOW_CLIP], [OVERFLOW_ELLIPSIS], [OVERFLOW_START_ELLIPSIS], or
     * [OVERFLOW_MIDDLE_ELLIPSIS].
     */
    public var overflow: Int
        get() = (textFlags and TF_OVERFLOW_MASK) ushr TF_OVERFLOW_SHIFT
        internal set(value) {
            textFlags =
                (textFlags and TF_OVERFLOW_MASK.inv()) or ((value and 0x3) shl TF_OVERFLOW_SHIFT)
        }

    private var colorOverride = COLOR_UNSPECIFIED
    private var contentColor = COLOR_UNSPECIFIED

    /**
     * Incremental layout state backed by a platform [DynamicLayout] and its mutable
     * [SpannableStringBuilder] base (API 28+). Allocated lazily in [TextExt] only after an eligible
     * append, so static text nodes pay zero memory overhead.
     */
    private class DynamicState(
        val base: SpannableStringBuilder,
        val layout: DynamicLayout,
        val alignment: Layout.Alignment,
        var prefixHasStrongChar: Boolean,
        var lastParaStart: Int,
        var tailLineHeightSpan: CustomLineHeightSpan?,
        var hasTabsOrRtl: Boolean,
        var closedLineCount: Int = 0,
        var closedMaxLineWidth: Int = 0,
        var closedRightAlignLines: Int = 0,
    ) {
        // Cached 32-line hardware RenderNodes for closed plain-LTR paragraphs (API 29+).
        var chunks: ArrayList<Any>? = null
        var chunkColors: IntArray? = null

        @TargetApi(29)
        fun discardChunks() {
            val list = chunks ?: return
            for (i in list.indices) {
                (list[i] as android.graphics.RenderNode).discardDisplayList()
            }
            list.clear()
            chunks = null
            chunkColors = null
        }
    }

    /**
     * Cold per-text state (brushes, shimmer, bidirectional runs, syntax-highlighted color runs,
     * incremental dynamic layout state, and intrinsic width caches), allocated lazily so plain
     * single-line text nodes stay compact.
     */
    private class TextExt {
        var textBrush: crow.ui.Brush? = null
        var shimmer: crow.ui.TextShimmerState? = null
        var shaderOffsetMatrix: android.graphics.Matrix? = null
        var bidiRuns: IntArray? = null
        var bidiRunWidths: FloatArray? = null
        var colorRunsLayout: Layout? = null
        var colorRuns: ColorRuns? = null
        var dynamic: DynamicState? = null
        var selection: TextSelectionController? = null
        var selectionStart: Int = 0
        var selectionEnd: Int = 0
        var lineLayout: Layout? = null
        var lineLayoutText: CharSequence? = null
        var lineLayoutStyle: TextNodeStyle? = null
        var cachedMaxWidthPx: Float = -1f
        var cachedMinWidthPx: Int = -1
        var change: TextChange? = null
    }

    private var textExt: TextExt? = null

    /**
     * Set before a click handler that only looks for the link under the finger: the text stays a
     * text to accessibility services, not a button (see [isClickAction]).
     */
    internal var tapsText: Boolean
        get() = (textFlags and TF_TAPS_TEXT) != 0
        set(value) = setTextFlag(TF_TAPS_TEXT, value)

    /** Whether a click without a position opens a link: the text has exactly one. */
    internal var tapOpensLink: Boolean
        get() = (textFlags and TF_TAP_OPENS_LINK) != 0
        set(value) = setTextFlag(TF_TAP_OPENS_LINK, value)

    private fun textExt(): TextExt = textExt ?: TextExt().also { textExt = it }

    /** What animates this text from one value to the next ([crow.ui.animateText]), if anything. */
    internal var textChange: TextChange?
        get() = textExt?.change
        set(value) {
            if (value == null && textExt == null) return
            textExt().change = value
        }

    /** Whether the box is as wide as the text, so a change of its width is a change of layout. */
    internal val wrapsWidth: Boolean
        get() = width == WRAP

    internal val shimmer: crow.ui.TextShimmerState?
        get() = textExt?.shimmer

    /**
     * Optional [crow.ui.Brush] painting the glyphs; when non-null, [color] is ignored for glyph
     * fill.
     */
    public val brush: crow.ui.Brush?
        get() = textExt?.textBrush

    /**
     * The color the text is drawn in: the override from [setColor] if any, else the style's, else
     * the content color around it ([setContentColor]: a button's label), else black.
     */
    public val color: Int
        get() =
            when {
                colorOverride != COLOR_UNSPECIFIED -> colorOverride
                style.color != COLOR_UNSPECIFIED -> style.color
                contentColor != COLOR_UNSPECIFIED -> contentColor
                else -> 0xFF000000.toInt()
            }

    private var measured: Any? = null // MeasuredText on API 29+
    private var measuredTextWidth = -1f

    private var textFlags: Int = TF_SOFT_WRAP

    private fun setTextFlag(bit: Int, on: Boolean) {
        textFlags = if (on) textFlags or bit else textFlags and bit.inv()
    }

    private var paragraphRtl: Boolean
        get() = (textFlags and TF_PARAGRAPH_RTL) != 0
        set(value) = setTextFlag(TF_PARAGRAPH_RTL, value)

    private var shapedInRtlLayout: Boolean
        get() = (textFlags and TF_SHAPED_RTL_LAYOUT) != 0
        set(value) = setTextFlag(TF_SHAPED_RTL_LAYOUT, value)

    private var singleLine: Boolean
        get() = (textFlags and TF_SINGLE_LINE) != 0
        set(value) = setTextFlag(TF_SINGLE_LINE, value)

    private var clipToBox: Boolean
        get() = (textFlags and TF_CLIP_TO_BOX) != 0
        set(value) = setTextFlag(TF_CLIP_TO_BOX, value)

    private var textOwnedSpannable: Boolean
        get() = (textFlags and TF_OWNED_SPANNABLE) != 0
        set(value) = setTextFlag(TF_OWNED_SPANNABLE, value)

    private var layout: Layout? = null
    private var layoutMaxWidth = -1

    private var layoutRtl: Boolean
        get() = (textFlags and TF_LAYOUT_RTL) != 0
        set(value) = setTextFlag(TF_LAYOUT_RTL, value)

    // Every visible line of `layout` sits at its right edge, which a wrap-content box narrower than
    // the layout doesn't reach: drawContent shifts the layout into the box.
    private var linesAlignRight: Boolean
        get() = (textFlags and TF_LINES_ALIGN_RIGHT) != 0
        set(value) = setTextFlag(TF_LINES_ALIGN_RIGHT, value)

    private var appendSeen: Boolean
        get() = (textFlags and TF_APPEND_SEEN) != 0
        set(value) = setTextFlag(TF_APPEND_SEEN, value)

    private var mixedDirFallback: Boolean
        get() = (textFlags and TF_MIXED_DIR_FALLBACK) != 0
        set(value) = setTextFlag(TF_MIXED_DIR_FALLBACK, value)

    internal var pendingShapeRtl: Boolean
        get() = (textFlags and TF_PENDING_SHAPE_RTL) != 0
        set(value) = setTextFlag(TF_PENDING_SHAPE_RTL, value)

    internal val hasMeasuredText: Boolean
        get() = measured != null

    private fun clearDynamicLayout(resetAppend: Boolean = false) {
        val te = textExt
        te?.dynamic?.let {
            if (Build.VERSION.SDK_INT >= 29) it.discardChunks()
            te.dynamic = null
        }
        if (resetAppend) {
            appendSeen = false
            mixedDirFallback = false
        }
    }

    @TargetApi(29)
    internal fun discardDynamicDrawChunks() {
        textExt?.dynamic?.discardChunks()
    }

    private fun clearLayout() {
        layout = null
        setTextFlag(TF_LAYOUT_MEASURED_W, false)
    }

    private fun clearWidthCaches() {
        measuredTextWidth = -1f
        textExt?.let {
            it.cachedMaxWidthPx = -1f
            it.cachedMinWidthPx = -1
        }
    }

    /** Binding target: the text. */
    public override fun apply(slot: Int, value: CharSequence) {
        setText(value)
    }

    /**
     * Replaces the text (layout phase).
     *
     * On API 28+, when [value] appends a plain suffix onto the current plain text and this node is
     * eligible (soft-wrapping into a bounded width, no `maxLines` cap or ellipsis), the suffix is
     * appended directly to an internal backing `SpannableStringBuilder` so Android's
     * `DynamicLayout` reflows only the affected tail paragraph(s) instead of rebuilding a full
     * `StaticLayout`.
     */
    public fun setText(value: CharSequence) {
        if (value == text) return
        val old = text
        beginTextChange(old, value)
        text = value
        textOwnedSpannable = false
        val isPlainAppend =
            !neverMeasured && old !is Spanned && value !is Spanned && isPrefixAppend(old, value)
        if (isPlainAppend && tryAppendDynamic(old, value)) {
            measured = null
            clearWidthCaches()
            invalidateLayout()
            return
        }
        appendSeen = isPlainAppend
        if (!isPlainAppend) mixedDirFallback = false
        clearDynamicLayout()
        measured = null
        clearLayout()
        clearWidthCaches()
        // A node never measured has nothing to invalidate (it is born dirty): its binding's first
        // apply must not count as a change (layer promotion) or allocate the node's extension.
        if (neverMeasured) return
        invalidateLayout()
    }

    /** Starts the change animation, if this text has one and is a line it can animate. */
    private fun beginTextChange(old: CharSequence, next: CharSequence) {
        val change = textExt?.change ?: return
        if (neverMeasured) return
        if (old !is String || next !is String || !drawsShaped() || shimmer != null) {
            change.stop()
            return
        }
        val shown = if (change.isRunning) change.drawnWidth else contentWidth.toFloat()
        change.begin(old, next, shown, effectiveRtl())
    }

    /**
     * Replaces the text from an internal [crow.ui.AnnotatedText] binder, marking whether this node
     * exclusively owns the [Spannable] so [buildLayout] can attach [TextNodeStyle.lineHeightSpan]
     * in place without copying into a fresh [SpannableString].
     */
    internal fun setOwnedText(value: CharSequence, ownedSpannable: Boolean) {
        if (value === text && textOwnedSpannable == ownedSpannable) return
        if (!ownedSpannable && !textOwnedSpannable && value == text) return
        if (!ownedSpannable && !textOwnedSpannable) {
            setText(value)
            return
        }
        text = value
        textOwnedSpannable = ownedSpannable
        clearDynamicLayout(resetAppend = true)
        measured = null
        clearLayout()
        clearWidthCaches()
        if (neverMeasured) return
        invalidateLayout()
    }

    /**
     * Invalidates cached shaping and layout after the internal [crow.ui.AnnotatedText] binder
     * mutates its owned [Spannable] in place (e.g. appending streamed tokens without rebuilding
     * unchanged prefix spans).
     */
    internal fun notifyOwnedSpannableMutated(value: Spannable) {
        text = value
        textOwnedSpannable = true
        clearDynamicLayout(resetAppend = true)
        measured = null
        clearLayout()
        clearWidthCaches()
        if (neverMeasured) return
        invalidateLayout()
    }

    /**
     * Replaces [style]. If the new style has identical layout metrics (`sizePx`, `weight`, `align`,
     * `lineHeightPx`, `letterSpacingEm`, `strikethrough`, and `monospace`), shaped glyphs and
     * layouts are kept and only the draw phase is invalidated when the effective [color] changes;
     * otherwise cached shaping/layout is discarded and layout is invalidated. Main-thread only.
     */
    public fun setStyle(value: TextNodeStyle) {
        val old = style
        if (value === old) return
        val oldColor = color
        style = value
        if (value.sameLayoutAs(old)) {
            // Shaped glyphs and layouts stay valid: they don't depend on the color, which every
            // draw sets on the paint it draws with.
            if (color != oldColor && !neverMeasured) invalidateDraw()
            return
        }
        if (textOwnedSpannable) {
            val s = text as? Spannable
            val oldLhs = old.lineHeightSpan
            if (s != null && oldLhs != null) {
                s.removeSpan(oldLhs)
            }
        }
        textExt?.change?.stop() // its glyphs are placed for the old style
        clearDynamicLayout(resetAppend = true)
        measured = null
        clearLayout()
        clearWidthCaches()
        if (neverMeasured) return
        invalidateLayout()
    }

    /** Overrides the style's color ([COLOR_UNSPECIFIED] goes back to it). Draw phase only. */
    public fun setColor(value: Int) {
        if (value == colorOverride) return
        val oldColor = color
        colorOverride = value
        // Like setText: a node never measured was never drawn, so its first binding apply isn't a
        // change.
        if (color != oldColor && !neverMeasured) invalidateDraw()
    }

    /**
     * The color of the content around this text (`LocalContentColor`), used when nothing more
     * specific is set. Draw phase only.
     */
    public fun setContentColor(value: Int) {
        if (value == contentColor) return
        val oldColor = color
        contentColor = value
        if (color != oldColor && !neverMeasured) invalidateDraw()
    }

    /**
     * Sets the [crow.ui.Brush] painting this text's glyphs (`null` restores solid [color]). Draw
     * phase only: never invalidates layout or discards shaped glyphs.
     */
    public fun setBrush(value: crow.ui.Brush?) {
        setBrush(value, crow.signals.currentOwner())
    }

    /**
     * A [crow.ui.ShaderBrush]'s uniforms read signals while drawing, so the first one gives this
     * node a draw reaction. It's created in [owner] (the composing component's) so it is disposed
     * with the component even when the brush arrives later from a style effect. Other brushes need
     * no reaction: a plain Text pays nothing.
     */
    internal fun setBrush(value: crow.ui.Brush?, owner: crow.signals.Owner?) {
        val prev = textExt?.textBrush
        if (value == null && prev == null) return
        val changed =
            if (value is crow.ui.ShaderBrush || prev is crow.ui.ShaderBrush) {
                prev !== value
            } else {
                prev != value
            }
        textExt().textBrush = value
        if (value is crow.ui.ShaderBrush) {
            captureNodeOwner(owner)
            if (extOrNull?.drawReaction == null) {
                ext().drawReaction =
                    crow.signals.runWithOwner(owner) { crow.signals.reaction { invalidateDraw() } }
            }
        }
        if (changed && !neverMeasured) invalidateDraw()
    }

    internal fun setShimmer(state: crow.ui.TextShimmerState?) {
        if (textExt?.shimmer === state) return
        textExt().shimmer = state
        if (!neverMeasured) invalidateDraw()
    }

    /** Sets the maximum number of lines (layout phase). Values below 1 are coerced to 1. */
    public fun setMaxLines(value: Int) {
        val clamped = value.coerceAtLeast(1)
        if (clamped == maxLines) return
        maxLines = clamped
        clearDynamicLayout(resetAppend = true)
        clearLayout()
        if (neverMeasured) return
        invalidateLayout()
    }

    /**
     * Sets the minimum number of lines to reserve height for (layout phase). Values below 1 are
     * coerced to 1.
     */
    public fun setMinLines(value: Int) {
        val clamped = value.coerceAtLeast(1)
        if (clamped == minLines) return
        minLines = clamped
        if (neverMeasured) return
        invalidateLayout()
    }

    /** Sets whether text wraps at soft line breaks (layout phase). */
    public fun setSoftWrap(value: Boolean) {
        if (value == softWrap) return
        softWrap = value
        clearDynamicLayout(resetAppend = true)
        clearLayout()
        if (neverMeasured) return
        invalidateLayout()
    }

    /**
     * Sets how visual overflow is handled (layout phase): [OVERFLOW_CLIP], [OVERFLOW_ELLIPSIS],
     * [OVERFLOW_START_ELLIPSIS], or [OVERFLOW_MIDDLE_ELLIPSIS]. Main-thread only.
     */
    public fun setOverflow(value: Int) {
        if (value == overflow) return
        overflow = value
        clearDynamicLayout(resetAppend = true)
        clearLayout()
        if (neverMeasured) return
        invalidateLayout()
    }

    /**
     * Binding target for `Int` slots: [SLOT_COLOR], [SLOT_MAX_LINES], [SLOT_MIN_LINES], or [LNode]
     * slots.
     */
    public override fun applyInt(slot: Int, value: Int) {
        when (slot) {
            SLOT_COLOR -> setColor(value)
            SLOT_MAX_LINES -> setMaxLines(value)
            SLOT_MIN_LINES -> setMinLines(value)
            SLOT_CONTENT_COLOR -> setContentColor(value)
            else -> super.applyInt(slot, value)
        }
    }

    // Low 16 bits: measureCount; high 16 bits: shapeCount (test diagnostics).
    private var counts: Int = 0

    /** Number of times [measureContent] has run on this node (for tests). */
    internal val measureCount: Int
        get() = counts and 0xFFFF

    /** Number of times [shapeWith] has shaped this node's text (for tests). */
    internal val shapeCount: Int
        get() = (counts ushr 16) and 0xFFFF

    private fun incMeasureCount() {
        val m = (counts and 0xFFFF) + 1
        counts = (counts and 0xFFFF.inv()) or (m and 0xFFFF)
    }

    private fun incShapeCount() {
        val s = ((counts ushr 16) and 0xFFFF) + 1
        counts = (counts and 0xFFFF) or ((s and 0xFFFF) shl 16)
    }

    private val effectiveMinLines: Int
        get() = min(minLines, maxLines)

    override fun intrinsicContentWidth(max: Boolean, maxHeight: Int): Int {
        if (text.isEmpty()) return 0
        return if (max || !softWrap) {
            ceil(unwrappedMaxWidthPx()).toInt()
        } else {
            computeMinWidthPx()
        }
    }

    override fun intrinsicContentHeight(max: Boolean, maxWidth: Int): Int {
        val minL = effectiveMinLines
        if (text.isEmpty()) return minL * style.lineHeight
        if (text.indexOf('\n') < 0) {
            if (maxWidth == INFINITE || !softWrap || unwrappedMaxWidthPx() <= maxWidth) {
                return minL * style.lineHeight
            }
        }
        // Never overwrite `layout` or `layoutMaxWidth`: a clean node whose next measure returns
        // early must continue drawing (and reporting lineCount for) its measured width.
        val current = layout
        val l =
            if (current != null && layoutMaxWidth == maxWidth) current else buildLayout(maxWidth)
        val visibleLines = min(l.lineCount, maxLines)
        val layoutHeight =
            if (visibleLines < l.lineCount && visibleLines > 0) {
                l.getLineBottom(visibleLines - 1)
            } else {
                l.height
            }
        var h = layoutHeight
        if (visibleLines < minL) {
            h += (minL - visibleLines) * style.lineHeight
        }
        return h
    }

    private fun unwrappedMaxWidthPx(): Float {
        if (text.isEmpty()) return 0f
        val fastPath =
            Build.VERSION.SDK_INT >= 29 &&
                !editable &&
                !keepLayout &&
                text !is Spanned &&
                text.indexOf('\n') < 0
        if (fastPath) {
            if (measuredTextWidth >= 0f && shapedInRtlLayout == effectiveRtl()) {
                return measuredTextWidth
            }
            shape()
            return measuredTextWidth
        }
        val cached = textExt?.cachedMaxWidthPx ?: -1f
        if (cached >= 0f) return cached
        activeMountProbe?.onTextDesiredWidth(this)
        val w = Layout.getDesiredWidth(text, style.paint)
        textExt().cachedMaxWidthPx = w
        return w
    }

    private fun computeMinWidthPx(): Int {
        if (text.isEmpty()) return 0
        val cached = textExt?.cachedMinWidthPx ?: -1
        if (cached >= 0) return cached
        val str = text as? String ?: text.toString()
        val iterator = android.icu.text.BreakIterator.getLineInstance()
        iterator.setText(str)
        val paint = style.paint
        var maxW = 0f
        var start = iterator.first()
        var end = iterator.next()
        while (end != android.icu.text.BreakIterator.DONE) {
            var trimEnd = end
            while (trimEnd > start && Character.isWhitespace(str[trimEnd - 1])) {
                trimEnd--
            }
            if (trimEnd > start) {
                activeMountProbe?.onTextDesiredWidth(this)
                val w = Layout.getDesiredWidth(str, start, trimEnd, paint)
                if (w > maxW) maxW = w
            }
            start = end
            end = iterator.next()
        }
        return ceil(maxW).toInt().also { textExt().cachedMinWidthPx = it }
    }

    override fun measureContent(maxWidth: Int, maxHeight: Int) {
        incMeasureCount()
        val minL = effectiveMinLines
        if (text.isEmpty()) {
            // Nothing to shape (MeasuredText rejects empty text): reserve effectiveMinLines.
            singleLine = true
            clipToBox = false
            setTextFlag(TF_LAYOUT_MEASURED_W, false)
            contentWidth = 0
            contentHeight = minL * style.lineHeight
            return
        }
        val rtl = effectiveRtl()
        val existingDyn = textExt?.dynamic
        val reusableDyn =
            if (
                existingDyn != null &&
                    layout === existingDyn.layout &&
                    layoutMaxWidth == maxWidth &&
                    layoutRtl == rtl &&
                    isDynamicEligible(maxWidth)
            ) {
                existingDyn
            } else {
                null
            }
        // The layout direction decides the paragraph direction of text with no strong character.
        if (
            reusableDyn == null &&
                (measured != null || measuredTextWidth >= 0f) &&
                shapedInRtlLayout != rtl
        ) {
            measured = null
            measuredTextWidth = -1f
        }
        if (
            reusableDyn == null &&
                Build.VERSION.SDK_INT >= 29 &&
                !editable &&
                !keepLayout &&
                text !is Spanned &&
                text.indexOf('\n') < 0 &&
                (maxWidth == INFINITE ||
                    measured != null ||
                    measuredTextWidth >= 0f ||
                    text.length * style.paint.textSize * SINGLE_LINE_MIN_EM_PER_CHAR <= maxWidth)
        ) {
            if (measuredTextWidth < 0f) shape(rtl)
            if (measuredTextWidth <= maxWidth) {
                if (existingDyn != null) {
                    clearDynamicLayout()
                    layout = null
                }
                singleLine = true
                clipToBox = false
                setTextFlag(TF_LAYOUT_MEASURED_W, false)
                layoutRtl = rtl
                val change = textExt?.change?.takeIf { it.isRunning }
                val lineWidth = change?.widthToward(measuredTextWidth) ?: measuredTextWidth
                contentWidth = min(ceil(lineWidth).toInt(), maxWidth)
                contentHeight = minL * style.lineHeight
                return
            }
            // Did not fit on one line: drop native MeasuredText immediately rather than keeping it
            // alive alongside the StaticLayout built below (measuredTextWidth stays cached so
            // buildLayout still skips BoringLayout.isBoring and a wider re-measure can reuse it).
            measured = null
        }
        val wasSingleLine = singleLine
        singleLine = false
        textExt?.change?.stop() // it didn't fit on the line after all
        var current: Layout
        var activeDyn: DynamicState? = reusableDyn
        var reusedStatic = false
        if (reusableDyn != null) {
            current = reusableDyn.layout
            setTextFlag(TF_LAYOUT_MEASURED_W, false)
        } else {
            val existing = layout
            if (existing == null || layoutMaxWidth != maxWidth || layoutRtl != rtl) {
                if (layoutMaxWidth != maxWidth || layoutRtl != rtl) mixedDirFallback = false
                current = buildPreferredLayout(maxWidth, rtl)
                activeDyn = textExt?.dynamic?.takeIf { it.layout === current }
                layout = current
                setTextFlag(TF_LAYOUT_MEASURED_W, false)
                layoutMaxWidth = maxWidth
                layoutRtl = rtl
            } else {
                if (existingDyn != null) clearDynamicLayout()
                current = existing
                reusedStatic = !wasSingleLine
            }
        }
        val visibleLines = min(current.lineCount, maxLines)
        // Android's StaticLayout ignores setMaxLines when ellipsize is null, so cap height at
        // the last visible line and clip any remaining lines in drawContent.
        val layoutHeight =
            if (visibleLines < current.lineCount && visibleLines > 0) {
                current.getLineBottom(visibleLines - 1)
            } else {
                current.height
            }
        var h = layoutHeight
        if (visibleLines < minL) {
            h += (minL - visibleLines) * style.lineHeight
        }
        contentHeight = h
        // LNode.measureBox overrides measuredWidth with outerW when width is FILL (bounded) or
        // fixed, and non-start alignment fills maxWidth anyway. Skipping Layout.getLineWidth()
        // avoids re-shaping every visible line via TextLine.metrics() on fillMaxWidth paragraphs.
        // Soft-wrapped lines never draw past maxWidth (only trailing spaces, which draw nothing,
        // can hang over it) unless the box is narrower than a single glyph, so boxes under
        // FIXED_BOX_MIN_EMS keep measuring their lines to decide whether to clip.
        val fixedBoxWidth =
            maxWidth != INFINITE &&
                softWrap &&
                (width == FILL || width >= 0 || style.align != TextNodeStyle.ALIGN_START) &&
                maxWidth >=
                    style.paint.textSize *
                        (FIXED_BOX_MIN_EMS + maxOf(0f, style.paint.letterSpacing))
        if (fixedBoxWidth) {
            linesAlignRight = false
            setTextFlag(TF_LAYOUT_MEASURED_W, false)
            contentWidth = maxWidth
            clipToBox =
                overflow == OVERFLOW_CLIP &&
                    (visibleLines < current.lineCount || layoutHeight > maxHeight)
        } else if (reusedStatic && (textFlags and TF_LAYOUT_MEASURED_W) != 0) {
            // Reusing the exact same StaticLayout at the same constraints (e.g. waking a dormant
            // screen): contentWidth, linesAlignRight and horizontal overflow are unchanged.
            clipToBox =
                overflow == OVERFLOW_CLIP &&
                    (visibleLines < current.lineCount ||
                        (textFlags and TF_LAYOUT_OVERFLOW_W) != 0 ||
                        layoutHeight > maxHeight)
        } else {
            linesAlignRight = false
            var w = 0
            var rightAlignCount = -1
            if (activeDyn != null) {
                val packed = measureDynamicLines(activeDyn, visibleLines)
                w = (packed ushr 32).toInt()
                rightAlignCount = packed.toInt()
            } else {
                // For plain ASCII LTR text (and Spanned text with no MetricAffectingSpans, such as
                // syntax-highlighted code), measuring each line on style.paint avoids
                // StaticLayout's TextLine.handleRun -> TextPaint.set path (which triggers
                // expensive OEM font hooks on every line without changing glyph advances).
                val plainForMeasure =
                    if (!layoutRtl) {
                        when (val t = text) {
                            is Spanned ->
                                if (
                                    !containsTabOrRtl(t, 0, t.length) && !hasMetricAffectingSpan(t)
                                ) {
                                    t.toString()
                                } else {
                                    null
                                }
                            is String -> if (isPlainAscii(t)) t else null
                            else -> null
                        }
                    } else {
                        null
                    }
                if (plainForMeasure != null) {
                    val paint = style.paint
                    for (line in 0 until visibleLines) {
                        val lineW =
                            if (current.getEllipsisCount(line) > 0) {
                                current.getLineWidth(line)
                            } else {
                                val start = current.getLineStart(line)
                                var end = current.getLineEnd(line)
                                if (end > start && plainForMeasure[end - 1] == '\n') end--
                                if (end > start) {
                                    paint.getRunAdvance(
                                        plainForMeasure,
                                        start,
                                        end,
                                        start,
                                        end,
                                        false,
                                        end,
                                    )
                                } else {
                                    0f
                                }
                            }
                        w = maxOf(w, ceil(lineW).toInt())
                    }
                } else {
                    for (line in 0 until visibleLines) {
                        w = maxOf(w, ceil(current.getLineWidth(line)).toInt())
                    }
                }
                activeMountProbe?.onTextLineWidthMeasured(this, visibleLines)
            }
            // Aligned lines are placed within the layout's width, so the text takes all of it.
            contentWidth =
                if (style.align != TextNodeStyle.ALIGN_START && maxWidth != INFINITE) maxWidth
                else min(w, maxWidth)
            // StaticLayout puts a right-to-left paragraph's lines (and, after buildLayout's flip,
            // every line in an RTL layout) at the right of its width, past this narrower box.
            // When all lines do, drawing shifts the layout; when paragraphs differ, lay out again
            // at the box's width (same breaks: no line is wider than it).
            if (current.width > contentWidth && style.align == TextNodeStyle.ALIGN_START) {
                val right =
                    if (rightAlignCount >= 0) {
                        rightAlignCount
                    } else {
                        var r = 0
                        for (line in 0 until visibleLines) if (alignsRight(current, line)) r++
                        r
                    }
                if (right == visibleLines) {
                    linesAlignRight = right > 0
                } else if (right > 0) {
                    mixedDirFallback = true
                    clearDynamicLayout()
                    current = buildLayout(contentWidth, rtl)
                    layout = current
                }
            } else if (contentWidth >= maxWidth) {
                mixedDirFallback = false
            }
            val overflowW = w > contentWidth || (!softWrap && w > maxWidth)
            if (activeDyn == null) {
                setTextFlag(TF_LAYOUT_MEASURED_W, true)
                setTextFlag(TF_LAYOUT_OVERFLOW_W, overflowW)
            }
            clipToBox =
                overflow == OVERFLOW_CLIP &&
                    (visibleLines < current.lineCount || overflowW || layoutHeight > maxHeight)
        }
    }

    /**
     * Number of visible laid-out lines (for tests and diagnostics; 1 on the single-line fast path).
     */
    internal val lineCount: Int
        get() = if (singleLine) 1 else min(layout?.lineCount ?: 0, maxLines)

    /** True when the text draws from its shaped runs, not a platform [Layout] (for tests). */
    internal val drawsShapedRuns: Boolean
        get() =
            singleLine &&
                !editable &&
                !keepLayout &&
                text !is Spanned &&
                text.isNotEmpty() &&
                Build.VERSION.SDK_INT >= 29

    /** Directional runs the shaped line draws (1 unless it is bidirectional; for tests). */
    internal val shapedRunCount: Int
        get() = textExt?.bidiRunWidths?.size ?: 1

    /** Number of ellipsized characters on [line] (0 when not ellipsized or on the fast path). */
    internal fun ellipsisCount(line: Int): Int =
        if (singleLine) 0 else (layout?.getEllipsisCount(line) ?: 0)

    /** Offset of the first ellipsized character on [line] (0 when not ellipsized). */
    internal fun ellipsisStart(line: Int): Int =
        if (singleLine) 0 else (layout?.getEllipsisStart(line) ?: 0)

    /** Width of the single-line shaped text or the widest laid-out line, in px (for tests). */
    internal val laidOutMaxLineWidth: Float
        get() =
            if (singleLine) measuredTextWidth
            else {
                val l = layout ?: return 0f
                var max = 0f
                for (i in 0 until l.lineCount) max = maxOf(max, l.getLineWidth(i))
                max
            }

    /** True when the next measure would shape this text (single line, API 29+, not shaped yet). */
    internal val needsShaping: Boolean
        get() = needsShapingFor(INFINITE, effectiveRtl())

    /**
     * True when the next measure at an upper bound of [availWidth] and layout direction [rtl] would
     * enter the single-line `MeasuredText` fast path and shape this text.
     */
    internal fun needsShapingFor(availWidth: Int, rtl: Boolean): Boolean =
        Build.VERSION.SDK_INT >= 29 &&
            !editable &&
            !keepLayout &&
            text !is Spanned &&
            (measuredTextWidth < 0f || shapedInRtlLayout != rtl) &&
            text.isNotEmpty() &&
            text.indexOf('\n') < 0 &&
            (availWidth == INFINITE ||
                text.length * style.paint.textSize * SINGLE_LINE_MIN_EM_PER_CHAR <= availWidth)

    /** Current platform [Layout] backing this node, or `null` on the shaped fast path (tests). */
    internal val currentLayout: Layout?
        get() = layout

    /**
     * Keeps a platform [Layout] even for single-line non-editable text so [offsetAt], [caretX],
     * [lineOf], [lineTop], and [lineBottom] work for clickable inline spans and selectable text.
     */
    public var keepLayout: Boolean
        get() = (textFlags and TF_KEEP_LAYOUT) != 0
        set(value) {
            if (keepLayout == value) return
            setTextFlag(TF_KEEP_LAYOUT, value)
            clearDynamicLayout()
            measured = null
            clearLayout()
            clearWidthCaches()
            if (!neverMeasured) invalidateLayout()
        }

    /**
     * Editable text keeps a platform [Layout] (no shaped-glyph release) so the caret, the selection
     * and taps can be mapped between offsets and positions ([caretX], [offsetAt]).
     */
    public var editable: Boolean
        get() = (textFlags and TF_EDITABLE) != 0
        set(value) {
            if (editable == value) return
            setTextFlag(TF_EDITABLE, value)
            clearDynamicLayout()
            measured = null
            clearLayout()
            clearWidthCaches()
            invalidateLayout()
        }

    private fun editableLayout(): Layout? {
        val current = layout
        if (current != null) return current
        if (layoutMaxWidth < 0) return null
        val rtl = effectiveRtl()
        return buildPreferredLayout(layoutMaxWidth, rtl).also {
            layout = it
            setTextFlag(TF_LAYOUT_MEASURED_W, false)
            layoutRtl = rtl
        }
    }

    /**
     * Returns the X coordinate of the caret before character [offset] (clamped to
     * `0..text.length`), relative to the text content box, or `0f` if no platform [Layout] has been
     * built (requires [editable] = `true` or a multi-line layout pass). Main-thread only.
     */
    public fun caretX(offset: Int): Float =
        editableLayout()?.getPrimaryHorizontal(offset.coerceIn(0, text.length)) ?: 0f

    /**
     * Returns the 0-based line index containing character [offset] (clamped to `0..text.length`),
     * or `0` if no platform [Layout] has been built. Main-thread only.
     */
    public fun lineOf(offset: Int): Int =
        editableLayout()?.getLineForOffset(offset.coerceIn(0, text.length)) ?: 0

    /**
     * Returns the top Y coordinate of [line] in pixels relative to the text content box, or `0` if
     * no platform [Layout] has been built. Main-thread only.
     */
    public fun lineTop(line: Int): Int = editableLayout()?.getLineTop(line) ?: 0

    /**
     * Returns the bottom Y coordinate of [line] in pixels relative to the text content box, or one
     * line height if no platform [Layout] has been built. Main-thread only.
     */
    public fun lineBottom(line: Int): Int =
        editableLayout()?.getLineBottom(line) ?: style.lineHeight

    /**
     * Returns the start character offset of [line], or `0` if no platform [Layout] has been built.
     */
    public fun lineStart(line: Int): Int = editableLayout()?.getLineStart(line) ?: 0

    /**
     * Returns the exclusive end character offset of [line], or `text.length` if no platform
     * [Layout] has been built.
     */
    public fun lineEnd(line: Int): Int = editableLayout()?.getLineEnd(line) ?: text.length

    /**
     * Computes visual selection rectangle bounds (`[left, top, right, bottom]` per line) for the
     * half-open character range `[start, end)` in content-box coordinates, accurately handling
     * multi-line soft wraps, trailing wrap boundaries, and RTL/BiDi runs.
     */
    internal fun forEachSelectionLineRect(
        start: Int,
        end: Int,
        onRect: (left: Float, top: Float, right: Float, bottom: Float) -> Unit,
    ) {
        val l = selectionLayout() ?: return
        val len = text.length
        val selStart = start.coerceIn(0, len)
        val selEnd = end.coerceIn(selStart, len)
        if (selStart >= selEnd || l.lineCount <= 0) return
        val firstLine = l.getLineForOffset(selStart)
        val lastLine = l.getLineForOffset(selEnd - 1)
        val visibleLimit = min(l.lineCount, maxLines) - 1
        val clampedLast = min(lastLine, visibleLimit)
        if (firstLine > clampedLast) return

        for (line in firstLine..clampedLast) {
            val rtlLine = l.getParagraphDirection(line) == Layout.DIR_RIGHT_TO_LEFT
            val lineEnd = l.getLineEnd(line)
            val xStart: Float =
                if (line == firstLine) {
                    l.getPrimaryHorizontal(selStart)
                } else {
                    if (rtlLine) l.getLineRight(line) else l.getLineLeft(line)
                }
            val xEnd: Float =
                if (line == lastLine) {
                    if (selEnd >= lineEnd && line < l.lineCount - 1) {
                        if (rtlLine) l.getLineLeft(line) else l.getLineRight(line)
                    } else {
                        l.getPrimaryHorizontal(selEnd)
                    }
                } else {
                    if (rtlLine) l.getLineLeft(line) else l.getLineRight(line)
                }
            val left = minOf(xStart, xEnd)
            val right = maxOf(xStart, xEnd)
            val top = l.getLineTop(line).toFloat()
            val bottom = l.getLineBottom(line).toFloat()
            if (right > left && bottom > top) {
                onRect(left, top, right, bottom)
            }
        }
    }

    /**
     * Returns the character offset closest to ([x], [y]) in content-box coordinates, or
     * `text.length` if no platform [Layout] has been built. Main-thread only.
     */
    public fun offsetAt(x: Float, y: Float): Int {
        val l = editableLayout() ?: return text.length
        return l.getOffsetForHorizontal(l.getLineForVertical(y.toInt()), x)
    }

    /** Highlights `[start, end)` as part of [selection]; null for no selection here. */
    internal fun setSelection(selection: TextSelectionController?, start: Int, end: Int) {
        val e = if (selection == null) textExt ?: return else textExt()
        if (e.selection === selection && e.selectionStart == start && e.selectionEnd == end) return
        e.selection = selection
        e.selectionStart = start
        e.selectionEnd = end
        setTextFlag(TF_SELECTED, selection != null)
        invalidateDraw()
    }

    internal val isParagraphRtl: Boolean
        get() = effectiveRtl() || paragraphRtl

    /**
     * What maps characters to places for a selection. One shaped line has no platform [Layout], so
     * it gets one of its own the first time it's selected, kept until the text or its style
     * changes.
     */
    private fun selectionLayout(): Layout? {
        editableLayout()?.let {
            return it
        }
        if (!drawsShaped()) return null
        val e = textExt()
        val kept = e.lineLayout
        if (kept != null && e.lineLayoutText === text && e.lineLayoutStyle === style) return kept
        // Wider than the line, so rounding never wraps it.
        return buildLayout(contentWidth * 2 + style.lineHeight).also {
            e.lineLayout = it
            e.lineLayoutText = text
            e.lineLayoutStyle = style
        }
    }

    /**
     * Where the left edge of [selectionLayout] is drawn, from this node's left edge: the same place
     * [drawContent] puts the text, whichever way it draws it.
     */
    private fun layoutOriginX(l: Layout): Float {
        val boxW = (measuredWidth - contentInsetLeft - contentInsetRight).coerceAtLeast(0)
        val x = contentInsetLeft + singleLineShift(boxW)
        return when {
            drawsShaped() -> x - l.getLineLeft(0)
            linesAlignRight && boxW < l.width -> x + (boxW - l.width)
            else -> x
        }
    }

    /** The character offset nearest to ([x], [y]) in this node's coordinates. */
    internal fun selectionOffsetAt(x: Float, y: Float): Int {
        val l = selectionLayout() ?: return text.length
        val last = min(l.lineCount, maxLines) - 1
        val line = l.getLineForVertical((y - contentInsetTop).toInt()).coerceIn(0, maxOf(last, 0))
        return l.getOffsetForHorizontal(line, x - layoutOriginX(l)).coerceIn(0, text.length)
    }

    /**
     * Where a selection's edge at [offset] is, in this node's coordinates: `out[0]` its x, `out[1]`
     * and `out[2]` the top and bottom of its line. An [isEnd] edge at a line's wrap is at the end
     * of that line, not at the start of the next.
     */
    internal fun selectionEdge(offset: Int, isEnd: Boolean, out: FloatArray) {
        out.fill(0f)
        val l = selectionLayout() ?: return
        if (l.lineCount <= 0) return
        val at = offset.coerceIn(0, text.length)
        val visible = min(l.lineCount, maxLines) - 1
        val line =
            l.getLineForOffset(if (isEnd && at > 0) at - 1 else at).coerceIn(0, maxOf(visible, 0))
        val wraps = isEnd && at >= l.getLineEnd(line) && line < l.lineCount - 1
        val x =
            when {
                !wraps -> l.getPrimaryHorizontal(at)
                l.getParagraphDirection(line) == Layout.DIR_RIGHT_TO_LEFT -> l.getLineLeft(line)
                else -> l.getLineRight(line)
            }
        out[0] = layoutOriginX(l) + x
        out[1] = contentInsetTop + l.getLineTop(line).toFloat()
        out[2] = contentInsetTop + l.getLineBottom(line).toFloat()
    }

    private fun drawSelection(canvas: Canvas, ox: Float, oy: Float) {
        val e = textExt ?: return
        val selection = e.selection ?: return
        val l = selectionLayout() ?: return
        val x = ox + layoutOriginX(l)
        val y = oy + contentInsetTop
        selectionPaint.color = selection.highlightColor(this)
        forEachSelectionLineRect(e.selectionStart, e.selectionEnd) { left, top, right, bottom ->
            canvas.drawRect(x + left, y + top, x + right, y + bottom, selectionPaint)
        }
    }

    /**
     * Returns the character index under ([x], [y]) in content-box coordinates, or `-1` if the point
     * lies outside the visible laid-out line bounds horizontally or vertically. Resolves the actual
     * glyph covering [x] (not merely the nearest caret boundary) so taps on the right half of a
     * link's final character hit that character rather than the exclusive end offset.
     */
    public fun characterOffsetAtOrNull(x: Float, y: Float): Int {
        val l = editableLayout() ?: return -1
        val maxY = min(l.height, contentHeight)
        if (y < 0f || y >= maxY) return -1
        val line = l.getLineForVertical(y.toInt())
        if (line >= maxLines) return -1
        val lineLeft = l.getLineLeft(line)
        val lineRight = l.getLineRight(line)
        if (x < lineLeft || x > lineRight) return -1
        val lineStart = l.getLineStart(line)
        val lineVisibleEnd = l.getLineVisibleEnd(line)
        if (lineStart >= lineVisibleEnd) return -1
        val caret = l.getOffsetForHorizontal(line, x)
        val rtl = l.getParagraphDirection(line) == Layout.DIR_RIGHT_TO_LEFT
        val candidate =
            if (caret >= lineVisibleEnd) {
                lineVisibleEnd - 1
            } else if (caret <= lineStart) {
                lineStart
            } else {
                val caretX = l.getPrimaryHorizontal(caret)
                val before = if (rtl) x > caretX else x < caretX
                if (before) caret - 1 else caret
            }
        return if (candidate in lineStart until lineVisibleEnd && candidate in 0 until text.length)
            candidate
        else -1
    }

    @TargetApi(29) private fun shape(rtl: Boolean = effectiveRtl()) = shapeWith(style.paint, rtl)

    /**
     * Shapes the text with [paint] (the style's paint, or a worker thread's copy of it) for layout
     * direction [inRtlLayout]. Touches only this node's own fields, so distinct nodes can be shaped
     * on different threads ([ParallelShaper]) while the main thread waits.
     */
    @TargetApi(29)
    internal fun shapeWith(paint: Paint, inRtlLayout: Boolean = effectiveRtl()) {
        incShapeCount()
        activeMountProbe?.onTextShaped(this)
        val n = text.length
        shapedInRtlLayout = inRtlLayout
        if (n == 0) {
            paragraphRtl = false
            measured = null
            measuredTextWidth = 0f
            textExt?.let {
                it.bidiRuns = null
                it.bidiRunWidths = null
            }
            return
        }
        // Plain LTR text with no RTL characters needs no CharArray, no ICU Bidi run, and no
        // MeasuredText: Paint.getRunAdvance hits Minikin's LayoutCache directly, returns the
        // bit-exact same float advance as MeasuredText.getWidth, and warms the same cache entry
        // that Canvas.drawTextRun(CharSequence) reads during record.
        val hasRtl = containsRtlChars(text)
        var array: CharArray? = null
        val runs =
            if (
                !hasRtl &&
                    (!inRtlLayout || !TextDirectionHeuristics.FIRSTSTRONG_RTL.isRtl(text, 0, n))
            ) {
                paragraphRtl = false
                null
            } else {
                val chars = CharArray(n).also { text.toString().toCharArray(it, 0, 0, n) }
                array = chars
                visualBidiRuns(chars, inRtlLayout)
            }
        if (runs == null) {
            measured = null
            val advance = paint.getRunAdvance(text, 0, n, 0, n, false, n)
            // With letter spacing the advance is summed word by word and can land a rounding error
            // above the per-character sum: a hair over a whole pixel must not cost another one.
            measuredTextWidth =
                if (paint.letterSpacing == 0f) advance
                else floor(advance).let { if (advance - it < ADVANCE_ROUNDING_PX) it else advance }
            textExt?.let {
                it.bidiRuns = null
                it.bidiRunWidths = null
            }
            return
        }
        val chars = array ?: CharArray(n).also { text.toString().toCharArray(it, 0, 0, n) }
        val builder = MeasuredText.Builder(chars)
        // MeasuredText takes style runs in logical order; each is shaped in its own direction, as
        // StaticLayout shapes a bidi run.
        var next = 0
        while (next < chars.size) {
            var i = 0
            while (runs[i] != next) i += 3
            builder.appendStyleRun(paint, runs[i + 1] - next, runs[i + 2] != 0)
            next = runs[i + 1]
        }
        val mt = builder.setComputeLayout(true).build()
        measured = mt
        measuredTextWidth = mt.getWidth(0, chars.size)
        val te = textExt()
        te.bidiRuns = runs
        te.bidiRunWidths = FloatArray(runs.size / 3) { mt.getWidth(runs[it * 3], runs[it * 3 + 1]) }
    }

    /**
     * Splits [array] into directional runs the way [StaticLayout] would for one line: the paragraph
     * takes its direction from its first strong character, falling back to the layout's
     * ([buildLayout]'s heuristic), then ICU's Unicode bidi algorithm resolves the runs. Returns
     * them in visual order as (start, end, isRtl) triples, or null when the whole text is one LTR
     * run. Sets [paragraphRtl].
     */
    private fun visualBidiRuns(array: CharArray, layoutRtl: Boolean): IntArray? {
        val heuristic =
            if (layoutRtl) TextDirectionHeuristics.FIRSTSTRONG_RTL
            else TextDirectionHeuristics.FIRSTSTRONG_LTR
        val rtl = heuristic.isRtl(array, 0, array.size)
        paragraphRtl = rtl
        val bidi = Bidi(array.size, 0)
        bidi.setPara(array, if (rtl) Bidi.RTL else Bidi.LTR, null)
        val count = bidi.countRuns()
        if (count == 1 && !bidi.getVisualRun(0).isOddRun) return null
        return IntArray(count * 3).also { out ->
            for (i in 0 until count) {
                val run = bidi.getVisualRun(i)
                out[i * 3] = run.start
                out[i * 3 + 1] = run.limit
                out[i * 3 + 2] = if (run.isOddRun) 1 else 0
            }
        }
    }

    private fun truncateAt(): TextUtils.TruncateAt? =
        when (overflow) {
            OVERFLOW_ELLIPSIS -> TextUtils.TruncateAt.END
            OVERFLOW_START_ELLIPSIS -> TextUtils.TruncateAt.START
            OVERFLOW_MIDDLE_ELLIPSIS -> TextUtils.TruncateAt.MIDDLE
            else -> null
        }

    private fun containsRtlChars(cs: CharSequence): Boolean {
        for (i in 0 until cs.length) if (isRtlTrigger(cs[i])) return true
        return false
    }

    /**
     * True for a UTF-16 unit that can make a line bidirectional: Hebrew through Arabic Extended
     * (U+0590–U+08FF), the Hebrew and Arabic presentation forms, the right-to-left marks and
     * embeddings (RLM, RLE, RLO, RLI), and the high surrogates of the supplementary right-to-left
     * blocks (U+10800–U+10FFF, U+1E800–U+1EFFF). A cheap superset: the bidi algorithm decides.
     */
    private fun isRtlTrigger(ch: Char): Boolean =
        ch >= '\u0590' &&
            (ch <= '\u08FF' ||
                ch in '\uFB1D'..'\uFDFF' ||
                ch in '\uFE70'..'\uFEFF' ||
                ch == '\u200F' ||
                ch == '\u202B' ||
                ch == '\u202E' ||
                ch == '\u2067' ||
                ch in '\uD802'..'\uD803' ||
                ch in '\uD83A'..'\uD83B')

    /** True when [layout] places [line] against its right edge (its paragraph's start or end). */
    private fun alignsRight(layout: Layout, line: Int): Boolean {
        val rtlParagraph = layout.getParagraphDirection(line) == Layout.DIR_RIGHT_TO_LEFT
        return when (layout.getParagraphAlignment(line)) {
            Layout.Alignment.ALIGN_NORMAL -> rtlParagraph
            Layout.Alignment.ALIGN_OPPOSITE -> !rtlParagraph
            else -> false
        }
    }

    private fun hasAlignmentSpan(cs: CharSequence): Boolean {
        if (cs !is Spanned) return false
        return cs.getSpans(0, cs.length, AlignmentSpan::class.java).isNotEmpty()
    }

    private fun hasMetricAffectingSpan(spanned: Spanned): Boolean =
        spanned.getSpans(0, spanned.length, MetricAffectingSpan::class.java).isNotEmpty()

    /**
     * The non-overlapping [ForegroundColorSpan] runs of a color-only [Spanned], sorted by start,
     * with the text as a plain [String]: what [drawColorRuns] needs, computed once per [Layout]
     * instead of on every frame (a streaming code block redraws each chunk; per-draw copies and
     * span queries would bring back the garbage this path exists to avoid).
     */
    private class ColorRuns(
        val plain: String,
        val starts: IntArray,
        val ends: IntArray,
        val colors: IntArray,
    )

    private fun colorRunsFor(layout: Layout): ColorRuns? {
        val te = textExt
        if (te != null && te.colorRunsLayout === layout) return te.colorRuns
        val computed = computeColorRuns(layout)
        if (computed != null || te != null) {
            val ext = textExt()
            ext.colorRunsLayout = layout
            ext.colorRuns = computed
        }
        return computed
    }

    private fun computeColorRuns(layout: Layout): ColorRuns? {
        val spanned = text as? Spanned ?: return null
        if (spanned.indexOf('\t') >= 0 || containsRtlChars(spanned)) return null
        for (line in 0 until layout.lineCount) {
            if (layout.getEllipsisCount(line) > 0) return null
        }
        val all = spanned.getSpans(0, spanned.length, Any::class.java)
        if (all.isEmpty()) return null
        var count = 0
        for (span in all) {
            if (span is ForegroundColorSpan) count++ else if (span !is LineHeightSpan) return null
        }
        val starts = IntArray(count)
        val ends = IntArray(count)
        val colors = IntArray(count)
        var n = 0
        for (span in all) {
            if (span !is ForegroundColorSpan) continue
            val st = spanned.getSpanStart(span)
            val en = spanned.getSpanEnd(span)
            if (en <= st) continue
            // Insertion sort by start: spans arrive almost sorted (in the order they were set).
            var j = n - 1
            while (j >= 0 && starts[j] > st) {
                starts[j + 1] = starts[j]
                ends[j + 1] = ends[j]
                colors[j + 1] = colors[j]
                j--
            }
            starts[j + 1] = st
            ends[j + 1] = en
            colors[j + 1] = span.foregroundColor
            n++
        }
        for (i in 1 until n) {
            if (starts[i] < ends[i - 1]) return null
        }
        return ColorRuns(
            spanned.toString(),
            starts.copyOf(n),
            ends.copyOf(n),
            colors.copyOf(n),
        )
    }

    /**
     * Fast path for LTR start-aligned monospace text whose only visual spans are non-overlapping
     * [ForegroundColorSpan]s (syntax-highlighted code blocks).
     *
     * Draws each colored run with [Canvas.drawText], changing only `paint.color`, instead of
     * [Layout.draw], whose `TextLine.handleRun` calls `TextPaint.set` for every span (OEM font
     * hooks run there; on MIUI `Paint.checkMiuiFont` took 18% of the UI thread). Monospace, so
     * splitting a line into runs changes no glyph positions.
     */
    private fun drawColorRuns(canvas: Canvas, layout: Layout, runs: ColorRuns, baseColor: Int) {
        val visibleLines = min(layout.lineCount, maxLines)
        val starts = runs.starts
        val ends = runs.ends
        val colors = runs.colors
        val count = starts.size
        val plain = runs.plain
        val paint = layout.paint
        val prevColor = paint.color
        var spanIdx = 0
        try {
            for (line in 0 until visibleLines) {
                val lineStart = layout.getLineStart(line)
                val lineEnd = layout.getLineVisibleEnd(line)
                if (lineStart >= lineEnd) continue
                val baseline = layout.getLineBaseline(line).toFloat()
                var pos = lineStart
                var runX = 0f
                while (spanIdx < count && ends[spanIdx] <= lineStart) spanIdx++
                var cur = spanIdx
                while (pos < lineEnd) {
                    val nextSpanStart = if (cur < count) starts[cur] else lineEnd
                    if (pos < nextSpanStart) {
                        val segEnd = min(nextSpanStart, lineEnd)
                        paint.color = baseColor
                        canvas.drawText(plain, pos, segEnd, runX, baseline, paint)
                        if (segEnd < lineEnd) runX += paint.measureText(plain, pos, segEnd)
                        pos = segEnd
                    } else {
                        val segEnd = min(ends[cur], lineEnd)
                        paint.color = colors[cur]
                        canvas.drawText(plain, pos, segEnd, runX, baseline, paint)
                        if (segEnd < lineEnd) runX += paint.measureText(plain, pos, segEnd)
                        pos = segEnd
                        if (ends[cur] <= lineEnd) cur++
                    }
                }
            }
        } finally {
            paint.color = prevColor
        }
    }

    /**
     * Eligibility for the incremental [DynamicLayout] path:
     * - API 28+ (`DynamicLayout.Builder`),
     * - plain (non-[Spanned]) text (arbitrary `Spanned` inputs cannot cheaply prove prefix spans
     *   are unchanged),
     * - soft-wrapping (`softWrap == true`) into a bounded width (`maxWidth in 0 until INFINITE`),
     * - no line cap (`maxLines == Int.MAX_VALUE`) and no ellipsis (`overflow == OVERFLOW_CLIP`).
     *
     * Custom line height is supported via per-paragraph [CustomLineHeightSpan]s (so Android's
     * `DynamicLayout.reflow` never expands a whole-text `WrapTogetherSpan` back to offset 0). RTL
     * layouts and bidirectional/RTL content are supported identically to [StaticLayout]; if an
     * append in an RTL layout introduces the first strong LTR character and flips paragraph
     * alignment, [tryAppendDynamic] falls back to a clean rebuild.
     */
    private fun isDynamicEligible(maxWidth: Int): Boolean =
        Build.VERSION.SDK_INT >= 28 &&
            text !is Spanned &&
            softWrap &&
            maxLines == Int.MAX_VALUE &&
            overflow == OVERFLOW_CLIP &&
            maxWidth >= 0 &&
            maxWidth != INFINITE

    private fun isPrefixAppend(old: CharSequence, next: CharSequence): Boolean {
        val oldLen = old.length
        if (oldLen == 0 || next.length <= oldLen) return false
        if (old is String && next is String) return next.startsWith(old)
        for (i in 0 until oldLen) {
            if (next[i] != old[i]) return false
        }
        return true
    }

    private fun resolveAlignment(
        source: CharSequence,
        rtl: Boolean,
        heuristic: android.text.TextDirectionHeuristic,
    ): Layout.Alignment =
        if (rtl && !heuristic.isRtl(source, 0, source.length)) {
            when (style.layoutAlignment) {
                Layout.Alignment.ALIGN_NORMAL -> Layout.Alignment.ALIGN_OPPOSITE
                Layout.Alignment.ALIGN_OPPOSITE -> Layout.Alignment.ALIGN_NORMAL
                else -> style.layoutAlignment
            }
        } else {
            style.layoutAlignment
        }

    private fun containsTabOrRtl(cs: CharSequence, start: Int, end: Int): Boolean {
        for (i in start until end) {
            val ch = cs[i]
            if (ch == '\t' || isRtlTrigger(ch)) return true
        }
        return false
    }

    private fun hasStrongBidiChar(cs: CharSequence, start: Int, end: Int): Boolean {
        val count = end - start
        return count > 0 &&
            TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(cs, start, count) ==
                TextDirectionHeuristics.FIRSTSTRONG_RTL.isRtl(cs, start, count)
    }

    /**
     * Measures only newly closed paragraph lines (folded once into
     * [DynamicState.closedMaxLineWidth] and [DynamicState.closedRightAlignLines]) plus the open
     * tail paragraph's lines. Returns `(maxWidthPx shl 32) or rightAlignLineCount`.
     */
    private fun measureDynamicLines(dyn: DynamicState, visibleLines: Int): Long {
        val current = dyn.layout
        var w = dyn.closedMaxLineWidth
        val tailStartLine =
            if (dyn.lastParaStart > 0) current.getLineForOffset(dyn.lastParaStart) else 0
        var measuredLines = 0
        if (tailStartLine > dyn.closedLineCount) {
            var closedRight = dyn.closedRightAlignLines
            for (line in dyn.closedLineCount until tailStartLine) {
                w = maxOf(w, ceil(current.getLineWidth(line)).toInt())
                if (alignsRight(current, line)) closedRight++
            }
            measuredLines += tailStartLine - dyn.closedLineCount
            dyn.closedMaxLineWidth = w
            dyn.closedRightAlignLines = closedRight
            dyn.closedLineCount = tailStartLine
        }
        var tailRight = 0
        for (line in dyn.closedLineCount until visibleLines) {
            w = maxOf(w, ceil(current.getLineWidth(line)).toInt())
            if (alignsRight(current, line)) tailRight++
        }
        activeMountProbe?.onTextLineWidthMeasured(
            this,
            measuredLines + (visibleLines - dyn.closedLineCount),
        )
        return (w.toLong() shl 32) or
            ((dyn.closedRightAlignLines + tailRight).toLong() and 0xFFFFFFFFL)
    }

    /**
     * Attaches one [CustomLineHeightSpan] per paragraph in `[from, to)` on [sp], returning the open
     * tail paragraph's span (`SPAN_EXCLUSIVE_INCLUSIVE`) or `null` if `[from, to)` is empty or ends
     * with `'\n'`.
     */
    private fun applyParagraphLineHeightSpans(
        sp: Spannable,
        from: Int,
        to: Int,
        lh: Int,
    ): CustomLineHeightSpan? {
        var pStart = from
        while (pStart < to) {
            val nl = TextUtils.indexOf(sp, '\n', pStart, to)
            if (nl >= 0) {
                sp.setSpan(
                    CustomLineHeightSpan(lh),
                    pStart,
                    nl + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                pStart = nl + 1
            } else {
                return CustomLineHeightSpan(lh).also {
                    sp.setSpan(it, pStart, to, Spanned.SPAN_EXCLUSIVE_INCLUSIVE)
                }
            }
        }
        return null
    }

    @TargetApi(28)
    private fun buildDynamicLayout(maxWidth: Int, rtl: Boolean): DynamicState {
        val base = SpannableStringBuilder(text)
        val len = base.length
        val tailSpan =
            if (style.lineHeightSpan != null)
                applyParagraphLineHeightSpans(base, 0, len, style.lineHeight)
            else null
        val lastNl = TextUtils.lastIndexOf(base, '\n', 0, len - 1)
        val heuristic =
            if (rtl) TextDirectionHeuristics.FIRSTSTRONG_RTL
            else TextDirectionHeuristics.FIRSTSTRONG_LTR
        val alignment = resolveAlignment(base, rtl, heuristic)
        val dynLayout =
            DynamicLayout.Builder.obtain(base, style.paint, maxOf(0, maxWidth))
                .setAlignment(alignment)
                .setTextDirection(heuristic)
                .setIncludePad(false)
                .setLineSpacing(0f, 1f)
                .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()
        activeMountProbe?.onTextDynamicLayoutBuilt(this)
        return DynamicState(
            base = base,
            layout = dynLayout,
            alignment = alignment,
            prefixHasStrongChar = !rtl || hasStrongBidiChar(base, 0, len),
            lastParaStart = if (lastNl >= 0) lastNl + 1 else 0,
            tailLineHeightSpan = tailSpan,
            hasTabsOrRtl = containsTabOrRtl(base, 0, len),
        )
    }

    private fun tryAppendDynamic(old: CharSequence, value: CharSequence): Boolean {
        val dyn = textExt?.dynamic ?: return false
        if (layout !== dyn.layout || !isDynamicEligible(layoutMaxWidth)) return false
        val oldLen = dyn.base.length
        if (old.length != oldLen) return false
        if (old !is String && !isPrefixAppend(dyn.base, value)) return false
        val newLen = value.length
        if (layoutRtl && !dyn.prefixHasStrongChar) {
            if (
                resolveAlignment(value, true, TextDirectionHeuristics.FIRSTSTRONG_RTL) !=
                    dyn.alignment
            ) {
                return false
            }
            if (hasStrongBidiChar(value, oldLen, newLen)) dyn.prefixHasStrongChar = true
        }
        if (style.lineHeightSpan != null) {
            val lh = style.lineHeight
            val existingTail = dyn.tailLineHeightSpan
            if (existingTail != null) {
                // SPAN_EXCLUSIVE_INCLUSIVE expands existingTail before DynamicLayout reflows.
                dyn.base.append(value, oldLen, newLen)
                val firstNl = TextUtils.indexOf(value, '\n', oldLen, newLen)
                if (firstNl >= 0) {
                    // CustomLineHeightSpan is not UpdateLayout, so splitting triggers no reflow.
                    dyn.base.setSpan(
                        existingTail,
                        dyn.lastParaStart,
                        firstNl + 1,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                    dyn.tailLineHeightSpan =
                        applyParagraphLineHeightSpans(dyn.base, firstNl + 1, newLen, lh)
                }
            } else {
                // Previous text ended with '\n': copy per-paragraph spans with the suffix so
                // DynamicLayout.reflow sees CustomLineHeightSpan on the new paragraph(s).
                val spannedSuffix = SpannableString(value.subSequence(oldLen, newLen))
                dyn.tailLineHeightSpan =
                    applyParagraphLineHeightSpans(spannedSuffix, 0, spannedSuffix.length, lh)
                dyn.base.append(spannedSuffix)
            }
        } else {
            dyn.base.append(value, oldLen, newLen)
        }
        val lastNl = TextUtils.lastIndexOf(value, '\n', oldLen, newLen - 1)
        if (lastNl >= 0) dyn.lastParaStart = lastNl + 1
        if (!dyn.hasTabsOrRtl && containsTabOrRtl(value, oldLen, newLen)) {
            dyn.hasTabsOrRtl = true
            if (Build.VERSION.SDK_INT >= 29) dyn.discardChunks()
        }
        activeMountProbe?.onTextDynamicLayoutAppended(this)
        return true
    }

    private fun buildPreferredLayout(maxWidth: Int, rtl: Boolean): Layout {
        clearDynamicLayout()
        if (appendSeen && !mixedDirFallback && isDynamicEligible(maxWidth)) {
            val dyn = buildDynamicLayout(maxWidth, rtl)
            textExt().dynamic = dyn
            return dyn.layout
        }
        return buildLayout(maxWidth, rtl)
    }

    private fun buildLayout(maxWidth: Int, rtl: Boolean = effectiveRtl()): Layout {
        val paint = style.paint
        val truncate = truncateAt()
        val hasLineHeight = style.lineHeightSpan != null
        val maybeSingleLine =
            !(measuredTextWidth >= 0f && measuredTextWidth > maxWidth) &&
                text.indexOf('\n') < 0 &&
                (maxWidth == INFINITE ||
                    text.length * paint.textSize * BORING_MIN_EM_PER_CHAR <= maxWidth)
        if (
            maybeSingleLine &&
                !rtl &&
                !hasLineHeight &&
                maxLines == Int.MAX_VALUE &&
                truncate == null &&
                softWrap
        ) {
            activeMountProbe?.onTextBoringLayoutCheck(this)
            val boring = BoringLayout.isBoring(text, paint)
            if (boring != null && boring.width <= maxWidth) {
                activeMountProbe?.onTextBoringLayoutBuilt(this)
                return BoringLayout.make(
                    text,
                    paint,
                    // Without a bound, centered text would be centered in INFINITE.
                    if (maxWidth == INFINITE) boring.width else maxWidth,
                    style.layoutAlignment,
                    1f,
                    0f,
                    boring,
                    false,
                )
            }
        }
        val source: CharSequence =
            if (hasLineHeight) {
                val lhs = style.lineHeightSpan
                val owned = if (textOwnedSpannable) text as? Spannable else null
                if (owned != null && lhs != null) {
                    if (owned.getSpanStart(lhs) != 0 || owned.getSpanEnd(lhs) != owned.length) {
                        owned.setSpan(lhs, 0, owned.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    owned
                } else {
                    SpannableString(text).apply {
                        setSpan(lhs, 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            } else {
                text
            }
        val unbounded = maxWidth == INFINITE
        // The paragraph's direction comes from its content (an English sentence in an RTL layout
        // keeps its period at the end); RTL is only the fallback for text with no strong
        // characters.
        // Start/End stay layout-relative, as everywhere in Crow: platform alignment is relative to
        // the paragraph, so flip it when an RTL layout holds an LTR paragraph.
        val heuristic =
            if (rtl) TextDirectionHeuristics.FIRSTSTRONG_RTL
            else TextDirectionHeuristics.FIRSTSTRONG_LTR
        val alignment = resolveAlignment(source, rtl, heuristic)
        // When softWrap is false without ellipsizing, lay out at the natural unwrapped width so
        // lines only break at explicit '\n' and drawContent clips horizontally to contentWidth.
        // For LTR ALIGN_NORMAL text, StaticLayout places every line at x = 0 regardless of
        // outerWidth, so passing UNWRAPPED_LAYOUT_WIDTH skips a redundant full-text
        // Layout.getDesiredWidth shaping pass before StaticLayout shapes the same text.
        val needsUnwrappedWidth = unbounded || (!softWrap && truncate == null)
        val layoutWidth =
            when {
                needsUnwrappedWidth &&
                    !rtl &&
                    alignment == Layout.Alignment.ALIGN_NORMAL &&
                    source.length <= UNWRAPPED_FAST_MAX_CHARS &&
                    !containsRtlChars(source) &&
                    !hasAlignmentSpan(source) -> UNWRAPPED_LAYOUT_WIDTH
                unbounded -> {
                    activeMountProbe?.onTextDesiredWidth(this)
                    ceil(Layout.getDesiredWidth(source, paint)).toInt().coerceAtLeast(0)
                }
                !softWrap && truncate == null -> {
                    activeMountProbe?.onTextDesiredWidth(this)
                    maxOf(maxWidth, ceil(Layout.getDesiredWidth(source, paint)).toInt())
                }
                else -> maxOf(0, maxWidth)
            }
        val effectiveMaxLines = if (!softWrap && truncate != null) 1 else maxLines
        val builder =
            StaticLayout.Builder.obtain(source, 0, source.length, paint, layoutWidth)
                .setAlignment(alignment)
                .setTextDirection(heuristic)
                .setIncludePad(false)
                .setMaxLines(effectiveMaxLines)
        if (truncate != null && (!unbounded || effectiveMaxLines < Int.MAX_VALUE)) {
            builder.setEllipsize(truncate)
            builder.setEllipsizedWidth(if (unbounded) layoutWidth else maxOf(0, maxWidth))
        }
        activeMountProbe?.onTextStaticLayoutBuilt(this)
        return builder.build()
    }

    private fun applyTextPaint(
        paint: Paint,
        boxW: Float,
        boxH: Float,
        rtl: Boolean,
        hardwareAccelerated: Boolean,
        contentOffsetX: Float = 0f,
    ): Boolean {
        val te = textExt
        val sh = te?.shimmer
        if (sh != null && sh.applyTo(paint, color, boxW, boxH, rtl, contentOffsetX)) {
            return true
        }
        val b = te?.textBrush
        if (b != null) {
            crow.ui.applyBrushToPaint(this, paint, b, boxW, boxH, hardwareAccelerated)
            if (contentOffsetX != 0f) {
                val s = paint.shader
                if (s != null) {
                    val m =
                        te.shaderOffsetMatrix
                            ?: android.graphics.Matrix().also { te.shaderOffsetMatrix = it }
                    m.setTranslate(contentOffsetX, 0f)
                    s.setLocalMatrix(m)
                }
            }
            return true
        }
        paint.color = color
        return false
    }

    /** Whether [drawContent] draws the shaped glyphs of one line, not a platform [Layout]. */
    private fun drawsShaped(): Boolean =
        singleLine && !editable && !keepLayout && text !is Spanned && Build.VERSION.SDK_INT >= 29

    /**
     * How far one line moves right in a box [boxW] wide, per the logical alignment, as
     * buildLayout's StaticLayout would. Start is the right edge in an RTL layout, and in an LTR
     * layout for a right-to-left paragraph.
     */
    private fun singleLineShift(boxW: Int): Float {
        if (!singleLine || editable) return 0f
        val change = textExt?.change?.takeIf { it.isRunning }
        val free = boxW - (change?.drawnWidth ?: contentWidth.toFloat())
        if (free <= 0) return 0f
        val startRight = effectiveRtl() || paragraphRtl
        return when (style.align) {
            TextNodeStyle.ALIGN_CENTER -> free / 2f
            TextNodeStyle.ALIGN_END -> if (startRight) 0f else free
            else -> if (startRight) free else 0f
        }
    }

    override fun drawContent(canvas: Canvas, ox: Float, oy: Float) {
        if (text.isEmpty()) return
        if ((textFlags and TF_SELECTED) == 0) {
            drawText(canvas, ox, oy)
            return
        }
        drawSelection(canvas, ox, oy)
        drawText(canvas, ox, oy)
        // The handles of a text that is selected on its own; a container draws its own over all of
        // its text.
        val own = textSelection ?: return
        val at = IntArray(2)
        positionInRoot(at)
        own.drawHandles(canvas, ox - at[0], oy - at[1])
    }

    /**
     * Notes how far text drawn in this rectangle may put ink: letters lean, hang and stack out of
     * their lines. No font draws further than its own tallest letter, so that is the room around
     * it; marks piled on one letter, or a span that draws what it likes, could be anywhere.
     */
    private fun inkReaches(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        layout: Layout? = null,
    ) {
        val reach = DrawReach.current ?: return
        if (!reach.isCounting) return
        if (hasPiledMarks(text) || (text as? Spanned).drawsItself()) return reach.unknown()
        val paint = layout?.paint ?: style.paint
        paint.getFontMetrics(inkMetrics)
        var room = max(paint.textSize, inkMetrics.bottom - inkMetrics.top)
        // A span may set larger letters than the text's own.
        if (layout != null && text is Spanned) {
            for (i in 0 until layout.lineCount) room =
                max(room, (layout.getLineBottom(i) - layout.getLineTop(i)).toFloat())
        }
        reach.add(canvas, left - room, top - room, right + room, bottom + room)
    }

    private fun drawText(canvas: Canvas, ox: Float, oy: Float) {
        val bx = ox + contentInsetLeft
        val by = oy + contentInsetTop
        val rtl = effectiveRtl()
        val boxW = (measuredWidth - contentInsetLeft - contentInsetRight).coerceAtLeast(0)
        val boxH = (measuredHeight - contentInsetTop - contentInsetBottom).coerceAtLeast(0)
        val x = bx + singleLineShift(boxW)
        if (drawsShaped()) {
            drawMeasured(canvas, bx, by, x, boxW.toFloat(), boxH.toFloat(), rtl)
            return
        }
        // A stream delta can invalidate the layout after placement, before a layer records.
        // Shape at the last measured width just as caret queries do. Keep new lines inside the
        // current box until measure grows it, reusing this layout if the constraints still match.
        val l = editableLayout() ?: return
        if (clipToBox || isLayoutDirty) {
            DrawReach.current?.add(canvas, bx, by, bx + boxW, by + boxH)
        } else {
            val reachW = max(boxW, l.width).toFloat()
            val reachH = max(boxH, l.height).toFloat()
            inkReaches(
                canvas,
                x - (l.width - boxW).coerceAtLeast(0),
                by,
                x + reachW,
                by + reachH,
                l,
            )
        }
        // Lines StaticLayout put at its right edge (measureContent's linesAlignRight) in a box
        // narrower than the layout: shift left so they sit flush inside this node's box.
        val drawX = if (linesAlignRight && boxW < l.width) x + (boxW - l.width).toFloat() else x
        val contentOffsetX = bx - drawX
        // A layout draws with the paint it was built with, which may be an earlier style's (a
        // color-only style change keeps the layout): configure this node's fill on that paint.
        val hasBrush =
            applyTextPaint(
                l.paint,
                boxW.toFloat(),
                boxH.toFloat(),
                rtl,
                canvas.isHardwareAccelerated,
                contentOffsetX,
            )
        val saved = canvas.save()
        canvas.translate(drawX, by)
        try {
            if (clipToBox || isLayoutDirty) {
                canvas.clipRect(contentOffsetX, 0f, contentOffsetX + boxW, boxH.toFloat())
            }
            val activeDyn = textExt?.dynamic?.takeIf { it.layout === l }
            if (
                activeDyn != null &&
                    !hasBrush &&
                    !activeDyn.hasTabsOrRtl &&
                    !layoutRtl &&
                    !rtl &&
                    style.align == TextNodeStyle.ALIGN_START &&
                    text !is Spanned
            ) {
                drawDynamicPlainLtr(canvas, activeDyn, color)
            } else if (
                activeDyn == null &&
                    !hasBrush &&
                    !layoutRtl &&
                    !rtl &&
                    style.align == TextNodeStyle.ALIGN_START &&
                    text is String &&
                    truncateAt() == null &&
                    !containsTabOrRtl(text, 0, text.length) &&
                    text.indexOf('\u00AD') < 0
            ) {
                drawStaticPlainLtr(canvas, l, text as String, color)
            } else {
                val runs =
                    if (
                        !hasBrush &&
                            style.monospace &&
                            !layoutRtl &&
                            !rtl &&
                            style.align == TextNodeStyle.ALIGN_START
                    ) {
                        colorRunsFor(l)
                    } else {
                        null
                    }
                if (runs != null) drawColorRuns(canvas, l, runs, color) else l.draw(canvas)
            }
        } finally {
            if (hasBrush) {
                if (contentOffsetX != 0f && shimmer == null) l.paint.shader?.setLocalMatrix(null)
                l.paint.shader = null
            }
            canvas.restoreToCount(saved)
        }
    }

    /**
     * Fast path for plain LTR start-aligned [DynamicLayout]s without tabs or RTL characters.
     *
     * Draws lines directly via [Canvas.drawText] instead of [Layout.draw] (whose `mSpannedText`
     * path runs `TextLine` + span queries + `TextPaint.set` OEM font hooks on every line because
     * `DynamicLayout` wraps a `SpannableStringBuilder`). On API 29+ hardware canvases, closed
     * paragraphs are grouped into 32-line [android.graphics.RenderNode] chunks recorded once per
     * color, keeping per-chunk streaming draw O(tail lines) on both UI thread and RenderThread.
     */
    private fun drawDynamicPlainLtr(canvas: Canvas, dyn: DynamicState, drawColor: Int) {
        val l = dyn.layout
        val totalLines = min(l.lineCount, maxLines)
        if (totalLines <= 0) return
        val closedLines =
            if (dyn.lastParaStart > 0) min(l.getLineForOffset(dyn.lastParaStart), totalLines) else 0
        var startLine = 0
        if (
            Build.VERSION.SDK_INT >= 29 &&
                canvas.isHardwareAccelerated &&
                closedLines >= TEXT_CHUNK_LINES
        ) {
            startLine = drawDynamicChunks(canvas, dyn, closedLines, drawColor)
        }
        if (startLine < totalLines) {
            drawPlainLtrRange(canvas, dyn, startLine, totalLines, drawColor)
        }
    }

    @TargetApi(29)
    private fun drawDynamicChunks(
        canvas: Canvas,
        dyn: DynamicState,
        closedLines: Int,
        drawColor: Int,
    ): Int {
        val l = dyn.layout
        val fullChunks = closedLines / TEXT_CHUNK_LINES
        val chunks = dyn.chunks ?: ArrayList<Any>(fullChunks).also { dyn.chunks = it }
        var colors = dyn.chunkColors
        if (colors == null || colors.size < fullChunks) {
            val next = IntArray(maxOf(fullChunks, (colors?.size ?: 0) * 2).coerceAtLeast(4))
            colors?.copyInto(next)
            dyn.chunkColors = next
            colors = next
        }
        val layoutW = maxOf(1, l.width)
        for (c in 0 until fullChunks) {
            val fromLine = c * TEXT_CHUNK_LINES
            val toLine = fromLine + TEXT_CHUNK_LINES
            val top = l.getLineTop(fromLine)
            val bottom = l.getLineBottom(toLine - 1)
            val h = maxOf(1, bottom - top)
            val rn: android.graphics.RenderNode
            val needsRecord: Boolean
            if (c < chunks.size) {
                rn = chunks[c] as android.graphics.RenderNode
                needsRecord =
                    colors[c] != drawColor ||
                        !rn.hasDisplayList() ||
                        rn.width != layoutW ||
                        rn.height != h
            } else {
                rn =
                    android.graphics.RenderNode("crow-text-chunk").apply {
                        setClipToBounds(false)
                    }
                chunks.add(rn)
                needsRecord = true
            }
            if (needsRecord) {
                rn.setPosition(0, top, layoutW, top + h)
                val rec = rn.beginRecording()
                try {
                    if (top != 0) rec.translate(0f, -top.toFloat())
                    drawPlainLtrRange(rec, dyn, fromLine, toLine, drawColor)
                } finally {
                    rn.endRecording()
                }
                colors[c] = drawColor
            }
            canvas.drawRenderNode(rn)
        }
        return fullChunks * TEXT_CHUNK_LINES
    }

    private fun isPlainAscii(s: String): Boolean {
        for (i in 0 until s.length) {
            val c = s[i]
            if (c !in ' '..'~' && c != '\n') return false
        }
        return true
    }

    private fun drawStaticPlainLtr(canvas: Canvas, layout: Layout, str: String, drawColor: Int) {
        val visibleLines = min(layout.lineCount, maxLines)
        val paint = layout.paint
        val prevColor = paint.color
        paint.color = drawColor
        try {
            for (line in 0 until visibleLines) {
                val start = layout.getLineStart(line)
                val end = layout.getLineVisibleEnd(line)
                if (end > start && end <= str.length) {
                    canvas.drawText(
                        str,
                        start,
                        end,
                        0f,
                        layout.getLineBaseline(line).toFloat(),
                        paint,
                    )
                }
            }
        } finally {
            paint.color = prevColor
        }
    }

    private fun drawPlainLtrRange(
        canvas: Canvas,
        dyn: DynamicState,
        fromLine: Int,
        toLine: Int,
        drawColor: Int,
    ) {
        if (fromLine >= toLine) return
        val layout = dyn.layout
        activeMountProbe?.onTextDynamicLinesDrawn(this, toLine - fromLine)
        val paint = layout.paint
        val prevColor = paint.color
        val str = text as? String
        val fallback = dyn.base
        paint.color = drawColor
        try {
            for (line in fromLine until toLine) {
                val start = layout.getLineStart(line)
                val end = layout.getLineVisibleEnd(line)
                if (end > start) {
                    val baseline = layout.getLineBaseline(line).toFloat()
                    if (str != null && end <= str.length) {
                        canvas.drawText(str, start, end, 0f, baseline, paint)
                    } else if (end <= fallback.length) {
                        canvas.drawText(fallback, start, end, 0f, baseline, paint)
                    }
                }
            }
        } finally {
            paint.color = prevColor
        }
    }

    @TargetApi(29)
    private fun drawMeasured(
        canvas: Canvas,
        bx: Float,
        by: Float,
        x: Float,
        boxW: Float,
        boxH: Float,
        rtl: Boolean,
    ) {
        if (measuredTextWidth < 0f || shapedInRtlLayout != rtl) {
            shape(rtl)
        }
        val mt = measured as MeasuredText?
        val n = text.length
        val paint = style.paint
        val te = textExt
        val change = te?.change?.takeIf { it.isRunning }
        if (change != null) change.reaches(canvas, x, by + style.baseline, paint)
        else {
            val w = max(max(measuredTextWidth, contentWidth.toFloat()), boxW)
            inkReaches(
                canvas,
                min(x, bx),
                by,
                max(x, bx) + w,
                by + max(boxH, style.lineHeight.toFloat()),
            )
        }
        // Single-line shimmer fast path: translate the canvas by tx and draw glyphs at x - bx - tx
        // so the cached LinearGradient sweeps across the text without calling setLocalMatrix or
        // discarding its native SkShader (0 bytes allocated per frame).
        val sh = te?.shimmer
        if (sh != null) {
            val tx = sh.applyForCanvasTranslate(paint, color, boxW, boxH, rtl)
            if (!tx.isNaN()) {
                val saved = canvas.save()
                canvas.translate(bx + tx, by)
                try {
                    if (n > 0)
                        drawShapedRuns(canvas, mt, n, x - bx - tx, style.baseline.toFloat(), paint)
                } finally {
                    paint.shader = null
                    canvas.restoreToCount(saved)
                }
                return
            }
        }
        // The paint is shared by every node of this style: configure this node's fill per draw.
        val hasBrush = applyTextPaint(paint, boxW, boxH, rtl, canvas.isHardwareAccelerated)
        if (hasBrush) {
            val saved = canvas.save()
            canvas.translate(bx, by)
            try {
                if (change != null) change.draw(canvas, x - bx, style.baseline.toFloat(), paint)
                else if (n > 0)
                    drawShapedRuns(canvas, mt, n, x - bx, style.baseline.toFloat(), paint)
            } finally {
                paint.shader = null
                canvas.restoreToCount(saved)
            }
        } else if (change != null) {
            change.draw(canvas, x, by + style.baseline, paint)
        } else {
            if (n > 0) drawShapedRuns(canvas, mt, n, x, by + style.baseline, paint)
        }
        // Once static glyphs are in a display list, drop native shaping data to save memory.
        // Keep shaped text alive when a brush, shimmer, or tracked draw reaction may re-record.
        if (
            mt != null &&
                canvas.isHardwareAccelerated &&
                te?.textBrush == null &&
                te?.shimmer == null &&
                extOrNull?.drawReaction == null
        ) {
            measured = null
        }
    }

    /**
     * Draws the shaped line with its left edge at [x]: one LTR run, or each bidi run left to right
     * in visual order (a run's `drawTextRun` x is its left edge in either direction). When [mt] was
     * released after an earlier hardware recording, draws the same runs directly from [text]
     * without re-allocating a native [MeasuredText].
     */
    @TargetApi(29)
    private fun drawShapedRuns(
        canvas: Canvas,
        mt: MeasuredText?,
        n: Int,
        x: Float,
        y: Float,
        paint: Paint,
    ) {
        val te = textExt
        val runs = te?.bidiRuns
        val widths = te?.bidiRunWidths
        if (runs == null || widths == null) {
            if (mt != null) {
                canvas.drawTextRun(mt, 0, n, 0, n, x, y, false, paint)
            } else {
                canvas.drawTextRun(text, 0, n, 0, n, x, y, false, paint)
            }
            return
        }
        var left = x
        for (i in widths.indices) {
            val start = runs[i * 3]
            val end = runs[i * 3 + 1]
            val runRtl = runs[i * 3 + 2] != 0
            if (mt != null) {
                canvas.drawTextRun(mt, start, end, start, end, left, y, runRtl, paint)
            } else {
                canvas.drawTextRun(text, start, end, start, end, left, y, runRtl, paint)
            }
            left += widths[i]
        }
    }

    public companion object {
        /**
         * [TextNode.applyInt] slot: the text color override ([TextNode.setColor]). Starts at `10`
         * so `TextNode` slots never collide with [LNode] slots (`SLOT_BACKGROUND = 0`, `SLOT_BORDER
         * = 1`).
         */
        public const val SLOT_COLOR: Int = 10

        /** [TextNode.applyInt] slot: the maximum number of lines ([TextNode.setMaxLines]). */
        public const val SLOT_MAX_LINES: Int = 11

        /** [TextNode.applyInt] slot: the minimum number of lines ([TextNode.setMinLines]). */
        public const val SLOT_MIN_LINES: Int = 12

        /**
         * Internal [TextNode.applyInt] slot: ambient content color ([TextNode.setContentColor]).
         */
        internal const val SLOT_CONTENT_COLOR: Int = 13

        /** Far below anything visible, far above a float's rounding error at text widths. */
        private const val ADVANCE_ROUNDING_PX: Float = 1f / 256f

        private const val TF_SOFT_WRAP: Int = 1 shl 0
        private const val TF_PARAGRAPH_RTL: Int = 1 shl 1
        private const val TF_SHAPED_RTL_LAYOUT: Int = 1 shl 2
        private const val TF_SINGLE_LINE: Int = 1 shl 3
        private const val TF_CLIP_TO_BOX: Int = 1 shl 4
        private const val TF_OWNED_SPANNABLE: Int = 1 shl 5
        private const val TF_LAYOUT_RTL: Int = 1 shl 6
        private const val TF_LINES_ALIGN_RIGHT: Int = 1 shl 7
        private const val TF_KEEP_LAYOUT: Int = 1 shl 8
        private const val TF_EDITABLE: Int = 1 shl 9
        private const val TF_OVERFLOW_SHIFT: Int = 10
        private const val TF_OVERFLOW_MASK: Int = 0x3 shl TF_OVERFLOW_SHIFT
        private const val TF_APPEND_SEEN: Int = 1 shl 12
        private const val TF_LAYOUT_MEASURED_W: Int = 1 shl 13
        private const val TF_LAYOUT_OVERFLOW_W: Int = 1 shl 14
        private const val TF_MIXED_DIR_FALLBACK: Int = 1 shl 15
        private const val TF_PENDING_SHAPE_RTL: Int = 1 shl 16
        private const val TF_SELECTED: Int = 1 shl 17
        private const val TF_TAPS_TEXT: Int = 1 shl 18
        private const val TF_TAP_OPENS_LINK: Int = 1 shl 19
        private val selectionPaint = android.graphics.Paint()

        /**
         * [TextNode.overflow] mode: clip overflowing text at the node's bounds without an ellipsis.
         */
        public const val OVERFLOW_CLIP: Int = 0

        /**
         * [TextNode.overflow] mode: truncate the last visible line with a trailing ellipsis (`…`).
         */
        public const val OVERFLOW_ELLIPSIS: Int = 1

        /** [TextNode.overflow] mode: truncate single-line text with a leading ellipsis (`…`). */
        public const val OVERFLOW_START_ELLIPSIS: Int = 2

        /** [TextNode.overflow] mode: truncate single-line text with a middle ellipsis (`…`). */
        public const val OVERFLOW_MIDDLE_ELLIPSIS: Int = 3

        /**
         * "No override: use the style's color." A fully transparent color nobody draws on purpose
         * (transparent text is `0`), so a fade to transparent never collides with it.
         */
        public const val COLOR_UNSPECIFIED: Int = 0x00000001

        // Large exact IEEE-754 float width used to lay out LTR ALIGN_NORMAL unwrapped text without
        // running a redundant full-text Layout.getDesiredWidth() pass first.
        private const val UNWRAPPED_LAYOUT_WIDTH: Int = 1 shl 24
        private const val UNWRAPPED_FAST_MAX_CHARS: Int = 100_000
        // Lower-bound em-per-character ratios used to skip doomed single-line fast-path shaping
        // (MeasuredText / BoringLayout) on text that clearly wraps across multiple lines.
        private const val SINGLE_LINE_MIN_EM_PER_CHAR: Float = 0.25f
        private const val BORING_MIN_EM_PER_CHAR: Float = 0.50f
        // Widest single glyph cluster, in ems, a soft-wrapped line can be forced to hold (emoji
        // and CJK are about 1.2 em) with headroom; narrower boxes measure lines to decide clipping.
        private const val FIXED_BOX_MIN_EMS: Float = 4f
        // Closed lines per cached hardware RenderNode chunk in growing plain-LTR DynamicLayouts.
        private const val TEXT_CHUNK_LINES: Int = 32
    }
}

private val inkMetrics = Paint.FontMetrics()

/** More marks on one letter than any language writes: they pile up out of the line. */
private fun hasPiledMarks(text: CharSequence): Boolean {
    var run = 0
    for (i in 0 until text.length) {
        val c = text[i]
        if (c < '\u0300') run = 0
        else {
            val type = Character.getType(c)
            val isMark =
                type == Character.NON_SPACING_MARK.toInt() ||
                    type == Character.ENCLOSING_MARK.toInt()
            run = if (isMark) run + 1 else 0
            if (run > MOST_MARKS) return true
        }
    }
    return false
}

/** Whether a span in this text draws on the canvas itself (an inline image, a background). */
private fun Spanned?.drawsItself(): Boolean =
    this != null &&
        (getSpans(0, length, android.text.style.ReplacementSpan::class.java).isNotEmpty() ||
            getSpans(0, length, android.text.style.LineBackgroundSpan::class.java).isNotEmpty() ||
            getSpans(0, length, android.text.style.LeadingMarginSpan::class.java).isNotEmpty())

private const val MOST_MARKS = 3
