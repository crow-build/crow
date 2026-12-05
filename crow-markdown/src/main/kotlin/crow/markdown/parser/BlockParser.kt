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
        val lines = splitLines(normalized).map { SourceLine(it) }
        return parseLines(lines, 0, lines.size, depth = 0)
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

    private data class ParsedBlockList(
        val blocks: List<RawBlock>,
        val hasBlankBetweenDirectBlocks: Boolean,
        val endsWithBlankAfterBlock: Boolean,
    )

    private fun parseLines(lines: List<SourceLine>, start: Int, end: Int, depth: Int): List<RawBlock> =
        parseLinesWithBlankTracking(lines, start, end, depth).blocks

    private fun parseLinesWithBlankTracking(
        lines: List<SourceLine>,
        start: Int,
        end: Int,
        depth: Int,
    ): ParsedBlockList {
        if (start >= end) return ParsedBlockList(emptyList(), false, false)
        if (depth >= MAX_BLOCK_DEPTH) {
            val text =
                lines
                    .subList(start, end)
                    .map { it.text.trimStart(' ', '\t') }
                    .filter { it.isNotEmpty() }
                    .joinToString("\n")
                    .trimEnd(' ', '\t')
            val out = if (text.isEmpty()) emptyList() else listOf(RawBlock.Paragraph(text))
            return ParsedBlockList(out, false, false)
        }

        val blocks = ArrayList<RawBlock>()
        var sawBlankSinceLastBlock = false
        var hasBlankBetweenDirectBlocks = false
        var i = start

        fun recordBlocks(newBlocks: List<RawBlock>) {
            if (newBlocks.isEmpty()) return
            if (blocks.isNotEmpty() && sawBlankSinceLastBlock) {
                hasBlankBetweenDirectBlocks = true
            }
            sawBlankSinceLastBlock = false
            blocks.addAll(newBlocks)
        }

        fun recordBlock(newBlock: RawBlock) {
            if (blocks.isNotEmpty() && sawBlankSinceLastBlock) {
                hasBlankBetweenDirectBlocks = true
            }
            sawBlankSinceLastBlock = false
            blocks.add(newBlock)
        }

        while (i < end) {
            val sl = lines[i]
            val line = sl.text
            val colOff = sl.colOffset
            if (isBlankLine(line)) {
                if (blocks.isNotEmpty()) {
                    sawBlankSinceLastBlock = true
                }
                i++
                continue
            }

            // 1. Indented code block (4+ columns, not interrupting a paragraph)
            if (leadingColumns(line, colOff) >= 4) {
                val (codeBlock, nextIdx) = parseIndentedCodeBlock(lines, i, end)
                recordBlock(codeBlock)
                i = nextIdx
                continue
            }

            // 2. Fenced code block (``` or ~~~, including Mermaid)
            val fence = matchFenceOpen(line, colOff)
            if (fence != null) {
                val (block, nextIdx) = parseFencedCodeBlock(lines, i, end, fence)
                recordBlock(block)
                i = nextIdx
                continue
            }

            // 3. Block math ($$...$$)
            if (options.enableMath && isMathBlockOpen(line, colOff)) {
                val (mathBlocks, nextIdx) = parseMathBlock(lines, i, end)
                recordBlocks(mathBlocks)
                i = nextIdx
                continue
            }

            // 4. Collapsible <details> section
            if (options.enableDetails && isDetailsOpen(line, colOff)) {
                val (detailsBlocks, nextIdx) = parseDetailsBlock(lines, i, end, depth)
                recordBlocks(detailsBlocks)
                i = nextIdx
                continue
            }

            // 5. ATX Heading
            val atx = matchAtxHeading(line, colOff)
            if (atx != null) {
                recordBlock(RawBlock.Heading(atx.first, atx.second))
                i++
                continue
            }

            // 6. Thematic Break (---, ***, ___)
            if (isThematicBreak(line, colOff)) {
                recordBlock(RawBlock.ThematicBreak)
                i++
                continue
            }

            // 7. Blockquote
            if (isBlockQuoteLine(line, colOff)) {
                val (quote, nextIdx) = parseBlockQuote(lines, i, end, depth)
                recordBlock(quote)
                i = nextIdx
                continue
            }

            // 8. GFM Footnote definition (`[^label]: ...`)
            if (options.enableGfm) {
                val fnMatch = matchFootnoteDefinition(line, colOff)
                if (fnMatch != null) {
                    val (fnBlock, nextIdx) = parseFootnoteDefinition(lines, i, end, fnMatch, depth)
                    recordBlock(fnBlock)
                    i = nextIdx
                    continue
                }
            }

            // 9. Link reference definition (`[label]: dest "title"`) — does NOT reset blank tracking
            val refNext = tryParseLinkReferenceDefinition(lines, i, end)
            if (refNext > i) {
                i = refNext
                continue
            }

            // 10. List (Bullet or Ordered)
            val listMarker = matchListMarker(line, interruptingParagraph = false, startCol = colOff)
            if (listMarker != null) {
                val (listBlock, nextIdx) = parseList(lines, i, end, listMarker, depth)
                recordBlock(listBlock)
                i = nextIdx
                continue
            }

            // 11. GFM Table (header row + alignment delimiter row)
            if (options.enableGfm && i + 1 < end) {
                val table = tryParseTable(lines, i, end)
                if (table != null) {
                    recordBlock(table.first)
                    i = table.second
                    continue
                }
            }

            // 12. Paragraph (or Setext heading if underlined by === or ---)
            val (paraOrHeading, nextIdx) = parseParagraphOrSetext(lines, i, end)
            recordBlock(paraOrHeading)
            i = nextIdx
        }

        return ParsedBlockList(
            blocks = blocks,
            hasBlankBetweenDirectBlocks = hasBlankBetweenDirectBlocks,
            endsWithBlankAfterBlock = sawBlankSinceLastBlock,
        )
    }

    private fun parseIndentedCodeBlock(
        lines: List<SourceLine>,
        start: Int,
        end: Int,
    ): Pair<RawBlock.CodeBlock, Int> {
        val raw = ArrayList<String>()
        var i = start
        var lastNonBlankSourceIdx = start - 1
        while (i < end) {
            val sl = lines[i]
            val line = sl.text
            if (isBlankLine(line)) {
                raw.add(stripUpToColumns(line, 4, sl.colOffset))
                i++
            } else if (leadingColumns(line, sl.colOffset) >= 4) {
                raw.add(stripUpToColumns(line, 4, sl.colOffset))
                lastNonBlankSourceIdx = i
                i++
            } else {
                break
            }
        }
        var lastNonBlank = raw.lastIndex
        while (lastNonBlank >= 0 && isBlankLine(raw[lastNonBlank])) lastNonBlank--
        val body =
            if (lastNonBlank < 0) ""
            else raw.subList(0, lastNonBlank + 1).joinToString("\n")
        // Leave trailing blank lines unconsumed so enclosing list items accurately detect blank
        // lines between direct child blocks per CommonMark §5.3.
        val nextIdx = if (lastNonBlankSourceIdx >= start) lastNonBlankSourceIdx + 1 else i
        return RawBlock.CodeBlock(
            code = body,
            language = null,
            info = null,
            isFenced = false,
            isClosed = true,
        ) to nextIdx
    }

    private fun parseFencedCodeBlock(
        lines: List<SourceLine>,
        start: Int,
        end: Int,
        fence: FenceOpen,
    ): Pair<RawBlock, Int> {
        val codeLines = ArrayList<String>()
        var i = start + 1
        var closed = false
        while (i < end) {
            val sl = lines[i]
            if (isFenceClose(sl.text, fence.char, fence.length, sl.colOffset)) {
                closed = true
                i++
                break
            }
            codeLines.add(stripUpToColumns(sl.text, fence.indent, sl.colOffset))
            i++
        }
        return fencedBlock(fence, codeLines.joinToString("\n"), closed) to i
    }

    /**
     * The raw block for a fenced code block opened by [fence] holding [code]: a Mermaid diagram
     * when Mermaid is enabled and the info string says so, a code block otherwise. Shared with
     * [IncrementalMarkdownParser]'s open-fence fast path so both build the exact same block.
     */
    internal fun fencedBlock(fence: FenceOpen, code: String, closed: Boolean): RawBlock {
        val info = fence.info.ifEmpty { null }
        val lang = info?.substringBefore(' ')?.ifEmpty { null }
        return if (options.enableMermaid && lang.equals("mermaid", ignoreCase = true)) {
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
    }

    /** One line of a top-level fenced code block's content, as [parseFencedCodeBlock] stores it. */
    internal fun fenceContentLine(line: String, fence: FenceOpen): String =
        stripUpToColumns(normalizeInput(line), fence.indent, 0)

    private fun parseMathBlock(
        lines: List<SourceLine>,
        start: Int,
        end: Int,
    ): Pair<List<RawBlock>, Int> {
        val firstTrimmed = lines[start].text.trim()
        // Single-line `$$ expr $$` (optionally followed by trailing prose on the same line)
        val closeIdx = firstTrimmed.indexOf("$$", startIndex = 2)
        if (closeIdx >= 2) {
            val expr = firstTrimmed.substring(2, closeIdx).trim()
            val trailing = firstTrimmed.substring(closeIdx + 2).trim()
            val out = ArrayList<RawBlock>(2)
            out.add(RawBlock.MathBlock(latex = expr, isClosed = true))
            if (trailing.isNotEmpty()) {
                out.add(RawBlock.Paragraph(trailing))
            }
            return out to (start + 1)
        }

        // Multi-line `$$` block (opener line contains only `$$` + optional whitespace)
        val body = ArrayList<String>()
        var i = start + 1
        var closed = false
        while (i < end) {
            val line = lines[i].text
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
        return listOf(RawBlock.MathBlock(latex = body.joinToString("\n").trim(), isClosed = closed)) to i
    }

    private fun parseDetailsBlock(
        lines: List<SourceLine>,
        start: Int,
        end: Int,
        depth: Int,
    ): Pair<List<RawBlock>, Int> {
        val openLine = lines[start].text
        val firstTagStart = findDetailsOpenTagIndex(openLine, 0).coerceAtLeast(0)
        val openTagEnd = openLine.indexOf('>', firstTagStart)
        val openTag =
            if (openTagEnd >= 0) openLine.substring(firstTagStart, openTagEnd + 1) else openLine.trim()
        val openByDefault = Regex("""\bopen\b""", RegexOption.IGNORE_CASE).containsMatchIn(openTag)

        val collected = ArrayList<String>()
        var tagDepth = 1
        var closed = false
        var trailingAfterClose: String? = null
        var innerFence: FenceOpen? = null

        // Scan remainder of opening line for any nested `<details>` or `</details>` tags
        if (openTagEnd >= 0 && openTagEnd + 1 < openLine.length) {
            val scan = scanDetailsTags(openLine, openTagEnd + 1, tagDepth)
            tagDepth = scan.endDepth
            if (scan.closedAtIndex >= 0) {
                val before = openLine.substring(openTagEnd + 1, scan.closeTagStartIndex)
                if (before.isNotBlank()) collected.add(before)
                trailingAfterClose = openLine.substring(scan.closedAtIndex).trim().ifEmpty { null }
                closed = true
            } else {
                collected.add(openLine.substring(openTagEnd + 1))
            }
        }

        var i = start + 1
        while (i < end && !closed) {
            val line = lines[i].text
            val fence = innerFence
            if (fence != null) {
                if (isFenceClose(line, fence.char, fence.length)) {
                    innerFence = null
                }
                collected.add(line)
                i++
                continue
            }
            val maybeFence = matchFenceOpen(line)
            if (maybeFence != null) {
                innerFence = maybeFence
                collected.add(line)
                i++
                continue
            }

            val scan = scanDetailsTags(line, 0, tagDepth)
            tagDepth = scan.endDepth
            if (scan.closedAtIndex >= 0) {
                val before = line.substring(0, scan.closeTagStartIndex)
                if (before.isNotBlank()) collected.add(before)
                trailingAfterClose = line.substring(scan.closedAtIndex).trim().ifEmpty { null }
                closed = true
                i++
                break
            } else {
                collected.add(line)
                i++
            }
        }

        // Extract optional `<summary>...</summary>`
        var summaryText = "Details"
        val bodyLines = ArrayList<SourceLine>()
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
                        if (tail.isNotBlank()) bodyLines.add(SourceLine(tail))
                        extractedSummary = true
                        idx++
                        continue
                    } else {
                        val sb = StringBuilder(afterOpen)
                        idx++
                        while (idx < collected.size) {
                            val nextL = collected[idx]
                            val closeEnd = nextL.indexOf("</summary>", ignoreCase = true)
                            if (closeEnd >= 0) {
                                sb.append(' ').append(nextL.substring(0, closeEnd))
                                val tail = nextL.substring(closeEnd + 10)
                                if (tail.isNotBlank()) bodyLines.add(SourceLine(tail))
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
            bodyLines.add(SourceLine(l))
            idx++
        }

        val childBlocks = parseLines(bodyLines, 0, bodyLines.size, depth + 1)
        val out = ArrayList<RawBlock>(2)
        out.add(
            RawBlock.DetailsBlock(
                summaryText = summaryText,
                children = childBlocks,
                openByDefault = openByDefault,
                isClosed = closed,
            )
        )
        if (trailingAfterClose != null) {
            out.add(RawBlock.Paragraph(trailingAfterClose))
        }
        return out to i
    }

    private fun parseBlockQuote(
        lines: List<SourceLine>,
        start: Int,
        end: Int,
        depth: Int,
    ): Pair<RawBlock.BlockQuote, Int> {
        val innerLines = ArrayList<SourceLine>()
        var i = start
        while (i < end) {
            val sl = lines[i]
            val stripped = stripBlockQuotePrefix(sl)
            if (stripped != null) {
                innerLines.add(stripped)
                i++
            } else if (!isBlankLine(sl.text) &&
                innerLines.isNotEmpty() &&
                canLazyContinue(sl) &&
                endsWithOpenParagraph(innerLines)
            ) {
                innerLines.add(sl.copy(isLazy = true))
                i++
            } else {
                break
            }
        }
        val children = parseLines(innerLines, 0, innerLines.size, depth + 1)
        return RawBlock.BlockQuote(children) to i
    }

    /**
     * Returns `true` iff the collected inner lines of a container currently end inside an open
     * paragraph (so a following non-prefixed line may lazily continue it per CommonMark §5.1).
     */
    private fun endsWithOpenParagraph(innerLines: List<SourceLine>): Boolean {
        var openFence: FenceOpen? = null
        var inParagraph = false
        for (rawLine in innerLines) {
            var cur = rawLine
            // Unwrap nested blockquote prefixes when inspecting the active leaf block.
            while (openFence == null) {
                val unwrapped = stripBlockQuotePrefix(cur) ?: break
                cur = unwrapped
            }
            val text = cur.text
            val colOff = cur.colOffset
            val fence = openFence
            if (fence != null) {
                if (isFenceClose(text, fence.char, fence.length, colOff)) {
                    openFence = null
                }
                inParagraph = false
                continue
            }
            if (isBlankLine(text)) {
                inParagraph = false
                continue
            }
            if (cur.isLazy) {
                inParagraph = true
                continue
            }
            if (!inParagraph) {
                if (leadingColumns(text, colOff) >= 4) {
                    inParagraph = false
                    continue
                }
                val maybeFence = matchFenceOpen(text, colOff)
                if (maybeFence != null) {
                    openFence = maybeFence
                    inParagraph = false
                    continue
                }
                if (matchAtxHeading(text, colOff) != null || isThematicBreak(text, colOff)) {
                    inParagraph = false
                    continue
                }
                val lm = matchListMarker(text, interruptingParagraph = false, startCol = colOff)
                if (lm != null) {
                    // Unwrap nested list item first line to see if it opens a paragraph
                    var rest = SourceLine(lm.rest, lm.restColOffset)
                    while (true) {
                        val bq = stripBlockQuotePrefix(rest)
                        if (bq != null) {
                            rest = bq
                            continue
                        }
                        if (isThematicBreak(rest.text, rest.colOffset)) {
                            inParagraph = false
                            break
                        }
                        val nestedLm = matchListMarker(rest.text, interruptingParagraph = false, startCol = rest.colOffset)
                        if (nestedLm != null) {
                            rest = SourceLine(nestedLm.rest, nestedLm.restColOffset)
                            continue
                        }
                        inParagraph =
                            !isBlankLine(rest.text) &&
                                leadingColumns(rest.text, rest.colOffset) < 4 &&
                                matchFenceOpen(rest.text, rest.colOffset) == null &&
                                matchAtxHeading(rest.text, rest.colOffset) == null
                        break
                    }
                    continue
                }
                inParagraph = true
            } else {
                // Currently inside a paragraph: check whether this line closes or interrupts it
                if (matchSetextUnderline(text, colOff) != null ||
                    matchAtxHeading(text, colOff) != null ||
                    isThematicBreak(text, colOff)
                ) {
                    inParagraph = false
                    continue
                }
                val maybeFence = matchFenceOpen(text, colOff)
                if (maybeFence != null) {
                    openFence = maybeFence
                    inParagraph = false
                    continue
                }
                val lm = matchListMarker(text, interruptingParagraph = true, startCol = colOff)
                if (lm != null) {
                    inParagraph =
                        !isBlankLine(lm.rest) &&
                            leadingColumns(lm.rest, lm.restColOffset) < 4 &&
                            matchFenceOpen(lm.rest, lm.restColOffset) == null &&
                            matchAtxHeading(lm.rest, lm.restColOffset) == null &&
                            !isThematicBreak(lm.rest, lm.restColOffset)
                    continue
                }
                inParagraph = true
            }
        }
        return inParagraph
    }

    private fun parseFootnoteDefinition(
        lines: List<SourceLine>,
        start: Int,
        end: Int,
        match: Pair<String, String>,
        depth: Int,
    ): Pair<RawBlock.FootnoteDefinitionBlock, Int> {
        val (label, firstLineRest) = match
        val bodyLines = ArrayList<SourceLine>()
        if (firstLineRest.isNotEmpty()) bodyLines.add(SourceLine(firstLineRest))
        var i = start + 1
        while (i < end) {
            val sl = lines[i]
            val line = sl.text
            if (isBlankLine(line)) {
                var peek = i + 1
                while (peek < end && isBlankLine(lines[peek].text)) peek++
                if (peek < end && leadingColumns(lines[peek].text, lines[peek].colOffset) >= 2) {
                    bodyLines.add(SourceLine(""))
                    i++
                } else {
                    break
                }
            } else if (leadingColumns(line, sl.colOffset) >= 2) {
                bodyLines.add(stripSourceLineColumns(sl, 4))
                i++
            } else {
                break
            }
        }
        val existing = footnotes[label]
        val index = existing?.index ?: (footnotes.size + 1)
        val children = parseLines(bodyLines, 0, bodyLines.size, depth + 1)
        if (label !in footnotes) {
            footnotes[label] = FootnoteDefinition(label, index, emptyList())
        }
        return RawBlock.FootnoteDefinitionBlock(label, index, children) to i
    }

    private fun parseList(
        lines: List<SourceLine>,
        start: Int,
        end: Int,
        firstMarker: ListMarker,
        depth: Int,
    ): Pair<RawBlock, Int> {
        val items = ArrayList<RawListItem>()
        var i = start
        var loose = false
        var prevItemEndedWithBlank = false

        while (i < end) {
            var blankCount = 0
            var scan = i
            while (scan < end && isBlankLine(lines[scan].text)) {
                blankCount++
                scan++
            }
            if (scan >= end) {
                break
            }
            // Per CommonMark §4.1, thematic breaks take precedence over list items (e.g. `* * *`).
            if (isThematicBreak(lines[scan].text, lines[scan].colOffset)) {
                break
            }
            val nextMarker =
                matchListMarker(lines[scan].text, interruptingParagraph = false, startCol = lines[scan].colOffset)
            if (nextMarker == null || !markersMatch(firstMarker, nextMarker)) {
                break
            }
            if ((blankCount > 0 || prevItemEndedWithBlank) && items.isNotEmpty()) {
                loose = true
            }
            i = scan

            val itemLines = ArrayList<SourceLine>()
            var firstContent = nextMarker.rest
            var firstColOffset = nextMarker.restColOffset
            var taskChecked: Boolean? = null
            if (options.enableGfm && !firstMarker.ordered) {
                val task = matchTaskCheckbox(firstContent)
                if (task != null) {
                    taskChecked = task.first
                    firstContent = task.second
                    firstColOffset = 0
                }
            }
            val firstLineBlank = isBlankLine(firstContent)
            itemLines.add(SourceLine(firstContent, firstColOffset))
            val contentIndent = nextMarker.contentIndent
            i++

            // Per CommonMark §5.2 rule 3, a list item can begin with at most one blank line:
            // if the first line is blank and the immediately following line is also blank, the
            // list item is empty and ends here.
            val emptyItemEndedByBlank = firstLineBlank && i < end && isBlankLine(lines[i].text)

            while (!emptyItemEndedByBlank && i < end) {
                val sl = lines[i]
                val line = sl.text
                if (isBlankLine(line)) {
                    var peek = i + 1
                    while (peek < end && isBlankLine(lines[peek].text)) peek++
                    if (peek < end && leadingColumns(lines[peek].text, lines[peek].colOffset) >= contentIndent) {
                        itemLines.add(SourceLine(""))
                        i++
                        continue
                    }
                    break
                }
                val col = leadingColumns(line, sl.colOffset)
                if (col >= contentIndent) {
                    itemLines.add(stripSourceLineColumns(sl, contentIndent))
                    i++
                } else {
                    if (matchListMarker(line, interruptingParagraph = false, startCol = sl.colOffset) != null ||
                        !canLazyContinue(sl) ||
                        !endsWithOpenParagraph(itemLines)
                    ) {
                        break
                    }
                    itemLines.add(SourceLine(line.trimStart(' ', '\t'), colOffset = 0, isLazy = true))
                    i++
                }
            }

            val parsed = parseLinesWithBlankTracking(itemLines, 0, itemLines.size, depth + 1)
            if (parsed.hasBlankBetweenDirectBlocks) {
                loose = true
            }
            prevItemEndedWithBlank = parsed.endsWithBlankAfterBlock
            items.add(RawListItem(parsed.blocks, taskChecked))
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
        lines: List<SourceLine>,
        start: Int,
        end: Int,
    ): Pair<RawBlock.Table, Int>? {
        val headerLine = lines[start].text
        val delimLine = lines[start + 1].text
        if ('|' !in headerLine || '|' !in delimLine) return null
        val headerCells = splitTableRow(headerLine)
        val alignments = parseTableDelimiterRow(delimLine) ?: return null
        if (headerCells.isEmpty() || headerCells.size != alignments.size) return null

        val colCount = headerCells.size
        val rows = ArrayList<List<String>>()
        var i = start + 2
        while (i < end) {
            val sl = lines[i]
            val line = sl.text
            val colOff = sl.colOffset
            if (isBlankLine(line)) break
            if (matchAtxHeading(line, colOff) != null ||
                isThematicBreak(line, colOff) ||
                isBlockQuoteLine(line, colOff) ||
                matchFenceOpen(line, colOff) != null ||
                (options.enableMath && isMathBlockOpen(line, colOff)) ||
                (options.enableDetails && isDetailsOpen(line, colOff)) ||
                matchListMarker(line, interruptingParagraph = true, startCol = colOff) != null
            ) {
                break
            }
            val cells = splitTableRow(line)
            val normalizedRow =
                List(colCount) { c -> if (c < cells.size) cells[c] else "" }
            rows.add(normalizedRow)
            i++
        }
        return RawBlock.Table(headerCells, alignments, rows) to i
    }

    private fun parseParagraphOrSetext(
        lines: List<SourceLine>,
        start: Int,
        end: Int,
    ): Pair<RawBlock, Int> {
        val paraLines = ArrayList<String>()
        // Per CommonMark §4.8, strip leading spaces/tabs on every line, preserving trailing spaces
        // on internal lines so two-space hard line breaks (`  \n`) survive into inline parsing.
        paraLines.add(lines[start].text.trimStart(' ', '\t'))
        var i = start + 1
        while (i < end) {
            val sl = lines[i]
            val line = sl.text
            val colOff = sl.colOffset
            if (isBlankLine(line)) break

            // Per CommonMark §4.3 & §5.1, a lazy continuation line cannot be a setext heading
            // underline or start a nested block; it always continues the open paragraph verbatim.
            if (sl.isLazy) {
                paraLines.add(line.trimStart(' ', '\t'))
                i++
                continue
            }

            // Setext heading underline (=== or ---)
            val setextLevel = matchSetextUnderline(line, colOff)
            if (setextLevel != null) {
                return RawBlock.Heading(setextLevel, paraLines.joinToString("\n").trimEnd(' ', '\t')) to (i + 1)
            }

            // Interrupting blocks per CommonMark
            if (matchAtxHeading(line, colOff) != null ||
                isThematicBreak(line, colOff) ||
                isBlockQuoteLine(line, colOff) ||
                matchFenceOpen(line, colOff) != null ||
                (options.enableMath && isMathBlockOpen(line, colOff)) ||
                (options.enableDetails && isDetailsOpen(line, colOff)) ||
                matchListMarker(line, interruptingParagraph = true, startCol = colOff) != null ||
                (options.enableGfm && matchFootnoteDefinition(line, colOff) != null)
            ) {
                break
            }

            paraLines.add(line.trimStart(' ', '\t'))
            i++
        }
        return RawBlock.Paragraph(paraLines.joinToString("\n").trimEnd(' ', '\t')) to i
    }

    private fun tryParseLinkReferenceDefinition(lines: List<SourceLine>, start: Int, end: Int): Int {
        val firstLine = lines[start].text
        val indent = leadingColumns(firstLine, lines[start].colOffset)
        if (indent > 3) return start
        val trimmed = firstLine.trimStart()
        if (!trimmed.startsWith('[')) return start
        if (options.enableGfm && trimmed.startsWith("[^")) return start

        val joined = StringBuilder()
        var lineIdx = start
        while (lineIdx < end && lineIdx < start + LINK_REF_MAX_LINES) {
            if (lineIdx > start) {
                if (isBlankLine(lines[lineIdx].text)) break
                joined.append('\n')
            }
            joined.append(lines[lineIdx].text)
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

        pos = skipSpacesTabsAndOneNewline(text, pos)
        if (pos >= text.length) return start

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
                if (c.code <= 0x20 || c.code == 0x7F) break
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

        var afterDestPos = pos
        while (afterDestPos < text.length && (text[afterDestPos] == ' ' || text[afterDestPos] == '\t')) {
            afterDestPos++
        }
        val destEndsLine = afterDestPos >= text.length || text[afterDestPos] == '\n'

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

    private fun canLazyContinue(sl: SourceLine): Boolean {
        val line = sl.text
        val colOff = sl.colOffset
        if (isBlankLine(line)) return false
        if (matchAtxHeading(line, colOff) != null) return false
        if (isThematicBreak(line, colOff)) return false
        if (isBlockQuoteLine(line, colOff)) return false
        if (matchFenceOpen(line, colOff) != null) return false
        if (options.enableMath && isMathBlockOpen(line, colOff)) return false
        if (options.enableDetails && isDetailsOpen(line, colOff)) return false
        if (matchListMarker(line, interruptingParagraph = true, startCol = colOff) != null) return false
        return true
    }

    internal data class SourceLine(
        val text: String,
        val colOffset: Int = 0,
        val isLazy: Boolean = false,
    )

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
        val restColOffset: Int = 0,
    )

    internal data class DetailsTagScan(
        val endDepth: Int,
        val closeTagStartIndex: Int,
        val closedAtIndex: Int,
    )

    companion object {
        internal const val MAX_BLOCK_DEPTH: Int = 32
        internal const val LINK_REF_MAX_LINES: Int = 6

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

        fun leadingColumns(line: String, startCol: Int = 0): Int {
            var col = startCol
            for (ch in line) {
                when (ch) {
                    ' ' -> col++
                    '\t' -> col += 4 - (col % 4)
                    else -> return col - startCol
                }
            }
            return col - startCol
        }

        fun stripUpToColumns(line: String, maxColumns: Int, startCol: Int = 0): String {
            if (maxColumns <= 0) return line
            var col = startCol
            val target = startCol + maxColumns
            var idx = 0
            while (idx < line.length && col < target) {
                when (line[idx]) {
                    ' ' -> {
                        col++
                        idx++
                    }
                    '\t' -> {
                        val nextCol = col + (4 - (col % 4))
                        if (nextCol > target) {
                            val remainingSpaces = nextCol - target
                            return " ".repeat(remainingSpaces) + line.substring(idx + 1)
                        }
                        col = nextCol
                        idx++
                    }
                    else -> break
                }
            }
            return line.substring(idx)
        }

        internal fun stripSourceLineColumns(sl: SourceLine, maxColumns: Int): SourceLine {
            if (maxColumns <= 0) return sl
            val line = sl.text
            var col = sl.colOffset
            val target = sl.colOffset + maxColumns
            var idx = 0
            while (idx < line.length && col < target) {
                when (line[idx]) {
                    ' ' -> {
                        col++
                        idx++
                    }
                    '\t' -> {
                        val nextCol = col + (4 - (col % 4))
                        if (nextCol > target) {
                            val remainingSpaces = nextCol - target
                            return SourceLine(
                                text = " ".repeat(remainingSpaces) + line.substring(idx + 1),
                                colOffset = target,
                                isLazy = sl.isLazy,
                            )
                        }
                        col = nextCol
                        idx++
                    }
                    else -> break
                }
            }
            return SourceLine(line.substring(idx), colOffset = col, isLazy = sl.isLazy)
        }

        fun matchAtxHeading(line: String, startCol: Int = 0): Pair<Int, String>? {
            val indent = leadingColumns(line, startCol)
            if (indent > 3) return null
            val s = line.trimStart(' ', '\t')
            if (!s.startsWith('#')) return null
            var hashes = 0
            while (hashes < s.length && s[hashes] == '#') hashes++
            if (hashes !in 1..6) return null
            if (hashes < s.length && s[hashes] != ' ' && s[hashes] != '\t') return null
            var content = s.substring(hashes).trim(' ', '\t')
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

        fun matchSetextUnderline(line: String, startCol: Int = 0): Int? {
            if (leadingColumns(line, startCol) > 3) return null
            val s = line.trim(' ', '\t')
            if (s.isEmpty()) return null
            val ch = s[0]
            if (ch != '=' && ch != '-') return null
            if (!s.all { it == ch }) return null
            return if (ch == '=') 1 else 2
        }

        fun isThematicBreak(line: String, startCol: Int = 0): Boolean {
            if (leadingColumns(line, startCol) > 3) return false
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

        fun matchFenceOpen(line: String, startCol: Int = 0): FenceOpen? {
            val indent = leadingColumns(line, startCol)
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

        fun isFenceClose(line: String, char: Char, minLen: Int, startCol: Int = 0): Boolean {
            if (leadingColumns(line, startCol) > 3) return false
            val s = line.trim(' ', '\t')
            if (s.length < minLen) return false
            return s.all { it == char }
        }

        /**
         * Matches either a standalone multi-line `$$` opener (containing only `$$` + whitespace)
         * or a single-line closed `$$...$$` math block (which may have trailing text).
         */
        fun isMathBlockOpen(line: String, startCol: Int = 0): Boolean {
            if (leadingColumns(line, startCol) > 3) return false
            val s = line.trim(' ', '\t')
            if (!s.startsWith("$$")) return false
            if (s.length == 2) return true
            return s.indexOf("$$", startIndex = 2) >= 2
        }

        /** Returns true if [line] is a self-closing single-line `$$...$$` block. */
        fun isSingleLineMathBlock(line: String): Boolean {
            val s = line.trim(' ', '\t')
            return s.startsWith("$$") && s.indexOf("$$", startIndex = 2) >= 2
        }

        fun isDetailsOpen(line: String, startCol: Int = 0): Boolean {
            if (leadingColumns(line, startCol) > 3) return false
            val s = line.trimStart(' ', '\t')
            return s.startsWith("<details>", ignoreCase = true) ||
                s.startsWith("<details ", ignoreCase = true)
        }

        fun findDetailsOpenTagIndex(line: String, from: Int): Int {
            var i = from
            val n = line.length
            while (i < n) {
                val lt = line.indexOf('<', i)
                if (lt < 0) return -1
                if (line.regionMatches(lt, "<details>", 0, 9, ignoreCase = true) ||
                    line.regionMatches(lt, "<details ", 0, 9, ignoreCase = true)
                ) {
                    return lt
                }
                i = lt + 1
            }
            return -1
        }

        /**
         * Scans all `<details>` / `<details ...>` opens and `</details>` closes on [line] starting
         * at [startOffset], updating [initialDepth]. Returns the position of the closing `</details>`
         * that brings depth to 0, if any.
         */
        fun scanDetailsTags(line: String, startOffset: Int, initialDepth: Int): DetailsTagScan {
            var depth = initialDepth
            var i = startOffset
            val n = line.length
            while (i < n) {
                val lt = line.indexOf('<', i)
                if (lt < 0) break
                if (line.regionMatches(lt, "</details>", 0, 10, ignoreCase = true)) {
                    depth--
                    if (depth <= 0) {
                        return DetailsTagScan(0, lt, lt + 10)
                    }
                    i = lt + 10
                } else if (line.regionMatches(lt, "<details>", 0, 9, ignoreCase = true)) {
                    depth++
                    i = lt + 9
                } else if (line.regionMatches(lt, "<details ", 0, 9, ignoreCase = true)) {
                    val closeGt = line.indexOf('>', lt + 9)
                    depth++
                    i = if (closeGt >= 0) closeGt + 1 else lt + 9
                } else {
                    i = lt + 1
                }
            }
            return DetailsTagScan(depth, -1, -1)
        }

        fun isBlockQuoteLine(line: String, startCol: Int = 0): Boolean {
            if (leadingColumns(line, startCol) > 3) return false
            return line.trimStart(' ', '\t').startsWith('>')
        }

        /**
         * Strips the blockquote `>` marker and optional single space (expanding a following tab
         * per CommonMark §5.1 tab-stop rules while preserving the line's original column offset).
         */
        internal fun stripBlockQuotePrefix(sl: SourceLine): SourceLine? {
            val line = sl.text
            var col = sl.colOffset
            var idx = 0
            while (idx < line.length) {
                when (line[idx]) {
                    ' ' -> {
                        col++
                        idx++
                    }
                    '\t' -> {
                        col += 4 - (col % 4)
                        idx++
                    }
                    else -> break
                }
            }
            if (col - sl.colOffset > 3 || idx >= line.length || line[idx] != '>') return null
            col++ // consume '>'
            idx++
            if (idx < line.length) {
                when (line[idx]) {
                    ' ' -> {
                        col++
                        idx++
                    }
                    '\t' -> {
                        val tabEnd = col + (4 - (col % 4))
                        // One column is consumed as the optional blockquote space; remaining spaces stay.
                        val target = col + 1
                        val remainingSpaces = (tabEnd - target).coerceAtLeast(0)
                        return SourceLine(
                            text = " ".repeat(remainingSpaces) + line.substring(idx + 1),
                            colOffset = target,
                        )
                    }
                }
            }
            return SourceLine(line.substring(idx), colOffset = col)
        }

        fun matchFootnoteDefinition(line: String, startCol: Int = 0): Pair<String, String>? {
            if (leadingColumns(line, startCol) > 3) return null
            val s = line.trimStart(' ', '\t')
            if (!s.startsWith("[^")) return null
            val close = s.indexOf("]:", 2)
            if (close <= 2) return null
            val label = s.substring(2, close)
            if (label.any { it.isWhitespace() || it == '[' || it == ']' }) return null
            val rest = s.substring(close + 2).trimStart(' ', '\t')
            return label to rest
        }

        fun matchListMarker(line: String, interruptingParagraph: Boolean, startCol: Int = 0): ListMarker? {
            val indent = leadingColumns(line, startCol)
            if (indent > 3) return null
            val s = stripUpToColumns(line, indent, startCol)
            if (s.isEmpty()) return null
            val markerCol = startCol + indent

            val c0 = s[0]
            if (c0 == '-' || c0 == '*' || c0 == '+') {
                if (s.length == 1) {
                    if (interruptingParagraph) return null
                    return ListMarker(false, 1, c0, indent + 2, "", restColOffset = markerCol + 2)
                }
                if (s[1] != ' ' && s[1] != '\t') return null
                val afterMarker = s.substring(1)
                val afterMarkerCol = markerCol + 1
                val spacesAfter = leadingColumns(afterMarker, afterMarkerCol)
                val blankAfter = isBlankLine(afterMarker)
                if (interruptingParagraph && blankAfter) return null
                val effectiveSpace = if (blankAfter || spacesAfter > 4) 1 else spacesAfter
                val rest = stripUpToColumns(afterMarker, effectiveSpace, afterMarkerCol)
                return ListMarker(
                    ordered = false,
                    startNumber = 1,
                    delimiter = c0,
                    contentIndent = indent + 1 + effectiveSpace,
                    rest = rest,
                    restColOffset = afterMarkerCol + effectiveSpace,
                )
            }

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
                return ListMarker(true, number, delim, indent + afterPos + 1, "", restColOffset = markerCol + afterPos + 1)
            }
            if (s[afterPos] != ' ' && s[afterPos] != '\t') return null
            val afterMarker = s.substring(afterPos)
            val afterMarkerCol = markerCol + afterPos
            val spacesAfter = leadingColumns(afterMarker, afterMarkerCol)
            val blankAfter = isBlankLine(afterMarker)
            if (interruptingParagraph && blankAfter) return null
            val effectiveSpace = if (blankAfter || spacesAfter > 4) 1 else spacesAfter
            val rest = stripUpToColumns(afterMarker, effectiveSpace, afterMarkerCol)
            return ListMarker(
                ordered = true,
                startNumber = number,
                delimiter = delim,
                contentIndent = indent + afterPos + effectiveSpace,
                rest = rest,
                restColOffset = afterMarkerCol + effectiveSpace,
            )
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
            if (end > start && trimmed[end - 1] == '|') {
                // Only strip trailing pipe if preceded by an even number of backslashes (unescaped)
                var bs = 0
                var k = end - 2
                while (k >= start && trimmed[k] == '\\') {
                    bs++
                    k--
                }
                if (bs % 2 == 0) end--
            }
            val cells = ArrayList<String>()
            val current = StringBuilder()
            var i = start
            var codeTickLen = 0
            while (i < end) {
                val c = trimmed[i]
                if (c == '\\') {
                    // Count consecutive backslashes before a potential `|`
                    val bsStart = i
                    while (i < end && trimmed[i] == '\\') i++
                    val bsCount = i - bsStart
                    if (i < end && trimmed[i] == '|') {
                        if (bsCount % 2 == 1) {
                            // Odd backslashes: last `\` escapes `|` even inside code spans per GFM §4.10.
                            repeat(bsCount - 1) { current.append('\\') }
                            current.append('|')
                            i++
                        } else if (codeTickLen == 0) {
                            // Even backslashes outside code span: `|` is an unescaped cell separator.
                            repeat(bsCount) { current.append('\\') }
                            cells.add(current.toString().trim())
                            current.setLength(0)
                            i++
                        } else {
                            // Even backslashes inside code span: keep literal backslashes and pipe.
                            repeat(bsCount) { current.append('\\') }
                            current.append('|')
                            i++
                        }
                    } else {
                        repeat(bsCount) { current.append('\\') }
                    }
                    continue
                }
                if (c == '`') {
                    val runStart = i
                    while (i < end && trimmed[i] == '`') i++
                    val runLen = i - runStart
                    if (codeTickLen == 0) codeTickLen = runLen
                    else if (codeTickLen == runLen) codeTickLen = 0
                    current.append(trimmed, runStart, i)
                    continue
                }
                if (c == '|' && codeTickLen == 0) {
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
