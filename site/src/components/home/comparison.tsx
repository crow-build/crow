import pairs from "@/generated/comparisons.json";
import { highlightKotlinLines } from "./highlight";
import { CodeComparison } from "./code-comparison";

const lessons = {
  PriceSummary: {
    title: "Local state",
    steps: [
      [
        "Quantity",
        "var quantity",
        "var quantity",
        "Compose remembers the quantity across recompositions. Crow creates the signal once when the component mounts.",
      ],
      [
        "Total",
        "val total",
        "val total",
        "Compose recalculates the total during recomposition. In Crow, the braces keep the total up to date when either the price or quantity changes.",
      ],
      [
        "Button tap",
        "Button(",
        "Button(",
        "Both buttons add one. In Crow the text reads the quantity and total, so it updates while the button stays in place.",
      ],
    ],
  },
  TagList: {
    title: "Lists",
    steps: [
      [
        "Layout",
        "Column {",
        "Column {",
        "Both versions stack the tags vertically. Use a LazyColumn instead for a long, scrolling list.",
      ],
      [
        "Changing rows",
        "tags.forEach",
        "For(tags",
        "Compose can rerun the loop. Crow uses For to track the list after mount. Each tag needs a unique key, so use an ID if labels can repeat.",
      ],
      [
        "Row content",
        "Text(tag)",
        "Text(tag)",
        "Both versions use Text for each tag. A stable key lets Crow keep an existing row when its position changes.",
      ],
    ],
  },
  RoomSubscription: {
    title: "Effects",
    steps: [
      [
        "Client",
        "client: ChatClient",
        "@Once client",
        "This screen keeps one chat client. In Crow, @Once captures the client at mount. Omit it and track the client too if it can change.",
      ],
      [
        "Change rooms",
        "DisposableEffect",
        "effect({",
        "Compose restarts the subscription when a key changes. Crow tracks the room ID in the first block and passes the new ID to the second.",
      ],
      [
        "Disconnect",
        "onDispose",
        "onCleanup",
        "Close the old subscription before connecting to another room. The same cleanup runs when the screen goes away.",
      ],
    ],
  },
};

export async function Comparison() {
  const topics = await Promise.all(
    pairs.map(async ({ name, compose, crow }) => {
      const { title, steps } = lessons[name as keyof typeof lessons];
      async function pane(label: string, code: typeof compose, column: number) {
        const rows = code.shown.split("\n");
        const lines = await highlightKotlinLines(code.shown);
        const targets = steps.map((step) =>
          rows.findIndex((row) => row.includes(step[column])),
        );
        if (lines.length !== rows.length || targets.includes(-1))
          throw Error("Missing comparison line in " + name + " / " + label);
        return {
          label,
          full: code.full,
          lines: lines.map((line, i) => (rows[i] ? line : "")),
          targets,
        };
      }
      return {
        title,
        steps: steps.map(([label, , , note]) => ({ label, note })),
        panes: [
          await pane("Jetpack Compose", compose, 1),
          await pane("Crow", crow, 2),
        ],
      };
    }),
  );
  return <CodeComparison topics={topics} />;
}
