package crow.lens

import crow.motion.Animatable
import crow.motion.Spring
import crow.motion.animateFloat
import crow.motion.bindToOwner
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.ContinuousCornerShape
import crow.ui.DraggableState
import crow.ui.FontWeight
import crow.ui.HapticType
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.Orientation
import crow.ui.RovingFocusState
import crow.ui.RovingOrientation
import crow.ui.Row
import crow.ui.SwitchBase
import crow.ui.Text
import crow.ui.ToggleBase
import crow.ui.TypeaheadState
import crow.ui.background
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.draggable
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.hapticFeedback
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
import kotlin.math.abs
import kotlin.math.tanh
import kotlin.time.Duration.Companion.milliseconds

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
 * Lens switch: a 63 × 28 dp track that fills with [tint] ([LensColors.accent] by default) under a
 * white thumb. Held, the thumb lifts off the track as a clear Liquid Glass lens; it can be tapped
 * over or dragged, and ticks as it crosses. Built on core's headless [SwitchBase].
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
    SwitchBase(
        checked,
        onCheckedChange,
        modifier.size(SwitchWidth.dp, SwitchHeight.dp).minimumTouchTarget(),
        LensDisabledFadeStyle,
        enabled,
        interaction,
    ) {
        SwitchLook(checked, onCheckedChange, interaction, tint)
    }
}

private const val SwitchWidth = 63f
private const val SwitchHeight = 28f

/** How far a switch's thumb goes: the track less the thumb and 2 dp around it. */
private const val SwitchTravel = SwitchWidth - LiquidThumb.Width - 4f

/**
 * A [Switch] inside the control that is the switch: its look, and dragging its thumb. The control
 * itself brings [interaction], taps and semantics.
 */
@Ui
internal fun SwitchLook(
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
    @Once interaction: Interaction,
    tint: Int? = null,
) {
    val dir = layoutDirection()
    val density = displayDensity()
    val haptics = hapticFeedback()
    var dragging by signal(false)
    // 0 for off to 1 for on: where the finger has the thumb.
    var finger by signal(0f)
    val travel = SwitchTravel * density
    val at = Animatable(if (untrack { checked }) 1f else 0f).bindToOwner()
    renderEffect({ if (dragging) finger else if (checked) 1f else 0f }) { to, last ->
        when {
            last == null -> at.snapTo(to)
            dragging -> at.animateTo(to, SwitchFollow)
            else -> at.animateTo(to, SwitchGlide)
        }
    }
    // What it would be if the finger let go now: the track shows it before it happens.
    val showsOn by derived { if (dragging) finger > 0.5f else checked }
    val fill = animateFloat(LensMotion.smooth) { if (showsOn) 1f else 0f }
    val thumb =
        LiquidThumb(
            density,
            held = {
                dragging ||
                    interaction.has(Interaction.PRESSED) ||
                    // On its way over after a tap, until it's nearly there.
                    abs((if (checked) 1f else 0f) - at.value) > 0.12f
            },
            at = { at.value * travel },
        )

    fun give(raw: Float): Float =
        when {
            raw < 0f -> -SwitchGive * tanh(-raw / (SwitchGive * 5f))
            raw > 1f -> 1f + SwitchGive * tanh((raw - 1f) / (SwitchGive * 5f))
            else -> raw
        }
    var raw = 0f
    val drag = DraggableState { delta ->
        if (!untrack { dragging }) return@DraggableState
        val was = raw > 0.5f
        raw += (if (dir.value == LayoutDirection.Rtl) -delta else delta) / travel
        finger = give(raw)
        if (raw > 0.5f != was) haptics.perform(HapticType.Selection)
    }
    Box(
        Modifier.size(SwitchWidth.dp, SwitchHeight.dp)
            .minimumTouchTarget()
            .draggable(
                state = drag,
                orientation = Orientation.Horizontal,
                onDragStarted = {
                    if (!interaction.has(Interaction.DISABLED)) {
                        raw = at.peek()
                        finger = raw
                        dragging = true
                    }
                },
                onDragStopped = { velocity ->
                    if (untrack { dragging }) {
                        val speed = if (dir.value == LayoutDirection.Rtl) -velocity else velocity
                        // A flick decides, wherever the thumb is.
                        val on = if (abs(speed) > 300f * density) speed > 0f else raw > 0.5f
                        dragging = false
                        if (on != untrack { checked }) onCheckedChange(on)
                    }
                },
            )
            .background(
                lerpColor(Lens.colors.fill, tint ?: Lens.colors.accent, fill.value),
                LensShape.Capsule,
            ),
        contentAlignment = Alignment.Center,
    ) {
        LiquidThumbLook(
            thumb,
            Modifier.offset {
                val sign = if (dir.value == LayoutDirection.Rtl) -1f else 1f
                Offset((at.value - 0.5f) * travel * sign, 0f)
            },
        )
    }
}

/** How far past its ends a switch's thumb can be pulled, of its travel. */
private const val SwitchGive = 0.14f
private val SwitchFollow = Spring(90.milliseconds)
private val SwitchGlide = Spring(330.milliseconds, bounce = 0.18f)

/**
 * Lens segmented control: [items] in a neutral track with one selected, under a white pill. Touched
 * or dragged, the pill lifts into a clear Liquid Glass lens a little larger than the track, glides
 * under the finger and lands on the segment it's let go over. Its segments hold text, so it follows
 * Lens's shape rule: rounded corners ([SegmentedTrackShape]), never semicircle ends.
 */
@Ui
public fun SegmentedControl(
    @Once items: List<String>,
    selected: Int,
    @Once onSelect: (Int) -> Unit,
    @Once modifier: Modifier = Modifier,
) {
    val density = displayDensity()
    val dir = layoutDirection()
    val haptics = hapticFeedback()
    val n = items.size.coerceAtLeast(1)
    val lens = GlidingLens(n, density, SegmentedLens) { selected.coerceIn(0, n - 1) }
    val rtl = { dir.value == LayoutDirection.Rtl }
    val dragState = DraggableState { delta -> lens.drag(if (rtl()) -delta else delta) }
    // The segment the pill is over: the finger feels each one it passes.
    renderEffect({ if (lens.dragging) lens.nearest else -1 }) { over, last ->
        if (over >= 0 && last != null && last >= 0) haptics.perform(HapticType.Selection)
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
            .onSizeChanged { w, _ -> lens.width = w }
            .draggable(
                state = dragState,
                orientation = Orientation.Horizontal,
                startDragImmediately = false,
                onDragStarted = { at -> lens.startDrag(if (rtl()) lens.width - at.x else at.x) },
                onDragStopped = { velocity ->
                    val target = lens.endDrag(if (rtl()) -velocity else velocity)
                    if (target != untrack { selected }) onSelect(target)
                },
            )
    ) {
        // The resting pill: a crisp card that fades as the lens lifts, in the lens's own shape.
        Box(
            Modifier.padding(vertical = 2.dp)
                .height(SegmentedLens.pillHeight.dp)
                .width { (lens.pillWidth / density).dp }
                .offset {
                    val x = lens.center - lens.pillWidth / 2f
                    Offset(if (rtl()) -x else x, 0f)
                }
                .graphicsLayer {
                    alpha = if (GlidingLens.SeesThrough) (1f - lens.lift).coerceIn(0f, 1f) else 1f
                    scaleX = lens.shownWidth / lens.pillWidth.coerceAtLeast(1f)
                    scaleY = lens.shownHeight / (SegmentedLens.pillHeight * density)
                }
                .shadow(2.dp, SegmentedPillShape)
                .background(Lens.colors.selectionPill, SegmentedPillShape)
        )
        Row(
            Modifier.fillMaxWidth()
                .padding(2.dp)
                .height(32.dp)
                .semanticsRole(crow.ui.Role.TabList)
                .rovingFocus(roving),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for ((i, item) in items.withIndex()) {
                val interaction = Interaction()
                renderEffect({ interaction.has(Interaction.PRESSED) }) { down, _ ->
                    if (down) lens.pressed = i
                    else if (untrack { lens.pressed } == i) lens.pressed = -1
                }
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
                    interaction = interaction,
                    role = crow.ui.Role.Tab,
                ) {
                    val style = Lens.typography.subheadline
                    Text(
                        item,
                        style =
                            style.copy(
                                fontWeight =
                                    if (lens.nearest == i) FontWeight.SemiBold
                                    else FontWeight.Medium
                            ),
                        maxLines = 1,
                    )
                }
            }
        }
        // The clear lens over the labels, a little larger than the track while it's up.
        if (lens.isUp) {
            Box(
                Modifier.height(36.dp)
                    .width { (lens.lensWidth / density).dp }
                    .offset {
                        val x = lens.center - lens.lensWidth / 2f
                        Offset(if (rtl()) -x else x, 0f)
                    }
                    .glass(
                        lens::style,
                        SegmentedTrackShape,
                        morph = {
                            scaleX = lens.shownWidth / lens.lensWidth.coerceAtLeast(1f)
                            scaleY = lens.shownHeight / (36f * density)
                        },
                    )
            )
        }
    }
}

/** The 36 dp track's corners, under half its height. */
internal val SegmentedTrackShape = ContinuousCornerShape(LensRadius.md)

/** The selected pill, inset 2 dp: concentric with the track. */
/** The card under the selected one of a row of choices: [SegmentedControl], [TabList]. */
internal val LensColors.selectionPill: Int
    get() = if (dark) 0xFF636366.toInt() else card

internal val SegmentedPillShape = ContinuousCornerShape(LensRadius.concentric(LensRadius.md, 2.dp))
