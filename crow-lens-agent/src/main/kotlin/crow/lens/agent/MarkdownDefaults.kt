package crow.lens.agent

import crow.lens.Lens
import crow.lens.LensRadius
import crow.runtime.Once
import crow.runtime.Ui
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
    public val text: Int,
    public val mutedText: Int,
    public val link: Int,
    public val inlineCodeBackground: Int,
    public val inlineCodeText: Int,
    public val codeBlockBackground: Int,
    public val codeBlockHeaderBackground: Int,
    public val codeBlockBorder: Int,
    public val blockquoteRail: Int,
    public val divider: Int,
)

/**
 * Typography scale for headings, body text, and code inside Lens agent markdown blocks (`RAVEN.md`
 * §6.1, slice R4).
 */
public data class LensAgentMarkdownTypography(
    public val body: TextStyle,
    public val heading1: TextStyle,
    public val heading2: TextStyle,
    public val heading3: TextStyle,
    public val code: TextStyle,
    public val caption: TextStyle,
)

/**
 * Structural spacing and corner geometry shared between R3 agent messages and R4 `crow-markdown`
 * renderers.
 */
public data class LensAgentMarkdownSpacing(
    public val blockGap: Dp = 10.dp,
    public val listItemGap: Dp = 4.dp,
    public val listIndent: Dp = 18.dp,
    public val codeBlockCornerRadius: Dp = LensRadius.md,
    public val blockquoteRailWidth: Dp = 3.dp,
)

/**
 * Combined styling snapshot passed to R4 markdown renderers or custom message-body slots.
 */
public data class LensAgentMarkdownStyle(
    public val colors: LensAgentMarkdownColors,
    public val typography: LensAgentMarkdownTypography,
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
 * Clean body slot hook for assistant responses: renders [text] through [renderer] when supplied
 * (for example R4's `crow-markdown` renderer styled with [LensAgentMarkdownDefaults.style]), or
 * falls back to styled [Text] using [Lens.typography.body] and [Lens.colors.foreground].
 */
@Ui
public fun AgentMessageText(
    text: String,
    @Once modifier: Modifier = Modifier,
    isStreaming: Boolean = false,
    @Once renderer: (@Ui (text: String, isStreaming: Boolean) -> Unit)? = null,
) {
    if (renderer != null) {
        renderer(text, isStreaming)
    } else {
        Text(
            text = text,
            style = Lens.typography.body,
            color = Lens.colors.foreground,
            modifier = modifier,
        )
    }
}
