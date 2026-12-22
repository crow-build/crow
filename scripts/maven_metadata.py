#!/usr/bin/env python3
"""Writes maven-metadata.xml for every artifact on maven.crow.build.

The release workflow uploads only versioned files, because the metadata Gradle writes next to them
knows a single version. Without metadata, tools that ask "what is the newest version?" (Renovate,
Dependabot, dynamic Gradle versions) find nothing. This rebuilds it from the bucket's own listing,
so it always names exactly the versions that can be downloaded, whichever channel published them.

Usage: aws s3 ls s3://crow-maven/ --recursive | scripts/maven_metadata.py OUT_DIR
"""

import hashlib
import re
import sys
from datetime import datetime, timezone
from pathlib import Path
from xml.sax.saxutils import escape

VERSION = re.compile(r"(\d+)\.(\d+)\.(\d+)(?:-rc\.(\d+))?")
CHECKSUMS = ("md5", "sha1", "sha256", "sha512")


def version_key(version):
    """Release order: 0.1.4-rc.2 < 0.1.4-rc.10 < 0.1.4. None if it isn't a Crow version."""
    match = VERSION.fullmatch(version)
    if not match:
        return None
    major, minor, patch, rc = match.groups()
    return int(major), int(minor), int(patch), rc is None, int(rc or 0)


def versions_by_artifact(keys):
    """Maps (group path, artifact) to its versions, oldest first, from the POMs in [keys]."""
    found = {}
    for key in keys:
        parts = key.strip().split("/")
        if len(parts) < 4:
            continue
        *group, artifact, version, name = parts
        if name == f"{artifact}-{version}.pom" and version_key(version):
            found.setdefault(("/".join(group), artifact), set()).add(version)
    return {ga: sorted(versions, key=version_key) for ga, versions in found.items()}


def metadata(group, artifact, versions, updated):
    """`release` stays on the newest stable version, so an rc is never offered as an update."""
    stable = [v for v in versions if "-rc." not in v]
    release = f"    <release>{escape(stable[-1])}</release>\n" if stable else ""
    listed = "".join(f"      <version>{escape(v)}</version>\n" for v in versions)
    return (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        "<metadata>\n"
        f"  <groupId>{escape(group)}</groupId>\n"
        f"  <artifactId>{escape(artifact)}</artifactId>\n"
        "  <versioning>\n"
        f"    <latest>{escape(versions[-1])}</latest>\n"
        f"{release}"
        f"    <versions>\n{listed}    </versions>\n"
        f"    <lastUpdated>{updated}</lastUpdated>\n"
        "  </versioning>\n"
        "</metadata>\n"
    )


def write_all(keys, out_dir, updated):
    """Writes each artifact's metadata and checksums under [out_dir]; returns how many."""
    artifacts = versions_by_artifact(keys)
    for (group_path, artifact), versions in artifacts.items():
        directory = Path(out_dir, group_path, artifact)
        directory.mkdir(parents=True, exist_ok=True)
        body = metadata(group_path.replace("/", "."), artifact, versions, updated).encode()
        (directory / "maven-metadata.xml").write_bytes(body)
        for algorithm in CHECKSUMS:
            digest = hashlib.new(algorithm, body).hexdigest()
            (directory / f"maven-metadata.xml.{algorithm}").write_text(digest)
    return len(artifacts)


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    # `aws s3 ls --recursive` prints "date time size key".
    keys = [line.split(maxsplit=3)[3] for line in sys.stdin if len(line.split(maxsplit=3)) == 4]
    updated = datetime.now(timezone.utc).strftime("%Y%m%d%H%M%S")
    count = write_all(keys, sys.argv[1], updated)
    if count == 0:
        sys.exit("error: no Crow POMs in the listing; refusing to publish empty metadata")
    print(f"Wrote maven-metadata.xml for {count} artifacts")


if __name__ == "__main__":
    main()
