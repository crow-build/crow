// A small orthographic terrain renderer. Both horizontal axes recede from
// the front corner, so rows of equal x + z can be painted back to front.
type XY = [number, number];
const { sin, cos, exp, max, min, abs, floor } = Math;
function height(x: number, z: number, range: number) {
  const ridge = (u: number, v: number, s: number, w: number) =>
    s * exp(-w * Math.hypot(x - u, (z - v) * 0.85));
  const r = range;
  const peaks = max(
    ridge(-0.12 + 0.21 * r, 0.32, 0.99, 1.99),
    ridge(0.47, 0.13 - 0.18 * r, 0.71, 2.5),
    ridge(-0.6, 0.15 + 0.14 * r, 0.67, 2.2),
    ridge(0.15, 0.7, 0.71, 2.5),
  );
  const rock =
    0.06 * sin(17 * x + 4 * z) * sin(14 * z - 5 * x) +
    0.026 * cos(x * 34 + z * 37) +
    0.012 * sin(x * 94 - z * 24);
  const lake = 0.47 * exp(-8 * ((x + 0.21) ** 2 + (z + 0.45) ** 2));
  return max(0.058, peaks + rock * min(1, peaks * 2.8) - lake - 0.06);
}

const grid = 44;
const fraction = (n: number) => n - floor(n);
type Vertex = [number, number, number];
type Cell = { a: Vertex; b: Vertex; c: Vertex; tree: number };
export function landscape(range: number) {
  const cells: Cell[] = [];
  const vertex = (i: number, j: number): Vertex => {
    const x = (i / grid) * 2 - 1,
      z = (j / grid) * 2 - 1;
    return [x, z, height(x, z, range)];
  };
  for (let d = 2 * grid - 2; d >= 0; d--) {
    for (let i = max(0, d - grid + 1); i <= min(d, grid - 1); i++) {
      const j = d - i;
      const a = vertex(i, j),
        b = vertex(i + 1, j),
        c = vertex(i + 1, j + 1),
        e = vertex(i, j + 1);
      cells.push(
        { a: c, b: e, c: b, tree: 0 },
        { a, b, c: e, tree: fraction(sin(i * 923 + j * 441) * 3284) },
      );
    }
  }
  return cells;
}

const palettes = [
  [
    "#405961",
    "#74a19a",
    "#638079",
    "#879477",
    "#b79c7b",
    "#c3aaa0",
    "#fff3dc",
    "#243c37",
    "#ff5526",
  ],
  [
    "#213961",
    "#48769a",
    "#375c61",
    "#556672",
    "#8e7c91",
    "#a394ab",
    "#fce6e1",
    "#171e36",
    "#ff895b",
  ],
];

export function renderTerrain(
  ctx: CanvasRenderingContext2D,
  mesh: Cell[],
  angle: number,
  range: number,
  dusk: boolean,
  progress: number,
) {
  const palette = palettes[Number(dusk)];
  const [water, shallows, forest, hill, rock, high, snow, pine, route] =
    palette;
  const ca = cos(angle),
    sa = sin(angle);
  function point(x: number, z: number, h: number): XY {
    return [
      400 + 242 * (x * ca - z * sa),
      323 - 115 * (z * ca + x * sa) - 263 * h,
    ];
  }
  const ratio = ctx.canvas.width / 800;
  ctx.setTransform(ratio, 0, 0, ratio, 0, 0);
  ctx.clearRect(0, 0, 800, 565);
  ctx.lineJoin = "round";
  function poly(color: string, a: XY, b: XY, c: XY, d?: XY) {
    ctx.beginPath();
    ctx.moveTo(...a);
    ctx.lineTo(...b);
    ctx.lineTo(...c);
    if (d) ctx.lineTo(...d);
    ctx.closePath();
    ctx.fillStyle = color;
    ctx.fill();
    ctx.lineWidth = 0.7;
    ctx.strokeStyle = color;
    ctx.stroke();
  }
  for (const [i, k] of [
    [0, 1],
    [1, 0],
  ]) {
    const edge = (t: number, h: number) => point(t * i - k, t * k - i, h);
    const top = (t: number) => edge(t, height(t * i - k, t * k - i, range));
    for (let j = 0; j < grid; j++) {
      const s = (2 * j) / grid - 1,
        t = s + 2 / grid;
      const a = top(s),
        b = top(t);
      for (const [y, color] of [
        [-0.17, i ? "#191e20" : "#303738"],
        [-0.115, i ? "#373938" : "#5e5a54"],
        [-0.083, i ? "#272c2b" : "#434641"],
        [-0.026, i ? "#5d5145" : "#867361"],
      ] as const)
        poly(color, a, b, edge(t, y), edge(s, y));
    }
  }
  const trees: [XY, number][] = [];
  for (const { a, b, c, tree } of mesh) {
    const h = (a[2] + b[2] + c[2]) / 3;
    const x = point(...a),
      y = point(...b),
      z = point(...c);
    const shade = min(
      0.52,
      abs(
        0.11 +
          (b[2] - a[2] + (a[2] - c[2]) * 0.7) * 3.6 * (a[0] > b[0] ? -1 : 1),
      ),
    );
    const color =
      h < 0.059
        ? tree > 0.88
          ? shallows
          : water
        : h < 0.16
          ? forest
          : h < 0.29
            ? hill
            : h < 0.42
              ? rock
              : h < 0.54
                ? high
                : snow;
    poly(color, x, y, z);
    ctx.globalAlpha = shade;
    ctx.fillStyle = dusk ? "#0f142b" : "#151823";
    ctx.fill();
    ctx.globalAlpha = 1;
    if (h > 0.082 && h < 0.235 && tree > 0.74)
      trees.push([x, 6 + tree ** 6 * 14]);
  }
  for (const [[x, y], h] of trees) {
    poly(pine, [x - h * 0.22, y], [x, y - h], [x + h * 0.22, y]);
    poly(dusk ? "#486470" : "#4d6756", [x - h * 0.22, y], [x, y - h], [x, y]);
  }
  // A route along the near face. Sample the same field as the mesh.
  const path = (t: number): XY => {
    const x =
      0.63 + (-0.75 + range * 0.21) * t + (0.165 - 0.165 * t) * sin(16 * t);
    const z = -0.68 + 1 * t;
    return point(x, z, height(x, z, range) + 0.013);
  };
  ctx.beginPath();
  for (let n = 0; n <= 100; n++) ctx.lineTo(...path(n / 100));
  ctx.lineCap = "round";
  ctx.lineWidth = 8;
  ctx.strokeStyle = "#16191488";
  ctx.stroke();
  ctx.lineWidth = 4.5;
  ctx.strokeStyle = route;
  ctx.stroke();
  const [x, y] = path(progress);
  for (const [r, color] of [
    [21, "#ff633866"],
    [13, "#fff8ed"],
    [8, route],
  ] as const) {
    ctx.beginPath();
    ctx.arc(x, y, r, 0, Math.PI * 2);
    ctx.fillStyle = color;
    ctx.fill();
  }
}
