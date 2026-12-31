package crow.lens

import crow.motion.animateFloat
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.derived
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import crow.style.style
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.DraggableState
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.Orientation
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.RovingFocusState
import crow.ui.RovingOrientation
import crow.ui.SwitchBase
import crow.ui.Text
import crow.ui.ToggleBase
import crow.ui.TypeaheadState
import crow.ui.background
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.draggable
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.layoutDirection
import crow.ui.minimumTouchTarget
import crow.ui.offset
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.rovingFocus
import crow.ui.rovingItem
import crow.ui.semanticsRole
import crow.ui.shadow
import crow.ui.size
import crow.ui.weight
import crow.ui.width
import kotlin.math.roundToInt
import kotlin.math.tanh

/** Blends [from] into [to] by [t] (0..1), channel by channel. */
internal fun lerpColor(from: Int, to: Int, t: Float): Int {
    val f = t.coerceIn(0f, 1f)
    fun ch(shift: Int): Int {
        val a = (from shr shift) and 0xFF
        val b = (to shr shift) and 0xFF
        return (a + ((b - a) * f)).toInt().coerceIn(0, 255)
    }
    return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
}

/**
 * Tactile Lens switch: a 51 × 31 dp capsule that fills with [tint] ([LensColors.accent] by default)
 * as the thumb slides across on a snappy spring. While held, the thumb stretches into a clear
 * refractive Liquid Glass lens over the track. Built on core's headless [SwitchBase].
 *
 * A switch beside a label in a list is a [SwitchRow].
 */
@Ui
public fun Switch(
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Int? = null,
    @Once interaction: Interaction = Interaction(),
) {
    val on = animateFloat(LensMotion.snappy) { if (checked) 1f else 0f }
    val track = style {
        shape(LensShape.Capsule)
        background { lerpColor(Lens.colors.fill, tint ?: Lens.colors.accent, on.value) }
        disabled { alpha(0.4f) }
    }
    SwitchBase(
        checked,
        onCheckedChange,
        modifier.size(51.dp, 31.dp).minimumTouchTarget(),
        track,
        enabled,
        interaction,
    ) {
        SwitchThumb(on, interaction)
    }
}

/** The look of a [Switch] without its behavior, for a control that is a switch as a whole. */
@Ui
internal fun SwitchLook(checked: Boolean, @Once interaction: Interaction) {
    val on = animateFloat(LensMotion.snappy) { if (checked) 1f else 0f }
    Box(
        Modifier.size(51.dp, 31.dp)
            .background(lerpColor(Lens.colors.fill, Lens.colors.accent, on.value), LensShape.Capsule),
        contentAlignment = Alignment.Center,
    ) {
        SwitchThumb(on, interaction)
    }
}

/** The thumb of a switch whose track is centered on it; [on] runs from 0 to 1 as it slides. */
@Ui
private fun SwitchThumb(@Once on: Read<Float>, @Once interaction: Interaction) {
    val dir = layoutDirection()
    val density = displayDensity()
    val held by
        animateFloat(LensMotion.snappy) { if (interaction.has(Interaction.PRESSED)) 1f else 0f }
    // Persistent thumb container: 27 dp at rest, stretching smoothly 8 dp wider while held so
    // press/release never unmounts the thumb node or causes a 4 dp position jump.
    val pillShape = LensShape.Capsule
    Box(
        Modifier.height(27.dp)
            .width { (27f + 8f * held).dp }
            .offset {
                val sign = if (dir.value == LayoutDirection.Rtl) -1f else 1f
                val x = -10f + on.value * 20f + (0.5f - on.value) * 8f * held
                Offset(x * density * sign, 0f)
            }
    ) {
        Box(
            Modifier.fillMaxSize()
                .graphicsLayer { alpha = (1f - held).coerceIn(0f, 1f) }
                .shadow(2.dp, pillShape)
                .background(0xFFFFFFFF.toInt(), pillShape)
        )
        if (held > 0.01f) {
            Box(Modifier.fillMaxSize().glass(LensGlass.Lens, pillShape))
        }
    }
}

/**
 * Tactile segmented toggle group: [items] arranged in a neutral track with a crisp elevated
 * indicator that slides on tap and lifts into a clear refractive Liquid Glass lens when dragged
 * horizontally across segments. Its segments hold text, so it follows Lens's shape rule: rounded
 * corners ([SegmentedTrackShape]), never semicircle ends.
 */
@Ui
public fun SegmentedControl(
    @Once items: List<String>,
    selected: Int,
    @Once onSelect: (Int) -> Unit,
    @Once modifier: Modifier = Modifier,
) {
    var width by signal(0)
    var dragging by signal(false)
    var dragIndex by signal(0f)
    var rawIndex = 0f
    val density = displayDensity()
    val dir = layoutDirection()
    val n = items.size.coerceAtLeast(1)
    val maxIdx = (n - 1).toFloat()
    val at by
        animateFloat(LensMotion.snappy) {
            if (dragging) dragIndex.coerceIn(0f, maxIdx) else selected.toFloat()
        }
    // The pill lifts into the lens while it's dragged, and lands as it's let go.
    val lift by
        animateFloat(GlidingLens.LiftSpring, threshold = 0.002f) {
            if (dragging && GlidingLens.SeesThrough) 1f else 0f
        }
    val lensUp by derived { lift > 0.004f }
    fun rubberBand(v: Float): Float =
        when {
            v < 0f -> -0.18f * tanh(-v * 2.5f)
            v > maxIdx -> maxIdx + 0.18f * tanh((v - maxIdx) * 2.5f)
            else -> v
        }
    val dragState = DraggableState { deltaPx ->
        val segW = ((width - 4f * density) / n).coerceAtLeast(1f)
        val sign = if (dir.value == LayoutDirection.Rtl) -1f else 1f
        rawIndex += (deltaPx * sign) / segW
        dragIndex = rubberBand(rawIndex)
    }
    val roving =
        RovingFocusState<Int>(
            orientation = RovingOrientation.Horizontal,
            loop = true,
            remember = false,
            selectionFollowsFocus = true,
            preferredKey = { untrack { selected } },
            typeahead = TypeaheadState(),
        )
    Box(
        modifier
            .height(36.dp)
            .background(Lens.colors.tertiaryFill, SegmentedTrackShape)
            .onSizeChanged { w, _ -> width = w }
            .draggable(
                state = dragState,
                orientation = Orientation.Horizontal,
                startDragImmediately = false,
                onDragStarted = { started ->
                    val segW = ((width - 4f * density) / n).coerceAtLeast(1f)
                    val localX =
                        if (dir.value == LayoutDirection.Rtl) {
                            (width - 2f * density) - started.x
                        } else {
                            started.x - 2f * density
                        }
                    rawIndex = (localX / segW - 0.5f).coerceIn(0f, maxIdx)
                    dragIndex = rawIndex
                    dragging = true
                },
                onDragStopped = {
                    val target = rawIndex.roundToInt().coerceIn(0, n - 1)
                    dragging = false
                    if (target != untrack { selected }) onSelect(target)
                },
            )
            .padding(2.dp)
    ) {
        // Resting pill: a crisp elevated card, no glass on a tap; fades as the drag lens lifts.
        Box(
            Modifier.height(32.dp)
                .width { ((width / density - 4f) / n).coerceAtLeast(0f).dp }
                .offset {
                    val sign = if (dir.value == LayoutDirection.Rtl) -1f else 1f
                    Offset(at * (width - 4f * density) / n * sign, 0f)
                }
                .graphicsLayer { alpha = 1f - lift.coerceIn(0f, 1f) }
                .shadow(2.dp, SegmentedPillShape)
                .background(
                    if (Lens.colors.dark) 0xFF636366.toInt() else Lens.colors.card,
                    SegmentedPillShape,
                )
        )
        Row(
            Modifier.fillMaxWidth()
                .height(32.dp)
                .semanticsRole(crow.ui.Role.TabList)
                .rovingFocus(roving),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for ((i, item) in items.withIndex()) {
                ToggleBase(
                    checked = selected == i,
                    onCheckedChange = { onSelect(i) },
                    modifier =
                        Modifier.weight(1f)
                            .height(32.dp)
                            .minimumTouchTarget()
                            .rovingItem(
                                state = roving,
                                key = i,
                                label = { item },
                                onActivate = { if (untrack { selected } != i) onSelect(i) },
                            ),
                    role = crow.ui.Role.Tab,
                ) {
                    Text(
                        item,
                        style =
                            Lens.typography.subheadline.copy(
                                fontWeight = crow.ui.FontWeight.SemiBold
                            ),
                    )
                }
            }
        }
        // The clear lens over the labels, a little larger than the track while it's up.
        if (lensUp) {
            Box(
                Modifier.height(32.dp)
                    .width { ((width / density - 4f) / n).coerceAtLeast(0f).dp }
                    .offset {
                        val sign = if (dir.value == LayoutDirection.Rtl) -1f else 1f
                        Offset(at * (width - 4f * density) / n * sign, 0f)
                    }
                    .glass(
                        { clearLens(lift, lip = 7f) },
                        SegmentedTrackShape,
                        morph = {
                            val segment = ((width - 4f * density) / n).coerceAtLeast(1f)
                            scaleX = 1f + 10f * density * lift / segment
                            scaleY = 1f + 0.36f * lift
                        },
                    )
            )
        }
    }
}

/** The 36 dp track's corners, under half its height. */
internal val SegmentedTrackShape = RoundedCornerShape(LensRadius.md)

/** The selected pill, inset 2 dp: concentric with the track. */
internal val SegmentedPillShape = RoundedCornerShape(LensRadius.concentric(LensRadius.md, 2.dp))
