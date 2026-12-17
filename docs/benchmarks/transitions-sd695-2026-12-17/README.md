# Mount priming: the slide starts after the mount (SD695, 2026-12-17)

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13, 120 Hz), battery 32.3–35.4 °C, plugged in.
**Builds:** E1 `gap` release of `main` `441c7169` and of `agent/transitions-mount-2` `80ffd38e`, installed
as updates of `photon.bench.e1`, AOT `speed`.
**Method:** [`transitions-ab.sh`](../../../benchmarks/e1/transitions-ab.sh) with `QUIET_HOME=true`, 3
rounds in the order main–branch, branch–main, main–branch. Each round runs 3 animated and 3 instant runs
of 10 push/pop cycles per build. Raw: [transitions-mount-ab.jsonl](transitions-mount-ab.jsonl).

The [12-13 retrace](../transitions-sd695-2026-12-13/README.md) found the cost in the slide's first
frame: the arriving screen mounted in it, so the slide had already lost a frame. The branch starts the
arriving screen's spring after its mount frame has drawn, and holds the departing screen until then.
A screen woken from dormancy also keeps its clean layers, and plain text skips reshaping after its
`MeasuredText` was released.

## Animated (9 runs per build)

| | Frames | Janky, median (range) | Slow UI-thread frames, median (range) | p50 / p90 / p99 (ms) |
|---|---|---|---|---|
| `main` | 1,570–1,578 | 182 (58–257) | 55 (28–88) | 11 / 17 / 23 |
| branch | 1,587–1,590 | **82** (36–143) | **27** (17–62) | 11 / **16** / **21** |

The branch had the lower median of slow UI-thread frames in every round (22 vs 66, 27 vs 54, 29 vs
55), even though it ran warmer in rounds 1 and 3 (32.9 vs 32.3 °C, 35.4 vs 34.6 °C).

## Instant (9 runs per build)

20 frames per run on both builds, and nearly all of them slow: p50 19 → 17 ms, slow UI-thread
frames 20 → 19 (median). With no slide there is nothing to defer, so the mount still costs one frame.
