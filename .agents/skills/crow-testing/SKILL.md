---
name: crow-testing
description: >-
  Write, run, and debug headless UI tests, visual PNG snapshots, accessibility checks,
  reactive leak assertions (subscriberCount), property tests, and Android emulator visual
  checks for Crow apps and components: crow-runtime-test (pure-JVM TestProcessHost,
  TestAppHost, TestNavRuntime for crow test), crow-query TestQueryClock, crow-ui-test
  (headless { }, HeadlessApp, frame/frames/settle, tap/drag/fling/type/imeAction/key/back/resize,
  dump, png, find/findAll), headlessRender Gradle task, Robolectric
  NATIVE graphics setup, and emulator-5554 verification. Use whenever writing tests for
  Crow UI, verifying zero reactive leaks, reproducing UI bugs, rendering headless
  screenshots, or checking screens on the emulator.
license: Apache-2.0
metadata:
  framework: crow
  version: "0.1.0"
---

# Crow Headless UI Testing & Visual Verification

Crow splits JVM testing cleanly into two artifacts:
- **Pure-JVM unit tests (`:crow-runtime-test`, runs under `crow test` with zero Gradle/Robolectric):** `crow.runtime.TestProcessHost`, `crow.runtime.TestAppHost`, and `crow.runtime.TestNavRuntime` (`crow new` adds `"build.crow:crow-runtime-test": "bom"` to `testDependencies` automatically). Pair with `crow.query.TestQueryClock`, `crow.state.TestMachineClock`, and `crow.store.InMemoryStoreBackend`.
- **Headless Android UI tests (`:crow-ui-test`, re-exports `:crow-runtime-test`, runs on Robolectric via Gradle):** real `CrowView`, real layout/input/focus/semantics, and Skia/Minikin `NATIVE` PNG rendering — no emulator needed for behavioral verification, plus clean emulator workflows for GPU/glass/real-device visual checks.

## Minimal Headless Test Template

Require `testImplementation("build.crow:crow-ui-test:0.1.0")` (or `project(":crow-ui-test")` inside the Crow repo), `unitTests.isIncludeAndroidResources = true`, and `src/test/resources/robolectric.properties` with `sdk=34` and `graphicsMode=NATIVE`.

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
4. **Render PNGs or inspect on emulator for visual changes:**
   - Headless demo render (no device): run [scripts/headless_render.sh](scripts/headless_render.sh) or `gradle :benchmarks:e1:headlessRender -Pscreen=gallery`.
   - Real GPU / Liquid Glass / AGSL shaders / elevation shadows: verify on the Android emulator (`adb -s emulator-5554 ...`) because software Canvas in Robolectric draws glass fallbacks and skips HWUI elevation shadows.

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
- **Zero-Gradle CLI & MCP testing:** Run `crow test [filter]` (plain-JVM `@Test` runner without Gradle; works with `build.crow:crow-runtime-test` for `TestProcessHost`/`TestAppHost`/`TestNavRuntime`; Robolectric `crow-ui-test` suites run via Gradle), `crow build --release --minify` (offline R8), or connect via `crow mcp` (`crow_build`, `crow_test`, `crow_diagnostics`, `crow_hot_reload`, `crow_snapshot`, `crow_act`, `crow_inspect_signals`, `crow_trace`, `crow_screenshot`).
- **Complete `HeadlessApp`, `TestAppHost`, `TestProcessHost`, `TestNavRuntime`, saved-state & fake-DI testing API:** Read [references/headless-harness.md](references/headless-harness.md)
- **Emulator visual checks, `subscriberCount` leak guards, and property testing patterns:** Read [references/emulator-and-leaks.md](references/emulator-and-leaks.md)
