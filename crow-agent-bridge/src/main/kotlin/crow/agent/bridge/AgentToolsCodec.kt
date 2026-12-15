package crow.agent.bridge

import crow.schema.JsonParseOptions
import crow.schema.JsonValue
import crow.schema.ParseResult
import crow.schema.Schema
import crow.schema.Schemas
import crow.schema.ValidationIssue
import crow.ui.ChangeOrigin

internal data class SnapshotToolArgs(val from: Int)

internal data class QueryToolArgs(
    val text: String?,
    val within: String?,
    val kind: String?,
    val from: Int,
)

internal data class ActToolArgs(val steps: List<AgentStep>)

/**
 * `crow-schema` argument schemas, strict JSON argument decoding, and RFC 8259 JSON result encoding
 * for [AgentBridge.tools] and [AgentBridge.call] (AGENT-BRIDGE.md §§1–2 & B2 build notes).
 */
internal object AgentToolsCodec {
    private val STRICT_OPTIONS =
        JsonParseOptions(
            maxDepth = JsonParseOptions.DEFAULT_MAX_DEPTH,
            allowUnknownFields = false,
            allowDuplicateKeys = false,
        )

    private val KIND_NAMES: Array<String> = AgentKind.entries.map { it.serialName }.toTypedArray()
    private val KEY_NAMES: Array<String> = AgentKey.entries.map { it.serialName }.toTypedArray()
    private val OP_SYMBOLS: Array<String> = AgentOp.entries.map { it.symbol }.toTypedArray()

    private val KEY_BY_SERIAL: Map<String, AgentKey> =
        AgentKey.entries.associateBy { it.serialName }
    private val OP_BY_SYMBOL: Map<String, AgentOp> =
        AgentOp.entries.associateBy { it.symbol }

    private val TARGET_SCHEMA: Schema<String> =
        Schemas.string()
            .nonBlank("Target must not be blank")
            .describe(
                "Target ref (e.g. 'c12'), kind prefix ('kind:slider'), label/row text, or place path ('Section > Control')."
            )

    private val SCALAR_VALUE_SCHEMA: Schema<JsonValue> =
        Schemas.json()
            .refine(
                code = "invalid_value",
                message = "Expected string, finite number, boolean, or null",
            ) { v ->
                when (v) {
                    JsonValue.Null,
                    is JsonValue.Bool,
                    is JsonValue.Str -> true
                    is JsonValue.Number -> v.asDoubleOrNull() != null
                    is JsonValue.Arr,
                    is JsonValue.Obj -> false
                }
            }
            .describe("Expected scalar value (string, finite number, boolean, or null).")

    private fun noArgStepSchema(
        actionName: String,
        actionValue: AgentAction,
        description: String,
    ): Schema<AgentStep> =
        Schemas.objectOf<AgentStep> {
                field("action", { actionName }, Schemas.literal(actionName))
                field("target", AgentStep::target, TARGET_SCHEMA)
                construct { map ->
                    AgentStep(target = map["target"] as String, action = actionValue)
                }
            }
            .describe(description)

    private val pressStepSchema: Schema<AgentStep> =
        Schemas.objectOf<AgentStep> {
                field("action", { "press" }, Schemas.literal("press"))
                field("target", AgentStep::target, TARGET_SCHEMA)
                field(
                    "item",
                    { (it.action as AgentAction.Press).item },
                    Schemas.string()
                        .nullable()
                        .describe(
                            "Optional child item label inside a row, open dialog, or open menu."
                        ),
                    required = false,
                )
                construct { map ->
                    AgentStep(
                        target = map["target"] as String,
                        action = AgentAction.Press(item = map["item"] as String?),
                    )
                }
            }
            .describe("Click a control, or click a named item inside a row, open dialog, or open menu.")

    private val setCheckedStepSchema: Schema<AgentStep> =
        Schemas.objectOf<AgentStep> {
                field("action", { "setChecked" }, Schemas.literal("setChecked"))
                field("target", AgentStep::target, TARGET_SCHEMA)
                field(
                    "checked",
                    { (it.action as AgentAction.SetChecked).checked },
                    Schemas.boolean().describe("Desired checked state."),
                )
                construct { map ->
                    AgentStep(
                        target = map["target"] as String,
                        action = AgentAction.SetChecked(checked = map["checked"] as Boolean),
                    )
                }
            }
            .describe("Set a switch, checkbox, or radio button to a desired boolean state (idempotent).")

    private val setTextStepSchema: Schema<AgentStep> =
        Schemas.objectOf<AgentStep> {
                field("action", { "setText" }, Schemas.literal("setText"))
                field("target", AgentStep::target, TARGET_SCHEMA)
                field(
                    "text",
                    { (it.action as AgentAction.SetText).text },
                    Schemas.string().describe("Replacement text to enter into the text field."),
                )
                field(
                    "submit",
                    { (it.action as AgentAction.SetText).submit },
                    Schemas.boolean()
                        .default(false)
                        .describe("When true, invoke the field's IME submit action after setting text."),
                    required = false,
                )
                construct { map ->
                    AgentStep(
                        target = map["target"] as String,
                        action =
                            AgentAction.SetText(
                                text = map["text"] as String,
                                submit = (map["submit"] as? Boolean) ?: false,
                            ),
                    )
                }
            }
            .describe("Replace a text field's text and optionally trigger its IME submit action.")

    private val setNumberStepSchema: Schema<AgentStep> =
        Schemas.objectOf<AgentStep> {
                field("action", { "setNumber" }, Schemas.literal("setNumber"))
                field("target", AgentStep::target, TARGET_SCHEMA)
                field(
                    "value",
                    { (it.action as AgentAction.SetNumber).value },
                    Schemas.double().describe("Target numeric value (clamped and snapped by the slider)."),
                )
                construct { map ->
                    AgentStep(
                        target = map["target"] as String,
                        action = AgentAction.SetNumber(value = map["value"] as Double),
                    )
                }
            }
            .describe("Set a slider's numeric value.")

    private val setRangeStepSchema: Schema<AgentStep> =
        Schemas.objectOf<AgentStep> {
                field("action", { "setRange" }, Schemas.literal("setRange"))
                field("target", AgentStep::target, TARGET_SCHEMA)
                field(
                    "start",
                    { (it.action as AgentAction.SetRange).start },
                    Schemas.double().describe("Lower range endpoint (must be <= end)."),
                )
                field(
                    "end",
                    { (it.action as AgentAction.SetRange).end },
                    Schemas.double().describe("Upper range endpoint (must be >= start)."),
                )
                refine(
                    field = "start",
                    code = "invalid_range",
                    message = "start must not exceed end",
                ) { step ->
                    val r = step.action as AgentAction.SetRange
                    r.start <= r.end
                }
                construct { map ->
                    AgentStep(
                        target = map["target"] as String,
                        action =
                            AgentAction.SetRange(
                                start = map["start"] as Double,
                                end = map["end"] as Double,
                            ),
                    )
                }
            }
            .describe("Atomically set both endpoints of a range slider.")

    private val selectStepSchema: Schema<AgentStep> =
        Schemas.objectOf<AgentStep> {
                field("action", { "select" }, Schemas.literal("select"))
                field("target", AgentStep::target, TARGET_SCHEMA)
                field(
                    "item",
                    { (it.action as AgentAction.Select).item },
                    Schemas.string()
                        .nonBlank("select item must not be blank")
                        .describe("Choice label (or zero-based page index for a pager)."),
                )
                construct { map ->
                    AgentStep(
                        target = map["target"] as String,
                        action = AgentAction.Select(item = map["item"] as String),
                    )
                }
            }
            .describe("Select an item inside a tab list, radio group, pager, or open menu.")

    private val scrollToStepSchema: Schema<AgentStep> =
        Schemas.objectOf<AgentStep> {
                field("action", { "scrollTo" }, Schemas.literal("scrollTo"))
                field("target", AgentStep::target, TARGET_SCHEMA)
                field(
                    "item",
                    { (it.action as AgentAction.ScrollTo).item },
                    Schemas.string()
                        .nonBlank("scrollTo item must not be blank")
                        .describe("Item label or text to scroll into view (bounded to 50 viewports)."),
                )
                construct { map ->
                    AgentStep(
                        target = map["target"] as String,
                        action = AgentAction.ScrollTo(item = map["item"] as String),
                    )
                }
            }
            .describe("Scroll a list, grid, or scroll container until an item matching text is composed.")

    private val performStepSchema: Schema<AgentStep> =
        Schemas.objectOf<AgentStep> {
                field("action", { "perform" }, Schemas.literal("perform"))
                field("target", AgentStep::target, TARGET_SCHEMA)
                field(
                    "name",
                    { (it.action as AgentAction.Perform).name },
                    Schemas.string()
                        .nonBlank("perform action name must not be blank")
                        .describe("Exact custom semantics action label."),
                )
                construct { map ->
                    AgentStep(
                        target = map["target"] as String,
                        action = AgentAction.Perform(name = map["name"] as String),
                    )
                }
            }
            .describe("Invoke a custom semantics action by its label.")

    private val backStepSchema: Schema<AgentStep> =
        Schemas.objectOf<AgentStep> {
                field("action", { "back" }, Schemas.literal("back"))
                field(
                    "target",
                    AgentStep::target,
                    Schemas.string().default("").describe("Ignored for back; may be omitted."),
                    required = false,
                )
                construct { map ->
                    AgentStep(
                        target = (map["target"] as? String) ?: "",
                        action = AgentAction.Back,
                    )
                }
            }
            .describe("Dispatch a committed back navigation on the active window.")

    private val expectStepSchema: Schema<AgentStep> =
        Schemas.objectOf<AgentStep> {
                field("action", { "expect" }, Schemas.literal("expect"))
                field("target", AgentStep::target, TARGET_SCHEMA)
                field(
                    "key",
                    { (it.action as AgentAction.Expect).key.serialName },
                    Schemas.string()
                        .oneOf(*KEY_NAMES)
                        .describe("State key to verify on the target component."),
                )
                field(
                    "value",
                    { agentValueToJson((it.action as AgentAction.Expect).value) },
                    SCALAR_VALUE_SCHEMA,
                )
                construct { map ->
                    val keyName = map["key"] as String
                    val key = requireNotNull(KEY_BY_SERIAL[keyName]) { "Unknown key '$keyName'" }
                    val rawValue = map["value"] as JsonValue
                    AgentStep(
                        target = map["target"] as String,
                        action = AgentAction.Expect(key = key, value = jsonToAgentValue(rawValue)),
                    )
                }
            }
            .describe("Assert that a non-secret component state key equals an expected scalar value.")

    private val waitUntilStepSchema: Schema<AgentStep> =
        Schemas.objectOf<AgentStep> {
                field("action", { "waitUntil" }, Schemas.literal("waitUntil"))
                field("target", AgentStep::target, TARGET_SCHEMA)
                field(
                    "key",
                    { (it.action as AgentAction.WaitUntil).key.serialName },
                    Schemas.string()
                        .oneOf(*KEY_NAMES)
                        .describe("State key to watch on the target component."),
                )
                field(
                    "op",
                    { (it.action as AgentAction.WaitUntil).op.symbol },
                    Schemas.string()
                        .oneOf(*OP_SYMBOLS)
                        .describe(
                            "Comparison operator ('==', '!=', '<', '<=', '>', '>=', or 'contains')."
                        ),
                )
                field(
                    "value",
                    { agentValueToJson((it.action as AgentAction.WaitUntil).value) },
                    SCALAR_VALUE_SCHEMA,
                )
                refine(
                    field = "value",
                    code = "invalid_wait_value",
                    message =
                        "Numeric operators ('<', '<=', '>', '>=') require a finite number; 'contains' requires a string",
                ) { step ->
                    val w = step.action as AgentAction.WaitUntil
                    isValidWaitValue(w.op, w.value)
                }
                construct { map ->
                    val keyName = map["key"] as String
                    val key = requireNotNull(KEY_BY_SERIAL[keyName]) { "Unknown key '$keyName'" }
                    val opSymbol = map["op"] as String
                    val op = requireNotNull(OP_BY_SYMBOL[opSymbol]) { "Unknown operator '$opSymbol'" }
                    val rawValue = map["value"] as JsonValue
                    AgentStep(
                        target = map["target"] as String,
                        action =
                            AgentAction.WaitUntil(
                                key = key,
                                op = op,
                                value = jsonToAgentValue(rawValue),
                            ),
                    )
                }
            }
            .describe(
                "Leading trigger that waits until a non-secret component state key satisfies a condition before subsequent steps run."
            )

    private val waitForStepSchema: Schema<AgentStep> =
        Schemas.objectOf<AgentStep> {
                field("action", { "waitFor" }, Schemas.literal("waitFor"))
                field(
                    "target",
                    AgentStep::target,
                    Schemas.string().default(""),
                    required = false,
                )
                field(
                    "text",
                    { (it.action as AgentAction.WaitFor).text },
                    Schemas.string()
                        .nullable()
                        .describe("Optional text to wait for (Unicode-folded against SemanticWindow.root())."),
                    required = false,
                )
                field(
                    "kind",
                    { (it.action as AgentAction.WaitFor).kind?.serialName },
                    Schemas.string()
                        .oneOf(*KIND_NAMES)
                        .nullable()
                        .describe("Optional component kind to wait for."),
                    required = false,
                )
                field(
                    "absent",
                    { (it.action as AgentAction.WaitFor).absent },
                    Schemas.boolean()
                        .default(false)
                        .describe("When true, waits until no non-inert matching node is present."),
                    required = false,
                )
                refine(
                    field = "text",
                    code = "missing_wait_for_predicate",
                    message = "waitFor requires at least one of 'text' or 'kind'",
                ) { step ->
                    val w = step.action as AgentAction.WaitFor
                    w.kind != null || !w.text.isNullOrBlank()
                }
                construct { map ->
                    val text = (map["text"] as? String)?.takeIf { it.isNotBlank() }
                    val kind = (map["kind"] as? String)?.let { AgentKind.fromSerialName(it) }
                    val absent = (map["absent"] as? Boolean) ?: false
                    AgentStep(
                        target = (map["target"] as? String).orEmpty(),
                        action = AgentAction.WaitFor(text = text, kind = kind, absent = absent),
                    )
                }
            }
            .describe(
                "Leading trigger that waits until text or a component kind appears (or disappears when absent=true), skipping secret and hidden subtrees."
            )

    private val stepSchema: Schema<AgentStep> =
        Schemas.discriminatedUnion(
            discriminatorName = "action",
            discriminatorOf = { actionNameOf(it.action) },
            branches =
                linkedMapOf(
                    "press" to pressStepSchema,
                    "longPress" to
                        noArgStepSchema(
                            "longPress",
                            AgentAction.LongPress,
                            "Invoke a control's long-click handler.",
                        ),
                    "doublePress" to
                        noArgStepSchema(
                            "doublePress",
                            AgentAction.DoublePress,
                            "Invoke a control's double-click handler.",
                        ),
                    "setChecked" to setCheckedStepSchema,
                    "setText" to setTextStepSchema,
                    "setNumber" to setNumberStepSchema,
                    "setRange" to setRangeStepSchema,
                    "select" to selectStepSchema,
                    "expand" to
                        noArgStepSchema(
                            "expand",
                            AgentAction.Expand,
                            "Expand a disclosure or bottom sheet.",
                        ),
                    "collapse" to
                        noArgStepSchema(
                            "collapse",
                            AgentAction.Collapse,
                            "Collapse a disclosure or bottom sheet.",
                        ),
                    "dismiss" to
                        noArgStepSchema(
                            "dismiss",
                            AgentAction.Dismiss,
                            "Dismiss a dialog, sheet, or open menu.",
                        ),
                    "scrollTo" to scrollToStepSchema,
                    "perform" to performStepSchema,
                    "back" to backStepSchema,
                    "expect" to expectStepSchema,
                    "waitUntil" to waitUntilStepSchema,
                    "waitFor" to waitForStepSchema,
                ),
        )

    val snapshotArgsSchema: Schema<SnapshotToolArgs> =
        Schemas.objectOf {
                field(
                    "from",
                    SnapshotToolArgs::from,
                    Schemas.int()
                        .nonNegative("from must be >= 0")
                        .default(0)
                        .describe("Zero-based component pagination offset (default 0)."),
                    required = false,
                )
                construct { map -> SnapshotToolArgs(from = (map["from"] as? Int) ?: 0) }
            }
            .describe("Capture a paginated semantic snapshot of the active window.")

    val queryArgsSchema: Schema<QueryToolArgs> =
        Schemas.objectOf {
                field(
                    "text",
                    QueryToolArgs::text,
                    Schemas.string()
                        .nullable()
                        .describe(
                            "Optional Unicode-aware text filter matched against redacted labels, rows, sections, and items."
                        ),
                    required = false,
                )
                field(
                    "within",
                    QueryToolArgs::within,
                    Schemas.string()
                        .nullable()
                        .describe(
                            "Optional container ref, kind, section heading, or row to narrow the search."
                        ),
                    required = false,
                )
                field(
                    "kind",
                    QueryToolArgs::kind,
                    Schemas.string()
                        .oneOf(*KIND_NAMES)
                        .nullable()
                        .describe("Optional component kind filter."),
                    required = false,
                )
                field(
                    "from",
                    QueryToolArgs::from,
                    Schemas.int()
                        .nonNegative("from must be >= 0")
                        .default(0)
                        .describe("Zero-based component pagination offset (default 0)."),
                    required = false,
                )
                construct { map ->
                    QueryToolArgs(
                        text = map["text"] as String?,
                        within = map["within"] as String?,
                        kind = map["kind"] as String?,
                        from = (map["from"] as? Int) ?: 0,
                    )
                }
            }
            .describe("Filter the window's semantic components by text, container, or kind.")

    val actArgsSchema: Schema<ActToolArgs> =
        Schemas.objectOf {
                field(
                    "steps",
                    ActToolArgs::steps,
                    Schemas.list(stepSchema)
                        .nonEmpty()
                        .describe("Ordered list of semantic UI steps to run sequentially."),
                )
                construct { map ->
                    @Suppress("UNCHECKED_CAST") // Validated by Schemas.list(stepSchema) above.
                    ActToolArgs(steps = map["steps"] as List<AgentStep>)
                }
            }
            .describe("Execute semantic UI actions sequentially, settling between steps.")

    val snapshotJsonSchema: String = snapshotArgsSchema.toJsonSchema()
    val queryJsonSchema: String = queryArgsSchema.toJsonSchema()
    val actJsonSchema: String = actArgsSchema.toJsonSchema()

    fun parseSnapshotArgs(json: String): ParseResult<SnapshotToolArgs> =
        snapshotArgsSchema.safeParseJson(json, STRICT_OPTIONS)

    fun parseQueryArgs(json: String): ParseResult<QueryToolArgs> =
        queryArgsSchema.safeParseJson(json, STRICT_OPTIONS)

    fun parseActArgs(json: String): ParseResult<ActToolArgs> {
        val parsed = actArgsSchema.safeParseJson(json, STRICT_OPTIONS)
        if (parsed !is ParseResult.Success) return parsed
        val steps = parsed.value.steps
        var seenNonWait = false
        val positionIssues = ArrayList<ValidationIssue>()
        for (i in steps.indices) {
            val action = steps[i].action
            if (action is AgentAction.WaitUntil || action is AgentAction.WaitFor) {
                if (seenNonWait) {
                    val label = if (action is AgentAction.WaitFor) "waitFor" else "waitUntil"
                    positionIssues +=
                        ValidationIssue(
                            path = listOf("steps", "[$i]", "action"),
                            code = "invalid_wait_position",
                            message = "$label steps may only come first in an act",
                        )
                }
            } else {
                seenNonWait = true
            }
        }
        return if (positionIssues.isEmpty()) parsed else ParseResult.Failure(positionIssues)
    }

    internal fun isValidWaitValue(op: AgentOp, value: AgentValue): Boolean =
        when (op) {
            AgentOp.Eq, AgentOp.Ne ->
                value !is AgentValue.Number || value.value.isFinite()
            AgentOp.Lt, AgentOp.Le, AgentOp.Gt, AgentOp.Ge ->
                value is AgentValue.Number && value.value.isFinite()
            AgentOp.Contains ->
                value is AgentValue.Text
        }

    fun encodeSnapshot(snapshot: AgentSnapshot): String {
        val fields = LinkedHashMap<String, JsonValue>(6)
        fields["ok"] = JsonValue.Bool(true)
        fields["source"] = JsonValue.Str(snapshot.source)
        fields["components"] = JsonValue.Arr(snapshot.components.map(::encodeComponent))
        snapshot.more?.let { fields["more"] = JsonValue.Number.of(it) }
        fields["total"] = JsonValue.Number.of(snapshot.total)
        return JsonValue.Obj(fields).toJsonString()
    }

    fun encodeActResult(result: AgentActResult): String {
        val fields = LinkedHashMap<String, JsonValue>(5)
        fields["ok"] = JsonValue.Bool(result.ok)
        fields["source"] = JsonValue.Str(result.source)
        fields["results"] = JsonValue.Arr(result.results.map(::encodeStepResult))
        fields["changes"] = JsonValue.Arr(result.changes.map(::encodeChange))
        fields["error"] =
            result.error?.let { err ->
                JsonValue.Obj(
                    linkedMapOf(
                        "step" to JsonValue.Number.of(err.step),
                        "message" to JsonValue.Str(err.message),
                        "notRun" to JsonValue.Number.of(err.notRun),
                    )
                )
            } ?: JsonValue.Null
        return JsonValue.Obj(fields).toJsonString()
    }

    fun encodeValidationFailure(failure: ParseResult.Failure): String {
        val summary = failure.formatErrors() ?: "Invalid tool arguments"
        val issues =
            JsonValue.Arr(
                failure.issues.map { issue ->
                    JsonValue.Obj(
                        linkedMapOf(
                            "path" to JsonValue.Str(issue.jsonPath),
                            "code" to JsonValue.Str(issue.code),
                            "message" to JsonValue.Str(issue.message),
                        )
                    )
                }
            )
        return JsonValue.Obj(
                linkedMapOf(
                    "ok" to JsonValue.Bool(false),
                    "error" to
                        JsonValue.Obj(
                            linkedMapOf(
                                "message" to JsonValue.Str(summary),
                                "issues" to issues,
                            )
                        ),
                )
            )
            .toJsonString()
    }

    fun encodeToolError(message: String): String =
        JsonValue.Obj(
                linkedMapOf(
                    "ok" to JsonValue.Bool(false),
                    "error" to JsonValue.Obj(linkedMapOf("message" to JsonValue.Str(message))),
                )
            )
            .toJsonString()

    private fun encodeComponent(c: AgentComponent): JsonValue.Obj {
        val fields = LinkedHashMap<String, JsonValue>(16)
        fields["ref"] = JsonValue.Str(c.ref)
        fields["kind"] = JsonValue.Str(c.kind.serialName)
        c.label?.let { fields["label"] = JsonValue.Str(it) }
        c.row?.let { fields["row"] = JsonValue.Str(it) }
        c.section?.let { fields["section"] = JsonValue.Str(it) }
        c.value?.let { fields["value"] = agentValueToJson(it) }
        c.rangeEnd?.let { fields["rangeEnd"] = finiteDoubleJson(it) }
        c.checked?.let { fields["checked"] = JsonValue.Bool(it) }
        c.selected?.let { fields["selected"] = JsonValue.Bool(it) }
        c.expanded?.let { fields["expanded"] = JsonValue.Bool(it) }
        if (c.hasPopup) fields["hasPopup"] = JsonValue.Bool(true)
        c.error?.let { fields["error"] = JsonValue.Str(it) }
        c.min?.let { fields["min"] = finiteDoubleJson(it) }
        c.max?.let { fields["max"] = finiteDoubleJson(it) }
        c.step?.let { fields["step"] = finiteDoubleJson(it) }
        if (c.disabled) fields["disabled"] = JsonValue.Bool(true)
        if (c.offScreen) fields["offScreen"] = JsonValue.Bool(true)
        c.confirm?.let { fields["confirm"] = JsonValue.Str(it) }
        if (c.secret) fields["secret"] = JsonValue.Bool(true)
        if (c.items.isNotEmpty()) {
            fields["items"] =
                JsonValue.Arr(
                    c.items.map { item ->
                        JsonValue.Obj(
                            linkedMapOf(
                                "value" to JsonValue.Str(item.value),
                                "label" to JsonValue.Str(item.label),
                                "selected" to JsonValue.Bool(item.selected),
                            )
                        )
                    }
                )
        }
        c.count?.let { fields["count"] = JsonValue.Number.of(it) }
        c.visibleRange?.let { range ->
            fields["visibleRange"] =
                JsonValue.Arr(
                    listOf(JsonValue.Number.of(range.first), JsonValue.Number.of(range.last))
                )
        }
        c.nativeViewClass?.let { fields["nativeViewClass"] = JsonValue.Str(it) }
        fields["actions"] = JsonValue.Arr(c.actions.map { JsonValue.Str(it) })
        return JsonValue.Obj(fields)
    }

    private fun encodeStepResult(r: AgentStepResult): JsonValue.Obj {
        val fields = LinkedHashMap<String, JsonValue>(6)
        fields["step"] = JsonValue.Number.of(r.step)
        fields["target"] = JsonValue.Str(r.target)
        fields["ref"] = r.ref?.let { JsonValue.Str(it) } ?: JsonValue.Null
        fields["ok"] = JsonValue.Bool(r.ok)
        if (r.transformed) fields["transformed"] = JsonValue.Bool(true)
        r.message?.let { fields["message"] = JsonValue.Str(it) }
        return JsonValue.Obj(fields)
    }

    private fun encodeChange(c: AgentChange): JsonValue.Obj {
        val fields = LinkedHashMap<String, JsonValue>(8)
        fields["source"] = JsonValue.Str(c.source)
        fields["ref"] = JsonValue.Str(c.ref)
        c.label?.let { fields["label"] = JsonValue.Str(it) }
        fields["kind"] = JsonValue.Str(c.kind.serialName)
        fields["key"] = JsonValue.Str(c.key.serialName)
        fields["before"] = c.before?.let(::agentValueToJson) ?: JsonValue.Null
        fields["after"] = c.after?.let(::agentValueToJson) ?: JsonValue.Null
        fields["origin"] = JsonValue.Str(originSerialName(c.origin))
        return JsonValue.Obj(fields)
    }

    private fun originSerialName(origin: ChangeOrigin): String =
        when (origin) {
            ChangeOrigin.Person -> "person"
            ChangeOrigin.Agent -> "agent"
            ChangeOrigin.App -> "app"
        }

    private fun agentValueToJson(value: AgentValue): JsonValue =
        when (value) {
            is AgentValue.Text -> JsonValue.Str(value.value)
            is AgentValue.Number -> finiteDoubleJson(value.value)
            is AgentValue.Bool -> JsonValue.Bool(value.value)
            AgentValue.Null -> JsonValue.Null
        }

    private fun jsonToAgentValue(value: JsonValue): AgentValue =
        when (value) {
            is JsonValue.Str -> AgentValue.Text(value.value)
            is JsonValue.Number -> AgentValue.Number(value.asDoubleOrNull() ?: 0.0)
            is JsonValue.Bool -> AgentValue.Bool(value.value)
            JsonValue.Null -> AgentValue.Null
            is JsonValue.Arr,
            is JsonValue.Obj -> AgentValue.Null
        }

    private fun finiteDoubleJson(value: Double): JsonValue =
        if (value.isFinite()) JsonValue.Number.of(value) else JsonValue.Null

    private fun actionNameOf(action: AgentAction): String =
        when (action) {
            is AgentAction.Press -> "press"
            is AgentAction.LongPress -> "longPress"
            is AgentAction.DoublePress -> "doublePress"
            is AgentAction.SetChecked -> "setChecked"
            is AgentAction.SetText -> "setText"
            is AgentAction.SetNumber -> "setNumber"
            is AgentAction.SetRange -> "setRange"
            is AgentAction.Select -> "select"
            is AgentAction.Expand -> "expand"
            is AgentAction.Collapse -> "collapse"
            is AgentAction.Dismiss -> "dismiss"
            is AgentAction.ScrollTo -> "scrollTo"
            is AgentAction.Perform -> "perform"
            is AgentAction.Back -> "back"
            is AgentAction.Expect -> "expect"
            is AgentAction.WaitUntil -> "waitUntil"
            is AgentAction.WaitFor -> "waitFor"
        }
}
