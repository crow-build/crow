//! Single declarative `CommandSpec` table driving argument parsing, `--help` rendering,
//! did-you-mean suggestions, and future shell completions (`docs/proposal/CLI.md` Principle 4).

use crate::cli::CROW_VERSION;
use crate::style::Style;
use crate::term::TermProfile;

/// Logical grouping used in root `crow --help`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CommandGroup {
    CreateAndDevelop,
    BuildAndTest,
    InspectAndEditor,
    Environment,
}

impl CommandGroup {
    pub const ALL: [CommandGroup; 4] = [
        CommandGroup::CreateAndDevelop,
        CommandGroup::BuildAndTest,
        CommandGroup::InspectAndEditor,
        CommandGroup::Environment,
    ];

    pub const fn title(self) -> &'static str {
        match self {
            CommandGroup::CreateAndDevelop => "Create & develop",
            CommandGroup::BuildAndTest => "Build & test",
            CommandGroup::InspectAndEditor => "Inspect & editor",
            CommandGroup::Environment => "Environment",
        }
    }
}

/// Kind of a CLI flag (boolean switch or value-taking option with optional enum choices).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FlagKind {
    Bool,
    Value {
        placeholder: &'static str,
        choices: &'static [&'static str],
    },
}

/// Declarative specification of a single CLI flag.
#[derive(Debug, Clone, Copy)]
pub struct FlagSpec {
    pub long: &'static str,
    pub short: Option<char>,
    pub kind: FlagKind,
    pub summary: &'static str,
    pub default: Option<&'static str>,
}

impl FlagSpec {
    pub const fn bool_flag(long: &'static str, short: Option<char>, summary: &'static str) -> Self {
        Self {
            long,
            short,
            kind: FlagKind::Bool,
            summary,
            default: None,
        }
    }

    pub const fn value_flag(
        long: &'static str,
        short: Option<char>,
        placeholder: &'static str,
        choices: &'static [&'static str],
        default: Option<&'static str>,
        summary: &'static str,
    ) -> Self {
        Self {
            long,
            short,
            kind: FlagKind::Value {
                placeholder,
                choices,
            },
            summary,
            default,
        }
    }

    /// Formats the left-hand option signature for `--help` (e.g. `-s, --device <serial>`).
    pub fn display_signature(&self) -> String {
        let mut sig = String::new();
        if let Some(ch) = self.short {
            sig.push('-');
            sig.push(ch);
            sig.push_str(", ");
        }
        sig.push_str("--");
        sig.push_str(self.long);
        if let FlagKind::Value { placeholder, .. } = self.kind {
            sig.push(' ');
            sig.push_str(placeholder);
        }
        sig
    }
}

/// Declarative specification of a positional argument.
#[derive(Debug, Clone, Copy)]
pub struct ArgSpec {
    pub name: &'static str,
    pub required: bool,
    pub multiple: bool,
    pub summary: &'static str,
}

/// Declarative specification of a subcommand (e.g. `crow daemon status`, `crow skills add`).
#[derive(Debug, Clone, Copy)]
pub struct SubcommandSpec {
    pub name: &'static str,
    pub aliases: &'static [&'static str],
    pub usage_args: &'static str,
    pub summary: &'static str,
    pub args: &'static [ArgSpec],
    pub flags: &'static [FlagSpec],
}

/// Declarative specification of a top-level `crow` command.
#[derive(Debug, Clone, Copy)]
pub struct CommandSpec {
    pub name: &'static str,
    pub group: CommandGroup,
    pub usage_args: &'static str,
    pub summary: &'static str,
    pub about: &'static str,
    pub accepts_json: bool,
    pub case_insensitive_subcommand: bool,
    pub subcommands: &'static [SubcommandSpec],
    pub args: &'static [ArgSpec],
    pub flags: &'static [FlagSpec],
    pub notes: &'static str,
    pub examples: &'static [&'static str],
}

/// Global flags accepted before or after any command (except `--json` on `mcp`/`lsp`).
pub const GLOBAL_FLAGS: &[FlagSpec] = &[
    FlagSpec::bool_flag("json", None, "Emit structured JSON on stdout"),
    FlagSpec::bool_flag("quiet", Some('q'), "Print only the final result and errors"),
    FlagSpec::bool_flag("verbose", Some('v'), "Show sub-steps and daemon log lines"),
    FlagSpec::bool_flag("no-color", None, "Disable colored output for this run"),
    FlagSpec::value_flag(
        "project",
        Some('C'),
        "<dir>",
        &[],
        None,
        "Project directory (default: current directory)",
    ),
    FlagSpec::bool_flag("yes", Some('y'), "Accept defaults without prompting"),
];

const HELP_FLAG_DISPLAY: FlagSpec =
    FlagSpec::bool_flag("help", Some('h'), "Print help for a command");
const VERSION_FLAG_DISPLAY: FlagSpec =
    FlagSpec::bool_flag("version", Some('V'), "Print the Crow CLI version");

const DESIGN_SYSTEM_CHOICES: &[&str] = &["none", "material3", "lens"];

const NEW_ARGS: &[ArgSpec] = &[ArgSpec {
    name: "name",
    required: false,
    multiple: false,
    summary: "Project name (letters, digits, '-' or '_'; prompted interactively if omitted)",
}];

const NEW_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "design-system",
        None,
        "none|material3|lens",
        DESIGN_SYSTEM_CHOICES,
        Some("none"),
        "Design system (default: none, core components only)",
    ),
    FlagSpec::value_flag(
        "package",
        None,
        "<pkg>",
        &[],
        None,
        "Explicit Kotlin/Android package name",
    ),
    FlagSpec::bool_flag("routes", None, "Include file-based routing (crow-router)"),
    FlagSpec::bool_flag("no-routes", None, "Exclude file-based routing (default)"),
    FlagSpec::bool_flag(
        "inject",
        None,
        "Include compile-time dependency injection (crow-inject)",
    ),
    FlagSpec::bool_flag(
        "no-inject",
        None,
        "Exclude dependency injection (default)",
    ),
    FlagSpec::bool_flag(
        "skills",
        None,
        "Install Crow Agent Skills into the new project (default)",
    ),
    FlagSpec::bool_flag(
        "no-skills",
        None,
        "Skip installing Crow Agent Skills into the new project",
    ),
    FlagSpec::bool_flag("toml", None, "Generate crow.toml instead of crow.jsonc"),
    FlagSpec::bool_flag(
        "gradle",
        None,
        "Generate Gradle build files (build.gradle.kts, settings.gradle.kts, gradle.properties)",
    ),
    FlagSpec::value_flag(
        "dir",
        None,
        "<path>",
        &[],
        None,
        "Parent directory for the generated project",
    ),
];

const DEV_FLAGS: &[FlagSpec] = &[
    FlagSpec::bool_flag(
        "headless",
        None,
        "Run in a headless Android 15 session (no phone or emulator required)",
    ),
    FlagSpec::value_flag(
        "device",
        Some('s'),
        "<serial|profile>",
        &[],
        None,
        "Target ADB device serial, or headless device profile (phone, tablet, foldable, small)",
    ),
    FlagSpec::value_flag(
        "size",
        None,
        "<WxH>",
        &[],
        None,
        "Headless viewport size in dp, e.g. 411x914",
    ),
    FlagSpec::value_flag(
        "density",
        None,
        "<float>",
        &[],
        None,
        "Headless display density multiplier (default: 1.5)",
    ),
    FlagSpec::bool_flag("dark", None, "Start headless session in dark theme"),
    FlagSpec::bool_flag(
        "detach",
        None,
        "Start headless session in the daemon and return immediately",
    ),
    FlagSpec::value_flag(
        "port",
        None,
        "<port>",
        &[],
        Some("19876"),
        "Loopback TCP port (default: 19876)",
    ),
    FlagSpec::value_flag(
        "flavor",
        None,
        "<name>",
        &[],
        None,
        "Product flavor defined under 'flavors' in crow.jsonc",
    ),
    FlagSpec::value_flag(
        "version-code",
        None,
        "<int>",
        &[],
        None,
        "Override android.versionCode for this run",
    ),
    FlagSpec::value_flag(
        "version-name",
        None,
        "<str>",
        &[],
        None,
        "Override android.versionName for this run",
    ),
];

const RUN_FLAGS: &[FlagSpec] = &[
    FlagSpec::bool_flag("release", None, "Run a release build"),
    FlagSpec::value_flag(
        "device",
        Some('s'),
        "<serial>",
        &[],
        None,
        "Target ADB device serial",
    ),
    FlagSpec::value_flag(
        "flavor",
        None,
        "<name>",
        &[],
        None,
        "Product flavor defined under 'flavors' in crow.jsonc",
    ),
    FlagSpec::value_flag(
        "version-code",
        None,
        "<int>",
        &[],
        None,
        "Override android.versionCode for this run",
    ),
    FlagSpec::value_flag(
        "version-name",
        None,
        "<str>",
        &[],
        None,
        "Override android.versionName for this run",
    ),
];

const DOCTOR_FLAGS: &[FlagSpec] = &[FlagSpec::bool_flag(
    "fix",
    None,
    "Download and install missing JDK / Android SDK tools automatically (same as 'crow setup')",
)];

const SETUP_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "sdk-dir",
        None,
        "<dir>",
        &[],
        None,
        "Android SDK directory (default: ~/Library/Android/sdk on macOS, ~/Android/Sdk on Linux)",
    ),
    FlagSpec::value_flag(
        "api",
        None,
        "<level>",
        &[],
        None,
        "Android API level to install (default: project compileSdk or 36)",
    ),
    FlagSpec::bool_flag(
        "headless",
        None,
        "Cloud/VM headless setup: skip emulator, keep platform-tools, pre-fetch Robolectric/R8/bundletool and warm scaffold caches",
    ),
    FlagSpec::bool_flag(
        "emulator",
        None,
        "Also install and create a default Android emulator AVD via Google's android CLI",
    ),
    FlagSpec::bool_flag(
        "no-emulator",
        None,
        "Skip suggesting Android emulator setup",
    ),
    FlagSpec::bool_flag(
        "no-path",
        None,
        "Do not modify shell profile files (PATH / ANDROID_HOME)",
    ),
];

const UPGRADE_ARGS: &[ArgSpec] = &[ArgSpec {
    name: "version",
    required: false,
    multiple: false,
    summary: "A release to install, e.g. 0.2.0 or 0.2.0-rc.1 (default: the latest stable), or `project` to move this project to this crow's version",
}];

const COMPLETIONS_ARGS: &[ArgSpec] = &[ArgSpec {
    name: "shell",
    required: true,
    multiple: false,
    summary: "bash, zsh, or fish",
}];

const ADD_ARGS: &[ArgSpec] = &[ArgSpec {
    name: "coord",
    required: true,
    multiple: false,
    summary: "Maven coordinate (group:artifact[:version]) or crow-* shorthand",
}];

const ADD_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "version",
        None,
        "<ver>",
        &[],
        None,
        "Explicit version or 'bom'",
    ),
    FlagSpec::bool_flag("test", None, "Add to testDependencies"),
];

const BUILD_FLAGS: &[FlagSpec] = &[
    FlagSpec::bool_flag("release", None, "Build a release APK/AAB (R8 minification enabled by default)"),
    FlagSpec::bool_flag("minify", None, "Enable R8 shrinking (default on with --release)"),
    FlagSpec::bool_flag("no-minify", None, "Disable R8 shrinking on a release build"),
    FlagSpec::bool_flag("bundle", None, "Package a signed Android App Bundle (.aab) via pinned bundletool"),
    FlagSpec::bool_flag("apks", None, "Also generate a universal sideloadable .apks archive from the .aab"),
    FlagSpec::bool_flag(
        "locked",
        None,
        "Require crow.lock to match the manifest without network updates",
    ),
    FlagSpec::value_flag(
        "flavor",
        None,
        "<name>",
        &[],
        None,
        "Product flavor defined under 'flavors' in crow.jsonc",
    ),
    FlagSpec::value_flag(
        "version-code",
        None,
        "<int>",
        &[],
        None,
        "Override android.versionCode for this build",
    ),
    FlagSpec::value_flag(
        "version-name",
        None,
        "<str>",
        &[],
        None,
        "Override android.versionName for this build",
    ),
    FlagSpec::value_flag(
        "out",
        Some('o'),
        "<path>",
        &[],
        None,
        "Copy the built APK to this file path",
    ),
];

const TEST_ARGS: &[ArgSpec] = &[ArgSpec {
    name: "filter",
    required: false,
    multiple: false,
    summary: "Case-insensitive test class or method filter",
}];

const TEST_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "filter",
        Some('f'),
        "<q>",
        &[],
        None,
        "Case-insensitive test class or method filter",
    ),
    FlagSpec::bool_flag(
        "locked",
        None,
        "Require crow.lock to match the manifest without network updates",
    ),
];

const PREVIEW_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "out",
        Some('o'),
        "<dir>",
        &[],
        None,
        "Output directory for rendered PNGs and previews.json (required)",
    ),
    FlagSpec::value_flag(
        "filter",
        Some('f'),
        "<pattern>",
        &[],
        None,
        "Case-insensitive class, function, or preview name filter",
    ),
    FlagSpec::value_flag(
        "density",
        None,
        "<float>",
        &[],
        Some("2.625"),
        "Display density in px/dp (default: 2.625)",
    ),
    FlagSpec::bool_flag(
        "dump",
        None,
        "Also write <slug>.tree.txt layout/semantics dumps next to each PNG",
    ),
    FlagSpec::bool_flag(
        "locked",
        None,
        "Require crow.lock and cached headless runtime without network updates",
    ),
];

const FORMAT_ARGS: &[ArgSpec] = &[ArgSpec {
    name: "paths",
    required: false,
    multiple: true,
    summary: "Kotlin files or directories to format (default: project sources)",
}];

const FORMAT_FLAGS: &[FlagSpec] = &[FlagSpec::bool_flag(
    "check",
    None,
    "Check formatting without modifying files (exits 1 if changes needed)",
)];

const LINT_FLAGS: &[FlagSpec] = &[
    FlagSpec::bool_flag(
        "strict",
        None,
        "Treat warnings (CL1004, CR3001-CR3005, and compiler warnings) as errors",
    ),
    FlagSpec::value_flag(
        "max-lines",
        None,
        "<n>",
        &[],
        None,
        "Line-count threshold for CL1004 file-size warning (default: 600)",
    ),
    FlagSpec::value_flag(
        "flavor",
        None,
        "<name>",
        &[],
        None,
        "Product flavor defined under 'flavors' in crow.jsonc",
    ),
];

const SCHEMA_FLAGS: &[FlagSpec] = &[FlagSpec::value_flag(
    "out",
    Some('o'),
    "<path>",
    &[],
    None,
    "Write crow.jsonc JSON Schema (Draft 2020-12) to file",
)];

const INSPECT_SUBCOMMANDS: &[SubcommandSpec] = &[
    SubcommandSpec {
        name: "snapshot",
        aliases: &[],
        usage_args: "",
        summary: "Capture the live semantic AgentBridge snapshot or query",
        args: &[],
        flags: &[],
    },
    SubcommandSpec {
        name: "tree",
        aliases: &[],
        usage_args: "",
        summary: "Dump the live UI node hierarchy",
        args: &[],
        flags: &[],
    },
    SubcommandSpec {
        name: "signals",
        aliases: &["graph"],
        usage_args: "",
        summary: "Inspect the live reactive signal graph",
        args: &[],
        flags: &[],
    },
    SubcommandSpec {
        name: "screenshot",
        aliases: &["png"],
        usage_args: "",
        summary: "Capture a secret-masked PNG or WebP screenshot (optionally cropped to --node)",
        args: &[],
        flags: &[],
    },
    SubcommandSpec {
        name: "trace",
        aliases: &[],
        usage_args: "",
        summary: "Capture a reactive performance trace",
        args: &[],
        flags: &[],
    },
    SubcommandSpec {
        name: "hit-test",
        aliases: &["hittest"],
        usage_args: "",
        summary: "Find UI nodes at screen coordinates (--x, --y)",
        args: &[],
        flags: &[],
    },
];

const INSPECT_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "target",
        None,
        "<headless|device|serial>",
        &[],
        None,
        "Runtime target: headless, device, or adb serial (auto-selects active headless session)",
    ),
    FlagSpec::value_flag(
        "text",
        None,
        "<q>",
        &[],
        None,
        "Semantic snapshot text query",
    ),
    FlagSpec::value_flag(
        "kind",
        None,
        "<kind>",
        &[],
        None,
        "Semantic snapshot component kind filter (e.g. button, textField)",
    ),
    FlagSpec::value_flag(
        "within",
        None,
        "<scope>",
        &[],
        None,
        "Semantic snapshot enclosing container ref or label",
    ),
    FlagSpec::value_flag(
        "from",
        None,
        "<n>",
        &[],
        None,
        "Zero-based pagination offset for semantic snapshot",
    ),
    FlagSpec::bool_flag(
        "raw",
        None,
        "Return low-level LNode tree instead of semantic snapshot",
    ),
    FlagSpec::value_flag(
        "node",
        None,
        "<ref|label>",
        &[],
        None,
        "Crop screenshot to a semantic node ref or label",
    ),
    FlagSpec::value_flag(
        "format",
        None,
        "<png|webp>",
        &[],
        None,
        "Screenshot image format (png or webp)",
    ),
    FlagSpec::value_flag(
        "quality",
        None,
        "<1..100>",
        &[],
        None,
        "WebP quality (default: 85)",
    ),
    FlagSpec::value_flag(
        "host",
        None,
        "<host>",
        &[],
        Some("127.0.0.1"),
        "Target loopback host (default: 127.0.0.1)",
    ),
    FlagSpec::value_flag(
        "port",
        None,
        "<port>",
        &[],
        Some("19876"),
        "Target port (default: 19876)",
    ),
    FlagSpec::value_flag(
        "filter",
        None,
        "<q>",
        &[],
        None,
        "Case-insensitive node or signal filter",
    ),
    FlagSpec::value_flag(
        "out",
        Some('o'),
        "<path>",
        &[],
        None,
        "Output file path (screenshot PNG/WebP or trace JSON)",
    ),
    FlagSpec::value_flag(
        "duration",
        None,
        "<ms>",
        &[],
        Some("0"),
        "Trace capture window in milliseconds (default: 0)",
    ),
    FlagSpec::value_flag("x", None, "<px>", &[], None, "X coordinate for hit-test"),
    FlagSpec::value_flag("y", None, "<px>", &[], None, "Y coordinate for hit-test"),
];

const ACT_TAP_ARGS: &[ArgSpec] = &[ArgSpec {
    name: "target",
    required: true,
    multiple: false,
    summary: "Semantic ref or visible label to tap",
}];

const ACT_TYPE_ARGS: &[ArgSpec] = &[
    ArgSpec {
        name: "target",
        required: true,
        multiple: false,
        summary: "Semantic ref or label of text field",
    },
    ArgSpec {
        name: "value",
        required: true,
        multiple: false,
        summary: "Text to enter",
    },
];

const ACT_SCROLL_ARGS: &[ArgSpec] = &[ArgSpec {
    name: "target",
    required: false,
    multiple: false,
    summary: "Optional semantic ref or label of scrollable container",
}];

const ACT_SUBCOMMANDS: &[SubcommandSpec] = &[
    SubcommandSpec {
        name: "tap",
        aliases: &["press"],
        usage_args: "<target>",
        summary: "Press a button or semantic component",
        args: ACT_TAP_ARGS,
        flags: &[],
    },
    SubcommandSpec {
        name: "type",
        aliases: &["set-text"],
        usage_args: "<target> <value>",
        summary: "Enter text into a text field",
        args: ACT_TYPE_ARGS,
        flags: &[],
    },
    SubcommandSpec {
        name: "scroll",
        aliases: &[],
        usage_args: "[target]",
        summary: "Scroll a container (--direction up|down|left|right)",
        args: ACT_SCROLL_ARGS,
        flags: &[],
    },
    SubcommandSpec {
        name: "back",
        aliases: &[],
        usage_args: "",
        summary: "Navigate back",
        args: &[],
        flags: &[],
    },
    SubcommandSpec {
        name: "wait",
        aliases: &["wait-for"],
        usage_args: "",
        summary: "Wait until --text or --kind appears (or disappears with --absent)",
        args: &[],
        flags: &[],
    },
];

const ACT_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "target",
        None,
        "<headless|device|serial>",
        &[],
        None,
        "Runtime target: headless, device, or adb serial",
    ),
    FlagSpec::value_flag(
        "steps",
        None,
        "<json>",
        &[],
        None,
        "Raw JSON array of semantic AgentBridge steps",
    ),
    FlagSpec::value_flag(
        "direction",
        None,
        "<up|down|left|right>",
        &[],
        Some("down"),
        "Scroll direction for 'crow act scroll' (default: down)",
    ),
    FlagSpec::value_flag("text", None, "<q>", &[], None, "Text to wait for in 'crow act wait'"),
    FlagSpec::value_flag("kind", None, "<kind>", &[], None, "Component kind to wait for in 'crow act wait'"),
    FlagSpec::bool_flag("absent", None, "Wait until the matching text/kind disappears"),
    FlagSpec::value_flag("host", None, "<host>", &[], Some("127.0.0.1"), "Target loopback host"),
    FlagSpec::value_flag("port", None, "<port>", &[], Some("19876"), "Target port"),
];

const KEYS_SUBCOMMANDS: &[SubcommandSpec] = &[
    SubcommandSpec {
        name: "new",
        aliases: &[],
        usage_args: "",
        summary: "Generate a new RSA 2048 Google Play upload keystore",
        args: &[],
        flags: &[],
    },
    SubcommandSpec {
        name: "export-cert",
        aliases: &["cert"],
        usage_args: "",
        summary: "Export the PEM upload certificate for Google Play App Signing",
        args: &[],
        flags: &[],
    },
];

const KEYS_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag("alias", None, "<name>", &[], Some("upload"), "Key alias (default: upload)"),
    FlagSpec::value_flag("dname", None, "<dn>", &[], None, "Certificate distinguished name"),
    FlagSpec::value_flag("flavor", None, "<name>", &[], None, "Product flavor for export-cert"),
    FlagSpec::value_flag("out", Some('o'), "<path>", &[], None, "Output keystore or PEM file path"),
    FlagSpec::bool_flag("overwrite", None, "Overwrite an existing keystore file"),
];

const PUBLISH_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "track",
        None,
        "<internal|alpha|beta|production|custom>",
        &[],
        Some("internal"),
        "Google Play track (aliases: closed -> alpha, open -> beta; default: internal)",
    ),
    FlagSpec::bool_flag("draft", None, "Create a draft release (required on draft Play Console apps)"),
    FlagSpec::value_flag("rollout", None, "<0..1>", &[], None, "Staged rollout fraction (e.g. 0.1)"),
    FlagSpec::value_flag(
        "notes",
        None,
        "<lang=text>",
        &[],
        None,
        "Release notes entry in '<bcp47>=<text>' format (<= 500 chars)",
    ),
    FlagSpec::bool_flag(
        "changes-not-sent-for-review",
        None,
        "Commit edit without sending changes for Play review",
    ),
    FlagSpec::bool_flag(
        "confirm-production",
        None,
        "Required confirmation flag when publishing to the 'production' track",
    ),
    FlagSpec::bool_flag("dry-run", None, "Validate with Play edits.validate and delete the edit without committing"),
    FlagSpec::bool_flag("no-minify", None, "Disable R8 shrinking on the published bundle"),
    FlagSpec::value_flag("flavor", None, "<name>", &[], None, "Product flavor to publish"),
    FlagSpec::value_flag(
        "version-code",
        None,
        "<int|auto>",
        &[],
        None,
        "Explicit integer versionCode or 'auto' (highest on Play + 1)",
    ),
    FlagSpec::value_flag("version-name", None, "<str>", &[], None, "Override android.versionName"),
    FlagSpec::value_flag("aab", None, "<path>", &[], None, "Upload an existing signed .aab instead of rebuilding"),
];

const MCP_FLAGS: &[FlagSpec] = &[
    FlagSpec::value_flag(
        "host",
        None,
        "<host>",
        &[],
        Some("127.0.0.1"),
        "Default dev agent loopback host (default: 127.0.0.1)",
    ),
    FlagSpec::value_flag(
        "port",
        None,
        "<port>",
        &[],
        Some("19876"),
        "Default dev agent port (default: 19876)",
    ),
    FlagSpec::bool_flag(
        "standalone",
        None,
        "Run in a dedicated JVM instead of routing through the shared crow-daemon",
    ),
];

const LSP_FLAGS: &[FlagSpec] = &[FlagSpec::bool_flag(
    "standalone",
    None,
    "Run in a dedicated JVM instead of routing through the shared crow-daemon",
)];

const SKILLS_ADD_ARGS: &[ArgSpec] = &[ArgSpec {
    name: "name",
    required: false,
    multiple: true,
    summary: "Skill names to install (default: all bundled Crow skills)",
}];

const SKILLS_SUBCOMMANDS: &[SubcommandSpec] = &[
    SubcommandSpec {
        name: "list",
        aliases: &[],
        usage_args: "",
        summary: "List bundled skills and installed versions in the project",
        args: &[],
        flags: &[],
    },
    SubcommandSpec {
        name: "add",
        aliases: &[],
        usage_args: "[name...]",
        summary: "Install named skills (default: all) into .agents/skills/ and .claude/skills/",
        args: SKILLS_ADD_ARGS,
        flags: &[],
    },
    SubcommandSpec {
        name: "update",
        aliases: &[],
        usage_args: "",
        summary: "Update installed Crow skills (metadata.framework: crow) to the bundled version",
        args: &[],
        flags: &[],
    },
];

const DAEMON_LOGS_FLAGS: &[FlagSpec] = &[FlagSpec::value_flag(
    "lines",
    Some('n'),
    "<n>",
    &[],
    Some("50"),
    "Number of trailing log lines to show (default: 50)",
)];

const DAEMON_SESSIONS_FLAGS: &[FlagSpec] = &[
    FlagSpec::bool_flag("stop", None, "Stop active dev watcher session(s)"),
    FlagSpec::value_flag(
        "port",
        None,
        "<port>",
        &[],
        None,
        "Specific dev session port to stop (with --stop)",
    ),
];

const DAEMON_SUBCOMMANDS: &[SubcommandSpec] = &[
    SubcommandSpec {
        name: "status",
        aliases: &[],
        usage_args: "",
        summary: "Check daemon liveness and ping (exits 3 when stopped)",
        args: &[],
        flags: &[],
    },
    SubcommandSpec {
        name: "start",
        aliases: &[],
        usage_args: "",
        summary: "Start the background build daemon if not running",
        args: &[],
        flags: &[],
    },
    SubcommandSpec {
        name: "stop",
        aliases: &[],
        usage_args: "",
        summary: "Stop the running build daemon cleanly",
        args: &[],
        flags: &[],
    },
    SubcommandSpec {
        name: "restart",
        aliases: &[],
        usage_args: "",
        summary: "Stop and restart the build daemon",
        args: &[],
        flags: &[],
    },
    SubcommandSpec {
        name: "sessions",
        aliases: &[],
        usage_args: "[--stop [--port <port>]]",
        summary: "List or stop active 'crow dev' watcher sessions",
        args: &[],
        flags: DAEMON_SESSIONS_FLAGS,
    },
    SubcommandSpec {
        name: "logs",
        aliases: &[],
        usage_args: "[--lines <n>]",
        summary: "Show trailing lines of the daemon log (filtered to -C or current project)",
        args: &[],
        flags: DAEMON_LOGS_FLAGS,
    },
];

const HELP_ARGS: &[ArgSpec] = &[ArgSpec {
    name: "command",
    required: false,
    multiple: false,
    summary: "Command to show help for",
}];

/// Authoritative declarative table of every `crow` command.
pub const COMMANDS: &[CommandSpec] = &[
    CommandSpec {
        name: "new",
        group: CommandGroup::CreateAndDevelop,
        usage_args: "[name]",
        summary: "Create a new Crow Android app",
        about: "Creates a new Crow Android project with crow.jsonc (or crow.toml with --toml), a starter screen, unit and headless UI tests, and Crow Agent Skills. Pass --gradle to also generate Gradle files driven by crow.jsonc. Prompts interactively for omitted choices when run in a terminal.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: NEW_ARGS,
        flags: NEW_FLAGS,
        notes: "",
        examples: &[
            "crow new",
            "crow new coffee-journal --yes",
            "crow new coffee-journal --design-system lens --routes --inject --gradle",
        ],
    },
    CommandSpec {
        name: "dev",
        group: CommandGroup::CreateAndDevelop,
        usage_args: "",
        summary: "Run on a device and hot-reload on save",
        about: "Builds the app, installs and launches it on a connected Android device, then hot-reloads every Kotlin file you save. Runs until Ctrl-C.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: &[],
        flags: DEV_FLAGS,
        notes: "",
        examples: &["crow dev", "crow dev -s emulator-5554"],
    },
    CommandSpec {
        name: "run",
        group: CommandGroup::CreateAndDevelop,
        usage_args: "",
        summary: "Build, install, and launch on a device",
        about: "Builds the Android APK, installs it via adb, and launches the app's main activity.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: &[],
        flags: RUN_FLAGS,
        notes: "",
        examples: &["crow run", "crow run --release -s emulator-5554"],
    },
    CommandSpec {
        name: "add",
        group: CommandGroup::CreateAndDevelop,
        usage_args: "<coord>",
        summary: "Add a dependency to crow.jsonc",
        about: "Adds a Maven dependency or Crow shorthand (e.g. crow-query) to the project manifest.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: ADD_ARGS,
        flags: ADD_FLAGS,
        notes: "",
        examples: &[
            "crow add build.crow:crow-query",
            "crow add build.crow:crow-ui-test --test",
        ],
    },
    CommandSpec {
        name: "build",
        group: CommandGroup::BuildAndTest,
        usage_args: "",
        summary: "Build an Android APK or App Bundle (.aab)",
        about: "Compiles Kotlin sources, resources, and DEX bytecode into a signed Android APK or Google Play App Bundle (.aab) without Gradle.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: &[],
        flags: BUILD_FLAGS,
        notes: "",
        examples: &[
            "crow build",
            "crow build --release -o app.apk",
            "crow build --release --bundle -o app.aab",
            "crow build --release --bundle --apks",
        ],
    },
    CommandSpec {
        name: "keys",
        group: CommandGroup::BuildAndTest,
        usage_args: "<new|export-cert>",
        summary: "Generate and inspect Google Play upload keystores",
        about: "Creates RSA 2048 Play upload keystores with strict 0600 permissions and exports PEM certificates for Play App Signing.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: KEYS_SUBCOMMANDS,
        args: &[],
        flags: KEYS_FLAGS,
        notes: "",
        examples: &[
            "crow keys new",
            "crow keys export-cert -o upload_cert.pem",
        ],
    },
    CommandSpec {
        name: "publish",
        group: CommandGroup::BuildAndTest,
        usage_args: "",
        summary: "Build, preflight, and publish an App Bundle to Google Play",
        about: "Builds a signed release .aab, runs offline Play-readiness preflight checks, and publishes via the Google Play Android Publisher API v3.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: &[],
        flags: PUBLISH_FLAGS,
        notes: "",
        examples: &[
            "crow publish --track internal --dry-run",
            "crow publish --track internal --version-code auto --draft",
            "crow publish --track production --rollout 0.1 --confirm-production",
        ],
    },
    CommandSpec {
        name: "test",
        group: CommandGroup::BuildAndTest,
        usage_args: "[filter]",
        summary: "Run JVM and headless UI tests",
        about: "Compiles and executes the project's @Test suites (plain JVM and Robolectric crow-ui-test headless UI tests) directly without Gradle.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: TEST_ARGS,
        flags: TEST_FLAGS,
        notes: "",
        examples: &["crow test", "crow test Counter", "crow test --json"],
    },
    CommandSpec {
        name: "preview",
        group: CommandGroup::BuildAndTest,
        usage_args: "--out <dir>",
        summary: "Render @Preview functions to PNGs headlessly",
        about: "Compiles main sources, scans @Preview and @PreviewGraph declarations, and renders every matched preview to deterministic PNG files and previews.json using Crow's headless Android renderer without Gradle or an emulator.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: &[],
        flags: PREVIEW_FLAGS,
        notes: "",
        examples: &[
            "crow preview --out build/previews",
            "crow preview --out build/previews --filter Dark --dump",
            "crow preview --out build/previews --json",
        ],
    },
    CommandSpec {
        name: "format",
        group: CommandGroup::BuildAndTest,
        usage_args: "[paths...]",
        summary: "Format Kotlin sources (ktfmt)",
        about: "Formats Kotlin sources with ktfmt (kotlinlang style). With no paths, formats the project's Kotlin sources.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: FORMAT_ARGS,
        flags: FORMAT_FLAGS,
        notes: "",
        examples: &["crow format", "crow format --check src/main/kotlin"],
    },
    CommandSpec {
        name: "lint",
        group: CommandGroup::BuildAndTest,
        usage_args: "",
        summary: "Run Crow architecture, size, and K2 correctness lint checks",
        about: "Runs CrowLinter architecture/size checks (CL1001-CL1004) and K2 compiler correctness warnings (CR3001-CR3005).",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: &[],
        flags: LINT_FLAGS,
        notes: "",
        examples: &["crow lint", "crow lint --strict", "crow lint --json"],
    },
    CommandSpec {
        name: "schema",
        group: CommandGroup::BuildAndTest,
        usage_args: "",
        summary: "Export the crow.jsonc JSON Schema",
        about: "Prints or writes the authoritative JSON Schema (Draft 2020-12) for crow.jsonc.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: &[],
        flags: SCHEMA_FLAGS,
        notes: "",
        examples: &["crow schema -o crow.schema.json"],
    },
    CommandSpec {
        name: "inspect",
        group: CommandGroup::InspectAndEditor,
        usage_args: "<snapshot|tree|signals|screenshot|trace|hit-test>",
        summary: "Inspect a live app's semantics, UI, signals, or screenshots",
        about: "Queries a running Crow app (headless session or Android device) for semantic snapshots, UI hierarchies, signal graphs, screenshots, traces, or hit-test results.",
        accepts_json: true,
        case_insensitive_subcommand: true,
        subcommands: INSPECT_SUBCOMMANDS,
        args: &[],
        flags: INSPECT_FLAGS,
        notes: "",
        examples: &[
            "crow inspect snapshot --target headless",
            "crow inspect screenshot -o screen.png --node Increment",
            "crow inspect tree",
            "crow inspect hit-test --x 120 --y 340",
        ],
    },
    CommandSpec {
        name: "act",
        group: CommandGroup::InspectAndEditor,
        usage_args: "<tap|type|scroll|back|wait> | --steps <json>",
        summary: "Drive a live app via semantic AgentBridge actions",
        about: "Executes semantic AgentBridge steps (tap, type, scroll, back, wait, or raw --steps JSON) against a headless session or connected Android device.",
        accepts_json: true,
        case_insensitive_subcommand: true,
        subcommands: ACT_SUBCOMMANDS,
        args: &[],
        flags: ACT_FLAGS,
        notes: "",
        examples: &[
            "crow act tap Increment --target headless",
            "crow act type Email alice@example.com",
            "crow act wait --text Saved",
            "crow act --steps '[{\"action\":\"press\",\"target\":\"Increment\"}]'",
        ],
    },
    CommandSpec {
        name: "mcp",
        group: CommandGroup::InspectAndEditor,
        usage_args: "",
        summary: "Start the stdio MCP server for AI agents",
        about: "Starts Crow's Model Context Protocol (MCP) stdio JSON-RPC server for AI coding agents via the shared crow-daemon (pass --standalone for a dedicated JVM). Exposes crow_build, crow_test, crow_preview, crow_diagnostics, crow_hot_reload, crow_snapshot, crow_act, crow_inspect_signals, crow_trace, and crow_screenshot.",
        accepts_json: false,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: &[],
        flags: MCP_FLAGS,
        notes: "\
Client configuration (Claude Code / Cursor / VS Code):
  {
    \"mcpServers\": {
      \"crow\": { \"command\": \"crow\", \"args\": [\"mcp\"] }
    }
  }",
        examples: &["crow mcp", "crow mcp -C /path/to/app", "crow mcp --standalone"],
    },
    CommandSpec {
        name: "lsp",
        group: CommandGroup::InspectAndEditor,
        usage_args: "",
        summary: "Start the stdio Language Server for editors",
        about: "Starts Crow's Language Server Protocol (LSP) stdio server for editors and IDEs via the shared crow-daemon (pass --standalone for a dedicated JVM): real-time K2 and CR1001–CR2007 diagnostics, quick-fixes, hover, completion, and definition.",
        accepts_json: false,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: &[],
        flags: LSP_FLAGS,
        notes: "\
Editor configuration (VS Code / Neovim / Zed):
  command:   crow lsp
  filetypes: kotlin (*.kt)",
        examples: &["crow lsp", "crow lsp -C /path/to/app", "crow lsp --standalone"],
    },
    CommandSpec {
        name: "skills",
        group: CommandGroup::InspectAndEditor,
        usage_args: "<list|add|update>",
        summary: "List, install, or update Crow Agent Skills",
        about: "Manages bundled Crow Agent Skills in a project (.agents/skills/ and .claude/skills/).",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: SKILLS_SUBCOMMANDS,
        args: &[],
        flags: &[],
        notes: "\
'update' replaces each Crow skill folder in full so removed files are cleaned up;
files you edited inside a Crow skill are replaced (use git to review or keep edits).
Non-Crow skills are never touched.",
        examples: &["crow skills list", "crow skills add crow-core", "crow skills update"],
    },
    CommandSpec {
        name: "doctor",
        group: CommandGroup::Environment,
        usage_args: "[--fix]",
        summary: "Check Java, the Android SDK, devices, and the daemon",
        about: "Checks Java 17+, the Android SDK and build tools, the project's android.jar, adb and connected devices, and the build daemon. Pass --fix (or run 'crow setup') to download and install anything missing automatically.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: &[],
        flags: DOCTOR_FLAGS,
        notes: "",
        examples: &["crow doctor", "crow doctor --fix", "crow doctor --json"],
    },
    CommandSpec {
        name: "setup",
        group: CommandGroup::Environment,
        usage_args: "",
        summary: "Install missing JDK, Android SDK, emulator, and PATH entries",
        about: "Guided environment installer: adds Crow and Android tools to your shell PATH, installs Eclipse Temurin JDK 21 into $CROW_HOME/jdk if Java 17+ is missing, installs Google's official 'android' CLI and required Android SDK packages (platform-tools, build-tools, android.jar) without Homebrew or Android Studio, and optionally creates a Pixel emulator AVD.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: &[],
        flags: SETUP_FLAGS,
        notes: "With --json (without --yes), prints the setup plan without modifying disk. Pass --yes for non-interactive CI/scripted setup.",
        examples: &[
            "crow setup",
            "crow setup --headless --yes",
            "crow setup --yes",
            "crow setup --emulator",
            "crow setup --json",
        ],
    },
    CommandSpec {
        name: "upgrade",
        group: CommandGroup::Environment,
        usage_args: "[version | project]",
        summary: "Upgrade crow, or move a project to this crow's version",
        about: "Downloads the latest stable release (or the version you name, an rc included), verifies it against SHA256SUMS.txt, and replaces the install in $CROW_HOME, restoring the old one if anything fails. `crow upgrade project` instead sets the project's Crow version (\"crow\" in crow.jsonc) to this crow's, with the kotlin-test version it needs, keeping comments; build, run, dev and test offer the same when the project is older.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: UPGRADE_ARGS,
        flags: &[],
        notes: "",
        examples: &["crow upgrade", "crow upgrade 0.2.0-rc.1", "crow upgrade project"],
    },
    CommandSpec {
        name: "completions",
        group: CommandGroup::Environment,
        usage_args: "<shell>",
        summary: "Print shell completions (bash, zsh, fish)",
        about: "Prints a completion script for your shell, generated from crow's own command list.",
        accepts_json: false,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: COMPLETIONS_ARGS,
        flags: &[],
        notes: "\
Install:
  bash  crow completions bash > ~/.local/share/bash-completion/completions/crow
  zsh   crow completions zsh > \"${fpath[1]}/_crow\"
  fish  crow completions fish > ~/.config/fish/completions/crow.fish",
        examples: &["crow completions zsh"],
    },
    CommandSpec {
        name: "daemon",
        group: CommandGroup::Environment,
        usage_args: "<status|start|stop|restart|logs>",
        summary: "Manage the background build daemon",
        about: "Inspects or controls the background build daemon that keeps K2 and D8 warm across commands.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: DAEMON_SUBCOMMANDS,
        args: &[],
        flags: &[],
        notes: "",
        examples: &["crow daemon status", "crow daemon logs -n 100", "crow daemon logs -C ./my-app"],
    },
    CommandSpec {
        name: "help",
        group: CommandGroup::Environment,
        usage_args: "[command]",
        summary: "Show help for a command",
        about: "Displays usage, options, and examples for Crow or a specific command.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: HELP_ARGS,
        flags: &[],
        notes: "",
        examples: &["crow help build"],
    },
    CommandSpec {
        name: "version",
        group: CommandGroup::Environment,
        usage_args: "",
        summary: "Print the Crow CLI version",
        about: "Prints the installed Crow CLI version.",
        accepts_json: true,
        case_insensitive_subcommand: false,
        subcommands: &[],
        args: &[],
        flags: &[],
        notes: "",
        examples: &["crow version", "crow --version --json"],
    },
];

/// Looks up a command specification by exact name (case-insensitive).
pub fn find_command(name: &str) -> Option<&'static CommandSpec> {
    COMMANDS
        .iter()
        .find(|c| c.name.eq_ignore_ascii_case(name))
}

/// Returns all canonical command names in spec order.
pub fn command_names() -> Vec<&'static str> {
    COMMANDS.iter().map(|c| c.name).collect()
}

/// Finds a subcommand specification by canonical name or alias.
pub fn find_subcommand(
    spec: &'static CommandSpec,
    token: &str,
) -> Option<&'static SubcommandSpec> {
    spec.subcommands.iter().find(|sub| {
        if spec.case_insensitive_subcommand {
            sub.name.eq_ignore_ascii_case(token)
                || sub.aliases.iter().any(|a| a.eq_ignore_ascii_case(token))
        } else {
            sub.name == token || sub.aliases.contains(&token)
        }
    })
}

/// Renders the concise three-line quick start shown when `crow` is invoked with no arguments.
pub fn render_quick_start(profile: TermProfile) -> String {
    let st = Style::new(profile);
    let sep = if profile.utf8 { "·" } else { "|" };
    let line1 = format!(
        "{} {} — create, build, test, and hot-reload native Android apps.",
        st.bold("crow"),
        st.dim(CROW_VERSION)
    );
    let line2 = format!(
        "Get started: {} {} {} {} {}",
        st.accent("crow new <app>"),
        st.dim(sep),
        st.accent("crow dev"),
        st.dim(sep),
        st.accent("crow test"),
    );
    let line3 = format!(
        "Run {} for all commands, or {} for details.",
        st.bold("'crow --help'"),
        st.bold("'crow <command> --help'")
    );
    format!("{line1}\n{line2}\n{line3}")
}

/// Renders top-level grouped `--help` or per-command help from [`COMMANDS`] and [`GLOBAL_FLAGS`].
///
/// Returns `None` if `topic` is `Some(name)` and `name` does not match any command in [`COMMANDS`].
pub fn render_help_styled(topic: Option<&str>, profile: TermProfile) -> Option<String> {
    let st = Style::new(profile);
    match topic {
        None => Some(render_root_help(&st)),
        Some(name) => find_command(name).map(|spec| render_command_help(spec, &st)),
    }
}

fn render_root_help(st: &Style) -> String {
    let mut out = String::new();
    out.push_str(&format!(
        "{} {} — create, build, test, and hot-reload native Android apps.\n\n",
        st.bold("crow"),
        st.dim(CROW_VERSION)
    ));
    out.push_str(&format!(
        "{} crow [options] <command> [args]\n",
        st.heading("Usage:")
    ));

    // Align command names + usage args cleanly across all groups.
    let col_w = COMMANDS
        .iter()
        .map(|c| command_col_text(c).chars().count())
        .max()
        .unwrap_or(16)
        .min(24);

    for group in CommandGroup::ALL {
        out.push('\n');
        out.push_str(&format!("{}:\n", st.heading(group.title())));
        for cmd in COMMANDS.iter().filter(|c| c.group == group) {
            let label = command_col_text(cmd);
            let pad = col_w.saturating_sub(label.chars().count()) + 2;
            let line = format!(
                "  {}{}{}",
                st.accent(&label),
                " ".repeat(pad),
                cmd.summary
            );
            out.push_str(&line);
            out.push('\n');
        }
    }

    out.push('\n');
    out.push_str(&format!("{}:\n", st.heading("Global options")));
    let mut all_globals: Vec<FlagSpec> = GLOBAL_FLAGS.to_vec();
    all_globals.push(HELP_FLAG_DISPLAY);
    all_globals.push(VERSION_FLAG_DISPLAY);
    render_flag_block(&mut out, &all_globals, st);

    out.push('\n');
    out.push_str(&format!("{}:\n", st.heading("Examples")));
    let root_examples = [
        ("crow new coffee-journal", "Create a new Android app"),
        ("crow dev", "Run on device with live hot reload"),
        ("crow build --release", "Build a release APK"),
        ("crow test Counter", "Run tests matching \"Counter\""),
    ];
    let ex_w = root_examples
        .iter()
        .map(|(cmd, _)| cmd.len())
        .max()
        .unwrap_or(24);
    for (ex, desc) in root_examples {
        let pad = ex_w.saturating_sub(ex.len()) + 3;
        out.push_str(&format!(
            "  {}{}{}\n",
            st.accent(ex),
            " ".repeat(pad),
            st.dim(desc)
        ));
    }

    out.push('\n');
    out.push_str(&st.dim(
        "No telemetry; Crow only connects to the network when a command needs it.",
    ));
    out
}

fn command_col_text(cmd: &CommandSpec) -> String {
    if cmd.usage_args.is_empty() {
        cmd.name.to_string()
    } else if cmd.usage_args.len() <= 14 {
        format!("{} {}", cmd.name, cmd.usage_args)
    } else {
        format!("{} <cmd>", cmd.name)
    }
}

fn render_command_help(spec: &CommandSpec, st: &Style) -> String {
    let mut out = String::new();
    let usage = if spec.usage_args.is_empty() {
        format!("crow {} [options]", spec.name)
    } else {
        format!("crow {} {} [options]", spec.name, spec.usage_args)
    };
    out.push_str(&format!("{} {usage}\n", st.heading("Usage:")));
    if !spec.about.is_empty() {
        out.push('\n');
        out.push_str(spec.about);
        out.push('\n');
    }

    if !spec.subcommands.is_empty() {
        out.push('\n');
        out.push_str(&format!("{}:\n", st.heading("Subcommands")));
        let w = spec
            .subcommands
            .iter()
            .map(|s| subcommand_col_text(s).chars().count())
            .max()
            .unwrap_or(12)
            .max(12);
        for sub in spec.subcommands {
            let label = subcommand_col_text(sub);
            let pad = w.saturating_sub(label.chars().count()) + 2;
            out.push_str(&format!(
                "  {}{}{}\n",
                st.accent(&label),
                " ".repeat(pad),
                sub.summary
            ));
        }
    }

    // Collect command-specific flags + subcommand-specific flags + applicable global flags.
    let mut opts: Vec<FlagSpec> = spec.flags.to_vec();
    for sub in spec.subcommands {
        for f in sub.flags {
            if !opts.iter().any(|existing| existing.long == f.long) {
                opts.push(*f);
            }
        }
    }
    for gf in GLOBAL_FLAGS {
        if gf.long == "json" && !spec.accepts_json {
            continue;
        }
        if !opts.iter().any(|existing| existing.long == gf.long) {
            opts.push(*gf);
        }
    }

    if !opts.is_empty() {
        out.push('\n');
        out.push_str(&format!("{}:\n", st.heading("Options")));
        render_flag_block(&mut out, &opts, st);
    }

    if !spec.notes.is_empty() {
        out.push('\n');
        out.push_str(&format!("{}:\n", st.heading("Notes")));
        for line in spec.notes.lines() {
            if line.is_empty() {
                out.push('\n');
            } else {
                out.push_str("  ");
                out.push_str(line);
                out.push('\n');
            }
        }
    }

    if !spec.examples.is_empty() {
        out.push('\n');
        out.push_str(&format!("{}:\n", st.heading("Examples")));
        for ex in spec.examples {
            out.push_str(&format!("  {}\n", st.accent(ex)));
        }
    }

    out.trim_end().to_string()
}

fn subcommand_col_text(sub: &SubcommandSpec) -> String {
    if sub.usage_args.is_empty() {
        sub.name.to_string()
    } else {
        format!("{} {}", sub.name, sub.usage_args)
    }
}

fn render_flag_block(out: &mut String, flags: &[FlagSpec], st: &Style) {
    let sigs: Vec<String> = flags.iter().map(FlagSpec::display_signature).collect();
    let w = sigs
        .iter()
        .map(|s| s.chars().count())
        .max()
        .unwrap_or(18)
        .min(26);
    for (flag, sig) in flags.iter().zip(sigs.iter()) {
        let sig_len = sig.chars().count();
        if sig_len > w {
            out.push_str(&format!("  {}\n", st.accent(sig)));
            out.push_str(&format!("  {}{}\n", " ".repeat(w + 2), flag.summary));
        } else {
            let pad = w - sig_len + 2;
            out.push_str(&format!(
                "  {}{}{}\n",
                st.accent(sig),
                " ".repeat(pad),
                flag.summary
            ));
        }
    }
}
