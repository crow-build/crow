/**
 * Remark plugin that strips `// hide` lines from fenced code blocks before rendering
 * and before `remarkLLMs` produces processed Markdown.
 *
 * The Gradle snippet verification task compiles the full block (including `// hide`
 * lines for imports/scaffolding), while the site strips them from rendered output.
 */

import { replaceSource } from "fumadocs-core/mdx-plugins/stringifier";

const HIDE_LINE_RE = /(?:^|\s)\/\/\s*hide\s*$/;
const SNIPPET_META_TOKEN_RE = /\b(?:no-compile|expect-error=[A-Za-z0-9_-]+)\b/g;

/**
 * Strips lines ending with `// hide` and trims leading/trailing empty lines
 * left behind by hidden header/footer scaffolding.
 *
 * @param {string} code
 * @returns {string}
 */
export function stripHiddenLines(code) {
  const lines = code.split(/\r?\n/);
  let hadHidden = false;
  const kept = [];
  for (const line of lines) {
    if (HIDE_LINE_RE.test(line)) {
      hadHidden = true;
      continue;
    }
    kept.push(line);
  }
  if (!hadHidden) return code;
  while (kept.length > 0 && kept[0].trim() === "") kept.shift();
  while (kept.length > 0 && kept[kept.length - 1].trim() === "") kept.pop();
  return kept.join("\n");
}

/**
 * Keeps every line of [code] but drops the `// hide` markers, for readers (agents) that need the
 * complete, compilable snippet.
 *
 * @param {string} code
 * @returns {string}
 */
export function unmarkHiddenLines(code) {
  return code
    .split(/\r?\n/)
    .map((line) => (HIDE_LINE_RE.test(line) ? line.replace(HIDE_LINE_RE, "").trimEnd() : line))
    .join("\n");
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

export function remarkStripHide() {
  return (tree, file) => {
    visit(tree, (node) => {
      if (node.type !== "code" || typeof node.value !== "string") return;
      const value = stripHiddenLines(node.value);
      let meta = node.meta;
      if (typeof meta === "string" && meta.length > 0) {
        const cleaned = meta
          .replace(SNIPPET_META_TOKEN_RE, "")
          .replace(/\s+/g, " ")
          .trim();
        meta = cleaned.length > 0 ? cleaned : null;
      }
      if (value === node.value && meta === node.meta) return;
      const original = node.value;
      node.value = value;
      node.meta = meta;
      // The `.md` pages, llms.txt and the search index are copied from the authored source, not
      // from the tree, so they need their own edit. Agents get the complete code (imports make it
      // compile) without the `// hide` markers; search gets what the page shows.
      const info = [node.lang, meta].filter(Boolean).join(" ");
      const fenced = (code) => {
        const fence = code.includes("```") ? "````" : "```";
        return `${fence}${info}\n${code}\n${fence}`;
      };
      replaceSource(file, node, fenced(unmarkHiddenLines(original)), "markdown");
      replaceSource(file, node, fenced(value), "search");
    });
  };
}
