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
  ".mp4": "video/mp4",
  ".webp": "image/webp",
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
          assert(await page.locator('.flight img[src$="/flight.svg"]').isVisible());
          assert.equal(await page.locator(".flight canvas").count(), 0);
          assert.equal(await page.getByText("Raw K2 IR").count(), 0);
        }
        if (
          width === 390 &&
          colorScheme === "light" &&
          (await page.locator(".walkthrough").count())
        ) {
          assert.equal(await page.locator(".walkthrough li").count(), 3, path);
          assert(await page.locator(".product .codebox").isVisible(), path);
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
    ["/", ".flight img"],
    ["/", "#how-it-works .phase-code pre"],
    ["/", "#evidence table.bench-table"],
    ["/", "#showcase video[controls]"],
    ["/", "#agents .agent-trace"],
    ["/", "#from-compose .paired pre"],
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
  const illustration = page.locator('.flight img[src$="/flight.svg"]');
  await illustration.evaluate((image) => image.decode());
  assert(await illustration.isVisible());
  assert.equal(await page.locator(".flight canvas, .flight button").count(), 0);
  await page.emulateMedia({ reducedMotion: "reduce" });
  assert.equal(
    await illustration.evaluate((image) => getComputedStyle(image).animationName),
    "none",
  );
  const agentCopy = button("Copy for agents");
  assert(
    await agentCopy.isVisible(),
    "The hero needs a setup prompt for agents",
  );
  await agentCopy.click();
  await page
    .locator(".intro .actions")
    .getByText("Copied!", { exact: true })
    .waitFor();
  const prompt = await page.evaluate(() => navigator.clipboard.readText());
  for (const required of [
    "https://crow.build/docs/start/installation.md",
    await page.locator(".command code").innerText(),
    "crow doctor",
    "crow setup",
    "crow.jsonc",
    "crow new",
    "crow test",
    "crow build",
    "crow dev",
  ])
    assert(prompt.includes(required), required);
  assert.equal(page.url(), origin + "/");

  const blocked = await browser.newPage({
    viewport: { width: 390, height: 844 },
  });
  await blocked.addInitScript(() => {
    Object.defineProperty(navigator, "clipboard", { value: undefined });
  });
  await blocked.goto(origin);
  await blocked.getByRole("button", { name: "Copy for agents" }).click();
  const fallback = blocked.getByRole("dialog", { name: "Crow setup prompt" });
  const field = fallback.getByRole("textbox");
  assert.equal(await field.inputValue(), prompt);
  assert(
    await field.evaluate(
      (el) => el.selectionStart === 0 && el.selectionEnd === el.value.length,
    ),
  );
  await fallback.getByRole("button", { name: "Close" }).click();
  assert(!(await fallback.isVisible()));
  await blocked.close();

  await page.locator("#how-it-works").scrollIntoViewIfNeeded();
  await page.getByRole("button", { name: "accent = Accent.Ember", exact: true }).click();
  await page.locator(".phase-status").getByText("Draw only · 0 layouts", { exact: true }).waitFor();
  await page.getByRole("button", { name: "showBreakdown = true", exact: true }).click();
  await page.locator(".phase-preview").getByText("Unit price: $24", { exact: true }).waitFor();

  await page.locator("#from-compose").scrollIntoViewIfNeeded();
  const pairs = JSON.parse(
    readFileSync("src/generated/comparisons.json", "utf8"),
  );
  for (const width of [390, 1280]) {
    await page.setViewportSize({ width, height: 900 });
    for (const [index, title] of [
      "Local state",
      "Lists",
      "Effects",
    ].entries()) {
      await button(title).click();
      const panes = page.locator(".listing");
      assert.equal(await panes.count(), 2);
      if (width === 390) {
        const expand = page.getByLabel("Show full functions");
        await expand.uncheck();
        assert.equal(await panes.locator(".source-row:visible").count(), 2);
        await expand.check();
        assert((await panes.locator(".source-row:visible").count()) > 2);
      }
      const seen = new Set();
      for (const step of await page.locator(".reading button").all()) {
        await step.press("Enter");
        const marked = panes.locator('[data-highlight="true"]');
        assert.equal(await marked.count(), 2);
        seen.add((await marked.allTextContents()).join("|"));
      }
      assert.equal(seen.size, 3);
      for (const [i, key] of ["compose", "crow"].entries()) {
        const pane = panes.nth(i);
        const code = await pane.locator("code").textContent();
        assert.equal(
          code.replaceAll("\u00a0", " ").trim(),
          pairs[index][key].shown,
        );
        await pane.getByRole("button").click();
        assert.equal(
          await page.evaluate(() => navigator.clipboard.readText()),
          pairs[index][key].full,
        );
      }
      assert.equal(
        await page.evaluate(
          () => document.documentElement.scrollWidth - innerWidth,
        ),
        0,
      );
    }
  }
  for (const [name, file] of [
    ["Glass effects", "GlassShaderStudio"],
    ["Drag to reorder", "GesturesChatStudio"],
    ["Design systems", "DesignStudio"],
  ]) {
    await button("Play " + name).click();
    const clip = page.locator(".reel video");
    assert(await clip.isVisible());
    assert.equal(await clip.evaluate((v) => !v.autoplay && v.controls), true);
    assert(
      (await page.locator(".reel a").getAttribute("href")).endsWith(
        file + ".kt",
      ),
    );
    await button("Pause " + name).waitFor();
    await page.waitForFunction(
      () => document.querySelector(".reel video").currentTime > 0.15,
    );
    await button("Pause " + name).click();
    assert(await clip.evaluate((v) => v.paused));
  }
  await button("Copy first app commands").click();
  assert.match(
    await page.evaluate(() => navigator.clipboard.readText()),
    /crow new notes/,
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
