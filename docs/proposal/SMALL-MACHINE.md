# Proposal: Crow on a Small Linux Machine

Status: **draft for review** (founder request 2026-12-14) · Touches: `crow-cli/`, `:crow-build` (daemon, headless worker, MCP, release), `:crow-live`, `:crow-live-android`, `crow-ui-test`, site docs · Refines: [BUILD-PATHS.md](BUILD-PATHS.md) §7, [TOOLING.md](TOOLING.md), [DX-TESTING-0.1.1.md](DX-TESTING-0.1.1.md), [AGENT-BRIDGE.md](AGENT-BRIDGE.md)

---

## 1. Goal

A coding agent on a cheap Linux VM (a 1 GiB Fly machine, a small Hetzner box, a CI runner) can create a Crow app, build it, **run it, look at it, tap through it, hot-reload it**, verify it on a real phone when one is available, and **publish it to Google Play**, with no emulator, no Gradle, and no desktop. One install line, one setup line.

The founder's informal test (2026-12, not recorded): a small app worked on a 512 MiB Fly machine while swapping ~2 GiB; 1 GiB was "almost good enough". Phase 0 measures this properly.

## 2. Decision in one paragraph

The agent's device on a small machine is a **headless device**: the app's real `Application` and launcher activity running inside Crow's existing Robolectric native-graphics worker (real Android framework code, real Skia/Minikin text, real HWUI rendering), kept alive as a session, driven by the **same `LiveProtocol` and AgentBridge** the on-device `CrowDevAgent` speaks, so every existing tool (`crow_snapshot`, `crow_act`, `crow_screenshot`, `crow_hot_reload`, `crow_inspect_signals`, `crow_trace`, `crow inspect`) works against it unchanged. A real phone joins through standard adb (a remote adb server over SSH, or wireless debugging over a tailnet), never through a new Crow relay. Release builds and Play uploads move onto `crow-build` (AAB + `crow publish`) because Gradle + AGP doesn't fit in 1 GiB. A small-machine memory profile makes the daemon and worker fit, measured.

This is not a desktop renderer and doesn't break [VISION.md](../VISION.md): the headless device runs Android's own framework classes and HWUI, the same runtime `crow test` and `crow preview` already use. Nothing in `crow-ui` changes for it.

## 3. What exists today on Linux

| Piece | State on a Linux VM |
|---|---|
| `crow` CLI | Static Linux x64 and arm64 builds ship with each release; `install.sh` works. |
| `crow setup` | Installs JDK 21 (Temurin) and SDK packages through Google's `android` CLI (`linux_x86_64`, `linux_arm64`); offers an emulator, which a VM without KVM can't run. |
| `crow-daemon` | Builds debug and release APKs (aapt2, warm K2, in-process D8/R8, signing). **No JVM memory flags at all**: on 1 GiB the JVM's default max heap is 256 MiB (25 % of RAM). |
| `crow test`, `crow preview --out` | Robolectric SDK 34, `graphicsMode=NATIVE`, in a forked `HeadlessWorker` (~350 MiB peak RSS). PNGs come from a **software** canvas: AGSL shaders, `RenderEffect` and glass draw their fallbacks. |
| `HeadlessApp.agent()` | AgentBridge over a headless host, but only inside a test, for one composable root, not the app. |
| MCP / `crow inspect` | Every runtime tool talks to an on-device `CrowDevAgent` through `adb forward`. No device, no tools. |
| Ship | AAB only through Gradle + AGP (BUILD-PATHS step 5). No Play upload anywhere. |

So the pieces are there; the gaps are a long-lived headless app session, real-pixel rendering in it, memory discipline, a Gradle-free AAB, and publishing.

## 4. Design

### 4.1 The headless device

`crow dev --headless` (and the MCP equivalent) builds the app for the JVM, as `crow test` does, then starts a **session**: a forked worker JVM that boots Robolectric once, creates the app's `Application`, launches its launcher activity (`CrowMainActivity` or the handwritten one from the merged manifest) through `Robolectric.buildActivity(...).setup()`, and keeps it alive.

- **Transport.** The worker serves `LiveProtocol` v2 on a Unix-domain socket `$CROW_HOME/sessions/<id>.sock` (directory `0700`, socket `0600`). The device agent's trust model is "only adb and the app's own UID may connect, because it loads code"; on a VM the equivalent is "only this user". No TCP port, no token to leak. The daemon and CLI connect to it directly; JDK 16+ has `UnixDomainSocketAddress`.
- **One agent, two hosts.** `CrowDevAgent`'s command handling moves behind two small seams inside `crow-live-android`: `AgentTransport` (abstract socket on device, Unix socket headless) and `CodeLoader` (`InMemoryDexClassLoader` on device, a JVM class loader headless). The inspectors, AgentBridge handlers and act paths are shared, so a fix on one target is a fix on both. `crow-live-android` stays a debug-only Android library; nothing reaches release APKs.
- **Clock.** Robolectric's paused looper is driven by a pump thread: by default the virtual clock follows wall time while idle (so network timeouts, debounces and auto-advancing UI behave), and every agent action ends in **settle**: main looper idle, no running motion (AgentBridge's existing `@CrowMotionSpi` settling), no in-flight `crow-query` fetches or image decodes, bounded by a timeout that reports what was still busy. `crow_session` can freeze the clock and step it (`advance 16ms`) for frame-exact captures.
- **Pixels.** Screenshots use the same path as the device (`WindowCapture` → `PixelCopy`) with Robolectric's `robolectric.pixelCopyRenderMode=hardware`, which renders through HWUI's host build instead of `View.draw` on a software canvas. Phase 0 proves AGSL, `RenderEffect` blur and Lens glass render there; whatever doesn't is listed in the fidelity contract and drawn as today's fallback, never silently.
- **Hot reload.** The warm K2 compile is the same; the headless path skips D8 and hands `.class` bytes to `CodeLoader`, which defines them in a child of the sandbox class loader and calls `HotRegistry.reload(...)` as the device does. Resource or manifest edits rebuild resources and **recreate** the activity with its saved state (`ActivityController.recreate()`), which is what a configuration change does on a phone.
- **App data.** Files, `crow-store` databases (host SQLite through Robolectric) and preferences live under the session directory, so they survive hot reloads and recreation. `crow_session reset` is a fresh install; `restart` is a process death with saved state.
- **Logs and crashes.** `android.util.Log` and stdout/stderr stream to `crow dev` and `crow_logs`. An uncaught exception marks the session `crashed` with the stack trace; frames map straight to source because headless classes are never shrunk.

**Fidelity contract** (printed by `crow dev --headless` and in the docs; an agent must know what it is looking at):

| Real | Simulated | Absent |
|---|---|---|
| Layout, text shaping and fonts, signals, routing, DI, saved state, `crow-store`, `crow-query` (real host network), image decoding, themes, dark mode, locale and RTL, font scale, density, AgentBridge semantics and redaction | Window size, insets, cutout and system bars (from a device profile); permissions (grant/deny policy per session); clock; connectivity state | GPU timing and every performance number; the IME (text goes in through AgentBridge `type`); camera, microphone, sensors, media playback; other apps (external intents are logged with their extras); WebView; Play services |

Device profiles: `--device phone` (411×914 dp, 2.625×, default), `tablet`, `foldable`, `small`, or `--size WxH --density D`. Dark mode, locale and font scale are session settings an agent can flip without restarting.

**Performance numbers from a headless device are refused**, not just discouraged: `crow_trace` against a headless session returns reactive counts (runs, writes, invalidations) but no frame times.

### 4.2 The agent's surface

- **MCP.** Runtime tools gain `target` (`"headless"`, `"device"`, or a device serial). Omitted, it is the project's only live session, and an error listing the sessions if there are two. `host`/`port` stay for the device path. New tools: `crow_session` (start, stop, reset, restart, configure device/dark/locale/fontScale/permissions, freeze/advance clock) and `crow_logs`. `crow_screenshot` already returns an MCP image block, so a multimodal agent sees the screen in its context.
- **CLI, for agents without MCP** (Codex-style shell agents): `crow inspect snapshot [--text … --kind …]` prints the semantic AgentBridge snapshot; `crow act tap "Sign in"`, `crow act type "Email" "a@b.c"`, `crow act scroll down`, `crow act back`, and `crow act --steps steps.json` for a batch; `crow inspect screenshot --out shot.png`. Every one takes `--json` and `--target`.
- **Record to a test.** `crow_session export-test` turns the AgentBridge steps of the session into a `HeadlessApp` test (`src/test/kotlin/.../<Name>FlowTest.kt`) so what the agent verified once becomes a regression `crow test` runs forever.

### 4.3 A real phone, from the VM

The dev agent loads code, so its trust boundary stays adb's (BUILD-PATHS §5). No Crow relay, no new listener on the phone. Two standard routes, both documented and checked by `crow doctor`:

1. **Remote adb server (recommended).** The phone is on USB at the user's desk; the laptop runs `adb start-server`; `ssh -R 5037:localhost:5037 vm` (or `fly ssh console` with the same forward) exposes it; on the VM, `ADB_SERVER_SOCKET=tcp:localhost:5037`. Crow's `AdbRunner` passes the environment through, so `crow run`, `crow dev` and every runtime tool work unchanged. Works with cellular phones, sleeping Wi-Fi, anything USB works with.
2. **Wireless debugging over a tailnet.** Phone and VM on one tailnet (Tailscale, WireGuard), `adb pair` then `adb connect`. No laptop needed; the phone must stay on Wi-Fi with wireless debugging on.

`crow doctor` reports which route is active, adb client/server version skew, and round-trip latency. `crow dev --device <serial>` with a remote device is the final check before release; the headless device is the inner loop.

### 4.4 Fitting in 1 GiB

Nothing here is a claim yet; Phase 0 measures, Phase 1 sets the numbers.

- **Memory profile.** The CLI reads the cgroup v2 limit (`memory.max`) or `/proc/meminfo` and picks `small` below ~1.5 GiB, `standard` above; `crow.jsonc` can't set it (it's the machine's property), `CROW_MEMORY_PROFILE` can. `small` launches the daemon and worker with an explicit `-Xmx`, `-XX:+UseSerialGC`, bounded `ReservedCodeCacheSize`, `MaxMetaspaceSize` and `-Xss`, two JIT compiler threads, and heap shrink ratios that return memory after a build. Exact values come from Phase 0, per JVM, and are tested by a JVM-flags unit test.
- **One heavy job at a time.** In `small`, the daemon serializes K2 compile, R8 and resource linking, and pauses the headless session's clock while R8 runs. The session isn't killed: its heap is idle, and the kernel can page it.
- **Shared class data.** The daemon and worker start with an AppCDS archive (`-XX:+AutoCreateSharedArchive -XX:SharedArchiveFile=$CROW_HOME/cds/<classpath-hash>.jsa`, JDK 19+): faster cold starts, and the read-only class metadata pages are shared between the two JVMs.
- **Idle release.** After a configurable idle time (default 15 min in `small`), the daemon drops the warm K2 session and returns heap to the OS; the next edit pays one cold compile.
- **Swap is a safety net, not the plan.** `crow doctor` warns on `small` without swap and prints the platform's one-liner (Fly: `swap_size_mb` in `fly.toml`). The target is a dev loop that doesn't touch swap on 1 GiB, and a release build that may.
- **CPU.** Fly's shared CPUs are throttled under sustained load; Phase 0 measures `shared-cpu-1x` vs `-2x` so the docs recommend the cheapest one that keeps a warm edit-to-screenshot under its budget.

### 4.5 Setup on a fresh VM

```bash
curl -fsSL https://crow.build/install.sh | sh
crow setup --headless        # JDK 21, build-tools, platform, Robolectric runtime; no emulator, no system image
crow new my-app && cd my-app
crow dev --headless
```

`crow setup --headless` installs the minimum: JDK 21, `build-tools` and one `platforms;android-NN` (accepting the SDK license interactively, or with `--accept-licenses` for agents, which prints the license text it accepted), and pre-fetches the SHA-pinned Robolectric runtime so the first `crow dev --headless` doesn't stall on a 300 MB download. `platform-tools` (adb) only with `--device`. It reports disk use at the end (expected around 1.5 GB with the JDK, SDK, Robolectric and Maven cache; Phase 0 records it).

**Architectures.** Linux x86_64 is the supported baseline. Linux arm64 (Hetzner CAX, Graviton, Apple-silicon Docker) is supported only where both Google's `aapt2` and Robolectric's native runtime exist for it; Phase 0 checks, and `crow doctor` names the exact missing binary rather than failing later.

**Container image and recipes.** `ghcr.io/crow-build/crow:<version>` (JDK, CLI, daemon jars, minimal SDK, Robolectric runtime; caches on a mounted volume) plus a site page with a Fly recipe (`fly.toml` with a volume for `~/.crow` and `~/.m2`, swap, auto-stop) and a plain-VM recipe.

### 4.6 Shipping from the VM

Gradle + AGP stays the path for Android Studio and anything AGP-only. On a small machine it is not an option (a Gradle daemon, a Kotlin daemon and AGP need well over 1 GiB; Phase 0 records the number), so `crow-build` gets a release lane, answering BUILD-PATHS §7's open question with "keep it, and finish it":

- **`crow build --release --bundle`** → signed `.aab`: `aapt2 link --proto-format`, R8 (already in-process, with `mapping.txt`), the module zip, `bundletool` as a library (SHA-pinned, downloaded once, like R8), and JAR signing with the JDK's `jarsigner`. `checkBuildParity` grows a bundle comparison against `gradle bundleRelease` (`bundletool dump manifest`, resources, dex classes, native libs, `BundleConfig`), with the same "list every difference with a reason" rule. `crow build --release --apks` gives a universal APK for installing on a remote phone.
- **Keys.** `crow keys new` makes an upload keystore with the JDK's `keytool` and prints where it lives and what to back up. Release signing reads the same `CROW_RELEASE_*` variables and `keystore.properties` the Gradle path does, plus `CROW_RELEASE_STORE_BASE64` for secret stores that only hold strings (`fly secrets set`).
- **`crow publish [--track internal|closed|open|production] [--draft] [--notes file]`** uploads through the Google Play Developer API v3: service-account JWT (RS256 with the JDK's crypto, no Google client libraries), `edits.insert` → resumable `edits.bundles.upload` → `edits.deobfuscationfiles.upload` (R8 mapping) → `edits.tracks.update` → `edits.commit`. `--version-code auto` asks Play for the highest uploaded code and adds one. Credentials: `CROW_PLAY_SERVICE_ACCOUNT` (JSON text) or `CROW_PLAY_SERVICE_ACCOUNT_FILE`, never `crow.jsonc`.
- **What Play still needs from a human, stated in `crow publish`'s errors and the docs:** creating the app and its store listing in Play Console, linking the service account, the first upload where Play requires it, content rating and data-safety forms, and (new personal accounts) the closed-test period before production. `crow publish` detects each of these from the API's error and says which Console page fixes it.

## 5. What we don't do

- **Run an emulator on the VM.** It needs KVM, which Fly machines and most small VMs don't expose, and 2+ GiB of RAM: the opposite of the goal.
- **A Crow relay to phones.** It would put a remote code-loading endpoint on users' phones. adb already solves transport and authentication.
- **Cloud device farms in v1.** Firebase Test Lab and similar fit release smoke tests on many devices; a later `crow test --lab` can come once the headless and remote-device paths are solid.
- **Headless performance numbers.** See the fidelity contract.

## 6. Plan

Each phase is its own branch, verified per AGENTS.md; measurements are on real Fly machines with raw `.jsonl` under `docs/benchmarks/`.

0. **Measure and spike.** On Fly `shared-cpu-1x` 512 MiB, 1 GiB, 2 GiB and `shared-cpu-2x` 1 GiB (x86_64), plus one arm64 box: record peak RSS per process, swap, and wall time for `crow setup`, `crow new`, first and warm `crow build`, a warm edit's compile, `crow test`, `crow preview`, `crow build --release`, and `gradle bundleRelease` on the same app. Spikes: (a) `pixelCopyRenderMode=hardware` renders showcase's shader, blur and glass screens, compared with the phone pixel by pixel; (b) launching the real activity in the worker; (c) defining hot-reloaded classes under Robolectric's sandbox loader; (d) aapt2 and Robolectric natives on linux arm64. **Done when** [SMALL-MACHINE.md](../benchmarks/SMALL-MACHINE.md) holds the table and each spike's verdict, and Phase 1's budgets are set from it.
1. **Small-machine profile and setup.** Memory profile, JVM flags, one-heavy-job scheduling, AppCDS, idle release, `crow setup --headless`, `crow doctor` memory/swap/arch/disk checks. **Done when** the warm dev loop on Fly 1 GiB stays under its Phase 0 budget without swapping, measured before and after.
2. **Headless device.** Sessions, Unix-socket `LiveProtocol`, the agent seams, clock and settle, hardware screenshots, logs and crashes, JVM hot reload and recreate, MCP `target`/`crow_session`/`crow_logs`, CLI `crow act` and `crow inspect snapshot`. **Done when** an agent on Fly 1 GiB creates an app, opens three screens, hot-reloads an edit keeping state, and its screenshots match the phone's within the Phase 0 tolerance on showcase.
3. **Remote phone.** `ADB_SERVER_SOCKET` passthrough tests, `crow doctor` route detection, docs for both routes. **Done when** `crow dev` on a Fly machine hot-reloads onto the founder's phone (`80005de64a22`) through the SSH route, measured.
4. **Ship lane.** `--bundle`, bundle parity in `checkBuildParity`, `crow keys`, `crow publish`. **Done when** a test app goes from a Fly 1 GiB machine to a Play internal track (needs the founder's Play account and a test app; asked for at that point).
5. **Polish.** `crow_session export-test`, the container image, the site page and recipes, a skill section in `crow-testing` on driving a headless device.

## 7. Open questions

- **Name.** `crow dev --headless` follows VISION's "headless means rendering without a device". Alternatives: `crow dev --target headless`, or a `crow device` noun. Recommendation: `--headless` flag, `target: "headless"` in MCP.
- **Default render mode.** Hardware PixelCopy for every headless screenshot (closer to the phone) or software for speed? Recommendation: hardware, unless Phase 0 shows it costs more than ~100 ms or ~100 MiB.
- **Does the headless device replace `crow preview`'s worker?** Previews could become sessions showing one composable. Recommendation: not now; share the render path only.
