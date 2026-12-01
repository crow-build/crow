package crow.material3

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.derived
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Unspecified
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.weight
import crow.ui.windowSize

/**
 * Material 3 canonical window width size classes (breakpoints at 600 dp and 840 dp).
 *
 * Used with [NavigationSuiteScaffoldDefaults.calculateFromSizeClass] and
 * [NavigationSuiteScaffoldDefaults.calculateLayoutType] to pick adaptive navigation chrome
 * ([Compact] → bar, [Medium] → rail, [Expanded] → permanent drawer).
 */
public enum class WindowWidthSizeClass {
    /** Phones in portrait (`width < 600.dp`). */
    Compact,

    /** Tablets in portrait and unfolded foldables (`600.dp <= width < 840.dp`). */
    Medium,

    /** Tablets in landscape and wide Android windows (`width >= 840.dp`). */
    Expanded;

    /** Material 3 canonical width breakpoints and width-to-class factory. */
    public companion object {
        /** Upper bound (exclusive) of [Compact] width class (600 dp). */
        public val CompactMaxWidth: Dp = 600.dp

        /** Upper bound (exclusive) of [Medium] width class (840 dp). */
        public val MediumMaxWidth: Dp = 840.dp

        /** Classifies [width] into its Material 3 [WindowWidthSizeClass]. */
        public fun fromWidth(width: Dp): WindowWidthSizeClass =
            when {
                width.value < CompactMaxWidth.value -> Compact
                width.value < MediumMaxWidth.value -> Medium
                else -> Expanded
            }
    }
}

/** Which navigation chrome [NavigationSuiteScaffold] displays alongside its screen content. */
public enum class NavigationSuiteType {
    /** Bottom [NavigationBar], used on compact windows (`< 600.dp`). */
    NavigationBar,

    /** Side [NavigationRail], used on medium windows (`600.dp..<840.dp`). */
    NavigationRail,

    /** Permanent side [PermanentDrawerSheet], used on expanded windows (`>= 840.dp`). */
    NavigationDrawer,

    /** No navigation chrome; content fills the entire scaffold. */
    None,
}

/** Default tokens and window-size-class mapping helpers for [NavigationSuiteScaffold]. */
public object NavigationSuiteScaffoldDefaults {
    /** Default container color behind the scaffold (`background`). Read inside a tracked scope. */
    public val containerColor: Int
        get() = MaterialTheme.colorScheme.background

    /** Default content color (`onBackground`). Read inside a tracked scope. */
    public val contentColor: Int
        get() = MaterialTheme.colorScheme.onBackground

    /** Maps a [WindowWidthSizeClass] to its Material 3 adaptive [NavigationSuiteType]. */
    public fun calculateFromSizeClass(widthSizeClass: WindowWidthSizeClass): NavigationSuiteType =
        when (widthSizeClass) {
            WindowWidthSizeClass.Compact -> NavigationSuiteType.NavigationBar
            WindowWidthSizeClass.Medium -> NavigationSuiteType.NavigationRail
            WindowWidthSizeClass.Expanded -> NavigationSuiteType.NavigationDrawer
        }

    /**
     * Maps a window's width in dp to its Material 3 [NavigationSuiteType]: `< 600.dp` →
     * [NavigationSuiteType.NavigationBar], `< 840.dp` → [NavigationSuiteType.NavigationRail], `>=
     * 840.dp` → [NavigationSuiteType.NavigationDrawer].
     */
    public fun calculateLayoutType(windowWidth: Dp): NavigationSuiteType =
        calculateFromSizeClass(WindowWidthSizeClass.fromWidth(windowWidth))
}

/**
 * Receiver scope for declaring destinations in [NavigationSuiteScaffold].
 *
 * Each [item] call emits a [NavigationBarItem], [NavigationRailItem], or [NavigationDrawerItem]
 * directly for the active `layoutType`, so `selected` and `enabled` stay fine-grained live props
 * without storing UI lambdas in intermediate data structures.
 */
public class NavigationSuiteScope
internal constructor(internal val layoutType: NavigationSuiteType) {
    /**
     * Declares one adaptive navigation destination. Renders as a [NavigationBarItem],
     * [NavigationRailItem], or [NavigationDrawerItem] depending on the enclosing
     * [NavigationSuiteScaffold]'s active `layoutType` (or emits nothing for
     * [NavigationSuiteType.None]).
     *
     * When [badge] is supplied, bar and rail items wrap [icon] in a [BadgedBox], while drawer items
     * place [badge] in the trailing slot. [alwaysShowLabel] applies to bar and rail items (drawer
     * items always show their label).
     *
     * @param selected Whether this destination is active (live).
     * @param onClick Invoked when the destination is clicked (`@Once`).
     * @param icon Destination icon slot.
     * @param modifier Modifier applied to the emitted navigation item (`@Once`).
     * @param enabled Whether the destination accepts input (live).
     * @param label Optional text label slot (`@Once`).
     * @param alwaysShowLabel Whether to show [label] on unselected bar/rail items (`@Once`).
     * @param badge Optional [Badge] slot (`@Once`).
     */
    @Ui
    public fun item(
        selected: Boolean,
        @Once onClick: () -> Unit,
        icon: @Ui () -> Unit,
        @Once modifier: Modifier = Modifier,
        enabled: Boolean = true,
        @Once label: (@Ui () -> Unit)? = null,
        @Once alwaysShowLabel: Boolean = true,
        @Once badge: (@Ui () -> Unit)? = null,
    ) {
        when (layoutType) {
            NavigationSuiteType.NavigationBar -> {
                NavigationBarItem(
                    selected = selected,
                    onClick = onClick,
                    icon = {
                        if (badge != null) {
                            BadgedBox(badge = badge) { icon() }
                        } else {
                            icon()
                        }
                    },
                    modifier = modifier,
                    enabled = enabled,
                    label = { if (label != null) label() },
                    alwaysShowLabel = alwaysShowLabel,
                )
            }
            NavigationSuiteType.NavigationRail -> {
                NavigationRailItem(
                    selected = selected,
                    onClick = onClick,
                    icon = {
                        if (badge != null) {
                            BadgedBox(badge = badge) { icon() }
                        } else {
                            icon()
                        }
                    },
                    modifier = modifier,
                    enabled = enabled,
                    label = label,
                    alwaysShowLabel = alwaysShowLabel,
                )
            }
            NavigationSuiteType.NavigationDrawer -> {
                NavigationDrawerItem(
                    label = { if (label != null) label() },
                    selected = selected,
                    onClick = onClick,
                    modifier = modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
                    icon = icon,
                    badge = badge,
                    enabled = enabled,
                )
            }
            NavigationSuiteType.None -> Unit
        }
    }
}

/**
 * Material 3's adaptive navigation scaffold (Compose's `NavigationSuiteScaffold`): renders one set
 * of [navigationSuiteItems] as a bottom [NavigationBar], a side [NavigationRail], or a permanent
 * side [PermanentDrawerSheet] according to [layoutType], switching chrome live when the window
 * resizes or [layoutType] changes while keeping [content] mounted in place so screen state survives
 * resizes.
 *
 * When [layoutType] is `null` (the default), the layout is derived live from [windowSize]'s `width`
 * via [NavigationSuiteScaffoldDefaults.calculateLayoutType] (`< 600 dp` → bar, `600..<840 dp` →
 * rail, `>= 840 dp` → permanent drawer). Pass an explicit [NavigationSuiteType] to override the
 * adaptive choice.
 *
 * ```kotlin
 * var current by signal(0)
 * NavigationSuiteScaffold(
 *     navigationSuiteItems = {
 *         item(selected = current == 0, onClick = { current = 0 }, icon = { Text("⌂") }, label = { Text("Home") })
 *         item(selected = current == 1, onClick = { current = 1 }, icon = { Text("★") }, label = { Text("Saved") })
 *     },
 * ) {
 *     // Screen content (stays mounted across window resizes)
 * }
 * ```
 *
 * @param navigationSuiteItems Receiver block declaring destinations via [NavigationSuiteScope.item]
 *   (`@Once`).
 * @param layoutType Explicit chrome override, or `null` to adapt live to [windowSize] (live).
 * @param modifier Modifier applied to the outer [Surface] (`@Once`).
 * @param containerColor Background ARGB color, or [Unspecified] for `background` (live).
 * @param contentColor Foreground ARGB color provided via [crow.ui.LocalContentColor], or
 *   [Unspecified] to derive from [containerColor] / `onBackground` (live).
 * @param windowInsets Whether the active navigation chrome applies system-bar insets (`@Once`).
 * @param content Main screen content, kept mounted across chrome transitions (`@Once`).
 */
@Ui
public fun NavigationSuiteScaffold(
    @Once navigationSuiteItems: @Ui NavigationSuiteScope.() -> Unit,
    layoutType: NavigationSuiteType? = null,
    @Once modifier: Modifier = Modifier,
    containerColor: Int = Unspecified,
    contentColor: Int = Unspecified,
    @Once windowInsets: Boolean = true,
    @Once content: @Ui () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val winSize = windowSize()
    val effectiveLayoutType: Read<NavigationSuiteType> = derived {
        layoutType ?: NavigationSuiteScaffoldDefaults.calculateLayoutType(winSize.width)
    }
    val resolvedBg: Read<Int> = derived {
        if (containerColor == Unspecified) scheme.background else containerColor
    }
    val resolvedContent: Read<Int> = derived {
        if (contentColor != Unspecified) {
            contentColor
        } else if (containerColor != Unspecified) {
            val matched = scheme.contentColorFor(containerColor)
            if (matched != Unspecified) matched else scheme.onBackground
        } else {
            scheme.onBackground
        }
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = resolvedBg.value,
        contentColor = resolvedContent.value,
    ) {
        // Keeping content outside the conditional chrome branches preserves content's owner and
        // local state when layoutType switches live between bar, rail, drawer, and none.
        Row(Modifier.fillMaxSize()) {
            if (effectiveLayoutType.value == NavigationSuiteType.NavigationRail) {
                NavigationRail(windowInsets = windowInsets) {
                    val scope = NavigationSuiteScope(NavigationSuiteType.NavigationRail)
                    scope.navigationSuiteItems()
                }
            } else if (effectiveLayoutType.value == NavigationSuiteType.NavigationDrawer) {
                PermanentDrawerSheet(windowInsets = windowInsets) {
                    val scope = NavigationSuiteScope(NavigationSuiteType.NavigationDrawer)
                    scope.navigationSuiteItems()
                }
            }
            Column(Modifier.weight(1f).fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    content()
                }
                if (effectiveLayoutType.value == NavigationSuiteType.NavigationBar) {
                    NavigationBar(navigationBarInsets = windowInsets) {
                        val scope = NavigationSuiteScope(NavigationSuiteType.NavigationBar)
                        scope.navigationSuiteItems()
                    }
                }
            }
        }
    }
}
