package crow.material3

import crow.color.withAlpha
import crow.runtime.Once
import crow.runtime.Ui
import crow.style.Interaction
import crow.style.Style
import crow.style.style
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.FontWeight
import crow.ui.Modifier
import crow.ui.RectangleShape
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.TextStyle
import crow.ui.clip
import crow.ui.dp
import crow.ui.height
import crow.ui.minimumTouchTarget
import crow.ui.size

/**
 * Material 3's floating action button styles (the spec's tokens), as crow-style values over
 * headless [ButtonBase]. Customize by combining (`FloatingActionButtonDefaults.Standard + style { …
 * }`), never by copying.
 *
 * Resting elevation is 6 dp, rising to 8 dp on hover or press via state blocks (animated on the
 * layer phase without re-recording). State layers use `onPrimaryContainer` at 8% (hovered) and 10%
 * (focused/pressed).
 */
public object FloatingActionButtonDefaults {
    private val Base: Style = style {
        background { MaterialTheme.colorScheme.primaryContainer }
        contentColor { MaterialTheme.colorScheme.onPrimaryContainer }
        elevation(6.dp)
        hovered {
            elevation(8.dp)
            overlay { MaterialTheme.colorScheme.onPrimaryContainer.withAlpha(0.08f) }
        }
        focused {
            elevation(6.dp)
            overlay { MaterialTheme.colorScheme.onPrimaryContainer.withAlpha(0.10f) }
        }
        pressed {
            elevation(8.dp)
            overlay { MaterialTheme.colorScheme.onPrimaryContainer.withAlpha(0.10f) }
        }
        disabled {
            elevation(0.dp)
            background { MaterialTheme.colorScheme.onSurface.withAlpha(0.12f) }
            contentColor { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) }
        }
    }

    /** Standard 56 × 56 dp FAB (16 dp corner radius). */
    public val Standard: Style =
        Base +
            style {
                shape(RoundedCornerShape(16.dp))
            }

    /** Small 40 × 40 dp FAB (12 dp corner radius). */
    public val Small: Style =
        Base +
            style {
                shape(RoundedCornerShape(12.dp))
            }

    /** Large 96 × 96 dp FAB (28 dp corner radius). */
    public val Large: Style =
        Base +
            style {
                shape(RoundedCornerShape(28.dp))
            }

    /**
     * Extended 56 dp-tall FAB (16 dp corner radius, 16 dp horizontal padding, `labelLarge` text).
     */
    public val Extended: Style =
        Standard +
            style {
                padding(horizontal = 16.dp)
                textStyle(TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.Medium))
            }
}

/**
 * A Material 3 standard 56 × 56 dp floating action button (Compose's `FloatingActionButton`), built
 * over headless [ButtonBase]. Use for the primary screen-level action, typically placed in
 * [Scaffold]'s `floatingActionButton` slot. Label icon-only content via `contentDescription` for
 * accessibility.
 *
 * @param onClick Invoked when the FAB is clicked (`@Once`).
 * @param modifier Modifier applied to the FAB (`@Once`).
 * @param style Crow style; defaults to [FloatingActionButtonDefaults.Standard] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 * @param content Icon content centered inside the FAB.
 */
@Ui
public fun FloatingActionButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once style: Style = FloatingActionButtonDefaults.Standard,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    ButtonBase(onClick, modifier.size(56.dp), style, true, interaction) { content() }
}

/**
 * A Material 3 small 40 × 40 dp floating action button (Compose's `SmallFloatingActionButton`),
 * built over headless [ButtonBase]. Use for secondary floating actions paired with a primary FAB.
 *
 * @param onClick Invoked when the FAB is clicked (`@Once`).
 * @param modifier Modifier applied to the FAB (`@Once`).
 * @param style Crow style; defaults to [FloatingActionButtonDefaults.Small] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 * @param content Icon content centered inside the FAB.
 */
@Ui
public fun SmallFloatingActionButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once style: Style = FloatingActionButtonDefaults.Small,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    ButtonBase(onClick, modifier.size(40.dp).minimumTouchTarget(), style, true, interaction) {
        content()
    }
}

/**
 * A Material 3 large 96 × 96 dp floating action button (Compose's `LargeFloatingActionButton`),
 * built over headless [ButtonBase]. Use on large screens or when the primary action warrants extra
 * prominence.
 *
 * @param onClick Invoked when the FAB is clicked (`@Once`).
 * @param modifier Modifier applied to the FAB (`@Once`).
 * @param style Crow style; defaults to [FloatingActionButtonDefaults.Large] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 * @param content Icon content centered inside the FAB.
 */
@Ui
public fun LargeFloatingActionButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once style: Style = FloatingActionButtonDefaults.Large,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    ButtonBase(onClick, modifier.size(96.dp), style, true, interaction) { content() }
}

/**
 * A Material 3 extended floating action button with an [icon] and [text] label (Compose's
 * `ExtendedFloatingActionButton`), built over headless [ButtonBase].
 *
 * When [expanded] is `false`, [text] is visually hidden and the button collapses to an icon-only 56
 * dp-tall button while keeping [text] mounted in a 0 × 0 dp clipped container so accessibility
 * services continue to announce the label. Pair with [expandedByScroll] inside a [Scaffold] to
 * collapse on scroll.
 *
 * @param text Label slot shown alongside [icon] when [expanded] is `true`.
 * @param icon Leading icon slot, always visible.
 * @param onClick Invoked when the FAB is clicked (`@Once`).
 * @param modifier Modifier applied to the FAB (`@Once`).
 * @param expanded Whether the [text] label is shown (live).
 * @param style Crow style; defaults to [FloatingActionButtonDefaults.Extended] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 */
@Ui
public fun ExtendedFloatingActionButton(
    text: @Ui () -> Unit,
    icon: @Ui () -> Unit,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    expanded: Boolean = true,
    @Once style: Style = FloatingActionButtonDefaults.Extended,
    @Once interaction: Interaction = Interaction(),
) {
    ButtonBase(onClick, modifier.height(56.dp), style, true, interaction) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            icon()
            if (expanded) {
                text()
            }
        }
        if (!expanded) {
            // Keep the text slot mounted at 0 × 0 dp (clipped) outside the spaced Row so a
            // collapsed icon-only ExtendedFloatingActionButton still announces its text label.
            Box(Modifier.size(0.dp).clip(RectangleShape)) {
                text()
            }
        }
    }
}

/**
 * A Material 3 extended floating action button with custom [content] (Compose's content-slot
 * `ExtendedFloatingActionButton` overload, for example a text-only extended FAB), built over
 * headless [ButtonBase] at 56 dp height.
 *
 * @param onClick Invoked when the FAB is clicked (`@Once`).
 * @param modifier Modifier applied to the FAB (`@Once`).
 * @param style Crow style; defaults to [FloatingActionButtonDefaults.Extended] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 * @param content Arbitrary content rendered inside the extended FAB.
 */
@Ui
public fun ExtendedFloatingActionButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once style: Style = FloatingActionButtonDefaults.Extended,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    ButtonBase(onClick, modifier.height(56.dp), style, true, interaction) { content() }
}
