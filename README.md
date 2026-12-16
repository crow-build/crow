<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/brand/crow-dark.svg">
    <img src="docs/brand/crow.svg" width="96" height="96" alt="Crow">
  </picture>
</p>

# Crow

*Native Android. Pure Kotlin.*

Crow is a Kotlin framework for native Android apps. A component runs once when it mounts. The K2 compiler connects signal reads to the work they affect, from changing a layer property to laying out a screen. Crow also handles screen lifetimes, navigation and saved state.

You can use individual [packages](https://crow.build/packages) in an existing project. [Signals](https://crow.build/signals) runs on the JVM. [Inject](https://crow.build/inject) adds compile-time dependency injection with a matching Kotlin compiler plugin. Neither requires the Crow renderer.

[Explore examples](https://crow.build/examples) · [Compare with Jetpack Compose](https://crow.build/jetpack-compose-alternative) · [Package manifest](https://crow.build/packages.json)

- **Vision & philosophy:** [docs/VISION.md](docs/VISION.md)
- **Roadmap:** [docs/ROADMAP.md](docs/ROADMAP.md)
- **Zero-Gradle Android build engine (`crow.jsonc` / `crow` CLI):** [docs/proposal/BUILD.md](docs/proposal/BUILD.md)
- **Documentation & developer guide:** [https://crow.build/docs](https://crow.build/docs)
- **Agent Skills:** installed by `crow new` and managed with `crow skills list|add|update`, or `npx skills add crow-build/crow` for Claude Code, Cursor, Codex, Gemini CLI, Antigravity and other agents ([.agents/README.md](.agents/README.md))
- **Core RFC:** [docs/proposal/CROW.md](docs/proposal/CROW.md)
- **Benchmarks:** [docs/benchmarks/](docs/benchmarks/)

## Install

Install the `crow` CLI and daemon into `~/.crow`, scaffold an app, and run it on a connected Android device or emulator:

```bash
curl -fsSL https://crow.build/install.sh | sh
crow doctor
crow new my-app --design-system lens --routes --inject
cd my-app
crow test
crow dev
```

Libraries and Gradle plugins publish to Crow's Maven repository (`https://maven.crow.build`, with milestone releases also on Maven Central) under group `build.crow`, version `0.1.3` (aligned via `build.crow:crow-bom:0.1.3`). See [Installation](https://crow.build/docs/start/installation) for Gradle setup and [Your first app](https://crow.build/docs/start/first-app) for your first screen.

## Quick verification (in-repo)

```bash
# Pure-JVM reactive core (millisecond tests, zero Android dependency)
gradle :crow-signals:test

# Native Rust CLI (crow-cli)
cd crow-cli && cargo test

# Full Android-first test & hygiene suite
gradle checkCorePurity checkCoreIndependence checkDesignSystemHygiene checkApi
```

Contributing: [CONTRIBUTING.md](CONTRIBUTING.md) · [AGENTS.md](AGENTS.md) · [Code of Conduct](CODE_OF_CONDUCT.md) · [Security](SECURITY.md).

License: [Apache-2.0](LICENSE). Third-party notices: [NOTICE](NOTICE). Projects whose ideas shaped Crow: [ACKNOWLEDGMENTS.md](ACKNOWLEDGMENTS.md).
