# Agentic cloud: implementation review (Claude, 2026-12-15)

Gemini built [AGENTIC-CLOUD.md](../AGENTIC-CLOUD.md) steps 1 and 3–7 in one pass (`agent/agentic-cloud`, ten commits). Claude reviewed it: read the diff, ran the full suite and `checkBuildParity`, and drove the result end to end on a fresh `crow new` app built against the branch's libraries (headless session, CLI and MCP tools, hot reload, checkpoint, idle exit with a parked MCP proxy, keys, signed release).

## What works (checked live)

- `crow dev --headless --detach`: cold start 16.5 s with dependency resolution; snapshot 68 ms, act 33–75 ms, screenshot 40–100 ms (616×1371 at 1.5×, WebP ~6 KB).
- `crow_hot_reload` keeps state (15 ms on the agent side, 0.8 s with the compile); dark theme config; checkpoint then automatic resume on the next call (7.8 s).
- Small profile idle exit: the daemon checkpointed and exited after one idle minute; the parked MCP proxy restarted it on the next call and the session came back (10.9 s) without the client noticing.
- `crow build --release` fails without credentials, never falls back to the debug key, and minifies by default.

## Found and fixed

1. **Secrets drawn by a layer were not masked** (privacy). Masks used layout positions, so an `agentSecret()` node under a `graphicsLayer` translation or scale (an enter animation, a pager slide) was readable in screenshots. Masks now follow each layer's 2D transform exactly as `LNodeDraw` applies it; a 3D rotation masks the whole clip.
2. **`crow keys new` printed the upload keystore and its password** in a `fly secrets set` line, and kept the password nowhere else. On an agent's machine stdout is the model transcript. Credentials now go to `0600` files (`<appId>.properties` beside the key, and the project's gitignored `keystore.properties`); output carries paths only and the `fly` command reads the values when run.
3. **Showcase's build script generated a keystore with a hardcoded password** when a task name contained `checkBuildParity`. Reverted; the release App Bundle comparison runs when signing env is set, and `scripts/check-build-parity.sh` supplies a throwaway key.
4. **A wait that never matched answered "waiting for semantic act"** instead of the bridge's own message: `CrowDevAgent` guarded the act with exactly the bridge's budget and won the race (also true for `waitUntil` on phones before this branch). The bridge owns its deadlines; a wall-clock backstop 2 s later remains for a hung approval.
5. **Frozen clock check matched JSON substrings:** a tap on a button labelled "Wait" was refused and `waitUntil` was not. It reads each step's action now.
6. **The headless Dockerfile used a JRE**, but App Bundles are signed with `jarsigner` (JDK only); missing JDK tools now fail with what to install.
7. **`install.sh` linked crow into `/usr/local/bin` whenever writable**, which on an Intel Mac is Homebrew's, replacing any `crow` there. Linux only now, and it replaces only a link into a Crow home.
8. Small: fidelity notice printed twice; the missing-signing error now suggests `crow keys new`.

Each fix has a test that fails without it (checked by reverting the fix).

## Left open

- Real Fly.io Phase 0 (paid machines, founder) and a Play test app for `crow publish` (founder's Play account). Docker stand-in numbers: [AGENTIC-CLOUD.md benchmarks](../../benchmarks/AGENTIC-CLOUD.md).
- `crow publish` takes `apiBaseUrl`/`uploadBaseUrl`/`tokenUri` overrides on the daemon RPC (test hooks); harmless (the caller supplies its own credentials) but worth limiting to loopback.
- Shared-element overlays draw a node at interpolated bounds outside the tree walk; a secret inside a shared element mid-flight is not yet masked there.
