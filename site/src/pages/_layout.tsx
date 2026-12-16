import type { ReactNode } from "react";
import { getPressContext } from "fumapress";
import type { app } from "../../press.config";
import info from "@/generated/build-info.json";
import { Controls } from "@/components/controls";

const github = "https://github.com/crow-build/crow";

export default function Layout({ children }: { children: ReactNode }) {
  const ctx = getPressContext<typeof app>();
  const url = (path: string) => ctx.withBase(path);
  const channel = info.channel === "production" ? "" : "-" + info.channel;
  const logo = (
    <a className="signature" href={url("/")}>
      <img
        className="day"
        width="38"
        height="38"
        alt=""
        src={url(`/crow${channel}.svg`)}
      />
      <img
        className="night"
        width="38"
        height="38"
        alt=""
        src={url(`/crow${channel}-dark.svg`)}
      />
      Crow
    </a>
  );
  const links = (
    <>
      <a href={url("/docs")}>Docs</a>
      <a href={url("/packages")}>Packages</a>
      <a href={url("/examples")}>Examples</a>
      <a href={url("/api/")}>
        API<span aria-hidden="true"> ↗</span>
      </a>
      <a href={url("/changelog")}>Changelog</a>
    </>
  );
  return (
    <div className="press">
      <a className="jump" href="#content">
        Skip to content
      </a>
      <header>
        <div className="wrap mast">
          {logo}
          <nav aria-label="Main">{links}</nav>
          <div className="utilities">
            <Controls />
            <a className="repo" href={github}>
              GitHub <span aria-hidden="true">↗</span>
            </a>
            <details>
              <summary aria-label="Navigation">
                <svg width="23" height="20" viewBox="0 0 23 20">
                  <path d="M1 5h21M1 14h21" />
                </svg>
              </summary>
              <nav aria-label="Mobile">
                {links}
                <a href={github}>GitHub ↗</a>
              </nav>
            </details>
          </div>
        </div>
      </header>
      <main id="content">{children}</main>
      <footer>
        <div className="wrap">
          {logo}
          <div>
            <b>Learn</b>
            {links}
          </div>
          <div>
            <b>Evaluate</b>
            <a href={url("/jetpack-compose-alternative")}>Crow vs Compose</a>
            <a href={url("/docs/reference/benchmarks")}>Benchmarks</a>
            <a href={url("/docs/tools/ai-agents")}>Coding agents</a>
            <a href={url("/packages.json")}>Package manifest</a>
            <a href={url("/llms.txt")}>llms.txt</a>
          </div>
          <div>
            <b>Project</b>
            <a href={github}>GitHub ↗</a>
            {["ROADMAP.md", "ACKNOWLEDGMENTS.md", "SECURITY.md", "LICENSE"].map(
              (file, i) => (
                <a
                  key={file}
                  href={
                    github + "/blob/main/" + (i === 0 ? "docs/" : "") + file
                  }
                >
                  {["Roadmap", "Acknowledgments", "Security", "Apache 2.0"][i]}
                </a>
              ),
            )}
          </div>
        </div>
      </footer>
    </div>
  );
}
