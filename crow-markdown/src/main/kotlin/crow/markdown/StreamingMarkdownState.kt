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
 *
 * [rawText] and [document] are lazily derived from a lightweight revision counter so hot streaming
 * loops never allocate full-document strings or snapshots unless an observer actually reads them.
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
    private val parser =
        IncrementalMarkdownParser(options, speculativeStreaming).also {
            if (initial.isNotEmpty()) it.append(initial)
            if (finished) it.finish()
        }

    // Created with the parsed content, not written after: a state is often made while UI mounts,
    // where a write would need a flush.
    private val committedSignal =
        externalSignal<List<MarkdownBlockEntry>>(parser.committedBlocks, Equality.Referential)
    private val tailSignal =
        externalSignal<List<MarkdownBlockEntry>>(parser.tailBlocks, Equality.Structural)
    private val streamingSignal = externalSignal(!finished, Equality.Structural)
    private val versionSignal = externalSignal(0, Equality.Structural)

    /** Finished blocks whose IDs and AST instances stay stable across future appends. Tracked. */
    public val committedBlocks: Read<List<MarkdownBlockEntry>>
        get() = committedSignal

    /** Active open tail block(s) still receiving streamed tokens (empty once finished). Tracked. */
    public val tailBlocks: Read<List<MarkdownBlockEntry>>
        get() = tailSignal

    /** Combined ordered view of [committedBlocks] + [tailBlocks] with stable entry IDs. Tracked. */
    public val blocks: Read<List<MarkdownBlockEntry>> =
        derived(lazy = true) {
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

    /** Full [MarkdownDocument] snapshot, lazily materialized on demand. Tracked. */
    public val document: Read<MarkdownDocument> =
        derived(lazy = true, equality = Equality.Referential) {
            versionSignal.value
            parser.toDocument()
        }

    /** Accumulated raw Markdown text received so far, lazily materialized on demand. Tracked. */
    public val rawText: Read<String> =
        derived(lazy = true, equality = Equality.Structural) {
            versionSignal.value
            parser.rawText
        }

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
     * When [text] extends the current buffer by an appended suffix (the standard pattern when
     * observing a reactive LLM message signal), this compares directly against the parser's buffer
     * without allocating a `String` copy and takes the incremental [append] fast path — even if
     * [finish] was previously called.
     */
    public fun setText(text: String) {
        val currentLen = parser.rawLength
        if (text.length == currentLen && parser.matchesRawPrefix(text)) return
        if (text.length > currentLen && parser.matchesRawPrefix(text)) {
            append(text.substring(currentLen))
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
        detailsOverrides.clear()
        parser.reset(initial)
        if (finished) parser.finish()
        publishParserState(forceCommitted = true)
    }

    /**
     * Preserves user-toggled `<details>` open/closed state across tail -> committed block
     * transitions (same block ID moving between the tail `For` and committed `For`).
     */
    internal val detailsOverrides: MutableMap<Long, Boolean> = HashMap()

    /** Extracts clean plain text for the current document (for "Copy as plain text"). */
    public fun toPlainText(): String = parser.toDocument().toPlainText()

    /** Serializes the current document as canonical Markdown (for "Copy as Markdown"). */
    public fun toMarkdown(): String = parser.toDocument().toMarkdown()

    private fun publishParserState(forceCommitted: Boolean) {
        val nextCommitted = parser.committedBlocks
        val nextTail = parser.tailBlocks
        val nextStreaming = !parser.isFinished
        flush {
            if (forceCommitted || committedSignal.peek() !== nextCommitted) {
                committedSignal.value = nextCommitted
            }
            tailSignal.value = nextTail
            streamingSignal.value = nextStreaming
            versionSignal.value = versionSignal.peek() + 1
        }
    }
}
