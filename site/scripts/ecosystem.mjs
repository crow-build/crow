import { readFileSync, writeFileSync, readdirSync } from "node:fs";
import { collections } from "./catalog.mjs";
import { installCommandFor } from "../src/lib/install-command.mjs";
import {
  stripHiddenLines,
  unmarkHiddenLines,
} from "../src/lib/remark-strip-hide.mjs";
import { generatePreviews } from "./generate-og.mjs";

const read = (file) => readFileSync(file, "utf8");
const repo = "https://github.com/crow-build/crow";
const root = (process.env.SITE_URL || "https://crow.build").replace(/\/+$/, "");
const base = (process.env.SITE_BASE || "").replace(/^\/+|\/+$/g, "");
const site = root + (base ? "/" + base : "");
const repositorySetup =
  'repositories {\n    maven("https://maven.crow.build")\n    mavenCentral()\n}';
const modules = [
  ...read("../crow-bom/build.gradle.kts").matchAll(
    /(?:project\(":|build\.crow:)crow-([\w-]+)/g,
  ),
].map((m) => m[1]);
const tooling = new Set([
  "build",
  "compiler",
  "live",
  "live-android",
  "codegen",
  "gradle-plugin",
  "bom",
  "cli",
]);
const platform = ["bom", "cli", "gradle-plugin", "codegen"];
const dir = (slug) =>
  (slug === "gradle-plugin" ? "build-logic/" : "") + "crow-" + slug;

function exampleOf({ example, guide, slug }, version, ref) {
  const file = `content/docs/${guide}.mdx`;
  const guideLink = `${repo}/blob/${ref}/site/${file}`;
  if (/^[#$]/.test(example)) {
    const code = example.slice(1).replaceAll("VERSION", version);
    return {
      language: example[0] === "$" ? "Shell" : "Gradle Kotlin DSL",
      code,
      full: code,
      source: guideLink,
    };
  }
  if (!example.startsWith("@")) {
    const fence = [
      ...read(file).matchAll(/```kotlin([^\n]*)\n([\s\S]*?)```/g),
    ].find(
      ([, meta, code]) =>
        !/no-compile|expect-error/.test(meta) && code.includes(example),
    );
    if (!fence) throw Error(`Missing checked example ${example} in ${file}`);
    const full = unmarkHiddenLines(fence[2]).trim();
    return {
      language: "Kotlin",
      code: stripHiddenLines(fence[2]).trim(),
      full,
      source: guideLink,
    };
  }

  const path = dir(slug) + "/src/test";
  for (const name of readdirSync("../" + path, { recursive: true }).filter(
    (f) => f.endsWith(".kt"),
  )) {
    const lines = read(`../${path}/${name}`).split("\n");
    const start = lines.findIndex((line) =>
      line.includes("fun " + example.slice(1) + "("),
    );
    if (start < 0) continue;
    const end = lines.findIndex((line, i) => i > start && line === "    }");
    if (end < 0) throw Error(`Cannot extract ${example}`);
    const code = lines
      .slice(start, end + 1)
      .map((line) => line.slice(4))
      .join("\n");
    return {
      language: "Kotlin test excerpt",
      code,
      full: code,
      source: `${repo}/blob/${ref}/${path}/${name}#L${start + 1}`,
    };
  }
  throw Error(`Missing test ${example}`);
}

function setup(slug, coordinate, info) {
  const version = info.version;
  if (!coordinate && slug !== "cli") return null;
  if (slug === "cli") return installCommandFor(info);
  if (slug === "gradle-plugin")
    return `plugins {
    id("com.android.application") version "${read("../gradle/libs.versions.toml").match(/^agp\s*=\s*"([^"]+)/m)[1]}"
    id("build.crow.app") version "${version}"
}`;
  const compiler = `configurations.matching {
    it.name.startsWith("kotlinCompilerPluginClasspath")
}.configureEach {
    dependencies.add(project.dependencies.create("build.crow:crow-compiler:${version}"))
}`;
  if (slug === "compiler") return compiler;
  const scope = slug.endsWith("-test")
    ? "testImplementation"
    : slug === "live-android"
      ? "debugImplementation"
      : "implementation";
  const dependency =
    slug === "bom" ? `platform("${coordinate}")` : `"${coordinate}"`;
  return (
    `dependencies {
    ${scope}(${dependency})
}` + (slug === "inject" ? "\n\n" + compiler : "")
  );
}

export async function generateEcosystem(info) {
  const entries = Object.entries(collections).flatMap(([category, items]) =>
    items.map((item) => ({ ...item, category })),
  );
  const expected = new Set([...modules, "gradle-plugin", "cli", "bom"]);
  const packages = entries.map((item) => {
    const { slug } = item;
    if (!expected.delete(slug))
      throw Error("Duplicate or unknown package " + slug);
    const project = dir(slug);
    const build = slug === "cli" ? "" : read(`../${project}/build.gradle.kts`);
    const android = build.match(/minSdk\s*=\s*(\d+)/)?.[1];
    // main still has the previous stable base version until the next release.
    const sourceOnly =
      info.version === "main" || (slug === "genui" && info.version === "0.1.3");
    const version = sourceOnly ? null : info.version;
    const ref = process.env.GITHUB_SHA || "main";
    const coordinate =
      version && slug !== "cli" ? `build.crow:crow-${slug}:${version}` : null;
    const deps =
      slug === "bom"
        ? modules
        : [
            ...build.matchAll(
              /^\s*(?:api|implementation)\((?:project\(":|\"build\.crow:)crow-([\w-]+)/gm,
            ),
          ].map((m) => m[1]);
    const dependencies = deps.filter(
      (d) => !(d === "genui" && info.version === "0.1.3"),
    );
    const requiresUi = !!android && slug !== "store";
    const adoption = tooling.has(slug)
      ? "Build & tooling"
      : requiresUi
        ? "Crow UI"
        : slug === "inject"
          ? "JVM + compiler"
          : android
            ? "Android library"
            : "Kotlin/JVM";
    const name = slug
      .split("-")
      .map(
        (s) =>
          ({
            ui: "UI",
            cli: "CLI",
            bom: "BOM",
            genui: "GenUI",
            material3: "Material 3",
            gradle: "Gradle",
          })[s] ?? s[0].toUpperCase() + s.slice(1),
      )
      .join(" ");
    const example = exampleOf(item, info.version, ref);
    example.additionalPackages =
      {
        "agent-ui": ["lens-agent"],
        "ui-test": ["material3"],
        compiler: ["ui"],
      }[slug] || [];
    return {
      repositorySetup:
        coordinate && !tooling.has(slug) && !android ? repositorySetup : null,
      ...item,
      name,
      example,
      coordinate,
      version,
      dependencies,
      adoption,
      requiresUi,
      independentOfCrowUi: !requiresUi && !tooling.has(slug),
      availability: sourceOnly
        ? "Source checkout"
        : info.channel === "rc"
          ? "Release candidate"
          : "Pre-1.0 release",
      platform:
        slug === "cli"
          ? "macOS or Linux, arm64 or x64"
          : android
            ? `Android API ${android}+`
            : slug === "bom"
              ? "Gradle platform"
              : "JVM 17",
      installation: setup(slug, coordinate, info),
      url: `${site}/${slug}`,
      docs: `${site}/docs/${item.guide}`,
      api: platform.includes(slug) ? null : `${site}/api/crow-${slug}`,
      source: `${repo}/tree/${ref}/${project}`,
    };
  });
  if (expected.size) throw Error("Missing landing pages: " + [...expected]);
  const manifest = {
    schemaVersion: 1,
    ...info,
    repository: repo,
    maven: "https://maven.crow.build",
    packages,
  };
  writeFileSync(
    "public/packages.json",
    JSON.stringify(manifest, null, 2) + "\n",
  );
  writeFileSync("src/generated/packages.json", JSON.stringify(packages));
  await generatePreviews(packages);
  for (const p of packages)
    writeFileSync("public/" + p.slug + ".md", packageMarkdown(p, info));
}

function packageMarkdown(p, info) {
  const fence = (language, body) => ["```" + language, body, "```"].join("\n");
  const links = (list) =>
    list.map((s) => "[crow-" + s + "](" + site + "/" + s + ")").join(", ");
  return (
    [
      "# Crow " + p.name + " — " + p.title,
      p.description,
      [
        p.url,
        p.availability,
        p.version || info.commit,
        p.platform,
        p.adoption,
        "Kotlin " + info.kotlin,
      ].join(" · "),
      p.independentOfCrowUi
        ? "Usable without Crow UI."
        : p.requiresUi
          ? "Requires the Crow UI stack."
          : "Development tooling or dependency management.",
      "## Setup",
      p.coordinate && "Maven coordinate: `" + p.coordinate + "`",
      p.dependencies.length &&
        (p.slug === "bom" ? "Constrains " : "Direct Crow dependencies: ") +
          links(p.dependencies),
      p.repositorySetup && fence("kotlin", p.repositorySetup),
      p.installation
        ? fence(p.slug === "cli" ? "sh" : "kotlin", p.installation)
        : "Use a matching source checkout. No versioned artifact is assumed.",
      "[Installation and prerequisites](" +
        site +
        "/docs/start/installation.md)",
      "## " + p.flow.join(" → "),
      p.scenario,
      p.example.additionalPackages.length &&
        "This example adds " + links(p.example.additionalPackages),
      p.example.language.includes("excerpt") &&
        "Test excerpt. Use the imports and fixtures in the linked file.",
      fence(p.example.language === "Shell" ? "sh" : "kotlin", p.example.full),
      "## " + p.question,
      p.answer,
      "[Guide](" +
        p.docs +
        ".md) · [Example source](" +
        p.example.source +
        ") · [Source](" +
        p.source +
        ")" +
        (p.api ? " · [API](" + p.api + ")" : ""),
      "Related: " + links(p.related),
    ]
      .filter(Boolean)
      .join("\n\n") + "\n"
  );
}
