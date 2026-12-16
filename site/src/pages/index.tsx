import { Flight } from "@/components/home/flight";
import { getPressContext } from "fumapress";
import { SITE_DESCRIPTION, SITE_TAGLINE, type app } from "../../press.config";
import info from "@/generated/build-info.json";
import { Copy } from "@/components/controls";
import { Landscape } from "@/components/landscape";
import { installCommandFor } from "@/lib/install-command.mjs";
import { Trails } from "@/components/home/trails";
import { Paths } from "@/components/home/paths";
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
              <a className="secondary" href="#ui-engine">
                Try the demo ↓
              </a>
            </div>
            <div className="command">
              <span aria-hidden="true">$</span>
              <code>{install}</code>
              <Copy text={install} label="Copy installer command" />
            </div>
          </div>
          <Flight poster={url("/flight.svg")} />
        </div>
      </section>
      <section className="trail-show" id="ui-engine">
        <Trails guide={url("/docs/concepts/signals#trail-guide-controls")} />
      </section>
      <section className="wrap chapter" id="app-stack">
        <Paths total={packages.length} base={url("/").replace(/\/$/, "")} />
      </section>
      <section className="wash" id="fast-loop">
        <div className="wrap chapter launch">
          <div>
            <div className="overline">Your first app</div>
            <h2>From a blank folder to your phone.</h2>
            <p className="story">
              Connect an Android device or start an emulator. With the Crow CLI
              installed, three commands get your app on screen.
            </p>
            <div className="jump-links">
              <a href={url("/docs/start/installation")}>Install Crow →</a>
              <a href={url("/jetpack-compose-alternative")}>
                Compare with Compose →
              </a>
            </div>
          </div>
          <div>
            <div className="shell-demo">
              <div>
                <span>Terminal</span>
                <Copy
                  label="Copy first app commands"
                  text={"crow new trails\ncd trails\ncrow dev"}
                />
              </div>
              {["crow new trails", "cd trails", "crow dev"].map((line) => (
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
