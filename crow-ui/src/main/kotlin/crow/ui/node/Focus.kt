package crow.ui.node

/**
 * Manages single-node input focus within one `CrowView` (RFC §8.5).
 *
 * Tracks at most one focused [LNode] at a time across focusable nodes (such as text fields and
 * buttons). Focus moves via pointer taps, Tab/D-pad traversal, IME "Next" actions, or programmatic
 * calls, and is cleared when the focused node detaches. Focusing a [TextFieldNode] also connects
 * the Android IME through the host.
 *
 * All members must be read and called on the main thread.
 */
public class FocusManager internal constructor(private val host: PlatformHost) {
    /**
     * The currently focused [LNode], or `null` if no node in this host holds focus.
     *
     * This is an untracked field read; to react to focus changes in bindings, observe
     * [crow.style.Interaction.FOCUSED] or register a listener via [LNode.addOnFocusChanged].
     */
    public var focused: LNode? = null
        private set

    /**
     * Moves focus to [node] with `focusVisible = false` (pointer/programmatic focus).
     *
     * If [node] already holds focus, refreshes host focus (for example re-showing the soft keyboard
     * for a focused [TextFieldNode]). Must be called on the main thread.
     */
    public fun requestFocus(node: LNode): Unit = requestFocus(node, fromKeyboard = false)

    /**
     * `fromKeyboard`: focus moved by Tab or the IME's next action, so it should be visible (a focus
     * ring).
     */
    private fun requestFocus(node: LNode, fromKeyboard: Boolean) {
        val old = focused
        if (old === node) {
            host.hostFocusRefreshed(node)
            return
        }
        focused = node
        old?.notifyFocused(focused = false, visible = false)
        node.notifyFocused(focused = true, visible = fromKeyboard)
        (old as? TextFieldNode)?.let {
            it.state?.finishComposingText()
            it.isFocused = false
        }
        (node as? TextFieldNode)?.isFocused = true
        host.hostFocusMoved(old, node)
    }

    /**
     * Clears focus from the currently focused node, finishing any active IME composition and hiding
     * the soft keyboard if a [TextFieldNode] held focus. Must be called on the main thread.
     */
    public fun clearFocus() {
        val old = focused ?: return
        focused = null
        old.notifyFocused(focused = false, visible = false)
        (old as? TextFieldNode)?.let {
            it.state?.finishComposingText()
            it.isFocused = false
        }
        host.hostFocusMoved(old, null)
    }

    /**
     * Clears Crow's internal focused node when Android focus moves to another `View` (such as a
     * sibling or embedded `EditText`/`ComposeView`), finishing composing text without calling
     * `hideSoftInputFromWindow` so the newly focused view's keyboard does not flicker shut.
     *
     * Called by `CrowView` on host focus loss; must be called on the main thread.
     */
    public fun onHostFocusLost() {
        val old = focused ?: return
        focused = null
        old.notifyFocused(focused = false, visible = false)
        (old as? TextFieldNode)?.let {
            it.state?.finishComposingText()
            it.isFocused = false
        }
        host.hostFocusLostToExternalView(old)
    }

    /**
     * Focuses the first (`first = true`) or last (`first = false`) visible, non-dormant, non-inert
     * focusable node in depth-first tree order with `focusVisible = true`.
     *
     * Used when keyboard or D-pad focus enters the host. Returns `false` if no focusable node
     * exists. Must be called on the main thread.
     */
    public fun focusEdge(first: Boolean): Boolean {
        val root = host.hostRoot ?: return false
        val order = ArrayList<LNode>()
        collect(root, order)
        if (order.isEmpty()) return false
        requestFocus(if (first) order.first() else order.last(), fromKeyboard = true)
        return true
    }

    /**
     * Clears focus if [node] is currently [focused]; no-op otherwise.
     *
     * Call when [node] is detached or disposed. Must be called on the main thread.
     */
    public fun release(node: LNode) {
        if (focused === node) clearFocus()
    }

    /**
     * Moves focus to the next (`forward = true`) or previous (`forward = false`) visible,
     * non-dormant, non-inert focusable node in depth-first tree order, marking focus as visible.
     *
     * Does not wrap around; returns `false` if no focusable node exists or focus is already at the
     * boundary. Must be called on the main thread.
     */
    public fun moveFocus(forward: Boolean): Boolean {
        val root = host.hostRoot ?: return false
        val order = ArrayList<LNode>()
        collect(root, order)
        if (order.isEmpty()) return false
        val at = order.indexOfFirst { it === focused }
        val next =
            when {
                at < 0 -> if (forward) 0 else order.lastIndex
                forward -> at + 1
                else -> at - 1
            }
        if (next !in order.indices) return false
        requestFocus(order[next], fromKeyboard = true)
        return true
    }

    private fun collect(node: LNode, out: ArrayList<LNode>) {
        if (node.isHidden || node.isDormant || node.isInert || node.isUnplaced) return
        if (node.focusable) out += node
        for (i in 0 until node.childCount) collect(node.child(i), out)
    }
}
