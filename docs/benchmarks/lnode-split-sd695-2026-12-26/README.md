# Splitting `LNode`, before and after (SD695, 2026-12-26 and 27)

`LNode.kt` went from 6,587 lines to about 2,400, with one file per pass (`4f7302ae`). The passes became extension functions, so the question was whether that costs anything. **No slowdown found.**

**Device:** Xiaomi 2201116SG (Snapdragon 695, Android 13), 120 Hz, plugged in, 28–34 °C. **Builds:** before `609f9b0d`, after `4f7302ae`; release, R8, `cmd package compile -m speed -f`, reinstalled before every run.

## Pokédex scrolling

12 flings per run, about 2,000 frames, light theme, same mock server.

| Session | Runs | Mean frame, before | Mean frame, after |
|---|---|---|---|
| 1, fixed order ([raw](pokedex-light.jsonl)) | 4 + 4 | 7.5–8.6 ms | 9.2–10.2 ms |
| 2, fixed order, with a Perfetto trace ([raw](pokedex-traced.jsonl)) | 5 + 5 | 9.1–12.6 ms, median 9.6 | 10.6–12.5 ms, median 10.9 |
| 3, 12 pairs in random order ([raw](pokedex-random-2026-12-27.jsonl)) | 12 + 12 | 7.8–11.1 ms, median 9.1 | 8.1–12.6 ms, median 9.0 |

The first two sessions favoured the old code, so session 3 was run to check that. It has the most runs, random order, and swipes timed on the phone. The mean difference between pairs is 0.05 ms (sign-flip permutation test, p = 0.93), and the new code was slower in 5 pairs of 12. The computer was running the test suite during session 3, which only serves the mock data. Pooling all three sessions would still lean towards the old code.

CPU time per frame in session 2 ([raw](pokedex-cpu.csv)), average of five runs: main thread 1.11 ms before and 1.09 after, RenderThread 2.21 and 2.21.

### Why frame times vary so much between runs

In the traces of session 2, frames fall into two groups. In one, `dequeueBuffer` returns at once and the RenderThread needs about 2 ms. In the other it blocks for 5–8 ms, because the display still holds every buffer. The second state starts after a late frame, lasts for 20–270 frames, and ends when a frame is skipped or the screen rests. The share of frames spent waiting was 13–58% per run, and it follows the run's mean frame time: 13% at 9.1 ms, 56–58% at 12.5–12.6 ms. Compose does the same: 0% and 31% in two traces from [the day before](../pokedex-sd695-2026-12-26/README.md).

So a run's frame time mostly says how long it spent queued behind the display, not how much work the app did.

## E1, 1,000 rows

| | Before | After |
|---|---|---|
| Create, total, three runs ([raw](e1-create.jsonl)) | 24.8, 23.9, 23.7 ms | 23.2, 23.7, 23.2 ms |
| Update every 10th row, seven runs each ([raw](e1-update.jsonl)) | 8.9, 8.5, 16.3, 14.1, 12.2, 14.3, 15.3 ms | 16.3, 18.0, 17.1, 17.0, 12.2, 15.2, 11.5 ms |
| Lazy, ten rows, three runs each ([raw](e1-lazy-update.jsonl)) | 2.7, 5.9, 2.5 ms | 6.0, 2.6, 6.0 ms |
| Instructions during the update run ([raw](e1-instructions.txt)) | 865.8, 871.7, 871.6 M | 874.6, 873.8 M |

The update times jump by a factor of two for the same APK, so they can't settle a small difference. The instruction count can, because it doesn't depend on clock speed: 0.5% more after the split.

The bytecode has the same calls apart from generated accessors, and the R8 output has 155,371 instructions before and 155,429 after.
