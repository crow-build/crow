# Crow Chat v1: beat ChatGPT on Android

> Superseded as the plan by [RAVEN.md](RAVEN.md) (2026-11-30): Crow Chat becomes Raven. The UI below (shell, scroll, images, Media page) still holds where RAVEN.md doesn't change it; message versions (§2) are dropped; slice B continues as Raven R3 and R4, slice D as R0.

Status: maintainer spec, 2026-11-29. v0 is [CHAT-APP.md](CHAT-APP.md). The user has decided this is a real product: "let's beat ChatGPT and others." The decisions below are theirs; the details are mine. Anything marked *(adjust on the phone)* is a first guess that the user tunes after trying it.

## Decisions (user, 2026-11-29)

- **Three-page shell:** a horizontal pager. Page 0 is threads, page 1 is the chat, page 2 is media. The app always opens on page 1, on a new chat.
- **Edit and regenerate keep versions.** A `‹ 2/3 ›` switcher flips between them, and nothing is lost.
- **Scroll follows the bottom while streaming.** It must be perfect.
- **Agent message UI follows shadcn AI Elements** ([chat](https://ui.shadcn.com/docs/ai-elements/base/chat): Message, Reasoning, Tool/Trace, shimmer).
- **The agent decides when to draw** (changed 2026-11-30, was an explicit image mode): the chat model has a `generate_image` tool and calls fal.ai when the user asks for a picture. The first image model is GPT Image 2.6 (`openai/gpt-image-2.6/flare/text-to-image`).
- **Next round:** an advanced model picker for both OpenRouter and fal.

## 1. Shell: three pages

- **Pager:** a `HorizontalPager` with 3 pages. Every cold start opens on page 1 with an empty new chat.
- **Page 0, threads:**
  - The thread list, newest first. Swipe or long-press to delete, as in v0.
  - A **New thread** button and a **Settings** icon button.
  - Tapping a thread selects it and animates the pager to page 1. New thread shows an empty chat on page 1.
- **Page 1, chat:** the empty new thread, or the selected one.
- **Page 2, media:**
  - Every generated image from all threads, newest first, in an adaptive grid.
  - Tapping an image opens a full-screen viewer. The viewer has **Open thread**, which jumps to that message on page 1.
- **Back:** from page 0 or 2, back returns to page 1. From page 1, the system default applies. Predictive back animates the pager.
- **Settings:** a screen pushed over the pager, using the existing NavHost.
- **Gestures:**
  - A horizontal scroller inside the chat (a wide code block) scrolls first, and hands over to the pager at its edge.
  - Vertical list scrolling never pages.
  - Leaving page 1 hides the keyboard.

## 2. Conversation model: versions

- **Messages form a tree.** Each message has a `parentId`. Siblings are versions of one turn. A thread remembers which child is selected at each branch point, and the visible thread is the path from the root along those choices.
- **Edit a user message:** this creates a new sibling with the new text, then streams a new reply under it. The old branch stays.
- **Regenerate (Retry):** this creates a new sibling assistant message under the same user message. Stopped, failed and refused replies are versions like any other.
- **Switcher:** any message with siblings shows `‹ 2/3 ›`. Switching shows that sibling and the branch under it that was last viewed.
- **Requests:** a request sends the visible path up to the message being answered.
- **Migration:** v0 threads load as one chain, with each message's parent being the one before it. This happens lazily on load, since v0 records have no parent field, so there's no schema bump. It's tested with both v0 record layouts.

## 3. Message UI, after shadcn AI Elements

- **User message:**
  - A right-aligned muted bubble, at most about 85% of the width.
  - Tapping the bubble shows its actions underneath: **Edit** and **Copy**, and the switcher when there are versions. *(adjust on the phone)*
  - Edit puts the text back in the composer in edit mode, with a cancel chip. Sending creates the new version.
- **Assistant message:**
  - No bubble and no avatar, full width.
  - Top to bottom: trace rows (reasoning, tools), then the response, then a footer.
  - The footer is always visible on every assistant message: **Copy** (which shows a check for 2 s), **Retry**, and the switcher.
  - Ghost icon buttons, 32 dp, with a 48 dp touch target. Long-press tooltips wait for a Lens tooltip; until then each button has an accessibility label.
- **Trace row** (one component for reasoning and tools):
  - Layout: an icon, a title, an optional description, and a chevron once there's something to open.
  - While running: a spinning loader icon and a shimmering title.
  - When done: a check icon (or an error icon in the error color) and a plain title.
- **Reasoning:**
  - Before any reasoning text arrives, the row reads "Thinking", with no chevron.
  - While reasoning streams, the row auto-opens and shows the reasoning in muted, pre-wrapped text.
  - When the answer starts, the row becomes "Thought for 12s" (the measured duration) and auto-closes.
  - Once the user taps the row, their choice wins over the automatic open and close.
- **Shimmer:**
  - A highlight band sweeps across the running title's glyphs, left to right in LTR. One sweep takes 2 s, linear and endless.
  - The highlight derives from the text color.
  - It stops when the system's animator duration scale is 0 (reduced motion).
- **Response, as streaming markdown:**
  - Supported: paragraphs, headings, bold, italic, inline code, links, ordered and nested lists, blockquotes, and horizontal rules.
  - Fenced code blocks: a header with the language label and a copy button, monospace text, and horizontal scroll.
  - While streaming, only the last open block is re-parsed. Finished blocks never change, so their nodes are never touched again. That keeps Crow's zero-recomposition claim at 100 tok/s.
  - Tables and math come later.
- **Errors and refusals:** shown inline as in v0, with Retry.

## 4. Scroll: follow the bottom, perfectly

- **Following:** while following, the newest line sits right above the composer on every frame. That holds through streaming, the keyboard animating, reasoning rows opening or closing, and code blocks laying out. There must be no frame where the gap is wrong (no jitter).
- **Stop following:** any user drag stops it at once.
- **Jump to latest:** a glass button appears whenever the view isn't at the bottom. Tapping it animates to the bottom and resumes following. It hides at the bottom.
- **Sending:** sending a message always jumps to the bottom and follows. Opening a thread lands at the bottom with no visible scroll.
- **Not following:** content changing above or inside the viewport (a row collapsing, a version switch above) must not move what the user is reading. That means scroll-anchor preservation.
- **Proof:**
  - A headless test for each rule.
  - On the user's phone at 120 Hz: frame stats or a Perfetto trace of a long FakeBackend reply (`trigger:long`) while following, while scrolled up, and through the keyboard opening and closing.

## 5. Images (fal.ai)

- **Image model:** picked in Settings (2026-11-30, user request) from GPT Image 2.6 (default) and Sunburst, Nano Banana Pro, FLUX 3, Seedream 5.5, MAI Image 2.7 and FLUX.1 schnell, as fal endpoint ids. Only the GPT Image models get extra inputs (size, quality, format); the others get the prompt alone, their one required input.
- **The agent decides:** with images available, every chat request offers the model a `generate_image(prompt)` tool (`tool_choice: auto`). When it calls the tool, the same reply makes the image from the prompt it wrote; regenerate asks the model again. Later requests replay that reply as "[Generated an image: …]", so the model knows what it drew. FakeBackend draws on the `trigger:image` cue.
- **API:** the queue REST API, raw HTTP, the same style as `OpenRouterBackend`.
  - Submit: `POST https://queue.fal.run/openai/gpt-image-2.6/flare/text-to-image` with `Authorization: Key <key>`. The body is `{prompt, image_size: "auto", quality: "high", num_images: 1, output_format: "png"}`.
  - Progress: follow the returned `status_url`, using its `/stream` SSE form or polling. Use the URLs returned by submit; never build them (the docs say the endpoint path 405s there).
  - Result: fetch `response_url` and read `images[].url`, `width` and `height`.
  - Stop: `PUT cancel_url`.
- **Download at once:** fal's media URLs expire and are then deleted. Store the bytes in app storage and keep a media item `{id, threadId, messageId, prompt, model, width, height, file, createdAt}` in crow-store.
- **Where media lives:** `files/crow-chat/media/`. `crow.jsonc` keeps that directory out of cloud backup (images would fill the user's Drive quota) but lets it move to a new phone; chats and settings are backed up, and API keys never are (`noBackupFilesDir`).
- **In the thread:**
  - The prompt shows as a user bubble.
  - The assistant side shows a trace row, "Generating image", shimmering with its queue position or elapsed time. It then becomes "Generated image" with the image under it, at its real aspect ratio, with rounded corners.
  - Tapping the image opens the viewer.
- **Errors:**
  - 401 or 403: check the key.
  - 422 with `type: content_policy_violation`: a refusal-style notice. Branch on `type`, never on `msg`. The `detail` may be an array or a field, so handle both.
  - Other failures offer Retry.
- **Chat context:** image-mode turns are left out of chat-model requests in v1.
- **Key:** the fal key goes in Settings next to the OpenRouter key. fal warns against shipping a key inside a client app. Bring-your-own-key, typed by the user on their own phone, is fine. Never bundle a key.

## 6. Keys

Both keys persist through core `SecretStore` (below) once it lands. Until then they're session-only, as in v0.

## Crow building blocks this needs

Core first; never work around a gap in the app.

1. **`SecretStore`** (ROADMAP Phase 1, gap #1): a pure-JVM interface in crow-store, and an Android Keystore implementation.
2. **Text drawn with a `Brush`**, like Compose's `TextStyle.brush`. The shimmer is then a moving gradient brush driven by the existing looping-phase primitive.
3. **Pager:** check `initialPage`, `animateScrollToPage`, nested horizontal scroll priority, back-handler integration and keyboard hiding. Fix whatever's missing in core.
4. **`StickToBottomState`:** keep the bottom pinned through IME and size changes, and preserve the scroll anchor when not following. Fix whatever's missing in core.
5. **Markdown:** start in `apps/chat` (`crow.chat.markdown`), written so it can move into its own Crow module when the second flagship needs it.

## Slices

| Slice | What | Depends on |
|---|---|---|
| Core 1 | `SecretStore` | — |
| Core 2 | Text `Brush` | — |
| A | Shell (§1), versions (§2), user and assistant actions (§3, minus markdown and trace), scroll (§4) | pager and stick-to-bottom core fixes, done inside the slice |
| B | Trace rows, reasoning, shimmer, streaming markdown and code blocks (§3) | Core 2, A |
| C | Image mode and the media page (§5) | A (B's trace row if merged) |
| D | Model pickers for OpenRouter (`GET /api/v1/models`) and fal (`GET https://api.fal.ai/v1/models`, category filter). **OpenRouter done 2026-11-30:** any model that takes tools (the image tool needs them), searchable, suggested ones first, price and context per row, the list kept in the store and refreshed daily; the fal one stays a curated list | — |

Each slice is reviewed line by line, gets my mutants, passes the full suite, and goes on the user's phone before the next one starts on the same files.
