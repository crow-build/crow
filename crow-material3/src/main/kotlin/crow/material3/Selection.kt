package crow.material3

import crow.color.withAlpha
import crow.motion.animateFloat
import crow.runtime.Once
import crow.runtime.Ui
import crow.style.Interaction
import crow.style.LocalMotionScheme
import crow.style.Style
import crow.style.contentColor
import crow.style.style
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.CheckboxBase
import crow.ui.Dp
import crow.ui.LocalIndication
import crow.ui.Modifier
import crow.ui.RadioButtonBase
import crow.ui.RoundedCornerShape
import crow.ui.Shape
import crow.ui.Unspecified
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.minimumTouchTarget
import crow.ui.size

/**
 * Material 3's checkbox dimensions and styles, built as crow-style values over headless
 * [CheckboxBase] (RFC §13.3). Customize by combining (`CheckboxDefaults.Box + style { … }`), never
 * by copying.
 *
 * A checkbox sits in a 40 × 40 dp circular state-layer target ([CheckboxDefaults.StateLayer]) with
 * an 18 × 18 dp rounded box ([CheckboxDefaults.Box], 2 dp corner radius, 2 dp outline). When
 * checked, the box fills with `primary` and the checkmark stroke (`onPrimary`) animates its path
 * length in `drawBehind`; when disabled, the box dims to 38% opacity (`alpha(0.38f)`, matching
 * [SwitchDefaults.Track] and [ChipDefaults.Filter]).
 */
public object CheckboxDefaults {
    /** Touch target and circular state-layer diameter (Material 3 spec: 40 dp). */
    public val TargetSize: Dp = 40.dp

    /** Visual checkbox box size (Material 3 spec: 18 dp). */
    public val BoxSize: Dp = 18.dp

    /** Corner radius of the 18 dp checkbox box (Material 3 spec: 2 dp). */
    public val CornerRadius: Dp = 2.dp

    /** Border and checkmark stroke width (Material 3 spec: 2 dp). */
    public val StrokeWidth: Dp = 2.dp

    /**
     * The 40 dp circular touch target and state-layer overlay around the checkbox box (`onSurface`
     * at 8% hovered, 10% focused and pressed; cleared when disabled).
     */
    public val StateLayer: Style = style {
        shape(Shape.Circle)
        hovered { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.08f) } }
        focused { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
        pressed { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
    }

    /**
     * The 18 dp checkbox container: 2 dp `onSurfaceVariant` border when unchecked, filled and
     * bordered with `primary` (and `onPrimary` content color for the checkmark) when checked, and
     * dimmed to 38% opacity in the layer phase when disabled.
     */
    public val Box: Style = style {
        shape(RoundedCornerShape(CornerRadius))
        background(0)
        border(StrokeWidth) { MaterialTheme.colorScheme.onSurfaceVariant }
        contentColor { MaterialTheme.colorScheme.onPrimary }
        selected {
            background { MaterialTheme.colorScheme.primary }
            border(StrokeWidth) { MaterialTheme.colorScheme.primary }
        }
        disabled { alpha(0.38f) }
    }
}

/**
 * Material 3's radio button dimensions and styles, built as crow-style values over headless
 * [RadioButtonBase] (RFC §13.3). Customize by combining (`RadioButtonDefaults.Ring + style { … }`),
 * never by copying.
 *
 * A radio button sits in a 40 × 40 dp circular state-layer target
 * ([RadioButtonDefaults.StateLayer]) with a 20 × 20 dp outer ring ([RadioButtonDefaults.Ring], 2 dp
 * stroke) and a 10 × 10 dp inner selection dot ([RadioButtonDefaults.Dot]) that scales and fades in
 * through its style when selected. Both selected and unselected disabled states use `onSurface` at
 * 38% opacity per the Material 3 spec.
 */
public object RadioButtonDefaults {
    /** Touch target and circular state-layer diameter (Material 3 spec: 40 dp). */
    public val TargetSize: Dp = 40.dp

    /** Outer ring diameter (Material 3 spec: 20 dp). */
    public val RingSize: Dp = 20.dp

    /** Inner selection dot diameter (Material 3 spec: 10 dp). */
    public val DotSize: Dp = 10.dp

    /** Outer ring stroke width (Material 3 spec: 2 dp). */
    public val StrokeWidth: Dp = 2.dp

    /**
     * The 40 dp circular touch target and state-layer overlay around the radio ring (`onSurface` at
     * 8% hovered, 10% focused and pressed; cleared when disabled).
     */
    public val StateLayer: Style = style {
        shape(Shape.Circle)
        hovered { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.08f) } }
        focused { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
        pressed { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
    }

    /**
     * The 20 dp outer ring: 2 dp `onSurfaceVariant` stroke when unselected, `primary` when
     * selected, and `onSurface` at 38% when disabled.
     */
    public val Ring: Style = style {
        shape(Shape.Circle)
        border(StrokeWidth) { MaterialTheme.colorScheme.onSurfaceVariant }
        selected { border(StrokeWidth) { MaterialTheme.colorScheme.primary } }
        disabled { border(StrokeWidth) { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) } }
    }

    /**
     * The 10 dp inner dot: hidden at `scale(0f)` and `alpha(0f)` when unselected, springing to
     * `scale(1f)` and `alpha(1f)` when selected, colored `primary` when enabled and `onSurface` at
     * 38% when disabled.
     */
    public val Dot: Style = style {
        shape(Shape.Circle)
        background { MaterialTheme.colorScheme.primary }
        scale(0f)
        alpha(0f)
        selected {
            scale(1f)
            alpha(1f)
        }
        disabled { background { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) } }
    }
}

/**
 * A Material 3 checkbox (Compose's `Checkbox`), built over headless [CheckboxBase] with
 * [crow.ui.node.LNode.ROLE_CHECKBOX] semantics and an unbounded 20 dp-radius Material ripple.
 *
 * The outer 40 × 40 dp target carries the circular hover/focus/press state layer
 * ([stateLayerStyle]); the inner 18 × 18 dp box carries the container fill and outline ([style])
 * and draws the checkmark in `drawBehind`. Checking or unchecking animates a single progress value
 * using [LocalMotionScheme]'s effects spring, read only inside the draw block so only the 18 dp box
 * node re-records per frame (no re-layout, no remount) while [CheckmarkDrawing] extracts the
 * partial checkmark into a reused [crow.ui.DrawPath].
 *
 * @param checked Whether the checkbox is checked (live).
 * @param onCheckedChange Invoked with the toggled boolean value on click (`@Once`).
 * @param modifier Modifier applied to the 40 × 40 dp touch target (`@Once`).
 * @param enabled Whether the checkbox accepts input (live).
 * @param style Style for the 18 dp checkbox box; defaults to [CheckboxDefaults.Box] (`@Once`).
 * @param stateLayerStyle Style for the 40 dp circular target; defaults to
 *   [CheckboxDefaults.StateLayer] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 */
@Ui
public fun Checkbox(
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = CheckboxDefaults.Box,
    @Once stateLayerStyle: Style = CheckboxDefaults.StateLayer,
    @Once interaction: Interaction = Interaction(),
) {
    val scheme = MaterialTheme.colorScheme
    val motion = LocalMotionScheme.current
    val checkProgress = animateFloat(spring = motion.effects) { if (checked) 1f else 0f }
    val checkColor = style.contentColor(interaction)
    val checkmark = CheckmarkDrawing()

    LocalIndication(UnboundedSelectionRipple) {
        CheckboxBase(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = modifier.size(CheckboxDefaults.TargetSize).minimumTouchTarget(),
            style = stateLayerStyle,
            enabled = enabled,
            interaction = interaction,
        ) {
            Box(
                Modifier.size(CheckboxDefaults.BoxSize).style(style, interaction).drawBehind {
                    val p = checkProgress.value
                    if (p > 0f) {
                        val path = checkmark.segment(width, height, p)
                        if (path != null) {
                            val color =
                                checkColor.value.let {
                                    if (it == Unspecified) scheme.onPrimary else it
                                }
                            drawPath(
                                path,
                                color,
                                checkmark.stroke(CheckboxDefaults.StrokeWidth.toPx()),
                            )
                        }
                    }
                }
            )
        }
    }
}

/**
 * A Material 3 radio button (Compose's `RadioButton`), built over headless [RadioButtonBase] with
 * [crow.ui.node.LNode.ROLE_RADIO] semantics and an unbounded 20 dp-radius Material ripple. Place
 * mutually exclusive options inside [crow.ui.RadioGroup] so accessibility services announce them as
 * one radio group.
 *
 * The outer 40 × 40 dp target carries the circular hover/focus/press state layer
 * ([stateLayerStyle]), the 20 × 20 dp outer circle carries the 2 dp ring ([ringStyle]), and the 10
 * × 10 dp inner circle ([dotStyle]) scales in on the theme's spatial spring in the layer phase when
 * [selected] is `true`.
 *
 * @param selected Whether this radio button is selected (live).
 * @param onClick Invoked when the radio button is clicked (`@Once`).
 * @param modifier Modifier applied to the 40 × 40 dp touch target (`@Once`).
 * @param enabled Whether the radio button accepts input (live).
 * @param ringStyle Style for the 20 dp outer ring; defaults to [RadioButtonDefaults.Ring]
 *   (`@Once`).
 * @param dotStyle Style for the 10 dp inner dot; defaults to [RadioButtonDefaults.Dot] (`@Once`).
 * @param stateLayerStyle Style for the 40 dp circular target; defaults to
 *   [RadioButtonDefaults.StateLayer] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 */
@Ui
public fun RadioButton(
    selected: Boolean,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once ringStyle: Style = RadioButtonDefaults.Ring,
    @Once dotStyle: Style = RadioButtonDefaults.Dot,
    @Once stateLayerStyle: Style = RadioButtonDefaults.StateLayer,
    @Once interaction: Interaction = Interaction(),
) {
    LocalIndication(UnboundedSelectionRipple) {
        RadioButtonBase(
            selected = selected,
            onClick = onClick,
            modifier = modifier.size(RadioButtonDefaults.TargetSize).minimumTouchTarget(),
            style = stateLayerStyle,
            enabled = enabled,
            interaction = interaction,
        ) {
            Box(
                Modifier.size(RadioButtonDefaults.RingSize).style(ringStyle, interaction),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(RadioButtonDefaults.DotSize).style(dotStyle, interaction))
            }
        }
    }
}
