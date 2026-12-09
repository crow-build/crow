# Glass Lab — Liquid Glass Benchmark Harness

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

**What is still open:** Crow's frame tail. It has 2–10× more frames over 16 ms than the other two in every run, including the cool ones, so heat alone does not explain it. Crow's UI thread records 1.7 ms a frame against HooshOne's 0.5 ms (Perfetto, `Record View#draw()`), because each glass re-records its backdrop every frame; that is the next change to try. The counts swing widely run to run for all three (HooshOne had 587 janky frames in one traced run), so judge a fix on several interleaved runs.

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
