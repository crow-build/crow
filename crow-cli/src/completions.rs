//! `crow completions bash|zsh|fish`: shell completion scripts generated from [`COMMANDS`], so
//! they can't drift from the real commands, subcommands, flags and flag values
//! (`docs/proposal/CLI.md`, "Help and completions").

use crate::spec::{CommandSpec, FlagKind, FlagSpec, COMMANDS, GLOBAL_FLAGS};

/// Shells `crow completions` can write a script for.
pub const SHELLS: &[&str] = &["bash", "zsh", "fish"];

/// The completion script for `shell`, or `None` for a shell Crow doesn't support.
pub fn script(shell: &str) -> Option<String> {
    match shell {
        "bash" => Some(bash()),
        "zsh" => Some(zsh()),
        "fish" => Some(fish()),
        _ => None,
    }
}

fn flag_words(flags: &[FlagSpec]) -> Vec<String> {
    let mut words = Vec::new();
    for f in flags.iter().chain(GLOBAL_FLAGS) {
        words.push(format!("--{}", f.long));
        if let Some(c) = f.short {
            words.push(format!("-{c}"));
        }
    }
    words.push("--help".into());
    words
}

fn command_flags(cmd: &CommandSpec) -> Vec<FlagSpec> {
    let mut flags: Vec<FlagSpec> = cmd.flags.to_vec();
    for sub in cmd.subcommands {
        for f in sub.flags {
            if !flags.iter().any(|g| g.long == f.long) {
                flags.push(*f);
            }
        }
    }
    flags
}

fn choices(f: &FlagSpec) -> &'static [&'static str] {
    match f.kind {
        FlagKind::Value { choices, .. } => choices,
        FlagKind::Bool => &[],
    }
}

/// Single-quoted for POSIX shells and fish.
fn quote(s: &str) -> String {
    format!("'{}'", s.replace('\'', r"'\''"))
}

fn bash() -> String {
    let names: Vec<&str> = COMMANDS.iter().map(|c| c.name).collect();
    let mut s = String::from(
        "# crow completions for bash. Install: crow completions bash > ~/.local/share/bash-completion/completions/crow\n\
         _crow() {\n  local cur prev cmd\n  cur=\"${COMP_WORDS[COMP_CWORD]}\"\n  prev=\"${COMP_WORDS[COMP_CWORD-1]}\"\n  cmd=\"${COMP_WORDS[1]}\"\n",
    );
    s.push_str(&format!(
        "  if [ \"$COMP_CWORD\" -eq 1 ]; then\n    COMPREPLY=($(compgen -W \"{} --help --version\" -- \"$cur\"))\n    return\n  fi\n  case \"$cmd\" in\n",
        names.join(" ")
    ));
    for cmd in COMMANDS {
        let flags = command_flags(cmd);
        s.push_str(&format!("    {})\n      case \"$prev\" in\n", cmd.name));
        for f in &flags {
            let values = choices(f);
            if !values.is_empty() {
                s.push_str(&format!(
                    "        --{}) COMPREPLY=($(compgen -W \"{}\" -- \"$cur\")); return ;;\n",
                    f.long,
                    values.join(" ")
                ));
            }
        }
        s.push_str("      esac\n");
        let subs: Vec<&str> = cmd.subcommands.iter().map(|x| x.name).collect();
        if !subs.is_empty() {
            s.push_str(&format!(
                "      if [ \"$COMP_CWORD\" -eq 2 ]; then COMPREPLY=($(compgen -W \"{}\" -- \"$cur\")); return; fi\n",
                subs.join(" ")
            ));
        }
        s.push_str(&format!(
            "      COMPREPLY=($(compgen -W \"{}\" -- \"$cur\")) ;;\n",
            flag_words(&flags).join(" ")
        ));
    }
    s.push_str("  esac\n}\ncomplete -o default -F _crow crow\n");
    s
}

fn zsh() -> String {
    let mut s = String::from(
        "#compdef crow\n# crow completions for zsh. Install: crow completions zsh > \"${fpath[1]}/_crow\"\n\n_crow() {\n  local -a commands\n  commands=(\n",
    );
    for cmd in COMMANDS {
        s.push_str(&format!(
            "    {}\n",
            quote(&format!("{}:{}", cmd.name, cmd.summary.replace(':', "\\:")))
        ));
    }
    s.push_str("  )\n  if (( CURRENT == 2 )); then\n    _describe 'command' commands\n    return\n  fi\n  case \"${words[2]}\" in\n");
    for cmd in COMMANDS {
        s.push_str(&format!("    {})\n", cmd.name));
        if !cmd.subcommands.is_empty() {
            s.push_str("      if (( CURRENT == 3 )); then\n        local -a subs\n        subs=(");
            for sub in cmd.subcommands {
                s.push_str(&format!(
                    " {}",
                    quote(&format!("{}:{}", sub.name, sub.summary.replace(':', "\\:")))
                ));
            }
            s.push_str(" )\n        _describe 'subcommand' subs\n        return\n      fi\n");
        }
        s.push_str("      _arguments -s");
        for f in command_flags(cmd).iter().chain(GLOBAL_FLAGS) {
            let summary = f.summary.replace(['[', ']'], "").replace('\'', "");
            let value = match f.kind {
                FlagKind::Bool => String::new(),
                FlagKind::Value {
                    placeholder,
                    choices,
                } if choices.is_empty() => {
                    format!(":{}:_files", placeholder.trim_matches(['<', '>']))
                }
                FlagKind::Value {
                    placeholder,
                    choices,
                } => {
                    format!(
                        ":{}:({})",
                        placeholder.trim_matches(['<', '>']),
                        choices.join(" ")
                    )
                }
            };
            s.push_str(&format!(
                " {}",
                quote(&format!("--{}[{summary}]{value}", f.long))
            ));
            if let Some(c) = f.short {
                s.push_str(&format!(" {}", quote(&format!("-{c}[{summary}]{value}"))));
            }
        }
        s.push_str(" '*:file:_files' ;;\n");
    }
    s.push_str("  esac\n}\n\n_crow \"$@\"\n");
    s
}

fn fish() -> String {
    let mut s = String::from(
        "# crow completions for fish. Install: crow completions fish > ~/.config/fish/completions/crow.fish\ncomplete -c crow -f\n",
    );
    for cmd in COMMANDS {
        s.push_str(&format!(
            "complete -c crow -n __fish_use_subcommand -a {} -d {}\n",
            cmd.name,
            quote(cmd.summary)
        ));
        let cond = format!("__fish_seen_subcommand_from {}", cmd.name);
        for sub in cmd.subcommands {
            s.push_str(&format!(
                "complete -c crow -n {} -a {} -d {}\n",
                quote(&cond),
                sub.name,
                quote(sub.summary)
            ));
        }
        for f in command_flags(cmd).iter().chain(GLOBAL_FLAGS) {
            let mut line = format!("complete -c crow -n {} -l {}", quote(&cond), f.long);
            if let Some(c) = f.short {
                line.push_str(&format!(" -s {c}"));
            }
            match f.kind {
                FlagKind::Bool => {}
                FlagKind::Value { choices, .. } if choices.is_empty() => line.push_str(" -r -F"),
                FlagKind::Value { choices, .. } => {
                    line.push_str(&format!(" -x -a {}", quote(&choices.join(" "))))
                }
            }
            line.push_str(&format!(" -d {}\n", quote(f.summary)));
            s.push_str(&line);
        }
    }
    s
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_shell_lists_every_command_and_flag_from_the_spec() {
        for shell in SHELLS {
            let text = script(shell).unwrap();
            for cmd in COMMANDS {
                assert!(
                    text.contains(cmd.name),
                    "{shell}: missing command {}",
                    cmd.name
                );
                for sub in cmd.subcommands {
                    assert!(
                        text.contains(sub.name),
                        "{shell}: missing {} {}",
                        cmd.name,
                        sub.name
                    );
                }
                for f in cmd.flags {
                    assert!(
                        text.contains(f.long),
                        "{shell}: missing --{} on {}",
                        f.long,
                        cmd.name
                    );
                }
            }
            assert!(
                text.contains("material3") && text.contains("lens"),
                "{shell}: flag values"
            );
        }
        assert!(script("powershell").is_none());
    }
}
