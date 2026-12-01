package crow.material3

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.derived
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.LocalContentColor
import crow.ui.LocalOverlay
import crow.ui.LocalTextStyle
import crow.ui.Modifier
import crow.ui.OverlayScope
import crow.ui.PopupAlignment
import crow.ui.PopupSide
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Shape
import crow.ui.TooltipBase
import crow.ui.TooltipState
import crow.ui.Unspecified
import crow.ui.consumeTouches
import crow.ui.dp
import crow.ui.graphicsLayer
import crow.ui.padding
import crow.ui.sizeIn
import crow.ui.tooltipState
import crow.ui.widthIn
import kotlin.time.Duration

/**
 * Colors used by [RichTooltip]. Any role left as [Unspecified] resolves reactively from
 * [MaterialTheme.colorScheme] so theme switches recolor an open tooltip in place.
 *
 * @param containerColor Tooltip container ARGB color (`surfaceContainer` when [Unspecified]).
 * @param contentColor Body text ARGB color (`onSurfaceVariant` when [Unspecified]).
 * @param titleContentColor Optional title ARGB color (`onSurfaceVariant` when [Unspecified]).
 * @param actionContentColor Optional action row ARGB color (`primary` when [Unspecified]).
 */
public class RichTooltipColors(
    public val containerColor: Int = Unspecified,
    public val contentColor: Int = Unspecified,
    public val titleContentColor: Int = Unspecified,
    public val actionContentColor: Int = Unspecified,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RichTooltipColors) return false
        return containerColor == other.containerColor &&
            contentColor == other.contentColor &&
            titleContentColor == other.titleContentColor &&
            actionContentColor == other.actionContentColor
    }

    override fun hashCode(): Int {
        var result = containerColor
        result = 31 * result + contentColor
        result = 31 * result + titleContentColor
        result = 31 * result + actionContentColor
        return result
    }
}

/**
 * Default tokens for Material 3 tooltips ([PlainTooltip] and [RichTooltip]).
 *
 * Color properties read from [MaterialTheme.colorScheme]; read them inside a tracked scope so theme
 * switches recolor an open tooltip in place without remounting.
 */
public object TooltipDefaults {
    /** Shape of a plain tooltip container (4 dp rounded corners). */
    public val PlainTooltipContainerShape: Shape = RoundedCornerShape(4.dp)

    /** Minimum height of a plain tooltip container (24 dp). */
    public val PlainTooltipMinHeight: Dp = 24.dp

    /** Maximum width of a plain tooltip container (200 dp). */
    public val PlainTooltipMaxWidth: Dp = 200.dp

    /** Horizontal content padding inside a plain tooltip (8 dp). */
    public val PlainTooltipHorizontalPadding: Dp = 8.dp

    /** Vertical content padding inside a plain tooltip (4 dp). */
    public val PlainTooltipVerticalPadding: Dp = 4.dp

    /** Default gap between a plain tooltip and its anchor (4 dp). */
    public val PlainTooltipSpacing: Dp = 4.dp

    /** Default accessibility pane title announced by TalkBack for a plain tooltip. */
    public const val PlainTooltipPaneTitle: String = "Tooltip"

    /**
     * Default container color for [PlainTooltip] (`inverseSurface`). Read inside a tracked scope.
     */
    public val plainTooltipContainerColor: Int
        get() = MaterialTheme.colorScheme.inverseSurface

    /**
     * Default content color for [PlainTooltip] (`inverseOnSurface`). Read inside a tracked scope.
     */
    public val plainTooltipContentColor: Int
        get() = MaterialTheme.colorScheme.inverseOnSurface

    /** Shape of a rich tooltip container (12 dp rounded corners). */
    public val RichTooltipContainerShape: Shape = RoundedCornerShape(12.dp)

    /** Maximum width of a rich tooltip container (320 dp). */
    public val RichTooltipMaxWidth: Dp = 320.dp

    /** Default shadow elevation for a rich tooltip container (3 dp, M3 level 2). */
    public val RichTooltipShadowElevation: Dp = 3.dp

    /** Default gap between a rich tooltip and its anchor (4 dp). */
    public val RichTooltipSpacing: Dp = 4.dp

    /** Default accessibility pane title announced by TalkBack for a rich tooltip. */
    public const val RichTooltipPaneTitle: String = "Rich tooltip"

    /**
     * Creates a [RichTooltipColors] overriding any subset of roles. Unspecified roles resolve
     * reactively from [MaterialTheme.colorScheme] (`surfaceContainer`, `onSurfaceVariant`,
     * `onSurfaceVariant`, and `primary`).
     */
    public fun richTooltipColors(
        containerColor: Int = Unspecified,
        contentColor: Int = Unspecified,
        titleContentColor: Int = Unspecified,
        actionContentColor: Int = Unspecified,
    ): RichTooltipColors =
        RichTooltipColors(
            containerColor = containerColor,
            contentColor = contentColor,
            titleContentColor = titleContentColor,
            actionContentColor = actionContentColor,
        )
}

/**
 * Creates a [TooltipState] preconfigured for [RichTooltip] with `hasControls = true` so Android's
 * "Time to take action" accessibility timeout applies when non-persistent. When [isPersistent] is
 * `true` (the default for rich tooltips with actions), the tooltip stays open until dismissed.
 */
@Ui
public fun richTooltipState(
    initialVisible: Boolean = false,
    isPersistent: Boolean = true,
    timeout: Duration = TooltipState.DEFAULT_TIMEOUT,
): TooltipState =
    tooltipState(
        initialVisible = initialVisible,
        timeout = if (isPersistent) Duration.INFINITE else timeout,
        hasControls = true,
    )

/**
 * A Material 3 plain tooltip built on core's [TooltipBase] (rendered in the host view's overlay
 * layer): a compact, transient label shown above [anchor] (flipping below near the top edge) on
 * long press, pointer hover, or keyboard focus via `Modifier.tooltipTrigger(state)`.
 *
 * Uses M3 plain-tooltip tokens (`inverseSurface` container, `inverseOnSurface` `bodySmall` text, 4
 * dp corners, minimum 24 dp height, 8 × 4 dp padding, maximum 200 dp width, 4 dp above the anchor),
 * fades and scales in from 0.8 in the layer phase, sets an accessibility [paneTitle], and never
 * takes focus.
 *
 * @param state Hoisted [TooltipState] shared with `Modifier.tooltipTrigger(state)` (`@Once`).
 * @param anchor [AnchorRef] attached to the trigger node via `Modifier.anchor(anchor)` (`@Once`).
 * @param modifier Modifier applied to the tooltip [Surface] (`@Once`).
 * @param shape Container shape; defaults to [TooltipDefaults.PlainTooltipContainerShape] (`@Once`).
 * @param containerColor Container ARGB color, or [Unspecified] for `inverseSurface` (live).
 * @param contentColor Text ARGB color, or [Unspecified] for `inverseOnSurface` (live).
 * @param side Preferred side of [anchor] (`@Once`).
 * @param alignment Cross-axis alignment relative to [anchor] (`@Once`).
 * @param gap Spacing between [anchor] and the tooltip (`@Once`).
 * @param paneTitle Accessibility pane title announced when shown (`@Once`).
 * @param content Short tooltip label slot styled with `bodySmall` (`@Once`).
 */
@Ui
public fun PlainTooltip(
    @Once state: TooltipState,
    @Once anchor: AnchorRef,
    @Once modifier: Modifier = Modifier,
    @Once shape: Shape = TooltipDefaults.PlainTooltipContainerShape,
    containerColor: Int = Unspecified,
    contentColor: Int = Unspecified,
    @Once side: PopupSide = PopupSide.Above,
    @Once alignment: PopupAlignment = PopupAlignment.Center,
    @Once gap: Dp = TooltipDefaults.PlainTooltipSpacing,
    @Once paneTitle: String = TooltipDefaults.PlainTooltipPaneTitle,
    @Once content: @Ui () -> Unit,
) {
    TooltipBase(
        state = state,
        anchor = anchor,
        side = side,
        alignment = alignment,
        gap = gap,
        paneTitle = paneTitle,
    ) {
        val scheme = MaterialTheme.colorScheme
        val typography = MaterialTheme.typography
        val overlay = LocalOverlay.current
        Surface(
            modifier =
                modifier
                    .tooltipTransition(overlay)
                    .consumeTouches()
                    .sizeIn(
                        minHeight = TooltipDefaults.PlainTooltipMinHeight,
                        maxWidth = TooltipDefaults.PlainTooltipMaxWidth,
                    ),
            shape = shape,
            color = if (containerColor == Unspecified) scheme.inverseSurface else containerColor,
            contentColor =
                if (contentColor == Unspecified) scheme.inverseOnSurface else contentColor,
        ) {
            Box(
                modifier =
                    Modifier.sizeIn(minHeight = TooltipDefaults.PlainTooltipMinHeight)
                        .padding(
                            horizontal = TooltipDefaults.PlainTooltipHorizontalPadding,
                            vertical = TooltipDefaults.PlainTooltipVerticalPadding,
                        ),
                contentAlignment = Alignment.Center,
            ) {
                LocalTextStyle(typography.bodySmall) {
                    content()
                }
            }
        }
    }
}

/**
 * A Material 3 rich tooltip built on core's [TooltipBase] (rendered in the host view's overlay
 * layer): an elevated container (`surfaceContainer`, 12 dp corners, up to 320 dp wide) with an
 * optional [title] subhead (`titleSmall`), body [text] (`bodyMedium`), and an optional [action] row
 * of text buttons (`labelLarge`, `primary`).
 *
 * When [action] is provided, [persistent] defaults to `true` so the tooltip remains visible until
 * dismissed (by tapping an action, tapping outside, pressing Back/Escape, or calling
 * `state.dismiss()`), and `hasControls = true` is forwarded to [state]'s timeout scaler so
 * Android's "Time to take action" accessibility timeout applies whenever a finite timeout is used.
 * Fades and scales in from 0.8 in the layer phase, sets an accessibility [paneTitle], and never
 * takes focus.
 *
 * @param state Hoisted [TooltipState] (typically from [richTooltipState]) (`@Once`).
 * @param anchor [AnchorRef] attached to the trigger node (`@Once`).
 * @param modifier Modifier applied to the tooltip [Surface] (`@Once`).
 * @param title Optional subhead slot styled with `titleSmall` (`@Once`).
 * @param action Optional action row slot styled with `labelLarge` (`@Once`).
 * @param colors Role color overrides; defaults to [TooltipDefaults.richTooltipColors] (`@Once`).
 * @param shape Container shape; defaults to [TooltipDefaults.RichTooltipContainerShape] (`@Once`).
 * @param tonalElevation Tonal elevation passed to [Surface] (applies only when container color
 *   resolves to `surface`) (`@Once`).
 * @param shadowElevation Shadow elevation; defaults to [TooltipDefaults.RichTooltipShadowElevation]
 *   (`@Once`).
 * @param side Preferred side of [anchor] (`@Once`).
 * @param alignment Cross-axis alignment relative to [anchor] (`@Once`).
 * @param gap Spacing between [anchor] and the tooltip (`@Once`).
 * @param persistent Whether the tooltip stays open until explicitly dismissed (`@Once`).
 * @param paneTitle Accessibility pane title announced when shown (`@Once`).
 * @param text Primary body text slot styled with `bodyMedium` (`@Once`).
 */
@Ui
public fun RichTooltip(
    @Once state: TooltipState,
    @Once anchor: AnchorRef,
    @Once modifier: Modifier = Modifier,
    @Once title: (@Ui () -> Unit)? = null,
    @Once action: (@Ui () -> Unit)? = null,
    @Once colors: RichTooltipColors = TooltipDefaults.richTooltipColors(),
    @Once shape: Shape = TooltipDefaults.RichTooltipContainerShape,
    @Once tonalElevation: Dp = 0.dp,
    @Once shadowElevation: Dp = TooltipDefaults.RichTooltipShadowElevation,
    @Once side: PopupSide = PopupSide.Above,
    @Once alignment: PopupAlignment = PopupAlignment.Center,
    @Once gap: Dp = TooltipDefaults.RichTooltipSpacing,
    @Once persistent: Boolean = action != null,
    @Once paneTitle: String = TooltipDefaults.RichTooltipPaneTitle,
    @Once text: @Ui () -> Unit,
) {
    TooltipBase(
        state = state,
        anchor = anchor,
        side = side,
        alignment = alignment,
        gap = gap,
        paneTitle = paneTitle,
        persistent = persistent,
        hasControls = action != null,
    ) {
        val scheme = MaterialTheme.colorScheme
        val typography = MaterialTheme.typography
        val overlay = LocalOverlay.current
        val resolvedTitleColor: Read<Int> = derived {
            if (colors.titleContentColor != Unspecified) colors.titleContentColor
            else scheme.onSurfaceVariant
        }
        val resolvedContentColor: Read<Int> = derived {
            if (colors.contentColor != Unspecified) colors.contentColor else scheme.onSurfaceVariant
        }
        val resolvedActionColor: Read<Int> = derived {
            if (colors.actionContentColor != Unspecified) colors.actionContentColor
            else scheme.primary
        }
        Surface(
            modifier =
                modifier
                    .tooltipTransition(overlay)
                    .consumeTouches()
                    .widthIn(max = TooltipDefaults.RichTooltipMaxWidth),
            shape = shape,
            color =
                if (colors.containerColor != Unspecified) colors.containerColor
                else scheme.surfaceContainer,
            contentColor = resolvedContentColor.value,
            tonalElevation = tonalElevation,
            shadowElevation = shadowElevation,
        ) {
            Column(
                modifier =
                    Modifier.padding(
                        start = 16.dp,
                        end = 16.dp,
                        top = if (title != null) 12.dp else 8.dp,
                        bottom = if (action != null) 8.dp else 12.dp,
                    )
            ) {
                if (title != null) {
                    Box(Modifier.padding(bottom = 4.dp)) {
                        LocalContentColor(resolvedTitleColor) {
                            LocalTextStyle(typography.titleSmall) {
                                title()
                            }
                        }
                    }
                }
                LocalContentColor(resolvedContentColor) {
                    LocalTextStyle(typography.bodyMedium) {
                        text()
                    }
                }
                if (action != null) {
                    Row(
                        modifier = Modifier.padding(top = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LocalContentColor(resolvedActionColor) {
                            LocalTextStyle(typography.labelLarge) {
                                action()
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Fades and scales a tooltip container from 0.8× to 1× using its overlay's open transition
 * progress, purely in the layer phase (zero layout or draw re-records per frame).
 */
private fun Modifier.tooltipTransition(overlay: OverlayScope?): Modifier = graphicsLayer {
    val p = (overlay?.progress?.value ?: 1f).coerceIn(0f, 1f)
    alpha = p
    scale = 0.8f + 0.2f * p
}
