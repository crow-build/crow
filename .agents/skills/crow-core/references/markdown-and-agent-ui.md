# Markdown (`crow-markdown`) and Agent Chat UI (`crow-agent-ui`, `crow-lens-agent`) Reference

Packages: `crow.markdown` (`:crow-markdown`), `crow.agent.ui` (`:crow-agent-ui`, unstyled behaviors), `crow.lens.agent` (`:crow-lens-agent`, Lens-styled). Add `"crow-markdown": "bom"` (and `"crow-lens-agent": "bom"` for Lens chat) to `crow.jsonc` dependencies.

## 1. What `crow-markdown` renders

- CommonMark 0.31.2 + GFM (tables with alignment, task lists, strikethrough, autolinks, footnotes). Spec suites pass except raw HTML, one-shot and streamed 1 char at a time. Raw HTML is shown as text, never interpreted.
- Math: `$…$` inline (typeset in the text flow with raised/lowered scripts), `$$…$$` blocks (fractions, roots, big operators, matrices).
- Mermaid `flowchart`, `sequenceDiagram`, `stateDiagram`, `pie`, drawn natively; Source toggle and Copy.
- Highlighted code blocks with Copy/Wrap; `MarkdownComponents(showLineNumbers = true)`.
- `<details>` blocks, citations `[1]`/`[^key]`, RTL paragraphs (code, math, diagrams stay LTR).

## 2. Choosing the entry point

| Situation | Use |
|---|---|
| Static or occasionally replaced text | `Markdown(content = text)` |
| Text growing in a signal (LLM tokens) | `StreamingMarkdown(content = { msg.text }, isStreaming = { msg.streaming })` |
| You receive token callbacks | hold `StreamingMarkdownState()`; `append(token)`, `finish()`; render `StreamingMarkdown(state = state)` |
| Long answer inside a chat `LazyColumn` | `markdownItems(state, keyPrefix = "msg-$id")` in the `LazyListScope` (no nested scroll) |
| Long standalone document | `Markdown(content, virtualized = true, modifier = Modifier.height(...))` |
| Lens app | `AgentMarkdown(text, isStreaming)` from `crow.lens.agent` (Lens theme, light/dark) |

- Finished blocks keep their `MarkdownBlockEntry.id` and AST instance forever; only the open tail block re-parses per token. Don't rebuild the state per token, and don't key the list by text.
- `speculativeStreaming = true` (default) closes dangling `**`, `` ` ``, `$`, `[label](url` while streaming; `finish()` re-parses the tail with exact rules.
- `StreamingMarkdownState` is plain state: create it in a holder or `@Once` param, not inside a re-running derivation.

## 3. Styling and callbacks

- `MarkdownStyle` (text styles, colors, spacing, radii, Mermaid/pie colors, `maxTableBodyHeight`) and `MarkdownComponents` (labels, `showLineNumbers`, `showTableExpandButton`, `defaultWrapCode`) are plain data classes; pass them or provide `LocalMarkdownStyle` / `LocalMarkdownComponents`. Lens: `LensAgentMarkdownDefaults`.
- `MarkdownCallbacks(onLinkClick, onCitationClick, onCodeCopy, onImageClick, onTableExpand)`; Copy writes the clipboard even without `onCodeCopy`.
- Custom rendering: `imageContent = { image -> … }`, `codeBlockContent = { block -> … }`.
- Selection: a document is selectable across its blocks as is. For an own "Copy" or "Select all", pass a `MarkdownSelectionScope`. To select across several documents, or Markdown and other text, wrap them in one `SelectionContainer`.

## 4. Agent chat components

Unstyled (`crow.agent.ui`): `MessageBase`, `MessageStatusBadgeBase`, `ReasoningBlockBase`, `ToolCallRowBase`, `TraceRowBase` + `TraceState`, `ApprovalCardBase` + `ApprovalActions`, `TaskCardBase` + `TaskStep`. Enums: `MessageRole` (User/Assistant/…), `MessageStatus` (`Sending`, `Sent`, `WaitingForNetwork`, `Seen`, `Working`, `Failed`, `Stopped`), `TraceStatus` (`Running`, `Completed`, `Error`), `TaskStatus`, `ApprovalDecision` (`Pending`, `Approved`, `Denied`). Each has `defaultAccessibilityLabel()`.

Lens (`crow.lens.agent`):

```kotlin
AgentMessage(
    role = MessageRole.Assistant,
    status = if (streaming) MessageStatus.Working else MessageStatus.Sent,
    onCopy = { copy(answer) },
    onRetry = ::retry,
    traces = {
        ReasoningBlock(reasoning = thoughts, isStreaming = thinking, durationSeconds = thoughtSecs)
        ToolCallRow(toolName = "search", status = TraceStatus.Completed, arguments = args, result = out)
    },
) {
    AgentMarkdown(text = answer, isStreaming = streaming)
}

ApprovalCard(
    title = "Send email",
    actionSummary = summary,
    decision = decision,
    provenance = event.provenance(), // crow-agent ApprovalRequested → Trusted/Untrusted badge
    onApprove = ::approve,
    onDeny = ::deny,
)
```

- `ReasoningBlock` title: "Thinking" while streaming, "Thought for Ns" when `durationSeconds` is given, else "Thought".
- `ApprovalCard` callbacks fire only while `Pending` and `enabled`; pass `Provenance.Untrusted` when the request came from content the agent read (prompt-injection risk).
- Building another design system's agent UI: wrap the `*Base` behaviors; never reach into Lens.

## 5. Text primitives used by inline math (`crow.ui`)

- `SpanStyle(baselineShift = BaselineShift.Superscript | Subscript | BaselineShift(f))`: fraction of the span's own ascent, positive raises; nested shifts add.
- `SpanStyle(fontSizeScale = 0.7f)`: size relative to the surrounding text (headings, cells, body alike); nested scales multiply.
- Use them for footnote marks, chemical formulas, units (`m²` beyond Unicode) instead of Unicode script characters.

Docs: https://crow.build/docs/ui/markdown and https://crow.build/docs/app/agent-ui
