#!/usr/bin/env python3
"""
Validate Crow Agent Skills against:
  1. agentskills.io specification (frontmatter, naming, lengths, progressive disclosure)
  2. Link and file hygiene (no broken links, no unlinked orphan references/scripts)
  3. Script permissions and bash/python syntax checks
  4. Multi-agent discovery manifests (.claude/skills symlink, .claude-plugin/*, .github/plugin.json)
  5. Crow API freshness against committed */api/*.api dumps, crow-compiler diagnostics, and build-logic plugins
  6. Trigger-routing evaluation against .agents/evals/trigger_evals.json

Zero external dependencies (Python 3 stdlib only).
"""

from __future__ import annotations

import json
import math
import os
import re
import stat
import subprocess
import sys
from collections import Counter
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SKILLS_ROOT = REPO_ROOT / ".agents" / "skills"
EVALS_FILE = REPO_ROOT / ".agents" / "evals" / "trigger_evals.json"

NAME_RE = re.compile(r"^[a-z0-9]+(-[a-z0-9]+)*$")
MD_LINK_RE = re.compile(r"\[[^\]]*\]\(([^)#\s]+)(?:#[^)]*)?\)")
MAX_SKILL_LINES = 500
TARGET_SKILL_LINES = 260
MAX_NAME_LEN = 64
MAX_DESC_LEN = 1024

# Ground-truth API symbols verified against */api/*.api dumps, crow-compiler, and build-logic.
EXPECTED_ABI_SYMBOLS = [
    ("crow-signals", "subscriberCount"),
    ("crow-signals", "externalSignal"),
    ("crow-signals", "OptimisticSignal"),
    ("crow-runtime", "CrowApp"),
    ("crow-runtime", "CrowApplication"),
    ("crow-runtime", "ProcessHost"),
    ("crow-runtime", "SavedStateRegistry"),
    ("crow-runtime", "BackStack"),
    ("crow-runtime", "TextState"),
    ("crow-query", "QueryClient"),
    ("crow-query", "InfiniteQuery"),
    ("crow-query", "TestQueryClock"),
    ("crow-store", "ReactiveStore"),
    ("crow-store", "StoreCollection"),
    ("crow-store", "StoreIndex"),
    ("crow-store", "FileStoreBackend"),
    ("crow-state", "StateMachine"),
    ("crow-state", "ParallelStateMachine"),
    ("crow-state", "StateStore"),
    ("crow-state", "UndoHistory"),
    ("crow-state", "TimeTravelController"),
    ("crow-state", "TestMachineClock"),
    ("crow-state", "toMermaid"),
    ("crow-schema", "FormState"),
    ("crow-schema", "FieldState"),
    ("crow-schema", "Schemas"),
    ("crow-inject", "AppGraph"),
    ("crow-inject", "ContributesBinding"),
    ("crow-inject", "StateHolder"),
    ("crow-inject", "CrowGraph"),
    ("crow-inject", "InjectedNavHost"),
    ("crow-inject", "RouteScreenRegistry"),
    ("crow-inject", "KeyedScope"),
    ("crow-inject", "ScopeHost"),
    ("crow-inject", "Overrides"),
    ("crow-router", "RouterHost"),
    ("crow-router", "TabsScope"),
    ("crow-router", "RouteConfig"),
    ("crow-guide", "TipCenter"),
    ("crow-guide", "TourController"),
    ("crow-guide", "TourHost"),
    ("crow-motion", "Animatable"),
    ("crow-motion", "Spring"),
    ("crow-image", "ImageEngine"),
    ("crow-media", "CrowPlayer"),
    ("crow-media", "CrowMediaRuntime"),
    ("crow-media", "TestCrowPlayer"),
    ("crow-media", "VideoSurface"),
    ("crow-media", "FullscreenVideoOverlay"),
    ("crow-media", "SubtitleOverlay"),
    ("crow-media", "VideoGestures"),
    ("crow-media", "PlayerControlsOverlay"),
    ("crow-system", "Notifications"),
    ("crow-system", "WorkScheduler"),
    ("crow-system", "Alarms"),
    ("crow-system", "Foreground"),
    ("crow-system", "Permissions"),
    ("crow-system", "FakeNotifications"),
    ("crow-system", "FakeWork"),
    ("crow-system", "FakeAlarms"),
    ("crow-system", "FakeForeground"),
    ("crow-system", "FakePermissions"),
    ("crow-system", "TestSystemClock"),
    ("crow-color", "OklchColor"),
    ("crow-color", "ColorContrast"),
    ("crow-color", "ImagePaletteExtractor"),
    ("crow-ui", "LazyListScope"),
    ("crow-ui", "PagerPageScope"),
    ("crow-ui", "ShaderBrush"),
    ("crow-ui", "GlassStyle"),
    ("crow-ui", "GlassGroup"),
    ("crow-ui", "OverlayTier"),
    ("crow-ui", "SheetBase"),
    ("crow-ui", "BalloonBase"),
    ("crow-ui", "SpotlightScrim"),
    ("crow-ui", "ScaffoldBase"),
    ("crow-runtime-test", "TestProcessHost"),
    ("crow-runtime-test", "TestAppHost"),
    ("crow-runtime-test", "TestNavRuntime"),
    ("crow-ui-test", "HeadlessApp"),
    ("crow-material3", "NavigationSuiteScaffold"),
    ("crow-material3", "ColorScheme"),
    ("crow-lens", "LensTheme"),
    ("crow-lens", "LensColors"),
    ("crow-symbols", "KeepSymbols"),
    ("crow-build", "CrowManifest"),
    ("crow-build", "AndroidBuildPipeline"),
    ("crow-build", "CrowDaemonServer"),
    ("crow-live", "WarmK2Compiler"),
    ("crow-live", "AndroidHotReloadClient"),
    ("crow-live-android", "CrowDevAgent"),
]


LENS_SRC = REPO_ROOT / "crow-lens" / "src" / "main" / "kotlin" / "crow" / "lens"
LENS_SIGNATURE_FILES = (
    SKILLS_ROOT / "crow-design-systems" / "references" / "lens-symbols-color.md",
    REPO_ROOT / "site" / "content" / "docs" / "design-systems" / "lens.mdx",
)
LENS_BLOCK_RE = re.compile(
    # Markdown takes an HTML comment; MDX only a JSX one.
    r"((?:<!-- lens-signatures:start -->|\{/\* lens-signatures:start \*/\})\n```kotlin[^\n]*\n)(.*?)"
    r"(```\n(?:<!-- lens-signatures:end -->|\{/\* lens-signatures:end \*/\}))",
    re.S,
)


def lens_signatures() -> str:
    """Every public @Ui component in crow-lens as a one-line Kotlin signature, from the source."""
    lines: list[str] = []
    for f in sorted(LENS_SRC.glob("*.kt")):
        src = f.read_text(encoding="utf-8")
        for m in re.finditer(r"@Ui\s*\n\s*public fun (<[^>]+>\s*)?([A-Z]\w*)\(", src):
            i = j = m.end()
            depth = 1
            while depth:
                c = src[j]
                if c in "([{":
                    depth += 1
                elif c in ")]}":
                    depth -= 1
                j += 1
            params = re.sub(r"//[^\n]*", "", src[i : j - 1])
            params = re.sub(r"@Once\s+", "", params)
            params = re.sub(r"\s+", " ", params).strip().rstrip(",")
            # A multi-line default (OtpInput's keyboard options) reads better elided.
            params = re.sub(r"= (\w+)\( [^()]*(\([^()]*\)[^()]*)*\)", r"= \1(…)", params)
            generic = (m.group(1) or "").strip()
            lines.append(f"fun {generic + ' ' if generic else ''}{m.group(2)}({params})")
    return "\n".join(lines) + "\n"


def check_lens_signatures(errors: list[str], fix: bool) -> None:
    expected = lens_signatures()
    for path in LENS_SIGNATURE_FILES:
        text = path.read_text(encoding="utf-8")
        match = LENS_BLOCK_RE.search(text)
        rel = path.relative_to(REPO_ROOT)
        if match is None:
            errors.append(f"{rel}: no lens-signatures:start/end block")
        elif match.group(2) != expected:
            if fix:
                path.write_text(
                    text[: match.start(2)] + expected + text[match.end(2) :], encoding="utf-8"
                )
                print(f"  [FIXED] Lens signatures in {rel}")
            else:
                errors.append(
                    f"{rel}: Lens signatures are out of date; run "
                    "'python3 .agents/scripts/validate_skills.py --fix-lens-signatures'"
                )
    print(f"  [OK] {expected.count(chr(10))} Lens component signatures checked against crow-lens/src")


MODULE_SIGNATURE_SPECS: tuple[tuple[str, Path, Path, tuple[str, ...]], ...] = (
    (
        "state",
        REPO_ROOT / "crow-state" / "src" / "main" / "kotlin" / "crow" / "state",
        SKILLS_ROOT / "crow-data" / "references" / "state.md",
        (
            "StateMachine",
            "StateBuilder",
            "TransitionScope",
            "ParallelStateMachine",
            "ParallelStateMachineBuilder",
            "StateStore",
            "UndoHistory",
            "TimeTravelController",
            "MachineClock",
            "TestMachineClock",
        ),
    ),
    (
        "media",
        REPO_ROOT / "crow-media" / "src" / "main" / "kotlin" / "crow" / "media",
        SKILLS_ROOT / "crow-core" / "references" / "media.md",
        (
            "CrowPlayer",
            "CrowMediaRuntime",
            "TestCrowPlayer",
            "MediaItem",
            "Chapter",
            "SubtitleCue",
            "TrackInfo",
            "VideoSize",
            "SubtitleStyle",
            "PlayerControlsScope",
            "VideoGestureState",
        ),
    ),
    (
        "system",
        REPO_ROOT / "crow-system" / "src" / "main" / "kotlin" / "crow" / "system",
        SKILLS_ROOT / "crow-core" / "references" / "system.md",
        (
            "Notifications",
            "Notification",
            "NotificationAction",
            "ReplyInput",
            "ActionEvent",
            "WorkScheduler",
            "Work",
            "Constraints",
            "Alarms",
            "Alarm",
            "Foreground",
            "ForegroundHandle",
            "ForegroundScope",
            "Permissions",
            "TestSystemClock",
            "FakeNotifications",
            "FakeWork",
            "FakeAlarms",
            "FakeForeground",
            "FakePermissions",
        ),
    ),
)


def _strip_comments(text: str) -> str:
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    return re.sub(r"//[^\n]*", "", text)


def _clean_params(raw: str) -> str:
    s = _strip_comments(raw)
    s = re.sub(r"@Once\s+", "", s)
    s = re.sub(r"\b(noinline|crossinline|public|private|internal)\s+", "", s)
    return re.sub(r"\s+", " ", s).strip().rstrip(",")


def _extract_balanced(src: str, start_idx: int) -> tuple[str, int]:
    depth = 1
    j = start_idx
    while j < len(src) and depth:
        c = src[j]
        if c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
        j += 1
    return src[start_idx : j - 1], j


def _extract_return_type(src: str, after_paren: int) -> str:
    m = re.match(r"\s*:\s*([^={\n]+)", src[after_paren:])
    if not m:
        return ""
    ret = re.sub(r"\s+", " ", _strip_comments(m.group(1))).strip()
    return f": {ret}" if ret else ""


def module_signatures(src_dir: Path, classes: tuple[str, ...]) -> str:
    """Public entry-point Kotlin signatures for a module, extracted deterministically from source."""
    lines: list[str] = []
    class_set = set(classes)
    for f in sorted(src_dir.glob("*.kt")):
        src = f.read_text(encoding="utf-8")
        for m in re.finditer(
            r"(?m)^public (?:(?:inline|suspend)\s+)*fun (<[^>]+>\s*)?([\w.]+)\(", src
        ):
            params, end = _extract_balanced(src, m.end())
            ret = _extract_return_type(src, end)
            gen = (m.group(1) or "").strip()
            gstr = f"{gen} " if gen else ""
            prefix = "suspend " if "suspend " in m.group(0) else ""
            lines.append(f"{prefix}fun {gstr}{m.group(2)}({_clean_params(params)}){ret}")
        for m in re.finditer(r"(?m)^public val (ProcessHost\.\w+)\s*:\s*([^\n=]+)", src):
            lines.append(f"val {m.group(1)}: {m.group(2).strip()}")
        for m in re.finditer(
            r"(?m)^public (?:(data|abstract|sealed)\s+)?(class|interface) (\w+)(<[^>]+>)?", src
        ):
            kind = (m.group(1) + " " if m.group(1) else "") + m.group(2)
            name = m.group(3)
            gen = m.group(4) or ""
            if name not in class_set:
                continue
            pos = m.end()
            # Public primary constructor directly on the class header.
            m_ctor = re.match(r"\s*\(", src[pos:])
            if m_ctor:
                params, end = _extract_balanced(src, pos + m_ctor.end())
                lines.append(f"{kind} {name}{gen}({_clean_params(params)})")
                pos = end
            else:
                lines.append(f"{kind} {name}{gen}")
                # Skip a private/internal primary constructor so we still find the class body.
                m_hidden = re.match(r"\s*(?:private|internal)\s+constructor\s*\(", src[pos:])
                if m_hidden:
                    _, pos = _extract_balanced(src, pos + m_hidden.end())
            # Find the class body brace before the next top-level declaration.
            next_brace = src.find("{", pos)
            next_decl = re.search(
                r"(?m)^(?:public|internal|private)\s+(?:data|abstract|sealed|open|enum|fun|val|var|class|interface|object|annotation)\b",
                src[pos:],
            )
            if next_brace == -1 or (next_decl and next_brace > pos + next_decl.start()):
                continue
            body, _ = _extract_balanced(src, next_brace + 1)
            for cm in re.finditer(r"(?m)^    public constructor\s*\(", body):
                params, _ = _extract_balanced(body, cm.end())
                lines.append(f"    constructor({_clean_params(params)})")
            for fm in re.finditer(
                r"(?m)^    public (?:(?:inline|suspend|operator)\s+)*fun (<[^>]+>\s*)?(\w+)\(",
                body,
            ):
                params, end = _extract_balanced(body, fm.end())
                ret = _extract_return_type(body, end)
                fgen = (fm.group(1) or "").strip()
                fgstr = f"{fgen} " if fgen else ""
                fpref = "suspend " if "suspend " in fm.group(0) else ""
                lines.append(f"    {fpref}fun {fgstr}{fm.group(2)}({_clean_params(params)}){ret}")
    return "\n".join(lines) + "\n"


def check_module_signatures(errors: list[str], fix: bool) -> None:
    for tag, src_dir, doc_path, classes in MODULE_SIGNATURE_SPECS:
        expected = module_signatures(src_dir, classes)
        block_re = re.compile(
            rf"(<!-- {tag}-signatures:start -->\n```kotlin[^\n]*\n)(.*?)(```\n<!-- {tag}-signatures:end -->)",
            re.S,
        )
        text = doc_path.read_text(encoding="utf-8")
        match = block_re.search(text)
        rel = doc_path.relative_to(REPO_ROOT)
        if match is None:
            errors.append(f"{rel}: no <!-- {tag}-signatures:start/end --> block")
        elif match.group(2) != expected:
            if fix:
                doc_path.write_text(
                    text[: match.start(2)] + expected + text[match.end(2) :], encoding="utf-8"
                )
                print(f"  [FIXED] {tag} signatures in {rel}")
            else:
                errors.append(
                    f"{rel}: {tag} signatures are out of date; run "
                    "'python3 .agents/scripts/validate_skills.py --fix-signatures'"
                )
        print(
            f"  [OK] {expected.count(chr(10))} crow-{tag} signatures checked against {src_dir.relative_to(REPO_ROOT)}"
        )


def parse_frontmatter(text: str) -> tuple[dict[str, str], str]:
    """Parse minimal YAML frontmatter (supports scalar, >- / > / | block scalars, and nested metadata)."""
    if not text.startswith("---\n"):
        raise ValueError("Missing opening '---' YAML frontmatter delimiter")
    end = text.find("\n---\n", 4)
    if end == -1:
        raise ValueError("Missing closing '---' YAML frontmatter delimiter")
    fm_lines = text[4:end].splitlines()
    body = text[end + 5 :]

    data: dict[str, str] = {}
    i = 0
    while i < len(fm_lines):
        line = fm_lines[i]
        if not line.strip() or line.lstrip().startswith("#"):
            i += 1
            continue
        if line[0].isspace():
            # Nested mapping line (e.g. under metadata:)
            i += 1
            continue
        if ":" not in line:
            raise ValueError(f"Malformed frontmatter line: {line!r}")
        key, raw_val = line.split(":", 1)
        key = key.strip()
        raw_val = raw_val.strip()
        if raw_val in (">-", ">", "|-", "|"):
            block: list[str] = []
            i += 1
            while i < len(fm_lines) and (fm_lines[i].startswith("  ") or fm_lines[i].strip() == ""):
                block.append(fm_lines[i].strip())
                i += 1
            joiner = " " if raw_val.startswith(">") else "\n"
            data[key] = joiner.join(part for part in block if part).strip()
        else:
            data[key] = raw_val.strip("\"'")
            i += 1
    return data, body


def tokenize(text: str) -> list[str]:
    return re.findall(r"[a-z0-9_@.-]+", text.lower())


def validate() -> int:
    errors: list[str] = []
    warnings: list[str] = []

    if not SKILLS_ROOT.is_dir():
        print(f"ERROR: Skills directory not found at {SKILLS_ROOT}", file=sys.stderr)
        return 1

    skill_dirs = sorted(p for p in SKILLS_ROOT.iterdir() if p.is_dir())
    if not skill_dirs:
        errors.append("No skill directories found under .agents/skills/")

    skill_meta: dict[str, dict[str, str]] = {}
    total_startup_chars = 0

    print("=== 1. Skill Spec, Progressive Disclosure & Link Hygiene ===")
    for sdir in skill_dirs:
        skill_md = sdir / "SKILL.md"
        if not skill_md.is_file():
            errors.append(f"{sdir.relative_to(REPO_ROOT)}: missing SKILL.md")
            continue

        raw = skill_md.read_text(encoding="utf-8")
        lines = raw.splitlines()
        if len(lines) > MAX_SKILL_LINES:
            errors.append(f"{skill_md.relative_to(REPO_ROOT)}: {len(lines)} lines exceeds max {MAX_SKILL_LINES}")
        elif len(lines) > TARGET_SKILL_LINES:
            warnings.append(f"{skill_md.relative_to(REPO_ROOT)}: {len(lines)} lines exceeds soft target {TARGET_SKILL_LINES}")

        try:
            fm, _ = parse_frontmatter(raw)
        except ValueError as exc:
            errors.append(f"{skill_md.relative_to(REPO_ROOT)}: {exc}")
            continue

        name = fm.get("name", "")
        desc = fm.get("description", "")
        if not name:
            errors.append(f"{skill_md.relative_to(REPO_ROOT)}: missing required 'name'")
        else:
            if name != sdir.name:
                errors.append(f"{skill_md.relative_to(REPO_ROOT)}: frontmatter name '{name}' != directory '{sdir.name}'")
            if len(name) > MAX_NAME_LEN or not NAME_RE.match(name):
                errors.append(f"{skill_md.relative_to(REPO_ROOT)}: invalid skill name '{name}'")

        if not desc:
            errors.append(f"{skill_md.relative_to(REPO_ROOT)}: missing required 'description'")
        else:
            if len(desc) > MAX_DESC_LEN:
                errors.append(f"{skill_md.relative_to(REPO_ROOT)}: description length {len(desc)} > {MAX_DESC_LEN}")
            if "use " not in desc.lower():
                warnings.append(f"{skill_md.relative_to(REPO_ROOT)}: description should explicitly state when to use it")

        skill_meta[sdir.name] = {"name": name, "description": desc}
        total_startup_chars += len(name) + len(desc)

        # Verify links in SKILL.md and track referenced files
        linked_files: set[Path] = set()
        for md_file in [skill_md, *sorted((sdir / "references").glob("*.md") if (sdir / "references").is_dir() else [])]:
            content = md_file.read_text(encoding="utf-8")
            # Strip fenced code blocks before scanning links and legacy photon mentions
            stripped = re.sub(r"```.*?```", "", content, flags=re.DOTALL)
            for match in MD_LINK_RE.finditer(stripped):
                target = match.group(1)
                if target.startswith(("http://", "https://", "mailto:")):
                    continue
                resolved = (md_file.parent / target).resolve()
                if not resolved.exists():
                    errors.append(f"{md_file.relative_to(REPO_ROOT)}: broken link '{target}'")
                else:
                    linked_files.add(resolved)

            # Reject any legacy photon references in skills
            for lineno, line in enumerate(content.splitlines(), start=1):
                if re.search(r"\bphoton\b", line, re.IGNORECASE):
                    errors.append(
                        f"{md_file.relative_to(REPO_ROOT)}:{lineno}: unexpected legacy 'photon' reference: {line.strip()}"
                    )

        # Ensure every file in references/ and scripts/ is linked from SKILL.md (no orphans)
        for sub in ("references", "scripts"):
            sub_dir = sdir / sub
            if sub_dir.is_dir():
                for child in sorted(sub_dir.iterdir()):
                    if child.is_file() and child.resolve() not in linked_files:
                        errors.append(f"{child.relative_to(REPO_ROOT)}: unlinked orphan file (not referenced in SKILL.md)")

        # Check script permissions & syntax
        scripts_dir = sdir / "scripts"
        if scripts_dir.is_dir():
            for script in sorted(scripts_dir.iterdir()):
                if not script.is_file():
                    continue
                mode = script.stat().st_mode
                if not (mode & stat.S_IXUSR):
                    errors.append(f"{script.relative_to(REPO_ROOT)}: script is not executable (+x)")
                first_line = script.read_text(encoding="utf-8").splitlines()[0] if script.stat().st_size else ""
                if not first_line.startswith("#!"):
                    errors.append(f"{script.relative_to(REPO_ROOT)}: missing shebang")
                if script.suffix == ".sh":
                    proc = subprocess.run(["bash", "-n", str(script)], capture_output=True, text=True)
                    if proc.returncode != 0:
                        errors.append(f"{script.relative_to(REPO_ROOT)}: bash syntax error: {proc.stderr.strip()}")
                elif script.suffix == ".py":
                    proc = subprocess.run([sys.executable, "-m", "py_compile", str(script)], capture_output=True, text=True)
                    if proc.returncode != 0:
                        errors.append(f"{script.relative_to(REPO_ROOT)}: python syntax error: {proc.stderr.strip()}")

        ref_count = len(list((sdir / "references").glob("*.md"))) if (sdir / "references").is_dir() else 0
        script_count = len(list((sdir / "scripts").iterdir())) if (sdir / "scripts").is_dir() else 0
        print(f"  [OK] {sdir.name:20s} SKILL.md={len(lines):3d} lines  desc={len(desc):3d} chars  refs={ref_count}  scripts={script_count}")

    print(f"  Startup metadata footprint: {total_startup_chars} chars (~{total_startup_chars // 4} tokens) across {len(skill_meta)} skills")

    # Verify .agents/README.md links
    agents_readme = REPO_ROOT / ".agents" / "README.md"
    if not agents_readme.is_file():
        errors.append("Missing .agents/README.md")
    else:
        stripped = re.sub(r"```.*?```", "", agents_readme.read_text(encoding="utf-8"), flags=re.DOTALL)
        for match in MD_LINK_RE.finditer(stripped):
            target = match.group(1)
            if target.startswith(("http://", "https://", "mailto:")):
                continue
            if not (agents_readme.parent / target).resolve().exists():
                errors.append(f".agents/README.md: broken link '{target}'")

    print("\n=== 2. Multi-Agent Discovery & Manifest Integrity ===")
    claude_skills_link = REPO_ROOT / ".claude" / "skills"
    if not claude_skills_link.is_symlink():
        errors.append(".claude/skills must be a symlink to ../.agents/skills")
    elif claude_skills_link.resolve() != SKILLS_ROOT.resolve():
        errors.append(f".claude/skills points to {claude_skills_link.resolve()}, expected {SKILLS_ROOT.resolve()}")
    else:
        print(f"  [OK] .claude/skills -> {os.readlink(claude_skills_link)}")

    discovered_names = set(skill_meta.keys())
    for manifest_rel in (".claude-plugin/plugin.json", ".github/plugin.json"):
        manifest_path = REPO_ROOT / manifest_rel
        if not manifest_path.is_file():
            errors.append(f"Missing manifest: {manifest_rel}")
            continue
        try:
            payload = json.loads(manifest_path.read_text(encoding="utf-8"))
        except json.JSONDecodeError as exc:
            errors.append(f"{manifest_rel}: invalid JSON: {exc}")
            continue
        listed_paths = payload.get("skills", [])
        listed_names: set[str] = set()
        for rel_skill in listed_paths:
            resolved = (REPO_ROOT / rel_skill).resolve()
            if not (resolved / "SKILL.md").is_file():
                errors.append(f"{manifest_rel}: skill path '{rel_skill}' does not contain SKILL.md")
            listed_names.add(resolved.name)
        if listed_names != discovered_names:
            errors.append(f"{manifest_rel}: skill set {sorted(listed_names)} != discovered {sorted(discovered_names)}")
        if "icon" in payload:
            icon_path = (REPO_ROOT / payload["icon"]).resolve()
            if not icon_path.is_file():
                errors.append(f"{manifest_rel}: icon '{payload['icon']}' does not exist")
        print(f"  [OK] {manifest_rel} ({len(listed_names)} skills verified)")

    marketplace_path = REPO_ROOT / ".claude-plugin" / "marketplace.json"
    if not marketplace_path.is_file():
        errors.append("Missing .claude-plugin/marketplace.json")
    else:
        try:
            mp = json.loads(marketplace_path.read_text(encoding="utf-8"))
            if not mp.get("plugins"):
                errors.append(".claude-plugin/marketplace.json: empty 'plugins' array")
            else:
                print(f"  [OK] .claude-plugin/marketplace.json ({len(mp['plugins'])} plugin entry)")
        except json.JSONDecodeError as exc:
            errors.append(f".claude-plugin/marketplace.json: invalid JSON: {exc}")

    print("\n=== 3. Crow API Freshness Check (ABI Dumps + Compiler + Plugins) ===")
    abi_cache: dict[str, str] = {}
    missing_symbols: list[str] = []
    for mod, symbol in EXPECTED_ABI_SYMBOLS:
        if mod not in abi_cache:
            api_dir = REPO_ROOT / mod / "api"
            api_files = sorted(api_dir.rglob("*.api")) if api_dir.is_dir() else []
            if not api_files:
                errors.append(f"Missing ABI dump for module '{mod}': {api_dir.relative_to(REPO_ROOT)}")
                abi_cache[mod] = ""
            else:
                abi_cache[mod] = "\n".join(p.read_text(encoding="utf-8") for p in api_files)
        if symbol not in abi_cache[mod]:
            missing_symbols.append(f"{mod}:{symbol}")

    if missing_symbols:
        errors.append(f"API symbols missing from ABI dumps: {', '.join(missing_symbols)}")
    else:
        print(f"  [OK] All {len(EXPECTED_ABI_SYMBOLS)} key API symbols verified against */api/*.api dumps")

    # Verify CR1001-CR1005 and CR2001-CR2007 in crow-compiler
    compiler_src = "\n".join(
        p.read_text(encoding="utf-8")
        for p in (REPO_ROOT / "crow-compiler" / "src").rglob("*.kt")
    )
    for code in ("CR1001", "CR1002", "CR1003", "CR1004", "CR1005", "CR2001", "CR2002", "CR2003", "CR2004", "CR2005", "CR2006", "CR2007"):
        if code not in compiler_src:
            errors.append(f"Compiler diagnostic {code} not found in crow-compiler/src")
    print("  [OK] Compiler diagnostics CR1001-CR1005 and CR2001-CR2007 verified in crow-compiler")

    fix_sigs = "--fix-signatures" in sys.argv or "--fix-lens-signatures" in sys.argv
    check_lens_signatures(errors, fix=fix_sigs)
    check_module_signatures(errors, fix=fix_sigs)

    # Verify build.crow.app and build.crow.routes plugin IDs in build-logic/crow-gradle-plugin
    bl_gradle = (REPO_ROOT / "build-logic" / "crow-gradle-plugin" / "build.gradle.kts").read_text(encoding="utf-8")
    for pid in ("build.crow.app", "build.crow.routes"):
        if f'"{pid}"' not in bl_gradle:
            errors.append(f"Gradle plugin ID '{pid}' not found in build-logic/crow-gradle-plugin/build.gradle.kts")
    print("  [OK] Gradle plugins build.crow.app and build.crow.routes verified in build-logic/crow-gradle-plugin")

    print("\n=== 4. Trigger-Routing Evaluation ===")
    if not EVALS_FILE.is_file():
        errors.append(f"Missing trigger eval suite: {EVALS_FILE.relative_to(REPO_ROOT)}")
    else:
        eval_data = json.loads(EVALS_FILE.read_text(encoding="utf-8"))
        cases = eval_data.get("cases", [])
        # Build TF-IDF vectors over skill name + description
        skill_tokens = {
            name: tokenize(f"{name} {meta['description']}")
            for name, meta in skill_meta.items()
        }
        doc_freq: Counter[str] = Counter()
        for toks in skill_tokens.values():
            for tok in set(toks):
                doc_freq[tok] += 1
        num_docs = len(skill_tokens)

        passed = 0
        for idx, case in enumerate(cases, start=1):
            prompt_toks = set(tokenize(case["prompt"]))
            expected = case["expected"]
            scores: dict[str, float] = {}
            for sname, stoks in skill_tokens.items():
                scount = Counter(stoks)
                score = 0.0
                for t in prompt_toks:
                    if t in scount:
                        idf = math.log((num_docs + 1) / (doc_freq[t] + 1)) + 1.0
                        score += (1.0 + math.log(scount[t])) * idf
                scores[sname] = score
            ranked = sorted(scores.items(), key=lambda kv: (-kv[1], kv[0]))
            winner, top_score = ranked[0]
            if winner == expected and top_score > 0:
                passed += 1
            else:
                errors.append(
                    f"Eval #{idx} misrouted: expected={expected}, got={winner} "
                    f"(scores={[(k, round(v, 2)) for k, v in ranked[:3]]}) prompt={case['prompt']!r}"
                )
        print(f"  [OK] Trigger-routing accuracy: {passed}/{len(cases)} ({(100.0 * passed / max(len(cases), 1)):.1f}%)")

    print("\n=== Summary ===")
    if warnings:
        for w in warnings:
            print(f"  WARN: {w}")
    if errors:
        for e in errors:
            print(f"  ERROR: {e}", file=sys.stderr)
        print(f"FAILED with {len(errors)} error(s).", file=sys.stderr)
        return 1

    print("ALL SKILL VALIDATION CHECKS PASSED.")
    return 0


if __name__ == "__main__":
    raise SystemExit(validate())
