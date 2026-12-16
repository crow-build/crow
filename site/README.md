# Maintaining crow.build

The homepage helps Android developers decide whether to try Crow. They can compare Kotlin components with Jetpack Compose, watch the repository’s Showcase app, check what can be reused and create a first app. Every package has a stable address, platform and setup, a use case, an example with its source, an adoption question and paths to related code.

## Design and architecture

A terminal-led direction put the toolchain before the Android experience. An oversized monogram made the product harder to identify. The final composition pairs a crow in flight with a low mountain horizon and a short platform statement. For the small mark, an angular beak and a wing both lost detail at tab size. The open C carries the eye and bill in a single ink. See the [brand masters and usage rules](../docs/brand/README.md).

The [flight](src/components/home/flight.tsx) uses a hand-modeled [3D mesh](src/components/home/plumage.ts) with jointed wings, a folded surface for each feather and a short, replayable flight. It projects onto Canvas 2D. The original [static print](public/flight.svg) remains the first render and the fallback for reduced motion or unavailable JavaScript. Keep the hero’s proportions independent of canvas resolution. The animation ends after two wingbeats and responds to pointer movement while in view.

The **Copy for agents** button copies a setup prompt that reuses the installer command shown in the hero. If clipboard access fails, a dialog selects the prompt for manual copying.

The [comparison](src/components/home/comparison.tsx) uses the same paired examples as the [Compose guide](content/docs/start/from-compose.mdx). [Preparation](scripts/compare.mjs) reads the two Kotlin fences for each function. The Crow fences run through `checkSiteSnippets`. Compose fences are separate because that task targets Crow. The build checks the highlight targets. The browser test checks the visible source and both complete clipboard payloads.

The [Showcase recordings](public/showcase) come from the repository’s [Android app](../apps/showcase). To refresh one, build `:apps:showcase:assembleDebug`, install it on a clean emulator and open `crow://showcase/design`, `crow://showcase/gestures` or `crow://showcase/glass`. Capture only the sample app with Android screenrecord. Export silent H.264 MP4 at 576 × 1284 with the metadata at the front, and use the first frame as a WebP poster. Check the text description, playback and Kotlin source link in [Showcase](src/components/home/showcase.tsx). The more technical compiler demonstration lives in [Examples](src/pages/examples.tsx) under `#compiler-trace`.

The [package experiments](src/components/labs.tsx) model dependency resolution, cart updates, validation and contrast locally. The other package pages open with their source example. Keep the [three-step explanation](src/components/walkthroughs.ts) consistent with the package’s scenario and catalog flow.

The existing Fumapress/Waku pipeline already builds static routes, MDX, search, changelog, Markdown and a Worker for dynamic services. It keeps deep links intact and lets Dokka own Kotlin symbols. The public layout, illustrations and product pages live under [src/pages](src/pages) and [src/components](src/components). Edit [press.css](src/press.css) for the public surfaces, [tokens.mjs](src/lib/tokens.mjs) for shared colors, [app.css](src/app.css) for documentation and [crow-dokka.css](dokka/crow-dokka.css) for API output.

## Build and review

Use the repository toolchain, Android SDK and Node 24. Run from the repository root.

```sh
gradle :checkSiteSnippets :dokkaGenerate checkApi
cd site
npm ci
DOKKA_REQUIRED=1 npm run build
npm run typecheck
npm run check:scenes
npm run check:browser
npm run check:site -- --external
npm run check:consumer
```

Use `npm run dev` for editing. Preparation writes generated inputs before the app starts. Run a fresh build after changing the catalog or channel. The browser test uses installed Chrome, configurable with `CHROME_CHANNEL`. The external check sends GET requests. The consumer check needs Gradle and access to the release repositories. Use production output for these integration checks. Screenshots and reports go to `build/site-review` outside Git. For a compiler example change, regenerate with `gradle :generateSiteCounterArtifact` and review the artifact diff.

The build checks the generated configuration guide, palette contrast, internal links, page titles and descriptions, canonical and social metadata, one H1 per sitemap page, social images, JSON-LD parsing, package relations and Markdown coverage. Keep each marketing HTML response below 60 KiB gzipped and the flight SVG below 12 KiB gzipped. The [site check](scripts/check-site.mjs) enforces both. These limits exclude fonts and script transfer. Check for layout shifts and long tasks with a separate, idle browser run.

### Adding a package

1. Check publication in the [BOM](../crow-bom/build.gradle.kts), its Gradle module and the release repository. Confirm the minimum SDK, JVM target, plugin, dependency scopes, artifact type and UI requirements from code. Distinguish build tools, optional adapters and transitive runtime dependencies. A build can include a new module before a tag publishes it.
2. Add an entry to [catalog.mjs](scripts/catalog.mjs). Give it a distinct job, title, description, scenario, three-step caption, real question and related packages. Link a guide and select a checked Kotlin fence by a unique symbol. Use `@testName` for a labeled fixture excerpt, `$` for shell or `#` for Gradle. Review the imports in the full copyable version. Add any dependencies needed only by the example.
3. [ecosystem.mjs](scripts/ecosystem.mjs) reads the BOM and module declarations, recognizes tooling outside the regular library list and rejects missing, unknown or duplicate entries. Review its overrides whenever Gradle syntax or publishing changes. In particular, verify the Store exception, Inject compiler setup and GenUI publication boundary at the next release. Run the consumer test for any new standalone recipe.
4. Review the generated page, Markdown, JSON, links, social image, search result text and next step. Add the three captions to [walkthroughs.ts](src/components/walkthroughs.ts) or add a dedicated experiment in [labs.tsx](src/components/labs.tsx) when a reader can learn something by changing one input. Keep a static explanation, keyboard controls and a text result. Add the interaction to [browser-audit.mjs](scripts/browser-audit.mjs).
5. On removal or rename, update all inbound links and [permanent redirects](public/_redirects), and check the old URL on the Worker. Use a clean build to avoid stale public files. Keep published URLs stable across releases.

## Search strategy and canonical pages

The initial research sampled public results for native Android UI alternatives, Kotlin dependency injection without reflection, fine-grained signals and Kotlin server-state caching and pagination. These are qualitative intent hypotheses. No search volumes, competition scores or rank forecasts are assumed.

* Android results mix [Compose](https://developer.android.com/compose/), Views and projects like [ViewCompose](https://docs.viewcompose.com/). A useful comparison should explain what changes, which code can stay, and the cost of moving a screen. [Compose phases](https://developer.android.com/develop/ui/compose/phases) matter because state reads can skip composition.
* Searches for a lightweight Kotlin DI library lead to several distinct choices, including [Koin](https://github.com/InsertKoinIO/koin), [Hilt](https://dagger.dev/hilt/) and [Dagger](https://dagger.dev/dev-guide/). Let a visitor choose by graph validation, compiler requirements, scopes and platform. Put all three comparisons on Inject. Avoid near-duplicate alternative pages.
* A query about Kotlin signals can imply [multiplatform support](https://klibs.io/project/Fenrur/Signal). Explain the JVM boundary early. For a data library, show cache ownership and invalidation separately from network transport. Test more specific searches about account-scoped keys and rollback before expanding coverage.
* [Solid](https://www.solidjs.com/about/) informed the emphasis on explaining a single reactive change. [Astro](https://astro.build/) and the [Ktor client guide](https://ktor.io/docs/client-create-new-application.html) were references for the distance between a product definition and first working code.

The first column below names a canonical destination for each task. Within a group, the individual title and question in [the catalog](scripts/catalog.mjs) are the page-level primary topic and long-tail follow-up. Keep package selection on the product page, implementation steps in the guide, and signatures in Dokka.

| Destination | Primary intent and follow-up questions |
| --- | --- |
| `/` | Native Android app framework in Kotlin. How do signals, UI and hot reload fit together? |
| `/jetpack-compose-alternative` | Jetpack Compose alternatives. What work is skipped, how do Views integrate, what needs rewriting? |
| `/packages`, `/examples` | Select an independent library or find a Kotlin example and sample app. |
| `/inject` | Compile-time Kotlin dependency injection without reflection. Koin, Hilt and Dagger trade-offs, plugin setup, missing bindings. |
| `/signals`, `/state`, `/runtime` | Kotlin signals and effects, state machines with undo, host lifetimes and saved state. |
| `/query`, `/schema`, `/store`, `/image` | Server cache and optimistic writes, JSON validation, Android persistence, image cache variants. |
| `/ui`, `/router`, `/motion`, `/color` | Unstyled native controls, typed routes and deep links, interruptible springs, OKLCH palettes. |
| `/media`, `/system`, `/guide` | Media3 playback, Android service integration, contextual onboarding. |
| `/material3`, `/lens`, `/symbols` | Material components, glass controls, typed icons. |
| `/agent`, `/agent-android`, `/agent-bridge` | Durable JVM agent workflows, Android hosting, semantic app control. |
| `/agent-ui`, `/markdown`, `/genui`, `/lens-agent` | Approval controls, streaming Markdown, declarative response UI, Lens chat. |
| `/cli`, `/build`, `/live`, `/live-android` | Android command line, development builds without Gradle, host reload and debug runtime. |
| `/compiler`, `/codegen`, `/gradle-plugin`, `/bom` | K2 bindings, source generation, project plugins and version alignment. |
| `/runtime-test`, `/ui-test` | JVM lifecycle tests and headless Android UI tests. |
| `/docs/start/installation`, `/docs/start/from-compose`, `/docs/reference/diagnostics` | Install the toolchain, port a component, resolve a compiler diagnostic. |

[Head configuration](press.config.tsx) supplies social metadata, alternate package Markdown and structured data for the organization, website, package source, breadcrumbs and articles. Represent libraries as source code. Do not invent ratings, an app store listing or review data. Keep meaningful links in rendered HTML. Validate representative URLs in a structured-data validator on release. JSON parsing alone cannot verify search feature eligibility.

## Answer engines and coding agents

Start with the same crawlable explanations humans see. [Google’s guidance for AI search](https://developers.google.com/search/docs/fundamentals/ai-optimization-guide) informs the focus on useful text, links and indexability. The supplemental indexes are convenient entry points for tools that read them. They confer no guaranteed inclusion.

* Discover by task via `/packages`, `/llms.txt` or `/packages.json`. The manifest uses `schemaVersion: 1` and records the build channel, version, Kotlin version and commit. Check the schema version first. Keep additive fields backward compatible and increment the schema version for breaking changes.
* Match the platform, `independentOfCrowUi`, `requiresUi`, adoption category and availability before choosing a recipe. UI independence still permits dependencies on other Crow libraries. Store needs Android. Inject needs the matching compiler. A null coordinate can mean source-only code or CLI distribution. Inspect the installation field.
* Retrieve `/<slug>.md`, `/docs/start/installation.md` and the linked guide. For a full example use `example.full`, the extra packages and its source. Fixture excerpts require their original test context. Inspect `/api/` for declarations and `/docs/reference/diagnostics.md` for errors. Use `/llms-full.txt` only when the combined corpus is useful. Compare plans with the [roadmap](../docs/ROADMAP.md) separately.
* The [index builder](scripts/agent-index.mjs) adds package records to the docs exports after static rendering. Use existing [skills](../.agents/README.md), repository guidance and `crow mcp` for project actions. Public read-only files need no hosted agent server or credentials.

Production robots rules allow all crawlers, including training crawlers. Preview and RC disallow crawling and mark generated site pages noindex. A crawler blocked from fetching a page may never see its noindex tag. Never use robots rules to protect private content.

| Purpose | Examples to review with the site operator |
| --- | --- |
| Search and answers | Googlebot, Bingbot, OAI-SearchBot, Claude-SearchBot, PerplexityBot |
| User-directed retrieval | ChatGPT-User, Claude-User, Perplexity-User. These requests can follow different rules from background crawling. |
| Training and other model use | GPTBot, ClaudeBot, Google-Extended. The last is a product control token, separate from Google Search. |

Recheck provider guidance before changing access for [OpenAI](https://developers.openai.com/api/docs/bots), [Anthropic](https://support.claude.com/en/articles/8896518-does-anthropic-crawl-data-from-the-web-and-how-can-site-owners-block-the-crawler), [Perplexity](https://community.perplexity.ai/t/updated-guide-to-perplexity-crawlers-aws-waf-setup/1022) and [Google-Extended](https://developers.google.com/crawling/docs/google-extended). Check actual edge responses and crawler policies together.

## Release and measurement

Use the existing [preview](../.github/workflows/site-cloudflare.yml) and [release](../.github/workflows/release.yml) workflows. `SITE_URL` chooses the host. Release jobs pass `CROW_SITE_VERSION` from the tag and CI provides `GITHUB_SHA`. The local default renders production URLs using the repository base version. Preview describes main and retains the stable CLI installer. Verify the real release artifacts before attaching versioned instructions to new packages.

1. On staging, inspect status codes and content types for a product, a guide, an API symbol, a missing path, old installation and quickstart links, social cards, the installer, indexes and Markdown. Check search, feedback, rate limiting and Worker bindings. Review the configured documentation assistant provider before enabling requests.
2. On production, verify ownership in Google Search Console and Bing Webmaster Tools. Submit `https://crow.build/sitemap.xml`. Inspect the selected canonical, rendered content and crawl permissions for representative pages. Confirm that preview URLs stay out of the production sitemap.
3. Record a release baseline, then compare equivalent 28-day windows by query family, landing page, country and device. Separate branded queries. Track impressions, clicks, CTR, position, indexed URLs, crawl errors and field LCP, INP and CLS where sample sizes permit. Compare organic entry pages with aggregate guide visits and installer requests. Those are proxies. A request cannot establish a completed installation. No new user tracking ships here.
4. Review citations and grounding queries where available in [Bing AI Performance](https://blogs.bing.com/webmaster/2026/2/Introducing-AI-Performance-in-Bing-Webmaster-Tools-Public-Preview/). Repeat unbranded tasks with retrieval enabled and record date, system, query, cited URL, version correctness and whether the code ran. Keep these observations separate from local integration tests.
5. Investigate pages competing for the same queries before adding content. Prioritize real failures such as a version mismatch, how to flush signals outside an Android frame, or migrating one screen with saved state. Add a separate guide when it can carry a tested example and a distinct user task.


## Local verification record · December 2026

This review used the redesign branch, a local production-mode static build, Crow 0.1.3 and Kotlin 2.5.0. It describes a point in time. Re-run the checks on each release.

| Area | Observed result |
| --- | --- |
| Build | Production and preview generation succeeded. TypeScript, configuration schema, doc versions, public tree, API compatibility and Dokka passed. There is no separate site lint script. |
| Kotlin | The snippet task scanned 68 files, compiled 180 examples, confirmed 18 expected failures and excluded 5 marked examples. The three Compose examples in the comparison also compiled separately in the E1 Android project. |
| Discovery | 102 sitemap pages, 35 package and tool entries, 33 published Maven POMs confirmed, one separately distributed CLI and one source-only module. Preview output had zero release coordinates. All 90 distinct external HTTPS targets in the production page check resolved. |
| Browser | 612 Chrome checks across 102 routes, widths 390, 820 and 1440, both themes and reduced motion. No page errors, wrong themes or horizontal overflow detected. Exercised copy, mobile navigation, theme persistence, the search dialog, flight replay, paired Kotlin examples, Android recordings, source and walkthroughs on 31 package pages, the compiler view and four labs. |
| Geometry | 873 flight poses checked for finite coordinates, collapsed shapes and clipping. An intentionally displaced model failed the check. |
| Accessibility | 142 palette checks passed. Lowest text contrast tested was 5.21 to 1 and UI contrast 3.31 to 1. Axe reported no violations in 48 scans of 12 representative pages at mobile and desktop sizes in both themes. |
| Static output | The largest marketing HTML response was 28,368 bytes gzipped. Without JavaScript, the local static server returned readable HTML for home, catalog, Inject, docs, installation, API module and comparison, and 404 for an unknown path. |
| Integration | A fresh Gradle JVM consumer compiled and executed Inject, Signals, Runtime, Query, Motion, Color and Schema from the manifest using released artifacts. A separate CLI project created with routes and injection passed one JVM test and one headless test and built a debug APK. |

The independent Codex review tested whether someone looking for Kotlin dependency injection could select and install a package without the Android renderer. It caught an unpublished GenUI coordinate, missing compiler requirements, examples that depended on UI or internal methods and missing package Markdown. The resulting fixes distinguish source and release availability, include compiler setup, supply public JVM examples and expose Markdown beside each page. Review also caught a duplicate changelog title and a misapplied structured-data field. The package graph now specifies the runtime platform.

Browser review found link contrast, scroll-region keyboard access and swatch semantics issues. A subsequent fragment audit found four Gradle headings behind an inactive tab. The installation guide now renders both paths in HTML. The site check verifies fragment targets within the sitemap. The external check follows redirects and tests status codes, without checking fragments on third-party sites or exhaustively crawling Dokka symbols.

A separate Android Chrome check on a read-only API 37 emulator followed the homepage and Inject installation flow. The software renderer showed duplicated screen tiles, so the review was repeated with host graphics. That review exposed a CSS collision between package links and syntax highlighting. Renaming the link class restored inline tokens. The new browser assertion failed against the old layout and passed on the final build. The installation code was also rechecked visually on Android. In the homepage comparison, switching to Effects and selecting Disconnect showed the two cleanup lines together. Expanding the functions revealed their surrounding code. Playing Glass effects brought the recording into view.

### Performance and limits

The mobile Lighthouse 13.8 runs below use the local static server.

| Conditions | Performance | LCP | Total blocking time | CLS |
| --- | ---: | ---: | ---: | ---: |
| During the browser sweep | 70 | 1.1 s | 3,290 ms | 0 |
| After the sweep | 99 | 1.0 s | 130 ms | 0.003 |
| Initial build after code styling fix | 100 | 1.0 s | 0 ms | 0.003 |
| Earlier homepage with flight and trails | 100 | 1.0 s | 90 ms | 0.003 |
| Compose comparison and Android recordings | 100 | 1.0 s | 50 ms | 0.003 |

All five runs scored 100 for accessibility, best practices and SEO. The latest build transferred 520 KiB. The initial page load requested one Showcase poster and no video files. Investigate loading the docs assistant on demand before expanding the client bundle. These are lab samples. They cannot establish field Core Web Vitals, INP, accessibility conformance or ranking.

The browser matrix covers sitemap pages in Chrome. Other engines, hardware, assistive technology and the full generated API tree require separate review. The CLI app was built without installing it on an Android device. Local Wrangler startup failed with `spawn EBADF` in workerd on Node 22 and 24. The static server did not exercise Cloudflare redirects, bindings, rate limits or live assistant and feedback requests. No public deployment, indexing, external AI retrieval, recommendation or conversion was verified.
