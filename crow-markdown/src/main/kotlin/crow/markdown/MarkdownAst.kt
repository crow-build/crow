package crow.markdown

/**
 * Configures which Markdown syntax extensions are enabled during parsing.
 *
 * Use [Default] for full agent/chat Markdown (CommonMark + GFM + math + Mermaid + `<details>` +
 * citations) or [CommonMark] for strict CommonMark conformance without extensions.
 */
public data class MarkdownParserOptions(
    /** Enables GFM tables, task lists, strikethrough, bare autolinks, and footnotes. */
    public val enableGfm: Boolean = true,
    /** Enables inline (`$...$`) and block (`$$...$$`) LaTeX math parsing. */
    public val enableMath: Boolean = true,
    /** Enables native Mermaid diagram parsing for ```` ```mermaid ```` fenced blocks. */
    public val enableMermaid: Boolean = true,
    /** Enables collapsible `<details><summary>...</summary>...</details>` sections. */
    public val enableDetails: Boolean = true,
    /** Enables citation badges (`[1]`, `[^cite]`) when not shadowed by a link reference. */
    public val enableCitations: Boolean = true,
) {
    public companion object {
        /** Full Raven / agent-era Markdown feature set (all extensions enabled). */
        public val Default: MarkdownParserOptions = MarkdownParserOptions()

        /** Strict CommonMark mode with GFM, math, Mermaid, details, and citations disabled. */
        public val CommonMark: MarkdownParserOptions =
            MarkdownParserOptions(
                enableGfm = false,
                enableMath = false,
                enableMermaid = false,
                enableDetails = false,
                enableCitations = false,
            )
    }
}

/**
 * Resolved link reference definition (`[label]: destination "title"`).
 *
 * Stored on [MarkdownDocument.linkReferences] keyed by CommonMark-normalized lowercase label.
 */
public data class LinkReferenceDefinition(
    /** Normalized lookup label (trimmed, lowercased, collapsed whitespace). */
    public val label: String,
    /** Target URL or URI. */
    public val destination: String,
    /** Optional link title. */
    public val title: String? = null,
)

/**
 * Resolved GFM footnote definition (`[^label]: ...`).
 *
 * Stored on [MarkdownDocument.footnotes] and also emitted as [MarkdownBlock.FootnoteDefinitionBlock].
 */
public data class FootnoteDefinition(
    /** Footnote identifier without the leading `^`. */
    public val label: String,
    /** One-based display index assigned in order of definition. */
    public val index: Int,
    /** Parsed nested blocks forming the footnote body. */
    public val children: List<MarkdownBlock>,
)

/**
 * Associates a top-level [MarkdownBlock] with a stable identity [id] across streaming updates.
 *
 * Committed entries keep both their [id] and their immutable [block] reference unchanged as new
 * tokens append to the tail, allowing Crow's keyed `For` and `LazyColumn` to skip recreating or
 * re-measuring finished blocks.
 */
public data class MarkdownBlockEntry(
    /** Stable monotonically increasing block identity within a [StreamingMarkdownState]. */
    public val id: Long,
    /** Immutable block AST node. */
    public val block: MarkdownBlock,
)

/**
 * Complete parsed Markdown document with top-level [blocks] and resolved reference tables.
 *
 * Provides [toPlainText] and [toMarkdown] helpers for clipboard copy, sharing, and TalkBack.
 */
public data class MarkdownDocument(
    /** Top-level blocks in document order. */
    public val blocks: List<MarkdownBlock>,
    /** Normalized link reference definitions collected across the document. */
    public val linkReferences: Map<String, LinkReferenceDefinition> = emptyMap(),
    /** Footnote definitions keyed by label. */
    public val footnotes: Map<String, FootnoteDefinition> = emptyMap(),
) {
    /**
     * Renders this document as clean plain text with Markdown punctuation stripped (ideal for
     * "Copy as plain text", search indexing, or accessibility summaries).
     */
    public fun toPlainText(): String =
        buildString {
            blocks.forEachIndexed { index, block ->
                if (index > 0) append("\n\n")
                appendBlockPlainText(block, this)
            }
        }

    /**
     * Serializes this document back into canonical Markdown syntax (ideal for "Copy as Markdown").
     */
    public fun toMarkdown(): String =
        buildString {
            blocks.forEachIndexed { index, block ->
                if (index > 0) append("\n\n")
                appendBlockMarkdown(block, this, indent = "")
            }
        }

    public companion object {
        /** Empty document singleton. */
        public val Empty: MarkdownDocument = MarkdownDocument(emptyList())
    }
}

/** Column alignment parsed from a GFM table delimiter row (`:---`, `:---:`, `---:`, `---`). */
public enum class TableAlignment {
    /** Unspecified alignment (inherits start alignment for the cell's text direction). */
    None,
    /** Left/start-aligned column (`:---`). */
    Left,
    /** Center-aligned column (`:---:`). */
    Center,
    /** Right/end-aligned column (`---:`). */
    Right,
}

/** Single cell inside a [MarkdownBlock.Table]. */
public data class TableCell(
    /** Inline AST nodes inside the cell. */
    public val inlines: List<MarkdownInline>,
)

/** Single item inside a [MarkdownBlock.BulletList] or [MarkdownBlock.OrderedList]. */
public data class ListItem(
    /** Nested blocks forming this list item's body. */
    public val children: List<MarkdownBlock>,
    /** GFM task-list state: `true` for `[x]`, `false` for `[ ]`, or `null` for a regular item. */
    public val checked: Boolean? = null,
)

/**
 * Immutable block-level Markdown AST node.
 *
 * Every subclass is a pure value type so committed blocks compare cleanly and never mutate once
 * closed during streaming.
 */
public sealed interface MarkdownBlock {
    /** Standard paragraph of inline nodes. */
    public data class Paragraph(
        public val inlines: List<MarkdownInline>,
    ) : MarkdownBlock

    /** ATX (`#`..`######`) or Setext (`===`/`---`) heading with [level] in `1..6`. */
    public data class Heading(
        public val level: Int,
        public val inlines: List<MarkdownInline>,
    ) : MarkdownBlock {
        init {
            require(level in 1..6) { "Heading level must be in 1..6, got $level" }
        }
    }

    /** Thematic break (`---`, `***`, `___`). */
    public data object ThematicBreak : MarkdownBlock

    /** Blockquote (`> ...`) containing nested blocks. */
    public data class BlockQuote(
        public val children: List<MarkdownBlock>,
    ) : MarkdownBlock

    /** Unordered list (`-`, `*`, `+`) with tight/loose flag and optional task-list items. */
    public data class BulletList(
        public val tight: Boolean,
        public val marker: Char = '-',
        public val items: List<ListItem>,
    ) : MarkdownBlock

    /** Ordered list (`1.`, `1)`) preserving [startNumber], [delimiter], and tight/loose state. */
    public data class OrderedList(
        public val startNumber: Int,
        public val delimiter: Char = '.',
        public val tight: Boolean,
        public val items: List<ListItem>,
    ) : MarkdownBlock

    /**
     * Fenced (```` ``` ```` / `~~~`) or indented code block.
     *
     * [isClosed] is `false` while a fenced block is still receiving streamed lines.
     */
    public data class CodeBlock(
        public val code: String,
        public val language: String? = null,
        public val info: String? = null,
        public val isFenced: Boolean = true,
        public val isClosed: Boolean = true,
    ) : MarkdownBlock

    /** GitHub Flavored Markdown table with header row, per-column alignments, and body rows. */
    public data class Table(
        public val headers: List<TableCell>,
        public val alignments: List<TableAlignment>,
        public val rows: List<List<TableCell>>,
    ) : MarkdownBlock

    /**
     * Collapsible HTML `<details>` section with optional `<summary>` header and nested body blocks.
     *
     * [isClosed] is `false` while the closing `</details>` tag has not yet streamed in.
     */
    public data class DetailsBlock(
        public val summary: List<MarkdownInline>,
        public val children: List<MarkdownBlock>,
        public val openByDefault: Boolean = false,
        public val isClosed: Boolean = true,
    ) : MarkdownBlock

    /** Display-mode LaTeX math block (`$$...$$`) paired with its parsed [MathExpression] AST. */
    public data class MathBlock(
        public val latex: String,
        public val ast: MathExpression,
        public val isClosed: Boolean = true,
    ) : MarkdownBlock

    /**
     * Native Mermaid diagram block (```` ```mermaid ````).
     *
     * [diagram] is `null` if the source is incomplete or cannot be parsed into a supported diagram
     * type, in which case the renderer gracefully falls back to a source view.
     */
    public data class MermaidBlock(
        public val source: String,
        public val diagram: MermaidDiagram?,
        public val isClosed: Boolean = true,
    ) : MarkdownBlock

    /** GFM footnote definition block (`[^label]: ...`). */
    public data class FootnoteDefinitionBlock(
        public val label: String,
        public val index: Int,
        public val children: List<MarkdownBlock>,
    ) : MarkdownBlock
}

/** Immutable inline-level Markdown AST node. */
public sealed interface MarkdownInline {
    /** Plain literal text run. */
    public data class Text(public val literal: String) : MarkdownInline

    /** Emphasized (italic) inline run (`*...*`, `_..._`). */
    public data class Emphasis(public val children: List<MarkdownInline>) : MarkdownInline

    /** Strong (bold) inline run (`**...**`, `__...__`). */
    public data class Strong(public val children: List<MarkdownInline>) : MarkdownInline

    /** GFM strikethrough inline run (`~~...~~`). */
    public data class Strikethrough(public val children: List<MarkdownInline>) : MarkdownInline

    /** Inline monospace code span (`` `...` ``). */
    public data class CodeSpan(public val code: String) : MarkdownInline

    /** Inline, reference, or autolink (`[label](destination "title")`). */
    public data class Link(
        public val destination: String,
        public val title: String? = null,
        public val children: List<MarkdownInline>,
    ) : MarkdownInline

    /** Inline or reference image (`![alt](url "title")`). */
    public data class Image(
        public val url: String,
        public val alt: String,
        public val title: String? = null,
    ) : MarkdownInline

    /** Soft line break (`\n` inside a paragraph). */
    public data object SoftBreak : MarkdownInline

    /** Hard line break (`  \n` or `\\\n`). */
    public data object HardBreak : MarkdownInline

    /** Inline LaTeX math expression (`$...$`) with parsed [MathExpression] AST. */
    public data class InlineMath(
        public val latex: String,
        public val ast: MathExpression,
    ) : MarkdownInline

    /**
     * Structured citation or footnote reference badge (`[1]`, `[^cite]`).
     *
     * Tapping a citation routes to [MarkdownCallbacks.onCitationClick].
     */
    public data class Citation(
        public val key: String,
        public val displayLabel: String = key,
        public val isFootnote: Boolean = false,
    ) : MarkdownInline
}

/** Extracts plain text from a list of [MarkdownInline] nodes. */
public fun List<MarkdownInline>.toPlainText(): String =
    buildString { appendInlinesPlainText(this@toPlainText, this) }

internal fun appendInlinesPlainText(inlines: List<MarkdownInline>, out: StringBuilder) {
    for (node in inlines) {
        when (node) {
            is MarkdownInline.Text -> out.append(node.literal)
            is MarkdownInline.Emphasis -> appendInlinesPlainText(node.children, out)
            is MarkdownInline.Strong -> appendInlinesPlainText(node.children, out)
            is MarkdownInline.Strikethrough -> appendInlinesPlainText(node.children, out)
            is MarkdownInline.CodeSpan -> out.append(node.code)
            is MarkdownInline.Link -> appendInlinesPlainText(node.children, out)
            is MarkdownInline.Image -> out.append(node.alt)
            MarkdownInline.SoftBreak -> out.append(' ')
            MarkdownInline.HardBreak -> out.append('\n')
            is MarkdownInline.InlineMath -> out.append(node.ast.toPlainText())
            is MarkdownInline.Citation -> out.append('[').append(node.displayLabel).append(']')
        }
    }
}

internal fun appendBlockPlainText(block: MarkdownBlock, out: StringBuilder) {
    when (block) {
        is MarkdownBlock.Paragraph -> appendInlinesPlainText(block.inlines, out)
        is MarkdownBlock.Heading -> appendInlinesPlainText(block.inlines, out)
        MarkdownBlock.ThematicBreak -> out.append("---")
        is MarkdownBlock.BlockQuote -> {
            block.children.forEachIndexed { idx, child ->
                if (idx > 0) out.append('\n')
                appendBlockPlainText(child, out)
            }
        }
        is MarkdownBlock.BulletList -> {
            block.items.forEachIndexed { idx, item ->
                if (idx > 0) out.append('\n')
                val prefix =
                    when (item.checked) {
                        true -> "[x] "
                        false -> "[ ] "
                        null -> "• "
                    }
                out.append(prefix)
                item.children.forEachIndexed { cIdx, child ->
                    if (cIdx > 0) out.append('\n')
                    appendBlockPlainText(child, out)
                }
            }
        }
        is MarkdownBlock.OrderedList -> {
            block.items.forEachIndexed { idx, item ->
                if (idx > 0) out.append('\n')
                out.append(block.startNumber + idx).append(block.delimiter).append(' ')
                item.children.forEachIndexed { cIdx, child ->
                    if (cIdx > 0) out.append('\n')
                    appendBlockPlainText(child, out)
                }
            }
        }
        is MarkdownBlock.CodeBlock -> out.append(block.code)
        is MarkdownBlock.Table -> {
            block.headers.forEachIndexed { i, cell ->
                if (i > 0) out.append('\t')
                appendInlinesPlainText(cell.inlines, out)
            }
            for (row in block.rows) {
                out.append('\n')
                row.forEachIndexed { i, cell ->
                    if (i > 0) out.append('\t')
                    appendInlinesPlainText(cell.inlines, out)
                }
            }
        }
        is MarkdownBlock.DetailsBlock -> {
            appendInlinesPlainText(block.summary, out)
            if (block.children.isNotEmpty()) {
                out.append('\n')
                block.children.forEachIndexed { idx, child ->
                    if (idx > 0) out.append('\n')
                    appendBlockPlainText(child, out)
                }
            }
        }
        is MarkdownBlock.MathBlock -> out.append(block.ast.toPlainText())
        is MarkdownBlock.MermaidBlock -> out.append(block.source)
        is MarkdownBlock.FootnoteDefinitionBlock -> {
            out.append('[').append(block.index).append("] ")
            block.children.forEachIndexed { idx, child ->
                if (idx > 0) out.append('\n')
                appendBlockPlainText(child, out)
            }
        }
    }
}

internal fun appendInlinesMarkdown(inlines: List<MarkdownInline>, out: StringBuilder) {
    for (node in inlines) {
        when (node) {
            is MarkdownInline.Text -> out.append(node.literal)
            is MarkdownInline.Emphasis -> {
                out.append('*')
                appendInlinesMarkdown(node.children, out)
                out.append('*')
            }
            is MarkdownInline.Strong -> {
                out.append("**")
                appendInlinesMarkdown(node.children, out)
                out.append("**")
            }
            is MarkdownInline.Strikethrough -> {
                out.append("~~")
                appendInlinesMarkdown(node.children, out)
                out.append("~~")
            }
            is MarkdownInline.CodeSpan -> {
                val maxTicks = longestCharRun(node.code, '`')
                val ticks = "`".repeat(maxTicks + 1)
                val needsPad =
                    node.code.startsWith('`') ||
                        node.code.endsWith('`') ||
                        (node.code.startsWith(' ') && node.code.endsWith(' ') && node.code.any { it != ' ' })
                out.append(ticks)
                if (needsPad) out.append(' ')
                out.append(node.code)
                if (needsPad) out.append(' ')
                out.append(ticks)
            }
            is MarkdownInline.Link -> {
                out.append('[')
                appendInlinesMarkdown(node.children, out)
                out.append("](").append(node.destination)
                if (node.title != null) out.append(" \"").append(node.title).append('"')
                out.append(')')
            }
            is MarkdownInline.Image -> {
                out.append("![").append(node.alt).append("](").append(node.url)
                if (node.title != null) out.append(" \"").append(node.title).append('"')
                out.append(')')
            }
            MarkdownInline.SoftBreak -> out.append('\n')
            MarkdownInline.HardBreak -> out.append("  \n")
            is MarkdownInline.InlineMath -> out.append('$').append(node.latex).append('$')
            is MarkdownInline.Citation -> {
                if (node.isFootnote) out.append("[^").append(node.key).append(']')
                else out.append('[').append(node.key).append(']')
            }
        }
    }
}

internal fun appendBlockMarkdown(block: MarkdownBlock, out: StringBuilder, indent: String) {
    when (block) {
        is MarkdownBlock.Paragraph -> {
            out.append(indent)
            appendInlinesMarkdown(block.inlines, out)
        }
        is MarkdownBlock.Heading -> {
            out.append(indent)
            repeat(block.level) { out.append('#') }
            out.append(' ')
            appendInlinesMarkdown(block.inlines, out)
        }
        MarkdownBlock.ThematicBreak -> out.append(indent).append("---")
        is MarkdownBlock.BlockQuote -> {
            val inner = StringBuilder()
            block.children.forEachIndexed { idx, child ->
                if (idx > 0) inner.append("\n\n")
                appendBlockMarkdown(child, inner, "")
            }
            inner.toString().lines().forEachIndexed { idx, line ->
                if (idx > 0) out.append('\n')
                out.append(indent).append("> ").append(line)
            }
        }
        is MarkdownBlock.BulletList -> {
            block.items.forEachIndexed { idx, item ->
                if (idx > 0) out.append(if (block.tight) "\n" else "\n\n")
                val checkbox =
                    when (item.checked) {
                        true -> "[x] "
                        false -> "[ ] "
                        null -> ""
                    }
                val itemBody = StringBuilder()
                item.children.forEachIndexed { cIdx, child ->
                    if (cIdx > 0) itemBody.append("\n\n")
                    appendBlockMarkdown(child, itemBody, "")
                }
                val lines = itemBody.toString().lines()
                lines.forEachIndexed { lIdx, line ->
                    if (lIdx == 0) {
                        out.append(indent).append(block.marker).append(' ').append(checkbox).append(line)
                    } else {
                        out.append('\n').append(indent).append("  ").append(line)
                    }
                }
            }
        }
        is MarkdownBlock.OrderedList -> {
            block.items.forEachIndexed { idx, item ->
                if (idx > 0) out.append(if (block.tight) "\n" else "\n\n")
                val prefix = "${block.startNumber + idx}${block.delimiter} "
                val pad = " ".repeat(prefix.length)
                val itemBody = StringBuilder()
                item.children.forEachIndexed { cIdx, child ->
                    if (cIdx > 0) itemBody.append("\n\n")
                    appendBlockMarkdown(child, itemBody, "")
                }
                val lines = itemBody.toString().lines()
                lines.forEachIndexed { lIdx, line ->
                    if (lIdx == 0) out.append(indent).append(prefix).append(line)
                    else out.append('\n').append(indent).append(pad).append(line)
                }
            }
        }
        is MarkdownBlock.CodeBlock -> {
            val fenceLen = maxOf(3, longestCharRun(block.code, '`') + 1)
            val fence = "`".repeat(fenceLen)
            out.append(indent).append(fence)
            if (!block.info.isNullOrEmpty()) out.append(block.info)
            else if (!block.language.isNullOrEmpty()) out.append(block.language)
            out.append('\n')
            out.append(block.code)
            if (block.code.isNotEmpty() && !block.code.endsWith('\n')) out.append('\n')
            out.append(indent).append(fence)
        }
        is MarkdownBlock.Table -> {
            out.append(indent).append("| ")
            block.headers.forEachIndexed { i, cell ->
                if (i > 0) out.append(" | ")
                appendInlinesMarkdown(cell.inlines, out)
            }
            out.append(" |\n").append(indent).append("| ")
            block.alignments.forEachIndexed { i, align ->
                if (i > 0) out.append(" | ")
                out.append(
                    when (align) {
                        TableAlignment.None -> "---"
                        TableAlignment.Left -> ":---"
                        TableAlignment.Center -> ":---:"
                        TableAlignment.Right -> "---:"
                    }
                )
            }
            out.append(" |")
            for (row in block.rows) {
                out.append('\n').append(indent).append("| ")
                row.forEachIndexed { i, cell ->
                    if (i > 0) out.append(" | ")
                    appendInlinesMarkdown(cell.inlines, out)
                }
                out.append(" |")
            }
        }
        is MarkdownBlock.DetailsBlock -> {
            out.append(indent).append(if (block.openByDefault) "<details open>\n" else "<details>\n")
            out.append(indent).append("<summary>")
            appendInlinesMarkdown(block.summary, out)
            out.append("</summary>\n\n")
            block.children.forEachIndexed { idx, child ->
                if (idx > 0) out.append("\n\n")
                appendBlockMarkdown(child, out, indent)
            }
            out.append('\n').append(indent).append("</details>")
        }
        is MarkdownBlock.MathBlock -> {
            out.append(indent).append("$$\n")
            out.append(block.latex)
            if (block.latex.isNotEmpty() && !block.latex.endsWith('\n')) out.append('\n')
            out.append(indent).append("$$")
        }
        is MarkdownBlock.MermaidBlock -> {
            out.append(indent).append("```mermaid\n")
            out.append(block.source)
            if (block.source.isNotEmpty() && !block.source.endsWith('\n')) out.append('\n')
            out.append(indent).append("```")
        }
        is MarkdownBlock.FootnoteDefinitionBlock -> {
            out.append(indent).append("[^").append(block.label).append("]: ")
            block.children.forEachIndexed { idx, child ->
                if (idx > 0) out.append('\n').append(indent).append("    ")
                appendBlockMarkdown(child, out, "")
            }
        }
    }
}

private fun longestCharRun(text: String, target: Char): Int {
    var best = 0
    var cur = 0
    for (ch in text) {
        if (ch == target) {
            cur++
            if (cur > best) best = cur
        } else {
            cur = 0
        }
    }
    return best
}
