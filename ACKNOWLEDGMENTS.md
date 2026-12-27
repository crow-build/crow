# Acknowledgments

Crow is a clean-slate framework, but almost none of its ideas are new. These projects shaped how it works, and we're grateful to the people behind them. Code or assets we actually copied are listed with their licenses in [NOTICE](NOTICE); this page credits ideas.

## Reactivity and the UI model

- [SolidJS](https://www.solidjs.com) (2.0 design): fine-grained signals, ownership trees, and async transitions, actions and optimistic updates (`crow-signals`).
- [Jetpack Compose](https://developer.android.com/compose): the declarative Kotlin UI model, modifiers, layouts and much of the naming Android developers already know, and the baseline every Crow benchmark measures against. Its Live Literals are the idea behind hot reload without a compile when only literals change.
- [SwiftUI](https://developer.apple.com/xcode/swiftui/) and UIKit: app and scene entry points without boilerplate, and the feel of sheets, navigation and edge-swipe back.

## Behaviors, components and design systems

- [ui-sdk](https://ui-sdk.dev) and its [agent bridge](https://ui-sdk.dev/docs/agents): unstyled, composable behaviors and how they are layered and named, plus the semantic agent bridge protocol (`snapshot`, `query`, `act`, `subscribe`, label resolution with ambiguity errors, safety marks, `allow`, and `source` on changes).
- [shadcn/ui](https://ui.shadcn.com) and its [AI Elements](https://ui.shadcn.com/docs/ai-elements): the look and composition of `crow-lens`, and the AI message components in Raven.
- [Material Design 3](https://m3.material.io): `crow-material3`.
- Google [Material Symbols](https://fonts.google.com/icons): variable-font icon catalog and path data in `crow-symbols` (see `NOTICE`).
- Apple's [Human Interface Guidelines](https://developer.apple.com/design/human-interface-guidelines) and Liquid Glass: glass surfaces in `crow-lens`.
- [React Bits](https://reactbits.dev/components/glass-surface) Glass Surface: the look and motion of `crow-lens`'s tab bar lens, matched by measuring its live demo. None of its code is used.
- [Haze](https://github.com/chrisbanes/haze), [Backdrop](https://github.com/Kyant0/AndroidLiquidGlass) and [Cloudy](https://github.com/skydoves/Cloudy): backdrop blur and liquid glass on Android, and the comparison flavors in `benchmarks/glass-lab`.
- [TipKit](https://developer.apple.com/documentation/tipkit) and [Balloon](https://github.com/skydoves/Balloon): tips, balloons and guided tours (`crow-guide`).
- [Appyx](https://github.com/bumble-tech/appyx), [Decompose](https://github.com/arkivanov/Decompose) and Material 3 predictive back: navigation motion and predictive back.
- [Flutter](https://flutter.dev) slivers and gesture arenas: collapsing scaffold parts and gesture resolution.

## Data, routing, media and dependency injection

- [TanStack Query](https://tanstack.com/query) and [TanStack Router](https://tanstack.com/router): server-state caching, revalidation, optimistic mutations (`crow-query`), and type-safe routing ideas (`crow-router`).
- [Zod](https://zod.dev): schema-first validation (`crow-schema`).
- [Expo Router](https://docs.expo.dev/router/introduction/) and the [Next.js App Router](https://nextjs.org/docs/app): file-based routing (`crow-router`, `crow.routes`).
- [Metro](https://github.com/ZacSweers/metro), [Dagger](https://dagger.dev), Hilt, [kotlin-inject](https://github.com/evant/kotlin-inject) and [Koin](https://insert-koin.io): compile-time dependency injection, Android scopes, and ergonomic DI APIs (`crow-inject`).
- [Coil](https://coil-kt.github.io/coil/): Kotlin-first Android image loading, caching, and extensible pipelines (`crow-image`).
- [AndroidX Media3](https://developer.android.com/media/media3) / ExoPlayer: the underlying playback and session engine wrapped by `crow-media`.
- [Orbit MVI](https://orbit-mvi.org), [MVIKotlin](https://arkivanov.github.io/MVIKotlin/), [XState](https://stately.ai/docs/xstate) and [SCXML](https://www.w3.org/TR/scxml/): unidirectional state container and hierarchical statechart ideas (`crow-state`).

## Color

- Björn Ottosson's [OKLab](https://bottosson.github.io/posts/oklab/): perceptual color math in `crow-color` and `crow-style`.
- [APCA](https://github.com/Myndex/apca-w3) by Myndex and [WCAG](https://www.w3.org/WAI/standards-guidelines/wcag/): contrast math.

## Tooling, agents and benchmarks

- [Gradle](https://gradle.org) and the Android Gradle Plugin: Android release packaging, signing, AAB assembly, and Android Studio integration (`build.crow.app`, `build.crow.routes`).
- [ktfmt](https://github.com/facebook/ktfmt): Kotlin code formatting (`crow format`).
- [Cargo](https://doc.rust-lang.org/cargo/), the [Flutter CLI](https://docs.flutter.dev/reference/flutter-cli) and [Vite](https://vite.dev): the shape of the `crow` CLI and its dev loop.
- [Agent Skills](https://agentskills.io) and the [Model Context Protocol](https://modelcontextprotocol.io): how Crow teaches and serves AI agents.
- [Vercel Labs](https://vercel.com/labs) and Anthropic's [Building always-on agents](https://claude.com/blog/building-always-on-agents): Raven's agent design.
- Vercel Labs' [just-bash](https://github.com/vercel-labs/just-bash): a bash subset interpreted in process over a virtual file system, the idea behind `crow-agent`'s confined `sh` tool.
- Vercel Labs' [json-render](https://json-render.dev): a flat element map streamed as JSON lines inside Markdown, checked against a component catalog that also writes the model's prompt, the model behind `crow-genui`.
- Google's [A2UI](https://a2ui.org), [MCP Apps](https://mcpui.dev) and OpenAI's [Apps SDK and ChatKit](https://developers.openai.com/apps-sdk): a small card-first component set with state kept apart from layout, and actions that go through the host, which decides per tool what needs approval (`crow-genui`).
- The AndroidX [hero Pokédex benchmark](https://github.com/androidx/androidx/tree/androidx-main/compose/integration-tests/hero/pokedex) and Google's Pokédex Views and Compose forks: serving made-up Pokémon and generated artwork from a local server, so a cross-framework scroll comparison never depends on the network (`benchmarks/pokedex/mock_server.py`, see `NOTICE`).
- [Robolectric](https://robolectric.org): headless Android tests (`crow-ui-test`).
- [Fumadocs](https://fumadocs.dev) and Fumapress: the documentation site.
- [CommonMark](https://spec.commonmark.org) and [cmark-gfm](https://github.com/github/cmark-gfm): the Markdown specification and conformance test suites in `crow-markdown` (see `NOTICE`).
- [skydoves/pokedex-compose](https://github.com/skydoves/pokedex-compose) and [skydoves/Pokedex](https://github.com/skydoves/Pokedex): the real-world app behind the Pokédex benchmark, which Crow rebuilds screen for screen.
- [Android Gradle Plugin](https://developer.android.com/build) (`com.android.tools.build:gradle`, Apache 2.0) and [bundletool](https://github.com/google/bundletool) (Apache 2.0): Crow bundles AGP's default `proguard-android-optimize.txt` rules and invokes pinned `bundletool` for Android App Bundle (`.aab`) packaging.
- [JUnit 4](https://junit.org/junit4/) (Eclipse Public License 1.0) and [Hamcrest](https://hamcrest.org/) (BSD 3-Clause): shipped unmodified with Crow's build daemon, so tests, previews and headless sessions run in projects that don't declare them.
