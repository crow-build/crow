import { LANDING_BENCHMARKS as measurements } from "./benchmarks.generated";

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
      metric: "Lazy list: update 10 visible rows",
      crow: `${e1.lazyUpdateTen.crowMs.toFixed(1)} ms`,
      compose: `${e1.lazyUpdateTen.composeMs.toFixed(1)} ms`,
      ratio: `${e1.lazyUpdateTen.speedupX.toFixed(1)}× faster`,
      crowPct: Math.round(
        (e1.lazyUpdateTen.crowMs / e1.lazyUpdateTen.composeMs) * 100,
      ),
    },
    {
      metric: "Lazy list: update 1 visible row",
      crow: `${e1.lazyUpdateOne.crowMs.toFixed(1)} ms`,
      compose: `${e1.lazyUpdateOne.composeMs.toFixed(1)} ms`,
      ratio: `${e1.lazyUpdateOne.speedupX.toFixed(1)}× faster`,
      crowPct: Math.round(
        (e1.lazyUpdateOne.crowMs / e1.lazyUpdateOne.composeMs) * 100,
      ),
    },
    {
      metric: "Eager: update 1 of 1,000 rows",
      crow: `${e1.updateOne.crowMs.toFixed(1)} ms`,
      compose: `${e1.updateOne.composeMs.toFixed(1)} ms`,
      ratio: `${e1.updateOne.speedupX.toFixed(1)}× faster`,
      crowPct: Math.max(
        3,
        Math.round((e1.updateOne.crowMs / e1.updateOne.composeMs) * 100),
      ),
    },
    {
      metric: "Eager: update every 10th row",
      crow: `${e1.updateTenth.crowMs.toFixed(1)} ms`,
      compose: `${e1.updateTenth.composeMs.toFixed(1)} ms`,
      ratio: `${e1.updateTenth.speedupX.toFixed(1)}× faster`,
      crowPct: Math.round(
        (e1.updateTenth.crowMs / e1.updateTenth.composeMs) * 100,
      ),
    },
    {
      metric: "Eager: mount 1,000 rows",
      crow: `${e1.create.crowMs.toFixed(1)} ms`,
      compose: `${e1.create.composeMs.toFixed(1)} ms`,
      ratio: `${e1.create.speedupX.toFixed(1)}× faster`,
      crowPct: Math.round((e1.create.crowMs / e1.create.composeMs) * 100),
    },
    {
      metric: "Retained Java heap",
      crow: `${e1.javaHeap.crowMb} MB`,
      compose: `${e1.javaHeap.composeMb.toFixed(1)} MB`,
      ratio: `${e1.javaHeap.reductionX.toFixed(1)}× less`,
      crowPct: Math.max(
        4,
        Math.round((e1.javaHeap.crowKb / e1.javaHeap.composeKb) * 100),
      ),
    },
  ];

  const pokedexRows = [
    {
      metric: "Cold start",
      crow: `${pokedex.coldStart.crowMs} ms`,
      compose: `${pokedex.coldStart.composeMs} ms`,
      views: `${pokedex.coldStart.viewsMs} ms`,
    },
    {
      metric: "Janky frames",
      crow: `${pokedex.jankyFramesPerRunMedian.crowPct.toFixed(2)}%`,
      compose: `${pokedex.jankyFramesPerRunMedian.composePct.toFixed(2)}%`,
      views: `${pokedex.jankyFramesPerRunMedian.viewsPct.toFixed(2)}%`,
    },
    {
      metric: "Frame p50 / p99",
      crow: `${pokedex.frameP50Ms.crow} / ${pokedex.frameP99Ms.crow} ms`,
      compose: `${pokedex.frameP50Ms.compose} / ${pokedex.frameP99Ms.compose} ms`,
      views: `${pokedex.frameP50Ms.views} / ${pokedex.frameP99Ms.views} ms`,
    },
    {
      metric: "Memory (PSS)",
      crow: `${pokedex.pssMb.crow.toFixed(1)} MB`,
      compose: `${pokedex.pssMb.compose.toFixed(1)} MB`,
      views: `${pokedex.pssMb.views.toFixed(1)} MB`,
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
              Same offline dataset in all three apps ({pokedex.coldStart.runs}{" "}
              cold starts, {pokedex.jankyFramesPerRunMedian.scrollRuns} scroll
              runs at 33.2–34.1 °C, light theme). Scrolling between Compose and
              Crow is too close to call (p50 {pokedex.frameP50Ms.compose} vs{" "}
              {pokedex.frameP50Ms.crow} ms, p99 {pokedex.frameP99Ms.compose} vs{" "}
              {pokedex.frameP99Ms.crow} ms, janky{" "}
              {pokedex.jankyFramesPerRunMedian.composePct.toFixed(2)}% vs{" "}
              {pokedex.jankyFramesPerRunMedian.crowPct.toFixed(2)}%). Crow wins
              cold start and memory. Views had an unrepresentative bad session
              here ({pokedex.jankyFramesPerRunMedian.viewsPct.toFixed(2)}% janky
              vs 0.74% hours earlier with the same APK).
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
              <span>{e1.session} · Crow vs best Compose</span>
            </div>
            <p className="panel-note">
              Same rows in each framework’s lazy list (top two) and in an eager
              1,000-row scroll column (bottom four). At eager mount, Crow skips
              draw recording for off-screen rows while Compose records all
              1,000, and recorded{" "}
              <strong>
                {e1.gcDuringMount.crowSamples} /{" "}
                {e1.gcDuringMount.crowTotalSamples}
              </strong>{" "}
              GC pauses vs {e1.gcDuringMount.composeSamples} /{" "}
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
