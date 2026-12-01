# Review: `crow-cli` + `crow-daemon` Protocol & `apps/showcase`

Reviewer: Gemini (gemini-4-neon), 2026-11-30, against `main` (`6e341974`). Verified `cd crow-cli && cargo test` (36/36 passing). No source files modified.

---

## Real User Reports — Root Causes

### (a) `crow dev` on a fresh project hangs with no output unless `crow run` was run first
- **Root cause (`CrowDaemonServer.kt:759-857`, `Tier2HotReloadService.kt:230-252,327-448`, `crow-cli/src/daemon.rs:260`):**
  1. `ensure_daemon_running` clears `read_timeout(None)` (`daemon.rs:260`), then `call_rpc("live/dev")` blocks waiting for frames.
  2. `CrowDaemonServer.handleLiveDev` emits **zero** `build/progress` notifications until line `846` — *after* running `adb forward` (`AdbRunner.exec` also has no process timeout, `AdbRunner.kt:61-73`) and a synchronous `hotReloadService.warmUp(projectDir, reloadOptions)` (`CrowDaemonServer.kt:808-812`).
  3. On a fresh project (no prior `crow run`), `buildSession` (`Tier2HotReloadService.kt:348-354,381,422-425`) has no `crow.lock`, no cached R8 jar, and no `.crow/build/android/debug/classes`. It synchronously executes: (i) full cold Maven resolution + downloads (without writing `crow.lock`), (ii) 20 MB R8 download with an empty `{}` progress callback, and (iii) a full cold K2 compile (`warmUp` line `243`) with the entire 58 MB+ daemon classpath (`java.class.path`) appended to `-classpath` (`Tier2HotReloadService.kt:388-403`).
  4. When `crow run` ran first, `crow.lock` and R8 are warm and `.crow/build/android/debug/classes` exists, so `seedFromClassesDir` sets `reloader.isInitialized = true` and `warmUp()` skips K2 compilation entirely (`Tier2HotReloadService.kt:242`).
  5. Compounding issues: `handleLiveDev` swallows all `warmUp` errors/false returns inside `runCatching { ... }` (`CrowDaemonServer.kt:808`), never runs `RoutesGenerator` or `CrowAppGenerator` (confirmed in `~/.crow/daemon.log`: repeated `Unresolved reference 'Routes'`), never builds/installs the APK on the phone, prints the final `"watching ..."` message twice (`emitProgress` line `846` + `output` line `851`), and then exits immediately while subsequent reload logs go only to `~/.crow/daemon.log`.
- **Fix:** Stream `build/progress` during `adb forward`, dependency resolution, and warm-up (or warm up asynchronously after acknowledging start); write `crow.lock` from `buildSession`; drop `daemonCp` from user `compileCp`; run `RoutesGenerator`/`CrowAppGenerator` for hot-reload sessions; surface `warmUp` failures instead of swallowing them; make `crow dev` a foreground streaming session (also fixes DS-33) and optionally check/install if the app isn't installed.

### (b) Second `crow run` still spends a long time in "Resolving dependencies"
- **Root causes (`MavenResolver.kt:180-190,242-251,373,385-395,468-538,965-983`, `CrowManifest.kt:175`):**
  Note: commit `7f2fd9f2` fixed the `kotlinx-coroutines-bom` edge bug that previously broke the lock fast path on every run, and installed `~/.crow/lib` is at `Nov 30 14:13`. Four concrete causes remain in current `main`:
  1. **Uncached `crow-bom` lookup before lock fast path (`MavenResolver.kt:180-190` vs `:242`):** `AndroidBuildPipeline.kt:153` always injects `crow-live-android` as `DependencySpec.Bom()`, so `needsBom` is always `true`. `loadBomConstraints()` runs *before* checking `existingLock`. If `crow-bom` is not in the first repo (any external user without `mavenLocal`, or `.pom`-only without `.module`), `readFromRepo` (`MavenResolver.kt:965-983`) only caches HTTP 200 and **never caches 404s**, causing live blocking HTTPS requests on every `crow run`.
  2. **Sequential uncached 404s on fallback/full resolution (`MavenResolver.kt:296-318,368-418,926-983`, `CrowManifest.kt:175`):** `RepositorySpec.DEFAULTS` orders `mavenCentral` before `google`. Every Google-hosted artifact (`androidx.*`, `media3-*`) hits `repo1.maven.org` for uncached 404s on `.module` and `.pom` sequentially; every POM-only artifact (`org.jetbrains:annotations`) hits every repo for `.module` 404s before `.pom`.
  3. **Repeated full-file SHA-256 hashing on warm runs (`MavenResolver.kt:501-512`):** `AndroidBuildPipeline.kt:143` instantiates a fresh `MavenResolver` every build (zero in-daemon memory cache). `tryResolveFromLock` re-hashes every cached JAR/AAR on disk, and hashes every `file:` (`mavenLocal`) artifact **twice** (`source` in `~/.m2` and `cached` in `~/.crow/cache/artifacts/`).
  4. **POM-only dependency graph bug (`MavenResolver.kt:373,385-395,470-490`):** Any direct POM-only aggregator dependency is skipped at `:373`, so `lockedByGa[reqGa]` is `null` and `tryResolveFromLock` misses forever; any transitive POM-only aggregator is dropped at `:393` without promoting its children, silently dropping those children on the second run.
  5. **Stale daemon amplification (`crow-cli/src/daemon.rs:256-264`):** Because `crow-cli` never checks daemon jar freshness/version, a daemon started *before* `7f2fd9f2` (and kept alive forever if `crow dev` was ever run) keeps executing the old broken resolver.
- **Fix:** Check `existingLock` fast path *before* `loadBomConstraints`; cache `(repoUrl, relPath) -> 404` negatively (with TTL) and parallelize metadata/artifact fetches; keep an in-daemon resolution cache keyed by `(projectDir, manifestHash, lockMtime, localFileMtime+size)` instead of re-hashing every JAR twice per build; flatten transitive edges across POM-only nodes; auto-restart stale daemons.

### (c) CLI output isn't modern/interactive (spinner, percentage, progress)
- **What the protocol already sends (`CrowDaemonServer.kt:371-387`, `AndroidBuildPipeline.kt:122-479`):**
  Every `build/progress` JSON-RPC notification already carries `{ "phase": "...", "message": "...", "percent": 0..100 }` (`manifest` 5%, `sdk` 10%, `resolve` 20%, `codegen` 30–35%, `manifest-merge` 42%, `aapt2` 52%, `r-class` 60%, `compile` 72%, `dex`/`r8` 84%, `package` 94%, `done` 100%).
- **What `crow-cli` throws away (`protocol.rs:325-333`, `lib.rs:443-457`):**
  `dispatch_notification` discards both `percent` and `phase` (it checks `"stage"`, which the daemon never sends), flattening `build/progress` into a plain stdout line. `lib.rs` does no TTY detection (`std::io::IsTerminal`), no ANSI progress bar, no spinner/elapsed timer, and no `\r` in-place redraw.
- **What's missing on the daemon/protocol side:**
  - Zero sub-progress inside the slowest phases: `MavenResolver.resolve()` (`AndroidBuildPipeline.kt:149`), `R8Toolchain.jar()` (`:413`), and `InProcessD8.dexAndMerge()` (`:439`) emit no per-artifact/byte/library progress.
  - `build/run` (`CrowDaemonServer.kt:675-705`) emits **no** progress events for `adb install` or `am start` (sits silent after `done 100%`).
  - `live/dev` (`CrowDaemonServer.kt:759-846`) emits **no** progress during setup/warm-up.
  - `build/progress` lacks optional `completed`/`total` (or `bytes`/`totalBytes`) and `elapsedMs` fields needed for determinate sub-bars and step timings.
- **Fix:** Add a structured `ProgressEvent { phase, message, percent, completed, total }` callback in `protocol.rs`; when `stderr.is_terminal()` (and not `--json`), render a single updating ANSI line with spinner + bar + `%` + elapsed time (using a brief socket read timeout or ticker thread to animate between frames), falling back to plain lines when piped. Wire `onProgress` into `MavenResolver`, `R8Toolchain`, `InProcessD8`, `build/run`'s `adb install`/`launch`, and `live/dev`.

---

## Area 1: `crow-cli` (Rust) & `crow-daemon` Wire Protocol

*(Checked all `crow-cli/src/*.rs` for panics/unsafe: zero `.unwrap()`/`expect()` in non-test code; only 3 minimal `unsafe` POSIX FFI calls (`kill`, `flock`, `setsid`). Already-tracked items in `docs/ROADMAP.md` (`DS-33`..`DS-43`) are noted where they interact with new findings.)*

### Bugs

1. **[bug] Unix socket path length (`SUN_LEN`) unhandled — hard crash on long `CROW_HOME` / `$HOME`**
   - **Where:** `crow-build/src/main/kotlin/crow/build/daemon/CrowDaemonServer.kt:160-169`, `crow-cli/src/transport.rs:30-35`
   - **What's wrong:** `CrowDaemonServer` binds `UnixDomainSocketAddress.of(<crowHome>/daemon.sock)` unconditionally on Unix. macOS limits `sun_path` to 104 bytes (Linux 108); `wire_protocol_test.rs:25` explicitly works around this by forcing `/tmp/...`.
   - **Failure scenario:** Setting `CROW_HOME` under macOS `$TMPDIR` (`/var/folders/...`) or a long CI workspace path exceeds 103 bytes -> `boundServer.bind(addr)` throws `IllegalArgumentException`/`IOException`, the daemon dies on boot, and every `crow` command fails.
   - **Fix:** If `sockFile.absolutePath.encodeToByteArray().size >= 100`, bind either a short deterministic socket in `/tmp/crow-<uid>-<sha8>.sock` (with `0700` parent dir) or fall back to loopback TCP (`127.0.0.1:0`) and advertise it in `daemon.json`.

2. **[bug] Slow `HELLO` (> 2 s) unlinks a healthy daemon's socket and spawns a duplicate JVM**
   - **Where:** `crow-cli/src/daemon.rs:32,256-287`
   - **What's wrong:** `ensure_daemon_running` swallows *all* errors from `connect_and_handshake(&info, CONTROL_TIMEOUT)` (2 s). Under lock, if `HELLO` times out (or rejects protocol version), it calls `cleanup_stale_files` — deleting the live daemon's `daemon.json` and `daemon.sock` — and spawns a second `crow-daemon` JVM while the first is still alive and holding project locks/dev sessions.
   - **Failure scenario:** Daemon is under heavy GC/K2 CPU load and takes 2.2 s to answer `HELLO`. A second `crow` command unlinks its socket and spawns a duplicate daemon JVM; the first daemon becomes an unreachable orphan holding `devSessions`.
   - **Fix:** Distinguish connection-refused/ENOENT (dead) from timeout/protocol-mismatch (alive). On timeout with live PID, retry with a longer deadline or fail clearly with PID + log path instead of deleting a live daemon's socket; on protocol/version mismatch, stop the old daemon gracefully before spawning.

3. **[bug] Build/run/test failures print error messages to `stdout` instead of `stderr`**
   - **Where:** `crow-cli/src/lib.rs:460-472`
   - **What's wrong:** `CrowDaemonServer` reports build/test/adb failures as JSON-RPC *success* responses with `exitCode: 1` and error text in `result.output`. `route_to_daemon` writes `output` to `out` (`stdout`) unconditionally even when `exit_code != 0`.
   - **Failure scenario:** `crow build > build.out 2> build.err` exits `1` with an empty `build.err`; CI parsers or scripts reading stdout get compile errors mixed into stdout.
   - **Fix:** When `!json_mode && exit_code != 0`, write `output` to `err` (`stderr`).

4. **[bug] `crow dev` prints the `"watching ..."` line twice**
   - **Where:** `crow-build/src/main/kotlin/crow/build/daemon/CrowDaemonServer.kt:846,851`, `crow-cli/src/lib.rs:449,469`
   - **What's wrong:** `handleLiveDev` calls `emitProgress("dev", msg, 100)` (printed to stdout by `on_log`) and also puts the identical `msg` in `result.output` (printed to stdout again by `route_to_daemon`).
   - **Failure scenario:** Every successful `crow dev` prints the exact same watching line twice.
   - **Fix:** Omit the redundant `emitProgress("dev", msg, 100)` (or omit `output` once progress already printed it).

5. **[bug] `crow inspect --json` double-encodes JSON and contradicts `--help`**
   - **Where:** `crow-build/src/main/kotlin/crow/build/daemon/CrowDaemonServer.kt:987-1030,1088-1096`, `crow-cli/src/cli.rs:939`
   - **What's wrong:** `handleLiveInspect` embeds the agent's JSON payload as a *JSON string* inside `"data"` and `"output"`. Without `--json`, `crow-cli` prints `output` (raw JSON); *with* `--json`, `crow-cli` prints the wrapper object with double-escaped JSON strings, contradicting `crow inspect --help` (`--json Output raw JSON`).
   - **Failure scenario:** `crow inspect tree --json | jq .nodes` fails with `Cannot index string with string "nodes"` because `.data` and `.output` are escaped strings.
   - **Fix:** Parse the agent JSON into a `ConfigNode` for `"data"` so `--json` returns structured JSON, and align `--help` text.

6. **[bug] `crow --json` argument parse errors emit plain text instead of JSON**
   - **Where:** `crow-cli/src/lib.rs:32-38`
   - **What's wrong:** `run()` writes `error: {msg}` to stderr before checking if `--json` was present in `raw_args`.
   - **Failure scenario:** Automated callers running `crow --json build --bad-flag` fail to parse stdout as JSON.
   - **Fix:** If `raw_args` contains `"--json"`, emit `{"ok":false,"error":"..."}` on stdout via `emit_error`.

7. **[bug] CLI accepts and forwards flags that `CrowDaemonServer` silently drops**
   - **Where:** `crow-cli/src/cli.rs:387-390,457-460,502-511`, `crow-cli/src/lib.rs:126-129,148-151,169`, `CrowDaemonServer.kt:479-550,644-735`
   - **What's wrong:** `crow build -- <args>` and `crow run -- <args>` serialize `"args"`, and `crow add --target android` (undocumented in `cli.rs:905-914`) serializes `"target"`, but `CrowDaemonServer` ignores all three without error. Also `build/run` drops `diagnostics` on build failure (`CrowDaemonServer.kt:656-662`), breaking `crow run --json`.
   - **Failure scenario:** `crow run -- --foo` succeeds without passing `--foo`; `crow run --json` on a compile error returns no structured diagnostics array.
   - **Fix:** Reject unsupported extra args / `--target` on `add` with exit code 2, and include `diagnostics` in `build/run` failure results.

8. **[bug] `crow doctor` gives false-green results vs actual build/daemon lookup**
   - **Where:** `crow-cli/src/doctor.rs:118-191,381-439` vs `crow-cli/src/daemon.rs:413-433`, `AndroidSdkLocator.kt:84-90`
   - **What's wrong:**
     1. If `JAVA_HOME` points to a broken/Java-11 dir without a `release` file, `doctor` falls through to `PATH` or macOS `/Library/Java/JavaVirtualMachines` and prints `[OK]`, while `daemon::find_java_binary()` uses `$JAVA_HOME/bin/java` directly (and never scans `/Library/Java/JavaVirtualMachines`).
     2. `doctor` never checks `daemon::find_daemon_classpath` or whether any `platforms/android-*/android.jar` is installed.
     3. `doctor` checks `aapt2` and `d8.jar` across *different* build-tools directories, whereas `AndroidSdkLocator` requires both in the *same* version directory.
     4. `version_sort_key` (`doctor.rs:381-388`) sorts `36.0.0-rc1` (`[36,0,0,1]`) ahead of stable `36.0.0` (`[36,0,0]`).
   - **Failure scenario:** `crow doctor` exits `0` (all `[OK]`), then `crow build` immediately fails with `Could not locate crow-daemon classpath` or `Android platform android-36 not found`.
   - **Fix:** Share exact `java` resolution logic with `daemon.rs`, add `crow-daemon classpath` and `android.jar` checks, require `aapt2` + `lib/d8.jar` in one build-tools dir, and rank prerelease suffixes below stable.

### Risks

9. **[risk] Zero stale-daemon / version / classpath mismatch detection**
   - **Where:** `crow-cli/src/daemon.rs:256-264`, `crow-cli/src/discovery.rs:32-41`, `CrowDaemonServer.kt:63,177-186`
   - **What's wrong:** `daemon.json` records `crowVersion` (hardcoded `"0.1.0"` on both sides) and `javaHome`, and records no classpath fingerprint. `crow-cli` never compares `crow_version`, `java_home`, or installed jar timestamps against the running daemon.
   - **Failure scenario:** Upgrading `crow` or running `gradle :crow-build:installDist` leaves the old daemon serving stale compiler/build logic for up to 30 minutes (or indefinitely after `crow dev`).
   - **Fix:** Compute a fast fingerprint of the daemon classpath (sorted `(path, len, mtime)`) + `CROW_VERSION` + `java` path, write it to `daemon.json`, and auto-restart the daemon on mismatch.

10. **[risk] Lifecycle races in `stop_daemon`, `crow daemon restart`, and `StartupTimeout` orphan JVM**
    - **Where:** `crow-cli/src/daemon.rs:151-201,290-345`, `crow-cli/src/lib.rs:386-398`
    - **What's wrong:**
      1. `stop_daemon` does not acquire `daemon-spawn.lock`, so it can race a concurrent auto-spawn and unlink the new daemon's `daemon.json`/`daemon.sock`.
      2. `DaemonCommand::Restart` calls `wait_for_pid_exit(pid, 3s)` (`lib.rs:389`) and ignores whether the PID actually exited before calling `Start`.
      3. On `StartupTimeout` (`daemon.rs:334-345`), `child` is dropped without `child.kill()`, leaving an orphan JVM that may later overwrite `daemon.json`.
    - **Failure scenario:** `crow daemon restart` during a slow build starts a second daemon while the first is still winding down; the two fight over `daemon.sock`.
    - **Fix:** Acquire `daemon-spawn.lock` in `stop_daemon` and across `restart`; have `wait_for_pid_exit` return `bool` and error (or SIGTERM) if still alive; call `let _ = child.kill(); let _ = child.wait();` on `StartupTimeout`.

11. **[risk] `flock` does not retry on `EINTR` (`ErrorKind::Interrupted`)**
    - **Where:** `crow-cli/src/discovery.rs:360-370`
    - **What's wrong:** `if err.kind() != io::ErrorKind::WouldBlock { return Err(err); }` fails immediately if a signal interrupts `flock()`.
    - **Failure scenario:** A signal (e.g. `SIGWINCH` on terminal resize) during lock acquisition aborts `crow` with `failed to acquire daemon lock: Interrupted system call`.
    - **Fix:** Treat `io::ErrorKind::Interrupted` with `continue`.

12. **[risk] `call_rpc` defaults exit code to `0` even if `result.ok == false` when `exitCode` is absent**
    - **Where:** `crow-cli/src/protocol.rs:264-268`
    - **What's wrong:** `exit_code` falls back to `0` unconditionally without checking `result.get("ok") == Some(Bool(false))`.
    - **Failure scenario:** Any RPC handler returning `{"ok": false, "error": "..."}` without `"exitCode"` makes `crow` exit `0` (success in CI).
    - **Fix:** Default to `1` when `result.get("ok").and_then(JsonValue::as_bool) == Some(false)`.

13. **[risk] `crow-cli` test suite has critical coverage gaps and fragile timing**
    - **Where:** `crow-cli/tests/wire_protocol_test.rs:385-466`, `crow-cli/tests/audit_devsurface_test.rs:354-466`
    - **What's wrong:**
      1. `routes_every_cli_subcommand_to_expected_rpc_method` only checks the RPC method string, never `params` — dropping `--minify`, `--device`, `--locked`, `--filter`, or `--x`/`--y` in `lib.rs` would still pass every test.
      2. Zero tests for `crow daemon restart`, `crow doctor` failure paths & exit code 1, `route_to_daemon` `RpcError` `data.exitCode` propagation, `crow mcp`/`lsp` exit codes, concurrent `ensure_daemon_running` lock contention, or a real `crow-cli` <-> `CrowDaemonServer` round-trip (which would have caught duplicate `crow dev` output and `"stage"` vs `"phase"`).
      3. `ds01_*` asserts hard wall-clock `elapsed < 4s` / `3s` while spawning Python, causing flakiness under high host load (as noted in `ROADMAP.md`).
    - **Fix:** Assert full serialized `params` in `wire_protocol_test.rs`; add `doctor` failure, `restart`, `RpcError` exit-code, and 2-thread spawn-race tests; replace fixed wall-clock thresholds in `ds01_*` with deterministic synchronization or generous bounds well below the 20 s timeout.

### Nits & Dead Code

14. **[nit] Dead code in `crow-cli/src/`**
    - `discovery.rs:39`: `DaemonInfo.java_home` is parsed and never read (not even printed in `daemon status --json`).
    - `discovery.rs:98-100`: `daemon_lock_path` is completely unused (superseded by `daemon_spawn_lock_path`).
    - `protocol.rs:30`: `CHANNEL_LIVE_BINARY` is unused in `crow-cli` (and dropped by `CrowDaemonServer`, DS-34).
    - `protocol.rs:328`: `params.get("stage")` never matches daemon's `"phase"`.
    - `transport.rs:76-82`: `DaemonStream::set_write_timeout` is never called.
    - `cli.rs:416-418`: `build_rpc_method(_target)` ignores its argument.
    - **Fix:** Remove unused helpers/constants or wire `java_home` into stale-daemon checks and `daemon status --json`.

---

## Area 2: `apps/showcase` (Sample App Strangers Will Copy)

Overall verdict: `apps/showcase` visually demonstrates a wide range of `crow-ui` / `crow-lens` / `crow-motion` / `crow-symbols` / `crow-color` features, **but it is not safe as copyable reference code today**. It contradicts `docs/APP-STRUCTURE.md` and the `crow-*` skills in multiple fundamental ways (layer packaging, raw `thread { HttpURLConnection }` mutating signals off the graph thread, hand-written `CrowActivity` + manifest, `createGraph` inside `@Ui`, unowned `Animatable`, unused dependencies, and a broken click counter in `OwnedButton`).

### Bugs

1. **[bug] `OwnedButton` marks `label` as `@Once`, freezing `"Tap Action (0)"` forever**
   - **Where:** `apps/showcase/src/main/kotlin/crow/showcase/owned/OwnedButtonCard.kt:54-60`, `apps/showcase/src/main/kotlin/crow/showcase/studios/DesignStudio.kt:262-267`
   - **What's wrong:** `OwnedButton(@Once label: String, ...)` receives `label = "Tap Action (${demoClicks.value})"`. Because `label` is `@Once`, the compiler evaluates it once at mount and never updates the button text on tap (unlike the `crow-lens` and `Material 3` tabs beside it).
   - **Failure scenario:** Open Design tab -> select `"Your Own"` -> tap `"Tap Action (0)"` repeatedly -> `demoClicks` increments, but the button label stays stuck at `"Tap Action (0)"`.
   - **Fix:** Remove `@Once` from `label: String` (or take a `content: @Ui () -> Unit` slot like `ButtonBase`). Also compute `contentColor { ColorContrast.bestOnColor(accent) }` at `OwnedButtonCard.kt:66` so light accents don't render unreadable white-on-white text.

2. **[bug] `DataDeviceStudio` spawns an unowned raw `thread { HttpURLConnection }` and mutates signals off the graph thread (while claiming `crow-query`)**
   - **Where:** `apps/showcase/src/main/kotlin/crow/showcase/studios/DataDeviceStudio.kt:76-78,124,138-168`
   - **What's wrong:** Despite its KDoc (`Live Weather (crow-query)`) and `crow.jsonc` declaring `crow-query`, it imports `HttpURLConnection` and `kotlin.concurrent.thread` directly in a `@Ui` function, parses JSON with `Regex`, and writes `tempDisplay.value`, `weatherNote.value`, and `fetching.value` from a background daemon thread (`crow-signals` is confined to the graph thread: `Read.kt:26`, `LocalGraph.kt:28`).
   - **Failure scenario:** (i) Tapping refresh and navigating back leaves the unowned thread running and writing into disposed signals; (ii) double-tapping refresh starts two racing threads whose responses arrive out of order and clear `fetching` prematurely; (iii) mutating three signals off the graph thread without `Dispatchers.Crow` / `batch` races with UI flushes. Also directly violates `APP-STRUCTURE.md` §2.2, §5, §8.
   - **Fix:** Replace with a real top-level `crow-query` `query(...)` + `QueryClient` (or `resource { withContext(Dispatchers.IO) { ... } }`) under `Loading` / `Errored` boundaries, with a plain repository interface bound in `@AppGraph` so `LocalMock` is a fake implementation, not an `if` branch in `@Ui`.

3. **[bug] `GesturesChatStudio` chat crashes on duplicate message text and scrolls the wrong way on send**
   - **Where:** `apps/showcase/src/main/kotlin/crow/showcase/studios/GesturesChatStudio.kt:308-326,351-353`
   - **What's wrong:**
     1. `items(messages.value.reversed(), key = { it })` uses raw message text as the unique key. Sending `"hi"` twice produces duplicate keys, which throws in `LazyColumn` (`crow-core/SKILL.md:90`).
     2. With `reverseLayout = true`, index `0` is the visual bottom and index `count - 1` is the visual top. Because `messages.value.reversed()` puts the newest message at index `0`, calling `listState.scrollToEnd(animate = true)` (`Lazy.kt:192-207`, which scrolls to `last = count - 1`) scrolls **up to the oldest message**, away from the message just sent.
   - **Failure scenario:** Type `"ok"`, tap Send, type `"ok"`, tap Send -> crash on duplicate key; or once scrollable, sending a message jumps to the top of history instead of the bottom.
   - **Fix:** Give each message a monotonic `id` (`data class ChatMsg(val id: Long, val text: String)`), key by `it.id`, and either don't reverse the list with `scrollToEnd()` or scroll to index `0` when reversed.

4. **[bug] `CarouselPhysicsStudio` leaks two raw `Animatable` instances on unmount**
   - **Where:** `apps/showcase/src/main/kotlin/crow/showcase/studios/CarouselPhysicsStudio.kt:92-93`
   - **What's wrong:** `puckX = Animatable(0f)` and `puckY = Animatable(0f)` are created without `onCleanup { puckX.snapTo(puckX.target); puckY.snapTo(puckY.target) }` (`Animatable.kt:125` registers on global `Driver` and is not owner-bound; `crow-core/SKILL.md:93`).
   - **Failure scenario:** Throw the puck and immediately swipe back -> both springs remain registered on `Motion`'s `Driver` ticking until settled into unmounted signals.
   - **Fix:** Register `onCleanup { puckX.snapTo(puckX.target); puckY.snapTo(puckY.target) }`.

5. **[bug] `DataDeviceStudio` `FormState` / `FieldState` bypasses validation on both edit and submit**
   - **Where:** `apps/showcase/src/main/kotlin/crow/showcase/studios/DataDeviceStudio.kt:181-182,256-273`
   - **What's wrong:** `Input(value = handleField.value)` binds `TextState` directly to `handleField.value` (`Fields.kt:215-216`), mutating `field.value.value` directly instead of `handleField.setValue(...)` (`crow-data/SKILL.md:104`). Worse, `"Commit WAL"` never calls `form.submit { ... }` or `handleField.validate()`, so an invalid 1-char handle writes straight to WAL.
   - **Failure scenario:** Enter `"a"` in Handle and tap `"Commit WAL"` -> saves `"a #2"` to WAL despite `Schemas.string().min(3, "Min 3 characters")`.
   - **Fix:** Wire edits through `handleField.setValue(...)` and guard the commit inside `form.submit { ... }`.

6. **[bug] `apps/showcase/crow.jsonc` declares 4 unused Crow dependencies (pulling in Media3 AARs for nothing)**
   - **Where:** `apps/showcase/crow.jsonc:38-39,44-45`
   - **What's wrong:** `crow-router`, `crow-query`, `crow-image`, and `crow-media` are declared in `crow.jsonc` with **zero imports** anywhere in `apps/showcase/src/main/`. `crow-media` pulls `androidx.media3:media3-{common,exoplayer,session}` into every showcase build and APK.
   - **Failure scenario:** Strangers copy `crow.jsonc` assuming showcase uses those modules; every `crow run` / `checkBuildParity` resolves, dexes, and packages Media3 bytecode that is never called.
   - **Fix:** Either actually demonstrate them (`crow-query` for weather, `crow-image` for artwork) or remove unused entries from `crow.jsonc`.

### Risks (Architecture & Idioms vs `APP-STRUCTURE.md` and `crow-*` Skills)

7. **[risk] Hand-written `ShowcaseActivity` + `AndroidManifest.xml` instead of `@CrowApp`/`@CrowApplication`; state lost on recreation and missing WAL `flushDisk()`**
   - **Where:** `apps/showcase/src/main/kotlin/crow/showcase/ShowcaseActivity.kt:15-38`, `apps/showcase/src/main/AndroidManifest.xml:1-29`
   - **What's wrong:** `ShowcaseActivity` creates and destroys `ShowcaseStore(FileStoreBackend(walFile))` inside Activity `onCreate`/`onDestroy` rather than a process-scoped `@CrowApplication` + `@AppGraph` (`APP-STRUCTURE.md` §3, §7). It also omits `effect({ process.isForeground.value }) { ... store.flushDisk() }` (`crow-data/SKILL.md:103`), and duplicates `INTERNET`/`ACCESS_NETWORK_STATE` permissions in both `crow.jsonc` and `AndroidManifest.xml`.
   - **Failure scenario:** Activity recreation resets theme, accent, selected tab, and `walWrites` and closes/reopens the WAL; process kill right after `"Commit WAL"` can drop an unflushed async WAL write.
   - **Fix:** Migrate to `@CrowApplication` + `@AppGraph(inputs = [ProcessHost::class])` + `@CrowApp` (keeping only the custom deep-link intent filter if needed, without duplicating permissions), and flush `ReactiveStore` on background.

8. **[risk] `APP-STRUCTURE.md` violations strangers will copy**
   - **Where:** `apps/showcase/src/main/kotlin/crow/showcase/{model/ShowcaseState.kt,studios/*,ShowcaseApp.kt}`
   - **What's wrong:**
     1. **Layer packaging (`model/`, `studios/`):** `APP-STRUCTURE.md` §1 prescribes feature packages + `data/` + `chrome/` once past ~3 screens (`FloatingGlassChrome.kt` belongs in `chrome/`, not `studios/`).
     2. **Design system imported in model layer (`ShowcaseState.kt:3`):** `crow.showcase.model` imports `crow.lens.LensColors`, violating `APP-STRUCTURE.md` §2.3.
     3. **Leaked default `ShowcaseStore` in `Context` (`ShowcaseState.kt:64`):** `contextOf(ShowcaseStore())` allocates an unclosed `ReactiveStore` at class load time.
     4. **Manual signal sync instead of `ReactiveStore.state(key)` (`ShowcaseState.kt:39-57`):** Hand-writes a `StoreCodec<String>` (core already has `StoreKey.string`) and mirrors `reactiveStore` into a second `walNote` signal (`APP-STRUCTURE.md` §4: derive, don't copy).
     5. **`createGraph` inside `@Ui` (`DataDeviceStudio.kt:187`):** Directly teaches the `APP-STRUCTURE.md` §3/§11 anti-pattern (and planned `CR30xx` warning); also `@ScopeKey fun studioScopeKey(): Int = 0` (`:104`) is hardcoded to `0` so it never demonstrates dynamic key switching.
   - **Fix:** Move `ShowcaseStore` onto a root `@AppGraph`, replace `LensColors` in `model/` with plain ARGB tokens, use `StoreKey.string` + `reactiveStore.state(walNoteKey)`, and demonstrate `ScopeHost` under the root graph with a switchable scope key.

9. **[risk] Theme, lifecycle, and navigation rough edges in studios**
   - **Where:** `ShowcaseApp.kt:45,105-108`, `MainShell.kt:114-122,243-245`, `ParallaxScrollStudio.kt:145-147`, `OverlaysTourStudio.kt:103,275`
   - **What's wrong:**
     1. `ShowcaseApp.kt:107` hardcodes `containerColor = 0xFF09090B.toInt()` on `ContainerTransformNavTransition`, flashing black in Light mode.
     2. `ShowcaseApp.kt:45` uses unsaved `BackStack` and `MainShell.kt:114-122` unmounts inactive tabs on every switch, discarding orb positions, OKLCH sliders, and 3D deck state.
     3. `OverlaysTourStudio.kt:275` uses static `.glass(if (Lens.colors.dark) ..., dShape)` instead of reactive `style = { ... }` (`crow-design-systems/SKILL.md:75`), and `:103` hardcodes `Dispatchers.Unconfined` in production UI (`crow-navigation/SKILL.md:68` notes custom dispatchers are for unit tests).
     4. `MainShell.kt:243-245` and `ParallaxScrollStudio.kt:145-147` set `refreshing.value = true` and immediately `refreshing.value = false` synchronously, so the refreshing state never runs.
   - **Fix:** Use theme-driven container color / `savedBackStack`, switch `OverlaysTourStudio` to reactive `style = { ... }` and default dispatcher, and use `currentCoroutineScope().launch { delay(...); ... }` for pull-to-refresh feedback.

10. **[risk] `ShowcaseTest.kt` misses reactive leak checks and key interactive paths**
    - **Where:** `apps/showcase/src/test/kotlin/crow/showcase/ShowcaseTest.kt:17-202`
    - **What's wrong:** Zero `subscriberCount(...) == 0` leak assertions after popping studios (`APP-STRUCTURE.md` §8 / `crow-testing`); never taps `"Your Own"`/`"Tap Action"` (would have caught Bug #1), never sends duplicate chat messages (Bug #3), never tests invalid handle submission (Bug #5), and `rendersShowcaseSnapshots` only checks `f.length() > 1000L` in dark mode.
    - **Fix:** Assert `subscriberCount == 0` on `ShowcaseStore` signals after each studio pops, and add targeted tests for `OwnedButton`, duplicate chat send, form validation, and light mode.

### Nits

11. **[nit] Unused imports across 6 studio files**
    - **Where:** `FloatingGlassChrome.kt:20` (`clip`); `ParallaxScrollStudio.kt:10,42` (`ArrowBack`, `clip`); `CarouselPhysicsStudio.kt:20` (`ArrowBack`); `GesturesChatStudio.kt:17` (`ArrowBack`); `OverlaysTourStudio.kt:22` (`ArrowBack`); `DataDeviceStudio.kt:38` (`ArrowBack`).
    - **Fix:** Remove unused imports.
