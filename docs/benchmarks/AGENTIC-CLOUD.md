# Agentic Cloud Phase 0 Measurements (Local Docker Stand-In)

> **Important:** Every measurement below was collected locally on Apple Silicon macOS inside Docker (`--platform linux/amd64`, `--memory-swap` equal to `--memory`, no swap) using Rosetta/QEMU x86_64 emulation. **Wall times are NOT representative of a native x86_64 Linux VM** (emulation is several times slower than native x86_64). **Memory (RSS and cgroup anonymous usage) IS representative** of Linux x86_64 process footprints.
>
> **Real Fly.io Phase 0 (`shared-cpu-1x` / `shared-cpu-2x` at 512 MiB, 1 GiB, 2 GiB with Claude Code running alongside Crow, 10-minute sustained burst throttling, Fly suspend/resume, and SSIM vs phone) remains OPEN for founder verification.**

Raw data: [agentic-cloud-docker-phase0.jsonl](agentic-cloud-docker-phase0.jsonl).

## Environment

- Host: macOS on Apple Silicon (`aarch64`), Docker Engine 29.10.1
- Container image: `eclipse-temurin:21-jdk-jammy` (`--platform linux/amd64`)
- Memory limits tested: `1g` (`1073741824` B, swap disabled) and `2g` (`2147483648` B, swap disabled)
- Workload: `crow new benchapp` -> `crow build` (cold) -> `crow build` (warm Kotlin edit) -> `crow test` (JVM + Robolectric headless UI) -> `crow build --release` (R8 minified) -> headless device steady state (after Step 4)

## Linux arm64 (`aarch64`) Binary Audit

Checked 2026-12-14 against Google's Android SDK repository (`dl.google.com/android/repository/repository2-3.xml`) and Robolectric 4.18.1's native runtime artifact (`org.robolectric:nativeruntime-dist-compat:1.0.20`):

| Binary / Artifact | Linux `x86_64` | Linux `aarch64` (`arm64`) | Notes |
|---|---|---|---|
| Robolectric `nativeruntime-dist-compat:1.0.20` | Yes (`native/linux/x86_64/librobolectric-nativeruntime.so`) | **Yes** (`native/linux/aarch64/librobolectric-nativeruntime.so`) | Added after `1.0.17` |
| Google Android SDK `build-tools` (`aapt2`) | Yes (`build-tools_r35.0.1_linux.zip`, `r36.1_linux.zip`) | **No** | Only `linux` (x86_64), `macosx`, `windows` published |
| Google Android SDK `platform-tools` (`adb`) | Yes (`platform-tools_r37.0.4-linux.zip`) | **No** | Only `linux` (x86_64), `darwin`, `win` published |

Conclusion: Linux `arm64` cannot run `crow-build` without x86_64 emulation because Google does not publish Linux `arm64` `aapt2` or `adb` binaries. `crow setup` and `crow doctor` fail fast on `linux/aarch64` naming those exact missing binaries.

## Baseline (Before Small-Machine Memory Profile)

No JVM memory flags on `crow-daemon` or `HeadlessWorker`, no R8 classloader eviction, no `System.gc()` after heavy jobs.

| Container RAM (no swap) | Step | Exit | Peak cgroup anon (MiB) | Peak Total RSS (MiB) | Peak Java RSS (MiB) | Max Java Procs | Emulated Wall Time (ms, non-representative) |
|---|---|---:|---:|---:|---:|---:|---:|
| `2g` | `new` | 0 | 77.6 | 112.4 | 94.6 | 1 | 1,384 |
| `2g` | `build_cold` | 0 | 1,077.4 | 1,141.2 | 1,124.5 | 2 | 74,559 |
| `2g` | `build_warm_edit` | 0 | 1,193.3 | 1,256.6 | 1,238.8 | 2 | 13,425 |
| `2g` | `test` | 0 | 1,546.0 | 1,632.0 | 1,614.2 | 2 | 45,749 |
| `2g` | `release_minify` | 0 | 1,696.4 | 1,760.5 | 1,742.6 | 2 | 90,371 |
| `1g` | `new` | 0 | 77.9 | 111.3 | 94.5 | 1 | 2,193 |
| `1g` | `build_cold` | 0 | 959.0 | 1,020.2 | 1,003.5 | 2 | 68,449 |
| `1g` | `build_warm_edit` | **1 (OOM)** | 1,002.7 | 1,061.8 | 1,048.1 | 2 | 13,167 |
| `1g` | `test` | 0 | 980.2 | 1,049.6 | 1,036.1 | 2 | 38,048 |
| `1g` | `release_minify` | **1 (OOM)** | 1,012.5 | 1,046.8 | 1,033.3 | 1 | 74,175 |

**Baseline findings:**
- Uncapped `crow-daemon` + `HeadlessWorker` OOM-kill on `1g` without swap during both `build_warm_edit` and `release_minify`.
- On `2g` without swap, `release_minify` peaks at **1,760.5 MiB** RSS (and `test` at **1,632.0 MiB**), leaving < 300 MiB for a coding agent + OS kernel.

## After Small-Machine Memory Profile & Headless Device

Auto-detected `small-2g` (in `2g` container) and `small-1g` (in `1g` container) from cgroup v2 `memory.max`, with SerialGC, capped heap/metaspace/code-cache, C1-only short-lived workers (`-XX:TieredStopAtLevel=1`), serialized heavy jobs, loader-cache eviction, and Android 15 (SDK 35) Skia headless device.

| Container RAM (no swap) | Step | Exit | Peak cgroup anon (MiB) | Peak Total RSS (MiB) | Peak Java RSS (MiB) | Max Java Procs | Emulated Wall Time (ms, non-representative) |
|---|---|---:|---:|---:|---:|---:|---:|
| `2g` (`small-2g`) | `new` | 0 | 84.8 | 117.6 | 99.3 | 1 | 1,333 |
| `2g` (`small-2g`) | `build_cold` | 0 | 801.2 | 859.6 | 841.4 | 2 | 132,289 |
| `2g` (`small-2g`) | `build_warm_edit` | 0 | 840.9 | 905.1 | 886.9 | 2 | 67,278 |
| `2g` (`small-2g`) | `test` | 0 | 1,044.7 | 1,131.0 | 1,112.7 | 2 | 141,441 |
| `2g` (`small-2g`) | `headless_start` | 0 | 1,150.7 | 1,238.7 | 1,220.5 | 2 | 46,283 |
| `2g` (`small-2g`) | `headless_steady` | 0 | 1,160.9 | 1,256.6 | 1,234.7 | 2 | 1,097 |
| `2g` (`small-2g`) | `release_minify` | 0 | 1,183.8 | 1,272.8 | 1,254.6 | 2 | 95,467 |
| `1g` (`small-1g`) | `new` | 0 | 81.1 | 113.8 | 95.6 | 1 | 1,146 |
| `1g` (`small-1g`) | `build_cold` | 0 | 761.8 | 827.2 | 784.9 | 2 | 233,577 |
| `1g` (`small-1g`) | `build_warm_edit` | **0** | 821.3 | 888.2 | 870.0 | 2 | 24,886 |
| `1g` (`small-1g`) | `test` | 0 | 980.4 | 1,054.6 | 1,036.4 | 2 | 119,411 |
| `1g` (`small-1g`) | `headless_start` | **1 (OOM)** | 1,004.9 | 1,071.2 | 1,053.4 | 2 | 14,845 |
| `1g` (`small-1g`) | `headless_steady` | 1 (no session) | 489.2 | 552.2 | 532.6 | 2 | 2,029 |
| `1g` (`small-1g`) | `release_minify` | **1 (OOM)** | 1,012.9 | 1,074.0 | 1,060.3 | 2 | 20,641 |

### Before vs After (`2g` No-Swap Summary)

| Step | Baseline Peak Total RSS | After Profile Peak Total RSS | Delta | Baseline Peak cgroup anon | After Profile Peak cgroup anon |
|---|---:|---:|---:|---:|---:|
| `build_cold` | 1,141.2 MiB | 859.6 MiB | **-281.6 MiB (-24.7%)** | 1,077.4 MiB | 801.2 MiB |
| `build_warm_edit` | 1,256.6 MiB | 905.1 MiB | **-351.5 MiB (-28.0%)** | 1,193.3 MiB | 840.9 MiB |
| `test` | 1,632.0 MiB | 1,131.0 MiB | **-501.0 MiB (-30.7%)** | 1,546.0 MiB | 1,044.7 MiB |
| `headless_steady` | *(n/a)* | 1,256.6 MiB | — | *(n/a)* | 1,160.9 MiB |
| `release_minify` | 1,760.5 MiB | 1,272.8 MiB | **-487.7 MiB (-27.7%)** | 1,696.4 MiB | 1,183.8 MiB |

**Stand-in conclusions (pending real Fly.io Phase 0):**
- On **`2g` without swap**, every step including a live Android 15 Skia headless session (`snapshot` + `act tap` + WebP `screenshot`) and minified release build succeeds cleanly, dropping peak cgroup anonymous memory from **1,696.4 MiB** to **1,183.8 MiB** (~864 MiB headroom for a coding agent + OS kernel).
- On **`1g` without swap**, `small-1g` eliminates the baseline `build_warm_edit` OOM (`821.3 MiB` cgroup, `exit 0`) and passes `new`, `build_cold`, `build_warm_edit`, and `test`, while two concurrent JVMs (`crow-daemon` + Android 15 Skia headless worker, or `crow-daemon` + R8) still cross 1,004–1,013 MiB cgroup without swap. This empirically supports pairing **2 GiB no-swap** with Fly `suspend` and **1 GiB + swap file** with Fly `stop` (cold wakes), subject to confirmation with a live coding agent on real Fly hardware.
