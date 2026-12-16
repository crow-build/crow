// Check the projected model itself, including poses between the screenshots.
// Node 24 loads these type-only TypeScript modules without a separate bundler.
import assert from "node:assert/strict";
import { drawCrow } from "../src/components/home/plumage.ts";
import { landscape, renderTerrain } from "../src/components/home/terrain.ts";

function projection(width, height) {
  let left = width,
    top = height,
    right = 0,
    bottom = 0;
  function point(x, y) {
    assert(Number.isFinite(x) && Number.isFinite(y));
    left = Math.min(left, x);
    right = Math.max(right, x);
    top = Math.min(top, y);
    bottom = Math.max(bottom, y);
  }
  const noop = () => {};
  return {
    canvas: { width, height },
    moveTo: point,
    lineTo: point,
    quadraticCurveTo(x1, y1, x2, y2) {
      point(x1, y1);
      point(x2, y2);
    },
    arc(x, y, r) {
      point(x - r, y - r);
      point(x + r, y + r);
    },
    setTransform: noop,
    clearRect: noop,
    beginPath: noop,
    closePath: noop,
    fill: noop,
    stroke: noop,
    check(label) {
      assert(
        left >= 0 && top >= 0 && right <= width && bottom <= height,
        label + " clipped at " + [left, top, right, bottom].map(Math.round),
      );
      assert(
        right - left > width * 0.52 && bottom - top > height * 0.12,
        label + " collapsed",
      );
    },
  };
}
let poses = 0;
for (let n = 0; n <= 96; n++) {
  for (const x of [-1, 0, 1])
    for (const y of [-1, 0, 1]) {
      const ctx = projection(800, 620);
      const t = n / 96;
      const ramp = Math.min(1, 6 * Math.min(t, 1 - t));
      drawCrow(ctx, x, y, t * 4 * Math.PI, ramp * ramp * (3 - 2 * ramp));
      ctx.check("Flight " + [n, x, y]);
      poses++;
    }
}
for (const range of [0, 1, 2]) {
  const mesh = landscape(range);
  for (const bearing of [12, 39, 78])
    for (const distance of [0, 0.5, 1]) {
      const ctx = projection(800, 565);
      renderTerrain(
        ctx,
        mesh,
        (bearing * Math.PI) / 180,
        range,
        distance === 1,
        distance,
      );
      ctx.check("Terrain " + [range, bearing, distance]);
    }
}
console.log("Verified", poses, "flight poses and 27 terrain projections.");
