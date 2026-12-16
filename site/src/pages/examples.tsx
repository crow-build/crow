import { LiveCounter } from "@/components/home/live-counter";
import { COUNTER_ARTIFACT as counter } from "@/components/home/counter-artifact.generated";
import {
  highlightKotlinHtml,
  highlightKotlinLines,
} from "@/components/home/highlight";
import { Code, Trail, url } from "@/components/catalog";
import {
  APP_STACK_SNIPPET_RAW,
  APP_STACK_SNIPPET_VISIBLE,
} from "@/components/home/app-stack-snippet";
import products from "@/generated/packages.json";

export function getConfig() {
  return {
    render: "static",
    data: {
      title: "Kotlin examples for Android and the JVM · Crow",
      description:
        "Run a signal-backed counter, build a typed dependency graph, lay out a profile screen and test UI changes. Open complete Crow sample apps.",
    },
  } as const;
}

export default async function Examples() {
  return (
    <div className="wrap chapter">
      <Trail>Examples</Trail>
      <h1 className="title">From a value to a screen.</h1>
      <p className="lead">
        Work through a Kotlin example, then open the guide for the surrounding
        project. The first two run on the JVM. The screen and its test need an
        Android project.
      </p>
      <div className="jump-links">
        <a href={url("/docs/concepts/signals#trail-guide-controls")}>
          Trail guide controls →
        </a>
        <a href="#compiler-trace">Compiler lab →</a>
        <a href={url("/docs/start/first-app")}>Build a task list →</a>
        <a href="https://github.com/crow-build/crow/tree/main/apps/showcase">
          Showcase app ↗
        </a>
        <a href="https://github.com/crow-build/crow/tree/main/apps/raven">
          Raven source ↗
        </a>
      </div>
      <div className="chapter">
        {["signals", "inject", "ui", "ui-test"].map((slug, i) => {
          const p = products.find((item) => item.slug === slug);
          if (!p) throw Error("Example package missing");
          return (
            <section key={slug} className="article">
              <div>
                <div className="overline">
                  0{i + 1} / {p.name}
                </div>
                <h2 className="section-title">
                  {
                    [
                      "Keep a counter in plain Kotlin",
                      "Construct a dependency graph",
                      "Arrange a profile header",
                      "Drive a counter headlessly",
                    ][i]
                  }
                </h2>
                <p>
                  {
                    [
                      "Instantiate CounterState, call increment() and check that count is 1. Change step to test a different increment.",
                      "Run main with the compiler plugin installed. The generated graph supplies a Clock when it constructs the reminder.",
                      "Try a long name and inspect the relationship between alignment, line height and available space.",
                      "Run the test through crow test. Change the expected count and confirm that the assertion catches the difference.",
                    ][i]
                  }
                </p>
                <a className="more" href={url("/" + slug)}>
                  Package setup →
                </a>
                <a className="more" href={url("/docs/" + p.guide)}>
                  Guide →
                </a>
              </div>
              <Code
                label="Kotlin"
                code={p.example.code}
                full={p.example.full}
              />
            </section>
          );
        })}
        <section className="article">
          <div>
            <div className="overline">05 / Integration</div>
            <h2 className="section-title">Pin a release</h2>
            <p>
              Combine Query, Store and Router in a Material 3 screen. Supply
              your own ReleaseApi implementation before mounting the screen,
              then navigate to the notes for the pinned version.
            </p>
            <a className="more" href={url("/docs/app/data-fetching")}>
              Set up the query client →
            </a>
          </div>
          <Code
            label="Kotlin"
            code={APP_STACK_SNIPPET_VISIBLE}
            full={APP_STACK_SNIPPET_RAW.replaceAll(" // hide", "")}
          />
        </section>
        <section className="chapter" id="compiler-trace">
          <div className="overline">06 / Compiler lab</div>
          <h2 className="section-title">Trace a UI update</h2>
          <p className="story">
            Increment the count or change the accent. The browser simulates the
            screen and highlights the branch from the actual Kotlin compiler
            output.
          </p>
          <a className="more" href={url("/docs/concepts/rendering")}>
            How rendering works →
          </a>
          <div className="mt-8">
            <LiveCounter
              sourceHtml={await highlightKotlinHtml(counter.source)}
              compiledLinesHtml={await highlightKotlinLines(
                counter.renderedKotlinLines.map((line) => line.text).join("\n"),
              )}
            />
          </div>
        </section>
      </div>
    </div>
  );
}
