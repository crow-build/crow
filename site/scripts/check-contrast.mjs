#!/usr/bin/env node
/**
 * Computes WCAG 2.1 contrast ratios for every text/UI token pair in Crow's
 * light and dark themes and every token in Crow's custom Shiki themes.
 * Fails with exit code 1 if any text pair is below 4.5:1 or UI pair is below 3.0:1.
 */

import { BRAND, THEME_TOKENS } from "../src/lib/tokens.mjs";
import { crowDarkTheme, crowLightTheme } from "../src/lib/shiki-theme.mjs";

const TEXT_MIN = 4.5;
const UI_MIN = 3.0;

function parseHex(hex) {
  const clean = hex.replace(/^#/, "");
  if (clean.length !== 6) {
    throw new Error(`Expected 6-digit hex color, got: ${hex}`);
  }
  return [
    parseInt(clean.slice(0, 2), 16) / 255,
    parseInt(clean.slice(2, 4), 16) / 255,
    parseInt(clean.slice(4, 6), 16) / 255,
  ];
}

function relativeLuminance(hex) {
  const [r, g, b] = parseHex(hex).map((c) =>
    c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4,
  );
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

function contrastRatio(fg, bg) {
  const l1 = relativeLuminance(fg);
  const l2 = relativeLuminance(bg);
  const lighter = Math.max(l1, l2);
  const darker = Math.min(l1, l2);
  return (lighter + 0.05) / (darker + 0.05);
}

/** @type {Array<{ name: string; fg: string; bg: string; min: number; kind: 'text' | 'ui' }>} */
const checks = [];

function addModeChecks(modeName, t) {
  const surfaces = [
    ["background", t.background],
    ["card", t.card],
    ["popover", t.popover],
    ["muted", t.muted],
    ["secondary", t.secondary],
    ["accent", t.accent],
  ];

  // Primary body text and muted text on every surface
  for (const [surfaceName, bg] of surfaces) {
    checks.push({
      name: `${modeName}: foreground on ${surfaceName}`,
      fg: t.foreground,
      bg,
      min: TEXT_MIN,
      kind: "text",
    });
    checks.push({
      name: `${modeName}: mutedForeground on ${surfaceName}`,
      fg: t.mutedForeground,
      bg,
      min: TEXT_MIN,
      kind: "text",
    });
  }

  // Primary button and ember fill
  checks.push({
    name: `${modeName}: primaryForeground on primary`,
    fg: t.primaryForeground,
    bg: t.primary,
    min: TEXT_MIN,
    kind: "text",
  });
  checks.push({
    name: `${modeName}: primary button against background (UI)`,
    fg: t.primary,
    bg: t.background,
    min: UI_MIN,
    kind: "ui",
  });
  checks.push({
    name: `${modeName}: emberFillForeground on emberFill`,
    fg: t.emberFillForeground,
    bg: t.emberFill,
    min: TEXT_MIN,
    kind: "text",
  });
  checks.push({
    name: `${modeName}: emberFillBorder against background (UI)`,
    fg: t.emberFillBorder,
    bg: t.background,
    min: UI_MIN,
    kind: "ui",
  });

  // Accent links / active text on primary reading surfaces
  for (const [surfaceName, bg] of [
    ["background", t.background],
    ["card", t.card],
    ["muted", t.muted],
    ["codeBg", t.codeBg],
  ]) {
    checks.push({
      name: `${modeName}: accentText on ${surfaceName}`,
      fg: t.accentText,
      bg,
      min: TEXT_MIN,
      kind: "text",
    });
  }

  // UI controls: interactive border and focus ring
  for (const [surfaceName, bg] of [
    ["background", t.background],
    ["card", t.card],
  ]) {
    checks.push({
      name: `${modeName}: borderUi on ${surfaceName} (UI)`,
      fg: t.borderUi,
      bg,
      min: UI_MIN,
      kind: "ui",
    });
    checks.push({
      name: `${modeName}: ring on ${surfaceName} (UI)`,
      fg: t.ring,
      bg,
      min: UI_MIN,
      kind: "ui",
    });
  }

  // Semantic callout colors on background & card
  for (const role of ["info", "success", "warning", "error"]) {
    for (const [surfaceName, bg] of [
      ["background", t.background],
      ["card", t.card],
    ]) {
      checks.push({
        name: `${modeName}: ${role} on ${surfaceName}`,
        fg: t[role],
        bg,
        min: TEXT_MIN,
        kind: "text",
      });
    }
  }
}

addModeChecks("light", THEME_TOKENS.light);
addModeChecks("dark", THEME_TOKENS.dark);

// Shiki theme token checks (every token >= 4.5:1 on codeBg AND background)
function addShikiChecks(theme, surfaces) {
  const fg = theme.colors?.["editor.foreground"];
  if (fg) {
    for (const [surfaceName, bg] of surfaces) {
      checks.push({
        name: `shiki(${theme.name}): editor.foreground on ${surfaceName}`,
        fg,
        bg,
        min: TEXT_MIN,
        kind: "text",
      });
    }
  }
  const lineNum = theme.colors?.["editorLineNumber.foreground"];
  if (lineNum) {
    for (const [surfaceName, bg] of surfaces) {
      checks.push({
        name: `shiki(${theme.name}): editorLineNumber on ${surfaceName}`,
        fg: lineNum,
        bg,
        min: TEXT_MIN,
        kind: "text",
      });
    }
  }
  for (const rule of theme.tokenColors ?? []) {
    const color = rule.settings?.foreground;
    if (!color) continue;
    for (const [surfaceName, bg] of surfaces) {
      checks.push({
        name: `shiki(${theme.name}): ${rule.name} on ${surfaceName}`,
        fg: color,
        bg,
        min: TEXT_MIN,
        kind: "text",
      });
    }
  }
}

addShikiChecks(crowLightTheme, [
  ["codeBg", THEME_TOKENS.light.codeBg],
  ["background", THEME_TOKENS.light.background],
  ["muted", THEME_TOKENS.light.muted],
]);
addShikiChecks(crowDarkTheme, [
  ["codeBg", THEME_TOKENS.dark.codeBg],
  ["background", THEME_TOKENS.dark.background],
  ["muted", THEME_TOKENS.dark.muted],
]);

// Brand invariant checks from SITE.md §5
if (THEME_TOKENS.light.accentText.toUpperCase() === BRAND.ember.toUpperCase()) {
  throw new Error("Light mode accentText must never be raw ember (#FF855F)");
}
if (THEME_TOKENS.light.ring.toUpperCase() === BRAND.ember.toUpperCase()) {
  throw new Error("Light mode focus ring must never be raw ember (#FF855F)");
}
if (THEME_TOKENS.light.borderUi.toUpperCase() === BRAND.ember.toUpperCase()) {
  throw new Error("Light mode UI border must never be raw ember (#FF855F)");
}

const failures = [];
let minText = Infinity;
let minUi = Infinity;

for (const check of checks) {
  const ratio = contrastRatio(check.fg, check.bg);
  if (check.kind === "text") minText = Math.min(minText, ratio);
  if (check.kind === "ui") minUi = Math.min(minUi, ratio);
  if (ratio < check.min) {
    failures.push({ ...check, ratio });
  }
}

if (failures.length > 0) {
  console.error(`[check-contrast] FAILED (${failures.length} of ${checks.length} checks):`);
  for (const f of failures) {
    console.error(
      `  FAIL ${f.name}: ${f.fg} on ${f.bg} = ${f.ratio.toFixed(2)}:1 (min ${f.min.toFixed(1)}:1)`,
    );
  }
  process.exit(1);
}

console.log(
  `[check-contrast] Passed ${checks.length} contrast checks (min text ${minText.toFixed(2)}:1 >= ${TEXT_MIN}:1, min UI ${minUi.toFixed(2)}:1 >= ${UI_MIN}:1).`,
);
