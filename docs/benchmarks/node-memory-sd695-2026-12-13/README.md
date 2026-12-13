# Less retained memory per node: Crow Pokédex before and after, December 13, 2026

`agent/node-memory` (Gemini built, Claude reviewed and fixed) on the founder's Xiaomi 2201116SG (Snapdragon 695, Android 13, 120 Hz). It compares two release builds of `benchmarks/pokedex-crow`:
- **before:** `main` code (`4fdfb888`);
- **after:** `agent/crow-perf` at `a031220d`, which is the memory work plus the review fixes.

Both builds were installed as updates of the same package, because MIUI cancels new installs over USB. They ran interleaved over three rounds (before, after). Each round had 3 cold starts and 3 scroll runs with `benchmarks/pokedex/measure.sh`: 8 flings down and 4 up, with `gfxinfo` and `dumpsys meminfo` total PSS after each run. Both builds read the same disk-cached PokeAPI data and artwork; Crow had loaded every image in a slow warm pass beforehand. The phone stayed at thermal status 0, but the battery was at 40–41 °C throughout. Raw: [pokedex-crow-ab.jsonl](pokedex-crow-ab.jsonl).

| | Total PSS after scrolling, median (range) | Frame p50 / p90 / p99 | Janky frames |
|---|---|---|---|
| before | **150.9 MB** (146.9–160.5) | 11 / 12 / 18 ms | 1,522 of 18,104 (8.4%) |
| after | **112.9 MB** (109.2–124.2) | 11 / 12 / 18 ms | 1,017 of 18,373 (5.5%) |

Memory falls by 38 MB (25%), and the two ranges don't overlap. Frame times don't change. Janky frames vary from 6 to 707 per run in both builds, so the drop in janky frames is not a finding.

The host guards (`NodeMemoryGuardTest`) show where per-node bytes went: a lazy grid cell retains 5.5 KB before and 3.8 KB after. Fourteen mounted cells come to about 24 KB, so per-node savings explain very little of 38 MB. Most of the drop should come from the image loader: its default memory cache is now 1.5 screens of pixels, capped at 20 MB (it was up to 48 MB), and it trims on `RUNNING_LOW`. This run did not separate the two. A Graphics/Native breakdown from `dumpsys meminfo` would.

The 2026-11-23 cross-framework numbers ([POKEDEX.md](../POKEDEX.md): Views 133.0 MB, Compose 175.1 MB, Crow 156.9 MB) come from a different session and possibly incomplete artwork in the other apps. They are not comparable with this table until the offline-data comparison runs.
