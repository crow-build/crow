# Proposal: container transform and shared elements that never stretch

Status: design, 2026-11-28 (Claude). Delivers what [NAVIGATION-MOTION.md](NAVIGATION-MOTION.md) §B promised (`Modifier.sharedContainer(key, cornerRadius)`, one overlay pass) and was never built.

## 1. What's wrong today

- **`ContainerTransformNavTransition` stretches the screen.** It scales the arriving screen by `src.width / vw` horizontally and `src.height / vh` vertically: a wide card grows into a tall screen squashed, text and images distorted, for the whole animation.
- **Shared-element flights stretch too.** `Flight` (`Transitions.kt`) and `SeekableFlight` (`SpatialTransitions.kt`) draw both nodes with `canvas.scale(rect.w / w, rect.h / h)`: a square thumbnail flying into a 16:9 hero is distorted on the way.
- **There's no container to morph.** Nothing tells the transition what the card's shape is: the corner radius jumps, and the card itself vanishes the moment the screen starts growing.
- **Nothing uses it.** Only a test does; showcase has no container transform.

## 2. The rule

**Content is only ever scaled uniformly. Shape changes are clips.** That's how Android's `MaterialContainerTransform` and `GhostView`-based activity transitions work, and how a person reads motion: the thing keeps its proportions, its frame changes.

## 3. Design

### `Modifier.sharedContainer(key, cornerRadius)`

Marks a node as a container that can become a screen (a card, a list row, a FAB). Like `sharedElement`, it registers the node under `key` in the region's shared elements; it also records `cornerRadius` (dp, the card's visual radius; default: the node's own clip radii if it has them, else 0). Lives next to `sharedElement` in `crow-ui`'s `Modifier.kt` and uses the same registry, so `sharedKey` / automatic key matching keep working.

### `ContainerTransformNavTransition`, rebuilt on one overlay pass

While the transition runs, the real nodes don't draw (layer alpha 0: the source container in the covered screen, the arriving screen's root nodes), exactly as `Flight` already does. The host overlay draws, each frame, from progress `p` (0 = the card, 1 = the full screen):

1. **Scrim** over the whole window, alpha `p × scrimAlpha`.
2. **Container** = rect lerped from the source container's bounds in root px to the window, corner radii lerped from the container's radius to the display's corner radii (`DisplayCorners`, so the last frame matches the physical screen and the hand-off to the real nodes is invisible). `clipPath` with a reused `Path` (`addRoundRect` with per-corner radii); fill with `containerColor`.
3. **Source content**: the container node drawn with `platformDrawSelf`, uniformly scaled to the container's width (`s = container.w / source.w`), top-aligned, fully opaque.
4. **Arriving screen**: its root nodes drawn the same way, uniformly scaled to the container's width (`s = container.w / window.w`), top-aligned, alpha fading in over `p ∈ [0, fadeEnd]` (default `fadeEnd = 0.3f`). This is Material's default fade mode (`FADE_MODE_IN`): the arriving content fades in over the source.

Pop and predictive back run the same frame function with `p` going to 0; the source container is re-resolved by key from the revealed screen at that moment (it may have moved since the push: the list was re-laid out, the device rotated), not taken from a cached rect. Without a matching container (no key on either side), the container starts as a centered rect at `fallbackScale` with the display's corner radii: same uniform rule, no source content.

The underlying screen no longer shrinks ("recede"): Material's container transform doesn't, and the scrim already separates the layers.

Parameters: `spring`, `sharedKey`, `scrimColor`, `containerColor` (default opaque surface: the arriving screen's own background shows through after the fade anyway), `fadeEnd`, `fallbackScale`. No per-frame allocation: rects, radii arrays and the `Path` are reused; `drawAt` re-records nothing.

### Flights stop stretching

`Flight` and `SeekableFlight` draw each node with a **uniform crop scale**, `s = max(rect.w / w, rect.h / h)`, centered in the interpolated rect, and clip to that rect with lerped corner radii (each node's own clip radius when it has one). Source and target crossfade as today. A square thumbnail flying into a 16:9 hero now looks like a crop window opening, not a squash. Shared code (rect lerp, rounded clip with a reused `Path`, uniform-scale draw) goes in one internal helper used by all three.

## 4. Verification

- **Headless** (`crow-ui-test`): unit tests on the frame function: uniform scale at every `p` (assert `scaleX == scaleY` for every draw), container rect and radii at 0, 0.5 and 1, alpha windows, re-resolving the source after it moved, fallback without a key, seek monotonicity. PNG snapshots at `p = 0, 0.25, 0.5, 1` of a card-to-screen push with a distinctive aspect ratio, checked by eye and committed.
- **No stretch, as a test**: a rendered square with a circle inside it, pushed from a 2:1 card; at mid-transition the circle's bounding box in the PNG must stay round (width/height within 2%).
- **Hot path**: an allocation test over 60 frames of a running transition (like `MaterialPerfGuardTest`): zero allocation per frame after warm-up.
- **Device**: showcase gets a container-transform demo (an Explore card opening its studio), checked on the emulator, frame by frame from a screen recording for the hand-off at both ends.
