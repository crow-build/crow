# The `crow` CLI: modern, interactive, exact

Status: **v2** (2026-12-01), after Gemini's review (decisions at the end). The founder: "overall crow cli should be modern and interactive and perfect." Built on a Gemini audit of every command (in a TTY, piped and with `NO_COLOR`), compared with uv, bun, gh, cargo, create-astro/create-vite (clack), expo and flutter.

## What we keep

The CLI is fast and small: an 857 KB static binary, no crate dependencies, 3.6–4.7 ms startup, warm APK builds in about 2 s. Everything below keeps that: **zero crates**, std plus a few `extern "C"` POSIX calls (`tcgetattr`/`tcsetattr`, `ioctl(TIOCGWINSZ)`, `sigaction`), about 1,150 new lines. macOS and Linux are the shipped platforms; Windows is out of scope for 0.x. The release profile gets `lto = true`, `codegen-units = 1`, `strip = "symbols"` so the binary stays under 1 MB with the skills and UX code.

## Principles

1. **A person gets guided; a script gets exactness.** Prompts appear only when stdin and stderr are terminals, no CI is detected (`CI` set to anything but `false`, or `GITHUB_ACTIONS`, `GITLAB_CI`, `BUILDKITE`, `TF_BUILD`, `JENKINS_URL`), and neither `--json` nor `--yes` is given. Prompts and progress go to stderr, so stdout stays clean for pipes. Otherwise every choice comes from flags or documented defaults, and a missing required value is an error that names the flag.
2. **Quiet by default, never silent.** Every step that can take more than ~150 ms shows a spinner from its first millisecond (including the daemon's cold start). Finished steps settle into one line with a timing; only the current step animates.
3. **Every error says what, where, and how to fix it.** No stack traces, no bare exception text.
4. **One source of truth for commands.** A single `CommandSpec` table drives parsing, `--help`, "did you mean", shell completions and docs.
5. **Agents are first-class.** `--json` works for every command (rules below). Richer agent integration is `crow mcp`.
6. **No telemetry and no background network calls.** Crow only goes online when a command needs it (dependency resolution, `crow upgrade`). Said in `--help` and the docs.

## Output

```text
$ crow build
  ✓ Loaded crow.jsonc                    12ms
  ✓ Resolved 41 dependencies            0.2s
  ✓ Compiled 18 Kotlin files            0.9s
  ⠋ Dexing …                             0.3s
```
then, settled:
```text
  ✓ Built app-debug.apk  3.1 MB  in 1.9s   .crow/build/android/debug/app-debug.apk
```

- **Glyphs:** `✓ ✗ ! ⠋…`, `◆ ◇ │ └` for prompts; ASCII `+ x ! -` when the locale isn't UTF-8 or `TERM=dumb`.
- **Color:** a semantic palette only (green success, red error, yellow warning, cyan active/accent, dim secondary). Off when stdout isn't a terminal, `NO_COLOR` is set or `TERM=dumb`; forced by `FORCE_COLOR`/`CLICOLOR_FORCE`. `--no-color` for one run.
- **Width** from `ioctl(TIOCGWINSZ)`, re-read on `SIGWINCH`; when it reports 0 (some PTYs, CI), `COLUMNS`, then 80. Measured on text with ANSI codes stripped. Long lines truncate with `…`, never wrap mid-animation.
- **The terminal is always restored.** The original `termios` is saved once; raw mode and the hidden cursor are undone by a guard on every exit path: normal return (`main` returns `ExitCode`, never `process::exit`), a panic hook, and async-signal-safe handlers for `SIGINT`, `SIGTERM` and `SIGTSTP` (Ctrl-Z restores, re-raises, and re-enters raw mode on `SIGCONT`).
- **UTF-8** is decided from `LC_ALL`, then `LC_CTYPE`, then `LANG`.
- **Times:** `12ms`, `0.9s`, `1m 04s`. **Sizes:** `3.1 MB`. **Paths** relative to the current directory when inside it.
- **Piped output** has no spinners or carriage returns: one plain line per settled step.
- `-q/--quiet` prints only the final result and errors; `-v/--verbose` adds sub-steps and daemon log lines. `-v` is no longer `--version` (that is `-V`/`--version`).

## Errors

```text
error[CR1001]: reading a signal outside a tracking scope
  --> src/main/kotlin/com/example/app/home/HomeScreen.kt:9:21
   |
 9 |     val label = count.value.toString()
   |                     ^^^^^^^^^^^
   = help: move the read into a `val label by { … }` or a `@Ui` body
   = docs: https://crow.build/docs/core/compiler#cr1001

error: 1 error; the build stopped
```
- Compiler and manifest diagnostics are rendered locally from `diagnostics[]` (file, line, column, code), with two lines of context and a caret.
- CLI errors (no manifest, no device, bad coordinate, daemon unreachable…) use the same shape: `error: <what>`, `= help: <fix>`, optional `= docs:`.
- **Did you mean:** Damerau–Levenshtein ≤ 2 over commands, subcommands, flags and enum values: `crow buidl` → `did you mean 'crow build'?`. Exit 2.
- **Exit codes:** 0 success · 1 the task failed (build/test/format check) · 2 usage error · 3 `crow daemon status` when stopped · 130 interrupted.
- **Ctrl-C:** erase the live line, restore the cursor, print `✗ Cancelled`, cancel the job in the daemon, exit 130. This needs work on both sides: the CLI reads RPC replies with a short `poll(2)` timeout and checks a flag the `SIGINT` handler sets; it sends `build/cancel {jobId}` on a separate short connection; the daemon tracks jobs by id, takes project locks with `lockInterruptibly`, checks for cancellation between pipeline phases, and kills child processes (`aapt2`, `adb`). A K2 or D8 stage already running finishes first.

## Interactive moments

Prompts follow clack's rail (`┌ │ ◆ ◇ └`), arrow keys, Space to toggle, Enter for the default, Esc/Ctrl-C to cancel (exit 130, nothing written).

- **`crow new`** with missing values: project name → package (derived default) → design system (Material 3 / Lens) → features (routes, dependency injection) → agent skills (yes by default). Flags pre-answer any question; `-y` takes every default (without a name, `crow new -y` is a usage error naming `<name>`). It ends with the created tree and next steps: `cd app`, `crow dev`, `crow test`. Generated code passes `crow format --check`.
- **`crow run` / `crow dev`** check devices before building: none → fail fast with how to start an emulator or connect USB; one → use it; several → a picker (or `-s <serial>`). An unknown `-s` lists the connected serials. No manifest → fail fast (today `crow dev` waits forever).
- **`crow doctor`** also checks `platforms/android-<compileSdk>/android.jar`, connected devices and the daemon's jars, and prints the exact `sdkmanager` command for anything missing (no `--fix` in 0.x: SDK paths and license prompts vary too much).
- **`crow upgrade`** shows the version change and asks once (`-y` skips).

## Agents and `--json`

- Global flags work before or after the subcommand: `--json`, `-q`, `-v`, `--no-color`, `-C/--project <dir>`, `-y/--yes`.
- With `--json`, a command that finishes prints exactly one object on stdout, always with `ok`: `{"ok": true, …}` or `{"ok": false, "error": {"kind": "no_device", "message": "…", "help": "…"}}`. That holds for parse errors, `--version` (`{"ok": true, "version": "0.1.0"}`) and `crow daemon status` (`{"ok": true, "running": false}`, exit 3). The daemon returns the same `error` object, so build and RPC failures look like CLI failures.
- `crow dev --json`, which runs until stopped, prints one JSON object per line (`{"event": "reloaded", …}`). `crow mcp` and `crow lsp` reject `--json` (exit 2): they speak their own protocols.
- `crow test --json` lists every case; a filter matching nothing is an error (exit 1), not a silent pass.
- `crow schema` pretty-prints; `--json` embeds the schema as an object, once.

## Help and completions

Root `crow` with no arguments prints a three-line quick start; `crow --help` groups commands (Create & develop · Build & test · Inspect & editor · Environment), leads with outcomes rather than internals, and shows examples. `crow help <unknown>` is an error with a suggestion. `crow completions bash|zsh|fish` prints completion scripts generated from `CommandSpec`; `install.sh` mentions it. `crow mcp --help` and `crow lsp --help` show copy-paste client configs.

## Upgrades

`crow upgrade [version]` installs the given version (an rc included), or without one the newest release from the GitHub releases API: a stable install takes only stable releases, an rc install also takes newer rcs (so rc testers can upgrade before any stable release), and neither goes to an older version:
- refuses when the running `crow` isn't `$CROW_HOME/bin/crow` (installed another way), saying how to upgrade that install;
- downloads with `curl --proto =https --tlsv1.2 -fsSL --max-time 120`, verifies the archive against `SHA256SUMS.txt` with SHA-256 in Rust, and rejects tar entries that would escape the target;
- stages into `$CROW_HOME/.upgrade-<pid>/` (same filesystem, so every swap is a `rename`), holds the daemon spawn lock, stops the daemon and waits for its process to exit, swaps `lib/`, `skills/` and `bin/crow`, and restores the previous ones if any step fails.

`crow upgrade project` moves a project to the installed version instead: `"crow"`, any explicit `"kotlin"` and `kotlin-test` versions, and `https://maven.crow.build` in `repositories` for an rc, keeping comments; never a downgrade. The compiler plugin always comes from the installed `crow` and the libraries from the project's `"crow"`, so `build`, `run`, `dev` and `test` check the two first (locally; the daemon is asked only on a mismatch): an older project gets a prompt in a terminal (`-y` says yes) and a warning otherwise, a newer one is told which `crow upgrade` installs its version.

There is no passive update notice in 0.x (no background network calls).

## Command fixes from the audit

- `crow add`: validate `group:artifact[:version]` and `crow-*` names, update `crow.lock` as the help promises, drop the ignored `--target`.
- `--target` only accepts `android`: remove it everywhere (Crow is Android-only). Drop `-- <extra>` from `build`/`run` (the daemon ignores it).
- `crow test`: one line per case (`✓ CounterTest › counts each tap 23ms`), failures with their message and location, one summary.
- `crow inspect`: "can't reach the app at 127.0.0.1:19876; start it with `crow dev`" instead of `Connection refused`.
- `crow daemon status` exits 3 when stopped; `stop` on a stopped daemon says so once.
- `crow format` outside a project or with no Kotlin files is an error; it shows a spinner on cold runs.
- Removed or changed flags are listed in the changelog: `-v` now means `--verbose` (version is `-V`/`--version`).

## Slices

Work starts after the skills lane merges (it rewrites `cli.rs` and `lib.rs`); `CommandSpec` includes `crow skills` and `--no-skills`.

1. **Foundation:** `term` (raw mode, size, cursor, every restore path), `style` (palette, glyphs, fallbacks), `CommandSpec` driving parsing/help/suggestions, global flags, the JSON contract and error envelope (CLI and daemon), exit codes, human times/sizes/paths, release profile.
2. **Output:** settled steps with timings and counts (the daemon's progress events gain step durations and counts), daemon cold-start spinner, local diagnostics with carets (manifest errors join `diagnostics[]`), per-case `crow test` output.
3. **Interaction:** `prompt` primitives (text, select, multiselect, confirm), Ctrl-C cancel end to end (CLI and daemon), device preflight and picker for `run`/`dev`.
4. **`crow new`:** the wizard, a scaffold that passes `crow format --check`, skills.
5. **Command fixes:** `add` (validation and `crow.lock` through the daemon), `doctor` checks, `schema`, `inspect`, `daemon`, `format`, removed flags.
6. **Lifecycle:** `completions`, `upgrade`.

Each slice: rendering is pure functions over a fake terminal (width, color, UTF-8) with snapshot tests; the key reader parses byte sequences in tests; the parser and suggestions have table tests; a PTY integration test (driven by `python3 -c 'import pty'`) sends real keys, `SIGINT` and `SIGTSTP` and asserts the terminal is restored, the exit code is 130 and the daemon's project lock is free. Claude runs every changed command in a real terminal, piped and with `NO_COLOR` before merging. Startup stays under 5 ms and the binary under 1 MB (checked in CI).

## Decisions after Gemini's review (2026-12-01)

Accepted: cancellation needs the daemon changes above (#1); every terminal restore path (#2); `ok` everywhere, one error envelope from CLI and daemon, NDJSON for `crow dev --json`, `--json` rejected by `mcp`/`lsp` (#3); the hardened `crow upgrade` (#4); slices after the skills lane, no `none` design system, the daemon work listed per slice (#6); doctor checks instead of `--fix` (#7); reordered slices, release profile, PTY tests (#8). Changed: the passive update notice is dropped from 0.x rather than disclosed (#5: no background network calls); `crow upgrade [version]` replaces `--rc` (RC releases exist on `maven.crow.build` and GitHub pre-releases, and a version argument covers them without a flag).

