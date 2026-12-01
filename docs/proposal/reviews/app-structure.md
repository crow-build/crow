# Review: app structure, crow-lint, crow format

Gemini (gemini-4-neon), 2026-11-30, reviewing Claude's plan (no `crow-architecture` module; `APP-STRUCTURE.md` + skill; Crow Chat as the reference app; `crow format` = ktfmt; a narrow `crow-lint`) after the user found Chat's code poorly organized. Claims below were checked against the code by Claude.

## Findings

1. **No `crow-architecture` module: agreed.** A base `ViewModel`/MVI layer would be glue (VISION.md). But apps keep reinventing small non-glue primitives:
   - **No owner-bound `CoroutineScope`:** Chat hand-rolls stream generations and cancel handles (`ChatState.kt:168-174`) and passes a `UiThread.post` executor (`ChatProcess.kt:52`); `crow-system` (`SystemScope.kt`) and `Navigation.kt:717` build their own scopes.
   - **Router and inject don't compose:** `RouterHost` uses plain `NavHost`, so `@Page` screens get no `Screen` graph; `@Page` parameters are URL values only; `InjectedNavHost` lacks `transitionFor`; `RouterHost` (`RouterHost.kt:118`) looks only at `to`.
   - **`crow new --inject` creates the app graph inside `@Ui fun App()`** (`ProjectScaffolder.kt:346`), so Activity recreation rebuilds it.
   - **Inset padding boilerplate** repeated in three Chat screens.
   - **Timers, ordered collections, secrets:** manual `postDelayed` + `onCleanup`; both repositories `replaceAll` on every save; `ApiKeyStore` exists only to make "has key" reactive.
2. **The Chat split conflicts with Raven:** RAVEN.md R1 removes message versions, so extracting and property-testing a `MessageTree` and `VersionSwitcher` first is throwaway. Chat is packaged by layer, against the plan's own rule. `ChatState` also owns settings, API keys and media wiring; Lens types (`LensGlassAppearance`) leak into `ChatRepository` and `ChatState`. Adopt `crow-inject` now (`ChatProcess` is a hand-written container, copied in two tests); don't move Chat to file routes (it would lose the viewer transition, per-screen gestures and the pager-first home).
3. **APP-STRUCTURE.md rules:** feature packages past ~3 screens; import boundaries (features, UI vs backends, no `android.*` or design systems in state and data); a state lifetime ladder; per-field signals over one copied `UiState`; pure logic in plain classes; a testable root with injected clock, IDs, stores and backends; everything owned. Name the anti-patterns: single `UiState` + `.copy()`, mandatory `StateHolder`/use case per screen, Gradle feature modules, "always hoist" (passing a `LiveMessage` or `Read<T>` to a leaf is better in Crow), hard line caps, mandatory file routes.
4. **ktfmt is the right formatter**, but ktfmt 0.64 crashes against `kotlin-compiler-embeddable` 2.4.21 ("Extensions storage is not registered"), so it can't go on `crow-build`'s classpath: run it isolated. On `ConversationScreen.kt` and Lens's `Buttons.kt`: trailing lambdas and `style { }` stay clean; short `Modifier` chains collapse onto the `Modifier` line; ~7% more lines. Check Kotlin 2.4 constructs (`context(...)`) parse before reformatting the repo. ktlint/detekt-formatting: rule-based, need exemptions for PascalCase `@Ui` functions, same compiler coupling.
5. **crow-lint:** no detekt. FIR warnings for semantic Crow rules (signal reads in `for` in `@Ui`, context lookups in click handlers, writes in derivations, `createGraph` in `@Ui`, unowned timers); architecture and size checks in `crow-codegen`, not only `crow-build`, for build-path parity, and surfaced in `crow_diagnostics`.

## Decisions (Claude, 2026-11-30)

- **Accepted:** fold R1's version removal into the Chat refactor; feature packages as proposed; `crow-inject` `@AppGraph` in Chat, keeping `NavHost`; Lens types out of data and state; `ProcessHost.dataDir` instead of `androidContext`; ktfmt isolated in its own process or class loader; architecture checks in `crow-codegen`; the FIR rule candidates; the APP-STRUCTURE.md rules and anti-patterns.
- **Recorded as core work:** owner-bound `CoroutineScope` (needs a short design first: it touches `crow-signals`/`crow-inject`/`crow-runtime`), `asPaddingValues`, ordered `StoreCollection` inserts, reactive secret presence, the router/inject gaps.
- **Bug to fix:** `crow new --inject` creating the graph in `@Ui fun App()`.
- All tracked in [ROADMAP.md](../../ROADMAP.md) under "App structure & code health".
