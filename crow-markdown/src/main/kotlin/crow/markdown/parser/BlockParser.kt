package crow.markdown.parser

import crow.markdown.FootnoteDefinition
import crow.markdown.LinkReferenceDefinition
import crow.markdown.ListItem
import crow.markdown.MarkdownBlock
import crow.markdown.MarkdownInline
import crow.markdown.MarkdownParserOptions
import crow.markdown.MathParser
import crow.markdown.MermaidParser
import crow.markdown.TableAlignment
import crow.markdown.TableCell

/**
 * Intermediate block tree before inline resolution, allowing committed blocks in
 * [IncrementalMarkdownParser] to re-resolve inlines only if a forward link-reference definition
 * arrives later in the stream.
 */
internal sealed interface RawBlock {
    data class Paragraph(val text: String) : RawBlock

    data class Heading(val level: Int, val text: String) : RawBlock

    data object ThematicBreak : RawBlock

    data class BlockQuote(val children: List<RawBlock>) : RawBlock

    data class BulletList(
        val tight: Boolean,
        val marker: Char,
        val items: List<RawListItem>,
    ) : RawBlock

    data class OrderedList(
        val startNumber: Int,
        val delimiter: Char,
        val tight: Boolean,
        val items: List<RawListItem>,
    ) : RawBlock

    data class CodeBlock(
        val code: String,
        val language: String?,
        val info: String?,
        val isFenced: Boolean,
        val isClosed: Boolean,
    ) : RawBlock

    data class Table(
        val headers: List<String>,
        val alignments: List<TableAlignment>,
        val rows: List<List<String>>,
    ) : RawBlock

    data class DetailsBlock(
        val summaryText: String,
        val children: List<RawBlock>,
        val openByDefault: Boolean,
        val isClosed: Boolean,
    ) : RawBlock

    data class MathBlock(
        val latex: String,
        val isClosed: Boolean,
    ) : RawBlock

    data class MermaidBlock(
        val source: String,
        val isClosed: Boolean,
    ) : RawBlock

    data class FootnoteDefinitionBlock(
        val label: String,
        val index: Int,
        val children: List<RawBlock>,
    ) : RawBlock
}

internal data class RawListItem(
    val children: List<RawBlock>,
    val checked: Boolean?,
)

internal class BlockParser(
    private val options: MarkdownParserOptions,
    private val linkReferences: MutableMap<String, LinkReferenceDefinition>,
    private val footnotes: MutableMap<String, FootnoteDefinition>,
) {
    fun parseRawBlocks(text: String): List<RawBlock> {
        val normalized = normalizeInput(text)
        if (normalized.isEmpty()) return emptyList()
        val lines = splitLines(normalized)
        return parseLines(lines, 0, lines.size)
    }

    fun resolveBlocks(
        rawBlocks: List<RawBlock>,
        speculativeStreaming: Boolean,
    ): List<MarkdownBlock> {
        val inlineParser = InlineParser(options, linkReferences)
        return rawBlocks.mapIndexed { idx, raw ->
            val isLast = speculativeStreaming && idx == rawBlocks.lastIndex
            resolveBlock(raw, inlineParser, isLast)
        }
    }

    fun resolveBlock(
        raw: RawBlock,
        inlineParser: InlineParser,
        speculativeTail: Boolean,
    ): MarkdownBlock {
        fun parseInlines(s: String): List<MarkdownInline> {
            val effective =
                if (speculativeTail) InlineParser.closeStreamingInlineTail(s, options) else s
            return inlineParser.parse(effective)
        }

        return when (raw) {
            is RawBlock.Paragraph -> MarkdownBlock.Paragraph(parseInlines(raw.text))
            is RawBlock.Heading -> MarkdownBlock.Heading(raw.level, parseInlines(raw.text))
            RawBlock.ThematicBreak -> MarkdownBlock.ThematicBreak
            is RawBlock.BlockQuote ->
                MarkdownBlock.BlockQuote(
                    raw.children.mapIndexed { i, c ->
                        resolveBlock(c, inlineParser, speculativeTail && i == raw.children.lastIndex)
                    }
                )
            is RawBlock.BulletList ->
                MarkdownBlock.BulletList(
                    tight = raw.tight,
                    marker = raw.marker,
                    items =
                        raw.items.mapIndexed { i, item ->
                            val lastItem = speculativeTail && i == raw.items.lastIndex
                            ListItem(
                                children =
                                    item.children.mapIndexed { ci, c ->
                                        resolveBlock(
                                            c,
                                            inlineParser,
                                            lastItem && ci == item.children.lastIndex,
                                        )
                                    },
                                checked = item.checked,
                            )
                        },
                )
            is RawBlock.OrderedList ->
                MarkdownBlock.OrderedList(
                    startNumber = raw.startNumber,
                    delimiter = raw.delimiter,
                    tight = raw.tight,
                    items =
                        raw.items.mapIndexed { i, item ->
                            val lastItem = speculativeTail && i == raw.items.lastIndex
                            ListItem(
                                children =
                                    item.children.mapIndexed { ci, c ->
                                        resolveBlock(
                                            c,
                                            inlineParser,
                                            lastItem && ci == item.children.lastIndex,
                                        )
                                    },
                                checked = item.checked,
                            )
                        },
                )
            is RawBlock.CodeBlock ->
                MarkdownBlock.CodeBlock(
                    code = raw.code,
                    language = raw.language,
                    info = raw.info,
                    isFenced = raw.isFenced,
                    isClosed = raw.isClosed,
                )
            is RawBlock.Table ->
                MarkdownBlock.Table(
                    headers = raw.headers.map { TableCell(inlineParser.parse(it)) },
                    alignments = raw.alignments,
                    rows =
                        raw.rows.mapIndexed { rIdx, row ->
                            val isLastRow = speculativeTail && rIdx == raw.rows.lastIndex
                            row.mapIndexed { cIdx, cell ->
                                val cellText =
                                    if (isLastRow && cIdx == row.lastIndex) {
                                        InlineParser.closeStreamingInlineTail(cell, options)
                                    } else {
                                        cell
                                    }
                                TableCell(inlineParser.parse(cellText))
                            }
                        },
                )
            is RawBlock.DetailsBlock ->
                MarkdownBlock.DetailsBlock(
                    summary = inlineParser.parse(raw.summaryText),
                    children =
                        raw.children.mapIndexed { i, c ->
                            resolveBlock(c, inlineParser, speculativeTail && i == raw.children.lastIndex)
                        },
                    openByDefault = raw.openByDefault,
                    isClosed = raw.isClosed,
                )
            is RawBlock.MathBlock ->
                MarkdownBlock.MathBlock(
                    latex = raw.latex,
                    ast = MathParser.parse(raw.latex),
                    isClosed = raw.isClosed,
                )
            is RawBlock.MermaidBlock ->
                MarkdownBlock.MermaidBlock(
                    source = raw.source,
                    diagram = MermaidParser.parse(raw.source),
                    isClosed = raw.isClosed,
                )
            is RawBlock.FootnoteDefinitionBlock -> {
                val resolvedChildren =
                    raw.children.mapIndexed { i, c ->
                        resolveBlock(c, inlineParser, speculativeTail && i == raw.children.lastIndex)
                    }
                footnotes[raw.label] = FootnoteDefinition(raw.label, raw.index, resolvedChildren)
                MarkdownBlock.FootnoteDefinitionBlock(raw.label, raw.index, resolvedChildren)
            }
        }
    }

    private fun parseLines(lines: List<String>, start: Int, end: Int): List<RawBlock> {
        val blocks = ArrayList<RawBlock>()
        var i = start

        while (i < end) {
            val line = lines[i]
            if (isBlankLine(line)) {
                i++
                continue
            }

            // 1. Indented code block (4+ columns, not interrupting a paragraph)
            if (leadingColumns(line) >= 4) {
                val (codeBlock, nextIdx) = parseIndentedCodeBlock(lines, i, end)
                blocks.add(codeBlock)
                i = nextIdx
                continue
            }

            // 2. Fenced code block (``` or ~~~, including Mermaid)
            val fence = matchFenceOpen(line)
            if (fence != null) {
                val (block, nextIdx) = parseFencedCodeBlock(lines, i, end, fence)
                blocks.add(block)
                i = nextIdx
                continue
            }

            // 3. Block math ($$...$$)
            if (options.enableMath && isMathBlockOpen(line)) {
                val (block, nextIdx) = parseMathBlock(lines, i, end)
                blocks.add(block)
                i = nextIdx
                continue
            }

            // 4. Collapsible <details> section
            if (options.enableDetails && isDetailsOpen(line)) {
                val (block, nextIdx) = parseDetailsBlock(lines, i, end)
                blocks.add(block)
                i = nextIdx
                continue
            }

            // 5. ATX Heading
            val atx = matchAtxHeading(line)
            if (atx != null) {
                blocks.add(RawBlock.Heading(atx.first, atx.second))
                i++
                continue
            }

            // 6. Thematic Break (---, ***, ___)
            if (isThematicBreak(line)) {
                blocks.add(RawBlock.ThematicBreak)
                i++
                continue
            }

            // 7. Blockquote
            if (isBlockQuoteLine(line)) {
                val (quote, nextIdx) = parseBlockQuote(lines, i, end)
                blocks.add(quote)
                i = nextIdx
                continue
            }

            // 8. GFM Footnote definition (`[^label]: ...`)
            if (options.enableGfm) {
                val fnMatch = matchFootnoteDefinition(line)
                if (fnMatch != null) {
                    val (fnBlock, nextIdx) = parseFootnoteDefinition(lines, i, end, fnMatch)
                    blocks.add(fnBlock)
                    i = nextIdx
                    continue
                }
            }

            // 9. Link reference definition (`[label]: dest "title"`)
            val refNext = tryParseLinkReferenceDefinition(lines, i, end)
            if (refNext > i) {
                i = refNext
                continue
            }

            // 10. List (Bullet or Ordered)
            val listMarker = matchListMarker(line, interruptingParagraph = false)
            if (listMarker != null) {
                val (listBlock, nextIdx) = parseList(lines, i, end, listMarker)
                blocks.add(listBlock)
                i = nextIdx
                continue
            }

            // 11. GFM Table (header row + alignment delimiter row)
            if (options.enableGfm && i + 1 < end) {
                val table = tryParseTable(lines, i, end)
                if (table != null) {
                    blocks.add(table.first)
                    i = table.second
                    continue
                }
            }

            // 12. Paragraph (or Setext heading if underlined by === or ---)
            val (paraOrHeading, nextIdx) = parseParagraphOrSetext(lines, i, end)
            blocks.add(paraOrHeading)
            i = nextIdx
        }

        return blocks
    }

    private fun parseIndentedCodeBlock(
        lines: List<String>,
        start: Int,
        end: Int,
    ): Pair<RawBlock.CodeBlock, Int> {
        val raw = ArrayList<String>()
        var i = start
        while (i < end) {
            val line = lines[i]
            if (isBlankLine(line)) {
                raw.add(stripUpToColumns(line, 4))
                i++
            } else if (leadingColumns(line) >= 4) {
                raw.add(stripUpToColumns(line, 4))
                i++
            } else {
                break
            }
        }
        // Strip trailing blank lines
        var lastNonBlank = raw.lastIndex
        while (lastNonBlank >= 0 && isBlankLine(raw[lastNonBlank])) lastNonBlank--
        val body =
            if (lastNonBlank < 0) ""
            else raw.subList(0, lastNonBlank + 1).joinToString("\n")
        return RawBlock.CodeBlock(
            code = body,
            language = null,
            info = null,
            isFenced = false,
            isClosed = true,
        ) to i
    }

    private fun parseFencedCodeBlock(
        lines: List<String>,
        start: Int,
        end: Int,
        fence: FenceOpen,
    ): Pair<RawBlock, Int> {
        val codeLines = ArrayList<String>()
        var i = start + 1
        var closed = false
        while (i < end) {
            val line = lines[i]
            if (isFenceClose(line, fence.char, fence.length)) {
                closed = true
                i++
                break
            }
            codeLines.add(stripUpToColumns(line, fence.indent))
            i++
        }
        val code = codeLines.joinToString("\n")
        val info = fence.info.ifEmpty { null }
        val lang = info?.substringBefore(' ')?.ifEmpty { null }
        val block: RawBlock =
            if (options.enableMermaid && lang.equals("mermaid", ignoreCase = true)) {
                RawBlock.MermaidBlock(source = code, isClosed = closed)
            } else {
                RawBlock.CodeBlock(
                    code = code,
                    language = lang,
                    info = info,
                    isFenced = true,
                    isClosed = closed,
                )
            }
        return block to i
    }

    private fun parseMathBlock(
        lines: List<String>,
        start: Int,
        end: Int,
    ): Pair<RawBlock.MathBlock, Int> {
        val firstTrimmed = lines[start].trim()
        // Single-line `$$ expr $$`
        if (firstTrimmed.length >= 4 && firstTrimmed.startsWith("$$") && firstTrimmed.endsWith("$$")) {
            val expr = firstTrimmed.substring(2, firstTrimmed.length - 2).trim()
            return RawBlock.MathBlock(latex = expr, isClosed = true) to (start + 1)
        }
        val body = ArrayList<String>()
        val afterOpen = firstTrimmed.removePrefix("$$").trim()
        if (afterOpen.isNotEmpty()) body.add(afterOpen)
        var i = start + 1
        var closed = false
        while (i < end) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed == "$$") {
                closed = true
                i++
                break
            }
            if (trimmed.endsWith("$$") && trimmed.length >= 2) {
                val beforeClose = trimmed.removeSuffix("$$").trimEnd()
                if (beforeClose.isNotEmpty()) body.add(beforeClose)
                closed = true
                i++
                break
            }
            body.add(line)
            i++
        }
        return RawBlock.MathBlock(latex = body.joinToString("\n").trim(), isClosed = closed) to i
    }

    private fun parseDetailsBlock(
        lines: List<String>,
        start: Int,
        end: Int,
    ): Pair<RawBlock.DetailsBlock, Int> {
        val openLine = lines[start].trim()
        val openTagEnd = openLine.indexOf('>')
        val openTag = if (openTagEnd >= 0) openLine.substring(0, openTagEnd + 1) else openLine
        val openByDefault = Regex("""\bopen\b""", RegexOption.IGNORE_CASE).containsMatchIn(openTag)

        val collected = ArrayList<String>()
        var depth = 1
        var closed = false
        if (openTagEnd >= 0 && openTagEnd + 1 < openLine.length) {
            val remainder = openLine.substring(openTagEnd + 1)
            val closeIdx = remainder.indexOf("</details>", ignoreCase = true)
            if (closeIdx >= 0) {
                collected.add(remainder.substring(0, closeIdx))
                closed = true
            } else {
                collected.add(remainder)
            }
        }
        var i = start + 1
        while (i < end && !closed) {
            val line = lines[i]
            val trimmed = line.trim()
            if (isDetailsOpen(trimmed)) {
                depth++
                collected.add(line)
            } else if (trimmed.contains("</details>", ignoreCase = true)) {
                depth--
                if (depth <= 0) {
                    val idx = line.indexOf("</details>", ignoreCase = true)
                    val before = line.substring(0, idx)
                    if (before.isNotBlank()) collected.add(before)
                    closed = true
                    i++
                    break
                } else {
                    collected.add(line)
                }
            } else {
                collected.add(line)
            }
            i++
        }

        // Extract optional `<summary>...</summary>`
        var summaryText = "Details"
        val bodyLines = ArrayList<String>()
        var extractedSummary = false
        var idx = 0
        while (idx < collected.size) {
            val l = collected[idx]
            if (!extractedSummary) {
                val sumStart = l.indexOf("<summary>", ignoreCase = true)
                if (sumStart >= 0) {
                    val afterOpen = l.substring(sumStart + 9)
                    val sumEnd = afterOpen.indexOf("</summary>", ignoreCase = true)
                    if (sumEnd >= 0) {
                        summaryText = afterOpen.substring(0, sumEnd).trim().ifEmpty { "Details" }
                        val tail = afterOpen.substring(sumEnd + 10)
                        if (tail.isNotBlank()) bodyLines.add(tail)
                        extractedSummary = true
                        idx++
                        continue
                    } else {
                        // Multi-line summary
                        val sb = StringBuilder(afterOpen)
                        idx++
                        while (idx < collected.size) {
                            val nextL = collected[idx]
                            val closeEnd = nextL.indexOf("</summary>", ignoreCase = true)
                            if (closeEnd >= 0) {
                                sb.append(' ').append(nextL.substring(0, closeEnd))
                                val tail = nextL.substring(closeEnd + 10)
                                if (tail.isNotBlank()) bodyLines.add(tail)
                                idx++
                                break
                            }
                            sb.append(' ').append(nextL)
                            idx++
                        }
                        summaryText = sb.toString().trim().ifEmpty { "Details" }
                        extractedSummary = true
                        continue
                    }
                }
            }
            bodyLines.add(l)
            idx++
        }

        val childBlocks = parseLines(bodyLines, 0, bodyLines.size)
        return RawBlock.DetailsBlock(
            summaryText = summaryText,
            children = childBlocks,
            openByDefault = openByDefault,
            isClosed = closed,
        ) to i
    }

    private fun parseBlockQuote(
        lines: List<String>,
        start: Int,
        end: Int,
    ): Pair<RawBlock.BlockQuote, Int> {
        val innerLines = ArrayList<String>()
        var i = start
        while (i < end) {
            val line = lines[i]
            val stripped = stripBlockQuotePrefix(line)
            if (stripped != null) {
                innerLines.add(stripped)
                i++
            } else if (!isBlankLine(line) &&
                innerLines.isNotEmpty() &&
                !isBlankLine(innerLines.last()) &&
                canLazyContinue(line) &&
                !isSpecialNonLazyBlock(innerLines)
            ) {
                // CommonMark lazy blockquote continuation
                innerLines.add(line)
                i++
            } else {
                break
            }
        }
        val children = parseLines(innerLines, 0, innerLines.size)
        return RawBlock.BlockQuote(children) to i
    }

    private fun isSpecialNonLazyBlock(innerLines: List<String>): Boolean {
        val last = innerLines.lastOrNull() ?: return true
        if (matchAtxHeading(last) != null) return true
        if (isThematicBreak(last)) return true
        if (matchFenceOpen(last) != null) return true
        return false
    }

    private fun parseFootnoteDefinition(
        lines: List<String>,
        start: Int,
        end: Int,
        match: Pair<String, String>,
    ): Pair<RawBlock.FootnoteDefinitionBlock, Int> {
        val (label, firstLineRest) = match
        val bodyLines = ArrayList<String>()
        if (firstLineRest.isNotEmpty()) bodyLines.add(firstLineRest)
        var i = start + 1
        while (i < end) {
            val line = lines[i]
            if (isBlankLine(line)) {
                // Look ahead for indented continuation
                var peek = i + 1
                while (peek < end && isBlankLine(lines[peek])) peek++
                if (peek < end && leadingColumns(lines[peek]) >= 2) {
                    bodyLines.add("")
                    i++
                } else {
                    break
                }
            } else if (leadingColumns(line) >= 2) {
                bodyLines.add(stripUpToColumns(line, 4))
                i++
            } else {
                break
            }
        }
        val existing = footnotes[label]
        val index = existing?.index ?: (footnotes.size + 1)
        val children = parseLines(bodyLines, 0, bodyLines.size)
        // Reserve footnote slot immediately so index assignment is deterministic across streaming chunks.
        if (label !in footnotes) {
            footnotes[label] = FootnoteDefinition(label, index, emptyList())
        }
        return RawBlock.FootnoteDefinitionBlock(label, index, children) to i
    }

    private fun parseList(
        lines: List<String>,
        start: Int,
        end: Int,
        firstMarker: ListMarker,
    ): Pair<RawBlock, Int> {
        val items = ArrayList<RawListItem>()
        var i = start
        var loose = false

        while (i < end) {
            // Check blank lines separating items
            var blankCount = 0
            var scan = i
            while (scan < end && isBlankLine(lines[scan])) {
                blankCount++
                scan++
            }
            if (scan >= end) {
                i = scan
                break
            }
            val nextMarker = matchListMarker(lines[scan], interruptingParagraph = false)
            if (nextMarker == null || !markersMatch(firstMarker, nextMarker)) {
                // Do not consume trailing blank lines before a non-list block
                break
            }
            if (blankCount > 0 && items.isNotEmpty()) {
                loose = true
            }
            i = scan

            val itemLines = ArrayList<String>()
            var firstContent = nextMarker.rest
            var taskChecked: Boolean? = null
            if (options.enableGfm && !firstMarker.ordered) {
                val task = matchTaskCheckbox(firstContent)
                if (task != null) {
                    taskChecked = task.first
                    firstContent = task.second
                }
            }
            itemLines.add(firstContent)
            val contentIndent = nextMarker.contentIndent
            i++

            var hadInternalBlank = false
            var itemHasBlankBetweenBlocks = false

            while (i < end) {
                val line = lines[i]
                if (isBlankLine(line)) {
                    // Check whether subsequent non-blank line continues this item
                    var peek = i + 1
                    while (peek < end && isBlankLine(lines[peek])) peek++
                    if (peek < end && leadingColumns(lines[peek]) >= contentIndent) {
                        itemLines.add("")
                        hadInternalBlank = true
                        i++
                        continue
                    }
                    // Otherwise blank line ends this item (maybe loose list follows)
                    break
                }
                val col = leadingColumns(line)
                if (col >= contentIndent) {
                    if (hadInternalBlank) {
                        itemHasBlankBetweenBlocks = true
                        hadInternalBlank = false
                    }
                    itemLines.add(stripUpToColumns(line, contentIndent))
                    i++
                } else {
                    // Check if a new list item or interrupting block starts
                    if (matchListMarker(line, interruptingParagraph = false) != null ||
                        !canLazyContinue(line) ||
                        itemLines.lastOrNull()?.let { isBlankLine(it) } == true
                    ) {
                        break
                    }
                    // Lazy continuation of paragraph inside list item
                    itemLines.add(line.trimStart())
                    i++
                }
            }

            val children = parseLines(itemLines, 0, itemLines.size)
            if (itemHasBlankBetweenBlocks && children.size >= 2) {
                loose = true
            }
            items.add(RawListItem(children, taskChecked))
        }

        val listBlock: RawBlock =
            if (firstMarker.ordered) {
                RawBlock.OrderedList(
                    startNumber = firstMarker.startNumber,
                    delimiter = firstMarker.delimiter,
                    tight = !loose,
                    items = items,
                )
            } else {
                RawBlock.BulletList(
                    tight = !loose,
                    marker = firstMarker.delimiter,
                    items = items,
                )
            }
        return listBlock to i
    }

    private fun tryParseTable(
        lines: List<String>,
        start: Int,
        end: Int,
    ): Pair<RawBlock.Table, Int>? {
        val headerLine = lines[start]
        val delimLine = lines[start + 1]
        if ('|' !in headerLine || '|' !in delimLine) return null
        val headerCells = splitTableRow(headerLine)
        val alignments = parseTableDelimiterRow(delimLine) ?: return null
        if (headerCells.isEmpty() || headerCells.size != alignments.size) return null

        val colCount = headerCells.size
        val rows = ArrayList<List<String>>()
        var i = start + 2
        while (i < end) {
            val line = lines[i]
            if (isBlankLine(line)) break
            if (matchAtxHeading(line) != null ||
                isThematicBreak(line) ||
                isBlockQuoteLine(line) ||
                matchFenceOpen(line) != null ||
                (options.enableMath && isMathBlockOpen(line)) ||
                (options.enableDetails && isDetailsOpen(line)) ||
                matchListMarker(line, interruptingParagraph = true) != null
            ) {
                break
            }
            if ('|' !in line) break
            val cells = splitTableRow(line)
            val normalizedRow =
                List(colCount) { c -> if (c < cells.size) cells[c] else "" }
            rows.add(normalizedRow)
            i++
        }
        return RawBlock.Table(headerCells, alignments, rows) to i
    }

    private fun parseParagraphOrSetext(
        lines: List<String>,
        start: Int,
        end: Int,
    ): Pair<RawBlock, Int> {
        val paraLines = ArrayList<String>()
        // Per CommonMark §4.8, strip leading spaces/tabs on every line, preserving trailing spaces
        // on internal lines so two-space hard line breaks (`  \n`) survive into inline parsing.
        paraLines.add(lines[start].trimStart(' ', '\t'))
        var i = start + 1
        while (i < end) {
            val line = lines[i]
            if (isBlankLine(line)) break

            // Setext heading underline (=== or ---)
            val setextLevel = matchSetextUnderline(line)
            if (setextLevel != null) {
                return RawBlock.Heading(setextLevel, paraLines.joinToString("\n").trimEnd(' ', '\t')) to (i + 1)
            }

            // Interrupting blocks per CommonMark
            if (matchAtxHeading(line) != null ||
                isThematicBreak(line) ||
                isBlockQuoteLine(line) ||
                matchFenceOpen(line) != null ||
                (options.enableMath && isMathBlockOpen(line)) ||
                (options.enableDetails && isDetailsOpen(line)) ||
                matchListMarker(line, interruptingParagraph = true) != null ||
                (options.enableGfm && matchFootnoteDefinition(line) != null)
            ) {
                break
            }

            paraLines.add(line.trimStart(' ', '\t'))
            i++
        }
        return RawBlock.Paragraph(paraLines.joinToString("\n").trimEnd(' ', '\t')) to i
    }

    private fun tryParseLinkReferenceDefinition(lines: List<String>, start: Int, end: Int): Int {
        val firstLine = lines[start]
        val indent = leadingColumns(firstLine)
        if (indent > 3) return start
        val trimmed = firstLine.trimStart()
        if (!trimmed.startsWith('[')) return start
        // Footnotes start with `[^` when GFM is enabled
        if (options.enableGfm && trimmed.startsWith("[^")) return start

        // Assemble candidate span (may span lines for label or title)
        val joined = StringBuilder()
        var lineIdx = start
        while (lineIdx < end && lineIdx < start + 6) {
            if (lineIdx > start) {
                if (isBlankLine(lines[lineIdx])) break
                joined.append('\n')
            }
            joined.append(lines[lineIdx])
            lineIdx++
        }
        val text = joined.toString()
        var pos = 0
        while (pos < text.length && text[pos] == ' ') pos++
        if (pos >= text.length || text[pos] != '[') return start
        pos++
        val labelStart = pos
        while (pos < text.length) {
            val c = text[pos]
            if (c == '\\' && pos + 1 < text.length) {
                pos += 2
                continue
            }
            if (c == ']') break
            if (c == '[') return start
            pos++
        }
        if (pos >= text.length || text[pos] != ']') return start
        val rawLabel = text.substring(labelStart, pos)
        val normalizedLabel = HtmlEntities.normalizeReferenceLabel(rawLabel)
        if (normalizedLabel.isEmpty() || rawLabel.length > 999) return start
        pos++
        if (pos >= text.length || text[pos] != ':') return start
        pos++

        // Optional spaces/tabs and at most one newline before destination
        pos = skipSpacesTabsAndOneNewline(text, pos)
        if (pos >= text.length) return start

        // Destination
        val dest: String
        if (text[pos] == '<') {
            pos++
            val dStart = pos
            while (pos < text.length && text[pos] != '>' && text[pos] != '\n') {
                if (text[pos] == '\\' && pos + 1 < text.length) pos += 2 else pos++
            }
            if (pos >= text.length || text[pos] != '>') return start
            dest = HtmlEntities.unescapeString(text.substring(dStart, pos))
            pos++
        } else {
            val dStart = pos
            var parens = 0
            while (pos < text.length) {
                val c = text[pos]
                if (c == '\\' && pos + 1 < text.length && HtmlEntities.isAsciiPunctuation(text[pos + 1])) {
                    pos += 2
                    continue
                }
                if (c.isWhitespace() || c.code < 0x20) break
                if (c == '(') parens++
                else if (c == ')') {
                    if (parens == 0) break
                    parens--
                }
                pos++
            }
            if (pos == dStart) return start
            dest = HtmlEntities.unescapeString(text.substring(dStart, pos))
        }

        // Check end of destination line + optional title
        var afterDestPos = pos
        while (afterDestPos < text.length && (text[afterDestPos] == ' ' || text[afterDestPos] == '\t')) {
            afterDestPos++
        }
        val destEndsLine = afterDestPos >= text.length || text[afterDestPos] == '\n'

        // Try optional title
        val titleCandidatePos = skipSpacesTabsAndOneNewline(text, pos)
        var title: String? = null
        var consumedEnd = afterDestPos
        if (titleCandidatePos > pos && titleCandidatePos < text.length) {
            val q = text[titleCandidatePos]
            val closeQ =
                when (q) {
                    '"' -> '"'
                    '\'' -> '\''
                    '(' -> ')'
                    else -> null
                }
            if (closeQ != null) {
                var tp = titleCandidatePos + 1
                val tStart = tp
                var validTitle = false
                while (tp < text.length) {
                    val c = text[tp]
                    if (c == '\\' && tp + 1 < text.length) {
                        tp += 2
                        continue
                    }
                    if (c == closeQ) {
                        validTitle = true
                        break
                    }
                    tp++
                }
                if (validTitle) {
                    val parsedTitle = HtmlEntities.unescapeString(text.substring(tStart, tp))
                    var afterTitle = tp + 1
                    while (afterTitle < text.length && (text[afterTitle] == ' ' || text[afterTitle] == '\t')) {
                        afterTitle++
                    }
                    if (afterTitle >= text.length || text[afterTitle] == '\n') {
                        title = parsedTitle
                        consumedEnd = afterTitle
                    }
                }
            }
        }

        if (title == null && !destEndsLine) return start

        // First definition wins per CommonMark §4.7
        if (normalizedLabel !in linkReferences) {
            linkReferences[normalizedLabel] = LinkReferenceDefinition(normalizedLabel, dest, title)
        }
        val consumedLines = text.substring(0, consumedEnd).count { it == '\n' } + 1
        return start + consumedLines
    }

    private fun skipSpacesTabsAndOneNewline(text: String, start: Int): Int {
        var p = start
        while (p < text.length && (text[p] == ' ' || text[p] == '\t')) p++
        if (p < text.length && text[p] == '\n') {
            p++
            while (p < text.length && (text[p] == ' ' || text[p] == '\t')) p++
        }
        return p
    }

    private fun canLazyContinue(line: String): Boolean {
        if (isBlankLine(line)) return false
        if (matchAtxHeading(line) != null) return false
        if (isThematicBreak(line)) return false
        if (isBlockQuoteLine(line)) return false
        if (matchFenceOpen(line) != null) return false
        if (options.enableMath && isMathBlockOpen(line)) return false
        if (options.enableDetails && isDetailsOpen(line)) return false
        if (matchListMarker(line, interruptingParagraph = true) != null) return false
        return true
    }

    internal data class FenceOpen(
        val char: Char,
        val length: Int,
        val indent: Int,
        val info: String,
    )

    internal data class ListMarker(
        val ordered: Boolean,
        val startNumber: Int,
        val delimiter: Char,
        val contentIndent: Int,
        val rest: String,
    )

    companion object {
        fun normalizeInput(text: String): String {
            if (text.isEmpty()) return ""
            val needsNorm = '\r' in text || '\u0000' in text
            if (!needsNorm) return text
            val sb = StringBuilder(text.length)
            var i = 0
            val n = text.length
            while (i < n) {
                when (val c = text[i]) {
                    '\r' -> {
                        sb.append('\n')
                        if (i + 1 < n && text[i + 1] == '\n') i++
                    }
                    '\u0000' -> sb.append('\uFFFD')
                    else -> sb.append(c)
                }
                i++
            }
            return sb.toString()
        }

        fun splitLines(normalized: String): List<String> {
            if (normalized.isEmpty()) return emptyList()
            val trimmedEnd = if (normalized.endsWith('\n')) normalized.dropLast(1) else normalized
            if (trimmedEnd.isEmpty()) return listOf("")
            return trimmedEnd.split('\n')
        }

        fun isBlankLine(line: String): Boolean {
            for (ch in line) {
                if (ch != ' ' && ch != '\t') return false
            }
            return true
        }

        fun leadingColumns(line: String): Int {
            var cols = 0
            for (ch in line) {
                when (ch) {
                    ' ' -> cols++
                    '\t' -> cols += 4 - (cols % 4)
                    else -> return cols
                }
            }
            return cols
        }

        fun stripUpToColumns(line: String, maxColumns: Int): String {
            var cols = 0
            var idx = 0
            while (idx < line.length && cols < maxColumns) {
                when (line[idx]) {
                    ' ' -> {
                        cols++
                        idx++
                    }
                    '\t' -> {
                        val nextCols = cols + (4 - (cols % 4))
                        if (nextCols > maxColumns) {
                            val remainingSpaces = nextCols - maxColumns
                            return " ".repeat(remainingSpaces) + line.substring(idx + 1)
                        }
                        cols = nextCols
                        idx++
                    }
                    else -> break
                }
            }
            return line.substring(idx)
        }

        fun matchAtxHeading(line: String): Pair<Int, String>? {
            val indent = leadingColumns(line)
            if (indent > 3) return null
            val s = line.trimStart(' ', '\t')
            if (!s.startsWith('#')) return null
            var hashes = 0
            while (hashes < s.length && s[hashes] == '#') hashes++
            if (hashes !in 1..6) return null
            if (hashes < s.length && s[hashes] != ' ' && s[hashes] != '\t') return null
            var content = s.substring(hashes).trim(' ', '\t')
            // Optional closing sequence of `#` preceded by space/tab
            if (content.isNotEmpty() && content.endsWith('#')) {
                var end = content.length
                while (end > 0 && content[end - 1] == '#') end--
                if (end == 0) {
                    content = ""
                } else if (content[end - 1] == ' ' || content[end - 1] == '\t') {
                    content = content.substring(0, end).trimEnd(' ', '\t')
                }
            }
            return hashes to content
        }

        fun matchSetextUnderline(line: String): Int? {
            if (leadingColumns(line) > 3) return null
            val s = line.trim(' ', '\t')
            if (s.isEmpty()) return null
            val ch = s[0]
            if (ch != '=' && ch != '-') return null
            if (!s.all { it == ch }) return null
            return if (ch == '=') 1 else 2
        }

        fun isThematicBreak(line: String): Boolean {
            if (leadingColumns(line) > 3) return false
            val s = line.trim(' ', '\t')
            if (s.length < 3) return false
            val ch = s[0]
            if (ch != '-' && ch != '*' && ch != '_') return false
            var count = 0
            for (c in s) {
                when (c) {
                    ch -> count++
                    ' ', '\t' -> Unit
                    else -> return false
                }
            }
            return count >= 3
        }

        fun matchFenceOpen(line: String): FenceOpen? {
            val indent = leadingColumns(line)
            if (indent > 3) return null
            val s = line.trimStart(' ', '\t')
            if (s.length < 3) return null
            val ch = s[0]
            if (ch != '`' && ch != '~') return null
            var len = 0
            while (len < s.length && s[len] == ch) len++
            if (len < 3) return null
            val infoRaw = s.substring(len).trim(' ', '\t')
            if (ch == '`' && '`' in infoRaw) return null
            val info = HtmlEntities.unescapeString(infoRaw)
            return FenceOpen(ch, len, indent, info)
        }

        fun isFenceClose(line: String, char: Char, minLen: Int): Boolean {
            if (leadingColumns(line) > 3) return false
            val s = line.trim(' ', '\t')
            if (s.length < minLen) return false
            return s.all { it == char }
        }

        fun isMathBlockOpen(line: String): Boolean {
            if (leadingColumns(line) > 3) return false
            val s = line.trim(' ', '\t')
            return s.startsWith("$$")
        }

        fun isDetailsOpen(line: String): Boolean {
            if (leadingColumns(line) > 3) return false
            val s = line.trimStart(' ', '\t')
            return s.startsWith("<details>", ignoreCase = true) ||
                s.startsWith("<details ", ignoreCase = true)
        }

        fun isBlockQuoteLine(line: String): Boolean {
            if (leadingColumns(line) > 3) return false
            return line.trimStart(' ', '\t').startsWith('>')
        }

        fun stripBlockQuotePrefix(line: String): String? {
            if (leadingColumns(line) > 3) return null
            var idx = 0
            while (idx < line.length && (line[idx] == ' ' || line[idx] == '\t')) idx++
            if (idx >= line.length || line[idx] != '>') return null
            idx++
            if (idx < line.length && line[idx] == ' ') idx++
            return line.substring(idx)
        }

        fun matchFootnoteDefinition(line: String): Pair<String, String>? {
            if (leadingColumns(line) > 3) return null
            val s = line.trimStart(' ', '\t')
            if (!s.startsWith("[^")) return null
            val close = s.indexOf("]:", 2)
            if (close <= 2) return null
            val label = s.substring(2, close)
            if (label.any { it.isWhitespace() || it == '[' || it == ']' }) return null
            val rest = s.substring(close + 2).trimStart(' ', '\t')
            return label to rest
        }

        fun matchListMarker(line: String, interruptingParagraph: Boolean): ListMarker? {
            val indent = leadingColumns(line)
            if (indent > 3) return null
            val s = stripUpToColumns(line, indent)
            if (s.isEmpty()) return null

            // Bullet marker: `-`, `*`, `+`
            val c0 = s[0]
            if (c0 == '-' || c0 == '*' || c0 == '+') {
                if (s.length == 1) {
                    if (interruptingParagraph) return null
                    return ListMarker(false, 1, c0, indent + 2, "")
                }
                if (s[1] != ' ' && s[1] != '\t') return null
                val afterMarker = s.substring(1)
                val spacesAfter = leadingColumns(afterMarker)
                val blankAfter = isBlankLine(afterMarker)
                if (interruptingParagraph && blankAfter) return null
                val effectiveSpace = if (blankAfter || spacesAfter > 4) 1 else spacesAfter
                val rest = stripUpToColumns(afterMarker, effectiveSpace)
                return ListMarker(false, 1, c0, indent + 1 + effectiveSpace, rest)
            }

            // Ordered marker: 1..9 digits + `.` or `)`
            var digits = 0
            while (digits < s.length && digits < 9 && s[digits].isDigit()) digits++
            if (digits == 0 || digits >= s.length) return null
            val delim = s[digits]
            if (delim != '.' && delim != ')') return null
            val number = s.substring(0, digits).toIntOrNull() ?: return null
            if (interruptingParagraph && number != 1) return null
            val afterPos = digits + 1
            if (afterPos == s.length) {
                if (interruptingParagraph) return null
                return ListMarker(true, number, delim, indent + afterPos + 1, "")
            }
            if (s[afterPos] != ' ' && s[afterPos] != '\t') return null
            val afterMarker = s.substring(afterPos)
            val spacesAfter = leadingColumns(afterMarker)
            val blankAfter = isBlankLine(afterMarker)
            if (interruptingParagraph && blankAfter) return null
            val effectiveSpace = if (blankAfter || spacesAfter > 4) 1 else spacesAfter
            val rest = stripUpToColumns(afterMarker, effectiveSpace)
            return ListMarker(true, number, delim, indent + afterPos + effectiveSpace, rest)
        }

        fun markersMatch(a: ListMarker, b: ListMarker): Boolean =
            a.ordered == b.ordered && a.delimiter == b.delimiter

        fun matchTaskCheckbox(text: String): Pair<Boolean, String>? {
            if (text.length < 3) return null
            if (text[0] != '[' || text[2] != ']') return null
            val checked =
                when (text[1]) {
                    ' ' -> false
                    'x', 'X' -> true
                    else -> return null
                }
            if (text.length == 3) return checked to ""
            if (text[3] != ' ' && text[3] != '\t') return null
            return checked to text.substring(4)
        }

        fun splitTableRow(line: String): List<String> {
            val trimmed = line.trim()
            var start = 0
            var end = trimmed.length
            if (start < end && trimmed[start] == '|') start++
            if (end > start && trimmed[end - 1] == '|' && (end - 2 < start || trimmed[end - 2] != '\\')) {
                end--
            }
            val cells = ArrayList<String>()
            val current = StringBuilder()
            var i = start
            var inCode = false
            while (i < end) {
                val c = trimmed[i]
                if (c == '\\' && i + 1 < end && trimmed[i + 1] == '|') {
                    current.append('|')
                    i += 2
                    continue
                }
                if (c == '`') {
                    inCode = !inCode
                    current.append(c)
                    i++
                    continue
                }
                if (c == '|' && !inCode) {
                    cells.add(current.toString().trim())
                    current.setLength(0)
                    i++
                    continue
                }
                current.append(c)
                i++
            }
            cells.add(current.toString().trim())
            return cells
        }

        fun parseTableDelimiterRow(line: String): List<TableAlignment>? {
            val cells = splitTableRow(line)
            if (cells.isEmpty()) return null
            val alignments = ArrayList<TableAlignment>(cells.size)
            for (cell in cells) {
                if (cell.isEmpty()) return null
                val leftColon = cell.startsWith(':')
                val rightColon = cell.endsWith(':') && cell.length >= 2
                val innerStart = if (leftColon) 1 else 0
                val innerEnd = if (rightColon) cell.length - 1 else cell.length
                if (innerEnd <= innerStart) return null
                for (k in innerStart until innerEnd) {
                    if (cell[k] != '-') return null
                }
                alignments.add(
                    when {
                        leftColon && rightColon -> TableAlignment.Center
                        leftColon -> TableAlignment.Left
                        rightColon -> TableAlignment.Right
                        else -> TableAlignment.None
                    }
                )
            }
            return alignments
        }
    }
}
