//! Interactive terminal prompt primitives (`text`, `select`, `multiselect`, `confirm`) and
//! raw-byte escape-sequence key reader (`docs/proposal/CLI.md` "Interactive moments").
//!
//! - Pure rendering functions over [`TermProfile`] (`width`, `color`, `utf8`) so every visual
//!   variant is snapshot-tested deterministically.
//! - Prompts write strictly to stderr and only run when [`TermCaps::is_interactive`] is true.
//! - Raw mode and cursor visibility are guarded by RAII and restored on normal exit, Esc,
//!   Ctrl-C (`SIGINT`), `SIGTERM`, `SIGTSTP`, and panic.

use std::fmt;
use std::io::{self, Write};

use crate::style::Style;
use crate::term::{self, TermCaps, TermProfile};

/// Short disambiguation timeout after reading `0x1b` (ESC) to distinguish a bare Esc keypress
/// from a multi-byte CSI/SS3 escape sequence.
const ESC_SEQ_TIMEOUT_MS: i32 = 25;

/// Poll interval while waiting for interactive keystrokes so `SIGINT`, `SIGWINCH`, and `SIGCONT`
/// wake promptly.
const INPUT_POLL_MS: i32 = 50;

/// Maximum bytes consumed inside a single CSI escape sequence or bracketed paste.
const MAX_CSI_PARAMS: usize = 32;
const MAX_PASTE_BYTES: usize = 4096;

/// Errors returned by interactive prompts.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PromptError {
    /// User cancelled with Esc or Ctrl-C (caller exits 130 without mutating state).
    Cancelled,
    /// Prompt attempted when `TermCaps::is_interactive()` is false.
    NonInteractive,
    /// Invalid prompt configuration (for example, no selectable options).
    Invalid(String),
    /// Terminal I/O failure.
    Io(String),
}

impl fmt::Display for PromptError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            PromptError::Cancelled => write!(f, "Cancelled"),
            PromptError::NonInteractive => write!(f, "Interactive terminal required"),
            PromptError::Invalid(msg) => write!(f, "{msg}"),
            PromptError::Io(msg) => write!(f, "Terminal I/O error: {msg}"),
        }
    }
}

impl std::error::Error for PromptError {}

/// One selectable (or disabled/informational) item in a `select` or `multiselect` prompt.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SelectOption {
    pub value: String,
    pub label: String,
    pub hint: Option<String>,
    /// When `Some(reason)`, the item is shown dimmed with the reason and cannot be chosen
    /// (used e.g. for unauthorized or offline Android devices).
    pub disabled: Option<String>,
}

impl SelectOption {
    pub fn new(value: impl Into<String>, label: impl Into<String>) -> Self {
        Self {
            value: value.into(),
            label: label.into(),
            hint: None,
            disabled: None,
        }
    }

    pub fn with_hint(mut self, hint: impl Into<String>) -> Self {
        let h = hint.into();
        if !h.is_empty() {
            self.hint = Some(h);
        }
        self
    }

    pub fn with_disabled(mut self, reason: impl Into<String>) -> Self {
        self.disabled = Some(reason.into());
        self
    }

    pub fn is_enabled(&self) -> bool {
        self.disabled.is_none()
    }
}

/// Visual lifecycle state of a rendered prompt block.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PromptState {
    Active,
    Submitted,
    Cancelled,
}

// ---------------------------------------------------------------------------
// Key reader (raw byte sequence parser)
// ---------------------------------------------------------------------------

/// Decoded terminal keystroke or control event.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Key {
    Char(char),
    Paste(String),
    Enter,
    Space,
    Tab,
    Backspace,
    Delete,
    Left,
    Right,
    Up,
    Down,
    Home,
    End,
    Esc,
    CtrlC,
    CtrlD,
    CtrlA,
    CtrlE,
    CtrlU,
    Eof,
    Resized,
    Unknown,
}

/// Low-level byte read event feeding [`read_key`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ByteRead {
    Byte(u8),
    Timeout,
    Eof,
    Interrupted,
    Resized,
}

/// Abstraction over raw byte input (real TTY fd or deterministic test fixture).
pub trait ByteInput {
    fn next_byte(&mut self, timeout_ms: Option<i32>) -> io::Result<ByteRead>;
}

/// Deterministic in-memory byte input for unit tests.
///
/// `None` items represent a read timeout boundary (useful for testing bare `Esc` followed by
/// another key).
pub struct ScriptedInput {
    events: Vec<ByteRead>,
    pos: usize,
}

impl ScriptedInput {
    /// Creates an input stream from raw bytes (followed by `Eof`).
    pub fn from_bytes(bytes: &[u8]) -> Self {
        Self {
            events: bytes.iter().copied().map(ByteRead::Byte).collect(),
            pos: 0,
        }
    }

    /// Creates an input stream from explicit [`ByteRead`] events.
    pub fn from_events(events: Vec<ByteRead>) -> Self {
        Self { events, pos: 0 }
    }
}

impl ByteInput for ScriptedInput {
    fn next_byte(&mut self, _timeout_ms: Option<i32>) -> io::Result<ByteRead> {
        if self.pos >= self.events.len() {
            return Ok(ByteRead::Eof);
        }
        let ev = self.events[self.pos];
        self.pos += 1;
        Ok(ev)
    }
}

#[cfg(unix)]
struct StdinFdInput {
    fd: i32,
}

#[cfg(unix)]
impl ByteInput for StdinFdInput {
    fn next_byte(&mut self, timeout_ms: Option<i32>) -> io::Result<ByteRead> {
        match timeout_ms {
            Some(ms) => {
                if term::is_interrupted() {
                    return Ok(ByteRead::Interrupted);
                }
                match term::poll_readable(self.fd, ms) {
                    Ok(true) => read_one_fd_byte(self.fd),
                    Ok(false) => Ok(ByteRead::Timeout),
                    Err(e) if e.kind() == io::ErrorKind::Interrupted => {
                        if term::is_interrupted() {
                            Ok(ByteRead::Interrupted)
                        } else if term::take_resized() || term::take_resumed() {
                            Ok(ByteRead::Resized)
                        } else {
                            Ok(ByteRead::Timeout)
                        }
                    }
                    Err(e) => Err(e),
                }
            }
            None => loop {
                if term::is_interrupted() {
                    return Ok(ByteRead::Interrupted);
                }
                if term::take_resized() || term::take_resumed() {
                    return Ok(ByteRead::Resized);
                }
                match term::poll_readable(self.fd, INPUT_POLL_MS) {
                    Ok(true) => return read_one_fd_byte(self.fd),
                    Ok(false) => continue,
                    Err(e) if e.kind() == io::ErrorKind::Interrupted => {
                        if term::is_interrupted() {
                            return Ok(ByteRead::Interrupted);
                        }
                        if term::take_resized() || term::take_resumed() {
                            return Ok(ByteRead::Resized);
                        }
                    }
                    Err(e) => return Err(e),
                }
            },
        }
    }
}

#[cfg(unix)]
fn read_one_fd_byte(fd: i32) -> io::Result<ByteRead> {
    let mut b = [0u8; 1];
    match term::read_fd(fd, &mut b) {
        Ok(0) => Ok(ByteRead::Eof),
        Ok(_) => Ok(ByteRead::Byte(b[0])),
        Err(e) if e.kind() == io::ErrorKind::Interrupted => {
            if term::is_interrupted() {
                Ok(ByteRead::Interrupted)
            } else if term::take_resized() || term::take_resumed() {
                Ok(ByteRead::Resized)
            } else {
                Ok(ByteRead::Timeout)
            }
        }
        Err(e) => Err(e),
    }
}

/// Parses an entire raw byte slice into decoded [`Key`] events (pure helper for table tests).
pub fn parse_keys(bytes: &[u8]) -> Vec<Key> {
    let mut input = ScriptedInput::from_bytes(bytes);
    let mut out = Vec::new();
    while let Ok(k) = read_key(&mut input) {
        if k == Key::Eof {
            break;
        }
        out.push(k);
    }
    out
}

/// Reads and decodes one [`Key`] from `input`, handling CSI/SS3 escape sequences, bracketed
/// paste (`\x1b[200~...\x1b[201~`), UTF-8 scalars, and odd/unrecognized sequences safely.
pub fn read_key(input: &mut dyn ByteInput) -> io::Result<Key> {
    let first = loop {
        match input.next_byte(None)? {
            ByteRead::Byte(b) => break b,
            ByteRead::Timeout => continue,
            ByteRead::Eof => return Ok(Key::Eof),
            ByteRead::Interrupted => return Ok(Key::CtrlC),
            ByteRead::Resized => return Ok(Key::Resized),
        }
    };

    match first {
        0x01 => Ok(Key::CtrlA),
        0x03 => Ok(Key::CtrlC),
        0x04 => Ok(Key::CtrlD),
        0x05 => Ok(Key::CtrlE),
        0x08 | 0x7f => Ok(Key::Backspace),
        b'\t' => Ok(Key::Tab),
        b'\r' | b'\n' => Ok(Key::Enter),
        0x15 => Ok(Key::CtrlU),
        b' ' => Ok(Key::Space),
        0x1b => parse_escape(input),
        0x21..=0x7e => Ok(Key::Char(first as char)),
        0xc2..=0xf4 => parse_utf8_char(first, input),
        _ => Ok(Key::Unknown),
    }
}

fn parse_escape(input: &mut dyn ByteInput) -> io::Result<Key> {
    let second = match input.next_byte(Some(ESC_SEQ_TIMEOUT_MS))? {
        ByteRead::Byte(b) => b,
        ByteRead::Timeout | ByteRead::Eof => return Ok(Key::Esc),
        ByteRead::Interrupted => return Ok(Key::CtrlC),
        ByteRead::Resized => return Ok(Key::Resized),
    };

    match second {
        b'[' => parse_csi(input),
        b'O' => parse_ss3(input),
        0x1b => Ok(Key::Esc),
        _ => Ok(Key::Unknown),
    }
}

fn parse_ss3(input: &mut dyn ByteInput) -> io::Result<Key> {
    let code = match input.next_byte(Some(ESC_SEQ_TIMEOUT_MS))? {
        ByteRead::Byte(b) => b,
        ByteRead::Interrupted => return Ok(Key::CtrlC),
        _ => return Ok(Key::Unknown),
    };
    Ok(match code {
        b'A' => Key::Up,
        b'B' => Key::Down,
        b'C' => Key::Right,
        b'D' => Key::Left,
        b'H' => Key::Home,
        b'F' => Key::End,
        _ => Key::Unknown,
    })
}

fn parse_csi(input: &mut dyn ByteInput) -> io::Result<Key> {
    let mut params = [0u8; MAX_CSI_PARAMS];
    let mut len = 0usize;
    let final_byte = loop {
        match input.next_byte(Some(ESC_SEQ_TIMEOUT_MS))? {
            ByteRead::Byte(b) if (0x40..=0x7e).contains(&b) => break b,
            ByteRead::Byte(b) if (0x20..=0x3f).contains(&b) => {
                if len < MAX_CSI_PARAMS {
                    params[len] = b;
                    len += 1;
                }
            }
            ByteRead::Interrupted => return Ok(Key::CtrlC),
            _ => return Ok(Key::Unknown),
        }
    };

    let p = &params[..len];
    match final_byte {
        b'A' => Ok(Key::Up),
        b'B' => Ok(Key::Down),
        b'C' => Ok(Key::Right),
        b'D' => Ok(Key::Left),
        b'H' => Ok(Key::Home),
        b'F' => Ok(Key::End),
        b'~' => match p {
            b"1" | b"7" => Ok(Key::Home),
            b"3" => Ok(Key::Delete),
            b"4" | b"8" => Ok(Key::End),
            b"200" => read_bracketed_paste(input),
            _ => Ok(Key::Unknown),
        },
        _ => Ok(Key::Unknown),
    }
}

fn read_bracketed_paste(input: &mut dyn ByteInput) -> io::Result<Key> {
    const END_MARKER: &[u8] = b"\x1b[201~";
    let mut buf = Vec::new();
    while buf.len() < MAX_PASTE_BYTES {
        match input.next_byte(Some(ESC_SEQ_TIMEOUT_MS))? {
            ByteRead::Byte(b) => {
                buf.push(b);
                if buf.ends_with(END_MARKER) {
                    buf.truncate(buf.len() - END_MARKER.len());
                    break;
                }
            }
            ByteRead::Interrupted => return Ok(Key::CtrlC),
            ByteRead::Timeout | ByteRead::Eof | ByteRead::Resized => break,
        }
    }
    let text: String = String::from_utf8_lossy(&buf)
        .chars()
        .filter(|&c| !c.is_control())
        .collect();
    Ok(Key::Paste(text))
}

fn parse_utf8_char(first: u8, input: &mut dyn ByteInput) -> io::Result<Key> {
    let expected = if first < 0xe0 {
        2
    } else if first < 0xf0 {
        3
    } else {
        4
    };
    let mut bytes = [first, 0, 0, 0];
    for slot in &mut bytes[1..expected] {
        match input.next_byte(Some(ESC_SEQ_TIMEOUT_MS))? {
            ByteRead::Byte(b) if (b & 0xc0) == 0x80 => *slot = b,
            ByteRead::Interrupted => return Ok(Key::CtrlC),
            _ => return Ok(Key::Unknown),
        }
    }
    match std::str::from_utf8(&bytes[..expected]) {
        Ok(s) => Ok(s.chars().next().map_or(Key::Unknown, Key::Char)),
        Err(_) => Ok(Key::Unknown),
    }
}

// ---------------------------------------------------------------------------
// Pure rendering functions (tested over fake TermProfile)
// ---------------------------------------------------------------------------

fn max_line_cols(st: &Style) -> usize {
    st.width().saturating_sub(1).max(1)
}

fn render_header(title: &str, state: PromptState, st: &Style) -> String {
    let badge = match state {
        PromptState::Active => st.accent(st.glyphs.prompt_active),
        PromptState::Submitted => st.success(st.glyphs.prompt_done),
        PromptState::Cancelled => st.err_glyph(),
    };
    let line = format!("{badge}  {}", st.bold(title));
    st.truncate(&line, max_line_cols(st))
}

fn render_rail_line(content: &str, st: &Style) -> String {
    let line = format!("{}  {content}", st.dim(st.glyphs.rail_bar));
    st.truncate(&line, max_line_cols(st))
}

fn render_footer(hint: &str, error: Option<&str>, st: &Style) -> String {
    let end = st.glyphs.rail_end;
    let line = match error {
        Some(err) => format!("{}  {}", st.error(end), st.error(err)),
        None => format!("{}  {}", st.dim(end), st.dim(hint)),
    };
    st.truncate(&line, max_line_cols(st))
}

fn render_settled(title: &str, value: &str, state: PromptState, st: &Style) -> String {
    let head = render_header(title, state, st);
    let body = match state {
        PromptState::Cancelled => render_rail_line(&st.dim("Cancelled"), st),
        _ => render_rail_line(&st.dim(value), st),
    };
    format!("{head}\n{body}")
}

fn radio_glyph(active: bool, st: &Style) -> &'static str {
    if st.utf8() {
        if active {
            "●"
        } else {
            "○"
        }
    } else if active {
        ">"
    } else {
        " "
    }
}

fn format_option_suffix(opt: &SelectOption, st: &Style) -> String {
    if let Some(reason) = &opt.disabled {
        return format!("  {}", st.warning(&format!("({reason})")));
    }
    if let Some(hint) = &opt.hint {
        return format!("  {}", st.dim(hint));
    }
    String::new()
}

/// Pure renderer for a `text` prompt over [`TermProfile`].
pub fn render_text_prompt(
    title: &str,
    value: &str,
    placeholder: Option<&str>,
    error: Option<&str>,
    state: PromptState,
    profile: TermProfile,
) -> String {
    let st = Style::new(profile);
    if state != PromptState::Active {
        let shown = if value.is_empty() { "(empty)" } else { value };
        return render_settled(title, shown, state, &st);
    }
    let body = if value.is_empty() {
        match placeholder {
            Some(ph) if !ph.is_empty() => st.dim(ph),
            _ => String::new(),
        }
    } else {
        value.to_string()
    };
    let hint = if st.utf8() {
        "Enter to submit · Esc to cancel"
    } else {
        "Enter to submit | Esc to cancel"
    };
    format!(
        "{}\n{}\n{}",
        render_header(title, state, &st),
        render_rail_line(&body, &st),
        render_footer(hint, error, &st),
    )
}

/// Pure renderer for a single-choice `select` prompt over [`TermProfile`].
pub fn render_select_prompt(
    title: &str,
    options: &[SelectOption],
    cursor: usize,
    state: PromptState,
    profile: TermProfile,
) -> String {
    let st = Style::new(profile);
    if state != PromptState::Active {
        let chosen = options
            .get(cursor)
            .map(|o| match &o.hint {
                Some(h) => format!("{}  {h}", o.label),
                None => o.label.clone(),
            })
            .unwrap_or_default();
        return render_settled(title, &chosen, state, &st);
    }

    let mut lines = Vec::with_capacity(options.len() + 2);
    lines.push(render_header(title, state, &st));
    for (idx, opt) in options.iter().enumerate() {
        let suffix = format_option_suffix(opt, &st);
        let row = if opt.disabled.is_some() {
            format!("{} {}{suffix}", st.dim("-"), st.dim(&opt.label))
        } else if idx == cursor {
            let dot = st.accent(radio_glyph(true, &st));
            format!("{dot} {}{suffix}", st.bold(&opt.label))
        } else {
            let dot = st.dim(radio_glyph(false, &st));
            format!("{dot} {}{suffix}", opt.label)
        };
        lines.push(render_rail_line(&row, &st));
    }
    let hint = if st.utf8() {
        "↑/↓ to move · Enter to select · Esc to cancel"
    } else {
        "Up/Down to move | Enter to select | Esc to cancel"
    };
    lines.push(render_footer(hint, None, &st));
    lines.join("\n")
}

/// Pure renderer for a `multiselect` prompt over [`TermProfile`].
pub fn render_multiselect_prompt(
    title: &str,
    options: &[SelectOption],
    cursor: usize,
    selected: &[bool],
    error: Option<&str>,
    state: PromptState,
    profile: TermProfile,
) -> String {
    let st = Style::new(profile);
    if state != PromptState::Active {
        let chosen: Vec<&str> = options
            .iter()
            .enumerate()
            .filter(|(i, o)| o.is_enabled() && selected.get(*i).copied().unwrap_or(false))
            .map(|(_, o)| o.label.as_str())
            .collect();
        let summary = if chosen.is_empty() {
            "(none)".to_string()
        } else {
            chosen.join(", ")
        };
        return render_settled(title, &summary, state, &st);
    }

    let mut lines = Vec::with_capacity(options.len() + 2);
    lines.push(render_header(title, state, &st));
    for (idx, opt) in options.iter().enumerate() {
        let checked = selected.get(idx).copied().unwrap_or(false);
        let suffix = format_option_suffix(opt, &st);
        let row = if opt.disabled.is_some() {
            format!("  {} {}{suffix}", st.dim("-"), st.dim(&opt.label))
        } else {
            let pointer = if idx == cursor {
                st.accent(st.glyphs.arrow)
            } else {
                " ".to_string()
            };
            let box_glyph = if checked {
                st.success(st.glyphs.check_on)
            } else {
                st.dim(st.glyphs.check_off)
            };
            let label = if idx == cursor {
                st.bold(&opt.label)
            } else {
                opt.label.clone()
            };
            format!("{pointer} {box_glyph} {label}{suffix}")
        };
        lines.push(render_rail_line(&row, &st));
    }
    let hint = if st.utf8() {
        "↑/↓ to move · Space to toggle · Enter to confirm"
    } else {
        "Up/Down to move | Space to toggle | Enter to confirm"
    };
    lines.push(render_footer(hint, error, &st));
    lines.join("\n")
}

/// Pure renderer for a yes/no `confirm` prompt over [`TermProfile`].
pub fn render_confirm_prompt(
    title: &str,
    value: bool,
    state: PromptState,
    profile: TermProfile,
) -> String {
    let st = Style::new(profile);
    if state != PromptState::Active {
        return render_settled(title, if value { "Yes" } else { "No" }, state, &st);
    }
    let yes = if value {
        format!("{} {}", st.accent(radio_glyph(true, &st)), st.bold("Yes"))
    } else {
        format!("{} {}", st.dim(radio_glyph(false, &st)), st.dim("Yes"))
    };
    let no = if !value {
        format!("{} {}", st.accent(radio_glyph(true, &st)), st.bold("No"))
    } else {
        format!("{} {}", st.dim(radio_glyph(false, &st)), st.dim("No"))
    };
    let body = format!("{yes}  {}  {no}", st.dim("/"));
    let hint = if st.utf8() {
        "←/→ or y/n · Enter to confirm · Esc to cancel"
    } else {
        "Left/Right or y/n | Enter to confirm | Esc to cancel"
    };
    format!(
        "{}\n{}\n{}",
        render_header(title, state, &st),
        render_rail_line(&body, &st),
        render_footer(hint, None, &st),
    )
}

// ---------------------------------------------------------------------------
// Interactive prompt drivers (TTY-guarded + injectable ByteInput for tests)
// ---------------------------------------------------------------------------

struct FramePainter<'a> {
    out: &'a mut dyn Write,
    prev_lines: usize,
}

impl<'a> FramePainter<'a> {
    fn new(out: &'a mut dyn Write) -> Self {
        Self { out, prev_lines: 0 }
    }

    fn rewind(&mut self) -> io::Result<()> {
        if self.prev_lines > 1 {
            write!(self.out, "\x1b[{}A", self.prev_lines - 1)?;
        }
        if self.prev_lines > 0 {
            write!(self.out, "\r\x1b[J")?;
        }
        Ok(())
    }

    fn draw(&mut self, frame: &str) -> io::Result<()> {
        self.rewind()?;
        self.out.write_all(frame.as_bytes())?;
        self.out.flush()?;
        self.prev_lines = frame.lines().count().max(1);
        Ok(())
    }

    fn finish(&mut self, frame: &str) -> io::Result<()> {
        self.rewind()?;
        self.out.write_all(frame.as_bytes())?;
        self.out.write_all(b"\n")?;
        self.out.flush()?;
        self.prev_lines = 0;
        Ok(())
    }
}

fn live_profile(base: TermProfile, live_tty: bool) -> TermProfile {
    if live_tty {
        TermProfile {
            width: term::width(),
            color: base.color,
            utf8: base.utf8,
        }
    } else {
        base
    }
}

fn run_in_raw_tty<T, F>(caps: &TermCaps, f: F) -> Result<T, PromptError>
where
    F: FnOnce(&mut dyn ByteInput, TermProfile) -> Result<T, PromptError>,
{
    if !caps.is_interactive() {
        return Err(PromptError::NonInteractive);
    }
    #[cfg(unix)]
    {
        let _raw = term::enter_raw_mode().map_err(|e| PromptError::Io(e.to_string()))?;
        let _cursor = term::hide_cursor();
        let mut input = StdinFdInput { fd: 0 };
        f(&mut input, caps.stderr_profile())
    }
    #[cfg(not(unix))]
    {
        let _ = f;
        Err(PromptError::NonInteractive)
    }
}

/// Interactive `text` prompt writing to stderr (requires `caps.is_interactive()`).
pub fn prompt_text(
    title: &str,
    default: Option<&str>,
    placeholder: Option<&str>,
    validate: Option<&dyn Fn(&str) -> Result<(), String>>,
    caps: &TermCaps,
    err: &mut dyn Write,
) -> Result<String, PromptError> {
    run_in_raw_tty(caps, |input, profile| {
        run_text_with_input(
            title,
            default,
            placeholder,
            validate,
            input,
            err,
            profile,
            true,
        )
    })
}

/// Interactive `select` prompt writing to stderr (requires `caps.is_interactive()`).
pub fn prompt_select(
    title: &str,
    options: &[SelectOption],
    initial: usize,
    caps: &TermCaps,
    err: &mut dyn Write,
) -> Result<usize, PromptError> {
    run_in_raw_tty(caps, |input, profile| {
        run_select_with_input(title, options, initial, input, err, profile, true)
    })
}

/// Interactive `multiselect` prompt writing to stderr (requires `caps.is_interactive()`).
pub fn prompt_multiselect(
    title: &str,
    options: &[SelectOption],
    initial: &[bool],
    caps: &TermCaps,
    err: &mut dyn Write,
) -> Result<Vec<usize>, PromptError> {
    run_in_raw_tty(caps, |input, profile| {
        run_multiselect_with_input(title, options, initial, input, err, profile, true)
    })
}

/// Interactive `confirm` prompt writing to stderr (requires `caps.is_interactive()`).
pub fn prompt_confirm(
    title: &str,
    default: bool,
    caps: &TermCaps,
    err: &mut dyn Write,
) -> Result<bool, PromptError> {
    run_in_raw_tty(caps, |input, profile| {
        run_confirm_with_input(title, default, input, err, profile, true)
    })
}

/// Testable `text` prompt driver over an explicit [`ByteInput`] and [`TermProfile`].
#[allow(clippy::too_many_arguments)]
pub fn run_text_with_input(
    title: &str,
    default: Option<&str>,
    placeholder: Option<&str>,
    validate: Option<&dyn Fn(&str) -> Result<(), String>>,
    input: &mut dyn ByteInput,
    out: &mut dyn Write,
    base_profile: TermProfile,
    live_tty: bool,
) -> Result<String, PromptError> {
    let mut chars: Vec<char> = Vec::new();
    let mut cursor: usize = 0;
    let mut error: Option<String> = None;
    let shown_placeholder = placeholder.or(default);
    let mut painter = FramePainter::new(out);

    loop {
        let profile = live_profile(base_profile, live_tty);
        let text: String = chars.iter().collect();
        let frame = render_text_prompt(
            title,
            &text,
            shown_placeholder,
            error.as_deref(),
            PromptState::Active,
            profile,
        );
        painter
            .draw(&frame)
            .map_err(|e| PromptError::Io(e.to_string()))?;

        let key = read_key(input).map_err(|e| PromptError::Io(e.to_string()))?;
        match key {
            Key::CtrlC | Key::Esc | Key::CtrlD | Key::Eof => {
                let done = render_text_prompt(
                    title,
                    &text,
                    shown_placeholder,
                    None,
                    PromptState::Cancelled,
                    live_profile(base_profile, live_tty),
                );
                let _ = painter.finish(&done);
                return Err(PromptError::Cancelled);
            }
            Key::Enter => {
                let final_val = if chars.is_empty() {
                    default.unwrap_or("").to_string()
                } else {
                    text
                };
                if let Some(check) = validate {
                    if let Err(msg) = check(&final_val) {
                        error = Some(msg);
                        continue;
                    }
                }
                let done = render_text_prompt(
                    title,
                    &final_val,
                    shown_placeholder,
                    None,
                    PromptState::Submitted,
                    live_profile(base_profile, live_tty),
                );
                painter
                    .finish(&done)
                    .map_err(|e| PromptError::Io(e.to_string()))?;
                return Ok(final_val);
            }
            Key::Char(ch) => {
                chars.insert(cursor, ch);
                cursor += 1;
                error = None;
            }
            Key::Space => {
                chars.insert(cursor, ' ');
                cursor += 1;
                error = None;
            }
            Key::Paste(pasted) => {
                for ch in pasted.chars() {
                    chars.insert(cursor, ch);
                    cursor += 1;
                }
                error = None;
            }
            Key::Backspace => {
                if cursor > 0 {
                    cursor -= 1;
                    chars.remove(cursor);
                    error = None;
                }
            }
            Key::Delete => {
                if cursor < chars.len() {
                    chars.remove(cursor);
                    error = None;
                }
            }
            Key::Left => cursor = cursor.saturating_sub(1),
            Key::Right => cursor = (cursor + 1).min(chars.len()),
            Key::Home | Key::CtrlA => cursor = 0,
            Key::End | Key::CtrlE => cursor = chars.len(),
            Key::CtrlU => {
                chars.clear();
                cursor = 0;
                error = None;
            }
            Key::Resized | Key::Up | Key::Down | Key::Tab | Key::Unknown => {}
        }
    }
}

fn find_enabled_start(options: &[SelectOption], preferred: usize) -> Option<usize> {
    if let Some(opt) = options.get(preferred) {
        if opt.is_enabled() {
            return Some(preferred);
        }
    }
    options.iter().position(SelectOption::is_enabled)
}

fn step_enabled(options: &[SelectOption], current: usize, delta: isize) -> usize {
    if options.is_empty() {
        return 0;
    }
    let len = options.len() as isize;
    let mut idx = current as isize;
    for _ in 0..options.len() {
        idx = (idx + delta).rem_euclid(len);
        if options[idx as usize].is_enabled() {
            return idx as usize;
        }
    }
    current
}

/// Testable `select` prompt driver over an explicit [`ByteInput`] and [`TermProfile`].
pub fn run_select_with_input(
    title: &str,
    options: &[SelectOption],
    initial: usize,
    input: &mut dyn ByteInput,
    out: &mut dyn Write,
    base_profile: TermProfile,
    live_tty: bool,
) -> Result<usize, PromptError> {
    let Some(mut cursor) = find_enabled_start(options, initial) else {
        return Err(PromptError::Invalid("No selectable options".into()));
    };
    let mut painter = FramePainter::new(out);

    loop {
        let frame = render_select_prompt(
            title,
            options,
            cursor,
            PromptState::Active,
            live_profile(base_profile, live_tty),
        );
        painter
            .draw(&frame)
            .map_err(|e| PromptError::Io(e.to_string()))?;

        let key = read_key(input).map_err(|e| PromptError::Io(e.to_string()))?;
        match key {
            Key::CtrlC | Key::Esc | Key::CtrlD | Key::Eof => {
                let done = render_select_prompt(
                    title,
                    options,
                    cursor,
                    PromptState::Cancelled,
                    live_profile(base_profile, live_tty),
                );
                let _ = painter.finish(&done);
                return Err(PromptError::Cancelled);
            }
            Key::Up | Key::Char('k') => cursor = step_enabled(options, cursor, -1),
            Key::Down | Key::Char('j') => cursor = step_enabled(options, cursor, 1),
            Key::Home => {
                if let Some(first) = options.iter().position(SelectOption::is_enabled) {
                    cursor = first;
                }
            }
            Key::End => {
                if let Some(last) = options.iter().rposition(SelectOption::is_enabled) {
                    cursor = last;
                }
            }
            Key::Enter => {
                let done = render_select_prompt(
                    title,
                    options,
                    cursor,
                    PromptState::Submitted,
                    live_profile(base_profile, live_tty),
                );
                painter
                    .finish(&done)
                    .map_err(|e| PromptError::Io(e.to_string()))?;
                return Ok(cursor);
            }
            _ => {}
        }
    }
}

/// Testable `multiselect` prompt driver over an explicit [`ByteInput`] and [`TermProfile`].
pub fn run_multiselect_with_input(
    title: &str,
    options: &[SelectOption],
    initial: &[bool],
    input: &mut dyn ByteInput,
    out: &mut dyn Write,
    base_profile: TermProfile,
    live_tty: bool,
) -> Result<Vec<usize>, PromptError> {
    let Some(mut cursor) = find_enabled_start(options, 0) else {
        return Err(PromptError::Invalid("No selectable options".into()));
    };
    let mut selected: Vec<bool> = options
        .iter()
        .enumerate()
        .map(|(i, o)| o.is_enabled() && initial.get(i).copied().unwrap_or(false))
        .collect();
    let mut painter = FramePainter::new(out);

    loop {
        let frame = render_multiselect_prompt(
            title,
            options,
            cursor,
            &selected,
            None,
            PromptState::Active,
            live_profile(base_profile, live_tty),
        );
        painter
            .draw(&frame)
            .map_err(|e| PromptError::Io(e.to_string()))?;

        let key = read_key(input).map_err(|e| PromptError::Io(e.to_string()))?;
        match key {
            Key::CtrlC | Key::Esc | Key::CtrlD | Key::Eof => {
                let done = render_multiselect_prompt(
                    title,
                    options,
                    cursor,
                    &selected,
                    None,
                    PromptState::Cancelled,
                    live_profile(base_profile, live_tty),
                );
                let _ = painter.finish(&done);
                return Err(PromptError::Cancelled);
            }
            Key::Up | Key::Char('k') => cursor = step_enabled(options, cursor, -1),
            Key::Down | Key::Char('j') => cursor = step_enabled(options, cursor, 1),
            Key::Space => {
                if options[cursor].is_enabled() {
                    selected[cursor] = !selected[cursor];
                }
            }
            Key::Enter => {
                let done = render_multiselect_prompt(
                    title,
                    options,
                    cursor,
                    &selected,
                    None,
                    PromptState::Submitted,
                    live_profile(base_profile, live_tty),
                );
                painter
                    .finish(&done)
                    .map_err(|e| PromptError::Io(e.to_string()))?;
                let indices = selected
                    .iter()
                    .enumerate()
                    .filter_map(|(i, &on)| on.then_some(i))
                    .collect();
                return Ok(indices);
            }
            _ => {}
        }
    }
}

/// Testable `confirm` prompt driver over an explicit [`ByteInput`] and [`TermProfile`].
pub fn run_confirm_with_input(
    title: &str,
    default: bool,
    input: &mut dyn ByteInput,
    out: &mut dyn Write,
    base_profile: TermProfile,
    live_tty: bool,
) -> Result<bool, PromptError> {
    let mut value = default;
    let mut painter = FramePainter::new(out);

    loop {
        let frame = render_confirm_prompt(
            title,
            value,
            PromptState::Active,
            live_profile(base_profile, live_tty),
        );
        painter
            .draw(&frame)
            .map_err(|e| PromptError::Io(e.to_string()))?;

        let key = read_key(input).map_err(|e| PromptError::Io(e.to_string()))?;
        match key {
            Key::CtrlC | Key::Esc | Key::CtrlD | Key::Eof => {
                let done = render_confirm_prompt(
                    title,
                    value,
                    PromptState::Cancelled,
                    live_profile(base_profile, live_tty),
                );
                let _ = painter.finish(&done);
                return Err(PromptError::Cancelled);
            }
            Key::Left | Key::Right | Key::Up | Key::Down | Key::Space | Key::Tab => {
                value = !value;
            }
            Key::Char('y' | 'Y') => value = true,
            Key::Char('n' | 'N') => value = false,
            Key::Enter => {
                let done = render_confirm_prompt(
                    title,
                    value,
                    PromptState::Submitted,
                    live_profile(base_profile, live_tty),
                );
                painter
                    .finish(&done)
                    .map_err(|e| PromptError::Io(e.to_string()))?;
                return Ok(value);
            }
            _ => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::style::{strip_ansi, visible_width};

    #[test]
    fn key_reader_table_parses_arrows_editing_control_paste_and_odd_sequences() {
        let table: &[(&str, &[u8], Vec<Key>)] = &[
            (
                "csi arrows",
                b"\x1b[A\x1b[B\x1b[C\x1b[D",
                vec![Key::Up, Key::Down, Key::Right, Key::Left],
            ),
            (
                "ss3 arrows",
                b"\x1bOA\x1bOB\x1bOC\x1bOD",
                vec![Key::Up, Key::Down, Key::Right, Key::Left],
            ),
            (
                "modified arrows",
                b"\x1b[1;5A\x1b[1;2B",
                vec![Key::Up, Key::Down],
            ),
            (
                "home end delete",
                b"\x1b[H\x1b[F\x1bOH\x1bOF\x1b[1~\x1b[4~\x1b[3~",
                vec![
                    Key::Home,
                    Key::End,
                    Key::Home,
                    Key::End,
                    Key::Home,
                    Key::End,
                    Key::Delete,
                ],
            ),
            (
                "enter space tab backspace",
                b"\r\n \t\x7f\x08",
                vec![
                    Key::Enter,
                    Key::Enter,
                    Key::Space,
                    Key::Tab,
                    Key::Backspace,
                    Key::Backspace,
                ],
            ),
            (
                "ctrl keys",
                b"\x03\x04\x01\x05\x15",
                vec![Key::CtrlC, Key::CtrlD, Key::CtrlA, Key::CtrlE, Key::CtrlU],
            ),
            ("bare esc at eof", b"\x1b", vec![Key::Esc]),
            ("double esc", b"\x1b\x1b", vec![Key::Esc]),
            (
                "ascii chars",
                b"abZ0-_",
                vec![
                    Key::Char('a'),
                    Key::Char('b'),
                    Key::Char('Z'),
                    Key::Char('0'),
                    Key::Char('-'),
                    Key::Char('_'),
                ],
            ),
            (
                "utf8 multibyte",
                "é✓🚀".as_bytes(),
                vec![Key::Char('é'), Key::Char('✓'), Key::Char('🚀')],
            ),
            (
                "bracketed paste",
                b"\x1b[200~hello\r\n world\x1b[201~",
                vec![Key::Paste("hello world".into())],
            ),
            (
                "unknown csi swallowed",
                b"\x1b[5~\x1b[1;5P\x1b[<0;10;5Ma",
                vec![Key::Unknown, Key::Unknown, Key::Unknown, Key::Char('a')],
            ),
            (
                "unknown alt swallowed",
                b"\x1bxz",
                vec![Key::Unknown, Key::Char('z')],
            ),
        ];
        for (name, raw, expected) in table {
            assert_eq!(parse_keys(raw), *expected, "case '{name}' failed");
        }

        // Bare Esc followed by timeout then 'a' yields Esc then Char('a').
        let mut scripted = ScriptedInput::from_events(vec![
            ByteRead::Byte(0x1b),
            ByteRead::Timeout,
            ByteRead::Byte(b'a'),
        ]);
        assert_eq!(read_key(&mut scripted).unwrap(), Key::Esc);
        assert_eq!(read_key(&mut scripted).unwrap(), Key::Char('a'));
    }

    #[test]
    fn pure_prompt_render_snapshots_across_profiles_and_narrow_widths() {
        let plain = TermProfile::plain(80);
        let rich = TermProfile::rich(80);
        let ascii = TermProfile::ascii(80);
        let narrow = TermProfile::plain(30);

        // 1. Text prompt
        let text_active = render_text_prompt(
            "Project name",
            "coffee",
            Some("my-app"),
            None,
            PromptState::Active,
            plain,
        );
        assert_eq!(
            text_active,
            "◆  Project name\n│  coffee\n└  Enter to submit · Esc to cancel"
        );
        let text_rich = render_text_prompt(
            "Project name",
            "coffee",
            Some("my-app"),
            None,
            PromptState::Active,
            rich,
        );
        assert!(text_rich.contains("\x1b[36m◆\x1b[0m"));
        assert_eq!(strip_ansi(&text_rich), text_active);
        let text_ascii = render_text_prompt(
            "Project name",
            "",
            Some("my-app"),
            Some("Name required"),
            PromptState::Active,
            ascii,
        );
        assert_eq!(text_ascii, "*  Project name\n|  my-app\n+  Name required");
        let text_done = render_text_prompt(
            "Project name",
            "coffee",
            None,
            None,
            PromptState::Submitted,
            plain,
        );
        assert_eq!(text_done, "◇  Project name\n│  coffee");

        // 2. Select prompt with disabled unauthorized/offline devices
        let opts = vec![
            SelectOption::new("emulator-5554", "emulator-5554").with_hint("Pixel 8"),
            SelectOption::new("emulator-5556", "emulator-5556").with_hint("Pixel 7"),
            SelectOption::new("R5CT123", "R5CT123").with_disabled("unauthorized"),
        ];
        let sel_plain = render_select_prompt(
            "Select a target device",
            &opts,
            1,
            PromptState::Active,
            plain,
        );
        assert_eq!(
            sel_plain,
            concat!(
                "◆  Select a target device\n",
                "│  ○ emulator-5554  Pixel 8\n",
                "│  ● emulator-5556  Pixel 7\n",
                "│  - R5CT123  (unauthorized)\n",
                "└  ↑/↓ to move · Enter to select · Esc to cancel",
            )
        );
        let sel_rich = render_select_prompt(
            "Select a target device",
            &opts,
            1,
            PromptState::Active,
            rich,
        );
        assert_eq!(strip_ansi(&sel_rich), sel_plain);
        let sel_ascii = render_select_prompt(
            "Select a target device",
            &opts,
            0,
            PromptState::Active,
            ascii,
        );
        assert!(
            sel_ascii.contains("|  > emulator-5554  Pixel 8"),
            "{sel_ascii}"
        );
        assert!(
            sel_ascii.contains("|  - R5CT123  (unauthorized)"),
            "{sel_ascii}"
        );

        // 3. Multiselect prompt
        let feat_opts = vec![
            SelectOption::new("routes", "File-based routing"),
            SelectOption::new("inject", "Dependency injection"),
        ];
        let multi_plain = render_multiselect_prompt(
            "Features",
            &feat_opts,
            0,
            &[true, false],
            None,
            PromptState::Active,
            plain,
        );
        assert_eq!(
            multi_plain,
            concat!(
                "◆  Features\n",
                "│  › ◼ File-based routing\n",
                "│    ◻ Dependency injection\n",
                "└  ↑/↓ to move · Space to toggle · Enter to confirm",
            )
        );
        let multi_ascii = render_multiselect_prompt(
            "Features",
            &feat_opts,
            0,
            &[true, false],
            None,
            PromptState::Active,
            ascii,
        );
        assert!(
            multi_ascii.contains("|  > [x] File-based routing"),
            "{multi_ascii}"
        );
        assert!(
            multi_ascii.contains("|    [ ] Dependency injection"),
            "{multi_ascii}"
        );

        // 4. Confirm prompt
        let conf_plain = render_confirm_prompt("Install skills?", true, PromptState::Active, plain);
        assert_eq!(
            conf_plain,
            "◆  Install skills?\n│  ● Yes  /  ○ No\n└  ←/→ or y/n · Enter to confirm · Esc to cancel"
        );
        let conf_done =
            render_confirm_prompt("Install skills?", false, PromptState::Submitted, plain);
        assert_eq!(conf_done, "◇  Install skills?\n│  No");

        // 5. Narrow width never exceeds width - 1 on any line.
        for rendered in [
            render_text_prompt(
                "Very long project title here",
                "very-long-app-name-for-narrow",
                None,
                None,
                PromptState::Active,
                narrow,
            ),
            render_select_prompt(
                "Select a very long target device name",
                &opts,
                0,
                PromptState::Active,
                narrow,
            ),
            render_multiselect_prompt(
                "Select many features for your app",
                &feat_opts,
                0,
                &[true, true],
                None,
                PromptState::Active,
                narrow,
            ),
            render_confirm_prompt(
                "Proceed with a very long confirmation prompt?",
                true,
                PromptState::Active,
                narrow,
            ),
        ] {
            for line in rendered.lines() {
                assert!(
                    visible_width(line) < narrow.width,
                    "line exceeded width {}: {line:?}",
                    narrow.width
                );
            }
        }
    }

    #[test]
    fn interactive_drivers_handle_editing_navigation_toggles_and_cancellation() {
        let plain = TermProfile::plain(80);

        // Text with backspace, left arrow insert, paste, validation rejection, then submit.
        let mut input =
            ScriptedInput::from_bytes(b"\rbad\x15coffe\x1b[De\x1b[C\x1b[200~-app\x1b[201~\r");
        let mut out = Vec::new();
        let validator = |s: &str| {
            if s.len() < 4 {
                Err("Must be at least 4 chars".into())
            } else {
                Ok(())
            }
        };
        let res = run_text_with_input(
            "Name",
            None,
            Some("demo"),
            Some(&validator),
            &mut input,
            &mut out,
            plain,
            false,
        )
        .unwrap();
        assert_eq!(res, "coffee-app");
        assert!(String::from_utf8(out)
            .unwrap()
            .contains("Must be at least 4 chars"));

        // Select skips disabled option when stepping down/up.
        let opts = vec![
            SelectOption::new("a", "Device A"),
            SelectOption::new("b", "Device B").with_disabled("offline"),
            SelectOption::new("c", "Device C"),
        ];
        let mut sel_in = ScriptedInput::from_bytes(b"\x1b[B\r");
        let mut sel_out = Vec::new();
        let chosen =
            run_select_with_input("Device", &opts, 0, &mut sel_in, &mut sel_out, plain, false)
                .unwrap();
        assert_eq!(
            chosen, 2,
            "Down from 0 must skip disabled index 1 and land on 2"
        );

        // Multiselect toggles with Space and submits indices.
        let mut m_in = ScriptedInput::from_bytes(b" \x1b[B \r");
        let mut m_out = Vec::new();
        let picked = run_multiselect_with_input(
            "Features",
            &opts,
            &[false, false, false],
            &mut m_in,
            &mut m_out,
            plain,
            false,
        )
        .unwrap();
        assert_eq!(picked, vec![0, 2]);

        // Confirm toggles with arrows / y / n.
        let mut c_in = ScriptedInput::from_bytes(b"\x1b[C\r");
        let mut c_out = Vec::new();
        assert!(
            !run_confirm_with_input("Continue?", true, &mut c_in, &mut c_out, plain, false)
                .unwrap()
        );

        // Esc cancels with PromptError::Cancelled.
        let mut esc_in = ScriptedInput::from_bytes(b"\x1b");
        let mut esc_out = Vec::new();
        assert_eq!(
            run_confirm_with_input("Continue?", true, &mut esc_in, &mut esc_out, plain, false),
            Err(PromptError::Cancelled)
        );

        // Non-interactive TermCaps refuses every prompt immediately.
        let non_tty = TermCaps::non_interactive_plain(false);
        let mut sink = Vec::new();
        assert_eq!(
            prompt_text("Name", None, None, None, &non_tty, &mut sink),
            Err(PromptError::NonInteractive)
        );
        assert_eq!(
            prompt_select("Pick", &opts, 0, &non_tty, &mut sink),
            Err(PromptError::NonInteractive)
        );
        assert_eq!(
            prompt_multiselect("Pick", &opts, &[], &non_tty, &mut sink),
            Err(PromptError::NonInteractive)
        );
        assert_eq!(
            prompt_confirm("Ok?", true, &non_tty, &mut sink),
            Err(PromptError::NonInteractive)
        );
        assert!(sink.is_empty(), "non-interactive prompt must write nothing");
    }
}
