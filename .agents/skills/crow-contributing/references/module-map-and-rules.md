# Crow Repository Module Map & Contributor Rules Reference

## Module Architecture (`settings.gradle.kts` & `build.gradle.kts`)

### 1. Core Modules and the Module Rule (`checkCorePurity`)
A module that needs Android is an Android library; every other module is plain `kotlin("jvm")`. `checkCorePurity` fails on any `android.*` reference in the modules host tools load off-device: `:crow-signals`, `:crow-runtime`, `:crow-state`, `:crow-inject` (loaded by `crow-compiler`/`crow-live`) and `:crow-schema` (loaded by `crow-build`). The others below are JVM today because they don't need Android; `:crow-store` is an Android library because its encrypted `SecretStore` needs `AndroidKeyStore`:
- `:crow-signals` — reactive signal graph, actions, resources, transitions, owners, contexts
- `:crow-runtime` — `@Ui`/`@Once`/`@Props`, `For`, `Loading`, `Errored`, `BackStack`, `NavHost`, `saved`/`SavedCodec`, `TextState`, `AppHost`/`ProcessHost`, `HotRegistry`
- `:crow-runtime-test` — pure-JVM test harnesses (`crow.runtime.TestProcessHost`, `TestAppHost`, `TestNavRuntime`) usable directly under `crow test` without Robolectric
- `:crow-router` — file-based routing runtime (`Router`, `RouterHost`, `RouteTable`, `RouteConfig`)
- `:crow-image` — `ImageEngine` memory/disk/HTTP cache, coalescing, cancellation, pluggable pipeline
- `:crow-query` — typed `query` / `infiniteQuery`, `QueryClient`, mutation epochs, refcounted dedup
- `:crow-store` (Android library) — `ReactiveStore`, `StoreCodec`, `StoreCollection`, `StoreIndex`, WAL `FileStoreBackend`, `SecretStore` + `openSecretStore(context)` (AES-GCM under `AndroidKeyStore`)
- `:crow-state` — `StateStore`, middleware, `UndoHistory`, `TimeTravel`, typed `StateMachine`
- `:crow-color` — OKLab/OKLCH, WCAG/APCA contrast solver, `DynamicPalette`, `ImagePaletteExtractor`
- `:crow-schema` — Zod-style `Schemas`, `MapSchema`, JSON Schema Draft 2020-12 export, `FormState` / `FieldState`
- `:crow-motion` — analytic `Spring`, `Animatable`, `animateFloat`, `SpringMotion`
- `:crow-inject` — owner-scoped DI (`@AppGraph`, `@Inject`, `@Scoped`, `@Provides`, `@ContributesBinding`, `@KeyedScope`, `StateHolder`, `InjectedNavHost`)

### 2. Core Compiler, Android Renderer & Platform Modules (`checkCoreIndependence`)
All core modules above **plus** these core modules must **never** import or depend on `:crow-material3`, `:crow-lens`, or `:crow-symbols`:
- `:crow-compiler` — Kotlin K2 FIR checkers (`CR1001`–`CR1005`, `CR2001`–`CR2007`) & IR lowering (`@Ui`, `@Props`, `saved()`, `HotReloadLowering`, `crow-inject`)
- `:crow-ui` — Android-native HWUI `RenderNode` renderer (`CrowView`, `CrowActivity`, `CrowApplication`), layouts, modifiers, `crow.style`, unstyled bases, `Overlay`, AGSL glass & shader engine, `ImageLoader`, TalkBack accessibility
- `:crow-ui-test` — Robolectric NATIVE headless harness (`headless { }`, `HeadlessApp`; re-exports `:crow-runtime-test` with deprecated `crow.ui.test` aliases until `0.2.0`)
- `:crow-guide` — `Tip`, `TipCenter`, `InlineTip`, `TipBalloon`, `TourController`, `TourHost`
- `:crow-media` — declarative `CrowPlayer` playback (ExoPlayer hidden as implementation detail), shared-element fullscreen, background `MediaSession`, Picture-in-Picture
- `:crow-system` — native notifications, `JobScheduler` background work, `AlarmManager` alarms, foreground service tasks, and runtime permissions on `ProcessHost`

### 3. Optional Design Systems & Symbols (`checkDesignSystemHygiene`)
`:crow-material3`, `:crow-lens`, and `:crow-guide` must build **strictly on core's public API** (`checkDesignSystemHygiene` forbids `UiNodeScope`, `currentUiScope(`, `UNCHECKED_CAST`, `(UiScope) ->`):
- `:crow-material3` — Material 3 Expressive design system (48-role live `ColorScheme`, 15-role `Typography`, full M3 catalog)
- `:crow-lens` — Opinionated Liquid Glass × shadcn design system
- `:crow-symbols` — 3,893 Material Symbols × 3 styles + ASM font subsetter (`gradle/symbol-fonts.gradle.kts`)
- `:crow-bom` — Maven Bill of Materials (`build.crow`)

### 4. Zero-Gradle Build Engine, Hot Reload & CLI
- `crow-codegen/` — shared codegen for `@CrowApp` and `build.crow.routes`
- `:crow-build` — declarative `crow.jsonc`/`crow.toml`, deterministic `crow.lock`, zero-AGP Android APK pipeline, project scaffolder, and persistent `crow-daemon` (`CrowDaemonMain`)
- `:crow-live` — host warm K2 compiler, `AndroidHotReloadClient`, `SignalGraphInspector`, `LiveProtocol` v2
- `:crow-live-android` — debug-only on-device `CrowDevAgent` (delta DEX via `InMemoryDexClassLoader` + live tree/signal inspector)
- `crow-cli/` — thin native Rust `crow` CLI driving `crow-daemon`
- `build-logic/` — internal convention plugins (`crow.abi`, `crow.publish`, `crow.dokka`) and published Gradle plugins (`crow-gradle-plugin`: `build.crow.app`, `build.crow.routes`)
- `:benchmarks:e1`, `:benchmarks:pokedex-crow`, `:benchmarks:e2-crow`, `:benchmarks:e2-compose`, `:benchmarks:glass-lab`

## Build & Tooling Gotchas

- **Gradle binary:** Always run `gradle` (9.9.x installed locally), never `./gradlew`.
- **JDK:** Kotlin compiles on JDK 17 toolchain; Gradle/AGP runs on JDK 21.
- **Compiler changes:** Always rebuild dependent modules and APKs with `--rerun-tasks` after editing `crow-compiler`.
- **Dokka & Publishing dry run:** `gradle :dokkaGenerate` and `gradle publishToLocalStaging`.
