package crow.ui

import crow.runtime.LocalBack
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.onBack
import crow.signals.Lane
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.derived
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.runWithOwner
import crow.ui.node.LNode
import crow.ui.node.TextSelectionController
import crow.ui.node.contentInsetLeft
import crow.ui.node.contentInsetTop
import crow.ui.node.selectionDisabled
import crow.ui.node.textSelection

/** Whether the text here is already inside a [SelectionContainer], whose selection covers it. */
internal val LocalInSelectionContainer: crow.signals.Context<Boolean> = contextOf(false)

/** Reads and changes what's selected in a [SelectionContainer]. */
public class SelectionContainerState {
    private val version = externalSignal(0, lane = Lane.Immediate)
    private var controller: TextSelectionController? = null

    /**
     * The selected text as it reads on screen, with line breaks between paragraphs (`""` when
     * nothing is selected). Tracked.
     */
    public val selectedText: Read<String> =
        derived(lazy = true) {
            version.value
            controller?.text().orEmpty()
        }

    /** Whether anything is selected. Tracked. */
    public val hasSelection: Boolean
        get() {
            version.value
            return controller?.isActive == true
        }

    /** Selects all the text in the container. */
    public fun selectAll() {
        controller?.selectAll(byPerson = false)
    }

    /**
     * Selects the first place that reads [text], ignoring case, and scrolls up or down to it when
     * it's out of view: a search result opening on its words. Text split over two [Text]s isn't
     * found. Returns `false` when it's nowhere here, or not laid out yet.
     */
    public fun find(text: String): Boolean = controller?.find(text) == true

    /** Selects nothing. */
    public fun clear() {
        controller?.clear(byPerson = false)
    }

    internal fun attach(controller: TextSelectionController) {
        this.controller = controller
    }

    internal fun detach(controller: TextSelectionController) {
        if (this.controller === controller) this.controller = null
        changed()
    }

    internal fun changed() {
        version.value = version.peek() + 1
    }
}

/**
 * Lets people select the text in [content], across as many [Text]s as it has: a long press picks a
 * word, dragging on or moving the handles takes more, and Android's menu copies or shares it, or
 * hands it to another app (Translate). Put one around what belongs together: an article, a message.
 * In a list, put it inside the item: text that scrolls out of a lazy list is no longer there to
 * select.
 *
 * A container inside another is part of the outer one's selection. The labels of buttons and other
 * clickables aren't selected, nor is anything under [Modifier.disableSelection].
 */
@Ui
public fun SelectionContainer(
    @Once modifier: Modifier = Modifier,
    @Once state: SelectionContainerState = SelectionContainerState(),
    content: @Ui () -> Unit,
) {
    if (LocalInSelectionContainer.current) {
        if (modifier === Modifier) content() else Box(modifier) { content() }
    } else {
        Box(modifier.then(selectionModifier(state))) {
            LocalInSelectionContainer(true) { content() }
        }
    }
}

/** Keeps the text in this out of the selection around it (a code block's language label). */
public fun Modifier.disableSelection(): Modifier = DisableSelectionModifier(this)

internal class DisableSelectionModifier(outer: Modifier) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.selectionDisabled = true
    }
}

private fun selectionModifier(state: SelectionContainerState): Modifier =
    SelectionModifier(Modifier, state, LocalTextSelectionColors.current)

private class SelectionModifier(
    outer: Modifier,
    private val state: SelectionContainerState,
    private val colors: Read<TextSelectionColors>?,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val controller = TextSelectionController(node, colors) { state.changed() }
        node.textSelection = controller
        val back = backRegistration(controller)
        val owner = currentOwner()
        controller.onFirstSelection = {
            back?.invoke()
            if (owner != null && !owner.isDisposed) {
                runWithOwner(owner) { handles(controller, node).applyTo(node, env) }
            }
        }
        state.attach(controller)
        onCleanup {
            controller.clear(byPerson = false)
            state.detach(controller)
        }
    }

    /** The handles, over the text: they hang below their line, where the next text is. */
    private fun handles(controller: TextSelectionController, node: LNode): Modifier =
        Modifier.drawWithContent {
            drawContent()
            if (controller.isActive) {
                val at = IntArray(2)
                node.positionInRoot(at)
                controller.drawHandles(
                    canvas,
                    -(at[0] + node.contentInsetLeft).toFloat(),
                    -(at[1] + node.contentInsetTop).toFloat(),
                )
            }
        }
}

/**
 * What makes system back drop a selection before it leaves the screen. Registered at the first
 * selection: most text never has one.
 */
internal fun backRegistration(controller: TextSelectionController): (() -> Unit)? {
    if (LocalBack.current == null) return null
    val owner = currentOwner()
    return {
        if (owner != null && !owner.isDisposed) {
            runWithOwner(owner) {
                onBack(enabled = { controller.isActive }) { controller.clear(byPerson = true) }
            }
        }
    }
}
