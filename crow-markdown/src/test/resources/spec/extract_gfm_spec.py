#!/usr/bin/env python3
"""Extract GFM extension examples from cmark-gfm test/spec.txt and test/extensions.txt.

Sources (CC-BY-SA 4.0):
  - https://raw.githubusercontent.com/github/cmark-gfm/0.29.0.gfm.14/test/spec.txt
  - https://raw.githubusercontent.com/github/cmark-gfm/0.29.0.gfm.14/test/extensions.txt

Usage:
  python3 extract_gfm_spec.py <spec.txt> <extensions.txt> <out.json>
"""

import json
import re
import sys

SPEC_EXTENSION_SECTIONS = {
    "Tables (extension)",
    "Task list items (extension)",
    "Strikethrough (extension)",
    "Autolinks (extension)",
    "Disallowed Raw HTML (extension)",
}

FOOTNOTE_SUBSECTIONS = {
    "Footnotes",
    "When a footnote is used multiple times, we insert multiple backrefs.",
    "Footnote reference labels are href escaped",
}

FENCE_START = "```````````````````````````````` example"
FENCE_END = "````````````````````````````````"
HEADING_RE = re.compile(r"^(#{1,6})\s+(.*)$")


def parse_spec_file(path):
    examples = []
    section = ""
    example_num = 0
    in_example = False
    start_line = 0
    extensions = []
    md_lines = []
    html_lines = []
    stage = 0  # 0 = markdown, 1 = html

    with open(path, "r", encoding="utf-8") as f:
        for line_no, raw_line in enumerate(f, start=1):
            stripped = raw_line.rstrip("\r\n")
            if not in_example:
                m = HEADING_RE.match(stripped)
                if m:
                    section = m.group(2).strip()
                    continue
                if stripped.startswith(FENCE_START):
                    in_example = True
                    example_num += 1
                    start_line = line_no
                    tag_str = stripped[len(FENCE_START):].strip()
                    extensions = [t for t in tag_str.split() if t]
                    md_lines = []
                    html_lines = []
                    stage = 0
            else:
                if stripped == FENCE_END:
                    in_example = False
                    md = "".join(md_lines).replace("\u2192", "\t")
                    html = "".join(html_lines).replace("\u2192", "\t")
                    examples.append(
                        {
                            "markdown": md,
                            "html": html,
                            "example": example_num,
                            "start_line": start_line,
                            "end_line": line_no,
                            "section": section,
                            "extensions": extensions,
                        }
                    )
                elif stripped == "." and stage == 0:
                    stage = 1
                elif stage == 0:
                    md_lines.append(raw_line)
                else:
                    html_lines.append(raw_line)
    return examples


def main():
    if len(sys.argv) != 4:
        sys.stderr.write(
            "Usage: python3 extract_gfm_spec.py <spec.txt> <extensions.txt> <out.json>\n"
        )
        sys.exit(2)

    spec_path, ext_path, out_path = sys.argv[1], sys.argv[2], sys.argv[3]

    spec_examples = [
        {**ex, "source": "cmark-gfm/test/spec.txt"}
        for ex in parse_spec_file(spec_path)
        if ex["section"] in SPEC_EXTENSION_SECTIONS
    ]

    footnote_examples = []
    fn_num = 1001
    for ex in parse_spec_file(ext_path):
        if ex["section"] in FOOTNOTE_SUBSECTIONS:
            footnote_examples.append(
                {
                    "markdown": ex["markdown"],
                    "html": ex["html"],
                    "example": fn_num,
                    "start_line": ex["start_line"],
                    "end_line": ex["end_line"],
                    "section": "Footnotes (extension)",
                    "extensions": ["footnotes"],
                    "source": "cmark-gfm/test/extensions.txt",
                }
            )
            fn_num += 1

    combined = spec_examples + footnote_examples
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(combined, f, indent=2, ensure_ascii=False)
        f.write("\n")

    print(
        f"Wrote {len(combined)} GFM extension examples "
        f"({len(spec_examples)} from spec.txt, {len(footnote_examples)} footnotes from extensions.txt)"
    )


if __name__ == "__main__":
    main()
