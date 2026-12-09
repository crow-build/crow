//! Local cargo-style rendering for Kotlin K2 compiler errors and `crow.jsonc` / `crow.toml`
//! manifest diagnostics (`docs/proposal/CLI.md` "Errors").
//!
//! All rendering functions are pure over [`TermProfile`] and an injectable source loader so every
//! visual variant (color, plain, ASCII, narrow widths, missing source files) is snapshot-tested.

use std::fs;
use std::path::Path;

use crate::human;
use crate::json::JsonValue;
use crate::style::Style;
use crate::term::TermProfile;

/// Severity of a compiler or manifest diagnostic.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DiagnosticSeverity {
    Error,
    Warning,
}

/// Structured diagnostic parsed from `crow-daemon`'s `diagnostics[]` array.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Diagnostic {
    pub severity: DiagnosticSeverity,
    pub file: Option<String>,
    /// 1-based line number (`0` when unknown).
    pub line: usize,
    /// 1-based column number (`0` when unknown).
    pub column: usize,
    /// Optional explicit caret span length in characters.
    pub length: Option<usize>,
    pub message: String,
    pub code: Option<String>,
    pub help: Option<String>,
    pub docs: Option<String>,
}

impl Diagnostic {
    /// Parses a single diagnostic JSON object from `diagnostics[]`.
    pub fn from_json(val: &JsonValue) -> Option<Self> {
        let raw_msg = val.get("message").and_then(JsonValue::as_str)?;
        let sev_raw = val
            .get("severity")
            .and_then(JsonValue::as_str)
            .unwrap_or("error");
        let severity = if sev_raw.eq_ignore_ascii_case("warning")
            || sev_raw.eq_ignore_ascii_case("strong_warning")
            || sev_raw.eq_ignore_ascii_case("warn")
        {
            DiagnosticSeverity::Warning
        } else {
            DiagnosticSeverity::Error
        };
        let file = val
            .get("file")
            .and_then(JsonValue::as_str)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned);
        let line = val.get("line").and_then(JsonValue::as_u64).unwrap_or(0) as usize;
        let column = val.get("column").and_then(JsonValue::as_u64).unwrap_or(0) as usize;
        let length = val
            .get("length")
            .and_then(JsonValue::as_u64)
            .filter(|&n| n > 0)
            .map(|n| n as usize)
            .or_else(|| {
                val.get("endColumn")
                    .and_then(JsonValue::as_u64)
                    .and_then(|end| {
                        let end = end as usize;
                        (column > 0 && end > column).then_some(end - column)
                    })
            });
        let code = val
            .get("code")
            .and_then(JsonValue::as_str)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned);
        let message = strip_leading_code_tag(raw_msg, code.as_deref());
        let help = val
            .get("help")
            .and_then(JsonValue::as_str)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned);
        let docs = val
            .get("docs")
            .and_then(JsonValue::as_str)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned);
        Some(Self {
            severity,
            file,
            line,
            column,
            length,
            message,
            code,
            help,
            docs,
        })
    }
}

/// Parses `diagnostics[]` from a daemon RPC result or error data object.
pub fn parse_diagnostics(container: &JsonValue) -> Vec<Diagnostic> {
    let Some(arr) = container.get("diagnostics").and_then(JsonValue::as_array) else {
        return Vec::new();
    };
    arr.iter().filter_map(Diagnostic::from_json).collect()
}

/// Renders all diagnostics reading source files from disk, followed by the summary line when any
/// error diagnostic is present.
pub fn render_diagnostics_from_disk(
    diags: &[Diagnostic],
    cwd: &Path,
    home: Option<&Path>,
    profile: TermProfile,
    stopped_phrase: Option<&str>,
) -> String {
    render_diagnostics_with_loader(diags, cwd, home, profile, stopped_phrase, |p| {
        fs::read_to_string(p).ok()
    })
}

/// Pure renderer over an injectable source loader (`Fn(&Path) -> Option<String>`).
pub fn render_diagnostics_with_loader<F>(
    diags: &[Diagnostic],
    cwd: &Path,
    home: Option<&Path>,
    profile: TermProfile,
    stopped_phrase: Option<&str>,
    load_source: F,
) -> String
where
    F: Fn(&Path) -> Option<String>,
{
    let mut blocks = Vec::with_capacity(diags.len() + 1);
    for d in diags {
        let source = d.file.as_deref().and_then(|f| {
            let p = Path::new(f);
            if p.is_absolute() {
                load_source(p)
            } else {
                load_source(&cwd.join(p)).or_else(|| load_source(p))
            }
        });
        blocks.push(render_diagnostic_with_source(
            d,
            source.as_deref(),
            cwd,
            home,
            profile,
        ));
    }

    if let Some(summary) = render_diagnostics_summary(diags, stopped_phrase, profile) {
        blocks.push(summary);
    }

    blocks.join("\n\n")
}

/// Renders one [`Diagnostic`] in cargo style with up to two lines of source context (1 before,
/// 1 after), a caret span under the offending column, and optional `= help:` / `= docs:` lines.
pub fn render_diagnostic_with_source(
    diag: &Diagnostic,
    source_text: Option<&str>,
    cwd: &Path,
    home: Option<&Path>,
    profile: TermProfile,
) -> String {
    let st = Style::new(profile);
    let mut out = Vec::new();

    // 1. Header: `error[CR1001]: message` or `warning: message`
    let label = match (&diag.severity, &diag.code) {
        (DiagnosticSeverity::Error, Some(c)) => st.error_bold(&format!("error[{c}]:")),
        (DiagnosticSeverity::Error, None) => st.error_bold("error:"),
        (DiagnosticSeverity::Warning, Some(c)) => st.warning(&format!("warning[{c}]:")),
        (DiagnosticSeverity::Warning, None) => st.warning("warning:"),
    };
    out.push(format!("{label} {}", st.bold(&diag.message)));

    // 2. Source location + snippet (if file is known)
    let snippet_lines = source_text.and_then(|src| {
        if diag.line == 0 {
            return None;
        }
        let lines: Vec<&str> = src.lines().map(|l| l.trim_end_matches('\r')).collect();
        if diag.line > lines.len() {
            return None;
        }
        Some(lines)
    });

    let max_line_num = match &snippet_lines {
        Some(lines) => (diag.line + 1).min(lines.len()),
        None => diag.line.max(1),
    };
    let gutter_w = max_line_num.to_string().len();
    let pad = " ".repeat(gutter_w);
    let bar = st.dim("|");

    if let Some(ref file) = diag.file {
        let shown_path = human::format_path(Path::new(file), cwd, home);
        let loc = match (diag.line, diag.column) {
            (l, c) if l > 0 && c > 0 => format!("{shown_path}:{l}:{c}"),
            (l, _) if l > 0 => format!("{shown_path}:{l}"),
            _ => shown_path,
        };
        out.push(format!("{pad} {} {loc}", st.accent("-->")));
    }

    if let Some(lines) = snippet_lines {
        out.push(format!("{pad} {bar}"));

        // Context line before (when line > 1)
        if diag.line > 1 {
            let prev_num = diag.line - 1;
            let prev_text = expand_tabs(lines[prev_num - 1]);
            out.push(format!(
                "{} {bar} {}",
                st.dim(&format!("{prev_num:>gutter_w$}")),
                st.dim(&prev_text)
            ));
        }

        // Primary offending line
        let raw_line = lines[diag.line - 1];
        let expanded_line = expand_tabs(raw_line);
        out.push(format!(
            "{} {bar} {expanded_line}",
            st.accent(&format!("{:>gutter_w$}", diag.line))
        ));

        // Caret underline
        let (caret_offset, caret_len) = compute_caret_span(raw_line, diag.column, diag.length);
        let caret_raw = "^".repeat(caret_len.max(1));
        let caret_styled = match diag.severity {
            DiagnosticSeverity::Error => st.error_bold(&caret_raw),
            DiagnosticSeverity::Warning => st.warning(&caret_raw),
        };
        out.push(format!(
            "{pad} {bar} {}{caret_styled}",
            " ".repeat(caret_offset)
        ));

        // Context line after (when line < lines.len())
        if diag.line < lines.len() {
            let next_num = diag.line + 1;
            let next_text = expand_tabs(lines[next_num - 1]);
            out.push(format!(
                "{} {bar} {}",
                st.dim(&format!("{next_num:>gutter_w$}")),
                st.dim(&next_text)
            ));
        }
    }

    // 3. Optional `= help:` and `= docs:`
    let resolved_help = diag
        .help
        .as_deref()
        .or_else(|| default_help_for(diag.code.as_deref(), diag.file.as_deref()));
    let resolved_docs = diag
        .docs
        .as_deref()
        .map(ToOwned::to_owned)
        .or_else(|| default_docs_for(diag.code.as_deref(), diag.file.as_deref()));

    if let Some(help) = resolved_help {
        out.push(format!("{pad} {} {help}", st.accent("= help:")));
    }
    if let Some(docs) = resolved_docs {
        out.push(format!("{pad} {} {docs}", st.dim("= docs:")));
    }

    out.join("\n")
}

/// Renders the trailing diagnostic count summary (`error: 1 error; the build stopped`), or `None`
/// if there are zero errors.
pub fn render_diagnostics_summary(
    diags: &[Diagnostic],
    stopped_phrase: Option<&str>,
    profile: TermProfile,
) -> Option<String> {
    let errors = diags
        .iter()
        .filter(|d| d.severity == DiagnosticSeverity::Error)
        .count();
    if errors == 0 {
        return None;
    }
    let warnings = diags
        .iter()
        .filter(|d| d.severity == DiagnosticSeverity::Warning)
        .count();
    let err_word = if errors == 1 { "error" } else { "errors" };
    let counts = if warnings > 0 {
        let warn_word = if warnings == 1 { "warning" } else { "warnings" };
        format!("{errors} {err_word}, {warnings} {warn_word}")
    } else {
        format!("{errors} {err_word}")
    };
    let tail = stopped_phrase.unwrap_or("the build stopped");
    let st = Style::new(profile);
    Some(format!("{} {counts}; {tail}", st.error_bold("error:")))
}

fn strip_leading_code_tag(raw: &str, code: Option<&str>) -> String {
    let trimmed = raw.trim();
    if let Some(c) = code {
        let tag = format!("[{c}]");
        if let Some(rest) = trimmed.strip_prefix(&tag) {
            return rest.trim_start().to_string();
        }
    }
    trimmed.to_string()
}

fn expand_tabs(line: &str) -> String {
    line.replace('\t', "    ")
}

/// Computes `(visual_offset, span_len)` in expanded-tab character columns from a 1-based `column`.
fn compute_caret_span(
    raw_line: &str,
    column_1based: usize,
    explicit_len: Option<usize>,
) -> (usize, usize) {
    let chars: Vec<char> = raw_line.chars().collect();
    if chars.is_empty() {
        return (0, explicit_len.unwrap_or(1).max(1));
    }
    let char_idx = if column_1based == 0 {
        // Point at the first non-whitespace token when column is unknown.
        chars.iter().position(|c| !c.is_whitespace()).unwrap_or(0)
    } else {
        (column_1based - 1).min(chars.len())
    };

    let mut visual_offset = 0usize;
    for &ch in &chars[..char_idx] {
        visual_offset += if ch == '\t' { 4 } else { 1 };
    }

    if let Some(len) = explicit_len {
        return (visual_offset, len.max(1));
    }

    let inferred = infer_token_len(&chars, char_idx);
    (visual_offset, inferred.max(1))
}

fn infer_token_len(chars: &[char], start: usize) -> usize {
    if start >= chars.len() {
        return 1;
    }
    let ch = chars[start];
    if ch == '"' || ch == '\'' {
        // String literal: span through the closing quote on this line.
        let quote = ch;
        let mut i = start + 1;
        while i < chars.len() {
            if chars[i] == '\\' && i + 1 < chars.len() {
                i += 2;
                continue;
            }
            if chars[i] == quote {
                return i - start + 1;
            }
            i += 1;
        }
        return (chars.len() - start).min(40);
    }
    if ch == '-' && start + 1 < chars.len() && chars[start + 1].is_ascii_digit() {
        let mut i = start + 1;
        while i < chars.len() && (chars[i].is_ascii_digit() || chars[i] == '.') {
            i += 1;
        }
        return i - start;
    }
    if ch.is_ascii_digit() {
        let mut i = start;
        while i < chars.len() && (chars[i].is_ascii_digit() || chars[i] == '.' || chars[i] == '_') {
            i += 1;
        }
        return i - start;
    }
    if is_ident_char(ch) {
        let mut i = start;
        while i < chars.len() && is_ident_char(chars[i]) {
            i += 1;
        }
        // Include reactive `.value` / `.intValue` / `.booleanValue` etc. access when present.
        let rest: String = chars[i..].iter().collect();
        for prop in [
            ".value",
            ".intValue",
            ".longValue",
            ".floatValue",
            ".doubleValue",
            ".booleanValue",
        ] {
            if rest.starts_with(prop) {
                let after = i + prop.len();
                if after == chars.len() || !is_ident_char(chars[after]) {
                    i = after;
                }
                break;
            }
        }
        return i - start;
    }
    1
}

fn is_ident_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || c == '_'
}

fn is_manifest_file(file: Option<&str>) -> bool {
    let Some(f) = file else {
        return false;
    };
    matches!(
        Path::new(f).file_name().and_then(|n| n.to_str()),
        Some("crow.jsonc" | "crow.toml")
    )
}

fn default_help_for(code: Option<&str>, file: Option<&str>) -> Option<&'static str> {
    match code? {
        "CR1001" => Some("move the read into a `val ... by { ... }` derivation, inline it into a `@Ui` argument, or wrap in `untrack { ... }`"),
        "CR1002" => Some("move the state write into an event handler (e.g. `onClick`), an `effect { ... }`, or an `action { ... }`"),
        "CR1003" => Some("pass `@Ui` lambdas as function parameters or slots instead of storing them in properties"),
        "CR2001" => Some("provide the missing binding with `@Inject`, `@Provides`, `@ContributesBinding`, or as a `createGraph` input"),
        "CR2002" => Some("remove the duplicate binding or scope them distinctly"),
        "CR2003" => Some("break the dependency cycle between bindings"),
        "CR2004" => Some("align the binding's `@Scoped(...)` annotation with the graph scope"),
        "CR2005" => Some("add a `@ScopeKey` parameter matching the `@KeyedScope` graph"),
        "CR2006" => Some("annotate the graph interface with `@AppGraph` or a matching `@KeyedScope`"),
        "CR2007" => Some("check the `@Inject` constructor visibility and parameter types"),
        "sdk_order" => Some("set `android.targetSdk` and `android.compileSdk` to be >= `android.minSdk`"),
        "unknown_key" => Some("check the key spelling or run `crow schema` to inspect valid manifest keys"),
        "manifest_syntax" => Some("fix the syntax error in `crow.jsonc` (or `crow.toml`) and retry"),
        "path_outside_project" => Some("use a relative path that stays inside the project directory"),
        "invalid_regex" if is_manifest_file(file) => Some("update the value to match the expected manifest format"),
        "invalid_type" if is_manifest_file(file) => Some("check the expected JSON/TOML value type for this field"),
        "out_of_range" | "too_small" if is_manifest_file(file) => Some("adjust the value to fall within the allowed range"),
        "duplicate" if is_manifest_file(file) => Some("remove the duplicate entry"),
        "required" if is_manifest_file(file) => Some("provide a non-empty value for this required field"),
        _ => None,
    }
}

fn default_docs_for(code: Option<&str>, file: Option<&str>) -> Option<String> {
    if let Some(c) = code {
        if c.starts_with("CR") && c.len() == 6 && c[2..].chars().all(|ch| ch.is_ascii_digit()) {
            return Some(format!(
                "https://crow.build/docs/reference/diagnostics#{}",
                c.to_ascii_lowercase()
            ));
        }
    }
    if is_manifest_file(file) {
        return Some("https://crow.build/docs/reference/crow-jsonc".into());
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::style::strip_ansi;

    #[test]
    fn renders_compiler_diagnostic_with_context_caret_help_and_docs() {
        let src = "\
package com.example.app.home

import crow.runtime.Ui
import crow.signals.signal
import crow.ui.Text

@Ui
fun HomeScreen() {
    val label = count.value.toString()
    Text(label)
}
";
        let diag = Diagnostic {
            severity: DiagnosticSeverity::Error,
            file: Some("/work/demo/src/main/kotlin/com/example/app/home/HomeScreen.kt".into()),
            line: 9,
            column: 17,
            length: None,
            message: "reading a signal outside a tracking scope".into(),
            code: Some("CR1001".into()),
            help: Some("move the read into a `val label by { … }` or a `@Ui` body".into()),
            docs: None,
        };
        let cwd = Path::new("/work/demo");
        let plain =
            render_diagnostic_with_source(&diag, Some(src), cwd, None, TermProfile::plain(100));
        assert_eq!(
            plain,
            "\
error[CR1001]: reading a signal outside a tracking scope
   --> src/main/kotlin/com/example/app/home/HomeScreen.kt:9:17
   |
 8 | fun HomeScreen() {
 9 |     val label = count.value.toString()
   |                 ^^^^^^^^^^^
10 |     Text(label)
   = help: move the read into a `val label by { … }` or a `@Ui` body
   = docs: https://crow.build/docs/reference/diagnostics#cr1001"
        );

        let rich =
            render_diagnostic_with_source(&diag, Some(src), cwd, None, TermProfile::rich(100));
        assert!(rich.contains("\x1b[1;31merror[CR1001]:\x1b[0m"));
        assert!(rich.contains("\x1b[1;31m^^^^^^^^^^^\x1b[0m"));
        assert_eq!(strip_ansi(&rich), plain);
    }

    #[test]
    fn renders_manifest_diagnostic_spanning_string_literal() {
        let src = "{\n  \"name\": \"demo\",\n  \"package\": \"Bad.Pkg\",\n  \"android\": {\n    \"minSdk\": 35,\n    \"targetSdk\": 26\n  }\n}\n";
        let diag = Diagnostic {
            severity: DiagnosticSeverity::Error,
            file: Some("/work/demo/crow.jsonc".into()),
            line: 3,
            column: 14,
            length: None,
            message:
                "package: Package must be lowercase dot-separated segments (e.g. com.example.app)"
                    .into(),
            code: Some("invalid_regex".into()),
            help: None,
            docs: None,
        };
        let plain = render_diagnostic_with_source(
            &diag,
            Some(src),
            Path::new("/work/demo"),
            None,
            TermProfile::plain(100),
        );
        assert!(plain.contains("--> crow.jsonc:3:14"), "{plain}");
        assert!(plain.contains("3 |   \"package\": \"Bad.Pkg\","), "{plain}");
        assert!(plain.contains("  |              ^^^^^^^^^"), "{plain}");
        assert!(
            plain.contains("= docs: https://crow.build/docs/reference/crow-jsonc"),
            "{plain}"
        );
    }

    #[test]
    fn strips_duplicate_code_prefix_when_parsing_json() {
        let v = crate::json::parse(
            r#"{"severity":"error","file":"App.kt","line":4,"column":5,"code":"CR1001","message":"[CR1001] 'count' is reactive"}"#,
        )
        .unwrap();
        let d = Diagnostic::from_json(&v).unwrap();
        assert_eq!(d.code.as_deref(), Some("CR1001"));
        assert_eq!(d.message, "'count' is reactive");
    }
}
