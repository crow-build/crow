# Cheaper frames for tabs and sheets, SD695, 2027-01-01

Repainting only what moved ([the page before this](../repaint-sd695-2027-01-01/README.md)) gave tab switches and sheets nothing. Both were held back by their glass.

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in, airplane mode, about 34 °C. Release, R8, `-m speed`. **Builds:** glass-lab on `main` at `e1a858b8` against this branch, in the order old, new, new, old. The new build was made just before its last commit, which only moved code. **Method:** [repaint.sh](../../../benchmarks/glass-lab/repaint.sh), as before: Android's own histograms (`dumpsys gfxinfo`, warm-up runs included) and the refreshes each animation skipped. [Histograms](frames.jsonl), [skipped refreshes](skips.csv).

## What was wrong

- **Tab switch.** Only the pill and two icons move, but all the glass in the window was drawn again on every frame. There is glass at the top and at the bottom, and Android repaints one rectangle, so nearly everything in between came along. Now glass is drawn again only if something beneath it changed.
- **Sheet.** A sheet moving over a still page blurred the page again on every frame, because it showed another part of it, a little darker under the scrim. Now the page is blurred once for the whole way and slides beneath the glass, and the scrim's color goes on afterwards.
- **Sheet growing under the finger.** Its shadow changed size on every frame, and each size got a new layer, as large as the sheet. Now a shadow that keeps changing is drawn directly, and only where there is any.

## Result

Each cell has both runs. "Late" frames took more than 16 ms from start to finish, two refreshes.

| | Frame, mean before | After | Late before | After | Skipped refreshes per action before | After |
|---|---|---|---|---|---|---|
| Tab switch | 14.5, 13.7 ms | **10.6, 10.4 ms** | 19, 12% | **5, 4%** | 2.6, 1.7 | **0.4, 0.3** |
| Sheet, opened and closed | 16.4, 16.5 ms | **14.2, 14.8 ms** | 36, 40% | **16, 22%** | 2.6, 1.9 | 2.1, 2.0 |
| Sheet, dragged | 14.1, 14.5 ms | **11.4, 11.8 ms** | 29, 30% | **12, 12%** | 7.1, 6.8 | **4.0, 3.9** |
| Menu | 18.8, 18.5 ms | 18.4, 17.2 ms | 42, 41% | 39, 35% | 2.6, 2.9 | 3.5, 2.6 |

GPU time per tab switch frame fell from 7.4 and 7.3 to 5.3 and 5.0 ms. A traced run of each build: a tab switch repaints 8% of the window on average, before 91%.

For sheets the gain is in the whole frame, not in this GPU number: most of the saved work went into layers, which Android starts before it counts. The GPU also runs slower when it has less to do, which hides part of a saving.

## What it does not do

- **Menus did not change**, within what two runs can tell.
- **Opening a sheet still skips about two refreshes**, mostly at the start.
- **A dragged sheet still moves most of the window**: 93% of it is repainted on average. What is left is the glass itself: its edge is bent and lit again wherever it goes.
- A page that changes beneath a moving sheet (a video, a running list) is still blurred on every frame, as it has to be.

## Is the picture right?

[stale.sh](../../../benchmarks/glass-lab/stale.sh) holds 16 animations at five moments each, on an emulator with the Vulkan renderer.

- Against a forced repaint of the whole window: all 80 moments are identical.
- Against `main`: 15 of the 16 are identical at all five moments. The other is the sheet dragged to full height: its edges are a few pixels off at first, because the moment the finger lets go varies. Two runs of `main` differ there by as much.

A test in `crow-ui` also moves glass, pages and scrims about at random, 80 times 40 steps, and compares every picture with one drawn from nothing.

## Not covered

One phone, light theme on the phone, and touches from `input` rather than a finger.
