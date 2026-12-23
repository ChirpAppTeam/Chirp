#!/usr/bin/env python3
"""Check the Mac packaging safeguards with temporary resources and no signing keys."""

import hashlib
import os
from pathlib import Path
import plistlib
import runpy
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch


SCRIPTS = Path(__file__).resolve().parent
APPLE = SCRIPTS.parent / "Client/apple/Scripts"
bundles = runpy.run_path(str(APPLE / "prepare-macos-resource-bundles.py"))
store = runpy.run_path(str(SCRIPTS / "package-macos-store.py"))
NIO = "swift-nio_NIOPosix.bundle"


class PackagingTests(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name) / "Contents"
        self.resources = self.root / "Resources"
        self.nio = self.resources / NIO / "Contents"
        self.assertIn(NIO, bundles["BUNDLES"])
        for name in bundles["BUNDLES"]:
            directory = self.resources / name / "Contents"
            (directory / "_CodeSignature").mkdir(parents=True)
            (directory / "Info.plist").write_bytes(plistlib.dumps({"CFBundlePackageType": "BNDL"}))
        (self.nio / "Resources").mkdir()
        self.privacy = self.nio / "Resources/PrivacyInfo.xcprivacy"
        self.privacy.write_bytes(plistlib.dumps({"NSPrivacyTracking": False}))

    def test_no_signatures_removed_if_nio_contains_code(self):
        (self.nio / "unexpected").write_bytes(bytes.fromhex("cffaedfe"))
        with self.assertRaisesRegex(ValueError, "Mach-O"):
            bundles["prepare"](self.resources)
        for name in bundles["BUNDLES"]:
            self.assertTrue((self.resources / name / "Contents/_CodeSignature").exists())

    def test_nio_requires_outer_seal_and_no_standalone_signature(self):
        bundles["prepare"](self.resources)
        files = {p.relative_to(self.root).as_posix(): {"hash2": hashlib.sha256(p.read_bytes()).digest()}
                 for p in self.resources.rglob("*") if p.is_file()}
        seal = self.root / "_CodeSignature/CodeResources"
        seal.parent.mkdir()
        seal.write_bytes(plistlib.dumps({"files2": files}))
        bundles["verify"](self.resources)
        signature = self.nio / "_CodeSignature"
        signature.mkdir()
        with self.assertRaisesRegex(ValueError, "standalone signature"):
            bundles["verify"](self.resources)
        signature.rmdir()
        self.privacy.write_bytes(b"modified")
        with self.assertRaisesRegex(ValueError, "resource seal"):
            bundles["verify"](self.resources)

    def test_select_distribution_team_without_development_fallback(self):
        identities = (f'1) {"A"*40} "Apple Development: Example (1111111111)"\n'
                      f'2) {"B"*40} "Apple Distribution: Example (2222222222)"\n'
                      f'3) {"C"*40} "Apple Distribution: Example (3333333333)"\n')
        with patch("subprocess.check_output", return_value=identities), patch.dict(os.environ, clear=True):
            with self.assertRaisesRegex(SystemExit, "Multiple"):
                store["signing_team"]()
            os.environ["CHIRP_MACOS_TEAM_ID"] = "1111111111"
            with self.assertRaisesRegex(SystemExit, "No matching"):
                store["signing_team"]()
            os.environ["CHIRP_MACOS_TEAM_ID"] = "2222222222"
            self.assertEqual(store["signing_team"](), ("2222222222", {"B" * 40}))


if __name__ == "__main__":
    unittest.main()
