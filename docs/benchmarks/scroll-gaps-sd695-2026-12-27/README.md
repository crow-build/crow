# Refreshes without a new frame while scrolling (SD695, 2026-12-27)

Frame time says how long a frame waited for the display ([why](../lnode-split-sd695-2026-12-26/README.md#why-frame-times-vary-so-much-between-runs)), not whether anyone could see a hitch. This counts what can be seen: refreshes on which the display got no new frame from the app.

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in, 33–35 °C. **Method:** Pokédex, 12 flings per run, swipes timed on the phone, 8 rounds, the three apps in random order within each. Release, R8, `-m speed`. A gap is 12.5–60 ms between two frames taken by SurfaceFlinger (`BufferTX` counter in Perfetto), sorted by the touch events around it. [Gaps](gaps.csv), [runs](runs.csv).

Gaps over 8 runs (96 flings) each, about 2,100 frames per run:

| | Compose | Crow, fling moved while drawing | Crow, fling moved before layout |
|---|---|---|---|
| **During a fling** | 9 | 7 | 5 |
| When the finger lifts | 19 | 1 | 0 |
| When the finger lands | 6 | 6 | 41 |
| After the last fling, slowing down | 11 | 4 | 74 |

- **During a fling all three are about equal:** roughly one gap per run.
- **When the finger lifts,** Compose leaves a gap in about one fling of five. Crow almost never does.
- **The last two rows are not hitches in the new version.** It draws only when the list moved. When a finger stops a fling, or a slowing fling moves less than a pixel per refresh, there is nothing new to draw. The old version drew the same picture again, which hid those moments, so **total gaps can't be compared between apps.** A first count without this split (Crow 0–4 per run, Compose 5–11) was misleading for that reason.
- Not checked: whether a frame that did arrive showed the list in a new place. A repeated picture counts as a new frame here.

The new version also shows each step of a fling one refresh earlier, because it moves the list before layout instead of after it. That follows from the order of the platform's frame and is covered by a test, not measured here.

## Tried and dropped: leaving out a frame

When three frames are queued the app blocks on the display. Leaving out one frame of the fling only cleared the app's backlog, and the queue was full again within a few frames. Leaving out two might empty it, but the queue also hides a late frame, so that would trade smoothness for a better-looking frame time.
