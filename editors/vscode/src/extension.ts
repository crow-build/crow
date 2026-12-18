import * as fs from "node:fs";
import * as path from "node:path";
import * as vscode from "vscode";
import { LanguageClient, type LanguageClientOptions, type ServerOptions } from "vscode-languageclient/node";
import { MANIFESTS, projectRoots, resolveCrowPath } from "./project";

const INSTALL_URL = "https://crow.build/docs/start/installation";

let output: vscode.LogOutputChannel;
const clients = new Map<string, LanguageClient>();

export async function activate(context: vscode.ExtensionContext): Promise<void> {
  output = vscode.window.createOutputChannel("Crow", { log: true });
  context.subscriptions.push(
    output,
    vscode.commands.registerCommand("crow.dev", () => runInTerminal("dev")),
    vscode.commands.registerCommand("crow.test", () => runInTerminal("test")),
    vscode.commands.registerCommand("crow.doctor", () => runInTerminal("doctor")),
    vscode.commands.registerCommand("crow.restartServer", async () => {
      await stopServers();
      await startServers();
    }),
    vscode.workspace.onDidChangeConfiguration(async (e) => {
      if (e.affectsConfiguration("crow.path") || e.affectsConfiguration("crow.languageServer")) {
        await stopServers();
        await startServers();
      }
    }),
    vscode.workspace.onDidChangeWorkspaceFolders(async () => {
      await stopServers();
      await startServers();
    }),
  );
  await startServers();
}

export async function deactivate(): Promise<void> {
  await stopServers();
}

/** Every Crow project root in the workspace (see [projectRoots]). */
async function findRoots(): Promise<string[]> {
  const found = await vscode.workspace.findFiles(
    `**/{${MANIFESTS.join(",")}}`,
    "**/{node_modules,build,.crow,.git}/**",
  );
  return projectRoots(found.map((uri) => uri.fsPath));
}

function crowPath(): string {
  const setting = vscode.workspace.getConfiguration("crow").get<string>("path");
  return resolveCrowPath(setting, process.env, (file) => {
    try {
      return fs.statSync(file).isFile();
    } catch {
      return false;
    }
  });
}

/** Starts one `crow lsp` per Crow project, each serving the Kotlin files under its root. */
async function startServers(): Promise<void> {
  if (!vscode.workspace.getConfiguration("crow").get<boolean>("languageServer.enabled", true)) {
    return;
  }
  const command = crowPath();
  for (const root of await findRoots()) {
    const serverOptions: ServerOptions = {
      command,
      args: ["lsp", "-C", root],
      options: { cwd: root },
    };
    const clientOptions: LanguageClientOptions = {
      documentSelector: [
        { scheme: "file", language: "kotlin", pattern: `${root.replaceAll("\\", "/")}/**/*` },
      ],
      workspaceFolder: {
        uri: vscode.Uri.file(root),
        name: path.basename(root),
        index: 0,
      },
      outputChannel: output,
    };
    const client = new LanguageClient("crow", `Crow (${path.basename(root)})`, serverOptions, clientOptions);
    clients.set(root, client);
    try {
      await client.start();
      output.appendLine(`crow lsp started for ${root}`);
    } catch (error) {
      clients.delete(root);
      output.appendLine(`crow lsp failed for ${root}: ${String(error)}`);
      void showStartFailure(command);
      return;
    }
  }
}

async function stopServers(): Promise<void> {
  const running = [...clients.values()];
  clients.clear();
  await Promise.all(running.map((client) => client.stop().catch(() => undefined)));
}

async function showStartFailure(command: string): Promise<void> {
  const choice = await vscode.window.showErrorMessage(
    `Crow's language server didn't start (${command} lsp). Check the Crow output, or install the Crow CLI.`,
    "Show output",
    "Installation guide",
  );
  if (choice === "Show output") output.show();
  if (choice === "Installation guide") void vscode.env.openExternal(vscode.Uri.parse(INSTALL_URL));
}

/**
 * Runs `crow <subcommand>` in a terminal at the Crow project that holds the active file (or the
 * only project). A terminal, not a task: `crow dev` keeps running and prints its own progress.
 */
async function runInTerminal(subcommand: string): Promise<void> {
  const roots = await findRoots();
  const active = vscode.window.activeTextEditor?.document.uri.fsPath;
  let root = roots.find((r) => active !== undefined && active.startsWith(r + path.sep));
  if (root === undefined && roots.length === 1) root = roots[0];
  if (root === undefined && roots.length > 1) {
    root = await vscode.window.showQuickPick(roots, { placeHolder: "Which Crow project?" });
  }
  if (root === undefined) {
    void vscode.window.showWarningMessage("No Crow project (crow.jsonc or crow.toml) in this workspace.");
    return;
  }
  const terminal = vscode.window.createTerminal({ name: `crow ${subcommand}`, cwd: root });
  terminal.show();
  terminal.sendText(`${shellQuote(crowPath())} ${subcommand}`);
}

function shellQuote(value: string): string {
  return /^[\w./-]+$/.test(value) ? value : `'${value.replaceAll("'", "'\\''")}'`;
}
