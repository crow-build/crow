package crow.ui

import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.style.Interaction
import crow.ui.node.LNode
import crow.ui.node.addOnFocusChangedWithOwner
import crow.ui.node.addOnKeyEventWithOwner
import crow.ui.node.hostFocus

internal class FocusableModifier(
    outer: Modifier,
    private val enabled: Boolean,
    private val interaction: Interaction?,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.setFocusable(enabled)
        val i = interaction ?: return
        node.addOnFocusChanged { focused, visible ->
            i.set(Interaction.FOCUSED, focused)
            i.set(Interaction.FOCUS_VISIBLE, focused && visible)
        }
    }
}

/**
 * Makes this node able to receive keyboard/programmatic focus (via Tab, D-pad, or [FocusRequester];
 * tapping does not focus it) without making it clickable (RFC §8.5). Use for focusable non-button
 * controls such as a keyboard-operable slider or an info icon with a focus-triggered tooltip.
 * Clickable nodes are already focusable.
 *
 * [enabled] is read once at mount. When [interaction] is provided, focus transitions update
 * [Interaction.FOCUSED] and [Interaction.FOCUS_VISIBLE] (set only when focus came from keyboard or
 * non-touch navigation).
 */
public fun Modifier.focusable(enabled: Boolean = true, interaction: Interaction? = null): Modifier =
    FocusableModifier(this, enabled, interaction)

internal class FocusChangedModifier(
    outer: Modifier,
    private val onChange: (Boolean) -> Unit,
    private val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.addOnFocusChangedWithOwner(
            { focused, _ -> onChange(focused) },
            owner ?: crow.signals.currentOwner(),
        )
    }
}

/**
 * Invokes [onFocusChanged] on the UI thread whenever this node gains or loses focus (for example,
 * validating a form field on blur; RFC §8.5).
 */
public fun Modifier.onFocusChanged(onFocusChanged: (focused: Boolean) -> Unit): Modifier =
    FocusChangedModifier(this, onFocusChanged)

internal class FocusVisibleChangedModifier(
    outer: Modifier,
    private val onChange: (Boolean) -> Unit,
    private val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        var lastVisible = false
        node.addOnFocusChangedWithOwner(
            { focused, visible ->
                val active = focused && visible
                if (active == lastVisible) return@addOnFocusChangedWithOwner
                lastVisible = active
                onChange(active)
            },
            owner ?: crow.signals.currentOwner(),
        )
    }
}

/**
 * Invokes [onChange] on the UI thread whenever this node's keyboard / focus-visible state (`focused
 * && visible`) changes, without modifying or replacing the node's [Interaction]. Programmatic focus
 * (such as [FocusRequester.requestFocus]) is not focus-visible and does not trigger [onChange].
 * Multiple observers may be attached to the same node.
 *
 * **When to use this vs [Modifier.interaction]:** a component that owns the node reads keyboard
 * focus from its own [Interaction] ([Interaction.FOCUS_VISIBLE]); an add-on modifier that decorates
 * someone else's node (such as [Modifier.tooltipTrigger]) uses [onFocusVisibleChanged] so it does
 * not detach the control's [Interaction].
 */
public fun Modifier.onFocusVisibleChanged(onChange: (visible: Boolean) -> Unit): Modifier =
    FocusVisibleChangedModifier(this, onChange)

internal class KeyEventModifier(
    outer: Modifier,
    private val handler: (PlatformKeyEvent) -> Boolean,
    private val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.addOnKeyEventWithOwner(handler, owner ?: crow.signals.currentOwner())
    }
}

/**
 * Invokes [onKeyEvent] on the UI thread for hardware key events while this node or a descendant
 * holds focus (RFC §8.5). Return `true` to consume the event.
 *
 * Events dispatch to the focused node first and bubble outward through ancestors, so a container
 * can handle shortcuts left unhandled by children. A focused text field processes editing keys
 * first and forwards only keys it does not use; unhandled keys retain their defaults (Tab moves
 * focus, Enter activates click).
 */
public fun Modifier.onKeyEvent(onKeyEvent: (event: PlatformKeyEvent) -> Boolean): Modifier =
    KeyEventModifier(this, onKeyEvent)

/**
 * Imperative handle for moving focus to or clearing focus from a node (RFC §8.5). Attach it with
 * [Modifier.focusRequester], then call [requestFocus] on the UI thread (for example, focusing a
 * search field as it expands). Focusing a text field also shows the soft keyboard.
 */
public class FocusRequester {
    internal var node: LNode? = null

    /**
     * Moves focus to the attached node if it is mounted, focusable, and neither hidden nor inert.
     * Returns `true` if focus was requested, or `false` otherwise (call after the node mounts, such
     * as from an effect reacting to visibility state). Must be called on the UI thread.
     */
    public fun requestFocus(): Boolean {
        val n = node ?: return false
        if (!n.canTakeFocus) return false
        val host = n.hostOf(n) ?: return false
        host.hostFocus.requestFocus(n)
        return true
    }

    /** Clears focus if the attached node currently holds it. Must be called on the UI thread. */
    public fun freeFocus() {
        val n = node ?: return
        n.hostOf(n)?.hostFocus?.release(n)
    }
}

internal class FocusRequesterModifier(outer: Modifier, private val requester: FocusRequester) :
    Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        requester.node = node
        if (crow.signals.currentOwner() != null) {
            crow.signals.onCleanup { if (requester.node === node) requester.node = null }
        }
    }
}

/**
 * Attaches [requester] to this node so [FocusRequester.requestFocus] can focus it (RFC §8.5). The
 * node must be focusable (clickable, a text field, or marked with [Modifier.focusable]).
 */
public fun Modifier.focusRequester(requester: FocusRequester): Modifier =
    FocusRequesterModifier(this, requester)

/**
 * Handle captured at mount via [focusController] so event handlers and effects can clear host focus
 * (finishing active IME composition and dismissing the soft keyboard) without holding a
 * [FocusRequester] for every individual field.
 */
public class FocusController internal constructor(private val env: UiEnv) {
    /**
     * Clears input focus from whichever node currently holds it on the host and hides the soft
     * keyboard if visible. Must be called on the UI thread.
     */
    public fun clearFocus() {
        val host = env.host ?: return
        host.focus.clearFocus()
        host.hideSoftInput()
    }
}

/**
 * Captures a [FocusController] bound to the current Crow host view for clearing focus and hiding
 * the soft keyboard from `onClick`, navigation, pager, or `effect` callbacks.
 */
@Ui
public fun focusController(): FocusController =
    FocusController((currentUiScope() as UiNodeScope).env)
