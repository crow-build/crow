package crow.lens

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import crow.style.style
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.BalloonBase
import crow.ui.BalloonState
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.DialogBase
import crow.ui.Icon
import crow.ui.LocalContentColor
import crow.ui.LocalOverlay
import crow.ui.Modifier
import crow.ui.OverlayPhase
import crow.ui.OverlayProperties
import crow.ui.OverlayScope
import crow.ui.PaneKind
import crow.ui.PopupAlignment
import crow.ui.PopupBase
import crow.ui.PopupSide
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.RovingFocusState
import crow.ui.RovingOrientation
import crow.ui.Symbol
import crow.ui.Text
import crow.ui.TypeaheadState
import crow.ui.background
import crow.ui.balloonBackground
import crow.ui.balloonGlass
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.rovingFocus
import crow.ui.rovingItem
import crow.ui.verticalScroll
import crow.ui.weight
import crow.ui.width
import crow.ui.widthIn

private fun panelGlass() = if (Lens.colors.dark) LensGlass.PanelDark else LensGlass.Panel

private val LocalLensMenuRoving: Context<RovingFocusState<Any>?> = contextOf(null)

/**
 * Floating frosted Liquid Glass menu anchored to [anchor], sized to its items and dismissed by
 * outside taps, back, or Escape. Place [MenuItem]s and [MenuDivider]s inside [content]; more than
 * the screen has room for scroll.
 */
@Ui
public fun Menu(
    open: Boolean,
    @Once anchor: AnchorRef,
    @Once onDismissRequest: () -> Unit,
    @Once alignment: PopupAlignment = PopupAlignment.End,
    @Once content: @Ui () -> Unit,
) {
    PopupBase(
        open,
        anchor,
        onDismissRequest,
        alignment = alignment,
        gap = 8.dp,
        properties =
            OverlayProperties(
                modal = false,
                consumeOutsideTaps = true,
                paneTitle = "Menu",
                paneKind = PaneKind.Menu,
            ),
        transition = { overlay -> menuTransition(overlay) },
    ) {
        val roving =
            RovingFocusState<Any>(
                orientation = RovingOrientation.Vertical,
                loop = true,
                remember = false,
                selectionFollowsFocus = false,
                typeahead = TypeaheadState(),
            )
        val overlay = LocalOverlay.current
        if (overlay != null) {
            renderEffect({ overlay.openedFromKeyboard.value }) { fromKb, _ ->
                if (fromKb) roving.focusFirst(fromKeyboard = true)
            }
        }
        // Inset from screen edges and clamped to comfortable tactile menu widths.
        Box(Modifier.padding(horizontal = 12.dp)) {
            LocalLensMenuRoving(roving) {
                Column(
                    Modifier.widthIn(min = 220.dp, max = 280.dp)
                        .glass({ panelGlass() }, RoundedCornerShape(LensRadius.xxl))
                        .clip(RoundedCornerShape(LensRadius.xxl))
                        .rovingFocus(roving)
                        .verticalScroll(ScrollState())
                        .padding(horizontal = 6.dp, vertical = 6.dp)
                ) {
                    content()
                }
            }
        }
    }
}

/**
 * A row in a [Menu]: [label], an optional trailing [icon], red when [destructive], built on core's
 * unstyled [ButtonBase] for press/focus indication, disabled alpha (`0.38f`, dimming both regular
 * and destructive labels), and TalkBack disabled semantics.
 */
@Ui
public fun MenuItem(
    label: String,
    @Once onClick: () -> Unit,
    @Once icon: Symbol? = null,
    destructive: Boolean = false,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
) {
    val itemStyle = style {
        shape(RoundedCornerShape(LensRadius.concentric(LensRadius.xxl, 6.dp)))
        padding(horizontal = 12.dp, vertical = 12.dp)
        contentColor { if (destructive) Lens.colors.red else Lens.colors.label }
        hovered { background { Lens.colors.tertiaryFill } }
        focused { background { Lens.colors.tertiaryFill } }
        focusVisible { background { Lens.colors.tertiaryFill } }
        pressed { background { Lens.colors.secondaryFill } }
        disabled { alpha(0.38f) }
    }
    val menuRoving = LocalLensMenuRoving.current
    val itemModifier =
        if (menuRoving != null) {
            modifier.fillMaxWidth().rovingItem(
                state = menuRoving,
                key = Any(),
                label = { untrack { label } },
            )
        } else {
            modifier.fillMaxWidth()
        }
    ButtonBase(
        onClick = onClick,
        modifier = itemModifier,
        style = itemStyle,
        enabled = enabled,
        interaction = interaction,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = Lens.typography.body, modifier = Modifier.weight(1f))
            if (icon != null) Icon(icon, size = 22.dp)
        }
    }
}

/** A hairline between groups of [MenuItem]s. */
@Ui
public fun MenuDivider() {
    Box(
        Modifier.fillMaxWidth()
            .padding(vertical = 4.dp)
            .height(0.5f.dp)
            .background(Lens.colors.separator)
    )
}

/**
 * Centered frosted Liquid Glass alert dialog with a [title], [message], and up to two action
 * buttons ([confirm] and optional [dismiss], with [confirm] styled [ButtonVariant.Destructive] when
 * [destructive] is `true`). Built on core's [DialogBase].
 */
@Ui
public fun AlertDialog(
    open: Boolean,
    @Once onDismissRequest: () -> Unit,
    title: String,
    message: String,
    confirm: String,
    @Once onConfirm: () -> Unit,
    @Once dismiss: String? = "Cancel",
    @Once destructive: Boolean = false,
) {
    DialogBase(
        open,
        onDismissRequest,
        properties =
            OverlayProperties(
                paneTitle = crow.signals.untrack { title }.ifBlank { "Dialog" },
                paneKind = PaneKind.Dialog,
            ),
        transition = { overlay -> alertTransition(overlay) },
    ) {
        Column(
            Modifier.width(300.dp)
                .glass({ panelGlass() }, RoundedCornerShape(LensRadius.xxl))
                .padding(top = 22.dp)
        ) {
            Box(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(title, style = Lens.typography.headline)
            }
            Box(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                LocalContentColor(derived { Lens.colors.secondaryLabel }) {
                    Text(message, style = Lens.typography.footnote)
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (dismiss != null) {
                    Button(
                        onClick = onDismissRequest,
                        modifier = Modifier.weight(1f).padding(end = 6.dp),
                        variant = ButtonVariant.Secondary,
                    ) {
                        Text(dismiss)
                    }
                }
                Button(
                    onClick = onConfirm,
                    modifier = Modifier.weight(1f),
                    variant = if (destructive) ButtonVariant.Destructive else ButtonVariant.Default,
                ) {
                    Text(confirm)
                }
            }
        }
    }
}

/**
 * Contextual tip balloon beside [anchor]: renders either a unified Liquid Glass bubble + arrow
 * (where the arrow refracts with the body and slides to stay pointed at [anchor]) or a crisp
 * hairline-bordered card when [glass] is `false`. Built on core's [BalloonBase].
 */
@Ui
public fun Balloon(
    @Once state: BalloonState,
    @Once anchor: AnchorRef,
    @Once side: PopupSide = PopupSide.Above,
    @Once glass: Boolean = true,
    @Once duration: kotlin.time.Duration? = null,
    @Once content: @Ui () -> Unit,
) {
    val colors = Lens.colors
    val tone = chromeTone()
    BalloonBase(
        state,
        anchor,
        side = side,
        duration = duration,
        surface = { scope ->
            if (glass) {
                Modifier.balloonGlass(
                    scope,
                    {
                        if (colors.dark) LensGlass.PanelDark.copy(blur = 12.dp)
                        else LensGlass.Panel.copy(blur = 12.dp)
                    },
                    tone,
                )
            } else {
                Modifier.balloonBackground(
                    scope,
                    { colors.secondaryGroupedBackground },
                    { colors.separator },
                )
            }
        },
    ) {
        Box(Modifier.widthIn(max = 280.dp).padding(horizontal = 14.dp, vertical = 10.dp)) {
            LocalContentColor(derived { if (!glass) colors.label else onGlass(tone) }) {
                content()
            }
        }
    }
}

/**
 * Lens's menu motion: grows out of its anchor (scale 0.85 to 1 about the anchor-facing edge) and
 * fades, and shrinks back into it on dismiss. At rest the scale is exactly 1, so the glass panel
 * isn't drawn scaled (glass under a scaled layer reads as frost).
 */
private fun menuTransition(overlay: OverlayScope): Modifier {
    var width by signal(0)
    var height by signal(0)
    return Modifier.onSizeChanged { w, h ->
            width = w
            height = h
        }
        .graphicsLayer {
            val p = overlay.progress.value.coerceIn(0f, 1f)
            val placed = overlay.placement.value
            val s = if (p >= 0.99f) 1f else 0.85f + 0.15f * p
            scale = s
            // The layer scales about its centre: shift so the anchor-facing point stays put.
            translationX = ((placed?.originX ?: 0.5f) - 0.5f) * width * (1f - s)
            translationY = ((placed?.originY ?: 0f) - 0.5f) * height * (1f - s)
            alpha = p
        }
}

/** Lens's alert motion, after iOS: settles in from a slightly larger size, and only fades out. */
private fun alertTransition(overlay: OverlayScope): Modifier = Modifier.graphicsLayer {
    val p = overlay.progress.value.coerceIn(0f, 1f)
    alpha = p
    scale = if (p >= 0.99f || overlay.phase.value == OverlayPhase.Exiting) 1f else 1.08f - 0.08f * p
}
