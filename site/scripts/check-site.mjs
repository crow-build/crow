import { readFileSync, existsSync, writeFileSync, mkdirSync } from "node:fs";
import { gzipSync } from "node:zlib";
import assert from "node:assert/strict";

const dir = "dist/public";
const read = (path) => readFileSync(dir + path, "utf8");
const { packages, version, channel } = JSON.parse(read("/packages.json"));
const site = packages[0].url.replace(/\/[^/]+$/, "");
const urls = [...read("/sitemap.xml").matchAll(/<loc>([^<]*)<\/loc>/g)].map(
  (m) => m[1],
);
const paths = urls.map((u) => u.slice(site.length));
const seen = new Set(),
  external = new Set();
const pagePaths = new Set(paths);
const fragments = new Map();
let largest = 0;

function unique(value, path) {
  assert(value && !seen.has(value), `${path}: absent or duplicate ${value}`);
  seen.add(value);
}
for (const path of paths) {
  const html = read(path.replace(/\/$/, "") + "/index.html");
  const head = html.split("</head>")[0];
  unique(path, path);
  unique(head.match(/<title>(.*?)<\/title>/s)?.[1], path);
  unique(head.match(/<meta name="description" content="([^"]+)"/)?.[1], path);
  assert.equal(html.match(/<h1\b/g)?.length, 1, path);
  assert(head.includes(`rel="canonical" href="${site}${path}"`), path);
  assert(head.includes(`property="og:url" content="${site}${path}"`), path);
  assert(head.includes('name="twitter:card"'), path);
  if (channel !== "production")
    assert(head.includes('name="robots" content="noindex"'), path);
  const asset = head.match(/property="og:image" content="([^"]+)"/)?.[1];
  assert(
    asset?.startsWith(site) && existsSync(dir + asset.slice(site.length)),
    path,
  );
  for (const [, text] of html.matchAll(
    /<script type="application\/ld\+json">([^<]+)<\/script>/g,
  )) {
    assert(JSON.parse(text)["@graph"].length, path);
  }
  if (!path.startsWith("/docs") && !path.startsWith("/changelog")) {
    largest = Math.max(largest, gzipSync(html).length);
    assert(
      html.includes('<script type="application/ld+json"') ||
        ["/packages", "/examples"].includes(path),
      path,
    );
  }
  for (const [, href] of html.matchAll(/<a [^>]*href="([^"]+)"/g)) {
    if (href.startsWith("https://") && !href.startsWith(site + "/"))
      external.add(href.split("#")[0].replaceAll("&amp;", "&"));
    if (href.includes("#")) {
      const link = new URL(href, site + path);
      const target = link.pathname.slice(new URL(site).pathname.replace(/\/$/, "").length);
      if (link.origin === new URL(site).origin && link.hash && pagePaths.has(target)) {
        if (!fragments.has(target)) {
          const page = read(target.replace(/\/$/, "") + "/index.html");
          fragments.set(target, new Set([...page.matchAll(/\sid="([^"]+)"/g)].map((m) => m[1])));
        }
        assert(
          fragments.get(target).has(decodeURIComponent(link.hash.slice(1))),
          path + ": missing fragment " + href,
        );
      }
    }
    if (!href.startsWith("/") || href.startsWith("//")) continue;
    const target = new URL(href, site).pathname.slice(
      new URL(site).pathname.replace(/\/$/, "").length,
    );
    assert(
      existsSync(dir + target) || existsSync(dir + target + ".html"),
      `${path}: missing ${href}`,
    );
  }
}
assert(largest < 60 * 1024, "Marketing HTML exceeds 60 KiB gzip: " + largest);
assert(gzipSync(read("/flight.svg")).length < 12 * 1024);
assert(
  read("/robots.txt").includes(
    channel === "production" ? "Allow: /" : "Disallow: /",
  ),
);
for (const p of packages) {
  assert(paths.includes("/" + p.slug), p.slug);
  const markdown = read("/" + p.slug + ".md");
  assert(
    markdown.includes(p.example.full) && markdown.includes(p.description),
    p.slug,
  );
  assert(read("/llms.txt").includes(p.url + ".md"), p.slug);
  assert(read("/llms-full.txt").includes(p.url), p.slug);
  for (const key of [
    ...p.related,
    ...p.dependencies,
    ...p.example.additionalPackages,
  ])
    assert(
      packages.some((x) => x.slug === key),
      key,
    );
  if (!p.version) assert(!p.coordinate, p.slug);
  if (p.coordinate)
    assert(p.coordinate.endsWith(":" + version) && p.installation, p.slug);
  if (p.independentOfCrowUi)
    assert(!p.example.full.includes("import crow.ui."), p.slug);
}
console.log(
  `Checked ${paths.length} pages and ${packages.length} packages. Largest public page ${largest} bytes gzip. ${external.size} external links.`,
);
if (process.argv.includes("--external")) {
  mkdirSync("../build/site-review", { recursive: true });
  const results = [];
  const queue = [...external];
  await Promise.all(
    Array.from({ length: 4 }, async () => {
      while (queue.length) {
        const url = queue.shift();
        try {
          const get = () => fetch(url, { signal: AbortSignal.timeout(18000) });
          const response = await get().catch(get);
          await response.body?.cancel();
          results.push([url, response.status]);
        } catch (e) {
          results.push([url, e.message]);
        }
      }
    }),
  );
  writeFileSync(
    "../build/site-review/links.json",
    JSON.stringify(results, null, 2),
  );
  const bad = results.filter(([, code]) => !(code >= 200 && code < 400));
  console.log("Unconfirmed", bad);
  if (bad.length) process.exitCode = 1;
}
