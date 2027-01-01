package crow.ui.node

import crow.motion.Spring
import crow.signals.IntBindable
import kotlin.jvm.JvmField
import kotlin.math.max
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
 * The class holds the state and the tree. The passes over it are extensions in the other
 * `LNode*.kt` files: measure, intrinsics, place, layout chain, hit testing, input handlers,
 * semantics, layer and draw.
 *
 * All dimensions, offsets, and radii are in pixels unless noted otherwise. All public members are
 * main-thread only.
 *
 * @param kind Container or leaf kind: [BOX], [ROW], [COLUMN], [SCROLL], [HSCROLL], [TEXT], [LAZY],
 *   [IMAGE], or [TEXT_FIELD].
 */
public open class LNode(@JvmField public val kind: Int) : IntBindable {
    init {
        activeMountProbe?.onNodeCreated(this)
    }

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

    internal fun addGlassBelow(delta: Int) {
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
    @JvmField internal var cachedMaxWidth = -1
    @JvmField internal var cachedMaxHeight = -1

    /** True until the first measure. */
    internal val neverMeasured: Boolean
        get() = cachedMaxWidth == -1

    /** Position among the parent's children (locates draw chunks). */
    internal var indexInParent: Int = 0

    internal fun ext(): NodeExt =
        ext
            ?: NodeExt().also {
                ext = it
                activeMountProbe?.onNodeExtAllocated(this)
            }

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

    /** Accessibility label for images or non-text controls, or null when decorative. */
    public var contentDescription: String?
        get() = ext?.contentDescription
        set(value) {
            if (value == contentDescription) return
            ext().contentDescription = value
            notifyAccessibilityChange()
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
        if (child.isAnchor) {
            ext?.chunksStale = true
        } else {
            structureChanged()
        }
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
        if (child.isAnchor) {
            ext?.chunksStale = true
        } else {
            structureChanged()
        }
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

    /** True after this node has been drawn at least once. */
    internal val hasDrawn: Boolean
        get() = has(F_DRAWN)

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
            // Nothing below was measured while dormant, and incremental layout only revisits
            // children marked dirty: waking lays out the subtree again, while keeping clean
            // hardware layers whose display lists still match.
            if (!value) markSubtreeDirty(dirtyAllLayers = false)
            visibilityChanged()
        }

    private fun markSubtreeDirty(dirtyAllLayers: Boolean = true) {
        set(F_LAYOUT_DIRTY, true)
        clearIntrinsicCache()
        val l = ext?.layer
        if (l != null) {
            if (
                dirtyAllLayers ||
                    has(F_LAYER_DIRTY) ||
                    !layerHasDisplayList(l) ||
                    ext?.shaderCache?.hasActiveTimer == true
            ) {
                queueLayerDirty(this)
            }
        }
        if (isLinear) set(F_CHILDREN_CLEAN, false)
        children?.let { for (c in it) c.markSubtreeDirty(dirtyAllLayers) }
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

    /** True for zero-size region anchors: excluded from linear spacing and arrangements. */
    internal var isAnchor: Boolean
        get() = has(F_ANCHOR)
        set(value) {
            set(F_ANCHOR, value)
        }

    // --- Box model & order-dependent layout chain --------------------------------------------
    // Order-dependent chains are in LNodeLayoutChain.kt.

    /** Whether a size, background or click target has established this node's box (see above). */
    public val isBoxEstablished: Boolean
        get() = has(F_BOX)

    /**
     * Marks the node's box as established: padding so far becomes margin, later padding is inner.
     */
    public fun establishBox() {
        if (has(F_BOX)) return
        set(F_BOX, true)
        if (paddingLeft or paddingTop or paddingRight or paddingBottom != 0) {
            val rel = has(F_PADDING_RELATIVE)
            if (rel) set(F_PADDING_RELATIVE, false)
            if (rel && paddingLeft != paddingRight) set(F_MARGIN_RELATIVE, true)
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
        if (left != right && has(F_PADDING_RELATIVE)) {
            if (!has(F_BOX)) establishBox()
            promoteToLayoutChain().add(LayoutOp.Pad(left, top, right, bottom))
            return
        }
        paddingLeft += left
        paddingTop += top
        paddingRight += right
        paddingBottom += bottom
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
     * Adds padding whose amount can change after mount (for example animated insets or style
     * padding) at this point in the modifier order. Like [addPadding], it becomes outer margin if
     * [establishBox] runs after it, or a `LayoutOp.DynamicPad` stage if the node uses a layout
     * chain; [DynamicPadding.set] triggers a layout pass.
     */
    public fun addDynamicPadding(): DynamicPadding {
        if (has(F_PADDING_RELATIVE) && ext?.layoutChain == null) {
            if (!has(F_BOX)) establishBox()
            promoteToLayoutChain()
        }
        val e = ext()
        val chain = e.layoutChain
        val pad = DynamicPadding(this, inMargin = false, inChain = chain != null, relative = false)
        (e.dynamicPaddings ?: ArrayList<DynamicPadding>(1).also { e.dynamicPaddings = it }).add(pad)
        chain?.add(LayoutOp.DynamicPad(pad))
        return pad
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
        get() {
            val e = ext ?: return 0
            return if (has(F_MARGIN_RELATIVE) && effectiveRtl()) e.marginRight else e.marginLeft
        }

    internal val marginTop: Int
        get() = ext?.marginTop ?: 0

    internal val marginRight: Int
        get() {
            val e = ext ?: return 0
            return if (has(F_MARGIN_RELATIVE) && effectiveRtl()) e.marginLeft else e.marginRight
        }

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
        val e = ext()
        if (topLeft == topRight && topRight == bottomRight && bottomRight == bottomLeft) {
            e.uniformCornerRadius = topLeft
            e.cornerRadii = null
        } else {
            e.uniformCornerRadius = 0f
            e.cornerRadii =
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
        }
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
        if (currentMeasureNode === this) return currentMeasureRtl == 1
        if (currentPlaceNode === this) return currentPlaceRtl
        return resolveEffectiveRtl()
    }

    internal fun resolveEffectiveRtl(): Boolean {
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

    /** Makes this node clickable: click handler, focusable, semantics role (unless already set). */
    public fun clickable(role: Int = ROLE_BUTTON, onClick: () -> Unit) {
        setClickable(role = role, onClick = onClick, owner = crow.signals.currentOwner())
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
        if (!has(F_HIDDEN) && !has(F_DORMANT)) {
            val l = ext?.layer
            if (l != null && (has(F_LAYER_DIRTY) || !layerHasDisplayList(l))) {
                queueLayerDirty(this)
            }
        }
        markEnclosingDirty(this)?.let {
            val fromOverlay = isInOverlayLayer(it)
            it.hostRequestLayoutOnce(fromOverlay)
            it.hostInvalidateOnce(fromOverlay)
        }
    }

    /** Requests a redraw without re-measuring (draw-phase change). */
    public fun invalidateDraw() {
        val e = ext
        if (e != null && e.layer != null) {
            // Only this layer is re-recorded; the host's recording, which draws it, stays valid.
            markLayerDirty(this)?.let { it.hostInvalidateLayers(isInOverlayLayer(it)) }
            return
        }
        if (has(F_DRAWN) && ++ext().contentChanges >= PROMOTE_AFTER && supportsHardwareLayers()) {
            set(F_PROMOTE, true)
        }
        invalidateEnclosing(this)
    }

    /**
     * Re-records what contains [from]'s drawing and requests a frame: the chunks on the way up, to
     * the nearest layer or the root (see [markEnclosingDirty] for why a chunk alone isn't enough).
     */
    internal fun invalidateEnclosing(from: LNode) {
        var node = from
        while (true) {
            val p =
                node.parent
                    ?: return node.host?.let { it.hostInvalidateOnce(from.isInOverlayLayer(it)) }
                        ?: Unit
            val pe = p.ext
            if (pe != null) {
                markChunkDirty(pe, node)
                if (pe.layer != null) {
                    markLayerDirty(p)?.let { it.hostInvalidateLayers(from.isInOverlayLayer(it)) }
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
     * removes the clip. A RenderNode property, like [setPlacementOffset]. [radius] (px) rounds the
     * corners of what is left, for drawing only.
     */
    @JvmOverloads
    public fun setLayerClip(left: Int, top: Int, right: Int, bottom: Int, radius: Float = 0f) {
        val e = ext()
        val on = left != 0 || top != 0 || right != 0 || bottom != 0 || radius > 0f
        if (
            e.hasLayerClip == on &&
                e.layerClipLeft == left &&
                e.layerClipTop == top &&
                e.layerClipRight == right &&
                e.layerClipBottom == bottom &&
                e.layerClipRadius == radius
        )
            return
        e.hasLayerClip = on
        e.layerClipLeft = left
        e.layerClipTop = top
        e.layerClipRight = right
        e.layerClipBottom = bottom
        e.layerClipRadius = radius
        layerGeometryChanged(e)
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
     * Calls [listener] when this node gains or loses focus; `visible` is true when focus came from
     * the keyboard (Tab, the IME's next action), when a focus ring should show (see
     * `crow.style.Interaction`). Several modifiers can listen on one node: call the returned
     * function to stop.
     */
    public fun addOnFocusChanged(
        listener: (focused: Boolean, visible: Boolean) -> Unit
    ): () -> Unit = addOnFocusChangedWithOwner(listener, crow.signals.currentOwner())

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
        val e = ext
        if (e != null && e.layer != null) return markLayerDirty(this)
        if (has(F_DRAWN) && ++ext().contentChanges >= PROMOTE_AFTER && supportsHardwareLayers()) {
            set(F_PROMOTE, true)
        }
        return markEnclosingDirty(this)
    }

    /**
     * Marks every recording that would replay [from]'s old drawing dirty: the chunks on the way up,
     * to the nearest ancestor layer (or the root, which always draws). A chunk alone isn't enough:
     * it is only re-recorded when its parent draws, and a clean layer or outer chunk around that
     * parent replays its last recording instead.
     */
    internal fun markEnclosingDirty(from: LNode): PlatformHost? {
        var node = from
        while (true) {
            val p = node.parent ?: return node.host
            val pe = p.ext
            if (pe != null) {
                markChunkDirty(pe, node)
                if (pe.layer != null) return markLayerDirty(p)
            }
            node = p
        }
    }

    /**
     * Marks the chunk holding [child] dirty when its parent (whose ext is [pe]) draws its children
     * in chunks. A parent can be both a layer and chunked: re-recording the layer replays every
     * clean chunk as it was, so the child's own chunk must be marked too, or a child that moved or
     * redrew stays where and as it was first recorded.
     */
    private fun markChunkDirty(pe: NodeExt, child: LNode) {
        val dirty = pe.chunkDirty ?: return
        val k = child.indexInParent / CHUNK_SIZE
        if (k < dirty.size) dirty[k] = true
    }

    internal fun markLayerDirty(node: LNode): PlatformHost? {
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
    internal fun directOwner(): crow.signals.Owner? = ext?.let {
        it.nodeOwner ?: it.handlerOwner ?: it.clickOwner ?: it.indicationOwner
    }

    /** Nearest owner captured on this node or an ancestor. */
    internal fun resolvedOwner(): crow.signals.Owner? {
        var cur: LNode? = this
        while (cur != null) {
            cur.directOwner()?.let {
                return it
            }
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
                current.isHidden ||
                    current.isDormant ||
                    current.isUnplaced ||
                    current.isLayerInvisible
            )
                return null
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
                    bottom =
                        minOf(bottom, (current.measuredHeight - current.marginBottom).toFloat())
                }
                if (right <= left || bottom <= top) return null
            }
            if (parent == null) return current
            if (!transformed) {
                val dx =
                    current.x + current.offsetX + current.layerTranslationX -
                        (if (parent.offsetsChildrenX) parent.childScrollOffsetX else 0)
                val dy =
                    current.y + current.offsetY + current.layerTranslationY -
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

    /** Called after each real measure of this node, with its measured size set. */
    internal open fun measured() {}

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
                    for (i in 0 until list.size) {
                        val c = list[i]
                        // (maxHeight is bounded here: see measure's check for scroll containers.)
                        c.measure(childMaxW, INFINITE)
                        w = max(w, c.measuredWidth)
                        h += c.measuredHeight
                    }
            HSCROLL ->
                if (list != null)
                    for (i in 0 until list.size) {
                        val c = list[i]
                        // (maxWidth is bounded here: see measure's check for scroll containers.)
                        c.measure(INFINITE, childMaxH)
                        w += c.measuredWidth
                        h = max(h, c.measuredHeight)
                    }
            else ->
                if (list != null)
                    for (i in 0 until list.size) {
                        val c = list[i]
                        c.measure(childMaxW, childMaxH)
                        w = max(w, c.measuredWidth)
                        h = max(h, c.measuredHeight)
                    }
        }
        contentWidth = w
        contentHeight = h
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

    internal open fun drawContent(canvas: PlatformCanvas, ox: Float, oy: Float) {}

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

        internal val scratchPoint = IntArray(2)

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
        internal const val MAX_DIRTY_CHILDREN: Int = 128

        internal const val F_LAYOUT_DIRTY = 1
        internal const val F_NEEDS_PLACE = 1 shl 1
        internal const val F_LAST_EXACT = 1 shl 2
        internal const val F_DRAWN = 1 shl 3
        internal const val F_FOCUSABLE = 1 shl 4
        internal const val F_PROMOTE = 1 shl 5
        internal const val F_LAYER_DIRTY = 1 shl 6
        internal const val F_HIDDEN = 1 shl 7
        internal const val F_BOX = 1 shl 8
        internal const val F_DORMANT = 1 shl 9
        private const val F_INERT = 1 shl 10
        internal const val F_CLIP = 1 shl 11
        internal const val F_HAS_BG = 1 shl 12
        internal const val F_SIZE_CHANGED = 1 shl 13

        /**
         * Linear containers: every child was measured; later changes are in NodeExt.dirtyChildren.
         */
        internal const val F_CHILDREN_CLEAN = 1 shl 14

        /**
         * Columns: the last measure gave some children a weighted share (any child change moves
         * every share).
         */
        internal const val F_WEIGHTED_CHILDREN = 1 shl 15

        /** Explicitly disabled for accessibility (see [isDisabled], [isEnabled]). */
        private const val F_DISABLED = 1 shl 16

        /** Section heading for accessibility navigation (see [isHeading]). */
        internal const val F_HEADING = 1 shl 17

        /** Explicit descendant merging for accessibility (see [mergeDescendants]). */
        internal const val F_MERGE_DESCENDANTS = 1 shl 18

        /**
         * Semantics cleared and replaced (`Modifier.clearAndSetSemantics`; see [clearSemantics]).
         */
        internal const val F_CLEAR_SEMANTICS = 1 shl 19

        /** Zero-size region anchor node (excluded from linear spacing/arrangements). */
        private const val F_ANCHOR = 1 shl 20

        /** Inert because a modal overlay covers it (see isCoveredByOverlay). */
        private const val F_COVERED = 1 shl 22
        internal const val F_WEIGHT_WRAP = 1 shl 23

        /** Inert for either reason. */
        internal const val F_INERT_ANY = F_INERT or F_COVERED

        /** Takes touches that land on it even without a click handler (an overlay's surface). */
        internal const val F_BLOCKS_HITS = 1 shl 21

        /**
         * Node has an explicit layout direction stored in [NodeExt.explicitRtl] (else inherits).
         */
        internal const val F_DIR_EXPLICIT = 1 shl 27

        /**
         * Node's layout chain contains a [LayoutOp.Intrinsic] step (bypasses incremental column
         * fast path).
         */
        internal const val F_HAS_INTRINSIC = 1 shl 28

        /** Node scrolls vertically via `Modifier.verticalScroll` (orthogonal to [kind]). */
        internal const val F_SCROLL_VERTICAL = 1 shl 29

        /** Node scrolls horizontally via `Modifier.horizontalScroll` (orthogonal to [kind]). */
        internal const val F_SCROLL_HORIZONTAL = 1 shl 30

        /** User scroll gestures disabled on this scroll container (`enabled = false`). */
        internal const val F_SCROLL_DISABLED = 1 shl 31

        /** Sentinel stored in [NodeExt.intrinsicCache] key slots to mark an empty entry. */
        internal const val INTRINSIC_CACHE_EMPTY = -1

        /** Flat-path [paddingLeft]/[paddingRight] hold logical start/end (flipped in RTL). */
        internal const val F_PADDING_RELATIVE = 1 shl 24

        /**
         * Flat-path [NodeExt.marginLeft]/[NodeExt.marginRight] hold logical start/end (flipped in
         * RTL).
         */
        internal const val F_MARGIN_RELATIVE = 1 shl 25

        /** This node or at least one descendant has an [onGloballyPositioned] callback. */
        internal const val F_SUBTREE_GLOBAL_POS = 1 shl 26

        internal var measuringDepth = 0
        internal var currentMeasureNode: LNode? = null
        internal var currentMeasureRtl: Int = -1
        internal var placingDepth = 0
        internal var currentPlaceNode: LNode? = null
        internal var currentPlaceRtl: Boolean = false
    }
}
