package crow.ui

import crow.runtime.Once
import crow.runtime.OutputTransformation
import crow.runtime.TextState
import crow.runtime.Ui
import crow.runtime.bindTo
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.runtime.isLiveProp
import crow.runtime.liveProp
import crow.signals.Prop
import crow.signals.Read
import crow.signals.Signal
import crow.signals.currentOwner
import crow.signals.derived
import crow.signals.latest
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.untrack
import crow.signals.untrackOr
import crow.ui.node.LNode
import crow.ui.node.TextFieldNode
import crow.ui.node.hostFocus

/** Soft keyboard input class requested from the IME for [TextField] (RFC §10). */
public enum class KeyboardType {
    /** General text keyboard. */
    Text,

    /** Whole-number numeric keypad. */
    Number,

    /** Numeric keypad with decimal separator. */
    Decimal,

    /** Telephone dialer keypad. */
    Phone,

    /** Text keyboard optimized for email addresses (`@`, `.`). */
    Email,

    /** Password keyboard (also disables copy/cut actions in [TextField]). */
    Password,

    /** Text keyboard optimized for URLs/URIs (`/`, `.`). */
    Uri,
}

/** Action button displayed on the soft keyboard for [TextField] (RFC §10). */
public enum class ImeAction {
    /** Uses [Done] for single-line fields and unspecified (newline) for multi-line fields. */
    Default,

    /** Finishes editing and clears focus by default. */
    Done,

    /** Advances focus to the next focusable node by default. */
    Next,

    /** Moves focus to the previous focusable node. */
    Previous,

    /** Triggers a search action. */
    Search,

    /** Triggers a send action. */
    Send,

    /** Triggers a navigation / go action. */
    Go,

    /** Requests no explicit IME action button. */
    None,
}

/** Automatic capitalization hint sent to the IME for [KeyboardType.Text] fields. */
public enum class Capitalization {
    /** No automatic capitalization. */
    None,

    /** Capitalize every character. */
    Characters,

    /** Capitalize the first letter of each word. */
    Words,

    /** Capitalize the first letter of each sentence. */
    Sentences,
}

/**
 * Soft keyboard and IME configuration for [TextField] (RFC §10).
 *
 * @param type Input keyboard layout class.
 * @param imeAction Action key shown on the keyboard.
 * @param capitalization Auto-capitalization mode (applied to text-class keyboards).
 * @param autoCorrect Whether auto-correction is enabled (applied when `type == KeyboardType.Text`).
 * @param learning Whether the keyboard may remember what is typed for its suggestions. Turn it off
 *   for what shouldn't come up in another app: a card number, a private note. Password fields never
 *   allow it.
 */
public data class KeyboardOptions(
    val type: KeyboardType = KeyboardType.Text,
    val imeAction: ImeAction = ImeAction.Default,
    val capitalization: Capitalization = Capitalization.None,
    val autoCorrect: Boolean = true,
    val learning: Boolean = true,
)

/**
 * Editable text input (RFC §10) backed by [state] as its immediate-lane source of truth (filters,
 * masks, and length limits live on [TextState.inputTransformation] and [TextState.maxLength] so
 * nothing can desynchronize the IME shadow buffer).
 *
 * Tapping focuses the field and places the caret; long-pressing selects a word and opens the
 * cut/copy/paste/select-all toolbar (password fields using `PasswordTransformation` or
 * [KeyboardType.Password] disable copy and cut in both the toolbar and shortcuts while keeping
 * paste); hardware keyboards and shortcuts work while focused. [onImeAction] receives the IME
 * action key first (return `true` to consume); by default [ImeAction.Next] moves focus and other
 * actions clear focus. Fills available width by default unless overridden by [modifier].
 *
 * [placeholder] renders while [state]'s text is empty. Inside [placeholder], [LocalTextStyle]
 * carries the field's initial typography with [Unspecified] color and [LocalContentColor] carries a
 * live muted color derived from the field's effective text color at reduced alpha, so theme
 * switches recolor both text and placeholder in place while explicit placeholder colors still win.
 * [outputTransformation] transforms only what is drawn (for example, password masking or phone
 * grouping) using its `OffsetMapping` for caret, selection, and tap-to-caret, while [state] and the
 * IME always operate on the raw text.
 *
 * [style] and [enabled] are live; all other parameters are `@Once` and read at mount. When
 * [style]'s color is [Unspecified], text follows [LocalContentColor] in the draw phase (like
 * [Text]); caret and selection colors follow [LocalTextSelectionColors]. Color-only theme changes
 * redraw in place, and typography changes re-measure in place without remounting or dropping IME
 * focus. Must be called on the UI thread inside a `@Ui` scope; owner cleanup detaches the
 * [TextState] listener and releases focus.
 */
@Ui
public fun TextField(
    @Once state: TextState,
    @Once modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(),
    @Once singleLine: Boolean = true,
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once interaction: crow.style.Interaction? = null,
    @Once placeholder: @Ui (() -> Unit)? = null,
    @Once outputTransformation: OutputTransformation? = null,
    enabled: Boolean = true,
) {
    val scope = currentUiScope() as UiNodeScope
    val env = scope.env
    val liveStyle = liveProp(style)
    val initialStyle = untrackOr(DefaultFieldStyle) { style }
    val contentColor = LocalContentColor.current
    val node = TextFieldNode(env.textStyle(initialStyle))
    node.width = LNode.FILL
    node.singleLine = singleLine
    node.inputType = inputTypeOf(keyboardOptions, singleLine)
    node.imeOptions =
        imeOptionsOf(keyboardOptions.imeAction, singleLine) or
            if (keyboardOptions.learning) 0 else IME_FLAG_NO_PERSONALIZED_LEARNING
    node.outputTransformation = outputTransformation
    node.state = state
    if (onImeAction != null) node.onImeAction = { action -> onImeAction(imeActionOf(action)) }
    // Focus (and presses) reach the caller's Interaction, so a style can show a focus ring.
    if (interaction != null) feedInteraction(node, interaction)
    LocalTextSelectionColors.current?.let { colors ->
        renderEffect({ colors.value }) { c, _ ->
            node.caretColor = c.caret
            node.selectionColor = c.selection
            node.invalidateDraw()
        }
    }
    // Disabled: no focus, no taps, no keyboard; accessibility services hear it's disabled.
    fun setEnabled(on: Boolean) {
        node.isDisabled = !on
        node.setFocusable(on)
        if (interaction != null) {
            interaction.set(crow.style.Interaction.DISABLED, !on)
            if (!on) {
                interaction.set(crow.style.Interaction.FOCUSED, false)
                interaction.set(crow.style.Interaction.FOCUS_VISIBLE, false)
                interaction.set(crow.style.Interaction.PRESSED, false)
            }
        }
    }
    setEnabled(untrack { enabled })
    if (isLiveProp(enabled))
        renderEffect({ enabled }) { on, prev -> if (prev != null) setEnabled(on) }
    val brushOwner = currentOwner()
    if (initialStyle.brush != null) node.textNode.setBrush(initialStyle.brush, brushOwner)
    emit(scope, node, modifier)
    if (placeholder != null) {
        val holder = LNode(LNode.BOX)
        node.placeholderNode = holder
        LocalContentColor(placeholderContentColor(initialStyle, liveStyle, contentColor)) {
            LocalTextStyle(placeholderStyle(initialStyle)) {
                invokeUi(placeholder, scope.enter(holder))
            }
        }
    }
    // As in Text: styles are cached per value, so the effect's first run is a no-op.
    if (liveStyle != null) {
        renderEffect({ liveStyle.get() }) { s, _ ->
            node.setTextStyle(env.textStyle(s))
            node.textNode.setBrush(s.brush, brushOwner)
        }
    }
    if (contentColor != null)
        renderEffect({ contentColor.value }) { c, _ -> node.setContentColor(c) }
    // TextState is the source of truth: follow every committed change (text, caret, composition).
    val stop = state.addChangeListener {
        node.stateChanged()
    }
    onCleanup {
        stop()
        node.hostOf(node)?.hostFocus?.release(node)
    }
}

/**
 * The placeholder's text style: the field's typography with [Unspecified] color so a bare
 * `Text("…")` placeholder takes the live muted [LocalContentColor] while explicit `color` or
 * `style.color` on placeholder text still overrides it.
 */
private fun placeholderStyle(fieldStyle: TextStyle): TextStyle =
    if (fieldStyle.color == Unspecified && fieldStyle.brush == null) {
        fieldStyle
    } else {
        fieldStyle.copy(color = Unspecified, brush = null)
    }

/**
 * A live [Read] of the placeholder's muted color, derived from the field's effective text color
 * (`style.color`, else [content], else black) at reduced alpha. Allocates no reactive node when
 * neither the style nor [content] can change.
 */
private fun placeholderContentColor(
    initialStyle: TextStyle,
    liveStyle: Prop<TextStyle>?,
    content: Read<Int>?,
): Read<Int> {
    if (liveStyle == null) {
        if (initialStyle.color != Unspecified) return ConstantRead(muteColor(initialStyle.color))
        if (content == null) return ConstantRead(muteColor(DEFAULT_TEXT_COLOR))
        return derived { muteColor(resolveColor(content.value)) }
    }
    return derived {
        val styleColor = liveStyle.get().color
        val base =
            if (styleColor != Unspecified) styleColor
            else resolveColor(content?.value ?: Unspecified)
        muteColor(base)
    }
}

private fun resolveColor(color: Int): Int = if (color != Unspecified) color else DEFAULT_TEXT_COLOR

/** Scales [color]'s alpha by [PLACEHOLDER_ALPHA]/255 (opaque -> 0x88; translucent stays dimmer). */
private fun muteColor(color: Int): Int {
    val alpha = ((color ushr 24) * PLACEHOLDER_ALPHA + 127) / 255
    return (alpha shl 24) or (color and 0x00FFFFFF)
}

private class ConstantRead<out T>(override val value: T) : Read<T> {
    override fun peek(): T = value
}

private const val DEFAULT_TEXT_COLOR: Int = 0xFF000000.toInt()
private const val PLACEHOLDER_ALPHA: Int = 0x88

/** The fallback style when a live style isn't ready at mount. */
private val DefaultFieldStyle = TextStyle()

/**
 * Convenience [TextField] bound two-way to a [Signal] (RFC §10) via an internal [TextState] and
 * [TextState.bindTo]: typing writes [value] immediately without a feedback loop, and external
 * writes to [value] apply as minimal edits that keep the common prefix and suffix so the caret
 * stays in place and the IME restarts only if the edit overlaps its composition. [style] defaults
 * to [LocalTextStyle] and is live, following [LocalContentColor] when its color is [Unspecified],
 * as on the [TextState] overload.
 *
 * Use this for simple form fields that only need the text as a [Signal]; pass a [TextState] to
 * [TextField] instead when you need [TextState.inputTransformation], [TextState.maxLength],
 * selection/composition access, or undo/redo. Do not filter input by rewriting [value] in an effect
 * (an `onValueChange`-style rewrite desynchronizes the IME's shadow buffer and composing span);
 * filtering is [TextState.inputTransformation]'s job.
 */
@Ui
public fun TextField(
    @Once value: Signal<String>,
    @Once modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(),
    @Once singleLine: Boolean = true,
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once interaction: crow.style.Interaction? = null,
    @Once placeholder: @Ui (() -> Unit)? = null,
    @Once outputTransformation: OutputTransformation? = null,
    enabled: Boolean = true,
) {
    val state = TextState(latest { value.peek() })
    state.bindTo(value)
    TextField(
        state,
        modifier,
        style,
        keyboardOptions,
        singleLine,
        onImeAction,
        interaction,
        placeholder,
        outputTransformation,
        enabled,
    )
}

private fun inputTypeOf(options: KeyboardOptions, singleLine: Boolean): Int {
    var type =
        when (options.type) {
            KeyboardType.Text -> INPUT_TYPE_CLASS_TEXT
            KeyboardType.Number -> INPUT_TYPE_CLASS_NUMBER
            KeyboardType.Decimal -> INPUT_TYPE_CLASS_NUMBER or INPUT_TYPE_NUMBER_FLAG_DECIMAL
            KeyboardType.Phone -> INPUT_TYPE_CLASS_PHONE
            KeyboardType.Email -> INPUT_TYPE_CLASS_TEXT or INPUT_TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            KeyboardType.Password -> INPUT_TYPE_CLASS_TEXT or INPUT_TYPE_TEXT_VARIATION_PASSWORD
            KeyboardType.Uri -> INPUT_TYPE_CLASS_TEXT or INPUT_TYPE_TEXT_VARIATION_URI
        }
    if (type and INPUT_TYPE_MASK_CLASS == INPUT_TYPE_CLASS_TEXT) {
        type =
            type or
                when (options.capitalization) {
                    Capitalization.None -> 0
                    Capitalization.Characters -> INPUT_TYPE_TEXT_FLAG_CAP_CHARACTERS
                    Capitalization.Words -> INPUT_TYPE_TEXT_FLAG_CAP_WORDS
                    Capitalization.Sentences -> INPUT_TYPE_TEXT_FLAG_CAP_SENTENCES
                }
        if (options.autoCorrect && options.type == KeyboardType.Text)
            type = type or INPUT_TYPE_TEXT_FLAG_AUTO_CORRECT
        if (!singleLine) type = type or INPUT_TYPE_TEXT_FLAG_MULTI_LINE
    }
    return type
}

private fun imeOptionsOf(action: ImeAction, singleLine: Boolean): Int =
    when (action) {
        ImeAction.Default -> if (singleLine) IME_ACTION_DONE else IME_ACTION_UNSPECIFIED
        ImeAction.Done -> IME_ACTION_DONE
        ImeAction.Next -> IME_ACTION_NEXT
        ImeAction.Previous -> IME_ACTION_PREVIOUS
        ImeAction.Search -> IME_ACTION_SEARCH
        ImeAction.Send -> IME_ACTION_SEND
        ImeAction.Go -> IME_ACTION_GO
        ImeAction.None -> IME_ACTION_NONE
    }

private fun imeActionOf(action: Int): ImeAction =
    when (action) {
        IME_ACTION_DONE -> ImeAction.Done
        IME_ACTION_NEXT -> ImeAction.Next
        IME_ACTION_PREVIOUS -> ImeAction.Previous
        IME_ACTION_SEARCH -> ImeAction.Search
        IME_ACTION_SEND -> ImeAction.Send
        IME_ACTION_GO -> ImeAction.Go
        IME_ACTION_NONE -> ImeAction.None
        else -> ImeAction.Default
    }

private const val INPUT_TYPE_MASK_CLASS = 0x0000000f
private const val INPUT_TYPE_CLASS_TEXT = 0x00000001
private const val INPUT_TYPE_CLASS_NUMBER = 0x00000002
private const val INPUT_TYPE_CLASS_PHONE = 0x00000003
private const val INPUT_TYPE_NUMBER_FLAG_DECIMAL = 0x00002000
private const val INPUT_TYPE_TEXT_VARIATION_URI = 0x00000010
private const val INPUT_TYPE_TEXT_VARIATION_EMAIL_ADDRESS = 0x00000020
private const val INPUT_TYPE_TEXT_VARIATION_PASSWORD = 0x00000080
private const val INPUT_TYPE_TEXT_FLAG_CAP_CHARACTERS = 0x00001000
private const val INPUT_TYPE_TEXT_FLAG_CAP_WORDS = 0x00002000
private const val INPUT_TYPE_TEXT_FLAG_CAP_SENTENCES = 0x00004000
private const val INPUT_TYPE_TEXT_FLAG_AUTO_CORRECT = 0x00008000
private const val INPUT_TYPE_TEXT_FLAG_MULTI_LINE = 0x00020000
private const val IME_ACTION_UNSPECIFIED = 0x00000000
private const val IME_ACTION_NONE = 0x00000001
private const val IME_ACTION_GO = 0x00000002
private const val IME_ACTION_SEARCH = 0x00000003
private const val IME_ACTION_SEND = 0x00000004
private const val IME_ACTION_NEXT = 0x00000005
private const val IME_ACTION_DONE = 0x00000006
private const val IME_ACTION_PREVIOUS = 0x00000007
private const val IME_FLAG_NO_PERSONALIZED_LEARNING = 0x01000000
