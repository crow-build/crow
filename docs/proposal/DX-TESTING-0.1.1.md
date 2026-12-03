# Proposal: Testing & Dev-Loop DX (0.1.1)

Status: **design proposal for review** (2026-12-03, Lane C2) · Driven by: 16-module showcase app feedback (`docs/agents/handoffs/feedback-showcase-app.md`) and `docs/ROADMAP.md` 0.1.1 DX batch · Targets: `:crow-runtime-test` (new), `:crow-query`, `:crow-ui-test`, `:crow-build`, `crow-cli/`

**Maintainer review (2026-12-03):** the crow-ui-test inventory (3 of 4 files Android-free), the `.kt`-only `SourceWatcher` and the internal `FakeClock` spot-checked against main 299e60a3; no corrections. The spike timings are from one macOS arm64 machine and are not committed as benchmarks.

Three independent DX proposals that make testing, visual verification, and manifest edits work end-to-end under the zero-Gradle `crow` CLI without sacrificing `checkCorePurity` or `crow-daemon` stability.

---

## 1. Pure-JVM Test Artifact (`:crow-runtime-test`) & `TestQueryClock`

### 1.1 Problem (with evidence)

`crow-ui-test` is an Android library (`crow-ui-test/build.gradle.kts:2`) that exports `api(project(":crow-ui"))`, `api("org.robolectric:robolectric:4.18.1")`, and `api("androidx.test:core:1.7.0")` (`crow-ui-test/build.gradle.kts:46-48`). Because `crow test` rejects `build.crow:crow-ui-test` up front (`crow-build/src/main/kotlin/crow/build/android/TestRunner.kt:197-208, 957-958`), plain-JVM tests that only need `ProcessHost`, `AppHost`, or navigation fakes cannot depend on `crow-ui-test` and must hand-write a ~25-line `ProcessHost` stub (`feedback-showcase-app.md §2.7`). Inside Crow itself, `:crow-system` pulls `:crow-ui-test` (`crow-system/build.gradle.kts:44`) even for its 6 plain-JVM test suites (`PermissionsFakeTest`, `FakeNotificationsTest`, `WorkFakeTest`, `FakeAlarmsTest`, `FakeForegroundTest`, `SystemFoundationTest`) that never touch Robolectric.

An inventory of every main source file in `crow-ui-test/src/main/kotlin/` shows that **3 of the 4 files are already 100% Android-free**:

| File | LOC | Package | Imports | Android / UI dep? |
|---|---|---|---|---|
| `crow/runtime/TestNavRuntime.kt` | 295 | `crow.runtime` | `crow.signals.*`, `crow.runtime.*`, `kotlin.time.Duration` | **No** (pure JVM) |
| `crow/ui/test/TestProcessHost.kt` | 133 | `crow.ui.test` | `crow.runtime.*`, `crow.signals.*` | **No** (pure JVM) |
| `crow/ui/test/TestAppHost.kt` | 280 | `crow.ui.test` | `crow.runtime.*`, `crow.signals.*` | **No** (pure JVM; has 2 `internal` hooks called by `Headless.kt:126, 312`) |
| `crow/ui/test/Headless.kt` | 1,084 | `crow.ui.test` | `android.*`, `androidx.test.*`, `org.robolectric.*`, `crow.ui.*`, `crow.motion.*` | **Yes** (`Bounds`, `HeadlessSplash`, `HeadlessApp`, `headless`) |

Separately, `crow-query` (already a pure-JVM module: `crow-query/build.gradle.kts:2`) defines `public interface QueryClock` (`crow-query/src/main/kotlin/crow/query/Policy.kt:54-80`), but its fake `FakeClock` is `internal` in test sources (`crow-query/src/test/kotlin/crow/query/QueryTestSupport.kt:10-45`). By contrast, sibling modules ship their deterministic fakes publicly in `src/main`: `TestMachineClock` in `crow-state` (`crow-state/src/main/kotlin/crow/state/MachineClock.kt:63`), `TestSystemClock` + `Fake*` in `crow-system`, `InMemoryStoreBackend` / `InMemorySecretStore` in `crow-store`, `TestCrowPlayer` in `crow-media`, and `InMemoryTipStore` in `crow-guide`.

### 1.2 Options

- **Option A — New pure-JVM module `:crow-runtime-test` (`build.crow:crow-runtime-test`) + promote `TestQueryClock` in `:crow-query`.**
  - Moves `TestProcessHost`, `TestAppHost`, and `TestNavRuntime` into `:crow-runtime-test` (`kotlin("jvm")`, depends only on `api(project(":crow-signals"))` and `api(project(":crow-runtime"))`).
  - `:crow-ui-test` adds `api(project(":crow-runtime-test"))`, so existing Robolectric tests see zero dependency change.
  - `TestQueryClock` lives in `:crow-query` (matching `TestMachineClock` in `:crow-state`) rather than forcing `:crow-runtime-test` and `:crow-ui-test` to depend on `:crow-query`.
  - *Trade-off:* Adds one small published JVM module (~10 files in Maven Central bundle, well inside the 600-file / 25 MiB budget in `docs/ROADMAP.md:52`), and keeps production `:crow-runtime` free of test harness classes.
- **Option B — Move `TestProcessHost`, `TestAppHost`, `TestNavRuntime` directly into `:crow-runtime` (`src/main`) + promote `TestQueryClock` in `:crow-query`.**
  - Zero new module, zero extra `testDependencies` entry; follows the same pattern as `crow-state`/`crow-system`/`crow-store`/`crow-media`.
  - *Trade-off:* Adds ~708 LOC (~15 KB bytecode) of test-only classes (`TestNavRuntime`, `TestAppHost`, `TestProcessHost`) to every debug APK, to `crow-compiler`'s / `crow-live`'s runtime classpath, and to production IDE autocomplete in `@Ui` files (R8 strips them in release, not debug).
- **Option C — Keep everything in `:crow-ui-test`, make Robolectric `compileOnly`.**
  - *Trade-off:* Breaks every existing `:crow-ui-test` consumer (who would have to declare Robolectric + `androidx.test:core` manually), and `:crow-ui-test` remains an Android `.aar` depending on `:crow-ui`, still failing `checkCorePurity` and pulling Android UI stubs into plain-JVM tests. Rejected.

### 1.3 Recommendation & API Sketch

**Choose Option A:** split `:crow-runtime-test` (pure JVM) from `:crow-ui-test`, and publish `TestQueryClock` inside `:crow-query`.

**Module boundaries & `checkCorePurity`:**
- `:crow-runtime-test` uses `kotlin("jvm")`, `id("crow.publish")`, `id("crow.abi")`, `explicitApi()`, `jvmToolchain(17)`. Dependencies: `api(project(":crow-signals"))`, `api(project(":crow-runtime"))`.
- Add `"crow-runtime-test"` to `pureCoreModules` (`build.gradle.kts:29-36` — enforced by `checkCorePurity`), `coreModules` (`build.gradle.kts:86-101` — enforced by `checkCoreIndependence`), `publishedModules` (`build.gradle.kts:175-200` — covered by `checkApi` and Dokka), `settings.gradle.kts`, and `crow-bom/build.gradle.kts`.
- `:crow-ui-test` replaces the three files with `api(project(":crow-runtime-test"))`. `Headless.kt` (`Bounds`, `HeadlessSplash`, `HeadlessApp`, `headless`) stays in `:crow-ui-test`.
- `crow new` (`ProjectScaffolder.kt`) adds `"build.crow:crow-runtime-test": "bom"` to `testDependencies` by default (it is tiny, pure JVM, and works immediately in `crow test`).

**Package & ABI migration:**
- `TestNavRuntime` stays in `package crow.runtime` (unchanged binary and source ABI).
- `TestProcessHost` and `TestAppHost` move to `package crow.runtime` (matching `ProcessHost`, `AppHost`, `TestNavRuntime` — no misleading `crow.ui.test` package in a UI-free module). To keep `0.1.0` tests compiling without breakage, `:crow-ui-test` keeps `@Deprecated(..., ReplaceWith("crow.runtime.TestProcessHost")) public typealias TestProcessHost = crow.runtime.TestProcessHost` (and same for `TestAppHost`) in `package crow.ui.test` until `0.2.0`.
  - *ABI note:* Because Crow is `0.1.x`, moving the JVM class FQN from `crow.ui.test.*` to `crow.runtime.*` is a **source-compatible** change (via typealias) and a **binary ABI change** in `crow-ui-test.api` (`gradle updateApi` updates both dumps). If strict binary compatibility across `0.1.0 -> 0.1.1` is required, keep `package crow.ui.test` on `TestProcessHost`/`TestAppHost` inside `:crow-runtime-test` (100% binary + source compatible, slight package-name wart). *Open question for founder.*
- **Cross-module hooks on `TestAppHost`:** Today `Headless.kt:126, 312` calls two `internal` methods on `TestAppHost` (`TestAppHost.kt:62-70`):
  ```kotlin
  // In :crow-runtime-test (package crow.runtime)
  public class TestAppHost(
      initialDarkTheme: Boolean = false,
      initialFontScale: Float = 1f,
      initialDensity: Float = 1f,
      initialLayoutDirection: LayoutDirection = LayoutDirection.Ltr,
      initialReducedMotion: Boolean = false,
      initialLocaleTag: String = "en-US",
      processHost: ProcessHost? = null,
      splashTimeoutScheduler: ((delayMillis: Long, onTimeout: () -> Unit) -> () -> Unit)? = null,
  ) : AppHost {
      /** Binds [host] so permission prompt results forward to [ProcessHost.reportPermissionResult]. */
      public fun attachProcessHost(host: ProcessHost?) { ... }
      /** Replaces the timer used by `SplashHold(timeout = ...)`, e.g. with a virtual clock. */
      public fun setSplashTimeoutScheduler(
          scheduler: (delayMillis: Long, onTimeout: () -> Unit) -> () -> Unit
      ) { ... }
  }
  ```
  Making both public is genuinely useful in pure-JVM tests (wiring `TestAppHost` + `TestProcessHost` for `crow-system`'s `FakePermissions`, and driving `SplashHold` timeouts without Robolectric).

**`TestQueryClock` in `:crow-query` (`crow-query/src/main/kotlin/crow/query/TestQueryClock.kt`):**
Matches `TestMachineClock` (`crow-state/src/main/kotlin/crow/state/MachineClock.kt:63-141`) in naming and `Duration` ergonomics:
```kotlin
package crow.query

public class TestQueryClock(initialTimeMillis: Long = 0L) : QueryClock {
    public val pendingCount: Int
    override fun nowMillis(): Long
    override fun schedule(delayMillis: Long, task: () -> Unit): Disposable
    /** Advances virtual time by [duration], running due timers in (at, seq) order and flushing after each. */
    public fun advanceBy(duration: Duration)
    public fun advanceTo(millis: Long)
}
```

**Compose comparison:** Jetpack Compose has no pure-JVM equivalent to `ProcessHost` or `NavHost` test harnesses — testing navigation or `Activity`/lifecycle/config changes requires Robolectric or AndroidX `ActivityScenario`. Crow's pure-JVM `crow-runtime` lets apps test `@AppGraph(inputs = [ProcessHost::class])`, `BackStack`/`Router`, `crow-system` fakes, and `QueryClient` on plain JVM in milliseconds via `crow test`.

### 1.4 Test Plan (what fails first)

1. Write a plain-JVM test in `:crow-runtime-test` exercising `TestProcessHost` + `TestAppHost.attachProcessHost` + `TestNavRuntime` with zero Robolectric dependency; watch it fail to compile before the module exists.
2. Add a `crow-build` `TestRunner` integration test with `"build.crow:crow-runtime-test"` in `testDependencies` running a `TestProcessHost` test under `crow test`; watch it fail before the split.
3. Add a `crow-query` test constructing `TestQueryClock()` from a separate package (`crow.query.external` or `crow-runtime-test`) asserting stale/GC/retry timing via `advanceBy(5.minutes)`; watch it fail while `FakeClock` is `internal`.
4. Verify `gradle checkCorePurity checkCoreIndependence checkApi` passes and `TestNavRuntimeTest` moves into `:crow-runtime-test` while `TestProcessHostTest`/`TestAppHostTest` keep passing in `:crow-ui-test` through the `api` re-export.

### 1.5 Risks & Effort

- **Effort:** **S** (mechanical move, BOM/publishing wiring, `TestQueryClock` promotion, ABI dump update).
- **Risks:** Binary ABI bump on `crow.ui.test.TestProcessHost`/`TestAppHost` if packages change in `0.1.1` (mitigated either by keeping `crow.ui.test` until `0.2.0` or explicitly accepting the 0.1.x source-compatible typealias).

---

## 2. Headless UI Tests (`crow test`) & CLI Previews (`crow preview --out`)

### 2.1 Problem (with evidence)

Today `crow test` hard-rejects `build.crow:crow-ui-test` and `org.robolectric:robolectric` (`TestRunner.kt:197-208, 957-958`) because:
1. `TestRunner.kt:453-563` invokes `@Test` methods reflectively inside an in-process `URLClassLoader` and completely ignores `@RunWith(RobolectricTestRunner::class)`.
2. `TestRunner.kt` builds no Android test resource bundle (`com/android/tools/test_config.properties`, merged manifest, binary resource `.ap_`, `R.class`, `assets/`).
3. `crow test` has no Robolectric offline SDK jar (`android-all-instrumented`) setup, and `org.robolectric:nativeruntime:4.18.1` pulls `nativeruntime-dist-compat:1.0.20` (**157 MB** on disk) as a `runtime` transitive dependency (`nativeruntime-4.18.1.pom`), which previously caused `crow test` to stall silently for 60s+ (`feedback-showcase-app.md §2.1`).
4. `@Preview` and `@PreviewGraph` exist in `crow-runtime` (`crow-runtime/src/main/kotlin/crow/runtime/Preview.kt:23-40`) and `crow new` already emits `@Preview` functions (`ProjectScaffolder.kt:487-503`), yet **nothing in `crow` renders them**. Rendering any UI snapshot today requires Gradle + Robolectric NATIVE graphics.

### 2.2 Investigation & Spike Measurements

We inspected Robolectric `4.18.1` bytecode (`DefaultManifestFactory`, `DefaultSdkProvider`, `LocalDependencyResolver`, `RobolectricTestRunner`) and `crow-build`'s `AndroidBuildPipeline.kt` + `MavenResolver.kt`, then ran a standalone zero-Gradle `java` spike against `crow-ui-test`'s `HeadlessHarnessTest` (offline cached SDK 34, `graphicsMode=NATIVE`, OpenJDK 21.0.2 on macOS arm64, `crow-ui-test` release runtime jars):

**What Robolectric 4.18.1 actually needs outside Gradle (verified via `javap` and spike):**
- **Three properties in `/com/android/tools/test_config.properties` on classpath** (`DefaultManifestFactory.identify`):
  - `android_custom_package` (`manifest.packageName`)
  - `android_merged_manifest` (merged `AndroidManifest.xml`, already produced by `AndroidBuildPipeline.kt`)
  - `android_resource_apk` (binary `.ap_` from `aapt2 link`)
  - *Important gap found in `AndroidBuildPipeline.kt:545-557, 731`:* `crow-build` currently packages `assets/` (including `crow-symbols` subsetted variable fonts) only in `ApkPackager`, **not** into `aapt2 link`'s `base.apk`. Robolectric's binary `ApkAssets` reads assets out of `android_resource_apk` (and `android_merged_assets`), so test resource linking must include merged `assets/` (e.g. `aapt2 link -A <mergedAssetsDir>` or zipping `assets/` into `test-resources.ap_`).
- **`robolectric.properties` fallback on classpath:** `sdk=34` + `graphicsMode=NATIVE` (SDK 34 runs on JDK 17+ and covers all `crow-ui` APIs; `crow-ui-test/src/test/resources/robolectric.properties:1-5`). Project's own `src/test/resources/robolectric.properties` precedes it on classpath so projects can override.
- **JVM flags:** `-Djava.awt.headless=true --add-opens=java.base/java.io=ALL-UNNAMED -Drobolectric.offline=true -Drobolectric.dependency.dir=<dir>`.
- **First-run cache size (measured on disk from Maven artifacts):**
  - `org.robolectric:android-all-instrumented:14-robolectric-10818077-i7` (SDK 34): **144 MB**
  - `org.robolectric:nativeruntime-dist-compat:1.0.20` (all OS/arch Skia/Minikin/SQLite/ICU/fonts): **157 MB**
  - `org.robolectric:shadows-framework:4.18.1` (4.8 MB) + remaining Robolectric/androidx jars (~1–2 MB): **~6 MB**
  - **Total first-run download (cached once globally under `~/.crow/cache/`):** **~307 MB** (114 classpath entries in `:crow-ui-test`, requiring a JVM `@argfile` to avoid `ARG_MAX`). `MavenResolver.kt:1085-1125` already supports `.module`, POM `<dependencyManagement>` BOM imports (`bc-jdk18on-bom`), `runtime` scope, and `<exclusions>`.
- **Non-daemon thread trap (found by running the spike):** After `JUnitCore.run()` returns, Robolectric leaves a non-daemon thread alive; the standalone JVM hung indefinitely until `System.exit(code)` was added.
- **Native memory & crash isolation:** Peak RSS was **333–361 MiB**, and Skia/JNI aborts (`ROADMAP.md:80`) terminate the host JVM. Robolectric **must never run in-process inside `crow-daemon`**.

**Measured zero-Gradle spike results (`SpikeRunner` + `/usr/bin/time -l`, macOS arm64, JDK 21.0.2, offline SDK 34):**

| Scenario | Wall Time | In-JVM Case Time | Peak RSS |
|---|---|---|---|
| Run 1: Fresh forked JVM, 1st PNG render (`pngWritesValidRenderedBitmapOfViewportSize`) | 3.52 s (all 4 cases) | **2,817 ms** (3,292 ms incl. runner init) | 361 MiB |
| Run 1: 2nd PNG render in **same JVM** (same test repeated, warm `AndroidSandbox`) | — | **24 ms** (27 ms incl. JUnit request) | — |
| Run 1: 3rd & 4th tests in same JVM (`dump*`, `demoExpandAndTapCounter`) | — | **66 ms**, **33 ms** | — |
| Run 2: Fresh forked JVM, 1 PNG test (warm OS page cache) | **3.02 s** | **2,461 ms** (2,929 ms incl. runner init) | 333 MiB |

*Takeaway:* Cold forked worker startup + native Skia + SDK 34 instrumentation is **~3.0 s**; every additional headless test or `@Preview` PNG in the **same worker** costs **~25 ms**. A suite of 20 headless tests or 10 `@Preview`s runs in **~3.5 s** total (plus ~0.4 s warm K2 compile = **~3.9 s**, vs 10–25 s in Gradle).

### 2.3 Options

- **Option A — Forked Robolectric worker JVM per invocation (shared by `crow test` and `crow preview --out`), with plain-JVM tests staying in-process.**
  - Plain-JVM tests (no `@RunWith`) still run in `crow-daemon`'s in-process `URLClassLoader` in ~0.5 s with zero Robolectric download.
  - Only `@RunWith(RobolectricTestRunner::class)` test classes and `crow preview --out` spawn the forked `HeadlessWorker` JVM (~3.0 s startup + ~25 ms/test or preview, 0 B idle RSS, 100% crash-isolated from `crow-daemon`, zero stale-classloader issues).
  - *Trade-off:* ~3.0 s fixed floor per invocation (vs ~0.5 s for plain JVM), and ~307 MB one-time global cache download on first headless run.
- **Option B — Persistent warm Robolectric worker JVM pooled inside `crow-daemon`.**
  - Keeps `librobolectric-nativeruntime.dylib` loaded across runs (~0.8–1.2 s saved on repeat runs).
  - *Trade-off:* Robolectric's `SdkSandboxClassLoader` caches compiled app/test classes for the sandbox lifetime, so recompilation still has to discard and rebuild the `AndroidSandbox` (~1.5–2 s). Holds ~350 MiB RSS idle until evicted, needs IPC protocol + crash restart logic. Can be added later behind the same worker boundary if 3.0 s feels slow.
- **Option C — Device/emulator-only previews (no Robolectric in `crow-build`), keep headless tests on Gradle.**
  - *Trade-off:* Breaks AI agents and CI without an emulator (`feedback-showcase-app.md §3.7`), leaves `crow new` unable to ship a UI test (`ROADMAP.md:63`), and forces users onto Gradle just to verify UI. Rejected.

### 2.4 Recommendation & API / CLI Sketch

**Choose Option A:** a shared `HeadlessWorker` (forked JVM + offline `RobolectricToolchain` + `TestResourcesBuilder`) powering both `crow test` and `crow preview --out <dir>`.

#### Shared machinery in `:crow-build` (`crow.build.headless`)
1. **`RobolectricToolchain`:** Downloads and SHA-256-verifies `android-all-instrumented-14-robolectric-10818077-i7.jar` (144 MB) once into `~/.crow/cache/robolectric/sdk-34/` with spinner/progress reporting (reusing `~/.m2/repository/org/robolectric/android-all-instrumented/...` if present and matching SHA-256). For `crow preview` in projects without `crow-ui-test` in `testDependencies`, resolves `build.crow:crow-ui-test:<manifest.crow.version>` (and its Robolectric transitive graph, cached globally in `~/.crow/cache/`).
2. **`TestResourcesBuilder`:** Reuses `AndroidBuildPipeline`'s manifest merge + `aapt2 compile`/`link` + `RClassEmitter` (cached by content hash under `.crow/build/headless/res/`), merges app + AAR + subsetted `crow-symbols` `assets/` into the test `.ap_`, and writes `.crow/build/headless/config/com/android/tools/test_config.properties` plus fallback `robolectric.properties` (`sdk=34`, `graphicsMode=NATIVE`).
3. **`HeadlessWorker` + `WorkerMain`:** Launches a forked `java` process with `@argfile` classpath, `--add-opens=java.base/java.io=ALL-UNNAMED`, `-Djava.awt.headless=true`, `-Drobolectric.offline=true`, `-Drobolectric.dependency.dir=...`. Request/result payloads pass via JSON files in `.crow/build/headless/ipc/` (and progress events on a dedicated pipe/file descriptor or prefixed sentinel line) so user `println` never corrupts IPC. Calls `System.exit(exitCode)` on exit.
   - **Mode `test`:** Runs JUnit 4 `JUnitCore` over `@RunWith(RobolectricTestRunner::class)` classes (supporting `--filter`, `@Ignore`, `@Before`/`@After`, `TestCaseResult` with failure location). Plain-JVM test classes in the same project continue running in-process first; if none use `@RunWith`, the worker never starts and nothing is downloaded.
   - **Mode `preview`:** Scans `main-classes` with ASM for `Lcrow/runtime/Preview;` and `Lcrow/runtime/Preview$Container;` (verified in `crow-runtime-0.1.0.jar`) plus `Lcrow/runtime/PreviewGraph;`. Validates each target is a top-level `static` `@Ui` method with descriptor `(Lcrow/runtime/UiScope;)V` (clear diagnostic otherwise). Runs one synthetic Robolectric test method inside the worker that loops over every matched preview in the **same warm `AndroidSandbox`** (~25 ms each):
     - Creates a fresh `TestProcessHost().use { process -> ... }` (fixes `LocalProcessHost.current == null` in previews: `feedback-showcase-app.md §2.7`).
     - Calls `headless(widthDp, heightDp, density, fontScale, darkTheme, processHost = process, layoutDirection = if (rtl) Rtl else Ltr)` — **requires one small core addition:** adding `darkTheme: Boolean = false` to `headless(...)` (`Headless.kt:114-125`) and `HeadlessApp` (`Headless.kt:194-200`) so `@Preview(darkTheme = true)` mounts in dark theme from frame 0 without animating from light.
     - If `@PreviewGraph(G::class)` is present, instantiates `G` (via `createGraph` / generated `CrowGraph` factory) and wraps in `InjectHost(graph)`.
     - Calls `app.settle()`, writes PNG via `app.png(outFile)`, optionally writes `.tree.txt` (`app.dump()`).

#### User-facing commands & output layout (smallest surface)
- **`crow test [filter] [--locked] [--json]`** — *zero new flags!* Removing the fast-fail guard (`TestRunner.kt:197-208`) makes `build.crow:crow-ui-test` in `testDependencies` just work. On first headless run, a settled progress line prints `Downloading Android 14 headless runtime (307 MB)…`.
- **`crow preview --out <dir> [--filter <pattern>] [--density <float>] [--dump] [--json]`**
  - `--out <dir>` is required (matches prompt; avoids polluting the repo root by default).
  - `--filter <pattern>` matches `ClassName.functionName` or preview `name` (case-insensitive substring, same rule as `crow test --filter`). Non-matching filter exits 1 (`CLI.md §Agents and --json`).
  - `--density <float>` defaults to `2.625` (matching `headless()`'s default 411×891 phone density).
  - `--dump` also writes `<slug>.tree.txt` (`HeadlessApp.dump()`) next to each PNG for AI agents / diffing.
  - **Deterministic output layout under `<dir>`:**
    ```text
    <out>/
    ├── AppPreview__light-phone.png          # <FunctionName>__<slug(preview.name)>.png
    ├── AppPreview__dark-phone.png           # (omits __<slug> when single unnamed @Preview)
    └── previews.json                        # machine-readable index (also stdout for --json)
    ```
    When two files declare the same `@Preview` function name, prefix with the simple package-qualified file class (`home.HomeScreenPreview__...`). Duplicate unnamed `@Preview`s get `__1`, `__2`.
  - **`--json` envelope (and `previews.json`):**
    ```json
    {
      "ok": true,
      "durationMs": 3620,
      "outDir": "build/previews",
      "previews": [
        {
          "function": "com.example.app.AppKt.AppPreview",
          "name": "Light · Phone",
          "widthDp": 390, "heightDp": 844, "widthPx": 1024, "heightPx": 2216,
          "darkTheme": false, "rtl": false, "fontScale": 1.0,
          "png": "build/previews/AppPreview__light-phone.png",
          "durationMs": 28
        }
      ]
    }
    ```
  - Also expose `crow_preview` in `crow mcp` backed by the exact same daemon RPC (`build/preview`).

**Compose comparison:** Jetpack Compose `@Preview` renders via Layoutlib inside Android Studio (requires Gradle sync + IDE); CLI PNG rendering needs third-party Gradle plugins (Paparazzi / Roborazzi). Crow's `crow preview --out` works from any editor, CI, or coding agent with zero Gradle and zero emulator, rendering through Crow's real Android `crow-ui` + Skia/Minikin pipeline.

### 2.5 Test Plan (what fails first)

1. `crow-build` integration test: a project with `"build.crow:crow-ui-test"` and one `@RunWith(RobolectricTestRunner::class)` test calling `headless { Text("Hi") }.use { it.png(tmp) }` fails today with `TestRunner.kt:205` ("does not support Robolectric"); passes with valid non-blank PNG after implementation.
2. `crow-build` mixed-suite test: a project with 1 plain-JVM test + 1 Robolectric test runs both under `crow test`, reports both `TestCaseResult`s, and a plain-JVM-only project asserts `HeadlessWorker` is never spawned (stays < 1 s).
3. `crow preview` test on `ProjectScaffolder` (`crow new`) output: fails with unknown command today; after implementation renders both `AppPreview__light-phone.png` and `AppPreview__dark-phone.png` with distinct dark/light pixel histograms (verifying `darkTheme = true` takes effect at mount!).
4. Asset test: a `@Preview` rendering `crow-symbols` `Icon(Symbols.Rounded.Home)` produces non-empty glyph pixels (proving merged `assets/` reach Robolectric's `ApkAssets`).
5. Failure test: a `@Preview` with parameters or missing `@Ui` fails with a located diagnostic; a worker crash (`Runtime.getRuntime().halt(1)`) returns an `ok = false` error envelope without crashing `crow-daemon`.

### 2.6 Risks & Effort

- **Effort:** **L** (offline `RobolectricToolchain` + SHA-256 pin, `TestResourcesBuilder` with merged `assets/`, forked `HeadlessWorker` IPC, ASM `@Preview`/`@PreviewGraph` scanner, `crow preview` CLI + daemon RPC + MCP tool, `headless(darkTheme = ...)`).
- **Risks:**
  - **307 MB first-run download:** Must show clear download progress and work with `crow test --locked` / offline caches; document cache path in `crow doctor`.
  - **JDK 17 vs 21 + Robolectric SDK 35/36:** Pin SDK 34 by default (runs on JDK 17 and 21, `robolectric.properties:1-3`). If a project sets `sdk=36` in its own `robolectric.properties` on JDK 17, detect and emit a clear error naming Java 21.
  - **Native `File` image bug (`ROADMAP.md:80`):** Pre-existing Robolectric JNI bug when decoding `File` images; worker isolation ensures it never kills `crow-daemon` and returns a clean failure message.
  - **`@PreviewGraph` instantiation:** Requires checking how `crow-inject` generates `createGraph<G>()` entrypoints for arbitrary `KClass<*>` (unverified whether a generated graph always has a zero-arg or `(ProcessHost)` constructor — verify in `crow-inject` before implementing `@PreviewGraph`).

---

## 3. `crow dev` Auto-Restart on `crow.jsonc` / `crow.lock` Changes

### 3.1 Problem (with evidence)

In `CrowDaemonServer.handleLiveDev` (`CrowDaemonServer.kt:1678-1901`):
1. `SourceWatcher(effectiveRoots)` (`CrowDaemonServer.kt:1806`) watches **only** `effectiveRoots` (from `discoverAndroidDevSourceRoots`, `CrowDaemonServer.kt:2261-2287`) and filters strictly to `extension = "kt"` (`SourceWatcher.kt:29, 121, 181`). Neither `crow.jsonc`/`crow.toml` nor `crow.lock` is watched at all.
2. `applicationId` and `effectiveRoots` are computed **once** before the watch loop (`CrowDaemonServer.kt:1729-1730`), and `adb forward` is bound once (`CrowDaemonServer.kt:1751-1760`). Editing `crow.jsonc` (e.g., `crow add`, adding a permission, changing `symbols.keep`, `android.background`, `routes.enabled`, `applicationId`, or `sourceRoots.main`) has **zero effect** during `crow dev` until the developer manually presses Ctrl-C and reruns `crow dev`.
3. `restartForEdit` (`CrowDaemonServer.kt:1908-1932`) already implements the rebuild + reinstall + restart + fresh hot-reload session primitive (used when a `.kt` edit touches a `const val`, state-holding model, or DI graph: `HOT-RELOAD-STATE.md §2`), but it passes `emitProgress = {}` (silent during the 2–7 s rebuild), never re-runs `adb forward` if `applicationId` changed, and never refreshes watched source roots.

### 3.2 Change Classification (exhaustive over `CrowManifest.kt:52-216` & `CrowLock.kt:33-38`)

No `crow.jsonc` or `crow.lock` edit can be applied via delta-DEX hot reload (dependencies, `AndroidManifest.xml`, `resources.arsc`, `assets/`, generated `Routes.kt`/`CrowApplication.kt`, and Kotlin module mangling are all baked into the APK). Every change falls cleanly into **Ignore (no-op)** or **Full rebuild + reinstall + restart**:

| What changed | Action | Why (grounded in code) |
|---|---|---|
| Comments, whitespace, key order, `"$schema"` | **No-op** | Excluded from canonical `CrowManifest.manifestHash()` (`CrowManifest.kt:400-405`). |
| `testDependencies`, `sourceRoots.test` | **No-op** | Used only by `TestRunner.kt`, never packaged into the debug APK. |
| `android.proguardFiles`, `android.signing` | **No-op** | Release-only (`AndroidBuildPipeline.kt:542-543`; `crow dev` always builds debug with debug keystore). |
| `crow.lock` where only `"android-test"` variants changed | **No-op** | `CrowLock` keys variants separately (`"android-runtime"` vs `"android-test"`, `MavenResolver.kt:58, 73`). Prevents running `crow test` in terminal 2 from restarting `crow dev`! |
| `crow.lock` written by `crow dev`'s own rebuild | **No-op** | Suppress self-trigger by snapshotting post-build `crow.lock` runtime fingerprint before releasing the lock. |
| `dependencies`, `overrides`, `repositories`, `crow.*`, `crow.lock` `"android-runtime"` variants | **Full rebuild + reinstall + restart** | New/changed JARs, AARs, DEX classes, resources, or `.so` libraries. |
| `android.*` (except `proguardFiles`/`signing`): `permissions`, `background*`, `splash`, `icon*`, `theme`, `label`, `minSdk`/`compileSdk`/`targetSdk`, `versionCode`/`versionName`, `media`, `system`, `backup`, `supportsRtl`, `allowBackup`, `hotReload` | **Full rebuild + reinstall + restart** | Baked into `AndroidManifest.xml`, `Crow.Theme` / `resources.arsc`, or dev-agent inclusion (`AndroidBuildPipeline.kt:226`). If `android.hotReload` becomes `false`, rebuild+install and warn that live reload is now off. |
| `android.applicationId`, `app.packageName` | **Full rebuild + reinstall + restart + re-`adb forward`** | Changes installed package name and abstract socket `localabstract:crow-dev:<appId>` (`CrowDaemonServer.kt:1754`). |
| `app.name`, `app.version` | **Full rebuild + reinstall + restart** | `app.name` drives `kotlinModuleName` internal mangling (`CrowManifest.kt:227-228`). |
| `routes.*` (`enabled`, `dir`, `packageName`), `sourceRoots.main` | **Full rebuild + reinstall + restart + refresh watched roots** | Regenerates `Routes.kt` and changes which directories `SourceWatcher` monitors (`CrowDaemonServer.kt:2261`). |
| `symbols.*` (`subsetFonts`, `keep`) | **Full rebuild + reinstall + restart** | Regenerates subsetted Material Symbols `.ttf` in APK `assets/`. |

### 3.3 Options

- **Option A — Watch manifest + `crow.lock` alongside `.kt` roots with semantic dev-APK fingerprinting and automatic rebuild+reinstall+restart.**
  - Computes a pure `devApkFingerprint(manifest, lock)` covering only the runtime-affecting fields in §3.2 (and `"android-runtime"` lock variants).
  - Debounces config edits (`250 ms`) separately from `.kt` edits (`30 ms`) so `crow add` (which writes `crow.jsonc` then `crow.lock`) triggers **one** rebuild.
  - Reuses `restartForEdit` extended with live progress lines, `adb forward` refresh, and watcher-root reload.
  - *Trade-off:* Slightly more state inside `handleLiveDev` (dynamic root reload when `sourceRoots.main`/`routes.dir` change).
- **Option B — Restart unconditionally on any mtime change to `crow.jsonc` or `crow.lock`.**
  - *Trade-off:* Comment edits, `$schema` updates, adding a `testDependencies` entry, or running `crow test` in another terminal all wipe app state and trigger a 3–7 s rebuild; `crow dev`'s own `crow.lock` write loops unless guarded. Poor DX.
- **Option C — Print a warning ("`crow.jsonc` changed — restart `crow dev`") and do not rebuild.**
  - *Trade-off:* Forces manual Ctrl-C + restart on every `crow add`, permission, or `symbols.keep` edit — fails the user request.

### 3.4 Recommendation & Behavior Sketch

**Choose Option A.**

**Watcher design (`SourceWatcher.kt` + `CrowDaemonServer.kt`):**
- Extend `SourceWatcher` (or compose a small `DevWatcher`) to watch:
  1. Source roots (`effectiveRoots` + `routes.dir` when outside `effectiveRoots`, matching `Tier2HotReloadService.kt:545-562`), filtering `.kt`, **30 ms settle** (preserves ~0.6 s hot-reload latency).
  2. Project root (non-recursive) for `crow.jsonc`, `crow.toml`, and `crow.lock`, **250 ms settle** (absorbs atomic editor saves and `crow add`'s two-file write).
- Keep the current `DevBaseline(manifest: CrowManifest, devFingerprint: String, runtimeLockFingerprint: String, applicationId: String, watchedRoots: List<File>, manifestBroken: Boolean)`.
- On a config batch:
  1. Parse & validate manifest via `ManifestLoader.load(projectDir)` and read `CrowLock.readOrNull(lockFile)`.
  2. Compute `devFingerprint` (canonical `CrowManifest` excluding `$schema`, `testDependencies`, `sourceRoots.test`, `android.proguardFiles`, `android.signing`) and `runtimeLockFingerprint` (`"android-runtime"` variants only).
  3. If both equal the baseline (e.g. comment edit, `testDependencies` edit, or `crow test` writing `"android-test"` to `crow.lock`): clear `manifestBroken` if previously broken, log nothing (verbose: `crow.jsonc: no runtime changes, keeping running app`), done.
  4. Summarize the top-level reason cleanly (`dependencies changed`, `android.permissions changed`, `symbols.keep changed`, `crow.lock changed`, etc. — diffing canonical keys, capped at 2 names + `…`).
  5. Run full rebuild + install + launch under `withProjectLock(projectDir)` (`runOnDevice`), forwarding concise progress (`Rebuilding…`) so the terminal isn't silent for 3–7 s.
  6. If `applicationId` changed, re-run `AdbRunner.forwardToDevAgent(port, newAppId, serial)` (`CrowDaemonServer.kt:1754`).
  7. Refresh `hotReloadService` (`closeSession` + `warmUp`), snapshot the post-build `runtimeLockFingerprint` (preventing self-trigger on `crow.lock` writes), and if `watchedRoots` changed, restart `SourceWatcher` with the new roots.
  8. If `manifest.crow.version != CrowVersion.CURRENT`, emit a one-line warning (never prompt interactively inside `crow dev`).

**Terminal output (human & `--json`):**
```text
# Human TTY / piped (matches existing restartForEdit tone at CrowDaemonServer.kt:1931):
  ↻ crow.jsonc changed (dependencies, symbols.keep) — rebuilding…
  ✓ crow.jsonc: restarted the app in 3.4 s (dependencies, symbols.keep)

# On manifest syntax/validation error (does NOT exit crow dev):
  ✗ crow.jsonc: invalid manifest — rebuilding skipped until fixed
  error: android.minSdk (37) must be <= android.targetSdk (36)
    --> crow.jsonc:12:5

# On --json (NDJSON stream per CLI.md):
{"event":"rebuilding","trigger":"crow.jsonc","reason":"dependencies, symbols.keep"}
{"event":"restarted","trigger":"crow.jsonc","reason":"dependencies, symbols.keep","durationMs":3410,"ok":true}
{"event":"error","trigger":"crow.jsonc","ok":false,"diagnostics":[...],"message":"..."}
```

**Failure handling:**
- **Broken `crow.jsonc` (syntax/validation/deleted):** Mark `manifestBroken = true`, keep the last-good watcher & dev session alive, emit located `ManifestDiagnostics` (`CrowDaemonServer.kt:1719`), and do **not** exit. If a `.kt` file is saved while `manifestBroken == true`, re-validate `crow.jsonc` first; if still broken, print `Foo.kt: skipped reload while crow.jsonc has errors` instead of reloading against stale config.
- **Failed dependency resolution / compile / `adb install`:** Keep `crow dev` alive, keep the **previous** `DevBaseline` (so saving `crow.jsonc` again or fixing the `.kt` error retries cleanly; also if a `.kt` file is saved after a manifest-triggered compile failure, retry the full restart instead of attempting a delta reload against an unbuilt manifest!).
- **Concurrent edits during rebuild:** Any `.kt` or manifest edits that land while `withProjectLock` is rebuilding coalesce into one dirty re-check right after the rebuild finishes.

**Compose comparison:** Android Studio + Compose requires a manual Gradle Sync + Run restart after editing `build.gradle.kts` or `AndroidManifest.xml`. Auto-restarting `crow dev` on `crow.jsonc` / `crow.lock` brings Vite/Expo-grade config reactivity to native Android while never disturbing app state on test-only or comment edits.

### 3.5 Test Plan (what fails first)

1. `SourceWatcher` unit test: detects edits to `crow.jsonc` and `crow.lock` in project root while ignoring unrelated root files (e.g. `README.md`), and collapses a `crow.jsonc` + `crow.lock` write 100 ms apart into one settled event (fails today: `SourceWatcher` only watches `*.kt` under `src/`).
2. Fingerprint unit test: editing comments, `$schema`, `testDependencies`, `android.proguardFiles`, `android.signing`, or `"android-test"` in `crow.lock` produces identical `(devFingerprint, runtimeLockFingerprint)` (no restart); editing `dependencies`, `android.permissions`, `symbols.keep`, `routes.enabled`, `android.applicationId`, or `"android-runtime"` in `crow.lock` changes the fingerprint (triggers restart).
3. `CrowDaemonServer` dev-session test (with fake `runOnDevice`/fake `AdbRunner`):
   - Editing `crow.jsonc` to invalid JSONC emits an error event and keeps `live/dev` alive; fixing it triggers rebuild+restart and resumes `.kt` hot reload.
   - `runOnDevice` rewriting `crow.lock` during a manifest-triggered rebuild does **not** trigger a second rebuild (self-trigger guard).
   - Changing `android.applicationId` calls `forwardToDevAgent` with the new id.
   - Changing `sourceRoots.main` begins watching `.kt` files in the new directory.

### 3.6 Risks & Effort

- **Effort:** **M** (`DevWatcher` config channel + debounce, `devApkFingerprint` + `CrowLock` runtime filter, `handleLiveDev` restart/root-refresh/re-forward + failure recovery, NDJSON events).
- **Risks:**
  - **Self-trigger loop on `crow.lock`:** Prevented by updating the recorded `runtimeLockFingerprint` atomically after `runOnDevice` inside `withProjectLock`.
  - **IDE partial writes / `git checkout` storms:** 250 ms config settle window + coalescing re-check after rebuild avoids redundant back-to-back installs.
  - **`INSTALL_FAILED_UPDATE_INCOMPATIBLE` when changing `versionCode` downward:** Surface the existing actionable hint (`docs/ROADMAP.md:61`) and stay alive.

---

## Summary & Recommended Order

| # | Topic | Recommendation | Effort |
|---|---|---|---|
| 1 | Pure-JVM test artifact | Split `:crow-runtime-test` (pure JVM: `TestProcessHost`, `TestAppHost`, `TestNavRuntime`; `checkCorePurity` enforced) + public `TestQueryClock` in `:crow-query`. | **S** |
| 2 | Headless UI tests & `crow preview --out` | Shared forked `HeadlessWorker` (Robolectric 4.18.1 + offline SHA-256-verified SDK 34 `android-all` + `TestResourcesBuilder` with merged `assets/`), keeping plain-JVM tests in-process (~0.5 s) and batching headless tests / `@Preview`s (~3.0 s cold + ~25 ms each). | **L** |
| 3 | `crow dev` on manifest / lock changes | Watch `crow.jsonc`/`crow.toml`/`crow.lock` (250 ms settle) with semantic runtime-only fingerprinting; auto-rebuild+reinstall+restart, re-forward `adb`, refresh watched roots, stay alive on errors. | **M** |

Recommended build order: **1 → 3 → 2** (Topic 1 immediately unblocks pure-JVM `ProcessHost`/nav/query testing in `crow test` and simplifies Topic 2's preview host; Topic 3 is self-contained in `crow-build`; Topic 2 is the largest lift and builds cleanly on Topic 1).
