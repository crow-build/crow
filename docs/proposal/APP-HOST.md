# Proposal: `CrowActivity`, `@CrowApp`, and the pure-JVM App Host

Status: **v1 draft, for review** (2026-11-24). Complements [ROUTING.md](ROUTING.md), [INJECT.md](INJECT.md), [SAVED-STATE.md](SAVED-STATE.md), and [OVERLAYS.md](OVERLAYS.md). Modules: `crow-runtime` (pure-JVM host contract), `crow-ui` (`CrowActivity` and Android window bridge), `crow-ui-test` (headless host controls), and `build-logic` (`crow.app` Gradle plugin for `@CrowApp`).

## 1. The problem, and the bar

Every Crow app on Android today hand-writes 70–130 lines of fragile boilerplate before its first `@Ui` function runs (see `showcase/src/main/kotlin/crow/showcase/MainActivity.kt` and `benchmarks/pokedex-crow/src/main/kotlin/crow/pokedex/MainActivity.kt`), plus a hand-maintained `<activity>` block in `AndroidManifest.xml`:

1. `AndroidScheduler.install()`
2. `enableEdgeToEdge()` and a manual `renderEffect` watching theme signals to flip status/navigation bar icon contrast
3. `CrowView(this)`, `setContentView(host)`, `host.setContent(savedInstanceState) { ... }`
4. `onSaveInstanceState` → `host.saveInstanceState(outState)` (and vault cleanup on finish)
5. `onBackPressed()` fallback for API 26–32 → `host.handleBack()`
6. `onConfigurationChanged` → dark mode, font scale, locale, density
7. `onStart` / `onStop` → foreground/background notifications for `QueryClient` and active media/clocks
8. `onTrimMemory` → cache trimming for `QueryClient`, `ImageLoader`, and dormant router screens
9. `onNewIntent` → warm deep links into `crow-router`
10. Manifest boilerplate: `android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|density|uiMode|keyboard|keyboardHidden|navigation"`, `android:windowSoftInputMode="adjustResize"`, `android:enableOnBackInvokedCallback="true"`

Forgetting any single line silently breaks one of Crow's core promises: omitting `configChanges` destroys the reactive graph on rotation; omitting `onSaveInstanceState` breaks process death; omitting `onBackPressed` breaks back on API 26–32; omitting `adjustResize` breaks IME insets under edge-to-edge.

| Platform / Framework | Best at | Where Crow can win |
|---|---|---|
| **Android `Activity` + `ComponentActivity` (Compose)** | Full access to Android hooks; `enableEdgeToEdge()`, `registerForActivityResult` | Pulls in AndroidX Activity/Lifecycle/SavedState; `Activity` recreation on config change is still the default; `registerForActivityResult` must be registered before `STARTED`; window flags (`FLAG_SECURE`, system bar icons, keep-screen-on) are imperative and leak-prone across overlays and screens |
| **Flutter (`runApp`)** | Single Dart function entry point across mobile and desktop | Still ships a hand-generated `MainActivity.kt` / `AppDelegate.swift` template you maintain in `android/` and `ios/`; platform plugins rely on method channels |
| **SwiftUI (`@main struct MyApp : App`)** | Declarative app + scenes; no `UIViewController` boilerplate | Apple-only |
| **Compose Multiplatform (`application { }`)** | Clean function entry point on Desktop | Android still requires writing a separate `MainActivity : ComponentActivity()` and manifest by hand |

**Crow's bar:**
1. **Zero-Activity by default:** a Crow app is a single `@CrowApp @Ui fun App()` — no `MainActivity.kt`, no `<activity>` XML boilerplate.
2. **Zero external dependencies:** `CrowActivity` extends platform `android.app.Activity` directly — never `androidx.activity` or `AppCompatActivity` — preserving Crow's zero-AndroidX core and 0.79×–0.85× cold start.
3. **Zero reflection, zero cold-start penalty:** `@CrowApp` generates a tiny direct-call `CrowActivity` subclass and a merged manifest overlay at build time.
4. **Declarative, owner-scoped platform state:** system bars, `FLAG_SECURE`, keep-screen-on, orientation, lifecycle, memory pressure, deep links, and permissions/results are reactive and owner-scoped inside `@Ui` — so screens and overlays compose cleanly without leaking window flags.
5. **100% headless-testable:** the pure-JVM host contract lets `crow-ui-test` drive lifecycle, memory pressure, deep links, system config, and permissions deterministically on the JVM.

---

## 2. Three progressive tiers

Every tier builds directly on the one below it. Nothing locks an app into magic.

### Tier 1 — `@CrowApp`: just a function (90% of apps)

```kotlin
// src/main/kotlin/com/example/App.kt
@CrowApp(
    label = "Marquee",
    edgeToEdge = true,
)
@Ui
fun App() {
    MaterialTheme {
        RouterHost(rememberRouter(Routes))
    }
}
```

With the `crow.app` Gradle plugin applied, that single function is the entire Android entry point. At build time:
- Gradle generates a concrete `CrowMainActivity : CrowActivity()` in the app's namespace that directly calls `App()`.
- Gradle merges an `<activity>` manifest fragment pre-configured with the exact `configChanges`, `windowSoftInputMode="adjustResize"`, `enableOnBackInvokedCallback="true"`, and `MAIN`/`LAUNCHER` intent filter (plus any deep-link filters from `crow.routes`).
- Headless tooling (`crow render`, `crow preview`) discovers the entry point statically with no extra configuration.

### Tier 2 — `CrowActivity`: subclass when you need Android hooks (9% of apps)

For apps that need custom `Activity` overrides (Picture-in-Picture `onUserLeaveHint`, NFC foreground dispatch, custom `attachBaseContext`, multiple launcher or share-target Activities, or explicit control over the `Activity` class):

```kotlin
public class MainActivity : CrowActivity() {
    @Ui
    override fun Content() {
        MarqueeApp()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // e.g., enter Picture-in-Picture when media is playing
    }
}
```

`CrowActivity` inherits directly from `android.app.Activity` (API 26+) and handles every host responsibility out of the box.

### Tier 3 — `CrowView` / `CrowContent`: embed anywhere (1% / migration)

Embedding Crow inside an existing `Activity` or `Fragment` via `CrowView.setContent(...)` stays clean and supported. When mounted inside a non-`CrowActivity`, `CrowView` installs a lightweight fallback `AppHost` so all declarative APIs degrade gracefully.

---

## 3. Pure-JVM host contract (`crow-runtime`)

Android-free, checked by `checkCorePurity`. Lives in `crow-runtime` (`crow.runtime`), alongside `LocalBack` and `LocalSavedState`, so `crow-query`, `crow-image`, `crow-router`, `crow-motion`, and user code never depend on `android.*`.

```kotlin
public enum class HostLifecycle {
    /** Window is visible and interactive (Android: resumed). */
    Active,
    /** Window is visible but not focused (multi-window, system dialog, PiP). */
    Inactive,
    /** Window is not visible (Android: stopped). */
    Background,
}

public enum class MemoryPressure {
    /** Backgrounded or moderate pressure: drop optional off-screen caches. */
    Moderate,
    /** Running low on memory: drop all non-essential caches and dormant UI. */
    Critical,
}

public interface SystemConfig {
    public val isDarkTheme: Read<Boolean>
    public val fontScale: Read<Float>
    public val density: Read<Float>
    public val layoutDirection: Read<LayoutDirection>
    public val reducedMotion: Read<Boolean>
    public val localeTag: Read<String>
}

public interface AppHost {
    /** Current window lifecycle state as a signal. */
    public val lifecycle: Read<HostLifecycle>

    /** Reactive system configuration (dark mode, font scale, density, locale, reduced motion). */
    public val config: SystemConfig

    /**
     * Incoming external URIs (cold launch URI if any, followed by warm `onNewIntent` / OS open-URL
     * events). `RouterHost` subscribes automatically when `handleDeepLinks = true`.
     */
    public fun onDeepLink(handler: (uri: String) -> Unit): () -> Unit

    /**
     * Registers a memory-pressure listener scoped to the caller's [Owner] (or returns a manual
     * unsubscribe handle when called outside an owner).
     */
    public fun onMemoryPressure(handler: (MemoryPressure) -> Unit): () -> Unit

    /** Window-level declarative state controller (system bars, keep-screen-on, secure, orientation). */
    public val window: WindowController
}

public val LocalAppHost: Context<AppHost?> = contextOf(null)
```

### Automatic subsystem wiring (zero boilerplate)

Because `LocalAppHost` is pure-JVM and standard:
- **`crow-query`:** `QueryClientProvider(client)` (or `LocalQueryClient`) subscribes to `LocalAppHost.current` automatically — revalidating stale queries when `lifecycle` transitions `Background -> Active` and calling `client.trim()` on `MemoryPressure`. Apps no longer wire `onStart()` or `onTrimMemory()` by hand.
- **`crow-image`:** `ImageEngine` subscribes to `onMemoryPressure` automatically (`Moderate` trims to 50%; `Critical` clears unused memory entries).
- **`crow-router`:** `RouterHost(router)` subscribes to `onDeepLink` automatically for warm links and consumes the cold launch URI once on initial mount (also pruning dormant back-stack entries on `MemoryPressure.Critical`).
- **`crow-motion`:** Motion clocks read `config.reducedMotion` and pause automatically when `lifecycle == Background`.

---

## 4. Declarative, owner-scoped window APIs (`crow-ui` / `crow.ui`)

Every window capability is exposed as an owner-scoped `@Ui` call backed by `WindowController`. When the declaring owner disposes (or becomes dormant on a covered screen), its contribution is automatically removed — zero leaked flags.

### 4.1 `SystemBars` (stack-aware, overlay-priority)

```kotlin
public data class SystemBarStyle(
    val darkIcons: Boolean? = null,   // null = inherit from lower layer / theme
    val visible: Boolean = true,
)

@Ui
public fun SystemBars(
    statusBar: SystemBarStyle = SystemBarStyle(),
    navigationBar: SystemBarStyle = SystemBarStyle(),
)

@Ui
public fun SystemBars(
    darkIcons: Boolean,
    visible: Boolean = true,
)
```

**Resolution semantics:**
- Active (non-dormant) registrations are ordered by `(overlayLayer, mountOrder)`. The highest active registration that specifies a non-null `darkIcons` or `visible = false` wins.
- This directly solves the open gap in [OVERLAYS.md](OVERLAYS.md) and overlays-gemini.md: a dark scrim or full-screen modal sheet declares `SystemBars(darkIcons = false)` at its overlay layer, automatically switching bar icons to light while open and restoring the underlying screen's bar contrast the instant it closes.
- `MaterialTheme` and `LensTheme` can optionally register a default `SystemBars(darkIcons = !isDark)` at the base layer so status/nav bar icons follow live light/dark switches with zero code in the app.
- On Android, `WindowController` diffs the resolved state and calls `Window.setSystemBarIcons(...)` / `WindowInsetsController.hide/show` only when values actually change.

### 4.2 `KeepScreenOn` and `SecureWindow` (reference-counted)

```kotlin
@Ui
public fun KeepScreenOn(enabled: () -> Boolean = { true })

@Ui
public fun SecureWindow(enabled: () -> Boolean = { true })
```

- **Reference-counted across active owners:** if two active nodes (e.g., a screen and a dialog) both request `SecureWindow()`, `WindowManager.LayoutParams.FLAG_SECURE` stays set until *both* become inactive or dispose.
- `enabled` is a tracked read: `KeepScreenOn { player.isPlaying }` turns the flag on while playing and releases it the moment playback pauses, without remounting the player.
- Dormant screens on a back stack automatically suspend their count until they return to the top.
- `SecureWindow()` directly satisfies overlays-gemini.md decision #7 for PIN/OTP/payment dialogs.

### 4.3 `ScreenOrientation` (stack-aware)

```kotlin
public enum class OrientationLock { Unspecified, Portrait, Landscape, Sensor }

@Ui
public fun ScreenOrientation(lock: () -> OrientationLock)
```

- Topmost active registration wins; defaults to `OrientationLock.Unspecified` when none is active.
- Enables a fullscreen video screen to declare `ScreenOrientation { if (isFullscreen) Landscape else Unspecified }` and automatically unlock on back/pop.

### 4.4 Permissions and Activity results (process-death-safe)

On Android, `Activity` results and permission dialogs can outlive the process (for example, launching the system camera on a low-RAM phone kills the app process in the background before returning the photo). Because of that, a raw `suspend fun` return value would be lost across process death — the same lesson as [ROUTING.md](ROUTING.md) decision #4.

Therefore Crow provides a **two-part API**:

1. **Reactive permission state (always safe):**
   ```kotlin
   public enum class PermissionStatus { Granted, Denied, PermanentlyDenied }

   @Ui
   public fun permissionState(permission: String): PermissionHandle

   public interface PermissionHandle {
       public val status: Read<PermissionStatus>
       public fun request()
   }
   ```
   `permissionState` re-checks automatically when `lifecycle` returns to `Active` (e.g., after the user toggles permission in Android Settings).

2. **Process-death-safe result launcher (keyed via `SavedStateRegistry`):**
   ```kotlin
   @Ui
   public fun <I, O> activityResult(
       key: String, // compiler-assigned structural key in v2, matching savedState
       contract: ActivityContract<I, O>,
       onResult: (O) -> Unit,
   ): (I) -> Unit
   ```
   `CrowActivity` persists pending `(requestCode -> structuralKey)` mappings in `savedInstanceState`. If the process dies while the external Activity (camera, file picker, OAuth browser) is open, `CrowActivity` re-delivers the pending result as soon as the screen re-registers `key` during rehydration.
   - Built-in contracts (`PickFile`, `CreateDocument`, `TakePicture`, `RequestPermissions`, `StartIntent`) live in `crow-ui` with zero `androidx.activity` dependency.
   - For simple in-process flows (like requesting a permission where the app stays alive), a convenience `suspend fun requestPermission(permission: String): Boolean` can still sit on top for ergonomics, documented as cancelling cleanly if the host is destroyed.

---

## 5. `CrowActivity` implementation details (`crow-ui`)

`open class CrowActivity : android.app.Activity()` stays small (~200 lines) and pure platform Android:

- **Constructor / `onCreate(savedInstanceState)`:**
  1. Calls `AndroidScheduler.install()`.
  2. Declarative splash hold via `SplashHold(until = { ... }, timeout = 3.seconds)` (supersedes the earlier `keepSplashWhile()` hook, which was removed in [SPLASH.md](SPLASH.md) P2): backed by `WindowController.registerSplashHold`, holding the first frame with a pre-draw listener checking one cached boolean while `until` stays signal-tracked, and calling `reportFullyDrawn()` once post-draw only when a hold was registered.
  3. Calls `enableEdgeToEdge()` when `edgeToEdge` is true (default `true`).
  4. Creates `CrowView(this)`, installs `AndroidAppHost` (bridging `lifecycle`, `config`, `deepLinks`, `memoryPressure`, `window`, `permissions`, and `results`), and calls `setContentView(host)`.
  5. Consumes the initial launch `intent?.dataString` as the first deep link (only when `savedInstanceState == null`, so process-death restore does not re-trigger the original launch deep link!).
  6. Mounts `LocalAppHost(appHost) { LocalAppGraph(appGraph) { Content() } }` via `host.setContent(savedInstanceState)`.
- **`onNewIntent(intent)`:** forwards `intent.dataString` to `appHost.dispatchDeepLink(...)`.
- **`onStart` / `onResume` / `onPause` / `onStop`:** updates `appHost.lifecycle` signal (`Active` / `Inactive` / `Background`).
- **`onConfigurationChanged(newConfig)`:** updates `appHost.config` signals (`isDarkTheme`, `fontScale`, `density`, `layoutDirection`, `localeTag`) in a single `batch { ... }` so dependent bindings flush once.
- **`onTrimMemory(level)`:** maps Android trim levels to `MemoryPressure.Moderate` (`TRIM_MEMORY_UI_HIDDEN` / `TRIM_MEMORY_RUNNING_MODERATE`) or `MemoryPressure.Critical` (`TRIM_MEMORY_RUNNING_LOW` / `TRIM_MEMORY_RUNNING_CRITICAL` / `TRIM_MEMORY_COMPLETE`).
- **`onSaveInstanceState(outState)`:** calls `host.saveInstanceState(outState)` and saves pending activity-result request-code mappings.
- **`onBackPressed()`:** forwards to `host.handleBack()` on API < 33 (API 33+ uses `CrowView`'s existing `OnBackAnimationCallback`).
- **`onDestroy()`:** disposes the root `Owner`; if `isFinishing`, deletes the host's encrypted saved-state vault immediately.
- **`onRequestPermissionsResult` / `onActivityResult`:** dispatches to `AndroidAppHost`'s request registry.

### Guarding against misconfigured manifests

If someone subclasses `CrowActivity` directly without `@CrowApp` and forgets `android:configChanges` in their manifest, `CrowActivity` can inspect its own `ActivityInfo.configChanges` in debug builds and log a single clear warning naming the missing flags (never crashing, zero cost in release builds).

---

## 6. How `@CrowApp` works under the hood

### 6.1 Annotation API

```kotlin
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
public annotation class CrowApp(
    /** Display label for the generated launcher activity (optional; defaults to <application> label). */
    val label: String = "",
    /** Enables transparent edge-to-edge system bars by default. */
    val edgeToEdge: Boolean = true,
    /**
     * Simple class name of the generated Android Activity inside the module's namespace.
     * Keep this stable across releases so users' home-screen shortcuts never break.
     */
    val activityName: String = "CrowMainActivity",
    /** Optional @AppGraph type (docs/proposal/INJECT.md) created once at Application scope. */
    val graph: KClass<*> = Unit::class,
)
```

### 6.2 Why `@CrowApp @Ui fun App()` instead of `fun main()`

| Concern | `@CrowApp @Ui fun App()` | `fun main() = crowApp { ... }` |
|---|---|---|
| **Android OS entry model** | OS instantiates generated `CrowMainActivity`, which calls `App()` directly — matches Android's real Activity lifecycle | `main()` is never invoked by ART; a generated shim would have to re-run `main()` on every Activity recreation in a warm process, risking duplicate process-level initialization |
| **Multi-window** | Each `CrowMainActivity` instance cleanly mounts `App()` with its own `Host` scope | Unclear whether top-level code in `main()` is process-scoped or window-scoped |
| **DI integration** | `@CrowApp(graph = AppGraph::class) @Ui fun App(router: Router)` is statically checkable in FIR | Cannot inject parameters into `main()` |
| **Manifest & deep links** | Gradle plugin sees the annotation and generates `<activity>` + `<intent-filter>` at build time with zero reflection | Requires separate manifest/Gradle configuration |

### 6.3 Build-time codegen (`crow.app` Gradle plugin in `build-logic`)

Following [ROUTING.md](ROUTING.md) decision #1 (Gradle codegen into ordinary generated sources so the IDE indexes everything, zero compiler-parser bloat, zero runtime reflection):

1. Scans the Android app module's Kotlin sources for `@CrowApp` (same lightweight tokenizer pattern as `crow.routes`).
   - More than one `@CrowApp` in an app module is a build error naming both locations.
2. Generates `<namespace>.<activityName>` (default `CrowMainActivity`) extending `crow.ui.node.CrowActivity`:
   ```kotlin
   // build/generated/crowApp/kotlin/.../CrowMainActivity.kt
   package crow.showcase

   public class CrowMainActivity : crow.ui.node.CrowActivity() {
       override val edgeToEdge: Boolean = true

       @crow.runtime.Ui
       override fun Content() {
           App()
       }
   }
   ```
3. Generates a merged Android manifest overlay wired via AGP's `variant.sources.manifests.addGeneratedManifestFile(...)`:
   ```xml
   <manifest xmlns:android="http://schemas.android.com/apk/res/android">
       <application android:enableOnBackInvokedCallback="true">
           <activity
               android:name="crow.showcase.CrowMainActivity"
               android:exported="true"
               android:windowSoftInputMode="adjustResize"
               android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|density|uiMode|keyboard|keyboardHidden|navigation|fontScale|layoutDirection|locale">
               <intent-filter>
                   <action android:name="android.intent.action.MAIN" />
                   <category android:name="android.intent.category.LAUNCHER" />
               </intent-filter>
           </activity>
       </application>
   </manifest>
   ```
4. **Update safety for existing apps:** apps migrating from a hand-written `.MainActivity` simply pass `@CrowApp(activityName = "MainActivity")` so existing launcher shortcuts keep working unchanged.
5. **Coordination with `crow.routes`:** when both `crow.app` and `crow.routes` are applied, `crow.routes` automatically attaches its generated deep-link `<intent-filter>`s to `@CrowApp`'s `activityName` without the developer repeating `activity = "..."` in `build.gradle.kts`.

### 6.4 Process scope (`Application`) vs. Window scope (`Activity`)

Android processes outlive Activities: `WorkManager`, `Service`s, `BroadcastReceiver`s, notifications, and App Widgets run with no Activity present. [INJECT.md](INJECT.md) places `@AppGraph` at the `Application` level for this reason.

- If `@CrowApp(graph = MyAppGraph::class)` is set and the app does not declare its own `android:name` on `<application>`, `crow.app` also generates `CrowApplication : android.app.Application()` holding the singleton `Graph`, registers it in the manifest overlay, and `CrowMainActivity` pulls the graph from `application` — so workers, services, and UI all share one process-scoped graph.
- If the app provides its own `Application` subclass, it implements `CrowGraphOwner` (one property: `val appGraph: Graph`), and `CrowActivity` picks it up automatically.

---

## 7. Headless testing (`crow-ui-test`)

`headless { ... }` installs a `TestAppHost` implementing `AppHost` so tests can exercise every host interaction deterministically on the JVM with no device:

```kotlin
headless {
    MarqueeApp()
}.apply {
    // Lifecycle & memory pressure
    setLifecycle(HostLifecycle.Background)
    setLifecycle(HostLifecycle.Active) // triggers QueryClient.onForeground()
    trimMemory(MemoryPressure.Critical)

    // System configuration signals
    setDarkTheme(true)
    setFontScale(1.3f)
    setReducedMotion(true)

    // Deep links
    openDeepLink("https://marquee.app/show/42")

    // Permissions & results
    setPermission(Manifest.permission.CAMERA, PermissionStatus.Granted)

    // Inspect declarative window state
    assertEquals(false, windowState.statusBar.darkIcons)
    assertTrue(windowState.keepScreenOn)
    assertTrue(windowState.secure)
}
```

---

## 8. Impact on existing Crow apps (before / after)

| App | Today | With `CrowActivity` / `@CrowApp` |
|---|---|---|
| `:showcase` (`Marquee`) | MainActivity.kt (131 lines) + 12-line `<activity>` manifest block | `@CrowApp(label = "Marquee") @Ui fun MarqueeRoot()` (~10 lines); `MainActivity.kt` deleted; manifest drops `<activity>` block |
| `:benchmarks:pokedex-crow` | [MainActivity.kt](../../benchmarks/pokedex-crow/src/main/kotlin/crow/pokedex/MainActivity.kt) (71 lines) + manifest block | `@CrowApp(label = "Pokédex") @Ui fun PokedexRoot()` (~8 lines); cold start stays measured against Compose on Snapdragon 695 |
| `:benchmarks:e1` | Custom multi-screen launcher Activity (keeps Compose benchmark screens alongside Crow) | Stays Tier 3 (`CrowView`) or Tier 2 (`CrowActivity`), proving interop isn't compromised |

---

## 9. Phased implementation plan

1. **Step 1 — Pure-JVM host contract (`crow-runtime`):** `AppHost`, `HostLifecycle`, `MemoryPressure`, `SystemConfig`, `WindowController`, `LocalAppHost`, plus owner-scoped stack/refcount state managers (`WindowStateModel`) with pure JVM unit and property tests (dormant screens drop flags; overlapping `KeepScreenOn`/`SecureWindow` refcount accurately; overlay `SystemBars` beats screen `SystemBars`).
2. **Step 2 — `CrowActivity` and declarative window APIs (`crow-ui` + `crow-ui-test`):** `CrowActivity : android.app.Activity()`, `SystemBars`, `KeepScreenOn`, `SecureWindow`, `ScreenOrientation`, `permissionState`, `activityResult`, `TestAppHost` extensions in `crow-ui-test`, and full Robolectric tests (config change live signals, process-death save/restore without re-firing cold deep link, API < 33 back, refcounted `FLAG_SECURE` under overlays).
3. **Step 3 — Subsystem auto-wiring:** wire `crow-query`, `crow-image`, and `crow-router` to observe `LocalAppHost.current` automatically when present (keeping manual `onForeground()`/`trim()`/`open()` working when used headless without a host).
4. **Step 4 — `@CrowApp` Gradle plugin (`build-logic`):** `crow.app` plugin generating `CrowMainActivity` + manifest overlay + `crow.routes` deep-link coordination, plus plugin unit tests in `build-logic`.
5. **Step 5 — Migrate `:showcase` and `:benchmarks:pokedex-crow`:** verify zero cold-start regression on the phone (Snapdragon 695) and zero APK size increase.

---

## 10. Open questions for review

1. **Single plugin vs. unified `crow` Gradle plugin:** Should `@CrowApp` live as a separate `id("crow.app")` plugin in `build-logic` (like `crow.routes`), or should we unify app setup into one `id("crow")` Gradle plugin that attaches `crow-compiler`, `crow.routes` (when `src/main/routes` exists), `crow.app` (when `@CrowApp` exists), and symbol-font subsetting?
2. **`@CrowApp` parameters vs. `crowApp { }` Gradle DSL:** Should manifest metadata like `label`, `activityName`, and `orientation` live on the `@CrowApp(...)` annotation in Kotlin (co-located with code), or in `build.gradle.kts` (where Gradle build flavors / `applicationId` already live)? Proposal: keep core app properties (`edgeToEdge`, `graph`) on `@CrowApp` and allow Android-specific overrides (`activityName`, `launchMode`) in either the annotation or a `crowApp { }` DSL block.
3. **Theme → `SystemBars` automatic default:** Should `MaterialTheme` / `LensTheme` automatically call `SystemBars(darkIcons = !isDark)` at the base layer (opt-out via parameter `manageSystemBars: Boolean = true`), or require apps to call `SystemBars` explicitly? Proposal: opt-out default (`manageSystemBars = true`) so a dark theme switch never leaves unreadable black status bar icons on a dark background.
4. **Cold deep-link replay on process death:** Proposal in §5 is to deliver `intent.dataString` *only* when `savedInstanceState == null` (because on process-death restore, the restored back stack already holds the screen the user navigated to). Confirm this matches `crow-router`'s expectations when an app is relaunched from Recents after `am kill`.
5. **Splash screen API:** Should `CrowActivity` expose a declarative `SplashHold(until = { ... })` or a synchronous predicate `open fun keepSplashWhile(): Boolean` (since `SplashScreen.setKeepOnScreenCondition` runs before the first frame draws)? Proposal: a lightweight `splashUntil: () -> Boolean` hook on `CrowActivity` / `@CrowApp` backed by a signal read, automatically releasing once true.
6. **`LocalAppHost` placement:** Should `AppHost` live in `crow-runtime` (accessible to `crow-router`, `crow-ui`, `crow-inject`) or in `crow-signals` so `crow-query` and `crow-image` (which currently depend only on `crow-signals`, not `crow-runtime`) can read it directly without adding a `crow-runtime` dependency? (Important dependency-graph question: keeping `crow-query` and `crow-image` free of `crow-runtime` may favor a tiny `HostEvents` interface in `crow-signals` or wiring them via thin adapters in `crow-ui` / `crow-runtime`.)

---

## 11. Decisions (binding, 2026-11-24)

1. **Separate composable `id("crow.app")` plugin in `build-logic`** alongside `id("crow.routes")`; a unified umbrella `id("crow")` can layer over both later without breaking existing modules.
2. **Pure-JVM `@CrowApp(label, edgeToEdge, activityName)` in `crow.runtime`**, with optional Gradle overrides in `crowApp { }` when flavors need per-variant configuration.
3. **`SystemBars` opt-in at screens/overlays in v1**, with `CrowActivity` setting initial contrast from system night mode and `SystemBars(...)` taking stack-aware overlay priority whenever mounted.
4. **Cold deep links delivered only when `savedInstanceState == null`** so process-death restoration preserves the saved back stack instead of replaying the original launch URI.
5. **Synchronous `open fun keepSplashWhile(): Boolean = false`** on `CrowActivity` driving Android 12+ `SplashScreen.setKeepOnScreenCondition` with zero AndroidX splash dependency *(superseded and removed in [SPLASH.md](SPLASH.md) P2 in favor of declarative `@Ui fun SplashHold(until, timeout)`)*.
6. **`AppHost`, `WindowController`, `WindowStateModel`, and `LocalAppHost` live in `crow-runtime`** (pure JVM, checked by `checkCorePurity`), keeping `crow-signals`, `crow-query`, and `crow-image` free of `crow-runtime`; `crow-router` and `crow-ui` wire `LocalAppHost` directly, and `crow-ui` bridges `ImageLoader` memory pressure automatically.
