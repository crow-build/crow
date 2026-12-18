import assert from "node:assert/strict";
import * as path from "node:path";
import { test } from "node:test";
import { projectRoots, resolveCrowPath } from "../project";

test("an explicit crow.path wins", () => {
  assert.equal(resolveCrowPath(" /opt/crow ", { HOME: "/home/a" }, () => true), "/opt/crow");
});

test("without a setting, the install.sh copy beats PATH", () => {
  const files = new Set(["/custom/bin/crow", "/home/a/.crow/bin/crow"]);
  const isFile = (f: string) => files.has(f);
  assert.equal(resolveCrowPath("", { CROW_HOME: "/custom", HOME: "/home/a" }, isFile), "/custom/bin/crow");
  assert.equal(resolveCrowPath(undefined, { HOME: "/home/a" }, isFile), "/home/a/.crow/bin/crow");
  assert.equal(resolveCrowPath("", { CROW_HOME: "/missing", HOME: "/nobody" }, isFile), "crow");
});

test("one root per project; nested manifests belong to the outer project", () => {
  const p = (...parts: string[]) => path.join("/w", ...parts);
  assert.deepEqual(
    projectRoots([
      p("apps", "raven", "crow.jsonc"),
      p("apps", "showcase", "crow.toml"),
      p("apps", "raven", "fixtures", "demo", "crow.jsonc"),
      p("apps", "raven-two", "crow.jsonc"),
      p("apps", "raven", "crow.toml"),
    ]),
    [p("apps", "raven"), p("apps", "showcase"), p("apps", "raven-two")].sort(
      (a, b) => a.length - b.length || a.localeCompare(b),
    ),
  );
});
