# Right-to-left text cost

Crow's `Text` shapes a single line of plain text into a `MeasuredText` and draws it with `drawTextRun` (the single-line fast path). That path can't order bidirectional runs, so any text with a right-to-left character (Hebrew, Arabic and its presentation forms, U+0590–U+08FF, U+FB1D–U+FDFF, U+FE70–U+FEFF) takes the general `StaticLayout` path instead. This page measures what that costs on a phone.

## Bench

`benchmarks/text-rtl`: 40 single-line 14 sp labels in a `Column`, each given new text on every frame for 600 frames (three words and a number that changes every frame), so every frame measures, shapes and draws all 40 again. Four cases, alternated run by run, each in a fresh process:

- `latin`: Latin words; the fast path.
- `latin-slow`: the same text starting with U+FEFF (zero width, draws nothing), which the text node counts as right-to-left: the same glyphs on the general path. U+FEFF has no glyph in the default font, so this case may also pay for a font-fallback lookup; read it as an upper bound on the path's cost.
- `arabic`, `hebrew`: the same shape of text in those scripts (general path, right-aligned).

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

## Reproduce

```bash
gradle :benchmarks:text-rtl:assembleRelease
ANDROID_SERIAL=<serial> benchmarks/text-rtl/measure.sh docs/benchmarks/text-rtl-<device>-YYYY-MM-DD/runs.jsonl 5
```

MIUI asks to confirm the first USB install of a new package on the phone itself.
