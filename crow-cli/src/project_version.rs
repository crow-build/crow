//! The project's Crow version (`"crow"` in `crow.jsonc`) against this crow's.
//!
//! Crow's compiler plugin always comes from the installed crow, but the libraries come from the
//! project's version, so a difference mixes the two. Before `build`, `run`, `dev` and `test` the
//! CLI reads the version itself ([`read_project_version`], no daemon round trip when it matches);
//! when it differs, the daemon compares the two (`project/version`) and, for an older project, the
//! CLI offers to move it to this crow's version (`project/update-version`, also
//! `crow upgrade project`); a newer project is told to upgrade crow instead.

use std::path::Path;

use crate::json::{self, JsonValue};

/// The `"crow"` version a project names, read without the daemon: `"crow": "X"` or
/// `"crow": { "version": "X" }` in `crow.jsonc`, `crow = "X"` or `[crow] version = "X"` in
/// `crow.toml`. `None` when there is no manifest, it can't be read, or it names no version (the
/// daemon then uses its own, so there is nothing to compare).
pub fn read_project_version(project_dir: &Path) -> Option<String> {
    if let Ok(text) = std::fs::read_to_string(project_dir.join("crow.jsonc")) {
        let root = json::parse(&strip_jsonc(&text)).ok()?;
        return match root.get("crow")? {
            JsonValue::String(v) => Some(v.clone()),
            table => table
                .get("version")
                .and_then(JsonValue::as_str)
                .map(str::to_string),
        };
    }
    let text = std::fs::read_to_string(project_dir.join("crow.toml")).ok()?;
    let mut section = String::new();
    for line in text.lines() {
        let line = line.trim();
        if let Some(name) = line.strip_prefix('[') {
            section = name.split(']').next().unwrap_or("").trim().to_string();
            continue;
        }
        let Some((key, value)) = line.split_once('=') else {
            continue;
        };
        let key = key.trim();
        if (section.is_empty() && key == "crow") || (section == "crow" && key == "version") {
            let value = value.trim();
            return value
                .strip_prefix('"')
                .and_then(|v| v.split('"').next())
                .map(str::to_string);
        }
    }
    None
}

/// The project `"name"` declared in `crow.jsonc` (`name` or `app.name`) or `crow.toml` (`name` or
/// `[app] name`), read offline without starting `crow-daemon`.
pub fn read_project_name(project_dir: &Path) -> Option<String> {
    if let Ok(text) = std::fs::read_to_string(project_dir.join("crow.jsonc")) {
        let root = json::parse(&strip_jsonc(&text)).ok()?;
        let direct = root.get("name").and_then(JsonValue::as_str);
        let nested = root
            .get("app")
            .and_then(|app| app.get("name"))
            .and_then(JsonValue::as_str);
        return direct
            .or(nested)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
    }
    let text = std::fs::read_to_string(project_dir.join("crow.toml")).ok()?;
    let mut section = String::new();
    for line in text.lines() {
        let line = line.trim();
        if let Some(name) = line.strip_prefix('[') {
            section = name.split(']').next().unwrap_or("").trim().to_string();
            continue;
        }
        let Some((key, value)) = line.split_once('=') else {
            continue;
        };
        let key = key.trim();
        if (section.is_empty() || section == "app") && key == "name" {
            let value = value.trim();
            return value
                .strip_prefix('"')
                .and_then(|v| v.split('"').next())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string);
        }
    }
    None
}

/// JSONC to JSON: drops `//` and `/* */` comments and trailing commas, leaving strings intact.
fn strip_jsonc(src: &str) -> String {
    let chars: Vec<char> = src.chars().collect();
    let mut out = String::with_capacity(src.len());
    let mut i = 0;
    while i < chars.len() {
        let c = chars[i];
        if c == '"' {
            out.push(c);
            i += 1;
            while i < chars.len() {
                out.push(chars[i]);
                if chars[i] == '\\' && i + 1 < chars.len() {
                    out.push(chars[i + 1]);
                    i += 2;
                    continue;
                }
                i += 1;
                if chars[i - 1] == '"' {
                    break;
                }
            }
        } else if c == '/' && chars.get(i + 1) == Some(&'/') {
            while i < chars.len() && chars[i] != '\n' {
                i += 1;
            }
        } else if c == '/' && chars.get(i + 1) == Some(&'*') {
            i += 2;
            while i < chars.len() && !(chars[i] == '*' && chars.get(i + 1) == Some(&'/')) {
                i += 1;
            }
            i += 2;
        } else if c == ',' {
            // A trailing comma: the next significant character closes the object or array.
            let mut j = i + 1;
            loop {
                while j < chars.len() && chars[j].is_whitespace() {
                    j += 1;
                }
                if chars.get(j) == Some(&'/') && chars.get(j + 1) == Some(&'/') {
                    while j < chars.len() && chars[j] != '\n' {
                        j += 1;
                    }
                } else if chars.get(j) == Some(&'/') && chars.get(j + 1) == Some(&'*') {
                    j += 2;
                    while j < chars.len() && !(chars[j] == '*' && chars.get(j + 1) == Some(&'/')) {
                        j += 1;
                    }
                    j += 2;
                } else {
                    break;
                }
            }
            if !matches!(chars.get(j), Some('}') | Some(']')) {
                out.push(c);
            }
            i += 1;
        } else {
            out.push(c);
            i += 1;
        }
    }
    out
}

/// One manifest value an update changes.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Change {
    pub key: String,
    pub from: String,
    pub to: String,
}

/// How the project's version compares with this crow's.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Relation {
    Same,
    Older,
    Newer,
}

/// A `project/version` or `project/update-version` reply.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Status {
    pub relation: Relation,
    pub project: String,
    pub toolchain: String,
    pub manifest_file: String,
    pub changes: Vec<Change>,
}

impl Status {
    /// Parses the daemon's reply; `None` for anything unexpected (the check is then skipped).
    pub fn from_json(result: &JsonValue) -> Option<Status> {
        let s = |key: &str| {
            result
                .get(key)
                .and_then(JsonValue::as_str)
                .map(str::to_string)
        };
        let relation = match s("relation")?.as_str() {
            "same" => Relation::Same,
            "older" => Relation::Older,
            "newer" => Relation::Newer,
            _ => return None,
        };
        let changes = result
            .get("changes")
            .and_then(JsonValue::as_array)
            .map(|items| {
                items
                    .iter()
                    .filter_map(|c| {
                        let f = |k: &str| c.get(k).and_then(JsonValue::as_str).map(str::to_string);
                        Some(Change {
                            key: f("key")?,
                            from: f("from")?,
                            to: f("to")?,
                        })
                    })
                    .collect()
            })
            .unwrap_or_default();
        Some(Status {
            relation,
            project: s("projectVersion")?,
            toolchain: s("toolchainVersion")?,
            manifest_file: s("manifestFile").unwrap_or_default(),
            changes,
        })
    }

    /// The manifest's file name (`crow.jsonc` or `crow.toml`).
    pub fn manifest_name(&self) -> &str {
        let name = self.manifest_file.rsplit(['/', '\\']).next().unwrap_or("");
        if name.is_empty() {
            "crow.jsonc"
        } else {
            name
        }
    }
}

/// `crow 0.1.0 → 0.2.0, kotlin-test-junit 2.4.21 → 2.5.0, repositories + https://maven.crow.build`.
pub fn describe_changes(changes: &[Change]) -> String {
    changes
        .iter()
        .map(|c| {
            let key = c
                .key
                .strip_prefix("org.jetbrains.kotlin:")
                .unwrap_or(&c.key);
            if c.from.is_empty() {
                format!("{key} + {}", c.to)
            } else {
                format!("{key} {} → {}", c.from, c.to)
            }
        })
        .collect::<Vec<_>>()
        .join(", ")
}

/// The one-line question asked before a build when the project is older.
pub fn update_question(status: &Status) -> String {
    format!(
        "Update {} from Crow {} to {}?",
        status.manifest_name(),
        status.project,
        status.toolchain
    )
}

/// `(message, help)` for a warning when nothing is updated (non-interactive, or declined).
pub fn mismatch_warning(status: &Status) -> Option<(String, String)> {
    match status.relation {
        Relation::Same => None,
        Relation::Older => Some((
            format!(
                "this project uses Crow {}, but this crow is {}: its compiler plugin will build against Crow {}'s libraries",
                status.project, status.toolchain, status.project
            ),
            format!(
                "crow upgrade project updates {} ({})",
                status.manifest_name(),
                describe_changes(&status.changes)
            ),
        )),
        Relation::Newer => Some((
            format!(
                "this project uses Crow {}, newer than this crow ({})",
                status.project, status.toolchain
            ),
            format!("crow upgrade {} installs it", status.project),
        )),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::json;

    fn status(relation: &str, changes: &str) -> Status {
        let text = format!(
            r#"{{"ok": true, "manifestFile": "/p/app/crow.jsonc", "projectVersion": "0.1.0",
                "toolchainVersion": "0.2.0", "relation": "{relation}", "changes": [{changes}]}}"#
        );
        Status::from_json(&json::parse(&text).unwrap()).unwrap()
    }

    #[test]
    fn parses_and_describes_an_older_project() {
        let s = status(
            "older",
            r#"{"key": "crow", "from": "0.1.0", "to": "0.2.0"},
               {"key": "org.jetbrains.kotlin:kotlin-test-junit", "from": "2.4.21", "to": "2.5.0"},
               {"key": "repositories", "from": "", "to": "https://maven.crow.build"}"#,
        );
        assert_eq!(s.relation, Relation::Older);
        assert_eq!(s.manifest_name(), "crow.jsonc");
        assert_eq!(
            describe_changes(&s.changes),
            "crow 0.1.0 → 0.2.0, kotlin-test-junit 2.4.21 → 2.5.0, repositories + https://maven.crow.build"
        );
        assert_eq!(
            update_question(&s),
            "Update crow.jsonc from Crow 0.1.0 to 0.2.0?"
        );
        let (message, help) = mismatch_warning(&s).unwrap();
        assert!(
            message.contains("Crow 0.1.0") && message.contains("0.2.0"),
            "{message}"
        );
        assert_eq!(
            help,
            "crow upgrade project updates crow.jsonc (crow 0.1.0 → 0.2.0, kotlin-test-junit 2.4.21 → 2.5.0, repositories + https://maven.crow.build)"
        );
    }

    #[test]
    fn a_newer_project_points_at_upgrading_crow_and_same_is_silent() {
        let (message, help) = mismatch_warning(&status("newer", "")).unwrap();
        assert_eq!(
            message,
            "this project uses Crow 0.1.0, newer than this crow (0.2.0)"
        );
        assert_eq!(help, "crow upgrade 0.1.0 installs it");
        assert_eq!(mismatch_warning(&status("same", "")), None);
    }

    fn project(file: &str, text: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "crow-pv-{}-{}",
            std::process::id(),
            text.len() * 31 + file.len()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join(file), text).unwrap();
        dir
    }

    #[test]
    fn reads_the_version_from_jsonc_with_comments_and_trailing_commas() {
        let dir = project(
            "crow.jsonc",
            "{\n  // \"crow\": \"9.9.9\" in a comment\n  /* \"crow\": \"8.8.8\", */\n  \"name\": \"a // b\",\n  \"crow\": \"0.1.0\", // pinned\n  \"deps\": [\"x\",],\n}\n",
        );
        assert_eq!(read_project_version(&dir).as_deref(), Some("0.1.0"));
        std::fs::write(
            dir.join("crow.jsonc"),
            "{ \"crow\": { \"version\": \"0.2.0-rc.1\", \"routes\": true, }, }",
        )
        .unwrap();
        assert_eq!(read_project_version(&dir).as_deref(), Some("0.2.0-rc.1"));
        std::fs::write(dir.join("crow.jsonc"), "{ \"name\": \"no version\" }").unwrap();
        assert_eq!(read_project_version(&dir), None);
        std::fs::write(dir.join("crow.jsonc"), "{ broken").unwrap();
        assert_eq!(read_project_version(&dir), None);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn reads_the_version_from_toml() {
        let dir = project(
            "crow.toml",
            "name = \"a\"\ncrow = \"0.1.0\" # pinned\n\n[android]\nminSdk = 26\n",
        );
        assert_eq!(read_project_version(&dir).as_deref(), Some("0.1.0"));
        std::fs::write(
            dir.join("crow.toml"),
            "name = \"a\"\n\n[crow]\nversion = \"0.3.0\"\nroutes = true\n",
        )
        .unwrap();
        assert_eq!(read_project_version(&dir).as_deref(), Some("0.3.0"));
        std::fs::write(
            dir.join("crow.toml"),
            "name = \"a\"\n[android]\ncrow = \"x\"\n",
        )
        .unwrap();
        assert_eq!(read_project_version(&dir), None);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn unexpected_replies_skip_the_check() {
        assert_eq!(
            Status::from_json(&json::parse(r#"{"ok": true}"#).unwrap()),
            None
        );
        assert_eq!(
            Status::from_json(
                &json::parse(
                    r#"{"relation": "sideways", "projectVersion": "1", "toolchainVersion": "2"}"#
                )
                .unwrap()
            ),
            None
        );
    }
}
