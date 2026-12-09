package crow.material3

import crow.color.withAlpha
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.contextOf
import crow.signals.untrack
import crow.style.Interaction
import crow.style.Style
import crow.style.contentColor
import crow.style.style
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.Edge
import crow.ui.LocalContentColor
import crow.ui.LocalTextStyle
import crow.ui.Modifier
import crow.ui.RectangleShape
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.RovingFocusState
import crow.ui.RovingOrientation
import crow.ui.ScrollBehavior
import crow.ui.ToggleBase
import crow.ui.TypeaheadState
import crow.ui.clip
import crow.ui.collapsible
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.navigationBarsPadding
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.rovingFocus
import crow.ui.rovingItem
import crow.ui.size
import crow.ui.weight

/**
 * Material 3's navigation bar tokens and styles. Customize by combining
 * (`NavigationBarDefaults.Indicator + style { … }`), never by copying.
 *
 * The active indicator pill (64 × 32 dp) and the item's icon/label colors are driven by the same
 * [Interaction], so selecting or pressing an item animates the pill and recolors the icon and label
 * together without extra state.
 */
public object NavigationBarDefaults {
    /** Container height of a Material 3 navigation bar (80 dp). */
    public val Height: Dp = 80.dp

    /** Container background (`surfaceContainer`) and default content color (`onSurfaceVariant`). */
    public val Container: Style = style {
        background { MaterialTheme.colorScheme.surfaceContainer }
        contentColor { MaterialTheme.colorScheme.onSurfaceVariant }
    }

    /**
     * Icon content color for a [NavigationBarItem] across unselected, selected and disabled states.
     */
    public val Item: Style = style {
        contentColor { MaterialTheme.colorScheme.onSurfaceVariant }
        selected { contentColor { MaterialTheme.colorScheme.onSecondaryContainer } }
        disabled { contentColor { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) } }
    }

    /**
     * Active indicator pill behind the icon (64 × 32 dp, full radius). Scales in from 0.6× to 1× on
     * the spatial spring and fades in `secondaryContainer` on the effects spring when selected, and
     * carries the hover/focus/press overlay.
     */
    public val Indicator: Style = style {
        shape(RoundedCornerShape(16.dp))
        background(0)
        scale(0.6f)
        selected {
            background { MaterialTheme.colorScheme.secondaryContainer }
            scale(1f)
        }
        hovered {
            scale(1f)
            overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.08f) }
        }
        focused {
            scale(1f)
            overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) }
        }
        pressed {
            scale(1f)
            overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) }
        }
    }

    /**
     * Label content color for a [NavigationBarItem] (`onSurface` when selected, `onSurfaceVariant`
     * otherwise).
     */
    public val Label: Style = style {
        contentColor { MaterialTheme.colorScheme.onSurfaceVariant }
        selected { contentColor { MaterialTheme.colorScheme.onSurface } }
        disabled { contentColor { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) } }
    }
}

private val LocalNavigationBarRoving: Context<RovingFocusState<Any>?> = contextOf(null)

/**
 * A Material 3 bottom navigation bar (Compose's `NavigationBar`), holding 3–5 [NavigationBarItem]
 * destinations in an equal-width 80 dp row.
 *
 * When [navigationBarInsets] is `true` (the default), navigation-bar padding is applied on an outer
 * box carrying the bar's background so the background extends behind the system gesture bar while
 * the destinations stay a full 80 dp tall above it.
 *
 * With a [scrollBehavior] ([crow.ui.Floating]) it slides away while the content scrolls toward its
 * end and back as soon as it scrolls back, inside a [Scaffold] with no wiring; the FAB rides down
 * with it.
 *
 * @param modifier Modifier applied to the outer bar container (`@Once`).
 * @param style Container background and default content color style; defaults to
 *   [NavigationBarDefaults.Container] (`@Once`).
 * @param navigationBarInsets Whether to add bottom navigation-bar inset padding inside the
 *   background (`@Once`).
 * @param scrollBehavior Optional [ScrollBehavior] (such as [crow.ui.Floating]) (`@Once`).
 * @param content Child [NavigationBarItem] destinations.
 */
@Ui
public fun NavigationBar(
    @Once modifier: Modifier = Modifier,
    @Once style: Style = NavigationBarDefaults.Container,
    @Once navigationBarInsets: Boolean = true,
    @Once scrollBehavior: ScrollBehavior? = null,
    content: @Ui () -> Unit,
) {
    val contentColor = style.contentColor(null)
    val padded =
        modifier.fillMaxWidth().style(style).let {
            if (navigationBarInsets) it.navigationBarsPadding() else it
        }
    // A hiding bar slides all the way down, navigation bar strip included (the scaffold keeps the
    // content's padding and the FAB clear of the system bar).
    val outer =
        if (scrollBehavior == null) padded
        else padded.collapsible(scrollBehavior, edge = Edge.Bottom)
    val roving =
        RovingFocusState<Any>(
            orientation = RovingOrientation.Horizontal,
            loop = true,
            remember = false,
            selectionFollowsFocus = false,
            typeahead = TypeaheadState(),
        )
    Box(outer) {
        LocalContentColor(contentColor) {
            LocalNavigationBarRoving(roving) {
                Row(
                    Modifier.fillMaxWidth()
                        .height(NavigationBarDefaults.Height)
                        .rovingFocus(roving)
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    content()
                }
            }
        }
    }
}

/**
 * A single destination inside a [NavigationBar] (Compose's `NavigationBarItem`).
 *
 * Built over headless [ToggleBase] with role [LNode.ROLE_TAB] and semantic `selected` state (never
 * `checked`, so accessibility services announce "selected" rather than "checked"). The active
 * indicator pill animates via [indicatorStyle] reading the same [interaction]. When
 * [alwaysShowLabel] is `false` and the item is unselected, [label] remains mounted inside a 0 × 0
 * dp clipped container so accessibility services still announce the destination's label.
 *
 * @param selected Whether this destination is currently active (live).
 * @param onClick Invoked when the destination is clicked (`@Once`).
 * @param icon Icon slot centered inside the 64 × 32 dp indicator pill.
 * @param modifier Modifier applied to the equal-weight item container (`@Once`).
 * @param enabled Whether the item accepts input (live).
 * @param label Label slot styled with `MaterialTheme.typography.labelMedium`.
 * @param alwaysShowLabel Whether to display [label] even when unselected (`@Once`).
 * @param interaction Interaction state holder shared across item, indicator, and label (`@Once`).
 * @param itemStyle Icon content color style; defaults to [NavigationBarDefaults.Item] (`@Once`).
 * @param indicatorStyle Active pill style; defaults to [NavigationBarDefaults.Indicator] (`@Once`).
 * @param labelStyle Label content color style; defaults to [NavigationBarDefaults.Label] (`@Once`).
 */
@Ui
public fun NavigationBarItem(
    selected: Boolean,
    @Once onClick: () -> Unit,
    icon: @Ui () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    label: @Ui () -> Unit = {},
    @Once alwaysShowLabel: Boolean = true,
    @Once interaction: Interaction = Interaction(),
    @Once itemStyle: Style = NavigationBarDefaults.Item,
    @Once indicatorStyle: Style = NavigationBarDefaults.Indicator,
    @Once labelStyle: Style = NavigationBarDefaults.Label,
) {
    val navRoving = LocalNavigationBarRoving.current
    val itemModifier =
        if (navRoving != null) {
            modifier
                .weight(1f)
                .height(NavigationBarDefaults.Height)
                .rovingItem(
                    state = navRoving,
                    key = Any(),
                    preferred = { untrack { selected } },
                )
        } else {
            modifier.weight(1f).height(NavigationBarDefaults.Height)
        }
    ToggleBase(
        checked = selected,
        onCheckedChange = { onClick() },
        modifier = itemModifier,
        style = itemStyle,
        enabled = enabled,
        interaction = interaction,
        role = LNode.ROLE_TAB,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(Modifier.size(64.dp, 32.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(64.dp, 32.dp).style(indicatorStyle, interaction))
                    icon()
                }
            }
            if (alwaysShowLabel || selected) {
                val labelColor = labelStyle.contentColor(interaction)
                Box(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    LocalContentColor(labelColor) {
                        LocalTextStyle(MaterialTheme.typography.labelMedium) { label() }
                    }
                }
            } else {
                // Keep the label slot mounted at 0 × 0 dp (clipped) so an icon-only unselected tab
                // still merges its label text into the tab's accessibility node like Compose.
                Box(Modifier.size(0.dp).clip(RectangleShape)) {
                    label()
                }
            }
        }
    }
}
