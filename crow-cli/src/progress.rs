//! Live step spinners and settled step rendering (`docs/proposal/CLI.md` "Output").
//!
//! - On an interactive TTY (`TermCaps::live_progress`), the active step animates in place on stderr
//!   (`  ⠋ Dexing …                             0.3s`), and settles into one permanent line when it
//!   finishes (`  ✓ Dexed 1 dex file                     0.4s`).
//! - When piped, under `NO_COLOR` / `--no-color`, in CI, or with `TERM=dumb`, no spinner or
//!   carriage return is emitted — only one plain settled line per finished step.
//! - `--quiet` suppresses all progress lines; `--verbose` adds sub-steps and daemon log lines.
//!
//! All formatting functions (`render_live_step`, `render_settled_step`, `render_daemon_log`,
//! `render_build_summary`, `render_frame`) are pure functions over [`TermProfile`].

use std::io::{self, Write};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use crate::human;
use crate::protocol::{ProgressEvent, StepStatus};
use crate::style::{visible_width, Style};
use crate::term::{self, CursorGuard, TermCaps, TermProfile};

const BAR_WIDTH: usize = 20;
const TICK: Duration = Duration::from_millis(80);
/// Default column to right-align step durations to on standard (>= 46 col) terminals.
const STEP_TIME_COL: usize = 46;

// ---------------------------------------------------------------------------
// Pure rendering functions (tested over fake TermProfile)
// ---------------------------------------------------------------------------

/// Renders one live animating step line (`  ⠋ Dexing …                             0.3s`) as a
/// pure function over [`TermProfile`], never wider than `profile.width`.
pub fn render_live_step(
    message: &str,
    elapsed: Duration,
    frame_idx: usize,
    profile: TermProfile,
) -> String {
    let st = Style::new(profile);
    let spinner = st.glyphs.spinner[frame_idx % st.glyphs.spinner.len()];
    let ellipsis = st.glyphs.ellipsis;
    let label = if message.ends_with('…') || message.ends_with("...") {
        message.to_string()
    } else {
        format!("{message} {ellipsis}")
    };
    let time = human::format_duration(elapsed);
    let glyph = st.accent(spinner);
    let time_styled = st.dim(&time);
    format_step_columns(
        "  ",
        &glyph,
        &label,
        Some((&time, &time_styled)),
        &st,
        false,
    )
}

/// Renders one settled step line (`  ✓ Compiled 18 Kotlin files             0.9s`) as a pure
/// function over [`TermProfile`], never wider than `profile.width`.
pub fn render_settled_step(
    status: StepStatus,
    message: &str,
    duration_ms: Option<u64>,
    sub_step: bool,
    profile: TermProfile,
) -> String {
    let st = Style::new(profile);
    let indent = if sub_step { "    " } else { "  " };
    let glyph = if sub_step {
        match status {
            StepStatus::Failed => st.err_glyph(),
            _ => st.dim(st.glyphs.ok),
        }
    } else {
        match status {
            StepStatus::Running => st.accent(st.glyphs.spinner[0]),
            StepStatus::Done => st.ok_glyph(),
            StepStatus::Failed => st.err_glyph(),
        }
    };
    let time_plain = duration_ms.map(human::format_duration_ms);
    let time_styled = time_plain.as_deref().map(|t| st.dim(t));
    let time_pair = time_plain.as_deref().zip(time_styled.as_deref());
    format_step_columns(indent, &glyph, message, time_pair, &st, sub_step)
}

fn format_step_columns(
    indent: &str,
    glyph: &str,
    message: &str,
    time: Option<(&str, &str)>,
    st: &Style,
    dim_message: bool,
) -> String {
    let width = st.width().max(1);
    // Keep 1 column of margin on live lines so terminals never auto-wrap on the last column.
    let max_cols = width.saturating_sub(1).max(1);
    let prefix_w = indent.len() + visible_width(glyph) + 1; // indent + glyph + ' '

    match time {
        Some((time_plain, time_styled)) => {
            let time_w = time_plain.chars().count();
            // Minimum layout: prefix + msg + "  " + time
            let min_gap = 2usize;
            if prefix_w + min_gap + time_w >= max_cols {
                // Extremely narrow terminal: truncate the whole plain line safely.
                let plain = format!("{indent}{glyph} {message}  {time_styled}");
                return st.truncate(&plain, max_cols);
            }
            let max_msg_w = max_cols - prefix_w - min_gap - time_w;
            let trimmed_msg = st.truncate(message, max_msg_w);
            let msg_w = visible_width(&trimmed_msg);
            let msg_rendered = if dim_message {
                st.dim(&trimmed_msg)
            } else {
                trimmed_msg
            };
            let target_col = STEP_TIME_COL.min(max_cols);
            let used = prefix_w + msg_w + time_w;
            let gap = if used + min_gap <= target_col {
                target_col - used
            } else {
                min_gap
            };
            format!(
                "{indent}{glyph} {msg_rendered}{}{time_styled}",
                " ".repeat(gap)
            )
        }
        None => {
            let max_msg_w = max_cols.saturating_sub(prefix_w);
            let trimmed_msg = st.truncate(message, max_msg_w);
            let msg_rendered = if dim_message {
                st.dim(&trimmed_msg)
            } else {
                trimmed_msg
            };
            format!("{indent}{glyph} {msg_rendered}")
        }
    }
}

/// Renders one verbose daemon log line (`  │ ...` or `  | ...`) dimmed on stderr.
pub fn render_daemon_log(line: &str, profile: TermProfile) -> String {
    let st = Style::new(profile);
    let bar = st.glyphs.rail_bar;
    let body = format!("  {bar} {line}");
    st.dim(&body)
}

/// Renders the final settled `crow build` summary line:
/// `  ✓ Built app-debug.apk  3.1 MB  in 1.9s   .crow/build/android/debug/app-debug.apk`.
pub fn render_build_summary(
    apk_name: &str,
    size_bytes: Option<u64>,
    duration_ms: u64,
    display_path: &str,
    profile: TermProfile,
) -> String {
    let st = Style::new(profile);
    let mut out = format!("  {} {} {apk_name}", st.ok_glyph(), st.bold("Built"));
    if let Some(sz) = size_bytes {
        out.push_str(&format!("  {}", human::format_size(sz)));
    }
    let dur = format!("in {}", human::format_duration_ms(duration_ms));
    out.push_str(&format!("  {}", st.dim(&dur)));
    if !display_path.is_empty() {
        out.push_str(&format!("   {}", st.dim(display_path)));
    }
    out
}

/// Renders one frame of the legacy bar progress line as a pure function over [`TermProfile`],
/// never wider than `profile.width`.
pub fn render_frame(
    message: &str,
    percent: u8,
    elapsed: Duration,
    frame_idx: usize,
    profile: TermProfile,
) -> String {
    let st = Style::new(profile);
    let spinner = st.glyphs.spinner[frame_idx % st.glyphs.spinner.len()];
    let filled_count = usize::from(percent.min(100)) * BAR_WIDTH / 100;
    let empty_count = BAR_WIDTH - filled_count;
    let filled = st.glyphs.bar_filled.repeat(filled_count);
    let empty = st.glyphs.bar_empty.repeat(empty_count);
    let time = human::format_duration(elapsed);

    let bar_rendered = if profile.color {
        format!("{}{}", st.accent(&filled), st.dim(&empty))
    } else {
        format!("{filled}{empty}")
    };

    // spinner (1), space (1), bar (BAR_WIDTH), space (1), "100%" (4), two spaces (2), time, two spaces (2).
    let fixed = 1 + 1 + BAR_WIDTH + 1 + 4 + 2 + time.chars().count() + 2;
    let room = profile.width.saturating_sub(fixed + 1);
    let text = st.truncate(message, room);

    if profile.color {
        format!(
            "{} {} {:>3}%  {}  {}",
            st.accent(spinner),
            bar_rendered,
            percent.min(100),
            st.dim(&time),
            text
        )
    } else {
        format!(
            "{spinner} {bar_rendered} {:>3}%  {time}  {text}",
            percent.min(100)
        )
    }
}

// ---------------------------------------------------------------------------
// Live TTY spinner & unified step progress controller
// ---------------------------------------------------------------------------

struct LiveState {
    message: String,
    started: Instant,
    frame: usize,
    shown: bool,
    done: bool,
    color: bool,
    utf8: bool,
}

/// A live step spinner on stderr animated by a background ticker thread, hiding the cursor while
/// active and restoring it on drop (`CLI.md`).
pub struct StepSpinner {
    state: Arc<Mutex<LiveState>>,
    ticker: Option<thread::JoinHandle<()>>,
    _cursor: CursorGuard,
}

impl StepSpinner {
    /// Starts a live spinner on stderr if `caps.live_progress()` is true; returns `None` when
    /// piped, under `NO_COLOR`, `--quiet`, `--json`, `TERM=dumb`, or CI.
    pub fn for_caps(caps: &TermCaps) -> Option<Self> {
        if !caps.live_progress() {
            return None;
        }
        let profile = caps.stderr_profile();
        Some(Self::start(profile.color, profile.utf8))
    }

    fn start(color: bool, utf8: bool) -> Self {
        let cursor = term::hide_cursor();
        let state = Arc::new(Mutex::new(LiveState {
            message: String::new(),
            started: Instant::now(),
            frame: 0,
            shown: false,
            done: false,
            color,
            utf8,
        }));
        let ticking = Arc::clone(&state);
        let ticker = thread::spawn(move || loop {
            thread::sleep(TICK);
            if term::is_interrupted() {
                return;
            }
            let Ok(mut st) = ticking.lock() else { return };
            if st.done {
                return;
            }
            if st.shown {
                let frame_count = Style::new(TermProfile {
                    width: 80,
                    color: st.color,
                    utf8: st.utf8,
                })
                .glyphs
                .spinner
                .len();
                st.frame = (st.frame + 1) % frame_count;
                draw_live(&st);
            }
        });
        Self {
            state,
            ticker: Some(ticker),
            _cursor: cursor,
        }
    }

    /// Starts or updates the active animated step line immediately.
    pub fn set_step(&self, message: &str) {
        if let Ok(mut st) = self.state.lock() {
            st.message = message.to_string();
            st.started = Instant::now();
            st.shown = true;
            draw_live(&st);
        }
    }

    /// Updates the message without resetting the step's elapsed clock.
    pub fn update_message(&self, message: &str) {
        if let Ok(mut st) = self.state.lock() {
            st.message = message.to_string();
            st.shown = true;
            draw_live(&st);
        }
    }

    /// Erases the live line and prints a permanent settled line to stderr atomically under the
    /// spinner lock so ticker frames never interleave with settled output.
    pub fn print_settled(&self, rendered_line: &str) {
        if let Ok(mut st) = self.state.lock() {
            let mut err = io::stderr().lock();
            if st.shown {
                let _ = write!(err, "\r\x1b[2K{rendered_line}\n");
                st.shown = false;
            } else {
                let _ = writeln!(err, "{rendered_line}");
            }
            let _ = err.flush();
        }
    }

    /// Erases the live line so external output can be written cleanly.
    pub fn clear(&self) {
        if let Ok(mut st) = self.state.lock() {
            if st.shown {
                erase_stderr();
                st.shown = false;
            }
        }
    }

    /// Erases any live line, stops the ticker thread, and restores the cursor.
    pub fn finish(mut self) {
        if let Ok(mut st) = self.state.lock() {
            if st.shown {
                erase_stderr();
            }
            st.shown = false;
            st.done = true;
        }
        if let Some(t) = self.ticker.take() {
            let _ = t.join();
        }
    }
}

impl Drop for StepSpinner {
    fn drop(&mut self) {
        if let Ok(mut st) = self.state.lock() {
            if st.shown {
                erase_stderr();
                st.shown = false;
            }
            st.done = true;
        }
    }
}

fn erase_stderr() {
    let mut err = io::stderr().lock();
    let _ = write!(err, "\r\x1b[2K");
    let _ = err.flush();
}

fn draw_live(st: &LiveState) {
    let profile = TermProfile {
        width: term::width(),
        color: st.color,
        utf8: st.utf8,
    };
    let line = render_live_step(&st.message, st.started.elapsed(), st.frame, profile);
    let mut err = io::stderr().lock();
    let _ = write!(err, "\r\x1b[2K{line}");
    let _ = err.flush();
}

struct ActiveStep {
    phase: String,
    message: String,
    started: Instant,
    sub_step: bool,
}

/// Coordinates live step animation (on interactive TTYs) and settled step lines (on both TTYs and
/// piped / `NO_COLOR` streams) for any long-running command.
pub struct StepReporter<'a, W: Write> {
    caps: &'a TermCaps,
    err: &'a mut W,
    live: Option<StepSpinner>,
    active: Option<ActiveStep>,
    active_sub: Option<ActiveStep>,
}

impl<'a, W: Write> StepReporter<'a, W> {
    pub fn new(caps: &'a TermCaps, err: &'a mut W) -> Self {
        let live = StepSpinner::for_caps(caps);
        Self {
            caps,
            err,
            live,
            active: None,
            active_sub: None,
        }
    }

    /// Handles a structured `build/progress` event from `crow-daemon`.
    pub fn on_progress(&mut self, ev: &ProgressEvent) {
        if self.caps.json || self.caps.quiet {
            return;
        }
        if ev.sub_step && !self.caps.verbose {
            return;
        }
        match ev.status {
            StepStatus::Running => {
                if ev.sub_step {
                    if let Some(prev) = self.active_sub.take() {
                        if prev.phase == ev.phase {
                            let started = prev.started;
                            self.active_sub = Some(ActiveStep {
                                phase: ev.phase.clone(),
                                message: ev.message.clone(),
                                started,
                                sub_step: true,
                            });
                            if let Some(live) = &self.live {
                                live.update_message(&ev.message);
                            }
                            return;
                        }
                    }
                    self.active_sub = Some(ActiveStep {
                        phase: ev.phase.clone(),
                        message: ev.message.clone(),
                        started: Instant::now(),
                        sub_step: true,
                    });
                    if let Some(live) = &self.live {
                        live.set_step(&ev.message);
                    }
                    return;
                }
                // Backward compatibility for older daemons that never emit `status: "done"`:
                // when a new top-level phase starts, settle the previous phase with our local elapsed time.
                if let Some(prev) = self.active.take() {
                    if prev.phase != ev.phase && !prev.phase.is_empty() {
                        let elapsed_ms = prev.started.elapsed().as_millis() as u64;
                        self.emit_settled_line(
                            StepStatus::Done,
                            &prev.message,
                            Some(elapsed_ms),
                            prev.sub_step,
                        );
                    } else if prev.phase == ev.phase {
                        // Same phase updating its message (e.g. progress text update).
                        let started = prev.started;
                        let changed = prev.message != ev.message;
                        self.active = Some(ActiveStep {
                            phase: ev.phase.clone(),
                            message: ev.message.clone(),
                            started,
                            sub_step: false,
                        });
                        if let Some(live) = &self.live {
                            live.update_message(&ev.message);
                        } else if changed {
                            let line = render_settled_step(
                                StepStatus::Running,
                                &ev.message,
                                None,
                                false,
                                self.caps.stderr_profile(),
                            );
                            let _ = writeln!(self.err, "{line}");
                            let _ = self.err.flush();
                        }
                        return;
                    }
                }
                self.active = Some(ActiveStep {
                    phase: ev.phase.clone(),
                    message: ev.message.clone(),
                    started: Instant::now(),
                    sub_step: false,
                });
                if let Some(live) = &self.live {
                    live.set_step(&ev.message);
                }
            }
            StepStatus::Done | StepStatus::Failed => {
                let fallback_ms = if ev.sub_step {
                    match &self.active_sub {
                        Some(cur) if cur.phase == ev.phase || ev.phase.is_empty() => {
                            let ms = cur.started.elapsed().as_millis() as u64;
                            self.active_sub = None;
                            Some(ms)
                        }
                        _ => None,
                    }
                } else {
                    self.active_sub = None;
                    match &self.active {
                        Some(cur) if cur.phase == ev.phase || ev.phase.is_empty() => {
                            let ms = cur.started.elapsed().as_millis() as u64;
                            self.active = None;
                            Some(ms)
                        }
                        _ => None,
                    }
                };
                let duration_ms = ev.duration_ms.or(fallback_ms);
                self.emit_settled_line(ev.status, &ev.message, duration_ms, ev.sub_step);
                // If a sub-step settled while a parent step is still running, resume the parent spinner.
                if let (Some(live), Some(parent)) = (&self.live, &self.active) {
                    live.update_message(&parent.message);
                }
            }
        }
    }

    /// Emits a settled step directly (used for local CLI steps such as skill installation).
    pub fn settle_local(
        &mut self,
        status: StepStatus,
        message: &str,
        duration_ms: Option<u64>,
        sub_step: bool,
    ) {
        if self.caps.json || self.caps.quiet {
            return;
        }
        if sub_step && !self.caps.verbose {
            return;
        }
        self.emit_settled_line(status, message, duration_ms, sub_step);
    }

    /// Emits a verbose daemon log line when `-v/--verbose` is active.
    pub fn on_daemon_log(&mut self, line: &str) {
        if self.caps.json || self.caps.quiet || !self.caps.verbose {
            return;
        }
        let rendered = render_daemon_log(line, self.stderr_profile());
        self.emit_stderr_line(&rendered);
        if let (Some(live), Some(cur)) = (&self.live, &self.active) {
            live.update_message(&cur.message);
        }
    }

    /// Clears the live spinner line so stdout/stderr log lines can be printed cleanly.
    pub fn clear_live(&self) {
        if let Some(live) = &self.live {
            live.clear();
        }
    }

    /// Writes a plain stderr line from a streaming `build/log` or `live/log` notification,
    /// erasing any active live spinner line first.
    pub fn write_stderr_line(&mut self, line: &str) {
        if let Some(live) = &self.live {
            live.print_settled(line.trim_end_matches('\n'));
        } else {
            let _ = self.err.write_all(line.as_bytes());
            if !line.ends_with('\n') {
                let _ = self.err.write_all(b"\n");
            }
            let _ = self.err.flush();
        }
    }

    /// Stops any live spinner, erases its line, and restores the cursor.
    pub fn finish(mut self) {
        self.active = None;
        if let Some(live) = self.live.take() {
            live.finish();
        }
    }

    fn stderr_profile(&self) -> TermProfile {
        if self.live.is_some() {
            TermProfile {
                width: term::width(),
                color: self.caps.color_stderr(),
                utf8: self.caps.utf8,
            }
        } else {
            self.caps.stderr_profile()
        }
    }

    fn emit_settled_line(
        &mut self,
        status: StepStatus,
        message: &str,
        duration_ms: Option<u64>,
        sub_step: bool,
    ) {
        let rendered = render_settled_step(
            status,
            message,
            duration_ms,
            sub_step,
            self.stderr_profile(),
        );
        self.emit_stderr_line(&rendered);
    }

    fn emit_stderr_line(&mut self, rendered: &str) {
        if let Some(live) = &self.live {
            live.print_settled(rendered);
        } else {
            let _ = writeln!(self.err, "{rendered}");
            let _ = self.err.flush();
        }
    }
}

/// Legacy single-line progress bar retained for API compatibility with Slice 1 tests.
pub struct ProgressLine {
    inner: StepSpinner,
}

impl ProgressLine {
    pub fn for_caps(caps: &TermCaps) -> Option<Self> {
        StepSpinner::for_caps(caps).map(|inner| Self { inner })
    }

    pub fn for_terminal(json_mode: bool) -> Option<Self> {
        let caps = TermCaps::detect(json_mode, false, false, false, false);
        Self::for_caps(&caps)
    }

    pub fn update(&self, message: &str, _percent: u8) {
        self.inner.update_message(message);
    }

    pub fn clear(&self) {
        self.inner.clear();
    }

    pub fn finish(self) {
        self.inner.finish();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::style::{strip_ansi, visible_width};

    #[test]
    fn a_frame_shows_spinner_bar_percent_time_and_step() {
        let plain = TermProfile::plain(120);
        let line = render_frame(
            "Compiling Kotlin sources with K2",
            50,
            Duration::from_millis(3_400),
            2,
            plain,
        );
        assert_eq!(
            line,
            "⠹ ━━━━━━━━━━──────────  50%  3.4s  Compiling Kotlin sources with K2"
        );
        assert!(
            render_frame("x", 0, Duration::ZERO, 0, plain).contains("────────────────────   0%")
        );
        assert!(
            render_frame("x", 100, Duration::ZERO, 0, plain).contains("━━━━━━━━━━━━━━━━━━━━ 100%")
        );
    }

    #[test]
    fn color_frame_dims_unfilled_bar_and_ascii_fallback_works() {
        let rich = TermProfile::rich(100);
        let colored = render_frame("Dexing", 50, Duration::from_millis(300), 0, rich);
        assert!(colored.contains("\x1b[36m━━━━━━━━━━\x1b[0m\x1b[2m──────────\x1b[0m"));
        assert_eq!(
            strip_ansi(&colored),
            "⠋ ━━━━━━━━━━──────────  50%  0.3s  Dexing"
        );

        let ascii = TermProfile::ascii(100);
        let ascii_line = render_frame("Dexing", 50, Duration::from_millis(300), 0, ascii);
        assert_eq!(ascii_line, "- ==========----------  50%  0.3s  Dexing");
    }

    #[test]
    fn a_long_step_is_cut_to_fit_the_terminal() {
        let long =
            "Resolving dependencies from a very long list of repositories and mirrors that goes on";
        let line = render_frame(long, 20, Duration::from_secs(1), 0, TermProfile::plain(60));
        assert!(
            visible_width(&line) < 60,
            "{} columns: {line}",
            visible_width(&line)
        );
        assert!(line.ends_with('…'));
    }

    #[test]
    fn settled_and_live_steps_align_and_adapt_to_profiles() {
        let plain = TermProfile::plain(80);
        let s1 = render_settled_step(
            StepStatus::Done,
            "Loaded crow.jsonc",
            Some(12),
            false,
            plain,
        );
        let s2 = render_settled_step(
            StepStatus::Done,
            "Resolved 41 dependencies",
            Some(200),
            false,
            plain,
        );
        let s3 = render_settled_step(
            StepStatus::Failed,
            "Compiling 18 Kotlin files",
            Some(900),
            false,
            plain,
        );
        let live = render_live_step("Dexing", Duration::from_millis(300), 0, plain);

        assert_eq!(visible_width(&s1), STEP_TIME_COL);
        assert_eq!(visible_width(&s2), STEP_TIME_COL);
        assert_eq!(visible_width(&s3), STEP_TIME_COL);
        assert_eq!(visible_width(&live), STEP_TIME_COL);
        assert!(s1.starts_with("  ✓ Loaded crow.jsonc") && s1.ends_with("12ms"));
        assert!(s2.starts_with("  ✓ Resolved 41 dependencies") && s2.ends_with("0.2s"));
        assert!(s3.starts_with("  ✗ Compiling 18 Kotlin files") && s3.ends_with("0.9s"));
        assert!(live.starts_with("  ⠋ Dexing …") && live.ends_with("0.3s"));

        // Color profile matches plain after stripping ANSI.
        let rich = render_settled_step(
            StepStatus::Done,
            "Loaded crow.jsonc",
            Some(12),
            false,
            TermProfile::rich(80),
        );
        assert!(rich.contains("\x1b[32m✓\x1b[0m"));
        assert!(rich.contains("\x1b[2m12ms\x1b[0m"));
        assert_eq!(strip_ansi(&rich), s1);

        // ASCII fallback uses +, x, -, ...
        let ascii_done = render_settled_step(
            StepStatus::Done,
            "Loaded crow.jsonc",
            Some(12),
            false,
            TermProfile::ascii(80),
        );
        assert!(ascii_done.starts_with("  + Loaded crow.jsonc"));
        let ascii_live = render_live_step(
            "Dexing",
            Duration::from_millis(300),
            0,
            TermProfile::ascii(80),
        );
        assert!(ascii_live.starts_with("  - Dexing ..."));

        // Narrow terminal truncates without exceeding width.
        let narrow = render_settled_step(
            StepStatus::Done,
            "Compiling 18 Kotlin files with K2 and crow-compiler",
            Some(900),
            false,
            TermProfile::plain(36),
        );
        assert!(visible_width(&narrow) < 36, "narrow={narrow:?}");
        assert!(narrow.contains('…'));
        assert!(narrow.ends_with("0.9s"));
    }

    #[test]
    fn build_summary_matches_cli_spec_format() {
        let plain = render_build_summary(
            "app-debug.apk",
            Some(3_100_000),
            1_900,
            ".crow/build/android/debug/app-debug.apk",
            TermProfile::plain(120),
        );
        assert_eq!(
            plain,
            "  ✓ Built app-debug.apk  3.1 MB  in 1.9s   .crow/build/android/debug/app-debug.apk"
        );
        let rich = render_build_summary(
            "app-debug.apk",
            Some(3_100_000),
            1_900,
            ".crow/build/android/debug/app-debug.apk",
            TermProfile::rich(120),
        );
        assert!(rich.contains("\x1b[32m✓\x1b[0m"));
        assert_eq!(strip_ansi(&rich), plain);
    }
}
