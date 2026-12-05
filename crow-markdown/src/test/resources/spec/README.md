# Markdown Specification Conformance Suites

This directory contains the official CommonMark and GitHub Flavored Markdown (GFM) test suites used by `CommonMarkSpecTest` to verify `crow-markdown`.

## CommonMark 0.31.2 (`commonmark-0.31.2.json`)

- **Source URL:** https://spec.commonmark.org/0.31.2/spec.json
- **Version:** 0.31.2 (652 examples across 26 sections)
- **Author / Copyright:** John MacFarlane and CommonMark contributors
- **License:** [Creative Commons Attribution-ShareAlike 4.0 International (CC-BY-SA 4.0)](https://creativecommons.org/licenses/by-sa/4.0/)
- **Modifications:** None (verbatim copy of the official JSON test suite).

## GitHub Flavored Markdown Extensions (`gfm-extensions.json`)

- **Source URLs:**
  - https://raw.githubusercontent.com/github/cmark-gfm/0.29.0.gfm.14/test/spec.txt (extension sections: Tables, Task list items, Strikethrough, Autolinks, Disallowed Raw HTML — 24 examples)
  - https://raw.githubusercontent.com/github/cmark-gfm/0.29.0.gfm.14/test/extensions.txt (Footnotes section — 3 examples, numbered 1001–1003 to avoid colliding with `spec.txt` example numbers)
- **Version:** GFM Spec 0.29 (`github/cmark-gfm` tag `0.29.0.gfm.14`)
- **Author / Copyright:** GitHub, Inc. and CommonMark contributors
- **License:** [Creative Commons Attribution-ShareAlike 4.0 International (CC-BY-SA 4.0)](https://creativecommons.org/licenses/by-sa/4.0/)
- **Regeneration:**

```bash
curl -sSfL https://raw.githubusercontent.com/github/cmark-gfm/0.29.0.gfm.14/test/spec.txt -o /tmp/cmark-gfm-spec.txt
curl -sSfL https://raw.githubusercontent.com/github/cmark-gfm/0.29.0.gfm.14/test/extensions.txt -o /tmp/cmark-gfm-extensions.txt
python3 crow-markdown/src/test/resources/spec/extract_gfm_spec.py \
  /tmp/cmark-gfm-spec.txt \
  /tmp/cmark-gfm-extensions.txt \
  crow-markdown/src/test/resources/spec/gfm-extensions.json
```
