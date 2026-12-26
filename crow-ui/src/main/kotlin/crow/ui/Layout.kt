package crow.ui

import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.signals.Reaction
import crow.signals.latest
import crow.signals.reaction
import crow.signals.runWithOwner
import crow.ui.node.LNode
import crow.ui.node.contentInsetBottom
import crow.ui.node.contentInsetRight
import crow.ui.node.maxIntrinsicHeight
import crow.ui.node.maxIntrinsicWidth
import crow.ui.node.measure
import crow.ui.node.minIntrinsicHeight
import crow.ui.node.minIntrinsicWidth
import crow.ui.node.moveTo
import crow.ui.node.placeInternal
import java.util.Collections
import kotlin.math.roundToInt

/**
 * Unbounded measure constraint (for example, `maxHeight` inside a vertical scroll container or
 * `maxWidth` inside a horizontal scroll container). Equal to [LNode.INFINITE] (`Int.MAX_VALUE`).
 */
public const val UnboundedSize: Int = LNode.INFINITE

/**
 * A child of [Layout] that has been measured in the current layout pass, holding its resulting
 * [width] and [height] in pixels. Pass it to [PlacementScope.place] or
 * [PlacementScope.placeRelative] inside [MeasureScope.layout].
 *
 * Instances are cached per child across layout passes to avoid per-measure allocations; do not
 * retain or place a [Placeable] from an earlier pass.
 */
public class Placeable internal constructor(internal val node: LNode) {
    /** Measured width of the child in pixels. */
    public var width: Int = 0
        internal set

    /** Measured height of the child in pixels. */
    public var height: Int = 0
        internal set

    internal var layoutNode: CustomLayoutNode? = null
    internal var childIndex: Int = -1
    internal var measuredPass: Int = 0
    internal var placedInPass: Int = 0
    internal var placedSlot: Int = -1
}

/**
 * A visible child of [Layout] that can be measured via [measure] or queried for intrinsic sizes
 * inside [Layout]'s `measurePolicy`. Region anchors (`If`, `For`, `Switch`), hidden nodes, and
 * dormant nodes are excluded so `measurables[0]` is always the first visible child.
 */
public class Measurable internal constructor() {
    internal var owner: CustomLayoutNode? = null
    internal var node: LNode? = null
    internal var childIndex: Int = -1
    internal var pass: Int = 0
    internal var queriedIntrinsicPass: Int = 0

    internal fun bind(owner: CustomLayoutNode, node: LNode, index: Int, pass: Int) {
        this.owner = owner
        this.node = node
        this.childIndex = index
        this.pass = pass
    }

    internal fun clear() {
        this.owner = null
        this.node = null
        this.childIndex = -1
        this.pass = 0
    }

    /** Identifier attached by the outermost [Modifier.layoutId] on this child, or `null`. */
    public val layoutId: Any?
        get() = requireNode().layoutId

    /**
     * Measures this child within [maxWidth] × [maxHeight] pixels (pass [UnboundedSize] for an
     * unbounded axis).
     *
     * When [exactWidth] is `true`, the child takes exactly [maxWidth] (what weighted `Row` children
     * receive), so a wrap-content child fills a fixed cell. Child measurement runs outside the
     * parent layout's tracking reaction so child measure hooks neither subscribe the parent nor
     * fail on signal writes.
     */
    public fun measure(maxWidth: Int, maxHeight: Int, exactWidth: Boolean = false): Placeable {
        val c = requireNode()
        val layout =
            owner
                ?: throw IllegalStateException(
                    "Measurable for child index $childIndex is no longer valid"
                )
        check(layout.inMeasurePolicy && pass == layout.measurePass) {
            "Measurable for child index $childIndex can only be measured during its Layout's current measure pass"
        }
        require(maxWidth >= 0) { "maxWidth must be >= 0 (was $maxWidth)" }
        require(maxHeight >= 0) { "maxHeight must be >= 0 (was $maxHeight)" }
        runWithOwner(null) {
            latest {
                c.measure(maxWidth, maxHeight, exactWidth)
            }
        }
        val placeable = layout.placeableFor(c)
        placeable.width = c.measuredWidth
        placeable.height = c.measuredHeight
        placeable.layoutNode = layout
        placeable.childIndex = childIndex
        placeable.measuredPass = layout.measurePass
        return placeable
    }

    /**
     * Minimum width (px) at which this child can render properly given [height] (or
     * [UnboundedSize]).
     */
    public fun minIntrinsicWidth(height: Int): Int {
        val c = requireNode()
        queriedIntrinsicPass = pass
        return runWithOwner(null) { latest { c.minIntrinsicWidth(height) } }
    }

    /**
     * Natural preferred width (px) of this child without wrapping given [height] (or
     * [UnboundedSize]).
     */
    public fun maxIntrinsicWidth(height: Int): Int {
        val c = requireNode()
        queriedIntrinsicPass = pass
        return runWithOwner(null) { latest { c.maxIntrinsicWidth(height) } }
    }

    /**
     * Minimum height (px) at which this child can render properly given [width] (or
     * [UnboundedSize]).
     */
    public fun minIntrinsicHeight(width: Int): Int {
        val c = requireNode()
        queriedIntrinsicPass = pass
        return runWithOwner(null) { latest { c.minIntrinsicHeight(width) } }
    }

    /** Natural preferred height (px) of this child given [width] (or [UnboundedSize]). */
    public fun maxIntrinsicHeight(width: Int): Int {
        val c = requireNode()
        queriedIntrinsicPass = pass
        return runWithOwner(null) { latest { c.maxIntrinsicHeight(width) } }
    }

    private fun requireNode(): LNode =
        node
            ?: throw IllegalStateException("Measurable is no longer valid outside its measure pass")
}

/**
 * Output of [MeasureScope.layout]: the desired content [width] and [height] in pixels and the
 * placement block executed during the place pass.
 */
public class MeasureResult
internal constructor(
    /** Desired content width in pixels (before outer size/padding modifiers). */
    public val width: Int,
    /** Desired content height in pixels (before outer size/padding modifiers). */
    public val height: Int,
    internal val placementBlock: PlacementScope.() -> Unit,
)

/**
 * Receiver scope for [Layout]'s `measurePolicy`.
 *
 * The policy runs in a read-only tracked reaction: reading a reactive signal subscribes the layout
 * so changes re-measure it; writing a normal signal throws
 * [crow.signals.ReactiveWriteInOwnedScopeException]. A layout that needs to publish measured sizes
 * (such as [ScaffoldBase] bar heights) should write an `externalSignal(..., lane = Lane.Immediate)`
 * so content measured later in the same pass reads the fresh value immediately.
 */
public class MeasureScope internal constructor() {
    /** Whether this [Layout]'s effective layout direction is right-to-left. */
    public var isRtl: Boolean = false
        internal set

    /** Display density in pixels per dp. */
    public var density: Float = 1f
        internal set

    /** Converts this [Dp] value to rounded pixels using [density]. */
    public fun Dp.roundToPx(): Int = (value * density).roundToInt()

    /**
     * Ends measurement with content size [width] × [height] pixels and [placementBlock] to position
     * measured children in the place pass.
     *
     * [placementBlock] runs in a read-only tracked scope; writing a normal signal inside it throws
     * [crow.signals.ReactiveWriteInOwnedScopeException].
     */
    public fun layout(
        width: Int,
        height: Int,
        placementBlock: PlacementScope.() -> Unit,
    ): MeasureResult {
        require(width >= 0) { "Layout width must be >= 0 (was $width)" }
        require(height >= 0) { "Layout height must be >= 0 (was $height)" }
        return MeasureResult(width, height, placementBlock)
    }
}

/**
 * Receiver scope for the placement block passed to [MeasureScope.layout].
 *
 * Coordinates are relative to the [Layout]'s real content box ([width] × [height] pixels, which may
 * be larger than the size passed to [MeasureScope.layout] under `fillMaxSize`, `size`, or `sizeIn`
 * modifiers). Any visible child not placed during this pass is omitted from drawing, hit-testing,
 * focus, and accessibility for the pass.
 *
 * Runs in a read-only tracked scope: reading a signal subscribes the layout so changes re-place it;
 * writing a normal signal throws [crow.signals.ReactiveWriteInOwnedScopeException].
 */
public class PlacementScope internal constructor(private val owner: CustomLayoutNode) {
    /**
     * Real content-box width in pixels (may exceed [MeasureResult.width] under sizing modifiers).
     */
    public var width: Int = 0
        internal set

    /**
     * Real content-box height in pixels (may exceed [MeasureResult.height] under sizing modifiers).
     */
    public var height: Int = 0
        internal set

    /** Whether this [Layout]'s effective layout direction is right-to-left. */
    public var isRtl: Boolean = false
        internal set

    internal var density: Float = 1f
    internal var active: Boolean = false

    /** Converts this [Dp] value to rounded pixels. */
    public fun Dp.roundToPx(): Int = (value * density).roundToInt()

    /**
     * Places this [Placeable] at physical coordinates ([x], [y]) pixels inside the content box.
     * Throws if this [Placeable] was not measured in the current layout pass or belongs to a
     * different [Layout].
     */
    public fun Placeable.place(x: Int, y: Int) {
        check(active) { "PlacementScope.place can only be called during the placement pass" }
        owner.recordPlacement(this, x, y)
    }

    /**
     * Places this [Placeable] at start-relative coordinates ([x], [y]) pixels inside the content
     * box: in LTR this places at `x`; in RTL it mirrors horizontally against the real content box
     * [width] (`width - x - this.width`).
     */
    public fun Placeable.placeRelative(x: Int, y: Int) {
        check(active) {
            "PlacementScope.placeRelative can only be called during the placement pass"
        }
        val physX = if (isRtl) this@PlacementScope.width - x - this.width else x
        owner.recordPlacement(this, physX, y)
    }
}

private class LayoutIdModifier(outer: Modifier, private val id: Any) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.setLayoutId(id)
    }
}

/**
 * Tags this child with [id] so an enclosing [Layout]'s `measurePolicy` can look it up via
 * [Measurable.layoutId]. When multiple `layoutId` modifiers are chained on the same node, the
 * outermost one wins (matching Compose).
 */
public fun Modifier.layoutId(id: Any): Modifier = LayoutIdModifier(this, id)

internal class CustomLayoutNode(
    private val env: UiEnv,
    private val measurePolicy:
        MeasureScope.(
            measurables: List<Measurable>, maxWidth: Int, maxHeight: Int,
        ) -> MeasureResult,
) : LNode(BOX) {
    override val placesOwnChildren: Boolean
        get() = true

    private var measureReaction: Reaction? = null
    private var placementReaction: Reaction? = null

    private val measureScope = MeasureScope()
    private val placementScope = PlacementScope(this)

    private val measurablePool = ArrayList<Measurable>()
    private val activeMeasurables = ArrayList<Measurable>()
    private val measurablesView: List<Measurable> = Collections.unmodifiableList(activeMeasurables)

    internal var measurePass: Int = 0
        private set

    internal var inMeasurePolicy: Boolean = false
        private set

    private var policyDirty: Boolean = true
    private var placementOnlyDirty: Boolean = false
    private var lastPolicyMaxW: Int = -1
    private var lastPolicyMaxH: Int = -1
    private var lastPolicyRtl: Boolean = false
    private var lastPolicyDensity: Float = Float.NaN
    private var currentPlacementBlock: (PlacementScope.() -> Unit)? = null

    private var passMaxW: Int = 0
    private var passMaxH: Int = 0
    private var passResult: MeasureResult? = null

    private var placePass: Int = 0
    private var placedCount: Int = 0
    private var placedNodes = arrayOfNulls<LNode>(8)
    private var placedX = IntArray(8)
    private var placedY = IntArray(8)

    private val measureTrackBlock: () -> Unit = {
        passResult = measurePolicy(measureScope, measurablesView, passMaxW, passMaxH)
    }

    private val placeTrackBlock: () -> Unit = {
        currentPlacementBlock?.invoke(placementScope)
    }

    fun attachReactions() {
        if (measureReaction != null) return
        measureReaction = reaction {
            policyDirty = true
            invalidateLayout()
        }
        placementReaction = reaction {
            placementOnlyDirty = true
            invalidateLayout()
        }
    }

    internal fun placeableFor(child: LNode): Placeable {
        val e = child.ext()
        val existing = e.customPlaceable as? Placeable
        if (existing != null) return existing
        return Placeable(child).also { e.customPlaceable = it }
    }

    private fun canReuseMeasure(
        childMaxW: Int,
        childMaxH: Int,
        rtl: Boolean,
        density: Float,
    ): Boolean {
        if (policyDirty || !placementOnlyDirty || currentPlacementBlock == null) return false
        if (
            childMaxW != lastPolicyMaxW ||
                childMaxH != lastPolicyMaxH ||
                rtl != lastPolicyRtl ||
                density != lastPolicyDensity
        ) {
            return false
        }
        val list = children
        var visibleIdx = 0
        if (list != null) {
            for (i in 0 until list.size) {
                val c = list[i]
                if (c.isExcludedFromArrangement) continue
                if (visibleIdx >= activeMeasurables.size) return false
                val m = activeMeasurables[visibleIdx]
                if (m.node !== c) return false
                val p = c.extOrNull?.customPlaceable as? Placeable
                val wasMeasured =
                    p != null && p.layoutNode === this && p.measuredPass == measurePass
                if ((wasMeasured && c.isLayoutDirty) || m.queriedIntrinsicPass == measurePass)
                    return false
                visibleIdx++
            }
        }
        return visibleIdx == activeMeasurables.size
    }

    override fun measureContent(maxWidth: Int, maxHeight: Int) {
        val childMaxW = if (offsetsChildrenX) INFINITE else maxWidth
        val childMaxH = if (offsetsChildrenY) INFINITE else maxHeight
        val rtl = effectiveRtl()
        val density = env.density

        if (canReuseMeasure(childMaxW, childMaxH, rtl, density)) {
            placementOnlyDirty = false
            return
        }

        measurePass++
        val pass = measurePass
        val list = children

        activeMeasurables.clear()
        var visibleIndex = 0
        if (list != null) {
            for (i in 0 until list.size) {
                val c = list[i]
                if (c.isExcludedFromArrangement) {
                    runWithOwner(null) { latest { c.measure(childMaxW, childMaxH) } }
                    continue
                }
                val m =
                    if (visibleIndex < measurablePool.size) {
                        measurablePool[visibleIndex]
                    } else {
                        Measurable().also { measurablePool.add(it) }
                    }
                m.bind(this, c, visibleIndex, pass)
                activeMeasurables.add(m)
                visibleIndex++
            }
        }
        for (i in visibleIndex until measurablePool.size) {
            measurablePool[i].clear()
        }

        measureScope.isRtl = rtl
        measureScope.density = density
        passMaxW = childMaxW
        passMaxH = childMaxH
        passResult = null
        inMeasurePolicy = true
        try {
            val r = measureReaction
            if (r != null) {
                r.track(measureTrackBlock)
            } else {
                measureTrackBlock()
            }
        } finally {
            inMeasurePolicy = false
        }
        val result = passResult ?: error("Layout measurePolicy did not produce a MeasureResult")
        passResult = null
        currentPlacementBlock = result.placementBlock
        contentWidth = result.width
        contentHeight = result.height
        lastPolicyMaxW = childMaxW
        lastPolicyMaxH = childMaxH
        lastPolicyRtl = rtl
        lastPolicyDensity = density
        policyDirty = false
        placementOnlyDirty = false
    }

    internal fun recordPlacement(placeable: Placeable, x: Int, y: Int) {
        check(placeable.layoutNode === this && placeable.measuredPass == measurePass) {
            "Cannot place Placeable for child index ${placeable.childIndex}: " +
                if (placeable.layoutNode !== this) {
                    "it belongs to a different Layout"
                } else {
                    "it was not measured in the current layout pass (measured in pass ${placeable.measuredPass}, current pass $measurePass)"
                }
        }
        if (placeable.placedInPass == placePass && placeable.placedSlot >= 0) {
            val slot = placeable.placedSlot
            placedX[slot] = x
            placedY[slot] = y
            return
        }
        val slot = placedCount++
        if (slot >= placedNodes.size) {
            val newSize = maxOf(slot + 1, placedNodes.size * 2)
            placedNodes = placedNodes.copyOf(newSize)
            placedX = placedX.copyOf(newSize)
            placedY = placedY.copyOf(newSize)
        }
        placedNodes[slot] = placeable.node
        placedX[slot] = x
        placedY[slot] = y
        placeable.placedInPass = placePass
        placeable.placedSlot = slot
    }

    override fun placeCustomChildren(left: Int, top: Int) {
        val rtl = currentPlaceRtl
        val innerW = maxOf(0, measuredWidth - left - contentInsetRight)
        val innerH = maxOf(0, measuredHeight - top - contentInsetBottom)

        placePass++
        placedCount = 0
        placementScope.width = innerW
        placementScope.height = innerH
        placementScope.isRtl = rtl
        placementScope.density = env.density
        placementScope.active = true
        try {
            val r = placementReaction
            if (r != null) {
                r.track(placeTrackBlock)
            } else {
                placeTrackBlock()
            }
        } catch (t: Throwable) {
            for (i in 0 until placedCount) placedNodes[i] = null
            placedCount = 0
            throw t
        } finally {
            placementScope.active = false
        }

        // Apply recorded placements outside the tracking reaction.
        for (i in 0 until placedCount) {
            // Slots 0 until placedCount were filled by recordPlacement in this pass.
            val c = checkNotNull(placedNodes[i])
            placedNodes[i] = null
            c.setUnplaced(false)
            c.moveTo(left + placedX[i], top + placedY[i])
            c.placeInternal(rtl)
        }
        placedCount = 0

        // Place excluded children (anchors, hidden/dormant) silently and mark unplaced visible
        // children.
        val list = children ?: return
        val pass = placePass
        for (i in 0 until list.size) {
            val c = list[i]
            if (c.isExcludedFromArrangement) {
                c.setUnplaced(false)
                c.moveTo(left, top)
                c.placeInternal(rtl)
            } else {
                val p = c.extOrNull?.customPlaceable as? Placeable
                if (p == null || p.layoutNode !== this || p.placedInPass != pass) {
                    c.setUnplaced(true)
                }
            }
        }
    }
}

/**
 * Custom layout container that lets you measure and place its children directly, following
 * Compose's `Layout` shape adapted to Crow UI's max-only constraints.
 *
 * Modifiers on [Layout] (padding, size, background, clickable, scroll) wrap the content box just
 * like on [Box]; a scrolled axis (`Modifier.verticalScroll` / `Modifier.horizontalScroll`) passes
 * [UnboundedSize] to [measurePolicy] on that axis. Child `Modifier.weight` and `Modifier.align`
 * have no effect inside a [Layout]; tag children with [Modifier.layoutId] instead. Draw order is
 * always child emission (content) order, not placement order.
 *
 * Both [measurePolicy] and the placement block passed to [MeasureScope.layout] run inside read-only
 * tracked scopes: reading a signal subscribes the layout, while writing a normal signal throws
 * [crow.signals.ReactiveWriteInOwnedScopeException]. To publish a measured size for later children
 * in the same pass (such as bar heights in [ScaffoldBase]), write an `externalSignal(..., lane =
 * Lane.Immediate)`.
 *
 * Default intrinsic measurements are the maximum across visible children (like a [Box]); custom
 * intrinsics are not configurable in v1.
 */
@Ui
public fun Layout(
    @Once modifier: Modifier = Modifier,
    @Once
    measurePolicy:
        MeasureScope.(
            measurables: List<Measurable>, maxWidth: Int, maxHeight: Int,
        ) -> MeasureResult,
    content: @Ui () -> Unit,
) {
    val scope = currentUiScope() as UiNodeScope
    val node = CustomLayoutNode(scope.env, measurePolicy)
    container(scope, node, modifier) { _, _ -> }
    node.attachReactions()
    invokeUi(content, scope.enter(node))
}
