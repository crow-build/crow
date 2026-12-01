# crow-signals

Crow's pure-JVM reactive core: Solid 2.0 semantics in zero-dependency Kotlin (`checkCorePurity` verified, zero `android.*` imports).

```kotlin
root {
    var count by signal(0)
    val doubled by { count * 2 }                 // a real Derived, memoized

    effect({ doubled }) { value, prev ->         // split effect: track, then run
        println("doubled: $prev -> $value")
    }

    count++
    check(doubled == 2)                          // reads are always fresh
    flush()                                      // reactions run here (batched)
}
```

## What's implemented

| Area | API |
|---|---|
| Sources | `signal`, `externalSignal`, `intSignal`, `longSignal`, `floatSignal`, `doubleSignal`, `booleanSignal`, `var x by signal(…)` |
| Derivations | `derived(lazy, equality) { }`, `val x by { }` |
| Reactions | `effect(track) { value, prev -> }`, `renderEffect`, `reaction`, `bind`, `bindInt`, `LocalGraph` |
| Async & Transitions | `resource`, `LoadingBoundary`, `isTransitionPending`, `action`, `optimistic`, `until`, `Lane.Immediate` |
| Scheduling | `flush()`, `flush { }`, `Reactivity.scheduler`, `Dispatchers.Crow`, cascade guard |
| Ownership | `root`, `detachedRoot`, `onCleanup`, `currentOwner`, `runWithOwner`, `Owner.active`, `untrack`, `onSettled` |
| Context | `contextOf(default)`, `contextOf<T>()`, `Context(value) { }`, `.current` |
| Errors | `catchErrors(onError) { }`, errors as values in derived, rethrow after flush |
| Inspection | `@SignalInspection` cold-path `SignalInspector` hook (zero allocations when `null`) |

Semantics (RFC §5): writes apply immediately and reads are always fresh and glitch-free; only reactions are batched to the next flush. Writes inside a derived value or an effect's track throw `ReactiveWriteInOwnedScopeException`. Derived values not kept alive by an owner (`lazy`, or created with no owner) detach from their sources while unobserved, so they can't leak.

## Algorithm

Push-pull with version stamps (see `Graph.kt`): a write marks transitive subscribers stale; a read refreshes the node by checking its dependencies in read order against the versions recorded on each edge, and recomputes only on a real change. Glitch-free and minimal, diamonds included.

## Tests

- `CoreSemanticsTest` — one test per semantic rule.
- `DifferentialFuzzTest` — random graphs checked against a naive reference evaluator for freshness, glitch-freedom, minimal recomputation, exact effect scheduling, and leak-freedom. Default 2,000 seeds; the CI gate is 100,000:

```bash
gradle :crow-signals:test -Pcrow.fuzz.seeds=100000
```
