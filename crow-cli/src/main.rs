//! Entry point for the `crow` native CLI binary.
//!
//! Returns [`std::process::ExitCode`] (never `process::exit`) so RAII terminal restoration guards
//! always execute on every exit path.

use std::env;
use std::io;
use std::process::ExitCode;

fn main() -> ExitCode {
    let _term_guard = crow_cli::term::init();
    let args: Vec<String> = env::args().skip(1).collect();
    let mut stdout = io::stdout();
    let mut stderr = io::stderr();
    let code = crow_cli::run_process(&args, &mut stdout, &mut stderr);
    ExitCode::from(u8::try_from(code).unwrap_or(1))
}
