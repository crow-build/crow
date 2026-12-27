# Cold start and render-thread warm-up (SD695, 2026-12-27)

Tracks why Crow's cold start sat around 346 ms on the Snapdragon 695 phone, what the OS floor is, and what `RenderWarmup` saved.

## The OS floor

On this phone (Xiaomi 2201116SG, Snapdragon 695, Android 13, 120 Hz), an empty Android app with a single blank `View` and no Crow code takes **325 ms** (with saved shaders) to **330 ms** (fresh install, no shader cache) from `am start -W` to first display (`TTID`). A sub-300 ms cold start is below the platform floor on this device; only the ~50–60 ms above that floor belonged to Crow.

## Where Crow's extra time went

Perfetto traces of `benchmarks/pokedex-crow` against the empty `View` app showed the largest gap on the **first GPU frame** (~80 ms vs ~28 ms):

1. Android creates the process's GPU context and compiles (or reloads) its shaders only when the first frame draws, so the first frame waited for both.
2. Meanwhile, Android's `RenderThread` sat idle for over 100 ms during activity and window setup.
3. Warming up everything in a single off-screen frame backfired: during window setup the main thread sends small synchronous requests to `RenderThread`, so one long warm-up frame stalled the main thread behind every shader compile (~55 ms wait).

## What `RenderWarmup` does

As soon as `AndroidScheduler.install()` runs in a foreground process (`IMPORTANCE_FOREGROUND` or higher, API 29+), `RenderWarmup` spawns a display-priority thread that draws a sequence of tiny 64×64 off-screen `HardwareRenderer` frames — **one operation per frame**, each synced before the next so the main thread can interleave between them:

1. Text (`drawText`)
2. A rounded card (`RenderNode` with rounded `Outline`)
3. Card elevation shadow (`enableZ()` / `disableZ()`)
4. Four image variants: hardware and software bitmaps, opaque (`alpha = 255`) and translucent (`alpha = 128`), aligned to whole pixels

The warm-up stops immediately once `CrowView` begins recording the app's real first frame (`appIsDrawing = true`), and destroys its off-screen `HardwareRenderer` and `ImageReader` on completion while the process retains the GPU context and compiled shaders. Processes started for background work, jobs, or pushes skip warm-up.

## Controlled A/B result

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in, 33.0–34.4 °C.
**Method:** Six rounds in random order across three APKs installed under `photon.pokedex` and compiled with `cmd package compile -m speed -f` before each round. After each install: 1 discard + 6 launches with no saved shaders (`cold`), a 6 s settle so Android persists the shader cache to disk, then 6 launches with saved shaders (`warm`). [Raw](pokedex-sd695-2026-12-27/start-ab.jsonl).

Medians across 36 starts per condition (p10–p90 in parentheses):

| Build | Fresh install / no shader cache | Saved shaders |
|---|---|---|
| Empty Android `View` app (`floor`) | 329.5 ms (310–413) | 325.0 ms (304–363) |
| Crow before warm-up (`base`, `4c242cf2`) | 396.5 ms (354–434) | 338.0 ms (318–365) |
| **Crow with `RenderWarmup` (`e2de5933`)** | **370.0 ms** (332–436) | **324.5 ms** (304–383) |

- **With saved shaders** (the common launch after first use): Crow dropped **13.5 ms** (338.0 → **324.5 ms**), matching the empty Android `View` floor (325.0 ms).
- **Without saved shaders** (first start after install or OS update): Crow dropped **26.5 ms** (396.5 → **370.0 ms**).
- **Memory cost:** roughly +2.4 MB of GPU memory retained from the warmed-up shaders; total Pokédex PSS after scrolling is 115.1 MB (vs 180.4 MB Compose and 150.5 MB Views in [the full 2026-12-27 Pokédex run](pokedex-sd695-2026-12-27/README.md)).
