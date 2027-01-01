package crow.lens

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.untrack
import crow.ui.AnchorRef
import crow.ui.BalloonArrow
import crow.ui.BalloonBase
import crow.ui.BalloonGeometry
import crow.ui.BalloonState
import crow.ui.Box
import crow.ui.Column
import crow.ui.ContinuousCornerShape
import crow.ui.Dp
import crow.ui.LocalContentColor
import crow.ui.LocalOverlay
import crow.ui.Modifier
import crow.ui.OverlayProperties
import crow.ui.OverlayTier
import crow.ui.PaneKind
import crow.ui.PopupAlignment
import crow.ui.PopupBase
import crow.ui.PopupSide
import crow.ui.balloonGlass
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.glass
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
    val density = displayDensity()
    val colors = Lens.colors
    val material = { if (colors.dark) LensGlass.PanelDark else LensGlass.Panel }
    if (arrow) {
        val balloonState = BalloonState(visible = untrack { open })
        renderEffect({ open }) { isOpen, _ ->
            if (isOpen) balloonState.show() else balloonState.dismiss()
        }
        // Made with each balloon, before its surface and content, which share it.
        var morph: PanelMorph? = null
        BalloonBase(
            state = balloonState,
            anchor = anchor,
            side = side,
            alignment = alignment,
            arrow = BalloonArrow(width = 18.dp, height = 9.dp),
            cornerRadius = LensRadius.xxl,
            gap = gap,
            onDismissRequest = onDismissRequest,
            properties = popoverProperties(OverlayTier.BalloonOrTooltip),
            transition = { scope ->
                PanelMorph(
                        LocalOverlay.current,
                        density,
                        LensRadius.xxl,
                        covers = false,
                        arrow = scope.geometry,
                    )
                    .also { morph = it }
                    .appearing()
            },
            surface = { scope -> Modifier.balloonGlass(scope, material, morph = morph?.glass) },
        ) {
            LocalPopoverGeometry(geometry) { PopoverPanel(morph, modifier, content) }
        }
    } else {
        PopupBase(
            open = open,
            anchor = anchor,
            onDismissRequest = onDismissRequest,
            side = side,
            alignment = alignment,
            gap = gap,
            margin = 12.dp,
            properties = popoverProperties(OverlayTier.SheetOrDialog),
            transition = { Modifier }, // the panel's own glass is what moves
        ) {
            val morph = PanelMorph(LocalOverlay.current, density, LensRadius.xxl, covers = false)
            Box(
                morph
                    .appearing()
                    .glass(material, ContinuousCornerShape(LensRadius.xxl), morph = morph.glass)
            ) {
                PopoverPanel(morph, modifier, content)
            }
        }
    }
}

@Ui
private fun PopoverPanel(
    @Once morph: PanelMorph?,
    @Once modifier: Modifier,
    @Once content: @Ui () -> Unit,
) {
    val colors = Lens.colors
    Box(morph?.clipped() ?: Modifier) {
        Column(
            (morph?.focusing() ?: Modifier).widthIn(max = 320.dp).then(modifier).padding(16.dp)
        ) {
            LocalContentColor(derived { colors.label }) {
                content()
            }
        }
    }
}

private fun popoverProperties(tier: OverlayTier): OverlayProperties =
    OverlayProperties(
        modal = false,
        consumeOutsideTaps = true,
        tier = tier,
        paneKind = PaneKind.Popup,
        enter = PanelEnter,
        exit = PanelExit,
    )
