package crow.genui

import crow.schema.JsonValue
import crow.schema.ParseResult
import crow.schema.Schema
import crow.schema.Schemas
import crow.schema.StringSchema

/**
 * A component's contract with the model, apart from how it looks: its [type] name, the
 * [description] the model reads, the [props] schema, whether it holds children, and the [events] it
 * fires. Design systems render the same types, so one spec looks native in any of them.
 */
public class GenUiComponentType<P>(
    public val type: String,
    public val description: String,
    public val props: Schema<P>,
    public val acceptsChildren: Boolean = false,
    public val events: Set<String> = emptySet(),
)

/** Adds [component] to the catalog under its own type, description and props. */
public fun <P> GenUiCatalogBuilder.component(component: GenUiComponentType<P>) {
    component(
        component.type,
        component.description,
        component.props,
        component.acceptsChildren,
        component.events,
    )
}

/**
 * The 18 components of spec version 1: layout, display, inputs, disclosure and one action.
 *
 * Their props use semantic tokens only (`gap`, `tone`, `variant`), never colors, sizes or
 * modifiers, so every catalog can draw them in its own style with correct contrast in light and
 * dark. There is deliberately no image (a remote image can carry data out of the phone) and no
 * password input (secrets belong in the app's vault, never in a model-made form).
 *
 * Text props accept `{{/path}}` to show a state value; inputs name their state path in `bind`.
 */
public object GenUiStandard {
    /** The longest label, title or short text prop, in characters. */
    public const val MAX_LABEL: Int = 120

    /** The longest body text prop, in characters. */
    public const val MAX_TEXT: Int = 2_000

    /** The icons a [Button] may show. Catalogs map each name to their own icon set. */
    public val ICONS: List<String> =
        listOf(
            "check",
            "close",
            "add",
            "remove",
            "edit",
            "delete",
            "search",
            "share",
            "send",
            "calendar",
            "clock",
            "alarm",
            "location",
            "phone",
            "mail",
            "link",
            "star",
            "info",
            "warning",
            "arrow_forward",
        )

    private fun label(): StringSchema = Schemas.string().nonBlank().max(MAX_LABEL)

    private fun text(): StringSchema = Schemas.string().max(MAX_TEXT)

    private fun optionalLabel(): Schema<String?> = Schemas.string().max(MAX_LABEL).nullable()

    private fun statePath(): Schema<String> =
        Schemas.string().refine("invalid_path", "Must be a state path like \"/budget\"") {
            GenUiPaths.isValid(it)
        }

    private fun condition(): Schema<JsonValue?> =
        Schemas.json()
            .refine("invalid_expr", "Must be true, false or a condition") {
                GenUiExpr.fromJson(it).isSuccess
            }
            .nullable()

    private fun oneOf(vararg values: String): StringSchema = Schemas.string().oneOf(*values)

    private fun <T> listOfSize(element: Schema<T>, max: Int, min: Int = 1): Schema<List<T>> =
        Schemas.list(element).min(min).max(max)

    // construct {} hands back what each field's own schema decoded, so these casts always hold.
    private inline fun <reified T> Map<String, Any?>.v(name: String): T = this[name] as T

    private inline fun <reified T> Map<String, Any?>.list(name: String): List<T> =
        (this[name] as List<*>).map { it as T }

    /** Props of [Column]. */
    public data class ColumnProps(val gap: String = "sm", val align: String = "stretch")

    /** Stacks children vertically. */
    public val Column: GenUiComponentType<ColumnProps> =
        GenUiComponentType(
            "Column",
            "Vertical stack",
            Schemas.objectOf {
                field("gap", ColumnProps::gap, oneOf("xs", "sm", "md", "lg").default("sm"))
                field(
                    "align",
                    ColumnProps::align,
                    oneOf("start", "center", "end", "stretch").default("stretch"),
                )
                construct { ColumnProps(it.v("gap"), it.v("align")) }
            },
            acceptsChildren = true,
        )

    /** Props of [Row]. */
    public data class RowProps(
        val gap: String = "sm",
        val align: String = "center",
        val justify: String = "start",
    )

    /** Places children side by side. */
    public val Row: GenUiComponentType<RowProps> =
        GenUiComponentType(
            "Row",
            "Horizontal row",
            Schemas.objectOf {
                field("gap", RowProps::gap, oneOf("xs", "sm", "md", "lg").default("sm"))
                field("align", RowProps::align, oneOf("start", "center", "end").default("center"))
                field(
                    "justify",
                    RowProps::justify,
                    oneOf("start", "between", "end").default("start"),
                )
                construct { RowProps(it.v("gap"), it.v("align"), it.v("justify")) }
            },
            acceptsChildren = true,
        )

    /** Props of [Flow]. */
    public data class FlowProps(val gap: String = "xs")

    /** Wraps children onto new lines, for chips and badges. */
    public val Flow: GenUiComponentType<FlowProps> =
        GenUiComponentType(
            "Flow",
            "Wrapping row for badges or chips",
            Schemas.objectOf {
                field("gap", FlowProps::gap, oneOf("xs", "sm", "md").default("xs"))
                construct { FlowProps(it.v("gap")) }
            },
            acceptsChildren = true,
        )

    /** Props of [Card]. */
    public data class CardProps(
        val title: String? = null,
        val subtitle: String? = null,
        val padding: String = "md",
    )

    /** A surface with an optional heading; the usual root. */
    public val Card: GenUiComponentType<CardProps> =
        GenUiComponentType(
            "Card",
            "Surface with optional heading; the usual root",
            Schemas.objectOf {
                field("title", CardProps::title, optionalLabel(), required = false)
                field("subtitle", CardProps::subtitle, optionalLabel(), required = false)
                field("padding", CardProps::padding, oneOf("sm", "md").default("md"))
                construct { CardProps(it.v("title"), it.v("subtitle"), it.v("padding")) }
            },
            acceptsChildren = true,
        )

    /** Divider has no props. */
    public data object NoProps

    /** A thin separating line. */
    public val Divider: GenUiComponentType<NoProps> =
        GenUiComponentType(
            "Divider",
            "Thin separator line",
            Schemas.objectOf { construct { NoProps } },
        )

    /** Props of [Text]. */
    public data class TextProps(
        val text: String,
        val variant: String = "body",
        val tone: String = "default",
        val maxLines: Int? = null,
    )

    /** A paragraph or heading. */
    public val Text: GenUiComponentType<TextProps> =
        GenUiComponentType(
            "Text",
            "Paragraph or heading",
            Schemas.objectOf {
                field("text", TextProps::text, text())
                field(
                    "variant",
                    TextProps::variant,
                    oneOf("title", "subtitle", "body", "caption", "mono").default("body"),
                )
                field(
                    "tone",
                    TextProps::tone,
                    oneOf("default", "muted", "accent", "positive", "warning", "danger")
                        .default("default"),
                )
                field(
                    "maxLines",
                    TextProps::maxLines,
                    Schemas.int().inRange(1..20).nullable(),
                    required = false,
                )
                construct {
                    TextProps(it.v("text"), it.v("variant"), it.v("tone"), it.v("maxLines"))
                }
            },
        )

    /** Props of [Badge]. */
    public data class BadgeProps(val label: String, val variant: String = "secondary")

    /** A short status label. */
    public val Badge: GenUiComponentType<BadgeProps> =
        GenUiComponentType(
            "Badge",
            "Short status label",
            Schemas.objectOf {
                field("label", BadgeProps::label, label())
                field(
                    "variant",
                    BadgeProps::variant,
                    oneOf("default", "secondary", "outline", "destructive").default("secondary"),
                )
                construct { BadgeProps(it.v("label"), it.v("variant")) }
            },
        )

    /** Props of [Metric]. */
    public data class MetricProps(
        val label: String,
        val value: String,
        val delta: String? = null,
        val trend: String? = null,
    )

    /** A key number with its label and change. */
    public val Metric: GenUiComponentType<MetricProps> =
        GenUiComponentType(
            "Metric",
            "Key number with label and change",
            Schemas.objectOf {
                field("label", MetricProps::label, label())
                field("value", MetricProps::value, Schemas.string().nonBlank().max(MAX_LABEL))
                field("delta", MetricProps::delta, optionalLabel(), required = false)
                field(
                    "trend",
                    MetricProps::trend,
                    oneOf("up", "down", "flat").nullable(),
                    required = false,
                )
                construct {
                    MetricProps(it.v("label"), it.v("value"), it.v("delta"), it.v("trend"))
                }
            },
        )

    /** One row of a [KeyValueList]. */
    public data class KeyValueItem(
        val label: String,
        val value: String,
        val caption: String? = null,
    )

    /** Props of [KeyValueList]. */
    public data class KeyValueListProps(val items: List<KeyValueItem>)

    /** Label and value rows, such as a receipt or a summary. */
    public val KeyValueList: GenUiComponentType<KeyValueListProps> =
        GenUiComponentType(
            "KeyValueList",
            "Label/value rows",
            Schemas.objectOf {
                field(
                    "items",
                    KeyValueListProps::items,
                    listOfSize(
                        Schemas.objectOf {
                            field("label", KeyValueItem::label, label())
                            field("value", KeyValueItem::value, Schemas.string().max(MAX_LABEL))
                            field(
                                "caption",
                                KeyValueItem::caption,
                                optionalLabel(),
                                required = false,
                            )
                            construct {
                                KeyValueItem(it.v("label"), it.v("value"), it.v("caption"))
                            }
                        },
                        max = 20,
                    ),
                )
                construct { KeyValueListProps(it.list("items")) }
            },
        )

    /** One step of a [StepList]. */
    public data class Step(
        val title: String,
        val subtitle: String? = null,
        val status: String = "pending",
    )

    /** Props of [StepList]. */
    public data class StepListProps(val steps: List<Step>)

    /** Ordered steps with their progress. */
    public val StepList: GenUiComponentType<StepListProps> =
        GenUiComponentType(
            "StepList",
            "Ordered steps with status",
            Schemas.objectOf {
                field(
                    "steps",
                    StepListProps::steps,
                    listOfSize(
                        Schemas.objectOf {
                            field("title", Step::title, label())
                            field("subtitle", Step::subtitle, optionalLabel(), required = false)
                            field(
                                "status",
                                Step::status,
                                oneOf("done", "current", "pending", "error").default("pending"),
                            )
                            construct { Step(it.v("title"), it.v("subtitle"), it.v("status")) }
                        },
                        max = 15,
                    ),
                )
                construct { StepListProps(it.list("steps")) }
            },
        )

    /** One point of a [Chart]. */
    public data class ChartPoint(val label: String, val value: Double, val tone: String? = null)

    /** Props of [Chart]. */
    public data class ChartProps(
        val kind: String,
        val series: List<ChartPoint>,
        val title: String? = null,
        val unit: String? = null,
        val showValues: Boolean = true,
    )

    /** A small bar, line or donut chart, with a spoken summary for TalkBack. */
    public val Chart: GenUiComponentType<ChartProps> =
        GenUiComponentType(
            "Chart",
            "Small chart comparing values",
            Schemas.objectOf {
                field("kind", ChartProps::kind, oneOf("bar", "horizontal_bar", "line", "donut"))
                field(
                    "series",
                    ChartProps::series,
                    listOfSize(
                        Schemas.objectOf {
                            field("label", ChartPoint::label, label())
                            field("value", ChartPoint::value, Schemas.double())
                            field(
                                "tone",
                                ChartPoint::tone,
                                oneOf("default", "accent", "positive", "warning", "danger")
                                    .nullable(),
                                required = false,
                            )
                            construct { ChartPoint(it.v("label"), it.v("value"), it.v("tone")) }
                        },
                        max = 24,
                    ),
                )
                field("title", ChartProps::title, optionalLabel(), required = false)
                field(
                    "unit",
                    ChartProps::unit,
                    Schemas.string().max(16).nullable(),
                    required = false,
                )
                field("showValues", ChartProps::showValues, Schemas.boolean().default(true))
                construct {
                    ChartProps(
                        it.v("kind"),
                        it.list("series"),
                        it.v("title"),
                        it.v("unit"),
                        it.v("showValues"),
                    )
                }
            },
        )

    /** Props of [TextInput]. */
    public data class TextInputProps(
        val bind: String,
        val label: String,
        val placeholder: String? = null,
        val multiline: Boolean = false,
        val keyboard: String = "text",
        val required: Boolean = false,
        val maxLength: Int = 200,
    )

    /** A text field writing to its state path. Never a password field. */
    public val TextInput: GenUiComponentType<TextInputProps> =
        GenUiComponentType(
            "TextInput",
            "Text field",
            Schemas.objectOf {
                field("bind", TextInputProps::bind, statePath())
                field("label", TextInputProps::label, label())
                field("placeholder", TextInputProps::placeholder, optionalLabel(), required = false)
                field("multiline", TextInputProps::multiline, Schemas.boolean().default(false))
                field(
                    "keyboard",
                    TextInputProps::keyboard,
                    oneOf("text", "number", "email", "phone").default("text"),
                )
                field("required", TextInputProps::required, Schemas.boolean().default(false))
                field(
                    "maxLength",
                    TextInputProps::maxLength,
                    Schemas.int().inRange(1..500).default(200),
                )
                construct {
                    TextInputProps(
                        it.v("bind"),
                        it.v("label"),
                        it.v("placeholder"),
                        it.v("multiline"),
                        it.v("keyboard"),
                        it.v("required"),
                        it.v("maxLength"),
                    )
                }
            },
        )

    /** Props of [Toggle]. */
    public data class ToggleProps(
        val bind: String,
        val label: String,
        val subtitle: String? = null,
        val kind: String = "switch",
    )

    /** A switch or checkbox writing true/false to its state path. */
    public val Toggle: GenUiComponentType<ToggleProps> =
        GenUiComponentType(
            "Toggle",
            "On/off switch or checkbox",
            Schemas.objectOf {
                field("bind", ToggleProps::bind, statePath())
                field("label", ToggleProps::label, label())
                field("subtitle", ToggleProps::subtitle, optionalLabel(), required = false)
                field("kind", ToggleProps::kind, oneOf("switch", "checkbox").default("switch"))
                construct {
                    ToggleProps(it.v("bind"), it.v("label"), it.v("subtitle"), it.v("kind"))
                }
            },
        )

    /** One option of a [ChoiceGroup]. */
    public data class Choice(val value: String, val label: String, val subtitle: String? = null)

    /** Props of [ChoiceGroup]. */
    public data class ChoiceGroupProps(
        val bind: String,
        val options: List<Choice>,
        val label: String? = null,
        val multiple: Boolean = false,
        val style: String = "radio",
    )

    /** Pick one option (its value) or several (a list of values) into its state path. */
    public val ChoiceGroup: GenUiComponentType<ChoiceGroupProps> =
        GenUiComponentType(
            "ChoiceGroup",
            "Pick one or several options",
            Schemas.objectOf {
                field("bind", ChoiceGroupProps::bind, statePath())
                field(
                    "options",
                    ChoiceGroupProps::options,
                    listOfSize(
                        Schemas.objectOf {
                            field(
                                "value",
                                Choice::value,
                                Schemas.string().nonBlank().max(MAX_LABEL),
                            )
                            field("label", Choice::label, label())
                            field("subtitle", Choice::subtitle, optionalLabel(), required = false)
                            construct { Choice(it.v("value"), it.v("label"), it.v("subtitle")) }
                        },
                        max = 12,
                    ),
                )
                field("label", ChoiceGroupProps::label, optionalLabel(), required = false)
                field("multiple", ChoiceGroupProps::multiple, Schemas.boolean().default(false))
                field(
                    "style",
                    ChoiceGroupProps::style,
                    oneOf("radio", "chips", "segmented").default("radio"),
                )
                construct {
                    ChoiceGroupProps(
                        it.v("bind"),
                        it.list("options"),
                        it.v("label"),
                        it.v("multiple"),
                        it.v("style"),
                    )
                }
            },
        )

    /** Props of [Slider]. */
    public data class SliderProps(
        val bind: String,
        val label: String,
        val min: Double,
        val max: Double,
        val step: Double? = null,
        val unit: String? = null,
    )

    /** A number between [SliderProps.min] and [SliderProps.max] written to its state path. */
    public val Slider: GenUiComponentType<SliderProps> =
        GenUiComponentType(
            "Slider",
            "Number slider",
            Schemas.objectOf {
                field("bind", SliderProps::bind, statePath())
                field("label", SliderProps::label, label())
                field("min", SliderProps::min, Schemas.double())
                field("max", SliderProps::max, Schemas.double())
                field(
                    "step",
                    SliderProps::step,
                    Schemas.double().positive().nullable(),
                    required = false,
                )
                field(
                    "unit",
                    SliderProps::unit,
                    Schemas.string().max(16).nullable(),
                    required = false,
                )
                refine(
                    field = "max",
                    code = "invalid_range",
                    message = "max must be greater than min",
                ) {
                    it.max > it.min
                }
                construct {
                    SliderProps(
                        it.v("bind"),
                        it.v("label"),
                        it.v("min"),
                        it.v("max"),
                        it.v("step"),
                        it.v("unit"),
                    )
                }
            },
        )

    /** One tab of [Tabs]. */
    public data class Tab(val id: String, val label: String)

    /** Props of [Tabs]. */
    public data class TabsProps(val bind: String, val tabs: List<Tab>)

    /** Tabs; child N is tab N's content, and the selected tab's id is in its state path. */
    public val Tabs: GenUiComponentType<TabsProps> =
        GenUiComponentType(
            "Tabs",
            "Tabs; one child per tab",
            Schemas.objectOf {
                field("bind", TabsProps::bind, statePath())
                field(
                    "tabs",
                    TabsProps::tabs,
                    listOfSize(
                        Schemas.objectOf {
                            field("id", Tab::id, Schemas.string().nonBlank().max(40))
                            field("label", Tab::label, Schemas.string().nonBlank().max(40))
                            construct { Tab(it.v("id"), it.v("label")) }
                        },
                        max = 6,
                        min = 2,
                    ),
                )
                construct { TabsProps(it.v("bind"), it.list("tabs")) }
            },
            acceptsChildren = true,
        )

    /** One section of an [Accordion]. */
    public data class AccordionItem(val id: String, val title: String, val body: String)

    /** Props of [Accordion]. */
    public data class AccordionProps(
        val items: List<AccordionItem>,
        val defaultOpenId: String? = null,
    )

    /** Sections that expand to show their text. */
    public val Accordion: GenUiComponentType<AccordionProps> =
        GenUiComponentType(
            "Accordion",
            "Expandable text sections",
            Schemas.objectOf {
                field(
                    "items",
                    AccordionProps::items,
                    listOfSize(
                        Schemas.objectOf {
                            field("id", AccordionItem::id, Schemas.string().nonBlank().max(40))
                            field("title", AccordionItem::title, label())
                            field("body", AccordionItem::body, text())
                            construct { AccordionItem(it.v("id"), it.v("title"), it.v("body")) }
                        },
                        max = 12,
                    ),
                )
                field(
                    "defaultOpenId",
                    AccordionProps::defaultOpenId,
                    Schemas.string().max(40).nullable(),
                    required = false,
                )
                construct { AccordionProps(it.list("items"), it.v("defaultOpenId")) }
            },
        )

    /** Props of [Button]. */
    public data class ButtonProps(
        val label: String,
        val variant: String = "primary",
        val icon: String? = null,
        val disabled: JsonValue? = null,
    ) {
        /** [disabled] as a condition, or `null` when the button is always enabled. */
        public val disabledWhen: GenUiExpr?
            get() = disabled?.let { (GenUiExpr.fromJson(it) as? ParseResult.Success)?.value }
    }

    /** A button running its `click` action. */
    public val Button: GenUiComponentType<ButtonProps> =
        GenUiComponentType(
            "Button",
            "Runs its click action when tapped",
            Schemas.objectOf {
                field("label", ButtonProps::label, Schemas.string().nonBlank().max(60))
                field(
                    "variant",
                    ButtonProps::variant,
                    oneOf("primary", "secondary", "outline", "ghost", "destructive")
                        .default("primary"),
                )
                field(
                    "icon",
                    ButtonProps::icon,
                    oneOf(*ICONS.toTypedArray()).nullable(),
                    required = false,
                )
                field("disabled", ButtonProps::disabled, condition(), required = false)
                construct {
                    ButtonProps(it.v("label"), it.v("variant"), it.v("icon"), it.v("disabled"))
                }
            },
            events = setOf("click"),
        )

    /** All 18 components, in the order a prompt lists them. */
    public val all: List<GenUiComponentType<*>> =
        listOf(
            Card,
            Column,
            Row,
            Flow,
            Divider,
            Text,
            Badge,
            Metric,
            KeyValueList,
            StepList,
            Chart,
            TextInput,
            Toggle,
            ChoiceGroup,
            Slider,
            Tabs,
            Accordion,
            Button,
        )

    /**
     * A catalog of [all] with no renderers, for checking and describing specs where nothing is
     * drawn (tests, servers, the prompt builder).
     */
    public fun catalog(): GenUiCatalog =
        genUiCatalog(GenUiSpec.SPEC_VERSION) { all.forEach { component(it) } }
}
