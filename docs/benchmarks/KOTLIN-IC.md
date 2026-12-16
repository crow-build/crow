# Incremental Kotlin compilation (2026-12-15)

`crow build`, headless sessions and `crow preview` compile Kotlin with the Kotlin Build Tools API's incremental compiler (`K2IncrementalCompiler`) instead of a full compile every time.

**Machine:** MacBook Pro, Apple M1 Pro, 16 GB, macOS 27.2.1. **Before:** `main` at `4b78704f`. **After:** `t3/incremental-kotlin-compilation`. Both used the same `~/.crow` install apart from the daemon jars. One one-line string edit per run; medians of 5 edit builds. Raw data: [kotlin-ic-2026-12-15/](kotlin-ic-2026-12-15/).

| App | Step | Before | After |
|---|---|---:|---:|
| Raven copy (72 main Kotlin files) | `crow build` after an edit | 9.74 s | 4.40 s |
| | Kotlin compile step in it | 5.4–6.4 s, 72 files | 0.8–1.1 s, 2 files |
| `crow new --design-system lens` (5 files) | `crow build` after an edit | 1.90 s | 1.67 s |
| | first `crow build` | 5.8 s | 7.6 s |
| | first 3 hot reloads + screenshot | 432 ms | 335 ms |
| | 90 s hot reload + screenshot loop, median (n) | 221 ms (327) | 177 ms (387) |

The first build is slower once per set of libraries: the compiler snapshots each library jar, cached under `~/.crow/cache/ic-classpath-snapshots`. A headless session on the Raven copy didn't start, before or after (`NoClassDefFoundError: org/junit/runner/Description` in the worker), so Raven's hot reload isn't measured here.
