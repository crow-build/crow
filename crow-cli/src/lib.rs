//! Thin native Rust CLI launcher for Crow Build and `crow-daemon`.
//!
//! Zero external crate dependencies — pure Rust stdlib only.

pub mod cli;
pub mod completions;
pub mod daemon;
pub mod device;
pub mod diagnostic;
pub mod discovery;
pub mod doctor;
pub mod error;
pub mod human;
pub mod json;
pub mod memory_profile;
pub mod new_cmd;
pub mod preview_output;
pub mod progress;
pub mod project_version;
pub mod setup;
pub mod sha256;
pub mod prompt;
pub mod protocol;
pub mod skills;
pub mod spec;
pub mod stdio_proxy;
pub mod style;
pub mod suggest;
pub mod term;
pub mod test_output;
pub mod transport;
pub mod upgrade;

use std::env;
use std::fs;
use std::io::Write;
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Instant;

static JOB_SEQ: AtomicU64 = AtomicU64::new(1);

/// Embedded Draft 2020-12 JSON Schema for `crow.jsonc`, kept in lockstep with
/// `CrowManifestSchema.exportJsonSchema()` by `PublishedSchemaTest`. Serving it directly in Rust
/// lets `crow schema` run offline without starting `crow-daemon` or touching the daemon lock.
const CROW_V1_SCHEMA_JSON: &str = include_str!("../../site/public/schemas/crow.v1.schema.json");

use crate::cli::{Command, DaemonCommand, ParsedInvocation, SkillsCommand, CROW_VERSION};
use crate::daemon::{DaemonStatus, StopOutcome};
use crate::doctor::DoctorEnv;
use crate::error::CliError;
use crate::json::{JsonObjectBuilder, JsonValue};
use crate::progress::StepReporter;
use crate::protocol::{ProtocolError, RpcEvent, RpcOutcome, StepStatus};
use crate::skills::SkillsError;
use crate::style::Style;
use crate::term::{
    TermCaps, TermProfile, EXIT_DAEMON_STOPPED, EXIT_FAILED, EXIT_INTERRUPTED, EXIT_OK,
};

/// Executes raw CLI arguments, writing stdout to `out` and stderr to `err`, and returns the
/// process exit code (`0`, `1`, `2`, `3`, or `130`).
///
/// Recognizes a leading rustup-style channel selector (`+preview` or `+stable`), delegating to
/// that channel's isolated install (`~/.crow-preview` or `~/.crow`) with `CROW_HOME` set.
pub fn run<S, Out, Err>(raw_args: &[S], out: &mut Out, err: &mut Err) -> i32
where
    S: AsRef<str>,
    Out: Write,
    Err: Write,
{
    run_inner(raw_args, false, out, err)
}

/// Process entry point used by `main.rs`: delegates `+preview`/`+stable` with inherited stdio so
/// interactive prompts, TTY spinners, `crow mcp`, and `crow lsp` work seamlessly across channels.
pub fn run_process<S, Out, Err>(raw_args: &[S], out: &mut Out, err: &mut Err) -> i32
where
    S: AsRef<str>,
    Out: Write,
    Err: Write,
{
    run_inner(raw_args, true, out, err)
}

fn run_inner<S, Out, Err>(raw_args: &[S], inherit_stdio: bool, out: &mut Out, err: &mut Err) -> i32
where
    S: AsRef<str>,
    Out: Write,
    Err: Write,
{
    let mut crow_home_override: Option<std::path::PathBuf> = None;
    let mut channel_override: Option<discovery::Channel> = None;
    let effective_args: &[S] = if let Some(first) = raw_args.first() {
        let rest = &raw_args[1..];
        match discovery::parse_channel_selector(first.as_ref()) {
            Ok(None) => raw_args,
            Err(unknown) => {
                let (json_hint, no_color_hint) = prescan_channel_hints(rest);
                let caps = TermCaps::detect(json_hint, false, no_color_hint, false, false);
                let cli_err = CliError::usage(format!("Unknown channel '{unknown}'"))
                    .with_help("Supported channels: +stable, +preview");
                return emit_cli_error(&cli_err, json_hint, caps.stderr_profile(), out, err);
            }
            Ok(Some(channel)) => {
                let channel_home = discovery::resolve_channel_home(channel);
                let bin = discovery::channel_binary_path(&channel_home);
                if !bin.is_file() {
                    let (json_hint, no_color_hint) = prescan_channel_hints(rest);
                    let caps = TermCaps::detect(json_hint, false, no_color_hint, false, false);
                    let install_hint = match channel {
                        discovery::Channel::Preview => {
                            "Install the preview channel with: curl -fsSL https://crow.build/install.sh | CROW_CHANNEL=preview sh"
                        }
                        discovery::Channel::Stable => {
                            "Install the stable channel with: curl -fsSL https://crow.build/install.sh | sh"
                        }
                    };
                    let cli_err = CliError::new(
                        "channel_not_installed",
                        format!(
                            "Crow {} channel is not installed at {}",
                            channel.as_str(),
                            channel_home.display()
                        ),
                    )
                    .with_help(install_hint);
                    return emit_cli_error(&cli_err, json_hint, caps.stderr_profile(), out, err);
                }
                let same_binary = env::current_exe()
                    .ok()
                    .and_then(|p| fs::canonicalize(p).ok())
                    .zip(fs::canonicalize(&bin).ok())
                    .map_or(false, |(cur, target)| cur == target);
                if same_binary {
                    crow_home_override = Some(channel_home);
                    channel_override = Some(channel);
                    rest
                } else {
                    return delegate_to_channel_binary(
                        &bin,
                        &channel_home,
                        channel,
                        rest,
                        inherit_stdio,
                        out,
                        err,
                    );
                }
            }
        }
    } else {
        raw_args
    };

    let parsed = match cli::parse_args(effective_args) {
        Ok(p) => p,
        Err(parse_err) => {
            let caps = TermCaps::detect(parse_err.json, false, parse_err.no_color, false, false);
            return emit_cli_error(&parse_err.error, parse_err.json, caps.stderr_profile(), out, err);
        }
    };

    let caps = TermCaps::detect(
        parsed.globals.json,
        parsed.globals.yes,
        parsed.globals.no_color,
        parsed.globals.quiet,
        parsed.globals.verbose,
    );
    let crow_home = crow_home_override.unwrap_or_else(discovery::resolve_crow_home);
    let cwd = env::current_dir().unwrap_or_else(|_| std::path::PathBuf::from("."));
    execute_with_caps_and_channel(parsed, &crow_home, channel_override, &cwd, &caps, out, err)
}

fn prescan_channel_hints<S: AsRef<str>>(args: &[S]) -> (bool, bool) {
    let mut json = false;
    let mut no_color = false;
    for tok in args {
        let s = tok.as_ref();
        if s == "--" {
            break;
        }
        if s == "--json" {
            json = true;
        } else if s == "--no-color" {
            no_color = true;
        }
    }
    (json, no_color)
}

fn delegate_to_channel_binary<S, Out, Err>(
    bin: &Path,
    channel_home: &Path,
    channel: discovery::Channel,
    rest: &[S],
    inherit_stdio: bool,
    out: &mut Out,
    err: &mut Err,
) -> i32
where
    S: AsRef<str>,
    Out: Write,
    Err: Write,
{
    let mut cmd = std::process::Command::new(bin);
    for arg in rest {
        cmd.arg(arg.as_ref());
    }
    cmd.env("CROW_HOME", channel_home);
    cmd.env("CROW_CHANNEL", channel.as_str());

    if inherit_stdio {
        match cmd.status() {
            Ok(status) => status.code().unwrap_or(EXIT_FAILED),
            Err(e) => {
                let (json_hint, no_color_hint) = prescan_channel_hints(rest);
                let caps = TermCaps::detect(json_hint, false, no_color_hint, false, false);
                let cli_err = CliError::new(
                    "channel_exec_failed",
                    format!("Failed to run {}: {e}", bin.display()),
                );
                emit_cli_error(&cli_err, json_hint, caps.stderr_profile(), out, err)
            }
        }
    } else {
        match cmd.output() {
            Ok(output) => {
                let _ = out.write_all(&output.stdout);
                let _ = err.write_all(&output.stderr);
                output.status.code().unwrap_or(EXIT_FAILED)
            }
            Err(e) => {
                let (json_hint, no_color_hint) = prescan_channel_hints(rest);
                let caps = TermCaps::detect(json_hint, false, no_color_hint, false, false);
                let cli_err = CliError::new(
                    "channel_exec_failed",
                    format!("Failed to run {}: {e}", bin.display()),
                );
                emit_cli_error(&cli_err, json_hint, caps.stderr_profile(), out, err)
            }
        }
    }
}

/// Executes a parsed invocation against an explicit `crow_home` and `cwd` using plain non-TTY
/// terminal capabilities (suitable for deterministic unit and integration tests).
pub fn execute<Out, Err>(
    parsed: ParsedInvocation,
    crow_home: &Path,
    cwd: &Path,
    out: &mut Out,
    err: &mut Err,
) -> i32
where
    Out: Write,
    Err: Write,
{
    let mut caps = TermCaps::non_interactive_plain(parsed.globals.json);
    caps.quiet = parsed.globals.quiet;
    caps.verbose = parsed.globals.verbose;
    caps.no_color_flag = parsed.globals.no_color;
    caps.yes = parsed.globals.yes;
    execute_with_caps(parsed, crow_home, cwd, &caps, out, err)
}

/// Executes a parsed invocation against explicit `crow_home`, `cwd`, and [`TermCaps`].
pub fn execute_with_caps<Out, Err>(
    parsed: ParsedInvocation,
    crow_home: &Path,
    cwd: &Path,
    caps: &TermCaps,
    out: &mut Out,
    err: &mut Err,
) -> i32
where
    Out: Write,
    Err: Write,
{
    execute_with_caps_and_channel(parsed, crow_home, None, cwd, caps, out, err)
}

fn execute_with_caps_and_channel<Out, Err>(
    parsed: ParsedInvocation,
    crow_home: &Path,
    channel_override: Option<discovery::Channel>,
    cwd: &Path,
    caps: &TermCaps,
    out: &mut Out,
    err: &mut Err,
) -> i32
where
    Out: Write,
    Err: Write,
{
    let globals = parsed.globals;
    match parsed.command {
        Command::QuickStart => {
            if globals.json {
                let text = cli::render_quick_start(TermProfile::plain(80));
                let payload = JsonObjectBuilder::new()
                    .bool_field("ok", true)
                    .str_field("version", CROW_VERSION)
                    .str_field("quickStart", text)
                    .build();
                let _ = writeln!(out, "{}", payload.to_json_string());
            } else {
                let _ = writeln!(out, "{}", cli::render_quick_start(caps.stdout_profile()));
            }
            EXIT_OK
        }
        Command::Help { topic } => {
            if globals.json {
                let text = cli::render_help_with_profile(topic.as_deref(), TermProfile::plain(80));
                let mut b = JsonObjectBuilder::new().bool_field("ok", true);
                b = match &topic {
                    Some(t) => b.str_field("topic", t),
                    None => b.field("topic", JsonValue::Null),
                };
                let payload = b.str_field("help", text).build();
                let _ = writeln!(out, "{}", payload.to_json_string());
            } else {
                let _ = writeln!(
                    out,
                    "{}",
                    cli::render_help_with_profile(topic.as_deref(), caps.stdout_profile())
                );
            }
            EXIT_OK
        }
        Command::Version => {
            if globals.json {
                let payload = JsonObjectBuilder::new()
                    .bool_field("ok", true)
                    .str_field("version", CROW_VERSION)
                    .build();
                let _ = writeln!(out, "{}", payload.to_json_string());
            } else {
                let _ = writeln!(out, "crow {CROW_VERSION}");
            }
            EXIT_OK
        }
        Command::Upgrade { version, json } => {
            let profile = caps.stderr_profile();
            let mut log = |line: &str| {
                if !json && !caps.quiet {
                    let _ = writeln!(err, "  {} {line}", Style::new(profile).ok_glyph());
                }
            };
            match upgrade::run_for_channel(version.as_deref(), crow_home, channel_override, &mut log) {
                Ok(outcome) => {
                    let (payload, text) = match outcome {
                        upgrade::Outcome::Upgraded { from, to } => (
                            JsonObjectBuilder::new()
                                .bool_field("ok", true)
                                .str_field("from", &from)
                                .str_field("to", &to)
                                .build(),
                            format!("Upgraded crow {from} → {to}"),
                        ),
                        upgrade::Outcome::AlreadyCurrent { version } => (
                            JsonObjectBuilder::new()
                                .bool_field("ok", true)
                                .str_field("from", &version)
                                .str_field("to", &version)
                                .build(),
                            format!("crow {version} is up to date"),
                        ),
                    };
                    let _ = if json {
                        writeln!(out, "{}", payload.to_json_string())
                    } else {
                        writeln!(out, "{text}")
                    };
                    EXIT_OK
                }
                Err(e) => emit_cli_error(&e, json, caps.stderr_profile(), out, err),
            }
        }
        Command::UpgradeProject { project_dir, json } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            let params = JsonObjectBuilder::new()
                .str_field("projectDir", resolved_project)
                .build();
            let result = match call_daemon_rpc(
                "project/update-version",
                params,
                json,
                false,
                crow_home,
                caps,
                out,
                err,
            ) {
                Ok(RpcOutcome::Success { result, .. }) => result,
                Ok(RpcOutcome::RpcError { code, message, data }) => {
                    return emit_rpc_error(code, message, data.as_ref(), json, cwd, caps, out, err);
                }
                Err(code) => return code,
            };
            let status = project_version::Status::from_json(&result);
            if let Some(status) = status.as_ref().filter(|s| s.relation == project_version::Relation::Newer) {
                // The daemon never downgrades a manifest; the fix is a newer crow.
                let (message, help) = project_version::mismatch_warning(status).unwrap_or_default();
                let cli_err = CliError::new("project_newer", message).with_help(help);
                return emit_cli_error(&cli_err, json, caps.stderr_profile(), out, err);
            }
            if json {
                let _ = writeln!(out, "{}", result.to_json_string());
                return EXIT_OK;
            }
            match status {
                Some(status) if !status.changes.is_empty() => {
                    let _ = writeln!(
                        out,
                        "Updated {}: {}",
                        status.manifest_name(),
                        project_version::describe_changes(&status.changes)
                    );
                }
                Some(status) => {
                    let _ = writeln!(
                        out,
                        "{} already uses Crow {}",
                        status.manifest_name(),
                        status.toolchain
                    );
                }
                None => {
                    let _ = writeln!(out, "{}", result.to_json_string());
                }
            }
            EXIT_OK
        }
        Command::Completions { shell } => {
            // The parser accepted only a known shell, so the script exists.
            let _ = write!(out, "{}", completions::script(&shell).unwrap_or_default());
            EXIT_OK
        }
        Command::Doctor {
            project_dir,
            fix,
            json,
        } => {
            let resolved_project = resolve_path(cwd, &project_dir);
            if fix {
                let opts = setup::SetupOptions {
                    project_dir: resolved_project,
                    crow_home: crow_home.to_path_buf(),
                    sdk_dir: None,
                    api: None,
                    emulator: None,
                    headless: false,
                    modify_path: true,
                    yes: caps.yes,
                    json,
                };
                return setup::run_setup(&opts, caps, out, err);
            }
            let env = DoctorEnv::from_system(resolved_project.clone(), crow_home.to_path_buf());
            let report = doctor::diagnose(&env);
            if json {
                let _ = writeln!(out, "{}", report.to_json().to_json_string());
            } else {
                let _ = writeln!(out, "{}", report.format_table_styled(caps.stdout_profile()));
            }
            if report.all_ok() {
                EXIT_OK
            } else if !json && caps.is_interactive() && setup::has_fixable_issues(&report) {
                let _ = writeln!(err);
                match prompt::prompt_confirm(
                    "Run 'crow setup' to install missing tools now?",
                    true,
                    caps,
                    err,
                ) {
                    Ok(true) => {
                        let opts = setup::SetupOptions {
                            project_dir: resolved_project,
                            crow_home: crow_home.to_path_buf(),
                            sdk_dir: None,
                            api: None,
                            emulator: None,
                            headless: false,
                            modify_path: true,
                            yes: false,
                            json: false,
                        };
                        setup::run_setup(&opts, caps, out, err)
                    }
                    Ok(false) => EXIT_FAILED,
                    Err(prompt::PromptError::Cancelled) => 130,
                    Err(_) => EXIT_FAILED,
                }
            } else {
                EXIT_FAILED
            }
        }
        Command::Setup {
            project_dir,
            sdk_dir,
            api,
            emulator,
            headless,
            modify_path,
            json,
        } => {
            let resolved_project = resolve_path(cwd, &project_dir);
            let resolved_sdk = sdk_dir.map(|p| resolve_path(cwd, &p));
            let opts = setup::SetupOptions {
                project_dir: resolved_project,
                crow_home: crow_home.to_path_buf(),
                sdk_dir: resolved_sdk,
                api,
                emulator: if headless { Some(false) } else { emulator },
                headless,
                modify_path,
                yes: caps.yes,
                json,
            };
            setup::run_setup(&opts, caps, out, err)
        }
        Command::Daemon(sub) => execute_daemon_command(sub, crow_home, cwd, caps, out, err),
        Command::Skills(sub) => execute_skills_command(sub, crow_home, cwd, caps, out, err),
        Command::New {
            name,
            design_system,
            routes,
            inject,
            toml,
            gradle,
            skills,
            dir,
            package,
            json,
        } => {
            let args = new_cmd::NewArgs {
                name,
                design_system,
                routes,
                inject,
                toml,
                gradle,
                skills,
                dir,
                package,
                json,
            };
            execute_new_command(args, crow_home, cwd, caps, out, err)
        }
        Command::Build {
            release,
            minify,
            bundle,
            apks,
            locked,
            flavor,
            version_code,
            version_name,
            project_dir,
            out: out_path,
            json,
        } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            if let Some(code) = check_project_version(&resolved_project, crow_home, caps, err) {
                return code;
            }
            let mut b = JsonObjectBuilder::new()
                .str_field("projectDir", resolved_project)
                .str_field("cwd", cwd.to_string_lossy())
                .bool_field("release", release)
                .bool_field("minify", minify)
                .bool_field("bundle", bundle)
                .bool_field("apks", apks)
                .bool_field("locked", locked)
                .opt_str_field("flavor", flavor.as_deref())
                .opt_str_field("versionName", version_name.as_deref())
                .opt_str_field("out", out_path.as_deref())
                .bool_field("json", json)
                .field("env", build_client_env_node());
            if let Some(vc) = version_code {
                b = b.int_field("versionCode", vc);
            }
            route_to_daemon("build/android", b.build(), json, false, crow_home, cwd, caps, out, err)
        }
        Command::Keys {
            action,
            alias,
            dname,
            flavor,
            out: out_path,
            overwrite,
            project_dir,
            json,
        } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            let method = if action == "export-cert" {
                "keys/exportCert"
            } else {
                "keys/new"
            };
            let params = JsonObjectBuilder::new()
                .str_field("projectDir", resolved_project)
                .opt_str_field("alias", alias.as_deref())
                .opt_str_field("dname", dname.as_deref())
                .opt_str_field("flavor", flavor.as_deref())
                .opt_str_field("out", out_path.as_deref())
                .bool_field("overwrite", overwrite)
                .bool_field("json", json)
                .field("env", build_client_env_node())
                .build();
            route_to_daemon(method, params, json, false, crow_home, cwd, caps, out, err)
        }
        Command::Publish {
            track,
            draft,
            rollout,
            notes,
            changes_not_sent_for_review,
            confirm_production,
            dry_run,
            no_minify,
            flavor,
            version_code,
            version_name,
            aab,
            project_dir,
            json,
        } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            if let Some(code) = check_project_version(&resolved_project, crow_home, caps, err) {
                return code;
            }
            let mut b = JsonObjectBuilder::new()
                .str_field("projectDir", resolved_project)
                .str_field("track", track)
                .bool_field("draft", draft)
                .bool_field("changesNotSentForReview", changes_not_sent_for_review)
                .bool_field("confirmProduction", confirm_production)
                .bool_field("dryRun", dry_run)
                .bool_field("noMinify", no_minify)
                .opt_str_field("flavor", flavor.as_deref())
                .opt_str_field("versionCode", version_code.as_deref())
                .opt_str_field("versionName", version_name.as_deref())
                .opt_str_field("aab", aab.as_deref())
                .bool_field("json", json)
                .field("env", build_client_env_node());
            if let Some(r) = rollout {
                b = b.field("rollout", JsonValue::Float(r));
            }
            if let Some(raw_note) = notes {
                if let Some((lang, text)) = raw_note.split_once('=') {
                    let note_obj = JsonObjectBuilder::new()
                        .str_field("language", lang.trim())
                        .str_field("text", text)
                        .build();
                    b = b.field("notes", JsonValue::Array(vec![note_obj]));
                }
            }
            route_to_daemon("publish/play", b.build(), json, false, crow_home, cwd, caps, out, err)
        }
        Command::Run {
            release,
            device,
            flavor,
            version_code,
            version_name,
            project_dir,
            json,
        } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            if let Some(code) = check_project_version(&resolved_project, crow_home, caps, err) {
                return code;
            }
            let selected_device = match device::preflight_device(
                Path::new(&resolved_project),
                device.as_deref(),
                crow_home,
                caps,
                err,
            ) {
                Ok(serial) => serial,
                Err(cli_err) => {
                    return emit_cli_error(&cli_err, json, caps.stderr_profile(), out, err);
                }
            };
            let mut b = JsonObjectBuilder::new()
                .str_field("projectDir", resolved_project)
                .bool_field("release", release)
                .str_field("device", selected_device)
                .opt_str_field("flavor", flavor.as_deref())
                .opt_str_field("versionName", version_name.as_deref())
                .bool_field("json", json)
                .field("env", build_client_env_node());
            if let Some(vc) = version_code {
                b = b.int_field("versionCode", vc);
            }
            route_to_daemon("build/run", b.build(), json, false, crow_home, cwd, caps, out, err)
        }
        Command::Add {
            coordinate,
            version,
            test,
            project_dir,
            json,
        } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            let params = JsonObjectBuilder::new()
                .str_field("projectDir", resolved_project)
                .str_field("coordinate", coordinate)
                .opt_str_field("version", version.as_deref())
                .bool_field("test", test)
                .bool_field("json", json)
                .build();
            route_to_daemon("build/add", params, json, false, crow_home, cwd, caps, out, err)
        }
        Command::Schema {
            out: out_path,
            project_dir: _,
            json,
        } => execute_schema_command(out_path.as_deref(), json, cwd, caps, out, err),
        Command::Dev {
            project_dir,
            port,
            device,
            headless,
            size,
            density,
            dark,
            detach,
            flavor,
            version_code,
            version_name,
            json,
        } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            if let Some(code) = check_project_version(&resolved_project, crow_home, caps, err) {
                return code;
            }
            if headless {
                let mut b = JsonObjectBuilder::new()
                    .str_field("projectDir", resolved_project)
                    .bool_field("headless", true)
                    .opt_str_field("device", device.as_deref())
                    .opt_str_field("size", size.as_deref())
                    .bool_field("dark", dark)
                    .bool_field("detach", detach)
                    .opt_str_field("flavor", flavor.as_deref())
                    .bool_field("json", json)
                    .field("env", build_client_env_node());
                if let Some(d) = density {
                    b = b.field("density", JsonValue::Float(d));
                }
                if let Some(vc) = version_code {
                    b = b.int_field("versionCode", vc);
                }
                return route_to_daemon(
                    "live/dev",
                    b.build(),
                    json,
                    !detach,
                    crow_home,
                    cwd,
                    caps,
                    out,
                    err,
                );
            }
            let selected_device = match device::preflight_device(
                Path::new(&resolved_project),
                device.as_deref(),
                crow_home,
                caps,
                err,
            ) {
                Ok(serial) => serial,
                Err(cli_err) => {
                    return emit_cli_error(&cli_err, json, caps.stderr_profile(), out, err);
                }
            };
            let mut b = JsonObjectBuilder::new()
                .str_field("projectDir", resolved_project)
                .int_field("port", i64::from(port))
                .str_field("device", selected_device)
                .opt_str_field("flavor", flavor.as_deref())
                .opt_str_field("versionName", version_name.as_deref())
                .bool_field("json", json)
                .field("env", build_client_env_node());
            if let Some(vc) = version_code {
                b = b.int_field("versionCode", vc);
            }
            route_to_daemon("live/dev", b.build(), json, true, crow_home, cwd, caps, out, err)
        }
        Command::Inspect {
            target,
            runtime_target,
            host,
            port,
            json,
            filter,
            text,
            kind,
            within,
            from,
            raw,
            node,
            format,
            quality,
            out: out_path,
            duration_ms,
            x,
            y,
            project_dir,
        } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            let mut b = JsonObjectBuilder::new()
                .str_field("projectDir", resolved_project)
                .str_field("cwd", cwd.to_string_lossy())
                .str_field("target", target)
                .opt_str_field("deviceTarget", runtime_target.as_deref())
                .opt_str_field("host", host.as_deref())
                .bool_field("json", json)
                .opt_str_field("filter", filter.as_deref())
                .opt_str_field("text", text.as_deref())
                .opt_str_field("kind", kind.as_deref())
                .opt_str_field("within", within.as_deref())
                .bool_field("raw", raw)
                .opt_str_field("node", node.as_deref())
                .opt_str_field("format", format.as_deref())
                .opt_str_field("out", out_path.as_deref())
                .int_field("durationMs", duration_ms as i64)
                .field("env", build_client_env_node());
            if let Some(p) = port {
                b = b.int_field("port", i64::from(p));
            }
            if let Some(f) = from {
                b = b.int_field("from", f);
            }
            if let Some(q) = quality {
                b = b.int_field("quality", q);
            }
            if let Some(xv) = x {
                b = b.field("x", JsonValue::Float(xv));
            }
            if let Some(yv) = y {
                b = b.field("y", JsonValue::Float(yv));
            }
            route_to_daemon("live/inspect", b.build(), json, false, crow_home, cwd, caps, out, err)
        }
        Command::Act {
            action,
            args,
            steps_json,
            direction,
            text,
            kind,
            absent,
            runtime_target,
            host,
            port,
            project_dir,
            json,
        } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            let mut b = JsonObjectBuilder::new()
                .str_field("projectDir", resolved_project)
                .opt_str_field("deviceTarget", runtime_target.as_deref())
                .opt_str_field("host", host.as_deref())
                .bool_field("json", json)
                .field("env", build_client_env_node());
            if let Some(p) = port {
                b = b.int_field("port", i64::from(p));
            }
            if let Some(raw_steps) = steps_json {
                b = b.str_field("stepsJson", raw_steps);
            } else if let Some(act_name) = action {
                let step = match act_name.as_str() {
                    "tap" => {
                        let target = args.first().cloned().unwrap_or_default();
                        JsonObjectBuilder::new()
                            .str_field("action", "press")
                            .str_field("target", target)
                            .build()
                    }
                    "type" => {
                        let target = args.first().cloned().unwrap_or_default();
                        let value = args.get(1).cloned().unwrap_or_default();
                        JsonObjectBuilder::new()
                            .str_field("action", "setText")
                            .str_field("target", target)
                            .str_field("text", value)
                            .build()
                    }
                    "scroll" => {
                        let mut sb = JsonObjectBuilder::new()
                            .str_field("action", "scroll")
                            .str_field("direction", direction.as_deref().unwrap_or("down"));
                        if let Some(t) = args.first() {
                            sb = sb.str_field("target", t);
                        }
                        sb.build()
                    }
                    "back" => JsonObjectBuilder::new().str_field("action", "back").build(),
                    "wait" => {
                        let mut sb = JsonObjectBuilder::new()
                            .str_field("action", "waitFor")
                            .opt_str_field("text", text.as_deref())
                            .opt_str_field("kind", kind.as_deref());
                        if absent {
                            sb = sb.bool_field("absent", true);
                        }
                        sb.build()
                    }
                    other => {
                        let cli_err = CliError::usage(format!("Unknown act subcommand '{other}'"));
                        return emit_cli_error(&cli_err, json, caps.stderr_profile(), out, err);
                    }
                };
                b = b.field("steps", JsonValue::Array(vec![step]));
            }
            route_to_daemon("live/act", b.build(), json, false, crow_home, cwd, caps, out, err)
        }
        Command::Test {
            filter,
            locked,
            project_dir,
            json,
        } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            if let Some(code) = check_project_version(&resolved_project, crow_home, caps, err) {
                return code;
            }
            let params = JsonObjectBuilder::new()
                .str_field("projectDir", resolved_project)
                .opt_str_field("filter", filter.as_deref())
                .bool_field("locked", locked)
                .bool_field("json", json)
                .field("env", build_client_env_node())
                .build();
            route_to_daemon("build/test", params, json, false, crow_home, cwd, caps, out, err)
        }
        Command::Preview {
            out_dir,
            filter,
            density,
            dump,
            locked,
            project_dir,
            json,
        } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            if let Some(code) = check_project_version(&resolved_project, crow_home, caps, err) {
                return code;
            }
            let mut b = JsonObjectBuilder::new()
                .str_field("projectDir", resolved_project)
                .str_field("cwd", cwd.to_string_lossy())
                .str_field("outDir", out_dir)
                .opt_str_field("filter", filter.as_deref())
                .bool_field("dump", dump)
                .bool_field("locked", locked)
                .bool_field("json", json)
                .field("env", build_client_env_node());
            if let Some(d) = density {
                b = b.field("density", JsonValue::Float(d));
            }
            route_to_daemon("build/preview", b.build(), json, false, crow_home, cwd, caps, out, err)
        }
        Command::Format {
            paths,
            check,
            project_dir,
            json,
        } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            let params = JsonObjectBuilder::new()
                .str_field("projectDir", resolved_project)
                .str_field("cwd", cwd.to_string_lossy())
                .bool_field("check", check)
                .field(
                    "paths",
                    JsonValue::Array(paths.into_iter().map(JsonValue::String).collect()),
                )
                .build();
            route_to_daemon("build/format", params, json, false, crow_home, cwd, caps, out, err)
        }
        Command::Lint {
            strict,
            max_lines,
            flavor,
            project_dir,
            json,
        } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            if let Some(code) = check_project_version(&resolved_project, crow_home, caps, err) {
                return code;
            }
            let mut b = JsonObjectBuilder::new()
                .str_field("projectDir", resolved_project)
                .bool_field("strict", strict)
                .opt_str_field("flavor", flavor.as_deref())
                .bool_field("json", json)
                .field("env", build_client_env_node());
            if let Some(ml) = max_lines {
                b = b.int_field("maxLines", ml);
            }
            route_to_daemon("project/lint", b.build(), json, false, crow_home, cwd, caps, out, err)
        }
        Command::Mcp {
            project_dir,
            host,
            port,
            standalone,
        } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            let res = if standalone {
                daemon::run_mcp_stdio(crow_home, &resolved_project, &host, port)
            } else {
                stdio_proxy::run_mcp_daemon_proxy(crow_home, &resolved_project, &host, port, err)
            };
            match res {
                Ok(code) => code,
                Err(e) => {
                    let cli_err = e.to_cli_error();
                    emit_cli_error(&cli_err, false, caps.stderr_profile(), out, err)
                }
            }
        }
        Command::Lsp {
            project_dir,
            standalone,
        } => {
            let resolved_project = resolve_path_str(cwd, &project_dir);
            let res = if standalone {
                daemon::run_lsp_stdio(crow_home, &resolved_project)
            } else {
                stdio_proxy::run_lsp_daemon_proxy(crow_home, &resolved_project, err)
            };
            match res {
                Ok(code) => code,
                Err(e) => {
                    let cli_err = e.to_cli_error();
                    emit_cli_error(&cli_err, false, caps.stderr_profile(), out, err)
                }
            }
        }
    }
}

fn execute_schema_command<Out, Err>(
    out_path: Option<&str>,
    json_mode: bool,
    cwd: &Path,
    caps: &TermCaps,
    out: &mut Out,
    err: &mut Err,
) -> i32
where
    Out: Write,
    Err: Write,
{
    let schema_val = match json::parse(CROW_V1_SCHEMA_JSON) {
        Ok(v) => v,
        Err(e) => {
            let cli_err = CliError::new("schema_error", format!("embedded schema is invalid: {e}"));
            return emit_cli_error(&cli_err, json_mode, caps.stderr_profile(), out, err);
        }
    };
    let pretty = format!("{}\n", schema_val.to_pretty_json_string());

    if let Some(raw_out) = out_path.filter(|s| !s.trim().is_empty()) {
        let dest = resolve_path(cwd, Path::new(raw_out));
        if let Some(parent) = dest.parent() {
            if let Err(e) = fs::create_dir_all(parent) {
                let cli_err = CliError::new(
                    "io_error",
                    format!("failed to create directory for {}: {e}", dest.display()),
                );
                return emit_cli_error(&cli_err, json_mode, caps.stderr_profile(), out, err);
            }
        }
        if let Err(e) = fs::write(&dest, &pretty) {
            let cli_err = CliError::new(
                "io_error",
                format!("failed to write {}: {e}", dest.display()),
            );
            return emit_cli_error(&cli_err, json_mode, caps.stderr_profile(), out, err);
        }
        let abs = fs::canonicalize(&dest).unwrap_or(dest);
        let msg = format!("Wrote the crow.jsonc JSON Schema to {}", abs.display());
        if json_mode {
            let payload = JsonObjectBuilder::new()
                .bool_field("ok", true)
                .int_field("exitCode", 0)
                .str_field("out", abs.to_string_lossy())
                .str_field("output", &msg)
                .build();
            let _ = writeln!(out, "{}", payload.to_json_string());
        } else {
            let _ = writeln!(out, "{msg}");
        }
        return EXIT_OK;
    }

    if json_mode {
        let payload = JsonObjectBuilder::new()
            .bool_field("ok", true)
            .int_field("exitCode", 0)
            .field("schema", schema_val)
            .build();
        let _ = writeln!(out, "{}", payload.to_json_string());
    } else {
        let _ = write!(out, "{pretty}");
    }
    EXIT_OK
}

fn execute_daemon_command<Out, Err>(
    sub: DaemonCommand,
    crow_home: &Path,
    cwd: &Path,
    caps: &TermCaps,
    out: &mut Out,
    err: &mut Err,
) -> i32
where
    Out: Write,
    Err: Write,
{
    let home = human::home_dir();
    match sub {
        DaemonCommand::Status { json } => match daemon::probe_status(crow_home) {
            DaemonStatus::Running { info, ping_ms } => {
                if json {
                    let payload = JsonObjectBuilder::new()
                        .bool_field("ok", true)
                        .bool_field("running", true)
                        .int_field("pid", i64::from(info.pid))
                        .str_field("transport", info.transport.as_str())
                        .str_field("endpoint", &info.endpoint)
                        .int_field("protocolVersion", i64::from(info.protocol_version))
                        .int_field("pingMs", ping_ms as i64)
                        .opt_str_field("crowVersion", info.crow_version.as_deref())
                        .opt_str_field("javaHome", info.java_home.as_deref())
                        .opt_str_field("startedAt", info.started_at.as_deref())
                        .build();
                    let _ = writeln!(out, "{}", payload.to_json_string());
                } else {
                    let endpoint = human::format_home_path(Path::new(&info.endpoint), home.as_deref());
                    let _ = writeln!(
                        out,
                        "crow-daemon: running (pid {}, {}:{}, ping {})",
                        info.pid,
                        info.transport.as_str(),
                        endpoint,
                        human::format_duration_ms(ping_ms),
                    );
                }
                EXIT_OK
            }
            DaemonStatus::Stopped { reason } => {
                if json {
                    let payload = JsonObjectBuilder::new()
                        .bool_field("ok", true)
                        .bool_field("running", false)
                        .str_field("reason", &reason)
                        .build();
                    let _ = writeln!(out, "{}", payload.to_json_string());
                } else {
                    let _ = writeln!(out, "crow-daemon: stopped ({reason})");
                }
                EXIT_DAEMON_STOPPED
            }
        },
        DaemonCommand::Start { json } => {
            match daemon::ensure_daemon_running_with_caps(crow_home, caps, err) {
            Ok((info, _stream)) => {
                if json {
                    let payload = JsonObjectBuilder::new()
                        .bool_field("ok", true)
                        .bool_field("running", true)
                        .int_field("pid", i64::from(info.pid))
                        .str_field("transport", info.transport.as_str())
                        .str_field("endpoint", &info.endpoint)
                        .int_field("protocolVersion", i64::from(info.protocol_version))
                        .build();
                    let _ = writeln!(out, "{}", payload.to_json_string());
                } else {
                    let endpoint = human::format_home_path(Path::new(&info.endpoint), home.as_deref());
                    let _ = writeln!(
                        out,
                        "crow-daemon: running (pid {}, {}:{})",
                        info.pid,
                        info.transport.as_str(),
                        endpoint
                    );
                }
                EXIT_OK
            }
            Err(e) => emit_cli_error(&e.to_cli_error(), json, caps.stderr_profile(), out, err),
            }
        }
        DaemonCommand::Stop { json } => match daemon::stop_daemon(crow_home) {
            Ok(StopOutcome::Stopped { pid }) => {
                if json {
                    let payload = JsonObjectBuilder::new()
                        .bool_field("ok", true)
                        .bool_field("stopped", true)
                        .int_field("pid", i64::from(pid))
                        .build();
                    let _ = writeln!(out, "{}", payload.to_json_string());
                } else {
                    let _ = writeln!(out, "crow-daemon: stopped (pid {pid})");
                }
                EXIT_OK
            }
            Ok(StopOutcome::AlreadyStopped { reason }) => {
                if json {
                    let payload = JsonObjectBuilder::new()
                        .bool_field("ok", true)
                        .bool_field("stopped", true)
                        .bool_field("alreadyStopped", true)
                        .str_field("reason", &reason)
                        .build();
                    let _ = writeln!(out, "{}", payload.to_json_string());
                } else {
                    // Once, plainly (CLI.md); the why (no daemon.json, a stale pid) is detail.
                    let _ = writeln!(out, "crow-daemon is already stopped");
                    if caps.verbose {
                        let _ = writeln!(err, "  {reason}");
                    }
                }
                EXIT_OK
            }
            Err(e) => emit_cli_error(&e.to_cli_error(), json, caps.stderr_profile(), out, err),
        },
        DaemonCommand::Restart { json } => {
            match daemon::restart_daemon_with_caps(crow_home, caps, err) {
                Ok((info, _stream)) => {
                    if json {
                        let payload = JsonObjectBuilder::new()
                            .bool_field("ok", true)
                            .bool_field("running", true)
                            .int_field("pid", i64::from(info.pid))
                            .str_field("transport", info.transport.as_str())
                            .str_field("endpoint", &info.endpoint)
                            .int_field("protocolVersion", i64::from(info.protocol_version))
                            .build();
                        let _ = writeln!(out, "{}", payload.to_json_string());
                    } else {
                        let endpoint =
                            human::format_home_path(Path::new(&info.endpoint), home.as_deref());
                        let _ = writeln!(
                            out,
                            "crow-daemon: running (pid {}, {}:{})",
                            info.pid,
                            info.transport.as_str(),
                            endpoint
                        );
                    }
                    EXIT_OK
                }
                Err(e) => emit_cli_error(&e.to_cli_error(), json, caps.stderr_profile(), out, err),
            }
        }
        DaemonCommand::Sessions { stop, port, json } => {
            let live_pid = discovery::read_daemon_info(&discovery::daemon_json_path(crow_home))
                .ok()
                .flatten()
                .filter(|info| discovery::is_pid_alive(info.pid));
            if live_pid.is_none()
                && matches!(daemon::probe_status(crow_home), DaemonStatus::Stopped { .. })
            {
                if json {
                    let payload = if stop {
                        JsonObjectBuilder::new()
                            .bool_field("ok", true)
                            .int_field("exitCode", 0)
                            .int_field("stopped", 0)
                            .field("ports", JsonValue::Array(Vec::new()))
                            .str_field("output", "No active dev sessions (crow-daemon is stopped)")
                            .build()
                    } else {
                        JsonObjectBuilder::new()
                            .bool_field("ok", true)
                            .int_field("exitCode", 0)
                            .int_field("count", 0)
                            .field("sessions", JsonValue::Array(Vec::new()))
                            .str_field("output", "No active dev sessions (crow-daemon is stopped)")
                            .build()
                    };
                    let _ = writeln!(out, "{}", payload.to_json_string());
                } else {
                    let _ = writeln!(out, "No active dev sessions (crow-daemon is stopped)");
                }
                return EXIT_OK;
            }
            if stop {
                let mut b = JsonObjectBuilder::new();
                if let Some(p) = port {
                    b = b.int_field("port", i64::from(p));
                }
                route_to_daemon("live/stop", b.build(), json, false, crow_home, cwd, caps, out, err)
            } else {
                route_to_daemon(
                    "live/sessions",
                    JsonObjectBuilder::new().build(),
                    json,
                    false,
                    crow_home,
                    cwd,
                    caps,
                    out,
                    err,
                )
            }
        }
        DaemonCommand::Logs {
            lines,
            project_dir,
            json,
        } => {
            let log_path = discovery::daemon_log_path(crow_home);
            let filter_project = resolve_log_filter_project(cwd, project_dir.as_deref());
            let tail = daemon::read_log_tail_for_project(
                &log_path,
                lines,
                filter_project.as_deref(),
            );
            if json {
                let line_values: Vec<JsonValue> = if tail.is_empty() {
                    Vec::new()
                } else {
                    tail.lines().map(|l| JsonValue::String(l.to_string())).collect()
                };
                let payload = JsonObjectBuilder::new()
                    .bool_field("ok", true)
                    .str_field("logPath", log_path.to_string_lossy())
                    .opt_str_field("project", filter_project.as_deref())
                    .field("lines", JsonValue::Array(line_values))
                    .build();
                let _ = writeln!(out, "{}", payload.to_json_string());
            } else if tail.is_empty() {
                let shown = human::format_home_path(&log_path, home.as_deref());
                let _ = writeln!(out, "No logs found at {shown}");
            } else {
                let _ = writeln!(out, "{tail}");
            }
            EXIT_OK
        }
    }
}

/// Resolves the project name to filter `crow daemon logs` by:
/// - With explicit `-C <dir>`: manifest `name` in `<dir>`, falling back to its directory basename.
/// - Without `-C`: manifest `name` in the nearest ancestor directory containing `crow.jsonc` /
///   `crow.toml`, or `None` (show all projects) when outside a Crow project.
fn resolve_log_filter_project(cwd: &Path, explicit_dir: Option<&str>) -> Option<String> {
    if let Some(raw) = explicit_dir {
        let dir = resolve_path(cwd, Path::new(raw));
        return project_version::read_project_name(&dir).or_else(|| {
            let canon = fs::canonicalize(&dir).unwrap_or(dir);
            canon
                .file_name()
                .and_then(|n| n.to_str())
                .filter(|s| !s.is_empty())
                .map(str::to_string)
        });
    }
    let mut cursor = Some(cwd);
    while let Some(dir) = cursor {
        if dir.join("crow.jsonc").is_file() || dir.join("crow.toml").is_file() {
            return project_version::read_project_name(dir).or_else(|| {
                dir.file_name()
                    .and_then(|n| n.to_str())
                    .filter(|s| !s.is_empty())
                    .map(str::to_string)
            });
        }
        cursor = dir.parent();
    }
    None
}

fn execute_skills_command<Out, Err>(
    sub: SkillsCommand,
    crow_home: &Path,
    cwd: &Path,
    caps: &TermCaps,
    out: &mut Out,
    err: &mut Err,
) -> i32
where
    Out: Write,
    Err: Write,
{
    let exe = env::current_exe().ok();
    let (json, result) = match sub {
        SkillsCommand::List { project_dir, json } => {
            let project = skills::resolve_skills_project_dir(cwd, project_dir.as_deref());
            (json, skills::cmd_list(crow_home, &project, json, exe.as_deref(), out))
        }
        SkillsCommand::Add {
            names,
            project_dir,
            json,
        } => {
            let project = skills::resolve_skills_project_dir(cwd, project_dir.as_deref());
            (
                json,
                skills::cmd_add(crow_home, &project, &names, json, exe.as_deref(), out),
            )
        }
        SkillsCommand::Update { project_dir, json } => {
            let project = skills::resolve_skills_project_dir(cwd, project_dir.as_deref());
            (
                json,
                skills::cmd_update(crow_home, &project, json, exe.as_deref(), out),
            )
        }
    };

    match result {
        Ok(()) => EXIT_OK,
        Err(e) => {
            let cli_err = skills_error_to_cli_error(&e);
            emit_cli_error(&cli_err, json, caps.stderr_profile(), out, err)
        }
    }
}

fn skills_error_to_cli_error(e: &SkillsError) -> CliError {
    match e {
        SkillsError::BundledNotFound(msg) => CliError::new("skills_not_found", msg)
            .with_help("Reinstall Crow to restore the bundled skills directory."),
        SkillsError::UnknownSkills { valid, .. } => CliError::new("unknown_skill", e.to_string())
            .with_help(format!("Available skills: {}", valid.join(", "))),
        SkillsError::Io(msg) => CliError::new("io_error", msg),
    }
}

#[allow(clippy::too_many_arguments)]
fn execute_new_command<Out, Err>(
    args: new_cmd::NewArgs,
    crow_home: &Path,
    cwd: &Path,
    caps: &TermCaps,
    out: &mut Out,
    err: &mut Err,
) -> i32
where
    Out: Write,
    Err: Write,
{
    let json_mode = args.json;
    let resolved = match new_cmd::resolve_interactive_or_default(&args, cwd, caps, err) {
        Ok(r) => r,
        Err(cli_err) => {
            return emit_cli_error(&cli_err, json_mode, caps.stderr_profile(), out, err);
        }
    };

    let target_dir = new_cmd::resolve_target_dir(cwd, resolved.dir.as_deref(), &resolved.name);
    let existed_before = target_dir.exists();
    let home = human::home_dir();
    let display_target = format_display_path(&target_dir, cwd, home.as_deref());

    if !json_mode && !caps.quiet {
        let summary = new_cmd::render_choices_summary(
            &resolved,
            &display_target,
            caps.stderr_profile(),
        );
        let _ = writeln!(err, "{summary}\n");
        let _ = err.flush();
    }

    let params = JsonObjectBuilder::new()
        .str_field("name", &resolved.name)
        .str_field("designSystem", &resolved.design_system)
        .bool_field("routes", resolved.routes)
        .bool_field("inject", resolved.inject)
        .bool_field("toml", resolved.toml)
        .bool_field("gradle", resolved.gradle)
        .opt_str_field("dir", resolved.dir.as_deref())
        .opt_str_field("package", resolved.rpc_package.as_deref())
        .str_field("cwd", cwd.to_string_lossy())
        .bool_field("json", json_mode)
        .build();

    let outcome = match call_daemon_rpc(
        "build/new",
        params,
        json_mode,
        false,
        crow_home,
        caps,
        out,
        err,
    ) {
        Ok(o) => o,
        Err(code) => {
            if code == EXIT_INTERRUPTED && !existed_before && target_dir.exists() {
                let _ = fs::remove_dir_all(&target_dir);
            }
            return code;
        }
    };

    match outcome {
        RpcOutcome::Success {
            exit_code,
            output,
            mut result,
        } => {
            let mut installed_skills: Option<Vec<skills::BundledSkill>> = None;
            if exit_code == 0 && resolved.install_skills {
                if term::is_interrupted() {
                    if !existed_before && target_dir.exists() {
                        let _ = fs::remove_dir_all(&target_dir);
                    }
                    emit_cancelled(json_mode, caps.stderr_profile(), out, err);
                    return EXIT_INTERRUPTED;
                }
                if let Some(proj_dir) = result
                    .get("projectDir")
                    .and_then(JsonValue::as_str)
                    .map(Path::new)
                    .filter(|p| p.is_dir())
                {
                    let skills_start = Instant::now();
                    let exe = env::current_exe().ok();
                    match skills::install_all_for_new_project(crow_home, proj_dir, exe.as_deref()) {
                        Ok(Some(list)) => {
                            if term::is_interrupted() {
                                if !existed_before && proj_dir.exists() {
                                    let _ = fs::remove_dir_all(proj_dir);
                                }
                                emit_cancelled(json_mode, caps.stderr_profile(), out, err);
                                return EXIT_INTERRUPTED;
                            }
                            let elapsed_ms = skills_start.elapsed().as_millis() as u64;
                            if !json_mode && !caps.quiet {
                                let noun = if list.len() == 1 { "skill" } else { "skills" };
                                let line = progress::render_settled_step(
                                    StepStatus::Done,
                                    &format!("Installed {} Crow {noun}", list.len()),
                                    Some(elapsed_ms),
                                    false,
                                    caps.stderr_profile(),
                                );
                                let _ = writeln!(err, "{line}");
                                let _ = err.flush();
                            }
                            installed_skills = Some(list);
                        }
                        Ok(None) => {
                            if !json_mode && !caps.quiet {
                                let _ = writeln!(
                                    err,
                                    "warning: bundled Crow skills not found; skipping skill installation"
                                );
                            }
                        }
                        Err(e) => {
                            let cli_err = skills_error_to_cli_error(&e);
                            return emit_cli_error(
                                &cli_err,
                                json_mode,
                                caps.stderr_profile(),
                                out,
                                err,
                            );
                        }
                    }
                }
            }

            if json_mode {
                if let (Some(list), JsonValue::Object(ref mut entries)) =
                    (&installed_skills, &mut result)
                {
                    let names = list
                        .iter()
                        .map(|s| JsonValue::String(s.name.clone()))
                        .collect();
                    entries.retain(|(k, _)| k != "skillsInstalled");
                    entries.push(("skillsInstalled".into(), JsonValue::Array(names)));
                }
                let normalized = error::normalize_daemon_json_result(result, exit_code);
                let _ = writeln!(out, "{}", normalized.to_json_string());
            } else if exit_code == 0 {
                let actual_dir = result
                    .get("projectDir")
                    .and_then(JsonValue::as_str)
                    .map(Path::new)
                    .unwrap_or(&target_dir);
                let display_dir = format_display_path(actual_dir, cwd, home.as_deref());
                let skill_count = installed_skills.as_ref().map(Vec::len);

                if caps.quiet {
                    let quiet_line = new_cmd::render_quiet_summary(
                        &resolved.name,
                        &display_dir,
                        caps.stdout_profile(),
                    );
                    let _ = write_line(out, &quiet_line);
                } else if let Some(rel_files) = extract_relative_created_files(&result, actual_dir)
                {
                    let _ = writeln!(err);
                    let _ = err.flush();
                    let rendered = new_cmd::render_new_complete(
                        &resolved.name,
                        &display_dir,
                        &rel_files,
                        skill_count,
                        caps.stdout_profile(),
                    );
                    let _ = write_line(out, &rendered);
                } else if let Some(text) = output {
                    if !text.is_empty() {
                        let rendered = match skill_count {
                            Some(count) => format_new_output_with_skills(&text, count),
                            None => text,
                        };
                        let _ = write_line(out, &rendered);
                    }
                }
            } else {
                render_failed_rpc_result(&result, output.as_deref(), exit_code, None, cwd, caps, out, err);
            }
            exit_code
        }
        RpcOutcome::RpcError {
            code,
            message,
            data,
        } => emit_rpc_error(code, message, data.as_ref(), json_mode, cwd, caps, out, err),
    }
}

fn format_display_path(path: &Path, cwd: &Path, home: Option<&Path>) -> String {
    if path.strip_prefix(cwd).is_ok() {
        return human::format_path(path, cwd, home);
    }
    if let (Ok(canon_path), Ok(canon_cwd)) = (fs::canonicalize(path), fs::canonicalize(cwd)) {
        if canon_path.strip_prefix(&canon_cwd).is_ok() {
            return human::format_path(&canon_path, &canon_cwd, home);
        }
    }
    human::format_path(path, cwd, home)
}

fn extract_relative_created_files(result: &JsonValue, project_dir: &Path) -> Option<Vec<String>> {
    let arr = result.get("createdFiles")?.as_array()?;
    if arr.is_empty() {
        return None;
    }
    let canon_proj = fs::canonicalize(project_dir).ok();
    let mut out = Vec::with_capacity(arr.len());
    for item in arr {
        let Some(raw) = item.as_str() else { continue };
        let p = Path::new(raw);
        let rel = p
            .strip_prefix(project_dir)
            .ok()
            .or_else(|| {
                canon_proj
                    .as_ref()
                    .and_then(|cp| p.strip_prefix(cp).ok())
            })
            .map(|r| r.display().to_string())
            .unwrap_or_else(|| {
                p.file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or(raw)
                    .to_string()
            });
        out.push(rel);
    }
    if out.is_empty() {
        None
    } else {
        Some(out)
    }
}

fn format_new_output_with_skills(output: &str, skill_count: usize) -> String {
    let noun = if skill_count == 1 { "skill" } else { "skills" };
    let added = format!(
        "  + .agents/skills/ ({skill_count} Crow {noun})\n  + .claude/skills/ ({skill_count} Crow {noun})"
    );
    let next_note = format!(
        "      {skill_count} Crow agent {noun} installed in .agents/skills/ and .claude/skills/ ('crow skills update' to refresh)."
    );

    if let Some(pos) = output.find("\nNext:") {
        let before = &output[..pos];
        let after = &output[pos + 1..];
        format!("{before}\n{added}\n{after}\n{next_note}")
    } else if output.starts_with("Next:") {
        format!("{added}\n{output}\n{next_note}")
    } else {
        format!("{}\n{added}\n{next_note}", output.trim_end_matches('\n'))
    }
}

#[allow(clippy::too_many_arguments)]
fn call_daemon_rpc<Out, Err>(
    method: &str,
    mut params: JsonValue,
    json_mode: bool,
    stream_ndjson: bool,
    crow_home: &Path,
    caps: &TermCaps,
    out: &mut Out,
    err: &mut Err,
) -> Result<RpcOutcome, i32>
where
    Out: Write,
    Err: Write,
{
    let job_id = format!(
        "cli-{}-{}",
        std::process::id(),
        JOB_SEQ.fetch_add(1, Ordering::Relaxed)
    );
    if let JsonValue::Object(ref mut entries) = params {
        if !entries.iter().any(|(k, _)| k == "jobId") {
            entries.push(("jobId".into(), JsonValue::String(job_id.clone())));
        }
        if caps.verbose && !entries.iter().any(|(k, _)| k == "verbose") {
            entries.push(("verbose".into(), JsonValue::Bool(true)));
        }
    }

    let (info, mut stream) = match daemon::ensure_daemon_running_with_caps(crow_home, caps, err) {
        Ok(pair) => pair,
        Err(e) => {
            let code = emit_cli_error(&e.to_cli_error(), json_mode, caps.stderr_profile(), out, err);
            return Err(code);
        }
    };

    let mut steps = StepReporter::new(caps, err);
    if caps.verbose && !json_mode && !caps.quiet {
        let home = human::home_dir();
        let endpoint = human::format_home_path(Path::new(&info.endpoint), home.as_deref());
        steps.on_daemon_log(&format!(
            "connected crow-daemon pid={} ({}:{endpoint})",
            info.pid,
            info.transport.as_str()
        ));
    }

    let mut ndjson_last_phase: Option<String> = None;
    let mut ndjson_last_progress_at: Option<Instant> = None;
    let outcome = protocol::call_rpc_events(&mut stream, 1, 1, method, params, |ev| {
        if json_mode {
            if stream_ndjson {
                let evt = match ev {
                    RpcEvent::Progress(p) => {
                        if p.status == StepStatus::Running {
                            let same_phase = ndjson_last_phase.as_deref() == Some(p.phase.as_str());
                            let now = Instant::now();
                            if same_phase {
                                if let Some(prev) = ndjson_last_progress_at {
                                    if now.saturating_duration_since(prev)
                                        < progress::PIPED_PROGRESS_INTERVAL
                                    {
                                        return;
                                    }
                                }
                            } else {
                                ndjson_last_phase = Some(p.phase.clone());
                            }
                            ndjson_last_progress_at = Some(now);
                        } else {
                            ndjson_last_phase = None;
                            ndjson_last_progress_at = None;
                        }
                        let status_str = match p.status {
                            StepStatus::Running => "running",
                            StepStatus::Done => "done",
                            StepStatus::Failed => "failed",
                        };
                        let mut b = JsonObjectBuilder::new()
                            .str_field("event", "progress")
                            .str_field("phase", &p.phase)
                            .str_field("status", status_str)
                            .int_field("percent", i64::from(p.percent))
                            .str_field("message", &p.message);
                        if let Some(d) = p.duration_ms {
                            b = b.int_field("durationMs", d as i64);
                        }
                        if let Some(c) = p.count {
                            b = b.int_field("count", c as i64);
                        }
                        if p.sub_step {
                            b = b.bool_field("subStep", true);
                        }
                        if let Some(d) = p.done {
                            b = b.int_field("done", d as i64);
                        }
                        if let Some(t) = p.total {
                            b = b.int_field("total", t as i64);
                        }
                        if let Some(bd) = p.bytes_done {
                            b = b.int_field("bytesDone", bd as i64);
                        }
                        if let Some(bt) = p.bytes_total {
                            b = b.int_field("bytesTotal", bt as i64);
                        }
                        if let Some(item) = &p.item {
                            b = b.str_field("item", item);
                        }
                        if let Some(unit) = &p.unit {
                            b = b.str_field("unit", unit);
                        }
                        if let Some(label) = &p.label {
                            b = b.str_field("label", label);
                        }
                        b.build()
                    }
                    RpcEvent::Stdout(line) => JsonObjectBuilder::new()
                        .str_field("event", "log")
                        .str_field("stream", "stdout")
                        .str_field("message", line)
                        .build(),
                    RpcEvent::Stderr(line) => JsonObjectBuilder::new()
                        .str_field("event", "log")
                        .str_field("stream", "stderr")
                        .str_field("message", line)
                        .build(),
                    RpcEvent::DaemonLog(line) => {
                        if !caps.verbose {
                            return;
                        }
                        JsonObjectBuilder::new()
                            .str_field("event", "daemon_log")
                            .str_field("stream", "stderr")
                            .str_field("message", line)
                            .build()
                    }
                    RpcEvent::LiveEvent(payload) => payload,
                };
                let _ = writeln!(out, "{}", evt.to_json_string());
                let _ = out.flush();
            }
            return;
        }
        if caps.quiet {
            if let RpcEvent::Stderr(line) = ev {
                steps.write_stderr_line(&line);
            }
            return;
        }
        match ev {
            RpcEvent::Progress(p) => steps.on_progress(&p),
            RpcEvent::DaemonLog(line) => steps.on_daemon_log(&line),
            RpcEvent::Stdout(line) => {
                steps.clear_live();
                let _ = write_line(out, &line);
                let _ = out.flush();
            }
            RpcEvent::Stderr(line) => {
                steps.write_stderr_line(&line);
            }
            RpcEvent::LiveEvent(_) => {}
        }
    });
    steps.finish();

    match outcome {
        Ok(o) => {
            if term::is_interrupted() {
                drop(stream);
                let _ = daemon::cancel_job(&info, &job_id);
                emit_cancelled(json_mode, caps.stderr_profile(), out, err);
                return Err(EXIT_INTERRUPTED);
            }
            Ok(o)
        }
        Err(ProtocolError::Interrupted) => {
            drop(stream);
            let _ = daemon::cancel_job(&info, &job_id);
            emit_cancelled(json_mode, caps.stderr_profile(), out, err);
            Err(EXIT_INTERRUPTED)
        }
        Err(e) => {
            let cli_err = CliError::new("protocol_error", e.to_string());
            let code = emit_cli_error(&cli_err, json_mode, caps.stderr_profile(), out, err);
            Err(code)
        }
    }
}

/// Compares the project's Crow version with this crow's before a build ([`project_version`]): the
/// compiler plugin is this crow's, the libraries the project's. When they differ, the daemon says
/// how and lists what an update changes. An older project is offered the update in a terminal
/// (applied without asking under `--yes`); otherwise both directions print a warning. Returns
/// `Some(exit code)` only when the question was cancelled; any failure to check skips it (the
/// command itself then reports the problem).
fn check_project_version<Err: Write>(
    project_dir: &str,
    crow_home: &Path,
    caps: &TermCaps,
    err: &mut Err,
) -> Option<i32> {
    use crate::project_version::{Relation, Status};
    // The common case costs no daemon call: the project names this crow's version, or none.
    match project_version::read_project_version(Path::new(project_dir)) {
        Some(v) if v != CROW_VERSION => {}
        _ => return None,
    }
    let params = JsonObjectBuilder::new().str_field("projectDir", project_dir).build();
    let mut sink = std::io::sink();
    let status = match call_daemon_rpc(
        "project/version",
        params.clone(),
        true,
        false,
        crow_home,
        caps,
        &mut sink,
        err,
    ) {
        Ok(RpcOutcome::Success { result, .. }) => Status::from_json(&result)?,
        Ok(_) => return None,
        Err(EXIT_INTERRUPTED) => {
            let _ = writeln!(err, "{}", Style::new(caps.stderr_profile()).render_cancelled());
            return Some(EXIT_INTERRUPTED);
        }
        Err(_) => return None,
    };
    let st = Style::new(caps.stderr_profile());
    let warn = |err: &mut Err, status: &Status| {
        if caps.quiet {
            return;
        }
        if let Some((message, help)) = project_version::mismatch_warning(status) {
            let _ = writeln!(err, "{} {message}", st.warning("warning:"));
            let _ = writeln!(err, "  {} {help}", st.accent("= help:"));
        }
    };
    if status.relation != Relation::Older || !(caps.is_interactive() || caps.yes) {
        warn(err, &status);
        return None;
    }
    if caps.is_interactive() {
        match prompt::prompt_confirm(&project_version::update_question(&status), true, caps, err) {
            Ok(true) => {}
            Ok(false) => {
                warn(err, &status);
                return None;
            }
            Err(prompt::PromptError::Cancelled) => {
                let _ = writeln!(err, "{}", st.render_cancelled());
                return Some(EXIT_INTERRUPTED);
            }
            Err(_) => {
                warn(err, &status);
                return None;
            }
        }
    }
    match call_daemon_rpc(
        "project/update-version",
        params,
        true,
        false,
        crow_home,
        caps,
        &mut sink,
        err,
    ) {
        Ok(RpcOutcome::Success { result, .. }) => {
            let updated = Status::from_json(&result).unwrap_or(status);
            if !caps.quiet {
                let _ = writeln!(
                    err,
                    "  {} Updated {}: {}",
                    st.ok_glyph(),
                    updated.manifest_name(),
                    project_version::describe_changes(&updated.changes)
                );
            }
        }
        Ok(RpcOutcome::RpcError { message, .. }) => {
            let _ = writeln!(
                err,
                "{} couldn't update {}: {message}",
                st.warning("warning:"),
                status.manifest_name()
            );
        }
        Err(EXIT_INTERRUPTED) => return Some(EXIT_INTERRUPTED),
        Err(_) => {}
    }
    None
}

#[allow(clippy::too_many_arguments)]
fn route_to_daemon<Out, Err>(
    method: &str,
    params: JsonValue,
    json_mode: bool,
    stream_ndjson: bool,
    crow_home: &Path,
    cwd: &Path,
    caps: &TermCaps,
    out: &mut Out,
    err: &mut Err,
) -> i32
where
    Out: Write,
    Err: Write,
{
    let outcome = match call_daemon_rpc(
        method,
        params,
        json_mode,
        stream_ndjson,
        crow_home,
        caps,
        out,
        err,
    ) {
        Ok(o) => o,
        Err(code) => return code,
    };

    match outcome {
        RpcOutcome::Success {
            exit_code,
            output,
            result,
        } => {
            if json_mode {
                let normalized = error::normalize_daemon_json_result(result, exit_code);
                let _ = writeln!(out, "{}", normalized.to_json_string());
            } else if exit_code == 0 {
                render_successful_rpc_result(method, &result, output.as_deref(), cwd, caps, out, err);
            } else {
                let stopped = match method {
                    "build/test" => Some("test compilation failed"),
                    "build/preview" => Some("preview rendering failed"),
                    _ => Some("the build stopped"),
                };
                render_failed_rpc_result(&result, output.as_deref(), exit_code, stopped, cwd, caps, out, err);
            }
            exit_code
        }
        RpcOutcome::RpcError {
            code,
            message,
            data,
        } => emit_rpc_error(code, message, data.as_ref(), json_mode, cwd, caps, out, err),
    }
}

fn render_successful_rpc_result<Out: Write, Err: Write>(
    method: &str,
    result: &JsonValue,
    output: Option<&str>,
    cwd: &Path,
    caps: &TermCaps,
    out: &mut Out,
    err: &mut Err,
) {
    let home = human::home_dir();
    if matches!(method, "build/android" | "build/apk") {
        // Print any non-fatal compiler warnings to stderr (unless --quiet).
        if !caps.quiet {
            let diags = diagnostic::parse_diagnostics(result);
            if !diags.is_empty() {
                let rendered = diagnostic::render_diagnostics_from_disk(
                    &diags,
                    cwd,
                    home.as_deref(),
                    caps.stderr_profile(),
                    None,
                );
                if !rendered.is_empty() {
                    let _ = write_line(err, &rendered);
                }
            }
        }
        let primary_path = result
            .get("aabPath")
            .and_then(JsonValue::as_str)
            .or_else(|| result.get("apkPath").and_then(JsonValue::as_str));
        if let Some(artifact_path) = primary_path {
            let artifact_name = result
                .get("apkName")
                .and_then(JsonValue::as_str)
                .filter(|s| !s.is_empty())
                .map(ToOwned::to_owned)
                .unwrap_or_else(|| {
                    Path::new(artifact_path)
                        .file_name()
                        .and_then(|n| n.to_str())
                        .unwrap_or(artifact_path)
                        .to_string()
                });
            let size_bytes = result
                .get("apkSizeBytes")
                .and_then(JsonValue::as_u64)
                .or_else(|| fs::metadata(artifact_path).ok().map(|m| m.len()));
            let duration_ms = result
                .get("durationMs")
                .and_then(JsonValue::as_u64)
                .unwrap_or(0);
            let up_to_date = result
                .get("upToDate")
                .and_then(JsonValue::as_bool)
                .unwrap_or(false);
            let display_path = human::format_path(Path::new(artifact_path), cwd, home.as_deref());
            let summary = if up_to_date {
                progress::render_build_up_to_date_summary(
                    &artifact_name,
                    size_bytes,
                    duration_ms,
                    &display_path,
                    caps.stdout_profile(),
                )
            } else {
                progress::render_build_summary(
                    &artifact_name,
                    size_bytes,
                    duration_ms,
                    &display_path,
                    caps.stdout_profile(),
                )
            };
            let _ = write_line(out, &summary);
            if let Some(apks_path) = result.get("apksPath").and_then(JsonValue::as_str) {
                let apks_display = human::format_path(Path::new(apks_path), cwd, home.as_deref());
                let _ = write_line(out, &format!("  APKS: {apks_display}"));
            }
            return;
        }
    }

    if method == "build/test" {
        if let Some(report) = test_output::TestReport::from_json(result) {
            let rendered = test_output::render_test_report(
                &report,
                caps.quiet,
                caps.stdout_profile(),
            );
            let _ = write_line(out, &rendered);
            return;
        }
    }

    if method == "build/preview" {
        if let Some(report) = preview_output::PreviewReport::from_json(result) {
            let rendered = preview_output::render_preview_report(
                &report,
                caps.quiet,
                caps.stdout_profile(),
            );
            let _ = write_line(out, &rendered);
            return;
        }
    }

    if let Some(text) = output {
        if !text.is_empty() {
            let _ = write_line(out, text);
        }
    }
}

fn render_failed_rpc_result<Out: Write, Err: Write>(
    result: &JsonValue,
    output: Option<&str>,
    exit_code: i32,
    stopped_phrase: Option<&str>,
    cwd: &Path,
    caps: &TermCaps,
    out: &mut Out,
    err: &mut Err,
) {
    let home = human::home_dir();
    let diags = diagnostic::parse_diagnostics(result);
    if !diags.is_empty() {
        let rendered = diagnostic::render_diagnostics_from_disk(
            &diags,
            cwd,
            home.as_deref(),
            caps.stderr_profile(),
            stopped_phrase,
        );
        if !rendered.is_empty() {
            let _ = write_line(err, &rendered);
            return;
        }
    }

    // Test results are the command's output whether they pass or fail (as with `cargo test`),
    // so `crow test | grep` always sees the cases; the exit code carries the failure.
    if let Some(report) = test_output::TestReport::from_json(result) {
        if !report.cases.is_empty() {
            let rendered = test_output::render_test_report(
                &report,
                caps.quiet,
                caps.stdout_profile(),
            );
            let _ = write_line(out, &rendered);
            return;
        }
    }

    if let Some(report) = preview_output::PreviewReport::from_json(result) {
        if !report.previews.is_empty() {
            let rendered = preview_output::render_preview_report(
                &report,
                caps.quiet,
                caps.stdout_profile(),
            );
            let _ = write_line(out, &rendered);
            return;
        }
    }

    if let Some(cli_err) = cli_error_from_result(result, exit_code) {
        let rendered = Style::new(caps.stderr_profile()).render_error(&cli_err);
        let _ = write_line(err, &rendered);
        return;
    }

    if let Some(text) = output {
        if !text.is_empty() {
            let _ = write_line(err, text);
        }
    }
}

fn cli_error_from_result(result: &JsonValue, exit_code: i32) -> Option<CliError> {
    let err_obj = result.get("error")?.as_object()?;
    let kind = err_obj
        .iter()
        .rev()
        .find(|(k, _)| k == "kind")
        .and_then(|(_, v)| v.as_str())?;
    let message = err_obj
        .iter()
        .rev()
        .find(|(k, _)| k == "message")
        .and_then(|(_, v)| v.as_str())?;
    let mut cli_err = CliError::new(kind, message).with_exit_code(exit_code);
    if let Some(help) = err_obj
        .iter()
        .rev()
        .find(|(k, _)| k == "help")
        .and_then(|(_, v)| v.as_str())
    {
        cli_err = cli_err.with_help(help);
    }
    if let Some(docs) = err_obj
        .iter()
        .rev()
        .find(|(k, _)| k == "docs")
        .and_then(|(_, v)| v.as_str())
    {
        cli_err = cli_err.with_docs(docs);
    }
    Some(cli_err)
}

#[allow(clippy::too_many_arguments)]
fn emit_rpc_error<Out: Write, Err: Write>(
    code: i64,
    message: String,
    data: Option<&JsonValue>,
    json_mode: bool,
    cwd: &Path,
    caps: &TermCaps,
    out: &mut Out,
    err: &mut Err,
) -> i32 {
    if !json_mode {
        if let Some(d) = data {
            let diags = diagnostic::parse_diagnostics(d);
            if !diags.is_empty() {
                let home = human::home_dir();
                let rendered = diagnostic::render_diagnostics_from_disk(
                    &diags,
                    cwd,
                    home.as_deref(),
                    caps.stderr_profile(),
                    Some("the command stopped"),
                );
                if !rendered.is_empty() {
                    let _ = write_line(err, &rendered);
                    return EXIT_FAILED;
                }
            }
        }
    }
    let cli_err = CliError::from_rpc_error(code, message, data);
    if json_mode {
        if let Some(diags) = data
            .and_then(|d| d.get("diagnostics"))
            .filter(|v| v.as_array().map_or(false, |a| !a.is_empty()))
        {
            let envelope = JsonObjectBuilder::new()
                .bool_field("ok", false)
                .field("error", cli_err.to_error_object())
                .field("diagnostics", diags.clone())
                .build();
            let _ = writeln!(out, "{}", envelope.to_json_string());
            return cli_err.exit_code;
        }
    }
    emit_cli_error(&cli_err, json_mode, caps.stderr_profile(), out, err)
}

fn emit_cli_error<Out: Write, Err: Write>(
    cli_err: &CliError,
    json_mode: bool,
    profile: TermProfile,
    out: &mut Out,
    err: &mut Err,
) -> i32 {
    if cli_err.exit_code == EXIT_INTERRUPTED {
        emit_cancelled(json_mode, profile, out, err);
        return EXIT_INTERRUPTED;
    }
    if json_mode {
        let _ = writeln!(out, "{}", cli_err.to_json_envelope().to_json_string());
    } else {
        let rendered = Style::new(profile).render_error(cli_err);
        let _ = writeln!(err, "{rendered}");
    }
    cli_err.exit_code
}

fn emit_cancelled<Out: Write, Err: Write>(
    json_mode: bool,
    profile: TermProfile,
    out: &mut Out,
    err: &mut Err,
) {
    if json_mode {
        let _ = writeln!(out, "{}", CliError::interrupted().to_json_envelope().to_json_string());
    } else {
        let _ = writeln!(err, "{}", Style::new(profile).render_cancelled());
    }
}

fn write_line<W: Write>(w: &mut W, text: &str) -> std::io::Result<()> {
    w.write_all(text.as_bytes())?;
    if !text.ends_with('\n') {
        w.write_all(b"\n")?;
    }
    Ok(())
}

fn resolve_path(cwd: &Path, path: &Path) -> std::path::PathBuf {
    if path.is_absolute() {
        path.to_path_buf()
    } else if path == Path::new(".") {
        cwd.to_path_buf()
    } else {
        cwd.join(path)
    }
}

fn resolve_path_str(cwd: &Path, raw: &str) -> String {
    resolve_path(cwd, Path::new(raw))
        .to_string_lossy()
        .into_owned()
}

/// Captures the invoking shell's environment variables so the long-lived daemon expands
/// `${env:...}` references and resolves release-signing credentials using the caller's environment
/// rather than the stale environment from when the daemon started.
pub(crate) fn build_client_env_node() -> JsonValue {
    let entries: Vec<(String, JsonValue)> = std::env::vars()
        .map(|(k, v)| (k, JsonValue::String(v)))
        .collect();
    JsonValue::Object(entries)
}
