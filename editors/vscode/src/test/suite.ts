// Runs inside the VS Code extension host (see run.ts).
import assert from "node:assert/strict";
import * as fs from "node:fs";
import * as path from "node:path";
import * as vscode from "vscode";

function log(line: string): void {
  console.log(line);
  const logFile = process.env.CROW_TEST_LOG;
  if (logFile) fs.appendFileSync(logFile, `${line}\n`);
}

export async function run(): Promise<void> {
  try {
    await runSuite();
  } catch (err) {
    log(`TEST FAILED: ${err instanceof Error ? err.stack ?? err.message : String(err)}`);
    throw err;
  }
}

async function runSuite(): Promise<void> {
  const project = process.env.CROW_TEST_PROJECT;
  assert.ok(project, "CROW_TEST_PROJECT is not set");
  const file = vscode.Uri.file(path.join(project, "src", "main", "kotlin", "com", "example", "demo", "Counter.kt"));
  const document = await vscode.workspace.openTextDocument(file);
  assert.equal(document.languageId, "kotlin", "the extension registers .kt as Kotlin");
  await vscode.window.showTextDocument(document);

  // The first compile resolves dependencies and warms K2, so allow a few minutes.
  const deadline = Date.now() + 240_000;
  let codes: string[] = [];
  while (Date.now() < deadline) {
    codes = vscode.languages.getDiagnostics(file).map((d) => String(typeof d.code === "object" ? d.code.value : d.code));
    if (codes.includes("CR1001")) break;
    await new Promise((resolve) => setTimeout(resolve, 1_000));
  }
  const seen = vscode.languages.getDiagnostics(file).map((d) => `${d.range.start.line}: [${String(d.code)}] ${d.message}`);
  assert.ok(codes.includes("CR1001"), `expected CR1001 from crow lsp, got:\n${seen.join("\n")}`);
  const diagnostic = vscode.languages.getDiagnostics(file).find((d) => String(typeof d.code === "object" ? d.code.value : d.code) === "CR1001")!;
  assert.equal(diagnostic.range.start.line, 9, "CR1001 points at `val label`");

  const actions = await vscode.commands.executeCommand<vscode.CodeAction[]>(
    "vscode.executeCodeActionProvider",
    file,
    diagnostic.range,
  );
  const titles = (actions ?? []).map((a) => a.title);
  assert.ok(
    titles.some((t) => t.includes("by { ... }")),
    `expected 'by { ... }' quick fix for CR1001, got: [${titles.join("; ")}]`,
  );
  assert.ok(
    titles.some((t) => t.includes("untrack { ... }")),
    `expected 'untrack { ... }' quick fix for CR1001, got: [${titles.join("; ")}]`,
  );
  log(`crow lsp: CR1001 with quick fixes [${titles.join("; ")}]`);
}
