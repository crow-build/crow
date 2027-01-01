# Repainting only what moved, SD695, 2027-01-01

Crow used to repaint the whole window on every frame. Now Android repaints the bounds of the layers that changed. This is what that is worth.

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in, about 35 °C. Release, R8, `-m speed`. **Builds:** glass-lab on `main` at `86c5d43e` against `600b5c1c`, in the order old, new, new, old. **Method:** [repaint.sh](../../../benchmarks/glass-lab/repaint.sh) plays each animation with [motion.sh](../../../benchmarks/glass-lab/motion.sh) and reads Android's own histograms (`dumpsys gfxinfo`), without tracing the GPU. They include the unrecorded warm-up runs. [Histograms](frames.jsonl), [skipped refreshes](skips.csv).

## GPU time per frame

Each cell has both runs. A 120 Hz frame is 8.3 ms.

| | Window repainted, mean (median) | Mean before | Mean after | Over 8 ms before | Over 8 ms after |
|---|---|---|---|---|---|
| Switch | 17% (7%) | 4.6, 4.8 ms | **3.9, 3.8 ms** | 1.0, 0.7% | 0.3, 0.0% |
| Slider | 27% (28%) | 6.6, 6.6 ms | **5.6, 5.9 ms** | 7.0, 6.0% | **0.4, 0.8%** |
| Segmented control | 27% (17%) | 4.8, 4.9 ms | **3.9, 4.0 ms** | 0.3, 0.3% | 0.2, 0.1% |
| Popover | 16% (10%) | 6.7, 6.2 ms | 5.8, 5.8 ms | 13.4, 12.5% | **8.7, 9.5%** |
| Menu | 64% (38%) | * | * | 24.2, 26.3% | 19.1, 22.5% |
| Tab switch | 91% (96%) | 6.8, 6.6 ms | 6.6, 6.6 ms | 11.1, 10.8% | 13.0, 12.8% |
| Sheet drag | 93% (100%) | * | * | 38.8, 38.2% | 37.6, 38.4% |

\* `gfxinfo` files a few frames under 4950 ms, which makes the mean useless.

The share comes from a separate traced run of the new build. Before, it was 100% by construction; a traced run of the old build read 99% for the switch.

## What it does not do

- **Skipped refreshes did not measurably change.** One recorded round per run is too few to see it: the same build differs by more between its two runs (menus 0.8 and 3.4 per action on the new build, 3.6 and 2.1 on the old).
- **Tabs and sheets gain nothing** here, and tab switches have slightly more frames over 8 ms. This page first said that nearly the whole window moves. That was wrong: in a tab switch only the pill and the icons do, but the glass of both bars was drawn again for it on every frame, and Android repaints everything between the two. [Fixed since](../glass-frames-sd695-2027-01-01/README.md).
- **Repainting almost everything costs more than repainting everything**: the GPU has to load the old picture first. With every layer clipped, tab switches went from 6.2 and 6.7 to 6.8 and 6.9 ms. So a layer over half the window is left as it was.
- List flings and the zoom transition, measured to look for harm, showed none. The zoom's two new runs are 5.6 and 7.0 ms against 6.6 and 6.8, too far apart to claim a gain.

## Is the picture right?

Partial repaints can leave old pixels behind or cut new ones off. [stale.sh](../../../benchmarks/glass-lab/stale.sh) holds 14 animations at five moments each, on an emulator with the Vulkan renderer. With GL, an emulator always repaints everything, and this check would pass whatever the code did. "Identical" allows a difference of 3 out of 255 and leaves out the status bar.

- Against a forced repaint of the whole window: all 70 moments are identical.
- Against `main`: 55 are identical. The other 15 are the controls page, where 43 to 46 pixels on the rounded ends of its bars are smoothed slightly differently.

## Not covered

One phone, light theme, and taps from `input` rather than a finger. Apps that draw straight on `DrawScope.canvas` or use a shader effect still repaint the whole window.
