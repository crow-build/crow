package crow.lens

import crow.runtime.LocalAppHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Collapsible
import crow.ui.Column
import crow.ui.ContinuousCornerShape
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.PaddingValues
import crow.ui.Row
import crow.ui.ScaffoldBase
import crow.ui.ScrollBehavior
import crow.ui.ScrollEdge
import crow.ui.SheetBase
import crow.ui.SheetDetent
import crow.ui.SheetScrim
import crow.ui.SheetState
import crow.ui.Text
import crow.ui.WindowInsetsType
import crow.ui.align
import crow.ui.background
import crow.ui.clipInsets
import crow.ui.collapsible
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.navigationBarsPadding
import crow.ui.offset
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.routeSheetState
import crow.ui.scrollEdgeEffect
import crow.ui.semantics
import crow.ui.size
import crow.ui.statusBarsPadding
import crow.ui.weight
import crow.ui.widthIn

/**
 * A screen in Lens: [content] under a [topBar] (a [NavigationBar]) and over a [bottomBar] (a
 * [TabBar]), on the grouped background. Bars connect to the content's scrolling with no wiring (the
 * large title collapses, the bar's glass fades in); pad the scrollable by `padding` so it starts
 * below the bars and scrolls under them.
 */
@Ui
public fun LensScaffold(
    @Once modifier: Modifier = Modifier,
    topBar: @Ui () -> Unit = {},
    bottomBar: @Ui () -> Unit = {},
    content: @Ui (padding: PaddingValues) -> Unit,
) {
    ScaffoldBase(
        modifier.fillMaxSize().background(Lens.colors.groupedBackground),
        topBar = topBar,
        bottomBar = bottomBar,
        content = content,
    )
}

/**
 * Collapsible Lens navigation bar: a large [title] beneath floating glass [leading] and [trailing]
 * toolbar buttons that collapses into a compact centered title as content scrolls under it while a
 * soft scroll-edge blur dissolves scrolled content at the top edge. With [largeTitle] off it starts
 * compact. All scroll motion runs strictly in the hardware layer phase.
 */
@Ui
public fun NavigationBar(
    title: String,
    @Once modifier: Modifier = Modifier,
    @Once largeTitle: Boolean = true,
    @Once leading: (@Ui () -> Unit)? = null,
    @Once trailing: (@Ui () -> Unit)? = null,
    @Once scrollBehavior: ScrollBehavior = Collapsible(),
) {
    val b = scrollBehavior
    var barHeight by signal(0)
    val density = displayDensity()
    // Read at draw time, outside this tree's theme scope: captured now (its colors stay live).
    val colors = Lens.colors
    Box(
        modifier
            .fillMaxWidth()
            .collapsible(b, minHeight = 52.dp, keepInsets = WindowInsetsType.StatusBars)
    ) {
        // Soft scroll-edge dissolve faded in as content passes beneath the bar.
        Box(
            Modifier.fillMaxWidth()
                .height {
                    (barHeight / density - if (largeTitle) 52f else 0f).coerceAtLeast(0f).dp
                } // the collapsed bar: the large title row is clipped away
                .scrollEdgeEffect(ScrollEdge.Top) { colors.groupedBackground }
                .graphicsLayer {
                    alpha = if (largeTitle) b.collapsedFraction else if (b.contentUnder) 1f else 0f
                }
        )
        Column(
            Modifier.fillMaxWidth().statusBarsPadding().onSizeChanged { _, h -> barHeight = h }
        ) {
            Row(
                Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) { if (leading != null) Toolbar { leading() } }
                // The small title: fades in as the large one is about to leave; hidden from
                // TalkBack while faded out.
                Text(
                    title,
                    style = Lens.typography.headline,
                    modifier =
                        Modifier.semantics { hidden { largeTitle && b.collapsedFraction <= 0.6f } }
                            .graphicsLayer {
                                alpha =
                                    if (largeTitle)
                                        ((b.collapsedFraction - 0.6f) / 0.4f).coerceIn(0f, 1f)
                                    else 1f
                            },
                )
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    if (trailing != null) Toolbar { trailing() }
                }
            }
            if (largeTitle) {
                // The large title rides up with the bar's edge, cut under the top row, fading;
                // hidden from TalkBack once collapsed.
                Box(
                    Modifier.fillMaxWidth()
                        .height(52.dp)
                        .padding(horizontal = 16.dp)
                        .semantics { hidden { b.collapsedFraction > 0.6f } }
                        .offset { Offset(0f, -b.offset) }
                        .clipInsets { top = b.offset }
                        .graphicsLayer { alpha = 1f - b.collapsedFraction },
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(title, style = Lens.typography.largeTitle)
                }
            }
        }
    }
}

private val SheetMaxWidth = 640.dp

/** How far a sheet stays from the window's edges. */
private val SheetInset = 8.dp

/**
 * How solid the sheet's card is at [expansion]: opaque a little before the top, because glass that
 * covers the whole screen is what the GPU can least afford and the eye can least see.
 */
internal fun solid(expansion: Float): Float = (expansion / 0.6f).coerceIn(0f, 1f)

/**
 * Tactile Lens bottom sheet: a floating frosted Liquid Glass card inset from the window's edges, a
 * whole one with all four corners (concentric with the display's) at every detent, with a centered
 * grabber. It turns smoothly into a solid surface at full expansion. Built strictly on core's
 * headless [SheetBase] (drag physics, detents, nested scroll handoff, predictive back, and scrim
 * dismissal).
 *
 * [content] stops above the navigation bar. With [edgeToEdge] it reaches the panel's bottom edge
 * instead, for a list that scrolls under the bar: give that list
 * `windowInsets().asPaddingValues(WindowInsetsType.NavigationBars)` as its content padding, so its
 * last row can still be scrolled clear of it.
 *
 * In a wide window the panel is centered, 640 dp at most.
 */
@Ui
public fun Sheet(
    @Once state: SheetState,
    @Once onDismissRequest: () -> Unit = { state.hide() },
    @Once showGrabber: Boolean = true,
    @Once edgeToEdge: Boolean = false,
    @Once content: @Ui () -> Unit,
) {
    val shape = ContinuousCornerShape(LensRadius.sheet)
    val density = displayDensity()
    val corners = LocalAppHost.current?.config?.displayCorners
    // Concentric with the display where that has rounder corners than the sheet's own.
    val radius = derived {
        val display = corners?.value?.let { maxOf(it.bottomStart, it.bottomEnd) } ?: 0f
        maxOf(
            LensRadius.sheet.value,
            LensRadius.concentric((display / density).dp, SheetInset).value,
        ) * density
    }
    SheetBase(
        state,
        onDismissRequest,
        Modifier.align(Alignment.TopCenter).widthIn(max = SheetMaxWidth),
        // The glass already sets the sheet apart; on a dark page a light dim would not show.
        scrim = { SheetScrim(state, if (Lens.colors.dark) 0x52000000 else 0x33000000) },
    ) {
        Box(
            Modifier.fillMaxSize()
                .padding(start = SheetInset, end = SheetInset, bottom = SheetInset)
        ) {
            val height = signal(0)
            // Liquid Glass at partial detents (sibling outside the content clip so its drop shadow
            // isn't clipped). The card turns solid over it; once it has, the glass shuts off. It
            // doesn't fade itself: the page would show sharp through two half-clear layers.
            Box(
                Modifier.fillMaxSize()
                    .onSizeChanged { _, h -> height.value = h }
                    .glass(
                        { if (Lens.colors.dark) LensGlass.PanelDark else LensGlass.Panel },
                        shape,
                        morph = {
                            // A whole card at any height, not one cut off by the window's edge.
                            val full = height.value.toFloat()
                            val cut = state.overhang
                            if (full > cut) {
                                scaleY = (full - cut) / full
                                translationY = -cut / 2f
                            }
                            cornerRadius = radius.value
                        },
                    )
                    .graphicsLayer { alpha = if (solid(state.expansion) < 1f) 1f else 0f }
            )
            // Clipped to its shape (content scrolls under the rounded edges, not past them).
            Box(
                Modifier.fillMaxSize().clipInsets {
                    bottom = state.overhang
                    cornerRadius = radius.value
                }
            ) {
                // Solid as it nears the top: glass at partial heights, a card when full.
                Box(
                    Modifier.fillMaxSize()
                        .background(Lens.colors.secondaryGroupedBackground)
                        .graphicsLayer { alpha = solid(state.expansion) }
                )
                Column(Modifier.fillMaxSize()) {
                    if (showGrabber) {
                        Box(
                            Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            Box(
                                Modifier.size(36.dp, 5.dp)
                                    .background(
                                        Lens.colors.tertiaryLabel,
                                        LensShape.Capsule,
                                    )
                            )
                        }
                    }
                    // The content gets the rest of the panel (bounded, so a list inside can
                    // scroll).
                    val body = Modifier.fillMaxWidth().weight(1f)
                    Box(if (edgeToEdge) body else body.navigationBarsPadding()) {
                        LocalContentColor(derived { Lens.colors.label }) { content() }
                    }
                }
            }
        }
    }
}

/**
 * Presents a `Presentation.Sheet` route in `RouterHost` as a tactile Lens [Sheet], synced with the
 * enclosing route entry via [routeSheetState].
 *
 * Dismissing by drag, scrim tap, Escape, or back finishes only this sheet entry; popping the route
 * programmatically (`router.back()`, `router.dismiss()`, or a route guard) animates the sheet down
 * before disposing the entry.
 */
@Ui
public fun LensSheetPresenter(
    @Once detents: List<SheetDetent> = listOf(SheetDetent.Medium, SheetDetent.Large),
    @Once dismissible: Boolean = true,
    @Once showGrabber: Boolean = true,
    @Once content: @Ui () -> Unit,
) {
    val state = routeSheetState(detents, dismissible)
    Sheet(
        state = state,
        onDismissRequest = { state.hide() },
        showGrabber = showGrabber,
        content = content,
    )
}
