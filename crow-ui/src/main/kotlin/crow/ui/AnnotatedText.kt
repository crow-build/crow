package crow.ui

import android.graphics.Typeface
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.MetricAffectingSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.UnderlineSpan
import crow.runtime.Once
import crow.runtime.TextRange
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.runtime.isLiveProp
import crow.runtime.liveIntProp
import crow.runtime.liveProp
import crow.signals.Lane
import crow.signals.Read
import crow.signals.bindInt
import crow.signals.currentOwner
import crow.signals.derived
import crow.signals.externalSignal
import crow.signals.renderEffect
import crow.signals.untrack
import crow.signals.untrackOr
import crow.ui.node.SemanticsAction
import crow.ui.node.TextNode
import crow.ui.node.contentInsetLeft
import crow.ui.node.contentInsetTop
import crow.ui.node.lastPointerLocalX
import crow.ui.node.lastPointerLocalY
import crow.ui.node.replaceSemanticsActions
import crow.ui.node.setLastPointerLocal
import kotlin.math.roundToInt

/**
 * Character-level visual styling applied to a subrange of an [AnnotatedText].
 *
 * Unspecified properties (`color == Unspecified`, `fontSizeSp.isNaN()`, `fontWeight == null`,
 * `false` flags) inherit from the enclosing [TextStyle].
 */
public data class SpanStyle(
    /** Explicit ARGB text color, or [Unspecified] to inherit. */
    public val color: Int = Unspecified,
    /** Explicit ARGB highlight/pill background color, or [Unspecified] for none. */
    public val background: Int = Unspecified,
    /** Explicit font size in sp, or [Float.NaN] to inherit. */
    public val fontSizeSp: Float = Float.NaN,
    /** Explicit font weight, or `null` to inherit. */
    public val fontWeight: FontWeight? = null,
    /** Renders glyphs in italic style when `true`. */
    public val italic: Boolean = false,
    /** Renders glyphs with the platform monospace typeface (ideal for inline code) when `true`. */
    public val monospace: Boolean = false,
    /** Draws an underline under this span when `true`. */
    public val underline: Boolean = false,
    /** Draws a strikethrough line through this span when `true`. */
    public val strikethrough: Boolean = false,
    /** Additional letter spacing in sp, or [Float.NaN] to inherit. */
    public val letterSpacingSp: Float = Float.NaN,
    /**
     * Raises or lowers this span off the line's baseline, for superscripts and subscripts that stay
     * in the text flow (math, footnote marks, chemical formulas). `null` keeps the baseline.
     */
    public val baselineShift: BaselineShift? = null,
    /**
     * Font size relative to the surrounding text (`0.7f` is 70%), or [Float.NaN] to inherit. Unlike
     * [fontSizeSp] it needs no knowledge of the base size, so the same span reads right in a heading
     * and in body text; nested scales multiply. Applied after [fontSizeSp].
     */
    public val fontSizeScale: Float = Float.NaN,
)

/**
 * Vertical offset of a [SpanStyle] as a fraction of the span's own font ascent: positive raises,
 * negative lowers. Shifts of nested spans add up, so a superscript inside a superscript climbs
 * further (`e^{x^2}`).
 */
@JvmInline
public value class BaselineShift(public val multiplier: Float) {
    /** Common shifts. */
    public companion object {
        /** Half the ascent up: a superscript or exponent. */
        public val Superscript: BaselineShift = BaselineShift(0.5f)

        /** Half the ascent down: a subscript or index. */
        public val Subscript: BaselineShift = BaselineShift(-0.5f)
    }
}

/** Associates [item] with the half-open character range `[start, end)` in an [AnnotatedText]. */
public data class SpanRange<out T>(
    public val item: T,
    public val start: Int,
    public val end: Int,
) {
    init {
        require(start >= 0 && end >= start) { "Invalid SpanRange [$start, $end)" }
    }
}

/**
 * Semantic metadata attached to a character subrange of an [AnnotatedText] (for example URL links,
 * `@mentions`, `#hashtags`, or inline citations).
 */
public data class StringAnnotation(
    public val tag: String,
    public val value: String,
)

/**
 * Immutable styled text with inline [SpanStyle] runs and semantic [StringAnnotation] ranges
 * (clickable links, mentions, inline code, rich streaming Markdown).
 *
 * Construct ergonomically with [buildAnnotatedText]. Value-equal instances skip re-layout on live
 * updates, and plain-text [Text] calls never allocate an [AnnotatedText] or [Spanned].
 */
public data class AnnotatedText(
    public val text: String,
    public val spanStyles: List<SpanRange<SpanStyle>> = emptyList(),
    public val annotations: List<SpanRange<StringAnnotation>> = emptyList(),
) : CharSequence by text {
    /**
     * Returns all [StringAnnotation]s covering character [offset], optionally filtered by [tag].
     */
    public fun annotationsAt(offset: Int, tag: String? = null): List<StringAnnotation> {
        if (offset < 0 || offset >= text.length || annotations.isEmpty()) return emptyList()
        val result = ArrayList<StringAnnotation>(2)
        for (range in annotations) {
            if (offset in range.start until range.end && (tag == null || range.item.tag == tag)) {
                result.add(range.item)
            }
        }
        return result
    }

    /** Returns the first [LINK_TAG] URL covering [offset], or `null` if none. */
    public fun linkAt(offset: Int): String? {
        if (offset < 0 || offset >= text.length || annotations.isEmpty()) return null
        for (range in annotations) {
            if (offset in range.start until range.end && range.item.tag == LINK_TAG) {
                return range.item.value
            }
        }
        return null
    }

    /** The plain text, as [CharSequence.toString] requires (not the data class's field dump). */
    override fun toString(): String = text

    /**
     * Converts this [AnnotatedText] into an Android [Spanned] using [scaledDensity] for sp sizes.
     */
    internal fun toSpanned(scaledDensity: Float): Spanned {
        val builder = SpannableStringBuilder(text)
        val len = text.length
        for (range in spanStyles) {
            applySpanRange(builder, range, len, scaledDensity, outSpans = null)
        }
        return builder
    }

    /** Constants for [AnnotatedText]. */
    public companion object {
        /** Standard annotation tag used by [AnnotatedTextBuilder.withLink] and [linkAt]. */
        public const val LINK_TAG: String = "crow.link"

        /** Empty [AnnotatedText] singleton. */
        public val Empty: AnnotatedText = AnnotatedText("")
    }
}

private fun applySpanRange(
    builder: SpannableStringBuilder,
    range: SpanRange<SpanStyle>,
    len: Int,
    scaledDensity: Float,
    outSpans: ArrayList<Any>?,
) {
    val s = range.start.coerceIn(0, len)
    val e = range.end.coerceIn(s, len)
    if (s == e) return
    val st = range.item
    fun attach(span: Any) {
        builder.setSpan(span, s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        outSpans?.add(span)
    }
    if (st.color != Unspecified) {
        attach(ForegroundColorSpan(st.color))
    }
    if (st.background != Unspecified) {
        attach(BackgroundColorSpan(st.background))
    }
    if (!st.fontSizeSp.isNaN() && st.fontSizeSp > 0f) {
        attach(
            AbsoluteSizeSpan(
                (st.fontSizeSp * scaledDensity).roundToInt().coerceAtLeast(1),
                false,
            )
        )
    }
    if (st.monospace || st.fontWeight != null || st.italic) {
        attach(
            SpanTypefaceMetricSpan(
                weight = st.fontWeight?.weight,
                italic = st.italic,
                monospace = st.monospace,
            )
        )
    }
    if (st.underline) {
        attach(UnderlineSpan())
    }
    if (st.strikethrough) {
        attach(StrikethroughSpan())
    }
    if (!st.letterSpacingSp.isNaN()) {
        attach(LetterSpacingSpan(st.letterSpacingSp * scaledDensity))
    }
    if (!st.fontSizeScale.isNaN() && st.fontSizeScale > 0f && st.fontSizeScale != 1f) {
        attach(RelativeSizeSpan(st.fontSizeScale))
    }
    val shift = st.baselineShift
    if (shift != null && shift.multiplier != 0f) {
        // Set after the size spans on the same range, so the ascent is the span's own.
        attach(BaselineShiftSpan(shift.multiplier))
    }
}

/**
 * Incrementally synchronizes a live [AnnotatedText] into a [TextNode], avoiding full
 * [SpannableStringBuilder] and span-object rebuilds on streaming appends and passing plain
 * [String] directly when [AnnotatedText.spanStyles] is empty.
 */
internal class IncrementalSpannedBinder {
    private var builder: SpannableStringBuilder? = null
    private var prevAnnotated: AnnotatedText = AnnotatedText.Empty
    private var lastScaledDensity: Float = Float.NaN
    private var hasBound: Boolean = false
    // Parallel to prevAnnotated.spanStyles; stores either a single span object, an Array<Any>, or null.
    private val attachedSpans = ArrayList<Any?>()
    private val scratch = ArrayList<Any>(4)

    internal val currentSpannable: SpannableStringBuilder?
        get() = builder

    fun bind(next: AnnotatedText, scaledDensity: Float, node: TextNode) {
        if (hasBound && next == prevAnnotated && scaledDensity == lastScaledDensity) return
        val prev = prevAnnotated
        val b = builder
        if (next.spanStyles.isEmpty()) {
            builder = null
            attachedSpans.clear()
            prevAnnotated = next
            lastScaledDensity = scaledDensity
            hasBound = true
            node.setOwnedText(next.text, ownedSpannable = false)
            return
        }
        val canAppend =
            hasBound &&
                scaledDensity == lastScaledDensity &&
                prev.text.isNotEmpty() &&
                next.text.length >= prev.text.length &&
                next.text.startsWith(prev.text)
        if (b != null && canAppend) {
            val prevSpans = prev.spanStyles
            val nextSpans = next.spanStyles
            val limit = minOf(prevSpans.size, nextSpans.size)
            val prevLen = prev.text.length
            var common = 0
            while (common < limit) {
                val p = prevSpans[common]
                if (p.end > prevLen || p != nextSpans[common]) break
                common++
            }
            for (i in attachedSpans.size - 1 downTo common) {
                removeEntry(b, attachedSpans.removeAt(i))
            }
            if (next.text.length > prevLen) {
                b.append(next.text, prevLen, next.text.length)
            }
            val nextLen = next.text.length
            for (i in common until nextSpans.size) {
                attachedSpans.add(addEntry(b, nextSpans[i], nextLen, scaledDensity))
            }
            prevAnnotated = next
            node.notifyOwnedSpannableMutated(b)
            return
        }
        val fresh = SpannableStringBuilder(next.text)
        attachedSpans.clear()
        val nextLen = next.text.length
        val nextSpans = next.spanStyles
        attachedSpans.ensureCapacity(nextSpans.size)
        for (i in nextSpans.indices) {
            attachedSpans.add(addEntry(fresh, nextSpans[i], nextLen, scaledDensity))
        }
        builder = fresh
        prevAnnotated = next
        lastScaledDensity = scaledDensity
        hasBound = true
        node.setOwnedText(fresh, ownedSpannable = true)
    }

    private fun addEntry(
        b: SpannableStringBuilder,
        range: SpanRange<SpanStyle>,
        len: Int,
        scaledDensity: Float,
    ): Any? {
        scratch.clear()
        applySpanRange(b, range, len, scaledDensity, scratch)
        return when (scratch.size) {
            0 -> null
            1 -> scratch[0]
            else -> scratch.toTypedArray()
        }
    }

    private fun removeEntry(b: SpannableStringBuilder, entry: Any?) {
        when (entry) {
            null -> return
            is Array<*> -> {
                for (span in entry) {
                    if (span != null) b.removeSpan(span)
                }
            }
            else -> b.removeSpan(entry)
        }
    }
}

private class LetterSpacingSpan(private val spacingPx: Float) : MetricAffectingSpan() {
    override fun updateDrawState(tp: TextPaint) {
        if (tp.textSize > 0f) tp.letterSpacing = spacingPx / tp.textSize
    }

    override fun updateMeasureState(tp: TextPaint) {
        if (tp.textSize > 0f) tp.letterSpacing = spacingPx / tp.textSize
    }
}

/**
 * Moves glyphs off the baseline by [multiplier] × the paint's ascent (the platform
 * `SuperscriptSpan` hard-codes ½ and ignores direction; this one takes any fraction).
 */
internal class BaselineShiftSpan(val multiplier: Float) : MetricAffectingSpan() {
    // TextPaint.ascent() is negative (above the baseline) and a negative baselineShift raises.
    private fun apply(tp: TextPaint) {
        tp.baselineShift += kotlin.math.ceil(tp.ascent() * multiplier).toInt()
    }

    override fun updateDrawState(tp: TextPaint) = apply(tp)

    override fun updateMeasureState(tp: TextPaint) = apply(tp)
}

/**
 * Merges [weight], [italic], and [monospace] onto the paint's current [Typeface] without clobbering
 * inherited weight/italic/family from enclosing [TextStyle] or outer [SpanStyle]s.
 *
 * Text layout calls this for every styled run on every measure and draw, and `Paint.setTypeface`
 * is not free (some vendor builds hook it), so the span leaves the paint alone when it already has
 * everything the span asks for.
 */
internal class SpanTypefaceMetricSpan(
    val weight: Int?,
    val italic: Boolean,
    val monospace: Boolean,
) : MetricAffectingSpan() {
    private fun resolve(current: Typeface?): Typeface {
        if (current != null && changesNothing(current)) return current
        val baseFamily = if (monospace) Typeface.MONOSPACE else (current ?: Typeface.DEFAULT)
        val resolvedItalic = italic || (current?.isItalic == true)
        if (Build.VERSION.SDK_INT >= 28) {
            val resolvedWeight = weight ?: (current?.weight ?: 400)
            return Typeface.create(baseFamily, resolvedWeight, resolvedItalic)
        }
        val resolvedBold = (weight ?: if (current?.isBold == true) 700 else 400) >= 600
        val styleBits =
            when {
                resolvedBold && resolvedItalic -> Typeface.BOLD_ITALIC
                resolvedBold -> Typeface.BOLD
                resolvedItalic -> Typeface.ITALIC
                else -> Typeface.NORMAL
            }
        return Typeface.create(baseFamily, styleBits)
    }

    /** `true` when [current] already has everything this span asks for (say, inline code in code). */
    private fun changesNothing(current: Typeface): Boolean {
        if (monospace && current !== Typeface.MONOSPACE) return false
        if (italic && !current.isItalic) return false
        if (weight == null) return true
        return if (Build.VERSION.SDK_INT >= 28) current.weight == weight
        else current.isBold == (weight >= 600)
    }

    private fun apply(tp: TextPaint) {
        val current = tp.typeface
        val resolved = resolve(current)
        if (resolved !== current) tp.typeface = resolved
    }

    override fun updateDrawState(tp: TextPaint) = apply(tp)

    override fun updateMeasureState(tp: TextPaint) = apply(tp)
}

/** Builder DSL for constructing an immutable [AnnotatedText] via [buildAnnotatedText]. */
public class AnnotatedTextBuilder(initialCapacity: Int = 64) {
    private val buffer = StringBuilder(initialCapacity)
    private val styles = ArrayList<SpanRange<SpanStyle>>()
    private val annotations = ArrayList<SpanRange<StringAnnotation>>()

    /** Current character length accumulated in this builder. */
    public val length: Int
        get() = buffer.length

    /** Appends plain [text]. */
    public fun append(text: CharSequence): AnnotatedTextBuilder {
        buffer.append(text)
        return this
    }

    /** Appends a single character [ch]. */
    public fun append(ch: Char): AnnotatedTextBuilder {
        buffer.append(ch)
        return this
    }

    /**
     * Appends another [AnnotatedText], preserving and offsetting all of its styles and annotations.
     */
    public fun append(other: AnnotatedText): AnnotatedTextBuilder {
        val base = buffer.length
        buffer.append(other.text)
        for (r in other.spanStyles) styles.add(SpanRange(r.item, base + r.start, base + r.end))
        for (r in other.annotations) annotations.add(
            SpanRange(r.item, base + r.start, base + r.end)
        )
        return this
    }

    /** Applies [style] to everything appended inside [block]. */
    public inline fun withStyle(
        style: SpanStyle,
        block: AnnotatedTextBuilder.() -> Unit,
    ): AnnotatedTextBuilder {
        val start = length
        block()
        val end = length
        if (end > start) addStyle(style, start, end)
        return this
    }

    /**
     * Attaches a semantic [StringAnnotation] (`tag`, `value`) to everything appended inside
     * [block].
     */
    public inline fun withAnnotation(
        tag: String,
        value: String,
        block: AnnotatedTextBuilder.() -> Unit,
    ): AnnotatedTextBuilder {
        val start = length
        block()
        val end = length
        if (end > start) addAnnotation(tag, value, start, end)
        return this
    }

    /**
     * Attaches a clickable link annotation ([AnnotatedText.LINK_TAG] → [url]) and optional visual
     * [style] (defaults to underlined) to everything appended inside [block].
     */
    public inline fun withLink(
        url: String,
        style: SpanStyle = SpanStyle(underline = true),
        block: AnnotatedTextBuilder.() -> Unit,
    ): AnnotatedTextBuilder {
        val start = length
        block()
        val end = length
        if (end > start) {
            addStyle(style, start, end)
            addAnnotation(AnnotatedText.LINK_TAG, url, start, end)
        }
        return this
    }

    /** Manually attaches [style] to `[start, end)`. */
    public fun addStyle(style: SpanStyle, start: Int, end: Int) {
        styles.add(SpanRange(style, start, end))
    }

    /** Manually attaches a semantic annotation (`tag`, `value`) to `[start, end)`. */
    public fun addAnnotation(tag: String, value: String, start: Int, end: Int) {
        annotations.add(SpanRange(StringAnnotation(tag, value), start, end))
    }

    /** Produces the immutable [AnnotatedText]. */
    public fun toAnnotatedText(): AnnotatedText =
        AnnotatedText(
            text = buffer.toString(),
            spanStyles = if (styles.isEmpty()) emptyList() else styles.toList(),
            annotations = if (annotations.isEmpty()) emptyList() else annotations.toList(),
        )
}

/** Builds an immutable [AnnotatedText] using [AnnotatedTextBuilder]. */
public inline fun buildAnnotatedText(block: AnnotatedTextBuilder.() -> Unit): AnnotatedText =
    AnnotatedTextBuilder().apply(block).toAnnotatedText()

/**
 * The annotation a click on [node] opens: the one under the tap, or, for a click without a pointer
 * (TalkBack's double tap, a keyboard's Enter), the text's only annotation if it has exactly one.
 * Consumes the tap position, so a later click without a pointer can't reuse it.
 */
private fun clickedAnnotation(node: TextNode, annotated: AnnotatedText): StringAnnotation? {
    val x = node.lastPointerLocalX
    val y = node.lastPointerLocalY
    node.setLastPointerLocal(Float.NaN, Float.NaN)
    if (x.isNaN() || y.isNaN()) return annotated.annotations.singleOrNull()?.item
    val offset = node.characterOffsetAtOrNull(x - node.contentInsetLeft, y - node.contentInsetTop)
    return if (offset >= 0) annotated.annotationsAt(offset).firstOrNull() else null
}

/**
 * Offers each annotated range of [node]'s text as an accessibility action labelled with its text
 * (TalkBack's actions menu, Switch Access): opening a link by tapping needs a position on the text,
 * which those services don't have. Call [update] at mount, then whenever the text changes.
 */
private class LinkActions(
    private val node: TextNode,
    private val onLinkClick: (tag: String, value: String) -> Unit,
) {
    private var current: List<SemanticsAction> = emptyList()

    fun update(annotated: AnnotatedText) {
        if (current.isEmpty() && annotated.annotations.isEmpty()) return
        val len = annotated.text.length
        val next =
            annotated.annotations.mapNotNull { r ->
                val s = r.start.coerceIn(0, len)
                val e = r.end.coerceIn(s, len)
                if (s == e) return@mapNotNull null
                SemanticsAction(SemanticsAction.CUSTOM, annotated.text.substring(s, e), null) {
                    onLinkClick(r.item.tag, r.item.value)
                    true
                }
            }
        current = node.replaceSemanticsActions(current, next)
    }
}

/**
 * Displays rich styled [AnnotatedText] with inline spans (bold, italic, inline code, colors,
 * highlights) and optional clickable semantic annotations ([onLinkClick]).
 *
 * Updates in place without recomposition when [text] changes (for example during streaming Markdown
 * generation). When [onLinkClick] is provided, tapping any annotated subrange resolves the exact
 * character offset via the laid-out `StaticLayout` and invokes [onLinkClick] with `(tag, value)`.
 */
@Ui
public fun Text(
    text: AnnotatedText,
    style: TextStyle = LocalTextStyle.current,
    @Once modifier: Modifier = Modifier,
    color: Int = Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    softWrap: Boolean = true,
    overflow: TextOverflow = TextOverflow.Clip,
    @Once fontSize: Sp = Sp.Unspecified,
    @Once fontWeight: FontWeight? = null,
    @Once textAlign: TextAlign? = null,
    @Once lineHeight: Sp = Sp.Unspecified,
    @Once letterSpacing: Sp = Sp.Unspecified,
    @Once onLinkClick: ((tag: String, value: String) -> Unit)? = null,
) {
    val scope = currentUiScope() as UiNodeScope
    val env = scope.env
    val liveText = liveProp(text)
    val liveStyle = liveProp(style)
    val liveColor = liveIntProp(color)
    val liveMaxLines = liveIntProp(maxLines)
    val liveMinLines = liveIntProp(minLines)
    val liveOverflow = liveProp(overflow)

    val initialStyle =
        resolveTextStyle(
            untrackOr(TextStyle()) { style },
            fontSize,
            fontWeight,
            textAlign,
            lineHeight,
            letterSpacing,
        )
    var currentAnnotated = if (liveText == null) untrack { text } else AnnotatedText.Empty
    val node = TextNode("", env.textStyle(initialStyle))
    if (liveText == null) {
        if (currentAnnotated.spanStyles.isEmpty()) {
            node.setOwnedText(currentAnnotated.text, ownedSpannable = false)
        } else {
            node.setOwnedText(
                currentAnnotated.toSpanned(env.scaledDensity),
                ownedSpannable = true,
            )
        }
    }
    if (onLinkClick != null) node.keepLayout = true
    node.setColor(untrackOr(Unspecified) { color })
    node.setMaxLines(untrackOr(Int.MAX_VALUE) { maxLines })
    node.setMinLines(untrackOr(1) { minLines })
    node.setSoftWrap(untrackOr(true) { softWrap })
    node.setOverflow(untrackOr(TextOverflow.Clip) { overflow }.value)
    val brushOwner = currentOwner()
    if (initialStyle.brush != null) node.setBrush(initialStyle.brush, brushOwner)

    val effectiveModifier =
        if (onLinkClick != null) {
            modifier.clickable {
                val hit = clickedAnnotation(node, currentAnnotated)
                if (hit != null) onLinkClick(hit.tag, hit.value)
            }
        } else {
            modifier
        }

    emit(scope, node, effectiveModifier)
    val links = onLinkClick?.let { LinkActions(node, it) }
    links?.update(currentAnnotated)

    if (liveText != null) {
        val binder = IncrementalSpannedBinder()
        renderEffect({ liveText.get() }) { next, prev ->
            currentAnnotated = next
            if (prev != next) {
                binder.bind(next, env.scaledDensity, node)
                links?.update(next)
            }
        }
    }
    if (liveStyle != null) {
        renderEffect({ liveStyle.get() }) { s, _ ->
            val resolved =
                resolveTextStyle(s, fontSize, fontWeight, textAlign, lineHeight, letterSpacing)
            node.setStyle(env.textStyle(resolved))
            node.setBrush(resolved.brush, brushOwner)
        }
    }
    if (liveColor != null) bindInt(liveColor, node, TextNode.SLOT_COLOR)
    if (liveMaxLines != null) bindInt(liveMaxLines, node, TextNode.SLOT_MAX_LINES)
    if (liveMinLines != null) bindInt(liveMinLines, node, TextNode.SLOT_MIN_LINES)
    if (isLiveProp(softWrap)) renderEffect({ softWrap }) { w, _ -> node.setSoftWrap(w) }
    if (liveOverflow != null)
        renderEffect({ liveOverflow.get() }) { o, _ -> node.setOverflow(o.value) }
    bindContentColor(node)
}

/**
 * Reactive selection controller for [SelectableText] (outside editable [TextField]s).
 *
 * Tracks the currently selected character [range] (`null` when nothing is selected) in the
 * immediate lane so selection highlights redraw cleanly in `drawBehind` with zero relayout.
 */
public class TextSelectionState {
    private val rangeSignal = externalSignal<TextRange?>(null, lane = Lane.Immediate)
    private val textSignal = externalSignal("", lane = Lane.Immediate)

    /** Currently selected character range, or `null` when nothing is selected. Tracked. */
    public val range: Read<TextRange?>
        get() = rangeSignal

    /** Selected substring (`""` when nothing is selected). Tracked. */
    public val selectedText: Read<String> = derived {
        val r = rangeSignal.value ?: return@derived ""
        val t = textSignal.value
        val s = r.min.coerceIn(0, t.length)
        val e = r.max.coerceIn(s, t.length)
        if (s < e) t.substring(s, e) else ""
    }

    /** Whether a non-empty selection is active. Tracked. */
    public val hasSelection: Boolean
        get() = rangeSignal.value?.let { !it.collapsed } == true

    internal fun bindText(text: String) {
        if (textSignal.peek() == text) return
        textSignal.value = text
        val current = rangeSignal.peek() ?: return
        val clampedStart = current.start.coerceIn(0, text.length)
        val clampedEnd = current.end.coerceIn(0, text.length)
        rangeSignal.value =
            if (clampedStart == clampedEnd) null else TextRange(clampedStart, clampedEnd)
    }

    /** Selects `[start, end)` clamped to the current text length. */
    public fun select(start: Int, end: Int) {
        val len = textSignal.peek().length
        val s = start.coerceIn(0, len)
        val e = end.coerceIn(0, len)
        rangeSignal.value = if (s == e) null else TextRange(s, e)
    }

    /** Selects the entire text content. */
    public fun selectAll() {
        val len = textSignal.peek().length
        rangeSignal.value = if (len > 0) TextRange(0, len) else null
    }

    /** Selects the word surrounding character [offset]. */
    public fun selectWordAt(offset: Int) {
        val text = textSignal.peek()
        if (text.isEmpty()) {
            rangeSignal.value = null
            return
        }
        val idx = offset.coerceIn(0, text.lastIndex)
        var start = idx
        var end = idx + 1
        if (text[idx].isLetterOrDigit() || text[idx] == '_') {
            while (
                start > 0 && (text[start - 1].isLetterOrDigit() || text[start - 1] == '_')
            ) start--
            while (end < text.length && (text[end].isLetterOrDigit() || text[end] == '_')) end++
        }
        rangeSignal.value = TextRange(start, end)
    }

    /** Clears the active selection. */
    public fun clear() {
        rangeSignal.value = null
    }
}

/**
 * Displays non-editable [text] that users can long-press to select (selecting the word under the
 * finger with haptic feedback) and copy to the system clipboard.
 *
 * Selection highlights render directly in `drawBehind` using [LocalTextSelectionColors] with zero
 * relayout. Tapping while a selection is active clears the selection (or invokes [onLinkClick] when
 * tapping a link).
 */
@Ui
public fun SelectableText(
    text: AnnotatedText,
    @Once state: TextSelectionState = TextSelectionState(),
    style: TextStyle = LocalTextStyle.current,
    @Once modifier: Modifier = Modifier,
    color: Int = Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    softWrap: Boolean = true,
    overflow: TextOverflow = TextOverflow.Clip,
    @Once copyOnLongPress: Boolean = false,
    @Once onSelectionChange: ((String) -> Unit)? = null,
    @Once onLinkClick: ((tag: String, value: String) -> Unit)? = null,
) {
    val scope = currentUiScope() as UiNodeScope
    val env = scope.env
    val liveText = liveProp(text)
    val liveStyle = liveProp(style)
    val liveColor = liveIntProp(color)
    val liveMaxLines = liveIntProp(maxLines)
    val liveMinLines = liveIntProp(minLines)
    val liveOverflow = liveProp(overflow)

    val initialStyle =
        resolveTextStyle(
            untrackOr(TextStyle()) { style },
            Sp.Unspecified,
            null,
            null,
            Sp.Unspecified,
            Sp.Unspecified,
        )
    var currentAnnotated = if (liveText == null) untrack { text } else AnnotatedText.Empty
    if (liveText == null) state.bindText(currentAnnotated.text)

    val node = TextNode("", env.textStyle(initialStyle))
    if (liveText == null) {
        if (currentAnnotated.spanStyles.isEmpty()) {
            node.setOwnedText(currentAnnotated.text, ownedSpannable = false)
        } else {
            node.setOwnedText(
                currentAnnotated.toSpanned(env.scaledDensity),
                ownedSpannable = true,
            )
        }
    }
    node.keepLayout = true
    node.setColor(untrackOr(Unspecified) { color })
    node.setMaxLines(untrackOr(Int.MAX_VALUE) { maxLines })
    node.setMinLines(untrackOr(1) { minLines })
    node.setSoftWrap(untrackOr(true) { softWrap })
    node.setOverflow(untrackOr(TextOverflow.Clip) { overflow }.value)
    val brushOwner = currentOwner()
    if (initialStyle.brush != null) node.setBrush(initialStyle.brush, brushOwner)

    val selectionColors = LocalTextSelectionColors.current
    val highlightModifier =
        modifier
            .drawBehind {
                val range = state.range.value ?: return@drawBehind
                if (range.collapsed) return@drawBehind
                val fillColor =
                    selectionColors?.value?.selection ?: ((node.color and 0x00FFFFFF) or 0x40000000)
                // Canvas is already translated to the content-box origin by DrawModifier.
                node.forEachSelectionLineRect(range.min, range.max) { left, top, right, bottom ->
                    drawRect(
                        color = fillColor,
                        left = left,
                        top = top,
                        right = right,
                        bottom = bottom,
                    )
                }
            }
            .combinedClickable(
                onLongClick = {
                    val x = node.lastPointerLocalX
                    val y = node.lastPointerLocalY
                    node.setLastPointerLocal(Float.NaN, Float.NaN)
                    if (x.isNaN() || y.isNaN()) {
                        // A long press without a pointer (TalkBack's double tap and hold): select
                        // it all.
                        state.selectAll()
                    } else {
                        state.selectWordAt(
                            node.offsetAt(x - node.contentInsetLeft, y - node.contentInsetTop)
                        )
                    }
                    val picked = untrack { state.selectedText.value }
                    if (copyOnLongPress && picked.isNotEmpty()) {
                        env.context.copyToClipboard(picked)
                    }
                    onSelectionChange?.invoke(picked)
                },
                onClick = {
                    if (onLinkClick != null) {
                        val hit = clickedAnnotation(node, currentAnnotated)
                        if (hit != null) {
                            onLinkClick(hit.tag, hit.value)
                            return@combinedClickable
                        }
                    }
                    if (untrack { state.hasSelection }) {
                        state.clear()
                        onSelectionChange?.invoke("")
                    }
                },
            )

    emit(scope, node, highlightModifier)
    val links = onLinkClick?.let { LinkActions(node, it) }
    links?.update(currentAnnotated)

    if (liveText != null) {
        val binder = IncrementalSpannedBinder()
        renderEffect({ liveText.get() }) { next, prev ->
            currentAnnotated = next
            state.bindText(next.text)
            if (prev != next) {
                binder.bind(next, env.scaledDensity, node)
                links?.update(next)
            }
        }
    }
    if (liveStyle != null) {
        renderEffect({ liveStyle.get() }) { s, _ ->
            node.setStyle(env.textStyle(s))
            node.setBrush(s.brush, brushOwner)
        }
    }
    if (liveColor != null) bindInt(liveColor, node, TextNode.SLOT_COLOR)
    if (liveMaxLines != null) bindInt(liveMaxLines, node, TextNode.SLOT_MAX_LINES)
    if (liveMinLines != null) bindInt(liveMinLines, node, TextNode.SLOT_MIN_LINES)
    if (isLiveProp(softWrap)) renderEffect({ softWrap }) { w, _ -> node.setSoftWrap(w) }
    if (liveOverflow != null)
        renderEffect({ liveOverflow.get() }) { o, _ -> node.setOverflow(o.value) }
    bindContentColor(node)
}

/** Convenience [SelectableText] overload for plain [String] text. */
@Ui
public fun SelectableText(
    text: String,
    @Once state: TextSelectionState = TextSelectionState(),
    style: TextStyle = LocalTextStyle.current,
    @Once modifier: Modifier = Modifier,
    color: Int = Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    softWrap: Boolean = true,
    overflow: TextOverflow = TextOverflow.Clip,
    @Once copyOnLongPress: Boolean = false,
    @Once onSelectionChange: ((String) -> Unit)? = null,
) {
    SelectableText(
        text = AnnotatedText(text),
        state = state,
        style = style,
        modifier = modifier,
        color = color,
        maxLines = maxLines,
        minLines = minLines,
        softWrap = softWrap,
        overflow = overflow,
        copyOnLongPress = copyOnLongPress,
        onSelectionChange = onSelectionChange,
    )
}
