# Agent bridge: agents operate Crow apps through their semantics

Status: maintainer draft, approved by Gemini 2026-12-03 after four review rounds (round 4: approve with nits, folded in) (see "Changes after review"). Requested by the founder after the ui-sdk DJ console demo (an agent mixing two songs by driving the page's real controls through ui-sdk's `createAgent`).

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
- Menu triggers don't say that they open a popup, or whether it's open. Lens `Menu`, Lens `Popover` and M3 `DropdownMenu` all wrap `PopupBase`, so nothing tells a menu from a popover.
- `PagerState` knows only a page count, and unmounted pages have no text.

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
   - Every result that carries screen text is tagged as screen content, so a harness like `crow-agent` can taint it. That covers snapshots, `query` results, `act` results and `subscribe` changes.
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
| `crow-agent-bridge` | Android, core module | `AgentBridge`, the policy, resolution, refs, read-back, redaction, `subscribe`, the tools and `call`. Depends on `crow-ui` and `crow-schema`. It is added to `coreModules`, so `checkCoreIndependence` keeps M3 and Lens out, and to `publishedModules`, so it gets an ABI dump and a BOM entry. |
| `crow-ui-test` | Android, test artifact | `assertAgentReady()` (uses only the seam), `HeadlessApp.semanticWindow`, and `HeadlessApp.agent()`. It depends on `crow-agent-bridge`. That costs nothing at runtime, because only tests pull it in. The bridge never depends on `crow-ui-test`, which carries Robolectric. |
| `crow-live-android` | Android, debug only | Depends on `crow-agent-bridge` for `crow mcp`'s semantic mode (B2). |
| `crow-schema` | JVM | Parses untrusted JSON against a schema. This is RAVEN §9's gap 2, shared with Raven; the bridge's `call` uses it. |

`crow-agent` (Raven R2) stays pure JVM and never depends on the bridge. An Android app wires the two together: each bridge tool is `(name, description, JSON Schema, suspend (String) -> String)`, which is all `crow-agent` needs to register an ordinary tool.

## 2. API

```kotlin
// crow-ui: the seam. The handle is ordinary API; everything that reads raw nodes or acts is
// behind @CrowSemanticsSpi (RequiresOptIn, level ERROR), so app code can't reach it by accident
// and it stays out of crow-ui's stability promise. SemanticNode, SemanticAction and SemanticFrame
// carry the same annotation. The ABI dump still lists them, as it does @InternalUiTestApi.
public class SemanticWindow {
    @CrowSemanticsSpi public fun root(): SemanticNode            // raw: includes hidden, secret and inert nodes, flagged
    @CrowSemanticsSpi public fun perform(id: Int, action: SemanticAction): Boolean  // always as ChangeOrigin.Agent
    @CrowSemanticsSpi public fun watch(listener: (SemanticFrame) -> Unit): Disposable  // post-frame, §8
    @CrowSemanticsSpi public val inputBlocked: Boolean
    @CrowSemanticsSpi public val activePointers: Int
}
@Ui public fun semanticWindow(): SemanticWindow
public enum class ChangeOrigin { Person, Agent, App }
/** Who caused the change being delivered. Read it synchronously on entry to the callback. */
public fun changeOrigin(): ChangeOrigin

// crow-agent-bridge
/**
 * Installs the window's bridge for as long as the calling owner lives; it uninstalls on cleanup,
 * so hot reload and remounts work. A second install while one is live throws: no code swaps the policy.
 */
@Ui public fun installAgentBridge(policy: AgentPolicy = AgentPolicy()): AgentBridge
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

- **What single install protects.** It stops one part of the app from replacing or loosening another's policy by accident. It is not a defense against hostile code in the same process, which could reach the SPI anyway.
- **Bridges that aren't installed.** `crow mcp`'s dev agent and a headless test with no installed bridge each make a private bridge. A private bridge isn't installed, so the app's own install still works. It has no `allow`, so marked steps fail. When the app has installed a bridge, both use that one and its policy.
- Calls on one bridge run in order: an `act` waits for the previous one. `snapshot` and `query` don't wait; they read the settled tree.
- `act` is cancellable between steps, and `allow` sees the cancellation through its coroutine.
- **Origin:** touch, keys, the IME (`CrowInputConnection`) and accessibility services count as `Person`, the bridge's steps as `Agent`, everything else as `App`.
  - B0 wraps every person path, including the indirect ones:
    - the IME's `endBatchEdit` commit;
    - posted touch runnables (long press, the delayed single click);
    - the accessibility text, selection and scroll actions, which bypass `invokeHandler` today;
    - the platform back callbacks.
  - `CrowView.handleBack()` itself sets no origin, so an app calling it stays `App` and the bridge's `back` runs as `Agent`.
  - The origin is set only while the handler runs, plus the listeners it calls synchronously: `inputTransformation` and `TextState` change listeners. It is never set across `flush()`, effects or `Runtime.tasks`.
  - Callbacks that fire from an effect see `App`. B0 moves Lens `Tabs.onValueChange` out of its `renderEffect`, so it fires synchronously from the selection.
  - A callback that launches a coroutine captures `changeOrigin()` into a local first.
- **Window state:** `act` fails at once while the splash holds the window. That covers both `CrowView.splashBlocksInput` and an API 31+ `SplashHold`, which holds drawing before the splash controller exists. It also fails while the window isn't `HostLifecycle.Active`, unless `actWhenInactive`. `snapshot` works in any state.
- **Headless tests** use `HeadlessApp.agent()`.
  - It runs the bridge's coroutine on the headless main looper and steps `frame()` until the act finishes, so tests need no coroutine scope and no wall-clock time.
  - The blocking `act` fails at once, with a pointer to `start`, if the act would need the test to do something meanwhile: an `allow` that suspends, or a wait.
  - `agent.start(steps)` returns a handle instead. The test taps the approval sheet or changes state between `frame()` calls, then calls `handle.result()`.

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
  - A pager's item values are page indexes. Labels come from an optional page-label semantics B0 adds, because unmounted pages have no text.
  - `select` on a pager takes an index or a label.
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
| `press(item?)` | anything clickable | Click. With an `item`, clicks the item with that text inside the target: a button in a named row, an open dialog or an open menu. A closed menu is two steps, `press("More")` then `press("Delete")`, because its items, and their marks, don't exist until it opens. |
| `longPress`, `doublePress` | long- or double-clickable | The node's handler. |
| `setChecked(b)` | switch, checkbox, radio | Clicks only if the state differs, so it's idempotent. |
| `setText(t, submit)` | text field | The set-text path (IME state stays right). With `submit`, then the field's IME action (Search, Send, Done), as the keyboard would. |
| `setNumber(x)` | slider | The set-progress handler, clamped and snapped to the slider's steps (B0 moves snapping into that path). |
| `setRange(a, b)` | range slider | One atomic set through the range semantics B0 adds to `RangeSliderBase`. The app's range callback fires once with the final range, never with a made-up intermediate one. `a > b` is rejected. |
| `select(item)` | tab list, radio group, pager, open menu | Selects the item by its text. |
| `expand`, `collapse`, `dismiss` | disclosure, sheet, dialog, popup | The node's semantics actions, from B0. |
| `scrollTo(item)` | list, grid, scroll container | Scrolls a viewport at a time until an item with that text is composed. Gives up after 50 viewports or at the end. Stops if a person touches the screen. `allow` sees it like any step, and since scrolling changes no data, a policy normally lets it through. |
| `perform(name)` | any | A custom `SemanticsScope.action(label)`. |
| `back` | the window | `CrowView.handleBack()`, the path a key press takes, so the splash guard and `onBack` handlers apply. It's a committed back, like the back key: predictive back's preview is a gesture and isn't replayed. |
| `expect(key, value)` | any | Checks state without changing anything, and fails with the real value. |
| `waitUntil(key, op, value)` | any | Waits for a condition (§8). |

Unknown keys and bad argument types are rejected before any step runs. `allow` sees every changing step, resolved: the component, the action, its arguments and the inherited `confirm`. An app's policy typically says yes to unmarked steps on its own and asks the person only when `confirm` is set.

**After a suspending `allow` says yes,** the screen may have changed while the person read the prompt, and the approval sheet itself may still be closing.
- The bridge first settles what started during `allow`, by the same rules as §6, so the sheet's exit finishes.
- It then checks the target again: still attached, enabled and not inert, with no pointer down.
- If any check fails, the step fails and says what changed. The approval is spent; it doesn't carry over to a retry.
- B0 also makes `SheetBase` release the screen under it as soon as it starts hiding, as `DialogBase` already does when it closes. A closing sheet then blocks nothing.

**A person comes first.** A step fails while any pointer is down on the window or a back gesture is in progress.
- `CrowView.dispatchTouchEvent` tracks this, so it also sees touches an embedded native view consumes, and drags and pinches that clear `pressed`.
- The error names the target ("Someone is using Crossfader") only when the touch is on it. Otherwise it reads "Someone is touching the screen".

## 5. Resolution

A step's `target` is tried in tiers:
1. a ref (`c12`);
2. `kind:slider`, when exactly one slider is on screen (prefixed, so it never collides with a button labeled "Slider");
3. whole words of a label or row;
4. an item a component offers.

`"Jane Doe"` with `press("Remove")` finds the Remove button in Jane Doe's row. Place syntax narrows, and each segment resolves by the same tiers: `"Notifications > Weekly digest"`, `"kind:dialog > Name"`. A `kind:` target never falls through to the label tiers: an unknown kind, or zero matches, fails.

Resolution reads the redacted view. Secret text matches nothing and never appears in a candidate list, so it can't be probed through resolution errors.

**Matching** works for every script:
- It is Unicode-aware: NFKC, case folding, and diacritics stripped (`"Region"` finds "Région").
- Arabic and Persian text is folded: harakat dropped, Arabic and Persian yeh and kaf unified, ZWNJ ignored.
- Scripts written without spaces (CJK, Thai) match by substring instead of whole words.

More than one match in a tier always fails, listing each candidate with its ref, label and row and asking for a ref. An exact label never wins over a partial one, because labels are page text.

## 6. Read-back

Each action has its own check, made once the step has settled.

**What "settled" means.**
- The step's handler ran, and the flush and layout it caused are done.
- The finite animations the step started have ended: a sheet expanding, a pager scrolling, an overlay opening.
  - **The capture window** runs from the handler through its flush and through the layout passes that follow, with any flush they trigger. It closes on the first frame that has no pending layout and starts no new animation.
  - The window has to span layout, because many springs start there. A sheet's first open only animates once `onSizeChanged` knows the anchors. `AnimatedContent` starts its enter slide at first measure, and `animateBounds` starts in `onPlaced`.
  - **The hook.** B0 adds an opt-in SPI to `crow-motion` (`@CrowMotionSpi`). It reports every `Animatable.animateTo`, including a retarget of a running spring, which never reaches `Driver.add`. `NodeAnimations` reports the same way.
  - **What the bridge tracks** is the set of animation instances touched in the window, until each one stops. Counting `Driver.add` calls would miss retargets. "Touched by this step" is the filter, so no node or pane link is needed.
  - Endless animations (a spinner, a looping phase, a blinking caret) run outside `Driver`, so they never count.
- Nothing pending means settled at once. There is no fixed wait.
- **The cap.** On a device: 3 s ÷ `Motion.timeScale`, at most 30 s. `timeScale` is `1 / animatorDurationScale`, so 10× slow animations get 30 s. A `timeScale` of 0 (animations off) means everything lands at once. Headless: 600 virtual frames, the same as `HeadlessApp.settle()`. Gentle springs finish well inside it.
- **When the cap runs out,** the check runs anyway. If it fails, the error says the target was still animating.

| Action | Passes when |
|---|---|
| `setChecked`, `select`, `expand`, `collapse`, `dismiss` | The state matches. |
| `setNumber`, `setRange` | The value equals the clamped and snapped target, within `1e-4 × max(1, span)`. |
| `setText` | The text equals the request, including when it already did, so the step is idempotent. If an input transformation reshaped it (digits only, a length cap), the step passes with the actual value and `transformed: true`. It fails only when the text is neither the request nor changed. On a secret field, the result is just "set" or "refused", never the value. "Refused" comes only from the edit being rejected: the field is disabled or read-only, or its input transformation or `maxLength` reverted the edit (B0 adds a `reverted` flag to `crow-runtime`'s `TextChange` so this needs no comparison). It is never computed by comparing the text with the request or with what the field held. |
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
- `subscribe` changes and an `act`'s `changes`, which are diffed over the redacted view, so a secret's value changing produces no entry at all;
- read-back results;
- error messages;
- the audit record.

A secret can't be read sideways either. `query(text)` and target resolution (§5) never match redacted text. `expect` or `waitUntil` on a redacted key fails with "can't inspect a secret". `setText`'s result can't tell whether the old value equaled the new one (§6). B0 also stops `crow_act`'s `type` from echoing a secret field's text.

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

- **A wait is a trigger.** `waitUntil` steps may only come first in an `act`. Mid-act waiting isn't needed, because each step already settles (§6). An `act` that starts with waits hasn't started yet: it doesn't hold the bridge's queue, so other acts run meanwhile.
- **Several leading waits all have to hold at once.** Their targets resolve when `act` is called, and a target that doesn't resolve fails the act then.
- **When the conditions hold,** the act joins the tail of the queue, so acts run in plain FIFO order. With an idle queue it runs on the next frame.
- **When its turn comes,** it re-checks the conditions. If they no longer hold, it leaves the queue and goes back to watching. A dip while it was queued doesn't matter; only the re-check at its turn does.
- **The deadline never resets,** so a flapping condition can't keep an act alive past its timeout.
- **No polling.** The wait uses `SemanticWindow.watch`, a post-frame listener. It re-checks only the watched nodes, on frames where their semantics changed, so with an idle queue the next step lands within a frame. The listener exists only while something waits or subscribes.
- **Operators:** `==`, `!=`, `<`, `<=`, `>`, `>=`, `contains`.
- **Waiting for appearance or disappearance (`waitFor`).** `waitUntil` resolves an existing target up front, so it cannot await text or a component that is not on screen yet (for example, a network reply or a loading banner disappearing). `waitFor(text?, kind?, absent = false)` follows the same §8 rules — leading steps only (combinable with `waitUntil`), non-resetting deadline, no polling (driven by `SemanticWindow.watch`), and no firing while a matching node is inert under a modal — while scanning `SemanticWindow.root()` with §5's Unicode/Arabic/Persian/CJK text folding so plain static text not listed in `AgentSnapshot` can be matched. Subtrees marked `agentSecret()` or `agentHidden()` are skipped completely. In live sessions (`crow dev --headless` / `CrowDevAgent`), wait deadlines can use wall time via the bridge's deadline-clock hook while `HeadlessApp.agent()` tests keep deterministic virtual time.
- **Endings.** A wait ends with the policy timeout, when its `act` is cancelled, or at once if a watched node detaches.
- **Under a modal.** A node that goes inert under a modal (a person opens a menu) keeps its state, so the wait keeps watching it. The wait doesn't fire while a watched node is inert: the steps after it would only hit inert targets. It fires when the modal closes, if the conditions still hold.
  - The seam flags inert nodes instead of omitting them, the way accessibility does, so the watcher can tell inert from detached.
- **Approval happens when a step runs, never up front.** Up front, the target may not exist yet (a dialog's button), and the screen may change underneath what the person approved. The `AgentStepRequest` says the step followed a wait and what it waited for, so the app can word its prompt ("You asked: when Deck A reaches 40, set Crossfader to 1. Do it now?"). The person-first rule (§4) keeps a step from firing under a person's finger.

There are no background plans in the bridge. A caller that wants a wait in the background launches the `act` in its own coroutine, with its own lifetime and cancellation: `crow-agent` for Raven, or a screen's `holderScope` for an app. Durable "at 9:00" work belongs in `crow-agent` with `crow-system` alarms.

## 9. Testing

`crow-ui-test`:

```kotlin
@Test fun settingsAreAgentReady() = headless { SettingsScreen() }.run {
    assertAgentReady()  // every actionable node named, unique where it sits; no empty actions
    val agent = agent()  // the screen's installed bridge, or a private one with no allow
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
| Headless tests | `HeadlessApp.agent()`. |
| Coding agents | `crow_snapshot` and `crow_act` gain the bridge protocol (`mode: "semantic"`, the new default) and keep the pointer actions for layout debugging. `CrowDevAgent` runs `act` from its socket thread, waiting on a main-thread coroutine, never inside `runOnMainSync`. The main looper keeps drawing frames while the step runs. The wait uses the bridge's timeout instead of the 15 s latch, and a closed socket cancels the act. |
| System agents | Through Android AppFunctions: functions the app chooses, not raw `act`, and not through the bridge ([APP-FUNCTIONS.md](APP-FUNCTIONS.md)). Until then, system agents that use accessibility services already see Crow's semantics. |

## 11. Slices

| Slice | What |
|---|---|
| B0 | Core semantics, in `crow-ui`, M3 and Lens. Each fix is checked with TalkBack and has headless tests. **Window parts:** pane kinds on overlay entries (`OverlayProperties.paneKind`: dialog, sheet, popup, menu), set by `DialogBase`, `SheetBase` and `PopupBase`, with Lens `Menu` and M3 `DropdownMenu` setting `Menu`; dismiss, expand and collapse actions on the bases; `SheetBase` releases the screen under it as soon as it starts hiding; `Role.TabList` on tab rows. **Components:** `expanded` and `hasPopup` on disclosures and menu triggers; field label and `error`; pager role, page count, page labels and select; atomic range semantics on `RangeSliderBase`; `rangeStep` 0 when continuous, and snapping in set-progress. **Behavior:** Lens `Tabs` fires synchronously. **New API:** `changeOrigin()` on every person path (§2); the three marks; `SemanticWindow` and its `@CrowSemanticsSpi` (tree, perform, watch, pointer and splash state); the `@CrowMotionSpi` animation hook in `crow-motion`. `TextChange.reverted` in `crow-runtime`. **Bug fix:** `crow_act` `type` stops echoing a secret. |
| B1 | `crow-agent-bridge`: `snapshot`, `query`, `act` (every §4 action but `waitUntil`), refs, resolution, policy, read-back, redaction, audit. `crow-ui-test`: `assertAgentReady`, `agent()`. Docs page, `crow-core` and `crow-testing` skills, ACKNOWLEDGMENTS. Tests: resolution and ambiguity in several scripts, refusal, secret oracles, idempotence, every behavior in `crow-ui`, M3 and Lens, and the snapshot budget. |
| B2 | `tools` and `call` (needs `crow-schema` JSON parsing), `subscribe`, `activeStep`, `crow mcp` semantic mode. Demo: a mixer screen in `apps/showcase`, operated on a phone by a real model (an OpenRouter key from settings). It has stepped and continuous sliders, toggles, tabs, a scrolling preset list, an `agentSecret` API key field, an `agentConfirm` "Reset" with a Lens approval sheet, and a ring that follows `activeStep`. Recorded, with timing `.jsonl`. |
| B3 | `waitUntil`, with the timed crossfade in the mixer demo. |
| B4 | Moved to [APP-FUNCTIONS.md](APP-FUNCTIONS.md) (2026-12-24): app functions must work with no screen open, so they belong to the process, not the bridge. |

B0 and B1 don't depend on Raven. Raven's app wires B2's tools into `crow-agent` (R2) with no module dependency either way.

## Settled questions

1. **`changeOrigin()` is an ambient read**, not a `details` parameter on every callback. Its scope is the synchronous handler and the listeners it calls (§2). Holder-based components are gated by the policy and marks.
2. **Lazy lists:** bounded `scrollTo`, with no `allow` needed. Items that aren't composed are never read from the list's data: that could leak fields that are never shown, and it would break principle 1.
3. **Menus:** triggers carry `hasPopup` and `expanded`. A closed menu takes two steps (§4). There's no `semantics { items { } }` duplicate of the menu.
4. **Background plans and process death:** not in the bridge. Waits are leading triggers inside an `act` (§8).
5. **Kinds:** the §3 vocabulary, each kind backed by a real role or node type, frozen as `AgentKind`.

## Changes after review

**Round 3.** Gemini found the six round-2 items resolved in part: three fully (the seam's opt-in, install lifetime, the test module) and three with holes left. All of the holes were confirmed in code and fixed:
- **The settle window** now runs through layout, because sheets, `AnimatedContent` and `animateBounds` start springs there. The `crow-motion` SPI reports retargets, which skip `Driver.add`. The cap divides by `Motion.timeScale` instead of multiplying (§6).
- **Two secret oracles** are closed: change lists diff the redacted view, and a secret `setText` refuses only on rejection (§6, §7).
- **Waits** use plain FIFO with a re-check at their turn and a deadline that never resets. Several waits must hold at once. A wait holds off while its node is inert under a modal (§8).
- **New: after `allow`,** the bridge settles and re-checks the target. `SheetBase` releases the screen when it starts hiding (§4).

**Round 2.** Gemini conceded the holder gate, `FLAG_SECURE` and the `kind:` prefix. It held four points, and each held point had a code-backed failure:
- **Single install vs hot reload, dev agent and tests.** Accepted: install is owner-scoped, and the dev agent and tests use the installed bridge or a private one (§2).
- **Releasing the queue mid-act.** Accepted with a different fix: waits are only leading triggers, so an act that's waiting hasn't started and holds nothing (§8). Inertness under a modal no longer ends a wait.
- **Approval up front.** Conceded: post-wait targets may not exist yet, and `allow` takes one step. Approval is at run time, with the wait in the request (§8).
- **`press(trigger, item)` on a closed menu.** Conceded: the items and their marks don't exist until the menu opens. Two steps (§4).

Round 2's new issues were also accepted:
- the seam's raw API behind `@CrowSemanticsSpi`;
- `crow-ui-test` depending on the bridge, with a blocking and a handle form of `agent()`;
- settle via a `crow-motion` start hook, with a 3 s scaled cap or 600 frames;
- `setText` idempotent and no secret-equality oracle;
- whole-window pointer and back-gesture tracking;
- API 31+ splash hold;
- every indirect person path;
- an atomic `setRange`;
- `paneKind` and pager labels;
- `crow-live-android` and `publishedModules`;
- the dev agent's timeout.

**Round 1.** Gemini asked for changes. We checked every claim against the code, and they held. Accepted:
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

Where round 1 was answered differently (round 2 verdicts above):
- **No veto gate on each state holder.** Round 1 proposed `confirmChange` on `SelectionGroupState`, `DisclosureState`, `PagerState` and `SheetState`. The policy's `allow` already sees every agent step on every component, with the same information, in one place. A gate on each holder would add API to five types for a check that only agents need.
- **`FLAG_SECURE` windows aren't special-cased.** `FLAG_SECURE` keeps pixels from other processes. The bridge is in-process, installed by the app, and sends no pixels. A banking app that wants an assistant shouldn't have to opt back in. Secrets are protected by `agentSecret`, which applies on any window.
- **One install, not AND-composed hooks.** A second install throws, which is simpler to reason about than composing hooks, and no code can loosen the policy.
- **The kind shortcut is prefixed** (`kind:slider`) instead of tiered or ambiguous.

## B2 build notes

Decisions locking down details left open by §§1–11 before implementing slice B2:

1. **Tool API (`AgentTool`, `bridge.tools`, `bridge.call`).**
   - `AgentTool` carries `name: String`, `description: String`, `parametersJsonSchema: String` (Draft 2020-12 JSON Schema exported directly by `crow-schema`'s `Schema.toJsonSchema()`), and `execute: suspend (argumentsJson: String) -> String`.
   - `bridge.tools` exposes three tools in fixed order: `agent_snapshot`, `agent_query`, and `agent_act`. Each tool's `execute` delegates to `bridge.call(name, argumentsJson)`.
   - `bridge.call(tool, argumentsJson)` never throws on bad tool names, malformed JSON, unknown fields, duplicate keys, or runtime step failures (only `CancellationException` propagates). It dispatches onto the Android main thread via `crow.ui.UiThread.dispatcher` when called from a background dispatcher (and runs inline when already on the main looper).
2. **Schema shapes and JSON envelopes (`crow-schema`).**
   - All argument JSON is parsed with `Schema.safeParseJson(argumentsJson)` using strict defaults (`allowUnknownFields = false`, `allowDuplicateKeys = false`, `maxDepth = 64`). Validation failures return `{"ok":false,"error":{"message":"...","issues":[{"path":"$.steps[0].value","code":"...","message":"..."}]}}` with no `"source":"screen"` tag (no screen data is included).
   - `agent_snapshot`: `{ "from"?: integer >= 0 (default 0) }`.
   - `agent_query`: `{ "text"?: string | null, "within"?: string | null, "kind"?: AgentKind serialName | null, "from"?: integer >= 0 (default 0) }`.
   - `agent_act`: `{ "steps": [ Step, ... ] }` (`minItems = 1`). Each `Step` is a `Schemas.discriminatedUnion("action", ...)` with explicit named fields per action so models receive strict per-action JSON Schema (`oneOf` with `"const"` discriminators) and located field errors:
     - `press`: `{ "action": "press", "target": string, "item"?: string | null }`
     - `longPress`, `doublePress`, `expand`, `collapse`, `dismiss`: `{ "action": "<name>", "target": string }`
     - `setChecked`: `{ "action": "setChecked", "target": string, "checked": boolean }`
     - `setText`: `{ "action": "setText", "target": string, "text": string, "submit"?: boolean (default false) }`
     - `setNumber`: `{ "action": "setNumber", "target": string, "value": number }`
     - `setRange`: `{ "action": "setRange", "target": string, "start": number, "end": number }` (cross-field refinement rejects `start > end` at `$.steps[i].start`)
     - `select`, `scrollTo`: `{ "action": "<name>", "target": string, "item": string }`
     - `perform`: `{ "action": "perform", "target": string, "name": string }`
     - `back`: `{ "action": "back", "target"?: string (default "") }`
     - `expect`: `{ "action": "expect", "target": string, "key": AgentKey serialName, "value": string | number | boolean | null }`
     - `waitUntil` is omitted from the `agent_act` tool schema until slice B3 implements §8.
   - Success envelopes carry `"ok": true` and `"source": "screen"`:
     - `agent_snapshot` / `agent_query`: `{"ok":true,"source":"screen","components":[...],"total":N}` (plus `"more":M` when non-null; component optional fields omitted when null/default to stay compact).
     - `agent_act`: `{"ok":<bool>,"source":"screen","results":[...],"changes":[...],"error":<null or {"step":i,"message":"...","notRun":k}>}`.
3. **`subscribe` lifetime, settling, origin, and threading.**
   - `subscribe(listener: (AgentChange) -> Unit): Disposable` must be called on the UI thread; listeners are invoked synchronously on the UI thread on a snapshotted list so disposing or subscribing inside a callback is safe.
   - **Zero idle cost:** `AgentBridge` attaches its `SemanticWindow.watch` and `@CrowMotionSpi` observers only while at least one subscriber is registered, and disposes both immediately when the last `Disposable` is disposed or when `installAgentBridge`'s `Owner` cleans up.
   - **Settled delivery:** Changes are buffered while `layoutPending`, `activePointers > 0`, or any finite spring reported via `@CrowMotionSpi` is running. Once settled (post-draw frame or scheduled `requestFrame` for semantics-only mutations), the bridge diffs the redacted screen against the last settled baseline and emits one `AgentChange` (`source = "screen"`) per changed `AgentKey`. Secret value changes and `agentHidden` subtrees produce zero entries.
   - **Origin attribution:** `crow-ui` maintains a lightweight monotonic `originSeq` + `lastNonAppOrigin` on `SemanticWindowWatchers` updated inside `withChangeOrigin` only when watchers are active (zero cost when idle). `subscribe` latches the latest non-App origin observed before settling (`Person` or `Agent`), emits changes with it, and resets to `App` once a settled frame completes so subsequent app-driven mutations report `ChangeOrigin.App`.
4. **`activeStep` and `activeComponent`.**
   - `AgentBridge` updates `activeStep: Read<AgentStep?>` (redacted for secret targets) and a companion `activeComponent: Read<AgentComponent?>` (the resolved redacted `AgentComponent`) as each step runs, calling `flush()` so UI highlight rings track even when a step targets a ref (`c12`) or `kind:slider`, and resets both to `null` in `finally`.
5. **`crow mcp` semantic mode (`LiveProtocol`, `CrowDevAgent`, `CrowMcpServer`).**
   - `LiveProtocol` / `DevAgentProtocol` add three opcodes (`CMD_SEMANTIC_SNAPSHOT = 15`, `CMD_SEMANTIC_QUERY = 16`, `CMD_SEMANTIC_ACT = 17`) and matching events (`EVT_SEMANTIC_SNAPSHOT = 110`, `EVT_SEMANTIC_QUERY = 111`, `EVT_SEMANTIC_ACT_RESULT = 112`), leaving existing pointer/tree opcodes (`CMD_INSPECT_TREE`, `CMD_ACT`) intact for layout debugging and `crow inspect`.
   - `crow-ui` exposes `@CrowSemanticsSpi fun CrowView.semanticWindow(): SemanticWindow` so `crow-live-android` (debug-only, depending on `crow-agent-bridge`) uses the app's installed bridge if present or caches one private bridge weakly per `SemanticWindow` (preserving ref tombstones without occupying the single-install slot).
   - `CrowDevAgent` runs `CMD_SEMANTIC_ACT` on a main-thread coroutine (`CoroutineDispatcher` backed by `mainThreadRunner`), never inside `runOnMainSync`, so the main looper keeps drawing frames and serving approval sheets. The socket thread waits up to `bridge.timeoutMillis` (not the 15 s latch) and probes the connection once an act runs past 100 ms (treating both `SocketTimeoutException` and Android `LocalSocket` `EAGAIN`/"Try again" as still-connected), cancelling the coroutine on EOF / broken pipe.
   - In `CrowMcpServer`, `crow_snapshot` defaults to `mode = "semantic"` (routing to `CMD_SEMANTIC_QUERY` when `text`/`within`/`kind` is set, else `CMD_SEMANTIC_SNAPSHOT`) and keeps `mode = "raw"` (`CMD_INSPECT_TREE`). `crow_act` defaults to `mode = "semantic"` (`steps` -> `CMD_SEMANTIC_ACT`, with socket read timeout sized to the bridge timeout) and keeps `mode = "pointer"` (`action` -> `CMD_ACT`; omitting `mode` while passing legacy `action` without `steps` continues to route to pointer mode for compatibility).
6. **Mixer demo in `apps/showcase`.**
   - Lives in `apps/showcase/src/main/kotlin/crow/showcase/mixer/AgentMixerStudio.kt` as `ShowcaseRoute.AgentMixer` (deep link `crow://showcase/mixer`, Explore tile `"Agent Mixer Console"`).
   - Installs a bridge scoped to the studio with `AgentPolicy.allow` opening a Lens `Sheet` when `req.confirm != null`, suspending until Approve/Cancel/dismiss and closing the sheet cleanly before returning `true`.
   - Includes continuous (`Crossfader`, `Master Gain`) and stepped (`Deck A Tempo`, `EQ Low`, `EQ High`) Lens sliders, Lens `Switch` toggles (`Deck A Cue`, `Deck B Cue`, `Sync Lock`, `Master Mute`), Lens `Tabs` (`Mixer`, `Presets`, `Settings`), a 24-item scrolling preset `LazyColumn`, an in-memory `agentSecret()` `OpenRouter API Key` password `Input` in Settings (never persisted or logged), an `agentConfirm` `"Reset"` button, a live accent ring following `activeStep`/`activeComponent`, and a settled change feed via `subscribe`.

## B3 build notes

Decisions locking down details left open by §§4, 7, 8, and 11 before implementing slice B3:

1. **`waitUntil` JSON schema and strict validation (`AgentToolsCodec`).**
   - Added to the `agent_act` discriminated union using the same explicit named-field style as B2's other steps: `{"action":"waitUntil","target":string,"key":AgentKey serialName,"op":AgentOp symbol,"value":string|number|boolean|null}` where `op` is one of `"=="`, `"!="`, `"<"`, `"<="`, `">"`, `">="`, `"contains"`.
   - Per-operator argument validation runs at schema decode time (returning located errors at `$.steps[i].value`) and in `AgentBridge.act` for direct Kotlin callers: `<`, `<=`, `>`, `>=` require a finite numeric `value`; `contains` requires a string `value`; `==` and `!=` accept any finite scalar (`Text`, `Number`, `Bool`, `Null`).
   - Any `waitUntil` appearing after a non-`waitUntil` step is rejected before any step runs (`$.steps[i].action` in `AgentToolsCodec`, and pre-flight failure in `AgentBridge.act` with `notRun = steps.size - 1`). Wait-only acts (`[WaitUntil(...)]`) are permitted alongside wait-then-act sequences.
2. **Condition evaluation and numeric tolerance.**
   - Numeric comparisons share `Expect`'s tolerance `tol = 1e-4 * max(1.0, abs(expected))` (`==`: `|a - b| <= tol`; `!=`: `|a - b| > tol`; `>=`: `a >= b - tol`; `<=`: `a <= b + tol`; `>`: `a > b + tol`; `<`: `a < b - tol`), so `Float`-backed sliders never miss `>=`/`<=` or spuriously satisfy `>`/`<` on IEEE-754 float-to-double rounding while preserving exact trichotomy and negation laws.
   - `contains` checks exact substring containment (`actual.contains(expected)`) when the current key value is `AgentValue.Text`, and returns `false` while the key is `Null` or non-text. Ordered numeric operators similarly return `false` while the key is non-numeric.
3. **Targeted node watching (`SemanticWindow.nodeById`).**
   - `crow-ui` adds `@CrowSemanticsSpi SemanticWindow.nodeById(id: Int): SemanticNode?` and `currentSemanticsVersion: Long` built on the shared `SemanticsTree` walk over only the watched node's subtree and ancestor chain (inheriting `isInert`, `isAgentSecret`, `isAgentHidden`, and `agentConfirmReason`).
   - `waitUntil` attaches a `SemanticWindow.watch` listener only while waiting (zero idle cost, no `MotionSpi` observer), skips frames where `semanticsVersion` did not advance, and re-checks only watched nodes on changed frames. Resumption from post-draw notifications hops onto `window.requestFrame` so follow-up steps never run re-entrantly inside `CrowView.draw`.
4. **Clock, deadline, FIFO queue, `activeStep`, and `changes`.**
   - Deadlines use `UiClock.uptimeMillis()` and `UiThread.postDelayed`, which are monotonic on Android and deterministically driven by `HeadlessApp.frame(dtMillis)` in tests (zero sleeps). The fixed deadline is computed once on entry (`uptimeMillis + policy.timeoutMillis.coerceAtLeast(0L)`), never resets across watch → queue → re-check cycles, and also bounds time spent queued behind an earlier `act`.
   - Waiting acts do not hold the bridge's FIFO act queue and do not write `activeStep`/`activeComponent` until their turn begins and the re-check passes.
   - `AgentActResult.changes` diffs from when the act's turn begins (immediately before follow-up steps run), so app-driven or other-act changes that occurred while waiting are not misattributed to `ChangeOrigin.Agent`.
   - **Limit:** app work that keeps running while the steps run (the fade) still lands in `changes` as the agent's. Flushes run outside the origin scope, so no node knows who wrote it; per-node write origins would fix this and `subscribe`'s latch too. Tracked in ROADMAP.
5. **Redaction (zero secret oracles).**
   - `waitUntil` on any redacted key (`value`, `checked`, `selected`, `expanded`, `error`) of an `agentSecret` or password target fails immediately before waiting with `"Can't inspect a secret (...)"`. If a watched node dynamically becomes secret while waiting, the wait fails immediately with the same message.
   - `redactStep` redacts `WaitUntil.value` and `Expect.value` on secret targets before emitting audit records (`AgentPolicy.onStep`).
6. **Mixer demo timed crossfade (`apps/showcase`).**
   - `AgentMixerStudio` adds `"Fade to Deck A"`, `"Stop Fade"`, and `"Fade to Deck B"` in the Master Deck card, driving a 2.0 s linear `Crossfader` ramp via `Motion.clock` + `UiClock.uptimeMillis()` (outside `MotionSpi` so `press("Fade to Deck B")` settles immediately while the ramp runs, and deterministic under `HeadlessApp.frame()`). Manual crossfader drags, `"Stop Fade"`, `"Reset"`, preset selection, and screen cleanup cancel any active fade.
   - The Lens approval sheet surfaces `AgentStepRequest.waitedFor` when a confirmed step followed a `waitUntil`.
7. **Settling next to running app work (found building the demo).**
   - The settle window counted any spring reported in it. A spring the app retargets every frame (a slider thumb chasing the fade) was counted as the step's, so the step waited for the fade to end. `MotionObserver` now gets `retarget`; a retarget after the step's block, of a spring the window never saw start, was in flight before the step and doesn't count.
   - On a device the settle checked for a pending layout when its coroutine resumed. An act runs on a Handler-backed main dispatcher there (`CrowDevAgent`, a model loop), so it resumes after the frame, behind the posted flush of app writes made in it, and a timed fade left a layout pending at every check: `press("Fade to Deck B")` took the whole 2 s fade. The settle now samples layout and new animations inside the frame, once it has drawn. On the emulator the press returns in 0.35 s, mid-fade.
   - `NodeAnimator` restarted a spring heading to an unchanged target (a style binding re-firing on every layout) and reported a fresh start each time. It now retargets only on a changed target and reports only a motion that runs.
   - `AgentStepRequest.waitedFor` carries the leading `waitUntil` steps for every follow-up step so `AgentPolicy.allow` can explain what triggered the act. Disposing a bridge cancels all active waits immediately and detaches their watchers.

## Credits

ui-sdk's agent bridge (https://ui-sdk.dev/docs/agents): `snapshot`, `query`, `act`, `subscribe`, the step shape, label resolution with ambiguity errors, the three marks, `allow`, `source` on changes. Credit goes in ACKNOWLEDGMENTS.md with B1.
