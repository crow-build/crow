package crow.ui.node

import android.os.Bundle
import android.os.Handler
import android.text.TextUtils
import android.view.KeyEvent
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.CorrectionInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import crow.runtime.TextState
import crow.ui.ChangeOrigin
import crow.ui.withChangeOrigin

/**
 * The IME's view of a focused [TextFieldNode] (RFC §10). Implements [InputConnection] directly (no
 * `BaseInputConnection`, which assumes an Android `Editable`): every command becomes a [TextState]
 * operation, batches become one atomic edit, and key events go to the host.
 */
internal class CrowInputConnection(
    private val host: CrowView,
    private val field: TextFieldNode,
    private val state: TextState,
) : InputConnection {
    private var batchDepth = 0
    private var closed = false

    private inline fun edit(block: () -> Unit): Boolean {
        if (closed) return false
        withChangeOrigin(ChangeOrigin.Person) { block() }
        return true
    }

    override fun beginBatchEdit(): Boolean {
        if (closed) return false
        batchDepth++
        state.beginBatch()
        return true
    }

    override fun endBatchEdit(): Boolean {
        if (closed || batchDepth == 0) return false
        batchDepth--
        withChangeOrigin(ChangeOrigin.Person) { state.endBatch() }
        return batchDepth > 0
    }

    override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean = edit {
        state.commitText(text, newCursorPosition)
    }

    override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean = edit {
        state.setComposingText(text, newCursorPosition)
    }

    override fun setComposingRegion(start: Int, end: Int): Boolean = edit {
        state.setComposingRegion(start, end)
    }

    override fun finishComposingText(): Boolean = edit { state.finishComposingText() }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean = edit {
        state.deleteSurroundingText(beforeLength, afterLength)
    }

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
        edit {
            state.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
        }

    override fun setSelection(start: Int, end: Int): Boolean = edit {
        state.setSelection(start, end)
    }

    override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
        if (n <= 0) return ""
        val text = state.text
        val at = state.selection.min
        return text.substring(at - minOf(n, at), at)
    }

    override fun getTextAfterCursor(n: Int, flags: Int): CharSequence {
        if (n <= 0) return ""
        val text = state.text
        val at = state.selection.max
        return text.substring(at, at + minOf(n, text.length - at))
    }

    override fun getSelectedText(flags: Int): CharSequence? {
        val sel = state.selection
        return if (sel.collapsed) null else state.text.substring(sel.min, sel.max)
    }

    override fun getCursorCapsMode(reqModes: Int): Int =
        TextUtils.getCapsMode(state.text, state.selection.min, reqModes)

    override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText =
        ExtractedText().apply {
            // Extract (fullscreen) mode is turned off in EditorInfo; this answers IMEs that ask
            // anyway.
            text = state.text
            startOffset = 0
            partialStartOffset = -1
            partialEndOffset = -1
            selectionStart = state.selection.start
            selectionEnd = state.selection.end
            this.flags = if (field.singleLine) ExtractedText.FLAG_SINGLE_LINE else 0
        }

    override fun performEditorAction(editorAction: Int): Boolean {
        if (closed) return false
        host.imeActionWithOrigin(field, editorAction, ChangeOrigin.Person)
        return true
    }

    override fun performContextMenuAction(id: Int): Boolean =
        !closed && host.contextMenuActionWithOrigin(field, id, ChangeOrigin.Person)

    override fun sendKeyEvent(event: KeyEvent): Boolean {
        if (closed) return false
        if (event.action == KeyEvent.ACTION_DOWN) host.editKey(field, event)
        return true
    }

    override fun commitCompletion(text: CompletionInfo?): Boolean = false

    override fun commitCorrection(correctionInfo: CorrectionInfo?): Boolean = !closed

    override fun clearMetaKeyStates(states: Int): Boolean = true

    override fun reportFullscreenMode(enabled: Boolean): Boolean = false

    override fun performPrivateCommand(action: String?, data: Bundle?): Boolean = false

    // Cursor anchor info (CJK candidate windows, stylus handwriting): later.
    override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean = false

    override fun getHandler(): Handler? = null

    override fun closeConnection() {
        if (closed) return
        while (batchDepth > 0) endBatchEdit()
        withChangeOrigin(ChangeOrigin.Person) { state.finishComposingText() }
        closed = true
    }

    override fun commitContent(
        inputContentInfo: InputContentInfo,
        flags: Int,
        opts: Bundle?,
    ): Boolean = false
}
