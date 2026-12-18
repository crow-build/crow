import { LANDING_BENCHMARKS as measurements } from "./benchmarks.generated";

// Views baseline from the same 2026-11-23 Pokédex session on Snapdragon 695
// (docs/benchmarks/pokedex-views-phone-sd695-2026-11-23.jsonl, benchmarks.mdx).
const POKEDEX_VIEWS = {
  coldStartMs: 507.5,
  jankPct: 0.39,
  frameP50Ms: 9,
  frameP99Ms: 17,
} as const;

// Memory from the later offline run, where all three apps show the same data and Crow has the
// node-memory work (docs/benchmarks/pokedex-offline-sd695-2026-12-13/README.md, pokedex-4way.jsonl:
// median PSS of 9 scroll runs per app, in MiB as the README reports it). Its frame times were skewed
// by the phone heating up, so only memory is taken from it.
const POKEDEX_MEMORY_2026_12_13 = {
  crowMb: 105.0,
  composeMb: 173.9,
  viewsMb: 146.9,
} as const;

type BarRow = {
  metric: string;
  crow: string;
  compose: string;
  ratio: string;
  crowPct: number;
};

export function Evidence({ benchmarksHref }: { benchmarksHref: string }) {
  const { e1, pokedex } = measurements;

  const e1Rows: BarRow[] = [
    {
      metric: "Update 1 of 1,000 rows",
      crow: `${e1.updateOne.crowMs} ms`,
      compose: `${e1.updateOne.composeMs} ms`,
      ratio: `${e1.updateOne.speedupX}× faster`,
      crowPct: Math.max(
        3,
        Math.round((e1.updateOne.crowMs / e1.updateOne.composeMs) * 100),
      ),
    },
    {
      metric: "Update every 10th row",
      crow: `${e1.updateTenth.crowMs} ms`,
      compose: `${e1.updateTenth.composeMs} ms`,
      ratio: `${e1.updateTenth.speedupX}× faster`,
      crowPct: Math.round(
        (e1.updateTenth.crowMs / e1.updateTenth.composeMs) * 100,
      ),
    },
    {
      metric: "Mount 1,000 rows",
      crow: `${e1.create.crowMs} ms`,
      compose: `${e1.create.composeMs} ms`,
      ratio: `${e1.create.speedupX}× faster`,
      crowPct: Math.round((e1.create.crowMs / e1.create.composeMs) * 100),
    },
    {
      metric: "Retained Java heap",
      crow: `${e1.javaHeap.crowMb} MB`,
      compose: `${e1.javaHeap.composeMb} MB`,
      ratio: `${e1.javaHeap.reductionX}× less`,
      crowPct: Math.max(
        4,
        Math.round((e1.javaHeap.crowKb / e1.javaHeap.composeKb) * 100),
      ),
    },
  ];

  const pokedexRows = [
    {
      metric: `Cold start`,
      crow: `${pokedex.coldStart.crowMs} ms`,
      compose: `${pokedex.coldStart.composeMs} ms`,
      views: `${POKEDEX_VIEWS.coldStartMs} ms`,
    },
    {
      metric: `Janky frames`,
      crow: `${pokedex.jankyFramesPerRunMedian.crowPct}%`,
      compose: `${pokedex.jankyFramesPerRunMedian.composePct}%`,
      views: `${POKEDEX_VIEWS.jankPct}%`,
    },
    {
      metric: "Frame p50 / p99",
      crow: `${pokedex.frameP50Ms.crow} / ${pokedex.frameP99Ms.crow} ms`,
      compose: `${pokedex.frameP50Ms.compose} / ${pokedex.frameP99Ms.compose} ms`,
      views: `${POKEDEX_VIEWS.frameP50Ms} / ${POKEDEX_VIEWS.frameP99Ms} ms`,
    },
    {
      metric: "Memory (PSS), 2026-12-13*",
      crow: `${POKEDEX_MEMORY_2026_12_13.crowMb.toFixed(1)} MB`,
      compose: `${POKEDEX_MEMORY_2026_12_13.composeMb} MB`,
      views: `${POKEDEX_MEMORY_2026_12_13.viewsMb} MB`,
    },
  ];

  return (
    <section className="wash" id="evidence">
      <div className="wrap chapter evidence">
        <div className="evidence-head">
          <div>
            <div className="overline">Measured on Android</div>
            <h2>Real-phone numbers, not estimates.</h2>
          </div>
          <p className="story">
            Every benchmark runs release APKs with R8 and AOT compilation on a
            mid-range phone (Snapdragon 695, 120 Hz). Views and Compose are
            tested alongside Crow under the same harness, with raw{" "}
            <code>.jsonl</code> logs committed in the repository.
          </p>
        </div>

        <div className="evidence-grid">
          <div className="evidence-panel">
            <div className="panel-head">
              <h3>Pokédex at 120 Hz</h3>
              <span>{pokedex.session}</span>
            </div>
            <p className="panel-note">
              Two-column <code>LazyVerticalGrid</code> ({pokedex.coldStart.runs}{" "}
              cold starts, {pokedex.jankyFramesPerRunMedian.scrollRuns} scroll
              runs). Views keeps the lower median frame time; Crow starts fastest
              and matches Views’ median scroll jank. *Memory is from the
              2026-12-13 run with the same offline data in all three apps, where
              Crow uses the least.
            </p>
            <div
              className="bench-table-wrap"
              tabIndex={0}
              role="region"
              aria-label="Pokédex 120 Hz benchmark results"
            >
              <table className="bench-table">
                <thead>
                  <tr>
                    <th scope="col">Metric</th>
                    <th scope="col">Crow</th>
                    <th scope="col">Compose</th>
                    <th scope="col">Views</th>
                  </tr>
                </thead>
                <tbody>
                  {pokedexRows.map((row) => (
                    <tr key={row.metric}>
                      <th scope="row">{row.metric}</th>
                      <td className="is-crow">{row.crow}</td>
                      <td>{row.compose}</td>
                      <td>{row.views}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>

          <div className="evidence-panel">
            <div className="panel-head">
              <h3>E1 · {e1.rows.toLocaleString()} reactive rows</h3>
              <span>Crow vs best Compose</span>
            </div>
            <p className="panel-note">
              Eager 1,000-row column with per-row signals and derived labels.
              Mount recorded{" "}
              <strong>
                {e1.gcDuringMount.crowSamples} /{" "}
                {e1.gcDuringMount.crowTotalSamples}
              </strong>{" "}
              GC pauses in Crow vs{" "}
              {e1.gcDuringMount.composeSamples} /{" "}
              {e1.gcDuringMount.composeTotalSamples} in Compose.
            </p>
            <dl className="bench-bars">
              {e1Rows.map((row) => (
                <div key={row.metric} className="bench-bar-row">
                  <dt>
                    <span>{row.metric}</span>
                    <em>{row.ratio}</em>
                  </dt>
                  <dd>
                    <div className="bar-line">
                      <span className="bar-label">Crow</span>
                      <span className="bar-track" aria-hidden="true">
                        <span
                          className="bar-fill is-crow"
                          style={{ width: `${row.crowPct}%` }}
                        />
                      </span>
                      <span className="bar-val is-crow">{row.crow}</span>
                    </div>
                    <div className="bar-line">
                      <span className="bar-label">Compose</span>
                      <span className="bar-track" aria-hidden="true">
                        <span className="bar-fill" style={{ width: "100%" }} />
                      </span>
                      <span className="bar-val">{row.compose}</span>
                    </div>
                  </dd>
                </div>
              ))}
            </dl>
          </div>
        </div>

        <div className="evidence-foot">
          <p>
            Single-device baseline (Xiaomi Redmi Note 11 Pro 5G, Snapdragon 695,
            Android 13). Measure your own release build on target hardware.
          </p>
          <div className="jump-links">
            <a href={benchmarksHref}>Full methodology &amp; raw data →</a>
            <a href="https://github.com/crow-build/crow/tree/main/docs/benchmarks">
              Committed .jsonl logs ↗
            </a>
          </div>
        </div>
      </div>
    </section>
  );
}
