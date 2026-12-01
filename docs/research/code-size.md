# E2 Code-Size Analysis: Why Crow's DEX Is 0.79× Compose, Not 0.75×

**Date:** 2026-11-22 · **Commit:** `90e28ee` · **Benchmark:** `benchmarks/e2` (35% dynamic arguments) · **Tools:** `apkanalyzer dex packages --defined-only`, `dexdump -d` (build-tools 37.0.0), [breakdown.py](../../benchmarks/e2/breakdown.py)

Crow's E2 app-code size is **270.2 KB** against Compose's **339.7 KB** (**0.795×**), missing the Phase 0 gate of **≤ 0.75×** (≤ 254.8 KB) by **15.4 KB** (and missing the restated app-class gate of ≤ 1.0× at 166 vs 140 classes, and the original method-count gate of ≤ 0.8× at 575 vs 493 methods).

Disassembling the R8 release DEX reveals why:

1. **Crow's component bodies are 4.3× smaller than Compose's** (36.6 KB vs 155.9 KB), and its framework is **24× smaller** (33.1 KB vs 783.1 KB).
2. **The excess is concentrated in four specific codegen shapes**, not general framework overhead:
   - **Dual-slot call-site bloat inside `Screen*` (95.1 KB):** 61% of `Screen*` instruction bytes (57.6 KB) are `move/from16` register shuffles (22.1 KB), `IntSlot` allocations (19.2 KB), and `const/16 #0` null/zero placeholders (16.3 KB) driven by 2× wider parameter lists (up to 36 registers) competing with 5 live thunk-table registers.
   - **Boxed `Signal<Int>` in thunk tables (49.7 KB) and `onClick` lambdas (22.9 KB):** `check-cast Number` + `Number.intValue()` consumes **18.1 KB** (44% of thunk-table instruction bytes) and prevents R8 from collapsing Crow's 750 `onClick = { state.value++ }` switch cases (22.9 KB vs Compose's 2.5 KB with `MutableIntState` — a **+20.4 KB** gap on its own).
   - **121 unmergeable per-component `Prop.get()` classes (49.1 KB method bytes + 27.3 KB class/field metadata = 76.4 KB in DEX):** 73% of Crow's 166 app classes and 86% of all fields in the APK (2,027 of 2,361) exist for each component's single dynamic `Text("c$k " + ...)` expression, which captures both `raw` and `getter` (up to 34 fields per class).
   - **A measurement pitfall in `app_code.py` (+3.5 KB, +21 methods):** R8 merged 21 framework/stdlib static methods (`flush`, `trackRead`, `fuseClickable`, `read*Prop`, etc.) into `e2.app.ScreensKt`, inflating Crow's reported app code from **266.7 KB (0.785×)** to **270.2 KB (0.795×)**.

Adding primitive signals (`IntSignal`) with direct-signal pass-through alone is projected to save **~23–28 KB** structurally (and **~43–48 KB** on E2 including `onClick` R8 parity), dropping Crow to **~0.65–0.67× Compose** — well below the 0.75× gate.

---

## 1. Whole-APK, DEX, and R8 `measure` vs `release` Comparison

Both apps were built from the default 35%-dynamic catalog (`python3 -I benchmarks/e2/generate.py 0.35`) in both `measure` (R8 full mode + `-dontobfuscate`) and `release` (R8 full mode + obfuscation).

| Build | APK | `classes.dex` (raw) | `classes.dex` (zip) | Classes | Methods | Fields | Method bytes (`M d`) | Class bytes (`C d`) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Crow `measure` | 162.0 KB | 408.4 KB | 142.2 KB | 280 | 857 | 2,361 | 299.8 KB | 337.2 KB |
| Crow `release` | 160.0 KB | 390.4 KB | 140.1 KB | 276 | 855 | 2,361 | 300.3 KB | 337.5 KB |
| Compose `measure` | 1,034.6 KB | 1,644.1 KB | 749.9 KB | 1,499 | 6,970 | 5,239 | 1,122.7 KB | 1,240.3 KB |
| Compose `release` | 1,002.4 KB | 1,482.6 KB | 723.0 KB | 1,448 | 6,935 | 5,238 | 1,121.2 KB | 1,236.6 KB |

### R8 Notes and Measurement Pitfalls

1. **`-dontobfuscate` does not inhibit R8 lambda merging or optimization.** Earlier reviews (e2-structural-fix-gemini.md) wondered whether keeping names in `measure` blocked R8's horizontal class merging. It does not: Crow `measure` vs `release` has almost identical class count (280 vs 276), method count (857 vs 855), field count (2,361 vs 2,361), and method bytecode (299.8 vs 300.3 KB). The 18.0 KB raw DEX reduction (2.1 KB compressed) in `release` is almost entirely shorter obfuscated identifiers in the DEX string pool.
2. **Reverse R8 class merging in `e2.app.ScreensKt` (attribution pitfall in `app_code.py`).** [E2.md](../benchmarks/E2.md) already handled R8 moving Compose's `ComponentsKt`/`ScreensKt` into `kotlin.ResultKt`. In Crow, R8 did the opposite: it merged **21 framework and stdlib static methods (3.48 KB)** into `e2.app.ScreensKt` — including `flush()` (1,256 B), `getJavaObjectType` (369 B), `toDuration` (295 B), `fuseClickable` (203 B), `trackRead` (173 B), `runTasks` (140 B), `fusePaddingHV$default` (127 B), `read{Boolean,Float,Int,Long}Prop` (228 B total), `unsubscribe`/`subscribe`/`notifySubscribers` (269 B), `coerceIn`/`dispatchSizeChanges`/`renderEffect`/`handleError`/`areEqual`/`durationOfMillis`/`signal$default`. Because `app_code.py` counts every method owned by `e2.app.*` (except `MainActivity`), these 3.48 KB and 21 methods are billed to Crow's app code.
3. **Class and field metadata are invisible to `app_code.py`.** `app_code.py` sums only `M d` (method bytes). In `classes.dex`, Crow's `e2.app` class-level total is **301.2 KB** (`C d`), which is **30.8 KB** higher than its method sum (270.4 KB incl. `MainActivity`). Almost all of that 30.8 KB (**27.3 KB**) is DEX `field_id_item` / `class_def` overhead for the **2,027 capture fields** across Crow's 121 lone `Prop.get()` lambda classes (Compose's `e2.app` has 24.4 KB of class/field metadata, mostly its 114 restart lambdas).

---

## 2. Package and Framework Breakdown (`measure`)

### Crow (`e2-crow-measure.apk`)

| Package | Class bytes (`C d`) | Methods | Classes | Notes |
|---|---:|---:|---:|---|
| `e2.app` | 301.2 KB | 579 | 168 | App code + 3.5 KB of R8-merged framework methods in `ScreensKt` |
| `crow.ui.node` | 16.0 KB | 101 | 18 | `LNode` 7.5 KB, `CrowView` 4.1 KB, `TextNode` 1.2 KB |
| `crow.signals` | 7.3 KB | 84 | 28 | `DerivedNode` 1.4 KB, `ReactionNode` 0.8 KB, `SignalNode` 0.7 KB, `Owner` 0.5 KB |
| `crow.ui` | 5.2 KB | 42 | 15 | `ComponentsKt` 1.0 KB, `NodeRegion` 0.6 KB, `setContent` 0.4 KB |
| `kotlin.*` (all subpackages) | 5.8 KB | 42 | 45 | `ClassReference`, `Duration`, `FunctionReferenceImpl`, `Pair`, function interfaces |
| `crow.motion` | 0.9 KB | 2 | 1 | `Spring` (0.9 KB) — retained in an animation-free app via `LNode` style/motion hooks |
| `crow.runtime` | 0.7 KB | 5 | 3 | `uiSwitch` and runtime glue |
| `android.window` | 0.2 KB | 2 | 2 | Predictive back callback stubs |
| **Total** | **337.2 KB** | **857** | **280** | **Framework + stdlib (incl. merged): 33.1 KB method bytes** |

### Compose (`e2-compose-measure.apk`, top packages)

| Package | Class bytes (`C d`) | Methods | Classes | Notes |
|---|---:|---:|---:|---|
| `kotlin` | 303.9 KB | 236 | 15 | Contains Compose's R8-merged `Component*`/`Screen*` (296.7 KB) inside `kotlin.ResultKt` |
| `androidx.compose.ui.*` | 350+ KB | 2,100+ | 400+ | `platform` 93.7 KB, `node` 75.4 KB, `text` 41.1 KB, `unit` 17.7 KB, `semantics` 14.9 KB, ... |
| `androidx.compose.runtime*` | 94.3 KB | 555 | 108 | `runtime` 69.8 KB, `runtime.snapshots` 24.5 KB |
| `e2.app` | 67.5 KB | 315 | 141 | 114 restart lambdas (62.0 KB), 25 `onClick` lambdas (4.1 KB), outlines, `MainActivity` |
| `androidx.collection` | 54.1 KB | 365 | 42 | Scatter maps, mutable lists, etc. |
| `kotlinx.coroutines` | 28.8 KB | 264 | 59 | |
| Other (`androidx.core`, `lifecycle`, `emoji2`, `kotlin.collections`, ...) | 340+ KB | 3,000+ | 730+ | |
| **Total** | **1,240.3 KB** | **6,970** | **1,499** | **Framework + stdlib: 783.1 KB method bytes** |

---

## 3. App-Code Breakdown: Crow vs Compose (`measure`, 35% Dynamic)

Every method byte in `e2-crow-measure.apk` and `e2-compose-measure.apk` attributed by semantic role (reproducible via `python3 -I benchmarks/e2/breakdown.py <apk> --disassemble`):

| Category | Crow KB | Crow methods | Crow classes | Compose KB | Compose methods | Compose classes |
|---|---:|---:|---:|---:|---:|---:|
| `Screen*` bodies | **95.13** | 28 | (in `ScreensKt`) | **139.49** | 30 | (in `ResultKt`) |
| `ScreenAt` (+ inlined `Screen27`/`29` in Crow) | **6.68** | 3 | 2 | **1.34** | 1 | (in `ResultKt`) |
| `Component*` / `Component*$default` bodies | **36.61** | 144 | (in `ScreensKt`) | **155.85** | 149 | (in `ResultKt`) |
| Thunk tables (`boolean`/`long`/`float`/`int`/`ref` + `<init>`) | **49.98** | 33 | 6 | — | — | — |
| Component lone `Prop.get()` lambdas (`get` + `<init>`) | **49.08** | 261 | 121 | — | — | — |
| Component restart lambdas (`invoke(Composer, Int)` + `<init>`) | — | — | — | **39.44** | 246 | 114 |
| `onClick` lambdas (`{ state.value++ }` / `{ state.intValue++ }`) | **22.90** | 50 | 25 | **2.44** | 50 | 25 |
| `uiSwitch` (`if (boolProp) Text("on")`): selectors + branches | **5.64** | 22 | 11 | — | — | — |
| R8 `ExternalSyntheticOutline` | **0.69** | 13 | 1 | **1.09** | 17 | 1 |
| R8-merged framework methods in `e2.app.ScreensKt` (!) | **3.48** | 21 | (in `ScreensKt`) | — | — | — |
| **Reported App Code (`app_code.py`)** | **270.18** | **575** | **166** | **339.66** | **493** | **140** |
| **True App Code (excl. merged framework)** | **266.70** | **554** | **166** | **339.66** | **493** | **140** |

*Note: in Crow, R8 inlined 6 components (45, 69, 80, 94, 95, 118) and 2 screens (27, 29 into `ScreenAt`'s `uiSwitch` branch lambda `ScreensKt$$ExternalSyntheticLambda4.invoke`).*

---

## 4. Deep Dive Into Crow's Top Four Contributors

### 4.1 `Screen*` Bodies — 95.1 KB (35% of App Code)

Disassembling all 28 `Screen*` methods (94.33 KB of DEX instructions; 3.48 KB average per screen) shows that **61% of `Screen*` is dual-slot call-site overhead**:

| Instruction Category in `Screen0..28` | Bytes | Share | Insns | Why it exists |
|---|---:|---:|---:|---|
| Register moves (`move/from16`, `move-object/from16`, ...) | **22.08 KB** | 23.4% | 5,761 | Packing up to 36-register `invoke-static/range` calls around 6 long-lived values (`state` + 5 thunk tables in `v0..v11`) |
| `IntSlot` allocations (`new-instance` + `invoke-direct`) | **19.17 KB** | 20.3% | 3,926 | 1,963 `new IntSlot(table, id)` allocations (~10 B each, plus ~4–5 KB of slot-id `const`s below) |
| Zero/null constants (`const/4`, `const/16 #0`) | **16.32 KB** | 17.3% | 4,708 | `null` getter for every static arg, `0`/`null` raw placeholder for every dynamic arg, both for omitted defaults |
| Non-zero int constants (slot ids, `$default` masks, static ints/bools) | **13.47 KB** | 14.3% | 3,698 | Slot IDs (`~4–5 KB`), `$default` bitmasks, and static literals |
| `onClick` & thunk-table allocations | **8.30 KB** | 8.8% | 1,701 | 6.94 KB for 700+ `onClick` lambdas + 1.37 KB for 5 thunk tables × 28 screens |
| Static `Long` / `Float` / `String` constants | **10.47 KB** | 11.1% | 1,920 | Actual static argument values |
| `Component*` calls (`invoke-static/range` / `invoke-static`) | **4.07 KB** | 4.3% | 695 | The calls themselves |
| Other (`Column` setup, `return-void`) | **0.45 KB** | 0.5% | 94 | |

R8 already merged all 5 thunk-table interfaces (`RefTable`, `IntTable`, `FloatTable`, `BooleanTable`, `LongTable`) into the same 5 `ScreensKt$$ExternalSyntheticLambda*` classes, yet each `Screen` still allocates **5 separate table instances** (with 5 different `$r8$classId` bytes) and keeps all 5 live in `v1..v9` for the entire method. Combined with 22–36 parameter `Component*$default` signatures, every `invoke-static/range` lands above `v15`, forcing 4-byte `const/16` and `move/from16` instructions throughout.

### 4.2 Thunk Tables — 49.7 KB (18.4% of App Code)

R8 merged the 30 screens' thunk tables into **6 classes** (27 table methods: 6 `boolean`, 6 `int`, 5 `float`, 5 `long`, 5 `ref`), totaling **49.70 KB** (41.31 KB instructions + 8.39 KB `packed-switch` payloads):

| Table kind | Insn bytes | Total bytes | `SignalNode.getValue()` calls | Bytes / entry (insns) | Expression in E2 |
|---|---:|---:|---:|---:|---|
| `boolean(int)` | 12.13 KB | 13.86 KB | 424 | 29.3 B | `state.value > 3` |
| `long(int)` | 8.54 KB | 10.24 KB | 340 | 25.7 B | `0xFF000000L + state.value` |
| `float(int)` | 8.11 KB | 9.76 KB | 327 | 25.4 B | `state.value.toFloat()` |
| `int(int)` | 8.01 KB | 9.68 KB | 327 | 25.1 B | `state.value` |
| `ref(int)` | 4.52 KB | 6.17 KB | 343 | 13.5 B | `"v" + state.value` |

Disassembling the instruction bytes reveals two striking facts:

- **43.9% of thunk-table instruction bytes (18.12 KB) is `Signal<Int>` unboxing** (`check-cast Number` + `Number.intValue()` + `move-result`). Notice that `ref(int)` (`"v" + state.value`, which appends `Object` without unboxing) is only **13.5 B/entry**, whereas `int`/`float`/`long`/`boolean` are **25–29 B/entry**!
- **`int(int)` (9.68 KB, 327 entries) exists solely to wrap bare `state.value`.** Passing a signal directly when the argument is just `signal.value` would eliminate the entire `int` table and its 327 `IntSlot` allocations.

*(Honest E2 caveat: R8 did not deduplicate identical `packed-switch` arms in the thunk tables, so all ~1,761 entries repeat 5 expressions. We keep that distinction clear in the proposals below so we don't confuse generator-flattering deduplication with real-app savings.)*

### 4.3 Per-Component Lone `Prop.get()` Lambdas — 49.1 KB Method Bytes / 76.4 KB DEX Total (73% of App Classes)

Each `ComponentK` has one dynamic expression, `Text("c$k " + p0.toString() + ... + pN.toString())`. Because it is a single entry, it does not get a thunk table and instead becomes a standalone `Prop<String>` lambda (`ComponentsKt$$ExternalSyntheticLambda*`):

- **121 classes** out of 166 app classes (**73%**).
- **49.08 KB** of method bytecode: **31.2 KB** in `get()` (121 methods) + **17.7 KB** in `<init>` (139 constructors).
- **2,027 instance fields** (86% of all 2,361 fields in the entire APK!) costing an extra **27.3 KB** of DEX class/field metadata.

Why couldn't R8 merge them? Because each `ComponentK` has a different parameter count (4–20) and rotating type tuple, and each lambda captures **both** `raw` and `getter` for every parameter it reads — up to **34 fields** per lambda (vs Compose's restart lambdas, which capture only the ~18 raw values).

Inside `Component0$default`, disassembly also caught a minor compiler bug in **conditional liveness**: on the static path (`if (p0$p == null)`), the copied expression still emits `readProp(p0, p0$p)`, generating a dead `if-eqz v5` + `invoke-virtual IntSlot.get()` immediately after proving `v5 == null`.

### 4.4 `onClick` Lambdas — 22.9 KB in Crow vs 2.5 KB in Compose (+20.4 KB R8/Boxing Gap)

This is the single most surprising finding in the disassembly. Both apps have the exact same 750 `onClick` lambdas (25 per screen × 30 screens), and R8 horizontally merged both into **25 classes** of 30 cases each:

- **Compose (`ScreensKt$$ExternalSyntheticLambda10.invoke()`, 52 B, 11 code units):**
  Because Compose uses `MutableIntState` (`state.intValue++`), R8 outlined `state.intValue++` into a single `invoke-static {v2, v3}, Outline.m(1, state)` call. With every switch arm reduced to one call + `return Unit`, R8 **collapsed the entire 30-case `packed-switch` into a single 52-byte body** (25 × 52 B = **1.3 KB** body + **1.2 KB** `<init>` = **2.5 KB**).
- **Crow (`ScreensKt$$ExternalSyntheticLambda10.invoke()`, 890 B, 430 code units — 17× larger):**
  Because Crow uses boxed `Signal<Int>` (`state.value++`), each switch arm contains `invoke-virtual SignalNode.getValue() → check-cast Number → invoke-static Outline.m(v0, 1, v2) → sget-object Unit → return-object`. That extra `getValue()` + `check-cast` exceeded R8's switch-case deduplication threshold, so R8 left all **30 identical arms** uncollapsed in all **25 classes** (25 × 890 B = **22.3 KB** body + **0.6 KB** `<init>` = **22.9 KB**).

That **+20.4 KB** gap alone is larger than the entire 15.4 KB distance between 0.795× and 0.75× — though we must treat the R8 switch-collapse portion honestly as a benchmark-parity effect (real apps have distinct click handlers), while the underlying `Signal<Int>` boxing cost is real everywhere.

---

## 5. Ranked Reduction Proposals

Proposals are ranked by **structural value to real apps + impact on E2**, with E2-specific R8 effects separated from real-app savings.

| Rank | Proposal | Est. E2 savings (35%) | Est. E2 classes / methods | Real-app value | Complexity / risk |
|---:|---|---:|---:|---|---|
| **1** | **Primitive signals (`IntSignal`, etc.) + direct-signal prop pass-through** | **23–28 KB** structural (**43–48 KB** w/ `onClick` R8 parity) | −0 cls / −5 methods | **High** (zero boxing, zero `IntSlot` alloc on `Comp(count)`) | Medium (`crow-signals` + compiler) |
| **2** | **Single combined `ThunkTable` per UI function (1 instance instead of 5)** | **5–9 KB** (register pressure + allocs) | −0 cls / −0 methods | **High** (4 fewer objects per screen mount, lower reg pressure) | Low–Medium (compiler + 1 runtime interface; verify under R8) |
| **3** | **Single-slot ABI for reference props (`Any?` carrying `T` or `Prop<T>`)** | **6–10 KB** (20% `String` params in E2; +~5 KB field metadata) | −0 cls / −0 methods | **Very High** (real apps are 60–80% ref params: halves call arity & capture fields) | High (ABI change; needs `Prop` marker/disjointness rule) |
| **4** | **1-branch `uiIf(scope, BooleanProp, @Ui () -> Unit)`** | **~3.4 KB** | **−7 cls / −15 methods** | **High** (eliminates selector closure on every `if (flag) { ... }`) | Low (1 runtime fn + `lowerUiWhen` special case) |
| **5** | **Per-function thunk-table expression deduplication** | **20–45 KB** on E2 *(inflated)*; **3–8 KB** realistic | −0 cls / −0 methods | **Medium** (real screens repeat `theme.*`, `isEnabled`, `uiState.loading`) | Low (structural IR equality in `planTables`) |
| **6** | **Fix dead `readProp` null-check in conditional-liveness static path** | **~1–2 KB** | −0 cls / −0 methods | **Low–Medium** (cleaner bytecode, faster static mount) | Trivial (mark `rawReads` in static copy) |
| **7** | **Fix `app_code.py` attribution (exclude R8-merged framework methods)** | **3.5 KB** *(accounting)* | −0 cls / **−21 methods** | Measurement accuracy | Trivial (`benchmarks/e2/app_code.py`) |

### Proposal Details & R8 Caveats

1. **Primitive signals (`IntSignal`, `LongSignal`, `FloatSignal`, `BooleanSignal`) + direct-signal pass-through:**
   - Implement `IntSignal : Read<Int>, IntProp` (and siblings) so `state.intValue` / `intSignal(0)` avoids `Integer` boxing — matching Compose's `MutableIntState` in `e2/generate.py`.
   - In `UiScopeLowering.visitCall`, recognize a bare signal read (`arg` is `signal.value` on a `Signal<T>` / `IntSignal` whose receiver implements the required `Prop` / `*Prop`) and pass the signal directly as the getter argument instead of emitting a thunk-table entry + `*Slot` object.
   - **Savings breakdown (E2 35%):**
     - Eliminates `int(int)` table (**−9.7 KB**, −6 methods) and 327 `IntSlot` call-site allocations (**−3.8 KB**).
     - Eliminates `check-cast Number` + `intValue()` on remaining ~1,091 `boolean`/`long`/`float` table entries (**−10 to −14 KB**).
     - Restores R8 switch-collapse parity on `onClick = { state.intValue++ }` (**−20 KB** on E2; smaller ~2–5 KB on real apps with distinct handlers).
   - **Total:** **23–28 KB** structural, **43–48 KB** on E2.

2. **Single combined `ThunkTable` per UI function:**
   - Replace the 5 separate table lambdas (`$tableRef`, `$tableInt`, `$tableFloat`, `$tableBoolean`, `$tableLong`) with one `UiTable` (or multi-interface SAM/local class) per UI function that needs ≥ 2 entries across all kinds.
   - Frees 4 live low registers across all 25 component calls in `Screen*`, reducing `move/from16` spilling (currently 22.1 KB) and removing 120 table allocations (1.1 KB).
   - **R8 caveat:** As [E2.md](../benchmarks/E2.md#after-local-state-fusion-and-pooled-scopes) showed with the scope cursor, R8's register allocator can react unpredictably to live-range changes. Measure per-screen DEX before keeping. (Also check whether one `UiTable` class per screen prevents R8 from merging screens' tables as effectively as the 6 merged classes today — if so, keep the generated table implementing a single shared interface with default methods so R8 can still horizontally merge across screens!)

3. **Single-slot ABI for reference-typed props (`Any?`):**
   - Today every `String` or object prop takes `(raw: T?, getter: Prop<T>?)` — two parameters, two registers at every call site, and two capture fields in every closure.
   - For any reference type `T` that cannot be a `Prop<*>` (final types like `String`, data classes, enums, `TextStyle`, `Shape`, `ImageSource` — the vast majority of real-app props), a single `Any?` parameter can hold either the static `T` or the live `Prop<T>`, read via `if (x is Prop<*>) x.get() as T else x as T`.
   - **Why it matters beyond E2:** E2 only has 20% `String` params (~6–10 KB saved), so this won't move E2 dramatically on its own, but in real apps (like the Pokédex or Material 3 components) 60–80% of parameters are reference types. Halving their call-site arity and lambda capture fields directly attacks both `Screen*` register shuffling and the 2,027-field capture bloat.
   - **Risk:** Needs careful handling for `T = Any` / open interfaces that could theoretically implement `Prop<*>` (fall back to dual-slot for non-final/unsealed interfaces or wrap in an internal `PropCarrier` marker).

4. **1-branch `uiIf(scope, BooleanProp, @Ui () -> Unit)`:**
   - In `UiScopeLowering.lowerUiWhen`, when an `if (cond) { body }` has a single branch and no `else`, lower to `uiIf($ui, condProp, { scope -> body })`.
   - When `cond` is a forwarded `Boolean` prop (`if (p2) Text("on")` — true for all 144 E2 components!), pass `p2$p` directly (or `if (p2) body()` when `p2$p == null`!). This removes all 7 selector lambda classes (**−2.5 KB**, −14 methods) and simplifies the 4 branch-content classes by removing `Integer` boxing and `if (index == 0)` (**−0.9 KB**).

5. **Per-function thunk-table expression deduplication:**
   - In `planTables`, deduplicate structurally identical pure expressions (same IR tree, same free symbols) *within the same UI function* so they share one table `id`.
   - Honest note: on E2 this collapses ~1,400 entries to ~120 (**−20 to −45 KB**), which flatters the generator's 5 repeated expressions. On real screens, repeated `theme.*` / `isEnabled` / `uiState.*` reads across sibling widgets realistically save ~15–30% of table entries (**~3–8 KB** on a 30-screen app). Do **not** use this alone to declare the E2 gate met.

6. **Fix dead `readProp` check in conditional-liveness static path:**
   - In `UiScopeLowering.visitCall` (lines 1475–1481), when creating `copy` for the static branch of `conditionallyLive`, add all `IrGetValue` reads of `props` inside `copy` to `rawReads` so they read the raw parameter directly instead of emitting a dead `if (p$p != null) p$p.get() else p`. Saves ~1–2 KB and removes dead branches on every small component.

### Note on `@InlineUi` and the 1.0× App-Class Gate

- **`@InlineUi` is not the lever for E2 code size.** [E2.md](../benchmarks/E2.md#next) currently lists `@InlineUi` next, but as inlineui-gemini.md showed, inlining multi-node bodies *increases* DEX size, and outlined mount + `targetBuf` only applies to verbatim pass-through parameters — not E2's transformed `Text("c$k " + p0 + ... + p17)`.
- **App class count (166 vs 140 = 1.19×):** Proposals 1 + 2 + 4 bring DEX bytes well under `0.75×` (projected **~215–230 KB = 0.63–0.68×** structurally, or **~195–210 KB = 0.57–0.62×** with `onClick` R8 parity), and drop app classes from **166 → 159** (−7 `uiSwitch` selector classes). Closing the remaining 19-class gap to Compose's 140 classes is entirely about the **121 unmergeable lone `Prop.get()` classes** (vs Compose's 114 unmergeable restart lambdas). Because each of those 121 classes is already 1:1 with a unique component signature (just like Compose's 114 restart lambdas), Crow only has 7 more component-bound classes than Compose (121 vs 114) — the rest of the 26-class gap is the 6 thunk-table classes + 11 `uiSwitch` classes + 2 `ScreenAt` classes! Eliminating the 7 `uiSwitch` selector classes (Proposal 4) and the 25 vs 25 `onClick` classes leaves Crow at **159 vs 140** (1.14×); getting ≤ 140 requires either merging the 4 `uiSwitch` branch classes / 6 thunk tables further or avoiding standalone `Prop.get()` classes (e.g., via a shared `Array<Any?>` capture or single-slot ref props letting R8 merge more components with identical arities).

---

## 6. Reproduce

```bash
python3 -I benchmarks/e2/generate.py 0.35
gradle :benchmarks:e2-crow:assembleMeasure :benchmarks:e2-compose:assembleMeasure :benchmarks:e2-crow:assembleRelease :benchmarks:e2-compose:assembleRelease
python3 -I benchmarks/e2/breakdown.py benchmarks/e2-crow/build/outputs/apk/measure/e2-crow-measure.apk --disassemble
python3 -I benchmarks/e2/breakdown.py benchmarks/e2-compose/build/outputs/apk/measure/e2-compose-measure.apk
```
