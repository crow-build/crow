package crow.ui

import android.os.Looper
import crow.runtime.Props
import crow.runtime.liveProp
import crow.signals.Prop
import crow.signals.renderEffect
import crow.signals.untrackOr
import crow.ui.node.LNode
import crow.ui.node.SemanticsAction
import crow.ui.node.addSemanticsActions
import crow.ui.node.agentConfirmReason
import crow.ui.node.clearSemantics
import crow.ui.node.errorAnchor
import crow.ui.node.errorAnchorActive
import crow.ui.node.errorMessage
import crow.ui.node.expanded
import crow.ui.node.fieldLabel
import crow.ui.node.hasPopup
import crow.ui.node.isAgentHidden
import crow.ui.node.isAgentSecret
import crow.ui.node.isHeading
import crow.ui.node.isSemanticsHidden
import crow.ui.node.labelAnchor
import crow.ui.node.liveRegion
import crow.ui.node.longClickLabel
import crow.ui.node.mergeDescendants
import crow.ui.node.notifyAccessibilityChange
import crow.ui.node.rangeBoundsInfo
import crow.ui.node.stateDescription

/**
 * How accessibility services announce changes inside a node without moving accessibility focus
 * (Compose's `LiveRegionMode`).
 */
public enum class LiveRegion(internal val platform: Int) {
    /** Changes are not announced automatically (default). */
    None(0),

    /** Announce changes when the user is idle (status banners, form validation messages). */
    Polite(1),

    /** Interrupt current speech to announce urgent changes (alerts, critical errors). */
    Assertive(2),
}

/**
 * Builder receiver for [Modifier.semantics] and [Modifier.clearAndSetSemantics] (RFC §8.8).
 *
 * The builder runs once at mount, matching Compose's semantics shape. Property assignments
 * (`contentDescription = …`, `stateDescription = …`, `liveRegion = …`, `role = …`) set static
 * values once with no reactive binding overhead; lambda overloads (`contentDescription { … }`,
 * `stateDescription { … }`) are live and re-evaluate whenever signals they read change, notifying
 * accessibility services in place (like [Modifier.rangeSemantics]).
 */
public class SemanticsScope internal constructor() {
    init {
        crow.ui.node.activeMountProbe?.onSemanticsScopeAllocated()
    }
    private var _contentDescription: String? = null
    internal var hasContentDescription: Boolean = false
        private set

    internal var contentDescriptionProvider: (() -> String?)? = null
        private set

    /**
     * Static accessibility label for icons, toggles or controls without visible text, or null when
     * decorative. Setting this replaces any earlier live [contentDescription] lambda in the block.
     */
    public var contentDescription: String?
        get() = _contentDescription
        set(value) {
            _contentDescription = value
            hasContentDescription = true
            contentDescriptionProvider = null
        }

    /**
     * Live accessibility label: [value] is tracked and re-evaluated whenever signals it reads
     * change, updating the node's accessibility description in place.
     */
    public fun contentDescription(value: () -> String?) {
        contentDescriptionProvider = value
        hasContentDescription = true
    }

    private var _stateDescription: String? = null
    internal var hasStateDescription: Boolean = false
        private set

    internal var stateDescriptionProvider: (() -> String?)? = null
        private set

    /**
     * Static custom state text announced by screen readers (e.g. `"Connected"`, `"Expanded"`),
     * overriding the default checked/on/off wording where supported.
     */
    public var stateDescription: String?
        get() = _stateDescription
        set(value) {
            _stateDescription = value
            hasStateDescription = true
            stateDescriptionProvider = null
        }

    /**
     * Live state description: [value] is tracked and re-evaluated whenever signals it reads change,
     * updating the node's state description in place.
     */
    public fun stateDescription(value: () -> String?) {
        stateDescriptionProvider = value
        hasStateDescription = true
    }

    internal var isHeadingSet: Boolean = false
        private set

    /** Marks this node as a section heading so screen readers can jump between headings. */
    public fun heading() {
        isHeadingSet = true
    }

    private var _hidden: Boolean = false
    internal var hasHidden: Boolean = false
        private set

    internal var hiddenProvider: (() -> Boolean)? = null
        private set

    /**
     * Static accessibility hiding flag: when `true`, removes this node and its entire subtree from
     * the accessibility tree while it stays laid out and drawn (matching Android's
     * `IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS`). Setting this replaces any earlier live
     * [hidden] lambda in the block.
     */
    public var hidden: Boolean
        get() = _hidden
        set(value) {
            _hidden = value
            hasHidden = true
            hiddenProvider = null
        }

    /**
     * Live accessibility hiding flag: [value] is tracked and re-evaluated whenever signals it reads
     * change, removing or restoring this node and its subtree in the accessibility tree in place
     * (for example, hiding whichever title is faded out in a collapsing app bar).
     */
    public fun hidden(value: () -> Boolean) {
        hiddenProvider = value
        hasHidden = true
    }

    private var _liveRegion: LiveRegion = LiveRegion.None
    internal var hasLiveRegion: Boolean = false
        private set

    /**
     * Announces content changes inside this node automatically without moving accessibility focus.
     */
    public var liveRegion: LiveRegion
        get() = _liveRegion
        set(value) {
            _liveRegion = value
            hasLiveRegion = true
        }

    private var _role: Int = LNode.ROLE_NONE
    internal var hasRole: Boolean = false
        private set

    /**
     * Accessibility role (`LNode.ROLE_BUTTON`, `LNode.ROLE_SWITCH`, `LNode.ROLE_PROGRESS`, …).
     * Unset by default so adding a label or heading does not overwrite a control's existing role.
     */
    public var role: Int
        get() = _role
        set(value) {
            _role = value
            hasRole = true
        }

    private var _checked: Boolean? = null
    internal var hasChecked: Boolean = false
        private set

    internal var checkedProvider: (() -> Boolean?)? = null
        private set

    /**
     * Static accessibility checked state for checkable controls (checkbox, switch, radio): `true`
     * for checked, `false` for unchecked, or `null` for not checkable. Setting this replaces any
     * earlier live [checked] lambda in the block.
     */
    public var checked: Boolean?
        get() = _checked
        set(value) {
            _checked = value
            hasChecked = true
            checkedProvider = null
        }

    /**
     * Live accessibility checked state: [value] is tracked and re-evaluated whenever signals it
     * reads change, updating the node's checkable/checked state in place (`null` means not
     * checkable).
     */
    public fun checked(value: () -> Boolean?) {
        checkedProvider = value
        hasChecked = true
    }

    private var _selected: Boolean = false
    internal var hasSelected: Boolean = false
        private set

    internal var selectedProvider: (() -> Boolean)? = null
        private set

    /**
     * Static accessibility selection state (tabs, chips, navigation items), announced separately
     * from [checked]. Setting this replaces any earlier live [selected] lambda in the block.
     */
    public var selected: Boolean
        get() = _selected
        set(value) {
            _selected = value
            hasSelected = true
            selectedProvider = null
        }

    /**
     * Live accessibility selection state: [value] is tracked and re-evaluated whenever signals it
     * reads change, updating the node's selected state in place.
     */
    public fun selected(value: () -> Boolean) {
        selectedProvider = value
        hasSelected = true
    }

    internal var hasLongClick: Boolean = false
        private set

    internal var longClickLabel: String? = null
        private set

    internal var longClickAction: (() -> Unit)? = null
        private set

    private var _expanded: Boolean? = null
    internal var hasExpanded: Boolean = false
        private set

    internal var expandedProvider: (() -> Boolean?)? = null
        private set

    /**
     * Static accessibility expanded state for disclosures, accordions, and popup triggers: `true`
     * when expanded, `false` when collapsed, or `null` when not expandable.
     */
    public var expanded: Boolean?
        get() = _expanded
        set(value) {
            _expanded = value
            hasExpanded = true
            expandedProvider = null
        }

    /**
     * Live accessibility expanded state: [value] is tracked and re-evaluated whenever signals it
     * reads change.
     */
    public fun expanded(value: () -> Boolean?) {
        expandedProvider = value
        hasExpanded = true
    }

    private var _hasPopup: Boolean = false
    internal var hasPopupSet: Boolean = false
        private set

    internal var hasPopupProvider: (() -> Boolean)? = null
        private set

    /**
     * Static flag indicating that activating this node opens a popup, menu, or popover
     * (`AccessibilityNodeInfo.canOpenPopup`).
     */
    public var hasPopup: Boolean
        get() = _hasPopup
        set(value) {
            _hasPopup = value
            hasPopupSet = true
            hasPopupProvider = null
        }

    /** Live flag indicating whether activating this node opens a popup or menu. */
    public fun hasPopup(value: () -> Boolean) {
        hasPopupProvider = value
        hasPopupSet = true
    }

    private var _label: String? = null
    internal var hasLabel: Boolean = false
        private set

    internal var labelProvider: (() -> String?)? = null
        private set

    internal var labelAnchor: AnchorRef? = null
        private set

    /**
     * Static field label attached to this control (for example a text field's label, distinct from
     * placeholder hint text).
     */
    public var label: String?
        get() = _label
        set(value) {
            _label = value
            hasLabel = true
            labelProvider = null
        }

    /** Live field label tracked in a render effect. */
    public fun label(value: () -> String?) {
        labelProvider = value
        hasLabel = true
    }

    /**
     * Associates [anchor]'s visible text as this control's field label (analogous to Android's
     * `labeledBy`), so design systems can link a sibling label slot to its `TextField`.
     */
    public fun labelFrom(anchor: AnchorRef) {
        labelAnchor = anchor
    }

    private var _error: String? = null
    internal var hasError: Boolean = false
        private set

    internal var errorProvider: (() -> String?)? = null
        private set

    internal var errorAnchor: AnchorRef? = null
        private set

    internal var errorAnchorActive: (() -> Boolean)? = null
        private set

    /**
     * Static validation error message attached to this field, exposed to TalkBack via
     * `AccessibilityNodeInfo.error` and `isContentInvalid`.
     */
    public var error: String?
        get() = _error
        set(value) {
            _error = value
            hasError = true
            errorProvider = null
        }

    /** Live validation error message tracked in a render effect. */
    public fun error(value: () -> String?) {
        errorProvider = value
        hasError = true
    }

    /**
     * Associates [anchor]'s visible text as this field's validation error message whenever
     * [active] returns `true` (used by design systems whose supporting/error caption is a slot).
     */
    public fun errorFrom(anchor: AnchorRef, active: () -> Boolean = { true }) {
        errorAnchor = anchor
        errorAnchorActive = active
    }

    internal var agentConfirmReason: String? = null
        private set

    internal var hasAgentConfirm: Boolean = false
        private set

    /**
     * Marks this node and its subtree as requiring human confirmation before an agent may operate
     * it. [reason] should be an app-authored sentence explaining the consequence (never screen
     * data). Never exposed to TalkBack.
     */
    public fun agentConfirm(reason: String) {
        require(reason.isNotBlank()) { "agentConfirm reason must not be blank" }
        agentConfirmReason = reason
        hasAgentConfirm = true
    }

    internal var isAgentSecretSet: Boolean = false
        private set

    /**
     * Marks this node and its entire subtree as secret: an agent may fill a secret field, never
     * read its value, text children, or state. Password fields are secret automatically. Never
     * exposed to TalkBack.
     */
    public fun agentSecret() {
        isAgentSecretSet = true
    }

    internal var isAgentHiddenSet: Boolean = false
        private set

    /**
     * Hides this node and its subtree completely from agents (snapshots, queries, actions, and
     * change subscriptions) while keeping it visible to TalkBack and users.
     */
    public fun agentHidden() {
        isAgentHiddenSet = true
    }

    /**
     * Registers a long-click accessibility action (`ACTION_LONG_CLICK`) with an optional spoken
     * [label] (e.g. `"Show options"` → TalkBack announces "Double-tap and hold to Show options").
     */
    public fun onLongClick(label: String? = null, action: () -> Unit) {
        hasLongClick = true
        longClickLabel = label
        longClickAction = action
    }

    private var _actions: ArrayList<SemanticsAction>? = null

    private fun ensureActions(): ArrayList<SemanticsAction> =
        _actions ?: ArrayList<SemanticsAction>(2).also { _actions = it }

    /**
     * An action TalkBack offers in its actions menu (and Switch Access in its own), labelled
     * [label]: "Archive", "Move up". [perform] returns whether it acted. With [available], the
     * action is offered only while that's true (read live: services hear when it changes). For what
     * a gesture does on screen (a swipe to archive), an action is the accessible way to it.
     */
    public fun action(label: String, available: (() -> Boolean)? = null, perform: () -> Boolean) {
        ensureActions().add(SemanticsAction(SemanticsAction.CUSTOM, label, available, perform))
    }

    /**
     * The standard expand action (a sheet to full height, a collapsed section open), labelled by
     * default.
     */
    public fun expand(
        label: String? = null,
        available: (() -> Boolean)? = null,
        perform: () -> Boolean,
    ) {
        ensureActions().add(SemanticsAction(0x00040000, label, available, perform))
    }

    /** The standard collapse action (a sheet back to half height, a section closed). */
    public fun collapse(
        label: String? = null,
        available: (() -> Boolean)? = null,
        perform: () -> Boolean,
    ) {
        ensureActions().add(SemanticsAction(0x00080000, label, available, perform))
    }

    /** The standard dismiss action (a sheet, a snackbar, a notification card closed). */
    public fun dismiss(
        label: String? = null,
        available: (() -> Boolean)? = null,
        perform: () -> Boolean,
    ) {
        ensureActions().add(SemanticsAction(0x00100000, label, available, perform))
    }

    internal fun reset() {
        _contentDescription = null
        hasContentDescription = false
        contentDescriptionProvider = null
        _stateDescription = null
        hasStateDescription = false
        stateDescriptionProvider = null
        isHeadingSet = false
        _hidden = false
        hasHidden = false
        hiddenProvider = null
        _liveRegion = LiveRegion.None
        hasLiveRegion = false
        _role = LNode.ROLE_NONE
        hasRole = false
        _checked = null
        hasChecked = false
        checkedProvider = null
        _selected = false
        hasSelected = false
        selectedProvider = null
        hasLongClick = false
        longClickLabel = null
        longClickAction = null
        _expanded = null
        hasExpanded = false
        expandedProvider = null
        _hasPopup = false
        hasPopupSet = false
        hasPopupProvider = null
        _label = null
        hasLabel = false
        labelProvider = null
        labelAnchor = null
        _error = null
        hasError = false
        errorProvider = null
        errorAnchor = null
        errorAnchorActive = null
        agentConfirmReason = null
        hasAgentConfirm = false
        isAgentSecretSet = false
        isAgentHiddenSet = false
        _actions?.clear()
    }

    internal fun applyTo(node: LNode) {
        if (hasContentDescription) {
            val provider = contentDescriptionProvider
            if (provider != null) {
                renderEffect(provider) { desc, _ -> node.contentDescription = desc }
            } else {
                node.contentDescription = _contentDescription
            }
        }
        if (hasStateDescription) {
            val provider = stateDescriptionProvider
            if (provider != null) {
                renderEffect(provider) { desc, _ -> node.stateDescription = desc }
            } else {
                node.stateDescription = _stateDescription
            }
        }
        if (isHeadingSet) {
            node.isHeading = true
        }
        if (hasHidden) {
            val provider = hiddenProvider
            if (provider != null) {
                renderEffect(provider) { h, _ -> node.isSemanticsHidden = h }
            } else {
                node.isSemanticsHidden = _hidden
            }
        }
        if (hasLiveRegion) {
            node.liveRegion = _liveRegion.platform
        }
        if (hasRole) {
            node.role = _role
        }
        if (hasChecked) {
            val provider = checkedProvider
            if (provider != null) {
                renderEffect(provider) { c, _ -> node.checked = checkedToLNode(c) }
            } else {
                node.checked = checkedToLNode(_checked)
            }
        }
        if (hasSelected) {
            val provider = selectedProvider
            if (provider != null) {
                renderEffect(provider) { s, _ -> node.selected = s }
            } else {
                node.selected = _selected
            }
        }
        if (hasLongClick) {
            node.onLongClick = longClickAction
            node.longClickLabel = longClickLabel
        }
        if (hasExpanded) {
            val provider = expandedProvider
            if (provider != null) {
                renderEffect(provider) { e, _ -> node.expanded = expandedToLNode(e) }
            } else {
                node.expanded = expandedToLNode(_expanded)
            }
        }
        if (hasPopupSet) {
            val provider = hasPopupProvider
            if (provider != null) {
                renderEffect(provider) { p, _ -> node.hasPopup = p }
            } else {
                node.hasPopup = _hasPopup
            }
        }
        if (hasLabel) {
            val provider = labelProvider
            if (provider != null) {
                renderEffect(provider) { l, _ -> node.fieldLabel = l }
            } else {
                node.fieldLabel = _label
            }
        }
        labelAnchor?.let { node.labelAnchor = it }
        if (hasError) {
            val provider = errorProvider
            if (provider != null) {
                renderEffect(provider) { err, _ -> node.errorMessage = err }
            } else {
                node.errorMessage = _error
            }
        }
        errorAnchor?.let { anchor ->
            node.errorAnchor = anchor
            val active = errorAnchorActive
            if (active != null) {
                renderEffect(active) { isErr, _ -> node.errorAnchorActive = isErr }
            } else {
                node.errorAnchorActive = true
            }
        }
        if (hasAgentConfirm) {
            node.agentConfirmReason = agentConfirmReason
        }
        if (isAgentSecretSet) {
            node.isAgentSecret = true
        }
        if (isAgentHiddenSet) {
            node.isAgentHidden = true
        }
        val acts = _actions
        if (acts != null && acts.isNotEmpty()) {
            node.addSemanticsActions(acts)
            for (i in 0 until acts.size) {
                val available = acts[i].available ?: continue
                renderEffect({ available() }) { _, prev ->
                    if (prev != null) node.notifyAccessibilityChange()
                }
            }
        }
    }

    private fun checkedToLNode(value: Boolean?): Int =
        when (value) {
            true -> LNode.CHECKED
            false -> LNode.UNCHECKED
            null -> LNode.NOT_CHECKABLE
        }

    private fun expandedToLNode(value: Boolean?): Int =
        when (value) {
            true -> LNode.EXPANDED
            false -> LNode.COLLAPSED
            null -> LNode.NOT_EXPANDABLE
        }
}

// One scope reused for every semantics block applied on the main thread (each block used to
// allocate its own); a nested block, or one on another thread, gets a fresh scope.
private val scratchSemanticsScope = SemanticsScope()
private var semanticsScopeInUse = false

private fun applySemanticsBlock(node: LNode, block: SemanticsScope.() -> Unit) {
    if (!semanticsScopeInUse && Looper.myLooper() === Looper.getMainLooper()) {
        semanticsScopeInUse = true
        try {
            scratchSemanticsScope.block()
            scratchSemanticsScope.applyTo(node)
        } finally {
            scratchSemanticsScope.reset()
            semanticsScopeInUse = false
        }
    } else {
        SemanticsScope().apply(block).applyTo(node)
    }
}

internal class SemanticsModifier(
    outer: Modifier,
    private val mergeDescendants: Boolean,
    private val block: SemanticsScope.() -> Unit,
) : Modifier(outer) {
    override val isSemanticsLink: Boolean
        get() = true

    override fun applySelf(node: LNode, env: UiEnv) {
        if (node.clearSemantics) return
        if (mergeDescendants) node.mergeDescendants = true
        applySemanticsBlock(node, block)
    }
}

internal class ClearAndSetSemanticsModifier(
    outer: Modifier,
    private val block: SemanticsScope.() -> Unit,
) : Modifier(outer) {
    override val isSemanticsLink: Boolean
        get() = true

    override fun applySelf(node: LNode, env: UiEnv) {
        if (node.clearSemantics) return
        node.clearSemantics = true
        node.contentDescription = null
        node.stateDescription = null
        node.isHeading = false
        node.isSemanticsHidden = false
        node.liveRegion = 0
        node.mergeDescendants = false
        node.role = LNode.ROLE_NONE
        node.checked = LNode.NOT_CHECKABLE
        node.selected = false
        node.expanded = LNode.NOT_EXPANDABLE
        node.hasPopup = false
        node.fieldLabel = null
        node.errorMessage = null
        node.labelAnchor = null
        node.errorAnchor = null
        node.errorAnchorActive = false
        node.rangeInfo = null
        node.rangeBoundsInfo = null
        node.onLongClick = null
        node.longClickLabel = null
        applySemanticsBlock(node, block)
    }
}

internal class ContentDescriptionModifier(
    outer: Modifier,
    private val text: String?,
    private val textProp: Prop<String?>?,
) : Modifier(outer) {
    override val isSemanticsLink: Boolean
        get() = true

    override fun applySelf(node: LNode, env: UiEnv) {
        if (node.clearSemantics) return
        if (textProp == null) {
            node.contentDescription = text
        } else {
            node.contentDescription = untrackOr(null) { textProp.get() }
            renderEffect({ textProp.get() }) { desc, _ -> node.contentDescription = desc }
        }
    }
}

/**
 * Configures accessibility semantics on this node (`contentDescription`, `stateDescription`,
 * `heading()`, `liveRegion`, `onLongClick`, `role`, and custom actions; RFC §8.8).
 *
 * The [block] executes once at mount on the UI thread; lambda properties (`contentDescription { …
 * }`, `stateDescription { … }`) and action availability predicates (`available`) are tracked in
 * render effects scoped to the node's owner and update only the semantics phase in place.
 *
 * When [mergeDescendants] is `true`, non-interactive text and descriptions inside this subtree are
 * merged into one accessibility node (as clickable controls do by default). Ignored if an outer
 * [Modifier.clearAndSetSemantics] has already cleared this node.
 */
public fun Modifier.semantics(
    mergeDescendants: Boolean = false,
    block: SemanticsScope.() -> Unit,
): Modifier = SemanticsModifier(this, mergeDescendants, block)

/**
 * Clears semantics set on this node by outer modifiers, prevents descendants from merging into or
 * being exposed under it, and applies [block] as the node's sole semantics (RFC §8.8).
 *
 * Use an empty block (`clearAndSetSemantics {}`) to hide a decorative subtree from accessibility
 * services. Any subsequent [Modifier.semantics], [Modifier.contentDescription], or
 * [Modifier.clearAndSetSemantics] modifiers later in the chain are ignored.
 */
public fun Modifier.clearAndSetSemantics(block: SemanticsScope.() -> Unit): Modifier =
    ClearAndSetSemanticsModifier(this, block)

/**
 * Sets this node's accessibility [text] (`contentDescription`) as a shorthand for
 * `Modifier.semantics { contentDescription = text }` (RFC §8.8).
 *
 * [text] is a live `@Props` parameter: dynamic expressions bind a render effect scoped to the
 * node's owner and update the node's semantics description in place without remounting. Ignored if
 * an outer [Modifier.clearAndSetSemantics] has cleared this node.
 */
@Props
public fun Modifier.contentDescription(text: String?): Modifier =
    ContentDescriptionModifier(this, text, liveProp(text))
