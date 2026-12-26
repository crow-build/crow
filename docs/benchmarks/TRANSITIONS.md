# Screen transitions: what they cost

**Latest numbers: [2026-12-26](phone-sd695-2026-12-26/README.md)**, every phone benchmark repeated on one build. This page keeps the method and the history.

Question: do Crow's animated screen transitions (Crow UI's `SlideNavTransition`, which moves layers and draws frames without visiting the tree) add jank compared with switching screens instantly?

## Method

- Device: the maintainer's phone (model 2201116SG, Snapdragon 695 `SM6375`), Android 13, release build (`:benchmarks:e1:assembleGapRelease`), 2026-11-21, on top of commit `2ea3b4e` plus the predictive back and `AnimatedVisibility` work.
- The demo app (`--es framework demo`): 10 cycles of push "Open details" (a screen with a 100-line scroll column) and system back, after one warm-up cycle; `dumpsys gfxinfo` frame stats over the 10 cycles.
- A: transitions on (the default). B: `--ez instantTransitions true` (the same `NavHost` with no transition). Alternated A, B three times.
- Script: [transitions-ab.sh](../../benchmarks/e1/transitions-ab.sh). Raw data: [transitions-phone.jsonl](transitions-phone.jsonl).

## Results (three runs each)

| | Frames | Janky frames | Slow UI thread frames | Frame time p50 / p90 / p99 |
|---|---|---|---|---|
| A: animated | 800, 800, 800 | 16, 20, 21 | 11, 13, 14 | 15–17 / 20–21 / 25–28 ms |
| B: instant | 20, 20, 20 | 15, 13, 10 | 15, 12, 10 | 20–22 / 27–44 / 38–53 ms |

## What it shows

- **The animation frames are almost free of jank.** Animated runs draw about 780 more frames than instant ones, yet have only about 5 more janky frames per run and the same number of slow UI-thread frames.
- **The jank is the mount.** In B, every push or pop is a single frame, and most of those frames are janky: building the 100-line detail screen (or switching back) takes about 20 ms on this phone. A has the same frames, at the start of each animation.
- So the next win is in mounting, not motion: build the arriving screen before the first animation frame needs it (the router's hold already mounts a pushed screen before showing it; it could also delay the slide's first frame until the mount is done).

## What this does not show

- No comparison with Compose's navigation transitions yet (needs an equivalent Compose screen).
- `adb input` taps and key events, not real touches; predictive back gestures are not covered (this phone is Android 13: in-app back previews need 14).
- Three runs per variant on one device; the spread is in the table.
