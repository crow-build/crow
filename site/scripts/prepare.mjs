import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';

const SITE_DIR = path.resolve(import.meta.dirname, '..');
const REPO_ROOT = path.resolve(SITE_DIR, '..');
const PUBLIC_DIR = path.join(SITE_DIR, 'public');

const rawBase = (process.env.SITE_BASE || '').trim();
const basePrefix =
  rawBase === '' || rawBase === '/'
    ? ''
    : `/${rawBase.replace(/^\/+|\/+$/g, '')}`;

fs.mkdirSync(PUBLIC_DIR, { recursive: true });

// 1. Copy official Crow brand marks from docs/brand/
const brandDir = path.join(REPO_ROOT, 'docs', 'brand');
const brandAssets = [
  'favicon.svg',
  'crow.svg',
  'crow-dark.svg',
  'crow-icon-32.png',
  'crow-icon-180.png',
  'crow-icon-192.png',
  'crow-icon-512.png',
  // preview.crow.build and rc.crow.build recolor the crow in the header and tab (see writeBuildInfo).
  ...['preview', 'rc'].flatMap((variant) => [
    `favicon-${variant}.svg`,
    `crow-${variant}.svg`,
    `crow-${variant}-dark.svg`,
    `crow-${variant}-icon-32.png`,
    `crow-${variant}-icon-180.png`,
  ]),
];

for (const file of brandAssets) {
  const src = path.join(brandDir, file);
  if (fs.existsSync(src)) {
    fs.copyFileSync(src, path.join(PUBLIC_DIR, file));
  }
}

// 2. Stamp which build this is, for the header's version label and logo. Channels:
// - production: crow.build, the released version, the black crow;
// - rc: rc.crow.build, deployed by rc releases, the rc's version, the blue crow;
// - preview: preview.crow.build (and any other host), deployed by pushes to main, the commit,
//   the amber crow (main is past every version).
// The release jobs set CROW_SITE_VERSION to the tag's version; other builds fall back to
// gradle.properties, which holds the next release's base version.
function writeBuildInfo() {
  const origin = (process.env.SITE_URL || 'https://crow.build').trim().replace(/\/+$/, '');
  const releaseVersion = (process.env.CROW_SITE_VERSION || '').trim().replace(/^v/, '');
  const channel =
    origin === 'https://crow.build'
      ? 'production'
      : origin === 'https://rc.crow.build'
        ? 'rc'
        : 'preview';
  const gradleProps = fs.readFileSync(path.join(REPO_ROOT, 'gradle.properties'), 'utf8');
  const baseVersion = /^crow\.version=(.+)$/m.exec(gradleProps)?.[1]?.trim();
  if (!baseVersion) throw new Error('gradle.properties has no crow.version');
  const versionCatalog = fs.readFileSync(path.join(REPO_ROOT, 'gradle', 'libs.versions.toml'), 'utf8');
  const kotlin = /^kotlin\s*=\s*"([^"]+)"/m.exec(versionCatalog)?.[1];
  if (!kotlin) throw new Error('gradle/libs.versions.toml has no kotlin version');
  let commit = (process.env.GITHUB_SHA || '').trim();
  if (!commit) {
    try {
      commit = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: REPO_ROOT, encoding: 'utf8' }).trim();
    } catch {
      commit = '';
    }
  }
  const version = releaseVersion || (channel === 'production' ? baseVersion : 'main');
  const info = { channel, version, baseVersion, kotlin, commit: commit.slice(0, 7), commitFull: commit };
  const outDir = path.join(SITE_DIR, 'src', 'generated');
  fs.mkdirSync(outDir, { recursive: true });
  fs.writeFileSync(path.join(outDir, 'build-info.json'), `${JSON.stringify(info, null, 2)}\n`, 'utf8');
  console.log(`[prepare] Build info: ${channel} ${version}${info.commit ? ` (${info.commit})` : ''}`);
  return info;
}

const buildInfo = writeBuildInfo();
const marksPrefix = buildInfo.channel === 'production' ? 'crow' : `crow-${buildInfo.channel}`;
const faviconName = buildInfo.channel === 'production' ? 'favicon.svg' : `favicon-${buildInfo.channel}.svg`;

// 3. Sync Dokka HTML API reference into public/api/ when available
const dokkaOut = path.join(REPO_ROOT, 'build', 'dokka', 'html');
const apiOut = path.join(PUBLIC_DIR, 'api');
const crowDokkaCss = path.join(SITE_DIR, 'dokka', 'crow-dokka.css');
const crowDarkSvg = path.join(brandDir, `${marksPrefix}-dark.svg`);
const crowFaviconSvg = path.join(brandDir, faviconName);
const requireDokka =
  process.env.DOKKA_REQUIRED === '1' || process.env.DOKKA_REQUIRED === 'true';

// Keep Dokka's `dokka-dark-mode` key synchronized with the site's `theme` key
// (`"light" | "dark" | "system"`), defaulting to OS system preference.
const DOKKA_THEME_BRIDGE_SCRIPT = `<script>(function(){try{var s=localStorage;function applyFromSite(){var t=s.getItem('theme');if(t==='dark'){s.setItem('dokka-dark-mode','true');}else if(t==='light'){s.setItem('dokka-dark-mode','false');}else{s.removeItem('dokka-dark-mode');}}applyFromSite();window.addEventListener('DOMContentLoaded',function(){var btn=document.getElementById('theme-toggle-button');if(btn){btn.addEventListener('click',function(){setTimeout(function(){var dark=document.documentElement.classList.contains('theme-dark');s.setItem('theme',dark?'dark':'light');},0);});}});window.addEventListener('storage',function(e){if(e.key==='theme'){applyFromSite();var dark=e.newValue==='dark'||(e.newValue!=='light'&&window.matchMedia&&window.matchMedia('(prefers-color-scheme: dark)').matches);document.documentElement.classList.toggle('theme-dark',dark);}});}catch(_){}})();</script>`;

function patchDokkaTree(dir, urlPath) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      patchDokkaTree(full, `${urlPath}${entry.name}/`);
    } else if (entry.name.endsWith('.html')) {
      let html = fs.readFileSync(full, 'utf8');
      let changed = false;

      // The host serves folder pages without a trailing slash (/api, /api/crow-ui), so Dokka's
      // relative links (styles/style.css) would resolve one folder too high. A <base> on each
      // folder index page points them back at its own folder.
      if (entry.name === 'index.html' && !html.includes('<base ')) {
        html = html.replace(/<head>/i, `<head><base href="${urlPath}">`);
        changed = true;
      }

      // Sync theme preference before Dokka's own inline dark-mode script executes.
      if (!html.includes("applyFromSite")) {
        html = html.replace(
          /(<head>(?:<base [^>]+>)?)/i,
          `$1${DOKKA_THEME_BRIDGE_SCRIPT}`,
        );
        changed = true;
      }

      // Ensure our custom Crow Dokka stylesheet is always loaded, even when syncing
      // prebuilt Dokka output that predates the customStyleSheets build option.
      if (!html.includes('crow-dokka.css')) {
        const relRoot = path.relative(dir, apiOut).split(path.sep).join('/');
        const cssHref = relRoot ? `${relRoot}/styles/crow-dokka.css` : 'styles/crow-dokka.css';
        html = html.replace(
          /<\/head>/i,
          `<link href="${cssHref}" rel="Stylesheet">\n</head>`,
        );
        changed = true;
      }

      if (changed) {
        fs.writeFileSync(full, html, 'utf8');
      }
    }
  }
}

const hasBuiltDokka = fs.existsSync(path.join(dokkaOut, 'index.html'));
const hasExistingApi =
  !hasBuiltDokka &&
  fs.existsSync(path.join(apiOut, 'index.html')) &&
  fs.existsSync(path.join(apiOut, 'styles', 'style.css'));

if (hasBuiltDokka) {
  fs.rmSync(apiOut, { recursive: true, force: true });
  fs.mkdirSync(apiOut, { recursive: true });
  fs.cpSync(dokkaOut, apiOut, { recursive: true });
  console.log('[prepare] Synced Dokka API reference into public/api/');
} else if (hasExistingApi) {
  console.log('[prepare] Preserved existing Dokka API reference in public/api/');
} else if (requireDokka) {
  throw new Error(
    `Missing Dokka output at ${dokkaOut}. Run \`gradle :dokkaGenerate\` from the repository root before building.`,
  );
} else {
  fs.rmSync(apiOut, { recursive: true, force: true });
  fs.mkdirSync(apiOut, { recursive: true });
  fs.writeFileSync(
    path.join(apiOut, 'index.html'),
    `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>Crow API Reference</title>
  <link rel="icon" href="${basePrefix}/${faviconName}" type="image/svg+xml" />
  <script>
    (function () {
      try {
        var t = localStorage.getItem('theme');
        var dark = t === 'dark' || (t !== 'light' && window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches);
        document.documentElement.classList.toggle('dark', dark);
      } catch (_) {}
    })();
  </script>
  <style>
    :root {
      color-scheme: light dark;
      --bg: #FAF8F2;
      --fg: #171815;
      --muted: #55544D;
      --surface: #F2EFE7;
      --border: #D8D6CC;
      --accent: #A93312;
    }
    html.dark {
      --bg: #171815;
      --fg: #FAF8F2;
      --muted: #BEBBB3;
      --surface: #1F201E;
      --border: #3D3D39;
      --accent: #FF855F;
    }
    body {
      margin: 0;
      background: var(--bg);
      color: var(--fg);
      font-family: ui-sans-serif, system-ui, -apple-system, BlinkMacSystemFont, 'Segoe UI', sans-serif;
      line-height: 1.6;
    }
    main {
      max-width: 640px;
      margin: 4rem auto;
      padding: 0 1.5rem;
    }
    h1 {
      font-size: 1.75rem;
      letter-spacing: -0.025em;
      margin: 0 0 0.75rem;
    }
    p { color: var(--muted); }
    code {
      background: var(--surface);
      border: 1px solid var(--border);
      color: var(--fg);
      padding: 0.15rem 0.45rem;
      border-radius: 0.375rem;
      font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
      font-size: 0.9em;
    }
    a {
      color: var(--accent);
      text-underline-offset: 3px;
    }
  </style>
</head>
<body>
  <main>
    <h1>Crow API Reference</h1>
    <p>Dokka HTML has not been generated locally yet. Run <code>gradle :dokkaGenerate</code> at the repository root, then rebuild the site to populate the full Kotlin API reference.</p>
    <p><a href="${basePrefix}/docs">Back to Crow Documentation</a></p>
  </main>
</body>
</html>
`,
    'utf8',
  );
  console.log('[prepare] Wrote local placeholder for public/api/index.html');
}

if (hasBuiltDokka || hasExistingApi) {
  fs.mkdirSync(path.join(apiOut, 'styles'), { recursive: true });
  fs.mkdirSync(path.join(apiOut, 'images'), { recursive: true });
  if (fs.existsSync(crowDokkaCss)) {
    fs.copyFileSync(crowDokkaCss, path.join(apiOut, 'styles', 'crow-dokka.css'));
  }
  if (fs.existsSync(crowDarkSvg)) {
    fs.copyFileSync(crowDarkSvg, path.join(apiOut, 'images', 'crow-dark.svg'));
  }
  if (fs.existsSync(crowFaviconSvg)) {
    fs.copyFileSync(crowFaviconSvg, path.join(apiOut, 'images', 'logo-icon.svg'));
  }
  patchDokkaTree(apiOut, `${basePrefix}/api/`);
}

import { generateEcosystem } from "./ecosystem.mjs";
await generateEcosystem(buildInfo);

import { prepareComparisons } from "./compare.mjs";
prepareComparisons();
