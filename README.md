<p align="center">
  <a href="https://crow.build"><img src="docs/brand/crow-icon-180.png" width="80" height="80" alt=""></a>
</p>

<h1 align="center">Crow</h1>

<p align="center"><strong>Native Android. Pure Kotlin.</strong></p>

<p align="center">
  <a href="https://crow.build/docs/start/installation">Get started</a> ·
  <a href="https://crow.build/docs">Documentation</a> ·
  <a href="https://crow.build/docs/start/from-compose">Coming from Compose</a> ·
  <a href="apps/showcase">Showcase</a> ·
  <a href="https://github.com/crow-build/crow/releases">Releases</a>
</p>

Crow is an Android UI framework for Kotlin. Write a screen once, bind its controls to state and see edits on your device with hot reload. Navigation, saved state and testing work together, and you can choose Material 3, Lens or your own design system.

Crow is Android-only and pre-1.0. Check the [roadmap](docs/ROADMAP.md) and [release notes](https://github.com/crow-build/crow/releases) before adopting it.

## A screen in Kotlin

<img align="right" src="site/public/showcase/design.webp" alt="Crow Showcase on Android with the Lens theme and design system controls" width="175">

A component runs once when it mounts. Here, tapping **Add one** changes the quantity. Crow recalculates the total and updates the text. The button stays in place.

```kotlin
@Ui
fun PriceSummary(unitPrice: Int) {
    var quantity by signal(1)
    val total by { unitPrice * quantity }

    Column {
        Text("Quantity: $quantity · Total: $$total")
        Button(onClick = { quantity += 1 }) {
            Text("Add one")
        }
    }
}
```

This example uses a Material 3 button. [Compare it with the Compose version](https://crow.build/docs/start/from-compose) or explore the [design system switcher in Showcase](apps/showcase/src/main/kotlin/crow/showcase/design/DesignStudio.kt).

<br clear="right">

## Run your first app

Install the CLI on macOS or Linux, then open a new terminal.

```sh
curl -fsSL https://crow.build/install.sh | sh
```

Run `crow doctor` to check your environment. If the JDK or Android SDK is missing, run `crow setup`. Start an emulator or connect an Android device for the last command.

```sh
crow new notes --design-system material3
cd notes
crow test
crow dev
```

Edit a label and save the file to see it change. Next, [build a two-screen task list](https://crow.build/docs/start/first-app) or [set up Gradle and Android Studio](https://crow.build/docs/start/installation).

## Explore the project

| I want to… | Start here |
| --- | --- |
| Build a screen | [UI](crow-ui) · [Material 3](crow-material3) · [Lens](crow-lens) · [Router](crow-router) |
| Use a library in an existing Kotlin project | [Signals](crow-signals) · [Query](crow-query) · [Schema](crow-schema) · [Inject](crow-inject) |
| Work with a coding agent | [Agent setup and MCP](https://crow.build/docs/tools/ai-agents) · [Bundled skills](.agents/README.md) |
| Check behavior and performance | [Headless UI tests](crow-ui-test) · [Device measurements](https://crow.build/docs/reference/benchmarks) · [Raw data](docs/benchmarks/) |
| Understand Crow’s design | [Vision](docs/VISION.md) · [Core RFC](docs/proposal/CROW.md) · [Build engine](docs/proposal/BUILD.md) |

Signals, Query, Schema and Inject can run without Crow UI. Inject also needs the matching Kotlin compiler plugin. Libraries and Gradle plugins publish to Crow’s Maven repository (`https://maven.crow.build`) under group `build.crow`, version `0.1.3`. Align dependencies with `build.crow:crow-bom:0.1.3`.

## Contribute

Read the [contributing guide](CONTRIBUTING.md) and [repository instructions](AGENTS.md) for the full test matrix. These checks cover the reactive core, CLI and public module boundaries.

```sh
gradle :crow-signals:test
(cd crow-cli && cargo test)
gradle checkCorePurity checkCoreIndependence checkDesignSystemHygiene checkApi
```

[Code of conduct](CODE_OF_CONDUCT.md) · [Security](SECURITY.md) · [Apache 2.0](LICENSE) · [Third-party notices](NOTICE) · [Acknowledgments](ACKNOWLEDGMENTS.md)
