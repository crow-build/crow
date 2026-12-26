# Everything again on the phone (SD695, 2026-12-26)

The published comparisons with Compose and Views were from November and predated the node-memory, mount-cost and text shaping work. This session repeats them on one build.

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in, thermal status 0.
**Builds:** Crow `main` `16b87bc4`. Release, R8, AOT-compiled with `cmd package compile -m speed -f`, except the Showcase stack, which is a debug build as before.
**Package ids:** MIUI refuses new packages over USB, so E1 ran as `photon.bench.e1` and the Crow Pokédex as `photon.pokedex`, ids already on the phone. Only the id differs.

## E1: 1,000 rows, not lazy

[create](e1-create.jsonl), [update](e1-update.jsonl). Medians of three processes, 32.9–34.8 °C. The two Compose builds and Crow alternated.

| ms | Crow (compiled) | Compose (gap) | Compose (link table) | Best Compose / Crow |
|---|---|---|---|---|
| Create, total | **23.7** | 350.0 | 339.8 | 14.4× |
| Build | 2.3 | 104.1 | 99.1 | |
| Measure + layout | 20.6 | 196.4 | 194.3 | |
| Draw recording | 0.7 | 46.1 | 46.7 | |
| Update 1 row (UI thread) | **1.32** | 53.8 | 58.8 | 40.7× |
| Update every 10th row (UI thread) | **16.2** | 68.2 | 65.0 | 4.0× |
| Java / native heap | **1.3 / 0.04 MB** | 20.2 / 1.9 MB | 20.2 / 1.9 MB | 16× / 45× |
| Iterations with a GC | 0 / 75 | 75 / 75 | 75 / 75 | |

Crow's draw recording is small because, since `ce488449` (2026-12-13), it doesn't record chunks of a scroll column that are off screen. Compose records all 1,000 rows. That is a real saving for a mount, but the rows still have to be recorded when they scroll in.

## E1: the same rows in a lazy list

[lazy-update](e1-lazy-update.jsonl). New. Each framework's lazy column, updating rows that are on screen. Most apps look like this, so read it before the 40× above.

| UI thread, ms | Crow (compiled) | Compose (gap) | Compose (link table) | Best Compose / Crow |
|---|---|---|---|---|
| Update 1 visible row | **1.40** | 2.15 | 2.03 | 1.4× |
| Update 10 visible rows | **6.1** | 15.8 | 15.9 | 2.6× |

## "Every 10th row" is not a regression

It took 8.9 ms on 2026-12-19 and 16.2 ms here. The 2026-12-19 build (`8789db83`) and today's, alternated old–new–new–old at 34.9–35.0 °C with two runs each time ([raw](e1-update-vs-dec19.jsonl)):

| Build | Every 10th row, four runs (ms) | One row, four runs (ms) |
|---|---|---|
| 2026-12-19 | 15.0, 15.6, 16.0, 16.0 | 0.97, 1.21, 1.23, 1.37 |
| today | 15.2, 16.1, 16.7, 18.2 | 1.23, 1.28, 1.38, 1.45 |

The old build is as slow as the new one today, so the phone's state changed, not Crow. The ranges overlap; four runs can't rule out a difference of a few percent. Compare numbers within a session, never across sessions.

## Pokédex, offline data

**Replaced by [a corrected session](../pokedex-sd695-2026-12-26/README.md) the same day.** Here Crow's cards had no shadow, Crow didn't draw edge to edge, and the apps' themes could differ.

[Raw](pokedex.jsonl). Same apps, mock server and launch extras as [2026-12-13](../pokedex-offline-sd695-2026-12-13/README.md). Three rounds in rotated order; before each app the script waited for 36.0 °C, and every scroll run was at 35.8–36.1 °C. Medians of 15 cold starts and 9 scroll runs per app.

| | Views | Compose | Crow |
|---|---|---|---|
| Cold start (TTID) | 362 ms | 388 ms | **342 ms** |
| Frame time p50 / p90 / p99 | 9 / 12 / 17 ms | **7 / 9 / 11 ms** | 9 / 11 / 12 ms |
| Janky frames, per-run median | 0.74% | **0.10%** | 0.20% |
| Memory after scrolling (PSS, decimal MB) | 149.1 | 182.0 | **113.6** |

- Crow starts 12% faster than Compose and uses 38% less memory.
- **Compose scrolls slightly smoother here.** Its frames are 1–2 ms shorter and it has 2 janky frames per run against Crow's 4, of about 2,000. The November result, where Crow led on frame times, used the older skydoves Compose app with network images; it doesn't hold on this one.
- Google's Compose app draws its cards on a plain dark background. Views and Crow tint each card from its artwork.
- Cold starts overlap: 306–435 ms for Crow, 359–449 ms for Compose.

## Glass (glass-lab)

[Raw](glass-lab.jsonl). Five interleaved rounds of 12 swipes, 36.1–36.9 °C. Medians of the per-run values, in ms.

| | Total p50 / p90 / p99 | RenderThread p50 | GPU p50 / p99 | Frames over 16 ms, per run |
|---|---|---|---|---|
| Crow | 11.7 / 13.0 / **22.4** | **4.8** | 5.7 / 7.8 | 12, 101, 119, 230, 320 |
| HooshOne | **11.4** / 12.3 / 14.3 | 5.4 | 5.1 / 6.6 | 3, 4, 7, 16, 24 |
| Kyant | 11.6 / 12.7 / 14.9 | 6.3 | 4.5 / 6.3 | 3, 4, 8, 8, 138 |

The medians are level. The tail is not: Crow's p99 is about 8 ms longer and four of its five runs have over 100 slow frames. This is the open glass item in the roadmap, and it has not improved since 2026-12-13.

## Streaming (stream-md, Crow only)

[Raw](stream-md.jsonl). Five runs per mode from 36.0 °C. Medians of the per-run values, in ms.

| Mode | Missed deadline | Total p50 / p99 | UI thread p50 / p90 / p99 |
|---|---|---|---|
| Markdown, 400 chars/s | 70% | 15.2 / 27.8 | 5.6 / 11.9 / 16.6 |
| Markdown, 1,500 chars/s | 50% | 13.5 / 24.9 | 4.6 / 8.6 / 12.6 |
| Plain text, 400 chars/s | 51% | 12.4 / 17.5 | **3.8 / 5.2 / 6.5** |

Plain text took 14.2 / 23.6 / 28.2 ms of UI thread in the [2026-12-13 baseline](../baseline-sd695-2026-12-13/README.md), before append-only layout. Markdown is about where it was. Run 1 was far faster than the rest in every mode (15% missed against 63–78% for markdown at 400), so the phone's state matters here too.

## Screen transitions (E1 demo, Crow only)

[Raw](transitions.jsonl). `transitions-ab.sh`, three animated and three instant runs of 10 push/pop cycles.

| | Frames | Janky | Slow UI-thread frames | p50 / p90 / p99 |
|---|---|---|---|---|
| Animated | 1,587–1,589 | 79, 80, 179 | 22, 27, 39 | 11–12 / 16–17 / 21–22 ms |
| Instant | 20 | 17–19 | 17–18 | 16–17 / 18–21 / 20–22 ms |

The same as [2026-12-17](../transitions-sd695-2026-12-17/README.md) after mount priming.

## Showcase 3D stack (debug build, Crow only)

[Raw](stack.jsonl). Three blocks of four pushes and four drags, 35.7–35.8 °C, with the [2026-12-12](../STACK-MOTION.md) method.

| | Frames | Total p50 / p95 | Late frames | Late on 2026-12-12 |
|---|---|---|---|---|
| Push | 818 | 19.8 / 47.1 ms | 43.5% | 82.4% |
| Drag back | 1,316 | 17.0 / 31.5 ms | 27.7% | 36.5% |

Different sessions, so the change since 2026-12-12 is only indicative.
