# Proposal: Crow Build Engine — Declarative `crow.jsonc`, Zero-AGP Android Builds, Rust CLI & Shared `crow-daemon`

Status: active (Android-first) · Targets: `crow-codegen/` (standalone included build), `:crow-build` (build engine + `crow-daemon`), `crow-cli/` (native Rust CLI), `:crow-live`, `:crow-schema` (`MapSchema`) · Extends: [CROW.md](CROW.md) §19, [TOOLING.md](TOOLING.md)

---

## 1. Motivation & the bar, stated fairly

Crow's runtime and hot-reload loop already bypass Gradle during steady-state UI editing (`WarmK2Compiler` + `AndroidHotReloadClient` in `:crow-live`, hosted by `crow-daemon` in `:crow-build`). Yet cold builds, dependency changes, route generation, project open, and new-project scaffolding traditionally depended on **Gradle + Android Gradle Plugin (AGP 9)**.

That dependency imposes three structural costs on Crow developers and coding agents:

1. **Code-as-config forces execution on open:** Opening a Gradle project requires booting a Gradle daemon, compiling Kotlin build scripts, configuring every plugin and task graph, and running an opaque multi-second Gradle Sync before an IDE or agent can even read the source roots and classpath.
2. **Cold JVM & subprocess overhead everywhere:** Even simple commands (`crow new`, `crow doctor`, dependency checks, `d8` invocations, `adb` installs) spawn fresh JVMs or shell out repeatedly.
3. **Targeted packaging for Crow apps:** Crow apps do not use XML View inflation, DataBinding, ViewBinding, Jetpack Navigation XML, or annotation processors (`kapt`/`ksp`), so a dedicated dev pipeline can skip those build stages while Gradle + AGP remains available for release App Bundles and Android Studio.

| Build surface | Incumbent bar | Where Crow Build wins |
|---|---|---|
| **Gradle 9 + AGP 9** | Universal JVM/Android ecosystem, mature variant DSL, rich third-party plugin ecosystem | Zero Groovy/KTS configuration phase, zero Gradle Sync on project open, flat single-directory Android apps (`src/`), and a single shared warm `crow-daemon`. |
| **Bazel / Buck2** | Hermetic content-addressed caching, fast incremental graphs, strict declarations | Zero Starlark boilerplate, native Maven + Gradle Module Metadata (`.module`) resolution out of the box, 10-line declarative `crow.jsonc` with `$schema` autocomplete, and built-in Android APK packaging + hot reload. |
| **Cargo / Vite / Bun** | Sub-5 ms CLI startup, declarative manifest + deterministic lockfile, zero-config dev loop | Brings Cargo/Vite's declarative manifest (`crow.jsonc` / `crow.toml`), deterministic lockfile (`crow.lock`), SHA-256 lock/cache integrity, and instant native Rust CLI UX (`crow-cli/`) to Android Kotlin apps. |

> [!NOTE]
> Since 2026-11-27 Crow has **two build paths from one `crow.jsonc`** ([BUILD-PATHS.md](BUILD-PATHS.md)): Gradle + AGP ships apps (AABs, Play, Android Studio) and Crow Build (`crow.jsonc` + `:crow-build` + `crow-cli/`) is the zero-Gradle dev and agent loop, the only one with hot reload. A parity test keeps the two equal.

---

## 2. What it looks like

### Flat Android-native project layout

```text
my-app/
├── crow.jsonc                 # Declarative manifest (or crow.toml)
├── crow.lock                  # Deterministic lockfile (committed)
└── src/
    ├── main/
    │   ├── kotlin/App.kt      # @CrowApp @Ui fun App()
    │   ├── routes/
    │   │   ├── _layout.kt
    │   │   ├── index.kt
    │   │   └── items/_id.kt
    │   └── res/
    │       └── mipmap-anydpi-v26/ic_launcher.xml
    └── test/
        └── kotlin/AppTest.kt
```

### Primary manifest: `crow.jsonc`

JSON with `//` and `/* */` comments, trailing commas, and a `"$schema"` pointer generated directly from `:crow-schema` so editors and coding agents get instant validation, hover docs, and autocomplete with zero plugins installed:

```jsonc
{
  "$schema": "https://crow.build/schemas/crow.v1.schema.json",
  "schemaVersion": 1,
  "name": "my-app",
  "version": "1.0.0",
  "package": "com.example.myapp",

  // Crow toolchain & BOM alignment
  "crow": "0.1.0",
  "kotlin": "2.4.21",

  "targets": ["android"],

  "android": {
    "applicationId": "com.example.myapp",
    "minSdk": 26,
    "compileSdk": 36,
    "targetSdk": 36,
    "versionCode": 1,
    "permissions": ["android.permission.INTERNET"],
    "media": {
      "backgroundAudio": false,
      "pictureInPicture": false,
    },
  },

  "routes": {
    "enabled": true,
  },

  "symbols": {
    "subsetFonts": true,
    "keep": ["rounded:home"],
  },

  "dependencies": {
    "build.crow:crow-ui": "bom",
    "build.crow:crow-lens": "bom",
    "build.crow:crow-router": "bom",
    "build.crow:crow-store": "bom",
    "build.crow:crow-symbols": "bom",
    "org.jetbrains.kotlinx:kotlinx-coroutines-core": "1.11.0",
  },

  "testDependencies": {
    "build.crow:crow-ui-test": "bom",
  },
}
```

---

## 3. Architecture

1. **`crow-codegen/`** (pure-JVM included build): shared source scanners and generators for `@CrowApp` (`CrowAppGenerator`), file-based routing (`RoutesGenerator`), and Material Symbols subsetting. Both `build-logic/` (Gradle) and `:crow-build` (zero-Gradle) call the exact same generator code with zero duplication.
2. **`:crow-build`** (Kotlin/JVM):
   - Manifest parser (`CrowManifest`, `CrowManifestSchema` via `crow-schema`, JSONC & TOML support) + deterministic SHA-256 lockfile (`crow.lock`).
   - Maven & Gradle Module Metadata (`.module`) resolver + AAR unpacker (`MavenResolver`, `AarUnpacker`).
   - Zero-AGP Android APK pipeline (`AndroidBuildPipeline`): `crow-codegen` → `aapt2 compile/link` + ASM `R.class` (`RClassEmitter`) → `K2BuildCompiler` with `crow-compiler` → `InProcessD8` DEXing → `ManifestMerger` → 16 KB aligned `ApkPackager` + `ApkSigner`.
   - Persistent `crow-daemon` (`CrowDaemonServer`, `CrowDaemonMain`) + project scaffolder (`ProjectScaffolder`) over framed local IPC: keeps the JVM, K2 compiler, Maven caches, and SHA-256 build graph warm across CLI invocations, hot reload, and future MCP/LSP requests.
3. **`crow-cli/`** (native Rust CLI):
   - Instant (< 5 ms) native entrypoint: `crow new`, `crow build`, `crow run`, `crow dev`, `crow add`, `crow schema`, `crow inspect`, `crow doctor`, `crow daemon`.
   - Connects to the persistent `crow-daemon` over Unix domain socket / loopback TCP with automatic daemon startup and protocol versioning.
4. **`:crow-live` & `:crow-live-android`**:
   - Delta-DEX hot reload over `adb forward tcp:19876 localabstract:crow-dev:<applicationId>` (the agent accepts only adb and the app itself) via `AndroidHotReloadClient` → `CrowDevAgent`, preserving `LocalGraph`, `BackStack`, `TextState`, and `ScrollState` (applied on the device in ~100 ms on a Snapdragon 695 phone, ~12 ms on an emulator: [HOT-RELOAD.md](../benchmarks/HOT-RELOAD.md)).
   - `LiveProtocol` v2 JSON framing for live `LNode` tree inspection, hit testing, reactive signal graph inspection, and screenshot capture on real Android devices and emulators.
