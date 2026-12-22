#!/usr/bin/env python3
"""Tests for maven_metadata.py. Run: scripts/test-maven-metadata.py"""

import hashlib
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).parent))
import maven_metadata as mm  # noqa: E402


def pom(path, artifact, version):
    return f"{path}/{artifact}/{version}/{artifact}-{version}.pom"


class MavenMetadataTest(unittest.TestCase):
    def test_orders_versions_by_number_and_rc_before_its_stable(self):
        shuffled = ["0.1.10", "0.1.4", "0.1.4-rc.10", "0.1.4-rc.2", "0.1.9"]
        keys = [pom("build/crow", "crow-ui", v) for v in shuffled]
        self.assertEqual(
            ["0.1.4-rc.2", "0.1.4-rc.10", "0.1.4", "0.1.9", "0.1.10"],
            mm.versions_by_artifact(keys)[("build/crow", "crow-ui")],
        )

    def test_release_is_the_newest_stable_even_when_an_rc_is_newer(self):
        root = ET.fromstring(
            mm.metadata("build.crow", "crow-ui", ["0.1.4", "0.1.5-rc.1"], "20261222000000")
        )
        self.assertEqual("0.1.5-rc.1", root.findtext("versioning/latest"))
        self.assertEqual("0.1.4", root.findtext("versioning/release"))

    def test_only_rcs_means_no_release(self):
        root = ET.fromstring(mm.metadata("build.crow", "x", ["0.1.5-rc.1"], "20261222000000"))
        self.assertIsNone(root.find("versioning/release"))

    def test_counts_only_poms_of_real_versions(self):
        keys = [
            pom("build/crow", "crow-ui", "0.1.4"),
            "build/crow/crow-ui/0.1.4/crow-ui-0.1.4.aar",
            "build/crow/crow-ui/0.1.5/crow-ui-0.1.5.aar",
            "build/crow/crow-ui/0.1.4/crow-ui-0.1.4.pom.asc",
            "build/crow/crow-ui/maven-metadata.xml",
            pom("build/crow", "crow-ui", "0.1.6-SNAPSHOT"),
            "index.html",
        ]
        self.assertEqual({("build/crow", "crow-ui"): ["0.1.4"]}, mm.versions_by_artifact(keys))

    def test_command_reads_an_s3_listing_and_writes_plugin_markers_and_checksums(self):
        keys = [
            pom("build/crow", "crow-ui", "0.1.4"),
            pom("build/crow/app", "build.crow.app.gradle.plugin", "0.1.4"),
        ]
        listing = "".join(f"2026-12-18 05:04:17       1234 {k}\n" for k in keys)
        with tempfile.TemporaryDirectory() as out:
            self.run_command(listing, out, 0)
            directory = Path(out, "build/crow/app/build.crow.app.gradle.plugin")
            body = (directory / "maven-metadata.xml").read_bytes()
            self.assertEqual("build.crow.app", ET.fromstring(body).findtext("groupId"))
            self.assertEqual(
                hashlib.sha1(body).hexdigest(),
                (directory / "maven-metadata.xml.sha1").read_text(),
            )

    def test_command_refuses_an_empty_listing(self):
        with tempfile.TemporaryDirectory() as out:
            self.run_command("", out, 1)

    def run_command(self, listing, out, expected):
        script = Path(__file__).with_name("maven_metadata.py")
        done = subprocess.run(
            [sys.executable, script, out], input=listing, text=True, capture_output=True
        )
        self.assertEqual(expected, done.returncode, done.stderr)


if __name__ == "__main__":
    unittest.main()
