# Pokédex again, with shadows (SD695, 2026-12-26)

Replaces the Pokédex part of [the session earlier that day](../phone-sd695-2026-12-26/README.md), which compared unequal screens:

- **Crow's cards had no shadow.** `Modifier.shadow` and every elevation built on it never cast one on a device: a new `Outline` has alpha 0, and the platform draws no shadow from a transparent outline. Fixed in `01247089`.
- **Crow didn't draw edge to edge**, while Compose does. Fixed in `383ab508`.
- **The theme was not controlled.** The phone turns dark at sunset and Crow's app had "Light" saved, so the two could differ. This session forces light with `cmd uimode night no`.

## Result

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in, thermal status 0. **Build:** Crow `383ab508`; the same Views and Compose APKs as before. Release, R8, `cmd package compile -m speed -f`. Same mock server, launch extras and script as the earlier session.
**Method:** three rounds in rotated order, 5 cold starts and 3 scroll runs per app and round, 33.2–34.1 °C while scrolling. [Raw](pokedex.jsonl). Medians of 15 starts and 9 scroll runs:

| | Views | Compose | Crow |
|---|---|---|---|
| Cold start (TTID) | 375 ms | 411 ms | **346 ms** |
| Frame time p50 / p90 / p99 | 12 / 17 / 20 ms | **7** / 11 / 13 ms | 9 / **10 / 12 ms** |
| p50, lowest and highest run | 11–17 ms | 5–11 ms | 9–12 ms |
| Janky frames, per-run median | 10.89% | **0.10%** | 0.15% |
| Janky frames, each run | 2–768 | 1–20 | 3–95 |
| Memory after scrolling (PSS, decimal MB) | 146.9 | 179.9 | **110.3** |

- Crow starts 16% faster than Compose and uses 39% less memory. Cold starts overlap: 319–407 ms for Crow, 375–453 ms for Compose.
- **Scrolling is too close to call between Compose and Crow.** Compose has the shorter median frame, Crow the shorter p90 and p99, and each has 2–3 janky frames of about 2,000 in a typical run. Crow had one bad run (95).
- **Views had a bad session:** 10.89% janky here, 0.74% a few hours earlier with the same APK. Don't quote either as the cost of Views.
- Compose drew about 1,420 frames per run in round 1 and about 2,020 in every other run. Cause unknown. Without that round its medians are p50 7.5, p99 13.5 ms.
- Still different: Views and Crow tint each card from its artwork, Google's Compose app doesn't. Views doesn't draw behind the navigation bar.

## Why the frame medians say little

> **Corrected 2026-12-27:** the GPU-clock explanation below is wrong, or at best a small part. Frame-by-frame traces show the app waiting in `dequeueBuffer` for the display to release a buffer, for up to hundreds of frames after one late frame. See [the `LNode` split record](../lnode-split-sd695-2026-12-26/README.md#why-frame-times-vary-so-much-between-runs).

In [Perfetto traces](gpu-frames.csv) of the earlier builds (three per app), GPU time per frame sits near 4 ms or near 8 ms for seconds at a time, in both apps, on the same kind of content. That is what a GPU clock switching by a factor of two looks like. Reading or fixing the clock needs root, so this is an inference, not a measurement. `cmd power set-fixed-performance-mode-enabled` did not remove the split.

If it is right, a run's median mostly tells which clock the phone chose. The same Compose APK gave mean GPU times from 5.1 to 8.4 ms in the four rounds below. On the UI thread, which this doesn't affect in the same way, Crow's frame took 1.2–1.5 ms (p50) and Compose's 1.8–2.1 ms in those traces.

## What the two fixes cost and gave

Four rounds in rotated order, 12 flings per run, 33.5–34.9 °C, theme not controlled. [Raw](builds-ab.jsonl). Medians of the per-run means:

| Build | Frame | GPU |
|---|---|---|
| `main` (no shadows) | 9.16 ms | 7.60 ms |
| + shadows | 10.13 ms | 8.45 ms |
| + edge to edge | 8.95 ms | 7.13 ms |
| + no second background fill | 8.81 ms | 7.02 ms |
| Compose | 8.00 ms | 5.90 ms |

Shadows were slower than `main` in all four rounds, and edge to edge faster than shadows alone in all four. The last step is within noise. Edge to edge helps because a fill that covers the whole window becomes a clear.
