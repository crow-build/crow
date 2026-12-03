import fs from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { defineConfig, type Plugin } from "vite";
import tailwindcss from "@tailwindcss/vite";
import press from "fumapress/vite";
import { fumadocsMdx } from "fumadocs-mdx/vite";
import { remarkBlockId } from "fumadocs-core/mdx-plugins/remark-block-id";
import { CROW_SHIKI_THEMES } from "./src/lib/shiki-theme.mjs";
import { remarkStripHide } from "./src/lib/remark-strip-hide.mjs";
import { installCommandFor } from "./src/lib/install-command.mjs";
import { remarkInstallCommand } from "./src/lib/remark-install-command.mjs";

const require = createRequire(import.meta.url);
// Upstream incompatibility: `@fumapress/ai` -> `ai` -> `@ai-sdk/gateway` imports
// `@vercel/oidc`, whose default entry uses CJS `require("path")` / `require("fs")`.
// Fumapress sets Rolldown `platform: "neutral"` for `waku/adapters/cloudflare`,
// which fails at module load during SSG and on Workers. Point `@vercel/oidc` at
// its own non-Node entry (Vercel AI Gateway is unused; Ask AI uses OpenRouter).
const vercelOidcBrowserEntry = path.join(
  path.dirname(require.resolve("@vercel/oidc")),
  "index-browser.js",
);

// scripts/prepare.mjs stamps the build before every dev run and build.
const buildInfo = JSON.parse(
  fs.readFileSync(path.join(import.meta.dirname, "src", "generated", "build-info.json"), "utf8"),
);

const rawBase = (process.env.SITE_BASE || "").trim();
const basePath =
  rawBase === "" || rawBase === "/"
    ? "/"
    : `/${rawBase.replace(/^\/+|\/+$/g, "")}/`;

// In `fumapress dev`, rewrite `/api` and `/api/` to the static Dokka index in `public/api/`.
const apiDevRewrite: Plugin = {
  name: "crow:api-dev-rewrite",
  configureServer(server) {
    const apiBase = `${basePath}api`;
    server.middlewares.use((req, _res, next) => {
      if (req.url === apiBase || req.url === `${apiBase}/`) {
        req.url = `${apiBase}/index.html`;
      }
      next();
    });
  },
};

export default defineConfig({
  resolve: {
    alias: {
      "@vercel/oidc": vercelOidcBrowserEntry,
    },
  },
  plugins: [
    apiDevRewrite,
    press({
      adapter: "waku/adapters/cloudflare",
      basePath,
      components: "./src/components/mdx.tsx",
    }),
    fumadocsMdx({
      globalOptions: {
        mdxOptions: {
          remarkPlugins: [
            [remarkInstallCommand, { command: installCommandFor(buildInfo) }],
            remarkStripHide,
            [remarkBlockId, { addDataAttribute: "feedback" }],
          ],
          rehypeCodeOptions: {
            themes: CROW_SHIKI_THEMES,
          },
        },
      },
    }),
    tailwindcss(),
  ],
});
