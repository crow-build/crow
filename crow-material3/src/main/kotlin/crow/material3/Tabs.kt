package crow.material3

import crow.color.withAlpha
import crow.motion.Animatable
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.isLiveProp
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import crow.style.LocalMotionScheme
import crow.style.Style
import crow.style.style
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.FontWeight
import crow.ui.HorizontalScroll
import crow.ui.Modifier
import crow.ui.RectangleShape
import crow.ui.Role
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.RovingFocusState
import crow.ui.RovingOrientation
import crow.ui.ScrollState
import crow.ui.Shape
import crow.ui.TextStyle
import crow.ui.ToggleBase
import crow.ui.TypeaheadState
import crow.ui.Unspecified
import crow.ui.background
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.layoutDirection
import crow.ui.onPlaced
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.rovingFocus
import crow.ui.rovingItem
import crow.ui.semanticsRole
import crow.ui.size
import crow.ui.weight
import crow.ui.widthIn
import kotlin.math.roundToInt

/**
 * Material 3's tab row tokens, measurements and styles. Customize tab appearance by combining
 * (`TabRowDefaults.PrimaryTab + style { … }`), never by copying.
 */
public object TabRowDefaults {
    /** Height of a text-only or icon-only [Tab] (Material 3 spec: 48 dp). */
    public val TabHeight: Dp = 48.dp

    /** Height of a [Tab] displaying both an icon and a text label (Material 3 spec: 64 dp). */
    public val TabWithIconHeight: Dp = 64.dp

    /** Height of a [PrimaryTabRow] active indicator (3 dp). */
    public val PrimaryIndicatorHeight: Dp = 3.dp

    /** Minimum width of a [PrimaryTabRow] active indicator (24 dp). */
    public val PrimaryIndicatorMinWidth: Dp = 24.dp

    /** Top-rounded shape of a [PrimaryTabRow] active indicator. */
    public val PrimaryIndicatorShape: Shape = RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)

    /** Height of a [SecondaryTabRow] active indicator (2 dp). */
    public val SecondaryIndicatorHeight: Dp = 2.dp

    /**
     * Default leading and trailing padding for a [ScrollableTabRow] (Compose's 52 dp edge padding).
     */
    public val ScrollableEdgePadding: Dp = 52.dp

    /**
     * Default minimum width of a [Tab] inside a [ScrollableTabRow] (Compose's 90 dp minimum tab
     * width).
     */
    public val ScrollableTabMinWidth: Dp = 90.dp

    /**
     * Default container color for [PrimaryTabRow] (`surface`). Read in a tracked scope to follow
     * theme switches.
     */
    public val primaryContainerColor: Int
        get() = MaterialTheme.colorScheme.surface

    /**
     * Default active content color for [PrimaryTabRow] (`primary`). Read in a tracked scope to
     * follow theme switches.
     */
    public val primaryContentColor: Int
        get() = MaterialTheme.colorScheme.primary

    /**
     * Default container color for [SecondaryTabRow] (`surface`). Read in a tracked scope to follow
     * theme switches.
     */
    public val secondaryContainerColor: Int
        get() = MaterialTheme.colorScheme.surface

    /**
     * Default active content color for [SecondaryTabRow] (`onSurface`). Read in a tracked scope to
     * follow theme switches.
     */
    public val secondaryContentColor: Int
        get() = MaterialTheme.colorScheme.onSurface

    /**
     * Style for a [Tab] inside a [PrimaryTabRow]: `primary` when selected, `onSurfaceVariant` when
     * unselected, `onSurface` at 38% when disabled, with `primary` state layers and `labelLarge`
     * typography (14 sp Medium).
     */
    public val PrimaryTab: Style = style {
        textStyle(TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.Medium))
        contentColor { MaterialTheme.colorScheme.onSurfaceVariant }
        selected { contentColor { MaterialTheme.colorScheme.primary } }
        hovered { overlay { MaterialTheme.colorScheme.primary.withAlpha(0.08f) } }
        focused { overlay { MaterialTheme.colorScheme.primary.withAlpha(0.10f) } }
        pressed { overlay { MaterialTheme.colorScheme.primary.withAlpha(0.10f) } }
        disabled {
            contentColor { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) }
        }
    }

    /**
     * Style for a [Tab] inside a [SecondaryTabRow]: `onSurface` when selected, `onSurfaceVariant`
     * when unselected, `onSurface` at 38% when disabled, with `onSurface` state layers and
     * `labelLarge` typography (14 sp Medium).
     */
    public val SecondaryTab: Style = style {
        textStyle(TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.Medium))
        contentColor { MaterialTheme.colorScheme.onSurfaceVariant }
        selected { contentColor { MaterialTheme.colorScheme.onSurface } }
        hovered { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.08f) } }
        focused { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
        pressed { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
        disabled {
            contentColor { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) }
        }
    }
}

/**
 * Unscaled layout width of the single indicator node (48 dp). Keeping it near typical tab content
 * widths keeps `scaleX` close to 1× so [TabRowDefaults.PrimaryIndicatorShape]'s top corner radii
 * stay visually consistent across tabs of different widths.
 */
private val IndicatorBaseWidth: Dp = 48.dp

/** Target center and width (in px, relative to the tab row's start) for the active indicator. */
internal data class TabIndicatorTarget(
    val centerPx: Float,
    val widthPx: Float,
)

/**
 * Computes the indicator's target `[centerPx, widthPx]` for [selectedIndex] given the row's
 * measured width, tab count, and optional per-tab content widths.
 *
 * Fixed tab rows give every tab equal width (`rowWidthPx / tabCount`), so the selected tab starts
 * at `selectedIndex * tabWidth`. When [matchContentSize] is true ([PrimaryTabRow]), the indicator
 * matches that tab's measured content width clamped to `[minIndicatorWidthPx, tabWidth]`, centered
 * within the tab; otherwise ([SecondaryTabRow]) it spans the full tab width. Returns `null` before
 * layout or when [selectedIndex] is out of range.
 */
internal fun tabIndicatorTarget(
    rowWidthPx: Int,
    tabCount: Int,
    contentWidthsPx: List<Int>,
    selectedIndex: Int,
    matchContentSize: Boolean,
    minIndicatorWidthPx: Float,
): TabIndicatorTarget? {
    if (rowWidthPx <= 0 || tabCount <= 0 || selectedIndex !in 0 until tabCount) return null
    val tabWidth = rowWidthPx.toFloat() / tabCount
    val center = selectedIndex * tabWidth + tabWidth * 0.5f
    val width =
        if (matchContentSize) {
            val contentW = contentWidthsPx.getOrElse(selectedIndex) { 0 }
            if (contentW > 0) {
                contentW.toFloat().coerceIn(minOf(minIndicatorWidthPx, tabWidth), tabWidth)
            } else {
                tabWidth
            }
        } else {
            tabWidth
        }
    return TabIndicatorTarget(centerPx = center, widthPx = width)
}

/**
 * Horizontal layer scale for a single indicator node of measured width [baseWidthPx] to span
 * [targetWidthPx]. Paired with [indicatorTranslationX] inside `Modifier.graphicsLayer`.
 */
internal fun indicatorScaleX(targetWidthPx: Float, baseWidthPx: Float): Float =
    if (baseWidthPx > 0f && targetWidthPx > 0f) targetWidthPx / baseWidthPx else 0f

/**
 * Horizontal layer translation (in px) placing a center-pivoted indicator node laid out at `x = 0`
 * with width [baseWidthPx] so its center lands at [targetCenterPx].
 */
internal fun indicatorTranslationX(targetCenterPx: Float, baseWidthPx: Float): Float =
    targetCenterPx - baseWidthPx * 0.5f

internal class TabSlot(
    var contentWidthPx: Int = 0,
    var placedX: Int = 0,
    var placedWidth: Int = 0,
    var placed: Boolean = false,
)

internal class TabRowState(
    val isPrimary: Boolean,
    val defaultTabStyle: Style,
    val isScrollable: Boolean = false,
    val minTabWidth: Dp = TabRowDefaults.ScrollableTabMinWidth,
) {
    val roving: RovingFocusState<Any> =
        RovingFocusState(
            orientation = RovingOrientation.Horizontal,
            loop = true,
            remember = false,
            selectionFollowsFocus = true,
            typeahead = TypeaheadState(),
        )
    private val slots = ArrayList<TabSlot>(4)
    private var version by signal(0)

    fun register(): TabSlot = TabSlot().also { slots += it }

    fun unregister(slot: TabSlot) {
        if (slots.remove(slot)) version++
    }

    fun onContentWidth(slot: TabSlot, widthPx: Int) {
        if (slot.contentWidthPx == widthPx) return
        slot.contentWidthPx = widthPx
        version++
    }

    fun onTabPlaced(slot: TabSlot, x: Int, widthPx: Int) {
        if (slot.placed && slot.placedX == x && slot.placedWidth == widthPx) return
        slot.placed = true
        slot.placedX = x
        slot.placedWidth = widthPx
        version++
    }

    fun target(
        rowWidthPx: Int,
        selectedIndex: Int,
        minIndicatorWidthPx: Float,
    ): TabIndicatorTarget? {
        version // subscribe to layout/registration changes
        val count = slots.size
        if (count <= 0) return null
        val contentWidths = List(count) { slots[it].contentWidthPx }
        return tabIndicatorTarget(
            rowWidthPx = rowWidthPx,
            tabCount = count,
            contentWidthsPx = contentWidths,
            selectedIndex = selectedIndex,
            matchContentSize = isPrimary,
            minIndicatorWidthPx = minIndicatorWidthPx,
        )
    }

    fun scrollableTarget(selectedIndex: Int, minIndicatorWidthPx: Float): TabIndicatorTarget? {
        version // subscribe to placement/registration changes
        val slot = slots.getOrNull(selectedIndex) ?: return null
        if (!slot.placed || slot.placedWidth <= 0) return null
        val tabW = slot.placedWidth.toFloat()
        val center = slot.placedX + tabW * 0.5f
        val width =
            if (isPrimary && slot.contentWidthPx > 0) {
                slot.contentWidthPx.toFloat().coerceIn(minOf(minIndicatorWidthPx, tabW), tabW)
            } else {
                tabW
            }
        return TabIndicatorTarget(centerPx = center, widthPx = width)
    }
}

private val LocalTabRowState = contextOf<TabRowState?>(null)

/**
 * A Material 3 primary tab row (Compose's `PrimaryTabRow`): a fixed row of equal-width [Tab]s with
 * a top-rounded 3 dp active indicator that matches the selected tab's content width (at least 24
 * dp) and slides and resizes on [LocalMotionScheme]'s spatial spring in the layer phase (one
 * indicator node, zero re-layout per frame; animations stop on owner cleanup).
 *
 * [containerColor], [contentColor], and [indicatorColor] are live and default to [Unspecified],
 * following `surface` and `primary` across in-place `ColorScheme.applyFrom` theme switches.
 *
 * @param selectedTabIndex Zero-based index of the currently selected [Tab] (live).
 * @param modifier Modifier applied to the tab row container (`@Once`).
 * @param containerColor Row background ARGB color, or [Unspecified] for `surface` (live).
 * @param contentColor Selected tab foreground ARGB color override, or [Unspecified] for `primary`
 *   (live).
 * @param indicatorColor Active indicator ARGB color, or [Unspecified] for `primary` (live).
 * @param divider Bottom divider slot; defaults to [HorizontalDivider].
 * @param tabs Child [Tab] items.
 */
@Ui
public fun PrimaryTabRow(
    selectedTabIndex: Int,
    @Once modifier: Modifier = Modifier,
    containerColor: Int = Unspecified,
    contentColor: Int = Unspecified,
    indicatorColor: Int = Unspecified,
    divider: @Ui () -> Unit = { HorizontalDivider() },
    tabs: @Ui () -> Unit,
) {
    FixedTabRow(
        selectedTabIndex = selectedTabIndex,
        isPrimary = true,
        modifier = modifier,
        containerColor = containerColor,
        contentColor = contentColor,
        indicatorColor = indicatorColor,
        divider = divider,
        tabs = tabs,
    )
}

/**
 * A Material 3 secondary tab row (Compose's `SecondaryTabRow`): a fixed row of equal-width [Tab]s
 * with a sharp 2 dp active indicator spanning the full width of the selected tab and sliding on
 * [LocalMotionScheme]'s spatial spring in the layer phase (one indicator node, zero re-layout per
 * frame; animations stop on owner cleanup).
 *
 * [containerColor], [contentColor], and [indicatorColor] are live and default to [Unspecified],
 * following `surface`, `onSurface`, and `primary` across in-place `ColorScheme.applyFrom` theme
 * switches.
 *
 * @param selectedTabIndex Zero-based index of the currently selected [Tab] (live).
 * @param modifier Modifier applied to the tab row container (`@Once`).
 * @param containerColor Row background ARGB color, or [Unspecified] for `surface` (live).
 * @param contentColor Selected tab foreground ARGB color override, or [Unspecified] for `onSurface`
 *   (live).
 * @param indicatorColor Active indicator ARGB color, or [Unspecified] for `primary` (live).
 * @param divider Bottom divider slot; defaults to [HorizontalDivider].
 * @param tabs Child [Tab] items.
 */
@Ui
public fun SecondaryTabRow(
    selectedTabIndex: Int,
    @Once modifier: Modifier = Modifier,
    containerColor: Int = Unspecified,
    contentColor: Int = Unspecified,
    indicatorColor: Int = Unspecified,
    divider: @Ui () -> Unit = { HorizontalDivider() },
    tabs: @Ui () -> Unit,
) {
    FixedTabRow(
        selectedTabIndex = selectedTabIndex,
        isPrimary = false,
        modifier = modifier,
        containerColor = containerColor,
        contentColor = contentColor,
        indicatorColor = indicatorColor,
        divider = divider,
        tabs = tabs,
    )
}

/**
 * A horizontally scrolling Material 3 tab row (Compose's `ScrollableTabRow` /
 * `PrimaryScrollableTabRow`): renders [Tab]s at their natural widths (at least [minTabWidth],
 * default 90 dp) with [edgePadding] (default 52 dp) at the start and end edges.
 *
 * Reuses the same single layer-phase indicator as [PrimaryTabRow]/[SecondaryTabRow], placing and
 * sizing it directly from each tab's `onPlaced` position and width with zero re-layout per frame,
 * and smoothly centers the selected tab via [ScrollState.animateScrollTo] on [LocalMotionScheme]'s
 * spatial spring.
 *
 * @param selectedTabIndex Zero-based index of the currently selected [Tab] (live).
 * @param modifier Modifier applied to the tab row container (`@Once`).
 * @param containerColor Row background ARGB color, or [Unspecified] for `surface` (live).
 * @param contentColor Selected tab foreground ARGB color override, or [Unspecified] for the
 *   primary/secondary default (live).
 * @param indicatorColor Active indicator ARGB color, or [Unspecified] for `primary` (live).
 * @param edgePadding Horizontal padding before the first tab and after the last (`@Once`).
 * @param minTabWidth Minimum width applied to each child [Tab] (`@Once`).
 * @param isPrimary When `true`, uses primary tab styling and a 3 dp top-rounded content-width
 *   indicator; when `false`, uses secondary tab styling and a 2 dp full-width indicator (`@Once`).
 * @param scrollState Scroll state backing horizontal scrolling (`@Once`).
 * @param divider Bottom divider slot; defaults to [HorizontalDivider].
 * @param tabs Child [Tab] items.
 */
@Ui
public fun ScrollableTabRow(
    selectedTabIndex: Int,
    @Once modifier: Modifier = Modifier,
    containerColor: Int = Unspecified,
    contentColor: Int = Unspecified,
    indicatorColor: Int = Unspecified,
    @Once edgePadding: Dp = TabRowDefaults.ScrollableEdgePadding,
    @Once minTabWidth: Dp = TabRowDefaults.ScrollableTabMinWidth,
    @Once isPrimary: Boolean = true,
    @Once scrollState: ScrollState = ScrollState(),
    divider: @Ui () -> Unit = { HorizontalDivider() },
    tabs: @Ui () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val motion = LocalMotionScheme.current
    val dir = layoutDirection()
    val baseTabStyle = if (isPrimary) TabRowDefaults.PrimaryTab else TabRowDefaults.SecondaryTab
    val resolvedTabStyle =
        if (!isLiveProp(contentColor) && untrack { contentColor } == Unspecified) {
            baseTabStyle
        } else {
            baseTabStyle +
                style {
                    selected {
                        contentColor {
                            if (contentColor == Unspecified) {
                                if (isPrimary) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface
                            } else {
                                contentColor
                            }
                        }
                    }
                }
        }
    val state =
        TabRowState(
            isPrimary = isPrimary,
            defaultTabStyle = resolvedTabStyle,
            isScrollable = true,
            minTabWidth = minTabWidth,
        )

    var viewportWidthPx by signal(0)
    var contentWidthPx by signal(0)
    var rowHeightPx by signal(0)
    var indicatorBaseWidthPx by signal(0)
    var indicatorHeightPx by signal(0)

    val centerAnim = Animatable(0f, threshold = 0.5f)
    val widthAnim = Animatable(0f, threshold = 0.5f)
    var positioned = false
    var lastIndex = -1

    val indicatorTarget = derived {
        val minW =
            indicatorBaseWidthPx *
                (TabRowDefaults.PrimaryIndicatorMinWidth.value / IndicatorBaseWidth.value)
        state.scrollableTarget(selectedTabIndex, minW)
    }

    renderEffect({
        // Subscribe to selected tab, placement, viewport/content width, and live direction flips.
        Triple(
            selectedTabIndex,
            indicatorTarget.value,
            Triple(viewportWidthPx, contentWidthPx, dir.value),
        )
    }) { (idx, target, dims), _ ->
        val (viewW, contentW, layoutDir) = dims
        if (target == null) {
            positioned = false
            widthAnim.snapTo(0f)
            return@renderEffect
        }
        val centerFromStart =
            if (layoutDir == LayoutDirection.Rtl) contentW - target.centerPx else target.centerPx
        val desiredScroll =
            if (viewW > 0 && contentW > 0 && scrollState.maxValue > 0) {
                (centerFromStart - viewW * 0.5f).roundToInt().coerceIn(0, scrollState.maxValue)
            } else {
                -1
            }
        if (!positioned) {
            positioned = true
            lastIndex = idx
            centerAnim.snapTo(target.centerPx)
            widthAnim.snapTo(target.widthPx)
            if (desiredScroll >= 0) scrollState.scrollTo(desiredScroll)
        } else if (idx != lastIndex) {
            lastIndex = idx
            centerAnim.animateTo(target.centerPx, motion.spatial)
            widthAnim.animateTo(target.widthPx, motion.spatial)
            if (desiredScroll >= 0) scrollState.animateScrollTo(desiredScroll, motion.spatial)
        } else if (centerAnim.isRunning || widthAnim.isRunning) {
            centerAnim.animateTo(target.centerPx, motion.spatial)
            widthAnim.animateTo(target.widthPx, motion.spatial)
        } else {
            centerAnim.snapTo(target.centerPx)
            widthAnim.snapTo(target.widthPx)
        }
    }
    onCleanup {
        centerAnim.snapTo(centerAnim.target)
        widthAnim.snapTo(widthAnim.target)
    }

    val indicatorHeight =
        if (isPrimary) TabRowDefaults.PrimaryIndicatorHeight
        else TabRowDefaults.SecondaryIndicatorHeight
    val indicatorShape = if (isPrimary) TabRowDefaults.PrimaryIndicatorShape else RectangleShape

    Column(
        modifier
            .fillMaxWidth()
            .background(if (containerColor == Unspecified) scheme.surface else containerColor)
    ) {
        HorizontalScroll(
            modifier =
                Modifier.fillMaxWidth().onSizeChanged { w, h ->
                    viewportWidthPx = w
                    rowHeightPx = h
                },
            state = scrollState,
        ) {
            Box(Modifier.onSizeChanged { w, _ -> contentWidthPx = w }) {
                Row(
                    Modifier.padding(horizontal = edgePadding)
                        .semanticsRole(Role.TabList)
                        .rovingFocus(state.roving)
                ) {
                    LocalTabRowState(state) {
                        tabs()
                    }
                }
                // Single indicator node inside the scrolling content: scrolls naturally with tabs
                // while sliding and resizing in the layer phase only.
                Box(
                    Modifier.size(IndicatorBaseWidth, indicatorHeight)
                        .onSizeChanged { w, h ->
                            indicatorBaseWidthPx = w
                            indicatorHeightPx = h
                        }
                        .graphicsLayer {
                            val baseW = indicatorBaseWidthPx.toFloat()
                            val shown = baseW > 0f && widthAnim.value > 0f
                            alpha = if (shown) 1f else 0f
                            scaleX = if (shown) indicatorScaleX(widthAnim.value, baseW) else 0f
                            val layoutCenter =
                                if (dir.value == LayoutDirection.Rtl) {
                                    contentWidthPx - baseW * 0.5f
                                } else {
                                    baseW * 0.5f
                                }
                            translationX = if (shown) centerAnim.value - layoutCenter else 0f
                            translationY =
                                (rowHeightPx - indicatorHeightPx).coerceAtLeast(0).toFloat()
                        }
                        .background(
                            if (indicatorColor == Unspecified) scheme.primary else indicatorColor,
                            indicatorShape,
                        )
                )
            }
        }
        divider()
    }
}

@Ui
private fun FixedTabRow(
    selectedTabIndex: Int,
    @Once isPrimary: Boolean,
    @Once modifier: Modifier,
    containerColor: Int,
    contentColor: Int,
    indicatorColor: Int,
    divider: @Ui () -> Unit,
    tabs: @Ui () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val motion = LocalMotionScheme.current
    val dir = layoutDirection()
    val baseTabStyle = if (isPrimary) TabRowDefaults.PrimaryTab else TabRowDefaults.SecondaryTab
    val resolvedTabStyle =
        if (!isLiveProp(contentColor) && untrack { contentColor } == Unspecified) {
            baseTabStyle
        } else {
            baseTabStyle +
                style {
                    selected {
                        contentColor {
                            if (contentColor == Unspecified) {
                                if (isPrimary) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface
                            } else {
                                contentColor
                            }
                        }
                    }
                }
        }
    val state = TabRowState(isPrimary = isPrimary, defaultTabStyle = resolvedTabStyle)

    var rowWidthPx by signal(0)
    var rowHeightPx by signal(0)
    var indicatorBaseWidthPx by signal(0)
    var indicatorHeightPx by signal(0)

    // Half-pixel threshold matches Animatable's guidance for pixel positions.
    val centerAnim = Animatable(0f, threshold = 0.5f)
    val widthAnim = Animatable(0f, threshold = 0.5f)
    var positioned = false
    var lastIndex = -1

    val indicatorTarget = derived {
        val minW =
            indicatorBaseWidthPx *
                (TabRowDefaults.PrimaryIndicatorMinWidth.value / IndicatorBaseWidth.value)
        state.target(rowWidthPx, selectedTabIndex, minW)
    }

    renderEffect({ selectedTabIndex to indicatorTarget.value }) { (idx, target), _ ->
        if (target == null) {
            positioned = false
            widthAnim.snapTo(0f)
            return@renderEffect
        }
        if (!positioned) {
            // First layout: snap into place without sweeping across the row on the first frame.
            positioned = true
            lastIndex = idx
            centerAnim.snapTo(target.centerPx)
            widthAnim.snapTo(target.widthPx)
        } else if (idx != lastIndex) {
            lastIndex = idx
            centerAnim.animateTo(target.centerPx, motion.spatial)
            widthAnim.animateTo(target.widthPx, motion.spatial)
        } else if (centerAnim.isRunning || widthAnim.isRunning) {
            centerAnim.animateTo(target.centerPx, motion.spatial)
            widthAnim.animateTo(target.widthPx, motion.spatial)
        } else {
            centerAnim.snapTo(target.centerPx)
            widthAnim.snapTo(target.widthPx)
        }
    }
    onCleanup {
        centerAnim.snapTo(centerAnim.target)
        widthAnim.snapTo(widthAnim.target)
    }

    val indicatorHeight =
        if (isPrimary) TabRowDefaults.PrimaryIndicatorHeight
        else TabRowDefaults.SecondaryIndicatorHeight
    val indicatorShape = if (isPrimary) TabRowDefaults.PrimaryIndicatorShape else RectangleShape

    Column(
        modifier
            .fillMaxWidth()
            .background(if (containerColor == Unspecified) scheme.surface else containerColor)
    ) {
        Box(
            Modifier.fillMaxWidth().clip(RectangleShape).onSizeChanged { w, h ->
                rowWidthPx = w
                rowHeightPx = h
            }
        ) {
            Row(Modifier.fillMaxWidth().semanticsRole(Role.TabList).rovingFocus(state.roving)) {
                LocalTabRowState(state) {
                    tabs()
                }
            }
            // Single indicator node: slides and resizes via layer properties only.
            Box(
                Modifier.size(IndicatorBaseWidth, indicatorHeight)
                    .onSizeChanged { w, h ->
                        indicatorBaseWidthPx = w
                        indicatorHeightPx = h
                    }
                    .graphicsLayer {
                        val baseW = indicatorBaseWidthPx.toFloat()
                        val shown = baseW > 0f && widthAnim.value > 0f
                        alpha = if (shown) 1f else 0f
                        scaleX = if (shown) indicatorScaleX(widthAnim.value, baseW) else 0f
                        val tx = indicatorTranslationX(centerAnim.value, baseW)
                        translationX =
                            if (shown) (if (dir.value == LayoutDirection.Rtl) -tx else tx) else 0f
                        translationY = (rowHeightPx - indicatorHeightPx).coerceAtLeast(0).toFloat()
                    }
                    .background(
                        if (indicatorColor == Unspecified) scheme.primary else indicatorColor,
                        indicatorShape,
                    )
            )
        }
        divider()
    }
}

/**
 * A single Material 3 tab (Compose's `Tab`), built over headless [ToggleBase] with role
 * [Role.Tab] so accessibility services announce it as *selected* rather than *checked*.
 *
 * Supports text-only (48 dp), icon-only (48 dp), or stacked icon + text (64 dp). Inside a
 * [PrimaryTabRow] or [SecondaryTabRow], takes equal width (`Modifier.weight(1f)`) and defaults to
 * the row's tab style ([TabRowDefaults.PrimaryTab] or [TabRowDefaults.SecondaryTab]); inside a
 * [ScrollableTabRow], sizes to at least the row's `minTabWidth` and reports its placement for the
 * indicator.
 *
 * @param selected Whether this tab is currently selected (live).
 * @param onClick Invoked when the tab is clicked (`@Once`).
 * @param modifier Modifier applied to the tab (`@Once`).
 * @param enabled Whether the tab accepts input (live).
 * @param text Optional label slot.
 * @param icon Optional icon slot stacked above [text].
 * @param style Optional style override; `null` inherits the enclosing tab row's style, or
 *   [TabRowDefaults.PrimaryTab] outside a tab row (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 */
@Ui
public fun Tab(
    selected: Boolean,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    text: (@Ui () -> Unit)? = null,
    icon: (@Ui () -> Unit)? = null,
    @Once style: Style? = null,
    @Once interaction: Interaction = Interaction(),
) {
    val rowState = LocalTabRowState.current
    val slot = rowState?.register()
    if (rowState != null && slot != null) {
        onCleanup { rowState.unregister(slot) }
    }

    val hasText = text != null
    val hasIcon = icon != null
    val tabHeight =
        if (hasText && hasIcon) TabRowDefaults.TabWithIconHeight else TabRowDefaults.TabHeight
    val resolvedStyle = style ?: rowState?.defaultTabStyle ?: TabRowDefaults.PrimaryTab
    val baseTabModifier =
        when {
            rowState == null -> modifier
            rowState.isScrollable && slot != null ->
                modifier.widthIn(min = rowState.minTabWidth).onPlaced { x, _, w, _ ->
                    rowState.onTabPlaced(slot, x, w)
                }
            else -> modifier.weight(1f)
        }.height(tabHeight)
    val tabModifier =
        if (rowState != null && slot != null) {
            baseTabModifier.rovingItem(
                state = rowState.roving,
                key = slot,
                preferred = { untrack { selected } },
                onActivate = { if (!untrack { selected }) onClick() },
            )
        } else {
            baseTabModifier
        }

    ToggleBase(
        checked = selected,
        onCheckedChange = { onClick() },
        modifier = tabModifier,
        style = resolvedStyle,
        enabled = enabled,
        interaction = interaction,
        role = Role.Tab,
    ) {
        when {
            hasIcon && hasText -> {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        icon()
                    }
                    Box(
                        Modifier.fillMaxWidth().padding(top = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.onSizeChanged { w, _ ->
                                if (rowState != null && slot != null)
                                    rowState.onContentWidth(slot, w)
                            }
                        ) {
                            text()
                        }
                    }
                }
            }
            hasText -> {
                Box(
                    Modifier.padding(horizontal = 16.dp).onSizeChanged { w, _ ->
                        if (rowState != null && slot != null) rowState.onContentWidth(slot, w)
                    }
                ) {
                    text()
                }
            }
            hasIcon -> {
                Box(
                    Modifier.onSizeChanged { w, _ ->
                        if (rowState != null && slot != null) rowState.onContentWidth(slot, w)
                    }
                ) {
                    icon()
                }
            }
        }
    }
}
