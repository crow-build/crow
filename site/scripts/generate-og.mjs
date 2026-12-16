import { readFileSync, mkdirSync } from "node:fs";
import sharp from "sharp";

export async function generatePreviews(packages) {
  mkdirSync("public/social", { recursive: true });
  const flight = readFileSync("public/flight.svg", "utf8").replace(
    "<svg ",
    '<svg x="558" y="50" width="646" height="565" ',
  );
  const mark = readFileSync("../docs/brand/crow.svg", "utf8").replace(
    "<svg ",
    '<svg x="64" y="58" width="76" height="76" ',
  );
  for (const { slug, name, adoption } of [
    { slug: "", name: "Native Android", adoption: "Pure Kotlin" },
    ...packages,
  ]) {
    const words = name.length > 11 ? name.split(" ") : [name];
    const svg = `<svg width="1200" height="630" xmlns="http://www.w3.org/2000/svg">
      <rect width="1200" height="630" fill="#faf8f2"/>${flight}${mark}
      <g font-family="sans-serif" font-weight="bold" fill="#171815">
        <text x="156" y="118" font-size="60">Crow</text>
        ${words.map((w, i) => `<text x="60" y="${300 + i * 98}" font-size="${Math.min(94, 820 / w.length)}">${w}</text>`).join("")}
        <text x="66" y="510" font-size="34" fill="#ac3010">${adoption.replace("&", "&amp;")}</text>
      </g></svg>`;
    await sharp(Buffer.from(svg))
      .png({ palette: true })
      .toFile(slug ? `public/social/${slug}.png` : "public/og.png");
  }
}
