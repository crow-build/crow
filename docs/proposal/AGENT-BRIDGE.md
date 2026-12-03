# Agent bridge: agents operate Crow apps through their semantics

Status: maintainer draft, 2026-12-03, for Gemini review. Requested by the founder after the ui-sdk DJ console demo (an agent mixing two songs by driving the page's real controls through ui-sdk's `createAgent`).

## Why

An app built with ui-sdk lets an agent read its components and call their actions directly, with no screenshots and no synthetic clicks. Crow should do this natively, and better: VISION point 7 promises "runtime agent control (`snapshot`, `query`, `act`, `screenshot`)", but today that only exists at dev time, as pointer-level tools in `crow mcp`.

Three users want it:
1. **An app's own model.** Raven (R2, `crow-agent`) and any Crow app with an assistant: "turn on weekly digest and set the region to Europe".
2. **Tests and coding agents.** One protocol for headless tests, `crow mcp` and production, so what a coding agent learns at dev time is what ships.
3. **System agents**, later, through Android's own hooks (§9).

## What exists

- **Every behavior already has semantic actions.** The accessibility layer (`crow-ui` `node/Accessibility.kt`) maps click, long click, set progress (sliders call `rangeSetValue`), set text, scroll, expand, collapse, dismiss and custom `SemanticsScope.action(label)` onto the same handlers a person's touch reaches. Labels come from content descriptions and merged text; roles from `Role`; state from `checked`, `selected`, `rangeInfo`, `stateDescription`; panes from `OverlayProperties.paneTitle`; collections from list and grid info.
- **Dev-time tools are pointer-level.** `crow_snapshot` returns the raw `LNode` tree and `crow_act` taps by node path, text or x/y, types, scrolls and presses back (`crow-build` `mcp/CrowMcpServer.kt`, `crow-live-android` `CrowDevAgent`).
- **Headless tests** find by text and tap by bounds (`crow-ui-test` `find`, `tap`, `type`, `dump`).

What's missing: a stable, named, semantic snapshot; actions by meaning ("set Volume to 0.4") instead of by pixel; a way for the app to tell an agent's change apart and refuse it; marks for what needs a person; one protocol shared by production, tests and dev tools.

## Principles

1. **Accessible means agent-ready.** The bridge reads the semantics tree TalkBack reads. There is no second registry and no annotation for ordinary components: a named, roled, actionable node is something an agent can find and use. Fixing accessibility fixes agents, and the agent-ready test (§8) is also an accessibility test. On the web, a page mixes many sources of elements, so ui-sdk's bridge lists the components it knows. Crow has one renderer and one semantics tree, so a custom component written with `Modifier.clickable`, `rangeSemantics` and `semantics { action(...) }` is operable with no extra code.
2. **Meaning, not pixels.** `setValue` on a slider calls the same `rangeSetValue` handler as TalkBack's set-progress, never a synthetic drag. Actions don't depend on size, position, animation or whether the node is on screen.
3. **The app stays in charge.** Crow components are controlled: the caller owns the state, and a callback that doesn't apply a change refuses it. The bridge reads the state back after each step and reports a change that didn't take. Inside the callback, `changeOrigin()` says whether a person, an agent or the app made it. No new callback parameter, no API break.
4. **A person decides what matters.** Three semantics marks, `agentConfirm("…")`, `agentSecret()` and `agentHidden()`, and one `allow` hook. Marked steps fail with "Needs a person" unless the app's `allow` asks and the person says yes.
5. **Page text is untrusted.** Labels, rows and text are written by whoever wrote the data on screen. Resolution never lets an exact match win over an ambiguity, results say so, and marks, not wording, are the safety boundary.
6. **Free when unused.** No registry, no per-frame work, no listeners until a bridge is created and subscribed. The bridge walks the tree on demand; R8 removes it from apps that never call it.
7. **In-process only.** In production, only code in the app's process can reach the bridge. Exposing it to another process is an explicit adapter the app opts into (§9). The dev socket stays debug-only, with `CrowDevAgent`'s existing peer-uid check.

## 1. API

In `crow-ui`, package `crow.ui`, because it reads the node tree (like the behaviors, VISION point 3). Names follow ui-sdk's.

```kotlin
/** The current window's bridge. Call from @Ui code or from a HeadlessApp. */
public fun agentBridge(
    allow: (suspend (AgentStepRequest) -> Boolean)? = null,
    timeoutMillis: Long = 5 * 60_000,
): AgentBridge

public class AgentBridge {
    /** Components on screen and in open panes, in visual order. At most 100, then a `more` entry. */
    public fun snapshot(): List<AgentComponent>
    /** Find components and list items by words, inside one list or pane, or by kind. */
    public fun query(text: String? = null, within: String? = null, kind: String? = null, from: Int = 0): AgentQueryResult
    /** Runs steps in order on the UI thread, settling frames between steps. Stops at the first failure. */
    public suspend fun act(steps: List<AgentStep>): AgentActResult
    /** Settled changes by people, agents and the app. Starts the diffing; the handle stops it. */
    public fun subscribe(listener: (AgentChange) -> Unit): AutoCloseable
    /** The three tools as JSON Schema, for any model API. */
    public val tools: List<AgentToolDefinition>
    /** Route one model tool call (name and JSON arguments) and return JSON. Errors are returned, not thrown. */
    public suspend fun call(tool: String, argumentsJson: String): String
}

public data class AgentStep(val ref: String, val action: String, val args: List<Any?> = emptyList())

public enum class ChangeOrigin { Person, Agent, App }
/** Who caused the change being delivered. Only meaningful inside a change callback on the UI thread. */
public fun changeOrigin(): ChangeOrigin
```

- One bridge per window. Calls on one bridge run in order: an `act` waits for the previous one. `snapshot` and `query` don't wait; they read the settled tree.
- `act` is cancellable: cancelling its coroutine stops between steps, and `allow` gets the cancellation through its own coroutine.
- TalkBack, Switch Access and Voice Access count as `Person`; the bridge's own steps as `Agent`; everything else as `App`.

## 2. Snapshot

Each `AgentComponent` has:
- `ref` (`"c12"`), stable while the node stays attached. Refs of the last 500 nodes that left are remembered, and a step naming one fails with "c12 is no longer on screen".
- `kind`: `button`, `link`, `switch`, `checkbox`, `radio`, `slider`, `rangeSlider`, `textField`, `tab`, `tabList`, `radioGroup`, `list`, `grid`, `pager`, `dialog`, `sheet`, `menu`, `disclosure`, `progress`, or `control` for an unroled actionable node.
- `label`: the accessible name. `row`: the merged text of the enclosing list item. `section`: the nearest heading or pane title.
- State: `value` (text or number), `checked`, `selected`, `expanded`, `min`, `max`, `step`, `disabled`, `offScreen` (attached but scrolled out), `confirm` (the mark's sentence).
- `items`: the choices of a tab list, radio group or open menu, as `{ value, label, selected }`, by visible text. A lazy list gives `count` and the visible range instead; `query(within = …)` reads further and `scrollTo` reaches an item that isn't composed yet.
- `actions`: what this node accepts (§3), from its semantics, never a guess.

Plain text with no action is left out, except inside `row`, `section` and a dialog's text, so a snapshot stays small. Secret values read `"[redacted]"`. Hidden regions are absent.

## 3. Steps

| Action | On | Does |
|---|---|---|
| `press` | anything clickable | Click. With `args = ["Remove"]`, clicks that button inside the named row, dialog or menu, opening a closed menu first. |
| `longPress` | long-clickable | Long click. |
| `setChecked(bool)` | switch, checkbox, radio | Clicks only if the state differs, so it's idempotent. |
| `setValue(x)` | slider, text field | Range: `rangeSetValue`, clamped and snapped. Text: the set-text path, which keeps IME state right. |
| `setRange(a, b)` | range slider | Both thumbs. |
| `select(label)` | tab list, radio group, menu, pager | Selects the item by its text. |
| `expand`, `collapse`, `dismiss` | disclosure, sheet, dialog, popup | The node's semantics actions. |
| `scrollTo(label)` | list, grid, scroll container | Scrolls until an item with that text is composed, or fails at the end. |
| `perform(name)` | any | A custom `SemanticsScope.action(label)`. |
| `back` | the window | Dispatches back through `LocalBack`, so `onBack` handlers and predictive back run. |
| `expect(key, value)` | any | Checks state without changing anything; fails with the real value. |
| `waitUntil(key, op, value)` | any | Waits for a condition on a component's state, evaluated on its signals with no model round trip (§7). |

Unknown keys in a step are rejected before any step runs. Every step that changes something runs through `allow` (when set) with the resolved step: the component, the action, the resolved arguments, and `confirm` if a mark covers it.

## 4. Resolution

A step's `ref` is tried as: a ref (`c12`); then whole words of a label or row, case and accent insensitive (`"Region"` finds "Région"); then an item a component offers; then a kind (`"slider"`, when there's only one). `"Jane Doe"` with `press("Remove")` finds the Remove button in Jane Doe's row. Place syntax narrows: `"Notifications > Weekly digest"`, `"dialog > Name"`.

More than one match always fails, listing each with its ref, label and row, and asks for a ref. An exact label never wins over a partial one, because labels are page text.

## 5. The app stays in charge

```kotlin
SwitchBase(checked = digest(), onCheckedChange = { on ->
    if (changeOrigin() == ChangeOrigin.Agent && !account.canChangeDigest) return@SwitchBase
    digest(on)
})
```

After each step, the bridge waits for the frame to settle (bounded: 2 s for the state to apply, then the step fails) and reads the state back. A change the app didn't apply fails the step: "setChecked on Weekly digest (c7) didn't take: it is still off". `act` stops; earlier steps stay applied; the error says how many steps were not run. There is no rollback, as in ui-sdk: rollback would need every callback to be reversible, and most aren't (a press that sent a message).

Work a press starts in the background (an `action { }` running, a request) isn't visible to semantics. The step returns once the frame settles; the result's `changes` lists what changed by then, and `subscribe` or the next snapshot shows the rest.

## 6. Marks

Semantics properties, set with `Modifier.semantics { … }` like any other:

- `agentConfirm("Deletes the project and its files")`: the node and everything inside need a person. Put it on the button that does the thing (the dialog's "Delete forever"), not the trigger that opens the dialog.
- `agentSecret()`: an agent may fill it but never read it. Password text fields are secret already.
- `agentHidden()`: the region doesn't exist for agents, and its changes aren't reported to `subscribe`. Recovery codes, another person's data.

With no `allow`, marked steps fail: `Needs a person: "Deletes the project and its files". Ask them to press "Delete forever" themselves.` With `allow`, the app asks in its own UI (crow-ui ships no prompt: it's unstyled; `crow-agent-ui` gets an approval card in R3). A refusal reads `The person said no to "…"`.

TalkBack sees the marks as nothing: they don't change the accessibility node.

## 7. Waiting and plans

The DJ demo's hardest instruction was "when song A reaches 0:40, crossfade to B". With a model in the loop, that's a guess plus seconds of latency. Crow's state is signals, so the condition can run on the device:

```json
{ "steps": [
  { "ref": "Deck A position", "action": "waitUntil", "args": ["value", ">=", 40] },
  { "ref": "Crossfader", "action": "setValue", "args": [1.0] }
] }
```

`waitUntil` subscribes to the component's semantic state and resumes on the first frame the condition holds, so the following step lands within a frame. Bounded by the bridge timeout. Operators: `==`, `!=`, `<`, `<=`, `>`, `>=`, `contains`.

While an `act` waits, later `act` calls queue behind it. **Plans** remove that limit: `act(steps, background = true)` returns a plan id at once; `plans()` lists running plans with their next step; `cancel(id)` stops one. Plans live in memory and end with the window. A plan's marked steps still go through `allow` when they run, not when they're scheduled.

## 8. Testing

`crow-ui-test` gets the bridge on `HeadlessApp` and one ready-made check:

```kotlin
@Test fun settingsAreAgentReady() = headless { SettingsScreen() }.run {
    assertAgentReady()  // every actionable node has a label, unique where it sits; no empty actions
    val agent = agentBridge()
    val result = agent.act(listOf(
        AgentStep("Project name", "setValue", listOf("Atlas")),
        AgentStep("Weekly digest", "setChecked", listOf(true)),
    ))
    assertTrue(result.ok, result.error?.message)
}
```

`assertAgentReady` reports a node by its kind, ref and bounds, with a fix ("give it a contentDescription", "two buttons named Remove in one row"). The `crow-testing` skill and the `crow new` template get this test.

## 9. Who can call it

| Caller | How |
|---|---|
| The app's model | `bridge.tools` and `bridge.call` (Raven's `crow-agent` registers them as ordinary tools, with its own approval flow as `allow`). |
| Headless tests | `HeadlessApp.agentBridge()`. |
| Coding agents | `crow_snapshot` and `crow_act` gain the bridge protocol (`mode: "semantic"`, the new default), keeping the pointer actions for layout debugging. One format from tests to production. |
| System agents | An adapter over Android AppFunctions, opt-in, after its API is verified on a real device. Until then, system agents that use accessibility services already see Crow's semantics. |

## 10. Slices

| Slice | What |
|---|---|
| B1 | `crow-ui`: `AgentBridge` with `snapshot`, `query`, `act` (all §3 actions but `waitUntil`), refs, resolution, marks, `allow`, `changeOrigin`. `crow-ui-test`: `agentBridge()`, `assertAgentReady`. Docs page, `crow-core` and `crow-testing` skills. Tests: resolution, ambiguity, refusal, secrets, idempotence, every behavior in `crow-ui`, M3 and Lens. |
| B2 | `tools`, `call`, `subscribe`. `crow mcp` semantic mode. A showcase demo with a real model (an OpenRouter key from settings) operating a real screen, recorded on a device. |
| B3 | `waitUntil` and plans. A demo with a timed instruction. |
| B4 | AppFunctions adapter, after a spike on a device. |

B1 doesn't depend on Raven. Raven R2 uses B2.

## Open questions for review

1. **`changeOrigin()` as an ambient read** vs. a `details` parameter on every callback. Ambient keeps every `*Base` signature, works for custom components, and costs a thread-local; a parameter is explicit but breaks every callback and every design system. Draft: ambient.
2. **Lazy lists.** `scrollTo` changes what a person sees. Should it be allowed without `allow`, or should `query(within)` read items from the list's data instead? Crow's lazy DSL knows item keys but not their text until composed.
3. **Menus and closed popups.** Their items don't exist until open. Draft: `press(itemText)` opens the menu, reads, picks; `query` reports `closed` with a note. Alternative: `semantics { items { … } }` for apps that want closed choices listed.
4. **Plans across process death.** Draft: no, they end with the window. A durable "do X at 9:00" belongs in `crow-agent` with `crow-system` alarms, not in the UI bridge.
5. **Kind vocabulary.** ui-sdk's component names vs. Android roles. Draft: the table in §2, close to both.

## Credits

ui-sdk's agent bridge (https://ui-sdk.dev/docs/agents): `snapshot`, `query`, `act`, `subscribe`, the step shape, label resolution with ambiguity errors, the three marks, `allow`, `source` on changes. Credit goes in ACKNOWLEDGMENTS.md with B1.
