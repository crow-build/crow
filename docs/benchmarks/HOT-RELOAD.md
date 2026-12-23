# `crow dev` hot reload

How long an edit takes to show up in a running app, and whether the app's state survives it.

**On a real phone (Redmi Note 11 Pro 5G, Snapdragon 695), an edit shows up in about 0.6 s (median 616 ms over 20 runs, 558–764 ms), and the app's state survived every reload.** The emulator numbers below describe the same loop's shape; only the phone numbers are a performance claim (AGENTS.md).

Those runs edited a string and compiled it. Since 2026-12-23 such an edit isn't compiled at all ([below](#edits-that-only-change-literals)); the phone hasn't been measured with that yet.

## Setup

- **App:** `apps/showcase`, built and installed by `crow run` (crow-build, a hot-reload debug build), with a `crow dev` session watching its sources. The dev agent starts by itself (`CrowDevAgentStarter`).
- **Devices:**
  - **Phone:** Xiaomi Redmi Note 11 Pro 5G (`2201116SG`), Snapdragon 695 (`SM6375`), Android 13 (API 33, MIUI V816), over USB.
  - **Emulator:** `sdk_gphone64_arm64`, API 37.
- **Host:** Apple M1 Pro, OpenJDK 21.0.2.
- **Edit:** a string literal in `ExploreGallery` (`studios/MainShell.kt`). The delta is 1 class, about 58.7 KB of DEX.
- **State:** two pull-to-refresh gestures first, so `ExploreGallery`'s local `refreshCount` signal shows "Pull-to-Refresh triggered 2×". Each reload remounts `ExploreGallery`, and the check is whether it still says 2×.

**What's measured:**
- **Edit to UI:** from writing the file to the new text appearing in the app's UI tree. [measure.py](../../benchmarks/hot-reload/measure.py) polls the agent every 10 ms; the next frame draws it.
- **Breakdown:** the `crow dev:` line the daemon logs for each reload: compile, diff, dex, push and apply. **Push is the round trip to the device and includes apply**, which the agent times on the device (loading the delta DEX, then remounting on the main thread). Push minus apply is the transfer over `adb forward`.
- **Watcher wait:** edit to UI minus the daemon's reload time. It's mostly the file watcher noticing the save, plus the polling (over USB on the phone).
- **State kept:** whether the state text is in a tree dump taken one second after the edit showed up.

**Raw data:**
- **Phone** (2026-11-28): [hot-reload-showcase-phone-2026-11-28.jsonl](hot-reload-showcase-phone-2026-11-28.jsonl), two batches of 10 runs. The app was restarted before batch 1, so its first run includes the first reload into a fresh process; batch 2 followed straight after. The host was busy (load average 20 and 16, recorded per row).
- **Emulator, before** (JDK `WatchService`, 2026-11-27): [hot-reload-showcase-emulator-2026-11-27.jsonl](hot-reload-showcase-emulator-2026-11-27.jsonl), 10 runs.
- **Emulator, after** (`SourceWatcher`, 2026-11-28): [hot-reload-showcase-emulator-2026-11-28.jsonl](hot-reload-showcase-emulator-2026-11-28.jsonl), two batches of 10 runs. Batch 1 started right after the emulator booted, with the host busy (load average about 10); batch 2 followed straight after.

## Results

Medians, with the range in brackets.

| | **Phone** (20 runs) | Emulator, before | Emulator, after, batch 1 | Emulator, after, batch 2 |
|---|---|---|---|---|
| **Edit to UI** | **616 ms** (558–764) | **1,969 ms** (1,345–3,188) | **899 ms** (595–1,822) | **559 ms** (468–790) |
| Watcher wait | 127 ms (84–145) | 1,497 ms (707–1,951) | 83 ms (57–104) | 83 ms (63–112) |
| Reload (daemon) | 499 ms (427–671) | 497 ms (423–1,237) | 811 ms (530–1,745) | 482 ms (405–694) |
| …compile (warm K2) | 259 ms (233–449) | 336 ms (309–1,003) | 597 ms (390–1,483) | 346 ms (298–524) |
| …dex (D8 delta) | 72 ms (51–140) | 91 ms (59–159) | 131 ms (81–240) | 88 ms (62–120) |
| …push (round trip, includes apply) | 110 ms (66–137) | 19 ms (13–49) | 23 ms (18–35) | 16 ms (12–20) |
| ……apply (on the device) | 102 ms (57–128) | 15 ms (11–32) | 20 ms (15–27) | 12 ms (10–18) |

- **State:** kept in all 20 phone runs and all 30 emulator runs.
- **On the phone, applying the reload costs about 100 ms, eight times the emulator.** Transferring the 58.7 KB delta over USB takes only about 8 ms (push minus apply). The rest is the phone itself: loading the delta DEX on a mid-range CPU, then remounting `ExploreGallery` on the main thread.
- **Compile and dex run on the host,** so they match the emulator's (the phone's compile median is lower than emulator batch 2's because the host was less loaded at that moment, not because of the device).
- **The watcher wait is about 45 ms longer on the phone** than on the emulator. Each poll of the agent's UI tree goes over USB and is dumped on the phone's main thread; the two haven't been timed apart.
- **The UI tree can be caught mid-remount.** In 1 of 20 runs the first dump that showed the new text didn't yet have the "triggered 2×" pill; a dump a second later had it, still at 2×. The agent dumps the tree on the main thread between messages, so it can run after the remount and before the next frame's layout, which is when the lazy list composes its items again. The screen only draws after that layout, so this most likely never shows as a frame, but that hasn't been checked frame by frame.

**Where the time goes on a phone:** compile about 260 ms, dex about 70 ms, apply on the device about 100 ms, and the watcher plus polling about 130 ms.

### Measurement fixes found by the phone run

The first two phone batches exposed two bugs in `measure.py`. Their data was dropped and the batches rerun:

- **State was checked on the first dump that showed the edit,** which can be the mid-remount tree above, so a kept state was reported lost. It's now checked on a settled dump, and the first dump's answer is kept as `stateInFirstDump`.
- **"… reload 1" is a substring of "… reload 10",** so a batch started straight after another one could match the previous batch's last edit and report 15 ms. Edits are now bracketed ("[reload 1]"), and the script waits for its restore to reach the app before it exits. The emulator data isn't affected: its batch 2 started after the restore had landed (first run 790 ms).

## Edits that only change literals

An edit that only changes text, numbers, booleans or characters inside `@Ui` components is sent to the app as new values: no compile, no dex. The components that hold them remount with their state kept. How it works: [HOT-RELOAD-STATE.md](../proposal/HOT-RELOAD-STATE.md#3-edits-that-only-change-literals).

Emulator, 2026-12-23, medians of 10 runs with the range in brackets, on a busy host (load average 10 to 16), so this shows the shape and isn't a performance claim. Raw data: [hot-reload-showcase-emulator-2026-12-23.jsonl](hot-reload-showcase-emulator-2026-12-23.jsonl).

| | Compiled (`mode=compile`) | Only a literal (`mode=instant`) |
|---|---|---|
| **Edit to UI** | **894 ms** (614–1,280) | **139 ms** (106–182) |
| Reload (daemon) | 726 ms (504–1,152) | 16 ms (10–31) |

State was kept in all 20 runs. Of the 139 ms, about 120 are the file watcher and the script's polling.

### A faster file watcher (2026-12-23)

On macOS the JDK has no native file events, so `SourceWatcher` looks for changes itself. It used to look at every file each 50 ms, then wait for the first look at least 30 ms after the change to be sure the save had finished. Now it also looks at the 32 files edited last each 10 ms, and a single file only has to be unchanged for 10 ms. Several files, or an empty one that an editor may still be writing, still wait 30 ms.

Instant edits on the emulator, 20 runs per watcher in alternating batches of 10 (load average 8 to 20). Raw data: [hot-reload-showcase-emulator-2026-12-23-watcher.jsonl](hot-reload-showcase-emulator-2026-12-23-watcher.jsonl).

| | Before | After |
|---|---|---|
| **Edit to UI** | **118 ms** (92–158) | **68 ms** (42–92) |
| Reload (daemon) | 13 ms (10–35) | 12 ms (9–35) |

State was kept in all 40 runs. The daemon's CPU time while nothing is edited is about the same (0.88 s and 0.94 s in 20 s), and the quick looks stop after five minutes without a change.

## Next

- **The phone,** with both modes.
- **Apply on the phone** (about 100 ms) is now as large as dex plus transfer. Timing the DEX load and the main-thread remount separately in `CrowDevAgent.applyDeltaDex` would show which one to attack.
- **Compile time** (about 260–350 ms warm) is still the biggest single cost.
- **Large projects:** the 50 ms scan, and the last look before a reload, read every source file's modification time. That takes about 0.5 ms for showcase, 7 ms for 1,000 files and 33 ms for 5,000 (M1 Pro). FSEvents through JNI, or a scan that only reads directories that changed, would remove that cost on macOS.
- **A faster phone** (a current flagship) would show how much of apply is the device.

## Reproduce

1. **Publish and install:**

   ```bash
   gradle publishToLocalStaging :crow-build:installDist
   cd crow-cli && cargo build
   ```

2. **Prepare a copy of showcase.** Its `crow.jsonc` needs this, until in-repo builds can find Crow's modules without it:

   ```jsonc
   "repositories": ["file://<repo>/build/local-maven-repo", "google", "mavenCentral"]
   ```

3. **Run and watch it** (to keep a separate daemon from your usual one, set `CROW_HOME` to a short path, since its Unix socket path must fit in 104 characters, and `CROW_DAEMON_CP=<repo>/crow-build/build/install/crow-daemon/lib/*`; if the first command times out waiting for a cold daemon, run it again):

   ```bash
   crow run --project <copy> -s <device>
   crow dev --project <copy> -s <device>
   adb -s <device> forward tcp:19876 localabstract:crow-dev:crow.showcase
   ```

   The last line is for the script: `crow dev` talks to the app without a forwarded port.

4. **Set up the state:** pull to refresh twice.

5. **Measure:**

   ```bash
   python3 benchmarks/hot-reload/measure.py <copy>/src/main/kotlin/crow/showcase/explore/MainShell.kt "120 Hz Android-Native · Pull to refresh" "Pull-to-Refresh triggered 2×" <CROW_HOME>/daemon.log out.jsonl 10 device=<name> mode=instant
   ```

   Run it again with `mode=compile` for edits that have to be compiled.
