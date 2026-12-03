# Crow Testing Harnesses (`crow-runtime-test` & `crow-ui-test`) Reference

- **Pure-JVM harness (`:crow-runtime-test`, package `crow.runtime`):** `TestProcessHost`, `TestAppHost`, and `TestNavRuntime`. Zero Android/Robolectric dependency; runs in-process under `crow test` (`"build.crow:crow-runtime-test": "bom"` in `testDependencies`).
- **Headless UI harness (`:crow-ui-test`, package `crow.ui.test`):** `headless { }`, `HeadlessApp`, `Bounds`, `HeadlessSplash` (re-exports `:crow-runtime-test`, `:crow-ui`, Robolectric, `androidx.test:core`; deprecated `crow.ui.test.TestProcessHost`/`TestAppHost` aliases remain until `0.2.0`). Runs directly under `crow test` via a forked Robolectric Android 14 worker (no Gradle required) or under Gradle (`testDebugUnitTest`).

## CLI (`crow test` / `crow preview`) & Gradle Configuration

In a `crow.jsonc` project, add `"build.crow:crow-ui-test": "bom"` under `testDependencies` (included by default in `crow new`) and run `crow test` or `crow preview --out build/previews`. `crow test` and `crow preview` automatically provide a fallback `robolectric.properties` (`sdk=34`, `graphicsMode=NATIVE`), merge app + AAR `assets/` (including `crow-symbols`), and cache the SHA-256-verified Android 14 Robolectric SDK once under `~/.crow/cache/robolectric/sdk-34/`.

For Gradle modules:

```kotlin
// Module build.gradle.kts:
android {
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}
dependencies {
    testImplementation(project(":crow-ui-test"))
}
```
Create `src/test/resources/robolectric.properties`:
```properties
sdk=34
graphicsMode=NATIVE
```
Annotate test classes with `@RunWith(RobolectricTestRunner::class)`.

## `headless(...)` & `HeadlessApp` API

```kotlin
fun headless(
    widthDp: Int = 411,
    heightDp: Int = 891,
    density: Float = 2.625f,
    fontScale: Float = 1f,
    processHost: ProcessHost? = null,
    layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    reducedMotion: Boolean = false,
    splash: HeadlessSplash? = null,
    darkTheme: Boolean = false,
    content: @Ui () -> Unit,
): HeadlessApp
```

| Category | Members on `HeadlessApp` |
|---|---|
| **Geometry & Host** | `widthDp`, `heightDp`, `widthPx`, `heightPx`, `density`, `host: CrowView`, `root: LNode`, `appHost: TestAppHost`, `windowState: ResolvedWindowState`, `resize(widthDp, heightDp)`, `windowInsets(statusBars, navigationBars, ime)` (dp; none until set) |
| **Frame Loop** | `hasPendingWork(): Boolean`, `frame(dtMillis: Long = 16L)`, `frames(count: Int)`, `settle(maxFrames: Int = 600): Int` |
| **Inspection** | `dump(includeAnchors: Boolean = false): String`, `png(file: File): File`, `find(text: String): Bounds` (exact match first, then substring, across `TextNode.text`, `TextFieldNode.state.text`, `node.contentDescription`; skips hidden/dormant/inert), `findOrNull(text: String, onScreenOnly: Boolean = false): Bounds?`, `findAll(predicate: (LNode) -> Boolean): List<Bounds>`, `isOnScreen(bounds: Bounds): Boolean` |
| **Input** | `tap(text: String)`, `tap(xDp: Float, yDp: Float)`, `drag(fromXDp, fromYDp, toXDp, toYDp, steps = 10, durationMs = 200L)` *(0 release velocity)*, `fling(fromXDp, fromYDp, toXDp, toYDp, steps = 5, durationMs = 60L)` *(triggers `OverScroller`)*, `type(text: String)` *(`\n`→ENTER, `\b`→DEL)*, `imeAction(action: Int? = null)`, `key(keyCode: Int, metaState: Int = 0)`, `back(): Boolean` |
| **Host Events** | `setLifecycle(HostLifecycle)`, `trimMemory(MemoryPressure)`, `setDarkTheme(Boolean)`, `setFontScale(Float)`, `setReducedMotion(Boolean)`, `openDeepLink(uri: String)`, `setPermission(permission, status, onPromptResult = status)` *(each runs `frame(0L)`)* |

- **`Bounds(left, top, right, bottom)`** (in dp): `width`, `height`, `centerX`, `centerY`.
- **`TestAppHost` (`package crow.runtime`, in `:crow-runtime-test`):** Also exposes `setDensity(Float)`, `setLayoutDirection(crow.runtime.LayoutDirection)`, `setLocaleTag(String)`, `attachProcessHost(ProcessHost?)`, and `setSplashTimeoutScheduler((Long, () -> Unit) -> () -> Unit)` (both also accepted as optional constructor parameters).
- **RTL:** `import crow.runtime.LayoutDirection`; `headless(layoutDirection = LayoutDirection.Rtl) { }` mounts right-to-left; `app.setLayoutDirection(dir)` flips host and view together, live. `find()` bounds are layout bounds (no `graphicsLayer` translation): measure translated parts by pixels.
- **`TestProcessHost : ProcessHost, AutoCloseable` (`package crow.runtime`, in `:crow-runtime-test`):** `put(key, value)`, `setDebug(Boolean)`, `setMainProcess(Boolean)`, `setForeground(Boolean)`, `trimMemory(MemoryPressure)`, `close()`. Works standalone in plain-JVM `crow test` suites (e.g. `createGraph<AppGraph>(TestProcessHost())`, `crow-system` fakes) or passed to two sequential `headless(processHost = process)` sessions to verify warm Activity recreation preserves process-scoped state!
- **`TestNavRuntime` (`package crow.runtime`, in `:crow-runtime-test`):** Zero-UI pure-JVM navigation flow harness (runs directly under `crow test` without Robolectric). Drives `BackStack` (`mountNavHost`), `PanelState` (`mountPanelsHost`), `TabSet` (`mountTabSetHost`), `BackDispatcher` (`back()`, `scrubBack(...)`), `DisplayCorners`, and full `simulateProcessDeath { ... }` save/dispose/restore cycles via `TestNavRuntime().use { rt -> ... }`.

## Testing Process Death (`Bundle` Save & Restore)

```kotlin
val bundle = Bundle()
val host1 = CrowView(ApplicationProvider.getApplicationContext())
val owner1 = host1.setContent(savedInstanceState = null) { MyScreen() }
// ... mutate saved() state ...
crow.signals.flush()
host1.saveInstanceState(bundle)
owner1.dispose()

val host2 = CrowView(ApplicationProvider.getApplicationContext())
val owner2 = host2.setContent(savedInstanceState = bundle) { MyScreen() }
crow.signals.flush()
// Assert restored state matches!
owner2.dispose()
```
For full `@CrowApp` Activity tests, use `Robolectric.buildActivity(MainActivity::class.java)` with `@Config(application = CrowApplication::class)`.

## Injecting Fakes cleanly (`crow-inject`, `crow-query`, `crow-store`, `crow-guide`)

- **DI fakes:** `createGraph<AppGraph> { replace<Api>(FakeApi()) }` (overrides `App`-scoped singletons cleanly).
- **Store fakes:** `ReactiveStore(InMemoryStoreBackend())` (zero disk I/O, exposes `writeCount` and `snapshot()`).
- **Query fakes:** `QueryClient(clock = TestQueryClock())` (`crow.query.TestQueryClock`, with `advanceBy(Duration)`, `advanceTo(Long)`, and `pendingCount`) for deterministic `staleTime`/`gcTime`/retry tests.
- **Guide/Tour fakes:** `TipCenter(InMemoryTipStore(), quietWindowMs = 0L, maxTipsPerSession = 10)` and `TourController(..., dispatcher = Dispatchers.Unconfined)`.

## Software Canvas Limitations in Headless PNGs
`app.png(file)` renders via software `Canvas` (Skia/Minikin):
- Real text layout, shapes, gradients, custom `Canvas`/`drawBehind`, clips, and transforms render accurately.
- Hardware-only features do **not** match GPU output: `Modifier.glass` renders its `GlassStyle.fallback` + rim, `ShaderBrush` renders its `fallback` brush, and HWUI elevation shadows are omitted. Verify those on the emulator.
