"use client";

import { useState } from "react";

export type PhaseStep = {
  id: string;
  trigger: string;
  phase: string;
  detail: string;
  previewQty: string;
  previewAccent: "ink" | "ember";
  previewBreakdown: boolean;
  lines: number[];
};

export function PhaseTraceClient({
  lines,
  steps,
}: {
  lines: string[];
  steps: PhaseStep[];
}) {
  const [selected, setSelected] = useState(0);
  const step = steps[selected];
  const highlighted = new Set(step.lines);

  return (
    <div className="phase-lab">
      <div className="phase-controls">
        <div
          className="phase-triggers"
          role="group"
          aria-label="Trigger a state write"
        >
          {steps.map((item, i) => (
            <button
              key={item.id}
              type="button"
              aria-pressed={selected === i}
              onClick={() => setSelected(i)}
            >
              <code>{item.trigger}</code>
            </button>
          ))}
        </div>
        <div className="phase-status" aria-live="polite">
          <span className="phase-tag">{step.phase}</span>
          <span className="phase-zero">0 recompositions</span>
        </div>
      </div>

      <div className="phase-code">
        <div>
          <b>CheckoutCard.kt</b>
          <span className="phase-hint">Runs once at mount</span>
        </div>
        <pre className="crow-code-panel">
          <code className="shiki">
            {lines.map((html, index) => (
              <span
                key={index}
                className="source-row"
                data-highlight={highlighted.has(index)}
                dangerouslySetInnerHTML={{ __html: html + "\n" }}
              />
            ))}
          </code>
        </pre>
      </div>

      <div className="phase-outcome" aria-live="polite">
        <div
          className="phase-preview"
          data-accent={step.previewAccent}
          aria-label="Simulated screen node update"
        >
          <span className="phase-preview-line">{step.previewQty}</span>
          {step.previewBreakdown && (
            <span className="phase-preview-sub">Unit price: $24</span>
          )}
        </div>
        <p>{step.detail}</p>
      </div>
    </div>
  );
}
