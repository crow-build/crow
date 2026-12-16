import { getPressContext } from "fumapress";
import { SITE_DESCRIPTION, SITE_TAGLINE, type app } from "../../press.config";
import info from "@/generated/build-info.json";
import { AgentPrompt, Copy } from "@/components/controls";
import { Landscape } from "@/components/landscape";
import { installCommandFor } from "@/lib/install-command.mjs";
import { Comparison } from "@/components/home/comparison";
import { Showcase } from "@/components/home/showcase";
import { LANDING_BENCHMARKS as measurements } from "@/components/home/benchmarks.generated";
import packages from "@/generated/packages.json";

export function getConfig() {
  return {
    render: "static",
    data: { title: SITE_TAGLINE, description: SITE_DESCRIPTION },
  } as const;
}

export default function Home() {
  const ctx = getPressContext<typeof app>();
  const url = (path: string) => ctx.withBase(path);
  const install = installCommandFor(info);
  const { hotReload } = measurements;
  const commands = ["crow new notes", "cd notes", "crow dev"];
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
              Crow is a UI framework for Android. Write your screens in Kotlin,
              change a line and see it on your device without restarting the
              app.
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
              alt=""
            />
          </div>
        </div>
      </section>
      <section className="wrap chapter compare" id="from-compose">
        <h2>Coming from Jetpack Compose?</h2>
        <p className="story">
          A Crow component runs once when it mounts. Change a signal and Crow
          updates the parts of the screen that read it. Choose a topic to
          compare the Kotlin line by line.
        </p>
        <Comparison />
        <div className="jump-links">
          <a href={url("/docs/start/from-compose")}>
            Map Compose APIs to Crow →
          </a>
          <a href={url("/jetpack-compose-alternative")}>
            Migration and benchmarks →
          </a>
          <a href="#showcase">Watch Crow on Android ↓</a>
        </div>
      </section>
      <Showcase base={url("/showcase")} />
      <section className="wrap chapter decisions">
        <h2>Will Crow fit my project?</h2>
        <div>
          <h3>Can I keep my existing Android UI?</h3>
          <p>
            You can{" "}
            <a href={url("/docs/ui/native-view")}>embed Android Views</a> in a
            Crow screen. Compose components need a rewrite. Try one screen
            before planning a migration.
          </p>
          <h3>Do I need to replace my whole stack?</h3>
          <p>
            Use <a href={url("/query")}>Query</a> to cache requests or{" "}
            <a href={url("/schema")}>Schema</a> to validate data in a Kotlin
            project without Crow UI.{" "}
            <a href={url("/packages")}>
              Explore all {packages.length} packages and tools
            </a>
            .
          </p>
          <h3>Can I test without a device?</h3>
          <p>
            <a href={url("/ui-test")}>Run a screen test on the JVM</a> to check
            taps and text. On a device, a{" "}
            <a href={url("/docs/tools/ai-agents")}>coding agent</a> can inspect
            your debug build and try the same steps.
          </p>
        </div>
      </section>
      <section className="wash" id="fast-loop">
        <div className="wrap chapter launch">
          <div>
            <div className="overline">Your first app</div>
            <h2>Run your first screen.</h2>
            <p className="story">
              Install the CLI on macOS or Linux, then connect an Android device
              or start an emulator. Run these commands to create a project and
              start hot reload.
            </p>
            <div className="jump-links">
              <a href={url("/docs/start/installation")}>Install Crow →</a>
              <a href={url("/docs/start/first-app")}>Build a task list →</a>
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
              of Showcase on a Snapdragon 695, the median time from edit to
              screen was {hotReload.editToUiMedianMs} ms.{" "}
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
