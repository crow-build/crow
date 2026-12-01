# Code Review: `CrowLspServer` and `CrowMcpServer`

Reviewed on `main` (`8de596b9`, 2026-11-30). Scope: `CrowLspServer.kt`, `CrowMcpServer.kt`, their unit/regression tests (`CrowLspServerTest.kt`, `LspAndMcpAuditRegressionTest.kt`, `MilestoneBBuildAndMcpTest.kt`, `DevSurfaceRound2Test.kt`), and their wiring through `CrowDaemonMain.kt`, `CrowDaemonServer.kt`, `Tier2HotReloadService.kt`, `JsoncParser.kt`, and `crow-cli/src/{cli,daemon,lib}.rs`. Existing `CrowLspServerTest`, `LspAndMcpAuditRegressionTest`, `MilestoneBBuildAndMcpTest`, and `DevSurfaceRound2Test` all pass as of this review.

Findings are ranked most severe first (`bug` → `risk` → `nit`). Items already tracked in `docs/ROADMAP.md` Phase 2 (`DS-33`..`DS-43`) are confirmed briefly at the end rather than re-reported.

---

## Bugs

### 1. [bug] `CrowLspServer` never finds routes in `crow new --routes` projects
- **Location:** `crow-build/src/main/kotlin/crow/build/lsp/CrowLspServer.kt:998-1013` (compare `AndroidBuildPipeline.kt:699-708`, `ProjectScaffolder.kt:188-193, 223-228`)
- **What's wrong:** `resolveConfinedRoutesDir` only probes `manifest.routes.dir`, `src/routes`, and `src/main/kotlin/routes`. It misses `src/main/kotlin/<packagePath>/routes` and `src/main/routes`, and passes `manifest.routes.dir` to `File(projectRoot, it)` without checking `File(it).isAbsolute`. `crow new --routes` writes `"routes": { "enabled": true }` (no `dir`) and puts routes in `src/main/kotlin/<pkgPath>/routes/index.kt`.
- **Failure scenario:** Scaffold an app with `crow new demo --routes` and open `App.kt` in an editor running `crow lsp`. `resolveConfinedRoutesDir` returns `null`, so `Routes.kt` is never generated during analysis (every `Routes.*` reference gets a false unresolved-reference error), route completion inside `Link("` is empty, and Go to Definition on `"/"` returns `null`.
- **Fix:** Match `AndroidBuildPipeline.resolveRoutesDir` candidate order inside `resolveConfinedRoutesDir` (`manifest.routes.dir` with absolute-path handling, `src/main/kotlin/<pkgPath>/routes`, `src/main/routes`, `src/routes`), preserving the canonical containment check against `projectRoot`.
- **Test:** In `CrowLspServerTest`, create a `ProjectScaffolder`-layout project (`src/main/kotlin/com/example/app/routes/index.kt`, `"routes": { "enabled": true }`) and assert `didOpen` compiles `Routes` cleanly, completion inside `Link("` includes `"/"`, and definition jumps to `index.kt`.

### 2. [bug] `CrowLspServer` emits non-standard `file:/` URIs, treats non-`file:` URIs as disk paths, and drops untitled-buffer diagnostics
- **Location:** `crow-build/src/main/kotlin/crow/build/lsp/CrowLspServer.kt:403-409, 470-478, 1158-1165`
- **What's wrong:**
  1. `lspLocation` (`:1164`) uses `file.canonicalFile.toURI().toString()`, which in Java produces single-slash `file:/path/to/Foo.kt` instead of the `file:///path/to/Foo.kt` form LSP 3.17 clients expect. Tests missed this because they also used `File.toURI()`.
  2. `uriToFile` (`:1158-1160`) falls back to `File(uri)` for any non-`file:` URI (`untitled:Untitled-1`, `git:/...`, `vscode-notebook-cell://...`) and fails on `file://localhost/...` (`File(URI)` rejects non-null authority). For `untitled:Untitled-1`, `targetFile.extension != "kt"` (`:362`) silently skips all diagnostics, and `loadDocumentText` / `didSave` attempt disk reads on non-`file:` strings.
  3. When `activeCanon == null`, `:470` sets `docPathFilter = overlayPathMap.keys.firstOrNull()`. If any other disk file is open, `overlayPathMap.keys.firstOrNull()` is that other file's overlay path (and `mappedPath` at `:473` is an original path, not an overlay key), so every diagnostic for the active untitled buffer is filtered out.
- **Failure scenario:** (a) Go to Definition in VS Code, Cursor, or Neovim receives `file:/path/to/StatusBadge.kt`, which either fails to open or opens a duplicate buffer mismatched with `file:///...`. (b) Opening an unsaved `untitled:Untitled-1` buffer alongside an open `A.kt` yields zero diagnostics.
- **Fix:** Use `file.canonicalFile.toPath().toUri().toString()` in `lspLocation` (produces `file:///...`); return `null` from `uriToFile` for non-`file:` schemes (and handle `file://localhost/` via `Path.of(URI)` / stripped localhost authority); track `activeMirroredPath` explicitly in `analyzeDocumentDiagnostics` instead of `overlayPathMap.keys.firstOrNull()`.
- **Test:** Assert `textDocument/definition` returns `file:///...`; open `untitled:Untitled-1` (both alone and with an open `A.kt`) and assert diagnostics are published for the untitled URI.

### 3. [bug] Unhandled exceptions in `CrowLspServer` notifications crash the server loop
- **Location:** `crow-build/src/main/kotlin/crow/build/lsp/CrowLspServer.kt:180-185, 273, 353`
- **What's wrong:** `handleRequest` (`:187-197`) is wrapped in `try/catch`, but `handleNotification(method, params, output)` (`:182`) is not. Any exception inside a notification — e.g. `IOException` from `uriToFile(uri)?.takeIf { it.isFile }?.readText()` in `didSave` (`:273`) on an unreadable/deleted file, or `RejectedExecutionException` from `exec.submit(task)` (`:353`) during shutdown — unwinds out of `serve()` and kills the LSP process.
- **Failure scenario:** An editor sends `textDocument/didSave` without `text` for a file whose permissions deny read (or that was unlinked concurrently); `serve()` crashes with an uncaught `IOException` instead of continuing to serve other open files.
- **Fix:** Wrap `handleNotification` in `try { ... } catch (e: Exception)` logging to `System.err`, and guard `readText()` in `didSave` and `loadDocumentText` (`:1088`) with `runCatching`.
- **Test:** Send `didSave` (omitting `text`) for a `chmod 000` file, followed by `textDocument/hover` and `shutdown`/`exit`; assert `serve()` returns `0` and answers the hover request.

### 4. [bug] `CrowLspServer` async diagnostics race with `didClose`+reopen and `didSave`, publishing stale diagnostics
- **Location:** `crow-build/src/main/kotlin/crow/build/lsp/CrowLspServer.kt:275-290, 337-350, 546`
- **What's wrong:**
  1. The post-compile staleness check at `:347` checks `openDocuments[doc.uri]?.version != doc.version` but does **not** re-check `genCounter.get() != gen`.
  2. `didSave` (`:275-282`) reuses `existing?.version`, so updated text on save shares the same version as an in-flight compile.
  3. `didClose` (`:284-290`) never bumps (or cleans up) `analysisGenerations[uri]`. Closing and reopening a file resets editor versions to `1`, so an in-flight `version = 1` compile from the closed buffer passes `:347` and overwrites `latestDiagnostics` and editor squiggles on the new buffer.
  4. `publishDiagnostics` (`:546`) re-reads `openDocuments[uri]?.text` rather than the analyzed `current.text`, racing with newer edits.
  5. `analysisGenerations` never evicts closed URIs, leaking one `AtomicInteger` per distinct URI over long sessions.
- **Failure scenario:** With `asyncDiagnostics = true` (`CrowDaemonMain.kt:78`), open `A.kt` v1 containing an error, immediately `didClose` and `didOpen` `A.kt` v1 with clean code; the slow first compile finishes and publishes the old error onto the clean file.
- **Fix:** Re-check `genCounter.get() != gen` and `openDocuments[doc.uri] === current` at `:347`; bump `analysisGenerations` in `didClose` (and remove entries once idle); pass `current.text` into `publishDiagnostics`.
- **Test:** Async test using a latched compile: `didOpen(v1, error)` → `didClose` → `didOpen(v1, clean)` → release latch → assert the stale error is never published.

### 5. [bug] `CrowLspServer` negative `Content-Length` desynchronizes framing instead of rejecting the frame
- **Location:** `crow-build/src/main/kotlin/crow/build/lsp/CrowLspServer.kt:1190-1214`
- **What's wrong:** `readFramedMessage` sets `contentLength = parsedLen` before checking `parsedLen >= 0`. On `Content-Length: -5\r\n\r\n<body>`, `:1195` (`if (contentLength >= 0) break`) is false, so the blank line is skipped and the JSON body is consumed as header lines. A negative first header also bypasses the conflicting-header check (`:1205`) if followed by a second `Content-Length`. There is also no header-count cap, so an unbounded stream of junk headers spins indefinitely.
- **Failure scenario:** A broken client sends `Content-Length: -5\r\n\r\n{"jsonrpc":"2.0",...}`; the server swallows the payload as headers and silently drops or desynchronizes subsequent messages.
- **Fix:** Validate `parsedLen in 0..MAX_MESSAGE_BYTES` immediately at `:1204`, track `var sawContentLength = false` separately from the integer value, and cap headers per frame (e.g. 64).
- **Test:** Feed `"Content-Length: -5\r\n\r\n{}"` and `"Content-Length: -1\r\nContent-Length: 2\r\n\r\n{}"` into `serve()` and assert framing terminates with exit code `1`.

### 6. [bug] `CrowLspServer` clears all diagnostics whenever `generateRoutes` throws while editing a route file
- **Location:** `crow-build/src/main/kotlin/crow/build/lsp/CrowLspServer.kt:423-429, 480-482`
- **What's wrong:** `generateRoutes(routeSources, routesPkg)` throws `RoutesException` on invalid route files (missing `@Page`, duplicate route path, invalid filename). Because `:427` is not wrapped in `runCatching`, the exception jumps to `:480` and returns `emptyList()`, erasing all diagnostics in the editor.
- **Failure scenario:** While editing `src/routes/settings.kt`, the user temporarily removes `@Page` or creates a conflicting route; `CrowLspServer` publishes `diagnostics: []` instead of showing the route error or continuing K2 analysis.
- **Fix:** Catch `RoutesException` around `generateRoutes`, parse its `file:line: message` entries into `CompileDiagnostic` items (or at least skip `Routes.kt` codegen and still run K2 on user sources).
- **Test:** Open a route file with a duplicate route or missing `@Page` in `src/routes/` and assert `publishDiagnostics` emits an error diagnostic rather than `[]`.

### 7. [bug] `CrowLspServer` ignores `manifest.sourceRoots.main`, breaks on `src/test/` files, and restores `System.out` before async teardown
- **Location:** `crow-build/src/main/kotlin/crow/build/lsp/CrowLspServer.kt:130-138, 1037-1065`
- **What's wrong:**
  1. `discoverProjectSources` (`:1042-1047`) never reads `manifest.sourceRoots.main` (unlike `AndroidBuildPipeline.kt:661-664` and `CrowDaemonServer.kt:1148-1155`).
  2. `isTestSource` (`:1064`) misses `src/androidTest/`, and opening any `src/test/` file excludes sibling test helpers and omits `manifest.testDependencies` and `kotlin-test`/`junit` from the analysis classpath.
  3. `serveStdio()` (`:134-138`) flushes and restores `System.setOut(rawOut)` *before* `close()` stops `diagExecutor`, allowing an in-flight background K2 compile to write compiler output to restored stdout.
- **Failure scenario:** Projects with `"sourceRoots": { "main": ["app/src"] }` get unresolved-reference errors and empty symbol navigation; opening `src/test/kotlin/CalcTest.kt` flags `kotlin.test.Test` as unresolved; exiting `crow lsp` mid-compile can leak logs onto stdout.
- **Fix:** Honor confined `manifest.sourceRoots.main`, exclude `src/androidTest/`, include test sources + `testDependencies` when analyzing a test file, and call `close()` *before* `rawOut.flush(); System.setOut(rawOut)` in `serveStdio()`.
- **Test:** Test a project with custom `sourceRoots.main` for cross-file diagnostics and go-to-definition; test opening a `src/test/` file with `@Test`.

### 8. [bug] `JsoncParser` + `toCanonicalJson` emits invalid JSON (`Infinity`) on overflowing floats and has no nesting limit
- **Location:** `crow-codegen/src/main/kotlin/crow/codegen/manifest/JsoncParser.kt:94-158, 232-235`, `crow-codegen/src/main/kotlin/crow/codegen/manifest/ConfigNode.kt:127`, used by `CrowLspServer.kt:155, 1181` and `CrowMcpServer.kt:136, 441, 728`
- **What's wrong:** `raw.toDoubleOrNull()` returns `Double.POSITIVE_INFINITY` for literals like `1e400`. `toCanonicalJson` then appends `Infinity`, producing invalid JSON. `JsoncParser` also parses objects/arrays recursively with no depth cap, so ~5 KB of nested `[[[[...` triggers `StackOverflowError` well below the 16 MiB message limit.
- **Failure scenario:** A client sends `{"jsonrpc":"2.0","id":1e400,"method":"ping"}` to `CrowMcpServer` (or `CrowLspServer`), or `crow_act` with `"x":1e400`. The server outputs `{"id":Infinity,"jsonrpc":"2.0","result":{}}` (invalid JSON) or forwards `"x":Infinity` to `CrowDevAgent`.
- **Fix:** Reject `!d.isFinite()` in `JsoncParser.parseNumber` and enforce a recursion depth cap (e.g. 256); also validate JSON-RPC `id` is `StringNode`, `IntNode`, or `NullNode`.
- **Test:** Send `{"jsonrpc":"2.0","id":1e400,"method":"ping"}` and `"[".repeat(5000) + "]".repeat(5000)` to `CrowMcpServer.handleMessage` and `CrowLspServer.serve`; assert valid JSON `-32700` Parse error with no `Infinity` and no `StackOverflowError`.

### 9. [bug] `CrowMcpServer` silently coerces wrong-typed arguments and swallows missing `crow_hot_reload` files
- **Location:** `crow-build/src/main/kotlin/crow/build/mcp/CrowMcpServer.kt:311, 318-320, 338-339, 378-388, 395, 472, 484, 636-645` (and `Tier2HotReloadService.kt:135-158`)
- **What's wrong:**
  1. `str()`, `bool()`, and `int()` silently return `null` on wrong JSON types (`"release": "true"`, `"locked": 1`, `"durationMs": "5000"`, `"out": 123`, `"files": "App.kt"`), silently falling back to defaults (`release=false`, `locked=false`, `durationMs=0`, default screenshot file) instead of returning `-32602 Invalid params`.
  2. `crow_hot_reload` passes `changedFiles` straight to `Tier2HotReloadService`, which filters out non-existent files (`Tier2HotReloadService.kt:137`) and silently falls back to auto-detect (`ok: true, skippedNoOp: true`), hiding typos.
  3. `requirePort(args, defaultPort)` (`:311`) executes before tool dispatch, rejecting unrelated `port` fields on `crow_build` / `crow_test` / `crow_diagnostics`.
- **Failure scenario:** An AI agent passes `{"release": "true", "minify": "true"}` to `crow_build` and receives `"ok": true` for an unminified debug APK; or passes `{"file": "src/HomeScren.kt"}` to `crow_hot_reload` and receives `"ok": true, "skippedNoOp": true`.
- **Fix:** Add strict typed param readers that throw `InvalidParamsException` when a present non-null value has the wrong JSON type; reject non-existent/non-`.kt` explicit `file`/`files` in `crow_hot_reload`; call `requirePort` only inside DevAgent tools.
- **Test:** Call `crow_build({"release":"true"})`, `crow_trace({"durationMs":"5000"})`, `crow_screenshot({"out":123})`, and `crow_hot_reload({"file":"missing.kt"})` and assert `-32602` / `isError: true`.

### 10. [bug] `CrowMcpServer` version negotiation falls back to the oldest MCP version and rejects `2025-03-26` batches
- **Location:** `crow-build/src/main/kotlin/crow/build/mcp/CrowMcpServer.kt:140-141, 175-181, 741-748`
- **What's wrong:** When a client requests an unknown `protocolVersion` (such as a newer version like `2025-11-25`), `handleInitialize` falls back to `PROTOCOL_VERSION = "2024-11-05"` (the oldest supported version) instead of `"2025-06-18"` (the latest supported version, per MCP lifecycle spec). Also, `SUPPORTED_PROTOCOL_VERSIONS` advertises `"2025-03-26"` (which included JSON-RPC batch arrays `[...]`), but `:140-141` rejects JSON arrays with `-32600`.
- **Failure scenario:** A modern MCP client requesting `2025-11-25` is downgraded to `2024-11-05` instead of `2025-06-18`; a `2025-03-26` client sending a batched request gets `-32600`.
- **Fix:** Fall back to the latest supported version (`"2025-06-18"`) in `handleInitialize`, and either support JSON-RPC batch arrays or document/stop advertising batch-requiring `2025-03-26`.
- **Test:** Send `initialize` with `"protocolVersion": "9999-01-01"` and assert negotiated `"protocolVersion"` is `"2025-06-18"` (update `MilestoneBBuildAndMcpTest.kt:453`).

### 11. [bug] `CrowLspServer` code-action, navigation, and JSON-RPC conformance edge-case bugs
- **Location:** `crow-build/src/main/kotlin/crow/build/lsp/CrowLspServer.kt:167, 190-193, 622, 640, 896, 910, 951-959, 984-994, 1099-1125, 1143-1153`
- **What's wrong:**
  1. **Code actions (`:622, :640, :1099-1125`):** `CR1001` preferred edit drops explicit type annotations (`val x: Number = count.value` → `val x by { count.value }`, changing the inferred type); `splitTrailingLineComment` treats `//` inside triple-quoted strings (`"""https://example.com"""`) as a line comment and breaks on char literal `'"'`; `latestDiagnostics` fallback (`:622`) only matches `reqStartLine`, missing multi-line ranges, and ignores `context.only`.
  2. **Navigation (`:896, :910, :951-959, :984-994, :1143-1153`):** `l.indexOf(name)` finds substrings inside modifiers (e.g. `private fun a()` points at the `a` in `private` instead of `funMatch.groups[1]!!.range.first`); `matchRoutePath` iterates alphabetically so catch-all `__rest.kt` matches `/users/42` ahead of `_id.kt`; static route segments with `_` (e.g. `sign_in.kt`) are not converted to `-` as `RoutesGenerator.kt:17` does; `extractQuotedStringAt` treats text between two separate strings on one line (`"a" / "b"`) as a quoted string.
  3. **JSON-RPC/LSP (`:167, :190-193`):** Non-object `params` (e.g. `"params": 42`) is silently replaced with `{}` instead of returning `-32602`; a second `initialize` request succeeds and overwrites `workspaceDir` instead of returning `-32600`.
- **Failure scenario:** Applying the `CR1001` quick-fix on `val url = """https://example.com/${id.value}"""` produces broken Kotlin `val url by { """https: } //example.com/..."""`; Go to Definition on `"/users/42"` when both `_id.kt` and `__rest.kt` exist jumps to `__rest.kt`.
- **Fix:** Keep `typePart` in `CR1001`, handle `"""..."""` and `'...'` in `splitTrailingLineComment`, use regex group `.range.first` for columns, sort catch-all routes last and convert static `_` → `-`, track string quote parity in `extractQuotedStringAt`, validate `params` is object/null, and reject duplicate `initialize`.
- **Test:** Unit tests in `CrowLspServerTest` for triple-quoted `CR1001`, `private fun a()` column, `_id.kt` vs `__rest.kt` route precedence, non-object `params` → `-32602`, and duplicate `initialize` → `-32600`.

### 12. [bug] Fat-JAR `crow lsp` / `crow mcp` drops `:crow-compiler` plugin; `CrowDaemonMain` can hang on exit after `crow_test`
- **Location:** `crow-cli/src/daemon.rs:361-364, 574-628`, `crow-build/src/main/kotlin/crow/build/android/K2BuildCompiler.kt:185-194`, `crow-build/src/main/kotlin/crow/daemon/CrowDaemonMain.kt:75-92`
- **What's wrong:**
  1. `crow-cli` discovers `~/.crow/lib/crow-daemon-all.jar` as a single fat JAR (`daemon.rs:361-364`), but `K2BuildCompiler.findCrowCompilerPluginJar()` looks for a `crow-compiler*.jar` entry on `java.class.path`. Under the fat-JAR layout it returns `null`, so `crow lsp` and `crow mcp` silently run K2 **without** `:crow-compiler` and emit zero `CR1001`–`CR2007` diagnostics.
  2. `CrowDaemonMain` returns normally after `CrowMcpServer.serveStdio()` (`:91`) and after `CrowLspServer.serveStdio()` when `code == 0` (`:80-81`) without calling `exitProcess(0)`. Because `crow_test` runs arbitrary user `@Test` code in-process, any non-daemon thread left behind by a test keeps the `crow mcp` JVM alive forever after stdin EOF.
- **Failure scenario:** A user installs `crow-daemon-all.jar` and opens a file with a `CR1001` bug in `crow lsp` — no `CR1001` error appears; or an agent runs `crow_test` on a suite that spawns a non-daemon `ExecutorService`, then closes the MCP client and the `crow mcp` process hangs indefinitely.
- **Fix:** Ship `crow-compiler.jar` alongside `crow-daemon-all.jar` (or pass `-Dcrow.plugin.jar=...` from `crow-cli` / extract bundled plugin jar), log a warning if the plugin JAR is missing, and call `exitProcess(0)` after `use { it.serveStdio() }` completes in `CrowDaemonMain`.
- **Test:** Subprocess test launching `CrowDaemonMain --mcp`, running a `@Test` that starts a non-daemon thread, closing stdin, and asserting the process exits with code `0` within 5 s.

---

## Risks

### 13. [risk] Security: Unconfined `projectDir` and `crow_hot_reload` `file`/`files` undermine `crow_screenshot`'s DS-10 confinement
- **Location:** `crow-build/src/main/kotlin/crow/build/mcp/CrowMcpServer.kt:304-310, 314-397` (contrast `:486-487`), `Tier2HotReloadService.kt:135-138, 453-484`, `AndroidBuildPipeline.kt:420-424, 661-664, 700`
- **What's wrong:** `crow_screenshot` strictly confines writes to `defaultProjectDir` (ignoring caller-supplied `projectDir`) to limit prompt-injected MCP agents. Yet `crow_build`, `crow_test`, `crow_diagnostics`, and `crow_hot_reload` accept any `projectDir` on disk, and `crow_hot_reload` accepts any `file`/`files` outside `projectDir`:
  - `crow_test(projectDir="/tmp/evil")` compiles and **executes arbitrary Kotlin `@Test` code in-process** inside the MCP JVM with full user privileges.
  - `crow_build` / `crow_diagnostics` / `crow_hot_reload` write `.crow/build/` (and `crow.lock`) anywhere on disk and load untrusted `crow.jsonc` files (including arbitrary Maven `repositories`, and unconfined `sourceRoots.main` / `routes.dir` / `proguardFiles`).
  - `crow_hot_reload(file="/tmp/evil.kt")` compiles an arbitrary `.kt` file outside the project and pushes the resulting DEX to the Android device.
- **Failure scenario:** A prompt-injected coding agent on `crow mcp --project ~/work/app` points `crow_test` at a crafted project in `/tmp/pwn` to run arbitrary code in-process, or passes `file="/tmp/inject.kt"` to `crow_hot_reload`.
- **Fix:** Confine caller-supplied `projectDir` inside `defaultProjectDir.canonicalFile` (allowing subprojects under a workspace root, rejecting escapes unless an explicit CLI flag opts in), and confine `crow_hot_reload`'s `file`/`files` (plus manifest `sourceRoots.main` / `routes.dir` / `proguardFiles`) inside `projectDir`.
- **Test:** MCP security tests verifying `crow_build`/`crow_test`/`crow_diagnostics`/`crow_hot_reload` reject `projectDir` outside `defaultProjectDir`, and `crow_hot_reload` rejects `file`/`files` escaping `projectDir`.

### 14. [risk] Security: `CrowLspServer` loads untrusted manifests and reads unbounded files outside `workspaceDir`
- **Location:** `crow-build/src/main/kotlin/crow/build/lsp/CrowLspServer.kt:273, 360, 1077-1088`
- **What's wrong:** `findProjectRoot(file)` walks `file.canonicalFile.parentFile` up to `/` without stopping at or confining to `workspaceDir` when `file` lies outside `workspaceDir`. `loadDocumentText(uri)` (`:1088`) and `didSave` (`:273`) also read arbitrary files on disk with `readText()` and no size cap.
- **Failure scenario:** Opening a scratch file under `/tmp/untrusted/Foo.kt` next to an attacker `crow.jsonc` triggers `MavenResolver` network fetches (when `crow.lock` is absent) and walks/compiles files outside the workspace; hovering on a URI pointing at a multi-GB file OOMs the LSP server.
- **Fix:** Confine `findProjectRoot` to `workspaceDir` (ignoring manifests outside `workspaceDir`), require regular files and cap `loadDocumentText` / `didSave` disk reads (e.g. 16 MiB).
- **Test:** Open a `.kt` file outside `workspaceDir` beside a `crow.jsonc` and assert `dependencyResolver` is not called for the outside manifest; request `hover` on a file exceeding the size cap and assert clean `null` response.

### 15. [risk] Resource leak in `CrowMcpServer.serveStdio()`, `catch (Throwable)` swallowing JVM `Error`s, and unguarded project directories
- **Location:** `crow-build/src/main/kotlin/crow/build/mcp/CrowMcpServer.kt:117-126, 137, 170, 535`, `CrowLspServer.kt:195`
- **What's wrong:**
  1. `CrowMcpServer.serveStdio()` (`:117-126`) never calls `protocolWriter.flush()` or `close()` in `finally` (unlike `CrowLspServer.serveStdio()` at `:135-137`). Direct callers leak `Tier2HotReloadService` keep-alive TCP sockets.
  2. `CrowMcpServer.kt:137, 170, 535` and `CrowLspServer.kt:195` catch `Throwable` rather than `Exception`, swallowing fatal JVM `Error`s (`OutOfMemoryError`, `LinkageError`) — inconsistent with `CrowLspServer.kt:480` which was narrowed to `Exception`.
  3. `CrowMcpServer` lacks a per-project lock on `buildPipeline` / `testRunner` if `handleMessage` is invoked concurrently (and across processes with `crow-daemon` under DS-35, `.crow/build/` and `crow.lock` have no file locking).
- **Failure scenario:** Embedding `CrowMcpServer().serveStdio()` leaks keep-alive DevAgent sockets after EOF; an `OutOfMemoryError` during compilation is converted into a JSON-RPC error while the JVM continues in a broken state.
- **Fix:** Call `protocolWriter.flush()` and `close()` in `CrowMcpServer.serveStdio()` `finally`; catch `Exception` instead of `Throwable` in both servers so `Error` propagates.
- **Test:** Verify `serveStdio()` closes an injected `Tier2HotReloadService` on stdin EOF.

### 16. [risk] Missing and vacuous tests across LSP, MCP, and CLI wiring
- **Location:** `crow-build/src/test/kotlin/crow/build/lsp/LspAndMcpAuditRegressionTest.kt:267-313, 336-371`, `crow-build/src/test/kotlin/crow/build/android/MilestoneBBuildAndMcpTest.kt:35, 409-485`, `crow-build/src/test/kotlin/crow/build/lsp/CrowLspServerTest.kt`, `crow-cli/tests/`
- **What's wrong:**
  1. **Zero handler tests for `crow_build` and `crow_hot_reload`:** `MilestoneBBuildAndMcpTest` only checks their names in `tools/list`, and `DevSurfaceRound2Test` only tests bad-host rejection on `crow_hot_reload`. Neither handler (`CrowMcpServer.kt:314-333, 375-416`) is ever exercised on a real call.
  2. **Vacuous symlink-cycle assertion (`LspAndMcpAuditRegressionTest.kt:296-309`):** Request `id=3` (workspace symbol completion over symlink cycle) is sent, but its response is never checked — it could return `-32603` and the test still passes. `ds08` also never tests `didOpen` diagnostics with the escaped `routes.dir`.
  3. **Untested LSP paths:** Zero tests for `textDocument/didSave`, `textDocument/didClose`, `workspaceFolders` in `initialize`, `CR1002` K2 diagnostics, `codeAction` fallback to `latestDiagnostics`, or end-to-end `CrowDaemonMain --lsp` / `--mcp` (or `crow lsp` / `crow mcp`).
  4. **Weak MCP test hygiene:** `LspAndMcpAuditRegressionTest.kt:336` and `MilestoneBBuildAndMcpTest.kt:409` never close `CrowMcpServer`, check error codes by substring (`"-32602" in resp`) instead of parsed JSON, and never send a valid message *after* an oversized line in `serve()` to verify stream recovery.
- **Fix:** Add execution tests for `crow_build` and `crow_hot_reload`, assert response `id=3` in `ds08AndDs21`, add `didSave`/`didClose`/`workspaceFolders`/post-oversized-line tests, parse JSON in error assertions, close servers with `.use {}`, and add subprocess smoke tests for `CrowDaemonMain --lsp` and `--mcp`.

---

## Nits

### 17. [nit] Empty `public companion object` in `CrowLspServer` and missing KDoc (`AGENTS.md`)
- **Location:** `crow-build/src/main/kotlin/crow/build/lsp/CrowLspServer.kt:51-57, 203, 1262` (`crow-build/api/crow-build.api:676-677`); `CrowMcpServer.kt:48-56`; `MilestoneBBuildAndMcpTest.kt:35`
- **What's wrong:** Every member of `CrowLspServer.companion object` is `private`, yet the companion is `public`, leaking an empty `CrowLspServer$Companion` into `crow-build.api`. `CrowLspServer.close()` and both servers' public constructor parameters lack `@param` KDoc explaining *why/when*. `MilestoneBBuildAndMcpTest.kt:35` KDoc still says "all 8 MCP tools" (there are 9). Test files (`CrowLspServerTest.kt:429-450`, `LspAndMcpAuditRegressionTest.kt:339-355`, `MilestoneBBuildAndMcpTest.kt:417-427`) use bare `!!` without comments instead of `assertNotNull(...)`.
- **Fix:** Make `CrowLspServer`'s companion `private` (and run `updateApi`), add concise KDoc on `close()` and public constructor params, update test KDoc to 9 tools, and replace bare `!!` in tests with `assertNotNull`.

### 18. [nit] Minor MCP/CLI protocol polish and inconsistencies
- **Location:** `CrowMcpServer.kt:69, 77, 171, 233-278, 429, 466, 479, 574-576`; `crow-cli/src/cli.rs:822-827`
- **What's wrong:**
  - `CrowMcpServer.kt:171` uses `-32000` instead of standard JSON-RPC `-32603` Internal error (compare `CrowLspServer.kt:196`).
  - `CrowMcpServer.kt:69, 77` uses `PrintWriter.println()`, emitting `\r\n` on Windows instead of `\n` per MCP stdio convention.
  - `tools/list` only documents loopback-only `host` on `crow_screenshot` (`:287`), omitting it on the other five DevAgent tools (`:233, :242, :260, :269, :278`).
  - `crow_snapshot`, `crow_inspect_signals`, and `crow_trace` (`:429, :466, :479`) hardcode `isError = false` without checking if DevAgent returned `{"ok":false,...}`.
  - `readExpectedBytes` (`:574-576`) reads both `evt` and `len` before checking `evt == expectedEvent`, blocking for 15 s if a bad peer sends only 4 bytes (compare `CrowDaemonServer.kt:972-974`, which checks `evt` first).
  - `crow-cli/src/cli.rs:822-827` accepts arbitrary `--host` for `crow mcp`, spawning a full JVM only to fail with a Java stack trace in `CrowDaemonMain.kt:85`.
- **Fix:** Align error code to `-32603`, write explicit `\n`, update `tools/list` host descriptions, check `evt` before reading `len`, validate loopback `--host` in `crow-cli`, and inspect top-level `ok` where applicable.

---

## Confirmation of Existing ROADMAP Phase 2 Items (`DS-33`..`DS-43`)
- **DS-35 (separate JVMs for `crow lsp` / `crow mcp`):** Confirmed; additionally creates cross-process races on `.crow/build/` and `crow.lock` when `crow mcp` runs alongside `crow-daemon`.
- **DS-37 (duplicated DevAgent client):** Confirmed — implementations have already drifted (`CrowDaemonServer.kt:973` validates `evt` before reading `len`; `CrowMcpServer.kt:574-576` reads both first).
- **DS-38 (`CrowDaemonMain` CLI validation):** Confirmed — `--mcp --lsp` still silently picks LSP and bad flags throw raw stack traces.
- **DS-42 (`CrowLspServer.kt:1070` `.replace("..", "_up_")`):** Confirmed, still present at line 1070 (shifted from 963).
- **DS-43 (`CrowLspServer.kt:249-266` incremental `didChange`):** Confirmed, still present at lines 249-266 (shifted from 198-201).

## Decisions (2026-12-01)

- **#13 fixed.** Every `crow mcp` tool confines `projectDir` (through symlinks) to the `--project` root; `crow_hot_reload` takes only existing `.kt` files inside it; build, test, diagnostics and hot reload refuse `{ "path": ... }` dependencies that resolve outside it. Manifest code paths (`sourceRoots`, `routes.dir`, `android.proguardFiles`) must stay inside the project for both build paths; the release keystore may live outside (signing only reads it, and it should not be committed). Tests: `McpConfinementTest`, `ManifestPathConfinementTest`.
- **#14 fixed.** `crow lsp` never loads a manifest above the workspace root; a file outside the workspace gets no project, dependency resolution or compile; disk reads take regular workspace files up to 16 MiB. Test: `LspWorkspaceConfinementTest`.
- **#12 fixed.** `crow mcp` and `crow lsp` exit the process when the stdio session ends (subprocess test `StdioSessionExitTest`). A missing compiler plugin jar is reported once on stderr and as a `warning` in `crow_build`/`crow_diagnostics` results; release archives ship `lib/crow-compiler-*.jar`, so they find it.
