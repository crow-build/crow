# Showcase and Raven scrolling, December 11, 2026

On a Xiaomi 2201116SG (Snapdragon 695, Android 13, 1080 × 2400, 120 Hz), Showcase's median frame took 38% less time. Raven's median stayed close to baseline. The largest change was in a specific Raven operation, checking a read receipt near the end of a long chat.

## Scrolling

Gradle debug APKs, isolated package suffix `.crowperf`, baseline `753f0d59`, candidate `530f68e7`. Both builds used vector fallback icons. Each cell gives baseline → candidate for eight recorded round trips per build per screen. Each screen links to the raw frame timestamps.

| Screen | Frames | Median draw (ms) | Median total (ms) | p95 total (ms) | Late / valid deadlines |
| --- | ---: | ---: | ---: | ---: | ---: |
| [Showcase Explore](scroll-showcase-sd695-2026-12-11.jsonl) | 948 → 943 | 3.970 → 1.341 | 22.078 → 13.746 | 25.500 → 24.544 | 64/286 → 58/652 |
| [Raven, one long reply](scroll-raven-sd695-2026-12-11.jsonl) | 944 → 943 | 1.493 → 1.609 | 13.386 → 13.224 | 21.682 → 17.928 | 18/870 → 27/920 |
| [Raven, eight more short turns](scroll-raven-multi-sd695-2026-12-11.jsonl) | 944 → 944 | 1.532 → 1.530 | 14.114 → 13.695 | 21.157 → 21.893 | 14/778 → 24/832 |

Crow now keeps a hardware display list for each mounted lazy item. The list replays unchanged rows at their new positions. This trades a RenderNode per mounted wrapper for fewer recordings. In the hardware recording test, 20 one-pixel scrolls previously recorded three rows 21, 21 and 20 times. Each now records once, and a subsequent color change records just its row again. Software rendering and Android versions below API 29 still draw inline.

The clearest gain is in the gallery. Raven's single-reply median draw time rose by 0.116 ms, and the multi-turn p95 total rose by 0.736 ms. The two chat cases do not establish a consistent improvement in drawing time. This test covers settled scrolling, excludes model latency and startup, and does not establish a 100× app-wide speedup. Thermal state and CPU/GPU clocks were uncontrolled. Release builds and other devices may differ.

For each screen we used four blocks in baseline, candidate, candidate, baseline order. Each block starts with a fresh app launch and one warm-up round trip, followed by four recorded round trips. Each trip swipes 870 px over 680 ms, waits 550 ms and reverses the gesture with the same wait. Raven starts at the bottom and Showcase at the top. The collector resets Android's gfxinfo counters before each measured trip and checks the foreground package before each swipe. Android keeps a bounded frame history, so the table describes the retained frames. One screenshot was taken during the third multi-turn block.

The JSONL files retain the five relevant raw `dumpsys gfxinfo ... framestats` timestamps in ns. We pool completed, unflagged frames, compute draw as `SyncQueued - DrawStart`, total as `FrameCompleted - IntendedVsync`, and count frames completing after Android's `FrameDeadline`. The deadline can span more than one refresh interval. Some deadlines are negative Android sentinel values. Only deadlines later than the intended vsync and below 2⁶² ns enter the last column. The other columns use all completed samples. Coverage varies widely, especially for Showcase, so this subset cannot establish an overall jank rate. Among frames with usable deadlines, Raven missed slightly more often in both cases. The p95 uses inclusive linear interpolation.

A [separate collector check](collector-check-sd695-2026-12-11.jsonl) used four multi-turn round trips per block to validate the final script. Block 5 continued the running baseline. Block 6 relaunched the candidate and block 7 continued it. The median total was 12.17, 16.39 and 13.19 ms respectively. The different launch conditions show why the table uses the matched four-block sequence. Keep these validation runs separate when summarizing.

## Release check on the founder's phone, December 12, 2026

The numbers above come from debug builds. Claude repeated the Raven checks on release builds (R8, `compile -m speed`, debug-key signed, same package so the founder's real chat stays) of `main` `753f0d59` against this branch with all its commits, on the same phone at 120 Hz. The phone was charging and fully throttled (CPU cooling level 3–4, battery 35–38 °C) throughout, which raised every frame time well above the 12-10 numbers in [GLASS.md](GLASS.md).

| Check | main | this branch |
| --- | --- | --- |
| Chat scroll, 16 slow swipes, A/B in A-B order, 5 rounds: p50 / p99 (ms) | 13–15 / 21–46 | 13–15 / 22–24 |
| Same, in A-B-B-A order, 4 rounds: janky frames | 35–46% | 45–55% |
| Perfetto, `DrawFrames` p50 (ms), two sessions | 12.51, 12.67 | 12.73, 13.06, 11.76, 12.23 |
| Streaming Markdown at 400 chars/s, UI p50 (ms), 4 warm runs | 3.2–5.2 | 4.3–5.4 |
| Streaming at 1,500 chars/s, UI p50 (ms) | 4.1–5.4 | 5.0–5.3 |

Raven's chat scroll and streaming show no change either way: the spread between sessions on a hot phone (one build's `DrawFrames` p50 moved from 13.06 to 11.76 ms) is larger than any difference between the builds. Taking out the per-row display lists (`lazyItemWrapper`) made no difference to Raven either (12.53 and 12.58 ms against the branch's 11.76 and 12.23 in the same session), so they are kept for Showcase's gain. Raven's scroll is bound by the RenderThread (layer rendering 6.8–7.7 ms a frame, 52 GPU ops tasks), which this branch does not change. Raw data: [raven-release-sd695-2026-12-12/](raven-release-sd695-2026-12-12/) (`scroll-ab.jsonl` and `scroll-abba.jsonl` from [ab.sh](raven-scroll-phone-sd695-2026-12-10/ab.sh), `traces.jsonl` from [trace.sh](raven-scroll-phone-sd695-2026-12-10/trace.sh) and [summarize-trace.py](raven-scroll-phone-sd695-2026-12-10/summarize-trace.py), `stream-ab.jsonl` from [measure-ab.sh](../../benchmarks/stream-md/measure-ab.sh)).

## Raven receipt lookup

The conversation already has the live row index. Checking the following reply directly avoids searching from the first message by ID for every visible user row. The ID-based entry point remains available to callers without an index.

[Raw measurements](raven-receipts-sd695-2026-12-11.jsonl) compare both methods in the same Raven debug APK on the same phone. The instrumentation uses an in-memory conversation with alternating user and completed assistant messages. Each batch rotates through the last eight user rows and verifies every result. Each path gets four warm-up batches and ten timed batches per size, alternating which goes first. The table compares median nanoseconds per batch divided by equal call counts, converted to microseconds. The ratio applies only to this lookup. It excludes list construction, layout, drawing and network work.

| Messages | Calls per batch | By ID (µs) | By index (µs) | Ratio |
| ---: | ---: | ---: | ---: | ---: |
| 100 | 1,000 | 20.347 | 1.954 | 10.4× |
| 1,000 | 100 | 198.057 | 1.112 | 178.1× |
| 10,000 | 64 | 2,052.189 | 1.167 | 1,757.9× |

## Reproduce

Use [the benchmark tools](../../benchmarks/app-scroll/) from this revision. Run the following from the repository root with `ANDROID_SERIAL` set to a dedicated test phone. For baseline builds use the absolute path of this revision's init script. Keep the two sets of APKs separate. The init script adds an application ID suffix only to the two debug apps.

```sh
gradle -I benchmarks/app-scroll/isolated.gradle :apps:raven:assembleDebug :apps:showcase:assembleDebug
adb -s "$ANDROID_SERIAL" install -r apps/showcase/build/outputs/apk/debug/showcase-debug.apk
adb -s "$ANDROID_SERIAL" shell am start -W -n crow.showcase.crowperf/crow.showcase.CrowMainActivity
python3 benchmarks/app-scroll/measure.py "$ANDROID_SERIAL" showcase after 2 > showcase-after-2.jsonl
```

For each block, install the appropriate APK with `-r`, open it, let the screen settle and supply the corresponding screen name, version (`before` or `after`) and block number. The swipe coordinates assume the phone dimensions above.

For Raven, start with a fresh benchmark install. Use its offline debug link once, dismiss the notification prompt and wait until the reply finishes. On later launches omit the action and URI to reopen the same chat. For `raven-multi`, first append eight short turns with the same link, replacing `trigger:long` with `Offline+example+1` through `Offline+example+8`, allowing each to finish.

```sh
adb -s "$ANDROID_SERIAL" install -r apps/raven/build/outputs/apk/debug/raven-debug.apk
adb -s "$ANDROID_SERIAL" shell "am start -W -n build.crow.raven.crowperf/crow.raven.CrowMainActivity -a android.intent.action.VIEW -d 'raven-debug://run?backend=fake&prompt=trigger:long'"
python3 benchmarks/app-scroll/measure.py "$ANDROID_SERIAL" raven before 1 > raven-before-1.jsonl
```

For the receipt test, opt into the instrumentation with `-Preceipts`. The normal app build excludes the benchmark sources and manifest.

```sh
gradle -I benchmarks/app-scroll/isolated.gradle -Preceipts :apps:raven:assembleDebug
adb -s "$ANDROID_SERIAL" install -r apps/raven/build/outputs/apk/debug/raven-debug.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w build.crow.raven.crowperf/crow.raven.ReceiptBenchmark | sed -n 's/^INSTRUMENTATION_STATUS: sample=//p' > receipts.jsonl
python3 benchmarks/app-scroll/summarize.py docs/benchmarks/scroll-*-sd695-2026-12-11.jsonl docs/benchmarks/raven-receipts-sd695-2026-12-11.jsonl
```

## Regression checks for Showcase and Raven

Collect fresh matched blocks with the same phone, refresh mode, fonts, app state and build
settings on both revisions. Use the scrolling protocol above and the separate
[stack protocol](STACK-MOTION.md). Include every scenario you want checked in one invocation.
The following command replays historical data to verify the tool. The files cover different
revision pairs, so they do not form a single baseline for a new build.

```sh
python3 -B -m unittest discover -s benchmarks/app-scroll
python3 benchmarks/app-scroll/compare.py --tolerance 10 \
  docs/benchmarks/scroll-*-sd695-2026-12-11.jsonl \
  docs/benchmarks/stack-sd695-2026-12-12.jsonl
```

For each supplied scenario the checker pools total frame times and exits 1 when either
the median or p95 rises more than the chosen percentage (default 10%). This is a review
threshold. Repeat a flagged comparison to check for thermal or background load effects.
Exit 2 indicates unusable input, including duplicate runs, incomplete four-run blocks,
unequal block counts or different device models or build types. The collector does not
record refresh mode or identify individual phones of the same model.

The 60, 90 and 120 Hz columns count samples whose time from intended vsync to completion
fits one refresh interval. Android can pipeline frames, so this measures latency and cannot
establish sustained display FPS. Use `summarize.py` for Android-reported deadline misses.
