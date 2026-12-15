# Proposal: Two Build Paths, One Config

Status: **accepted direction** (agreed with the owner 2026-11-27; this writes it down) · Touches: `build-logic/` (`crow.app`), `:crow-build`, `crow-codegen/`, `:crow-live-android`, `apps/showcase` · Refines: [BUILD.md](BUILD.md), [TOOLING.md](TOOLING.md), [VISION.md](../VISION.md) §2.6

---

## 1. Decision

Crow apps build two ways from **one `crow.jsonc`**:

| | **Ship path: Gradle + AGP** | **Dev path: `crow-build` + `crow-daemon`** |
|---|---|---|
| Used for | Release builds, Play uploads (AAB), Android Studio (sync, run, debugger, profilers), CI | The edit loop: `crow dev`, hot reload, `crow test`, MCP and coding agents |
| Builds | Everything AGP builds | Debug APKs, fast; hot-reload shells on |
| Owned by | Google's toolchain; Crow adds the `crow.app` plugin | Crow, wrapping Google's standalone tools (`aapt2`, D8, R8, `apksigner`) |
| Hot reload | No | Yes (the only path that has it) |

AGP comes back for shipping and for Android Studio; Gradle stays out of the edit loop. `crow-build` stops being "a replacement for AGP" and becomes "the fast lane", so it never has to chase every AGP feature, and AGP never sits between an edit and the pixels.

## 2. Why

The zero-AGP pipeline is real (`aapt2` + ASM `R.class` + warm K2 + in-process D8/R8 + aligned, signed APKs), but shipping needs more than an APK:

- **Play needs an Android App Bundle.** `crow-build` produces APKs only: no `bundletool`, no `.aab`. New apps can't be published without one.
- **Android Studio is a Gradle client.** Sync, source and dependency indexing, run configurations, and the debugger and profilers launched from them all come through the Gradle project model. Without Gradle, Crow apps are second-class in the IDE most Android developers use.
- **The long tail is AGP's job.** Signing configs, baseline profiles, resource shrinking, lint, Play feature delivery, manifest-merge edge cases: keeping parity by hand is a treadmill Crow doesn't need to run.

Meanwhile the two configurations Crow already has drift. `apps/showcase` builds both ways today, and its `crow.jsonc` and `build.gradle.kts` already disagree (`versionName` `0.1.0` vs `0.2.0`; `compileSdk` 36 vs 37.2). Nothing reads one from the other, and nothing checks them against each other.

And the hot-reload path is wired halfway on both sides: the Gradle `crow.hotReload` flag adds `crow-live-android` to debug builds but never turns on the compiler's hot-reload mode, and nothing starts `CrowDevAgent` in any build.

## 3. One config: `crow.jsonc` is the source of truth

- The **`crow.app` Gradle plugin reads `crow.jsonc`** and configures AGP from it, with the same parser `crow-build` uses. The parser (`crow.build.manifest`) moves from `:crow-build` into `crow-codegen/`, which `build-logic/` already depends on; it configures: `applicationId`, `namespace`, SDK levels, version, permissions, dependencies (`"bom"` → the Crow BOM), the Crow compiler plugin, routes, symbols subsetting, product flavors (`flavors` / `defaultFlavor`), and typed `CrowConfig` (`config`).
- **`build.gradle.kts` keeps only what `crow.jsonc` can't say**: release signing secrets, custom tasks, and any extra AGP DSL outside the manifest. Setting a manifest-owned value in both places (including declaring `productFlavors`/`flavorDimensions` in `build.gradle.kts` when `crow.jsonc` declares `flavors`) is a build error naming both files, never a silent winner.
- A new app's `build.gradle.kts` is three lines: `plugins { id("crow.app") }`.

## 4. Parity test

A CI check builds `apps/showcase` both ways (debug) and compares the APKs:

| Compared | Must match |
|---|---|
| Merged `AndroidManifest.xml` | Package, version, SDK levels, permissions, components |
| DEX | The same classes and method signatures (bytecode may differ) |
| Resources | The same resource table entries and asset files |
| Native libraries | The same `.so` files per ABI |

Known differences (AGP's own build metadata, debug signing certificates, dex ordering) are listed in the test, each with a reason. A new difference fails CI until it's fixed or listed. This keeps the dev path honest: what you hot-reload is what you ship.

## 5. Hot reload and the dev agent live on the dev path only

- **`crow dev` is the hot-reload entry point.** Its debug build compiles with `hotReload=true` and starts `CrowDevAgent`: `crow-codegen`'s generated `CrowApplication` calls `attachDevAgent()` only in that build, so the agent is never in an APK Crow didn't build for development.
- **Remove the Gradle `crow.hotReload` flag** and the `crow-live-android` `debugImplementation` from Gradle apps. Studio's Run builds plain debug APKs; developers who want hot reload run `crow dev` beside Studio.
- **The agent stays locked to adb and the app itself** (merged in `d67f2dc`): an abstract socket `crow-dev:<applicationId>` with a peer-UID check, reached through `adb forward tcp:19876 localabstract:crow-dev:<applicationId>`.

## 6. Plan

Each step is its own branch, verified per AGENTS.md (full suite, plus an emulator or device for anything that runs on Android).

1. **`crow.app` reads `crow.jsonc`.** Move the manifest parser into `crow-codegen/`, then have the plugin configure AGP from it. Done when `apps/showcase/build.gradle.kts` is `plugins { id("crow.app") }` and it builds and runs as before. Any setting declared in both files fails the build with a message naming both.
2. **Parity test.** Done when CI builds showcase both ways, compares them (§4), and fails on an unlisted difference. Fix the differences it finds, starting with the two above.
   **Done (2026-11-27): `gradle checkBuildParity`** (`crow-build`'s `ShowcaseBuildParityTest`). Step 1 fixed the two config drifts. The first comparison found `crow-build` couldn't build showcase at all (library resources clashed in `aapt2 link`), and its manifest dropped library `<permission>`s and wasn't debuggable; all fixed. Merged manifest, badging, resource table, assets and native libraries now match exactly. Listed differences, each a debt unless noted:
   - ~~**D8 version**~~ **fixed:** `crow-build` now dexes and shrinks with the R8 AGP runs (`R8Toolchain`, 9.5.29 for AGP 9.5.3, pinned by SHA-256, downloaded once). When AGP is bumped, `checkBuildParity` fails on the version until `R8Toolchain.VERSION` and `SHA256` follow.
   - **Framework API stubs and default-method copies:** with the same R8, AGP's APK still has synthetic stubs for framework classes newer than `minSdk` (they help older devices verify app classes), and `crow-build` copies `ExecutorService.close()` into Guava classes. It's how AGP drives D8, not per-library global synthetics (checked). Debt: find AGP's mechanism.
   - **Java resources from library JARs** aren't packaged by `crow-build` (Kotlin builtins, `*.version`, `DebugProbesKt.bin`): a library reading its own resources would break.
   - **v1 signature:** `crow-build` always signs v1; AGP skips it for `minSdk >= 24`.
   - Not debts: R class form (constants vs `<clinit>`, same values) and AGP's own build metadata.
3. **Dev path starts the agent.** `crow-build`'s hot-reload debug build generates the `attachDevAgent()` call. Done when `crow dev` on showcase, on an emulator, applies an edit and keeps its state, measured and recorded under `docs/benchmarks/`.
   **Done (2026-11-27), differently from the plan:** instead of generated code calling `attachDevAgent()`, `crow-live-android`'s manifest declares a provider (`CrowDevAgentStarter`) that starts the agent at process start, so apps with a handwritten activity (showcase) get it too; `crow-build` adds the library to hot-reload debug builds. Getting there found that hot reload had never shown an edit (the delta loader returned the app's old classes; fixed), that `crow dev` dropped every reload's result and error (now logged), and that `crow run` builds couldn't replace Studio builds (different debug keys; now Android's standard debug keystore). Measured on an emulator, ten edits, state kept every time: [HOT-RELOAD.md](../benchmarks/HOT-RELOAD.md). Follow-ups: a faster file watcher (about 1.5 s of the ~2 s was macOS `WatchService` polling; done 2026-11-28, now ~0.6 s), a way for in-repo apps to find Crow's modules without editing `crow.jsonc`, a real-device run (done 2026-11-28: ~0.6 s on a Snapdragon 695 phone, state kept in 20/20 runs), and agent screenshots (`PixelCopy`).
4. **Retire the Gradle hot-reload wiring.** Remove `crow.hotReload` and the `debugImplementation` lines. Done when no Gradle-built APK contains `crow-live-android`.
   **Done (2026-11-28):** removed `CrowAppExtension.hotReload`, the `crow.hotReload` Gradle property lookup, `debugImplementation` wiring of `crow-live-android`, and the orphaned `crowExportDevClasspath` task (`CrowDevClasspath.kt`, left over from the retired Kotlin `crow-cli`) from `build-logic/`. Updated `CrowDevAgentKey` KDoc to reflect that only `crow-build` adds `crow-live-android`. Kept `crow-compiler`'s `-P plugin:build.crow:hotReload=true` option and `crow-codegen`'s `android.hotReload` field because `crow-build` / `crow dev` uses them. Verified all 11 Gradle debug APKs across all 6 app modules (`apps/showcase`, `benchmarks/e1`, `benchmarks/pokedex-crow`, `benchmarks/e2-crow`, `benchmarks/e2-compose`, `benchmarks/glass-lab`) built with `-Pcrow.hotReload=true` contain zero `crow.live` classes (`apkanalyzer dex packages`), while `crow run` (`crow-build`) still packages `crow.live.android` and `crow dev` applies a live edit on `emulator-5554` with local state preserved.
5. **Release on the ship path.** Done when `gradle :apps:showcase:bundleRelease` produces a signed AAB that installs through `bundletool` on a device.
   **Done (2026-11-28):** `crow.app` enables R8 minification (`isMinifyEnabled = true`), resource shrinking (`isShrinkResources = true`), and `proguard-android-optimize.txt` (plus any `android.proguardFiles` in `crow.jsonc`) on `release` for manifest apps, and uses a fixed signing convention with no Gradle DSL: `CROW_RELEASE_STORE_FILE`, `CROW_RELEASE_STORE_PASSWORD`, `CROW_RELEASE_KEY_ALIAS`, `CROW_RELEASE_KEY_PASSWORD` (winning per field) or gitignored `<app>/keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). Setting `android.buildTypes.release.signingConfig` directly in `build.gradle.kts` opts out. Debug builds and unit tests succeed without secrets; release packaging/bundling tasks fail via `verifyCrowReleaseSigning` naming the missing variables/keys and never fall back to the debug keystore. `apps/showcase/build.gradle.kts` is now just `plugins { id("crow.app") }`, `.gitignore` ignores `keystore.properties`/`*.keystore`/`*.jks`, and `gradle :apps:showcase:bundleRelease` was verified with a throwaway keystore through `bundletool` 1.18.3 (`build-apks --connected-device` + `install-apks`) launching and navigating on `emulator-5554` with zero crashes.

## 7. Open questions

- **`crow-build`'s release pipeline** (R8 + release signing exists today): keep it as a fast local release check covered by the parity test, or delete it so there's exactly one shipping path? Recommendation: keep it until step 2 shows the gap, then decide. **Decided 2026-12-14 ([AGENTIC-CLOUD.md](AGENTIC-CLOUD.md) §5.6):** keep it and finish it as a release lane for one base-module apps (AAB, signing, `crow publish`), because Gradle + AGP doesn't fit on the small cloud machines agents develop on; everything outside that boundary stays on Gradle + AGP.
- **Hot reload from Studio's Run button** (a Gradle task that hands off to `crow-daemon`) is possible later; not part of this plan.
