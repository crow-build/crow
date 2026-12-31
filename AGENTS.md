# Working on Crow as an agent

Rules for any AI agent contributing to Crow. Read [docs/VISION.md](docs/VISION.md), [README.md](README.md), and [docs/ROADMAP.md](docs/ROADMAP.md) first so every decision stays aligned with Crow's unapologetically Android-native, zero-glue identity.

## Orient first

1. [docs/VISION.md](docs/VISION.md) — permanent north-star manifesto (Android-only native UI, composable building blocks as Priority #1, zero glue, zero Gradle dev loop, AI-agent fluency).
2. [docs/ROADMAP.md](docs/ROADMAP.md) — open work, in order. What shipped and why is in [docs/HISTORY.md](docs/HISTORY.md).
3. The relevant spec in [docs/proposal/](docs/proposal/) and the code + tests you will change. Match existing style exactly.

## Isolation (always)

```bash
# From the repository root:
git worktree add ../Crow-<task> -b agent/<task> main
cd ../Crow-<task>
```

- Work only in that worktree, on that branch. Never commit directly to `main`, never switch branches in the main checkout, never push, never rewrite history, and never delete branches or worktrees you didn't create.
- Commit in small, cohesive steps explaining *why*. End commits with a `Co-Authored-By:` line.
- Other agents may run concurrently in their own worktrees. If Gradle fails on a lock or daemon conflict, retry cleanly rather than modifying build config.

## Architectural boundaries (enforced in CI)

- **Android-native UI, zero multiplatform tax:** Do not introduce KMP targets, `expect`/`actual` desktop indirection, desktop renderers, or web targets.
- **Module rule (`checkCorePurity`):** a module that needs Android is an Android library; every other module is plain `kotlin("jvm")`. `crow-signals`, `crow-runtime`, `crow-state`, `crow-schema`, and `crow-inject` must stay JVM with zero `android.*` references because host tools load them off-device (`crow-compiler`, `crow-live`, `crow-build`). Don't make a JVM module Android without a real Android need, and don't work around a real need to keep a module JVM.
- **Design systems are optional (`checkCoreIndependence`, `checkDesignSystemHygiene`):** Core modules (`crow-signals`, `-runtime`, `-router`, `-image`, `-query`, `-store`, `-state`, `-color`, `-schema`, `-motion`, `-inject`, `-compiler`, `-ui`, `-ui-test`, `-guide`, `-media`) never import or depend on `crow-material3`, `crow-lens`, or `crow-symbols`. Design systems use only core's public API — never `UiNodeScope`, `currentUiScope()`, `UNCHECKED_CAST`, or internal node fields.
- **Core stays lean:** Devtools, build engines, hot-reload servers, LSP, and MCP belong in `crow-build`, `crow-live`, `crow-live-android`, and `crow-cli` — never dumped into production core modules.
- **Stop on core gaps; never work around them.** If a feature or design system hits a missing core primitive or compiler bug, fix core cleanly (when in scope) or report the exact missing API with a minimal repro test.

## Code & quality standards

- Kotlin explicit-API style; KDoc on public declarations explaining *why* and *when*.
- No `!!` or unchecked casts without an explanatory comment; no dead code.
- Performance claims only from real-device measurements with build type, device, run count, and raw `.jsonl` committed under `docs/benchmarks/`.
- Every behavior change has tests; algorithms with invariants get property tests.

## Done means

1. Verification, sized to the change:
   - **While working, or for a small change:** the affected modules' tests plus `checkApi` (add `checkCorePurity checkCoreIndependence checkDesignSystemHygiene` when you touch module boundaries), for example `gradle :crow-ui:testReleaseUnitTest :crow-lens:testReleaseUnitTest checkApi`.
   - **Before a merge to `main`:** the full suite below, once, on the final commit, after merging `main` into the branch. Run it again only if the branch changes after that.
   ```bash
   ./scripts/check-public-tree.sh
   ./scripts/check-doc-versions.sh
   gradle -p crow-codegen test && gradle -p build-logic test
   cd crow-cli && cargo test && cd ..
   gradle \
     :crow-signals:test :crow-runtime:test :crow-runtime-test:test :crow-router:test :crow-image:test \
     :crow-query:test :crow-store:testReleaseUnitTest :crow-state:test :crow-color:test \
     :crow-schema:test :crow-inject:test :crow-motion:test :crow-compiler:test \
     :crow-agent:test :crow-live:test :crow-build:test \
     :crow-ui:testReleaseUnitTest :crow-agent-android:testReleaseUnitTest :crow-agent-bridge:testReleaseUnitTest :crow-agent-ui:testReleaseUnitTest \
     :crow-ui-test:testReleaseUnitTest :crow-live-android:testReleaseUnitTest :crow-guide:testReleaseUnitTest \
     :crow-markdown:testReleaseUnitTest :crow-genui:testReleaseUnitTest :crow-media:testReleaseUnitTest :crow-material3:testReleaseUnitTest \
     :crow-lens:testReleaseUnitTest :crow-lens-agent:testReleaseUnitTest :crow-symbols:testReleaseUnitTest \
     :crow-system:testReleaseUnitTest \
     :benchmarks:e1:testGapDebugUnitTest \
     checkCorePurity checkCoreIndependence checkDesignSystemHygiene checkApi
   gradle :benchmarks:e1:assembleGapRelease :benchmarks:pokedex-crow:assembleRelease :checkSiteSnippets :dokkaGenerate
   gradle :generateSiteCounterArtifact && node site/scripts/extract-benchmarks.mjs && git diff --exit-code -- site/src/components/home
   python3 .agents/scripts/validate_skills.py
   ```
   `:dokkaGenerate` is there because CI and the preview deploy fail on any KDoc link Dokka can't resolve. `check-public-tree.sh` (emails, PNGs, large files) and `:checkSiteSnippets` (every Kotlin block on the site compiles under crow-compiler) are CI's first checks in their jobs: when one fails, CI skips every step after it. `:generateSiteCounterArtifact` shows the compiler's real output on the landing page, so a `crow-compiler` or modifier change can alter or break it: commit what it regenerates.
   If your change intentionally adds or updates public library API, run `gradle updateApi` and commit the updated `<module>/api/*.api` dump.
   If it touches `crow-build`, `build-logic`, `crow-codegen` or a `crow.jsonc`, also run `scripts/check-build-parity.sh` (`gradle checkBuildParity` plus the release App Bundle comparison, signed with a throwaway key; `docs/proposal/BUILD-PATHS.md` §4: `crow-build` must build `apps/showcase` the same as Gradle; needs the Android SDK, and the network the first time).
2. After modifying `crow-compiler`, rebuild dependent modules and APKs with `--rerun-tasks`.
3. UI changes are verified both headlessly (`crow-ui-test`) and on an Android emulator or device (`adb -s <serial>`). Keep review screenshots out of git (link them from the handoff instead).
4. A new test proves itself: break the code it guards and watch it fail before you trust it.
