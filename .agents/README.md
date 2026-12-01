# Crow Agent Skills

Portable, progressive-disclosure [Agent Skills](https://agentskills.io) for building Android/Kotlin apps with **Crow** and contributing to the Crow repository itself.

All skills are grounded strictly in Crow's committed public ABI dumps (`*/api/*.api`), compiler diagnostics (`CR1001`–`CR1003`, `CR2001`–`CR2007`), Gradle plugins (`build.crow.app`, `build.crow.routes`), and Crow's zero-Gradle build engine (`crow-build`), verified automatically by [.agents/scripts/validate_skills.py](scripts/validate_skills.py).

## Install

`crow new` installs the six public skills into `.agents/skills/` and `.claude/skills/` automatically (pass `--no-skills` to skip). In an existing project, manage them with the `crow` CLI:

```bash
crow skills list
crow skills add [name...]
crow skills update
```

Or install them from GitHub with the [`skills`](https://github.com/vercel-labs/skills) CLI, which finds these skills under `.agents/skills/` and installs them for the agents it detects:

```bash
npx skills add crow-build/crow
```

`crow-contributing` is marked `metadata.internal: true` (it is for work on this repository) and is excluded from both.

## Skill Catalog

| Skill | Scope | References & Scripts |
|---|---|---|
| [`crow-core`](skills/crow-core/SKILL.md) | `@Ui`, signals (`signal`, `val by { }`, `effect`, `saved`), `CR1001`–`CR1003`, layouts, modifiers, `LazyListScope` DSL, `HorizontalPager`, `TextField`, `Image`, `crow-motion`, `Canvas`/AGSL `ShaderBrush`, `@CrowApp`/`ProcessHost`, `NativeView` | 4 references |
| [`crow-app`](skills/crow-app/SKILL.md) | App architecture: feature packages and import rules, where state lives (`signal` → `saved` → `StateHolder` → session → `@Scoped(App)`), one signal per field, plain-class logic, a testable `@AppGraph` root, owned work (`holderScope`, `currentCoroutineScope`), navigator choice, anti-patterns | — |
| [`crow-data`](skills/crow-data/SKILL.md) | `resource`, `Loading`/`Errored`, `action`/`optimistic`/`until`, `crow-query`, `crow-store` (WAL/ACID/indexes), `crow-schema` (validators & reactive forms), `crow-inject` (scoped DI), `savedState`/vault | 3 references |
| [`crow-navigation`](skills/crow-navigation/SKILL.md) | `build.crow.routes` file-based routing, `Router`/`RouterHost`/`Link`, `BackStack`/`NavHost`, predictive back, `NavTransition`/`sharedElement`, `Overlay`/`DialogBase`/`PopupBase`/`SheetBase`/`BalloonBase`/`TooltipBase`/`SpotlightScrim`, `crow-guide` tips & tours | 2 references |
| [`crow-design-systems`](skills/crow-design-systems/SKILL.md) | `crow.style` (`style { }`, `Interaction`, unstyled bases, `Indication`), `crow-material3`, `crow-lens` Liquid Glass, `crow-symbols` & font subsetting, `crow-color` (OKLab/OKLCH, WCAG/APCA, palettes), TalkBack `Modifier.semantics` | 3 references |
| [`crow-testing`](skills/crow-testing/SKILL.md) | `crow-ui-test` (`headless { }`, `HeadlessApp`, `TestAppHost`, `TestProcessHost`), `headlessRender` PNG+tree snapshots, `subscriberCount` leak guards, property tests, emulator visual checks | 2 references, `headless_render.sh` |
| [`crow-contributing`](skills/crow-contributing/SKILL.md) | Crow repo contributor workflow: git worktrees, `checkCorePurity`/`checkCoreIndependence`/`checkDesignSystemHygiene`, `checkApi`/`updateApi`, `--rerun-tasks`, verification matrix, Dokka & publishing dry run | 1 reference, `check_invariants.sh`, `verify_crow.sh` |

## Multi-Agent Discovery & Installation

`.agents/skills/` is the single canonical source of truth (zero duplicated files):

- **Antigravity, Codex, Cursor, Gemini CLI, OpenCode, Amp:** Automatically discovered from `.agents/skills/` when working inside this repository.
- **Claude Code (workspace):** Automatically discovered via the `.claude/skills -> ../.agents/skills` symlink.
- **Claude Code (plugin install in external Crow apps):**
  ```bash
  # One-step install (Claude Code 2.1.275+):
  /plugin install crow --marketplace crow-build/crow
  # Or two-step:
  /plugin marketplace add crow-build/crow
  /plugin install crow@crow-marketplace
  ```
- **Universal `skills` CLI (external Crow apps):**
  ```bash
  npx skills add crow-build/crow
  ```

## Validating Skills & API Freshness

Run the zero-dependency validator after updating Crow APIs or editing any skill:

```bash
python3 .agents/scripts/validate_skills.py
```

It checks:
1. `agentskills.io` frontmatter schema (`name`, `description` length/trigger quality, folder match, `SKILL.md` <= 500 lines).
2. Relative Markdown links across every `SKILL.md` and `references/*.md`.
3. Executable permissions and `bash -n` syntax on all helper scripts.
4. Plugin manifest validity (`.claude-plugin/plugin.json`, `.claude-plugin/marketplace.json`, `.github/plugin.json`) and `.claude/skills` symlink integrity.
5. **Crow API freshness:** verifies cited symbols, compiler diagnostics (`CR1001`–`CR1003`), Gradle plugin IDs, and packages still exist in the repo's `*/api/*.api` ABI dumps and build-logic sources, and flags accidental retired framework-name leaks.
6. **Trigger routing evaluation:** checks `.agents/evals/trigger_evals.json` to ensure realistic developer prompts route unambiguously to the intended skill.
