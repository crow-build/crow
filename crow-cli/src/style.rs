//! Semantic terminal palette, UTF-8/ASCII glyphs, ANSI-aware width & truncation, and unified error
//! rendering (`docs/proposal/CLI.md`).
//!
//! All rendering functions are pure over [`TermProfile`], enabling deterministic snapshot tests for
//! color, non-color, UTF-8, ASCII, and narrow terminals.

use crate::error::CliError;
use crate::term::TermProfile;

/// Glyph set adapted to UTF-8 or ASCII fallback terminals.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Glyphs {
    pub ok: &'static str,
    pub err: &'static str,
    pub warn: &'static str,
    pub spinner: &'static [&'static str],
    pub ellipsis: &'static str,
    pub rail_top: &'static str,
    pub rail_bar: &'static str,
    pub rail_end: &'static str,
    pub prompt_active: &'static str,
    pub prompt_done: &'static str,
    pub arrow: &'static str,
    pub bar_filled: &'static str,
    pub bar_empty: &'static str,
    pub check_on: &'static str,
    pub check_off: &'static str,
}

pub const UTF8_GLYPHS: Glyphs = Glyphs {
    ok: "✓",
    err: "✗",
    warn: "!",
    spinner: &["⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏"],
    ellipsis: "…",
    rail_top: "┌",
    rail_bar: "│",
    rail_end: "└",
    prompt_active: "◆",
    prompt_done: "◇",
    arrow: "›",
    bar_filled: "━",
    bar_empty: "─",
    check_on: "◼",
    check_off: "◻",
};

pub const ASCII_GLYPHS: Glyphs = Glyphs {
    ok: "+",
    err: "x",
    warn: "!",
    spinner: &["-", "\\", "|", "/"],
    ellipsis: "...",
    rail_top: "+",
    rail_bar: "|",
    rail_end: "+",
    prompt_active: "*",
    prompt_done: "o",
    arrow: ">",
    bar_filled: "=",
    bar_empty: "-",
    check_on: "[x]",
    check_off: "[ ]",
};

/// Semantic styling helper parameterized by a [`TermProfile`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Style {
    pub profile: TermProfile,
    pub glyphs: Glyphs,
}

impl Style {
    pub const fn new(profile: TermProfile) -> Self {
        let glyphs = if profile.utf8 {
            UTF8_GLYPHS
        } else {
            ASCII_GLYPHS
        };
        Self { profile, glyphs }
    }

    pub const fn color(&self) -> bool {
        self.profile.color
    }

    pub const fn width(&self) -> usize {
        self.profile.width
    }

    pub const fn utf8(&self) -> bool {
        self.profile.utf8
    }

    fn paint(&self, code: &str, text: &str) -> String {
        if self.profile.color && !text.is_empty() {
            format!("\x1b[{code}m{text}\x1b[0m")
        } else {
            text.to_string()
        }
    }

    /// Semantic green (success).
    pub fn success(&self, text: &str) -> String {
        self.paint("32", text)
    }

    /// Semantic red (error).
    pub fn error(&self, text: &str) -> String {
        self.paint("31", text)
    }

    /// Semantic bold red (error labels).
    pub fn error_bold(&self, text: &str) -> String {
        self.paint("1;31", text)
    }

    /// Semantic yellow (warning).
    pub fn warning(&self, text: &str) -> String {
        self.paint("33", text)
    }

    /// Semantic cyan (active / accent).
    pub fn accent(&self, text: &str) -> String {
        self.paint("36", text)
    }

    /// Semantic dim (secondary metadata, timings, separators).
    pub fn dim(&self, text: &str) -> String {
        self.paint("2", text)
    }

    /// Bold emphasis (command names, headings).
    pub fn bold(&self, text: &str) -> String {
        self.paint("1", text)
    }

    /// Section heading (bold cyan).
    pub fn heading(&self, text: &str) -> String {
        self.paint("1;36", text)
    }

    /// Styled success glyph (`✓` or `+`).
    pub fn ok_glyph(&self) -> String {
        self.success(self.glyphs.ok)
    }

    /// Styled error glyph (`✗` or `x`).
    pub fn err_glyph(&self) -> String {
        self.error(self.glyphs.err)
    }

    /// Styled warning glyph (`!`).
    pub fn warn_glyph(&self) -> String {
        self.warning(self.glyphs.warn)
    }

    /// Truncates `text` (which may contain ANSI CSI escape sequences) so its visible column width
    /// never exceeds `max_width`, appending the ellipsis glyph (`…` or `...`) when truncated.
    pub fn truncate(&self, text: &str, max_width: usize) -> String {
        if visible_width(text) <= max_width {
            return text.to_string();
        }
        if max_width == 0 {
            return String::new();
        }
        let ellipsis = self.glyphs.ellipsis;
        let ell_w = ellipsis.chars().count();
        if max_width <= ell_w {
            return ellipsis.chars().take(max_width).collect();
        }
        let budget = max_width - ell_w;
        let mut out = String::new();
        let mut vis = 0usize;
        let mut saw_ansi = false;
        let bytes = text.as_bytes();
        let mut i = 0;

        while i < bytes.len() {
            if bytes[i] == 0x1b && i + 1 < bytes.len() && bytes[i + 1] == b'[' {
                // Copy ANSI CSI escape sequence verbatim without counting visible width.
                let start = i;
                i += 2;
                while i < bytes.len() && !(0x40..=0x7E).contains(&bytes[i]) {
                    i += 1;
                }
                if i < bytes.len() {
                    i += 1;
                }
                out.push_str(&text[start..i]);
                saw_ansi = true;
                continue;
            }
            let ch = text[i..].chars().next().unwrap();
            let ch_len = ch.len_utf8();
            if vis + 1 > budget {
                break;
            }
            out.push(ch);
            vis += 1;
            i += ch_len;
        }

        if saw_ansi && !out.ends_with("\x1b[0m") {
            out.push_str("\x1b[0m");
        }
        out.push_str(ellipsis);
        out
    }

    /// Truncates `text` to the current terminal width.
    pub fn truncate_to_term(&self, text: &str) -> String {
        self.truncate(text, self.profile.width)
    }

    /// Renders a [`CliError`] in the unified `error: / = help: / = docs:` shape (`docs/proposal/CLI.md`).
    pub fn render_error(&self, err: &CliError) -> String {
        let mut lines = Vec::new();
        lines.push(format!("{} {}", self.error_bold("error:"), err.message));
        if let Some(help) = &err.help {
            lines.push(format!("  {} {}", self.accent("= help:"), help));
        }
        if let Some(docs) = &err.docs {
            lines.push(format!("  {} {}", self.dim("= docs:"), docs));
        }
        lines.join("\n")
    }

    /// Renders a cancellation notice (`✗ Cancelled` or `x Cancelled`).
    pub fn render_cancelled(&self) -> String {
        format!("{} Cancelled", self.err_glyph())
    }
}

/// Strips ANSI CSI escape sequences (`\x1b[...<final>`) from `text`.
pub fn strip_ansi(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out = String::with_capacity(text.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == 0x1b && i + 1 < bytes.len() && bytes[i + 1] == b'[' {
            i += 2;
            while i < bytes.len() && !(0x40..=0x7E).contains(&bytes[i]) {
                i += 1;
            }
            if i < bytes.len() {
                i += 1;
            }
            continue;
        }
        let ch = text[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

/// Measures visible character columns in `text` after stripping ANSI escape codes.
pub fn visible_width(text: &str) -> usize {
    strip_ansi(text).chars().count()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strip_ansi_and_visible_width_ignore_escape_sequences() {
        let colored = "\x1b[32m✓\x1b[0m \x1b[1;36mBuilt\x1b[0m app.apk \x1b[2m1.9s\x1b[0m";
        assert_eq!(strip_ansi(colored), "✓ Built app.apk 1.9s");
        assert_eq!(visible_width(colored), 20);
    }

    #[test]
    fn truncate_handles_ansi_utf8_ascii_and_narrow_widths() {
        let rich = Style::new(TermProfile::rich(20));
        let line = format!("{} Compiling Kotlin sources with K2", rich.accent("⠋"));
        let cut = rich.truncate(&line, 16);
        assert_eq!(visible_width(&cut), 16, "cut={cut:?}");
        assert!(cut.ends_with('…'));
        assert!(cut.contains("\x1b[0m"));

        let ascii = Style::new(TermProfile::ascii(20));
        let cut_ascii = ascii.truncate("Compiling Kotlin sources with K2", 16);
        assert_eq!(cut_ascii, "Compiling Kot...");
        assert_eq!(visible_width(&cut_ascii), 16);

        // Very narrow widths never panic.
        assert_eq!(rich.truncate("hello", 0), "");
        assert_eq!(rich.truncate("hello", 1), "…");
        assert_eq!(ascii.truncate("hello", 2), "..");
    }

    #[test]
    fn renders_glyphs_and_errors_for_rich_plain_and_ascii_terminals() {
        let err = CliError::usage("Unknown command 'buidl'")
            .with_help("Did you mean 'crow build'?")
            .with_docs("https://crow.build/docs/cli");

        let plain = Style::new(TermProfile::plain(80));
        assert_eq!(
            plain.render_error(&err),
            "error: Unknown command 'buidl'\n  = help: Did you mean 'crow build'?\n  = docs: https://crow.build/docs/cli"
        );
        assert_eq!(plain.ok_glyph(), "✓");
        assert_eq!(plain.err_glyph(), "✗");
        assert_eq!(plain.render_cancelled(), "✗ Cancelled");

        let ascii = Style::new(TermProfile::ascii(80));
        assert_eq!(ascii.ok_glyph(), "+");
        assert_eq!(ascii.err_glyph(), "x");
        assert_eq!(ascii.warn_glyph(), "!");
        assert_eq!(ascii.glyphs.spinner[0], "-");
        assert_eq!(ascii.render_cancelled(), "x Cancelled");

        let rich = Style::new(TermProfile::rich(80));
        let colored = rich.render_error(&err);
        assert!(colored.contains("\x1b[1;31merror:\x1b[0m"));
        assert!(colored.contains("\x1b[36m= help:\x1b[0m"));
        assert!(colored.contains("\x1b[2m= docs:\x1b[0m"));
        assert_eq!(strip_ansi(&colored), plain.render_error(&err));
    }
}
