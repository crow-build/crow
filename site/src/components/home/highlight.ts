import { createHighlighter, type Highlighter } from "shiki";
import { CROW_SHIKI_THEMES } from "@/lib/shiki-theme.mjs";

let highlighterPromise: Promise<Highlighter> | null = null;

function getHighlighter(): Promise<Highlighter> {
  if (!highlighterPromise) {
    highlighterPromise = createHighlighter({
      themes: [CROW_SHIKI_THEMES.light, CROW_SHIKI_THEMES.dark],
      langs: ["kotlin"],
    });
  }
  return highlighterPromise;
}

/**
 * Highlights a Kotlin block at static build time using Crow's verified light/dark
 * Shiki themes (`--shiki-light` / `--shiki-dark` CSS variables).
 */
export async function highlightKotlinHtml(code: string): Promise<string> {
  const highlighter = await getHighlighter();
  return highlighter.codeToHtml(code, {
    lang: "kotlin",
    themes: {
      light: CROW_SHIKI_THEMES.light.name,
      dark: CROW_SHIKI_THEMES.dark.name,
    },
    defaultColor: false,
  });
}

/**
 * Highlights each line of a Kotlin snippet independently while preserving
 * multi-line tokenization state, returning one inner HTML string per line.
 */
export async function highlightKotlinLines(code: string): Promise<string[]> {
  const html = await highlightKotlinHtml(code);
  const matches = [...html.matchAll(/<span class="line">([\s\S]*?)<\/span>(?=\n|<\/code>)/g)];
  if (matches.length > 0) {
    return matches.map((m) => m[1] || "&nbsp;");
  }
  return code.split("\n").map((line) => escapeHtml(line) || "&nbsp;");
}

function escapeHtml(text: string): string {
  return text
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;");
}
