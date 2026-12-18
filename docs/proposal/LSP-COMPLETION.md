# Type-aware completion in `crow lsp`

Status: maintainer proposal, 2026-12-02, revised the same day after Gemini's review (see "Changes after review"). Rechecked 2026-12-17: completion in `crow lsp` is unchanged (`CrowLspServer.handleCompletion`), so the proposal stands. Nothing is built from it yet.

## Where completion stands

`crow lsp` already compiles the open file with the project on every change (K2, with Crow's compiler plugin), so its diagnostics are real. Completion is not:

- **Static lists:** after `Modifier.` it offers a fixed list of modifiers, after `@` a fixed list of annotations, and elsewhere a fixed list of DSL entry points plus every top-level name a regex finds in the project.
- **No types:** `user.` offers nothing that belongs to `user`; `Text(` offers no parameters; a library's API (crow-material3, Coil-style image loaders, kotlinx) never appears; imports are never added.
- **Routes are the exception:** `navigate("` offers the project's `@Page` routes, which no generic Kotlin server can.

An app without Gradle (what `crow new` makes unless given `--gradle`) has no other source of completion, so the editor experience ends at diagnostics. Android Studio works only through the `build.crow.app` Gradle path ([editors.mdx](../../site/content/docs/tools/editors.mdx)).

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
- **Against:**
  - **No compatibility guarantee:** every Kotlin upgrade may need code changes. A thin adapter over the stable `KaSession` queries keeps that small; anything marked `@KaExperimentalApi`, `@KaIdeApi` or `@KaPlatformInterface` churns between minor versions.
  - **Edits:** Standalone sessions are snapshots built for batch tools (KSP2, Dokka). A single file's edited text can be analyzed as an in-memory copy (`analyzeCopy`, dangling-file modules); an edit in one file seen from another may need invalidation Standalone doesn't provide.
  - **Packaging:** the Standalone jars come from JetBrains' own repository, not Maven Central, and clash with `kotlin-compiler-embeddable` on one classpath. `crow-build` is in the BOM on Central under a 25 MiB budget, so the Analysis API has to live outside it: a shaded jar the CLI downloads and caches on first use, loaded in its own class loader (as `crow format` does with ktfmt).
  - **Crow's own declarations:** Crow's compiler plugin generates declarations in FIR (`CrowGraph` supertypes, `CrowImpl` for `@AppGraph`) and `crow-codegen` writes `Routes.kt`. The session must register the plugin's FIR extensions and the generated sources, or it reports false errors and misses completions on exactly the Crow-specific code.
  - **A completion engine on top:** the Analysis API answers type and scope questions; turning them into completion (parsing around the caret in half-typed code, collecting extensions and companions, named arguments, ranking, and an index of unimported classes for auto-import) is a component of its own.

### B. Capture completions from Crow's own compile

The LSP's existing compile could insert a marker identifier at the caret and let a FIR checker in Crow's compiler plugin record the marker's receiver type and the members in its scope.

- **For:** no new dependency; reuses the compile diagnostics already run.
- **Against:** each completion costs a whole front-end pass of the project, which is the latency diagnostics already have (seconds on a real app), so goal 5 is out of reach; the plugin would carry editor logic that has nothing to do with compiling; FIR internals are as unstable as the Analysis API, without its query helpers.

### C. Pair `crow lsp` with JetBrains' Kotlin language server

JetBrains' [kotlin-lsp](https://github.com/Kotlin/kotlin-lsp) gives IDE-grade completion for projects it can import: Gradle, with Maven and Android Gradle projects in progress (sources disagree on how far along). A `workspace.json` describing modules and their classpath is its build-system-agnostic import, listed as in progress. `crow lsp` already resolves the exact classpath, so it could write that file, and the VS Code extension could run both servers: kotlin-lsp for Kotlin intelligence, `crow lsp` for Crow's diagnostics, routes and bindings.

- **For:** the best completion available, maintained by JetBrains, for the cost of generating one file.
- **Against:** a pre-1.0 dependency whose import format isn't documented and may change; two servers mean duplicate diagnostics to reconcile (kotlin-lsp doesn't run Crow's compiler plugin, so it would also report errors the plugin resolves); a large extra install that every editor must be told about; Crow's experience then depends on a project Crow doesn't control.

### C′. `crow lsp` runs kotlin-lsp behind it

The same pairing without two servers in the editor: `crow lsp` downloads and caches kotlin-lsp (as it does ktfmt), writes its `workspace.json`, and proxies it. The editor sees one server: completion, hover and navigation come from kotlin-lsp merged with Crow's routes and bindings, and diagnostics come only from Crow's compile, which runs the plugin. Every editor gets it, not only VS Code.

- **Against:** the proxy must track two protocol states (document versions, cancellation, capabilities), and the import format and the download size are still kotlin-lsp's.

### Ruled out

- **fwcd/kotlin-language-server:** built on the K1 compiler and no longer maintained.
- **PSI-only ("dumb mode") indexing:** finds names but can't resolve a receiver's type, so it fails goal 1.
- **A faster compile (front end only, or incremental K2):** cheaper than today's full compile, but still a pass over the project per keystroke; the same reason as B.

## Recommendation

**A, behind a spike with explicit gates, and C′ as the fallback.**

1. **Spike (three days)**, a Standalone session inside `crow lsp`. It passes only if all of these hold:
   1. **Packaging:** the session loads from a cached download in its own class loader next to `kotlin-compiler-embeddable`, and nothing is added to `crow-build`'s published artifact.
   2. **Crow's declarations:** with the plugin's FIR extensions and generated `Routes.kt` registered, an `@AppGraph` app shows no false errors and completes members of the generated graph.
   3. **Half-typed code:** members after `user.` with nothing after the dot, inside an unfinished call.
   4. **Edits:** an in-file edit and a cross-file edit (a method added in one file, completed in another) are both seen without rebuilding the session.
   5. **Latency and memory:** under 300 ms warm on a generated 100-file app (the showcase has 15 files), with the numbers committed.
2. **If it passes:** budget the completion layer as its own project (members, extensions, named arguments, ranking, then auto-import with a class index), retire the static lists, and keep routes and bindings as Crow contributions. Diagnostics stay on the compile path.
3. **If any gate fails:** C′, starting with `workspace.json` generation, which also lets anyone run kotlin-lsp by hand in the meantime.

B is rejected in either case: it can't meet the latency goal by construction.

## Testing

- Completion results as golden lists for fixed snippets (project type, library type, extension in scope, named arguments) in `crow-build` tests.
- A latency test on the showcase app, run on demand rather than in CI, with the numbers committed.
- The VS Code extension's integration test (on its unmerged branch) gains one completion assertion.

## Changes after review

Gemini reviewed the first draft on 2026-12-02 and agreed with the direction (A behind a spike, B rejected). It found what the draft missed, all taken:

- **Packaging:** the Standalone jars aren't on Maven Central and clash with `kotlin-compiler-embeddable`, and `crow-build` is published under a size budget; the spike now has to prove a cached, isolated download.
- **Crow's declarations:** A needs the compiler plugin's FIR extensions and generated sources as much as C does; that's a spike gate now, not only a point against C.
- **Spike gates:** the showcase has 15 files, not 100; half-typed code and cross-file edits were missing; all are gates now.
- **The completion layer** on top of the Analysis API is real work and is budgeted separately.
- **C′** (one server, with kotlin-lsp behind `crow lsp`) replaces C as the fallback; fwcd's server, PSI-only indexing and a faster compile are ruled out explicitly.

Its answers to the open questions: Standalone handles a single edited file as an in-memory copy but has no live invalidation across files (the spike tests it); churn is manageable through a thin adapter on the stable `KaSession` queries; and kotlin-lsp, wrapped as C′, is the better long-term product for Kotlin parity once its import format settles, but not today as two raw servers.
