# Design: balloons, coach marks and tours

Status: **draft v1** (2026-11-22); reviewed by Gemini (2026-11-23): its decisions, at the end, are binding. Requested by the owner: "a balloon / introduction guide library, like skydoves' Balloon".

## 1. Prior art

| | Strength | Trade-offs for Crow |
|---|---|---|
| **skydoves Balloon** | Rich tooltip balloons: arrow on any side with position ratio, many animations, overlay with a highlighted anchor, sequential balloons, show-once persistence | View-based `PopupWindow` (Compose support wraps it): a separate window, so insets, theming, accessibility and predictive back must be bridged across windows; positioning is imperative; no tours across screens |
| **TapTargetView, takusemba/Spotlight, Intro Showcase (Compose)** | Spotlight cutouts and step sequences | One look each; cutouts are circles or rects; targets must be on screen; no persistence or analytics conventions |
| **react-joyride, Shepherd.js, Intro.js** (web) | Declarative multi-step tours, scrolling targets into view, progress and skip, callbacks | Web only; DOM positioning |
| **TipKit** (Apple) | Rules for *when* to show a tip (events, counts, dates), show-once and display frequency, popover and inline tips | Apple only; one look |

**Ours:** balloons and tours built on core overlays (same window, same contexts, back and accessibility handled), with **TipKit's rules** for when to show, **Joyride's tours** that scroll targets into view and cross screens, cutouts shaped like the target itself, morphing between steps, and all of it state you can test headless.

## 2. Balloon

```kotlin
val hint = BalloonState()
Icon(Icons.Filter, Modifier.balloon(hint) { Text("Filter by type") })
LaunchOnce("filter-hint") { hint.show() }        // or triggers: tap, long press, focus, hover
```

- On `PopupBase` (overlays step 1): placed by the pure, property-tested placement (flips, shifts inside the safe area and above the keyboard, follows the anchor while scrolling in the same frame, closes when the anchor scrolls away).
- **The arrow tracks the anchor:** when the balloon shifts to stay on screen, the arrow slides along its edge to keep pointing at the anchor's center (or a ratio), and its shape is part of the balloon's outline (one path: shadow and glass follow it).
- Any content and any style: Material, Lens (a glass balloon whose arrow is part of the lens), or custom; a `BalloonStyle` with shape, arrow size, colors, elevation.
- Motion: grows from the arrow's tip (transform origin from placement), interruptible, with predictive back shrinking it under the finger.
- Dismissal: tap outside, back, Escape, timeout (respecting the user's accessibility timeout), or the caller's state.
- Accessibility: announced politely as the anchor's hint, focusable, and never traps focus unless modal.

## 3. Tips with rules (TipKit's idea, typed)

```kotlin
object FilterTip : Tip(id = "filter") {
    override val rules = rules {
        event(AppEvents.searched) { count >= 3 }   // after the third search
        maxDisplays(1); notBefore(days = 1, since = install)
    }
}
Icon(Icons.Filter, Modifier.tip(FilterTip) { Text("Filter by type") })
```

`TipCenter` stores displays and events (DataStore), enforces a global frequency (one tip per session by default), and exposes `FilterTip.shouldShow` as a signal. `tip.invalidate(Reason.ActionPerformed)` retires a tip once the user did what it teaches.

## 4. Tours (coach marks)

```kotlin
val tour = Tour(id = "onboarding") {
    step(Steps.search, title = "Search everything", body = "…")
    step(Steps.filter, title = "Narrow it down", shape = TargetShape.Clip)
    step(Steps.profile, route = Routes.Profile)      // navigates there, then highlights
}
SearchField(Modifier.tourTarget(tour, Steps.search))
```

- **Spotlight:** a scrim with a cutout shaped like the target (its clip shape, or circle, or rounded rect with padding), drawn as an SDF in one shader pass; between steps the cutout **morphs** (position, size, corner radius on a spring) instead of jumping.
- **Targets anywhere:** a target off screen is scrolled into view (bring-into-view through every enclosing scroller); a step on another route navigates there (typed routes) and waits for the target to mount; a target that never appears skips with a reported reason.
- **Navigation:** next, previous, skip, progress dots; back goes to the previous step with a predictive-back preview; taps on the target can either advance the tour or act normally (`passThrough`).
- **Persistence and analytics:** completion and the last step are saved (resume after process death), `onStep`/`onFinish`/`onSkip` callbacks for analytics, and `tour.startIfNeeded()` honors the same rules as tips.
- **Testing:** `headless { … }.use { app -> app.tour("onboarding").next() }` plus `find` on the step balloon, so onboarding is covered by tests.

## 5. Why it beats the alternatives

Same-window overlays (no PopupWindow), anchors followed in the same frame through scrolls, arrows that keep pointing when the balloon shifts, cutouts in the target's own shape that morph between steps, tours that cross screens and scroll targets into view, TipKit-style rules with storage, and predictive back, accessibility and headless tests from core.

## 6. Open questions for review

1. Module: core gets `BalloonBase` and the spotlight scrim (neutral), skins style them; tips and tours in a small `crow-guide` module (it needs storage)?
2. Should a tour's scrim block the whole app (modal) by default, or only dim and let the target be used (`passThrough`)?

## 7. Maintainer's self-review (Gemini's review pending)

Gemini couldn't be reached on 2026-11-22 (the agy CLI returned "User location is not supported"); its review replaces this section when it can run. My own pass:

1. **A tour must never strand the user:** a step whose target never appears times out and skips; leaving the screen pauses the tour; back from the first step ends it; the scrim never blocks system gestures.
2. **Accessibility:** with TalkBack on, the spotlight's hole isn't meaningful; steps are announced as a modal pane with next and skip actions, and the target gets accessibility focus.
3. **Answers:** (1) yes: `BalloonBase` and the spotlight scrim in core, tips and tours in `crow-guide`; (2) modal by default, `passThrough` per step.

## 8. Decisions after review (Gemini, 2026-11-23)

Binding, superseding §2–§4 where they differ:
1. `BalloonBase` and `SpotlightScrim` in core (neutral); `TipCenter` and `Tour` in `crow-guide`.
2. A **rounded-triangle SDF** joins the glass shader, so a glass balloon's arrow refracts and casts shadow with it; morphing cutouts are limited to circle, capsule and rounded rect, with a mask crossfade for other shapes; cutouts are clipped to the target's visible bounds.
3. **Strict overlay tiers** in the single window: content < sheet and dialog < spotlight and tour < balloon and tooltip < toast and snackbar.
4. Each step can `prepare` (scroll a lazy list to its item, load data) before the target is awaited; waiting for a target on another route follows that route's loading state, so slow networks don't skip steps.
5. **Inline tips** (in the flow of a list or form), **reactive rules** (signals, TipKit's parameters), priorities, preloaded state at startup, and a quiet window after gestures before automatic tips show; `TipCenter.reset()` and overrides for tests.
6. A three-way interaction policy per step: `Block` (default, modal), `AdvanceOnTarget` (tap the target to go on), `PassThrough`.

## 9. Built: balloons and spotlights in core (2026-11-23)

- **`BalloonBase`** (`crow/ui/Balloon.kt`) on the anchored overlay: placed beside its anchor (flipping, shifting inside the safe area, following scrolls in the same frame); its **arrow keeps pointing at the anchor's centre** when the balloon is shifted to fit (the resolved placement now carries the anchor's centre), kept off the body's rounded corners; not modal (a tap outside dismisses it and still reaches what's there), back and Escape dismiss it, a `duration` dismisses it after the user's accessibility timeout when that's longer; it fades in and slides out of the anchor (no scale: glass under a scaled node draws as frost). `BalloonState` is the caller's; `BalloonGeometry` (body inset, side, arrow centre and size) is what skins draw from: `Modifier.balloonBackground` (one outline, body and arrow, with an optional border) or **`Modifier.balloonGlass`**.
- **The glass arrow (decision 2):** the glass engine's field gained a rounded triangle (an analytic triangle SDF inflated by the tip radius, joined to the body with a 6 px fillet), so the arrow refracts, catches the rim light and casts the shadow with the body, and slides along the edge with it.
- **`SpotlightScrim`** (`crow/ui/Spotlight.kt`): a dim with a cutout around a `SpotlightTarget` (circle, capsule or rounded rect, with padding, decision 2), clipped to what's visible of the target, following it before each frame, and **morphing on springs** to the next step's target.
- **Lens `Balloon`:** glass (dark or light panel glass with an adaptive label) or a solid card.
- Tests (`BalloonTest`, 3): the arrow over an anchor near the screen's edge with the balloon kept on screen; a tap outside dismissing and still reaching the content; the timeout; the spotlight mounting and following a target. Seen on the owner's phone (the e1 demo's "Open balloons and spotlights"): the glass balloon with its arrow joined and pointing at its button, the edge balloon shifted left with its arrow slid under "•••", the tour's capsule cutout around Filter moving to Share.

Next: `crow-guide` (`TipCenter` with reactive rules and storage, `Tour` with `prepare`, cross-route steps, the three interaction policies, bring-into-view and persistence), and the strict overlay tiers (decision 3).
