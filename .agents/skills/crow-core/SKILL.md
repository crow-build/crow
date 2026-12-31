---
name: crow-core
description: >-
  Build reactive UI with Crow's K2-compiled zero-recomposition engine: @Ui, signals
  (signal, val by { }, effect, reaction, saved), CR1001-CR1005 diagnostics, layouts
  (Box, Row, Column, FlowRow, Layout, ScaffoldBase), Modifier, LazyColumn/LazyRow/
  LazyVerticalGrid (reverseLayout/scrollToEnd), HorizontalPager/VerticalPager,
  AnnotatedText/SelectionContainer, TextField, windowInsets()/IME, Image/imageResource,
  Canvas/drawBehind/AGSL ShaderBrush, blur/contentShader/animateBounds/transformable,
  crow-motion (Spring, Animatable, AnimatedVisibility, AnimatedContent, graphicsLayer),
  @CrowApp/ProcessHost, hapticFeedback/NetworkMonitor, NativeView, crow-media
  (CrowPlayer, VideoSurface, MediaSession, TestCrowPlayer), crow-system
  (Notifications, WorkScheduler, Alarms, Foreground, Permissions, and fakes), and
  crow-markdown/agent chat UI (Markdown, StreamingMarkdown, AgentMessage). Use whenever
  writing or debugging Crow UI, lists, animations, shaders, media, Markdown, system
  services, or app entry points.
license: Apache-2.0
metadata:
  framework: crow
  version: "0.1.4"
---

# Crow Core UI & Reactive Engine

Crow keeps Jetpack Compose's authoring feel (`@Ui`, `Column`, `Modifier.padding()`) while compiling reactivity into a SolidJS 2.0–style fine-grained signal graph. **Components run once at mount** — only the exact node properties that read changed signals update. Zero recomposition, zero slot table, zero ViewModels.

## Non-Negotiable Mental Model

1. **Mount once, update properties in place.** A `@Ui fun` builds its nodes and reactive bindings once. If you read a signal into a plain `val` in a `@Ui` body, it is frozen forever (and rejected by `CR1001`).
2. **Derive with `by { }`, never plain `val`.**
   ```kotlin
   var count by signal(0)
   val doubled by { count * 2 }       // ✅ reactive Derived<Int>
   val snap = untrack { count }       // ✅ intentional one-time read
   // val bad = count * 2             // ❌ CR1001 compile error
   ```
3. **Mutate only in handlers or effects.** Writing a signal directly in a `@Ui` body fails with `CR1002`.
4. **Never store `@Ui` lambdas in class fields.** Storing `@Ui () -> Unit` in a property or constructor fails with `CR1003`. Pass `@Ui` lambdas as parameters of `@Ui` functions.
5. **Annotate static params `@Once`.** Unannotated `@Ui` params compile to live reactive props. Mark callbacks, `Modifier`, `Style`, state holders (`ScrollState`, `LazyListState`, `TextState`), and invariant configs `@Once` to avoid unnecessary prop wrappers.
6. **Use reactive control flow, never imperative loops over reactive lists.**
   - `if` / `when` inside `@Ui` are compiler-lowered to `uiSwitch` when conditions read reactive values.
   - Use `For(items, key = { it.id }) { item -> ... }` for small dynamic lists; use `LazyColumn` / `LazyRow` / `LazyVerticalGrid` for scrollable collections. Never call `items.forEach { ... }` on a reactive `List` — it only runs once at mount.
7. **Always bind lazy & scroll containers on their main axis.** `LazyColumn` and `LazyVerticalGrid` require bounded height (`fillMaxSize()`, `weight(1f)`, or `height(...)`); `LazyRow` and `HorizontalScroll` require bounded width.
8. **Animate in the cheapest phase.**
   - **Layer phase** (zero layout, zero redraw): `Modifier.graphicsLayer { }`, `Modifier.offset { }`, `PagerPageScope.pager*`.
   - **Draw phase** (re-records only that node): `Modifier.drawBehind`, `Modifier.drawWithContent`, `Canvas`, `ShaderBrush` uniforms, `Modifier.background(color)` / `border`.
   - **Layout phase** (re-measures): `Modifier.width { }`, `Modifier.height { }`, `Modifier.size({ }, { })`.

## Compose → Crow Quick Map (Don't Hallucinate!)

`crow-ui` uses **Compose-aligned** layout/modifier names — never use `gap`, `Modifier.rounded`, `Modifier.margin`, `Modifier.Empty`, or `Box(center = true)`:

| Don't write (hallucinated / Compose-only) | Write in Crow (`crow.ui`) |
|---|---|
| `Row(gap = 10.dp, alignment = Alignment.Center)` | `Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically)` *(defaults to `Alignment.Top` like Compose)* |
| `Column(gap = 8.dp)` | `Column(verticalArrangement = Arrangement.spacedBy(8.dp))` |
| `Modifier.rounded(8.dp)` / `Modifier.clip()` | `Modifier.clip(RoundedCornerShape(8.dp))` or `Modifier.background(color, RoundedCornerShape(8.dp))` |
| `Box(center = true)` / `Box(alignment = ...)` | `Box(contentAlignment = Alignment.Center)` |
| `Spacer(Modifier.height(12.dp))` | Works identically! Also supports `Spacer(12.dp)` square shorthand and `Spacer(Modifier.weight(1f))` |
| `Column(Modifier.verticalScroll(state))` | Works identically (zero extra wrapper node)! `VerticalScroll { }` / `HorizontalScroll { }` also work |
| `Text("Hi", fontSize = 16.sp, fontWeight = ...)` | Works identically! (`color` is ARGB `Int`, `style` is optional `TextStyle`) |
| `Layout(measurePolicy = { m, c -> ... }) { }` (`Constraints`) | `Layout(modifier, measurePolicy = { measurables, maxW, maxH -> ... layout(w, h) { p.placeRelative(x, y) } }) { }` *(max-only `Int`s, `UnboundedSize`, `Modifier.layoutId`)* |
| `remember { mutableStateOf(0) }` / `derivedStateOf` | `var x by signal(0)` / `val y by { x * 2 }` *(no `remember`, no `ColumnScope`/`RowScope`)* |
| `LocalFocusManager.current.clearFocus()` | Capture `val focus = focusController()` at mount, then call `focus.clearFocus()` in handlers |

## Compiler Diagnostics Quick Fix Table

| Code | Cause | Fix |
|---|---|---|
| `CR1001` | Plain `val` reads a reactive signal, `Read.value`, or live `@Ui` param directly in a `@Ui` body | Use `val x by { ... }` for reactive derivation, or `untrack { ... }` for a deliberate mount-time snapshot |
| `CR1002` | Signal or `.value` written directly inside a `@Ui` body | Move the write into an `onClick`/event handler, `effect`, or `renderEffect`, or make it a `val x by { ... }` derived value |
| `CR1003` | Class property or constructor param has a `@Ui` function type | Pass the `@Ui` lambda as a parameter to a `@Ui` function instead of storing it on a class |
| `CR1004` | `return` in the middle of a reactive branch (e.g. inside a `for` loop) | Guards (`if (c) { ...; return }`) are fine and become if/else; otherwise move the rest into `else` or compute what to show first (`val x by { }`) |
| `CR1005` | Reactive read passed directly to an `@Once` parameter, a `@Props`-carrier such as `Modifier`, or a function (`onClick = if (ready) save else null`) of a `@Ui`/`@Props` call | Move the dynamic value into a live block (`style { background { ... } }` or `Modifier.background(...)`), branch outside the component (`if (...) A() else B()`), or wrap an intentional snapshot in `untrack { ... }` |
| `CR4001`–`CR4003` | Invalid constant AGSL syntax/structure (`CR4001`), unknown uniform name (`CR4002`), or uniform setter/type mismatch (`CR4003`) in `ShaderBrush` / `Modifier.contentShader` | Fix the reported AGSL line/column or match the `ShaderUniforms` setter (`float`/`float2`–`float4`/`floatArray`/`int`–`int4`/`intArray`/`color`) to the AGSL `uniform` declaration |
| `CR4004`–`CR4005` | Warnings: `color(...)` missing `layout(color)` (`CR4004`), or declared AGSL uniform never bound (`CR4005`, excluding `uTime` and `contentUniform`) | Add `layout(color)` to color uniforms, bind or remove unused uniforms, or `@Suppress("CR4004")` / `@Suppress("CR4005")` when intentional |

## Minimal App Entry Point (`build.crow.app`)

With `id("build.crow.app")`, no `Activity`, `Application`, or `AndroidManifest.xml` boilerplate is required:

```kotlin
@CrowApp(label = "MyApp", process = AppStore::class)
@Ui fun MyApp(@Once store: AppStore) {
    // Runs inside CrowActivity; AppStore is created once per OS process with ProcessHost.
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), Arrangement.spacedBy(12.dp)) {
        var count by saved(0) // compiler-keyed; survives process death
        Text("Count: $count")
        // ...
    }
}
```

## Critical Footguns to Avoid

- **`Modifier.graphicsLayer` + `Modifier.style` on the same node:** Layer properties overwrite instead of composing. Wrap in an outer `Box` when combining both on one visual element.
- **Duplicate keys in `For` / `LazyColumn` / `saved()`:** Duplicate keys throw `IllegalArgumentException` / `IllegalStateException`. Wrap repeated stateful subtrees in `savedKey("tab_name") { ... }`.
- **Context reads in `onClick` handlers:** Ambient lookups like `LocalQueryClient.current`, `router()`, or `currentEntry()` require an active `Owner` — capture them at component mount time, not inside click lambdas.
- **`TextField(Signal<String>)` input filtering:** Do not rewrite the signal inside an `effect` to filter characters (fights IME composition/cursor). Use `TextState` + `InputTransformation` instead.
- **Raw `Animatable` cleanup:** Unlike `animateFloat { ... }`, a manually created `Animatable` is not owner-bound; call `onCleanup { anim.snapTo(anim.target) }` if you allocate one in a component.
- **`ShaderBrush` allocation:** Instantiate `ShaderBrush(agsl, fallback) { ... }` once outside `drawBehind` / `Canvas` blocks; read reactive uniforms inside its `uniforms` lambda.

## Progressive Disclosure — Load Only What You Need

- **Signals, effects, owners, contexts, `saved()`, and compiler rules:** Read [references/signals-and-compiler.md](references/signals-and-compiler.md)
- **Layouts, modifiers, roving focus & typeahead (`RovingFocusState`, `TypeaheadState`), `LazyColumn`/`LazyListScope` DSL, `HorizontalPager`, `TextField`, `Image`, `ScaffoldBase`:** Read [references/layout-lists-pager.md](references/layout-lists-pager.md)
- **Motion (`crow-motion`, `AnimatedVisibility`, `AnimatedContent`), `Canvas`/`DrawScope`, AGSL `ShaderBrush`:** Read [references/motion-graphics-shaders.md](references/motion-graphics-shaders.md)
- **`@CrowApp`, `CrowApplication`, `ProcessHost`, `NativeView`, and Compose-to-Crow cheat sheet:** Read [references/app-host-and-native-views.md](references/app-host-and-native-views.md)
- **`crow-media` (`CrowPlayer`, `CrowMediaRuntime`, Media3 `CrowMediaSessionService`, `VideoSurface`, `FullscreenVideoOverlay`, `SubtitleOverlay`, `VideoGestures`, `TestCrowPlayer`):** Read [references/media.md](references/media.md)
- **`crow-system` (`Notifications`, `WorkScheduler`, `Alarms`, `Foreground`, `Permissions`, `TestSystemClock`, and fakes `FakeNotifications`/`FakeWork`/`FakeAlarms`/`FakeForeground`/`FakePermissions`):** Read [references/system.md](references/system.md)
- **`crow-markdown` (`Markdown`, `StreamingMarkdown`, `StreamingMarkdownState`, `markdownItems`, math, Mermaid) and agent chat UI (`crow-agent-ui` behaviors, `crow-lens-agent` `AgentMessage`/`AgentMarkdown`/`ReasoningBlock`/`ToolCallRow`/`ApprovalCard`/`TaskCard`), plus `SpanStyle.baselineShift`/`fontSizeScale`:** Read [references/markdown-and-agent-ui.md](references/markdown-and-agent-ui.md)
- **Agent Bridge (`crow-agent-bridge`):** Install once per window with `installAgentBridge(AgentPolicy(allow = ..., onStep = ...))` (`owner`-scoped cleanup), inspect `changeOrigin()` (`Person`/`Agent`/`App`) synchronously in handlers, and mark sensitive/destructive subtrees with `Modifier.semantics { agentConfirm("..."); agentSecret(); agentHidden() }`.
