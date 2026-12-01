package crow.material3

import crow.color.withAlpha
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.derived
import crow.style.Interaction
import crow.style.Style
import crow.style.style
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.FontWeight
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.TextStyle
import crow.ui.ToggleBase
import crow.ui.dp
import crow.ui.height
import crow.ui.minimumTouchTarget
import crow.ui.node.LNode
import crow.ui.padding

/**
 * Material 3's chip styles (the spec's tokens), as crow-style values over `ButtonBase` and
 * `ToggleBase`. Customize by combining (`ChipDefaults.Filter + style { … }`), never by copying.
 *
 * Chips are 32 dp tall with 8 dp rounded corners (Small shape) and `labelLarge` typography (14 sp
 * Medium). Horizontal padding is 16 dp on sides without an icon and 8 dp on sides with one (the
 * style sets the base 8 dp; the chip adds 8 dp on any side whose icon slot is absent).
 */
public object ChipDefaults {
    private val Base: Style = style {
        shape(RoundedCornerShape(8.dp))
        padding(horizontal = 8.dp)
        textStyle(TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.Medium))
        hovered { overlay { MaterialTheme.colorScheme.onSurfaceVariant.withAlpha(0.08f) } }
        focused { overlay { MaterialTheme.colorScheme.onSurfaceVariant.withAlpha(0.10f) } }
        pressed { overlay { MaterialTheme.colorScheme.onSurfaceVariant.withAlpha(0.10f) } }
    }

    /**
     * Assist chip: smart or automated action, outlined with `outline` and `onSurface` label.
     * Disabled uses `onSurface` at 12% (border) and 38% (content).
     */
    public val Assist: Style =
        Base +
            style {
                border(1.dp) { MaterialTheme.colorScheme.outline }
                contentColor { MaterialTheme.colorScheme.onSurface }
                hovered { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.08f) } }
                focused { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
                pressed { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
                disabled {
                    border(1.dp) { MaterialTheme.colorScheme.onSurface.withAlpha(0.12f) }
                    contentColor { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) }
                }
            }

    /**
     * Filter chip: selectable toggle, outlined with `outline` when unselected and filled with
     * `secondaryContainer` (no border) when selected. Uses `alpha(0.38f)` when disabled so both
     * selected and unselected disabled chips dim consistently.
     */
    public val Filter: Style =
        Base +
            style {
                border(1.dp) { MaterialTheme.colorScheme.outline }
                contentColor { MaterialTheme.colorScheme.onSurfaceVariant }
                selected {
                    background { MaterialTheme.colorScheme.secondaryContainer }
                    border(1.dp, 0)
                    contentColor { MaterialTheme.colorScheme.onSecondaryContainer }
                }
                disabled { alpha(0.38f) }
            }

    /**
     * Input chip: discrete user input, selectable and optionally removable via a trailing icon.
     * Outlined when unselected, filled with `secondaryContainer` when selected.
     */
    public val Input: Style =
        Base +
            style {
                border(1.dp) { MaterialTheme.colorScheme.outline }
                contentColor { MaterialTheme.colorScheme.onSurfaceVariant }
                selected {
                    background { MaterialTheme.colorScheme.secondaryContainer }
                    border(1.dp, 0)
                    contentColor { MaterialTheme.colorScheme.onSecondaryContainer }
                }
                disabled { alpha(0.38f) }
            }
}

/**
 * A Material 3 assist chip (Compose's `AssistChip`), built over headless [ButtonBase]. Represents a
 * smart or automated action; [leadingIcon] receives `MaterialTheme.colorScheme.primary` via
 * [LocalContentColor] (dimming to 38% `onSurface` when disabled) per the Material 3 spec.
 *
 * Because [leadingIcon] and [trailingIcon] are `@Once`, pass a non-null slot that toggles its own
 * content if an icon needs to appear or disappear dynamically.
 *
 * @param onClick Invoked when the chip is clicked (`@Once`).
 * @param label Primary text label slot.
 * @param modifier Modifier applied to the chip (`@Once`).
 * @param enabled Whether the chip accepts clicks (live).
 * @param leadingIcon Optional icon before [label] (`@Once`).
 * @param trailingIcon Optional icon after [label] (`@Once`).
 * @param style Crow style; defaults to [ChipDefaults.Assist] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 */
@Ui
public fun AssistChip(
    @Once onClick: () -> Unit,
    label: @Ui () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once leadingIcon: @Ui (() -> Unit)? = null,
    @Once trailingIcon: @Ui (() -> Unit)? = null,
    @Once style: Style = ChipDefaults.Assist,
    @Once interaction: Interaction = Interaction(),
) {
    val scheme = MaterialTheme.colorScheme
    val leadingColor: Read<Int>? =
        if (leadingIcon != null) {
            derived {
                if (interaction.has(Interaction.DISABLED)) scheme.onSurface.withAlpha(0.38f)
                else scheme.primary
            }
        } else {
            null
        }
    ButtonBase(onClick, modifier.height(32.dp).minimumTouchTarget(), style, enabled, interaction) {
        ChipContent(label, leadingIcon, trailingIcon, leadingColor)
    }
}

/**
 * A Material 3 filter chip (Compose's `FilterChip`), built over headless [ToggleBase] with checkbox
 * accessibility semantics ([LNode.ROLE_CHECKBOX]). The caller owns [selected] and toggles it inside
 * [onClick]; its selected visuals come from [style]'s `selected { }` block.
 *
 * Because [leadingIcon] and [trailingIcon] are `@Once`, to show a checkmark only while selected,
 * pass a non-null [leadingIcon] lambda that checks [selected] inside it.
 *
 * @param selected Whether the filter is currently active (live).
 * @param onClick Invoked when the chip is clicked (`@Once`).
 * @param label Primary text label slot.
 * @param modifier Modifier applied to the chip (`@Once`).
 * @param enabled Whether the chip accepts clicks (live).
 * @param leadingIcon Optional icon before [label] (`@Once`).
 * @param trailingIcon Optional icon after [label] (`@Once`).
 * @param style Crow style; defaults to [ChipDefaults.Filter] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 */
@Ui
public fun FilterChip(
    selected: Boolean,
    @Once onClick: () -> Unit,
    label: @Ui () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once leadingIcon: @Ui (() -> Unit)? = null,
    @Once trailingIcon: @Ui (() -> Unit)? = null,
    @Once style: Style = ChipDefaults.Filter,
    @Once interaction: Interaction = Interaction(),
) {
    ToggleBase(
        checked = selected,
        onCheckedChange = { onClick() },
        modifier = modifier.height(32.dp).minimumTouchTarget(),
        style = style,
        enabled = enabled,
        interaction = interaction,
        role = LNode.ROLE_CHECKBOX,
    ) {
        ChipContent(label, leadingIcon, trailingIcon, leadingColor = null)
    }
}

/**
 * A Material 3 input chip (Compose's `InputChip`), built over headless [ToggleBase] with checkbox
 * accessibility semantics ([LNode.ROLE_CHECKBOX]). Represents discrete user input (tags, contacts,
 * filters) with optional leading and trailing icons (such as an avatar or remove icon). The caller
 * owns [selected] and updates it inside [onClick].
 *
 * Because [leadingIcon] and [trailingIcon] are `@Once`, pass a non-null slot if the icon needs to
 * toggle dynamically.
 *
 * @param selected Whether the chip is selected (live).
 * @param onClick Invoked when the chip is clicked (`@Once`).
 * @param label Primary text label slot.
 * @param modifier Modifier applied to the chip (`@Once`).
 * @param enabled Whether the chip accepts clicks (live).
 * @param leadingIcon Optional icon or avatar before [label] (`@Once`).
 * @param trailingIcon Optional icon (such as a close button) after [label] (`@Once`).
 * @param style Crow style; defaults to [ChipDefaults.Input] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 */
@Ui
public fun InputChip(
    selected: Boolean,
    @Once onClick: () -> Unit,
    label: @Ui () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once leadingIcon: @Ui (() -> Unit)? = null,
    @Once trailingIcon: @Ui (() -> Unit)? = null,
    @Once style: Style = ChipDefaults.Input,
    @Once interaction: Interaction = Interaction(),
) {
    ToggleBase(
        checked = selected,
        onCheckedChange = { onClick() },
        modifier = modifier.height(32.dp).minimumTouchTarget(),
        style = style,
        enabled = enabled,
        interaction = interaction,
        role = LNode.ROLE_CHECKBOX,
    ) {
        ChipContent(label, leadingIcon, trailingIcon, leadingColor = null)
    }
}

/**
 * Lays out a chip's optional leading icon, label and optional trailing icon with Material 3's
 * spacing: 8 dp between elements, and 8 dp extra padding on any side without an icon (combining
 * with the style's 8 dp horizontal padding to yield 16 dp without an icon, 8 dp with one).
 */
@Ui
private fun ChipContent(
    label: @Ui () -> Unit,
    @Once leadingIcon: @Ui (() -> Unit)?,
    @Once trailingIcon: @Ui (() -> Unit)?,
    @Once leadingColor: Read<Int>?,
) {
    val startExtra = if (leadingIcon == null) 8.dp else 0.dp
    val endExtra = if (trailingIcon == null) 8.dp else 0.dp
    Row(
        Modifier.padding(start = startExtra, end = endExtra),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) {
            Box(Modifier.padding(end = 8.dp)) {
                if (leadingColor != null) {
                    LocalContentColor(leadingColor) { leadingIcon() }
                } else {
                    leadingIcon()
                }
            }
        }
        label()
        if (trailingIcon != null) {
            Box(Modifier.padding(start = 8.dp)) { trailingIcon() }
        }
    }
}
