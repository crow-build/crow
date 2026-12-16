"use client";

import { useState } from "react";
import { Copy } from "../controls";

type Topic = {
  title: string;
  steps: { label: string; note: string }[];
  panes: { label: string; full: string; lines: string[]; targets: number[] }[];
};

export function CodeComparison({ topics }: { topics: Topic[] }) {
  const [selected, setSelected] = useState(0);
  const [focus, setFocus] = useState(0);
  const topic = topics[selected];
  return (
    <div className="comparison">
      <div
        className="topic-picker"
        role="group"
        aria-label="Compare Kotlin examples"
      >
        {topics.map(({ title }, i) => (
          <button
            key={title}
            type="button"
            aria-pressed={selected === i}
            onClick={() => {
              setSelected(i);
              setFocus(0);
            }}
          >
            {title}
          </button>
        ))}
      </div>
      <div className="reading" key={topic.title}>
        <div role="group" aria-label="Highlight matching lines">
          {topic.steps.map(({ label }, i) => (
            <button
              type="button"
              key={label}
              aria-pressed={focus === i}
              onClick={() => setFocus(i)}
            >
              {label}
            </button>
          ))}
        </div>
        <p aria-live="polite">{topic.steps[focus].note}</p>
      </div>
      <label className="code-scope">
        <input type="checkbox" /> Show full functions
      </label>
      <div className="paired" key={selected}>
        {topic.panes.map(({ label, full, lines, targets }) => (
          <section className="listing" key={label} aria-label={label}>
            <div>
              <b>{label}</b>
              <Copy label={"Copy " + label + " with imports"} text={full} />
            </div>
            <pre className="crow-code-panel">
              <code className="shiki">
                {lines.map((line, index) => {
                  const step = targets.indexOf(index);
                  return (
                    <span
                      key={index}
                      className="source-row"
                      data-target={step >= 0}
                      data-highlight={targets[focus] === index}
                      dangerouslySetInnerHTML={{ __html: line + "\n" }}
                      onClick={step < 0 ? undefined : () => setFocus(step)}
                    />
                  );
                })}
              </code>
            </pre>
          </section>
        ))}
      </div>
      <div className="copy-hint">
        Copy includes the full function and imports
        {selected === 2 && " and interfaces"}.
      </div>
    </div>
  );
}
