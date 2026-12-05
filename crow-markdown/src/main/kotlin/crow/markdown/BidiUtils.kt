package crow.markdown

import crow.runtime.LayoutDirection

internal const val LRI: Char = '\u2066'
internal const val PDI: Char = '\u2069'

/**
 * Detects the strong paragraph direction of [text] per Unicode UAX #9 (first strong directional
 * character rule) for Persian, Arabic, Hebrew, and Latin scripts.
 *
 * Returns [LayoutDirection.Rtl] if the first strong character is RTL/Arabic, [LayoutDirection.Ltr]
 * if it is LTR, or `null` when [text] contains no strong directional characters (caller inherits
 * ambient [crow.ui.layoutDirection]).
 */
public fun detectTextDirection(text: String): LayoutDirection? {
    var i = 0
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        i += Character.charCount(cp)
        when (Character.getDirectionality(cp)) {
            Character.DIRECTIONALITY_RIGHT_TO_LEFT,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return LayoutDirection.Rtl
            Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return LayoutDirection.Ltr
        }
    }
    return null
}

/**
 * Wraps [text] in Unicode Left-to-Right Isolate (`U+2066` ... `U+2069`) so LTR inline code spans,
 * URLs, and math expressions keep their exact punctuation and operator ordering inside RTL prose.
 */
public fun isolateLtr(text: String): String =
    if (text.isEmpty()) text else "$LRI$text$PDI"

/** Detects the primary writing direction of a list of [MarkdownInline] nodes. */
internal fun detectInlinesDirection(inlines: List<MarkdownInline>): LayoutDirection? {
    for (node in inlines) {
        val dir =
            when (node) {
                is MarkdownInline.Text -> detectTextDirection(node.literal)
                is MarkdownInline.Emphasis -> detectInlinesDirection(node.children)
                is MarkdownInline.Strong -> detectInlinesDirection(node.children)
                is MarkdownInline.Strikethrough -> detectInlinesDirection(node.children)
                is MarkdownInline.Link -> detectInlinesDirection(node.children)
                is MarkdownInline.Image -> detectTextDirection(node.alt)
                // Code spans, inline math, and citations don't dictate paragraph direction unless
                // they are the only content; skip so RTL prose starting with a code span or
                // followed by Persian/Arabic/Hebrew resolves naturally.
                is MarkdownInline.CodeSpan,
                is MarkdownInline.InlineMath,
                is MarkdownInline.Citation,
                MarkdownInline.SoftBreak,
                MarkdownInline.HardBreak -> null
            }
        if (dir != null) return dir
    }
    return null
}

/** Detects the primary writing direction of a [MarkdownBlock], returning `null` to inherit ambient. */
internal fun MarkdownBlock.detectDirection(): LayoutDirection? =
    when (this) {
        is MarkdownBlock.Paragraph -> detectInlinesDirection(inlines)
        is MarkdownBlock.Heading -> detectInlinesDirection(inlines)
        is MarkdownBlock.BlockQuote -> children.firstNotNullOfOrNull { it.detectDirection() }
        is MarkdownBlock.BulletList ->
            items.firstNotNullOfOrNull { item ->
                item.children.firstNotNullOfOrNull { it.detectDirection() }
            }
        is MarkdownBlock.OrderedList ->
            items.firstNotNullOfOrNull { item ->
                item.children.firstNotNullOfOrNull { it.detectDirection() }
            }
        is MarkdownBlock.DetailsBlock ->
            detectInlinesDirection(summary) ?: children.firstNotNullOfOrNull { it.detectDirection() }
        is MarkdownBlock.FootnoteDefinitionBlock ->
            children.firstNotNullOfOrNull { it.detectDirection() }
        is MarkdownBlock.Table ->
            headers.firstNotNullOfOrNull { detectInlinesDirection(it.inlines) }
                ?: rows.firstNotNullOfOrNull { row ->
                    row.firstNotNullOfOrNull { detectInlinesDirection(it.inlines) }
                }
        // Code, math, and Mermaid diagrams are always LTR regardless of surrounding prose.
        is MarkdownBlock.CodeBlock,
        is MarkdownBlock.MathBlock,
        is MarkdownBlock.MermaidBlock -> LayoutDirection.Ltr
        MarkdownBlock.ThematicBreak -> null
    }
