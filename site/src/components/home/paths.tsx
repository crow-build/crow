"use client";
import { useState } from "react";
import { Layers } from "../plate";

const routes = [
  {
    title: "Build a native Android app",
    description:
      "Start with plain controls. Add Material 3 or Lens, then give each screen a typed route and a back gesture.",
    links: [
      ["UI", "ui"],
      ["Material 3", "material3"],
      ["Lens", "lens"],
      ["Router", "router"],
    ],
  },
  {
    title: "Add one Kotlin library",
    description:
      "Check a form, cache a response or wire a dependency graph in an existing JVM project. Inject also needs the matching compiler plugin.",
    links: [
      ["Schema", "schema"],
      ["Query", "query"],
      ["Inject", "inject"],
      ["Signals", "signals"],
    ],
  },
  {
    title: "Let a coding agent test a screen",
    description:
      "Connect an agent to your debug build with crow mcp. It can inspect the screen, try a tap and check the result. Save the interaction as a headless test.",
    links: [
      ["Agent setup", "docs/tools/ai-agents"],
      ["Bridge", "agent-bridge"],
      ["UI Test", "ui-test"],
    ],
  },
];

export function Paths({ total, base }: { total: number; base: string }) {
  const [choice, setChoice] = useState(0);
  return (
    <div className="app-paths" id="for-agents">
      <div>
        <div className="overline">Inside Crow</div>
        <h2>Where do you want to start?</h2>
        <div className="choices">
          {routes.map((route, i) => (
            <section key={route.title}>
              <h3>
                <button
                  type="button"
                  aria-expanded={choice === i}
                  aria-disabled={choice === i}
                  aria-controls={"path-" + i}
                  onClick={() => setChoice(i)}
                >
                  {route.title}
                  <span aria-hidden="true">{choice === i ? "−" : "+"}</span>
                </button>
              </h3>
              <div hidden={choice !== i} id={"path-" + i}>
                <p>{route.description}</p>
                {route.links.map(([name, slug]) => (
                  <a className="more" href={base + "/" + slug} key={slug}>
                    {name} ↗
                  </a>
                ))}
              </div>
            </section>
          ))}
        </div>
        <a href={base + "/packages"} className="more">
          Browse all {total} packages and tools →
        </a>
      </div>
      <div className="path-print">
        <Layers active={2 - choice} pattern={2} />
        <div role="group" aria-label="Choose a starting point">
          {["Android", "Kotlin/JVM", "Agents"].map((name, i) => (
            <button
              type="button"
              key={name}
              aria-pressed={i === choice}
              onClick={() => setChoice(i)}
            >
              {name}
            </button>
          ))}
        </div>
      </div>
    </div>
  );
}
