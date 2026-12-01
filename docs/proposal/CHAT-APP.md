# Flagship 1: native AI chat client — v0

> v1 is specified in [CHAT-V1.md](CHAT-V1.md).

Status: maintainer plan, 2026-11-29. VISION §5 calls for two flagship apps; this is the first. Its job is to prove Crow on a real app and to decide which building blocks Crow needs next. A building block gets built here only when this app needs it.

## v0: one thin slice, daily-usable on a phone

- **Conversations:** a list of chats (newest first), a new-chat button, and swipe or long-press to delete. Stored locally with `crow-store`, so they survive restarts and process death.
- **A conversation:** messages, and the assistant's reply streaming in token by token. A stop button cancels the stream. A failed or refused reply shows a clear inline message with a retry button.
- **Composer:** a multi-line `TextField` on Lens glass at the bottom that rides the keyboard (Crow's IME animation), with a send button that turns into stop while streaming.
- **Settings:** OpenRouter API key (bring your own), model (a short radio list, default `openai/gpt-6-luna`), reasoning effort (low / medium / high, default high), and light/dark.
- **Design system:** Lens.
- **Name:** "Crow Chat" (`apps/chat`, package `crow.chat`), a placeholder until the user names it. It must not imitate another product's name or look.

**Out of v0** (later slices, each only when wanted):
- markdown and code highlighting;
- the thinking orb shader;
- voice, attachments and tools;
- a model picker built on a core Select;
- search;
- sync.

## Model API: OpenRouter

The user's choice (2026-11-29): OpenRouter, model GPT-6 Luna at high reasoning effort. It replaced the first Anthropic SDK client.

- One endpoint, `POST https://openrouter.ai/api/v1/chat/completions`, streamed as server-sent events. Plain `HttpURLConnection` and the platform's `org.json`; no SDK and no new dependency for one endpoint.
- The key goes only in `Authorization: Bearer …`. It is never logged, and is redacted from any server message shown to the user.
- **Requests:**
  - `stream: true`;
  - model `openai/gpt-6-luna` (or the user's choice);
  - `reasoning: {"effort": …}` from settings, which OpenRouter maps to each model's own control;
  - `max_tokens` 64000, shared with reasoning;
  - the whole conversation each turn, as plain text.
- **Stream:**
  - `:` comment lines are keep-alives;
  - `delta.reasoning` (else the text of `delta.reasoning_details`) feeds "Thinking…", and `delta.content` is the reply;
  - `data: [DONE]` ends it.
- **Reasoning is not replayed.** OpenRouter recommends sending `reasoning_details` back only in tool-calling loops, which v0 doesn't have. Revisit with tools.
- **Outcomes:**
  - `finish_reason` `content_filter`, or a 403 flagged by moderation, is a refusal with an inline notice;
  - `length` with no text means the budget went to reasoning;
  - a stream that closes without a `finish_reason` is incomplete;
  - an `error` chunk mid-stream fails the reply.
- **Errors by status:**
  - 401: bad key, check Settings;
  - 402: out of credits;
  - 429 and 503: retry, honoring `Retry-After`;
  - 404: model unavailable;
  - other 5xx: server error.
- Stop disconnects the socket, which for supported providers stops generation and billing.
- Streaming runs off the UI thread. Each text delta appends to that message's signal, so only the streaming message's text node updates: Crow's claim, which this app exists to test.

## What Crow must supply (expected gaps)

Build these into core only if the app needs them, following the existing rules: public API only, ui-sdk naming, tests that fail when broken.

1. **Stick to bottom.** The conversation list follows the streaming reply and new messages. It stops following when the user scrolls up, offers a "jump to latest" button, and resumes at the bottom. Build it in core as `StickToBottomState` (ui-sdk's `createStickToBottom`) over `LazyListState`: `isStuck`, `jumpToBottom()`, and growth of the last item while streaming.
2. **Storing the API key securely.** If Crow has no public way to keep a secret (Keystore-backed), that's a core gap. Stop and report the exact API needed rather than using AndroidX or rolling your own crypto in the app.
3. Anything else the app hits: report it as a core gap with a minimal repro first, rather than working around it in the app.

## Architecture

- `ChatBackend` is an interface with two implementations:
  - `OpenRouterBackend` (HTTP + SSE);
  - `FakeBackend`, which streams canned text at a set token rate and can produce errors and refusals on cue. Tests and offline demos use it.
- Conversation state holders with signals. Persistence through `crow-store`. DI through `crow-inject` if it helps, not by default.
- Build: `crow.jsonc` (both build paths); the dev loop uses `crow-build` and hot reload.

## Done for v0

- **On the user's phone with their key:** create a chat, send, watch it stream, stop it, kill the app and reopen to find the history, scroll up while streaming (it stops following), jump back to the latest, and type with the keyboard animating smoothly.
- **Tests, lean:** state logic against `FakeBackend` (stream, stop, error, refusal, persistence), `StickToBottomState` in core, and one headless smoke test of the conversation screen. A few targeted mutants on the riskiest logic.
- **Verification:** affected modules while working; the full AGENTS.md suite once before merge.
- **No screenshots in git.** The handoff is short: what works, the gaps found (with the API proposed for each), and what's next.
