"use client";

import { useRef, useState } from "react";
import { flushSync } from "react-dom";

const recordings = [
  {
    id: "design",
    title: "Design systems",
    description:
      "The same settings screen switches from Lens to Material 3, changes its accent to purple, then shows custom controls built with Crow UI.",
    file: "DesignStudio.kt",
  },
  {
    id: "gestures",
    title: "Drag to reorder",
    description:
      "Drag a track down the playlist. Its neighbors slide into the empty space, then the track settles into its new position when the finger lifts.",
    file: "GesturesChatStudio.kt",
  },
  {
    id: "glass",
    title: "Glass effects",
    description:
      "Two glass shapes move across a grid. Watch the lines bend at the edges and the shapes merge as they overlap.",
    file: "GlassShaderStudio.kt",
  },
];

export function Showcase({ base }: { base: string }) {
  const [selected, select] = useState(0);
  const { id, title, description, file } = recordings[selected];
  const player = useRef<HTMLVideoElement>(null);
  const [playing, setPlaying] = useState(false);

  function play(index: number) {
    if (index === selected && playing) {
      player.current?.pause();
      return;
    }
    // Load the selected recording inside the play gesture, including on iOS.
    flushSync(() => select(index));
    const video = player.current;
    if (!video) return;
    video.play().catch(() => {
      // Native controls stay available if the browser requires a direct tap.
      if (video === player.current) setPlaying(false);
    });
    if (video.getBoundingClientRect().bottom > window.innerHeight)
      video.scrollIntoView({ block: "nearest" });
  }

  const source =
    "https://github.com/crow-build/crow/blob/main/apps/showcase/src/main/kotlin/crow/showcase/";
  return (
    <section className="showcase" id="showcase">
      <div className="wrap chapter reel">
        <div>
          <div className="overline">Crow Showcase</div>
          <h2>See Crow on Android.</h2>
          <p className="story">
            Choose a recording from the Showcase app. Play it here, then open
            the Kotlin file for that screen.
          </p>
          <div
            role="group"
            className="clip-picker"
            aria-label="Android recordings"
          >
            {recordings.map((item, i) => (
              <button
                key={item.id}
                type="button"
                onClick={() => play(i)}
                aria-label={
                  (i === selected && playing ? "Pause " : "Play ") + item.title
                }
                aria-current={i === selected ? "true" : undefined}
              >
                <span aria-hidden="true">0{i + 1}</span>
                {item.title}
                <span aria-hidden="true">
                  <svg
                    width="21"
                    height="21"
                    viewBox="0 0 24 24"
                    fill="currentColor"
                  >
                    <path
                      d={
                        i === selected && playing
                          ? "M6 4h4v16H6zM14 4h4v16h-4z"
                          : "M6 4l14 8-14 8z"
                      }
                    />
                  </svg>
                </span>
              </button>
            ))}
          </div>
          <div aria-live="polite">
            <p className="clip-description" id="clip-description">
              {description}
            </p>
            <a className="more" href={source + id + "/" + file}>
              Open {file} ↗
            </a>
          </div>
        </div>
        <figure>
          <video
            key={id}
            ref={player}
            onPlay={() => setPlaying(true)}
            onPause={() => setPlaying(false)}
            width={576}
            height={1284}
            controls
            muted
            playsInline
            preload="none"
            aria-label={title + " on Android"}
            aria-describedby="clip-description"
            poster={base + "/" + id + ".webp"}
            src={base + "/" + id + ".mp4"}
          />
          <figcaption>Android emulator · Silent recording</figcaption>
        </figure>
      </div>
    </section>
  );
}
