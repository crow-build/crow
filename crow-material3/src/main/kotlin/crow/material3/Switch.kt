package crow.material3

import crow.motion.animateFloat
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.style.Interaction
import crow.style.LocalMotionScheme
import crow.style.Style
import crow.style.style
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.SwitchBase
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.layoutDirection
import crow.ui.minimumTouchTarget
import crow.ui.offset
import crow.ui.size

/**
 * Material 3's switch styles: a 52 × 32 dp track and a thumb that is small and outline-colored when
 * off and grows and slides when on (larger still while pressed). The thumb is a child styled by the
 * switch's own [Interaction], so it follows checked and pressed states in the layer phase without
 * custom animation code.
 */
public object SwitchDefaults {
    /**
     * Style for the 52 × 32 dp pill track: `surfaceContainerHighest` (M3 1.2+) with a 2 dp
     * `outline` border when off, filled `primary` when selected, and dimmed to 38% alpha when
     * disabled.
     */
    public val Track: Style = style {
        shape(crow.ui.RoundedCornerShape(16.dp))
        background { MaterialTheme.colorScheme.surfaceContainerHighest }
        border(2.dp) { MaterialTheme.colorScheme.outline }
        selected {
            background { MaterialTheme.colorScheme.primary }
            border(2.dp) { MaterialTheme.colorScheme.primary }
        }
        disabled { alpha(0.38f) }
    }

    /**
     * A 24 dp thumb scaled to the spec's 16 dp (off), 24 dp (on) and 28 dp (pressed). It has no
     * offset: [Switch] slides it toward the end (left in RTL), since style offsets are physical.
     */
    public val Thumb: Style = style {
        shape(crow.ui.Shape.Circle)
        background { MaterialTheme.colorScheme.outline }
        scale(16f / 24f)
        selected {
            background { MaterialTheme.colorScheme.onPrimary }
            scale(1f)
        }
        pressed { scale(28f / 24f) }
    }
}

/**
 * A Material 3 switch (Compose's `Switch`), built over headless [SwitchBase] with switch
 * accessibility semantics, keyboard toggle support, and layer-phase spring transitions for thumb
 * offset and scale using [SwitchDefaults.Track] and [SwitchDefaults.Thumb].
 *
 * @param checked Whether the switch is currently on (live).
 * @param onCheckedChange Invoked with the toggled boolean state on click or toggle (`@Once`).
 * @param modifier Modifier applied to the 52 × 32 dp switch (`@Once`).
 * @param enabled Whether the switch accepts input (live).
 * @param interaction Interaction state holder shared between track and thumb (`@Once`).
 */
@Ui
public fun Switch(
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
) {
    val dir = layoutDirection()
    val density = displayDensity()
    val motion = LocalMotionScheme.current
    val travel = animateFloat(spring = motion.spatial) { if (checked) 1f else -1f }
    SwitchBase(
        checked,
        onCheckedChange,
        modifier.size(52.dp, 32.dp).minimumTouchTarget(),
        SwitchDefaults.Track,
        enabled,
        interaction,
    ) {
        Box(
            Modifier.size(24.dp).offset {
                val sign = if (dir.value == LayoutDirection.Rtl) -1f else 1f
                Offset(travel.value * 10f * density * sign, 0f)
            }
        ) {
            Box(Modifier.size(24.dp).style(SwitchDefaults.Thumb, interaction))
        }
    }
}
