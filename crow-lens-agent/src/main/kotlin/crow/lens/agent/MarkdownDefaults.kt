package crow.lens.agent

import crow.lens.Lens
import crow.lens.LensRadius
import crow.runtime.Once
import crow.runtime.Ui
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
 * Default Lens styling tokens and body slot hook prepared for Raven R4 (`crow-markdown`)
 * integration without coupling R3 to a markdown parser.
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
            code = t.footnote,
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
}

/**
 * Clean body slot hook for assistant responses: renders [text] through [renderer] inside a [Box]
 * carrying [modifier] when supplied (for example R4's `crow-markdown` renderer styled with
 * [LensAgentMarkdownDefaults.style]), or falls back to styled [Text] using [Lens.typography.body]
 * and [Lens.colors.foreground].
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
