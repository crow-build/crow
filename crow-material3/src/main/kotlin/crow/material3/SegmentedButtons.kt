package crow.material3

import crow.color.withAlpha
import crow.motion.Animatable
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.contextOf
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.untrack
import crow.style.Interaction
import crow.style.LocalMotionScheme
import crow.style.Style
import crow.style.style
import crow.ui.Box
import crow.ui.CheckboxBase
import crow.ui.Dp
import crow.ui.DrawPath
import crow.ui.FontWeight
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.RadioButtonBase
import crow.ui.RectangleShape
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.RovingFocusState
import crow.ui.RovingOrientation
import crow.ui.Shape
import crow.ui.Stroke
import crow.ui.StrokeCap
import crow.ui.StrokeJoin
import crow.ui.TextStyle
import crow.ui.TypeaheadState
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.drawWithContent
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.minimumTouchTarget
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.rovingFocus
import crow.ui.rovingItem
import crow.ui.semanticsRole
import crow.ui.size
import crow.ui.weight
import kotlin.math.max

/**
 * Material 3's segmented button tokens, per-position shapes, default styles and checkmark icon.
 * Customize segment appearance by combining (`SegmentedButtonDefaults.Item + style { … }`), never
 * by copying.
 */
public object SegmentedButtonDefaults {
    /** Container height of a Material 3 segmented button (40 dp). */
    public val Height: Dp = 40.dp

    /** Stroke width of the outline and internal dividers (1 dp). */
    public val BorderWidth: Dp = 1.dp

    /** Size of the leading checkmark / icon inside a [SegmentedButton] (18 dp). */
    public val IconSize: Dp = 18.dp

    /**
     * Full pill shape used for the outer corners of a segmented button row (20 dp radius at 40 dp
     * height).
     */
    public val BaseShape: Shape = RoundedCornerShape(20.dp)

    /**
     * Default style for a [SegmentedButton]: transparent with `onSurface` text when unselected,
     * `secondaryContainer` with `onSecondaryContainer` text when selected, `labelLarge` typography
     * (14 sp Medium), `onSurface` state-layer overlays, and 38% alpha when disabled.
     *
     * Borders are drawn by [SegmentedButton] itself so adjacent segments share one 1 dp divider
     * instead of doubling into a 2 dp seam.
     */
    public val Item: Style = style {
        padding(horizontal = 12.dp)
        textStyle(TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.Medium))
        contentColor { MaterialTheme.colorScheme.onSurface }
        selected {
            background { MaterialTheme.colorScheme.secondaryContainer }
            contentColor { MaterialTheme.colorScheme.onSecondaryContainer }
        }
        hovered { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.08f) } }
        focused { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
        pressed { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
        disabled {
            alpha(0.38f)
        }
    }

    /**
     * Returns the Material 3 shape for segment [index] in a row of [count] segments:
     * - Single segment (`count <= 1`): [baseShape] (all corners rounded).
     * - First segment (`index == 0`): start corners rounded, end corners sharp.
     * - Middle segments: [RectangleShape] (all corners sharp).
     * - Last segment (`index == count - 1`): end corners rounded, start corners sharp.
     */
    public fun itemShape(index: Int, count: Int, baseShape: Shape = BaseShape): Shape {
        if (count <= 1) return baseShape
        val r = (baseShape as? Shape.Rounded) ?: return RectangleShape
        return when (index) {
            0 -> Shape.Rounded(r.topStart, 0f, 0f, r.bottomStart)
            count - 1 -> Shape.Rounded(0f, r.topEnd, r.bottomEnd, 0f)
            else -> RectangleShape
        }
    }

    /**
     * Default leading icon slot for [SegmentedButton]: draws Material 3's 18 dp checkmark when
     * [active] is `true` (animating its stroke length in via `LocalMotionScheme.current.effects`
     * when toggled on after mount, in `drawBehind` with zero per-frame allocations), and
     * [inactiveContent] (if provided) when `false`.
     *
     * @param active Whether the segment is currently selected/checked (live).
     * @param activeContent Optional custom icon shown when [active] is `true`; defaults to the
     *   animated checkmark.
     * @param inactiveContent Optional icon shown when [active] is `false`.
     */
    @Ui
    public fun Icon(
        active: Boolean,
        activeContent: (@Ui () -> Unit)? = null,
        inactiveContent: (@Ui () -> Unit)? = null,
    ) {
        var afterMount = false
        renderEffect({ active }) { _, prev ->
            if (prev != null) afterMount = true
        }
        if (active) {
            Box(Modifier.padding(end = 8.dp)) {
                if (activeContent != null) {
                    activeContent()
                } else {
                    SegmentedCheckmark(animateIn = afterMount)
                }
            }
        } else if (inactiveContent != null) {
            Box(Modifier.padding(end = 8.dp)) {
                inactiveContent()
            }
        }
    }

    /**
     * Material 3's 18 dp checkmark icon drawn with `Modifier.drawBehind`, following
     * `LocalContentColor`.
     */
    @Ui
    public fun ActiveIcon() {
        SegmentedCheckmark(animateIn = false)
    }
}

/**
 * Checkmark drawn in `Modifier.drawBehind` via the shared [CheckmarkDrawing] helper so animating
 * its stroke length re-records only this node per frame with zero per-frame allocations.
 */
@Ui
private fun SegmentedCheckmark(@Once animateIn: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val motion = LocalMotionScheme.current
    val contentColor = LocalContentColor.current
    val progress = Animatable(if (animateIn) 0f else 1f, threshold = 0.005f)
    if (animateIn) {
        progress.animateTo(1f, motion.effects)
    }
    onCleanup { progress.snapTo(progress.target) }

    val checkmark = CheckmarkDrawing()

    Box(
        Modifier.size(SegmentedButtonDefaults.IconSize).drawBehind {
            val p = progress.value.coerceIn(0f, 1f)
            val path = checkmark.segment(width, height, p) ?: return@drawBehind
            val color = contentColor?.value ?: scheme.onSecondaryContainer
            drawPath(path, color, style = checkmark.stroke(1.8f.dp.toPx()))
        }
    )
}

/**
 * Builds the 1 dp outline path for a segment of [width] × [height] px with [shape] and [strokePx].
 *
 * When [omitStartEdge] is false (the first segment in a row or a standalone segment), builds a
 * closed outline around all four sides. When true (subsequent segments), omits the left vertical
 * edge and extends the top/bottom edges to `x = 0` so adjacent segments meet cleanly on a single 1
 * dp vertical divider instead of doubling into a 2 dp seam.
 */
private fun buildSegmentBorderPath(
    out: DrawPath,
    width: Float,
    height: Float,
    strokePx: Float,
    density: Float,
    shape: Shape,
    omitStartEdge: Boolean,
    isRtl: Boolean,
) {
    out.reset()
    val half = strokePx * 0.5f
    val l = half
    val t = half
    val r = width - half
    val b = height - half
    if (r <= l || b <= t) return

    val maxRadius = minOf((r - l) * 0.5f, (b - t) * 0.5f)
    val rTL: Float
    val rTR: Float
    val rBR: Float
    val rBL: Float
    when (shape) {
        Shape.Rectangle -> {
            rTL = 0f
            rTR = 0f
            rBR = 0f
            rBL = 0f
        }
        Shape.Circle -> {
            rTL = maxRadius
            rTR = maxRadius
            rBR = maxRadius
            rBL = maxRadius
        }
        is Shape.Rounded -> {
            rTL =
                max(0f, (if (isRtl) shape.topEnd else shape.topStart) * density - half)
                    .coerceAtMost(maxRadius)
            rTR =
                max(0f, (if (isRtl) shape.topStart else shape.topEnd) * density - half)
                    .coerceAtMost(maxRadius)
            rBR =
                max(0f, (if (isRtl) shape.bottomStart else shape.bottomEnd) * density - half)
                    .coerceAtMost(maxRadius)
            rBL =
                max(0f, (if (isRtl) shape.bottomEnd else shape.bottomStart) * density - half)
                    .coerceAtMost(maxRadius)
        }
    }

    if (!omitStartEdge) {
        out.addRoundRect(l, t, r, b, rTL, rTR, rBR, rBL)
    } else if (!isRtl) {
        out.moveTo(0f, t)
        if (rTR > 0f) {
            out.lineTo(r - rTR, t)
            out.arcTo(r - 2f * rTR, t, r, t + 2f * rTR, -90f, 90f, false)
        } else {
            out.lineTo(r, t)
        }
        if (rBR > 0f) {
            out.lineTo(r, b - rBR)
            out.arcTo(r - 2f * rBR, b - 2f * rBR, r, b, 0f, 90f, false)
        } else {
            out.lineTo(r, b)
        }
        out.lineTo(0f, b)
    } else {
        // In RTL, the start edge is on the right: omit the right vertical edge and extend
        // top/bottom
        // to x = width so adjacent segments share one 1 dp divider cleanly.
        out.moveTo(width, b)
        if (rBL > 0f) {
            out.lineTo(l + rBL, b)
            out.arcTo(l, b - 2f * rBL, l + 2f * rBL, b, 90f, 90f, false)
        } else {
            out.lineTo(l, b)
        }
        if (rTL > 0f) {
            out.lineTo(l, t + rTL)
            out.arcTo(l, t, l + 2f * rTL, t + 2f * rTL, 180f, 90f, false)
        } else {
            out.lineTo(l, t)
        }
        out.lineTo(width, t)
    }
}

private class SegmentedRowState(
    val roving: RovingFocusState<Int>,
) {
    private var next = 0

    fun nextIndex(): Int = next++
}

private val LocalSegmentedRowState = contextOf<SegmentedRowState?>(null)

/**
 * A Material 3 single-choice segmented button row (Compose's `SingleChoiceSegmentedButtonRow`):
 * arranges mutually exclusive [SegmentedButton]s of equal width (`Modifier.weight(1f)`) in a
 * full-width 40 dp row, announces the container as [LNode.ROLE_RADIO_GROUP], and coordinates
 * adjacent borders into crisp 1 dp dividers.
 *
 * @param modifier Modifier applied to the row container (`@Once`).
 * @param content Child [SegmentedButton]s (single-choice overload).
 */
@Ui
public fun SingleChoiceSegmentedButtonRow(
    @Once modifier: Modifier = Modifier,
    content: @Ui () -> Unit,
) {
    val roving =
        RovingFocusState<Int>(
            orientation = RovingOrientation.Horizontal,
            loop = true,
            remember = false,
            selectionFollowsFocus = true,
            typeahead = TypeaheadState(),
        )
    val state = SegmentedRowState(roving)
    Row(modifier.fillMaxWidth().semanticsRole(LNode.ROLE_RADIO_GROUP).rovingFocus(roving)) {
        LocalSegmentedRowState(state) {
            content()
        }
    }
}

/**
 * A Material 3 multi-choice segmented button row (Compose's `MultiChoiceSegmentedButtonRow`):
 * arranges independently toggleable [SegmentedButton]s of equal width (`Modifier.weight(1f)`) in a
 * full-width 40 dp row and coordinates adjacent borders into crisp 1 dp dividers.
 *
 * @param modifier Modifier applied to the row container (`@Once`).
 * @param content Child [SegmentedButton]s (multi-choice overload).
 */
@Ui
public fun MultiChoiceSegmentedButtonRow(
    @Once modifier: Modifier = Modifier,
    content: @Ui () -> Unit,
) {
    val roving =
        RovingFocusState<Int>(
            orientation = RovingOrientation.Horizontal,
            loop = true,
            remember = true,
            selectionFollowsFocus = false,
            typeahead = TypeaheadState(),
        )
    val state = SegmentedRowState(roving)
    Row(modifier.fillMaxWidth().rovingFocus(roving)) {
        LocalSegmentedRowState(state) {
            content()
        }
    }
}

/**
 * A single-choice Material 3 segmented button (for [SingleChoiceSegmentedButtonRow]), built over
 * headless [RadioButtonBase] (`LNode.ROLE_RADIO`). Pass [shape] from
 * [SegmentedButtonDefaults.itemShape] for Material 3's per-position pill corners.
 *
 * Draws the 1 dp `MaterialTheme.colorScheme.outline` border in `drawWithContent`, omitting the
 * leading edge on segments after the first inside a row so adjacent segments share one divider.
 *
 * @param selected Whether this segment is selected (live).
 * @param onClick Invoked when the segment is clicked (`@Once`).
 * @param shape Segment corner shape, typically from [SegmentedButtonDefaults.itemShape] (`@Once`).
 * @param modifier Modifier applied to the segment (`@Once`).
 * @param enabled Whether the segment accepts input (live).
 * @param style Crow style; defaults to [SegmentedButtonDefaults.Item] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 * @param icon Leading icon slot; defaults to [SegmentedButtonDefaults.Icon] driven by [selected].
 * @param label Primary text label slot.
 */
@Ui
public fun SegmentedButton(
    selected: Boolean,
    @Once onClick: () -> Unit,
    @Once shape: Shape,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = SegmentedButtonDefaults.Item,
    @Once interaction: Interaction = Interaction(),
    icon: @Ui () -> Unit = { SegmentedButtonDefaults.Icon(selected) },
    label: @Ui () -> Unit,
) {
    val rowState = LocalSegmentedRowState.current
    val indexInRow = rowState?.nextIndex() ?: 0
    val omitStartEdge = rowState != null && indexInRow > 0
    val resolvedStyle = style + style { shape(shape) }
    val baseSegmentModifier = segmentModifier(modifier, rowState != null, shape, omitStartEdge)
    val resolvedModifier =
        if (rowState != null) {
            baseSegmentModifier.rovingItem(
                state = rowState.roving,
                key = indexInRow,
                preferred = { untrack { selected } },
                onActivate = { if (!untrack { selected }) onClick() },
            )
        } else {
            baseSegmentModifier
        }

    RadioButtonBase(
        selected = selected,
        onClick = onClick,
        modifier = resolvedModifier,
        style = resolvedStyle,
        enabled = enabled,
        interaction = interaction,
    ) {
        Row {
            icon()
            label()
        }
    }
}

/**
 * A multi-choice Material 3 segmented button (for [MultiChoiceSegmentedButtonRow]), built over
 * headless [CheckboxBase] (`LNode.ROLE_CHECKBOX`). Pass [shape] from
 * [SegmentedButtonDefaults.itemShape] for Material 3's per-position pill corners.
 *
 * Draws the 1 dp `MaterialTheme.colorScheme.outline` border in `drawWithContent`, omitting the
 * leading edge on segments after the first inside a row so adjacent segments share one divider.
 *
 * @param checked Whether this segment is checked (live).
 * @param onCheckedChange Invoked with the toggled boolean value on click (`@Once`).
 * @param shape Segment corner shape, typically from [SegmentedButtonDefaults.itemShape] (`@Once`).
 * @param modifier Modifier applied to the segment (`@Once`).
 * @param enabled Whether the segment accepts input (live).
 * @param style Crow style; defaults to [SegmentedButtonDefaults.Item] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 * @param icon Leading icon slot; defaults to [SegmentedButtonDefaults.Icon] driven by [checked].
 * @param label Primary text label slot.
 */
@Ui
public fun SegmentedButton(
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
    @Once shape: Shape,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = SegmentedButtonDefaults.Item,
    @Once interaction: Interaction = Interaction(),
    icon: @Ui () -> Unit = { SegmentedButtonDefaults.Icon(checked) },
    label: @Ui () -> Unit,
) {
    val rowState = LocalSegmentedRowState.current
    val indexInRow = rowState?.nextIndex() ?: 0
    val omitStartEdge = rowState != null && indexInRow > 0
    val resolvedStyle = style + style { shape(shape) }
    val baseSegmentModifier = segmentModifier(modifier, rowState != null, shape, omitStartEdge)
    val resolvedModifier =
        if (rowState != null) {
            baseSegmentModifier.rovingItem(state = rowState.roving, key = indexInRow)
        } else {
            baseSegmentModifier
        }

    CheckboxBase(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = resolvedModifier,
        style = resolvedStyle,
        enabled = enabled,
        interaction = interaction,
    ) {
        Row {
            icon()
            label()
        }
    }
}

private fun segmentModifier(
    modifier: Modifier,
    inRow: Boolean,
    shape: Shape,
    omitStartEdge: Boolean,
): Modifier {
    val scheme = MaterialTheme.colorScheme
    val borderPath = DrawPath()
    var lastW = -1f
    var lastH = -1f
    var lastRtl = false
    var cachedStrokeWidth = -1f
    var cachedStroke = Stroke(1f, cap = StrokeCap.Butt, join = StrokeJoin.Miter)
    val weighted = if (inRow) modifier.weight(1f) else modifier
    return weighted.height(SegmentedButtonDefaults.Height).minimumTouchTarget().drawWithContent {
        drawContent()
        val sw = SegmentedButtonDefaults.BorderWidth.toPx()
        if (sw != cachedStrokeWidth) {
            cachedStrokeWidth = sw
            cachedStroke = Stroke(sw, cap = StrokeCap.Butt, join = StrokeJoin.Miter)
        }
        if (width != lastW || height != lastH || isRtl != lastRtl) {
            lastW = width
            lastH = height
            lastRtl = isRtl
            buildSegmentBorderPath(
                borderPath,
                width,
                height,
                sw,
                density,
                shape,
                omitStartEdge,
                isRtl,
            )
        }
        drawPath(borderPath, scheme.outline, style = cachedStroke)
    }
}
