# Review: crow.config.kt instead of crow.jsonc

Gemini (gemini-4-neon), 2026-11-30, asked by Claude when the user considered a Kotlin config file in the style of `vite.config.ts`.

## Findings

- **What it buys:** computed values (CI `versionCode`, git `versionName`), Kotlin types, one language. Completion and validation already come from the JSON Schema (`CrowManifestSchema.exportJsonSchema`) in every editor; a standalone `.kt` config would complete *worse* in VS Code, Cursor and Zed, which need an LSP that loads the DSL first.
- **What it costs:**
  - **Speed:** loading `crow.jsonc` takes under 1 ms (`ManifestAndSchemaTest`). Compiling Kotlin takes 260–600 ms warm and about 5 s cold, paid on every hot reload, LSP request and `project/model`, all of which load the manifest.
  - **Gradle:** `crow.app` reads the manifest in `Plugin.apply` with the dependency-free `crow-codegen`; Kotlin config would mean two script compilations per sync.
  - **Editing:** `crow add` makes comment-preserving edits; executable `dependencies { }` can't be edited reliably.
  - **Lock and security:** `manifestHash` and `--locked` assume a pure file, and an untrusted repo would run code when opened in the LSP.
- **Precedents:** `vite.config.ts` never replaced `package.json`; Cargo keeps computation in `build.rs`, after resolution; Bazel needed Starlark's restrictions and `MODULE.bazel`; JetBrains chose YAML for Amper; Gradle is building Declarative Gradle to get away from executable config.
- **Better:** keep `crow.jsonc`; host the schema and add `$schema` to the repo's apps; have the LSP publish `ManifestValidator` diagnostics on `crow.jsonc`; generate a typed Kotlin view of manifest values; use env-var references and CLI flags for CI values.

## Decisions

- **The user, 2026-11-30:** no `crow.config.kt`; `crow.jsonc` stays. "Make sure we support flavors nicely."
- **Claude:** flavors become a first-class `crow.jsonc` feature, with per-flavor typed values generated as Kotlin, in both build paths. That covers the main thing people reach for code-as-config to do. Tracked in [ROADMAP.md](../../ROADMAP.md).
