// Deterministic ridgelines. Vary the wavelength at each scale to break up
// the silhouette without filters or a client animation loop.
function ridge(heights: number[], seed: number) {
  const steps = 360;
  let path = "M0 210";
  for (let i = 0; i < steps; i++) {
    const t = (i / steps) * (heights.length - 1);
    const k = Math.floor(t);
    const y =
      heights[k] +
      (t - k) * (heights[k + 1] - heights[k]) +
      Math.sin(i * 0.37 + seed) * 3 +
      Math.cos(i * 1.37 + seed) * 2 +
      Math.sin(i * 12.1) * 1.8;
    path += `L${i * 4} ${Math.round(y)}`;
  }
  return path + "L1440 " + heights.at(-1) + "V210Z";
}

export function Landscape() {
  return (
    <svg
      className="range"
      viewBox="0 0 1440 210"
      preserveAspectRatio="none"
      aria-hidden="true"
    >
      <defs>
        <path
          id="fir"
          d="M0 0 3 13 1 11 5 21 2 19 7 30 2 27 9 39 3 36 11 49 4 45 13 60 2 56 1 65H-1L-2 56-12 60-5 46-10 49-3 35-8 39-2 27-7 31-2 19-5 21-1 11-3 14Z"
        />
      </defs>
      {[
        [81, 118, 129, 146, 129, 119, 94, 120, 85, 44, 69, 31, 58, 34, 10],
        [125, 146, 158, 165, 151, 133, 134, 108, 129, 114, 79, 106, 78, 56, 87],
        [
          151, 157, 179, 176, 163, 180, 160, 158, 145, 127, 150, 132, 107, 114,
          90,
        ],
        [
          175, 199, 208, 215, 219, 215, 202, 203, 187, 171, 167, 154, 161, 136,
          120,
        ],
      ].map((h, i) => (
        <path
          d={ridge(h, i * 7)}
          opacity={[0.075, 0.09, 0.12, 0.16][i]}
          key={i}
        />
      ))}
      {[0, 1].map((side) => (
        <g key={side} transform={side ? "translate(1440 0) scale(-1 1)" : ""}>
          {Array.from({ length: 61 }, (_, i) => {
            const scale =
              (0.34 + 0.58 * (1 + Math.sin(21 * i + 0.7))) *
              (1 - i / 76) *
              (side ? 1.5 : 0.82);
            return (
              <use
                href="#fir"
                key={i}
                opacity=".38"
                transform={`translate(${i * 5} ${210 - scale * 53}) scale(${scale.toFixed(2)})`}
              />
            );
          })}
        </g>
      ))}
    </svg>
  );
}
