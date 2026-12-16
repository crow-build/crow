"use client";
import { useEffect, useRef, useState, useMemo } from "react";
import { landscape, renderTerrain } from "./terrain";

const hikes = [
  { name: "Ember Peak", km: 8.4, rise: 740, time: "3h 20m" },
  { name: "High Lake", km: 5.2, rise: 415, time: "2h 10m" },
  { name: "North Ridge", km: 11.6, rise: 928, time: "4h 45m" },
];

function Relief({
  trail,
  dusk,
  distance,
}: {
  trail: number;
  dusk: boolean;
  distance: number;
}) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const [bearing, setBearing] = useState(39);
  const previous = useRef(39);
  const drag = useRef<[number, number] | null>(null);
  const mesh = useMemo(() => landscape(trail), [trail]);
  useEffect(() => {
    const el = canvas.current,
      ctx = el?.getContext("2d");
    if (!el || !ctx) return;
    let frame = 0;
    const animate = () => {
      previous.current += (bearing - previous.current) * 0.24;
      if (
        Math.abs(bearing - previous.current) < 0.15 ||
        matchMedia("(prefers-reduced-motion: reduce)").matches
      )
        previous.current = bearing;
      renderTerrain(
        ctx,
        mesh,
        (previous.current * Math.PI) / 180,
        trail,
        dusk,
        distance / 100,
      );
      if (previous.current !== bearing) frame = requestAnimationFrame(animate);
    };
    animate();
    return () => cancelAnimationFrame(frame);
  }, [bearing, mesh, dusk, distance, trail]);
  const rotate = (angle: number) =>
    setBearing(Math.min(78, Math.max(12, Math.round(angle))));
  return (
    <div className="relief">
      <canvas
        aria-hidden="true"
        width="1200"
        height="848"
        ref={canvas}
        onPointerDown={(e) => {
          drag.current = [e.clientX, bearing];
          e.currentTarget.setPointerCapture(e.pointerId);
        }}
        onLostPointerCapture={() => {
          drag.current = null;
        }}
        onPointerMove={(e) => {
          if (drag.current)
            rotate(drag.current[1] + (e.clientX - drag.current[0]) * 0.28);
        }}
      />
      <div className="orbit">
        <button
          type="button"
          disabled={bearing === 12}
          onClick={() => rotate(bearing - 18)}
          aria-label="Rotate terrain left"
        >
          ↶
        </button>
        <span>Drag to turn</span>
        <button
          type="button"
          disabled={bearing === 78}
          onClick={() => rotate(bearing + 18)}
          aria-label="Rotate terrain right"
        >
          ↷
        </button>
      </div>
    </div>
  );
}

export function Trails({ guide }: { guide: string }) {
  const [trail, setTrail] = useState(0);
  const [saved, setSaved] = useState<number[]>([]);
  const [progress, setProgress] = useState([32, 12, 65]);
  const [dusk, setDusk] = useState(false);
  const [list, setList] = useState(false);
  const chooser = useRef<HTMLButtonElement>(null);
  const item = hikes[trail],
    marked = saved.includes(trail);
  return (
    <div className="wrap trail-stage">
      <div className="trail-copy">
        <div className="overline">Try a sample app</div>
        <h2>Take the scenic route.</h2>
        <p>
          Build a trail guide with Crow. Save a hike, move along the route, then
          change the theme. Your place on the map stays put.
        </p>
        <div className="segments" role="group" aria-label="Trail theme">
          {["Daylight", "After dark"].map((label, i) => (
            <button
              type="button"
              key={label}
              aria-pressed={dusk === !!i}
              onClick={() => setDusk(!!i)}
            >
              {label}
            </button>
          ))}
        </div>
        <p className="trail-tip">
          In Kotlin, a signal remembers each choice while the screen is open.
          Crow updates the controls that read it.
        </p>
        <a href={guide} className="more">
          See the Kotlin behind the controls →
        </a>
      </div>
      <div className="scenery" data-night={dusk}>
        <div className="contours" aria-hidden="true" />
        <div className="handset">
          <div className="display">
            <div className="statusbar" aria-hidden="true">
              <span>9:41</span>
              <i />
              <span>▴ ▰</span>
            </div>
            <div className="trail-nav">
              <button
                type="button"
                ref={chooser}
                onClick={() => setList(!list)}
                aria-expanded={list}
                aria-label="Choose a hike"
              >
                {list ? "Close ×" : "All trails ⌄"}
              </button>
              <button
                type="button"
                onClick={() =>
                  setSaved(
                    marked
                      ? saved.filter((i) => i !== trail)
                      : [...saved, trail],
                  )
                }
                aria-pressed={marked}
                aria-label={"Save " + item.name}
              >
                <svg
                  viewBox="0 0 20 24"
                  width="16"
                  height="20"
                  fill={marked ? "currentColor" : "none"}
                  stroke="currentColor"
                  strokeWidth="2"
                >
                  <path d="M3 2h14v19l-7-5-7 5Z" />
                </svg>
                {marked ? "Saved" : "Save"}
              </button>
            </div>
            <div className="trail-view" inert={list}>
              <div className="ridge-sun" />
              <Relief trail={trail} dusk={dusk} distance={progress[trail]} />
            </div>
            <div className="hike-data" inert={list}>
              <strong key={item.name} aria-live="polite">
                {item.name}
              </strong>
              <div>
                {item.km} km <i /> ↑ {item.rise} m <i /> {item.time}
              </div>
              <label>
                Distance{" "}
                <output>
                  {((item.km * progress[trail]) / 100).toFixed(1)} km
                </output>
                <input
                  type="range"
                  min="0"
                  max="100"
                  value={progress[trail]}
                  aria-label="Hiking progress"
                  onChange={(e) =>
                    setProgress(
                      progress.map((v, i) =>
                        i === trail ? Number(e.target.value) : v,
                      ),
                    )
                  }
                />
              </label>
            </div>
            <div className="trail-step" inert={list}>
              <button
                type="button"
                onClick={() => setTrail((trail + 2) % 3)}
                aria-label="Previous trail"
              >
                ←
              </button>
              <span>0{trail + 1} / 03</span>
              <button
                type="button"
                onClick={() => setTrail((trail + 1) % 3)}
                aria-label="Next trail"
              >
                →
              </button>
            </div>
            {list && (
              <div className="trail-list">
                <strong>Trails</strong>
                {hikes.map((h, i) => (
                  <button
                    type="button"
                    onClick={() => {
                      setTrail(i);
                      setList(false);
                      chooser.current?.focus();
                    }}
                    key={h.name}
                  >
                    <span>
                      {h.name}
                      <small>
                        {h.km} km · {h.time}
                      </small>
                    </span>
                    {saved.includes(i) ? "Saved" : "→"}
                  </button>
                ))}
              </div>
            )}
          </div>
        </div>
        <small>Interactive web model · Sample trail data</small>
      </div>
    </div>
  );
}
