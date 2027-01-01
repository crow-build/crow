package crow.ui.node

/**
 * Internal hook attached to a roving container and its member items so [FocusManager] collapses
 * each composite group to a single Tab stop and recovers focus when the focused item disables or
 * unmounts without clearing [LNode.focusable].
 */
internal interface RovingGroupDelegate {
    /**
     * Resolves the single node representing this group when focus enters from outside (`forward` is
     * `true` for Tab / `focusEdge(true)`, `false` for Shift+Tab / `focusEdge(false)`), or `null`
     * when the group has no enabled items.
     */
    fun tabStopForEntry(forward: Boolean): LNode?

    /**
     * Called when [node] (which held focus with [focusVisible]) is disabled or released. Returns
     * `true` if focus was moved to an enabled sibling (so [FocusManager] should not clear focus),
     * or `false` to let [FocusManager] clear focus normally.
     */
    fun recoverFocusFrom(node: LNode, focusVisible: Boolean): Boolean

    /**
     * Called when Tab enters a virtualized roving container whose target item is currently
     * unmounted (sentinel entry). Returns `true` if the delegate took ownership of scrolling the
     * target into view and focusing it once placed.
     */
    fun onSentinelFocused(fromKeyboard: Boolean): Boolean

    /** Focuses the group's first or last enabled item; `false` when it has none. */
    fun focusEdge(first: Boolean, fromKeyboard: Boolean): Boolean
}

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

    /** Whether the currently [focused] node received focus from keyboard/D-pad navigation. */
    internal var focusedVisible: Boolean = false
        private set

    /**
     * Moves focus to [node] with `focusVisible = false` (pointer/programmatic focus).
     *
     * If [node] already holds focus, refreshes host focus (for example re-showing the soft keyboard
     * for a focused [TextFieldNode]). Must be called on the main thread.
     */
    public fun requestFocus(node: LNode): Unit = requestFocus(node, fromKeyboard = false)

    /**
     * `fromKeyboard`: focus moved by Tab, arrows/D-pad, typeahead, or the IME's next action, so it
     * should be visible (a focus ring).
     */
    internal fun requestFocus(node: LNode, fromKeyboard: Boolean) {
        val sentinel = node.rovingContainer
        if (sentinel != null && !node.focusable) {
            val before = focused
            // The group may focus its item now or once it is placed. While it waits, nothing keeps
            // focus; if it declines, the focus that was there stays.
            if (sentinel.onSentinelFocused(fromKeyboard) && focused === before) clearFocus()
            return
        }
        val old = focused
        if (old === node) {
            if (fromKeyboard && !focusedVisible) {
                focusedVisible = true
                node.notifyFocused(focused = true, visible = true)
            }
            host.hostFocusRefreshed(node)
            return
        }
        focused = node
        focusedVisible = fromKeyboard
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
        focusedVisible = false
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
        focusedVisible = false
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
        collect(root, order, forward = first, HashSet())
        if (order.isEmpty()) return false
        requestFocus(if (first) order.first() else order.last(), fromKeyboard = true)
        return true
    }

    /**
     * Clears focus if [node] is currently [focused]; no-op otherwise. If [node] belongs to a roving
     * focus group, attempts to recover focus to an enabled sibling first.
     *
     * Call when [node] is disabled, detached, or disposed. Must be called on the main thread.
     */
    public fun release(node: LNode) {
        if (focused !== node) return
        val group = node.rovingGroup
        if (group != null && group.recoverFocusFrom(node, focusedVisible)) return
        clearFocus()
    }

    /**
     * Moves focus to the next (`forward = true`) or previous (`forward = false`) visible,
     * non-dormant, non-inert focusable node in depth-first tree order, marking focus as visible.
     *
     * Composite widgets using roving focus contribute at most one entry to the Tab order. Does not
     * wrap around; returns `false` if no focusable node exists or focus is already at the boundary.
     * Must be called on the main thread.
     */
    public fun moveFocus(forward: Boolean): Boolean {
        val root = host.hostRoot ?: return false
        val order = ArrayList<LNode>()
        collect(root, order, forward = forward, HashSet())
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

    private fun collect(
        node: LNode,
        out: ArrayList<LNode>,
        forward: Boolean,
        emittedGroups: HashSet<RovingGroupDelegate>,
    ) {
        if (node.isHidden || node.isDormant || node.isInert || node.isUnplaced) return

        val itemGroup = node.rovingGroup
        if (itemGroup != null) {
            if (emittedGroups.add(itemGroup)) {
                val cur = focused
                if (cur != null && cur.rovingGroup === itemGroup && cur.canTakeFocus) {
                    out += cur
                } else {
                    itemGroup.tabStopForEntry(forward)?.let { out += it }
                }
            }
        } else if (node.focusable) {
            out += node
        }

        SemanticsTree.forEachVisualChild(node) { child ->
            collect(child, out, forward, emittedGroups)
        }

        val containerGroup = node.rovingContainer
        if (containerGroup != null && emittedGroups.add(containerGroup)) {
            val cur = focused
            if (cur != null && cur.rovingGroup === containerGroup && cur.canTakeFocus) {
                out += cur
            } else {
                containerGroup.tabStopForEntry(forward)?.let { out += it }
            }
        }
    }
}
