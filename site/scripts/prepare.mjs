import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';

const SITE_DIR = path.resolve(import.meta.dirname, '..');
const REPO_ROOT = path.resolve(SITE_DIR, '..');
const PUBLIC_DIR = path.join(SITE_DIR, 'public');

const siteOrigin = (process.env.SITE_URL || 'https://crow.build').trim().replace(/\/+$/, '');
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
  const origin = siteOrigin;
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

const DOKKA_ROOT_DESCRIPTION =
  "Kotlin API reference for Crow's modules: signals, UI runtime, routing, query cache, store, schema, dependency injection, motion, and design systems.";

const HTML_ENTITIES = {
  '&amp;': '&',
  '&lt;': '<',
  '&gt;': '>',
  '&quot;': '"',
  '&#39;': "'",
  '&apos;': "'",
  '&nbsp;': ' ',
};

function decodeHtmlEntities(text) {
  return text.replace(
    /&(?:amp|lt|gt|quot|#39|apos|nbsp);|&#(\d+);|&#x([0-9a-fA-F]+);/g,
    (match, dec, hex) => {
      if (dec) return String.fromCodePoint(Number(dec));
      if (hex) return String.fromCodePoint(parseInt(hex, 16));
      return HTML_ENTITIES[match] ?? match;
    },
  );
}

function escapeHtmlAttr(text) {
  return text
    .replaceAll('&', '&amp;')
    .replaceAll('"', '&quot;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;');
}

function stripTagsAndCollapse(htmlFragment) {
  return decodeHtmlEntities(htmlFragment.replace(/<[^>]+>/g, ''))
    .replace(/\s+/g, ' ')
    .trim();
}

function firstSentence(text) {
  const re = /([.!?])(?:\s+|$)/g;
  let match;
  while ((match = re.exec(text)) !== null) {
    const end = match.index + 1;
    const before = text.slice(Math.max(0, match.index - 8), end);
    if (/\b(?:e\.g|i\.e|etc|vs|cf|approx|min|max)\.$/i.test(before)) continue;
    return text.slice(0, end).trim();
  }
  return text.trim();
}

function truncateAtWord(text, maxLength = 155) {
  if (text.length <= maxLength) return text;
  const slice = text.slice(0, maxLength - 1);
  const lastSpace = slice.lastIndexOf(' ');
  const cut = (lastSpace > 40 ? slice.slice(0, lastSpace) : slice).replace(
    /[\s,;:\-–—(\[]+$/,
    '',
  );
  return `${cut}…`;
}

function stripDivByClass(html, className) {
  const marker = `<div class="${className}">`;
  let out = html;
  while (true) {
    const start = out.indexOf(marker);
    if (start < 0) break;
    let depth = 0;
    let i = start;
    while (i < out.length) {
      const nextOpen = out.indexOf('<div', i);
      const nextClose = out.indexOf('</div>', i);
      if (nextClose < 0) {
        i = out.length;
        break;
      }
      if (nextOpen >= 0 && nextOpen < nextClose) {
        depth++;
        i = nextOpen + 4;
      } else {
        depth--;
        i = nextClose + 6;
        if (depth === 0) break;
      }
    }
    out = out.slice(0, start) + out.slice(i);
  }
  return out;
}

function buildDokkaDescription(relPath, html, packagesByModule) {
  if (relPath === 'index.html') {
    return DOKKA_ROOT_DESCRIPTION;
  }
  const parts = relPath.split('/');
  const moduleName = parts[0];
  if (parts.length === 2 && parts[1] === 'index.html') {
    const pkg = packagesByModule.get(moduleName);
    if (pkg?.description) {
      const full = `API reference: ${pkg.description}`;
      if (full.length <= 160) return full;
      return truncateAtWord(`API reference: ${firstSentence(pkg.description)}`, 155);
    }
    const underCover = html.match(
      /UnderCoverText[\s\S]*?<p class="paragraph">([\s\S]*?)<\/p>/,
    );
    if (underCover) {
      return truncateAtWord(
        `${moduleName} API reference: ${firstSentence(stripTagsAndCollapse(underCover[1]))}`,
        155,
      );
    }
    return `Kotlin API reference for ${moduleName}.`;
  }

  const pageType = html.match(/data-page-type="([^"]+)"/)?.[1];
  const crumbsMatch = html.match(/<div class="breadcrumbs">([\s\S]*?)<\/div>/);
  const crumbs = crumbsMatch
    ? stripTagsAndCollapse(
        crumbsMatch[1].replace(/<span class="delimiter">\/<\/span>/g, '\u0000'),
      )
        .split('\u0000')
        .map((s) => s.trim())
        .filter(Boolean)
    : [];

  const mainStart = html.indexOf('<div class="main-content"');
  const tabbedIdx = mainStart >= 0 ? html.indexOf('<div class="tabbedcontent"', mainStart) : -1;
  const footerIdx = mainStart >= 0 ? html.indexOf('<div class="footer"', mainStart) : -1;
  const endIdx = tabbedIdx > 0 ? tabbedIdx : footerIdx > 0 ? footerIdx : html.length;
  let region = mainStart >= 0 ? html.slice(mainStart, endIdx) : '';
  const tableHeaderIdx = region.indexOf('<h4 class="tableheader"');
  if (tableHeaderIdx > 0) region = region.slice(0, tableHeaderIdx);

  const withoutDep = region.includes('deprecation-content')
    ? stripDivByClass(region, 'deprecation-content')
    : region;
  let paragraph = withoutDep.match(/<p class="paragraph">([\s\S]*?)<\/p>/);
  let fromDeprecation = false;
  if (!paragraph && withoutDep !== region) {
    paragraph = region.match(/<p class="paragraph">([\s\S]*?)<\/p>/);
    if (paragraph) fromDeprecation = true;
  }
  let kdoc = paragraph ? firstSentence(stripTagsAndCollapse(paragraph[1])) : '';
  if (kdoc.endsWith(':')) kdoc = `${kdoc.slice(0, -1)}.`;
  if (fromDeprecation && kdoc && !/^deprecated\b/i.test(kdoc)) {
    kdoc = `Deprecated. ${kdoc}`;
  }

  if (pageType === 'package') {
    const pkgName =
      crumbs[1] ||
      stripTagsAndCollapse(html.match(/<title>([\s\S]*?)<\/title>/i)?.[1] || '') ||
      parts[1];
    return kdoc
      ? truncateAtWord(`${pkgName} (${moduleName}): ${kdoc}`, 155)
      : `API reference for package ${pkgName} in ${moduleName}.`;
  }

  let symbol =
    crumbs.slice(2).join('.') ||
    stripTagsAndCollapse(html.match(/<title>([\s\S]*?)<\/title>/i)?.[1] || '') ||
    parts[parts.length - 1].replace(/\.html$/, '');
  if (
    pageType === 'member' &&
    crumbs.length >= 4 &&
    crumbs[crumbs.length - 1] === crumbs[crumbs.length - 2] &&
    region.includes('>constructor<')
  ) {
    symbol = `${crumbs.slice(2, -1).join('.')} constructor`;
  }
  if (!kdoc) {
    return truncateAtWord(`API reference for ${symbol} in ${moduleName}.`, 155);
  }
  return truncateAtWord(`${symbol} (${moduleName}): ${kdoc}`, 155);
}

function upsertMeta(head, name, content) {
  const tag = `<meta name="${name}" content="${escapeHtmlAttr(content)}">`;
  const re = new RegExp(`<meta\\s+name="${name}"\\s+content="[^"]*"\\s*/?>`, 'i');
  // A function, so a `$` in KDoc text is not read as a replacement pattern.
  if (re.test(head)) return head.replace(re, () => tag);
  return `${head}${tag}\n`;
}

function removeMeta(head, name) {
  const re = new RegExp(`<meta\\s+name="${name}"\\s+content="[^"]*"\\s*/?>\\n?`, 'gi');
  return head.replace(re, '');
}

function upsertCanonical(head, href) {
  const tag = `<link rel="canonical" href="${escapeHtmlAttr(href)}">`;
  const re = /<link\s+rel="canonical"\s+href="[^"]*"\s*\/?>/i;
  // A function, so a `$` in KDoc text is not read as a replacement pattern.
  if (re.test(head)) return head.replace(re, () => tag);
  return `${head}${tag}\n`;
}

function patchDokkaTree(dir, urlPath, relDir, packagesByModule, stats) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    const relPath = relDir ? `${relDir}/${entry.name}` : entry.name;
    if (entry.isDirectory()) {
      patchDokkaTree(full, `${urlPath}${entry.name}/`, relPath, packagesByModule, stats);
    } else if (entry.name.endsWith('.html') && entry.name !== 'navigation.html') {
      const original = fs.readFileSync(full, 'utf8');
      const headOpen = /<head\b[^>]*>/i.exec(original);
      const headEndIdx = original.search(/<\/head>/i);
      if (!headOpen || headEndIdx < 0) continue;

      const headStart = headOpen.index;
      let head = original.slice(headStart, headEndIdx);

      // The host serves folder pages without a trailing slash (/api, /api/crow-ui), so Dokka's
      // relative links (styles/style.css) would resolve one folder too high. A <base> on each
      // folder index page points them back at its own folder.
      if (entry.name === 'index.html' && !head.includes('<base ')) {
        head = head.replace(/<head\b[^>]*>/i, `$&<base href="${urlPath}">`);
      }

      // Sync theme preference before Dokka's own inline dark-mode script executes.
      if (!head.includes('applyFromSite')) {
        head = head.replace(
          /(<head\b[^>]*>(?:<base [^>]+>)?)/i,
          `$1${DOKKA_THEME_BRIDGE_SCRIPT}`,
        );
      }

      // Give the root index and module index pages unique, descriptive <title>s.
      const parts = relPath.split('/');
      if (relPath === 'index.html') {
        head = head.replace(/<title>[\s\S]*?<\/title>/i, '<title>API reference · Crow</title>');
      } else if (parts.length === 2 && parts[1] === 'index.html') {
        head = head.replace(
          /<title>[\s\S]*?<\/title>/i,
          `<title>${escapeHtmlAttr(parts[0])} API reference · Crow</title>`,
        );
      }

      // Meta description derived from packages.json (module indexes) or the page's KDoc.
      const description = buildDokkaDescription(relPath, original, packagesByModule);
      head = upsertMeta(head, 'description', description);

      // Canonical URL matching Cloudflare Workers Assets `html_handling: "drop-trailing-slash"`:
      // `/api/index.html` -> `/api`, `/api/crow-ui/crow.ui/-box.html` -> `/api/crow-ui/crow.ui/-box`.
      const canonicalPath =
        entry.name === 'index.html'
          ? urlPath.replace(/\/+$/, '') || '/'
          : `${urlPath}${entry.name.slice(0, -'.html'.length)}`;
      head = upsertCanonical(head, `${siteOrigin}${canonicalPath}`);

      // Keep preview and rc API reference pages non-indexable, matching the rest of the site.
      if (buildInfo.channel !== 'production') {
        head = upsertMeta(head, 'robots', 'noindex');
      } else {
        head = removeMeta(head, 'robots');
      }

      // Ensure our custom Crow Dokka stylesheet is always loaded, even when syncing
      // prebuilt Dokka output that predates the customStyleSheets build option.
      if (!head.includes('crow-dokka.css')) {
        const relRoot = path.relative(dir, apiOut).split(path.sep).join('/');
        const cssHref = relRoot ? `${relRoot}/styles/crow-dokka.css` : 'styles/crow-dokka.css';
        head = `${head}<link href="${cssHref}" rel="Stylesheet">\n`;
      }

      const updated = original.slice(0, headStart) + head + original.slice(headEndIdx);
      stats.scanned++;
      if (updated !== original) {
        fs.writeFileSync(full, updated, 'utf8');
        stats.written++;
      }
    }
  }
}

import { generateEcosystem } from './ecosystem.mjs';
await generateEcosystem(buildInfo);

const generatedPackages = JSON.parse(
  fs.readFileSync(path.join(SITE_DIR, 'src', 'generated', 'packages.json'), 'utf8'),
);
const packagesByModule = new Map(
  generatedPackages.map((pkg) => [`crow-${pkg.slug}`, pkg]),
);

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
  const placeholderCanonical = `${siteOrigin}${basePrefix}/api`;
  const placeholderRobots =
    buildInfo.channel !== 'production'
      ? '\n  <meta name="robots" content="noindex" />'
      : '';
  fs.writeFileSync(
    path.join(apiOut, 'index.html'),
    `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>API reference · Crow</title>
  <meta name="description" content="${escapeHtmlAttr(DOKKA_ROOT_DESCRIPTION)}" />
  <link rel="canonical" href="${escapeHtmlAttr(placeholderCanonical)}" />${placeholderRobots}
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
  const patchStart = performance.now();
  const stats = { scanned: 0, written: 0 };
  patchDokkaTree(apiOut, `${basePrefix}/api/`, '', packagesByModule, stats);
  const patchMs = Math.round(performance.now() - patchStart);
  console.log(
    `[prepare] Patched ${stats.written}/${stats.scanned} Dokka HTML pages in ${patchMs} ms`,
  );
}

import { prepareComparisons } from './compare.mjs';
prepareComparisons();
