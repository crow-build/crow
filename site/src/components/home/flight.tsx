"use client";

import { useEffect, useRef, useState } from "react";
import { drawCrow } from "./plumage";

export function Flight({ poster }: { poster: string }) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const [ready, setReady] = useState(false);
  const [take, setTake] = useState(0);
  useEffect(() => {
    const el = canvas.current;
    const ctx = el?.getContext("2d");
    if (!el || !ctx) return;
    const reduced = matchMedia("(prefers-reduced-motion: reduce)");
    let frame = 0,
      visible = true;
    let start = performance.now();
    let yaw = 0,
      pitch = 0,
      x = 0,
      y = 0;
    const redraw = () => {
      if (!frame && visible) frame = requestAnimationFrame(render);
    };
    function render(now: number) {
      frame = 0;
      if (!ctx || !el || !visible || reduced.matches) return;
      yaw += (x - yaw) * 0.1;
      pitch += (y - pitch) * 0.1;
      const t = Math.min(1, Math.max(0, (now - start) / 3800));
      const phase = t * 4 * Math.PI;
      const ramp = Math.min(1, 6 * Math.min(t, 1 - t));
      const energy = ramp * ramp * (3 - 2 * ramp);
      drawCrow(ctx, yaw, pitch, phase, energy);
      if (t < 1 || Math.abs(yaw - x) + Math.abs(pitch - y) > 0.001) redraw();
    }
    const resize = new ResizeObserver(() => {
      const w = Math.min(
        1700,
        Math.round(el.clientWidth * Math.max(1.5, devicePixelRatio)),
      );
      if (w === 0) return;
      el.width = w;
      el.height = Math.round((w * 620) / 800);
      cancelAnimationFrame(frame);
      render(performance.now());
      setReady(!reduced.matches);
    });
    resize.observe(el);
    const watch = new IntersectionObserver(([entry]) => {
      visible = entry.isIntersecting;
      if (visible) redraw();
    });
    watch.observe(el);
    const aim = (event: PointerEvent) => {
      if (reduced.matches || event.pointerType === "touch") return;
      const r = el.getBoundingClientRect();
      x = (2 * (event.clientX - r.left)) / r.width - 1;
      y = (2 * (event.clientY - r.top)) / r.height - 1;
      redraw();
    };
    const reset = () => {
      x = y = 0;
      redraw();
    };
    const preference = () => {
      start = performance.now();
      reset();
      setReady(!reduced.matches);
    };
    el.addEventListener("pointermove", aim);
    el.addEventListener("pointerleave", reset);
    reduced.addEventListener("change", preference);
    return () => {
      resize.disconnect();
      watch.disconnect();
      cancelAnimationFrame(frame);
      el.removeEventListener("pointermove", aim);
      el.removeEventListener("pointerleave", reset);
      reduced.removeEventListener("change", preference);
    };
  }, [take]);
  return (
    <div className="flight" data-ready={ready}>
      <img
        className="poster"
        width="760"
        height="610"
        fetchPriority="high"
        src={poster}
        alt=""
      />
      <div className="solar" aria-hidden="true" />
      <canvas width="800" height="620" ref={canvas} aria-hidden="true" />
      {ready && (
        <button
          type="button"
          className="replay"
          aria-label="Replay crow flight"
          title="Replay crow flight"
          onClick={() => {
            setTake(take + 1);
          }}
        >
          <svg
            width="17"
            height="17"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            strokeWidth="1.8"
          >
            <path d="M3 11a9 9 0 1 1 3 8M3 3v8h8" />
          </svg>
        </button>
      )}
    </div>
  );
}
