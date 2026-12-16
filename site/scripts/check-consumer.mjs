// Build solely from the public manifest, never the local framework classpath.
import { execFileSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import assert from "node:assert/strict";

const { packages, kotlin } = JSON.parse(
  readFileSync("dist/public/packages.json", "utf8"),
);
const find = (slug) => {
  const p = packages.find((item) => item.slug === slug);
  assert(
    p?.independentOfCrowUi && p.coordinate,
    "Use a released JVM package: " + slug,
  );
  return p;
};
const inject = find("inject");
const libraries = [
  "signals",
  "runtime",
  "query",
  "motion",
  "color",
  "schema",
].map(find);
mkdirSync("../build", { recursive: true });
const cwd = mkdtempSync(resolve("../build/site-consumer-"));
const write = (file, text) => writeFileSync(resolve(cwd, file), text);
mkdirSync(resolve(cwd, "src/main/kotlin"), { recursive: true });
write("settings.gradle.kts", 'rootProject.name = "consumer"');
write(
  "build.gradle.kts",
  [
    'plugins { kotlin("jvm") version "' + kotlin + '"\n application }',
    inject.repositorySetup,
    inject.installation,
    ...libraries.map((p) => p.installation),
    'application { mainClass.set("ConsumerKt") }',
  ].join("\n"),
);
for (const p of libraries)
  write("src/main/kotlin/" + p.slug + ".kt", p.example.full);
write(
  "src/main/kotlin/Consumer.kt",
  inject.example.full.replace(
    "println(graph.reminder.clock)",
    `
        println(graph.reminder.clock)
        check(CounterState().apply { increment() }.count == 1)
        checkLocalCache()
        checkReturnRoute()
        check(samplePosition().isFinite())
        check(buildAccentScale(0xFFFF6036.toInt()).size == 3)
        check(validateSignUp(SignUpPayload("test@example.com", 18, true)).startsWith("Valid"))
        println("Consumer checks passed")`,
  ),
);
const log = execFileSync("gradle", ["run"], { cwd, encoding: "utf8" });
assert(log.includes("Consumer checks passed"));
console.log(
  "Verified Inject and",
  libraries.map((p) => p.name).join(", "),
  "from published artifacts.",
);
