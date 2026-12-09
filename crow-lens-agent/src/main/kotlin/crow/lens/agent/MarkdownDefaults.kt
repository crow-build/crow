package crow.lens.agent

import crow.lens.Lens
import crow.lens.LensRadius
import crow.markdown.MarkdownBlock
import crow.markdown.MarkdownCallbacks
import crow.markdown.MarkdownComponents
import crow.markdown.MarkdownParserOptions
import crow.markdown.MarkdownStyle
import crow.markdown.StreamingMarkdown
import crow.markdown.StreamingMarkdownState
import crow.markdown.SyntaxColors
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.renderEffect
import crow.signals.untrack
import crow.ui.Box
import crow.ui.Dp
import crow.ui.FontWeight
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.dp

/**
 * Color tokens for rendering streaming agent markdown (`RAVEN.md` §6.1, slice R4) in the Lens
 * aesthetic.
 *
 * Resolved dynamically from [Lens.colors] via [LensAgentMarkdownDefaults.colors] so dark-mode and
 * accent switches recolor markdown blocks live without remounting.
 */
public data class LensAgentMarkdownColors(
    /** Primary body and heading text color. */
    public val text: Int,
    /** Secondary text color for blockquotes, footnotes, and code headers. */
    public val mutedText: Int,
    /** Accent color for clickable inline links. */
    public val link: Int,
    /** Subtle surface fill behind inline code spans. */
    public val inlineCodeBackground: Int,
    /** Foreground ink for inline code spans. */
    public val inlineCodeText: Int,
    /** Surface background for fenced code blocks. */
    public val codeBlockBackground: Int,
    /** Header bar background inside fenced code blocks (language label + copy button). */
    public val codeBlockHeaderBackground: Int,
    /** Hairline outline border around fenced code blocks and tables. */
    public val codeBlockBorder: Int,
    /** Leading vertical bar color for blockquotes. */
    public val blockquoteRail: Int,
    /** Hairline color for thematic horizontal rules (`---`). */
    public val divider: Int,
)

/**
 * Typography scale for headings, body text, and code inside Lens agent markdown blocks (`RAVEN.md`
 * §6.1, slice R4).
 */
public data class LensAgentMarkdownTypography(
    /** Default paragraph text style. */
    public val body: TextStyle,
    /** Top-level (`#`) heading style. */
    public val heading1: TextStyle,
    /** Second-level (`##`) heading style. */
    public val heading2: TextStyle,
    /** Third-level (`###`) heading style. */
    public val heading3: TextStyle,
    /** Style applied to inline code spans and fenced code block contents. */
    public val code: TextStyle,
    /** Compact label style for code block language headers and footnotes. */
    public val caption: TextStyle,
)

/**
 * Structural spacing and corner geometry shared between R3 agent messages and R4 `crow-markdown`
 * renderers.
 */
public data class LensAgentMarkdownSpacing(
    /** Vertical gap between adjacent top-level markdown blocks. */
    public val blockGap: Dp = 10.dp,
    /** Vertical gap between items inside ordered or unordered lists. */
    public val listItemGap: Dp = 4.dp,
    /** Leading indentation per nested list level. */
    public val listIndent: Dp = 18.dp,
    /** Corner radius for fenced code block containers. */
    public val codeBlockCornerRadius: Dp = LensRadius.md,
    /** Thickness of the leading vertical rail beside blockquotes. */
    public val blockquoteRailWidth: Dp = 3.dp,
)

/**
 * Combined styling snapshot passed to R4 markdown renderers or custom message-body slots.
 */
public data class LensAgentMarkdownStyle(
    /** Live theme-derived color palette. */
    public val colors: LensAgentMarkdownColors,
    /** Type scale for headings, paragraphs, and code. */
    public val typography: LensAgentMarkdownTypography,
    /** Block spacing, list indentation, and container radii. */
    public val spacing: LensAgentMarkdownSpacing = LensAgentMarkdownSpacing(),
)

/**
 * Default Lens styling tokens and `crow-markdown` [MarkdownStyle] adapter for streaming agent
 * responses (`RAVEN.md` §6.1, slice R4).
 */
public object LensAgentMarkdownDefaults {
    /** Live color tokens derived from the active [Lens.colors]. Tracked when read in a reactive scope. */
    public fun colors(): LensAgentMarkdownColors {
        val c = Lens.colors
        return LensAgentMarkdownColors(
            text = c.foreground,
            mutedText = c.mutedForeground,
            link = c.accent,
            inlineCodeBackground = c.tertiaryFill,
            inlineCodeText = c.foreground,
            codeBlockBackground = c.secondaryBackground,
            codeBlockHeaderBackground = c.tertiaryFill,
            codeBlockBorder = c.border,
            blockquoteRail = c.separator,
            divider = c.border,
        )
    }

    /** Typography scale derived from [Lens.typography]. */
    public fun typography(): LensAgentMarkdownTypography {
        val t = Lens.typography
        return LensAgentMarkdownTypography(
            body = t.body,
            heading1 = t.title2.copy(fontWeight = FontWeight.Bold),
            heading2 = t.title3.copy(fontWeight = FontWeight.SemiBold),
            heading3 = t.headline.copy(fontWeight = FontWeight.SemiBold),
            code = t.footnote.copy(monospace = true),
            caption = t.caption1,
        )
    }

    /** Default structural spacing and corner geometry for Lens markdown blocks. */
    public val spacing: LensAgentMarkdownSpacing = LensAgentMarkdownSpacing()

    /** Resolves a complete [LensAgentMarkdownStyle] from the active [Lens] theme. */
    public fun style(): LensAgentMarkdownStyle =
        LensAgentMarkdownStyle(
            colors = colors(),
            typography = typography(),
            spacing = spacing,
        )

    /**
     * Builds a `crow-markdown` [MarkdownStyle] synchronized with the active [Lens] theme tokens
     * (dark/light surface fills, accent link color, typography scale, corner radius, and syntax
     * highlighting palette).
     */
    public fun markdownStyle(): MarkdownStyle {
        val c = Lens.colors
        val mc = colors()
        val mt = typography()
        val sp = spacing
        val base = if (c.dark) MarkdownStyle.Dark else MarkdownStyle.Default
        return base.copy(
            bodyStyle = mt.body,
            headingStyles =
                listOf(
                    mt.heading1,
                    mt.heading2,
                    mt.heading3,
                    mt.heading3,
                    mt.body.copy(fontWeight = FontWeight.SemiBold),
                    mt.caption.copy(fontWeight = FontWeight.SemiBold),
                ),
            codeStyle = mt.code,
            quoteStyle = mt.body,
            captionStyle = mt.caption,
            textColor = mc.text,
            mutedTextColor = mc.mutedText,
            linkColor = mc.link,
            inlineCodeBackground = mc.inlineCodeBackground,
            inlineCodeColor = mc.inlineCodeText,
            codeBackground = mc.codeBlockBackground,
            codeHeaderBackground = mc.codeBlockHeaderBackground,
            codeBorderColor = mc.codeBlockBorder,
            quoteBarColor = mc.blockquoteRail,
            dividerColor = mc.divider,
            tableHeaderBackground = mc.codeBlockHeaderBackground,
            tableBorderColor = mc.codeBlockBorder,
            citationTextColor = mc.link,
            detailsBackground = mc.codeBlockBackground,
            detailsBorderColor = mc.codeBlockBorder,
            mathBackground = mc.codeBlockBackground,
            mermaidBackground = mc.codeBlockBackground,
            mermaidNodeBorder = mc.link,
            mermaidEdgeColor = mc.mutedText,
            mermaidTextColor = mc.text,
            syntaxColors = if (c.dark) SyntaxColors.Dark else SyntaxColors.Light,
            blockSpacing = sp.blockGap,
            listIndent = sp.listIndent,
            quoteBarWidth = sp.blockquoteRailWidth,
            cornerRadius = sp.codeBlockCornerRadius,
        )
    }
}

/**
 * Lens-styled streaming Markdown renderer wired on top of `crow-markdown`'s [StreamingMarkdown]
 * (`RAVEN.md` §6.1, slice R4).
 *
 * Feeds live [text] updates incrementally into an internal [StreamingMarkdownState] so committed
 * blocks are never recreated during token streaming, and automatically follows [Lens] light/dark
 * theme switches when no explicit [style] override is provided. With [genUi], `crow-ui` code fences
 * render as live Lens cards ([LensGenUiFence]).
 */
@Ui
public fun AgentMarkdown(
    text: String,
    isStreaming: Boolean = false,
    @Once modifier: Modifier = Modifier,
    @Once style: MarkdownStyle? = null,
    @Once components: MarkdownComponents = MarkdownComponents.Default,
    @Once options: MarkdownParserOptions = MarkdownParserOptions.Default,
    @Once callbacks: MarkdownCallbacks = MarkdownCallbacks.Empty,
    @Once selectable: Boolean = true,
    @Once genUi: LensGenUiCards? = null,
) {
    val codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)? =
        if (genUi != null) {
            { block -> LensGenUiFence(block, genUi) }
        } else {
            null
        }
    val state =
        StreamingMarkdownState(
            initial = untrack { text },
            options = options,
            finished = !untrack { isStreaming },
        )
    renderEffect({ text to isStreaming }) { (nextText, streaming), prev ->
        if (prev != null) {
            if (nextText != prev.first) {
                state.setText(nextText)
            }
            if (!streaming && (prev.second || nextText != prev.first)) {
                state.finish()
            }
        }
    }
    if (style != null) {
        StreamingMarkdown(
            state = state,
            modifier = modifier,
            style = style,
            components = components,
            callbacks = callbacks,
            selectable = selectable,
            codeBlockContent = codeBlockContent,
        )
    } else if (Lens.colors.dark) {
        StreamingMarkdown(
            state = state,
            modifier = modifier,
            style = untrack { LensAgentMarkdownDefaults.markdownStyle() },
            components = components,
            callbacks = callbacks,
            selectable = selectable,
            codeBlockContent = codeBlockContent,
        )
    } else {
        StreamingMarkdown(
            state = state,
            modifier = modifier,
            style = untrack { LensAgentMarkdownDefaults.markdownStyle() },
            components = components,
            callbacks = callbacks,
            selectable = selectable,
            codeBlockContent = codeBlockContent,
        )
    }
}

/**
 * Clean body slot hook for assistant responses: renders [text] through [renderer] inside a [Box]
 * carrying [modifier] when supplied (for example R4's `crow-markdown` renderer styled with
 * [LensAgentMarkdownDefaults.style]), or falls back to styled [Text] using `Lens.typography.body`
 * and `Lens.colors.foreground`.
 */
@Ui
public fun AgentMessageText(
    text: String,
    @Once modifier: Modifier = Modifier,
    isStreaming: Boolean = false,
    @Once renderer: (@Ui (text: String, isStreaming: Boolean) -> Unit)? = null,
) {
    if (renderer != null) {
        Box(modifier) { renderer(text, isStreaming) }
    } else {
        Text(
            text = text,
            style = Lens.typography.body,
            color = Lens.colors.foreground,
            modifier = modifier,
        )
    }
}
