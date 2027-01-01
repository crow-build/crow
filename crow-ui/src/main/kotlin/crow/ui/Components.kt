@file:kotlin.jvm.JvmMultifileClass
@file:kotlin.jvm.JvmName("ComponentsKt")

package crow.ui

import crow.runtime.BoundTo
import crow.runtime.FusedModifiers
import crow.runtime.FusedTarget
import crow.runtime.LeafVariant
import crow.runtime.Once
import crow.runtime.OnceContent
import crow.runtime.Ui
import crow.runtime.UiRegion
import crow.runtime.UiScope
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.runtime.isLiveProp
import crow.runtime.liveIntProp
import crow.runtime.liveProp
import crow.signals.bind
import crow.signals.bindInt
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.renderEffect
import crow.signals.untrack
import crow.signals.untrackOr
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.node.TextNodeStyle
import crow.ui.node.discardLayers
import crow.ui.node.hostLastInteractionUptimeMillis
import kotlin.jvm.JvmInline

/**
 * The host window's current width and height in density-independent pixels, backed by separate
 * fine-grained external signals.
 *
 * Reading [width] subscribes only to width changes (so height-only changes like IME resize don't
 * invalidate width-class layouts); reading [height] subscribes only to height changes. Updates live
 * on rotation, split-screen resize, foldable posture changes, and freeform window resizes.
 */
public class WindowSize internal constructor(initialWidth: Dp, initialHeight: Dp) {
    private val widthSignal = crow.signals.externalSignal(initialWidth)
    private val heightSignal = crow.signals.externalSignal(initialHeight)

    /** Current host window width in dp. Tracked (external signal). */
    public val width: Dp
        get() = widthSignal.value

    /** Current host window height in dp. Tracked (external signal). */
    public val height: Dp
        get() = heightSignal.value

    internal fun update(widthDp: Dp, heightDp: Dp) {
        if (widthSignal.peek() != widthDp) widthSignal.value = widthDp
        if (heightSignal.peek() != heightDp) heightSignal.value = heightDp
    }
}

/**
 * Emission target for Crow UI components (RFC §8.1): holds the current `parent` node and host
 * `env`. Inside a [NodeRegion], emitted nodes are inserted before the region's end anchor and
 * tracked so the region can hide, reorder, or clear them.
 *
 * Each container's content emits through a pooled scope at `depth + 1` (via internal `enter`),
 * avoiding per-container scope allocations and keeping outer scopes intact on exceptions. This
 * relies on single-threaded, strictly nested UI mounting on the main thread; callers must never
 * retain a [UiNodeScope] beyond the invocation that received it.
 *
 * @param env Host environment shared across the mounted tree.
 */
public class UiNodeScope
internal constructor(
    parent: LNode,
    public val env: UiEnv,
    @PublishedApi internal val anchor: LNode?,
    @PublishedApi internal val region: NodeRegion?,
    internal val depth: Int,
    internal val stampDirection: crow.runtime.LayoutDirection? = null,
) : UiScope {
    /** The node children are currently emitted into. */
    public val parent: LNode
        get() = cursor

    @PublishedApi internal var cursor: LNode = parent

    /** The scope a container's content emits through: the next depth's, pointed into [node]. */
    @PublishedApi internal fun enter(node: LNode): UiNodeScope = env.scopeAt(depth + 1, node)

    override fun openRegion(): UiRegion {
        // A zero-size anchor marks the region's position among the parent's children.
        val anchor = zeroSizeNode()
        emit(this, anchor, Modifier)
        return NodeRegion(parent, env, anchor, region, depth, stampDirection = stampDirection)
            .also { region?.children?.add(it) }
    }
}

/**
 * A dynamic region within a Crow UI parent node (used by control-flow branches, keyed lists, and
 * transitions; RFC §7.2 & §7.3).
 *
 * Emitted nodes are inserted before the region's internal end `anchor` and removed on [clear].
 * Visibility ([setRevealed]), dormancy ([setDormant]), and inertness ([setInert]) cascade to any
 * nested regions opened inside this one.
 *
 * Ordered child regions created via [openChild] (used by keyed lists) also bookend their nodes with
 * an internal `start` anchor so moving an item moves one contiguous range of sibling nodes.
 */
public class NodeRegion
internal constructor(
    private val parent: LNode,
    internal val env: UiEnv,
    private val anchor: LNode,
    private val parentRegion: NodeRegion?,
    private val depth: Int,
    private val start: LNode? = null,
    private val stampDirection: crow.runtime.LayoutDirection? = null,
) : UiRegion {
    internal val nodes = ArrayList<LNode>(2)
    internal val children = ArrayList<NodeRegion>(0)
    private var revealed = true

    /** A transition's state for this region (see SlideNavTransition): collected with the region. */
    internal var motion: Any? = null

    /**
     * Optional callback notified whenever a transition updates this region's normalized depth
     * (`navDepth()`).
     */
    internal var depthSink: ((Float) -> Unit)? = null

    internal val parentNode: LNode
        get() = parent

    /** Every non-anchor node this region's content placed in its parent, including nested regions'. */
    internal fun collectNodes(out: ArrayList<LNode>) {
        for (i in 0 until nodes.size) {
            val n = nodes[i]
            if (!n.isAnchor) out.add(n)
        }
        for (i in 0 until children.size) children[i].collectNodes(out)
    }

    /** Whether content emitted here is hidden (this region or an enclosing one is not revealed). */
    internal val isHidden: Boolean
        get() = !revealed || parentRegion?.isHidden == true

    override val scope: UiScope
        get() = UiNodeScope(parent, env, anchor, this, depth, stampDirection)

    override fun clear() {
        // Regions opened inside this one go too: their content was inserted into the same parent.
        (motion as? CancellableMotion)?.cancel()
        motion = null
        depthSink = null
        while (children.isNotEmpty()) {
            children.removeAt(children.lastIndex).clear()
        }
        for (node in nodes) {
            parent.remove(node)
            node.discardLayers()
        }
        nodes.clear()
    }

    override fun setRevealed(revealed: Boolean) {
        if (this.revealed == revealed) return
        this.revealed = revealed
        applyHidden()
    }

    private fun applyHidden() {
        val hidden = isHidden
        for (node in nodes) node.isHidden = hidden
        for (child in children) child.applyHidden()
        notifyStateListeners()
    }

    /**
     * Told after this region's hidden, dormant or inert state changed, or an enclosing region's: an
     * overlay opened from here follows its opener (hidden with a covered screen, inert under a
     * modal one), though its nodes live in the host's overlay layer.
     */
    internal var stateListeners: ArrayList<() -> Unit>? = null

    private fun notifyStateListeners() {
        val listeners = stateListeners ?: return
        for (l in listeners.toTypedArray()) l()
    }

    private var dormant = false
    private var inert = false

    /** Whether content emitted here is dormant (this region or an enclosing one is). */
    internal val isDormant: Boolean
        get() = dormant || parentRegion?.isDormant == true

    /** Whether content emitted here is inert (this region or an enclosing one is). */
    internal val isInert: Boolean
        get() = inert || parentRegion?.isInert == true

    override fun setDormant(dormant: Boolean) {
        if (this.dormant == dormant) return
        this.dormant = dormant
        applyStates()
    }

    override fun setInert(inert: Boolean) {
        if (this.inert == inert) return
        this.inert = inert
        applyStates()
        if (env.sharedBounds.isNotEmpty()) {
            for (match in env.sharedBounds.values.toList()) match.refresh()
        }
    }

    private fun applyStates() {
        val d = isDormant
        val i = isInert
        for (node in nodes) {
            node.isDormant = d
            node.isInert = i
        }
        for (child in children) child.applyStates()
        notifyStateListeners()
    }

    override fun openChild(before: UiRegion?): UiRegion {
        val at = (before as NodeRegion?)?.start ?: anchor
        val start = zeroSizeNode()
        val end = zeroSizeNode()
        parent.insertBefore(start, at)
        parent.insertBefore(end, at)
        nodes += start
        nodes += end
        return NodeRegion(parent, env, end, this, depth, start, stampDirection).also {
            children += it
        }
    }

    override fun moveChild(child: UiRegion, before: UiRegion?) {
        val c = child as NodeRegion
        parent.moveRange(c.start!!, c.anchor, (before as NodeRegion?)?.start ?: anchor)
    }

    override fun removeChild(child: UiRegion) {
        val c = child as NodeRegion
        c.clear()
        parent.remove(c.start!!)
        parent.remove(c.anchor)
        nodes.remove(c.start)
        nodes.remove(c.anchor)
        children.remove(c)
    }
}

/** A zero-size box: marks a position among a parent's children. */
internal fun zeroSizeNode(): LNode =
    LNode(LNode.BOX).apply {
        width = 0
        height = 0
        isAnchor = true
    }

/**
 * [Text]'s `color` when it doesn't override the style's color (Compose's `Color.Unspecified`).
 * Fully transparent, so no real color collides with it (transparent text is `0`).
 */
public const val Unspecified: Int = 0x00000001

/** The fallback style when a live style isn't ready at mount (shared: no allocation per text). */
private val DefaultTextStyle = TextStyle()

/**
 * A font measurement in scale-independent pixels (sp), matching Compose's `TextUnit` for
 * typography.
 *
 * @param value Magnitude in sp (or [Float.NaN] for [Unspecified]).
 */
@JvmInline
public value class Sp(public val value: Float) {
    /** Companion holding [Unspecified]. */
    public companion object {
        /** An unspecified [Sp] value (inherits from [TextStyle] or font defaults). */
        public val Unspecified: Sp = Sp(Float.NaN)
    }
}

/** Converts this [Int] to scale-independent pixels ([Sp]). */
public val Int.sp: Sp
    get() = Sp(toFloat())

/** Converts this [Float] to scale-independent pixels ([Sp]). */
public val Float.sp: Sp
    get() = Sp(this)

/** Converts this [Double] to scale-independent pixels ([Sp]), so `1.6.sp` needs no `f`. */
public val Double.sp: Sp
    get() = Sp(toFloat())

/**
 * Visual styling for [Text] and [TextField] (RFC §10): font size, color, weight, alignment, line
 * height, letter spacing, and optional glyph-fill [brush].
 *
 * `lineHeightSp` and `letterSpacingSp` default to [Float.NaN] ("unspecified"), using the font's
 * natural line height and default glyph tracking. When [brush] is non-null, glyphs are painted with
 * [brush] sized to the text node's content bounds and [color] (as well as `Text(color = ...)` and
 * [LocalContentColor]) is ignored for the glyph fill.
 *
 * @param fontSizeSp Font size in scale-independent pixels (sp).
 * @param color Explicit ARGB text color, or [Unspecified] to inherit [LocalContentColor] (falling
 *   back to black). Ignored for glyph fill when [brush] is non-null.
 * @param fontWeight Typographic weight in `100..900`.
 * @param textAlign Horizontal alignment within the text's layout box.
 * @param lineHeightSp Explicit line height in sp, or [Float.NaN] to use the font's natural line
 *   height.
 * @param letterSpacingSp Additional letter spacing in sp (positive expands, negative tightens), or
 *   [Float.NaN] for default tracking.
 * @param brush Optional [Brush] (gradient or [ShaderBrush]) used to paint the glyphs; overrides
 *   [color] for the glyph fill when non-null.
 * @param strikethrough Draws a strikethrough line through the text when `true`.
 * @param monospace Renders the whole text in the platform monospace typeface when `true`.
 */
public data class TextStyle(
    val fontSizeSp: Float = 14f,
    /**
     * [Unspecified] (the default) takes the content color around the text (`LocalContentColor`),
     * else black. Ignored for glyph fill when [brush] is non-null.
     */
    val color: Int = Unspecified,
    val fontWeight: FontWeight = FontWeight.Normal,
    val textAlign: TextAlign = TextAlign.Start,
    /** Explicit line height in sp, or [Float.NaN] to use the font's natural line height. */
    val lineHeightSp: Float = Float.NaN,
    /**
     * Additional letter spacing in sp (positive expands, negative tightens), or [Float.NaN] for
     * default tracking.
     */
    val letterSpacingSp: Float = Float.NaN,
    /**
     * Optional [Brush] painting the glyphs, sized to the text node's content bounds. When non-null,
     * [color] is ignored for glyph fill.
     */
    val brush: Brush? = null,
    /** Draws a strikethrough line through the text when `true`. */
    val strikethrough: Boolean = false,
    /**
     * Sets the platform monospace typeface on the text's base paint (code blocks, terminals).
     * Prefer this to a whole-text `SpanStyle(monospace = true)`: a span re-applies the typeface to
     * every styled run on each measure and draw, which costs real frames on long highlighted code.
     */
    val monospace: Boolean = false,
)

/**
 * Convenience factory constructing a [TextStyle] with typed [Sp] values (`TextStyle(fontSize =
 * 16.sp, fontWeight = FontWeight.Bold)`).
 */
public fun TextStyle(
    fontSize: Sp,
    color: Int = Unspecified,
    fontWeight: FontWeight = FontWeight.Normal,
    textAlign: TextAlign = TextAlign.Start,
    lineHeight: Sp = Sp.Unspecified,
    letterSpacing: Sp = Sp.Unspecified,
    brush: Brush? = null,
    strikethrough: Boolean = false,
    monospace: Boolean = false,
): TextStyle =
    TextStyle(
        fontSizeSp = if (fontSize.value.isNaN()) 14f else fontSize.value,
        color = color,
        fontWeight = fontWeight,
        textAlign = textAlign,
        lineHeightSp = lineHeight.value,
        letterSpacingSp = letterSpacing.value,
        brush = brush,
        strikethrough = strikethrough,
        monospace = monospace,
    )

/**
 * Typographic font weight in the OpenType `100..900` scale.
 *
 * @param weight Numeric weight value (`400` = normal, `700` = bold).
 */
@JvmInline
public value class FontWeight(public val weight: Int) {
    /** Common standard font weights. */
    public companion object {
        /** Regular weight (`400`). */
        public val Normal: FontWeight = FontWeight(400)

        /** Medium weight (`500`). */
        public val Medium: FontWeight = FontWeight(500)

        /** Semi-bold weight (`600`). */
        public val SemiBold: FontWeight = FontWeight(600)

        /** Bold weight (`700`). */
        public val Bold: FontWeight = FontWeight(700)
    }
}

/** Horizontal text alignment within the text node's measured box. */
public enum class TextAlign(internal val value: Int) {
    /** Aligned to the reading start edge (left in LTR, right in RTL). */
    Start(TextNodeStyle.ALIGN_START),

    /** Horizontally centered. */
    Center(TextNodeStyle.ALIGN_CENTER),

    /** Aligned to the reading end edge (right in LTR, left in RTL). */
    End(TextNodeStyle.ALIGN_END),
}

/**
 * How visual overflow is handled when [Text] does not fit within its constraints or `maxLines`.
 *
 * Visual truncation never alters the string exposed to accessibility services: screen readers
 * always receive the complete text.
 */
public enum class TextOverflow(@PublishedApi internal val value: Int) {
    /** Clip overflowing text at the node's bounds without an ellipsis. */
    Clip(TextNode.OVERFLOW_CLIP),

    /** Truncate the last visible line with a trailing ellipsis (`…`). */
    Ellipsis(TextNode.OVERFLOW_ELLIPSIS),

    /** Truncate single-line text with a leading ellipsis (`…`). */
    StartEllipsis(TextNode.OVERFLOW_START_ELLIPSIS),

    /** Truncate single-line text with a middle ellipsis (`…`). */
    MiddleEllipsis(TextNode.OVERFLOW_MIDDLE_ELLIPSIS),
}

/**
 * Attaches [node] into the current scope (stamping any explicit island direction) and applies
 * [modifier].
 */
@PublishedApi
internal fun emit(scope: UiNodeScope, node: LNode, modifier: Modifier): LNode {
    attach(scope, node)
    modifier.applyTo(node, scope.env)
    return node
}

/** Stamps any island direction and inserts [node] at the scope's position before modifiers run. */
@PublishedApi
internal fun attach(scope: UiNodeScope, node: LNode): LNode {
    val dir = scope.stampDirection
    if (dir != null && !node.isAnchor) node.setExplicitRtl(dir == crow.runtime.LayoutDirection.Rtl)
    val anchor = scope.anchor
    if (anchor == null) scope.parent.append(node) else scope.parent.insertBefore(node, anchor)
    val region = scope.region
    if (region != null) {
        region.nodes.add(node)
        if (region.isHidden) node.isHidden = true
        if (region.isDormant) node.isDormant = true
        if (region.isInert) node.isInert = true
    }
    return node
}

/**
 * The color of content (text, icons) that doesn't set its own, provided by the component around it:
 * a button provides its style's content color for the current state, so its label recolors when
 * pressed or disabled. Null (the default) means none: text falls back to black.
 */
public val LocalContentColor: crow.signals.Context<crow.signals.Read<Int>?> = contextOf(null)

/**
 * Caret and selection highlight ARGB colors for [TextField] (RFC §10). Design systems provide these
 * via [LocalTextSelectionColors] (typically derived from the theme's primary or accent color).
 *
 * @param caret ARGB color of the blinking text insertion cursor.
 * @param selection ARGB color (usually semi-transparent) drawn behind selected text.
 */
public data class TextSelectionColors(val caret: Int, val selection: Int)

/**
 * The [TextSelectionColors] text fields inside use, live (a theme switch recolors a focused field's
 * caret). Null (the default) draws the caret in the text's color and the selection in it at a
 * quarter opacity, so a field is legible on any background without a theme.
 */
public val LocalTextSelectionColors: crow.signals.Context<crow.signals.Read<TextSelectionColors>?> =
    contextOf(null)

/**
 * The text style [Text] uses when given none (a component's typography, cascading like
 * [LocalContentColor]).
 */
public val LocalTextStyle: crow.signals.Context<TextStyle> = contextOf(TextStyle())

@PublishedApi
internal fun resolveTextStyle(
    base: TextStyle,
    fontSize: Sp,
    fontWeight: FontWeight?,
    textAlign: TextAlign?,
    lineHeight: Sp,
    letterSpacing: Sp,
): TextStyle {
    if (
        fontSize.value.isNaN() &&
            fontWeight == null &&
            textAlign == null &&
            lineHeight.value.isNaN() &&
            letterSpacing.value.isNaN()
    ) {
        return base
    }
    return base.copy(
        fontSizeSp = if (fontSize.value.isNaN()) base.fontSizeSp else fontSize.value,
        fontWeight = fontWeight ?: base.fontWeight,
        textAlign = textAlign ?: base.textAlign,
        lineHeightSp = if (lineHeight.value.isNaN()) base.lineHeightSp else lineHeight.value,
        letterSpacingSp =
            if (letterSpacing.value.isNaN()) base.letterSpacingSp else letterSpacing.value,
    )
}

/**
 * A text.
 *
 * [text], [style], [color], [maxLines], [minLines], [softWrap] and [overflow] are all live: a
 * dynamic argument is bound to the node and updates it in place, never remounting. Changing [text],
 * [maxLines], [minLines], [softWrap], [overflow], or a layout-affecting field of [style] (size,
 * weight, alignment, line height, letter spacing) re-measures this node only; changing only the
 * color (in [color] or [style]) is draw phase only.
 *
 * [color] overrides [style]'s color unless it is [Unspecified] (as Compose's `Text(color = ...)`).
 * Convenience typography parameters ([fontSize], [fontWeight], [textAlign], [lineHeight],
 * [letterSpacing]) override the corresponding fields of [style] when specified (read once at mount,
 * with zero allocation when omitted). [maxLines] and [minLines] are clamped to at least 1
 * (`minLines` is capped at `maxLines`). Visual truncation via [overflow] never modifies the text
 * exposed to accessibility services: screen readers always receive the full string. [modifier] is
 * read once at mount (reactive modifiers come with `@Props` factories).
 */
@Ui
@LeafVariant("TextLeaf")
public fun Text(
    @BoundTo(0) text: String,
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
) {
    val scope = currentUiScope() as UiNodeScope
    val env = scope.env
    val live = liveProp(text)
    val liveStyle = liveProp(style)
    val liveColor = liveIntProp(color)
    val liveMaxLines = liveIntProp(maxLines)
    val liveMinLines = liveIntProp(minLines)
    val liveSoftWrap = isLiveProp(softWrap)
    val liveOverflow = liveProp(overflow)
    val node: TextNode
    val initialStyle: TextStyle
    if (
        liveStyle == null &&
            liveColor == null &&
            liveMaxLines == null &&
            liveMinLines == null &&
            !liveSoftWrap &&
            liveOverflow == null
    ) {
        // Common static-props path: one untrack scope instead of seven, and no PendingReadException
        // try-catch wrappers because no live prop getter can run here.
        initialStyle =
            untrack {
                resolveTextStyle(
                    style,
                    fontSize,
                    fontWeight,
                    textAlign,
                    lineHeight,
                    letterSpacing,
                )
            }
        node =
            untrack {
                TextNode(if (live == null) text else "", env.textStyle(initialStyle)).also { n ->
                    if (color != Unspecified) n.setColor(color)
                    if (maxLines != Int.MAX_VALUE) n.setMaxLines(maxLines)
                    if (minLines != 1) n.setMinLines(minLines)
                    if (!softWrap) n.setSoftWrap(false)
                    if (overflow != TextOverflow.Clip) n.setOverflow(overflow.value)
                }
            }
    } else {
        initialStyle =
            resolveTextStyle(
                untrackOr(DefaultTextStyle) { style },
                fontSize,
                fontWeight,
                textAlign,
                lineHeight,
                letterSpacing,
            )
        // A live text starts empty and its binding's first run sets it: one evaluation, not two.
        node = TextNode(if (live == null) untrack { text } else "", env.textStyle(initialStyle))
        val initialColor = untrackOr(Unspecified) { color }
        if (initialColor != Unspecified) node.setColor(initialColor)
        val initialMaxLines = untrackOr(Int.MAX_VALUE) { maxLines }
        if (initialMaxLines != Int.MAX_VALUE) node.setMaxLines(initialMaxLines)
        val initialMinLines = untrackOr(1) { minLines }
        if (initialMinLines != 1) node.setMinLines(initialMinLines)
        if (!untrackOr(true) { softWrap }) node.setSoftWrap(false)
        val initialOverflow = untrackOr(TextOverflow.Clip) { overflow }
        if (initialOverflow != TextOverflow.Clip) node.setOverflow(initialOverflow.value)
    }
    val owner = if (initialStyle.brush != null || liveStyle != null) currentOwner() else null
    if (initialStyle.brush != null) node.setBrush(initialStyle.brush, owner)
    emit(scope, node, modifier)
    // Only a dynamic argument gets a binding (one node, no lambdas); static text costs nothing
    // after mount.
    if (live != null) bind(live, node)
    // Styles change rarely (theme switches), so a render effect is enough; the styles are cached
    // per value in the env, so its first run, with the style set above, is a no-op.
    if (liveStyle != null) {
        renderEffect({ liveStyle.get() }) { s, _ ->
            val resolved =
                resolveTextStyle(s, fontSize, fontWeight, textAlign, lineHeight, letterSpacing)
            node.setStyle(env.textStyle(resolved))
            node.setBrush(resolved.brush, owner)
        }
    }
    if (liveColor != null) bindInt(liveColor, node, TextNode.SLOT_COLOR)
    if (liveMaxLines != null) bindInt(liveMaxLines, node, TextNode.SLOT_MAX_LINES)
    if (liveMinLines != null) bindInt(liveMinLines, node, TextNode.SLOT_MIN_LINES)
    if (liveSoftWrap) renderEffect({ softWrap }) { w, _ -> node.setSoftWrap(w) }
    if (liveOverflow != null)
        renderEffect({ liveOverflow.get() }) { o, _ -> node.setOverflow(o.value) }
    bindContentColor(node)
}

/** Follows the content color around [node], if a component provides one (no cost otherwise). */
@PublishedApi
internal fun bindContentColor(node: TextNode) {
    val content = LocalContentColor.current ?: return
    bindInt(crow.signals.IntProp { content.value }, node, TextNode.SLOT_CONTENT_COLOR)
}

/**
 * [Text]'s leaf variant (see LeafVariant): builds and attaches the text node with [text] as its
 * current value and returns it; the caller binds it (from its compiled local state).
 *
 * Every prop other than [text] arrives as a plain value: the compiler picks this variant only when
 * the *text* can be bound by the caller's graph and every other prop argument is static; a dynamic
 * style, color, line count, wrap or overflow keeps the normal [Text] call with its getters.
 */
@PublishedApi
internal inline fun TextLeaf(
    scope: UiScope,
    text: String,
    style: TextStyle = LocalTextStyle.current,
    modifier: Modifier = Modifier,
    color: Int = Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    softWrap: Boolean = true,
    overflow: TextOverflow = TextOverflow.Clip,
    fontSize: Sp = Sp.Unspecified,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign? = null,
    lineHeight: Sp = Sp.Unspecified,
    letterSpacing: Sp = Sp.Unspecified,
    @FusedModifiers fused: (LNode, UiEnv) -> Unit = { _, _ -> },
): TextNode {
    val nodeScope = scope as UiNodeScope
    val resolvedStyle =
        resolveTextStyle(style, fontSize, fontWeight, textAlign, lineHeight, letterSpacing)
    val node = TextNode(text, nodeScope.env.textStyle(resolvedStyle))
    if (color != Unspecified) node.setColor(color)
    if (maxLines != Int.MAX_VALUE) node.setMaxLines(maxLines)
    if (minLines != 1) node.setMinLines(minLines)
    if (!softWrap) node.setSoftWrap(false)
    if (overflow != TextOverflow.Clip) node.setOverflow(overflow.value)
    if (resolvedStyle.brush != null) node.setBrush(resolvedStyle.brush)
    container(nodeScope, node, modifier, fused)
    bindContentColor(node)
    return node
}

/**
 * An empty layout leaf that occupies space according to [modifier] (Compose's `Spacer`), supporting
 * [Modifier.width], [Modifier.height], [Modifier.size], and [Modifier.weight].
 *
 * Compiles to a fused childless [LNode] with zero `Modifier` allocations when the chain ends in
 * built-in modifiers.
 */
@Ui
@FusedTarget("SpacerFused")
@Suppress(
    "NOTHING_TO_INLINE"
) // Must stay inline so @FusedTarget("SpacerFused") fuses built-in modifiers with zero allocation.
public inline fun Spacer(modifier: Modifier) {
    SpacerFused(modifier) { _, _ -> }
}

/** Convenience [Spacer] occupying a square of [size] by [size] (read once at mount). */
@Ui
public fun Spacer(@Once size: Dp) {
    val scope = currentUiScope() as UiNodeScope
    val px = scope.env.px(size)
    val node = LNode(LNode.BOX)
    node.width = px
    node.height = px
    attach(scope, node)
}

@Ui
@PublishedApi
internal inline fun SpacerFused(
    modifier: Modifier = Modifier,
    @FusedModifiers fused: (LNode, UiEnv) -> Unit,
) {
    val scope = currentUiScope() as UiNodeScope
    val node = LNode(LNode.BOX)
    container(scope, node, modifier, fused)
}

/**
 * Stacks children, positioning each with [contentAlignment] (RTL-aware) unless overridden by
 * [Modifier.align].
 */
@Ui
@FusedTarget("BoxFused")
public inline fun Box(
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    @OnceContent content: @Ui () -> Unit = {},
) {
    BoxFused(modifier, contentAlignment, { _, _ -> }, content)
}

/** Stacks children; [center] centers them. Prefer `Box(contentAlignment = Alignment.Center)`. */
@Deprecated(
    message = "Use Box(contentAlignment = Alignment.Center) instead",
    replaceWith =
        ReplaceWith("Box(modifier, if (center) Alignment.Center else Alignment.TopStart, content)"),
)
@Ui
@FusedTarget("BoxCenterFused")
public inline fun Box(
    modifier: Modifier = Modifier,
    center: Boolean,
    @OnceContent content: @Ui () -> Unit = {},
) {
    BoxCenterFused(modifier, center, { _, _ -> }, content)
}

/**
 * How a linear or flow container distributes its children along an axis (RFC §9).
 *
 * Horizontal arrangements ([Start], [End], [spacedBy]) mirror in RTL layouts; vertical arrangements
 * use [Top] and [Bottom]. [Center], [SpaceEvenly], [SpaceBetween], and [SpaceAround] work on both
 * axes.
 */
public class Arrangement
private constructor(
    @PublishedApi internal val kind: Int,
    @PublishedApi internal val spacing: Float,
) {
    /** Standard arrangements and spaced-by factories. */
    public companion object {
        /** Packs children toward the horizontal start edge (mirrors in RTL). */
        public val Start: Arrangement = Arrangement(LNode.ARRANGE_START, 0f)

        /** Packs children toward the top edge. */
        public val Top: Arrangement = Arrangement(LNode.ARRANGE_START, 0f)

        /** Packs children centered along the axis. */
        public val Center: Arrangement = Arrangement(LNode.ARRANGE_CENTER, 0f)

        /** Packs children toward the horizontal end edge (mirrors in RTL). */
        public val End: Arrangement = Arrangement(LNode.ARRANGE_END, 0f)

        /** Packs children toward the bottom edge. */
        public val Bottom: Arrangement = Arrangement(LNode.ARRANGE_END, 0f)

        /**
         * Distributes equal free space before the first child, between children, and after the last
         * child.
         */
        public val SpaceEvenly: Arrangement = Arrangement(LNode.ARRANGE_SPACE_EVENLY, 0f)

        /**
         * Places the first and last children at the edges and distributes equal space between
         * children.
         */
        public val SpaceBetween: Arrangement = Arrangement(LNode.ARRANGE_SPACE_BETWEEN, 0f)

        /**
         * Places equal space between children and half that space before the first and after the
         * last child.
         */
        public val SpaceAround: Arrangement = Arrangement(LNode.ARRANGE_SPACE_AROUND, 0f)

        /**
         * [space] between visible children; leftover space placed per [alignment] ([Start]/[Top],
         * [Center], or [End]/[Bottom]).
         */
        public fun spacedBy(space: Dp, alignment: Arrangement = Start): Arrangement =
            Arrangement(alignment.kind, space.value)

        /**
         * [space] between visible children horizontally, aligned by [alignment] when space remains.
         */
        public fun spacedBy(space: Dp, alignment: Alignment.Horizontal): Arrangement =
            Arrangement(alignment.arrangeKind, space.value)

        /**
         * [space] between visible children vertically, aligned by [alignment] when space remains.
         */
        public fun spacedBy(space: Dp, alignment: Alignment.Vertical): Arrangement =
            Arrangement(alignment.arrangeKind, space.value)
    }
}

/**
 * Lays children out horizontally with [horizontalArrangement] (RTL-aware) and [verticalAlignment]
 * (defaults to [Alignment.Top], matching Compose; RFC §8.3 & §9). Supports [Modifier.weight] and
 * per-child [Modifier.align].
 *
 * Arrangement, alignment, and [content] (`@OnceContent`) are read once at mount on the UI thread.
 */
@Ui
@FusedTarget("RowFused")
public inline fun Row(
    modifier: Modifier = Modifier,
    horizontalArrangement: Arrangement = Arrangement.Start,
    verticalAlignment: Alignment.Vertical = Alignment.Top,
    @OnceContent content: @Ui () -> Unit,
) {
    RowFused(modifier, horizontalArrangement, verticalAlignment, { _, _ -> }, content)
}

/**
 * Lays children out vertically with [verticalArrangement] and [horizontalAlignment] (RTL-aware; RFC
 * §8.3 & §9). Supports [Modifier.weight] (children share leftover height) and per-child
 * [Modifier.align].
 *
 * Arrangement, alignment, and [content] (`@OnceContent`) are read once at mount on the UI thread.
 */
@Ui
@FusedTarget("ColumnFused")
public inline fun Column(
    modifier: Modifier = Modifier,
    verticalArrangement: Arrangement = Arrangement.Top,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    @OnceContent content: @Ui () -> Unit,
) {
    ColumnFused(modifier, verticalArrangement, horizontalAlignment, { _, _ -> }, content)
}

/**
 * A vertically scrolling container that fills available space by default, optionally driven and
 * observed through [state] (RFC §9).
 *
 * [state] and [content] (`@OnceContent`) are attached once at mount on the UI thread.
 */
@Ui
@FusedTarget("VerticalScrollFused")
public inline fun VerticalScroll(
    modifier: Modifier = Modifier,
    state: ScrollState? = null,
    @OnceContent content: @Ui () -> Unit,
) {
    VerticalScrollFused(modifier, state, { _, _ -> }, content)
}

/**
 * A horizontally scrolling container that lays children out in a row and fills available width by
 * default, optionally driven and observed through [state] (RFC §9). Requires a bounded incoming
 * width.
 *
 * [state] and [content] (`@OnceContent`) are attached once at mount on the UI thread.
 */
@Ui
@FusedTarget("HorizontalScrollFused")
public inline fun HorizontalScroll(
    modifier: Modifier = Modifier,
    state: ScrollState? = null,
    @OnceContent content: @Ui () -> Unit,
) {
    HorizontalScrollFused(modifier, state, { _, _ -> }, content)
}

// Fused variants: what the compiler calls when the modifier argument ends in built-ins (see
// FusedTarget). `fused` writes those built-ins straight into the node; it is inlined with the
// container, so the chain allocates nothing.

@Ui
@PublishedApi
internal inline fun BoxFused(
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    @FusedModifiers fused: (LNode, UiEnv) -> Unit,
    @OnceContent content: @Ui () -> Unit = {},
) {
    val scope = currentUiScope() as UiNodeScope
    val node = LNode(LNode.BOX)
    if (contentAlignment.code != LNode.ALIGN_TOP_START)
        node.contentAlignment = contentAlignment.code
    container(scope, node, modifier, fused)
    invokeUi(content, scope.enter(node))
}

@Ui
@PublishedApi
internal inline fun BoxCenterFused(
    modifier: Modifier = Modifier,
    center: Boolean,
    @FusedModifiers fused: (LNode, UiEnv) -> Unit,
    @OnceContent content: @Ui () -> Unit = {},
) {
    val scope = currentUiScope() as UiNodeScope
    val node = LNode(LNode.BOX)
    if (center) node.contentAlignment = LNode.ALIGN_CENTER
    container(scope, node, modifier, fused)
    invokeUi(content, scope.enter(node))
}

@Ui
@PublishedApi
internal inline fun RowFused(
    modifier: Modifier = Modifier,
    horizontalArrangement: Arrangement = Arrangement.Start,
    verticalAlignment: Alignment.Vertical = Alignment.Top,
    @FusedModifiers fused: (LNode, UiEnv) -> Unit,
    @OnceContent content: @Ui () -> Unit,
) {
    val scope = currentUiScope() as UiNodeScope
    val node = LNode(LNode.ROW)
    if (horizontalArrangement.kind != LNode.ARRANGE_START || horizontalArrangement.spacing != 0f) {
        node.setArrangement(horizontalArrangement.kind, scope.env.px(horizontalArrangement.spacing))
    }
    if (verticalAlignment.code != LNode.ALIGN_TOP_START)
        node.contentAlignment = verticalAlignment.code
    container(scope, node, modifier, fused)
    invokeUi(content, scope.enter(node))
}

@Ui
@PublishedApi
internal inline fun ColumnFused(
    modifier: Modifier = Modifier,
    verticalArrangement: Arrangement = Arrangement.Top,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    @FusedModifiers fused: (LNode, UiEnv) -> Unit,
    @OnceContent content: @Ui () -> Unit,
) {
    val scope = currentUiScope() as UiNodeScope
    val node = LNode(LNode.COLUMN)
    if (verticalArrangement.kind != LNode.ARRANGE_START || verticalArrangement.spacing != 0f) {
        node.setArrangement(verticalArrangement.kind, scope.env.px(verticalArrangement.spacing))
    }
    if (horizontalAlignment.code != LNode.ALIGN_TOP_START)
        node.contentAlignment = horizontalAlignment.code
    container(scope, node, modifier, fused)
    invokeUi(content, scope.enter(node))
}

@Ui
@PublishedApi
internal inline fun VerticalScrollFused(
    modifier: Modifier = Modifier,
    state: ScrollState? = null,
    @FusedModifiers fused: (LNode, UiEnv) -> Unit,
    @OnceContent content: @Ui () -> Unit,
) {
    val scope = currentUiScope() as UiNodeScope
    val node = LNode(LNode.SCROLL)
    node.width = LNode.FILL
    node.height = LNode.FILL
    container(scope, node, modifier, fused)
    state?.attach(node)
    invokeUi(content, scope.enter(node))
}

@Ui
@PublishedApi
internal inline fun HorizontalScrollFused(
    modifier: Modifier = Modifier,
    state: ScrollState? = null,
    @FusedModifiers fused: (LNode, UiEnv) -> Unit,
    @OnceContent content: @Ui () -> Unit,
) {
    val scope = currentUiScope() as UiNodeScope
    val node = LNode(LNode.HSCROLL)
    node.width = LNode.FILL
    container(scope, node, modifier, fused)
    state?.attach(node)
    invokeUi(content, scope.enter(node))
}

/**
 * Attaches [node] first (so its effective direction is resolvable), then applies [modifier] and
 * fused built-ins.
 */
@PublishedApi
internal inline fun container(
    scope: UiNodeScope,
    node: LNode,
    modifier: Modifier,
    fused: (LNode, UiEnv) -> Unit,
) {
    attach(scope, node)
    modifier.applyTo(node, scope.env)
    fused(node, scope.env)
}

/** Internal context carrying an explicit [WithLayoutDirection] override (`null` = inherit host). */
internal val LocalExplicitLayoutDirection: crow.signals.Context<crow.runtime.LayoutDirection?> =
    contextOf(null)

internal object LtrDirectionRead : crow.signals.Read<crow.runtime.LayoutDirection> {
    override val value: crow.runtime.LayoutDirection
        get() = crow.runtime.LayoutDirection.Ltr

    override fun peek(): crow.runtime.LayoutDirection = crow.runtime.LayoutDirection.Ltr
}

internal object RtlDirectionRead : crow.signals.Read<crow.runtime.LayoutDirection> {
    override val value: crow.runtime.LayoutDirection
        get() = crow.runtime.LayoutDirection.Rtl

    override fun peek(): crow.runtime.LayoutDirection = crow.runtime.LayoutDirection.Rtl
}

/**
 * Overrides the effective [crow.runtime.LayoutDirection] for all UI mounted inside [content]
 * without adding a wrapper layout node (so `Row`/`Column` children are unaffected).
 *
 * Top-level nodes emitted by [content] (and any overlays opened from inside it) are stamped with
 * [direction]; their descendants inherit it at zero extra cost. Nested [WithLayoutDirection]
 * islands override enclosing ones. Inside the island, [layoutDirection] returns a constant read of
 * [direction].
 */
@Ui
public fun WithLayoutDirection(
    @Once direction: crow.runtime.LayoutDirection,
    @Once content: @Ui () -> Unit,
) {
    val scope = currentUiScope() as UiNodeScope
    LocalExplicitLayoutDirection(direction) {
        invokeUi(
            content,
            UiNodeScope(
                scope.parent,
                scope.env,
                scope.anchor,
                scope.region,
                scope.depth,
                direction,
            ),
        )
    }
}

/**
 * The effective [crow.runtime.LayoutDirection] at this call site as a reactive [crow.signals.Read].
 *
 * Inside a [WithLayoutDirection] island this returns a zero-allocation constant read; outside an
 * island it returns the host's live layout-direction signal (the same signal the root node reads),
 * so capturing `val dir = layoutDirection()` at mount and reading `dir.value` inside
 * `Modifier.offset { }`, `Modifier.graphicsLayer { }`, drag handlers, or style blocks updates in
 * place when the host flips direction live.
 */
@Ui
public fun layoutDirection(): crow.signals.Read<crow.runtime.LayoutDirection> {
    val explicit = LocalExplicitLayoutDirection.current
    return when {
        explicit == crow.runtime.LayoutDirection.Ltr -> LtrDirectionRead
        explicit == crow.runtime.LayoutDirection.Rtl -> RtlDirectionRead
        else -> (currentUiScope() as UiNodeScope).env.hostLayoutDirection
    }
}

/**
 * Pixels per dp as the renderer lays out with (the host's display, or the density a headless test
 * sets): what UI code converts with when it computes positions in px, such as `Modifier.offset`.
 */
@Ui public fun displayDensity(): Float = (currentUiScope() as UiNodeScope).env.density

/**
 * Whether the system is in dark mode, as a signal: read `.value` in a binding or effect to follow
 * the setting live (`renderEffect({ dark.value }) { d, _ -> scheme.applyFrom(if (d) darkScheme else
 * lightScheme) }`). It changes live when the activity handles `uiMode` configuration changes
 * itself; otherwise the activity is recreated and it starts with the new value.
 */
@Ui
public fun systemDarkTheme(): crow.signals.Read<Boolean> =
    (currentUiScope() as UiNodeScope).env.systemDark

/**
 * The host window's width and height in dp, as fine-grained signals ([WindowSize.width] and
 * [WindowSize.height]). Call once at mount time (`val size = windowSize()`) and read `size.width`
 * or `size.height` in tracked scopes to react live to rotation, split-screen, foldable posture, and
 * window resizes without remounting.
 */
@Ui public fun windowSize(): WindowSize = (currentUiScope() as UiNodeScope).env.windowSize

/**
 * Returns a zero-allocation reader for the host view's most recent user touch timestamp in
 * monotonic uptime milliseconds (`0L` before any touch or outside a host), used to gate non-urgent
 * automatic tips during active gestures.
 */
@Ui
public fun userInteractionClock(): () -> Long {
    val host = (currentUiScope() as UiNodeScope).env.host
    return { host?.hostLastInteractionUptimeMillis ?: 0L }
}

/** A filled circle of [size] (read once) whose [color] can change after mount (draw phase only). */
@Ui
public fun Circle(color: Int, @Once size: Dp) {
    val scope = currentUiScope() as UiNodeScope
    val px = scope.env.px(size)
    val initial = untrackOr(0) { color }
    val node =
        LNode(LNode.BOX).apply {
            width = px
            height = px
            background = initial
            backgroundShape = LNode.SHAPE_CIRCLE
        }
    emit(scope, node, Modifier)
    liveIntProp(color)?.let { bindInt(it, node, LNode.SLOT_BACKGROUND) }
}
