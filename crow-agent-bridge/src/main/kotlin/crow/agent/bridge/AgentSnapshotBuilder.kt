package crow.agent.bridge

import crow.ui.CrowSemanticsSpi
import crow.ui.PaneKind
import crow.ui.Role
import crow.ui.SemanticNode
import crow.ui.SemanticNodeKind

/**
 * Internal rich view of a captured screen: maps every visible (non-hidden, non-inert-under-modal)
 * component ref to its redacted [AgentComponent], its underlying raw [SemanticNode], and parent
 * chain for place-syntax narrowing (`"Section > Control"`).
 */
@OptIn(CrowSemanticsSpi::class)
internal class ResolvedScreen(
    val components: List<AgentComponent>,
    val byRef: Map<String, ComponentRecord>,
    val allNodesById: Map<Int, SemanticNode>,
    val hasActiveModal: Boolean,
)

@OptIn(CrowSemanticsSpi::class)
internal class ComponentRecord(
    val component: AgentComponent,
    val rawNode: SemanticNode,
    val ancestorIds: Set<Int>,
    val descendantIds: Set<Int>,
)

/**
 * Converts a raw [SemanticNode] tree from `SemanticWindow.root()` into a redacted [ResolvedScreen]
 * following AGENT-BRIDGE.md §3 & §7:
 * - Drops `agentHidden` subtrees completely.
 * - While a modal pane is open, excludes inert nodes underneath it.
 * - Redacts every value, text child, stateDescription, row share, and section share inside an
 *   `agentSecret` subtree (or password `TextFieldNode`).
 * - Omits plain non-actionable text nodes (they still contribute to `row`, `section`, and dialog
 *   text).
 * - Orders on-screen components before off-screen components.
 */
@OptIn(CrowSemanticsSpi::class)
internal object AgentSnapshotBuilder {

    private const val ACTION_EXPAND_ID = 0x00040000
    private const val ACTION_COLLAPSE_ID = 0x00080000
    private const val ACTION_DISMISS_ID = 0x00100000

    fun build(root: SemanticNode): ResolvedScreen {
        val allById = HashMap<Int, SemanticNode>()
        indexAll(root, allById)

        val hasActiveModal = findHasActiveModal(root)
        val records = ArrayList<ComponentRecord>()
        val byRef = LinkedHashMap<String, ComponentRecord>()

        walk(
            node = root,
            hasActiveModal = hasActiveModal,
            currentSection = null,
            currentRow = null,
            ancestorIds = emptySet(),
            outRecords = records,
            outByRef = byRef,
        )

        // On-screen components first, then off-screen (preserving visual order within each group).
        val onScreen = ArrayList<ComponentRecord>(records.size)
        val offScreen = ArrayList<ComponentRecord>()
        for (rec in records) {
            if (rec.component.offScreen) offScreen += rec else onScreen += rec
        }
        val ordered = ArrayList<AgentComponent>(records.size)
        for (r in onScreen) ordered += r.component
        for (r in offScreen) ordered += r.component

        return ResolvedScreen(
            components = ordered,
            byRef = byRef,
            allNodesById = allById,
            hasActiveModal = hasActiveModal,
        )
    }

    /**
     * Builds a single redacted [AgentComponent] from a node returned by
     * [crow.ui.SemanticWindow.nodeById] without walking the full window tree (used by `waitUntil`
     * condition evaluation).
     */
    fun buildSingle(node: SemanticNode): AgentComponent? {
        if (node.isAgentHidden || node.id < 0) return null
        val kind = classifyKind(node) ?: return null
        return buildComponent(node, kind, row = null, section = null)
    }

    fun paginate(components: List<AgentComponent>, from: Int): AgentSnapshot {
        val start = from.coerceAtLeast(0)
        if (start >= components.size) {
            return AgentSnapshot(
                source = AgentSnapshot.SOURCE_SCREEN,
                components = emptyList(),
                more = null,
                total = components.size,
            )
        }
        val end = minOf(components.size, start + AgentSnapshot.PAGE_SIZE)
        val page = components.subList(start, end)
        val nextMore = if (end < components.size) end else null
        return AgentSnapshot(
            source = AgentSnapshot.SOURCE_SCREEN,
            components = page,
            more = nextMore,
            total = components.size,
        )
    }

    private fun indexAll(node: SemanticNode, out: HashMap<Int, SemanticNode>) {
        if (node.isAgentHidden) return
        if (node.id >= 0) out[node.id] = node
        for (c in node.children) indexAll(c, out)
    }

    private fun findHasActiveModal(node: SemanticNode): Boolean {
        if (node.isAgentHidden) return false
        if (node.nodeKind == SemanticNodeKind.OverlayEntry && node.isModalPane && !node.isInert) {
            return true
        }
        for (c in node.children) {
            if (findHasActiveModal(c)) return true
        }
        return false
    }

    private fun walk(
        node: SemanticNode,
        hasActiveModal: Boolean,
        currentSection: String?,
        currentRow: String?,
        ancestorIds: Set<Int>,
        outRecords: MutableList<ComponentRecord>,
        outByRef: MutableMap<String, ComponentRecord>,
    ) {
        if (node.isAgentHidden) return
        if (node.nodeKind == SemanticNodeKind.Root) {
            var runningSection = currentSection
            for (child in node.children) {
                if (child.isHeading && !child.isAgentHidden && !child.isAgentSecret && !child.isInert) {
                    val headingText = nonSecretLabel(child)
                    if (!headingText.isNullOrBlank()) runningSection = headingText
                }
                walk(
                    node = child,
                    hasActiveModal = hasActiveModal,
                    currentSection = runningSection,
                    currentRow = currentRow,
                    ancestorIds = ancestorIds,
                    outRecords = outRecords,
                    outByRef = outByRef,
                )
            }
            return
        }

        // While a modal pane is open, inert nodes beneath it are omitted from the active snapshot.
        if (hasActiveModal && node.isInert) return
        // Even without a modal, inert exiting overlays are omitted.
        if (node.isInert) return

        val nextSection =
            when {
                node.nodeKind == SemanticNodeKind.OverlayEntry && !node.isAgentSecret ->
                    node.paneTitle ?: findFirstHeadingText(node) ?: currentSection
                node.isHeading && !node.isAgentSecret ->
                    nonSecretLabel(node) ?: currentSection
                else -> currentSection
            }

        val isRowContainer =
            (node.collectionRow >= 0 || node.collectionColumn >= 0) &&
                node.role != Role.Tab &&
                node.nodeKind != SemanticNodeKind.OverlayEntry
        val nextRow =
            if (isRowContainer) {
                collectNonSecretRowText(node) ?: currentRow
            } else {
                currentRow
            }

        val kind = classifyKind(node)
        val nextAncestors =
            if (node.id >= 0) ancestorIds + node.id else ancestorIds

        if (kind != null && node.id >= 0) {
            val component = buildComponent(node, kind, currentRow, currentSection)
            val descendants = collectDescendantIds(node)
            val rec =
                ComponentRecord(
                    component = component,
                    rawNode = node,
                    ancestorIds = ancestorIds,
                    descendantIds = descendants,
                )
            outRecords += rec
            outByRef[component.ref] = rec
        }

        // Recurse into children, updating running section from non-interactive headings.
        var runningSection = nextSection
        for (child in node.children) {
            if (child.isAgentHidden || child.isInert) continue
            if (child.isHeading && !child.isAgentSecret && classifyKind(child) == null) {
                val headingText = nonSecretLabel(child)
                if (!headingText.isNullOrBlank()) runningSection = headingText
            }
            walk(
                node = child,
                hasActiveModal = hasActiveModal,
                currentSection = runningSection,
                currentRow = nextRow,
                ancestorIds = nextAncestors,
                outRecords = outRecords,
                outByRef = outByRef,
            )
        }
    }

    /**
     * Maps a [SemanticNode] to its frozen [AgentKind], or `null` for plain non-actionable text and
     * structural wrappers (AGENT-BRIDGE.md §3).
     */
    internal fun classifyKind(node: SemanticNode): AgentKind? {
        if (node.nodeKind == SemanticNodeKind.NativeView) return AgentKind.NativeView
        if (node.nodeKind == SemanticNodeKind.TextField) return AgentKind.TextField
        if (node.nodeKind == SemanticNodeKind.OverlayEntry) {
            return when (node.paneKind) {
                PaneKind.Dialog -> AgentKind.Dialog
                PaneKind.Sheet -> AgentKind.Sheet
                PaneKind.Menu -> AgentKind.Menu
                PaneKind.Popup -> if (node.paneTitle != null || node.isModalPane) AgentKind.Dialog else null
                null -> if (node.isModalPane || node.paneTitle != null) AgentKind.Dialog else null
            }
        }
        when (node.role) {
            Role.Link -> return AgentKind.Link
            Role.Switch -> return AgentKind.Switch
            Role.Checkbox -> return AgentKind.Checkbox
            Role.RadioButton -> return AgentKind.Radio
            Role.RangeSlider -> return AgentKind.RangeSlider
            Role.Slider -> return AgentKind.Slider
            Role.Tab -> return AgentKind.Tab
            Role.TabList -> return AgentKind.TabList
            Role.RadioGroup -> return AgentKind.RadioGroup
            Role.Pager -> return AgentKind.Pager
            Role.ProgressIndicator -> return AgentKind.Progress
        }
        if (node.nodeKind == SemanticNodeKind.LazyGrid) return AgentKind.Grid
        if (
            node.nodeKind == SemanticNodeKind.LazyList ||
                node.nodeKind == SemanticNodeKind.ScrollContainer
        ) {
            return AgentKind.List
        }
        // Disclosure: expandable control without hasPopup (a popup trigger stays Button).
        if (node.expanded != null && !node.hasPopup) {
            return AgentKind.Disclosure
        }
        if (node.role == Role.Button) return AgentKind.Button
        if (
            node.isClickable ||
                node.isLongClickable ||
                node.isDoubleClickable ||
                node.actions.isNotEmpty() ||
                node.isRangeAdjustable ||
                node.isRangeBoundsAdjustable
        ) {
            return AgentKind.Control
        }
        return null
    }

    private fun buildComponent(
        node: SemanticNode,
        kind: AgentKind,
        row: String?,
        section: String?,
    ): AgentComponent {
        val secret = node.isAgentSecret || node.isPassword
        val ref = "c${node.id}"

        // Label: never leaks secret text! On a secret TextField, explicit fieldLabel/contentDescription/hint
        // is safe (it's the field's name like "Password" or "API key", not its secret value).
        // On non-TextField secret nodes (e.g. OTP digit cells or recovery code text), text is redacted.
        val label: String? =
            when {
                node.nodeKind == SemanticNodeKind.TextField ->
                    node.fieldLabel ?: node.contentDescription ?: node.hintText
                node.nodeKind == SemanticNodeKind.OverlayEntry ->
                    if (secret) REDACTED_TEXT
                    else (node.paneTitle ?: findFirstHeadingText(node))
                secret -> node.fieldLabel ?: node.contentDescription ?: REDACTED_TEXT
                else -> node.fieldLabel ?: node.contentDescription ?: node.text
            }

        // Mutable node properties don't smart-cast: read each once.
        val rangeStart = node.rangeBoundsStart
        val rangeValue = node.rangeValue
        val pagerPage = node.pagerCurrentPage
        val stateDescription = node.stateDescription
        val value: AgentValue? =
            when {
                secret && node.nodeKind == SemanticNodeKind.TextField -> AgentValue.Text(REDACTED_TEXT)
                secret -> AgentValue.Text(REDACTED_TEXT)
                node.nodeKind == SemanticNodeKind.TextField -> AgentValue.Text(node.text ?: "")
                kind == AgentKind.RangeSlider && rangeStart != null ->
                    AgentValue.Number(rangeStart.toDouble())
                (kind == AgentKind.Slider || kind == AgentKind.Progress) && rangeValue != null ->
                    AgentValue.Number(rangeValue.toDouble())
                kind == AgentKind.Pager && pagerPage != null -> {
                    val lbl = node.pagerLabels?.getOrNull(pagerPage)
                    if (lbl != null) AgentValue.Text(lbl) else AgentValue.Number(pagerPage.toDouble())
                }
                kind == AgentKind.Dialog || kind == AgentKind.Sheet ->
                    collectDialogBodyText(node)?.let { AgentValue.Text(it) }
                stateDescription != null &&
                    kind != AgentKind.Disclosure &&
                    kind != AgentKind.Pager ->
                    AgentValue.Text(stateDescription)
                else -> null
            }

        val rangeEnd: Double? =
            if (!secret && kind == AgentKind.RangeSlider) node.rangeBoundsEnd?.toDouble() else null

        val min: Double? =
            when (kind) {
                AgentKind.RangeSlider -> node.rangeBoundsMin?.toDouble()
                AgentKind.Slider, AgentKind.Progress -> node.rangeMin?.toDouble()
                else -> null
            }
        val max: Double? =
            when (kind) {
                AgentKind.RangeSlider -> node.rangeBoundsMax?.toDouble()
                AgentKind.Slider, AgentKind.Progress -> node.rangeMax?.toDouble()
                else -> null
            }
        val step: Double? =
            when (kind) {
                AgentKind.RangeSlider -> node.rangeBoundsStep?.toDouble()
                AgentKind.Slider -> node.rangeStep?.toDouble()
                else -> null
            }

        val items: List<AgentItem> =
            if (secret) {
                emptyList()
            } else {
                collectItems(node, kind)
            }

        val visibleFirst = node.visibleFirstIndex
        val visibleLast = node.visibleLastIndex
        val visibleRange: IntRange? =
            if (visibleFirst != null && visibleLast != null) visibleFirst..visibleLast else null

        val actions = buildActionNames(node, kind)

        return AgentComponent(
            ref = ref,
            kind = kind,
            label = label,
            row = if (secret) null else row,
            section = if (secret) null else section,
            value = value,
            rangeEnd = rangeEnd,
            checked = if (secret) null else node.checked,
            selected = if (secret) null else if (kind == AgentKind.Tab || node.selected) node.selected else null,
            expanded = if (secret) null else node.expanded,
            hasPopup = node.hasPopup,
            error = if (secret) null else node.error,
            min = min,
            max = max,
            step = step,
            disabled = !node.isEnabled,
            offScreen = !node.isVisibleToUser,
            confirm = node.agentConfirmReason,
            secret = secret,
            items = items,
            count = node.collectionCount ?: node.pagerCount,
            visibleRange = visibleRange,
            nativeViewClass = node.nativeViewClass,
            actions = actions,
        )
    }

    private fun collectItems(node: SemanticNode, kind: AgentKind): List<AgentItem> =
        when (kind) {
            AgentKind.TabList -> {
                val out = ArrayList<AgentItem>()
                collectByRole(node, Role.Tab, out)
                out
            }
            AgentKind.RadioGroup -> {
                val out = ArrayList<AgentItem>()
                collectByRole(node, Role.RadioButton, out)
                out
            }
            AgentKind.Menu -> {
                val out = ArrayList<AgentItem>()
                collectMenuItems(node, out)
                out
            }
            AgentKind.Pager -> {
                val count = node.pagerCount ?: 0
                val current = node.pagerCurrentPage ?: 0
                val labels = node.pagerLabels
                List(count) { i ->
                    AgentItem(
                        value = i.toString(),
                        label = labels?.getOrNull(i) ?: "Page ${i + 1}",
                        selected = i == current,
                    )
                }
            }
            else -> emptyList()
        }

    private fun collectByRole(parent: SemanticNode, targetRole: Int, out: MutableList<AgentItem>) {
        for (c in parent.children) {
            if (c.isAgentHidden || c.isInert) continue
            if (c.role == targetRole) {
                val lbl = if (c.isAgentSecret) REDACTED_TEXT else (nonSecretLabel(c) ?: "")
                val sel = if (targetRole == Role.RadioButton) c.checked == true || c.selected else c.selected
                out += AgentItem(value = lbl, label = lbl, selected = sel)
            } else {
                collectByRole(c, targetRole, out)
            }
        }
    }

    private fun collectMenuItems(parent: SemanticNode, out: MutableList<AgentItem>) {
        for (c in parent.children) {
            if (c.isAgentHidden || c.isInert) continue
            if (c.isClickable && c.nodeKind != SemanticNodeKind.OverlayEntry) {
                val lbl = if (c.isAgentSecret) REDACTED_TEXT else (nonSecretLabel(c) ?: "")
                if (lbl.isNotEmpty()) {
                    out += AgentItem(value = lbl, label = lbl, selected = c.selected || c.checked == true)
                }
            } else {
                collectMenuItems(c, out)
            }
        }
    }

    private fun buildActionNames(node: SemanticNode, kind: AgentKind): List<String> {
        val list = ArrayList<String>(4)
        if (node.isClickable && node.nodeKind != SemanticNodeKind.TextField) list += "press"
        if (node.isLongClickable && node.nodeKind != SemanticNodeKind.TextField) list += "longPress"
        if (node.isDoubleClickable) list += "doublePress"
        if (node.checked != null) list += "setChecked"
        if (node.nodeKind == SemanticNodeKind.TextField) list += "setText"
        if (node.isRangeAdjustable) list += "setNumber"
        if (node.isRangeBoundsAdjustable) list += "setRange"
        if (kind == AgentKind.TabList || kind == AgentKind.RadioGroup || kind == AgentKind.Menu || (kind == AgentKind.Pager && node.canSelectPage)) {
            list += "select"
        }
        if (node.isScrollable) list += "scrollTo"
        for (a in node.actions) {
            when {
                a.id == ACTION_EXPAND_ID -> if ("expand" !in list) list += "expand"
                a.id == ACTION_COLLAPSE_ID -> if ("collapse" !in list) list += "collapse"
                a.id == ACTION_DISMISS_ID -> if ("dismiss" !in list) list += "dismiss"
                a.isCustom && !a.label.isNullOrBlank() -> list += "perform:${a.label}"
            }
        }
        return list
    }

    private fun nonSecretLabel(node: SemanticNode): String? {
        if (node.isAgentSecret || node.isPassword || node.isAgentHidden) return null
        return node.fieldLabel ?: node.contentDescription ?: node.text
    }

    private fun findFirstHeadingText(node: SemanticNode): String? {
        for (c in node.children) {
            if (c.isAgentHidden || c.isAgentSecret || c.isInert) continue
            if (c.isHeading) {
                nonSecretLabel(c)?.let { return it }
            }
            findFirstHeadingText(c)?.let { return it }
        }
        return null
    }

    private fun collectNonSecretRowText(rowNode: SemanticNode): String? {
        val parts = ArrayList<String>(3)
        fun collect(n: SemanticNode) {
            if (n.isAgentHidden || n.isAgentSecret || n.isPassword || n.isInert) return
            val text = n.text
            if (n.nodeKind == SemanticNodeKind.Text && !text.isNullOrBlank()) {
                parts += text
            } else if (n.children.isEmpty() && n.nodeKind != SemanticNodeKind.TextField) {
                val t = n.text ?: n.contentDescription
                if (!t.isNullOrBlank()) parts += t
            }
            for (c in n.children) collect(c)
        }
        collect(rowNode)
        return if (parts.isEmpty()) null else parts.distinct().joinToString(" · ")
    }

    private fun collectDialogBodyText(paneNode: SemanticNode): String? {
        val parts = ArrayList<String>(2)
        fun collect(n: SemanticNode) {
            if (n.isAgentHidden || n.isAgentSecret || n.isInert) return
            val text = n.text
            if (n.nodeKind == SemanticNodeKind.Text && !text.isNullOrBlank()) {
                parts += text
            }
            for (c in n.children) {
                if (classifyKind(c) == null || c.nodeKind == SemanticNodeKind.Container) {
                    collect(c)
                }
            }
        }
        collect(paneNode)
        return if (parts.isEmpty()) null else parts.joinToString("\n")
    }

    private fun collectDescendantIds(node: SemanticNode): Set<Int> {
        val set = HashSet<Int>()
        fun walkIds(n: SemanticNode) {
            if (n.isAgentHidden) return
            if (n.id >= 0) set += n.id
            for (c in n.children) walkIds(c)
        }
        for (c in node.children) walkIds(c)
        return set
    }
}
