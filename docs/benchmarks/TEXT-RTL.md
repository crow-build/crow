# Right-to-left text cost

Crow's `Text` shapes a single line of plain text into a `MeasuredText` and draws it with `drawTextRun` (the single-line fast path). Until 2026-12-09 that path couldn't order bidirectional runs, so any text with a right-to-left character (Hebrew, Arabic and its presentation forms, U+0590–U+08FF, U+FB1D–U+FDFF, U+FE70–U+FEFF) took the general `StaticLayout` path instead. This page measured what that cost on a phone, then measured the fast path that now handles it ([below](#after-the-bidi-fast-path-2026-12-09)).

## Bench

`benchmarks/text-rtl`: 40 single-line 14 sp labels in a `Column`, each given new text on every frame for 600 frames (three words and a number that changes every frame), so every frame measures, shapes and draws all 40 again. Four cases, alternated run by run, each in a fresh process:

- `latin`: Latin words; the fast path.
- `latin-slow`: the same text starting with U+FEFF (zero width, draws nothing), which the text node counts as right-to-left: the same glyphs on the general path. U+FEFF has no glyph in the default font, so this case may also pay for a font-fallback lookup; read it as an upper bound on the path's cost.
- `arabic`, `hebrew`: the same shape of text in those scripts.

It is a stress case: real screens rarely retext 40 labels every frame. It shows the per-label cost, which a list scrolling new rows in pays the same way.

## Phone: Snapdragon 695 (2026-12-09)

Xiaomi `2201116SG` (Snapdragon 695, Android 13 / API 33), `release` R8 build of `benchmarks/text-rtl` on main `06ff6b3a`, `cmd package compile -m speed`, 5 interleaved runs per case (`measure.sh <out> 5`), battery at 35 °C. FrameMetrics saw 300 frames per run in every case (600 text updates in ~5 s). Medians across the runs; raw output: [text-rtl-phone-sd695-2026-12-09/runs.jsonl](text-rtl-phone-sd695-2026-12-09/runs.jsonl).

| Case | UI p50 / p90 / p99 (ms) | Total p50 (ms) | Frames over 16 ms per run (of 300) |
|---|---:|---:|---:|
| `latin` (fast path) | **5.24** / 11.33 / 13.20 | 12.52 | 35, 45, 50, 56, 66 |
| `latin-slow` (general path) | 9.03 / 20.26 / 25.20 | 18.84 | 181, 190, 203, 217, 223 |
| `arabic` | 11.13 / 13.85 / 23.65 | 18.73 | 206, 214, 223, 234, 234 |
| `hebrew` | 10.79 / 13.40 / 22.44 | 18.51 | 172, 208, 214, 219, 224 |

**What it says:** right-to-left labels cost about twice the UI-thread time of Latin ones (11 vs 5.2 ms at the median for 40 labels, ~0.14 ms more per label) and miss 16 ms 4–5× as often. Most of that is the path, not the script: the same Latin glyphs on the general path already take 9.0 ms. So a bidi-capable fast path is worth building: for a single line, run `Bidi` once, shape each directional run into the `MeasuredText`, and draw the runs in visual order with `drawTextRun`, keeping `StaticLayout` for wrapping and spans.

## After the bidi fast path (2026-12-09)

The fast path now takes bidirectional text too. `TextNode` runs ICU's `Bidi` once when a line has a right-to-left character (or, in an RTL layout, no strong character), choosing the paragraph direction as `StaticLayout` does. It shapes each directional run into the `MeasuredText` in its own direction and draws the runs left to right in visual order, one `drawTextRun` each. Text with no right-to-left character skips the analysis and draws one run as before. `BidiFastPathTest` renders ten samples (Arabic, Hebrew, both mixed with Latin, digits, brackets, RLM, RLO, neutral-only) in both layout directions, three alignments and two box widths, and compares each with the `StaticLayout` rendering.

Same phone, method and build type, on `agent/bidi-fast-path` (5 interleaved runs, battery at 32 °C). Raw output: [text-rtl-phone-sd695-2026-12-09/fast-path.jsonl](text-rtl-phone-sd695-2026-12-09/fast-path.jsonl).

| Case | UI p50 / p90 / p99 (ms) | Total p50 (ms) | Frames over 16 ms per run (of 300) |
|---|---:|---:|---:|
| `latin` | 5.30 / 11.23 / 13.34 | 12.61 | 25, 39, 43, 48, 57 |
| `latin-slow` (bidi analysis, one LTR run) | 6.53 / 11.11 / 13.57 | 13.35 | 33, 40, 44, 45, 47 |
| `arabic` | **7.40** / 9.25 / 10.15 | 14.30 | 9, 26, 42, 55, 59 |
| `hebrew` | **7.52** / 9.07 / 10.33 | 14.83 | 29, 37, 37, 48, 65 |

**What it says:** Arabic and Hebrew labels take a third less UI time at the median than on `StaticLayout` (7.4 vs 11.1 ms for 40 labels) and less than half at p99 (10.2 vs 23.7 ms). Frames over 16 ms drop from about 220 per run to about 40, level with Latin. They still cost ~2 ms more than Latin. `latin-slow` now runs the bidi analysis and finds one LTR run, which puts the analysis at ~1.2 ms of that (~0.03 ms per label); the rest is shaping the scripts.

**Placement:** a wrap-content box now holds its right-to-left line. `StaticLayout` lays out at the full available width and puts a right-to-left paragraph at its right edge, so in an LTR layout the old path drew these labels at the right of the screen, outside their own boxes (the bench's rows are wrap-content, hence "right-aligned" before). The fast path draws inside the box. The layout path, still used for several lines and styled text, now does too: it shifts the layout when every line is at the right edge and lays out again at the box's width when paragraphs differ (`wrappedLinesStayInsideAWrapContentBox`). Checked on the phone: Arabic joins, and words and numbers order right to left.

## Reproduce

```bash
gradle :benchmarks:text-rtl:assembleRelease
ANDROID_SERIAL=<serial> benchmarks/text-rtl/measure.sh docs/benchmarks/text-rtl-<device>-YYYY-MM-DD/runs.jsonl 5
```

MIUI asks to confirm the first USB install of a new package on the phone itself.
