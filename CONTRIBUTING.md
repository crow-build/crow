# Contributing to Crow

Thanks for your interest in Crow. Read [docs/VISION.md](docs/VISION.md) and [docs/ROADMAP.md](docs/ROADMAP.md) first so changes stay aligned with Crow's Android-native, cohesive design.

For AI agents and the full set of architectural boundaries, coding standards, and verification commands, read [AGENTS.md](AGENTS.md).

## Prerequisites

- **JDK 21** (Gradle and AGP runtime) and **JDK 17** (Kotlin toolchain)
- **Gradle 9.9** (`gradle`)
- **Android SDK** (`ANDROID_HOME` or `local.properties`) for Android library and benchmark modules
- **Rust (stable)** for `crow-cli`
- **Node 24** (optional) for the documentation site under `site/`

## Building and testing

Use the smallest verification tier that covers your change while iterating, then run the full suite before opening or merging a pull request:

```bash
# Fast pure-JVM core tests (no Android SDK needed)
gradle :crow-signals:test :crow-runtime:test :crow-compiler:test

# Rust CLI tests
cd crow-cli && cargo test

# Affected Android module + architectural invariants + public ABI check
gradle :crow-ui:testReleaseUnitTest checkCorePurity checkCoreIndependence checkDesignSystemHygiene checkApi
```

- **Public API changes:** Every published module tracks its binary API in `<module>/api/<module>.api`. If you intentionally add or change public API, run `gradle updateApi` and commit the updated `.api` dump with your change.
- **Compiler plugin changes:** After modifying `crow-compiler`, rebuild dependent modules with `--rerun-tasks`.
- **Sample apps and headless demo renders:** Build the benchmark apps with `gradle :benchmarks:e1:assembleGapRelease :benchmarks:pokedex-crow:assembleRelease`, launch the E1 interactive demo with `adb -s <serial> shell am start -n crow.bench.e1/.E1Activity --es framework demo`, or render a demo screen (`gallery`, `home`, `detail`, `form`, `feed`) to a PNG and semantics dump without an emulator using `gradle :benchmarks:e1:headlessRender -Pscreen=gallery` (supports `-PwidthDp`, `-PheightDp`, `-Pdensity`, `-Pframes`, `-PoutDir`).
- **Full pre-merge suite:** See the "Done means" section of [AGENTS.md](AGENTS.md).

## Conventions and review

- Follow the architectural rules and Kotlin style in [AGENTS.md](AGENTS.md) (`explicitApi()`, KDoc on public declarations, tests for every behavior change).
- Keep pull requests small, focused, and easy to review.
- Keep review screenshots out of git; attach them to the pull request description instead.

## License and CLA

Crow is licensed under [Apache-2.0](LICENSE). No CLA or DCO sign-off is required: under Section 5 of the Apache-2.0 license, contributions submitted to this repository are licensed under Apache-2.0.

## Conduct and security

- Participation is governed by the [Code of Conduct](CODE_OF_CONDUCT.md).
- Report security vulnerabilities privately following [SECURITY.md](SECURITY.md).
