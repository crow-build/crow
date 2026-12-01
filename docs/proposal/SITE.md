# The Crow site and docs, from scratch

Status: **v2** (2026-12-01), after Gemini's review and the founder's decisions (end of page). The founder: "I want a perfect landing page and everything in site and docs rewritten from scratch. Think about what Crow actually is and does and how it should be: its description, everything. Don't follow past docs blindly." Also: docs organization and theme revised; a 3D hero if it earns its place.

Everything below is written from the code (`*/api/*.api`, sources, tests), `docs/benchmarks/` and `docs/VISION.md`, not from the old site pages. The old pages are deleted when their replacements land.

## 1. What Crow is

**Crow is a Kotlin framework for building native Android apps.** It has four parts, designed together and sharing one model of state and ownership, so they fit without glue code:

1. **A UI engine.** You write `@Ui` functions; each runs once, when it appears. State lives in signals, and when one changes, code the K2 compiler plugin generated updates only the property on screen that reads it, in the cheapest rendering phase. Nothing re-runs. Motion, gestures, text, lists, drawing and shaders, and accessibility are built in.
2. **Everything an app needs.** Navigation and file routing, server data, storage and secrets, forms and validation, dependency injection, state machines, images, media, notifications and background work, tips and tours, and the app's entry and process, all on the same signals and ownership. Two design systems (Material 3 and Lens) sit on unstyled, accessible building blocks you can build your own design on.
3. **A fast loop.** The `crow` CLI creates a project, builds and installs it without Gradle, hot-reloads edits on a real phone in well under a second while keeping state, runs tests, formats, and inspects the running app. Gradle and Android Studio build the release from the same `crow.jsonc`.
4. **Made to be written by agents.** Mistakes are compile errors with codes, skills teach Crow to any agent, `crow mcp` lets an agent build, test, see and drive the app, and UI tests run headless.

**Who it's for:** Android developers starting a new app who want it fast on real phones, a small set of ideas to learn, and one stack instead of a stack of libraries; and AI coding agents, which Crow is designed to be written by (compile-time checks, skills, an MCP server, headless tests).

**What it isn't:** multiplatform (Android only, on purpose), a Compose replacement for existing apps (it's for new apps), or 1.0 (it's a 0.x preview; APIs can change).

## 2. The words, used everywhere

| Where | Text |
|---|---|
| Name | Crow |
| Tagline | **Native Android apps, built precisely.** (the founder's choice: Crow is the whole framework, not only its signals) |
| Subhead / one line (≤ 140 chars: GitHub repo, org, POMs, `<meta description>`, skills.sh) | A Kotlin framework for native Android: a UI that updates only what changed, everything an app needs, and a fast loop on your phone. |
| Paragraph (README, docs intro, `llms.txt`) | Crow is a Kotlin framework for native Android apps. Its UI runs each component once and updates only the property that changed. Routing, data, storage, forms, injection, media and system services share the same model, and the `crow` CLI hot-reloads your app on a real phone. It's made to be written by people and AI agents alike. |

**Numbers across devices:** benchmark numbers move to Firebase Test Lab runs on a spread of phones (ROADMAP, "Benchmarks and tests on Firebase Test Lab devices"). Until those land, the site shows today's Snapdragon 695 results once, in the benchmark section and on the Benchmarks page, with the device named there and not repeated in every sentence; the copy is written so the per-device table replaces it without rewording.

**Voice:** plain, confident, exact. Short sentences. Say what Crow does, show it, and give the number. Never put down another project: Compose, AndroidX, Gradle and the libraries Crow learned from are credited (`ACKNOWLEDGMENTS.md`, linked from the footer). No "blazing", "revolutionary", "seamless", "zero glue". Every number carries its source (device, build, comparison) and links to the benchmark page.

## 3. The four messages and their proof (one per part, in this order)

1. **Run once, update precisely.** Proof, release builds on a Snapdragon 695 vs Jetpack Compose: the E1 microbenchmark (one named session, the newest matching today's code; ratios computed from the raw `.jsonl`, not from rounded numbers): 1,000 rows created about **6.4× faster**, one row updated about **30× faster**, about **16× less** Java heap retained, **no GC pause** while mounting. And a real app: the Pokédex port at 120 Hz, **0.39% vs 0.88%** janky frames (per-run median) and a **394 ms vs 462 ms** cold start (`POKEDEX.md`). The lane fills in the exact numbers from the files and cites them.
2. **Everything an app needs, one model.** Proof: the module list, each with a one-line job and a link; `crow new` gives a working app with state, a feature package and a JVM test in one command (`--routes` adds file routing, `--inject` dependency injection).
3. **A fast loop on a real phone.** Proof: edit to screen in about **0.6 s** with state kept in **20 of 20** runs (`crow dev`, Snapdragon 695); on a synthetic 30-screen catalog app (E2, `-dontobfuscate`), a **364 ms vs 464 ms** cold start and a **149 KB vs 1,035 KB** APK, labeled as synthetic wherever shown; builds without Gradle, releases with it.
4. **Made to be written by agents.** Proof: compile-time diagnostics (`CR1001`–`CR1003` for reactivity, `CR2001`–`CR2007` for injection), six skills (`crow new` installs them; `npx skills add crow-build/crow`), `crow mcp` (build, test, inspect, drive and screenshot the running app), `llms.txt` and Markdown for every page, headless UI tests.

## 4. The landing page

The page follows the four parts: the hero says what Crow is as a whole, a short overview shows all four, and each part then gets one section that proves it.

1. **Hero.** Headline: *Native Android apps, built precisely.* Subhead from §2. An install box with tabs: **CLI** (macOS, Linux: `curl -fsSL https://crow.build/install.sh | sh`) and **Gradle** (`build.crow:crow-bom` + `id("build.crow.app")`), each with a copy button; then **Get started** and **GitHub**. Visual: the new mark, large. The overview peeks into view.
2. **Four parts, one model.** Four cards (UI engine · Everything an app needs · A fast loop · Made for agents), one sentence each from §1, each jumping to its section below. This is the whole framework at a glance.
3. **The UI engine.** The live counter: a short `@Ui` counter beside the same counter running (a client island). Tapping `+1` highlights the real generated update for that counter (the branch of the compiled `LocalGraph` update and the node property set, with its render phase), taken from an artifact the build produces by running `crow-compiler` on that exact snippet, never hand-written. Under it, the measured results (message 1): the E1 numbers and the Pokédex real app, with "vs Jetpack Compose · release · Snapdragon 695" and a link to Benchmarks.
4. **Everything an app needs.** The modules grouped (Navigation · Data · App and platform · Media and motion · Design), one line each, linking to its docs page; one short real snippet showing pieces working together (a screen that loads with a query, saves with the store, and navigates), compiled like every snippet. Then the design systems: real screenshots of the showcase app in Material 3 and in Lens, light and dark, captured from an emulator, with "unstyled building blocks first; bring your own design".
5. **A fast loop.** A terminal with real `crow new` and `crow dev` output beside a phone frame showing a hot reload; the 0.6 s / state kept numbers under it; one line on Gradle and Android Studio for the release.
6. **Made for agents.** Skills, MCP, `llms.txt`: three cards with the one-line setup each, and the compile-time diagnostics as the reason agents get Crow right.
7. **Pre-footer band.** Apache-2.0, built on the ideas of many projects (link to acknowledgments), pre-1.0, the install command again.
8. **Footer.** Docs, Benchmarks, Changelog, API, GitHub, Acknowledgments, Security.

No testimonials, user counts, logos of companies, FPS badges or anything unmeasured.

### No 3D hero in v1

Cut after review: there is no vector or 3D model of the mark yet, three.js alone is over the budget, and the best developer-tool sites lead with type, an install command and the product itself. The hero is the static mark plus the live counter. A 3D mark can follow once the new vector mark exists, within the same rules (interactive before it loads, small, paused off-screen, static with reduced motion).

## 5. The visual system (site and docs share it)

- **Two colors and a tint.** Ink `#0B0B0C` and paper `#FAFAF7` (18.8:1); one accent, lime. `#C6F432` is a fill with ink text (15.4:1) and the accent in dark mode. On paper, accent text, links and code tokens use `#4D6A00` (5.95:1 on paper, ≥ 5.2:1 on cards and code backgrounds); `#C6F432` is never a line, border, focus ring or icon stroke on paper (1.2:1), and a lime fill on paper gets a 1 px ink border. Grays from the same warm ramp, every text pair ≥ 4.5:1 and UI parts ≥ 3:1, checked by script. Nothing else.
- **Light mode:** the second mockup set's #2: lots of space, black buttons, the crow mark. **Dark mode:** the first set's #1: ink background, lime accent. **One theme preference for the whole site** (`/`, `/docs`, `/api`), defaulting to the system setting.
- **Code** gets a custom Shiki theme in ink, grays and lime for both modes (every token ≥ 4.5:1, comments included), wired through Fumadocs' `rehypeCodeOptions`. The Dokka API reference gets the same tokens through a custom stylesheet in `crow.dokka`, and `site/scripts/prepare.mjs`'s placeholder loses its old violet.
- **Type:** Geist Sans for text, Geist Mono for code and numbers (SIL OFL 1.1, self-hosted from `@fontsource-variable/geist*`, no third-party font request). Headlines tight, body 16–17 px, 1.6 line height in docs.
- **Components:** one button shape (rounded rectangle, never a pill, per the founder's shape rule), one card, one code block with filename and copy, one callout style per kind (note, warning), tabs, steps. Same tokens in Fumadocs' theme variables so docs and landing match.
- **Logo:** the founder's cartoon crow (chosen 2026-12-01; the violet mark is retired), built by `docs/brand/source/build.py`: `crow.svg` on light, `crow-dark.svg` (the same crow with a paper border) on dark, never a white crow. From it: favicon, app icons, org avatar, `og.png` (1200×630: mark, tagline, ink/lime). It's Crow's own, so no `ACKNOWLEDGMENTS` entry. See `docs/brand/README.md`.

## 6. The docs, reorganized

Four kinds of pages: tutorials (learn by building), guides (do a task), concepts (understand why), reference (look up exactly). Each page has one mode; Start sequences them for a newcomer.

1. **Start:** Introduction (what Crow is, who it's for, what it isn't) · Installation (the `crow` CLI with `crow.jsonc`, or Gradle with `crow-bom` and `build.crow.app`) · Your first app (tutorial: `crow new` → a small two-screen app with state, a list, navigation and a test, every step runnable) · Project layout and `crow.jsonc` · Coming from Jetpack Compose (side-by-side, respectful).
2. **Concepts:** Components run once · Signals and derived values · Effects and ownership · Async: resources, loading and errors · State that survives (saved state, process) · How rendering works (phases, RenderNode) · The compiler and its diagnostics.
3. **Build UI:** Layout · Window insets and the keyboard · Lists, grids and pagers · Text and input · Images · Drawing and shaders · Motion and shared elements · Gestures · Overlays (dialogs, sheets, popups, tooltips) · Styling and interaction states · Accessibility · Android Views inside Crow (`NativeView`).
4. **Build the app:** The app entry and process (`@CrowApp`, `@CrowApplication`, `ProcessHost`, haptics, network state, previews) · Navigation and file routing · Fetching data · Storage and secrets · Forms and validation · Dependency injection · State machines · Media playback · System (notifications, background work, alarms, permissions) · Tips and guided tours · App structure (from `docs/APP-STRUCTURE.md`).
5. **Design systems:** Unstyled building blocks · Material 3 · Lens · Icons (Material Symbols) · Color and contrast.
6. **Tools:** The `crow` CLI · Hot reload · Inspecting and debugging (`crow inspect`, `crow doctor`, `crow daemon`, `crow format`) · Unit tests (`crow test`, plain JVM) · UI tests (headless `crow-ui-test`, run with Gradle) · Releasing (Gradle, AABs, signing, R8) · Android Studio and editors (LSP) · AI agents (skills, MCP, `llms.txt`).
7. **Reference:** API (Dokka, restyled to match) · CLI commands (a test fails if a command in `crow-cli/src/cli.rs` has no entry) · `crow.jsonc` (generated from `site/public/schemas/crow.v1.schema.json`, which `CrowManifestSchema` exports) · Compiler diagnostics (every `CR` code: what, why, fix; a test fails if a code in `CrowFirCheckers.kt` or `CrowInjectErrors.kt` has no entry) · Benchmarks and methodology · Changelog.

Rules for every page: one purpose, a first paragraph that says what you'll know or have at the end, runnable code (every snippet compiled against the release in CI), no forward references without links, a "Next" link, and accurate `title`/`description` for search and `llms.txt`.

## 7. How it gets built

Lanes, each on its own branch of the public `main`, Gemini building and Claude reviewing every page in a browser (light and dark, 1440 px and 390 px) before merge:

1. **Foundation** (after the mark is approved): theme tokens, fonts, the Shiki theme, logo assets, OG image, navigation and the new docs tree with **every URL slug and `meta.json` locked** and every page stubbed (title, description, one-line purpose), the landing page shell, the API reference restyle, the snippet check, and `site/.gitignore` cleanup (the old `crow-mark*.png` files and rule go with the violet mark).
2. **Landing page:** sections 1–9, the interactive counter, real emulator screenshots, the 3D hero within its budget.
3. **Docs: Start + Concepts.**
4. **Docs: Build UI + Design systems.**
5. **Docs: Build the app + Tools + Reference.**

Lanes 3–5 run in parallel after lane 1; each fills only its own stubs.

**The snippet check** (lane 1): a Gradle verification task extracts every ` ```kotlin ` block from `site/content/docs` and the landing page into a generated source set compiled against the local modules with `crow-compiler`, wired into CI. Fence meta controls it: default compiled, with lines marked `// hide` compiled but stripped from the page (imports, scaffolding); `expect-error=CR1001` must fail with exactly that diagnostic; `no-compile` is allowed only for Jetpack Compose comparison blocks, and CI lists every use.

**Screenshots** for the landing page and design-system pages: `apps/showcase` captured on an emulator in demo mode at 390×844, Material 3 and Lens, light and dark, committed as WebP under `site/public/screenshots/` (the only screenshots in git; review screenshots stay out).

**Claude's review of every page:** light and dark at 1440 and 390 px, no horizontal overflow at 390, computed contrast on cards, code and focus rings, `prefers-reduced-motion`, the theme kept across `/` ↔ `/docs` ↔ `/api`, `llms.txt` and `.md` output, no console or hydration errors, every claim traced to its source. Descriptions in §2 also go to: the GitHub repo and org, README, POM descriptions, `.agents/README.md`, the CLI's `--help` header.

## Decisions (2026-12-01)

**The founder:** the tagline is *Native Android apps, built precisely.* (Crow is the whole framework, not only signals); a new monochrome crow mark replaces the violet one, drawn as SVG concepts by Claude for the founder to pick. Then "revise the plan for the site" accordingly: §1 and the landing page now present Crow as one framework with four parts (UI engine, everything an app needs, a fast loop, made for agents), each proven in its own section, instead of leading with signals.

**From Gemini's review, accepted:** accessible lime values and usage rules (#2); numbers anchored to named sessions with the Pokédex real-app results and E2 labeled synthetic, exact `crow new` and `CR` ranges (#3); the snippet check's mechanism (#4); missing doc homes for `NativeView`, insets, the app entry and `ProcessHost`, the inspection tools, Gradle setup, and the honest split between `crow test` and UI tests (#5); no 3D hero in v1 (#6); one site-wide theme, the Shiki and Dokka styling (#7); the CLI/Gradle install tabs and a pre-footer band instead of an "Open source" section (#8); the counter built from real compiler output (#9); locked slugs, generated and tested references, screenshots and the review checklist (#10). Changed: the reviewer's tagline suggestions were about the engine only; the founder chose a line about the whole framework (#8).
