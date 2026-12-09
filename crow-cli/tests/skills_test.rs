//! Integration tests for `crow skills` (`list`, `add`, `update`) and `crow new` skill installation.

use std::fs;
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::thread;

use crow_cli::cli;
use crow_cli::json::{self, JsonObjectBuilder, JsonValue};
use crow_cli::protocol::{self, Frame, CHANNEL_HELLO, CHANNEL_RPC, PROTOCOL_VERSION};
use crow_cli::skills;

static SEQ: AtomicU64 = AtomicU64::new(1);

fn temp_dir(label: &str) -> PathBuf {
    let n = SEQ.fetch_add(1, Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!(
        "crow-cli-skills-{label}-{}-{n}",
        std::process::id()
    ));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

fn write_skill(root: &Path, name: &str, framework: Option<&str>, version: &str, internal: bool) {
    let dir = root.join(name);
    fs::create_dir_all(dir.join("references")).unwrap();
    let mut fm = format!(
        "---\nname: {name}\ndescription: >-\n  {name} guide: covers {name} APIs and workflows.\nlicense: Apache-2.0\nmetadata:\n"
    );
    if let Some(fw) = framework {
        fm.push_str(&format!("  framework: {fw}\n"));
    }
    if internal {
        fm.push_str("  internal: true\n");
    }
    fm.push_str(&format!("  version: \"{version}\"\n---\n\n# {name}\n"));
    fs::write(dir.join("SKILL.md"), fm).unwrap();
    fs::write(
        dir.join("references/guide.md"),
        format!("guide {name} {version}\n"),
    )
    .unwrap();
}

#[cfg(unix)]
fn make_executable(path: &Path) {
    use std::os::unix::fs::PermissionsExt;
    fs::set_permissions(path, fs::Permissions::from_mode(0o755)).unwrap();
}

#[test]
fn cli_skills_list_add_update_and_project_root_discovery() {
    let base = temp_dir("e2e");
    let crow_home = base.join("crow-home");
    let bundled = crow_home.join("skills");
    write_skill(&bundled, "crow-app", Some("crow"), "0.3.0-rc.1", false);
    write_skill(&bundled, "crow-core", Some("crow"), "0.3.0-rc.1", false);
    write_skill(
        &bundled,
        "crow-contributing",
        Some("crow"),
        "0.3.0-rc.1",
        true,
    );

    // Add an executable script to verify permission preservation.
    let script = bundled.join("crow-core/scripts/helper.sh");
    fs::create_dir_all(script.parent().unwrap()).unwrap();
    fs::write(&script, "#!/bin/sh\necho ok\n").unwrap();
    #[cfg(unix)]
    make_executable(&script);

    let project = base.join("my-app");
    let nested = project.join("src/main/kotlin");
    fs::create_dir_all(&nested).unwrap();
    fs::write(project.join("crow.jsonc"), "{\n  \"name\": \"my-app\"\n}\n").unwrap();

    // Run `crow skills list` from nested subdir -> discovers project root via crow.jsonc.
    let mut out = Vec::new();
    let mut err = Vec::new();
    let cmd = cli::parse_args(&["skills", "list"]).unwrap();
    assert_eq!(
        crow_cli::execute(cmd, &crow_home, &nested, &mut out, &mut err),
        0
    );
    let list_out = String::from_utf8(out.clone()).unwrap();
    assert!(list_out.contains("crow-app"), "list:\n{list_out}");
    assert!(list_out.contains("crow-core"), "list:\n{list_out}");
    assert!(
        list_out.contains("0.3.0-rc.1"),
        "stamped version missing:\n{list_out}"
    );
    assert!(list_out.contains("not installed"), "list:\n{list_out}");
    assert!(
        !list_out.contains("crow-contributing"),
        "internal skill leaked:\n{list_out}"
    );

    // Unknown skill name -> exit 1 with valid names listed.
    out.clear();
    err.clear();
    let cmd = cli::parse_args(&["skills", "add", "does-not-exist"]).unwrap();
    assert_eq!(
        crow_cli::execute(cmd, &crow_home, &nested, &mut out, &mut err),
        1
    );
    let err_txt = String::from_utf8(err.clone()).unwrap();
    assert!(err_txt.contains("does-not-exist"), "err:\n{err_txt}");
    assert!(
        err_txt.contains("crow-app") && err_txt.contains("crow-core"),
        "valid list:\n{err_txt}"
    );

    // `crow skills add` with no names installs all public skills into both folders at project root.
    out.clear();
    err.clear();
    let cmd = cli::parse_args(&["skills", "add"]).unwrap();
    assert_eq!(
        crow_cli::execute(cmd, &crow_home, &nested, &mut out, &mut err),
        0
    );
    assert!(project.join(".agents/skills/crow-app/SKILL.md").is_file());
    assert!(project.join(".agents/skills/crow-core/SKILL.md").is_file());
    assert!(project.join(".claude/skills/crow-app/SKILL.md").is_file());
    assert!(project.join(".claude/skills/crow-core/SKILL.md").is_file());
    assert!(!project.join(".agents/skills/crow-contributing").exists());
    assert!(!project.join(".claude/skills/crow-contributing").exists());
    assert!(
        !nested.join(".agents").exists(),
        "must install at project root, not nested cwd"
    );

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let mode = fs::metadata(project.join(".agents/skills/crow-core/scripts/helper.sh"))
            .unwrap()
            .permissions()
            .mode();
        assert_ne!(mode & 0o111, 0, "script executable bit should be preserved");
    }

    // Downgrade crow-core, add a stale file, edit a file, and add a non-Crow user skill.
    write_skill(
        &project.join(".agents/skills"),
        "crow-core",
        Some("crow"),
        "0.1.0",
        false,
    );
    write_skill(
        &project.join(".claude/skills"),
        "crow-core",
        Some("crow"),
        "0.1.0",
        false,
    );
    fs::write(
        project.join(".agents/skills/crow-core/removed-in-new.md"),
        "stale",
    )
    .unwrap();
    fs::write(
        project.join(".claude/skills/crow-core/removed-in-new.md"),
        "stale",
    )
    .unwrap();
    write_skill(
        &project.join(".agents/skills"),
        "team-rules",
        Some("internal-team"),
        "1.0.0",
        false,
    );
    write_skill(
        &project.join(".claude/skills"),
        "team-rules",
        None,
        "1.0.0",
        false,
    );
    fs::write(
        project.join(".agents/skills/team-rules/notes.md"),
        "do not touch",
    )
    .unwrap();
    fs::write(
        project.join(".claude/skills/team-rules/notes.md"),
        "do not touch",
    )
    .unwrap();

    // `crow skills list --json` marks crow-core outdated and crow-app current.
    out.clear();
    err.clear();
    let cmd = cli::parse_args(&["skills", "list", "--json"]).unwrap();
    assert_eq!(
        crow_cli::execute(cmd, &crow_home, &nested, &mut out, &mut err),
        0
    );
    let list_json = json::parse(&String::from_utf8(out.clone()).unwrap()).unwrap();
    let arr = list_json
        .get("skills")
        .and_then(JsonValue::as_array)
        .unwrap();
    assert_eq!(arr.len(), 2);
    let core_entry = arr
        .iter()
        .find(|v| v.get("name").and_then(JsonValue::as_str) == Some("crow-core"))
        .unwrap();
    assert_eq!(
        core_entry.get("outdated").and_then(JsonValue::as_bool),
        Some(true)
    );
    assert_eq!(
        core_entry
            .get("installedVersion")
            .and_then(JsonValue::as_str),
        Some("0.1.0")
    );
    assert_eq!(
        core_entry.get("bundledVersion").and_then(JsonValue::as_str),
        Some("0.3.0-rc.1")
    );

    // `crow skills update` replaces crow-core whole-folder (removing stale file) and keeps team-rules intact.
    out.clear();
    err.clear();
    let cmd = cli::parse_args(&["skills", "update"]).unwrap();
    assert_eq!(
        crow_cli::execute(cmd, &crow_home, &nested, &mut out, &mut err),
        0
    );
    let upd_out = String::from_utf8(out.clone()).unwrap();
    assert!(
        upd_out.contains("crow-core: 0.1.0 -> 0.3.0-rc.1"),
        "update:\n{upd_out}"
    );
    assert!(!project
        .join(".agents/skills/crow-core/removed-in-new.md")
        .exists());
    assert!(!project
        .join(".claude/skills/crow-core/removed-in-new.md")
        .exists());
    assert_eq!(
        fs::read_to_string(project.join(".agents/skills/team-rules/notes.md")).unwrap(),
        "do not touch"
    );
    assert_eq!(
        fs::read_to_string(project.join(".claude/skills/team-rules/notes.md")).unwrap(),
        "do not touch"
    );

    // Local edit at same version is also replaced on update.
    fs::write(
        project.join(".agents/skills/crow-app/references/guide.md"),
        "user edit",
    )
    .unwrap();
    out.clear();
    err.clear();
    let cmd = cli::parse_args(&["skills", "update"]).unwrap();
    assert_eq!(
        crow_cli::execute(cmd, &crow_home, &nested, &mut out, &mut err),
        0
    );
    let upd_edit = String::from_utf8(out.clone()).unwrap();
    assert!(
        upd_edit.contains("crow-app: 0.3.0-rc.1 -> 0.3.0-rc.1"),
        "update edit:\n{upd_edit}"
    );
    assert_eq!(
        fs::read_to_string(project.join(".agents/skills/crow-app/references/guide.md")).unwrap(),
        "guide crow-app 0.3.0-rc.1\n"
    );

    let _ = fs::remove_dir_all(&base);
}

#[test]
fn skills_add_falls_back_to_cwd_when_no_manifest_exists() {
    let base = temp_dir("nomanifest");
    let crow_home = base.join("crow-home");
    write_skill(
        &crow_home.join("skills"),
        "crow-core",
        Some("crow"),
        "0.1.0",
        false,
    );
    let empty_dir = base.join("plain-dir");
    fs::create_dir_all(&empty_dir).unwrap();

    let mut out = Vec::new();
    let mut err = Vec::new();
    let cmd = cli::parse_args(&["skills", "add", "crow-core"]).unwrap();
    assert_eq!(
        crow_cli::execute(cmd, &crow_home, &empty_dir, &mut out, &mut err),
        0
    );
    assert!(empty_dir
        .join(".agents/skills/crow-core/SKILL.md")
        .is_file());
    assert!(empty_dir
        .join(".claude/skills/crow-core/SKILL.md")
        .is_file());

    let _ = fs::remove_dir_all(&base);
}

#[test]
fn crow_new_installs_skills_by_default_and_no_skills_skips() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let token = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";

    let base = temp_dir("new-cmd");
    let crow_home = base.join("crow-home");
    fs::create_dir_all(&crow_home).unwrap();
    write_skill(
        &crow_home.join("skills"),
        "crow-app",
        Some("crow"),
        "0.1.0",
        false,
    );
    write_skill(
        &crow_home.join("skills"),
        "crow-core",
        Some("crow"),
        "0.1.0",
        false,
    );
    write_skill(
        &crow_home.join("skills"),
        "crow-contributing",
        Some("crow"),
        "0.1.0",
        true,
    );

    let daemon_doc = JsonObjectBuilder::new()
        .int_field("protocolVersion", i64::from(PROTOCOL_VERSION))
        .str_field("transport", "tcp")
        .str_field("endpoint", addr.to_string())
        .str_field("token", token)
        .int_field("pid", i64::from(std::process::id()))
        .build();
    fs::write(crow_home.join("daemon.json"), daemon_doc.to_json_string()).unwrap();

    let workspace = base.join("ws");
    fs::create_dir_all(&workspace).unwrap();
    let ws_clone = workspace.clone();

    let server = thread::spawn(move || {
        for _ in 0..3 {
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

            let proj_dir = ws_clone.join(name);
            fs::create_dir_all(&proj_dir).unwrap();
            fs::write(proj_dir.join("crow.jsonc"), "{}\n").unwrap();

            let output = format!(
                "Created Crow project '{name}' in {}\n  + crow.jsonc\nNext: cd {} && crow build",
                proj_dir.display(),
                proj_dir.display()
            );
            let result = JsonObjectBuilder::new()
                .bool_field("ok", true)
                .int_field("exitCode", 0)
                .str_field("projectDir", proj_dir.to_string_lossy())
                .str_field("output", output)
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

    // 1. Default `crow new with-skills` installs public skills and mentions them in Next:
    let mut out = Vec::new();
    let mut err = Vec::new();
    let cmd = cli::parse_args(&["new", "with-skills"]).unwrap();
    assert_eq!(
        crow_cli::execute(cmd, &crow_home, &workspace, &mut out, &mut err),
        0
    );
    let with_dir = workspace.join("with-skills");
    assert!(with_dir.join(".agents/skills/crow-app/SKILL.md").is_file());
    assert!(with_dir.join(".agents/skills/crow-core/SKILL.md").is_file());
    assert!(with_dir.join(".claude/skills/crow-app/SKILL.md").is_file());
    assert!(with_dir.join(".claude/skills/crow-core/SKILL.md").is_file());
    assert!(!with_dir.join(".agents/skills/crow-contributing").exists());
    let out_txt = String::from_utf8(out.clone()).unwrap();
    assert!(out_txt.contains("Next: cd"), "output:\n{out_txt}");
    assert!(
        out_txt.contains("skills") && out_txt.contains("crow skills update"),
        "Next output should mention skills:\n{out_txt}"
    );

    // 2. `crow new without-skills --no-skills` skips installing skills.
    out.clear();
    err.clear();
    let cmd = cli::parse_args(&["new", "without-skills", "--no-skills"]).unwrap();
    assert_eq!(
        crow_cli::execute(cmd, &crow_home, &workspace, &mut out, &mut err),
        0
    );
    let without_dir = workspace.join("without-skills");
    assert!(!without_dir.join(".agents/skills").exists());
    assert!(!without_dir.join(".claude/skills").exists());
    let out_no = String::from_utf8(out.clone()).unwrap();
    assert!(
        !out_no.contains("crow skills update"),
        "should not mention skills with --no-skills:\n{out_no}"
    );

    // 3. `crow new json-skills --json` returns skillsInstalled in JSON output.
    out.clear();
    err.clear();
    let cmd = cli::parse_args(&["new", "json-skills", "--json"]).unwrap();
    assert_eq!(
        crow_cli::execute(cmd, &crow_home, &workspace, &mut out, &mut err),
        0
    );
    let parsed = json::parse(&String::from_utf8(out).unwrap()).unwrap();
    let installed: Vec<&str> = parsed
        .get("skillsInstalled")
        .and_then(JsonValue::as_array)
        .unwrap()
        .iter()
        .filter_map(JsonValue::as_str)
        .collect();
    assert_eq!(installed, vec!["crow-app", "crow-core"]);

    server.join().unwrap();
    let _ = fs::remove_dir_all(&base);
}

#[test]
fn dev_build_discovers_repo_agents_skills_excluding_internal() {
    let base = temp_dir("dev-discovery");
    let empty_home = base.join("empty-home");
    fs::create_dir_all(&empty_home).unwrap();
    let exe = std::env::current_exe().unwrap();
    let dir = skills::find_bundled_skills_with_exe(&empty_home, Some(&exe))
        .expect("dev test binary inside Crow repo must find .agents/skills");
    let loaded = skills::load_public_skills(&dir).unwrap();
    let names: Vec<&str> = loaded.iter().map(|s| s.name.as_str()).collect();
    assert!(
        names.contains(&"crow-core"),
        "expected crow-core in {names:?}"
    );
    assert!(
        names.contains(&"crow-app"),
        "expected crow-app in {names:?}"
    );
    assert!(
        names.contains(&"crow-data"),
        "expected crow-data in {names:?}"
    );
    assert!(
        names.contains(&"crow-design-systems"),
        "expected crow-design-systems in {names:?}"
    );
    assert!(
        names.contains(&"crow-navigation"),
        "expected crow-navigation in {names:?}"
    );
    assert!(
        names.contains(&"crow-testing"),
        "expected crow-testing in {names:?}"
    );
    assert!(
        !names.contains(&"crow-contributing"),
        "crow-contributing is internal: {names:?}"
    );
    assert_eq!(names.len(), 6);
    let _ = fs::remove_dir_all(&base);
}

#[cfg(unix)]
#[test]
fn package_cli_stamps_skill_versions_and_cli_reads_them() {
    use std::process::Command;

    let repo_root = Path::new(env!("CARGO_MANIFEST_DIR")).parent().unwrap();
    let pkg_script = repo_root.join("scripts/package-cli.sh");
    assert!(pkg_script.is_file(), "missing {}", pkg_script.display());

    let base = temp_dir("pkg-stamp");
    let fake_bin = base.join("crow");
    fs::write(&fake_bin, "#!/bin/sh\necho crow 9.8.7-rc.2\n").unwrap();
    make_executable(&fake_bin);

    let fake_lib = base.join("lib");
    fs::create_dir_all(&fake_lib).unwrap();
    fs::write(fake_lib.join("crow-build-9.8.7-rc.2.jar"), "jar").unwrap();
    fs::write(fake_lib.join("crow-compiler-9.8.7-rc.2.jar"), "jar").unwrap();

    let dist = base.join("dist");
    let status = Command::new("sh")
        .arg(&pkg_script)
        .arg("9.8.7-rc.2")
        .arg("test-arch")
        .arg(&fake_bin)
        .arg(&fake_lib)
        .arg(&dist)
        .status()
        .expect("run package-cli.sh");
    assert!(status.success(), "package-cli.sh failed");

    let unpacked = base.join("unpacked");
    fs::create_dir_all(&unpacked).unwrap();
    let untar = Command::new("tar")
        .args(["-xzf"])
        .arg(dist.join("crow-v9.8.7-rc.2-test-arch.tar.gz"))
        .arg("-C")
        .arg(&unpacked)
        .status()
        .expect("extract archive");
    assert!(untar.success(), "tar extract failed");

    assert!(!unpacked.join("skills/crow-contributing").exists());
    let loaded = skills::load_public_skills(&unpacked.join("skills")).unwrap();
    assert_eq!(loaded.len(), 6);
    for skill in &loaded {
        assert_eq!(
            skill.version, "9.8.7-rc.2",
            "skill {} must be stamped with release version",
            skill.name
        );
    }

    // Sibling <exe>/../skills discovery finds the stamped archive skills.
    let empty_home = base.join("empty-home");
    fs::create_dir_all(&empty_home).unwrap();
    let discovered =
        skills::find_bundled_skills_with_exe(&empty_home, Some(&unpacked.join("bin/crow")))
            .expect("should discover unpacked archive skills");
    assert_eq!(
        fs::canonicalize(&discovered).unwrap(),
        fs::canonicalize(unpacked.join("skills")).unwrap()
    );

    let _ = fs::remove_dir_all(&base);
}

#[cfg(unix)]
#[test]
fn update_handles_symlinked_claude_dir_and_plain_markdown_non_crow_skill() {
    use std::os::unix::fs::symlink;

    let base = temp_dir("symlink-claude");
    let crow_home = base.join("crow-home");
    write_skill(
        &crow_home.join("skills"),
        "crow-core",
        Some("crow"),
        "0.2.0",
        false,
    );

    let project = base.join("project");
    fs::create_dir_all(project.join(".agents/skills")).unwrap();
    fs::create_dir_all(project.join(".claude")).unwrap();
    fs::write(project.join("crow.jsonc"), "{}\n").unwrap();
    symlink("../.agents/skills", project.join(".claude/skills")).unwrap();

    write_skill(
        &project.join(".agents/skills"),
        "crow-core",
        Some("crow"),
        "0.1.0",
        false,
    );
    // A user skill without YAML frontmatter at all must never be touched.
    fs::create_dir_all(project.join(".agents/skills/plain-notes")).unwrap();
    fs::write(
        project.join(".agents/skills/plain-notes/SKILL.md"),
        "# Plain notes\nKeep me.\n",
    )
    .unwrap();

    // Even if a user skill shares a bundled skill's name (e.g. crow-app) without
    // `metadata.framework: crow`, `crow skills update` must never overwrite it.
    write_skill(
        &crow_home.join("skills"),
        "crow-app",
        Some("crow"),
        "0.2.0",
        false,
    );
    write_skill(
        &project.join(".agents/skills"),
        "crow-app",
        Some("third-party"),
        "0.1.0",
        false,
    );
    fs::write(
        project.join(".agents/skills/crow-app/custom.txt"),
        "keep-me",
    )
    .unwrap();

    let mut out = Vec::new();
    let mut err = Vec::new();
    let cmd = cli::parse_args(&["skills", "update"]).unwrap();
    assert_eq!(
        crow_cli::execute(cmd, &crow_home, &project, &mut out, &mut err),
        0
    );
    let txt = String::from_utf8(out).unwrap();
    assert!(txt.contains("crow-core: 0.1.0 -> 0.2.0"), "out:\n{txt}");
    assert!(
        !txt.contains("crow-app"),
        "non-crow skill sharing name must not be updated:\n{txt}"
    );
    assert_eq!(
        fs::read_to_string(project.join(".agents/skills/plain-notes/SKILL.md")).unwrap(),
        "# Plain notes\nKeep me.\n"
    );
    assert_eq!(
        fs::read_to_string(project.join(".agents/skills/crow-app/custom.txt")).unwrap(),
        "keep-me"
    );

    let _ = fs::remove_dir_all(&base);
}
