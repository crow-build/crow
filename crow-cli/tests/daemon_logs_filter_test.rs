//! Tests for Item 3 of Crow 0.1.1:
//! `crow daemon logs` filters project-tagged lines (`[<project>] ...`) by `-C <dir>` or the
//! current project, while keeping global (untagged) lines and showing all lines outside a project.

use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};

use crow_cli::cli;
use crow_cli::json::{self, JsonValue};

static SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_dir(tag: &str) -> PathBuf {
    let n = SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = PathBuf::from(format!("/tmp/crow-logs-{tag}-{}-{n}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn daemon_logs_filters_by_dash_c_and_current_project_while_keeping_global_lines() {
    let root = temp_dir("filter");
    let crow_home = root.join("crow-home");
    fs::create_dir_all(&crow_home).unwrap();

    let alpha = root.join("alpha-dir");
    fs::create_dir_all(alpha.join("src/main")).unwrap();
    fs::write(
        alpha.join("crow.jsonc"),
        r#"{ "name": "alpha-app", "package": "com.example.alpha" }"#,
    )
    .unwrap();

    let beta = root.join("beta-dir");
    fs::create_dir_all(&beta).unwrap();
    fs::write(
        beta.join("crow.toml"),
        "name = \"beta-app\"\npackage = \"com.example.beta\"\n",
    )
    .unwrap();

    let outside = root.join("no-project");
    fs::create_dir_all(&outside).unwrap();

    let log_content = [
        "CROW_DAEMON_READY:unix:/tmp/daemon.sock:pid=100",
        "[alpha-app] build/android (debug): ok (412 ms)",
        "[beta-app] crow dev: Home.kt: Reloaded 1 class(es)",
        "[alpha-app] crow dev: Counter.kt: Reloaded 1 class(es)",
        "[beta-app] build/test: ok (2/2, 500 ms)",
        "warning: global daemon notice",
        "[alpha-app] build/test: ok (3/3, 520 ms)",
    ]
    .join("\n")
        + "\n";
    fs::write(crow_home.join("daemon.log"), &log_content).unwrap();

    // 1. Explicit `-C <beta>` from an unrelated directory shows only beta-app + global lines.
    let cmd_beta = cli::parse_args(&["daemon", "logs", "-C", beta.to_str().unwrap()]).unwrap();
    let mut out = Vec::new();
    let mut err = Vec::new();
    let rc = crow_cli::execute(cmd_beta, &crow_home, &outside, &mut out, &mut err);
    assert_eq!(rc, 0);
    let beta_out = String::from_utf8(out).unwrap();
    assert!(
        beta_out.contains("CROW_DAEMON_READY"),
        "global line missing:\n{beta_out}"
    );
    assert!(
        beta_out.contains("warning: global daemon notice"),
        "global warning missing:\n{beta_out}"
    );
    assert!(
        beta_out.contains("[beta-app] crow dev:"),
        "beta line missing:\n{beta_out}"
    );
    assert!(
        beta_out.contains("[beta-app] build/test:"),
        "beta test line missing:\n{beta_out}"
    );
    assert!(
        !beta_out.contains("[alpha-app]"),
        "alpha lines must be filtered out:\n{beta_out}"
    );

    // 2. Running inside a subdirectory of `alpha` (no `-C`) automatically filters to `alpha-app`.
    let cmd_alpha = cli::parse_args(&["daemon", "logs"]).unwrap();
    let mut out2 = Vec::new();
    let mut err2 = Vec::new();
    let rc2 = crow_cli::execute(
        cmd_alpha,
        &crow_home,
        &alpha.join("src/main"),
        &mut out2,
        &mut err2,
    );
    assert_eq!(rc2, 0);
    let alpha_out = String::from_utf8(out2).unwrap();
    assert!(
        alpha_out.contains("CROW_DAEMON_READY"),
        "global line missing:\n{alpha_out}"
    );
    assert!(
        alpha_out.contains("[alpha-app] build/android"),
        "alpha line missing:\n{alpha_out}"
    );
    assert!(
        alpha_out.contains("[alpha-app] build/test"),
        "alpha test line missing:\n{alpha_out}"
    );
    assert!(
        !alpha_out.contains("[beta-app]"),
        "beta lines must be filtered out:\n{alpha_out}"
    );

    // 3. `--lines` applies AFTER filtering so `-n 2 -C beta` returns 2 beta/global lines, not 0.
    let cmd_beta_n2 = cli::parse_args(&[
        "daemon",
        "logs",
        "-C",
        beta.to_str().unwrap(),
        "-n",
        "2",
        "--json",
    ])
    .unwrap();
    let mut out3 = Vec::new();
    let mut err3 = Vec::new();
    let rc3 = crow_cli::execute(cmd_beta_n2, &crow_home, &outside, &mut out3, &mut err3);
    assert_eq!(rc3, 0);
    let parsed = json::parse(String::from_utf8(out3).unwrap().trim()).unwrap();
    let lines = parsed.get("lines").and_then(JsonValue::as_array).unwrap();
    assert_eq!(lines.len(), 2, "expected 2 filtered lines, got {lines:?}");
    assert_eq!(
        lines[0].as_str(),
        Some("[beta-app] build/test: ok (2/2, 500 ms)")
    );
    assert_eq!(lines[1].as_str(), Some("warning: global daemon notice"));

    // 4. Outside any Crow project without `-C` shows all lines unfiltered.
    let cmd_all = cli::parse_args(&["daemon", "logs"]).unwrap();
    let mut out4 = Vec::new();
    let mut err4 = Vec::new();
    let rc4 = crow_cli::execute(cmd_all, &crow_home, &outside, &mut out4, &mut err4);
    assert_eq!(rc4, 0);
    let all_out = String::from_utf8(out4).unwrap();
    assert!(
        all_out.contains("[alpha-app]"),
        "unfiltered logs should include alpha:\n{all_out}"
    );
    assert!(
        all_out.contains("[beta-app]"),
        "unfiltered logs should include beta:\n{all_out}"
    );

    let _ = fs::remove_dir_all(&root);
}
