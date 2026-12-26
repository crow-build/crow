# Showcase 3D Stack on December 12, 2026

**Latest numbers: [2026-12-26](phone-sd695-2026-12-26/README.md)**, every phone benchmark repeated on one build. This page keeps the method and the history.

On a Xiaomi 2201116SG (Snapdragon 695, Android 13, 1080 × 2400), the median frame took 32% less time during a push and 47% less during drag-back. Pushes still missed 82% of Android's reported frame deadlines. The data covers one screen on one phone.

## Matched comparison

The [raw frame timestamps](stack-sd695-2026-12-12.jsonl) compare Showcase debug builds from `34f7f757` and `1074f677`. Both used the isolated `.crowperf` package and the same subsetted symbol font. Each build ran eight recorded pushes and eight recorded downward swipes. Times are milliseconds, pooled across retained frames.

| Action | Build | Frames | Median draw | Median total | p95 total | Late frames |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Push | Before | 404 | 2.641 | 37.727 | 60.056 | 404 (100%) |
| Push | After | 523 | 2.290 | 25.530 | 45.617 | 431 (82.4%) |
| Drag back | Before | 683 | 2.051 | 35.151 | 54.390 | 682 (99.9%) |
| Drag back | After | 892 | 1.760 | 18.785 | 32.299 | 326 (36.5%) |

Crow now applies each gesture pose once and honors the pose's compositing strategy. Rounded stacked cards request a GPU buffer between stack positions and release it at rest. Each cached layer costs roughly width × height × 4 bytes while active. A change inside the card can require another rendering pass. This comparison includes the shared motion driver changes and cannot attribute the gain to any one change. It does not measure Raven, content resizing or release APKs.

## Method

We reinstalled and cold-launched each block in candidate, baseline, baseline, candidate order. Blocks 2–5 contain the matched comparison. An earlier pilot used fallback icons and was excluded. Each block started on the 3D Stack tab at depth three. After a warm-up round trip the [collector](../../benchmarks/app-scroll/measure.py) repeated the following sequence four times.

1. Tap Push Card at (310, 2055), wait one second and collect frames.
2. Drag from (530, 610) to (530, 1820) over 520 ms, wait one second and collect frames.

The collector verifies focus before each action and resets Android's gfxinfo history between actions. It records unflagged completed frames from a bounded history. One drag returned 120 frames and may have lost early frames. Temperature and clocks were uncontrolled. Frame counts can differ because the animations advance in elapsed time.

The [summarizer](../../benchmarks/app-scroll/summarize.py) uses SyncQueued minus DrawStart for draw time and FrameCompleted minus IntendedVsync for total time. The p95 uses inclusive linear interpolation. Late frames completed after FrameDeadline. All retained samples here had usable deadlines.

## Reproduction

Build each revision with the same fonts and the isolated Gradle init script from the benchmark checkout. Launch the isolated app and open the 3D Stack tab before each collector run. Use the version and block number for that run. The commands below show the first candidate block and the summary across the four saved blocks.

```sh
gradle -I benchmarks/app-scroll/isolated.gradle :apps:showcase:assembleDebug
adb -s "$SERIAL" install -r apps/showcase/build/outputs/apk/debug/showcase-debug.apk
adb -s "$SERIAL" shell am start -W -n crow.showcase.crowperf/crow.showcase.CrowMainActivity
# Open the 3D Stack tab and confirm depth 3.
python3 benchmarks/app-scroll/measure.py "$SERIAL" stack after 2 > /tmp/stack-after2.jsonl
python3 benchmarks/app-scroll/summarize.py docs/benchmarks/stack-sd695-2026-12-12.jsonl
```
