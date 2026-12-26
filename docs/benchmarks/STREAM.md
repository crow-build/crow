# Streaming Markdown on a Real Phone

**Latest numbers: [2026-12-26](phone-sd695-2026-12-26/README.md)**, every phone benchmark repeated on one build. This page keeps the method and the history.

**Status:** baseline and one fix measured, 2026-12-06, on a Snapdragon 695 phone. · **Harness:** [benchmarks/stream-md](../../benchmarks/stream-md/) · **Raw:** [baseline](stream-md-phone-sd695-2026-12-06.jsonl), [after the code typeface fix](stream-md-phone-sd695-2026-12-06-code-typeface.jsonl)

## What it measures

How smoothly a long agent reply streams into a Raven-style chat: a Lens dark `LazyColumn` (`stickToBottom`) with a short history and one `AgentMessage` whose body is `AgentMarkdown`. The reply is 3,851 characters with headings, lists, a quote, a table and code fences. A `Handler` on the main thread appends a fixed chunk every tick, then posts the next tick, so when the UI can't keep up the stream also takes longer than its nominal time. `FrameMetricsRecorder` logs every frame (total, UI thread, RenderThread, missed deadline).

Three modes, each run 5 times, interleaved, from a cold `am start`:

- **markdown 400:** 400 chars/s in 32 ms bursts (12 chars), a typical model.
- **markdown 1500:** 1,500 chars/s in 16 ms bursts (24 chars), a fast model.
- **plain 400:** the same reply as one plain `Text`, 400 chars/s. This separates the list and text cost from markdown's.

Device: Xiaomi `2201116SG` (Snapdragon 695, Android 13 / API 33), display at 60 Hz (16.7 ms budget; the phone was set to 60 Hz, see [At 120 Hz](#at-120-hz-2026-12-07)), plugged in. A `release` R8 build of main `8f7a5fee` (APK 317 KB), `cmd package compile -m speed`.

## Baseline (median of 5 runs)

| Mode | Frames | Missed deadline | Total p50 / p90 / p99 (ms) | UI thread p50 / p90 / p99 (ms) | RenderThread p50 / p90 (ms) | Stream time vs nominal |
|---|---:|---:|---:|---:|---:|---:|
| markdown 400 | 321 | 77.6% | 25.3 / 52.4 / 74.0 | 10.3 / 38.2 / 58.3 | 9.8 / 13.4 | 12.6 s vs 9.6 s |
| markdown 1500 | 161 | 42.9% | 26.1 / 58.3 / 83.4 | 11.3 / 43.1 / 67.7 | 8.4 / 13.2 | 5.5 s vs 2.6 s |
| plain 400 | 322 | 77.0% | 25.1 / 36.0 / 48.0 | 16.2 / 26.6 / 37.7 | 5.5 / 8.2 | 11.5 s vs 9.6 s |

## What it says

Streaming is not smooth on this phone. Most frames miss the 60 Hz deadline in every mode, and at 1,500 chars/s the stream takes twice its nominal time because the main thread can't keep up.

- **Markdown's median frame is cheap, its tail is not.** UI-thread p50 is about 10 ms, but p90 is about 40 ms and p99 about 60 ms. A few chunks cost a lot: the ones that grow a long block (a code fence, the table, a long paragraph), because the block at the tail lays out its whole text again on every chunk. Finished blocks are cached and don't rebuild (checked headlessly).
- **Plain text is worse at the median and better in the tail.** One growing 3.8k-character `Text` re-lays out everything on each chunk (UI p50 16 ms), but it never builds new nodes, so its tail is shorter.
- **RenderThread is not the problem here:** 8–10 ms median for markdown, 5–6 ms for plain text.

## Profile: a typeface per syntax token

`simpleperf` on the phone (markdown at 400 chars/s, release build with `-PstreamProfile`) put 59% of the main thread in text measure and 40% inside `SpanTypefaceMetricSpan`, 30% of it in MIUI's `Paint.setTypeface` hook. Every syntax-highlighted token carried `monospace = true`, and the whole code text had a monospace span on top. Text layout applies a metric span to every styled run on every measure and draw, so each run set the paint's typeface again.

The fix: `TextStyle.monospace` sets the typeface once on the base paint; markdown's code style uses it (and forces it when a design system's code style doesn't); syntax spans carry only color (comments keep italic); and a typeface span that changes nothing, such as inline code inside code, leaves the paint alone.

## After the fix (median of 5 runs)

Same phone, same harness, release build of `agent/stream-perf` (APK 317 KB).

| Mode | Frames | Missed deadline | Total p50 / p90 / p99 (ms) | UI thread p50 / p90 / p99 (ms) | RenderThread p50 / p90 (ms) | Stream time vs nominal |
|---|---:|---:|---:|---:|---:|---:|
| markdown 400 | 321 | 44.9% (was 77.6%) | 17.1 / 29.7 / 41.7 | 5.7 / 16.8 / 26.8 | 6.0 / 12.3 | 11.0 s vs 9.6 s |
| markdown 1500 | 161 | 11.2% (was 42.9%) | 16.1 / 28.6 / 40.6 | 5.8 / 15.7 / 29.3 | 5.9 / 8.0 | 3.6 s vs 2.6 s |
| plain 400 | 322 | 74.2% (was 77.0%) | 26.0 / 35.3 / 46.8 | 17.6 / 25.9 / 36.5 | 5.4 / 8.0 | 11.3 s vs 9.6 s |

The phone ran faster in runs 4 and 5 for every mode, the plain-text control included (its missed deadlines fell from ~79% to ~25%), so read the medians with that in mind. The plain-text mode doesn't touch the changed code, and comparing each markdown mode with plain text in the same run cancels the drift:

| UI thread vs plain text, same run (median, range) | Baseline | After |
|---|---:|---:|
| markdown 400, p90 | 1.48× (1.22–1.66) | 0.86× (0.65–0.95) |
| markdown 1500, p90 | 1.63× (1.36–1.94) | 0.61× (0.58–0.79) |
| markdown 400, p99 | 1.57× (1.32–1.60) | 0.93× (0.67–1.35) |

Markdown went from about 1.5× plain text's tail to below it.

## At 120 Hz (2026-12-07)

The phone's display had been set to 60 Hz in MIUI, so every run above has a 16.7 ms budget. The founder switched it to 120 Hz (8.3 ms). Same harness, release build of main `2e65e854`, 3 runs: [120 Hz](stream-md-phone-sd695-2026-12-07-120hz.jsonl) (and the [same build at 60 Hz](stream-md-phone-sd695-2026-12-07-60hz.jsonl) the same evening).

| Mode | Frames | Missed deadline | Total p50 / p90 / p99 (ms) | UI thread p50 / p90 / p99 (ms) | RenderThread p50 / p90 (ms) |
|---|---:|---:|---:|---:|---:|
| markdown 400 | 321 | 89% | 19.5 / 31.4 / 43.3 | 7.9 / 19.4 / 27.9 | 8.1 / 11.9 |
| markdown 1500 | 161 | 60% | 16.3 / 24.9 / 33.2 | 6.0 / 12.3 / 22.9 | 6.1 / 9.9 |
| plain 400 | 322 | 91% | 22.1 / 30.2 / 36.5 | 14.7 / 23.1 / 28.4 | 5.2 / 7.3 |

At 120 Hz the UI thread and the RenderThread each take about the whole 8.3 ms budget for markdown, so both have to roughly halve. Run-to-run noise is large on this phone (missed frames at 400 chars/s varied by about ±40 of 321 within one build), so compare medians of several runs only.

**Tried and not merged: lay out only the tail of a growing paragraph** (`agent/stream-tail`: finished lines frozen into cached layout chunks inside `TextNode`, plus chunks coalesced per frame on `Motion.clock`). Plain text got faster (UI p50 14.7 → 10.0 ms, p90 23.1 → 14.7 ms) but markdown didn't (UI p50 7.9 → 8.7 ms, slower in all 3 runs; missed 89% → 86%) ([data](stream-md-phone-sd695-2026-12-07-120hz-tail-layout.jsonl)). Markdown's tail paragraphs are short, so re-laying them out isn't where its time goes.

**Where markdown's UI time goes** (simpleperf, markdown 400, compiled with `speed`): re-parsing the streaming tail (`IncrementalMarkdownParser.reparseStreaming`, ~12%), rebuilding the whole paragraph's `Spanned` on every chunk (`AnnotatedText.toSpanned` → `SpannableStringBuilder.setSpan`, ~11%), and garbage collection (`HeapTaskDaemon`, a quarter of the process's samples). The RenderThread half is the next suspect: Lens glass chrome re-blurs the moving list under it every frame ([GLASS.md](GLASS.md)).

**After eliminating redundant text shaping, per-chunk `Spanned` rebuilds, and MIUI `Paint.checkMiuiFont` calls on code blocks (`agent/stream-alloc`, 2026-12-08):** same Snapdragon 695 phone at 120 Hz, `release` R8 build compiled with `speed`, 5 runs each: round 1 ([`stream-alloc`](stream-md-phone-sd695-2026-12-08-120hz-stream-alloc.jsonl)) and round 2 ([`direct-code-draw`](stream-md-phone-sd695-2026-12-08-120hz-direct-code-draw.jsonl)).
- **Round 1:** skip `Layout.getDesiredWidth()` on LTR `ALIGN_NORMAL` unwrapped text (`UNWRAPPED_LAYOUT_WIDTH`), skip doomed `MeasuredText`/`BoringLayout.isBoring()` shaping on multi-line text, skip `Layout.getLineWidth()` on exact-width soft-wrapped text, attach `lineHeightSpan` directly on node-owned `Spannable`s, update live `AnnotatedText` `SpannableStringBuilder` in place via `IncrementalSpannedBinder` (and pass raw `String` when `spanStyles` is empty), and reuse `activeText` when `commitDelta == 0`.
- **Round 2 (from real-phone `simpleperf` showing 18.1% UI thread in MIUI's `Paint.checkMiuiFont` via `TextPaint.set` on every `ForegroundColorSpan`):** measure non-`MetricAffectingSpan` LTR line widths directly with `style.paint.measureText`, draw start-aligned LTR monospace color-only `Spanned` runs directly with `Canvas.drawText` (zero `TextLine` / `TextPaint.set` / `checkMiuiFont`), and coalesce adjacent same-style syntax tokens across horizontal whitespace in `IncrementalCodeHighlighter`.

| Mode | Frames | Missed deadline | Total p50 / p90 / p99 (ms) | UI thread p50 / p90 / p99 (ms) | RenderThread p50 / p90 (ms) |
|---|---:|---:|---:|---:|---:|
| markdown 400 (round 1) | 321 | 89% | 20.3 / 28.5 / 38.2 | 6.7 / 16.6 / 24.2 | 8.9 / 12.4 |
| markdown 400 (round 2) | 321 | 86% | **18.6 / 26.0 / 31.6** | **6.1 / 13.2 / 18.9** (was 7.9 / 19.4 / 27.9) | 8.7 / 12.2 |
| markdown 1500 (round 1) | 161 | 57% | 15.9 / 23.1 / 32.5 | 5.1 / 11.7 / 18.1 | 6.5 / 9.7 |
| markdown 1500 (round 2) | 161 | 56% | **15.7 / 22.0 / 26.5** | **4.8 / 9.6 / 15.2** (was 6.0 / 12.3 / 22.9) | 7.0 / 9.6 |
| plain 400 (control, round 2) | 322 | 89% | 21.6 / 32.2 / 39.4 | 14.0 / 24.5 / 30.0 (was 14.7 / 23.1 / 28.4) | 5.2 / 7.5 |

UI thread time dropped **21–23% at p50** and **32–33% at p99** on both markdown speeds while the `plain 400` control stayed flat (`markdown 400` p99 fell from 27.9 to 18.9 ms; `markdown 1500` p99 from 22.9 to 15.2 ms). Because `StreamActivity` has no glass chrome and RenderThread still takes **8.7 ms p50 / 12.2 ms p90** on `markdown 400` (vs 5.2 / 7.5 ms on `plain 400`, with 29% in `SkCanvas::drawTextBlob` and 27% in `SkSurface::flushAndSubmit`), RenderThread is now the primary 120 Hz bottleneck.

**After review (Claude, same phone and build, 3 runs, [`stream-alloc-review`](stream-md-phone-sd695-2026-12-08-120hz-stream-alloc-review.jsonl)):** the color runs are now computed once per layout and wide wrapped text no longer clips; medians match round 2: markdown 400 UI 6.3 / 12.7 / 18.6 ms, markdown 1500 UI 5.3 / 9.7 / 15.0 ms, plain 400 UI 14.8 / 24.5 / 29.5 ms. Plain text is now the slowest case on the UI thread: one growing paragraph is laid out again on every chunk.

## RenderThread: cached blocks while streaming (2026-12-08)

**Profile (Perfetto, markdown 400):** the list scrolls under the reply on every frame, so the RenderThread redraws every visible block each frame: all the text ops, rounded rects and code backgrounds, though only the tail changed.

**Change:** `graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }` (new in `crow-ui`, as in Compose) draws a node into its own buffer, which the renderer keeps until the node changes. `StreamingMarkdown` gives each committed block one while the reply streams and turns it back to `Auto` when the reply ends, so a long chat history holds no buffers. The growing tail is never cached.

**Same phone, 120 Hz, interleaved A/B (main `2b475a82` vs this change), median of 5 runs each.** *Cold* starts a fresh process for every stream ([`offscreen-ab-cold`](stream-md-phone-sd695-2026-12-08-120hz-offscreen-ab-cold.jsonl)); *warm* records a second stream in the same process ([`offscreen-ab-warm`](stream-md-phone-sd695-2026-12-08-120hz-offscreen-ab-warm.jsonl)).

| Mode | Janky (>16 ms) | Total p50 / p90 / p99 (ms) | UI thread p50 / p99 (ms) | RenderThread p50 / p90 (ms) |
|---|---:|---:|---:|---:|
| markdown 400, warm, main | 193 | 17.9 / 25.8 / 30.9 | 5.3 / 17.8 | 9.0 / 11.9 |
| markdown 400, warm, cached | **136** | **15.6** / 25.3 / **29.9** | 5.3 / 18.7 | **6.9 / 8.7** |
| markdown 1500, warm, main | 69 | 16.2 / 21.5 / 28.6 | 5.2 / 15.5 | 7.2 / 9.7 |
| markdown 1500, warm, cached | **56** | **14.9** / 21.4 / **27.6** | 5.6 / 15.1 | **6.0 / 7.8** |
| markdown 400, cold, main | 219 | 19.5 / 26.5 / 32.2 | 6.1 / 18.9 | 8.8 / 12.0 |
| markdown 400, cold, cached | **159** | **16.5** / 25.9 / 37.0 | 6.1 / 19.8 | **6.8 / 9.4** |

RenderThread time falls 17–27% and frames over 16 ms by 19–30%; the UI thread is unchanged. Cold, p99 gets worse (32.2 → 37.0 ms at 400, 26.7 → 30.3 at 1500): the trace shows the first code block drawn into a buffer compiling a GPU pipeline (`shader_compile`, ~3 ms) on top of its rounded-rect ops, a 21 ms frame once per process. Every other buffer took 0.2–1.9 ms to fill. Warm, p99 is 3% better.

## What to try next

1. **RenderThread, cold: not a warm-up (checked 2026-12-09).** A second look at the same trace: each `shader_compile` there is a hit in the on-disk shader cache (`cache_hit`), 3–5 ms the first time each kind of op meets an offscreen target, 18.6 ms over the first 3 s. The 21 ms frame spends 3.2 ms on those and the rest filling a 992 × 1033 px buffer for the first time (5.0 ms to record it, 11.2 ms to flush it); a 992 × 529 block took 1.9 + 4.5 ms with no shader work. A warm-up draw would move ~3 ms out of that frame and leave it at ~18 ms, over the 8.3 ms budget either way. What would help is not filling a buffer that tall in one frame (no offscreen buffer for a block taller than about half the viewport, or splitting it), measured against the redraw-every-frame cost that caching removed.
2. **UI tail:** profile the remaining `markdown 400` UI p90 (12.7 ms) on the Snapdragon 695 phone with `simpleperf`.

## Reproduce

```bash
gradle :benchmarks:stream-md:assembleRelease
ANDROID_SERIAL=<serial> benchmarks/stream-md/measure.sh docs/benchmarks/stream-md-<device>-YYYY-MM-DD.jsonl 5
```

To compare two builds, `benchmarks/stream-md/measure-ab.sh <a.apk> <b.apk> <out.jsonl> 5 [--warm]` alternates them run by run on one device.

Keep the phone awake and unlocked for the whole run (about 3 minutes); a locked screen records 0 frames. Add `--no-install` when the APK is already installed (MIUI asks to confirm every USB install). To profile, build with `-PstreamProfile` (keeps names) and run `simpleperf record --app crow.bench.streammd -g` on the device while it streams.

## Tall textures and thinking text (2026-12-12)

**Dropped the height cutoff.** In the [two release sessions](GENUI.md#returning-to-a-card-tab-2026-12-12),
each install also ran cold Markdown at 400 chars/s in its own process before the card test.
C waited for measured bounds and skipped offscreen caching above 40% of the window height.
[Raw A–C–C–A runs](raven-sd695-2026-12-12/stream.jsonl), two runs per build per session.

| Session | RenderThread p50 A → C (ms) | Total p99 A → C (ms) | Median run maximum A → C (ms) |
|---|---:|---:|---:|
| 1 | 5.57 → 7.11 | 31.05 → 34.97 | 76.61 → 48.67 |
| 2 | 6.32 → 6.92 | 35.96 → 35.46 | 54.21 → 51.51 |

Median RenderThread time rose in both sessions. The maximum covers the whole stream and cannot
identify the first buffer fill. Splitting the fill over frames remains open.

**Thinking flicker.** On CrowCheck, Raven debug's fake `trigger:think` kept the panel painted but
lost its text. A delta after placement cleared the multiline layout before recording. Crow now
builds it at the last measured width, clipping to the old box until measure catches up. The headless
test draws twice between a signal flush and the next measure. In two 450 × 1000 emulator recordings,
a 360 × 100 crop at (44, 540) had panel background in 90 baseline and 192 candidate frames.
22 and 0 respectively had no bright text pixels (grayscale peak below 70). This checks rendering
only. The debug link is unavailable in release.

## Growing plain text via `DynamicLayout` (2026-12-13)

**Change:** on API 28+, eligible growing plain-text `TextNode`s promote lazily to an internal
`SpannableStringBuilder`-backed `DynamicLayout` (stored in `TextExt`, zero shallow-size cost on
static nodes). Appends update only the tail paragraph(s), `CustomLineHeightSpan` is split per
paragraph so `DynamicLayout.reflow` never expands a whole-text `WrapTogetherSpan` back to offset 0,
and closed paragraphs' line widths are folded once so wrap-content measurement stays O(tail lines).

**Same phone, 120 Hz, interleaved A/B (`main` `3c781d7d` vs `DynamicLayout`, 5 runs each, steady
37.3–38.0 °C, release R8 builds compiled with `speed`, APK 497 → 499 KB).** Raw data:
[`dynamic-layout-ab`](stream-md-phone-sd695-2026-12-13-dynamic-layout-ab.jsonl).

| Mode | Variant | Missed 120 Hz | Janky (>16 ms) | Total p50 / p90 / p99 (ms) | UI thread p50 / p90 / p99 (ms) | RenderThread p50 / p90 (ms) |
|---|---|---:|---:|---:|---:|---:|
| plain 400 | main | 288 / 322 (89.4%) | 234 | 20.22 / 29.73 / 34.31 | 12.76 / 21.16 / 24.94 | 5.19 / 7.53 |
| plain 400 | DynamicLayout | **243 / 322 (75.5%)** | **111** | **15.03 / 21.59 / 25.33** | **7.75 / 14.18 / 17.65** | **4.75 / 6.95** |
| markdown 400 | main | 237 / 321 (73.8%) | 118 | 15.22 / 23.84 / 32.15 | 5.71 / 12.67 / 16.48 | 5.80 / 8.07 |
| markdown 400 | DynamicLayout | 221 / 321 (68.8%) | 132 | 15.23 / 23.18 / 33.51 | 5.77 / 11.97 / 18.04 | 5.89 / 8.28 |
| markdown 1500 | main | 81 / 161 (50.3%) | 47 | 13.86 / 20.80 / 25.98 | 5.24 / 9.92 / 13.71 | 5.33 / 8.19 |
| markdown 1500 | DynamicLayout | 86 / 161 (53.4%) | 46 | 14.12 / 21.61 / 28.72 | 4.99 / 10.24 / 13.29 | 5.25 / 8.11 |

On `plain 400`, `DynamicLayout` won every run (5 of 5): UI thread p50 fell **39%** (12.76 → 7.75 ms),
p90 **33%** (21.16 → 14.18 ms), p99 **29%** (24.94 → 17.65 ms), and >16 ms janky frames fell
**53%** (234 → 111). Markdown is unchanged within noise (its tail blocks are already short). The
remaining `plain 400` UI cost (~7.8 ms p50 / 17.7 ms p99) is recording all ~150 lines of the full
`DynamicLayout` into the item's display list on every chunk (likely `Layout.drawText` on the
spanned backing buffer); profiling and cutting that draw pass is the next step for plain text.

## Direct plain-LTR draw & 32-line `RenderNode` chunks (2026-12-13)

**Change:** plain LTR start-aligned `DynamicLayout`s without tabs or RTL characters now draw lines
directly via `Canvas.drawText` (skipping `DynamicLayout`'s `mSpannedText` `TextLine` / span query
/ OEM `TextPaint.set` path). On API 29+ hardware canvases, closed paragraphs are cached in 32-line
`RenderNode` chunks recorded once per color and discarded on eviction or layout reset, keeping
per-chunk streaming draw O(tail lines). Bit-exact pixel match on device (`max_diff = 0`, `0`
differing pixels across 1080 × 2400).

**Same phone, 120 Hz, interleaved A/B (`main` `c061cccf` vs `stream-draw`, 5 runs each, steady
38.0–38.7 °C, release R8 compiled with `speed`, APK 501 → 502 KB).** Raw data:
[`stream-draw-ab`](stream-md-phone-sd695-2026-12-13-stream-draw-ab.jsonl).

| Mode | Variant | Missed 120 Hz | Janky (>16 ms) | Total p50 / p90 / p99 (ms) | UI thread p50 / p90 / p99 (ms) | RenderThread p50 / p90 (ms) |
|---|---|---:|---:|---:|---:|---:|
| plain 400 | main (`DynamicLayout`) | 243 / 322 (75.5%) | 118 | 15.10 / 21.94 / 26.16 | 7.37 / 14.47 / 17.75 | 4.90 / 7.16 |
| plain 400 | `stream-draw` | **127 / 322 (39.4%)** | **5** (−96%) | **11.19 / 15.03 / 16.88** | **3.44 / 5.12 / 6.29** | 5.27 / 7.35 |
| markdown 400 | main | 238 / 321 (74.1%) | 133 | 15.48 / 24.91 / 35.37 | 5.92 / 12.56 / 17.39 | 6.04 / 8.87 |
| markdown 400 | `stream-draw` | **223 / 321 (69.5%)** | **122** | **15.20 / 23.71 / 33.19** | **5.36 / 12.44 / 16.81** | **5.84 / 8.68** |
| markdown 1500 | main | 80 / 161 (49.7%) | 47 | 14.10 / 21.43 / 28.58 | 5.00 / 9.74 / 14.12 | 5.33 / 8.76 |
| markdown 1500 | `stream-draw` | **76 / 161 (47.2%)** | **31** | **13.09 / 19.28 / 27.02** | **4.91 / 8.88 / 12.25** | 5.50 / **7.48** |

`plain 400` won 5 of 5 runs on UI p50/p90/p99 and janky frames (run 1 missed more deadlines, 138 vs 117, and its total p50 was 11.94 vs 10.95 ms): UI p99 fell **65%** (17.75 → **6.29 ms**, under the 8.33 ms 120 Hz
budget; −78% vs the 28.4 ms baseline), UI p50 fell **53%** (7.37 → **3.44 ms**), and >16 ms janky
frames dropped **96%** (118 → **5**; −98% vs the 234 baseline). Both markdown speeds also improved
in p50, p99, and janky frames.
