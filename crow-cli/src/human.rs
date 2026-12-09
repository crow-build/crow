//! Human-friendly formatting helpers for durations, byte sizes, and paths (`docs/proposal/CLI.md`).
//!
//! - Times: `12ms`, `0.2s`, `0.9s`, `1.9s`, `1m 04s`
//! - Sizes: `512 B`, `1.4 KB`, `3.1 MB`, `1.2 GB`
//! - Paths: relative to `cwd` when inside it, `~/...` when inside `$HOME`, otherwise verbatim.

use std::env;
use std::path::{Path, PathBuf};
use std::time::Duration;

/// Formats a [`Duration`] into the concise CLI style (`12ms`, `0.9s`, `1m 04s`).
pub fn format_duration(d: Duration) -> String {
    format_duration_ms(d.as_millis() as u64)
}

/// Formats a millisecond count into the concise CLI style:
/// - `0..100 ms`: `12ms`
/// - `100 ms .. <60 s`: `0.2s`, `0.9s`, `1.9s`, `59.9s`
/// - `60 s .. <1 h`: `1m 04s`
/// - `>= 1 h`: `1h 02m 03s`
pub fn format_duration_ms(ms: u64) -> String {
    if ms < 100 {
        return format!("{ms}ms");
    }
    // Round to nearest tenth of a second to avoid displaying `60.0s`.
    let tenths = (ms + 50) / 100;
    if tenths < 600 {
        return format!("{}.{}s", tenths / 10, tenths % 10);
    }
    let total_secs = (ms + 500) / 1000;
    let hours = total_secs / 3600;
    let mins = (total_secs % 3600) / 60;
    let secs = total_secs % 60;
    if hours > 0 {
        format!("{hours}h {mins:02}m {secs:02}s")
    } else {
        format!("{mins}m {secs:02}s")
    }
}

/// Formats a byte count into a readable size (`0 B`, `512 B`, `1.0 KB`, `3.1 MB`, `1.2 GB`).
///
/// Decimal units (1 KB = 1,000 bytes), so the labels mean what they say and sizes match what macOS
/// and Android Studio show for the same APK.
pub fn format_size(bytes: u64) -> String {
    const KB: f64 = 1_000.0;
    const MB: f64 = 1_000_000.0;
    const GB: f64 = 1_000_000_000.0;

    let b = bytes as f64;
    if b < KB {
        format!("{bytes} B")
    } else if b < MB {
        format!("{:.1} KB", b / KB)
    } else if b < GB {
        format!("{:.1} MB", b / MB)
    } else {
        format!("{:.1} GB", b / GB)
    }
}

/// Formats `path` relative to `cwd` when inside `cwd`, else home-shortened (`~/...`) when inside
/// `home`, else its full display path.
///
/// Pure function (performs no filesystem I/O) so output is deterministic in tests.
pub fn format_path(path: &Path, cwd: &Path, home: Option<&Path>) -> String {
    if let Ok(rel) = path.strip_prefix(cwd) {
        if rel.as_os_str().is_empty() {
            return ".".to_string();
        }
        return rel.display().to_string();
    }
    format_home_path(path, home)
}

/// Shortens `path` with `~` when inside `home`, otherwise returns `path` unchanged.
pub fn format_home_path(path: &Path, home: Option<&Path>) -> String {
    if let Some(h) = home {
        if !h.as_os_str().is_empty() {
            if let Ok(rel) = path.strip_prefix(h) {
                if rel.as_os_str().is_empty() {
                    return "~".to_string();
                }
                return format!("~/{}", rel.display());
            }
        }
    }
    path.display().to_string()
}

/// Resolves the user's home directory from `HOME` or `USERPROFILE`.
pub fn home_dir() -> Option<PathBuf> {
    env::var("HOME")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .or_else(|| {
            env::var("USERPROFILE")
                .ok()
                .filter(|s| !s.trim().is_empty())
        })
        .map(PathBuf::from)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn formats_durations_per_spec() {
        assert_eq!(format_duration_ms(0), "0ms");
        assert_eq!(format_duration_ms(12), "12ms");
        assert_eq!(format_duration_ms(99), "99ms");
        assert_eq!(format_duration_ms(100), "0.1s");
        assert_eq!(format_duration_ms(200), "0.2s");
        assert_eq!(format_duration_ms(900), "0.9s");
        assert_eq!(format_duration_ms(1_900), "1.9s");
        assert_eq!(format_duration_ms(59_949), "59.9s");
        assert_eq!(format_duration_ms(59_950), "1m 00s");
        assert_eq!(format_duration_ms(64_000), "1m 04s");
        assert_eq!(format_duration_ms(3_723_000), "1h 02m 03s");
        assert_eq!(format_duration(Duration::from_millis(340)), "0.3s");
    }

    #[test]
    fn formats_sizes_per_spec() {
        assert_eq!(format_size(0), "0 B");
        assert_eq!(format_size(512), "512 B");
        assert_eq!(format_size(999), "999 B");
        assert_eq!(format_size(1_000), "1.0 KB");
        assert_eq!(format_size(1_500), "1.5 KB");
        assert_eq!(format_size(3_100_000), "3.1 MB");
        assert_eq!(format_size(1_000_000_000), "1.0 GB");
    }

    #[test]
    fn formats_paths_relative_then_home_then_absolute() {
        let home = Path::new("/home/dev");
        let cwd = Path::new("/home/dev/projects/demo");

        // Inside cwd -> relative
        assert_eq!(
            format_path(Path::new("/home/dev/projects/demo"), cwd, Some(home)),
            "."
        );
        assert_eq!(
            format_path(
                Path::new("/home/dev/projects/demo/.crow/build/android/debug/app-debug.apk"),
                cwd,
                Some(home)
            ),
            ".crow/build/android/debug/app-debug.apk"
        );

        // Outside cwd, inside home -> ~/...
        assert_eq!(
            format_path(Path::new("/home/dev/.crow/daemon.log"), cwd, Some(home)),
            "~/.crow/daemon.log"
        );
        assert_eq!(format_path(Path::new("/home/dev"), cwd, Some(home)), "~");

        // Outside both -> absolute
        assert_eq!(
            format_path(
                Path::new("/opt/android-sdk/platform-tools/adb"),
                cwd,
                Some(home)
            ),
            "/opt/android-sdk/platform-tools/adb"
        );

        // Home-only shortening
        assert_eq!(
            format_home_path(Path::new("/home/dev/.crow/daemon.log"), Some(home)),
            "~/.crow/daemon.log"
        );
    }
}
