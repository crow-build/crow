package crow.material3

import crow.color.withAlpha
import crow.runtime.Once
import crow.runtime.Ui
import crow.style.Interaction
import crow.style.Style
import crow.style.style
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.CheckboxBase
import crow.ui.Dp
import crow.ui.Indication
import crow.ui.LocalIndication
import crow.ui.Modifier
import crow.ui.Shape
import crow.ui.dp
import crow.ui.indication
import crow.ui.padding
import crow.ui.size

/**
 * Material 3's icon button sizes and styles (the spec's tokens), as crow-style values over the
 * headless `ButtonBase` and `CheckboxBase`. Customize by combining (`IconButtonDefaults.Filled +
 * style { … }`), never by copying.
 *
 * An icon button is two layers, so each variant comes as a pair of styles:
 * - the *touch target* style (`Standard`, `Filled`, …) on the 48 dp node that takes the tap, the
 *   modifier and the semantics; it sets only the content color, which reaches the icon and tints
 *   the state layer and ripple;
 * - the *container* style (`StandardContainer`, `FilledContainer`, …) on the 40 dp circle inside
 *   it: its background and outline.
 *
 * The hover, focus and press state layers are the theme's [LocalIndication] (Material's ripple),
 * drawn on the 40 dp circle in the content color, so they follow a toggle's checked color with no
 * per-state overlay here. The toggle styles' `selected { }` blocks give the checked look; the same
 * pair works for a plain button (which is never selected). Disabled buttons use `onSurface` at 12%
 * (container) and 38% (content).
 */
public object IconButtonDefaults {
    /** The touch target: what takes the tap, and what `modifier` sizes and decorates (48 dp). */
    public val TouchTargetSize: Dp = 48.dp

    /** The visible circle inside the touch target (40 dp). */
    public val ContainerSize: Dp = 40.dp

    /** The icon's size (24 dp); `Icon`'s default, so most callers don't pass it. */
    public val IconSize: Dp = 24.dp

    /** The outlined variants' border width (1 dp). */
    public val OutlineWidth: Dp = 1.dp

    private val DisabledContent: Style = style {
        disabled { contentColor { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) } }
    }

    private val Circle: Style = style { shape(Shape.Circle) }

    private val FilledCircle: Style =
        Circle +
            style {
                disabled { background { MaterialTheme.colorScheme.onSurface.withAlpha(0.12f) } }
            }

    /**
     * The standard (no container) icon button's content: the surrounding content color, so it takes
     * an app bar's action color or a card's content color, as Compose's `IconButton` does.
     */
    public val Standard: Style = DisabledContent

    /** The standard icon button's container: a bare circle, which only the state layer fills. */
    public val StandardContainer: Style = Circle

    /** The standard toggle's content: the surrounding content color, `primary` when checked. */
    public val StandardToggle: Style =
        DisabledContent +
            style {
                selected { contentColor { MaterialTheme.colorScheme.primary } }
            }

    /** The standard toggle's container: a bare circle. */
    public val StandardToggleContainer: Style = Circle

    /** The filled icon button's content (`onPrimary`). */
    public val Filled: Style =
        style {
            contentColor { MaterialTheme.colorScheme.onPrimary }
        } + DisabledContent

    /** The filled icon button's container (`primary`). */
    public val FilledContainer: Style =
        style {
            background { MaterialTheme.colorScheme.primary }
        } + FilledCircle

    /** The filled toggle's content: `primary` when unchecked, `onPrimary` when checked. */
    public val FilledToggle: Style =
        style {
            contentColor { MaterialTheme.colorScheme.primary }
            selected { contentColor { MaterialTheme.colorScheme.onPrimary } }
        } + DisabledContent

    /**
     * The filled toggle's container: `surfaceContainerHighest` when unchecked, `primary` when
     * checked.
     */
    public val FilledToggleContainer: Style =
        style {
            background { MaterialTheme.colorScheme.surfaceContainerHighest }
            selected { background { MaterialTheme.colorScheme.primary } }
        } + FilledCircle

    /** The filled tonal icon button's content (`onSecondaryContainer`). */
    public val FilledTonal: Style =
        style {
            contentColor { MaterialTheme.colorScheme.onSecondaryContainer }
        } + DisabledContent

    /** The filled tonal icon button's container (`secondaryContainer`). */
    public val FilledTonalContainer: Style =
        style {
            background { MaterialTheme.colorScheme.secondaryContainer }
        } + FilledCircle

    /**
     * The filled tonal toggle's content: `onSurfaceVariant` when unchecked, `onSecondaryContainer`
     * when checked.
     */
    public val FilledTonalToggle: Style =
        style {
            contentColor { MaterialTheme.colorScheme.onSurfaceVariant }
            selected { contentColor { MaterialTheme.colorScheme.onSecondaryContainer } }
        } + DisabledContent

    /**
     * The filled tonal toggle's container: `surfaceContainerHighest` when unchecked,
     * `secondaryContainer` when checked.
     */
    public val FilledTonalToggleContainer: Style =
        style {
            background { MaterialTheme.colorScheme.surfaceContainerHighest }
            selected { background { MaterialTheme.colorScheme.secondaryContainer } }
        } + FilledCircle

    /** The outlined icon button's content (`onSurfaceVariant`). */
    public val Outlined: Style =
        style {
            contentColor { MaterialTheme.colorScheme.onSurfaceVariant }
        } + DisabledContent

    /**
     * The outlined icon button's container: a 1 dp `outline` ring (`onSurface` at 12% when
     * disabled).
     */
    public val OutlinedContainer: Style =
        Circle +
            style {
                border(OutlineWidth) { MaterialTheme.colorScheme.outline }
                disabled {
                    border(OutlineWidth) { MaterialTheme.colorScheme.onSurface.withAlpha(0.12f) }
                }
            }

    /**
     * The outlined toggle's content: `onSurfaceVariant` when unchecked, `inverseOnSurface` when
     * checked.
     */
    public val OutlinedToggle: Style =
        style {
            contentColor { MaterialTheme.colorScheme.onSurfaceVariant }
            selected { contentColor { MaterialTheme.colorScheme.inverseOnSurface } }
        } + DisabledContent

    /**
     * The outlined toggle's container: a 1 dp `outline` ring when unchecked, filled
     * `inverseSurface` with no ring when checked. Disabled, it is transparent with an `onSurface`
     * 12% ring whether checked or not: a style's state blocks can't combine checked *and* disabled
     * (the spec's disabled-checked fill, `onSurface` at 12%, needs that), and a disabled
     * `inverseSurface` fill under 38% `onSurface` content would be unreadable. Compose also draws
     * it transparent.
     */
    public val OutlinedToggleContainer: Style =
        Circle +
            style {
                border(OutlineWidth) { MaterialTheme.colorScheme.outline }
                selected {
                    background { MaterialTheme.colorScheme.inverseSurface }
                    border(OutlineWidth, 0)
                }
                disabled {
                    background(0)
                    border(OutlineWidth) { MaterialTheme.colorScheme.onSurface.withAlpha(0.12f) }
                }
            }
}

/**
 * The 40 dp circle drawn inside a 48 dp touch target: [containerStyle] and the theme's [indication]
 * (state layer and ripple) on top of it, both inset by 4 dp.
 *
 * It fills the whole touch target rather than being a 40 dp child so that its hover reports (which
 * [Modifier.indication] feeds into [interaction]) cover the same area as the touch target's: a
 * smaller child would clear the hovered state when the pointer left it for the target's 4 dp rim.
 * The indication is installed here, not on the touch target, because a node's indication draws
 * under its children: on the target it would be hidden by a filled container.
 */
@Ui
private fun IconButtonContainer(
    @Once containerStyle: Style,
    @Once interaction: Interaction,
    @Once indication: Indication?,
    content: @Ui () -> Unit,
) {
    val inset =
        (IconButtonDefaults.TouchTargetSize.value - IconButtonDefaults.ContainerSize.value) / 2f
    val styled =
        Modifier.size(IconButtonDefaults.TouchTargetSize)
            .padding(inset.dp)
            .style(containerStyle, interaction)
    Box(
        if (indication != null) styled.indication(interaction, indication) else styled,
        contentAlignment = Alignment.Center,
    ) {
        // Restore the theme's indication for the content (suppressed around the touch target
        // below).
        LocalIndication(indication) { content() }
    }
}

/**
 * A Material 3 standard icon button (Compose's `IconButton`): an icon with no container, for app
 * bars and compact actions.
 *
 * [modifier] goes on the 48 dp touch target, the node that takes the tap and carries button
 * semantics, so `Modifier.tooltipTrigger` and semantics modifiers work on it. [content] is usually
 * an `Icon`; label it there (`contentDescription`), since the button has no text of its own.
 * [style] sets the content color (and therefore the ripple color), while [containerStyle] styles
 * the 40 dp inner circle; see [IconButtonDefaults].
 *
 * @param onClick Invoked when the icon button is clicked (`@Once`).
 * @param modifier Modifier applied to the 48 dp touch target (`@Once`).
 * @param enabled Whether the button accepts clicks and renders in its enabled style (live).
 * @param style Touch-target content style; defaults to [IconButtonDefaults.Standard] (`@Once`).
 * @param containerStyle 40 dp inner circle style; defaults to
 *   [IconButtonDefaults.StandardContainer] (`@Once`).
 * @param interaction Interaction state holder shared between touch target, container, and
 *   indication (`@Once`).
 * @param content Icon content centered inside the 40 dp container.
 */
@Ui
public fun IconButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = IconButtonDefaults.Standard,
    @Once containerStyle: Style = IconButtonDefaults.StandardContainer,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    val indication = LocalIndication.current
    // The ripple belongs on the container (see IconButtonContainer), not on the touch target.
    LocalIndication(null) {
        ButtonBase(
            onClick,
            modifier.size(IconButtonDefaults.TouchTargetSize),
            style,
            enabled,
            interaction,
        ) {
            IconButtonContainer(containerStyle, interaction, indication) { content() }
        }
    }
}

/**
 * A Material 3 filled icon button (`primary` container, `onPrimary` content): the highest-emphasis
 * icon action. See [IconButton] for touch-target sizing, accessibility labeling, and parameter
 * semantics (`enabled` is live; styles and callbacks are `@Once`).
 */
@Ui
public fun FilledIconButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = IconButtonDefaults.Filled,
    @Once containerStyle: Style = IconButtonDefaults.FilledContainer,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    IconButton(onClick, modifier, enabled, style, containerStyle, interaction) { content() }
}

/**
 * A Material 3 filled tonal icon button (`secondaryContainer` fill, `onSecondaryContainer`
 * content): medium emphasis between [FilledIconButton] and [OutlinedIconButton]. See [IconButton]
 * for touch-target sizing, accessibility labeling, and parameter semantics.
 */
@Ui
public fun FilledTonalIconButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = IconButtonDefaults.FilledTonal,
    @Once containerStyle: Style = IconButtonDefaults.FilledTonalContainer,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    IconButton(onClick, modifier, enabled, style, containerStyle, interaction) { content() }
}

/**
 * A Material 3 outlined icon button (1 dp `outline` ring, `onSurfaceVariant` content): medium
 * emphasis. See [IconButton] for touch-target sizing, accessibility labeling, and parameter
 * semantics.
 */
@Ui
public fun OutlinedIconButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = IconButtonDefaults.Outlined,
    @Once containerStyle: Style = IconButtonDefaults.OutlinedContainer,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    IconButton(onClick, modifier, enabled, style, containerStyle, interaction) { content() }
}

/**
 * A Material 3 standard icon toggle button (Compose's `IconToggleButton`): an icon that turns on
 * and off (such as a favorite or bookmark). Tapping calls [onCheckedChange] with the opposite of
 * [checked]; the caller owns the state. Accessibility services hear a checkbox role, checked or
 * unchecked. Swap the icon's fill with [checked] (for example `SymbolStyle.Filled`) as the spec
 * recommends.
 *
 * [modifier] goes on the 48 dp touch target, as in [IconButton].
 *
 * @param checked Current toggle state (live).
 * @param onCheckedChange Invoked with `!checked` when the button is clicked (`@Once`).
 * @param modifier Modifier applied to the 48 dp touch target (`@Once`).
 * @param enabled Whether the toggle accepts clicks (live).
 * @param style Touch-target content style; defaults to [IconButtonDefaults.StandardToggle]
 *   (`@Once`).
 * @param containerStyle 40 dp inner circle style; defaults to
 *   [IconButtonDefaults.StandardToggleContainer] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 * @param content Icon content centered inside the 40 dp container.
 */
@Ui
public fun IconToggleButton(
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = IconButtonDefaults.StandardToggle,
    @Once containerStyle: Style = IconButtonDefaults.StandardToggleContainer,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    val indication = LocalIndication.current
    // As in IconButton: the ripple goes on the container.
    LocalIndication(null) {
        CheckboxBase(
            checked,
            onCheckedChange,
            modifier.size(IconButtonDefaults.TouchTargetSize),
            style,
            enabled,
            interaction,
        ) {
            IconButtonContainer(containerStyle, interaction, indication) { content() }
        }
    }
}

/**
 * A Material 3 filled icon toggle button: `surfaceContainerHighest` container when unchecked,
 * `primary` container when checked. See [IconToggleButton] for semantics and parameter rules.
 */
@Ui
public fun FilledIconToggleButton(
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = IconButtonDefaults.FilledToggle,
    @Once containerStyle: Style = IconButtonDefaults.FilledToggleContainer,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    IconToggleButton(
        checked,
        onCheckedChange,
        modifier,
        enabled,
        style,
        containerStyle,
        interaction,
    ) {
        content()
    }
}

/**
 * A Material 3 filled tonal icon toggle button: `surfaceContainerHighest` container when unchecked,
 * `secondaryContainer` container when checked. See [IconToggleButton] for semantics and parameter
 * rules.
 */
@Ui
public fun FilledTonalIconToggleButton(
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = IconButtonDefaults.FilledTonalToggle,
    @Once containerStyle: Style = IconButtonDefaults.FilledTonalToggleContainer,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    IconToggleButton(
        checked,
        onCheckedChange,
        modifier,
        enabled,
        style,
        containerStyle,
        interaction,
    ) {
        content()
    }
}

/**
 * A Material 3 outlined icon toggle button: a 1 dp `outline` ring when unchecked, filled
 * `inverseSurface` when checked. See [IconToggleButton] for semantics and parameter rules.
 */
@Ui
public fun OutlinedIconToggleButton(
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = IconButtonDefaults.OutlinedToggle,
    @Once containerStyle: Style = IconButtonDefaults.OutlinedToggleContainer,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    IconToggleButton(
        checked,
        onCheckedChange,
        modifier,
        enabled,
        style,
        containerStyle,
        interaction,
    ) {
        content()
    }
}
