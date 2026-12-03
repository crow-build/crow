import { getPressContext, type WakuRouteConfig } from "fumapress";
import { Link } from "fumapress/client";
import { ArrowDown, ArrowRight, ArrowUpRight } from "lucide-react";
import { HERO_BUILD_LINE, SITE_DESCRIPTION, SITE_TAGLINE, type app } from "../../press.config";
import { InstallTabs } from "@/components/home/install-tabs";
import { LiveCounter } from "@/components/home/live-counter";
import { MeasuredResults } from "@/components/home/measured-results";
import { COUNTER_ARTIFACT } from "@/components/home/counter-artifact.generated";
import { COUNTER_SNIPPET_RAW } from "@/components/home/counter-snippet";
import {
  APP_STACK_SNIPPET_VISIBLE,
  stripHiddenLines,
} from "@/components/home/app-stack-snippet";
import { LANDING_BENCHMARKS } from "@/components/home/benchmarks.generated";
import { highlightKotlinHtml, highlightKotlinLines } from "@/components/home/highlight";

export function getConfig() {
  return {
    render: "static",
    data: {
      title: `Crow — ${SITE_TAGLINE}`,
      description: SITE_DESCRIPTION,
    },
  } satisfies WakuRouteConfig;
}

const FOUR_PARTS = [
  {
    index: "01",
    title: "UI engine",
    summary:
      "Write @Ui functions that run once; signals update only the property on screen that reads them.",
    href: "#ui-engine",
  },
  {
    index: "02",
    title: "Everything an app needs",
    summary:
      "Navigation, server data, storage, forms, injection, media, and system services share one model.",
    href: "#app-stack",
  },
  {
    index: "03",
    title: "A fast loop",
    summary:
      "Build, install, test, and hot-reload on a real phone without Gradle; release with Gradle.",
    href: "#fast-loop",
  },
  {
    index: "04",
    title: "Made for agents",
    summary:
      "Compile-time error codes, Agent Skills, crow mcp, llms.txt, and headless UI tests.",
    href: "#for-agents",
  },
] as const;

const MODULE_GROUPS = [
  {
    name: "Navigation",
    modules: [
      {
        name: "crow-router",
        job: "File-based routing, tabs, sheets, and predictive back.",
        href: "/docs/app/navigation",
      },
    ],
  },
  {
    name: "Data",
    modules: [
      {
        name: "crow-query",
        job: "Server-state caching, revalidation, pagination, and prefetch.",
        href: "/docs/app/data-fetching",
      },
      {
        name: "crow-store",
        job: "Crash-safe reactive WAL storage and AndroidKeyStore secrets.",
        href: "/docs/app/storage-and-secrets",
      },
      {
        name: "crow-schema",
        job: "Schema-first validation and signal-backed form state.",
        href: "/docs/app/forms-and-validation",
      },
      {
        name: "crow-state",
        job: "Explicit typed state machines and guarded transitions.",
        href: "/docs/app/state-machines",
      },
    ],
  },
  {
    name: "App and platform",
    modules: [
      {
        name: "@CrowApp · ProcessHost",
        job: "App entry point, process state, haptics, and network state.",
        href: "/docs/app/entry-and-process",
      },
      {
        name: "crow-inject",
        job: "Compile-time dependency graphs, scopes, and state holders.",
        href: "/docs/app/dependency-injection",
      },
      {
        name: "crow-system",
        job: "Notifications, background work, alarms, and permissions.",
        href: "/docs/app/system",
      },
      {
        name: "crow-guide",
        job: "Contextual inline tips, balloons, and guided tours.",
        href: "/docs/app/tips-and-tours",
      },
    ],
  },
  {
    name: "Media and motion",
    modules: [
      {
        name: "crow-motion",
        job: "Analytic springs, layout bounds, and shared-element transitions.",
        href: "/docs/ui/motion",
      },
      {
        name: "crow-image",
        job: "Image loading, decoding, and caching on Crow signals.",
        href: "/docs/ui/images",
      },
      {
        name: "crow-media",
        job: "Audio and video playback with Android MediaSession.",
        href: "/docs/app/media",
      },
    ],
  },
  {
    name: "Design",
    modules: [
      {
        name: "Unstyled building blocks",
        job: "Accessible *Base primitives to build your own design system.",
        href: "/docs/design-systems/unstyled",
      },
      {
        name: "crow-material3",
        job: "Material 3 components and dynamic wallpaper color.",
        href: "/docs/design-systems/material3",
      },
      {
        name: "crow-lens",
        job: "Tactile shadcn-inspired components and Liquid Glass.",
        href: "/docs/design-systems/lens",
      },
      {
        name: "crow-symbols",
        job: "Material Symbols variable fonts with build-time subsetting.",
        href: "/docs/design-systems/icons",
      },
      {
        name: "crow-color",
        job: "Perceptual OKLCH palettes and WCAG / APCA contrast solvers.",
        href: "/docs/design-systems/color-and-contrast",
      },
    ],
  },
] as const;

const AGENT_PILLARS = [
  {
    title: "Skills",
    description:
      "Six skills teach a coding agent Crow's UI engine, data stack, navigation, design systems, app structure and testing. crow new installs them into every project.",
    setup: "npx skills add crow-build/crow",
    href: "/docs/tools/ai-agents",
  },
  {
    title: "MCP",
    description:
      "crow mcp lets an agent build, test, read the live UI tree, drive taps and take screenshots of the running app.",
    setup: '{ "command": "crow", "args": ["mcp"] }',
    href: "/docs/tools/ai-agents",
  },
  {
    title: "llms.txt",
    description:
      "Every docs page is also plain Markdown: add .md to its URL. /llms.txt lists them all.",
    setup: "https://crow.build/llms.txt",
    href: "/docs/tools/ai-agents",
  },
] as const;

// Real output of `crow new` and `crow test` (captured for docs/start/first-app).
const LOOP_TRANSCRIPT = `$ crow new tasks
Created Crow project 'tasks' in ./tasks
  + crow.jsonc
  + src/main/kotlin/com/example/tasks/App.kt
  + src/main/kotlin/com/example/tasks/home/HomeScreen.kt
  + src/main/kotlin/com/example/tasks/home/Counter.kt
  + src/test/kotlin/com/example/tasks/home/CounterTest.kt
  + .agents/skills/ (6 Crow skills)

$ cd tasks && crow test
Tests passed: 1/1

$ crow dev
# builds, installs, launches; every save reloads the edited components`;

export default async function HomePage() {
  const ctx = getPressContext<typeof app>();
  const [counterSourceHtml, compiledLinesHtml, appStackHtml] = await Promise.all([
    highlightKotlinHtml(stripHiddenLines(COUNTER_SNIPPET_RAW)),
    highlightKotlinLines(
      COUNTER_ARTIFACT.renderedKotlinLines.map((line) => line.text).join("\n"),
    ),
    highlightKotlinHtml(APP_STACK_SNIPPET_VISIBLE),
  ]);
  const hot = LANDING_BENCHMARKS.hotReload;

  return (
    <main className="crow-home w-full overflow-x-clip bg-fd-background text-fd-foreground">
      {/* ================= 1. HERO ================= */}
      <section className="border-b border-fd-border">
        <div className="mx-auto max-w-6xl px-5 pb-16 pt-12 sm:px-6 sm:pb-20 sm:pt-20 lg:pb-24 lg:pt-24">
          <div className="grid items-center gap-12 lg:grid-cols-[minmax(0,1fr)_280px] lg:gap-16">
            <div className="min-w-0">
              <div className="mb-6 inline-flex items-center gap-2 rounded-md border border-fd-border bg-fd-card px-2.5 py-1 font-mono text-xs text-fd-muted-foreground">
                <span className="crow-lime-badge inline-block size-2 rounded-[2px]" />
                <span>{HERO_BUILD_LINE}</span>
              </div>

              <h1 className="max-w-3xl text-balance text-4xl font-semibold tracking-[-0.035em] text-fd-foreground sm:text-5xl lg:text-[60px] lg:leading-[1.05]">
                {SITE_TAGLINE}
              </h1>

              <p className="mt-5 max-w-2xl text-pretty text-base leading-relaxed text-fd-muted-foreground sm:text-lg">
                {SITE_DESCRIPTION}
              </p>

              <div className="mt-8">
                <InstallTabs />
              </div>

              <div className="mt-6 flex flex-wrap items-center gap-3">
                <Link
                  href="/docs"
                  className="crow-btn crow-btn-primary px-5 py-2.5"
                >
                  Get started
                  <ArrowRight className="size-4" />
                </Link>
                <a
                  href="https://github.com/crow-build/crow"
                  target="_blank"
                  rel="noreferrer"
                  className="crow-btn crow-btn-secondary px-5 py-2.5"
                >
                  GitHub
                  <ArrowUpRight className="size-4" />
                </a>
              </div>
            </div>

            <div className="flex items-center justify-center lg:justify-end">
              <img
                src={ctx.withBase("/crow.svg")}
                alt="Crow"
                width={256}
                height={256}
                className="h-44 w-44 object-contain sm:h-56 sm:w-56 lg:h-64 lg:w-64 dark:hidden"
              />
              <img
                src={ctx.withBase("/crow-dark.svg")}
                alt="Crow"
                width={256}
                height={256}
                className="hidden h-44 w-44 object-contain sm:h-56 sm:w-56 lg:h-64 lg:w-64 dark:block"
              />
            </div>
          </div>
        </div>
      </section>

      {/* ================= 2. FOUR PARTS, ONE MODEL ================= */}
      <section className="border-b border-fd-border">
        <div className="mx-auto max-w-6xl px-5 py-14 sm:px-6 sm:py-16">
          <div className="flex flex-col gap-2 sm:flex-row sm:items-end sm:justify-between">
            <div>
              <p className="font-mono text-xs uppercase tracking-wider text-[var(--crow-accent-text)]">
                Overview
              </p>
              <h2 className="mt-1.5 text-2xl font-semibold tracking-[-0.025em] sm:text-3xl">
                Four parts, one model.
              </h2>
            </div>
            <p className="max-w-md text-sm text-fd-muted-foreground">
              Designed together on one model of signals and ownership, so the UI
              engine, app stack, CLI, and agent tooling fit cleanly.
            </p>
          </div>

          <div className="mt-8 grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
            {FOUR_PARTS.map((part) => (
              <a
                key={part.href}
                href={part.href}
                className="group flex flex-col justify-between rounded-lg border border-fd-border bg-fd-card p-5 transition-colors hover:border-[var(--crow-border-ui)]"
              >
                <div>
                  <div className="flex items-center justify-between font-mono text-xs text-fd-muted-foreground">
                    <span>{part.index}</span>
                    <ArrowDown className="size-3.5 text-[var(--crow-accent-text)] transition-transform group-hover:translate-y-0.5" />
                  </div>
                  <h3 className="mt-3 text-base font-semibold tracking-[-0.015em] text-fd-foreground">
                    {part.title}
                  </h3>
                  <p className="mt-2 text-sm leading-relaxed text-fd-muted-foreground">
                    {part.summary}
                  </p>
                </div>
              </a>
            ))}
          </div>
        </div>
      </section>

      {/* ================= 3. THE UI ENGINE ================= */}
      <section id="ui-engine" className="scroll-mt-20 border-b border-fd-border">
        <div className="mx-auto max-w-6xl px-5 py-16 sm:px-6 sm:py-20">
          <div className="max-w-2xl">
            <p className="font-mono text-xs uppercase tracking-wider text-[var(--crow-accent-text)]">
              01 · UI engine
            </p>
            <h2 className="mt-2 text-3xl font-semibold tracking-[-0.03em] sm:text-4xl">
              Run once, update precisely.
            </h2>
            <p className="mt-3 text-base leading-relaxed text-fd-muted-foreground">
              Every{" "}
              <code className="rounded bg-fd-muted px-1.5 py-0.5 font-mono text-[0.9em] text-fd-foreground">
                @Ui
              </code>{" "}
              function runs once on mount. When a signal changes, code generated
              by the K2 compiler plugin updates only the node property that reads
              it, in the cheapest rendering phase.
            </p>
          </div>

          <div className="mt-10">
            <LiveCounter
              sourceHtml={counterSourceHtml}
              compiledLinesHtml={compiledLinesHtml}
            />
            <p className="mt-3 text-xs text-fd-muted-foreground">
              The right panel is the real output of crow-compiler for this exact
              snippet, generated at build time. The counter on the left is a web
              preview of the same logic.
            </p>
          </div>

          <div className="mt-12">
            <MeasuredResults />
            <div className="mt-4 flex items-center justify-between gap-4 text-sm">
              <span className="text-fd-muted-foreground">
                Methodology, devices and the raw runs behind every number:
              </span>
              <Link
                href="/docs/reference/benchmarks"
                className="inline-flex items-center gap-1.5 font-medium text-[var(--crow-accent-text)] underline-offset-4 hover:underline"
              >
                Benchmarks
                <ArrowRight className="size-3.5" />
              </Link>
            </div>
          </div>
        </div>
      </section>

      {/* ================= 4. EVERYTHING AN APP NEEDS ================= */}
      <section id="app-stack" className="scroll-mt-20 border-b border-fd-border">
        <div className="mx-auto max-w-6xl px-5 py-16 sm:px-6 sm:py-20">
          <div className="max-w-2xl">
            <p className="font-mono text-xs uppercase tracking-wider text-[var(--crow-accent-text)]">
              02 · Everything an app needs
            </p>
            <h2 className="mt-2 text-3xl font-semibold tracking-[-0.03em] sm:text-4xl">
              One stack, one model.
            </h2>
            <p className="mt-3 text-base leading-relaxed text-fd-muted-foreground">
              Routing, server queries, local storage, forms, dependency
              injection, media, and system services all run on the same signals
              and ownership tree.
            </p>
          </div>

          <div className="mt-10 grid gap-6 md:grid-cols-2 lg:grid-cols-3">
            {MODULE_GROUPS.map((group) => (
              <div
                key={group.name}
                className="rounded-lg border border-fd-border bg-fd-card p-5"
              >
                <h3 className="font-mono text-xs font-medium uppercase tracking-wider text-[var(--crow-accent-text)]">
                  {group.name}
                </h3>
                <ul className="mt-4 space-y-3.5">
                  {group.modules.map((mod) => (
                    <li key={mod.name} className="text-sm">
                      <Link
                        href={mod.href}
                        className="group block rounded-md -mx-2 px-2 py-1 transition-colors hover:bg-fd-accent"
                      >
                        <div className="flex items-center justify-between gap-2">
                          <span className="font-mono text-[13px] font-medium text-fd-foreground">
                            {mod.name}
                          </span>
                          <ArrowRight className="size-3.5 shrink-0 text-fd-muted-foreground transition-transform group-hover:translate-x-0.5 group-hover:text-fd-foreground" />
                        </div>
                        <p className="mt-0.5 text-xs leading-relaxed text-fd-muted-foreground">
                          {mod.job}
                        </p>
                      </Link>
                    </li>
                  ))}
                </ul>
              </div>
            ))}
          </div>

          <div className="mt-8 overflow-hidden rounded-lg border border-fd-border bg-fd-card">
            <div className="flex flex-wrap items-center justify-between gap-2 border-b border-fd-border px-4 py-2.5">
              <span className="font-mono text-xs font-medium text-fd-foreground">
                ReleaseScreen.kt
              </span>
              <span className="font-mono text-[11px] text-fd-muted-foreground">
                crow-query · crow-store · crow-router
              </span>
            </div>
            <div
              className="crow-code-panel overflow-x-auto px-4 py-4"
              dangerouslySetInnerHTML={{ __html: appStackHtml }}
            />
          </div>

          <div className="mt-12 border-t border-fd-border pt-10">
            <div className="flex flex-col gap-2 sm:flex-row sm:items-end sm:justify-between">
              <div>
                <h3 className="text-xl font-semibold tracking-[-0.02em]">
                  Unstyled building blocks first; bring your own design.
                </h3>
                <p className="mt-1 text-sm text-fd-muted-foreground">
                  Optional Material 3 and Lens design systems sit on the same
                  accessible{" "}
                  <code className="rounded bg-fd-muted px-1.5 py-0.5 font-mono text-[0.9em] text-fd-foreground">
                    *Base
                  </code>{" "}
                  primitives.
                </p>
              </div>
              <Link
                href="/docs/design-systems/unstyled"
                className="inline-flex items-center gap-1.5 text-sm font-medium text-[var(--crow-accent-text)] underline-offset-4 hover:underline"
              >
                Explore design systems
                <ArrowRight className="size-3.5" />
              </Link>
            </div>

          </div>
        </div>
      </section>

      {/* ================= 5. A FAST LOOP ================= */}
      <section id="fast-loop" className="scroll-mt-20 border-b border-fd-border">
        <div className="mx-auto max-w-6xl px-5 py-16 sm:px-6 sm:py-20">
          <div className="max-w-2xl">
            <p className="font-mono text-xs uppercase tracking-wider text-[var(--crow-accent-text)]">
              03 · A fast loop
            </p>
            <h2 className="mt-2 text-3xl font-semibold tracking-[-0.03em] sm:text-4xl">
              Edit, save, see it on your phone.
            </h2>
            <p className="mt-3 text-base leading-relaxed text-fd-muted-foreground">
              The{" "}
              <code className="rounded bg-fd-muted px-1.5 py-0.5 font-mono text-[0.9em] text-fd-foreground">
                crow
              </code>{" "}
              CLI builds, installs, and hot-reloads edits without Gradle while
              preserving state. Release builds use Gradle and Android Studio from
              the same{" "}
              <code className="rounded bg-fd-muted px-1.5 py-0.5 font-mono text-[0.9em] text-fd-foreground">
                crow.jsonc
              </code>
              .
            </p>
          </div>

          <div className="mt-10 grid gap-6 lg:grid-cols-[minmax(0,1.25fr)_minmax(0,0.75fr)]">
            <div className="overflow-hidden rounded-lg border border-fd-border bg-fd-card">
              <div className="border-b border-fd-border px-4 py-2.5 font-mono text-xs text-fd-muted-foreground">
                Terminal
              </div>
              <pre className="crow-code-panel overflow-x-auto px-4 py-4 font-mono text-[12.5px] leading-relaxed text-fd-foreground">
                <code>{LOOP_TRANSCRIPT}</code>
              </pre>
            </div>

            <div className="flex flex-col gap-3">
              <div className="rounded-lg border border-fd-border bg-fd-card p-5">
                <p className="text-3xl font-semibold tracking-[-0.03em] tabular-nums">
                  {hot.editToUiMedianSeconds} s
                </p>
                <p className="mt-1 text-sm text-fd-muted-foreground">
                  from saving a file to the change on a phone (median of{" "}
                  {hot.runs} runs, {hot.editToUiMinMs}–{hot.editToUiMaxMs} ms)
                </p>
              </div>
              <div className="rounded-lg border border-fd-border bg-fd-card p-5">
                <p className="text-3xl font-semibold tracking-[-0.03em] tabular-nums">
                  {hot.stateKeptRuns} of {hot.runs}
                </p>
                <p className="mt-1 text-sm text-fd-muted-foreground">
                  reloads kept the app&apos;s state
                </p>
              </div>
              <p className="px-1 font-mono text-[11px] leading-relaxed text-fd-muted-foreground">
                compile {hot.compileMedianMs} ms · dex {hot.dexMedianMs} ms · apply{" "}
                {hot.applyMedianMs} ms (medians, apps/showcase)
              </p>
            </div>
          </div>

          <div className="mt-6 flex flex-col gap-3 rounded-lg border border-fd-border bg-fd-card p-5 sm:flex-row sm:items-center sm:justify-between">
            <p className="text-sm text-fd-muted-foreground">
              Release builds, App Bundles, signing and Android Studio use Gradle
              with the <code className="font-mono text-fd-foreground">build.crow.app</code>{" "}
              plugin, reading the same crow.jsonc.
            </p>
            <Link
              href="/docs/tools/releasing"
              className="inline-flex shrink-0 items-center gap-1.5 text-sm font-medium text-[var(--crow-accent-text)] underline-offset-4 hover:underline"
            >
              Releasing with Gradle
              <ArrowRight className="size-3.5" />
            </Link>
          </div>
        </div>
      </section>

      {/* ================= 6. MADE FOR AGENTS ================= */}
      <section
        id="for-agents"
        className="scroll-mt-20 border-b border-fd-border"
      >
        <div className="mx-auto max-w-6xl px-5 py-16 sm:px-6 sm:py-20">
          <div className="max-w-2xl">
            <p className="font-mono text-xs uppercase tracking-wider text-[var(--crow-accent-text)]">
              04 · Made for agents
            </p>
            <h2 className="mt-2 text-3xl font-semibold tracking-[-0.03em] sm:text-4xl">
              Designed to be written by people and agents alike.
            </h2>
            <p className="mt-3 text-base leading-relaxed text-fd-muted-foreground">
              Compile-time diagnostics catch reactivity and dependency-injection
              mistakes before code ever runs, while skills, MCP, and headless UI
              tests give agents a tight feedback loop.
            </p>
          </div>

          <div className="mt-10 grid gap-4 md:grid-cols-3">
            {AGENT_PILLARS.map((item) => (
              <div
                key={item.title}
                className="flex flex-col justify-between rounded-lg border border-fd-border bg-fd-card p-5"
              >
                <div>
                  <h3 className="text-base font-semibold tracking-[-0.015em]">
                    {item.title}
                  </h3>
                  <p className="mt-2 text-sm leading-relaxed text-fd-muted-foreground">
                    {item.description}
                  </p>
                </div>
                <div className="mt-5 border-t border-fd-border pt-3">
                  <code className="block overflow-x-auto whitespace-nowrap rounded-md bg-fd-muted px-2.5 py-1.5 font-mono text-xs text-fd-foreground">
                    {item.setup}
                  </code>
                  <Link
                    href={item.href}
                    className="mt-3 inline-flex items-center gap-1.5 text-sm font-medium text-[var(--crow-accent-text)] underline-offset-4 hover:underline"
                  >
                    Read setup
                    <ArrowRight className="size-3.5" />
                  </Link>
                </div>
              </div>
            ))}
          </div>

          <div className="mt-6 rounded-lg border border-fd-border bg-fd-card p-5">
            <div className="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
              <div>
                <h3 className="text-sm font-semibold">
                  Compile-time diagnostics (
                  <code className="font-mono text-[var(--crow-accent-text)]">
                    CR1001
                  </code>
                  –
                  <code className="font-mono text-[var(--crow-accent-text)]">
                    CR1003
                  </code>
                  ,{" "}
                  <code className="font-mono text-[var(--crow-accent-text)]">
                    CR2001
                  </code>
                  –
                  <code className="font-mono text-[var(--crow-accent-text)]">
                    CR2007
                  </code>
                  )
                </h3>
                <p className="mt-1 text-sm text-fd-muted-foreground">
                  Reactive reads in plain values, writes during UI construction,
                  and broken DI scopes fail at compile time with actionable
                  codes.
                </p>
              </div>
              <Link
                href="/docs/reference/diagnostics"
                className="crow-btn crow-btn-secondary shrink-0 px-4 py-2"
              >
                Diagnostics reference
                <ArrowRight className="size-3.5" />
              </Link>
            </div>
          </div>
        </div>
      </section>

      {/* ================= 7. PRE-FOOTER BAND ================= */}
      <section className="border-b border-fd-border bg-fd-card">
        <div className="mx-auto max-w-6xl px-5 py-16 sm:px-6 sm:py-20">
          <div className="grid grid-cols-1 items-start gap-10 lg:grid-cols-[minmax(0,1fr)_minmax(0,1fr)] lg:items-center">
            <div>
              <h2 className="text-2xl font-semibold tracking-[-0.025em] sm:text-3xl">
                Open source, pre-1.0 preview.
              </h2>
              <p className="mt-3 max-w-lg text-sm leading-relaxed text-fd-muted-foreground sm:text-base">
                Crow is licensed under Apache-2.0 and built on ideas from many
                projects we are grateful for, including SolidJS, Jetpack
                Compose, SwiftUI, TanStack, and Zod. APIs are evolving toward
                1.0.
              </p>
              <div className="mt-5 flex flex-wrap items-center gap-4 text-sm">
                <a
                  href="https://github.com/crow-build/crow/blob/main/ACKNOWLEDGMENTS.md"
                  target="_blank"
                  rel="noreferrer"
                  className="inline-flex items-center gap-1 font-medium text-[var(--crow-accent-text)] underline-offset-4 hover:underline"
                >
                  Acknowledgments
                  <ArrowUpRight className="size-3.5" />
                </a>
                <Link
                  href="/docs/start/installation"
                  className="inline-flex items-center gap-1 font-medium text-fd-foreground underline-offset-4 hover:underline"
                >
                  Installation guide
                  <ArrowRight className="size-3.5" />
                </Link>
              </div>
            </div>

            <div className="flex min-w-0 lg:justify-end">
              <InstallTabs compact />
            </div>
          </div>
        </div>
      </section>

      {/* ================= 8. FOOTER ================= */}
      <footer className="bg-fd-background">
        <div className="mx-auto flex max-w-6xl flex-col gap-6 px-5 py-10 text-sm text-fd-muted-foreground sm:px-6 md:flex-row md:items-center md:justify-between">
          <div className="flex items-center gap-2.5">
            <img
              src={ctx.withBase("/crow.svg")}
              alt="Crow"
              width={22}
              height={22}
              className="size-[22px] object-contain dark:hidden"
            />
            <img
              src={ctx.withBase("/crow-dark.svg")}
              alt="Crow"
              width={22}
              height={22}
              className="hidden size-[22px] object-contain dark:block"
            />
            <span className="font-semibold text-fd-foreground">Crow</span>
            <span aria-hidden="true">·</span>
            <span className="text-xs sm:text-sm">{SITE_TAGLINE}</span>
          </div>

          <nav
            aria-label="Footer"
            className="flex flex-wrap items-center gap-x-5 gap-y-2 text-xs sm:text-sm"
          >
            <Link href="/docs" className="transition-colors hover:text-fd-foreground">
              Docs
            </Link>
            <Link
              href="/docs/reference/benchmarks"
              className="transition-colors hover:text-fd-foreground"
            >
              Benchmarks
            </Link>
            <Link
              href="/changelog"
              className="transition-colors hover:text-fd-foreground"
            >
              Changelog
            </Link>
            <a
              href={`${ctx.withBase("/api")}/`}
              className="transition-colors hover:text-fd-foreground"
            >
              API
            </a>
            <a
              href="https://github.com/crow-build/crow"
              target="_blank"
              rel="noreferrer"
              className="transition-colors hover:text-fd-foreground"
            >
              GitHub
            </a>
            <a
              href="https://github.com/crow-build/crow/blob/main/ACKNOWLEDGMENTS.md"
              target="_blank"
              rel="noreferrer"
              className="transition-colors hover:text-fd-foreground"
            >
              Acknowledgments
            </a>
            <a
              href="https://github.com/crow-build/crow/blob/main/SECURITY.md"
              target="_blank"
              rel="noreferrer"
              className="transition-colors hover:text-fd-foreground"
            >
              Security
            </a>
          </nav>
        </div>
      </footer>
    </main>
  );
}
