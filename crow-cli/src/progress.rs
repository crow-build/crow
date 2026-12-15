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
const INLINE_BAR_WIDTH: usize = 12;
const TICK: Duration = Duration::from_millis(80);
/// Default column to right-align step durations to on standard (>= 46 col) terminals.
const STEP_TIME_COL: usize = 46;
/// Steady column to right-align elapsed time on detailed live progress lines.
const LIVE_DETAIL_TIME_COL: usize = 72;

/// Minimum interval between live TTY redraws (~12.5 Hz, matching the spinner tick).
pub const LIVE_REDRAW_INTERVAL: Duration = Duration::from_millis(80);
/// Initial quiet window before emitting intermediate plain progress lines in piped / non-TTY mode.
pub const PIPED_PROGRESS_INITIAL_DELAY: Duration = Duration::from_secs(2);
/// Minimum interval between intermediate plain progress lines in piped / non-TTY / NDJSON mode.
pub const PIPED_PROGRESS_INTERVAL: Duration = Duration::from_secs(3);

/// Optional structured inner-step progress attached to a running `build/progress` event.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct ProgressDetail {
    pub label: Option<String>,
    pub done: Option<u64>,
    pub total: Option<u64>,
    pub bytes_done: Option<u64>,
    pub bytes_total: Option<u64>,
    pub item: Option<String>,
    pub unit: Option<String>,
}

impl ProgressDetail {
    /// Extracts structured progress fields from [ev], returning `None` when none are populated
    /// (older daemons or plain steps).
    pub fn from_event(ev: &ProgressEvent) -> Option<Self> {
        if ev.done.is_none()
            && ev.total.is_none()
            && ev.bytes_done.is_none()
            && ev.bytes_total.is_none()
            && ev.item.is_none()
            && ev.unit.is_none()
            && ev.label.is_none()
        {
            return None;
        }
        Some(Self {
            label: ev.label.clone(),
            done: ev.done,
            total: ev.total,
            bytes_done: ev.bytes_done,
            bytes_total: ev.bytes_total,
            item: ev.item.clone(),
            unit: ev.unit.clone(),
        })
    }
}

/// Pure rate limiter for live terminal redraws (tested deterministically with synthetic clocks).
#[derive(Debug, Clone)]
pub struct RedrawThrottle {
    min_interval: Duration,
    last_draw: Option<Instant>,
}

impl RedrawThrottle {
    pub fn new(min_interval: Duration) -> Self {
        Self {
            min_interval,
            last_draw: None,
        }
    }

    /// Returns `true` and stamps `now` when a redraw is allowed. Passing `force = true` (when a
    /// new step begins) always permits the draw and resets the throttle window.
    pub fn should_draw(&mut self, now: Instant, force: bool) -> bool {
        if force {
            self.last_draw = Some(now);
            return true;
        }
        match self.last_draw {
            None => {
                self.last_draw = Some(now);
                true
            }
            Some(prev) if now.saturating_duration_since(prev) >= self.min_interval => {
                self.last_draw = Some(now);
                true
            }
            Some(_) => false,
        }
    }

    pub fn reset(&mut self) {
        self.last_draw = None;
    }
}

/// Returns `(numerator, denominator, show_percent)` ONLY when an honest total is known.
///
/// - When `bytes_total > 0` and `bytes_done <= bytes_total`, progress is byte-exact and shows `%`.
/// - Otherwise when `total > 1` and `done <= total`, progress reflects completed items without a
///   fake byte percent.
/// - Otherwise returns `None` so callers render an honest indeterminate line (no bar, no `%`).
fn determinate_progress(detail: &ProgressDetail) -> Option<(u64, u64, bool)> {
    if let (Some(b_done), Some(b_total)) = (detail.bytes_done, detail.bytes_total) {
        if b_total > 0 && b_done <= b_total {
            return Some((b_done, b_total, true));
        }
    }
    if let (Some(done), Some(total)) = (detail.done, detail.total) {
        if total > 1 && done <= total {
            return Some((done, total, false));
        }
    }
    None
}

fn bar_filled_count(num: u64, den: u64, width: usize) -> usize {
    if den == 0 {
        return 0;
    }
    let clamped = num.min(den);
    ((clamped as u128 * width as u128) / den as u128) as usize
}

fn percent_of(num: u64, den: u64) -> u8 {
    if den == 0 {
        return 0;
    }
    let clamped = num.min(den);
    ((clamped as u128 * 100u128) / den as u128).min(100) as u8
}

fn format_count_part(detail: &ProgressDetail) -> Option<String> {
    match (detail.done, detail.total) {
        (Some(done), Some(total)) if total > 0 => match detail.unit.as_deref() {
            Some(u) => Some(format!("{done}/{total} {u}")),
            None => Some(format!("{done}/{total}")),
        },
        (Some(done), None) => match detail.unit.as_deref() {
            Some(u) => Some(format!("{done} {u}")),
            None => Some(format!("{done}")),
        },
        _ => None,
    }
}

fn format_bytes_part(detail: &ProgressDetail) -> Option<String> {
    match (detail.bytes_done, detail.bytes_total) {
        (Some(b_done), Some(b_total)) if b_total > 0 && b_done <= b_total => Some(format!(
            "{} / {}",
            human::format_size(b_done),
            human::format_size(b_total)
        )),
        (Some(b_done), _) => Some(human::format_size(b_done)),
        _ => None,
    }
}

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
    format_step_columns("  ", &glyph, &label, Some((&time, &time_styled)), &st, false)
}

/// Renders one live animating step line with optional structured inner-step progress
/// (counts, bytes, current item, and a compact bar ONLY when the total is honestly known),
/// never wider than `profile.width`.
pub fn render_live_progress(
    message: &str,
    detail: Option<&ProgressDetail>,
    elapsed: Duration,
    frame_idx: usize,
    profile: TermProfile,
) -> String {
    let Some(detail) = detail else {
        return render_live_step(message, elapsed, frame_idx, profile);
    };

    let st = Style::new(profile);
    let width = st.width().max(1);
    let max_cols = width.saturating_sub(1).max(1);
    let spinner = st.glyphs.spinner[frame_idx % st.glyphs.spinner.len()];
    let glyph = st.accent(spinner);
    let time_plain = human::format_duration(elapsed);
    let time_styled = st.dim(&time_plain);
    let time_w = time_plain.chars().count();
    let indent = "  ";
    let prefix_w = indent.len() + visible_width(&glyph) + 1;
    let min_gap = 2usize;

    let action = detail
        .label
        .as_deref()
        .filter(|s| !s.is_empty())
        .unwrap_or(message);
    let det = determinate_progress(detail);
    let count_part = format_count_part(detail);
    let bytes_part = format_bytes_part(detail);
    let pct_part = det.and_then(|(num, den, show_pct)| show_pct.then(|| format!("{}%", percent_of(num, den))));
    let item_raw = detail
        .item
        .as_deref()
        .filter(|s| !s.is_empty())
        .filter(|it| !action.contains(it));

    // Extremely narrow terminal: fall back to truncating the plain summary safely.
    if prefix_w + min_gap + time_w >= max_cols {
        let plain = format!("{indent}{glyph} {message}  {time_styled}");
        return st.truncate(&plain, max_cols);
    }

    let body_budget = max_cols - prefix_w - min_gap - time_w;

    let bar_styled = det.map(|(num, den, _)| {
        let filled_count = bar_filled_count(num, den, INLINE_BAR_WIDTH);
        let empty_count = INLINE_BAR_WIDTH - filled_count;
        let filled = st.glyphs.bar_filled.repeat(filled_count);
        let empty = st.glyphs.bar_empty.repeat(empty_count);
        if profile.color {
            format!("{}{}", st.accent(&filled), st.dim(&empty))
        } else {
            format!("{filled}{empty}")
        }
    });

    // Assemble numeric metrics (counts, bytes, percent).
    let mut metric_parts: Vec<String> = Vec::new();
    if let Some(c) = &count_part {
        metric_parts.push(c.clone());
    }
    if let Some(b) = &bytes_part {
        metric_parts.push(b.clone());
    }
    if let Some(p) = &pct_part {
        metric_parts.push(p.clone());
    }
    let metrics_plain = metric_parts.join("  ");
    let metrics_w = visible_width(&metrics_plain);

    // Indeterminate suffix (" …" or " ...") when no bar is drawn.
    let indet_suffix = if det.is_none() {
        format!(" {}", st.glyphs.ellipsis)
    } else {
        String::new()
    };
    let indet_w = visible_width(&indet_suffix);

    let action_w = visible_width(action);
    let include_bar = bar_styled.is_some()
        && action_w
            + 2
            + INLINE_BAR_WIDTH
            + if metrics_w > 0 { 2 + metrics_w } else { 0 }
            <= body_budget;

    let mut body = String::new();
    let mut used_body_w = 0usize;

    // Fit action + optional bar + metrics + optional truncated item inside body_budget.
    let core_w = action_w
        + if include_bar { 2 + INLINE_BAR_WIDTH } else { 0 }
        + if metrics_w > 0 { 2 + metrics_w } else { 0 };

    if core_w + indet_w <= body_budget {
        body.push_str(action);
        used_body_w += action_w;
        if include_bar {
            if let Some(bar) = &bar_styled {
                body.push_str("  ");
                body.push_str(bar);
                used_body_w += 2 + INLINE_BAR_WIDTH;
            }
        }
        if metrics_w > 0 {
            body.push_str("  ");
            body.push_str(&metrics_plain);
            used_body_w += 2 + metrics_w;
        }
        if let Some(item) = item_raw {
            let remaining = body_budget.saturating_sub(used_body_w + indet_w);
            if remaining >= 6 {
                let item_budget = remaining - 2;
                let trimmed_item = st.truncate(item, item_budget);
                let item_w = visible_width(&trimmed_item);
                body.push_str("  ");
                body.push_str(&st.dim(&trimmed_item));
                used_body_w += 2 + item_w;
            }
        }
        if !indet_suffix.is_empty() {
            body.push_str(&indet_suffix);
            used_body_w += indet_w;
        }
    } else {
        // Tight terminal: drop bar and item, truncate action + metrics cleanly.
        let compact = if metrics_w > 0 {
            format!("{action}  {metrics_plain}{indet_suffix}")
        } else {
            format!("{action}{indet_suffix}")
        };
        let trimmed = st.truncate(&compact, body_budget);
        used_body_w = visible_width(&trimmed);
        body.push_str(&trimmed);
    }

    let target_col = LIVE_DETAIL_TIME_COL.min(max_cols);
    let total_used = prefix_w + used_body_w + time_w;
    let gap = if total_used + min_gap <= target_col {
        target_col - total_used
    } else {
        min_gap
    };
    format!("{indent}{glyph} {body}{}{time_styled}", " ".repeat(gap))
}

/// Renders one calm, spinner-free intermediate progress line for piped / non-TTY output.
pub fn render_piped_progress(ev: &ProgressEvent, profile: TermProfile) -> String {
    let prefix = if profile.utf8 { "  · " } else { "  - " };
    let sep = if profile.utf8 { " · " } else { " - " };
    let Some(detail) = ProgressDetail::from_event(ev) else {
        return format!("{prefix}{}", ev.message);
    };

    let action = detail
        .label
        .as_deref()
        .filter(|s| !s.is_empty())
        .unwrap_or(&ev.message);
    let mut line = format!("{prefix}{action}");
    if let Some(c) = format_count_part(&detail) {
        line.push(' ');
        line.push_str(&c);
    }
    if let Some(b) = format_bytes_part(&detail) {
        line.push_str(sep);
        line.push_str(&b);
        if let Some((num, den, true)) = determinate_progress(&detail) {
            line.push_str(&format!(" ({}%)", percent_of(num, den)));
        }
    }
    if let Some(item) = detail
        .item
        .as_deref()
        .filter(|s| !s.is_empty())
        .filter(|it| !action.contains(it))
    {
        line.push_str(sep);
        line.push_str(item);
    }
    line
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
    let time_pair = time_plain
        .as_deref()
        .zip(time_styled.as_deref());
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
            format!("{indent}{glyph} {msg_rendered}{}{time_styled}", " ".repeat(gap))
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
    render_build_summary_labeled("Built", apk_name, size_bytes, duration_ms, display_path, profile)
}

/// Renders the final settled `crow build` summary line when every input and output is up to date:
/// `  ✓ Up to date app-debug.apk  3.1 MB  in 14ms   .crow/build/android/debug/app-debug.apk`.
pub fn render_build_up_to_date_summary(
    artifact_name: &str,
    size_bytes: Option<u64>,
    duration_ms: u64,
    display_path: &str,
    profile: TermProfile,
) -> String {
    render_build_summary_labeled(
        "Up to date",
        artifact_name,
        size_bytes,
        duration_ms,
        display_path,
        profile,
    )
}

fn render_build_summary_labeled(
    verb: &str,
    artifact_name: &str,
    size_bytes: Option<u64>,
    duration_ms: u64,
    display_path: &str,
    profile: TermProfile,
) -> String {
    let st = Style::new(profile);
    let mut out = format!("  {} {} {artifact_name}", st.ok_glyph(), st.bold(verb));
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
        format!("{spinner} {bar_rendered} {:>3}%  {time}  {text}", percent.min(100))
    }
}

// ---------------------------------------------------------------------------
// Live TTY spinner & unified step progress controller
// ---------------------------------------------------------------------------

struct LiveState {
    message: String,
    detail: Option<ProgressDetail>,
    started: Instant,
    frame: usize,
    shown: bool,
    done: bool,
    color: bool,
    utf8: bool,
    throttle: RedrawThrottle,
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
            detail: None,
            started: Instant::now(),
            frame: 0,
            shown: false,
            done: false,
            color,
            utf8,
            throttle: RedrawThrottle::new(LIVE_REDRAW_INTERVAL),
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
                let now = Instant::now();
                if st.throttle.should_draw(now, false) {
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
        self.set_step_with_detail(message, None);
    }

    /// Starts an active animated step line with optional structured progress detail.
    pub fn set_step_with_detail(&self, message: &str, detail: Option<ProgressDetail>) {
        if let Ok(mut st) = self.state.lock() {
            let now = Instant::now();
            st.message = message.to_string();
            st.detail = detail;
            st.started = now;
            st.shown = true;
            if st.throttle.should_draw(now, true) {
                draw_live(&st);
            }
        }
    }

    /// Updates the message without resetting the step's elapsed clock (throttled to
    /// [`LIVE_REDRAW_INTERVAL`]).
    pub fn update_message(&self, message: &str) {
        self.update_progress(message, None);
    }

    /// Updates the message and structured detail without resetting the step's elapsed clock.
    /// Redraws are rate-limited by [`LIVE_REDRAW_INTERVAL`] so rapid progress bursts never slow
    /// the build.
    pub fn update_progress(&self, message: &str, detail: Option<ProgressDetail>) {
        if let Ok(mut st) = self.state.lock() {
            let now = Instant::now();
            st.message = message.to_string();
            st.detail = detail;
            st.shown = true;
            if st.throttle.should_draw(now, false) {
                draw_live(&st);
            }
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
            st.detail = None;
            st.throttle.reset();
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
            st.throttle.reset();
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
    let line = render_live_progress(
        &st.message,
        st.detail.as_ref(),
        st.started.elapsed(),
        st.frame,
        profile,
    );
    let mut err = io::stderr().lock();
    let _ = write!(err, "\r\x1b[2K{line}");
    let _ = err.flush();
}

struct ActiveStep {
    phase: String,
    message: String,
    detail: Option<ProgressDetail>,
    started: Instant,
    sub_step: bool,
    last_piped_emit: Option<Instant>,
    last_piped_line: Option<String>,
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
        self.on_progress_at(ev, Instant::now());
    }

    /// Handles a structured `build/progress` event at an explicit clock instant (used directly by
    /// deterministic throttling tests).
    pub fn on_progress_at(&mut self, ev: &ProgressEvent, now: Instant) {
        if self.caps.json || self.caps.quiet {
            return;
        }
        if ev.sub_step && !self.caps.verbose {
            return;
        }
        let detail = ProgressDetail::from_event(ev);
        match ev.status {
            StepStatus::Running => {
                if ev.sub_step {
                    if let Some(prev) = self.active_sub.take() {
                        if prev.phase == ev.phase {
                            self.active_sub = Some(ActiveStep {
                                phase: ev.phase.clone(),
                                message: ev.message.clone(),
                                detail: detail.clone(),
                                started: prev.started,
                                sub_step: true,
                                last_piped_emit: prev.last_piped_emit,
                                last_piped_line: prev.last_piped_line,
                            });
                            if let Some(live) = &self.live {
                                live.update_progress(&ev.message, detail);
                            }
                            return;
                        }
                    }
                    self.active_sub = Some(ActiveStep {
                        phase: ev.phase.clone(),
                        message: ev.message.clone(),
                        detail: detail.clone(),
                        started: now,
                        sub_step: true,
                        last_piped_emit: None,
                        last_piped_line: None,
                    });
                    if let Some(live) = &self.live {
                        live.set_step_with_detail(&ev.message, detail);
                    }
                    return;
                }
                // Backward compatibility for older daemons that never emit `status: "done"`:
                // when a new top-level phase starts, settle the previous phase with our local elapsed time.
                if let Some(prev) = self.active.take() {
                    if prev.phase != ev.phase && !prev.phase.is_empty() {
                        let elapsed_ms = now.saturating_duration_since(prev.started).as_millis() as u64;
                        self.emit_settled_line(
                            StepStatus::Done,
                            &prev.message,
                            Some(elapsed_ms),
                            prev.sub_step,
                        );
                    } else if prev.phase == ev.phase {
                        // Same phase updating its inner progress (e.g. download bytes, D8 jar count).
                        let started = prev.started;
                        let mut last_piped_emit = prev.last_piped_emit;
                        let mut last_piped_line = prev.last_piped_line;
                        if let Some(live) = &self.live {
                            live.update_progress(&ev.message, detail.clone());
                        } else {
                            let due = match last_piped_emit {
                                None => {
                                    now.saturating_duration_since(started)
                                        >= PIPED_PROGRESS_INITIAL_DELAY
                                }
                                Some(last) => {
                                    now.saturating_duration_since(last) >= PIPED_PROGRESS_INTERVAL
                                }
                            };
                            if due {
                                let line = render_piped_progress(ev, self.caps.stderr_profile());
                                if last_piped_line.as_deref() != Some(line.as_str()) {
                                    let _ = writeln!(self.err, "{line}");
                                    let _ = self.err.flush();
                                    last_piped_emit = Some(now);
                                    last_piped_line = Some(line);
                                }
                            }
                        }
                        self.active = Some(ActiveStep {
                            phase: ev.phase.clone(),
                            message: ev.message.clone(),
                            detail,
                            started,
                            sub_step: false,
                            last_piped_emit,
                            last_piped_line,
                        });
                        return;
                    }
                }
                self.active = Some(ActiveStep {
                    phase: ev.phase.clone(),
                    message: ev.message.clone(),
                    detail: detail.clone(),
                    started: now,
                    sub_step: false,
                    last_piped_emit: None,
                    last_piped_line: None,
                });
                if let Some(live) = &self.live {
                    live.set_step_with_detail(&ev.message, detail);
                }
            }
            StepStatus::Done | StepStatus::Failed => {
                let fallback_ms = if ev.sub_step {
                    match &self.active_sub {
                        Some(cur) if cur.phase == ev.phase || ev.phase.is_empty() => {
                            let ms = now.saturating_duration_since(cur.started).as_millis() as u64;
                            self.active_sub = None;
                            Some(ms)
                        }
                        _ => None,
                    }
                } else {
                    self.active_sub = None;
                    match &self.active {
                        Some(cur) if cur.phase == ev.phase || ev.phase.is_empty() => {
                            let ms = now.saturating_duration_since(cur.started).as_millis() as u64;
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
                    live.update_progress(&parent.message, parent.detail.clone());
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
            live.update_progress(&cur.message, cur.detail.clone());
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
        let rendered =
            render_settled_step(status, message, duration_ms, sub_step, self.stderr_profile());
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
        assert!(render_frame("x", 0, Duration::ZERO, 0, plain).contains("────────────────────   0%"));
        assert!(render_frame("x", 100, Duration::ZERO, 0, plain).contains("━━━━━━━━━━━━━━━━━━━━ 100%"));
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
        let long = "Resolving dependencies from a very long list of repositories and mirrors that goes on";
        let line = render_frame(long, 20, Duration::from_secs(1), 0, TermProfile::plain(60));
        assert!(visible_width(&line) < 60, "{} columns: {line}", visible_width(&line));
        assert!(line.ends_with('…'));
    }

    #[test]
    fn settled_and_live_steps_align_and_adapt_to_profiles() {
        let plain = TermProfile::plain(80);
        let s1 = render_settled_step(StepStatus::Done, "Loaded crow.jsonc", Some(12), false, plain);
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
        let ascii_live = render_live_step("Dexing", Duration::from_millis(300), 0, TermProfile::ascii(80));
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

        let up_to_date = render_build_up_to_date_summary(
            "app-debug.apk",
            Some(3_100_000),
            14,
            ".crow/build/android/debug/app-debug.apk",
            TermProfile::plain(120),
        );
        assert_eq!(
            up_to_date,
            "  ✓ Up to date app-debug.apk  3.1 MB  in 14ms   .crow/build/android/debug/app-debug.apk"
        );
    }
}
