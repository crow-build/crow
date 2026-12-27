# Glass on the SD695, 2026-12-27

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in. Release, R8, `-m speed`. Builds in turn or in random order.

## Result: level with HooshOne and Kyant

Five interleaved rounds of 8 swipes with no trace running and nothing installed in between, 36.7–36.8 °C ([raw](fling.jsonl), session `final`). Medians of the per-run values, in ms.

| | Total p50 / p90 / p99 | RenderThread p50 | GPU p50 / p90 / p99 | Frames over 16 ms, per run |
|---|---|---|---|---|
| Crow | **11.1** / 12.2 / 14.3 | **5.1** | 4.9 / 5.8 / 7.6 | 2, 3, 6, 7, 117 |
| HooshOne | 11.3 / **12.1 / 14.0** | 5.2 | 5.2 / 5.8 / 6.7 | 2, 2, 3, 9, 13 |
| Kyant | 11.3 / 12.2 / 15.1 | 6.1 | **4.5 / 5.1 / 6.2** | 2, 3, 5, 35, 66 |

Before and after, four rounds in random order (session `before and after`; every Crow run reinstalls the app first, which slows Crow's runs here): total 13.4 / 22.4 / 26.6 → 11.5 / 16.6 / 22.4 ms, GPU p50 7.1 → 4.9 ms. Missed refreshes stayed level, 8.5 a run in both, 9 for HooshOne and 8 for Kyant. Raven's chat, flung, measured the same before and after.

Two changes did it.

### 1. Fling without `OverScroller`

With the glass switched off, Crow's GPU time still jumped between 2 and 6.8 ms from one swipe to the next. At every second touch the app drew an extra frame 3 ms after the last, without a vsync, and that frame stayed queued until the next touch or so. The reported GPU time then includes waiting for the display.

This phone's `framework.jar` shows the cause: `OverScroller.fling` calls Qualcomm's `BoostFramework.ScrollOptimizer`, and `Choreographer.scheduleFrameLocked` asks it whether to wait for vsync at all (`ro.vendor.perf.scroll_opt` is 1). Compose computes its own fling and never triggers it. Clearing the flag right after the fling (session `fling flag`) didn't stop the extra frames.

Crow now computes the platform's curve itself (`Fling.kt`). The extra frames are gone, and GPU time is flat across swipes. A test holds it to `OverScroller`'s path; on this phone the same swipe ended 59 px from where it did before, of about 6,000.

### 2. One small blur per surface

Sharing a blur between surfaces, and the layer wrapped around each blur, are both gone. Four rounds in random order without a load (session `deciding`), still on `OverScroller`:

| | Total p50 / p90 / p99 | GPU p50 / p90 |
|---|---|---|
| Shared, wrapped (`main`) | 12.5 / 14.3 / 16.2 | 7.2 / 9.3 |
| Not shared | 11.8 / 13.1 / 15.1 | 5.6 / 7.1 |
| Not shared, no wrapper | **11.5 / 12.9 / 14.7** | **5.4 / 7.1** |

The pictures match (4 of 255 levels at most). A single full-size layer per surface, as HooshOne draws it, was no better than this.

### GPU times need a held clock

Removing shadows made GPU time go *up*, and adding unrelated GPU work made Crow's frames *shorter* (total p50 13.4 → 11.4 ms): the GPU slows its clock when there's little to do. `--ei load 60` runs a small steady load beside the app, and logs its own pace to show the clock was the same. Compare GPU work with it on, and frame times with it off.

**So the numbers in the next section overstate Crow's GPU work.** They are what the phone reported, but include a lower clock and the queued frame.

## Earlier the same day: corrected scene, before both changes

The Crow scene's grouped toolbar was drawn with `GlassGroup`'s default 3 dp blur, because a group's own style is the look of its surfaces. The other libraries drew 12 dp. Older Crow numbers have that lighter toolbar. It is 12 dp here.

[Raw](lab.jsonl). `measure.sh`, five interleaved rounds of 12 swipes, 32.5–33.9 °C. Medians of the per-run values, in ms. The Crow build is `108fdab7` with the scene fix and the scatter fix below.

| | Total p50 / p90 / p99 | RenderThread p50 | GPU p50 / p90 / p99 | Frames over 16 ms, per run |
|---|---|---|---|---|
| Crow | 12.0 / 14.5 / 22.5 | **4.0** | 7.2 / 9.7 / 11.5 | 2, 2, 85, 122, 124 |
| HooshOne | 10.5 / **11.5 / 13.7** | 4.5 | 5.2 / 5.9 / 6.8 | 5, 6, 11, 110, 114 |
| Kyant | **10.2** / 11.7 / 19.8 | 5.1 | **4.4 / 5.5** / 6.9 | 2, 6, 33, 86, 107 |

## Tried and dropped: more surfaces in one blur pass

The strips that share a blur were raised from three surfaces to six, and Lens's chrome glass, which scatters light in its own two layers per surface, got strips too. Offscreen passes fell from 40 to 12 per frame in the chrome scene, and the pictures matched (2 of 255 levels at most).

[Raw](runs.jsonl): session `h` and `j` chrome scene, `e`, `i` and `k` the lab scene, `u` a Raven chat. `missed` counts gaps of 12.5–21 ms between presented frames (Perfetto frame timeline), over 9 flings (`u`: 8 slow swipes). `main` shares up to three, `shared` is the change, `none` shares nothing.

| | Missed per run | Frame p90 (ms) | GPU p50 (ms) |
|---|---|---|---|
| Chrome, `main` | 9–16 | 13–14 | 5–6 |
| Chrome, `shared` | 8–25 | 14–17 | 8 |
| Lab, `main` | 11–19 | 13–17 | 7–8 |
| Lab, `shared` | 6–25 | 13–17 | 7–8 |
| Lab, `none` | 7–19 | 14–16 | 6–7 |
| Raven, `main` | 10–15 | 13–14 | 5 |
| Raven, `shared` | 10–18 | 15–16 | 6 |
| Raven, `none` | 6–10 | 14 | 5 |

- **No fewer missed refreshes, and more GPU time.** Dropped.
- **Sharing nothing did as well as `main` or slightly better.** Sharing is gone now, see above.
- GPU times here depend on the GPU clock, which this phone doesn't let us read. Sessions `j` and `k` asked for Android's fixed performance mode; whether it held the clock is unknown.

## A trace of GPU operations misleads

A first round recorded atrace's `gfx` category, which logs every Skia operation on the RenderThread. With it, `main` missed 370–483 refreshes in the chrome scene and the change 16–124, a large win that vanished without the category (9–15 against 8–25). It also made HooshOne miss 66–155 and Kyant 216–327 in the lab scene where they miss 9–23 and 6–16. The logging costs time per operation, so it punishes whoever draws more of them. **Use it to see where time goes, never to compare builds.** Earlier RenderThread comparisons from such traces, including the 2026-12-12 strips in [GLASS.md](../GLASS.md), carry the same bias.

## Fixed on the way

Two matching surfaces with both a blur and a scatter shared a strip, and their scatter was then drawn from a backdrop recorded with the strip's gutters, in the wrong place. Without strips it can't happen.
