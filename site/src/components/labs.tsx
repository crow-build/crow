"use client";

import { useState } from "react";

// All four labs operate locally. They model the examples beside them without
// sending form data to the Worker or running a Kotlin compiler in the browser.
function DependencyLab() {
  const [clock, setClock] = useState(true);
  const [reminder, setReminder] = useState(true);
  const [plugin, setPlugin] = useState(true);
  const result = !plugin
    ? "The graph call still needs the compiler plugin."
    : !reminder
      ? "CR2001 · No binding for Reminder"
      : !clock
        ? "CR2001 · No binding for Clock"
        : "Resolved · Reminder(Clock())";
  const nodes = [
    ["Graph", plugin],
    ["Reminder", reminder],
    ["Clock", clock],
  ] as const;
  return (
    <div className="lab wiring">
      <div className="overline">Build a reminder · Simulation</div>
      <div className="wires" aria-hidden="true">
        {nodes.map(([name, enabled], i) => (
          <div
            key={name}
            data-on={enabled}
            data-reached={i === 0 || (plugin && (i === 1 || reminder))}
          >
            <span>{name}</span>
          </div>
        ))}
      </div>
      <fieldset>
        <legend>Change the setup</legend>
        {[
          { name: "Compiler plugin", on: plugin, set: setPlugin },
          { name: "@Inject Reminder", on: reminder, set: setReminder },
          { name: "@Inject Clock", on: clock, set: setClock },
        ].map(({ name, on, set }) => (
          <label key={name}>
            <input
              type="checkbox"
              checked={on}
              onChange={(e) => set(e.target.checked)}
            />
            {name}
          </label>
        ))}
      </fieldset>
      <output key={result}>{result}</output>
      <p>
        {!plugin
          ? "Load crow-compiler in the module that creates the graph."
          : !reminder
            ? "Restore the constructor for the graph’s exposed property."
            : !clock
              ? "Reminder needs a Clock. Restore its constructor binding."
              : "Remove a binding to see which constructor needs it."}
      </p>
    </div>
  );
}

function SignalLab() {
  const [quantity, setQuantity] = useState(2);
  const [express, setExpress] = useState(false);
  const [changed, setChanged] = useState("");
  const subtotal = quantity * 8;
  const fee = express ? 7 : subtotal >= 32 ? 0 : 4;
  return (
    <div className="lab cart">
      <div className="overline">Reactive shopping cart</div>
      <div className="goods" aria-hidden="true">
        {Array.from({ length: quantity }, (_, i) => (
          <i
            key={i}
            style={{
              transform: `translateX(${(i - (quantity - 1) / 2) * 21}px) rotate(${(i - (quantity - 1) / 2) * 5}deg)`,
            }}
          >
            <svg viewBox="0 0 100 114">
              <path
                d="M9 81L48 14L68 46L79 34L96 81Z"
                fill="none"
                stroke="currentColor"
                strokeWidth="4"
              />
              <circle cx="24" cy="23" r="12" fill="currentColor" />
              <path
                d="M10 94H94M10 103H61"
                stroke="currentColor"
                strokeWidth="3"
              />
            </svg>
          </i>
        ))}
      </div>
      <label htmlFor="quantity">
        Field journal · $8 each <b>× {quantity}</b>
      </label>
      <input
        id="quantity"
        type="range"
        min={1}
        max={8}
        value={quantity}
        onChange={(e) => {
          setQuantity(Number(e.target.value));
          setChanged("quantity");
        }}
      />
      <label>
        <input
          type="checkbox"
          checked={express}
          onChange={(e) => {
            setExpress(e.target.checked);
            setChanged("shipping");
          }}
        />
        Express shipping
      </label>
      <div className="tally">
        <div key={quantity}>
          Items<output>${subtotal}</output>
        </div>
        <div key={"fee" + fee}>
          Shipping<output>${fee}</output>
        </div>
        <div key={"total" + (subtotal + fee)}>
          Total<output>${subtotal + fee}</output>
        </div>
      </div>
      <p>
        {changed === "shipping"
          ? "Only shipping and the total changed. The item subtotal stayed put."
          : changed === "quantity" && express
            ? "Express delivery stays at $7 as the quantity changes."
            : "Standard shipping is free at $32. Move the slider across four items."}
      </p>
    </div>
  );
}

function readable(color: string) {
  const [r, g, b] = [1, 3, 5].map((i) => {
    const v = parseInt(color.slice(i, i + 2), 16) / 255;
    return v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4;
  });
  const luminance = 0.2126 * r + 0.7152 * g + 0.0722 * b;
  const black = (luminance + 0.05) / 0.05,
    white = 1.05 / (luminance + 0.05);
  return {
    ink: black > white ? "black" : "white",
    ratio: Math.max(black, white),
  };
}
function ContrastLab() {
  const [color, setColor] = useState("#ff6036");
  const [tone, setTone] = useState(3);
  const colors = Array.from(
    { length: 7 },
    (_, i) =>
      "#" +
      [1, 3, 5]
        .map((k) => {
          const v = parseInt(color.slice(k, k + 2), 16);
          return Math.round(
            v + ((i < 3 ? 255 : 0) - v) * Math.abs(i - 3) * 0.25,
          )
            .toString(16)
            .padStart(2, "0");
        })
        .join(""),
  );
  const surface = colors[tone],
    { ink, ratio } = readable(surface);
  return (
    <div className="lab color-picker">
      <div className="overline">Choose a readable foreground</div>
      <div
        className="type-sample"
        style={{ backgroundColor: surface, color: ink }}
      >
        <span>Field notes / 08</span>
        <strong>Trailhead</strong>
        <span>
          {surface} · {ink} type
        </span>
      </div>
      <div className="tones" role="group" aria-label="Surface tones">
        {colors.map((hex, i) => (
          <button
            type="button"
            style={{ backgroundColor: hex, color: readable(hex).ink }}
            aria-label={`Tone ${i + 1}, ${hex}`}
            aria-pressed={i === tone}
            onClick={() => setTone(i)}
            key={i}
          >
            {tone === i ? "✓" : ""}
          </button>
        ))}
      </div>
      <label>
        <input
          type="color"
          id="surface"
          value={color}
          onChange={(e) => {
            setColor(e.target.value);
            setTone(3);
          }}
        />
        Base color {color}
      </label>
      <output>
        Contrast {ratio.toFixed(2)}∶1 · {ratio >= 7 ? "AAA" : "AA"} normal text
      </output>
      <p>
        Pick a tint or shade. This sRGB example compares black and white on a
        solid background. The Kotlin sample below uses perceptual tones.
      </p>
    </div>
  );
}

function SchemaLab() {
  const [email, setEmail] = useState("hiker@example.com");
  const [age, setAge] = useState(12);
  const [consent, setConsent] = useState(true);
  const valid = /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email.trim());
  const error = !valid
    ? "email · Enter a valid email"
    : age < 13 || age > 120
      ? "age · Outside 13..120"
      : !consent
        ? "acceptedTerms · Accept the terms"
        : "Valid · All three fields passed";
  return (
    <div className="lab signup">
      <div className="overline">Validate a sign-up</div>
      <label htmlFor="sample-email">Sample email</label>
      <input
        type="email"
        autoComplete="off"
        id="sample-email"
        aria-invalid={!valid}
        value={email}
        onChange={(e) => setEmail(e.target.value)}
      />
      <label htmlFor="age">
        Age <b>{age}</b>
      </label>
      <input
        type="range"
        id="age"
        min={0}
        max={125}
        value={age}
        onChange={(e) => setAge(Number(e.target.value))}
      />
      <label>
        <input
          type="checkbox"
          checked={consent}
          onChange={(e) => setConsent(e.target.checked)}
        />
        Accept the sample terms
      </label>
      <div className="rules">
        {[
          ["Email", valid],
          ["Age", age >= 13 && age <= 120],
          ["Consent", consent],
        ].map(([name, pass]) => (
          <span key={String(name)} data-pass={pass}>
            {pass ? "✓" : "×"} {name}
          </span>
        ))}
      </div>
      <output>{error}</output>
      <p>
        Local simulation of three rules. Try an empty email or an age of 13.
        Nothing is sent or saved.
      </p>
    </div>
  );
}

export function Lab({ slug }: { slug: string }) {
  if (slug === "inject") return <DependencyLab />;
  if (slug === "signals") return <SignalLab />;
  if (slug === "schema") return <SchemaLab />;
  if (slug === "color") return <ContrastLab />;
  return null;
}
