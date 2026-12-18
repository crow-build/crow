// Runs the extension in a real VS Code against a generated Crow project:
// `npm run test:vscode`. Needs the Crow CLI installed (it starts `crow lsp`) and the network
// the first time (VS Code download and the project's dependencies).
import { execFileSync } from "node:child_process";
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import { runTests } from "@vscode/test-electron";
import { resolveCrowPath } from "../project";

async function main(): Promise<void> {
  const extensionDevelopmentPath = path.resolve(__dirname, "..", "..");
  const crow = resolveCrowPath(process.env.CROW_PATH, process.env, (f) => fs.existsSync(f));
  const version = execFileSync(crow, ["--version"], { encoding: "utf8" }).trim().split(/\s+/).pop()!;
  const work = fs.mkdtempSync(path.join(os.tmpdir(), "crow-vscode-"));
  const project = path.join(work, "demo");
  writeProject(project, version);
  // Clear ELECTRON_RUN_AS_NODE when invoked from an Electron-hosted terminal (VS Code, etc.) so
  // the downloaded VS Code Electron binary boots as VS Code rather than plain Node.
  delete process.env.ELECTRON_RUN_AS_NODE;
  const logFile = path.join(work, "test.log");
  try {
    await runTests({
      extensionDevelopmentPath,
      extensionTestsPath: path.join(__dirname, "suite.js"),
      launchArgs: [project, "--disable-extensions", `--user-data-dir=${path.join(work, "user-data")}`],
      extensionTestsEnv: { CROW_TEST_PROJECT: project, CROW_TEST_LOG: logFile },
    });
  } finally {
    if (fs.existsSync(logFile)) {
      console.log(fs.readFileSync(logFile, "utf8"));
    }
    fs.rmSync(work, { recursive: true, force: true });
  }
}

/** A minimal Crow project whose one screen trips CR1001 (a plain `val` reading a signal). */
function writeProject(dir: string, version: string): void {
  const kotlin = path.join(dir, "src", "main", "kotlin", "com", "example", "demo");
  fs.mkdirSync(kotlin, { recursive: true });
  const repositories = version.includes("-")
    ? `  "repositories": ["https://maven.crow.build", "mavenCentral", "google"],\n`
    : "";
  fs.writeFileSync(
    path.join(dir, "crow.jsonc"),
    `{
  "schemaVersion": 1,
  "name": "demo",
  "version": "1.0.0",
  "package": "com.example.demo",
  "crow": "${version}",
${repositories}  "targets": ["android"],
  "android": { "applicationId": "com.example.demo", "minSdk": 26, "compileSdk": 36, "targetSdk": 36 },
  "dependencies": { "build.crow:crow-ui": "bom" },
}
`,
  );
  fs.writeFileSync(
    path.join(kotlin, "Counter.kt"),
    `package com.example.demo

import crow.runtime.Ui
import crow.signals.*
import crow.ui.Text

@Ui
fun Counter() {
    var count by signal(0)
    val label = "Count: $count"
    Text(label)
}
`,
  );
}

main().catch((error) => {
  console.error(error);
  process.exit(1);
});
