# Pokédex, offline data: Views vs Compose vs Crow (SD695, 2026-12-13)

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13, 120 Hz), USB, thermal status 0 throughout.
**Builds:** release, every app AOT-compiled with `cmd package compile -m speed -f`.
**Data:** `benchmarks/pokedex/mock_server.py` over `adb reverse`: Google's 307 fake names and
300×300 gradient PNGs, so every app scrolls the same cards with the same art (checked by screenshot
after warm-up). Raw lines: [pokedex-4way.jsonl](pokedex-4way.jsonl).

| App | Build |
|---|---|
| views | AndroidX hero target, `PokedexViewsHomeActivity` (Google's Views fork) |
| compose | AndroidX hero target, `PokedexActivity`, shared elements off |
| crow-main | `benchmarks/pokedex-crow` at main 5fbdf1ca + offline data patch |
| crow-perf | `agent/crow-perf` 7f8d3e28 (node-memory lane) |

Views and Compose run with `apiUrl`, `enableSharedTransitionScope=false`, `enableSharedElementTransitions=false`,
the extras Google's macrobenchmark passes.

**Method:** 3 rounds, app order rotated each round; per app per round 5 cold starts (TTID) and 3 scroll
runs (8 flings down, 4 up; `dumpsys gfxinfo`, then `dumpsys meminfo` PSS). 9 scroll runs and 15 starts per app.

## Results

Medians over 9 scroll runs / 15 starts:

| App | TTID ms | p50 | p90 | p99 | janky % | PSS MB [min–max] |
|---|---|---|---|---|---|---|
| views | 629 | 12 | 17 | 19 | 31.3 | 146.9 [141.8–152.2] |
| compose | 549 | 11 | 12 | 15 | 0.2 | 173.9 [135.9–179.6] |
| crow-main | 504 | 11 | 11 | 12 | 0.2 | 146.0 [142.0–148.7] |
| crow-perf | 486 | 11 | 12 | 18 | 0.4 | 105.0 [102.9–113.2] |

Round 1 only (battery 32–36 °C, before the heat built up):

| App | TTID ms | p99 per run | janky per run |
|---|---|---|---|
| views | 406 | 18, 18, 16 | 168, 172, 163 |
| compose | 499 | 15, 11, 15 | 5, 1, 2 |
| crow-main | 398 | 12, 12, 12 | 4, 3, 5 |
| crow-perf | 433 | 12, 19, 12 | 3, 8, 4 |

## Reading it

- **Memory holds up:** crow-perf's PSS ranges don't overlap any other app's (−28% vs crow-main and Views,
  −40% vs Compose).
- **Smoothness:** on a cool phone Crow holds p99 at 12 ms in 5 of 6 runs; Compose 11–15 ms; Views
  16–18 ms with ~170 janky frames per run.
- **Not settled:** the battery rose from 32 °C to 41 °C over the 50-minute run. Views' janky frames
  grew from ~170 to 450–1,240 per run in rounds 2–3, and Crow runs became bimodal (p99 12 ms or 18–21 ms).
  crow-perf had more slow runs (5 of 9) than crow-main (2 of 9); the node-memory A/B at a steady
  40 °C saw no difference ([node-memory-sd695-2026-12-13](../node-memory-sd695-2026-12-13/README.md)).
  A cool, shorter main-vs-perf A/B has to settle it before any frame-time claim.
- TTID is heat-sensitive the same way; treat the all-rounds medians as rough.

## Follow-up: Crow main vs perf vs mount at a steady 36 °C

Same harness and data, Crow only; before each app the script waited until the battery read ≤36.0 °C
(every scroll run 35.9–36.3 °C). `crow-mount` adds the mount-cost picks (`wip/mount-pick` b8dd7cfc)
to crow-perf. 3 rounds, rotated order. Raw: [crow-3way-36c.jsonl](crow-3way-36c.jsonl).

| Build | TTID med ms | runs with p99 ≤12 ms | slow runs (p99 17–19 ms) | PSS MB med [min–max] |
|---|---|---|---|---|
| crow-main | 420 | 6 of 9 | 3 | 145.4 [142.7–148.2] |
| crow-perf | 415 | 6 of 9 | 3 | 105.1 [101.9–110.8] |
| crow-mount | 411 | 6 of 9 | 3 | 108.5 [101.8–112.6] |

At an even temperature the three builds scroll the same: the extra slow crow-perf runs in the four-way
run came from the heat, not from node-memory. The memory saving holds (−28%). Cold start doesn't
move measurably (the Pokédex mounts one screen of cards; E1 is where mount cost shows).
