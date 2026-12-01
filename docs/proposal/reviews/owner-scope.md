# Review: owner-bound coroutine scopes

Gemini (gemini-4-neon), 2026-11-30, reviewing the first draft of [OWNER-SCOPE.md](../OWNER-SCOPE.md). Claude checked the claims against the code; all held.

## Findings and decisions

1. **Must-fix: calling `handleError` from the exception handler is unsafe.** Failures surface off the graph thread, outside a flush (where `handleError` throws and kotlinx diverts it to the uncaught handler, so JVM tests pass silently) and inside tracking scopes; after `dispose()` the owner's `parent` is null. **Taken:** queue the routing on `Runtime.tasks`; a failure from a disposed owner is reported as uncaught.
2. **Must-fix: `StateHolder`'s scope swallowed failures on the JVM and wasn't safe after `close()`.** **Taken:** the same queued handler with no boundary; idempotent, synchronized `close()`; a shared cancelled scope after close.
3. **Must-fix: lazy `OwnerExt` init races on the process owner**, which background threads use. **Taken:** the process scope is created eagerly at attach under the host's lock.
4. **Should-fix: cancel in `disposeChildrenAndCleanups()`, not `dispose()`,** or re-running computations leak jobs; soften "never races". **Taken.**
5. **Should-fix: headless and test process hosts must flush on close;** `delay()` isn't on the virtual clock. **Taken;** virtual time recorded as a follow-up.
6. **Should-fix: `NavHost` must not cancel its caller's scope or create it eagerly.** **Taken.**
7. **Nits:** member property on `Owner`, shared cancelled singleton, `holderScope` on `StateHolder`, more tests. **Taken.**

Verdict: the shape (lazy per owner, separate holder scope, no `ProcessHost` wrapper) is sound; implement the revised design.
