//! Spec-driven command-line argument parser and help renderer for `crow`.
//!
//! All commands, subcommands, flags, enum choices, help output, and did-you-mean suggestions are
//! driven by the single declarative [`crate::spec::COMMANDS`] table.

use std::collections::BTreeMap;
use std::path::PathBuf;

use crate::error::CliError;
use crate::spec::{
    self, CommandSpec, FlagKind, FlagSpec, SubcommandSpec, COMMANDS, GLOBAL_FLAGS,
};
use crate::suggest;
use crate::term::TermProfile;

/// Current Crow CLI version string (stamped from `CROW_VERSION` at release build time, else `Cargo.toml`).
pub const CROW_VERSION: &str = match option_env!("CROW_VERSION") {
    Some(v) => v,
    None => env!("CARGO_PKG_VERSION"),
};

/// Global flags accepted before or after any command (`docs/proposal/CLI.md`).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct GlobalFlags {
    pub json: bool,
    pub quiet: bool,
    pub verbose: bool,
    pub no_color: bool,
    pub yes: bool,
    pub project_dir: Option<String>,
}

/// Complete parsed CLI invocation pairing the typed [`Command`] with [`GlobalFlags`].
#[derive(Debug, Clone, PartialEq)]
pub struct ParsedInvocation {
    pub command: Command,
    pub globals: GlobalFlags,
}

/// Structured parse failure preserving whether `--json` or `--no-color` was requested anywhere in
/// the command line (except for commands like `mcp`/`lsp` that explicitly forbid `--json`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParseError {
    pub error: CliError,
    pub json: bool,
    pub no_color: bool,
}

impl std::fmt::Display for ParseError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.error.message)
    }
}

impl std::error::Error for ParseError {}

/// Subcommands under `crow daemon`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DaemonCommand {
    Status { json: bool },
    Start { json: bool },
    Stop { json: bool },
    Restart { json: bool },
    Sessions {
        stop: bool,
        port: Option<u16>,
        json: bool,
    },
    Logs {
        lines: usize,
        project_dir: Option<String>,
        json: bool,
    },
}

/// Subcommands under `crow skills`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SkillsCommand {
    List {
        project_dir: Option<String>,
        json: bool,
    },
    Add {
        names: Vec<String>,
        project_dir: Option<String>,
        json: bool,
    },
    Update {
        project_dir: Option<String>,
        json: bool,
    },
}

/// Typed command produced by [`parse_args`].
#[derive(Debug, Clone, PartialEq)]
pub enum Command {
    /// Printed when `crow` is invoked with no arguments (concise 3-line quick start).
    QuickStart,
    Help {
        topic: Option<String>,
    },
    Version,
    Completions {
        shell: String,
    },
    Upgrade {
        version: Option<String>,
        json: bool,
    },
    /// `crow upgrade project`: sets the project's `"crow"` version to this crow's.
    UpgradeProject {
        project_dir: String,
        json: bool,
    },
    Doctor {
        project_dir: PathBuf,
        fix: bool,
        json: bool,
    },
    Setup {
        project_dir: PathBuf,
        sdk_dir: Option<PathBuf>,
        api: Option<String>,
        emulator: Option<bool>,
        headless: bool,
        modify_path: bool,
        json: bool,
    },
    Daemon(DaemonCommand),
    Skills(SkillsCommand),
    New {
        name: Option<String>,
        design_system: Option<String>,
        routes: Option<bool>,
        inject: Option<bool>,
        toml: bool,
        gradle: bool,
        skills: Option<bool>,
        dir: Option<String>,
        package: Option<String>,
        json: bool,
    },
    Build {
        release: bool,
        minify: bool,
        bundle: bool,
        apks: bool,
        locked: bool,
        flavor: Option<String>,
        version_code: Option<i64>,
        version_name: Option<String>,
        project_dir: String,
        out: Option<String>,
        json: bool,
    },
    Keys {
        action: String,
        alias: Option<String>,
        dname: Option<String>,
        flavor: Option<String>,
        out: Option<String>,
        overwrite: bool,
        project_dir: String,
        json: bool,
    },
    Publish {
        track: String,
        draft: bool,
        rollout: Option<f64>,
        notes: Option<String>,
        changes_not_sent_for_review: bool,
        confirm_production: bool,
        dry_run: bool,
        no_minify: bool,
        flavor: Option<String>,
        version_code: Option<String>,
        version_name: Option<String>,
        aab: Option<String>,
        project_dir: String,
        json: bool,
    },
    Run {
        release: bool,
        device: Option<String>,
        flavor: Option<String>,
        version_code: Option<i64>,
        version_name: Option<String>,
        project_dir: String,
        json: bool,
    },
    Add {
        coordinate: String,
        version: Option<String>,
        test: bool,
        project_dir: String,
        json: bool,
    },
    Schema {
        out: Option<String>,
        project_dir: String,
        json: bool,
    },
    Dev {
        project_dir: String,
        port: u16,
        device: Option<String>,
        headless: bool,
        size: Option<String>,
        density: Option<f64>,
        dark: bool,
        detach: bool,
        flavor: Option<String>,
        version_code: Option<i64>,
        version_name: Option<String>,
        json: bool,
    },
    Inspect {
        target: String,
        runtime_target: Option<String>,
        host: Option<String>,
        port: Option<u16>,
        json: bool,
        filter: Option<String>,
        text: Option<String>,
        kind: Option<String>,
        within: Option<String>,
        from: Option<i64>,
        raw: bool,
        node: Option<String>,
        format: Option<String>,
        quality: Option<i64>,
        out: Option<String>,
        duration_ms: u64,
        x: Option<f64>,
        y: Option<f64>,
        project_dir: String,
    },
    Act {
        action: Option<String>,
        args: Vec<String>,
        steps_json: Option<String>,
        direction: Option<String>,
        text: Option<String>,
        kind: Option<String>,
        absent: bool,
        runtime_target: Option<String>,
        host: Option<String>,
        port: Option<u16>,
        project_dir: String,
        json: bool,
    },
    Test {
        filter: Option<String>,
        locked: bool,
        project_dir: String,
        json: bool,
    },
    Preview {
        out_dir: String,
        filter: Option<String>,
        density: Option<f64>,
        dump: bool,
        locked: bool,
        project_dir: String,
        json: bool,
    },
    Format {
        paths: Vec<String>,
        check: bool,
        project_dir: String,
        json: bool,
    },
    Lint {
        strict: bool,
        max_lines: Option<i64>,
        flavor: Option<String>,
        project_dir: String,
        json: bool,
    },
    Mcp {
        project_dir: String,
        host: String,
        port: u16,
        standalone: bool,
    },
    Lsp {
        project_dir: String,
        standalone: bool,
    },
}

/// Renders plain usage text (no ANSI colors) for top-level or a specific subcommand topic.
pub fn render_help(topic: Option<&str>) -> String {
    render_help_with_profile(topic, TermProfile::plain(80))
}

/// Renders styled or plain usage text using `profile`.
pub fn render_help_with_profile(topic: Option<&str>, profile: TermProfile) -> String {
    spec::render_help_styled(topic, profile)
        .unwrap_or_else(|| spec::render_help_styled(None, profile).unwrap_or_default())
}

/// Renders the concise three-line quick start using `profile`.
pub fn render_quick_start(profile: TermProfile) -> String {
    spec::render_quick_start(profile)
}

/// Parses CLI arguments (excluding argv[0]) into a [`ParsedInvocation`].
pub fn parse_args<S: AsRef<str>>(raw_args: &[S]) -> Result<ParsedInvocation, ParseError> {
    let args: Vec<&str> = raw_args.iter().map(AsRef::as_ref).collect();
    if args.is_empty() {
        return Ok(ParsedInvocation {
            command: Command::QuickStart,
            globals: GlobalFlags::default(),
        });
    }

    // Pre-scan before `--` so parse errors still honor `--json` and `--no-color` regardless of
    // where those flags appeared in argv.
    let (hint_json, hint_no_color) = prescan_error_hints(&args);
    let fail = |err: CliError, allow_json: bool| ParseError {
        error: err,
        json: allow_json && hint_json,
        no_color: hint_no_color,
    };

    let mut globals = GlobalFlags::default();
    let mut idx = 0;

    // 1. Parse leading global flags (plus top-level -h/--help and -V/--version).
    while idx < args.len() {
        let tok = args[idx];
        match tok {
            "-h" | "--help" => {
                apply_trailing_global_hints(&args[idx + 1..], &mut globals);
                return Ok(ParsedInvocation {
                    command: Command::Help { topic: None },
                    globals,
                });
            }
            "-V" | "--version" => {
                apply_trailing_global_hints(&args[idx + 1..], &mut globals);
                return Ok(ParsedInvocation {
                    command: Command::Version,
                    globals,
                });
            }
            _ if tok.starts_with('-') => {
                if try_consume_global_flag(&args, &mut idx, &mut globals)
                    .map_err(|e| fail(e, true))?
                {
                    idx += 1;
                    continue;
                }
                let mut flag_names = collect_global_flag_names();
                flag_names.push("--help");
                flag_names.push("--version");
                let err = unknown_flag_error(tok, "crow", &flag_names);
                return Err(fail(err, true));
            }
            _ => break,
        }
    }

    if idx >= args.len() {
        return Ok(ParsedInvocation {
            command: Command::QuickStart,
            globals,
        });
    }

    let cmd_tok = args[idx];
    let rest = &args[idx + 1..];
    let Some(cmd_spec) = spec::find_command(cmd_tok) else {
        let names = spec::command_names();
        let mut err = CliError::usage(format!("Unknown command '{cmd_tok}'"));
        if let Some(sug) = suggest::suggest_default(cmd_tok, &names) {
            err = err.with_help(format!("Did you mean 'crow {sug}'?"));
        } else {
            err = err.with_help("Run 'crow --help' to see available commands.");
        }
        return Err(fail(err, true));
    };

    // 2. Parse command tokens via the single CommandSpec-driven engine.
    parse_for_spec(cmd_spec, rest, globals, hint_json, hint_no_color)
}

fn prescan_error_hints(args: &[&str]) -> (bool, bool) {
    let mut json = false;
    let mut no_color = false;
    for &tok in args {
        if tok == "--" {
            break;
        }
        if tok == "--json" {
            json = true;
        } else if tok == "--no-color" {
            no_color = true;
        }
    }
    (json, no_color)
}

fn apply_trailing_global_hints(rest: &[&str], globals: &mut GlobalFlags) {
    for &tok in rest {
        if tok == "--" {
            break;
        }
        match tok {
            "--json" => globals.json = true,
            "--no-color" => globals.no_color = true,
            "-q" | "--quiet" => globals.quiet = true,
            "-v" | "--verbose" => globals.verbose = true,
            "-y" | "--yes" => globals.yes = true,
            _ => {}
        }
    }
}

fn try_consume_global_flag(
    args: &[&str],
    idx: &mut usize,
    globals: &mut GlobalFlags,
) -> Result<bool, CliError> {
    let tok = args[*idx];
    match tok {
        "--json" => {
            globals.json = true;
            Ok(true)
        }
        "-q" | "--quiet" => {
            globals.quiet = true;
            Ok(true)
        }
        "-v" | "--verbose" => {
            globals.verbose = true;
            Ok(true)
        }
        "--no-color" => {
            globals.no_color = true;
            Ok(true)
        }
        "-y" | "--yes" => {
            globals.yes = true;
            Ok(true)
        }
        "-C" | "--project" => {
            let v = take_value(args, idx, tok)?;
            globals.project_dir = Some(v.to_string());
            Ok(true)
        }
        _ if tok.starts_with("--project=") => {
            globals.project_dir = Some(tok["--project=".len()..].to_string());
            Ok(true)
        }
        _ if tok.starts_with("-C=") => {
            globals.project_dir = Some(tok["-C=".len()..].to_string());
            Ok(true)
        }
        _ => Ok(false),
    }
}

fn take_value<'a>(args: &[&'a str], i: &mut usize, flag: &str) -> Result<&'a str, CliError> {
    *i += 1;
    args.get(*i)
        .copied()
        .ok_or_else(|| CliError::usage(format!("Missing value for {flag}")))
}

fn collect_global_flag_names() -> Vec<&'static str> {
    let mut out = Vec::new();
    for f in GLOBAL_FLAGS {
        out.push(long_flag_token(f.long));
    }
    out
}

fn long_flag_token(long: &'static str) -> &'static str {
    // Match against known static strings to avoid leaking; fallback handled in collect_flag_candidates.
    match long {
        "json" => "--json",
        "quiet" => "--quiet",
        "verbose" => "--verbose",
        "no-color" => "--no-color",
        "project" => "--project",
        "yes" => "--yes",
        "help" => "--help",
        "version" => "--version",
        "design-system" => "--design-system",
        "routes" => "--routes",
        "inject" => "--inject",
        "toml" => "--toml",
        "gradle" => "--gradle",
        "no-skills" => "--no-skills",
        "dir" => "--dir",
        "package" => "--package",
        "device" => "--device",
        "port" => "--port",
        "release" => "--release",
        "test" => "--test",
        "minify" => "--minify",
        "no-minify" => "--no-minify",
        "locked" => "--locked",
        "out" => "--out",
        "filter" => "--filter",
        "density" => "--density",
        "dump" => "--dump",
        "check" => "--check",
        "host" => "--host",
        "duration" => "--duration",
        "x" => "--x",
        "y" => "--y",
        "lines" => "--lines",
        "stop" => "--stop",
        "fix" => "--fix",
        "sdk-dir" => "--sdk-dir",
        "api" => "--api",
        "emulator" => "--emulator",
        "no-emulator" => "--no-emulator",
        "headless" => "--headless",
        "no-path" => "--no-path",
        "standalone" => "--standalone",
        _ => long,
    }
}

fn collect_flag_candidates(
    cmd: &'static CommandSpec,
    sub: Option<&'static SubcommandSpec>,
) -> Vec<String> {
    let mut cands = Vec::new();
    let mut push_flag = |f: &FlagSpec| {
        let long = format!("--{}", f.long);
        if !cands.contains(&long) {
            cands.push(long);
        }
        if let Some(ch) = f.short {
            let short = format!("-{ch}");
            if !cands.contains(&short) {
                cands.push(short);
            }
        }
    };
    if let Some(s) = sub {
        for f in s.flags {
            push_flag(f);
        }
    }
    for f in cmd.flags {
        push_flag(f);
    }
    for f in GLOBAL_FLAGS {
        if f.long == "json" && !cmd.accepts_json {
            continue;
        }
        push_flag(f);
    }
    cands.push("--help".into());
    cands.push("-h".into());
    cands
}

fn unknown_flag_error(tok: &str, context: &str, candidates: &[&str]) -> CliError {
    let flag_part = tok.split('=').next().unwrap_or(tok);
    let mut err = CliError::usage(format!("Unknown option '{tok}' for '{context}'"));
    if let Some(sug) = suggest::suggest_default(flag_part, candidates) {
        err = err.with_help(format!("Did you mean '{sug}'?"));
    } else {
        err = err.with_help(format!("Run '{context} --help' to see valid options."));
    }
    err
}

struct MatchedTokens {
    subcommand: Option<&'static SubcommandSpec>,
    bool_flags: BTreeMap<&'static str, bool>,
    value_flags: BTreeMap<&'static str, String>,
    positionals: Vec<String>,
}

fn make_parse_error(
    err: CliError,
    allow_json: bool,
    spec_accepts_json: bool,
    globals: &GlobalFlags,
    hint_json: bool,
    hint_no_color: bool,
) -> ParseError {
    ParseError {
        error: err,
        json: allow_json && spec_accepts_json && (globals.json || hint_json),
        no_color: globals.no_color || hint_no_color,
    }
}

fn parse_for_spec(
    spec: &'static CommandSpec,
    rest: &[&str],
    mut globals: GlobalFlags,
    hint_json: bool,
    hint_no_color: bool,
) -> Result<ParsedInvocation, ParseError> {
    // Fast check: `-h`/`--help` anywhere before `--` shows help for this command (even if `--json`
    // was also passed on `mcp`/`lsp`, `--help` succeeds cleanly!).
    for &tok in rest {
        if tok == "--" {
            break;
        }
        if matches!(tok, "-h" | "--help") {
            apply_trailing_global_hints(rest, &mut globals);
            return Ok(ParsedInvocation {
                command: Command::Help {
                    topic: Some(spec.name.to_string()),
                },
                globals,
            });
        }
    }

    // Reject `--json` immediately for protocol-owning commands (`mcp`, `lsp`).
    if !spec.accepts_json && (globals.json || hint_json) {
        let protocol = if spec.name == "mcp" {
            "MCP JSON-RPC"
        } else {
            "LSP JSON-RPC"
        };
        let err = CliError::usage(format!("'crow {}' does not support --json", spec.name))
            .with_help(format!(
                "'crow {}' speaks {protocol} directly on stdio; omit --json",
                spec.name
            ));
        return Err(make_parse_error(
            err,
            false,
            spec.accepts_json,
            &globals,
            hint_json,
            hint_no_color,
        ));
    }

    // Special-case `help` and `version`.
    if spec.name == "help" {
        return parse_help_command(rest, globals, hint_json, hint_no_color);
    }
    if spec.name == "version" {
        let matched = tokenize_command(spec, rest, &mut globals).map_err(|e| {
            make_parse_error(e, true, spec.accepts_json, &globals, hint_json, hint_no_color)
        })?;
        if let Some(extra) = matched.positionals.first() {
            return Err(make_parse_error(
                CliError::usage(format!(
                    "Unexpected argument '{extra}' for 'crow version'"
                )),
                true,
                spec.accepts_json,
                &globals,
                hint_json,
                hint_no_color,
            ));
        }
        return Ok(ParsedInvocation {
            command: Command::Version,
            globals,
        });
    }

    let matched = tokenize_command(spec, rest, &mut globals).map_err(|e| {
        make_parse_error(e, true, spec.accepts_json, &globals, hint_json, hint_no_color)
    })?;

    if !spec.accepts_json && globals.json {
        let err = CliError::usage(format!("'crow {}' does not support --json", spec.name))
            .with_help(format!(
                "'crow {}' speaks its own stdio protocol; omit --json",
                spec.name
            ));
        return Err(make_parse_error(
            err,
            false,
            spec.accepts_json,
            &globals,
            hint_json,
            hint_no_color,
        ));
    }

    let command = build_typed_command(spec, matched, &globals).map_err(|e| {
        make_parse_error(e, true, spec.accepts_json, &globals, hint_json, hint_no_color)
    })?;
    Ok(ParsedInvocation { command, globals })
}

fn parse_help_command(
    rest: &[&str],
    mut globals: GlobalFlags,
    hint_json: bool,
    hint_no_color: bool,
) -> Result<ParsedInvocation, ParseError> {
    let mut topic: Option<String> = None;
    let mut i = 0;
    while i < rest.len() {
        let tok = rest[i];
        if tok.starts_with('-') {
            if try_consume_global_flag(rest, &mut i, &mut globals)
                .map_err(|e| make_parse_error(e, true, true, &globals, hint_json, hint_no_color))?
            {
                i += 1;
                continue;
            }
            let cands = collect_global_flag_names();
            return Err(make_parse_error(
                unknown_flag_error(tok, "crow help", &cands),
                true,
                true,
                &globals,
                hint_json,
                hint_no_color,
            ));
        }
        if topic.is_none() {
            topic = Some(tok.to_string());
        } else {
            return Err(make_parse_error(
                CliError::usage(format!(
                    "Unexpected argument '{tok}' for 'crow help'"
                )),
                true,
                true,
                &globals,
                hint_json,
                hint_no_color,
            ));
        }
        i += 1;
    }

    if let Some(ref t) = topic {
        if spec::find_command(t).is_none() {
            let names = spec::command_names();
            let mut err = CliError::usage(format!("Unknown help topic '{t}'"));
            if let Some(sug) = suggest::suggest_default(t, &names) {
                err = err.with_help(format!("Did you mean 'crow help {sug}'?"));
            } else {
                err = err.with_help("Run 'crow --help' to list all commands.");
            }
            return Err(make_parse_error(
                err,
                true,
                true,
                &globals,
                hint_json,
                hint_no_color,
            ));
        }
    }

    Ok(ParsedInvocation {
        command: Command::Help { topic },
        globals,
    })
}

fn tokenize_command(
    spec: &'static CommandSpec,
    rest: &[&str],
    globals: &mut GlobalFlags,
) -> Result<MatchedTokens, CliError> {
    let mut i = 0;
    let mut subcommand: Option<&'static SubcommandSpec> = None;

    // If the command defines subcommands, allow global flags before the subcommand token too.
    if !spec.subcommands.is_empty() {
        while i < rest.len() {
            let tok = rest[i];
            if tok.starts_with('-') {
                if try_consume_global_flag(rest, &mut i, globals)? {
                    i += 1;
                    continue;
                }
                if spec.name == "act" {
                    // `crow act --steps '[...]'` takes flags directly without a subcommand.
                    break;
                }
                let cands_owned = collect_flag_candidates(spec, None);
                let cands: Vec<&str> = cands_owned.iter().map(String::as_str).collect();
                return Err(unknown_flag_error(
                    tok,
                    &format!("crow {}", spec.name),
                    &cands,
                ));
            }
            if let Some(found) = spec::find_subcommand(spec, tok) {
                subcommand = Some(found);
                i += 1;
                break;
            }
            let sub_names: Vec<&str> = spec.subcommands.iter().map(|s| s.name).collect();
            let label = if spec.name == "inspect" {
                "inspect target"
            } else {
                "subcommand"
            };
            let mut err = CliError::usage(format!("Unknown {} {label} '{tok}'", spec.name));
            if let Some(sug) = suggest::suggest_default(tok, &sub_names) {
                err = err.with_help(format!(
                    "Did you mean 'crow {} {sug}'?",
                    spec.name
                ));
            } else {
                err = err.with_help(format!("Expected one of: {}", sub_names.join(", ")));
            }
            return Err(err);
        }

        if subcommand.is_none() && spec.name != "act" {
            let sub_names: Vec<&str> = spec.subcommands.iter().map(|s| s.name).collect();
            let label = if spec.name == "inspect" {
                "inspect target"
            } else {
                "subcommand"
            };
            return Err(CliError::usage(format!("Missing {} {label}", spec.name))
                .with_help(format!("Expected one of: {}", sub_names.join(", "))));
        }
    }

    let mut bool_flags = BTreeMap::new();
    let mut value_flags = BTreeMap::new();
    let mut positionals = Vec::new();

    let ctx_name = match subcommand {
        Some(sub) => format!("crow {} {}", spec.name, sub.name),
        None => format!("crow {}", spec.name),
    };

    while i < rest.len() {
        let tok = rest[i];
        if tok == "--" {
            // End of options: everything after it is positional (e.g. a test filter that
            // starts with '-').
            positionals.extend(rest[i + 1..].iter().map(|s| (*s).to_string()));
            break;
        }

        if tok.starts_with('-') && tok != "-" {
            // 1. Check subcommand + command-specific flags FIRST (so `crow add --version 1.0`
            //    binds to `add`'s `--version` flag cleanly).
            if let Some((flag_spec, inline_val)) = match_local_flag(spec, subcommand, tok) {
                match flag_spec.kind {
                    FlagKind::Bool => {
                        if inline_val.is_some() {
                            return Err(CliError::usage(format!(
                                "Flag '--{}' does not accept a value",
                                flag_spec.long
                            )));
                        }
                        bool_flags.insert(flag_spec.long, true);
                    }
                    FlagKind::Value { choices, .. } => {
                        let raw = match inline_val {
                            Some(v) => v,
                            None => take_value(rest, &mut i, tok)?,
                        };
                        if !choices.is_empty() {
                            let valid = choices.iter().any(|c| c.eq_ignore_ascii_case(raw));
                            if !valid {
                                let mut err = CliError::usage(format!(
                                    "Invalid --{} '{raw}' (expected {})",
                                    flag_spec.long,
                                    choices.join(" or ")
                                ));
                                if let Some(sug) = suggest::suggest_default(raw, choices) {
                                    err = err.with_help(format!("Did you mean '{sug}'?"));
                                }
                                return Err(err);
                            }
                            value_flags.insert(flag_spec.long, raw.to_ascii_lowercase());
                        } else {
                            value_flags.insert(flag_spec.long, raw.to_string());
                        }
                    }
                }
                i += 1;
                continue;
            }

            // 2. Fall back to global flags (`--json`, `-q`, `-v`, `--no-color`, `-C/--project`, `-y`).
            if try_consume_global_flag(rest, &mut i, globals)? {
                i += 1;
                continue;
            }

            // 3. Unknown flag -> did-you-mean over all active flags.
            let cands_owned = collect_flag_candidates(spec, subcommand);
            let cands: Vec<&str> = cands_owned.iter().map(String::as_str).collect();
            return Err(unknown_flag_error(tok, &ctx_name, &cands));
        }

        positionals.push(tok.to_string());
        i += 1;
    }

    // Validate positional argument arity from spec.
    let active_args = subcommand.map_or(spec.args, |s| s.args);
    let allows_multiple = active_args.iter().any(|a| a.multiple);
    let max_positionals = if allows_multiple {
        usize::MAX
    } else {
        active_args.len()
    };
    if positionals.len() > max_positionals {
        let extra = &positionals[max_positionals];
        return Err(CliError::usage(format!(
            "Unexpected positional argument '{extra}' for '{ctx_name}'"
        )));
    }

    Ok(MatchedTokens {
        subcommand,
        bool_flags,
        value_flags,
        positionals,
    })
}

fn match_local_flag<'a>(
    spec: &'static CommandSpec,
    sub: Option<&'static SubcommandSpec>,
    tok: &'a str,
) -> Option<(&'static FlagSpec, Option<&'a str>)> {
    let sub_flags: &[FlagSpec] = sub.map_or(&[], |s| s.flags);
    for list in [sub_flags, spec.flags] {
        for flag in list {
            if let Some(after_dd) = tok.strip_prefix("--") {
                if after_dd == flag.long {
                    return Some((flag, None));
                }
                if let Some(rest) = after_dd.strip_prefix(flag.long) {
                    if let Some(val) = rest.strip_prefix('=') {
                        return Some((flag, Some(val)));
                    }
                }
            } else if let Some(short) = flag.short {
                let mut buf = [0u8; 4];
                let ch_str: &str = short.encode_utf8(&mut buf);
                if let Some(after_d) = tok.strip_prefix('-') {
                    if after_d == ch_str {
                        return Some((flag, None));
                    }
                    if let Some(rest) = after_d.strip_prefix(ch_str) {
                        if let Some(val) = rest.strip_prefix('=') {
                            return Some((flag, Some(val)));
                        }
                    }
                }
            }
        }
    }
    None
}

fn build_typed_command(
    spec: &'static CommandSpec,
    mut m: MatchedTokens,
    globals: &GlobalFlags,
) -> Result<Command, CliError> {
    let json = globals.json;
    let project_or_dot = || globals.project_dir.clone().unwrap_or_else(|| ".".to_string());

    match spec.name {
        "upgrade" => {
            let target = m.positionals.into_iter().next();
            if target.as_deref() == Some("project") {
                return Ok(Command::UpgradeProject {
                    project_dir: project_or_dot(),
                    json,
                });
            }
            Ok(Command::Upgrade {
                version: target,
                json,
            })
        }
        "completions" => {
            let shell = m.positionals.into_iter().next().unwrap_or_default();
            if crate::completions::script(&shell).is_none() {
                let mut e = CliError::usage(if shell.is_empty() {
                    "Missing shell for 'crow completions'".to_string()
                } else {
                    format!("Unknown shell '{shell}'")
                })
                .with_help("Use bash, zsh, or fish");
                if let Some(s) = crate::suggest::suggest_default(&shell, crate::completions::SHELLS) {
                    e = e.with_help(format!("Did you mean '{s}'?"));
                }
                return Err(e);
            }
            Ok(Command::Completions { shell })
        }
        "doctor" => Ok(Command::Doctor {
            project_dir: PathBuf::from(project_or_dot()),
            fix: m.bool_flags.remove("fix").unwrap_or(false),
            json,
        }),
        "setup" => {
            let emu_yes = m.bool_flags.remove("emulator").unwrap_or(false);
            let emu_no = m.bool_flags.remove("no-emulator").unwrap_or(false);
            if emu_yes && emu_no {
                return Err(CliError::usage(
                    "Cannot pass both --emulator and --no-emulator to 'crow setup'",
                ));
            }
            let emulator = if emu_yes {
                Some(true)
            } else if emu_no {
                Some(false)
            } else {
                None
            };
            let sdk_dir = m
                .value_flags
                .remove("sdk-dir")
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
                .map(PathBuf::from);
            let api = m
                .value_flags
                .remove("api")
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty());
            if let Some(ref raw_api) = api {
                let valid = raw_api
                    .split('.')
                    .all(|p| !p.is_empty() && p.chars().all(|c| c.is_ascii_digit()));
                if !valid {
                    return Err(CliError::usage(format!(
                        "Invalid --api value '{raw_api}' (expected an Android API level such as 36)"
                    )));
                }
            }
            let headless = m.bool_flags.remove("headless").unwrap_or(false);
            if headless && emulator == Some(true) {
                return Err(CliError::usage(
                    "Cannot combine --headless and --emulator on 'crow setup'",
                ));
            }
            let no_path = m.bool_flags.remove("no-path").unwrap_or(false);
            Ok(Command::Setup {
                project_dir: PathBuf::from(project_or_dot()),
                sdk_dir,
                api,
                emulator: if headless { Some(false) } else { emulator },
                headless,
                modify_path: !no_path,
                json,
            })
        }
        "daemon" => {
            let sub = m.subcommand.expect("daemon subcommand validated");
            let dc = match sub.name {
                "status" => DaemonCommand::Status { json },
                "start" => DaemonCommand::Start { json },
                "stop" => DaemonCommand::Stop { json },
                "restart" => DaemonCommand::Restart { json },
                "sessions" => {
                    let stop = m.bool_flags.remove("stop").unwrap_or(false);
                    let port = match m.value_flags.remove("port") {
                        Some(raw) => Some(parse_port(&raw)?),
                        None => None,
                    };
                    if port.is_some() && !stop {
                        return Err(CliError::usage(
                            "'--port' on 'crow daemon sessions' requires '--stop'",
                        )
                        .with_help("Usage: crow daemon sessions --stop --port <port>"));
                    }
                    DaemonCommand::Sessions { stop, port, json }
                }
                "logs" => {
                    let lines = match m.value_flags.remove("lines") {
                        Some(raw) => raw.parse::<usize>().map_err(|_| {
                            CliError::usage(format!("Invalid --lines value '{raw}'"))
                        })?,
                        None => 50,
                    };
                    DaemonCommand::Logs {
                        lines,
                        project_dir: globals.project_dir.clone(),
                        json,
                    }
                }
                _ => unreachable!(),
            };
            Ok(Command::Daemon(dc))
        }
        "skills" => {
            let sub = m.subcommand.expect("skills subcommand validated");
            let sc = match sub.name {
                "list" => SkillsCommand::List {
                    project_dir: globals.project_dir.clone(),
                    json,
                },
                "add" => SkillsCommand::Add {
                    names: m.positionals,
                    project_dir: globals.project_dir.clone(),
                    json,
                },
                "update" => SkillsCommand::Update {
                    project_dir: globals.project_dir.clone(),
                    json,
                },
                _ => unreachable!(),
            };
            Ok(Command::Skills(sc))
        }
        "new" => {
            let routes = parse_bool_pair(&mut m.bool_flags, "routes", "no-routes")?;
            let inject = parse_bool_pair(&mut m.bool_flags, "inject", "no-inject")?;
            let skills = parse_bool_pair(&mut m.bool_flags, "skills", "no-skills")?;
            Ok(Command::New {
                name: m.positionals.into_iter().next(),
                design_system: m.value_flags.remove("design-system"),
                routes,
                inject,
                toml: m.bool_flags.remove("toml").unwrap_or(false),
                gradle: m.bool_flags.remove("gradle").unwrap_or(false),
                skills,
                dir: m.value_flags.remove("dir"),
                package: m.value_flags.remove("package"),
                json,
            })
        }
        "build" => {
            let version_code = match m.value_flags.remove("version-code") {
                Some(raw) => Some(parse_version_code(&raw)?),
                None => None,
            };
            let release = m.bool_flags.remove("release").unwrap_or(false);
            let explicit_minify = m.bool_flags.remove("minify").unwrap_or(false);
            let no_minify = m.bool_flags.remove("no-minify").unwrap_or(false);
            if explicit_minify && no_minify {
                return Err(CliError::usage(
                    "Cannot combine --minify and --no-minify on 'crow build'",
                ));
            }
            let minify = if no_minify {
                false
            } else if explicit_minify {
                true
            } else {
                release
            };
            Ok(Command::Build {
                release,
                minify,
                bundle: m.bool_flags.remove("bundle").unwrap_or(false),
                apks: m.bool_flags.remove("apks").unwrap_or(false),
                locked: m.bool_flags.remove("locked").unwrap_or(false),
                flavor: m.value_flags.remove("flavor"),
                version_code,
                version_name: m.value_flags.remove("version-name"),
                project_dir: project_or_dot(),
                out: m.value_flags.remove("out"),
                json,
            })
        }
        "keys" => {
            let sub = m.subcommand.expect("keys subcommand validated");
            Ok(Command::Keys {
                action: sub.name.to_string(),
                alias: m.value_flags.remove("alias"),
                dname: m.value_flags.remove("dname"),
                flavor: m.value_flags.remove("flavor"),
                out: m.value_flags.remove("out"),
                overwrite: m.bool_flags.remove("overwrite").unwrap_or(false),
                project_dir: project_or_dot(),
                json,
            })
        }
        "publish" => {
            let rollout = match m.value_flags.remove("rollout") {
                Some(raw) => Some(parse_finite_f64(&raw, "--rollout")?),
                None => None,
            };
            let version_code = match m.value_flags.remove("version-code") {
                Some(raw) if raw.eq_ignore_ascii_case("auto") => Some("auto".to_string()),
                Some(raw) => {
                    let parsed = parse_version_code(&raw)?;
                    Some(parsed.to_string())
                }
                None => None,
            };
            Ok(Command::Publish {
                track: m
                    .value_flags
                    .remove("track")
                    .unwrap_or_else(|| "internal".to_string()),
                draft: m.bool_flags.remove("draft").unwrap_or(false),
                rollout,
                notes: m.value_flags.remove("notes"),
                changes_not_sent_for_review: m
                    .bool_flags
                    .remove("changes-not-sent-for-review")
                    .unwrap_or(false),
                confirm_production: m.bool_flags.remove("confirm-production").unwrap_or(false),
                dry_run: m.bool_flags.remove("dry-run").unwrap_or(false),
                no_minify: m.bool_flags.remove("no-minify").unwrap_or(false),
                flavor: m.value_flags.remove("flavor"),
                version_code,
                version_name: m.value_flags.remove("version-name"),
                aab: m.value_flags.remove("aab"),
                project_dir: project_or_dot(),
                json,
            })
        }
        "run" => {
            let version_code = match m.value_flags.remove("version-code") {
                Some(raw) => Some(parse_version_code(&raw)?),
                None => None,
            };
            Ok(Command::Run {
                release: m.bool_flags.remove("release").unwrap_or(false),
                device: m.value_flags.remove("device"),
                flavor: m.value_flags.remove("flavor"),
                version_code,
                version_name: m.value_flags.remove("version-name"),
                project_dir: project_or_dot(),
                json,
            })
        }
        "add" => {
            let raw = m.positionals.into_iter().next().ok_or_else(|| {
                CliError::usage("Missing dependency coordinate <coord> for 'crow add'")
                    .with_help("Usage: crow add <group:artifact[:version]>")
            })?;
            let (coordinate, version) =
                parse_add_coordinate(&raw, m.value_flags.remove("version"))?;
            Ok(Command::Add {
                coordinate,
                version,
                test: m.bool_flags.remove("test").unwrap_or(false),
                project_dir: project_or_dot(),
                json,
            })
        }
        "schema" => Ok(Command::Schema {
            out: m.value_flags.remove("out"),
            project_dir: project_or_dot(),
            json,
        }),
        "dev" => {
            let port = match m.value_flags.remove("port") {
                Some(raw) => parse_port(&raw)?,
                None => 19876,
            };
            let version_code = match m.value_flags.remove("version-code") {
                Some(raw) => Some(parse_version_code(&raw)?),
                None => None,
            };
            let density = match m.value_flags.remove("density") {
                Some(raw) => {
                    let v = parse_finite_f64(&raw, "--density")?;
                    if v <= 0.0 {
                        return Err(CliError::usage(format!(
                            "Invalid --density '{raw}' (must be positive)"
                        )));
                    }
                    Some(v)
                }
                None => None,
            };
            Ok(Command::Dev {
                project_dir: project_or_dot(),
                port,
                device: m.value_flags.remove("device"),
                headless: m.bool_flags.remove("headless").unwrap_or(false),
                size: m.value_flags.remove("size"),
                density,
                dark: m.bool_flags.remove("dark").unwrap_or(false),
                detach: m.bool_flags.remove("detach").unwrap_or(false),
                flavor: m.value_flags.remove("flavor"),
                version_code,
                version_name: m.value_flags.remove("version-name"),
                json,
            })
        }
        "inspect" => {
            let sub = m.subcommand.expect("inspect target validated");
            let port = match m.value_flags.remove("port") {
                Some(raw) => Some(parse_port(&raw)?),
                None => None,
            };
            let duration_ms = match m.value_flags.remove("duration") {
                Some(raw) => parse_duration_ms(&raw)?,
                None => 0,
            };
            let x = match m.value_flags.remove("x") {
                Some(raw) => Some(parse_finite_f64(&raw, "--x")?),
                None => None,
            };
            let y = match m.value_flags.remove("y") {
                Some(raw) => Some(parse_finite_f64(&raw, "--y")?),
                None => None,
            };
            let from = match m.value_flags.remove("from") {
                Some(raw) => Some(raw.parse::<i64>().map_err(|_| {
                    CliError::usage(format!("Invalid --from '{raw}' (expected non-negative integer)"))
                })?),
                None => None,
            };
            let quality = match m.value_flags.remove("quality") {
                Some(raw) => Some(raw.parse::<i64>().map_err(|_| {
                    CliError::usage(format!("Invalid --quality '{raw}' (expected 1..100)"))
                })?),
                None => None,
            };
            let host = match m.value_flags.remove("host") {
                Some(raw) => Some(validate_loopback_host(&raw)?),
                None => None,
            };
            Ok(Command::Inspect {
                target: sub.name.to_string(),
                runtime_target: m.value_flags.remove("target"),
                host,
                port,
                json,
                filter: m.value_flags.remove("filter"),
                text: m.value_flags.remove("text"),
                kind: m.value_flags.remove("kind"),
                within: m.value_flags.remove("within"),
                from,
                raw: m.bool_flags.remove("raw").unwrap_or(false),
                node: m.value_flags.remove("node"),
                format: m.value_flags.remove("format"),
                quality,
                out: m.value_flags.remove("out"),
                duration_ms,
                x,
                y,
                project_dir: project_or_dot(),
            })
        }
        "act" => {
            let action = m.subcommand.map(|s| s.name.to_string());
            let steps_json = m.value_flags.remove("steps");
            if action.is_none() && steps_json.is_none() {
                return Err(CliError::usage(
                    "Missing act subcommand or --steps <json>",
                )
                .with_help("Expected one of: tap, type, scroll, back, wait, or --steps '<json>'"));
            }
            let port = match m.value_flags.remove("port") {
                Some(raw) => Some(parse_port(&raw)?),
                None => None,
            };
            let host = match m.value_flags.remove("host") {
                Some(raw) => Some(validate_loopback_host(&raw)?),
                None => None,
            };
            Ok(Command::Act {
                action,
                args: m.positionals,
                steps_json,
                direction: m.value_flags.remove("direction"),
                text: m.value_flags.remove("text"),
                kind: m.value_flags.remove("kind"),
                absent: m.bool_flags.remove("absent").unwrap_or(false),
                runtime_target: m.value_flags.remove("target"),
                host,
                port,
                project_dir: project_or_dot(),
                json,
            })
        }
        "test" => {
            let positional_filter = m.positionals.into_iter().next();
            let flag_filter = m.value_flags.remove("filter");
            let filter = flag_filter.or(positional_filter);
            Ok(Command::Test {
                filter,
                locked: m.bool_flags.remove("locked").unwrap_or(false),
                project_dir: project_or_dot(),
                json,
            })
        }
        "preview" => {
            let out_dir = m
                .value_flags
                .remove("out")
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| {
                    CliError::usage("Missing required --out <dir> for 'crow preview'")
                        .with_help("Pass an output directory, e.g. 'crow preview --out build/previews'.")
                })?;
            let density = match m.value_flags.remove("density") {
                Some(raw) => {
                    let v = parse_finite_f64(&raw, "--density")?;
                    if v <= 0.0 {
                        return Err(CliError::usage(format!(
                            "Invalid --density '{raw}' (must be positive)"
                        )));
                    }
                    Some(v)
                }
                None => None,
            };
            Ok(Command::Preview {
                out_dir,
                filter: m.value_flags.remove("filter"),
                density,
                dump: m.bool_flags.remove("dump").unwrap_or(false),
                locked: m.bool_flags.remove("locked").unwrap_or(false),
                project_dir: project_or_dot(),
                json,
            })
        }
        "format" => Ok(Command::Format {
            paths: m.positionals,
            check: m.bool_flags.remove("check").unwrap_or(false),
            project_dir: project_or_dot(),
            json,
        }),
        "lint" => {
            let max_lines = match m.value_flags.remove("max-lines") {
                Some(raw) => Some(parse_positive_i32("--max-lines", &raw)?),
                None => None,
            };
            Ok(Command::Lint {
                strict: m.bool_flags.remove("strict").unwrap_or(false),
                max_lines,
                flavor: m.value_flags.remove("flavor"),
                project_dir: project_or_dot(),
                json,
            })
        }
        "mcp" => {
            let port = match m.value_flags.remove("port") {
                Some(raw) => parse_port(&raw)?,
                None => 19876,
            };
            let host = match m.value_flags.remove("host") {
                Some(raw) => validate_loopback_host(&raw)?,
                None => "127.0.0.1".into(),
            };
            Ok(Command::Mcp {
                project_dir: project_or_dot(),
                host,
                port,
                standalone: m.bool_flags.remove("standalone").unwrap_or(false),
            })
        }
        "lsp" => Ok(Command::Lsp {
            project_dir: project_or_dot(),
            standalone: m.bool_flags.remove("standalone").unwrap_or(false),
        }),
        other => Err(CliError::usage(format!("Unknown command '{other}'"))),
    }
}

fn parse_bool_pair(
    flags: &mut BTreeMap<&'static str, bool>,
    pos: &'static str,
    neg: &'static str,
) -> Result<Option<bool>, CliError> {
    let p = flags.remove(pos).unwrap_or(false);
    let n = flags.remove(neg).unwrap_or(false);
    match (p, n) {
        (true, true) => Err(
            CliError::usage(format!("Cannot pass both --{pos} and --{neg}"))
                .with_help(format!("Pass either --{pos} or --{neg}.")),
        ),
        (true, false) => Ok(Some(true)),
        (false, true) => Ok(Some(false)),
        (false, false) => Ok(None),
    }
}

/// Validates a `crow add` coordinate offline and splits an inline version off it:
/// `crow-query` (Crow shorthand), `group:artifact`, or `group:artifact:version`. A version
/// given both inline and with `--version` must agree.
fn parse_add_coordinate(
    raw: &str,
    version_flag: Option<String>,
) -> Result<(String, Option<String>), CliError> {
    let usage = || {
        CliError::usage(format!("'{raw}' is not a dependency coordinate"))
            .with_help("Use group:artifact[:version] (e.g. io.coil-kt:coil:2.7.0) or a Crow module (e.g. crow-query)")
    };
    let is_ident = |s: &str| {
        !s.is_empty() && s.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'))
    };
    let parts: Vec<&str> = raw.trim().split(':').collect();
    let (coord, inline) = match parts.as_slice() {
        [name] if name.starts_with("crow-") && is_ident(name) => ((*name).to_string(), None),
        [group, artifact] if is_ident(group) && is_ident(artifact) => {
            (format!("{group}:{artifact}"), None)
        }
        [group, artifact, version] if is_ident(group) && is_ident(artifact) && is_ident(version) => {
            (format!("{group}:{artifact}"), Some((*version).to_string()))
        }
        _ => return Err(usage()),
    };
    if let Some(flag) = &version_flag {
        if flag.trim().is_empty() || flag.chars().any(char::is_whitespace) {
            return Err(CliError::usage(format!("'{flag}' is not a version"))
                .with_help("Pass a version like 2.7.0, or 'bom' for Crow modules"));
        }
    }
    match (inline, version_flag) {
        (Some(a), Some(b)) if a != b => Err(CliError::usage(format!(
            "Two versions for {coord}: '{a}' in the coordinate and '{b}' from --version"
        ))
        .with_help("Give the version once")),
        (inline, flag) => Ok((coord, inline.or(flag))),
    }
}

fn validate_loopback_host(raw: &str) -> Result<String, CliError> {
    let trimmed = raw.trim();
    let normalized = if trimmed == "[::1]" { "::1" } else { trimmed };
    if normalized == "127.0.0.1"
        || normalized == "::1"
        || normalized.eq_ignore_ascii_case("localhost")
    {
        Ok(if normalized.eq_ignore_ascii_case("localhost") {
            "localhost".to_string()
        } else {
            normalized.to_string()
        })
    } else {
        Err(CliError::usage(format!(
            "Invalid --host '{raw}': only loopback hosts (127.0.0.1, ::1, localhost) are allowed"
        ))
        .with_help("CrowDevAgent is reached over local adb port forwarding on loopback"))
    }
}

fn parse_version_code(raw: &str) -> Result<i64, CliError> {
    parse_positive_i32("--version-code", raw)
}

fn parse_positive_i32(flag: &str, raw: &str) -> Result<i64, CliError> {
    let v: i64 = raw.parse().map_err(|_| {
        CliError::usage(format!("Invalid {flag} '{raw}' (expected a positive integer)"))
    })?;
    if v <= 0 || v > i64::from(i32::MAX) {
        return Err(CliError::usage(format!(
            "Invalid {flag} '{raw}' (expected 1..={})",
            i32::MAX
        )));
    }
    Ok(v)
}

fn parse_port(raw: &str) -> Result<u16, CliError> {
    let port = raw
        .parse::<u16>()
        .map_err(|_| CliError::usage(format!("Invalid --port '{raw}' (expected 1..65535)")))?;
    if port == 0 {
        return Err(CliError::usage(format!(
            "Invalid --port '{raw}' (expected 1..65535)"
        )));
    }
    Ok(port)
}

fn parse_finite_f64(raw: &str, flag: &str) -> Result<f64, CliError> {
    let v = raw
        .parse::<f64>()
        .map_err(|_| CliError::usage(format!("Invalid {flag} '{raw}'")))?;
    if !v.is_finite() {
        return Err(CliError::usage(format!(
            "Invalid {flag} '{raw}' (must be finite)"
        )));
    }
    Ok(v)
}

fn parse_duration_ms(raw: &str) -> Result<u64, CliError> {
    let v = raw.parse::<u64>().map_err(|_| {
        CliError::usage(format!("Invalid --duration '{raw}' (expected non-negative ms)"))
    })?;
    if i64::try_from(v).is_err() {
        return Err(CliError::usage(format!(
            "Invalid --duration '{raw}' (exceeds max supported ms)"
        )));
    }
    Ok(v)
}

/// Exposes all command specs for tests and future shell completion generators.
pub fn all_command_specs() -> &'static [CommandSpec] {
    COMMANDS
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cmd(args: &[&str]) -> Command {
        parse_args(args).unwrap().command
    }

    #[test]
    fn parses_fast_path_commands_and_global_flags() {
        assert_eq!(cmd(&[]), Command::QuickStart);
        assert_eq!(cmd(&["-h"]), Command::Help { topic: None });
        assert_eq!(cmd(&["--help"]), Command::Help { topic: None });
        assert_eq!(
            cmd(&["help", "build"]),
            Command::Help {
                topic: Some("build".into())
            }
        );
        assert_eq!(cmd(&["-V"]), Command::Version);
        assert_eq!(cmd(&["--version"]), Command::Version);
        assert_eq!(cmd(&["version"]), Command::Version);

        // -v is now --verbose, NOT --version!
        let verbose_build = parse_args(&["-v", "build"]).unwrap();
        assert!(verbose_build.globals.verbose);
        assert!(matches!(verbose_build.command, Command::Build { .. }));

        // Global flags work before OR after the subcommand.
        let before = parse_args(&["--json", "-q", "--no-color", "-y", "-C", "/tmp/a", "doctor"]).unwrap();
        assert_eq!(
            before.globals,
            GlobalFlags {
                json: true,
                quiet: true,
                verbose: false,
                no_color: true,
                yes: true,
                project_dir: Some("/tmp/a".into()),
            }
        );
        assert_eq!(
            before.command,
            Command::Doctor {
                project_dir: PathBuf::from("/tmp/a"),
                fix: false,
                json: true,
            }
        );

        let after = parse_args(&["doctor", "--json", "-q", "--no-color", "-y", "-C=/tmp/a"]).unwrap();
        assert_eq!(after, before);

        // --version --json works both orders.
        let v1 = parse_args(&["--json", "--version"]).unwrap();
        assert_eq!(v1.command, Command::Version);
        assert!(v1.globals.json);
        let v2 = parse_args(&["--version", "--json"]).unwrap();
        assert_eq!(v2.command, Command::Version);
        assert!(v2.globals.json);

        assert_eq!(
            cmd(&["daemon", "status", "--json"]),
            Command::Daemon(DaemonCommand::Status { json: true })
        );
        assert_eq!(
            cmd(&["daemon", "stop"]),
            Command::Daemon(DaemonCommand::Stop { json: false })
        );
        assert_eq!(
            cmd(&["daemon", "start"]),
            Command::Daemon(DaemonCommand::Start { json: false })
        );
    }

    #[test]
    fn parses_daemon_routed_commands() {
        assert_eq!(
            cmd(&[
                "new",
                "coffee-journal",
                "--design-system",
                "lens",
                "--routes",
                "--inject",
                "--package=com.example.coffee",
            ]),
            Command::New {
                name: Some("coffee-journal".into()),
                design_system: Some("lens".into()),
                routes: Some(true),
                inject: Some(true),
                toml: false,
                gradle: false,
                skills: None,
                dir: None,
                package: Some("com.example.coffee".into()),
                json: false,
            }
        );

        assert_eq!(
            cmd(&["new", "toml-demo", "--toml", "--gradle", "--no-skills"]),
            Command::New {
                name: Some("toml-demo".into()),
                design_system: None,
                routes: None,
                inject: None,
                toml: true,
                gradle: true,
                skills: Some(false),
                dir: None,
                package: None,
                json: false,
            }
        );

        // Bare `crow new` parses with None fields so the interactive wizard can prompt for them.
        assert_eq!(
            cmd(&["new"]),
            Command::New {
                name: None,
                design_system: None,
                routes: None,
                inject: None,
                toml: false,
                gradle: false,
                skills: None,
                dir: None,
                package: None,
                json: false,
            }
        );

        assert_eq!(
            cmd(&["skills", "list"]),
            Command::Skills(SkillsCommand::List {
                project_dir: None,
                json: false,
            })
        );
        assert_eq!(
            cmd(&["skills", "add", "crow-core", "crow-data", "--project=/tmp/app"]),
            Command::Skills(SkillsCommand::Add {
                names: vec!["crow-core".into(), "crow-data".into()],
                project_dir: Some("/tmp/app".into()),
                json: false,
            })
        );
        assert_eq!(
            cmd(&["--json", "skills", "update"]),
            Command::Skills(SkillsCommand::Update {
                project_dir: None,
                json: true,
            })
        );
        assert_eq!(
            cmd(&["skills", "--help"]),
            Command::Help {
                topic: Some("skills".into()),
            }
        );
        let skills_help = render_help(Some("skills"));
        assert!(
            skills_help.contains("replaced") && skills_help.contains("git"),
            "skills help must warn that local edits are replaced and kept in git"
        );

        assert_eq!(
            cmd(&["build", "--release", "--locked"]),
            Command::Build {
                release: true,
                minify: true,
                bundle: false,
                apks: false,
                locked: true,
                flavor: None,
                version_code: None,
                version_name: None,
                project_dir: ".".into(),
                out: None,
                json: false,
            }
        );
        assert_eq!(
            cmd(&["build", "--release", "--no-minify"]),
            Command::Build {
                release: true,
                minify: false,
                bundle: false,
                apks: false,
                locked: false,
                flavor: None,
                version_code: None,
                version_name: None,
                project_dir: ".".into(),
                out: None,
                json: false,
            }
        );
        assert_eq!(
            cmd(&["build", "--release", "--bundle", "--apks"]),
            Command::Build {
                release: true,
                minify: true,
                bundle: true,
                apks: true,
                locked: false,
                flavor: None,
                version_code: None,
                version_name: None,
                project_dir: ".".into(),
                out: None,
                json: false,
            }
        );
        assert!(parse_args(&["build", "--release", "--minify", "--no-minify"]).is_err());
        assert_eq!(
            cmd(&[
                "build",
                "--flavor",
                "pro",
                "--version-code",
                "42",
                "--version-name",
                "2.0.0-rc1",
            ]),
            Command::Build {
                release: false,
                minify: false,
                bundle: false,
                apks: false,
                locked: false,
                flavor: Some("pro".into()),
                version_code: Some(42),
                version_name: Some("2.0.0-rc1".into()),
                project_dir: ".".into(),
                out: None,
                json: false,
            }
        );
        assert_eq!(
            cmd(&["keys", "new", "--alias", "upload"]),
            Command::Keys {
                action: "new".into(),
                alias: Some("upload".into()),
                dname: None,
                flavor: None,
                out: None,
                overwrite: false,
                project_dir: ".".into(),
                json: false,
            }
        );
        assert_eq!(
            cmd(&[
                "publish",
                "--track",
                "internal",
                "--version-code",
                "auto",
                "--draft",
                "--dry-run",
            ]),
            Command::Publish {
                track: "internal".into(),
                draft: true,
                rollout: None,
                notes: None,
                changes_not_sent_for_review: false,
                confirm_production: false,
                dry_run: true,
                no_minify: false,
                flavor: None,
                version_code: Some("auto".into()),
                version_name: None,
                aab: None,
                project_dir: ".".into(),
                json: false,
            }
        );
        assert!(parse_args(&["build", "--version-code", "0"]).is_err());
        assert!(parse_args(&["build", "--version-code", "abc"]).is_err());
        // Crow is Android-only: --target and `-- <extra>` are gone (CLI.md command fixes).
        assert!(parse_args(&["build", "--target", "android"]).is_err());
        assert!(parse_args(&["run", "-t", "android"]).is_err());

        assert_eq!(
            cmd(&["run", "-s", "emulator-5554"]),
            Command::Run {
                release: false,
                device: Some("emulator-5554".into()),
                flavor: None,
                version_code: None,
                version_name: None,
                project_dir: ".".into(),
                json: false,
            }
        );

        assert_eq!(
            cmd(&["add", "build.crow:crow-query", "--version", "1.2.3", "--test"]),
            Command::Add {
                coordinate: "build.crow:crow-query".into(),
                version: Some("1.2.3".into()),
                test: true,
                project_dir: ".".into(),
                json: false,
            }
        );

        // `crow add` validates offline and splits an inline version.
        match cmd(&["add", "io.coil-kt:coil:2.7.0"]) {
            Command::Add { coordinate, version, .. } => {
                assert_eq!(coordinate, "io.coil-kt:coil");
                assert_eq!(version.as_deref(), Some("2.7.0"));
            }
            other => panic!("expected Add, got {other:?}"),
        }
        match cmd(&["add", "crow-query"]) {
            Command::Add { coordinate, version, .. } => {
                assert_eq!(coordinate, "crow-query");
                assert_eq!(version, None);
            }
            other => panic!("expected Add, got {other:?}"),
        }
        for bad in [
            vec!["add", "coil"],
            vec!["add", "io.coil-kt:"],
            vec!["add", "a:b:c:d"],
            vec!["add", "io.coil kt:coil"],
            vec!["add", "io.coil-kt:coil:2.7.0", "--version", "2.6.0"],
            vec!["add", "io.coil-kt:coil", "--version", "1 2"],
        ] {
            let e = parse_args(&bad).expect_err(&format!("{bad:?} must be rejected"));
            assert_eq!(e.error.exit_code, crate::term::EXIT_USAGE, "{bad:?}");
        }
        assert!(parse_args(&["add", "io.coil-kt:coil:2.7.0", "--version", "2.7.0"]).is_ok());

        assert_eq!(
            cmd(&["schema", "--out", "crow.schema.json"]),
            Command::Schema {
                out: Some("crow.schema.json".into()),
                project_dir: ".".into(),
                json: false,
            }
        );

        assert_eq!(
            cmd(&["dev", "--port=19999"]),
            Command::Dev {
                project_dir: ".".into(),
                port: 19999,
                device: None,
                headless: false,
                size: None,
                density: None,
                dark: false,
                detach: false,
                flavor: None,
                version_code: None,
                version_name: None,
                json: false,
            }
        );

        assert_eq!(
            cmd(&["dev", "--headless", "--device", "tablet", "--density", "1.5"]),
            Command::Dev {
                project_dir: ".".into(),
                port: 19876,
                device: Some("tablet".into()),
                headless: true,
                size: None,
                density: Some(1.5),
                dark: false,
                detach: false,
                flavor: None,
                version_code: None,
                version_name: None,
                json: false,
            }
        );

        assert_eq!(
            cmd(&[
                "inspect",
                "hit-test",
                "--x",
                "120.5",
                "--y=340",
                "--json",
                "--port",
                "19876",
            ]),
            Command::Inspect {
                target: "hit-test".into(),
                runtime_target: None,
                host: None,
                port: Some(19876),
                json: true,
                filter: None,
                text: None,
                kind: None,
                within: None,
                from: None,
                raw: false,
                node: None,
                format: None,
                quality: None,
                out: None,
                duration_ms: 0,
                x: Some(120.5),
                y: Some(340.0),
                project_dir: ".".into(),
            }
        );

        assert_eq!(
            cmd(&["act", "tap", "Increment", "--target", "headless", "--json"]),
            Command::Act {
                action: Some("tap".into()),
                args: vec!["Increment".into()],
                steps_json: None,
                direction: None,
                text: None,
                kind: None,
                absent: false,
                runtime_target: Some("headless".into()),
                host: None,
                port: None,
                project_dir: ".".into(),
                json: true,
            }
        );

        assert_eq!(
            cmd(&["act", "--steps", r#"[{"action":"back"}]"#]),
            Command::Act {
                action: None,
                args: vec![],
                steps_json: Some(r#"[{"action":"back"}]"#.into()),
                direction: None,
                text: None,
                kind: None,
                absent: false,
                runtime_target: None,
                host: None,
                port: None,
                project_dir: ".".into(),
                json: false,
            }
        );

        assert_eq!(
            cmd(&["test", "--filter", "Counter", "--locked", "--json"]),
            Command::Test {
                filter: Some("Counter".into()),
                locked: true,
                project_dir: ".".into(),
                json: true,
            }
        );

        assert_eq!(
            cmd(&["format"]),
            Command::Format {
                paths: vec![],
                check: false,
                project_dir: ".".into(),
                json: false,
            }
        );

        assert_eq!(
            cmd(&[
                "format",
                "--check",
                "--project=/tmp/app",
                "--json",
                "src/App.kt",
                "src/Home.kt",
            ]),
            Command::Format {
                paths: vec!["src/App.kt".into(), "src/Home.kt".into()],
                check: true,
                project_dir: "/tmp/app".into(),
                json: true,
            }
        );

        assert_eq!(
            cmd(&["--json", "format", "--", "-weird.kt"]),
            Command::Format {
                paths: vec!["-weird.kt".into()],
                check: false,
                project_dir: ".".into(),
                json: true,
            }
        );

        assert_eq!(
            cmd(&["lint"]),
            Command::Lint {
                strict: false,
                max_lines: None,
                flavor: None,
                project_dir: ".".into(),
                json: false,
            }
        );

        assert_eq!(
            cmd(&[
                "lint",
                "--strict",
                "--max-lines",
                "400",
                "--flavor",
                "pro",
                "--json",
                "-C",
                "/tmp/app"
            ]),
            Command::Lint {
                strict: true,
                max_lines: Some(400),
                flavor: Some("pro".into()),
                project_dir: "/tmp/app".into(),
                json: true,
            }
        );

        assert_eq!(
            cmd(&["mcp", "--project=/tmp/app", "--port", "19900"]),
            Command::Mcp {
                project_dir: "/tmp/app".into(),
                host: "127.0.0.1".into(),
                port: 19900,
                standalone: false,
            }
        );

        assert_eq!(
            cmd(&["mcp", "--standalone", "--project", "/tmp/app"]),
            Command::Mcp {
                project_dir: "/tmp/app".into(),
                host: "127.0.0.1".into(),
                port: 19876,
                standalone: true,
            }
        );

        assert_eq!(
            cmd(&["lsp", "--project", "/tmp/ws"]),
            Command::Lsp {
                project_dir: "/tmp/ws".into(),
                standalone: false,
            }
        );

        assert_eq!(
            cmd(&["lsp", "--standalone", "-C", "/tmp/ws"]),
            Command::Lsp {
                project_dir: "/tmp/ws".into(),
                standalone: true,
            }
        );
    }

    #[test]
    fn table_driven_parser_rejections_and_did_you_mean_suggestions() {
        let cases: &[(&[&str], Option<&str>)] = &[
            (&["buidl"], Some("crow build")),
            (&["doctro"], Some("crow doctor")),
            (&["help", "buidl"], Some("crow help build")),
            (&["help", "nonexistent-topic"], None),
            (&["daemon", "stat"], Some("crow daemon status")),
            (&["daemon", "statu"], Some("crow daemon status")),
            (&["daemon", "staus"], Some("crow daemon status")),
            (&["skills", "updaet"], Some("crow skills update")),
            (&["inspect", "tre"], Some("crow inspect tree")),
            (&["build", "--releas"], Some("--release")),
            (&["new", "app", "--desing-system", "lens"], Some("--design-system")),
            (&["new", "app", "--design-system", "materail3"], Some("material3")),
            (&["--jsno", "doctor"], Some("--json")),
        ];

        for &(argv, expected_suggestion) in cases {
            let err = parse_args(argv).expect_err(&format!("expected error for {argv:?}"));
            assert_eq!(err.error.exit_code, crate::term::EXIT_USAGE, "argv={argv:?}");
            match expected_suggestion {
                Some(sug) => {
                    let help = err.error.help.as_deref().unwrap_or("");
                    assert!(
                        help.contains(sug),
                        "argv={argv:?}: expected suggestion '{sug}' in help='{help}'"
                    );
                }
                None => {}
            }
        }

        // mcp and lsp explicitly reject --json (before or after command).
        for argv in [
            &["mcp", "--json"][..],
            &["--json", "mcp"][..],
            &["lsp", "--json"][..],
            &["--json", "lsp"][..],
        ] {
            let err = parse_args(argv).expect_err(&format!("{argv:?} must reject --json"));
            assert_eq!(err.error.exit_code, crate::term::EXIT_USAGE);
            assert!(!err.json, "{argv:?} must not emit JSON on stdout");
        }
    }

    #[test]
    fn rejects_invalid_args() {
        assert!(parse_args(&["unknown"]).is_err());
        assert!(parse_args(&["new", "app", "--routes", "--no-routes"]).is_err());
        assert!(parse_args(&["new", "app", "--inject", "--no-inject"]).is_err());
        assert!(parse_args(&["new", "app", "--skills", "--no-skills"]).is_err());
        assert!(parse_args(&["new", "app", "--design-system", "cupertino"]).is_err());
        assert!(parse_args(&["new", "app", "--gradle=yes"]).is_err());
        assert!(parse_args(&["build", "--target", "ios"]).is_err());
        assert!(parse_args(&["daemon"]).is_err());
        assert!(parse_args(&["daemon", "bogus"]).is_err());
        assert!(parse_args(&["skills"]).is_err());
        assert!(parse_args(&["skills", "bogus"]).is_err());
        assert!(parse_args(&["skills", "list", "extra"]).is_err());
        assert!(parse_args(&["skills", "update", "extra"]).is_err());
        assert!(parse_args(&["skills", "add", "--bogus"]).is_err());
        assert!(parse_args(&["inspect"]).is_err());
        assert!(parse_args(&["dev", "--port", "0"]).is_err());
        assert!(parse_args(&["test", "--bogus"]).is_err());
        assert!(parse_args(&["test", "a", "b"]).is_err());
        assert!(parse_args(&["format", "--style", "google"]).is_err());
        assert!(parse_args(&["format", "--bogus"]).is_err());
        assert!(parse_args(&["mcp", "--port", "0"]).is_err());
        assert!(parse_args(&["mcp", "--bogus"]).is_err());
        assert!(parse_args(&["lsp", "--bogus"]).is_err());
    }
}
