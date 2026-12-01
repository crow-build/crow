import { LANDING_BENCHMARKS as B } from "@/components/home/benchmarks.generated";

/** One measured comparison: Crow's value beside Compose's, with the ratio as the headline. */
interface Result {
  headline: string;
  label: string;
  crow: string;
  compose: string;
}

// Every value comes from benchmarks.generated.ts, which site/scripts/extract-benchmarks.mjs
// computes from the raw .jsonl in docs/benchmarks (CI fails if it drifts).
const E1: Result[] = [
  {
    headline: `${B.e1.create.speedupX}×`,
    label: `faster to create ${B.e1.rows.toLocaleString("en-US")} rows`,
    crow: `${B.e1.create.crowMs} ms`,
    compose: `${B.e1.create.composeMs} ms`,
  },
  {
    headline: `${Math.round(B.e1.updateOne.speedupX)}×`,
    label: "faster to update one row",
    crow: `${B.e1.updateOne.crowMs} ms`,
    compose: `${B.e1.updateOne.composeMs} ms`,
  },
  {
    headline: `${Math.round(B.e1.javaHeap.reductionX)}×`,
    label: "less Java heap retained",
    crow: `${B.e1.javaHeap.crowMb} MB`,
    compose: `${B.e1.javaHeap.composeMb} MB`,
  },
  {
    headline: `${B.e1.gcDuringMount.crowSamples} GC`,
    label: "pauses while mounting",
    crow: `${B.e1.gcDuringMount.crowSamples} of ${B.e1.gcDuringMount.crowTotalSamples} runs`,
    compose: `${B.e1.gcDuringMount.composeSamples} of ${B.e1.gcDuringMount.composeTotalSamples} runs`,
  },
];

const POKEDEX: Result[] = [
  {
    headline: `${B.pokedex.jankyFramesPerRunMedian.crowPct}%`,
    label: "janky frames while scrolling (median run)",
    crow: `${B.pokedex.jankyFramesPerRunMedian.crowPct}%`,
    compose: `${B.pokedex.jankyFramesPerRunMedian.composePct}%`,
  },
  {
    headline: `${B.pokedex.coldStart.crowMs} ms`,
    label: `cold start (median of ${B.pokedex.coldStart.runs})`,
    crow: `${B.pokedex.coldStart.crowMs} ms`,
    compose: `${Math.round(B.pokedex.coldStart.composeMs)} ms`,
  },
];

function ResultCard({ r }: { r: Result }) {
  return (
    <div className="rounded-lg border border-fd-border bg-fd-card p-4">
      <p className="text-2xl font-semibold tracking-[-0.03em] tabular-nums text-fd-foreground">
        {r.headline}
      </p>
      <p className="mt-1 text-sm text-fd-muted-foreground">{r.label}</p>
      <dl className="mt-3 grid grid-cols-2 gap-2 border-t border-fd-border pt-3 font-mono text-xs tabular-nums">
        <div>
          <dt className="text-fd-muted-foreground">Crow</dt>
          <dd className="text-fd-foreground">{r.crow}</dd>
        </div>
        <div>
          <dt className="text-fd-muted-foreground">Compose</dt>
          <dd className="text-fd-foreground">{r.compose}</dd>
        </div>
      </dl>
    </div>
  );
}

/** The measured release results under the live counter (SITE.md §3, message 1). */
export function MeasuredResults() {
  return (
    <div>
      <div className="flex flex-wrap items-baseline justify-between gap-2">
        <h3 className="text-lg font-semibold tracking-[-0.02em]">Measured, not promised</h3>
        <p className="font-mono text-xs text-fd-muted-foreground">{B.comparisonLabel}</p>
      </div>
      <p className="mt-1 text-sm text-fd-muted-foreground">
        A list of {B.e1.rows.toLocaleString("en-US")} rows (E1, {B.e1.session.replace(/^.*\((.*)\)$/, "$1")}):
      </p>
      <div className="mt-3 grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
        {E1.map((r) => (
          <ResultCard key={r.label} r={r} />
        ))}
      </div>
      <p className="mt-6 text-sm text-fd-muted-foreground">
        A real app: the Pokédex port, scrolling at 120 Hz ({B.pokedex.session.split(" · ")[0]}):
      </p>
      <div className="mt-3 grid gap-3 sm:grid-cols-2">
        {POKEDEX.map((r) => (
          <ResultCard key={r.label} r={r} />
        ))}
      </div>
    </div>
  );
}
