# Proposal: Agentic App Development on a Small Cloud Machine

Status: **draft, review round 2** (founder request 2026-12-14; round 1: [agentic-cloud-gemini-1.md](reviews/agentic-cloud-gemini-1.md)) · Touches: `crow-cli/`, `:crow-build` (daemon, headless worker, MCP, release), `:crow-live`, `:crow-live-android`, site docs · Amends: [BUILD-PATHS.md](BUILD-PATHS.md) §1, §7 · Refines: [TOOLING.md](TOOLING.md), [DX-TESTING-0.1.1.md](DX-TESTING-0.1.1.md), [AGENT-BRIDGE.md](AGENT-BRIDGE.md)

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

So the headless device pins **SDK 35**: it runs on Java 17 (the daemon's minimum), unlike SDK 36. `crow test` and `crow preview` stay on 34 until Phase 2 moves them too.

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

- `crow new` writes, beside the skills it already installs, the project-level MCP config each agent reads (Claude Code's `.mcp.json`, and the equivalent for every agent with project-level config) pointing at `crow mcp`, plus an `AGENTS.md` section on the loop: start the headless device, `snapshot`, `act`, `screenshot`, edit, `crow test`, `crow publish`.
- `crow setup --headless` also warms the Maven cache with this Crow version's BOM, Kotlin stdlib and test dependencies, so `crow new && crow dev --headless` downloads nothing.
- On a machine that sleeps (Fly auto-stop), `crow setup --headless --service` installs a user service that starts the daemon at boot and restores the last session from its checkpoint, so the agent's first call after a wake finds a warm daemon.

**Built for the agent's loop.**

- **One call per step.** `crow_act` returns what the agent needs next: the settled semantic snapshot of what changed (nodes added, removed, changed) and, with `screenshot: true`, the image. Act, look and verify is one round trip, not three.
- **Screenshots sized for models.** By default the image's long side is scaled to 1280 px (vision models downscale larger images anyway, so the extra pixels only cost time and tokens); `full: true` gives device resolution, and `node: "<ref or text>"` crops to one element.
- **Errors an agent can act on.** Every tool failure carries the structured `code`, `message` and `fix` the CLI already uses; a crash carries the source line; a refused act says which step and why.
- **No polling.** `waitUntil` steps and `crow_logs` with a cursor; nothing an agent has to retry in a loop.

**Speed targets for the loop** on the recommended machine (Phase 0 confirms or corrects every number, then they become regression checks run on that machine type):

| Step | Target |
|---|---|
| `crow_act` (a tap) + settle + changed-snapshot | ≤ 150 ms |
| `crow_screenshot` at 1280 px | ≤ 300 ms |
| Code edit → reloaded → screenshot | ≤ 2 s |
| Resource edit → checkpoint restore → screenshot | ≤ 8 s |
| First call after the machine wakes | ≤ 15 s |

### 5.1 The headless device

`crow dev --headless` builds the app for the JVM as `crow test` does, then starts a **session**: a forked worker JVM that boots one Robolectric SDK 35 sandbox from the app's merged manifest and resources, creates the app's `Application`, launches its launcher activity with `Robolectric.buildActivity(...).setup()`, and keeps it alive.

- **The main thread is the event loop.** Robolectric's paused looper belongs to the sandbox's main thread, so that thread runs the session: it takes commands from a queue filled by the socket thread, executes them, then idles the main looper and ticks `Choreographer` frames. By default the virtual clock follows wall time while idle, so timeouts and debounces behave; `crow_session` can freeze it and step it (`advance 16ms`). Screenshots, snapshots and acts all run on this thread, never on the socket thread.
- **The agent is shared, the host parts aren't.** `CrowDevAgent`'s command handling (inspectors, AgentBridge handlers, acts) is reused. Its transport and code loading become two interfaces in `crow-live-android`, `AgentTransport` and `CodeLoader`; the Android implementations stay there (abstract socket, `InMemoryDexClassLoader`), and the headless ones live in `crow-build`'s worker (Unix socket, JVM class loader), so `crow-live-android` gains no JDK 16+ API. `CrowDevAgentStarter` does nothing under Robolectric; the worker starts the agent itself.
- **Settle** is AgentBridge's: main looper idle, reactive flush, finite motion done, bounded by a short policy timeout. Network and image decodes aren't waited for (a streaming or polling app would never settle); an agent that needs data to arrive uses AgentBridge's existing `waitUntil` step. With the clock frozen, `act` refuses steps that need time to pass and says so, since real sockets keep wall time.
- **Pixels.** `PixelCopy` on the main thread, through HWUI (§3). The software canvas remains for `crow preview` until Phase 2 measures whether hardware should be the default everywhere.
- **What a phone gives an activity, the session gives it too.** A synthetic `WindowInsets` dispatcher from the device profile (status and navigation bars, cutout, IME when a field is focused); dark mode, locale and font scale through `ActivityController.configurationChange(...)` so `configChanges` behave as on a phone; a permission responder that answers `requestPermissions` from the session's grant/deny policy, so `awaitPermission()` returns.
- **Hot reload of code.** The warm K2 compile is unchanged; the headless path skips D8 and sends the changed `.class` files as one jar in a new `CMD_RELOAD_CLASSES` command (`LiveProtocol` gains it beside the dex command). `CodeLoader` defines them in a child of the sandbox loader, over the previous generation's loader, and calls `HotRegistry.reload(...)` (§3, last row).
- **Checkpoints.** Resource and manifest edits can't reach a live sandbox (its `AssetManager`, `PackageManager` and `R` are fixed at boot). So the session checkpoints (`onSaveInstanceState` to a parcel file in the session directory), the worker exits, resources rebuild, and a fresh worker restores with `setup(savedBundle)`. App data lives in the session directory and survives. The same checkpoint serves release builds and idle shutdown (§5.4): a session is cheap to stop and quick to bring back.
- **App data.** Files, `crow-store` SQLite and preferences live under the session directory. `crow_session reset` is a fresh install; `restart` is process death with saved state.
- **Logs and crashes.** `Log` and stdout/stderr stream to `crow dev` and `crow_logs`. An uncaught exception marks the session `crashed` with a source-mapped trace (headless classes are never shrunk); the next command offers `restart`.
- **Transport security.** The worker's Unix socket is private to `crow-daemon`: the CLI and MCP always talk to the daemon, which proxies, holds the project lock and schedules heavy jobs. The socket lives in `$CROW_HOME/sessions/` (created `0700`, verified owned by the user and not a symlink, before `bind`), or under `/tmp/crow-<uid>/` when the path would pass Linux's 108-byte `sun_path` limit, as `daemon.sock` already handles.

**Fidelity contract** (printed by `crow dev --headless`, in `crow_session` output, and in the docs):

| Real | Simulated | Absent |
|---|---|---|
| Layout, text shaping and fonts, signals, routing, DI, saved state, `crow-store`, `crow-query` (host network), image decoding, AGSL, blur, glass, themes, dark mode, locale and RTL, font scale, density, AgentBridge semantics and redaction | Window size, insets, cutout, IME inset (device profile); permissions (session policy); clock; connectivity | GPU timing and every performance number; the keyboard itself (text goes in through `type`); camera, microphone, sensors, media playback; other apps (external intents are logged with extras); WebView; Play services |

Device profiles: `--device phone` (411×914 dp, 2.625×, default), `tablet`, `foldable`, `small`, or `--size WxH --density D`.

**No performance numbers from a headless device**: `crow_trace` against a session marks its output `headless: true` and drops every duration (`tsUs`, `durationUs`), keeping counts (runs, writes, invalidations).

### 5.2 The agent's surface

- **MCP.** Runtime tools gain `target` (`"headless"`, `"device"`, or a serial); omitted, it's the project's only live session, or an error naming the sessions. New: `crow_session` (start, stop, reset, restart, device/dark/locale/fontScale/permissions, freeze/advance clock) and `crow_logs`. `crow_screenshot` already returns an MCP image block.
- **CLI, for agents without MCP:** `crow inspect snapshot [--text … --kind …]`, `crow act tap "Sign in"`, `crow act type "Email" "a@b.c"`, `crow act scroll down`, `crow act back`, `crow act wait "Welcome"` (AgentBridge `waitUntil`), `crow act --steps steps.json`, `crow inspect screenshot --out shot.png`. All take `--json` and `--target`, and all go through the daemon.
- Regression tests stay what they are: the agent writes `HeadlessApp` tests with the `crow-testing` skill, and `crow test` runs them. No session-to-test exporter.

### 5.3 A real phone, from the VM

The dev agent loads code, so its trust boundary stays adb's (BUILD-PATHS §5).

- **No more `adb forward`.** `DevAgentClient` and the hot-reload client open the device socket through the adb server's own protocol: connect to the server, `host:transport:<serial>`, then `localabstract:crow-dev:<applicationId>`. That works the same whether the adb server is local or remote, and ends port-19876 collisions between projects.
- **The client's environment reaches adb.** The daemon outlives shells, so `AdbRunner` and the device socket use the environment each CLI request carries (`ADB_SERVER_SOCKET`, `ANDROID_ADB_SERVER_ADDRESS`, `ANDROID_ADB_SERVER_PORT`), not the daemon's own.
- **Routes**, documented and detected by `crow doctor` (route, adb client/server version skew, round-trip time):
  1. **Remote adb server over SSH:** phone on USB at the user's desk, `ssh -R 5037:localhost:5037 vm`, `ADB_SERVER_SOCKET=tcp:localhost:5037` on the VM. Fly's `fly ssh console` can't forward this way, so on Fly it needs the machine's own `sshd` reached through `fly proxy`, or route 2.
  2. **Tailnet:** VM and laptop (or phone, with wireless debugging) on one tailnet; the VM points `ADB_SERVER_SOCKET` at the laptop's adb server, or `adb connect`s to the phone.

### 5.4 Fitting in 1 GiB

Phase 0 sets every number; until then these are hypotheses.

- **Budget the whole machine.** On 1 GiB, the kernel and init take ~100 MiB and a coding agent 150–350 MiB, leaving roughly 550–750 MiB for Crow. Phase 0 measures that steady state (agent + daemon + session) rather than each tool alone. If it doesn't fit without swap, the docs say so and name the smallest machine that does.
- **Memory profile.** The CLI reads the memory limit (cgroup v2 `memory.max`, cgroup v1 `memory.limit_in_bytes`, else `MemTotal`; the smallest wins) and picks `small` below ~1.5 GiB; `CROW_MEMORY_PROFILE` overrides. The daemon gets the profile and passes the worker its flags. `small` sets explicit `-Xmx`, `MaxMetaspaceSize`, `ReservedCodeCacheSize`, `-Xss`, two JIT threads, and a GC chosen in Phase 0 between SerialGC (smallest footprint; returns memory only after a full GC, so the daemon calls `System.gc()` after a heavy job) and G1 with `G1PeriodicGCInterval`. A JVM-flags test pins them. The daemon's spawn timeout grows in `small` (a throttled CPU starts a JVM slowly).
- **One heavy job at a time.** `small` serializes K2 compile, resource linking and R8. For R8 and `bundletool` (release only), the daemon checkpoints and stops the session, runs them in a short-lived JVM sized for the job, and the next headless command restores the session. Phase 0 compares that with in-process R8; the in-process path's cached R8 class loader is dropped after a release build either way.
- **Idle exit.** In `small`, an attached but idle `crow mcp` or `crow lsp` no longer keeps the daemon alive: after the idle time (default 15 min) the daemon checkpoints the session and exits, freeing everything, and the next request respawns both (the Rust proxies already survive daemon restarts, DS-35).
- **Swap is a safety net.** Fly machines have none by default; `crow doctor` warns on `small` without swap and prints the fix (Fly: `swap_size_mb`). The goal is a dev loop that doesn't touch swap; a release build may.
- **CPU.** Fly's shared CPUs are throttled under sustained load; Phase 0 compares `shared-cpu-1x` and `-2x` so the docs recommend the cheapest that keeps a warm edit-to-screenshot under budget.
- **Cut from round 1:** AppCDS. The daemon's and worker's classpaths are disjoint, so their archives share nothing; JDK 21 already shares its own classes by default.

### 5.5 Setup on a fresh VM

```bash
curl -fsSL https://crow.build/install.sh | sh
crow setup --headless --yes   # JDK 21, build-tools, platform, platform-tools, Robolectric, R8, bundletool
crow new my-app && cd my-app
crow dev --headless
```

- `crow setup --headless` installs JDK 21, `build-tools`, one platform, `platform-tools` (20 MB; adb is how a real phone joins later), and pre-fetches every pinned runtime artifact (Robolectric and its native runtime, R8, `bundletool`), so no later command stalls on a download. It never offers an emulator.
- **Licenses.** `--yes` accepts the SDK licenses for agents and prints the text it accepted; without it, a terminal shows them. Both the `android` CLI and `sdkmanager` paths follow this.
- **Disk.** Expect 2–3 GB (JDK, SDK, Robolectric, R8 and `bundletool`, Maven cache, builds); Phase 0 records it.
- **Architecture.** Linux x86_64 is supported. On linux arm64, `crow setup` checks up front that Google's `aapt2` and Robolectric's native runtime exist for it and stops with the exact missing binary, rather than downloading what won't run.
- **Recipes.** A site page with a Fly recipe (one volume of at least 5 GB holding `CROW_HOME`, `ANDROID_HOME`, the JDK and the Maven cache; swap; auto-stop) and a plain-VM recipe; `ghcr.io/crow-build/crow:<version>` for container users.

### 5.6 Shipping from the VM

**BUILD-PATHS amendment.** `crow-build` gets a release lane for one shape of app; everything else stays on Gradle + AGP, and `crow build --bundle` says so when it meets it:

| `crow build --release --bundle` builds | Gradle + AGP only |
|---|---|
| One base module; resources, assets, library Java resources, native libraries (16 KB aligned); R8 with `proguard-android-optimize.txt` and library consumer rules; R8 resource shrinking; `crow-symbols` subsetting; upload-key signing | Play Feature Delivery, Play Asset Delivery, Baseline Profiles, custom Gradle or KSP plugins, anything else AGP-only |

- **Release correctness first.** Release signing reads exactly what the Gradle path reads (`CROW_RELEASE_*`, then `keystore.properties`), plus `CROW_RELEASE_STORE_BASE64` decoded to a `0600` file in a `0700` directory and deleted after; **missing credentials fail the build**, never fall back to a debug key. `--release` minifies unless `--no-minify`. Passwords reach `keytool` and `jarsigner` through `:env` options, never arguments.
- **The bundle.** `aapt2 link --proto-format`, R8 (with `mapping.txt`), the module zip, `bundletool` as a pinned library with a `BundleConfig` (16 KB page alignment, uncompressed native libraries), JAR signing. `checkBuildParity` compares the bundle with `gradle bundleRelease` (`bundletool dump` of manifest and resources, dex classes, native libraries, Java resources, `BundleConfig`), listing every difference with a reason. `crow build --release --apks` gives a universal APK for a remote phone.
- **Keys.** `crow keys new` makes an upload keystore and tells the user to back it up off the VM (Fly machines are disposable); with Play App Signing a lost upload key is reset through Play support, not lost forever.
- **Preflight**, run by `crow publish` and `crow publish --dry-run`: not debuggable, `applicationId` isn't `com.example.*` (`crow new`'s default, which Play rejects), no `crow-live-android` classes, `targetSdk` meets Play's current minimum, signed with a non-debug key, native libraries 16 KB aligned.
- **`crow publish`** builds the bundle itself (so `--version-code auto` can set the code before linking) or takes `--bundle file.aab`. Through the Play Developer API v3: a service-account JWT exchanged at `oauth2.googleapis.com/token` for an `androidpublisher` token; `edits.insert`; resumable upload under `/upload/androidpublisher/v3/…/bundles`; the R8 mapping to `…/apks/{versionCode}/deobfuscationFiles/proguard`; `edits.tracks.update`; `edits.validate` (all `--dry-run` does) and `edits.commit`, with `edits.delete` on any failure.
  - Tracks are the API's ids: `internal` (default), `alpha`, `beta`, `production`, or a custom track name; `closed` and `open` are accepted as aliases for `alpha` and `beta`.
  - `--version-code auto` takes one more than the highest code on any track or upload; Play's "already used" error retries once with the next.
  - `--draft`, `--rollout 0.1`, `--notes en-US=notes.txt` (BCP 47 locales, Play's 500-character limit checked locally), `--changes-not-sent-for-review`.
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
2. **Phase 0: measure and spike.** On Fly `shared-cpu-1x` at 512 MiB, 1 GiB, 2 GiB and `shared-cpu-2x` at 1 GiB, x86_64, **with a coding agent (Claude Code) running**: peak RSS per process, swap, and wall time for `crow setup --headless`, `crow new`, first and warm `crow build`, a warm edit, `crow test`, a headless session's steady state (launch, ten acts, ten screenshots), `crow build --release --minify`, and `gradle bundleRelease` on the same app. Every §5.0 loop step's latency. SerialGC vs G1, in-process vs forked R8. Repeat §3's spikes on Linux, add a main-thread `PixelCopy` loop and `configurationChange` under a live session, and check linux arm64 binaries and the `android` CLI's license flags. Screenshots vs phone compared with SSIM, threshold set here. **Done when** [AGENTIC-CLOUD.md](../benchmarks/AGENTIC-CLOUD.md) holds the table and verdicts and every budget below is a number.
3. **Small-machine profile and agent-ready setup.** Profile, flags, scheduling, idle exit, `crow setup --headless` (with cache warming and `--service`), `crow new`'s MCP config and `AGENTS.md` section, `crow doctor` memory/swap/arch/disk/licenses. **Done when** daemon-only work (`crow build`, `crow test`, `crow preview`) on Fly 1 GiB with an agent running stays within budget, measured before and after, and on a fresh machine `install.sh` + `crow setup --headless --yes` + `crow new` leaves a project whose agent finds `crow mcp` with no manual step and builds with no download.
4. **Headless device.** Everything in §5.0's tool shapes and §5.1–5.2. **Done when** on Fly 1 GiB with an agent running, the steady state (agent + daemon + session) stays within budget, every §5.0 loop step meets its target, and an agent: opens three screens; types into a field; flips dark mode and locale; answers a permission prompt by policy; hot-reloads a code edit keeping state; applies a resource edit through a checkpoint with state kept; sees a crash with its source line and restarts; finds `crow-store` data intact after all of it; and its showcase screenshots pass the Phase 0 SSIM threshold against the phone.
5. **Remote phone.** adb-protocol device socket, client environment to adb, `crow doctor` routes, both recipes. **Done when** `crow dev` on a Fly machine hot-reloads onto a physical phone over each route, measured.
6. **Ship lane.** Bundle, parity, keys, preflight, `crow publish`. **Done when**, on Fly 1 GiB: a non-trivial app (Lens, `crow-symbols`, a library that reads Java resources through `ServiceLoader`) builds with `crow build --release --bundle` within budget; `checkBuildParity` passes for it; its APK set installs on a phone and its main flows run; and `crow publish` puts it on a Play internal track (the founder's Play account and a test app, asked for at that point).
7. **Docs and recipes.** Site page, Fly and VM recipes, the container image, a `crow-testing` skill section on driving a headless device.

## 8. Open questions

- **Name.** `crow dev --headless` follows VISION ("headless means rendering without a device"); MCP says `target: "headless"`. Alternative: a `crow device` noun.
- **One JVM in `small`?** Hosting the Robolectric sandbox inside the daemon saves one JVM's fixed cost (tens of MiB) but loses crash isolation: a native abort kills the daemon, which the CLI respawns. Phase 0 measures the saving; recommendation: keep two JVMs unless the saving decides whether 1 GiB fits.
- **Hardware rendering for `crow preview` and `crow test` PNGs?** It would make them match the headless device; decide on Phase 0's cost numbers.

## 9. Decisions after Gemini's review (round 1)

Accepted: adb-protocol device sockets and client environment (#1); budgeting the agent, checkpoint-and-stop, forked R8 candidate, loader-cache eviction (#2); class-jar reload command (#3b); checkpoint for resource edits (#4); main-thread loop, no `HandlerThread` capture, starter guard (#5); release correctness, minify, optimize rules, Java resources, symbols, 16 KB, resource shrinking (#6); every Play fix (#7); AppCDS cut (#8); idle exit with attached sessions (#9); AgentBridge settle plus `waitUntil` (#10); insets, configuration and permission adapters (#11); daemon-private socket, path limit, directory checks (#12); GC, cgroup v1, worker flags, spawn timeout (#13); setup fixes, disk, volume (#14); preflight, secret handling, least privilege, key backup (#15); the explicit BUILD-PATHS boundary (#16); trace durations (#17); JVM-only transport outside `crow-live-android` (#18); exporter cut (#19); serial removed (#20); every phase criticism.

Rejected, with evidence: **#3a**, that reloaded classes must go through Robolectric's `ClassInstrumentor`: Robolectric instruments framework classes, not app classes, and a class defined by a plain child loader under `SdkSandboxClassLoader` used `Log`'s shadow, the virtual clock and native drawing correctly (§3). **#11's fear that AGSL and glass fail on CPU Skia**: they render on SDK 35 (§3); the failure is SDK 34's, and pinning 35 answers it.
