// Each category uses a different geometric construction. The caption describes
// the relevant process and remains available without SVG, motion or scripts.
export function Plate({
  index,
  category,
  flow,
}: {
  index: number;
  category: string;
  flow: string[];
}) {
  const step = (index % 7) + 3;
  const motif = category.split(" ")[0];
  return (
    <figure className="plate">
      <svg viewBox="0 0 460 340" aria-hidden="true" fill="none">
        <g stroke="currentColor" opacity=".45" strokeWidth=".8">
          <path d="M20 170H440M230 12V328" strokeDasharray="2 6" />
          <circle cx="230" cy="170" r="153" strokeDasharray="2 4" />
          <path d="M60 170h28m284 0h28M230 4v25m0 282v25" />
        </g>
        <circle cx="230" cy="170" r="114" fill="var(--spot)" />
        <g stroke="currentColor" strokeWidth="1.5" className="engraving">
          {Array.from({ length: 32 }, (_, i) => {
            const t = i / 31;
            if (motif === "State")
              return (
                <ellipse
                  key={i}
                  cx="230"
                  cy="170"
                  rx={135 + step * 3}
                  ry={29 + step * 5}
                  transform={`rotate(${t * 150 + step * 20} 230 170)`}
                />
              );
            if (motif === "Agents")
              return (
                <rect
                  key={i}
                  x={105 + i * 3}
                  y={45 + 3 * i}
                  width={250 - 6 * i}
                  height={250 - 6 * i}
                  transform={`rotate(${i * step * 0.52} 230 170)`}
                />
              );
            if (motif === "Build")
              return (
                <path
                  key={i}
                  d={`M${60 + i * 3} 270L${160 + i * step * 0.7} 57L${285 + i * 3} 270Z`}
                />
              );
            return (
              <path
                key={i}
                d={`M47 ${117 + i * 4}C140 ${-60 + step * i} 320 ${400 - step * i} 413 ${117 + i * 4}`}
              />
            );
          })}
        </g>
      </svg>
      <figcaption>
        {flow.map((part, i) => (
          <span key={part}>
            {i > 0 && "→ "}
            {part}
          </span>
        ))}
      </figcaption>
    </figure>
  );
}
