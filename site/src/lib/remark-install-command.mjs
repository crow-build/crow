/**
 * Remark plugin that shows this site's install command in the docs' code blocks
 * (see install-command.mjs). Build-time only; kept apart so the landing page's client bundle
 * doesn't pull in the MDX tooling.
 */

import { replaceSource } from "fumadocs-core/mdx-plugins/stringifier";
import { STABLE_INSTALL_COMMAND } from "./install-command.mjs";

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
 * Remark plugin: swaps the stable install command in fenced code blocks for this site's.
 * Runs before `remarkStripHide`, which rebuilds a block's `.md` and search source from the
 * edited value when it changes the block too.
 *
 * @param {{ command: string }} options
 */
export function remarkInstallCommand({ command }) {
  return (tree, file) => {
    if (command === STABLE_INSTALL_COMMAND) return;
    visit(tree, (node) => {
      if (node.type !== "code" || typeof node.value !== "string") return;
      if (!node.value.includes(STABLE_INSTALL_COMMAND)) return;
      node.value = node.value.split(STABLE_INSTALL_COMMAND).join(command);
      // The `.md` pages, llms.txt and the search index copy the authored source, so they need
      // the same edit.
      const info = [node.lang, node.meta].filter(Boolean).join(" ");
      const fence = node.value.includes("```") ? "````" : "```";
      const source = `${fence}${info}\n${node.value}\n${fence}`;
      replaceSource(file, node, source, "markdown");
      replaceSource(file, node, source, "search");
    });
  };
}
