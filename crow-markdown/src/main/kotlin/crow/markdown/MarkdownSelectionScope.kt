package crow.markdown

import android.content.Context
import crow.signals.Read
import crow.signals.derived
import crow.ui.SelectionContainer
import crow.ui.SelectionContainerState
import crow.ui.copyToClipboard

/**
 * What's selected in one rendered document, for an app that acts on it: a "Copy as Markdown" item,
 * a bar that shows while text is selected. Pass it to [Markdown] or [StreamingMarkdown]. Without
 * one, people can still select and copy: the document is a [SelectionContainer] either way.
 */
public class MarkdownSelectionScope {
    /** The selection itself, as any [SelectionContainer] has. */
    public val selection: SelectionContainerState = SelectionContainerState()

    /** The selected text, with line breaks between blocks. Tracked. */
    public val selectedText: Read<String>
        get() = selection.selectedText

    /** Whether anything is selected. Tracked. */
    public val hasSelection: Read<Boolean> = derived(lazy = true) { selection.hasSelection }

    /** Selects the whole document. */
    public fun selectAll() {
        selection.selectAll()
    }

    /** Selects nothing. */
    public fun clear() {
        selection.clear()
    }

    /** Copies the selected text to the clipboard. Returns false when nothing is selected. */
    public fun copySelection(context: Context, label: String = "markdown"): Boolean {
        val text = selection.selectedText.peek()
        if (text.isEmpty()) return false
        context.copyToClipboard(text, label)
        return true
    }

    /** Copies [document] as Markdown source to the clipboard. */
    public fun copyDocumentAsMarkdown(
        context: Context,
        document: MarkdownDocument,
        label: String = "markdown",
    ) {
        context.copyToClipboard(document.toMarkdown(), label)
    }

    /** Copies [document] as plain text to the clipboard. */
    public fun copyDocumentAsPlainText(
        context: Context,
        document: MarkdownDocument,
        label: String = "text",
    ) {
        context.copyToClipboard(document.toPlainText(), label)
    }
}
