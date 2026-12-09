# Proposal: Roving Focus and Typeahead Behaviors

Status: approved (building RF1 → RF2) · Modules: `:crow-ui` (core behaviors + shared normalizer), `:crow-agent-bridge` (normalizer reuse), `:crow-lens` and `:crow-material3` (component adoption), `:crow-ui-test` (Unicode key test helper)

## Review decisions

1. **Tabs activation default:** Automatic activation (`selectionFollowsFocus = true`) for `Lens.Tabs`/`TabList` and Material 3 `PrimaryTabRow`/`SecondaryTabRow`/`ScrollableTabRow` (Crow panels switch without latency). Top-level route bars (`TabBar`, `NavigationBar`, `NavigationRail`) stay `false`.
2. **Menus on open:** Touch opens keep today's behavior (nothing focused, no focus ring). When opened from a key event (`Enter`/`Space`/`ArrowDown` on trigger → first item with `focusVisible = true`; `ArrowUp` → last item), focus enters the menu; if distinguishing keyboard vs touch open needs a core seam not yet present, keep today's behavior and record the gap in the handoff rather than inventing a workaround.
3. **API naming:** `loop` (matching `ui-sdk`), paired with `remember`.
4. **One shared normalizer:** Move label-folding normalization into `:crow-ui` as one `@CrowSemanticsSpi` helper (`normalizeSemanticLabel`), unifying on the stricter rules (preserving Japanese Kana voiced marks `U+3099`/`U+309A` and NFC recomposing Hangul), and switch `:crow-agent-bridge`'s `AgentTextMatch` to delegate to it.
5. **Non-signal typeahead properties:** Because `TypeaheadState` expiry is lazy, `query` and `isActive` are plain (non-signal) properties with KDoc noting their non-reactivity.
6. **Two-slice rollout:**
   - **RF1 (core):** node/host prerequisites, `RovingFocus.kt`, `Typeahead.kt`, shared normalizer + bridge switch, `HeadlessApp.keyChar`, core `RadioGroup`/`RadioButtonBase` adoption, property & headless tests, `updateApi`, KDoc, `crow-core` skill reference, docs, mutation checks, and handoff (`docs/agents/handoffs/roving-focus.md`).
   - **RF2 (design systems, after RF1 review):** Lens and Material 3 component adoption per §7, smoke tests, and `CrowCheck` (port 5556) emulator verification.

---

## 1. Goal & Layering

Phase 1 of [docs/ROADMAP.md](../ROADMAP.md) lists two remaining composable interaction behaviors inspired by `ui-sdk.dev`: **roving focus** and **typeahead**. Following [docs/VISION.md](../VISION.md), both behaviors live strictly in `:crow-ui` (`package crow.ui`), expose signal-native state and modifiers, and are consumed only through public API by `:crow-lens`, `:crow-material3`, and app code. Neither behavior depends on `:crow-agent-bridge` or any design system (`checkCoreIndependence`, `checkDesignSystemHygiene`).

In `ui-sdk`'s vocabulary:
- **Roving focus** (`createRovingFocus` + `createFocusRecovery`) collapses a composite widget (tabs, segmented control, radio group, menu, toolbar, listbox) to a single Tab stop and moves focus within it via directional keys, `Home`, and `End`.
- **Typeahead** (`createTypeahead`) lets printable keystrokes jump focus to the next enabled item whose label starts with the buffered text.

---

## 2. Core Focus & Key Prerequisites (`crow-ui/node`)

Three small, targeted additions in `crow-ui`'s existing node/host layer make roving focus and typeahead first-class without workarounds:

1. **Single-tab-stop group collapse in `FocusManager.collect()` (`node/Focus.kt`, `node/LNode.kt`):**
   Today `LNode` has one `F_FOCUSABLE` flag, and `FocusManager.collect()` puts every `node.focusable` node into the Tab order. Clearing `F_FOCUSABLE` on inactive items would break programmatic focus (`canTakeFocus`), drop non-clickable items from `SemanticsTree`, and hide `ACTION_FOCUS` from TalkBack.
   Instead, each item node stores an internal reference to its roving group in `NodeExt` while keeping `node.focusable = true`. When `FocusManager.collect()` walks the tree for `Tab` / `Shift+Tab` / `focusEdge`:
   - If `focused` is currently a member of group `G`, `collect()` emits `focused` as `G`'s sole slot and skips all other members of `G`. That guarantees `Tab` leaves `G` forward and `Shift+Tab` leaves `G` backward—even when `remember = false` and `focused` is not the group's preferred tab stop.
   - If `focused` is outside `G`, `collect()` emits `G`'s single resolved tab-stop node (or zero nodes if `G` has no enabled items, so Tab skips empty/all-disabled groups).
   - For a virtualized `LazyColumn`/`LazyRow` whose resolved tab-stop item is currently scrolled off-screen (unmounted), `collect()` emits the group's container node as a focus-entry sentinel; receiving focus immediately scrolls the target item into view and transfers focus to it.

2. **Keyboard-visible focus moves (`node/Focus.kt`):**
   Make `FocusManager.requestFocus(node: LNode, fromKeyboard: Boolean)` `internal` (currently `private`). Arrow, `Home`/`End`, and typeahead navigation pass `fromKeyboard = true` so `Interaction.FOCUS_VISIBLE` lights up focus rings; programmatic `RovingFocusState.focus(key)` defaults to `fromKeyboard = false` (matching `FocusRequester.requestFocus()`).

3. **Unicode multi-char key dispatch (`node/CrowView.kt`):**
   Android delivers non-ASCII hardware/IME characters (such as Persian, Arabic, accented Latin, or CJK strings) either as `ACTION_DOWN` with `unicodeChar != 0` or as `ACTION_MULTIPLE` with `keyCode == KEYCODE_UNKNOWN` and `event.characters`. `CrowView` currently overrides `onKeyDown` and `onKeyUp` only. Adding `onKeyMultiple` to forward `event` through `focused.dispatchKeyEvent(event)` (under `ChangeOrigin.Person`, flushing synchronously) lets typeahead receive international characters through the real Android event path.

---

## 3. Roving Focus Behavior

### Navigation rules
- **Orientation (`RovingOrientation`):**
  - `Horizontal`: `DPAD_LEFT` / `DPAD_RIGHT` (mirrored in RTL).
  - `Vertical`: `DPAD_UP` / `DPAD_DOWN`.
  - `Both`: all four arrows (`DPAD_LEFT`/`DPAD_UP` = previous, `DPAD_RIGHT`/`DPAD_DOWN` = next; horizontal arrows mirrored in RTL)—matches WAI-ARIA RadioGroup and wrapping toolbars.
- **RTL mirroring:** Read at key-press time from the container node's resolved layout direction (`layoutDirection()` / `node.effectiveRtl()`, honoring `WithLayoutDirection` overrides). In RTL, `DPAD_LEFT` moves forward (+1) and `DPAD_RIGHT` moves backward (−1). Vertical arrows never mirror.
- **`Home` / `End`:** `KEYCODE_MOVE_HOME` jumps to the first enabled item; `KEYCODE_MOVE_END` jumps to the last enabled item.
- **Wrapping (`loop: Boolean`):** When `true`, stepping past the last enabled item wraps to the first, and vice versa. When `false`, stepping past an edge stays on the boundary item and still consumes the axis key (preventing accidental parent scroll leaks); perpendicular arrow keys are never consumed.
- **Modifier guard:** Ignore arrow / `Home` / `End` events when Ctrl, Alt, or Meta is pressed so shortcuts are never swallowed.
- **Disabled items & focus recovery:** Disabled items (`enabled = false` on `rovingItem`, `enabledAt(i) == false`, or `!node.isEnabled` via `Interaction.DISABLED`) are always skipped. If the currently focused item becomes disabled or unmounts while holding focus (and the group itself is not disposing), focus recovers to the next enabled neighbor, else the previous enabled neighbor, preserving `focusVisible`; if no enabled item remains, focus clears cleanly.
- **Memory (`remember: Boolean`):**
  - `remember = true` (default): focusing any item updates `activeKey`; Tab re-entry returns to `activeKey` (falling back to preferred/first enabled if removed or disabled).
  - `remember = false` (RadioGroup / single-choice tabs): Tab re-entry always lands on the `preferred` item (`preferredKey` or the first item whose `preferred()` predicate is `true`). If none is preferred (e.g., an unselected radio group), Tab forward enters on the first enabled item and `Shift+Tab` enters on the last enabled item.
- **Selection interaction (`selectionFollowsFocus: Boolean`):**
  - `selectionFollowsFocus = true` (automatic activation): moving within the group via arrows, `Home`/`End`, or typeahead immediately invokes `onActivate` (or the target item's `onClick` if no explicit `onActivate` is set), under `ChangeOrigin.Person`. Tab-entering the group never auto-selects.
  - `selectionFollowsFocus = false` (manual activation): arrows and typeahead move focus only; `Enter`, `DPAD_CENTER`, and `Space` (when typeahead is idle) activate via `CrowView`'s existing click dispatch.
  - `RovingFocusState<K>` and `SelectionGroupState<K>` stay independent and compose cleanly (`onMove` / `onActivate` calls `selection.select(key)`).

### Ordering & Virtualized Lists (`LazyColumn` / `LazyRow`)
- **Eager containers (`Row`, `Column`, `VerticalScroll`, `HorizontalScroll`, overlays):** Items register via `Modifier.rovingItem` and resolve in actual `LNode` tree order (walking mounted descendants of the container), so conditional items inserted mid-list navigate in visual order without manual index tracking. Moving focus to a mounted item calls `bringNodeIntoView(targetNode)` so scrolling containers reveal it automatically.
- **Virtualized containers (`LazyColumn` / `LazyRow`):** `Modifier.rovingFocus` accepts an optional `LazyListState` plus reactive index lambdas (`count`, `keyAt`, `enabledAt`, `labelAt`).
  - Navigation and typeahead resolve the target logical index across the full list, even when the target item is not composed.
  - If the target `key` is already mounted and visible, focus moves immediately (scrolling minimally if partially clipped).
  - If the target `key` is unmounted, `RovingFocusState` updates `activeKey`, records a generation-stamped `pendingFocusKey` (so rapid key presses supersede earlier targets), and calls `lazyListState.scrollToItem(targetIndex)` (respecting `reverseLayout` when mapping vertical/horizontal arrows to index deltas).
  - Because newly mounted lazy items are still `isUnplaced == true` during `measureContent`, `pendingFocusKey` is fulfilled in a post-placement hook (`onLayoutUpdated` / `onPlaced`) on the **same frame** once `canTakeFocus` is `true`.
  - If touch scrolling recycles the focused item, `activeKey` is preserved and focus is not stolen back during the scroll; the next Tab entry uses the container sentinel to scroll `activeKey` back into view and focus it.

---

## 4. Typeahead Behavior

- **Trigger keys:** Printable characters from `ACTION_DOWN` (`event.unicodeChar`, ignoring `0`, `KeyCharacterMap.COMBINING_ACCENT` dead keys, and `Character.isISOControl`) and `ACTION_MULTIPLE` (`KEYCODE_UNKNOWN` with non-empty `event.characters`). Events with Ctrl, Alt, or Meta are ignored.
- **Space rule (`ui-sdk`):** When `typeahead.isActive` is `false`, `KEYCODE_SPACE` is not consumed and falls through to `CrowView` to click/toggle the focused item. When `typeahead.isActive` is `true` (a query is in progress within the timeout), Space appends to the buffer and is consumed so `"save a"` matches `"Save as"` without triggering a click.
- **Timeout & deterministic clock:** Default `timeoutMillis = 500L` using an injectable monotonic clock `clock: () -> Long = { UiClock.uptimeMillis() }`. Expiration is checked lazily against `clock() - lastInputMs > timeoutMillis`—no `Handler.postDelayed` timers, zero timer leaks, and fully deterministic tests. Arrow navigation, `Home`/`End`, Escape, and focus leaving the group call `typeahead.reset()`.
- **Matching & repeated-letter cycling:**
  1. Single-character buffer (`len == 1`): search enabled items strictly *after* `currentIndex`, wrapping around (`currentIndex` checked last), so pressing `'a'` while on `"Apple"` advances to `"Apricot"`.
  2. Multi-character buffer (`len > 1`): search starting *at* `currentIndex` (inclusive, wrapping around), so refining `"a"` → `"ap"` stays on `"Apple"`.
  3. Repeated-character fallback: if a multi-character buffer matches no item and every normalized code point in the buffer is identical (e.g., `"aa"`, `"بب"`), cycle on that single character strictly *after* `currentIndex` with wrap. (If `"Aardvark"` exists, step 2 matches `"aa"` first.)
- **Case-, accent-, and Unicode-aware normalization:** Shared helper in `crow-ui` (`@CrowSemanticsSpi public fun normalizeSemanticLabel(input: String): String`), also called by `crow-agent-bridge`'s `AgentTextMatch.normalize` (one implementation, zero reverse dependency):
  - `Normalizer.NFKC` → `Normalizer.NFD`; trim leading whitespace on labels and collapse internal whitespace runs to `' '`.
  - Strip `Character.NON_SPACING_MARK` (Latin accents, Arabic/Persian harakat), **except** preserve Japanese Kana voiced/semi-voiced marks (`U+3099`, `U+309A`) so `が` and `か` stay distinct.
  - Drop tatweel (`U+0640`), ZWNJ (`U+200C`), and ZWJ (`U+200D`).
  - Fold Arabic/Persian equivalents: `ي`/`ى`/`ئ` → `ی`, `ك` → `ک`, `ة` → `ه`, `آ`/`أ`/`إ`/`ٱ` → `ا`, `ؤ` → `و`.
  - Re-normalize with `Normalizer.NFC` so Korean Hangul syllables stay composed (`각` does not falsely match prefix `가`) and CJK/Hiragana/Katakana prefix matching is exact.
  - Fold case with `.lowercase(Locale.ROOT)`.
- **Label resolution:** Explicit `label` on `rovingItem` / `labelAt` (required for uncomposed lazy items), falling back automatically for mounted items to `node.contentDescription ?: SemanticsTree.collectPlainText(node)`.

---

## 5. TalkBack (Accessibility Focus vs Input Focus)

Android separates **accessibility focus** (TalkBack swipe / explore-by-touch) from **input focus** (`FocusManager.focused`). Roving focus never fights TalkBack:
- Inactive roving items remain `node.focusable = true` with their full roles and click actions, so TalkBack swipe traversal visits every item in a tab row, radio group, menu, toolbar, or list normally.
- Arrow/typeahead moves update input focus only; they never call `requestAccessibilityFocus()`. `NodeAccessibilityProvider.onFocusChanged(old, new)` already emits `TYPE_VIEW_FOCUSED` for hardware keyboard / Switch Access users.
- TalkBack `ACTION_ACCESSIBILITY_FOCUS` never mutates input focus or triggers `selectionFollowsFocus`; double-tap (`ACTION_CLICK`) activates as before.
- When an accessibility service dispatches `ACTION_FOCUS` on an item, `FocusManager.requestFocus` runs and updates `RovingFocusState`'s `activeKey` naturally.

---

## 6. Public API Shape (`crow-ui` only)

All public types live in `crow-ui/src/main/kotlin/crow/ui/RovingFocus.kt` and `Typeahead.kt` (`package crow.ui`), explicit-API with full KDoc:

```kotlin
public enum class RovingOrientation { Horizontal, Vertical, Both }

public enum class RovingMoveReason { Arrow, Home, End, Typeahead, Recovery, Programmatic }

public class TypeaheadState(
    public val timeoutMillis: Long = 500L,
    private val clock: () -> Long = { UiClock.uptimeMillis() },
) {
    public val query: String                  // plain (non-signal); returns "" once expired
    public val isActive: Boolean              // plain (non-signal); true while non-empty and within timeout
    public fun match(
        text: String,
        count: Int,
        currentIndex: Int,
        labelAt: (Int) -> String?,
        isEnabledAt: (Int) -> Boolean = { true },
    ): Int
    public fun reset()
}

public class RovingFocusState<K : Any>(
    public val orientation: RovingOrientation = RovingOrientation.Vertical,
    public val loop: Boolean = false,
    public val remember: Boolean = true,
    public val selectionFollowsFocus: Boolean = false,
    public val typeahead: TypeaheadState? = null,
    initialActiveKey: K? = null,
    public val preferredKey: (() -> K?)? = null,
    public val onMove: ((key: K, reason: RovingMoveReason) -> Unit)? = null,
) {
    public val activeKey: K?                  // tracked: current tab-stop / last active key
    public val focusedKey: K?                 // tracked: currently focused item key, or null
    public fun setActive(key: K?)             // updates activeKey without moving focus
    public fun focus(key: K, fromKeyboard: Boolean = false): Boolean
    public fun focusFirst(fromKeyboard: Boolean = false): Boolean
    public fun focusLast(fromKeyboard: Boolean = false): Boolean
    public fun move(delta: Int, fromKeyboard: Boolean = true): Boolean
}

// Eager composite container (Row, Column, VerticalScroll, HorizontalScroll, overlay content)
public fun <K : Any> Modifier.rovingFocus(state: RovingFocusState<K>): Modifier

// Virtualized LazyColumn / LazyRow container
public fun <K : Any> Modifier.rovingFocus(
    state: RovingFocusState<K>,
    lazyListState: LazyListState,
    count: () -> Int,
    keyAt: (index: Int) -> K,
    enabledAt: (index: Int) -> Boolean = { true },
    labelAt: (index: Int) -> String? = { null },
): Modifier

// Item inside a roving group
public fun <K : Any> Modifier.rovingItem(
    state: RovingFocusState<K>,
    key: K,
    enabled: (() -> Boolean)? = null,
    preferred: (() -> Boolean)? = null,
    label: (() -> String?)? = null,
    onActivate: (() -> Unit)? = null,
): Modifier
```

In `:crow-ui-test`, add one small helper on `HeadlessApp`:
```kotlin
public fun keyChar(text: String)
```
which dispatches `ACTION_MULTIPLE` (`KEYCODE_UNKNOWN`, `characters = text`) through `host.dispatchKeyEvent` so headless tests can exercise non-ASCII Persian/Arabic/accented/CJK typeahead through the real `CrowView` path.

---

## 7. Component Adoption (Build Step)

Every listed component adopts `RovingFocusState` + `Modifier.rovingFocus` / `Modifier.rovingItem` with **zero breaking signature changes** (slot-based parents pass their `RovingFocusState<Any>` via private `Context`, so nested composite widgets never cross-wire):

| Module | Component(s) | Orientation | `loop` | `remember` | `selectionFollowsFocus` | Typeahead |
|---|---|---|---|---|---|---|
| `:crow-ui` | `RadioGroup` + `RadioButtonBase` | `Both` | `true` | `false` (`preferred = { selected }`) | `true` | Yes |
| `:crow-lens` | `RadioGroup` + `RadioItem` | *(inherited from `crow.ui.RadioGroup` / `RadioButtonBase`)* | `true` | `false` | `true` | Yes |
| `:crow-lens` | `Tabs` (`TabList` + `TabTrigger`) | `Horizontal` | `true` | `false` (`preferred = selectedItem`) | `true` | Yes |
| `:crow-lens` | `SegmentedControl` | `Horizontal` | `true` | `false` (`preferred = { selected }`) | `true` | Yes |
| `:crow-lens` | `TabBar` | `Horizontal` | `true` | `false` (`preferred = { selected }`) | `false` | Yes |
| `:crow-lens` | `Menu` + `MenuItem` | `Vertical` | `true` | `false` | `false` | Yes |
| `:crow-lens` | `Toolbar` + `ToolbarButton` | `Horizontal` | `true` | `true` | `false` | No |
| `:crow-material3` | `RadioButton` (inside `crow.ui.RadioGroup`) | *(inherited)* | `true` | `false` | `true` | Yes |
| `:crow-material3` | `PrimaryTabRow`, `SecondaryTabRow`, `ScrollableTabRow` + `Tab` | `Horizontal` | `true` | `false` (`preferred = { selected }`) | `true` | Yes |
| `:crow-material3` | `SingleChoiceSegmentedButtonRow` + `SegmentedButton` | `Horizontal` | `true` | `false` (`preferred = { selected }`) | `true` | Yes |
| `:crow-material3` | `MultiChoiceSegmentedButtonRow` + `SegmentedButton` | `Horizontal` | `true` | `true` | `false` | Yes |
| `:crow-material3` | `DropdownMenu` + `DropdownMenuItem` | `Vertical` | `true` | `false` | `false` | Yes |
| `:crow-material3` | `NavigationBar` + `NavigationBarItem` | `Horizontal` | `true` | `false` (`preferred = { selected }`) | `false` | Yes |
| `:crow-material3` | `NavigationRail` + `NavigationRailItem` | `Vertical` | `true` | `false` (`preferred = { selected }`) | `false` | Yes |

Explicit non-goals for this slice: 2D grid focus (`createGridFocus`), `PageUp`/`PageDown` paging, and `Accordion` (WAI-ARIA Accordion headers are separate Tab stops by default; arrows are optional and can follow later).

---

## 8. Test Plan

1. **Pure-JVM property tests (`:crow-ui` unit tests, deterministic seeded RNG):**
   - **Roving index navigation invariants** (1,000+ random lists of length 0..30 with random disabled masks, `loop ∈ {false, true}`, `rtl ∈ {false, true}`, `orientation ∈ {Horizontal, Vertical, Both}`):
     - Target is never disabled; if at least one item is enabled, `Home` always lands on the minimum enabled index and `End` on the maximum enabled index.
     - With `loop = true`, stepping forward `k` times where `k` = enabled count returns to the exact starting index, and forward followed by backward is the identity on enabled items.
     - With `loop = false`, stepping past an edge is idempotent and monotonic.
     - RTL reverses horizontal steps and never affects vertical steps.
   - **Typeahead invariants** (deterministic fake clock):
     - Never returns a disabled index; buffer resets iff `dt > timeoutMillis` (boundary checked at `dt == 500` vs `dt == 501`).
     - Repeated identical character cycles through all enabled matching items in order and wraps cleanly.
     - Multi-character prefix refinement narrows without losing a still-matching current item.
     - Case, Latin accent (`é`/`e`, `İ`/`i`), Persian/Arabic (`ي`/`ی`, `ك`/`ک`, `أ`/`آ`/`ا`, harakat, ZWNJ, tatweel), CJK (`設定`, `東京`), Japanese Kana (`か` vs `が`), and Korean Hangul (`가` vs `각`, `가나다`) cases.

2. **Headless `:crow-ui-test` behavioral & accessibility tests (`:crow-ui`, `:crow-lens`, `:crow-material3`):**
   - **Single Tab stop:** `Tab` enters group on active/preferred item and next `Tab` exits straight to the following control; `Shift+Tab` reverses cleanly (tested for both `remember = true` and `remember = false`, including exiting from a non-preferred focused item); empty/all-disabled group is skipped by `Tab`.
   - **Arrow / D-pad / Home / End / RTL:** `WithLayoutDirection(LayoutDirection.Rtl)` flips `DPAD_LEFT`/`DPAD_RIGHT` while keeping `DPAD_UP`/`DPAD_DOWN`; disabled items skipped; `FOCUS_VISIBLE` set on keyboard moves and clear on programmatic `focus()`.
   - **Focus recovery:** Disabling or removing the focused item moves focus to the next (else previous) enabled sibling with `FOCUS_VISIBLE` preserved.
   - **`LazyColumn` / `LazyRow`:** 100-item list where only ~10 items are composed—pressing `End`, typing a label at index 85, or arrowing past the viewport scrolls the target into view and focuses it on the same frame; touch-scrolling the focused item off-screen keeps `activeKey` and Tab re-entry scrolls back and focuses it.
   - **Typeahead + Space:** Space activates when idle, continues `"save a"` when active; `keyChar("س")` / `keyChar("é")` / `keyChar("設")` match via `CrowView.onKeyMultiple`.
   - **Selection:** `selectionFollowsFocus = true` selects on arrow/typeahead but NOT on Tab entry; `selectionFollowsFocus = false` moves focus only until Enter/Space.
   - **TalkBack non-interference:** All items in a roving group remain visible in `AccessibilityNodeProvider` with `isFocusable = true`; arrow moves emit `TYPE_VIEW_FOCUSED` without touching accessibility focus; `ACTION_ACCESSIBILITY_FOCUS` does not change selection or input focus.
   - **Reactive leak & adoption checks:** `subscriberCount` returns to 0 on dispose for every group; smoke tests on Lens (`Tabs`, `SegmentedControl`, `TabBar`, `RadioGroup`, `Menu`, `Toolbar`) and Material 3 (`PrimaryTabRow`, `ScrollableTabRow`, `SingleChoiceSegmentedButtonRow`, `MultiChoiceSegmentedButtonRow`, `DropdownMenu`, `NavigationBar`, `NavigationRail`, `RadioButton` in `RadioGroup`).
   - **Mutation check:** Break each invariant (tab-order collapse, RTL flip, disabled skip, Space guard, clock expiry, lazy pending focus) and confirm tests fail before trusting them.

---

## 9. Resolved Decisions

All three initial review questions were resolved in **Review decisions** above: automatic activation for tabs (`selectionFollowsFocus = true`, route bars `false`), keyboard-triggered menu entry (keeping touch open unfocused, documenting any missing core seam rather than working around it), and `loop` naming.
