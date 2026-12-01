# Hot Reload Research: How Fast Can Edit-to-Pixels Be on Android?

Research spike for Phase 2's hot-reload goal ([ROADMAP.md](../ROADMAP.md), RFC §19). This report measures three delivery mechanisms on the emulator for a one-line edit in [DemoScreen.kt](../../benchmarks/e1/src/main/kotlin/crow/bench/e1/DemoScreen.kt), tests what Android's ART JVMTI can and cannot redefine on API 37, and sketches how Crow can remount only changed component regions while preserving state by declaration identity.

## Summary & verdict

| Approach (`DemoScreen.kt`, 415 lines, 6 screens) | Host compile + dex | Transport + apply | Remount + first pixel | **Edit → pixels (median)** | State preserved? | Handles new lambdas & `LocalGraph` fields? |
|---|---:|---:|---:|---:|---|---|
| **1. Full incremental build + install + restart** (`gradle assembleGapDebug` + `adb install -r` + `am start -W`, n=5) | 2,172 ms | 343 ms | 1,778 ms (cold start) | **4,158 ms** | No | Yes |
| **2a. JVMTI `RedefineClasses`** (warm K2 `-no-jdk` + per-class D8 + TCP + ART standard JVMTI, n=10) | 567 ms¹ | 56.5 ms (apply) | ~22 ms² | **~646 ms** (body-only) | Yes (in-place) | **No** (`err 63` / `err 64`) |
| **2b. ART `structurally_redefine_classes`** (same, ART API 30+ extension, n=10) | 443 ms¹ | 51.4 ms (body) / 159.8 ms (new field) | ~22 ms² | **~517 ms** (body) / **~625 ms** (new field) | Yes (in-place) | **Partial** — new lambda **fails** (`err 67`); field/method deletion fails |
| **3. Runtime DEX load (`InMemoryDexClassLoader`)** (warm K2 `-no-jdk` + in-process D8 + TCP + selective `HomeScreen` region remount, n=10) | 764 ms¹ (642 ms quiet) | 3.4 ms (`0.6` TCP + `2.7` DEX load) | 21.9 ms (`19.0` remount + `2.9` draw) | **790 ms** (~680 ms quiet; **~185 ms** on 69-line single-screen file) | **Yes** (by key) | **Yes — all 4 edit types pass** |

¹ Host K2+D8 medians reflect HotSpot C2 JIT warmup progression across the session (605 ms early → 473 ms mid → 368 ms late on the exact same 415-line file; see [§4](#4-the-real-bottleneck-host-compilation-and-dexing)).
² Standard and structural JVMTI accepted the redefined `DemoScreenKt` (`jvmti_err = 0`), then hit `NoClassDefFoundError` on D8's per-class synthetic lambda name (`DemoScreenKt$39`) at invoke time (see [§3.2](#32-android-studio-style-apply-changes-jvmti-on-art-api-37)); remount + draw cost is the same ~22 ms measured on `HomeScreen`.

**Three findings drive the design:**

1. **On-device hot reload is already ~25–37 ms.** Over a persistent `adb forward` TCP socket, receiving a 100 KB delta DEX (`0.6 ms`), loading it with a barrier-wrapped `InMemoryDexClassLoader` (`2.7 ms`), snapshotting and rehydrating `HomeScreen`'s `LocalGraph` state (`0.6 ms`), clearing and remounting `HomeScreen`'s `NodeRegion` (`19.0 ms`), and finishing `onDraw` (`2.9 ms`) takes **~28 ms on device** (**37 ms** host-to-host RPC median, **17.3 ms** min).
2. **JVMTI is a dead end for Kotlin/Crow UI edits.** On Android 17 (API 37), adding a single `Modifier.clickable { taps++ }` to `HomeScreen` fails under **both** standard `RedefineClasses` (`JVMTI_ERROR_UNSUPPORTED_REDEFINITION_METHOD_ADDED = 63`) **and** ART's `com.android.art.class.structurally_redefine_classes` (`JVMTI_ERROR_UNSUPPORTED_REDEFINITION_METHOD_DELETED = 67`) because adding one Kotlin lambda shifts lambda numbering and changes D8's `$r8$lambda$<hash>` names, which ART sees as deleted methods. Adding a `LocalGraph` field (`var hotProbe by signal(7)`) works only via `structurally_redefine_classes` at a **159.6 ms stop-the-world heap walk** (37× slower than `InMemoryDexClassLoader`), and deleting/renaming a field always fails.
3. **Host compilation is 94% of edit-to-pixels — and splits cleanly into two tiers.** With a warm `K2JVMCompiler` (`-no-jdk`) + cached in-process `D8` daemon, a realistic single-screen file ([MaterialGallery.kt](../../benchmarks/e1/src/main/kotlin/crow/bench/e1/MaterialGallery.kt), 69 lines) already compiles + dexes in **152 ms** (**~185 ms edit-to-pixels**, beating Flutter's typical 250–400 ms). A large 6-screen file (`DemoScreen.kt`, 415 lines) takes **~440–640 ms** in `K2JVMCompiler.exec()` because `ANALYZE` (50.5% of K2 time) re-runs FIR on the whole file. Reaching Vite-class **< 100 ms** on large files requires a Tier 2 host daemon built on a persistent Kotlin Analysis API `FirSession` + single-function IR/codegen.

---

## 1. Environment, workload, and method

- **Host:** Apple M1 Pro (8 cores, 16 GB RAM), macOS 27.2, OpenJDK 21.0.2 (Zulu), Gradle 9.9.0, Kotlin 2.4.21, AGP 9.4.1, R8/D8 9.4.14 (`cmdline-tools/latest/lib/r8.jar`), NDK 29.0.14206865.
- **Device:** Android Emulator `Pixel_10_Pro` (`emulator-5554`), `google/sdk_gphone64_arm64/emu64a:17/CE2A.260420.051.A2/16418371:user/release-keys`, Android 17 (API 37), `arm64-v8a`, 1280×2856 @ 480 dpi (override 270 dpi). User build (non-root, matching consumer phones: JVMTI attach works only on debuggable APKs).
- **App & build type:** `:benchmarks:e1`, variant `gapDebug` (`e1-gap-debug.apk`, 9.6 MB, debuggable, unminified), launched into `DemoScreen` (`--es framework demo`).
- **Target file:** [DemoScreen.kt](../../benchmarks/e1/src/main/kotlin/crow/bench/e1/DemoScreen.kt) (415 lines, 6 screens, `NavHost`, 4 generated `LocalGraph` subclasses, `LazyColumn`/`LazyRow`, `For`, `Loading`, `Errored`, `AnimatedVisibility`, `MaterialTheme`, `crow-style`). Compiles to 17 `.class` files (`DemoScreenKt.class` 85.9 KB + 4 `$Local` classes + 1 suspend lambda + 11 private route/model classes), desugaring to 112 classes in DEX (including 106 D8 lambda classes) and 236 methods on `DemoScreenKt`.
- **Single-screen reference file:** [MaterialGallery.kt](../../benchmarks/e1/src/main/kotlin/crow/bench/e1/MaterialGallery.kt) (69 lines, 1 screen, 2 `.class` files, 16.8–17.3 KB DEX), measured on the host to separate fixed compiler overhead from file-size scaling.
- **Four edits tested in `HomeScreen`:**
  - **Edit 1 (body-only text):** modify `"Footer: stays below the branch"` on line 213 (`DemoScreen.kt:213`).
  - **Edit 2 (add static node):** insert `Text("Added static line", style = Body)` before the footer (no new lambda, no new state).
  - **Edit 3 (add lambda):** insert `Text("Added clickable", style = Body, modifier = Modifier.clickable { taps++ })` (adds a Kotlin lambda).
  - **Edit 4 (add `LocalGraph` state):** add `var hotProbe by signal(7)` at the top of `HomeScreen` and `Text("Hot probe: $hotProbe", style = Body)` (adds a field, `get$hotProbe`, `set$hotProbe`, and a direct binding to `DemoScreenKt$HomeScreen$Local`).

### Caveats (read before quoting)

- Emulator numbers are measured on SwiftShader / host virtualization. Host compile + D8 timings reflect an Apple M1 Pro; real-device on-device remount and ART class verification times (especially on mid-range ARM cores like the Snapdragon 695) will be higher than on M1-emulated arm64, though the *ratios* between JVMTI stop-the-world redefinition and `InMemoryDexClassLoader` will remain large.
- During early exploratory runs, parallel agent Gradle builds raised host load above 100 and introduced multi-second outliers. All numbers in the summary tables below come from the quiet-host runs (load average ~5–6 for Benchmark A and `HostQuietBench`; ~20 declining to ~6 during the v3 on-device run).
- Throwaway harness code (C JVMTI agent `libcrow_redefine.so`, `HotReloadAgent.kt`, and temporary hooks in `E1Activity.kt`/`DemoScreen.kt`) was used only to collect these measurements and reverted cleanly.

---

## 2. Baseline: full incremental build + install + restart

Measured on a quiet host after one warmup build (Gradle 9.9 daemon, configuration cache reused, Kotlin daemon warm), 5 runs of Edit 1 in `DemoScreen.kt`:

| Step (`gapDebug`, n=5) | Median | Min | p90 | Max |
|---|---:|---:|---:|---:|
| `gradle :benchmarks:e1:assembleGapDebug` | **2,171.6 ms** | 1,467.6 ms | 2,260.3 ms | 2,610.5 ms |
| `adb install -r -t e1-gap-debug.apk` (9.6 MB) | **343.2 ms** | 296.5 ms | 556.2 ms | 649.8 ms |
| `am start -W` cold launch (wall / `TotalTime`) | **1,778.4 ms** / **1,605 ms** | 1,451.5 ms | 1,799.8 ms | 1,859.5 ms |
| **Total edit → first frame** | **4,157.6 ms** | **3,895.8 ms** | **4,416.3 ms** | **4,751.6 ms** |
| *Reference:* `gradle :benchmarks:e1:compileGapDebugKotlin` only (n=5) | **1,216.4 ms** | 1,092.3 ms | 1,622.5 ms | 1,968.5 ms |

A Gradle `--profile` capture of an incremental `assembleGapDebug` (2,253 ms total) shows where the 2.2 s goes:

| Gradle task / overhead | Time | Notes |
|---|---:|---|
| Gradle client IPC + config cache restore + 83 `UP-TO-DATE` checks | **~1,031 ms** | Nearly half the build does no compilation |
| `:benchmarks:e1:compileGapDebugKotlin` | **824 ms** | Incremental K2 + `crow-compiler` |
| `:benchmarks:e1:dexBuilderGapDebug` | **179 ms** | Incremental D8 |
| `:benchmarks:e1:mergeProjectDexGapDebug` | **139 ms** | Re-merging project DEX |
| `:benchmarks:e1:packageGapDebug` | **80 ms** | Re-zipping + signing 9.6 MB APK |

Even invoking Gradle *just* for `compileGapDebugKotlin` costs **1.2 s median** (with ~400–600 ms of pure Gradle/daemon ceremony on top of K2), and every `adb install -r` kills the app process, triggers Android 17's brief `PackageUpdateActivity` transition, and forces a ~1.6 s cold start that wipes navigation history and local state.

---

## 3. On-device mechanisms compared

### 3.1 Transport: persistent TCP socket vs `adb push`

Over `adb forward tcp:19876 tcp:19876` with `TCP_NODELAY`:

- **TCP round-trip ping** (20 runs): median **1.74 ms** (min **1.21 ms**, p90 **8.11 ms**).
- **Streaming 99.7 KB delta DEX** over the open socket (10 runs): median **0.63 ms** (min **0.18 ms**, p90 **1.60 ms**).
- **`adb push` of 115 KB `.dex`** to `/data/local/tmp` (5 runs): median **24.76 ms** (range **23.38–40.12 ms**) — **39× slower** than a persistent socket because every push spawns a process and opens a new `adbd` sync stream.

### 3.2 Android Studio-style Apply Changes (JVMTI on ART API 37)

We compiled a pure-C arm64 JVMTI agent (`libcrow_redefine.so`, 45 KB, linking only `liblog.so`, `libdl.so`, `libc.so`), packaged it in `jniLibs/arm64-v8a/`, and attached it inside the debuggable app via `Debug.attachJvmtiAgent("libcrow_redefine.so", null, ctx.classLoader)` (one-time attach: **17.64 ms**; second session: **24.03 ms**).

**ART API 37 extensions observed via `GetExtensionFunctions` (19 total):**

- `com.android.art.class.structurally_redefine_classes`
- `com.android.art.class.is_structurally_modifiable_class`
- `com.android.art.classloader.add_to_dex_class_loader_in_memory`
- `com.android.art.classloader.add_to_dex_class_loader`
- `com.android.art.class.get_class_loader_class_descriptors`

**Hard requirement discovered live:** ART's `RedefineClasses` and `structurally_redefine_classes` reject multi-class DEX buffers with `JVMTI_ERROR_ILLEGAL_ARGUMENT (103)`:

```text
FAILURE TO REDEFINE Unable to perform redefinition of 'Lcrow/bench/e1/DemoScreenKt;':
Expected 1 class def in dex file but found 112
```

Every redefined class must be passed its own single-class-def DEX (produced by D8's `DexFilePerClassFileConsumer` with `combineSyntheticClassesWithPrimaryClass() = false`).

**Empirical capability matrix on Android 17 (API 37) ART:**

| Edit in `HomeScreen` | Standard `RedefineClasses` | ART `structurally_redefine_classes` | Verbatim ART diagnostic |
|---|---|---|---|
| **Edit 1:** body-only string change (`Footer`, n=10) | **Accepted (`err=0`)** · median **56.2 ms** (53.3–67.5 ms) | **Accepted (`err=0`)** · median **51.2 ms** (42.8–69.4 ms) | Accepted; runtime hit `NoClassDefFoundError` on D8 synthetic class name mismatch (`DemoScreenKt$39` vs APK's `DemoScreenKt$$ExternalSyntheticLambda39`)¹ |
| **Edit 2:** add static `Text(...)` (no lambda) | **Accepted (`err=0`)** · **52.0 ms** | **Accepted (`err=0`)** · **40.2 ms** | Same as Edit 1 |
| **Edit 3:** add `Modifier.clickable { taps++ }` | **REJECTED (`err=63`, `METHOD_ADDED`)** · 0.92 ms | **REJECTED (`err=67`, `METHOD_DELETED`)** · 2.45 ms | Std: `Total number of declared methods changed from 238 to 240`. Struct: `Method '$r8$lambda$4LV5mzqVV2liVeBVx6nxKblMj6E' missing!` |
| **Edit 4:** add `var hotProbe by signal(7)` (`LocalGraph` field + accessors) | **REJECTED (`err=64`, `SCHEMA_CHANGED`)** · 2.04 ms | **Accepted (`err=0`)** · **159.62 ms** | Std: `Unknown field 'hotProbe' (sig: I) added!`. Struct: resized live `$Local` instances via stop-the-world heap walk |
| *Deleting/renaming a `var by signal(...)` or method* | **Rejected** (`err=64` / `67`) | **Rejected** (`err=64` / `67`) | ART structural redefinition is strictly additive-only (no removed fields/methods, no superclass/interface changes) |

¹ When D8 splits synthetics (`combineSyntheticClassesWithPrimaryClass() = false`), it generates `DemoScreenKt$39`-style names instead of AGP's `DemoScreenKt$$ExternalSyntheticLambda39`. Making JVMTI work reliably requires matching the base APK's exact D8 synthetic naming *and* injecting brand-new synthetic classes via `add_to_dex_class_loader_in_memory`. Even then, Edit 3 proves ART still rejects any Kotlin lambda insertion that shifts synthetic method hashes.

**Why JVMTI is a bad fit for Crow:**

1. **Routine Kotlin UI edits fail.** Adding a single `clickable { }`, `forEach { }`, `derived { }`, or reactive prop expression inserts a lambda into `DemoScreenKt`, shifting Kotlin's `$lambda$N` numbering and D8's `$r8$lambda$<hash>` names. Even ART's structural redefinition rejects this as `METHOD_DELETED (67)`.
2. **Slow stop-the-world safepoints.** Body-only redefinition takes **51–56 ms** on device (vs **2.7 ms** for `InMemoryDexClassLoader`), and adding one `LocalGraph` field jumps to **159.6 ms** while ART pauses all threads and rewrites heap references.
3. **NDK/ABI & API fragmentation.** Requires shipping native `.so` agents per ABI (`arm64-v8a`, `x86_64`, `armeabi-v7a`) and relies on non-standard ART extension IDs (API 30+ for structural redefinition).

### 3.3 Dynamic DEX loading at runtime (`InMemoryDexClassLoader`)

Instead of mutating loaded classes in place, we stream a merged delta `.dex` (99.7 KB for all `DemoScreenKt*.class`, including its `$Local` and synthetic lambda classes) directly into memory and load the new version via Android's public `InMemoryDexClassLoader` (API 26+, zero disk I/O, exempt from Android 14+ W^X read-only file restrictions for `DexClassLoader`).

**Two real JVM/ART constraints discovered live:**

1. **`InMemoryDexClassLoader` is `final` (cannot be subclassed).** To achieve child-first loading for delta classes while delegating everything else (`BackStack`, `LNode`, `UiScope`, `DemoRoute`, `DemoTheme`) to the app's `PathClassLoader`, we pass a 10-line **barrier parent `ClassLoader`** into `InMemoryDexClassLoader(ByteBuffer.wrap(dexBytes), barrier)`: the barrier throws `ClassNotFoundException` for delta class prefixes (forcing `InMemoryDexClassLoader.findClass` to load them from the delta DEX) and delegates all other names to `appParent`.
2. **Runtime-package `IllegalAccessError` on Kotlin `private` top-level classes.** On the first attempt, invoking the reloaded `DemoScreenKt.HomeScreen` threw:
   ```text
   java.lang.IllegalAccessError: Illegal class access: 'crow.bench.e1.DemoScreenKt'
   attempting to access 'crow.bench.e1.DemoTheme'
   (declaration of 'crow.bench.e1.DemoScreenKt' appears in .../Anonymous-DexFile@....jar)
   ```
   Kotlin compiles top-level `private` classes (`private class DemoTheme`, `private sealed interface DemoRoute`, `private data class Fruit`) to **package-private** JVM classes. Under JVMS §5.3, two classes share a runtime package only when they share both package name *and* defining `ClassLoader`. Widening those helper classes to `internal` (which Kotlin compiles to `public` in bytecode — exactly what a dev-mode compiler pass would do for `private` top-level types) resolved the error completely.

**Measured results on `emulator-5554` (10 runs Edit 1 + structural Edits 2–4 + 5 full-root runs):**

Before running the reload sequence, we mutated `HomeScreen`'s `LocalGraph` state to `expanded = true, taps = 42` (plus layout-measured `cardWidth = 1198, cardHeight = 275`).

| Metric (selective `HomeScreen` region remount, n=10, Edit 1) | Median | Min | p90 | Max |
|---|---:|---:|---:|---:|
| Socket receive (99.7 KB DEX over `adb forward` TCP) | **0.6 ms** | 0.2 ms | 1.6 ms | 5.5 ms |
| `InMemoryDexClassLoader` + `loadClass` + `Method` lookup | **2.7 ms** | 0.9 ms | 5.3 ms | 10.2 ms |
| `LocalGraph` state snapshot + rehydrate (included in remount) | **0.6 ms** | 0.4 ms | 2.9 ms | 6.1 ms |
| `owner.dispose()` + `region.clear()` + remount `HomeScreen` + `flush()` | **19.0 ms** | 7.9 ms | 22.1 ms | 23.5 ms |
| First drawn frame (`onDraw` complete) | **2.9 ms** | 2.5 ms | 16.1 ms | 17.1 ms |
| **Total on-device time (`recv + load + remount + frame`)** | **27.9 ms** | **11.9 ms** | **37.0 ms** | **37.3 ms** |
| **Host-to-host RPC round-trip (`rpc_total`)** | **37.0 ms** | **17.3 ms** | **51.7 ms** | **54.1 ms** |

**All 3 structural edits succeeded with `ok = true` and zero state loss:**

| Structural edit | DEX size | `dex_load_ms` | `remount_ms` | `first_frame_ms` | `rpc_total` | Verified live `LNode` output & `LocalGraph` state |
|---|---:|---:|---:|---:|---:|---|
| **Edit 2** (add static `Text`) | 99.8 KB | 3.36 ms | 22.23 ms | 3.07 ms | **36.4 ms** | `footer="Footer: stays below the branch-edit2"`, `expanded=true, taps=42` |
| **Edit 3** (add `clickable { taps++ }`) | 100.1 KB | 4.80 ms | 21.66 ms | 2.78 ms | **34.3 ms** | `footer="Footer: stays below the branch-edit3"`, `expanded=true, taps=42` |
| **Edit 4** (add `var hotProbe by signal(7)` + `Text`) | 100.5 KB | 4.31 ms | 30.40 ms | 2.46 ms | **45.0 ms** | `footer="Footer: stays below the branch-edit4"`, **`hot_probe="Hot probe: 7"`**, **`{cardHeight=275, cardWidth=1198, expanded=true, hotProbe=7, taps=42}`** |

**Selective region remount vs full-root `DemoScreen` remount (n=5):** Full-root remount took nearly identical raw time (`remount_ms` median **19.2 ms**, `first_frame_ms` **4.1 ms**, `rpc_total` **33.9 ms**) *only because* `DemoScreen` starts with just `Home` mounted on its `BackStack`. Full-root remount destroys `BackStack` (throwing the user off `Detail`/`Feed`/`Form` back to `Home`), resets `DemoTheme` dark mode, discards keep-alive covered screens, and resets `LazyColumn` scroll positions — none of which happens under selective component-region remount.

---

## 4. The real bottleneck: host compilation and dexing

On `DemoScreen.kt`, **~94% of edit-to-pixels time is spent on the host** turning `.kt` into `.dex`. We built a standalone warm JVM harness (`K2JVMCompiler` 2.4.21 + `crow-compiler.jar` + in-process `R8/D8` 9.4.14 with a pre-opened `ArchiveClassFileProvider` for `android.jar`) and measured quiet-host timings across file sizes and flags (10 runs each after 4 warmup runs):

| Host pipeline (quiet M1 Pro, n=10 unless noted) | K2 compile median (min / p90) | D8 median (min / p90) | **Host total median (min / p90)** | Output DEX |
|---|---:|---:|---:|---:|
| Cold fresh JVM (`K2JVMCompiler` + in-process D8, `DemoScreen.kt`, n=1) | 4,603 ms | 1,317 ms | **5,920 ms** | 115.0 KB |
| CLI `d8` subprocess on `DemoScreen.kt` classes (n=5) | — | **3,993 ms** | — | 115.0 KB |
| Warm `K2JVMCompiler -no-jdk` + in-memory D8 (`DemoScreen.kt`, 415 lines, `invokedynamic`) | **521.2 ms** (433.8 / 779.1) | **126.9 ms** (95.3 / 220.4) | **642.4 ms** (544.6 / 999.5) | 99.1 KB |
| Warm `K2JVMCompiler -no-jdk -Xlambdas=class` + D8 `disableDesugaring` (`DemoScreen.kt`, 415 lines) | **602.9 ms** (503.9 / 749.2) | **101.3 ms** (57.0 / 134.9) | **704.2 ms** (582.1 / 880.0) | 96.8 KB |
| Warm `K2JVMCompiler -no-jdk` + in-memory D8 (`MaterialGallery.kt`, 69 lines, `invokedynamic`) | **140.1 ms** (133.3 / 150.0) | **18.2 ms** (15.6 / 33.3) | **157.9 ms** (148.9 / 173.4) | 17.3 KB |
| Warm `K2JVMCompiler -no-jdk -Xlambdas=class` + D8 `disableDesugaring` (`MaterialGallery.kt`, 69 lines) | **143.5 ms** (126.8 / 194.2) | **9.2 ms** (7.6 / 10.2) | **151.8 ms** (134.6 / 203.7) | 16.8 KB |

*Note on C2 JIT warmup:* During the longer `HotReloadDriver` v3 session (35+ consecutive compiles in one JVM), `DemoScreen.kt` K2 median dropped further to **367.9 ms** (min **313.3 ms**) and D8 dropped to **75.5 ms** (min **60.8 ms**), bringing host total to **~443 ms** (~480 ms edit-to-pixels end-to-end).

### Where K2 spends its time (`-Xreport-perf`, 45 cumulative compiles, 11,800 lines)

| Phase | Cumulative time | Share | What it does |
|---|---:|---:|---|
| `INIT` | 610 ms | **2.9%** | Environment setup (`-no-jdk` eliminated ~2.4 s of JDK 21 module scanning) |
| `ANALYZE` (FIR) | 10,605 ms | **50.5%** | Re-parses & resolves the entire file + reads binary metadata from classpath JARs (21,795 reads = 943 ms) |
| `TRANSLATION to IR` | 3,118 ms | **14.9%** | FIR → Kotlin IR for all functions in the file |
| `IR LOWERING` | 3,079 ms | **14.7%** | Kotlin JVM IR lowerings + `crow-compiler` (`UiScopeLowering`) |
| `BACKEND` | 3,576 ms | **17.0%** | ASM JVM bytecode generation for all classes in the file |

### What this tells us about hitting Vite (< 100 ms) and Flutter (~150–400 ms)

- **Cost scales almost linearly with the amount of code compiled.** `DemoScreen.kt` (415 lines, 6 screens) is 6× larger than `MaterialGallery.kt` (69 lines, 1 screen) and takes ~4× longer in K2 (`521 ms` vs `140 ms`) and ~7–11× longer in D8 (`101–127 ms` vs `9–18 ms`), with a ~60 ms fixed per-call floor in `K2JVMCompiler.exec()`.
- **Tier 1 (persistent JVM daemon calling `K2JVMCompiler -no-jdk` + in-process `D8`)** uses only public compiler CLI/D8 APIs, requires zero Kotlin compiler internals, and already hits **~185 ms edit-to-pixels** on a typical single-screen file (`MaterialGallery.kt`: 152 ms host + ~30 ms device) and **~480–680 ms** on a 415-line 6-screen file (`DemoScreen.kt`).
- **Tier 2 (sub-100 ms even on 400+ line files)** attacks the 50.5% `ANALYZE` + whole-file `IR`/`BACKEND` cost directly: keep a persistent Kotlin Analysis API (`KaSession` / `FirSession`) with the classpath pre-indexed in memory, diff the PSI/FIR to find the single modified `@Ui` function (e.g., `HomeScreen`), and run FIR→IR→`crow-compiler`→ASM→D8 on **only that function** (~2–5 KB DEX). Extrapolating from the linear scaling above (~1.1 ms/line K2 + ~0.15 ms/line D8 minus the 60 ms `exec()` teardown), a 40–100 line component should compile + dex in **~40–90 ms**, yielding **~70–125 ms edit-to-pixels** on device.

---

## 5. Architecture sketch: Crow Live

Crow's execution model makes state-preserving hot reload dramatically simpler than Compose's: components run once at mount, UI positions are already anchored by `UiRegion` (`NodeRegion`), lifetimes are owned by `Owner`, and local state lives in named `LocalGraph` fields and `SignalNode`s rather than positional indices in a gap-buffer slot table.

### 5.1 Selective region remount (dev-only shell / body split)

In release builds, Crow compiles `@Ui` functions with zero per-component owners or regions. In **dev builds only** (`-P plugin:crow:hotReload=true`), `crow-compiler` splits each non-inline `@Ui` function into two pieces:

1. **Stable shell** (stays in the base APK's `PathClassLoader`, never reloaded unless its signature changes):
   - Opens a `UiRegion` (`val region = $ui.openRegion()`, reusing [NodeRegion](../../crow-ui/src/main/kotlin/crow/ui/Components.kt#L121-L223) with its zero-size anchor).
   - Creates a `HotOwner(parent = currentOwner(), componentKey, instancePath)`.
   - Captures the incoming `(raw, Prop<T>?)` arguments in a `HotSlot` registered with `HotRegistry` (unregistered via `onCleanup`).
   - Dispatches to `HotRegistry.bodyOf(componentKey)` to mount into `region.scope`.
2. **Reloadable body** (`Foo$HotBody`, emitted as its own top-level class so it can be replaced cleanly from a delta DEX via the barrier `InMemoryDexClassLoader`).

```kotlin
// Conceptual dev-mode lowering of: @Ui fun HomeScreen(@Once stack: BackStack<DemoRoute>)
fun HomeScreen(stack: BackStack<DemoRoute>, `$ui`: UiScope) {
    HotRuntime.mount(
        key = "crow.bench.e1.DemoScreenKt.HomeScreen(Lcrow/runtime/BackStack;)V",
        scope = `$ui`,
        args = arrayOf(stack), // live Prop<T>/IntProp getters captured verbatim!
        defaultBody = DemoScreenKt$HomeScreen$HotBody.INSTANCE,
    )
}
```

**Why Crow's prop ABI makes selective remount free of parent re-execution:** Because dynamic arguments arrive as live getters (`Prop<T>`, `IntProp`, `LocalSlot`), `HotSlot` captures those exact getter objects at mount. When `Child` is edited and reloaded, `HotSlot.remount()` invokes the new `Child$HotBody` with the **same live getters** — `Parent` does not need to re-run, and any bindings `Child` rebuilds re-attach seamlessly to `Parent`'s signals or `LocalGraph` slots.

**Reload algorithm (runs in one `batch { }` on the main thread):**

1. Load delta DEX in a fresh barrier `InMemoryDexClassLoader`; register updated `HotBody` instances in `HotRegistry` for each changed `componentKey`.
2. Query `HotRegistry` for all live `HotSlot`s matching `changedKeys`. **Deduplicate top-down** by walking `HotOwner.parent`: if both `Parent` and `Child` changed, skip `Child`'s slots (remounting `Parent` mounts the new `Child` automatically).
3. For each root affected `HotSlot`:
   a. **Snapshot** state from `slot.owner` and its descendant `HotOwner`s into a `HotStateSnapshot` keyed by declaration path.
   b. **Teardown:** `slot.owner.dispose()` (cancels effects/coroutines, unregisters bindings & descendant `HotSlot`s — while skipping disposal of *retained* stateful instances like `TextState`/`BackStack` that are being handed across!) and `slot.region.clear()` (removes only this component's `LNode`s before its anchor, keeping sibling order intact).
   c. **Remount** with `HotHydrationScope(snapshot)` active on the thread: create fresh `HotOwner`, call new `HotBody.invoke(args, slot.region.scope)`.
   d. **Commit:** `flush()` applies any hydrated dirty bits before Crow UI measures, lays out, and draws only the dirty subtree on the next vsync.

### 5.2 Carrying state over by declaration identity

Following RFC §6.8, every stateful declaration is addressed by a **name-based structural path** (never an ordinal, which shifts on edits):

```text
statePath = componentInstancePath / structuralPath / declarationName
  where structuralPath includes:
    - NavHost entry id:    nav#<entry.id>
    - For / Lazy item key: for#<siteName>:<itemKey>
    - uiSwitch branch:     when#<siteName>:<branchIndex>
    - Hook call-site val:  hook#<valName>
```

For example, inside `DemoScreen.kt`:
- `HomeScreen`'s `var taps by signal(0)` → `.../nav#1/HomeScreen/taps`
- Each fruit row's `var taps by signal(0)` inside `For(fruits, key = { it.id })` → `.../nav#1/HomeScreen/for#fruits:1/taps`, `...:2/taps`, `...:3/taps`
- Two stacked `DetailScreen(1)` and `DetailScreen(2)` routes → `.../nav#2/DetailScreen/taps` vs `.../nav#3/DetailScreen/taps` (no collision).

Crow holds five distinct kinds of runtime state; each has a clear transfer rule:

| State kind (examples in `DemoScreen.kt`) | Where it lives today | Hot-reload transfer rule |
|---|---|---|
| **1. `LocalGraph` fields** (`expanded`, `taps`, `cardWidth`, `cardHeight` in `HomeScreen`) | Plain fields on `DemoScreenKt$HomeScreen$Local` (`Owner` child) | **Value transfer via generated table (RFC §6.3 rule 5).** Compiler emits `slotDescriptors()` (`name`, JVM/Kotlin type descriptor, bit) + `readSlot(bit)` / `writeSlot(bit, v)` in dev mode. Before initial bindings run on remount, matching `(name, type)` slots copy the prior value instead of the initializer. |
| **2. Dynamic `SignalNode`s** (`var saves by signal(0)` inside `Column { }`, `For` row `taps`, `val name = signal("")`) | Unowned `SignalNode` (currently not registered on `Owner`) | **Value transfer with fresh subscribers.** In dev mode, compiler rewrites `signal(init)` in `@Ui` bodies to `hotSignal(key = "<name>", init = { init })`, registering `(key, node)` on the enclosing `HotOwner`. On remount, copy `current` into a fresh `SignalNode` if types match (fresh subscriber list prevents leaking links to disposed nodes). |
| **3. Stateful objects** (`BackStack`, `TextState`, `LazyListState`, `DemoTheme`, `StateHolder` / `scoped { }`, `QueryClient`) | Plain `val`s or context values | **Instance retention.** Copying fields isn't enough — `TextState` holds undo stacks & IME selection, `BackStack` holds `NavEntry`s & pending `ResultLauncher`s, `QueryClient` holds in-flight requests. Retain the *same object instance* by key via `hotRetain(key) { ... }` (auto-inserted by compiler for `TextState`, `BackStack`, `LazyListState`, `scoped`, and `@HotRetain` types) and suppress its `onCleanup` disposal while a hot-reload transaction is active. |
| **4. Derived values, bindings, effects, `renderEffect`** (`val x by { }`, `Text(...)`, `renderEffect`) | `DerivedNode`, `BindingNode`, `EffectNode` | **Always dispose and recreate.** They are pure projections of state; recreating them guarantees new expressions and dependencies take effect immediately on the first frame. |
| **5. Top-level `Context`s vs styles** (`LocalTheme` vs `FilledButton`, `Heading`) | Static fields on `DemoScreenKt` | **Intern `Context` identity; reload style `val`s.** Reloading `DemoScreenKt` in a child `ClassLoader` runs `<clinit>` and creates a brand-new `Context` object, breaking `LocalTheme.current` lookup against a parent provider! Dev mode interns `contextOf(...)` by FQN in `HotContextRegistry` so identity stays stable, while top-level `style { }` / `TextStyle` / color `val`s re-evaluate freely so visual edits apply immediately. |

**Handling edits to initial values (`var count by signal(0)` → `var count by signal(10)`):** Store `(initialSnapshot, currentValue)` per dev-mode slot. If `currentValue == oldInitial && newInitial != oldInitial` (the user hasn't interacted with the state, and edited the default), adopt `newInitial`; if `currentValue != oldInitial` (the user interacted with it), preserve `currentValue`.

### 5.3 What `crow-compiler` needs to emit in dev mode

Gated behind `-P plugin:crow:hotReload=true` (**completely off in release builds — zero release APK/runtime overhead**):

1. **Stable component keys:** `fqName + signatureHash` on every non-inline `@Ui` function.
2. **Shell / `$HotBody` split:** stable shell function in the original facade class + separate reloadable `$HotBody` class taking `(args: Array<Any?>, scope: UiScope)`.
3. **Visibility widening:** widen top-level `private` classes, properties, and helper functions in UI files to `public` in dev bytecode so child `InMemoryDexClassLoader` bodies never hit `IllegalAccessError` against parent-loaded types (`DemoTheme`, `DemoRoute`, `Fruit`).
4. **`LocalGraph` metadata table (RFC §6.3 rule 5):** `slotDescriptors()`, `readSlot(bit)`, `writeSlot(bit, value)`, plus checking `HotHydrationScope` at field initialization before direct bindings attach (eliminating any 1-frame flash of default values).
5. **Keyed state hooks:** lower local `signal(init)` → `hotSignal("name", { init })`, stateful constructors (`TextState`, `BackStack`, `scoped`) → `hotRetain("name") { ... }`, `contextOf(...)` → `hotContext("fqn") { ... }`, and pass stable site names to `uiSwitch` and `For`.
6. **Disable cross-file `@InlineUi` inlining in dev mode** (keep same-file or built-in container inlining like `Box`/`Row`/`Column` only when not edited, or track inline callers in the host daemon's dependency graph) so editing a design-system component reloads cleanly without recompiling every screen.
7. **Optional `-Xlambdas=class` in dev mode:** skips D8 `invokedynamic` desugaring, cutting small-file D8 time in half (`18.2 ms → 9.2 ms` on `MaterialGallery.kt`).

### 5.4 Risks, failure modes, and automatic fallback rules

| Risk / scenario | What breaks if ignored | Mitigation / fallback rule |
|---|---|---|
| **Component signature / `@Once` change** | Shell's `args` array no longer matches `$HotBody` parameters (`ClassCastException` / `IndexOutOfBoundsException`) | Component key includes signature hash; host daemon detects changed signature, recompiles callers in the dependency graph, and escalates remount to the parent `HotSlot` (or full restart if activity entry point changed). |
| **Data/model class schema edit** (`Fruit`, `DemoRoute`, `DemoTheme` fields/constructors) | Live instances in `BackStack` or `Signal` still have the parent `ClassLoader`'s `Class` → `ClassCastException` if child `ClassLoader` defines a duplicate `Class` | Barrier `ClassLoader` **never** overrides non-`@Ui` data/model/holder classes. Host daemon diffs bytecode of non-`@Ui` classes; any structural change triggers an automatic fallback to full incremental build + restart (with clear toast/log explaining why). |
| **In-flight `Transition`, `action { }`, or exit ghosts** | Disposing an owner mid-transition or mid-action can orphan a `Transition` hold (`isPending` stuck true) or leave a ghost `LNode` attached | Run reloads at a quiescent frame boundary outside `Runtime.flushing`: cancel running `NavTransition` / `AnimatedVisibility` ghosts cleanly, finish or revert active `action`s, then snapshot & remount in a single `batch { }`. |
| **ClassLoader memory growth over long dev sessions** | Every reload creates a new `InMemoryDexClassLoader`; any lambda stored in a long-lived singleton or `BackStack.resultLauncher` pins the old `ClassLoader` in heap | Disposing `HotOwner` cleans up `LNode` listeners, effects, coroutines, and `resultLauncher` registrations so old `ReloadDexClassLoader`s are GC'd. Document singleton-callback pinning and add a periodic dev-mode warning if > 20 old loaders stay live after GC. |
| **Lost IME focus & scroll position on remount** | Disposing `TextFieldNode` drops `InputConnection` and hides the keyboard; disposing `LazyListNode` resets scroll offset | Retain `TextState` and `LazyListState` instances via `hotRetain`; restore focus in `FocusManager` by `TextState` identity after remount so typing continues uninterrupted across reloads. |
| **Editing top-level styles/constants in another file** | `FilledButton` or `MaterialTheme` tokens edited in `Buttons.kt` won't trigger `HomeScreen` unless tracked | Host daemon maintains a lightweight file-level import/reference reverse graph and marks `HotSlot`s of dependent files for remount. |
| **Gradle / resource / dependency changes** | `R.java`, `AndroidManifest.xml`, new Maven deps, or `build.gradle.kts` edits aren't handled by single-file K2 | Host daemon watches Gradle build files and `res/`; on change, invokes Gradle and refreshes its cached classpath + `ArchiveClassFileProvider`s. |

---

## 6. Recommended approach

**Build Crow Live on `InMemoryDexClassLoader` (barrier pattern) + Dev-Mode Compiler Shell/Body Split + Persistent Host Dev Daemon — not JVMTI.**

Roll it out in two phases so usable hot reload ships early and reaches Vite-class speed cleanly:

1. **Phase A — Working end-to-end hot reload (~180–680 ms, zero Kotlin compiler internals):**
   - Add dev-mode compiler flag (`hotReload=true`) in `crow-compiler`: shell/`$HotBody` split, top-level `private` visibility widening, `LocalGraph` debug transfer table, `hotSignal`/`hotRetain`/`hotContext` lowering.
   - Add `crow-live` (dev-only Android library, never in release): `HotRegistry`, `HotSlot`, barrier `InMemoryDexClassLoader`, TCP agent on `adb forward`.
   - Ship a persistent JVM host watcher (`crow dev`) that extracts the Gradle classpath once on startup, keeps `K2JVMCompiler -no-jdk` + `crow-compiler` + in-process `D8` (`r8.jar`, cached `android.jar`) warm, and streams delta DEX bytes on file save.
   - Expected edit-to-pixels: **~185 ms** on single-screen files, **~480–680 ms** on 400-line multi-screen files (6–22× faster than incremental Gradle + install + restart, with full state preservation).
2. **Phase B — Sub-100 ms Vite-class hot reload:**
   - Replace `K2JVMCompiler.exec()` in the host daemon with a persistent Kotlin Analysis API `FirSession` + single-function IR/codegen pipeline so editing one `@Ui` function compiles and dexes *only* that function (~40–90 ms host + ~25–35 ms device = **~70–125 ms** regardless of file size).
   - Add multi-file reverse-dependency remounting, `FocusManager` IME continuity, and automatic fallback detection on data-class schema changes.

---

## 7. Open questions for design review

1. **Should `HotSlot` wrap *every* non-inline `@Ui` function or only file-top-level / `@Ui` screen/component functions?** Wrapping tiny leaf components (`Text`, `Circle`) adds unnecessary `NodeRegion` anchors in dev mode; skipping `@Ui` functions in pre-compiled library modules (`crow-ui`, `crow-material3`) unless editing those modules keeps dev trees lean.
2. **How should `LocalGraph` handle `var`s declared inside `@OnceContent` container lambdas (`Column { var saves by signal(0) }`)?** Today `UiScopeLowering.planLocals` only lowers top-level statements of `@Ui` functions; `saves`, `canSave`, `wifi`, `page`, `fruits`, `broken`, `banner` in `HomeScreen` are dynamic `SignalNode`s. Supporting `hotSignal` on *all* `signal()` calls inside `@Ui` bodies (not just `LocalGraph` fields) is essential so those 8 signals survive reloads too.
3. **Initial-value edits vs user-mutated state:** Is the `(oldInitial == currentValue)` heuristic the right default, or should edited initializers always require an explicit "Hot Restart" keybinding (Flutter's model) to avoid surprises when a counter happens to be back at `0`?
4. **Desktop (Phase 3) symmetry:** Desktop targets Kotlin/Native (no JVM/ART `ClassLoader`). Should `HotRegistry` and the compiler's stable state keys live in portable `crow-runtime` so future desktop hot reload (dynamic library / `.dylib` swap or JVM preview host) shares the exact same state-transfer protocol?
5. **Kotlin Analysis API stability (Phase B):** `org.jetbrains.kotlin.analysis.api` evolves across Kotlin minor releases. Should Phase A ship first with stock `K2JVMCompiler` (stable CLI API) and benchmark real-app file sizes (Pokédex, multi-module apps) before committing to Analysis API maintenance?

---

## Appendix: Raw measurements

All measurements collected 2026-11-22 on Apple M1 Pro (8 cores, 16 GB RAM, macOS 27.2, JDK 21.0.2, Gradle 9.9.0, Kotlin 2.4.21, R8/D8 9.4.14) and `Pixel_10_Pro` emulator (`emulator-5554`, Android 17 / API 37, `arm64-v8a`), `:benchmarks:e1` `gapDebug`.

### A. Full incremental build + install + cold start (`DemoScreen.kt` Edit 1, quiet host)

```json
{
  "full_runs": [
    {"run": 1, "assemble_ms": 1467.6, "install_ms": 649.8, "start_wall_ms": 1778.4, "am_total_ms": 1605, "e2e_ms": 3895.8},
    {"run": 2, "assemble_ms": 2171.6, "install_ms": 343.2, "start_wall_ms": 1451.5, "am_total_ms": 1360, "e2e_ms": 3966.3},
    {"run": 3, "assemble_ms": 2260.3, "install_ms": 296.5, "start_wall_ms": 1859.5, "am_total_ms": 1674, "e2e_ms": 4416.3},
    {"run": 4, "assemble_ms": 2610.5, "install_ms": 341.4, "start_wall_ms": 1799.8, "am_total_ms": 1685, "e2e_ms": 4751.6},
    {"run": 5, "assemble_ms": 1973.7, "install_ms": 556.2, "start_wall_ms": 1627.7, "am_total_ms": 1484, "e2e_ms": 4157.6}
  ],
  "gradle_compileGapDebugKotlin_only_ms": [1622.5, 1092.3, 1169.1, 1968.5, 1216.4]
}
```

### B. Runtime DEX load (`InMemoryDexClassLoader`, selective `HomeScreen` region remount, 10 runs Edit 1 + 3 structural edits)

```text
# Edit 1 (body-only, 99,664 B DEX; state preserved: expanded=true, taps=42, cardWidth=1198, cardHeight=275)
run=1  k2=763.8ms  dex=207.5ms  recv=1.60ms  dex_load=10.18ms  state=6.10ms  remount=8.41ms   frame=17.07ms  rpc=51.7ms  e2e=1023.0ms
run=2  k2=713.4ms  dex=163.7ms  recv=1.39ms  dex_load=5.27ms   state=0.87ms  remount=19.13ms  frame=2.93ms   rpc=54.1ms  e2e=931.1ms
run=3  k2=825.7ms  dex=171.9ms  recv=5.51ms  dex_load=3.09ms   state=0.65ms  remount=15.96ms  frame=2.46ms   rpc=37.9ms  e2e=1035.5ms
run=4  k2=613.4ms  dex=163.8ms  recv=0.18ms  dex_load=0.87ms   state=0.44ms  remount=7.90ms   frame=2.96ms   rpc=17.3ms  e2e=794.5ms
run=5  k2=595.8ms  dex=137.2ms  recv=0.40ms  dex_load=4.67ms   state=2.94ms  remount=22.14ms  frame=3.80ms   rpc=42.9ms  e2e=775.9ms
run=6  k2=596.3ms  dex=173.4ms  recv=0.32ms  dex_load=2.38ms   state=0.62ms  remount=15.26ms  frame=2.77ms   rpc=36.1ms  e2e=805.8ms
run=7  k2=625.9ms  dex=117.0ms  recv=0.74ms  dex_load=1.27ms   state=0.47ms  remount=18.84ms  frame=16.10ms  rpc=42.9ms  e2e=785.8ms
run=8  k2=568.7ms  dex=130.1ms  recv=0.53ms  dex_load=3.14ms   state=0.45ms  remount=19.52ms  frame=2.65ms   rpc=34.3ms  e2e=733.1ms
run=9  k2=536.7ms  dex=117.3ms  recv=0.82ms  dex_load=1.69ms   state=0.45ms  remount=23.51ms  frame=2.78ms   rpc=34.1ms  e2e=688.2ms
run=10 k2=530.4ms  dex=154.2ms  recv=0.42ms  dex_load=2.01ms   state=0.56ms  remount=20.26ms  frame=2.51ms   rpc=32.4ms  e2e=717.0ms

# Structural edits (all ok=true, expanded=true, taps=42 preserved)
EDIT2_STATIC_TEXT       k2=531.7ms  dex=109.2ms  bytes=99760   recv=0.44ms  dex_load=3.36ms  state=0.74ms  remount=22.23ms  frame=3.07ms  rpc=36.4ms  e2e=677.3ms
EDIT3_NEW_LAMBDA        k2=518.4ms  dex=112.4ms  bytes=100136  recv=0.27ms  dex_load=4.80ms  state=0.73ms  remount=21.66ms  frame=2.78ms  rpc=34.3ms  e2e=665.1ms
EDIT4_NEW_LOCAL_SIGNAL  k2=509.9ms  dex=105.5ms  bytes=100540  recv=0.50ms  dex_load=4.31ms  state=0.82ms  remount=30.40ms  frame=2.46ms  rpc=45.0ms  e2e=660.4ms  (hotProbe=7 rendered)

# Full-root DemoScreen remount (5 runs)
root=1  k2=1284.3ms  dex=129.6ms  recv=0.37ms  dex_load=0.95ms  remount=14.17ms  frame=3.13ms  rpc=23.4ms
root=2  k2=594.2ms   dex=136.1ms  recv=1.17ms  dex_load=3.61ms  remount=19.97ms  frame=4.09ms  rpc=36.6ms
root=3  k2=565.7ms   dex=110.2ms  recv=7.46ms  dex_load=2.44ms  remount=19.25ms  frame=8.73ms  rpc=49.3ms
root=4  k2=586.6ms   dex=97.7ms   recv=1.48ms  dex_load=1.71ms  remount=22.48ms  frame=3.47ms  rpc=33.9ms
root=5  k2=670.6ms   dex=152.6ms  recv=0.31ms  dex_load=0.75ms  remount=7.90ms   frame=4.67ms  rpc=17.8ms
```

### C. JVMTI redefinition on ART API 37 (10 runs standard + 10 runs structural + capability matrix)

```text
ATTACH_JVMTI: attach_ms=17.64ms  structural=true (com.android.art.class.structurally_redefine_classes)
ADB_PUSH_115KB (5 runs): [40.12, 26.08, 24.76, 24.49, 23.38] ms (median=24.76ms)
TCP_PING (20 runs): median=1.74ms (min=1.21ms, p90=8.11ms)

# Standard RedefineClasses — Edit 1 (78,348 B single-class DEX for DemoScreenKt, jvmti_err=0)
apply_ms (n=10): [67.52, 64.18, 55.99, 54.74, 53.76, 53.28, 65.90, 55.97, 56.48, 56.82] (median=56.2ms)

# ART structurally_redefine_classes — Edit 1 (78,352 B single-class DEX for DemoScreenKt, jvmti_err=0)
apply_ms (n=10): [69.43, 49.94, 42.84, 51.32, 55.91, 43.02, 50.52, 51.05, 55.96, 61.01] (median=51.2ms)

# Capability matrix (DemoScreenKt + DemoScreenKt$HomeScreen$Local)
EDIT2_STATIC_TEXT       std: err=0  (52.02ms) | struct: err=0  (40.22ms)
EDIT3_NEW_LAMBDA        std: err=63 (0.92ms)  | struct: err=67 (2.45ms)
EDIT4_NEW_LOCAL_SIGNAL  std: err=64 (2.04ms)  | struct: err=0  (159.62ms)
```
