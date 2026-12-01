# Proposal: `CrowApplication`, `@CrowApplication`, and the extensible Process Host

Status: **v1 accepted** (2026-11-24; see binding decisions in [§11](#11-decisions-binding-2026-11-24)). Companion to [APP-HOST.md](APP-HOST.md) (window/Activity hosting via `CrowActivity` and `@CrowApp`), [INJECT.md](INJECT.md) (`App`-scoped graphs), [ROUTING.md](ROUTING.md), and [SAVED-STATE.md](SAVED-STATE.md). Modules: `crow-runtime` (pure-JVM process contract & capability host), `crow-ui` (`CrowApplication` and Android process bridge), `crow-ui-test` (`TestProcessHost`), and `build-logic` (`crow.app` modular entry-point & manifest generator).

## 1. The problem, and the bar

[APP-HOST.md](APP-HOST.md) eliminated `MainActivity.kt` and `<activity>` XML boilerplate via `@CrowApp` and `CrowActivity`. Every real Android app immediately runs into the second half of Android's platform model — **process lifetime (`android.app.Application`)** — and over time grows to include **every Android platform capability**: notifications & channels, background work (`WorkManager`/`JobScheduler`), foreground services (media, location, timers), home-screen widgets, broadcast receivers, share targets, shortcuts, biometrics, and app-wide foreground/background tracking (`ProcessLifecycleOwner`).

Without a clean, extensible process host designed up front:
1. **Window-scoped state breaks:** putting `val store = FolioStore()` or `val queries = QueryClient()` inside `@CrowApp @Ui fun App()` recreates stores and caches on Activity finish/relaunch, breaks multi-window sharing, and leaves background entry points (`Worker`, `Service`, `BroadcastReceiver`, `AppWidgetProvider`) with nothing to access when no Activity exists.
2. **Manual `Application` setup & `ContentProvider` startup cost:** every new Android feature tends to demand its own manual `Application` override, manifest XML block, or an AndroidX Startup `InitializationProvider` `ContentProvider` (which executes before `Application.onCreate()` and adds cold-start work).
3. **Annotation sprawl:** stuffing every future Android feature onto `@CrowApp` turns it into an unreadable 15-parameter mega-annotation, while hardcoding subsystems into `crow-runtime` or `crow-ui` breaks modularity and `checkCorePurity`.

| Platform / Framework | Best at | Crow's approach |
|---|---|---|
| **Plain Android `Application`** | Direct `onCreate()` / `onTrimMemory()` hooks; zero magic | Manual XML `android:name`; untyped `(application as MyApp)` casts everywhere; multi-process pitfalls; no built-in app-wide foreground signal or capability registry; awkward JVM testing |
| **AndroidX App Startup + `ProcessLifecycleOwner`** | Library auto-init; app-wide foreground/background tracking | Pulls in AndroidX Lifecycle + Startup; registers a `ContentProvider` at startup; no typed process state handoff into Crow UI or Workers |
| **Hilt (`@HiltAndroidApp`)** | Generates `Application` base class and `SingletonComponent` | Requires kapt/KSP + bytecode transform + AndroidX + manual `Application` class + XML `android:name` |
| **Koin (`startKoin`)** | Concise Kotlin DSL | Global mutable singleton (`GlobalContext`), runtime-only resolution errors, manual `Application` class and XML |
| **SwiftUI (`@main struct MyApp : App`)** | Process-lifetime state declared alongside `WindowGroup` | Apple-only; drops to `@UIApplicationDelegateAdaptor` for OS callbacks |

**Crow's bar:**
1. **Zero-`Application` by default:** attach a process class directly via `@CrowApp(process = FolioStore::class)` — or declare a standalone `@CrowApplication` function — with no `Application` subclass, no `android:name` XML, and zero casts.
2. **Platform APIs only, no startup `ContentProvider`:** `CrowApplication` extends platform `android.app.Application` directly — without AndroidX or `InitializationProvider` — preserving Crow's measured `0.79×–0.85×` cold start.
3. **Zero reflection, compile-time typed handoff:** the process container (a store, repository bundle, or `crow-inject` `Graph`) is passed directly into `@CrowApp @Ui fun App(state: T)` and exposed via a typed `Context` extension (`applicationContext.crowApp`, customizable via `accessor`) for Services, Workers, Receivers, and Widgets.
4. **Built to host *everything* Android without bloating core:** `ProcessHost` includes a type-safe, owner-disposed **capability attachment registry** (`ProcessKey<T>` / `getOrPut`) and a built-in zero-AndroidX **app-wide `isForeground: Read<Boolean>`** signal, while `crow.app` builds on a **modular manifest model** ready for future `@CrowService`, `@CrowWorker`, `@CrowWidget`, `@CrowReceiver`, and `@CrowShareTarget` modules.
5. **100% opt-in, multi-process aware & conflict-checked:** zero-IPC `isMainProcess`/`processName`, opt-out when unused, and build-time Gradle failure if `src/main/AndroidManifest.xml` also sets `android:name`.
6. **100% headless-testable:** `TestProcessHost` drives process init, app-wide foreground/background transitions, memory pressure, capability attachments, and warm Activity-recreation survival deterministically on the JVM.

---

## 2. Four progressive tiers

Mirrors [APP-HOST.md §2](APP-HOST.md#2-three-progressive-tiers): start with zero `Application`, opt into codegen inline on `@CrowApp` or via `@CrowApplication`, or drop down to a manual subclass at any time.

### Tier 1 — `@CrowApp` only (no `Application` needed)

```kotlin
@CrowApp(label = "Pokedex")
@Ui
fun PokedexApp() { ... }
```

Generates `CrowMainActivity` and `<activity>` only; leaves `<application>`'s `android:name` untouched. Zero overhead.

### Tier 2A — Inline `@CrowApp(process = ...::class)` (90% of apps with process state)

Attach any Kotlin class with a `()` or `(ProcessHost)` primary constructor directly on `@CrowApp` (Kotlin annotations accept `KClass<*>` constants, giving IDE jump-to-definition, rename safety, and an exact static type with zero reflection):

```kotlin
// Minimal: existing store class with () constructor — zero wrapper function needed!
@CrowApp(label = "Folio", process = FolioStore::class)
@Ui
fun FolioApp(store: FolioStore) {
    FolioRoot(store = store)
}
```

Or with a process container that receives `ProcessHost`:

```kotlin
class FolioProcess(process: ProcessHost) {
    val store = FolioStore()
    init {
        if (process.isMainProcess) {
            process.onMemoryPressure { if (it == MemoryPressure.Critical) store.trimCaches() }
        }
    }
}

@CrowApp(label = "Folio", process = FolioProcess::class)
@Ui
fun FolioApp(app: FolioProcess) {
    FolioRoot(store = app.store)
}
```

From any Android `Worker`, `Service`, `BroadcastReceiver`, or `AppWidgetProvider` — even when no Activity exists:

```kotlin
class BrewReminderWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val store = applicationContext.crowApp.store // strongly typed, zero casts
        ...
    }
}
```

*(The accessor name defaults to `crowApp` and can be customized via `crowApp { accessor.set("folio") }` or `@CrowApplication(accessor = "folio")`.)*

### Tier 2B — Standalone `@CrowApplication` top-level function

For side-effect-only startup (`Unit` return), external-module factories, custom accessor/class names in Kotlin, or multi-Activity / service-only modules that do not use `@CrowApp`:

```kotlin
// Side-effect-only startup:
@CrowApplication
fun initTelemetry(process: ProcessHost) {
    if (process.isDebug) enableStrictLogging()
    if (process.isMainProcess) createNotificationChannels(process.androidContext)
}

// Or typed factory (explicit return type required):
@CrowApplication(accessor = "folio")
fun createFolioProcess(process: ProcessHost): FolioStore = FolioStore()
```

Supported `@CrowApplication` signatures: `()` or `(ProcessHost)`, returning `Unit` or an explicit type `T`.
Supported `@CrowApp` signatures: `()` (always valid) or `(T)` (valid when Tier 2A or a non-`Unit` Tier 2B provides `T`).

### Tier 3 — Subclass `CrowApplication` directly (Android overrides escape hatch)

For apps that must implement Android `Application` interfaces (`WorkManager`'s `Configuration.Provider`, `attachBaseContext`, `registerActivityLifecycleCallbacks`, or third-party base classes):

```kotlin
public class FolioApplication : CrowApplication(), Configuration.Provider {
    public lateinit var store: FolioStore
        private set

    override fun onCreate() {
        super.onCreate() // installs AndroidScheduler, wires processHost, foreground tracking & onTrimMemory
        store = FolioStore()
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()
}
```

Register `android:name=".FolioApplication"` in `src/main/AndroidManifest.xml` (without `@CrowApplication` or `@CrowApp(process = ...)`). `CrowActivity` detects `application is CrowApplication` automatically and provides `LocalProcessHost`.

### Tier 4 — Plain `android.app.Application` (full opt-out / Hilt / legacy interop)

Keep any existing `android:name=".LegacyApp"` (e.g., `@HiltAndroidApp`). `crow.app` generates only `CrowMainActivity` and never touches `android:name`. Inside `CrowActivity`, `LocalProcessHost.current` is `null`.

---

## 3. Pure-JVM process contract & capability host (`crow-runtime`)

Android-free, checked by `checkCorePurity`. Lives in `crow-runtime` (`crow.runtime`) alongside `AppHost`, `LocalAppHost`, and `@CrowApp`.

```kotlin
package crow.runtime

import kotlin.reflect.KClass

/**
 * Marks a top-level `@Ui` function as the entry point of a Crow application (APP-HOST.md §2 & §6,
 * APP-PROCESS.md §2). Kept intentionally lean as platform features grow; rare Android manifest
 * overrides live in the `crowApp { }` Gradle DSL or dedicated entry-point annotations.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
public annotation class CrowApp(
    val label: String = "",
    val edgeToEdge: Boolean = true,
    val activityName: String = "CrowMainActivity",
    val process: KClass<*> = Unit::class,
)

/**
 * Marks a top-level non-`@Ui` function as the process-scoped entry point of a Crow application
 * (APP-PROCESS.md §2 & §6). Mutually exclusive with `@CrowApp(process = ...)`.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
public annotation class CrowApplication(
    val className: String = "CrowApplication",
    val accessor: String = "crowApp",
)

/**
 * Typed key for process-scoped capabilities attached to a [ProcessHost] (APP-PROCESS.md §3.1).
 *
 * Allows optional Android feature modules (`crow-notifications`, `crow-work`,
 * `crow-media`, `crow-widgets`, `crow-shortcuts`, `crow-biometrics`) to attach lazily initialized,
 * process-lifetime services to [ProcessHost] without bloating `crow-runtime` or `crow-ui`.
 */
public class ProcessKey<T : Any>(public val name: String) {
    override fun toString(): String = "ProcessKey($name)"
}

/**
 * Platform-free contract for the running application process (APP-PROCESS.md §3).
 *
 * Outlives individual [AppHost] windows: created once when the OS boots the process (even for
 * background workers, services, or receivers with no UI attached) and shared by every window in
 * multi-window or warm-relaunch sessions.
 */
public interface ProcessHost {
    /** `true` in debuggable builds (Android: `ApplicationInfo.FLAG_DEBUGGABLE`). */
    public val isDebug: Boolean

    /** `true` in the primary application process (`false` in secondary `android:process=":..."` processes). */
    public val isMainProcess: Boolean

    /** OS process identifier string (Android: `Application.getProcessName()`, or synthetic in headless tests). */
    public val processName: String

    /**
     * Reactive app-wide foreground state: `true` while at least one window/Activity of this process
     * is started/visible, `false` when the whole app is backgrounded (Crow's zero-AndroidX
     * equivalent of `ProcessLifecycleOwner`).
     */
    public val isForeground: Read<Boolean>

    /**
     * Process-lifetime reactive [Owner] for long-lived `Async<T>` resources, `QueryClient`,
     * `effect { }` listeners watching [isForeground], and capability attachments. Explicitly
     * disposed in `TestProcessHost.close()` during JVM tests.
     */
    public val owner: Owner

    /**
     * Registers a process-wide memory-pressure listener (runs even when no Activity is alive).
     * Scoped to the caller's current [Owner] when called inside one, or returns a manual unsubscribe
     * lambda when called at process startup.
     */
    public fun onMemoryPressure(handler: (MemoryPressure) -> Unit): () -> Unit

    /**
     * Returns the process-scoped capability registered under [key], creating and caching it via
     * [create] (under [owner]) on first access. If the created instance implements [AutoCloseable],
     * it is closed automatically when [owner] is disposed (e.g. in `TestProcessHost.close()`).
     * Thread-safe so background Workers and the UI thread share one instance cleanly.
     */
    public fun <T : Any> getOrPut(key: ProcessKey<T>, create: () -> T): T

    /** Returns the capability currently attached under [key], or `null` if not yet installed. */
    public fun <T : Any> get(key: ProcessKey<T>): T?
}

/** Ambient [ProcessHost] provided automatically by `CrowActivity` when hosted in a `CrowApplication`. */
public val LocalProcessHost: Context<ProcessHost?> = contextOf(null)
```

### 3.1 How future Android platform features plug into `ProcessHost`

Because `ProcessHost` exposes `isForeground`, `owner`, `onMemoryPressure`, and `getOrPut(ProcessKey<T>)`, every future first-party Android module extends `ProcessHost` via clean Kotlin extension properties **without adding a single method or dependency to `crow-runtime` or `crow-ui`**:

```kotlin
// Future `crow-notifications` module (zero changes to crow-runtime / crow-ui):
private val NotificationsKey = ProcessKey<NotificationCenter>("crow.notifications")
public val ProcessHost.notifications: NotificationCenter
    get() = getOrPut(NotificationsKey) { AndroidNotificationCenter(androidContext, owner) }

// Future `crow-work` module:
private val WorkKey = ProcessKey<WorkScheduler>("crow.work")
public val ProcessHost.work: WorkScheduler
    get() = getOrPut(WorkKey) { AndroidWorkScheduler(androidContext, owner) }

// Future `crow-shortcuts`, `crow-widgets`, `crow-media`, `crow-biometrics`, `crow-connectivity`:
// Exact same zero-boilerplate pattern — testable by pre-installing fakes into TestProcessHost!
```

And in headless JVM tests, swapping a fake capability is one line:
```kotlin
val process = TestProcessHost()
process.put(NotificationsKey, FakeNotificationCenter())
```

### 3.2 `ProcessHost` vs. `AppHost` boundary

| Responsibility | `ProcessHost` (1 per process) | `AppHost` (1 per window / `Activity`) |
|---|---|---|
| Lifetime | OS process boot → OS kill | `Activity.onCreate` → `Activity.onDestroy` |
| Exists without UI (Worker / Service / Widget)? | **Yes** | No |
| Multi-window count | 1 shared instance | N independent instances |
| Foreground signal | `isForeground: Read<Boolean>` (whole app across all Activities) | `lifecycle: Read<HostLifecycle>` (this single window) |
| Extensible capabilities | `getOrPut(ProcessKey<T>)` (notifications, work, media, connectivity, shortcuts) | `window` (`SystemBars`, `SecureWindow`, `KeepScreenOn`, `ScreenOrientation`), permissions, activity results, deep links |

---

## 4. Android implementation (`crow-ui`)

`CrowApplication` extends `android.app.Application` directly — zero AndroidX dependencies.

```kotlin
package crow.ui.node

public open class CrowApplication : android.app.Application() {
    private val androidProcess = AndroidProcessHost(this)
    private var attached = false

    /** The [ProcessHost] bridged to this Android `Application`. */
    public val processHost: ProcessHost get() = androidProcess

    /**
     * Ensures [AndroidScheduler] and [processHost] are initialized. Called from [onCreate], and
     * also safe to invoke earlier if a `ContentProvider.onCreate()` accesses the generated
     * process instance before `Application.onCreate()` runs.
     */
    protected fun ensureProcessAttached() {
        if (attached) return
        synchronized(this) {
            if (attached) return
            AndroidScheduler.install()
            androidProcess.attach()
            registerActivityLifecycleCallbacks(androidProcess.activityTracker)
            attached = true
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureProcessAttached()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ->
                androidProcess.dispatchMemoryPressure(MemoryPressure.Critical)
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ->
                androidProcess.dispatchMemoryPressure(MemoryPressure.Moderate)
        }
    }

    @Deprecated("Platform callback forwarded to MemoryPressure.Critical")
    override fun onLowMemory() {
        @Suppress("DEPRECATION")
        super.onLowMemory()
        androidProcess.dispatchMemoryPressure(MemoryPressure.Critical)
    }
}

/**
 * Extracts the Android `Application` [Context] from an Android-backed [ProcessHost].
 * Lives in `crow-ui` so `crow-runtime` remains 100% platform-free.
 */
public val ProcessHost.androidContext: android.content.Context
    get() = (this as? AndroidProcessHost)?.application
        ?: throw IllegalStateException("ProcessHost is not backed by an Android CrowApplication")

/**
 * Returns the [ProcessHost] of the enclosing [CrowApplication], or `null` if hosted in a plain
 * `Application`. Lets `Service`s, `BroadcastReceiver`s, `Worker`s, `AppWidgetProvider`s, and
 * `ContentProvider`s access `isForeground`, `owner`, `onMemoryPressure`, and attached capabilities.
 */
public val android.content.Context.crowProcessHost: ProcessHost?
    get() = (applicationContext as? CrowApplication)?.processHost
```

### Key Android details

1. **Zero-AndroidX app-wide `isForeground: Read<Boolean>`:**
   - `AndroidProcessHost.activityTracker` (`Application.ActivityLifecycleCallbacks`) tracks a started-Activity count across *all* Activities in the process (`onActivityStarted` increments, `onActivityStopped` decrements).
   - Moving from Activity A → Activity B calls `B.onStart()` before `A.onStop()`, so `startedCount` moves `1 -> 2 -> 1` and `isForeground` stays `true` with **zero false background flicker**.
   - Works for multi-Activity apps, split-screen, PiP, and share-sheet Activities without pulling in `androidx.lifecycle:lifecycle-process`.
2. **`isMainProcess` & `processName` (zero IPC on API 28+):**
   - API 28+: `android.app.Application.getProcessName()` (direct in-process static call, zero Binder IPC).
   - API 26–27 (`minSdk = 26`): read `/proc/self/cmdline` trimmed of NUL bytes (local procfs read, no `ActivityManager.getRunningAppProcesses()` IPC).
   - `isMainProcess = (processName == application.packageName)`.
3. **`isDebug` without `BuildConfig`:**
   - `(application.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0`.
4. **Thread-safe `getOrPut(ProcessKey<T>)`:**
   - Synchronized per `AndroidProcessHost` so background `WorkManager` threads and the main UI thread safely share lazily created process capabilities.
5. **Clean `onTrimMemory` separation:**
   - `CrowApplication.onTrimMemory` dispatches to `ProcessHost.onMemoryPressure` (process-level caches: DB, `QueryClient`, `ImageLoader`).
   - `CrowActivity.onTrimMemory` dispatches to `AppHost.onMemoryPressure` (window-level caches: dormant UI subtrees).
6. **`CrowActivity` wiring:**
   - In `CrowActivity.onCreate`: when `application is CrowApplication`, wrap `Content()` in `LocalProcessHost((application as CrowApplication).processHost) { ... }`. In Tier 4 (plain/legacy `Application`), `LocalProcessHost.current` stays `null`.

---

## 5. Typed handoff, background entry points & `crow-inject` readiness

### 5.1 Zero-reflection, `ContentProvider`-safe handoff to `@CrowApp`

- On Android, `ContentProvider.onCreate()` runs *before* `Application.onCreate()`. To support all four Android components (`Activity`, `Service`, `BroadcastReceiver`, and `ContentProvider`) without `UninitializedPropertyAccessException`, generated `CrowApplication` initializes `instance: T` via a thread-safe double-checked getter (`ensureProcessAttached()` + factory) called eagerly in `onCreate()` and transparently if touched earlier from a `ContentProvider`.
- Generated `CrowMainActivity.Content()` calls `FolioApp((application as CrowApplication).instance)` when `@CrowApp` declares 1 parameter, or `FolioApp()` when 0 parameters.
- Mismatched parameter types fail at compile time in `kotlinc` with zero reflection.

### 5.2 Background entry points (`Service`, `BroadcastReceiver`, `ContentProvider`, `Worker`, `AppWidgetProvider`)

Generated alongside `CrowApplication` in the app's namespace (unless `accessor = ""`):

```kotlin
public val android.content.Context.crowApp: FolioStore
    get() = (applicationContext as CrowApplication).instance
```

Paired with `Context.crowProcessHost` (`crow-ui`), every Android component has typed access to both the app's own process container (`applicationContext.crowApp`) and `ProcessHost` (`applicationContext.crowProcessHost`) with zero global mutable singletons, keeping Robolectric multi-test runs completely isolated.

### 5.3 Seamless `crow-inject` integration (zero core coupling)

`crow-ui` never depends on `crow-inject`. Apps using `crow-inject` return `Graph` from `@CrowApplication` or construct a process container holding it — and once `crow-compiler` implements `@AppGraph` ([INJECT.md](INJECT.md)), `@CrowApp(process = MyAppGraph::class)` plugs into the exact same `CrowApplication` pipeline with zero rework.

---

## 6. Build-time codegen & extensible manifest hub (`build-logic` `crow.app`)

Extends [CrowAppGenerator.kt](../../build-logic/src/main/kotlin/crow/app/gradle/CrowAppGenerator.kt) and [CrowAppPlugin.kt](../../build-logic/src/main/kotlin/crow/app/gradle/CrowAppPlugin.kt) using the existing lightweight Kotlin tokenizer (zero KSP, zero kapt, configuration-cache safe).

### 6.1 Modular manifest model (ready for all future Android components)

Rather than concatenating raw `<activity>` XML strings, `CrowAppGenerator` structures manifest generation around a clean internal `CrowManifestModel`:
- `applicationName: String?` (`<application android:name="...">`)
- `activities: List<ActivityManifestEntry>` (populated today by `@CrowApp`; ready for future multi-Activity / share-target entries)
- Future-ready slots for `services`, `receivers`, `permissions`, and `queries` (so future `@CrowService`, `@CrowWorker`, `@CrowWidget`, `@CrowReceiver`, and `@CrowShareTarget` compose cleanly into the exact same manifest task and conflict-checker without rewriting the plugin).

### 6.2 Scanning & static validation rules

| Condition | Result |
|---|---|
| 1 `@CrowApp()`, 0 `@CrowApplication`, no `process` | Tier 1 (unchanged): `CrowMainActivity.kt` + `<activity>` overlay (no `android:name`). |
| 1 `@CrowApp(process = T::class)` (0 or 1 param), 0 `@CrowApplication` | Tier 2A: `CrowApplication.kt` (`T()` or `T(processHost)` + `Context.<accessor>: T`), `CrowMainActivity.kt`, and manifest overlay with `android:name`. |
| 1 `@CrowApplication` (`Unit`), 1 `@CrowApp()` | Tier 2B (`Unit`): `CrowApplication.kt` (no `instance`, no `Context.<accessor>`), `CrowMainActivity.kt`, and manifest overlay with `android:name`. |
| 1 `@CrowApplication` (`: T`), 1 `@CrowApp()` or `@CrowApp(p: T)` | Tier 2B (typed): `CrowApplication.kt` (`instance: T` + `Context.<accessor>: T`), `CrowMainActivity.kt`, and manifest overlay with `android:name`. |
| 1 `@CrowApplication`, 0 `@CrowApp` | Supported (multi-Activity / Tier 3 custom `CrowActivity` / service-only app): `CrowApplication.kt` + `<application android:name="...">` without `<activity>`. |
| Both `@CrowApp(process = ...)` AND `@CrowApplication` present | **Gradle build error** naming both locations (single source of truth). |
| >1 `@CrowApp` or >1 `@CrowApplication` | **Gradle build error** naming all locations. |
| `@CrowApplication` also annotated `@Ui` | **Gradle build error**. |
| `@CrowApplication` takes >1 parameter | **Gradle build error** (allowed: `()` or `(ProcessHost)`). |
| `@CrowApplication` expression body (`= ...`) without explicit `: ReturnType` | **Gradle build error** asking for explicit `: ReturnType`. |
| `@CrowApp` takes 1 parameter with no typed process container | **Gradle build error** explaining how to wire process state. |
| Non-empty `accessor` is not a valid Kotlin identifier | **Gradle build error**. |
| Generated `CrowApplication` active **and** `src/main/AndroidManifest.xml` already declares `android:name` on `<application>` | **Gradle build error** naming the conflicting `android:name` value. |

### 6.3 Constructor resolution for `@CrowApp(process = T::class)`

- **Same-module class (`T` in `src/main/kotlin`):** `CrowAppGenerator` inspects `T`'s primary constructor:
  - 0 required parameters → generates `T()`
  - 1 parameter → generates `T(processHost)`
  - >1 required parameters → **Gradle build error** (use a `()` / `(ProcessHost)` constructor or a `@CrowApplication` factory function).
- **External-module class (`T` not in `src/main/kotlin`):** generates `T(processHost)` (standard process constructor); if an external class only has `()`, use a 1-line `@CrowApplication fun createProcess(): ExternalStore = ExternalStore()`.
- **Cross-package imports:** matching imports from the declaring file are carried into generated `CrowApplication.kt`.

### 6.4 Optional Gradle DSL overrides (`crowApp { }`)

Keeps `@CrowApp` lean while supporting per-module / per-flavor build configuration:

```kotlin
crowApp {
    packageName.set("crow.folio")          // existing: package for generated classes
    applicationName.set("FolioApplication") // optional: generated Application class name (default "CrowApplication")
    accessor.set("folio")                  // optional: Context extension name (default "crowApp", "" to omit)
}
```

### 6.5 Configuration-cache & incremental build hygiene

- `GenerateCrowAppManifest` declares `@get:InputFile @get:Optional @get:PathSensitive(PathSensitivity.RELATIVE) val sourceManifest: RegularFileProperty` pointing to `src/main/AndroidManifest.xml` (when present) for static `android:name` conflict checking.
- Both `GenerateCrowAppKotlin` and `GenerateCrowAppManifest` stay `@CacheableTask` with zero `Project` references at execution time.
- `GenerateCrowAppKotlin` clears `outputDir` before writing so removing `@CrowApplication` / `process` deletes stale generated files immediately.

---

## 7. Headless testing (`crow-ui-test`)

`TestProcessHost` lets JVM tests exercise process startup, app-wide foreground/background transitions, memory pressure, capability fakes, and warm Activity-recreation survival deterministically:

```kotlin
val process = TestProcessHost(isDebug = true, isMainProcess = true)
val store = FolioStore()

headless(processHost = process) {
    FolioApp(store)
}.use { app ->
    app.settle()
    store.toggleFavorite(1)
    process.setForeground(false)
    process.trimMemory(MemoryPressure.Critical)
}

// Simulate Activity finish + relaunch in the same warm process: same `store` instance survives!
headless(processHost = process) {
    FolioApp(store)
}.use { app ->
    app.settle()
    assertTrue(store.brewById(1)!!.favorite)
}
process.close() // disposes process.owner & AutoCloseable capabilities; checks zero leaked subscriptions
```

---

## 8. Impact on existing Crow apps (before / after)

| App | Before | After |
|---|---|---|
| `:folio` | `FolioApp()` calls `FolioRoot(store = FolioStore())` — finishing and relaunching in a warm process creates a fresh `FolioStore` | `@CrowApp(label = "Folio", process = FolioStore::class) @Ui fun FolioApp(store: FolioStore)` — state survives warm Activity recreation & multi-window, zero XML added, zero wrapper function |
| `:showcase` (`Marquee`) | `AppGraph` instantiated per Activity inside `MarqueeRoot()` | Can adopt `process = AppGraph::class` with 1 line when desired |
| `:benchmarks:pokedex-crow` | No `Application` subclass (Tier 1) | Unchanged (zero `Application` generated), guaranteeing zero cold-start regression on Snapdragon 695 |

---

## 9. Phased implementation plan

1. **Step 1 — Pure-JVM contract (`crow-runtime`):** Add `ProcessKey<T>`, `ProcessHost` (`isDebug`, `isMainProcess`, `processName`, `isForeground`, `owner`, `onMemoryPressure`, `getOrPut`, `get`), `LocalProcessHost`, `@CrowApplication`, and `@CrowApp(process = ...)` plus JVM unit tests (capability caching, `AutoCloseable` cleanup on owner dispose, owner-scoped memory pressure). Run `gradle updateApi` and verify `checkApi` + `checkCorePurity`.
2. **Step 2 — Android bridge & test host (`crow-ui`, `crow-ui-test`):** Add `CrowApplication : android.app.Application()`, `AndroidProcessHost` (with started-Activity `isForeground` tracking, zero-IPC `isMainProcess`, thread-safe capability map, `onTrimMemory`/`onLowMemory`), `ProcessHost.androidContext`, wire `LocalProcessHost` in `CrowActivity`, add `TestProcessHost` + `headless(processHost = ...)` in `crow-ui-test`, and write Robolectric tests (including Activity A → B foreground continuity and warm Activity recreation sharing one `CrowApplication`).
3. **Step 3 — Modular codegen & conflict checking (`build-logic` `crow.app`):** Refactor manifest generation onto `CrowManifestModel`, add Tier 2A (`@CrowApp(process = ...)`), Tier 2B (`@CrowApplication`), `crowApp { applicationName; accessor }`, standalone `@CrowApplication` without `@CrowApp`, and static `AndroidManifest.xml` `android:name` conflict checking, with comprehensive `build-logic` unit tests.
4. **Step 4 — Adopt in `:folio` & verify end-to-end:** Switch `:folio` to `@CrowApp(label = "Folio", process = FolioStore::class) @Ui fun FolioApp(store: FolioStore)`, verify warm Activity finish + relaunch preserves logged brews and settings, and pass the full verification + release APK gate.
5. **Future Android feature modules:** Future `crow-notifications`, `crow-work`, `crow-widgets`, `crow-media`, `crow-shortcuts`, and `crow-biometrics` plug directly into `ProcessHost.getOrPut(ProcessKey)` and `CrowManifestModel`.

---

## 10. Resolved design trade-offs

1. **Why keep `@CrowApp` lean (4 parameters) instead of adding `applicationName`/`accessor` directly on `@CrowApp`?** As Crow adds more Android capabilities (notifications, work, widgets, share targets, shortcuts), stuffing every manifest/Android knob onto `@CrowApp` would bloat the entry-point annotation. Keeping `@CrowApp` to `(label, edgeToEdge, activityName, process)` while putting build-level overrides in `crowApp { }` DSL and standalone process config on `@CrowApplication` scales cleanly to dozens of Android features.
2. **Why add `ProcessHost.isForeground` and `ProcessHost.getOrPut(ProcessKey<T>)` in v1?** Every major future Android module (notifications, WorkManager, WebSockets, media, widgets, biometrics, connectivity) needs either app-wide foreground awareness or a process-lifetime lazily-attached singleton without bloating `crow-runtime` or spawning AndroidX `ContentProvider`s. Designing those two tiny primitives into `ProcessHost` now guarantees every future Android module plugs in cleanly without breaking ABI.
3. **Why drop `mainProcessOnly` from `@CrowApplication`?** A boolean `mainProcessOnly = true` creates an illegal state when combined with a typed return `T` (causing `UninitializedPropertyAccessException` in secondary processes) and risks silently skipping crash-reporter/logger init in `:remote` processes. One explicit line — `if (!process.isMainProcess) return` — is simpler, safer, and impossible to misuse.
4. **Why `KClass<*>` on `@CrowApp(process = ...::class)`?** Kotlin annotations cannot take `::function` references; `KClass<*>` is compile-time checked, IDE-refactorable, carries an exact static type, removes wrapper boilerplate for classes like `FolioStore()`, and unifies with future `crow-inject` `@AppGraph`.
5. **Why keep `LocalProcessHost.current == null` in Tier 4 (legacy `Application`)?** Synthesizing a fake `ProcessHost` around a non-`CrowApplication` would silently drop `Application.onTrimMemory` and `isForeground` tracking; `null` is honest.
6. **Why separate UI/navigation state from process state?** Finishing an Activity cleanly (`isFinishing == true`) deletes its Activity saved-state vault while `CrowApplication.instance` stays alive in the warm process. UI/navigation state belongs in `savedState` / `BackStack`; domain stores, caches, and DI graphs belong in `@CrowApp(process = ...)` / `@CrowApplication`.

---

## 11. Decisions (binding, 2026-11-24)

1. **Four progressive tiers:** Tier 1 (`@CrowApp` only, no `Application`), Tier 2A (inline `@CrowApp(process = T::class)`), Tier 2B (standalone `@CrowApplication` top-level function, also valid with 0 `@CrowApp` for multi-Activity / service-only modules), Tier 3 (subclass `CrowApplication` directly), Tier 4 (plain `android.app.Application` full opt-out). Using both Tier 2A and Tier 2B in one module is a build error.
2. **Lean `@CrowApp` + extensible `ProcessHost`:** `@CrowApp` carries only `(label, edgeToEdge, activityName, process)`; rare Android build overrides (`applicationName`, `accessor`) live in the `crowApp { }` Gradle DSL (and on `@CrowApplication`). `ProcessHost` provides `isDebug`, `isMainProcess`, `processName`, app-wide `isForeground: Read<Boolean>` (zero-AndroidX `ProcessLifecycleOwner` via started-Activity refcount), `owner`, `onMemoryPressure`, and a thread-safe capability registry `getOrPut(ProcessKey<T>)` / `get(ProcessKey<T>)` so future Android feature modules plug in with zero core coupling.
3. **Typed, `ContentProvider`-safe handoff & customizable `Context` accessor:** generated `CrowApplication` initializes strongly typed `instance: T` via a thread-safe lazy-guarded getter called eagerly in `onCreate()` (so `ContentProvider.onCreate()` running before `Application.onCreate()` never hits `UninitializedPropertyAccessException`), passes it directly into 1-arg `@CrowApp @Ui fun App(state: T)`, generates `val Context.<accessor>: T` (default `"crowApp"`, customizable, or `""` to omit), and exposes `Context.crowProcessHost` in `crow-ui` for `Service`s, `BroadcastReceiver`s, `ContentProvider`s, `Worker`s, and `AppWidgetProvider`s.
4. **No `mainProcessOnly` flag:** process init always runs in `Application.onCreate()`; callers guard UI-process-only work explicitly via `if (!process.isMainProcess) return`.
5. **Modular manifest hub & build-time conflict check:** `CrowAppGenerator` builds a structured `CrowManifestModel` (ready for future `@CrowService`, `@CrowWorker`, `@CrowWidget`, `@CrowReceiver`, and `@CrowShareTarget` entries) and `GenerateCrowAppManifest` inspects `src/main/AndroidManifest.xml` (`@Optional @InputFile`), failing fast if `android:name` is set while generating a `CrowApplication`.
6. **Explicit return types for `@CrowApplication`:** block-body with no return type (or `: Unit`) is `Unit`; expression-body functions must declare an explicit `: ReturnType` so `crow.app` stays a fast zero-KSP Gradle tokenizer.
7. **Honest Tier 4 behavior & strict module boundaries:** `ProcessKey`, `ProcessHost`, `LocalProcessHost`, `@CrowApplication`, and `@CrowApp` live in pure-JVM `crow-runtime` (`checkCorePurity`); `CrowApplication : android.app.Application()` and `ProcessHost.androidContext` live in zero-AndroidX `crow-ui`; `LocalProcessHost.current` is `null` inside non-`CrowApplication` hosts; `crow-ui` never depends on `crow-inject`.
