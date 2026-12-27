package crow.ui

import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.runtime.isLiveProp
import crow.signals.derived
import crow.signals.renderEffect
import crow.signals.untrack
import crow.style.Interaction
import crow.style.Style
import crow.style.applyStyle
import crow.style.contentColor
import crow.ui.node.LNode
import crow.ui.node.addOnHoveredChanged
import crow.ui.node.setInteraction

/**
 * Feeds the host's press, hover and focus notifications into [interaction] (presses ignored while
 * disabled).
 */
internal class InteractionModifier(outer: Modifier, private val interaction: Interaction) :
    Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) = feedInteraction(node, interaction)
}

internal fun feedInteraction(node: LNode, interaction: Interaction) {
    val existing = node.extOrNull?.interaction
    if (existing != null && existing !== interaction && node.extOrNull?.feedsInteraction == true) {
        // A second Interaction is stacked on the same node (e.g. control + tooltip): the previous
        // one keeps hover and focus through listeners. Press goes to the newest only, as it always
        // has: an explicit `.indication()` takes the press from the control's default indication.
        node.addOnHoveredChanged { hovered ->
            existing.set(Interaction.HOVERED, hovered && !existing.has(Interaction.DISABLED))
        }
        node.addOnFocusChanged { focused, visible ->
            existing.set(Interaction.FOCUSED, focused)
            existing.set(Interaction.FOCUS_VISIBLE, focused && visible)
        }
    }
    node.setInteraction(interaction, feedInput = true)
}

/**
 * Connects this node's pointer and focus notifications to [interaction]: [Interaction.PRESSED]
 * (from touch handling, suppressed while [Interaction.DISABLED] is set), [Interaction.HOVERED]
 * (from pointer hover, also suppressed while disabled), [Interaction.FOCUSED], and
 * [Interaction.FOCUS_VISIBLE] (from the focus manager; RFC §13.1).
 *
 * Unstyled components apply this automatically; attach it yourself when styling a custom
 * interactive node.
 */
public fun Modifier.interaction(interaction: Interaction): Modifier =
    InteractionModifier(this, interaction)

/**
 * Unstyled button (RFC §13.1): provides click behavior, interaction states, focus, semantics, and
 * [LocalIndication] feedback with no visual chrome of its own; visual appearance comes from
 * [style].
 *
 * Taps invoke [onClick] on the UI thread unless [enabled] is `false` (disabling clears any
 * in-progress press). [interaction] tracks pressed, hovered, focused, focus-visible, and disabled
 * states for [style]'s state blocks and overlays. The resolved content color and base text style
 * are provided to [content] via [LocalContentColor] and [LocalTextStyle], so descendant labels and
 * icons recolor automatically on state changes without extra bindings.
 *
 * [enabled] is a live prop tracked via a render effect; [onClick], [modifier], [style], and
 * [interaction] are `@Once` and captured at mount. Must be called on the UI thread inside a `@Ui`
 * scope.
 *
 * Design systems (such as the optional `crow-material3`) build on this component: customize a
 * button by overriding its style rather than copying component source.
 *
 * ```kotlin
 * ButtonBase(onClick = { save() }, style = Primary, enabled = canSave) { Text("Save") }
 * ```
 */
@Ui
public fun ButtonBase(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once style: Style = Style.None,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    // Disabling clears a press or hover in progress (a button disabled under the finger/pointer
    // isn't active).
    fun setEnabled(on: Boolean) {
        interaction.set(Interaction.DISABLED, !on)
        if (!on) {
            interaction.set(Interaction.PRESSED, false)
            interaction.set(Interaction.HOVERED, false)
        }
    }
    setEnabled(untrack { enabled }) // at mount, before the style's first resolve
    if (isLiveProp(enabled))
        renderEffect({ enabled }) { on, prev -> if (prev != null) setEnabled(on) }
    val textStyle = style.textStyle
    val defaultIndication = LocalIndication.current
    val scope = currentUiScope() as UiNodeScope

    fun emitButtonBody() {
        val node = LNode(LNode.BOX)
        node.contentAlignment = Alignment.Center.code
        attach(scope, node)
        modifier.applyTo(node, scope.env)
        // Clickable before the style: the whole button, its padding included, takes the tap
        // (modifier order).
        feedInteraction(node, interaction)
        applyClickable(node) { if (!interaction.peek(Interaction.DISABLED)) onClick() }
        if (defaultIndication != null) {
            applyIndication(node, scope.env, interaction, defaultIndication, onlyIfUnset = true)
        }
        if (style !== Style.None) {
            applyStyle(node, scope.env, style, interaction)
        }
        val childScope = scope.enter(node)
        if (textStyle != null) {
            LocalTextStyle(textStyle) { invokeUi(content, childScope) }
        } else {
            invokeUi(content, childScope)
        }
    }

    if (style.hasContentColor) {
        val styleContentColor = style.contentColor(interaction)
        val parentContentColor = LocalContentColor.current
        val contentColor =
            if (parentContentColor == null) {
                styleContentColor
            } else {
                derived {
                    val c = styleContentColor.value
                    if (c != Unspecified) c else parentContentColor.value
                }
            }
        LocalContentColor(contentColor) { emitButtonBody() }
    } else {
        emitButtonBody()
    }
}
