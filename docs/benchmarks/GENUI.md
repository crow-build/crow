# Generative Native UI (`crow-genui`) on a Real Phone at 120 Hz

**Status:** measured 2026-12-09 on a Snapdragon 695 phone at 120 Hz (8.33 ms frame budget). · **Harness:** [benchmarks/stream-md](../../benchmarks/stream-md/) ([`measure-genui.sh`](../../benchmarks/stream-md/measure-genui.sh)) · **Raw:** [`genui-phone-sd695-2026-12-09-120hz.jsonl`](genui-phone-sd695-2026-12-09-120hz.jsonl)

## What it measures

Real-device performance of Raven R10's inline ```` ```crow-ui ```` generative UI ([`RAVEN-R10.md` §7.2](../proposal/RAVEN-R10.md#72-120-hz-performance-budget-and-real-phone-measurement-plan)) inside the same Lens dark `LazyColumn` (`stickToBottom`) chat harness as [STREAM.md](STREAM.md).

Device: Xiaomi `2201116SG` (Snapdragon 695, Android 13 / API 33), display at **120 Hz** (8.33 ms budget), plugged in, 100% battery. Release R8 APK (`stream-md-release.apk`, **482 KB** / 481,823 bytes), compiled ahead of time with `cmd package compile -m speed -f`. Each recorded stream runs in a **warm process** (after one throwaway stream in the same process), **5 runs**, with `genui` and the `markdown` control alternating order each run to cancel thermal drift:

- **`genui` (400 chars/s, 32 ms ticks):** mixed Markdown intro + a **30-node** `crow-ui` card exercising all 18 v1 standard Lens components (`Card`, `Flow`, `Badge`, `Row`, `Metric`, `Divider`, `Text` with `{{/path}}` bindings, `Canvas` bar `Chart`, `Tabs` with `StepList` and `KeyValueList`, `Column`, `Slider`, `Toggle`, `ChoiceGroup`, `TextInput`, `Accordion`, `Button`) + closing Markdown (4,925 chars, **30 nodes, 0 diagnostics**).
- **`markdown` (400 chars/s, 32 ms ticks, control):** [STREAM.md](STREAM.md)'s 3,851-character Markdown reply in the same build and warm runs.
- **`genui_interact` (60 updates @ 16 ms):** live local state mutations inside the rendered 30-node card (`Slider` `/budget` sweep every tick, `Toggle` `/remind` every 4th tick, `Tabs` `/day` subtree swap every 6th tick, while Lens spring animations run at 120 Hz).
- **`genui_parse` (80-node spec, 5 × 200 iterations):** per-line `GenUiStreamParser.append` latency on an 80-node (89-line) spec at `GenUiSpec.MAX_NODES` (**80 nodes, 0 diagnostics**).

## Results (median of 5 warm runs at 120 Hz)

| Mode | Frames | Missed 8.33 ms | >16 ms | Total p50 / p90 / p99 (ms) | UI thread p50 / p90 / p99 (ms) | RenderThread p50 / p90 (ms) | Target (`RAVEN-R10.md` §7.2) |
|---|---:|---:|---:|---:|---:|---:|---|
| **`genui` 400 chars/s (30 nodes)** | 300 | **13.6%** (41) | **15.3%** (46) | 9.00 / 19.45 / 32.22 | **1.24 / 3.76 / 8.08** | 4.88 / 8.56 | UI p50 < 5.0, p99 < 14.0 (**met**) |
| `markdown` 400 chars/s (control) | 322 | 77.0% (248) | 41.9% (135) | 15.52 / 24.39 / 30.47 | 5.70 / 13.36 / 18.77 | 6.43 / 7.97 | Reference control |
| **`genui_interact` (30 nodes, 16 ms)** | 162 | 24.7% (40) | 60.7% (98) | 18.19 / 23.59 / 28.39 | **1.74** / 4.91 / **9.22** | 5.97 / 10.23 | UI p50 < 2.0 (**met**), p99 < 6.0 (see note) |

### On-device JSONL parse cost (80-node / 89-line spec, 5 × 200 iterations)

| Metric | Median of 5 runs | Min–Max | Target |
|---|---:|---:|---|
| Per-line p50 | **0.0155 ms** (15.5 µs) | 0.0154–0.0157 ms | — |
| Per-line p90 | **0.0341 ms** | 0.0337–0.0348 ms | — |
| Per-line p99 | **0.0754 ms** | 0.0641–0.0767 ms | < 0.20 ms (**met, 2.65× headroom**) |

## What it says

1. **Streaming a 30-node card fits the UI-thread budget:** 1.24 ms p50 and 8.08 ms p99 (runs 6.76–8.80 ms), against targets of 5.0 and 14.0 ms. Each card line mounts one keyed node and lays out no prose. The `markdown 400` row is a control on the same build and runs, not a like-for-like cost: the GenUI reply is 96% card lines (4,750 of 4,941 characters, 191 of prose), while the control lays out 3,851 characters of prose.
   Whole frames don't fit 120 Hz for either reply:
   - the card stream's total p90 and p99 are 19.45 and 32.22 ms (the control's: 24.39 and 30.47 ms);
   - 13.6% of the card stream's frames miss the 8.33 ms deadline;
   - RenderThread is the larger share while the card streams (4.88 ms p50).
2. **Parser overhead is negligible on-device.** Even at the 80-node cap (`GenUiSpec.MAX_NODES`), per-line `GenUiStreamParser.append` + `crow-schema` validation takes **0.0155 ms** at p50 and **0.0754 ms** at p99.
3. **Local interaction hits the UI p50 budget (1.74 ms vs < 2.0 ms) but misses the p99 budget (9.22 ms vs < 6.0 ms) during simultaneous `Tabs` subtree swaps.** Run 1 landed at 1.55 / 5.72 ms UI (total p50 11.35 ms, 2.0% missed), while runs 2–5 climbed to 1.68–1.92 / 8.59–10.91 ms UI and 5.62–7.83 ms RenderThread under sustained 16 ms ticks that simultaneously sweep `Slider` (`/budget`), animate the `Switch` spring, and swap the `Tabs` body (`StepList` ↔ `KeyValueList`) every 6th tick. Keeping inactive tab subtrees or profiling the RenderThread / tab-swap spikes with Perfetto is the clear follow-up if sub-6 ms p99 on tab switches is needed on mid-range hardware.

## Returning to a card tab (2026-12-12)

Lens now mounts a tab body on first selection and keeps one previous body dormant with Crow's
`TabSetHost`. A return trip reuses the original nodes. The inactive tab contributes no semantics.
The headless test switches by action and back by tap, checks the visible text and compares node
identity. On CrowCheck, Raven's fake `trigger:card` switched Run → Rest → Run with the right text.

[Raw runs](raven-sd695-2026-12-12/stream.jsonl) on Xiaomi 2201116SG, Android 13, 120 Hz,
release R8, speed compiled. Each session used A–C–C–A, two runs per build. A was `f3618e0d`,
C was `8f2f0cc2` including the [tall block experiment](STREAM.md) and text fix. The isolated
stream-md process warmed up at 1500 chars/s, then streamed the 30-node card at 400 chars/s
and ran 60 updates at 16 ms. Medians of run p99s in ms, CPU cooling 2–4 and 3–4 respectively.

| Session | Interaction UI A → C | Interaction total A → C | Card stream total A → C |
|---|---:|---:|---:|
| 1 | 9.94 → 8.35 | 30.72 → 32.05 | 31.36 → 35.95 |
| 2 | 9.94 → 7.38 | 30.94 → 24.32 | 28.06 → 27.89 |

Interaction UI p99 fell in both sessions and still missed 6 ms. The test also moves a slider
and flips a toggle. It cannot isolate tab cost. Neither total p99 improved consistently.
