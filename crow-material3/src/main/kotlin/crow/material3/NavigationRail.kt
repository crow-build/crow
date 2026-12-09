package crow.material3

import crow.color.withAlpha
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.derived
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
import crow.ui.LocalContentColor
import crow.ui.LocalTextStyle
import crow.ui.Modifier
import crow.ui.RectangleShape
import crow.ui.RoundedCornerShape
import crow.ui.RovingFocusState
import crow.ui.RovingOrientation
import crow.ui.ToggleBase
import crow.ui.TypeaheadState
import crow.ui.Unspecified
import crow.ui.background
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.heightIn
import crow.ui.navigationBarsPadding
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.rovingFocus
import crow.ui.rovingItem
import crow.ui.size
import crow.ui.statusBarsPadding
import crow.ui.width

/**
 * Material 3's navigation rail tokens, measurements and styles. Customize by combining
 * (`NavigationRailDefaults.Indicator + style { … }`), never by copying.
 *
 * The active indicator pill (56 × 32 dp) and the item's icon/label colors are driven by the same
 * [Interaction], matching [NavigationBarDefaults] so selecting or pressing an item animates the
 * pill and recolors the icon and label together without extra state.
 */
public object NavigationRailDefaults {
    /** Standard width of a Material 3 navigation rail (80 dp). */
    public val Width: Dp = 80.dp

    /** Minimum height of a [NavigationRailItem] touch target (56 dp). */
    public val ItemHeight: Dp = 56.dp

    /** Width of the active indicator pill behind the icon (56 dp). */
    public val IndicatorWidth: Dp = 56.dp

    /** Height of the active indicator pill behind the icon (32 dp). */
    public val IndicatorHeight: Dp = 32.dp

    /** Default container color for a [NavigationRail] (`surface`). Read in a tracked scope. */
    public val ContainerColor: Int
        get() = MaterialTheme.colorScheme.surface

    /**
     * Icon content color for a [NavigationRailItem] across unselected, selected and disabled
     * states.
     */
    public val Item: Style = style {
        contentColor { MaterialTheme.colorScheme.onSurfaceVariant }
        selected { contentColor { MaterialTheme.colorScheme.onSecondaryContainer } }
        disabled { contentColor { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) } }
    }

    /**
     * Active indicator pill behind the icon (56 × 32 dp, full radius). Scales in from 0.6× to 1× on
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
     * Label content color for a [NavigationRailItem] (`onSurface` when selected, `onSurfaceVariant`
     * otherwise).
     */
    public val Label: Style = style {
        contentColor { MaterialTheme.colorScheme.onSurfaceVariant }
        selected { contentColor { MaterialTheme.colorScheme.onSurface } }
        disabled { contentColor { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) } }
    }
}

private val LocalNavigationRailRoving: Context<RovingFocusState<Any>?> = contextOf(null)

/**
 * A Material 3 side navigation rail (Compose's `NavigationRail`), 80 dp wide and filling available
 * height, holding 3–7 [NavigationRailItem] destinations and an optional [header] (typically a menu
 * button or FAB) for medium-width screens such as tablets in portrait and unfolded foldables.
 *
 * Both [containerColor] and [contentColor] are live and default to [Unspecified], resolving
 * reactively to `surface` and `onSurfaceVariant` (or `contentColorFor(containerColor)` when a
 * custom container color is supplied) so in-place theme switches recolor the rail without
 * remounting.
 *
 * When [windowInsets] is `true` (the default), status-bar and navigation-bar padding is applied
 * inside the background-bearing container so the rail fills edge to edge while its header and
 * destinations stay clear of system bars. Pass `windowInsets = false` when embedding a preview
 * inside a container that already accounts for system bars.
 *
 * @param modifier Modifier applied to the rail container (`@Once`).
 * @param containerColor Background ARGB color, or [Unspecified] for `surface` (live).
 * @param contentColor Foreground ARGB color provided via [LocalContentColor], or [Unspecified] to
 *   derive from [containerColor] / `onSurfaceVariant` (live).
 * @param header Optional top header slot above the destinations (`@Once`).
 * @param windowInsets Whether to apply status-bar and navigation-bar vertical inset padding
 *   (`@Once`).
 * @param content Child [NavigationRailItem] destinations.
 */
@Ui
public fun NavigationRail(
    @Once modifier: Modifier = Modifier,
    containerColor: Int = Unspecified,
    contentColor: Int = Unspecified,
    @Once header: (@Ui () -> Unit)? = null,
    @Once windowInsets: Boolean = true,
    content: @Ui () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val resolvedBg: Read<Int> = derived {
        if (containerColor == Unspecified) scheme.surface else containerColor
    }
    val resolvedContent: Read<Int> = derived {
        if (contentColor != Unspecified) {
            contentColor
        } else if (containerColor != Unspecified) {
            val matched = scheme.contentColorFor(containerColor)
            if (matched != Unspecified) matched else scheme.onSurfaceVariant
        } else {
            scheme.onSurfaceVariant
        }
    }
    val outer =
        modifier
            .width(NavigationRailDefaults.Width)
            .fillMaxSize()
            .background(resolvedBg.value)
            .let { if (windowInsets) it.statusBarsPadding().navigationBarsPadding() else it }

    val roving =
        RovingFocusState<Any>(
            orientation = RovingOrientation.Vertical,
            loop = true,
            remember = false,
            selectionFollowsFocus = false,
            typeahead = TypeaheadState(),
        )
    Box(outer) {
        LocalContentColor(resolvedContent) {
            Column(
                Modifier.fillMaxSize().rovingFocus(roving).padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (header != null) {
                    Box(
                        Modifier.padding(top = 4.dp, bottom = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        header()
                    }
                }
                LocalNavigationRailRoving(roving) {
                    content()
                }
            }
        }
    }
}

/**
 * A single destination inside a [NavigationRail] (Compose's `NavigationRailItem`).
 *
 * Built over headless [ToggleBase] with role [LNode.ROLE_TAB] and semantic `selected` state (never
 * `checked`, so accessibility services announce "selected" rather than "checked"). The active
 * indicator pill (56 × 32 dp) animates via [indicatorStyle] reading the same [interaction]. When
 * [label] is non-null, [alwaysShowLabel] is `false`, and the item is unselected, [label] remains
 * mounted in a 0 × 0 dp clipped container so accessibility services still announce the label.
 *
 * @param selected Whether this destination is currently active (live).
 * @param onClick Invoked when the destination is clicked (`@Once`).
 * @param icon Icon slot centered inside the 56 × 32 dp indicator pill.
 * @param modifier Modifier applied to the item container (`@Once`).
 * @param enabled Whether the item accepts input (live).
 * @param label Optional label slot styled with `MaterialTheme.typography.labelMedium` (`@Once`).
 * @param alwaysShowLabel Whether to display [label] even when unselected (`@Once`).
 * @param interaction Interaction state holder shared across item, indicator, and label (`@Once`).
 * @param itemStyle Icon content color style; defaults to [NavigationRailDefaults.Item] (`@Once`).
 * @param indicatorStyle Active pill style; defaults to [NavigationRailDefaults.Indicator]
 *   (`@Once`).
 * @param labelStyle Label content color style; defaults to [NavigationRailDefaults.Label]
 *   (`@Once`).
 */
@Ui
public fun NavigationRailItem(
    selected: Boolean,
    @Once onClick: () -> Unit,
    icon: @Ui () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once label: (@Ui () -> Unit)? = null,
    @Once alwaysShowLabel: Boolean = true,
    @Once interaction: Interaction = Interaction(),
    @Once itemStyle: Style = NavigationRailDefaults.Item,
    @Once indicatorStyle: Style = NavigationRailDefaults.Indicator,
    @Once labelStyle: Style = NavigationRailDefaults.Label,
) {
    val railRoving = LocalNavigationRailRoving.current
    val itemModifier =
        if (railRoving != null) {
            modifier
                .fillMaxWidth()
                .heightIn(min = NavigationRailDefaults.ItemHeight)
                .rovingItem(
                    state = railRoving,
                    key = Any(),
                    preferred = { untrack { selected } },
                )
        } else {
            modifier.fillMaxWidth().heightIn(min = NavigationRailDefaults.ItemHeight)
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
        Column(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier.size(
                    NavigationRailDefaults.IndicatorWidth,
                    NavigationRailDefaults.IndicatorHeight,
                ),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(
                            NavigationRailDefaults.IndicatorWidth,
                            NavigationRailDefaults.IndicatorHeight,
                        )
                        .style(indicatorStyle, interaction)
                )
                icon()
            }
            if (label != null) {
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
                    // Keep the label mounted at 0 × 0 dp (clipped) so an icon-only unselected rail
                    // item still merges its label text into the tab's accessibility node.
                    Box(Modifier.size(0.dp).clip(RectangleShape)) {
                        label()
                    }
                }
            }
        }
    }
}
