import { highlightKotlinLines } from "./highlight";
import { PhaseTraceClient, type PhaseStep } from "./phase-trace-client";

const SOURCE = `@Ui
fun CheckoutCard(unitPrice: Int) {
    var quantity by signal(1)
    var accent by signal(Accent.Ink)
    var showBreakdown by signal(false)
    val total by { unitPrice * quantity }

    Column(Modifier.background(accent.surface)) {
        Text("Qty $quantity · $$total")
        if (showBreakdown) {
            Text("Unit price: $$unitPrice")
        }
        Button(onClick = { quantity += 1 }) {
            Text("Add one")
        }
    }
}`;

const STEPS: PhaseStep[] = [
  {
    id: "qty",
    trigger: "quantity += 1",
    phase: "Layout + Draw · 1 node",
    detail:
      "Crow recalculates total and writes directly to the summary Text node. CheckoutCard never re-runs, and Column and Button stay untouched.",
    previewQty: "Qty 2 · $48",
    previewAccent: "ink",
    previewBreakdown: false,
    lines: [2, 5, 8],
  },
  {
    id: "accent",
    trigger: "accent = Accent.Ember",
    phase: "Draw only · 0 layouts",
    detail:
      "Updating the background color marks only Column's draw pass dirty. No measure, no layout, and no child text runs.",
    previewQty: "Qty 1 · $24",
    previewAccent: "ember",
    previewBreakdown: false,
    lines: [3, 7],
  },
  {
    id: "branch",
    trigger: "showBreakdown = true",
    phase: "Structure · 1 branch",
    detail:
      "Only the conditional branch mounts or disposes its Text node under its own reactive owner. Sibling nodes keep their state.",
    previewQty: "Qty 1 · $24",
    previewAccent: "ink",
    previewBreakdown: true,
    lines: [4, 9, 10, 11],
  },
];

export async function PhaseTrace() {
  const rows = SOURCE.split("\n");
  const highlighted = await highlightKotlinLines(SOURCE);
  if (highlighted.length !== rows.length) {
    throw Error("PhaseTrace highlight line count mismatch");
  }
  const lines = highlighted.map((line, i) => (rows[i] ? line : ""));
  return <PhaseTraceClient lines={lines} steps={STEPS} />;
}
