# Agentic cloud: Phase 0 results (2026-12-15)

Phase 0 of [AGENTIC-CLOUD.md](../proposal/AGENTIC-CLOUD.md): Crow's agent loop measured on real cloud machines. Harness: [benchmarks/agentic-cloud](../../benchmarks/agentic-cloud/README.md). Raw data: [agentic-cloud-2026-12-15/](agentic-cloud-2026-12-15/) (one `.jsonl` per run).

**Build:** `main` at `ed5f77d1`, packaged as pre-release `0.1.4-p0`: the linux-x64 CLI archive and the libraries from `validateLocalStaging`, installed with `site/public/install.sh`. **App:** `crow new bench --design-system lens`. **Agent:** a 300 MiB resident process stood in for the coding agent on every machine (a real agent wasn't run: it needs credentials on the machine). **Runs:** one per machine; latencies are medians of 10 calls unless noted. Fly region `iad`; Cloudflare placed the container itself.

## A real coding agent on the machine (2026-12-16)

The first run with a real agent instead of the 300 MiB stand-in. **Build:** branch `agent/agent-run` (`main` at `a5128d19` plus `opencode.json` in `crow new`), packaged as pre-release `0.1.4-p1`. **Machine:** one Fly `performance-1x` (1 vCPU, 2 GB RAM, no swap, region `iad`). **Agent:** OpenCode 1.19.6 with the free `opencode/big-pickle` model, run non-interactively (`opencode run --auto`), no credentials. **Harness:** [agent_run.sh](../../benchmarks/agentic-cloud/agent_run.sh). Raw data: [perf1x-opencode.jsonl](agentic-cloud-2026-12-16/perf1x-opencode.jsonl) (steps, memory, process samples) and [perf1x-opencode.agent.jsonl](agentic-cloud-2026-12-16/perf1x-opencode.agent.jsonl) (OpenCode's event stream). One run.

The machine got `install.sh`, `crow setup --headless --yes`, OpenCode and `crow new`, then this one prompt, which mentions neither MCP nor the headless device:

> Build a tip calculator in this Crow app. The user enters the bill amount, picks a tip of 10%, 15% or 20%, and sets how many people split the bill (at least 1). Show the tip, the total and the amount per person, updating as they type. Keep the calculation in a plain class with unit tests. When you are done, prove it works in the running app: enter a bill of 84.50, pick 20%, split it between 3 people, and check that the screen shows 33.80 per person. Save a screenshot of that screen as tip.png in the project root. crow build and crow test must pass.

**It worked with no manual step.** In 11.8 minutes the agent read the Crow skills and the library sources, wrote the calculator, the screen and 5 tests, and fixed its compile errors from Crow's diagnostics (CR1005, CR1001). Its own UI test then caught a real bug: the per-person line showed the total. Next it found `crow mcp` through `opencode.json`. Over MCP it started a headless session, read the snapshot, typed 84.50, pressed 20% and pressed + twice, then saved the screenshot, which shows $16.90 / $101.40 / $33.80. Afterwards the harness's own `crow build` (258 ms, up to date) and `crow test` (5 passed, 24.1 s) both passed.

| Step | Time |
|---|---:|
| `install.sh` | 2.1 s |
| `crow setup --headless --yes` | 44.6 s |
| OpenCode install | 3.7 s |
| `crow new` | 76 ms |
| agent, prompt to done | 708 s (11.8 min) |
| of which: waiting on the model (longest single wait) | 193 s |
| of which: headless session start (cold: first compile of the app) | 21.3 s |
| of which: first `crow build` (dexes 16 library jars, 89 s) | 98 s |

The agent made 47 model turns and 62 tool calls: 49 shell (12 of them ran `crow test`), 4 skill loads and 9 MCP calls (`crow_session` 1, `crow_snapshot` 3, `crow_act` 4, `crow_screenshot` 1). Tokens: 111k input, 8k output, 6k reasoning and 1.67M cache reads.

**Memory is the real limit: the agent, not Crow.** Peak used memory was **1,815 MiB of 1,971 MiB** with no swap, so about 150 MiB was left. OpenCode alone held 1.1–1.5 GiB RSS during its first six minutes of planning, then settled at 0.5–0.6 GiB. Crow's daemon idled at 113 MiB and reached 780 MiB during the build, and the headless worker used about 330 MiB. The 300 MiB stand-in in the earlier runs was too small for this agent. Two consequences:

- 2 GB still runs the whole loop with this agent, but with little headroom.
- A heavier agent, or a longer session, may need the 4 GB size.

What the run found in Crow:

1. **OpenCode doesn't read `.mcp.json`** (nor Codex's file), so before this branch it had no `crow` server in a fresh project (`opencode mcp list`: none configured). `crow new` now also writes `opencode.json`.
2. **AGENTS.md named the CLI's `crow act tap|type` beside `crow_act`.** The agent's first `crow_act` used `type` and `tap` and got a schema error. The error listed the valid actions, so the next call worked (43 ms lost). AGENTS.md now shows `press` and `setText` steps.
3. **The first `crow build` on a fresh machine spends 89 s dexing library jars** on 1 vCPU. `crow setup --headless` warmed the Maven cache but didn't pre-dex, so the first build an agent ran paid for it. Fixed below: 107 s → 21 s.

## Pre-building the templates in setup (2026-12-16)

Fixes the third finding above. `crow setup --headless` already resolved each `crow new` template (none, Material 3, Lens). Now it also builds each one once with `crow build`'s options, then stops the daemon. The first build of a new app then finds the converted library jars (DEX) and the Kotlin classpath snapshots in the cache, because both are keyed by jar contents, not by project.

Three runs with `bench.sh`, one per fresh Fly `performance-1x` (1 vCPU, 2 GB, no swap, `iad`), each from its own pre-release build: [perf1x-2g-pb.jsonl](agentic-cloud-2026-12-16/perf1x-2g-pb.jsonl), [perf1x-2g-pw.jsonl](agentic-cloud-2026-12-16/perf1x-2g-pw.jsonl), [perf1x-2g-pd.jsonl](agentic-cloud-2026-12-16/perf1x-2g-pd.jsonl). One run each, so there is no variance yet.

- **Control:** the template pre-build failed, which is the old behavior.
- **Pre-build, same daemon:** the daemon that did the pre-build stays up for everything after it.
- **Pre-build, then daemon stopped:** what setup now does.

A pre-release can't resolve its own libraries from maven.crow.build, so setup's template steps fail on these images (the control run shows exactly that). In the other two runs, `bench.sh` with `PREWARM=1` does the same pre-build against the image's repository, right after setup.

| Step | Control | Pre-build, same daemon | Pre-build, then daemon stopped |
|---|---:|---:|---:|
| `crow setup --headless` + template pre-build | 54.1 s | 54.3 + 175.0 s | 44.4 + 138.9 s |
| first `crow build` (cold) | 107.1 s | 14.3 s | **21.0 s** |
| `crow build` after an edit | 8.2 s | 7.8 s | 5.3 s |
| `crow test` | 21.0 s | 23.4 s | 19.0 s |
| headless session start | 17.1 s | 16.8 s | 15.2 s |
| `crow build --release --minify` (session open) | 69.0 s | 102.7 s | **60.9 s** |
| peak used memory | 1,806 MiB | 1,810 MiB | 1,738 MiB |

The first build of a new app dropped from 107 s to 21 s. With a fresh daemon it pays about 7 s for a cold JVM, which is why it's slower than the same-daemon 14 s. The pre-build costs about 2.5 minutes, once, before any agent starts. Most of that, 115 s in the same-daemon run, goes to the first template, which converts the jars every template shares (86 s). Material 3 added 23 s and Lens 37 s.

Keeping the daemon that pre-built the templates slowed the release build by 49% (69.0 → 102.7 s). R8 runs inside the daemon's 512 MiB heap, and the three template builds' state was still in it. Stopping the daemon after setup brought it back (60.9 s). What setup warms is on disk, so nothing is lost.

`crow setup` also now prints warm-up warnings. Before, a template that failed to resolve or build left the first build cold while setup reported success.

## Rerun after the gap fixes (2026-12-15)

**Build:** `main` at `f3512040`, packaged as pre-release `0.1.4-p0r` on one Fly `performance-1x` (1 vCPU, 2 GB RAM, no swap, region `iad`). Raw data: [perf1x-2g-r.jsonl](agentic-cloud-2026-12-15/perf1x-2g-r.jsonl) and [perf1x-2g-r-resume.jsonl](agentic-cloud-2026-12-15/perf1x-2g-r-resume.jsonl). One run per machine, so there is no variance yet.

| Step | Before (`ed5f77d1`) | After (`f3512040`) | Change |
|---|---:|---:|---:|
| `crow setup --headless` | 44.5 s | 45.0 s | +1.1% |
| first `crow build` (cold) | 103.6 s | 103.6 s | +0.1% |
| `crow build`, nothing changed | 14.6 s | 137 ms | −99.1% |
| `crow build` after an edit | 11.9 s | 10.7 s | −9.6% |
| `crow test` | 18.6 s | 20.6 s | +10.8% |
| `crow build --release --minify` (session open) | 68.8 s | 71.7 s | +4.3% |
| headless session start | 15.1 s | 12.0 s | −20.4% |
| act (press, median of 10) | 25.7 ms | 32.3 ms | +25.5% |
| act + screenshot (WebP, median of 10) | 88.4 ms | 220.7 ms | +149.8% |
| hot reload + screenshot (first 3 median) | 2.48 s | 2.24 s | −9.5% |
| checkpoint | 1.11 s | 3.24 s | +192.7% |
| first press after checkpoint (restore) | 14.5 s | 10.5 s | −27.9% |
| sustained hot reload + screenshot, 10 min median (p90) | 781 ms (1,166 ms) | 750 ms (1,117 ms) | −3.9% |
| sustained press + screenshot, 10 min median (p90) | 55.2 ms (107.8 ms) | 51.5 ms (98.1 ms) | −6.7% |
| first act + screenshot after Fly suspend (~60 s) | 191.3 ms | 215.5 ms | +12.7% |
| peak used memory (with 300 MiB agent, 0 MiB swap) | 1,639 MiB (1.60 GiB) | 1,713 MiB (1.67 GiB) | +74 MiB |
| steal % | not recorded (`null`) | 0–1% | — |

Unchanged `crow build` dropped from 14.6 s to 137 ms (30 ms inside the daemon), the edit build by 1.2 s, session start by 3.1 s and checkpoint restore by 4.0 s. The first 3 hot reloads barely moved, because each still compiles the whole app; incremental Kotlin compilation is the next task.

Two regressions, both found in review of this run:

- **The AppCDS archive is rebuilt after every edit.** Its key includes the app's own classes jar, whose size and mtime change on each edit, so every restart or restore writes a new 76 MB archive at exit. That cost the 3.2 s `checkpoint` (1.1 s before), the 25.8 s wake after `release` parked the worker, and 179 MiB more in `~/.crow` (three archives).
- **The first calls after session start are slower** (`act + screenshot` 88 → 221 ms, `screenshot` alone 57 → 191 ms) while the background hot-reload warm-up compiles on the single vCPU. In the 10-minute loop, after warm-up, press + screenshot is 51.5 ms (55.2 ms before).

Peak memory rose 74 MiB, during `release`. For the suspend check, `release` had parked the headless worker at the end of `bench.sh`, so the worker was woken with `mcp_bench.py --resume-only` (25.8 s), confirmed live at `/proc/uptime` 1206.0 s, suspended for about 60 s and started again with uptime continuing at 1239.6 s (no reboot); the first press with a screenshot then took 215.5 ms.

## Verdicts

1. **Recommended machine: Fly `performance-1x`, 2 GB, no swap.** The whole loop fits (peak 1.64 GiB with the 300 MiB agent stand-in, during the release build), nothing swaps, so the machine can suspend, and a dedicated CPU doesn't throttle. $0.046 an hour while running; storage only while suspended.
2. **Shared CPUs can't sustain builds.** A shared vCPU is guaranteed about 1/16 of a core and bursts on credit. The first cold build drained the credit on `shared-cpu-2x`. From then on, steal stayed at 89–93% (63% over the run), a Python loop ran 25× slower, a warm build took 89 s instead of 15 s, and the headless session missed its 60 s start timeout. Shared machines suit an idle box that builds rarely, not an agent loop.
3. **Fly suspend keeps the session warm.** Suspended with a session open, then started: the machine didn't reboot (uptime continued) and the first press with a screenshot took **191 ms**, app state intact.
4. **Cloudflare Containers run the loop as fast as Fly `performance-1x` but wake cold.** The closest allowed size is 1 vCPU / 3 GiB (Cloudflare requires 3 GiB per vCPU). Warm numbers match Fly within noise. A container that slept starts from the image with empty memory and disk. From the request to the first screenshot took **64 s** (container 3.6–5.6 s, then a cold headless session start 56 s, which compiles the app). Persisting the disk (snapshots, in beta) would cut the compile, but not the cold JVMs.
5. **1 GB isn't viable.** On Fly the only 1 GB machines are shared-CPU, and memory runs out on top of the throttling. With 1 GB of swap, everything ran at 952–963 MiB used and 125–440 MiB swapped: first build 27 min, warm build 6.7 min, `crow test` 7.5 min, then the headless session failed to start (140 s) and the release build's R8 step died after 61 min. Without swap the machine stopped answering SSH during the run, so no results came back. Agent work needs 2 GB.

## The loop

| | Fly perf-1x 2 GB | Fly perf-2x 4 GB | CF 1 vCPU 3 GiB | Fly shared-2x 2 GB |
|---|---|---|---|---|
| `crow setup --headless` | 44.5 s | 25.5 s | baked into image | 58.9 s |
| first `crow build` (cold) | 103.6 s | 44.4 s | 99.9 s | 332.0 s |
| `crow build`, nothing changed | 14.6 s | 6.7 s | 14.6 s | 89.1 s |
| `crow build` after an edit | 11.9 s | 5.3 s | 12.8 s | 83.0 s |
| `crow test` | 18.6 s | 11.3 s | 24.9 s | 122.3 s |
| `crow build --release --minify` (session open) | 68.8 s | 28.4 s | 61.6 s | not reached |
| headless session start | 15.1 s | 6.4 s | 13.4 s | timed out (60 s) |
| snapshot | 10 ms | 5 ms | 7 ms | |
| press | 26 ms | 11 ms | 18 ms | |
| press + screenshot (WebP) | 88 ms | 62 ms | 81 ms | |
| screenshot | 57 ms | 45 ms | 60 ms | |
| hot reload + screenshot (first 3) | 2.5 s | 1.2 s | 2.5 s | |
| hot reload + screenshot, 10 min loop, median (p90) | 0.78 s (1.17 s) | not run | 0.81 s (1.13 s) | |
| press + screenshot, 10 min loop, median (p90) | 55 ms (108 ms) | not run | 55 ms (103 ms) | |
| checkpoint | 1.1 s | 0.7 s | 0.9 s | |
| first press after a checkpoint (restore) | 14.5 s | 6.0 s | 12.8 s | |
| peak used memory (whole machine, with 300 MiB agent) | 1.64 GiB (release) | 1.97 GiB | 1.84 GiB | 1.45 GiB (test) |

On dedicated CPUs, ten minutes of continuous edit → reload → press didn't slow down: the reload median fell from 1.4 s in the first minute to 0.7 s in the last as the JIT warmed (Fly perf-1x 1439 → 696 ms, Cloudflare 1362 → 627 ms).

Steady state with a session open on Fly perf-1x: daemon 676 MiB RSS, headless worker 466 MiB, agent stand-in 308 MiB.

### 1 GB (Fly shared-1x, 1 GB + 1 GB swap)

| | time | peak used | peak swap |
|---|---|---|---|
| `crow setup --headless` | 82 s | 672 MiB | 1 MiB |
| first `crow build` | 1637 s | 963 MiB | 125 MiB |
| `crow build`, nothing changed | 401 s | 963 MiB | 215 MiB |
| `crow build` after an edit | 269 s | 961 MiB | 235 MiB |
| `crow test` | 452 s | 952 MiB | 440 MiB |
| headless session start | failed after 140 s | 958 MiB | 438 MiB |
| `crow build --release --minify` | failed after 3676 s (R8) | 961 MiB | 423 MiB |

The same machine without swap became unreachable over SSH mid-run; its results were lost.

## What Phase 0 found in Crow

1. **An unchanged `crow build` redoes all the work:** it compiles, dexes and packages again (14.6 s on perf-1x, 3.3 s on an M-series Mac). It should notice that nothing changed and return in milliseconds.
2. **The headless session's start timeout is fixed** (60 s in the small profile). It should scale with the machine, or report progress instead of failing.
3. **Restoring a checkpoint costs 6–15 s on one or two vCPUs**, paid on the first press after a release build or an idle exit. It's the slowest step an agent meets during a session.
4. **The first hot reloads after start take 2.5 s** on one vCPU, before the JIT warms (0.7 s later).

## Not measured yet

From the plan's Phase 0 list: a real coding agent on the machine (a stand-in was used), 512 MiB, SerialGC vs G1, forked vs in-process R8, `gradle bundleRelease` on the same app, screenshots vs a phone (SSIM), and a Fly cold stop (as opposed to suspend). Linux arm64 was settled by the audit below: Google ships no arm64 `aapt2` or `adb` for Linux. One run per machine, so no variance yet.

## Cost of this run

Fly: about 6 machine-hours across six machines and two short image-copy machines, under $0.15. Cloudflare: about 40 minutes of one 1 vCPU / 3 GiB container plus two short ones, within the Workers Paid plan's included usage. The Fly app, the Worker and the registry images were deleted afterwards.

## Earlier: local Docker stand-in (2026-12-14)

> **Important:** Every measurement below was collected locally on Apple Silicon macOS inside Docker (`--platform linux/amd64`, `--memory-swap` equal to `--memory`, no swap) using Rosetta/QEMU x86_64 emulation. **Wall times are NOT representative of a native x86_64 Linux VM** (emulation is several times slower than native x86_64). **Memory (RSS and cgroup anonymous usage) IS representative** of Linux x86_64 process footprints.
>
> The real-machine runs above supersede this section's wall times; its memory figures and the arm64 audit still stand.

Raw data: [agentic-cloud-docker-phase0.jsonl](agentic-cloud-docker-phase0.jsonl).

### Environment

- Host: macOS on Apple Silicon (`aarch64`), Docker Engine 29.10.1
- Container image: `eclipse-temurin:21-jdk-jammy` (`--platform linux/amd64`)
- Memory limits tested: `1g` (`1073741824` B, swap disabled) and `2g` (`2147483648` B, swap disabled)
- Workload: `crow new benchapp` -> `crow build` (cold) -> `crow build` (warm Kotlin edit) -> `crow test` (JVM + Robolectric headless UI) -> `crow build --release` (R8 minified) -> headless device steady state (after Step 4)

### Linux arm64 (`aarch64`) Binary Audit

Checked 2026-12-14 against Google's Android SDK repository (`dl.google.com/android/repository/repository2-3.xml`) and Robolectric 4.18.1's native runtime artifact (`org.robolectric:nativeruntime-dist-compat:1.0.20`):

| Binary / Artifact | Linux `x86_64` | Linux `aarch64` (`arm64`) | Notes |
|---|---|---|---|
| Robolectric `nativeruntime-dist-compat:1.0.20` | Yes (`native/linux/x86_64/librobolectric-nativeruntime.so`) | **Yes** (`native/linux/aarch64/librobolectric-nativeruntime.so`) | Added after `1.0.17` |
| Google Android SDK `build-tools` (`aapt2`) | Yes (`build-tools_r35.0.1_linux.zip`, `r36.1_linux.zip`) | **No** | Only `linux` (x86_64), `macosx`, `windows` published |
| Google Android SDK `platform-tools` (`adb`) | Yes (`platform-tools_r37.0.4-linux.zip`) | **No** | Only `linux` (x86_64), `darwin`, `win` published |

Conclusion: Linux `arm64` cannot run `crow-build` without x86_64 emulation because Google does not publish Linux `arm64` `aapt2` or `adb` binaries. `crow setup` and `crow doctor` fail fast on `linux/aarch64` naming those exact missing binaries.

### Baseline (Before Small-Machine Memory Profile)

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

### After Small-Machine Memory Profile & Headless Device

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
