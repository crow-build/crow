package crow.markdown

import android.content.Context
import crow.signals.Context as CrowContext
import crow.signals.Equality
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.externalSignal
import crow.ui.TextSelectionState
import crow.ui.copyToClipboard

/**
 * Coordinates sibling [TextSelectionState]s across multiple rendered Markdown blocks and provides
 * document-level clipboard copy helpers (copy selection, copy as plain text, copy as Markdown).
 *
 * Provide a [MarkdownSelectionScope] via [LocalMarkdownSelectionScope] (or pass it to [Markdown] /
 * [StreamingMarkdown]) to aggregate selections across blocks, select all blocks at once, or clear
 * sibling selections without reaching into `:crow-ui` internals.
 *
 * Note: continuous single-finger drag selection across separate `TextNode`s awaits a core
 * `SelectionContainer` primitive in `:crow-ui`; this scope coordinates block-level selections
 * cleanly on top of `:crow-ui`'s public [TextSelectionState] API.
 */
public class MarkdownSelectionScope(
    /**
     * When `false`, selecting text in one block clears selections in sibling blocks.
     * When `true` (default), selections across multiple blocks stay active and aggregate in order.
     */
    public val multiBlock: Boolean = true,
) {
    private data class Entry(
        val key: Any,
        val state: TextSelectionState,
        val order: Long,
        val seq: Long,
    )

    private val entries = ArrayList<Entry>()
    private var nextSeq = 0L
    private val registryVersion = externalSignal(0, Equality.Structural)

    /** Aggregated selected text across all registered blocks in document order. Tracked. */
    public val selectedText: Read<String> =
        derived(lazy = true) {
            registryVersion.value
            val sb = StringBuilder()
            for (entry in entries) {
                val part = entry.state.selectedText.value
                if (part.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append("\n\n")
                    sb.append(part)
                }
            }
            sb.toString()
        }

    /** `true` when any registered block has a non-empty text selection. Tracked. */
    public val hasSelection: Read<Boolean> =
        derived(lazy = true) {
            registryVersion.value
            entries.any { it.state.hasSelection }
        }

    /**
     * Registers [state] under [key] at logical document [order] (lower values appear earlier in
     * [selectedText]) and returns an unregister cleanup lambda suitable for `onCleanup`.
     */
    public fun register(
        key: Any,
        state: TextSelectionState,
        order: Long = Long.MAX_VALUE,
    ): () -> Unit {
        val entry = Entry(key, state, order, nextSeq++)
        // Insert in (order, seq) order so multi-block selection always matches document order even
        // when keyed lists mount newly added items in reverse index order.
        var insertAt = entries.size
        while (insertAt > 0) {
            val prev = entries[insertAt - 1]
            if (prev.order < entry.order || (prev.order == entry.order && prev.seq < entry.seq)) {
                break
            }
            insertAt--
        }
        entries.add(insertAt, entry)
        registryVersion.value = registryVersion.peek() + 1
        return {
            if (entries.remove(entry)) {
                registryVersion.value = registryVersion.peek() + 1
            }
        }
    }

    /**
     * Notifies this scope that block [activeKey] updated its selection; clears sibling blocks when
     * [multiBlock] is `false`.
     */
    public fun notifySelectionChanged(activeKey: Any) {
        if (multiBlock) return
        for (entry in entries) {
            if (entry.key != activeKey) {
                entry.state.clear()
            }
        }
    }

    /** Selects all text across every registered selectable block. */
    public fun selectAll() {
        for (entry in entries) {
            entry.state.selectAll()
        }
    }

    /** Clears active text selection across all registered blocks. */
    public fun clearAll() {
        for (entry in entries) {
            entry.state.clear()
        }
    }

    /**
     * Copies the currently selected text across blocks to Android's system clipboard. Returns
     * `true` if non-empty text was copied, `false` otherwise.
     */
    public fun copySelection(context: Context, label: String = "markdown"): Boolean {
        val text =
            buildString {
                for (entry in entries) {
                    val part = entry.state.selectedText.peek()
                    if (part.isNotEmpty()) {
                        if (isNotEmpty()) append("\n\n")
                        append(part)
                    }
                }
            }
        if (text.isEmpty()) return false
        context.copyToClipboard(text, label)
        return true
    }

    /** Copies [document] as canonical Markdown syntax to Android's system clipboard. */
    public fun copyDocumentAsMarkdown(
        context: Context,
        document: MarkdownDocument,
        label: String = "markdown",
    ) {
        context.copyToClipboard(document.toMarkdown(), label)
    }

    /** Copies [document] as clean plain text to Android's system clipboard. */
    public fun copyDocumentAsPlainText(
        context: Context,
        document: MarkdownDocument,
        label: String = "text",
    ) {
        context.copyToClipboard(document.toPlainText(), label)
    }
}

/** Optional ambient [MarkdownSelectionScope] for coordinating cross-block text selection. */
public val LocalMarkdownSelectionScope: CrowContext<MarkdownSelectionScope?> = contextOf(null)
