/**
 * Single source of truth for Crow's visual system tokens (docs/brand/README.md).
 * Consumed by `scripts/check-contrast.mjs` and mirrored in `src/app.css`
 * and `site/dokka/crow-dokka.css`.
 */

export const BRAND = {
  ink: "#171815",
  paper: "#FAF8F2",
  ember: "#FF855F",
  emberOnPaper: "#A93312",
};

export const THEME_TOKENS = {
  light: {
    background: "#FAF8F2",
    card: "#F2EFE7",
    popover: "#FAF8F2",
    muted: "#F0EFE8",
    secondary: "#ECEAE2",
    accent: "#E5E3D9",
    codeBg: "#F2EFE7",

    foreground: "#171815",
    cardForeground: "#171815",
    popoverForeground: "#171815",
    mutedForeground: "#55544D",
    secondaryForeground: "#171815",
    accentForeground: "#171815",

    primary: "#171815",
    primaryForeground: "#FAF8F2",

    accentText: "#A93312",
    emberFill: "#FF855F",
    emberFillForeground: "#171815",
    emberFillBorder: "#171815",

    border: "#D8D6CC",
    borderUi: "#858379",
    ring: "#A93312",

    info: "#A93312",
    success: "#A93312",
    warning: "#7A4F00",
    error: "#9E2A1C",
  },
  dark: {
    background: "#171815",
    card: "#1F201E",
    popover: "#242522",
    muted: "#282925",
    secondary: "#292A28",
    accent: "#33342F",
    codeBg: "#1F201E",

    foreground: "#FAF8F2",
    cardForeground: "#FAF8F2",
    popoverForeground: "#FAF8F2",
    mutedForeground: "#BEBBB3",
    secondaryForeground: "#FAF8F2",
    accentForeground: "#FAF8F2",

    primary: "#FF855F",
    primaryForeground: "#171815",

    accentText: "#FF855F",
    emberFill: "#FF855F",
    emberFillForeground: "#171815",
    emberFillBorder: "#FF855F",

    border: "#3D3D39",
    borderUi: "#84847D",
    ring: "#FF855F",

    info: "#FF855F",
    success: "#FF855F",
    warning: "#E3B341",
    error: "#F27466",
  },
};
