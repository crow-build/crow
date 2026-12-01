package crow.material3

import crow.runtime.Once
import crow.runtime.Ui
import crow.style.Style
import crow.style.contentColor
import crow.style.style
import crow.ui.FabPosition
import crow.ui.LocalContentColor
import crow.ui.LocalScrollCoordinator
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.ScaffoldBase
import crow.ui.ScrollCoordinator
import crow.ui.ScrollDirection

/** Material 3's scaffold tokens: the screen's background and content color. */
public object ScaffoldDefaults {
    /** `background` behind everything, `onBackground` for content. */
    public val Container: Style = style {
        background { MaterialTheme.colorScheme.background }
        contentColor { MaterialTheme.colorScheme.onBackground }
    }
}

/**
 * A Material 3 screen frame (Compose's `Scaffold`) built over headless [ScaffoldBase]: provides
 * [LocalContentColor] from [style] and [LocalScrollCoordinator] from [coordinator], lays out bars
 * that consume their own insets, pads [content] by the remaining area, floats the FAB and snackbar
 * host above the bottom bar and IME, and connects bar scroll behaviors to scrollable content with
 * no manual wiring:
 * ```kotlin
 * val bar = Collapsible()
 * Scaffold(
 *     topBar = { LargeTopAppBar(title = { Text("Inbox") }, scrollBehavior = bar) },
 *     bottomBar = { NavigationBar(scrollBehavior = Floating()) { … } },
 *     floatingActionButton = {
 *         ExtendedFloatingActionButton(
 *             text = { Text("Compose") },
 *             icon = { Icon(…) },
 *             onClick = { … },
 *             expanded = expandedByScroll(),
 *         )
 *     },
 * ) { padding -> LazyColumn(mail, contentPadding = padding) { … } }
 * ```
 *
 * @param modifier Modifier applied to the scaffold container (`@Once`).
 * @param topBar Optional top app bar slot.
 * @param bottomBar Optional bottom navigation or app bar slot.
 * @param floatingActionButton Optional floating action button slot.
 * @param fabPosition Horizontal placement of [floatingActionButton] (`@Once`).
 * @param snackbarHost Optional [SnackbarHost] slot floated above [bottomBar] and the keyboard.
 * @param style Container background and content color style; defaults to
 *   [ScaffoldDefaults.Container] (`@Once`).
 * @param coordinator [ScrollCoordinator] connecting scrollable content with collapsible bars
 *   (`@Once`).
 * @param content Main screen body receiving [PaddingValues] that clear the bars and system insets.
 */
@Ui
public fun Scaffold(
    @Once modifier: Modifier = Modifier,
    topBar: @Ui () -> Unit = {},
    bottomBar: @Ui () -> Unit = {},
    floatingActionButton: @Ui () -> Unit = {},
    @Once fabPosition: FabPosition = FabPosition.End,
    snackbarHost: @Ui () -> Unit = {},
    @Once style: Style = ScaffoldDefaults.Container,
    @Once coordinator: ScrollCoordinator = ScrollCoordinator(),
    content: @Ui (padding: PaddingValues) -> Unit,
) {
    LocalContentColor(style.contentColor(null)) {
        ScaffoldBase(
            modifier.style(style),
            topBar,
            bottomBar,
            floatingActionButton,
            fabPosition,
            snackbarHost,
            coordinator,
            content,
        )
    }
}

/**
 * Whether chrome that shrinks while reading (an extended FAB's label) should show expanded now: at
 * the content's start or while it scrolls back, read from the enclosing scaffold's coordinator
 * (true outside one). Tracked: `expanded = expandedByScroll()`.
 */
public fun expandedByScroll(): Boolean {
    val c = LocalScrollCoordinator.current ?: return true
    return c.isAtStart || c.scrollDirection != ScrollDirection.TowardEnd
}
