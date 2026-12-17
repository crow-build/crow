# Screen transitions, retraced (SD695, 2026-12-13)

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13, **120 Hz**: 8.3 ms per frame), battery 38.6 °C.
**Build:** E1 `gap` release from `agent/offscreen-anim`, installed as `photon.bench.e1`, AOT `speed`.

The baseline ([baseline-sd695-2026-12-13](../baseline-sd695-2026-12-13/README.md)) showed 115–181 slow
UI-thread frames in animated runs against 11–14 on 2026-11-21 ([TRANSITIONS.md](../TRANSITIONS.md)).
Three things differ since then, none of them the slide:

1. **The phone ran at 60 Hz** on 11-21 (16.7 ms per frame) and runs at 120 Hz now.
2. **The demo home gained an AGSL card animated by the motion clock.** It redraws the screen at 120 Hz,
   which is why an instant run drew ~1,200 frames instead of 20. With it visible, every frame cost
   ~9.1 ms of GPU (6.2 ms without it).
3. **`transitions-ab.sh` tapped a stale point** (200, 446), now the "Filled" button. The script now finds
   "Open details" with `uiautomator` and takes `PKG` and `QUIET_HOME` (static fallback for the card).

## Per-frame cost of a slide (`gfxinfo framestats`, one push and one pop, quiet home)

| | Frames | UI thread median | RenderThread median | GPU median |
|---|---|---|---|---|
| Push | 77 | 2.3 ms | 3.6 ms | 7.7 ms |
| Pop | 79 | 2.2 ms | 2.8 ms | 9.5 ms |

The slide does no tree work: layout and recording stay at ~0.2 ms per frame. The first push frame is
the exception, 17.2 ms on the UI thread (11.0 ms layout), because the 100-line detail screen mounts in
it; the first pop frame is 10.6 ms. The rest is GPU: two full-screen layers at 1080×2400, peaking at
13–20 ms on some frames. That matches the ~11 ms p50 every toolkit shows on this phone
([pokedex-offline](../pokedex-offline-sd695-2026-12-13/README.md)).

## A/B (10 push/pop cycles, quiet home, 3 runs each)

Raw: [transitions-quiet-home.jsonl](transitions-quiet-home.jsonl).

| | Frames | Janky | Slow UI-thread frames | p50 / p90 / p99 |
|---|---|---|---|---|
| Animated | 1,565–1,569 | 85–266 | 31–84 | 11–12 / 16–17 / 23–25 |
| Instant | 20 | 18–20 | 18–20 | 20–23 / 24–27 / 26–32 |

Instant runs are back to one frame per push or pop, and nearly every one of them is janky: the mount.

## Fixed on the way: animations nobody can see no longer drive frames

A `uTime` shader scrolled out of view kept the window redrawing at 120 Hz. `ShaderTimer` now pauses
when its node is entirely outside the window and its clipping ancestors, and parks on the host's
before-draw hook to resume the frame it comes back (its layer is only moved by scrolling, never
re-recorded). On the phone, demo home, 3 s idle:

| | Frames drawn |
|---|---|
| Shader visible | 368 |
| Scrolled out of view, before the fix | continuous: the 120-frame `framestats` buffer filled within 2 s |
| Scrolled out of view, after | **0** |
| Scrolled back | 368 |

## Next

The remaining transition cost is the mount in the first frame. Build the arriving screen before the
slide's first frame (the router already holds a pushed screen until it mounts) so the animation starts
on a frame that only moves layers.

Done on 2026-12-17: [mount priming](../transitions-sd695-2026-12-17/README.md) halved the slow UI-thread frames in animated runs.
