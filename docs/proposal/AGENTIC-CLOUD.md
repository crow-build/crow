# Proposal: Agentic App Development on a Small Cloud Machine

Status: **ready to build** after four Gemini review rounds (founder request 2026-12-14; Gemini reviews: [round 1](reviews/agentic-cloud-gemini-1.md), [round 2](reviews/agentic-cloud-gemini-2.md), [round 3](reviews/agentic-cloud-gemini-3.md)) · Touches: `crow-cli/`, `:crow-build` (daemon, headless worker, MCP, release), `:crow-live`, `:crow-live-android`, `:crow-agent-bridge` (`waitFor`), `:crow-store` (`flushAll()`), site docs · Amends: [BUILD-PATHS.md](BUILD-PATHS.md) §1, §7 · Refines: [TOOLING.md](TOOLING.md), [DX-TESTING-0.1.1.md](DX-TESTING-0.1.1.md), [AGENT-BRIDGE.md](AGENT-BRIDGE.md)

---

## 1. Goal

**Full agentic Android app development on a small cloud machine.** A coding agent on a cheap Linux VM (a 1 GiB Fly machine, a small Hetzner box, a CI runner) takes an app from `crow new` to Google Play: it builds, **runs, looks at, taps through and hot-reloads** the app, checks it on a real phone when one is around, and **publishes** it. No emulator, no Gradle, no desktop, nothing for a person to install or configure along the way.

Two bars, both measured:

- **Ready for agents.** A fresh machine is one command from an agent's first useful call; the project an agent opens already tells it how to see and drive the app; every runtime tool answers in a form an agent can act on without a second call.
- **Fast on cheap hardware.** The agent's loop (act, look, edit, look again) is fast enough that the agent, not Crow, is the slow part, on a machine that costs a few dollars a month and sleeps when idle.

The founder's informal test (2026-12, not recorded): a small app worked on a 512 MiB Fly machine while swapping ~2 GiB; 1 GiB was "almost good enough". Phase 0 measures it properly, **with the coding agent running on the same machine**, since that's the real workload.

## 2. Decision

- **Agent-ready by default**: `crow setup --headless` leaves a warm machine; `crow new` writes the agent's MCP config and instructions; tools return results sized and shaped for models (§5.0).
- **The agent's device is a headless device**: the app's real `Application` and launcher activity running in Crow's Robolectric native-graphics worker (Android's own framework classes, HWUI, Skia, Minikin), kept alive as a session and driven by the same `LiveProtocol` commands and AgentBridge the on-device `CrowDevAgent` serves. `crow_snapshot`, `crow_act`, `crow_screenshot`, `crow_hot_reload`, `crow_inspect_signals` and `crow inspect` work against it unchanged.
- **A real phone joins through adb**, with the daemon speaking adb's own protocol to the device socket, so a phone on a laptop's USB or on a tailnet works from the VM. No Crow relay.
- **Release builds and Play uploads move onto `crow-build`** (AAB + `crow publish`), within a stated boundary, because Gradle + AGP doesn't fit in 1 GiB. AGP stays for Android Studio and everything outside the boundary.
- **A small-machine memory profile** keeps at most one heavy JVM busy at a time, checkpoints the headless session instead of holding it through heavy jobs, and lets the daemon exit when idle.

This isn't a desktop renderer and doesn't break [VISION.md](../VISION.md): it runs Android's framework and HWUI, the runtime `crow test` and `crow preview` already use. `crow-ui` doesn't change for it.

## 3. Evidence so far

Spikes run 2026-12-14 on the founder's Mac (Robolectric 4.18.1, JDK 17, `crow-ui` test classpath). They are feasibility checks, not performance claims; Phase 0 repeats them on Linux with raw data.

| Spike | Result |
|---|---|
| `PixelCopy` of an activity window, AGSL `RuntimeShader` + `RenderEffect` blur | Renders both through HWUI's host build (shader pixels exact, blur edges blended). ~20–35 ms per 320×414 capture after warm-up. |
| A real `CrowActivity` with `ShaderBrush`, `Modifier.blur`, Lens `Modifier.glass`, **SDK 34** | **Crashes**: Robolectric SDK 34's host Skia rejects the glass shader (`'color' is not a valid layout qualifier`). Phones accept it. |
| The same activity, **SDK 35** | Renders shader, blur and glass (frost, rim, refraction). Launch ~1.2 s in a warm sandbox, full-resolution 1233×2742 capture 147 ms, ~100 MB heap used. |
| A class defined by a plain child `ClassLoader` under `SdkSandboxClassLoader` (the hot-reload shape) calling `Log`, `SystemClock`, `Bitmap`/`Canvas` | Works: Robolectric's `Log` shadow captured it, `SystemClock` read the virtual clock, native drawing produced the right pixel. App classes aren't instrumented by Robolectric, so a reloaded class needs no instrumentation pass. |

So the headless device pins **SDK 35**: its jar runs on Java 17 (the daemon's minimum), unlike SDK 36. `crow test` and `crow preview` move to 35 with it, so one 197 MB runtime is downloaded instead of two and glass works in all three; `RobolectricToolchain`'s guard, which demands Java 21 from SDK 35 on, moves to 36.

## 4. What exists today on Linux, and what's broken

| Piece | State |
|---|---|
| `crow` CLI | Static Linux x64 and arm64 builds; `install.sh` works. |
| `crow setup` | Installs JDK 21 and SDK packages through Google's `android` CLI; offers an emulator a VM without KVM can't run; licenses aren't shown to non-interactive callers. |
| `crow-daemon` | Debug and release APKs (aapt2, K2, in-process D8/R8). **No JVM memory flags** (1 GiB → 256 MiB default max heap); the worker gets none either. The idle watchdog never fires while `crow mcp` is attached ([CrowDaemonServer.kt:407](../../crow-build/src/main/kotlin/crow/build/daemon/CrowDaemonServer.kt)). |
| Release lane | **Bug: `crow build --release` without credentials signs with the debug keystore, silently** ([AndroidBuildPipeline.kt:1378](../../crow-build/src/main/kotlin/crow/build/android/AndroidBuildPipeline.kt)); `CROW_RELEASE_*` is read only with a configured env prefix, and plain `keystore.properties` never. `--minify` defaults to off. R8 runs with 10 keep lines instead of `proguard-android-optimize.txt`. Library Java resources aren't packaged. No AAB. |
| `crow test`, `crow preview --out` | Robolectric SDK 34 `NATIVE` in a forked `HeadlessWorker`; PNGs from a software canvas (shaders and glass draw fallbacks). |
| MCP, `crow inspect` | Every runtime tool needs an on-device `CrowDevAgent` reached through `adb forward`, which binds on the adb server's host. |
| Publish | Nothing. |

The signing bug ships in 0.1.x today; it gets fixed first, on its own branch, whatever happens to the rest (§7, step 1).

## 5. Design

### 5.0 Ready for agents, and fast

**Nothing to set up by hand.**

- `crow new` writes, beside the skills it already installs, what each agent reads to find Crow, all with the portable command `crow` and no machine paths: `AGENTS.md` (the loop: start the headless device, `snapshot`, `act`, `screenshot`, edit, `crow test`, `crow publish`; and "set a real `--package` before the first release"); `CLAUDE.md` containing `@AGENTS.md`; `.mcp.json` with the `crow` server; `.claude/settings.json` enabling that server, so a non-interactive Claude Code session doesn't stop at an approval prompt; `.codex/config.toml` with the same server. A test pins each file against its agent's documented format.
- `install.sh` links `crow` into `/usr/local/bin` when it can write there (agents spawn MCP servers without a login shell, so `~/.crow/bin` on a profile `PATH` isn't enough); the recipes set `PATH` where it can't.
- `crow setup --headless` also resolves the dependency lock of a freshly scaffolded app for each `crow new` design-system choice, so `crow new && crow dev --headless` downloads nothing.
- No boot service: the first call after a wake starts the daemon lazily and restores the session from its checkpoint (§5.1). On Fly, `auto_stop_machines = "suspend"` keeps RAM across sleeps, so the daemon and session are simply still there. **Fly suspend refuses machines with swap**, so the recommended machine is the smallest that runs the loop *without* swap (§5.4). Fly suspends only through its proxy, when the last connection to a service closes, so the recipe exposes the machine's way in (SSH as a direct TCP service, which also carries `ssh -R` for a remote phone, or the agent host's own port) as a Fly service. The machine stays awake only while a client holds a connection through that service; `fly proxy` tunnels don't count. An agent meant to keep working after the user disconnects needs `auto_stop_machines = "off"` and a manual `fly machine suspend` when it's done; the recipe says which to choose.

**Built for the agent's loop.**

- **One call per step.** `crow_act` and `crow_hot_reload` return what the agent needs next: the settled semantic snapshot of what changed (nodes added, removed, changed) and, with `screenshot: true`, the image. Act, look and verify is one round trip; so is edit, reload and look. `crow_hot_reload` also notices resource and manifest edits and takes the checkpoint path itself (§5.1); when `crow dev --headless` is watching files too, both go through the project lock, so one edit reloads once.
- **Screenshots sized for models.** An agent's session renders at 1.5× density (411×914 dp → 617×1371 px): the same dp layout, about a third of a phone's pixels to draw, blur and encode, and close to the size vision models downscale to anyway. A session started with `--density 2.625` (or another device profile) renders like the phone, for fidelity checks. Image blocks returned to an agent are WebP (quality 85), encoded where the pixels are (`Bitmap.compress(WEBP_LOSSY)` in the worker or on the phone, since the JDK has no WebP writer); `--out` files are lossless PNG. `node: "<ref or text>"` crops to one element, resolved through AgentBridge's resolver, so an ambiguous, off-screen or hidden target is an error like any other act's. **Screenshots paint over secrets**, as snapshots already redact them; a picture mustn't leak what the tree hides. The capture path shared by the headless device and the phone collects, on the main thread, the window rectangles (clipped to ancestors) of every node in a secret or hidden subtree (`agentSecret`, `agentHidden`, password fields) across every `CrowView` in the window, including containers with no semantics of their own; the pixels are copied where each host copies them (off the main thread on a phone, on it headless) and the rectangles filled before cropping and encoding. Phones below API 30 encode lossy `WEBP` instead of `WEBP_LOSSY`.
- **Errors an agent can act on.** Every tool failure carries the structured `code`, `message` and `fix` the CLI already uses; a crash carries the source line; a refused act says which step and why.
- **No polling.** `crow_logs` takes a cursor, and AgentBridge gains `waitFor`: wait until text or a node of a kind appears (or disappears), watched through `SemanticWindow.watch` like `waitUntil`, skipping `agentSecret` and `agentHidden` subtrees, ending at the policy timeout. It follows AGENT-BRIDGE §8's wait rules (leading steps only, deadlines that don't reset, no firing while its match is inert under a modal) and matches against `SemanticWindow.root()` with §5's text folding, since plain text isn't in the snapshot. In a live session its deadline runs on wall time through a clock hook; `HeadlessApp.agent()` tests keep virtual time. `waitUntil` can't do this today: it resolves its target before waiting, so it only watches a value on something already on screen. `crow act wait "Welcome"` is `waitFor`.

**Speed targets for the loop**, on the machine Phase 0 recommends, measured warm and after ten minutes of sustained use (shared CPUs throttle once burst credit runs out). Phase 0 confirms or corrects each; then they become regression checks on that machine type:

| Step | Target |
|---|---|
| `crow_act` (a tap, its animation settled) + changed-snapshot | ≤ 150 ms |
| `crow_screenshot` (1.5×, WebP, masked) | ≤ 300 ms |
| Code edit → reloaded → screenshot | ≤ 2 s |
| Resource edit → checkpoint restore → screenshot | ≤ 8 s |
| `crow test` mid-session → next screenshot (checkpoint, test, restore) | the test's time + ≤ 6 s |
| First call after a Fly suspend | ≤ 2 s |
| First call after a cold start | ≤ 15 s |

### 5.1 The headless device

`crow dev --headless` builds the app for the JVM as `crow test` does, then starts a **session**: a forked worker JVM that boots one Robolectric SDK 35 sandbox from the app's merged manifest and resources, creates the app's `Application`, launches its launcher activity with `Robolectric.buildActivity(...).setup()`, and keeps it alive.

- **The main thread is a pump.** Robolectric's paused looper belongs to the sandbox's main thread, so that thread drives the session. The socket loop stays on its own thread and hands work to the main thread through a queue; anything that touches views (snapshots, screenshots, acts) runs there. Suspending work, such as an AgentBridge `act` that settles across frames, runs as a coroutine on the main dispatcher while the pump keeps running, so it can't deadlock waiting for a frame only the pump can produce.
- **Time.** Idle, the pump sleeps until the next command or the looper's next scheduled message (no CPU spent, no burst credit drained) and on waking advances the virtual clock by the wall time that passed, so timeouts and debounces behave. **While an act settles, the clock fast-forwards** in 16 ms frames with no wall sleep: a 300 ms transition settles in a few milliseconds. Fast-forward is capped at 2 s of virtual time per step, and in a headless session AgentBridge's settle uses the same cap (125 frames, instead of its on-device 600 frames and 3 s of wall time), so a long or retargeting spring ends the step at 2 s virtual instead of stalling it in real time; and the act's own deadline is measured on wall time, so skipped frames don't spend it. Main-thread timers due within the skipped time fire, as they would have on a phone during the animation; work on other threads and sockets keeps wall time, which the fidelity contract states. `waitFor` and `waitUntil` run on wall time, since what they wait for (a reply from the network) does. `crow_session` can also freeze the clock and step it (`advance 16ms`). The headless AgentBridge policy times out after 15 s, not the on-device five minutes.
- **The agent is shared, the host parts aren't.** `CrowDevAgent`'s command handling (inspectors, AgentBridge handlers, acts) is reused. Its transport and code loading become two interfaces in `crow-live-android`, `AgentTransport` and `CodeLoader`; the Android implementations stay there (abstract socket, `InMemoryDexClassLoader`), and the headless ones live in `crow-build`'s worker (Unix socket, JVM class loader), so `crow-live-android` gains no JDK 16+ API. `crow-build` is a JVM module and the app's classes live inside Robolectric's sandbox loader, so the worker reaches them as `WorkerMain` already does, by reflection and `java.lang.reflect.Proxy`: it implements the two interfaces that way, and calls `crow-store`'s `flushAll()` only when the app includes `crow-store`. `CrowDevAgentStarter` does nothing under Robolectric; the worker starts the agent itself.
- **Settle** is AgentBridge's: main looper idle, reactive flush, finite motion done, bounded by the fast-forward cap above. Network and image decodes aren't waited for (a streaming or polling app would never settle); an agent that needs data to arrive uses `waitFor` (§5.0). With the clock frozen, `act` refuses steps that need time to pass and says so, since real sockets keep wall time.
- **Pixels.** `PixelCopy` on the main thread, through HWUI (§3). The software canvas remains for `crow preview` until Phase 2 measures whether hardware should be the default everywhere.
- **What a phone gives an activity, the session gives it too.** A synthetic `WindowInsets` dispatcher from the device profile (status and navigation bars, cutout, IME when a field is focused); dark mode, locale and font scale through `ActivityController.configurationChange(...)` so `configChanges` behave as on a phone; a permission responder that answers `requestPermissions` from the session's grant/deny policy, so `awaitPermission()` returns.
- **Hot reload of code.** The warm K2 compile is unchanged; the headless path skips D8 and sends the changed `.class` files as one jar in a new `CMD_RELOAD_CLASSES` command (`LiveProtocol` gains it beside the dex command). `CodeLoader` defines them with the device path's own generation scheme (`HidingParentClassLoader` and its routes, which hide the delta's classes from the parent so a second edit of the same class gets the new one) and calls `HotRegistry.reload(...)` (§3, last row).
- **App data.** Robolectric points `ApplicationInfo`'s data directories at a temporary directory it deletes on exit; the worker points them at `<session>/app-data/` before `Application.onCreate()` instead. Files, `crow-store` files and preferences live there. `crow_session reset` is a fresh install; `restart` is process death with saved state.
- **Checkpoints.** Resource and manifest edits can't reach a live sandbox (its `AssetManager`, `PackageManager` and `R` are fixed at boot). So the session checkpoints: `onPause`, `onSaveInstanceState`, `onStop`; drain `QueuedWork` (pending `SharedPreferences.apply()`); flush every open `crow-store` (its `FileStoreBackend` writes on a daemon thread that a JVM exit would drop, so `crow-store` gains a registry of open stores and a `flushAll()`); call `Application.onTerminate()`; write the saved state as a parcel plus a `session.json` (device profile, dark mode, locale, font scale, permission policy, clock mode, launch intent). The worker exits, resources rebuild, and a fresh worker restores with `setup(savedBundle)`. If the saved state no longer restores (a saved type changed with the edit), the session launches clean and says so, never crash-loops. The same checkpoint serves heavy jobs and idle exit (§5.4): a session is cheap to stop and quick to bring back.
- **Logs and crashes.** `Log` and stdout/stderr stream to `crow dev` and `crow_logs`. An uncaught exception marks the session `crashed` with a source-mapped trace (headless classes are never shrunk); the next command offers `restart`.
- **Transport security.** The worker's Unix socket is private to `crow-daemon`: the CLI and MCP always talk to the daemon, which proxies, holds the project lock and schedules heavy jobs. The socket lives in `$CROW_HOME/sessions/` (created `0700`, verified owned by the user and not a symlink, before `bind`), or under `/tmp/crow-<uid>/` when the path would pass Linux's 108-byte `sun_path` limit, as `daemon.sock` already handles. The worker also requires a random per-session token, passed to it at fork, as `daemon.json` does for the daemon: directory permissions mean nothing to a process running as root in a container. Disconnects are detected with a selector, since NIO channels ignore `setSoTimeout`.

**Fidelity contract** (printed by `crow dev --headless`, in `crow_session` output, and in the docs):

| Real | Simulated | Absent |
|---|---|---|
| Layout, text shaping and fonts, signals, routing, DI, saved state, `crow-store`, `crow-query` (host network), image decoding, AGSL, blur, glass, themes, dark mode, locale and RTL, font scale, density, AgentBridge semantics and redaction | Window size, insets, cutout, IME inset (device profile); permissions (session policy); clock (main-thread time fast-forwards while an act settles; other threads keep wall time); connectivity | GPU timing and every performance number; the keyboard itself (text goes in through `type`); camera, microphone, sensors, media playback; other apps (external intents are logged with extras); WebView; Play services |

Device profiles: `--device phone` (411×914 dp, default), `tablet`, `foldable`, `small`, or `--size WxH`; density is 1.5× for agents (§5.0) unless `--density` says otherwise.

**No performance numbers from a headless device**: `crow_trace` against a session marks its output `headless: true` and drops every duration (`tsUs`, `durationUs`), keeping counts (runs, writes, invalidations).

### 5.2 The agent's surface

- **MCP.** Runtime tools gain `target` (`"headless"`, `"device"`, or a serial); omitted, it's the project's only live session, or an error naming the sessions. New: `crow_session` (start, stop, reset, restart, device/dark/locale/fontScale/permissions, freeze/advance clock) and `crow_logs`. `crow_screenshot` already returns an MCP image block.
- **CLI, for agents without MCP:** `crow inspect snapshot [--text … --kind …]`, `crow act tap "Sign in"`, `crow act type "Email" "a@b.c"`, `crow act scroll down`, `crow act back`, `crow act wait "Welcome"` (`waitFor`), `crow act --steps steps.json`, `crow inspect screenshot --out shot.png`. All take `--json` and `--target`, and all go through the daemon.
- Regression tests stay what they are: the agent writes `HeadlessApp` tests with the `crow-testing` skill, and `crow test` runs them. No session-to-test exporter.

### 5.3 A real phone, from the VM

The dev agent loads code, so its trust boundary stays adb's (BUILD-PATHS §5).

- **No more `adb forward`.** `DevAgentClient` and the hot-reload client open the device socket through the adb server's own protocol: connect to the server, `host:transport:<serial>`, then `localabstract:crow-dev:<applicationId>`. That works the same whether the adb server is local or remote, and ends port-19876 collisions between projects.
- **The client's environment reaches adb.** The daemon outlives shells, so `AdbRunner` and the device socket use the environment each client request carries (`ADB_SERVER_SOCKET`, `ANDROID_ADB_SERVER_ADDRESS`, `ANDROID_ADB_SERVER_PORT`), not the daemon's own. Every request path sends it, including `mcp/attach`, `live/inspect` and the new `act` and `session` calls, which don't today.
- **Routes**, documented and detected by `crow doctor` (route, adb client/server version skew, round-trip time):
  1. **Remote adb server over SSH:** phone on USB at the user's desk, `ssh -R 5037:localhost:5037 vm`, `ADB_SERVER_SOCKET=tcp:localhost:5037` on the VM. Fly's `fly ssh console` can't forward this way, so on Fly it needs the machine's own `sshd` reached through `fly proxy`, or route 2.
  2. **Tailnet:** VM and laptop (or phone, with wireless debugging) on one tailnet; the VM points `ADB_SERVER_SOCKET` at the laptop's adb server, or `adb connect`s to the phone.

### 5.4 Fitting a small machine

Phase 0 sets every number; until then these are hypotheses.

- **Budget the whole machine.** On 1 GiB, the kernel and init take ~100 MiB and a coding agent 150–350 MiB, leaving roughly 550–750 MiB for Crow. Phase 0 measures that steady state (agent + daemon + session) rather than each tool alone, as total RSS per process (heap, metaspace, code cache and native: HWUI and Skia buffers live outside the heap). **The recommended machine is the smallest that runs the loop without swap**, because on Fly only a machine without swap can suspend (§5.0). If that's 2 GiB rather than 1, the docs say so plainly; 1 GiB with swap stays supported, with cold wakes.
- **Memory profile.** The CLI reads the memory limit (cgroup v2 `memory.max`, cgroup v1 `memory.limit_in_bytes`, else `MemTotal`; the smallest wins) and picks `small` at or below 2.5 GiB, which covers the 2 GiB swapless machine Phase 0 may recommend; `CROW_MEMORY_PROFILE` overrides. The daemon gets the profile and passes the worker its flags. `small` sets explicit limits derived from the detected memory (one tier for about 1 GiB, one for about 2 GiB, values pinned by Phase 0), while serialization, checkpoint-before-fork and idle exit apply across all of `small`: `-Xmx`, `MaxMetaspaceSize`, `ReservedCodeCacheSize`, `-Xss`, two JIT threads, and a GC chosen in Phase 0 between SerialGC (smallest footprint; returns memory only after a full GC, so the daemon calls `System.gc()` after a heavy job) and G1 with `G1PeriodicGCInterval`. A JVM-flags test pins them. The daemon's spawn timeout grows in `small` (a throttled CPU starts a JVM slowly).
- **One heavy job at a time, one Robolectric JVM at a time.** `small` serializes K2 compile, resource linking and R8. Before anything that forks another JVM (`crow test`, `crow preview`, and R8 and `bundletool` for release), the daemon checkpoints and stops the session; the next headless command restores it. Short-lived JVMs run C1-only (`-XX:TieredStopAtLevel=1`) if Phase 0 shows it saves memory without costing more time than it saves. Phase 0 compares forked with in-process R8; the in-process path's cached R8 class loader is dropped after a release build either way.
- **Idle exit.** In `small`, an attached but idle `crow mcp` or `crow lsp` no longer keeps the daemon alive. Idle means no one-shot request **and no MCP or LSP call in flight** (today only one-shot requests are counted), and no headless session doing work; a quiet `crow dev --headless` stays attached and doesn't hold the daemon up (a session is `running`, `checkpointed`, `crashed` or `stopped`, and its terminal shows the state). Idle time is measured with a monotonic clock, not wall time, which jumps when a suspended machine resumes and would otherwise end a warm daemon the moment it wakes. After the idle time (default 15 min) the daemon checkpoints the session, tells attached proxies it is going idle, and exits, freeing everything. The Rust proxies then **park**: they don't reconnect (today they reconnect at once, and give up after three cycles) until the next message arrives from the agent, which respawns the daemon and replays `initialize`.
- **Swap is a fallback, not a plan.** It rules out Fly suspend. `crow doctor` explains the trade on `small`: without swap, a release build may need the machine briefly scaled up (`fly machine update --vm-memory`) or a stopped session; with swap, every wake is cold.
- **CPU.** Fly's shared CPUs are throttled under sustained load; Phase 0 compares `shared-cpu-1x` and `-2x` so the docs recommend the cheapest that keeps a warm edit-to-screenshot under budget.
- **Cut from round 1:** AppCDS. The daemon's and worker's classpaths are disjoint, so their archives share nothing; JDK 21 already shares its own classes by default.

### 5.5 Setup on a fresh VM

```bash
curl -fsSL https://crow.build/install.sh | sh
crow setup --headless --yes   # JDK 21, build-tools, platform, platform-tools, Robolectric, R8, bundletool
crow new my-app && cd my-app
crow dev --headless
```

- `crow setup --headless` installs JDK 21, `build-tools`, one platform, `platform-tools` (20 MB; adb is how a real phone joins later), and pre-fetches every pinned runtime artifact (Robolectric and its native runtime, R8, `bundletool`), so no later command stalls on a download. It also builds each `crow new` template once, so a new app's first build finds its library DEX cached (107 s → 21 s on Fly `performance-1x`). Then it stops the daemon so that state doesn't crowd the agent's heap. It never offers an emulator.
- **Licenses.** `--yes` accepts the SDK licenses for agents and prints the text it accepted; without it, a terminal shows them. Both the `android` CLI and `sdkmanager` paths follow this.
- **Disk.** Expect 2–3 GB (JDK, SDK, Robolectric, R8 and `bundletool`, Maven cache, builds); Phase 0 records it.
- **Architecture.** Linux x86_64 is supported. On linux arm64, `crow setup` checks up front that Google's `aapt2` and Robolectric's native runtime exist for it and stops with the exact missing binary, rather than downloading what won't run.
- **Recipes.** A site page with a Fly recipe (one volume of at least 5 GB holding `CROW_HOME`, `ANDROID_HOME`, the JDK and the Maven cache; no swap; `auto_stop_machines = "suspend"`; the way in as a service), its 1 GiB variant (swap, `stop`, cold wakes), and a plain-VM recipe; `ghcr.io/crow-build/crow:<version>` for container users.

### 5.6 Shipping from the VM

**BUILD-PATHS amendment.** `crow-build` gets a release lane for one shape of app; everything else stays on Gradle + AGP, and `crow build --bundle` says so when it meets it:

| `crow build --release --bundle` builds | Gradle + AGP only |
|---|---|
| One base module; resources, assets, library Java resources, native libraries (16 KB aligned); R8 with `proguard-android-optimize.txt` and library consumer rules; `crow-symbols` subsetting; upload-key signing | Resource shrinking (v1; listed in `checkBuildParity`, since Crow apps carry few XML resources), Play Feature Delivery, Play Asset Delivery, Baseline Profiles, custom Gradle or KSP plugins, anything else AGP-only |

- **Release correctness first.** Release signing reads exactly what the Gradle path reads (`CROW_RELEASE_*`, then `keystore.properties`), plus `CROW_RELEASE_STORE_BASE64` decoded to a `0600` file in a `0700` directory and deleted after; **missing credentials fail the build**, never fall back to a debug key. `--release` minifies unless `--no-minify`. Passwords reach `keytool` and `jarsigner` through `:env` options, never arguments.
- **The bundle.** `aapt2 link --proto-format`, R8 (with `mapping.txt`), the module zip, `bundletool` as a pinned library with a `BundleConfig` (16 KB page alignment, uncompressed native libraries), JAR signing. `checkBuildParity` compares the bundle with `gradle bundleRelease` (`bundletool dump` of manifest and resources, dex classes, native libraries, Java resources, `BundleConfig`), listing every difference with a reason. `crow build --release --apks` gives a universal APK for a remote phone.
- **Keys.** `crow keys new` makes an upload keystore at `$CROW_HOME/keys/<applicationId>.jks` (on the persistent volume, outside the repository) and prints how to back it up off the machine (Fly machines are disposable), including the `fly secrets set CROW_RELEASE_STORE_BASE64=…` line. `crow keys export-cert` prints the upload certificate Play App Signing asks for when registering or resetting an upload key. `crow new` always ignores `keystore.properties`, `*.jks`, `*.keystore` and `*service-account*.json` in `.gitignore` (today only `--gradle` projects do), so an agent's `git add -A` can't commit them.
- **An app Play accepts from `crow new` on:** `crow new` scaffolds an adaptive launcher icon (today there's none, and Play rejects a bundle without one), and `AGENTS.md` tells the agent to pick a real `--package`.
- **Preflight**, local and offline, run by `crow publish` before anything touches Play: not debuggable, has a launcher icon, `applicationId` isn't `com.example.*` (`crow new`'s default, which Play rejects), no `crow-live-android` classes, `targetSdk` meets Play's current minimum, signed with a non-debug key, native libraries 16 KB aligned.
- **`crow publish`** builds the bundle itself (so `--version-code auto` can set the code before linking) or takes `--bundle file.aab`. Through the Play Developer API v3: a service-account JWT exchanged at `oauth2.googleapis.com/token` for an `androidpublisher` token; `edits.insert`; resumable upload under `/upload/androidpublisher/v3/…/bundles`; the R8 mapping to `…/apks/{versionCode}/deobfuscationFiles/proguard`; `edits.tracks.update`; `edits.commit`. Any edit `crow publish` opens and doesn't commit is deleted in a `finally`, including after `--dry-run`, which is preflight, upload and `edits.validate`, then `edits.delete`. The mapping upload is skipped when there's no `mapping.txt` (a `--no-minify` build), since Play rejects an empty one.
  - Tracks are the API's ids: `internal` (default), `alpha`, `beta`, `production`, or a custom track name; `closed` and `open` are accepted as aliases for `alpha` and `beta`.
  - `--version-code auto` reads the highest code across tracks and uploads in a short edit it deletes at once, builds with one more, then opens the upload edit; Play's "already used" error retries once with the next.
  - An app Play still holds as a draft rejects completed releases; `crow publish` turns that error into "this app is still a draft in Play: publish with `--draft`, then roll out in Play Console".
  - `--draft`, `--rollout 0.1`, `--notes en-US=notes.txt` (BCP 47 locales, Play's 500-character limit checked locally), `--changes-not-sent-for-review`.
  - A machine just resumed from suspend can run seconds behind until its clock syncs; an `invalid_grant` on the token exchange retries once after a short wait and then reports clock skew.
  - Credentials: `CROW_PLAY_SERVICE_ACCOUNT` (JSON text) or `CROW_PLAY_SERVICE_ACCOUNT_FILE`, never `crow.jsonc`.
- **Agent blast radius.** The real guard is the service account's permissions: the docs set it up with release to testing tracks only, so an agent on the VM can't touch production until the user grants it. `crow publish --track production` also requires `--confirm-production`.
- **What Play still needs from a person**, stated in errors and docs: creating the app and its listing in Play Console, **uploading the first bundle there** (the API only edits an app that has one), linking the service account, content rating and data-safety forms, and, for new personal accounts, the closed-test period before production. `crow publish` maps each matching API error to the Console page that fixes it.

## 6. What we don't do

- **An emulator on the VM.** It needs KVM, which Fly and most small VMs don't expose, and 2+ GiB.
- **A Crow relay to phones.** It would put a remote code-loading endpoint on users' phones; adb already authenticates.
- **Cloud device farms in v1.** A later `crow test --lab` can follow.
- **Headless performance numbers.**

## 7. Plan

Each step is a branch, verified per AGENTS.md; measurements on real Fly machines with raw `.jsonl` under `docs/benchmarks/`.

1. **Fix release signing now.** Hard-fail on missing credentials, read `CROW_RELEASE_*` and `keystore.properties` like the Gradle path. Ships in the next patch release.
2. **Phase 0: measure and spike.** On Fly `shared-cpu-1x` at 512 MiB, 1 GiB and 2 GiB and `shared-cpu-2x` at 1 GiB and 2 GiB, x86_64, **with a coding agent (Claude Code) running**: peak and steady total RSS per process (heap, metaspace, code cache, native), swap, and wall time for `crow setup --headless`, `crow new`, first and warm `crow build`, a warm edit, `crow test`, a headless session's steady state (launch, ten acts, ten screenshots), `crow build --release --minify`, and `gradle bundleRelease` on the same app. Every §5.0 loop step's latency, warm and after ten minutes of sustained use; wake after a Fly suspend (including that a suspend longer than the idle time doesn't trip idle exit) and after a cold stop; 1.5× vs 2.625× session density. SerialGC vs G1, in-process vs forked R8, C1-only short-lived JVMs. Repeat §3's spikes on Linux, and add: a main-thread `PixelCopy` loop and `configurationChange` under a live session; the data-directory override surviving a worker exit; `WEBP_LOSSY` encoding in the worker; and check linux arm64 binaries and the `android` CLI's license flags. Screenshots vs phone compared with SSIM on lossless PNGs at the phone's own size and density (a session started with the phone's `--size` and `--density`), threshold set here. **Done when** [AGENTIC-CLOUD.md](../benchmarks/AGENTIC-CLOUD.md) holds the table and verdicts, every budget and target is a number, and it names **the recommended machine** (the smallest that runs the loop without swap) that every later step is measured on.
3. **Small-machine profile and agent-ready setup.** Profile, flags, scheduling, idle exit, parked proxies, `crow setup --headless` (with cache warming), `install.sh`'s `PATH` link, `crow new`'s agent files, launcher icon and `.gitignore`, `crow doctor` memory/swap/arch/disk/licenses. **Done when** daemon-only work (`crow build`, `crow test`, `crow preview`) on the recommended machine with an agent running stays within budget, measured before and after, and on a fresh machine `install.sh` + `crow setup --headless --yes` + `crow new` leaves a project where Claude Code and Codex, run non-interactively, find `crow mcp` with no manual step, and the build downloads nothing.
4. **Headless device.** Everything in §5.0's tool shapes and §5.1–5.2. **Done when** on the recommended machine with an agent running, the steady state (agent + daemon + session) stays within budget, every §5.0 loop step meets its target, and an agent: opens three screens; types into a field; flips dark mode and locale; answers a permission prompt by policy; waits for text that arrives from the network; hot-reloads a code edit keeping state; applies a resource edit through a checkpoint with state kept; sees a crash with its source line and restarts; runs `crow test` mid-session and gets the session back; finds `crow-store` data intact after all of it; sees a password field painted over in its screenshot; and leaves `crow mcp` attached through more than three idle exits, each answered on the next call; and its showcase screenshots pass the Phase 0 SSIM threshold against the phone.
5. **Remote phone.** adb-protocol device socket, client environment to adb, `crow doctor` routes, both recipes. **Done when** `crow dev` on a Fly machine hot-reloads onto a physical phone over each route, measured.
6. **Ship lane.** Bundle, parity, keys, preflight, `crow publish`. **Done when**, on the recommended machine: a non-trivial app (Lens, `crow-symbols`, a library that reads Java resources through `ServiceLoader`) builds with `crow build --release --bundle` within budget; `checkBuildParity` passes for it; the build runs with a headless session open (checkpointed and restored around it); its APK set installs on a phone and its main flows run; `crow publish --dry-run` leaves no open edit in Play; and `crow publish` puts it on a Play internal track (the founder's Play account and a test app, asked for at that point).
7. **Docs and recipes.** Site page, Fly and VM recipes, the container image, a `crow-testing` skill section on driving a headless device.

## 8. Open questions

- **Name.** `crow dev --headless` follows VISION ("headless means rendering without a device"); MCP says `target: "headless"`. Alternative: a `crow device` noun.
- **One JVM in `small`?** Hosting the Robolectric sandbox inside the daemon saves one JVM's fixed cost (tens of MiB) but loses crash isolation: a native abort kills the daemon, which the CLI respawns. Phase 0 measures the saving; recommendation: keep two JVMs unless the saving decides whether 1 GiB fits.
- **Hardware rendering for `crow preview` and `crow test` PNGs?** It would make them match the headless device; decide on Phase 0's cost numbers.

## 9. Decisions after Gemini's reviews

Accepted: adb-protocol device sockets and client environment (#1); budgeting the agent, checkpoint-and-stop, forked R8 candidate, loader-cache eviction (#2); class-jar reload command (#3b); checkpoint for resource edits (#4); main-thread loop, no `HandlerThread` capture, starter guard (#5); release correctness, minify, optimize rules, Java resources, symbols, 16 KB, resource shrinking (#6); every Play fix (#7); AppCDS cut (#8); idle exit with attached sessions (#9); AgentBridge settle plus `waitUntil` (#10); insets, configuration and permission adapters (#11); daemon-private socket, path limit, directory checks (#12); GC, cgroup v1, worker flags, spawn timeout (#13); setup fixes, disk, volume (#14); preflight, secret handling, least privilege, key backup (#15); the explicit BUILD-PATHS boundary (#16); trace durations (#17); JVM-only transport outside `crow-live-android` (#18); exporter cut (#19); serial removed (#20); every phase criticism.

Rejected, with evidence: **#3a**, that reloaded classes must go through Robolectric's `ClassInstrumentor`: Robolectric instruments framework classes, not app classes, and a class defined by a plain child loader under `SdkSandboxClassLoader` used `Log`'s shadow, the virtual clock and native drawing correctly (§3). **#11's fear that AGSL and glass fail on CPU Skia**: they render on SDK 35 (§3); the failure is SDK 34's, and pinning 35 answers it.

**Round 2** agreed with both rejections (it checked Robolectric 4.18.1's `instrumentedPackages`: framework packages only). Accepted: parked proxies instead of immediate reconnects (#1); data directories, flush and close before a checkpoint, `session.json`, clean launch when restore fails (#2); main-thread pump with suspending acts, idle sleep, fast-forwarded settle, selector disconnects, 15 s headless policy (#3); checkpoint before every forked JVM (#4); the device path's `HidingParentClassLoader` scheme (#5); boot service cut, Fly suspend instead (#6); `CLAUDE.md`, Claude Code's MCP approval, Codex config, `PATH` (#7); total RSS, sustained-load timing, plan gated on the recommended machine (#8); one-call `crow_hot_reload`, resolver-backed crops, `wait` mapping (#9); launcher icon, keystore `.gitignore`, edits always deleted, draft-app error, empty mapping, version-code probe, resource shrinking deferred (#10); client environment on every path (#11); one SDK (35) for all three headless uses (#12); `crow keys export-cert`, C1-only measurement, a named set of warmed artifacts, per-session token (#13); 1.5× agent density and WebP image blocks.

Added beyond round 2: Fly suspend refuses machines with swap, so "the loop fits without swap" now decides the recommended machine, not just its speed; and screenshots paint over `agentSecret` subtrees, matching the snapshot's redaction.

**Round 3** found two blockers and four majors, all accepted: `small` up to 2.5 GiB, swapless suspend recipe with the proxy trigger, monotonic idle clock (#1); a new `waitFor`, since `waitUntil` needs its target on screen already (#2); in-flight MCP/LSP calls count against idle, session states (#3); fast-forward capped, act deadline on wall time, stated in the fidelity contract (#4); secret masking from the node tree in the shared capture path, WebP encoded where the pixels are (#5); `crow-store` is a file store with async writes, so it gains `flushAll()` (#6); SSIM on matched lossless images, the `crow test` row, and the new gates (#7).

**Round 4: "Ready to build: yes. No blockers. No majors."** Its seven minors are folded in: the Fly suspend trigger stated exactly (direct TCP services only, `off` plus manual suspend for agents that keep working alone); masking `agentHidden` too, rectangles on the main thread, API 26–29 WebP; `waitFor` under §8's wait rules with a wall-time deadline; settle's cap aligned with fast-forward; reflection across the sandbox loader and the two extra modules in Touches; memory tiers inside `small`; suspend-resume clock checks and a JWT clock-skew retry.
