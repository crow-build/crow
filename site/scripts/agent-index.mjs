import { readFileSync, writeFileSync } from "node:fs";

const dir = "dist/public/";
const read = (name) => readFileSync(dir + name, "utf8");
const data = JSON.parse(read("packages.json"));
const site = data.packages[0].url.replace(/\/[^/]+$/, "");
const intro = [
  "# Crow " + data.version + " · " + data.channel,
  "Crow is an Android-only Kotlin app framework. Components mount once. Signals drive updates. Some libraries also run in plain JVM projects.",
  "[Package manifest](" +
    site +
    "/packages.json) · [Installation](" +
    site +
    "/docs/start/installation.md) · [First app](" +
    site +
    "/docs/start/first-app.md) · [Diagnostics](" +
    site +
    "/docs/reference/diagnostics.md) · [Kotlin API](" +
    site +
    "/api) · [Roadmap](" +
    data.repository +
    "/blob/main/docs/ROADMAP.md)",
  "## Packages and tools",
].join("\n\n");
for (const full of [false, true]) {
  const filename = full ? "llms-full.txt" : "llms.txt";
  const items = data.packages.map((p) =>
    full
      ? read(p.slug + ".md")
      : "- [" +
        p.name +
        "](" +
        p.url +
        ".md) (" +
        p.adoption +
        ", " +
        (p.version || "source only") +
        ") — " +
        p.title,
  );
  const docs = read(filename);
  if (!docs.startsWith(intro))
    writeFileSync(
      dir + filename,
      intro + "\n\n" + items.join("\n") + "\n\n" + docs,
    );
}
