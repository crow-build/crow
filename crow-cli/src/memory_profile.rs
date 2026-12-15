//! Host/container memory detection, small-machine profile selection, and pinned `crow-daemon`
//! JVM flags (`docs/proposal/AGENTIC-CLOUD.md §5.4`).
//!
//! Reads cgroup v2 `memory.max`, cgroup v1 `memory.limit_in_bytes`, and `/proc/meminfo` `MemTotal`,
//! taking the smallest positive finite value. Hosts at or below 2.5 GiB select the `small` profile
//! (with 1 GiB and 2 GiB tiers). `CROW_MEMORY_PROFILE` overrides auto-detection.

use std::env;
use std::fs;
use std::path::Path;
use std::time::Duration;

/// 2.5 GiB threshold below or at which the `small` memory profile activates.
pub const SMALL_THRESHOLD_BYTES: u64 = 2_684_354_560; // 2560 MiB

/// 1.5 GiB threshold separating the 1 GiB and 2 GiB tiers inside `small`.
pub const ONE_GIB_TIER_THRESHOLD_BYTES: u64 = 1_610_612_736; // 1536 MiB

/// Values at or above 1 PiB in cgroup v1 `memory.limit_in_bytes` represent "unlimited".
const UNLIMITED_SENTINEL_BYTES: u64 = 1u64 << 50;

/// Daemon spawn timeout under `standard` profile.
pub const STANDARD_SPAWN_WAIT_TIMEOUT: Duration = Duration::from_secs(20);

/// Longer daemon spawn timeout under `small` profile (shared/throttled CPUs boot JVMs slowly).
pub const SMALL_SPAWN_WAIT_TIMEOUT: Duration = Duration::from_secs(60);

/// Active memory profile for `crow-daemon` and its forked workers.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MemoryProfile {
    Standard,
    Small1G,
    Small2G,
}

impl MemoryProfile {
    pub fn is_small(self) -> bool {
        matches!(self, Self::Small1G | Self::Small2G)
    }

    pub fn label(self) -> &'static str {
        match self {
            Self::Standard => "standard",
            Self::Small1G => "small (1 GiB tier)",
            Self::Small2G => "small (2 GiB tier)",
        }
    }

    pub fn env_value(self) -> &'static str {
        match self {
            Self::Standard => "standard",
            Self::Small1G => "small-1g",
            Self::Small2G => "small-2g",
        }
    }

    /// Spawn wait timeout for `crow-daemon` startup.
    pub fn spawn_wait_timeout(self) -> Duration {
        if self.is_small() {
            SMALL_SPAWN_WAIT_TIMEOUT
        } else {
            STANDARD_SPAWN_WAIT_TIMEOUT
        }
    }

    /// Pinned JVM flags passed to `java` when spawning `crow-daemon`.
    pub fn daemon_jvm_flags(self) -> Vec<&'static str> {
        match self {
            Self::Standard => vec!["-Dcrow.memory.profile=standard"],
            Self::Small1G => vec![
                "-XX:+UseSerialGC",
                "-Xmx320m",
                "-XX:MaxMetaspaceSize=128m",
                "-XX:ReservedCodeCacheSize=64m",
                "-Xss512k",
                "-XX:CICompilerCount=2",
                "-Dcrow.memory.profile=small",
                "-Dcrow.memory.tier=1g",
            ],
            Self::Small2G => vec![
                "-XX:+UseSerialGC",
                "-Xmx512m",
                "-XX:MaxMetaspaceSize=160m",
                "-XX:ReservedCodeCacheSize=96m",
                "-Xss512k",
                "-XX:CICompilerCount=2",
                "-Dcrow.memory.profile=small",
                "-Dcrow.memory.tier=2g",
            ],
        }
    }
}

/// Detected host memory and swap snapshot.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct HostMemoryInfo {
    pub limit_bytes: Option<u64>,
    pub swap_total_bytes: Option<u64>,
    pub profile: MemoryProfile,
}

/// Detects the current host's memory profile from `CROW_MEMORY_PROFILE`, cgroup v2/v1, and
/// `/proc/meminfo`.
pub fn detect_host_memory() -> HostMemoryInfo {
    let override_env = env::var("CROW_MEMORY_PROFILE").ok();
    detect_from_paths(
        override_env.as_deref(),
        Path::new("/sys/fs/cgroup/memory.max"),
        Path::new("/sys/fs/cgroup/memory/memory.limit_in_bytes"),
        Path::new("/proc/meminfo"),
    )
}

/// Pure testable detection over explicit file paths and an optional override string.
pub fn detect_from_paths(
    override_env: Option<&str>,
    cgroup_v2: &Path,
    cgroup_v1: &Path,
    meminfo: &Path,
) -> HostMemoryInfo {
    let mut candidates = Vec::with_capacity(3);
    if let Some(v) = parse_cgroup_limit_file(cgroup_v2) {
        candidates.push(v);
    }
    if let Some(v) = parse_cgroup_limit_file(cgroup_v1) {
        candidates.push(v);
    }
    let (mem_total, swap_total) = parse_meminfo_file(meminfo);
    if let Some(v) = mem_total {
        candidates.push(v);
    }
    let limit_bytes = candidates.into_iter().min();
    let profile = resolve_profile(override_env, limit_bytes);
    HostMemoryInfo {
        limit_bytes,
        swap_total_bytes: swap_total,
        profile,
    }
}

/// Resolves the [`MemoryProfile`] given an optional `CROW_MEMORY_PROFILE` override and detected
/// memory limit in bytes.
pub fn resolve_profile(override_env: Option<&str>, limit_bytes: Option<u64>) -> MemoryProfile {
    if let Some(raw) = override_env.map(str::trim).filter(|s| !s.is_empty()) {
        match raw.to_ascii_lowercase().as_str() {
            "standard" | "default" | "off" => return MemoryProfile::Standard,
            "small-1g" | "1g" => return MemoryProfile::Small1G,
            "small-2g" | "2g" => return MemoryProfile::Small2G,
            "small" => {
                return match limit_bytes {
                    Some(b) if b <= ONE_GIB_TIER_THRESHOLD_BYTES => MemoryProfile::Small1G,
                    _ => MemoryProfile::Small2G,
                };
            }
            _ => {}
        }
    }
    match limit_bytes {
        Some(b) if b > 0 && b <= ONE_GIB_TIER_THRESHOLD_BYTES => MemoryProfile::Small1G,
        Some(b) if b > 0 && b <= SMALL_THRESHOLD_BYTES => MemoryProfile::Small2G,
        _ => MemoryProfile::Standard,
    }
}

pub fn parse_cgroup_limit_file(path: &Path) -> Option<u64> {
    let content = fs::read_to_string(path).ok()?;
    parse_cgroup_limit_str(&content)
}

pub fn parse_cgroup_limit_str(raw: &str) -> Option<u64> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("max") {
        return None;
    }
    let val = trimmed.parse::<u64>().ok()?;
    if val == 0 || val >= UNLIMITED_SENTINEL_BYTES {
        return None;
    }
    Some(val)
}

pub fn parse_meminfo_file(path: &Path) -> (Option<u64>, Option<u64>) {
    let Ok(content) = fs::read_to_string(path) else {
        return (None, None);
    };
    parse_meminfo_str(&content)
}

pub fn parse_meminfo_str(raw: &str) -> (Option<u64>, Option<u64>) {
    let mut mem_total = None;
    let mut swap_total = None;
    for line in raw.lines() {
        if let Some(rest) = line.strip_prefix("MemTotal:") {
            if let Some(kb) = rest.split_whitespace().next().and_then(|s| s.parse::<u64>().ok()) {
                if kb > 0 {
                    mem_total = Some(kb.saturating_mul(1024));
                }
            }
        } else if let Some(rest) = line.strip_prefix("SwapTotal:") {
            if let Some(kb) = rest.split_whitespace().next().and_then(|s| s.parse::<u64>().ok()) {
                swap_total = Some(kb.saturating_mul(1024));
            }
        }
    }
    (mem_total, swap_total)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resolves_tiers_and_override_correctly() {
        assert_eq!(resolve_profile(None, Some(1024 * 1024 * 1024)), MemoryProfile::Small1G);
        assert_eq!(resolve_profile(None, Some(1536 * 1024 * 1024)), MemoryProfile::Small1G);
        assert_eq!(resolve_profile(None, Some(2048 * 1024 * 1024)), MemoryProfile::Small2G);
        assert_eq!(resolve_profile(None, Some(2560 * 1024 * 1024)), MemoryProfile::Small2G);
        assert_eq!(resolve_profile(None, Some(2561 * 1024 * 1024)), MemoryProfile::Standard);
        assert_eq!(resolve_profile(None, None), MemoryProfile::Standard);

        assert_eq!(resolve_profile(Some("standard"), Some(512 * 1024 * 1024)), MemoryProfile::Standard);
        assert_eq!(resolve_profile(Some("small-1g"), Some(16 * 1024 * 1024 * 1024)), MemoryProfile::Small1G);
        assert_eq!(resolve_profile(Some("small-2g"), Some(16 * 1024 * 1024 * 1024)), MemoryProfile::Small2G);
        assert_eq!(resolve_profile(Some("small"), Some(1024 * 1024 * 1024)), MemoryProfile::Small1G);
        assert_eq!(resolve_profile(Some("small"), Some(8 * 1024 * 1024 * 1024)), MemoryProfile::Small2G);
    }

    #[test]
    fn picks_smallest_limit_across_cgroup_v2_v1_and_meminfo() {
        let dir = std::env::temp_dir().join(format!("crow-mem-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let cg2 = dir.join("memory.max");
        let cg1 = dir.join("memory.limit_in_bytes");
        let meminfo = dir.join("meminfo");

        fs::write(&cg2, "max\n").unwrap();
        fs::write(&cg1, format!("{}\n", 2u64 * 1024 * 1024 * 1024)).unwrap();
        fs::write(&meminfo, "MemTotal:       16384000 kB\nSwapTotal:             0 kB\n").unwrap();

        let info = detect_from_paths(None, &cg2, &cg1, &meminfo);
        assert_eq!(info.limit_bytes, Some(2u64 * 1024 * 1024 * 1024));
        assert_eq!(info.swap_total_bytes, Some(0));
        assert_eq!(info.profile, MemoryProfile::Small2G);

        // cgroup v2 smaller than v1 wins
        fs::write(&cg2, format!("{}\n", 1024u64 * 1024 * 1024)).unwrap();
        let info2 = detect_from_paths(None, &cg2, &cg1, &meminfo);
        assert_eq!(info2.limit_bytes, Some(1024u64 * 1024 * 1024));
        assert_eq!(info2.profile, MemoryProfile::Small1G);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn pins_daemon_jvm_flags_and_spawn_timeout() {
        assert_eq!(
            MemoryProfile::Small1G.daemon_jvm_flags(),
            vec![
                "-XX:+UseSerialGC",
                "-Xmx320m",
                "-XX:MaxMetaspaceSize=128m",
                "-XX:ReservedCodeCacheSize=64m",
                "-Xss512k",
                "-XX:CICompilerCount=2",
                "-Dcrow.memory.profile=small",
                "-Dcrow.memory.tier=1g",
            ]
        );
        assert_eq!(
            MemoryProfile::Small2G.daemon_jvm_flags(),
            vec![
                "-XX:+UseSerialGC",
                "-Xmx512m",
                "-XX:MaxMetaspaceSize=160m",
                "-XX:ReservedCodeCacheSize=96m",
                "-Xss512k",
                "-XX:CICompilerCount=2",
                "-Dcrow.memory.profile=small",
                "-Dcrow.memory.tier=2g",
            ]
        );
        assert_eq!(MemoryProfile::Standard.daemon_jvm_flags(), vec!["-Dcrow.memory.profile=standard"]);
        assert!(MemoryProfile::Small1G.spawn_wait_timeout() > MemoryProfile::Standard.spawn_wait_timeout());
        assert!(MemoryProfile::Small2G.spawn_wait_timeout() > MemoryProfile::Standard.spawn_wait_timeout());
    }
}
