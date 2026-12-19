# Opening and closing a screen: mount cost (SD695, 2026-12-19)

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13, 120 Hz), battery 29.6–34.5 °C, plugged in.
**Builds:** E1 `gap` release, AOT `speed`, installed as updates of one package: `main` `e16cb77e` and the
mount-cost branch (`a2fed0d0`; animated rounds 3–5 ran `28bded7f`, the same library code after merging `main`).
**Method:** [`nav-trace.sh`](../../../benchmarks/e1/nav-trace.sh), 5 instant and 5 animated rounds per build,
interleaved, 10 push/pop cycles per round after one warm-up cycle. Perfetto, main-thread
`Choreographer#doFrame` durations, read with [`frames.sql`](frames.sql). Raw: [`nav.jsonl`](nav.jsonl).

## Instant (no transition)

| | `main` median / p90 / max (ms) | branch median / p90 / max (ms) |
|---|---|---|
| Push frame | 10.1 / 11.7 / 12.1 | **9.0** / 10.9 / 15.2 |
| Pop frame | 4.9 / 6.0 / 6.8 | 5.0 / 5.9 / 6.2 |

50 pushes per build; 48 pops on `main` and 50 on the branch (frames of 3 ms or less are left out).
The main thread was actually running for 8.1 ms of the push frame on `main` and 7.9 ms on the branch, so
most of the gain is less waiting, not less work. The branch's 15.2 ms push is scheduling: its draw took
8.9 ms, of which the thread ran for 2.6 ms.

## Animated (slide)

| | `main` | branch |
|---|---|---|
| Frames over 8.33 ms, per round | 14, 22, 29, 41, 24 | **5, 5, 22, 22, 12** |
| Total | 130 of 7,427 | **66** of 7,251 |
| Mount frame, median (ms) | 9.4 (n = 44) | 8.9 (n = 46) |

## What this corrects

An earlier trace of the same branch, with 5 pushes and 5 pops, read as push 14.3 → 10.7 ms and as a pop
regression (2 of 5 pops drew for about 10 ms). Neither holds with 50 samples. Host counters agree on the
pop: over six cycles it records no more layers, nodes, chunks or texts than `main`
(`NavPushPopProbeTest`). A push still misses the 8.33 ms frame; measuring takes 5.4 of its 9 ms, mostly
text shaping.
