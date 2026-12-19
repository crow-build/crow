import fs from "node:fs";
import path from "node:path";
import {
  createPress,
  recommendedPreset,
  selectTreeRoot,
  type HeadTag,
  type Plugin,
} from "fumapress";
import { linkValidationPlugin } from "fumapress/plugins/link-validation";
import { metaSchema, pageSchema } from "fumapress/schema";
import type { LoaderPlugin } from "fumadocs-core/source";
import { lucideIconsPlugin } from "fumadocs-core/source/plugins/lucide-icons";
import { defineDocs } from "fumadocs-mdx/macro";
import { OpenIn } from "./src/components/open-in";
import ProductPage from "./src/components/product-page";
import { changelogPlugin } from "@fumapress/tegami";
import {
  changelogMetaSchema,
  changelogPageSchema,
} from "@fumapress/tegami/schema";
import { crowAiPlugin } from "./src/lib/ai";
import { crowFeedbackPlugin } from "./src/lib/feedback";
// Written by scripts/prepare.mjs before every dev run and build.
import buildInfo from "./src/generated/build-info.json";

import products from "./src/generated/packages.json";

export const SITE_TAGLINE = "Crow — Native Android app framework for Kotlin";
export const SITE_DESCRIPTION =
  "Build native Android apps with Kotlin signals, unstyled UI controls, typed navigation and state-preserving hot reload. Explore Crow’s standalone JVM libraries.";

const docs = defineDocs({
  dir: "content/docs",
  docs: {
    async: true,
    schema: pageSchema,
    postprocess: {
      includeProcessedMarkdown: true,
    },
  },
  meta: {
    schema: metaSchema,
  },
});

const changelog = defineDocs({
  dir: "content/changelog",
  docs: {
    async: true,
    schema: changelogPageSchema,
    postprocess: {
      includeProcessedMarkdown: true,
    },
  },
  meta: {
    schema: changelogMetaSchema,
  },
});

const siteOrigin = (process.env.SITE_URL || "https://crow.build")
  .trim()
  .replace(/\/+$/, "");
const rawBase = (process.env.SITE_BASE || "").trim();
const basePrefix =
  rawBase === "" || rawBase === "/"
    ? ""
    : `/${rawBase.replace(/^\/+|\/+$/g, "")}`;
const baseUrl = siteOrigin ? `${siteOrigin}${basePrefix}` : undefined;
// Each channel has its own crow and label (scripts/prepare.mjs decides the channel), so nobody
// mistakes a pre-release site for the released docs: crow.build shows the black crow and the
// released version; rc.crow.build the blue crow, an "rc" pill and the rc's version;
// preview.crow.build the amber crow, a "preview" pill and the commit of main.
const channel = buildInfo.channel as "production" | "rc" | "preview";
const marks = channel === "production" ? "crow" : `crow-${channel}`;
const brand = {
  favicon:
    channel === "production" ? "/favicon.svg" : `/favicon-${channel}.svg`,
  icon32: `/${marks}-icon-32.png`,
  icon180: `/${marks}-icon-180.png`,
  light: `/${marks}.svg`,
  dark: `/${marks}-dark.svg`,
};
const channelPill = {
  production: null,
  rc: {
    text: "rc",
    className:
      "bg-[#1A46A3]/10 text-[#1A46A3] dark:bg-[#9BBCF7]/15 dark:text-[#9BBCF7]",
  },
  preview: {
    text: "preview",
    className:
      "bg-[#D27A00]/12 text-[#8A4B00] dark:bg-[#FFC25C]/15 dark:text-[#FFC25C]",
  },
}[channel];
// A build with no release version (a push to main) shows its commit: main is past every version.
const buildLabel =
  buildInfo.version === "main" && buildInfo.commit
    ? buildInfo.commit
    : buildInfo.version;
// rc and preview builds say so above every page, with a way back to the released docs
// (the usual "unreleased docs" banner). It stays put: a dismissed warning is no warning.
const unreleasedBanner =
  channel === "production"
    ? null
    : {
        text:
          channel === "rc"
            ? `Release candidate ${buildInfo.version} docs.`
            : "Unreleased docs from main.",
        className:
          channel === "rc"
            ? "bg-[#1A46A3]/10 text-[#123172] dark:bg-[#9BBCF7]/12 dark:text-[#C9DBFB]"
            : "bg-[#D27A00]/12 text-[#5C3200] dark:bg-[#FFC25C]/12 dark:text-[#FFDCA0]",
      };

const buildTitle = buildInfo.commitFull
  ? `Crow ${buildInfo.version}, built from commit ${buildInfo.commitFull}`
  : undefined;

// Only crow.build is for search engines; rc, preview and local builds must not be indexed
// as a duplicate of the docs.
const indexable = siteOrigin === "https://crow.build";

function staticPublicExists(pathname: string): boolean {
  const rel = pathname.replace(/^\/+/, "");
  if (!rel || rel.includes("..")) return false;
  const publicDir = path.resolve(process.cwd(), "public");
  const exact = path.join(publicDir, rel);
  if (fs.existsSync(exact) && fs.statSync(exact).isFile()) return true;
  const indexHtml = path.join(publicDir, rel, "index.html");
  return fs.existsSync(indexHtml) && fs.statSync(indexHtml).isFile();
}

// Mark static `/api/` sidebar links as external document loads so Waku's client router
// never intercepts navigation to the Dokka static HTML output.
const staticApiLinkPlugin: LoaderPlugin = {
  name: "crow:static-api-link",
  transformPageTree: {
    file(node) {
      if (
        node.url === "/api" ||
        node.url === "/api/" ||
        node.url.startsWith("/api/")
      ) {
        node.url = `${basePrefix}${node.url}`;
        node.external = true;
      }
      return node;
    },
  },
};

// Work around upstream fumapress 2.0.3 / @fumapress/core 0.2.0 bug:
// linkValidationPlugin() fetches unprefixed `link.href` against Waku's router,
// which 404s every internal link when `press({ basePath })` is not "/", and does
// not resolve static assets under `public/` (such as Dokka's `/api/`).
const baseAwareLinkValidation: Plugin = (() => {
  const inner = linkValidationPlugin();
  return {
    name: "crow:link-validation",
    build(output) {
      return inner.build?.call(this, {
        ...output,
        fetch: (request) => {
          const url = new URL(request.url);
          if (url.origin === "http://localhost") {
            const unprefixed =
              basePrefix && url.pathname.startsWith(basePrefix)
                ? url.pathname.slice(basePrefix.length) || "/"
                : url.pathname;
            if (staticPublicExists(unprefixed)) {
              return Promise.resolve(new Response(null, { status: 200 }));
            }
            url.pathname = this.withBase(url.pathname);
          }
          return output.fetch(new Request(url, request));
        },
      });
    },
  };
})();

export const app = createPress(
  {
    docs: docs.toFumadocsSource({ baseDir: "docs" }),
    changelog: changelog.toFumadocsSource({ baseDir: "changelog" }),
  },
  {
    loaderPlugins: [lucideIconsPlugin(), staticApiLinkPlugin],
  },
).plugins(
  {
    name: "crow:products",
    waku: {
      // Registered here, not as src/pages/[slug].tsx: after the build Waku empties the modules of
      // static pages, and Fumapress 2.0 reads `staticPaths` from that module when the Worker
      // starts. Without it every request outside the static files fails with a 500 (Ask AI,
      // feedback, search, 404s). scripts/check-worker.mjs guards this.
      createPages({ createPage }) {
        createPage({
          path: "/(fs)/[slug]",
          render: "static",
          staticPaths: products.map((p) => p.slug),
          component: ProductPage,
        });
      },
    },
    transformPage(_, { path }) {
      const product = products.find((p) => "/" + p.slug === path);
      if (product)
        return {
          title: product.title + " · Crow " + product.name,
          description: product.description,
        };
    },
  },
  baseAwareLinkValidation,
  crowAiPlugin,
  crowFeedbackPlugin,
  changelogPlugin({ source: "changelog" }),
);

export default app.config({
  preset: recommendedPreset({
    image: false,
    ogImage: false,

    ...(indexable
      ? {}
      : { robots: { rules: [{ userAgent: "*", disallow: "/" }] } }),
  }),
  site: {
    name: "Crow",
    ...(baseUrl ? { baseUrl } : {}),
  },
  head({ page, route, path }): HeadTag[] | undefined {
    const ogImageUrl = baseUrl ? `${baseUrl}/og.png` : this.withBase("/og.png");

    if (!page && !route) {
      const baseTags: HeadTag[] = [
        {
          tag: "meta",
          attrs: {
            name: "description",
            content: SITE_DESCRIPTION,
          },
        },
        {
          tag: "meta",
          attrs: {
            property: "og:site_name",
            content: "Crow",
          },
        },
        {
          tag: "meta",
          attrs: {
            property: "og:type",
            content: "website",
          },
        },
        {
          tag: "meta",
          attrs: {
            property: "og:image",
            content: ogImageUrl,
          },
        },
        {
          tag: "meta",
          attrs: {
            property: "og:image:width",
            content: "1200",
          },
        },
        {
          tag: "meta",
          attrs: {
            property: "og:image:height",
            content: "630",
          },
        },
        {
          tag: "meta",
          attrs: {
            property: "og:image:alt",
            content: `Crow — ${SITE_TAGLINE}`,
          },
        },
        {
          tag: "meta",
          attrs: {
            name: "twitter:card",
            content: "summary_large_image",
          },
        },
        {
          tag: "meta",
          attrs: {
            name: "twitter:image",
            content: ogImageUrl,
          },
        },
        {
          tag: "link",
          attrs: {
            rel: "icon",
            href: this.withBase(brand.favicon),
            sizes: "any",
            type: "image/svg+xml",
          },
        },
        {
          tag: "link",
          attrs: {
            rel: "icon",
            href: this.withBase(brand.icon32),
            sizes: "32x32",
            type: "image/png",
          },
        },
        {
          tag: "link",
          attrs: {
            rel: "apple-touch-icon",
            href: this.withBase(brand.icon180),
            sizes: "180x180",
            type: "image/png",
          },
        },
      ];
      return baseTags;
    }

    const product = products.find((p) => "/" + p.slug === path);
    const title =
      path === "/changelog"
        ? "Crow release notes and API changes"
        : product
          ? product.title + " · Crow " + product.name
          : page?.data.title
            ? page.data.title + " · Crow"
            : route?.data?.title || SITE_TAGLINE;
    const description =
      path === "/changelog"
        ? "Track Crow releases, Kotlin compatibility changes, fixes and upgrade instructions for apps and development tools."
        : product?.description ||
          page?.data.description ||
          route?.data?.description ||
          SITE_DESCRIPTION;
    const image = product
      ? baseUrl + "/social/" + product.slug + ".png"
      : ogImageUrl;
    const url = baseUrl + (page?.url || path || "/");
    const graph: object[] = [];
    if (path === "/") {
      graph.push(
        {
          "@type": "Organization",
          name: "Crow",
          url,
          logo: baseUrl + "/crow-icon-512.png",
          sameAs: "https://github.com/crow-build",
        },
        { "@type": "WebSite", name: "Crow", url, description },
      );
    } else if (product) {
      graph.push(
        {
          "@type": "SoftwareSourceCode",
          name: "Crow " + product.name,
          url,
          description,
          codeRepository: product.source,
          programmingLanguage: product.slug === "cli" ? "Rust" : "Kotlin",
          license: "https://www.apache.org/licenses/LICENSE-2.0",
          runtimePlatform: product.platform,
        },
        {
          "@type": "BreadcrumbList",
          itemListElement: [
            ["Crow", baseUrl + "/"],
            ["Packages", baseUrl + "/packages"],
            [product.name, url],
          ].map(([name, item], i) => ({
            "@type": "ListItem",
            name,
            item,
            position: i + 1,
          })),
        },
      );
    } else if (
      page?.url.startsWith("/docs") ||
      path === "/jetpack-compose-alternative"
    ) {
      graph.push({
        "@type": "TechArticle",
        headline: title,
        description,
        url,
        inLanguage: "en",
      });
    }
    const tags: HeadTag[] = [
      { tag: "title", children: title },
      { tag: "meta", attrs: { name: "description", content: description } },
      { tag: "meta", attrs: { property: "og:title", content: title } },
      {
        tag: "meta",
        attrs: { property: "og:description", content: description },
      },
      { tag: "meta", attrs: { property: "og:image", content: image } },
      { tag: "meta", attrs: { property: "og:image:alt", content: title } },
      { tag: "meta", attrs: { name: "twitter:image", content: image } },
      { tag: "meta", attrs: { name: "twitter:title", content: title } },
      {
        tag: "meta",
        attrs: { name: "twitter:description", content: description },
      },
    ];
    if (product)
      tags.push({
        tag: "link",
        attrs: {
          rel: "alternate",
          type: "text/markdown",
          href: this.withBase("/" + product.slug + ".md"),
        },
      });
    if (!indexable)
      tags.push({ tag: "meta", attrs: { name: "robots", content: "noindex" } });
    if (graph.length)
      tags.push({
        tag: "script",
        attrs: { type: "application/ld+json" },
        children: JSON.stringify({
          "@context": "https://schema.org",
          "@graph": graph,
        }).replaceAll("<", "\\u003c"),
      });
    return tags;
  },
  ui: {
    providerProps: {
      theme: {
        defaultTheme: "system",
        enableSystem: true,
      },
    },
    renderRoot({ lang, head, children }) {
      return (
        <html lang={lang ?? "en"} suppressHydrationWarning>
          <head>{head}</head>
          <body className="flex min-h-screen flex-col bg-fd-background text-fd-foreground antialiased">
            {unreleasedBanner ? (
              <>
                <style>{":root { --fd-banner-height: 2.25rem; }"}</style>
                <div
                  className={`sticky top-0 z-40 flex h-9 items-center justify-center gap-1.5 whitespace-nowrap px-4 text-center text-[13px] font-medium ${unreleasedBanner.className}`}
                >
                  <span>{unreleasedBanner.text}</span>
                  <a
                    href="https://crow.build"
                    className="underline underline-offset-2"
                  >
                    Stable docs →
                  </a>
                </div>
              </>
            ) : null}
            {children}
          </body>
        </html>
      );
    },
    layoutProps() {
      return {
        nav: {
          title: (
            <span className="inline-flex items-center gap-2.5 font-semibold tracking-tight text-fd-foreground">
              <img
                src={this.withBase(brand.light)}
                alt="Crow"
                width={26}
                height={26}
                className="size-[26px] object-contain dark:hidden"
              />
              <img
                src={this.withBase(brand.dark)}
                alt="Crow"
                width={26}
                height={26}
                className="hidden size-[26px] object-contain dark:block"
              />
              <span className="text-[15px] tracking-[-0.02em]">Crow</span>
              {channelPill ? (
                <span
                  className={`whitespace-nowrap rounded-full px-2 py-0.5 text-[11px] font-medium tracking-normal ${channelPill.className}`}
                >
                  {channelPill.text}
                </span>
              ) : null}
              <span
                className={`whitespace-nowrap font-mono text-[11px] font-normal tracking-normal text-fd-muted-foreground${channelPill ? " max-sm:hidden" : ""}`}
                title={buildTitle}
              >
                {buildLabel}
              </span>
            </span>
          ),
          url: "/",
        },
        githubUrl: "https://github.com/crow-build/crow",
        links: [
          {
            text: "Docs",
            url: "/docs",
            active: "nested-url" as const,
          },
          {
            text: "Packages",
            url: "/packages",
            external: true,
          },
          {
            text: "For AI",
            url: "/docs/tools/ai-agents",
            active: "url" as const,
          },
          {
            text: "Benchmarks",
            url: "/docs/reference/benchmarks",
            active: "url" as const,
          },
          {
            text: "Changelog",
            url: "/changelog",
            active: "nested-url" as const,
          },
          {
            text: "API",
            url: `${this.withBase("/api")}/`,
            external: true,
          },
        ],
      };
    },
    renderPage(props) {
      // Our own "Open" menu (no Scira; adds Antigravity and T3 Code): see src/components/open-in.tsx.
      const viewOptions = props.slots["core:view-options"];
      if (viewOptions && "pageData" in props) {
        viewOptions.element = (
          <OpenIn
            key={`${props.pageData.markdownUrl ?? ""} crow:open-in`}
            markdownUrl={props.pageData.markdownUrl}
          />
        );
      }
      if (props.type === "docs") {
        return props.renderDefault({
          layoutProps: {
            tree: selectTreeRoot(props.layoutProps.tree, "docs"),
          },
        });
      }
      return props.renderDefault();
    },
  },
});
