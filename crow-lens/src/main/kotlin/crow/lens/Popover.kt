package crow.lens

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.ui.AnchorRef
import crow.ui.BalloonArrow
import crow.ui.BalloonBase
import crow.ui.BalloonGeometry
import crow.ui.BalloonState
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.LocalContentColor
import crow.ui.LocalOverlay
import crow.ui.Modifier
import crow.ui.OverlayProperties
import crow.ui.PaneKind
import crow.ui.PopupAlignment
import crow.ui.PopupBase
import crow.ui.PopupSide
import crow.ui.RoundedCornerShape
import crow.ui.balloonGlass
import crow.ui.clip
import crow.ui.dp
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.widthIn

/**
 * Exposes the active [BalloonGeometry] inside an arrowed [Popover] so headless tests in `crow-lens`
 * can verify arrow placement, edge sliding, and side flipping without exposing
 * [crow.ui.BalloonScope] in [Popover]'s public signature.
 */
internal val LocalPopoverGeometry: Context<Read<BalloonGeometry?>?> = contextOf(null)

/**
 * Tactile frosted Liquid Glass popover anchored beside [anchor], sized to its content up to 320 dp,
 * springing open from its arrow tip (or anchor-facing edge when [arrow] is `false`) and flipping
 * sides automatically when viewport space is tight.
 *
 * When [arrow] is `true` (the default), this builds on core's [BalloonBase] with an 18 × 9 dp arrow
 * rendered as one glass surface through [balloonGlass]; the arrow slides along the panel's edge to
 * keep pointing at [anchor] when the popover shifts to stay on screen. When [arrow] is `false`, it
 * renders the arrowless panel on [PopupBase].
 *
 * Dismissed by a tap outside (consumed so it doesn't activate content behind), back, Escape, or
 * when [anchor] scrolls out of view.
 */
@Ui
public fun Popover(
    open: Boolean,
    @Once onDismissRequest: () -> Unit,
    @Once anchor: AnchorRef,
    @Once modifier: Modifier = Modifier,
    @Once side: PopupSide = PopupSide.Below,
    @Once alignment: PopupAlignment = PopupAlignment.Center,
    @Once gap: Dp = 4.dp,
    @Once arrow: Boolean = true,
    @Once content: @Ui () -> Unit,
) {
    val shape = RoundedCornerShape(LensRadius.xxl)
    if (arrow) {
        val balloonState = BalloonState(visible = untrack { open })
        renderEffect({ open }) { isOpen, _ ->
            if (isOpen) balloonState.show() else balloonState.dismiss()
        }
        val colors = Lens.colors
        BalloonBase(
            state = balloonState,
            anchor = anchor,
            side = side,
            alignment = alignment,
            arrow = BalloonArrow(width = 18.dp, height = 9.dp),
            cornerRadius = LensRadius.xxl,
            gap = gap,
            onDismissRequest = onDismissRequest,
            properties =
                OverlayProperties(
                    modal = false,
                    consumeOutsideTaps = true,
                    tier = crow.ui.OverlayTier.BalloonOrTooltip,
                    paneKind = PaneKind.Popup,
                ),
            surface = { scope ->
                Modifier.balloonGlass(
                    scope,
                    { if (colors.dark) LensGlass.PanelDark else LensGlass.Panel },
                )
            },
            transition = { scope ->
                val overlay = LocalOverlay.current
                Modifier.graphicsLayer {
                    val p = (overlay?.progress?.value ?: 1f).coerceIn(0f, 1f)
                    val g = scope.geometry.value
                    val s = if (p >= 0.99f) 1f else 0.85f + 0.15f * p
                    scale = s
                    // Keep the arrow tip fixed while scaling around the balloon's center.
                    if (g != null && s != 1f) {
                        val tipX =
                            when (g.side) {
                                PopupSide.Above,
                                PopupSide.Below -> g.arrowCenter
                                PopupSide.Start -> g.width
                                PopupSide.End -> 0f
                            }
                        val tipY =
                            when (g.side) {
                                PopupSide.Above -> g.height
                                PopupSide.Below -> 0f
                                PopupSide.Start,
                                PopupSide.End -> g.arrowCenter
                            }
                        translationX = (tipX - g.width / 2f) * (1f - s)
                        translationY = (tipY - g.height / 2f) * (1f - s)
                    }
                    alpha = p
                }
            },
        ) {
            Column(Modifier.widthIn(max = 320.dp).then(modifier).clip(shape).padding(16.dp)) {
                LocalPopoverGeometry(geometry) {
                    LocalContentColor(derived { colors.label }) {
                        content()
                    }
                }
            }
        }
    } else {
        PopupBase(
            open = open,
            anchor = anchor,
            onDismissRequest = onDismissRequest,
            side = side,
            alignment = alignment,
            gap = gap,
            transition = {
                Modifier
            }, // Draws its own motion from the overlay's progress below, so no default transition
            // stacks on it.
        ) {
            val overlay = LocalOverlay.current
            var panelWidth by signal(0)
            var panelHeight by signal(0)

            Box(Modifier.padding(horizontal = 12.dp)) {
                Column(
                    Modifier.widthIn(max = 320.dp)
                        .then(modifier)
                        .onSizeChanged { w, h ->
                            panelWidth = w
                            panelHeight = h
                        }
                        .graphicsLayer {
                            val p = (overlay?.progress?.value ?: 1f).coerceIn(0f, 1f)
                            val placed = overlay?.placement?.value
                            val originX = placed?.originX ?: 0.5f
                            val originY = placed?.originY ?: 0f
                            val s = if (p >= 0.99f) 1f else 0.85f + 0.15f * p
                            scale = s
                            // Shift center-scaled coordinates so the point at (originX, originY)
                            // stays fixed.
                            translationX = (originX - 0.5f) * panelWidth * (1f - s)
                            translationY = (originY - 0.5f) * panelHeight * (1f - s)
                            alpha = p
                        }
                        .glass(
                            { if (Lens.colors.dark) LensGlass.PanelDark else LensGlass.Panel },
                            shape,
                        )
                        .padding(16.dp)
                ) {
                    LocalContentColor(derived { Lens.colors.label }) {
                        content()
                    }
                }
            }
        }
    }
}
