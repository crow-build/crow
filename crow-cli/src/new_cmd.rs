//! Interactive wizard, validation, and output rendering for `crow new`
//! (`docs/proposal/CLI.md` "Interactive moments").
//!
//! - Reuses `prompt.rs` primitives (`text`, `select`, `multiselect`, `confirm`) on stderr.
//! - Prompts appear ONLY when `TermCaps::is_interactive()` is true and a choice was not supplied
//!   via flags; scripts/CI/`--yes`/`--json` never see a prompt and get a usage error (exit 2)
//!   naming the missing argument/flag.
//! - Every visual block (wizard intro, summary, created tree, next steps) is a pure function over
//!   [`TermProfile`] for deterministic snapshot tests.

use std::collections::BTreeMap;
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

use crate::error::CliError;
use crate::prompt::{self, ByteInput, PromptError, SelectOption};
use crate::style::Style;
use crate::term::{TermCaps, TermProfile};

/// Kotlin hard keywords that cannot appear unescaped as package segments
/// (mirrors `ProjectScaffolder.KOTLIN_HARD_KEYWORDS`).
const KOTLIN_HARD_KEYWORDS: &[&str] = &[
    "as",
    "break",
    "class",
    "continue",
    "do",
    "else",
    "false",
    "for",
    "fun",
    "if",
    "in",
    "interface",
    "is",
    "null",
    "object",
    "package",
    "return",
    "super",
    "this",
    "throw",
    "true",
    "try",
    "typealias",
    "typeof",
    "val",
    "var",
    "when",
    "while",
];

/// Default interactive placeholder/answer for the project name prompt.
pub const DEFAULT_PROJECT_NAME: &str = "my-app";

/// Parsed `crow new` inputs preserving whether each optional choice was explicitly supplied via a
/// CLI flag (`Some`) or omitted (`None`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NewArgs {
    pub name: Option<String>,
    pub design_system: Option<String>,
    pub routes: Option<bool>,
    pub inject: Option<bool>,
    pub toml: bool,
    pub gradle: bool,
    pub skills: Option<bool>,
    pub dir: Option<String>,
    pub package: Option<String>,
    pub json: bool,
}

/// Fully resolved `crow new` configuration ready to send to `build/new`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ResolvedNew {
    pub name: String,
    /// Final resolved Kotlin/Android package name (always populated for summary display).
    pub package: String,
    /// Explicit package to pass in `build/new` RPC params (`None` when omitted non-interactively
    /// and derived safely so wire payloads stay minimal).
    pub rpc_package: Option<String>,
    pub design_system: String,
    pub routes: bool,
    pub inject: bool,
    pub toml: bool,
    pub gradle: bool,
    pub install_skills: bool,
    pub dir: Option<String>,
    /// True when at least one interactive wizard prompt was shown to the user.
    pub prompted: bool,
}

/// Returns whether `segment` is a Kotlin hard keyword.
pub fn is_kotlin_hard_keyword(segment: &str) -> bool {
    KOTLIN_HARD_KEYWORDS.contains(&segment)
}

/// Sanitizes a valid project name into a lowercase alphanumeric package tail segment
/// (mirrors `ProjectScaffolder.scaffold`).
pub fn sanitize_package_segment(name: &str) -> String {
    name.chars()
        .filter(char::is_ascii_alphanumeric)
        .map(|c| c.to_ascii_lowercase())
        .collect()
}

/// Derives the default package name `com.example.<segment>` from a project name.
pub fn derive_package(name: &str) -> String {
    format!("com.example.{}", sanitize_package_segment(name))
}

/// Derives a safe default package suggestion for the interactive prompt: if the raw derived tail
/// segment is a Kotlin hard keyword (e.g. `object`), appends `app` (`com.example.objectapp`).
pub fn suggest_interactive_package(name: &str) -> String {
    let seg = sanitize_package_segment(name);
    if is_kotlin_hard_keyword(&seg) {
        format!("com.example.{seg}app")
    } else {
        format!("com.example.{seg}")
    }
}

/// Validates project name syntax (`^[A-Za-z][A-Za-z0-9_-]*$`).
pub fn validate_project_name(name: &str) -> Result<(), String> {
    let trimmed = name.trim();
    if trimmed.is_empty() {
        return Err("Project name cannot be empty.".into());
    }
    let mut chars = trimmed.chars();
    let first = chars.next().unwrap();
    let valid = first.is_ascii_alphabetic()
        && chars.all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_');
    if !valid {
        return Err(format!(
            "Invalid project name '{trimmed}'. Use letters, digits, '-' or '_', starting with a letter."
        ));
    }
    Ok(())
}

/// Validates Kotlin/Android package name syntax (`^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$`) and
/// rejects Kotlin hard keyword segments.
pub fn validate_package_name(pkg: &str) -> Result<(), String> {
    let trimmed = pkg.trim();
    let segments: Vec<&str> = trimmed.split('.').collect();
    let valid_segments = segments.len() >= 2
        && segments.iter().all(|seg| {
            let mut cs = seg.chars();
            match cs.next() {
                Some(first) if first.is_ascii_lowercase() => {
                    cs.all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '_')
                }
                _ => false,
            }
        });
    if !valid_segments {
        return Err(format!(
            "Invalid package name '{trimmed}'. Use lowercase dot-separated segments (e.g. com.example.myapp)."
        ));
    }
    if let Some(kw) = segments.iter().find(|s| is_kotlin_hard_keyword(s)) {
        return Err(format!(
            "Invalid package name '{trimmed}': segment '{kw}' is a Kotlin keyword."
        ));
    }
    Ok(())
}

/// Resolves the parent directory where `<name>` will be created.
pub fn resolve_parent_dir(cwd: &Path, dir: Option<&str>) -> PathBuf {
    match dir.map(str::trim).filter(|s| !s.is_empty()) {
        Some(raw) => {
            let p = Path::new(raw);
            if p.is_absolute() {
                p.to_path_buf()
            } else {
                cwd.join(p)
            }
        }
        None => cwd.to_path_buf(),
    }
}

/// Resolves the final project directory `<parent>/<name>`.
pub fn resolve_target_dir(cwd: &Path, dir: Option<&str>, name: &str) -> PathBuf {
    resolve_parent_dir(cwd, dir).join(name)
}

/// Checks that `target` does not already exist as a non-empty directory or non-directory file.
pub fn check_target_available(target: &Path) -> Result<(), String> {
    if !target.exists() {
        return Ok(());
    }
    if !target.is_dir() {
        return Err(format!(
            "Target path already exists and is not a directory: {}",
            target.display()
        ));
    }
    match fs::read_dir(target) {
        Ok(mut rd) => {
            if rd.next().is_some() {
                Err(format!(
                    "Target directory already exists and is not empty: {}",
                    target.display()
                ))
            } else {
                Ok(())
            }
        }
        Err(e) => Err(format!(
            "Cannot inspect target directory {}: {e}",
            target.display()
        )),
    }
}

/// Returns `true` if any wizard question was not pre-answered by flags.
pub fn needs_any_prompt(args: &NewArgs) -> bool {
    args.name.is_none()
        || args.package.is_none()
        || args.design_system.is_none()
        || args.routes.is_none()
        || args.inject.is_none()
        || args.skills.is_none()
}

/// Validates any arguments that were explicitly supplied on the command line before opening an
/// interactive wizard or invoking the daemon.
fn validate_prefilled(args: &NewArgs, cwd: &Path) -> Result<(), CliError> {
    if let Some(ref raw_name) = args.name {
        if let Err(msg) = validate_project_name(raw_name) {
            return Err(CliError::usage(msg)
                .with_help("Pass a valid project name, e.g. 'crow new coffee-journal'."));
        }
        let target = resolve_target_dir(cwd, args.dir.as_deref(), raw_name.trim());
        if let Err(msg) = check_target_available(&target) {
            return Err(CliError::new("target_exists", msg)
                .with_help("Choose a different project name or pass --dir <path>."));
        }
    }
    if let Some(ref raw_pkg) = args.package {
        if let Err(msg) = validate_package_name(raw_pkg) {
            return Err(CliError::usage(msg).with_help(
                "Pass a valid --package with lowercase dot-separated segments (e.g. --package com.example.myapp).",
            ));
        }
    }
    Ok(())
}

/// Pure non-interactive resolution (used when piped, in CI, `--yes`, `--json`, `TERM=dumb`, or
/// when every wizard question is already answered via flags).
pub fn resolve_non_interactive(args: &NewArgs, cwd: &Path) -> Result<ResolvedNew, CliError> {
    let name = match args
        .name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(n) => n.to_string(),
        None => {
            return Err(CliError::usage("Missing project name <name> for 'crow new'").with_help(
                "Pass a project name, e.g. 'crow new my-app' (or 'crow new my-app --yes' to accept all defaults).",
            ));
        }
    };
    validate_prefilled(args, cwd)?;

    let (package, rpc_package) = match args
        .package
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(explicit) => (explicit.to_string(), Some(explicit.to_string())),
        None => {
            let derived = derive_package(&name);
            let seg = sanitize_package_segment(&name);
            if is_kotlin_hard_keyword(&seg) {
                return Err(CliError::usage(format!(
                    "Derived package '{derived}' contains Kotlin keyword '{seg}'"
                ))
                .with_help(format!(
                    "Pass an explicit package with --package (e.g. --package com.example.{seg}app)."
                )));
            }
            (derived, None)
        }
    };

    Ok(ResolvedNew {
        name,
        package,
        rpc_package,
        design_system: args.design_system.clone().unwrap_or_else(|| "none".into()),
        routes: args.routes.unwrap_or(false),
        inject: args.inject.unwrap_or(false),
        toml: args.toml,
        gradle: args.gradle,
        install_skills: args.skills.unwrap_or(true),
        dir: args.dir.clone(),
        prompted: false,
    })
}

enum WizardPrompter<'a> {
    Live(&'a TermCaps),
    Scripted(&'a mut dyn ByteInput, TermProfile),
}

impl WizardPrompter<'_> {
    fn profile(&self) -> TermProfile {
        match self {
            WizardPrompter::Live(caps) => caps.stderr_profile(),
            WizardPrompter::Scripted(_, p) => *p,
        }
    }

    fn text(
        &mut self,
        title: &str,
        default: Option<&str>,
        placeholder: Option<&str>,
        validate: Option<&dyn Fn(&str) -> Result<(), String>>,
        err: &mut dyn Write,
    ) -> Result<String, PromptError> {
        match self {
            WizardPrompter::Live(caps) => {
                prompt::prompt_text(title, default, placeholder, validate, caps, err)
            }
            WizardPrompter::Scripted(input, profile) => prompt::run_text_with_input(
                title,
                default,
                placeholder,
                validate,
                *input,
                err,
                *profile,
                false,
            ),
        }
    }

    fn select(
        &mut self,
        title: &str,
        options: &[SelectOption],
        initial: usize,
        err: &mut dyn Write,
    ) -> Result<usize, PromptError> {
        match self {
            WizardPrompter::Live(caps) => prompt::prompt_select(title, options, initial, caps, err),
            WizardPrompter::Scripted(input, profile) => {
                prompt::run_select_with_input(title, options, initial, *input, err, *profile, false)
            }
        }
    }

    fn multiselect(
        &mut self,
        title: &str,
        options: &[SelectOption],
        initial: &[bool],
        err: &mut dyn Write,
    ) -> Result<Vec<usize>, PromptError> {
        match self {
            WizardPrompter::Live(caps) => {
                prompt::prompt_multiselect(title, options, initial, caps, err)
            }
            WizardPrompter::Scripted(input, profile) => prompt::run_multiselect_with_input(
                title, options, initial, *input, err, *profile, false,
            ),
        }
    }

    fn confirm(
        &mut self,
        title: &str,
        default: bool,
        err: &mut dyn Write,
    ) -> Result<bool, PromptError> {
        match self {
            WizardPrompter::Live(caps) => prompt::prompt_confirm(title, default, caps, err),
            WizardPrompter::Scripted(input, profile) => {
                prompt::run_confirm_with_input(title, default, *input, err, *profile, false)
            }
        }
    }
}

/// Resolves `crow new` arguments, running the interactive wizard on `err` when
/// `caps.is_interactive()` and any answer is missing.
pub fn resolve_interactive_or_default(
    args: &NewArgs,
    cwd: &Path,
    caps: &TermCaps,
    err: &mut dyn Write,
) -> Result<ResolvedNew, CliError> {
    if !caps.is_interactive() || !needs_any_prompt(args) {
        return resolve_non_interactive(args, cwd);
    }
    run_wizard(args, cwd, &mut WizardPrompter::Live(caps), err)
}

/// Testable wizard driver over an explicit [`ByteInput`] and [`TermProfile`] (no live TTY needed).
pub fn resolve_with_input(
    args: &NewArgs,
    cwd: &Path,
    input: &mut dyn ByteInput,
    err: &mut dyn Write,
    profile: TermProfile,
) -> Result<ResolvedNew, CliError> {
    if !needs_any_prompt(args) {
        return resolve_non_interactive(args, cwd);
    }
    run_wizard(
        args,
        cwd,
        &mut WizardPrompter::Scripted(input, profile),
        err,
    )
}

fn run_wizard(
    args: &NewArgs,
    cwd: &Path,
    prompter: &mut WizardPrompter<'_>,
    err: &mut dyn Write,
) -> Result<ResolvedNew, CliError> {
    validate_prefilled(args, cwd)?;

    let parent_dir = resolve_parent_dir(cwd, args.dir.as_deref());
    let profile = prompter.profile();
    let _ = writeln!(err, "{}", render_wizard_intro(profile));
    let _ = err.flush();

    let mut asked = 0usize;
    let spacer = |asked: &mut usize, err: &mut dyn Write| {
        if *asked > 0 {
            let _ = writeln!(err, "{}", render_rail_spacer(profile));
            let _ = err.flush();
        }
        *asked += 1;
    };

    // 1. Project name
    let name = match args
        .name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(n) => n.to_string(),
        None => {
            spacer(&mut asked, err);
            let parent_for_check = parent_dir.clone();
            let validator = move |val: &str| {
                validate_project_name(val)?;
                check_target_available(&parent_for_check.join(val.trim()))
            };
            let picked = map_prompt_err(prompter.text(
                "Project name",
                Some(DEFAULT_PROJECT_NAME),
                Some(DEFAULT_PROJECT_NAME),
                Some(&validator),
                err,
            ))?;
            picked.trim().to_string()
        }
    };

    // 2. Package name (derived default)
    let package = match args
        .package
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(p) => p.to_string(),
        None => {
            spacer(&mut asked, err);
            let default_pkg = suggest_interactive_package(&name);
            let validator = |val: &str| validate_package_name(val);
            let picked = map_prompt_err(prompter.text(
                "Package name",
                Some(&default_pkg),
                Some(&default_pkg),
                Some(&validator),
                err,
            ))?;
            picked.trim().to_string()
        }
    };

    // 3. Design system (none / Material 3 / Lens)
    let design_system = match &args.design_system {
        Some(ds) => ds.clone(),
        None => {
            spacer(&mut asked, err);
            let opts = design_system_options();
            let idx = map_prompt_err(prompter.select("Design system", &opts, 0, err))?;
            opts[idx].value.clone()
        }
    };

    // 4. Features (routes, dependency injection)
    let (routes, inject) = match (args.routes, args.inject) {
        (Some(r), Some(i)) => (r, i),
        (None, None) => {
            spacer(&mut asked, err);
            let opts = feature_options();
            let picked =
                map_prompt_err(prompter.multiselect("Features", &opts, &[false, false], err))?;
            (picked.contains(&0), picked.contains(&1))
        }
        (None, Some(i)) => {
            spacer(&mut asked, err);
            let r = map_prompt_err(prompter.confirm(
                "Include file-based routing (crow-router)?",
                false,
                err,
            ))?;
            (r, i)
        }
        (Some(r), None) => {
            spacer(&mut asked, err);
            let i = map_prompt_err(prompter.confirm(
                "Include dependency injection (crow-inject)?",
                false,
                err,
            ))?;
            (r, i)
        }
    };

    // 5. Agent skills (yes by default)
    let install_skills = match args.skills {
        Some(s) => s,
        None => {
            spacer(&mut asked, err);
            map_prompt_err(prompter.confirm("Install Crow Agent Skills?", true, err))?
        }
    };

    Ok(ResolvedNew {
        name,
        rpc_package: Some(package.clone()),
        package,
        design_system,
        routes,
        inject,
        toml: args.toml,
        gradle: args.gradle,
        install_skills,
        dir: args.dir.clone(),
        prompted: true,
    })
}

fn map_prompt_err<T>(res: Result<T, PromptError>) -> Result<T, CliError> {
    match res {
        Ok(v) => Ok(v),
        Err(PromptError::Cancelled) => Err(CliError::interrupted()),
        Err(PromptError::NonInteractive) => Err(CliError::usage(
            "Interactive terminal required for 'crow new' wizard",
        )
        .with_help("Pass <name> and flags (or --yes) when running non-interactively.")),
        Err(e) => Err(CliError::new("prompt_error", e.to_string())),
    }
}

/// Design system select options used by the wizard and snapshot tests.
pub fn design_system_options() -> Vec<SelectOption> {
    vec![
        SelectOption::new("none", "None").with_hint("core components only (default)"),
        SelectOption::new("material3", "Material 3").with_hint("crow-material3"),
        SelectOption::new("lens", "Lens").with_hint("crow-lens"),
    ]
}

/// Optional feature multiselect options used by the wizard and snapshot tests.
pub fn feature_options() -> Vec<SelectOption> {
    vec![
        SelectOption::new("routes", "File-based routing").with_hint("crow-router"),
        SelectOption::new("inject", "Dependency injection").with_hint("crow-inject"),
    ]
}

// ---------------------------------------------------------------------------
// Pure rendering functions (tested over fake TermProfile)
// ---------------------------------------------------------------------------

fn max_cols(st: &Style) -> usize {
    st.width().saturating_sub(1).max(1)
}

/// Renders the wizard opening banner on the clack rail (`┌  Create a new Crow app`).
pub fn render_wizard_intro(profile: TermProfile) -> String {
    let st = Style::new(profile);
    let top = format!(
        "{}  {}",
        st.accent(st.glyphs.rail_top),
        st.bold("Create a new Crow app")
    );
    format!(
        "{}\n{}",
        st.truncate(&top, max_cols(&st)),
        st.dim(st.glyphs.rail_bar)
    )
}

/// Renders one vertical rail connector line (`│` or `|`).
pub fn render_rail_spacer(profile: TermProfile) -> String {
    let st = Style::new(profile);
    st.dim(st.glyphs.rail_bar)
}

fn design_system_label(ds: &str) -> (&'static str, &'static str) {
    if ds.eq_ignore_ascii_case("lens") {
        ("Lens", "crow-lens")
    } else if ds.eq_ignore_ascii_case("material3") {
        ("Material 3", "crow-material3")
    } else {
        ("None", "core components only")
    }
}

fn format_features(routes: bool, inject: bool) -> &'static str {
    match (routes, inject) {
        (true, true) => "routes, inject",
        (true, false) => "routes",
        (false, true) => "inject",
        (false, false) => "none",
    }
}

/// Renders a concise summary of the chosen project options.
///
/// When `resolved.prompted` is true, closes the clack rail cleanly with `└  Summary`.
/// When false (non-interactive or all flags supplied), renders a compact single-line summary.
pub fn render_choices_summary(
    resolved: &ResolvedNew,
    display_dir: &str,
    profile: TermProfile,
) -> String {
    let st = Style::new(profile);
    let cap = max_cols(&st);
    let (ds_name, ds_mod) = design_system_label(&resolved.design_system);
    let features = format_features(resolved.routes, resolved.inject);
    let skills = if resolved.install_skills { "yes" } else { "no" };

    if resolved.prompted {
        let mut lines = Vec::with_capacity(8);
        lines.push(st.dim(st.glyphs.rail_bar));
        let head = format!("{}  {}", st.dim(st.glyphs.rail_end), st.bold("Summary"));
        lines.push(st.truncate(&head, cap));

        let proj_val = if display_dir == resolved.name || display_dir.is_empty() {
            resolved.name.clone()
        } else {
            format!("{} ({display_dir})", resolved.name)
        };
        let rows: Vec<(&str, String)> = {
            let mut r = vec![
                ("Project", proj_val),
                ("Package", resolved.package.clone()),
                ("Design", format!("{ds_name} ({ds_mod})")),
                ("Features", features.to_string()),
                ("Skills", skills.to_string()),
            ];
            if resolved.toml {
                r.push(("Manifest", "crow.toml".into()));
            }
            if resolved.gradle {
                r.push(("Gradle", "build.gradle.kts".into()));
            }
            r
        };
        for (label, val) in rows {
            let line = format!("   {}  {val}", st.dim(&format!("{label:<8}")));
            lines.push(st.truncate(&line, cap));
        }
        return lines.join("\n");
    }

    let sep = if st.utf8() { " · " } else { " | " };
    let ds_part = if ds_name == "None" {
        "no design system"
    } else {
        ds_name
    };
    let mut parts = vec![ds_part.to_string()];
    if resolved.routes || resolved.inject {
        parts.push(features.to_string());
    }
    if resolved.toml {
        parts.push("crow.toml".into());
    }
    if resolved.gradle {
        parts.push("gradle".into());
    }
    parts.push(if resolved.install_skills {
        "skills".into()
    } else {
        "no skills".into()
    });
    let line1 = format!(
        "Creating {} {}",
        st.bold(&resolved.name),
        st.dim(&format!("({})", resolved.package))
    );
    let line2 = format!("  {}", st.dim(&parts.join(sep)));
    format!("{}\n{}", st.truncate(&line1, cap), st.truncate(&line2, cap))
}

/// Tree node used to render a compact path-compressed file listing.
#[derive(Default)]
struct TreeNode {
    children: BTreeMap<String, TreeNode>,
    note: Option<String>,
    is_dir: bool,
}

impl TreeNode {
    fn insert_path(&mut self, rel_path: &str, is_dir: bool, note: Option<String>) {
        let parts: Vec<&str> = rel_path
            .split('/')
            .filter(|s| !s.is_empty() && *s != ".")
            .collect();
        if parts.is_empty() {
            return;
        }
        let mut cur = self;
        for (idx, part) in parts.iter().enumerate() {
            let last = idx + 1 == parts.len();
            let entry = cur.children.entry((*part).to_string()).or_default();
            if !last || is_dir {
                entry.is_dir = true;
            }
            if last && note.is_some() {
                entry.note = note.clone();
            }
            cur = entry;
        }
    }
}

fn render_tree_children(
    node: &TreeNode,
    prefix: &str,
    st: &Style,
    cap: usize,
    out: &mut Vec<String>,
) {
    // Directories after top-level files? Keep deterministic alphabetical order with files first or
    // pure BTreeMap alphabetical order (directories and files sorted cleanly).
    let entries: Vec<(&String, &TreeNode)> = node.children.iter().collect();
    let total = entries.len();
    let (branch_mid, branch_last, cont_mid, cont_last) = if st.utf8() {
        ("├── ", "└── ", "│   ", "    ")
    } else {
        ("|-- ", "`-- ", "|   ", "    ")
    };

    for (idx, (raw_name, child)) in entries.into_iter().enumerate() {
        let is_last = idx + 1 == total;
        let connector = if is_last { branch_last } else { branch_mid };

        // Collapse chains of single-child directories that have no note attached so deep Java/Kotlin
        // package folders stay concise (e.g. `main/kotlin/com/example/app/`).
        let mut label = raw_name.clone();
        let mut cur = child;
        while cur.is_dir && cur.note.is_none() && cur.children.len() == 1 {
            let (next_name, next_node) = cur.children.iter().next().unwrap();
            if !next_node.is_dir {
                break;
            }
            label.push('/');
            label.push_str(next_name);
            cur = next_node;
        }
        if cur.is_dir {
            label.push('/');
        }

        let styled_label = if cur.is_dir { st.accent(&label) } else { label };
        let suffix = match &cur.note {
            Some(note) => format!("  {}", st.dim(note)),
            None => String::new(),
        };
        let line = format!(
            "  {}{}{}{}",
            st.dim(prefix),
            st.dim(connector),
            styled_label,
            suffix
        );
        out.push(st.truncate(&line, cap));

        if !cur.children.is_empty() {
            let next_prefix = format!("{prefix}{}", if is_last { cont_last } else { cont_mid });
            render_tree_children(cur, &next_prefix, st, cap, out);
        }
    }
}

/// Renders the created project file tree with path-compressed package directories and optional
/// skill folder entries.
pub fn render_created_tree(
    project_name: &str,
    rel_files: &[String],
    skill_count: Option<usize>,
    profile: TermProfile,
) -> String {
    let st = Style::new(profile);
    let cap = max_cols(&st);
    let mut root = TreeNode {
        is_dir: true,
        ..TreeNode::default()
    };
    for rel in rel_files {
        let normalized = rel.replace('\\', "/");
        root.insert_path(&normalized, false, None);
    }
    if let Some(count) = skill_count {
        let noun = if count == 1 { "skill" } else { "skills" };
        let note = format!("({count} Crow {noun})");
        root.insert_path(".agents/skills", true, Some(note.clone()));
        root.insert_path(".claude/skills", true, Some(note));
    }

    let mut lines = Vec::new();
    let header = format!("  {}", st.bold(&format!("{project_name}/")));
    lines.push(st.truncate(&header, cap));
    render_tree_children(&root, "", &st, cap, &mut lines);
    lines.join("\n")
}

/// Shell-quotes a path only when it contains whitespace or shell metacharacters.
fn format_cd_target(display_dir: &str) -> String {
    let needs_quote = display_dir.is_empty()
        || display_dir.chars().any(|c| {
            c.is_whitespace() || matches!(c, '\'' | '"' | '$' | '`' | '\\' | '&' | ';' | '(' | ')')
        });
    if needs_quote {
        let escaped = display_dir.replace('\'', "'\\''");
        format!("'{escaped}'")
    } else {
        display_dir.to_string()
    }
}

/// Renders the `Next steps:` block (`cd <dir>`, `crow dev`, `crow test`, plus skills refresh note).
pub fn render_next_steps(
    display_dir: &str,
    skill_count: Option<usize>,
    profile: TermProfile,
) -> String {
    render_next_steps_inner(display_dir, skill_count, false, profile)
}

fn render_next_steps_inner(
    display_dir: &str,
    skill_count: Option<usize>,
    gradle: bool,
    profile: TermProfile,
) -> String {
    let st = Style::new(profile);
    let cap = max_cols(&st);
    let cd_target = format_cd_target(display_dir);
    let mut lines = vec![
        st.heading("Next steps:"),
        st.truncate(&format!("  {}", st.accent(&format!("cd {cd_target}"))), cap),
        st.truncate(&format!("  {}", st.accent("crow dev")), cap),
        st.truncate(&format!("  {}", st.accent("crow test")), cap),
    ];
    if gradle {
        lines.push(st.truncate(
            &format!(
                "  {}  {}",
                st.accent("gradle assembleDebug"),
                st.dim("(or open in Android Studio)")
            ),
            cap,
        ));
    }
    if let Some(count) = skill_count {
        let noun = if count == 1 { "skill" } else { "skills" };
        let note = format!(
            "  {count} Crow agent {noun} installed in .agents/skills/ and .claude/skills/ ('crow skills update' to refresh)."
        );
        lines.push(st.dim(&note));
    }
    lines.join("\n")
}

/// Renders the complete stdout block for `crow new`: created tree followed by next steps.
pub fn render_new_complete(
    project_name: &str,
    display_dir: &str,
    rel_files: &[String],
    skill_count: Option<usize>,
    profile: TermProfile,
) -> String {
    let gradle = rel_files.iter().any(|f| f == "build.gradle.kts");
    let tree = render_created_tree(project_name, rel_files, skill_count, profile);
    let next = render_next_steps_inner(display_dir, skill_count, gradle, profile);
    format!("{tree}\n\n{next}")
}

/// Renders the concise single-line final result used under `-q/--quiet`.
pub fn render_quiet_summary(project_name: &str, display_dir: &str, profile: TermProfile) -> String {
    let st = Style::new(profile);
    let cap = max_cols(&st);
    let line = format!(
        "  {} {} {project_name} {}",
        st.ok_glyph(),
        st.bold("Created"),
        st.dim(&format!("in {display_dir}"))
    );
    st.truncate(&line, cap)
}
