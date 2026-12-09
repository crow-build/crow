//! Release binary size (< 1 MB) and startup latency (< 5 ms median) regression guard
//! (`docs/proposal/CLI.md`).
//!
//! Lives in its own integration test target so Cargo runs it without competing against parallel
//! Python PTY subprocesses.

use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

fn find_release_binary() -> Option<PathBuf> {
    if !cfg!(debug_assertions) {
        return Some(PathBuf::from(env!("CARGO_BIN_EXE_crow")));
    }
    let candidate = Path::new(env!("CARGO_MANIFEST_DIR")).join("target/release/crow");
    candidate.is_file().then_some(candidate)
}

#[test]
fn release_binary_under_1mb_and_version_starts_under_5ms() {
    let Some(bin) = find_release_binary() else {
        eprintln!(
            "note: target/release/crow not built yet; build release or run `cargo test --release` to assert <1 MB size and <5 ms startup"
        );
        return;
    };

    let size = fs::metadata(&bin)
        .expect("stat release crow binary")
        .len();
    assert!(
        size < 1_000_000,
        "release binary {} is {} bytes (must be under 1,000,000 bytes / 1 MB)",
        bin.display(),
        size
    );

    // Warm OS binary pages, then measure 15 runs and assert median < 5 ms.
    for _ in 0..3 {
        let st = Command::new(&bin)
            .arg("--version")
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .unwrap();
        assert!(st.success());
    }
    let mut samples = Vec::with_capacity(15);
    for _ in 0..15 {
        let t0 = Instant::now();
        let st = Command::new(&bin)
            .arg("--version")
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .unwrap();
        let dt = t0.elapsed();
        assert!(st.success());
        samples.push(dt);
    }
    samples.sort();
    let median = samples[samples.len() / 2];
    assert!(
        median < Duration::from_millis(5),
        "crow --version median startup was {:?} (samples: {:?}); budget is < 5 ms",
        median,
        samples
    );
}
