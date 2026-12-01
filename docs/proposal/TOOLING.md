# Proposal: Crow Tooling — `crow` CLI, Android Delta-DEX Hot Reload & Live Inspector

Status: active (Android-first) · Targets: `crow-cli/` (native Rust CLI), `:crow-build` (`crow-daemon`), `:crow-live`, `:crow-live-android` · Extends: [CROW.md](CROW.md) §19, [BUILD.md](BUILD.md)

---

## 1. The bar, stated fairly

A UI framework is judged as much by its edit-to-pixels loop, error recovery, and debugging ergonomics as by its runtime speed.

| Tooling surface | Incumbent bar | Where Crow wins |
|---|---|---|
| **Project & dev CLI** | Flutter CLI (`flutter create`, `flutter run`), Vite, Cargo | Native Rust `crow` CLI (`crow-cli/`) backed by a persistent `crow-daemon` driving real Android (`adb forward` delta DEX) with edits on screen in ~0.6 s on a Snapdragon 695 phone: ~0.33 s host compile and dex, then ~100 ms to apply on the device ([HOT-RELOAD.md](../benchmarks/HOT-RELOAD.md)) — zero Gradle daemon invocation per edit. |
| **On-Device & Headless Verification** | Jetpack Compose `@Preview` (Studio-only, full Gradle compile + Layoutlib, 5–20 s) | Real Android device/emulator hot reload in **< 250 ms** plus millisecond JVM headless rendering (`crow-ui-test`) to PNG and structured semantics trees for CI and coding agents. |
| **UI & Reactive Inspector** | Compose Layout Inspector (recomposition counts), Flutter DevTools, Solid DevTools | Inspects both the live Android `LNode` layout/layer tree **and** the live reactive dependency graph (`Signal` → `Derived` → `Reaction`/`LocalGraph` slot) — no "why did this recompose?" guesswork, because nothing recomposes. |
| **Agent & MCP Tooling** | Manual shell scripts, ad-hoc adb wrappers | First-class structured CLI & MCP server backed by `crow-daemon` and `LiveProtocol` v2: compile diagnostics, live tree dumps, hit testing, screenshots, and hot reload in one protocol. |

---

## 2. What it looks like

### CLI workflow

```bash
# Scaffold an Android-native Crow app (crow.jsonc + src/)
crow new my-app --skin lens --routes --inject

# Build or run on a connected Android device/emulator
crow build --release
crow run

# Start live dev loop: warm K2 compiler + Android USB/emulator delta DEX
crow dev

# Inspect a running Android device or emulator (node tree, signals, PNG)
crow inspect tree --json
crow inspect signals --filter "Feed"
crow inspect screenshot --out /tmp/screen.png
```

---

## 3. Architecture & Semantics

### 3.1 Clean module split

Core modules (`crow-signals`, `crow-runtime`, `crow-ui`) stay lean and contain zero devtools serializers or network servers — only minimal nullable cold-path hooks (`0` allocations when disabled). All tooling lives in dedicated modules:

- **`:crow-live` (pure JVM):**
  - `WarmK2Compiler`: persistent in-process `K2JVMCompiler` (~230 ms warm compile with structured `CompileDiagnostic`).
  - `AndroidHotReloadClient`: `d8` delta-DEX compiler and TCP pusher over `adb forward`.
  - `LiveProtocol`: framed binary/JSON IPC constants (`CMD_INSPECT_TREE`, `CMD_HIT_TEST`, `CMD_INSPECT_GRAPH`, `CMD_TRACE_CAPTURE`, `CMD_SNAPSHOT_PNG`, etc.).
- **`:crow-live-android` (Android debug-only library):**
  - `CrowDevAgent`: debug-only receiver on the app's abstract socket `crow-dev:<applicationId>` (only adb and the app itself may connect: it loads code it's sent), reached via `adb forward tcp:19876 localabstract:…`, attached via `ProcessKey`, loading delta DEX through a flat `InMemoryDexClassLoader`, swapping `@HotComponent(key)` bodies via `HotRegistry.reload(...)`, and rolling back transactionally on error.
  - `AndroidTreeInspector` & `AndroidSignalGraphInspector`: serialize live `LNode` trees, hit tests, and reactive signal graphs on demand. Release APKs omit `:crow-live-android` completely.
- **`:crow-build` & `crow-cli/`:**
  - `CrowDaemonServer` hosts the warm K2 compiler, build pipeline, project scaffolder, and hot-reload session over a single daemon socket shared by CLI invocations and agent MCP clients.

---

## 4. Performance targets

| Metric | Target |
|---|---|
| `crow` CLI cold invocation (`crow-cli/`) | **< 5 ms** |
| `crow dev` warm K2 compile + delta DEX push → first pixel on Android | **≤ 250 ms** host + **≤ 40 ms** device reload |
| `crow inspect tree --json` latency | **≤ 15 ms** on 500-node screen |
| Release APK overhead of dev agent & inspection | **0 bytes** (not linked in release) |
