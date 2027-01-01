# Glass Lab — Liquid Glass Benchmark Harness

**Latest numbers: [2026-12-27](glass-lab-sd695-2026-12-27/README.md)**, with the toolbar blur corrected and a warning about comparisons made from `gfx` traces. Sheets, menus and the other animations: [2027-01-01](motion-sd695-2027-01-01/README.md). This page keeps the method and the history.

**Status:** measured on a real phone (Snapdragon 695, Android 13, 60 Hz) on 2026-12-06; first built and smoke-tested on the `Pixel_10_Pro` emulator on 2026-11-23. · **Harness:** [benchmarks/glass-lab](../../benchmarks/glass-lab/)

## Purpose

Compare real-time Liquid Glass / backdrop blur implementations on Android API 33+ under an identical scrolling scene:

| Flavor | Stack | Glass implementation | Version / Source |
|---|---|---|---|
| `crow` | Crow (`crow-ui` + `crow-compiler`) | Built-in `Modifier.glass` + `GlassGroup` (zero-wiring backdrop capture) | This repo (`HEAD`) |
| `hooshone` | Jetpack Compose (`compose-bom` 2026.03.01) | HooshOne `one.hoosh.glass` (`LiquidGlass.kt`, `GlassBackdrop.kt`, `GlassShader.kt`; code unmodified, attribution header added) | Snapshot commit `acd7d0582b546a82109059392020f56e91260d1d` |
| `kyant` | Jetpack Compose (`compose-bom` 2026.03.01) | Kyant Backdrop (`io.github.kyant0:backdrop`) | `2.0.1` |
| `haze` | Jetpack Compose (`compose-bom` 2026.03.01) | Haze (`dev.chrisbanes.haze:haze`, `haze-blur`) | `2.1.0` |
| `cloudy` | Jetpack Compose (`compose-bom` 2026.03.01) | Cloudy (`com.github.skydoves:cloudy`) | `0.7.1` |

All five flavors build as `release` APKs with `minSdk = 33`, R8 full mode (`isMinifyEnabled = true`, `isShrinkResources = true`), and identical `SceneData` (400 rows, 16 procedural 128×128 high-contrast artwork bitmaps) and `FrameMetricsRecorder` (`Window.OnFrameMetricsAvailableListener` with `RESET_METRICS` / `DUMP_METRICS` broadcasts).

The `crow` flavor has zero Jetpack Compose runtime classes in its APK (only `crowCompileOnly` for `compose-runtime` to satisfy the Compose compiler plugin wired at the module level).

## Scene

A 400-row scrolling list of high-contrast artwork + title/subtitle + colored pill badges scrolling underneath **six** floating glass surfaces:

1. **Top navigation bar** — capsule (`Glass Lab · <Flavor>`, `400 rows`), `blur = 12dp`
2. **Floating live panel** — rounded rect (`Live Panel` / `6 glass surfaces`), `blur = 14dp`
3. **3-button grouped toolbar** — capsule (`Edit`, `Share`, `More`); uses `GlassGroup` in `crow` and shared backdrop in Compose flavors
4. **Two circular floating buttons** — `★` and `+` stacked on the bottom-right
5. **Floating bottom tab bar** — capsule (`Explore`, `Library`, `Search`, `Profile`)

## Visual Differences (from emulator smoke run)

Observations from the emulator smoke run (`glass-lab-emulator-smoke-2026-11-23`):

- **`crow`**: Real-time backdrop blur, edge lens refraction, specular rim highlight, and drop shadow on all six surfaces with zero backdrop-wiring boilerplate (`Modifier.glass` + `GlassGroup`).
- **`hooshone`**: Real-time backdrop blur, edge lens refraction, specular rim, and subtle drop shadow; requires explicit `rememberLayerBackdrop` + `Modifier.layerBackdrop(backdrop)` on the list container and passing `backdrop` into every glass surface.
- **`kyant`**: Visually near-identical to `hooshone` (lens refraction + blur + specular highlight via `drawBackdrop(backdrop, shape, effects = { blur(...); lens(...) })`); requires the same explicit backdrop wiring.
- **`haze`**: Backdrop blur + tint + border only — no AGSL lens refraction along capsule edges and no specular rim bending. Uses `HazeState` + `Modifier.hazeSource(state)` + `Modifier.hazeBlur(HazeInput.Sources(state), style)`.
- **`cloudy`**: **Architectural difference.** `Modifier.cloudy(radius = 12)` blurs the composable it is applied to rather than sampling a sibling backdrop behind it. As a result, the overlay labels (`Glass Lab · Cloudy`, `Live Panel`, `Edit / Share / More`, tab labels) are blurred themselves while the scrolling rows underneath remain sharp. Kept in the harness to document this trade-off directly rather than faking a backdrop pass.

## Real Phone: Snapdragon 695 (2026-12-06)

Device: Xiaomi `2201116SG` (Snapdragon 695, Android 13 / API 33), display at 60 Hz (a 16.7 ms frame budget), plugged in. `release` R8 builds of main `8f7a5fee`, `cmd package compile -m speed`, interleaved: 5 cold starts and 3 scripted scroll runs per flavor (`measure.sh <dir> 5 3`; the five APKs were installed first, by hand, because MIUI asks to confirm every USB install). Raw output: [glass-lab-phone-sd695-2026-12-06/](glass-lab-phone-sd695-2026-12-06/).

| Flavor | Release APK (KB) | Startup med (ms) | FrameMetrics p50 / p90 / p99 (ms) | UI / RenderThread p50 (ms) | gfxinfo p50 / p90 / p99 (ms) | gfxinfo jank |
|---|---:|---:|---:|---:|---:|---:|
| `crow` | **117.2** | **402** | 23.52 / 25.91 / 33.02 | 1.95 / 8.31 | 22 / 25 / 34 | 9.0% (2576 f) |
| `hooshone` | 888.0 | 521 | 18.02 / 21.70 / 24.94 | 0.90 / 5.58 | 17 / 21 / 24 | 1.8% (2432 f) |
| `kyant` | 888.0 | 474 | 17.08 / 21.59 / 25.73 | 0.88 / 6.26 | 16 / 20 / 25 | 1.8% (2485 f) |
| `haze` | 930.4 | 527 | 19.21 / 23.43 / 27.91 | 0.93 / 6.82 | 18 / 22 / 26 | 1.0% (2486 f) |
| `cloudy` | 2,337.1 | 428 | 17.69 / 21.94 / 27.46 | 0.96 / 4.80 | 17 / 21 / 26 | 1.2% (2480 f) |

**What it says:** Crow's APK is 7–20× smaller and it starts fastest, but **its glass frames are the slowest**: 5–6 ms more per frame at the median than HooshOne and Kyant, which draw the same refractive glass, with RenderThread work 2–3.5 ms higher and UI-thread work about 1 ms higher. Crow's jank is 9.0%, but one of its three runs alone had 202 janky frames; the other two had 18 and 13, close to the rest. Where Crow's extra RenderThread time goes needs a Perfetto trace (`--perfetto`) before any change; this result is the baseline for that work.

## Real Phone at 120 Hz: the glass GPU gap (2026-12-09)

Same phone, now at 120 Hz (an 8.3 ms budget; MIUI drops to 60 Hz when idle, so scrolls start from a touch). `release` builds of `glass-lab` on main `8e4aecd2` (before) and the same plus the fix below (after), `crow`, `hooshone` and `kyant` interleaved, 12 scripted swipes per run, `FrameMetrics` including `GPU_DURATION`, battery at 36 °C with no CPU cooling device engaged for the after runs. Medians across runs (3 before, 4 after). Raw output: [glass-lab-phone-sd695-2026-12-09/](glass-lab-phone-sd695-2026-12-09/) (`before.jsonl` was rebuilt from the run log of the same JSON dumps; `after.jsonl` is the dumps as printed).

| Flavor | Total p50 / p90 / p99 (ms) | UI p50 (ms) | RenderThread p50 (ms) | GPU p50 / p90 (ms) | Frames > 16 ms per run |
|---|---:|---:|---:|---:|---:|
| `crow` before | 13.35 / 23.03 / 25.03 | 1.63 | 5.11 | 6.93 / 8.18 | 27, 253, 449 |
| `crow` after | 12.50 / 17.46 / 22.75 | 1.84 | 5.44 | **4.97** / 6.56 | 121, 132, 215, 248 |
| `hooshone` after | 11.90 / 13.71 / 19.80 | 1.20 | 5.26 | 5.26 / 5.87 | 10, 34, 59, 101 |
| `kyant` after | 11.95 / 13.57 / 16.42 | 1.16 | 6.05 | 4.60 / 5.26 | 7, 12, 17, 59 |

**Where the GPU time went** (Perfetto plus one-change-at-a-time A/B on the phone): Crow's drop shadow was a runtime shader drawn every frame (~1.25 ms of GPU); it now draws from a cached layer (`setUseCompositingLayer`), re-run only when the glass changes. The lens's RenderEffect layer was the size of the blur's padding, so every frame filled a texture about 1.6× (bar) to 2.2× (round button) the glass; it is now the shape plus the room the lens's swell and reach need. The lens shader itself (~0.8 ms) is unchanged. Together: GPU p50 from 6.9 to 5.0 ms, level with HooshOne and 0.4 ms above Kyant, which draws no shadow.

**What was still open:** Crow's frame tail. It has 2–10× more frames over 16 ms than the other two in every run, including the cool ones, so heat alone does not explain it. Crow's UI thread records 1.7 ms a frame against HooshOne's 0.5 ms (Perfetto, `Record View#draw()`), because each glass re-records its backdrop every frame; that is the next change to try (done below: it fixed the UI thread, not the tail). The counts swing widely run to run for all three (HooshOne had 587 janky frames in one traced run), so judge a fix on several interleaved runs.

## Real Phone at 120 Hz: backdrops on the UI thread (2026-12-09)

Same phone and harness. A Perfetto trace of Crow scrolling (with `Trace` sections added for the run, not committed) showed the glass frame hook taking 1.16 ms of a 1.54 ms UI recording, and most of that replaying glass beneath glass: each of the six surfaces replayed every glass-containing sibling below it, labels included, as drawing ops. Two changes (`agent/glass-backdrop`): a subtree with glass inside is replayed once per content change into its own `RenderNode` that every backdrop above draws by reference, and glass-free nodes met during a replay get their own layer. In the trace, the hook went from 1.16 to 0.60 ms and the recording from 1.54 to 1.06 ms per frame, in the same phone state.

Then 4 interleaved rounds of `crow` before and after, `hooshone` and `kyant` (`release`, `compile -m speed`, 12 swipes each; the two Crow builds share a package, so each is reinstalled before its run). Medians across rounds; raw output: [glass-lab-phone-sd695-2026-12-09-replay/](glass-lab-phone-sd695-2026-12-09-replay/) (`ab.jsonl`, with the CPU cooling level and battery temperature at the start of each run).

| Flavor | Total p50 / p90 / p99 (ms) | UI p50 / p90 (ms) | RenderThread p50 (ms) | GPU p50 (ms) | Frames > 16 ms per run |
|---|---:|---:|---:|---:|---:|
| `crow` before | 13.74 / 20.82 / 24.04 | 1.92 / 2.58 | 6.20 | 5.14 | 7, 367, 425, 404 |
| `crow` after | 12.46 / 21.26 / 25.38 | **0.80** / 1.38 | 6.37 | 4.98 | 108, 303, 638, 329 |
| `hooshone` | 11.55 / 12.43 / 13.94 | 0.73 / 1.29 | 5.74 | 5.05 | 6, 7, 10, 5 |
| `kyant` | 12.04 / 13.39 / 22.20 | 0.74 / 1.35 | 6.73 | 4.58 | 31, 125, 17, 377 |

**What it says:** Crow's UI thread is now level with HooshOne and Kyant (0.80 ms against 0.73 and 0.74). **The frame tail did not move**, so the UI thread was not its cause. The phone heated during the runs (CPU cooling level 1 at the start, 4 by round 3), and the slow frames come with it.

**Where slow frames go:** the recorder now keeps every stage of each frame over 16 ms (`slow` in its JSON). In two more rounds of `crow` after and `hooshone` ([slow-frames.jsonl](glass-lab-phone-sd695-2026-12-09-replay/slow-frames.jsonl)), both libraries' slow frames look the same: RenderThread command issue 5.3–7.4 ms plus GPU 4.2–5.8 ms, with the UI thread under 1.5 ms. Each library had one run with 5–7 slow frames and one with 128–204 in that pair, so the tail is the RenderThread falling behind on a throttled CPU, for everyone. Crow's RenderThread median sits ~0.6 ms above HooshOne's in every round (6.37 against 5.74), so more of its frames cross the line; that RenderThread gap is the next change to look for, with a RenderThread Perfetto trace before any fix.

**Tried and dropped (2026-12-09): the lens upscaling the blur itself.** A RenderThread trace showed each glass's small blur sitting in a second small layer (`crow-glass-blur-layer`, ~80 µs of RenderThread time per glass per frame) only so the blur runs at low resolution before the upscale. Letting the lens shader sample the small blurred image at (coordinate + shift) × scale removes that layer and looks the same (phone screenshots differ by at most 2 levels per channel). On the phone it was worse: 4 interleaved rounds against main and `hooshone` ([lens-upscale.jsonl](glass-lab-phone-sd695-2026-12-09-replay/lens-upscale.jsonl)) gave GPU p50 5.58 ms against 4.99 and 123–452 frames over 16 ms per run against main's 6–379, so the extra layer stays. In the same runs main had 6 and 13 slow frames while the CPU was cool, and 209 and 379 once it throttled; `hooshone` stayed at 3–18 throughout. Both apps' RenderThreads run ~95% on the two big cores, so placement isn't the difference; the next trace has to catch throttled slow frames with CPU frequency and the RenderThread's own slices.

**Tried and dropped (2026-12-09): the blur without its wrapper layer.** A trace with frame timelines ([trace2.sh](glass-lab-phone-sd695-2026-12-09-replay/trace2.sh)) showed what the slow frames come from: Crow's RenderThread averaged 8.7 ms per frame against HooshOne's 8.3, so at 120 Hz (8.33 ms) Crow's pipeline backs up and the UI thread waits in `syncAndDrawFrame` (5.7 ms against 3.3); 738 of Crow's 1,186 frames then start late, without a vsync id, while HooshOne's never do. Crow renders 18 offscreen layers a frame for 6 glasses (blur, its wrapper, the lens), HooshOne 6; `flush layers` takes 3.6 ms against 1.2. A node with a RenderEffect already blurs at its own small size (HWUI filters the layer's image before drawing it), so the wrapper looked redundant, and without it the screenshots matched (max 2 levels per channel), the RenderThread average fell to 7.7 ms and late frames to 185. But in 4 interleaved rounds on the throttled phone ([no-blur-wrapper.jsonl](glass-lab-phone-sd695-2026-12-09-replay/no-blur-wrapper.jsonl)) GPU p50 rose from 4.91 to 5.66 ms and slow frames were 123–420 against main's 10–267 (HooshOne 6–13). Without the wrapper the blur runs while the main pass is drawn rather than before it, as with the lens-upscale attempt above, and on this tiled GPU that costs more than the layer saves. The wrapper stays; what separates Crow from HooshOne under throttling is the RenderThread p90 (7.8 ms against 6.3).

## Raven at 120 Hz: glass on pages nobody sees (2026-12-10)

The founder found scrolling a Raven chat laggy on their phone, most of all when scrolling slowly. Same phone (Snapdragon 695, 120 Hz), Raven `release` (R8, `compile -m speed`), the founder's real primary chat, 8 slow swipes up and 8 down (1.2 s each).

**Cause.** Raven's home is a three-page `HorizontalPager` (ravens, chat, media) that keeps the neighbouring pages placed beside the current one. Their glass (status bar strip, pills, buttons) counted as visible because it was attached and laid out, so every frame of chat scrolling recorded, blurred and rendered the neighbours' layers too. A Perfetto trace of main showed 88 GPU ops tasks a frame and `renderLayersImpl` at 7.2 ms, close to the whole 8.33 ms frame.

**Change.** A glass surface takes part in a frame only when its node reaches into the host. It wakes on the frame it comes inside, before that frame draws (`GlassOutsideHostTest`). Scaled glass keeps the old rule, because the position walk ignores scale.

**Traces** (24 s, same scroll script, one each; raw summaries in [traces.jsonl](raven-scroll-phone-sd695-2026-12-10/traces.jsonl), made with [trace.sh](raven-scroll-phone-sd695-2026-12-10/trace.sh) and [summarize-trace.py](raven-scroll-phone-sd695-2026-12-10/summarize-trace.py)):

| Build | Frames drawn | RenderThread `DrawFrames` p50 / p90 (ms) | Layer render per frame (ms) | Ops tasks per frame | UI `doFrame` p50 / p90 (ms) |
|---|---:|---:|---:|---:|---:|
| main | 1,563 | 10.97 / 11.93 | 7.16 | 88 | 9.00 / 11.29 |
| glass outside the host sleeps | 1,996 | **8.32** / 9.31 | **4.71** | 51 | **3.99** / 8.16 |

The UI thread had little of its own to do. Most of its 9 ms was `syncAndDrawFrame` waiting for the RenderThread (7.9 ms a frame before, 3.5 after).

**Interleaved A/B** (5 rounds, `dumpsys gfxinfo`, raw output in [ab.jsonl](raven-scroll-phone-sd695-2026-12-10/ab.jsonl) from [ab.sh](raven-scroll-phone-sd695-2026-12-10/ab.sh)). The phone was charging and throttled the whole time (CPU cooling level 1–3):

| Build | Frames per run | Janky frames | p50 / p90 / p99 (ms) |
|---|---:|---:|---:|
| main | 1,203–1,745 | 78–96% | 17–24 / 22–57 / 32–121 |
| glass outside the host sleeps | 2,030–2,188 | **6.7–18.9%** | 13–14 / 15–19 / 25–53 |

GPU p50 was 5 ms in every run of both builds, so the gain is on the RenderThread. Earlier the same day, before the phone heated up, an unrecorded run of the same A/B gave p50 13–14 against 12 ms and janky frames of 5.7–12.7% against 3.5–5.5%. Main's lead in janky frames grows as the CPU throttles.

**What's left:** the chat's own eight glass surfaces still cost 4.7 ms of layer rendering a frame, with `DrawFrames` p50 at 8.32 ms against an 8.33 ms budget. Two experiments gave no gain:
- **Grouping the top chrome into one `GlassGroup`:** p50 got worse.
- **Capping the blur sigma at Skia's 4 px by shrinking further** (so Skia skips its own downsample passes): 38 ops tasks against 40, `DrawFrames` p50 8.83 against 8.32 ms.

The two other layer experiments above (no blur wrapper, lens upscaling) were already measured and dropped for the glass lab.

## Raven at 120 Hz on an isolated fake chat (2026-12-12)

[Raw trace summaries](raven-sd695-2026-12-12/scroll.jsonl) from a Xiaomi 2201116SG,
Android 13, 120 Hz. Raven release R8 with the local debug signature and speed compilation,
package `build.crow.raven.crowperf`. The isolated debug build seeded `trigger:long` once.
Each session used two runs per build in A–candidate–candidate–A order, reinstalling over
the same data. Each 30 s Perfetto trace covers eight 600 px swipes each way at 1.2 s per
swipe, with lock and foreground checks before each gesture. A is `f3618e0d`. The table gives
medians of the two run summaries in ms except the ops count. The JSONL's layer and op pairs
are count and cumulative ms per frame for named RenderThread slices. Slice times can nest.

| Session, cooling | Candidate | DrawFrames p50 | p90 | Layer rendering | prepareTree | Ops tasks/frame |
|---|---|---:|---:|---:|---:|---:|
| 1, 3–4 | B, pairs with stretched edges | 10.43 → 11.58 | 11.52 → 12.98 | 5.99 → 6.43 | 0.49 → 0.99 | 51.40 → 43.50 |
| 2, 4–5 | D, six controls | 11.69 → 11.53 | 14.10 → 14.29 | 6.97 → 4.84 | 0.59 → 1.89 | 51.35 → 31.80 |
| 3, 4–6 | E, up to three controls | 12.95 → 11.71 | 14.96 → 13.47 | 7.33 → 5.44 | 0.61 → 1.17 | 51.30 → 35.65 |
| 4, 4 | E, up to three controls | 11.62 → 10.80 | 14.52 → 13.59 | 6.91 → 5.15 | 0.56 → 1.10 | 51.30 → 35.70 |

The baseline drew almost eight blur targets, eight wrappers and eight lenses each frame.
The only other named layers, cached shadows and overscroll, averaged at most 0.01 draws
per frame each. B replayed each facing edge to fill the blur padding. Text ops went from
about 21 to 26 per frame. D captured extra pixels in one replay instead. It cut layer cost,
but HWUI traversed the six backdrops through each referencing lens. Both experiments were
dropped after one session each.

E packs small controls with matching blur and density into half-resolution strips of up to
three, with a gutter on both sides of each slot. The lenses, shadows and backdrop order stay
independent. Six controls now use two blur passes, with the composer and status bar separate.
Each session still exceeds 8.33 ms. Compare within sessions only. The phone heated from
37.0 °C to about 39 °C, and the gap between the two E runs in session 3 exceeded the median
difference between builds.

To reproduce, use the [isolated install](APP-SCROLL.md#reproduce) with
`gradle -I benchmarks/app-scroll/isolated.gradle :apps:raven:assembleDebug :apps:raven:assembleRelease`.
Sign both builds with the same test key. Check the APK application IDs before installing.
Use copies of the [trace runner](raven-scroll-phone-sd695-2026-12-10/trace.sh) and
[summarizer](raven-scroll-phone-sd695-2026-12-10/summarize-trace.py) with the isolated package
above and the longer trace duration. E used the strip implementation in `5d704105` before
a helper extraction and test cleanup. Both builds used the vector fallback for missing symbol fonts.

## Glass-lab tail: quarter-res strips, single-shape shader & disjoint replay skip (2026-12-13)

**Changes:**
1. **`BlurStrip` generalized to quarter-resolution (`blur >= 10.dp`) and non-consecutive matching surfaces:** surfaces with identical `(blur, density)` pack into strips of up to three even when another blur radius sits between them (e.g. `glass-lab`'s 14 dp panel between its five 12 dp bars/buttons), cutting `glass-lab` from 6 blur passes (18 offscreen layers) to 3 blur passes (12 offscreen layers). Quarter-res strips add 2 extra sigmas per side (on top of each slot's 1-sigma blur margin = 3-sigma separation without inflating full-res backdrop width).
2. **`GlassShaders.LiquidSingle`:** specialized single-shape AGSL shader (no 8-shape uniform array loop, triangle SDF, dispersion texture fetches, or touch exponential) used when a surface has one non-arrow, non-dispersive, untouched shape; mathematically identical to `GlassShaders.Liquid` (`max_diff = 4` levels, `0` pixels > 10 across 1080 × 2400 on device).
3. **Disjoint backdrop replay skip & layer-only skip:** `drawBeneathChild` skips replaying disjoint glass-containing siblings whose subtree does not intersect the surface's backdrop rectangle, and `GlassSurface.render` skips re-recording the backdrop when only referenced hardware layers updated (`structureGeneration` unchanged and the surface did not move).

**Same phone, 120 Hz, 3-round Latin-square interleaved A/B (`crow-main` `4d52924d`, `crow-glass-tail`, `hooshone`; release R8 compiled with `speed`; throttled at 38.2–39.5 °C, cooling state 21–24).** Raw data: [`glass-tail-ab`](glass-lab-phone-sd695-2026-12-13-glass-tail-ab.jsonl).

| Variant | Janky (>16 ms) | Total p50 / p90 / p99 (ms) | RenderThread p50 / p90 (ms) | GPU p50 / p90 / p99 (ms) |
|---|---:|---:|---:|---:|
| `crow-main` | 1,213 | 20.29 / 22.28 / 30.34 | 8.14 / 8.90 | 5.84 / 6.30 / 7.92 |
| `crow-glass-tail` | **504** (−58%) | **14.66** / **21.05** / **25.34** | **7.32** / **8.59** | **5.32 / 5.69 / 7.08** |
| `hooshone` | 510 | 14.38 / 23.82 / 34.87 | 7.88 / 8.73 | 4.51 / 4.89 / 6.28 |

Under thermal throttling, `crow-glass-tail` beat `crow-main` on janky frames (−58%), total p50 (−28%), RenderThread p50 (−0.82 ms), and GPU p50 (−0.52 ms) in every round (3 of 3), and on GPU p99 (−0.84 ms) in 2 of 3 (round 1: 7.87 vs 7.79 ms), and beat `hooshone` on janky frames (504 vs 510), RenderThread p50/p90 (7.32/8.59 vs 7.88/8.73 ms), and total p90/p99 (21.05/25.34 vs 23.82/34.87 ms).

## Glass-lab after the backdrop-skip fix (2026-12-17)

The 12-17 audit made the backdrop-skip check conservative: a glass sibling that moved by a layer-only change, or a parent that owns a layer and draws itself, now forces the backdrop to be recorded again. That could have given back part of the 12-13 gain, so the scene was measured again.

**Same phone, 120 Hz, `crow` flavor only, `25b8da5b` (before) against `441c7169` (after), release R8 compiled with `speed`, 4 rounds in ABBA order with 2 runs per build per round.** CPU cooling rose from 6 to 14 during the first round and stayed there; battery 36.4–38.8 °C. Raw data: [`skip-ab`](glass-lab-phone-sd695-2026-12-17-skip-ab.jsonl).

| Variant | Janky (>16 ms), median | Total p50 / p90 / p99 (ms) | RenderThread p50 / p90 (ms) | GPU p50 / p90 / p99 (ms) |
|---|---:|---:|---:|---:|
| before | 614 | 14.73 / 21.20 / 31.82 | 7.14 / 8.58 | 5.41 / 5.97 / 7.69 |
| after | 631 | 14.99 / 21.34 / 31.76 | 7.29 / 8.67 | 5.33 / 5.85 / 7.68 |

No difference beyond run-to-run noise: the builds split the rounds 2–2 on janky frames, and the spread within one build (312–840 janky frames) is far larger than the gap between medians. The only run that wasn't throttled was the first one, a `before` run with 10 janky frames, so a cool phone may show a gap this run can't.

## Emulator Smoke Data (NOT Performance Claims)

> [!WARNING]
> **Emulator smoke data only — do not cite as performance results.**
> The `Pixel_10_Pro` emulator runs software rendering (`lavapipe` + `swangle` / SwiftShader) at 60 Hz with heavy host jitter, so every flavor shows 100% janky frames and inflated RenderThread times. Only **APK size** is a real release measurement here; startup and frame timings are recorded solely to verify that `measure.sh`, `FrameMetricsRecorder`, `dumpsys gfxinfo`, and `summarize.py` work end-to-end across all five flavors.

Raw output: [glass-lab-emulator-smoke-2026-11-23/](glass-lab-emulator-smoke-2026-11-23/) (`measure.sh ... 2 1`, API 37 emulator, `release` R8 builds):

| Flavor | Release APK (KB) | Smoke startup med (ms) | Smoke FM p50 / p90 / p99 (ms) | Smoke FM UI / RT p50 (ms) | Smoke gfxinfo p50 / p90 / p99 (ms) | Smoke gfxinfo jank |
|---|---:|---:|---:|---:|---:|---:|
| `crow` | **104.0** | 949.0 | 152.29 / 244.81 / 599.26 | 1.68 / 62.64 | 117 / 150 / 450 | 100.0% (52 f) |
| `hooshone` | 888.0 | 870.0 | 136.77 / 215.70 / 249.46 | 1.43 / 56.53 | 97 / 150 / 200 | 100.0% (71 f) |
| `kyant` | 888.0 | 898.5 | 132.59 / 207.69 / 374.99 | 1.16 / 57.63 | 101 / 150 / 300 | 100.0% (84 f) |
| `haze` | 946.3 | 838.0 | 155.25 / 268.05 / 305.37 | 1.09 / 50.92 | 109 / 150 / 200 | 100.0% (101 f) |
| `cloudy` | 2,353.0 | 720.5 | 117.24 / 138.47 / 174.18 | 1.72 / 38.34 | 81 / 101 / 150 | 100.0% (236 f) |

*(Release APK size is a real build metric: `crow` is 104.0 KB vs 888.0 KB for `hooshone`/`kyant`, 946.3 KB for `haze`, and 2,353.0 KB for `cloudy` which bundles native blur `.so` libraries.)*

## Reproduce (Real Phone Session)

1. Build all five release APKs:
   ```bash
   gradle :benchmarks:glass-lab:assembleRelease
   ```
2. Connect the physical phone (API 33+, screen awake, unlocked, performance/battery steady) and run the interleaved harness:
   ```bash
   ANDROID_SERIAL=<device-serial> \
     benchmarks/glass-lab/measure.sh docs/benchmarks/glass-lab-<device>-YYYY-MM-DD 10 5
   ```
   - `10` = interleaved cold-start runs per flavor (`am start -W`, `TotalTime`)
   - `5` = interleaved scroll runs per flavor (2500 px scripted flings down and up, recording both `Window.OnFrameMetricsAvailableListener` per-frame UI/RenderThread/Total durations and `dumpsys gfxinfo ... framestats`)
   - Add `--perfetto` to also capture a 10 s Perfetto system trace (`gfx`, `view`, `sched`, `freq`) per flavor during scroll:
     ```bash
     ANDROID_SERIAL=<device-serial> \
       benchmarks/glass-lab/measure.sh docs/benchmarks/glass-lab-<device>-YYYY-MM-DD 10 5 --perfetto
     ```
3. Re-generate the Markdown table from raw JSONL at any time:
   ```bash
   python3 benchmarks/glass-lab/summarize.py docs/benchmarks/glass-lab-<device>-YYYY-MM-DD
   ```

## What This Does Not Show

- **Real GPU shader cost:** Only a physical phone with hardware Vulkan/GLES (and optionally `--perfetto` GPU/RenderThread slices) measures true AGSL shader and `RenderEffect` blur cost. Emulator numbers above are software-rendered and must not be compared across flavors.
- **Equal visual fidelity across all 5 flavors:** `crow`, `hooshone`, and `kyant` render full refractive Liquid Glass (blur + AGSL lens refraction + specular rim); `haze` renders blur-only glass without refraction; `cloudy` blurs the surface's own content rather than sampling the backdrop behind it.
- **Complex dynamic glass animations:** The harness tests six static-position glass surfaces over a 400-row scrolling list; it does not yet test dragging glass pills across each other or morphing `GlassGroup` shapes.

## Raven glass and scheduling, December 13, 2026

[Baseline](raven-glass3-sd695-2026-12-13/experiments.jsonl) on Xiaomi 2201116SG, Android 13,
120 Hz, isolated speed-compiled R8 release `6904be86`, one 30 s trace of `trigger:long`.
1,602 frames, DrawFrames p50/p90 12.42/13.38 ms, 15 at least 25 ms, cooling 7, battery
38.5 °C. Mean prepareTree 1.10 ms, renderLayersImpl 6.09 ms including 3.86 ms flushing
layers, 36.1 ops tasks/frame. Mean drawLayer times below include frames with no redraw.

| Surface | Blur target (px) | Target ms | Wrapper ms | Lens ms |
|---|---|---:|---:|---:|
| Controls, three or two | 345×87 or 230×87 | 0.401 | 0.100 | pooled below |
| Controls, three | 390×91 | 0.398 | 0.096 | pooled below |
| All control lenses | — | — | — | 0.169 |
| Composer | 555×125 | 0.157 | 0.103 | 0.032 |
| Status bar | 293×45 | 0.213 | 0.185 | 0.037 |

Each strip has one blur target and one wrapper shared by its lenses. Shadows averaged
0.001 redraws/frame. A backdrop generation change already leaves the lens display list,
effect and shadow alone when the geometry, light and style stay still. Android 13
[HWUI](https://android.googlesource.com/platform/frameworks/base/+/android-13.0.0_r1/libs/hwui/renderthread/DrawFrameTask.cpp)
can report durations for both threads when enabled. This phone's `dumpsys performance_hint`
reported `HAL Support: false` and preferred rate −1. No Crow session was added.

The first row of [experiments.jsonl](raven-glass3-sd695-2026-12-13/experiments.jsonl)
is the baseline above. Its RenderThread ran on CPUs 0–5 for 485.59 of 570.86 scheduled
ms in frames ≥25 ms (85%), versus 135.18 of 19,501.13 ms in shorter frames (0.7%).
In all eight traces a driver shader compile under `flush layers → FillRectOp` began
8–13 ms after the first overscroll layer. Glass was already drawing. The trace doesn't
identify the program, so this is insufficient evidence for prewarming another lens shader.

Each row compares two runs per build in A–B–B–A order. Entries are medians of run
summaries in ms, except counts and maximum CPU cooling level at the start of each run.
Compare only within a row. Hitches count all DrawFrames ≥25 ms over the trace.

| Session, scene, B | Cooling A / B | p50 A → B | p90 | Layers | prepareTree | Ops/frame | Hitches |
|---|---|---|---|---|---|---|---|
| 1 long, Gaussian | 7,8 / 6,8 | 12.315 → 12.245 | 13.45 → 13.72 | 6.115 → 5.945 | 1.12 → 1.08 | 36.1 → 36.05 | 23.5 → 17 |
| 2 long, chain | 8,8 / 8,8 | 12.355 → 13.345 | 13.535 → 14.62 | 6.08 → 4.865 | 1.105 → 0.67 | 36.1 → 47.5 | 18 → 7.5 |

Both experiments were dropped. Two separable AGSL passes (27 taps each for scaled
sigma 3.5–4.5 px) left p50 within noise and increased p90. Chaining the full-resolution
platform blur into the lens for regular surfaces with equal lens and blur margins cut
layer time, but raised command flushing from 2.765 to 4.645 ms and GPU p50 from 8 to
9 ms. Hitch counts varied even on identical builds (34 and 2 in session 2's baseline).

### Rim comparison

[Raw summaries](raven-glass3-sd695-2026-12-13/rim.jsonl), same protocol and baseline.
B is the rim in `1e11277b`. The lens uses the refracted sample for color and the fourth
power of the vertical normal for falloff, including the Fresnel band. Android 12 uses a
cached gradient with overlay blending. These measurements cover the Android 13 shader only.

| Session, scene | Cooling A / B | p50 A → B | p90 | Layers | prepareTree | Ops/frame | Hitches |
|---|---|---|---|---|---|---|---|
| 3 long | 8,8 / 8,8 | 12.415 → 12.235 | 14.11 → 13.275 | 6.06 → 5.89 | 1.12 → 1.065 | 36.1 → 36.1 | 10.5 → 2 |
| 4 long | 8,8 / 8,8 | 12.315 → 12.33 | 13.395 → 13.44 | 5.925 → 5.985 | 1.065 → 1.08 | 36.1 → 36.1 | 4.5 → 9.5 |
| 5 card | 8,8 / 8,8 | 13.145 → 13.235 | 15.525 → 15.52 | 6.455 → 6.46 | 1.47 → 1.48 | 37.85 → 37.85 | 5 → 3 |
| 6 card | 8,8 / 8,8 | 13.5 → 13.19 | 15.73 → 15.675 | 6.6 → 6.5 | 1.475 → 1.485 | 37.85 → 37.8 | 9 → 4 |

The rim's RenderThread cost is within noise. Neither scene reaches 8.33 ms. The same
long-chat build can vary more between runs than the difference between medians, and
hitches didn't fall consistently. Battery temperature ranged from 38.5 to 41.5 °C over
all six sessions. The card runs appended `trigger:card` to the long conversation, then
repeated the same swipes. In session 5's first baseline the card's 225×57 target redrew
on 537 of 1,378 frames. Counting only frames that redrew it, p50 went 15.015 → 14.975
and 15.110 → 15.075 ms in sessions 5 and 6. This subset excludes offscreen frames.

Reproduce with the [isolated build](APP-SCROLL.md#reproduce) and the same signing key
throughout. Place the two release APKs in a scratch directory as `base.apk` and `rim.apk`.
Seed with the isolated debug build, compile with `cmd package compile -m speed -f` and
force-stop after each install. With the chat in front, run
[session.sh](raven-glass3-sd695-2026-12-13/session.sh) with arguments
`long 3 rim /absolute/scratch/directory`, changing the session number for each block.
For the card use the same debug link with `trigger:card` once and switch the scene to
`card`. [summarize-session.py](raven-glass3-sd695-2026-12-13/summarize-session.py)
takes that directory and writes JSONL to stdout. Each layer pair is draws and cumulative
ms per frame. Scheduler pairs are little and big core running ms for shorter frames,
then frames ≥25 ms. GPU percentiles (50/90/95/99) come from process gfxinfo including
launch. Perfetto starts after launch. Traces and screenshots stay outside git.
