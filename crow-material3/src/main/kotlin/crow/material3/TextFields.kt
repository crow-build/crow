package crow.material3

import crow.color.withAlpha
import crow.motion.animateFloat
import crow.runtime.LayoutDirection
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
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import crow.style.LocalMotionScheme
import crow.style.Style
import crow.style.style
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.DrawPath
import crow.ui.ImeAction
import crow.ui.KeyboardOptions
import crow.ui.LocalContentColor
import crow.ui.LocalTextStyle
import crow.ui.Modifier
import crow.ui.RectangleShape
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Shape
import crow.ui.Stroke
import crow.ui.TextField as CoreTextField
import crow.ui.TextStyle
import crow.ui.Unspecified
import crow.ui.anchor
import crow.ui.clip
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.layoutDirection
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import crow.ui.weight

/**
 * Material 3's text field tokens and styles for [TextField] (filled) and [OutlinedTextField].
 *
 * Customize by combining (`TextFieldDefaults.OutlinedContainer + style { … }`), never by copying.
 * The active indicator line (filled) and container outline (outlined) read the field's
 * [Interaction] so focusing thickens (`1.dp` → `2.dp`) and recolors them without re-measuring.
 */
public object TextFieldDefaults {
    /** Minimum height of a single-line Material 3 text field container (56 dp). */
    public val MinHeight: Dp = 56.dp

    /** Top-rounded 4 dp shape of a filled [TextField] container (Material 3 Extra Small Top). */
    public val FilledShape: Shape =
        RoundedCornerShape(
            topStart = 4.dp,
            topEnd = 4.dp,
            bottomEnd = 0.dp,
            bottomStart = 0.dp,
        )

    /**
     * All-corners 4 dp rounded shape of an [OutlinedTextField] container (Material 3 Extra Small).
     */
    public val OutlinedShape: Shape = RoundedCornerShape(4.dp)

    /**
     * Container style of a filled [TextField]: `surfaceContainerHighest` fill per the Material 3
     * specification, top-rounded 4 dp corners, 8% `onSurface` hover overlay, and 4% `onSurface`
     * fill when disabled.
     */
    public val FilledContainer: Style = style {
        shape(FilledShape)
        background { MaterialTheme.colorScheme.surfaceContainerHighest }
        hovered { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.08f) } }
        disabled {
            background { MaterialTheme.colorScheme.onSurface.withAlpha(0.04f) }
        }
    }

    /**
     * Active bottom indicator style of a filled [TextField], applied to a `2.dp`-tall bar inside a
     * `2.dp`-tall clipped slot at the bottom of the field:
     * - Resting: shifted down by `offset(y = 1.dp)` so only a `1.dp` line is visible, colored
     *   `onSurfaceVariant` (or `error` in the error state).
     * - Focused: springs to `offset(y = 0.dp)` in the layer phase (thickening to `2.dp` with no
     *   re-measure) and animates to `primary` in OKLab.
     * - Disabled: `1.dp` (`offset(y = 1.dp)`) in `onSurface` at 38%.
     */
    public val FilledIndicator: Style = style {
        background { MaterialTheme.colorScheme.onSurfaceVariant }
        offset(y = 1.dp)
        error {
            background { MaterialTheme.colorScheme.error }
        }
        focused {
            background { MaterialTheme.colorScheme.primary }
            offset(y = 0.dp)
        }
        disabled {
            background { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) }
            offset(y = 1.dp)
        }
    }

    /**
     * Container and border style of an [OutlinedTextField]: 4 dp rounded corners, `1.dp` `outline`
     * border when resting (`error` in the error state, `onSurface` at 12% when disabled), and
     * `2.dp` `primary` border when focused (switched in the draw phase with no re-measure).
     */
    public val OutlinedContainer: Style = style {
        shape(OutlinedShape)
        border(1.dp) { MaterialTheme.colorScheme.outline }
        error {
            border(1.dp) { MaterialTheme.colorScheme.error }
        }
        focused {
            border(2.dp) { MaterialTheme.colorScheme.primary }
        }
        disabled {
            border(1.dp) { MaterialTheme.colorScheme.onSurface.withAlpha(0.12f) }
        }
    }
}

/** Scale of a floating label relative to its resting `bodyLarge` (16 sp → 12 sp = 0.75). */
internal const val LABEL_FLOAT_SCALE: Float = 0.75f

/** Height reserved above an [OutlinedTextField]'s border when a label is present (8 dp). */
private val OutlinedLabelTopSpace: Dp = 8.dp

/**
 * Interpolates the label's uniform scale between `1f` (resting, `progress = 0`) and
 * [LABEL_FLOAT_SCALE] (floating, `progress = 1`).
 */
internal fun labelScale(progress: Float): Float = 1f + (LABEL_FLOAT_SCALE - 1f) * progress

/**
 * Opacity for [TextField]'s placeholder, prefix and suffix: when [hasLabel] is true, they stay
 * hidden (`0f`) while the label rests in the center of the field so they never collide, then fade
 * in as the label rises toward the top; without a label they are always visible (`1f`).
 */
internal fun placeholderAlpha(hasLabel: Boolean, progress: Float): Float =
    if (!hasLabel) 1f else ((progress - 0.35f) / 0.65f).coerceIn(0f, 1f)

/**
 * Horizontal layer translation (in px) for a filled [TextField]'s label. Because `graphicsLayer`
 * scales about the node's center (`labelWidthPx / 2`), shifting by `-labelWidthPx * (1 - scale) /
 * 2` keeps the visual start edge pinned to `x = 0` at every scale.
 */
internal fun filledLabelTranslationX(
    scale: Float,
    labelWidthPx: Float,
    isRtl: Boolean = false,
): Float {
    val ltr = -labelWidthPx * (1f - scale) * 0.5f
    return if (isRtl) -ltr else ltr
}

/**
 * Vertical layer translation (in px) for a filled [TextField]'s label (laid out at `y = 0` inside
 * the input box of height [containerHeightPx]):
 * - Resting (`progress = 0`): vertically centered in [containerHeightPx] when [singleLine] is true,
 *   or `16.dp` from the top for multi-line fields.
 * - Floating (`progress = 1`): positioned in the top label band above the `27.dp`-padded input
 *   text, clamped so it never overlaps the input text even at large (1.5×) font scales.
 */
internal fun filledLabelTranslationY(
    progress: Float,
    containerHeightPx: Float,
    labelHeightPx: Float,
    pxPerDp: Float,
    singleLine: Boolean,
): Float {
    val restTop = if (singleLine) (containerHeightPx - labelHeightPx) * 0.5f else 16f * pxPerDp
    val restCenterY = restTop + labelHeightPx * 0.5f
    val floatH = labelHeightPx * LABEL_FLOAT_SCALE
    val floatTop = minOf(8f * pxPerDp, maxOf(3f * pxPerDp, (27f * pxPerDp - floatH) * 0.5f))
    val floatCenterY = floatTop + floatH * 0.5f
    val targetCenterY = restCenterY + (floatCenterY - restCenterY) * progress
    return targetCenterY - labelHeightPx * 0.5f
}

/**
 * Horizontal layer translation (in px) for an [OutlinedTextField]'s label (laid out at `x = 0` of
 * the outer field box):
 * - Resting (`progress = 0`): aligned with the input text (`leadingSlotWidthPx` when a leading icon
 *   is present, else `16.dp`).
 * - Floating (`progress = 1`): shifted to `16.dp` from the start edge of the outlined container
 *   (over the top border, above any leading icon), with center-pivot scale compensation.
 */
internal fun outlinedLabelTranslationX(
    progress: Float,
    scale: Float,
    labelWidthPx: Float,
    leadingSlotWidthPx: Float,
    pxPerDp: Float,
    isRtl: Boolean = false,
): Float {
    val restLeft = if (leadingSlotWidthPx > 0f) leadingSlotWidthPx else 16f * pxPerDp
    val floatLeft = 16f * pxPerDp
    val targetLeft = restLeft + (floatLeft - restLeft) * progress
    val ltr = targetLeft - labelWidthPx * (1f - scale) * 0.5f
    return if (isRtl) -ltr else ltr
}

/**
 * Vertical layer translation (in px) for an [OutlinedTextField]'s label (laid out at `y = 0` of the
 * outer box, where the outlined container starts at `topMargin = 8.dp`):
 * - Resting (`progress = 0`): vertically centered inside the outlined container of height
 *   [containerHeightPx] when [singleLine] is true, or `16.dp` below the top border when multi-line.
 * - Floating (`progress = 1`): centered vertically right on the top border line (`y = 8.dp`).
 */
internal fun outlinedLabelTranslationY(
    progress: Float,
    containerHeightPx: Float,
    labelHeightPx: Float,
    pxPerDp: Float,
    singleLine: Boolean,
): Float {
    val topMargin = 8f * pxPerDp
    val restCenterY =
        if (singleLine) {
            topMargin + containerHeightPx * 0.5f
        } else {
            topMargin + 16f * pxPerDp + labelHeightPx * 0.5f
        }
    val floatCenterY = topMargin
    val targetCenterY = restCenterY + (floatCenterY - restCenterY) * progress
    return targetCenterY - labelHeightPx * 0.5f
}

/**
 * Width (in px) of the top-border cutout notch for an [OutlinedTextField]'s floating label. Stays
 * `0f` while the label is near the center of the field (`progress <= 0.2f`), then opens to the
 * scaled label width plus `4.dp` horizontal breathing room on each side (`8.dp` total).
 */
internal fun outlinedNotchWidthPx(labelWidthPx: Float, progress: Float, density: Float): Float {
    val notchProgress = ((progress - 0.2f) / 0.8f).coerceIn(0f, 1f)
    if (notchProgress <= 0f || labelWidthPx <= 0f) return 0f
    return (labelWidthPx * LABEL_FLOAT_SCALE + 8f * density) * notchProgress
}

/**
 * Horizontal center (in px) of the top-border cutout notch for an [OutlinedTextField]'s floating
 * label.
 */
internal fun outlinedNotchCenterXPx(
    labelWidthPx: Float,
    density: Float,
    widthPx: Float = 0f,
    isRtl: Boolean = false,
): Float {
    val fromStart = 16f * density + labelWidthPx * LABEL_FLOAT_SCALE * 0.5f
    return if (isRtl) widthPx - fromStart else fromStart
}

/**
 * Populates [path] with the 4 dp rounded-rectangle outline of an [OutlinedTextField] of size
 * `[width] × [height]` px, leaving an open gap of [notchWidthPx] centered at [notchCenterXPx] along
 * the top edge when `notchWidthPx > 0f`.
 */
internal fun buildNotchedOutlinePath(
    path: DrawPath,
    width: Float,
    height: Float,
    cornerRadiusPx: Float,
    strokeWidthPx: Float,
    notchCenterXPx: Float,
    notchWidthPx: Float,
) {
    path.reset()
    val halfStroke = strokeWidthPx * 0.5f
    val left = halfStroke
    val top = halfStroke
    val right = (width - halfStroke).coerceAtLeast(left)
    val bottom = (height - halfStroke).coerceAtLeast(top)
    val r = cornerRadiusPx.coerceIn(0f, minOf(right - left, bottom - top) * 0.5f)
    val d = r * 2f

    if (notchWidthPx <= 0f) {
        path.addRoundRect(left, top, right, bottom, r)
        return
    }

    val gapStart = (notchCenterXPx - notchWidthPx * 0.5f).coerceIn(left + r, right - r)
    val gapEnd = (notchCenterXPx + notchWidthPx * 0.5f).coerceIn(gapStart, right - r)

    // Trace clockwise from the right side of the top-edge label gap back to the left side of the
    // gap.
    path.moveTo(gapEnd, top)
    path.lineTo(right - r, top)
    if (d > 0f) path.arcTo(right - d, top, right, top + d, -90f, 90f, false)
    path.lineTo(right, bottom - r)
    if (d > 0f) path.arcTo(right - d, bottom - d, right, bottom, 0f, 90f, false)
    path.lineTo(left + r, bottom)
    if (d > 0f) path.arcTo(left, bottom - d, left + d, bottom, 90f, 90f, false)
    path.lineTo(left, top + r)
    if (d > 0f) path.arcTo(left, top, left + d, top + d, 180f, 90f, false)
    path.lineTo(gapStart, top)
}

/**
 * A Material 3 filled text field (Compose's `TextField`) editing [state], the source of truth (RFC
 * §10: filters and length limits belong on [TextState.inputTransformation] and
 * [TextState.maxLength]).
 *
 * When [label] is provided, it rests in the vertical center of the field while empty and unfocused,
 * and floats to the top band on focus or when [state] has text — animated with `crow-motion` in the
 * layer phase (scale and translation only, with zero re-measure per frame). The bottom active
 * indicator thickens (`1.dp` → `2.dp`) and recolors on focus through [indicatorStyle] reading
 * [interaction]; [isError] switches the indicator, label, trailing icon, and [supportingText] to
 * `MaterialTheme.colorScheme.error`. When [enabled] is `false`, renders a non-focusable display
 * view of the text so disabled fields cannot receive focus or edits.
 *
 * @param state Mutable [TextState] backing the field's text, selection, and IME state (`@Once`).
 * @param modifier Modifier applied to the outer column (`@Once`).
 * @param enabled Whether the field accepts focus and text input (live).
 * @param textStyle Style applied to the input text; defaults to
 *   `MaterialTheme.typography.bodyLarge` (live).
 * @param label Optional floating label slot.
 * @param placeholder Optional placeholder slot shown when the field is empty (and label is
 *   floating).
 * @param leadingIcon Optional icon before the input area.
 * @param trailingIcon Optional icon after the input area (tinted `error` when [isError] is `true`).
 * @param prefix Optional prefix slot rendered before the input text.
 * @param suffix Optional suffix slot rendered after the input text.
 * @param supportingText Optional helper or error caption rendered below the container.
 * @param isError Whether the field is in an error validation state (live).
 * @param keyboardOptions Soft-keyboard type, capitalization, and IME action options (`@Once`).
 * @param singleLine When `true`, restricts input to a single line and centers the resting label
 *   (`@Once`).
 * @param onImeAction Optional handler for soft-keyboard IME actions; return `true` if consumed
 *   (`@Once`).
 * @param outputTransformation Optional visual-only text transformation such as password masking
 *   (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 * @param containerStyle Container background/shape style; defaults to
 *   [TextFieldDefaults.FilledContainer] (`@Once`).
 * @param indicatorStyle Bottom active-indicator style; defaults to
 *   [TextFieldDefaults.FilledIndicator] (`@Once`).
 */
@Ui
public fun TextField(
    @Once state: TextState,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    textStyle: TextStyle = MaterialTheme.typography.bodyLarge,
    label: (@Ui () -> Unit)? = null,
    placeholder: (@Ui () -> Unit)? = null,
    leadingIcon: (@Ui () -> Unit)? = null,
    trailingIcon: (@Ui () -> Unit)? = null,
    prefix: (@Ui () -> Unit)? = null,
    suffix: (@Ui () -> Unit)? = null,
    supportingText: (@Ui () -> Unit)? = null,
    isError: Boolean = false,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(),
    @Once singleLine: Boolean = true,
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once outputTransformation: OutputTransformation? = null,
    @Once interaction: Interaction = Interaction(),
    @Once containerStyle: Style = TextFieldDefaults.FilledContainer,
    @Once indicatorStyle: Style = TextFieldDefaults.FilledIndicator,
) {
    val scheme = MaterialTheme.colorScheme
    // LocalTextStyle hands its slots a snapshot, not a live style.
    val bodyLarge = untrack { MaterialTheme.typography.bodyLarge }
    val motion = LocalMotionScheme.current
    val hasLabel = label != null

    syncErrorFlag(interaction, isError = { isError }, isLiveError = isLiveProp(isError))

    // Because Style.PRECEDENCE applies FOCUSED after ERROR, layer an error-aware focused color on
    // the default indicator style so a focused errored field stays `error`-colored at 2 dp
    // thickness.
    val effectiveIndicatorStyle =
        if (indicatorStyle === TextFieldDefaults.FilledIndicator) {
            indicatorStyle +
                style {
                    focused {
                        background {
                            val s = MaterialTheme.colorScheme
                            if (interaction.has(Interaction.ERROR)) s.error else s.primary
                        }
                    }
                }
        } else {
            indicatorStyle
        }

    val floatProgress: Read<Float> =
        animateFloat(spring = motion.effects) {
            if (interaction.has(Interaction.FOCUSED) || state.text.isNotEmpty()) 1f else 0f
        }

    val inputTextStyle: Read<TextStyle> = derived {
        val base = textStyle
        val c =
            when {
                base.color != Unspecified -> base.color
                !enabled -> scheme.onSurface.withAlpha(0.38f)
                else -> scheme.onSurface
            }
        base.copy(color = c)
    }
    val labelColor: Read<Int> = derived {
        when {
            !enabled -> scheme.onSurface.withAlpha(0.38f)
            isError -> scheme.error
            interaction.has(Interaction.FOCUSED) -> scheme.primary
            else -> scheme.onSurfaceVariant
        }
    }
    val secondaryColor: Read<Int> = derived {
        if (!enabled) scheme.onSurface.withAlpha(0.38f) else scheme.onSurfaceVariant
    }
    val errorOrSecondaryColor: Read<Int> = derived {
        when {
            !enabled -> scheme.onSurface.withAlpha(0.38f)
            isError -> scheme.error
            else -> scheme.onSurfaceVariant
        }
    }

    var containerHeightPx by signal(0f)
    var labelWidthPx by signal(0f)
    var labelHeightPx by signal(0f)
    val pxPerDp = displayDensity()
    val dir = layoutDirection()

    val textTopPad = if (hasLabel) 27.dp else 16.dp
    val textBottomPad = if (hasLabel) 8.dp else 16.dp
    val labelAnchor = if (label != null) AnchorRef() else null
    val supportingAnchor = if (supportingText != null) AnchorRef() else null
    val fieldSemantics =
        Modifier.semantics {
            if (labelAnchor != null) labelFrom(labelAnchor)
            if (supportingAnchor != null) errorFrom(supportingAnchor) { isError }
            else error { if (isError) "" else null }
        }

    Column(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().style(containerStyle, interaction)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (leadingIcon != null) {
                    Box(Modifier.padding(start = 12.dp, end = 12.dp)) {
                        LocalContentColor(secondaryColor) { leadingIcon() }
                    }
                }

                Box(
                    Modifier.weight(1f)
                        .onSizeChanged { _, h -> containerHeightPx = h.toFloat() }
                        .padding(
                            start = if (leadingIcon == null) 16.dp else 0.dp,
                            end = if (trailingIcon == null) 16.dp else 0.dp,
                        )
                ) {
                    // 54 dp minimum content height + 2 dp indicator slot below = 56 dp minimum
                    // field height.
                    Box(Modifier.size(0.dp, 54.dp))

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (prefix != null) {
                            Box(
                                Modifier.padding(
                                        top = textTopPad,
                                        bottom = textBottomPad,
                                        end = 2.dp,
                                    )
                                    .graphicsLayer {
                                        alpha = placeholderAlpha(hasLabel, floatProgress.value)
                                    }
                            ) {
                                LocalContentColor(secondaryColor) {
                                    LocalTextStyle(bodyLarge) { prefix() }
                                }
                            }
                        }

                        Box(Modifier.weight(1f)) {
                            FieldInput(
                                state = state,
                                enabled = enabled,
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .padding(top = textTopPad, bottom = textBottomPad)
                                        .then(fieldSemantics),
                                textStyle = inputTextStyle,
                                placeholderColor = secondaryColor,
                                placeholderStyle = bodyLarge,
                                placeholder = placeholder,
                                hasLabel = hasLabel,
                                floatProgress = floatProgress,
                                keyboardOptions = keyboardOptions,
                                singleLine = singleLine,
                                onImeAction = onImeAction,
                                interaction = interaction,
                                outputTransformation = outputTransformation,
                            )
                        }

                        if (suffix != null) {
                            Box(
                                Modifier.padding(
                                        start = 2.dp,
                                        top = textTopPad,
                                        bottom = textBottomPad,
                                    )
                                    .graphicsLayer {
                                        alpha = placeholderAlpha(hasLabel, floatProgress.value)
                                    }
                            ) {
                                LocalContentColor(secondaryColor) {
                                    LocalTextStyle(bodyLarge) { suffix() }
                                }
                            }
                        }
                    }

                    if (label != null) {
                        Box(
                            Modifier.let { if (labelAnchor != null) it.anchor(labelAnchor) else it }
                                .onSizeChanged { w, h ->
                                    labelWidthPx = w.toFloat()
                                    labelHeightPx = h.toFloat()
                                }
                                .graphicsLayer {
                                    val p = floatProgress.value
                                    val s = labelScale(p)
                                    scaleX = s
                                    scaleY = s
                                    translationX =
                                        filledLabelTranslationX(
                                            s,
                                            labelWidthPx,
                                            isRtl = dir.value == LayoutDirection.Rtl,
                                        )
                                    translationY =
                                        filledLabelTranslationY(
                                            progress = p,
                                            containerHeightPx = containerHeightPx,
                                            labelHeightPx = labelHeightPx,
                                            pxPerDp = pxPerDp,
                                            singleLine = singleLine,
                                        )
                                }
                        ) {
                            LocalContentColor(labelColor) {
                                LocalTextStyle(bodyLarge) { label() }
                            }
                        }
                    }
                }

                if (trailingIcon != null) {
                    Box(Modifier.padding(start = 12.dp, end = 12.dp)) {
                        LocalContentColor(errorOrSecondaryColor) { trailingIcon() }
                    }
                }
            }

            // Bottom active indicator: 2 dp clipped track with a 2 dp bar shifted by offset(y =
            // 1.dp)
            // when resting (1 dp visible) and offset(y = 0.dp) when focused (2 dp visible, layer
            // phase).
            Box(Modifier.fillMaxWidth().height(2.dp).clip(RectangleShape)) {
                Box(
                    Modifier.fillMaxWidth().height(2.dp).style(effectiveIndicatorStyle, interaction)
                )
            }
        }

        if (supportingText != null) {
            Box(
                Modifier.fillMaxWidth()
                    .padding(start = 16.dp, top = 4.dp, end = 16.dp)
                    .let { if (supportingAnchor != null) it.anchor(supportingAnchor) else it }
            ) {
                LocalContentColor(errorOrSecondaryColor) {
                    LocalTextStyle(MaterialTheme.typography.bodySmall) { supportingText() }
                }
            }
        }
    }
}

/**
 * Convenience Material 3 filled [TextField] bound two-way to [value] (a [Signal] of `String`, RFC
 * §10) through an internal [TextState] and [TextState.bindTo].
 *
 * Use this for simple form fields that only need the text as a [Signal]; pass a [TextState] to
 * [TextField] when you need [TextState.inputTransformation], [TextState.maxLength], selection, or
 * undo/redo.
 */
@Ui
public fun TextField(
    @Once value: Signal<String>,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    textStyle: TextStyle = MaterialTheme.typography.bodyLarge,
    label: (@Ui () -> Unit)? = null,
    placeholder: (@Ui () -> Unit)? = null,
    leadingIcon: (@Ui () -> Unit)? = null,
    trailingIcon: (@Ui () -> Unit)? = null,
    prefix: (@Ui () -> Unit)? = null,
    suffix: (@Ui () -> Unit)? = null,
    supportingText: (@Ui () -> Unit)? = null,
    isError: Boolean = false,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(),
    @Once singleLine: Boolean = true,
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once outputTransformation: OutputTransformation? = null,
    @Once interaction: Interaction = Interaction(),
    @Once containerStyle: Style = TextFieldDefaults.FilledContainer,
    @Once indicatorStyle: Style = TextFieldDefaults.FilledIndicator,
) {
    val state = TextState(latest { value.peek() })
    state.bindTo(value)
    TextField(
        state = state,
        modifier = modifier,
        enabled = enabled,
        textStyle = textStyle,
        label = label,
        placeholder = placeholder,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        prefix = prefix,
        suffix = suffix,
        supportingText = supportingText,
        isError = isError,
        keyboardOptions = keyboardOptions,
        singleLine = singleLine,
        onImeAction = onImeAction,
        outputTransformation = outputTransformation,
        interaction = interaction,
        containerStyle = containerStyle,
        indicatorStyle = indicatorStyle,
    )
}

/**
 * A Material 3 outlined text field (Compose's `OutlinedTextField`) editing [state], the source of
 * truth (RFC §10: filters and length limits belong on [TextState.inputTransformation] and
 * [TextState.maxLength]).
 *
 * When [label] is provided, it rests in the vertical center of the outlined container while empty
 * and unfocused, and floats onto the top border on focus or when [state] has text — animated with
 * `crow-motion` in the layer phase (scale and translation only, no re-measure per frame), while a
 * transparent cutout notch opens along the top border in `drawBehind` using
 * [MaterialTheme.colorScheme] (`outline`, `primary` when focused, `error` when [isError],
 * `onSurface` at 12% when disabled; `1.dp` resting, `2.dp` focused). Without a [label], the outline
 * is drawn directly by [containerStyle] reading [interaction].
 *
 * When [enabled] is `false`, renders a non-focusable display view of the text so disabled fields
 * cannot receive focus or edits.
 *
 * @param state Mutable [TextState] backing the field's text, selection, and IME state (`@Once`).
 * @param modifier Modifier applied to the outer column (`@Once`).
 * @param enabled Whether the field accepts focus and text input (live).
 * @param textStyle Style applied to the input text; defaults to
 *   `MaterialTheme.typography.bodyLarge` (live).
 * @param label Optional floating label slot that cuts a notch into the top outline.
 * @param placeholder Optional placeholder slot shown when the field is empty (and label is
 *   floating).
 * @param leadingIcon Optional icon before the input area.
 * @param trailingIcon Optional icon after the input area (tinted `error` when [isError] is `true`).
 * @param prefix Optional prefix slot rendered before the input text.
 * @param suffix Optional suffix slot rendered after the input text.
 * @param supportingText Optional helper or error caption rendered below the container.
 * @param isError Whether the field is in an error validation state (live).
 * @param keyboardOptions Soft-keyboard type, capitalization, and IME action options (`@Once`).
 * @param singleLine When `true`, restricts input to a single line and centers the resting label
 *   (`@Once`).
 * @param onImeAction Optional handler for soft-keyboard IME actions; return `true` if consumed
 *   (`@Once`).
 * @param outputTransformation Optional visual-only text transformation such as password masking
 *   (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 * @param containerStyle Container style; defaults to [TextFieldDefaults.OutlinedContainer]
 *   (`@Once`).
 */
@Ui
public fun OutlinedTextField(
    @Once state: TextState,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    textStyle: TextStyle = MaterialTheme.typography.bodyLarge,
    label: (@Ui () -> Unit)? = null,
    placeholder: (@Ui () -> Unit)? = null,
    leadingIcon: (@Ui () -> Unit)? = null,
    trailingIcon: (@Ui () -> Unit)? = null,
    prefix: (@Ui () -> Unit)? = null,
    suffix: (@Ui () -> Unit)? = null,
    supportingText: (@Ui () -> Unit)? = null,
    isError: Boolean = false,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(),
    @Once singleLine: Boolean = true,
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once outputTransformation: OutputTransformation? = null,
    @Once interaction: Interaction = Interaction(),
    @Once containerStyle: Style = TextFieldDefaults.OutlinedContainer,
) {
    val scheme = MaterialTheme.colorScheme
    // LocalTextStyle hands its slots a snapshot, not a live style.
    val bodyLarge = untrack { MaterialTheme.typography.bodyLarge }
    val motion = LocalMotionScheme.current
    val hasLabel = label != null

    syncErrorFlag(interaction, isError = { isError }, isLiveError = isLiveProp(isError))

    val effectiveContainerStyle =
        if (containerStyle === TextFieldDefaults.OutlinedContainer) {
            containerStyle +
                style {
                    focused {
                        border(2.dp) {
                            val s = MaterialTheme.colorScheme
                            if (interaction.has(Interaction.ERROR)) s.error else s.primary
                        }
                    }
                }
        } else {
            containerStyle
        }
    // When a floating label is present, the top border needs a transparent gap at the label's place
    // and width. Zero the Style border on the outer box and draw the notched outline path in
    // Modifier.drawBehind; apply effectiveContainerStyle to a 0×0 state-probe child so Interaction
    // state blocks still drive borderWidth / borderColor on the LNode without drawing the closed
    // top edge.
    val boxStyle =
        if (hasLabel) {
            effectiveContainerStyle +
                style {
                    border(0.dp, 0)
                    hovered { border(0.dp, 0) }
                    focused { border(0.dp, 0) }
                    error { border(0.dp, 0) }
                    disabled { border(0.dp, 0) }
                }
        } else {
            effectiveContainerStyle
        }
    val outlineColor: Read<Int> = derived {
        when {
            !enabled -> scheme.onSurface.withAlpha(0.12f)
            isError -> scheme.error
            interaction.has(Interaction.FOCUSED) -> scheme.primary
            interaction.has(Interaction.HOVERED) -> scheme.onSurface
            else -> scheme.outline
        }
    }
    val outlineWidthDp: Read<Float> = derived {
        if (enabled && interaction.has(Interaction.FOCUSED)) 2f else 1f
    }

    val floatProgress: Read<Float> =
        animateFloat(spring = motion.effects) {
            if (interaction.has(Interaction.FOCUSED) || state.text.isNotEmpty()) 1f else 0f
        }

    val inputTextStyle: Read<TextStyle> = derived {
        val base = textStyle
        val c =
            when {
                base.color != Unspecified -> base.color
                !enabled -> scheme.onSurface.withAlpha(0.38f)
                else -> scheme.onSurface
            }
        base.copy(color = c)
    }
    val labelColor: Read<Int> = derived {
        when {
            !enabled -> scheme.onSurface.withAlpha(0.38f)
            isError -> scheme.error
            interaction.has(Interaction.FOCUSED) -> scheme.primary
            else -> scheme.onSurfaceVariant
        }
    }
    val secondaryColor: Read<Int> = derived {
        if (!enabled) scheme.onSurface.withAlpha(0.38f) else scheme.onSurfaceVariant
    }
    val errorOrSecondaryColor: Read<Int> = derived {
        when {
            !enabled -> scheme.onSurface.withAlpha(0.38f)
            isError -> scheme.error
            else -> scheme.onSurfaceVariant
        }
    }

    var containerHeightPx by signal(0f)
    var labelWidthPx by signal(0f)
    var labelHeightPx by signal(0f)
    var leadingSlotWidthPx by signal(0f)
    val pxPerDp = displayDensity()
    val dir = layoutDirection()
    val outlinePath = DrawPath()
    var cachedStrokeWidth = -1f
    var cachedStroke = Stroke(1f)
    val labelAnchor = if (label != null) AnchorRef() else null
    val supportingAnchor = if (supportingText != null) AnchorRef() else null
    val fieldSemantics =
        Modifier.semantics {
            if (labelAnchor != null) labelFrom(labelAnchor)
            if (supportingAnchor != null) errorFrom(supportingAnchor) { isError }
            else error { if (isError) "" else null }
        }

    val outlineOuterModifier =
        if (hasLabel) {
            Modifier.fillMaxWidth().padding(top = OutlinedLabelTopSpace)
        } else {
            Modifier.fillMaxWidth()
        }
    val outlineBoxModifier =
        if (hasLabel) {
            Modifier.fillMaxWidth()
                .style(boxStyle, interaction)
                .drawBehind {
                    val p = floatProgress.value
                    val strokeW = outlineWidthDp.value.dp.toPx()
                    if (strokeW != cachedStrokeWidth) {
                        cachedStrokeWidth = strokeW
                        cachedStroke = Stroke(strokeW)
                    }
                    val notchW = outlinedNotchWidthPx(labelWidthPx, p, density)
                    val centerX = outlinedNotchCenterXPx(labelWidthPx, density, width, isRtl)
                    buildNotchedOutlinePath(
                        path = outlinePath,
                        width = width,
                        height = height,
                        cornerRadiusPx = 4.dp.toPx(),
                        strokeWidthPx = strokeW,
                        notchCenterXPx = centerX,
                        notchWidthPx = notchW,
                    )
                    drawPath(outlinePath, outlineColor.value, style = cachedStroke)
                }
                .onSizeChanged { _, h -> containerHeightPx = h.toFloat() }
        } else {
            Modifier.fillMaxWidth().style(boxStyle, interaction).onSizeChanged { _, h ->
                containerHeightPx = h.toFloat()
            }
        }

    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth()) {
            Box(outlineOuterModifier) {
                Box(outlineBoxModifier) {
                    if (hasLabel) {
                        Box(Modifier.size(0.dp).style(effectiveContainerStyle, interaction))
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(0.dp, TextFieldDefaults.MinHeight))

                        if (leadingIcon != null) {
                            Box(
                                Modifier.onSizeChanged { w, _ -> leadingSlotWidthPx = w.toFloat() }
                                    .padding(start = 12.dp, end = 12.dp)
                            ) {
                                LocalContentColor(secondaryColor) { leadingIcon() }
                            }
                        }

                        Row(
                            Modifier.weight(1f)
                                .padding(
                                    start = if (leadingIcon == null) 16.dp else 0.dp,
                                    end = if (trailingIcon == null) 16.dp else 0.dp,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (prefix != null) {
                                Box(
                                    Modifier.padding(top = 16.dp, bottom = 16.dp, end = 2.dp)
                                        .graphicsLayer {
                                            alpha = placeholderAlpha(hasLabel, floatProgress.value)
                                        }
                                ) {
                                    LocalContentColor(secondaryColor) {
                                        LocalTextStyle(bodyLarge) { prefix() }
                                    }
                                }
                            }

                            Box(Modifier.weight(1f)) {
                                FieldInput(
                                    state = state,
                                    enabled = enabled,
                                    modifier =
                                        Modifier.fillMaxWidth()
                                            .padding(top = 16.dp, bottom = 16.dp)
                                            .then(fieldSemantics),
                                    textStyle = inputTextStyle,
                                    placeholderColor = secondaryColor,
                                    placeholderStyle = bodyLarge,
                                    placeholder = placeholder,
                                    hasLabel = hasLabel,
                                    floatProgress = floatProgress,
                                    keyboardOptions = keyboardOptions,
                                    singleLine = singleLine,
                                    onImeAction = onImeAction,
                                    interaction = interaction,
                                    outputTransformation = outputTransformation,
                                )
                            }

                            if (suffix != null) {
                                Box(
                                    Modifier.padding(start = 2.dp, top = 16.dp, bottom = 16.dp)
                                        .graphicsLayer {
                                            alpha = placeholderAlpha(hasLabel, floatProgress.value)
                                        }
                                ) {
                                    LocalContentColor(secondaryColor) {
                                        LocalTextStyle(bodyLarge) { suffix() }
                                    }
                                }
                            }
                        }

                        if (trailingIcon != null) {
                            Box(Modifier.padding(start = 12.dp, end = 12.dp)) {
                                LocalContentColor(errorOrSecondaryColor) { trailingIcon() }
                            }
                        }
                    }
                }
            }

            if (label != null) {
                Box(
                    Modifier.let { if (labelAnchor != null) it.anchor(labelAnchor) else it }
                        .onSizeChanged { w, h ->
                            labelWidthPx = w.toFloat()
                            labelHeightPx = h.toFloat()
                        }
                        .graphicsLayer {
                            val p = floatProgress.value
                            val s = labelScale(p)
                            scaleX = s
                            scaleY = s
                            translationX =
                                outlinedLabelTranslationX(
                                    progress = p,
                                    scale = s,
                                    labelWidthPx = labelWidthPx,
                                    leadingSlotWidthPx =
                                        if (leadingIcon != null) leadingSlotWidthPx else 0f,
                                    pxPerDp = pxPerDp,
                                    isRtl = dir.value == LayoutDirection.Rtl,
                                )
                            translationY =
                                outlinedLabelTranslationY(
                                    progress = p,
                                    containerHeightPx = containerHeightPx,
                                    labelHeightPx = labelHeightPx,
                                    pxPerDp = pxPerDp,
                                    singleLine = singleLine,
                                )
                        }
                ) {
                    LocalContentColor(labelColor) {
                        LocalTextStyle(bodyLarge) { label() }
                    }
                }
            }
        }

        if (supportingText != null) {
            Box(
                Modifier.fillMaxWidth()
                    .padding(start = 16.dp, top = 4.dp, end = 16.dp)
                    .let { if (supportingAnchor != null) it.anchor(supportingAnchor) else it }
            ) {
                LocalContentColor(errorOrSecondaryColor) {
                    LocalTextStyle(MaterialTheme.typography.bodySmall) { supportingText() }
                }
            }
        }
    }
}

/**
 * Convenience Material 3 [OutlinedTextField] bound two-way to [value] (a [Signal] of `String`, RFC
 * §10) through an internal [TextState] and [TextState.bindTo].
 *
 * Use this for simple form fields that only need the text as a [Signal]; pass a [TextState] to
 * [OutlinedTextField] when you need [TextState.inputTransformation], [TextState.maxLength],
 * selection, or undo/redo.
 */
@Ui
public fun OutlinedTextField(
    @Once value: Signal<String>,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    textStyle: TextStyle = MaterialTheme.typography.bodyLarge,
    label: (@Ui () -> Unit)? = null,
    placeholder: (@Ui () -> Unit)? = null,
    leadingIcon: (@Ui () -> Unit)? = null,
    trailingIcon: (@Ui () -> Unit)? = null,
    prefix: (@Ui () -> Unit)? = null,
    suffix: (@Ui () -> Unit)? = null,
    supportingText: (@Ui () -> Unit)? = null,
    isError: Boolean = false,
    @Once keyboardOptions: KeyboardOptions = KeyboardOptions(),
    @Once singleLine: Boolean = true,
    @Once onImeAction: ((ImeAction) -> Boolean)? = null,
    @Once outputTransformation: OutputTransformation? = null,
    @Once interaction: Interaction = Interaction(),
    @Once containerStyle: Style = TextFieldDefaults.OutlinedContainer,
) {
    val state = TextState(latest { value.peek() })
    state.bindTo(value)
    OutlinedTextField(
        state = state,
        modifier = modifier,
        enabled = enabled,
        textStyle = textStyle,
        label = label,
        placeholder = placeholder,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        prefix = prefix,
        suffix = suffix,
        supportingText = supportingText,
        isError = isError,
        keyboardOptions = keyboardOptions,
        singleLine = singleLine,
        onImeAction = onImeAction,
        outputTransformation = outputTransformation,
        interaction = interaction,
        containerStyle = containerStyle,
    )
}

@Ui
private fun FieldInput(
    @Once state: TextState,
    enabled: Boolean,
    @Once modifier: Modifier,
    @Once textStyle: Read<TextStyle>,
    @Once placeholderColor: Read<Int>,
    @Once placeholderStyle: TextStyle,
    placeholder: (@Ui () -> Unit)?,
    @Once hasLabel: Boolean,
    @Once floatProgress: Read<Float>,
    @Once keyboardOptions: KeyboardOptions,
    @Once singleLine: Boolean,
    @Once onImeAction: ((ImeAction) -> Boolean)?,
    @Once interaction: Interaction,
    @Once outputTransformation: OutputTransformation?,
) {
    if (placeholder != null) {
        CoreTextField(
            state = state,
            modifier = modifier,
            style = textStyle.value,
            keyboardOptions = keyboardOptions,
            singleLine = singleLine,
            onImeAction = onImeAction,
            interaction = interaction,
            placeholder = {
                Box(
                    Modifier.graphicsLayer {
                        alpha = placeholderAlpha(hasLabel, floatProgress.value)
                    }
                ) {
                    LocalContentColor(placeholderColor) {
                        LocalTextStyle(placeholderStyle) {
                            placeholder()
                        }
                    }
                }
            },
            outputTransformation = outputTransformation,
            enabled = enabled,
        )
    } else {
        CoreTextField(
            state = state,
            modifier = modifier,
            style = textStyle.value,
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

private fun syncErrorFlag(
    interaction: Interaction,
    isError: () -> Boolean,
    isLiveError: Boolean,
) {
    interaction.set(Interaction.ERROR, untrack { isError() })
    if (isLiveError)
        renderEffect(isError) { err, prev ->
            if (prev != null) interaction.set(Interaction.ERROR, err)
        }
}
