---
name: crow-contributing
description: >-
  Contribute safely to the Crow framework repository itself: git worktree isolation
  (agent/<task>), architectural boundaries (checkCorePurity, checkCoreIndependence,
  checkDesignSystemHygiene), public ABI dumps (checkApi, updateApi), compiler plugin --rerun-tasks
  rebuilds, core-gap escalation, full Gradle verification suite, crow-cli Rust tests,
  release APK assembly, Dokka API generation, and Maven publishing dry run
  (publishToLocalStaging). Use ONLY when making a Crow framework contribution to Crow's
  own modules, build-logic, crow-codegen, crow-cli, apps, or benchmarks inside this
  repository.
license: Apache-2.0
metadata:
  framework: crow
  # Hidden from `npx skills add crow-build/crow`: this skill is for working on Crow itself.
  internal: true
  version: "0.1.3"
---

# Contributing to the Crow Framework Repository

Follow `AGENTS.md` and `docs/VISION.md` strictly when modifying Crow itself. Work in isolated git worktrees and keep `main` clean, Android-first, and cohesive.

## Workflow Checklist

1. **Orient first:** Read `docs/VISION.md`, `README.md`, `docs/ROADMAP.md`, and the relevant spec in `docs/proposal/`.
2. **Isolate in a git worktree:**
   ```bash
   git worktree add ../Crow-<task> -b agent/<task> main
   cd ../Crow-<task>
   ```
   Never commit directly to `main`, switch branches in the main checkout, push, rewrite history, or touch another branch/worktree.
3. **Respect module boundaries:**
   - **Android-native UI, single target:** Never add KMP targets, desktop renderers, or `expect`/`actual` desktop indirection.
   - **Module rule (`checkCorePurity`):** a module that needs Android is an Android library, otherwise JVM. `crow-signals`, `-runtime`, `-state`, `-schema`, and `-inject` stay JVM with zero `android.*` because host tools load them.
   - **Design systems are optional (`checkCoreIndependence`, `checkDesignSystemHygiene`):** Core modules never import `crow-material3`, `crow-lens`, or `crow-symbols`; design systems use only core's public API.
   - **Never:** weaken/delete tests, alter measured benchmark numbers without new measurements, or work around core gaps in design systems.
4. **Enforce code & hygiene standards:**
   - Kotlin `explicitApi()` style + KDoc explaining *why* and *when* on public APIs.
   - No `!!` or unchecked casts without an explanatory comment; no dead code.
   - Run [scripts/check_invariants.sh](scripts/check_invariants.sh) early and often.
5. **Run verification gates before finishing:**
   - Use system `gradle` (9.9.x), **not** `./gradlew`.
   - After modifying `crow-compiler`, rebuild dependent modules and APKs with `--rerun-tasks`.
   - While working: `verify_crow.sh --module <module>` (affected modules) plus `checkApi`. Before a merge to `main`, once on the final commit: [scripts/verify_crow.sh](scripts/verify_crow.sh) (`--full` + `--apks`), `gradle -p crow-codegen test`, `gradle -p build-logic test`, and `cd crow-cli && cargo test`.

## Automated Verification Scripts

- **Check purity, core independence, design system hygiene, and ABI dumps (fast):**
  ```bash
  .agents/skills/crow-contributing/scripts/check_invariants.sh
  ```
- **Run targeted or full Crow verification gates:**
  ```bash
  .agents/skills/crow-contributing/scripts/verify_crow.sh --fast           # invariants + codegen/build-logic tests
  .agents/skills/crow-contributing/scripts/verify_crow.sh --module crow-ui
  .agents/skills/crow-contributing/scripts/verify_crow.sh --full           # full AGENTS.md test + hygiene + ABI matrix
  .agents/skills/crow-contributing/scripts/verify_crow.sh --apks           # release benchmark APKs + Dokka API docs
  ```

## ABI Dump Discipline (`checkApi` / `updateApi`)

Every published library module has a committed ABI dump at `<module>/api/<module>.api`.
- If your task **intentionally defines public API**: run `gradle updateApi` and commit the `.api` diff in the same commit as the API change.
- If `checkApi` fails and your task defines **no** public API: fix its visibility to `internal`/`private` instead of updating the dump.

## Progressive Disclosure — Module Map & Invariant Details

- **All published modules, pure-JVM core vs Android UI vs design system boundaries, `checkDesignSystemHygiene` rules, and Dokka/publishing:** Read [references/module-map-and-rules.md](references/module-map-and-rules.md)
