package crow.ui

import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Lane
import crow.signals.Read
import crow.signals.externalSignal
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Horizontal placement of the floating action button along the bottom of [ScaffoldBase]. */
public enum class FabPosition {
    /**
     * Aligned to the start (left) edge, inset by system bars, display cutout, and a 16 dp margin.
     */
    Start,

    /** Horizontally centered above the bottom bar / system navigation floor. */
    Center,

    /**
     * Aligned to the end (right) edge, inset by system bars, display cutout, and a 16 dp margin.
     */
    End,
}

private enum class ScaffoldSlot {
    Content,
    Top,
    Bottom,
    Fab,
    Snackbar,
}

/**
 * What a scaffold's content is padded by: the bars' full (expanded) sizes where there are bars, the
 * system bars and the display cutout where there aren't. Constant while bars collapse (they are
 * drawn over the content, which scrolls under them), so scrolling never re-lays out content.
 */
private class ScaffoldPadding(
    private val topHeight: Read<Int>,
    private val bottomHeight: Read<Int>,
    private val insets: WindowInsetsState,
    private val direction: Read<LayoutDirection>,
    private val density: Float,
) : PaddingValues {
    private fun dp(px: Int): Dp = Dp(px / density)

    // Insets are physical; start/end are logical, so in RTL start is the right-hand inset.
    private fun side(start: Boolean): Dp {
        val type = WindowInsetsType.SystemBars or WindowInsetsType.DisplayCutout
        val rtl = direction.value == LayoutDirection.Rtl
        return dp(if (start != rtl) insets.left(type) else insets.right(type))
    }

    override val start: Dp
        get() = side(start = true)

    override val end: Dp
        get() = side(start = false)

    override val top: Dp
        get() =
            dp(
                max(
                    topHeight.value,
                    insets.top(WindowInsetsType.SystemBars or WindowInsetsType.DisplayCutout),
                )
            )

    override val bottom: Dp
        get() = dp(max(bottomHeight.value, insets.bottom(WindowInsetsType.SystemBars)))
}

/**
 * Headless screen frame (RFC §9 & §13.1): arranges [topBar], [bottomBar], [floatingActionButton],
 * and [snackbarHost] around [content] without imposing visual styling (design systems provide
 * background colors and bar chrome).
 *
 * Key guarantees over a plain slot container:
 * - **Automatic inset and bar padding:** Bars are measured before [content] in the same layout pass
 *   so the reactive [PaddingValues] handed to [content] reflect the bars' full expanded heights (or
 *   system bars and display cutout where no bar is present). The FAB and snackbars float above the
 *   bottom bar and IME without altering [content]'s padding, so showing a snackbar triggers no
 *   content re-layout.
 * - **Built-in scroll coordination:** Provides [coordinator] via [LocalScrollCoordinator] (like
 *   [ScrollCoordination]), so bars using [Modifier.collapsible] follow the content's scrollable
 *   automatically and the FAB and snackbar host ride down with a hiding bottom bar in the layer
 *   phase (never below the navigation bar or IME).
 * - **Zero per-frame relayout while collapsing:** [content]'s padding stays constant as bars
 *   collapse over it; pass `padding` to a scrollable's `contentPadding` (for example,
 *   `LazyColumn(contentPadding = padding)`) so items start clear of the bars and scroll beneath
 *   them.
 *
 * [modifier], [fabPosition], and [coordinator] are `@Once` and read at mount. Must be called on the
 * UI thread inside a `@Ui` scope; reactive inset bindings clean up with the enclosing owner.
 */
@Ui
public fun ScaffoldBase(
    @Once modifier: Modifier = Modifier,
    topBar: @Ui () -> Unit = {},
    bottomBar: @Ui () -> Unit = {},
    floatingActionButton: @Ui () -> Unit = {},
    @Once fabPosition: FabPosition = FabPosition.End,
    snackbarHost: @Ui () -> Unit = {},
    @Once coordinator: ScrollCoordinator = ScrollCoordinator(),
    content: @Ui (padding: PaddingValues) -> Unit,
) {
    val insets = windowInsets()
    val direction = layoutDirection()
    val density = displayDensity()
    val topHeight = externalSignal(0, lane = Lane.Immediate)
    val bottomHeight = externalSignal(0, lane = Lane.Immediate)
    val padding = ScaffoldPadding(topHeight, bottomHeight, insets, direction, density)

    LocalScrollCoordinator(coordinator) {
        Layout(
            modifier = modifier.coordinatorRegion(coordinator),
            measurePolicy = { measurables, maxWidth, maxHeight ->
                var contentM: Measurable? = null
                var topM: Measurable? = null
                var bottomM: Measurable? = null
                var fabM: Measurable? = null
                var snackM: Measurable? = null
                for (i in 0 until measurables.size) {
                    val m = measurables[i]
                    when (m.layoutId) {
                        ScaffoldSlot.Content -> contentM = m
                        ScaffoldSlot.Top -> topM = m
                        ScaffoldSlot.Bottom -> bottomM = m
                        ScaffoldSlot.Fab -> fabM = m
                        ScaffoldSlot.Snackbar -> snackM = m
                    }
                }
                val topP = topM?.measure(maxWidth, maxHeight)
                val bottomP = bottomM?.measure(maxWidth, maxHeight)
                val topH = topP?.height ?: 0
                val bottomH = bottomP?.height ?: 0
                if (topHeight.peek() != topH) topHeight.value = topH
                if (bottomHeight.peek() != bottomH) bottomHeight.value = bottomH
                val fabP = fabM?.measure(maxWidth, maxHeight)
                val snackP = snackM?.measure(maxWidth, maxHeight)
                val contentP = contentM?.measure(maxWidth, maxHeight)

                val w =
                    if (maxWidth != UnboundedSize) {
                        maxWidth
                    } else {
                        maxOf(
                            contentP?.width ?: 0,
                            topP?.width ?: 0,
                            bottomP?.width ?: 0,
                            fabP?.width ?: 0,
                            snackP?.width ?: 0,
                        )
                    }
                val h =
                    if (maxHeight != UnboundedSize) {
                        maxHeight
                    } else {
                        maxOf(contentP?.height ?: 0, topH + bottomH)
                    }

                layout(w, h) {
                    contentP?.place(0, 0)
                    topP?.place(0, 0)
                    bottomP?.place(0, height - bottomP.height)
                    // Floating parts sit above the bottom bar, or above the navigation bar and the
                    // keyboard.
                    val floor =
                        max(
                            bottomH,
                            insets.bottom(WindowInsetsType.NavigationBars or WindowInsetsType.Ime),
                        )
                    val margin = 16.dp.roundToPx()
                    var above = floor
                    if (snackP != null) {
                        if (snackP.height > 0) {
                            snackP.place((width - snackP.width) / 2, height - floor - snackP.height)
                            above += snackP.height
                        } else {
                            snackP.place(0, height - floor)
                        }
                    }
                    if (fabP != null) {
                        // Start/End are logical: in RTL the start side is the right (insets stay
                        // physical).
                        val leftInset =
                            insets.left(
                                WindowInsetsType.SystemBars or WindowInsetsType.DisplayCutout
                            )
                        val rightInset =
                            insets.right(
                                WindowInsetsType.SystemBars or WindowInsetsType.DisplayCutout
                            )
                        val atLeft = leftInset + margin
                        val atRight = width - rightInset - margin - fabP.width
                        val x =
                            when (fabPosition) {
                                FabPosition.Start -> if (isRtl) atRight else atLeft
                                FabPosition.Center -> (width - fabP.width) / 2
                                FabPosition.End -> if (isRtl) atLeft else atRight
                            }
                        fabP.place(x, height - above - margin - fabP.height)
                    }
                }
            },
        ) {
            // Children, in draw order: content, top bar, bottom bar, FAB, snackbars.
            Box(Modifier.layoutId(ScaffoldSlot.Content).fillMaxSize()) { content(padding) }
            Box(Modifier.layoutId(ScaffoldSlot.Top).fillMaxWidth()) { topBar() }
            Box(Modifier.layoutId(ScaffoldSlot.Bottom).fillMaxWidth()) { bottomBar() }
            // The FAB rides down with a hiding bottom bar, but never into the navigation bar.
            Box(
                Modifier.layoutId(ScaffoldSlot.Fab).offset {
                    Offset(0f, fabRide(coordinator, bottomHeight, insets))
                }
            ) {
                floatingActionButton()
            }
            Box(
                Modifier.layoutId(ScaffoldSlot.Snackbar).offset {
                    Offset(0f, fabRide(coordinator, bottomHeight, insets))
                }
            ) {
                snackbarHost()
            }
        }
    }
}

/**
 * How far the floating parts move down with the bottom bar: as far as it hides, down to the
 * navigation bar.
 */
private fun fabRide(
    coordinator: ScrollCoordinator,
    bottomHeight: Read<Int>,
    insets: WindowInsetsState,
): Float {
    val bar = bottomHeight.value
    val floor = insets.bottom(WindowInsetsType.NavigationBars or WindowInsetsType.Ime)
    return min(coordinator.bottomOffset, max(0, bar - floor).toFloat())
        .coerceAtLeast(0f)
        .roundToInt()
        .toFloat()
}
