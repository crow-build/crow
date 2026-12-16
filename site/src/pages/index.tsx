import { getPressContext } from "fumapress";
import { SITE_DESCRIPTION, SITE_TAGLINE, type app } from "../../press.config";
import info from "@/generated/build-info.json";
import { Copy } from "@/components/controls";
import { Landscape } from "@/components/landscape";
import { installCommandFor } from "@/lib/install-command.mjs";
import { LiveCounter } from "@/components/home/live-counter";
import { COUNTER_ARTIFACT as counter } from "@/components/home/counter-artifact.generated";
import {
  highlightKotlinHtml,
  highlightKotlinLines,
} from "@/components/home/highlight";
import { LANDING_BENCHMARKS as measurements } from "@/components/home/benchmarks.generated";
import packages from "@/generated/packages.json";

export function getConfig() {
  return {
    render: "static",
    data: { title: SITE_TAGLINE, description: SITE_DESCRIPTION },
  } as const;
}

export default async function Home() {
  const ctx = getPressContext<typeof app>();
  const url = (path: string) => ctx.withBase(path);
  const install = installCommandFor(info);
  const { hotReload } = measurements;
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
              Pure Kotlin<span>.</span>
            </h1>
            <p>
              Crow is a Kotlin framework for native Android apps. Build your UI
              with signals, update only what changes, and hot reload on a real
              device.
            </p>
            <div className="actions">
              <a className="primary" href={url("/docs/start/installation")}>
                Get started <span>→</span>
              </a>
              <a className="secondary" href={url("/packages")}>
                Explore packages
              </a>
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
              alt=""
            />
          </div>
        </div>
      </section>
      <section className="wrap chapter" id="ui-engine">
        <div className="overline">01 / Rendering</div>
        <div className="split">
          <h2>
            One signal.
            <br />
            One update.
          </h2>
          <div>
            <p>
              A Crow component runs once when it mounts. The compiler connects
              each reactive read to its destination. Change the count to update
              text, or switch the accent to repaint the box.
            </p>
            <a className="more" href={url("/docs/concepts/rendering")}>
              Follow a frame →
            </a>
          </div>
        </div>
        <p className="caption">
          Interactive simulation · Generated from the Kotlin compiler’s output
        </p>
        <LiveCounter
          sourceHtml={await highlightKotlinHtml(counter.source)}
          compiledLinesHtml={await highlightKotlinLines(
            counter.renderedKotlinLines.map((line) => line.text).join("\n"),
          )}
        />
        <a className="more" href={url("/jetpack-compose-alternative")}>
          How does this compare with Jetpack Compose? →
        </a>
      </section>
      <section className="wash" id="app-stack">
        <div className="wrap chapter">
          <div className="overline">02 / Packages</div>
          <div className="split">
            <h2>
              Start with
              <br />a single library.
            </h2>
            <p>
              Try validation in a JVM service or bring reactive storage to an
              existing Android app. For a new screen, choose unstyled controls,
              Material 3 or Lens.
            </p>
          </div>
          {packages
            .filter((p) =>
              ["signals", "inject", "schema", "store", "ui", "lens"].includes(
                p.slug,
              ),
            )
            .map((p) => (
              <a className="package-link" href={url("/" + p.slug)} key={p.slug}>
                <b>{p.name}</b>
                <span>{p.title}</span>
                <small>{p.adoption}</small>
                <em>↗</em>
              </a>
            ))}
          <a className="more" href={url("/packages")}>
            All {packages.length} packages and tools →
          </a>
        </div>
      </section>
      <section className="wrap chapter" id="fast-loop">
        <div className="overline">03 / Development</div>
        <div className="split">
          <h2>
            Edit on your laptop.
            <br />
            See it on Android.
          </h2>
          <div>
            <p>
              Run <code>crow dev</code> to build, install and watch your app.
              Compatible edits keep the screen open. Android Studio and Gradle
              read the same manifest when you’re ready to ship.
            </p>
            <a className="more" href={url("/cli")}>
              Set up the CLI →
            </a>
          </div>
        </div>
        <div className="measure">
          <strong>{hotReload.editToUiMedianMs} ms</strong>
          <div>
            Median edit to screen in {hotReload.runs} warm development reloads
            of Showcase on a Snapdragon 695. State survived{" "}
            {hotReload.stateKeptRuns} of {hotReload.runs} edits.
            <br />
            <a className="more" href={url("/docs/reference/benchmarks")}>
              Read the measurements →
            </a>
          </div>
        </div>
      </section>
      <section className="wash" id="for-agents">
        <div className="wrap chapter">
          <div className="overline">04 / Automation</div>
          <div className="split">
            <h2>
              Give your agent
              <br />a running app.
            </h2>
            <div>
              <p>
                Use <code>crow mcp</code> to let a coding agent build a debug
                app, inspect its semantic tree and try an interaction. Keep a
                headless test for the behavior it found.
              </p>
              <a className="more" href={url("/docs/tools/ai-agents")}>
                Connect an agent →
              </a>
              <a className="more" href={url("/examples")}>
                Browse examples →
              </a>
            </div>
          </div>
        </div>
      </section>
    </>
  );
}
