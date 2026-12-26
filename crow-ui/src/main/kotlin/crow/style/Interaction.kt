package crow.style

import crow.signals.Lane
import crow.signals.Signal
import crow.signals.externalSignal
import crow.ui.node.LNode
import crow.ui.node.onInteractionDisabledChanged

/**
 * Reactive interaction-state bitset for one interactive node (RFC §13.1): pressed, focused,
 * focus-visible, hovered, dragged, selected, disabled, and error.
 *
 * All flags are packed into a single external signal on the immediate lane (`Lane.Immediate`, RFC
 * §5.4), so an interactive node costs one signal regardless of how many states its [Style] reads, a
 * held transition never delays press/focus feedback, and an action never stages an interaction
 * update.
 *
 * Hosts and modifiers write input-driven states ([PRESSED], [FOCUSED], [FOCUS_VISIBLE], [HOVERED],
 * [DRAGGED]); unstyled components write logical states ([SELECTED], [DISABLED], [ERROR]); styles
 * read [state] or [has] inside bindings. Read and write on the main thread only.
 */
public class Interaction {
    private var bitsValue: Int = 0
    private var bitsSignal: Signal<Int>? = null
    private var accessibilityNode: LNode? = null
    private var extraAccessibilityNodes: ArrayList<LNode>? = null
    private var interactionState: crow.ui.InteractionState? = null
    private var extraInteractionStates: ArrayList<crow.ui.InteractionState>? = null

    /**
     * Bitmask of all currently active interaction flags.
     *
     * Performs a tracked read on the immediate lane. Must be read on the main thread.
     */
    public val state: Int
        get() {
            val sig =
                bitsSignal
                    ?: externalSignal(bitsValue, lane = Lane.Immediate).also { bitsSignal = it }
            return sig.value
        }

    /**
     * Sets or clears the bit(s) in [flag].
     *
     * Also notifies attached `InteractionState` listeners when [PRESSED], [HOVERED], or [FOCUSED]
     * changes, and notifies active accessibility services when [DISABLED] changes. Must be called
     * on the main thread.
     */
    public fun set(flag: Int, on: Boolean) {
        val now = bitsValue
        val next = if (on) now or flag else now and flag.inv()
        val changed = now xor next
        if (changed == 0) return
        bitsValue = next
        bitsSignal?.value = next
        if (changed and (PRESSED or HOVERED or FOCUSED) != 0) {
            if (changed and PRESSED != 0) notifyInteractionStates(PRESSED, next and PRESSED != 0)
            if (changed and HOVERED != 0) notifyInteractionStates(HOVERED, next and HOVERED != 0)
            if (changed and FOCUSED != 0) notifyInteractionStates(FOCUSED, next and FOCUSED != 0)
        }
        if (changed and DISABLED != 0) {
            val disabled = next and DISABLED != 0
            accessibilityNode?.onInteractionDisabledChanged(disabled)
            extraAccessibilityNodes?.let { list ->
                for (i in 0 until list.size) list[i].onInteractionDisabledChanged(disabled)
            }
        }
    }

    private fun notifyInteractionStates(flag: Int, on: Boolean) {
        interactionState?.onInteractionFlagChanged(flag, on)
        extraInteractionStates?.let { list ->
            for (i in 0 until list.size) list[i].onInteractionFlagChanged(flag, on)
        }
    }

    internal fun attachInteractionState(state: crow.ui.InteractionState) {
        val current = interactionState
        if (current == null || current === state) {
            interactionState = state
            return
        }
        val list =
            extraInteractionStates
                ?: ArrayList<crow.ui.InteractionState>(2).also { extraInteractionStates = it }
        if (state !in list) list.add(state)
    }

    internal fun detachInteractionState(state: crow.ui.InteractionState) {
        if (interactionState === state) {
            val list = extraInteractionStates
            interactionState = if (!list.isNullOrEmpty()) list.removeAt(list.lastIndex) else null
            return
        }
        extraInteractionStates?.remove(state)
    }

    /**
     * Returns whether any bit in [flag] is currently set.
     *
     * Performs a tracked read of [state] on the immediate lane. Must be read on the main thread.
     */
    public fun has(flag: Int): Boolean = state and flag != 0

    /** Whether [flag] is set, without subscribing to changes (for accessibility queries). */
    internal fun peek(flag: Int): Boolean = bitsValue and flag != 0

    internal fun attachAccessibilityNode(node: LNode) {
        val current = accessibilityNode
        if (current == null || current === node) {
            accessibilityNode = node
            return
        }
        val list =
            extraAccessibilityNodes ?: ArrayList<LNode>(2).also { extraAccessibilityNodes = it }
        if (node !in list) list.add(node)
    }

    internal fun detachAccessibilityNode(node: LNode) {
        if (accessibilityNode === node) {
            val list = extraAccessibilityNodes
            accessibilityNode = if (!list.isNullOrEmpty()) list.removeAt(list.lastIndex) else null
            return
        }
        extraAccessibilityNodes?.remove(node)
    }

    public companion object {
        /** Pointer is down on the node, or a keyboard activation key is held. */
        public const val PRESSED: Int = 1

        /** Node holds input focus (keyboard, D-pad, or programmatic). */
        public const val FOCUSED: Int = 1 shl 1

        /**
         * Node holds focus triggered by non-pointer navigation (keyboard/D-pad) and should show a
         * focus indicator.
         */
        public const val FOCUS_VISIBLE: Int = 1 shl 2

        /** Pointer (mouse, trackpad, or stylus) is hovering over the node. */
        public const val HOVERED: Int = 1 shl 3

        /** Node is participating in an active drag gesture. */
        public const val DRAGGED: Int = 1 shl 4

        /** Logical selected/checked state written by components (tabs, chips, toggles). */
        public const val SELECTED: Int = 1 shl 5

        /**
         * Logical disabled state written by components; also updates accessibility enabled status.
         */
        public const val DISABLED: Int = 1 shl 6

        /** Logical validation or error state written by components (text fields, inputs). */
        public const val ERROR: Int = 1 shl 7
    }
}
