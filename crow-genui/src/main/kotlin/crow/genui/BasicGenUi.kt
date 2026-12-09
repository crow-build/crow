package crow.genui

import crow.runtime.For
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.untrack
import crow.style.Interaction
import crow.style.style
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Canvas
import crow.ui.CheckboxBase
import crow.ui.Column
import crow.ui.DisclosureBase
import crow.ui.DisclosureState
import crow.ui.FlowRow
import crow.ui.FontWeight
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.Modifier
import crow.ui.RadioButtonBase
import crow.ui.RadioGroup
import crow.ui.Role
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SelectableItemBase
import crow.ui.SelectionGroupState
import crow.ui.SliderBase
import crow.ui.SwitchBase
import crow.ui.Text
import crow.ui.TextField
import crow.ui.TextOverflow
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.border
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.minimumTouchTarget
import crow.ui.padding
import crow.ui.semantics
import crow.ui.semanticsRole
import crow.ui.size
import crow.ui.systemDarkTheme
import crow.ui.weight
import kotlin.math.roundToInt

/**
 * The colors of the basic catalog in one mode. Every role a card uses is here, so an app can
 * match its own look by passing two of these to [GenUiBasicTheme].
 */
public data class GenUiBasicColors(
    public val foreground: Int,
    public val muted: Int,
    public val surface: Int,
    public val subtle: Int,
    public val border: Int,
    public val accent: Int,
    public val onAccent: Int,
    public val positive: Int,
    public val warning: Int,
    public val danger: Int,
)

/** The basic catalog's light and dark colors; it follows the system setting live. */
public data class GenUiBasicTheme(
    public val light: GenUiBasicColors = LightColors,
    public val dark: GenUiBasicColors = DarkColors,
) {
    private companion object {
        val LightColors =
            GenUiBasicColors(
                foreground = 0xFF18181B.toInt(),
                muted = 0xFF6B6B74.toInt(),
                surface = 0xFFFFFFFF.toInt(),
                subtle = 0xFFF2F2F4.toInt(),
                border = 0xFFE2E2E6.toInt(),
                accent = 0xFF2F5BD3.toInt(),
                onAccent = 0xFFFFFFFF.toInt(),
                positive = 0xFF1C7C47.toInt(),
                warning = 0xFF9A6200.toInt(),
                danger = 0xFFC2332B.toInt(),
            )
        val DarkColors =
            GenUiBasicColors(
                foreground = 0xFFF4F4F5.toInt(),
                muted = 0xFFA1A1AA.toInt(),
                surface = 0xFF18181B.toInt(),
                subtle = 0xFF26262B.toInt(),
                border = 0xFF34343A.toInt(),
                accent = 0xFF8CA8FF.toInt(),
                onAccent = 0xFF0B1638.toInt(),
                positive = 0xFF5FD08F.toInt(),
                warning = 0xFFF2B84B.toInt(),
                danger = 0xFFFF8A80.toInt(),
            )
    }
}

/**
 * Draws one node of the standard catalog ([GenUiStandard]) with core's unstyled components, for
 * apps without a design system of their own. Pass it as [GenUiSurface]'s `component`:
 * ```kotlin
 * GenUiSurface(state, handler, component = { context, child -> BasicGenUiComponent(context, child) },
 *     fallbackContent = { Markdown(it) })
 * ```
 * Icons on buttons are left out: core has no icon font (a design system's catalog draws them).
 */
@Ui
public fun BasicGenUiComponent(
    @Once context: GenUiRenderContext,
    @Once child: @Ui (id: String) -> Unit,
    @Once theme: GenUiBasicTheme = GenUiBasicTheme(),
) {
    val dark = systemDarkTheme()
    val colors = BasicColors(theme, dark)
    val type = context.node.type
    when (type) {
        GenUiStandard.Card.type -> context.props(GenUiStandard.Card)?.let { BasicCard(context, it, colors, child) }
        GenUiStandard.Column.type -> context.props(GenUiStandard.Column)?.let { BasicColumn(context, it, child) }
        GenUiStandard.Row.type -> context.props(GenUiStandard.Row)?.let { BasicRow(context, it, child) }
        GenUiStandard.Flow.type -> context.props(GenUiStandard.Flow)?.let { BasicFlow(context, it, child) }
        GenUiStandard.Divider.type ->
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.now.border))
        GenUiStandard.Text.type -> context.props(GenUiStandard.Text)?.let { BasicText(context, it, colors) }
        GenUiStandard.Badge.type -> context.props(GenUiStandard.Badge)?.let { BasicBadge(context, it, colors) }
        GenUiStandard.Metric.type -> context.props(GenUiStandard.Metric)?.let { BasicMetric(context, it, colors) }
        GenUiStandard.KeyValueList.type ->
            context.props(GenUiStandard.KeyValueList)?.let { BasicKeyValueList(context, it, colors) }
        GenUiStandard.StepList.type -> context.props(GenUiStandard.StepList)?.let { BasicStepList(context, it, colors) }
        GenUiStandard.Chart.type -> context.props(GenUiStandard.Chart)?.let { BasicChart(it, colors, dark) }
        GenUiStandard.TextInput.type ->
            context.props(GenUiStandard.TextInput)?.let { BasicTextInput(context, it, colors) }
        GenUiStandard.Toggle.type -> context.props(GenUiStandard.Toggle)?.let { BasicToggle(context, it, colors) }
        GenUiStandard.ChoiceGroup.type ->
            context.props(GenUiStandard.ChoiceGroup)?.let { BasicChoiceGroup(context, it, colors) }
        GenUiStandard.Slider.type -> context.props(GenUiStandard.Slider)?.let { BasicSlider(context, it, colors) }
        GenUiStandard.Tabs.type -> context.props(GenUiStandard.Tabs)?.let { BasicTabs(context, it, colors, child) }
        GenUiStandard.Accordion.type -> context.props(GenUiStandard.Accordion)?.let { BasicAccordion(it, colors) }
        GenUiStandard.Button.type -> context.props(GenUiStandard.Button)?.let { BasicButton(context, it, colors) }
    }
}

/** Renders every child of [context]'s node in order, keeping each one mounted as others arrive. */
@Ui
public fun GenUiChildren(@Once context: GenUiRenderContext, @Once child: @Ui (id: String) -> Unit) {
    // Keyed by id: a child streamed in between two others mounts there, and the rest stay put.
    For(context.childIds, key = { it }) { id -> child(id) }
}

/** The theme's colors for the current mode; [now] is tracked, so reads follow dark mode live. */
private class BasicColors(private val theme: GenUiBasicTheme, private val dark: Read<Boolean>) {
    val now: GenUiBasicColors
        get() = if (dark.value) theme.dark else theme.light

    fun tone(tone: String?): Int =
        when (tone) {
            "muted" -> now.muted
            "accent" -> now.accent
            "positive" -> now.positive
            "warning" -> now.warning
            "danger" -> now.danger
            else -> now.foreground
        }
}

private val CardShape = RoundedCornerShape(14.dp)
private val ControlShape = RoundedCornerShape(10.dp)
private val ChipShape = RoundedCornerShape(8.dp)
private val BadgeShape = RoundedCornerShape(6.dp)
private val DotShape = RoundedCornerShape(999.dp)

private fun gap(name: String) =
    when (name) {
        "xs" -> 4.dp
        "md" -> 12.dp
        "lg" -> 16.dp
        else -> 8.dp
    }

private val Body = TextStyle(fontSizeSp = 14f, lineHeightSp = 20f)
private val Label = TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.Medium)
private val Caption = TextStyle(fontSizeSp = 12f, lineHeightSp = 16f)

@Ui
private fun BasicCard(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.CardProps,
    @Once colors: BasicColors,
    @Once child: @Ui (id: String) -> Unit,
) {
    val padding = if (props.padding == "sm") 10.dp else 16.dp
    val isRoot by { context.state.header.value.rootId == context.node.id }
    Column(
        Modifier.fillMaxWidth()
            .background(colors.now.surface, CardShape)
            .border(1.dp, colors.now.border, CardShape)
            .padding(padding),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        props.title?.let {
            Text(
                context.text(it),
                style = TextStyle(fontSizeSp = 16f, fontWeight = FontWeight.SemiBold),
                color = colors.now.foreground,
                modifier = Modifier.semantics { heading() },
            )
        }
        props.subtitle?.let { Text(context.text(it), style = Caption, color = colors.now.muted) }
        GenUiChildren(context, child)
        // A card built from content the person didn't write says where that content came from.
        if (isRoot && context.security.tainted) {
            val sources = context.security.taintSources.joinToString(", ").ifEmpty { "outside content" }
            Text("Built from $sources", style = Caption, color = colors.now.muted)
        }
    }
}

@Ui
private fun BasicColumn(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.ColumnProps,
    @Once child: @Ui (id: String) -> Unit,
) {
    val align =
        when (props.align) {
            "center" -> Alignment.CenterHorizontally
            "end" -> Alignment.End
            else -> Alignment.Start
        }
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(gap(props.gap)),
        horizontalAlignment = align,
    ) {
        GenUiChildren(context, child)
    }
}

@Ui
private fun BasicRow(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.RowProps,
    @Once child: @Ui (id: String) -> Unit,
) {
    val arrangement =
        when (props.justify) {
            "between" -> Arrangement.SpaceBetween
            "end" -> Arrangement.spacedBy(gap(props.gap), Arrangement.End)
            else -> Arrangement.spacedBy(gap(props.gap))
        }
    val align =
        when (props.align) {
            "start" -> Alignment.Top
            "end" -> Alignment.Bottom
            else -> Alignment.CenterVertically
        }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = arrangement, verticalAlignment = align) {
        GenUiChildren(context, child)
    }
}

@Ui
private fun BasicFlow(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.FlowProps,
    @Once child: @Ui (id: String) -> Unit,
) {
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(gap(props.gap)),
        verticalArrangement = Arrangement.spacedBy(gap(props.gap)),
    ) {
        GenUiChildren(context, child)
    }
}

@Ui
private fun BasicText(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.TextProps,
    @Once colors: BasicColors,
) {
    val style =
        when (props.variant) {
            "title" -> TextStyle(fontSizeSp = 18f, fontWeight = FontWeight.SemiBold, lineHeightSp = 24f)
            "subtitle" -> TextStyle(fontSizeSp = 15f, fontWeight = FontWeight.Medium, lineHeightSp = 20f)
            "caption" -> Caption
            "mono" -> TextStyle(fontSizeSp = 13f, lineHeightSp = 18f, monospace = true)
            else -> Body
        }
    val tone = if (props.variant == "caption" && props.tone == "default") "muted" else props.tone
    val heading = props.variant == "title" || props.variant == "subtitle"
    Text(
        context.text(props.text),
        style = style,
        color = colors.tone(tone),
        maxLines = props.maxLines ?: Int.MAX_VALUE,
        overflow = TextOverflow.Ellipsis,
        modifier = if (heading) Modifier.semantics { heading() } else Modifier,
    )
}

@Ui
private fun BasicBadge(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.BadgeProps,
    @Once colors: BasicColors,
) {
    val variant = props.variant
    Box(
        Modifier.background(
                when (variant) {
                    "default" -> colors.now.accent
                    "destructive" -> colors.now.danger
                    "outline" -> colors.now.surface
                    else -> colors.now.subtle
                },
                BadgeShape,
            )
            .border(1.dp, if (variant == "outline") colors.now.border else 0, BadgeShape)
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(
            context.text(props.label),
            style = TextStyle(fontSizeSp = 12f, fontWeight = FontWeight.Medium),
            color =
                when (variant) {
                    "default" -> colors.now.onAccent
                    "destructive" -> colors.now.surface
                    else -> colors.now.foreground
                },
            maxLines = 1,
        )
    }
}

@Ui
private fun BasicMetric(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.MetricProps,
    @Once colors: BasicColors,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(context.text(props.label), style = Caption, color = colors.now.muted)
        Text(
            context.text(props.value),
            style = TextStyle(fontSizeSp = 24f, fontWeight = FontWeight.SemiBold),
            color = colors.now.foreground,
        )
        props.delta?.let { delta ->
            val arrow =
                when (props.trend) {
                    "up" -> "↑ "
                    "down" -> "↓ "
                    else -> ""
                }
            Text(
                arrow + context.text(delta),
                style = TextStyle(fontSizeSp = 12f, fontWeight = FontWeight.Medium),
                color =
                    when (props.trend) {
                        "up" -> colors.now.positive
                        "down" -> colors.now.danger
                        else -> colors.now.muted
                    },
            )
        }
    }
}

@Ui
private fun BasicKeyValueList(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.KeyValueListProps,
    @Once colors: BasicColors,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        For(props.items) { item ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(context.text(item.label), style = Body, color = colors.now.muted)
                    item.caption?.let { Text(context.text(it), style = Caption, color = colors.now.muted) }
                }
                Text(context.text(item.value), style = Label, color = colors.now.foreground)
            }
        }
    }
}

@Ui
private fun BasicStepList(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.StepListProps,
    @Once colors: BasicColors,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        For(props.steps.withIndex().toList()) { (index, step) ->
            val status =
                when (step.status) {
                    "done" -> "Done"
                    "current" -> "In progress"
                    "error" -> "Failed"
                    else -> "Not started"
                }
            Row(
                Modifier.fillMaxWidth().semantics { stateDescription = status },
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val filled = step.status != "pending"
                Box(
                    Modifier.size(22.dp)
                        .background(
                            when (step.status) {
                                "done" -> colors.now.positive
                                "current" -> colors.now.accent
                                "error" -> colors.now.danger
                                else -> colors.now.subtle
                            },
                            DotShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        when (step.status) {
                            "done" -> "✓"
                            "error" -> "!"
                            else -> "${index + 1}"
                        },
                        style = TextStyle(fontSizeSp = 11f, fontWeight = FontWeight.SemiBold),
                        color = if (filled) colors.now.surface else colors.now.muted,
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(context.text(step.title), style = Label, color = colors.now.foreground)
                    step.subtitle?.let { Text(context.text(it), style = Caption, color = colors.now.muted) }
                }
            }
        }
    }
}

@Ui
private fun BasicChart(
    @Once props: GenUiStandard.ChartProps,
    @Once colors: BasicColors,
    @Once dark: Read<Boolean>,
) {
    // The chart draws with fixed colors, so a mode change redraws it in the new ones.
    val isDark by { dark.value }
    For(listOf(isDark), key = { it }) { _ ->
        val c = untrack { colors.now }
        val style =
            GenUiChartStyle(
                tones =
                    mapOf(
                        "default" to c.foreground,
                        "accent" to c.accent,
                        "positive" to c.positive,
                        "warning" to c.warning,
                        "danger" to c.danger,
                    ),
                series = listOf(c.accent, c.positive, c.warning, c.danger, c.muted),
                track = c.subtle,
                label = TextStyle(fontSizeSp = 12f, color = c.muted),
                value = TextStyle(fontSizeSp = 12f, fontWeight = FontWeight.Medium, color = c.foreground),
                title = TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.Medium, color = c.foreground),
            )
        GenUiChart(props, style)
    }
}

@Ui
private fun BasicTextInput(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.TextInputProps,
    @Once colors: BasicColors,
) {
    val store = context.store
    if (props.required) context.state.requirePath(props.bind)
    val field = TextState(untrack { store.peek(props.bind).takeIf { it != GenUiValue.Null }?.displayText().orEmpty() })
    field.maxLength = props.maxLength
    val number = props.keyboard == "number"
    val stopListening =
        field.addChangeListener { change ->
            if (change.textChanged) {
                val text = field.text
                val number = if (number) text.toDoubleOrNull() else null
                context.write(props.bind, number?.let { GenUiValue.Num(it) } ?: GenUiValue.Str(text))
            }
        }
    onCleanup(stopListening)
    val missing by { context.state.isMissing(props.bind) }
    val hint = props.placeholder
    val placeholder: (@Ui () -> Unit)? =
        if (hint != null) {
            { Text(hint, style = TextStyle(fontSizeSp = 15f)) }
        } else {
            null
        }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(context.text(props.label), style = Label, color = colors.now.foreground)
        TextField(
            field,
            modifier =
                Modifier.fillMaxWidth()
                    .background(colors.now.surface, ControlShape)
                    .border(1.dp, if (missing) colors.now.danger else colors.now.border, ControlShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .semantics {
                        label { context.text(props.label) }
                        error { if (missing) "Required" else null }
                    },
            style = TextStyle(fontSizeSp = 15f, color = colors.now.foreground),
            keyboardOptions =
                KeyboardOptions(
                    type =
                        when (props.keyboard) {
                            "number" -> KeyboardType.Decimal
                            "email" -> KeyboardType.Email
                            "phone" -> KeyboardType.Phone
                            else -> KeyboardType.Text
                        }
                ),
            singleLine = !props.multiline,
            placeholder = placeholder,
        )
        if (missing) Text("Required", style = Caption, color = colors.now.danger)
    }
}

@Ui
private fun BasicToggle(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.ToggleProps,
    @Once colors: BasicColors,
) {
    val checked by { context.store.read(props.bind).isTruthy }
    val onChange: (Boolean) -> Unit = { context.write(props.bind, GenUiValue.Bool(it)) }
    val label: @Ui () -> Unit = {
        Column(Modifier.weight(1f)) {
            Text(context.text(props.label), style = Label, color = colors.now.foreground)
            props.subtitle?.let { Text(context.text(it), style = Caption, color = colors.now.muted) }
        }
    }
    val rowModifier = Modifier.fillMaxWidth().minimumTouchTarget()
    if (props.kind == "checkbox") {
        CheckboxBase(checked, onChange, rowModifier, interaction = Interaction()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CheckMark(checked, colors)
                label()
            }
        }
    } else {
        SwitchBase(checked, onChange, rowModifier, interaction = Interaction()) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                label()
                Box(
                    Modifier.size(44.dp, 26.dp)
                        .background(if (checked) colors.now.accent else colors.now.border, DotShape)
                        .padding(3.dp),
                    contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
                ) {
                    Box(Modifier.size(20.dp).background(if (checked) colors.now.onAccent else colors.now.surface, DotShape))
                }
            }
        }
    }
}

@Ui
private fun CheckMark(checked: Boolean, @Once colors: BasicColors) {
    Box(
        Modifier.size(20.dp)
            .background(if (checked) colors.now.accent else colors.now.surface, BadgeShape)
            .border(1.5.dp, if (checked) colors.now.accent else colors.now.muted, BadgeShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            if (checked) "✓" else "",
            style = TextStyle(fontSizeSp = 13f, fontWeight = FontWeight.Bold),
            color = colors.now.onAccent,
        )
    }
}

@Ui
private fun BasicChoiceGroup(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.ChoiceGroupProps,
    @Once colors: BasicColors,
) {
    val store = context.store
    fun isChosen(value: String): Boolean =
        when (val current = store.read(props.bind)) {
            is GenUiValue.StrList -> value in current.values
            is GenUiValue.Str -> current.value == value
            else -> false
        }
    fun choose(value: String) {
        if (!props.multiple) {
            context.write(props.bind, GenUiValue.Str(value))
            return
        }
        val current = (store.peek(props.bind) as? GenUiValue.StrList)?.values.orEmpty()
        context.write(props.bind, GenUiValue.StrList(if (value in current) current - value else current + value))
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        props.label?.let { Text(context.text(it), style = Label, color = colors.now.foreground) }
        if (props.style == "radio") {
            val options: @Ui () -> Unit = {
                For(props.options) { option ->
                    val chosen by { isChosen(option.value) }
                    val row: @Ui () -> Unit = {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (props.multiple) {
                                CheckMark(chosen, colors)
                            } else {
                                Box(
                                    Modifier.size(20.dp)
                                        .border(1.5.dp, if (chosen) colors.now.accent else colors.now.muted, DotShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(Modifier.size(10.dp).background(if (chosen) colors.now.accent else 0, DotShape))
                                }
                            }
                            Column(Modifier.weight(1f)) {
                                Text(context.text(option.label), style = Body, color = colors.now.foreground)
                                option.subtitle?.let { Text(context.text(it), style = Caption, color = colors.now.muted) }
                            }
                        }
                    }
                    val modifier = Modifier.fillMaxWidth().minimumTouchTarget().padding(vertical = 6.dp)
                    if (props.multiple) {
                        CheckboxBase(chosen, { choose(option.value) }, modifier, interaction = Interaction()) { row() }
                    } else {
                        RadioButtonBase(chosen, { choose(option.value) }, modifier, interaction = Interaction()) { row() }
                    }
                }
            }
            if (props.multiple) Column(Modifier.fillMaxWidth()) { options() } else RadioGroup(Modifier.fillMaxWidth()) { options() }
        } else {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                For(props.options) { option ->
                    val chosen by { isChosen(option.value) }
                    val chip =
                        Modifier.minimumTouchTarget()
                            .clip(ChipShape)
                            .background(if (chosen) colors.now.accent else colors.now.subtle, ChipShape)
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    val label: @Ui () -> Unit = {
                        Text(
                            context.text(option.label),
                            style = Label,
                            color = if (chosen) colors.now.onAccent else colors.now.foreground,
                        )
                    }
                    if (props.multiple) {
                        CheckboxBase(chosen, { choose(option.value) }, chip, interaction = Interaction()) { label() }
                    } else {
                        RadioButtonBase(chosen, { choose(option.value) }, chip, interaction = Interaction()) { label() }
                    }
                }
            }
        }
    }
}

@Ui
private fun BasicSlider(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.SliderProps,
    @Once colors: BasicColors,
) {
    val store = context.store
    val min = props.min.toFloat()
    val max = props.max.toFloat().coerceAtLeast(min)
    // A step that divides the range into at most 1000 stops snaps; anything finer is continuous.
    val stops = props.step?.takeIf { it > 0 }?.let { ((props.max - props.min) / it).roundToInt() }
    val steps = if (stops != null && stops in 1..1000) stops - 1 else 0
    val current by { ((store.read(props.bind) as? GenUiValue.Num)?.value?.toFloat() ?: min).coerceIn(min, max) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(context.text(props.label), style = Label, color = colors.now.foreground)
            Text(formatValue(current.toDouble(), props.unit), style = Label, color = colors.now.muted)
        }
        SliderBase(
            value = current,
            onValueChange = { context.write(props.bind, GenUiValue.Num(snap(it.toDouble(), props))) },
            modifier =
                Modifier.fillMaxWidth().height(32.dp).semantics {
                    contentDescription { context.text(props.label) }
                },
            valueRange = min..max,
            steps = steps,
            track = { fraction ->
                val track = colors.now.subtle
                val fill = colors.now.accent
                Canvas(Modifier.fillMaxWidth().height(6.dp)) {
                    val radius = height / 2f
                    val f = fraction()
                    drawRoundRect(track, radius)
                    val (left, right) = barSpan(f, width, isRtl)
                    drawRoundRect(fill, radius, left = left, right = right)
                }
            },
            thumb = { Box(Modifier.size(22.dp).background(colors.now.accent, DotShape)) },
        )
    }
}

private fun snap(value: Double, props: GenUiStandard.SliderProps): Double {
    val step = props.step?.takeIf { it > 0 } ?: return value
    return (props.min + ((value - props.min) / step).roundToInt() * step).coerceIn(props.min, props.max)
}

@Ui
private fun BasicTabs(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.TabsProps,
    @Once colors: BasicColors,
    @Once child: @Ui (id: String) -> Unit,
) {
    val store = context.store
    val first = props.tabs.firstOrNull()?.id.orEmpty()
    val selected by { (store.read(props.bind) as? GenUiValue.Str)?.value?.takeIf { id -> props.tabs.any { it.id == id } } ?: first }
    val group = SelectionGroupState(setOf(untrack { selected }), multiSelect = false, allowEmpty = false)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            Modifier.fillMaxWidth().background(colors.now.subtle, ControlShape).padding(3.dp).semanticsRole(Role.TabList),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            For(props.tabs) { tab ->
                val isSelected by { selected == tab.id }
                SelectableItemBase(
                    tab.id,
                    group,
                    Modifier.weight(1f)
                        .minimumTouchTarget()
                        .background(if (isSelected) colors.now.surface else colors.now.subtle, ChipShape)
                        .padding(horizontal = 8.dp, vertical = 7.dp),
                    role = Role.Tab,
                    onSelect = { context.write(props.bind, GenUiValue.Str(it)) },
                ) {
                    Text(
                        context.text(tab.label),
                        style = TextStyle(fontSizeSp = 13f, fontWeight = FontWeight.Medium, textAlign = crow.ui.TextAlign.Center),
                        color = if (isSelected) colors.now.foreground else colors.now.muted,
                        maxLines = 1,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        // Child N is tab N's content; only the selected one is mounted.
        val index by { props.tabs.indexOfFirst { it.id == selected } }
        val shown by { context.childIds.getOrNull(index) }
        For(listOfNotNull(shown), key = { it }) { id -> child(id) }
    }
}

@Ui
private fun BasicAccordion(@Once props: GenUiStandard.AccordionProps, @Once colors: BasicColors) {
    Column(Modifier.fillMaxWidth()) {
        For(props.items.withIndex().toList()) { (index, item) ->
            if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(colors.now.border))
            DisclosureBase(
                DisclosureState(item.id == props.defaultOpenId),
                Modifier.fillMaxWidth(),
                trigger = { expanded ->
                    Row(
                        Modifier.fillMaxWidth().minimumTouchTarget().padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(item.title, style = Label, color = colors.now.foreground, modifier = Modifier.weight(1f))
                        Text(if (expanded) "−" else "+", style = Label, color = colors.now.muted)
                    }
                },
            ) {
                Text(item.body, style = Body, color = colors.now.muted, modifier = Modifier.padding(bottom = 10.dp))
            }
        }
    }
}

@Ui
private fun BasicButton(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.ButtonProps,
    @Once colors: BasicColors,
) {
    val condition = props.disabledWhen
    val enabled by { context.hasEvent("click") && (condition == null || !context.store.evaluate(condition)) }
    val variant = props.variant
    val buttonStyle = style {
        shape(ControlShape)
        padding(horizontal = 16.dp, vertical = 10.dp)
        background {
            when (variant) {
                "primary" -> colors.now.accent
                "destructive" -> colors.now.danger
                "secondary" -> colors.now.subtle
                else -> colors.now.surface
            }
        }
        if (variant == "outline") border(1.dp) { colors.now.border }
        contentColor {
            when (variant) {
                "primary" -> colors.now.onAccent
                "destructive" -> colors.now.surface
                "ghost" -> colors.now.accent
                else -> colors.now.foreground
            }
        }
        textStyle(TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.SemiBold, textAlign = crow.ui.TextAlign.Center))
        pressed { scale(0.97f) }
        disabled { alpha(0.45f) }
    }
    ButtonBase(
        onClick = { context.fire("click") },
        modifier = Modifier.minimumTouchTarget().clip(ControlShape),
        style = buttonStyle,
        enabled = enabled,
        interaction = Interaction(),
    ) {
        Text(context.text(props.label), maxLines = 1)
    }
}
