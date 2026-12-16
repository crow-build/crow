#!/usr/bin/env node
/**
 * Generates `site/content/docs/reference/crow-jsonc.mdx` directly from
 * `site/public/schemas/crow.v1.schema.json` (exported by `CrowManifestSchema`).
 *
 * Usage:
 *   node scripts/generate-crow-jsonc.mjs          # write the generated MDX page
 *   node scripts/generate-crow-jsonc.mjs --check  # exit 1 if the page disagrees with the schema
 */

import fs from "node:fs";
import path from "node:path";

const SITE_DIR = path.resolve(import.meta.dirname, "..");
const SCHEMA_PATH = path.join(SITE_DIR, "public", "schemas", "crow.v1.schema.json");
const OUT_PATH = path.join(SITE_DIR, "content", "docs", "reference", "crow-jsonc.mdx");
// The example pins the version being released (release preflight checks the docs show it).
const CROW_VERSION = /^crow\.version=(.+)$/m
  .exec(fs.readFileSync(path.join(SITE_DIR, "..", "gradle.properties"), "utf8"))?.[1]
  ?.trim();
if (!CROW_VERSION) throw new Error("gradle.properties has no crow.version");

function escapeTableCell(text) {
  return String(text)
    // Example deep links in the schema describe syntax, not websites to visit.
    .replace(/https?:\/\/example\.com[\w./-]*/g, escapeCodeSpan)
    .replace(/\|/g, "\\|")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/\{/g, "\\{")
    .replace(/\}/g, "\\}")
    .replace(/\r?\n/g, " ");
}

function escapeCodeSpan(text) {
  const s = String(text);
  if (s.includes("`")) {
    return `\`\` ${s} \`\``;
  }
  return `\`${s}\``;
}

/**
 * Unwraps a nullable `anyOf: [T, { type: "null" }]` into `{ inner, nullable }`.
 */
function unwrapNullable(node) {
  if (!node || !Array.isArray(node.anyOf)) {
    return { inner: node, nullable: false };
  }
  const nonNull = node.anyOf.filter((v) => v.type !== "null");
  const hasNull = nonNull.length < node.anyOf.length;
  if (hasNull && nonNull.length === 1) {
    return { inner: nonNull[0], nullable: true };
  }
  return { inner: node, nullable: false };
}

function describeTypeRaw(node) {
  if (!node) return "any";
  const { inner, nullable } = unwrapNullable(node);
  const suffix = nullable ? " | null" : "";

  if (Array.isArray(inner.oneOf)) {
    const parts = [...new Set(inner.oneOf.map((v) => describeTypeRaw(v)))];
    return parts.join(" | ") + suffix;
  }
  if (Array.isArray(inner.anyOf)) {
    const parts = [...new Set(inner.anyOf.map((v) => describeTypeRaw(v)))];
    return parts.join(" | ") + suffix;
  }
  if ("const" in inner) {
    return `${JSON.stringify(inner.const)}${suffix}`;
  }
  if (Array.isArray(inner.enum)) {
    return inner.enum.map((v) => JSON.stringify(v)).join(" | ") + suffix;
  }
  if (inner.type === "array") {
    const itemType = inner.items ? describeTypeRaw(inner.items) : "any";
    return `array<${itemType}>${suffix}`;
  }
  if (inner.type === "object") {
    if (inner.properties) return `object${suffix}`;
    if (inner.additionalProperties && typeof inner.additionalProperties === "object") {
      return `map<string, ${describeTypeRaw(inner.additionalProperties)}>${suffix}`;
    }
    return `object${suffix}`;
  }
  return `${inner.type ?? "any"}${suffix}`;
}

function describeType(node) {
  return escapeCodeSpan(describeTypeRaw(node)).replace(/\|/g, "\\|");
}

function formatConstraints(node) {
  if (!node) return [];
  const { inner } = unwrapNullable(node);
  const parts = [];

  if ("minimum" in inner && "maximum" in inner) {
    if (inner.minimum === inner.maximum) {
      parts.push(`must be ${escapeCodeSpan(inner.minimum)}`);
    } else {
      parts.push(`range ${escapeCodeSpan(`${inner.minimum}..${inner.maximum}`)}`);
    }
  } else if ("minimum" in inner) {
    parts.push(`>= ${escapeCodeSpan(inner.minimum)}`);
  } else if ("maximum" in inner) {
    parts.push(`<= ${escapeCodeSpan(inner.maximum)}`);
  }

  if ("minLength" in inner) {
    parts.push(`minLength ${escapeCodeSpan(inner.minLength)}`);
  }
  if ("minItems" in inner) {
    parts.push(`minItems ${escapeCodeSpan(inner.minItems)}`);
  }
  if (inner.uniqueItems) {
    parts.push("unique items");
  }
  if (inner.pattern) {
    parts.push(`pattern ${escapeCodeSpan(inner.pattern)}`);
  }
  if (inner.propertyNames?.pattern) {
    parts.push(`key pattern ${escapeCodeSpan(inner.propertyNames.pattern)}`);
  }
  if (inner.items?.enum) {
    parts.push(
      `items: ${inner.items.enum.map((e) => escapeCodeSpan(e)).join(", ")}`,
    );
  }
  if (inner.items?.description && !inner.description?.includes(inner.items.description)) {
    parts.push(escapeTableCell(inner.items.description));
  }
  if (Array.isArray(inner.oneOf)) {
    const subConstraints = [];
    for (const variant of inner.oneOf) {
      if (variant.type === "integer" && ("minimum" in variant || "maximum" in variant)) {
        subConstraints.push(
          `integer ${escapeCodeSpan(`${variant.minimum}..${variant.maximum}`)}`,
        );
      } else if (variant.type === "string" && variant.pattern) {
        subConstraints.push(`string ${escapeCodeSpan(variant.pattern)}`);
      }
    }
    if (subConstraints.length > 0) {
      parts.push(subConstraints.join("; "));
    }
  }
  return parts;
}

function findNestedObjectSchema(node) {
  if (!node) return null;
  const { inner } = unwrapNullable(node);
  if (inner.type === "object" && inner.properties) {
    return inner;
  }
  if (Array.isArray(inner.oneOf)) {
    for (const v of inner.oneOf) {
      if (v.type === "object" && v.properties) {
        return v;
      }
    }
  }
  return null;
}

function formatPropertyDescription(node) {
  const { inner } = unwrapNullable(node);
  const desc = node.description ?? inner.description ?? "";
  const constraints = formatConstraints(node);
  const segments = [];
  if (desc) segments.push(escapeTableCell(desc));
  if (constraints.length > 0) {
    segments.push(constraints.join("; "));
  }
  return segments.length > 0 ? segments.join(". ") : "—";
}

function renderObjectTable(objSchema, prefix = "") {
  const required = new Set(objSchema.required ?? []);
  const keys = Object.keys(objSchema.properties ?? {}).sort((a, b) => {
    if (a === "$schema") return -1;
    if (b === "$schema") return 1;
    return a.localeCompare(b);
  });

  const lines = [
    "| Field | Type | Required | Details |",
    "| --- | --- | --- | --- |",
  ];
  for (const key of keys) {
    const prop = objSchema.properties[key];
    const fullKey = prefix ? `${prefix}.${key}` : key;
    const isReq = required.has(key) ? "Yes" : "No";
    lines.push(
      `| ${escapeCodeSpan(fullKey)} | ${describeType(prop)} | ${isReq} | ${formatPropertyDescription(prop)} |`,
    );
  }
  return lines.join("\n");
}

function collectNestedSections(objSchema, prefix = "", depth = 2) {
  const sections = [];
  const keys = Object.keys(objSchema.properties ?? {}).sort();
  for (const key of keys) {
    const prop = objSchema.properties[key];
    const fullPath = prefix ? `${prefix}.${key}` : key;
    const nested = findNestedObjectSchema(prop);
    if (nested) {
      const heading = "#".repeat(Math.min(depth, 4));
      const { inner, nullable } = unwrapNullable(prop);
      const desc = prop.description ?? nested.description ?? "";
      const notes = [];
      if (desc) notes.push(escapeTableCell(desc) + ".");
      if (Array.isArray(inner.oneOf)) {
        const nonObj = inner.oneOf
          .filter((v) => v !== nested)
          .map((v) => v.type ?? "value");
        if (nonObj.length > 0) {
          notes.push(
            `Also accepts ${nonObj.map((t) => escapeCodeSpan(t)).join(" or ")} shorthand.`,
          );
        }
      }
      if (nullable) {
        notes.push("May be set to `null` or omitted.");
      }

      const block = [
        `${heading} \`${fullPath}\``,
        "",
        ...(notes.length > 0 ? [notes.join(" "), ""] : []),
        renderObjectTable(nested, fullPath),
      ].join("\n");
      sections.push(block);
      sections.push(...collectNestedSections(nested, fullPath, depth + 1));
    }
  }
  return sections;
}

function renderUnionVariants(title, intro, variants) {
  const lines = [`## ${title}`, "", intro, ""];
  for (const variant of variants) {
    if (variant.type === "string") {
      const desc = variant.description ? ` — ${escapeTableCell(variant.description)}` : "";
      lines.push(`- String${desc}`);
    } else if (variant.type === "object" && variant.properties) {
      const req = new Set(variant.required ?? []);
      const desc = variant.description ? `${escapeTableCell(variant.description)}:` : "Object form:";
      const fields = Object.keys(variant.properties)
        .sort()
        .map((k) => {
          const p = variant.properties[k];
          const r = req.has(k) ? " (required)" : "";
          return `${escapeCodeSpan(k)}: ${describeType(p)}${r}`;
        })
        .join(", ");
      lines.push(`- ${desc} ${fields}`);
    } else if (variant.type === "array") {
      const itemOneOf = variant.items?.oneOf ?? [];
      const itemForms = itemOneOf
        .map((it) => {
          if (it.type === "string") return "string";
          if (it.type === "object" && it.properties) {
            const fields = Object.keys(it.properties).sort().join(", ");
            return `object with ${fields}`;
          }
          return it.type ?? "value";
        })
        .join(" or ");
      lines.push(`- Array (minItems ${variant.minItems ?? 0}) of ${itemForms}`);
    } else if (variant.type === "object" && variant.additionalProperties) {
      lines.push(`- Map of name to ${describeType(variant.additionalProperties)}`);
    }
  }
  return lines.join("\n");
}

function generateMdx(schema) {
  const topLevelTable = renderObjectTable(schema, "");
  const nestedSections = collectNestedSections(schema, "", 2);

  // Extract dependency spec variants from schema.properties.dependencies.additionalProperties.oneOf
  const depVariants = schema.properties?.dependencies?.additionalProperties?.oneOf ?? [];
  const depsSection = renderUnionVariants(
    "Dependency entries (`dependencies` and `testDependencies`)",
    "Each key in `dependencies` or `testDependencies` is a Maven coordinate (`group:artifact`) or a `crow-*` shorthand. Each value accepts one of these forms:",
    depVariants,
  );

  // Extract repository variants from schema.properties.repositories.oneOf
  const repoVariants = schema.properties?.repositories?.oneOf ?? [];
  const reposSection = renderUnionVariants(
    "Repository entries (`repositories`)",
    "Ordered Maven repositories searched during dependency resolution. Accepts an array or map form:",
    repoVariants,
  );

  const requiredNote =
    "Every manifest must define `name` and `package`, either at the top level or inside the `app` object. Unknown keys are rejected (`additionalProperties: false`).";

  const sections = [
    "---",
    'title: "crow.jsonc"',
    'description: "Complete field-by-field reference for crow.jsonc generated from crow.v1.schema.json."',
    "---",
    "",
    "{/* AUTO-GENERATED by site/scripts/generate-crow-jsonc.mjs from site/public/schemas/crow.v1.schema.json — do not edit by hand. */}",
    "",
    "Look up every supported field, value type, and validation constraint in `crow.jsonc` (and the equivalent `crow.toml` format). Both `crow build` and the Gradle `build.crow.app` plugin read this manifest, and editor autocomplete uses the published Draft 2020-12 JSON Schema at [`/schemas/crow.v1.schema.json`](/schemas/crow.v1.schema.json).",
    "",
    "For how `crow.jsonc` fits into a project directory, see [Project layout](/docs/start/project-layout). To export the schema locally, run `crow schema --out crow.v1.schema.json`.",
    "",
    "## Minimal manifest",
    "",
    "```jsonc title=\"crow.jsonc\"",
    "{",
    '  "$schema": "https://crow.build/schemas/crow.v1.schema.json",',
    '  "name": "hello-crow",',
    '  "package": "com.example.hello",',
    `  "crow": "${CROW_VERSION}",`,
    '  "dependencies": {',
    '    "crow-ui": "bom",',
    '    "crow-material3": "bom"',
    "  }",
    "}",
    "```",
    "",
    "## Top-level fields",
    "",
    requiredNote,
    "",
    topLevelTable,
    "",
    ...nestedSections.flatMap((s) => [s, ""]),
    depsSection,
    "",
    reposSection,
    "",
    "## Next",
    "",
    "- Read [Compiler diagnostics](/docs/reference/diagnostics) for every `CR` error code.",
    "- Read [Releasing](/docs/tools/releasing) for `android.signing`, `proguardFiles`, and `symbols` in release builds.",
    "",
  ];

  return sections.join("\n");
}

const schemaRaw = fs.readFileSync(SCHEMA_PATH, "utf8");
const schema = JSON.parse(schemaRaw);
const generated = generateMdx(schema);

const checkMode = process.argv.includes("--check");
if (checkMode) {
  if (!fs.existsSync(OUT_PATH)) {
    console.error(`[crow-jsonc] Missing generated doc: ${OUT_PATH}`);
    console.error("Run `node scripts/generate-crow-jsonc.mjs` inside site/ to generate it.");
    process.exit(1);
  }
  const actual = fs.readFileSync(OUT_PATH, "utf8");
  if (actual !== generated) {
    console.error(
      `[crow-jsonc] ${path.relative(SITE_DIR, OUT_PATH)} disagrees with ${path.relative(SITE_DIR, SCHEMA_PATH)}.`,
    );
    console.error("Run `node scripts/generate-crow-jsonc.mjs` inside site/ to regenerate it.");
    process.exit(1);
  }
  console.log("[crow-jsonc] OK: reference/crow-jsonc.mdx matches crow.v1.schema.json.");
} else {
  fs.writeFileSync(OUT_PATH, generated, "utf8");
  console.log(`[crow-jsonc] Wrote ${path.relative(SITE_DIR, OUT_PATH)} from crow.v1.schema.json.`);
}
