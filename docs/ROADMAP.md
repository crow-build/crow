# Crow Roadmap

Open work only, in order. When an item is done, delete it here; the changelog, the commit and its benchmark are the record. What shipped before 2026-12-22, and why, is in [HISTORY.md](HISTORY.md). The direction doesn't change: [VISION.md](VISION.md).

**The rule for now (founder, 2026-12-10 and 2026-12-13):** Crow's performance comes first, measured on framework benchmarks against Compose and Views. No new features unless they are already listed here.

## Now

1. **Make Crow the fastest wherever we measure it.** Pokédex scrolling is ahead of Compose across every frame-time percentile (p50/p90/p99 5/6/8 ms vs 8/12/15 ms, 0.00% vs 0.05% janky, [2026-12-27](benchmarks/pokedex-sd695-2026-12-27/README.md)). Glass is level with the best library ([2026-12-27](benchmarks/glass-lab-sd695-2026-12-27/README.md)). Cold start matches the empty Android `View` floor with saved shaders (324.5 vs 325.0 ms; 348.5 vs 464.5 ms in Pokédex, [START.md](benchmarks/START.md)). Next is touch latency.
2. **Release 0.1.5** with everything merged since 0.1.4. The first release to publish `maven-metadata.xml` on `maven.crow.build`, so Gradle version ranges and update bots can see Crow's versions. Maven Central gets at most one release a month, the founder's pick.
3. **Daily use of Raven on a released build**, on the founder's phone. The one part of the 0.1 bar still open.

## Performance

- Scrolling a Raven chat within 8.33 ms (the chat's own glass sits at the budget), card interaction p99 under 6 ms, card streaming's total p99, and the first tall block of a reply. Numbers so far: [APP-SCROLL.md](benchmarks/APP-SCROLL.md), [GENUI.md](benchmarks/GENUI.md), [STREAM.md](benchmarks/STREAM.md).
- Glass: the slowest 1% of frames against HooshOne (14.3 ms against 14.0), and the runs where a late frame leaves the queue full (one in five here, [2026-12-27](benchmarks/glass-lab-sd695-2026-12-27/README.md)).
- Motion on the phone ([2027-01-01](benchmarks/motion-sd695-2027-01-01/README.md)): menus still skip about three refreshes each and a sheet about two as it opens. Tab switches are nearly clean since glass is drawn again only when needed ([2027-01-01](benchmarks/glass-frames-sd695-2027-01-01/README.md)). Still to do:
  - **Compile glass shaders before they are needed.** After an install, the first menus compile about 20 shader variants each, about 12 ms apiece, on the render thread.
- Dark glass over black is lighter than iOS 27's (44 against 32), and over white it is too (192 against 184). iOS lifts dark pages less and holds bright ones back more: pages of 0, 10, 28, 77, 153 and 255 show through as 32, 41, 58, 100, 147 and 184, close to `32 + 0.9x - 0.0012x²`. One flat tint can't follow that.
- A blurred box grows outward with hard edges. It should fade out softly.
- Bidirectional and letter-spaced text still build a native `MeasuredText`; plain left-to-right text no longer does.
- More devices: a second gate phone (Pixel 6a), an Android Go phone (cold start), and Firebase Test Lab (needs the founder's Firebase project).
- Compiler output: app classes at or below 1.0× Compose (1.12× now, [E2.md](benchmarks/E2.md)), with a single `ThunkTable` (CC5 in [CORE-COMPLETION.md](proposal/CORE-COMPLETION.md)).
- Hot reload under 100 ms ([HOT-RELOAD.md](benchmarks/HOT-RELOAD.md)). Compiled edits take about 0.6 s on the phone. Edits that only change literals skip the compiler (68 ms on the emulator); measure those on the phone.

## Framework

- **Continuous corners for every shape** (founder, 2027-01-01). iOS's rounded rectangles ease into their corners instead of meeting a circle's arc; only Crow's glass can do that today. One shape that works for backgrounds, borders, clips, shadows, images, press effects, shared elements and custom drawing, with Apple's exact curve, and used by `crow-lens` everywhere. `RoundedCornerShape` stays circular for Material.
- `TextField`: check the input-method matrix on devices.
- Splash: deep-link launches and API 26–30 recordings ([SPLASH.md](benchmarks/SPLASH.md)).
- Headless: `delay()` on the virtual clock.
- Compiler: the item given to a `For` or lazy-list row is live, but passing it to a `@Once` parameter isn't reported (CR1005). A row whose item is replaced under the same key then keeps the old one; Raven's chat had this bug.
- App functions: let assistants such as Gemini call a Crow app's functions, from one annotation. Proposed ([APP-FUNCTIONS.md](proposal/APP-FUNCTIONS.md)). Checked on Android 16 and 17; next is slice AF1.
- Agent bridge: a recording of a real model driving the mixer demo on a phone; app work that runs during an act still lands in that act's `changes` ([AGENT-BRIDGE.md](proposal/AGENT-BRIDGE.md)).
- `crow-lens`: refocus and rename, waiting for the founder's direction.
- 0.2: remove the `TestProcessHost` and `TestAppHost` aliases from `crow-ui-test`.

## Tools

- Type-aware completion in `crow lsp` ([LSP-COMPLETION.md](proposal/LSP-COMPLETION.md)); then the VS Code extension on the Marketplace.
- Shorter compiler output when an overload has many candidates.
- DS-39: the remaining end-to-end tests of the developer tools.
- DevTools companion: the live node tree, signal graph, traces and Logcat over `crow-daemon`.
- Agentic cloud ([AGENTIC-CLOUD.md](proposal/AGENTIC-CLOUD.md)): measure the new warm-up on a 1 vCPU Fly machine (paid, ask first), and test `crow publish` against a real Play account.
- An RTL horizontal-scroll report from 0.1.0 was never reproduced; it needs a repro.

## Apps

- **Raven** ([RAVEN.md](proposal/RAVEN.md)): R9 browser, R11 export and import, a per-raven switch for generative UI. Still to do by hand: one real OpenRouter sign-in, and one real web search (the exact request is untested against OpenRouter itself; its search tool is in beta).
- **A native social client** (120 Hz mixed-media feed, inline video, shared-element photo viewer) comes after Raven is in daily use.
