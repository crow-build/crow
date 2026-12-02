# Type-aware completion in `crow lsp`

Status: maintainer proposal, 2026-12-02, for Gemini's review. Nothing is built from it yet.

## Where completion stands

`crow lsp` already compiles the open file with the project on every change (K2, with Crow's compiler plugin), so its diagnostics are real. Completion is not:

- **Static lists:** after `Modifier.` it offers a fixed list of modifiers, after `@` a fixed list of annotations, and elsewhere a fixed list of DSL entry points plus every top-level name a regex finds in the project.
- **No types:** `user.` offers nothing that belongs to `user`; `Text(` offers no parameters; a library's API (crow-material3, Coil-style image loaders, kotlinx) never appears; imports are never added.
- **Routes are the exception:** `navigate("` offers the project's `@Page` routes, which no generic Kotlin server can.

An app without Gradle (every `crow new` app today) has no other source of completion, so the editor experience ends at diagnostics. Android Studio works only through the `build.crow.app` Gradle path ([editors.mdx](../../site/content/docs/tools/editors.mdx)).

## Goals

1. **Members of the receiver's real type** after `.`, including extension functions in scope and library API, ranked by type match where the expected type is known.
2. **Named arguments and parameter info** for calls, `@Ui` components included.
3. **Auto-import** of a completed symbol from the project or its dependencies.
4. **Crow-specific items stay**: routes, `@Inject` bindings, CR quick fixes.
5. **Latency:** first items in under 300 ms on a warm server for a 100-file app, measured on a real project and committed under `docs/benchmarks/`.
6. **No new burden on the user:** no Gradle, no generated files they must keep, nothing extra to install beyond the editor extension.

## Options

### A. Embed the Kotlin Analysis API in `crow lsp` (Standalone mode)

The Analysis API is the K2 front end's query API (`analyze(ktFile) { ... }`, expression types, scopes, call candidates); JetBrains' IDE and KSP2 are built on it. KSP2 shows it can be embedded outside the IDE: it ships the Standalone platform shaded into one artifact.

- **For:** the real answers (types, scopes, extensions, smart casts), the same front end Crow already compiles with, and a base for rename, references and semantic highlighting later. ROADMAP Phase 2 already plans a persistent Analysis API session in the daemon.
- **Against:** no compatibility guarantee, so every Kotlin upgrade may need code changes; Standalone was built for batch tools, so in-memory edits between requests need care (re-creating the session per edit is too slow; reusing it needs modification tracking that Standalone doesn't fully expose); tens of megabytes on the daemon's classpath.
- **Unknowns to settle in a spike:** whether a Standalone session can take edited text without a rebuild, the warm latency on the showcase app, and the size of the shaded artifact.

### B. Capture completions from Crow's own compile

The LSP's existing compile could insert a marker identifier at the caret and let a FIR checker in Crow's compiler plugin record the marker's receiver type and the members in its scope.

- **For:** no new dependency; reuses the compile diagnostics already run.
- **Against:** each completion costs a whole front-end pass of the project, which is the latency diagnostics already have (seconds on a real app), so goal 5 is out of reach; the plugin would carry editor logic that has nothing to do with compiling; FIR internals are as unstable as the Analysis API, without its query helpers.

### C. Pair `crow lsp` with JetBrains' Kotlin language server

JetBrains' [kotlin-lsp](https://github.com/Kotlin/kotlin-lsp) gives IDE-grade completion but imports only Gradle projects out of the box; a `workspace.json` describing modules and their classpath is its build-system-agnostic import, listed as in progress. `crow lsp` already resolves the exact classpath, so it could write that file, and the VS Code extension could run both servers: kotlin-lsp for Kotlin intelligence, `crow lsp` for Crow's diagnostics, routes and bindings.

- **For:** the best completion available, maintained by JetBrains, for the cost of generating one file.
- **Against:** a pre-1.0 dependency whose import format isn't documented and may change; two servers mean duplicate diagnostics to reconcile (kotlin-lsp doesn't run Crow's compiler plugin, so it would also report errors the plugin resolves); a large extra install that every editor must be told about; Crow's experience then depends on a project Crow doesn't control.

## Recommendation

**A, behind a spike, with C as a documented fallback.**

1. **Spike (two days):** a Standalone session over the showcase app inside `crow lsp`, answering one question: members after `.` for a local of a project type and of a library type, with an edit between requests. Measure warm latency and memory, and record whether edited text reached the session without rebuilding it. Stop if either the latency goal or in-memory edits fail.
2. **If the spike passes:** completion moves onto the session (members, named arguments, auto-import), the static lists go, and routes and bindings stay as Crow-specific contributions on top. Diagnostics stay on the compile path, which runs Crow's plugin.
3. **If it fails:** C, limited to generating `workspace.json` from `crow lsp` and a docs page for running kotlin-lsp alongside it; B is not pursued.

B is rejected in either case: it can't meet the latency goal by construction.

## Testing

- Completion results as golden lists for fixed snippets (project type, library type, extension in scope, named arguments) in `crow-build` tests.
- A latency test on the showcase app, run on demand rather than in CI, with the numbers committed.
- The VS Code extension's integration test (on its unmerged branch) gains one completion assertion.

## Open questions for review

1. Is there a supported way to feed edited document text into a Standalone session, or does every real embedder (KSP2 is batch) avoid it?
2. Is the Analysis API's churn across Kotlin minor versions manageable for a project that pins one Kotlin version per Crow release?
3. Would running kotlin-lsp beside `crow lsp` (C) be the better product even if A works, given JetBrains maintains it?
