# Crow framework baseline, December 13, 2026

The starting point for the "Crow performance" plan in [HISTORY.md](../../HISTORY.md). All runs use release R8 builds of `main` `5fbdf1ca` (plus the ROADMAP commit), compiled with `cmd package compile -m speed -f`. The phone is the founder's Xiaomi 2201116SG (Snapdragon 695, Android 13, 120 Hz), plugged in.

MIUI cancels a new package install over USB without a prompt, but it allows updates. Two benchmark apps were therefore built under the package ids already on the phone, for these runs only: E1 as `photon.bench.e1` and the Crow Pokédex as `photon.pokedex`. The code is unchanged.

## Glass (glass-lab, 5 interleaved rounds, 12 swipes each)

Raw: [glass-lab.jsonl](glass-lab.jsonl). Medians across rounds, in ms. The phone went from 32.6 to 35.4 °C during the session, with CPU cooling at level 4 from round 3 on.

| Flavor | Total p50 / p90 / p99 | RenderThread p50 / p90 | GPU p50 / p99 | Janky (>16 ms) |
|---|---|---|---|---|
| Crow | 11.96 / 12.72 / **20.98** | 6.15 / 6.74 | 4.88 / 7.01 | **59** |
| HooshOne | 11.21 / 12.16 / 13.62 | 5.48 / 5.89 | 4.97 / 5.90 | 7 |
| Kyant | 11.80 / 12.83 / 15.73 | 6.64 / 7.19 | 4.38 / 5.83 | 12 |

Crow's median is within 0.8 ms of the others. Its tail is not: p99 is 21 ms against 14–16 ms, and it has 5–8× the janky frames.

## Streaming (stream-md, 5 runs per mode)

Raw: [stream-md.jsonl](stream-md.jsonl). Medians of the per-run values, in ms. The phone was at 36.4 °C at the start.

| Mode | Missed deadline | Total p50 / p99 | UI p50 / p90 / p99 | RenderThread p50 |
|---|---|---|---|---|
| Markdown 400 chars/s | 84% | 16.3 / 31.0 | 6.5 / 12.8 / 18.3 | 6.6 |
| Markdown 1,500 chars/s | 53% | 14.6 / 28.4 | 5.3 / 9.8 / 12.8 | 5.5 |
| Plain text 400 chars/s | 89% | 21.6 / 37.4 | **14.2 / 23.6 / 28.2** | 5.0 |

Markdown's UI thread matches 2026-12-08 ([STREAM.md](../STREAM.md)). Plain text is the slowest case: the single growing `Text` is laid out again on every chunk.

## Creation (E1, 1,000 rows, 3 processes × 25 iterations)

Raw: [e1-create.jsonl](e1-create.jsonl). Medians of the per-process medians, in ms. Only the gap-buffer Compose build was measured (link-table not installed).

| | Build | Measure + layout | Draw recording | Total |
|---|---|---|---|---|
| Crow | 2.9 | **67.6** | 20.4 | **90.9** |
| Crow (compiled) | 4.9 | 72.5 | 21.3 | 99.0 |
| Compose | 154.8 | 300.2 | 58.9 | 514.8 |

Crow takes 0.18× of Compose's time. Measure and layout are 74% of Crow's cost.

## Screen transitions (E1 demo, 10 push/pop cycles of "Open details")

Raw: [transitions.jsonl](transitions.jsonl). `gfxinfo` per run; three animated and three instant runs, interleaved. The phone was at 37.3 °C.

| | Frames | Janky | Slow UI-thread frames | p50 / p90 / p99 |
|---|---|---|---|---|
| Animated | 1,977–1,985 | 293–458 | **115–181** | 13 / 18–19 / 23–25 |
| Instant | 1,195–1,209 | 15–71 | 11–14 | 11 / 14–16 / 18–20 |

On 2026-11-21 ([TRANSITIONS.md](../TRANSITIONS.md)), animated runs had about as many slow UI-thread frames as instant ones. Now the slide frames themselves cost UI-thread time. The demo screen has grown since then, so this is not yet a clean regression claim, but it is the first thing to trace.

## Pokédex: not measured yet

A slow warm pass with screenshots showed the Compose app loading no artwork at all and the Views app missing a few. The founder's connection was poor, and Crow loaded every image. A card without its image is cheaper to draw, so a run in that state is unfair and was stopped. Google's own Pokédex benchmark target (`androidx.compose.integration.hero.pokedex.macrobenchmark.target`, 19.7 MB, 177 bundled PNGs, no PokeAPI or GitHub image URLs in its dex) runs on bundled data for this reason.
