//! Unified structured error model shared across CLI parse errors, local failures, and daemon RPC
//! failures (`docs/proposal/CLI.md`).
//!
//! Every `--json` failure emits the exact same envelope:
//! `{"ok":false,"error":{"kind":"...","message":"...","help":"..."}}`.

use crate::json::{JsonObjectBuilder, JsonValue};
use crate::term::{EXIT_FAILED, EXIT_INTERRUPTED, EXIT_USAGE};

/// A user-facing CLI or daemon error carrying what happened, an optional actionable fix, an
/// optional documentation URL, and the process exit code.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CliError {
    pub kind: String,
    pub message: String,
    pub help: Option<String>,
    pub docs: Option<String>,
    pub exit_code: i32,
}

impl CliError {
    pub fn new(kind: impl Into<String>, message: impl Into<String>) -> Self {
        Self {
            kind: kind.into(),
            message: message.into(),
            help: None,
            docs: None,
            exit_code: EXIT_FAILED,
        }
    }

    pub fn usage(message: impl Into<String>) -> Self {
        Self {
            kind: "usage".into(),
            message: message.into(),
            help: None,
            docs: None,
            exit_code: EXIT_USAGE,
        }
    }

    pub fn interrupted() -> Self {
        Self {
            kind: "interrupted".into(),
            message: "Cancelled".into(),
            help: None,
            docs: None,
            exit_code: EXIT_INTERRUPTED,
        }
    }

    pub fn with_help(mut self, help: impl Into<String>) -> Self {
        let h = help.into();
        if !h.is_empty() {
            self.help = Some(h);
        }
        self
    }

    pub fn with_docs(mut self, docs: impl Into<String>) -> Self {
        let d = docs.into();
        if !d.is_empty() {
            self.docs = Some(d);
        }
        self
    }

    pub fn with_exit_code(mut self, code: i32) -> Self {
        self.exit_code = code;
        self
    }

    /// Serializes the inner `"error"` object: `{"kind":...,"message":...,"help":...,"docs":...}`.
    pub fn to_error_object(&self) -> JsonValue {
        JsonObjectBuilder::new()
            .str_field("kind", &self.kind)
            .str_field("message", &self.message)
            .opt_str_field("help", self.help.as_deref())
            .opt_str_field("docs", self.docs.as_deref())
            .build()
    }

    /// Serializes the full JSON failure envelope: `{"ok":false,"error":{...}}`.
    pub fn to_json_envelope(&self) -> JsonValue {
        JsonObjectBuilder::new()
            .bool_field("ok", false)
            .field("error", self.to_error_object())
            .build()
    }

    /// Converts a JSON-RPC 2.0 error from `crow-daemon` into a unified [`CliError`], unwrapping
    /// structured daemon `data` (`kind`, `message`, `help`, `docs`, `exitCode`) when present.
    pub fn from_rpc_error(code: i64, message: String, data: Option<&JsonValue>) -> Self {
        let exit_code = data
            .and_then(|d| d.get("exitCode"))
            .and_then(JsonValue::as_i64)
            .and_then(|n| i32::try_from(n).ok())
            .filter(|&n| n != 0)
            .unwrap_or(EXIT_FAILED);

        let kind = data
            .and_then(|d| d.get("kind"))
            .and_then(JsonValue::as_str)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned)
            .unwrap_or_else(|| match code {
                -32700 => "parse_error".into(),
                -32600 => "invalid_request".into(),
                -32601 => "method_not_found".into(),
                -32602 => "invalid_params".into(),
                _ => "daemon_error".into(),
            });

        let resolved_message = data
            .and_then(|d| d.get("message"))
            .and_then(JsonValue::as_str)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned)
            .unwrap_or(message);

        let help = data
            .and_then(|d| d.get("help"))
            .and_then(JsonValue::as_str)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned);

        let docs = data
            .and_then(|d| d.get("docs"))
            .and_then(JsonValue::as_str)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned);

        Self {
            kind,
            message: resolved_message,
            help,
            docs,
            exit_code,
        }
    }
}

/// Ensures any daemon JSON result adheres to the CLI JSON contract:
/// - Always includes `"ok"` (`true` when `exit_code == 0`, `false` otherwise).
/// - When `ok == false`, always includes `"error": {"kind": ..., "message": ...}`.
pub fn normalize_daemon_json_result(result: JsonValue, exit_code: i32) -> JsonValue {
    let ok = exit_code == 0;
    let mut entries = match result {
        JsonValue::Object(entries) => entries,
        other => vec![("result".into(), other)],
    };

    if !entries.iter().any(|(k, _)| k == "ok") {
        entries.insert(0, ("ok".into(), JsonValue::Bool(ok)));
    }

    if !ok {
        let has_structured_error =
            entries
                .iter()
                .rev()
                .find(|(k, _)| k == "error")
                .map_or(false, |(_, v)| {
                    v.as_object().is_some()
                        && v.get("kind").and_then(JsonValue::as_str).is_some()
                        && v.get("message").and_then(JsonValue::as_str).is_some()
                });

        if !has_structured_error {
            let fallback_msg = entries
                .iter()
                .rev()
                .find(|(k, _)| k == "error")
                .and_then(|(_, v)| v.as_str())
                .or_else(|| {
                    entries
                        .iter()
                        .rev()
                        .find(|(k, _)| k == "output")
                        .and_then(|(_, v)| v.as_str())
                })
                .unwrap_or("Command failed")
                .to_string();
            entries.retain(|(k, _)| k != "error");
            let err_obj = CliError::new("command_failed", fallback_msg).to_error_object();
            entries.push(("error".into(), err_obj));
        }
    } else {
        // Omit null error field on successful responses for clean envelopes.
        entries.retain(|(k, v)| !(k == "error" && v.is_null()));
    }

    JsonValue::Object(entries)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::json;

    #[test]
    fn json_envelope_has_ok_false_and_error_object() {
        let err = CliError::usage("Unknown command 'buidl'")
            .with_help("Did you mean 'crow build'?")
            .with_docs("https://crow.build/docs/cli");
        let val = err.to_json_envelope();
        let parsed = json::parse(&val.to_json_string()).unwrap();
        assert_eq!(parsed.get("ok").and_then(JsonValue::as_bool), Some(false));
        let inner = parsed.get("error").unwrap();
        assert_eq!(inner.get("kind").and_then(JsonValue::as_str), Some("usage"));
        assert_eq!(
            inner.get("message").and_then(JsonValue::as_str),
            Some("Unknown command 'buidl'")
        );
        assert_eq!(
            inner.get("help").and_then(JsonValue::as_str),
            Some("Did you mean 'crow build'?")
        );
        assert_eq!(
            inner.get("docs").and_then(JsonValue::as_str),
            Some("https://crow.build/docs/cli")
        );
    }

    #[test]
    fn unwraps_daemon_rpc_error_envelope() {
        let data = JsonObjectBuilder::new()
            .str_field("kind", "no_manifest")
            .str_field("message", "No crow.jsonc found")
            .str_field("help", "Run 'crow new <name>' to create a project.")
            .int_field("exitCode", 1)
            .build();
        let err = CliError::from_rpc_error(-32000, "raw".into(), Some(&data));
        assert_eq!(err.kind, "no_manifest");
        assert_eq!(err.message, "No crow.jsonc found");
        assert_eq!(
            err.help.as_deref(),
            Some("Run 'crow new <name>' to create a project.")
        );
        assert_eq!(err.exit_code, 1);
    }

    #[test]
    fn normalizes_legacy_daemon_results() {
        let raw = JsonObjectBuilder::new()
            .int_field("exitCode", 1)
            .str_field("error", "compile failed")
            .build();
        let norm = normalize_daemon_json_result(raw, 1);
        assert_eq!(norm.get("ok").and_then(JsonValue::as_bool), Some(false));
        let err = norm.get("error").unwrap();
        assert_eq!(
            err.get("kind").and_then(JsonValue::as_str),
            Some("command_failed")
        );
        assert_eq!(
            err.get("message").and_then(JsonValue::as_str),
            Some("compile failed")
        );
    }
}
