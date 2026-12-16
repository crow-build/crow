// World axes run from bill to tail, down, and along the wingspan. Each feather
// is folded about its shaft. The two hands lag the elbows on the upstroke.
type Point = [number, number, number];
const mix = (a: Point, b: Point, t: number): Point => [
  a[0] + (b[0] - a[0]) * t,
  a[1] + (b[1] - a[1]) * t,
  a[2] + (b[2] - a[2]) * t,
];

export function drawCrow(
  c: CanvasRenderingContext2D,
  turn: number,
  tilt: number,
  phase: number,
  energy: number,
) {
  const beat = (1 - Math.cos(phase)) * 0.5 * energy;
  const angle = 0.46 + turn * 0.1 - beat * 0.3;
  const bank = 0.17 + tilt * 0.047 + energy * Math.sin(phase / 2) * 0.05;
  const ca = Math.cos(angle),
    sa = Math.sin(angle),
    cb = Math.cos(bank),
    sb = Math.sin(bank);
  const scale = c.canvas.width / 800;
  c.setTransform(scale, 0, 0, scale, 0, 0);
  c.clearRect(0, 0, 800, 620);
  function project([x, y, z]: Point) {
    const d = z * ca - x * sa;
    const k = 2350 / (2350 - d * cb - y * sb);
    return [
      371 + (x * ca + z * sa) * k * 0.955 + 11 * beat,
      356 +
        (y * cb - d * sb) * k -
        62 * beat +
        9 * energy * Math.sin(phase - 0.9),
    ];
  }
  function face(fill: string, ...points: Point[]) {
    c.beginPath();
    for (const p of points) {
      const [x, y] = project(p);
      c.lineTo(x, y);
    }
    c.closePath();
    c.fillStyle = fill;
    c.fill();
    c.strokeStyle = fill;
    c.lineWidth = 0.65;
    c.lineJoin = "round";
    c.stroke();
  }
  function ink(v: number) {
    const a = Math.round(v);
    return `rgb(${a} ${a + 1} ${a + Math.round((v - 20) * 0.082)})`;
  }
  function feather(
    root: Point,
    tip: Point,
    width: number,
    tone: number,
    skew: number,
    tail = false,
  ) {
    const dx = tip[0] - root[0],
      dy = tip[1] - root[1],
      dz = tip[2] - root[2];
    const length = Math.hypot(dx, dy, dz);
    const h = Math.hypot(dy, dz) / length;

    const twist = 0.23;
    const up = Math.cos(twist);
    const side = Math.sin(twist);
    const point = (t: number, w: number, fold = 0): Point => {
      const [x, y, z] = mix(root, tip, t);
      const v = width * w;
      if (tail) return [x, y + v * 0.74 + fold, z - v * 0.68];
      return [
        x + h * v * up,
        y +
          v *
            (((-dy * dx) / (length * length * h)) * up +
              (side * dz) / (h * length)) +
          fold,
        z -
          v *
            (((dz * dx) / (length * length * h)) * up +
              (side * dy) / (h * length)),
      ];
    };
    const base = point(0.18, -0.69),
      leading = point(0.64, -0.75),
      ridge = point(0.65, 0.04, -3);
    const trailing = point(0.78, 0.6),
      heel = point(0.32, 1.1);
    function vane(color: string, controls: Point[], finish: Point[]) {
      c.beginPath();
      const [rx, ry] = project(root);
      c.moveTo(rx, ry);
      for (let j = 0; j < controls.length; j += 2) {
        const [a, b] = project(controls[j]);
        const [u, v] = project(controls[j + 1]);
        c.quadraticCurveTo(a, b, u, v);
      }
      for (const f of finish) {
        const [x, y] = project(f);
        c.lineTo(x, y);
      }
      c.closePath();
      c.fillStyle = color;
      c.fill();
    }
    const edge = [base, leading, point(0.94, -0.36), tip];
    vane(ink(tone), [...edge, point(0.93, 0.31), trailing, heel, root], []);
    vane(ink(tone + 21 + skew), edge, [ridge]);
    face(ink(tone + 4), root, ridge, tip, trailing, heel);
    face(
      ink(tone + 48 + skew),
      point(0.28, -0.03),
      ridge,
      point(0.95, 0),
      point(0.66, 0.16),
    );
    if (length > 135) {
      c.beginPath();
      for (let n = 0; n < 11; n++) {
        const t = 0.49 + n * 0.029;
        const [x, y] = project(point(t, 0));
        const [u, v] = project(point(t + 0.04, 0.39));
        c.moveTo(x, y);
        c.lineTo(u, v);
      }
      c.lineWidth = 0.72;
      c.strokeStyle = "#efeee629";
      c.stroke();
    }
  }
  function wing(side: number) {
    const s = side;
    const elbow = 0.615 - beat * 1.16 + (s < 0 ? 0.31 * (1 - beat) : 0);
    const wrist =
      0.666 +
      (s < 0 ? 0.31 * (1 - beat) : 0) -
      energy * 0.65 * (1 - Math.cos(phase - 0.59));
    function joint(x: number, r: number, camber: number): Point {
      const fore = Math.min(184, r),
        hand = Math.max(0, r - 184);
      return [
        x + hand * 0.15 * beat,
        camber - fore * Math.sin(elbow) - hand * Math.sin(wrist),
        s * (fore * Math.cos(elbow) + hand * Math.cos(wrist)),
      ];
    }
    const root = joint(-110, 22, -12),
      bend = joint(-26, 190, -20);
    const tips = [
      [92, 422],
      [158, 416],
      [217, 390],
      [260, 346],
      [284, 307],
      [293, 265],
      [281, 227],
      [260, 198],
      [239, 172],
      [215, 150],
      [193, 123],
      [171, 104],
      [149, 80],
      [130, 56],
    ];
    face(
      "#18191a",
      root,
      bend,
      joint(86, 300, 3),
      joint(169, 160, 9),
      joint(114, 58, 13),
    );
    for (let i = tips.length - 1; i >= 0; i--) {
      const [x, r] = tips[i];
      const k = i / 13;
      const base = joint(
        -32 - Math.max(0, i - 5) * 6,
        Math.min(182, 186 * (1 - k)),
        -4,
      );
      const tip = joint(x, r, 4 + 3 * Math.sin(i * 0.64) + 15 * beat);
      feather(
        base,
        tip,
        41 - 7 * k,
        side < 0 ? 25 + (i % 3) * 6 : 13 + (i % 3) * 5,
        7 * Math.sin(i * 3.5 + angle * 5),
      );
    }
    // Overlapping rows of coverts taper into the wrist.
    for (let row = 0; row < 3; row++) {
      for (let i = 10; i >= 0; i--) {
        const u = i / 10;
        const r = 192 * (1 - u) + 21;
        const base = joint(-4 - 88 * u, r, -13);
        const tip = joint(
          132 - 53 * row - 38 * u,
          r + (108 - row * 28) * (1 - u) ** 3 - 10 * u,
          6 + row,
        );
        feather(
          base,
          tip,
          15 - row * 1.5,
          14 + ((i * 13 + row * 9) % 17),
          9 * Math.sin(i + bank * 9),
        );
      }
    }
    face(
      "#434441",
      root,
      joint(-64, 148, -11),
      bend,
      joint(34, 280, -10),
      joint(-34, 138, -4),
    );
    face(
      "#1a1c1e",
      root,
      joint(-68, 90, -17),
      joint(-20, 184, -12),
      joint(7, 209, -15),
      joint(-19, 108, 0),
    );
  }
  wing(-1);
  for (let j = -5; j <= 5; j++) {
    const v = j / 5;
    feather(
      [81, 20, 10 * v],
      [400 - 37 * v * v - 6 * v, 45 - v * 48 + beat * 15, 100 * v],
      27,
      15 + ((j + 5) % 3) * 6,
      5,
      true,
    );
  }
  // Section rings of the torso, nape and skull. Draw the facing facets last.
  const rings = [
    [-273, -27, 17, 18],
    [-251, -34, 39, 31],
    [-225, -35, 48, 40],
    [-198, -30, 49, 39],
    [-161, -15, 43, 39],
    [-115, -6, 55, 54],
    [-50, 0, 68, 64],
    [13, 4, 62, 54],
    [99, 8, 41, 32],
    [192, 22, 8, 6],
  ];
  const shell = rings.map(([x, y, h, w]) =>
    Array.from({ length: 9 }, (_, i): Point => {
      const a = (Math.PI * i) / 8;
      return [x, y - h * Math.cos(a), w * Math.sin(a)];
    }),
  );
  for (let i = shell.length - 2; i >= 0; i--) {
    const a = shell[i],
      b = shell[i + 1];
    for (let j = 0; j < 8; j++) {
      const light =
        [64, 48, 31, 23, 17, 14, 20, 29][j] + 4 * Math.cos(i * 5 + turn);
      face(ink(light), a[j], a[j + 1], b[j]);
      face(ink(light - 5), b[j], a[j + 1], b[j + 1]);
    }
  }
  // Facial planes, two mandibles and a lacquered eye.
  const tip: Point = [-354, -5, 0],
    brow: Point = [-255, -52, 16];
  face(
    "#141515",
    tip,
    [-339, -26, 1],
    [-314, -41, 7],
    brow,
    [-218, -20, 36],
    [-266, -9, 10],
  );
  face("#535451", tip, [-339, -26, 1], [-310, -43, 6], brow, [-286, -32, 14]);
  face("#8f9087", tip, [-315, -21, 14], [-265, -27, 20], [-305, -20, 14]);
  face(
    "#252725",
    [-348, -9, 4],
    [-251, -20, 23],
    [-238, -4, 15],
    [-279, -7, 10],
  );
  face(
    "#111214",
    [-268, -38, 19],
    [-226, -48, 40],
    [-199, -42, 43],
    [-245, -25, 33],
  );
  for (const [r, color] of [
    [9, "#101113"],
    [6, "#ff9f47"],
    [3.8, "#070806"],
    [1.4, "#fff7da"],
  ] as const) {
    const [x, y] = project([-238, -41, 38]);
    c.beginPath();
    c.fillStyle = color;
    c.arc(x - (r < 2 ? 2 : 0), y - (r < 2 ? 2 : 0), r, 0, Math.PI * 2);
    c.fill();
  }
  for (let j = 0; j < 6; j++) {
    const y = j * 6;
    face(
      ink(23 + (j % 2) * 8),
      [-231 + y, -11 + y, 22],
      [-139 + y, 7 + y * 1.6, 32],
      [-189 + y, 9 + y, 26],
    );
  }
  for (const offset of [0, 23]) {
    const x = offset;
    face(
      "#151617",
      [x - 14, 51, 10],
      [x + 22, 77, 13],
      [x + 79, 77, 16],
      [x + 48, 71, 16],
      [x + 19, 65, 12],
    );
    face(
      "#252523",
      [x + 36, 72, 15],
      [x + 57, 87, 15],
      [x + 74, 85, 11],
      [x + 59, 82, 12],
      [x + 51, 73, 12],
    );
  }
  wing(1);
}
