/**
 * Custom Shiki themes for Crow (ink, warm grays, lime).
 * Every token foreground color is verified >= 4.5:1 against its code background
 * by `scripts/check-contrast.mjs` (comments included).
 */

import { THEME_TOKENS } from "./tokens.mjs";

/** @type {import("shiki").ThemeRegistrationRaw} */
export const crowLightTheme = {
  name: "crow-light",
  type: "light",
  colors: {
    "editor.background": THEME_TOKENS.light.codeBg,
    "editor.foreground": "#0B0B0C",
    "editorLineNumber.foreground": "#55544D",
    "editor.selectionBackground": "#C6F43255",
  },
  tokenColors: [
    {
      name: "Default",
      scope: ["source", "variable", "variable.other", "meta.body"],
      settings: { foreground: "#0B0B0C" },
    },
    {
      name: "Comments",
      scope: ["comment", "punctuation.definition.comment"],
      settings: { foreground: "#57564E", fontStyle: "italic" },
    },
    {
      name: "Keywords, storage, annotations",
      scope: [
        "keyword",
        "keyword.control",
        "keyword.operator.word",
        "storage",
        "storage.type",
        "storage.modifier",
        "entity.name.tag",
        "meta.annotation",
        "storage.type.annotation",
        "punctuation.definition.annotation",
      ],
      settings: { foreground: "#4D6A00", fontStyle: "bold" },
    },
    {
      name: "Strings",
      scope: [
        "string",
        "string.quoted",
        "string.template",
        "punctuation.definition.string",
      ],
      settings: { foreground: "#3C5300" },
    },
    {
      name: "Constants and numbers",
      scope: [
        "constant",
        "constant.numeric",
        "constant.language",
        "constant.character",
        "support.constant",
      ],
      settings: { foreground: "#445E00" },
    },
    {
      name: "Functions and methods",
      scope: [
        "entity.name.function",
        "support.function",
        "meta.function-call",
        "variable.function",
      ],
      settings: { foreground: "#283509" },
    },
    {
      name: "Types and classes",
      scope: [
        "entity.name.type",
        "entity.name.class",
        "entity.other.inherited-class",
        "support.type",
        "support.class",
      ],
      settings: { foreground: "#17171A", fontStyle: "bold" },
    },
    {
      name: "Parameters and properties",
      scope: [
        "variable.parameter",
        "variable.other.property",
        "meta.object-literal.key",
        "entity.other.attribute-name",
        "support.type.property-name",
      ],
      settings: { foreground: "#2E2E2A" },
    },
    {
      name: "Operators and punctuation",
      scope: ["keyword.operator", "punctuation", "meta.brace"],
      settings: { foreground: "#494841" },
    },
    {
      name: "Inserted / Deleted",
      scope: ["markup.inserted", "diff.inserted"],
      settings: { foreground: "#3C5300" },
    },
    {
      name: "Deleted / Invalid",
      scope: ["markup.deleted", "diff.deleted", "invalid"],
      settings: { foreground: "#9E2A1C" },
    },
  ],
};

/** @type {import("shiki").ThemeRegistrationRaw} */
export const crowDarkTheme = {
  name: "crow-dark",
  type: "dark",
  colors: {
    "editor.background": THEME_TOKENS.dark.codeBg,
    "editor.foreground": "#FAFAF7",
    "editorLineNumber.foreground": "#9E9D94",
    "editor.selectionBackground": "#C6F43233",
  },
  tokenColors: [
    {
      name: "Default",
      scope: ["source", "variable", "variable.other", "meta.body"],
      settings: { foreground: "#FAFAF7" },
    },
    {
      name: "Comments",
      scope: ["comment", "punctuation.definition.comment"],
      settings: { foreground: "#9E9D94", fontStyle: "italic" },
    },
    {
      name: "Keywords, storage, annotations",
      scope: [
        "keyword",
        "keyword.control",
        "keyword.operator.word",
        "storage",
        "storage.type",
        "storage.modifier",
        "entity.name.tag",
        "meta.annotation",
        "storage.type.annotation",
        "punctuation.definition.annotation",
      ],
      settings: { foreground: "#C6F432", fontStyle: "bold" },
    },
    {
      name: "Strings",
      scope: [
        "string",
        "string.quoted",
        "string.template",
        "punctuation.definition.string",
      ],
      settings: { foreground: "#DCF77E" },
    },
    {
      name: "Constants and numbers",
      scope: [
        "constant",
        "constant.numeric",
        "constant.language",
        "constant.character",
        "support.constant",
      ],
      settings: { foreground: "#C6F432" },
    },
    {
      name: "Functions and methods",
      scope: [
        "entity.name.function",
        "support.function",
        "meta.function-call",
        "variable.function",
      ],
      settings: { foreground: "#D6E3AD" },
    },
    {
      name: "Types and classes",
      scope: [
        "entity.name.type",
        "entity.name.class",
        "entity.other.inherited-class",
        "support.type",
        "support.class",
      ],
      settings: { foreground: "#F2F1EA", fontStyle: "bold" },
    },
    {
      name: "Parameters and properties",
      scope: [
        "variable.parameter",
        "variable.other.property",
        "meta.object-literal.key",
        "entity.other.attribute-name",
        "support.type.property-name",
      ],
      settings: { foreground: "#D6D5CC" },
    },
    {
      name: "Operators and punctuation",
      scope: ["keyword.operator", "punctuation", "meta.brace"],
      settings: { foreground: "#B8B7AE" },
    },
    {
      name: "Inserted",
      scope: ["markup.inserted", "diff.inserted"],
      settings: { foreground: "#C6F432" },
    },
    {
      name: "Deleted / Invalid",
      scope: ["markup.deleted", "diff.deleted", "invalid"],
      settings: { foreground: "#F27466" },
    },
  ],
};

export const CROW_SHIKI_THEMES = {
  light: crowLightTheme,
  dark: crowDarkTheme,
};
