# Crow Vision

> **Android deserves a first-class native framework.**
> *Zero recomposition. Pure signal. Built natively for Android in the AI era.*

---

## 1. The Thesis

For a decade, mobile teams often chose multiplatform UI frameworks (React Native, Flutter, Compose Multiplatform) to share engineering effort across operating systems, trading direct OS integration for cross-platform reach.

**In the AI era, that trade-off is shifting.**

Building a native SwiftUI app for iOS and macOS is already fast, cohesive, and first-class. Apple gives developers SwiftUI, SwiftData, TipKit, AVKit, Liquid Glass, and unified platform craft out of the box.

**Crow explores a clean-slate alternative for greenfield Android apps.** Android's existing ecosystem — Jetpack Compose, AndroidX, Gradle, and mature community libraries — carries broad backwards compatibility and serves millions of apps well. Starting fresh lets Crow make different trade-offs:
- **Fine-grained signals instead of recomposition:** components run once at mount without `@Stable`, `@Immutable`, `remember`, `derivedStateOf`, `rememberUpdatedState`, or `LaunchedEffect`, and K2 lowers local signals directly to render-node updates.
- **Built-in ownership and process state:** configuration changes, saved state, and process-scoped capabilities live in Crow's owner tree and `ProcessHost`, so greenfield Crow apps do not need `Fragment`, `AppCompat`, `ViewModel`, `LifecycleOwner`, or `SavedStateHandle` wiring.
- **One cohesive stack:** DI, navigation, image loading, query caching, local persistence, validation, state management, shaders, and design systems all share `crow-signals` and `Owner` lifetimes out of the box.
- **A fast edit loop alongside Gradle:** declarative `crow.jsonc` drives a lightweight `crow-daemon` dev loop for day-to-day builds and hot reload, while Gradle + AGP handles release App Bundles and Android Studio.

**Crow exists to give greenfield Android apps a focused, native-first stack.**

Crow is not a multiplatform UI framework. Crow is not "Jetpack Compose with a few optimizations." Crow is a **clean-slate, Android-native application framework** engineered from K2 compiler to HWUI `RenderNode`s for greenfield apps — designed for measured speed, native craft, clean ergonomics, and AI-agent fluency.

---

## 2. Core Principles

1. **Unapologetically Android-Native.**
   Crow builds directly on Android's hardware and OS stack — HWUI `RenderNode`s, AGSL `RuntimeShader`, `RenderEffect`, `Choreographer`, hardware bitmaps, `InputConnection`, `AccessibilityNodeProvider`, `Media3`, predictive back, dynamic color, and 120 Hz touch pipelines — without cross-platform abstraction layers.
2. **Run Once. Update Precisely. Pure Signal.**
   Components execute once at mount. The K2 compiler lowers local reactive state into plain fields and dirty bitmasks; updates touch a single node property in the cheapest render phase (`layer < draw < placement < layout < structure`). Mistakes (`CR1001`–`CR2007`) are compile errors, not runtime mysteries.
3. **Building Blocks & Composable Behaviors Are Priority #1.**
   UI taste is opinionated, and in the AI era any developer or coding agent can craft a bespoke visual identity in hours. What nobody should have to reinvent is the physics, rendering, gesture arbitration, scroll choreography, focus/TalkBack accessibility, overlays, and shader engine underneath. Crow's crown jewel is its layer of **perfectly engineered, signal-native building blocks and composable interaction behaviors** (inspired by `ui-sdk.dev`). The behaviors are core: they live in `crow-ui` (`crow.ui`), because they need the node tree, hit testing, focus and semantics, and Crow has one renderer, so there is no framework-neutral layer to split out. They ship as a library: no registry, no copying source into apps. Crow uses ui-sdk's words for the layers: **behaviors** (logic with no node of its own: `Interaction`, `Modifier.clickable`, `.draggable`, indication, nested scroll), **primitives** (state with its actions: `SelectionGroupState`, `DisclosureState`, `SwipeToDismissState`), and **unstyled components** (the `*Base` functions: `ButtonBase`, `SwitchBase`, `DialogBase`, …), which design systems style. "Headless" means only rendering without a device, in tests.
4. **Design Systems Sit Strictly on Top.**
   Core never depends on any design system (`checkCoreIndependence`, `checkDesignSystemHygiene`). `crow-material3` provides Android's native Material 3 Expressive look; Crow's own opinionated shadcn × tactile Liquid Glass design system (`crow-lens`, to be renamed as its distinct non-Cupertino identity matures) provides an alternative craft aesthetic. Both are libraries and pure consumers of Crow's public building blocks — proving anyone and their AI agents can build a completely custom design system on top of Crow UI.
   Design systems are **independent, not interchangeable**: each owns its components, signatures and look, and none is a skin over another's API. Core holds only behavior that any design system would need, never API added for one design system's sake. When a design system can't build something from core's public API, that is a core gap: the missing behavior goes into core, not into the design system.
5. **Cohesive Stack on Platform APIs.**
   Routing, server cache, local persistence, dependency injection, schemas/forms, statecharts, images, media, onboarding guides, permissions, system configuration signals, notifications, and background work all speak **one signal graph, one ownership tree, and one `ProcessHost`**. Where Android or AndroidX already provides a strong low-level engine (such as Media3 codecs), Crow wraps it behind native signals while keeping application architecture unified.
6. **Zero-Gradle Dev Loop & State-Preserving Real-Device Hot Reload.**
   Declarative `crow.jsonc` + deterministic `crow.lock`, a zero-AGP dev build (`crow-build`), a thin native Rust CLI (`crow`), and one persistent `crow-daemon` that shares warm K2 compilation, in-process D8, K2/Crow LSP intelligence, and state-preserving delta-DEX hot reload onto **real Android devices** (measured at median 616 ms edit-to-UI with state kept in 20/20 runs on a Snapdragon 695 phone, long-term goal `< 100 ms`: [HOT-RELOAD.md](benchmarks/HOT-RELOAD.md)). Shipping and Android Studio use Gradle + AGP from the same `crow.jsonc` ([two build paths](proposal/BUILD-PATHS.md)): Gradle stays out of the edit loop, not out of the release.
7. **Built for Humans and AI Agents Equally.**
   Crow is designed from the start for AI coding agents as well as human engineers: compile-time reactive safety, minimal boilerplate, composable behaviors, progressive-disclosure Agent Skills (`.agents/skills/`), deterministic headless Android rendering (`crow-ui-test`), and a first-class **Crow MCP server** + runtime agent control (`snapshot`, `query`, `act`, `screenshot`, live signal-graph inspection).
8. **Measured, Never Claimed.**
   Every performance claim is backed by reproducible real-device benchmarks (`benchmarks/`, `docs/benchmarks/*.jsonl`) measured against well-configured Jetpack Compose and native Views.

---

## 3. Architecture Overview

```text
┌────────────────────────────────────────────────────────────────────────────┐
│ Optional Design Systems (built strictly on Crow's public building blocks)  │
│   crow-material3  │  crow-lens (shadcn × Liquid Glass)  │  Your Custom UI  │
├────────────────────────────────────────────────────────────────────────────┤
│ Crow Building Blocks (#1 Priority)                                         │
│   crow-ui: RenderNode engine, fused modifiers, layout, lists,              │
│     pagers, gestures, scroll choreography, predictive back, overlays,      │
│     composable interaction behaviors, crow-style, zero-wiring AGSL glass   │
│   crow-motion: analytic springs, exit ghosts, shared elements, bounds      │
│   crow-symbols: variable-font icon engine + build-time subsetting          │
├────────────────────────────────────────────────────────────────────────────┤
│ Cohesive Native Android Stack (everything speaks crow-signals natively)    │
│   crow-router (file-based) │ crow-query │ crow-store │ crow-state          │
│   crow-inject │ crow-schema │ crow-image │ crow-media │ crow-guide         │
│   crow-color  │ native platform capabilities via ProcessHost               │
├────────────────────────────────────────────────────────────────────────────┤
│ Pure-JVM Core (zero Android dependency, millisecond unit tests)            │
│   crow-signals (Solid 2.0 semantics) │ crow-runtime (owners, @CrowApp)     │
│   crow-compiler (K2 FIR + IR)                                              │
├────────────────────────────────────────────────────────────────────────────┤
│ Zero-Gradle Build, Daemon, Hot Reload & Agent Tooling                      │
│   crow (Rust CLI) ──▶ crow-daemon (crow-build + Warm K2/D8 + LSP + MCP)    │
│   crow-live / crow-live-android (delta-DEX hot reload + runtime inspector) │
│   crow-ui-test (headless Android PNG + semantics + leak verification)      │
└────────────────────────────────────────────────────────────────────────────┘
```

---

## 4. What Crow Deliberately Says No To

Clarity comes from what you refuse to carry:
- **No Desktop, Web, or iOS UI targets.** No custom Rust GPU renderer (`wgpu`/Vello/Parley), no Kotlin/Native UI binaries, and no `expect`/`actual` renderer indirection.
- **No KMP multiplatform build matrix.** One rule decides a module's target: if it needs Android it is an Android library, otherwise plain JVM. The reactive core host tools load (signals, runtime, state, schema, inject) is always JVM, with millisecond unit tests, and nothing is weighted down by desktop cross-compilation toolchains.
- **No custom code editor / IDE.** Developers and agents stay in the editors they already love (Cursor, Antigravity, IntelliJ/Android Studio, Zed, Neovim), powered by `crow-daemon`'s K2/Crow LSP, MCP server, `crow` CLI, and lightweight DevTools.
- **Real Android previews instead of a desktop renderer.** Live previews and hot reload run against **real Android** (real HWUI, real AGSL Liquid Glass, real Android typography, real 120 Hz touch) or deterministic Robolectric NATIVE headless snapshots.
- **Greenfield-first architecture.** Crow builds directly on platform APIs with its own owner tree and `ProcessHost` rather than `Fragment`, `ViewModel`, or `LifecycleOwner` wiring.

---

## 5. The Proof: Two Real Flagship Apps (In Progress / Planned)

Instead of toy galleries, Crow is proving itself by building and dogfooding **two real, daily-usable Android applications** — targeting 120 Hz craft and head-to-head real-phone measurements against their official counterparts (see [ROADMAP.md](ROADMAP.md) for current progress):

1. **Raven — a Native AI Client & On-Device Agent** (`apps/raven`, in progress)
   - Target workload: live token streaming without recomposition, streaming markdown and syntax-highlighted code blocks, live AGSL voice/thinking orb shader, floating Liquid Glass composer + seamless keyboard choreography, `crow-store` local conversation persistence, `crow-query` cancellation, mic permissions, sheets, and predictive back.
2. **An X-Class Native Social Client** (planned)
   - Target workload: dense mixed-media `LazyColumn` at 120 Hz, `crow-media` inline video → shared-element fullscreen → Picture-in-Picture, shared-element photo lightbox with velocity-preserving drag-to-dismiss, `HorizontalPager` tabs & carousels, optimistic single-leaf updates (E1 measures `0.03×` vs Compose on Snapdragon 695), and tactile floating glass chrome.

When an Android engineer opens either app on a real phone, inspects the source code, edits a screen with state-preserving hot reload, and checks the Perfetto trace — the code and measurements can speak for themselves.
