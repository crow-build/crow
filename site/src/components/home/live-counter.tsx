"use client";

import { useState } from "react";

import {
  COUNTER_ARTIFACT,
  type CounterArtifactBranch,
} from "@/components/home/counter-artifact.generated";

export interface LiveCounterProps {
  sourceHtml: string;
  compiledLinesHtml: readonly string[];
}

type OutputView = "kotlin" | "ir";

export function LiveCounter({
  sourceHtml,
  compiledLinesHtml,
}: LiveCounterProps) {
  const [count, setCount] = useState(0);
  const [accent, setAccent] = useState(false);
  const [activeSignal, setActiveSignal] = useState<string>("count");
  const [updateCount, setUpdateCount] = useState(0);
  const [outputView, setOutputView] = useState<OutputView>("kotlin");

  const activeBranch: CounterArtifactBranch =
    COUNTER_ARTIFACT.branches.find((b) => b.signalName === activeSignal) ??
    COUNTER_ARTIFACT.branches[0];

  function handleIncrement() {
    setCount((c) => c + 1);
    setActiveSignal("count");
    setUpdateCount((n) => n + 1);
  }

  function handleToggleAccent() {
    setAccent((a) => !a);
    setActiveSignal("accent");
    setUpdateCount((n) => n + 1);
  }

  function handleReset() {
    setCount(0);
    setAccent(false);
    setActiveSignal("count");
    setUpdateCount(0);
  }

  return (
    <div className="grid gap-6 lg:grid-cols-2">
      {/* Left column: compiled Kotlin source + interactive preview */}
      <div className="flex min-w-0 flex-col overflow-hidden rounded-lg border border-fd-border bg-fd-card">
        <div className="flex items-center justify-between gap-2 border-b border-fd-border px-4 py-2.5">
          <div className="flex items-center gap-2">
            <span className="font-mono text-xs font-medium text-fd-foreground">
              Counter.kt
            </span>
            <span className="font-mono text-[11px] text-fd-muted-foreground">
              @Ui · runs once
            </span>
          </div>
          <span className="rounded-md border border-fd-border bg-fd-background px-2 py-0.5 font-mono text-[11px] text-fd-muted-foreground">
            Counter() runs: <strong className="text-fd-foreground">1</strong>
          </span>
        </div>

        <div
          tabIndex={0} role="region" aria-label="Counter source"
          className="crow-code-panel flex-1 overflow-x-auto px-4 py-4"
          dangerouslySetInnerHTML={{ __html: sourceHtml }}
        />

        {/* Interactive client island */}
        <div className="border-t border-fd-border bg-fd-background px-4 py-4">
          <div className="flex flex-wrap items-center justify-between gap-4">
            <div className="flex items-center gap-3">
              <div
                role="img"
                aria-label={accent ? "Accent swatch: ember" : "Accent swatch: ink"}
                className="size-6 shrink-0 rounded-md border transition-colors"
                style={{
                  backgroundColor: accent ? "#FF855F" : "#1F201E",
                  borderColor: accent ? "#171815" : "var(--crow-border-ui)",
                }}
              />
              <div>
                <p aria-live="polite" className="font-mono text-lg font-semibold leading-tight text-fd-foreground tabular-nums">
                  Count: {count}
                </p>
                <p className="font-mono text-[11px] text-fd-muted-foreground tabular-nums">
                  {updateCount === 0
                    ? "Tap +1 or Accent to run update(mask)"
                    : `LocalGraph.update(mask = ${activeBranch.mask}L) · update #${updateCount}`}
                </p>
              </div>
            </div>

            <div className="flex items-center gap-2">
              <button
                type="button"
                onClick={handleIncrement}
                className="crow-btn crow-btn-primary px-3.5 py-2 font-mono text-xs"
              >
                +1
              </button>
              <button
                type="button"
                onClick={handleToggleAccent}
                className="crow-btn crow-btn-secondary px-3.5 py-2 font-mono text-xs"
              >
                Accent
              </button>
              <button
                type="button"
                onClick={handleReset}
                disabled={count === 0 && !accent && updateCount === 0}
                aria-label="Reset counter"
                title="Reset"
                className="crow-btn-icon size-8 border border-[var(--crow-border-ui)] bg-fd-background text-fd-foreground hover:bg-fd-accent disabled:opacity-40"
              >
                <svg width="16" height="16" fill="none" stroke="currentColor" strokeWidth="1.5" aria-hidden="true"><path d="M2 2v5h5M2 7a6 6 0 1 1 1 5"/></svg>
              </button>
            </div>
          </div>
        </div>
      </div>

      {/* Right column: real crow-compiler LocalGraph output */}
      <div className="flex min-w-0 flex-col overflow-hidden rounded-lg border border-fd-border bg-fd-card">
        <div className="flex flex-wrap items-center justify-between gap-2 border-b border-fd-border px-4 py-2">
          <div className="flex min-w-0 items-center gap-2">
            <span className="font-mono text-xs font-medium text-fd-foreground">
              {COUNTER_ARTIFACT.localClassName}
            </span>
            <span className="truncate font-mono text-[11px] text-fd-muted-foreground">
              crow-compiler K2 IR
            </span>
          </div>

          <div
            role="group"
            aria-label="Compiler output view"
            className="inline-flex items-center gap-1"
          >
            <button
              type="button"
              aria-pressed={outputView === "kotlin"}
              onClick={() => setOutputView("kotlin")}
              className={`rounded-md px-2.5 py-1 font-mono text-[11px] font-medium transition-colors ${
                outputView === "kotlin"
                  ? "bg-fd-primary text-fd-primary-foreground"
                  : "text-fd-muted-foreground hover:bg-fd-accent hover:text-fd-foreground"
              }`}
            >
              Lowered
            </button>
            <button
              type="button"
              aria-pressed={outputView === "ir"}
              onClick={() => setOutputView("ir")}
              className={`rounded-md px-2.5 py-1 font-mono text-[11px] font-medium transition-colors ${
                outputView === "ir"
                  ? "bg-fd-primary text-fd-primary-foreground"
                  : "text-fd-muted-foreground hover:bg-fd-accent hover:text-fd-foreground"
              }`}
            >
              Raw K2 IR
            </button>
          </div>
        </div>

        {outputView === "kotlin" ? (
          <div tabIndex={0} role="region" aria-label="Generated updates" className="crow-code-panel flex-1 overflow-x-auto py-3">
            <pre className="shiki min-w-max">
              <code>
                {COUNTER_ARTIFACT.renderedKotlinLines.map((line, index) => {
                  const isHighlighted = line.branchSignal === activeBranch.signalName;
                  return (
                    <span
                      key={index}
                      data-active-branch={isHighlighted ? "true" : undefined}
                      className={`block border-l-2 px-4 leading-[1.65] transition-colors ${
                        isHighlighted
                          ? "border-[var(--crow-accent-text)] bg-[var(--color-fd-diff-add)]"
                          : "border-transparent"
                      }`}
                      dangerouslySetInnerHTML={{
                        __html: compiledLinesHtml[index] ?? "&nbsp;",
                      }}
                    />
                  );
                })}
              </code>
            </pre>
          </div>
        ) : (
          <div tabIndex={0} role="region" aria-label="Kotlin intermediate representation" className="crow-code-panel max-h-[300px] flex-1 overflow-auto py-3">
            <pre className="min-w-max font-mono text-[11.5px] leading-[1.55] text-fd-foreground">
              <code>
                {COUNTER_ARTIFACT.rawIrUpdateLines.map((line, index) => {
                  const isHighlighted =
                    index >= activeBranch.rawIrStartLine &&
                    index <= activeBranch.rawIrEndLine;
                  return (
                    <span
                      key={index}
                      className={`block border-l-2 px-4 ${
                        isHighlighted
                          ? "border-[var(--crow-accent-text)] bg-[var(--color-fd-diff-add)]"
                          : "border-transparent text-fd-muted-foreground"
                      }`}
                    >
                      {line || " "}
                    </span>
                  );
                })}
              </code>
            </pre>
          </div>
        )}

        {/* Active branch trace: node property set & render phase */}
        <div className="border-t border-fd-border bg-fd-background px-4 py-3.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <code className="font-mono text-xs text-fd-foreground">
              {activeBranch.nodePropertySet}
            </code>
            <span className="crow-ember-badge rounded-md px-2 py-0.5 font-mono text-[11px] font-semibold">
              Phase: {activeBranch.renderPhase}
            </span>
          </div>
          <p className="mt-1.5 text-xs leading-relaxed text-fd-muted-foreground">
            {activeBranch.phaseNote}
          </p>
        </div>
      </div>
    </div>
  );
}
