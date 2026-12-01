package crow.material3

import crow.color.withAlpha
import crow.motion.Spring
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.derived
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import crow.style.Style
import crow.style.style
import crow.ui.Alignment
import crow.ui.AnchoredDraggableState
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.DraggableAnchors
import crow.ui.LocalOverlay
import crow.ui.LocalTextStyle
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.Orientation
import crow.ui.Overlay
import crow.ui.OverlayPlacement
import crow.ui.OverlayProperties
import crow.ui.PaddingValues
import crow.ui.RectangleShape
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Shape
import crow.ui.ToggleBase
import crow.ui.Unspecified
import crow.ui.align
import crow.ui.anchoredDraggable
import crow.ui.background
import crow.ui.consumeTouches
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.layoutDirection
import crow.ui.navigationBarsPadding
import crow.ui.node.LNode
import crow.ui.offset
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.sizeIn
import crow.ui.statusBarsPadding
import crow.ui.weight
import crow.ui.width
import kotlin.time.Duration.Companion.milliseconds

/** Possible resting states of a [ModalNavigationDrawer] managed by [DrawerState]. */
public enum class DrawerValue {
    /** The drawer is hidden off the start edge of the window. */
    Closed,

    /** The drawer is open and resting at the start edge of the window. */
    Open,
}

/**
 * Default tokens, shapes and dimensions for Material 3 navigation drawers ([ModalNavigationDrawer],
 * [ModalDrawerSheet], [PermanentNavigationDrawer], [PermanentDrawerSheet]).
 *
 * Color properties read from [MaterialTheme.colorScheme]; read them inside a tracked scope so live
 * theme switches recolor open drawers without remounting.
 */
public object DrawerDefaults {
    /** Minimum width of a Material 3 navigation drawer sheet (240 dp). */
    public val MinimumDrawerWidth: Dp = 240.dp

    /** Maximum width of a Material 3 navigation drawer sheet (360 dp). */
    public val MaximumDrawerWidth: Dp = 360.dp

    /**
     * Width of the start-edge bezel zone that recognizes horizontal drag-to-open gestures (24 dp).
     */
    public val EdgeDragWidth: Dp = 24.dp

    /** Default shadow elevation of a [ModalDrawerSheet] (1 dp, M3 level 1). */
    public val ModalDrawerElevation: Dp = 1.dp

    /** Default shadow elevation of a [PermanentDrawerSheet] (0 dp, M3 level 0). */
    public val PermanentDrawerElevation: Dp = 0.dp

    /** Default shape of a [ModalDrawerSheet]: 16 dp rounded end corners, flush start edge. */
    public val ModalShape: Shape =
        RoundedCornerShape(
            topStart = 0.dp,
            topEnd = 16.dp,
            bottomEnd = 16.dp,
            bottomStart = 0.dp,
        )

    /** Default shape of a [PermanentDrawerSheet]: flush rectangle with no rounded corners. */
    public val PermanentShape: Shape = RectangleShape

    /** Default container color for a [ModalDrawerSheet] (`surfaceContainerLow`). */
    public val modalContainerColor: Int
        get() = MaterialTheme.colorScheme.surfaceContainerLow

    /** Default container color for a [PermanentDrawerSheet] (`surface`). */
    public val standardContainerColor: Int
        get() = MaterialTheme.colorScheme.surface

    /** Default scrim color behind a [ModalNavigationDrawer] (`scrim` at 32% opacity). */
    public val scrimColor: Int
        get() = MaterialTheme.colorScheme.scrim.withAlpha(0.32f)
}

/**
 * Default measurements and styles for [NavigationDrawerItem]. Customize by combining
 * (`NavigationDrawerItemDefaults.Item + style { … }`), never by copying.
 */
public object NavigationDrawerItemDefaults {
    /** Height of a Material 3 navigation drawer item pill (56 dp). */
    public val Height: Dp = 56.dp

    /** Full stadium pill shape for a [NavigationDrawerItem] (28 dp radius at 56 dp height). */
    public val Shape: Shape = RoundedCornerShape(28.dp)

    /** Standard 12 dp horizontal inset recommended around each [NavigationDrawerItem]. */
    public val ItemPadding: PaddingValues = PaddingValues(horizontal = 12.dp)

    /**
     * Default style for a [NavigationDrawerItem]: transparent with `onSurfaceVariant` content when
     * unselected, `secondaryContainer` with `onSecondaryContainer` content when selected,
     * `onSurface` state-layer overlays on hover/focus/press, and 38% `onSurface` when disabled.
     */
    public val Item: Style = style {
        shape(RoundedCornerShape(28.dp))
        background(0)
        contentColor { MaterialTheme.colorScheme.onSurfaceVariant }
        selected {
            background { MaterialTheme.colorScheme.secondaryContainer }
            contentColor { MaterialTheme.colorScheme.onSecondaryContainer }
        }
        hovered { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.08f) } }
        focused { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
        pressed { overlay { MaterialTheme.colorScheme.onSurface.withAlpha(0.10f) } }
        disabled {
            contentColor { MaterialTheme.colorScheme.onSurface.withAlpha(0.38f) }
        }
    }
}

private val DrawerSpring = Spring(360.milliseconds, bounce = 0f)

/**
 * State holder for [ModalNavigationDrawer], backed by core's [AnchoredDraggableState] with
 * [DrawerValue.Closed] (`-drawerWidthPx`) and [DrawerValue.Open] (`0f`) anchors.
 *
 * Call [open] or [close] to spring between anchors, or [snapTo] to jump without animating. All
 * state properties ([currentValue], [targetValue], [isOpen], [isClosed], [currentOffset],
 * [openness]) are tracked signals.
 *
 * @param initialValue whether the drawer starts [DrawerValue.Closed] or [DrawerValue.Open].
 * @param confirmStateChange optional veto callback invoked when a drag tries to settle to a new
 *   [DrawerValue]; returning `false` rejects the change and springs back.
 */
public class DrawerState(
    initialValue: DrawerValue = DrawerValue.Closed,
    confirmStateChange: (DrawerValue) -> Boolean = { true },
) {
    /**
     * Underlying anchored drag state driving the drawer's horizontal translation and settle
     * springs.
     */
    public val anchoredDraggableState: AnchoredDraggableState<DrawerValue> =
        AnchoredDraggableState(
            initialValue = initialValue,
            positionalThreshold = { it * 0.5f },
            spring = DrawerSpring,
            confirmValueChange = confirmStateChange,
        )

    private var pendingTarget: DrawerValue? by signal(null)
    private var pendingAnimate: Boolean = false
    private var measuredWidthPx: Float = 0f
    private var lastRtl: Boolean = false

    // Memoized with derived so internal drag/animation signal transitions while already visible
    // do not re-trigger Overlay's renderEffect (which would re-invoke OverlayHost.opened() and
    // cancel an active drag-to-close gesture).
    private val visibleSignal: Read<Boolean> =
        derived(lazy = true) {
            val pending = pendingTarget
            if (pending == DrawerValue.Open) {
                true
            } else if (pending == DrawerValue.Closed) {
                false
            } else {
                anchoredDraggableState.currentValue != DrawerValue.Closed ||
                    anchoredDraggableState.targetValue != DrawerValue.Closed ||
                    anchoredDraggableState.isDragging ||
                    anchoredDraggableState.isAnimationRunning
            }
        }

    /** Current resting [DrawerValue] of the drawer. Tracked. */
    public val currentValue: DrawerValue
        get() = anchoredDraggableState.currentValue

    /**
     * [DrawerValue] currently targeted by an in-progress drag, settle, or programmatic transition.
     * Tracked.
     */
    public val targetValue: DrawerValue
        get() = pendingTarget ?: anchoredDraggableState.targetValue

    /** True when the drawer is settled at [DrawerValue.Open]. Tracked. */
    public val isOpen: Boolean
        get() = currentValue == DrawerValue.Open

    /** True when the drawer is settled at [DrawerValue.Closed]. Tracked. */
    public val isClosed: Boolean
        get() = currentValue == DrawerValue.Closed

    /** True while a pointer drag is actively moving this drawer. Tracked. */
    public val isDragging: Boolean
        get() = anchoredDraggableState.isDragging

    /** True while a settle or programmatic animation is running. Tracked. */
    public val isAnimationRunning: Boolean
        get() = anchoredDraggableState.isAnimationRunning

    /**
     * Current horizontal translation in px (`-drawerWidthPx` when closed, `0f` when open), or
     * [Float.NaN] before anchors are initialized. Tracked on the immediate lane.
     */
    public val currentOffset: Float
        get() = anchoredDraggableState.offset

    /**
     * Normalized openness in `0f..1f` (`0f` closed, `1f` open), used to fade the modal scrim.
     * Tracked.
     */
    public val openness: Float
        get() = anchoredDraggableState.progress(DrawerValue.Closed, DrawerValue.Open)

    /**
     * Whether the modal drawer overlay should stay mounted (open, animating, being dragged, or
     * awaiting first layout after [open]). Tracked.
     */
    public val isVisible: Boolean
        get() = visibleSignal.value

    /** Springs the drawer open to [DrawerValue.Open]. */
    public fun open() {
        if (anchoredDraggableState.anchors.hasAnchorFor(DrawerValue.Open)) {
            pendingTarget = null
            pendingAnimate = false
            anchoredDraggableState.animateTo(DrawerValue.Open)
        } else {
            pendingAnimate = true
            pendingTarget = DrawerValue.Open
        }
    }

    /** Springs the drawer closed to [DrawerValue.Closed]. */
    public fun close() {
        if (anchoredDraggableState.anchors.hasAnchorFor(DrawerValue.Closed)) {
            pendingTarget = null
            pendingAnimate = false
            anchoredDraggableState.animateTo(DrawerValue.Closed)
        } else {
            pendingAnimate = false
            pendingTarget = DrawerValue.Closed
        }
    }

    /** Jumps immediately to [targetValue] without animating. */
    public fun snapTo(targetValue: DrawerValue) {
        if (anchoredDraggableState.anchors.hasAnchorFor(targetValue)) {
            pendingTarget = null
            pendingAnimate = false
            anchoredDraggableState.snapTo(targetValue)
        } else {
            pendingAnimate = false
            pendingTarget = targetValue
        }
    }

    /**
     * Seeds default anchors from the standard maximum drawer width at mount so a start-edge drag
     * has valid bounds before the drawer sheet has been laid out for the first time.
     */
    internal fun ensureInitialAnchors(defaultWidthPx: Float, isRtl: Boolean = false) {
        if (defaultWidthPx <= 0f || anchoredDraggableState.anchors.size > 0) return
        updateWidth(defaultWidthPx, isRtl)
    }

    /**
     * Updates the closed/open anchors once the drawer sheet's actual pixel width or direction is
     * known.
     */
    internal fun updateWidth(widthPx: Float, isRtl: Boolean = false) {
        if (widthPx <= 0f || (widthPx == measuredWidthPx && isRtl == lastRtl)) return
        measuredWidthPx = widthPx
        lastRtl = isRtl
        val closedOffset = if (isRtl) widthPx else -widthPx
        val anchors = DraggableAnchors {
            DrawerValue.Closed at closedOffset
            DrawerValue.Open at 0f
        }
        val waiting = pendingTarget
        val animate = pendingAnimate
        val target =
            if (waiting == DrawerValue.Open && animate) {
                DrawerValue.Closed
            } else {
                waiting ?: anchoredDraggableState.targetValue
            }
        anchoredDraggableState.updateAnchors(anchors, newTarget = target)
        if (waiting != null) {
            pendingTarget = null
            pendingAnimate = false
            if (waiting == DrawerValue.Open && animate) {
                anchoredDraggableState.snapTo(DrawerValue.Closed)
                anchoredDraggableState.animateTo(DrawerValue.Open)
            } else {
                anchoredDraggableState.snapTo(waiting)
            }
        }
    }
}

/**
 * Creates a [DrawerState] starting at [initialValue] with optional [confirmStateChange] veto.
 *
 * In Crow components run once, so a `val drawerState = rememberDrawerState()` created in a
 * component body stays stable for the component's lifetime.
 */
public fun rememberDrawerState(
    initialValue: DrawerValue = DrawerValue.Closed,
    confirmStateChange: (DrawerValue) -> Boolean = { true },
): DrawerState = DrawerState(initialValue = initialValue, confirmStateChange = confirmStateChange)

/**
 * A Material 3 modal navigation drawer (Compose's `ModalNavigationDrawer`) built on core's
 * [Overlay] primitive (rendered in the host view's overlay layer) and [AnchoredDraggableState].
 *
 * While open, [drawerContent] (typically a [ModalDrawerSheet]) renders in the host's overlay layer
 * above [content] with a dimming scrim that fades with [DrawerState.openness], trapping focus and
 * accessibility inside the drawer (with pane title `"Navigation drawer"`). Pressing Back (with
 * predictive-back slide preview), pressing Escape, tapping the scrim outside the drawer, or
 * dragging the open drawer toward the start edge closes it.
 *
 * When [gesturesEnabled] is `true`, a 24 dp start-edge drag zone is also attached along the start
 * edge of [content] so a horizontal drag drives [drawerState] directly. All drag and settle
 * translation runs in the offset/layer phase without re-measuring [content].
 *
 * ```kotlin
 * val drawerState = rememberDrawerState()
 * ModalNavigationDrawer(
 *     drawerContent = {
 *         ModalDrawerSheet {
 *             NavigationDrawerItem(label = { Text("Inbox") }, selected = true, onClick = { drawerState.close() })
 *         }
 *     },
 *     drawerState = drawerState,
 * ) {
 *     // Screen content
 * }
 * ```
 *
 * @param drawerContent Drawer sheet content slot (typically [ModalDrawerSheet]) (`@Once`).
 * @param modifier Modifier applied to the root container (`@Once`).
 * @param drawerState Hoisted [DrawerState] controlling open/closed state and drag anchors
 *   (`@Once`).
 * @param gesturesEnabled Whether start-edge drag-to-open and drag-to-close gestures are enabled
 *   (`@Once`).
 * @param scrimColor Dimming scrim ARGB color, or [Unspecified] for `scrim` at 32% opacity (live).
 * @param content Main screen content rendered behind the drawer (`@Once`).
 */
@Ui
public fun ModalNavigationDrawer(
    @Once drawerContent: @Ui () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once drawerState: DrawerState = rememberDrawerState(DrawerValue.Closed),
    @Once gesturesEnabled: Boolean = true,
    scrimColor: Int = Unspecified,
    @Once content: @Ui () -> Unit,
) {
    val density = displayDensity()
    val dir = layoutDirection()
    val defaultWidthPx = DrawerDefaults.MaximumDrawerWidth.value * density
    var sheetWidthPx by signal(defaultWidthPx)
    drawerState.ensureInitialAnchors(defaultWidthPx, untrack { dir.value == LayoutDirection.Rtl })
    renderEffect({
        val w = sheetWidthPx
        val rtl = dir.value == LayoutDirection.Rtl
        w to rtl
    }) { (w, rtl), _ ->
        drawerState.updateWidth(w, rtl)
    }
    val scheme = MaterialTheme.colorScheme

    Box(modifier.fillMaxSize()) {
        content()

        // Start-edge bezel drag zone: transparent to clicks (does not block taps on leading
        // toolbar buttons) while capturing horizontal drags from the start edge.
        if (gesturesEnabled) {
            Box(
                Modifier.width(DrawerDefaults.EdgeDragWidth)
                    .fillMaxSize()
                    .align(Alignment.CenterStart)
                    .anchoredDraggable(
                        state = drawerState.anchoredDraggableState,
                        orientation = Orientation.Horizontal,
                        enabled = true,
                        applyTranslation = false,
                    )
            )
        }

        Overlay(
            open = drawerState.isVisible,
            onDismissRequest = {
                if (drawerState.anchoredDraggableState.confirmValueChange(DrawerValue.Closed)) {
                    drawerState.close()
                }
            },
            properties =
                OverlayProperties(
                    modal = true,
                    dismissOnBack = true,
                    dismissOnOutsideTap = true,
                    paneTitle = "Navigation drawer",
                    // Preserve an active start-edge drag-to-open gesture when the drawer overlay
                    // mounts.
                    cancelTouchesOnOpen = false,
                ),
            placement = OverlayPlacement.Window,
            scrim = {
                val overlay = LocalOverlay.current
                Box(
                    Modifier.fillMaxSize()
                        .background(
                            if (scrimColor == Unspecified) scheme.scrim.withAlpha(0.32f)
                            else scrimColor
                        )
                        .graphicsLayer {
                            val openFrac = drawerState.openness
                            val back = (overlay?.backProgress?.value ?: 0f).coerceIn(0f, 1f)
                            alpha = openFrac * (1f - 0.35f * back)
                        }
                )
            },
        ) {
            val overlay = LocalOverlay.current
            Box(Modifier.fillMaxSize()) {
                Box(
                    Modifier.align(Alignment.CenterStart)
                        .onSizeChanged { w, _ -> if (w > 0) sheetWidthPx = w.toFloat() }
                        .offset {
                            val rtl = dir.value == LayoutDirection.Rtl
                            val fallback = if (rtl) defaultWidthPx else -defaultWidthPx
                            val o =
                                drawerState.currentOffset.let { if (it.isNaN()) fallback else it }
                            val back = (overlay?.backProgress?.value ?: 0f) * 48f * density
                            Offset(if (rtl) o + back else o - back, 0f)
                        }
                        .anchoredDraggable(
                            state = drawerState.anchoredDraggableState,
                            orientation = Orientation.Horizontal,
                            enabled = gesturesEnabled,
                            applyTranslation = false,
                        )
                        .consumeTouches()
                ) {
                    drawerContent()
                }
            }
        }
    }
}

/**
 * Container sheet for a [ModalNavigationDrawer] (Compose's `ModalDrawerSheet`):
 * `surfaceContainerLow` background, 16 dp rounded end corners ([DrawerDefaults.ModalShape]), 1 dp
 * shadow elevation, and 240–360 dp width.
 *
 * When [windowInsets] is `true` (the default), status-bar and navigation-bar padding is applied
 * inside the surface so the sheet background extends edge to edge behind system bars while drawer
 * items stay clear of them.
 *
 * @param modifier Modifier applied to the sheet [Surface] (`@Once`).
 * @param drawerShape Outline shape; defaults to [DrawerDefaults.ModalShape] (`@Once`).
 * @param drawerContainerColor Container ARGB color, or [Unspecified] for `surfaceContainerLow`
 *   (live).
 * @param drawerContentColor Content ARGB color provided via [crow.ui.LocalContentColor], or
 *   [Unspecified] to derive from [drawerContainerColor] (live).
 * @param drawerTonalElevation Tonal elevation passed to [Surface] (applies only when container
 *   color resolves to `surface`) (`@Once`).
 * @param windowInsets Whether to apply status-bar and navigation-bar inset padding (`@Once`).
 * @param content Vertical column content rendered inside the sheet (`@Once`).
 */
@Ui
public fun ModalDrawerSheet(
    @Once modifier: Modifier = Modifier,
    @Once drawerShape: Shape = DrawerDefaults.ModalShape,
    drawerContainerColor: Int = Unspecified,
    drawerContentColor: Int = Unspecified,
    @Once drawerTonalElevation: Dp = 0.dp,
    @Once windowInsets: Boolean = true,
    @Once content: @Ui () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier =
            modifier
                .sizeIn(
                    minWidth = DrawerDefaults.MinimumDrawerWidth,
                    maxWidth = DrawerDefaults.MaximumDrawerWidth,
                )
                .fillMaxSize(),
        shape = drawerShape,
        color =
            if (drawerContainerColor == Unspecified) scheme.surfaceContainerLow
            else drawerContainerColor,
        contentColor = drawerContentColor,
        tonalElevation = drawerTonalElevation,
        shadowElevation = DrawerDefaults.ModalDrawerElevation,
    ) {
        Column(
            Modifier.fillMaxSize()
                .let { if (windowInsets) it.statusBarsPadding().navigationBarsPadding() else it }
                .padding(vertical = 12.dp)
        ) {
            content()
        }
    }
}

/**
 * Container sheet for a [PermanentNavigationDrawer] or expanded [NavigationSuiteScaffold]
 * (Compose's `PermanentDrawerSheet`): `surface` background, flush rectangular shape
 * ([DrawerDefaults.PermanentShape]), 0 dp shadow elevation, and 240–360 dp width.
 *
 * @param modifier Modifier applied to the sheet [Surface] (`@Once`).
 * @param drawerShape Outline shape; defaults to [DrawerDefaults.PermanentShape] (`@Once`).
 * @param drawerContainerColor Container ARGB color, or [Unspecified] for `surface` (live).
 * @param drawerContentColor Content ARGB color provided via [crow.ui.LocalContentColor], or
 *   [Unspecified] to derive from [drawerContainerColor] (live).
 * @param drawerTonalElevation Tonal elevation passed to [Surface] (`@Once`).
 * @param windowInsets Whether to apply status-bar and navigation-bar inset padding (`@Once`).
 * @param content Vertical column content rendered inside the sheet (`@Once`).
 */
@Ui
public fun PermanentDrawerSheet(
    @Once modifier: Modifier = Modifier,
    @Once drawerShape: Shape = DrawerDefaults.PermanentShape,
    drawerContainerColor: Int = Unspecified,
    drawerContentColor: Int = Unspecified,
    @Once drawerTonalElevation: Dp = 0.dp,
    @Once windowInsets: Boolean = true,
    @Once content: @Ui () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier =
            modifier
                .sizeIn(
                    minWidth = DrawerDefaults.MinimumDrawerWidth,
                    maxWidth = DrawerDefaults.MaximumDrawerWidth,
                )
                .fillMaxSize(),
        shape = drawerShape,
        color = if (drawerContainerColor == Unspecified) scheme.surface else drawerContainerColor,
        contentColor = drawerContentColor,
        tonalElevation = drawerTonalElevation,
        shadowElevation = DrawerDefaults.PermanentDrawerElevation,
    ) {
        Column(
            Modifier.fillMaxSize()
                .let { if (windowInsets) it.statusBarsPadding().navigationBarsPadding() else it }
                .padding(vertical = 12.dp)
        ) {
            content()
        }
    }
}

/**
 * A Material 3 permanent navigation drawer (Compose's `PermanentNavigationDrawer`) for expanded
 * windows such as tablets in landscape and wide Android windows: places [drawerContent] (typically
 * a [PermanentDrawerSheet]) permanently alongside [content] in a full-size row.
 *
 * @param drawerContent Side sheet slot (`@Once`).
 * @param modifier Modifier applied to the outer row (`@Once`).
 * @param content Main screen content filling the remaining width (`@Once`).
 */
@Ui
public fun PermanentNavigationDrawer(
    @Once drawerContent: @Ui () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once content: @Ui () -> Unit,
) {
    Row(modifier.fillMaxSize()) {
        drawerContent()
        Box(Modifier.weight(1f).fillMaxSize()) {
            content()
        }
    }
}

/**
 * A single destination inside a [ModalDrawerSheet] or [PermanentDrawerSheet] (Compose's
 * `NavigationDrawerItem`): 56 dp tall stadium pill with an optional leading [icon], [label] in
 * `labelLarge`, and an optional trailing [badge].
 *
 * Built over headless [ToggleBase] with role [LNode.ROLE_TAB] and semantic `selected` state (never
 * `checked`), animating its `secondaryContainer` pill fill and content colors via [style].
 *
 * @param label Destination label slot styled with `MaterialTheme.typography.labelLarge`.
 * @param selected Whether this destination is currently active (live).
 * @param onClick Invoked when the item is clicked (`@Once`).
 * @param modifier Modifier applied to the 56 dp pill container (`@Once`).
 * @param icon Optional leading icon slot (`@Once`).
 * @param badge Optional trailing badge slot (`@Once`).
 * @param enabled Whether the item accepts input (live).
 * @param interaction Interaction state holder (`@Once`).
 * @param style Crow style; defaults to [NavigationDrawerItemDefaults.Item] (`@Once`).
 */
@Ui
public fun NavigationDrawerItem(
    label: @Ui () -> Unit,
    selected: Boolean,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once icon: (@Ui () -> Unit)? = null,
    @Once badge: (@Ui () -> Unit)? = null,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
    @Once style: Style = NavigationDrawerItemDefaults.Item,
) {
    ToggleBase(
        checked = selected,
        onCheckedChange = { onClick() },
        modifier = modifier.fillMaxWidth().height(NavigationDrawerItemDefaults.Height),
        style = style,
        enabled = enabled,
        interaction = interaction,
        role = LNode.ROLE_TAB,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Box(Modifier.padding(end = 12.dp), contentAlignment = Alignment.Center) {
                    icon()
                }
            }
            Box(Modifier.weight(1f)) {
                LocalTextStyle(MaterialTheme.typography.labelLarge) {
                    label()
                }
            }
            if (badge != null) {
                Box(Modifier.padding(start = 12.dp), contentAlignment = Alignment.Center) {
                    badge()
                }
            }
        }
    }
}
