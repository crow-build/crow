---
name: crow-testing
description: >-
  Write, run, and debug headless UI tests, CLI @Preview PNG snapshots (crow preview --out),
  accessibility checks, reactive leak assertions (subscriberCount), property tests, and Android
  emulator visual checks for Crow apps: crow-runtime-test (pure-JVM TestProcessHost, TestAppHost,
  TestNavRuntime for crow test), crow-query TestQueryClock, crow-ui-test (headless { } with
  darkTheme, HeadlessApp, frame/frames/settle, tap/drag/fling/type/imeAction/key/back/resize,
  dump, png, find/findAll), crow test (plain-JVM and forked Robolectric), crow preview --out
  and crow_preview MCP tool, headlessRender, and emulator-5554 verification. Use whenever writing
  tests for Crow UI, verifying zero reactive leaks, reproducing UI bugs, rendering headless
  screenshots or @Preview PNGs, or checking screens on the emulator.
license: Apache-2.0
metadata:
  framework: crow
  version: "0.1.4"
---

# Crow Headless UI Testing & Visual Verification

Crow splits JVM testing cleanly into two artifacts, and `crow test` runs **both** with zero Gradle:
- **Pure-JVM unit tests (`:crow-runtime-test`, runs in-process under `crow test` in ~0.5 s):** `crow.runtime.TestProcessHost`, `crow.runtime.TestAppHost`, and `crow.runtime.TestNavRuntime`. Pair with `crow.query.TestQueryClock`, `crow.state.TestMachineClock`, and `crow.store.InMemoryStoreBackend`. Plain-JVM-only suites never spawn the headless worker or download Robolectric.
- **Headless Android UI tests (`:crow-ui-test`, re-exports `:crow-runtime-test`, runs under `crow test` via a forked Robolectric worker or under Gradle):** real `CrowView`, real layout/input/focus/semantics, merged `assets/` (including `crow-symbols` fonts), and Skia/Minikin `NATIVE` PNG rendering — no emulator needed for behavioral verification, plus `crow preview --out <dir>` for `@Preview`/`@PreviewGraph` PNG snapshots and clean emulator workflows for GPU/glass/real-device visual checks. `crow new` adds both `crow-runtime-test` and `crow-ui-test` to `testDependencies` and generates `HomeScreenTest.kt`.

## Minimal Headless Test Template

Declare `"build.crow:crow-ui-test": "bom"` in `crow.jsonc` `testDependencies` (or `testImplementation("build.crow:crow-ui-test:0.1.4")` / `project(":crow-ui-test")` in Gradle with `unitTests.isIncludeAndroidResources = true` and `src/test/resources/robolectric.properties` setting `sdk=35` and `graphicsMode=NATIVE`; `crow test` provides that fallback automatically). Pass `darkTheme = true` to `headless(darkTheme = true)` to mount dark from frame 0.

```kotlin
@RunWith(RobolectricTestRunner::class)
class CounterScreenTest {
    @Test fun tappingIncrementsAndSurvivesDarkMode() {
        headless(widthDp = 411, heightDp = 891) {
            MaterialTheme { CounterScreen() }
        }.use { app ->
            app.settle()
            app.tap("Increment")
            app.settle()
            assertNotNull(app.findOrNull("Count: 1"))

            app.setDarkTheme(true)
            app.settle()
            // Inspect layout/semantics tree or export PNG when debugging:
            // println(app.dump())
            // app.png(File("build/counter-dark.png"))
        }
    }
}
```

## Verification Checklist for Every UI Feature / Demo

1. **Open every interactive surface in a headless test:** Tap what opens every sheet, dialog, menu, popover, tooltip, and modal route (overlays often crash only when opened, which isolated component tests miss).
2. **Test adaptive layouts & host events:** Exercise `app.resize(widthDp, heightDp)`, `app.windowInsets(statusBars = 24.dp, navigationBars = 48.dp, ime = 300.dp)` (a headless window has no insets until you set them), `app.setDarkTheme(true)`, `app.setReducedMotion(true)`, `app.back()`, and `app.openDeepLink(...)` where applicable.
3. **Assert zero subscriber leaks on unmount/pop/row-removal:** Assert `subscriberCount(signal) == 0` after popping a screen, closing an overlay, or removing a `For` / `LazyColumn` item.
4. **Verify agent readiness & semantic automation (`crow-agent-bridge`):** Call `app.assertAgentReady()` to verify every actionable node has a unique non-blank name and non-empty custom actions, and drive screens semantically with `app.agent().act(...)` (or `app.agent().start(...)` when testing a suspending `AgentPolicy.allow` approval sheet).
5. **Render PNGs or inspect on emulator for visual changes:**
   - App `@Preview` / `@PreviewGraph` PNGs (zero Gradle, no device): run `crow preview --out build/previews [--filter <q>] [--density <f>] [--dump] [--json]` (or the `crow_preview` MCP tool).
   - Repo demo render (no device): run [scripts/headless_render.sh](scripts/headless_render.sh) or `gradle :benchmarks:e1:headlessRender -Pscreen=gallery`.
   - Real GPU / Liquid Glass / AGSL shaders / elevation shadows: verify on the Android emulator (`adb -s emulator-5554 ...`) because software Canvas in Robolectric draws glass fallbacks and skips HWUI elevation shadows.

## Driving a Live Headless Device (`crow dev --headless` & MCP)

When iterating on a running app without an emulator or physical phone (including on Linux x86_64 cloud machines), start a persistent Android 15 headless session backed by Robolectric + Skia native graphics:

- **Start / manage session:** `crow dev --headless [--device phone|tablet|foldable|small] [--size WxH] [--density 1.5] [--dark] [--detach]` or MCP `crow_session(action="start"|"status"|"checkpoint"|"restart"|"stop"|"config"|"permissions"|"clock")`. Default viewport is `411x914 dp` at `1.5x` density.
- **Inspect & act semantically:**
  - CLI: `crow inspect snapshot [--text ... --kind ... --within ...] --target headless`, `crow act tap|type|scroll|back|wait|--steps --target headless`, `crow inspect screenshot --out shot.webp [--node <ref|label>] --target headless`.
  - MCP: `crow_snapshot`, `crow_act(steps=[...], screenshot=true)` (one-call settled snapshot + inline WebP image block), `crow_screenshot(node=..., format="webp")`, `crow_logs(cursor=...)`, `crow_hot_reload(screenshot=true)` (Kotlin-only edits reload via `CMD_RELOAD_CLASSES` keeping UI state; resource/manifest edits checkpoint and restart automatically preserving `app-data/`).
- **Waiting & clock control:** Put `{"action":"waitFor","text":"..."}` (or `kind`, `absent`) as the first step of a `crow_act` call; headless settle fast-forwards up to 2 s virtual (125 frames) under a 15 s wall-clock deadline. Freeze/advance time via `crow_session(action="clock", clockAction="freeze"|"unfreeze"|"advance", advanceMs=...)` (time-dependent `waitFor` steps are refused while frozen).
- **Secret masking & fidelity boundary:** Both phone and headless screenshots automatically mask `agentSecret()`, `agentHidden()` containers, and password fields before cropping or encoding, and `crow_trace` drops wall/GPU durations headless. Use a phone (or remote `ADB_SERVER_SOCKET`) / emulator when verifying real GPU shaders, Liquid Glass refraction, HWUI shadows, camera, BLE, or OS system sheets.

## Critical Footguns to Avoid

- **Always wrap `headless { }.use { app -> ... }`:** Failing to close `HeadlessApp` leaks `Owner`, `Reactivity.scheduler`, `Motion.clock`, and `Motion.timeScale` into subsequent tests.
- **`settle()` with continuous animations:** `settle()` throws `AssertionError` if an indeterminate spinner (`CircularProgressIndicator`, `ActivityIndicator`), continuous `SymbolEffect.Pulse`/`Breathe`, or AGSL `uTime` shader keeps requesting frames. Use `app.frames(20)` instead of `settle()`, or set `Motion.timeScale = 0f` when appropriate.
- **`type()` requires focus first:** `app.type("hello")` throws `IllegalStateException` unless a `TextFieldNode` is tapped/focused first (`app.tap(app.findAll { it is TextFieldNode }.first().let { ... })` or tap its placeholder/label).
- **Async coroutines under Robolectric:** Robolectric's manual looper does not wait for background threads. Prefer fake synchronous/zero-delay dependencies (e.g., `createGraph<AppGraph> { replace<Api>(FakeApi()) }`, `InMemoryStoreBackend()`, test `CoroutineDispatcher` for `TourController`), or advance frames after awaiting completion.
- **`drag()` vs `fling()`:** `drag()` pauses 200ms before lifting so release velocity is 0 (no momentum); use `fling()` to test `OverScroller` momentum and snap physics.
- **Multi-device `adb` safety:** Always pass `-s <serial>` (e.g., `-s emulator-5554`). Never touch a physical phone without explicit request and foreground-activity verification.
- **Shared harness rule (contributors):** Write tests against `HeadlessApp`'s public API; only extend `Headless.kt` when a real harness gap is demonstrated.

## Helper Scripts & References

- **Headless render / test runner script:** [scripts/headless_render.sh](scripts/headless_render.sh)
- **Zero-Gradle CLI & MCP testing:** Run `crow test [filter]` (runs both plain-JVM `crow-runtime-test` suites in-process and `@RunWith(RobolectricTestRunner::class)` `crow-ui-test` suites in a forked Android 15 worker without Gradle), `crow preview --out <dir> [--filter] [--density] [--dump] [--json]` (renders `@Preview`/`@PreviewGraph` PNGs + `previews.json` in one warm sandbox), `crow dev --headless` (persistent Android 15 headless session with live hot reload & checkpointing), `crow build --release --bundle` (offline R8 + pinned `bundletool` AAB), or connect via `crow mcp` (exposes `crow_build`, `crow_test`, `crow_preview`, `crow_diagnostics`, `crow_hot_reload`, `crow_snapshot`, `crow_act`, `crow_inspect_signals`, `crow_trace`, `crow_screenshot`, `crow_session`, and `crow_logs`).
- **Complete `HeadlessApp`, `TestAppHost`, `TestProcessHost`, `TestNavRuntime`, saved-state & fake-DI testing API:** Read [references/headless-harness.md](references/headless-harness.md)
- **Emulator visual checks, `subscriberCount` leak guards, and property testing patterns:** Read [references/emulator-and-leaks.md](references/emulator-and-leaks.md)
