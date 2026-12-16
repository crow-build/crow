import { readFileSync, writeFileSync } from "node:fs";
import {
  stripHiddenLines,
  unmarkHiddenLines,
} from "../src/lib/remark-strip-hide.mjs";

// Publish the guide's actual examples. Fail the build if a comparison no
// longer points to a verified Crow fence or its matching Compose component.
export function prepareComparisons() {
  const guide = readFileSync("content/docs/start/from-compose.mdx", "utf8");
  const blocks = [
    ...guide.matchAll(/^([ ]*)```kotlin(.*)\n([\s\S]*?)^\1```/gm),
  ];
  function snippet(name, compose) {
    const matches = blocks.filter(
      ([, , meta, body]) =>
        meta.trim() === (compose ? "no-compile" : "") &&
        body.includes(
          (compose ? "@Composable" : "@Ui") + "\n    fun " + name + "(",
        ),
    );
    if (matches.length !== 1)
      throw Error("Check comparison fences for " + name);
    const [, indent, , block] = matches[0];
    const code = block
      .split("\n")
      .map((line) => line.slice(indent.length))
      .join("\n");
    return {
      shown: stripHiddenLines(code).trim(),
      full: unmarkHiddenLines(code).trim(),
    };
  }
  const pairs = ["PriceSummary", "TagList", "RoomSubscription"].map((name) => ({
    name,
    compose: snippet(name, true),
    crow: snippet(name, false),
  }));
  writeFileSync("src/generated/comparisons.json", JSON.stringify(pairs));
}
