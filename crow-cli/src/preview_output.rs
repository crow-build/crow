//! Human-readable `crow preview --out` rendering (`docs/proposal/DX-TESTING-0.1.1.md §2.4`).
//!
//! Pure functions over [`TermProfile`] so output is deterministic across rich TTY, plain piped,
//! ASCII, and `--quiet` modes and can be verified with snapshot tests.

use crate::human;
use crate::json::JsonValue;
use crate::style::{visible_width, Style};
use crate::term::TermProfile;

const PREVIEW_TIME_COL: usize = 52;

/// One rendered preview entry parsed from `build/preview`'s `previews[]`.
#[derive(Debug, Clone, PartialEq)]
pub struct PreviewItem {
    pub function: String,
    pub name: String,
    pub width_dp: u64,
    pub height_dp: u64,
    pub width_px: u64,
    pub height_px: u64,
    pub dark_theme: bool,
    pub rtl: bool,
    pub font_scale: f64,
    pub png: String,
    pub tree: Option<String>,
    pub duration_ms: u64,
    pub ok: bool,
    pub error: Option<String>,
}

/// Structured `build/preview` summary parsed from `crow-daemon`'s RPC result.
#[derive(Debug, Clone, PartialEq)]
pub struct PreviewReport {
    pub ok: bool,
    pub duration_ms: u64,
    pub out_dir: String,
    pub previews: Vec<PreviewItem>,
}

impl PreviewReport {
    /// Parses a structured preview report from `build/preview`'s JSON result.
    pub fn from_json(result: &JsonValue) -> Option<Self> {
        let arr = result.get("previews")?.as_array()?;
        let ok = result
            .get("ok")
            .and_then(JsonValue::as_bool)
            .unwrap_or(true);
        let duration_ms = result
            .get("durationMs")
            .and_then(JsonValue::as_u64)
            .unwrap_or(0);
        let out_dir = result
            .get("outDir")
            .and_then(JsonValue::as_str)
            .unwrap_or("")
            .to_string();

        let mut previews = Vec::with_capacity(arr.len());
        for item in arr {
            let Some(function) = item.get("function").and_then(JsonValue::as_str) else {
                continue;
            };
            let name = item
                .get("name")
                .and_then(JsonValue::as_str)
                .unwrap_or("")
                .to_string();
            let width_dp = item
                .get("widthDp")
                .and_then(JsonValue::as_u64)
                .unwrap_or(390);
            let height_dp = item
                .get("heightDp")
                .and_then(JsonValue::as_u64)
                .unwrap_or(844);
            let width_px = item.get("widthPx").and_then(JsonValue::as_u64).unwrap_or(0);
            let height_px = item
                .get("heightPx")
                .and_then(JsonValue::as_u64)
                .unwrap_or(0);
            let dark_theme = item
                .get("darkTheme")
                .and_then(JsonValue::as_bool)
                .unwrap_or(false);
            let rtl = item
                .get("rtl")
                .and_then(JsonValue::as_bool)
                .unwrap_or(false);
            let font_scale = item
                .get("fontScale")
                .and_then(JsonValue::as_f64)
                .unwrap_or(1.0);
            let png = item
                .get("png")
                .and_then(JsonValue::as_str)
                .unwrap_or("")
                .to_string();
            let tree = item
                .get("tree")
                .and_then(JsonValue::as_str)
                .filter(|s| !s.is_empty())
                .map(ToOwned::to_owned);
            let item_dur = item
                .get("durationMs")
                .and_then(JsonValue::as_u64)
                .unwrap_or(0);
            let item_ok = item.get("ok").and_then(JsonValue::as_bool).unwrap_or(true);
            let error = item
                .get("error")
                .and_then(JsonValue::as_str)
                .filter(|s| !s.is_empty())
                .map(ToOwned::to_owned);
            previews.push(PreviewItem {
                function: function.to_string(),
                name,
                width_dp,
                height_dp,
                width_px,
                height_px,
                dark_theme,
                rtl,
                font_scale,
                png,
                tree,
                duration_ms: item_dur,
                ok: item_ok,
                error,
            });
        }

        Some(Self {
            ok,
            duration_ms,
            out_dir,
            previews,
        })
    }
}

/// Shortens `com.example.app.AppKt.AppPreview` to `AppPreview`.
pub fn short_function_name(fq_fn: &str) -> &str {
    fq_fn.rsplit('.').next().unwrap_or(fq_fn)
}

/// Renders one preview line (plus indented error lines on failure).
pub fn render_preview_item(item: &PreviewItem, profile: TermProfile) -> String {
    let st = Style::new(profile);
    let glyph = if item.ok {
        st.ok_glyph()
    } else {
        st.err_glyph()
    };
    let fn_short = short_function_name(&item.function);
    let x_sep = if profile.utf8 { "×" } else { "x" };
    let dims = format!("{}dp{x_sep}{}dp", item.width_dp, item.height_dp);
    let label_plain = if item.name.is_empty() {
        format!("{fn_short} ({dims})")
    } else {
        format!("{fn_short} {} {} ({dims})", st.glyphs.arrow, item.name)
    };
    let label_styled = if item.ok {
        if item.name.is_empty() {
            format!("{fn_short} {}", st.dim(&format!("({dims})")))
        } else {
            format!(
                "{} {} {} {}",
                st.dim(fn_short),
                st.dim(st.glyphs.arrow),
                item.name,
                st.dim(&format!("({dims})")),
            )
        }
    } else {
        st.error_bold(&label_plain)
    };

    let time_plain = human::format_duration_ms(item.duration_ms);
    let time_styled = st.dim(&time_plain);

    let prefix_w = 2 + visible_width(&glyph) + 1;
    let max_cols = st.width().saturating_sub(1).max(20);
    let target_col = PREVIEW_TIME_COL.min(max_cols);
    let used = prefix_w + label_plain.chars().count() + time_plain.chars().count();
    let gap = if used + 2 <= target_col {
        target_col - used
    } else {
        2
    };

    let mut lines = Vec::new();
    let path_suffix = if item.ok && !item.png.is_empty() {
        format!("  {}", st.dim(&item.png))
    } else {
        String::new()
    };
    lines.push(format!(
        "  {glyph} {label_styled}{}{time_styled}{path_suffix}",
        " ".repeat(gap)
    ));
    if !item.ok {
        if let Some(ref err) = item.error {
            for err_line in err.lines() {
                lines.push(format!("    {}", st.error(err_line)));
            }
        }
    }
    lines.join("\n")
}

/// Renders the final single-line preview summary.
pub fn render_preview_summary(report: &PreviewReport, profile: TermProfile) -> String {
    let st = Style::new(profile);
    let dur = st.dim(&format!(
        "in {}",
        human::format_duration_ms(report.duration_ms)
    ));
    let ok_count = report.previews.iter().filter(|p| p.ok).count();
    let fail_count = report.previews.iter().filter(|p| !p.ok).count();
    let noun = if ok_count == 1 { "preview" } else { "previews" };

    if fail_count > 0 || !report.ok {
        let mut parts = vec![st.error_bold(&format!("{fail_count} failed"))];
        if ok_count > 0 {
            parts.push(format!("{ok_count} rendered"));
        }
        format!("  {} {}  {dur}", st.err_glyph(), parts.join(", "))
    } else if report.out_dir.is_empty() {
        format!(
            "  {} {}  {dur}",
            st.ok_glyph(),
            st.bold(&format!("Rendered {ok_count} {noun}"))
        )
    } else {
        format!(
            "  {} {} {}  {dur}",
            st.ok_glyph(),
            st.bold(&format!("Rendered {ok_count} {noun}")),
            st.dim(&format!("to {}", report.out_dir)),
        )
    }
}

/// Renders the full human `crow preview --out` report.
pub fn render_preview_report(report: &PreviewReport, quiet: bool, profile: TermProfile) -> String {
    let mut sections = Vec::new();
    let visible: Vec<&PreviewItem> = report.previews.iter().filter(|p| !quiet || !p.ok).collect();
    if !visible.is_empty() {
        let lines: Vec<String> = visible
            .into_iter()
            .map(|p| render_preview_item(p, profile))
            .collect();
        sections.push(lines.join("\n"));
    }
    sections.push(render_preview_summary(report, profile));
    sections.join("\n\n")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::style::strip_ansi;

    #[test]
    fn renders_preview_items_and_summary_across_profiles() {
        let report = PreviewReport {
            ok: true,
            duration_ms: 3620,
            out_dir: "build/previews".into(),
            previews: vec![
                PreviewItem {
                    function: "com.example.app.AppKt.AppPreview".into(),
                    name: "Light · Phone".into(),
                    width_dp: 390,
                    height_dp: 844,
                    width_px: 1024,
                    height_px: 2216,
                    dark_theme: false,
                    rtl: false,
                    font_scale: 1.0,
                    png: "build/previews/AppPreview__light-phone.png".into(),
                    tree: None,
                    duration_ms: 28,
                    ok: true,
                    error: None,
                },
                PreviewItem {
                    function: "com.example.app.AppKt.AppPreview".into(),
                    name: "Dark · Phone".into(),
                    width_dp: 390,
                    height_dp: 844,
                    width_px: 1024,
                    height_px: 2216,
                    dark_theme: true,
                    rtl: false,
                    font_scale: 1.0,
                    png: "build/previews/AppPreview__dark-phone.png".into(),
                    tree: None,
                    duration_ms: 24,
                    ok: true,
                    error: None,
                },
            ],
        };

        let plain = render_preview_report(&report, false, TermProfile::plain(100));
        assert!(
            plain.contains("✓ AppPreview › Light · Phone (390dp×844dp)"),
            "{plain}"
        );
        assert!(
            plain.contains("build/previews/AppPreview__light-phone.png"),
            "{plain}"
        );
        assert!(
            plain.contains("✓ Rendered 2 previews to build/previews  in 3.6s"),
            "{plain}"
        );

        let rich = render_preview_report(&report, false, TermProfile::rich(100));
        assert_eq!(strip_ansi(&rich), plain);

        let ascii = render_preview_report(&report, false, TermProfile::ascii(100));
        assert!(
            ascii.contains("+ AppPreview > Light · Phone (390dpx844dp)"),
            "{ascii}"
        );

        let quiet = render_preview_report(&report, true, TermProfile::plain(100));
        assert!(!quiet.contains("Light · Phone"), "{quiet}");
        assert!(quiet.contains("Rendered 2 previews"), "{quiet}");
    }
}
