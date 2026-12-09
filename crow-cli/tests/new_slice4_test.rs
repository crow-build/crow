//! Slice 4 (`crow new`) snapshot, non-interactive flag matrix, scripted wizard, and real-PTY
//! integration tests (`docs/proposal/CLI.md`).

use std::collections::BTreeMap;
use std::fs;
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::thread;

use crow_cli::cli;
use crow_cli::json::{self, JsonObjectBuilder, JsonValue};
use crow_cli::new_cmd::{self, NewArgs, ResolvedNew, DEFAULT_PROJECT_NAME};
use crow_cli::prompt::{
    render_confirm_prompt, render_multiselect_prompt, render_select_prompt, render_text_prompt,
    PromptState, ScriptedInput,
};
use crow_cli::protocol::{self, Frame, CHANNEL_HELLO, CHANNEL_RPC, PROTOCOL_VERSION};
use crow_cli::style::{strip_ansi, visible_width};
use crow_cli::term::{TermCaps, TermProfile, EXIT_FAILED, EXIT_INTERRUPTED, EXIT_OK, EXIT_USAGE};

static SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_dir(tag: &str) -> PathBuf {
    let n = SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = PathBuf::from(format!("/tmp/crow-slice4-{tag}-{}-{n}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

fn write_test_skill(root: &Path, name: &str) {
    let dir = root.join(name);
    fs::create_dir_all(&dir).unwrap();
    let content = format!(
        "---\nname: {name}\ndescription: Test skill {name}\nlicense: Apache-2.0\nmetadata:\n  framework: crow\n  version: \"0.1.0\"\n---\n\n# {name}\n"
    );
    fs::write(dir.join("SKILL.md"), content).unwrap();
}

// ---------------------------------------------------------------------------
// 1. Pure render snapshots of the wizard screens, summary, tree & next steps
// ---------------------------------------------------------------------------

#[test]
fn snapshot_wizard_screens_summary_tree_and_next_steps() {
    let plain = TermProfile::plain(80);
    let rich = TermProfile::rich(80);
    let ascii = TermProfile::ascii(80);
    let narrow = TermProfile::plain(34);

    // 1. Wizard intro banner
    let intro_plain = new_cmd::render_wizard_intro(plain);
    assert_eq!(intro_plain, "┌  Create a new Crow app\n│");
    let intro_rich = new_cmd::render_wizard_intro(rich);
    assert!(intro_rich.contains("\x1b[36m┌\x1b[0m"));
    assert_eq!(strip_ansi(&intro_rich), intro_plain);
    let intro_ascii = new_cmd::render_wizard_intro(ascii);
    assert_eq!(intro_ascii, "+  Create a new Crow app\n|");

    // 2. Wizard prompt screens (reusing prompt.rs primitives)
    let name_screen = render_text_prompt(
        "Project name",
        "",
        Some(DEFAULT_PROJECT_NAME),
        None,
        PromptState::Active,
        plain,
    );
    assert_eq!(
        name_screen,
        "◆  Project name\n│  my-app\n└  Enter to submit · Esc to cancel"
    );

    let pkg_screen = render_text_prompt(
        "Package name",
        "",
        Some("com.example.coffeejournal"),
        None,
        PromptState::Active,
        plain,
    );
    assert_eq!(
        pkg_screen,
        "◆  Package name\n│  com.example.coffeejournal\n└  Enter to submit · Esc to cancel"
    );

    let ds_opts = new_cmd::design_system_options();
    let ds_screen = render_select_prompt("Design system", &ds_opts, 1, PromptState::Active, plain);
    assert_eq!(
        ds_screen,
        concat!(
            "◆  Design system\n",
            "│  ○ None  core components only (default)\n",
            "│  ● Material 3  crow-material3\n",
            "│  ○ Lens  crow-lens\n",
            "└  ↑/↓ to move · Enter to select · Esc to cancel",
        )
    );

    let feat_opts = new_cmd::feature_options();
    let feat_screen = render_multiselect_prompt(
        "Features",
        &feat_opts,
        0,
        &[true, true],
        None,
        PromptState::Active,
        plain,
    );
    assert_eq!(
        feat_screen,
        concat!(
            "◆  Features\n",
            "│  › ◼ File-based routing  crow-router\n",
            "│    ◼ Dependency injection  crow-inject\n",
            "└  ↑/↓ to move · Space to toggle · Enter to confirm",
        )
    );

    let skills_screen = render_confirm_prompt(
        "Install Crow Agent Skills?",
        true,
        PromptState::Active,
        plain,
    );
    assert_eq!(
        skills_screen,
        "◆  Install Crow Agent Skills?\n│  ● Yes  /  ○ No\n└  ←/→ or y/n · Enter to confirm · Esc to cancel"
    );

    // 3. Interactive rail summary vs non-interactive compact summary
    let resolved_prompted = ResolvedNew {
        name: "coffee-journal".into(),
        package: "com.example.coffeejournal".into(),
        rpc_package: Some("com.example.coffeejournal".into()),
        design_system: "lens".into(),
        routes: true,
        inject: true,
        toml: true,
        gradle: false,
        install_skills: true,
        dir: None,
        prompted: true,
    };
    let sum_plain = new_cmd::render_choices_summary(&resolved_prompted, "coffee-journal", plain);
    assert_eq!(
        sum_plain,
        concat!(
            "│\n",
            "└  Summary\n",
            "   Project   coffee-journal\n",
            "   Package   com.example.coffeejournal\n",
            "   Design    Lens (crow-lens)\n",
            "   Features  routes, inject\n",
            "   Skills    yes\n",
            "   Manifest  crow.toml",
        )
    );
    let sum_rich = new_cmd::render_choices_summary(&resolved_prompted, "coffee-journal", rich);
    assert!(sum_rich.contains("\x1b["));
    assert_eq!(strip_ansi(&sum_rich), sum_plain);

    let sum_ascii =
        new_cmd::render_choices_summary(&resolved_prompted, "/tmp/apps/coffee-journal", ascii);
    assert!(sum_ascii
        .starts_with("|\n+  Summary\n   Project   coffee-journal (/tmp/apps/coffee-journal)"));

    let resolved_flags = ResolvedNew {
        prompted: false,
        toml: false,
        ..resolved_prompted.clone()
    };
    let compact_plain = new_cmd::render_choices_summary(&resolved_flags, "coffee-journal", plain);
    assert_eq!(
        compact_plain,
        "Creating coffee-journal (com.example.coffeejournal)\n  Lens · routes, inject · skills"
    );
    let compact_ascii = new_cmd::render_choices_summary(&resolved_flags, "coffee-journal", ascii);
    assert_eq!(
        compact_ascii,
        "Creating coffee-journal (com.example.coffeejournal)\n  Lens | routes, inject | skills"
    );

    // 4. Created tree + next steps
    let rel_files = vec![
        "crow.jsonc".to_string(),
        "src/main/kotlin/com/example/coffeejournal/App.kt".to_string(),
        "src/main/kotlin/com/example/coffeejournal/home/HomeScreen.kt".to_string(),
        "src/main/kotlin/com/example/coffeejournal/home/Counter.kt".to_string(),
        "src/test/kotlin/com/example/coffeejournal/home/CounterTest.kt".to_string(),
        "src/main/kotlin/com/example/coffeejournal/routes/index.kt".to_string(),
        ".gitignore".to_string(),
    ];
    let complete_plain = new_cmd::render_new_complete(
        "coffee-journal",
        "coffee-journal",
        &rel_files,
        Some(6),
        plain,
    );
    assert_eq!(
        complete_plain,
        concat!(
            "  coffee-journal/\n",
            "  ├── .agents/skills/  (6 Crow skills)\n",
            "  ├── .claude/skills/  (6 Crow skills)\n",
            "  ├── .gitignore\n",
            "  ├── crow.jsonc\n",
            "  └── src/\n",
            "      ├── main/kotlin/com/example/coffeejournal/\n",
            "      │   ├── App.kt\n",
            "      │   ├── home/\n",
            "      │   │   ├── Counter.kt\n",
            "      │   │   └── HomeScreen.kt\n",
            "      │   └── routes/\n",
            "      │       └── index.kt\n",
            "      └── test/kotlin/com/example/coffeejournal/home/\n",
            "          └── CounterTest.kt\n",
            "\n",
            "Next steps:\n",
            "  cd coffee-journal\n",
            "  crow dev\n",
            "  crow test\n",
            "  6 Crow agent skills installed in .agents/skills/ and .claude/skills/ ('crow skills update' to refresh).",
        )
    );
    let complete_rich = new_cmd::render_new_complete(
        "coffee-journal",
        "coffee-journal",
        &rel_files,
        Some(6),
        rich,
    );
    assert_eq!(strip_ansi(&complete_rich), complete_plain);

    let tree_ascii = new_cmd::render_created_tree("coffee-journal", &rel_files, None, ascii);
    assert!(tree_ascii.contains("|-- .gitignore"), "{tree_ascii}");
    assert!(tree_ascii.contains("`-- src/"), "{tree_ascii}");
    assert!(!tree_ascii.contains(".agents/skills/"), "{tree_ascii}");

    // Spaces in path get shell-quoted in `cd`.
    let next_spaces = new_cmd::render_next_steps("my apps/coffee-journal", None, plain);
    assert!(
        next_spaces.contains("  cd 'my apps/coffee-journal'"),
        "{next_spaces}"
    );
    assert!(!next_spaces.contains("skills installed"), "{next_spaces}");

    // Quiet summary
    assert_eq!(
        new_cmd::render_quiet_summary("coffee-journal", "coffee-journal", plain),
        "  ✓ Created coffee-journal in coffee-journal"
    );
    assert_eq!(
        new_cmd::render_quiet_summary("coffee-journal", "coffee-journal", ascii),
        "  + Created coffee-journal in coffee-journal"
    );

    // 5. Narrow terminal: intro, summaries, tree, and quiet line stay strictly under width.
    for block in [
        new_cmd::render_wizard_intro(narrow),
        new_cmd::render_choices_summary(
            &resolved_prompted,
            "/very/long/path/coffee-journal",
            narrow,
        ),
        new_cmd::render_choices_summary(&resolved_flags, "/very/long/path/coffee-journal", narrow),
        new_cmd::render_created_tree("coffee-journal", &rel_files, Some(6), narrow),
        new_cmd::render_quiet_summary("coffee-journal", "/very/long/path/coffee-journal", narrow),
    ] {
        for line in block.lines() {
            assert!(
                visible_width(line) < narrow.width,
                "narrow width {} exceeded by line ({} cols): {line:?}",
                narrow.width,
                visible_width(line)
            );
        }
    }
}

// ---------------------------------------------------------------------------
// 2. Non-interactive table tests for the flag / usage-error matrix
// ---------------------------------------------------------------------------

#[test]
fn table_non_interactive_flag_and_usage_error_matrix() {
    let base = temp_dir("matrix");
    let crow_home = base.join("home");
    fs::create_dir_all(&crow_home).unwrap();
    let existing_nonempty = base.join("taken-app");
    fs::create_dir_all(&existing_nonempty).unwrap();
    fs::write(existing_nonempty.join("README.md"), "occupied").unwrap();
    let existing_empty = base.join("empty-app");
    fs::create_dir_all(&existing_empty).unwrap();

    // A. Missing <name> across every non-interactive mode (piped, --yes, --json, CI, TERM=dumb)
    //    must exit 2 and name `<name>`.
    let non_interactive_modes: Vec<(&str, Vec<&str>, TermCaps)> = vec![
        ("piped", vec!["new"], TermCaps::non_interactive_plain(false)),
        ("yes in tty", vec!["new", "--yes"], {
            let mut c = TermCaps::non_interactive_plain(false);
            c.stdin_tty = true;
            c.stdout_tty = true;
            c.stderr_tty = true;
            c.yes = true;
            c
        }),
        ("-y short in tty", vec!["new", "-y"], {
            let mut c = TermCaps::non_interactive_plain(false);
            c.stdin_tty = true;
            c.stdout_tty = true;
            c.stderr_tty = true;
            c.yes = true;
            c
        }),
        ("json in tty", vec!["new", "--json"], {
            let mut c = TermCaps::non_interactive_plain(true);
            c.stdin_tty = true;
            c.stdout_tty = true;
            c.stderr_tty = true;
            c
        }),
        ("CI env in tty", vec!["new"], {
            let mut env = BTreeMap::new();
            env.insert("CI".into(), "true".into());
            TermCaps::from_parts(
                true,
                true,
                true,
                Some((80, 24)),
                &env,
                false,
                false,
                false,
                false,
                false,
            )
        }),
        ("TERM=dumb in tty", vec!["new"], {
            let mut env = BTreeMap::new();
            env.insert("TERM".into(), "dumb".into());
            TermCaps::from_parts(
                true,
                true,
                true,
                Some((80, 24)),
                &env,
                false,
                false,
                false,
                false,
                false,
            )
        }),
        (
            "flags without name",
            vec!["new", "--design-system", "lens", "--routes"],
            TermCaps::non_interactive_plain(false),
        ),
    ];

    for (label, argv, caps) in non_interactive_modes {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let parsed = cli::parse_args(&argv).expect(label);
        let code =
            crow_cli::execute_with_caps(parsed, &crow_home, &base, &caps, &mut out, &mut err);
        assert_eq!(code, EXIT_USAGE, "mode '{label}' must exit 2");
        if caps.json {
            assert!(
                err.is_empty(),
                "mode '{label}' --json must keep stderr empty"
            );
            let v = json::parse(String::from_utf8(out).unwrap().trim()).unwrap();
            assert_eq!(v.get("ok").and_then(JsonValue::as_bool), Some(false));
            assert_eq!(
                v.get("error")
                    .and_then(|e| e.get("kind"))
                    .and_then(JsonValue::as_str),
                Some("usage")
            );
            assert!(
                v.get("error")
                    .and_then(|e| e.get("message"))
                    .and_then(JsonValue::as_str)
                    .unwrap_or("")
                    .contains("<name>"),
                "mode '{label}' JSON error must name <name>"
            );
        } else {
            assert!(
                out.is_empty(),
                "mode '{label}' must keep stdout empty on usage error"
            );
            let stderr = String::from_utf8(err).unwrap();
            assert!(
                stderr.contains("<name>"),
                "mode '{label}' stderr must name <name>:\n{stderr}"
            );
        }
    }

    // B. Invalid arguments / conflicting flags / existing directory error matrix.
    let error_cases: &[(&str, &[&str], i32, &str)] = &[
        (
            "invalid name starts with digit",
            &["new", "123app"],
            EXIT_USAGE,
            "Invalid project name",
        ),
        (
            "invalid name with space",
            &["new", "bad app"],
            EXIT_USAGE,
            "Invalid project name",
        ),
        (
            "invalid explicit package",
            &["new", "demo", "--package", "BadPkg"],
            EXIT_USAGE,
            "--package",
        ),
        (
            "keyword in explicit package",
            &["new", "demo", "--package", "com.example.class"],
            EXIT_USAGE,
            "class",
        ),
        (
            "keyword in derived package",
            &["new", "object", "--yes"],
            EXIT_USAGE,
            "--package",
        ),
        (
            "conflicting routes flags",
            &["new", "demo", "--routes", "--no-routes"],
            EXIT_USAGE,
            "--no-routes",
        ),
        (
            "conflicting inject flags",
            &["new", "demo", "--inject", "--no-inject"],
            EXIT_USAGE,
            "--no-inject",
        ),
        (
            "conflicting skills flags",
            &["new", "demo", "--skills", "--no-skills"],
            EXIT_USAGE,
            "--no-skills",
        ),
        (
            "invalid design system",
            &["new", "demo", "--design-system", "cupertino"],
            EXIT_USAGE,
            "--design-system",
        ),
        (
            "non-empty target exists",
            &["new", "taken-app", "--yes"],
            EXIT_FAILED,
            "already exists",
        ),
    ];

    for &(label, argv, expected_code, needle) in error_cases {
        let mut out = Vec::new();
        let mut err = Vec::new();
        let code = match cli::parse_args(argv) {
            Ok(parsed) => crow_cli::execute(parsed, &crow_home, &base, &mut out, &mut err),
            Err(pe) => {
                let _ = writeln_str(&mut err, &pe.error.message);
                if let Some(h) = &pe.error.help {
                    let _ = writeln_str(&mut err, h);
                }
                pe.error.exit_code
            }
        };
        assert_eq!(code, expected_code, "case '{label}' ({argv:?})");
        let stderr = String::from_utf8(err).unwrap();
        assert!(
            stderr.contains(needle),
            "case '{label}' expected '{needle}' in stderr:\n{stderr}"
        );
    }

    // C. Pure resolution matrix for valid flag combinations & `needs_any_prompt`.
    let flag_cases: &[(&[&str], &str, &str, &str, bool, bool, bool, bool, bool)] = &[
        // (argv, name, pkg, ds, routes, inject, toml, skills, needs_prompt)
        (
            &["new", "demo"],
            "demo",
            "com.example.demo",
            "none",
            false,
            false,
            false,
            true,
            true,
        ),
        (
            &["new", "empty-app"],
            "empty-app",
            "com.example.emptyapp",
            "none",
            false,
            false,
            false,
            true,
            true,
        ),
        (
            &["new", "object", "--package", "com.example.objectapp"],
            "object",
            "com.example.objectapp",
            "none",
            false,
            false,
            false,
            true,
            true,
        ),
        (
            &[
                "new",
                "demo",
                "--design-system",
                "lens",
                "--routes",
                "--inject",
                "--toml",
                "--no-skills",
            ],
            "demo",
            "com.example.demo",
            "lens",
            true,
            true,
            true,
            false,
            true,
        ),
        (
            &[
                "new",
                "demo",
                "--package",
                "org.acme.demo",
                "--design-system",
                "lens",
                "--no-routes",
                "--no-inject",
                "--skills",
            ],
            "demo",
            "org.acme.demo",
            "lens",
            false,
            false,
            false,
            true,
            false,
        ),
        (
            &[
                "new",
                "demo",
                "--package",
                "org.acme.demo",
                "--design-system",
                "material3",
                "--routes",
                "--inject",
                "--no-skills",
            ],
            "demo",
            "org.acme.demo",
            "material3",
            true,
            true,
            false,
            false,
            false,
        ),
    ];

    for &(
        argv,
        exp_name,
        exp_pkg,
        exp_ds,
        exp_routes,
        exp_inject,
        exp_toml,
        exp_skills,
        exp_needs_prompt,
    ) in flag_cases
    {
        let parsed = cli::parse_args(argv).unwrap_or_else(|e| panic!("parse {argv:?}: {e}"));
        let cli::Command::New {
            name,
            design_system,
            routes,
            inject,
            toml,
            gradle,
            skills,
            dir,
            package,
            json,
        } = parsed.command
        else {
            panic!("expected Command::New");
        };
        let args = NewArgs {
            name,
            design_system,
            routes,
            inject,
            toml,
            gradle,
            skills,
            dir,
            package,
            json,
        };
        assert_eq!(
            new_cmd::needs_any_prompt(&args),
            exp_needs_prompt,
            "needs_any_prompt for {argv:?}"
        );
        let resolved = new_cmd::resolve_non_interactive(&args, &base)
            .unwrap_or_else(|e| panic!("resolve {argv:?}: {}", e.message));
        assert_eq!(resolved.name, exp_name, "{argv:?}");
        assert_eq!(resolved.package, exp_pkg, "{argv:?}");
        assert_eq!(resolved.design_system, exp_ds, "{argv:?}");
        assert_eq!(resolved.routes, exp_routes, "{argv:?}");
        assert_eq!(resolved.inject, exp_inject, "{argv:?}");
        assert_eq!(resolved.toml, exp_toml, "{argv:?}");
        assert_eq!(resolved.install_skills, exp_skills, "{argv:?}");
        assert!(!resolved.prompted);
    }

    let _ = fs::remove_dir_all(&base);
}

fn writeln_str(buf: &mut Vec<u8>, s: &str) -> std::io::Result<()> {
    use std::io::Write;
    writeln!(buf, "{s}")
}

// ---------------------------------------------------------------------------
// 3. Scripted interactive wizard + end-to-end settled output & tree tests
// ---------------------------------------------------------------------------

#[test]
fn scripted_wizard_handles_validation_partial_flags_keywords_and_esc() {
    let base = temp_dir("scripted");
    let plain = TermProfile::plain(80);

    // 1. Full wizard with inline validation error on name + custom package + Lens + routes+inject + no skills.
    let blank = NewArgs {
        name: None,
        design_system: None,
        routes: None,
        inject: None,
        toml: false,
        gradle: false,
        skills: None,
        dir: None,
        package: None,
        json: false,
    };
    let mut input = ScriptedInput::from_bytes(
        // Bad name -> Enter (rejected) -> Ctrl-U -> coffee-journal + Enter
        // Custom pkg -> org.acme.coffee + Enter
        // Design system -> Down, Down (Lens) + Enter
        // Features -> Space (routes) + Down + Space (inject) + Enter
        // Skills -> 'n' + Enter
        b"123bad\r\x15coffee-journal\rorg.acme.coffee\r\x1b[B\x1b[B\r \x1b[B \rn\r",
    );
    let mut err = Vec::new();
    let res = new_cmd::resolve_with_input(&blank, &base, &mut input, &mut err, plain).unwrap();
    assert_eq!(res.name, "coffee-journal");
    assert_eq!(res.package, "org.acme.coffee");
    assert_eq!(res.design_system, "lens");
    assert!(res.routes);
    assert!(res.inject);
    assert!(!res.install_skills);
    assert!(res.prompted);
    let err_txt = String::from_utf8(err).unwrap();
    assert!(err_txt.contains("Create a new Crow app"), "{err_txt}");
    assert!(
        err_txt.contains("Invalid project name '123bad'"),
        "{err_txt}"
    );

    // 2. Partial flags (`name`, `design-system`, `routes` given) skip those questions and only ask
    //    package, inject confirm, and skills confirm.
    let partial = NewArgs {
        name: Some("roast-log".into()),
        design_system: Some("lens".into()),
        routes: Some(true),
        inject: None,
        toml: false,
        gradle: false,
        skills: None,
        dir: None,
        package: None,
        json: false,
    };
    let mut input2 = ScriptedInput::from_bytes(b"\ry\r\r");
    let mut err2 = Vec::new();
    let res2 = new_cmd::resolve_with_input(&partial, &base, &mut input2, &mut err2, plain).unwrap();
    assert_eq!(res2.name, "roast-log");
    assert_eq!(res2.package, "com.example.roastlog");
    assert_eq!(res2.design_system, "lens");
    assert!(res2.routes);
    assert!(res2.inject);
    assert!(res2.install_skills);
    let err2_txt = String::from_utf8(err2).unwrap();
    assert!(
        !err2_txt.contains("Project name"),
        "should skip pre-answered name:\n{err2_txt}"
    );
    assert!(
        !err2_txt.contains("Design system"),
        "should skip pre-answered design system:\n{err2_txt}"
    );
    assert!(
        err2_txt.contains("Include dependency injection"),
        "{err2_txt}"
    );

    // 3. Kotlin keyword typed interactively suggests `com.example.objectapp` so Enter succeeds.
    let mut input3 = ScriptedInput::from_bytes(b"object\r\r\r\r\r");
    let mut err3 = Vec::new();
    let res3 = new_cmd::resolve_with_input(&blank, &base, &mut input3, &mut err3, plain).unwrap();
    assert_eq!(res3.name, "object");
    assert_eq!(res3.package, "com.example.objectapp");
    assert_eq!(res3.rpc_package.as_deref(), Some("com.example.objectapp"));

    // 4. Esc mid-wizard cancels with exit code 130.
    let mut input4 = ScriptedInput::from_bytes(b"my-app\r\x1b");
    let mut err4 = Vec::new();
    let cancel_err = new_cmd::resolve_with_input(&blank, &base, &mut input4, &mut err4, plain)
        .expect_err("Esc must cancel");
    assert_eq!(cancel_err.exit_code, EXIT_INTERRUPTED);
    assert_eq!(cancel_err.kind, "interrupted");

    let _ = fs::remove_dir_all(&base);
}

#[test]
fn crow_new_end_to_end_prints_summary_settled_steps_tree_and_next_steps() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let token = "1".repeat(64);

    let base = temp_dir("e2e-out");
    let crow_home = base.join("home");
    fs::create_dir_all(&crow_home).unwrap();
    write_test_skill(&crow_home.join("skills"), "crow-app");
    write_test_skill(&crow_home.join("skills"), "crow-core");

    let daemon_doc = JsonObjectBuilder::new()
        .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
        .str_field("transport", "tcp")
        .str_field("endpoint", addr.to_string())
        .str_field("token", &token)
        .int_field("pid", i64::from(std::process::id()))
        .build();
    fs::write(crow_home.join("daemon.json"), daemon_doc.to_json_string()).unwrap();

    let ws = base.join("ws");
    fs::create_dir_all(&ws).unwrap();
    let ws_srv = ws.clone();

    let server = thread::spawn(move || {
        for _ in 0..2 {
            let (mut conn, _) = listener.accept().unwrap();
            let _ = protocol::read_frame(&mut conn).unwrap();
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_HELLO,
                    stream_id: 0,
                    payload: PROTOCOL_VERSION.to_be_bytes().to_vec(),
                },
            )
            .unwrap();
            let req = protocol::read_frame(&mut conn).unwrap();
            let parsed = json::parse(std::str::from_utf8(&req.payload).unwrap()).unwrap();
            let id = parsed.get("id").and_then(JsonValue::as_i64).unwrap();
            let name = parsed
                .get("params")
                .and_then(|p| p.get("name"))
                .and_then(JsonValue::as_str)
                .unwrap();

            let proj_dir = ws_srv.join(name);
            let files = [
                "crow.jsonc",
                "src/main/kotlin/com/example/demo/App.kt",
                "src/main/kotlin/com/example/demo/home/HomeScreen.kt",
                "src/main/kotlin/com/example/demo/home/Counter.kt",
                "src/test/kotlin/com/example/demo/home/CounterTest.kt",
                ".gitignore",
            ];
            let mut abs_files = Vec::new();
            for rel in files {
                let f = proj_dir.join(rel);
                fs::create_dir_all(f.parent().unwrap()).unwrap();
                fs::write(&f, "// test\n").unwrap();
                abs_files.push(JsonValue::String(f.to_string_lossy().into_owned()));
            }

            // Emit slice-2 settled progress event.
            let prog = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .str_field("method", "build/progress")
                .field(
                    "params",
                    JsonObjectBuilder::new()
                        .str_field("phase", "scaffold")
                        .str_field("status", "done")
                        .str_field("message", "Created 6 files")
                        .int_field("percent", 100)
                        .int_field("durationMs", 14)
                        .int_field("count", 6)
                        .build(),
                )
                .build();
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_RPC,
                    stream_id: 1,
                    payload: prog.to_json_string().into_bytes(),
                },
            )
            .unwrap();

            let result = JsonObjectBuilder::new()
                .bool_field("ok", true)
                .int_field("exitCode", 0)
                .str_field("projectDir", proj_dir.to_string_lossy())
                .str_field("package", "com.example.demo")
                .field("createdFiles", JsonValue::Array(abs_files))
                .build();
            let resp = JsonObjectBuilder::new()
                .str_field("jsonrpc", "2.0")
                .int_field("id", id)
                .field("result", result)
                .build();
            protocol::write_frame(
                &mut conn,
                &Frame {
                    channel_kind: CHANNEL_RPC,
                    stream_id: 1,
                    payload: resp.to_json_string().into_bytes(),
                },
            )
            .unwrap();
        }
    });

    // 1. Normal non-interactive run: summary + settled steps on stderr, tree + next steps on stdout.
    let mut out = Vec::new();
    let mut err = Vec::new();
    let cmd = cli::parse_args(&["new", "demo", "--design-system", "lens", "--yes"]).unwrap();
    assert_eq!(
        crow_cli::execute(cmd, &crow_home, &ws, &mut out, &mut err),
        EXIT_OK
    );
    let stdout = String::from_utf8(out).unwrap();
    let stderr = String::from_utf8(err).unwrap();
    assert!(
        stderr.contains("Creating demo"),
        "stderr summary:\n{stderr}"
    );
    assert!(
        stderr.contains("✓ Created 6 files"),
        "stderr settled create:\n{stderr}"
    );
    assert!(
        stderr.contains("✓ Installed 2 Crow skills"),
        "stderr settled skills:\n{stderr}"
    );
    assert!(stdout.contains("demo/"), "stdout tree:\n{stdout}");
    assert!(stdout.contains("App.kt"), "stdout tree:\n{stdout}");
    assert!(
        stdout.contains(".agents/skills/  (2 Crow skills)"),
        "stdout tree:\n{stdout}"
    );
    assert!(stdout.contains("Next steps:"), "stdout next:\n{stdout}");
    assert!(stdout.contains("  cd demo"), "stdout cd:\n{stdout}");
    assert!(stdout.contains("  crow dev"), "stdout dev:\n{stdout}");
    assert!(stdout.contains("  crow test"), "stdout test:\n{stdout}");

    // 2. Quiet mode: no stderr summary/steps, single-line stdout result.
    let mut q_out = Vec::new();
    let mut q_err = Vec::new();
    let q_cmd = cli::parse_args(&["new", "demo-quiet", "--quiet", "--yes"]).unwrap();
    assert_eq!(
        crow_cli::execute(q_cmd, &crow_home, &ws, &mut q_out, &mut q_err),
        EXIT_OK
    );
    assert!(
        q_err.is_empty(),
        "quiet stderr must be empty: {}",
        String::from_utf8_lossy(&q_err)
    );
    assert_eq!(
        String::from_utf8(q_out).unwrap().trim(),
        "✓ Created demo-quiet in demo-quiet"
    );

    server.join().unwrap();
    let _ = fs::remove_dir_all(&base);
}

// ---------------------------------------------------------------------------
// 4. Real PTY integration tests (`python3 -c 'import pty'`) with hard timeout
// ---------------------------------------------------------------------------

#[cfg(unix)]
mod pty_new_tests {
    use super::*;
    use std::io::Read;
    use std::os::unix::net::UnixListener;
    use std::process::{Command, Stdio};
    use std::sync::atomic::{AtomicBool, AtomicUsize};
    use std::sync::{Arc, Mutex};
    use std::time::{Duration, Instant};

    const HARD_TEST_TIMEOUT: Duration = Duration::from_secs(25);

    fn run_python_with_timeout(
        label: &str,
        script: &str,
        args: &[&str],
        timeout: Duration,
    ) -> Result<(String, String), String> {
        let mut cmd = {
            // A PTY test drives the interactive CLI: CI markers (GitHub sets CI=true) would
            // rightly turn prompts and spinners off.
            let mut c = Command::new("python3");
            for v in [
                "CI",
                "GITHUB_ACTIONS",
                "GITLAB_CI",
                "BUILDKITE",
                "TF_BUILD",
                "JENKINS_URL",
            ] {
                c.env_remove(v);
            }
            c
        };
        cmd.arg("-c").arg(script);
        for a in args {
            cmd.arg(a);
        }
        cmd.stdout(Stdio::piped()).stderr(Stdio::piped());
        let mut child = cmd
            .spawn()
            .map_err(|e| format!("{label}: failed to spawn python3: {e}"))?;

        let mut stdout_pipe = child.stdout.take().unwrap();
        let mut stderr_pipe = child.stderr.take().unwrap();
        let out_t = thread::spawn(move || {
            let mut s = String::new();
            let _ = stdout_pipe.read_to_string(&mut s);
            s
        });
        let err_t = thread::spawn(move || {
            let mut s = String::new();
            let _ = stderr_pipe.read_to_string(&mut s);
            s
        });

        let deadline = Instant::now() + timeout;
        let status = loop {
            match child.try_wait() {
                Ok(Some(st)) => break Some(st),
                Ok(None) => {
                    if Instant::now() >= deadline {
                        let _ = child.kill();
                        let _ = child.wait();
                        break None;
                    }
                    thread::sleep(Duration::from_millis(25));
                }
                Err(e) => {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err(format!("{label}: wait failed: {e}"));
                }
            }
        };

        let stdout = out_t.join().unwrap_or_default();
        let stderr = err_t.join().unwrap_or_default();
        match status {
            Some(st) if st.success() => Ok((stdout, stderr)),
            Some(st) => Err(format!(
                "{label} exited with {st}\nstdout:\n{stdout}\nstderr:\n{stderr}"
            )),
            None => Err(format!(
                "{label} timed out after {timeout:?} and was killed\nstdout:\n{stdout}\nstderr:\n{stderr}"
            )),
        }
    }

    #[test]
    fn pty_wizard_handles_full_flow_ctrl_c_esc_yes_error_and_all_flags() {
        let base = temp_dir("pty-wizard");
        let crow_home = base.join("home");
        fs::create_dir_all(&crow_home).unwrap();
        write_test_skill(&crow_home.join("skills"), "crow-app");
        write_test_skill(&crow_home.join("skills"), "crow-core");

        let ws = base.join("ws");
        fs::create_dir_all(&ws).unwrap();

        let sock = crow_home.join("d.sock");
        let token = "7".repeat(64);
        let listener = UnixListener::bind(&sock).unwrap();
        listener.set_nonblocking(true).unwrap();

        let daemon_doc = JsonObjectBuilder::new()
            .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
            .str_field("transport", "unix")
            .str_field("endpoint", sock.to_string_lossy())
            .str_field("token", &token)
            .int_field("pid", i64::from(std::process::id()))
            .build();
        fs::write(crow_home.join("daemon.json"), daemon_doc.to_json_string()).unwrap();

        let stop = Arc::new(AtomicBool::new(false));
        let stop_srv = Arc::clone(&stop);
        let rpc_calls = Arc::new(Mutex::new(Vec::<JsonValue>::new()));
        let rpc_calls_srv = Arc::clone(&rpc_calls);
        let call_count = Arc::new(AtomicUsize::new(0));
        let call_count_srv = Arc::clone(&call_count);

        let server = thread::spawn(move || {
            while !stop_srv.load(Ordering::SeqCst) {
                match listener.accept() {
                    Ok((mut conn, _)) => {
                        let _ = conn.set_nonblocking(false);
                        let _ = conn.set_read_timeout(Some(Duration::from_secs(3)));
                        let _ = conn.set_write_timeout(Some(Duration::from_secs(3)));
                        let Ok(_) = protocol::read_frame(&mut conn) else {
                            continue;
                        };
                        let _ = protocol::write_frame(
                            &mut conn,
                            &Frame {
                                channel_kind: CHANNEL_HELLO,
                                stream_id: 0,
                                payload: PROTOCOL_VERSION.to_be_bytes().to_vec(),
                            },
                        );
                        let Ok(req) = protocol::read_frame(&mut conn) else {
                            continue;
                        };
                        let parsed =
                            json::parse(std::str::from_utf8(&req.payload).unwrap()).unwrap();
                        let id = parsed.get("id").and_then(JsonValue::as_i64).unwrap();
                        let params = parsed.get("params").cloned().unwrap_or(JsonValue::Null);
                        rpc_calls_srv.lock().unwrap().push(params.clone());
                        call_count_srv.fetch_add(1, Ordering::SeqCst);

                        let name = params
                            .get("name")
                            .and_then(JsonValue::as_str)
                            .unwrap_or("app");
                        let pkg = params
                            .get("package")
                            .and_then(JsonValue::as_str)
                            .unwrap_or("com.example.app");
                        let cwd_str = params.get("cwd").and_then(JsonValue::as_str).unwrap_or(".");
                        let routes = params
                            .get("routes")
                            .and_then(JsonValue::as_bool)
                            .unwrap_or(false);

                        let proj_dir = PathBuf::from(cwd_str).join(name);
                        let pkg_path = pkg.replace('.', "/");
                        let mut rels = vec![
                            "crow.jsonc".to_string(),
                            format!("src/main/kotlin/{pkg_path}/App.kt"),
                            format!("src/main/kotlin/{pkg_path}/home/HomeScreen.kt"),
                            format!("src/main/kotlin/{pkg_path}/home/Counter.kt"),
                            format!("src/test/kotlin/{pkg_path}/home/CounterTest.kt"),
                            ".gitignore".to_string(),
                        ];
                        if routes {
                            rels.push(format!("src/main/kotlin/{pkg_path}/routes/index.kt"));
                        }
                        let mut abs_files = Vec::new();
                        for rel in &rels {
                            let f = proj_dir.join(rel);
                            fs::create_dir_all(f.parent().unwrap()).unwrap();
                            fs::write(&f, "// generated\n").unwrap();
                            abs_files.push(JsonValue::String(f.to_string_lossy().into_owned()));
                        }

                        let prog = JsonObjectBuilder::new()
                            .str_field("jsonrpc", "2.0")
                            .str_field("method", "build/progress")
                            .field(
                                "params",
                                JsonObjectBuilder::new()
                                    .str_field("phase", "scaffold")
                                    .str_field("status", "done")
                                    .str_field("message", format!("Created {} files", rels.len()))
                                    .int_field("percent", 100)
                                    .int_field("durationMs", 12)
                                    .int_field("count", rels.len() as i64)
                                    .build(),
                            )
                            .build();
                        let _ = protocol::write_frame(
                            &mut conn,
                            &Frame {
                                channel_kind: CHANNEL_RPC,
                                stream_id: 1,
                                payload: prog.to_json_string().into_bytes(),
                            },
                        );

                        let result = JsonObjectBuilder::new()
                            .bool_field("ok", true)
                            .int_field("exitCode", 0)
                            .str_field("projectDir", proj_dir.to_string_lossy())
                            .str_field("package", pkg)
                            .field("createdFiles", JsonValue::Array(abs_files))
                            .build();
                        let resp = JsonObjectBuilder::new()
                            .str_field("jsonrpc", "2.0")
                            .int_field("id", id)
                            .field("result", result)
                            .build();
                        let _ = protocol::write_frame(
                            &mut conn,
                            &Frame {
                                channel_kind: CHANNEL_RPC,
                                stream_id: 1,
                                payload: resp.to_json_string().into_bytes(),
                            },
                        );
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(15));
                    }
                    Err(_) => break,
                }
            }
        });

        let crow_bin = env!("CARGO_BIN_EXE_crow");
        let py = r#"
import fcntl, os, pty, re, select, signal, subprocess, sys, termios, time

ANSI_RE = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]")
def strip_ansi(s):
    return ANSI_RE.sub("", s)

crow_bin, crow_home, ws = sys.argv[1], sys.argv[2], sys.argv[3]
stage = "init"
active_proc = None

def on_alarm(signum, frame):
    if active_proc is not None and active_proc.poll() is None:
        try:
            os.kill(active_proc.pid, signal.SIGKILL)
        except OSError:
            pass
    sys.stderr.write(f"WATCHDOG TIMEOUT waiting at stage: {stage}\n")
    sys.exit(99)

signal.signal(signal.SIGALRM, on_alarm)
signal.alarm(20)

def base_env():
    env = os.environ.copy()
    env["CROW_HOME"] = crow_home
    env["LANG"] = "en_US.UTF-8"
    env["TERM"] = "xterm-256color"
    env.pop("NO_COLOR", None)
    env.pop("CI", None)
    env.pop("GITHUB_ACTIONS", None)
    return env

def read_until(master, buf, needle, label, timeout=6.0):
    global stage
    stage = f"waiting for {label!r} ({needle!r})"
    deadline = time.monotonic() + timeout
    while needle not in buf[0]:
        rem = deadline - time.monotonic()
        if rem <= 0:
            raise AssertionError(f"Timed out waiting for {label!r} ({needle!r}); got so far:\n{buf[0]}")
        r, _, _ = select.select([master], [], [], min(0.1, rem))
        if r:
            try:
                chunk = os.read(master, 4096)
            except OSError:
                break
            if not chunk:
                break
            buf[0] += chunk.decode("utf-8", "replace")

def drain_and_wait(master, proc, buf, timeout=6.0):
    deadline = time.monotonic() + timeout
    while True:
        rem = deadline - time.monotonic()
        if rem <= 0:
            proc.kill()
            proc.wait()
            raise AssertionError(f"Timed out waiting for process exit; output:\n{buf[0]}")
        r, _, _ = select.select([master], [], [], min(0.05, rem))
        if r:
            try:
                chunk = os.read(master, 4096)
            except OSError:
                chunk = b""
            if chunk:
                buf[0] += chunk.decode("utf-8", "replace")
                continue
        if proc.poll() is not None:
            while True:
                r2, _, _ = select.select([master], [], [], 0.05)
                if not r2:
                    break
                try:
                    chunk = os.read(master, 4096)
                except OSError:
                    break
                if not chunk:
                    break
                buf[0] += chunk.decode("utf-8", "replace")
            return proc.returncode

def spawn_in_pty(argv):
    global active_proc
    master, slave = pty.openpty()
    orig = termios.tcgetattr(master)
    def setup_ctty():
        os.setsid()
        fcntl.ioctl(slave, termios.TIOCSCTTY, 0)
    proc = subprocess.Popen(
        [crow_bin] + argv,
        cwd=ws,
        stdin=slave,
        stdout=slave,
        stderr=slave,
        env=base_env(),
        preexec_fn=setup_ctty,
    )
    active_proc = proc
    return master, slave, orig, proc

def assert_restored(label, orig, master, output):
    pendin = getattr(termios, "PENDIN", 0x20000000)
    after = termios.tcgetattr(master)
    assert (after[3] & ~pendin) == (orig[3] & ~pendin), f"{label}: lflag not restored: {orig[3]:#x} vs {after[3]:#x}"
    assert after[0] == orig[0], f"{label}: iflag not restored: {orig[0]:#x} vs {after[0]:#x}"
    if "\x1b[?25l" in output:
        assert "\x1b[?25h" in output, f"{label}: cursor hidden without restore:\n{output!r}"

# 1. Ctrl-C mid-wizard: exit 130, terminal restored, nothing written to disk.
master, slave, orig, proc = spawn_in_pty(["new"])
buf = [""]
try:
    read_until(master, buf, "Project name", "ctrl-c project name")
    os.write(master, b"aborted-app\r")
    read_until(master, buf, "Package name", "ctrl-c package name")
    os.write(master, b"\r")
    read_until(master, buf, "Design system", "ctrl-c design system")
    raw_now = termios.tcgetattr(master)
    assert (raw_now[3] & termios.ICANON) == 0, "wizard must be in raw mode while prompting"
    stage = "sending Ctrl-C on Design system"
    os.write(master, b"\x03")
    rc = drain_and_wait(master, proc, buf)
    assert rc == 130, f"Ctrl-C expected 130, got {rc}\n{buf[0]}"
    assert "Cancelled" in buf[0], f"Ctrl-C expected Cancelled:\n{buf[0]}"
    assert_restored("ctrl-c", orig, master, buf[0])
    assert not os.path.exists(os.path.join(ws, "aborted-app")), "Ctrl-C left aborted-app directory behind!"
finally:
    os.close(slave)
    os.close(master)

# 2. Bare Esc on first prompt: exit 130, terminal restored, nothing written.
master, slave, orig, proc = spawn_in_pty(["new"])
buf = [""]
try:
    read_until(master, buf, "Project name", "esc project name")
    stage = "sending Esc on Project name"
    os.write(master, b"\x1b")
    rc = drain_and_wait(master, proc, buf)
    assert rc == 130, f"Esc expected 130, got {rc}\n{buf[0]}"
    assert "Cancelled" in buf[0], f"Esc expected Cancelled:\n{buf[0]}"
    assert_restored("esc", orig, master, buf[0])
finally:
    os.close(slave)
    os.close(master)

# 3. `crow new -y` without <name> in a TTY: exit 2 naming <name>, zero prompts.
master, slave, orig, proc = spawn_in_pty(["new", "-y"])
buf = [""]
try:
    stage = "waiting for crow new -y usage error"
    rc = drain_and_wait(master, proc, buf)
    assert rc == 2, f"crow new -y expected exit 2, got {rc}\n{buf[0]}"
    assert "<name>" in buf[0], f"crow new -y must name <name>:\n{buf[0]}"
    assert_restored("new -y", orig, master, buf[0])
finally:
    os.close(slave)
    os.close(master)

# 4. Full interactive wizard with real keys (name -> default pkg -> Lens -> routes+inject -> skills yes).
master, slave, orig, proc = spawn_in_pty(["new"])
buf = [""]
try:
    read_until(master, buf, "Project name", "full wizard project name")
    os.write(master, b"coffee-journal\r")
    read_until(master, buf, "com.example.coffeejournal", "full wizard derived package")
    os.write(master, b"\r")
    read_until(master, buf, "Design system", "full wizard design system")
    os.write(master, b"\x1b[B\x1b[B\r")  # Down, Down -> Lens, Enter
    read_until(master, buf, "Features", "full wizard features")
    os.write(master, b" \x1b[B \r")  # Space (routes), Down, Space (inject), Enter
    read_until(master, buf, "Install Crow Agent Skills?", "full wizard skills")
    os.write(master, b"\r")  # Default Yes
    stage = "waiting for full wizard completion"
    rc = drain_and_wait(master, proc, buf)
    assert rc == 0, f"full wizard expected exit 0, got {rc}\n{buf[0]}"
    assert_restored("full-wizard", orig, master, buf[0])
    for expected in [
        "Summary",
        "Lens (crow-lens)",
        "routes, inject",
        "Created 7 files",
        "Installed 2 Crow skills",
        "coffee-journal/",
        "index.kt",
        "Next steps:",
        "cd coffee-journal",
        "crow dev",
        "crow test",
    ]:
        assert expected in buf[0], f"full wizard output missing {expected!r}:\n{buf[0]}"
    assert os.path.isfile(os.path.join(ws, "coffee-journal/.agents/skills/crow-core/SKILL.md"))
    assert os.path.isfile(os.path.join(ws, "coffee-journal/.claude/skills/crow-app/SKILL.md"))
finally:
    os.close(slave)
    os.close(master)

# 5. All flags provided in a live TTY -> zero prompts, exits 0 without sending any keys!
master, slave, orig, proc = spawn_in_pty([
    "new", "fast-app",
    "--package", "org.acme.fast",
    "--design-system", "material3",
    "--no-routes", "--no-inject", "--no-skills",
])
buf = [""]
try:
    stage = "waiting for all-flags TTY run without input"
    rc = drain_and_wait(master, proc, buf)
    assert rc == 0, f"all-flags expected exit 0, got {rc}\n{buf[0]}"
    assert_restored("all-flags", orig, master, buf[0])
    plain5 = strip_ansi(buf[0])
    assert "Create a new Crow app" not in plain5, f"all-flags should not open wizard:\n{plain5}"
    assert "Creating fast-app (org.acme.fast)" in plain5, f"all-flags missing summary:\n{plain5}"
    assert "cd fast-app" in plain5, f"all-flags missing next steps:\n{plain5}"
    assert not os.path.exists(os.path.join(ws, "fast-app/.agents/skills")), "no-skills must skip skills"
finally:
    os.close(slave)
    os.close(master)

print("PTY_NEW_OK")
"#;

        let res = run_python_with_timeout(
            "pty_wizard_suite",
            py,
            &[crow_bin, crow_home.to_str().unwrap(), ws.to_str().unwrap()],
            HARD_TEST_TIMEOUT,
        );

        stop.store(true, Ordering::SeqCst);
        let _ = server.join();

        let (stdout, stderr) = res.unwrap_or_else(|e| panic!("PTY new wizard test failed:\n{e}"));
        assert!(
            stdout.contains("PTY_NEW_OK"),
            "stdout={stdout}\nstderr={stderr}"
        );

        // Verify mock daemon was NEVER called on Ctrl-C / Esc / `-y` error, and received exact
        // parameters for the 2 successful runs (coffee-journal and fast-app).
        assert_eq!(
            call_count.load(Ordering::SeqCst),
            2,
            "expected exactly 2 build/new RPC calls"
        );
        let calls = rpc_calls.lock().unwrap();
        assert_eq!(
            calls[0].get("name").and_then(JsonValue::as_str),
            Some("coffee-journal")
        );
        assert_eq!(
            calls[0].get("package").and_then(JsonValue::as_str),
            Some("com.example.coffeejournal")
        );
        assert_eq!(
            calls[0].get("designSystem").and_then(JsonValue::as_str),
            Some("lens")
        );
        assert_eq!(
            calls[0].get("routes").and_then(JsonValue::as_bool),
            Some(true)
        );
        assert_eq!(
            calls[0].get("inject").and_then(JsonValue::as_bool),
            Some(true)
        );

        assert_eq!(
            calls[1].get("name").and_then(JsonValue::as_str),
            Some("fast-app")
        );
        assert_eq!(
            calls[1].get("package").and_then(JsonValue::as_str),
            Some("org.acme.fast")
        );
        assert_eq!(
            calls[1].get("designSystem").and_then(JsonValue::as_str),
            Some("material3")
        );
        assert_eq!(
            calls[1].get("routes").and_then(JsonValue::as_bool),
            Some(false)
        );
        assert_eq!(
            calls[1].get("inject").and_then(JsonValue::as_bool),
            Some(false)
        );

        let _ = fs::remove_dir_all(&base);
    }
}

#[test]
fn crow_new_gradle_flag_summary_next_steps_help_completions_and_rpc() {
    let base = temp_dir("gradle-flag");
    let plain = TermProfile::plain(80);
    let ascii = TermProfile::ascii(80);

    // 1. CLI help and shell completions include --gradle.
    let help = cli::render_help(Some("new"));
    assert!(
        help.contains("--gradle"),
        "crow new --help must document --gradle:\n{help}"
    );
    for shell in crow_cli::completions::SHELLS {
        let script = crow_cli::completions::script(shell).unwrap();
        assert!(
            script.contains("gradle"),
            "{shell} completions must include --gradle"
        );
    }

    // 2. Non-interactive resolution with --gradle alone and combined with --routes/--inject/--design-system/--toml/--no-skills.
    let combos: &[(&[&str], bool, bool, bool, &str, bool)] = &[
        (
            &["new", "gradle-only", "--gradle"],
            false,
            false,
            false,
            "none",
            true,
        ),
        (
            &["new", "gradle-routes", "--gradle", "--routes"],
            true,
            false,
            false,
            "none",
            true,
        ),
        (
            &[
                "new",
                "gradle-full",
                "--gradle",
                "--routes",
                "--inject",
                "--design-system",
                "lens",
                "--toml",
                "--no-skills",
            ],
            true,
            true,
            true,
            "lens",
            false,
        ),
    ];
    for &(argv, exp_routes, exp_inject, exp_toml, exp_ds, exp_skills) in combos {
        let parsed = cli::parse_args(argv).unwrap_or_else(|e| panic!("parse {argv:?}: {e}"));
        let cli::Command::New {
            name,
            design_system,
            routes,
            inject,
            toml,
            gradle,
            skills,
            dir,
            package,
            json,
        } = parsed.command
        else {
            panic!("expected Command::New");
        };
        assert!(gradle, "expected gradle=true for {argv:?}");
        let args = NewArgs {
            name,
            design_system,
            routes,
            inject,
            toml,
            gradle,
            skills,
            dir,
            package,
            json,
        };
        let resolved = new_cmd::resolve_non_interactive(&args, &base).unwrap();
        assert!(resolved.gradle);
        assert_eq!(resolved.routes, exp_routes);
        assert_eq!(resolved.inject, exp_inject);
        assert_eq!(resolved.toml, exp_toml);
        assert_eq!(resolved.design_system, exp_ds);
        assert_eq!(resolved.install_skills, exp_skills);
    }

    // 3. Interactive wizard preserves --gradle passed on the command line.
    let partial_gradle = NewArgs {
        name: Some("gradle-wiz".into()),
        design_system: Some("material3".into()),
        routes: Some(true),
        inject: Some(true),
        toml: false,
        gradle: true,
        skills: None,
        dir: None,
        package: Some("com.example.gradlewiz".into()),
        json: false,
    };
    let mut input = ScriptedInput::from_bytes(b"\r");
    let mut err_buf = Vec::new();
    let wiz_res =
        new_cmd::resolve_with_input(&partial_gradle, &base, &mut input, &mut err_buf, plain)
            .unwrap();
    assert!(wiz_res.gradle);
    assert!(wiz_res.prompted);
    let wiz_summary = new_cmd::render_choices_summary(&wiz_res, "gradle-wiz", plain);
    assert!(
        wiz_summary.contains("Gradle    build.gradle.kts"),
        "{wiz_summary}"
    );

    // 4. Compact summary and next steps reflect --gradle.
    let compact_flags = ResolvedNew {
        prompted: false,
        ..wiz_res.clone()
    };
    let compact = new_cmd::render_choices_summary(&compact_flags, "gradle-wiz", plain);
    assert!(compact.contains("gradle"), "{compact}");
    let compact_ascii = new_cmd::render_choices_summary(&compact_flags, "gradle-wiz", ascii);
    assert!(compact_ascii.contains("| gradle |"), "{compact_ascii}");

    let gradle_files = vec![
        "crow.jsonc".to_string(),
        "build.gradle.kts".to_string(),
        "settings.gradle.kts".to_string(),
        "gradle.properties".to_string(),
        "src/main/kotlin/com/example/gradlewiz/App.kt".to_string(),
        "src/test/resources/robolectric.properties".to_string(),
        ".gitignore".to_string(),
    ];
    let complete =
        new_cmd::render_new_complete("gradle-wiz", "gradle-wiz", &gradle_files, None, plain);
    assert!(complete.contains("build.gradle.kts"), "{complete}");
    assert!(complete.contains("settings.gradle.kts"), "{complete}");
    assert!(complete.contains("gradle.properties"), "{complete}");
    assert!(complete.contains("gradle assembleDebug"), "{complete}");

    // 5. End-to-end RPC forwards gradle=true to build/new.
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let token = "9".repeat(64);
    let crow_home = base.join("home");
    fs::create_dir_all(&crow_home).unwrap();
    let daemon_doc = JsonObjectBuilder::new()
        .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
        .str_field("transport", "tcp")
        .str_field("endpoint", addr.to_string())
        .str_field("token", &token)
        .int_field("pid", i64::from(std::process::id()))
        .build();
    fs::write(crow_home.join("daemon.json"), daemon_doc.to_json_string()).unwrap();

    let ws = base.join("ws");
    fs::create_dir_all(&ws).unwrap();
    let ws_srv = ws.clone();
    let server = thread::spawn(move || {
        let (mut conn, _) = listener.accept().unwrap();
        let _ = protocol::read_frame(&mut conn).unwrap();
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_HELLO,
                stream_id: 0,
                payload: PROTOCOL_VERSION.to_be_bytes().to_vec(),
            },
        )
        .unwrap();
        let req = protocol::read_frame(&mut conn).unwrap();
        let parsed = json::parse(std::str::from_utf8(&req.payload).unwrap()).unwrap();
        let id = parsed.get("id").and_then(JsonValue::as_i64).unwrap();
        let params = parsed.get("params").unwrap();
        assert_eq!(
            parsed.get("method").and_then(JsonValue::as_str),
            Some("build/new")
        );
        assert_eq!(
            params.get("name").and_then(JsonValue::as_str),
            Some("my-gradle-app")
        );
        assert_eq!(
            params.get("gradle").and_then(JsonValue::as_bool),
            Some(true)
        );
        assert_eq!(
            params.get("routes").and_then(JsonValue::as_bool),
            Some(true)
        );
        assert_eq!(
            params.get("inject").and_then(JsonValue::as_bool),
            Some(true)
        );

        let proj_dir = ws_srv.join("my-gradle-app");
        let files = [
            "crow.jsonc",
            "build.gradle.kts",
            "settings.gradle.kts",
            "gradle.properties",
            ".gitignore",
        ];
        let mut abs = Vec::new();
        for rel in files {
            let p = proj_dir.join(rel);
            fs::create_dir_all(p.parent().unwrap()).unwrap();
            fs::write(&p, "// ok\n").unwrap();
            abs.push(JsonValue::String(p.to_string_lossy().into_owned()));
        }
        let resp = JsonObjectBuilder::new()
            .str_field("jsonrpc", "2.0")
            .int_field("id", id)
            .field(
                "result",
                JsonObjectBuilder::new()
                    .bool_field("ok", true)
                    .int_field("exitCode", 0)
                    .str_field("projectDir", proj_dir.to_string_lossy())
                    .str_field("package", "com.example.mygradleapp")
                    .field("createdFiles", JsonValue::Array(abs))
                    .build(),
            )
            .build();
        protocol::write_frame(
            &mut conn,
            &Frame {
                channel_kind: CHANNEL_RPC,
                stream_id: 1,
                payload: resp.to_json_string().into_bytes(),
            },
        )
        .unwrap();
    });

    let parsed = cli::parse_args(&[
        "new",
        "my-gradle-app",
        "--gradle",
        "--routes",
        "--inject",
        "--no-skills",
    ])
    .unwrap();
    let mut out = Vec::new();
    let mut err = Vec::new();
    let code = crow_cli::execute(parsed, &crow_home, &ws, &mut out, &mut err);
    server.join().unwrap();
    assert_eq!(code, EXIT_OK, "stderr={}", String::from_utf8_lossy(&err));
    let stdout = String::from_utf8(out).unwrap();
    assert!(stdout.contains("build.gradle.kts"), "{stdout}");
    assert!(stdout.contains("settings.gradle.kts"), "{stdout}");
    assert!(stdout.contains("gradle assembleDebug"), "{stdout}");

    let _ = fs::remove_dir_all(&base);
}
