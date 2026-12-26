import { Comparison } from "@/components/home/comparison";
import { Trail, url } from "@/components/catalog";
import { LANDING_BENCHMARKS } from "@/components/home/benchmarks.generated";

export function getConfig() {
  return {
    render: "static",
    data: {
      title: "Crow vs Jetpack Compose · A native Android UI alternative",
      description:
        "Compare signal bindings, recomposition, Android interoperability, tooling and release measurements before choosing a Kotlin UI framework for a new app.",
    },
  } as const;
}

export default function Compare() {
  const {
    coldStart,
    jankyFramesPerRunMedian: frames,
    frameP50Ms,
    frameP99Ms,
    pssMb,
  } = LANDING_BENCHMARKS.pokedex;
  return (
    <article className="wrap chapter">
      <div className="prose-block">
        <Trail>Crow vs Jetpack Compose</Trail>
        <h1 className="title">Two ways to update Android UI.</h1>
        <p className="lead">
          Crow is a Jetpack Compose alternative for new native Android apps.
          Both use declarative Kotlin. The key decision is how you want a change
          in state to reach the screen.
        </p>
      </div>
      <Comparison />
      <div className="prose-block">
        <h2 className="section-title">What happens when a price changes?</h2>
        <p>
          In Compose, reading state during composition subscribes the current
          scope to changes. Compose can recompose affected scopes and skip
          eligible work. Deferring a read to layout or drawing can skip
          composition entirely. See{" "}
          <a href="https://developer.android.com/develop/ui/compose/phases">
            Compose phases
          </a>
          .
        </p>
        <p>
          In Crow, the component mounts once. A signal read in a text binding
          updates that node when the price changes. A wider string can trigger
          layout, while a background change can stay in drawing. A conditional
          branch can still create or remove nodes.
        </p>
        <a className="more" href={url("/docs/start/from-compose")}>
          Find the Crow equivalent of a Compose API →
        </a>
        <h2 className="section-title">What would you have to move?</h2>
        <p>
          For an existing app built around Compose libraries, previews and
          ViewModels, keeping that ecosystem is usually the smaller change.
          Android supports{" "}
          <a href="https://developer.android.com/develop/ui/compose/migrate/interoperability-apis">
            incremental adoption with Views
          </a>
          .
        </p>
        <p>
          Crow owns its renderer, state lifetimes and navigation. You can embed
          a <a href={url("/docs/ui/native-view")}>platform View</a>, but
          existing composables need a rewrite. Try a screen with input, saved
          state and a back gesture before committing to a migration. Crow is
          Android-only and its pre-1.0 APIs can change.
        </p>
        <h2 className="section-title">What does a device run tell us?</h2>
        <p>
          In the repository’s offline Pokédex release comparison on one
          Snapdragon 695 phone at 120 Hz, scrolling between Compose and Crow was
          too close to call across {frames.scrollRuns} scroll runs: Compose had
          the shorter median frame ({frameP50Ms.compose} vs {frameP50Ms.crow}{" "}
          ms), Crow had the shorter p99 ({frameP99Ms.crow} vs{" "}
          {frameP99Ms.compose} ms), and median janky frames were{" "}
          {frames.composePct.toFixed(2)}% for Compose vs{" "}
          {frames.crowPct.toFixed(2)}% for Crow. Crow led on cold start across{" "}
          {coldStart.runs} launches ({coldStart.crowMs} vs {coldStart.composeMs}{" "}
          ms, with overlapping ranges) and memory after scrolling (
          {pssMb.crow.toFixed(1)} vs {pssMb.compose.toFixed(1)} MB PSS). Crow
          tints cards from their artwork; Compose does not.
        </p>
        <p>
          These results describe two implementations of one workload. Measure
          your own release build on target hardware, including slow data, font
          scaling and first launch.
        </p>
        <div className="jump-links">
          <a href={url("/docs/reference/benchmarks")}>Method and raw data →</a>
          <a href={url("/docs/start/from-compose")}>Port a component →</a>
          <a href={url("/examples")}>Kotlin examples →</a>
        </div>
      </div>
    </article>
  );
}
