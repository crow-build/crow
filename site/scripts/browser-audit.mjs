// Run after npm run build. Serve only the generated static tree on loopback.
import { chromium } from "playwright";
import AxeBuilder from "@axe-core/playwright";
import { createServer } from "node:http";
import { readFileSync, existsSync, mkdirSync, writeFileSync } from "node:fs";
import { extname, join, resolve } from "node:path";
import assert from "node:assert/strict";

const out = resolve("dist/public");
const report = resolve("../build/site-review");
mkdirSync(report, { recursive: true });
const types = {
  ".js": "text/javascript",
  ".css": "text/css",
  ".html": "text/html",
  ".svg": "image/svg+xml",
  ".woff2": "font/woff2",
  ".json": "application/json",
  ".png": "image/png",
};
const server = createServer((req, res) => {
  const path = new URL(req.url, "http://localhost").pathname;
  let file = join(out, path);
  if (existsSync(join(file, "index.html"))) file = join(file, "index.html");
  try {
    const data = readFileSync(file);
    res
      .writeHead(200, {
        "Content-Type":
          (types[extname(file)] ?? "text/plain") + "; charset=utf-8",
      })
      .end(data);
  } catch {
    res.writeHead(404).end();
  }
});
await new Promise((done) => server.listen(0, "127.0.0.1", done));
const origin = "http://127.0.0.1:" + server.address().port;
const pages = [
  ...readFileSync(out + "/sitemap.xml", "utf8").matchAll(/<loc>([^<]+)/g),
].map((m) => new URL(m[1]).pathname);
const browser = await chromium.launch({
  channel: process.env.CHROME_CHANNEL || "chrome",
});
const issues = [],
  screenshots = [
    "/",
    "/inject",
    "/examples",
    "/packages",
    "/docs",
    "/jetpack-compose-alternative",
    "/ui",
    "/agent",
    "/signals",
    "/schema",
    "/color",
    "/changelog",
  ];
let checks = 0;
try {
  const scenarios = [390, 820, 1440].flatMap((width) =>
    ["light", "dark"].map((colorScheme) => ({ width, colorScheme })),
  );
  await Promise.all(
    scenarios.map(async ({ width, colorScheme }) => {
      const context = await browser.newContext({
        viewport: { width, height: 960 },
        colorScheme,
        reducedMotion: "reduce",
      });
      const page = await context.newPage();
      const variant = width + "-" + colorScheme;
      page.on("pageerror", (e) =>
        issues.push([page.url(), variant, e.message]),
      );
      for (const path of pages) {
        const response = await page.goto(origin + path, { waitUntil: "load" });
        assert.equal(response.status(), 200, path);
        const layout = await page.evaluate(async () => {
          await document.fonts.ready;
          return {
            overflow: document.documentElement.scrollWidth - innerWidth,
            // Shiki splits tokens into spans. Grid or flex on the parent
            // breaks their whitespace and can superimpose tokens on mobile.
            brokenCode: Array.from(
              document.querySelectorAll(".crow-code-panel .shiki .line"),
            ).some((line) => {
              const style = getComputedStyle(line);
              return /grid|flex/.test(style.display) ||
                line.getBoundingClientRect().height > parseFloat(style.lineHeight) * 1.5;
            }),
            h1: document.querySelectorAll("h1").length,
            theme: document.documentElement.classList.contains("dark")
              ? "dark"
              : "light",
          };
        });
        if (layout.overflow > 1 || layout.brokenCode || !layout.h1 || layout.theme !== colorScheme)
          issues.push([path, variant, layout]);
        checks++;
        if (screenshots.includes(path)) {
          const name = (path.slice(1) || "home") + "-" + variant;
          await page.screenshot({ path: report + "/" + name + ".png" });
          if (width !== 820) {
            const { violations } = await new AxeBuilder({ page })
              .withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"])
              .analyze();
            for (const v of violations)
              issues.push([
                path,
                variant,
                v.id,
                v.nodes.length,
                v.nodes[0].target,
                v.nodes[0].failureSummary,
              ]);
          }
        }
      }
      console.log(variant, pages.length);
      await context.close();
    }),
  );
  const staticPage = await browser.newPage({ javaScriptEnabled: false });
  for (const [path, selector] of [
    ["/", "#ui-engine"],
    ["/packages", 'a.package-link[href="/inject"]'],
    ["/inject", "#setup"],
    ["/docs/start/installation", '[id="1-configure-plugin-repositories"]'],
    ["/api/crow-inject", "h1"],
    ["/jetpack-compose-alternative", "article h2"],
  ]) {
    const response = await staticPage.goto(origin + path);
    assert.equal(response.status(), 200, path);
    assert(await staticPage.locator(selector).first().isVisible(), path);
  }
  await staticPage.close();
  console.log("Static content passed without JavaScript");
  const page = await browser.newPage({
    permissions: ["clipboard-read", "clipboard-write"],
  });
  await page.goto(origin);
  await page.getByRole("button", { name: "+1", exact: true }).click();
  await page.getByText("Count: 1", { exact: true }).waitFor();
  await page.getByRole("button", { name: "Accent", exact: true }).click();
  await page.getByText("Phase: Draw only", { exact: true }).waitFor();
  await page.getByRole("button", { name: "Raw K2 IR" }).click();
  await page.getByRole("button", { name: "Reset counter" }).click();
  await page.getByRole("button", { name: "Copy installer command" }).click();
  assert.match(
    await page.evaluate(() => navigator.clipboard.readText()),
    /install.sh/,
  );
  await page.getByRole("button", { name: "Switch color theme" }).click();
  await page.locator("html.dark").waitFor();
  await page.getByRole("button", { name: "Search documentation" }).click();
  await page.getByRole("dialog").first().waitFor();
  await page.keyboard.press("Escape");
  await page.setViewportSize({ width: 390, height: 844 });
  await page.locator(".utilities summary").click();
  await page
    .getByRole("navigation", { name: "Mobile" })
    .getByText("Packages")
    .click();
  await page.waitForURL(origin + "/packages");
  await page.locator("html.dark").waitFor();
  await page.locator('a.package-link[href="/inject"]').click();
  await page.waitForURL(origin + "/inject");
  await page.getByRole("button", { name: "Copy build.gradle.kts" }).click();
  assert.match(
    await page.evaluate(() => navigator.clipboard.readText()),
    /crow-compiler/,
  );
  await page.getByRole("button", { name: "Remove @Inject from Clock" }).click();
  await page.getByText(/CR2001 · No binding/).waitFor();
  await page.goto(origin + "/signals");
  await page.locator("#quantity").press("ArrowRight");
  await page.locator("output").filter({ hasText: "$24" }).waitFor();
  await page.goto(origin + "/schema");
  await page.locator("#age").press("ArrowRight");
  await page.getByText("Age accepted").waitFor();
  await page.goto(origin + "/color");
  await page.locator("#surface").fill("#ffffff");
  await page.getByText(/21.00∶1/).waitFor();
  console.log("Interactions passed");
} finally {
  writeFileSync(
    report + "/results.json",
    JSON.stringify({ checks, issues }, null, 2),
  );
  console.log({ checks, issues: issues.length });
  await browser.close();
  server.close();
}
if (issues.length) process.exitCode = 1;
