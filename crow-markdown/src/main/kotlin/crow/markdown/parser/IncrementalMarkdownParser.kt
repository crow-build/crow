package crow.markdown.parser

import crow.markdown.FootnoteDefinition
import crow.markdown.LinkReferenceDefinition
import crow.markdown.MarkdownBlockEntry
import crow.markdown.MarkdownDocument
import crow.markdown.MarkdownParserOptions

/**
 * One-shot Markdown parser entry point supporting CommonMark, GFM, math, Mermaid, `<details>`,
 * and citations.
 *
 * For live token streaming without re-parsing finished blocks, use [IncrementalMarkdownParser] or
 * [crow.markdown.StreamingMarkdownState].
 */
public object MarkdownParser {
    /** Parses [markdown] completely into an immutable [MarkdownDocument]. */
    public fun parse(
        markdown: String,
        options: MarkdownParserOptions = MarkdownParserOptions.Default,
    ): MarkdownDocument {
        val linkRefs = LinkedHashMap<String, LinkReferenceDefinition>()
        val footnotes = LinkedHashMap<String, FootnoteDefinition>()
        val parser = BlockParser(options, linkRefs, footnotes)
        val rawBlocks = parser.parseRawBlocks(markdown)
        val resolved = parser.resolveBlocks(rawBlocks, speculativeStreaming = false)
        return MarkdownDocument(
            blocks = resolved,
            linkReferences = linkRefs.toMap(),
            footnotes = footnotes.toMap(),
        )
    }
}

/**
 * Stateful incremental streaming Markdown parser partitioning a growing document into
 * **committed (finished) blocks** and a **tail (active open block(s))**.
 *
 * As chunks arrive via [append], only the active suffix past the last definitive block boundary is
 * re-parsed. Committed blocks retain their stable [MarkdownBlockEntry.id] and immutable
 * [MarkdownBlockEntry.block] reference across subsequent appends, guaranteeing O(tail) work per
 * token and exact chunking invariance upon [finish].
 */
public class IncrementalMarkdownParser(
    public val options: MarkdownParserOptions = MarkdownParserOptions.Default,
    /**
     * When `true`, closes dangling inline syntax (`**`, `*`, `~~`, `` ` ``, `[label](url`, `$`)
     * on the active open tail while streaming to eliminate flicker. Disabled automatically once a
     * block commits or [finish] is called, so final ASTs always match [MarkdownParser.parse].
     */
    public val speculativeStreaming: Boolean = true,
) {
    private data class CommittedRecord(
        val id: Long,
        val raw: RawBlock,
        var entry: MarkdownBlockEntry,
    )

    private val rawBuffer = StringBuilder()
    private val normalizedBuffer = StringBuilder()
    private var pendingCarriageReturn: Boolean = false
    private var committedOffset: Int = 0
    private var nextId: Long = 1L

    private val linkReferences = LinkedHashMap<String, LinkReferenceDefinition>()
    private val footnotes = LinkedHashMap<String, FootnoteDefinition>()
    private val committedRecords = ArrayList<CommittedRecord>()

    private var _committedEntries: List<MarkdownBlockEntry> = emptyList()
    private var _tailEntries: List<MarkdownBlockEntry> = emptyList()
    private var _isFinished: Boolean = false

    /** Finished top-level blocks with stable IDs and immutable AST instances. */
    public val committedBlocks: List<MarkdownBlockEntry>
        get() = _committedEntries

    /** Currently open tail block(s) still receiving streamed tokens (empty after [finish]). */
    public val tailBlocks: List<MarkdownBlockEntry>
        get() = _tailEntries

    /** Combined ordered list of [committedBlocks] followed by [tailBlocks]. */
    public val blocks: List<MarkdownBlockEntry>
        get() =
            if (_tailEntries.isEmpty()) _committedEntries
            else ArrayList<MarkdownBlockEntry>(_committedEntries.size + _tailEntries.size).apply {
                addAll(_committedEntries)
                addAll(_tailEntries)
            }

    /** Full accumulated raw source text received so far. */
    public val rawText: String
        get() = rawBuffer.toString()

    /** `true` after [finish] has finalized all open blocks. */
    public val isFinished: Boolean
        get() = _isFinished

    /** Builds a [MarkdownDocument] snapshot from the current committed + tail state. */
    public fun toDocument(): MarkdownDocument =
        MarkdownDocument(
            blocks = blocks.map { it.block },
            linkReferences = linkReferences.toMap(),
            footnotes = footnotes.toMap(),
        )

    /** Resets parser state back to empty (or [initial] content, still open for streaming). */
    public fun reset(initial: String = "") {
        rawBuffer.setLength(0)
        normalizedBuffer.setLength(0)
        pendingCarriageReturn = false
        committedOffset = 0
        nextId = 1L
        linkReferences.clear()
        footnotes.clear()
        committedRecords.clear()
        _committedEntries = emptyList()
        _tailEntries = emptyList()
        _isFinished = false
        if (initial.isNotEmpty()) {
            append(initial)
        }
    }

    /**
     * Appends [chunk] to the stream, advancing committed blocks when definitive boundaries close
     * and incrementally re-parsing only the active open tail.
     */
    public fun append(chunk: String) {
        if (chunk.isEmpty()) return
        _isFinished = false
        rawBuffer.append(chunk)
        appendNormalized(chunk)
        reparseFromCommitted(finishing = false)
    }

    /**
     * Finalizes the stream: flushes any pending `\r` line ending, commits all remaining tail blocks
     * with exact (non-speculative) CommonMark rules, and clears [tailBlocks].
     */
    public fun finish() {
        if (_isFinished) return
        _isFinished = true
        if (pendingCarriageReturn) {
            normalizedBuffer.append('\n')
            pendingCarriageReturn = false
        }
        reparseFromCommitted(finishing = true)
    }

    private fun appendNormalized(chunk: String) {
        var i = 0
        val n = chunk.length
        while (i < n) {
            val c = chunk[i]
            if (pendingCarriageReturn) {
                pendingCarriageReturn = false
                if (c == '\n') {
                    normalizedBuffer.append('\n')
                    i++
                    continue
                } else {
                    normalizedBuffer.append('\n')
                }
            }
            when (c) {
                '\r' -> {
                    if (i + 1 < n) {
                        normalizedBuffer.append('\n')
                        if (chunk[i + 1] == '\n') i++
                    } else {
                        // Hold a trailing `\r` across chunk boundaries so `\r` + `\n` splits stay invariant.
                        pendingCarriageReturn = true
                    }
                }
                '\u0000' -> normalizedBuffer.append('\uFFFD')
                else -> normalizedBuffer.append(c)
            }
            i++
        }
    }

    private fun reparseFromCommitted(finishing: Boolean) {
        val totalLen = normalizedBuffer.length
        val hasTrailingSurrogate =
            !finishing && totalLen > 0 && Character.isHighSurrogate(normalizedBuffer[totalLen - 1])
        val safeEnd =
            when {
                finishing -> totalLen
                hasTrailingSurrogate -> totalLen - 1
                else -> totalLen
            }

        val activeText =
            if (committedOffset < safeEnd) normalizedBuffer.substring(committedOffset, safeEnd)
            else ""

        val commitDelta =
            if (finishing) activeText.length
            else findSafeCommitOffset(activeText)

        val prevRefCount = linkReferences.size
        var committedChanged = false

        if (commitDelta > 0) {
            val commitSlice = activeText.substring(0, commitDelta)
            val parser = BlockParser(options, linkReferences, footnotes)
            val rawCommitted = parser.parseRawBlocks(commitSlice)
            val resolvedCommitted = parser.resolveBlocks(rawCommitted, speculativeStreaming = false)
            for (idx in rawCommitted.indices) {
                val id = nextId++
                val entry = MarkdownBlockEntry(id, resolvedCommitted[idx])
                committedRecords.add(CommittedRecord(id, rawCommitted[idx], entry))
                committedChanged = true
            }
            committedOffset += commitDelta
        }

        // Parse remaining open tail using scratch copies of reference/footnote tables so
        // speculative or partial tail definitions don't pollute committed state prematurely.
        val tailSlice =
            if (finishing) ""
            else if (committedOffset < normalizedBuffer.length) {
                normalizedBuffer.substring(committedOffset)
            } else {
                ""
            }

        if (tailSlice.isEmpty()) {
            // If a newly committed link reference definition arrived, re-resolve earlier committed blocks
            // while preserving every block's stable ID.
            if (linkReferences.size > prevRefCount) {
                reResolveCommittedInlines()
                committedChanged = true
            }
            if (committedChanged) {
                _committedEntries = committedRecords.map { it.entry }
            }
            _tailEntries = emptyList()
            return
        }

        val tailRefs = LinkedHashMap(linkReferences)
        val tailFootnotes = LinkedHashMap(footnotes)
        val tailParser = BlockParser(options, tailRefs, tailFootnotes)
        val rawTail = tailParser.parseRawBlocks(tailSlice)

        // If either committed blocks or tail discovered new link reference definitions, ensure
        // committed blocks stay consistent if a committed ref arrived.
        if (linkReferences.size > prevRefCount) {
            reResolveCommittedInlines()
            committedChanged = true
        }
        if (committedChanged) {
            _committedEntries = committedRecords.map { it.entry }
        }

        val resolvedTail =
            tailParser.resolveBlocks(
                rawTail,
                speculativeStreaming = speculativeStreaming && !finishing,
            )
        // Assign deterministic tail IDs starting at `nextId` so the active tail block keeps a stable
        // key as characters append to it, and keeps that EXACT ID when it transitions to committed!
        _tailEntries =
            resolvedTail.mapIndexed { idx, block ->
                MarkdownBlockEntry(nextId + idx, block)
            }
    }

    private fun reResolveCommittedInlines() {
        val parser = BlockParser(options, linkReferences, footnotes)
        val inlineParser = InlineParser(options, linkReferences)
        for (rec in committedRecords) {
            val updated = parser.resolveBlock(rec.raw, inlineParser, speculativeTail = false)
            if (updated != rec.entry.block) {
                rec.entry = MarkdownBlockEntry(rec.id, updated)
            }
        }
    }

    private enum class TopState {
        Idle,
        ParagraphOrTable,
        FencedCode,
        IndentedCode,
        IndentedCodeBlank,
        BlockQuote,
        ListBlock,
        ListBlockBlank,
        MathBlock,
        DetailsBlock,
        FootnoteBlock,
        FootnoteBlockBlank,
    }

    /**
     * Scans complete `\n`-terminated lines in [active] and returns the largest character offset
     * guaranteed to end cleanly after definitively closed top-level block(s) (never splitting a
     * multi-line block, Setext heading, list, indented code block, or table).
     */
    private fun findSafeCommitOffset(active: String): Int {
        if (active.isEmpty()) return 0
        var safeOffset = 0
        var state = TopState.Idle
        var fenceChar = '`'
        var fenceLen = 0
        var detailsDepth = 0
        var listMarker: BlockParser.ListMarker? = null

        var pos = 0
        val n = active.length
        while (pos < n) {
            val nl = active.indexOf('\n', pos)
            // Never commit an incomplete trailing line without a newline terminator.
            if (nl < 0) break
            val line = active.substring(pos, nl)
            val lineStart = pos
            val lineEnd = nl + 1

            when (state) {
                TopState.Idle -> {
                    when {
                        BlockParser.isBlankLine(line) -> {
                            safeOffset = lineEnd
                        }
                        BlockParser.leadingColumns(line) >= 4 -> {
                            state = TopState.IndentedCode
                        }
                        else -> {
                            val fence = BlockParser.matchFenceOpen(line)
                            when {
                                fence != null -> {
                                    fenceChar = fence.char
                                    fenceLen = fence.length
                                    state = TopState.FencedCode
                                }
                                options.enableMath && BlockParser.isMathBlockOpen(line) -> {
                                    val t = line.trim()
                                    if (t.length >= 4 && t.startsWith("$$") && t.endsWith("$$")) {
                                        safeOffset = lineEnd
                                    } else {
                                        state = TopState.MathBlock
                                    }
                                }
                                options.enableDetails && BlockParser.isDetailsOpen(line) -> {
                                    val openEnd = line.indexOf('>')
                                    val closedSameLine =
                                        openEnd >= 0 && line.indexOf("</details>", openEnd + 1, ignoreCase = true) >= 0
                                    if (closedSameLine) {
                                        safeOffset = lineEnd
                                    } else {
                                        detailsDepth = 1
                                        state = TopState.DetailsBlock
                                    }
                                }
                                BlockParser.matchAtxHeading(line) != null -> {
                                    safeOffset = lineEnd
                                }
                                BlockParser.isThematicBreak(line) -> {
                                    safeOffset = lineEnd
                                }
                                BlockParser.isBlockQuoteLine(line) -> {
                                    state = TopState.BlockQuote
                                }
                                options.enableGfm && BlockParser.matchFootnoteDefinition(line) != null -> {
                                    state = TopState.FootnoteBlock
                                }
                                else -> {
                                    val lm = BlockParser.matchListMarker(line, interruptingParagraph = false)
                                    if (lm != null) {
                                        listMarker = lm
                                        state = TopState.ListBlock
                                    } else {
                                        state = TopState.ParagraphOrTable
                                    }
                                }
                            }
                        }
                    }
                }

                TopState.FencedCode -> {
                    if (BlockParser.isFenceClose(line, fenceChar, fenceLen)) {
                        safeOffset = lineEnd
                        state = TopState.Idle
                    }
                }

                TopState.MathBlock -> {
                    if (line.trim().endsWith("$$")) {
                        safeOffset = lineEnd
                        state = TopState.Idle
                    }
                }

                TopState.DetailsBlock -> {
                    if (BlockParser.isDetailsOpen(line)) {
                        detailsDepth++
                    } else if (line.contains("</details>", ignoreCase = true)) {
                        detailsDepth--
                        if (detailsDepth <= 0) {
                            safeOffset = lineEnd
                            state = TopState.Idle
                        }
                    }
                }

                TopState.ParagraphOrTable -> {
                    when {
                        BlockParser.isBlankLine(line) -> {
                            safeOffset = lineEnd
                            state = TopState.Idle
                        }
                        BlockParser.matchSetextUnderline(line) != null -> {
                            // Could be Setext heading closing a paragraph (unless it was a table, which blank line closes).
                            // Safe to wait for a blank line if unsure, or commit when not inside a table.
                            // Waiting until blank line guarantees tables/paragraphs/setext never mis-split.
                        }
                        BlockParser.matchListMarker(line, interruptingParagraph = true) != null -> {
                            safeOffset = lineStart
                            state = TopState.Idle
                            continue
                        }
                        isDefinitiveTopLevelInterrupt(line) -> {
                            // Previous paragraph/table ends cleanly right before this line; re-process this line from Idle!
                            safeOffset = lineStart
                            state = TopState.Idle
                            continue
                        }
                    }
                }

                TopState.BlockQuote -> {
                    if (BlockParser.isBlankLine(line)) {
                        safeOffset = lineEnd
                        state = TopState.Idle
                    } else if (!BlockParser.isBlockQuoteLine(line) &&
                        (isDefinitiveTopLevelInterrupt(line) ||
                            BlockParser.isThematicBreak(line) ||
                            BlockParser.matchListMarker(line, interruptingParagraph = true) != null)
                    ) {
                        safeOffset = lineStart
                        state = TopState.Idle
                        continue
                    }
                }

                TopState.IndentedCode -> {
                    if (BlockParser.isBlankLine(line)) {
                        state = TopState.IndentedCodeBlank
                    } else if (BlockParser.leadingColumns(line) < 4) {
                        safeOffset = lineStart
                        state = TopState.Idle
                        continue
                    }
                }

                TopState.IndentedCodeBlank -> {
                    if (BlockParser.isBlankLine(line)) {
                        // Stay in IndentedCodeBlank
                    } else if (BlockParser.leadingColumns(line) >= 4) {
                        state = TopState.IndentedCode
                    } else {
                        safeOffset = lineStart
                        state = TopState.Idle
                        continue
                    }
                }

                TopState.ListBlock -> {
                    if (BlockParser.isBlankLine(line)) {
                        state = TopState.ListBlockBlank
                    } else {
                        val lm = BlockParser.matchListMarker(line, interruptingParagraph = false)
                        val cur = listMarker
                        if (lm != null && cur != null && !BlockParser.markersMatch(cur, lm) && BlockParser.leadingColumns(line) < cur.contentIndent) {
                            safeOffset = lineStart
                            state = TopState.Idle
                            listMarker = null
                            continue
                        } else if (BlockParser.leadingColumns(line) < (cur?.contentIndent ?: 2) &&
                            lm == null &&
                            isDefinitiveTopLevelInterrupt(line)
                        ) {
                            safeOffset = lineStart
                            state = TopState.Idle
                            listMarker = null
                            continue
                        }
                    }
                }

                TopState.ListBlockBlank -> {
                    if (BlockParser.isBlankLine(line)) {
                        // Stay waiting for next non-blank line
                    } else {
                        val cur = listMarker
                        val lm = BlockParser.matchListMarker(line, interruptingParagraph = false)
                        val continuesItem = cur != null && BlockParser.leadingColumns(line) >= cur.contentIndent
                        val continuesList = lm != null && cur != null && BlockParser.markersMatch(cur, lm)
                        if (continuesItem || continuesList) {
                            state = TopState.ListBlock
                        } else {
                            safeOffset = lineStart
                            state = TopState.Idle
                            listMarker = null
                            continue
                        }
                    }
                }

                TopState.FootnoteBlock -> {
                    if (BlockParser.isBlankLine(line)) {
                        state = TopState.FootnoteBlockBlank
                    } else if (BlockParser.leadingColumns(line) < 2) {
                        safeOffset = lineStart
                        state = TopState.Idle
                        continue
                    }
                }

                TopState.FootnoteBlockBlank -> {
                    if (BlockParser.isBlankLine(line)) {
                        // Keep waiting
                    } else if (BlockParser.leadingColumns(line) >= 2) {
                        state = TopState.FootnoteBlock
                    } else {
                        safeOffset = lineStart
                        state = TopState.Idle
                        continue
                    }
                }
            }

            pos = lineEnd
        }

        return safeOffset
    }

    private fun isDefinitiveTopLevelInterrupt(line: String): Boolean =
        BlockParser.matchAtxHeading(line) != null ||
            BlockParser.matchFenceOpen(line) != null ||
            (options.enableMath && BlockParser.isMathBlockOpen(line)) ||
            (options.enableDetails && BlockParser.isDetailsOpen(line)) ||
            BlockParser.isBlockQuoteLine(line) ||
            (options.enableGfm && BlockParser.matchFootnoteDefinition(line) != null)
}
