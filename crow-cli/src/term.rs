//! Terminal capabilities, size detection (`TIOCGWINSZ` + `SIGWINCH`), cursor control, raw mode,
//! and guaranteed restoration across normal exit, error return, panic, `SIGINT`, `SIGTERM`, and
//! `SIGTSTP`/`SIGCONT`.
//!
//! Zero external crates — std plus POSIX `extern "C"` calls on Unix.

use std::collections::BTreeMap;
use std::env;
use std::io::{self, IsTerminal};
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU16, AtomicU8, Ordering};
use std::sync::Once;

/// Process exit codes defined in `docs/proposal/CLI.md`.
pub const EXIT_OK: i32 = 0;
pub const EXIT_FAILED: i32 = 1;
pub const EXIT_USAGE: i32 = 2;
pub const EXIT_DAEMON_STOPPED: i32 = 3;
pub const EXIT_INTERRUPTED: i32 = 130;

/// Pure terminal rendering profile (width, color, UTF-8) used by all rendering functions so output
/// can be unit-tested deterministically over a fake terminal.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TermProfile {
    pub width: usize,
    pub color: bool,
    pub utf8: bool,
}

impl TermProfile {
    /// Plain non-TTY / `NO_COLOR` profile with UTF-8 glyphs.
    pub const fn plain(width: usize) -> Self {
        Self {
            width,
            color: false,
            utf8: true,
        }
    }

    /// Plain ASCII fallback profile (non-UTF-8 locale or `TERM=dumb`).
    pub const fn ascii(width: usize) -> Self {
        Self {
            width,
            color: false,
            utf8: false,
        }
    }

    /// Interactive UTF-8 color profile.
    pub const fn rich(width: usize) -> Self {
        Self {
            width,
            color: true,
            utf8: true,
        }
    }
}

/// Detected terminal and environment capabilities for a single CLI invocation.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TermCaps {
    pub stdin_tty: bool,
    pub stdout_tty: bool,
    pub stderr_tty: bool,
    pub ci: bool,
    pub dumb: bool,
    pub no_color_env: bool,
    pub force_color_env: bool,
    pub utf8: bool,
    pub width: usize,
    pub height: usize,
    pub json: bool,
    pub yes: bool,
    pub no_color_flag: bool,
    pub quiet: bool,
    pub verbose: bool,
}

impl TermCaps {
    /// Detects capabilities from the live process environment, stdio TTY state, and terminal size.
    ///
    /// Reads only the specific environment variables needed (avoiding full-environment copies on
    /// fast-path startup).
    pub fn detect(json: bool, yes: bool, no_color_flag: bool, quiet: bool, verbose: bool) -> Self {
        let mut env_vars = BTreeMap::new();
        for key in [
            "TERM",
            "CI",
            "GITHUB_ACTIONS",
            "GITLAB_CI",
            "BUILDKITE",
            "TF_BUILD",
            "JENKINS_URL",
            "NO_COLOR",
            "FORCE_COLOR",
            "CLICOLOR_FORCE",
            "LC_ALL",
            "LC_CTYPE",
            "LANG",
            "COLUMNS",
            "LINES",
        ] {
            if let Ok(val) = env::var(key) {
                env_vars.insert(key.to_string(), val);
            }
        }
        let (w, h) = size();
        Self::from_parts(
            io::stdin().is_terminal(),
            io::stdout().is_terminal(),
            io::stderr().is_terminal(),
            Some((w, h)),
            &env_vars,
            json,
            yes,
            no_color_flag,
            quiet,
            verbose,
        )
    }

    /// Pure constructor over explicit TTY flags, size, and environment variables for deterministic
    /// unit tests without mutating process state.
    #[allow(clippy::too_many_arguments)]
    pub fn from_parts(
        stdin_tty: bool,
        stdout_tty: bool,
        stderr_tty: bool,
        tty_size: Option<(u16, u16)>,
        env_vars: &BTreeMap<String, String>,
        json: bool,
        yes: bool,
        no_color_flag: bool,
        quiet: bool,
        verbose: bool,
    ) -> Self {
        let get = |k: &str| env_vars.get(k).map(String::as_str);
        let dumb = get("TERM").map_or(false, |t| t.eq_ignore_ascii_case("dumb"));
        let ci = detect_ci(get);
        let no_color_env = detect_no_color(get);
        let force_color_env = detect_force_color(get);
        let utf8 = detect_utf8(get, dumb);

        let (width, height) = resolve_dimensions(tty_size, get);

        Self {
            stdin_tty,
            stdout_tty,
            stderr_tty,
            ci,
            dumb,
            no_color_env,
            force_color_env,
            utf8,
            width,
            height,
            json,
            yes,
            no_color_flag,
            quiet,
            verbose,
        }
    }

    /// Non-interactive plain capabilities useful as a default for unit tests.
    pub fn non_interactive_plain(json: bool) -> Self {
        Self {
            stdin_tty: false,
            stdout_tty: false,
            stderr_tty: false,
            ci: false,
            dumb: false,
            no_color_env: false,
            force_color_env: false,
            utf8: true,
            width: 80,
            height: 24,
            json,
            yes: false,
            no_color_flag: false,
            quiet: false,
            verbose: false,
        }
    }

    /// Whether interactive prompts are allowed (`docs/proposal/CLI.md` Principle 1):
    /// stdin and stderr are terminals, no CI is detected, not `TERM=dumb`, and neither `--json`
    /// nor `--yes` is set.
    pub fn is_interactive(&self) -> bool {
        self.stdin_tty && self.stderr_tty && !self.ci && !self.dumb && !self.json && !self.yes
    }

    /// Whether live animated progress lines (spinners and `\r\x1b[2K` redraws) are enabled.
    ///
    /// Live animation runs only on a real terminal (stdout and stderr both TTYs) when not `--json`,
    /// not `--quiet`, not `TERM=dumb`, not CI, and neither `NO_COLOR` nor `--no-color` is set
    /// (`docs/proposal/CLI.md`). Piped runs and `NO_COLOR` emit settled lines only.
    pub fn live_progress(&self) -> bool {
        self.stderr_tty
            && self.stdout_tty
            && !self.ci
            && !self.dumb
            && !self.json
            && !self.quiet
            && !self.no_color_env
            && !self.no_color_flag
    }

    /// Whether ANSI colors should be emitted to stdout.
    pub fn color_stdout(&self) -> bool {
        self.color_for(self.stdout_tty)
    }

    /// Whether ANSI colors should be emitted to stderr.
    pub fn color_stderr(&self) -> bool {
        self.color_for(self.stderr_tty)
    }

    fn color_for(&self, stream_is_tty: bool) -> bool {
        if self.no_color_flag || self.json || self.no_color_env || self.dumb {
            return false;
        }
        if self.force_color_env {
            return true;
        }
        stream_is_tty
    }

    /// Pure rendering profile for stdout.
    pub fn stdout_profile(&self) -> TermProfile {
        TermProfile {
            width: self.width,
            color: self.color_stdout(),
            utf8: self.utf8,
        }
    }

    /// Pure rendering profile for stderr.
    pub fn stderr_profile(&self) -> TermProfile {
        TermProfile {
            width: self.width,
            color: self.color_stderr(),
            utf8: self.utf8,
        }
    }
}

/// Detects CI environments per `docs/proposal/CLI.md`:
/// `CI` set to anything other than `false` (and non-empty), or any of
/// `GITHUB_ACTIONS`, `GITLAB_CI`, `BUILDKITE`, `TF_BUILD`, `JENKINS_URL`.
pub fn detect_ci<'a, F>(get: F) -> bool
where
    F: Fn(&str) -> Option<&'a str>,
{
    if let Some(v) = get("CI") {
        let trimmed = v.trim();
        if !trimmed.is_empty() && !trimmed.eq_ignore_ascii_case("false") {
            return true;
        }
    }
    for key in [
        "GITHUB_ACTIONS",
        "GITLAB_CI",
        "BUILDKITE",
        "TF_BUILD",
        "JENKINS_URL",
    ] {
        if let Some(v) = get(key) {
            let trimmed = v.trim();
            if !trimmed.is_empty() && !trimmed.eq_ignore_ascii_case("false") {
                return true;
            }
        }
    }
    false
}

/// Checks `NO_COLOR` (standard no-color.org semantics: present and non-empty).
pub fn detect_no_color<'a, F>(get: F) -> bool
where
    F: Fn(&str) -> Option<&'a str>,
{
    get("NO_COLOR").map_or(false, |v| !v.is_empty())
}

/// Checks `FORCE_COLOR` or `CLICOLOR_FORCE` (present, non-empty, and not `"0"`).
pub fn detect_force_color<'a, F>(get: F) -> bool
where
    F: Fn(&str) -> Option<&'a str>,
{
    for key in ["FORCE_COLOR", "CLICOLOR_FORCE"] {
        if let Some(v) = get(key) {
            let trimmed = v.trim();
            if !trimmed.is_empty() && trimmed != "0" {
                return true;
            }
        }
    }
    false
}

/// Decides UTF-8 capability from `LC_ALL`, then `LC_CTYPE`, then `LANG`.
/// Always returns `false` when `TERM=dumb`.
pub fn detect_utf8<'a, F>(get: F, dumb: bool) -> bool
where
    F: Fn(&str) -> Option<&'a str>,
{
    if dumb {
        return false;
    }
    for key in ["LC_ALL", "LC_CTYPE", "LANG"] {
        if let Some(v) = get(key) {
            let trimmed = v.trim();
            if !trimmed.is_empty() {
                let lower = trimmed.to_ascii_lowercase();
                return lower.contains("utf-8") || lower.contains("utf8");
            }
        }
    }
    false
}

fn resolve_dimensions<'a, F>(tty_size: Option<(u16, u16)>, get: F) -> (usize, usize)
where
    F: Fn(&str) -> Option<&'a str>,
{
    let (tty_cols, tty_rows) = tty_size.unwrap_or((0, 0));
    let width = if tty_cols > 0 {
        usize::from(tty_cols)
    } else {
        get("COLUMNS")
            .and_then(|c| c.trim().parse::<usize>().ok())
            .filter(|&c| c > 0)
            .unwrap_or(80)
    };
    let height = if tty_rows > 0 {
        usize::from(tty_rows)
    } else {
        get("LINES")
            .and_then(|l| l.trim().parse::<usize>().ok())
            .filter(|&l| l > 0)
            .unwrap_or(24)
    };
    (width, height)
}

// ---------------------------------------------------------------------------
// Async-signal-safe terminal state, raw mode, cursor control, and signals
// ---------------------------------------------------------------------------

static INTERRUPTED: AtomicBool = AtomicBool::new(false);
static WINCH_DIRTY: AtomicBool = AtomicBool::new(true);
static RESIZED_EVENT: AtomicBool = AtomicBool::new(false);
static RESUMED_EVENT: AtomicBool = AtomicBool::new(false);
static CACHED_COLS: AtomicU16 = AtomicU16::new(0);
static CACHED_ROWS: AtomicU16 = AtomicU16::new(0);
static CURSOR_HIDDEN: AtomicBool = AtomicBool::new(false);
static CURSOR_FD: AtomicI32 = AtomicI32::new(2);
static RAW_ACTIVE: AtomicBool = AtomicBool::new(false);
static RAW_FD: AtomicI32 = AtomicI32::new(-1);
static WAS_RAW_BEFORE_STOP: AtomicBool = AtomicBool::new(false);
static WAS_CURSOR_HIDDEN_BEFORE_STOP: AtomicBool = AtomicBool::new(false);
static HANDLERS_INSTALLED: Once = Once::new();

/// Returns `true` if `SIGINT` (Ctrl-C) has been received.
pub fn is_interrupted() -> bool {
    INTERRUPTED.load(Ordering::SeqCst)
}

/// Clears the interrupted flag (useful in tests or after handling cancellation).
pub fn clear_interrupted() {
    INTERRUPTED.store(false, Ordering::SeqCst);
}

/// Returns `true` once after a `SIGWINCH` or `SIGCONT` event so interactive renderers can redraw.
pub fn take_resized() -> bool {
    RESIZED_EVENT.swap(false, Ordering::SeqCst)
}

/// Returns `true` once after the process resumed from `SIGTSTP` via `SIGCONT`.
pub fn take_resumed() -> bool {
    RESUMED_EVENT.swap(false, Ordering::SeqCst)
}

/// Returns the current terminal `(columns, rows)`, re-querying `ioctl(TIOCGWINSZ)` whenever
/// `SIGWINCH` has fired. Falls back to `COLUMNS`/`LINES`, then `(80, 24)`.
pub fn size() -> (u16, u16) {
    #[cfg(unix)]
    {
        if WINCH_DIRTY.swap(false, Ordering::SeqCst) || CACHED_COLS.load(Ordering::Relaxed) == 0 {
            if let Some((cols, rows)) = unix_impl::query_winsize() {
                CACHED_COLS.store(cols, Ordering::Relaxed);
                CACHED_ROWS.store(rows, Ordering::Relaxed);
                return (cols, rows);
            }
            CACHED_COLS.store(0, Ordering::Relaxed);
            CACHED_ROWS.store(0, Ordering::Relaxed);
        } else {
            let cols = CACHED_COLS.load(Ordering::Relaxed);
            let rows = CACHED_ROWS.load(Ordering::Relaxed);
            if cols > 0 {
                return (cols, rows);
            }
        }
    }
    let env_cols = env::var("COLUMNS")
        .ok()
        .and_then(|c| c.trim().parse::<u16>().ok())
        .filter(|&c| c > 0)
        .unwrap_or(80);
    let env_rows = env::var("LINES")
        .ok()
        .and_then(|r| r.trim().parse::<u16>().ok())
        .filter(|&r| r > 0)
        .unwrap_or(24);
    (env_cols, env_rows)
}

/// Returns the current terminal width in columns.
pub fn width() -> usize {
    usize::from(size().0)
}

/// RAII guard for process-wide terminal restoration installed in `main()`.
///
/// Ensures raw mode and a hidden cursor are always undone on normal exit, error exit, or unwind.
pub struct TerminalGuard {
    _private: (),
}

impl Drop for TerminalGuard {
    fn drop(&mut self) {
        restore_terminal();
    }
}

/// Installs the panic hook and POSIX signal handlers (`SIGINT`, `SIGTERM`, `SIGTSTP`, `SIGCONT`,
/// `SIGWINCH`) once per process and returns a [`TerminalGuard`] that restores the terminal on drop.
pub fn init() -> TerminalGuard {
    HANDLERS_INSTALLED.call_once(|| {
        let prev = std::panic::take_hook();
        std::panic::set_hook(Box::new(move |info| {
            restore_terminal();
            prev(info);
        }));
        #[cfg(unix)]
        unix_impl::install_signal_handlers();
    });
    TerminalGuard { _private: () }
}

/// RAII guard that keeps stdin in raw mode until dropped.
pub struct RawModeGuard {
    active: bool,
}

impl RawModeGuard {
    /// Restores cooked mode explicitly and consumes the guard.
    pub fn restore(mut self) {
        if self.active {
            exit_raw_mode();
            self.active = false;
        }
    }
}

impl Drop for RawModeGuard {
    fn drop(&mut self) {
        if self.active {
            exit_raw_mode();
            self.active = false;
        }
    }
}

/// Enters raw mode on stdin (fd 0) after saving the original `termios` once.
///
/// Disables canonical input buffering (`ICANON`), local echo (`ECHO`/`ECHONL`), extended input
/// processing (`IEXTEN`), software flow control (`IXON`), and CR-to-NL translation (`ICRNL`), while
/// keeping `ISIG` (so Ctrl-C / Ctrl-Z trigger our restoring `SIGINT`/`SIGTSTP` handlers) and
/// `OPOST` (so normal newlines render properly).
pub fn enter_raw_mode() -> io::Result<RawModeGuard> {
    enter_raw_mode_fd(0)
}

/// Enters raw mode on an explicit TTY file descriptor (used by tests and [`enter_raw_mode`]).
pub fn enter_raw_mode_fd(fd: i32) -> io::Result<RawModeGuard> {
    #[cfg(unix)]
    {
        unix_impl::enter_raw_mode_fd(fd)?;
        Ok(RawModeGuard { active: true })
    }
    #[cfg(not(unix))]
    {
        let _ = fd;
        Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "raw mode is only supported on Unix terminals",
        ))
    }
}

/// Restores cooked mode if raw mode is currently active.
pub fn exit_raw_mode() {
    #[cfg(unix)]
    unix_impl::exit_raw_mode();
}

/// RAII guard that hides the terminal cursor (`\x1b[?25l`) on stderr and restores it (`\x1b[?25h`)
/// when dropped (as well as on panic, `SIGINT`, `SIGTERM`, and `SIGTSTP`).
pub struct CursorGuard {
    active: bool,
}

impl CursorGuard {
    /// Restores the cursor immediately and consumes the guard.
    pub fn show(mut self) {
        if self.active {
            show_cursor_now();
            self.active = false;
        }
    }
}

impl Drop for CursorGuard {
    fn drop(&mut self) {
        if self.active {
            show_cursor_now();
            self.active = false;
        }
    }
}

/// Hides the terminal cursor on stderr (fd 2) and returns a guard that restores it on drop.
///
/// No-op (returns an inactive guard) when stderr is not a terminal.
pub fn hide_cursor() -> CursorGuard {
    if !io::stderr().is_terminal() {
        return CursorGuard { active: false };
    }
    hide_cursor_fd(2)
}

/// Hides the terminal cursor on an explicit fd (used by [`hide_cursor`] and PTY tests).
pub fn hide_cursor_fd(fd: i32) -> CursorGuard {
    CURSOR_FD.store(fd, Ordering::SeqCst);
    CURSOR_HIDDEN.store(true, Ordering::SeqCst);
    write_fd_all(fd, b"\x1b[?25l");
    CursorGuard { active: true }
}

/// Restores cursor visibility immediately if currently hidden.
pub fn show_cursor_now() {
    if CURSOR_HIDDEN.swap(false, Ordering::SeqCst) {
        let fd = CURSOR_FD.load(Ordering::SeqCst);
        write_fd_all(fd, b"\x1b[?25h");
    }
}

/// Restores both raw mode and cursor visibility immediately. Safe to call repeatedly.
pub fn restore_terminal() {
    exit_raw_mode();
    show_cursor_now();
}

/// Polls `fd` for readability up to `timeout_ms` milliseconds (`-1` waits indefinitely).
///
/// Returns `Ok(true)` if data (or EOF/hangup) is ready to read, `Ok(false)` on timeout, or
/// `Err(e)` on OS error (including `Interrupted` when a signal like `SIGINT` wakes `poll(2)`).
#[cfg(unix)]
pub fn poll_readable(fd: i32, timeout_ms: i32) -> io::Result<bool> {
    unix_impl::poll_readable(fd, timeout_ms)
}

/// Reads up to `buf.len()` bytes directly from `fd` via POSIX `read(2)` (bypassing stdio
/// buffering so `poll_readable` always reflects unread bytes accurately).
#[cfg(unix)]
pub fn read_fd(fd: i32, buf: &mut [u8]) -> io::Result<usize> {
    unix_impl::read_fd(fd, buf)
}

/// Writes `bytes` directly to an OS file descriptor without stdio locking (async-signal-safe).
fn write_fd_all(fd: i32, bytes: &[u8]) {
    #[cfg(unix)]
    {
        unix_impl::write_fd_all(fd, bytes);
    }
    #[cfg(not(unix))]
    {
        let _ = (fd, bytes);
    }
}

// ---------------------------------------------------------------------------
// Unix POSIX FFI implementation (macOS and Linux, zero external crates)
// ---------------------------------------------------------------------------

#[cfg(unix)]
mod unix_impl {
    use super::*;

    const SHOW_CURSOR_SEQ: &[u8] = b"\x1b[?25h";
    const HIDE_CURSOR_SEQ: &[u8] = b"\x1b[?25l";

    // Saved original & raw termios state.
    // State machine: 0 = uninitialized, 1 = writing, 2 = initialized.
    static TERMIOS_STATE: AtomicU8 = AtomicU8::new(0);
    static mut ORIGINAL_TERMIOS: Termios = ZERO_TERMIOS;
    static mut RAW_TERMIOS: Termios = ZERO_TERMIOS;

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct Winsize {
        ws_row: u16,
        ws_col: u16,
        ws_xpixel: u16,
        ws_ypixel: u16,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct PollFd {
        fd: i32,
        events: i16,
        revents: i16,
    }

    const POLLIN: i16 = 0x0001;

    // Platform-specific ABI layouts and constants (macOS vs Linux).
    #[cfg(target_os = "macos")]
    mod os {
        pub type TcFlag = usize;
        pub type Speed = usize;
        pub type IoctlReq = usize;
        pub type Nfds = u32;

        pub const NCCS: usize = 20;
        pub const TIOCGWINSZ: IoctlReq = 0x4008_7468;

        pub const TCSANOW: i32 = 0;
        pub const ICANON: TcFlag = 0x0100;
        pub const ECHO: TcFlag = 0x0008;
        pub const ECHONL: TcFlag = 0x0010;
        pub const IEXTEN: TcFlag = 0x0400;
        pub const IXON: TcFlag = 0x0200;
        pub const ICRNL: TcFlag = 0x0100;
        pub const VMIN: usize = 16;
        pub const VTIME: usize = 17;

        pub const SIGINT: i32 = 2;
        pub const SIGTERM: i32 = 15;
        pub const SIGTSTP: i32 = 18;
        pub const SIGCONT: i32 = 19;
        pub const SIGWINCH: i32 = 28;
        pub const SA_RESTART: i32 = 0x0002;
        pub const SIG_UNBLOCK: i32 = 2;

        #[repr(C)]
        #[derive(Clone, Copy)]
        pub struct Termios {
            pub c_iflag: TcFlag,
            pub c_oflag: TcFlag,
            pub c_cflag: TcFlag,
            pub c_lflag: TcFlag,
            pub c_cc: [u8; NCCS],
            pub c_ispeed: Speed,
            pub c_ospeed: Speed,
        }

        pub const ZERO_TERMIOS: Termios = Termios {
            c_iflag: 0,
            c_oflag: 0,
            c_cflag: 0,
            c_lflag: 0,
            c_cc: [0; NCCS],
            c_ispeed: 0,
            c_ospeed: 0,
        };

        pub type SigSet = u32;
        pub const ZERO_SIGSET: SigSet = 0;

        #[repr(C)]
        #[derive(Clone, Copy)]
        pub struct SigAction {
            pub sa_handler: usize,
            pub sa_mask: SigSet,
            pub sa_flags: i32,
        }

        pub fn make_sigaction(handler: usize, flags: i32) -> SigAction {
            SigAction {
                sa_handler: handler,
                sa_mask: ZERO_SIGSET,
                sa_flags: flags,
            }
        }
    }

    #[cfg(target_os = "linux")]
    mod os {
        pub type TcFlag = u32;
        pub type Speed = u32;
        #[cfg(target_env = "musl")]
        pub type IoctlReq = i32;
        #[cfg(not(target_env = "musl"))]
        pub type IoctlReq = usize;
        pub type Nfds = usize;

        pub const NCCS: usize = 32;
        pub const TIOCGWINSZ: IoctlReq = 0x5413;

        pub const TCSANOW: i32 = 0;
        pub const ICANON: TcFlag = 0x0002;
        pub const ECHO: TcFlag = 0x0008;
        pub const ECHONL: TcFlag = 0x0040;
        pub const IEXTEN: TcFlag = 0x8000;
        pub const IXON: TcFlag = 0x0400;
        pub const ICRNL: TcFlag = 0x0100;
        pub const VMIN: usize = 6;
        pub const VTIME: usize = 5;

        pub const SIGINT: i32 = 2;
        pub const SIGTERM: i32 = 15;
        pub const SIGCONT: i32 = 18;
        pub const SIGTSTP: i32 = 20;
        pub const SIGWINCH: i32 = 28;
        pub const SA_RESTART: i32 = 0x1000_0000;
        pub const SIG_UNBLOCK: i32 = 1;

        #[repr(C)]
        #[derive(Clone, Copy)]
        pub struct Termios {
            pub c_iflag: TcFlag,
            pub c_oflag: TcFlag,
            pub c_cflag: TcFlag,
            pub c_lflag: TcFlag,
            pub c_line: u8,
            pub c_cc: [u8; NCCS],
            pub c_ispeed: Speed,
            pub c_ospeed: Speed,
        }

        pub const ZERO_TERMIOS: Termios = Termios {
            c_iflag: 0,
            c_oflag: 0,
            c_cflag: 0,
            c_lflag: 0,
            c_line: 0,
            c_cc: [0; NCCS],
            c_ispeed: 0,
            c_ospeed: 0,
        };

        pub type SigSet = [u64; 16];
        pub const ZERO_SIGSET: SigSet = [0; 16];

        // The libc-level `struct sigaction`, which glibc and musl both declare as handler, mask,
        // flags, restorer (musl's kernel-facing `k_sigaction` orders them differently, but
        // `sigaction(2)` takes the public one).
        #[repr(C)]
        #[derive(Clone, Copy)]
        pub struct SigAction {
            pub sa_handler: usize,
            pub sa_mask: SigSet,
            pub sa_flags: i32,
            pub _pad: i32,
            pub sa_restorer: usize,
        }

        pub fn make_sigaction(handler: usize, flags: i32) -> SigAction {
            SigAction {
                sa_handler: handler,
                sa_mask: ZERO_SIGSET,
                sa_flags: flags,
                _pad: 0,
                sa_restorer: 0,
            }
        }
    }

    use os::{
        make_sigaction, IoctlReq, Nfds, SigAction, SigSet, Termios, ECHO, ECHONL, ICANON, ICRNL,
        IEXTEN, IXON, SA_RESTART, SIGCONT, SIGINT, SIGTERM, SIGTSTP, SIGWINCH, SIG_UNBLOCK,
        TCSANOW, TIOCGWINSZ, VMIN, VTIME, ZERO_SIGSET, ZERO_TERMIOS,
    };

    const SIG_DFL: usize = 0;

    extern "C" {
        fn ioctl(fd: i32, request: IoctlReq, ...) -> i32;
        fn poll(fds: *mut PollFd, nfds: Nfds, timeout: i32) -> i32;
        fn tcgetattr(fd: i32, termios_p: *mut Termios) -> i32;
        fn tcsetattr(fd: i32, optional_actions: i32, termios_p: *const Termios) -> i32;
        fn sigaction(signum: i32, act: *const SigAction, oldact: *mut SigAction) -> i32;
        fn sigemptyset(set: *mut SigSet) -> i32;
        fn sigaddset(set: *mut SigSet, signum: i32) -> i32;
        fn sigprocmask(how: i32, set: *const SigSet, oldset: *mut SigSet) -> i32;
        fn raise(sig: i32) -> i32;
        fn read(fd: i32, buf: *mut std::ffi::c_void, count: usize) -> isize;
        fn write(fd: i32, buf: *const std::ffi::c_void, count: usize) -> isize;
        fn _exit(status: i32) -> !;
    }

    pub fn poll_readable(fd: i32, timeout_ms: i32) -> io::Result<bool> {
        let mut pfd = PollFd {
            fd,
            events: POLLIN,
            revents: 0,
        };
        // SAFETY: `pfd` is a valid single-element `struct pollfd` array for `poll(2)`.
        let rc = unsafe { poll(&mut pfd, 1, timeout_ms) };
        if rc > 0 {
            Ok(true)
        } else if rc == 0 {
            Ok(false)
        } else {
            Err(io::Error::last_os_error())
        }
    }

    pub fn read_fd(fd: i32, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        // SAFETY: `buf` pointer and length are valid for POSIX `read(2)`.
        let n = unsafe { read(fd, buf.as_mut_ptr().cast(), buf.len()) };
        if n < 0 {
            Err(io::Error::last_os_error())
        } else {
            Ok(n as usize)
        }
    }

    pub fn write_fd_all(fd: i32, bytes: &[u8]) {
        if fd < 0 || bytes.is_empty() {
            return;
        }
        let mut written = 0;
        while written < bytes.len() {
            // SAFETY: `bytes` slice pointer and remaining length are valid; `write` is async-signal-safe.
            let n = unsafe {
                write(
                    fd,
                    bytes.as_ptr().add(written).cast(),
                    bytes.len() - written,
                )
            };
            if n <= 0 {
                break;
            }
            written += n as usize;
        }
    }

    pub fn query_winsize() -> Option<(u16, u16)> {
        for fd in [2, 1, 0] {
            let mut ws = Winsize {
                ws_row: 0,
                ws_col: 0,
                ws_xpixel: 0,
                ws_ypixel: 0,
            };
            // SAFETY: `ws` matches the kernel `struct winsize` layout for `TIOCGWINSZ`.
            let rc = unsafe { ioctl(fd, TIOCGWINSZ, &mut ws as *mut Winsize) };
            if rc == 0 && ws.ws_col > 0 {
                return Some((ws.ws_col, ws.ws_row));
            }
        }
        None
    }

    pub fn enter_raw_mode_fd(fd: i32) -> io::Result<()> {
        let mut current = ZERO_TERMIOS;
        // SAFETY: `current` is a valid `Termios` buffer passed to POSIX `tcgetattr`.
        if unsafe { tcgetattr(fd, &mut current) } != 0 {
            return Err(io::Error::last_os_error());
        }

        // Save original termios once (acquire-release state machine avoids locks in signal handlers).
        if TERMIOS_STATE
            .compare_exchange(0, 1, Ordering::AcqRel, Ordering::Acquire)
            .is_ok()
        {
            // SAFETY: Only this branch writes `ORIGINAL_TERMIOS` while state is 1.
            unsafe {
                ORIGINAL_TERMIOS = current;
            }
            TERMIOS_STATE.store(2, Ordering::Release);
        }

        let mut raw = current;
        raw.c_lflag &= !(ICANON | ECHO | ECHONL | IEXTEN);
        raw.c_iflag &= !(IXON | ICRNL);
        raw.c_cc[VMIN] = 1;
        raw.c_cc[VTIME] = 0;

        // SAFETY: `RAW_TERMIOS` is written before `RAW_ACTIVE` is published with `SeqCst`.
        unsafe {
            RAW_TERMIOS = raw;
        }
        RAW_FD.store(fd, Ordering::SeqCst);

        // SAFETY: `raw` is a valid modified `Termios` for `fd`.
        if unsafe { tcsetattr(fd, TCSANOW, &raw) } != 0 {
            return Err(io::Error::last_os_error());
        }
        RAW_ACTIVE.store(true, Ordering::SeqCst);
        Ok(())
    }

    pub fn exit_raw_mode() {
        if RAW_ACTIVE.swap(false, Ordering::SeqCst) && TERMIOS_STATE.load(Ordering::Acquire) == 2 {
            let fd = RAW_FD.load(Ordering::SeqCst);
            if fd >= 0 {
                // SAFETY: `ORIGINAL_TERMIOS` was initialized once and is immutable once state == 2.
                // `tcsetattr` is POSIX async-signal-safe.
                unsafe {
                    let _ = tcsetattr(fd, TCSANOW, &raw const ORIGINAL_TERMIOS);
                }
            }
        }
    }

    fn restore_terminal_signal_safe() {
        exit_raw_mode();
        if CURSOR_HIDDEN.swap(false, Ordering::SeqCst) {
            let fd = CURSOR_FD.load(Ordering::SeqCst);
            write_fd_all(fd, SHOW_CURSOR_SEQ);
        }
    }

    fn set_handler(sig: i32, handler: extern "C" fn(i32), flags: i32) {
        let mut act = make_sigaction(handler as usize, flags);
        // SAFETY: `sigemptyset` and `sigaction` are POSIX async-signal-safe.
        unsafe {
            let _ = sigemptyset(&mut act.sa_mask);
            let _ = sigaction(sig, &act, std::ptr::null_mut());
        }
    }

    fn reset_and_reraise(sig: i32) {
        let mut act = make_sigaction(SIG_DFL, 0);
        let mut mask = ZERO_SIGSET;
        // SAFETY: All calls here (`sigemptyset`, `sigaddset`, `sigaction`, `sigprocmask`, `raise`)
        // are async-signal-safe per POSIX.1-2008.
        unsafe {
            let _ = sigemptyset(&mut act.sa_mask);
            let _ = sigaction(sig, &act, std::ptr::null_mut());
            let _ = sigemptyset(&mut mask);
            let _ = sigaddset(&mut mask, sig);
            let _ = sigprocmask(SIG_UNBLOCK, &mask, std::ptr::null_mut());
            let _ = raise(sig);
        }
    }

    extern "C" fn handle_sigint(_sig: i32) {
        let already = INTERRUPTED.swap(true, Ordering::SeqCst);
        restore_terminal_signal_safe();
        if already {
            // Second Ctrl-C exits immediately even if the main thread is stuck in uninterruptible work.
            // SAFETY: `_exit` is async-signal-safe.
            unsafe { _exit(EXIT_INTERRUPTED) };
        }
    }

    extern "C" fn handle_sigterm(_sig: i32) {
        restore_terminal_signal_safe();
        reset_and_reraise(SIGTERM);
    }

    extern "C" fn handle_sigtstp(_sig: i32) {
        let was_raw = RAW_ACTIVE.load(Ordering::SeqCst);
        let was_hidden = CURSOR_HIDDEN.load(Ordering::SeqCst);
        WAS_RAW_BEFORE_STOP.store(was_raw, Ordering::SeqCst);
        WAS_CURSOR_HIDDEN_BEFORE_STOP.store(was_hidden, Ordering::SeqCst);

        restore_terminal_signal_safe();
        reset_and_reraise(SIGTSTP);
    }

    extern "C" fn handle_sigcont(_sig: i32) {
        // Re-arm our SIGTSTP handler so a subsequent Ctrl-Z restores the terminal again.
        set_handler(SIGTSTP, handle_sigtstp, 0);

        if WAS_RAW_BEFORE_STOP.swap(false, Ordering::SeqCst)
            && TERMIOS_STATE.load(Ordering::Acquire) == 2
        {
            let fd = RAW_FD.load(Ordering::SeqCst);
            if fd >= 0 {
                // SAFETY: `RAW_TERMIOS` was saved before suspension; `tcsetattr` is async-signal-safe.
                unsafe {
                    if tcsetattr(fd, TCSANOW, &raw const RAW_TERMIOS) == 0 {
                        RAW_ACTIVE.store(true, Ordering::SeqCst);
                    }
                }
            }
        }
        if WAS_CURSOR_HIDDEN_BEFORE_STOP.swap(false, Ordering::SeqCst) {
            let fd = CURSOR_FD.load(Ordering::SeqCst);
            write_fd_all(fd, HIDE_CURSOR_SEQ);
            CURSOR_HIDDEN.store(true, Ordering::SeqCst);
        }
        WINCH_DIRTY.store(true, Ordering::SeqCst);
        RESIZED_EVENT.store(true, Ordering::SeqCst);
        RESUMED_EVENT.store(true, Ordering::SeqCst);
    }

    extern "C" fn handle_sigwinch(_sig: i32) {
        WINCH_DIRTY.store(true, Ordering::SeqCst);
        RESIZED_EVENT.store(true, Ordering::SeqCst);
    }

    /// The hand-written FFI structs must match the C headers byte for byte; these are the
    /// sizes and offsets printed by a C program against glibc and musl (x86_64 and aarch64) and
    /// the macOS SDK. A wrong layout compiles fine and silently drops signal flags.
    #[cfg(test)]
    #[test]
    fn ffi_struct_layouts_match_the_c_headers() {
        use std::mem::{offset_of, size_of};
        #[cfg(target_os = "linux")]
        {
            assert_eq!(size_of::<SigAction>(), 152);
            assert_eq!(offset_of!(SigAction, sa_mask), 8);
            assert_eq!(offset_of!(SigAction, sa_flags), 136);
            assert_eq!(offset_of!(SigAction, sa_restorer), 144);
            assert_eq!(size_of::<Termios>(), 60);
            assert_eq!(size_of::<Nfds>(), size_of::<usize>());
        }
        #[cfg(target_os = "macos")]
        {
            assert_eq!(size_of::<SigAction>(), 16);
            assert_eq!(offset_of!(SigAction, sa_mask), 8);
            assert_eq!(offset_of!(SigAction, sa_flags), 12);
            assert_eq!(size_of::<Termios>(), 72);
            assert_eq!(size_of::<Nfds>(), 4);
        }
        assert_eq!(size_of::<Winsize>(), 8);
        assert_eq!(size_of::<PollFd>(), 8);
        assert_eq!(offset_of!(PollFd, fd), 0);
        assert_eq!(offset_of!(PollFd, events), 4);
        assert_eq!(offset_of!(PollFd, revents), 6);
        assert_eq!(POLLIN, 0x0001);
    }

    pub fn install_signal_handlers() {
        // Do NOT set SA_RESTART on SIGINT so blocking reads wake up with EINTR immediately.
        set_handler(SIGINT, handle_sigint, 0);
        set_handler(SIGTERM, handle_sigterm, 0);
        set_handler(SIGTSTP, handle_sigtstp, 0);
        set_handler(SIGCONT, handle_sigcont, SA_RESTART);
        set_handler(SIGWINCH, handle_sigwinch, SA_RESTART);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn env_map(pairs: &[(&str, &str)]) -> BTreeMap<String, String> {
        pairs
            .iter()
            .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
            .collect()
    }

    #[test]
    fn ci_detection_matches_spec() {
        assert!(!detect_ci(|_| None));
        assert!(!detect_ci(|k| (k == "CI").then_some("false")));
        assert!(!detect_ci(|k| (k == "CI").then_some("FALSE")));
        assert!(!detect_ci(|k| (k == "CI").then_some("")));
        assert!(detect_ci(|k| (k == "CI").then_some("true")));
        assert!(detect_ci(|k| (k == "CI").then_some("1")));
        assert!(detect_ci(|k| (k == "CI").then_some("yes")));
        for var in [
            "GITHUB_ACTIONS",
            "GITLAB_CI",
            "BUILDKITE",
            "TF_BUILD",
            "JENKINS_URL",
        ] {
            assert!(
                detect_ci(|k| (k == var).then_some("true")),
                "{var} must trigger CI detection"
            );
        }
    }

    #[test]
    fn utf8_detection_checks_lc_all_then_lc_ctype_then_lang() {
        let e1 = env_map(&[("LC_ALL", "C"), ("LANG", "en_US.UTF-8")]);
        assert!(!detect_utf8(|k| e1.get(k).map(String::as_str), false));

        let e2 = env_map(&[("LC_ALL", ""), ("LC_CTYPE", "UTF-8"), ("LANG", "C")]);
        assert!(detect_utf8(|k| e2.get(k).map(String::as_str), false));

        let e3 = env_map(&[("LANG", "en_US.utf8")]);
        assert!(detect_utf8(|k| e3.get(k).map(String::as_str), false));

        // TERM=dumb forces ASCII even with UTF-8 locale.
        assert!(!detect_utf8(|k| e3.get(k).map(String::as_str), true));

        let empty = env_map(&[]);
        assert!(!detect_utf8(|k| empty.get(k).map(String::as_str), false));
    }

    #[test]
    fn color_and_interactive_detection_rules() {
        let utf8_env = env_map(&[("LANG", "en_US.UTF-8")]);

        // Interactive TTY with UTF-8.
        let caps = TermCaps::from_parts(
            true,
            true,
            true,
            Some((120, 40)),
            &utf8_env,
            false,
            false,
            false,
            false,
            false,
        );
        assert!(caps.is_interactive());
        assert!(caps.color_stdout());
        assert!(caps.color_stderr());
        assert!(caps.utf8);
        assert_eq!(caps.width, 120);

        // Piped stdout disables stdout color, keeps stderr color and prompts (stdin & stderr TTY).
        let piped_out = TermCaps::from_parts(
            true,
            false,
            true,
            Some((100, 30)),
            &utf8_env,
            false,
            false,
            false,
            false,
            false,
        );
        assert!(!piped_out.color_stdout());
        assert!(piped_out.color_stderr());
        assert!(piped_out.is_interactive());

        // NO_COLOR disables color even when FORCE_COLOR is also set.
        let no_col_env = env_map(&[
            ("LANG", "en_US.UTF-8"),
            ("NO_COLOR", "1"),
            ("FORCE_COLOR", "1"),
        ]);
        let nc = TermCaps::from_parts(
            true,
            true,
            true,
            Some((80, 24)),
            &no_col_env,
            false,
            false,
            false,
            false,
            false,
        );
        assert!(!nc.color_stdout());
        assert!(!nc.color_stderr());

        // FORCE_COLOR / CLICOLOR_FORCE forces color even when piped.
        let fc_env = env_map(&[("FORCE_COLOR", "1")]);
        let fc = TermCaps::from_parts(
            false, false, false, None, &fc_env, false, false, false, false, false,
        );
        assert!(fc.color_stdout());
        assert!(!fc.is_interactive());

        // --no-color and --json beat FORCE_COLOR.
        let flag_nc = TermCaps::from_parts(
            true,
            true,
            true,
            Some((80, 24)),
            &fc_env,
            false,
            false,
            true,
            false,
            false,
        );
        assert!(!flag_nc.color_stdout());
        let json_caps = TermCaps::from_parts(
            true,
            true,
            true,
            Some((80, 24)),
            &fc_env,
            true,
            false,
            false,
            false,
            false,
        );
        assert!(!json_caps.color_stdout());
        assert!(!json_caps.is_interactive());

        // --yes disables prompts.
        let yes_caps = TermCaps::from_parts(
            true,
            true,
            true,
            Some((80, 24)),
            &utf8_env,
            false,
            true,
            false,
            false,
            false,
        );
        assert!(!yes_caps.is_interactive());

        // CI disables prompts.
        let ci_env = env_map(&[("CI", "1"), ("LANG", "en_US.UTF-8")]);
        let ci_caps = TermCaps::from_parts(
            true,
            true,
            true,
            Some((80, 24)),
            &ci_env,
            false,
            false,
            false,
            false,
            false,
        );
        assert!(!ci_caps.is_interactive());

        // Width fallback: ioctl 0 -> COLUMNS -> 80.
        let col_env = env_map(&[("COLUMNS", "132")]);
        let from_cols = TermCaps::from_parts(
            false,
            false,
            false,
            Some((0, 0)),
            &col_env,
            false,
            false,
            false,
            false,
            false,
        );
        assert_eq!(from_cols.width, 132);
        let fallback = TermCaps::from_parts(
            false,
            false,
            false,
            Some((0, 0)),
            &env_map(&[]),
            false,
            false,
            false,
            false,
            false,
        );
        assert_eq!(fallback.width, 80);
    }
}
