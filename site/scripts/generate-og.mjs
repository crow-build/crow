#!/usr/bin/env node
/**
 * Generates site/public/og.png (1200x630) from docs/brand/crow-dark.svg and
 * the self-hosted Geist Variable font.
 *
 * Uses headless Chrome when available so Geist typography renders crisply.
 * Run: `node scripts/generate-og.mjs`
 */

import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const SITE_DIR = path.resolve(import.meta.dirname, "..");
const REPO_ROOT = path.resolve(SITE_DIR, "..");
const CROW_DARK_SVG = path.join(REPO_ROOT, "docs", "brand", "crow-dark.svg");
const GEIST_FONT = path.join(
  SITE_DIR,
  "node_modules",
  "@fontsource-variable",
  "geist",
  "files",
  "geist-latin-wght-normal.woff2",
);
const GEIST_MONO_FONT = path.join(
  SITE_DIR,
  "node_modules",
  "@fontsource-variable",
  "geist-mono",
  "files",
  "geist-mono-latin-wght-normal.woff2",
);
const OUT_PNG = path.join(SITE_DIR, "public", "og.png");

const CHROME_CANDIDATES = [
  process.env.CHROME_PATH,
  "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
  "/Applications/Chromium.app/Contents/MacOS/Chromium",
  "/usr/bin/google-chrome",
  "/usr/bin/chromium",
  "/usr/bin/chromium-browser",
].filter(Boolean);

const chromeBin = CHROME_CANDIDATES.find((p) => fs.existsSync(p));
if (!chromeBin) {
  throw new Error(
    "Chrome/Chromium not found. Set CHROME_PATH to regenerate site/public/og.png.",
  );
}

const crowDarkB64 = fs.readFileSync(CROW_DARK_SVG).toString("base64");
const geistB64 = fs.readFileSync(GEIST_FONT).toString("base64");
const geistMonoB64 = fs.readFileSync(GEIST_MONO_FONT).toString("base64");

const html = `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8" />
<style>
  @font-face {
    font-family: 'Geist Variable';
    font-style: normal;
    font-weight: 100 900;
    src: url(data:font/woff2;base64,${geistB64}) format('woff2-variations');
  }
  @font-face {
    font-family: 'Geist Mono Variable';
    font-style: normal;
    font-weight: 100 900;
    src: url(data:font/woff2;base64,${geistMonoB64}) format('woff2-variations');
  }
  * { box-sizing: border-box; margin: 0; padding: 0; }
  html, body {
    width: 1200px;
    height: 630px;
    overflow: hidden;
    background: #0B0B0C;
    color: #FAFAF7;
    font-family: 'Geist Variable', system-ui, sans-serif;
    -webkit-font-smoothing: antialiased;
  }
  .frame {
    position: relative;
    width: 1200px;
    height: 630px;
    padding: 72px 80px;
    display: flex;
    flex-direction: column;
    justify-content: space-between;
    background: #0B0B0C;
  }
  .top-rule {
    position: absolute;
    top: 0;
    left: 0;
    right: 0;
    height: 6px;
    background: #C6F432;
  }
  .header {
    display: flex;
    align-items: center;
    justify-content: space-between;
  }
  .brand-pill {
    display: inline-flex;
    align-items: center;
    gap: 12px;
    font-family: 'Geist Mono Variable', monospace;
    font-size: 20px;
    font-weight: 500;
    color: #C6F432;
    letter-spacing: -0.01em;
  }
  .brand-dot {
    width: 10px;
    height: 10px;
    border-radius: 2px;
    background: #C6F432;
  }
  .url {
    font-family: 'Geist Mono Variable', monospace;
    font-size: 20px;
    color: #A8A79E;
  }
  .center {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 56px;
  }
  .copy {
    flex: 1;
    min-width: 0;
  }
  .name {
    font-size: 28px;
    font-weight: 600;
    color: #C6F432;
    letter-spacing: -0.02em;
    margin-bottom: 18px;
  }
  h1 {
    font-size: 64px;
    font-weight: 650;
    line-height: 1.06;
    letter-spacing: -0.035em;
    color: #FAFAF7;
    max-width: 680px;
  }
  .mark-wrap {
    flex: 0 0 auto;
    display: flex;
    align-items: center;
    justify-content: center;
    padding: 8px;
  }
  .mark {
    width: 280px;
    height: 280px;
    object-fit: contain;
    display: block;
  }
  .footer {
    display: flex;
    align-items: center;
    justify-content: space-between;
    border-top: 1px solid #2A2A2F;
    padding-top: 24px;
    font-size: 21px;
    color: #A8A79E;
  }
  .footer strong {
    color: #FAFAF7;
    font-weight: 500;
  }
</style>
</head>
<body>
  <div class="frame">
    <div class="top-rule"></div>
    <div class="header">
      <div class="brand-pill">
        <span class="brand-dot"></span>
        <span>KOTLIN · ANDROID</span>
      </div>
      <div class="url">crow.build</div>
    </div>
    <div class="center">
      <div class="copy">
        <div class="name">Crow</div>
        <h1>Native Android apps,<br />built precisely.</h1>
      </div>
      <div class="mark-wrap">
        <img class="mark" src="data:image/svg+xml;base64,${crowDarkB64}" alt="Crow" />
      </div>
    </div>
    <div class="footer">
      <span><strong>UI engine</strong> · <strong>App stack</strong> · <strong>Fast loop</strong> · <strong>Built for agents</strong></span>
      <span>Apache-2.0</span>
    </div>
  </div>
</body>
</html>`;

const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "crow-og-"));
const htmlPath = path.join(tmpDir, "og.html");
fs.writeFileSync(htmlPath, html, "utf8");
fs.mkdirSync(path.dirname(OUT_PNG), { recursive: true });

try {
  execFileSync(
    chromeBin,
    [
      "--headless=new",
      "--disable-gpu",
      "--no-sandbox",
      "--hide-scrollbars",
      "--force-device-scale-factor=1",
      "--window-size=1200,630",
      `--screenshot=${OUT_PNG}`,
      `file://${htmlPath}`,
    ],
    { stdio: "pipe" },
  );
  const stat = fs.statSync(OUT_PNG);
  console.log(`[generate-og] Wrote ${OUT_PNG} (${(stat.size / 1024).toFixed(1)} KiB)`);
} finally {
  fs.rmSync(tmpDir, { recursive: true, force: true });
}
