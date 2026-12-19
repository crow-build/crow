# Cheaper single-line text shaping (SD695, 2026-12-19)

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13 / API 33, 120 Hz), battery 31.8–34.3 °C.
**Builds:** E1 `gap` release, AOT `speed`, installed via `adb install -r` as updates of `photon.bench.e1`
(on-device APK md5 verified every round):
- `main`: `796faee9` (`md5 541ffb81e14dbf58782f3c82c78757e9`)
- `branch`: `c719e4fc` (`md5 44a47eef21385184263c6635c2ba0100`)

**Method:** [`nav-trace.sh`](../../../benchmarks/e1/nav-trace.sh), 5 instant and 5 animated rounds per
build, ABBA-interleaved, 10 push/pop cycles per round after one warm-up cycle (50 pushes and 50 pops per
build in each mode). Perfetto main-thread `Choreographer#doFrame` durations read with [`frames.sql`](frames.sql)
(adapted for `photon.bench.e1`). Raw: [`nav.jsonl`](nav.jsonl), micro-benchmark: [`microbench.jsonl`](microbench.jsonl).

## Instant (no transition, n = 50 pushes / 50 pops per build, 31.8–33.2 °C)

| Push metric (ms) | `main` med / p90 / max | `branch` med / p90 / max | Delta (median) |
|---|---:|---:|---:|
| Frame | 9.06 / 10.37 / 13.68 | **4.60 / 5.37 / 6.09** | **−4.46 ms (−49%)** |
| Running | 7.74 / 8.79 / 13.24 | **3.97 / 4.36 / 4.83** | **−3.77 ms (−49%)** |
| Measure | 5.39 / 6.65 / 9.87 | **1.06 / 1.18 / 1.82** | **−4.33 ms (−80%)** |
| Record | 1.94 / 2.67 / 4.43 | 2.25 / 2.68 / 3.07 | +0.31 ms |
| Pushes > 8.33 ms | 32 / 50 (64%) | **0 / 50 (0%)** | — |

| Pop metric (ms) | `main` med / p90 / max | `branch` med / p90 / max |
|---|---:|---:|
| Frame | 4.94 / 6.08 / 8.06 | 4.69 / 5.65 / 6.96 |
| Running | 4.30 / 5.15 / 5.78 | 4.29 / 4.94 / 5.89 |
| Measure | 0.34 / 0.42 / 0.48 | 0.34 / 0.41 / 0.72 |
| Record | 3.26 / 4.48 / 5.13 | 3.27 / 3.93 / 4.70 |

## Animated (slide transition, n = 50 mounts per build, 33.3–34.3 °C)

| Mount metric (ms) | `main` med / p90 / max | `branch` med / p90 / max |
|---|---:|---:|
| Mount frame | 9.04 / 11.41 / 13.58 | **4.75 / 5.88 / 7.45** |
| Mount running | 7.88 / 9.35 / 12.26 | **4.21 / 4.64 / 5.70** |
| Mount measure | 5.43 / 6.31 / 8.01 | **1.05 / 1.21 / 1.49** |
| Mount record | 2.33 / 3.31 / 3.74 | 2.50 / 3.08 / 3.75 |
| Mounts > 8.33 ms (per round) | 35 / 50 (`9, 8, 7, 5, 6`) | **0 / 50 (`0, 0, 0, 0, 0`)** |
| All frames > 8.33 ms (per round) | 64 / 8,048 (`9, 23, 16, 8, 8`) | 75 / 8,032 (`0, 1, 27, 43, 4`) |

In animated rounds 3–4 on `branch` (34.0–34.1 °C), all 70 late frames were non-mount slide frames
(`measure = 0.00 ms`, ~1 ms main-thread running time) stalled on HWUI/OS scheduling; every one of the
50 mount frames stayed under 7.45 ms.

## Micro-benchmark summary (SD695, `microbench.jsonl`)

Measuring `measure + RenderNode record` together for 68 texts (DetailScreen corpus and cold unique
strings) and 1,000 cold unique strings:

- **Plain LTR `Paint.getRunAdvance` + `Canvas.drawTextRun(CharSequence)`** vs `MeasuredText(computeLayout=true)`:
  - Warm 68 texts (boosted): **595 µs** vs 1,774 µs (3.0× faster; record 435 vs 463 µs).
  - Warm 68 texts (150 ms idle gap, LITTLE-core regime): **2.65 ms** vs 6.74 ms (**−4.09 ms**; measure 0.66 vs 4.76 ms).
  - Cold 68 unique texts: **3.24 ms** vs 4.54 ms (**−1.30 ms / −29%**; `getRunAdvance` warms the same Minikin `LayoutCache` entry that `drawTextRun` reads).
  - Cold 1,000 unique texts: **26.8 ms** vs 48.8 ms (**1.82× faster**).
- **Width cache across mounts (not adopted):** saved only 0.48 ms median (0.19 ms p90) in the idle-gap
  warm 68-text probe over `getRunAdvance` (2.17 vs 2.65 ms) and added +0.12 ms on cold misses because
  skipping `getRunAdvance` shifts Minikin shaping into record, not justifying cache memory or
  locale/font invalidation complexity.
- **`ParallelShaper` workers (defaulted to `0`):** on SD695, `w=0` beat `w=1, 2, 4` across warm 68,
  cold 68, and cold 1,000 unique strings (1,000 cold `getRunAdvance`: `w=0` 26.8 ms vs `w=1` 35.9 ms,
  `w=2` 39.6 ms, `w=4` 43.7 ms) due to Minikin's global `LayoutCache` lock and slow efficiency cores.

## Reviewer's repeat (Claude, same phone and day, 34.1–35.3 °C)

Own builds of `main` (`5a1852ee`, md5 `1df2a39a62a5fa028604887fac224a1d`) and the branch (`8789db83`, md5
`82aa222311589dc20b18c6af104c7072`), 5 interleaved rounds per build, each round running the instant and animated
traces plus E1's update and create benchmarks (`crow-compiled`, 1,000 rows, `speed`). Raw: [`review.jsonl`](review.jsonl).

| Metric | `main` | `branch` |
|---|---:|---:|
| Instant push frame med / p90 / max (ms, n = 50) | 9.16 / 10.22 / 12.05 | **4.49 / 5.28 / 7.01** |
| Instant pushes > 8.33 ms | 37 / 50 | **0 / 50** |
| Instant pop frame med / p90 / max (ms, n = 50) | 4.95 / 5.98 / 7.00 | 4.68 / 5.58 / 7.44 |
| Animated frames > 8.33 ms | 47 / 7,538 (32 mounts) | 30 / 7,475 (0 mounts) |
| Create 1,000 rows, UI thread (median of 5 run medians, ms) | 42.8 | **23.2** |
| Java / native heap held by the 1,000-row screen (KB) | 1,552 / 2,675 | **1,285 / 43** |
| Update every 10th row, UI thread (median / p90 of 5 runs, ms) | 9.89 / 12.79 | **8.85 / 9.73** |
| Update one row, UI thread (median of 5 runs, ms) | 1.44 | 1.23 (noise: runs overlap) |

- The late slide frames Gemini saw on the branch did not come back as a difference: fewer frames were
  late on the branch here, none of them mounts.
- Updating every 10th row is the case worker shaping was added for (E1, 100 new strings). It is
  faster without workers now.
- The native heap drop fits `MeasuredText` no longer being kept for rows that were measured but not yet
  drawn (inferred from the code, not from a heap dump).
