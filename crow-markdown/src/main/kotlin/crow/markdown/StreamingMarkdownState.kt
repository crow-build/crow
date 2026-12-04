package crow.markdown

import crow.markdown.parser.IncrementalMarkdownParser
import crow.signals.Equality
import crow.signals.Read
import crow.signals.derived
import crow.signals.externalSignal
import crow.signals.flush

/**
 * Reactive state holder driving zero-recomposition incremental Markdown rendering.
 *
 * Wraps [IncrementalMarkdownParser] in Crow signals so streaming tokens via [append] or [setText]
 * only re-parse and update the active open tail block(s). Finished blocks in [committedBlocks]
 * retain stable [MarkdownBlockEntry.id]s and immutable [MarkdownBlock] instances, avoiding node
 * recreation or re-measurement at 100+ tokens/sec.
 */
public class StreamingMarkdownState(
    initial: String = "",
    public val options: MarkdownParserOptions = MarkdownParserOptions.Default,
    /**
     * When `true`, closes dangling inline markers (`**`, `*`, `~~`, `` ` ``, `$`, `[label](url`)
     * on the active tail while streaming to prevent raw-marker flicker. Finalized blocks and
     * post-[finish] output always use exact CommonMark rules.
     */
    public val speculativeStreaming: Boolean = true,
    finished: Boolean = false,
) {
    private val parser = IncrementalMarkdownParser(options, speculativeStreaming)

    private val committedSignal =
        externalSignal<List<MarkdownBlockEntry>>(emptyList(), Equality.Referential)
    private val tailSignal =
        externalSignal<List<MarkdownBlockEntry>>(emptyList(), Equality.Structural)
    private val rawTextSignal = externalSignal("", Equality.Structural)
    private val streamingSignal = externalSignal(!finished, Equality.Structural)
    private val documentSignal =
        externalSignal<MarkdownDocument>(MarkdownDocument.Empty, Equality.Referential)

    init {
        if (initial.isNotEmpty()) {
            parser.append(initial)
        }
        if (finished) {
            parser.finish()
        }
        publishParserState(forceCommitted = true)
    }

    /** Finished blocks whose IDs and AST instances stay stable across future appends. Tracked. */
    public val committedBlocks: Read<List<MarkdownBlockEntry>>
        get() = committedSignal

    /** Active open tail block(s) still receiving streamed tokens (empty once finished). Tracked. */
    public val tailBlocks: Read<List<MarkdownBlockEntry>>
        get() = tailSignal

    /** Combined ordered view of [committedBlocks] + [tailBlocks] with stable entry IDs. Tracked. */
    public val blocks: Read<List<MarkdownBlockEntry>> =
        derived {
            val committed = committedSignal.value
            val tail = tailSignal.value
            if (tail.isEmpty()) {
                committed
            } else {
                ArrayList<MarkdownBlockEntry>(committed.size + tail.size).apply {
                    addAll(committed)
                    addAll(tail)
                }
            }
        }

    /** Full [MarkdownDocument] snapshot kept in sync with incremental updates. Tracked. */
    public val document: Read<MarkdownDocument>
        get() = documentSignal

    /** Accumulated raw Markdown text received so far. Tracked. */
    public val rawText: Read<String>
        get() = rawTextSignal

    /** `true` while the stream is still open (`false` after [finish]). Tracked. */
    public val isStreaming: Read<Boolean>
        get() = streamingSignal

    /** Appends a streaming [chunk] incrementally, updating only the open tail and any newly closed blocks. */
    public fun append(chunk: String) {
        if (chunk.isEmpty()) return
        val prevCommitted = parser.committedBlocks
        parser.append(chunk)
        publishParserState(forceCommitted = prevCommitted !== parser.committedBlocks)
    }

    /**
     * Synchronizes state with full [text].
     *
     * When [text] extends the current [rawText] by an appended suffix (the standard pattern when
     * observing a reactive LLM message signal), this automatically takes the incremental [append]
     * fast path without re-parsing committed blocks.
     */
    public fun setText(text: String) {
        val current = parser.rawText
        if (text == current) return
        if (text.length > current.length && text.startsWith(current)) {
            append(text.substring(current.length))
        } else {
            reset(text)
        }
    }

    /** Marks the stream finished, committing all remaining tail blocks with exact CommonMark rules. */
    public fun finish() {
        if (parser.isFinished) return
        parser.finish()
        publishParserState(forceCommitted = true)
    }

    /** Clears all parsed state and restarts with optional [initial] content. */
    public fun reset(initial: String = "", finished: Boolean = false) {
        parser.reset(initial)
        if (finished) parser.finish()
        publishParserState(forceCommitted = true)
    }

    /** Extracts clean plain text for the current document (for "Copy as plain text"). */
    public fun toPlainText(): String = documentSignal.peek().toPlainText()

    /** Serializes the current document as canonical Markdown (for "Copy as Markdown"). */
    public fun toMarkdown(): String = documentSignal.peek().toMarkdown()

    private fun publishParserState(forceCommitted: Boolean) {
        val nextCommitted = parser.committedBlocks
        val nextTail = parser.tailBlocks
        val nextRaw = parser.rawText
        val nextStreaming = !parser.isFinished
        val nextDoc = parser.toDocument()
        flush {
            if (forceCommitted || committedSignal.peek() !== nextCommitted) {
                committedSignal.value = nextCommitted
            }
            tailSignal.value = nextTail
            rawTextSignal.value = nextRaw
            streamingSignal.value = nextStreaming
            documentSignal.value = nextDoc
        }
    }
}
