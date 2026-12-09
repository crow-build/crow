//! Bundled Crow Agent Skills discovery and project management (`crow skills list|add|update`,
//! plus default skill installation during `crow new`).
//!
//! Pure Rust stdlib only — plain file copies, zero daemon dependency.

use std::collections::{BTreeMap, BTreeSet};
use std::env;
use std::fmt;
use std::fs;
use std::io::{self, Write};
use std::path::{Path, PathBuf};

use crate::cli::CROW_VERSION;
use crate::json::{JsonObjectBuilder, JsonValue};

/// Relative project folders where Crow installs skills.
/// - `.agents/skills` is read by Codex, Cursor, Gemini CLI, Antigravity, and OpenCode.
/// - `.claude/skills` is read by Claude Code.
pub const SKILL_TARGET_DIRS: [&str; 2] = [".agents/skills", ".claude/skills"];

/// Parsed YAML frontmatter fields relevant to Crow skill management.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SkillMeta {
    pub name: Option<String>,
    pub description: Option<String>,
    pub framework: Option<String>,
    pub version: Option<String>,
    pub internal: bool,
}

impl SkillMeta {
    /// Returns `true` when `metadata.framework` is `"crow"`.
    pub fn is_crow(&self) -> bool {
        self.framework.as_deref() == Some("crow")
    }
}

/// A public Crow skill available in the bundled skills directory.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BundledSkill {
    pub name: String,
    pub version: String,
    pub description: String,
    pub path: PathBuf,
}

/// Errors encountered while discovering or managing Crow skills.
#[derive(Debug)]
pub enum SkillsError {
    BundledNotFound(String),
    UnknownSkills {
        unknown: Vec<String>,
        valid: Vec<String>,
    },
    Io(String),
}

impl fmt::Display for SkillsError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            SkillsError::BundledNotFound(msg) => write!(f, "{msg}"),
            SkillsError::UnknownSkills { unknown, valid } => {
                let label = if unknown.len() == 1 {
                    "Unknown skill"
                } else {
                    "Unknown skills"
                };
                write!(
                    f,
                    "{label}: {}. Valid skills: {}",
                    unknown.join(", "),
                    valid.join(", ")
                )
            }
            SkillsError::Io(msg) => write!(f, "{msg}"),
        }
    }
}

impl std::error::Error for SkillsError {}

/// Parses YAML frontmatter from a `SKILL.md` file.
///
/// Returns `None` if the file does not start with a valid `---` frontmatter block.
pub fn parse_skill_frontmatter(text: &str) -> Option<SkillMeta> {
    let lines: Vec<&str> = text.lines().map(|l| l.trim_end_matches('\r')).collect();
    if lines.first().map(|l| l.trim()) != Some("---") {
        return None;
    }

    let end_idx = lines
        .iter()
        .enumerate()
        .skip(1)
        .find(|(_, l)| matches!(l.trim(), "---" | "..."))
        .map(|(i, _)| i)?;

    let fm = &lines[1..end_idx];
    let mut meta = SkillMeta::default();
    let mut in_metadata = false;
    let mut i = 0;

    while i < fm.len() {
        let line = fm[i];
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            i += 1;
            continue;
        }

        let is_indented = line.starts_with(' ') || line.starts_with('\t');
        if is_indented {
            if in_metadata {
                if let Some((k, raw_v)) = split_yaml_kv(trimmed) {
                    let val = unquote_yaml_scalar(raw_v);
                    match k {
                        "framework" => meta.framework = Some(val),
                        "version" => meta.version = Some(val),
                        "internal" => meta.internal = val.eq_ignore_ascii_case("true"),
                        _ => {}
                    }
                }
            }
            i += 1;
            continue;
        }

        in_metadata = false;
        let Some((key, raw_val)) = split_yaml_kv(line) else {
            i += 1;
            continue;
        };

        if key == "metadata" && strip_inline_comment(raw_val).is_empty() {
            in_metadata = true;
            i += 1;
            continue;
        }

        let indicator = strip_inline_comment(raw_val);
        if matches!(indicator, ">-" | ">" | "|-" | "|") {
            let folded = indicator.starts_with('>');
            let mut block_lines = Vec::new();
            i += 1;
            while i < fm.len() {
                let next = fm[i];
                if next.starts_with(' ') || next.starts_with('\t') || next.trim().is_empty() {
                    block_lines.push(next.trim());
                    i += 1;
                } else {
                    break;
                }
            }
            let joined = if folded {
                block_lines
                    .into_iter()
                    .filter(|s| !s.is_empty())
                    .collect::<Vec<_>>()
                    .join(" ")
            } else {
                block_lines.join("\n").trim().to_string()
            };
            match key {
                "name" => meta.name = Some(joined),
                "description" => meta.description = Some(joined),
                _ => {}
            }
        } else {
            let val = unquote_yaml_scalar(raw_val);
            match key {
                "name" => meta.name = Some(val),
                "description" => meta.description = Some(val),
                _ => {}
            }
            i += 1;
        }
    }

    Some(meta)
}

fn split_yaml_kv(line: &str) -> Option<(&str, &str)> {
    let idx = line.find(':')?;
    let key = line[..idx].trim();
    if key.is_empty() {
        return None;
    }
    Some((key, line[idx + 1..].trim()))
}

fn strip_inline_comment(raw: &str) -> &str {
    let mut in_single = false;
    let mut in_double = false;
    let bytes = raw.as_bytes();
    for (i, &b) in bytes.iter().enumerate() {
        match b {
            b'\'' if !in_double => in_single = !in_single,
            b'"' if !in_single => in_double = !in_double,
            b'#' if !in_single && !in_double => {
                if i == 0 || bytes[i - 1].is_ascii_whitespace() {
                    return raw[..i].trim();
                }
            }
            _ => {}
        }
    }
    raw.trim()
}

fn unquote_yaml_scalar(raw: &str) -> String {
    let cleaned = strip_inline_comment(raw);
    if cleaned.len() >= 2
        && ((cleaned.starts_with('"') && cleaned.ends_with('"'))
            || (cleaned.starts_with('\'') && cleaned.ends_with('\'')))
    {
        cleaned[1..cleaned.len() - 1].to_string()
    } else {
        cleaned.to_string()
    }
}

/// Produces a concise single-line summary from a skill description.
pub fn one_line_summary(desc: &str, max_chars: usize) -> String {
    let normalized = desc.split_whitespace().collect::<Vec<_>>().join(" ");
    if normalized.chars().count() <= max_chars {
        return normalized;
    }
    if let Some(colon_byte) = normalized.find(':') {
        let prefix = normalized[..colon_byte].trim();
        let prefix_len = prefix.chars().count();
        if (15..=max_chars).contains(&prefix_len) {
            return prefix.to_string();
        }
    }
    let limit = max_chars.saturating_sub(3);
    let mut cut_byte = normalized.len();
    for (count, (idx, _)) in normalized.char_indices().enumerate() {
        if count == limit {
            cut_byte = idx;
            break;
        }
    }
    let slice = &normalized[..cut_byte];
    let trimmed = slice
        .rfind(' ')
        .filter(|&sp| sp > 0)
        .map_or(slice, |sp| &slice[..sp])
        .trim_end_matches(|c: char| matches!(c, ',' | ':' | ';' | '(' | '-'));
    format!("{trimmed}...")
}

/// Discovers the bundled public Crow skills directory using no environment-variable overrides:
/// 1. `<exe>/../skills` (sibling directory of the installed binary)
/// 2. `<crow_home>/skills`
/// 3. Dev builds: walk up from canonical `<exe>` looking for `.agents/skills`
pub fn find_bundled_skills(crow_home: &Path) -> Option<PathBuf> {
    let exe = env::current_exe().ok();
    find_bundled_skills_with_exe(crow_home, exe.as_deref())
}

/// Testable variant of [`find_bundled_skills`] taking an explicit executable path.
pub fn find_bundled_skills_with_exe(crow_home: &Path, exe: Option<&Path>) -> Option<PathBuf> {
    let canonical_exe = exe.map(|p| fs::canonicalize(p).unwrap_or_else(|_| p.to_path_buf()));

    // 1. Sibling `<exe>/../skills` (release archive layout or custom install prefix).
    if let Some(ref exe_path) = canonical_exe {
        if let Some(prefix_dir) = exe_path.parent().and_then(Path::parent) {
            let sibling_skills = prefix_dir.join("skills");
            if has_public_crow_skills(&sibling_skills) {
                return Some(sibling_skills);
            }
        }
    }

    // 2. `$CROW_HOME/skills`.
    let home_skills = crow_home.join("skills");
    if has_public_crow_skills(&home_skills) {
        return Some(home_skills);
    }

    // 3. Dev builds: walk up from canonical executable looking for `.agents/skills`.
    if let Some(ref exe_path) = canonical_exe {
        let mut cursor = exe_path.parent();
        while let Some(dir) = cursor {
            let repo_skills = dir.join(".agents").join("skills");
            if has_public_crow_skills(&repo_skills) {
                return Some(repo_skills);
            }
            cursor = dir.parent();
        }
    }

    None
}

fn has_public_crow_skills(dir: &Path) -> bool {
    load_public_skills(dir).map_or(false, |skills| !skills.is_empty())
}

/// Loads all public Crow skills (`metadata.framework: crow` and not `metadata.internal: true`)
/// from `skills_dir`, sorted by directory name.
pub fn load_public_skills(skills_dir: &Path) -> io::Result<Vec<BundledSkill>> {
    let entries = fs::read_dir(skills_dir)?;
    let mut skills = Vec::new();
    for entry in entries.flatten() {
        let path = entry.path();
        if !path.is_dir() {
            continue;
        }
        let skill_md = path.join("SKILL.md");
        if !skill_md.is_file() {
            continue;
        }
        let Ok(raw) = fs::read_to_string(&skill_md) else {
            continue;
        };
        let Some(meta) = parse_skill_frontmatter(&raw) else {
            continue;
        };
        if !meta.is_crow() || meta.internal {
            continue;
        }
        let Some(name) = path
            .file_name()
            .and_then(|n| n.to_str())
            .map(str::to_string)
        else {
            continue;
        };
        let version = meta
            .version
            .filter(|v| !v.is_empty())
            .unwrap_or_else(|| CROW_VERSION.to_string());
        let description = meta.description.unwrap_or_default();
        skills.push(BundledSkill {
            name,
            version,
            description,
            path,
        });
    }
    skills.sort_by(|a, b| a.name.cmp(&b.name));
    Ok(skills)
}

/// Resolves the project root by walking up from `start_dir` for the nearest `crow.jsonc` or
/// `crow.toml`, falling back to `start_dir` if none is found.
pub fn find_project_root(start_dir: &Path) -> PathBuf {
    let mut cursor = Some(start_dir);
    while let Some(dir) = cursor {
        if dir.join("crow.jsonc").is_file() || dir.join("crow.toml").is_file() {
            return dir.to_path_buf();
        }
        cursor = dir.parent();
    }
    start_dir.to_path_buf()
}

/// Resolves the target project directory for `crow skills`: explicit `--project` if provided,
/// otherwise [`find_project_root`].
pub fn resolve_skills_project_dir(cwd: &Path, explicit_project: Option<&str>) -> PathBuf {
    match explicit_project {
        Some(raw) => {
            let p = Path::new(raw);
            if p.is_absolute() {
                p.to_path_buf()
            } else if p == Path::new(".") {
                cwd.to_path_buf()
            } else {
                cwd.join(p)
            }
        }
        None => find_project_root(cwd),
    }
}

fn load_bundled_or_err(
    crow_home: &Path,
    exe: Option<&Path>,
) -> Result<(PathBuf, Vec<BundledSkill>), SkillsError> {
    let dir = find_bundled_skills_with_exe(crow_home, exe).ok_or_else(|| {
        SkillsError::BundledNotFound(format!(
            "Could not locate bundled Crow skills next to the crow binary or in {}/skills. Reinstall Crow to restore bundled skills.",
            crow_home.display()
        ))
    })?;
    let skills = load_public_skills(&dir).map_err(|e| {
        SkillsError::Io(format!(
            "Failed to read bundled skills from {}: {e}",
            dir.display()
        ))
    })?;
    if skills.is_empty() {
        return Err(SkillsError::BundledNotFound(format!(
            "No public Crow skills found in {}",
            dir.display()
        )));
    }
    Ok((dir, skills))
}

fn read_installed_meta(skill_dir: &Path) -> Option<SkillMeta> {
    let raw = fs::read_to_string(skill_dir.join("SKILL.md")).ok()?;
    parse_skill_frontmatter(&raw)
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct SkillInstallState {
    installed: bool,
    installed_version: Option<String>,
    outdated: bool,
    status_label: String,
}

fn inspect_install_state(project_dir: &Path, skill: &BundledSkill) -> SkillInstallState {
    let agents_root = project_dir.join(SKILL_TARGET_DIRS[0]);
    let claude_root = project_dir.join(SKILL_TARGET_DIRS[1]);
    let same_target = same_existing_dir(&agents_root, &claude_root);

    let agents_meta = read_installed_meta(&agents_root.join(&skill.name));
    let claude_meta = if same_target {
        None
    } else {
        read_installed_meta(&claude_root.join(&skill.name))
    };

    let fmt_ver = |m: &SkillMeta| -> String {
        m.version
            .as_deref()
            .filter(|v| !v.is_empty())
            .unwrap_or("unknown")
            .to_string()
    };

    if same_target {
        return match agents_meta {
            None => SkillInstallState {
                installed: false,
                installed_version: None,
                outdated: false,
                status_label: "not installed".into(),
            },
            Some(m) => {
                let ver = fmt_ver(&m);
                let outdated = ver != skill.version;
                let status_label = if outdated {
                    format!("outdated ({ver} -> {})", skill.version)
                } else {
                    format!("installed ({ver})")
                };
                SkillInstallState {
                    installed: true,
                    installed_version: Some(ver),
                    outdated,
                    status_label,
                }
            }
        };
    }

    match (agents_meta, claude_meta) {
        (None, None) => SkillInstallState {
            installed: false,
            installed_version: None,
            outdated: false,
            status_label: "not installed".into(),
        },
        (Some(a), Some(c)) => {
            let va = fmt_ver(&a);
            let vc = fmt_ver(&c);
            if va == vc {
                let outdated = va != skill.version;
                let status_label = if outdated {
                    format!("outdated ({va} -> {})", skill.version)
                } else {
                    format!("installed ({va})")
                };
                SkillInstallState {
                    installed: true,
                    installed_version: Some(va),
                    outdated,
                    status_label,
                }
            } else {
                SkillInstallState {
                    installed: true,
                    installed_version: Some(format!("{va} / {vc}")),
                    outdated: true,
                    status_label: format!(
                        "outdated (.agents: {va}, .claude: {vc} -> {})",
                        skill.version
                    ),
                }
            }
        }
        (Some(a), None) => {
            let va = fmt_ver(&a);
            let outdated = va != skill.version;
            let status_label = if outdated {
                format!("outdated ({va} -> {}, .agents only)", skill.version)
            } else {
                format!("installed ({va}, .agents only)")
            };
            SkillInstallState {
                installed: true,
                installed_version: Some(va),
                outdated,
                status_label,
            }
        }
        (None, Some(c)) => {
            let vc = fmt_ver(&c);
            let outdated = vc != skill.version;
            let status_label = if outdated {
                format!("outdated ({vc} -> {}, .claude only)", skill.version)
            } else {
                format!("installed ({vc}, .claude only)")
            };
            SkillInstallState {
                installed: true,
                installed_version: Some(vc),
                outdated,
                status_label,
            }
        }
    }
}

/// Runs `crow skills list`.
pub fn cmd_list<Out: Write>(
    crow_home: &Path,
    project_dir: &Path,
    json_mode: bool,
    exe: Option<&Path>,
    out: &mut Out,
) -> Result<(), SkillsError> {
    let (bundled_dir, skills) = load_bundled_or_err(crow_home, exe)?;
    let rows: Vec<(&BundledSkill, SkillInstallState)> = skills
        .iter()
        .map(|s| (s, inspect_install_state(project_dir, s)))
        .collect();

    if json_mode {
        let items: Vec<JsonValue> = rows
            .iter()
            .map(|(skill, state)| {
                JsonObjectBuilder::new()
                    .str_field("name", &skill.name)
                    .str_field("bundledVersion", &skill.version)
                    .str_field("description", one_line_summary(&skill.description, 80))
                    .bool_field("installed", state.installed)
                    .opt_str_field("installedVersion", state.installed_version.as_deref())
                    .bool_field("outdated", state.outdated)
                    .build()
            })
            .collect();
        let payload = JsonObjectBuilder::new()
            .bool_field("ok", true)
            .str_field("projectDir", project_dir.to_string_lossy())
            .str_field("bundledDir", bundled_dir.to_string_lossy())
            .field("skills", JsonValue::Array(items))
            .build();
        let _ = writeln!(out, "{}", payload.to_json_string());
        return Ok(());
    }

    let name_w = rows.iter().map(|(s, _)| s.name.len()).max().unwrap_or(0);
    let ver_w = rows.iter().map(|(s, _)| s.version.len()).max().unwrap_or(0);
    let status_w = rows
        .iter()
        .map(|(_, st)| st.status_label.len())
        .max()
        .unwrap_or(0);

    let _ = writeln!(out, "Crow skills (project {}):", project_dir.display());
    for (skill, state) in &rows {
        let summary = one_line_summary(&skill.description, 72);
        let _ = writeln!(
            out,
            "  {:<name_w$}  {:<ver_w$}  {:<status_w$}  {}",
            skill.name, skill.version, state.status_label, summary
        );
    }
    if rows.iter().any(|(_, st)| st.outdated) {
        let _ = writeln!(out, "\nRun 'crow skills update' to update outdated skills.");
    }
    Ok(())
}

/// Runs `crow skills add [name...]`.
pub fn cmd_add<Out: Write>(
    crow_home: &Path,
    project_dir: &Path,
    names: &[String],
    json_mode: bool,
    exe: Option<&Path>,
    out: &mut Out,
) -> Result<(), SkillsError> {
    let (_bundled_dir, bundled) = load_bundled_or_err(crow_home, exe)?;
    let selected = select_skills(&bundled, names)?;
    copy_skills_to_project(project_dir, &selected)?;

    if json_mode {
        let installed: Vec<JsonValue> = selected
            .iter()
            .map(|s| {
                JsonObjectBuilder::new()
                    .str_field("name", &s.name)
                    .str_field("version", &s.version)
                    .build()
            })
            .collect();
        let targets: Vec<JsonValue> = SKILL_TARGET_DIRS
            .iter()
            .map(|t| JsonValue::String((*t).to_string()))
            .collect();
        let payload = JsonObjectBuilder::new()
            .bool_field("ok", true)
            .str_field("projectDir", project_dir.to_string_lossy())
            .field("targets", JsonValue::Array(targets))
            .field("installed", JsonValue::Array(installed))
            .build();
        let _ = writeln!(out, "{}", payload.to_json_string());
        return Ok(());
    }

    let noun = if selected.len() == 1 {
        "skill"
    } else {
        "skills"
    };
    let _ = writeln!(
        out,
        "Installed {} Crow {noun} into {}/ and {}/:",
        selected.len(),
        SKILL_TARGET_DIRS[0],
        SKILL_TARGET_DIRS[1]
    );
    for skill in &selected {
        let _ = writeln!(out, "  + {} ({})", skill.name, skill.version);
    }
    Ok(())
}

/// Installs all public bundled skills into `project_dir` (used by `crow new`).
///
/// Returns `Ok(Some(skills))` when bundled skills were found and installed, `Ok(None)` when no
/// bundled skills directory exists (e.g. an isolated test binary), or `Err` on I/O failure.
pub fn install_all_for_new_project(
    crow_home: &Path,
    project_dir: &Path,
    exe: Option<&Path>,
) -> Result<Option<Vec<BundledSkill>>, SkillsError> {
    let Some(bundled_dir) = find_bundled_skills_with_exe(crow_home, exe) else {
        return Ok(None);
    };
    let skills = load_public_skills(&bundled_dir).map_err(|e| {
        SkillsError::Io(format!(
            "Failed to read bundled skills from {}: {e}",
            bundled_dir.display()
        ))
    })?;
    if skills.is_empty() {
        return Ok(None);
    }
    let refs: Vec<&BundledSkill> = skills.iter().collect();
    copy_skills_to_project(project_dir, &refs)?;
    Ok(Some(skills))
}

fn select_skills<'a>(
    bundled: &'a [BundledSkill],
    requested: &[String],
) -> Result<Vec<&'a BundledSkill>, SkillsError> {
    if requested.is_empty() {
        return Ok(bundled.iter().collect());
    }
    let mut unknown = Vec::new();
    let mut seen = BTreeSet::new();
    let mut selected = Vec::new();
    for name in requested {
        if let Some(skill) = bundled.iter().find(|s| s.name == *name) {
            if seen.insert(skill.name.clone()) {
                selected.push(skill);
            }
        } else {
            unknown.push(name.clone());
        }
    }
    if !unknown.is_empty() {
        let valid = bundled.iter().map(|s| s.name.clone()).collect();
        return Err(SkillsError::UnknownSkills { unknown, valid });
    }
    Ok(selected)
}

fn copy_skills_to_project(project_dir: &Path, skills: &[&BundledSkill]) -> Result<(), SkillsError> {
    let agents_root = project_dir.join(SKILL_TARGET_DIRS[0]);
    let claude_root = project_dir.join(SKILL_TARGET_DIRS[1]);
    let skip_claude = same_existing_dir(&agents_root, &claude_root);

    for skill in skills {
        let dst_agents = agents_root.join(&skill.name);
        copy_dir_replace(&skill.path, &dst_agents)?;
        if !skip_claude {
            let dst_claude = claude_root.join(&skill.name);
            copy_dir_replace(&skill.path, &dst_claude)?;
        }
    }
    Ok(())
}

#[derive(Debug, Clone)]
struct UpdateRecord {
    from: String,
    to: String,
    changed: bool,
}

/// Runs `crow skills update`.
pub fn cmd_update<Out: Write>(
    crow_home: &Path,
    project_dir: &Path,
    json_mode: bool,
    exe: Option<&Path>,
    out: &mut Out,
) -> Result<(), SkillsError> {
    let (_bundled_dir, bundled) = load_bundled_or_err(crow_home, exe)?;
    let bundled_map: BTreeMap<&str, &BundledSkill> =
        bundled.iter().map(|s| (s.name.as_str(), s)).collect();

    let agents_root = project_dir.join(SKILL_TARGET_DIRS[0]);
    let claude_root = project_dir.join(SKILL_TARGET_DIRS[1]);
    let mut target_roots = vec![agents_root.clone()];
    if !same_existing_dir(&agents_root, &claude_root) {
        target_roots.push(claude_root);
    }

    let mut records: BTreeMap<String, UpdateRecord> = BTreeMap::new();

    for root in &target_roots {
        let Ok(entries) = fs::read_dir(root) else {
            continue;
        };
        let mut dirs: Vec<PathBuf> = entries
            .flatten()
            .map(|e| e.path())
            .filter(|p| p.is_dir())
            .collect();
        dirs.sort();

        for skill_dir in dirs {
            let Some(name) = skill_dir
                .file_name()
                .and_then(|n| n.to_str())
                .map(str::to_string)
            else {
                continue;
            };
            let Some(installed_meta) = read_installed_meta(&skill_dir) else {
                // Non-Crow or malformed skill: never touch.
                continue;
            };
            if !installed_meta.is_crow() {
                // Never touch skills that do not declare `metadata.framework: crow`.
                continue;
            }
            let Some(&bundled_skill) = bundled_map.get(name.as_str()) else {
                // Do not delete a Crow-tagged skill if no bundled replacement exists (e.g. internal skill).
                continue;
            };

            let old_ver = installed_meta
                .version
                .filter(|v| !v.is_empty())
                .unwrap_or_else(|| "unknown".into());
            let new_ver = bundled_skill.version.clone();

            let changed = if same_existing_dir(&bundled_skill.path, &skill_dir) {
                false
            } else {
                let identical = old_ver == new_ver && dirs_equal(&bundled_skill.path, &skill_dir);
                if !identical {
                    copy_dir_replace(&bundled_skill.path, &skill_dir)?;
                    true
                } else {
                    false
                }
            };

            records
                .entry(name)
                .and_modify(|rec| {
                    if changed {
                        if !rec.changed || rec.from == rec.to {
                            rec.from = old_ver.clone();
                        }
                        rec.changed = true;
                    }
                })
                .or_insert(UpdateRecord {
                    from: old_ver,
                    to: new_ver,
                    changed,
                });
        }
    }

    let updated: Vec<(&String, &UpdateRecord)> =
        records.iter().filter(|(_, r)| r.changed).collect();
    let unchanged: Vec<(&String, &UpdateRecord)> =
        records.iter().filter(|(_, r)| !r.changed).collect();

    if json_mode {
        let updated_json: Vec<JsonValue> = updated
            .iter()
            .map(|(name, rec)| {
                JsonObjectBuilder::new()
                    .str_field("name", name.as_str())
                    .str_field("from", &rec.from)
                    .str_field("to", &rec.to)
                    .build()
            })
            .collect();
        let unchanged_json: Vec<JsonValue> = unchanged
            .iter()
            .map(|(name, rec)| {
                JsonObjectBuilder::new()
                    .str_field("name", name.as_str())
                    .str_field("version", &rec.to)
                    .build()
            })
            .collect();
        let payload = JsonObjectBuilder::new()
            .bool_field("ok", true)
            .str_field("projectDir", project_dir.to_string_lossy())
            .field("updated", JsonValue::Array(updated_json))
            .field("unchanged", JsonValue::Array(unchanged_json))
            .build();
        let _ = writeln!(out, "{}", payload.to_json_string());
        return Ok(());
    }

    if records.is_empty() {
        let _ = writeln!(
            out,
            "No Crow skills installed in {}. Run 'crow skills add' to install them.",
            project_dir.display()
        );
    } else if updated.is_empty() {
        let noun = if unchanged.len() == 1 {
            "skill is"
        } else {
            "skills are"
        };
        let ver = unchanged
            .first()
            .map(|(_, r)| r.to.as_str())
            .unwrap_or(CROW_VERSION);
        let _ = writeln!(
            out,
            "All {} installed Crow {noun} already up to date ({ver}).",
            unchanged.len()
        );
    } else {
        let _ = writeln!(out, "Updated Crow skills:");
        for (name, rec) in &updated {
            if rec.from == rec.to {
                let _ = writeln!(out, "  {name}: {} -> {} (refreshed)", rec.from, rec.to);
            } else {
                let _ = writeln!(out, "  {name}: {} -> {}", rec.from, rec.to);
            }
        }
        if !unchanged.is_empty() {
            let _ = writeln!(out, "{} already up to date.", unchanged.len());
        }
    }

    Ok(())
}

fn same_existing_dir(a: &Path, b: &Path) -> bool {
    match (fs::canonicalize(a), fs::canonicalize(b)) {
        (Ok(ca), Ok(cb)) => ca == cb,
        _ => false,
    }
}

fn copy_dir_replace(src: &Path, dst: &Path) -> Result<(), SkillsError> {
    if same_existing_dir(src, dst) {
        return Ok(());
    }
    if let Ok(meta) = fs::symlink_metadata(dst) {
        if meta.file_type().is_dir() && !meta.file_type().is_symlink() {
            fs::remove_dir_all(dst)
                .map_err(|e| SkillsError::Io(format!("Failed to remove {}: {e}", dst.display())))?;
        } else {
            fs::remove_file(dst)
                .map_err(|e| SkillsError::Io(format!("Failed to remove {}: {e}", dst.display())))?;
        }
    }
    copy_dir_recursive(src, dst)
}

fn copy_dir_recursive(src: &Path, dst: &Path) -> Result<(), SkillsError> {
    fs::create_dir_all(dst)
        .map_err(|e| SkillsError::Io(format!("Failed to create {}: {e}", dst.display())))?;
    let entries = fs::read_dir(src)
        .map_err(|e| SkillsError::Io(format!("Failed to read {}: {e}", src.display())))?;
    for entry in entries {
        let entry =
            entry.map_err(|e| SkillsError::Io(format!("Failed to list {}: {e}", src.display())))?;
        let src_path = entry.path();
        let dst_path = dst.join(entry.file_name());
        let file_type = entry
            .file_type()
            .map_err(|e| SkillsError::Io(format!("Failed to stat {}: {e}", src_path.display())))?;
        if file_type.is_dir() {
            copy_dir_recursive(&src_path, &dst_path)?;
        } else if file_type.is_file() {
            fs::copy(&src_path, &dst_path).map_err(|e| {
                SkillsError::Io(format!(
                    "Failed to copy {} to {}: {e}",
                    src_path.display(),
                    dst_path.display()
                ))
            })?;
            if let Ok(meta) = fs::metadata(&src_path) {
                let _ = fs::set_permissions(&dst_path, meta.permissions());
            }
        }
    }
    Ok(())
}

fn dirs_equal(a: &Path, b: &Path) -> bool {
    let Some(map_a) = collect_rel_files(a) else {
        return false;
    };
    let Some(map_b) = collect_rel_files(b) else {
        return false;
    };
    if map_a.len() != map_b.len() {
        return false;
    }
    for (rel, path_a) in &map_a {
        let Some(path_b) = map_b.get(rel) else {
            return false;
        };
        let (Ok(bytes_a), Ok(bytes_b)) = (fs::read(path_a), fs::read(path_b)) else {
            return false;
        };
        if bytes_a != bytes_b {
            return false;
        }
    }
    true
}

fn collect_rel_files(root: &Path) -> Option<BTreeMap<PathBuf, PathBuf>> {
    let mut out = BTreeMap::new();
    collect_rel_files_inner(root, root, &mut out).ok()?;
    Some(out)
}

fn collect_rel_files_inner(
    root: &Path,
    dir: &Path,
    out: &mut BTreeMap<PathBuf, PathBuf>,
) -> io::Result<()> {
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let path = entry.path();
        let ft = entry.file_type()?;
        if ft.is_dir() {
            collect_rel_files_inner(root, &path, out)?;
        } else if ft.is_file() {
            let rel = path.strip_prefix(root).unwrap_or(&path).to_path_buf();
            out.insert(rel, path);
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    static TEST_SEQ: AtomicU64 = AtomicU64::new(1);

    fn temp_dir(label: &str) -> PathBuf {
        let n = TEST_SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = env::temp_dir().join(format!("crow-skills-{label}-{}-{n}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn write_skill(
        root: &Path,
        name: &str,
        framework: Option<&str>,
        version: &str,
        internal: bool,
    ) {
        let dir = root.join(name);
        fs::create_dir_all(dir.join("references")).unwrap();
        let mut fm = format!(
            "---\nname: {name}\ndescription: >-\n  Skill {name}: teaches Crow patterns for {name}.\nlicense: Apache-2.0\nmetadata:\n"
        );
        if let Some(fw) = framework {
            fm.push_str(&format!("  framework: {fw}\n"));
        }
        if internal {
            fm.push_str("  internal: true\n");
        }
        fm.push_str(&format!("  version: \"{version}\"\n---\n\n# {name}\n"));
        fs::write(dir.join("SKILL.md"), fm).unwrap();
        fs::write(
            dir.join("references").join("ref.md"),
            format!("ref for {name} {version}\n"),
        )
        .unwrap();
    }

    #[test]
    fn parses_folded_frontmatter_and_internal_flag() {
        let raw = "---\nname: crow-contributing\ndescription: >-\n  Contribute safely\n  to Crow.\nlicense: Apache-2.0\nmetadata:\n  framework: crow\n  # hidden from public installs\n  internal: true\n  version: \"0.1.0-rc.1\"\n---\n\n# Body\n";
        let meta = parse_skill_frontmatter(raw).expect("valid frontmatter");
        assert_eq!(meta.name.as_deref(), Some("crow-contributing"));
        assert_eq!(
            meta.description.as_deref(),
            Some("Contribute safely to Crow.")
        );
        assert_eq!(meta.framework.as_deref(), Some("crow"));
        assert_eq!(meta.version.as_deref(), Some("0.1.0-rc.1"));
        assert!(meta.internal);
        assert!(meta.is_crow());
    }

    #[test]
    fn discovery_order_prefers_sibling_then_crow_home_then_repo() {
        let base = temp_dir("discovery");
        let repo = base.join("repo");
        let repo_skills = repo.join(".agents").join("skills");
        let exe_dir = repo.join("crow-cli").join("target").join("debug");
        let exe = exe_dir.join("crow");
        let sibling_skills = repo.join("crow-cli").join("target").join("skills");
        let crow_home = base.join("crow_home");
        let home_skills = crow_home.join("skills");

        fs::create_dir_all(&exe_dir).unwrap();
        fs::write(&exe, "bin").unwrap();

        // Start with only repo .agents/skills (dev build fallback)
        write_skill(&repo_skills, "crow-core", Some("crow"), "0.1.0-repo", false);
        write_skill(
            &repo_skills,
            "crow-contributing",
            Some("crow"),
            "0.1.0-repo",
            true,
        );
        let found = find_bundled_skills_with_exe(&crow_home, Some(&exe)).unwrap();
        assert_eq!(
            fs::canonicalize(&found).unwrap(),
            fs::canonicalize(&repo_skills).unwrap()
        );

        // Add $CROW_HOME/skills -> must win over repo .agents/skills
        write_skill(&home_skills, "crow-core", Some("crow"), "0.1.0-home", false);
        let found = find_bundled_skills_with_exe(&crow_home, Some(&exe)).unwrap();
        assert_eq!(
            fs::canonicalize(&found).unwrap(),
            fs::canonicalize(&home_skills).unwrap()
        );

        // Add <exe>/../skills -> must win over $CROW_HOME/skills
        write_skill(
            &sibling_skills,
            "crow-core",
            Some("crow"),
            "0.1.0-sibling",
            false,
        );
        let found = find_bundled_skills_with_exe(&crow_home, Some(&exe)).unwrap();
        assert_eq!(
            fs::canonicalize(&found).unwrap(),
            fs::canonicalize(&sibling_skills).unwrap()
        );

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn internal_skills_are_excluded_from_bundled_load() {
        let base = temp_dir("internal");
        write_skill(&base, "crow-core", Some("crow"), "0.1.0", false);
        write_skill(&base, "crow-contributing", Some("crow"), "0.1.0", true);
        write_skill(&base, "third-party", Some("other"), "1.0.0", false);

        let skills = load_public_skills(&base).unwrap();
        let names: Vec<&str> = skills.iter().map(|s| s.name.as_str()).collect();
        assert_eq!(names, vec!["crow-core"]);

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn project_root_walks_up_to_manifest_else_cwd() {
        let base = temp_dir("projroot");
        let proj = base.join("myapp");
        let nested = proj.join("src").join("main");
        fs::create_dir_all(&nested).unwrap();

        // No manifest -> falls back to start_dir
        assert_eq!(find_project_root(&nested), nested);

        // With crow.jsonc -> resolves to project root
        fs::write(proj.join("crow.jsonc"), "{}").unwrap();
        assert_eq!(find_project_root(&nested), proj);

        // With crow.toml -> resolves to project root
        fs::remove_file(proj.join("crow.jsonc")).unwrap();
        fs::write(proj.join("crow.toml"), "name = \"myapp\"\n").unwrap();
        assert_eq!(find_project_root(&nested), proj);

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn add_list_update_and_preserve_non_crow_skills() {
        let base = temp_dir("lifecycle");
        let crow_home = base.join("crow_home");
        let bundled = crow_home.join("skills");
        let project = base.join("project");
        fs::create_dir_all(&project).unwrap();
        fs::write(project.join("crow.jsonc"), "{}").unwrap();

        write_skill(&bundled, "crow-core", Some("crow"), "0.2.0", false);
        write_skill(&bundled, "crow-data", Some("crow"), "0.2.0", false);
        write_skill(&bundled, "crow-contributing", Some("crow"), "0.2.0", true);

        // Unknown name (and internal name) must error listing valid names without writing anything.
        let mut out = Vec::new();
        let err = cmd_add(
            &crow_home,
            &project,
            &["crow-contributing".into()],
            false,
            None,
            &mut out,
        )
        .unwrap_err();
        let msg = err.to_string();
        assert!(msg.contains("crow-contributing"), "unexpected err: {msg}");
        assert!(
            msg.contains("crow-core") && msg.contains("crow-data"),
            "should list valid skills: {msg}"
        );
        assert!(!project.join(".agents/skills").exists());

        // Add a single skill -> copied into both .agents/skills and .claude/skills.
        out.clear();
        cmd_add(
            &crow_home,
            &project,
            &["crow-core".into()],
            false,
            None,
            &mut out,
        )
        .unwrap();
        assert!(project.join(".agents/skills/crow-core/SKILL.md").is_file());
        assert!(project.join(".claude/skills/crow-core/SKILL.md").is_file());
        assert!(!project.join(".agents/skills/crow-data").exists());

        // Simulate an older installed version, a removed stale file, local edit, and a third-party skill.
        write_skill(
            &project.join(".agents/skills"),
            "crow-core",
            Some("crow"),
            "0.1.0",
            false,
        );
        write_skill(
            &project.join(".claude/skills"),
            "crow-core",
            Some("crow"),
            "0.1.0",
            false,
        );
        fs::write(project.join(".agents/skills/crow-core/obsolete.md"), "old").unwrap();
        fs::write(project.join(".claude/skills/crow-core/obsolete.md"), "old").unwrap();
        write_skill(
            &project.join(".agents/skills"),
            "custom-skill",
            Some("acme"),
            "9.9.9",
            false,
        );
        write_skill(
            &project.join(".claude/skills"),
            "custom-skill",
            None,
            "9.9.9",
            false,
        );
        fs::write(
            project.join(".agents/skills/custom-skill/keep.txt"),
            "precious",
        )
        .unwrap();
        fs::write(
            project.join(".claude/skills/custom-skill/keep.txt"),
            "precious",
        )
        .unwrap();

        // List shows crow-core outdated and crow-data not installed.
        out.clear();
        cmd_list(&crow_home, &project, false, None, &mut out).unwrap();
        let list_txt = String::from_utf8(out.clone()).unwrap();
        assert!(
            list_txt.contains("crow-core") && list_txt.contains("outdated (0.1.0 -> 0.2.0)"),
            "list:\n{list_txt}"
        );
        assert!(
            list_txt.contains("crow-data") && list_txt.contains("not installed"),
            "list:\n{list_txt}"
        );
        assert!(
            !list_txt.contains("crow-contributing"),
            "internal skill must not be listed:\n{list_txt}"
        );

        // Update replaces crow-core in full (removing obsolete.md) and leaves custom-skill untouched.
        out.clear();
        cmd_update(&crow_home, &project, false, None, &mut out).unwrap();
        let upd_txt = String::from_utf8(out.clone()).unwrap();
        assert!(
            upd_txt.contains("crow-core: 0.1.0 -> 0.2.0"),
            "update:\n{upd_txt}"
        );
        assert!(!project
            .join(".agents/skills/crow-core/obsolete.md")
            .exists());
        assert!(!project
            .join(".claude/skills/crow-core/obsolete.md")
            .exists());
        assert!(
            fs::read_to_string(project.join(".agents/skills/crow-core/SKILL.md"))
                .unwrap()
                .contains("0.2.0")
        );
        assert!(
            fs::read_to_string(project.join(".claude/skills/crow-core/SKILL.md"))
                .unwrap()
                .contains("0.2.0")
        );
        // Non-Crow skills untouched in both folders
        assert_eq!(
            fs::read_to_string(project.join(".agents/skills/custom-skill/keep.txt")).unwrap(),
            "precious"
        );
        assert_eq!(
            fs::read_to_string(project.join(".claude/skills/custom-skill/keep.txt")).unwrap(),
            "precious"
        );

        // Second update is a clean no-op ("already up to date").
        out.clear();
        cmd_update(&crow_home, &project, false, None, &mut out).unwrap();
        let upd2 = String::from_utf8(out).unwrap();
        assert!(
            upd2.contains("already up to date"),
            "second update:\n{upd2}"
        );

        let _ = fs::remove_dir_all(&base);
    }
}
