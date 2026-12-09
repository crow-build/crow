//! Slice 5 command fixes (docs/proposal/CLI.md, "Command fixes from the audit").

use crow_cli::cli;
use std::path::PathBuf;

fn temp_dir(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("crow-fixes-{tag}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn stopping_a_stopped_daemon_says_so_once() {
    let home = temp_dir("stop");
    let mut out = Vec::new();
    let mut err = Vec::new();
    let code = crow_cli::execute(
        cli::parse_args(&["daemon", "stop"]).unwrap(),
        &home,
        &home,
        &mut out,
        &mut err,
    );
    assert_eq!(code, 0);
    assert_eq!(
        String::from_utf8(out).unwrap(),
        "crow-daemon is already stopped\n"
    );
    assert!(err.is_empty(), "no extra detail without --verbose");
    let _ = std::fs::remove_dir_all(&home);
}
