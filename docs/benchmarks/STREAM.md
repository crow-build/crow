# Streaming Markdown on a Real Phone

**Status:** measured once, 2026-12-06, on a Snapdragon 695 phone. · **Harness:** [benchmarks/stream-md](../../benchmarks/stream-md/) · **Raw:** [stream-md-phone-sd695-2026-12-06.jsonl](stream-md-phone-sd695-2026-12-06.jsonl)

## What it measures

How smoothly a long agent reply streams into a Raven-style chat: a Lens dark `LazyColumn` (`stickToBottom`) with a short history and one `AgentMessage` whose body is `AgentMarkdown`. The reply is 3,851 characters with headings, lists, a quote, a table and code fences. A `Handler` on the main thread appends a fixed chunk every tick, then posts the next tick, so when the UI can't keep up the stream also takes longer than its nominal time. `FrameMetricsRecorder` logs every frame (total, UI thread, RenderThread, missed deadline).

Three modes, each run 5 times, interleaved, from a cold `am start`:

- **markdown 400:** 400 chars/s in 32 ms bursts (12 chars), a typical model.
- **markdown 1500:** 1,500 chars/s in 16 ms bursts (24 chars), a fast model.
- **plain 400:** the same reply as one plain `Text`, 400 chars/s. This separates the list and text cost from markdown's.

Device: Xiaomi `2201116SG` (Snapdragon 695, Android 13 / API 33), display at 60 Hz (16.7 ms budget), plugged in. A `release` R8 build of main `8f7a5fee` (APK 317 KB), `cmd package compile -m speed`.

## Results (median of 5 runs)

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

## What to try next

Not done yet; this run is the baseline.

1. **Lay out only what grew at the tail:** split a code fence into one text node per line, so a new chunk re-lays out only the last line; do the same for long paragraphs (split at finished lines).
2. **Coalesce chunks per frame:** apply all text that arrived since the last frame once, instead of once per chunk.
3. Profile the p90 frames on this phone (simpleperf or Perfetto) before and after each change, and rerun this harness.

## Reproduce

```bash
gradle :benchmarks:stream-md:assembleRelease
ANDROID_SERIAL=<serial> benchmarks/stream-md/measure.sh docs/benchmarks/stream-md-<device>-YYYY-MM-DD.jsonl 5
```

Keep the phone awake and unlocked for the whole run (about 3 minutes); a locked screen records 0 frames. Add `--no-install` when the APK is already installed (MIUI asks to confirm every USB install).
