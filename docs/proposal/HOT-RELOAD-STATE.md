# Hot reload and screen state

Status: 2026-12-02. The first proposal (retain every object built in a `@Ui` body) was withdrawn after Gemini's review; the starter was fixed instead. A second gap, found while checking the fix, is fixed by A and B below (built 12-02; Gemini's review of the design couldn't run, its provider was signed out).

## 1. The starter lost its count on every reload (fixed)

`crow new` built `val counter = Counter()` in `HomeScreen`, where `Counter` held a signal. Hot reload keeps local `signal`s and six framework controllers, not other objects, so every edit reset the count (checked on rc.2 with the emulator).

**Withdrawn: retain every `val x = C(args)` in a `@Ui` body.** Gemini's review found it unsafe:
- it freezes value objects (`RoundedCornerShape(r)` keeps an old `r`, because the initializer's IR doesn't change when `r`'s does);
- a retained object holding a lambda keeps the old generation's signals and class loader alive;
- the proposed owner probe flags every holder that declares `val x by { }` (a derived node on the current owner), and disposing the probe breaks `currentCoroutineScope()` and `onSettled` captured during construction;
- a `val` inside `for` or `if` shares one slot across iterations or branches.

**Done instead: the starter follows the lifetime ladder** ([APP-STRUCTURE.md](../APP-STRUCTURE.md) §3). Component-lifetime state is a `signal` in the `@Ui` function, which hot reload keeps; the rules are a plain `object Counter` with no signals (§6), still tested by `CounterTest`. With `--inject`, `Counter` stays an App-scoped holder from the graph, which reloads don't touch. Verified on the emulator: three taps, a label edit, the count stays 3.

## 2. An edit to a file with no `@Ui` code was lost (fixed in rc.3)

Found while checking the fix: change `Counter.next` to add 10, save, tap, and the count goes up by 1.

**Why.** The device loads each delta in its own class loader over the app's loader, hiding only that delta's classes from the parent (`HidingParentClassLoader`). The delta holds the changed classes' families and nothing else (`IncrementalHotReloader`), and nothing reads `affectedHotKeys`. So:
- the new `Counter` is loaded, but no loaded code links to it: `HomeScreen`'s body was loaded from the APK or an earlier delta, and resolves `Counter` there;
- a later edit to `HomeScreen` ships a delta without `Counter`, which again resolves to the installed version.

The edit has no effect until the next `crow run`, and `crow dev` reports it as reloaded. Any change to a state holder, repository or rule (anything outside a `@Ui` file) behaves this way.

**Options:**
- **A. Restart when a reload can't apply.** If a delta has no `@HotComponent` body, reinstall and restart the app (as Flutter's hot restart does) and say why. State is lost, but the code that runs is the code on disk. Small: the daemon already builds and installs.
- **B. Ship what the edit affects.** Each delta carries the latest version of every class edited this session, plus the `@Ui` bodies that reference an edited class directly, and remounts those bodies. Edits to rules and stateless objects apply with state kept. Live instances of an edited class (an App-scoped holder) still have the old class, so a body that receives one fails its cast; the reload rolls back, and A's restart takes over.
- **C. Redefine classes in place** with ART's JVMTI class redefinition, as Android Studio's Apply Code Changes does: method bodies change for live instances too. The best result, and the largest change; it needs an agent attached to a debuggable app and has its own limits on structural changes.

**Decision (the founder, 2026-12-02): A and B, both in rc.3.** C stays a later option.

### Design

A *UI family* is a top-level class and its nested classes (`Outer`, `Outer$...`) when one of them declares a `@HotComponent` body; every other family is *plain*.

1. **Generations chain on the device (`CrowDevAgent`).** Each delta loads over the loader of the last delta that applied, not over the app's loader. A class edited earlier is then found in its own generation by every later delta, instead of the installed version. A delta whose reload rolled back doesn't become the parent.
2. **The host knows who uses what (`IncrementalHotReloader`).** The class analysis that already hashes each class also records the classes it references (its constant pool's class entries, which cover calls, fields and descriptors). Kept for every cached class, updated as classes are compiled.
3. **A plain family's edit ships its UI users.** When a reload changes classes of a plain family, the delta also carries every UI family with a class that references a changed class, and their bodies remount, now linked to the new classes. Changes inside UI families keep today's behavior: callers reach UI through stable shells and `HotRegistry`, so nothing else ships.
4. **When that can't be complete, restart (A).** If a class outside the delta that isn't in a UI family references a changed class of a plain family (a repository using an edited model, the DI graph building an edited holder), its live code would keep the old class. The outcome says the reload needs a restart and why; `crow dev` then rebuilds, reinstalls and restarts the app, and starts a fresh reload session from what it installed. It also restarts when the device rolls a reload back with a linkage error (`ClassCastException`, `LinkageError` and its subclasses), which is what a live instance of an edited class meets in a reloaded body.
5. **Copies made at compile time restart too.** Kotlin copies a `const val`'s value and an `inline fun`'s body into each caller, and a reload recompiles only the edited file. A changed public constant restarts the app; so does a changed inline function that a class outside the reload holds a copy of (its SMAP names the source class, and a `$i$f$<name>` local names the function). Found in self-review.
6. **`crow dev` says what happened:** `Counter.kt: reloaded 2 classes, remounted HomeScreen` or `Repo.kt: restarted the app (TasksGraphImpl uses the edited Repo, and the running app can't swap it)`.

Edits to `crow.jsonc`, resources and the manifest are out of scope, as today.

### Verified on the emulator (branch build, 2026-12-02)

- Default starter: three taps, a label edit (count stays 3), `Counter.next` changed to add 10 (the next tap gives 13, state kept), then another label edit (the next tap gives 23: the edited rule survives later reloads).
- A public `const val STEP` used by `Counter.next`: added, it reloads in place; changed from 50 to 7, the app restarts in 3.1 s with `the constant CounterKt.STEP changed, and code compiled against it keeps the old value`, and the next tap adds 7.
- `--inject` starter: editing the App-scoped `Counter` restarts the app in 3.2 s with `HsinjGraph uses the edited Counter, and the running app can't swap it`; the new rule runs, and hot reload keeps working afterwards.

### Changes after review

Gemini's review of the merged code (2026-12-02, after rc.3 was tagged) found these; fixed for rc.4:

- **The cache ran ahead of the app.** The reloader wrote new classes to its cache before the device confirmed them, so after a rollback or a needed restart the next save of the same file looked unchanged. Cache writes are now a transaction, committed only when the device applied the reload. An outcome that needs a restart now reports `ok = false` (so `crow mcp` and `live/reload` say so), and a restart that fails is shown as an error.
- **A class that failed to load was skipped**, the reload reported success, and the broken delta became the base of later ones. A delta class that doesn't load now fails the reload.
- **An edited model was swapped under live objects.** A data class used only by UI reloaded in place while signals and lists still held objects of the old class (a `ClassCastException` later, or state silently reset). An edited plain class that holds state (an instance field, a non-final static, a static object) now restarts the app; an `object` of functions still reloads in place.
- **Chained loaders kept every generation alive**, and lookups grew with each one. The device now routes each reloaded class to the newest delta that defined it (by generation), so superseded loaders can be collected; deltas are applied one at a time; resources come from the app.
- **The restart decision moved to the device**, which sees the exception and its causes: a `LinkageError`, an `ArrayStoreException`, or a `ClassCastException` naming a class of the delta (`needsRestart` in the reply). An error in a static initializer is the app's own.
- **Smaller:** a class named only inside generic type arguments (`List<Box<Item>>`) is now a reference; inline copies are matched through `$default` and module-suffixed names; inlining no longer counts as a reference (needless restarts); installed classes are indexed for inlining too.

Not fixed (as before this work): a plain helper declared in a file with `@Ui` functions and called from plain code keeps its old version; the docs say so.

Follow-up: on a brand-new `CROW_HOME`, the first `crow dev` took two minutes before "Hot reload ready" (a cold artifact cache); with a warm cache it's under 100 ms. Worth finding what that first session downloads.

## 3. Edits that only change literals

Compiling is the largest part of a hot reload, and an edit to a text, a size or a colour doesn't need it: the running code is right, one value in it isn't. The idea is Jetpack Compose's Live Literals.

1. **Compiler** (`HotLiteralLowering`, only with `hotReload=true`). A literal in a component's body becomes `HotLiterals.int(key, ordinal, 16)`, which returns 16 until it's replaced. This happens after `UiScopeLowering`, so dev code is lowered like release code. The class file, not the app, also gets a table of where each literal is in the source, with a hash of that source (`@HotLiteralTable`).
2. **Daemon** (`LiteralEdits`). On a save it compares the tokens of the old and new text. If only literals differ, and the table has each of them at that exact place with that exact value, it sends the new values (`CMD_APPLY_LITERALS`). An edit to comments or whitespace alone stops here too, with nothing to send.
3. **App** (`HotRegistry.applyLiterals`). Components whose literals changed remount in the same all-or-nothing transaction as a reload.

Rules that keep it honest:

- **When in doubt, compile.** Another type (`1` to `1L`), a literal outside a component (a `const val`, a default argument, a helper function), or anything the table doesn't confirm takes the normal path. So does any edit the app refuses.
- **Some literals are never replaceable:** the condition of a loop or branch (`while (true)`), which decides what the compiler generates, and shader source and uniform names, which it checks (CR4001 to CR4005).
- **The app checks too.** Each new value comes with the one it replaces, and a literal compiled with another value refuses it. That happens when the app was relaunched from its installed build after code edits.
- **Values always count from the compiled code.** The daemon keeps the text the app's classes came from, and each message holds all of a component's replaced literals. New code for a component drops its replacements, and code that ships again only because it uses an edited class gets them back.

Headless sessions still compile every edit.
