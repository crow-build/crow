#!/usr/bin/env node
/**
 * Computes every benchmark figure shown on the Crow landing page directly from the
 * committed raw `.jsonl` logs under `docs/benchmarks/` so numbers can never drift.
 *
 * Usage:
 *   node site/scripts/extract-benchmarks.mjs          # writes src/components/home/benchmarks.generated.ts
 *   node site/scripts/extract-benchmarks.mjs --check  # verifies generated file is up to date
 */

import fs from "node:fs";
import path from "node:path";

const SITE_DIR = path.resolve(import.meta.dirname, "..");
const REPO_ROOT = path.resolve(SITE_DIR, "..");
const BENCH_DIR = path.join(REPO_ROOT, "docs", "benchmarks");
const OUT_FILE = path.join(
  SITE_DIR,
  "src",
  "components",
  "home",
  "benchmarks.generated.ts",
);

function readJsonl(relPath) {
  const full = path.join(BENCH_DIR, relPath);
  const lines = fs
    .readFileSync(full, "utf8")
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter(Boolean);
  return lines.map((line) => JSON.parse(line));
}

function median(values) {
  if (values.length === 0) {
    throw new Error("Cannot take median of empty array");
  }
  const sorted = [...values].sort((a, b) => a - b);
  const mid = Math.floor(sorted.length / 2);
  return sorted.length % 2 === 1
    ? sorted[mid]
    : (sorted[mid - 1] + sorted[mid]) / 2;
}

function round(n, decimals = 1) {
  const factor = 10 ** decimals;
  return Math.round(n * factor) / factor;
}

// ---------------------------------------------------------------------------
// 1. E1 microbenchmark — newest real-phone session matching current compiler
//    (LocalGraph + modifier fusion + binding fusion + pooled per-depth scopes)
// ---------------------------------------------------------------------------
const E1_CREATE_FILE = "e1-create-phone-sd695-pooledscopes-2026-11-21.jsonl";
const E1_UPDATE_FILE = "e1-update-phone-sd695-pooledscopes-2026-11-21.jsonl";

const e1CreateRows = readJsonl(E1_CREATE_FILE);
const e1UpdateRows = readJsonl(E1_UPDATE_FILE);

function e1Key(row) {
  if (row.framework === "compose") {
    return row.composeLinkTable ? "compose-link" : "compose-gap";
  }
  return row.framework;
}

function groupBy(rows, keyFn) {
  const map = new Map();
  for (const row of rows) {
    const k = keyFn(row);
    if (!map.has(k)) map.set(k, []);
    map.get(k).push(row);
  }
  return map;
}

const createByConfig = groupBy(e1CreateRows, e1Key);
const updateByConfig = groupBy(e1UpdateRows, e1Key);

const crowCreateRows = createByConfig.get("photon-compiled");
const composeGapCreateRows = createByConfig.get("compose-gap");
const composeLinkCreateRows = createByConfig.get("compose-link");

const crowUpdateRows = updateByConfig.get("photon-compiled");
const composeGapUpdateRows = updateByConfig.get("compose-gap");
const composeLinkUpdateRows = updateByConfig.get("compose-link");

// Raw medians (microseconds / KB) — all ratios are computed from unrounded values.
const crowCreateUs = median(crowCreateRows.map((r) => r.total.medianUs));
const composeCreateUs = Math.min(
  median(composeGapCreateRows.map((r) => r.total.medianUs)),
  median(composeLinkCreateRows.map((r) => r.total.medianUs)),
);

const crowJavaHeapKb = median(crowCreateRows.map((r) => r.heap.javaKbMedian));
const composeJavaHeapKb = Math.min(
  median(composeGapCreateRows.map((r) => r.heap.javaKbMedian)),
  median(composeLinkCreateRows.map((r) => r.heap.javaKbMedian)),
);

const crowGcSamples = crowCreateRows.reduce((s, r) => s + r.gcContaminated, 0);
const crowCreateTotalSamples = crowCreateRows.reduce(
  (s, r) => s + r.iterations,
  0,
);
const composeGcSamples = composeGapCreateRows.reduce(
  (s, r) => s + r.gcContaminated,
  0,
);
const composeCreateTotalSamples = composeGapCreateRows.reduce(
  (s, r) => s + r.iterations,
  0,
);

const crowUpdateOneUs = median(crowUpdateRows.map((r) => r.one.uiMedianUs));
const composeUpdateOneUs = Math.min(
  median(composeGapUpdateRows.map((r) => r.one.uiMedianUs)),
  median(composeLinkUpdateRows.map((r) => r.one.uiMedianUs)),
);

const crowUpdateTenthUs = median(crowUpdateRows.map((r) => r.tenth.uiMedianUs));
const composeUpdateTenthUs = Math.min(
  median(composeGapUpdateRows.map((r) => r.tenth.uiMedianUs)),
  median(composeLinkUpdateRows.map((r) => r.tenth.uiMedianUs)),
);

// ---------------------------------------------------------------------------
// 2. Pokédex real-app benchmark — 2026-11-23 session (120 Hz, Snapdragon 695)
//    Same aggregation as benchmarks/pokedex/summarize.py
// ---------------------------------------------------------------------------
const POKEDEX_CROW_FILE = "pokedex-photon-phone-sd695-2026-11-23.jsonl";
const POKEDEX_COMPOSE_FILE = "pokedex-compose-phone-sd695-2026-11-23.jsonl";

function summarizePokedex(relPath) {
  const rows = readJsonl(relPath);
  const cold = rows
    .filter((r) => r.metric === "ttid")
    .map((r) => r.ms);
  const scrolls = rows.filter((r) => r.metric === "scroll");
  const jankPcts = scrolls.map((r) => (100 * r.janky) / r.frames);
  const p50s = scrolls.map((r) => r.p50);
  const p90s = scrolls.map((r) => r.p90);
  const p99s = scrolls.map((r) => r.p99);
  // Matches benchmarks/pokedex/summarize.py (decimal MB: pssKb / 1000).
  const pssMb = scrolls.map((r) => r.pssKb / 1000);

  return {
    coldStartRuns: cold.length,
    coldStartMedianMs: median(cold),
    scrollRuns: scrolls.length,
    jankPerRunMedianPct: median(jankPcts),
    totalJankyFrames: scrolls.reduce((s, r) => s + r.janky, 0),
    totalFrames: scrolls.reduce((s, r) => s + r.frames, 0),
    p50MedianMs: median(p50s),
    p90MedianMs: median(p90s),
    p99MedianMs: median(p99s),
    pssMedianMb: median(pssMb),
  };
}

const pokedexCrow = summarizePokedex(POKEDEX_CROW_FILE);
const pokedexCompose = summarizePokedex(POKEDEX_COMPOSE_FILE);

// ---------------------------------------------------------------------------
// 3. crow dev hot reload — 2026-11-28 phone session (Snapdragon 695, 20 runs)
// ---------------------------------------------------------------------------
const HOT_RELOAD_FILE = "hot-reload-showcase-phone-2026-11-28.jsonl";
const hotReloadRows = readJsonl(HOT_RELOAD_FILE);

const hotReloadEditToUiMs = hotReloadRows.map((r) => r.editToUiMs);
const hotReloadCompileMs = hotReloadRows.map((r) => r.compileMs);
const hotReloadDexMs = hotReloadRows.map((r) => r.dexMs);
const hotReloadApplyMs = hotReloadRows.map((r) => r.applyMs);
const hotReloadStateKept = hotReloadRows.filter((r) => r.statePreserved).length;

const data = {
  comparisonLabel: "vs Jetpack Compose · release · Snapdragon 695",
  e1: {
    session: "pooledscopes (2026-11-21)",
    sources: [
      `docs/benchmarks/${E1_CREATE_FILE}`,
      `docs/benchmarks/${E1_UPDATE_FILE}`,
    ],
    rows: 1000,
    create: {
      crowMs: round(crowCreateUs / 1000, 1),
      composeMs: round(composeCreateUs / 1000, 1),
      speedupX: round(composeCreateUs / crowCreateUs, 1),
    },
    updateOne: {
      crowMs: round(crowUpdateOneUs / 1000, 1),
      composeMs: round(composeUpdateOneUs / 1000, 1),
      speedupX: round(composeUpdateOneUs / crowUpdateOneUs, 1),
    },
    updateTenth: {
      crowMs: round(crowUpdateTenthUs / 1000, 1),
      composeMs: round(composeUpdateTenthUs / 1000, 1),
      speedupX: round(composeUpdateTenthUs / crowUpdateTenthUs, 1),
    },
    javaHeap: {
      crowKb: Math.round(crowJavaHeapKb),
      composeKb: Math.round(composeJavaHeapKb),
      crowMb: round(crowJavaHeapKb / 1024, 2),
      composeMb: round(composeJavaHeapKb / 1024, 1),
      reductionX: round(composeJavaHeapKb / crowJavaHeapKb, 1),
    },
    gcDuringMount: {
      crowSamples: crowGcSamples,
      crowTotalSamples: crowCreateTotalSamples,
      composeSamples: composeGcSamples,
      composeTotalSamples: composeCreateTotalSamples,
    },
  },
  pokedex: {
    session: "2026-11-23 · 120 Hz",
    sources: [
      `docs/benchmarks/${POKEDEX_CROW_FILE}`,
      `docs/benchmarks/${POKEDEX_COMPOSE_FILE}`,
    ],
    coldStart: {
      crowMs: round(pokedexCrow.coldStartMedianMs, 1),
      composeMs: round(pokedexCompose.coldStartMedianMs, 1),
      ratioX: round(
        pokedexCrow.coldStartMedianMs / pokedexCompose.coldStartMedianMs,
        2,
      ),
      runs: pokedexCrow.coldStartRuns,
    },
    jankyFramesPerRunMedian: {
      crowPct: round(pokedexCrow.jankPerRunMedianPct, 2),
      composePct: round(pokedexCompose.jankPerRunMedianPct, 2),
      ratioX: round(
        pokedexCrow.jankPerRunMedianPct / pokedexCompose.jankPerRunMedianPct,
        2,
      ),
      scrollRuns: pokedexCrow.scrollRuns,
    },
    frameP50Ms: {
      crow: Math.round(pokedexCrow.p50MedianMs),
      compose: Math.round(pokedexCompose.p50MedianMs),
    },
    frameP99Ms: {
      crow: Math.round(pokedexCrow.p99MedianMs),
      compose: Math.round(pokedexCompose.p99MedianMs),
    },
    pssMb: {
      crow: round(pokedexCrow.pssMedianMb, 1),
      compose: round(pokedexCompose.pssMedianMb, 1),
      ratioX: round(pokedexCrow.pssMedianMb / pokedexCompose.pssMedianMb, 2),
    },
  },
  hotReload: {
    session: "2026-11-28 · apps/showcase · Snapdragon 695",
    sources: [`docs/benchmarks/${HOT_RELOAD_FILE}`],
    runs: hotReloadRows.length,
    editToUiMedianMs: Math.round(median(hotReloadEditToUiMs)),
    editToUiMedianSeconds: round(median(hotReloadEditToUiMs) / 1000, 1),
    editToUiMinMs: Math.round(Math.min(...hotReloadEditToUiMs)),
    editToUiMaxMs: Math.round(Math.max(...hotReloadEditToUiMs)),
    compileMedianMs: Math.round(median(hotReloadCompileMs)),
    dexMedianMs: Math.round(median(hotReloadDexMs)),
    applyMedianMs: Math.round(median(hotReloadApplyMs)),
    stateKeptRuns: hotReloadStateKept,
  },
};

const generated = `// AUTO-GENERATED by site/scripts/extract-benchmarks.mjs from docs/benchmarks/*.jsonl.
// Do not edit by hand; re-run \`node site/scripts/extract-benchmarks.mjs\` after adding benchmark data.

export const LANDING_BENCHMARKS = ${JSON.stringify(data, null, 2)} as const;
`;

if (process.argv.includes("--check")) {
  const existing = fs.existsSync(OUT_FILE)
    ? fs.readFileSync(OUT_FILE, "utf8")
    : "";
  if (existing !== generated) {
    console.error(
      "[extract-benchmarks] Out of date. Run `node site/scripts/extract-benchmarks.mjs`.",
    );
    process.exit(1);
  }
  console.log("[extract-benchmarks] Up to date.");
} else {
  fs.mkdirSync(path.dirname(OUT_FILE), { recursive: true });
  fs.writeFileSync(OUT_FILE, generated, "utf8");
  console.log(
    `[extract-benchmarks] Wrote ${path.relative(REPO_ROOT, OUT_FILE)}`,
  );
}
