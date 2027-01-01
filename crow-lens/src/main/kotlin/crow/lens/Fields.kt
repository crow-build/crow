package crow.lens

import crow.color.withAlpha
import crow.motion.animateFloat
import crow.runtime.InputTransformation
import crow.runtime.Once
import crow.runtime.OutputTransformation
import crow.runtime.TextState
import crow.runtime.Ui
import crow.runtime.bindTo
import crow.runtime.isLiveProp
import crow.signals.Read
import crow.signals.Signal
import crow.signals.derived
import crow.signals.getValue
import crow.signals.latest
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import crow.symbols.Symbols
import crow.symbols.rounded.Cancel
import crow.symbols.rounded.Search
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.ContinuousCornerShape
import crow.ui.Dp
import crow.ui.Icon
import crow.ui.ImeAction
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.LiveRegion
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Shape
import crow.ui.Stroke
import crow.ui.Text
import crow.ui.TextField as CoreTextField
import crow.ui.TextStyle
import crow.ui.VerticalScroll
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.clip
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxWidth
import crow.ui.focusRequester
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.heightIn
import crow.ui.minimumTouchTarget
import crow.ui.onPlaced
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import crow.ui.weight
import crow.ui.width

private val InputShape: Shape = ContinuousCornerShape(LensRadius.md)
private val RingWidth: Dp = 3.dp
private const val DISABLED_ALPHA: Float = 0.45f
private const val LINE_HEIGHT_MULTIPLIER: Float = 1.2f
private val OtpSlotHeight: Dp = 50.dp
private val OtpTotalHeight: Dp = Dp(OtpSlotHeight.value + RingWidth.value * 2f)

/**
 * The 3 dp ring around a focused field, drawn just outside it like shadcn/ui's: it takes no room,
 * so a field lines up with the buttons and rows around it.
 */
private fun Modifier.focusRing(@Once alpha: Read<Float>, @Once hasError: () -> Boolean): Modifier {
    var strokeWidth = -1f
    var stroke = Stroke(1f)
    return drawBehind {
        val visible = alpha.value
        if (visible > 0.005f) {
            val ringPx = RingWidth.toPx()
            if (ringPx != strokeWidth) {
                strokeWidth = ringPx
                stroke = Stroke(ringPx)
            }
            val half = ringPx * 0.5f
            val color =
                if (hasError()) Lens.colors.destructive.withAlpha(0.4f) else Lens.colors.ring
            drawRoundRect(
                color = scaleAlpha(color, visible),
                cornerRadius = (LensRadius.md.value + 1.5f).dp.toPx(),
                left = -half,
                top = -half,
                right = width + half,
                bottom = height + half,
                style = stroke,
                continuous = true,
            )
        }
    }
}

/**
 * Lens's single-line form field (shadcn/ui's `Input`): a 1 dp [LensColors.border] around a rounded
 * surface, a 3 dp [LensColors.ring] that fades in on focus, [LensColors.destructive] border and an
 * error message when [error] is non-null, optional [leading] and [trailing] slots, and a muted
 * non-interactive disabled look.
 *
 * Pass a [TextState] when you need [TextState.inputTransformation], [TextState.maxLength],
 * selection, or undo/redo; use the [Signal] overload for simple string state.
 */
@Ui
public fun Input(
    @Once state: TextState,
    @Once modifier: Modifier = Modifier,
    @Once placeholder: String? = null,
    enabled: Boolean = true,
    error: String? = null,
    @Once leading: (@Ui () -> Unit)? = null,
    @Once trailing: (@Ui () -> Unit)? = null,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(),
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once outputTransformation: OutputTransformation? = null,
    @Once interaction: Interaction = Interaction(),
) {
    syncErrorFlag(interaction, hasError = { error != null }, isLiveError = isLiveProp(error))
    val ringAlpha: Read<Float> =
        animateFloat(LensMotion.snappy) {
            if (enabled && interaction.has(Interaction.FOCUSED)) 1f else 0f
        }
    val textColor: Read<Int> = derived {
        if (enabled) Lens.colors.label else Lens.colors.tertiaryLabel
    }
    val slotColor: Read<Int> = derived {
        when {
            !enabled -> Lens.colors.tertiaryLabel
            error != null -> Lens.colors.destructive
            else -> Lens.colors.secondaryLabel
        }
    }
    val borderColor: Read<Int> = derived {
        when {
            !enabled -> Lens.colors.border
            error != null -> Lens.colors.destructive
            interaction.has(Interaction.FOCUSED) -> Lens.colors.accent
            else -> Lens.colors.border
        }
    }
    val containerColor: Read<Int> = derived {
        if (enabled) Lens.colors.tertiaryBackground else Lens.colors.tertiaryFill
    }

    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().focusRing(ringAlpha) { error != null }) {
            Row(
                Modifier.fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .background(containerColor.value, InputShape)
                    .border(1.dp, borderColor.value, InputShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (leading != null) {
                    Box(Modifier.padding(end = 8.dp)) {
                        LocalContentColor(slotColor) { leading() }
                    }
                }
                Box(Modifier.weight(1f)) {
                    LensFieldInput(
                        state = state,
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth().semantics { error { error } },
                        textColor = textColor,
                        textStyle = Lens.typography.body,
                        placeholder = placeholder,
                        keyboardOptions = keyboardOptions,
                        singleLine = true,
                        onImeAction = onImeAction,
                        interaction = interaction,
                        outputTransformation = outputTransformation,
                    )
                }
                if (trailing != null) {
                    Box(Modifier.padding(start = 8.dp)) {
                        LocalContentColor(slotColor) { trailing() }
                    }
                }
            }
        }
        ErrorMessage(error = error, startPadding = 4.dp)
    }
}

/**
 * Convenience [Input] bound two-way to a [Signal] of `String` through an internal [TextState] and
 * [TextState.bindTo]. Use the [TextState] overload when you need input filters, max length, or
 * undo.
 */
@Ui
public fun Input(
    @Once value: Signal<String>,
    @Once modifier: Modifier = Modifier,
    @Once placeholder: String? = null,
    enabled: Boolean = true,
    error: String? = null,
    @Once leading: (@Ui () -> Unit)? = null,
    @Once trailing: (@Ui () -> Unit)? = null,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(),
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once outputTransformation: OutputTransformation? = null,
    @Once interaction: Interaction = Interaction(),
) {
    val state = TextState(latest { value.peek() })
    state.bindTo(value)
    Input(
        state = state,
        modifier = modifier,
        placeholder = placeholder,
        enabled = enabled,
        error = error,
        leading = leading,
        trailing = trailing,
        keyboardOptions = keyboardOptions,
        onImeAction = onImeAction,
        outputTransformation = outputTransformation,
        interaction = interaction,
    )
}

/**
 * Lens's multi-line form field (shadcn/ui's `Textarea`): grows from [minLines] up to [maxLines] as
 * text wraps or newlines are entered, then scrolls vertically inside the capped height. Shares
 * [Input]'s 1 dp border, animated 3 dp focus ring, error state and disabled look.
 */
@Ui
public fun TextArea(
    @Once state: TextState,
    @Once modifier: Modifier = Modifier,
    @Once placeholder: String? = null,
    @Once minLines: Int = 3,
    @Once maxLines: Int = 6,
    enabled: Boolean = true,
    error: String? = null,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(),
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once interaction: Interaction = Interaction(),
) {
    syncErrorFlag(interaction, hasError = { error != null }, isLiveError = isLiveProp(error))
    val ringAlpha: Read<Float> =
        animateFloat(LensMotion.snappy) {
            if (enabled && interaction.has(Interaction.FOCUSED)) 1f else 0f
        }
    val borderColor: Read<Int> = derived {
        when {
            !enabled -> Lens.colors.border
            error != null -> Lens.colors.destructive
            interaction.has(Interaction.FOCUSED) -> Lens.colors.accent
            else -> Lens.colors.border
        }
    }
    val containerColor: Read<Int> = derived {
        if (enabled) Lens.colors.tertiaryBackground else Lens.colors.tertiaryFill
    }

    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().focusRing(ringAlpha) { error != null }) {
            Box(
                Modifier.fillMaxWidth()
                    .background(containerColor.value, InputShape)
                    .border(1.dp, borderColor.value, InputShape)
                    .clip(InputShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                GrowingInput(
                    state = state,
                    enabled = enabled,
                    modifier = Modifier.semantics { error { error } },
                    placeholder = placeholder,
                    minLines = minLines,
                    maxLines = maxLines,
                    keyboardOptions = keyboardOptions,
                    onImeAction = onImeAction,
                    interaction = interaction,
                )
            }
        }
        ErrorMessage(error = error, startPadding = 4.dp)
    }
}

/** A multi-line input that grows with its text from [minLines] to [maxLines], then scrolls. */
@Ui
private fun GrowingInput(
    @Once state: TextState,
    enabled: Boolean,
    @Once modifier: Modifier,
    @Once placeholder: String?,
    @Once minLines: Int,
    @Once maxLines: Int,
    @Once keyboardOptions: KeyboardOptions,
    @Once onImeAction: ((ImeAction) -> Boolean)?,
    @Once interaction: Interaction,
) {
    require(minLines >= 1) { "minLines must be >= 1, got $minLines" }
    require(maxLines >= minLines) { "maxLines ($maxLines) must be >= minLines ($minLines)" }
    val textColor: Read<Int> = derived {
        if (enabled) Lens.colors.label else Lens.colors.tertiaryLabel
    }
    val bodyStyle = Lens.typography.body
    // A typography of one's own may leave the line height to the font.
    val lineHeightDp =
        if (bodyStyle.lineHeightSp.isNaN()) bodyStyle.fontSizeSp * LINE_HEIGHT_MULTIPLIER
        else bodyStyle.lineHeightSp
    val minHeight = (minLines * lineHeightDp).dp
    val maxHeight = (maxLines * lineHeightDp).dp
    VerticalScroll(Modifier.fillMaxWidth().heightIn(min = minHeight, max = maxHeight)) {
        LensFieldInput(
            state = state,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().then(modifier),
            textColor = textColor,
            textStyle = bodyStyle,
            placeholder = placeholder,
            keyboardOptions = keyboardOptions,
            singleLine = false,
            onImeAction = onImeAction,
            interaction = interaction,
            outputTransformation = null,
        )
    }
}

/**
 * Convenience [TextArea] bound two-way to a [Signal] of `String` through an internal [TextState]
 * and [TextState.bindTo].
 */
@Ui
public fun TextArea(
    @Once value: Signal<String>,
    @Once modifier: Modifier = Modifier,
    @Once placeholder: String? = null,
    @Once minLines: Int = 3,
    @Once maxLines: Int = 6,
    enabled: Boolean = true,
    error: String? = null,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(),
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once interaction: Interaction = Interaction(),
) {
    val state = TextState(latest { value.peek() })
    state.bindTo(value)
    TextArea(
        state = state,
        modifier = modifier,
        placeholder = placeholder,
        minLines = minLines,
        maxLines = maxLines,
        enabled = enabled,
        error = error,
        keyboardOptions = keyboardOptions,
        onImeAction = onImeAction,
        interaction = interaction,
    )
}

/**
 * Borderless inline text field designed for a [ListGroup] row: a fixed-width [label] column beside
 * the editable field, an optional [trailing] slot, and an inset hairline [divider] underneath (turn
 * off [divider] on the last row of the group).
 */
@Ui
public fun ListTextField(
    @Once label: String,
    @Once state: TextState,
    @Once modifier: Modifier = Modifier,
    @Once placeholder: String? = null,
    @Once labelWidth: Dp = 96.dp,
    enabled: Boolean = true,
    @Once trailing: (@Ui () -> Unit)? = null,
    @Once divider: Boolean = true,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(),
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once outputTransformation: OutputTransformation? = null,
    @Once interaction: Interaction = Interaction(),
) {
    val labelColor: Read<Int> = derived {
        if (enabled) Lens.colors.label else Lens.colors.tertiaryLabel
    }
    val textColor: Read<Int> = derived {
        if (enabled) Lens.colors.label else Lens.colors.tertiaryLabel
    }
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(labelWidth).padding(end = 12.dp)) {
                LocalContentColor(labelColor) {
                    Text(label, style = Lens.typography.body)
                }
            }
            Box(Modifier.weight(1f)) {
                LensFieldInput(
                    state = state,
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth().semantics { this.label = label },
                    textColor = textColor,
                    textStyle = Lens.typography.body,
                    placeholder = placeholder,
                    keyboardOptions = keyboardOptions,
                    singleLine = true,
                    onImeAction = onImeAction,
                    interaction = interaction,
                    outputTransformation = outputTransformation,
                )
            }
            if (trailing != null) {
                Box(Modifier.padding(start = 8.dp)) {
                    LocalContentColor(derived { Lens.colors.secondaryLabel }) { trailing() }
                }
            }
        }
        if (divider) {
            Box(
                Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .height(0.5f.dp)
                    .background(Lens.colors.separator)
            )
        }
    }
}

/**
 * Borderless multi-line text field that fills a [ListGroup] row, for a paragraph the group's header
 * already names: the group is its frame, so it doesn't draw a box inside a box as a [TextArea]
 * would. It grows from [minLines] to [maxLines], then scrolls. [label] is what a screen reader
 * calls it.
 */
@Ui
public fun ListTextArea(
    @Once label: String,
    @Once state: TextState,
    @Once modifier: Modifier = Modifier,
    @Once placeholder: String? = null,
    @Once minLines: Int = 2,
    @Once maxLines: Int = 10,
    enabled: Boolean = true,
    @Once divider: Boolean = false,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(),
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once interaction: Interaction = Interaction(),
) {
    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
            GrowingInput(
                state = state,
                enabled = enabled,
                modifier = Modifier.semantics { this.label = label },
                placeholder = placeholder,
                minLines = minLines,
                maxLines = maxLines,
                keyboardOptions = keyboardOptions,
                onImeAction = onImeAction,
                interaction = interaction,
            )
        }
        if (divider) {
            Box(
                Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .height(0.5f.dp)
                    .background(Lens.colors.separator)
            )
        }
    }
}

/**
 * Convenience [ListTextField] bound two-way to a [Signal] of `String` through an internal
 * [TextState] and [TextState.bindTo].
 */
@Ui
public fun ListTextField(
    @Once label: String,
    @Once value: Signal<String>,
    @Once modifier: Modifier = Modifier,
    @Once placeholder: String? = null,
    @Once labelWidth: Dp = 96.dp,
    enabled: Boolean = true,
    @Once trailing: (@Ui () -> Unit)? = null,
    @Once divider: Boolean = true,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(),
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once outputTransformation: OutputTransformation? = null,
    @Once interaction: Interaction = Interaction(),
) {
    val state = TextState(latest { value.peek() })
    state.bindTo(value)
    ListTextField(
        label = label,
        state = state,
        modifier = modifier,
        placeholder = placeholder,
        labelWidth = labelWidth,
        enabled = enabled,
        trailing = trailing,
        divider = divider,
        keyboardOptions = keyboardOptions,
        onImeAction = onImeAction,
        outputTransformation = outputTransformation,
        interaction = interaction,
    )
}

/**
 * Tactile Liquid Glass search field: a floating glass capsule with a leading magnifier, a
 * borderless text input configured for [ImeAction.Search], and a clear button while [state] has
 * text.
 *
 * When [expandFrom] is non-null, the field starts collapsed as a 44 dp circular glass search button
 * carrying [expandFrom] as its glass morph `id`. Place it inside a `GlassGroup(style = {
 * Lens.glass.chrome })` so tapping the button morphs it smoothly into the capsule field on a
 * spring, focused with the keyboard up, and tapping [cancelLabel] clears the query, calls
 * [onCancel], and collapses it back. Pass [expanded] to observe or control the expanded state from
 * outside.
 */
@Ui
public fun SearchField(
    @Once state: TextState,
    @Once modifier: Modifier = Modifier,
    @Once placeholder: String = "Search",
    enabled: Boolean = true,
    @Once expandFrom: Any? = null,
    @Once expanded: Signal<Boolean>? = null,
    @Once cancelLabel: String = "Cancel",
    @Once onCancel: (() -> Unit)? = null,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once interaction: Interaction = Interaction(),
) {
    if (expandFrom != null) {
        val isExpanded = expanded ?: signal(false)
        if (isExpanded.value) {
            Row(
                modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SearchCapsule(
                    state = state,
                    modifier = Modifier.weight(1f),
                    placeholder = placeholder,
                    enabled = enabled,
                    morphId = expandFrom,
                    keyboardOptions = keyboardOptions,
                    onImeAction = onImeAction,
                    interaction = interaction,
                    focusOnShow = true,
                )
                val cancelTone = chromeTone()
                Box(
                    Modifier.height(44.dp)
                        .minimumTouchTarget()
                        // A text button: rounded corners, not a capsule (Lens's shape rule).
                        .glass(
                            { Lens.glass.chrome },
                            ContinuousCornerShape(LensRadius.md),
                            tone = cancelTone,
                        )
                        .clickable {
                            state.setText("")
                            onCancel?.invoke()
                            isExpanded.value = false
                        }
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    LocalContentColor(derived { onGlass(cancelTone) }) {
                        Text(cancelLabel, style = Lens.typography.body)
                    }
                }
            }
        } else {
            val buttonTone = chromeTone()
            crow.ui.ButtonBase(
                onClick = { isExpanded.value = true },
                modifier =
                    modifier
                        .size(44.dp)
                        .minimumTouchTarget()
                        .glass(
                            style = {
                                val base = Lens.glass.chrome
                                if (enabled) base else base.copy(interactive = false)
                            },
                            shape = CircleShape,
                            id = expandFrom,
                            tone = buttonTone,
                        )
                        .contentDescription(placeholder),
                style =
                    crow.style.style {
                        shape(CircleShape)
                        contentColor { onGlass(buttonTone) }
                        disabled { alpha(DISABLED_ALPHA) }
                    },
                enabled = enabled,
                interaction = interaction,
            ) {
                Icon(Symbols.Rounded.Search, size = 22.dp)
            }
        }
    } else {
        SearchCapsule(
            state = state,
            modifier = modifier.fillMaxWidth(),
            placeholder = placeholder,
            enabled = enabled,
            morphId = null,
            keyboardOptions = keyboardOptions,
            onImeAction = onImeAction,
            interaction = interaction,
        )
    }
}

/**
 * Convenience [SearchField] bound two-way to a [Signal] of `String` through an internal [TextState]
 * and [TextState.bindTo].
 */
@Ui
public fun SearchField(
    @Once value: Signal<String>,
    @Once modifier: Modifier = Modifier,
    @Once placeholder: String = "Search",
    enabled: Boolean = true,
    @Once expandFrom: Any? = null,
    @Once expanded: Signal<Boolean>? = null,
    @Once cancelLabel: String = "Cancel",
    @Once onCancel: (() -> Unit)? = null,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once interaction: Interaction = Interaction(),
) {
    val state = TextState(latest { value.peek() })
    state.bindTo(value)
    SearchField(
        state = state,
        modifier = modifier,
        placeholder = placeholder,
        enabled = enabled,
        expandFrom = expandFrom,
        expanded = expanded,
        cancelLabel = cancelLabel,
        onCancel = onCancel,
        keyboardOptions = keyboardOptions,
        onImeAction = onImeAction,
        interaction = interaction,
    )
}

@Ui
private fun SearchCapsule(
    @Once state: TextState,
    @Once modifier: Modifier,
    @Once placeholder: String,
    enabled: Boolean,
    @Once morphId: Any?,
    @Once keyboardOptions: KeyboardOptions,
    @Once onImeAction: ((ImeAction) -> Boolean)?,
    @Once interaction: Interaction,
    @Once focusOnShow: Boolean = false,
) {
    val tone = chromeTone()
    // Expanded from a button: the field takes focus (and the keyboard) once it's laid out.
    val requester = if (focusOnShow) crow.ui.FocusRequester() else null
    var focused = false
    val foreground: Read<Int> = derived {
        val base = onGlass(tone)
        if (enabled) base else base.withAlpha(DISABLED_ALPHA)
    }
    val mutedIcon: Read<Int> = derived {
        onGlass(tone).withAlpha(if (enabled) 0.6f else 0.3f)
    }
    Row(
        modifier
            .height(44.dp)
            .glass(
                style = {
                    val base = Lens.glass.chrome
                    if (enabled) base else base.copy(interactive = false)
                },
                shape = LensShape.Capsule,
                id = morphId,
                tone = tone,
            )
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.padding(end = 8.dp)) {
            LocalContentColor(mutedIcon) {
                Icon(Symbols.Rounded.Search, size = 20.dp)
            }
        }
        Box(Modifier.weight(1f)) {
            LensFieldInput(
                state = state,
                enabled = enabled,
                modifier =
                    if (requester == null) Modifier.fillMaxWidth()
                    else
                        Modifier.fillMaxWidth().focusRequester(requester).onPlaced { _, _, _, _ ->
                            if (!focused) focused = requester.requestFocus()
                        },
                textColor = foreground,
                textStyle = Lens.typography.body,
                placeholder = placeholder,
                keyboardOptions = keyboardOptions,
                singleLine = true,
                onImeAction = onImeAction,
                interaction = interaction,
                outputTransformation = null,
            )
        }
        if (enabled && state.text.isNotEmpty()) {
            Box(
                Modifier.padding(start = 4.dp)
                    .size(28.dp)
                    .minimumTouchTarget()
                    .contentDescription("Clear search")
                    .clickable { state.setText("") },
                contentAlignment = Alignment.Center,
            ) {
                LocalContentColor(mutedIcon) {
                    Icon(Symbols.Rounded.Cancel, size = 18.dp)
                }
            }
        }
    }
}

/**
 * shadcn/ui's `InputOTP`: a single hidden [CoreTextField] driving [length] visual character slots
 * so pasting a full code fills every slot at once and backspacing walks seamlessly across slots.
 *
 * The active slot shows the 3 dp focus ring and a caret bar when empty. Set [separatorAfter] (for
 * example `3` on a 6-digit code) to insert a visual separator between groups; pass [separator] to
 * customize it. By default [digitsOnly] filters input to ASCII digits (`0..9`) and truncates pastes
 * to [length].
 */
@Ui
public fun OtpInput(
    @Once length: Int,
    @Once value: Signal<String>,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    error: String? = null,
    @Once separatorAfter: Int = 0,
    @Once separator: (@Ui () -> Unit)? = null,
    @Once digitsOnly: Boolean = true,
    @Once
    keyboardOptions: KeyboardOptions =
        KeyboardOptions(
            type = if (digitsOnly) KeyboardType.Number else KeyboardType.Text,
            imeAction = ImeAction.Done,
            autoCorrect = false,
        ),
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once onComplete: ((String) -> Unit)? = null,
    @Once interaction: Interaction = Interaction(),
) {
    require(length >= 1) { "OtpInput length must be >= 1, got $length" }
    val state = TextState(latest { value.peek() })
    state.bindTo(value)
    OtpInput(
        state = state,
        length = length,
        modifier = modifier,
        enabled = enabled,
        error = error,
        separatorAfter = separatorAfter,
        separator = separator,
        digitsOnly = digitsOnly,
        keyboardOptions = keyboardOptions,
        onImeAction = onImeAction,
        onComplete = onComplete,
        interaction = interaction,
    )
}

/**
 * [TextState]-backed overload of [OtpInput]. Installs an [InputTransformation] on [state] to
 * enforce [length] and [digitsOnly] (truncating pastes cleanly instead of rejecting them).
 */
@Ui
public fun OtpInput(
    @Once state: TextState,
    @Once length: Int = 6,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    error: String? = null,
    @Once separatorAfter: Int = 0,
    @Once separator: (@Ui () -> Unit)? = null,
    @Once digitsOnly: Boolean = true,
    @Once
    keyboardOptions: KeyboardOptions =
        KeyboardOptions(
            type = if (digitsOnly) KeyboardType.Number else KeyboardType.Text,
            imeAction = ImeAction.Done,
            autoCorrect = false,
        ),
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once onComplete: ((String) -> Unit)? = null,
    @Once interaction: Interaction = Interaction(),
) {
    require(length >= 1) { "OtpInput length must be >= 1, got $length" }

    // Filter and truncate inside InputTransformation (not maxLength) so pasting formatted codes
    // such as "123-456" or overlong strings cleanly fills the slots instead of being reverted.
    val previousFilter = state.inputTransformation
    val installedFilter = InputTransformation { edit, before ->
        previousFilter?.transform(edit, before)
        val raw = edit.toString()
        val filtered =
            buildString(minOf(raw.length, length)) {
                for (ch in raw) {
                    if (!digitsOnly || ch in '0'..'9') {
                        append(ch)
                        if (this.length == length) break
                    }
                }
            }
        if (filtered != raw) {
            edit.replace(0, edit.length, filtered)
            edit.select(filtered.length)
        }
    }
    state.inputTransformation = installedFilter
    onCleanup {
        if (state.inputTransformation === installedFilter) {
            state.inputTransformation = previousFilter
        }
    }

    if (onComplete != null) {
        renderEffect({ state.text }) { text, prev ->
            if (prev != null && text.length == length && text != prev) onComplete(text)
        }
    }

    syncErrorFlag(interaction, hasError = { error != null }, isLiveError = isLiveProp(error))
    val ringAlpha: Read<Float> =
        animateFloat(LensMotion.snappy) {
            if (enabled && interaction.has(Interaction.FOCUSED)) 1f else 0f
        }

    Column(modifier) {
        Box {
            // Visible character slots drawn below the transparent input overlay.
            Row(
                Modifier.padding(RingWidth),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (index in 0 until length) {
                    if (separatorAfter > 0 && index > 0 && index % separatorAfter == 0) {
                        if (separator != null) {
                            separator()
                        } else {
                            Box(
                                Modifier.width(8.dp)
                                    .height(2.dp)
                                    .background(Lens.colors.secondaryLabel, LensShape.Capsule)
                            )
                        }
                    }
                    OtpSlot(
                        index = index,
                        length = length,
                        state = state,
                        enabled = enabled,
                        hasError = derived { error != null },
                        interaction = interaction,
                        ringAlpha = ringAlpha,
                    )
                }
            }

            // Single hidden TextField covering the whole OTP row so tapping any slot focuses it
            // and long-press paste / IME commit / backspace all flow through one TextState.
            CoreTextField(
                state = state,
                modifier =
                    Modifier.fillMaxWidth()
                        .height(OtpTotalHeight)
                        .semantics {
                            contentDescription = "One-time passcode"
                            error { error }
                        }
                        .graphicsLayer { alpha = 0f },
                style = Lens.typography.title3,
                keyboardOptions = keyboardOptions,
                singleLine = true,
                onImeAction = onImeAction,
                interaction = interaction,
                enabled = enabled,
            )
        }
        ErrorMessage(error = error, startPadding = 7.dp)
    }
}

@Ui
private fun OtpSlot(
    @Once index: Int,
    @Once length: Int,
    @Once state: TextState,
    enabled: Boolean,
    @Once hasError: Read<Boolean>,
    @Once interaction: Interaction,
    @Once ringAlpha: Read<Float>,
) {
    val activeSlot: Read<Boolean> = derived {
        if (!enabled || !interaction.has(Interaction.FOCUSED)) return@derived false
        val target = minOf(state.text.length, length - 1)
        index == target
    }
    val charText: Read<String> = derived {
        val t = state.text
        if (index < t.length) t[index].toString() else ""
    }
    val borderColor: Read<Int> = derived {
        when {
            !enabled -> Lens.colors.border
            hasError.value -> Lens.colors.destructive
            activeSlot.value -> Lens.colors.accent
            else -> Lens.colors.border
        }
    }
    val backgroundColor: Read<Int> = derived {
        if (enabled) Lens.colors.tertiaryBackground else Lens.colors.tertiaryFill
    }
    val charColor: Read<Int> = derived {
        if (enabled) Lens.colors.label else Lens.colors.tertiaryLabel
    }

    var cachedRingStrokeWidth = -1f
    var cachedRingStroke = Stroke(1f)

    Box(
        Modifier.size(44.dp, OtpSlotHeight)
            .drawBehind {
                val alpha = if (activeSlot.value) ringAlpha.value else 0f
                if (alpha > 0.005f) {
                    val ringPx = RingWidth.toPx()
                    if (ringPx != cachedRingStrokeWidth) {
                        cachedRingStrokeWidth = ringPx
                        cachedRingStroke = Stroke(ringPx)
                    }
                    val half = ringPx * 0.5f
                    val baseRing =
                        if (hasError.value) Lens.colors.destructive.withAlpha(0.4f)
                        else Lens.colors.ring
                    drawRoundRect(
                        color = scaleAlpha(baseRing, alpha),
                        cornerRadius = (LensRadius.sm.value + 2f).dp.toPx(),
                        left = -half,
                        top = -half,
                        right = width + half,
                        bottom = height + half,
                        style = cachedRingStroke,
                        continuous = true,
                    )
                }
            }
            .background(backgroundColor.value, ContinuousCornerShape(LensRadius.sm))
            .border(1.dp, borderColor.value, ContinuousCornerShape(LensRadius.sm)),
        contentAlignment = Alignment.Center,
    ) {
        if (charText.value.isNotEmpty()) {
            LocalContentColor(charColor) {
                Text(charText.value, style = Lens.typography.title3)
            }
        } else if (activeSlot.value) {
            // Caret bar in the active empty slot.
            Box(Modifier.size(2.dp, 22.dp).background(Lens.colors.accent, LensShape.Capsule))
        }
    }
}

@Ui
private fun LensFieldInput(
    @Once state: TextState,
    enabled: Boolean,
    @Once modifier: Modifier,
    @Once textColor: Read<Int>,
    @Once textStyle: TextStyle,
    @Once placeholder: String?,
    @Once keyboardOptions: KeyboardOptions,
    @Once singleLine: Boolean,
    @Once onImeAction: ((ImeAction) -> Boolean)?,
    @Once interaction: Interaction,
    @Once outputTransformation: OutputTransformation?,
) {
    // Core's TextField takes `enabled` (no focus, taps or keyboard while disabled; read live).
    LocalContentColor(textColor) {
        if (placeholder != null) {
            CoreTextField(
                state = state,
                modifier = modifier,
                style = textStyle,
                keyboardOptions = keyboardOptions,
                singleLine = singleLine,
                onImeAction = onImeAction,
                interaction = interaction,
                placeholder = { Text(placeholder, style = textStyle) },
                outputTransformation = outputTransformation,
                enabled = enabled,
            )
        } else {
            CoreTextField(
                state = state,
                modifier = modifier,
                style = textStyle,
                keyboardOptions = keyboardOptions,
                singleLine = singleLine,
                onImeAction = onImeAction,
                interaction = interaction,
                placeholder = null,
                outputTransformation = outputTransformation,
                enabled = enabled,
            )
        }
    }
}

@Ui
private fun ErrorMessage(error: String?, @Once startPadding: Dp) {
    if (error != null) {
        Box(
            Modifier.fillMaxWidth()
                .padding(start = startPadding, top = 2.dp, end = startPadding)
                .semantics { liveRegion = LiveRegion.Polite }
        ) {
            LocalContentColor(derived { Lens.colors.destructive }) {
                Text(error, style = Lens.typography.footnote)
            }
        }
    }
}

private fun syncErrorFlag(
    interaction: Interaction,
    hasError: () -> Boolean,
    isLiveError: Boolean,
) {
    interaction.set(Interaction.ERROR, untrack { hasError() })
    if (isLiveError)
        renderEffect(hasError) { err, prev ->
            if (prev != null) interaction.set(Interaction.ERROR, err)
        }
}

private fun scaleAlpha(color: Int, factor: Float): Int {
    val baseAlpha = (color ushr 24) and 0xFF
    val a = (baseAlpha * factor.coerceIn(0f, 1f) + 0.5f).toInt()
    return (a shl 24) or (color and 0x00FFFFFF)
}
