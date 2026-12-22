# Structuring a Crow app

How to lay out a Crow app's code so it stays easy to change at 3 screens and at 30. Crow has no architecture module and no mandatory base classes: signals, `crow-inject`, `crow-query`, `crow-store` and the navigators already give the structure. This page says how to use them together.

The rules are ordered by how much they matter. Each one says why, so you can tell when it doesn't apply.

## 1. Packages: by feature, once the app grows

Up to about three screens, one package is fine. Past that, package by **feature**, not by layer:

```
app/
  App.kt                 // @CrowApp, @CrowApplication, the @AppGraph
  chat/                  // a feature: its screens, state and logic together
    ConversationScreen.kt
    Composer.kt
    ConversationState.kt
    TurnRunner.kt
  threads/
  settings/
  data/                  // shared persistence and backends used by several features
  chrome/                // app-wide UI: navigation bar, sheets, theme glue
```

- **Why:** a change usually touches one feature. With `ui/`, `state/` and `model/` packages it touches every package, and every package grows into a pile.
- A feature owns its screens, its state holders and its pure logic. Code two features both need moves to `data/` (state and storage) or `chrome/` (UI), not into one of the two features.
- **No Gradle module per feature.** Modules buy build isolation that a Crow app doesn't need (crow-build compiles incrementally) and cost wiring. Split into modules when a part is reused by another app.

## 2. Import rules

1. **Features don't import each other's internals.** A feature's surface (its routes, its screens, an interface) sits at the top of its package; everything else goes in `<feature>.internal`. Other features import only the top level, and shared code comes from `data/` or `chrome/`. *Why a subpackage:* Kotlin's `internal` is module-wide, so in a one-module app it hides nothing; a package name is something a lint can check.
2. **UI never imports a backend.** Screens read state holders and repositories; only those talk to HTTP clients, databases and SDKs. *Why:* the UI stays previewable and testable with fakes.
3. **State and data never import `android.*`, `crow.ui` or a design system.** No `Context`, no `crow.material3` or `crow.lens` types in state holders, repositories or models. They depend on plain interfaces (`SecretStore`, a data directory, a backend), and the root binds the real ones once (§7). *Why:* this code then runs in plain JVM tests, and changing the design system never touches it.
4. **Logic doesn't import UI.** A parser, a reducer or a scheduler is a plain class with no `@Ui` in sight.

For these rules, a file with an `@Ui` function is UI; everything else is state, data or logic.

## 3. Where state lives: the lifetime ladder

Put each piece of state on the **lowest rung** that outlives what it needs to:

| Lives as long as | Use | Example |
|---|---|---|
| The component is mounted | `var x by signal(...)` in the `@Ui` function | a pressed state, a text field's draft before send |
| The screen, across process death | `var x by saved(...)` in the `@Ui` function | a scroll anchor, a selected tab |
| The back-stack entry, shared by its parts | `@Inject @Scoped(Screen::class) class XState : StateHolder()` with `saved(...)` inside; without DI, `retainedInEntry(key) { XState() }` | a conversation being viewed |
| A signed-in session, per user | `@KeyedScope` scope with an `@ScopeKey`, bindings marked `@InScope`, hosted by `ScopeHost` | the account's caches |
| The process | `@Scoped(App::class)`, built by the graph from `@CrowApplication` | repositories, the turn runner |

- **Never create process state in `@Ui fun App()`.** `App()` runs again when the activity is recreated, so anything created there is rebuilt and loses its state. Create the graph in a `@CrowApplication` function and receive it as `@Once` (`crow new --inject` does this).
- **A `StateHolder` is optional.** Use one when several components of a screen share state, or the state must survive the screen being unmounted below `keepAlive` (or sitting in forward history). A screen with one text field doesn't need one.
- **Server data:** a `query(...)` is a stateless descriptor, a top-level `val` in the feature or in `data/`, never a holder field. Its cache, the `QueryClient`, lives on `App`, or on the session scope when data belongs to one account (so signing out drops it), and reaches screens through `LocalQueryClient`.

## 4. The shape of state

- **One signal per field, not one `UiState` copied on every change.** Crow updates exactly the nodes that read a signal. With one `UiState` data class, every `.copy()` notifies every reader, and you rebuild what Crow was built to avoid. The exception is state whose parts must change together: a sealed `SignedOut` / `SignedIn(user, token)` is one signal.

  ```kotlin
  @Inject @Scoped(Screen::class)
  class ConversationState(
      private val route: Conversation,
      private val repo: ThreadRepository,
      private val runner: TurnRunner,
  ) : StateHolder() {
      var draft by saved("")
      val messages: Read<List<Message>> = repo.messages(route.threadId)
      val sending by { runner.isRunning(route.threadId) }

      fun send() {
          val text = draft.trim()
          if (text.isEmpty()) return
          draft = ""
          runner.start(route.threadId, text)
      }
  }
  ```
- **Derive, don't copy.** A value computed from other state is `val x by { ... }`, never a second signal you keep in sync by hand.
- **Pass the reactive thing through containers, read it at the leaf.** A list or a layout in the middle can pass a `Read<Message>` (or the live item) down, so only the row reads the fields it shows and the container never updates. A reusable leaf component still takes plain values: the compiler already turns its parameters into live getters. "Always hoist to plain values" at every level is a Compose habit that costs updates in Crow.
- **Actions are plain methods** on the holder or repository (`send()`, `rename()`), not an event `sealed class` routed through a reducer.

## 5. Async work, errors and forms

- **Reading:** `resource { }` or a `crow-query` query, shown under `Loading { }` and `Errored { }` boundaries. No hand-written `isLoading` / `error` signals.
- **Writing:** `action { }` gives `isPending` and `error`, rolls back optimistic updates on failure, and is cancelled when its owner goes.
- **Work that yields no value** (a stream, a debounce, polling): launch it on a scope that dies with its owner ([OWNER-SCOPE.md](proposal/OWNER-SCOPE.md)). In a `StateHolder`, `holderScope`; in `@Ui` code, capture `currentCoroutineScope()` while mounting and launch from it in handlers. Never build your own `CoroutineScope`.
- **Forms:** `crow-schema`'s `FormState` for validated multi-field input; a single field is just a signal.

## 6. Logic in plain classes

Anything with rules (parsing a stream, merging edits, choosing a retry delay, ordering threads) is a plain class or function: no signals, no `@Ui`, no I/O. The state holder calls it.

- **Why:** it's tested in milliseconds without a UI, and rules with invariants get **property tests** (random inputs against a simple model), which catch what example tests miss.
- Keep I/O at the edges: a repository does the I/O and hands plain values to the logic.

## 7. A testable root

Everything the app depends on that varies between runs comes from the graph: the clock, ID generation, stores, backends, the network. The root binds the real ones from the process once:

```kotlin
@AppGraph(inputs = [ProcessHost::class])
interface ChatGraph { val runner: TurnRunner }

@Provides(App::class) fun secrets(process: ProcessHost): SecretStore = process.secrets

@CrowApplication
fun createAppGraph(process: ProcessHost): ChatGraph = createGraph<ChatGraph>(process)
```

Tests and previews build the same graph with fakes, and close it when done:

```kotlin
// ChatBackend and Clock are the app's own interfaces.
createGraph<ChatGraph>(TestProcessHost()) {
    replace<SecretStore>(InMemorySecretStore())
    replace<ChatBackend>(FakeBackend(script))
    replace<Clock>(FixedClock(at))
}.use { graph -> /* … */ }
```

So a test never needs a real server, a real disk or a real clock, and a preview renders any screen with data you choose.

## 8. Everything is owned

Anything a component or holder registers (an `effect`, a listener, a timer, a subscription, a coroutine) is tied to its owner and released with it: `onCleanup { }` in `@Ui` code, `onCleared()` in a `StateHolder`. An unowned `postDelayed` or listener outlives its screen, leaks it, and fires into a dead UI. Tests can check this: after a screen is gone, assert `subscriberCount(signal) == 0` on the signals it read.

## 9. Navigation

- Typed routes in code (`NavHost`, `InjectedNavHost`) and file routes (`build.crow.routes`, `RouterHost`) are both first-class. **File routes are not mandatory.** Use them when the app is a tree of URL-like pages with deep links; keep typed routes when screens have custom transitions, gestures or a pager-first home.
- **Only `InjectedNavHost` builds screen graphs:** its screens are `@Inject @Ui` functions with `Screen`-scoped holders, made per entry and disposed when the entry leaves. Under `NavHost` and `RouterHost`, screens get bindings with `inject<T>()` and have no `Screen` scope. All three hosts pick per-change transitions with `transitionFor = { below, above -> … }`. The missing `Screen` scope under `RouterHost` is on the ROADMAP ("Router and inject gaps").

## 10. Size

There's no line limit. Split a file when it does **more than one job**, by responsibility, not to hit a number: a 700-line screen that is one cohesive layout is fine; a 300-line class that streams, persists and formats is three classes. Crow's own big files are split this way when they're touched.

## 11. Anti-patterns

| Don't | Why | Instead |
|---|---|---|
| One `UiState` data class + `.copy()` | Every change notifies every reader | One signal per field; one sealed state only for parts that change together (§4) |
| A `StateHolder` or use case per screen by rule | Extra layer with no owner | Use one when state is shared or must outlive the screen (§3) |
| Gradle feature modules | Wiring cost, no benefit for one app | Feature packages (§1) |
| "Always hoist" to plain values at every level | Wider updates in Crow | Pass `Read<T>` through containers (§4) |
| Graph, repositories or clients created in `@Ui fun App()` | Rebuilt on activity recreation | `@CrowApplication` + `@Once` (§3) |
| `Context`, `crow.ui` or design-system types in state and data | Untestable on the JVM; tied to one design system | Plain interfaces bound at the root (§2, §7) |
| Hard line limits | Splits by size, not responsibility | Split by job (§10) |
| Mandatory file routes | Loses custom transitions and gestures | Pick per app (§9) |

## How this is checked

Today: by review, `subscriberCount` leak assertions, and the plain-JVM tests that rule 2.3 and §6 make possible. Planned (HISTORY.md, "App structure & code health"): `crow lint` checks the import rules and warns on size, and compiler warnings (`CR30xx`) catch Crow-specific mistakes such as `createGraph` in `@Ui` or an unowned timer.

Raven (`apps/raven`, formerly Crow Chat) is the reference app laid out this way.
