"""Exercise notice collection without downloading packages or building binaries."""
import json
from pathlib import Path
import runpy
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

scripts = Path(__file__).resolve().parents[1] / "scripts"
notices = runpy.run_path(str(scripts / "Notices.py"))


class Notices(unittest.TestCase):
    def setUp(self):
        root = TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.root = Path(root.name)

    def put(self, name, text):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        return path

    def test_compiled_go_subpackages(self):
        self.put("LICENSE", "Module terms")
        self.put("THIRD_PARTY", "Additional terms")
        self.put("license_test.go", "package example")
        self.put("pkg/samplebuilder/NOTICE", "Original attribution")
        self.put("other/NOTICE", "Unused package")
        src = self.put("pkg/samplebuilder/child/code.go",
                       "// Copyright Example\n// Permission is hereby granted to use this file.\n"
                       "// Original project URL\npackage child\n")
        env = json.dumps({"GOROOT": str(self.root), "GOVERSION": "go1.27"})
        row = f"example.org/sdk|v1.0.0|{self.root}|{src.parent}|{src.name}|"
        with patch("subprocess.check_output", side_effect=[env, row]):
            [(name, docs)] = notices["go_packages"](self.root / "windows.mod")
        self.assertEqual(name, "example.org/sdk v1.0.0")
        self.assertEqual(set(dict(docs)), {"LICENSE", "THIRD_PARTY", "pkg/samplebuilder/NOTICE",
                                           "pkg/samplebuilder/child/code.go"})
        self.assertIn("Copyright Example", dict(docs)["pkg/samplebuilder/child/code.go"])
        self.assertTrue(dict(docs)["pkg/samplebuilder/child/code.go"].endswith("Original project URL"))

    def test_nuget_notice_alone_is_not_a_license(self):
        self.put("example/example.nuspec", "<package><metadata><authors>Example</authors></metadata></package>")
        self.put("example/NOTICE", "Attribution")
        assets = self.put("project.assets.json", json.dumps({
            "packageFolders": {str(self.root): {}}, "project": {"frameworks": {}},
            "libraries": {"Example/1": {"path": "example", "type": "package"}},
        }))
        with self.assertRaisesRegex(ValueError, "Missing NuGet license text"):
            list(notices["dotnet_packages"](assets))

    def test_empty_license_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "Empty notice"):
            notices["write"]([("Example/1", [("LICENSE", "\n")])], self.root / "out.txt")


if __name__ == "__main__":
    unittest.main()
