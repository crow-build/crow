package crow.material3

import crow.color.withAlpha
import crow.runtime.Once
import crow.runtime.Ui
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.Modifier
import crow.ui.OverlayProperties
import crow.ui.PaneKind
import crow.ui.RoundedCornerShape
import crow.ui.Shape
import crow.ui.SheetBase
import crow.ui.SheetDetent
import crow.ui.SheetScrim
import crow.ui.SheetState
import crow.ui.Unspecified
import crow.ui.align
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.routeSheetState
import crow.ui.semantics
import crow.ui.size
import crow.ui.weight
import crow.ui.widthIn

/**
 * Default tokens and components for Material 3 bottom sheets ([ModalBottomSheet]).
 *
 * Color properties read from [MaterialTheme.colorScheme]; read them inside a tracked scope so theme
 * switches recolor an open sheet in place without remounting.
 */
public object BottomSheetDefaults {
    /** Maximum width of a modal bottom sheet on wide windows (640 dp). */
    public val SheetMaxWidth: Dp = 640.dp

    /** Default shape of a modal bottom sheet: 28 dp rounded top corners and a flush bottom edge. */
    public val ExpandedShape: Shape =
        RoundedCornerShape(
            topStart = 28.dp,
            topEnd = 28.dp,
            bottomEnd = 0.dp,
            bottomStart = 0.dp,
        )

    /** Default shadow elevation for a modal bottom sheet container (1 dp, M3 level 1). */
    public val Elevation: Dp = 1.dp

    /**
     * Default container color (`surfaceContainerLow`). Read inside a tracked scope to follow theme
     * switches.
     */
    public val ContainerColor: Int
        get() = MaterialTheme.colorScheme.surfaceContainerLow

    /**
     * Default scrim color (`scrim` at 32% opacity). Read inside a tracked scope to follow theme
     * switches.
     */
    public val ScrimColor: Int
        get() = MaterialTheme.colorScheme.scrim.withAlpha(0.32f)

    /**
     * Material 3's standard drag handle: a 32 × 4 dp pill in `onSurfaceVariant` at 40% opacity with
     * 22 dp vertical padding, labeled `"Drag handle"` for accessibility services.
     *
     * Pass `dragHandle = null` to [ModalBottomSheet] to omit it.
     */
    @Ui
    public fun DragHandle(
        @Once modifier: Modifier = Modifier,
        @Once width: Dp = 32.dp,
        @Once height: Dp = 4.dp,
        @Once shape: Shape = RoundedCornerShape(999.dp),
        color: Int = Unspecified,
    ) {
        val scheme = MaterialTheme.colorScheme
        Box(modifier.semantics { contentDescription = "Drag handle" }.padding(vertical = 22.dp)) {
            Box(
                Modifier.size(width, height)
                    .background(
                        if (color == Unspecified) scheme.onSurfaceVariant.withAlpha(0.4f)
                        else color,
                        shape,
                    )
            )
        }
    }
}

/**
 * Creates a [SheetState] configured for Material 3's [ModalBottomSheet].
 *
 * By default the sheet opens to half-height ([SheetDetent.Medium]) and expands to full-height
 * ([SheetDetent.Fraction]`(1f)`). Set [skipPartiallyExpanded] to `true` when the sheet should go
 * straight to full height without stopping at half-height. Set [dismissible] to `false` to prevent
 * dragging away, outside taps, or back presses from dismissing it.
 */
public fun rememberModalBottomSheetState(
    skipPartiallyExpanded: Boolean = false,
    dismissible: Boolean = true,
): SheetState =
    SheetState(
        detents =
            if (skipPartiallyExpanded) {
                listOf(SheetDetent.Fraction(1f))
            } else {
                listOf(SheetDetent.Medium, SheetDetent.Fraction(1f))
            },
        dismissible = dismissible,
    )

/**
 * A Material 3 modal bottom sheet (Compose's `ModalBottomSheet`) built on core's [SheetBase]
 * (rendered in the host view's overlay layer).
 *
 * Rises from the bottom of the window to [sheetState]'s detents, follows drags and flings in the
 * layer phase, hands off nested scrolling with lists inside [content], dims the screen behind it
 * with [scrimColor], and dismisses on outside taps or back presses via [onDismissRequest] when
 * [SheetState.dismissible] is `true`. When [dragHandle] is non-null, TalkBack expand, collapse, and
 * dismiss accessibility actions are attached to the handle container.
 *
 * On wide windows the sheet is centered and capped at [sheetMaxWidth] (640 dp by default). The
 * container's background reaches the window's bottom edge behind the system navigation bar while
 * [content] is padded above it via `navigationBarsPadding()`.
 *
 * ```kotlin
 * val sheetState = rememberModalBottomSheetState()
 * Button(onClick = { sheetState.show() }) { Text("Open sheet") }
 * ModalBottomSheet(
 *     onDismissRequest = { sheetState.hide() },
 *     sheetState = sheetState,
 * ) {
 *     Column(Modifier.padding(16.dp)) { Text("Sheet content") }
 * }
 * ```
 *
 * @param onDismissRequest Invoked when the user dismisses via scrim tap, back press, or drag
 *   (`@Once`).
 * @param modifier Modifier applied to the sheet container (`@Once`).
 * @param sheetState Hoisted [SheetState] driving detents and open/closed transitions (`@Once`).
 * @param sheetMaxWidth Maximum width cap on wide windows (`@Once`).
 * @param shape Sheet outline shape; defaults to [BottomSheetDefaults.ExpandedShape] (`@Once`).
 * @param containerColor Container ARGB color, or [Unspecified] for `surfaceContainerLow` (live).
 * @param contentColor Foreground ARGB color provided via [crow.ui.LocalContentColor], or
 *   [Unspecified] to derive from [containerColor] (live).
 * @param tonalElevation Tonal elevation passed to [Surface] (applies only when container color
 *   resolves to `surface`) (`@Once`).
 * @param scrimColor Dimming scrim ARGB color, or [Unspecified] for `scrim` at 32% opacity (live).
 * @param dragHandle Optional drag handle slot; pass `null` to omit (`@Once`).
 * @param content Sheet body content placed below [dragHandle] (`@Once`).
 */
@Ui
public fun ModalBottomSheet(
    @Once onDismissRequest: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once sheetState: SheetState = rememberModalBottomSheetState(),
    @Once sheetMaxWidth: Dp = BottomSheetDefaults.SheetMaxWidth,
    @Once shape: Shape = BottomSheetDefaults.ExpandedShape,
    containerColor: Int = Unspecified,
    contentColor: Int = Unspecified,
    @Once tonalElevation: Dp = 0.dp,
    scrimColor: Int = Unspecified,
    @Once dragHandle: (@Ui () -> Unit)? = { BottomSheetDefaults.DragHandle() },
    @Once content: @Ui () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val properties =
        OverlayProperties(
            dismissOnOutsideTap = sheetState.dismissible,
            dismissOnBack = sheetState.dismissible,
            paneTitle = "Bottom sheet",
            paneKind = PaneKind.Sheet,
        )
    SheetBase(
        state = sheetState,
        onDismissRequest = onDismissRequest,
        modifier = modifier.align(Alignment.TopCenter).widthIn(max = sheetMaxWidth),
        properties = properties,
        scrim = {
            SheetScrim(
                sheetState,
                if (scrimColor == Unspecified) BottomSheetDefaults.ScrimColor else scrimColor,
            )
        },
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            shape = shape,
            color =
                if (containerColor == Unspecified) scheme.surfaceContainerLow else containerColor,
            contentColor = contentColor,
            tonalElevation = tonalElevation,
            shadowElevation = BottomSheetDefaults.Elevation,
        ) {
            Column(Modifier.fillMaxSize()) {
                if (dragHandle != null) {
                    // The handle is how TalkBack users move the sheet: expand, collapse, dismiss.
                    Box(
                        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
                            expand(available = { sheetState.canExpand }) {
                                sheetState.expand()
                                true
                            }
                            collapse(
                                available = { sheetState.isExpanded && sheetState.detents.size > 1 }
                            ) {
                                sheetState.collapse()
                                true
                            }
                            if (sheetState.dismissible)
                                dismiss {
                                    onDismissRequest()
                                    true
                                }
                        },
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        dragHandle()
                    }
                }
                // Bounded by weight(1f) so scrollable lists inside content hand off to the sheet;
                // navigationBarsPadding keeps content clear of the gesture bar while Surface fills
                // behind it.
                Box(Modifier.fillMaxWidth().weight(1f).navigationBarsPadding()) {
                    content()
                }
            }
        }
    }
}

/**
 * Presents a `Presentation.Sheet` route in `RouterHost` as a Material 3 [ModalBottomSheet], synced
 * with the enclosing route entry via [routeSheetState].
 *
 * Dismissing by drag, scrim tap, Escape, or back finishes only this sheet entry; popping the route
 * programmatically (`router.back()`, `router.dismiss()`, or a route guard) animates the sheet down
 * before disposing the entry.
 */
@Ui
public fun ModalBottomSheetPresenter(
    @Once detents: List<SheetDetent> = listOf(SheetDetent.Medium, SheetDetent.Large),
    @Once dismissible: Boolean = true,
    @Once dragHandle: (@Ui () -> Unit)? = { BottomSheetDefaults.DragHandle() },
    @Once content: @Ui () -> Unit,
) {
    val state = routeSheetState(detents, dismissible)
    ModalBottomSheet(
        onDismissRequest = { state.hide() },
        sheetState = state,
        dragHandle = dragHandle,
        content = content,
    )
}
