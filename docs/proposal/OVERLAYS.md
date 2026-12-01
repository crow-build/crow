# Design: overlays (dialogs, sheets, popups, menus, tooltips, snackbars)

Status: **step 1 built** (2026-11-22): `Overlay`, `DialogBase`, `PopupBase` in `crow/ui/Overlays.kt`; see "What step 1 built" at the end. **v2 after Gemini's review** (2026-11-22): its decisions (owner-alive Entering/Open/Exiting lifecycle, overlays following their opener's dormancy, stack-derived inertness, same-frame placement from visual bounds with RTL, split properties and a scrim slot, `OverlayScope`, a generic queue in core, tooltip triggers, two-path sheet drag, single-window Android hardening) supersede this draft where they differ. The headless contract every overlay component (and the Material skin) builds on. Today Crow has modal *routes* (a dialog as a back-stack destination) and the host's overlay list for shared-element flights; it has no state-driven overlays.

## 1. Requirements

Every overlay, whatever it looks like, needs the same ten things, and getting any one wrong is a bug users notice:

1. **A layer above the content**, in the same window (no extra `Window`, so insets, theming and shared transitions keep working), drawn in open order.
2. **Positioning:** full-window (dialog, sheet, scrim) or **anchored** to a node (menu, popup, tooltip, dropdown): placed beside the anchor's bounds in root coordinates, flipped or shifted to stay on screen and above the keyboard, following the anchor if it scrolls or moves.
3. **Modality:** a modal overlay makes everything below it inert (no touches, no focus, hidden from accessibility), with a scrim; a non-modal one (tooltip, snackbar, popup) passes touches outside it through.
4. **Dismissal:** by back (with the predictive-back preview), by a tap outside (configurable), by Escape on a keyboard, by the caller's state; never by a touch that started inside and ended outside.
5. **Focus:** a modal overlay traps focus while open and returns it to where it was when it closes; the first focusable element (or a designated one) gets focus on open for keyboard and TalkBack users.
6. **Accessibility:** modal overlays are announced (pane title), TalkBack can't leave them, and closing announces the return.
7. **Motion:** enter and exit animations that are interruptible (closing mid-enter reverses from where it is), using exit ghosts (the overlay stays drawn and inert while it leaves).
8. **IME:** dialogs and sheets move above the keyboard; an anchored popup avoids it.
9. **State, not callbacks:** the caller's state says whether an overlay is open (`open = showDialog`), so it survives configuration changes and process death like any state, and opening twice is idempotent.
10. **Lifetime:** an overlay's content is owned by the place that opened it (its contexts, its graph, its saved state), not by the host, so a screen leaving the stack closes its overlays.

## 2. The contract

```kotlin
// Headless bases in crow-ui (Material and other skins style them):
@Ui fun DialogBase(open: Boolean, onDismissRequest: () -> Unit, properties: OverlayProperties = …, content: @Ui () -> Unit)
@Ui fun SheetBase(state: SheetState, onDismissRequest: () -> Unit, content: @Ui () -> Unit)        // detents, drag through nested scroll
@Ui fun PopupBase(open: Boolean, anchor: AnchorRef, placement: Placement, onDismissRequest: () -> Unit, content: @Ui () -> Unit)
@Ui fun TooltipBase(state: TooltipState, anchor: AnchorRef, content: @Ui () -> Unit)                // long press, hover, focus
class SnackbarHostState { suspend fun show(message, action, duration): SnackbarResult }             // a queue, one at a time

class OverlayProperties(val modal: Boolean = true, val dismissOnBack: Boolean = true,
                        val dismissOnOutsideTap: Boolean = true, val scrim: Int? = default, val focusOnOpen: Boolean = true)

// Anchors: any node can be one.
val anchor = AnchorRef(); Box(Modifier.anchor(anchor)) { … }
```

Underneath, one primitive: `Overlay(open, properties, placement) { }` that mounts its content into a **host overlay layer** at the place it was declared (same owner, same contexts), registers with the host's overlay stack (order, modality, inert-below, focus trap, back handler with preview, accessibility pane), and keeps an exit ghost while closing. `DialogBase`, `SheetBase`, `PopupBase`, `TooltipBase` and modal routes are all built on it, so they stack and interact correctly (a menu inside a dialog, a dialog over a sheet, back closing the topmost).

**Placement** for anchored overlays: the anchor's bounds from `onGloballyPositioned` (the `layout-callbacks` task), a preferred side and alignment, flipped to the other side when it doesn't fit, shifted inside the safe area and above the IME, re-placed in the layout phase when the anchor moves (scrolling a list with an open menu keeps it attached, or closes it if the anchor scrolls away, per `Placement.onAnchorHidden`).

**Sheets:** `SheetState` holds detents (hidden, partially expanded, expanded) and the current offset as a signal; dragging the handle or the content (nested scroll: the sheet takes the scroll until fully expanded, then the content scrolls) moves it in the layer phase, and releasing settles to a detent with a spring carrying the fling velocity. Predictive back previews the sheet moving down.

## 3. Plan

1. The `Overlay` primitive and the host overlay layer (crow-ui): stack, modality, inert-below, focus trap and restore, back with preview, accessibility pane, exit ghosts, IME. Migrate modal routes onto it.
2. `DialogBase` and `PopupBase` (with `layout-callbacks`), then `SheetBase` (with nested scroll and `scroll-state`), `TooltipBase`, snackbars.
3. Material: `AlertDialog`, `ModalBottomSheet`, `DropdownMenu`, `Tooltip`, `Snackbar` (agent lanes).

## 4. Open questions

1. Should overlays mount where they're declared (owner and contexts of the caller, as here) or at the host (Compose's `Popup` creates a separate composition)? Declared-site keeps contexts and lifetimes right; does it complicate z-order or hit testing?
2. Should a modal route and a `DialogBase` be the same thing with two entry points (state vs navigation), or stay separate?
3. Sheet drag: own gesture handling, or entirely through nested scroll (a sheet as a scroll container of its own offset)?
4. Anchored placement when the anchor is inside a scrolled or transformed (scaled, translated) layer: use the visual bounds (after layer transforms) or the layout bounds?

## What step 1 built (2026-11-22)

- **`Overlay(open, onDismissRequest, properties, placement, scrim) { }`**, the primitive. The overlay's owner is a child of the caller's (contexts, injection graph and saved state are the caller's); its nodes go into an overlay layer kept as the host root's last child. Each overlay is an entry node holding an outside-tap catcher (with the scrim slot, hidden from accessibility) and the content container. `OverlayScope` (from `LocalOverlay`) gives `phase`, `progress` (0 to 1 on a spring), `backProgress` and the resolved anchored `placement`.
- **Lifecycle:** `open` is a live prop. Opening mounts once and animates `progress` to 1; closing makes it inert and non-modal at once and unmounts when `progress` reaches 0; reopening mid-exit reverses the same mount. The opener leaving removes it immediately.
- **Dormancy:** regions notify state listeners; an overlay is dormant while its opener's region is hidden or dormant (or the overlay it was opened from is), inert while the opener is inert. Hidden overlays are never modal.
- **Stacking and inertness:** derived on every change from the stack, top down: everything below the topmost visible modal entry (entries and the root's content) is marked with a separate covered-by-overlay flag, so overlays never fight the navigator's own inert flag.
- **Back:** `BackLayer` and `LocalBackLayer` in `crow-runtime`: back goes to the topmost layer with a live handler, so an overlay keeps back over handlers registered later beneath it. A modal that doesn't dismiss on back registers a swallowing handler. Predictive back drives `backProgress`; a vetoed dismissal springs back.
- **Focus and input:** opening a modal with `FocusPolicy.Trap` saves and clears focus (hiding the keyboard) and cancels the touch in progress below; closing restores focus along the opener chain if the target can still take it. Escape dismisses the topmost overlay that allows it (a modal that doesn't still keeps it from below).
- **Touches:** `Modifier.consumeTouches()` makes a surface take touches on its blank areas (dialogs wrap their content in it; anchored content gets it automatically). Non-modal overlays with `dismissOnOutsideTap` and without `consumeOutsideTaps` close on a touch-down outside and let it through.
- **Placement:** `placePopup` is pure (anchor rect, content size, safe area from `SafeDrawing` insets, side, alignment, gap, RTL): flip when the preferred side lacks room and the other has more, then shift inside the safe area keeping the top and start edges visible. The anchor's bounds are its drawn bounds (scroll offsets and layer translations of its ancestors) intersected with clipping ancestors; the host re-runs placement before each draw, so the popup follows a scroll in the same frame, and an anchor clipped away asks for dismissal.
- **Tests:** `OverlayTest` (9 behaviors on the headless host), `PlacementTest` (3 properties over 2,000 random cases each), `BackLayerTest`.

Not yet: accessibility pane titles and appear/disappear announcements and explicit accessibility-focus restore; the `FLAG_SECURE` and status-bar contrast bridge; `imePolicy`; exit ghosts for forced unmounts (an overlay whose opener is torn down disappears at once); modal routes on the primitive; sheets, tooltips and the queue.
