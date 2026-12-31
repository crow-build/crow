# Raven: an on-device agent for Android

Status: maintainer spec, 2026-11-30. Raven replaces Crow Chat ([CHAT-APP.md](CHAT-APP.md), [CHAT-V1.md](CHAT-V1.md)) as Crow's first flagship app. The decisions below are the user's; the details are mine. The chat UI already specified in CHAT-V1 (pager shell, follow-bottom scroll, images through the `generate_image` tool, the Media page) carries over unless this document changes it.

**Raven** is a personal agent that **runs on the phone**. Each of its bots is **a raven** (after Odin's ravens Huginn and Muninn, "Thought" and "Memory", who fly out every day and report back). In code the bot is `Agent`. Below, "the agent" means the whole system and "raven" means one bot.

## Decisions (user, 2026-11-29 and 2026-11-30)

| Topic | Decision |
|---|---|
| Product | An **open-source product** (Apache-2.0), used daily, not just a showcase. Crow Chat is refactored into it. |
| Name | **Raven**; store title **RavenAI**; bots are **ravens**. Trademark and store-listing conflicts still to check. |
| Application ID | **`build.crow.raven`** (the user is buying crow.build, 2026-11-30; Crow's Maven group becomes `build.crow`). |
| Harness | Written **from scratch in Kotlin**. No existing harness embedded or ported (no Codex or Claude CLIs, pi, opencode). |
| Inspiration | Ideas come from **Vercel Labs** projects only (just-bash, bash-tool, agent-browser, json-render, skills). No ACP. Don't add every idea found. |
| Runtimes | Embedding real runtimes is fine: CPython, esbuild, our own FFmpeg build, ML Kit. |
| Models | **Cloud models only**, any provider, the user's own key. On-device language models are out. Small on-device ML (speech, OCR, segmentation) is fine. |
| Root | **Not supported.** The top tier is Shizuku or device owner. |
| Outside clients | No MCP-server mode. The phone is not a backend for laptop agents. |
| Permissions | The phone pool and per-raven scopes (§4), Simple mode by default, Strict optional. |
| Server | None needed. An optional one may come later; it never sees user data in plain text. |
| Distribution | A Play build with fewer powers and a full build (direct APK or F-Droid) from one codebase. |
| Voice | **After version 1.** Speech chain or speech-to-speech is decided then. |
| Drive backup | **After version 1**, before the first public release. Version 1 keeps manual export and a backup-ready archive. |
| Hub | Verified skills are signed by the maintainers after review. |

## 1. Why it wins

Grok Bot, OpenAI Dots, Claude Duet and Meta Muse all run the agent on **a cloud computer the vendor owns**; the phone is only a window. Open-source agents (OpenClaw, Hermes Agent and others) run on servers or laptops. **None runs the agent on the phone itself.** Raven does: the agent, its memory, inbox, secrets, every action and every log live on the device. Only the context for each model call leaves it, sent to the provider the user picks.

1. **The phone as the agent's body** (the headline): senses (notifications, screen, location, calendar, health, camera, photos) and hands (accessibility, intents, the user's own logins). Cloud agents can't copy this.
2. **Generative native UI and mini-apps** (the second headline): answers made of real native components; later, widgets and small apps that persist.
3. **Safety by construction:** provenance tracking, per-raven scopes, a vault the model never sees.
4. **Durable, replayable runs:** no run is lost to a kill or reboot; any run can be replayed step by step.
5. **Privacy receipts:** the exact text that left the phone, for every run.
6. **Measured quality:** real-device numbers, published, against competitors' Android apps.

Honest limits: the same cloud models as everyone; when the phone is off, the agent is off; heavy jobs suit a cloud computer better; on Play, the agent can't operate other apps.

## 2. Architecture

**Always-on means durable and event-driven.** The agent sleeps between runs and wakes on events, following Anthropic's *Building always-on agents*:

1. **Inbox:** one durable table per raven that every source writes to (user messages, notifications, timers, other ravens). Events that arrive together become one run.
2. **Timers:** follow-ups the agent sets and recurring schedules; the scheduler adds them to the inbox when due.
3. **Memory:** markdown files. A short index loads with every run; details are read when needed.
4. **Deferred approvals:** when an action needs approval, the run ends and saves mid-call. The user's answer arrives as an inbox event and resumes it.
5. **Outbox:** outgoing messages and notifications, paced. "Start quiet and earn attention."

A **run** is one wake-up: events arrive → the session resumes → the loop runs → state is written back.

- **Every step is an append-only event**, including model replies, tool calls and tool results.
- **Exact resume** after a process kill, reboot or dead battery. Proven by chaos tests that crash at random points (JVM) and by `kill -9` on a device.
- **Exact replay:** re-run any run from its log with the recorded model replies. It answers "why did you do that?" and makes bugs reproducible.
- **On Android:** a foreground service during runs; WorkManager and AlarmManager for timers (exact timing needs the exact-alarm permission); event triggers are the responsive path. Watch thermal status; heavy work can wait for charging. Long work stays in our own processes (Android 12+ kills busy child processes).

## 3. Ravens

- A raven has an identity, **one ongoing conversation**, its own memory, triggers and model, and **its own permission scope** (§4).
- Each job shows as a **collapsible task card** in the conversation. The conversation never fills up: it's an append-only log with summaries plus memory files, and the full history stays searchable.
- **Ravens talk by sending events to each other's inboxes.** Short-lived helpers do parallel work inside a task.
- **The primary raven** is created during onboarding. It's the front door (opening the app, long-pressing power), routes work or offers to create a specialist ("I'll make a Shopping raven for this. OK?"), owns the morning brief, and keeps the shared `USER.md`. It reads broadly and acts narrowly: actions go to the raven that holds the scope.
- **Soul, identity, rules:** soul is tone and values; identity is name, avatar, color; rules are the job and its limits. Edited as a form, raw text underneath. A raven can suggest changes; the user approves. **Safety rules always rank above the soul.** The avatar is alive (shaders and motion) while the raven thinks and works.
- **No lock-in:** ravens are open files; any model, a different one per raven; a budget cap and cost display per raven.

**What changes from CHAT-V1:** page 0 lists ravens instead of threads, and page 1 is the selected raven's conversation (the primary on launch), not a new empty chat. **Message versions are gone** (no edit or regenerate with `‹ 2/3 ›`): the conversation is one log, like a messaging app. A message can be edited or unsent until it's seen (§6); after that, a correction is a new message. Retry stays for failed replies. Page 2 (Media) stays, and ravens draw through the `generate_image` tool when asked.

## 4. Permissions

**Android tiers:**
1. **Runtime permissions** (contacts, calendar, location, photos, camera, microphone, notifications, Health Connect…) plus intents, which need none.
2. **Special access** the user enables in Settings: the notification listener (read every notification, reply inline, tap actions), accessibility (read and operate any app), all files, usage access, overlays, default roles (assistant, SMS, call screening), screen capture.
3. **Shizuku or device owner**, without root (later).

Limits at any tier: secure screens capture black; no getting past the lock screen, biometrics or payment confirmations; no access to other apps' private data.

**The phone pool and raven scopes:**
- Android grants each permission **once, to the app**. Everything granted forms **the phone pool**.
- Ravens **borrow a scope from the pool**; nothing is granted twice. A new raven's scope is confirmed on one card ("Shopping raven will use: browser · vault: Amazon login · location · payments (always asks)" → [Create] [Edit]).
- A raven asks mid-task only for something not in the pool yet; then Android's own dialog appears once, for the whole app. Grants: once, for this task, or always.
- **Always ask** (biometrics for high-value items), whatever the scope: money; acting as the user toward other people; irreversible actions; credentials.
- **Simple mode** (default: scopes from templates or the primary's proposal) or **Strict** (each raven starts empty).
- **"Who can do what":** one screen of ravens × capabilities, every switch revocable, the activity log one tap away.

## 5. Safety

- **Provenance tracking** (DeepMind's CaMeL idea): everything from notifications, web pages, emails and other outside sources is **untrusted**. Any action whose inputs came from untrusted data needs approval, whatever the model decides. Prompt injection is stopped by construction, not detected.
- **The vault:** logins, cards, identities, addresses, secure notes, encrypted with Keystore keys; high-value items unlock only after a biometric check. **The model sees placeholders** (`{{vault:visa-main}}`); the harness swaps in the value at the moment it types. Items are **bound to domains and apps**, have a per-item policy (which ravens, approval, biometrics), and every use is logged.
- **Privacy receipts:** each run shows, word for word, what went to the provider, with hidden items marked.
- Optional rule: hide 2FA codes, bank alerts and the like before they reach the model.

## 6. Conversation

- **Message states:** ✓ sent (in the inbox, works offline); 🕓 waiting for network; ✓✓ seen (**included in what the model read**); … working (showing *what*).
- **Several messages in a row:** while idle, messages within a short window become one run. Mid-run, a new message joins at the next safe point (after the current tool call), so the agent changes course without starting over. **Stop** interrupts. Before ✓✓ a message can be edited or unsent.
- **Form cards:** when a web form or app screen needs input, the harness reads its fields and renders **native fields in the conversation**. The agent pre-fills what it knows. Sensitive fields go from the user straight to the page or the vault, never through the model. A paused form works like an approval.
- **The agent reaching out:** questions arrive as notifications **with buttons and inline reply**. Each raven has its own notification channel, a message budget and quiet hours, and respects Do Not Disturb. Check-ins are opt-in.

### 6.1 Markdown, the best anywhere

- **Streaming without jank:** only the last open block is re-parsed; finished blocks never change, so their nodes are never touched again. No layout jumps and no flicker on half-written syntax (an open `**`, an unclosed fence, half a table). Smooth at 100+ tokens per second.
- **Syntax:** CommonMark plus GitHub's extensions (tables, task lists, strikethrough, autolinks, footnotes), collapsible sections, inline and block math, Mermaid diagrams drawn natively, images, citations.
- **Code blocks:** highlighting that updates as code streams in; language label, copy button, wrap or horizontal scroll, optional line numbers.
- **Tables:** horizontal scroll, header kept in view, full-screen view.
- **Right-to-left done right:** Persian, Arabic and Hebrew mixed with English and code.
- **Selection across blocks**, copy as markdown or plain text; TalkBack structure for headings, lists, tables and code; virtualized long answers.
- **Unstyled base, styled by design systems.**
- **Proven:** passes the CommonMark spec suite; a property test shows any chunking of a stream renders exactly as the whole text at once; streaming frame times measured on a device against leading chat apps.

## 7. Capabilities in version 1

- **Notifications:** read and reply inline through the notification listener. This is also the Gmail route for now (Gmail's API needs a paid yearly security assessment).
- **The assistant role:** long-press power opens the primary raven with the current screen as context.
- **Intents:** email, share, maps, alarms, calendar events, dialing, app deep links.
- **The agent's own browser** (WebView): the user logs in once and cookies persist; logins are filled by **the user's password manager** after a tap. Page snapshots with element references, actions on references, screenshots and console output (from agent-browser). Passkeys, CAPTCHAs and payment confirmation are handed to the user.
- **Web search:** `web_search` runs one search through OpenRouter, paid from the person's credits, in a request of its own that carries only the query and the date. The raven gets the answer and its pages as untrusted content (`web:search`), so its next side effect asks, a further search included. It starts at Ask in every template, a reply makes at most five, and each step shows its sources and its cost. It isn't OpenRouter's search inside the raven's own request, because pages would then reach the model without the harness knowing.
- **Workspace tools:** `read`, `write`, `edit`, `glob`, `grep` limited to the raven's workspace, plus `sh`, a confined bash subset interpreted in process (R6e, [RAVEN-R6.md](RAVEN-R6.md) §6), off until the app turns it on.
- **Native components in answers** (the json-render idea): the agent writes a JSON spec limited to an allowed list (cards, tables, forms, approval sheets, charts) and Raven renders real components.
- **Manual export:** all state in one archive format, secrets kept apart, so the Drive backup is only "encrypt and upload" later.

## 8. Later releases

Compiled routines (a learned routine replays as a fixed script with no model call) and watch-once recording; mini-apps and widgets; voice calls; the encrypted Drive backup (before the first public release); skills (agentskills.io `SKILL.md` with enforced Android capabilities in the frontmatter) and the reviewed hub; MCP as a client of remote servers; media work (Media3, our own LGPL FFmpeg, ML Kit); CPython and esbuild; Telegram as a second channel; AndroidWorld scores in CI; Wear OS and Android Auto; agent home (Raven as the home screen); tier 3.

Play: the Play build has tier 1, the notification listener, the assistant role, intents and per-folder files. Play's January 2026 policy bans accessibility used to "autonomously initiate, plan, and execute actions", so operating other apps is the full build only.

## 9. Crow building blocks

Raven pulls these into Crow. Each is built to Crow's bar: explicit API, KDoc, tests, unstyled where it's UI, styled by Lens in the app. Never work around a core gap in the app.

**New modules:**

| Module | Kind | What |
|---|---|---|
| `crow-agent` | JVM | The harness: event log, inbox and runs, the loop, tools defined with `crow-schema`, model providers (the OpenRouter client moves here from `apps/chat`), deferred approvals, scopes and provenance, vault placeholders, memory, timers, replay, receipts. No `android.*`, so it's tested fast on the JVM with a fake clock and fake models. |
| `crow-agent-android` | Android | The body: foreground service, timer scheduling, notification listener, assistant role, intent tools, the phone pool, vault storage with biometric keys, outbox notifications with actions and inline reply. |
| `crow-agent-ui` | Android | Unstyled AI behaviors, named after shadcn AI Elements: message, reasoning, tool and trace rows, task card, approval card, message states, shimmer. |
| `crow-lens-agent` | Android | The Lens look for agent UI, built only on `crow-agent-ui` (as `crow-lens` is built on `crow-ui`). Plain Lens apps don't carry agent code. |
| `crow-markdown` | Android | Streaming markdown (§6.1): an incremental parser and an unstyled renderer. |
| `crow-browser` | Android | A WebView for agents: snapshots with references, actions, screenshots, console, form-field extraction, password-manager filling. |
| `crow-genui` | Android | JSON spec → native components from a catalog the app supplies (a core module can't know Lens), checked with `crow-schema`. |

`crow-agent-ui` and `crow-markdown` join the core list in `checkCoreIndependence` (no design-system imports); `crow-lens-agent` is a design system. Where markdown's Lens styling lives is decided in R4. Later modules: `crow-mcp`, `crow-voice`, `crow-widget`, `crow-python`, `crow-media-ffmpeg`.

**Core extensions:**

1. **`crow-store`:** a durable append-only log (the event log and inbox) with crash-safe appends; an archive format for export and import with secrets kept apart; `SecretStore` keys that need a biometric check.
2. **`crow-schema`:** parse untrusted JSON text (tool arguments, UI specs) and check it against a schema, with errors worded so the model can fix its call.
3. **`crow-ui`:** text drawn with a `Brush` (shimmer; CHAT-V1 Core 2).
4. **`crow-system`** (new, [SYSTEM.md](SYSTEM.md)): notifications with actions and inline reply, background work, exact alarms, foreground work, permission status without a screen.

## 10. Slices

| Slice | What | Depends on |
|---|---|---|
| R0 | Finish Crow Chat's planned work: D (chat model picker; the image model picker is done). C2 and the `generate_image` tool merged 2026-11-30. **Done 2026-11-30:** the chat model picker | — |
| R1 | Rename: `apps/chat` → `apps/raven`, label RavenAI, ID `build.crow.raven` (a fresh install on the phone; old chats don't carry over); remove message versions. **Done 2026-11-30** (versions went with the Chat refactor; Kotlin package `crow.raven`, data in `files/raven/`) | R0 |
| R2 | Harness core: `crow-agent` with the durable log, inbox, loop, OpenRouter provider, deferred approvals, replay, archive format; JVM chaos tests | `crow-store` log, `crow-schema` JSON |
| R3 | Agent UI: `crow-agent-ui` plus Lens styles, message states, trace and reasoning rows (CHAT-V1 slice B, minus markdown) | Text `Brush`, R2 |
| R4 | Markdown: `crow-markdown` (§6.1) | — (parallel with R2) |
| R5 | Ravens: onboarding and the primary, more ravens, soul and identity, `USER.md`, memory and workspace tools, the ravens page | R2, R3 |
| R6 | Always on: `crow-agent-android` service, timers, resume after `kill -9` on a device, outbox, questions as notifications | R5, `crow-system` |
| R7 | Safety: phone pool and scopes, "who can do what", provenance, always-ask with biometrics, the vault, receipts | R6 |
| R8 | Phone body: notification read and reply, the assistant role, intent tools | R7 |
| R9 | Browser: `crow-browser`, form cards, password-manager filling | R7 |
| R10 | Generative UI: `crow-genui` | R3 |
| R11 | Manual export and import | R2 |

**R5 in three parts (2026-12-05):**

- **R5a, `crow-agent` (done):** a raven is a folder of open files (`IDENTITY.md` as `key: value` lines, `SOUL.md`, `RULES.md`, `workspace/memory/INDEX.md`) in an `AgentDirectory`, with the shared `USER.md` beside them; ids are slugs of the name, there is one primary and it can't be deleted. `WorkspaceTools` (`read`, `write`, `edit`, `glob`, `grep`, `sh`) are confined to the workspace by canonical path (no `..` or symlink escape; `USER.md` maps to the shared file and only the primary writes it; `sh` always asks). `AgentPrompt.compose` orders the prompt safety → job (rules) → who you are (identity, soul) → `USER.md` → memory index → workspace, so safety ranks above the soul. `AgentRunner` reads its system prompt per run, so a memory written in one run is in the next.
- **R5b, the app on the current reply path (done):** onboarding makes the primary (name, avatar, color, the person's name into `USER.md`); page 0 is the ravens page (each raven with its last message, "About you" to edit `USER.md`, chats from before ravens, a button for a new raven); each raven has one conversation (`raven:<id>`) on page 1, the primary's on launch; the raven editor (name, avatar, color, soul, rules; delete for all but the primary, which takes its conversation and images with it). Replies send the raven's composed prompt and only the latest 40 turns. The reply path (`TurnRunner`) has no tool loop, so the prompt leaves out the file tools (`workspaceTools = false`) and nothing writes memory yet: R5b is a step toward R5c, not something to use daily without it. Ravens' files back up with the chats (Android Auto Backup, as `crow.jsonc` already allows).
- **R5c, replies on `crow-agent`** (from Gemini's R5 review, 2026-12-05; built 2026-12-06 on the same branch): a raven's conversation runs on `AgentRunner` (`RavenReplies`) with its durable log and inbox in its home, `OpenRouterProvider` and the workspace tools, so memory and `USER.md` writes are real. `ReplyContext` and the turn cap are gone; `TurnRunner` stays only for chats from before ravens. The core work is in [RAVEN-R5C.md](RAVEN-R5C.md):
  1. **Taint follows what the model sees (done):** a request is tainted by its system prompt or any message in its window, a tainted request's reply stays tainted until the person starts fresh, and files carry provenance (sha256 records outside the workspace), so a raven reads and writes its own notes freely and outside text never becomes trusted without the person's look.
  2. **A history window (done):** the latest 40 exchanges within 200,000 characters, never splitting a tool call from its result.
  3. **Provider parity (done):** reasoning (and `reasoning_details` echoed across tool turns), refusals, a stream cut short, typed errors with `Retry-After`, `max_tokens`, the read timeout.
  4. **Stop (done):** `RunStopped` keeps what streamed and answers open calls; a Stop is never recorded as a failure.
  5. **Steps (done):** each tool call shows as a step above the answer (stored with the message); a write after outside text waits on an approval card that says why and offers Start fresh when that would stop it asking.
  6. **Images as a tool (done)**, one per reply, with queue progress and a media item; Retry adds a note to the log instead of resending the message.
  7. **Migration (done):** a raven's conversation from before is brought into its empty log once.
  8. **Done (2026-12-06):** a per-raven model picker (the editor's Model row; "Same as Settings" stores no model) and a visible marker where the person started fresh (a top-bar Start fresh button and a stored divider under the last message). **Open:** soul or rules changes the raven proposes as a diff, and resuming a reply a killed process cut off (stopped for now; resume comes with background runs in R6).
  9. **Done differently (R6e, 2026-12-06):** `sh` came back as an in-process interpreter that never starts a process ([RAVEN-R6.md](RAVEN-R6.md) §6). The plan here was: `sh` comes back with records an unconfined process can't forge (a Keystore HMAC); until then ravens have the file tools only. Directory writes need a lock once a background service also writes.

Each slice is reviewed line by line, gets targeted mutants, passes the suite, and goes on the user's phone before the next one starts on the same files.

**Version 1 is done when:** the user runs Raven daily on their phone; a raven survives `kill -9` and reboot mid-run and resumes exactly; an injected instruction in a notification or web page can't trigger an unapproved action (a test suite of injections); markdown passes the CommonMark suite and the chunking property test; streaming frame times are measured on a device and committed under `docs/benchmarks/`.

## 11. Risks

| Risk | Mitigation |
|---|---|
| Prompt injection (notifications, pages, emails) | Provenance, scopes, vault placeholders, always-ask |
| Play rejection | Two builds; the Play build stays within policy |
| Background limits and battery | Event-driven; batched wake-ups; heavy work while charging |
| Model cost | Small context indexes, prompt caching, per-raven budgets |
| Scope creep | Version 1 is the slices above; everything else waits |

## References

- Anthropic, *Building always-on agents*: https://claude.com/blog/building-always-on-agents
- Vercel Labs: https://vercel.com/labs · agent-browser and json-render (Vercel Labs) · *How to build agents with filesystems and bash*: https://vercel.com/blog/how-to-build-agents-with-filesystems-and-bash
- shadcn AI Elements: https://ui.shadcn.com/docs/ai-elements/base/chat
- CommonMark spec: https://spec.commonmark.org
- Agent Skills: https://github.com/agentskills/agentskills · MCP Registry: https://modelcontextprotocol.io/registry/about.md
- Snyk, malicious skills on ClawHub: https://snyk.io/blog/toxicskills-malicious-ai-agent-skills-clawhub/
- Android AppFunctions: https://developer.android.com/ai/appfunctions
- Play, January 2026 (accessibility autonomy ban): https://developer.android.com/newsletter/play-monthly/2026/content/january
- Products: Grok Bot (https://venturebeat.com/orchestration/spacexais-grok-bot-turns-agents-into-persistent-digital-coworkers-that-can-operate-your-apps-for-120-per-month), OpenAI Dots (https://techcrunch.com/2026/09/29/openai-launches-dots-its-bubbly-agentic-avatar/), Claude Duet (https://zapier.com/blog/claude-duet/), Meta Muse (https://about.fb.com/news/2026/09/introducing-muse-personal-ai-agent/)
- Open source: OpenClaw vs Hermes (https://www.firecrawl.dev/blog/openclaw-vs-hermes), awesome-personal-agents (https://github.com/ahmadyan/awesome-personal-agents)
