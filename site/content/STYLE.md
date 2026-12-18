# Crow documentation style guide

Internal writing guide for `site/content/docs/**/*.mdx`. Follow these rules across every section so all pages read as one clear, direct voice.

## Audience and goal

Write for an Android developer who already knows Kotlin—often working alongside a coding agent. Get them to running code fast, then explain the model behind it.

## Voice and sentences

- **Direct and plain.** Write like React, Bun, and Deno docs: short sentences, active voice, concrete verbs.
- **No marketing adjectives.** Cut "blazingly fast", "ergonomic", "seamless", "effortless", "clean-slate", "unapologetically", "powerful", "modern", "first-class", "zero-overhead" (unless citing a specific measurement or mechanism).
- **No throat-clearing.** Never start a page with "By the end of this page, you will..." or "In this guide, we will explore...". State what the tool or primitive does and what the reader can build with it in 1–2 sentences.
- **Prefer short sentences.** Aim for 10–20 words per sentence. Break long clauses into two sentences or a tight bullet list.
- **Use "you" and imperatives.** Write "Create `TaskStore.kt`" and "Run `crow test`", not "We will now create..." or "The developer can run...".
- **Respectful comparisons.** Compare with Jetpack Compose and Android Views factually. Explain what differs and why; never belittle another framework.

## Page structure

- **Frontmatter:** Keep the page's existing `title` and slug. Rewrite `description` as one crisp sentence (120–160 characters) summarizing the concrete task or API.
- **One H1 rule:** Fumapress renders the frontmatter `title` as the page's single `<h1>`. Start body sections at `##`.
- **Opening:** One short paragraph (1–3 sentences) stating what the page covers and when to use it. Jump straight into the first command, API, or code example.
- **Headings:** Use sentence case (`## Create a signal`, `## Held transitions`, not `## Creating Signals`). Use imperative verbs for tasks (`## Install the CLI`) and concrete nouns for concepts (`## Ownership trees`).
- **Steps:** Use `<Steps>` / `<Step>` for sequential tutorials where order matters. Each step starts with an action heading, shows the command or code first, and explains only what is non-obvious.
- **Closing:** End with a brief `## Next` list of 2–3 relevant links with short, concrete reasons to click.

## Code examples

- **Code first, explanation second.** Show the smallest complete example that teaches the point, then unpack the 1–3 details that matter.
- **Every Kotlin block compiles.** `:checkSiteSnippets` compiles all `kotlin` fences under `crow-compiler`:
  - Use `// hide` on scaffolding lines (imports, stub interfaces) that must compile but clutter the rendered snippet. The site strips `// hide` from the page while keeping them in Markdown exports for agents.
  - Use `expect-error=CRxxxx` for intentional compile-error examples.
  - Use `no-compile` **only** for Jetpack Compose comparison blocks.
- **Preserve linked symbols.** Some fences are pulled into `/packages` or the homepage comparison by symbol name (`site/scripts/catalog.mjs`, `site/scripts/compare.mjs`). Keep those function/class names and fence conventions intact.
- **Match real output.** Verify CLI commands, flags, defaults, and terminal output against `crow-cli/src/spec.rs`, `crow-build`, and runtime source before publishing.

## Naming and formatting

- **Exact API names in backticks:** `` `@Ui` ``, `` `signal` ``, `` `LazyColumn` ``, `` `crow.jsonc` ``, `` `CR1001` ``. Do not invent aliases or informal spellings.
- **Exact versions:** Never alter Crow, Kotlin, or AGP version strings in docs without a release bump; `scripts/check-doc-versions.sh` enforces them.
- **Tables over walls of prose:** Use a compact table when comparing 3+ flags, options, phases, or diagnostics.
- **Callouts sparingly:** Use `<Callout type="info">` or `<Callout type="warn">` only for pitfalls or lifetime rules that would surprise a reader. Never stack consecutive callouts.

## Avoid

- Opening with "By the end of this tutorial/page, you will..."
- Explaining what you are about to explain ("Let's take a closer look at...")
- Repeating what a code block already says line by line
- Unverified claims about defaults, flags, generated files, or benchmarks
- Phrases like "simply", "just", "easily", "obviously", "under the hood" (name the actual mechanism instead)
