import { getPressContext } from "fumapress";
import { SITE_DESCRIPTION, SITE_TAGLINE, type app } from "../../press.config";
import info from "@/generated/build-info.json";
import { AgentPrompt, Copy } from "@/components/controls";
import { Landscape } from "@/components/landscape";
import { installCommandFor } from "@/lib/install-command.mjs";
import { Comparison } from "@/components/home/comparison";
import { Evidence } from "@/components/home/evidence";
import { PhaseTrace } from "@/components/home/phase-trace";
import { Showcase } from "@/components/home/showcase";
import { LANDING_BENCHMARKS as measurements } from "@/components/home/benchmarks.generated";
import packages from "@/generated/packages.json";

export function getConfig() {
  return {
    render: "static",
    data: { title: SITE_TAGLINE, description: SITE_DESCRIPTION },
  } as const;
}

const AGENT_SESSION_STEPS = [
  {
    tool: "crow_diagnostics",
    arg: "project: .",
    result: "0 errors · K2 + CR1001–CR2007 clean",
  },
  {
    tool: "crow_test",
    arg: "filter: CheckoutCard",
    result: "5 passed · JVM + Robolectric headless",
  },
  {
    tool: "crow_session",
    arg: "action: start, device: phone",
    result: "Android 15 headless ready · no emulator",
  },
  {
    tool: "crow_act",
    arg: 'press "Add one", screenshot: true',
    result: 'Settled · "Qty 2 · $48" · WebP attached',
  },
  {
    tool: "crow_build",
    arg: "release: true, bundle: true",
    result: "Signed .aab built without Gradle",
  },
] as const;

export default function Home() {
  const ctx = getPressContext<typeof app>();
  const url = (path: string) => ctx.withBase(path);
  const install = installCommandFor(info);
  const { e1, pokedex, hotReload } = measurements;
  const commands = ["crow new notes", "cd notes", "crow dev"];

  const proofItems = [
    {
      value: `${e1.lazyUpdateTen.crowMs.toFixed(1)} ms`,
      label: "Update 10 visible rows",
      note: `${e1.lazyUpdateTen.speedupX.toFixed(1)}× vs Compose · lazy list`,
    },
    {
      value: `${pokedex.pssMb.crow.toFixed(1)} MB`,
      label: "Pokédex memory (PSS)",
      note: `vs ${pokedex.pssMb.compose.toFixed(1)} MB Compose · 120 Hz`,
    },
    {
      value: `${hotReload.editToUiMedianMs} ms`,
      label: "Edit-to-UI hot reload",
      note: `State kept ${hotReload.stateKeptRuns}/${hotReload.runs} · crow dev`,
    },
    {
      value: `${e1.gcDuringMount.crowSamples} / ${e1.gcDuringMount.crowTotalSamples}`,
      label: "GC pauses during mount",
      note: `${e1.javaHeap.crowMb} MB Java heap · E1`,
    },
  ];

  return (
    <>
      <section className="sky">
        <Landscape />
        <div className="wrap opening">
          <div className="intro">
            <a className="edition" href={url("/changelog")}>
              <i />
              Crow {info.version === "main" ? info.commit : "v" + info.version}
              <span>/</span> Release notes ↗
            </a>
            <h1>
              Native Android<span>.</span>
              <br />
              Zero recomposition<span>.</span>
            </h1>
            <p>
              Crow is an Android-only Kotlin UI framework compiled with K2
              directly to HWUI <code>RenderNode</code>s. Components run once at
              mount, signals update the exact property that changed, and{" "}
              <code>crow dev</code> hot-reloads on your phone without Gradle.
            </p>
            <div className="actions">
              <a className="primary" href={url("/docs/start/installation")}>
                Get started <span>→</span>
              </a>
              <AgentPrompt install={install} />
            </div>
            <div className="command">
              <span aria-hidden="true">$</span>
              <code>{install}</code>
              <Copy text={install} label="Copy installer command" />
            </div>
          </div>
          <div className="flight">
            <img
              width="760"
              height="610"
              fetchPriority="high"
              src={url("/flight.svg")}
              alt="A crow in flight against the setting sun"
            />
          </div>
        </div>
      </section>
      <div className="proof-band">
        <div className="wrap proof-grid">
          {proofItems.map((item) => (
            <div key={item.label} className="proof-cell">
              <strong>{item.value}</strong>
              <span>{item.label}</span>
              <small>{item.note}</small>
            </div>
          ))}
        </div>
        <div className="wrap proof-meta">
          <span>
            Release R8 AOT builds on one Snapdragon 695 phone (120 Hz).
          </span>
          <a href="#evidence">Read the benchmarks ↓</a>
        </div>
      </div>

      <section className="wrap chapter model" id="how-it-works">
        <div className="model-grid">
          <div className="model-copy">
            <div className="overline">How Crow updates the screen</div>
            <h2>Run once. Update one property.</h2>
            <p className="story">
              Instead of re-running UI functions when state changes, Crow
              lowers local signals in the K2 compiler into direct node updates.
            </p>
            <ol className="model-beats">
              <li>
                <b>Mount once</b>
                <span>
                  <code>@Ui</code> functions execute once to build the retained{" "}
                  <code>RenderNode</code> tree. No <code>remember</code>, no{" "}
                  <code>@Stable</code>, no recomposition scopes.
                </span>
              </li>
              <li>
                <b>Lower in K2</b>
                <span>
                  The compiler turns local signals into plain fields and dirty
                  bitmasks, catching reactive and DI mistakes (
                  <code>CR1001</code>–<code>CR2007</code>) at compile time.
                </span>
              </li>
              <li>
                <b>Touch the cheapest phase</b>
                <span>
                  Writes propagate straight to the narrowest render phase:
                  layer, draw, placement, layout, or structure.
                </span>
              </li>
            </ol>
            <div className="jump-links">
              <a href={url("/examples#compiler-trace")}>
                Inspect compiled K2 output →
              </a>
              <a href={url("/docs/concepts/rendering")}>How rendering works →</a>
            </div>
          </div>
          <PhaseTrace />
        </div>
      </section>

      <Evidence benchmarksHref={url("/docs/reference/benchmarks")} />

      <Showcase
        base={url("/showcase")}
        links={{
          ui: url("/ui"),
          material3: url("/material3"),
          lens: url("/lens"),
          signals: url("/signals"),
          query: url("/query"),
          schema: url("/schema"),
          inject: url("/inject"),
          packages: url("/packages"),
          packagesCount: packages.length,
        }}
      />

      <section className="wrap chapter agents" id="agents">
        <div className="agents-grid">
          <div className="agents-copy">
            <div className="overline">Built for humans &amp; coding agents</div>
            <h2>One semantic tree for TalkBack and agents.</h2>
            <p className="story">
              Crow treats coding agents as first-class Android developers — with
              a semantic runtime bridge, an MCP server, and a headless Android
              15 device that runs without an emulator or KVM.
            </p>
            <dl className="agents-pillars">
              <div>
                <dt>Semantic Agent Bridge</dt>
                <dd>
                  Agents inspect and drive the same accessibility tree TalkBack
                  reads (<code>snapshot</code>, <code>query</code>,{" "}
                  <code>act</code>), with ambiguity errors and whole-subtree
                  secret redaction. No separate test IDs or UI registry.
                </dd>
              </div>
              <div>
                <dt>Headless device &amp; crow mcp</dt>
                <dd>
                  Start a live Android 15 session on a 2 GB Linux VM or laptop,
                  hot-reload Kotlin edits, and capture screenshots over 12 MCP
                  tools — plus six bundled Agent Skills installed by{" "}
                  <code>crow new</code>.
                </dd>
              </div>
              <div>
                <dt>Zero-Gradle loop, Gradle optional</dt>
                <dd>
                  <code>crow dev</code>, <code>crow test</code>, and{" "}
                  <code>crow build</code> run through one persistent daemon with
                  zero Gradle overhead. Add <code>build.crow.app</code> when you
                  want Gradle or Android Studio from the same{" "}
                  <code>crow.jsonc</code>.
                </dd>
              </div>
            </dl>
            <div className="jump-links">
              <a href={url("/docs/tools/ai-agents")}>AI agents &amp; MCP →</a>
              <a href={url("/docs/tools/cloud-and-headless")}>
                Cloud &amp; headless Android →
              </a>
              <a href={url("/ui-test")}>Headless UI tests →</a>
            </div>
          </div>

          <div className="agent-console" aria-label="Example crow mcp loop">
            <div className="agent-console-head">
              <b>crow mcp</b>
              <span>Shared crow-daemon · headless Android 15</span>
            </div>
            <ol className="agent-trace">
              {AGENT_SESSION_STEPS.map((step, i) => (
                <li key={step.tool}>
                  <span className="trace-index" aria-hidden="true">
                    0{i + 1}
                  </span>
                  <div className="trace-body">
                    <div className="trace-call">
                      <code>{step.tool}</code>
                      <span>{step.arg}</span>
                    </div>
                    <div className="trace-result">{step.result}</div>
                  </div>
                </li>
              ))}
            </ol>
            <div className="agent-console-foot">
              Same tools drive a real phone over USB or{" "}
              <code>ADB_SERVER_SOCKET</code>.
            </div>
          </div>
        </div>
      </section>

      <section className="wrap chapter compare" id="from-compose">
        <div className="overline">Side by side</div>
        <h2>Coming from Jetpack Compose?</h2>
        <p className="story">
          Both frameworks use declarative Kotlin; the difference is how a state
          change reaches the screen. Choose a topic to compare lines side by
          side. You can{" "}
          <a href={url("/docs/ui/native-view")}>embed Android Views</a> inside a
          Crow screen, while existing Compose screens need a rewrite.
        </p>
        <Comparison />
        <div className="jump-links">
          <a href={url("/docs/start/from-compose")}>
            Map Compose APIs to Crow →
          </a>
          <a href={url("/jetpack-compose-alternative")}>
            Migration guide &amp; trade-offs →
          </a>
          <a href={url("/docs/ui/native-view")}>Embed platform Views →</a>
        </div>
      </section>

      <section className="wash" id="fast-loop">
        <div className="wrap chapter launch">
          <div>
            <div className="overline">Start in a minute</div>
            <h2>Three commands to a live screen.</h2>
            <p className="story">
              Install the CLI on macOS or Linux, connect an Android phone or
              start a headless session, and watch edits land without restarting
              the app. Prefer Gradle or Android Studio? Pass{" "}
              <code>--gradle</code> to <code>crow new</code>.
            </p>
            <div className="jump-links">
              <a href={url("/docs/start/installation")}>Installation guide →</a>
              <a href={url("/docs/start/first-app")}>Build a task list →</a>
              <a href={url("/packages")}>Browse all {packages.length} packages →</a>
            </div>
          </div>
          <div>
            <div className="shell-demo">
              <div>
                <span>Terminal</span>
                <Copy
                  label="Copy first app commands"
                  text={commands.join("\n")}
                />
              </div>
              {commands.map((line) => (
                <code key={line}>
                  <span aria-hidden="true">$ </span>
                  {line}
                </code>
              ))}
            </div>
            <p>
              Keep editing with the app open. In {hotReload.runs} warm reloads
              of Showcase on a Snapdragon 695, the median edit-to-screen time
              was {hotReload.editToUiMedianMs} ms ({hotReload.stateKeptRuns}/
              {hotReload.runs} runs kept UI state).{" "}
              <a href={url("/docs/reference/benchmarks")}>
                See the measurements
              </a>
              .
            </p>
          </div>
        </div>
      </section>
    </>
  );
}
