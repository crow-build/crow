# Review: the Chat refactor

Gemini (gemini-4-neon, consulting only), 2026-11-30, reading `agent/chat-refactor`. Claude checked every claim against the code; all held. All taken:

1. **Must-fix:** `awaitClose` ran on a normal finish too, so every finished turn cancelled its backend (a needless fal cancel request per image). Now only a flow cancelled before its terminal event cancels.
2. **Must-fix:** the 1→2 migration skipped threads with pre-version records that were edited later (branches interleaved) and left dropped replies' images behind. It now reproduces the old loader (pre-version records chain to the message before), breaks time ties by stored order, guards against cycles, and removes dropped replies' media records and files.
3. **Must-fix:** a reply going on to draw was briefly `Complete`; a Stop then saved an empty, unretryable `Complete`. It stays `Streaming` until the image is made. The turn also settles in `finally`, so an unexpected failure can't leave Chat stuck streaming.
4. **Should-fix:** `TurnRunner` closes with the graph, saving a running reply before the store closes.
5. **Should-fix:** Retry shows only on the last reply and not while one streams; `retry()` refuses while running; new timestamps never fall before the previous message.
6. **Should-fix:** unused imports removed, `resolveAccent` moved to `chrome/`, the viewer's delayed close runs on the root's owner scope.
7. **Should-fix:** tests for each of the above.
8. **Nit:** comments still describing versions reworded.
