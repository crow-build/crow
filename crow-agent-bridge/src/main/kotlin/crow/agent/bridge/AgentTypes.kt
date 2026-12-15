package crow.agent.bridge

import crow.ui.ChangeOrigin

/**
 * Frozen semantic component vocabulary exposed by [AgentBridge] (AGENT-BRIDGE.md §3).
 *
 * Every kind maps directly from a real `crow-ui` role, overlay pane kind, or node type — never
 * from parsed label text. Serialized in camelCase via [serialName].
 */
public enum class AgentKind(
    /** Canonical camelCase identifier used in `kind:<name>` targets and JSON snapshots. */
    public val serialName: String,
) {
    /** Clickable button (`Role.Button`). */
    Button("button"),

    /** Navigation link (`Role.Link`). */
    Link("link"),

    /** Toggle switch (`Role.Switch`). */
    Switch("switch"),

    /** Checkbox (`Role.Checkbox`). */
    Checkbox("checkbox"),

    /** Single radio choice (`Role.RadioButton`). */
    Radio("radio"),

    /** Single-thumb slider (`Role.Slider`). */
    Slider("slider"),

    /** Two-thumb range slider (`Role.RangeSlider`). */
    RangeSlider("rangeSlider"),

    /** Editable text field (`TextFieldNode`). */
    TextField("textField"),

    /** Individual tab item (`Role.Tab`). */
    Tab("tab"),

    /** Container of tabs (`Role.TabList`). */
    TabList("tabList"),

    /** Container of radio buttons (`Role.RadioGroup`). */
    RadioGroup("radioGroup"),

    /** Lazy list or vertical/horizontal scroll container (`LazyListNode`, scroll container). */
    List("list"),

    /** Lazy grid (`LazyGridNode`). */
    Grid("grid"),

    /** Swipeable pager (`Role.Pager`). */
    Pager("pager"),

    /** Dialog overlay pane (`PaneKind.Dialog`). */
    Dialog("dialog"),

    /** Bottom or side sheet overlay pane (`PaneKind.Sheet`). */
    Sheet("sheet"),

    /** Open menu overlay pane (`PaneKind.Menu`). */
    Menu("menu"),

    /** Collapsible disclosure/accordion trigger (`DisclosureBase`). */
    Disclosure("disclosure"),

    /** Non-adjustable progress indicator (`Role.ProgressIndicator`). */
    Progress("progress"),

    /** Embedded opaque Android platform view (`NativeView`). */
    NativeView("nativeView"),

    /** Unroled actionable node (custom clickable/long-clickable/actionable control). */
    Control("control");

    public companion object {
        private val bySerialName: Map<String, AgentKind> =
            entries.associateBy { it.serialName.lowercase() }

        /** Resolves a camelCase or case-insensitive kind name (for `kind:<name>` targets), or `null`. */
        public fun fromSerialName(name: String): AgentKind? = bySerialName[name.trim().lowercase()]
    }
}

/** Component state key inspected by [AgentAction.Expect], [AgentAction.WaitUntil], and [AgentChange]. */
public enum class AgentKey(
    /** Canonical wire name for this key. */
    public val serialName: String,
) {
    /** Text or numeric value of a control. */
    Value("value"),

    /** Checked state of a switch, checkbox, or radio button. */
    Checked("checked"),

    /** Selected state of a tab or selectable item, or selected item label of a group. */
    Selected("selected"),

    /** Expanded state of a disclosure, sheet, or popup trigger. */
    Expanded("expanded"),

    /** Whether a control is disabled. */
    Disabled("disabled"),

    /** Validation error message on a field. */
    Error("error"),
}

/** Comparison operator for [AgentAction.WaitUntil]. */
public enum class AgentOp(
    /** Symbolic operator representation. */
    public val symbol: String,
) {
    /** Equals (`==`). */
    Eq("=="),

    /** Does not equal (`!=`). */
    Ne("!="),

    /** Less than (`<`). */
    Lt("<"),

    /** Less than or equal (`<=`). */
    Le("<="),

    /** Greater than (`>`). */
    Gt(">"),

    /** Greater than or equal (`>=`). */
    Ge(">="),

    /** Substring containment (`contains`). */
    Contains("contains"),
}

/** Closed value type carried in snapshots, steps, changes, and audit records (never `Any?`). */
public sealed interface AgentValue {
    /** String value. */
    public data class Text(val value: String) : AgentValue

    /** Numeric value. */
    public data class Number(val value: Double) : AgentValue

    /** Boolean value. */
    public data class Bool(val value: Boolean) : AgentValue

    /** Explicit absence of a value. */
    public data object Null : AgentValue
}

/** One selectable choice inside a tab list, radio group, pager, or open menu. */
public data class AgentItem(
    /** Stable item identifier (label or zero-based page index for pagers). */
    val value: String,
    /** Human-readable label (redacted when secret). */
    val label: String,
    /** Whether this item is currently selected. */
    val selected: Boolean,
)

/**
 * Redacted semantic summary of one component on screen (AGENT-BRIDGE.md §3).
 *
 * Screen text inside [label], [row], [section], [value], [error], and [items] is untrusted data
 * from the active window; secret subtrees are replaced with `"[redacted]"`.
 */
public data class AgentComponent(
    /** Volatile handle `"c" + accessibilityId` valid while the underlying node stays attached. */
    val ref: String,
    /** Frozen structural component kind. */
    val kind: AgentKind,
    /** Accessible name (explicit label, content description, or merged text). */
    val label: String?,
    /** Merged text of the enclosing list/grid row, if any (excluding secret text). */
    val row: String?,
    /** Nearest heading or overlay pane title, if any (excluding secret text). */
    val section: String?,
    /** Primary value (text field content, slider number, range start, or dialog body text). */
    val value: AgentValue? = null,
    /** Upper bound value for [AgentKind.RangeSlider], or `null`. */
    val rangeEnd: Double? = null,
    /** Checked state (`true`/`false`), or `null` when not checkable. */
    val checked: Boolean? = null,
    /** Selection state (`true`/`false`), or `null` when not selectable. */
    val selected: Boolean? = null,
    /** Expanded state (`true`/`false`), or `null` when not expandable. */
    val expanded: Boolean? = null,
    /** `true` when activating this control opens a popup or menu. */
    val hasPopup: Boolean = false,
    /** Active validation error message, or `null`. */
    val error: String? = null,
    /** Minimum bound for sliders/progress, or `null`. */
    val min: Double? = null,
    /** Maximum bound for sliders/progress, or `null`. */
    val max: Double? = null,
    /** Step size (`0.0` for continuous sliders), or `null`. */
    val step: Double? = null,
    /** `true` when the control is disabled. */
    val disabled: Boolean = false,
    /** `true` when attached in the tree but currently scrolled or clipped out of view. */
    val offScreen: Boolean = false,
    /** Nearest inherited `agentConfirm(...)` reason sentence, or `null`. */
    val confirm: String? = null,
    /** `true` when this control is a password field or inside an `agentSecret()` subtree. */
    val secret: Boolean = false,
    /** Choices offered by a tab list, radio group, pager, or open menu. */
    val items: List<AgentItem> = emptyList(),
    /** Total item count for a lazy list or grid, or `null`. */
    val count: Int? = null,
    /** Currently composed/visible item index range for a lazy list or grid, or `null`. */
    val visibleRange: IntRange? = null,
    /** Platform view class name for [AgentKind.NativeView], or `null`. */
    val nativeViewClass: String? = null,
    /** Semantic actions accepted by this component. */
    val actions: List<String> = emptyList(),
)

/**
 * Paginated snapshot of the window's active semantic components, tagged with `source = "screen"`
 * so harnesses like `crow-agent` can taint untrusted screen text.
 */
public data class AgentSnapshot(
    /** Always `"screen"` to mark content as untrusted screen data. */
    val source: String = SOURCE_SCREEN,
    /** Components on this page (on-screen first, then off-screen, up to 100 per page). */
    val components: List<AgentComponent>,
    /** Next `from` offset if more components remain beyond this page, or `null`. */
    val more: Int? = null,
    /** Total number of matching components across all pages. */
    val total: Int = components.size,
) {
    public companion object {
        /** Provenance tag attached to every bridge snapshot, query, act, and change payload. */
        public const val SOURCE_SCREEN: String = "screen"

        /** Default maximum number of components returned per page. */
        public const val PAGE_SIZE: Int = 100
    }
}

/** One step in an [AgentBridge.act] sequence: a [target] expression and an [action] to perform. */
public data class AgentStep(
    /** Ref (`c12`), kind (`kind:slider`), label/row, or place path (`"Section > Control"`). Ignored for [AgentAction.Back]. */
    val target: String,
    /** Semantic action to execute on the resolved target. */
    val action: AgentAction,
)

/** Closed set of semantic actions supported by [AgentBridge.act] (AGENT-BRIDGE.md §4). */
public sealed interface AgentAction {
    /** Activates a clickable control, or clicks [item] inside a named row, open dialog, or open menu. */
    public data class Press(val item: String? = null) : AgentAction

    /** Invokes a node's long-click handler. */
    public data object LongPress : AgentAction

    /** Invokes a node's double-click handler. */
    public data object DoublePress : AgentAction

    /** Sets a switch, checkbox, or radio button to [checked] (idempotent: clicks only when state differs). */
    public data class SetChecked(val checked: Boolean) : AgentAction

    /** Replaces a text field's text with [text], optionally invoking its IME action when [submit] is `true`. */
    public data class SetText(val text: String, val submit: Boolean = false) : AgentAction

    /** Sets a slider to [value] (clamped and snapped by core). */
    public data class SetNumber(val value: Double) : AgentAction

    /** Atomically sets both endpoints of a range slider (`start <= end`). */
    public data class SetRange(val start: Double, val end: Double) : AgentAction

    /** Selects [item] inside a tab list, radio group, pager (by index or label), or open menu. */
    public data class Select(val item: String) : AgentAction

    /** Invokes the standard `expand` action on a disclosure or sheet. */
    public data object Expand : AgentAction

    /** Invokes the standard `collapse` action on a disclosure or sheet. */
    public data object Collapse : AgentAction

    /** Invokes the standard `dismiss` action on a dialog, sheet, or popup/menu. */
    public data object Dismiss : AgentAction

    /** Scrolls a list, grid, or scroll container until an item matching [item] is composed (up to 50 viewports). */
    public data class ScrollTo(val item: String) : AgentAction

    /** Invokes a custom `SemanticsScope.action(name)` by label. */
    public data class Perform(val name: String) : AgentAction

    /** Dispatches a committed back press on the window. */
    public data object Back : AgentAction

    /** Verifies that [key] equals [value] without mutating state (rejects secret keys). */
    public data class Expect(val key: AgentKey, val value: AgentValue) : AgentAction

    /**
     * Leading wait trigger that suspends outside the bridge's FIFO act queue until [key] on the
     * target satisfies [op] against [value] (AGENT-BRIDGE.md §8).
     *
     * `WaitUntil` steps may only appear first in an [AgentBridge.act] list (several leading waits
     * must all hold simultaneously). Fails immediately on redacted keys of secret targets,
     * unresolved targets, mid-act placement, or node detachment; holds off while a watched node is
     * inert under a modal; and is bounded by [AgentPolicy.timeoutMillis] with a fixed deadline that
     * never resets.
     */
    public data class WaitUntil(val key: AgentKey, val op: AgentOp, val value: AgentValue) :
        AgentAction

    /**
     * Leading wait trigger that suspends outside the bridge's FIFO act queue until text or a
     * component of [kind] appears on screen (or disappears when [absent] is `true`)
     * (AGENT-BRIDGE.md §8, AGENTIC-CLOUD.md §5.0).
     *
     * Matches against `SemanticWindow.root()` with Unicode/Arabic/Persian/CJK text folding so
     * static text not listed in [AgentSnapshot] can be awaited; skips `agentSecret()` and
     * `agentHidden()` subtrees completely; never fires while matching nodes are inert under a
     * modal; and shares [WaitUntil]'s leading-only and non-resetting deadline rules.
     */
    public data class WaitFor(
        val text: String? = null,
        val kind: AgentKind? = null,
        val absent: Boolean = false,
    ) : AgentAction
}

/**
 * Resolved component and host-coordinate pixel bounds returned by [AgentBridge.resolveBounds]
 * (used for element-cropped screenshots through AgentBridge's exact resolver).
 */
public sealed interface AgentResolveResult {
    /** Resolution succeeded for a visible, non-hidden component. */
    public data class Found(
        val component: AgentComponent,
        val boundsLeft: Int,
        val boundsTop: Int,
        val boundsRight: Int,
        val boundsBottom: Int,
    ) : AgentResolveResult

    /** Resolution failed (missing, ambiguous, off-screen, or hidden target). */
    public data class Failed(val message: String) : AgentResolveResult
}

/**
 * Resolved step presented to [AgentPolicy.allow] before execution.
 *
 * When [confirm] is non-null, the target (or an ancestor) was marked with `agentConfirm(reason)`.
 */
public data class AgentStepRequest(
    /** The requested step. */
    val step: AgentStep,
    /** Redacted component snapshot of the resolved target, or `null` for window-level [AgentAction.Back]. */
    val component: AgentComponent?,
    /** Nearest inherited `agentConfirm` sentence, or `null` for unmarked targets. */
    val confirm: String?,
    /** Leading wait conditions that triggered this act, if any. */
    val waitedFor: List<AgentStep> = emptyList(),
)

/**
 * Audit record emitted to [AgentPolicy.onStep] after each executed (or denied) step.
 *
 * Secret values in [before] and [after] are always redacted to `AgentValue.Text("[redacted]")`.
 */
public data class AgentStepRecord(
    /** Step that was attempted. */
    val step: AgentStep,
    /** Resolved ref (`c12`), or `null` if resolution failed or action was window-level. */
    val ref: String?,
    /** Resolved redacted component label, or `null`. */
    val label: String?,
    /** Inherited `agentConfirm` reason, or `null`. */
    val confirm: String?,
    /** Whether policy allowed the step to run. */
    val approved: Boolean,
    /** Whether the step succeeded after read-back. */
    val ok: Boolean,
    /** Redacted state map captured before execution. */
    val before: Map<AgentKey, AgentValue>,
    /** Redacted state map captured after settling. */
    val after: Map<AgentKey, AgentValue>,
    /** Failure message if [ok] is `false`, else `null`. */
    val error: String? = null,
)

/** One redacted state transition observed between before and after an [AgentBridge.act] call. */
public data class AgentChange(
    /** Always `"screen"`. */
    val source: String = AgentSnapshot.SOURCE_SCREEN,
    /** Ref of the changed component. */
    val ref: String,
    /** Redacted label of the changed component. */
    val label: String?,
    /** Kind of the changed component. */
    val kind: AgentKind,
    /** Property that changed. */
    val key: AgentKey,
    /** Redacted value before the act, or `null` if newly mounted. */
    val before: AgentValue?,
    /** Redacted value after the act, or `null` if unmounted. */
    val after: AgentValue?,
    /** Origin of the change. */
    val origin: ChangeOrigin = ChangeOrigin.Agent,
)

/** Per-step execution outcome returned inside [AgentActResult.results]. */
public data class AgentStepResult(
    /** Zero-based index of this step in the input list. */
    val step: Int,
    /** Original target string from [AgentStep.target]. */
    val target: String,
    /** Resolved ref (`c12`), or `null` for window-level actions or resolution errors. */
    val ref: String?,
    /** `true` if the step succeeded. */
    val ok: Boolean,
    /** `true` when `SetText` passed after an `InputTransformation` reshaped the input. */
    val transformed: Boolean = false,
    /** Optional human-readable status note (`"set"`, `"refused"`, etc.). */
    val message: String? = null,
)

/** Failure details returned when [AgentActResult.ok] is `false`. */
public data class AgentError(
    /** Zero-based index of the step that failed. */
    val step: Int,
    /** Human- and model-readable explanation of why the step failed. */
    val message: String,
    /** Number of subsequent steps in the batch that were not run. */
    val notRun: Int,
)

/** Result of executing a sequence of [AgentStep]s via [AgentBridge.act]. */
public data class AgentActResult(
    /** Always `"screen"`. */
    val source: String = AgentSnapshot.SOURCE_SCREEN,
    /** `true` when every step succeeded. */
    val ok: Boolean,
    /** Per-step outcomes up to and including the first failing step. */
    val results: List<AgentStepResult>,
    /** Redacted state diffs across the executed steps (secret value changes produce no entry). */
    val changes: List<AgentChange>,
    /** Failure summary when [ok] is `false`, or `null` when [ok] is `true`. */
    val error: AgentError? = null,
)

/**
 * Policy governing an installed [AgentBridge] (AGENT-BRIDGE.md §2).
 *
 * Installed once per window via [installAgentBridge]; cannot be swapped while live.
 *
 * @param allow Optional suspending gate invoked before every mutating step. When `null`, unmarked
 *   steps run automatically and `agentConfirm`-marked steps fail with `"Needs a person: ..."`.
 * @param actWhenInactive When `true`, allows `act` while the host window is not
 *   `HostLifecycle.Active` (for example, an assistant driving a screen from a foreground service).
 * @param timeoutMillis Overall step/wait timeout budget in milliseconds (default 5 minutes).
 * @param onStep Optional audit sink receiving a redacted [AgentStepRecord] for each attempted step.
 */
public class AgentPolicy(
    public val allow: (suspend (AgentStepRequest) -> Boolean)? = null,
    public val actWhenInactive: Boolean = false,
    public val timeoutMillis: Long = 5 * 60_000L,
    public val onStep: ((AgentStepRecord) -> Unit)? = null,
)

/**
 * Model-facing tool descriptor exposed by [AgentBridge.tools] (AGENT-BRIDGE.md §§1–2).
 *
 * Carries a canonical [name], human- and model-readable [description], Draft 2020-12 JSON Schema
 * [parametersJsonSchema] exported via `crow-schema`, and a suspend [execute] entrypoint taking raw
 * JSON arguments and returning a JSON result string (errors are encoded in JSON, never thrown).
 * Designed so harnesses such as `crow-agent` can register bridge tools with zero module coupling.
 */
public class AgentTool(
    /** Canonical tool name (`agent_snapshot`, `agent_query`, or `agent_act`). */
    public val name: String,
    /** Description shown to models explaining when and how to call this tool. */
    public val description: String,
    /** JSON Schema (Draft 2020-12) string describing the JSON object accepted by [execute]. */
    public val parametersJsonSchema: String,
    /** Runs the tool with raw JSON arguments and returns a JSON result string. */
    public val execute: suspend (argumentsJson: String) -> String,
) {
    override fun toString(): String = "AgentTool(name=$name)"

    public companion object {
        /** Tool name for paginated semantic screen snapshots. */
        public const val SNAPSHOT: String = "agent_snapshot"

        /** Tool name for filtered semantic component queries. */
        public const val QUERY: String = "agent_query"

        /** Tool name for executing an ordered sequence of semantic steps. */
        public const val ACT: String = "agent_act"
    }
}

/** Redaction sentinel substituted everywhere a secret value or secret subtree would appear. */
public const val REDACTED_TEXT: String = "[redacted]"
