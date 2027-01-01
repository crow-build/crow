package crow.lens

import crow.motion.Spring
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.untrack
import crow.style.Interaction
import crow.style.style
import crow.symbols.Symbols
import crow.symbols.rounded.Check
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Arrangement
import crow.ui.BalloonBase
import crow.ui.BalloonState
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.ContinuousCornerShape
import crow.ui.DialogBase
import crow.ui.DimScrim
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
import crow.ui.RovingFocusState
import crow.ui.RovingOrientation
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.Symbol
import crow.ui.Text
import crow.ui.TypeaheadState
import crow.ui.background
import crow.ui.balloonBackground
import crow.ui.balloonGlass
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.heightIn
import crow.ui.padding
import crow.ui.rovingFocus
import crow.ui.rovingItem
import crow.ui.semantics
import crow.ui.verticalScroll
import crow.ui.weight
import crow.ui.width
import crow.ui.widthIn
import kotlin.time.Duration.Companion.milliseconds

private fun chromeGlass() = if (Lens.colors.dark) LensGlass.ChromeDark else LensGlass.Chrome

private fun panelGlass() = if (Lens.colors.dark) LensGlass.PanelDark else LensGlass.Panel

/** How far the page steps back behind a sheet or an alert, as on iOS 27. */
internal fun pageDim(): Int = if (Lens.colors.dark) 0x7A000000 else 0x33000000

private val LocalLensMenuRoving: Context<RovingFocusState<Any>?> = contextOf(null)

/**
 * Floating frosted Liquid Glass menu, sized to its items and dismissed by outside taps, back, or
 * Escape. Place [MenuItem]s and [MenuDivider]s inside [content]; more than the screen has room for
 * scroll.
 *
 * The button [anchor] is on becomes the menu: its glass opens into the panel in its place, and the
 * panel closes back into it. Pass `coversAnchor = false` for a menu about something that should
 * stay in sight, such as the message it was opened on: it then opens beside [anchor].
 */
@Ui
public fun Menu(
    open: Boolean,
    @Once anchor: AnchorRef,
    @Once onDismissRequest: () -> Unit,
    @Once alignment: PopupAlignment = PopupAlignment.End,
    @Once coversAnchor: Boolean = true,
    @Once content: @Ui () -> Unit,
) {
    val density = displayDensity()
    PopupBase(
        open,
        anchor,
        onDismissRequest,
        alignment = alignment,
        gap = 8.dp,
        margin = 12.dp,
        coversAnchor = coversAnchor,
        properties =
            OverlayProperties(
                modal = false,
                consumeOutsideTaps = true,
                paneTitle = "Menu",
                paneKind = PaneKind.Menu,
                enter = PanelEnter,
                exit = PanelExit,
            ),
        transition = { Modifier }, // the panel's own glass is what moves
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
        val morph = PanelMorph(overlay, density, LensRadius.xxl, coversAnchor)
        LocalLensMenuRoving(roving) {
            Box(
                morph
                    .appearing()
                    .widthIn(min = 250.dp, max = 300.dp)
                    .glass(
                        { morph.material(panelGlass(), chromeGlass()) },
                        ContinuousCornerShape(LensRadius.xxl),
                        morph = morph.glass,
                    )
            ) {
                Box(morph.clipped()) {
                    Column(
                        morph
                            .focusing()
                            .rovingFocus(roving)
                            .verticalScroll(ScrollState())
                            .padding(horizontal = MenuInset, vertical = 10.dp)
                    ) {
                        content()
                    }
                }
            }
        }
    }
}

/** How far a menu's rows sit from its edges. */
private val MenuInset = 8.dp

/**
 * A row in a [Menu]: an optional leading [icon], [label], red when [destructive], built on core's
 * unstyled [ButtonBase] for press/focus indication, disabled alpha (`0.38f`, dimming both regular
 * and destructive labels), and TalkBack disabled semantics.
 *
 * [selected] makes it one of a set of choices: it keeps room for a leading check mark, shown while
 * it is `true`, and says so to accessibility. `null`, the default, is a plain action.
 */
@Ui
public fun MenuItem(
    label: String,
    @Once onClick: () -> Unit,
    @Once icon: Symbol? = null,
    destructive: Boolean = false,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean? = null,
    @Once interaction: Interaction = Interaction(),
) {
    val itemStyle = style {
        shape(ContinuousCornerShape(LensRadius.concentric(LensRadius.xxl, MenuInset)))
        padding(horizontal = 16.dp, vertical = 11.dp)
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
            modifier
                .fillMaxWidth()
                .rovingItem(
                    state = menuRoving,
                    key = Any(),
                    label = { untrack { label } },
                )
        } else {
            modifier.fillMaxWidth()
        }
    val isChosen = { selected == true } // `selected` inside semantics {} is the node's own
    ButtonBase(
        onClick = onClick,
        modifier =
            if (untrack { selected } == null) itemModifier
            else itemModifier.semantics { selected(isChosen) },
        style = itemStyle,
        enabled = enabled,
        interaction = interaction,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (selected != null) {
                Box(Modifier.width(34.dp)) {
                    if (selected == true) Icon(Symbols.Rounded.Check, size = 22.dp)
                }
            }
            if (icon != null) {
                Box(Modifier.width(40.dp)) { Icon(icon, size = 22.dp) }
            }
            Text(label, style = Lens.typography.body, modifier = Modifier.weight(1f))
        }
    }
}

/** A hairline between groups of [MenuItem]s. */
@Ui
public fun MenuDivider() {
    Box(
        Modifier.fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .height(0.5f.dp)
            .background(Lens.colors.separator)
    )
}

/**
 * Centered frosted Liquid Glass alert: a [title] and [message] over up to two equal buttons,
 * [dismiss] and [confirm], whose label turns red when [destructive]. Built on core's [DialogBase].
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
                enter = AlertEnter,
                exit = AlertExit,
            ),
        scrim = { DimScrim(pageDim()) },
        // Only the fade is a layer's: glass under a scaled layer would draw as frost.
        transition = { overlay ->
            Modifier.graphicsLayer { alpha = overlay.progress.value.coerceIn(0f, 1f) }
        },
    ) {
        val overlay = LocalOverlay.current
        val settle = { if (overlay == null) 1f else alertScale(overlay) }
        Box(
            Modifier.width(320.dp)
                .glass(
                    { panelGlass() },
                    ContinuousCornerShape(LensRadius.xxl),
                    morph = {
                        scaleX = settle()
                        scaleY = settle()
                    },
                )
        ) {
            Column(
                Modifier.graphicsLayer { scale = settle() }.padding(AlertInset),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(start = 12.dp, top = 10.dp, end = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        title,
                        style = Lens.typography.headline,
                        modifier = Modifier.semantics { heading() },
                    )
                    LocalContentColor(derived { Lens.colors.secondaryLabel }) {
                        Text(message, style = Lens.typography.subheadline)
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (dismiss != null) {
                        AlertButton(dismiss, onClick = onDismissRequest, Modifier.weight(1f))
                    }
                    AlertButton(
                        confirm,
                        onClick = onConfirm,
                        Modifier.weight(1f),
                        destructive = destructive,
                    )
                }
            }
        }
    }
}

@Ui
private fun AlertButton(
    label: String,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier,
    @Once destructive: Boolean = false,
) {
    ButtonBase(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        style =
            style {
                shape(ContinuousCornerShape(LensRadius.concentric(LensRadius.xxl, AlertInset)))
                padding(horizontal = 12.dp, vertical = 8.dp)
                background { Lens.colors.secondaryFill }
                contentColor { if (destructive) Lens.colors.red else Lens.colors.label }
                hovered { background { Lens.colors.fill } }
                focusVisible { background { Lens.colors.fill } }
                pressed { background { Lens.colors.fill } }
            },
    ) {
        Text(label, style = Lens.typography.headline, maxLines = 1)
    }
}

/** How far an alert's buttons sit from its edges. */
private val AlertInset = 16.dp

private val AlertEnter = Spring(380.milliseconds, bounce = 0.15f)

private val AlertExit = Spring(240.milliseconds)

/** After iOS: an alert settles in from a slightly larger size, and leaves with a hint of it. */
private fun alertScale(overlay: OverlayScope): Float {
    val p = overlay.progress.value
    return if (overlay.phase.value == OverlayPhase.Exiting) 1f + 0.03f * (1f - p)
    else 1f + 0.1f * (1f - p)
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
