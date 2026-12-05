package crow.markdown.spec

import crow.markdown.ListItem
import crow.markdown.MarkdownBlock
import crow.markdown.MarkdownDocument
import crow.markdown.MarkdownInline
import crow.markdown.TableAlignment

/**
 * TEST-ONLY CommonMark + GFM reference HTML renderer for [MarkdownDocument].
 *
 * Used exclusively by `CommonMarkSpecTest` to compare Crow's AST against the official CommonMark
 * 0.31.2 and cmark-gfm HTML reference outputs. Intentionally NOT part of `crow-markdown`'s public
 * API.
 */
internal object CommonMarkHtmlRenderer {
    fun render(doc: MarkdownDocument): String {
        val sb = StringBuilder()
        val footnoteState = FootnoteRenderState(doc)
        // Pre-scan footnote reference order so footnotes render in order of first reference (cmark-gfm).
        footnoteState.collectReferences(doc.blocks)

        for (block in doc.blocks) {
            if (block is MarkdownBlock.FootnoteDefinitionBlock) continue
            renderBlock(block, sb, footnoteState)
        }
        footnoteState.renderFootnotesSection(sb)
        return sb.toString()
    }

    private fun renderBlock(
        block: MarkdownBlock,
        sb: StringBuilder,
        fn: FootnoteRenderState,
    ) {
        when (block) {
            is MarkdownBlock.Paragraph -> {
                sb.append("<p>")
                renderInlines(block.inlines, sb, fn)
                sb.append("</p>\n")
            }
            is MarkdownBlock.Heading -> {
                sb.append("<h").append(block.level).append('>')
                renderInlines(block.inlines, sb, fn)
                sb.append("</h").append(block.level).append(">\n")
            }
            MarkdownBlock.ThematicBreak -> {
                sb.append("<hr />\n")
            }
            is MarkdownBlock.BlockQuote -> {
                sb.append("<blockquote>\n")
                for (child in block.children) {
                    if (child is MarkdownBlock.FootnoteDefinitionBlock) continue
                    renderBlock(child, sb, fn)
                }
                sb.append("</blockquote>\n")
            }
            is MarkdownBlock.BulletList -> {
                sb.append("<ul>\n")
                for (item in block.items) {
                    renderListItem(item, tight = block.tight, sb = sb, fn = fn)
                }
                sb.append("</ul>\n")
            }
            is MarkdownBlock.OrderedList -> {
                if (block.startNumber == 1) {
                    sb.append("<ol>\n")
                } else {
                    sb.append("<ol start=\"").append(block.startNumber).append("\">\n")
                }
                for (item in block.items) {
                    renderListItem(item, tight = block.tight, sb = sb, fn = fn)
                }
                sb.append("</ol>\n")
            }
            is MarkdownBlock.CodeBlock -> {
                sb.append("<pre><code")
                if (!block.language.isNullOrEmpty()) {
                    sb.append(" class=\"language-").append(escapeHtml(block.language)).append('"')
                }
                sb.append('>')
                if (block.code.isNotEmpty()) {
                    sb.append(escapeHtml(block.code))
                    sb.append('\n')
                }
                sb.append("</code></pre>\n")
            }
            is MarkdownBlock.Table -> {
                sb.append("<table>\n<thead>\n<tr>\n")
                for (i in block.headers.indices) {
                    val align = block.alignments.getOrElse(i) { TableAlignment.None }
                    sb.append("<th").append(alignAttr(align)).append('>')
                    renderInlines(block.headers[i].inlines, sb, fn)
                    sb.append("</th>\n")
                }
                sb.append("</tr>\n</thead>\n")
                if (block.rows.isNotEmpty()) {
                    sb.append("<tbody>\n")
                    for (row in block.rows) {
                        sb.append("<tr>\n")
                        for (i in row.indices) {
                            val align = block.alignments.getOrElse(i) { TableAlignment.None }
                            sb.append("<td").append(alignAttr(align)).append('>')
                            renderInlines(row[i].inlines, sb, fn)
                            sb.append("</td>\n")
                        }
                        sb.append("</tr>\n")
                    }
                    sb.append("</tbody>\n")
                }
                sb.append("</table>\n")
            }
            is MarkdownBlock.DetailsBlock -> {
                sb.append(if (block.openByDefault) "<details open>\n" else "<details>\n")
                sb.append("<summary>")
                renderInlines(block.summary, sb, fn)
                sb.append("</summary>\n")
                for (child in block.children) {
                    renderBlock(child, sb, fn)
                }
                sb.append("</details>\n")
            }
            is MarkdownBlock.MathBlock -> {
                sb.append("<p>$$").append(escapeHtml(block.latex)).append("$$</p>\n")
            }
            is MarkdownBlock.MermaidBlock -> {
                sb.append("<pre><code class=\"language-mermaid\">")
                if (block.source.isNotEmpty()) {
                    sb.append(escapeHtml(block.source)).append('\n')
                }
                sb.append("</code></pre>\n")
            }
            is MarkdownBlock.FootnoteDefinitionBlock -> {
                // Rendered collectively at the end in `<section class="footnotes">`.
            }
        }
    }

    private fun renderListItem(
        item: ListItem,
        tight: Boolean,
        sb: StringBuilder,
        fn: FootnoteRenderState,
    ) {
        val checkboxHtml =
            when (item.checked) {
                true -> "<input checked=\"\" disabled=\"\" type=\"checkbox\"> "
                false -> "<input disabled=\"\" type=\"checkbox\"> "
                null -> null
            }

        val visibleChildren = item.children.filter { it !is MarkdownBlock.FootnoteDefinitionBlock }
        if (visibleChildren.isEmpty()) {
            sb.append("<li>")
            if (checkboxHtml != null) sb.append(checkboxHtml.trimEnd())
            sb.append("</li>\n")
            return
        }

        if (tight) {
            sb.append("<li>")
            var emittedCheckbox = false
            visibleChildren.forEachIndexed { idx, child ->
                if (child is MarkdownBlock.Paragraph) {
                    if (idx > 0 && visibleChildren[idx - 1] is MarkdownBlock.Paragraph) {
                        sb.append('\n')
                    }
                    if (!emittedCheckbox && checkboxHtml != null) {
                        sb.append(checkboxHtml)
                        emittedCheckbox = true
                    }
                    renderInlines(child.inlines, sb, fn)
                    if (idx + 1 < visibleChildren.size) {
                        sb.append('\n')
                    }
                } else {
                    if (idx == 0) {
                        if (!emittedCheckbox && checkboxHtml != null) {
                            sb.append(checkboxHtml)
                            emittedCheckbox = true
                        }
                        sb.append('\n')
                    }
                    renderBlock(child, sb, fn)
                }
            }
            sb.append("</li>\n")
        } else {
            sb.append("<li>\n")
            var emittedCheckbox = false
            for (child in visibleChildren) {
                if (!emittedCheckbox && checkboxHtml != null && child is MarkdownBlock.Paragraph) {
                    sb.append("<p>").append(checkboxHtml)
                    renderInlines(child.inlines, sb, fn)
                    sb.append("</p>\n")
                    emittedCheckbox = true
                } else {
                    renderBlock(child, sb, fn)
                }
            }
            sb.append("</li>\n")
        }
    }

    private fun renderInlines(
        inlines: List<MarkdownInline>,
        sb: StringBuilder,
        fn: FootnoteRenderState,
    ) {
        for (node in inlines) {
            when (node) {
                is MarkdownInline.Text -> sb.append(escapeHtml(node.literal))
                is MarkdownInline.Emphasis -> {
                    sb.append("<em>")
                    renderInlines(node.children, sb, fn)
                    sb.append("</em>")
                }
                is MarkdownInline.Strong -> {
                    sb.append("<strong>")
                    renderInlines(node.children, sb, fn)
                    sb.append("</strong>")
                }
                is MarkdownInline.Strikethrough -> {
                    sb.append("<del>")
                    renderInlines(node.children, sb, fn)
                    sb.append("</del>")
                }
                is MarkdownInline.CodeSpan -> {
                    sb.append("<code>").append(escapeHtml(node.code)).append("</code>")
                }
                is MarkdownInline.Link -> {
                    sb.append("<a href=\"").append(escapeUrl(node.destination)).append('"')
                    if (node.title != null) {
                        sb.append(" title=\"").append(escapeHtml(node.title)).append('"')
                    }
                    sb.append('>')
                    renderInlines(node.children, sb, fn)
                    sb.append("</a>")
                }
                is MarkdownInline.Image -> {
                    sb.append("<img src=\"").append(escapeUrl(node.url)).append('"')
                    sb.append(" alt=\"").append(escapeHtml(node.alt)).append('"')
                    if (node.title != null) {
                        sb.append(" title=\"").append(escapeHtml(node.title)).append('"')
                    }
                    sb.append(" />")
                }
                MarkdownInline.SoftBreak -> sb.append('\n')
                MarkdownInline.HardBreak -> sb.append("<br />\n")
                is MarkdownInline.InlineMath -> sb.append('$').append(escapeHtml(node.latex)).append('$')
                is MarkdownInline.Citation -> {
                    if (node.isFootnote) {
                        fn.renderFootnoteRef(node.key, sb)
                    } else {
                        sb.append('[').append(escapeHtml(node.displayLabel)).append(']')
                    }
                }
            }
        }
    }

    private fun alignAttr(align: TableAlignment): String =
        when (align) {
            TableAlignment.None -> ""
            TableAlignment.Left -> " align=\"left\""
            TableAlignment.Center -> " align=\"center\""
            TableAlignment.Right -> " align=\"right\""
        }

    internal fun escapeHtml(text: String): String {
        val sb = StringBuilder(text.length)
        for (c in text) {
            when (c) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    /**
     * Percent-encodes link `href` and image `src` values following CommonMark / cmark's
     * `houdini_escape_href` rules: preserves valid `%XX` escapes and URI-safe ASCII characters,
     * HTML-escapes `&` as `&amp;`, and UTF-8 percent-encodes all other characters.
     */
    internal fun escapeUrl(url: String): String {
        val sb = StringBuilder(url.length)
        val n = url.length
        var i = 0
        while (i < n) {
            val c = url[i]
            when {
                c == '%' && i + 2 < n && isHexDigit(url[i + 1]) && isHexDigit(url[i + 2]) -> {
                    sb.append(url, i, i + 3)
                    i += 3
                }
                c == '&' -> {
                    sb.append("&amp;")
                    i++
                }
                c == '\'' -> {
                    sb.append("'")
                    i++
                }
                isHrefSafeChar(c) -> {
                    sb.append(c)
                    i++
                }
                else -> {
                    val cp = Character.codePointAt(url, i)
                    val charCount = Character.charCount(cp)
                    val bytes = url.substring(i, i + charCount).toByteArray(Charsets.UTF_8)
                    for (b in bytes) {
                        val v = b.toInt() and 0xFF
                        sb.append('%')
                        sb.append(HEX_CHARS[v ushr 4])
                        sb.append(HEX_CHARS[v and 0x0F])
                    }
                    i += charCount
                }
            }
        }
        return sb.toString()
    }

    private fun isHrefSafeChar(c: Char): Boolean =
        c in 'A'..'Z' ||
            c in 'a'..'z' ||
            c in '0'..'9' ||
            c in "-_.+!*(),/:;=?@~#$"

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private val HEX_CHARS = "0123456789ABCDEF".toCharArray()

    private class FootnoteRenderState(private val doc: MarkdownDocument) {
        private val refOrder = ArrayList<String>()
        private val refCounts = LinkedHashMap<String, Int>()
        private val emittedRefCounts = LinkedHashMap<String, Int>()
        private val indexByLabel = LinkedHashMap<String, Int>()

        fun collectReferences(blocks: List<MarkdownBlock>) {
            for (b in blocks) {
                if (b is MarkdownBlock.FootnoteDefinitionBlock) continue
                collectFromBlock(b)
            }
        }

        private fun collectFromBlock(block: MarkdownBlock) {
            when (block) {
                is MarkdownBlock.Paragraph -> collectFromInlines(block.inlines)
                is MarkdownBlock.Heading -> collectFromInlines(block.inlines)
                is MarkdownBlock.BlockQuote -> block.children.forEach(::collectFromBlock)
                is MarkdownBlock.BulletList -> block.items.forEach { it.children.forEach(::collectFromBlock) }
                is MarkdownBlock.OrderedList -> block.items.forEach { it.children.forEach(::collectFromBlock) }
                is MarkdownBlock.Table -> {
                    block.headers.forEach { collectFromInlines(it.inlines) }
                    block.rows.forEach { r -> r.forEach { collectFromInlines(it.inlines) } }
                }
                is MarkdownBlock.DetailsBlock -> {
                    collectFromInlines(block.summary)
                    block.children.forEach(::collectFromBlock)
                }
                else -> Unit
            }
        }

        private fun collectFromInlines(inlines: List<MarkdownInline>) {
            for (node in inlines) {
                when (node) {
                    is MarkdownInline.Citation -> {
                        if (node.isFootnote && node.key in doc.footnotes) {
                            if (node.key !in indexByLabel) {
                                refOrder.add(node.key)
                                indexByLabel[node.key] = refOrder.size
                            }
                            refCounts[node.key] = (refCounts[node.key] ?: 0) + 1
                        }
                    }
                    is MarkdownInline.Emphasis -> collectFromInlines(node.children)
                    is MarkdownInline.Strong -> collectFromInlines(node.children)
                    is MarkdownInline.Strikethrough -> collectFromInlines(node.children)
                    is MarkdownInline.Link -> collectFromInlines(node.children)
                    else -> Unit
                }
            }
        }

        fun renderFootnoteRef(label: String, sb: StringBuilder) {
            val idx = indexByLabel[label]
            if (idx == null) {
                sb.append("[^").append(escapeHtml(label)).append(']')
                return
            }
            val occ = (emittedRefCounts[label] ?: 0) + 1
            emittedRefCounts[label] = occ
            val encLabel = escapeUrl(label)
            val idSuffix = if (occ == 1) "" else "-$occ"
            sb.append("<sup class=\"footnote-ref\"><a href=\"#fn-")
                .append(encLabel)
                .append("\" id=\"fnref-")
                .append(encLabel)
                .append(idSuffix)
                .append("\" data-footnote-ref>")
                .append(idx)
                .append("</a></sup>")
        }

        fun renderFootnotesSection(sb: StringBuilder) {
            if (refOrder.isEmpty()) return
            sb.append("<section class=\"footnotes\" data-footnotes>\n<ol>\n")
            for (label in refOrder) {
                val def = doc.footnotes[label] ?: continue
                val idx = indexByLabel[label] ?: continue
                val count = refCounts[label] ?: 1
                val encLabel = escapeUrl(label)
                sb.append("<li id=\"fn-").append(encLabel).append("\">\n")

                val backrefs = buildString {
                    for (occ in 1..count) {
                        if (occ > 1) append(' ')
                        val idSuffix = if (occ == 1) "" else "-$occ"
                        val idxLabel = if (occ == 1) "$idx" else "$idx-$occ"
                        append("<a href=\"#fnref-").append(encLabel).append(idSuffix)
                            .append("\" class=\"footnote-backref\" data-footnote-backref data-footnote-backref-idx=\"")
                            .append(idxLabel)
                            .append("\" aria-label=\"Back to reference ").append(idxLabel).append("\">\u21A9")
                        if (occ > 1) {
                            append("<sup class=\"footnote-ref\">").append(occ).append("</sup>")
                        }
                        append("</a>")
                    }
                }

                val children = def.children
                val lastIsPara = children.lastOrNull() is MarkdownBlock.Paragraph
                children.forEachIndexed { cIdx, child ->
                    if (lastIsPara && cIdx == children.lastIndex && child is MarkdownBlock.Paragraph) {
                        sb.append("<p>")
                        renderInlines(child.inlines, sb, this)
                        sb.append(' ').append(backrefs).append("</p>\n")
                    } else {
                        renderBlock(child, sb, this)
                    }
                }
                if (!lastIsPara) {
                    sb.append(backrefs).append('\n')
                }
                sb.append("</li>\n")
            }
            sb.append("</ol>\n</section>\n")
        }
    }
}
