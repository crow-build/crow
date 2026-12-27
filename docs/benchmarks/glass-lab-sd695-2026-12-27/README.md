# Glass on the SD695, 2026-12-27: where the gap really is

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in. Release, R8, `-m speed`. Builds in turn or in random order.

## Glass lab, corrected scene

The Crow scene's grouped toolbar was drawn with `GlassGroup`'s default 3 dp blur, because a group's own style is the look of its surfaces. The other libraries drew 12 dp. Older Crow numbers have that lighter toolbar. It is 12 dp here.

[Raw](lab.jsonl). `measure.sh`, five interleaved rounds of 12 swipes, 32.5–33.9 °C. Medians of the per-run values, in ms. The Crow build is `108fdab7` with the scene fix and the scatter fix below.

| | Total p50 / p90 / p99 | RenderThread p50 | GPU p50 / p90 / p99 | Frames over 16 ms, per run |
|---|---|---|---|---|
| Crow | 12.0 / 14.5 / 22.5 | **4.0** | 7.2 / 9.7 / 11.5 | 2, 2, 85, 122, 124 |
| HooshOne | 10.5 / **11.5 / 13.7** | 4.5 | 5.2 / 5.9 / 6.8 | 5, 6, 11, 110, 114 |
| Kyant | **10.2** / 11.7 / 19.8 | 5.1 | **4.4 / 5.5** / 6.9 | 2, 6, 33, 86, 107 |

Crow has the cheapest RenderThread and the most GPU time: its GPU p90 is over the 8.33 ms budget, the others' is not. **The next thing to cut is GPU time, not layers.**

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
- **Sharing nothing did as well as `main` or slightly better.** The strips came in on 2026-12-12 for a throttled phone, so compare on a hot one before removing them.
- GPU times here depend on the GPU clock, which this phone doesn't let us read. Sessions `j` and `k` asked for Android's fixed performance mode; whether it held the clock is unknown.

## A trace of GPU operations misleads

A first round recorded atrace's `gfx` category, which logs every Skia operation on the RenderThread. With it, `main` missed 370–483 refreshes in the chrome scene and the change 16–124, a large win that vanished without the category (9–15 against 8–25). It also made HooshOne miss 66–155 and Kyant 216–327 in the lab scene where they miss 9–23 and 6–16. The logging costs time per operation, so it punishes whoever draws more of them. **Use it to see where time goes, never to compare builds.** Earlier RenderThread comparisons from such traces, including the 2026-12-12 strips in [GLASS.md](../GLASS.md), carry the same bias.

## Fixed on the way

Two matching surfaces with both a blur and a scatter shared a strip, and their scatter was then drawn from a backdrop recorded with the strip's gutters, in the wrong place. Such glass now keeps its own layers.
