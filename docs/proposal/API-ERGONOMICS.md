# Crow UI API Ergonomics: Familiar Surface, Better Core

> **Status:** Approved & implemented (`feat/compose-ergonomics`).
> **Scope:** `crow-ui` (`crow.ui.*`) public authoring surface vs Jetpack Compose and coding-agent ergonomics.

---

## 1. Design Principle: "Familiar Surface, Better Core"

Every Kotlin Android developer — and every coding agent trained on modern Android code — arrives with deep Jetpack Compose muscle memory. When Crow uses a *different* name for the *same* concept without a meaningful ergonomic or performance win, two bad things happen:

1. **Agents hallucinate non-existent APIs** (e.g. `Row(gap = 10.dp, alignment = Alignment.Center)`, `Modifier.rounded(8.dp)`, `Column(Modifier.verticalScroll(state))`, `Spacer(Modifier.height(12.dp))`, `Text("Hi", fontSize = 16.sp)`).
2. **Developers spend extra effort** translating familiar layouts into an unfamiliar dialect.

At the same time, Crow's run-once model enables different ergonomics — zero recomposition, concise `signal()` state, flat `Modifier.weight()`/`align()` without `ColumnScope`/`RowScope` wrappers, zero-allocation fused modifiers, and compiler-enforced reactivity (`CR1001`–`CR1003`).

This gives a crisp three-rule policy for `crow.ui`:

| Rule | Meaning | Examples |
|---|---|---|
| **1. Match Compose where Compose is good** | Keep exact parameter names, modifier names, and concepts when Compose's surface is already clean and idiomatic. | `Box(contentAlignment)`, `Column(verticalArrangement, horizontalAlignment)`, `Row(horizontalArrangement, verticalAlignment)`, `Arrangement.spacedBy`, `Modifier.clip(RoundedCornerShape(8.dp))`, `Spacer(Modifier.height(8.dp))`, `Modifier.verticalScroll(state)` |
| **2. Leverage Crow's run-once model where it simplifies authoring** | Keep Crow's simpler signal-based ergonomics and document every intentional difference clearly. | `var x by signal(0)` (no `remember`/`mutableStateOf`), `val y by { x * 2 }` (no `derivedStateOf`), flat `Modifier.weight()`/`align()` (no `RowScope`/`ColumnScope` wrappers, enables zero-alloc modifier fusing), direct live props, `Row` defaulting to `Alignment.CenterVertically`, `Spacer(12.dp)` shorthand, `LazyColumn` homogeneous overload + `pinnedHeader`/`stickyHeader`/`empty` |
| **3. Zero competing dialects** | Never keep two overlapping APIs for the same layout concern (especially exploratory prototype dialects like `feat/desktop-ade`'s `crow-desktop`). | Retire `Box(center = true)` in favor of `Box(contentAlignment = Alignment.Center)`. Do **not** port `feat/desktop-ade`'s `gap`/`alignment`/`rounded`/`ScrollColumn` dialect into `crow-ui`. |

---

## 2. ABI-Verified Audit: `crow-ui` vs Jetpack Compose & Prototype Drift

Every signature below is verified against `crow-ui/api/android/crow-ui.api` on `main`.

### 2.1 Root Cause of Agent Hallucinations: `feat/desktop-ade` Prototype Drift

The exploratory `crow-desktop` module on branch `feat/desktop-ade` invented a separate UI dialect that diverged from both Compose and `crow-ui`. Crow is Android-only on `crow-ui` (no desktop target), so the retired `crow-desktop` dialect must **never** be promoted or referenced as Crow API:

| Hallucinated / Prototype (`feat/desktop-ade`) | Actual `crow-ui` API on `main` |
|---|---|
| `Row(gap = 10.dp, alignment = Alignment.Center)` | `Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically)` |
| `Column(gap = 8.dp, arrangement = ..., alignment = ...)` | `Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.Start)` |
| `Box(alignment = Alignment.Center)` | `Box(contentAlignment = Alignment.Center)` |
| `Modifier.Empty` | `Modifier` (companion object is the empty modifier, matching Compose) |
| `Modifier.rounded(8.dp)` | `Modifier.clip(RoundedCornerShape(8.dp))` or `Modifier.background(color, RoundedCornerShape(8.dp))` |
| `Modifier.clip()` *(no-arg)* | `Modifier.clip(RectangleShape)` or `Modifier.clip(RoundedCornerShape(8.dp))` |
| `Modifier.margin(8.dp)` | `Modifier.padding(8.dp)` **before** `.background(...)` (Compose order-dependent chain) |
| `ScrollColumn` / `ScrollRow` | `VerticalScroll` / `HorizontalScroll` (see Decision #4 below for `Modifier.verticalScroll`) |
| `Box(center = true)` *(legacy `@Deprecated` in `crow-ui`)* | `Box(contentAlignment = Alignment.Center)` |

### 2.2 Side-by-Side Surface Audit (`crow.ui.*` vs Jetpack Compose)

| Area | Jetpack Compose | Crow (`crow-ui` today) | Verdict |
|---|---|---|---|
| **`Box`** | `Box(modifier, contentAlignment = Alignment.TopStart, propagateMinConstraints, content)` | `Box(modifier, contentAlignment = Alignment.TopStart, content)` + deprecated `Box(modifier, center = Boolean, content)` | **Aligned** once `center = true` is retired. |
| **`Column`** | `Column(modifier, verticalArrangement = Arrangement.Top, horizontalAlignment = Alignment.Start, content)` | `Column(modifier, verticalArrangement = Arrangement.Top, horizontalAlignment = Alignment.Start, content)` | **100% aligned** (+ better: no `ColumnScope` needed for `.weight()`/`.align()`). |
| **`Row`** | `Row(modifier, horizontalArrangement = Arrangement.Start, verticalAlignment = Alignment.Top, content)` | `Row(modifier, horizontalArrangement = Arrangement.Start, verticalAlignment = Alignment.CenterVertically, content)` | **Better default** (`CenterVertically`), identical param names (see Decision #3). |
| **`FlowRow` / `FlowColumn`** | `FlowRow(modifier, horizontalArrangement, verticalArrangement, itemVerticalAlignment, maxItemsInEachRow, ...)` | `FlowRow(modifier, horizontalArrangement, verticalArrangement, itemVerticalAlignment, maxItemsInEachRow, content)` | **100% aligned.** |
| **`Spacer`** | `Spacer(modifier: Modifier)` | **Missing** (must write `Box(Modifier.height(12.dp)) {}`) | **Gap** → add `Spacer(modifier)` + `Spacer(size: Dp)` / `Spacer(width, height)` (§3.1). |
| **Scrolling** | `Column(Modifier.verticalScroll(state))` / `Row(Modifier.horizontalScroll(state))` | `VerticalScroll(modifier, state) { Column { ... } }` / `HorizontalScroll(...)` | **Gap** → see Decision #4 (`Modifier.verticalScroll` / `horizontalScroll`). |
| **`Text`** | `Text(text, modifier, color, fontSize, fontWeight, textAlign, lineHeight, overflow, softWrap, maxLines, minLines, style)` | `Text(text, style = ..., modifier = Modifier, color = Unspecified, maxLines, minLines, softWrap, overflow)` | **Friction:** `style` precedes `modifier` positionally; no `fontSize`/`fontWeight`/`textAlign` params; `fontSizeSp: Float` instead of `Sp` (§3.2). |
| **Colors** | `@JvmInline value class Color` (`Color.Red`, `color.copy(alpha = 0.5f)`) | Raw ARGB `Int` (`0xFF... .toInt()`, `Unspecified = 0x00000001`) | **Pre-1.0 item** (§3.4); avoid breaking churn right now, evaluate for 1.0. |
| **Shapes & Clip** | `Modifier.clip(RoundedCornerShape(8.dp))`, `Modifier.background(c, shape)`, `Modifier.border(w, c, shape)` | Identical (`RectangleShape`, `CircleShape`, `RoundedCornerShape(dp)` / 4-corner overload) | **100% aligned** (see Decision #2). |
| **Sizing & Padding** | `size`, `width`, `height`, `fillMaxWidth`, `fillMaxHeight`, `fillMaxSize`, `padding`, `widthIn`, `heightIn`, `sizeIn`, `defaultMinSize`, `requiredSize`, `wrapContent*`, `aspectRatio`, `weight`, `align` | Identical names & order-dependent chain semantics — **plus** live reactive `width { dp }`, `height { dp }`, `size({ w }, { h })`, and compile-time zero-alloc fusing. | **Aligned + strictly better.** |
| **Layer & Draw** | `graphicsLayer { }`, `offset { }`, `drawBehind`, `drawWithContent`, `Canvas` | Identical names; `graphicsLayer` / `offset` auto-track signals in layer phase with zero recomposition. | **Aligned + strictly better.** |
| **Lazy Lists & Pagers** | `LazyColumn`, `LazyRow`, `LazyVerticalGrid`, `HorizontalPager`, `VerticalPager` | Same names & DSL (`item`, `items`, `itemsIndexed`, `stickyHeader`), **plus** `pinnedHeader`, `StickyHeaderScope.pushProgress`, `empty {}`, homogeneous overload, `PagerPageScope.pagerScale/pagerParallax`. | **Aligned + strictly better.** |
| **State & Effects** | `remember { mutableStateOf(x) }`, `derivedStateOf`, `LaunchedEffect`, `DisposableEffect` | `var x by signal(0)`, `val y by { ... }`, `effect { }`, `onCleanup { }`, `saved(0)` | **Strictly better** — Crow's core value proposition; never imitate `remember`. |
| **Interaction & Styling** | `MutableInteractionSource` + `collectIsPressedAsState()` | `crow.style.style { pressed { ... } }` + `Interaction` bitmask | **Strictly better** — zero allocation, ~10× less boilerplate. |

---

## 3. Proposed Zero-Allocation Additive APIs (No Breaking Changes)

Once owner sign-off is given, these can land in a small follow-up PR with full ABI dumps (`gradle updateApi`) and zero breakage to existing callers:

### 3.1 `Spacer` (Compose-familiar + strictly better shorthand)

```kotlin
// Compose-identical:
@Ui public fun Spacer(@Once modifier: Modifier)

// Strictly better zero-ceremony shorthands (fusable to a single childless LNode):
@Ui public fun Spacer(@Once size: Dp)
@Ui public fun Spacer(@Once width: Dp = 0.dp, @Once height: Dp = 0.dp)
```

- Eliminates `Box(Modifier.height(12.dp)) {}` and `Box(Modifier.weight(1f)) {}` boilerplate.
- Compiles to a single childless `LNode(LNode.BOX)` with no trailing lambda allocation.

### 3.2 `Sp` Value Class & `Text(...)` Ergonomic Parameters

```kotlin
@JvmInline
public value class Sp(public val value: Float) {
    public companion object {
        public val Unspecified: Sp = Sp(Float.NaN)
    }
}
public val Int.sp: Sp get() = Sp(toFloat())
public val Float.sp: Sp get() = Sp(this)
```

- Add convenience parameters on `Text` (additive overload or defaulted trailing/named params preserving binary compatibility): `fontSize: Sp = Sp.Unspecified`, `fontWeight: FontWeight? = null`, `textAlign: TextAlign? = null`, `lineHeight: Sp = Sp.Unspecified`, `letterSpacing: Sp = Sp.Unspecified`.
- Allows both full design-system styling (`Text("Title", style = MaterialTheme.typography.titleMedium)`) and quick inline tweaks (`Text("Title", fontSize = 18.sp, fontWeight = FontWeight.Bold)`) without constructing a throwaway `TextStyle(...)` at every call site.
- Keep existing `TextStyle(fontSizeSp = ...)` constructor intact for zero breakage, plus a secondary/companion factory accepting `Sp`.

### 3.3 Retire `Box(center = true)`

- `feat/zero-warnings` migrates all ~40 internal/app/test call sites from `Box(..., center = true)` to `Box(..., contentAlignment = Alignment.Center)`.
- Keep the `@Deprecated(level = DeprecationLevel.WARNING, replaceWith = ReplaceWith(...))` overload for one release window, then remove pre-1.0 so neither humans nor agents ever see `center = true`.

### 3.4 Deferred to Pre-1.0 Milestone: `@JvmInline value class Color`

- Typed `Color(val argb: Int)` (zero runtime cost via `@JvmInline`) prevents `Int` overload collisions and enables `color.copy(alpha = 0.5f)` directly in `crow.ui`.
- However, changing `Int` → `Color` touches every color parameter across `crow-ui`, `crow-color`, `crow-material3`, and `crow-lens`. Track this as a dedicated pre-1.0 API polish milestone rather than mixing it with additive ergonomics.

---

## 4. Owner Decisions (Finalized & Implemented)

1. **Main-axis spacing:** **Keep `Arrangement.spacedBy(10.dp)` like Compose.** Do NOT add `gap` to `Row`/`Column`. Pair with `Spacer(Modifier.width(...))` / `Spacer(12.dp)` for one-off gaps.
2. **Corner radius:** **Keep `Shape` (`RoundedCornerShape(8.dp)`, `CircleShape`) like Compose.** Do NOT add `Modifier.rounded(...)`.
3. **`Row` default `verticalAlignment`:** **Changed to `Alignment.Top` like Compose.** Pass explicit `verticalAlignment = Alignment.CenterVertically` when centering children vertically (updated across `crow-material3` and `crow-lens`).
4. **Scrolling:** **Added `Modifier.verticalScroll(state, enabled)` & `Modifier.horizontalScroll(state, enabled)`** directly on `LNode` (zero extra wrapper node, keeping `VerticalScroll` / `HorizontalScroll` working too).

Plus approved additive ergonomics implemented in `crow-ui`:
- `Spacer(modifier: Modifier)` (fused zero-alloc `@FusedTarget("SpacerFused")`) and `Spacer(size: Dp)`.
- `@JvmInline value class Sp` (`16.sp`, `1.5f.sp`, `Sp.Unspecified`), `TextStyle(fontSize: Sp, ...)` factory, and `Text` convenience params (`fontSize`, `fontWeight`, `textAlign`, `lineHeight`, `letterSpacing`) with zero allocation when omitted.

---

## 5. Rollout Plan

1. **Immediate (this PR — `feat/api-ergonomics`):**
   - Land this design proposal (`docs/proposal/API-ERGONOMICS.md`).
   - Add a high-visibility **"Compose → Crow Quick Map (Don't Hallucinate!)"** section to `.agents/skills/crow-core/SKILL.md` and `.agents/skills/crow-core/references/layout-lists-pager.md` so coding agents immediately stop hallucinating `Row(gap = ...)`, `Modifier.rounded(...)`, `Box(center = true)`, etc.
2. **Parallel (`feat/zero-warnings`):**
   - Migrate all ~40 `Box(center = true)` call sites in the repo to `Box(contentAlignment = Alignment.Center)` so internal code stops teaching the deprecated pattern.
3. **Follow-up (after owner sign-off on §4):**
   - Implement approved additive `crow-ui` APIs (`Spacer`, `Sp` + `Text` convenience params, `Modifier.verticalScroll`/`horizontalScroll`, plus any approved choices from §4), add headless + compiler-fusion tests, run `gradle updateApi`, and update `crow-core` skill references to match.
