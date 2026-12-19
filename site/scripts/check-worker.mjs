// Runs the built Worker locally and requests what the static files don't answer. The other site
// checks only read dist/public, so a Worker that fails on startup passes all of them.
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { cpSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:net";
import { tmpdir } from "node:os";
import path from "node:path";

const base = (process.env.SITE_BASE || "").replace(/^\/*|\/*$/g, "").replace(/^(?=.)/, "/");
const port = await new Promise((resolve) => {
  const probe = createServer().listen(0, "127.0.0.1", () => {
    const { port } = probe.address();
    probe.close(() => resolve(port));
  });
});
// wrangler watches every asset, and the thousands of API reference pages exhaust macOS's file
// descriptors. The Worker only needs an assets binding, so it gets one page.
const assets = mkdtempSync(path.join(tmpdir(), "crow-worker-assets-"));
cpSync("dist/public/docs/index.html", path.join(assets, "docs", "index.html"));
const config = "dist/server/wrangler.check.json";
const built = JSON.parse(readFileSync("dist/server/wrangler.json", "utf8"));
writeFileSync(config, JSON.stringify({ ...built, assets: { ...built.assets, directory: assets } }));

const worker = spawn(
  process.execPath,
  ["node_modules/wrangler/bin/wrangler.js", "dev", "--config", config,
    "--local", "--ip", "127.0.0.1", "--port", String(port)],
  { stdio: ["ignore", "pipe", "pipe"], env: { ...process.env, WRANGLER_SEND_METRICS: "false" } },
);
let log = "";
for (const stream of [worker.stdout, worker.stderr]) stream.on("data", (chunk) => (log += chunk));

const request = async (path, init) => {
  const response = await fetch(`http://127.0.0.1:${port}${base}${path}`, {
    redirect: "manual",
    signal: AbortSignal.timeout(20_000),
    ...init,
  });
  await response.arrayBuffer();
  return response.status;
};
const post = (path) =>
  request(path, { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" });

async function ready() {
  const deadline = Date.now() + 60_000;
  while (Date.now() < deadline) {
    assert(worker.exitCode === null, "wrangler dev exited before it served a page");
    try {
      return await request("/docs");
    } catch {
      await new Promise((resolve) => setTimeout(resolve, 250));
    }
  }
  assert.fail("wrangler dev did not answer within 60 s");
}

try {
  assert.equal(await ready(), 200, "a static page is served");
  assert.equal(await request("/no-such-page"), 404, "an unknown page is a 404");
  // Both reject an empty body, so no feedback is posted and no model is called.
  assert.equal(await post("/api/feedback/page"), 400, "the feedback route runs");
  assert.equal(await post("/api/ai"), 400, "the Ask AI route runs");
  console.log("Worker check passed: static page, 404 page, feedback and Ask AI routes.");
} catch (error) {
  console.error(log);
  throw error;
} finally {
  worker.kill("SIGTERM");
  rmSync(config);
  rmSync(assets, { recursive: true });
}
