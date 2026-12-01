# Proposal: the core gaps the skins audit found

Status: design, 2026-11-28. Source: the design-system audit (CG-01..CG-08), which reported each gap instead of working around it. Two lanes: **A, RTL** (§1) and **B, the rest** (§2). Each lane also removes the skins' workarounds for its gaps and fixes the components the audit listed.

Rule for both: the smallest public surface that makes the skins correct. No setting without a user.

## 1. Lane A: layout direction (CG-01, D-07, R-07)

### What's wrong

- The direction lives on nodes (`F_RTL`, set on the root by `CrowView` from the view's layout direction), but `effectiveRtl()` is `internal` and answers "is any ancestor RTL". So nothing outside `crow-ui` can ask, and nothing can force a subtree back to LTR (a phone number, a media scrubber, a code block inside an Arabic UI).
- `AppHost.config.layoutDirection` exists as a signal, but components can't reach the node-level answer at draw or gesture time, and composition-time code has no context to read.
- So `Slider`, `RangeSlider`, `ModalNavigationDrawer`, the tab rows, `SegmentedButton`, `LinearProgressIndicator`, `BadgedBox`, the text fields, and Lens's `TabBar`, `SegmentedControl`, `Switch` and `Tabs` all lay out or animate as LTR in an RTL app. Directional icons (back arrow, chevrons, send) don't mirror (ICONS.md decision 5).

### Design

- **One source of truth: the node.** Each node has a direction: inherit (default), LTR or RTL. Its effective direction is the nearest explicit one up the tree; the root's comes from the host (as now). This replaces the any-ancestor flag and makes LTR islands possible.
- **`Modifier.layoutDirection(direction: LayoutDirection)`** sets a node's direction (and so its subtree's). The only way to override.
- **Reading it, where code runs:**
  - Draw: `DrawScope.isRtl` (the drawing node's effective direction).
  - Layout and gestures: the same on the scopes that already exist for custom layout and pointer/drag callbacks, if any exist; don't invent new scopes for it.
  - Composition: `layoutDirection(): LayoutDirection`, a `@Ui` read that answers for the node being emitted into, so an explicit override above is honoured (so components that pick a sign at composition time, like a drawer's closed offset, are right). If that can't be done without a parallel context that could disagree with the node, say so in the design review and propose the alternative.
- **Icons:** `VectorSymbol.autoMirrored: Boolean`, drawn flipped horizontally in RTL; `crow-symbols` marks the directional symbols (the Material Symbols "flip in RTL" list).
- **Fix every component the audit listed**, in both skins and in core.

### Verification

- Headless RTL tests per fixed component (thumb/indicator/drawer position, drag direction, progress fill side), with PNGs for a few in LTR and RTL side by side, committed.
- An LTR island inside an RTL root lays out LTR (and the reverse).
- Emulator check with the device in an RTL locale (e.g. `adb shell setprop persist.sys.locale ar` on a read-only emulator, or force RTL in developer options), screenshots committed.

### Decisions after the design review (2026-11-28)

The RTL design review showed that `Modifier.layoutDirection` plus a composition-time read can't agree. A component's body runs before its own root node gets the caller's modifier, so `Slider(modifier = Modifier.layoutDirection(Ltr))` would read RTL and then lay out LTR. Overlays mount under the host root, so they would lose the island. A plain `LayoutDirection` return would also freeze at mount when the host flips direction live. These decisions replace the Design section above where they differ:

- **Override: `@Ui WithLayoutDirection(direction: LayoutDirection, content: @Ui () -> Unit)`, backed by an internal `Context`. No `Modifier.layoutDirection`.** It is the only way to override, so the context and the nodes have one source:
  - The nodes the island emits at its top level are stamped with the explicit direction, and their descendants inherit it.
  - An overlay opened from inside the island is stamped too, because its content runs in the island's context. A popup is placed by its anchor's direction, not `hostIsRtl`.
  - Nested islands work.
  - A node that inherits pays nothing: no `NodeExt` allocation and no extra field. A spare or repurposed flag bit plus `NodeExt` for the explicit value is fine.
  - `effectiveRtl()` becomes "the nearest explicit direction, else the host's".
  - The function adds no wrapper node, so `Row`/`Column` children are unaffected.
- **Composition read: `@Ui layoutDirection(): Read<LayoutDirection>`.**
  - Inside an island it returns a constant read. Outside, it returns the host's direction signal, the same signal the root node's direction comes from, so the two can't disagree.
  - It is reactive, so a live host flip (Force RTL, a locale change with `configChanges`) updates components in place.
  - Components capture it once and read `.value` inside `offset { }`, `graphicsLayer { }`, drag callbacks and style blocks.
- **Draw read: `DrawScope.isRtl`** (the drawing node's effective direction), for draw code with no composition, such as indications. Don't add `isRtl` to `LayerScope` or `ModifierScope`; capture `layoutDirection()` instead, unless a listed component genuinely can't.
- **Mount order:**
  - The host's direction is seeded before `setContent` mounts content.
  - A node's direction is resolvable before its modifiers' first synchronous run: stamp and link the parent before `applyTo`, or defer that run.
- **Logical edges in core mean start/end** (in this lane):
  - `Modifier.padding(start, end)` and `StyleScope.padding` (resolved at layout, so a live flip re-lays out).
  - `RoundedCornerShape(topStart…bottomStart)` for clip, background and border.
  - `TextNode`'s ALIGN_START/END, plus RTL text direction for `StaticLayout`.
- **Offsets stay physical**, like `View.translationX`: `Modifier.offset`, `StyleScope.offset`, drag deltas. Components pick the sign from `layoutDirection()`. Add M3 `Switch` to the fix list, and fix `SwipeToDismissBase` (read its own node's direction, not the parent's) and Lens `SwipeToDismissRow` (choose trays by direction value, not by offset sign).
- **Tests:** `headless(layoutDirection = LayoutDirection.Ltr)`, plus a way to flip the host live in a test. Drive the same signal the host view uses, so the host direction and the root node can't disagree.

## 2. Lane B: the rest

- **CG-04, touch targets: `Modifier.minimumTouchTarget(size: Dp = 48.dp)`.** Expands the node's hit area (and its accessibility bounds) to at least `size`, centred, without changing its layout or drawing. When two expanded areas overlap, the pointer goes to the node whose real bounds are nearest. The skins apply it to their small controls (checkbox, radio, switch, chips, segmented buttons, small icon buttons, the Lens controls the audit listed, the search field's clear button) and drop any visual enlargement done only for touch.
- **CG-07, hide from accessibility: `SemanticsScope.hidden: Boolean`.** Removes the node and its subtree from the accessibility tree while it stays drawn. The collapsing app bars (M3 Medium/Large, Lens `NavigationBar(largeTitle)`) hide whichever title is faded out, live, so TalkBack reads one title.
- **CG-08, disabled controls:** `feedInteraction` (so `ButtonBase` and everything built on `.interaction(...)`) mirrors `Interaction.DISABLED` onto the node: not focusable, reported disabled to TalkBack, live. `DropdownMenuItem(enabled = false)` and friends then need nothing extra.
- **CG-02, timeout scaling: `timeoutScaler(): (Long) -> Long`**, a `@Ui` read of the accessibility-recommended timeout the host already computes for `OverlayQueueState`. Snackbar, Banner and Lens Toasts drop their throwaway `overlayQueueState<Unit>()`.
- **CG-03, live balloon colors:** `Modifier.balloonBackground` takes its colors as `() -> Int` (the existing `Int` overload stays as a one-line convenience calling it), redrawing when they change. Lens `Balloon(glass = false)` drops its `untrack`.
- **CG-05, glass tone after a theme switch:** no new public API. `GlassTone` re-seeds its estimate itself when the host's dark/light configuration changes, so skins need nothing. Delete the skins' workaround if any.
- **CG-06, indication colors outside `.clickable`:** `LNode.setIndication` captures the current owner when none was captured, so `RippleIndication` reads the theme from the right place. Test: dark theme, `Modifier.interaction(i).indication(i, ripple())` without `.clickable`, ripple uses the dark scheme's color.

### Verification

Each item: a test that fails before the change, then a mutation check (break it by hand, name the failing test). Touch target: a tap 10 dp outside a 20 dp checkbox's visual bounds toggles it; two adjacent small targets each get the taps nearest to them; TalkBack bounds are the expanded rect. Hidden semantics: the collapsed bar's accessibility tree has one title node. Emulator check for the visible changes.

## 3. Not in these lanes

Audit items that are design or API choices rather than core gaps stay for a later skins round: the Lens color contrast (R-03, R-05), dynamic color's neutral palette (R-02), `ToasterState` disposal (R-08), `enabled` on Lens `MenuItem`/`ToolbarButton` (R-10), deduplicating the skins' loops, checkmarks and indicators into core bases (D-05), API consistency (D-08), and the untested Lens components (§6 of the audit).
