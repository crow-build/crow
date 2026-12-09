//! Per-case `crow test` rendering (`docs/proposal/CLI.md` "Command fixes from the audit").
//!
//! Renders each test case with its status glyph, short class name, arrow separator (`›` / `>`),
//! method name, and duration (`  ✓ CounterTest › counts each tap  23ms`), prints failure messages
//! and source locations indented beneath failing cases, and ends with a single summary line.
//!
//! Pure functions over [`TermProfile`] for deterministic snapshot tests.

use crate::human;
use crate::json::JsonValue;
use crate::style::{visible_width, Style};
use crate::term::TermProfile;

/// Alignment column for per-case timings (matches `progress::STEP_TIME_COL`).
const CASE_TIME_COL: usize = 52;

/// Single test case outcome parsed from `build/test`'s `cases[]`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TestCase {
    pub class_name: String,
    pub method_name: String,
    pub passed: bool,
    pub skipped: bool,
    pub duration_ms: u64,
    pub failure_message: Option<String>,
    pub failure_location: Option<String>,
}

/// Structured `build/test` summary parsed from `crow-daemon`'s RPC result.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TestReport {
    pub ok: bool,
    pub passed: u64,
    pub failed: u64,
    pub skipped: u64,
    pub duration_ms: u64,
    pub cases: Vec<TestCase>,
}

impl TestReport {
    /// Parses a structured test report from `build/test`'s JSON result.
    /// Returns `None` if `cases` is absent (for minimal mock daemons in wire-protocol tests).
    pub fn from_json(result: &JsonValue) -> Option<Self> {
        let cases_arr = result.get("cases")?.as_array()?;
        let ok = result
            .get("ok")
            .and_then(JsonValue::as_bool)
            .unwrap_or(true);
        let passed = result
            .get("passed")
            .and_then(JsonValue::as_u64)
            .unwrap_or(0);
        let failed = result
            .get("failed")
            .and_then(JsonValue::as_u64)
            .unwrap_or(0);
        let skipped = result
            .get("skipped")
            .and_then(JsonValue::as_u64)
            .unwrap_or(0);
        let duration_ms = result
            .get("durationMs")
            .and_then(JsonValue::as_u64)
            .unwrap_or(0);

        let mut cases = Vec::with_capacity(cases_arr.len());
        for item in cases_arr {
            let Some(class_name) = item.get("className").and_then(JsonValue::as_str) else {
                continue;
            };
            let Some(method_name) = item.get("methodName").and_then(JsonValue::as_str) else {
                continue;
            };
            let c_passed = item
                .get("passed")
                .and_then(JsonValue::as_bool)
                .unwrap_or(false);
            let c_skipped = item
                .get("skipped")
                .and_then(JsonValue::as_bool)
                .unwrap_or(false);
            let c_dur = item
                .get("durationMs")
                .and_then(JsonValue::as_u64)
                .unwrap_or(0);
            let failure_message = item
                .get("failureMessage")
                .and_then(JsonValue::as_str)
                .filter(|s| !s.is_empty())
                .map(ToOwned::to_owned);
            let failure_location = item
                .get("failureLocation")
                .and_then(JsonValue::as_str)
                .filter(|s| !s.is_empty())
                .map(ToOwned::to_owned);
            cases.push(TestCase {
                class_name: class_name.to_string(),
                method_name: method_name.to_string(),
                passed: c_passed,
                skipped: c_skipped,
                duration_ms: c_dur,
                failure_message,
                failure_location,
            });
        }

        Some(Self {
            ok,
            passed,
            failed,
            skipped,
            duration_ms,
            cases,
        })
    }
}

/// Strips package prefix from a JVM class name (`com.example.CounterTest` -> `CounterTest`,
/// `com.example.Outer$Inner` -> `Outer.Inner`).
pub fn short_class_name(fq_name: &str) -> String {
    let base = fq_name.rsplit('.').next().unwrap_or(fq_name);
    base.replace('$', ".")
}

/// Renders one test case line (plus failure message and source location when failed).
pub fn render_test_case(case: &TestCase, profile: TermProfile) -> String {
    let st = Style::new(profile);
    let glyph = if case.skipped {
        st.warn_glyph()
    } else if case.passed {
        st.ok_glyph()
    } else {
        st.err_glyph()
    };
    let cls = short_class_name(&case.class_name);
    let sep = st.dim(st.glyphs.arrow);
    let name_plain = format!("{cls} {} {}", st.glyphs.arrow, case.method_name);
    let name_styled = if case.skipped {
        st.dim(&name_plain)
    } else if case.passed {
        format!("{} {sep} {}", st.dim(&cls), case.method_name)
    } else {
        format!(
            "{} {sep} {}",
            st.error(&cls),
            st.error_bold(&case.method_name)
        )
    };

    let time_plain = if case.skipped {
        "skipped".to_string()
    } else {
        human::format_duration_ms(case.duration_ms)
    };
    let time_styled = st.dim(&time_plain);

    let prefix_w = 2 + visible_width(&glyph) + 1;
    let max_cols = st.width().saturating_sub(1).max(20);
    let target_col = CASE_TIME_COL.min(max_cols);
    let name_w = name_plain.chars().count();
    let time_w = time_plain.chars().count();
    let used = prefix_w + name_w + time_w;
    let gap = if used + 2 <= target_col {
        target_col - used
    } else {
        2
    };

    let mut lines = Vec::new();
    let header = format!("  {glyph} {name_styled}{}{time_styled}", " ".repeat(gap));
    lines.push(header);

    if !case.passed && !case.skipped {
        if let Some(ref msg) = case.failure_message {
            for msg_line in msg.lines() {
                lines.push(format!("    {}", st.error(msg_line)));
            }
        }
        if let Some(ref loc) = case.failure_location {
            lines.push(format!("    {}", st.dim(&format!("at {loc}"))));
        }
    }

    lines.join("\n")
}

/// Renders the final single-line test summary (`  ✓ 3 passed  in 45ms` or
/// `  ✗ 1 failed, 2 passed  in 52ms`).
pub fn render_test_summary(report: &TestReport, profile: TermProfile) -> String {
    let st = Style::new(profile);
    let dur = st.dim(&format!(
        "in {}",
        human::format_duration_ms(report.duration_ms)
    ));

    if report.failed > 0 {
        let mut parts = vec![st.error_bold(&format!("{} failed", report.failed))];
        if report.passed > 0 {
            parts.push(format!("{} passed", report.passed));
        }
        if report.skipped > 0 {
            parts.push(st.dim(&format!("{} skipped", report.skipped)));
        }
        format!("  {} {}  {dur}", st.err_glyph(), parts.join(", "))
    } else if report.passed == 0 && report.skipped == 0 {
        format!("  {} No tests found  {dur}", st.warn_glyph())
    } else {
        let mut parts = vec![st.bold(&format!("{} passed", report.passed))];
        if report.skipped > 0 {
            parts.push(st.dim(&format!("{} skipped", report.skipped)));
        }
        format!("  {} {}  {dur}", st.ok_glyph(), parts.join(", "))
    }
}

/// Renders the full human `crow test` report (all cases in normal mode; only failing cases in
/// `--quiet` mode, followed by the summary line).
pub fn render_test_report(report: &TestReport, quiet: bool, profile: TermProfile) -> String {
    let mut sections = Vec::new();
    let visible_cases: Vec<&TestCase> = report
        .cases
        .iter()
        .filter(|c| !quiet || (!c.passed && !c.skipped))
        .collect();

    if !visible_cases.is_empty() {
        let case_lines: Vec<String> = visible_cases
            .into_iter()
            .map(|c| render_test_case(c, profile))
            .collect();
        sections.push(case_lines.join("\n"));
    }

    sections.push(render_test_summary(report, profile));
    sections.join("\n\n")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::style::strip_ansi;

    #[test]
    fn renders_passing_failing_and_skipped_cases_over_profiles() {
        let report = TestReport {
            ok: false,
            passed: 1,
            failed: 1,
            skipped: 1,
            duration_ms: 52,
            cases: vec![
                TestCase {
                    class_name: "com.example.demo.home.CounterTest".into(),
                    method_name: "counts each tap".into(),
                    passed: true,
                    skipped: false,
                    duration_ms: 23,
                    failure_message: None,
                    failure_location: None,
                },
                TestCase {
                    class_name: "com.example.demo.home.CounterTest".into(),
                    method_name: "rejects negative".into(),
                    passed: false,
                    skipped: false,
                    duration_ms: 4,
                    failure_message: Some("java.lang.AssertionError: expected 1 but was 0".into()),
                    failure_location: Some(
                        "src/test/kotlin/com/example/demo/home/CounterTest.kt:19".into(),
                    ),
                },
                TestCase {
                    class_name: "com.example.demo.home.CounterTest".into(),
                    method_name: "pending".into(),
                    passed: true,
                    skipped: true,
                    duration_ms: 0,
                    failure_message: None,
                    failure_location: None,
                },
            ],
        };

        let plain = render_test_report(&report, false, TermProfile::plain(80));
        assert!(plain.contains("✓ CounterTest › counts each tap"), "{plain}");
        assert!(plain.contains("23ms"), "{plain}");
        assert!(
            plain.contains("✗ CounterTest › rejects negative"),
            "{plain}"
        );
        assert!(
            plain.contains("AssertionError: expected 1 but was 0"),
            "{plain}"
        );
        assert!(
            plain.contains("at src/test/kotlin/com/example/demo/home/CounterTest.kt:19"),
            "{plain}"
        );
        assert!(plain.contains("! CounterTest › pending"), "{plain}");
        assert!(
            plain.contains("✗ 1 failed, 1 passed, 1 skipped  in 52ms"),
            "{plain}"
        );

        // Rich profile strips cleanly back to plain.
        let rich = render_test_report(&report, false, TermProfile::rich(80));
        assert!(rich.contains("\x1b[32m✓\x1b[0m"));
        assert!(rich.contains("\x1b[31m✗\x1b[0m"));
        assert_eq!(strip_ansi(&rich), plain);

        // ASCII profile uses `+`, `x`, `!`, `>`.
        let ascii = render_test_report(&report, false, TermProfile::ascii(80));
        assert!(ascii.contains("+ CounterTest > counts each tap"), "{ascii}");
        assert!(
            ascii.contains("x CounterTest > rejects negative"),
            "{ascii}"
        );
        assert!(ascii.contains("! CounterTest > pending"), "{ascii}");

        // Quiet mode shows only failures + summary.
        let quiet = render_test_report(&report, true, TermProfile::plain(80));
        assert!(
            !quiet.contains("counts each tap"),
            "quiet should hide passing cases:\n{quiet}"
        );
        assert!(
            quiet.contains("rejects negative"),
            "quiet must keep failing cases:\n{quiet}"
        );
        assert!(quiet.contains("1 failed, 1 passed, 1 skipped"), "{quiet}");
    }
}
