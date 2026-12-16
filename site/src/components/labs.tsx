"use client";

import { useState } from "react";

// Small, deterministic illustrations. No Kotlin or Android VM runs in the browser.
function DependencyLab() {
  const [bound, setBound] = useState(true);
  return (
    <div className="lab">
      <div className="overline">Graph simulation</div>
      <svg
        viewBox="0 0 380 220"
        role="img"
        aria-label="StandaloneGraph exposes Reminder, which needs Clock"
      >
        <circle cx="190" cy="111" r="98" fill="var(--spot)" />
        <path
          d="M190 54V166"
          stroke="var(--ink)"
          strokeWidth="2"
          strokeDasharray={bound ? "" : "4 4"}
        />
        {["StandaloneGraph", "Reminder", bound ? "Clock" : "Missing Clock"].map(
          (label, i) => (
            <g transform={`translate(190 ${36 + 75 * i})`} key={label}>
              <rect
                x="-96"
                y="-21"
                width="192"
                height="42"
                rx="4"
                fill={i === 2 && !bound ? "var(--paper)" : "var(--ink)"}
                stroke="var(--ink)"
                strokeDasharray={i === 2 && !bound ? "3 3" : ""}
              />
              <text
                y="5"
                textAnchor="middle"
                fill={i === 2 && !bound ? "var(--red)" : "var(--paper)"}
              >
                {label}
              </text>
            </g>
          ),
        )}
      </svg>
      <button
        type="button"
        className="secondary"
        onClick={() => setBound(!bound)}
      >
        {bound ? "Remove @Inject from Clock" : "Restore @Inject"}
      </button>
      <output>
        {bound
          ? "Resolved · Reminder(Clock())"
          : "CR2001 · No binding for Clock"}
      </output>
    </div>
  );
}

function SignalLab() {
  const [quantity, setQuantity] = useState(2);
  return (
    <div className="lab">
      <label htmlFor="quantity" className="overline">
        Cart simulation · $8 per item
      </label>
      <output className="figure-total" htmlFor="quantity">
        ${quantity * 8}
      </output>
      <input
        id="quantity"
        type="range"
        min="1"
        max="9"
        value={quantity}
        onChange={(e) => setQuantity(Number(e.target.value))}
      />
      <div>{quantity} × $8 → subtotal</div>
      <p>Address subscribers stay idle.</p>
    </div>
  );
}

function ContrastLab() {
  const [color, setColor] = useState("#ff6036");
  const channels = [1, 3, 5].map((i) => {
    const value = parseInt(color.slice(i, i + 2), 16) / 255;
    return value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4;
  });
  const luminance =
    0.2126 * channels[0] + 0.7152 * channels[1] + 0.0722 * channels[2];
  const black = (luminance + 0.05) / 0.05,
    white = 1.05 / (luminance + 0.05);
  return (
    <div className="lab">
      <label htmlFor="surface" className="overline">
        WCAG contrast · solid sRGB
      </label>
      <output
        className="swatch"
        htmlFor="surface"
        style={{
          backgroundColor: color,
          color: black > white ? "black" : "white",
        }}
      >
        {black > white ? "Black" : "White"} type
        <br />
        {Math.max(black, white).toFixed(2)}∶1
      </output>
      <label className="picker">
        <input
          type="color"
          id="surface"
          value={color}
          onChange={(e) => setColor(e.target.value)}
        />
        Choose surface · {color}
      </label>
      <p>Compares pure black and white on an opaque surface.</p>
    </div>
  );
}

function SchemaLab() {
  const [age, setAge] = useState(12);
  return (
    <div className="lab">
      <label htmlFor="age" className="overline">
        Sign-up example · age rule
      </label>
      <strong className="figure-total">{age}</strong>
      <input
        type="range"
        min="0"
        max="125"
        value={age}
        id="age"
        onChange={(e) => setAge(Number(e.target.value))}
      />
      <output htmlFor="age">
        {age < 13 || age > 120 ? "Outside 13..120" : "Age accepted"}
      </output>
      <p>Email and consent are separate checks.</p>
    </div>
  );
}

export function Lab({ slug }: { slug: string }) {
  if (slug === "inject") return <DependencyLab />;
  if (slug === "signals") return <SignalLab />;
  if (slug === "color") return <ContrastLab />;
  if (slug === "schema") return <SchemaLab />;
  return null;
}
