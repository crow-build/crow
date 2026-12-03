package crow.material3

import crow.color.withAlpha
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.derived
import crow.signals.untrack
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.DialogBase
import crow.ui.Dp
import crow.ui.LocalContentColor
import crow.ui.LocalOverlay
import crow.ui.LocalTextStyle
import crow.ui.Modifier
import crow.ui.OverlayProperties
import crow.ui.PaneKind
import crow.ui.Row
import crow.ui.Shape
import crow.ui.Unspecified
import crow.ui.align
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.graphicsLayer
import crow.ui.padding
import crow.ui.widthIn

/**
 * Default tokens for Material 3 dialogs ([AlertDialog] and [BasicAlertDialog]).
 *
 * Color properties read from [MaterialTheme.colorScheme]; read them inside a tracked scope so theme
 * switches recolor an open dialog in place without remounting.
 */
public object AlertDialogDefaults {
    /** Minimum width of a Material 3 basic dialog container (280 dp). */
    public val MinWidth: Dp = 280.dp

    /** Maximum width of a Material 3 basic dialog container (560 dp). */
    public val MaxWidth: Dp = 560.dp

    /**
     * Default tonal elevation for an alert dialog (0 dp; [containerColor] already uses
     * `surfaceContainerHigh`).
     */
    public val TonalElevation: Dp = 0.dp

    /** Default shadow elevation for an alert dialog container (6 dp, M3 level 3). */
    public val ShadowElevation: Dp = 6.dp

    /** Default dialog shape (`MaterialTheme.shapes.extraLarge`, 28 dp rounded corners). */
    public val shape: Shape
        get() = MaterialTheme.shapes.extraLarge

    /**
     * Default container color (`surfaceContainerHigh`). Read inside a tracked scope to follow theme
     * switches.
     */
    public val containerColor: Int
        get() = MaterialTheme.colorScheme.surfaceContainerHigh

    /** Default icon tint (`secondary`). Read inside a tracked scope to follow theme switches. */
    public val iconContentColor: Int
        get() = MaterialTheme.colorScheme.secondary

    /** Default title color (`onSurface`). Read inside a tracked scope to follow theme switches. */
    public val titleContentColor: Int
        get() = MaterialTheme.colorScheme.onSurface

    /**
     * Default supporting text color (`onSurfaceVariant`). Read inside a tracked scope to follow
     * theme switches.
     */
    public val textContentColor: Int
        get() = MaterialTheme.colorScheme.onSurfaceVariant

    /**
     * Default scrim color (`scrim` at 32% opacity). Read inside a tracked scope to follow theme
     * switches.
     */
    public val scrimColor: Int
        get() = MaterialTheme.colorScheme.scrim.withAlpha(0.32f)
}

/**
 * A Material 3 basic alert dialog container built on core's [DialogBase] (rendered in the host
 * view's overlay layer).
 *
 * Use this when you need a custom dialog surface (such as a picker or form) that still gets
 * Material 3's modal scrim, 24 dp screen-edge margins, layer-phase enter/exit scale-and-fade motion
 * driven by [crow.ui.OverlayScope.progress], predictive-back shrink, focus trapping, and back /
 * Escape / outside-tap dismissal. For standard confirmation dialogs with an icon, title, body text,
 * and action buttons, prefer [AlertDialog].
 *
 * Prefer passing a reactive [open] state (`BasicAlertDialog(open = showDialog, ...)`) instead of
 * wrapping the call in `if (showDialog)`: keeping the node mounted across `open = false` lets the
 * exit spring run and lets reopening mid-exit reverse cleanly.
 *
 * @param open Whether the dialog is open (live).
 * @param onDismissRequest Invoked when the user taps outside or presses Back/Escape (`@Once`).
 * @param modifier Modifier applied to the dialog content wrapper inside the 24 dp margin (`@Once`).
 * @param properties Overlay modality, dismissal, and accessibility pane-title configuration
 *   (`@Once`).
 * @param scrimColor Dimming scrim ARGB color, or [Unspecified] for `scrim` at 32% opacity (live).
 * @param content Custom dialog surface content (`@Once`).
 */
@Ui
public fun BasicAlertDialog(
    open: Boolean = true,
    @Once onDismissRequest: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once
    properties: OverlayProperties =
        OverlayProperties(paneTitle = "Dialog", paneKind = PaneKind.Dialog),
    scrimColor: Int = Unspecified,
    @Once content: @Ui () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    DialogBase(
        open = open,
        onDismissRequest = onDismissRequest,
        properties = properties,
        scrim = {
            val overlay = LocalOverlay.current
            Box(
                Modifier.fillMaxSize()
                    .background(
                        if (scrimColor == Unspecified) scheme.scrim.withAlpha(0.32f) else scrimColor
                    )
                    .graphicsLayer {
                        val p = (overlay?.progress?.value ?: 1f).coerceIn(0f, 1f)
                        val back = (overlay?.backProgress?.value ?: 0f).coerceIn(0f, 1f)
                        alpha = p * (1f - 0.25f * back)
                    }
            )
        },
        transition = {
            Modifier
        }, // Draws its own motion from the overlay's progress below, so no default transition
           // stacks on it.
    ) {
        val overlay = LocalOverlay.current
        // 24 dp outer margin keeps wide dialogs clear of narrow phone edges while staying inside
        // DialogBase's safe-drawing centered container.
        Box(
            Modifier.padding(24.dp).then(modifier).graphicsLayer {
                val p = (overlay?.progress?.value ?: 1f).coerceIn(0f, 1f)
                val back = (overlay?.backProgress?.value ?: 0f).coerceIn(0f, 1f)
                alpha = p * (1f - 0.15f * back)
                val enterScale = 0.9f + 0.1f * p
                scale = enterScale * (1f - 0.08f * back)
            }
        ) {
            content()
        }
    }
}

/**
 * A Material 3 alert dialog built on [BasicAlertDialog] and core's [DialogBase] (rendered in the
 * host view's overlay layer).
 *
 * Displays a `surfaceContainerHigh` [Surface] with 28 dp corners (`extraLarge`), 280–560 dp width,
 * 24 dp internal padding, optional centered [icon] (`secondary`), [title] (`headlineSmall`,
 * centered when [icon] is present and start-aligned otherwise), supporting [text] (`bodyMedium`,
 * `onSurfaceVariant`), and an end-aligned action row containing [dismissButton] and [confirmButton]
 * (`labelLarge`, `primary`).
 *
 * Prefer passing a reactive [open] state (`AlertDialog(open = showDialog, ...)`) so the M3
 * scale-and-fade enter and exit motion runs in the layer phase via [crow.ui.OverlayScope.progress]
 * without tearing down the dialog abruptly.
 *
 * ```kotlin
 * var showDialog by signal(false)
 * AlertDialog(
 *     open = showDialog,
 *     onDismissRequest = { showDialog = false },
 *     title = { Text("Discard draft?") },
 *     text = { Text("Your unsaved changes will be lost.") },
 *     confirmButton = { TextButton(onClick = { showDialog = false }) { Text("Discard") } },
 *     dismissButton = { TextButton(onClick = { showDialog = false }) { Text("Cancel") } },
 * )
 * ```
 *
 * @param open Whether the dialog is open (live).
 * @param onDismissRequest Invoked when the user taps outside or presses Back/Escape (`@Once`).
 * @param confirmButton Primary action button slot, typically a [TextButton] (`@Once`).
 * @param modifier Modifier applied to the dialog wrapper (`@Once`).
 * @param dismissButton Optional secondary action button placed before [confirmButton] (`@Once`).
 * @param icon Optional icon displayed centered above [title] (`@Once`).
 * @param title Optional heading displayed above [text] (`@Once`).
 * @param text Optional body copy slot (`@Once`).
 * @param shape Dialog container shape; defaults to [AlertDialogDefaults.shape] (`@Once`).
 * @param containerColor Container ARGB color, or [Unspecified] for `surfaceContainerHigh` (live).
 * @param iconContentColor [icon] tint ARGB color, or [Unspecified] for `secondary` (live).
 * @param titleContentColor [title] ARGB color, or [Unspecified] for `onSurface` (live).
 * @param textContentColor [text] ARGB color, or [Unspecified] for `onSurfaceVariant` (live).
 * @param tonalElevation Tonal elevation passed to [Surface] (applies only when container color
 *   resolves to `surface`) (`@Once`).
 * @param properties Overlay modality, dismissal, and accessibility pane-title configuration
 *   (`@Once`).
 */
@Ui
public fun AlertDialog(
    open: Boolean = true,
    @Once onDismissRequest: () -> Unit,
    @Once confirmButton: @Ui () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once dismissButton: (@Ui () -> Unit)? = null,
    @Once icon: (@Ui () -> Unit)? = null,
    @Once title: (@Ui () -> Unit)? = null,
    @Once text: (@Ui () -> Unit)? = null,
    @Once shape: Shape = AlertDialogDefaults.shape,
    containerColor: Int = Unspecified,
    iconContentColor: Int = Unspecified,
    titleContentColor: Int = Unspecified,
    textContentColor: Int = Unspecified,
    @Once tonalElevation: Dp = AlertDialogDefaults.TonalElevation,
    @Once
    properties: OverlayProperties =
        OverlayProperties(paneTitle = "Dialog", paneKind = PaneKind.Dialog),
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val resolvedIconColor: Read<Int> = derived {
        if (iconContentColor == Unspecified) scheme.secondary else iconContentColor
    }
    val resolvedTitleColor: Read<Int> = derived {
        if (titleContentColor == Unspecified) scheme.onSurface else titleContentColor
    }
    val resolvedTextColor: Read<Int> = derived {
        if (textContentColor == Unspecified) scheme.onSurfaceVariant else textContentColor
    }
    val resolvedActionColor: Read<Int> = derived { scheme.primary }

    BasicAlertDialog(
        open = open,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        properties = properties,
    ) {
        Surface(
            shape = shape,
            color =
                if (containerColor == Unspecified) scheme.surfaceContainerHigh else containerColor,
            tonalElevation = tonalElevation,
            shadowElevation = AlertDialogDefaults.ShadowElevation,
        ) {
            Column(
                Modifier.widthIn(
                        min = AlertDialogDefaults.MinWidth,
                        max = AlertDialogDefaults.MaxWidth,
                    )
                    .padding(24.dp)
            ) {
                if (icon != null) {
                    Box(Modifier.align(Alignment.CenterHorizontally).padding(bottom = 16.dp)) {
                        LocalContentColor(resolvedIconColor) {
                            icon()
                        }
                    }
                }
                if (title != null) {
                    val titleAlign =
                        if (icon != null) Alignment.CenterHorizontally else Alignment.Start
                    val titleBottomPad = if (text != null) 16.dp else 24.dp
                    Box(Modifier.align(titleAlign).padding(bottom = titleBottomPad)) {
                        LocalContentColor(resolvedTitleColor) {
                            LocalTextStyle(untrack { typography.headlineSmall }) {
                                title()
                            }
                        }
                    }
                }
                if (text != null) {
                    Box(Modifier.align(Alignment.Start).padding(bottom = 24.dp)) {
                        LocalContentColor(resolvedTextColor) {
                            LocalTextStyle(untrack { typography.bodyMedium }) {
                                text()
                            }
                        }
                    }
                }
                Row(
                    Modifier.align(Alignment.End),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LocalContentColor(resolvedActionColor) {
                        LocalTextStyle(untrack { typography.labelLarge }) {
                            if (dismissButton != null) {
                                dismissButton()
                            }
                            confirmButton()
                        }
                    }
                }
            }
        }
    }
}
