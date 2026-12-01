package crow.material3

import crow.color.withAlpha
import crow.runtime.Once
import crow.runtime.Ui
import crow.style.Interaction
import crow.style.Style
import crow.style.contentColor
import crow.style.style
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.dp
import crow.ui.fillMaxWidth

/**
 * Material 3's card styles (the spec's tokens), as crow-style values. Customize by combining
 * (`CardDefaults.Filled + style { … }`), never by copying.
 *
 * Cards use the Medium shape (12 dp rounded corners) and `onSurface` content color. Interactive
 * cards apply Material's state-layer opacities (hovered 8%, focused and pressed 10%, dragged 16%)
 * and raise their elevation in `pressed`/`hovered`/`dragged` state blocks. Disabled cards clear
 * elevation to 0 dp so Android's shadow does not show through a translucent container.
 */
public object CardDefaults {
    private val Base: Style = style {
        shape(RoundedCornerShape(12.dp))
        contentColor { MaterialTheme.colorScheme.onSurface }
        hovered { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.08f) } }
        focused { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
        pressed { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
        dragged {
            overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.16f) }
            elevation(6.dp)
        }
        disabled {
            contentColor { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) }
            elevation(0.dp)
        }
    }

    /**
     * Filled card: subtle contrast against `surface` using `surfaceContainerHighest` per the
     * Material 3 specification. Elevation rises to 1 dp on press and hover.
     */
    public val Filled: Style =
        Base +
            style {
                background { MaterialTheme.colorScheme.surfaceContainerHighest }
                elevation(0.dp)
                hovered { elevation(1.dp) }
                pressed { elevation(1.dp) }
                disabled { background { MaterialTheme.colorScheme.onSurface.withAlpha(0.12f) } }
            }

    /**
     * Elevated card: `surfaceContainerLow` with 1 dp resting elevation, rising to 3 dp on press and
     * hover for stronger separation from the surface behind it.
     */
    public val Elevated: Style =
        Base +
            style {
                background { MaterialTheme.colorScheme.surfaceContainerLow }
                elevation(1.dp)
                hovered { elevation(3.dp) }
                pressed { elevation(3.dp) }
                disabled { background { MaterialTheme.colorScheme.onSurface.withAlpha(0.12f) } }
            }

    /**
     * Outlined card: `surface` container with a 1 dp `outlineVariant` border, rising to 1 dp
     * elevation on press and hover.
     */
    public val Outlined: Style =
        Base +
            style {
                background { MaterialTheme.colorScheme.surface }
                border(1.dp) { MaterialTheme.colorScheme.outlineVariant }
                elevation(0.dp)
                hovered { elevation(1.dp) }
                pressed { elevation(1.dp) }
                disabled { border(1.dp) { MaterialTheme.colorScheme.outline.withAlpha(0.12f) } }
            }
}

/**
 * A Material 3 filled card (Compose's `Card`). Lays [content] out vertically in a `Column` and
 * provides the card's reactive content color through [LocalContentColor].
 *
 * Customize appearance by combining with [CardDefaults.Filled] (`CardDefaults.Filled + style { …
 * }`).
 *
 * @param modifier Modifier applied to the card container (`@Once`).
 * @param style Crow style; defaults to [CardDefaults.Filled] (`@Once`).
 * @param content Vertical column content rendered inside the card.
 */
@Ui
public fun Card(
    @Once modifier: Modifier = Modifier,
    @Once style: Style = CardDefaults.Filled,
    content: @Ui () -> Unit,
) {
    val contentColor = style.contentColor(null)
    Column(modifier.style(style)) {
        LocalContentColor(contentColor) { content() }
    }
}

/**
 * A clickable Material 3 filled card (Compose's clickable `Card`), built over headless [ButtonBase]
 * with button semantics and the active [crow.ui.LocalIndication] ripple. Lays [content] out
 * vertically in a full-width column; pressing raises elevation and applies the state layer.
 *
 * @param onClick Invoked when the card is clicked (`@Once`).
 * @param modifier Modifier applied to the card (`@Once`).
 * @param enabled Whether the card accepts clicks and renders in its enabled style (live).
 * @param style Crow style; defaults to [CardDefaults.Filled] (`@Once`).
 * @param interaction Interaction state holder shared with [style] and indication (`@Once`).
 * @param content Vertical column content rendered inside the card.
 */
@Ui
public fun Card(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = CardDefaults.Filled,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    ButtonBase(onClick, modifier, style, enabled, interaction) {
        Column(Modifier.fillMaxWidth()) { content() }
    }
}

/**
 * A Material 3 elevated card (Compose's `ElevatedCard`). Uses 1 dp resting elevation and
 * `surfaceContainerLow` to separate content from the background, laying [content] out vertically
 * and providing [LocalContentColor].
 *
 * @param modifier Modifier applied to the card container (`@Once`).
 * @param style Crow style; defaults to [CardDefaults.Elevated] (`@Once`).
 * @param content Vertical column content rendered inside the card.
 */
@Ui
public fun ElevatedCard(
    @Once modifier: Modifier = Modifier,
    @Once style: Style = CardDefaults.Elevated,
    content: @Ui () -> Unit,
) {
    val contentColor = style.contentColor(null)
    Column(modifier.style(style)) {
        LocalContentColor(contentColor) { content() }
    }
}

/**
 * A clickable Material 3 elevated card (Compose's clickable `ElevatedCard`), built over headless
 * [ButtonBase]. Pressing or hovering raises its elevation from 1 dp to 3 dp and applies the state
 * layer.
 *
 * @param onClick Invoked when the card is clicked (`@Once`).
 * @param modifier Modifier applied to the card (`@Once`).
 * @param enabled Whether the card accepts clicks (live).
 * @param style Crow style; defaults to [CardDefaults.Elevated] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 * @param content Vertical column content rendered inside the card.
 */
@Ui
public fun ElevatedCard(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = CardDefaults.Elevated,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    ButtonBase(onClick, modifier, style, enabled, interaction) {
        Column(Modifier.fillMaxWidth()) { content() }
    }
}

/**
 * A Material 3 outlined card (Compose's `OutlinedCard`). Uses a 1 dp `outlineVariant` border over
 * `surface` for clear boundaries without resting elevation, laying [content] out vertically and
 * providing [LocalContentColor].
 *
 * @param modifier Modifier applied to the card container (`@Once`).
 * @param style Crow style; defaults to [CardDefaults.Outlined] (`@Once`).
 * @param content Vertical column content rendered inside the card.
 */
@Ui
public fun OutlinedCard(
    @Once modifier: Modifier = Modifier,
    @Once style: Style = CardDefaults.Outlined,
    content: @Ui () -> Unit,
) {
    val contentColor = style.contentColor(null)
    Column(modifier.style(style)) {
        LocalContentColor(contentColor) { content() }
    }
}

/**
 * A clickable Material 3 outlined card (Compose's clickable `OutlinedCard`), built over headless
 * [ButtonBase]. Pressing or hovering raises its elevation to 1 dp and shows the state-layer
 * overlay.
 *
 * @param onClick Invoked when the card is clicked (`@Once`).
 * @param modifier Modifier applied to the card (`@Once`).
 * @param enabled Whether the card accepts clicks (live).
 * @param style Crow style; defaults to [CardDefaults.Outlined] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 * @param content Vertical column content rendered inside the card.
 */
@Ui
public fun OutlinedCard(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once style: Style = CardDefaults.Outlined,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    ButtonBase(onClick, modifier, style, enabled, interaction) {
        Column(Modifier.fillMaxWidth()) { content() }
    }
}
