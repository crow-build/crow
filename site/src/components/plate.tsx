"use client";

import { useState } from "react";

// Each layer is a separate plane. Its outline and print share one coordinate
// system, so the stack can turn without flattening the artwork.
function Print({ kind }: { kind: number }) {
  return (
    <svg
      viewBox="0 0 200 200"
      fill="none"
      stroke="currentColor"
      strokeWidth="4"
      aria-hidden="true"
    >
      <g strokeWidth="1.3">
        <path d="M10 20H30M20 10V30M170 20H190M180 10V30M10 180H30M20 170V190M170 180H190M180 170V190" />
      </g>
      {kind === 0 ? (
        <g>
          {[66, 54, 42, 30, 18].map((r) => (
            <circle key={r} cx="100" cy="100" r={r} />
          ))}
          <circle cx="100" cy="100" r={7} fill="currentColor" />
        </g>
      ) : kind === 1 ? (
        <g>
          {[0, 1, 2, 3, 4].map((i) => (
            <rect
              key={i}
              x={42 + i * 9}
              y={42 + i * 9}
              width={116 - i * 18}
              height={116 - i * 18}
              transform={`rotate(${i * 14} 100 100)`}
            />
          ))}
        </g>
      ) : kind === 2 ? (
        <g>
          {Array.from({ length: 10 }, (_, i) => (
            <path
              key={i}
              d={`M40 ${45 + i * 10}C84 ${120 + i * 10} 110 ${i * 10 - 32} 160 ${58 + i * 10}`}
            />
          ))}
        </g>
      ) : kind === 3 ? (
        <g>
          {[0, 1, 2, 3, 4, 5].map((i) => (
            <ellipse
              key={i}
              cx="100"
              cy="100"
              rx="26"
              ry="69"
              transform={`rotate(${30 * i} 100 100)`}
            />
          ))}
        </g>
      ) : (
        <g>
          <path d="M52 60H147V141H52ZM98 60V141M52 101H147" />
          {[52, 98, 147].flatMap((x) =>
            [60, 101, 141].map((y) => (
              <circle
                key={x + y * 1000}
                cx={x}
                cy={y}
                r={x === 98 && y === 101 ? 19 : 9}
                fill="currentColor"
              />
            )),
          )}
        </g>
      )}
    </svg>
  );
}

export function Layers({
  active,
  pattern = 0,
}: {
  active: number;
  pattern?: number;
}) {
  return (
    <div className="layer-world" aria-hidden="true">
      <div className="layer-shadow" />
      <div
        className="layer-rig"
        style={{ transform: `rotateX(59deg) rotateZ(${-36 + active * 10}deg)` }}
      >
        {[0, 1, 2].map((i) => (
          <div
            key={i}
            className="deck"
            data-lit={i === active}
            style={{
              transform: `translateZ(${(i - 1) * 89 + (active === i ? 15 : 0)}px) translateX(${active === i ? 14 : 0}px)`,
            }}
          >
            <Print kind={(pattern + i) % 5} />
          </div>
        ))}
      </div>
    </div>
  );
}

export function Plate({
  flow,
  guide,
  pattern,
}: {
  flow: string[];
  guide: string[];
  pattern: number;
}) {
  const [step, setStep] = useState(0);
  return (
    <figure className="process">
      <Layers active={step} pattern={pattern} />
      <figcaption>
        <div
          className="process-controls"
          role="group"
          aria-label="Walk through the example"
        >
          {flow.map((part, i) => (
            <button
              type="button"
              key={part}
              aria-pressed={i === step}
              onClick={() => setStep(i)}
            >
              {part}
            </button>
          ))}
        </div>
        <div aria-live="polite">
          <p key={step}>{guide[step]}</p>
        </div>
      </figcaption>
    </figure>
  );
}
