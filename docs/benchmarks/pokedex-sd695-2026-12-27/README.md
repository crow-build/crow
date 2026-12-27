# Pokédex after own fling and render warm-up (SD695, 2026-12-27)

Replaces [the 2026-12-26 session](../pokedex-sd695-2026-12-26/README.md). Two changes landed in Crow between them:

- **Crow computes its own fling (`Fling.kt`)**, instead of using `OverScroller` (which triggers Qualcomm's `ScrollOptimizer` on this phone and leaves an extra frame waiting for the display; see [glass-lab 2026-12-27](../glass-lab-sd695-2026-12-27/README.md#1-fling-without-overscroller)).
- **Render-thread warm-up (`RenderWarmup.kt`)**, which creates the GPU context and compiles common shaders off screen while the activity and window are still being set up (see [START.md](../START.md)).

## Result

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in, thermal status 0. **Build:** Crow `e2de5933` (installed under `photon.pokedex`); the same Views and Compose APKs as before. Release, R8, `cmd package compile -m speed -f`. Same offline mock server (`mock_server.py`), launch extras, and forced light theme (`cmd uimode night no`).
**Method:** five rounds in random app order, 4 cold starts (`am start -W`) and 1 scroll run (8 flings down, 4 up; `dumpsys gfxinfo`, Perfetto frame timeline, and `dumpsys meminfo` total PSS) per app and round, 33.5–33.7 °C. Nothing reinstalled between rounds. [Raw](pokedex.jsonl). Medians of 20 starts and 5 scroll runs:

| | Views | Compose | Crow |
|---|---|---|---|
| Cold start (TTID, 20 launches) | 448.5 ms | 464.5 ms | **348.5 ms** |
| Cold start, lowest and highest | 403–539 ms | 417–700 ms | **331–443 ms** |
| Frame time p50 / p90 / p99 | 12 / 17 / 19 ms | 8 / 12 / 15 ms | **5 / 6 / 8 ms** |
| p50, lowest and highest run | 11–12 ms | 7–10 ms | **5–5 ms** |
| GPU time p50 / p90 / p99 | 9 / 11 / 14 ms | 6 / 10 / 12 ms | **3 / 4 / 6 ms** |
| Janky frames, per-run median | 13.06% | 0.05% | **0.00%** |
| Janky frames, each run (~1,970 frames) | 188–317 | 1–2 | **0–1** |
| Memory after scrolling (PSS, decimal MB) | 150.5 | 180.4 | **115.1** |

- **Scrolling:** Crow is ahead across every frame-time percentile — p50 5 vs 8 ms, p90 6 vs 12 ms, p99 8 vs 15 ms — and stays under the 8.33 ms 120 Hz budget even at p99, with 0–1 janky frames per run (0.00% median) against Compose's 1–2 (0.05% median).
- **Cold start:** Crow starts 25% faster than Compose (348.5 vs 464.5 ms) and 22% faster than Views (448.5 ms). Individual launches still overlap at the top end (Crow 331–443 ms, Compose 417–700 ms). See [START.md](../START.md) for the controlled A/B against an empty Android `View` app.
- **Memory:** Crow uses 36% less memory after scrolling than Compose (115.1 vs 180.4 MB PSS, decimal MB). That is +4.8 MB over the 2026-12-26 session (110.3 MB), consistent with the ~2.4 MB of GPU memory retained from shader warm-up plus session variance.
- **Missed refreshes (`missed` in raw JSONL):** unsplit Perfetto frame-timeline gaps were 0–2 per run for Crow (median 1), 4–6 for Compose (median 6), and 0–1 for Views (median 1). Because these counts are not split by touch phase (finger lift vs during fling), treat them alongside [scroll-gaps 2026-12-27](../scroll-gaps-sd695-2026-12-27/README.md), where during-fling gaps were about one per run for both and Compose's extra gaps occurred mostly when the finger lifted.
- **Views** again had high `gfxinfo` jank (13.06%, 188–317 frames per run) despite 0–1 missed refreshes; its frames routinely exceed 16 ms in `gfxinfo` (p90 17 ms, p99 19 ms).
- **Visual differences unchanged:** Views and Crow tint each card from its artwork; Google's Compose app does not. Views does not draw behind the navigation bar.
