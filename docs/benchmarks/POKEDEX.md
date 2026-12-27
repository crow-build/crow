# Pokédex: Crow vs Compose on the app Google benchmarks

**Latest numbers: [2026-12-27](pokedex-sd695-2026-12-27/README.md)**, after Crow's own fling (`Fling.kt`) and render-thread warm-up (`RenderWarmup.kt`), with card shadows, edge to edge, and one theme for every app. This page keeps the method and the history.

Google's Compose performance page measures scroll jank on skydoves' open-source Pokédex, comparing its Views version ([skydoves/Pokedex](https://github.com/skydoves/Pokedex)) with its Compose version ([skydoves/pokedex-compose](https://github.com/skydoves/pokedex-compose)). We rebuilt the Compose version in Crow, screen for screen, and measured all three the same way on the same phone.

## The apps

- **Views:** Pokedex at `main` commit `d98a630`, built unmodified except for compileSdk 37 and minSdk 24 (in `settings.gradle.kts`) (its current dependencies require both; it did not build otherwise) and signing with the local debug key.
- **Compose:** pokedex-compose at `main` commit `c2d2d85`, built unmodified except for release signing with the local debug key and R8's generated `-dontwarn` rules for classes missing at build time, appended to `app/proguard-rules.pro` (it did not build otherwise): `androidx.test.platform.app.InstrumentationRegistry`, `androidx.window.extensions.area.ExtensionWindowAreaPresentation`, and `androidx.window.extensions.core.util.function.Consumer` / `Function` / `Predicate`. Hilt, Retrofit, kotlinx.serialization, Room, Landscapist + Palette, Material 3.
- **Crow:** [benchmarks/pokedex-crow](../../benchmarks/pokedex-crow) (~650 lines): the same home grid (palette-colored rounded cards with elevation, 120 dp artwork, bold centered names, pages of 20 near the end, a spinner), details screen (palette gradient header with bottom-rounded corners and elevation, shared-element artwork flight, types, weight and height, base stats), and modal settings dialog with live signal-backed theme switching. Data from PokeAPI via `crow-query` (`infiniteQuery` for the grid, cached `query` with tap-time prefetch for details) and a disk cache of responses (the Compose app caches in Room); `Loading`/`Errored`, the built-in router with `Modifier.sharedElement`, `LazyVerticalGrid`, `Image` with Palette.
- **Known differences:** Crow now uses a real `LazyVerticalGrid`, shared-element artwork transitions, and `crow-material3` (`MaterialTheme`, `TopAppBar`, `IconButton`, `Surface`, `HorizontalDivider`, `RadioButton`, `TextButton`) for its app bar and settings dialog, matching the Compose app's settings dialog and live theme switching. It still has no stat-bar progress animation on the details screen, and the settings dialog remains a `ModalRoute` card rather than `AlertDialog`. Neither affects the measured home-screen scroll; all three apps warm their API and image caches in one scroll pass before measurement.

## Method

Snapdragon 695 phone (Xiaomi 2201116SG, Android 13, **120 Hz**), measured **2026-11-23** at commit `a9e06ec` (with per-run telemetry enabled: battery 35.6–36.4 °C, thermal status `0` / none, governor `schedutil` across all 15 scroll runs; note that `measure.sh`'s `refreshHz` field reads `dumpsys display`'s `renderFrameRate` *after* the scroll finishes and idles for >1.2 s, so MIUI's adaptive refresh rate had already dropped `renderFrameRate` to `60.0` at sample time even though the phone stayed in 120 Hz mode and each scroll run rendered 998–1,035 frames — matching 2026-11-22's 1,033–1,039 frames at 120 Hz). All three release builds are R8-optimized and AOT-compiled (`cmd package compile -m speed -f`), warmed with one scroll pass each, and measured back to back in a single session by [compare.sh](../../benchmarks/pokedex/compare.sh) / [measure.sh](../../benchmarks/pokedex/measure.sh):

- **Cold start:** `am start -W` TotalTime (time to initial display), 10 launches each after a force-stop.
- **Scroll:** 5 runs each: launch, wait 6 s (first page and images in), reset `dumpsys gfxinfo`, then 8 flings down and 4 up (120 ms swipes, 1.2 s apart); frame statistics from `gfxinfo` (the same HWUI pipeline for every app) and memory (`dumpsys meminfo` total PSS) after the run.
- **Per-run telemetry & outlier reporting:** [measure.sh](../../benchmarks/pokedex/measure.sh) records per run the display refresh rate (`dumpsys display`, `refreshHz`), battery temperature (`dumpsys battery`, `batteryTempC`), thermal status (`dumpsys thermalservice`, `thermalStatus`), and CPU governor (`/sys/devices/system/cpu/…/scaling_governor`, `cpuGovernor`). [summarize.py](../../benchmarks/pokedex/summarize.py) reports both summed janky frames and per-run median jank %, and flags scroll runs whose p50 differs from the session median by more than 25%.

Raw data (2026-11-23, first session with `skydoves/Pokedex` built from source + telemetry): [Views](pokedex-views-phone-sd695-2026-11-23.jsonl), [Compose](pokedex-compose-phone-sd695-2026-11-23.jsonl), [Crow](pokedex-photon-phone-sd695-2026-11-23.jsonl). Earlier sessions are kept alongside them unchanged: 2026-11-22 ([Views](pokedex-views-phone-sd695-2026-11-22.jsonl), [Compose](pokedex-compose-phone-sd695-2026-11-22.jsonl), [Crow](pokedex-photon-phone-sd695-2026-11-22.jsonl)) and 2026-11-21 ([Views](pokedex-views-phone-sd695-2026-11-21.jsonl), [Compose](pokedex-compose-phone-sd695-2026-11-21.jsonl), [Crow](pokedex-photon-phone-sd695-2026-11-21.jsonl)).

## Results (2026-11-23, 120 Hz, Views built from source)

| Phone, medians | Views | Compose | **Crow** | Crow / Compose |
|---|---|---|---|---|
| Cold start (TTID) | 507.5 ms | 462.5 ms | **394 ms** | **0.85×** |
| Janky frames (all runs, ~5,100 frames each) | 0.41% (21) | 2.50% (128)¹ | **0.37% (19)** | 0.15×¹ |
| Janky frames (per-run median) | 0.39% | 0.88% | **0.39%** | **0.44×** |
| Frame time p50 | 9 ms | 14 ms | **11 ms** | **0.79×** |
| Frame time p90 | 14 ms | 18 ms | **15 ms** | **0.83×** |
| Frame time p99 | 17 ms | 29 ms | **23 ms** | **0.79×** |
| Memory after scrolling (PSS) | 133.0 MB | 175.1 MB | **156.9 MB** | **0.90×** |

¹ Compose run 2 hit a whole-run frame-time spike (p50 22 ms vs 14 ms median, 98 of Compose's 128 janky frames, at 60.0 Hz / 36.0 °C / thermal 0 / `schedutil`), so quote the **per-run median jank (0.39% vs 0.88%, 0.44×)** rather than the outlier-skewed 0.15× sum ratio. Even excluding Compose run 2, Compose's remaining 4 runs totaled 30 janky frames across 4,085 frames (0.73%) vs Crow's 19 across 5,160 frames (0.37%, 2–5 janky frames per run) and Views' 21 across 5,144 frames (0.41%, 3–6 janky frames per run).

Crow beats Compose on every measured metric in this session: cold start (**0.85×**, 394 vs 462.5 ms), per-run median jank (**0.44×**, 0.39% vs 0.88%), frame time p50/p90/p99 (**0.79× / 0.83× / 0.79×**), and memory (**0.90×**, 156.9 vs 175.1 MB), while matching Views' per-run median jank (0.39% vs 0.39%) and coming in slightly ahead on total janky frames (19 vs 21). Views (now measured from source `main` at `d98a630` instead of the 2023 Play Store 1.1.2 build) is faster than both on raw frame times (p50 9 ms, p99 17 ms) and memory (133.0 MB), and slower than both on cold start (507.5 ms).

### What moved since 2026-11-22

- **Views (now built from source `d98a630`, not Play Store 1.1.2):** cold start dropped from 1,817 ms → **507.5 ms**, p50 13 → **9 ms**, p99 36 → **17 ms**, jank 3.56% → **0.41%**, and PSS 181.9 → **133.0 MB**. The 2026-11-21 and 2026-11-22 Views numbers reflected the 2023 Play Store APK, not current Views.
- **Crow jank confirmed clean at 120 Hz:** across all 5 runs, Crow produced 5, 5, 3, 4, and 2 janky frames (0.37% combined, 0.39% per-run median) across 5,160 frames, confirming that 2026-11-22's 1.55% (80 frames) came from the two +10–12 ms shifted runs noted there rather than a regression.
- **Telemetry caveat on `refreshHz`:** the phone stayed at 120 Hz throughout (confirmed by the owner and by the ~1,030 frames rendered per scroll run, matching 2026-11-22's 1,033–1,039 frames — physically above 60 Hz's ~948-frame ceiling over the 15.8 s scroll window), with zero thermal throttling (`thermalStatus = 0`, 35.6–36.4 °C, `schedutil`). `measure.sh` recorded `refreshHz: 60.0` because `sample_telemetry` queries `dumpsys display`'s `renderFrameRate` *after* the post-swipe `sleep 1.2` + `dumpsys gfxinfo`, by which time MIUI's adaptive refresh rate has idled down to 60 Hz. Sampling `dumpsys display` mid-scroll is a follow-up fix for `measure.sh`.
- **Crow cold start (364.5 ms → 394 ms, 0.76× → 0.85×):** +29.5 ms vs 2026-11-22, within normal session-to-session spread (~30 ms IQR; Crow's Pokédex also gained `crow-material3` components since 2026-11-22's `90e28ee`).

### Previous session (2026-11-22, `90e28ee`, 120 Hz, Play Store Views 1.1.2)

| Phone, medians | Views | Compose | **Crow** | Crow / Compose |
|---|---|---|---|---|
| Cold start (TTID) | 1,817 ms | 479 ms | **364.5 ms** | **0.76×** |
| Janky frames (all runs, ~5,100 frames each) | 3.56% (175) | 0.60% (31) | **1.55% (80)** | 2.58× |
| Frame time p50 | 13 ms | 14 ms | **10 ms** | 0.71× |
| Frame time p90 | 21 ms | 18 ms | **14 ms** | 0.78× |
| Frame time p99 | 36 ms | 24 ms | **18 ms** | 0.75× |
| Memory after scrolling (PSS) | 181.9 MB | 166.1 MB | **156.3 MB** | 0.94× |

## Caveats (what this does not show)

- **The Views column is probably not the `main` build described above.** The phone has a 2023 install of `com.skydoves.pokedex` (versionName 1.1.2, installed 2023-08-04, signed by a different key), and a locally signed build can't replace it without uninstalling it. So both sessions' Views numbers measure that older build. Compose and Crow are the builds described above.
  **Replaced on 2026-11-22 (11:11), with the owner's approval:** the Play Store 1.1.2 was uninstalled and the build described above (skydoves/Pokedex `main` at `d98a630`, versionName 1.1.3, debug-signed) installed in its place. Views numbers from later sessions measure that build; the 2026-11-21 and 2026-11-22 Views columns stay as published, with this caveat.
- One phone, one session, five scroll runs per app. Because jank totals are small and summed across runs, one or two throttled runs swing the jank ratio sharply (as seen in this session); frame-time percentiles (medians across runs) are much more stable.
- Both apps were fully AOT-compiled (`-m speed`), so baseline profiles (which `pokedex-compose` ships and Crow doesn't yet) play no role; out-of-the-box cold start right after install may differ.
- `compare.sh` measures home-screen cold start and vertical grid flinging only; it does not measure navigating into the details screen, the shared-element flight, or switching themes in the settings dialog.
- Crow's port still omits the details screen's animated stat bars and keeps the settings dialog as a `ModalRoute` `Surface` card rather than `AlertDialog` (see "Known differences").
- An earlier pass on 2026-11-21 was discarded because PokeAPI timeouts crashed the Crow app before disk caching and error handling were added; `crow-query` now caches responses on disk like the Compose app's Room cache.

## Reproduce

Build the Crow release APK, then run [compare.sh](../../benchmarks/pokedex/compare.sh) against the target device. It installs all three APKs (signing an unsigned APK into a temporary copy with `DEBUG_KEYSTORE`, default `~/.android/debug.keystore`, or pass `--no-install` if the APKs are already installed), AOT-compiles each with `cmd package compile -m speed -f`, warms each app's API and image caches with one scroll pass, runs [measure.sh](../../benchmarks/pokedex/measure.sh) into `<out-dir>/<app>.jsonl`, and prints the table with [summarize.py](../../benchmarks/pokedex/summarize.py):

```bash
gradle :benchmarks:pokedex-crow:assembleRelease
ANDROID_SERIAL=<serial> benchmarks/pokedex/compare.sh /tmp/pokedex-run 10 5
```

To rebuild the two baselines, clone both repositories into `../Crow-bench/` at the commits above and apply the changes listed under "The apps". Override APK locations with `VIEWS_APK`, `COMPOSE_APK`, and `CROW_APK` if they are not at the defaults documented at the top of [compare.sh](../../benchmarks/pokedex/compare.sh) (`../Crow-bench/pokedex-views/app/build/outputs/apk/release/app-release-unsigned.apk`, `../Crow-bench/pokedex-compose/app/build/outputs/apk/release/app-release.apk`, and `benchmarks/pokedex-crow/build/outputs/apk/release/pokedex-crow-release.apk`).

To re-summarize an existing run or reproduce the 2026-11-23 table above from the committed `.jsonl` files:

```bash
python3 -I benchmarks/pokedex/summarize.py /tmp/pokedex-run
python3 -I benchmarks/pokedex/summarize.py --label "Phone, medians" \
  docs/benchmarks/pokedex-views-phone-sd695-2026-11-23.jsonl \
  docs/benchmarks/pokedex-compose-phone-sd695-2026-11-23.jsonl \
  docs/benchmarks/pokedex-photon-phone-sd695-2026-11-23.jsonl
```

Runs on an emulator verify the harness only; emulator timings and frame stats are dominated by host/SwiftShader overhead and are not comparable to real-device numbers.

