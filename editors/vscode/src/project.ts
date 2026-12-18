// Pure helpers, kept free of the `vscode` module so plain `node --test` can run them.

import * as path from "node:path";

/** The manifest files that mark a Crow project root. */
export const MANIFESTS = ["crow.jsonc", "crow.toml"] as const;

/**
 * The `crow` CLI to run. An explicit setting wins; otherwise the install that `install.sh` makes
 * (`$CROW_HOME/bin/crow`, then `~/.crow/bin/crow`), because an editor launched from the Dock or a
 * desktop entry often lacks the shell's `PATH`; plain `crow` on `PATH` comes last.
 */
export function resolveCrowPath(
  setting: string | undefined,
  env: { readonly [name: string]: string | undefined },
  isFile: (file: string) => boolean,
): string {
  const configured = setting?.trim();
  if (configured) return configured;
  const candidates = [
    env.CROW_HOME ? path.join(env.CROW_HOME, "bin", "crow") : undefined,
    env.HOME ? path.join(env.HOME, ".crow", "bin", "crow") : undefined,
  ];
  return candidates.find((c): c is string => c !== undefined && isFile(c)) ?? "crow";
}

/**
 * The Crow project roots among manifest paths found in the workspace, outermost first. A
 * manifest nested inside another project (a fixture, a sample) gets no server of its own: the
 * outer project's server already covers its files.
 */
export function projectRoots(manifestPaths: readonly string[]): string[] {
  const dirs = [...new Set(manifestPaths.map((p) => path.dirname(p)))].sort(
    (a, b) => a.length - b.length || a.localeCompare(b),
  );
  const roots: string[] = [];
  for (const dir of dirs) {
    if (!roots.some((root) => dir.startsWith(root + path.sep))) roots.push(dir);
  }
  return roots;
}
