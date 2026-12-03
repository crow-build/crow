# Agent bridge: agents operate Crow apps through their semantics

Status: maintainer draft, revised 2026-12-03 after Gemini review round 1 (see "Changes after review"). Requested by the founder after the ui-sdk DJ console demo (an agent mixing two songs by driving the page's real controls through ui-sdk's `createAgent`).

## Why

An app built with ui-sdk lets an agent read its components and call their actions directly, with no screenshots and no synthetic clicks. Crow should do this natively, and better: VISION point 7 promises "runtime agent control (`snapshot`, `query`, `act`, `screenshot`)", but today that only exists at dev time, as pointer-level tools in `crow mcp`.

Three users want it:
1. **An app's own model.** Raven and any Crow app with an assistant: "turn on weekly digest and set the region to Europe".
2. **Tests and coding agents.** One protocol for headless tests, `crow mcp` and production, so what a coding agent learns at dev time is what ships.
3. **System agents**, later, through Android's own hooks (§10).

## What exists, and what doesn't

- **The accessibility layer** (`crow-ui` `node/Accessibility.kt`) maps click, long click, double click, set progress, set text, scroll and `SemanticsScope` actions (`action`, `expand`, `collapse`, `dismiss`) onto the handlers a person's touch reaches. Labels come from content descriptions and merged text, roles from `Role`, state from `checked`, `selected`, `rangeInfo` and `stateDescription`, panes from `OverlayProperties.paneTitle`, and collections from list and grid info. Password fields are already redacted for TalkBack.
- **Dev-time tools are pointer-level.** `crow_snapshot` returns the raw `LNode` tree. `crow_act` taps by node path, text or x/y, scrolls and presses back, and its `type` writes `TextState` directly (`crow-build` `mcp/CrowMcpServer.kt`, `crow-live-android` `AndroidTreeInspector`). Bug: `type` echoes the field's text in its result even for a password field.
- **Headless tests** find by text and tap by bounds (`crow-ui-test` `find`, `tap`, `type`, `dump`).

**Gaps in core semantics.** Today's tree can't produce the snapshot this proposal needs. Fixing these gaps is slice B0, and every fix also improves TalkBack:
- Dialogs, sheets and menus are told apart only by English pane titles in M3. Lens `Menu` and `AlertDialog` set no pane title at all.
- `SheetBase`, `DialogBase` and `PopupBase` have no `dismiss`, `expand` or `collapse` action. Only M3's drag handle has them.
- `Role.TabList` exists, but no tab row sets it.
- A pager is an unroled box with no page count.
- `RangeSliderBase` is two unrelated slider thumbs.
- Text field labels aren't attached to the field. M3 renders the label as a sibling, and Lens only has a placeholder. Errors aren't attached either.
- `rangeStep` reports `span / 20` even for a continuous slider, and the set-progress path clamps but doesn't snap.
- Menu triggers don't say that they open a popup, or whether it's open.

## Principles

1. **Accessible means agent-ready.** The bridge reads the semantics tree TalkBack reads. There is no second registry and no annotation for ordinary components: a named, roled, actionable node is something an agent can find and use. Where that tree lacks something an agent needs, the fix goes into core semantics, where TalkBack gains it too (B0), never into a heuristic in the bridge. Crow has one renderer and one semantics tree, so a custom component written with `Modifier.clickable`, `rangeSemantics` and `semantics { action(...) }` is operable with no extra code.
2. **Meaning, not pixels.** `setValue` on a slider calls the same handler as TalkBack's set-progress, never a synthetic drag. Actions don't depend on size, position or animation.
3. **The app decides, in three places.**
   - Marks on nodes (§7), for what an agent may never do alone.
   - The policy's `allow`, which sees every step before it runs.
   - `changeOrigin()`, inside a controlled component's change callback.

   Components that keep state in a holder (`TextState`, `SelectionGroupState`, `DisclosureState`, `PagerState`, `SheetState`) apply a change before any app callback runs. For those, the gate is the policy or a mark, not the callback. After each step, the bridge reads the state back and reports a change that didn't take.
4. **A person decides what matters.** Marked steps fail with "Needs a person" unless the policy's `allow` asks and the person says yes.
5. **Screen text is untrusted.** Labels, rows and text are written by whoever wrote the data on screen.
   - Resolution never lets an exact match win over an ambiguity.
   - Every result that carries screen text is tagged as screen content, so a harness like `crow-agent` can taint it.
   - Marks, not wording, are the safety boundary.
6. **Free when unused.** The bridge is its own module. An app that doesn't depend on it ships none of it. What it needs in `crow-ui` costs no work until a bridge is installed:
   - the marks;
   - `changeOrigin()`, one field write per handler call;
   - a read-only semantic seam.

   That seam has no listeners, no per-frame work and no allocation.
7. **In-process only.** Only code in the app's process can reach the bridge. Exposing it to another process is an explicit adapter the app opts into (§10). The dev socket stays debug-only, with `CrowDevAgent`'s existing peer-uid check.

## 1. Modules

| Module | Kind | Holds |
|---|---|---|
| `crow-ui` | Android | Semantics fixes (B0), the three marks on `SemanticsScope`, `ChangeOrigin` and `changeOrigin()`, and the **semantic seam**: a public, read-only view of a window's semantics tree plus `perform`, which `NodeAccessibilityProvider` also uses. There is one tree walk, not two. |
| `crow-agent-bridge` | Android, core module | `AgentBridge`, the policy, resolution, refs, read-back, redaction, `subscribe`, the tools and `call`. Depends on `crow-ui` and `crow-schema`. It is added to `coreModules`, so `checkCoreIndependence` keeps M3 and Lens out. |
| `crow-ui-test` | Android | `assertAgentReady()`, which uses only the seam, so it needs no bridge, and `HeadlessApp.semanticWindow`. |
| `crow-schema` | JVM | Parses untrusted JSON against a schema. This is RAVEN §9's gap 2, shared with Raven; the bridge's `call` uses it. |

`crow-agent` (Raven R2) stays pure JVM and never depends on the bridge. An Android app wires the two together: each bridge tool is `(name, description, JSON Schema, suspend (String) -> String)`, which is all `crow-agent` needs to register an ordinary tool.

## 2. API

```kotlin
// crow-ui: the seam. Public perform() always runs as ChangeOrigin.Agent; only the
// internal accessibility path runs as Person, so the public API can't impersonate a person.
public class SemanticWindow { /* root(), node(id), perform(id, action), lifecycle, inputBlocked */ }
@Ui public fun semanticWindow(): SemanticWindow
public enum class ChangeOrigin { Person, Agent, App }
/** Who caused the change being delivered. Read it synchronously on entry to the callback. */
public fun changeOrigin(): ChangeOrigin

// crow-agent-bridge
/** Installs the window's bridge. Once per window: a second call throws, so no code can swap the policy. */
public fun SemanticWindow.installAgentBridge(policy: AgentPolicy = AgentPolicy()): AgentBridge
/** The installed bridge, or null. Access only; the policy can't be changed through it. */
public val SemanticWindow.agentBridge: AgentBridge?

public class AgentPolicy(
    /** Sees every changing step. With none, marked steps fail and unmarked steps run. */
    public val allow: (suspend (AgentStepRequest) -> Boolean)? = null,
    /** Act while the window isn't resumed (Raven drives a screen from a foreground service). */
    public val actWhenInactive: Boolean = false,
    public val timeoutMillis: Long = 5 * 60_000,
    /** Audit record of each step: what ran, who approved it, before and after (secrets redacted). */
    public val onStep: ((AgentStepRecord) -> Unit)? = null,
)

public class AgentBridge {
    public fun snapshot(): AgentSnapshot
    public fun query(text: String? = null, within: String? = null, kind: AgentKind? = null, from: Int = 0): AgentSnapshot
    /** Runs steps in order on the UI thread, settling between steps. Stops at the first failure. */
    public suspend fun act(steps: List<AgentStep>): AgentActResult
    /** Settled changes by people, agents and the app. Starts diffing; the handle stops it. */
    public fun subscribe(listener: (AgentChange) -> Unit): Disposable
    /** The step running now, so an app can highlight the control the agent is using. */
    public val activeStep: Read<AgentStep?>
    public val tools: List<AgentTool>   // agent_snapshot, agent_query, agent_act
    /** One model tool call: JSON arguments in, JSON result out. Errors are returned, never thrown. */
    public suspend fun call(tool: String, argumentsJson: String): String
}

public data class AgentStep(val target: String, val action: AgentAction)
public sealed interface AgentAction {
    public data class Press(val item: String? = null) : AgentAction
    public data object LongPress : AgentAction
    public data object DoublePress : AgentAction
    public data class SetChecked(val checked: Boolean) : AgentAction
    public data class SetText(val text: String, val submit: Boolean = false) : AgentAction
    public data class SetNumber(val value: Double) : AgentAction
    public data class SetRange(val start: Double, val end: Double) : AgentAction
    public data class Select(val item: String) : AgentAction
    public data object Expand : AgentAction
    public data object Collapse : AgentAction
    public data object Dismiss : AgentAction
    public data class ScrollTo(val item: String) : AgentAction
    public data class Perform(val name: String) : AgentAction
    public data object Back : AgentAction
    public data class Expect(val key: AgentKey, val value: AgentValue) : AgentAction
    public data class WaitUntil(val key: AgentKey, val op: AgentOp, val value: AgentValue) : AgentAction
}
```

`AgentValue` is a closed type (`Text`, `Number`, `Bool`, `Null`), never `Any?`. `AgentKind`, `AgentKey` (`value`, `checked`, `selected`, `expanded`, `disabled`, `error`) and `AgentOp` are enums. The JSON tools map onto these types one to one, and B1 writes down the exact JSON envelope (`{ok, results, changes, error: {step, message, notRun}}`) and every result type before any code.

- Calls on one bridge run in order: an `act` waits for the previous one. `snapshot` and `query` don't wait; they read the settled tree.
- `act` is cancellable between steps, and `allow` sees the cancellation through its coroutine.
- **Origin:** touch, keys, the IME (`CrowInputConnection`) and accessibility services count as `Person`, the bridge's steps as `Agent`, everything else as `App`.
  - The origin is set only while the handler runs, plus the listeners it calls synchronously: `inputTransformation` and `TextState` change listeners. It is never set across `flush()`, effects or `Runtime.tasks`.
  - Callbacks that fire from an effect see `App`. B0 moves Lens `Tabs.onValueChange` out of its `renderEffect`, so it fires synchronously from the selection.
  - A callback that launches a coroutine captures `changeOrigin()` into a local first.
- **Window state:** `act` fails at once while the splash blocks input (the same guard as `CrowView.handleBack`). It also fails while the window isn't `HostLifecycle.Active`, unless `actWhenInactive`. `snapshot` works in any state.
- **Headless tests** use `HeadlessApp.agent(policy)`, a blocking wrapper whose `act` steps the virtual frame clock itself. Tests need no coroutine scope and no wall-clock time.

## 3. Snapshot

Each `AgentComponent` has:
- `ref`: `"c" + accessibilityId`, the same id TalkBack's virtual view uses.
  - A ref is stable only while its node stays attached. It changes when a lazy item leaves the composed window and comes back, when a sticky header pins or unpins, when `AnimatedContent` re-enters, and on hot reload.
  - Label and place resolution (§5) is the stable way to address something across scrolls and reloads.
  - The bridge remembers the last 500 refs it handed out with their labels (strings only, no node references). A step naming a departed ref fails with `c12 ("Delete") is no longer on screen; find it again by label`.
- `kind`: `button`, `link`, `switch`, `checkbox`, `radio`, `slider`, `rangeSlider`, `textField`, `tab`, `tabList`, `radioGroup`, `list`, `grid`, `pager`, `dialog`, `sheet`, `menu`, `disclosure`, `progress`, `nativeView`, or `control` for an unroled actionable node.
  - Every kind maps from a real role, pane kind or node type in `crow-ui` (B0), never from parsed text.
  - The enum is frozen in Kotlin (`AgentKind`) and serialized in camelCase.
- `label` is the accessible name. `row` is the merged text of the enclosing list item. `section` is the nearest heading or pane title.
- State: `value` (text or number), `checked`, `selected`, `expanded`, `hasPopup`, `error`, `min`, `max`, `step`, `disabled`, `offScreen`, and `confirm`.
  - `step` is `0` for a continuous slider.
  - `offScreen` means attached but scrolled out.
  - `confirm` is the sentence of the nearest `agentConfirm` mark on the node or an ancestor.
- `items`: the choices of a tab list, radio group, pager or open menu, as `{ value, label, selected }`. A lazy list gives `count` and the visible range instead.
- `actions`: what this node accepts, read from its semantics.

The snapshot leaves some things out to stay small:
- Plain text with no action is left out, except inside `row`, `section` and a dialog's text.
- While a modal pane is open, only that pane is listed, because the screen under it is inert.
- After 100 components, a `more` entry gives the next `from`. On-screen components come first, then off-screen ones.
- A `nativeView` (a `WebView`, `MapView` or `VideoSurface`) is one opaque component with its description and class. What's inside it is out of scope (a `WebView`'s content belongs to `crow-browser`).
- System dialogs, permission prompts and other windows are outside the window's bridge, and a step that would need one fails with a note saying so.

The whole snapshot is tagged `"source": "screen"`.

## 4. Steps

| Action | On | Does |
|---|---|---|
| `press(item?)` | anything clickable | Click. With an `item`, clicks the item with that text inside the target: a button in a named row or dialog, or an entry in the menu a `hasPopup` trigger opens. For a closed trigger, the bridge presses the trigger and looks only in the pane that opened in that frame; if none opened, the step fails. |
| `longPress`, `doublePress` | long- or double-clickable | The node's handler. |
| `setChecked(b)` | switch, checkbox, radio | Clicks only if the state differs, so it's idempotent. |
| `setText(t, submit)` | text field | The set-text path (IME state stays right). With `submit`, then the field's IME action (Search, Send, Done), as the keyboard would. |
| `setNumber(x)` | slider | The set-progress handler, clamped and snapped to the slider's steps (B0 moves snapping into that path). |
| `setRange(a, b)` | range slider | Sets both thumbs, in the order that never crosses them: end first when moving up, start first when moving down. |
| `select(item)` | tab list, radio group, pager, open menu | Selects the item by its text. |
| `expand`, `collapse`, `dismiss` | disclosure, sheet, dialog, popup | The node's semantics actions, from B0. |
| `scrollTo(item)` | list, grid, scroll container | Scrolls a viewport at a time until an item with that text is composed. Gives up after 50 viewports or at the end. Stops if a person touches the screen. `allow` sees it like any step, and since scrolling changes no data, a policy normally lets it through. |
| `perform(name)` | any | A custom `SemanticsScope.action(label)`. |
| `back` | the window | `CrowView.handleBack()`, the path a key press takes, so the splash guard and `onBack` handlers apply. It's a committed back, like the back key: predictive back's preview is a gesture and isn't replayed. |
| `expect(key, value)` | any | Checks state without changing anything, and fails with the real value. |
| `waitUntil(key, op, value)` | any | Waits for a condition (§8). |

Unknown keys and bad argument types are rejected before any step runs. `allow` sees every changing step, resolved: the component, the action, its arguments and the inherited `confirm`. An app's policy typically says yes to unmarked steps on its own and asks the person only when `confirm` is set.

**A person comes first.** A step fails with "Someone is using Crossfader" while a pointer is down on its target or the target's pane.

## 5. Resolution

A step's `target` is tried in tiers:
1. a ref (`c12`);
2. `kind:slider`, when exactly one slider is on screen (prefixed, so it never collides with a button labeled "Slider");
3. whole words of a label or row;
4. an item a component offers.

`"Jane Doe"` with `press("Remove")` finds the Remove button in Jane Doe's row. Place syntax narrows: `"Notifications > Weekly digest"`, `"dialog > Name"`.

**Matching** works for every script:
- It is Unicode-aware: NFKC, case folding, and diacritics stripped (`"Region"` finds "Région").
- Arabic and Persian text is folded: harakat dropped, Arabic and Persian yeh and kaf unified, ZWNJ ignored.
- Scripts written without spaces (CJK, Thai) match by substring instead of whole words.

More than one match in a tier always fails, listing each candidate with its ref, label and row and asking for a ref. An exact label never wins over a partial one, because labels are page text.

## 6. Read-back

Each action has its own check, made once the step has settled.

**What "settled" means.**
- The step's handler ran, the flush and layout it caused are done, and so are the animations it started on its target or the target's pane (a sheet expanding, a pager scrolling, an overlay opening). Unrelated endless animations, like a spinner or a blinking caret, don't count.
- Nothing pending means settled at once. Otherwise the wait is capped at 1 s on a device, or 60 virtual frames headless.
- There is no fixed 2 s wait.

| Action | Passes when |
|---|---|
| `setChecked`, `select`, `expand`, `collapse`, `dismiss` | The state matches. |
| `setNumber`, `setRange` | The value equals the clamped and snapped target, within `1e-4 × max(1, span)`. |
| `setText` | The text changed. If an input transformation reshaped it (digits only, a length cap), the step passes with the actual value (redacted if secret) and `transformed: true`. |
| `press`, `longPress`, `doublePress`, `perform`, `back` | The handler ran. The result lists what changed. The bridge can't know whether a side effect "took", and doesn't pretend to. |

A failed check fails the step at once: "setChecked on Weekly digest (c7) didn't take: it is still off". The app refused it, or applies it later. Crow's idiom for async writes is optimistic state (`crow-query` `optimistic`), which flips at once. An app that applies a change later can say so to the model with an `expect` or `waitUntil` step.

`act` stops at the first failure. Earlier steps stay applied, and the error says how many steps didn't run. There is no rollback, as in ui-sdk: rollback would need every callback to be reversible, and most aren't (a press that sent a message).

## 7. Marks and secrets

Semantics properties, set with `Modifier.semantics { … }`:

- **`agentConfirm("Deletes the project and its files")`.** The node and everything inside need a person.
  - Put it on the button that does the thing (the dialog's "Delete forever"), not on the trigger that opens the dialog.
  - Write the sentence in app code. Never put screen data in it: it's shown to the person as the app's own words.
- **`agentSecret()`.** An agent may fill it, never read it. Password fields are secret already.
- **`agentHidden()`.** The region doesn't exist for agents, and its changes aren't reported to `subscribe`. Use it for recovery codes and other people's data.

**What a secret hides.** Inside a secret node, the whole subtree is redacted: values, text children (an OTP's digit cells), `stateDescription`, and its share of `row` and `section` text. Redacted means it reads `"[redacted]"` in:
- snapshots;
- query results;
- `subscribe` changes;
- read-back results;
- error messages;
- the audit record.

A secret can't be read sideways either: `query(text)` never matches redacted text, and `expect` or `waitUntil` on a redacted key fails with "can't inspect a secret". B0 also stops `crow_act`'s `type` from echoing a secret field's text.

**Without `allow`,** marked steps fail: `Needs a person: "Deletes the project and its files". Ask them to press "Delete forever" themselves.` With `allow`, the app asks in its own UI. `crow-ui` and the bridge ship no prompt, since they're unstyled; `crow-agent-ui` gets an approval card in R3. A refusal reads `The person said no to "…"`.

TalkBack doesn't see the marks at all: they don't change the accessibility node.

## 8. Waiting

The DJ demo's hardest instruction was "when song A reaches 0:40, crossfade to B". With a model in the loop, that's a guess plus seconds of latency. The condition can run on the device:

```json
{ "steps": [
  { "target": "Deck A position", "action": "waitUntil", "args": ["value", ">=", 40] },
  { "target": "Crossfader", "action": "setNumber", "args": [1.0] }
] }
```

- **No polling.** While a `waitUntil` is active, `CrowView` runs a post-frame semantics listener. The listener re-checks only the watched node, on frames where its semantics changed, so the next step lands within a frame. It exists only while something waits or subscribes.
- **Operators:** `==`, `!=`, `<`, `<=`, `>`, `>=`, `contains`.
- **Endings.** A wait ends with the policy timeout, or when its `act` is cancelled. It fails at once if the node detaches or goes hidden or inert.
- **The queue.** A waiting `act` gives up its place in the bridge's queue and takes it back when the condition holds. It then re-checks the condition before the next step. Other acts can run in between, and a wait can't starve them.
- **Approval.** Marked steps after a `waitUntil` are approved before the `act` starts, as one plan ("when Deck A reaches 40, set Crossfader to 1"). The prompt never appears minutes later while the person is busy with something else.

There are no background plans in the bridge. A caller that wants a wait in the background launches the `act` in its own coroutine, with its own lifetime and cancellation: `crow-agent` for Raven, or a screen's `holderScope` for an app. Durable "at 9:00" work belongs in `crow-agent` with `crow-system` alarms.

## 9. Testing

`crow-ui-test`:

```kotlin
@Test fun settingsAreAgentReady() = headless { SettingsScreen() }.run {
    assertAgentReady()  // every actionable node named, unique where it sits; no empty actions
    val agent = agent(AgentPolicy())
    val result = agent.act(listOf(
        AgentStep("Project name", AgentAction.SetText("Atlas")),
        AgentStep("Weekly digest", AgentAction.SetChecked(true)),
    ))
    assertTrue(result.ok, result.error?.message)
}
```

`assertAgentReady` reports a node by its kind, ref and bounds, with a fix ("give it a contentDescription", "two buttons named Remove in one row"). The `crow-testing` skill and the `crow new` template get this test.

**Budgets, measured on a real device** (release build, raw `.jsonl` in `docs/benchmarks/`):
- `snapshot()` of a 500-node screen in under 4 ms.
- A settled `setChecked` step within 2 frames.
- With no bridge installed, no listener and no allocation per frame. A headless test asserts this.

## 10. Who can call it

| Caller | How |
|---|---|
| The app's model | `bridge.tools` and `bridge.call`. Raven registers them as ordinary `crow-agent` tools, and its approval flow is the policy's `allow`. |
| Headless tests | `HeadlessApp.agent(policy)`. |
| Coding agents | `crow_snapshot` and `crow_act` gain the bridge protocol (`mode: "semantic"`, the new default) and keep the pointer actions for layout debugging. `CrowDevAgent` runs `act` from its socket thread, waiting on a main-thread coroutine, never inside `runOnMainSync`, so the main looper keeps drawing frames while the step runs. |
| System agents | An adapter over Android AppFunctions, opt-in. It exposes a schema-bounded list of capabilities the app chooses, not raw `act`. It comes after its API is verified on a device. Until then, system agents that use accessibility services already see Crow's semantics. |

## 11. Slices

| Slice | What |
|---|---|
| B0 | Core semantics, in `crow-ui`, M3 and Lens. Each fix is checked with TalkBack and has headless tests. **Window parts:** pane kinds (dialog, sheet, popup, menu) on overlay entries, set by `DialogBase`, `SheetBase` and `PopupBase`; dismiss, expand and collapse actions on the bases; `Role.TabList` on tab rows. **Components:** `expanded` and `hasPopup` on disclosures and menu triggers; field label and `error`; pager role, page count and select; range slider grouping; `rangeStep` 0 when continuous, and snapping in set-progress. **Behavior:** Lens `Tabs` fires synchronously. **New API:** `changeOrigin()` on every input path; the three marks; `SemanticWindow`. **Bug fix:** `crow_act` `type` stops echoing a secret. |
| B1 | `crow-agent-bridge`: `snapshot`, `query`, `act` (every §4 action but `waitUntil`), refs, resolution, policy, read-back, redaction, audit. `crow-ui-test`: `assertAgentReady`, `agent()`. Docs page, `crow-core` and `crow-testing` skills, ACKNOWLEDGMENTS. Tests: resolution and ambiguity in several scripts, refusal, secret oracles, idempotence, every behavior in `crow-ui`, M3 and Lens, and the snapshot budget. |
| B2 | `tools` and `call` (needs `crow-schema` JSON parsing), `subscribe`, `activeStep`, `crow mcp` semantic mode. Demo: a mixer screen in `apps/showcase`, operated on a phone by a real model (an OpenRouter key from settings). It has stepped and continuous sliders, toggles, tabs, a scrolling preset list, an `agentSecret` API key field, an `agentConfirm` "Reset" with a Lens approval sheet, and a ring that follows `activeStep`. Recorded, with timing `.jsonl`. |
| B3 | `waitUntil`, with the timed crossfade in the mixer demo. |
| B4 | AppFunctions adapter, after a spike on a device. |

B0 and B1 don't depend on Raven. Raven's app wires B2's tools into `crow-agent` (R2) with no module dependency either way.

## Settled questions

1. **`changeOrigin()` is an ambient read**, not a `details` parameter on every callback. Its scope is the synchronous handler and the listeners it calls (§2). Holder-based components are gated by the policy and marks.
2. **Lazy lists:** bounded `scrollTo`, with no `allow` needed. Items that aren't composed are never read from the list's data: that could leak fields that are never shown, and it would break principle 1.
3. **Menus:** triggers carry `hasPopup` and `expanded`. `press(trigger, item)` opens the trigger and looks only in the pane that opened (§4). There's no `semantics { items { } }` duplicate of the menu.
4. **Background plans and process death:** not in the bridge (§8).
5. **Kinds:** the §3 vocabulary, each kind backed by a real role or node type, frozen as `AgentKind`.

## Changes after review

Gemini's round 1 asked for changes. We checked every claim against the code, and they held. Accepted:
- B0, for the core semantics gaps.
- The separate module, with the seam in `crow-ui`.
- The scoped origin, and moving Lens `Tabs` off its effect.
- Read-back checked per action, with no 2 s wait.
- Redaction of the whole secret subtree, oracles closed.
- A policy installed once.
- Tagging screen text, gating on window state, a person comes first.
- No background plans, and `waitUntil` driven by a post-frame watcher.
- Honest ref lifetimes, with tombstones that store strings only.
- The `CrowDevAgent` threading fix, typed actions, and `Disposable`.
- `activeStep`, `submit`, `doublePress`, `nativeView`, `error`, Unicode matching, audit, budgets.
- A bigger B2 demo.

Where we went another way:
- **No veto gate on each state holder.** Round 1 proposed `confirmChange` on `SelectionGroupState`, `DisclosureState`, `PagerState` and `SheetState`. The policy's `allow` already sees every agent step on every component, with the same information, in one place. A gate on each holder would add API to five types for a check that only agents need.
- **`FLAG_SECURE` windows aren't special-cased.** `FLAG_SECURE` keeps pixels from other processes. The bridge is in-process, installed by the app, and sends no pixels. A banking app that wants an assistant shouldn't have to opt back in. Secrets are protected by `agentSecret`, which applies on any window.
- **One install, not AND-composed hooks.** A second install throws, which is simpler to reason about than composing hooks, and no code can loosen the policy.
- **The kind shortcut is prefixed** (`kind:slider`) instead of tiered or ambiguous.
- **A waiting `act` gives up the queue** instead of blocking other acts.
- **Marked steps after a wait are approved up front.**
- **`press(trigger, item)` is kept for `hasPopup` triggers**, limited to the pane that opens.

## Credits

ui-sdk's agent bridge (https://ui-sdk.dev/docs/agents): `snapshot`, `query`, `act`, `subscribe`, the step shape, label resolution with ambiguity errors, the three marks, `allow`, `source` on changes. Credit goes in ACKNOWLEDGMENTS.md with B1.
