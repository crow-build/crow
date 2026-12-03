/**
 * Remark plugin that adapts the docs' code blocks to the site they're built for. The docs are
 * written for the stable release; on rc.crow.build they must work for the release candidate:
 * its install command, its version, and Crow's own repository (rc libraries are published to
 * https://maven.crow.build, not Maven Central). Build-time only; kept apart from
 * install-command.mjs so the landing page's client bundle doesn't pull in the MDX tooling.
 */

import { replaceSource } from "fumadocs-core/mdx-plugins/stringifier";
import { RC_REPOSITORY, STABLE_INSTALL_COMMAND, installCommandFor } from "./install-command.mjs";

/**
 * The edits for one site, or none when its code blocks need no change.
 *
 * @param {{ channel: string, version: string, baseVersion: string }} info the build stamp
 * @returns {((code: string) => string) | null}
 */
export function snippetRewriterFor(info) {
  if (info.channel !== "rc" || !/-rc\.\d+$/.test(info.version)) return null;
  const base = info.baseVersion.replace(/\./g, "\\.");
  const rc = info.version;
  const installCommand = installCommandFor(info);
  return (code) =>
    code
      .split(STABLE_INSTALL_COMMAND)
      .join(installCommand)
      // id("build.crow.app") version "0.1.1", build.crow:crow-bom:0.1.1, "crow": "0.1.1",
      // { "version": "0.1.1", ... }: the same places release preflight checks.
      .replace(new RegExp(`(version\\s+"|build\\.crow:[a-z0-9-]+:|"crow":\\s*"|"version":\\s*")${base}(?![\\w.-])`, "g"), `$1${rc}`)
      // Gradle repositories blocks also need Crow's own repository.
      .replace(/^(\s*)mavenCentral\(\)$/gm, `$1mavenCentral()\n$1maven("${RC_REPOSITORY}")`);
}

function visit(node, fn) {
  if (!node || typeof node !== "object") return;
  fn(node);
  if (Array.isArray(node.children)) {
    for (const child of node.children) {
      visit(child, fn);
    }
  }
}

/**
 * Runs before `remarkStripHide`, which rebuilds a block's `.md` and search source from the
 * edited value when it changes the block too.
 *
 * @param {{ rewrite: ((code: string) => string) | null }} options
 */
export function remarkChannelSnippets({ rewrite }) {
  return (tree, file) => {
    if (!rewrite) return;
    visit(tree, (node) => {
      if (node.type !== "code" || typeof node.value !== "string") return;
      const value = rewrite(node.value);
      if (value === node.value) return;
      node.value = value;
      // The `.md` pages, llms.txt and the search index copy the authored source, so they need
      // the same edit.
      const info = [node.lang, node.meta].filter(Boolean).join(" ");
      const fence = value.includes("```") ? "````" : "```";
      const source = `${fence}${info}\n${value}\n${fence}`;
      replaceSource(file, node, source, "markdown");
      replaceSource(file, node, source, "search");
    });
  };
}
