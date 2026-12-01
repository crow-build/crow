/**
 * Single source of truth for Crow's visual system tokens (SITE.md §5).
 * Consumed by `scripts/check-contrast.mjs` and mirrored in `src/app.css`
 * and `docs/dokka/crow-dokka.css`.
 */

export const BRAND = {
  ink: "#0B0B0C",
  paper: "#FAFAF7",
  lime: "#C6F432",
  limeOnPaper: "#4D6A00",
};

export const THEME_TOKENS = {
  light: {
    background: "#FAFAF7",
    card: "#F3F2EC",
    popover: "#FAFAF7",
    muted: "#F0EFE8",
    secondary: "#ECEAE2",
    accent: "#E5E3D9",
    codeBg: "#F3F2EC",

    foreground: "#0B0B0C",
    cardForeground: "#0B0B0C",
    popoverForeground: "#0B0B0C",
    mutedForeground: "#55544D",
    secondaryForeground: "#0B0B0C",
    accentForeground: "#0B0B0C",

    primary: "#0B0B0C",
    primaryForeground: "#FAFAF7",

    accentText: "#4D6A00",
    limeFill: "#C6F432",
    limeFillForeground: "#0B0B0C",
    limeFillBorder: "#0B0B0C",

    border: "#D8D6CC",
    borderUi: "#858379",
    ring: "#4D6A00",

    info: "#4D6A00",
    success: "#4D6A00",
    warning: "#7A4F00",
    error: "#9E2A1C",
  },
  dark: {
    background: "#0B0B0C",
    card: "#141416",
    popover: "#18181B",
    muted: "#1A1A1D",
    secondary: "#1F1F23",
    accent: "#27272B",
    codeBg: "#141416",

    foreground: "#FAFAF7",
    cardForeground: "#FAFAF7",
    popoverForeground: "#FAFAF7",
    mutedForeground: "#A8A79E",
    secondaryForeground: "#FAFAF7",
    accentForeground: "#FAFAF7",

    primary: "#C6F432",
    primaryForeground: "#0B0B0C",

    accentText: "#C6F432",
    limeFill: "#C6F432",
    limeFillForeground: "#0B0B0C",
    limeFillBorder: "#C6F432",

    border: "#2A2A2F",
    borderUi: "#706F68",
    ring: "#C6F432",

    info: "#C6F432",
    success: "#C6F432",
    warning: "#E3B341",
    error: "#F27466",
  },
};
