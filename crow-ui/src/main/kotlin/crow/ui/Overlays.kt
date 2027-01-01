package crow.ui

import crow.motion.Animatable
import crow.motion.Spring
import crow.runtime.BackLayer
import crow.runtime.BackPreview
import crow.runtime.LocalBack
import crow.runtime.LocalBackLayer
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.runtime.onBack
import crow.signals.Context
import crow.signals.Owner
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.signal
import crow.signals.untrack
import crow.ui.node.AnchorGhostNode
import crow.ui.node.LNode
import crow.ui.node.OverlayCatcherNode
import crow.ui.node.OverlayEntryNode
import crow.ui.node.PlatformHost
import crow.ui.node.addSemanticsActions
import crow.ui.node.drawnCornerRadius
import crow.ui.node.expanded
import crow.ui.node.hasPopup
import crow.ui.node.hostAccessibilityFocusedNode
import crow.ui.node.hostBeforeDraw
import crow.ui.node.hostCancelTouches
import crow.ui.node.hostEscapeHandler
import crow.ui.node.hostFocus
import crow.ui.node.hostHasAccessibilityProvider
import crow.ui.node.hostIsHolding
import crow.ui.node.hostOnOverlayClosed
import crow.ui.node.hostOnOverlayOpened
import crow.ui.node.hostOverlayLayerRoot
import crow.ui.node.hostRequestAccessibilityFocus
import crow.ui.node.hostTouchDownListener
import crow.ui.node.isConcealed
import crow.ui.node.opensMenu
import crow.ui.node.setClickHandler
import crow.ui.node.visibleBoundsInRoot

/*
 * Overlays (docs/proposal/OVERLAYS.md, v2): dialogs, popups, menus, tooltips and sheets on one
 * primitive. The overlay's owner, contexts and state stay where it is declared; its nodes live in
 * the host's overlay layer, above the content, in the same window. A host-wide stack decides what
 * is inert (everything below the topmost modal overlay), where back goes, and where focus returns.
 */

/**
 * Lifecycle phase of a mounted [Overlay]; its owner stays alive from [Entering] through [Exiting].
 */
public enum class OverlayPhase {
    /** Opening transition is running toward `1f`. */
    Entering,

    /** Opening transition has settled at `1f` and the overlay is active. */
    Open,

    /**
     * Closing transition is running toward `0f`; the overlay is inert and will unmount on
     * completion.
     */
    Exiting,
}

/** How a modal [Overlay] handles keyboard/input focus while open (RFC §8.5). */
public enum class FocusPolicy {
    /**
     * Focus leaves what is below (hiding the keyboard) and returns there when the overlay closes;
     * nothing inside is focused until the user moves focus, so a dialog with a text field doesn't
     * pop the keyboard up on its own.
     */
    Trap,

    /** Focus is left alone (a tooltip or a snackbar). */
    None,
}

/**
 * Strict vertical stacking band for single-window [Overlay]s (RFC §13.1 & GUIDES.md §8).
 *
 * Within a tier, later-opened overlays stack above earlier ones; across tiers, a higher tier always
 * draws, receives hits, and intercepts back/Escape above any lower tier regardless of open order
 * (for example, a spotlight tour or balloon targeting a control inside an open sheet stays above
 * the sheet, and toasts/snackbars stay visible above tours and tooltips).
 */
public enum class OverlayTier {
    /** Dialogs, modal sheets, drawers, and menus (the base overlay tier). */
    SheetOrDialog,

    /** Coach-mark spotlights and guided tours (always above dialogs and sheets). */
    SpotlightOrTour,

    /** Anchored balloons, popovers, and tooltips (always above spotlights and tours). */
    BalloonOrTooltip,

    /** Transient toasts, snackbars, and notification banners (always topmost). */
    ToastOrSnackbar,
}

/** Structural kind of an [Overlay] pane, used by accessibility services and agent bridges. */
public enum class PaneKind {
    /** Modal or non-modal dialog (`DialogBase`, `AlertDialog`). */
    Dialog,

    /** Draggable bottom or side sheet (`SheetBase`, `ModalBottomSheet`). */
    Sheet,

    /** Anchored popup or popover (`PopupBase`, `Popover`). */
    Popup,

    /** Anchored action menu (`Menu`, `DropdownMenu`). */
    Menu,
}

/**
 * Behavioral configuration for an [Overlay] (visual appearance belongs to the content and scrim).
 *
 * When `modal` is `true`, everything below the overlay becomes inert (no touches, focus, or
 * accessibility), back events stop at this overlay even when `dismissOnBack` is `false`, and
 * in-progress touches below are cancelled on open unless `cancelTouchesOnOpen` is `false` (for
 * example, a modal drawer opened by an active edge drag).
 *
 * @param modal Whether content beneath this overlay becomes inert while it is open.
 * @param dismissOnBack Whether pressing system back invokes `onDismissRequest`.
 * @param dismissOnOutsideTap Whether tapping outside the overlay content invokes
 *   `onDismissRequest`.
 * @param consumeOutsideTaps Whether taps outside the overlay content are blocked from reaching
 *   nodes underneath.
 * @param dismissOnEscape Whether pressing the hardware Escape key invokes `onDismissRequest`.
 * @param focusPolicy How focus and the IME behave while the overlay is open.
 * @param paneTitle Optional accessibility pane title announced when the overlay opens.
 * @param cancelTouchesOnOpen Whether opening a modal overlay cancels active pointer streams below.
 * @param tier Strict stacking tier in the host window's overlay layer. Defaults to
 *   [OverlayTier.SheetOrDialog].
 * @param paneKind Structural kind of this overlay pane (`Dialog`, `Sheet`, `Popup`, `Menu`), or
 *   `null` for generic overlays.
 * @param enter Spring that carries [OverlayScope.progress] to 1 as the overlay opens. A bouncy one
 *   takes it past 1 on the way.
 * @param exit Spring that carries it back to 0; the overlay unmounts when it settles.
 */
public class OverlayProperties(
    public val modal: Boolean = true,
    public val dismissOnBack: Boolean = true,
    public val dismissOnOutsideTap: Boolean = true,
    public val consumeOutsideTaps: Boolean = modal,
    public val dismissOnEscape: Boolean = dismissOnBack,
    public val focusPolicy: FocusPolicy = if (modal) FocusPolicy.Trap else FocusPolicy.None,
    public val paneTitle: String? = null,
    public val cancelTouchesOnOpen: Boolean = modal,
    public val tier: OverlayTier = OverlayTier.SheetOrDialog,
    public val paneKind: PaneKind? = null,
    public val enter: Spring = Spring.Default,
    public val exit: Spring = Spring.Default,
) {
    internal fun withDefaultPaneKind(defaultKind: PaneKind): OverlayProperties =
        if (paneKind != null) this
        else
            OverlayProperties(
                modal = modal,
                dismissOnBack = dismissOnBack,
                dismissOnOutsideTap = dismissOnOutsideTap,
                consumeOutsideTaps = consumeOutsideTaps,
                dismissOnEscape = dismissOnEscape,
                focusPolicy = focusPolicy,
                paneTitle = paneTitle,
                cancelTouchesOnOpen = cancelTouchesOnOpen,
                tier = tier,
                paneKind = defaultKind,
                enter = enter,
                exit = exit,
            )
}

/** Preferred side of the anchor for an anchored [Overlay]; [Start] and [End] mirror in RTL. */
public enum class PopupSide {
    /** Below the anchor (flips to [Above] when space below is insufficient). */
    Below,

    /** Above the anchor (flips to [Below] when space above is insufficient). */
    Above,

    /** On the start side of the anchor (left in LTR, right in RTL; flips to [End] if needed). */
    Start,

    /** On the end side of the anchor (right in LTR, left in RTL; flips to [Start] if needed). */
    End,
}

/**
 * Alignment of an anchored [Overlay] along the anchor's edge; mirrors in RTL for horizontal edges.
 */
public enum class PopupAlignment {
    /** Aligned with the anchor's start (or top) edge. */
    Start,

    /** Centered along the anchor's edge. */
    Center,

    /** Aligned with the anchor's end (or bottom) edge. */
    End,
}

/**
 * Resolved placement of an anchored [Overlay] in host window pixel coordinates, updated in the
 * layout/pre-draw pass whenever the anchor moves or scrolls.
 *
 * @param x Left coordinate of the overlay in window px.
 * @param y Top coordinate of the overlay in window px.
 * @param side Final side relative to the anchor after any flip.
 * @param originX Normalized X pivot (`0f..1f`) on the overlay nearest the anchor (for enter scale
 *   animations).
 * @param originY Normalized Y pivot (`0f..1f`) on the overlay nearest the anchor (for enter scale
 *   animations).
 * @param anchorX Horizontal center of the anchor in window px (used by directional arrows).
 * @param anchorY Vertical center of the anchor in window px (used by directional arrows).
 * @param anchorWidth Width of the anchor in px (where an overlay growing out of it starts).
 * @param anchorHeight Height of the anchor in px.
 * @param anchorRadius Radius in px of the anchor's roundest corner as drawn.
 */
public data class ResolvedPlacement(
    val x: Int,
    val y: Int,
    val side: PopupSide,
    val originX: Float,
    val originY: Float,
    val anchorX: Int = 0,
    val anchorY: Int = 0,
    val anchorWidth: Int = 0,
    val anchorHeight: Int = 0,
    val anchorRadius: Float = 0f,
)

/** Positioning strategy for an [Overlay]. */
public sealed class OverlayPlacement {
    /** The content fills the host window and positions itself (dialogs, sheets). */
    public object Window : OverlayPlacement()

    /**
     * Positions the overlay beside an anchored node's visible bounds, flipping to the opposite side
     * if needed and clamping inside [WindowInsetsType.SafeDrawing]. Follows anchor scrolling and
     * layout movement in the same frame.
     *
     * @param anchor Anchor reference attached to the target node via [Modifier.anchor].
     * @param side Preferred side of the anchor.
     * @param alignment Alignment along the anchor's edge.
     * @param gap Distance in dp between the anchor edge and the overlay.
     * @param dismissWhenAnchorHidden Whether to invoke `onDismissRequest` when the anchor is
     *   scrolled out of view or hidden.
     * @param margin Distance in dp the overlay keeps from the edges of the safe area.
     * @param coversAnchor Whether the overlay takes the anchor's place instead of sitting beside
     *   it, as a menu that grows out of its button does: it covers the anchor, growing toward
     *   [side] from the anchor's far edge ([gap] is ignored), and the anchor isn't drawn while the
     *   overlay is mounted. The anchor's own drawing (its icon or label, not its glass) lies over
     *   the overlay instead, fading out as [OverlayScope.progress] leaves 0 and back in as it
     *   returns. Start the content from the anchor's rectangle in [ResolvedPlacement].
     */
    public class Anchored(
        public val anchor: AnchorRef,
        public val side: PopupSide = PopupSide.Below,
        public val alignment: PopupAlignment = PopupAlignment.Start,
        public val gap: Dp = 0.dp,
        public val dismissWhenAnchorHidden: Boolean = true,
        public val margin: Dp = 0.dp,
        public val coversAnchor: Boolean = false,
    ) : OverlayPlacement()
}

/**
 * Reference to a single mounted node that an anchored [Overlay], [PopupBase], [TooltipBase],
 * [BalloonBase], or [SpotlightScrim] can target. Attach with [Modifier.anchor] (at most one live
 * node at a time).
 */
public class AnchorRef {
    private val attached = externalSignal(false)
    internal var node: LNode? = null
        set(value) {
            field = value
            attached.value = value != null
        }

    /** Reactive flag indicating whether a live node is currently attached via [Modifier.anchor]. */
    public val isAttached: Boolean
        get() = attached.value

    /**
     * Returns `true` if the attached node is currently mounted and has non-empty visible bounds
     * within the root window (untracked; read on the UI thread).
     */
    public fun isVisible(): Boolean {
        val n = node ?: return false
        return n.visibleBoundsInRoot(IntArray(4))
    }

    /**
     * Scrolls every enclosing [VerticalScroll] and [HorizontalScroll] container by the minimum
     * distance needed to make the attached node visible (UI thread). Returns `true` if attached.
     */
    public fun bringIntoView(): Boolean {
        val n = node ?: return false
        bringNodeIntoView(n)
        return true
    }
}

/**
 * Registers this node as the target of [ref] (for example, a menu's trigger button or a tooltip's
 * icon). Throws [IllegalStateException] if [ref] is already attached to another live node; detaches
 * automatically on owner cleanup.
 */
public fun Modifier.anchor(ref: AnchorRef): Modifier = AnchorModifier(this, ref)

internal class AnchorModifier(outer: Modifier, private val ref: AnchorRef) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        // Two nodes would make the anchor's bounds a race (an AnchorRef made once outside a list).
        check(ref.node == null || ref.node === node) {
            "This AnchorRef is already attached to another node: make one per anchor"
        }
        ref.node = node
        onCleanup { if (ref.node === node) ref.node = null }
    }
}

/**
 * Touches on this node stop here even where nothing in it is clickable: an overlay's surface, so a
 * tap on a dialog's blank area neither dismisses it nor reaches the screen below.
 */
public fun Modifier.consumeTouches(): Modifier = ConsumeTouchesModifier(this)

internal class ConsumeTouchesModifier(outer: Modifier) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.blocksHits = true
    }
}

/** What an overlay's content and scrim can read about it (from [LocalOverlay]). */
public class OverlayScope internal constructor(internal val entry: OverlayEntry) {
    /** Entering, open or exiting. */
    public val phase: Read<OverlayPhase>
        get() = entry.phase

    /**
     * The open transition, 0 (closed) to 1 (open), on a spring: interrupting it turns it around
     * from where it is.
     *
     * Reading it is what makes the exit animated: an overlay stays mounted through its exit spring
     * only when its content or scrim has read [progress]. One whose content never reads it leaves
     * as soon as it closes, instead of sitting frozen until a spring nobody draws settles (the
     * presence rule of ui-sdk and Radix).
     */
    public val progress: Read<Float>
        get() {
            entry.exitAnimated = true
            return entry.transition
        }

    /** A predictive back gesture's progress, 0 to 1, while one is dismissing this overlay. */
    public val backProgress: Read<Float>
        get() = entry.backProgress

    /**
     * Where an anchored overlay was placed (null before its first layout, and for window overlays).
     */
    public val placement: Read<ResolvedPlacement?>
        get() = entry.resolved

    /** Asks the overlay's owner to close it (its `onDismissRequest`). */
    public fun dismiss() {
        entry.requestDismiss()
    }

    /**
     * Reactive flag that becomes `true` once this anchored overlay opens while its trigger
     * ([OverlayPlacement.Anchored.anchor]) held keyboard-visible input focus (for example via
     * `Enter` or `Space`), and resets to `false` when the overlay closes.
     *
     * Menus observe this to move keyboard focus to their first enabled item while leaving
     * touch-opened menus unfocused.
     */
    public val openedFromKeyboard: Read<Boolean>
        get() = entry.openedFromKeyboardSignal
}

/** The overlay this code is inside, if any. */
public val LocalOverlay: Context<OverlayScope?> = contextOf(null)

/**
 * Core overlay primitive (RFC §7.3 & §13.1): while [open] is `true`, mounts [content] (and optional
 * [scrim]) in the host window's overlay layer above all earlier overlays.
 *
 * The overlay's child owner inherits contexts and saved state from this call site; it mounts when
 * [open] becomes `true` and stays mounted as an inert *ghost* through its exit spring, so closing
 * mid-enter or reopening mid-exit reverses smoothly on the same instance. Visibility and inertness
 * follow the declaration site (a covered screen's dialog hides automatically), and unmounting the
 * declaration site disposes the overlay immediately without waiting for exit.
 *
 * [open] is live; all other parameters ([onDismissRequest], [properties], [placement], [scrim],
 * [content]) are `@Once`. [onDismissRequest] runs on the UI thread when dismissed via back, outside
 * tap, Escape, or a hidden anchor. Throws [IllegalStateException] if called outside a host created
 * with `CrowView.setContent` or without an active owner. Most callers should use [DialogBase],
 * [PopupBase], [SheetBase], or a design system component.
 */
@Ui
public fun Overlay(
    open: Boolean,
    @Once onDismissRequest: () -> Unit,
    @Once properties: OverlayProperties = OverlayProperties(),
    @Once placement: OverlayPlacement = OverlayPlacement.Window,
    @Once scrim: (@Ui () -> Unit)? = null,
    @Once content: @Ui () -> Unit,
) {
    val scope = currentUiScope() as UiNodeScope
    val host =
        scope.env.overlays
            ?: throw IllegalStateException("Overlays need a host set up by CrowView.setContent")
    val siteOwner = currentOwner() ?: throw IllegalStateException("Overlay needs an owner")
    val entry =
        OverlayEntry(
            host = host,
            siteOwner = siteOwner,
            site = scope.region,
            opener = LocalOverlay.current?.entry,
            properties = properties,
            placement = placement,
            hasScrim = scrim != null,
            // UI lambdas live in this function's parameters (the compiler retypes those, not
            // fields).
            mountContent = { catcher, container ->
                val env = scope.env
                val depth = scope.depth
                if (catcher != null && scrim != null)
                    invokeUi(scrim, UiNodeScope(catcher, env, null, null, depth))
                invokeUi(content, UiNodeScope(container, env, null, null, depth))
            },
            onDismissRequest = onDismissRequest,
        )
    val site = scope.region
    val listener: () -> Unit = { entry.siteChanged() }
    if (site != null) {
        (site.stateListeners ?: ArrayList<() -> Unit>(1).also { site.stateListeners = it }) +=
            listener
    }
    entry.siteChanged()
    renderEffect({ open }) { isOpen, _ -> if (isOpen) entry.open() else entry.close() }
    onCleanup {
        site?.stateListeners?.remove(listener)
        entry.unmount() // the opener left: no exit transition, its owner is gone
    }
}

/**
 * A dialog's unstyled base: a modal overlay over a [scrim], with [content] centered in the window's
 * safe area (above the keyboard and the system bars). [content]'s own bounds take touches (a tap on
 * its blank area doesn't dismiss); a tap outside asks to dismiss if
 * [OverlayProperties.dismissOnOutsideTap].
 *
 * [transition] animates [content] in and out from the [OverlayScope]'s `progress` (a design
 * system's scale or slide); by default the content fades with the scrim.
 */
@Ui
public fun DialogBase(
    open: Boolean,
    @Once onDismissRequest: () -> Unit,
    @Once properties: OverlayProperties = OverlayProperties(paneKind = PaneKind.Dialog),
    @Once scrim: (@Ui () -> Unit)? = { DimScrim() },
    @Once transition: ((OverlayScope) -> Modifier)? = null,
    @Once content: @Ui () -> Unit,
) {
    val resolvedProperties = properties.withDefaultPaneKind(PaneKind.Dialog)
    Overlay(open, onDismissRequest, resolvedProperties, OverlayPlacement.Window, scrim) {
        val overlay = LocalOverlay.current
        // A neutral fade with the scrim, so the content doesn't sit opaque and then vanish;
        // design systems pass their own (scale, slide) through [transition].
        val motion =
            if (overlay == null) Modifier
            else
                transition?.invoke(overlay)
                    ?: Modifier.graphicsLayer {
                        alpha = overlay.progress.value.coerceIn(0f, 1f)
                    }
        Box(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsetsType.SafeDrawing),
            contentAlignment = Alignment.Center,
        ) {
            Box(motion.consumeTouches()) { content() }
        }
    }
}

/**
 * A popup's unstyled base (menus, dropdowns, tooltips): [content] beside [anchor], placed in the
 * same frame as the anchor moves. By default it is not modal (what is below stays accessible and
 * scrollable), but a tap outside closes it without reaching what is below; menus pass modal
 * properties.
 *
 * [transition] animates [content] in and out from the [OverlayScope]'s `progress` and `placement`
 * (a design system's scale from the anchor); by default it fades and slides 6 dp out of the anchor,
 * like [BalloonBase]. [margin] keeps it off the edges of the safe area, and [coversAnchor] puts it
 * in the anchor's place instead of beside it ([OverlayPlacement.Anchored]).
 */
@Ui
public fun PopupBase(
    open: Boolean,
    @Once anchor: AnchorRef,
    @Once onDismissRequest: () -> Unit,
    @Once side: PopupSide = PopupSide.Below,
    @Once alignment: PopupAlignment = PopupAlignment.Start,
    @Once gap: Dp = 0.dp,
    @Once
    properties: OverlayProperties =
        OverlayProperties(modal = false, consumeOutsideTaps = true, paneKind = PaneKind.Popup),
    @Once dismissWhenAnchorHidden: Boolean = true,
    @Once margin: Dp = 0.dp,
    @Once coversAnchor: Boolean = false,
    @Once transition: ((OverlayScope) -> Modifier)? = null,
    @Once content: @Ui () -> Unit,
) {
    val density = displayDensity()
    val resolvedProperties = properties.withDefaultPaneKind(PaneKind.Popup)
    // Expose popup trigger semantics (`hasPopup` + live `expanded`) on the anchored trigger node
    // so both TalkBack and agent bridges recognize popup/menu triggers automatically.
    renderEffect({ anchor.isAttached to open }) { (attached, isOpen), _ ->
        val anchorNode = anchor.node
        if (attached && anchorNode != null) {
            anchorNode.hasPopup = true
            anchorNode.opensMenu = resolvedProperties.paneKind == PaneKind.Menu
            anchorNode.expanded = if (isOpen) LNode.EXPANDED else LNode.COLLAPSED
        }
    }
    onCleanup {
        anchor.node?.let { anchorNode ->
            anchorNode.hasPopup = false
            anchorNode.opensMenu = false
            anchorNode.expanded = LNode.NOT_EXPANDABLE
        }
    }
    Overlay(
        open,
        onDismissRequest,
        resolvedProperties,
        OverlayPlacement.Anchored(
            anchor,
            side,
            alignment,
            gap,
            dismissWhenAnchorHidden,
            margin,
            coversAnchor,
        ),
        scrim = null,
    ) {
        val overlay = LocalOverlay.current
        // A neutral default like BalloonBase's: fade in and slide out of the anchor (no scale, so
        // glass content doesn't draw as frost); design systems pass their own through [transition].
        val motion =
            if (overlay == null) Modifier
            else
                transition?.invoke(overlay)
                    ?: Modifier.graphicsLayer {
                        val t = overlay.progress.value.coerceIn(0f, 1f)
                        alpha = t
                        val slide = (1f - t) * 6f * density
                        when (overlay.placement.value?.side) {
                            PopupSide.Above -> translationY = slide
                            PopupSide.Below -> translationY = -slide
                            PopupSide.Start -> translationX = slide
                            PopupSide.End -> translationX = -slide
                            null -> {}
                        }
                    }
        Box(motion) { content() }
    }
}

/**
 * A plain dimming scrim that fades with its overlay (a neutral default; design systems pass their
 * own).
 */
@Ui
public fun DimScrim(@Once color: Int = 0x52000000) {
    val overlay = LocalOverlay.current
    Box(
        Modifier.fillMaxSize().background(color).graphicsLayer {
            alpha = overlay?.progress?.value?.coerceIn(0f, 1f) ?: 1f
        }
    )
}

/**
 * Places a [width] × [height] popup beside an anchor ([anchorLeft]…[anchorBottom]) inside the safe
 * area ([safeLeft]…[safeBottom]), all in px in the same coordinates. A pure function of its inputs,
 * like Compose's `PopupPositionProvider`, so it runs in the layout and draw phases without lagging
 * a frame: the preferred [side], flipped when it doesn't fit and the opposite side has more room;
 * aligned per [alignment]; then shifted (never resized) to stay inside the safe area. [rtl] mirrors
 * Start and End.
 */
internal fun placePopup(
    anchorLeft: Int,
    anchorTop: Int,
    anchorRight: Int,
    anchorBottom: Int,
    width: Int,
    height: Int,
    safeLeft: Int,
    safeTop: Int,
    safeRight: Int,
    safeBottom: Int,
    side: PopupSide,
    alignment: PopupAlignment,
    gap: Int,
    rtl: Boolean,
): ResolvedPlacement {
    val vertical = side == PopupSide.Below || side == PopupSide.Above
    var x: Int
    var y: Int
    val resolved: PopupSide
    var originX: Float
    var originY: Float
    if (vertical) {
        val below = safeBottom - (anchorBottom + gap)
        val above = (anchorTop - gap) - safeTop
        val wantsBelow = side == PopupSide.Below
        val fitsPreferred = (if (wantsBelow) below else above) >= height
        val putBelow =
            if (fitsPreferred) wantsBelow else (if (wantsBelow) above <= below else below > above)
        resolved = if (putBelow) PopupSide.Below else PopupSide.Above
        y = if (putBelow) anchorBottom + gap else anchorTop - gap - height
        originY = if (putBelow) 0f else 1f
        // Start edge of the popup on the anchor's start edge (the right edges in RTL).
        val leftAligned = (alignment == PopupAlignment.Start) != rtl
        x =
            when (alignment) {
                PopupAlignment.Center -> (anchorLeft + anchorRight - width) / 2
                else -> if (leftAligned) anchorLeft else anchorRight - width
            }
        originX =
            when (alignment) {
                PopupAlignment.Center -> 0.5f
                else -> if (leftAligned) 0f else 1f
            }
    } else {
        val toLeft = (side == PopupSide.Start) != rtl
        val left = (anchorLeft - gap) - safeLeft
        val right = safeRight - (anchorRight + gap)
        val fitsPreferred = (if (toLeft) left else right) >= width
        val putLeft = if (fitsPreferred) toLeft else (if (toLeft) right <= left else left > right)
        resolved = if (putLeft != rtl) PopupSide.Start else PopupSide.End
        x = if (putLeft) anchorLeft - gap - width else anchorRight + gap
        originX = if (putLeft) 1f else 0f
        y =
            when (alignment) {
                PopupAlignment.Start -> anchorTop
                PopupAlignment.Center -> (anchorTop + anchorBottom - height) / 2
                PopupAlignment.End -> anchorBottom - height
            }
        originY =
            when (alignment) {
                PopupAlignment.Start -> 0f
                PopupAlignment.Center -> 0.5f
                PopupAlignment.End -> 1f
            }
    }
    // Shift inside the safe area; a popup larger than it keeps its top and start edges visible
    // (the start edge is the right one in RTL).
    x =
        if (rtl) x.coerceAtLeast(safeLeft).coerceAtMost(safeRight - width)
        else x.coerceAtMost(safeRight - width).coerceAtLeast(safeLeft)
    y = y.coerceAtMost(safeBottom - height).coerceAtLeast(safeTop)
    return ResolvedPlacement(
        x,
        y,
        resolved,
        originX,
        originY,
        (anchorLeft + anchorRight) / 2,
        (anchorTop + anchorBottom) / 2,
    )
}

/**
 * One overlay's state: its nodes in the layer, its owner, its transition, its place in the stack.
 */
internal class OverlayEntry(
    val host: OverlayHost,
    private val siteOwner: Owner,
    private val site: NodeRegion?,
    val opener: OverlayEntry?,
    val properties: OverlayProperties,
    private val placement: OverlayPlacement,
    private val hasScrim: Boolean,
    /** Mounts the scrim into the catcher (when there is one) and the content into the container. */
    private val mountContent: (catcher: LNode?, container: LNode) -> Unit,
    private val onDismissRequest: () -> Unit,
) {
    val transition = Animatable(0f, threshold = 0.002f)
    val backProgress = Animatable(0f, threshold = 0.002f)
    val phase = signal(OverlayPhase.Entering)
    val resolved = externalSignal<ResolvedPlacement?>(null)
    /** What [OverlayScope.openedFromKeyboard] reads: true while open after a keyboard open. */
    val openedFromKeyboardSignal = externalSignal(false)

    /**
     * How the last open happened, kept through the exit (unlike the signal) so closing can give
     * focus back to the trigger with its ring when the open came from the keyboard.
     */
    var openedFromKeyboard: Boolean = false
    val backLayer = BackLayer(0)
    private val scope = OverlayScope(this)

    var node: OverlayEntryNode? = null
        private set

    private var contentNode: LNode? = null
    private var owner: Owner? = null

    /** Closing: inert, not modal, on its way out. */
    var closing = false
        private set

    /**
     * Releasing modality early while staying mounted for a custom exit animation (e.g. [SheetBase]
     * sliding down after [SheetState.hide]): immediately makes this overlay non-blocking and inert
     * so the screen beneath can be interacted with right away.
     */
    var releasing = false
        private set

    fun setReleasing(value: Boolean) {
        if (releasing == value) return
        releasing = value
        if (!isMounted || closing) return
        if (value) host.closing(this) else host.opened(this)
    }

    /** Whether anything read [OverlayScope.progress], so the exit has something to animate. */
    var exitAnimated = false

    /** What had focus below when this modal overlay opened (focus returns there). */
    var savedFocus: LNode? = null

    /**
     * What had accessibility focus when this overlay opened (restored via
     * ACTION_ACCESSIBILITY_FOCUS on close).
     */
    var savedAccessibilityFocus: LNode? = null

    /**
     * Whether a pane-appeared announcement is active for this overlay (cleared when closed or
     * hidden).
     */
    var announcedOpen = false

    /** Whether this overlay is exposed as an accessibility pane. */
    val isPane: Boolean
        get() = properties.modal || properties.paneTitle != null || properties.paneKind != null

    /** Whether this overlay is currently exposed as a live pane in the accessibility tree. */
    val isAccessiblePane: Boolean
        get() = isMounted && isPane && !effectivelyHidden && !siteInert && !closing && !releasing

    /** The opener (its region) is hidden or dormant: so is this overlay. */
    var siteHidden = false
        private set

    /**
     * The opener is inert (under a modal route or a modal overlay of its own): so is this overlay.
     */
    var siteInert = false
        private set

    /** Hidden, through its own opener or through the overlay it was opened from. */
    val effectivelyHidden: Boolean
        get() = siteHidden || opener?.effectivelyHidden == true

    val isMounted: Boolean
        get() = node != null

    /** Whether it makes what is below inert now. */
    val isBlocking: Boolean
        get() =
            isMounted &&
                !closing &&
                !releasing &&
                properties.modal &&
                !effectivelyHidden &&
                !siteInert

    /** Asked to close because the anchor is hidden; asked again only after it was visible again. */
    private var dismissRequested = false

    fun siteChanged() {
        val s = site ?: return
        val hidden = s.isHidden || s.isDormant
        val inert = s.isInert
        if (hidden == siteHidden && inert == siteInert) return
        siteHidden = hidden
        siteInert = inert
        if (isMounted) host.siteChanged(this)
    }

    fun requestDismiss() {
        if (!closing && !releasing && isMounted) onDismissRequest()
    }

    fun open() {
        val wasMounted = isMounted
        // Re-evaluating `open == true` while already mounted and not exiting is a no-op so an
        // un-memoized open expression never restarts transitions or re-triggers cancelTouches().
        if (wasMounted && !closing && !releasing) return
        closing = false
        releasing = false
        val anchorNode = (placement as? OverlayPlacement.Anchored)?.anchor?.node
        val hf = host.view.hostFocus
        val fromKeyboard = anchorNode != null && hf.focused === anchorNode && hf.focusedVisible
        openedFromKeyboard = fromKeyboard
        if (!wasMounted) mount()
        phase.value = OverlayPhase.Entering
        transition.animateTo(1f, properties.enter) { finished ->
            if (finished && !closing) phase.value = OverlayPhase.Open
        }
        host.opened(this)
        if (openedFromKeyboardSignal.peek() != fromKeyboard) {
            openedFromKeyboardSignal.value = fromKeyboard
        }
    }

    fun close() {
        if (!isMounted || closing) return
        closing = true
        openedFromKeyboardSignal.value = false
        phase.value = OverlayPhase.Exiting
        host.closing(this)
        if (!exitAnimated) {
            unmount() // nothing draws the exit: leave now rather than freeze until the spring
            // settles
            return
        }
        transition.animateTo(0f, properties.exit) { finished -> if (finished && closing) unmount() }
    }

    private fun mount() {
        val n =
            OverlayEntryNode().apply {
                paneTitle = properties.paneTitle
                paneKind = properties.paneKind
                isModalPane = properties.modal
            }
        node = n
        val anchored = placement as? OverlayPlacement.Anchored
        if (anchored != null) n.placer = { c, out -> place(anchored, c, out) }
        val catcher =
            if (properties.consumeOutsideTaps || hasScrim) {
                OverlayCatcherNode().also { c ->
                    c.setClickHandler { if (properties.dismissOnOutsideTap) requestDismiss() }
                    n.append(c)
                }
            } else {
                null
            }
        val container = LNode(LNode.BOX)
        if (anchored == null) {
            container.width = LNode.FILL
            container.height = LNode.FILL
        } else {
            container.blocksHits = true // the popup's own blank areas take touches
        }
        n.append(container)
        contentNode = container
        if (anchored != null && anchored.coversAnchor) coverAnchor(anchored.anchor, n)
        backLayer.order = ((properties.tier.ordinal.toLong() + 1L) shl 48) or host.nextOrder()
        host.add(this)
        owner =
            runWithOwner(siteOwner) {
                root {
                    val explicitDir = LocalExplicitLayoutDirection.current
                    if (explicitDir != null)
                        n.setExplicitRtl(explicitDir == crow.runtime.LayoutDirection.Rtl)
                    LocalOverlay(scope) {
                        LocalBackLayer(backLayer) {
                            registerBack()
                            ghost?.let { fadeGhost(it) }
                            if (properties.dismissOnBack || properties.dismissOnOutsideTap) {
                                n.addSemanticsActions(
                                    listOf(
                                        crow.ui.node.SemanticsAction(
                                            id = 0x00100000,
                                            label = null,
                                            available = { !closing && !releasing && isMounted },
                                            perform = {
                                                requestDismiss()
                                                true
                                            },
                                        )
                                    )
                                )
                            }
                            mountContent(catcher, container)
                        }
                    }
                    currentOwner()
                }
            }
    }

    private fun registerBack() {
        if (LocalBack.current == null) return
        if (!properties.modal && !properties.dismissOnBack) return
        // A modal overlay that doesn't dismiss on back still takes it (a mandatory dialog must not
        // let back pop the screen behind it), and suppresses previews below.
        onBack(
            enabled = { !closing && !releasing },
            preview = {
                if (!properties.dismissOnBack) {
                    null
                } else {
                    object : BackPreview {
                        override fun progress(event: crow.runtime.BackEvent) =
                            backProgress.snapTo(event.progress)

                        override fun cancel() = backProgress.animateTo(0f, Spring.Default)
                    }
                }
            },
        ) {
            if (properties.dismissOnBack) {
                requestDismiss()
                // Closed: the exit runs from the preview's pose. Vetoed (still open): it springs
                // back.
                backProgress.animateTo(0f, Spring.Default)
            }
        }
    }

    /** Leaves at once: the exit finished, or the opener is gone. */
    fun unmount() {
        val n = node ?: return
        val o = owner
        owner = null
        node = null
        contentNode = null
        closing = false
        releasing = false
        // The owner may already be disposed (it is a child of the opener's, disposed first).
        o?.dispose()
        concealed = null
        ghost = null
        host.remove(this, n)
        transition.snapTo(0f)
        backProgress.snapTo(0f)
        resolved.value = null
        openedFromKeyboard = false
        if (openedFromKeyboardSignal.peek()) openedFromKeyboardSignal.value = false
        dismissRequested = false
        exitAnimated = false
    }

    /** Whether ([x], [y]) in the window lies inside this overlay's content. */
    fun contains(x: Int, y: Int): Boolean {
        val c = contentNode ?: return false
        val b = IntArray(4)
        if (!c.visibleBoundsInRoot(b)) return false
        return x >= b[0] && x < b[2] && y >= b[1] && y < b[3]
    }

    private val anchorBounds = IntArray(4)

    /** The anchor this overlay is standing in for: not drawn until the overlay has left. */
    private var concealed: LNode? = null
        set(value) {
            if (field === value) return
            field?.isConcealed = false
            value?.isConcealed = true
            field = value
        }

    /** Draws the concealed anchor over the content while the two trade places. */
    private var ghost: AnchorGhostNode? = null

    private fun coverAnchor(anchor: AnchorRef, into: LNode) {
        exitAnimated = true // the anchor comes back at the end of the exit, never at its start
        concealed = anchor.node
        val g = AnchorGhostNode { concealed }
        g.fit()
        ghost = g
        into.append(g)
    }

    /** Fades the ghost with the transition; called in the overlay's own owner. */
    private fun fadeGhost(g: AnchorGhostNode) {
        val blur = host.env.density * GHOST_BLUR
        renderEffect({ (transition.value / GHOST_FADE).coerceIn(0f, 1f) }) { t, _ ->
            g.setLayerProperties(alpha = 1f - t)
            g.setLayerBlur(if (t < 1f) t * blur else 0f)
        }
    }

    private fun place(anchored: OverlayPlacement.Anchored, content: LNode, out: IntArray) {
        val anchorNode = anchored.anchor.node
        if (content is AnchorGhostNode) {
            // Placed after the content, which has just read where the anchor is.
            out[0] = anchorBounds[0] - (anchorNode?.marginLeft ?: 0)
            out[1] = anchorBounds[1] - (anchorNode?.marginTop ?: 0)
            return
        }
        if (anchored.coversAnchor && anchorNode != null) concealed = anchorNode
        if (anchorNode == null || !anchorNode.visibleBoundsInRoot(anchorBounds)) {
            if (anchored.dismissWhenAnchorHidden && !dismissRequested && !closing) {
                // Once per hiding; the caller's state changes in the next flush (never one run from
                // inside layout or drawing), like any input.
                dismissRequested = true
                requestDismiss()
            }
            val last = resolved.peek()
            out[0] = last?.x ?: 0
            out[1] = last?.y ?: 0
            return
        }
        dismissRequested = false
        val env = host.env
        val insets = env.insets
        val safe = WindowInsetsType.SafeDrawing
        val windowW = host.root.measuredWidth
        val windowH = host.root.measuredHeight
        val margin = env.px(anchored.margin)
        val anchorW = anchorBounds[2] - anchorBounds[0]
        val anchorH = anchorBounds[3] - anchorBounds[1]
        val vertical = anchored.side == PopupSide.Below || anchored.side == PopupSide.Above
        val gap =
            when {
                !anchored.coversAnchor -> env.px(anchored.gap)
                vertical -> -anchorH
                else -> -anchorW
            }
        // In the anchor's place it may be as close to an edge as the anchor is: kept further off,
        // it
        // would slip off the anchor's line and show a sliver of what stands beside it.
        val covered = if (anchored.coversAnchor) anchorBounds else null
        fun near(edge: Int, side: Int) = covered?.let { minOf(edge, it[side]) } ?: edge
        fun far(edge: Int, side: Int) = covered?.let { maxOf(edge, it[side]) } ?: edge
        val placed =
            placePopup(
                anchorBounds[0],
                anchorBounds[1],
                anchorBounds[2],
                anchorBounds[3],
                content.measuredWidth,
                content.measuredHeight,
                near(untrack { insets.left(safe) } + margin, 0),
                near(untrack { insets.top(safe) } + margin, 1),
                far(windowW - untrack { insets.right(safe) } - margin, 2),
                far(windowH - untrack { insets.bottom(safe) } - margin, 3),
                anchored.side,
                anchored.alignment,
                gap,
                rtl = anchorNode.effectiveRtl(),
            )
        val r =
            placed.copy(
                anchorWidth = anchorW,
                anchorHeight = anchorH,
                anchorRadius = anchorNode.drawnCornerRadius(),
            )
        out[0] = r.x
        out[1] = r.y
        if (resolved.peek() != r) resolved.value = r
    }
}

/** How much of an overlay's opening its anchor's own drawing takes to fade out over it. */
private const val GHOST_FADE = 0.14f

/** How blurred (dp) it is by then. */
private const val GHOST_BLUR = 6f

/**
 * A host's overlay stack: the layer above the content (kept as the root's last child), the entries
 * in z order, and everything derived from them: which nodes are inert (all below the topmost modal
 * overlay; derived, never counted, so closing out of order is right), where focus goes back to,
 * Escape, and outside touches for overlays that don't take them.
 */
internal class OverlayHost(val view: PlatformHost, val root: LNode, val env: UiEnv) {

    private val layer =
        LNode(LNode.BOX)
            .apply {
                width = LNode.FILL
                height = LNode.FILL
            }
            .also { view.hostOverlayLayerRoot = it }
    private val entries = ArrayList<OverlayEntry>()
    private var order = 0L
    private var hooked = false

    fun nextOrder(): Long = ++order

    fun add(entry: OverlayEntry) {
        val n = entry.node ?: return
        keepLayerOnTop()
        val insertIndex = entries.indexOfFirst {
            it.properties.tier.ordinal > entry.properties.tier.ordinal
        }
        if (insertIndex >= 0) {
            val beforeNode = entries[insertIndex].node
            if (beforeNode != null) layer.insertBefore(n, beforeNode) else layer.append(n)
            entries.add(insertIndex, entry)
        } else {
            layer.append(n)
            entries += entry
        }
        n.invalidateLayout() // append/insert into an already laid-out tree needs telling
        if (!hooked) {
            hooked = true
            view.hostBeforeDraw += ::beforeDraw
            view.hostEscapeHandler = ::escape
            view.hostTouchDownListener = ::touchDown
        }
    }

    fun remove(entry: OverlayEntry, node: OverlayEntryNode) {
        val a11yFocused = if (entry.announcedOpen) view.hostAccessibilityFocusedNode() else null
        entries.remove(entry)
        layer.remove(node)
        if (entry.savedFocus != null) restoreFocus(entry, node)
        update()
        if (entry.announcedOpen) {
            entry.announcedOpen = false
            view.hostOnOverlayClosed(node)
            if (entry.savedAccessibilityFocus != null)
                restoreAccessibilityFocus(entry, node, a11yFocused)
        } else if (!hasActiveChildOverlay(entry)) {
            entry.savedAccessibilityFocus = null
        }
        if (entries.isEmpty() && hooked) {
            hooked = false
            view.hostBeforeDraw -= ::beforeDraw
            view.hostEscapeHandler = null
            view.hostTouchDownListener = null
        }
    }

    fun opened(entry: OverlayEntry) {
        val entryNode = entry.node
        if (entry.properties.modal && !entry.effectivelyHidden) {
            if (entry.properties.cancelTouchesOnOpen) {
                // A touch in progress below must not stay pressed or keep scrolling under the
                // finger, except the hold that opened a menu: it goes on to pick from it.
                val picks = entry.properties.paneKind == PaneKind.Menu && view.hostIsHolding
                if (!picks) view.hostCancelTouches()
            }
            if (entry.properties.focusPolicy == FocusPolicy.Trap) {
                val focused = view.hostFocus.focused
                if (focused != null && (entryNode == null || !isInside(focused, entryNode)))
                    entry.savedFocus = focused
                if (focused != null && (entryNode == null || !isInside(focused, entryNode)))
                    view.hostFocus.clearFocus() // also suspends the IME
            }
        } else if (entry.openedFromKeyboard && !entry.effectivelyHidden) {
            val focused = view.hostFocus.focused
            if (focused != null && (entryNode == null || !isInside(focused, entryNode))) {
                entry.savedFocus = focused
            }
        }
        val shouldAnnounce = entry.isAccessiblePane && !entry.announcedOpen
        if (shouldAnnounce) {
            val a11yFocused = view.hostAccessibilityFocusedNode()
            entry.savedAccessibilityFocus =
                if (a11yFocused != null && (entryNode == null || !isInside(a11yFocused, entryNode)))
                    a11yFocused
                else null
        }
        update()
        if (shouldAnnounce && entryNode != null) {
            entry.announcedOpen = true
            view.hostOnOverlayOpened(entryNode)
        }
    }

    fun closing(entry: OverlayEntry) {
        val entryNode = entry.node
        val a11yFocused = if (entry.announcedOpen) view.hostAccessibilityFocusedNode() else null
        update()
        if (entry.announcedOpen) {
            entry.announcedOpen = false
            entryNode?.let { view.hostOnOverlayClosed(it) }
        }
        if (entry.savedFocus != null) restoreFocus(entry, entryNode)
        if (entry.savedAccessibilityFocus != null)
            restoreAccessibilityFocus(entry, entryNode, a11yFocused)
    }

    fun siteChanged(entry: OverlayEntry) {
        val entryNode = entry.node
        val wasAnnounced = entry.announcedOpen
        val a11yFocused = if (wasAnnounced) view.hostAccessibilityFocusedNode() else null
        update()
        val shouldBeAnnounced = entry.isAccessiblePane
        if (!wasAnnounced && shouldBeAnnounced && entryNode != null) {
            entry.announcedOpen = true
            view.hostOnOverlayOpened(entryNode)
        } else if (wasAnnounced && !shouldBeAnnounced) {
            entry.announcedOpen = false
            entryNode?.let { view.hostOnOverlayClosed(it) }
            if (entry.savedAccessibilityFocus != null)
                restoreAccessibilityFocus(entry, entryNode, a11yFocused)
        }
    }

    /**
     * Returns accessibility focus to the virtual node that had it when [entry] opened, or along the
     * chain of openers if that node is gone or no longer exposed.
     */
    private fun restoreAccessibilityFocus(
        entry: OverlayEntry,
        entryNode: OverlayEntryNode?,
        focusedBeforeClose: LNode?,
    ) {
        if (!view.hostHasAccessibilityProvider) {
            if (!hasActiveChildOverlay(entry)) entry.savedAccessibilityFocus = null
            return
        }
        // If accessibility focus is already on a node outside this overlay, the user moved on.
        if (
            focusedBeforeClose != null &&
                (entryNode == null || !isInside(focusedBeforeClose, entryNode))
        ) {
            if (!hasActiveChildOverlay(entry)) entry.savedAccessibilityFocus = null
            return
        }
        var e: OverlayEntry? = entry
        while (e != null) {
            val target = e.savedAccessibilityFocus
            if (target != null && view.hostRequestAccessibilityFocus(target)) {
                break
            }
            e = e.opener
        }
        if (!hasActiveChildOverlay(entry)) entry.savedAccessibilityFocus = null
    }

    private fun hasActiveChildOverlay(entry: OverlayEntry): Boolean = entries.any {
        it.opener === entry && !it.closing && !it.releasing && it.isMounted
    }

    /**
     * Returns focus to where it was when [entry] opened, or along the chain of openers if that is
     * gone.
     */
    private fun restoreFocus(entry: OverlayEntry, entryNode: OverlayEntryNode?) {
        val focused = view.hostFocus.focused
        val trapsFocus = entry.properties.modal && entry.properties.focusPolicy == FocusPolicy.Trap
        if (focused != null) {
            if (entryNode == null || !isInside(focused, entryNode)) {
                entry.savedFocus = null
                return // the user already moved on
            }
        } else if (!trapsFocus) {
            // Non-modal overlays never clear focus on open; if focus is null (e.g. a tooltip
            // closing after clearFocus() or an outside tap clearing focus), do not pull focus
            // back to the trigger.
            entry.savedFocus = null
            return
        }
        var e: OverlayEntry? = entry
        while (e != null) {
            val target = e.savedFocus
            if (target != null && target.canTakeFocus) {
                view.hostFocus.requestFocus(target, fromKeyboard = e.openedFromKeyboard)
                break
            }
            e = e.opener
        }
        entry.savedFocus = null
    }

    private fun isInside(node: LNode, container: LNode): Boolean {
        var p: LNode? = node
        while (p != null) {
            if (p === container) return true
            p = p.parent
        }
        return false
    }

    /** Re-derives what the stack decides: dormancy, inertness and the layer's place. */
    fun update() {
        keepLayerOnTop()
        var covered = false
        for (i in entries.indices.reversed()) {
            val e = entries[i]
            val n = e.node ?: continue
            n.isDormant = e.effectivelyHidden
            n.isInert = e.siteInert || e.closing || e.releasing
            n.isCoveredByOverlay = covered
            if (e.isBlocking) covered = true
        }
        coverContent(covered)
    }

    private var contentCovered = false

    private fun coverContent(covered: Boolean) {
        contentCovered = covered
        for (i in 0 until root.childCount) {
            val c = root.child(i)
            if (c !== layer) c.isCoveredByOverlay = covered
        }
    }

    private fun keepLayerOnTop() {
        val count = root.childCount
        if (count > 0 && root.child(count - 1) === layer) return
        if (layer.parent === root) root.remove(layer)
        root.append(layer)
        layer.invalidateLayout()
    }

    private fun beforeDraw() {
        keepLayerOnTop()
        // Content that appeared at the top level while a modal is open is covered too.
        if (contentCovered) coverContent(true)
        for (e in entries) e.node?.followAnchor()
    }

    private fun escape(): Boolean {
        for (i in entries.indices.reversed()) {
            val e = entries[i]
            if (!e.isMounted || e.closing || e.releasing || e.effectivelyHidden || e.siteInert)
                continue
            if (e.properties.dismissOnEscape) {
                e.requestDismiss()
                return true
            }
            if (e.properties.modal)
                return true // a modal that ignores Escape still keeps it from below
        }
        return false
    }

    private fun touchDown(x: Int, y: Int) {
        var dismissed = false
        for (i in entries.indices.reversed()) {
            val e = entries[i]
            if (!e.isMounted || e.closing || e.releasing || e.effectivelyHidden || e.siteInert)
                continue
            if (e.contains(x, y)) break // the touch is inside this one: nothing below it closes
            // Overlays that take outside taps close on the tap itself (their catcher's click).
            if (e.properties.dismissOnOutsideTap && !e.properties.consumeOutsideTaps) {
                e.requestDismiss()
                dismissed = true
            }
            if (e.properties.modal || e.properties.consumeOutsideTaps) break
        }
        if (dismissed) flush()
    }
}
