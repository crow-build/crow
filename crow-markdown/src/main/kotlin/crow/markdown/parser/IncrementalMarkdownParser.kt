package crow.markdown.parser

import crow.markdown.FootnoteDefinition
import crow.markdown.LinkReferenceDefinition
import crow.markdown.MarkdownBlock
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
 *
 * Calling [append] again after [finish] safely resumes from the last definitive block boundary
 * without splitting in-progress blocks.
 */
public class IncrementalMarkdownParser(
    public val options: MarkdownParserOptions = MarkdownParserOptions.Default,
    /**
     * When `true`, closes dangling inline syntax (`**`, `*`, `~~`, `` ` ``, `$`, `[label](url`)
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

    // Strictly monotonic safe watermark: NEVER advanced into an open/unclosed tail (even on finish()).
    private var safeCommittedOffset: Int = 0
    private var safeNextId: Long = 1L

    private val safeLinkReferences = LinkedHashMap<String, LinkReferenceDefinition>()
    private val safeFootnotes = LinkedHashMap<String, FootnoteDefinition>()
    private val safeCommittedRecords = ArrayList<CommittedRecord>()

    // Scratch reference tables populated during finish() so append() after finish() rolls back cleanly.
    private var finishedLinkReferences: Map<String, LinkReferenceDefinition>? = null
    private var finishedFootnotes: Map<String, FootnoteDefinition>? = null

    /**
     * The tail is one top-level fenced code block that is still open: appends extend it line by
     * line instead of re-parsing the whole fence (which made streaming a long code block
     * quadratic). Built and checked against the full parse when the fence opens; dropped the
     * moment anything could change the shape (a closing-fence candidate, a commit, finish/reset).
     */
    private class OpenFenceTail(
        /** [safeCommittedOffset] when the fence opened; the fast path is only valid while it holds. */
        val startOffset: Int,
        val fence: BlockParser.FenceOpen,
        val parser: BlockParser,
        /** Content of the complete lines seen so far, joined with `\n`. */
        val code: StringBuilder = StringBuilder(),
        var lineCount: Int = 0,
        /** Offset in the normalized buffer just after the last complete line consumed. */
        var scannedTo: Int,
    )

    private var openFenceTail: OpenFenceTail? = null

    /** Test seam: `false` forces the full tail re-parse so tests can compare both paths. */
    internal var fenceFastPathEnabled: Boolean = true

    /** Test seam: whether the last append took the open-fence fast path. */
    internal val isOnFenceFastPath: Boolean
        get() = openFenceTail != null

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

    /** Current character length of [rawText] in O(1) without allocating a `String`. */
    public val rawLength: Int
        get() = rawBuffer.length

    /** Full accumulated raw source text received so far. */
    public val rawText: String
        get() = rawBuffer.toString()

    /** `true` after [finish] has finalized all open blocks. */
    public val isFinished: Boolean
        get() = _isFinished

    /**
     * Returns `true` when [candidate] starts with the exact characters accumulated in this parser
     * so far, without allocating a `String` copy of [rawText].
     */
    public fun matchesRawPrefix(candidate: String): Boolean {
        val len = rawBuffer.length
        if (candidate.length < len) return false
        for (i in 0 until len) {
            if (candidate[i] != rawBuffer[i]) return false
        }
        return true
    }

    /** Builds a [MarkdownDocument] snapshot from the current committed + tail state. */
    public fun toDocument(): MarkdownDocument =
        MarkdownDocument(
            blocks = buildList(_committedEntries.size + _tailEntries.size) {
                for (entry in _committedEntries) add(entry.block)
                for (entry in _tailEntries) add(entry.block)
            },
            linkReferences = (finishedLinkReferences ?: safeLinkReferences).toMap(),
            footnotes = (finishedFootnotes ?: safeFootnotes).toMap(),
        )

    /** Resets parser state back to empty (or [initial] content, still open for streaming). */
    public fun reset(initial: String = "") {
        rawBuffer.setLength(0)
        normalizedBuffer.setLength(0)
        pendingCarriageReturn = false
        safeCommittedOffset = 0
        safeNextId = 1L
        safeLinkReferences.clear()
        safeFootnotes.clear()
        safeCommittedRecords.clear()
        finishedLinkReferences = null
        finishedFootnotes = null
        _committedEntries = emptyList()
        _tailEntries = emptyList()
        _isFinished = false
        openFenceTail = null
        if (initial.isNotEmpty()) {
            append(initial)
        }
    }

    /**
     * Appends [chunk] to the stream, advancing committed blocks when definitive boundaries close
     * and incrementally re-parsing only the active open tail.
     *
     * Safe to call even after [finish]: automatically resumes from the last definitive safe
     * watermark so appended tokens extend the open block instead of splitting it.
     */
    public fun append(chunk: String) {
        if (chunk.isEmpty()) return
        val wasFinished = _isFinished
        if (wasFinished) openFenceTail = null
        _isFinished = false
        finishedLinkReferences = null
        finishedFootnotes = null
        rawBuffer.append(chunk)
        appendNormalized(chunk)
        reparseStreaming(forcePublishCommitted = wasFinished)
    }

    /**
     * Finalizes the stream: resolves all remaining tail blocks with exact (non-speculative)
     * CommonMark rules and moves them into [committedBlocks] while preserving the safe rollback
     * watermark in case [append] is called later.
     */
    public fun finish() {
        if (_isFinished) return
        _isFinished = true
        reparseFinished()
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
                        pendingCarriageReturn = true
                    }
                }
                '\u0000' -> normalizedBuffer.append('\uFFFD')
                else -> normalizedBuffer.append(c)
            }
            i++
        }
    }

    private fun reparseStreaming(forcePublishCommitted: Boolean) {
        val totalLen = normalizedBuffer.length
        val hasTrailingSurrogate =
            totalLen > 0 && Character.isHighSurrogate(normalizedBuffer[totalLen - 1])
        val safeEnd = if (hasTrailingSurrogate) totalLen - 1 else totalLen

        val fast = openFenceTail
        if (fast != null) {
            val block =
                if (fast.startOffset == safeCommittedOffset && !forcePublishCommitted) {
                    extendOpenFence(fast, safeEnd)
                } else {
                    null
                }
            if (block != null) {
                _tailEntries = listOf(MarkdownBlockEntry(safeNextId, block))
                return
            }
            openFenceTail = null
        }

        val activeText =
            if (safeCommittedOffset < safeEnd) normalizedBuffer.substring(safeCommittedOffset, safeEnd)
            else ""

        val commitDelta = findSafeCommitOffset(activeText)
        val prevRefCount = safeLinkReferences.size
        var committedChanged = forcePublishCommitted

        if (commitDelta > 0) {
            val commitSlice = activeText.substring(0, commitDelta)
            val parser = BlockParser(options, safeLinkReferences, safeFootnotes)
            val rawCommitted = parser.parseRawBlocks(commitSlice)
            val resolvedCommitted = parser.resolveBlocks(rawCommitted, speculativeStreaming = false)
            for (idx in rawCommitted.indices) {
                val id = safeNextId++
                val entry = MarkdownBlockEntry(id, resolvedCommitted[idx])
                safeCommittedRecords.add(CommittedRecord(id, rawCommitted[idx], entry))
                committedChanged = true
            }
            safeCommittedOffset += commitDelta
        }

        if (safeLinkReferences.size > prevRefCount) {
            reResolveSafeCommittedInlines()
            committedChanged = true
        }
        if (committedChanged) {
            _committedEntries = safeCommittedRecords.map { it.entry }
        }

        // Respect `safeEnd` so a trailing half-surrogate is never passed to the tail parser (P1-3).
        val tailSlice =
            when {
                commitDelta == 0 -> activeText
                safeCommittedOffset < safeEnd ->
                    normalizedBuffer.substring(safeCommittedOffset, safeEnd)
                else -> ""
            }

        if (tailSlice.isEmpty()) {
            _tailEntries = emptyList()
            return
        }

        val tailRefs = LinkedHashMap(safeLinkReferences)
        val tailFootnotes = LinkedHashMap(safeFootnotes)
        val tailParser = BlockParser(options, tailRefs, tailFootnotes)
        val rawTail = tailParser.parseRawBlocks(tailSlice)
        val resolvedTail = tailParser.resolveBlocks(rawTail, speculativeStreaming = speculativeStreaming)
        _tailEntries =
            resolvedTail.mapIndexed { idx, block ->
                MarkdownBlockEntry(safeNextId + idx, block)
            }
        maybeOpenFenceFastPath(tailSlice, rawTail, resolvedTail, safeEnd)
    }

    /**
     * Starts the open-fence fast path when the whole tail is one unclosed top-level fence whose
     * opener is the tail's first line, and only if the fast path reproduces the block the full
     * parse just built.
     */
    private fun maybeOpenFenceFastPath(
        tailSlice: String,
        rawTail: List<RawBlock>,
        resolvedTail: List<MarkdownBlock>,
        safeEnd: Int,
    ) {
        if (!fenceFastPathEnabled || rawTail.size != 1) return
        val raw = rawTail[0]
        val openFence =
            (raw is RawBlock.CodeBlock && raw.isFenced && !raw.isClosed) ||
                (raw is RawBlock.MermaidBlock && !raw.isClosed)
        if (!openFence) return
        val firstNl = tailSlice.indexOf('\n')
        if (firstNl < 0) return
        val fence = BlockParser.matchFenceOpen(tailSlice.substring(0, firstNl)) ?: return
        val state =
            OpenFenceTail(
                startOffset = safeCommittedOffset,
                fence = fence,
                parser = BlockParser(options, LinkedHashMap(), LinkedHashMap()),
                scannedTo = safeCommittedOffset + firstNl + 1,
            )
        if (extendOpenFence(state, safeEnd) == resolvedTail[0]) {
            openFenceTail = state
        }
    }

    /**
     * Consumes the complete lines appended since [OpenFenceTail.scannedTo] and returns the open
     * fence's block, or `null` when the fast path no longer applies (a line that could close the
     * fence, including a partial last line, since the full parse treats it as closed).
     */
    private fun extendOpenFence(fast: OpenFenceTail, safeEnd: Int): MarkdownBlock? {
        val fence = fast.fence
        var pos = fast.scannedTo
        while (true) {
            val nl = normalizedBuffer.indexOf("\n", pos)
            if (nl < 0 || nl >= safeEnd) break
            val line = normalizedBuffer.substring(pos, nl)
            if (BlockParser.isFenceClose(line, fence.char, fence.length)) return null
            if (fast.lineCount > 0) fast.code.append('\n')
            fast.code.append(fast.parser.fenceContentLine(line, fence))
            fast.lineCount++
            pos = nl + 1
        }
        fast.scannedTo = pos
        val partial = if (pos < safeEnd) normalizedBuffer.substring(pos, safeEnd) else ""
        if (partial.isNotEmpty() && BlockParser.isFenceClose(partial, fence.char, fence.length)) {
            return null
        }
        val code =
            if (partial.isEmpty()) {
                fast.code.toString()
            } else {
                buildString(fast.code.length + partial.length + 1) {
                    append(fast.code)
                    if (fast.lineCount > 0) append('\n')
                    append(fast.parser.fenceContentLine(partial, fence))
                }
            }
        val raw = fast.parser.fencedBlock(fence, code, closed = false)
        return fast.parser.resolveBlocks(listOf(raw), speculativeStreaming = speculativeStreaming)[0]
    }

    private fun reparseFinished() {
        // append already advanced the safe watermark. Parse the open tail exactly once, with
        // speculation off, and retain the published prefix for readers holding a snapshot.
        openFenceTail = null

        // Parse any remaining unclosed tail using scratch reference tables so the safe watermark
        // stays untouched if append() is later called after finish() (P0-1).
        val tailRaw =
            buildString {
                if (safeCommittedOffset < normalizedBuffer.length) {
                    append(normalizedBuffer, safeCommittedOffset, normalizedBuffer.length)
                }
                if (pendingCarriageReturn) {
                    append('\n')
                }
            }

        if (tailRaw.isEmpty()) {
            _tailEntries = emptyList()
            finishedLinkReferences = safeLinkReferences.toMap()
            finishedFootnotes = safeFootnotes.toMap()
            return
        }

        val finishRefs = LinkedHashMap(safeLinkReferences)
        val finishFootnotes = LinkedHashMap(safeFootnotes)
        val finishParser = BlockParser(options, finishRefs, finishFootnotes)
        val rawTail = finishParser.parseRawBlocks(tailRaw)
        val resolvedTail = finishParser.resolveBlocks(rawTail, speculativeStreaming = false)

        val baseEntries =
            if (finishRefs.size > safeLinkReferences.size) {
                val inlineParser = InlineParser(options, finishRefs)
                safeCommittedRecords.map { rec ->
                    val updated = finishParser.resolveBlock(rec.raw, inlineParser, speculativeTail = false)
                    if (updated == rec.entry.block) rec.entry else MarkdownBlockEntry(rec.id, updated)
                }
            } else {
                _committedEntries
            }

        val combined = ArrayList<MarkdownBlockEntry>(baseEntries.size + resolvedTail.size)
        combined.addAll(baseEntries)
        resolvedTail.forEachIndexed { idx, block ->
            combined.add(MarkdownBlockEntry(safeNextId + idx, block))
        }

        _committedEntries = combined
        _tailEntries = emptyList()
        finishedLinkReferences = finishRefs
        finishedFootnotes = finishFootnotes
    }

    private fun reResolveSafeCommittedInlines() {
        val parser = BlockParser(options, safeLinkReferences, safeFootnotes)
        val inlineParser = InlineParser(options, safeLinkReferences)
        for (rec in safeCommittedRecords) {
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
     * multi-line block, Setext heading, varying-indent list, link reference definition, or table).
     */
    private fun findSafeCommitOffset(active: String): Int {
        if (active.isEmpty()) return 0
        var safeOffset = 0
        var state = TopState.Idle
        var fenceChar = '`'
        var fenceLen = 0
        var detailsDepth = 0
        var detailsInnerFence: BlockParser.FenceOpen? = null
        var listMarker: BlockParser.ListMarker? = null
        var paraLineCount = 0
        var paraMayBeLinkRefDef = false

        var pos = 0
        val n = active.length
        while (pos < n) {
            val nl = active.indexOf('\n', pos)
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
                                    if (BlockParser.isSingleLineMathBlock(line)) {
                                        safeOffset = lineEnd
                                    } else {
                                        state = TopState.MathBlock
                                    }
                                }
                                options.enableDetails && BlockParser.isDetailsOpen(line) -> {
                                    val openIdx = BlockParser.findDetailsOpenTagIndex(line, 0).coerceAtLeast(0)
                                    val openEnd = line.indexOf('>', openIdx)
                                    val scan =
                                        if (openEnd >= 0 && openEnd + 1 < line.length) {
                                            BlockParser.scanDetailsTags(line, openEnd + 1, 1)
                                        } else {
                                            BlockParser.DetailsTagScan(1, -1, -1)
                                        }
                                    if (scan.closedAtIndex >= 0) {
                                        safeOffset = lineEnd
                                    } else {
                                        detailsDepth = scan.endDepth
                                        detailsInnerFence = null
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
                                        paraLineCount = 1
                                        val trimmed = line.trimStart(' ', '\t')
                                        paraMayBeLinkRefDef =
                                            BlockParser.leadingColumns(line) <= 3 &&
                                                trimmed.startsWith('[') &&
                                                !(options.enableGfm && trimmed.startsWith("[^"))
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
                    val innerFence = detailsInnerFence
                    if (innerFence != null) {
                        if (BlockParser.isFenceClose(line, innerFence.char, innerFence.length)) {
                            detailsInnerFence = null
                        }
                    } else {
                        val maybeFence = BlockParser.matchFenceOpen(line)
                        if (maybeFence != null) {
                            detailsInnerFence = maybeFence
                        } else {
                            val scan = BlockParser.scanDetailsTags(line, 0, detailsDepth)
                            detailsDepth = scan.endDepth
                            if (scan.closedAtIndex >= 0) {
                                safeOffset = lineEnd
                                state = TopState.Idle
                            }
                        }
                    }
                }

                TopState.ParagraphOrTable -> {
                    when {
                        BlockParser.isBlankLine(line) -> {
                            safeOffset = lineEnd
                            state = TopState.Idle
                            paraLineCount = 0
                            paraMayBeLinkRefDef = false
                        }
                        // Defer committing on top-level interrupts while a potential multi-line
                        // link reference definition (`[foo]:\n#\n`) is still within its 6-line window (P0-3).
                        paraMayBeLinkRefDef && paraLineCount < BlockParser.LINK_REF_MAX_LINES -> {
                            paraLineCount++
                        }
                        BlockParser.matchSetextUnderline(line) != null -> {
                            paraLineCount++
                        }
                        BlockParser.matchListMarker(line, interruptingParagraph = true) != null -> {
                            safeOffset = lineStart
                            state = TopState.Idle
                            paraLineCount = 0
                            paraMayBeLinkRefDef = false
                            continue
                        }
                        isDefinitiveTopLevelInterrupt(line) -> {
                            safeOffset = lineStart
                            state = TopState.Idle
                            paraLineCount = 0
                            paraMayBeLinkRefDef = false
                            continue
                        }
                        else -> {
                            paraLineCount++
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
                        val cur = listMarker
                        // Match BlockParser.parseList precedence: lines indented to >= cur.contentIndent
                        // continue the current list item (including nested lists with the same marker)
                        // and must NOT overwrite the outer item's listMarker.
                        val continuesItem = cur != null && BlockParser.leadingColumns(line) >= cur.contentIndent
                        if (!continuesItem) {
                            if (BlockParser.isThematicBreak(line)) {
                                safeOffset = lineStart
                                state = TopState.Idle
                                listMarker = null
                                continue
                            }
                            val lm = BlockParser.matchListMarker(line, interruptingParagraph = false)
                            if (lm != null && cur != null) {
                                if (BlockParser.markersMatch(cur, lm)) {
                                    // Update current item's contentIndent for varying-width sibling markers (P0-3)
                                    listMarker = lm
                                } else {
                                    safeOffset = lineStart
                                    state = TopState.Idle
                                    listMarker = null
                                    continue
                                }
                            } else if (isDefinitiveTopLevelInterrupt(line)) {
                                safeOffset = lineStart
                                state = TopState.Idle
                                listMarker = null
                                continue
                            }
                        }
                    }
                }

                TopState.ListBlockBlank -> {
                    if (BlockParser.isBlankLine(line)) {
                        // Stay waiting for next non-blank line
                    } else {
                        val cur = listMarker
                        val continuesItem = cur != null && BlockParser.leadingColumns(line) >= cur.contentIndent
                        if (continuesItem) {
                            state = TopState.ListBlock
                        } else if (BlockParser.isThematicBreak(line)) {
                            safeOffset = lineStart
                            state = TopState.Idle
                            listMarker = null
                            continue
                        } else {
                            val lm = BlockParser.matchListMarker(line, interruptingParagraph = false)
                            if (lm != null && cur != null && BlockParser.markersMatch(cur, lm)) {
                                listMarker = lm
                                state = TopState.ListBlock
                            } else {
                                safeOffset = lineStart
                                state = TopState.Idle
                                listMarker = null
                                continue
                            }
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
