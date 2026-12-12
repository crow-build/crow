package crow.ui.node

import crow.motion.Spring
import crow.signals.IntBindable
import kotlin.jvm.JvmField
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A node in Crow UI's render tree (RFC §8.1).
 *
 * Built-in modifiers are stored as plain fields on the node ("intrinsic modifiers", RFC §6.4)
 * rather than a chain of wrapper objects; generated code and modifiers write them directly. Hot
 * layout/draw fields live directly on the node, booleans are packed into a private `flags`
 * bitfield, and colder state (host reference, click/focus handlers, scroll offsets, layer and chunk
 * recordings, order-dependent layout chain, borders, elevation, animations) lives in a lazily
 * allocated `NodeExt`.
 *
 * All dimensions, offsets, and radii are in pixels unless noted otherwise. All public members are
 * main-thread only.
 *
 * @param kind Container or leaf kind: [BOX], [ROW], [COLUMN], [SCROLL], [HSCROLL], [TEXT], [LAZY],
 *   [IMAGE], or [TEXT_FIELD].
 */
public open class LNode(@JvmField public val kind: Int) : IntBindable {
    /** Parent in the render tree, or `null` for the root or an unattached node. */
    public var parent: LNode? = null
        internal set

    internal var children: ArrayList<LNode>? = null

    /**
     * Glass surfaces in this subtree, this node included. A glass backdrop draws a subtree that has
     * none by reference (its layer), and replays one that has some itself, so the glass in it can
     * be drawn as frost there (one level of glass) without that frost reaching its layer.
     */
    internal var glassBelow: Int = 0
        private set

    private fun addGlassBelow(delta: Int) {
        if (delta == 0) return
        var n: LNode? = this
        while (n != null) {
            n.glassBelow += delta
            n = n.parent
        }
    }

    private var flags: Int = F_LAYOUT_DIRTY or F_NEEDS_PLACE
    private var ext: NodeExt? = null
    internal val extOrNull: NodeExt?
        get() = ext

    // Intrinsic modifiers.
    /**
     * Requested width in pixels, or [WRAP] / [FILL]. Set at mount time (mutating directly does not
     * invalidate layout).
     */
    @JvmField public var width: Int = WRAP

    /**
     * Requested height in pixels, or [WRAP] / [FILL]. Set at mount time (mutating directly does not
     * invalidate layout).
     */
    @JvmField public var height: Int = WRAP

    /**
     * Proportional share of remaining main-axis space in a [ROW] or [COLUMN]; `0f` means
     * unweighted.
     */
    @JvmField public var weight: Float = 0f

    /** Left inner padding in pixels on the flat fast path (before promotion to a layout chain). */
    @JvmField public var paddingLeft: Int = 0

    /** Top inner padding in pixels on the flat fast path (before promotion to a layout chain). */
    @JvmField public var paddingTop: Int = 0

    /** Right inner padding in pixels on the flat fast path (before promotion to a layout chain). */
    @JvmField public var paddingRight: Int = 0

    /**
     * Bottom inner padding in pixels on the flat fast path (before promotion to a layout chain).
     */
    @JvmField public var paddingBottom: Int = 0

    /**
     * ARGB background color; `0` means none. Use [setBackgroundColor] after mount to invalidate
     * draw.
     */
    @JvmField public var background: Int = 0

    /** Shape of the background fill: [SHAPE_RECT], [SHAPE_CIRCLE], or [SHAPE_ROUNDED]. */
    @JvmField public var backgroundShape: Int = SHAPE_RECT

    /**
     * How a container aligns its children on its alignment axis(es):
     * - [BOX]: one of the 9 `ALIGN_*` constants (defaults to [ALIGN_TOP_START]).
     * - [ROW]: vertical alignment ([ALIGN_TOP_START] = top, [ALIGN_CENTER] = center,
     *   [ALIGN_BOTTOM_START] = bottom; defaults to [ALIGN_TOP_START], matching Compose).
     * - [COLUMN]: horizontal alignment ([ALIGN_TOP_START] = start, [ALIGN_CENTER] = center,
     *   [ALIGN_TOP_END] = end; defaults to [ALIGN_TOP_START]).
     */
    @JvmField public var contentAlignment: Int = ALIGN_TOP_START

    // Layout results, relative to the parent.
    /** Placed X coordinate in pixels relative to [parent], written during placement. */
    @JvmField public var x: Int = 0

    /** Placed Y coordinate in pixels relative to [parent], written during placement. */
    @JvmField public var y: Int = 0

    /** Measured outer width in pixels (including margins and padding), written during layout. */
    @JvmField public var measuredWidth: Int = 0

    /** Measured outer height in pixels (including margins and padding), written during layout. */
    @JvmField public var measuredHeight: Int = 0
    @JvmField internal var contentWidth: Int = 0
    @JvmField internal var contentHeight: Int = 0

    // Measure cache: constraints of the last measure.
    private var lastMaxWidth = -1
    private var lastMaxHeight = -1

    /** True until the first measure. */
    internal val neverMeasured: Boolean
        get() = lastMaxWidth == -1

    /** Position among the parent's children (locates draw chunks). */
    internal var indexInParent: Int = 0

    internal fun ext(): NodeExt = ext ?: NodeExt().also { ext = it }

    /**
     * The window insets this node's modifiers pad it by, as a `WindowInsetsType` mask, so inset
     * paddings further down the tree leave them out.
     */
    internal var paddedInsets: Int
        get() = ext?.paddedInsets ?: 0
        set(value) {
            ext().paddedInsets = value
        }

    internal fun has(flag: Int) = flags and flag != 0

    internal fun set(flag: Int, on: Boolean) {
        flags = if (on) flags or flag else flags and flag.inv()
    }

    internal var host: PlatformHost?
        get() = ext?.host
        set(value) {
            if (value != null || ext != null) ext().host = value
        }

    /** Click handler, or null. */
    public val onClick: (() -> Unit)?
        get() = ext?.onClick

    /** Long-click handler, or null. Exposed to accessibility services as `ACTION_LONG_CLICK`. */
    public var onLongClick: (() -> Unit)?
        get() = ext?.onLongClick
        set(value) {
            if (value == null && ext == null) return
            if (ext?.onLongClick === value) return
            val e = ext()
            e.onLongClick = value
            if (value != null && e.handlerOwner == null)
                e.handlerOwner = crow.signals.currentOwner()
            notifyAccessibilityChange()
        }

    /**
     * Custom action label for [onLongClick] in accessibility services, or null for the platform
     * default.
     */
    internal var longClickLabel: String?
        get() = ext?.longClickLabel
        set(value) {
            if (value == longClickLabel) return
            ext().longClickLabel = value
            notifyAccessibilityChange()
        }

    /**
     * Custom action label for [onClick] in accessibility services, or null for the platform
     * default.
     */
    internal val clickLabel: String?
        get() = ext?.clickLabel

    /** Double-click handler, or null (set by `Modifier.combinedClickable`). */
    internal val onDoubleClick: (() -> Unit)?
        get() = ext?.onDoubleClick

    /**
     * Custom action label for [onDoubleClick] in accessibility services, or null for the default.
     */
    internal val doubleClickLabel: String?
        get() = ext?.doubleClickLabel

    /**
     * Whether [onLongClick] also responds to touch long-presses (false for semantics-only actions).
     */
    internal val hasTouchLongClick: Boolean
        get() = ext?.touchLongClick == true

    /** Whether touch long-press triggers platform haptic feedback. */
    internal val hapticOnLongClick: Boolean
        get() = ext?.hapticOnLongClick != false

    /** Accessibility label for images or non-text controls, or null when decorative. */
    public var contentDescription: String?
        get() = ext?.contentDescription
        set(value) {
            if (value == contentDescription) return
            ext().contentDescription = value
            notifyAccessibilityChange()
        }

    /**
     * Custom state text for accessibility services (`AccessibilityNodeInfo.stateDescription`), or
     * null.
     */
    internal var stateDescription: String?
        get() = ext?.stateDescription
        set(value) {
            if (value == stateDescription) return
            ext().stateDescription = value
            notifyAccessibilityChange()
        }

    /** Whether this node is marked as a section heading for accessibility navigation. */
    internal var isHeading: Boolean
        get() = has(F_HEADING)
        set(value) {
            if (has(F_HEADING) == value) return
            set(F_HEADING, value)
            notifyAccessibilityChange()
        }

    /** Accessibility live-region mode (`View.ACCESSIBILITY_LIVE_REGION_*`). */
    internal var liveRegion: Int
        get() = ext?.liveRegion ?: 0
        set(value) {
            if (value == liveRegion) return
            ext().liveRegion = value
            notifyAccessibilityChange()
        }

    /**
     * Whether this non-clickable container merges its non-interactive descendants for
     * accessibility.
     */
    internal var mergeDescendants: Boolean
        get() = has(F_MERGE_DESCENDANTS)
        set(value) {
            if (has(F_MERGE_DESCENDANTS) == value) return
            set(F_MERGE_DESCENDANTS, value)
            notifyAccessibilityChange()
        }

    /**
     * Whether `Modifier.clearAndSetSemantics` replaced this node's semantics and stopped child
     * merging.
     */
    internal var clearSemantics: Boolean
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
    internal var isSemanticsHidden: Boolean
        get() = ext?.semanticsHidden == true
        set(value) {
            if (isSemanticsHidden == value) return
            ext().semanticsHidden = value
            notifyAccessibilityChange()
        }

    /**
     * Minimum interactive touch target size in px (0 = no expansion;
     * `Modifier.minimumTouchTarget`).
     */
    internal val minTouchTargetPx: Int
        get() = ext?.minTouchTargetPx ?: 0

    internal fun setMinTouchTarget(px: Int) {
        if (px <= 0) return
        val e = ext()
        if (px > e.minTouchTargetPx) {
            e.minTouchTargetPx = px
            markSubtreeHasTouchExpansion()
            notifyAccessibilityChange()
        }
    }

    private fun markSubtreeHasTouchExpansion() {
        var n: LNode? = this
        while (n != null) {
            val ne = n.ext()
            if (ne.subtreeTouchExpansion) break
            ne.subtreeTouchExpansion = true
            n = n.parent
        }
    }

    /**
     * Whether this node can receive input focus via [FocusManager] (set by [setFocusable] or
     * [clickable], suppressed while disabled).
     */
    public val focusable: Boolean
        get() = has(F_FOCUSABLE) && isEnabled

    /**
     * Explicit disabled flag for accessibility; unstyled components also expose disabled state
     * through their attached [crow.style.Interaction] ([isEnabled] combines both).
     */
    internal var isDisabled: Boolean
        get() = has(F_DISABLED)
        set(value) {
            if (has(F_DISABLED) == value) return
            set(F_DISABLED, value)
            if (value) hostOf(this)?.hostFocus?.release(this)
            notifyAccessibilityChange()
        }

    /**
     * Whether this node is enabled for interaction and accessibility services: combines the node's
     * disabled flag with an untracked peek of any attached [crow.style.Interaction.DISABLED] state
     * so accessibility providers and headless tests observe the same enabled status.
     */
    public val isEnabled: Boolean
        get() = !has(F_DISABLED) && ext?.interaction?.peek(crow.style.Interaction.DISABLED) != true

    /**
     * Follows a live [crow.style.Interaction.DISABLED] change: [isEnabled] and [focusable] already
     * read the interaction, so this only drops focus when disabled and tells TalkBack. It never
     * writes the explicit [isDisabled] flag, so an explicit disable can't be undone by an
     * interaction.
     */
    internal fun onInteractionDisabledChanged(disabled: Boolean) {
        if (disabled) hostOf(this)?.hostFocus?.release(this)
        notifyAccessibilityChange()
    }

    /**
     * Links this node to its unstyled component's [interaction] so accessibility and focus follow
     * disabled state.
     */
    internal fun setInteraction(interaction: crow.style.Interaction) {
        val e = ext()
        val prev = e.interaction
        if (prev === interaction) return
        prev?.detachAccessibilityNode(this)
        e.interaction = interaction
        interaction.attachAccessibilityNode(this)
        if (crow.signals.currentOwner() != null) {
            crow.signals.onCleanup { interaction.detachAccessibilityNode(this) }
        }
    }

    /** Stable virtual view ID for accessibility, or 0 if this node has never been exposed. */
    internal fun accessibilityId(): Int = ext?.accessibilityId ?: 0

    /**
     * Returns this node's stable accessibility virtual view ID, assigning one lazily on first use.
     */
    internal fun ensureAccessibilityId(): Int {
        val e = ext()
        if (e.accessibilityId == 0) e.accessibilityId = nextAccessibilityId++
        return e.accessibilityId
    }

    internal fun notifyAccessibilityChange() {
        if (!isAccessibilityActive()) return
        hostOf(this)?.hostNotifyAccessibilityContentChanged()
    }

    /**
     * Accessibility semantics role (`ROLE_*` constant, default [ROLE_NONE]); notifies active
     * accessibility services on change.
     */
    public var role: Int
        get() = ext?.role ?: ROLE_NONE
        set(value) {
            if (value == role) return
            ext().role = value
            notifyAccessibilityChange()
        }

    /**
     * Semantic selection (a tab, a chip, a navigation item), which accessibility services announce
     * as "selected": separate from [checked] ("checked" for checkboxes and switches).
     */
    public var selected: Boolean
        get() = ext?.selected ?: false
        set(value) {
            if (value == selected) return
            ext().selected = value
            notifyAccessibilityChange()
        }

    /**
     * A value in a range (progress, a slider): `[current, min, max]`, or null. Accessibility
     * services announce it as a percentage.
     */
    public var rangeInfo: FloatArray?
        get() = ext?.rangeInfo
        set(value) {
            if (value == null && ext == null) return
            val prev = ext?.rangeInfo
            if (prev === value || (prev != null && value != null && prev.contentEquals(value)))
                return
            ext().rangeInfo = value
            notifyAccessibilityChange()
        }

    /**
     * Makes [rangeInfo] adjustable by accessibility services: TalkBack's swipe up and down (or the
     * volume keys) step it by [step] (`ACTION_SCROLL_FORWARD`/`BACKWARD`), Switch Access and voice
     * set it (`ACTION_SET_PROGRESS`); [onSetValue] receives the new value, clamped to the range.
     * `Modifier.rangeSemantics(onSetValue = …)` sets it.
     */
    internal fun setRangeAdjust(step: Float, onSetValue: ((Float) -> Unit)?) {
        if (onSetValue == null && ext == null) return
        val e = ext()
        if (onSetValue != null && e.handlerOwner == null)
            e.handlerOwner = crow.signals.currentOwner()
        e.rangeStep = step
        e.rangeSetValue = onSetValue
    }

    internal val rangeSetValue: ((Float) -> Unit)?
        get() = ext?.rangeSetValue

    internal val rangeStep: Float
        get() = ext?.rangeStep ?: 0f

    /**
     * Clamps [raw] to this node's [rangeInfo] bounds and, when [rangeStep] > 0, snaps to the
     * nearest discrete stop so `ACTION_SET_PROGRESS` and agent `setNumber` always land on valid
     * values even for custom `Modifier.rangeSemantics` controls.
     */
    internal fun clampAndSnapRangeValue(raw: Float): Float {
        val r = ext?.rangeInfo ?: return raw
        if (r.size < 3) return raw
        val min = r[1]
        val max = r[2]
        if (max <= min) return min
        val clamped = if (raw.isNaN()) min else raw.coerceIn(min, max)
        val step = ext?.rangeStep ?: 0f
        if (step <= 0f) return clamped
        val index = kotlin.math.round((clamped - min) / step)
        val snapped = (min + index * step).coerceIn(min, max)
        return if (kotlin.math.abs(snapped - max) <= step * 1e-4f) max else snapped
    }

    /**
     * Two-endpoint range info (`[currentStart, currentEnd, min, max]`) for [ROLE_RANGE_SLIDER].
     */
    internal var rangeBoundsInfo: FloatArray?
        get() = ext?.rangeBoundsInfo
        set(value) {
            if (value == null && ext == null) return
            val prev = ext?.rangeBoundsInfo
            if (prev === value || (prev != null && value != null && prev.contentEquals(value)))
                return
            ext().rangeBoundsInfo = value
            notifyAccessibilityChange()
        }

    internal fun setRangeBoundsAdjust(step: Float, onSetRange: ((Float, Float) -> Unit)?) {
        if (onSetRange == null && ext == null) return
        val e = ext()
        if (onSetRange != null && e.handlerOwner == null)
            e.handlerOwner = crow.signals.currentOwner()
        e.rangeBoundsStep = step
        e.rangeSetBounds = onSetRange
    }

    internal val rangeBoundsStep: Float
        get() = ext?.rangeBoundsStep ?: 0f

    internal val rangeSetBounds: ((Float, Float) -> Unit)?
        get() = ext?.rangeSetBounds

    /** Expanded state for disclosures and popup triggers ([NOT_EXPANDABLE], [COLLAPSED], [EXPANDED]). */
    internal var expanded: Int
        get() = ext?.expanded ?: NOT_EXPANDABLE
        set(value) {
            if (value == expanded) return
            ext().expanded = value
            notifyAccessibilityChange()
        }

    /** Whether activating this node opens a popup or menu (`AccessibilityNodeInfo.canOpenPopup`). */
    internal var hasPopup: Boolean
        get() = ext?.hasPopup ?: false
        set(value) {
            if (value == hasPopup) return
            ext().hasPopup = value
            notifyAccessibilityChange()
        }

    /** Explicit field label attached via `SemanticsScope.label` (separate from placeholder). */
    internal var fieldLabel: String?
        get() = ext?.fieldLabel
        set(value) {
            if (value == fieldLabel) return
            ext().fieldLabel = value
            notifyAccessibilityChange()
        }

    /** Explicit field validation error attached via `SemanticsScope.error`. */
    internal var errorMessage: String?
        get() = ext?.errorMessage
        set(value) {
            if (value == errorMessage) return
            ext().errorMessage = value
            notifyAccessibilityChange()
        }

    /** Anchor whose plain text serves as this field's label (`SemanticsScope.labelFrom`). */
    internal var labelAnchor: crow.ui.AnchorRef?
        get() = ext?.labelAnchor
        set(value) {
            if (value === labelAnchor) return
            ext().labelAnchor = value
            notifyAccessibilityChange()
        }

    /** Anchor whose plain text serves as this field's error message when [errorAnchorActive]. */
    internal var errorAnchor: crow.ui.AnchorRef?
        get() = ext?.errorAnchor
        set(value) {
            if (value === errorAnchor) return
            ext().errorAnchor = value
            notifyAccessibilityChange()
        }

    internal var errorAnchorActive: Boolean
        get() = ext?.errorAnchorActive ?: false
        set(value) {
            if (value == errorAnchorActive) return
            ext().errorAnchorActive = value
            notifyAccessibilityChange()
        }

    /** Agent-only confirmation sentence (`SemanticsScope.agentConfirm`); never exposed to TalkBack. */
    internal var agentConfirmReason: String?
        get() = ext?.agentConfirmReason
        set(value) {
            if (value == agentConfirmReason) return
            ext().agentConfirmReason = value
            notifyAccessibilityChange()
        }

    /** Agent-only secret mark (`SemanticsScope.agentSecret`); never exposed to TalkBack. */
    internal var isAgentSecret: Boolean
        get() = ext?.agentSecret ?: false
        set(value) {
            if (value == isAgentSecret) return
            ext().agentSecret = value
            notifyAccessibilityChange()
        }

    /** Agent-only hidden mark (`SemanticsScope.agentHidden`); never exposed to TalkBack. */
    internal var isAgentHidden: Boolean
        get() = ext?.agentHidden ?: false
        set(value) {
            if (value == isAgentHidden) return
            ext().agentHidden = value
            notifyAccessibilityChange()
        }

    /**
     * `true` when this node or any ancestor is marked `agentSecret()`, or this node is a password
     * [TextFieldNode]. Used by dev tools and the agent bridge to redact secret subtrees.
     */
    @crow.ui.CrowSemanticsSpi
    public fun isInSecretSubtree(): Boolean {
        var cur: LNode? = this
        while (cur != null) {
            if (cur.isAgentSecret) return true
            if (cur is TextFieldNode && cur.isPassword) return true
            cur = cur.parent
        }
        return false
    }

    /**
     * `true` when this node or any ancestor is marked `agentHidden()`. Used by dev tools and the
     * agent bridge to hide sensitive subtrees from agent inspection and text matching.
     */
    @crow.ui.CrowSemanticsSpi
    public fun isInHiddenSubtree(): Boolean {
        var cur: LNode? = this
        while (cur != null) {
            if (cur.isAgentHidden) return true
            cur = cur.parent
        }
        return false
    }

    internal var pagerCount: Int
        get() = ext?.pagerCount ?: -1
        set(value) {
            if (value == pagerCount) return
            ext().pagerCount = value
            notifyAccessibilityChange()
        }

    internal var pagerCurrentPage: Int
        get() = ext?.pagerCurrentPage ?: 0
        set(value) {
            if (value == pagerCurrentPage) return
            ext().pagerCurrentPage = value
            notifyAccessibilityChange()
        }

    internal var pagerLabelProvider: ((Int) -> String)?
        get() = ext?.pagerLabelProvider
        set(value) {
            if (value == null && ext == null) return
            ext().pagerLabelProvider = value
        }

    internal var pagerSelectPage: ((Int) -> Boolean)?
        get() = ext?.pagerSelectPage
        set(value) {
            if (value == null && ext == null) return
            val e = ext()
            if (value != null && e.handlerOwner == null) e.handlerOwner = crow.signals.currentOwner()
            e.pagerSelectPage = value
        }

    /**
     * Actions offered to accessibility services beyond click and long click
     * (`SemanticsScope.action`).
     */
    internal val semanticsActions: List<SemanticsAction>?
        get() = ext?.semanticsActions

    internal fun addSemanticsActions(actions: List<SemanticsAction>) {
        replaceSemanticsActions(emptyList(), actions)
    }

    /**
     * Swaps [previous] (what an earlier call returned) for [next] among this node's actions and
     * returns [next] as stored, for actions that change with content (an [crow.ui.AnnotatedText]'s
     * links). Must first be called at mount, so the handlers run under the node's owner.
     */
    internal fun replaceSemanticsActions(
        previous: List<SemanticsAction>,
        next: List<SemanticsAction>,
    ): List<SemanticsAction> {
        val e = ext()
        if (e.handlerOwner == null) e.handlerOwner = crow.signals.currentOwner()
        val list =
            e.semanticsActions
                ?: ArrayList<SemanticsAction>(next.size).also { e.semanticsActions = it }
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
     * Vertical scroll offset in px, for [SCROLL] nodes, within `0..maxScrollY`. A draw-phase
     * change.
     */
    public var scrollY: Int
        get() = ext?.scrollY ?: 0
        set(value) {
            val clamped = value.coerceIn(0, maxScrollY)
            if (clamped == scrollY) return
            ext().scrollY = clamped
            invalidateDraw()
            notifyScrollGlobalPositions()
            ext?.onScrollChange?.invoke(clamped, maxScrollY)
        }

    /**
     * How far a [SCROLL] node can scroll: its content's height beyond its own (known after
     * placement).
     */
    public val maxScrollY: Int
        get() = ext?.maxScrollY ?: 0

    /**
     * Horizontal scroll offset in px, for [HSCROLL] nodes, within `0..maxScrollX`. A draw-phase
     * change.
     */
    public var scrollX: Int
        get() = ext?.scrollX ?: 0
        set(value) {
            val clamped = value.coerceIn(0, maxScrollX)
            if (clamped == scrollX) return
            ext().scrollX = clamped
            invalidateDraw()
            notifyScrollGlobalPositions()
            ext?.onScrollChange?.invoke(clamped, maxScrollX)
        }

    /**
     * How far an [HSCROLL] node can scroll: its content's width beyond its own (known after
     * placement).
     */
    public val maxScrollX: Int
        get() = ext?.maxScrollX ?: 0

    /** Attaches scroll-state callbacks to this scroll container; null detaches. */
    internal fun setScrollStateHooks(
        onChange: ((value: Int, maxValue: Int) -> Unit)?,
        onTouchInterrupt: (() -> Boolean)?,
    ) {
        if (onChange != null || onTouchInterrupt != null || ext != null) {
            val e = ext()
            e.onScrollChange = onChange
            e.onScrollTouchInterrupt = onTouchInterrupt
        }
    }

    /** Stops an active host fling targeting this scroll node (used by programmatic scrolls). */
    internal fun cancelHostFling() {
        var r: LNode = this
        while (true) r = r.parent ?: break
        r.host?.hostCancelFling(this)
    }

    /**
     * Interrupts an in-flight programmatic scroll animation on this node; returns true if one was
     * running.
     */
    internal fun interruptScrollAnimation(): Boolean = ext?.onScrollTouchInterrupt?.invoke() == true

    /**
     * True when this plain container offsets its children vertically by [scrollY] (`SCROLL` or
     * `Modifier.verticalScroll`).
     */
    internal val offsetsChildrenY: Boolean
        get() = kind == SCROLL || has(F_SCROLL_VERTICAL)

    /**
     * True when this plain container offsets its children horizontally by [scrollX] (`HSCROLL` or
     * `Modifier.horizontalScroll`).
     */
    internal val offsetsChildrenX: Boolean
        get() = kind == HSCROLL || has(F_SCROLL_HORIZONTAL)

    /**
     * Signed horizontal scroll offset (in px) subtracted from child X coordinates during drawing,
     * hit-testing, accessibility, anchors, and `positionInRoot` (`visualX = c.x -
     * childScrollOffsetX`).
     *
     * In LTR, positive [scrollX] shifts content leftward (`+scrollX`). In RTL, content is placed
     * anchored to the right edge at `scrollX == 0`, so positive [scrollX] shifts content rightward
     * (`-scrollX`).
     */
    internal val childScrollOffsetX: Int
        get() = if (!offsetsChildrenX) 0 else if (effectiveRtl()) -scrollX else scrollX

    /**
     * Physical scroll direction (`+1` right/down, `-1` left/up) that corresponds to logical "scroll
     * forward" (toward later content/items) for accessibility services such as TalkBack.
     */
    internal open fun logicalForwardScrollDirection(): Int =
        if (offsetsChildrenX && effectiveRtl()) -1 else 1

    /**
     * Enables scrolling on any container node (`Modifier.verticalScroll` /
     * `Modifier.horizontalScroll`).
     */
    internal fun enableScroll(horizontal: Boolean, enabled: Boolean) {
        if (horizontal) set(F_SCROLL_HORIZONTAL, true) else set(F_SCROLL_VERTICAL, true)
        set(F_SCROLL_DISABLED, !enabled)
        invalidateLayout()
    }

    /**
     * Whether this scrollable node scrolls along the horizontal axis (true) or the vertical axis
     * (false).
     */
    public open val scrollsHorizontally: Boolean
        get() = offsetsChildrenX

    /**
     * Scrolls by [dy] px along this node's physical scroll axis (`> 0` right/down, `< 0` left/up),
     * within bounds. Returns how much it moved.
     */
    public open fun scrollBy(dy: Int): Int {
        if (scrollsHorizontally) {
            val before = scrollX
            if (effectiveRtl()) {
                scrollX = before - dy
                return before - scrollX
            }
            scrollX = before + dy
            return scrollX - before
        }
        val before = scrollY
        scrollY = before + dy
        return scrollY - before
    }

    /**
     * How far this scroll container has scrolled from its start, px: exact for plain scroll
     * containers; lazy lists are exact while their first item is placed and report a large value
     * past it (see LazyListNode). What scroll choreography reads each frame.
     */
    internal open fun scrollOffsetFromStart(): Int =
        when {
            offsetsChildrenY -> scrollY
            offsetsChildrenX -> scrollX
            else -> 0
        }

    /**
     * Whether this node can scroll further in physical [direction] (`> 0` right/down, `< 0`
     * left/up).
     */
    public open fun canScroll(direction: Int): Boolean {
        if (has(F_SCROLL_DISABLED)) return false
        return when {
            offsetsChildrenY -> if (direction > 0) scrollY < maxScrollY else scrollY > 0
            offsetsChildrenX -> {
                val towardEnd = if (effectiveRtl()) direction < 0 else direction > 0
                if (towardEnd) scrollX < maxScrollX else scrollX > 0
            }
            else -> false
        }
    }

    /**
     * The box a scroll container's children scroll within, in this node's coordinates, as `[left,
     * top, right, bottom]` into [out]: inside the margins, or (with a layout chain) the stage after
     * the last size, so `size(…).padding(…)` scrolls inside the padding as in Compose.
     */
    internal fun scrollViewport(out: IntArray) {
        val e = ext
        val chain = e?.layoutChain
        if (chain == null) {
            out[0] = marginLeft
            out[1] = marginTop
            out[2] = measuredWidth - marginRight
            out[3] = measuredHeight - marginBottom
        } else {
            val s = scrollViewportStage(chain)
            out[0] = stageLeft(e, s)
            out[1] = stageTop(e, s)
            out[2] = stageRight(e, s)
            out[3] = stageBottom(e, s)
        }
    }

    /**
     * Writes this node's real hit box `[left, top, right, bottom]` in local coordinates into [out].
     */
    internal fun realHitBounds(out: IntArray, stage: Int = -1) {
        val e = ext
        if (e?.layoutChain != null) {
            out[0] = stageLeft(e, stage)
            out[1] = stageTop(e, stage)
            out[2] = stageRight(e, stage)
            out[3] = stageBottom(e, stage)
        } else {
            out[0] = marginLeft
            out[1] = marginTop
            out[2] = measuredWidth - marginRight
            out[3] = measuredHeight - marginBottom
        }
    }

    /**
     * Writes this node's own box `[left, top, right, bottom]` in local coordinates into [out]: in a
     * layout chain, the surface that is the node to a user (its click, clip or background stage, in
     * that order) rather than the outer chain bounds, which include outer padding.
     */
    internal fun ownBox(out: IntArray) {
        val e = ext
        val stage =
            when {
                e?.layoutChain == null -> -1
                e.clickStage >= 0 -> e.clickStage
                e.clipStage >= 0 -> e.clipStage
                e.bgStage >= 0 -> e.bgStage
                else -> -1
            }
        realHitBounds(out, stage)
    }

    /**
     * Squared pixel distance from ([px], [py]) to this node's real hit box at [stage] if ([px],
     * [py]) lies within its expanded touch target, or `-1L` if outside the expanded target.
     */
    private fun expandedHitDistSq(px: Int, py: Int, stage: Int = -1): Long {
        val box = hitBoundsScratch
        realHitBounds(box, stage)
        val l = box[0]
        val t = box[1]
        val r = box[2]
        val b = box[3]
        if (px >= l && py >= t && px < r && py < b) return 0L
        val minPx = ext?.minTouchTargetPx ?: 0
        if (minPx <= 0) return -1L
        var el = l
        var er = r
        val w = r - l
        if (w < minPx) {
            val extra = minPx - w
            val leftPad = extra / 2
            el -= leftPad
            er += extra - leftPad
        }
        var et = t
        var eb = b
        val h = b - t
        if (h < minPx) {
            val extra = minPx - h
            val topPad = extra / 2
            et -= topPad
            eb += extra - topPad
        }
        if (px < el || py < et || px >= er || py >= eb) return -1L
        val dx =
            when {
                px < l -> l - px
                px >= r -> px - (if (r > l) r - 1 else l)
                else -> 0
            }
        val dy =
            when {
                py < t -> t - py
                py >= b -> py - (if (b > t) b - 1 else t)
                else -> 0
            }
        return dx.toLong() * dx + dy.toLong() * dy
    }

    /**
     * True when ([px], [py]) is outside this node's outer box and no unclipped expanded descendant
     * can reach it.
     */
    private fun prunedByBounds(px: Int, py: Int, e: NodeExt?): Boolean {
        val inBox =
            if (e?.layoutChain == null) {
                px >= marginLeft &&
                    py >= marginTop &&
                    px < measuredWidth - marginRight &&
                    py < measuredHeight - marginBottom
            } else {
                px >= e.chainMinX && py >= e.chainMinY && px < e.chainMaxX && py < e.chainMaxY
            }
        if (!inBox) {
            if (has(F_CLIP) || isScrollContainer) return true
            if (e?.subtreeTouchExpansion != true) return true
        }
        return outsideLayerClip(px, py)
    }

    /**
     * The innermost node containing ([px], [py]) (in this node's coordinates) that matches
     * [predicate], or null; [local] receives the point in that node's coordinates. Respects
     * `Modifier.minimumTouchTarget`, resolving overlapping expanded areas to the nearest real
     * bounds.
     */
    internal fun nodeAt(px: Int, py: Int, local: IntArray, predicate: (LNode) -> Boolean): LNode? {
        val best = hitCandidate
        best.reset()
        nodeAtInternal(px, py, predicate, best)
        val winner = best.node ?: return null
        local[0] = best.localX
        local[1] = best.localY
        return winner
    }

    private fun nodeAtInternal(
        px: Int,
        py: Int,
        predicate: (LNode) -> Boolean,
        best: HitCandidate,
    ): Boolean {
        if (has(F_HIDDEN) || has(F_DORMANT) || has(F_INERT_ANY) || isUnplaced) return false
        val e = ext
        if (prunedByBounds(px, py, e)) return false
        var childMatched = false
        children?.let { list ->
            val offsetX = childScrollOffsetX
            val offsetY = if (offsetsChildrenY) scrollY else 0
            for (i in list.indices.reversed()) {
                val c = list[i]
                if (
                    c.nodeAtInternal(
                        px + offsetX - c.x - c.offsetX,
                        py + offsetY - c.y - c.offsetY,
                        predicate,
                        best,
                    )
                ) {
                    childMatched = true
                    if (best.distSq == 0L) return true
                }
            }
        }
        if (childMatched) return true
        val distSq = expandedHitDistSq(px, py)
        if (distSq < 0L || !predicate(this)) return false
        if (distSq < best.distSq) {
            best.node = this
            best.distSq = distSq
            best.localX = px
            best.localY = py
        }
        return true
    }

    /**
     * Coordinates of this node's top-left corner relative to the root node (in px, accounting for
     * ancestor scroll offsets), written into `[out[0], out[1]]`. Used for IME/menu positioning and
     * headless layout inspection.
     */
    public fun positionInRoot(out: IntArray) {
        var x = 0
        var y = 0
        var node: LNode? = this
        while (node != null) {
            x += node.x + node.offsetX
            y += node.y + node.offsetY
            val p = node.parent
            if (p != null) {
                if (p.offsetsChildrenX) x -= p.childScrollOffsetX
                if (p.offsetsChildrenY) y -= p.scrollY
            }
            node = p
        }
        out[0] = x
        out[1] = y
    }

    /**
     * The innermost scrollable node for the given axis ([horizontal]) containing ([px], [py]) in
     * this node's coordinates, or null.
     */
    internal fun scrollableAt(px: Int, py: Int, horizontal: Boolean = false): LNode? {
        if (has(F_HIDDEN) || has(F_DORMANT) || has(F_INERT_ANY) || isUnplaced) return null
        val e = ext
        val chain = e?.layoutChain
        if (chain == null) {
            if (
                px < marginLeft ||
                    py < marginTop ||
                    px >= measuredWidth - marginRight ||
                    py >= measuredHeight - marginBottom
            )
                return null
        } else {
            if (px < e.chainMinX || py < e.chainMinY || px >= e.chainMaxX || py >= e.chainMaxY)
                return null
        }
        if (outsideLayerClip(px, py)) return null
        children?.let { list ->
            val offsetX = childScrollOffsetX
            val offsetY = if (offsetsChildrenY) scrollY else 0
            for (i in list.indices.reversed()) {
                val c = list[i]
                c.scrollableAt(
                        px + offsetX - c.x - c.offsetX,
                        py + offsetY - c.y - c.offsetY,
                        horizontal,
                    )
                    ?.let {
                        return it
                    }
            }
        }
        if (chain != null) {
            val s = scrollViewportStage(chain)
            if (
                px < stageLeft(e, s) ||
                    py < stageTop(e, s) ||
                    px >= stageRight(e, s) ||
                    py >= stageBottom(e, s)
            )
                return null
        }
        return if (
            isScrollContainer &&
                scrollsHorizontally == horizontal &&
                (canScroll(1) || canScroll(-1))
        ) {
            this
        } else {
            null
        }
    }

    /** Attaches a drag gesture handler on this node for [horizontal] (true = X, false = Y). */
    internal fun setDragHandler(horizontal: Boolean, handler: DragHandler) {
        val e = ext()
        if (horizontal) e.horizontalDrag = handler else e.verticalDrag = handler
    }

    /** Returns the enabled drag gesture handler on this node for [horizontal], or null. */
    internal fun dragHandlerFor(horizontal: Boolean): DragHandler? {
        val h = if (horizontal) ext?.horizontalDrag else ext?.verticalDrag
        return if (h != null && h.isEnabled) h else null
    }

    /** Attaches a free 2D single-finger drag handler on this node (`Modifier.draggable2D`). */
    internal fun setDrag2DHandler(handler: Drag2DHandler) {
        ext().drag2D = handler
    }

    /** Returns the enabled 2D drag handler on this node, or null. */
    internal val drag2DHandler: Drag2DHandler?
        get() = ext?.drag2D?.takeIf { it.enabled }

    /**
     * Returns the deepest enabled, uncovered node under ([px], [py]) that owns a [Drag2DHandler].
     */
    internal fun drag2DTargetAt(px: Int, py: Int): LNode? {
        val best = hitCandidate
        best.reset()
        drag2DTargetAtInternal(px, py, best)
        return best.node
    }

    private fun drag2DTargetAtInternal(px: Int, py: Int, best: HitCandidate): Boolean {
        if (has(F_HIDDEN) || has(F_DORMANT) || has(F_INERT_ANY) || isUnplaced) return false
        val e = ext
        if (prunedByBounds(px, py, e)) return false
        var childMatched = false
        children?.let { list ->
            val offsetX = childScrollOffsetX
            val offsetY = if (offsetsChildrenY) scrollY else 0
            for (i in list.indices.reversed()) {
                val c = list[i]
                if (
                    c.drag2DTargetAtInternal(
                        px + offsetX - c.x - c.offsetX,
                        py + offsetY - c.y - c.offsetY,
                        best,
                    )
                ) {
                    childMatched = true
                    if (best.distSq == 0L) return true
                }
            }
        }
        if (childMatched) return true
        if (drag2DHandler == null) return false
        val distSq = expandedHitDistSq(px, py)
        if (distSq < 0L) return false
        if (distSq < best.distSq) {
            best.node = this
            best.distSq = distSq
        }
        return true
    }

    /**
     * The innermost node at ([px], [py]) that either has an enabled drag handler for [horizontal]
     * or is a scrollable container on that axis that can currently scroll.
     */
    internal fun dragOrScrollTargetAt(px: Int, py: Int, horizontal: Boolean): LNode? {
        val best = hitCandidate
        best.reset()
        dragOrScrollTargetAtInternal(px, py, horizontal, best)
        return best.node
    }

    private fun dragOrScrollTargetAtInternal(
        px: Int,
        py: Int,
        horizontal: Boolean,
        best: HitCandidate,
    ): Boolean {
        if (has(F_HIDDEN) || has(F_DORMANT) || has(F_INERT_ANY) || isUnplaced) return false
        val e = ext
        if (prunedByBounds(px, py, e)) return false
        var childMatched = false
        children?.let { list ->
            val offsetX = childScrollOffsetX
            val offsetY = if (offsetsChildrenY) scrollY else 0
            for (i in list.indices.reversed()) {
                val c = list[i]
                if (
                    c.dragOrScrollTargetAtInternal(
                        px + offsetX - c.x - c.offsetX - c.layerDx,
                        py + offsetY - c.y - c.offsetY - c.layerDy,
                        horizontal,
                        best,
                    )
                ) {
                    childMatched = true
                    if (best.distSq == 0L) return true
                }
            }
        }
        if (childMatched) return true
        if (dragHandlerFor(horizontal) != null) {
            val distSq = expandedHitDistSq(px, py)
            if (distSq >= 0L) {
                if (distSq < best.distSq) {
                    best.node = this
                    best.distSq = distSq
                }
                return true
            }
            return false
        }
        val chain = e?.layoutChain
        if (chain != null) {
            val s = scrollViewportStage(chain)
            if (
                px < stageLeft(e, s) ||
                    py < stageTop(e, s) ||
                    px >= stageRight(e, s) ||
                    py >= stageBottom(e, s)
            )
                return false
        } else {
            if (
                px < marginLeft ||
                    py < marginTop ||
                    px >= measuredWidth - marginRight ||
                    py >= measuredHeight - marginBottom
            )
                return false
        }
        if (
            isScrollContainer &&
                scrollsHorizontally == horizontal &&
                (canScroll(1) || canScroll(-1))
        ) {
            if (0L < best.distSq) {
                best.node = this
                best.distSq = 0L
            }
            return true
        }
        return false
    }

    /** Attaches [connection] to this node in outer-to-inner modifier chain order. */
    internal fun addNestedScrollConnection(connection: crow.ui.NestedScrollConnection) {
        val e = ext()
        val list =
            e.nestedScrollConnections
                ?: ArrayList<crow.ui.NestedScrollConnection>(1).also {
                    e.nestedScrollConnections = it
                }
        list.add(connection)
    }

    /** Nested scroll connections on this node in outer-to-inner chain order, or null. */
    internal val nestedScrollConnections: ArrayList<crow.ui.NestedScrollConnection>?
        get() = ext?.nestedScrollConnections

    /**
     * Whether this node is a scroll container (`SCROLL`, `HSCROLL`, `LAZY`, or
     * `Modifier.verticalScroll`/`horizontalScroll`).
     */
    internal val isScrollContainer: Boolean
        get() =
            kind == SCROLL ||
                kind == HSCROLL ||
                kind == LAZY ||
                has(F_SCROLL_VERTICAL) ||
                has(F_SCROLL_HORIZONTAL)

    /** Whether this scroll container can currently scroll in either direction. */
    internal val isScrollable: Boolean
        get() = isScrollContainer && (canScroll(1) || canScroll(-1))

    /** Whether this node or any ancestor has a [crow.ui.NestedScrollConnection]. */
    internal fun hasNestedScrollConnectionInChain(): Boolean {
        var node: LNode? = this
        while (node != null) {
            if (node.ext?.nestedScrollConnections != null) return true
            node = node.parent
        }
        return false
    }

    /**
     * Fallback for [scrollableAt]: the innermost scroll container for [horizontal] at ([px], [py])
     * whose content currently fits (`!canScroll(1) && !canScroll(-1)`), when it or an ancestor
     * carries a [crow.ui.NestedScrollConnection] (so pull-to-refresh or a collapsing header still
     * receives drags and flings over a short list).
     */
    internal fun nestedScrollContainerAt(px: Int, py: Int, horizontal: Boolean = false): LNode? {
        if (has(F_HIDDEN) || has(F_DORMANT) || has(F_INERT_ANY) || isUnplaced) return null
        val e = ext
        val chain = e?.layoutChain
        if (chain == null) {
            if (
                px < marginLeft ||
                    py < marginTop ||
                    px >= measuredWidth - marginRight ||
                    py >= measuredHeight - marginBottom
            )
                return null
        } else {
            if (px < e.chainMinX || py < e.chainMinY || px >= e.chainMaxX || py >= e.chainMaxY)
                return null
        }
        if (outsideLayerClip(px, py)) return null
        children?.let { list ->
            val offsetX = childScrollOffsetX
            val offsetY = if (offsetsChildrenY) scrollY else 0
            for (i in list.indices.reversed()) {
                val c = list[i]
                c.nestedScrollContainerAt(
                        px + offsetX - c.x - c.offsetX,
                        py + offsetY - c.y - c.offsetY,
                        horizontal,
                    )
                    ?.let {
                        return it
                    }
            }
        }
        if (chain != null) {
            val s = scrollViewportStage(chain)
            if (
                px < stageLeft(e, s) ||
                    py < stageTop(e, s) ||
                    px >= stageRight(e, s) ||
                    py >= stageBottom(e, s)
            )
                return null
        }
        return if (
            isScrollContainer &&
                !has(F_SCROLL_DISABLED) &&
                scrollsHorizontally == horizontal &&
                hasNestedScrollConnectionInChain()
        ) {
            this
        } else {
            null
        }
    }

    /** Number of direct child nodes attached to this node. */
    public val childCount: Int
        get() = children?.size ?: 0

    /**
     * Returns the direct child at [index] (`0 until childCount`). Throws if out of bounds or no
     * children exist.
     */
    public fun child(index: Int): LNode = children!![index]

    /**
     * Appends [child] as the last child of this node and returns it.
     *
     * Optimized for initial tree construction: unlike [insertBefore], [remove], and [moveRange],
     * this does not call [invalidateLayout]. If appending to an already-measured tree, call
     * [invalidateLayout] afterwards.
     */
    public fun <T : LNode> append(child: T): T {
        val list = children ?: ArrayList<LNode>(4).also { children = it }
        child.indexInParent = list.size
        list.add(child)
        child.parent = this
        addGlassBelow(child.glassBelow)
        if (child.has(F_SUBTREE_GLOBAL_POS)) markSubtreeHasGlobalPos()
        if (child.ext?.subtreeTouchExpansion == true) markSubtreeHasTouchExpansion()
        ext?.chunksStale = true
        return child
    }

    /** Inserts [child] right before [anchor] (one of this node's children); returns it. */
    public fun <T : LNode> insertBefore(child: T, anchor: LNode): T {
        val list = children ?: error("anchor is not a child of this node")
        val at = anchor.indexInParent
        check(at < list.size && list[at] === anchor) { "anchor is not a child of this node" }
        list.add(at, child)
        child.parent = this
        addGlassBelow(child.glassBelow)
        if (child.has(F_SUBTREE_GLOBAL_POS)) markSubtreeHasGlobalPos()
        if (child.ext?.subtreeTouchExpansion == true) markSubtreeHasTouchExpansion()
        for (i in at until list.size) list[i].indexInParent = i
        structureChanged()
        return child
    }

    /** Removes [child] from this node. */
    public fun remove(child: LNode) {
        val list = children ?: return
        val at = child.indexInParent
        if (at >= list.size || list[at] !== child) return
        list.removeAt(at)
        child.parent = null
        addGlassBelow(-child.glassBelow)
        pruneInactiveShaderClock()
        for (i in at until list.size) list[i].indexInParent = i
        structureChanged()
    }

    /**
     * Moves the children from [first] to [last] (inclusive, contiguous, in order) right before
     * [before], or to the end when [before] is null. [before] must not be in the range.
     */
    public fun moveRange(first: LNode, last: LNode, before: LNode?) {
        val list = children ?: error("not a child of this node")
        val from = first.indexInParent
        val to = last.indexInParent
        check(from <= to && list[from] === first && list[to] === last) {
            "not a range of this node's children"
        }
        if (before != null) {
            check(list[before.indexInParent] === before) { "before is not a child of this node" }
            if (before.indexInParent in from..to) error("before is inside the range")
            if (before.indexInParent == to + 1) return // already there
        } else if (to == list.size - 1) {
            return
        }
        val range = ArrayList(list.subList(from, to + 1))
        list.subList(from, to + 1).clear()
        val at = if (before == null) list.size else list.indexOf(before)
        list.addAll(at, range)
        for (i in minOf(from, at) until list.size) list[i].indexInParent = i
        structureChanged()
    }

    private fun structureChanged() {
        ext?.chunksStale = true
        invalidateLayout()
    }

    /**
     * Hidden nodes are still measured (text is shaped, so revealing is cheap) but take no space,
     * draw nothing and get no input. Used for content mounted but not yet revealed (`Loading`).
     */
    public var isHidden: Boolean
        get() = has(F_HIDDEN)
        set(value) {
            if (has(F_HIDDEN) == value) return
            set(F_HIDDEN, value)
            if (value) {
                pruneInactiveShaderClock()
                releaseFocusIfUnreachable()
            } else {
                markShaderLayersDirty()
            }
            visibilityChanged()
        }

    /**
     * True when this child was not placed by its parent custom `Layout` in the most recent place
     * pass. Unplaced nodes are not drawn, hit-tested, focusable, or exposed to accessibility until
     * placed again, while remaining available as measurables in future layout passes.
     */
    public val isUnplaced: Boolean
        get() = ext?.unplaced == true

    internal fun setUnplaced(value: Boolean) {
        if (isUnplaced == value) return
        if (value) {
            ext().unplaced = true
            pruneInactiveShaderClock()
            releaseFocusIfUnreachable()
        } else {
            ext?.unplaced = false
            markShaderLayersDirty()
            if (ext?.layer != null) queueLayerDirty(this)
        }
        if (has(F_DRAWN) || !value) markEnclosingDirty(this)
    }

    /** Identifier attached via `Modifier.layoutId` (outermost wins), or `null`. */
    internal val layoutId: Any?
        get() = ext?.layoutId

    /** Records [id] as this node's layout identifier if none has been set by an outer modifier. */
    internal fun setLayoutId(id: Any) {
        val e = ext()
        if (e.layoutId == null) e.layoutId = id
    }

    /** True while this node needs a measure pass before its measured size is current. */
    internal val isLayoutDirty: Boolean
        get() = has(F_LAYOUT_DIRTY)

    /**
     * Dormant nodes stay mounted but are skipped entirely: not measured (no layout work on window
     * resizes or keyboard animations), not drawn, no input, no space. Used for covered screens kept
     * alive by the router. Waking one lays it out again.
     */
    public var isDormant: Boolean
        get() = has(F_DORMANT)
        set(value) {
            if (has(F_DORMANT) == value) return
            set(F_DORMANT, value)
            if (value) {
                pruneInactiveShaderClock()
                // A covered screen's text field must not keep focus and the keyboard: typing on
                // the screen above would edit the field nobody can see.
                releaseFocusIfUnreachable()
            }
            // Nothing below was measured, shaped or recorded meanwhile, and incremental layout only
            // revisits children marked dirty: waking lays out the whole subtree again.
            if (!value) markSubtreeDirty()
            visibilityChanged()
        }

    private fun markSubtreeDirty() {
        set(F_LAYOUT_DIRTY, true)
        clearIntrinsicCache()
        if (ext?.layer != null) queueLayerDirty(this)
        if (isLinear) set(F_CHILDREN_CLEAN, false)
        children?.let { for (c in it) c.markSubtreeDirty() }
    }

    private fun markShaderLayersDirty() {
        if (ext?.shaderCache?.hasActiveTimer == true && ext?.layer != null) set(F_LAYER_DIRTY, true)
        children?.let { for (c in it) c.markShaderLayersDirty() }
    }

    /**
     * Inert nodes are still laid out and drawn, but receive no pointer input, focus, or
     * accessibility exposure (used for outgoing transition ghosts and subtrees covered by a modal
     * overlay).
     *
     * Note: reading `isInert` reflects both this node's explicit inert flag and modal-overlay
     * coverage; writing `false` clears only the explicit inert flag.
     */
    public var isInert: Boolean
        get() = has(F_INERT_ANY)
        set(value) {
            if (has(F_INERT) == value) return
            set(F_INERT, value)
            notifyAccessibilityChange()
        }

    /**
     * Inert because a modal overlay is above it. A separate flag from the one regions set, so an
     * overlay closing never wakes a screen its navigator keeps inert, and the reverse.
     */
    internal var isCoveredByOverlay: Boolean
        get() = has(F_COVERED)
        set(value) {
            if (has(F_COVERED) == value) return
            set(F_COVERED, value)
            notifyAccessibilityChange()
        }

    /**
     * Whether a touch on this node stops here even when nothing in it is clickable: an overlay's
     * surface, so a tap on a dialog's blank area neither dismisses it nor reaches what is below.
     */
    internal var blocksHits: Boolean
        get() = has(F_BLOCKS_HITS)
        set(value) {
            set(F_BLOCKS_HITS, value)
        }

    /** The translation this node's layer draws it at (layer phase: no layout sees it). */
    internal val layerTranslationX: Float
        get() = ext?.takeIf { it.hasLayerProps }?.layerTx ?: 0f

    internal val layerTranslationY: Float
        get() = ext?.takeIf { it.hasLayerProps }?.layerTy ?: 0f

    /** The layer's 2D Z-rotation in degrees (0 if never set). */
    internal val layerRotation: Float
        get() = ext?.takeIf { it.hasLayerProps }?.layerRotation ?: 0f

    /** The layer's 3D X-rotation in degrees (0 if never set). */
    internal val layerRotationX: Float
        get() = ext?.takeIf { it.hasLayerProps }?.layerRotationX ?: 0f

    /** The layer's 3D Y-rotation in degrees (0 if never set). */
    internal val layerRotationY: Float
        get() = ext?.takeIf { it.hasLayerProps }?.layerRotationY ?: 0f

    /** Density-normalized camera distance for 3D rotations (default 8f). */
    internal val layerCameraDistance: Float
        get() = ext?.takeIf { it.hasLayerProps }?.layerCameraDistance ?: 8f

    /** Normalized horizontal transform pivot (`0f..1f`, default `0.5f`). */
    internal val layerPivotX: Float
        get() = ext?.takeIf { it.hasLayerProps }?.layerPivotX ?: 0.5f

    /** Normalized vertical transform pivot (`0f..1f`, default `0.5f`). */
    internal val layerPivotY: Float
        get() = ext?.takeIf { it.hasLayerProps }?.layerPivotY ?: 0.5f

    /**
     * Dynamic layer corner clip radii in px, resolved to physical left/right using [effectiveRtl].
     */
    internal val layerCornerTopLeft: Float
        get() =
            ext?.takeIf { it.hasLayerProps }
                ?.let { if (effectiveRtl()) it.layerCornerTopEnd else it.layerCornerTopStart } ?: 0f

    internal val layerCornerTopRight: Float
        get() =
            ext?.takeIf { it.hasLayerProps }
                ?.let { if (effectiveRtl()) it.layerCornerTopStart else it.layerCornerTopEnd } ?: 0f

    internal val layerCornerBottomRight: Float
        get() =
            ext?.takeIf { it.hasLayerProps }
                ?.let { if (effectiveRtl()) it.layerCornerBottomStart else it.layerCornerBottomEnd }
                ?: 0f

    internal val layerCornerBottomLeft: Float
        get() =
            ext?.takeIf { it.hasLayerProps }
                ?.let { if (effectiveRtl()) it.layerCornerBottomEnd else it.layerCornerBottomStart }
                ?: 0f

    /** Layer-phase scrim overlay alpha (`0f..1f`) and ARGB tint. */
    internal val layerScrimAlpha: Float
        get() = ext?.takeIf { it.hasLayerProps }?.layerScrimAlpha ?: 0f

    internal val layerScrimColor: Int
        get() = ext?.takeIf { it.hasLayerProps }?.layerScrimColor ?: 0xFF000000.toInt()

    /**
     * Dynamic layer-phase elevation shadow (px), leading-edge shadow alpha (`0f..1f`), and sibling
     * z-index.
     */
    internal val layerShadowElevation: Float
        get() = ext?.takeIf { it.hasLayerProps }?.layerShadowElevation ?: 0f

    internal val layerEdgeShadowAlpha: Float
        get() = ext?.takeIf { it.hasLayerProps }?.layerEdgeShadowAlpha ?: 0f

    internal val layerZIndex: Float
        get() = ext?.takeIf { it.hasLayerProps }?.layerZIndex ?: 0f

    /**
     * Optional local-coordinate hit-test filter; returning `false` lets touches pass through this
     * node.
     */
    internal fun setHitFilter(filter: ((Int, Int) -> Boolean)?) {
        if (filter == null && ext == null) return
        ext().hitFilter = filter
    }

    /**
     * Whether this node's layer is scaled or rotated (glass beneath can't follow it: the backdrop
     * is drawn untransformed).
     */
    internal val hasLayerScale: Boolean
        get() =
            ext?.takeIf { it.hasLayerProps }
                ?.let {
                    it.layerScaleX != 1f ||
                        it.layerScaleY != 1f ||
                        it.layerRotation != 0f ||
                        it.layerRotationX != 0f ||
                        it.layerRotationY != 0f
                } ?: false

    internal val isLayerInvisible: Boolean
        get() = ext?.takeIf { it.hasLayerProps }?.let { it.layerAlpha <= 0.001f } ?: false

    /**
     * The placement offset (px) this node is drawn *and hit-tested* at, on top of where layout put
     * it ([setPlacementOffset]); unlike [layerTranslationX], input and accessibility follow it.
     */
    internal val offsetX: Int
        get() = ext?.placeDx ?: 0

    internal val offsetY: Int
        get() = ext?.placeDy ?: 0

    /**
     * Where drawing moves this node beyond [offsetX]/[offsetY]: its layer translation. Touch
     * targeting subtracts it so input lands where the node is drawn (a pager slides its pages with
     * it; ignoring it let a mounted, off-screen page take the visible page's taps and drags).
     */
    internal val layerDx: Int
        get() = ext?.let { (it.layerTx + it.boundsTx).roundToInt() } ?: 0

    internal val layerDy: Int
        get() = ext?.let { (it.layerTy + it.boundsTy).roundToInt() } ?: 0

    /**
     * Whether ([px], [py]), in this node's coordinates, falls outside its layer clip
     * ([setLayerClip]).
     */
    private fun outsideLayerClip(px: Int, py: Int): Boolean {
        val e = ext ?: return false
        if (!e.hasLayerClip) return false
        return px < e.layerClipLeft ||
            py < e.layerClipTop ||
            px >= measuredWidth - e.layerClipRight ||
            py >= measuredHeight - e.layerClipBottom
    }

    /** True for zero-size region anchors: excluded from linear spacing and arrangements. */
    internal var isAnchor: Boolean
        get() = has(F_ANCHOR)
        set(value) {
            set(F_ANCHOR, value)
        }

    // --- Box model & order-dependent layout chain --------------------------------------------
    //
    // Compose-compatible order (applied outer to inner):
    // - Common case (no layout chain): padding before the box is established becomes outer margin
    //   (unpainted, not clickable); padding after is inner padding. Zero extra allocations.
    // - Order-dependent chains (e.g. `background(...).statusBarsPadding().height(64.dp)`, multiple
    //   sizes, or a surface after inner padding): lazily promoted to `NodeExt.layoutChain`, a list
    //   of `LayoutOp`s evaluated outer-to-inner during `measure()` (constraints forward, sizes and
    //   per-stage rects backward), matching Compose's layout modifier chain exactly.

    /** Whether a size, background or click target has established this node's box (see above). */
    public val isBoxEstablished: Boolean
        get() = has(F_BOX)

    /**
     * Whether this node uses an order-dependent layout chain instead of the flat margin/box/padding
     * fast path.
     */
    internal val hasLayoutChain: Boolean
        get() = ext?.layoutChain != null

    internal val contentInsetLeft: Int
        get() {
            val e = ext ?: return paddingLeft
            val chain = e.layoutChain ?: return e.marginLeft + paddingLeft
            val b = e.stageBounds ?: return 0
            return b[chain.size * 4]
        }

    internal val contentInsetTop: Int
        get() {
            val e = ext ?: return paddingTop
            val chain = e.layoutChain ?: return e.marginTop + paddingTop
            val b = e.stageBounds ?: return 0
            return b[chain.size * 4 + 1]
        }

    internal val contentInsetRight: Int
        get() {
            val e = ext ?: return paddingRight
            val chain = e.layoutChain ?: return e.marginRight + paddingRight
            val b = e.stageBounds ?: return 0
            return measuredWidth - b[chain.size * 4 + 2]
        }

    internal val contentInsetBottom: Int
        get() {
            val e = ext ?: return paddingBottom
            val chain = e.layoutChain ?: return e.marginBottom + paddingBottom
            val b = e.stageBounds ?: return 0
            return measuredHeight - b[chain.size * 4 + 3]
        }

    /**
     * Marks the node's box as established: padding so far becomes margin, later padding is inner.
     */
    public fun establishBox() {
        if (has(F_BOX)) return
        set(F_BOX, true)
        if (paddingLeft or paddingTop or paddingRight or paddingBottom != 0) {
            addMargin(paddingLeft, paddingTop, paddingRight, paddingBottom)
            paddingLeft = 0
            paddingTop = 0
            paddingRight = 0
            paddingBottom = 0
        }
        // Dynamic paddings added so far moved with the rest: they change the margin from now on.
        ext?.dynamicPaddings?.let { for (pad in it) pad.inMargin = true }
    }

    /**
     * Adds static padding (in pixels) at the current position in the modifier chain. On the flat
     * fast path this accumulates into [paddingLeft]..[paddingBottom] (becoming outer margin if
     * [establishBox] runs later); once promoted to a layout chain it appends a `LayoutOp.Pad`
     * stage. Mount-time only (does not invalidate layout; use [addDynamicPadding] for live
     * updates).
     */
    public fun addPadding(left: Int, top: Int, right: Int, bottom: Int) {
        if (left == 0 && top == 0 && right == 0 && bottom == 0) return
        val chain = ext?.layoutChain
        if (chain != null) {
            chain.add(LayoutOp.Pad(left, top, right, bottom))
            return
        }
        paddingLeft += left
        paddingTop += top
        paddingRight += right
        paddingBottom += bottom
    }

    /**
     * Adds logical [start]/[end] padding (in pixels) at the current position in the modifier chain.
     * Symmetric horizontal padding (`start == end`) stays on the zero-allocation flat fast path;
     * asymmetric horizontal padding promotes to the layout chain so [start] and [end] resolve
     * against [effectiveRtl] at layout time and flip automatically on live direction changes.
     */
    internal fun addRelativePadding(start: Int, top: Int, end: Int, bottom: Int) {
        if (start == 0 && top == 0 && end == 0 && bottom == 0) return
        if (start == end) {
            addPadding(start, top, end, bottom)
            return
        }
        val existing = ext?.layoutChain
        if (existing != null) {
            existing.add(LayoutOp.Pad(start, top, end, bottom, relative = true))
            return
        }
        if (!has(F_BOX)) establishBox()
        promoteToLayoutChain().add(LayoutOp.Pad(start, top, end, bottom, relative = true))
    }

    /**
     * Adds a size constraint ([WRAP], [FILL], or non-negative px, with optional [widthFraction] for
     * [FILL] widths) at the current position in the modifier chain. Stays on the fast path when no
     * inner padding preceded it and neither constrained axis was already set; otherwise promotes
     * the node to an order-dependent layout chain so outer constraints wrap inner ones as in
     * Compose.
     */
    public fun addSize(width: Int, height: Int, widthFraction: Float = 1f) {
        if (width == WRAP && height == WRAP) return
        val existingChain = ext?.layoutChain
        if (existingChain != null) {
            existingChain.add(LayoutOp.Size(width, height, widthFraction))
            return
        }
        if (!has(F_BOX)) {
            establishBox()
            if (width != WRAP) {
                this.width = width
                if (widthFraction != 1f) this.widthFraction = widthFraction
            }
            if (height != WRAP) {
                this.height = height
            }
            return
        }
        val conflictW = width != WRAP && this.width != WRAP
        val conflictH = height != WRAP && this.height != WRAP
        if (!hasInnerPadding() && !conflictW && !conflictH) {
            if (width != WRAP) {
                this.width = width
                if (widthFraction != 1f) this.widthFraction = widthFraction
            }
            if (height != WRAP) {
                this.height = height
            }
            return
        }
        val chain = promoteToLayoutChain()
        chain.add(LayoutOp.Size(width, height, widthFraction))
    }

    /**
     * Adds min/max size bounds ([UNSPECIFIED] leaves a bound unconstrained) at the current position
     * in the modifier chain, promoting to a layout chain so bounds compose with surrounding padding
     * and sizes as in Compose (`widthIn`, `heightIn`, `sizeIn`).
     */
    internal fun addSizeIn(minWidth: Int, maxWidth: Int, minHeight: Int, maxHeight: Int) {
        if (
            minWidth == UNSPECIFIED &&
                maxWidth == UNSPECIFIED &&
                minHeight == UNSPECIFIED &&
                maxHeight == UNSPECIFIED
        )
            return
        appendLayoutOp(LayoutOp.SizeIn(minWidth, maxWidth, minHeight, maxHeight))
    }

    /**
     * Adds default minimum bounds applied only when the incoming minimum on that axis is 0
     * (Compose's `defaultMinSize`).
     */
    internal fun addDefaultMinSize(minWidth: Int, minHeight: Int) {
        if (minWidth == UNSPECIFIED && minHeight == UNSPECIFIED) return
        appendLayoutOp(LayoutOp.DefaultMinSize(minWidth, minHeight))
    }

    /**
     * Adds required exact size bounds that ignore incoming constraints on each specified axis and
     * center the content when they disagree (Compose's `requiredSize`, `requiredWidth`,
     * `requiredHeight`).
     */
    internal fun addRequiredSize(width: Int, height: Int) {
        if (width == UNSPECIFIED && height == UNSPECIFIED) return
        appendLayoutOp(LayoutOp.RequiredSize(width, height))
    }

    /**
     * Relaxes minimum constraints (and max constraints when [unbounded]) on the specified axes and
     * aligns the measured content within the incoming bounds (Compose's `wrapContent*`).
     */
    internal fun addWrapContent(
        horizontal: Boolean,
        vertical: Boolean,
        horizontalBias: Float,
        verticalBias: Float,
        unbounded: Boolean,
    ) {
        if (!horizontal && !vertical) return
        appendLayoutOp(
            LayoutOp.WrapContent(horizontal, vertical, horizontalBias, verticalBias, unbounded)
        )
    }

    /**
     * Constrains this node's width-to-height ratio to [ratio] (`width / height`), matching
     * Compose's `Modifier.aspectRatio` constraint-resolution priority.
     */
    internal fun addAspectRatio(ratio: Float, matchHeightConstraintsFirst: Boolean) {
        require(ratio > 0f && ratio.isFinite()) { "aspectRatio $ratio must be > 0 and finite" }
        appendLayoutOp(LayoutOp.AspectRatio(ratio, matchHeightConstraintsFirst))
    }

    /**
     * Queries this node's inner minimum or maximum intrinsic width and enforces it as an exact
     * width (clamped to incoming constraints) during measure (Compose's
     * `Modifier.width(IntrinsicSize)`).
     */
    internal fun addIntrinsicWidth(max: Boolean) {
        set(F_HAS_INTRINSIC, true)
        appendLayoutOp(LayoutOp.Intrinsic(horizontal = true, max = max))
    }

    /**
     * Queries this node's inner minimum or maximum intrinsic height and enforces it as an exact
     * height (clamped to incoming constraints) during measure (Compose's
     * `Modifier.height(IntrinsicSize)`).
     */
    internal fun addIntrinsicHeight(max: Boolean) {
        set(F_HAS_INTRINSIC, true)
        appendLayoutOp(LayoutOp.Intrinsic(horizontal = false, max = max))
    }

    private fun appendLayoutOp(op: LayoutOp) {
        val existing = ext?.layoutChain
        if (existing != null) {
            existing.add(op)
            return
        }
        if (!has(F_BOX)) establishBox()
        promoteToLayoutChain().add(op)
    }

    /**
     * Adds a size that can change after mount (such as a collapsing header or size animation) at
     * this point in the modifier order. Always promotes to the order-dependent layout chain so it
     * composes with padding, constraints, and other sizes in Compose's order; [DynamicSize.set]
     * triggers a layout pass only.
     */
    public fun addDynamicSize(): DynamicSize {
        if (!has(F_BOX)) establishBox()
        val op = LayoutOp.Size(WRAP, WRAP, 1f)
        promoteToLayoutChain().add(op)
        return DynamicSize(this, op)
    }

    /**
     * Runs [hook] at the start of every measure of this node, before the clean check: a value the
     * node lays out with that was computed earlier in the same layout pass (a scaffold measures its
     * bars, then its content reads their sizes) is pulled fresh instead of a frame late. A hook
     * that changes something calls [invalidateLayout] as usual.
     */
    internal fun addMeasureHook(hook: () -> Unit) {
        val e = ext()
        (e.measureHooks ?: ArrayList<() -> Unit>(1).also { e.measureHooks = it }).add(hook)
    }

    /**
     * Adds padding whose amount can change after mount (for example animated insets or style
     * padding) at this point in the modifier order. Like [addPadding], it becomes outer margin if
     * [establishBox] runs after it, or a `LayoutOp.DynamicPad` stage if the node uses a layout
     * chain; [DynamicPadding.set] triggers a layout pass.
     */
    public fun addDynamicPadding(): DynamicPadding {
        val e = ext()
        val chain = e.layoutChain
        val pad = DynamicPadding(this, inMargin = false, inChain = chain != null, relative = false)
        (e.dynamicPaddings ?: ArrayList<DynamicPadding>(1).also { e.dynamicPaddings = it }).add(pad)
        chain?.add(LayoutOp.DynamicPad(pad))
        return pad
    }

    /**
     * Like [addDynamicPadding], but treats the first and third sides of [DynamicPadding.set] as
     * logical `start` and `end`, resolved against [effectiveRtl] at layout time.
     */
    internal fun addRelativeDynamicPadding(): DynamicPadding {
        if (!has(F_BOX)) establishBox()
        val chain = promoteToLayoutChain()
        val e = ext()
        val pad = DynamicPadding(this, inMargin = false, inChain = true, relative = true)
        (e.dynamicPaddings ?: ArrayList<DynamicPadding>(1).also { e.dynamicPaddings = it }).add(pad)
        chain.add(LayoutOp.DynamicPad(pad))
        return pad
    }

    /**
     * Anchors a surface modifier (`background`, `border`, `clip`, `shadow`, `clickable`,
     * `onSizeChanged`) at the current position in the chain. Returns the stage index when the node
     * is using a layout chain, or `-1` when the flat fast path suffices.
     */
    internal fun anchorSurface(): Int {
        val existing = ext?.layoutChain
        if (existing != null) return existing.size
        if (!has(F_BOX)) {
            establishBox()
            return -1
        }
        if (!hasInnerPadding()) return -1
        return promoteToLayoutChain().size
    }

    private fun hasInnerPadding(): Boolean {
        if ((paddingLeft or paddingTop or paddingRight or paddingBottom) != 0) return true
        val dyns = ext?.dynamicPaddings ?: return false
        for (i in 0 until dyns.size) {
            if (!dyns[i].inMargin) return true
        }
        return false
    }

    /**
     * Converts the flat margin / box / inner-padding fields into an ordered [LayoutOp] list so
     * subsequent sizes, paddings and surfaces compose in exact chain order.
     */
    private fun promoteToLayoutChain(): ArrayList<LayoutOp> {
        val e = ext()
        e.layoutChain?.let {
            return it
        }
        val chain = ArrayList<LayoutOp>(4)

        // Separate static margins/paddings from dynamic ones (which already added their current
        // values into margin*/padding*) so dynamic paddings are read live without double-counting.
        var dynML = 0
        var dynMT = 0
        var dynMR = 0
        var dynMB = 0
        var dynPL = 0
        var dynPT = 0
        var dynPR = 0
        var dynPB = 0
        val dyns = e.dynamicPaddings
        if (dyns != null) {
            for (i in 0 until dyns.size) {
                val d = dyns[i]
                if (d.inMargin) {
                    dynML += d.left
                    dynMT += d.top
                    dynMR += d.right
                    dynMB += d.bottom
                } else {
                    dynPL += d.left
                    dynPT += d.top
                    dynPR += d.right
                    dynPB += d.bottom
                }
            }
        }
        val staticML = e.marginLeft - dynML
        val staticMT = e.marginTop - dynMT
        val staticMR = e.marginRight - dynMR
        val staticMB = e.marginBottom - dynMB
        if ((staticML or staticMT or staticMR or staticMB) != 0) {
            chain.add(LayoutOp.Pad(staticML, staticMT, staticMR, staticMB))
        }
        if (dyns != null) {
            for (i in 0 until dyns.size) {
                val d = dyns[i]
                if (d.inMargin) {
                    d.inChain = true
                    chain.add(LayoutOp.DynamicPad(d))
                }
            }
        }
        e.marginLeft = 0
        e.marginTop = 0
        e.marginRight = 0
        e.marginBottom = 0

        val boxStage = chain.size
        if (has(F_HAS_BG) || background != 0 || e.hasGradient || e.brushBackground != null)
            e.bgStage = boxStage
        if (e.glass != null && e.glassStage < 0) e.glassStage = boxStage
        if (e.elevation > 0f) e.shadowStage = boxStage
        if (has(F_CLIP)) e.clipStage = boxStage
        if (e.borderWidth > 0f) e.borderStage = boxStage
        if (e.onClick != null) e.clickStage = boxStage
        if (e.onSizeChanged != null) e.sizeChangedStage = boxStage
        if (e.onPlaced != null) e.placedStage = boxStage
        if (e.onGloballyPositioned != null) e.globalPosStage = boxStage
        if (e.drawWithContent != null && e.contentStage < 0) e.contentStage = boxStage
        if (e.indication != null && e.indicationStage < 0) e.indicationStage = boxStage
        e.drawEntries?.let { entries ->
            for (i in 0 until entries.size) {
                if (entries[i].stage < 0) entries[i].stage = boxStage
            }
        }
        if (width != WRAP || height != WRAP) {
            chain.add(LayoutOp.Size(width, height, e.widthFraction))
            width = WRAP
            height = WRAP
            e.widthFraction = 1f
        }

        val staticPL = paddingLeft - dynPL
        val staticPT = paddingTop - dynPT
        val staticPR = paddingRight - dynPR
        val staticPB = paddingBottom - dynPB
        if ((staticPL or staticPT or staticPR or staticPB) != 0) {
            chain.add(LayoutOp.Pad(staticPL, staticPT, staticPR, staticPB))
        }
        if (dyns != null) {
            for (i in 0 until dyns.size) {
                val d = dyns[i]
                if (!d.inMargin) {
                    d.inChain = true
                    chain.add(LayoutOp.DynamicPad(d))
                }
            }
        }
        paddingLeft = 0
        paddingTop = 0
        paddingRight = 0
        paddingBottom = 0

        e.layoutChain = chain
        return chain
    }

    /** Stage index for the scroll viewport clip when a scroll container has a layout chain. */
    private fun scrollViewportStage(chain: ArrayList<LayoutOp>): Int {
        for (i in chain.size - 1 downTo 0) {
            if (chain[i] !is LayoutOp.Pad && chain[i] !is LayoutOp.DynamicPad) return i + 1
        }
        return 0
    }

    internal fun stageLeft(e: NodeExt?, stage: Int): Int =
        if (e?.layoutChain != null && stage >= 0) e.stageBounds?.get(stage * 4) ?: 0 else marginLeft

    internal fun stageTop(e: NodeExt?, stage: Int): Int =
        if (e?.layoutChain != null && stage >= 0) e.stageBounds?.get(stage * 4 + 1) ?: 0
        else marginTop

    internal fun stageRight(e: NodeExt?, stage: Int): Int =
        if (e?.layoutChain != null && stage >= 0) e.stageBounds?.get(stage * 4 + 2) ?: measuredWidth
        else measuredWidth - marginRight

    internal fun stageBottom(e: NodeExt?, stage: Int): Int =
        if (e?.layoutChain != null && stage >= 0)
            e.stageBounds?.get(stage * 4 + 3) ?: measuredHeight
        else measuredHeight - marginBottom

    internal val glassLeft: Int
        get() = ext.let { stageLeft(it, it?.glassStage ?: -1) }

    internal val glassTop: Int
        get() = ext.let { stageTop(it, it?.glassStage ?: -1) }

    internal val glassRight: Int
        get() = ext.let { stageRight(it, it?.glassStage ?: -1) }

    internal val glassBottom: Int
        get() = ext.let { stageBottom(it, it?.glassStage ?: -1) }

    internal fun setGlassStage(stage: Int) {
        if (stage >= 0) ext().glassStage = stage
    }

    /**
     * Writes `[left, top, right, bottom]` of the background rect in node coordinates into [out].
     */
    internal fun backgroundRect(out: IntArray) {
        val e = ext
        val s = e?.bgStage ?: -1
        out[0] = stageLeft(e, s)
        out[1] = stageTop(e, s)
        out[2] = stageRight(e, s)
        out[3] = stageBottom(e, s)
    }

    /**
     * Writes this node's visual surface bounds in root px (`[x, y, width, height]`) into [outRect],
     * accounting for outer margin or layout-chain padding before [preferredStage] (falling back to
     * clip/background stage when `preferredStage < 0`). Optionally writes `[insetLeft, insetTop]`
     * in node-local px into [outInsets] so overlay drawing aligns `platformDrawSelf` flush with the
     * surface rect. Allocation-free.
     */
    internal fun fillSurfaceBoundsInRoot(
        preferredStage: Int,
        posScratch: IntArray,
        outRect: FloatArray,
        outInsets: FloatArray? = null,
    ) {
        val e = ext
        val stage =
            when {
                preferredStage >= 0 -> preferredStage
                e != null && e.clipStage >= 0 -> e.clipStage
                e != null && e.bgStage >= 0 -> e.bgStage
                else -> -1
            }
        var l: Int
        var t: Int
        var r: Int
        var b: Int
        if (e?.layoutChain != null && stage >= 0) {
            l = stageLeft(e, stage)
            t = stageTop(e, stage)
            r = stageRight(e, stage)
            b = stageBottom(e, stage)
        } else {
            l = marginLeft
            t = marginTop
            r = measuredWidth - marginRight
            b = measuredHeight - marginBottom
        }
        if (r <= l || b <= t) {
            l = 0
            t = 0
            r = measuredWidth
            b = measuredHeight
        }
        positionInRoot(posScratch)
        outRect[0] = (posScratch[0] + l).toFloat()
        outRect[1] = (posScratch[1] + t).toFloat()
        outRect[2] = (r - l).toFloat().coerceAtLeast(0f)
        outRect[3] = (b - t).toFloat().coerceAtLeast(0f)
        if (outInsets != null) {
            outInsets[0] = l.toFloat()
            outInsets[1] = t.toFloat()
        }
    }

    /**
     * Writes this node's physical corner radii (`[tlX, tlY, trX, trY, brX, brY, blX, blY]` in px,
     * matching `Path.addRoundRect`) into [outRadii]. Uses [explicitRadiusPx] when finite, else the
     * node's own clip shape/radii, else its background shape/radii, else `0f`. Allocation-free.
     */
    internal fun fillVisualCornerRadiiPx(
        explicitRadiusPx: Float,
        surfaceW: Float,
        surfaceH: Float,
        outRadii: FloatArray,
    ) {
        if (!explicitRadiusPx.isNaN()) {
            val r = if (explicitRadiusPx > 0f) explicitRadiusPx else 0f
            for (i in 0 until 8) outRadii[i] = r
            return
        }
        val e = ext
        if (has(F_CLIP) && e != null) {
            when (e.clipShape) {
                SHAPE_CIRCLE -> {
                    val r = (min(surfaceW, surfaceH) * 0.5f).coerceAtLeast(0f)
                    for (i in 0 until 8) outRadii[i] = r
                    return
                }
                SHAPE_ROUNDED -> {
                    val src = e.clipRadii
                    if (src != null && src.size >= 8) {
                        copyResolvedRadii(src, effectiveRtl(), outRadii)
                        return
                    }
                }
            }
        }
        when (backgroundShape) {
            SHAPE_CIRCLE -> {
                val r = (min(surfaceW, surfaceH) * 0.5f).coerceAtLeast(0f)
                for (i in 0 until 8) outRadii[i] = r
                return
            }
            SHAPE_ROUNDED -> {
                val src = e?.cornerRadii
                if (src != null && src.size >= 8) {
                    copyResolvedRadii(src, effectiveRtl(), outRadii)
                    return
                }
            }
        }
        for (i in 0 until 8) outRadii[i] = 0f
    }

    private fun copyResolvedRadii(src: FloatArray, rtl: Boolean, outRadii: FloatArray) {
        if (!rtl) {
            for (i in 0 until 8) outRadii[i] = src[i]
        } else {
            outRadii[0] = src[2]
            outRadii[1] = src[3]
            outRadii[2] = src[0]
            outRadii[3] = src[1]
            outRadii[4] = src[6]
            outRadii[5] = src[7]
            outRadii[6] = src[4]
            outRadii[7] = src[5]
        }
    }

    /** Adds outer margin, in px. */
    public fun addMargin(left: Int, top: Int, right: Int, bottom: Int) {
        if (left == 0 && top == 0 && right == 0 && bottom == 0) return
        val e = ext()
        e.marginLeft += left
        e.marginTop += top
        e.marginRight += right
        e.marginBottom += bottom
    }

    internal val marginLeft: Int
        get() = ext?.marginLeft ?: 0

    internal val marginTop: Int
        get() = ext?.marginTop ?: 0

    internal val marginRight: Int
        get() = ext?.marginRight ?: 0

    internal val marginBottom: Int
        get() = ext?.marginBottom ?: 0

    // --- Shape, gradient, elevation (cold: in the extension) ---------------------------------

    /** Rounds the background's corners (px: top-left, top-right, bottom-right, bottom-left). */
    public fun setCornerRadii(
        topLeft: Float,
        topRight: Float,
        bottomRight: Float,
        bottomLeft: Float,
    ) {
        backgroundShape = SHAPE_ROUNDED
        ext().cornerRadii =
            floatArrayOf(
                topLeft,
                topLeft,
                topRight,
                topRight,
                bottomRight,
                bottomRight,
                bottomLeft,
                bottomLeft,
            )
        invalidateDraw()
    }

    /** Whether this node clips its content and children in the draw phase. */
    public val isClipped: Boolean
        get() = has(F_CLIP)

    /** Clip shape when [isClipped] is true: [SHAPE_RECT], [SHAPE_CIRCLE] or [SHAPE_ROUNDED]. */
    public val clipShape: Int
        get() = ext?.clipShape ?: SHAPE_RECT

    /**
     * Clips content and children to [shape] ([SHAPE_RECT] or [SHAPE_CIRCLE]) at this point in the
     * modifier chain (draw phase).
     */
    public fun setClip(shape: Int) {
        val e = ext()
        set(F_CLIP, true)
        e.clipShape = shape
        e.clipRadii = null
        recordClipPosition(e)
        if (has(F_DRAWN)) invalidateDraw()
    }

    /**
     * Clips content and children to a rounded rectangle with corner radii in px (top-left,
     * top-right, bottom-right, bottom-left) at this point in the modifier chain (draw phase).
     */
    public fun setClipRadii(
        topLeft: Float,
        topRight: Float,
        bottomRight: Float,
        bottomLeft: Float,
    ) {
        val e = ext()
        set(F_CLIP, true)
        e.clipShape = SHAPE_ROUNDED
        e.clipRadii =
            floatArrayOf(
                topLeft,
                topLeft,
                topRight,
                topRight,
                bottomRight,
                bottomRight,
                bottomLeft,
                bottomLeft,
            )
        recordClipPosition(e)
        if (has(F_DRAWN)) invalidateDraw()
    }

    private fun recordClipPosition(e: NodeExt) {
        e.clipInsetLeft = paddingLeft
        e.clipInsetTop = paddingTop
        e.clipInsetRight = paddingRight
        e.clipInsetBottom = paddingBottom
        e.clipBeforeBackground =
            background == 0 && !e.hasGradient && e.brushBackground == null && !has(F_HAS_BG)
        e.clipBeforeBorder = e.borderWidth <= 0f
    }

    /**
     * Marks that a background modifier was applied at this position in the chain (even if its
     * initial live color is 0).
     */
    internal fun markBackground(stage: Int = -1) {
        set(F_HAS_BG, true)
        if (stage >= 0) ext().bgStage = stage
    }

    /**
     * Adds custom drawing to this node: [behind] (after the background, or under it when the
     * drawing came first in the modifier chain; several are drawn in chain order) or [withContent]
     * (around its content and children; one per node), in its box at [stage] of the chain. All of a
     * node's blocks are tracked by one reaction, made on first use by [makeReaction] in the
     * mounting owner (so it is disposed with the node): what they read re-records only this node.
     */
    internal fun setDraw(
        behind: (crow.ui.DrawScope.() -> Unit)?,
        withContent: (crow.ui.ContentDrawScope.() -> Unit)?,
        stage: Int,
        density: Float,
        owner: crow.signals.Owner? = crow.signals.currentOwner(),
        makeReaction: () -> crow.signals.Reaction,
    ) {
        val e = ext()
        val mountOwner = crow.signals.currentOwner()
        val drawOwner = owner ?: mountOwner
        if (e.nodeOwner == null) e.nodeOwner = mountOwner ?: drawOwner
        if (behind != null) {
            val belowBackground =
                !has(F_HAS_BG) && background == 0 && !e.hasGradient && e.brushBackground == null
            (e.drawEntries ?: ArrayList<DrawEntry>(1).also { e.drawEntries = it }).add(
                DrawEntry(behind, stage, belowBackground, drawOwner)
            )
        }
        if (withContent != null) {
            require(e.drawWithContent == null) {
                "One drawWithContent per node: draw both parts in one block"
            }
            e.drawWithContent = withContent
            e.drawWithContentOwner = drawOwner
            e.contentStage = stage
        }
        e.drawDensity = density
        if (e.drawReaction == null) e.drawReaction = makeReaction()
        invalidateDraw()
    }

    /** Whether an [crow.ui.Indication] has already been installed on this node. */
    internal val hasIndication: Boolean
        get() = ext?.indication != null

    /**
     * Installs [indication] with its per-node [state] at [stage] of the modifier chain, drawn in
     * this node's tracked draw pass over the background and under the content (see `drawSelfBody`).
     */
    internal fun setIndication(
        indication: crow.ui.Indication,
        state: crow.ui.InteractionState,
        stage: Int,
        density: Float,
        makeReaction: () -> crow.signals.Reaction,
    ) {
        val e = ext()
        val owner = crow.signals.currentOwner()
        e.indicationOwner = owner
        if (e.handlerOwner == null) e.handlerOwner = owner
        e.interactionState?.pause()
        e.indication = indication
        e.interactionState = state
        e.indicationStage = stage
        e.drawDensity = density
        if (e.drawReaction == null) e.drawReaction = makeReaction()
        invalidateDraw()
    }

    internal fun setShadowStage(stage: Int) {
        if (stage >= 0) ext().shadowStage = stage
    }

    internal fun setClipStage(stage: Int) {
        if (stage >= 0) ext().clipStage = stage
    }

    internal fun setBorderStage(stage: Int) {
        if (stage >= 0) ext().borderStage = stage
    }

    internal fun setClickStage(stage: Int) {
        if (stage >= 0) ext().clickStage = stage
    }

    internal fun setSizeChangedStage(stage: Int) {
        if (stage >= 0) ext().sizeChangedStage = stage
    }

    internal fun setPlacedStage(stage: Int) {
        if (stage >= 0) ext().placedStage = stage
    }

    internal fun setGlobalPosStage(stage: Int) {
        if (stage >= 0) ext().globalPosStage = stage
    }

    /** Border stroke width in px; 0 means no border. */
    public val borderWidth: Float
        get() = ext?.borderWidth ?: 0f

    /** ARGB border stroke color; 0 means none. */
    public val borderColor: Int
        get() = ext?.borderColor ?: 0

    /** Border shape: [SHAPE_RECT], [SHAPE_CIRCLE] or [SHAPE_ROUNDED]. */
    public val borderShape: Int
        get() = ext?.borderShape ?: SHAPE_RECT

    /**
     * Sets a border stroke of [widthPx] and [color] in [shape] ([SHAPE_RECT] or [SHAPE_CIRCLE]),
     * drawn inside the box.
     */
    public fun setBorder(widthPx: Float, color: Int, shape: Int = SHAPE_RECT) {
        val e = ext()
        e.borderWidth = widthPx
        e.borderColor = color
        e.borderShape = shape
        e.borderRadii = null
        if (has(F_DRAWN)) invalidateDraw()
    }

    /**
     * Sets a rounded border stroke of [widthPx] and [color] with corner radii in px (top-left,
     * top-right, bottom-right, bottom-left).
     */
    public fun setBorderRadii(
        widthPx: Float,
        color: Int,
        topLeft: Float,
        topRight: Float,
        bottomRight: Float,
        bottomLeft: Float,
    ) {
        val e = ext()
        e.borderWidth = widthPx
        e.borderColor = color
        e.borderShape = SHAPE_ROUNDED
        e.borderRadii =
            floatArrayOf(
                topLeft,
                topLeft,
                topRight,
                topRight,
                bottomRight,
                bottomRight,
                bottomLeft,
                bottomLeft,
            )
        if (has(F_DRAWN)) invalidateDraw()
    }

    /** Post-placement size-change callback, or null. */
    public val onSizeChanged: ((width: Int, height: Int) -> Unit)?
        get() = ext?.onSizeChanged

    /**
     * Registers [callback] to be called on the UI thread with the node's box size in px after any
     * measure that changed it (dispatched after placement, never during measure itself).
     */
    public fun onSizeChanged(callback: (width: Int, height: Int) -> Unit) {
        addOnSizeChanged(callback, crow.signals.currentOwner())
    }

    internal fun addOnSizeChanged(
        callback: (width: Int, height: Int) -> Unit,
        owner: crow.signals.Owner?,
    ) {
        val e = ext()
        val own = e.adoptHandlerOwner(owner)
        val bound: (Int, Int) -> Unit =
            if (own == null) callback else { w, h -> runOwned(own) { callback(w, h) } }
        val prev = e.onSizeChanged
        e.onSizeChanged =
            if (prev == null) bound
            else
                { w, h ->
                    prev(w, h)
                    bound(w, h)
                }
    }

    /** Post-placement position-and-size callback (position in parent), or null. */
    public val onPlaced: ((x: Int, y: Int, width: Int, height: Int) -> Unit)?
        get() = ext?.onPlaced

    /**
     * Registers [callback] to be called on the UI thread with the node's position in its parent and
     * box size in px after placement whenever any of them changes (never during measure or
     * placement).
     */
    public fun onPlaced(callback: (x: Int, y: Int, width: Int, height: Int) -> Unit) {
        addOnPlaced(callback, crow.signals.currentOwner())
    }

    internal fun addOnPlaced(
        callback: (x: Int, y: Int, width: Int, height: Int) -> Unit,
        owner: crow.signals.Owner?,
    ) {
        val e = ext()
        val own = e.adoptHandlerOwner(owner)
        val bound: (Int, Int, Int, Int) -> Unit =
            if (own == null) callback
            else { px, py, w, h -> runOwned(own) { callback(px, py, w, h) } }
        val prev = e.onPlaced
        e.onPlaced =
            if (prev == null) bound
            else
                { px, py, w, h ->
                    prev(px, py, w, h)
                    bound(px, py, w, h)
                }
    }

    /**
     * Post-placement / post-scroll global position-and-size callback (position in host), or null.
     */
    public val onGloballyPositioned: ((rootX: Int, rootY: Int, width: Int, height: Int) -> Unit)?
        get() = ext?.onGloballyPositioned

    /**
     * Registers [callback] to be called on the UI thread with the node's position in the host
     * (including ancestor scroll offsets) and box size in px whenever any of them changes (never
     * during measure or placement).
     */
    public fun onGloballyPositioned(
        callback: (rootX: Int, rootY: Int, width: Int, height: Int) -> Unit
    ) {
        addOnGloballyPositioned(callback, crow.signals.currentOwner())
    }

    internal fun addOnGloballyPositioned(
        callback: (rootX: Int, rootY: Int, width: Int, height: Int) -> Unit,
        owner: crow.signals.Owner?,
    ) {
        val e = ext()
        val own = e.adoptHandlerOwner(owner)
        val bound: (Int, Int, Int, Int) -> Unit =
            if (own == null) callback
            else { rx, ry, w, h -> runOwned(own) { callback(rx, ry, w, h) } }
        val prev = e.onGloballyPositioned
        e.onGloballyPositioned =
            if (prev == null) bound
            else
                { rx, ry, w, h ->
                    prev(rx, ry, w, h)
                    bound(rx, ry, w, h)
                }
        if (prev == null) markSubtreeHasGlobalPos()
    }

    private fun markSubtreeHasGlobalPos() {
        var n: LNode? = this
        while (n != null && !n.has(F_SUBTREE_GLOBAL_POS)) {
            n.set(F_SUBTREE_GLOBAL_POS, true)
            n = n.parent
        }
    }

    private fun queuePlaced() {
        if (!has(F_PLACED_QUEUED)) {
            set(F_PLACED_QUEUED, true)
            pendingPlaced.add(this)
        }
    }

    private fun queueGlobalPosition() {
        if (!has(F_GLOBAL_POS_QUEUED)) {
            set(F_GLOBAL_POS_QUEUED, true)
            pendingGlobalPos.add(this)
        }
    }

    /**
     * Queues every non-dormant descendant (and optionally [includeSelf]) with an
     * [onGloballyPositioned] callback, pruning subtrees with no listeners. Returns true if any
     * listener still exists in this subtree (used to lazily clear [F_SUBTREE_GLOBAL_POS] after
     * removals).
     */
    private fun queueSubtreeGlobalPositions(includeSelf: Boolean): Boolean {
        if (!has(F_SUBTREE_GLOBAL_POS)) return false
        if (has(F_DORMANT)) return true
        var any = false
        if (ext?.onGloballyPositioned != null) {
            any = true
            if (includeSelf) queueGlobalPosition()
        }
        val list = children
        if (list != null) {
            for (i in 0 until list.size) {
                val c = list[i]
                if (
                    c.has(F_SUBTREE_GLOBAL_POS) && c.queueSubtreeGlobalPositions(includeSelf = true)
                ) {
                    any = true
                }
            }
        }
        if (!any) set(F_SUBTREE_GLOBAL_POS, false)
        return any
    }

    private fun notifyScrollGlobalPositions() {
        if (!has(F_SUBTREE_GLOBAL_POS)) return
        queueSubtreeGlobalPositions(includeSelf = false)
        if (measuringDepth == 0 && placingDepth == 0 && pendingGlobalPos.isNotEmpty()) {
            dispatchLayoutCallbacks()
        }
    }

    /** Fills the background with a vertical gradient from [top] to [bottom] (draw phase). */
    public fun setVerticalGradient(top: Int, bottom: Int) {
        val e = ext()
        if (e.gradientTop == top && e.gradientBottom == bottom && e.hasGradient) return
        e.hasGradient = true
        e.gradientTop = top
        e.gradientBottom = bottom
        invalidateDraw()
    }

    /**
     * Sets a [crow.ui.Brush] background on this node. When [alwaysTrack] is true or [brush] is a
     * [crow.ui.ShaderBrush], ensures the node's single draw reaction exists (created in the
     * mounting owner by [makeReaction]) so `uniforms` reads re-record only this node.
     */
    internal fun setBrushBackground(
        brush: crow.ui.Brush,
        makeReaction: () -> crow.signals.Reaction,
        alwaysTrack: Boolean,
    ) {
        val e = ext()
        if (e.nodeOwner == null) e.nodeOwner = crow.signals.currentOwner()
        val changed = e.brushBackground !== brush
        e.brushBackground = brush
        if ((alwaysTrack || brush is crow.ui.ShaderBrush) && e.drawReaction == null) {
            e.drawReaction = makeReaction()
        }
        if (changed && has(F_DRAWN)) invalidateDraw()
    }

    /** Lazily allocates this node's per-node shader cache (gradients and AGSL RuntimeShaders). */
    internal fun obtainShaderCache(): PlatformShaderCache {
        val e = ext()
        return e.shaderCache ?: createPlatformShaderCache(this).also { e.shaderCache = it }
    }

    /** This node's shader cache, or null if no brush has been drawn on it yet. */
    internal val shaderCache: PlatformShaderCache?
        get() = ext?.shaderCache

    /**
     * Casts the platform's shadow (ambient and spot) of [elevationPx] under the background's shape.
     * The node then draws through its own layer, whose outline is that shape.
     */
    public fun setElevation(elevationPx: Float) {
        val e = ext()
        if (e.elevation == elevationPx) return
        val l = e.layer
        if (l != null && e.elevation > 0f && elevationPx > 0f && supportsHardwareLayers()) {
            // Only the height changed (an animation): a RenderNode property, nothing re-recorded.
            e.elevation = elevationPx
            setPlatformLayerElevation(l, elevationPx)
            hostOf(this)?.hostInvalidateLayers()
            return
        }
        e.elevation = elevationPx
        if (elevationPx > 0f) set(F_PROMOTE, true)
        set(F_LAYER_DIRTY, true)
        invalidateDraw()
    }

    /** The shadow's elevation in px (0: none). */
    public val elevationPx: Float
        get() = ext?.elevation ?: 0f

    /** A filling width takes this fraction of the available width (fillMaxWidth(0.5f)). */
    public var widthFraction: Float
        get() = ext?.widthFraction ?: 1f
        set(value) {
            if (value == widthFraction) return
            ext().widthFraction = value
            invalidateLayout()
        }

    /**
     * How a linear container distributes leftover main-axis space: one of the ARRANGE_* constants,
     * with [spacing] px between children.
     */
    public fun setArrangement(arrangement: Int, spacing: Int) {
        val e = ext()
        e.arrangement = arrangement
        e.spacing = spacing
        invalidateLayout()
    }

    /**
     * Overrides the enclosing [BOX]'s [contentAlignment] for this child
     * (`Modifier.align(Alignment)`).
     */
    public fun setChildAlignBox(alignment: Int) {
        val e = ext()
        if (e.childAlignBox == alignment) return
        e.childAlignBox = alignment
        parent?.invalidateLayout()
    }

    /**
     * Overrides the enclosing [ROW] or flow row's vertical alignment for this child
     * (`Modifier.align(Alignment.Vertical)`).
     */
    public fun setChildAlignVertical(alignment: Int) {
        val e = ext()
        if (e.childAlignVertical == alignment) return
        e.childAlignVertical = alignment
        parent?.invalidateLayout()
    }

    /**
     * Overrides the enclosing [COLUMN] or flow column's horizontal alignment for this child
     * (`Modifier.align(Alignment.Horizontal)`).
     */
    public fun setChildAlignHorizontal(alignment: Int) {
        val e = ext()
        if (e.childAlignHorizontal == alignment) return
        e.childAlignHorizontal = alignment
        parent?.invalidateLayout()
    }

    /**
     * Explicit layout direction override for tests and [crow.ui.WithLayoutDirection] island roots.
     * Reading returns the explicit override if set, otherwise the host's direction (for root nodes)
     * or `false` (for inheriting nodes without allocating [NodeExt]). Writing stamps an explicit
     * three-state direction so LTR islands inside an RTL subtree stay LTR.
     */
    internal var isRtl: Boolean
        get() =
            if (has(F_DIR_EXPLICIT)) ext?.explicitRtl == true else (ext?.host?.hostIsRtl == true)
        set(value) {
            setExplicitRtl(value)
        }

    /**
     * Stamps an explicit layout direction ([rtl]) on this node; descendants inherit unless
     * overridden.
     */
    internal fun setExplicitRtl(rtl: Boolean) {
        val e = ext()
        if (has(F_DIR_EXPLICIT) && e.explicitRtl == rtl) return
        set(F_DIR_EXPLICIT, true)
        e.explicitRtl = rtl
        if (!neverMeasured) {
            markSubtreeDirty()
            invalidateLayout()
            invalidateDraw()
        }
    }

    /**
     * Invalidates layout and drawing across the tree when the host's layout direction flips live.
     */
    internal fun onHostDirectionChanged() {
        markSubtreeDirty()
        invalidateLayout()
        invalidateDraw()
    }

    /**
     * Resolves effective RTL: nearest explicit direction up the tree, else the host's direction.
     */
    internal fun effectiveRtl(): Boolean {
        var cur: LNode? = this
        while (cur != null) {
            if (cur.has(F_DIR_EXPLICIT)) return cur.ext?.explicitRtl == true
            cur.ext?.host?.let {
                return it.hostIsRtl
            }
            cur = cur.parent
        }
        return false
    }

    /** True for zero-size region anchors and hidden/dormant nodes, which take no space or gaps. */
    internal val isExcludedFromArrangement: Boolean
        get() = isAnchor || has(F_HIDDEN) || has(F_DORMANT)

    /**
     * Child's per-child vertical alignment override (`Modifier.align(Alignment.Vertical)`), or
     * [ALIGN_UNSET].
     */
    internal val childAlignVerticalOverride: Int
        get() = ext?.childAlignVertical ?: ALIGN_UNSET

    /**
     * Child's per-child horizontal alignment override (`Modifier.align(Alignment.Horizontal)`), or
     * [ALIGN_UNSET].
     */
    internal val childAlignHorizontalOverride: Int
        get() = ext?.childAlignHorizontal ?: ALIGN_UNSET

    /**
     * Makes this node able to take focus ([FocusManager]), or not: `Modifier.focusable` for a node
     * that takes keys or shows a tooltip without being clickable (clickable nodes are focusable
     * already).
     */
    public fun setFocusable(focusable: Boolean = true) {
        if (has(F_FOCUSABLE) == focusable) return
        set(F_FOCUSABLE, focusable)
        if (!focusable) hostOf(this)?.hostFocus?.release(this)
    }

    /** Roving focus group this item belongs to, if any (used by [FocusManager] for Tab order). */
    internal var rovingGroup: RovingGroupDelegate?
        get() = ext?.rovingGroup
        set(value) {
            if (value == null) ext?.rovingGroup = null else ext().rovingGroup = value
        }

    /** Roving focus group owned by this container node, if any (Tab-order sentinel). */
    internal var rovingContainer: RovingGroupDelegate?
        get() = ext?.rovingContainer
        set(value) {
            if (value == null) ext?.rovingContainer = null else ext().rovingContainer = value
        }

    /**
     * Clears focus (and so the keyboard) when hiding this subtree left the focused node
     * unreachable.
     */
    private fun releaseFocusIfUnreachable() {
        val focus = hostOf(this)?.hostFocus ?: return
        val f = focus.focused ?: return
        if (!f.canTakeFocus) focus.release(f)
    }

    /**
     * Whether this node can take focus now: focusable, enabled, attached, and not hidden, dormant
     * or inert.
     */
    internal val canTakeFocus: Boolean
        get() {
            if (!focusable) return false
            var node: LNode? = this
            while (node != null) {
                if (
                    node.has(F_HIDDEN) ||
                        node.has(F_DORMANT) ||
                        node.has(F_INERT_ANY) ||
                        node.isUnplaced
                )
                    return false
                if (node.parent == null) return node.host != null
                node = node.parent
            }
            return false
        }

    /**
     * Whether a toggleable node ([ROLE_CHECKBOX], [ROLE_SWITCH], [ROLE_RADIO]) is checked:
     * [CHECKED], [UNCHECKED], or [NOT_CHECKABLE] for everything else. Read by accessibility
     * services.
     */
    public var checked: Int
        get() = ext?.checked ?: NOT_CHECKABLE
        set(value) {
            if (value == checked) return
            ext().checked = value
            notifyAccessibilityChange()
        }

    internal val clickOwner: crow.signals.Owner?
        get() = ext?.clickOwner

    /**
     * Records [owner] (or the current one) as this node's handler owner if it has none, and returns
     * it when it differs, so a callback added by another modifier on the same node still runs under
     * the owner it was created in (`CORE-COMPLETION.md` §3.2).
     */
    private fun NodeExt.adoptHandlerOwner(owner: crow.signals.Owner?): crow.signals.Owner? {
        val resolved = owner ?: crow.signals.currentOwner()
        if (handlerOwner == null) handlerOwner = resolved
        return resolved?.takeIf { it !== handlerOwner }
    }

    private inline fun <R> runOwned(owner: crow.signals.Owner, crossinline block: () -> R): R =
        if (owner.isDisposed) block() else crow.signals.runWithOwner(owner) { block() }

    /** Sets only the click handler: not focusable, no role (an overlay's outside-tap catcher). */
    internal fun setClickHandler(onClick: (() -> Unit)?) {
        val e = ext()
        e.onClick = onClick
        if (onClick != null) e.clickOwner = crow.signals.currentOwner()
    }

    /** Makes this node clickable: click handler, focusable, semantics role (unless already set). */
    public fun clickable(role: Int = ROLE_BUTTON, onClick: () -> Unit) {
        setClickable(role = role, onClick = onClick, owner = crow.signals.currentOwner())
    }

    internal fun setClickable(
        role: Int = ROLE_BUTTON,
        onClick: () -> Unit,
        owner: crow.signals.Owner? = crow.signals.currentOwner(),
    ) {
        val e = ext()
        e.onClick = onClick
        e.clickOwner = owner ?: crow.signals.currentOwner()
        if (e.role == ROLE_NONE) e.role = role
        set(F_FOCUSABLE, true)
    }

    /** Configures combined-click options (long click, double click, labels, enabled state). */
    internal fun setCombinedClickOptions(
        enabled: Boolean,
        clickLabel: String?,
        onLongClick: (() -> Unit)?,
        longClickLabel: String?,
        onDoubleClick: (() -> Unit)?,
        doubleClickLabel: String?,
        hapticOnLongClick: Boolean,
        owner: crow.signals.Owner? = crow.signals.currentOwner(),
    ) {
        val e = ext()
        if (e.clickOwner == null && (onLongClick != null || onDoubleClick != null)) {
            e.clickOwner = owner ?: crow.signals.currentOwner()
        }
        isDisabled = !enabled
        e.clickLabel = clickLabel
        if (onLongClick != null) {
            e.onLongClick = onLongClick
            e.longClickLabel = longClickLabel
            e.touchLongClick = true
            e.hapticOnLongClick = hapticOnLongClick
        }
        if (onDoubleClick != null) {
            e.onDoubleClick = onDoubleClick
            e.doubleClickLabel = doubleClickLabel
        }
        notifyAccessibilityChange()
    }

    internal fun captureHandlerOwner() {
        val e = ext()
        if (e.handlerOwner == null) e.handlerOwner = crow.signals.currentOwner()
    }

    /**
     * Runs a click, long-click, or double-click callback for this node in the committed
     * [crow.signals.handlerView] under the [crow.signals.Owner] captured by its click modifier (if
     * still live), falling back to [NodeExt.handlerOwner] when only general handlers were set.
     */
    internal inline fun <R> invokeClickHandler(crossinline block: () -> R): R {
        val owner = ext?.let { it.clickOwner ?: it.handlerOwner }
        return if (owner != null && !owner.isDisposed) {
            crow.signals.runWithOwner(owner) { crow.signals.handlerView { block() } }
        } else {
            crow.signals.handlerView { block() }
        }
    }

    /**
     * Runs an input, layout, or accessibility callback for this node in the committed
     * [crow.signals.handlerView] under the [crow.signals.Owner] that attached its handlers (if
     * still live), so context lookups such as `router()` or `LocalQueryClient.current` work inside
     * event handlers without capturing.
     */
    internal inline fun <R> invokeHandler(crossinline block: () -> R): R {
        val owner = ext?.let { it.handlerOwner ?: it.clickOwner }
        return if (owner != null && !owner.isDisposed) {
            crow.signals.runWithOwner(owner) { crow.signals.handlerView { block() } }
        } else {
            crow.signals.handlerView { block() }
        }
    }

    // --- Invalidation -------------------------------------------------------------------

    /** Requests a new layout pass for this node and its ancestors (layout-phase change). */
    public fun invalidateLayout() {
        // A linear container that changes itself (children added or removed, padding) lays out all
        // children again.
        if (isLinear) set(F_CHILDREN_CLEAN, false)
        var node: LNode = this
        node.set(F_LAYOUT_DIRTY, true)
        node.clearIntrinsicCache()
        while (true) {
            val p = node.parent ?: break
            if (p.isLinear) p.noteDirtyChild(node)
            if (p.has(F_LAYOUT_DIRTY)) break
            p.set(F_LAYOUT_DIRTY, true)
            p.clearIntrinsicCache()
            node = p
        }
        contentChanged()?.let {
            val fromOverlay = isInOverlayLayer(it)
            it.hostRequestLayoutOnce(fromOverlay)
            it.hostInvalidateOnce(fromOverlay)
        }
    }

    /**
     * Marks layout dirty up the ancestor chain and dirties the enclosing recording (never only this
     * node's own layer, since the parent's display list decides whether to emit or omit this node).
     * Does not increment [NodeExt.contentChanges], so tab switches don't spuriously promote screen
     * roots to layers.
     */
    private fun visibilityChanged() {
        if (isLinear) set(F_CHILDREN_CLEAN, false)
        var node: LNode = this
        node.set(F_LAYOUT_DIRTY, true)
        node.clearIntrinsicCache()
        while (true) {
            val p = node.parent ?: break
            if (p.isLinear) p.noteDirtyChild(node)
            if (p.has(F_LAYOUT_DIRTY)) break
            p.set(F_LAYOUT_DIRTY, true)
            p.clearIntrinsicCache()
            node = p
        }
        if (!has(F_HIDDEN) && !has(F_DORMANT) && ext?.layer != null) {
            queueLayerDirty(this)
        }
        markEnclosingDirty(this)?.let {
            val fromOverlay = isInOverlayLayer(it)
            it.hostRequestLayoutOnce(fromOverlay)
            it.hostInvalidateOnce(fromOverlay)
        }
    }

    private fun clearIntrinsicCache() {
        val cache = ext?.intrinsicCache ?: return
        cache[0] = INTRINSIC_CACHE_EMPTY
        cache[2] = INTRINSIC_CACHE_EMPTY
        cache[4] = INTRINSIC_CACHE_EMPTY
        cache[6] = INTRINSIC_CACHE_EMPTY
    }

    /** Requests a redraw without re-measuring (draw-phase change). */
    public fun invalidateDraw() {
        val e = ext()
        if (e.layer != null) {
            // Only this layer is re-recorded; the host's recording, which draws it, stays valid.
            markLayerDirty(this)?.let { it.hostInvalidateLayers(isInOverlayLayer(it)) }
            return
        }
        if (++e.contentChanges >= PROMOTE_AFTER && supportsHardwareLayers()) set(F_PROMOTE, true)
        invalidateEnclosing(this)
    }

    /** Re-records the smallest recording that contains [from]'s drawing and requests a frame. */
    internal fun invalidateEnclosing(from: LNode) {
        var node = from
        while (true) {
            val p =
                node.parent
                    ?: return node.host?.let { it.hostInvalidateOnce(from.isInOverlayLayer(it)) }
                        ?: Unit
            val pe = p.ext
            if (pe != null) {
                val chunked = markChunkDirty(pe, node)
                if (pe.layer != null) {
                    markLayerDirty(p)?.let { it.hostInvalidateLayers(from.isInOverlayLayer(it)) }
                    return
                }
                if (chunked) {
                    hostOf(p)?.let {
                        it.hostInvalidateOnce(from.isInOverlayLayer(it))
                    } // chunks are recorded while the host records
                    return
                }
            }
            node = p
        }
    }

    /** True when this node sits inside [host]'s overlay layer (above the main screen tree). */
    internal fun isInOverlayLayer(host: PlatformHost): Boolean {
        val ol = host.hostOverlayLayerRoot ?: return false
        var cur: LNode? = this
        while (cur != null) {
            if (cur === ol) return true
            cur = cur.parent
        }
        return false
    }

    // --- Layer properties (RFC §12) ------------------------------------------------------

    /**
     * Opacity, translation (px), scale and rotation (degrees clockwise, both about the center)
     * applied by the renderer when it draws this node: changing them re-records and re-measures
     * nothing, which is what an animation writes every frame. The node draws through its own layer
     * from then on (API 29+; older versions re-record the enclosing recording with the transform).
     * Hit-testing ignores the translation, as Compose's does for an in-flight transition's ghost.
     */
    public fun setLayerProperties(
        alpha: Float = 1f,
        translationX: Float = 0f,
        translationY: Float = 0f,
        scaleX: Float = 1f,
        scaleY: Float = 1f,
        rotation: Float = 0f,
        transformOriginX: Float = 0.5f,
        transformOriginY: Float = 0.5f,
        rotationX: Float = 0f,
        rotationY: Float = 0f,
        cameraDistance: Float = 8f,
        cornerTopStart: Float = 0f,
        cornerTopEnd: Float = 0f,
        cornerBottomEnd: Float = 0f,
        cornerBottomStart: Float = 0f,
        scrimAlpha: Float = 0f,
        scrimColor: Int = 0xFF000000.toInt(),
        shadowElevation: Float = 0f,
        edgeShadowAlpha: Float = 0f,
        zIndex: Float = 0f,
        compositingStrategy: crow.ui.CompositingStrategy = crow.ui.CompositingStrategy.Auto,
    ) {
        val e = ext()
        val offscreen = compositingStrategy == crow.ui.CompositingStrategy.Offscreen
        val clampedScrim = scrimAlpha.coerceIn(0f, 1f)
        val clampedEdgeShadow = edgeShadowAlpha.coerceIn(0f, 1f)
        val safeCamera = if (cameraDistance > 0f) cameraDistance else 8f
        val safeElevation = if (shadowElevation > 0f) shadowElevation else 0f
        val cTS = if (cornerTopStart > 0f) cornerTopStart else 0f
        val cTE = if (cornerTopEnd > 0f) cornerTopEnd else 0f
        val cBE = if (cornerBottomEnd > 0f) cornerBottomEnd else 0f
        val cBS = if (cornerBottomStart > 0f) cornerBottomStart else 0f
        if (
            e.hasLayerProps &&
                e.layerAlpha == alpha &&
                e.layerTx == translationX &&
                e.layerTy == translationY &&
                e.layerScaleX == scaleX &&
                e.layerScaleY == scaleY &&
                e.layerRotation == rotation &&
                e.layerPivotX == transformOriginX &&
                e.layerPivotY == transformOriginY &&
                e.layerRotationX == rotationX &&
                e.layerRotationY == rotationY &&
                e.layerCameraDistance == safeCamera &&
                e.layerCornerTopStart == cTS &&
                e.layerCornerTopEnd == cTE &&
                e.layerCornerBottomEnd == cBE &&
                e.layerCornerBottomStart == cBS &&
                e.layerScrimAlpha == clampedScrim &&
                e.layerScrimColor == scrimColor &&
                e.layerShadowElevation == safeElevation &&
                e.layerEdgeShadowAlpha == clampedEdgeShadow &&
                e.layerZIndex == zIndex &&
                e.layerOffscreen == offscreen
        ) {
            return
        }
        val zChanged = e.layerZIndex != zIndex
        val overlayDecorChanged =
            (e.layerScrimAlpha > 0f) != (clampedScrim > 0f) ||
                e.layerScrimAlpha != clampedScrim ||
                e.layerScrimColor != scrimColor ||
                (e.layerEdgeShadowAlpha > 0f) != (clampedEdgeShadow > 0f) ||
                e.layerEdgeShadowAlpha != clampedEdgeShadow ||
                (e.layerShadowElevation > 0f) != (safeElevation > 0f)
        e.layerRotation = rotation
        e.layerRotationX = rotationX
        e.layerRotationY = rotationY
        e.layerCameraDistance = safeCamera
        e.layerPivotX = transformOriginX
        e.layerPivotY = transformOriginY
        e.layerCornerTopStart = cTS
        e.layerCornerTopEnd = cTE
        e.layerCornerBottomEnd = cBE
        e.layerCornerBottomStart = cBS
        e.layerScrimAlpha = clampedScrim
        e.layerScrimColor = scrimColor
        e.layerShadowElevation = safeElevation
        e.layerEdgeShadowAlpha = clampedEdgeShadow
        e.layerZIndex = zIndex
        e.layerOffscreen = offscreen
        e.hasLayerProps = true
        e.layerAlpha = alpha
        e.layerTx = translationX
        e.layerTy = translationY
        e.layerScaleX = scaleX
        e.layerScaleY = scaleY
        if (supportsHardwareLayers()) {
            val l = e.layer
            if (l != null) {
                applyPlatformLayerProperties(this, l, e)
                if (zChanged || overlayDecorChanged) {
                    invalidateEnclosing(this)
                } else {
                    hostOf(this)?.let { it.hostInvalidateLayers(isInOverlayLayer(it)) }
                }
                return
            }
            set(F_PROMOTE, true)
        }
        invalidateEnclosing(
            this
        ) // the enclosing recording starts drawing this node through its layer
    }

    /**
     * Applies an additive layer-phase bounds translation ([tx], [ty]) in pixels without clobbering
     * user `Modifier.graphicsLayer` properties (`alpha`, `scaleX`, `rotation`, `translationX`,
     * etc.).
     */
    internal fun setBoundsTranslation(tx: Float, ty: Float) {
        val e = ext
        if (e == null && tx == 0f && ty == 0f) return
        val extObj = ext()
        if (
            extObj.boundsTx == tx &&
                extObj.boundsTy == ty &&
                (extObj.hasLayerProps || (tx == 0f && ty == 0f))
        )
            return
        extObj.boundsTx = tx
        extObj.boundsTy = ty
        if (tx != 0f || ty != 0f) extObj.hasLayerProps = true
        if (supportsHardwareLayers()) {
            val l = extObj.layer
            if (l != null) {
                applyPlatformLayerProperties(this, l, extObj)
                hostOf(this)?.let { it.hostInvalidateLayers(isInOverlayLayer(it)) }
                return
            }
            if (tx != 0f || ty != 0f) set(F_PROMOTE, true)
        }
        invalidateEnclosing(this)
    }

    /**
     * Applies a hardware layer-phase Gaussian blur of [radiusPx] pixels (API 31+ `RenderEffect`) to
     * this node's subtree with zero subtree re-recording or relayout. Passing `<= 0f` clears the
     * blur effect.
     */
    public fun setLayerBlur(radiusPx: Float) {
        val clamped = if (radiusPx > 0f) radiusPx else 0f
        val existing = ext
        if (existing == null && clamped == 0f) return
        val e = ext()
        if (e.layerBlurRadiusPx == clamped && (e.hasLayerProps || clamped == 0f)) return
        e.layerBlurRadiusPx = clamped
        if (clamped > 0f) e.hasLayerProps = true
        if (supportsHardwareLayers()) {
            val l = e.layer
            if (l != null) {
                applyPlatformLayerProperties(this, l, e)
                hostOf(this)?.let { it.hostInvalidateLayers(isInOverlayLayer(it)) }
                return
            }
            if (clamped > 0f) set(F_PROMOTE, true)
        }
        invalidateEnclosing(this)
    }

    /**
     * Applies a platform `android.graphics.RenderEffect` (API 31+, such as a custom AGSL
     * `RuntimeShader` post-processing effect) to this node's hardware layer, or clears it when
     * `null`.
     */
    internal fun setLayerRenderEffect(effect: Any?) {
        val existing = ext
        if (existing == null && effect == null) return
        val e = ext()
        if (e.layerRenderEffect === effect && (e.hasLayerProps || effect == null)) return
        e.layerRenderEffect = effect
        if (effect != null) e.hasLayerProps = true
        if (supportsHardwareLayers()) {
            val l = e.layer
            if (l != null) {
                applyPlatformLayerProperties(this, l, e)
                hostOf(this)?.let { it.hostInvalidateLayers(isInOverlayLayer(it)) }
                return
            }
            if (effect != null) set(F_PROMOTE, true)
        }
        invalidateEnclosing(this)
    }

    /** X coordinate of the most recent tap or long-press in this node's box coordinates. */
    internal val lastPointerLocalX: Float
        get() = extOrNull?.lastPointerLocalX ?: Float.NaN

    /** Y coordinate of the most recent tap or long-press in this node's box coordinates. */
    internal val lastPointerLocalY: Float
        get() = extOrNull?.lastPointerLocalY ?: Float.NaN

    internal fun setLastPointerLocal(x: Float, y: Float) {
        val e = ext()
        e.lastPointerLocalX = x
        e.lastPointerLocalY = y
    }

    /** Current hardware layer Gaussian blur radius in pixels (`0f` when none). */
    internal val layerBlurRadiusPx: Float
        get() = ext?.layerBlurRadiusPx ?: 0f

    /** Multi-touch transform handler installed on this node, or `null`. */
    internal val transformHandler: TransformHandler?
        get() = ext?.transformHandler

    /**
     * Registers a multi-touch transform handler (pinch-to-zoom, 2-finger pan, rotation) on this
     * node.
     */
    internal fun setTransformHandler(handler: TransformHandler?) {
        ext().transformHandler = handler
    }

    /**
     * Returns the deepest enabled, uncovered node under ([px], [py]) that owns a
     * [TransformHandler].
     */
    internal fun transformTargetAt(px: Int, py: Int): LNode? {
        if (has(F_HIDDEN) || has(F_DORMANT) || has(F_INERT_ANY) || isUnplaced) return null
        val e = ext
        val chain = e?.layoutChain
        if (chain == null) {
            if (
                px < marginLeft ||
                    py < marginTop ||
                    px >= measuredWidth - marginRight ||
                    py >= measuredHeight - marginBottom
            )
                return null
        } else {
            if (px < e.chainMinX || py < e.chainMinY || px >= e.chainMaxX || py >= e.chainMaxY)
                return null
        }
        if (outsideLayerClip(px, py)) return null
        children?.let { list ->
            val offX = childScrollOffsetX
            val offY = if (offsetsChildrenY) scrollY else 0
            for (i in list.indices.reversed()) {
                val c = list[i]
                c.transformTargetAt(px + offX - c.x - c.offsetX, py + offY - c.y - c.offsetY)?.let {
                    return it
                }
            }
        }
        val handler = extOrNull?.transformHandler
        return if (handler != null && handler.enabled) this else null
    }

    /**
     * Moves this node by ([dx], [dy]) px from where layout placed it, for drawing, hit testing,
     * accessibility and anchors alike (`Modifier.offset`): what scroll choreography writes every
     * frame (a collapsing bar, a pinned header, content glued under a bar). Like the layer
     * properties it is a RenderNode property: a change re-records and re-measures nothing.
     */
    public fun setPlacementOffset(dx: Int, dy: Int) {
        if (dx == offsetX && dy == offsetY) return
        val e = ext()
        e.placeDx = dx
        e.placeDy = dy
        layerGeometryChanged(e)
        if (e.onPlaced != null) queuePlaced()
        if (has(F_SUBTREE_GLOBAL_POS)) queueSubtreeGlobalPositions(includeSelf = true)
        if (
            measuringDepth == 0 &&
                placingDepth == 0 &&
                (pendingPlaced.isNotEmpty() || pendingGlobalPos.isNotEmpty())
        ) {
            dispatchLayoutCallbacks()
        }
    }

    /**
     * Clips this node's drawing and hit testing to its bounds minus these insets (px), in its own
     * coordinates (`Modifier.clipInsets`): a collapsing bar cut at its visible height. All zero
     * removes the clip. A RenderNode property, like [setPlacementOffset].
     */
    public fun setLayerClip(left: Int, top: Int, right: Int, bottom: Int) {
        val e = ext()
        val on = left != 0 || top != 0 || right != 0 || bottom != 0
        if (
            e.hasLayerClip == on &&
                e.layerClipLeft == left &&
                e.layerClipTop == top &&
                e.layerClipRight == right &&
                e.layerClipBottom == bottom
        )
            return
        e.hasLayerClip = on
        e.layerClipLeft = left
        e.layerClipTop = top
        e.layerClipRight = right
        e.layerClipBottom = bottom
        layerGeometryChanged(e)
    }

    /**
     * Offset or clip changed: a RenderNode property update when the node has a layer, else it gets
     * one.
     */
    private fun layerGeometryChanged(e: NodeExt) {
        if (!e.hasLayerProps) {
            // Identity layer properties: the node now draws through the transformed paths.
            e.hasLayerProps = true
            e.layerAlpha = 1f
            e.layerTx = 0f
            e.layerTy = 0f
            e.layerScaleX = 1f
            e.layerScaleY = 1f
            e.layerRotation = 0f
        }
        // No accessibility event per frame: what moves a node every frame is a scroll, which
        // already reports itself (TalkBack re-reads bounds after a scroll event).
        if (supportsHardwareLayers()) {
            val l = e.layer
            if (l != null) {
                applyPlatformLayerProperties(this, l, e)
                hostOf(this)?.let { it.hostInvalidateLayers(isInOverlayLayer(it)) }
                return
            }
            set(F_PROMOTE, true)
        }
        invalidateEnclosing(this)
    }

    /** This node's glass surface, if it is one. */
    internal val glassSurface: PlatformGlassSurface?
        get() = ext?.glass

    /** Makes this node a glass surface, or a plain one again with null (see GlassEngine). */
    internal fun setGlass(surface: PlatformGlassSurface?) {
        val e = ext()
        if (e.glass === surface) return
        addGlassBelow((if (surface != null) 1 else 0) - (if (e.glass != null) 1 else 0))
        e.glass = surface
        invalidateDraw()
    }

    /**
     * Current layer properties, `[alpha, translationX, translationY, scaleX, scaleY, rotation]`
     * (identity if never set).
     */
    public fun layerProperties(): FloatArray {
        val e = ext ?: return floatArrayOf(1f, 0f, 0f, 1f, 1f, 0f)
        return floatArrayOf(
            e.layerAlpha,
            e.layerTx + e.boundsTx,
            e.layerTy + e.boundsTy,
            e.layerScaleX,
            e.layerScaleY,
            e.layerRotation,
        )
    }

    /**
     * How this node's layer is composited, as last set through [setLayerProperties]
     * ([crow.ui.CompositingStrategy.Auto] if never set): lets tests and inspectors see whether a
     * node holds an offscreen buffer.
     */
    public val compositingStrategy: crow.ui.CompositingStrategy
        get() =
            if (ext?.layerOffscreen == true) crow.ui.CompositingStrategy.Offscreen
            else crow.ui.CompositingStrategy.Auto

    /** Binding target for `Int` node properties (see [SLOT_BACKGROUND], [SLOT_BORDER]). */
    override fun applyInt(slot: Int, value: Int) {
        when (slot) {
            SLOT_BACKGROUND -> setBackgroundColor(value)
            SLOT_BORDER -> setBorderColor(value)
        }
    }

    // --- Node animations and the overlay (RFC §12, §13) ------------------------------------

    /**
     * An overlay ARGB tint drawn over the background, clipped to the background's shape, and under
     * the content: a translucent tint for press, hover, or focus feedback, so a style never has to
     * swap the background to show an interaction. Transparent (`0`) by default.
     */
    public val overlayColor: Int
        get() = ext?.overlayColor ?: 0

    internal fun setOverlayColor(color: Int) {
        val e = ext()
        if (e.overlayColor == color) return
        e.overlayColor = color
        invalidateDraw()
    }

    /**
     * Called with true when a finger goes down on this node (after the tap timeout inside a
     * scrollable, so starting a scroll doesn't flash it) and false when the press ends, moves into
     * a drag or is cancelled. Interaction states hang off this (see `crow.style.Interaction`).
     */
    public fun setOnPressedChanged(listener: ((pressed: Boolean) -> Unit)?) {
        if (listener == null && ext == null) return
        val e = ext()
        if (listener != null && e.handlerOwner == null) e.handlerOwner = crow.signals.currentOwner()
        e.onPressedChanged = listener
    }

    /**
     * Adds an additional press-state listener without clobbering [setOnPressedChanged]; returns a
     * remover.
     */
    internal fun addOnPressedChanged(listener: (pressed: Boolean) -> Unit): () -> Unit {
        val e = ext()
        if (e.handlerOwner == null) e.handlerOwner = crow.signals.currentOwner()
        val list =
            e.extraPressedChanged
                ?: ArrayList<(Boolean) -> Unit>(1).also { e.extraPressedChanged = it }
        list += listener
        return { ext?.extraPressedChanged?.remove(listener) }
    }

    internal fun notifyPressed(
        pressed: Boolean,
        localX: Float = Float.NaN,
        localY: Float = Float.NaN,
    ) {
        if (pressed && localX.isFinite() && localY.isFinite()) {
            ext?.interactionState?.setPendingPressPoint(localX, localY)
        }
        ext?.onPressedChanged?.let { cb -> invokeHandler { cb(pressed) } }
        val extras = ext?.extraPressedChanged ?: return
        for (i in extras.indices.reversed()) {
            val cb = extras.getOrNull(i) ?: continue
            invokeHandler { cb(pressed) }
        }
    }

    /**
     * Calls [listener] when a pointer (mouse, stylus, trackpad) enters or leaves this node; nodes
     * with listeners take hover whether or not they're clickable, and an ancestor stays hovered
     * while the pointer is over its child. Several modifiers can listen on one node (a control's
     * interaction state and a tooltip trigger): call the returned function to stop.
     */
    internal fun addOnHoveredChanged(listener: (hovered: Boolean) -> Unit): () -> Unit =
        addOnHoveredChangedWithOwner(listener, crow.signals.currentOwner())

    internal fun addOnHoveredChangedWithOwner(
        listener: (hovered: Boolean) -> Unit,
        owner: crow.signals.Owner?,
    ): () -> Unit {
        val e = ext()
        val own = e.adoptHandlerOwner(owner)
        val bound: (Boolean) -> Unit =
            if (own == null) listener else { hovered -> runOwned(own) { listener(hovered) } }
        val list =
            e.onHoveredChanged ?: ArrayList<(Boolean) -> Unit>(2).also { e.onHoveredChanged = it }
        list += bound
        return { ext?.onHoveredChanged?.remove(bound) }
    }

    /** Whether something listens for hover on this node ([addOnHoveredChanged]). */
    internal val hasHoverListeners: Boolean
        get() = ext?.onHoveredChanged?.isNotEmpty() == true

    internal fun notifyHovered(hovered: Boolean) {
        val list = ext?.onHoveredChanged ?: return
        for (i in list.indices.reversed()) {
            val cb = list.getOrNull(i) ?: continue
            invokeHandler { cb(hovered) }
        }
    }

    /**
     * Calls [listener] when this node gains or loses focus; `visible` is true when focus came from
     * the keyboard (Tab, the IME's next action), when a focus ring should show (see
     * `crow.style.Interaction`). Several modifiers can listen on one node: call the returned
     * function to stop.
     */
    public fun addOnFocusChanged(
        listener: (focused: Boolean, visible: Boolean) -> Unit
    ): () -> Unit = addOnFocusChangedWithOwner(listener, crow.signals.currentOwner())

    internal fun addOnFocusChangedWithOwner(
        listener: (focused: Boolean, visible: Boolean) -> Unit,
        owner: crow.signals.Owner?,
    ): () -> Unit {
        val e = ext()
        val own = e.adoptHandlerOwner(owner)
        val bound: (Boolean, Boolean) -> Unit =
            if (own == null) listener
            else { focused, visible -> runOwned(own) { listener(focused, visible) } }
        val list =
            e.onFocusChanged
                ?: ArrayList<(Boolean, Boolean) -> Unit>(2).also { e.onFocusChanged = it }
        list += bound
        return { ext?.onFocusChanged?.remove(bound) }
    }

    internal fun notifyFocused(focused: Boolean, visible: Boolean) {
        val list = ext?.onFocusChanged ?: return
        for (i in list.indices.reversed()) {
            val listener = list.getOrNull(i) ?: continue
            invokeHandler { listener(focused, visible) }
        }
    }

    /**
     * Calls [handler] with hardware key events (down and up) while this node or a descendant has
     * focus, the focused node first, then outwards to its ancestors until one returns true. A
     * focused text field edits first and passes on only keys it doesn't use.
     */
    internal fun addOnKeyEvent(handler: (crow.ui.PlatformKeyEvent) -> Boolean): () -> Unit =
        addOnKeyEventWithOwner(handler, crow.signals.currentOwner())

    internal fun addOnKeyEventWithOwner(
        handler: (crow.ui.PlatformKeyEvent) -> Boolean,
        owner: crow.signals.Owner?,
    ): () -> Unit {
        val e = ext()
        val own = e.adoptHandlerOwner(owner)
        val bound: (crow.ui.PlatformKeyEvent) -> Boolean =
            if (own == null) handler else { event -> runOwned(own) { handler(event) } }
        val list =
            e.onKeyEvent
                ?: ArrayList<(crow.ui.PlatformKeyEvent) -> Boolean>(1).also { e.onKeyEvent = it }
        list += bound
        return { ext?.onKeyEvent?.remove(bound) }
    }

    /** Offers [event] to this node's key handlers, then its ancestors'; true when one took it. */
    internal fun dispatchKeyEvent(event: crow.ui.PlatformKeyEvent): Boolean {
        var node: LNode? = this
        while (node != null) {
            val list = node.ext?.onKeyEvent
            if (list != null) {
                for (i in list.indices.reversed()) {
                    val handler = list.getOrNull(i) ?: continue
                    if (node.invokeHandler { handler(event) }) return true
                }
            }
            node = node.parent
        }
        return false
    }

    /**
     * The nodes listening for hover under ([px], [py]), deepest first, into [out] (cleared first):
     * the deepest node with hover listeners, then its ancestors that have them.
     */
    internal fun hoverChainAt(px: Int, py: Int, out: ArrayList<LNode>) {
        out.clear()
        var node = nodeAt(px, py, scratchPoint) { it.hasHoverListeners }
        while (node != null) {
            if (node.hasHoverListeners) out += node
            node = node.parent
        }
    }

    /** Stops this node's own animations (it is being disposed). */
    public fun cancelAnimations() {
        ext?.animator?.cancel()
        ext?.shaderCache?.pauseShader()
        ext?.interactionState?.pause()
    }

    private fun animator(): NodeAnimator {
        val e = ext()
        if (e.nodeOwner == null) e.nodeOwner = crow.signals.currentOwner()
        return e.animator ?: NodeAnimator(this).also { e.animator = it }
    }

    /**
     * Springs the background to [color] (in OKLab), or sets it at once when [spring] is null or the
     * node has never been drawn (nothing animates on its first frame).
     */
    public fun animateBackground(color: Int, spring: Spring?) {
        if (spring == null || !has(F_DRAWN) || isInactiveInTree()) {
            ext?.animator?.snapBackground(color)
            setBackgroundColor(color)
        } else {
            animator().animateBackground(color, spring)
        }
    }

    /** Springs the shadow's elevation to [elevationPx]; see [animateBackground]. */
    public fun animateElevation(elevationPx: Float, spring: Spring?) {
        if (spring == null || !has(F_DRAWN) || isInactiveInTree()) {
            ext?.animator?.snapElevation(elevationPx)
            setElevation(elevationPx)
        } else {
            animator().animateElevation(elevationPx, spring)
        }
    }

    /** Springs the overlay to [color]; see [animateBackground]. */
    public fun animateOverlay(color: Int, spring: Spring?) {
        if (spring == null || !has(F_DRAWN) || isInactiveInTree()) {
            ext?.animator?.snapOverlay(color)
            setOverlayColor(color)
        } else {
            animator().animateOverlay(color, spring)
        }
    }

    /**
     * Springs this node's layer [alpha] (with [alphaSpring]) and uniform [scale], [translationX],
     * and [translationY] (with [spatialSpring]) in the layer phase (RFC §12).
     *
     * Snaps all four properties immediately when either [alphaSpring] or [spatialSpring] is `null`,
     * or before the node has been drawn for the first time (nothing animates on the first frame).
     * Identity targets on a node without existing layer properties are a no-op so untouched nodes
     * are not promoted to layers.
     */
    public fun animateLayer(
        alpha: Float,
        scale: Float,
        translationX: Float,
        translationY: Float,
        alphaSpring: Spring?,
        spatialSpring: Spring?,
    ) {
        // At identity on a node without layer properties there is nothing to do: don't give every
        // styled button its own layer before anything moves it. Unless a spring is already heading
        // away from identity: a press starts one, and a release before its first frame must still
        // turn it back, or it lands on the pressed value and stays there.
        if (
            alpha == 1f &&
                scale == 1f &&
                translationX == 0f &&
                translationY == 0f &&
                ext?.hasLayerProps != true &&
                ext?.animator == null
        )
            return
        if (alphaSpring == null || spatialSpring == null || !has(F_DRAWN) || isInactiveInTree()) {
            ext?.animator?.snapLayer(
                alpha,
                scale,
                translationX,
                translationY,
            ) // a running spring must not overwrite the snap
            setLayerProperties(alpha, translationX, translationY, scale, scale)
        } else {
            animator()
                .animateLayer(alpha, scale, translationX, translationY, alphaSpring, spatialSpring)
        }
    }

    /** Sets the background color (draw phase only). */
    public fun setBackgroundColor(color: Int) {
        if (background == color) return
        background = color
        invalidateDraw()
    }

    /** Sets the border color (draw phase only). */
    public fun setBorderColor(color: Int) {
        val e = ext()
        if (e.borderColor == color) return
        e.borderColor = color
        invalidateDraw()
    }

    // --- Layers -------------------------------------------------------------------------
    //
    // Drawing is recorded into RenderNodes at three granularities: the host's root recording,
    // 32-child chunks of long columns, and per-node layers. A node whose own drawing keeps
    // changing (a counter, a timer, a progress label) is promoted to its own layer after its
    // second change; from then on a change re-records only that layer, and the enclosing
    // recording is re-recorded only if the node actually moves.

    /** This node's own drawing changed; marks the smallest recording containing it dirty. */
    private fun contentChanged(): PlatformHost? {
        val e = ext()
        if (e.layer != null) return markLayerDirty(this)
        if (++e.contentChanges >= PROMOTE_AFTER && supportsHardwareLayers()) set(F_PROMOTE, true)
        return markEnclosingDirty(this)
    }

    /**
     * Marks the nearest recording that contains [from]'s drawing dirty: an ancestor layer or chunk.
     */
    private fun markEnclosingDirty(from: LNode): PlatformHost? {
        var node = from
        while (true) {
            val p = node.parent ?: return node.host
            val pe = p.ext
            if (pe != null) {
                val chunked = markChunkDirty(pe, node)
                if (pe.layer != null) return markLayerDirty(p)
                if (chunked) return hostOf(p)
            }
            node = p
        }
    }

    /**
     * Marks the chunk holding [child] dirty when its parent (whose ext is [pe]) draws its children
     * in chunks; false when it doesn't. A parent can be both a layer and chunked: re-recording the
     * layer replays every clean chunk as it was, so the child's own chunk must be marked too, or a
     * child that moved or redrew stays where and as it was first recorded.
     */
    private fun markChunkDirty(pe: NodeExt, child: LNode): Boolean {
        val dirty = pe.chunkDirty ?: return false
        val k = child.indexInParent / CHUNK_SIZE
        if (k < dirty.size) dirty[k] = true
        return true
    }

    private fun markLayerDirty(node: LNode): PlatformHost? {
        val host = hostOf(node)
        if (!node.has(F_LAYER_DIRTY)) {
            node.set(F_LAYER_DIRTY, true)
            host?.hostDirtyLayers?.add(node)
        }
        return host
    }

    /**
     * Marks [node]'s layer dirty and ensures it is queued even if [F_LAYER_DIRTY] was already set
     * while inactive.
     */
    private fun queueLayerDirty(node: LNode): PlatformHost? {
        val host = hostOf(node)
        node.set(F_LAYER_DIRTY, true)
        if (host != null && node !in host.hostDirtyLayers) host.hostDirtyLayers.add(node)
        return host
    }

    internal fun hostOf(from: LNode): PlatformHost? {
        var node = from
        while (true) node = node.parent ?: break
        return node.host
    }

    /** Captures [owner] as this node's mounting owner (first write wins) for animation gating. */
    internal fun captureNodeOwner(owner: crow.signals.Owner? = crow.signals.currentOwner()) {
        if (owner != null) {
            val e = ext()
            if (e.nodeOwner == null) e.nodeOwner = owner
        }
    }

    /** Direct owner stored on this node (reusing handler/indication owner when present). */
    internal fun directOwner(): crow.signals.Owner? =
        ext?.let { it.nodeOwner ?: it.handlerOwner ?: it.clickOwner ?: it.indicationOwner }

    /** Nearest owner captured on this node or an ancestor. */
    internal fun resolvedOwner(): crow.signals.Owner? {
        var cur: LNode? = this
        while (cur != null) {
            cur.directOwner()?.let { return it }
            cur = cur.parent
        }
        return null
    }

    // Intersect in each ancestor's local coordinates. A layer with rotation or scale can
    // bring pixels back into view, so conservatively stop geometric culling at that point.
    internal fun visibleRoot(includeMargins: Boolean): LNode? {
        var left = if (includeMargins) 0f else marginLeft.toFloat()
        var top = if (includeMargins) 0f else marginTop.toFloat()
        var right = (measuredWidth - if (includeMargins) 0 else marginRight).toFloat()
        var bottom = (measuredHeight - if (includeMargins) 0 else marginBottom).toFloat()
        if (right <= left || bottom <= top) return null
        var current = this
        var transformed = false
        while (true) {
            if (
                current.isHidden || current.isDormant || current.isUnplaced || current.isLayerInvisible
            ) return null
            val parent = current.parent
            transformed = transformed || current.hasLayerScale
            if (!transformed) {
                val e = current.extOrNull
                if (e != null && e.hasLayerClip) {
                    left = maxOf(left, e.layerClipLeft.toFloat())
                    top = maxOf(top, e.layerClipTop.toFloat())
                    right = minOf(right, (current.measuredWidth - e.layerClipRight).toFloat())
                    bottom = minOf(bottom, (current.measuredHeight - e.layerClipBottom).toFloat())
                }
                if (
                    current !== this &&
                        (parent == null || current.isScrollContainer || current.isClipped)
                ) {
                    left = maxOf(left, current.marginLeft.toFloat())
                    top = maxOf(top, current.marginTop.toFloat())
                    right = minOf(right, (current.measuredWidth - current.marginRight).toFloat())
                    bottom = minOf(bottom, (current.measuredHeight - current.marginBottom).toFloat())
                }
                if (right <= left || bottom <= top) return null
            }
            if (parent == null) return current
            if (!transformed) {
                val dx = current.x + current.offsetX + current.layerTranslationX -
                    (if (parent.offsetsChildrenX) parent.childScrollOffsetX else 0)
                val dy = current.y + current.offsetY + current.layerTranslationY -
                    (if (parent.offsetsChildrenY) parent.scrollY else 0)
                left += dx
                right += dx
                top += dy
                bottom += dy
            }
            current = parent
        }
    }

    /** Whether this node or an ancestor is hidden, dormant, or unplaced (0x0 / not laid out). */
    internal fun isUnshownInTree(): Boolean {
        var cur: LNode? = this
        while (cur != null) {
            if (cur.has(F_HIDDEN) || cur.has(F_DORMANT) || cur.isUnplaced) return true
            cur = cur.parent
        }
        return false
    }

    internal fun isInactiveInTree(): Boolean {
        var cur: LNode? = this
        while (cur != null) {
            if (cur.has(F_HIDDEN) || cur.has(F_DORMANT) || cur.isUnplaced) return true
            val o = cur.directOwner()
            if (o != null && !o.isActive) return true
            cur = cur.parent
        }
        return false
    }

    // --- Measure ------------------------------------------------------------------------

    /**
     * Measures this node within [maxWidth] x [maxHeight] ([INFINITE] height allowed). With
     * [exactWidth], the node takes exactly [maxWidth] (weighted children). A clean node measured
     * with the same constraints as last time keeps its size without visiting its subtree.
     */
    internal fun measure(maxWidth: Int, maxHeight: Int, exactWidth: Boolean = false) {
        if (has(F_DORMANT)) {
            // Stays dirty: measured for real when it wakes.
            measuredWidth = 0
            measuredHeight = 0
            return
        }
        ext?.measureHooks?.let { hooks -> for (i in hooks.indices) hooks[i]() }
        val chain = ext?.layoutChain
        if (chain == null) {
            check(!offsetsChildrenY || height >= 0 || maxHeight != INFINITE) {
                "A VerticalScroll needs a bounded height: give it a fixed height, or fillMaxSize()/fillMaxHeight()/weight() inside a bounded parent (it can't scroll if it grows to fit its content)"
            }
            check(!offsetsChildrenX || width >= 0 || maxWidth != INFINITE) {
                "A HorizontalScroll needs a bounded width: inside a Row give it weight(), or a size (it can't scroll if it grows to fit its content)"
            }
        }
        val sameConstraints =
            maxWidth == lastMaxWidth &&
                maxHeight == lastMaxHeight &&
                exactWidth == has(F_LAST_EXACT)
        if (!has(F_LAYOUT_DIRTY) && sameConstraints) return
        measuringDepth++
        val prevWidth = measuredWidth
        val prevHeight = measuredHeight
        try {
            if (sameConstraints && isLinear && remeasureDirtyChildren(maxWidth, exactWidth)) {
                set(F_LAYOUT_DIRTY, false)
                return
            }
            lastMaxWidth = maxWidth
            lastMaxHeight = maxHeight
            set(F_LAST_EXACT, exactWidth)
            set(F_NEEDS_PLACE, true)
            if (chain != null) {
                // ext is non-null because chain was read from ext?.layoutChain above.
                measureChain(ext!!, chain, maxWidth, maxHeight, exactWidth)
            } else {
                measureBox(
                    boxMax(maxWidth, marginLeft + marginRight),
                    boxMax(maxHeight, marginTop + marginBottom),
                    exactWidth,
                )
                measuredWidth += marginLeft + marginRight
                measuredHeight += marginTop + marginBottom
            }
            noteSizeMeasured()
            measured() // before hiding: hidden content still learns its real size (images start
            // loading)
            if (has(F_HIDDEN)) {
                measuredWidth = 0
                measuredHeight = 0
            }
            // A layer is recorded at its node's size, and a frame may have recorded it after the
            // change that asked for this layout but before the layout ran (a size computed from
            // onSizeChanged): record it again at the new size.
            if (
                (measuredWidth != prevWidth || measuredHeight != prevHeight) &&
                    ext?.layer != null
            ) {
                markLayerDirty(this)?.hostInvalidateOnce()
            }
            set(F_LAYOUT_DIRTY, false)
            if (isLinear) {
                // A flag, not NodeExt state: most columns have no ext at their first measure, and
                // the
                // first child change must still be recorded as dirty (found by crow-ui tests).
                set(F_CHILDREN_CLEAN, true)
                ext?.dirtyChildren?.clear()
            }
        } finally {
            measuringDepth--
        }
    }

    /**
     * Queues [onSizeChanged] if this measure changed the node's box size; dispatched after
     * placement.
     */
    private fun noteSizeMeasured() {
        val e = ext ?: return
        if (e.onSizeChanged == null) return
        val w: Int
        val h: Int
        if (e.layoutChain != null && e.sizeChangedStage >= 0) {
            val s = e.sizeChangedStage
            w = stageRight(e, s) - stageLeft(e, s)
            h = stageBottom(e, s) - stageTop(e, s)
        } else {
            w = measuredWidth - marginLeft - marginRight
            h = measuredHeight - marginTop - marginBottom
        }
        e.pendingWidth = w
        e.pendingHeight = h
        if ((w != e.lastSizeWidth || h != e.lastSizeHeight) && !has(F_SIZE_CHANGED)) {
            set(F_SIZE_CHANGED, true)
            pendingSizeChanges.add(this)
        }
    }

    /** Called after each real measure of this node, with its measured size set. */
    internal open fun measured() {}

    private fun boxMax(max: Int, margins: Int): Int =
        if (max == INFINITE) INFINITE else max(0, max - margins)

    /**
     * Measures this node through its ordered [LayoutOp] chain (outer-to-inner constraint pass,
     * content measure, inner-to-outer size & per-stage rect pass), matching Compose's layout
     * modifier chain semantics.
     */
    private fun measureChain(
        e: NodeExt,
        chain: ArrayList<LayoutOp>,
        maxWidth: Int,
        maxHeight: Int,
        exactWidth: Boolean,
    ) {
        val n = chain.size
        val neededConstraints = n * 4
        var constraints = e.stageConstraints
        if (constraints == null || constraints.size < neededConstraints) {
            constraints = IntArray(neededConstraints)
            e.stageConstraints = constraints
        }
        val neededBounds = (n + 1) * 4
        var bounds = e.stageBounds
        if (bounds == null || bounds.size < neededBounds) {
            bounds = IntArray(neededBounds)
            e.stageBounds = bounds
        }

        // Forward pass: propagate constraints outer-to-inner.
        var minW = if (exactWidth) maxWidth else 0
        var maxW = maxWidth
        var minH = if (fillsWeightedHeight && maxHeight != INFINITE) maxHeight else 0
        var maxH = maxHeight

        for (i in 0 until n) {
            val ci = i * 4
            constraints[ci] = minW
            constraints[ci + 1] = maxW
            constraints[ci + 2] = minH
            constraints[ci + 3] = maxH

            when (val op = chain[i]) {
                is LayoutOp.Pad -> {
                    val h = op.left + op.right
                    val v = op.top + op.bottom
                    minW = max(0, minW - h)
                    maxW = if (maxW == INFINITE) INFINITE else max(0, maxW - h)
                    minH = max(0, minH - v)
                    maxH = if (maxH == INFINITE) INFINITE else max(0, maxH - v)
                }
                is LayoutOp.DynamicPad -> {
                    val p = op.pad
                    val h = p.left + p.right
                    val v = p.top + p.bottom
                    minW = max(0, minW - h)
                    maxW = if (maxW == INFINITE) INFINITE else max(0, maxW - h)
                    minH = max(0, minH - v)
                    maxH = if (maxH == INFINITE) INFINITE else max(0, maxH - v)
                }
                is LayoutOp.Size -> {
                    if (op.width >= 0) {
                        val tw = op.width.coerceIn(minW, maxW)
                        minW = tw
                        maxW = tw
                    } else if (op.width == FILL && maxW != INFINITE) {
                        val tw = (maxW * op.widthFraction).toInt().coerceIn(minW, maxW)
                        minW = tw
                        maxW = tw
                    }
                    if (op.height >= 0) {
                        val th = op.height.coerceIn(minH, maxH)
                        minH = th
                        maxH = th
                    } else if (op.height == FILL && maxH != INFINITE) {
                        val th = maxH.coerceIn(minH, maxH)
                        minH = th
                        maxH = th
                    }
                }
                is LayoutOp.SizeIn -> {
                    val tMaxW = if (op.maxWidth == UNSPECIFIED) INFINITE else op.maxWidth
                    val tMinW =
                        if (op.minWidth == UNSPECIFIED || op.minWidth == INFINITE) 0
                        else min(op.minWidth, tMaxW)
                    val tMaxH = if (op.maxHeight == UNSPECIFIED) INFINITE else op.maxHeight
                    val tMinH =
                        if (op.minHeight == UNSPECIFIED || op.minHeight == INFINITE) 0
                        else min(op.minHeight, tMaxH)
                    val nMinW = tMinW.coerceIn(minW, maxW)
                    val nMaxW = tMaxW.coerceIn(minW, maxW)
                    val nMinH = tMinH.coerceIn(minH, maxH)
                    val nMaxH = tMaxH.coerceIn(minH, maxH)
                    minW = nMinW
                    maxW = nMaxW
                    minH = nMinH
                    maxH = nMaxH
                }
                is LayoutOp.DefaultMinSize -> {
                    if (op.minWidth != UNSPECIFIED && op.minWidth != INFINITE && minW == 0) {
                        minW = min(op.minWidth, maxW)
                    }
                    if (op.minHeight != UNSPECIFIED && op.minHeight != INFINITE && minH == 0) {
                        minH = min(op.minHeight, maxH)
                    }
                }
                is LayoutOp.RequiredSize -> {
                    if (op.width == INFINITE) {
                        minW = 0
                        maxW = INFINITE
                    } else if (op.width >= 0) {
                        minW = op.width
                        maxW = op.width
                    }
                    if (op.height == INFINITE) {
                        minH = 0
                        maxH = INFINITE
                    } else if (op.height >= 0) {
                        minH = op.height
                        maxH = op.height
                    }
                }
                is LayoutOp.WrapContent -> {
                    if (op.horizontal) {
                        minW = 0
                        if (op.unbounded) maxW = INFINITE
                    }
                    if (op.vertical) {
                        minH = 0
                        if (op.unbounded) maxH = INFINITE
                    }
                }
                is LayoutOp.AspectRatio -> {
                    val target =
                        findAspectRatioSize(
                            op.ratio,
                            op.matchHeightConstraintsFirst,
                            minW,
                            maxW,
                            minH,
                            maxH,
                        )
                    if (target != 0L) {
                        val tw = (target ushr 32).toInt()
                        val th = target.toInt()
                        minW = tw
                        maxW = tw
                        minH = th
                        maxH = th
                    }
                }
                is LayoutOp.Intrinsic -> {
                    if (op.horizontal) {
                        if (minW != maxW) {
                            val tw =
                                intrinsicChain(
                                        chain,
                                        i + 1,
                                        horizontal = true,
                                        max = op.max,
                                        crossMax = maxH,
                                    )
                                    .coerceIn(minW, maxW)
                            minW = tw
                            maxW = tw
                        }
                    } else {
                        if (minH != maxH) {
                            val th =
                                intrinsicChain(
                                        chain,
                                        i + 1,
                                        horizontal = false,
                                        max = op.max,
                                        crossMax = maxW,
                                    )
                                    .coerceIn(minH, maxH)
                            minH = th
                            maxH = th
                        }
                    }
                }
            }
        }

        check(!offsetsChildrenY || maxH != INFINITE) {
            "A VerticalScroll needs a bounded height: give it a fixed height, or fillMaxSize()/fillMaxHeight()/weight() inside a bounded parent (it can't scroll if it grows to fit its content)"
        }
        check(!offsetsChildrenX || maxW != INFINITE) {
            "A HorizontalScroll needs a bounded width: inside a Row give it weight(), or a size (it can't scroll if it grows to fit its content)"
        }

        e.lastInnerMaxW = maxW
        measureContent(maxW, maxH)

        // Backward pass: compute each stage's (w, h) in bounds[bi+2..bi+3] and the relative
        // placement offset (dx, dy) of stage i+1 inside stage i in bounds[(i+1)*4..(i+1)*4+1].
        var curW = contentWidth.coerceIn(minW, maxW)
        var curH = contentHeight.coerceIn(minH, maxH)
        val lastB = n * 4
        bounds[lastB + 2] = curW
        bounds[lastB + 3] = curH

        for (i in n - 1 downTo 0) {
            val ci = i * 4
            val inMinW = constraints[ci]
            val inMaxW = constraints[ci + 1]
            val inMinH = constraints[ci + 2]
            val inMaxH = constraints[ci + 3]
            val dx: Int
            val dy: Int

            when (val op = chain[i]) {
                is LayoutOp.Pad -> {
                    val rtl = op.relative && effectiveRtl()
                    val l = if (rtl) op.right else op.left
                    val r = if (rtl) op.left else op.right
                    curW = (curW + l + r).coerceIn(inMinW, inMaxW)
                    curH = (curH + op.top + op.bottom).coerceIn(inMinH, inMaxH)
                    dx = l
                    dy = op.top
                }
                is LayoutOp.DynamicPad -> {
                    val p = op.pad
                    val rtl = p.relative && effectiveRtl()
                    val l = if (rtl) p.right else p.left
                    val r = if (rtl) p.left else p.right
                    curW = (curW + l + r).coerceIn(inMinW, inMaxW)
                    curH = (curH + p.top + p.bottom).coerceIn(inMinH, inMaxH)
                    dx = l
                    dy = p.top
                }
                is LayoutOp.Size,
                is LayoutOp.SizeIn,
                is LayoutOp.DefaultMinSize,
                is LayoutOp.AspectRatio,
                is LayoutOp.Intrinsic -> {
                    curW = curW.coerceIn(inMinW, inMaxW)
                    curH = curH.coerceIn(inMinH, inMaxH)
                    dx = 0
                    dy = 0
                }
                is LayoutOp.RequiredSize -> {
                    val outerW = curW.coerceIn(inMinW, inMaxW)
                    val outerH = curH.coerceIn(inMinH, inMaxH)
                    // Matches Compose's Placeable.apparentToRealOffset: integer division toward 0.
                    dx = (outerW - curW) / 2
                    dy = (outerH - curH) / 2
                    curW = outerW
                    curH = outerH
                }
                is LayoutOp.WrapContent -> {
                    val outerW = curW.coerceIn(inMinW, inMaxW)
                    val outerH = curH.coerceIn(inMinH, inMaxH)
                    // Matches Compose's BiasAlignment.align rounding, mirroring horizontal bias in
                    // RTL.
                    val hBias =
                        if (op.horizontal && effectiveRtl()) -op.horizontalBias
                        else op.horizontalBias
                    dx =
                        if (op.horizontal) ((outerW - curW) / 2f * (1f + hBias)).roundToInt() else 0
                    dy =
                        if (op.vertical)
                            ((outerH - curH) / 2f * (1f + op.verticalBias)).roundToInt()
                        else 0
                    curW = outerW
                    curH = outerH
                }
            }
            val nextB = (i + 1) * 4
            bounds[nextB] = dx
            bounds[nextB + 1] = dy
            val bi = i * 4
            bounds[bi + 2] = curW
            bounds[bi + 3] = curH
        }

        // Prefix-sum pass: convert (dx, dy, w, h) into absolute [left, top, right, bottom] per
        // stage,
        // and track the union bounding box across all stages (for hit-testing overflowing stages).
        var offX = 0
        var offY = 0
        bounds[0] = 0
        bounds[1] = 0
        var minX = 0
        var minY = 0
        var maxX = bounds[2]
        var maxY = bounds[3]
        for (i in 0..n) {
            val bi = i * 4
            if (i > 0) {
                offX += bounds[bi]
                offY += bounds[bi + 1]
                bounds[bi] = offX
                bounds[bi + 1] = offY
            }
            val r = offX + bounds[bi + 2]
            val b = offY + bounds[bi + 3]
            bounds[bi + 2] = r
            bounds[bi + 3] = b
            if (offX < minX) minX = offX
            if (offY < minY) minY = offY
            if (r > maxX) maxX = r
            if (b > maxY) maxY = b
        }
        e.chainMinX = minX
        e.chainMinY = minY
        e.chainMaxX = maxX
        e.chainMaxY = maxY

        measuredWidth = curW
        measuredHeight = curH
    }

    /** Measures the box (without margins) within [maxWidth] x [maxHeight]. */
    private fun measureBox(maxWidth: Int, maxHeight: Int, exactWidth: Boolean) {
        val outerW =
            when {
                exactWidth -> maxWidth
                width >= 0 -> min(width, maxWidth)
                width == FILL && maxWidth != INFINITE -> (maxWidth * widthFraction).toInt()
                else -> maxWidth
            }
        val innerMaxW =
            if (outerW == INFINITE) INFINITE else max(0, outerW - paddingLeft - paddingRight)
        val outerH = if (height >= 0) min(height, maxHeight) else maxHeight
        val innerMaxH =
            if (outerH == INFINITE) INFINITE else max(0, outerH - paddingTop - paddingBottom)
        measureContent(innerMaxW, innerMaxH)
        measuredWidth =
            when {
                exactWidth || width >= 0 -> outerW
                width == FILL && maxWidth != INFINITE -> outerW
                else -> min(contentWidth + paddingLeft + paddingRight, maxWidth)
            }
        measuredHeight =
            when {
                height >= 0 -> outerH
                height == FILL && maxHeight != INFINITE -> maxHeight
                fillsWeightedHeight && maxHeight != INFINITE -> maxHeight
                else -> min(contentHeight + paddingTop + paddingBottom, maxHeight)
            }
    }

    /**
     * A weighted child of a column fills its share of the height, as Compose's `weight` does (rows
     * already measure weighted children at an exact width): an empty `Box(Modifier.weight(1f))` is
     * a spacer, not nothing.
     */
    private val fillsWeightedHeight: Boolean
        get() = weight > 0f && !has(F_WEIGHT_WRAP) && parent?.kind == COLUMN

    /**
     * `weight(…, fill = false)`: the share is a maximum, and the node wraps its content within it.
     */
    internal var weightWraps: Boolean
        get() = has(F_WEIGHT_WRAP)
        set(value) {
            set(F_WEIGHT_WRAP, value)
        }

    // Incremental linear layout (RFC §8.3). A column remembers which children changed since its
    // last measure. Measured again with the same constraints, it re-measures only those; if none
    // of them changed size, nothing else moves, so it keeps its size and places just them. On a
    // real phone this turned an update of one row in a 1,000-row column from a walk over all
    // 1,000 children into a visit of one.

    private val isLinear: Boolean
        get() = kind == COLUMN || kind == SCROLL

    /**
     * Collects the text nodes the next measure will shape, visiting only the part of the tree that
     * is dirty (through linear containers' dirty-child lists), for `ParallelShaper`.
     */
    internal fun collectTextToShape(out: ArrayList<TextNode>) {
        if (!has(F_LAYOUT_DIRTY) || has(F_DORMANT)) return
        if (this is TextNode) {
            if (needsShaping) out.add(this)
            return
        }
        val e = ext
        val dirty = e?.dirtyChildren
        if (isLinear && e != null && has(F_CHILDREN_CLEAN) && dirty != null) {
            for (c in dirty) c.collectTextToShape(out)
        } else {
            children?.let { for (c in it) c.collectTextToShape(out) }
        }
    }

    private fun noteDirtyChild(child: LNode) {
        if (!has(F_CHILDREN_CLEAN)) return
        val e = ext()
        val list = e.dirtyChildren ?: ArrayList<LNode>(4).also { e.dirtyChildren = it }
        for (c in list) if (c === child) return
        if (list.size >= MAX_DIRTY_CHILDREN) {
            set(F_CHILDREN_CLEAN, false)
            list.clear()
            return
        }
        list.add(child)
    }

    /** Returns false (nothing done that matters) when a full measure is needed. */
    private fun remeasureDirtyChildren(maxWidth: Int, exactWidth: Boolean): Boolean {
        val e = ext ?: return false
        val list = e.dirtyChildren
        // Weighted children share the leftover height, and intrinsic sizing derives inner bounds
        // from children's intrinsics: any child change can alter the container's own inner
        // width/height.
        if (
            !has(F_CHILDREN_CLEAN) ||
                list == null ||
                list.isEmpty() ||
                has(F_HIDDEN) ||
                has(F_WEIGHTED_CHILDREN) ||
                has(F_HAS_INTRINSIC)
        )
            return false
        val innerMaxW =
            if (e.layoutChain != null) {
                e.lastInnerMaxW
            } else {
                val boxMaxW = boxMax(maxWidth, marginLeft + marginRight)
                val outerW =
                    when {
                        exactWidth -> boxMaxW
                        width >= 0 -> min(width, boxMaxW)
                        else -> boxMaxW
                    }
                max(0, outerW - paddingLeft - paddingRight)
            }
        for (c in list) {
            if (c.parent !== this) return false
            val w = c.measuredWidth
            val h = c.measuredHeight
            c.measure(innerMaxW, INFINITE)
            if (c.measuredWidth != w || c.measuredHeight != h)
                return false // others move: full pass
        }
        // Same sizes: every position is unchanged; lay out the insides of the changed children
        // only.
        for (c in list) c.place()
        list.clear()
        return true
    }

    /** Measures children and sets [contentWidth]/[contentHeight]. */
    internal open fun measureContent(maxWidth: Int, maxHeight: Int) {
        val list = children
        var w = 0
        var h = 0
        val childMaxW = if (has(F_SCROLL_HORIZONTAL)) INFINITE else maxWidth
        val childMaxH = if (has(F_SCROLL_VERTICAL)) INFINITE else maxHeight
        when (kind) {
            ROW -> {
                measureRow(list, childMaxW, childMaxH)
                return
            }
            COLUMN -> {
                measureColumn(list, childMaxW, childMaxH)
                return
            }
            SCROLL ->
                if (list != null)
                    for (c in list) {
                        // (maxHeight is bounded here: see measure's check for scroll containers.)
                        c.measure(childMaxW, INFINITE)
                        w = max(w, c.measuredWidth)
                        h += c.measuredHeight
                    }
            HSCROLL ->
                if (list != null)
                    for (c in list) {
                        // (maxWidth is bounded here: see measure's check for scroll containers.)
                        c.measure(INFINITE, childMaxH)
                        w += c.measuredWidth
                        h = max(h, c.measuredHeight)
                    }
            else ->
                if (list != null)
                    for (c in list) {
                        c.measure(childMaxW, childMaxH)
                        w = max(w, c.measuredWidth)
                        h = max(h, c.measuredHeight)
                    }
        }
        contentWidth = w
        contentHeight = h
    }

    /**
     * Whether this column currently has weighted or height-filling children (disabling the O(k)
     * incremental linear relayout shortcut). Exposed internally for layout invariant tests.
     */
    internal val hasWeightedChildren: Boolean
        get() = has(F_WEIGHTED_CHILDREN)

    /**
     * Whether this node fills its incoming height (via `Modifier.fillMaxHeight()` or
     * `Modifier.fillMaxSize()`), walking any layout chain outer-to-inner so an outer fixed height,
     * `requiredHeight`, finite `heightIn(max = …)`, unbounded `wrapContentHeight`, or vertical
     * intrinsic size takes precedence over an inner fill.
     */
    private fun fillsMaxHeight(): Boolean {
        val chain = ext?.layoutChain ?: return height == FILL
        for (i in 0 until chain.size) {
            when (val op = chain[i]) {
                is LayoutOp.Size ->
                    when {
                        op.height == FILL -> return true
                        op.height >= 0 -> return false
                    }
                is LayoutOp.RequiredSize ->
                    if (op.height >= 0 || op.height == INFINITE) return false
                is LayoutOp.SizeIn ->
                    if (op.maxHeight != UNSPECIFIED && op.maxHeight != INFINITE) return false
                is LayoutOp.WrapContent -> if (op.vertical && op.unbounded) return false
                is LayoutOp.Intrinsic -> if (!op.horizontal) return false
                else -> Unit // Pad / DynamicPad / DefaultMinSize / AspectRatio
            }
        }
        return false
    }

    /**
     * Effective pass-2 weight for [child] inside a [COLUMN] with incoming [maxHeight]: explicit
     * `Modifier.weight` wins; otherwise, when [maxHeight] is bounded, an unweighted child that
     * fills its height (`fillMaxHeight()` / `fillMaxSize()`) acts as `weight(1f)`.
     */
    private fun effectiveColumnWeight(child: LNode, maxHeight: Int): Float =
        when {
            maxHeight == INFINITE || child.isExcludedFromArrangement -> 0f
            child.weight > 0f -> child.weight
            child.fillsMaxHeight() -> 1f
            else -> 0f
        }

    /**
     * A column's children get unbounded height, except weighted ones (`Modifier.weight`) and, when
     * the column's height is bounded, unweighted height-filling children (`fillMaxHeight()` /
     * `fillMaxSize()`, treated as implicit `weight(1f)`), which share what the others leave of a
     * bounded height: a child that fills its height takes its whole share, others at most theirs.
     */
    private fun measureColumn(list: ArrayList<LNode>?, maxWidth: Int, maxHeight: Int) {
        // Gaps (spacedBy) come out of the height first, so weighted children share what is left.
        // Region anchors and hidden/dormant children take no space and contribute no gaps.
        val spacing = ext?.spacing ?: 0
        var visibleCount = 0
        if (list != null) {
            for (c in list) if (!c.isExcludedFromArrangement) visibleCount++
        }
        val gaps = spacing * maxOf(0, visibleCount - 1)
        var used = gaps
        var w = 0
        var totalWeight = 0f
        if (list != null) {
            for (c in list) {
                val cw = effectiveColumnWeight(c, maxHeight)
                if (cw > 0f) {
                    totalWeight += cw
                    continue
                }
                c.measure(maxWidth, INFINITE)
                if (!c.isExcludedFromArrangement) {
                    used += c.measuredHeight
                    w = max(w, c.measuredWidth)
                }
            }
            if (totalWeight > 0f) {
                val remaining = max(0, maxHeight - used)
                for (c in list) {
                    val cw = effectiveColumnWeight(c, maxHeight)
                    if (cw <= 0f) continue
                    c.measure(maxWidth, (remaining * (cw / totalWeight)).toInt())
                    used += c.measuredHeight
                    w = max(w, c.measuredWidth)
                }
            }
        }
        set(
            F_WEIGHTED_CHILDREN,
            totalWeight > 0f,
        ) // a flag: a column without NodeExt must remember it too
        contentWidth = w
        contentHeight = used
    }

    private fun measureRow(list: ArrayList<LNode>?, maxWidth: Int, maxHeight: Int) {
        // Gaps (spacedBy) come out of the width first, so weighted children share what is left.
        // Region anchors and hidden/dormant children take no space and contribute no gaps.
        var visibleCount = 0
        if (list != null) {
            for (c in list) if (!c.isAnchor && !c.has(F_HIDDEN) && !c.has(F_DORMANT)) visibleCount++
        }
        val gaps = (ext?.spacing ?: 0) * maxOf(0, visibleCount - 1)
        var used = gaps
        var totalWeight = 0f
        var h = 0
        if (list != null) {
            for (c in list) {
                if (
                    c.weight > 0f &&
                        maxWidth != INFINITE &&
                        !c.isAnchor &&
                        !c.has(F_HIDDEN) &&
                        !c.has(F_DORMANT)
                ) {
                    totalWeight += c.weight
                    continue
                }
                c.measure(
                    if (maxWidth == INFINITE) INFINITE else max(0, maxWidth - used),
                    maxHeight,
                )
                used += c.measuredWidth
                h = max(h, c.measuredHeight)
            }
            if (totalWeight > 0f) {
                val remaining = max(0, maxWidth - used)
                for (c in list) {
                    if (c.weight <= 0f || c.isAnchor || c.has(F_HIDDEN) || c.has(F_DORMANT))
                        continue
                    c.measure(
                        (remaining * (c.weight / totalWeight)).toInt(),
                        maxHeight,
                        exactWidth = !c.has(F_WEIGHT_WRAP),
                    )
                    used += c.measuredWidth
                    h = max(h, c.measuredHeight)
                }
            }
        }
        contentWidth = used
        contentHeight = h
    }

    // --- Intrinsic measurement ----------------------------------------------------------
    //
    // Answers minimum/maximum width or height queries without laying out the subtree or mutating
    // measure/draw state. Results are cached on layout-clean nodes only (see
    // NodeExt.intrinsicCache).

    /**
     * Minimum width (px) at which this node can still render its content properly given [height].
     */
    internal fun minIntrinsicWidth(height: Int): Int =
        queryIntrinsic(horizontal = true, max = false, crossMax = height)

    /** Natural preferred width (px) of this node without wrapping or clipping given [height]. */
    internal fun maxIntrinsicWidth(height: Int): Int =
        queryIntrinsic(horizontal = true, max = true, crossMax = height)

    /**
     * Minimum height (px) at which this node can still render its content properly given [width].
     */
    internal fun minIntrinsicHeight(width: Int): Int =
        queryIntrinsic(horizontal = false, max = false, crossMax = width)

    /** Natural preferred height (px) of this node given [width]. */
    internal fun maxIntrinsicHeight(width: Int): Int =
        queryIntrinsic(horizontal = false, max = true, crossMax = width)

    private fun queryIntrinsic(horizontal: Boolean, max: Boolean, crossMax: Int): Int {
        if (has(F_DORMANT) || has(F_HIDDEN) || isAnchor) return 0
        val cross = if (crossMax == INFINITE) INFINITE else max(0, crossMax)
        val slot = (if (horizontal) 0 else 2) + (if (max) 1 else 0)
        val clean = !has(F_LAYOUT_DIRTY)
        if (clean) {
            val cache = ext?.intrinsicCache
            if (cache != null && cache[slot * 2] == cross) return cache[slot * 2 + 1]
        }
        val chain = ext?.layoutChain
        val result =
            if (chain != null) {
                    intrinsicChain(chain, 0, horizontal, max, cross)
                } else {
                    intrinsicFlat(horizontal, max, cross)
                }
                .coerceAtLeast(0)
        if (clean) {
            val e = ext()
            val cache =
                e.intrinsicCache
                    ?: IntArray(8) { INTRINSIC_CACHE_EMPTY }.also { e.intrinsicCache = it }
            cache[slot * 2] = cross
            cache[slot * 2 + 1] = result
        }
        return result
    }

    private fun intrinsicFlat(horizontal: Boolean, max: Boolean, crossMax: Int): Int {
        val mW = marginLeft + marginRight
        val mH = marginTop + marginBottom
        val pW = paddingLeft + paddingRight
        val pH = paddingTop + paddingBottom
        return if (horizontal) {
            if (width >= 0) {
                mW + width
            } else {
                val boxCrossH = if (crossMax == INFINITE) INFINITE else max(0, crossMax - mH)
                val outerH = if (height >= 0) min(height, boxCrossH) else boxCrossH
                val innerCrossH = if (outerH == INFINITE) INFINITE else max(0, outerH - pH)
                mW + pW + intrinsicContentWidth(max, innerCrossH)
            }
        } else {
            if (height >= 0) {
                mH + height
            } else {
                val boxCrossW = if (crossMax == INFINITE) INFINITE else max(0, crossMax - mW)
                val outerW =
                    when {
                        width >= 0 -> min(width, boxCrossW)
                        width == FILL && boxCrossW != INFINITE ->
                            (boxCrossW * widthFraction).toInt()
                        else -> boxCrossW
                    }
                val innerCrossW = if (outerW == INFINITE) INFINITE else max(0, outerW - pW)
                mH + pH + intrinsicContentHeight(max, innerCrossW)
            }
        }
    }

    private fun intrinsicChain(
        chain: ArrayList<LayoutOp>,
        index: Int,
        horizontal: Boolean,
        max: Boolean,
        crossMax: Int,
    ): Int {
        if (index >= chain.size) {
            return if (horizontal) intrinsicContentWidth(max, crossMax)
            else intrinsicContentHeight(max, crossMax)
        }
        return when (val op = chain[index]) {
            is LayoutOp.Pad -> {
                val mainPad = if (horizontal) op.left + op.right else op.top + op.bottom
                val crossPad = if (horizontal) op.top + op.bottom else op.left + op.right
                val innerCross = if (crossMax == INFINITE) INFINITE else max(0, crossMax - crossPad)
                mainPad + intrinsicChain(chain, index + 1, horizontal, max, innerCross)
            }
            is LayoutOp.DynamicPad -> {
                val p = op.pad
                val mainPad = if (horizontal) p.left + p.right else p.top + p.bottom
                val crossPad = if (horizontal) p.top + p.bottom else p.left + p.right
                val innerCross = if (crossMax == INFINITE) INFINITE else max(0, crossMax - crossPad)
                mainPad + intrinsicChain(chain, index + 1, horizontal, max, innerCross)
            }
            is LayoutOp.Size -> {
                if (horizontal) {
                    if (op.width >= 0) {
                        op.width
                    } else {
                        val innerCross = if (op.height >= 0) min(op.height, crossMax) else crossMax
                        intrinsicChain(chain, index + 1, true, max, innerCross)
                    }
                } else {
                    if (op.height >= 0) {
                        op.height
                    } else {
                        val innerCross =
                            when {
                                op.width >= 0 -> min(op.width, crossMax)
                                op.width == FILL && crossMax != INFINITE ->
                                    (crossMax * op.widthFraction).toInt()
                                else -> crossMax
                            }
                        intrinsicChain(chain, index + 1, false, max, innerCross)
                    }
                }
            }
            is LayoutOp.SizeIn -> {
                val mainMax = if (horizontal) op.maxWidth else op.maxHeight
                val mainMin = if (horizontal) op.minWidth else op.minHeight
                val crossCap = if (horizontal) op.maxHeight else op.maxWidth
                val tMax = if (mainMax == UNSPECIFIED) INFINITE else mainMax
                val tMin =
                    if (mainMin == UNSPECIFIED || mainMin == INFINITE) 0 else min(mainMin, tMax)
                if (tMin == tMax && tMax != INFINITE) {
                    tMax
                } else {
                    val innerCross =
                        if (crossCap == UNSPECIFIED) crossMax else min(crossMax, crossCap)
                    intrinsicChain(chain, index + 1, horizontal, max, innerCross)
                        .coerceIn(tMin, tMax)
                }
            }
            is LayoutOp.DefaultMinSize -> {
                val minBound = if (horizontal) op.minWidth else op.minHeight
                val resolvedMin =
                    if (minBound == UNSPECIFIED || minBound == INFINITE) 0 else minBound
                max(intrinsicChain(chain, index + 1, horizontal, max, crossMax), resolvedMin)
            }
            is LayoutOp.RequiredSize -> {
                val mainVal = if (horizontal) op.width else op.height
                if (mainVal >= 0 && mainVal != INFINITE) {
                    mainVal
                } else {
                    val crossVal = if (horizontal) op.height else op.width
                    val innerCross =
                        when {
                            crossVal == INFINITE -> INFINITE
                            crossVal >= 0 -> crossVal
                            else -> crossMax
                        }
                    intrinsicChain(chain, index + 1, horizontal, max, innerCross)
                }
            }
            is LayoutOp.WrapContent -> {
                val crossUnbounded = op.unbounded && if (horizontal) op.vertical else op.horizontal
                val innerCross = if (crossUnbounded) INFINITE else crossMax
                intrinsicChain(chain, index + 1, horizontal, max, innerCross)
            }
            is LayoutOp.AspectRatio -> {
                if (crossMax >= 0 && crossMax != INFINITE) {
                    if (horizontal) (crossMax * op.ratio).roundToInt()
                    else (crossMax / op.ratio).roundToInt()
                } else {
                    intrinsicChain(chain, index + 1, horizontal, max, INFINITE)
                }
            }
            is LayoutOp.Intrinsic -> {
                val effectiveMax = if (op.horizontal == horizontal) op.max else max
                intrinsicChain(chain, index + 1, horizontal, effectiveMax, crossMax)
            }
        }
    }

    /**
     * Intrinsic content width (px) inside padding and size modifiers; overridden by custom
     * leaves/containers.
     */
    internal open fun intrinsicContentWidth(max: Boolean, maxHeight: Int): Int {
        val list = children ?: return 0
        return when (kind) {
            ROW -> intrinsicMainSum(list, horizontal = true, max = max, crossMax = maxHeight)
            COLUMN -> intrinsicColumnWidth(list, max, maxHeight)
            SCROLL -> intrinsicMaxChildWidth(list, max, INFINITE)
            HSCROLL -> intrinsicSumChildWidth(list, max, maxHeight)
            LAZY -> 0
            else -> intrinsicMaxChildWidth(list, max, maxHeight)
        }
    }

    /**
     * Intrinsic content height (px) inside padding and size modifiers; overridden by custom
     * leaves/containers.
     */
    internal open fun intrinsicContentHeight(max: Boolean, maxWidth: Int): Int {
        val list = children ?: return 0
        return when (kind) {
            ROW -> intrinsicRowHeight(list, max, maxWidth)
            COLUMN -> intrinsicMainSum(list, horizontal = false, max = max, crossMax = maxWidth)
            SCROLL -> intrinsicSumChildHeight(list, max, maxWidth)
            HSCROLL -> intrinsicMaxChildHeight(list, max, INFINITE)
            LAZY -> 0
            else -> intrinsicMaxChildHeight(list, max, maxWidth)
        }
    }

    private fun intrinsicMaxChildWidth(list: ArrayList<LNode>, max: Boolean, maxHeight: Int): Int {
        var best = 0
        for (i in 0 until list.size) {
            val c = list[i]
            if (c.isExcludedFromArrangement) continue
            val w = if (max) c.maxIntrinsicWidth(maxHeight) else c.minIntrinsicWidth(maxHeight)
            if (w > best) best = w
        }
        return best
    }

    private fun intrinsicMaxChildHeight(list: ArrayList<LNode>, max: Boolean, maxWidth: Int): Int {
        var best = 0
        for (i in 0 until list.size) {
            val c = list[i]
            if (c.isExcludedFromArrangement) continue
            val h = if (max) c.maxIntrinsicHeight(maxWidth) else c.minIntrinsicHeight(maxWidth)
            if (h > best) best = h
        }
        return best
    }

    private fun intrinsicSumChildWidth(list: ArrayList<LNode>, max: Boolean, maxHeight: Int): Int {
        var sum = 0
        for (i in 0 until list.size) {
            val c = list[i]
            if (c.isExcludedFromArrangement) continue
            sum += if (max) c.maxIntrinsicWidth(maxHeight) else c.minIntrinsicWidth(maxHeight)
        }
        return sum
    }

    private fun intrinsicSumChildHeight(list: ArrayList<LNode>, max: Boolean, maxWidth: Int): Int {
        var sum = 0
        for (i in 0 until list.size) {
            val c = list[i]
            if (c.isExcludedFromArrangement) continue
            sum += if (max) c.maxIntrinsicHeight(maxWidth) else c.minIntrinsicHeight(maxWidth)
        }
        return sum
    }

    /**
     * Main-axis intrinsic sum for [ROW] and [COLUMN], matching Compose's weighted intrinsic rule:
     * `fixed + (weightUnitSpace * totalWeight).roundToInt() + gaps`, where `weightUnitSpace` is the
     * maximum of `(childIntrinsic / child.weight).roundToInt()` across all `weight > 0f` children
     * (including `weight(fill = false)` children, matching `measureRow`/`measureColumn`).
     */
    private fun intrinsicMainSum(
        list: ArrayList<LNode>,
        horizontal: Boolean,
        max: Boolean,
        crossMax: Int,
    ): Int {
        val spacing = ext?.spacing ?: 0
        var visibleCount = 0
        var fixedSpace = 0
        var weightUnitSpace = 0
        var totalWeight = 0f
        for (i in 0 until list.size) {
            val c = list[i]
            if (c.isExcludedFromArrangement) continue
            visibleCount++
            val size =
                if (horizontal) {
                    if (max) c.maxIntrinsicWidth(crossMax) else c.minIntrinsicWidth(crossMax)
                } else {
                    if (max) c.maxIntrinsicHeight(crossMax) else c.minIntrinsicHeight(crossMax)
                }
            val w = if (horizontal) c.weight else effectiveColumnWeight(c, 0)
            if (w > 0f) {
                totalWeight += w
                val unit = (size / w).roundToInt()
                if (unit > weightUnitSpace) weightUnitSpace = unit
            } else {
                fixedSpace += size
            }
        }
        if (visibleCount == 0) return 0
        val gaps = spacing * (visibleCount - 1)
        return fixedSpace + (weightUnitSpace * totalWeight).roundToInt() + gaps
    }

    /**
     * Cross-axis intrinsic height for [ROW] given [maxWidth], allocating nothing: pass 1 measures
     * fixed children against the running remaining width and totals weights; pass 2 assigns each
     * weighted child (including `weight(fill = false)`) its proportional share of what remains.
     */
    private fun intrinsicRowHeight(list: ArrayList<LNode>, max: Boolean, maxWidth: Int): Int {
        if (maxWidth == INFINITE) return intrinsicMaxChildHeight(list, max, INFINITE)
        var visibleCount = 0
        for (i in 0 until list.size) if (!list[i].isExcludedFromArrangement) visibleCount++
        if (visibleCount == 0) return 0
        val gaps = (ext?.spacing ?: 0) * (visibleCount - 1)
        var used = gaps
        var totalWeight = 0f
        var best = 0
        for (i in 0 until list.size) {
            val c = list[i]
            if (c.isExcludedFromArrangement) continue
            if (c.weight > 0f) {
                totalWeight += c.weight
                continue
            }
            val avail = max(0, maxWidth - used)
            val w = min(c.maxIntrinsicWidth(INFINITE), avail)
            used += w
            val h = if (max) c.maxIntrinsicHeight(w) else c.minIntrinsicHeight(w)
            if (h > best) best = h
        }
        if (totalWeight > 0f) {
            val remaining = max(0, maxWidth - used)
            for (i in 0 until list.size) {
                val c = list[i]
                if (c.weight <= 0f || c.isExcludedFromArrangement) continue
                val share = (remaining * (c.weight / totalWeight)).toInt()
                val h = if (max) c.maxIntrinsicHeight(share) else c.minIntrinsicHeight(share)
                if (h > best) best = h
            }
        }
        return best
    }

    /**
     * Cross-axis intrinsic width for [COLUMN] given [maxHeight], matching [measureColumn]:
     * unweighted non-filling children receive `INFINITE` height, while weighted children and
     * unweighted height-filling children split the remaining height proportionally.
     */
    private fun intrinsicColumnWidth(list: ArrayList<LNode>, max: Boolean, maxHeight: Int): Int {
        if (maxHeight == INFINITE) return intrinsicMaxChildWidth(list, max, INFINITE)
        var visibleCount = 0
        var totalWeight = 0f
        for (i in 0 until list.size) {
            val c = list[i]
            if (c.isExcludedFromArrangement) continue
            visibleCount++
            totalWeight += effectiveColumnWeight(c, maxHeight)
        }
        if (visibleCount == 0) return 0
        if (totalWeight <= 0f) return intrinsicMaxChildWidth(list, max, INFINITE)
        val gaps = (ext?.spacing ?: 0) * (visibleCount - 1)
        var used = gaps
        var best = 0
        for (i in 0 until list.size) {
            val c = list[i]
            if (c.isExcludedFromArrangement || effectiveColumnWeight(c, maxHeight) > 0f) continue
            used += c.maxIntrinsicHeight(INFINITE)
            val w = if (max) c.maxIntrinsicWidth(INFINITE) else c.minIntrinsicWidth(INFINITE)
            if (w > best) best = w
        }
        val remaining = max(0, maxHeight - used)
        for (i in 0 until list.size) {
            val c = list[i]
            val cw = effectiveColumnWeight(c, maxHeight)
            if (cw <= 0f) continue
            val share = (remaining * (cw / totalWeight)).toInt()
            val w = if (max) c.maxIntrinsicWidth(share) else c.minIntrinsicWidth(share)
            if (w > best) best = w
        }
        return best
    }

    // --- Place --------------------------------------------------------------------------

    /** Positions children (relative to this node). Only descends into re-measured subtrees. */
    internal fun place() {
        placeInternal(effectiveRtl())
    }

    internal fun placeInternal(parentRtl: Boolean) {
        val rtl = if (has(F_DIR_EXPLICIT)) ext?.explicitRtl == true else parentRtl
        placingDepth++
        val prevRtl = currentPlaceRtl
        currentPlaceRtl = rtl
        try {
            if (!has(F_NEEDS_PLACE)) return
            set(F_NEEDS_PLACE, false)
            if (!has(F_DORMANT)) {
                val eSelf = ext
                if (eSelf != null) {
                    if (eSelf.onPlaced != null) queuePlaced()
                    if (eSelf.onGloballyPositioned != null) queueGlobalPosition()
                }
            }
            val left = contentInsetLeft
            val top = contentInsetTop
            val right = contentInsetRight
            val bottom = contentInsetBottom
            val innerW = measuredWidth - left - right
            val innerH = measuredHeight - top - bottom
            val list = children
            if (list == null) {
                if (placesOwnChildren) placeCustomChildren(left, top)
            } else
                when (kind) {
                    ROW -> {
                        val e = ext
                        val spacing = e?.spacing ?: 0
                        var visibleCount = 0
                        var used = 0
                        for (c in list) {
                            if (!c.isExcludedFromArrangement) {
                                visibleCount++
                                used += c.measuredWidth
                            }
                        }
                        used += spacing * maxOf(0, visibleCount - 1)
                        val free = maxOf(0, innerW - used)
                        val n = visibleCount
                        val arrangement = e?.arrangement ?: ARRANGE_START
                        val lead = arrangeLead(arrangement, free, n)
                        val between = arrangeBetween(arrangement, free, n)
                        var cx = if (rtl) left + innerW - lead else left + lead
                        var placedVisible = 0
                        for (c in list) {
                            if (c.isExcludedFromArrangement) {
                                c.moveTo(cx, top)
                                c.placeInternal(rtl)
                                continue
                            }
                            if (placedVisible > 0) {
                                if (rtl) cx -= spacing + between else cx += spacing + between
                            }
                            val alignCode =
                                c.ext?.childAlignVertical?.takeIf { it != ALIGN_UNSET }
                                    ?: contentAlignment
                            val cy = top + alignOffsetY(alignCode, c.measuredHeight, innerH)
                            if (rtl) {
                                cx -= c.measuredWidth
                                c.moveTo(cx, cy)
                            } else {
                                c.moveTo(cx, cy)
                                cx += c.measuredWidth
                            }
                            placedVisible++
                            c.placeInternal(rtl)
                        }
                    }
                    COLUMN -> {
                        val e = ext
                        val spacing = e?.spacing ?: 0
                        var visibleCount = 0
                        var used = 0
                        for (c in list) {
                            if (!c.isExcludedFromArrangement) {
                                visibleCount++
                                used += c.measuredHeight
                            }
                        }
                        used += spacing * maxOf(0, visibleCount - 1)
                        val free = maxOf(0, innerH - used)
                        val n = visibleCount
                        val arrangement = e?.arrangement ?: ARRANGE_START
                        val lead = arrangeLead(arrangement, free, n)
                        val between = arrangeBetween(arrangement, free, n)
                        var cy = top + lead
                        var placedVisible = 0
                        for (c in list) {
                            if (c.isExcludedFromArrangement) {
                                c.moveTo(left, cy)
                                c.placeInternal(rtl)
                                continue
                            }
                            if (placedVisible > 0) cy += spacing + between
                            val alignCode =
                                c.ext?.childAlignHorizontal?.takeIf { it != ALIGN_UNSET }
                                    ?: contentAlignment
                            val cx = left + alignOffsetX(alignCode, c.measuredWidth, innerW, rtl)
                            c.moveTo(cx, cy)
                            cy += c.measuredHeight
                            placedVisible++
                            c.placeInternal(rtl)
                        }
                    }
                    SCROLL -> {
                        var cy = top
                        for (c in list) {
                            c.moveTo(left, cy)
                            cy += c.measuredHeight
                            c.placeInternal(rtl)
                        }
                        val max = maxOf(0, cy + bottom - measuredHeight)
                        if (max != maxScrollY) {
                            ext().maxScrollY = max
                            if (scrollY > max)
                                scrollY = max // content shrank (also notifies listener)
                            else ext?.onScrollChange?.invoke(scrollY, max)
                        }
                    }
                    HSCROLL -> {
                        val totalW: Int
                        if (rtl) {
                            var cx = left + innerW
                            for (c in list) {
                                cx -= c.measuredWidth
                                c.moveTo(cx, top)
                                c.placeInternal(rtl)
                            }
                            totalW = left + innerW - cx
                        } else {
                            var cx = left
                            for (c in list) {
                                c.moveTo(cx, top)
                                cx += c.measuredWidth
                                c.placeInternal(rtl)
                            }
                            totalW = cx - left
                        }
                        val max = maxOf(0, totalW - innerW)
                        if (max != maxScrollX) {
                            ext().maxScrollX = max
                            if (scrollX > max)
                                scrollX = max // content shrank (also notifies listener)
                            else ext?.onScrollChange?.invoke(scrollX, max)
                        }
                    }
                    LAZY,
                    TEXT_FIELD -> placeCustomChildren(left, top)
                    else ->
                        if (placesOwnChildren) placeCustomChildren(left, top)
                        else
                            for (c in list) {
                                val alignCode =
                                    c.ext?.childAlignBox?.takeIf { it != ALIGN_UNSET }
                                        ?: contentAlignment
                                val cx =
                                    left + alignOffsetX(alignCode, c.measuredWidth, innerW, rtl)
                                val cy = top + alignOffsetY(alignCode, c.measuredHeight, innerH)
                                c.moveTo(cx, cy)
                                c.placeInternal(rtl)
                            }
                }
            if (has(F_SCROLL_VERTICAL) && kind != SCROLL) {
                val max = maxOf(0, contentHeight - innerH)
                if (max != maxScrollY) {
                    ext().maxScrollY = max
                    if (scrollY > max) scrollY = max else ext?.onScrollChange?.invoke(scrollY, max)
                }
            }
            if (has(F_SCROLL_HORIZONTAL) && kind != HSCROLL) {
                val max = maxOf(0, contentWidth - innerW)
                if (max != maxScrollX) {
                    ext().maxScrollX = max
                    if (scrollX > max) scrollX = max else ext?.onScrollChange?.invoke(scrollX, max)
                }
            }
        } finally {
            currentPlaceRtl = prevRtl
            if (
                --placingDepth == 0 &&
                    measuringDepth == 0 &&
                    (pendingSizeChanges.isNotEmpty() ||
                        pendingPlaced.isNotEmpty() ||
                        pendingGlobalPos.isNotEmpty())
            ) {
                dispatchLayoutCallbacks()
            }
        }
    }

    /**
     * Lazy containers and text fields place their own children (see LazyListNode, TextFieldNode).
     */
    internal open fun placeCustomChildren(left: Int, top: Int) {}

    /**
     * A box that measures like one but places its children itself ([placeCustomChildren]): an
     * overlay.
     */
    internal open val placesOwnChildren: Boolean
        get() = false

    /**
     * Sets the position; a node that was already drawn and moves dirties its enclosing recording.
     */
    internal fun moveTo(nx: Int, ny: Int) {
        if (nx == x && ny == y) return
        x = nx
        y = ny
        if (has(F_DRAWN)) markEnclosingDirty(this)
        if (!has(F_DORMANT)) {
            if (ext?.onPlaced != null) queuePlaced()
            if (has(F_SUBTREE_GLOBAL_POS)) queueSubtreeGlobalPositions(includeSelf = true)
        }
    }

    // --- Draw ---------------------------------------------------------------------------

    internal open fun drawContent(canvas: PlatformCanvas, ox: Float, oy: Float) {}

    // --- Input --------------------------------------------------------------------------

    /** The deepest clickable node containing ([px], [py]) in this node's coordinates. */
    internal fun hitTest(px: Int, py: Int, outLocal: FloatArray? = null): LNode? {
        val best = hitCandidate
        best.reset()
        hitTestInternal(px, py, best)
        val winner = best.node ?: return null
        if (outLocal != null) {
            outLocal[0] = best.localX.toFloat()
            outLocal[1] = best.localY.toFloat()
        }
        return winner
    }

    private fun hitTestInternal(px: Int, py: Int, best: HitCandidate): Boolean {
        if (has(F_HIDDEN) || has(F_DORMANT) || has(F_INERT_ANY) || isUnplaced) return false
        val e = ext
        if (prunedByBounds(px, py, e)) return false
        var childMatched = false
        val list = children
        if (list != null) {
            val offsetX = childScrollOffsetX
            val offsetY = if (offsetsChildrenY) scrollY else 0
            for (i in list.indices.reversed()) {
                val c = list[i]
                if (
                    c.hitTestInternal(
                        px + offsetX - c.x - c.offsetX - c.layerDx,
                        py + offsetY - c.y - c.offsetY - c.layerDy,
                        best,
                    )
                ) {
                    childMatched = true
                    if (best.distSq == 0L) return true
                }
            }
        }
        if (childMatched) return true
        val filter = e?.hitFilter
        if (filter != null && !filter(px, py)) return false
        if (onClick == null) {
            if (!has(F_BLOCKS_HITS)) return false
            val box = hitBoundsScratch
            realHitBounds(box)
            if (px < box[0] || py < box[1] || px >= box[2] || py >= box[3]) return false
            if (0L < best.distSq) {
                best.node = this
                best.distSq = 0L
                best.localX = px
                best.localY = py
            }
            return true
        }
        val stage = if (e != null && e.layoutChain != null) e.clickStage else -1
        val distSq = expandedHitDistSq(px, py, stage)
        if (distSq < 0L) return false
        if (distSq < best.distSq) {
            best.node = this
            best.distSq = distSq
            best.localX = px
            best.localY = py
        }
        return true
    }

    /** Number of nodes in this subtree, including this one. */
    public fun subtreeSize(): Int {
        var n = 1
        children?.forEach { n += it.subtreeSize() }
        return n
    }

    public companion object {
        /** [LNode.kind]: stacked container aligning children within its box (`Box`). */
        public const val BOX: Int = 0

        /** [LNode.kind]: horizontal linear container (`Row`). */
        public const val ROW: Int = 1

        /** [LNode.kind]: vertical linear container (`Column`). */
        public const val COLUMN: Int = 2

        /** [LNode.kind]: vertically scrollable container (`verticalScroll`). */
        public const val SCROLL: Int = 3

        /** [LNode.kind]: text leaf ([TextNode]). */
        public const val TEXT: Int = 4

        /** [LNode.kind]: virtualized lazy container ([LazyListNode], [LazyGridNode]). */
        public const val LAZY: Int = 5

        /** [LNode.kind]: image leaf (`ImageNode`). */
        public const val IMAGE: Int = 6

        /** [LNode.kind]: editable text field ([TextFieldNode]). */
        public const val TEXT_FIELD: Int = 7

        /** [LNode.kind]: horizontally scrollable container (`horizontalScroll`). */
        public const val HSCROLL: Int = 8

        /** Size sentinel: wrap content along this axis. */
        public const val WRAP: Int = -1

        /**
         * Size sentinel: fill available constraint along this axis (scaled by [LNode.widthFraction]
         * on X).
         */
        public const val FILL: Int = -2

        /** Unbounded constraint sentinel (`Int.MAX_VALUE`) passed to measure/intrinsic queries. */
        public const val INFINITE: Int = Int.MAX_VALUE
        internal const val UNSPECIFIED: Int = -1

        /** Shape code: sharp-cornered rectangle. */
        public const val SHAPE_RECT: Int = 0

        /** Shape code: circle / oval inscribed in the node's box. */
        public const val SHAPE_CIRCLE: Int = 1

        /**
         * Shape code: rounded rectangle using radii set by [LNode.setCornerRadii],
         * [LNode.setClipRadii], or [LNode.setBorderRadii].
         */
        public const val SHAPE_ROUNDED: Int = 2

        /** Main-axis arrangement: pack children toward the start edge. */
        public const val ARRANGE_START: Int = 0

        /** Main-axis arrangement: center children along the main axis. */
        public const val ARRANGE_CENTER: Int = 1

        /** Main-axis arrangement: pack children toward the end edge. */
        public const val ARRANGE_END: Int = 2

        /**
         * Main-axis arrangement: distribute equal free space before, between, and after children.
         */
        public const val ARRANGE_SPACE_EVENLY: Int = 3

        /** Main-axis arrangement: distribute equal free space between adjacent children only. */
        public const val ARRANGE_SPACE_BETWEEN: Int = 4

        /**
         * Main-axis arrangement: distribute equal free space around each child (half-space at
         * edges).
         */
        public const val ARRANGE_SPACE_AROUND: Int = 5

        private val scratchPoint = IntArray(2)
        private val touchViewport = IntArray(4)
        private val hitBoundsScratch = IntArray(4)
        private val hitCandidate = HitCandidate()

        private class HitCandidate {
            var node: LNode? = null
            var distSq: Long = Long.MAX_VALUE
            var localX: Int = 0
            var localY: Int = 0

            fun reset() {
                node = null
                distSq = Long.MAX_VALUE
                localX = 0
                localY = 0
            }
        }

        /** Alignment sentinel: no per-child override (inherit parent container alignment). */
        public const val ALIGN_UNSET: Int = -1

        /** Alignment: top-start corner (also used as top for vertical and start for horizontal). */
        public const val ALIGN_TOP_START: Int = 0

        /** Alignment: centered on both axes (also center for single-axis containers). */
        public const val ALIGN_CENTER: Int = 1

        /** Alignment: top edge, horizontally centered. */
        public const val ALIGN_TOP_CENTER: Int = 2

        /** Alignment: top-end corner (also used as end for horizontal alignment). */
        public const val ALIGN_TOP_END: Int = 3

        /** Alignment: vertically centered, start edge. */
        public const val ALIGN_CENTER_START: Int = 4

        /** Alignment: vertically centered, end edge. */
        public const val ALIGN_CENTER_END: Int = 5

        /** Alignment: bottom-start corner (also used as bottom for vertical alignment). */
        public const val ALIGN_BOTTOM_START: Int = 6

        /** Alignment: bottom edge, horizontally centered. */
        public const val ALIGN_BOTTOM_CENTER: Int = 7

        /** Alignment: bottom-end corner. */
        public const val ALIGN_BOTTOM_END: Int = 8

        /**
         * Horizontal offset in px for [size] inside [space] under [alignCode] (`ALIGN_*`), honoring
         * [rtl].
         */
        internal fun alignOffsetX(alignCode: Int, size: Int, space: Int, rtl: Boolean): Int {
            val rawBias =
                when (alignCode) {
                    ALIGN_TOP_START,
                    ALIGN_CENTER_START,
                    ALIGN_BOTTOM_START -> -1f
                    ALIGN_TOP_END,
                    ALIGN_CENTER_END,
                    ALIGN_BOTTOM_END -> 1f
                    else -> 0f
                }
            val bias = if (rtl) -rawBias else rawBias
            return ((space - size) / 2f * (1f + bias)).roundToInt()
        }

        /** Vertical offset in px for [size] inside [space] under [alignCode] (`ALIGN_*`). */
        internal fun alignOffsetY(alignCode: Int, size: Int, space: Int): Int {
            val bias =
                when (alignCode) {
                    ALIGN_TOP_START,
                    ALIGN_TOP_CENTER,
                    ALIGN_TOP_END -> -1f
                    ALIGN_BOTTOM_START,
                    ALIGN_BOTTOM_CENTER,
                    ALIGN_BOTTOM_END -> 1f
                    else -> 0f
                }
            return ((space - size) / 2f * (1f + bias)).roundToInt()
        }

        /**
         * Leading space in px before the first visible child for [arrangement] with [free] leftover
         * px and [count] visible children.
         */
        internal fun arrangeLead(arrangement: Int, free: Int, count: Int): Int =
            when (arrangement) {
                ARRANGE_CENTER -> free / 2
                ARRANGE_END -> free
                ARRANGE_SPACE_EVENLY -> if (count > 0) free / (count + 1) else 0
                ARRANGE_SPACE_AROUND -> if (count > 0) free / count / 2 else 0
                else -> 0
            }

        /**
         * Extra space in px between adjacent visible children for [arrangement] with [free]
         * leftover px and [count] visible children.
         */
        internal fun arrangeBetween(arrangement: Int, free: Int, count: Int): Int =
            when (arrangement) {
                ARRANGE_SPACE_EVENLY -> if (count > 0) free / (count + 1) else 0
                ARRANGE_SPACE_BETWEEN -> if (count > 1) free / (count - 1) else 0
                ARRANGE_SPACE_AROUND -> if (count > 0) free / count else 0
                else -> 0
            }

        /**
         * Resolves a target `(width, height)` packed in a `Long` for `Modifier.aspectRatio`,
         * matching Compose's `AspectRatioNode.findSize` priority. Returns `0L` when constraints are
         * completely unbounded and cannot determine a size.
         */
        internal fun findAspectRatioSize(
            ratio: Float,
            matchHeightConstraintsFirst: Boolean,
            minW: Int,
            maxW: Int,
            minH: Int,
            maxH: Int,
        ): Long {
            if (!matchHeightConstraintsFirst) {
                tryAspectMaxWidth(ratio, minW, maxW, minH, maxH, true).let {
                    if (it != 0L) return it
                }
                tryAspectMaxHeight(ratio, minW, maxW, minH, maxH, true).let {
                    if (it != 0L) return it
                }
                tryAspectMinWidth(ratio, minW, maxW, minH, maxH, true).let {
                    if (it != 0L) return it
                }
                tryAspectMinHeight(ratio, minW, maxW, minH, maxH, true).let {
                    if (it != 0L) return it
                }
                tryAspectMaxWidth(ratio, minW, maxW, minH, maxH, false).let {
                    if (it != 0L) return it
                }
                tryAspectMaxHeight(ratio, minW, maxW, minH, maxH, false).let {
                    if (it != 0L) return it
                }
                tryAspectMinWidth(ratio, minW, maxW, minH, maxH, false).let {
                    if (it != 0L) return it
                }
                tryAspectMinHeight(ratio, minW, maxW, minH, maxH, false).let {
                    if (it != 0L) return it
                }
            } else {
                tryAspectMaxHeight(ratio, minW, maxW, minH, maxH, true).let {
                    if (it != 0L) return it
                }
                tryAspectMaxWidth(ratio, minW, maxW, minH, maxH, true).let {
                    if (it != 0L) return it
                }
                tryAspectMinHeight(ratio, minW, maxW, minH, maxH, true).let {
                    if (it != 0L) return it
                }
                tryAspectMinWidth(ratio, minW, maxW, minH, maxH, true).let {
                    if (it != 0L) return it
                }
                tryAspectMaxHeight(ratio, minW, maxW, minH, maxH, false).let {
                    if (it != 0L) return it
                }
                tryAspectMaxWidth(ratio, minW, maxW, minH, maxH, false).let {
                    if (it != 0L) return it
                }
                tryAspectMinHeight(ratio, minW, maxW, minH, maxH, false).let {
                    if (it != 0L) return it
                }
                tryAspectMinWidth(ratio, minW, maxW, minH, maxH, false).let {
                    if (it != 0L) return it
                }
            }
            return 0L
        }

        private fun tryAspectMaxWidth(
            ratio: Float,
            minW: Int,
            maxW: Int,
            minH: Int,
            maxH: Int,
            enforce: Boolean,
        ): Long {
            if (maxW == INFINITE) return 0L
            val h = (maxW / ratio).roundToInt()
            if (h <= 0) return 0L
            if (!enforce || (maxW in minW..maxW && h in minH..maxH)) {
                return (maxW.toLong() shl 32) or (h.toLong() and 0xFFFFFFFFL)
            }
            return 0L
        }

        private fun tryAspectMaxHeight(
            ratio: Float,
            minW: Int,
            maxW: Int,
            minH: Int,
            maxH: Int,
            enforce: Boolean,
        ): Long {
            if (maxH == INFINITE) return 0L
            val w = (maxH * ratio).roundToInt()
            if (w <= 0) return 0L
            if (!enforce || (w in minW..maxW && maxH in minH..maxH)) {
                return (w.toLong() shl 32) or (maxH.toLong() and 0xFFFFFFFFL)
            }
            return 0L
        }

        private fun tryAspectMinWidth(
            ratio: Float,
            minW: Int,
            maxW: Int,
            minH: Int,
            maxH: Int,
            enforce: Boolean,
        ): Long {
            val h = (minW / ratio).roundToInt()
            if (h <= 0) return 0L
            if (!enforce || (minW in minW..maxW && h in minH..maxH)) {
                return (minW.toLong() shl 32) or (h.toLong() and 0xFFFFFFFFL)
            }
            return 0L
        }

        private fun tryAspectMinHeight(
            ratio: Float,
            minW: Int,
            maxW: Int,
            minH: Int,
            maxH: Int,
            enforce: Boolean,
        ): Long {
            val w = (minH * ratio).roundToInt()
            if (w <= 0) return 0L
            if (!enforce || (w in minW..maxW && minH in minH..maxH)) {
                return (w.toLong() shl 32) or (minH.toLong() and 0xFFFFFFFFL)
            }
            return 0L
        }

        /** [LNode.applyInt] slot: background color. */
        public const val SLOT_BACKGROUND: Int = 0

        /** [LNode.applyInt] slot: border stroke color. */
        public const val SLOT_BORDER: Int = 1

        /** [LNode.role]: no explicit semantics role. */
        public const val ROLE_NONE: Int = 0

        /** [LNode.role]: clickable button (button control). */
        public const val ROLE_BUTTON: Int = 1

        /** [LNode.role]: toggleable checkbox (checkbox control). */
        public const val ROLE_CHECKBOX: Int = 2

        /** [LNode.role]: toggleable switch (switch control). */
        public const val ROLE_SWITCH: Int = 3

        /** [LNode.role]: mutually exclusive radio button (radio button control). */
        public const val ROLE_RADIO: Int = 4

        /** [LNode.role]: selectable tab item. */
        public const val ROLE_TAB: Int = 5

        /** [LNode.role]: container grouping [ROLE_RADIO] items (radio group container). */
        public const val ROLE_RADIO_GROUP: Int = 6

        /** [LNode.role]: determinate or indeterminate progress indicator (progress indicator). */
        public const val ROLE_PROGRESS: Int = 7

        /**
         * [LNode.role]: adjustable slider (slider control), set by
         * `Modifier.rangeSemantics(onSetValue = …)`.
         */
        public const val ROLE_SLIDER: Int = 8

        /** [LNode.role]: navigation link (`crow.ui.Link`); announced as a link by TalkBack. */
        public const val ROLE_LINK: Int = 9

        /** [LNode.role]: container grouping [ROLE_TAB] items (tab bar / tab list). */
        public const val ROLE_TAB_LIST: Int = 10

        /** [LNode.role]: swipeable page container (`HorizontalPager`, `VerticalPager`). */
        public const val ROLE_PAGER: Int = 11

        /** [LNode.role]: two-thumb range slider (`RangeSliderBase`). */
        public const val ROLE_RANGE_SLIDER: Int = 12

        /** [LNode.checked] value: node is not checkable. */
        public const val NOT_CHECKABLE: Int = -1

        /** [LNode.checked] value: checkable node is currently unchecked/off. */
        public const val UNCHECKED: Int = 0

        /** [LNode.checked] value: checkable node is currently checked/on. */
        public const val CHECKED: Int = 1

        /** [LNode.expanded] value: node is not expandable. */
        internal const val NOT_EXPANDABLE: Int = -1

        /** [LNode.expanded] value: expandable node is collapsed. */
        internal const val COLLAPSED: Int = 0

        /** [LNode.expanded] value: expandable node is expanded. */
        internal const val EXPANDED: Int = 1

        /** Children per recorded chunk in long columns. */
        internal const val CHUNK_SIZE: Int = 32

        /** Content changes after which a node gets its own layer. */
        internal const val PROMOTE_AFTER: Int = 2

        /** Dirty children a linear container tracks before falling back to a full pass. */
        private const val MAX_DIRTY_CHILDREN: Int = 128

        private const val F_LAYOUT_DIRTY = 1
        private const val F_NEEDS_PLACE = 1 shl 1
        private const val F_LAST_EXACT = 1 shl 2
        internal const val F_DRAWN = 1 shl 3
        private const val F_FOCUSABLE = 1 shl 4
        internal const val F_PROMOTE = 1 shl 5
        internal const val F_LAYER_DIRTY = 1 shl 6
        internal const val F_HIDDEN = 1 shl 7
        private const val F_BOX = 1 shl 8
        internal const val F_DORMANT = 1 shl 9
        private const val F_INERT = 1 shl 10
        internal const val F_CLIP = 1 shl 11
        private const val F_HAS_BG = 1 shl 12
        private const val F_SIZE_CHANGED = 1 shl 13

        /**
         * Linear containers: every child was measured; later changes are in NodeExt.dirtyChildren.
         */
        private const val F_CHILDREN_CLEAN = 1 shl 14

        /**
         * Columns: the last measure gave some children a weighted share (any child change moves
         * every share).
         */
        private const val F_WEIGHTED_CHILDREN = 1 shl 15

        /** Explicitly disabled for accessibility (see [isDisabled], [isEnabled]). */
        private const val F_DISABLED = 1 shl 16

        /** Section heading for accessibility navigation (see [isHeading]). */
        private const val F_HEADING = 1 shl 17

        /** Explicit descendant merging for accessibility (see [mergeDescendants]). */
        private const val F_MERGE_DESCENDANTS = 1 shl 18

        /**
         * Semantics cleared and replaced (`Modifier.clearAndSetSemantics`; see [clearSemantics]).
         */
        private const val F_CLEAR_SEMANTICS = 1 shl 19

        /** Zero-size region anchor node (excluded from linear spacing/arrangements). */
        private const val F_ANCHOR = 1 shl 20

        /** Inert because a modal overlay covers it (see isCoveredByOverlay). */
        private const val F_COVERED = 1 shl 22
        private const val F_WEIGHT_WRAP = 1 shl 23

        /** Inert for either reason. */
        private const val F_INERT_ANY = F_INERT or F_COVERED

        /** Takes touches that land on it even without a click handler (an overlay's surface). */
        private const val F_BLOCKS_HITS = 1 shl 21

        /**
         * Node has an explicit layout direction stored in [NodeExt.explicitRtl] (else inherits).
         */
        private const val F_DIR_EXPLICIT = 1 shl 27

        /**
         * Node's layout chain contains a [LayoutOp.Intrinsic] step (bypasses incremental column
         * fast path).
         */
        private const val F_HAS_INTRINSIC = 1 shl 28

        /** Node scrolls vertically via `Modifier.verticalScroll` (orthogonal to [kind]). */
        private const val F_SCROLL_VERTICAL = 1 shl 29

        /** Node scrolls horizontally via `Modifier.horizontalScroll` (orthogonal to [kind]). */
        private const val F_SCROLL_HORIZONTAL = 1 shl 30

        /** User scroll gestures disabled on this scroll container (`enabled = false`). */
        private const val F_SCROLL_DISABLED = 1 shl 31

        /** Sentinel stored in [NodeExt.intrinsicCache] key slots to mark an empty entry. */
        private const val INTRINSIC_CACHE_EMPTY = -1

        /** Queued in [pendingPlaced] for post-placement dispatch. */
        private const val F_PLACED_QUEUED = 1 shl 24

        /** Queued in [pendingGlobalPos] for post-placement / post-scroll dispatch. */
        private const val F_GLOBAL_POS_QUEUED = 1 shl 25

        /** This node or at least one descendant has an [onGloballyPositioned] callback. */
        private const val F_SUBTREE_GLOBAL_POS = 1 shl 26

        /** Next monotonic virtual view ID for accessibility (assigned lazily, starting at 1). */
        private var nextAccessibilityId = 1

        private var measuringDepth = 0
        private var placingDepth = 0
        internal var currentPlaceRtl: Boolean = false
        private var dispatchingCallbacks = false
        private val pendingSizeChanges = ArrayList<LNode>()
        private val pendingPlaced = ArrayList<LNode>()
        private val pendingGlobalPos = ArrayList<LNode>()
        private val dispatchBatch = ArrayList<LNode>()
        private val globalPosScratch = IntArray(2)

        private fun dispatchLayoutCallbacks() {
            if (dispatchingCallbacks) return
            dispatchingCallbacks = true
            try {
                while (
                    pendingSizeChanges.isNotEmpty() ||
                        pendingPlaced.isNotEmpty() ||
                        pendingGlobalPos.isNotEmpty()
                ) {
                    if (pendingSizeChanges.isNotEmpty()) {
                        dispatchBatch.clear()
                        dispatchBatch.addAll(pendingSizeChanges)
                        pendingSizeChanges.clear()
                        for (i in 0 until dispatchBatch.size) {
                            val node = dispatchBatch[i]
                            node.set(F_SIZE_CHANGED, false)
                            val e = node.ext ?: continue
                            val cb = e.onSizeChanged ?: continue
                            val w = e.pendingWidth
                            val h = e.pendingHeight
                            if (w != e.lastSizeWidth || h != e.lastSizeHeight) {
                                e.lastSizeWidth = w
                                e.lastSizeHeight = h
                                node.invokeHandler { cb(w, h) }
                                postRelayoutIfDirty(node)
                            }
                        }
                        dispatchBatch.clear()
                    }
                    if (pendingPlaced.isNotEmpty()) {
                        dispatchBatch.clear()
                        dispatchBatch.addAll(pendingPlaced)
                        pendingPlaced.clear()
                        for (i in 0 until dispatchBatch.size) {
                            val node = dispatchBatch[i]
                            node.set(F_PLACED_QUEUED, false)
                            if (node.has(F_DORMANT)) continue
                            val e = node.ext ?: continue
                            val cb = e.onPlaced ?: continue
                            val s = e.placedStage
                            val bl = node.stageLeft(e, s)
                            val bt = node.stageTop(e, s)
                            val w = maxOf(0, node.stageRight(e, s) - bl)
                            val h = maxOf(0, node.stageBottom(e, s) - bt)
                            val px = node.x + node.offsetX + bl
                            val py = node.y + node.offsetY + bt
                            val rtl = node.effectiveRtl()
                            if (
                                px != e.lastPlacedX ||
                                    py != e.lastPlacedY ||
                                    w != e.lastPlacedW ||
                                    h != e.lastPlacedH ||
                                    rtl != e.lastPlacedRtl
                            ) {
                                e.lastPlacedX = px
                                e.lastPlacedY = py
                                e.lastPlacedW = w
                                e.lastPlacedH = h
                                e.lastPlacedRtl = rtl
                                node.invokeHandler { cb(px, py, w, h) }
                                postRelayoutIfDirty(node)
                            }
                        }
                        dispatchBatch.clear()
                    }
                    if (pendingGlobalPos.isNotEmpty()) {
                        dispatchBatch.clear()
                        dispatchBatch.addAll(pendingGlobalPos)
                        pendingGlobalPos.clear()
                        for (i in 0 until dispatchBatch.size) {
                            val node = dispatchBatch[i]
                            node.set(F_GLOBAL_POS_QUEUED, false)
                            if (node.has(F_DORMANT)) continue
                            val e = node.ext ?: continue
                            val cb = e.onGloballyPositioned ?: continue
                            val s = e.globalPosStage
                            val bl = node.stageLeft(e, s)
                            val bt = node.stageTop(e, s)
                            val w = maxOf(0, node.stageRight(e, s) - bl)
                            val h = maxOf(0, node.stageBottom(e, s) - bt)
                            node.positionInRoot(globalPosScratch)
                            val rx = globalPosScratch[0] + bl
                            val ry = globalPosScratch[1] + bt
                            if (
                                rx != e.lastGlobalX ||
                                    ry != e.lastGlobalY ||
                                    w != e.lastGlobalW ||
                                    h != e.lastGlobalH
                            ) {
                                e.lastGlobalX = rx
                                e.lastGlobalY = ry
                                e.lastGlobalW = w
                                e.lastGlobalH = h
                                node.invokeHandler { cb(rx, ry, w, h) }
                                postRelayoutIfDirty(node)
                            }
                        }
                        dispatchBatch.clear()
                    }
                }
            } finally {
                dispatchBatch.clear()
                dispatchingCallbacks = false
            }
        }

        private fun postRelayoutIfDirty(node: LNode) {
            val host = node.hostOf(node)
            if (
                host != null &&
                    host.hostIsLayoutRequested &&
                    host.hostRoot?.has(F_LAYOUT_DIRTY) == true
            ) {
                host.hostPost {
                    if (host.hostRoot?.has(F_LAYOUT_DIRTY) == true) {
                        host.hostRequestLayoutOnce()
                        host.hostInvalidateOnce()
                    }
                }
            }
        }
    }
}

/** Gesture drag handler attached to an [LNode] by `Modifier.draggable`. */
internal class DragHandler(
    val onDelta: (Float) -> Float,
    val onDragStarted: ((crow.ui.Offset) -> Unit)?,
    val onDragStopped: ((Float) -> Unit)?,
    val enabled: Boolean,
    val reverseDirection: Boolean,
    val interaction: crow.style.Interaction?,
    /** `Modifier.draggable(startDragImmediately = true)`: the drag starts at the touch down. */
    val startImmediately: Boolean = false,
    /**
     * Optional dynamic enablement predicate (e.g. `Pager`'s live `userScrollEnabled` prop),
     * evaluated untracked on gesture hit-test.
     */
    val enabledProvider: (() -> Boolean)? = null,
    /**
     * Mounting owner captured so drag callbacks resolve contexts such as `router()` or theme
     * locals.
     */
    val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) {
    val isEnabled: Boolean
        get() = enabledProvider?.let { crow.signals.untrack(it) } ?: enabled

    inline fun <R> invoke(crossinline block: () -> R): R {
        val o = owner
        return if (o != null && !o.isDisposed) {
            crow.signals.runWithOwner(o) { crow.signals.handlerView { block() } }
        } else {
            crow.signals.handlerView { block() }
        }
    }
}

/** Single-finger 2D drag gesture handler attached to an [LNode] by `Modifier.draggable2D`. */
internal class Drag2DHandler(
    val onDelta: (crow.ui.Offset) -> crow.ui.Offset,
    val onDragStarted: ((crow.ui.Offset) -> Unit)?,
    val onDragStopped: ((crow.ui.Velocity) -> Unit)?,
    val enabled: Boolean,
    val interaction: crow.style.Interaction?,
    val startImmediately: Boolean = false,
    val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) {
    inline fun <R> invoke(crossinline block: () -> R): R {
        val o = owner
        return if (o != null && !o.isDisposed) {
            crow.signals.runWithOwner(o) { crow.signals.handlerView { block() } }
        } else {
            crow.signals.handlerView { block() }
        }
    }
}

/** State most nodes never need, allocated on first use. */
internal class NodeExt {
    var host: PlatformHost? = null
    /**
     * Explicit layout direction when [LNode.F_DIR_EXPLICIT] is set (`true` = RTL, `false` = LTR).
     */
    var explicitRtl: Boolean = false
    var nodeOwner: crow.signals.Owner? = null
    var handlerOwner: crow.signals.Owner? = null
    var clickOwner: crow.signals.Owner? = null
    var onClick: (() -> Unit)? = null
    var clickLabel: String? = null
    var onLongClick: (() -> Unit)? = null
    var longClickLabel: String? = null
    var onDoubleClick: (() -> Unit)? = null
    var doubleClickLabel: String? = null
    var touchLongClick: Boolean = false
    var hapticOnLongClick: Boolean = true
    var horizontalDrag: DragHandler? = null
    var verticalDrag: DragHandler? = null
    var drag2D: Drag2DHandler? = null
    var contentDescription: String? = null
    var stateDescription: String? = null
    var liveRegion: Int = 0
    var semanticsHidden: Boolean = false
    var minTouchTargetPx: Int = 0
    var subtreeTouchExpansion: Boolean = false
    var interaction: crow.style.Interaction? = null
    var rovingGroup: RovingGroupDelegate? = null
    var rovingContainer: RovingGroupDelegate? = null
    var accessibilityId: Int = 0
    var role: Int = LNode.ROLE_NONE
    var scrollY: Int = 0
    var maxScrollY: Int = 0
    var scrollX: Int = 0
    var maxScrollX: Int = 0
    var onScrollChange: ((value: Int, maxValue: Int) -> Unit)? = null
    var onScrollTouchInterrupt: (() -> Boolean)? = null
    var overscroll: PlatformOverscroll? = null
    var nestedScrollConnections: ArrayList<crow.ui.NestedScrollConnection>? = null
    var contentChanges: Int = 0
    var layer: PlatformRenderLayer? = null
    /** This subtree as a glass backdrop replays it (glass inside drawn as frost); see drawReplayed. */
    var replayLayer: PlatformRenderLayer? = null
    /** The content generation [replayLayer] was recorded at. */
    var replayGeneration: Long = -1L
    var chunks: Array<PlatformRenderLayer?>? = null
    var chunkDirty: BooleanArray? = null
    var chunkWidth: Int = -1
    var chunksStale: Boolean = true

    /** Outer margins in px (see LNode's box model). */
    var marginLeft: Int = 0
    var marginTop: Int = 0
    var marginRight: Int = 0
    var marginBottom: Int = 0

    /**
     * Linear containers: children whose layout changed since the last measure (see LNode.measure).
     */
    var dirtyChildren: ArrayList<LNode>? = null

    /**
     * Background corner radii (Path.addRoundRect order), gradient, brush, elevation, fill fraction,
     * row arrangement.
     */
    var cornerRadii: FloatArray? = null
    var hasGradient: Boolean = false
    var gradientTop: Int = 0
    var gradientBottom: Int = 0
    var brushBackground: crow.ui.Brush? = null
    var shaderCache: PlatformShaderCache? = null
    var elevation: Float = 0f
    var widthFraction: Float = 1f
    var arrangement: Int = LNode.ARRANGE_START
    var spacing: Int = 0
    var childAlignBox: Int = LNode.ALIGN_UNSET
    var childAlignVertical: Int = LNode.ALIGN_UNSET
    var childAlignHorizontal: Int = LNode.ALIGN_UNSET

    /** Clipping (Modifier.clip) at its position in the modifier chain. */
    var clipShape: Int = LNode.SHAPE_RECT
    var clipRadii: FloatArray? = null
    var clipInsetLeft: Int = 0
    var clipInsetTop: Int = 0
    var clipInsetRight: Int = 0
    var clipInsetBottom: Int = 0
    var clipBeforeBackground: Boolean = false
    var clipBeforeBorder: Boolean = false

    /** Border stroke (Modifier.border), drawn inside the box over the background. */
    var borderWidth: Float = 0f
    var borderColor: Int = 0
    var borderShape: Int = LNode.SHAPE_RECT
    var borderRadii: FloatArray? = null

    /** Post-placement size-change callback (Modifier.onSizeChanged). */
    var onSizeChanged: ((width: Int, height: Int) -> Unit)? = null
    var lastSizeWidth: Int = -1
    var lastSizeHeight: Int = -1
    var pendingWidth: Int = 0
    var pendingHeight: Int = 0

    /** Post-placement position-and-size callback (Modifier.onPlaced). */
    var onPlaced: ((x: Int, y: Int, width: Int, height: Int) -> Unit)? = null
    var lastPlacedX: Int = 0
    var lastPlacedY: Int = 0
    var lastPlacedW: Int = -1
    var lastPlacedH: Int = -1
    var lastPlacedRtl: Boolean = false

    /** Post-placement / post-scroll global position callback (Modifier.onGloballyPositioned). */
    var onGloballyPositioned: ((rootX: Int, rootY: Int, width: Int, height: Int) -> Unit)? = null
    var lastGlobalX: Int = 0
    var lastGlobalY: Int = 0
    var lastGlobalW: Int = -1
    var lastGlobalH: Int = -1

    /** Paddings that change after mount (see LNode.addDynamicPadding). */
    var dynamicPaddings: ArrayList<DynamicPadding>? = null

    /** The window insets the node pads by, as an inset-type mask (see LNode.paddedInsets). */
    var paddedInsets: Int = 0

    /** The node's glass surface, if it is one (see GlassEngine). */
    var glass: PlatformGlassSurface? = null

    /** Run at the start of each measure of the node (see LNode.addMeasureHook). */
    var measureHooks: ArrayList<() -> Unit>? = null

    /** Overlay color and the node's own animations (see LNode.animateBackground). */
    var overlayColor: Int = 0
    var animator: NodeAnimator? = null
    var onPressedChanged: ((Boolean) -> Unit)? = null
    var extraPressedChanged: ArrayList<(Boolean) -> Unit>? = null
    var onHoveredChanged: ArrayList<(Boolean) -> Unit>? = null
    var onFocusChanged: ArrayList<(Boolean, Boolean) -> Unit>? = null
    var onKeyEvent: ArrayList<(crow.ui.PlatformKeyEvent) -> Boolean>? = null
    var indication: crow.ui.Indication? = null
    var indicationOwner: crow.signals.Owner? = null
    var interactionState: crow.ui.InteractionState? = null
    var indicationStage: Int = -1
    var checked: Int = LNode.NOT_CHECKABLE
    var selected: Boolean = false
    var rangeInfo: FloatArray? = null
    var rangeStep: Float = 0f
    var rangeSetValue: ((Float) -> Unit)? = null
    var rangeBoundsInfo: FloatArray? = null
    var rangeBoundsStep: Float = 0f
    var rangeSetBounds: ((Float, Float) -> Unit)? = null
    var expanded: Int = LNode.NOT_EXPANDABLE
    var hasPopup: Boolean = false
    var fieldLabel: String? = null
    var errorMessage: String? = null
    var labelAnchor: crow.ui.AnchorRef? = null
    var errorAnchor: crow.ui.AnchorRef? = null
    var errorAnchorActive: Boolean = false
    var agentConfirmReason: String? = null
    var agentSecret: Boolean = false
    var agentHidden: Boolean = false
    var pagerCount: Int = -1
    var pagerCurrentPage: Int = 0
    var pagerLabelProvider: ((Int) -> String)? = null
    var pagerSelectPage: ((Int) -> Boolean)? = null
    var semanticsActions: ArrayList<SemanticsAction>? = null

    /** Custom drawing (see LNode.setDraw) and the scopes it reuses. */
    var drawEntries: ArrayList<DrawEntry>? = null
    var drawWithContent: (crow.ui.ContentDrawScope.() -> Unit)? = null
    var drawWithContentOwner: crow.signals.Owner? = null
    var contentStage: Int = -1
    var drawReaction: crow.signals.Reaction? = null
    var drawScope: crow.ui.DrawScope? = null
    var contentDrawScope: crow.ui.ContentDrawScope? = null
    var drawDensity: Float = 1f

    /** The tracked draw pass (see LNode.drawSelf) and its arguments, set for the pass only. */
    var drawPass: (() -> Unit)? = null
    var passCanvas: PlatformCanvas? = null
    var passX: Float = 0f
    var passY: Float = 0f

    /**
     * Order-dependent layout modifier chain, allocated only when flat fields cannot express the
     * order.
     */
    var layoutChain: ArrayList<LayoutOp>? = null
    var stageConstraints: IntArray? = null
    var stageBounds: IntArray? = null
    var chainMinX: Int = 0
    var chainMinY: Int = 0
    var chainMaxX: Int = 0
    var chainMaxY: Int = 0
    var bgStage: Int = -1
    var glassStage: Int = -1
    var shadowStage: Int = -1
    var clipStage: Int = -1
    var borderStage: Int = -1
    var clickStage: Int = -1
    var sizeChangedStage: Int = -1
    var placedStage: Int = -1
    var globalPosStage: Int = -1
    var lastInnerMaxW: Int = 0

    /** Layer properties (see LNode.setLayerProperties). */
    var hasLayerProps: Boolean = false
    var layerAlpha: Float = 1f
    var layerTx: Float = 0f
    var layerTy: Float = 0f
    var layerScaleX: Float = 1f
    var layerScaleY: Float = 1f
    var layerRotation: Float = 0f
    var layerRotationX: Float = 0f
    var layerRotationY: Float = 0f
    var layerCameraDistance: Float = 8f
    var layerPivotX: Float = 0.5f
    var layerPivotY: Float = 0.5f
    var layerCornerTopStart: Float = 0f
    var layerCornerTopEnd: Float = 0f
    var layerCornerBottomEnd: Float = 0f
    var layerCornerBottomStart: Float = 0f
    var layerScrimAlpha: Float = 0f
    var layerScrimColor: Int = 0xFF000000.toInt()
    var layerShadowElevation: Float = 0f
    var layerEdgeShadowAlpha: Float = 0f
    var layerZIndex: Float = 0f
    var layerOffscreen: Boolean = false
    var boundsTx: Float = 0f
    var boundsTy: Float = 0f
    var layerBlurRadiusPx: Float = 0f
    var cachedBlurRadiusPx: Float = 0f
    var cachedBlurEffect: Any? = null // cached android.graphics.RenderEffect for layerBlurRadiusPx
    var layerRenderEffect: Any? = null // android.graphics.RenderEffect on API 31+
    var hitFilter: ((Int, Int) -> Boolean)? = null
    var lastPointerLocalX: Float = Float.NaN
    var lastPointerLocalY: Float = Float.NaN
    var transformHandler: TransformHandler? = null

    val hasLayerCorners: Boolean
        get() =
            layerCornerTopStart > 0f ||
                layerCornerTopEnd > 0f ||
                layerCornerBottomEnd > 0f ||
                layerCornerBottomStart > 0f

    /** Placement offset and layer clip (see LNode.setPlacementOffset, LNode.setLayerClip). */
    var placeDx: Int = 0
    var placeDy: Int = 0
    var hasLayerClip: Boolean = false
    var layerClipLeft: Int = 0
    var layerClipTop: Int = 0
    var layerClipRight: Int = 0
    var layerClipBottom: Int = 0

    /**
     * One-entry-per-query-kind intrinsic measurement cache (`[key0, val0, ..., key3, val3]` for
     * minW, maxW, minH, maxH).
     *
     * **Invariant:** an intrinsic cache entry is trusted (and written) only while the node is
     * layout-clean (`!has(F_LAYOUT_DIRTY)`). While the node is dirty, reads always miss and writes
     * are skipped; transitioning a node from clean to dirty (in `invalidateLayout` and
     * `markSubtreeDirty`) clears its entries. Because layout dirtiness propagates upward, a clean
     * node's entire subtree is guaranteed clean, so `invalidateLayout` keeps its early stop at the
     * first already-dirty ancestor without walking to the root.
     */
    var intrinsicCache: IntArray? = null

    /** True when a custom `Layout` omitted this child during its most recent place pass. */
    var unplaced: Boolean = false

    /** Outermost identifier attached by `Modifier.layoutId`. */
    var layoutId: Any? = null

    /** Cached `Placeable` reused across measures of a custom `Layout` child. */
    var customPlaceable: Any? = null
}

/** Multi-touch transform gesture handler attached to an [LNode] by `Modifier.transformable`. */
internal class TransformHandler(
    val onTransform: (zoomChange: Float, panChange: crow.ui.Offset, rotationChange: Float) -> Unit,
    val lockRotationOnZoomPan: Boolean = false,
    val enabled: Boolean = true,
    /**
     * Mounting owner captured so multi-touch callbacks resolve contexts such as theme locals or
     * router.
     */
    val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) {
    inline fun <R> invoke(crossinline block: () -> R): R {
        val o = owner
        return if (o != null && !o.isDisposed) {
            crow.signals.runWithOwner(o) { crow.signals.handlerView { block() } }
        } else {
            crow.signals.handlerView { block() }
        }
    }
}

/** One `drawBehind` block, at its stage of the modifier chain (see [LNode.setDraw]). */
internal class DrawEntry(
    val block: crow.ui.DrawScope.() -> Unit,
    var stage: Int,
    val belowBackground: Boolean,
    val owner: crow.signals.Owner? = null,
)

/** One layout-affecting modifier step in an order-dependent chain (see [LNode.measureChain]). */
internal sealed class LayoutOp {
    class Pad(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val relative: Boolean = false,
    ) : LayoutOp()

    class DynamicPad(val pad: DynamicPadding) : LayoutOp()

    /**
     * A fixed size, or a live one when a [DynamicSize] owns it (then [width] and [height] change).
     */
    class Size(var width: Int, var height: Int, val widthFraction: Float) : LayoutOp()

    class SizeIn(val minWidth: Int, val maxWidth: Int, val minHeight: Int, val maxHeight: Int) :
        LayoutOp()

    class DefaultMinSize(val minWidth: Int, val minHeight: Int) : LayoutOp()

    class RequiredSize(val width: Int, val height: Int) : LayoutOp()

    class WrapContent(
        val horizontal: Boolean,
        val vertical: Boolean,
        val horizontalBias: Float,
        val verticalBias: Float,
        val unbounded: Boolean,
    ) : LayoutOp()

    class AspectRatio(
        val ratio: Float,
        val matchHeightConstraintsFirst: Boolean,
    ) : LayoutOp()

    class Intrinsic(
        val horizontal: Boolean,
        val max: Boolean,
    ) : LayoutOp()
}

/**
 * A size of one node that can change after mount ([LNode.addDynamicSize]): [set] changes it and
 * re-measures, never remounts. [LNode.WRAP] leaves an axis to the content; [LNode.FILL] fills it.
 */
public class DynamicSize
internal constructor(private val node: LNode, private val op: LayoutOp.Size) {
    /** Sets the size in px (or [LNode.WRAP] / [LNode.FILL] per axis). */
    public fun set(width: Int, height: Int) {
        if (op.width == width && op.height == height) return
        op.width = width
        op.height = height
        node.invalidateLayout()
    }
}

/**
 * Padding of one node that can change after mount (window insets): [set] moves the node's padding
 * (or, once its box was established after this padding, its margin) by the difference, or updates
 * its stage in the node's order-dependent layout chain and invalidates layout.
 */
public class DynamicPadding
internal constructor(
    private val node: LNode,
    internal var inMargin: Boolean,
    internal var inChain: Boolean = false,
    internal val relative: Boolean = false,
) {
    internal var left: Int = 0
    internal var top: Int = 0
    internal var right: Int = 0
    internal var bottom: Int = 0

    /** Sets this padding's amount, in px. */
    public fun set(left: Int, top: Int, right: Int, bottom: Int) {
        val dl = left - this.left
        val dt = top - this.top
        val dr = right - this.right
        val db = bottom - this.bottom
        if (dl == 0 && dt == 0 && dr == 0 && db == 0) return
        this.left = left
        this.top = top
        this.right = right
        this.bottom = bottom
        if (!inChain) {
            if (inMargin) {
                node.addMargin(dl, dt, dr, db)
            } else {
                node.paddingLeft += dl
                node.paddingTop += dt
                node.paddingRight += dr
                node.paddingBottom += db
            }
        }
        node.invalidateLayout()
    }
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
