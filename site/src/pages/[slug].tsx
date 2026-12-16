import { walkthroughs } from "@/components/walkthroughs";
import products from "@/generated/packages.json";
import info from "@/generated/build-info.json";
import { Code, Rows, Trail, url, type Product } from "@/components/catalog";
import { Lab } from "@/components/labs";

export function getConfig() {
  return {
    render: "static",
    staticPaths: products.map((p) => p.slug),
  } as const;
}

function Requirements({ p }: { p: Product }) {
  if (p.slug === "cli")
    return (
      <>
        Use macOS or Linux. Open a new terminal after installation. Run{" "}
        <code>crow setup</code> if the JDK or Android SDK is missing.
      </>
    );
  if (p.slug === "gradle-plugin")
    return (
      <>
        Add the Crow repository to <code>pluginManagement</code> in settings. If
        AGP is already declared in the root, omit its version in the app module.
        Apply <code>build.crow.routes</code> separately only for manual route
        generation.
      </>
    );
  if (p.slug === "inject")
    return (
      <>
        Start with a Kotlin/JVM {info.kotlin} module. Install both artifacts in
        the module that creates the graph. The Android app plugin handles the
        compiler path for Crow apps.
      </>
    );
  if (p.slug === "bom")
    return (
      <>
        Import the platform in each Gradle module that consumes Crow
        dependencies. Keep versions off individual library declarations.
      </>
    );
  if (p.slug === "live-android")
    return (
      <>
        Run <code>crow dev</code> for automatic wiring. For a manually
        integrated debug build, use this dependency and the matching host
        tooling.
      </>
    );
  if (p.slug === "compiler")
    return (
      <>
        Use the CLI or the Crow app plugin for an Android project. For manual
        Kotlin/JVM setup, configure the compiler classpath separately from your
        runtime libraries.
      </>
    );
  if (p.adoption === "Build & tooling")
    return (
      <>
        Use the <a href={url("/cli")}>Crow CLI</a> for app development. The
        dependency below is for a JVM tool integrating the engine directly.
      </>
    );
  if (p.requiresUi)
    return (
      <>
        Start with a{" "}
        <a href={url("/docs/start/installation")}>Crow Android project</a>{" "}
        running the Crow compiler, with compile SDK 36. Add this to the app
        module in a manually configured Gradle build.
      </>
    );
  return (
    <>
      Use a {p.platform} module.{" "}
      {p.slug === "store"
        ? "The AAR works in an existing Android project."
        : "You can use the library without installing Crow UI."}{" "}
      Add this dependency to the module’s Gradle build.
    </>
  );
}

function Alternatives() {
  return (
    <section className="wrap chapter prose-block">
      <h2 className="section-title">Choosing a Kotlin DI library</h2>
      <p>
        Choose <a href="https://dagger.dev/hilt/">Hilt</a> for Android
        components with established Hilt scopes.{" "}
        <a href="https://dagger.dev/dev-guide/">Dagger</a> offers explicit
        component graphs and generated wiring.{" "}
        <a href="https://insert-koin.io/">Koin</a> supports a Kotlin DSL and
        optional compiler checks, including projects that share code across
        platforms.
      </p>
      <p>
        Inject fits JVM code pinned to Crow’s Kotlin version or an app that
        already uses Crow owners. It checks the graph inside K2. Budget for
        plugin version alignment and explicit migrations of existing scopes.
      </p>
    </section>
  );
}

export default function ProductPage({ slug }: { slug: string }) {
  const p = products.find((item) => item.slug === slug);
  if (!p) throw Error("Unknown package " + slug);
  const docs = url("/docs/" + p.guide);
  const test = p.example.language.includes("test");
  const hasLab = ["inject", "color", "schema", "signals"].includes(slug);
  const sample = (
    <div className="package-example">
      <Code
        label={p.example.language}
        code={p.example.code}
        full={p.example.full}
      />
      {test && (
        <p>
          This excerpt uses the fixtures and imports in the linked test file.
        </p>
      )}
      {p.example.additionalPackages.length > 0 && (
        <p>
          This example also uses{" "}
          {p.example.additionalPackages.map((d) => (
            <a key={d} href={url("/" + d)}>
              crow-{d}
            </a>
          ))}
          .
        </p>
      )}
    </div>
  );
  return (
    <>
      <section className="wrap chapter">
        <Trail nested>{p.name}</Trail>
        <div className="product">
          <div>
            <div className="overline">
              Crow {p.name} · {p.version || "Source checkout"}
            </div>
            <h1 className="title">{p.title}</h1>
            <p className="lead">{p.description}</p>
            <div className="actions">
              <a className="primary" href="#setup">
                {p.installation ? "Install" : "Requirements"} <span>↓</span>
              </a>
              <a className="secondary" href={docs}>
                Read the guide
              </a>
            </div>
            <div className="metadata">
              <span>{p.platform}</span>
              <span>{p.adoption}</span>
              <span>{p.availability}</span>
            </div>
          </div>
          {hasLab ? <Lab slug={slug} /> : sample}
        </div>
      </section>
      <section id="setup" className="wash">
        <div className="wrap chapter">
          <div className="article">
            <div>
              <div className="overline">Setup</div>
              <h2 className="section-title">
                {p.installation
                  ? "Install Crow " + p.name
                  : "Build from source"}
              </h2>
              {p.installation ? (
                <p>
                  <Requirements p={p} />
                </p>
              ) : (
                <p>
                  This page describes the repository checkout. Use a matching
                  source build to try this API. No released coordinate is
                  asserted here.
                </p>
              )}
              <div className="metadata">
                <a href={p.source}>Source ↗</a>
                {p.api && (
                  <a href={url("/api/crow-" + p.slug + "/")}>
                    API reference ↗
                  </a>
                )}
                <a href={url("/" + p.slug + ".md")}>Markdown</a>
              </div>
            </div>
            <div>
              {p.installation && (
                <Code
                  label={slug === "cli" ? "Shell" : "build.gradle.kts"}
                  code={
                    (p.repositorySetup ? p.repositorySetup + "\n\n" : "") +
                    p.installation
                  }
                />
              )}
              {p.coordinate && (
                <p>
                  Kotlin {info.kotlin} ·{" "}
                  <a href={url("/docs/start/installation")}>Repository setup</a>{" "}
                  · <code>https://maven.crow.build</code>
                </p>
              )}
              {p.dependencies.length > 0 && (
                <div className="metadata">
                  {slug === "bom" ? "Manages" : "Direct Crow dependencies"}
                  {p.dependencies.map((d) => (
                    <a key={d} href={url("/" + d)}>
                      crow-{d}
                    </a>
                  ))}
                </div>
              )}
            </div>
          </div>
          <div className="article">
            <div>
              <div className="overline">
                {test ? "From the test suite" : "In practice"}
              </div>
              <h2 className="section-title">
                {hasLab ? p.flow.join(" → ") : "How " + p.name + " works"}
              </h2>
              <p>{p.scenario}</p>
              <a className="more" href={p.example.source}>
                {test ? "Open the full test" : "Example source"} ↗
              </a>
            </div>
            <div>
              {hasLab ? (
                sample
              ) : (
                <ol className="walkthrough">
                  {p.flow.map((name, i) => (
                    <li key={name}>
                      <b>{name}</b>
                      <p>{walkthroughs[slug][i]}</p>
                    </li>
                  ))}
                </ol>
              )}
            </div>
          </div>
        </div>
      </section>
      {slug === "inject" && <Alternatives />}
      <section className="wrap chapter faq">
        <h2 className="section-title">Using Crow {p.name}</h2>
        <details open>
          <summary>{p.question}</summary>
          <p>{p.answer}</p>
        </details>
        <details>
          <summary>Does this require Crow UI?</summary>
          <p>
            {p.requiresUi
              ? "Yes. This Android package belongs in a Crow application."
              : p.independentOfCrowUi
                ? "No. Use the setup above in an existing project. Crow dependencies will still resolve transitively."
                : "This is development tooling. Keep build tools separate from the app runtime."}
          </p>
        </details>
        <div className="jump-links">
          <a href={docs}>Continue to the guide →</a>
          <a href={url("/docs/reference/diagnostics")}>
            Compiler diagnostics →
          </a>
        </div>
      </section>
      <section className="wrap shelf">
        <h2 className="section-title">Related packages</h2>
        <Rows items={products.filter((r) => p.related.includes(r.slug))} />
      </section>
    </>
  );
}
