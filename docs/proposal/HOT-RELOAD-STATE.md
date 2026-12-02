# Hot reload and screen state

Status: 2026-12-02. The first proposal (retain every object built in a `@Ui` body) was withdrawn after Gemini's review; the starter was fixed instead. A second gap, found while checking the fix, is open below.

## 1. The starter lost its count on every reload (fixed)

`crow new` built `val counter = Counter()` in `HomeScreen`, where `Counter` held a signal. Hot reload keeps local `signal`s and six framework controllers, not other objects, so every edit reset the count (checked on rc.2 with the emulator).

**Withdrawn: retain every `val x = C(args)` in a `@Ui` body.** Gemini's review found it unsafe:
- it freezes value objects (`RoundedCornerShape(r)` keeps an old `r`, because the initializer's IR doesn't change when `r`'s does);
- a retained object holding a lambda keeps the old generation's signals and class loader alive;
- the proposed owner probe flags every holder that declares `val x by { }` (a derived node on the current owner), and disposing the probe breaks `currentCoroutineScope()` and `onSettled` captured during construction;
- a `val` inside `for` or `if` shares one slot across iterations or branches.

**Done instead: the starter follows the lifetime ladder** ([APP-STRUCTURE.md](../APP-STRUCTURE.md) §3). Component-lifetime state is a `signal` in the `@Ui` function, which hot reload keeps; the rules are a plain `object Counter` with no signals (§6), still tested by `CounterTest`. With `--inject`, `Counter` stays an App-scoped holder from the graph, which reloads don't touch. Verified on the emulator: three taps, a label edit, the count stays 3.

## 2. An edit to a file with no `@Ui` code is lost (open)

Found while checking the fix: change `Counter.next` to add 10, save, tap, and the count goes up by 1.

**Why.** The device loads each delta in its own class loader over the app's loader, hiding only that delta's classes from the parent (`HidingParentClassLoader`). The delta holds the changed classes' families and nothing else (`IncrementalHotReloader`), and nothing reads `affectedHotKeys`. So:
- the new `Counter` is loaded, but no loaded code links to it: `HomeScreen`'s body was loaded from the APK or an earlier delta, and resolves `Counter` there;
- a later edit to `HomeScreen` ships a delta without `Counter`, which again resolves to the installed version.

The edit has no effect until the next `crow run`, and `crow dev` reports it as reloaded. Any change to a state holder, repository or rule (anything outside a `@Ui` file) behaves this way.

**Options:**
- **A. Restart when a reload can't apply.** If a delta has no `@HotComponent` body, reinstall and restart the app (as Flutter's hot restart does) and say why. State is lost, but the code that runs is the code on disk. Small: the daemon already builds and installs.
- **B. Ship what the edit affects.** Each delta carries the latest version of every class edited this session, plus the `@Ui` bodies that reference an edited class directly, and remounts those bodies. Edits to rules and stateless objects apply with state kept. Live instances of an edited class (an App-scoped holder) still have the old class, so a body that receives one fails its cast; the reload rolls back, and A's restart takes over.
- **C. Redefine classes in place** with ART's JVMTI class redefinition, as Android Studio's Apply Code Changes does: method bodies change for live instances too. The best result, and the largest change; it needs an agent attached to a debuggable app and has its own limits on structural changes.

**Recommendation:** A now, so `crow dev` never runs stale code silently; then B, which makes the common case (editing a rule or a stateless helper) apply in place. C stays a later option.

Until then, the [hot reload docs](../../site/content/docs/tools/hot-reload.mdx) say that edits outside `@Ui` code need `crow run`.
