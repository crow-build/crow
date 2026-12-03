package crow.material3

import crow.color.withAlpha
import crow.runtime.Once
import crow.runtime.Ui
import crow.style.Interaction
import crow.style.Style
import crow.style.style
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.ButtonBase
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.dp
import crow.ui.minimumTouchTarget

/**
 * Material 3's button styles (the spec's tokens), as crow-style values over the headless
 * `ButtonBase`. Customize by combining (`ButtonDefaults.Filled + style { … }`), never by copying.
 *
 * State layers use Material's opacities (pressed and focused 10%, hovered 8%) of the content color;
 * disabled buttons use `onSurface` at 12% (container) and 38% (content).
 */
public object ButtonDefaults {
    private val Base: Style = style {
        shape(crow.ui.RoundedCornerShape(20.dp)) // the spec's full shape at 40 dp height
        padding(horizontal = 24.dp, vertical = 10.dp)
        textStyle(crow.ui.TextStyle(fontSizeSp = 14f, fontWeight = crow.ui.FontWeight.Medium))
        disabled { contentColor { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) } }
    }

    /** High emphasis: the screen's main action. */
    public val Filled: Style =
        Base +
            style {
                background { MaterialTheme.colorScheme.primary }
                contentColor { MaterialTheme.colorScheme.onPrimary }
                hovered { overlay { MaterialTheme.colorScheme.onPrimary.withAlpha(0.08f) } }
                focused { overlay { MaterialTheme.colorScheme.onPrimary.withAlpha(0.10f) } }
                pressed { overlay { MaterialTheme.colorScheme.onPrimary.withAlpha(0.10f) } }
                disabled { background { MaterialTheme.colorScheme.onSurface.withAlpha(0.12f) } }
            }

    /** Medium emphasis, between filled and outlined. */
    public val FilledTonal: Style =
        Base +
            style {
                background { MaterialTheme.colorScheme.secondaryContainer }
                contentColor { MaterialTheme.colorScheme.onSecondaryContainer }
                hovered {
                    overlay { MaterialTheme.colorScheme.onSecondaryContainer.withAlpha(0.08f) }
                }
                focused {
                    overlay { MaterialTheme.colorScheme.onSecondaryContainer.withAlpha(0.10f) }
                }
                pressed {
                    overlay { MaterialTheme.colorScheme.onSecondaryContainer.withAlpha(0.10f) }
                }
                disabled { background { MaterialTheme.colorScheme.onSurface.withAlpha(0.12f) } }
            }

    /** Medium emphasis, for important but secondary actions. */
    public val Outlined: Style =
        Base +
            style {
                border(1.dp) { MaterialTheme.colorScheme.outline }
                contentColor { MaterialTheme.colorScheme.primary }
                hovered { overlay { MaterialTheme.colorScheme.primary.withAlpha(0.08f) } }
                focused { overlay { MaterialTheme.colorScheme.primary.withAlpha(0.10f) } }
                pressed { overlay { MaterialTheme.colorScheme.primary.withAlpha(0.10f) } }
                disabled { border(1.dp) { MaterialTheme.colorScheme.onSurface.withAlpha(0.12f) } }
            }

    /** Low emphasis: dialogs, cards, less prominent actions. */
    public val Text: Style =
        Base +
            style {
                padding(horizontal = 12.dp, vertical = 10.dp)
                contentColor { MaterialTheme.colorScheme.primary }
                hovered { overlay { MaterialTheme.colorScheme.primary.withAlpha(0.08f) } }
                focused { overlay { MaterialTheme.colorScheme.primary.withAlpha(0.10f) } }
                pressed { overlay { MaterialTheme.colorScheme.primary.withAlpha(0.10f) } }
            }
}

/**
 * A Material 3 filled button (Compose's `Button`), built over unstyled [ButtonBase] with button
 * semantics, keyboard/focus handling, and the active [crow.ui.LocalIndication] ripple. Content is
 * laid out in a centered horizontal row with an 8 dp gap per the Material 3 icon-and-label spec.
 * Use for the highest-emphasis primary action on a screen.
 *
 * Customize appearance by combining with [ButtonDefaults.Filled] (`ButtonDefaults.Filled + style {
 * … }`).
 *
 * @param onClick Invoked when the button is clicked (`@Once`).
 * @param modifier Modifier applied to the button (`@Once`).
 * @param enabled Whether the button accepts clicks and renders in its enabled style (live).
 * @param style Crow style controlling container, content color, shape, padding, and state layers
 *   (`@Once`).
 * @param interaction Interaction state holder shared with [style] and indication (`@Once`).
 * @param content Button label content (typically `Text`, optionally paired with an icon).
 */
@Ui
public fun Button(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = ButtonDefaults.Filled,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    ButtonBase(onClick, modifier.minimumTouchTarget(), style, enabled, interaction) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            content()
        }
    }
}

/**
 * A Material 3 filled tonal button (`secondaryContainer` fill), built over headless [ButtonBase].
 * Use for medium-emphasis actions that sit between [Button] and [OutlinedButton].
 *
 * @param onClick Invoked when the button is clicked (`@Once`).
 * @param modifier Modifier applied to the button (`@Once`).
 * @param enabled Whether the button accepts clicks and renders in its enabled style (live).
 * @param style Crow style; defaults to [ButtonDefaults.FilledTonal] (`@Once`).
 * @param interaction Interaction state holder shared with [style] and indication (`@Once`).
 * @param content Button label content.
 */
@Ui
public fun FilledTonalButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = ButtonDefaults.FilledTonal,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    ButtonBase(onClick, modifier.minimumTouchTarget(), style, enabled, interaction) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            content()
        }
    }
}

/**
 * A Material 3 outlined button (1 dp `outline` border), built over headless [ButtonBase]. Use for
 * medium-emphasis secondary actions that remain important on screen.
 *
 * @param onClick Invoked when the button is clicked (`@Once`).
 * @param modifier Modifier applied to the button (`@Once`).
 * @param enabled Whether the button accepts clicks and renders in its enabled style (live).
 * @param style Crow style; defaults to [ButtonDefaults.Outlined] (`@Once`).
 * @param interaction Interaction state holder shared with [style] and indication (`@Once`).
 * @param content Button label content.
 */
@Ui
public fun OutlinedButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = ButtonDefaults.Outlined,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    ButtonBase(onClick, modifier.minimumTouchTarget(), style, enabled, interaction) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            content()
        }
    }
}

/**
 * A Material 3 text button (no container fill or border), built over headless [ButtonBase]. Use for
 * low-emphasis actions in dialogs, cards, and snackbars.
 *
 * @param onClick Invoked when the button is clicked (`@Once`).
 * @param modifier Modifier applied to the button (`@Once`).
 * @param enabled Whether the button accepts clicks and renders in its enabled style (live).
 * @param style Crow style; defaults to [ButtonDefaults.Text] (`@Once`).
 * @param interaction Interaction state holder shared with [style] and indication (`@Once`).
 * @param content Button label content.
 */
@Ui
public fun TextButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = ButtonDefaults.Text,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    ButtonBase(onClick, modifier.minimumTouchTarget(), style, enabled, interaction) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            content()
        }
    }
}
