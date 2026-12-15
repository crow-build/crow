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

*(Populated after Step 3 + Step 4 measurement run on the same containers.)*
