# Crow Overlays, Sheets, Popups, Balloons & Guides Reference

Packages: `crow.ui` (`:crow-ui`), `crow.runtime` (`OverlayQueueState`), `crow.guide` (`:crow-guide`).

## Core `Overlay` Primitive (`crow.ui`)

```kotlin
Overlay(
    open = isOpen, // ONLY live parameter; all others are @Once
    onDismissRequest = { isOpen = false },
    properties = OverlayProperties(
        modal = true,
        dismissOnBack = true,
        dismissOnOutsideTap = true,
        consumeOutsideTaps = true,
        dismissOnEscape = true,
        focusPolicy = FocusPolicy.Trap, // Trap (clears & restores focus/IME) | None
        paneTitle = "Dialog",
        cancelTouchesOnOpen = true,
        tier = OverlayTier.SheetOrDialog, // SheetOrDialog < SpotlightOrTour < BalloonOrTooltip < ToastOrSnackbar
    ),
    placement = OverlayPlacement.Window, // or OverlayPlacement.Anchored(anchor, side, alignment, gap, dismissWhenAnchorHidden)
    scrim = { DimScrim() },
) {
    // LocalOverlay.current gives OverlayScope: phase (Entering|Open|Exiting), progress (0..1), backProgress (0..1), placement, dismiss()
    Box(Modifier.consumeTouches()) { /* content */ }
}
```
- **Non-modal toast/snackbar pattern:** `OverlayProperties(modal = false, dismissOnBack = false, dismissOnOutsideTap = false, consumeOutsideTaps = false, dismissOnEscape = false, tier = OverlayTier.ToastOrSnackbar)` + `Modifier.consumeTouches()` on the banner surface + cache last visible payload for exit spring.
- **`AnchorRef`:** Create `val anchor = AnchorRef()`, attach `Modifier.anchor(anchor)` to **exactly one** live node. Exposes `isAttached` (tracked), `isVisible()`, `bringIntoView()`.

## Unstyled Overlay Bases (`crow.ui`)

| Base | Key API & Notes |
|---|---|
| `DialogBase` | `DialogBase(open, onDismissRequest, properties, scrim = { DimScrim() }, transition = null) { ... }` — centers inside `SafeDrawing` insets with `consumeTouches()`; by default the content fades with the scrim. |
| `PopupBase` | `PopupBase(open, anchor, onDismissRequest, side = PopupSide.Below, alignment = PopupAlignment.Start, gap = 0.dp, dismissWhenAnchorHidden = true, transition = null) { ... }` — auto-flips/shifts in RTL and tracks anchor on scroll every frame; by default fades and slides 6 dp out of the anchor. |
| `SheetBase` | `val state = SheetState(detents = listOf(SheetDetent.Medium, SheetDetent.Large), dismissible = true)` (`Large`, `Medium`, `Fraction(f)`, `Height(dp)`). `state.show()`, `hide()`, `expand()`, `collapse()`; tracked `isVisible`, `current`, `openness`, `expansion`. Moves via layer `offset` (zero relayout), handles nested scroll handoff & predictive back sink. |
| `BalloonBase` | `val state = BalloonState()`. `BalloonBase(state, anchor, side = PopupSide.Above, arrow = BalloonArrow(), cornerRadius = 14.dp, duration = null, surface = { Modifier.balloonBackground(it, { bgColor }, { borderColor }) /* live lambda or static Int, or Modifier.balloonGlass(it) */ }) { ... }`. Default transition uses fade+slide (no scale, which would frost glass). |
| `TooltipBase` | `val state = tooltipState(timeout = 1500.milliseconds, hasControls = false)`. Attach `Modifier.anchor(anchor).tooltipTrigger(state)` on trigger (long-press auto-dismiss, hover/focus persistent). |
| `SpotlightScrim` | `SpotlightScrim(target = SpotlightTarget(anchor, SpotlightShape.RoundedRect, padding = 8.dp), passThroughCutout = false, onTargetTap = {}, onOutsideTap = {})` — 5D spring-morphing cutout. |

**Overlay motion:** pass your design system's enter/exit as `transition = { overlay -> Modifier.graphicsLayer { val p = overlay.progress.value; alpha = p; ... } }` (`BalloonBase` takes the same). If your content already animates itself from `progress`, pass `transition = { Modifier }` so the default doesn't stack. An overlay stays mounted through its exit only if something read `overlay.progress`; one that reads nothing leaves on the frame it closes (no frozen-then-pop).

## Overlay Queue (`crow.runtime` + `crow.ui`)

```kotlin
val queue = overlayQueueState<ToastPayload>() // auto-wires Android AccessibilityManager timeout scaler
// Custom hosts (e.g. SnackbarHost / Toaster) can read the host's scaler directly without allocating a queue:
val scaler = timeoutScaler() // (duration: Duration, hasControls: Boolean) -> Duration
// In a coroutine:
val result: QueueResult = queue.show(payload, duration = 4.seconds, hasControls = true) // Dismissed | ActionPerformed | TimedOut
// In exiting item callback, always pass the item so late dismisses never close the next item:
queue.dismiss(item, QueueResult.Dismissed)
```

## Guides: Contextual Tips & Multi-Step Tours (`crow.guide`)

### Tips & Rules (`Tip`, `TipCenter`)
```kotlin
object AppTips {
    val BrewLogged = TipEvent("brew_logged")
    val DialInTip = Tip(
        id = "dial_in",
        priority = 10, // higher wins arbitration
        rules = tipRules {
            event(BrewLogged) { count >= 2 }       // EventWindow: count, lastAtMs, countWithin(duration)
            state { !store.hasUsedScale.value }    // reactive Crow signal predicate!
            maxDisplays(3)
            notBefore(24.hours, sinceInstall = true)
        },
    )
}

val center = TipCenter(
    store = FileTipStore(File(context.filesDir, "crow-guide/tips.dat")), // or InMemoryTipStore()
    maxTipsPerSession = 1,
    minIntervalMs = 0L,
    quietWindowMs = 600L,
)
// Provide once at root: LocalTipCenter(center) { ... }
// Record events: center.record(AppTips.BrewLogged)
// Invalidate when user completes action: center.invalidate(AppTips.DialInTip, InvalidationReason.ActionPerformed)
```
- **Inline tip:**
  ```kotlin
  InlineTip(AppTips.DialInTip) { // InlineTipScope: tip, dismiss(reason = Dismissed)
      TipCard(onDismiss = { dismiss() })
  }
  ```
- **Anchored tip balloon:** `TipBalloon(tip = AppTips.DialInTip, anchor = anchor, surface = { Modifier.balloonGlass(it) }) { ... }` — waits for `anchor.isAttached` and `quietWindowMs`, renders on `OverlayTier.BalloonOrTooltip`.

### Multi-Step Guided Tours (`tour`, `TourController`, `TourHost`)
```kotlin
val onboardingTour = tour(id = "welcome_v1") {
    step(
        id = "add-brew",
        title = "Log your first brew",
        body = "Tap here to record dose, yield, and tasting notes.",
        shape = SpotlightShape.Circle,
        side = PopupSide.Above,
        interaction = TourInteraction.Block, // Block | AdvanceOnTarget | PassThrough
        route = Routes.Brews,                // auto-navigates via Router!
        prepare = { /* optional suspend prep */ },
        targetTimeoutMs = 3_000L,
    )
}

val controller = TourController(
    tour = onboardingTour,
    tipCenter = center,
    router = router,
    // Omit `dispatcher` in production (defaults to main looper); pass `Dispatchers.Unconfined` in unit tests.
    onFinish = { /* ... */ },
)
// Tag targets on any screen:
Box(Modifier.tourTarget(controller, "add-brew")) { ... }
// Mount once in root _layout.kt:
TourHost(controller = controller) { // TourCardScope: step, index, totalSteps, hasPrevious, hasNext, next, previous, skip
    TourCard(step.title, step.body, onNext = next, onSkip = skip)
}
// Launch: controller.start() / controller.startIfNeeded() / controller.resume()
```
`TourController` navigates across routes, flushes signals, polls until `anchor.isAttached` (pausing timeout while `isRouteLoading() || isTransitionPending`), calls `anchor.bringIntoView()`, and auto-skips missing targets so users are never stranded.
