package crow.ui.node

import crow.ui.node.LNode.Companion.F_CLEAR_SEMANTICS
import crow.ui.node.LNode.Companion.F_HEADING
import crow.ui.node.LNode.Companion.F_MERGE_DESCENDANTS
import crow.ui.node.LNode.Companion.NOT_EXPANDABLE
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// What a node tells accessibility services and agents. The state is cold and lives in `NodeExt`.

/** Next monotonic virtual view ID for accessibility (assigned lazily, starting at 1). */
private var nextAccessibilityId = 1

/**
 * Custom action label for [onLongClick][LNode.onLongClick] in accessibility services, or null for
 * the platform default.
 */
internal var LNode.longClickLabel: String?
    get() = extOrNull?.longClickLabel
    set(value) {
        if (value == longClickLabel) return
        ext().longClickLabel = value
        notifyAccessibilityChange()
    }

/**
 * Custom action label for [onClick][LNode.onClick] in accessibility services, or null for the
 * platform default.
 */
internal val LNode.clickLabel: String?
    get() = extOrNull?.clickLabel

/** Double-click handler, or null (set by `Modifier.combinedClickable`). */
internal val LNode.onDoubleClick: (() -> Unit)?
    get() = extOrNull?.onDoubleClick

/** Custom action label for [onDoubleClick] in accessibility services, or null for the default. */
internal val LNode.doubleClickLabel: String?
    get() = extOrNull?.doubleClickLabel

/**
 * Whether [onLongClick][LNode.onLongClick] also responds to touch long-presses (false for
 * semantics-only actions).
 */
internal val LNode.hasTouchLongClick: Boolean
    get() = extOrNull?.touchLongClick == true

/** Whether touch long-press triggers platform haptic feedback. */
internal val LNode.hapticOnLongClick: Boolean
    get() = extOrNull?.hapticOnLongClick != false

/**
 * Custom state text for accessibility services (`AccessibilityNodeInfo.stateDescription`), or null.
 */
internal var LNode.stateDescription: String?
    get() = extOrNull?.stateDescription
    set(value) {
        if (value == stateDescription) return
        ext().stateDescription = value
        notifyAccessibilityChange()
    }

/** Whether this node is marked as a section heading for accessibility navigation. */
internal var LNode.isHeading: Boolean
    get() = has(F_HEADING)
    set(value) {
        if (has(F_HEADING) == value) return
        set(F_HEADING, value)
        notifyAccessibilityChange()
    }

/** Accessibility live-region mode (`View.ACCESSIBILITY_LIVE_REGION_*`). */
internal var LNode.liveRegion: Int
    get() = extOrNull?.liveRegion ?: 0
    set(value) {
        if (value == liveRegion) return
        ext().liveRegion = value
        notifyAccessibilityChange()
    }

/**
 * Whether this non-clickable container merges its non-interactive descendants for accessibility.
 */
internal var LNode.mergeDescendants: Boolean
    get() = has(F_MERGE_DESCENDANTS)
    set(value) {
        if (has(F_MERGE_DESCENDANTS) == value) return
        set(F_MERGE_DESCENDANTS, value)
        notifyAccessibilityChange()
    }

/**
 * Whether `Modifier.clearAndSetSemantics` replaced this node's semantics and stopped child merging.
 */
internal var LNode.clearSemantics: Boolean
    get() = has(F_CLEAR_SEMANTICS)
    set(value) {
        if (has(F_CLEAR_SEMANTICS) == value) return
        set(F_CLEAR_SEMANTICS, value)
        notifyAccessibilityChange()
    }

/**
 * Whether this node and its subtree are hidden from accessibility services
 * (`SemanticsScope.hidden`).
 */
internal var LNode.isSemanticsHidden: Boolean
    get() = extOrNull?.semanticsHidden == true
    set(value) {
        if (isSemanticsHidden == value) return
        ext().semanticsHidden = value
        notifyAccessibilityChange()
    }

/** Stable virtual view ID for accessibility, or 0 if this node has never been exposed. */
internal fun LNode.accessibilityId(): Int = extOrNull?.accessibilityId ?: 0

/** Returns this node's stable accessibility virtual view ID, assigning one lazily on first use. */
internal fun LNode.ensureAccessibilityId(): Int {
    val e = ext()
    if (e.accessibilityId == 0) e.accessibilityId = nextAccessibilityId++
    return e.accessibilityId
}

internal fun LNode.notifyAccessibilityChange() {
    if (!isAccessibilityActive()) return
    hostOf(this)?.hostNotifyAccessibilityContentChanged()
}

/**
 * Makes [rangeInfo] adjustable by accessibility services: TalkBack's swipe up and down (or the
 * volume keys) step it by [step] (`ACTION_SCROLL_FORWARD`/`BACKWARD`), Switch Access and voice set
 * it (`ACTION_SET_PROGRESS`); [onSetValue] receives the new value, clamped to the range.
 * `Modifier.rangeSemantics(onSetValue = …)` sets it.
 */
internal fun LNode.setRangeAdjust(step: Float, onSetValue: ((Float) -> Unit)?) {
    if (onSetValue == null && extOrNull == null) return
    val e = ext()
    if (onSetValue != null && e.handlerOwner == null) e.handlerOwner = crow.signals.currentOwner()
    e.rangeStep = step
    e.rangeSetValue = onSetValue
}

internal val LNode.rangeSetValue: ((Float) -> Unit)?
    get() = extOrNull?.rangeSetValue

internal val LNode.rangeStep: Float
    get() = extOrNull?.rangeStep ?: 0f

/**
 * Clamps [raw] to this node's [rangeInfo] bounds and, when [rangeStep] > 0, snaps to the nearest
 * discrete stop so `ACTION_SET_PROGRESS` and agent `setNumber` always land on valid values even for
 * custom `Modifier.rangeSemantics` controls.
 */
internal fun LNode.clampAndSnapRangeValue(raw: Float): Float {
    val r = extOrNull?.rangeInfo ?: return raw
    if (r.size < 3) return raw
    val min = r[1]
    val max = r[2]
    if (max <= min) return min
    val clamped = if (raw.isNaN()) min else raw.coerceIn(min, max)
    val step = extOrNull?.rangeStep ?: 0f
    if (step <= 0f) return clamped
    val index = kotlin.math.round((clamped - min) / step)
    val snapped = (min + index * step).coerceIn(min, max)
    return if (kotlin.math.abs(snapped - max) <= step * 1e-4f) max else snapped
}

/**
 * Two-endpoint range info (`[currentStart, currentEnd, min, max]`) for
 * [ROLE_RANGE_SLIDER][LNode.ROLE_RANGE_SLIDER].
 */
internal var LNode.rangeBoundsInfo: FloatArray?
    get() = extOrNull?.rangeBoundsInfo
    set(value) {
        if (value == null && extOrNull == null) return
        val prev = extOrNull?.rangeBoundsInfo
        if (prev === value || (prev != null && value != null && prev.contentEquals(value))) return
        ext().rangeBoundsInfo = value
        notifyAccessibilityChange()
    }

internal fun LNode.setRangeBoundsAdjust(step: Float, onSetRange: ((Float, Float) -> Unit)?) {
    if (onSetRange == null && extOrNull == null) return
    val e = ext()
    if (onSetRange != null && e.handlerOwner == null) e.handlerOwner = crow.signals.currentOwner()
    e.rangeBoundsStep = step
    e.rangeSetBounds = onSetRange
}

internal val LNode.rangeBoundsStep: Float
    get() = extOrNull?.rangeBoundsStep ?: 0f

internal val LNode.rangeSetBounds: ((Float, Float) -> Unit)?
    get() = extOrNull?.rangeSetBounds

/**
 * Expanded state for disclosures and popup triggers ([NOT_EXPANDABLE][LNode.NOT_EXPANDABLE],
 * [COLLAPSED][LNode.COLLAPSED], [EXPANDED][LNode.EXPANDED]).
 */
internal var LNode.expanded: Int
    get() = extOrNull?.expanded ?: NOT_EXPANDABLE
    set(value) {
        if (value == expanded) return
        ext().expanded = value
        notifyAccessibilityChange()
    }

/** Whether activating this node opens a popup or menu (`AccessibilityNodeInfo.canOpenPopup`). */
internal var LNode.hasPopup: Boolean
    get() = extOrNull?.hasPopup ?: false
    set(value) {
        if (value == hasPopup) return
        ext().hasPopup = value
        notifyAccessibilityChange()
    }

/** Whether it anchors a menu: holding it opens the menu without waiting for the finger to lift. */
internal var LNode.opensMenu: Boolean
    get() = extOrNull?.opensMenu ?: false
    set(value) {
        if (value != opensMenu) ext().opensMenu = value
    }

/** Explicit field label attached via `SemanticsScope.label` (separate from placeholder). */
internal var LNode.fieldLabel: String?
    get() = extOrNull?.fieldLabel
    set(value) {
        if (value == fieldLabel) return
        ext().fieldLabel = value
        notifyAccessibilityChange()
    }

/** Explicit field validation error attached via `SemanticsScope.error`. */
internal var LNode.errorMessage: String?
    get() = extOrNull?.errorMessage
    set(value) {
        if (value == errorMessage) return
        ext().errorMessage = value
        notifyAccessibilityChange()
    }

/** Anchor whose plain text serves as this field's label (`SemanticsScope.labelFrom`). */
internal var LNode.labelAnchor: crow.ui.AnchorRef?
    get() = extOrNull?.labelAnchor
    set(value) {
        if (value === labelAnchor) return
        ext().labelAnchor = value
        notifyAccessibilityChange()
    }

/** Anchor whose plain text serves as this field's error message when [errorAnchorActive]. */
internal var LNode.errorAnchor: crow.ui.AnchorRef?
    get() = extOrNull?.errorAnchor
    set(value) {
        if (value === errorAnchor) return
        ext().errorAnchor = value
        notifyAccessibilityChange()
    }

internal var LNode.errorAnchorActive: Boolean
    get() = extOrNull?.errorAnchorActive ?: false
    set(value) {
        if (value == errorAnchorActive) return
        ext().errorAnchorActive = value
        notifyAccessibilityChange()
    }

/** Agent-only confirmation sentence (`SemanticsScope.agentConfirm`); never exposed to TalkBack. */
internal var LNode.agentConfirmReason: String?
    get() = extOrNull?.agentConfirmReason
    set(value) {
        if (value == agentConfirmReason) return
        ext().agentConfirmReason = value
        notifyAccessibilityChange()
    }

/** Agent-only secret mark (`SemanticsScope.agentSecret`); never exposed to TalkBack. */
internal var LNode.isAgentSecret: Boolean
    get() = extOrNull?.agentSecret ?: false
    set(value) {
        if (value == isAgentSecret) return
        ext().agentSecret = value
        notifyAccessibilityChange()
    }

/** Agent-only hidden mark (`SemanticsScope.agentHidden`); never exposed to TalkBack. */
internal var LNode.isAgentHidden: Boolean
    get() = extOrNull?.agentHidden ?: false
    set(value) {
        if (value == isAgentHidden) return
        ext().agentHidden = value
        notifyAccessibilityChange()
    }

internal var LNode.pagerCount: Int
    get() = extOrNull?.pagerCount ?: -1
    set(value) {
        if (value == pagerCount) return
        ext().pagerCount = value
        notifyAccessibilityChange()
    }

internal var LNode.pagerCurrentPage: Int
    get() = extOrNull?.pagerCurrentPage ?: 0
    set(value) {
        if (value == pagerCurrentPage) return
        ext().pagerCurrentPage = value
        notifyAccessibilityChange()
    }

internal var LNode.pagerLabelProvider: ((Int) -> String)?
    get() = extOrNull?.pagerLabelProvider
    set(value) {
        if (value == null && extOrNull == null) return
        ext().pagerLabelProvider = value
    }

internal var LNode.pagerSelectPage: ((Int) -> Boolean)?
    get() = extOrNull?.pagerSelectPage
    set(value) {
        if (value == null && extOrNull == null) return
        val e = ext()
        if (value != null && e.handlerOwner == null) e.handlerOwner = crow.signals.currentOwner()
        e.pagerSelectPage = value
    }

/**
 * Actions offered to accessibility services beyond click and long click (`SemanticsScope.action`).
 */
internal val LNode.semanticsActions: List<SemanticsAction>?
    get() = extOrNull?.semanticsActions

internal fun LNode.addSemanticsActions(actions: List<SemanticsAction>) {
    replaceSemanticsActions(emptyList(), actions)
}

/**
 * Swaps [previous] (what an earlier call returned) for [next] among this node's actions and returns
 * [next] as stored, for actions that change with content (an [crow.ui.AnnotatedText]'s links). Must
 * first be called at mount, so the handlers run under the node's owner.
 */
internal fun LNode.replaceSemanticsActions(
    previous: List<SemanticsAction>,
    next: List<SemanticsAction>,
): List<SemanticsAction> {
    val e = ext()
    if (e.handlerOwner == null) e.handlerOwner = crow.signals.currentOwner()
    val list =
        e.semanticsActions ?: ArrayList<SemanticsAction>(next.size).also { e.semanticsActions = it }
    if (previous.isNotEmpty()) list.removeAll { a -> previous.any { it === a } }
    val stored = ArrayList<SemanticsAction>(next.size)
    for (a in next) {
        // Custom actions get ids per node (services address them by id within this node), past
        // every custom id in use: counting them would collide once some were removed.
        val s =
            if (a.id == SemanticsAction.CUSTOM) {
                a.withId(
                    maxOf(
                        SemanticsAction.CUSTOM_BASE - 1,
                        list.maxOfOrNull { if (it.isCustom) it.id else 0 } ?: 0,
                    ) + 1
                )
            } else {
                a
            }
        list += s
        stored += s
    }
    if (previous.isNotEmpty() || next.isNotEmpty()) notifyAccessibilityChange()
    return stored
}

/**
 * An accessibility action on a node beyond click and long click (`SemanticsScope.action`, `expand`,
 * `collapse`, `dismiss`): a standard action's id, or a custom one's (assigned per node).
 */
internal class SemanticsAction(
    val id: Int,
    val label: String?,
    val available: (() -> Boolean)?,
    val perform: () -> Boolean,
) {
    val isCustom: Boolean
        get() = id == CUSTOM || id >= CUSTOM_BASE

    /** Whether it's offered now. */
    fun isAvailable(): Boolean = available?.invoke() ?: true

    fun withId(newId: Int): SemanticsAction = SemanticsAction(newId, label, available, perform)

    companion object {
        /** A custom action not yet given its id. */
        const val CUSTOM: Int = -1

        /**
         * Custom actions' ids: clear of the standard actions' bits and of `android.R.id` actions.
         */
        const val CUSTOM_BASE: Int = 0x01000000
    }
}
