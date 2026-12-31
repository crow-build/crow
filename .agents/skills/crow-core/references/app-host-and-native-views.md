# Crow App Host, Process Host & NativeView Reference

Packages: `crow.runtime`, `crow.ui`, `crow.ui.node`, Gradle plugin `id("build.crow.app")`.

## Gradle Setup for a Crow Android App

With a `crow.jsonc` manifest (recommended ship path — `build.crow.app` auto-applies `com.android.application`, wires the Crow K2 compiler plugin, configures AGP/dependencies/routes/symbols from `crow.jsonc`, and enables release R8 minification + resource shrinking):

```kotlin
plugins {
    id("build.crow.app")
}
```

For legacy manifest-less Gradle modules without `crow.jsonc`:

```kotlin
plugins {
    alias(libs.plugins.android.application)
    id("build.crow.app")       // generates CrowActivity, CrowApplication, and AndroidManifest.xml
    // id("build.crow.routes") // optional: file-based routing
}

// Wire the K2 compiler plugin (inside Crow repo; external apps use Maven coordinates):
configurations.matching { it.name.startsWith("kotlinCompilerPluginClasspath") }.configureEach {
    dependencies.add(project.dependencies.project(":crow-compiler"))
}

crowApp {
    label = "MyApp"
    permissions = listOf("android.permission.INTERNET")
    // icon / roundIcon auto-detected from src/main/res if omitted
    // allowBackup = false (default), supportsRtl = true (default)
    // Backup rules live only in crow.jsonc: android.backup { exclude, excludeFromCloud } ("<domain>:<path>")
}
```

- **Window and splash background:** apps get a generated `@style/Crow.Theme` painted with `android.background` from `crow.jsonc` (`"#RRGGBB"`/`"#AARRGGBB"`, default black), so the Android 12+ splash screen and the window before the first frame use the app's color instead of the wallpaper's Material You colors. Set it to your design system's background (e.g. Lens dark `"#09090B"`). An explicit `android.theme` replaces the generated theme.
- **Static app shortcuts (`crow.jsonc`, needs `@CrowApp`):** declare `android.shortcuts` (`id`, `shortLabel`, `route`, optional `longLabel`, `disabledMessage`, `icon` as `@drawable/...`/`@mipmap/...`, `enabled`, `categories`). Both build paths generate `@xml/crow_shortcuts`, `values/crow_shortcuts_strings.xml` for literal labels, and `<meta-data android:name="android.app.shortcuts">` on the launcher activity. Relative routes (`"/chat/new"`) open via `crow-shortcut://...` and reuse `routeConfig { deepLink = true }` on `crow-router` pages.

## Release Builds & Signed App Bundles (AAB)

- `build.crow.app` enables R8 code/resource shrinking on `release` (`proguard-android-optimize.txt` + `android.proguardFiles` from `crow.jsonc`) and reads signing from `CROW_RELEASE_STORE_FILE`, `CROW_RELEASE_STORE_PASSWORD`, `CROW_RELEASE_KEY_ALIAS`, `CROW_RELEASE_KEY_PASSWORD` (per-field precedence) or gitignored `<app>/keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). Set `android.buildTypes.release.signingConfig` directly in `build.gradle.kts` to opt out.
- Debug builds and unit tests need no secrets; `bundleRelease` fails if credentials are missing and never falls back to the debug key.
- Generate a keystore, build, and install via `bundletool`:
  ```bash
  keytool -genkeypair -v -keystore /path/to/release.keystore -storetype PKCS12 \
    -alias release -keyalg RSA -keysize 2048 -validity 10000
  gradle :apps:showcase:bundleRelease
  java -jar bundletool-all.jar build-apks \
    --bundle=apps/showcase/build/outputs/bundle/release/showcase-release.aab \
    --output=/tmp/showcase.apks --connected-device --device-id=<serial> \
    --ks=/path/to/release.keystore --ks-pass=pass:<pass> \
    --ks-key-alias=release --key-pass=pass:<pass>
  java -jar bundletool-all.jar install-apks --apks=/tmp/showcase.apks --device-id=<serial>
  ```

## Progressive App & Process Tiers (`build.crow.app`)

| Tier | Pattern | When to use |
|---|---|---|
| **1. Simple UI app** | `@CrowApp(label = "Demo") @Ui fun DemoApp()` | No process-scoped singleton needed |
| **2A. Inline process container** | `@CrowApp(label = "MyApp", process = AppStore::class) @Ui fun MyApp(@Once store: AppStore)` | Process-wide store/graph constructed via `(ProcessHost)` or `()` constructor |
| **2B. Standalone factory** | `@CrowApplication fun createApp(host: ProcessHost): AppGraph` + `@CrowApp @Ui fun MyApp(@Once graph: AppGraph)` | Custom process setup; generates `Context.crowApp` accessor (mutually exclusive with `@CrowApp(process = ...)`) |
| **3. Manual subclass** | Subclass `CrowActivity` (`override @Ui fun Content()`) and/or `CrowApplication` | Full Android Activity/Application lifecycle control with zero AndroidX dependencies |

**`build.crow.app` rules:**
- `@CrowApp` must be a top-level `@Ui` function with 0 or 1 `@Once` parameter; arguments must be compile-time literals.
- `@CrowApplication` must be a top-level **non-`@Ui`** function taking 0 or 1 `ProcessHost` param; expression-body functions must declare an explicit return type.
- Always delegate `@CrowApp` to a testable `@Ui fun AppRoot(...)` that accepts fakes/overrides so headless tests don't need an Activity.

## `AppHost`, `ProcessHost` & Declarative Window APIs (`crow.runtime`, `crow.ui`)

- **Host queries (`@Ui`):** `windowSize()` (`width: Dp`, `height: Dp` — independent signals; `windowSize().centeredPadding(720.dp)` as a list's `contentPadding` keeps a readable column on tablets), `displayDensity(): Float`, `appContext(): Context`, `systemDarkTheme(): Read<Boolean>`, `userInteractionClock(): () -> Long`.
- **Ambient hosts:** `LocalAppHost.current` (`lifecycle`, `config: SystemConfig`, `window`, `onDeepLink` (every handler the first mount registers gets the launch link; declare the links in `crow.jsonc` `android.deepLinks`), `onMemoryPressure`, `checkPermission`, `requestPermission`) and `LocalProcessHost.current` (`owner`, `isForeground: Read<Boolean>`, `isDebug`, `isMainProcess`, `processName`, `onMemoryPressure`, `getOrPut(ProcessKey<T>) { ... }`).
  - Android extensions (`crow.ui.node`): `processHost.androidContext`, `context.crowProcessHost`.
- **Declarative window effects (`@Ui`):**
  ```kotlin
  SystemBars(darkIcons = !isDark, visible = true)
  KeepScreenOn { isTimerRunning }
  SecureWindow { isPrivacyMode }
  ScreenOrientation { OrientationLock.Portrait }
  SplashHold(until = { store.ready.value }, timeout = 3.seconds)
  val camera = permissionState(android.Manifest.permission.CAMERA) // camera.status.value, camera.request()
  val pickFile = activityResult("pick", ActivityContracts.PickFile) { uri -> ... }
  ```

## Hosting Android Views (`NativeView`)

```kotlin
NativeView(
    factory = { ctx -> WebView(ctx).apply { settings.javaScriptEnabled = true } },
    modifier = Modifier.fillMaxSize(),
    update = { webView -> // runs in tracked renderEffect!
        webView.loadUrl(currentUrl.value)
    },
)
```

## Compose-to-Crow Migration Cheat Sheet
| Jetpack Compose | Crow |
|---|---|
| `var x by remember { mutableStateOf(0) }` | `var x by signal(0)` |
| `var x by rememberSaveable { mutableStateOf(0) }` | `var x by saved(0)` |
| `val y by remember { derivedStateOf { x * 2 } }` | `val y by { x * 2 }` |
| `LaunchedEffect(key) { ... }` | `effect({ key }) { k, _ -> ... }` or `resource({ key }) { k -> ... }` |
| `DisposableEffect(Unit) { onDispose { ... } }` | `onCleanup { ... }` |
| `CompositionLocalProvider(LocalX provides v)` | `LocalX(v) { ... }` |
| `ViewModel` + `StateFlow` | Plain class of `signal`s / `crow-store` / `crow-inject` (`@Scoped(Screen::class) StateHolder` or `ProcessHost`) |
| `for (item in list) { Row(item) }` | `For(list, key = { it.id }) { item -> Row(item) }` |
| `animateFloatAsState(target)` | `animateFloat { target }` |
