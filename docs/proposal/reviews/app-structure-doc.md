# Review: APP-STRUCTURE.md

Gemini (gemini-4-neon), 2026-11-30, reviewing the first draft of [APP-STRUCTURE.md](../../APP-STRUCTURE.md). Claude checked the claims against the code; all held. All taken:

1. **Must-fix:** `createGraph<AppGraph>` named the annotation; the sample now uses `ChatGraph`, passes graph inputs and closes the graph.
2. **Must-fix:** only `InjectedNavHost` builds screen graphs; `NavHost` and `RouterHost` use `inject<T>()`, and `InjectedNavHost` lacks `transitionFor` (ROADMAP gaps).
3. **Must-fix:** `ProcessHost.secrets` is in `crow.ui`; state and data depend on `SecretStore` and the root binds it.
4. **Should-fix:** `internal` hides nothing in a one-module app; a feature's internals go in `<feature>.internal`, which a lint can check; "UI" means a file with an `@Ui` function.
5. **Should-fix:** the session rung names `@ScopeKey` and `@InScope`; where `query` descriptors and `QueryClient` live.
6. **Should-fix:** a section on async work, errors and forms.
7. **Should-fix:** leak checks are `subscriberCount(signal) == 0`; `Read<T>` goes through containers, leaves take plain values; atomic sealed states are one signal.
8. **Nits:** "no mandatory base classes"; holders survive unmounting below `keepAlive`, not dormancy.
