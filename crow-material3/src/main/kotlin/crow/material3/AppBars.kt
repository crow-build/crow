package crow.material3

import crow.runtime.Once
import crow.runtime.Ui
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
import crow.ui.Offset
import crow.ui.Row
import crow.ui.ScrollBehavior
import crow.ui.TextStyle
import crow.ui.WindowInsetsType
import crow.ui.clipInsets
import crow.ui.collapsible
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.offset
import crow.ui.padding
import crow.ui.semantics
import crow.ui.statusBarsPadding
import crow.ui.weight

/**
 * Material 3's top app bar tokens and styles. Customize by combining
 * (`TopAppBarDefaults.Container + style { … }`), never by copying.
 */
public object TopAppBarDefaults {
    /** Height of a standard or center-aligned top app bar (Material 3 spec: 64 dp). */
    public val TopAppBarExpandedHeight: Dp = 64.dp

    /**
     * Height of an expanded medium top app bar (112 dp); it collapses to [TopAppBarExpandedHeight].
     */
    public val MediumAppBarExpandedHeight: Dp = 112.dp

    /**
     * Height of an expanded large top app bar (152 dp); it collapses to [TopAppBarExpandedHeight].
     */
    public val LargeAppBarExpandedHeight: Dp = 152.dp

    /**
     * Expanded title typography for [LargeTopAppBar] (`28 sp` Normal, matching `headlineMedium`).
     */
    public val LargeTitle: TextStyle = TextStyle(fontSizeSp = 28f)

    /**
     * Container background (`surface`) and default content color (`onSurface`) for a static top app
     * bar.
     */
    public val Container: Style = style {
        background { MaterialTheme.colorScheme.surface }
        contentColor { MaterialTheme.colorScheme.onSurface }
    }

    /** Content color for trailing action icons (`onSurfaceVariant`). */
    public val ActionContent: Style = style {
        contentColor { MaterialTheme.colorScheme.onSurfaceVariant }
    }

    /**
     * [Container] that turns `surfaceContainer` while content is scrolled under the bar (Material's
     * scrolled container color), read from [behavior].
     */
    public fun scrolledContainer(behavior: ScrollBehavior): Style =
        Container +
            style {
                background {
                    if (behavior.contentUnder) MaterialTheme.colorScheme.surfaceContainer
                    else MaterialTheme.colorScheme.surface
                }
            }
}

/** The bar's outer box: its background behind the status bar, and its scroll behavior. */
private fun barModifier(
    modifier: Modifier,
    style: Style,
    statusBarInsets: Boolean,
    behavior: ScrollBehavior?,
    minHeight: Dp,
): Modifier {
    val styled =
        modifier
            .fillMaxWidth()
            .style(
                if (behavior != null && style === TopAppBarDefaults.Container)
                    TopAppBarDefaults.scrolledContainer(behavior)
                else style
            )
    val padded = if (statusBarInsets) styled.statusBarsPadding() else styled
    return if (behavior == null) padded
    else
        padded.collapsible(
            behavior,
            minHeight = minHeight,
            keepInsets = if (statusBarInsets) WindowInsetsType.StatusBars else null,
        )
}

/**
 * The 64 dp row of a single-row bar: when the bar hides it slides up under the status bar strip
 * (moved and cut in the layer phase), as Material's small bars do.
 */
private fun slidingRow(behavior: ScrollBehavior?, floatOnly: Boolean = false): Modifier {
    val row = Modifier.fillMaxWidth().height(TopAppBarDefaults.TopAppBarExpandedHeight)
    if (behavior == null) return row
    // A two-row bar's top row stays while the bar collapses and slides only when it floats away.
    val by = { if (floatOnly) behavior.floatOffset else behavior.offset }
    return row.offset { Offset(0f, -by()) }.clipInsets { top = by() }
}

/**
 * A Material 3 small top app bar (Compose's `TopAppBar`): leading [navigationIcon], start-aligned
 * [title] in `titleLarge`, and trailing [actions] tinted with [TopAppBarDefaults.ActionContent]
 * (`onSurfaceVariant`).
 *
 * With a [scrollBehavior] it reacts to the content scrolling under it in a [Scaffold] (or any
 * coordinated region), with no extra wiring: [crow.ui.Floating] hides it toward the end and brings
 * it back on any scroll back, [crow.ui.ScrollAway] only at the start, [crow.ui.Pinned] keeps it
 * visible. When [style] is the default [TopAppBarDefaults.Container], its background automatically
 * switches to `surfaceContainer` while content is scrolled under it (for custom styles, combine
 * with [TopAppBarDefaults.scrolledContainer]).
 *
 * When [statusBarInsets] is `true` (the default), status-bar padding is applied on an outer box
 * carrying the bar's background so the background extends behind the status bar while the bar
 * content stays a full 64 dp tall below it (and the strip stays when the bar hides). Pass
 * `statusBarInsets = false` when embedding a preview inside a container that already accounts for
 * system bars.
 *
 * @param title Primary title slot styled with `MaterialTheme.typography.titleLarge`.
 * @param modifier Modifier applied to the outer bar container (`@Once`).
 * @param navigationIcon Optional leading icon slot (typically an [IconButton]).
 * @param actions Optional trailing action slots laid out in a `Row` with 4 dp spacing.
 * @param style Container and content style; defaults to [TopAppBarDefaults.Container] (`@Once`).
 * @param statusBarInsets Whether to apply status-bar top inset padding inside the background
 *   (`@Once`).
 * @param scrollBehavior Optional [ScrollBehavior] coordinating collapse/float and scrolled tint
 *   (`@Once`).
 */
@Ui
public fun TopAppBar(
    title: @Ui () -> Unit,
    @Once modifier: Modifier = Modifier,
    navigationIcon: @Ui () -> Unit = {},
    actions: @Ui () -> Unit = {},
    @Once style: Style = TopAppBarDefaults.Container,
    @Once statusBarInsets: Boolean = true,
    @Once scrollBehavior: ScrollBehavior? = null,
) {
    val contentColor = style.contentColor(null)
    val actionColor = TopAppBarDefaults.ActionContent.contentColor(null)
    Box(barModifier(modifier, style, statusBarInsets, scrollBehavior, 0.dp)) {
        LocalContentColor(contentColor) {
            Row(
                slidingRow(scrollBehavior).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box { navigationIcon() }
                Box(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    LocalTextStyle(MaterialTheme.typography.titleLarge) { title() }
                }
                LocalContentColor(actionColor) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        actions()
                    }
                }
            }
        }
    }
}

/**
 * A Material 3 center-aligned top app bar (Compose's `CenterAlignedTopAppBar`): [title] stays
 * centered across the full bar width regardless of whether [navigationIcon] or [actions] are
 * present.
 *
 * Status-bar insets, [style], and [scrollBehavior] behave as in [TopAppBar].
 *
 * @param title Primary title slot centered across the bar and styled with `titleLarge`.
 * @param modifier Modifier applied to the outer bar container (`@Once`).
 * @param navigationIcon Optional leading icon slot.
 * @param actions Optional trailing action slots.
 * @param style Container and content style; defaults to [TopAppBarDefaults.Container] (`@Once`).
 * @param statusBarInsets Whether to apply status-bar top inset padding (`@Once`).
 * @param scrollBehavior Optional [ScrollBehavior] (`@Once`).
 */
@Ui
public fun CenterAlignedTopAppBar(
    title: @Ui () -> Unit,
    @Once modifier: Modifier = Modifier,
    navigationIcon: @Ui () -> Unit = {},
    actions: @Ui () -> Unit = {},
    @Once style: Style = TopAppBarDefaults.Container,
    @Once statusBarInsets: Boolean = true,
    @Once scrollBehavior: ScrollBehavior? = null,
) {
    val contentColor = style.contentColor(null)
    val actionColor = TopAppBarDefaults.ActionContent.contentColor(null)
    Box(barModifier(modifier, style, statusBarInsets, scrollBehavior, 0.dp)) {
        LocalContentColor(contentColor) {
            Box(slidingRow(scrollBehavior).padding(horizontal = 4.dp)) {
                // Title sits on its own full-width centered layer so asymmetric leading/trailing
                // controls never shift it off center; controls sit above it so they receive taps.
                Box(
                    Modifier.fillMaxSize().padding(horizontal = 56.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    LocalTextStyle(MaterialTheme.typography.titleLarge) { title() }
                }
                Row(
                    Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box { navigationIcon() }
                    LocalContentColor(actionColor) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            actions()
                        }
                    }
                }
            }
        }
    }
}

/**
 * A Material 3 medium top app bar (Compose's `MediumTopAppBar`): a 64 dp row of [navigationIcon]
 * and [actions] over a second row with the [title] in `headlineSmall`, 112 dp tall in all.
 *
 * With a [scrollBehavior] (usually [crow.ui.Collapsible] or [crow.ui.FloatingCollapsible]) it
 * collapses to 64 dp as the content scrolls under it: the expanded title rises with the bar's edge
 * and fades, while a collapsed `titleLarge` copy fades into the top row past halfway. Everything
 * moves in the layer phase so scrolling triggers zero re-layouts. Because [title] is mounted in
 * both the collapsed and expanded rows, keep it lightweight and stateless.
 *
 * @param title Title slot rendered in both the collapsed (`titleLarge`) and expanded
 *   (`headlineSmall`) rows.
 * @param modifier Modifier applied to the outer bar container (`@Once`).
 * @param navigationIcon Optional leading icon slot.
 * @param actions Optional trailing action slots.
 * @param style Container and content style; defaults to [TopAppBarDefaults.Container] (`@Once`).
 * @param statusBarInsets Whether to apply status-bar top inset padding (`@Once`).
 * @param scrollBehavior Optional [ScrollBehavior] (`@Once`).
 */
@Ui
public fun MediumTopAppBar(
    title: @Ui () -> Unit,
    @Once modifier: Modifier = Modifier,
    navigationIcon: @Ui () -> Unit = {},
    actions: @Ui () -> Unit = {},
    @Once style: Style = TopAppBarDefaults.Container,
    @Once statusBarInsets: Boolean = true,
    @Once scrollBehavior: ScrollBehavior? = null,
) {
    TwoRowsTopAppBar(
        title,
        modifier,
        navigationIcon,
        actions,
        style,
        statusBarInsets,
        scrollBehavior,
        expandedHeight = TopAppBarDefaults.MediumAppBarExpandedHeight,
        titleBottomPadding = 24.dp,
        large = false,
    )
}

/**
 * A Material 3 large top app bar (Compose's `LargeTopAppBar`): like [MediumTopAppBar], with an
 * expanded height of 152 dp ([TopAppBarDefaults.LargeAppBarExpandedHeight]) and a 28 sp expanded
 * title ([TopAppBarDefaults.LargeTitle]).
 *
 * @param title Title slot rendered in both the collapsed (`titleLarge`) and expanded rows.
 * @param modifier Modifier applied to the outer bar container (`@Once`).
 * @param navigationIcon Optional leading icon slot.
 * @param actions Optional trailing action slots.
 * @param style Container and content style; defaults to [TopAppBarDefaults.Container] (`@Once`).
 * @param statusBarInsets Whether to apply status-bar top inset padding (`@Once`).
 * @param scrollBehavior Optional [ScrollBehavior] (`@Once`).
 */
@Ui
public fun LargeTopAppBar(
    title: @Ui () -> Unit,
    @Once modifier: Modifier = Modifier,
    navigationIcon: @Ui () -> Unit = {},
    actions: @Ui () -> Unit = {},
    @Once style: Style = TopAppBarDefaults.Container,
    @Once statusBarInsets: Boolean = true,
    @Once scrollBehavior: ScrollBehavior? = null,
) {
    TwoRowsTopAppBar(
        title,
        modifier,
        navigationIcon,
        actions,
        style,
        statusBarInsets,
        scrollBehavior,
        expandedHeight = TopAppBarDefaults.LargeAppBarExpandedHeight,
        titleBottomPadding = 28.dp,
        large = true,
    )
}

@Ui
private fun TwoRowsTopAppBar(
    title: @Ui () -> Unit,
    @Once modifier: Modifier,
    navigationIcon: @Ui () -> Unit,
    actions: @Ui () -> Unit,
    @Once style: Style,
    @Once statusBarInsets: Boolean,
    @Once scrollBehavior: ScrollBehavior?,
    @Once expandedHeight: Dp,
    @Once titleBottomPadding: Dp,
    @Once large: Boolean,
) {
    val contentColor = style.contentColor(null)
    val actionColor = TopAppBarDefaults.ActionContent.contentColor(null)
    val b = scrollBehavior
    val collapsed = TopAppBarDefaults.TopAppBarExpandedHeight
    Box(barModifier(modifier, style, statusBarInsets, b, collapsed)) {
        LocalContentColor(contentColor) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    slidingRow(b, floatOnly = true).padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box { navigationIcon() }
                    // The collapsed title: fades in over the second half of the collapse; hidden
                    // from TalkBack while faded out.
                    Box(
                        Modifier.weight(1f)
                            .padding(horizontal = 12.dp)
                            .semantics { hidden { b == null || b.collapsedFraction <= 0.5f } }
                            .graphicsLayer {
                                alpha =
                                    if (b == null) 0f
                                    else ((b.collapsedFraction - 0.5f) * 2f).coerceIn(0f, 1f)
                            }
                    ) {
                        LocalTextStyle(MaterialTheme.typography.titleLarge) { title() }
                    }
                    LocalContentColor(actionColor) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            actions()
                        }
                    }
                }
                // The expanded title rises with the bar's edge, is cut under the top row, and
                // fades; hidden from TalkBack once collapsed past halfway.
                val lower =
                    Modifier.fillMaxWidth()
                        .height(Dp(expandedHeight.value - collapsed.value))
                        .padding(start = 16.dp, end = 16.dp, bottom = titleBottomPadding)
                        .semantics { hidden { b != null && b.collapsedFraction > 0.5f } }
                Column(
                    if (b == null) lower
                    else
                        lower
                            .offset { Offset(0f, -b.offset) }
                            .clipInsets { top = b.offset }
                            .graphicsLayer { alpha = 1f - b.collapsedFraction }
                ) {
                    Box(Modifier.weight(1f))
                    LocalTextStyle(
                        if (large) MaterialTheme.typography.headlineMedium
                        else MaterialTheme.typography.headlineSmall
                    ) {
                        title()
                    }
                }
            }
        }
    }
}
