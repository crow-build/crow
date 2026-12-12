package crow.lens.agent

import crow.genui.GenUiActionHandler
import crow.genui.GenUiChart
import crow.genui.GenUiChartStyle
import crow.genui.GenUiChildren
import crow.genui.GenUiRenderContext
import crow.genui.GenUiSecurityPolicy
import crow.genui.GenUiSpec
import crow.genui.GenUiStandard
import crow.genui.GenUiStateRegistry
import crow.genui.GenUiSurface
import crow.genui.GenUiValue
import crow.lens.Accordion
import crow.lens.AccordionItem
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Card
import crow.lens.Checkbox
import crow.lens.Input
import crow.lens.Lens
import crow.lens.RadioGroup
import crow.lens.RadioItem
import crow.lens.SegmentedControl
import crow.lens.Skeleton
import crow.lens.Slider
import crow.lens.Switch
import crow.lens.TabList
import crow.lens.TabTrigger
import crow.lens.Tabs
import crow.lens.TextArea
import crow.markdown.DefaultMarkdownCodeBlock
import crow.markdown.LocalMarkdownBlockId
import crow.markdown.MarkdownBlock
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.TabSet
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.renderEffect
import crow.signals.untrack
import crow.symbols.Symbols
import crow.symbols.rounded.Add
import crow.symbols.rounded.Alarm
import crow.symbols.rounded.ArrowForward
import crow.symbols.rounded.CalendarToday
import crow.symbols.rounded.Call
import crow.symbols.rounded.Check
import crow.symbols.rounded.Close
import crow.symbols.rounded.Delete
import crow.symbols.rounded.Edit
import crow.symbols.rounded.Info
import crow.symbols.rounded.Link
import crow.symbols.rounded.LocationOn
import crow.symbols.rounded.Mail
import crow.symbols.rounded.Remove
import crow.symbols.rounded.Schedule
import crow.symbols.rounded.Search
import crow.symbols.rounded.Send
import crow.symbols.rounded.Share
import crow.symbols.rounded.Star
import crow.symbols.rounded.Warning
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.FlowRow
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.SelectionGroupState
import crow.ui.Symbol
import crow.ui.TabSetHost
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import crow.ui.weight
import crow.ui.wrapContentHeight
import kotlin.math.roundToInt

/**
 * What a Lens chat needs to draw `crow-ui` cards in replies: the cards' [registry] (kept per
 * message, so cards keep their state while the list scrolls and can be saved), the app's
 * [handler] for taps that reach outside a card, and the reply's [security] policy.
 */
public class LensGenUiCards(
    public val registry: GenUiStateRegistry,
    public val handler: GenUiActionHandler,
    public val security: GenUiSecurityPolicy = GenUiSecurityPolicy(),
)

/**
 * Draws a Markdown code [block]: a `crow-ui` fence as a live Lens card from [cards], any other
 * fence as Markdown's own code block. While the fence streams the card fills in node by node; a
 * card that can't be drawn (a newer spec version, or no root) shows its fallback text with its
 * source under "View source".
 */
@Ui
public fun LensGenUiFence(block: MarkdownBlock.CodeBlock, @Once cards: LensGenUiCards) {
    val isCard by { block.language == GenUiSpec.FENCE_LANGUAGE }
    if (isCard) {
        // Keyed by the block's id: the slot remounts when the block commits, the card doesn't.
        val state = cards.registry.state(LocalMarkdownBlockId.current ?: 0L)
        renderEffect({ block.code to block.isClosed }) { (code, closed), _ ->
            state.setSource(code, closed)
        }
        GenUiSurface(
            state,
            cards.handler,
            component = { context, child -> LensGenUiComponent(context, child) },
            fallbackContent = { fallback ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (fallback.isNotBlank()) Text(fallback, style = Lens.typography.body)
                    Accordion { AccordionItem("View source", divider = false) { DefaultMarkdownCodeBlock(block) } }
                }
            },
            securityPolicy = cards.security,
            modifier = Modifier.fillMaxWidth(),
            placeholder = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Skeleton(Modifier.fillMaxWidth().height(20.dp))
                    Skeleton(Modifier.fillMaxWidth().height(64.dp))
                }
            },
        )
    } else {
        DefaultMarkdownCodeBlock(block)
    }
}

/**
 * Draws one node of the standard catalog ([GenUiStandard]) with Lens components: pass it as
 * `GenUiSurface`'s `component`. Lens's colors, type, radii and dark mode apply, icons are Material
 * Symbols Rounded, and charts are `crow-genui`'s [GenUiChart] in Lens colors.
 */
@Ui
public fun LensGenUiComponent(@Once context: GenUiRenderContext, @Once child: @Ui (id: String) -> Unit) {
    when (context.node.type) {
        GenUiStandard.Card.type -> context.props(GenUiStandard.Card)?.let { LensCard(context, it, child) }
        GenUiStandard.Column.type ->
            context.props(GenUiStandard.Column)?.let { props ->
                Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(gap(props.gap)),
                    horizontalAlignment =
                        when (props.align) {
                            "center" -> Alignment.CenterHorizontally
                            "end" -> Alignment.End
                            else -> Alignment.Start
                        },
                ) {
                    GenUiChildren(context, child)
                }
            }
        GenUiStandard.Row.type ->
            context.props(GenUiStandard.Row)?.let { props ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement =
                        when (props.justify) {
                            "between" -> Arrangement.SpaceBetween
                            "end" -> Arrangement.spacedBy(gap(props.gap), Arrangement.End)
                            else -> Arrangement.spacedBy(gap(props.gap))
                        },
                    verticalAlignment =
                        when (props.align) {
                            "start" -> Alignment.Top
                            "end" -> Alignment.Bottom
                            else -> Alignment.CenterVertically
                        },
                ) {
                    GenUiChildren(context, child)
                }
            }
        GenUiStandard.Flow.type ->
            context.props(GenUiStandard.Flow)?.let { props ->
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(gap(props.gap)),
                    verticalArrangement = Arrangement.spacedBy(gap(props.gap)),
                ) {
                    GenUiChildren(context, child)
                }
            }
        GenUiStandard.Divider.type -> Box(Modifier.fillMaxWidth().height(1.dp).background(Lens.colors.separator))
        GenUiStandard.Text.type -> context.props(GenUiStandard.Text)?.let { LensText(context, it) }
        GenUiStandard.Badge.type ->
            context.props(GenUiStandard.Badge)?.let { props ->
                Badge(
                    context.text(props.label),
                    variant =
                        when (props.variant) {
                            "default" -> BadgeVariant.Default
                            "outline" -> BadgeVariant.Outline
                            "destructive" -> BadgeVariant.Destructive
                            else -> BadgeVariant.Secondary
                        },
                )
            }
        GenUiStandard.Metric.type -> context.props(GenUiStandard.Metric)?.let { LensMetric(context, it) }
        GenUiStandard.KeyValueList.type -> context.props(GenUiStandard.KeyValueList)?.let { LensKeyValues(context, it) }
        GenUiStandard.StepList.type -> context.props(GenUiStandard.StepList)?.let { LensSteps(context, it) }
        GenUiStandard.Chart.type -> context.props(GenUiStandard.Chart)?.let { LensChart(it) }
        GenUiStandard.TextInput.type -> context.props(GenUiStandard.TextInput)?.let { LensTextInput(context, it) }
        GenUiStandard.Toggle.type -> context.props(GenUiStandard.Toggle)?.let { LensToggle(context, it) }
        GenUiStandard.ChoiceGroup.type -> context.props(GenUiStandard.ChoiceGroup)?.let { LensChoices(context, it) }
        GenUiStandard.Slider.type -> context.props(GenUiStandard.Slider)?.let { LensSlider(context, it) }
        GenUiStandard.Tabs.type -> context.props(GenUiStandard.Tabs)?.let { LensTabs(context, it, child) }
        GenUiStandard.Accordion.type ->
            context.props(GenUiStandard.Accordion)?.let { props ->
                Accordion(Modifier.fillMaxWidth()) {
                    For(props.items.withIndex().toList()) { (index, item) ->
                        AccordionItem(
                            context.text(item.title),
                            state = crow.ui.DisclosureState(item.id == props.defaultOpenId),
                            divider = index < props.items.size - 1,
                        ) {
                            Text(
                                context.text(item.body),
                                style = Lens.typography.subheadline,
                                color = Lens.colors.secondaryLabel,
                            )
                        }
                    }
                }
            }
        GenUiStandard.Button.type -> context.props(GenUiStandard.Button)?.let { LensButton(context, it) }
    }
}

/** The symbol for each of the standard catalog's icon names ([GenUiStandard.ICONS]). */
internal fun lensSymbol(name: String): Symbol? =
    when (name) {
        "check" -> Symbols.Rounded.Check
        "close" -> Symbols.Rounded.Close
        "add" -> Symbols.Rounded.Add
        "remove" -> Symbols.Rounded.Remove
        "edit" -> Symbols.Rounded.Edit
        "delete" -> Symbols.Rounded.Delete
        "search" -> Symbols.Rounded.Search
        "share" -> Symbols.Rounded.Share
        "send" -> Symbols.Rounded.Send
        "calendar" -> Symbols.Rounded.CalendarToday
        "clock" -> Symbols.Rounded.Schedule
        "alarm" -> Symbols.Rounded.Alarm
        "location" -> Symbols.Rounded.LocationOn
        "phone" -> Symbols.Rounded.Call
        "mail" -> Symbols.Rounded.Mail
        "link" -> Symbols.Rounded.Link
        "star" -> Symbols.Rounded.Star
        "info" -> Symbols.Rounded.Info
        "warning" -> Symbols.Rounded.Warning
        "arrow_forward" -> Symbols.Rounded.ArrowForward
        else -> null
    }

private fun gap(name: String) =
    when (name) {
        "xs" -> 4.dp
        "md" -> 12.dp
        "lg" -> 16.dp
        else -> 8.dp
    }

private fun toneColor(tone: String?): Int =
    when (tone) {
        "muted" -> Lens.colors.secondaryLabel
        "accent" -> Lens.colors.accent
        "positive" -> Lens.colors.green
        "warning" -> Lens.colors.orange
        "danger" -> Lens.colors.red
        else -> Lens.colors.foreground
    }

@Ui
private fun LensCard(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.CardProps,
    @Once child: @Ui (id: String) -> Unit,
) {
    val isRoot by { context.state.header.value.rootId == context.node.id }
    Card {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (props.title != null || props.subtitle != null) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    props.title?.let {
                        Text(
                            context.text(it),
                            style = Lens.typography.headline,
                            color = Lens.colors.foreground,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                    props.subtitle?.let {
                        Text(context.text(it), style = Lens.typography.footnote, color = Lens.colors.secondaryLabel)
                    }
                }
            }
            GenUiChildren(context, child)
            // A card built from content the person didn't write says where that content came from.
            if (isRoot && context.security.tainted) {
                val sources = context.security.taintSources.joinToString(", ").ifEmpty { "outside content" }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Symbols.Rounded.Info, size = 14.dp, tint = Lens.colors.secondaryLabel)
                    Text("Built from $sources", style = Lens.typography.caption1, color = Lens.colors.secondaryLabel)
                }
            }
        }
    }
}

@Ui
private fun LensText(@Once context: GenUiRenderContext, @Once props: GenUiStandard.TextProps) {
    val style =
        when (props.variant) {
            "title" -> Lens.typography.title3
            "subtitle" -> Lens.typography.headline
            "caption" -> Lens.typography.footnote
            "mono" -> Lens.typography.callout.copy(monospace = true)
            else -> Lens.typography.body
        }
    val tone = if (props.variant == "caption" && props.tone == "default") "muted" else props.tone
    val heading = props.variant == "title" || props.variant == "subtitle"
    Text(
        context.text(props.text),
        style = style,
        color = toneColor(tone),
        maxLines = props.maxLines ?: Int.MAX_VALUE,
        overflow = TextOverflow.Ellipsis,
        modifier = if (heading) Modifier.semantics { heading() } else Modifier,
    )
}

@Ui
private fun LensMetric(@Once context: GenUiRenderContext, @Once props: GenUiStandard.MetricProps) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(context.text(props.label), style = Lens.typography.footnote, color = Lens.colors.secondaryLabel)
        Text(context.text(props.value), style = Lens.typography.title1, color = Lens.colors.foreground)
        props.delta?.let { delta ->
            val arrow =
                when (props.trend) {
                    "up" -> "↑ "
                    "down" -> "↓ "
                    else -> ""
                }
            Text(
                arrow + context.text(delta),
                style = Lens.typography.footnote.copy(fontWeight = FontWeight.Medium),
                color =
                    when (props.trend) {
                        "up" -> Lens.colors.green
                        "down" -> Lens.colors.red
                        else -> Lens.colors.secondaryLabel
                    },
            )
        }
    }
}

@Ui
private fun LensKeyValues(@Once context: GenUiRenderContext, @Once props: GenUiStandard.KeyValueListProps) {
    Column(Modifier.fillMaxWidth()) {
        For(props.items.withIndex().toList()) { (index, item) ->
            if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Lens.colors.separator))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).height(44.dp), verticalArrangement = Arrangement.Center) {
                    Text(context.text(item.label), style = Lens.typography.subheadline, color = Lens.colors.secondaryLabel)
                    item.caption?.let {
                        Text(context.text(it), style = Lens.typography.caption1, color = Lens.colors.tertiaryLabel)
                    }
                }
                Text(
                    context.text(item.value),
                    style = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium),
                    color = Lens.colors.foreground,
                )
            }
        }
    }
}

@Ui
private fun LensSteps(@Once context: GenUiRenderContext, @Once props: GenUiStandard.StepListProps) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    Modifier.size(24.dp)
                        .background(
                            when (step.status) {
                                "done" -> Lens.colors.green
                                "current" -> Lens.colors.accent
                                "error" -> Lens.colors.red
                                else -> Lens.colors.secondaryFill
                            },
                            CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    when (step.status) {
                        "done" -> Icon(Symbols.Rounded.Check, size = 16.dp, tint = 0xFFFFFFFF.toInt())
                        "error" -> Icon(Symbols.Rounded.Close, size = 16.dp, tint = 0xFFFFFFFF.toInt())
                        else ->
                            Text(
                                "${index + 1}",
                                style = Lens.typography.caption1.copy(fontWeight = FontWeight.SemiBold),
                                color = if (step.status == "current") Lens.colors.onAccent else Lens.colors.secondaryLabel,
                            )
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(context.text(step.title), style = Lens.typography.subheadline, color = Lens.colors.foreground)
                    step.subtitle?.let {
                        Text(context.text(it), style = Lens.typography.caption1, color = Lens.colors.secondaryLabel)
                    }
                }
            }
        }
    }
}

@Ui
private fun LensChart(@Once props: GenUiStandard.ChartProps) {
    // The chart draws with fixed colors, so a mode change redraws it in the new ones.
    val dark by { Lens.colors.dark }
    For(listOf(dark), key = { it }) { _ ->
        val style = untrack {
            val c = Lens.colors
            GenUiChartStyle(
                tones =
                    mapOf(
                        "default" to c.foreground,
                        "accent" to c.accent,
                        "positive" to c.green,
                        "warning" to c.orange,
                        "danger" to c.red,
                    ),
                series = listOf(c.accent, c.green, c.orange, c.red, c.gray),
                track = c.secondaryFill,
                label = Lens.typography.caption1.copy(color = c.secondaryLabel),
                value = Lens.typography.caption1.copy(fontWeight = FontWeight.Medium, color = c.foreground),
                title = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium, color = c.foreground),
            )
        }
        GenUiChart(props, style)
    }
}

@Ui
private fun LensTextInput(@Once context: GenUiRenderContext, @Once props: GenUiStandard.TextInputProps) {
    val store = context.store
    if (props.required) context.state.requirePath(props.bind)
    val field = TextState(untrack { store.peek(props.bind).takeIf { it != GenUiValue.Null }?.displayText().orEmpty() })
    field.maxLength = props.maxLength
    val numeric = props.keyboard == "number"
    val stopListening =
        field.addChangeListener { change ->
            if (change.textChanged) {
                val text = field.text
                val number = if (numeric) text.toDoubleOrNull() else null
                context.write(props.bind, number?.let { GenUiValue.Num(it) } ?: GenUiValue.Str(text))
            }
        }
    onCleanup(stopListening)
    val error by { if (context.state.isMissing(props.bind)) "Required" else null }
    val keyboard =
        KeyboardOptions(
            type =
                when (props.keyboard) {
                    "number" -> KeyboardType.Decimal
                    "email" -> KeyboardType.Email
                    "phone" -> KeyboardType.Phone
                    else -> KeyboardType.Text
                }
        )
    val labelled = Modifier.fillMaxWidth().semantics { label { context.text(props.label) } }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            context.text(props.label),
            style = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium),
            color = Lens.colors.foreground,
        )
        if (props.multiline) {
            TextArea(field, labelled, placeholder = props.placeholder, error = error, keyboardOptions = keyboard)
        } else {
            Input(field, labelled, placeholder = props.placeholder, error = error, keyboardOptions = keyboard)
        }
    }
}

@Ui
private fun LensToggle(@Once context: GenUiRenderContext, @Once props: GenUiStandard.ToggleProps) {
    val checked by { context.store.read(props.bind).isTruthy }
    val onChange: (Boolean) -> Unit = { context.write(props.bind, GenUiValue.Bool(it)) }
    if (props.kind == "checkbox") {
        Row(Modifier.fillMaxWidth()) { Checkbox(checked, onChange, label = context.text(props.label)) }
    } else {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(context.text(props.label), style = Lens.typography.body, color = Lens.colors.foreground)
                props.subtitle?.let {
                    Text(context.text(it), style = Lens.typography.footnote, color = Lens.colors.secondaryLabel)
                }
            }
            Switch(checked, onChange, Modifier.semantics { contentDescription = untrack { context.text(props.label) } })
        }
    }
}

@Ui
private fun LensChoices(@Once context: GenUiRenderContext, @Once props: GenUiStandard.ChoiceGroupProps) {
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
        props.label?.let {
            Text(
                context.text(it),
                style = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium),
                color = Lens.colors.foreground,
            )
        }
        when {
            props.style == "segmented" && !props.multiple -> {
                // A segmented control always shows a choice: the first, until the person picks.
                // A seed, so it never counts as their answer or overwrites one.
                val first = props.options.firstOrNull()
                if (first != null && store.peek(props.bind) == GenUiValue.Null) {
                    store.seed(props.bind, GenUiValue.Str(first.value))
                }
                val selected by { props.options.indexOfFirst { isChosen(it.value) } }
                SegmentedControl(
                    props.options.map { untrack { context.text(it.label) } },
                    selected,
                    { index -> choose(props.options[index].value) },
                    Modifier.fillMaxWidth(),
                )
            }
            props.style == "radio" && !props.multiple ->
                RadioGroup(Modifier.fillMaxWidth()) {
                    For(props.options) { option ->
                        val chosen by { isChosen(option.value) }
                        RadioItem(chosen, { choose(option.value) }, label = untrack { context.text(option.label) })
                    }
                }
            props.style == "radio" ->
                For(props.options) { option ->
                    val chosen by { isChosen(option.value) }
                    Checkbox(chosen, { choose(option.value) }, label = untrack { context.text(option.label) })
                }
            else ->
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    For(props.options) { option ->
                        val chosen by { isChosen(option.value) }
                        // Chosen and unchosen chips are different button styles, so a change swaps them.
                        For(listOf(chosen), key = { it }) { on ->
                            Button(
                                { choose(option.value) },
                                Modifier.semantics { selected = on },
                                variant = if (on) ButtonVariant.Default else ButtonVariant.Outline,
                                size = ButtonSize.Sm,
                            ) {
                                Text(context.text(option.label))
                            }
                        }
                    }
                }
        }
    }
}

@Ui
private fun LensSlider(@Once context: GenUiRenderContext, @Once props: GenUiStandard.SliderProps) {
    val store = context.store
    val min = props.min.toFloat()
    val max = props.max.toFloat().coerceAtLeast(min)
    // A step that divides the range into at most 1000 stops snaps; anything finer is continuous.
    val stops = props.step?.takeIf { it > 0 }?.let { ((props.max - props.min) / it).roundToInt() }
    val steps = if (stops != null && stops in 1..1000) stops - 1 else 0
    val current by { ((store.read(props.bind) as? GenUiValue.Num)?.value?.toFloat() ?: min).coerceIn(min, max) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                context.text(props.label),
                style = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium),
                color = Lens.colors.foreground,
            )
            Text(
                GenUiValue.Num(current.toDouble()).displayText() + (props.unit?.let { " $it" } ?: ""),
                style = Lens.typography.subheadline,
                color = Lens.colors.secondaryLabel,
            )
        }
        Slider(
            current,
            { value ->
                val step = props.step?.takeIf { it > 0 }
                val snapped =
                    if (step == null) value.toDouble()
                    else (props.min + ((value - props.min) / step).roundToInt() * step).coerceIn(props.min, props.max)
                context.write(props.bind, GenUiValue.Num(snapped))
            },
            Modifier.fillMaxWidth().semantics { contentDescription { context.text(props.label) } },
            valueRange = min..max,
            steps = steps,
        )
    }
}

@Ui
private fun LensTabs(
    @Once context: GenUiRenderContext,
    @Once props: GenUiStandard.TabsProps,
    @Once child: @Ui (id: String) -> Unit,
) {
    val store = context.store
    val first = props.tabs.firstOrNull()?.id.orEmpty()
    val selected by {
        (store.read(props.bind) as? GenUiValue.Str)?.value?.takeIf { id -> props.tabs.any { it.id == id } } ?: first
    }
    val group = SelectionGroupState.single(untrack { selected }, allowEmpty = false)
    // A set_state action can change the tab too; the rail follows it.
    renderEffect({ selected }) { id, _ -> if (group.selectedItem.peek() != id) group.select(id) }
    Tabs(group, Modifier.fillMaxWidth(), onValueChange = { context.write(props.bind, GenUiValue.Str(it)) }) {
        TabList(Modifier.fillMaxWidth()) {
            For(props.tabs) { tab -> TabTrigger(tab.id) { Text(context.text(tab.label)) } }
        }
        // Mount on first selection. Keep the previous body dormant for a return trip, with
        // no layout, input or semantics while hidden. A selected child may still be streaming in.
        val index by { props.tabs.indexOfFirst { it.id == selected } }
        val shown by { context.childIds.getOrNull(index) }
        val bodies = TabSet<String, String>(maxAlive = 2)
        renderEffect({ shown }) { id, _ ->
            if (id == null) bodies.closeAll() else bodies.open(id, id)
        }
        TabSetHost(bodies, Modifier.fillMaxWidth().padding(top = 10.dp).wrapContentHeight(unbounded = true)) {
            id, _ -> child(id)
        }
    }
}

@Ui
private fun LensButton(@Once context: GenUiRenderContext, @Once props: GenUiStandard.ButtonProps) {
    val condition = props.disabledWhen
    val enabled by { context.hasEvent("click") && (condition == null || !context.store.evaluate(condition)) }
    val icon = props.icon?.let(::lensSymbol)
    Button(
        { context.fire("click") },
        variant =
            when (props.variant) {
                "secondary" -> ButtonVariant.Secondary
                "outline" -> ButtonVariant.Outline
                "ghost" -> ButtonVariant.Ghost
                "destructive" -> ButtonVariant.Destructive
                else -> ButtonVariant.Default
            },
        enabled = enabled,
    ) {
        if (icon != null) Icon(icon, size = 18.dp)
        Text(context.text(props.label), maxLines = 1)
    }
}
