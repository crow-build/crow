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
              return (
                /grid|flex/.test(style.display) ||
                line.getBoundingClientRect().height >
                  parseFloat(style.lineHeight) * 1.5
              );
            }),
            h1: document.querySelectorAll("h1").length,
            theme: document.documentElement.classList.contains("dark")
              ? "dark"
              : "light",
          };
        });
        if (
          layout.overflow > 1 ||
          layout.brokenCode ||
          !layout.h1 ||
          layout.theme !== colorScheme
        )
          issues.push([path, variant, layout]);
        checks++;
        if (path === "/") {
          assert(
            await page.locator(".poster").isVisible(),
            "Reduced motion must use the still illustration",
          );
          assert.equal(await page.locator(".flight canvas").isVisible(), false);
          assert.equal(await page.getByText("Raw K2 IR").count(), 0);
        }
        if (
          width === 390 &&
          colorScheme === "light" &&
          (await page.locator(".process").count())
        ) {
          const controls = page.locator(".process-controls button");
          const stages = new Set();
          for (const index of [1, 2, 0]) {
            await controls.nth(index).click();
            assert.equal(
              await controls.nth(index).getAttribute("aria-pressed"),
              "true",
            );
            stages.add(await page.locator(".process p").innerText());
          }
          assert.equal(stages.size, 3, path);
        }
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
  page.setDefaultTimeout(8000);
  await page.goto(origin);
  const button = (name) => page.getByRole("button", { name, exact: true });
  const pixels = (selector) =>
    page
      .locator(selector)
      .evaluate((canvas) => canvas.toDataURL().slice(-12000));
  await button("Replay crow flight").click();
  const first = await pixels(".flight canvas");
  await page.waitForTimeout(520);
  assert.notEqual(
    await pixels(".flight canvas"),
    first,
    "Wings should change during flight",
  );
  await page.emulateMedia({ reducedMotion: "reduce" });
  await page.locator(".poster").waitFor({ state: "visible" });
  await page.getByRole("link", { name: /Try the demo/ }).click();
  await button("Save Ember Peak").click();
  await page.getByLabel("Hiking progress").press("End");
  await button("Next trail").click();
  await page.getByText("High Lake", { exact: true }).waitFor();
  await button("Choose a hike").click();
  await page.locator(".trail-list button").first().click();
  assert.equal(
    await button("Save Ember Peak").getAttribute("aria-pressed"),
    "true",
  );
  assert.equal(await page.getByLabel("Hiking progress").inputValue(), "100");
  const before = await pixels(".relief canvas");
  await button("Rotate terrain right").click();
  await page.waitForFunction(
    (value) =>
      document.querySelector(".relief canvas").toDataURL().slice(-12000) !==
      value,
    before,
  );
  await button("After dark").click();
  await page.locator('.scenery[data-night="true"]').waitFor();
  await button("Kotlin/JVM").click();
  await page.locator("#path-1").waitFor({ state: "visible" });
  await button("Agents").click();
  await page.locator("#path-2").waitFor({ state: "visible" });
  await button("Copy first app commands").click();
  assert.match(
    await page.evaluate(() => navigator.clipboard.readText()),
    /crow new trails/,
  );
  await page.goto(origin + "/examples#compiler-trace");
  await page.getByRole("button", { name: "+1", exact: true }).click();
  await page.getByText("Count: 1", { exact: true }).waitFor();
  await page.getByRole("button", { name: "Accent", exact: true }).click();
  await page.getByText("Phase: Draw only", { exact: true }).waitFor();
  await page.getByRole("button", { name: "Raw K2 IR" }).click();
  await page.getByRole("button", { name: "Reset counter" }).click();
  await page.goto(origin);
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
  await page.getByLabel("@Inject Clock").uncheck();
  await page.getByText(/CR2001 · No binding/).waitFor();
  await page.getByLabel("@Inject Reminder").uncheck();
  await page.getByText(/No binding for Reminder/).waitFor();
  await page.getByLabel("Compiler plugin", { exact: true }).uncheck();
  await page.getByText(/still needs the compiler plugin/).waitFor();
  await page.goto(origin + "/signals");
  await page.locator("#quantity").press("ArrowRight");
  await page.locator("output").filter({ hasText: "$24" }).waitFor();
  await page.getByLabel("Express shipping").check();
  await page.locator("output").filter({ hasText: "$31" }).waitFor();
  await page.goto(origin + "/schema");
  await page.locator("#age").press("ArrowRight");
  await page.getByText(/All three fields passed/).waitFor();
  await page.getByLabel("Sample email").fill("invalid");
  await page
    .locator(".signup output")
    .filter({ hasText: "Enter a valid email" })
    .waitFor();
  await page.goto(origin + "/color");
  await page.locator("#surface").fill("#ffffff");
  await page.getByText(/21.00∶1/).waitFor();
  await page.locator(".tones button").last().click();
  await page
    .locator(".type-sample")
    .filter({ hasText: "white type" })
    .waitFor();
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
