"""Release checks with synthetic PE headers. No compiler or system DLLs needed."""
from hashlib import sha256
from pathlib import Path, PureWindowsPath
import json
import runpy
import struct
from tempfile import TemporaryDirectory
import unittest

WINDOWS = Path(__file__).resolve().parents[1]
payload = runpy.run_path(str(WINDOWS / "scripts/Check-Payload.py"))


def image(machine=0x8664, dependency="kernel32.dll", exports=()):
    data = bytearray(4096)
    data[:2] = b"MZ"
    struct.pack_into("<I", data, 60, 0x80)
    struct.pack_into("<4sHH12xH", data, 0x80, b"PE\0\0", machine, 1, 240)
    struct.pack_into("<H", data, 0x98, 0x20B)
    # One import and a null descriptor in a mapped section.
    struct.pack_into("<II", data, 0x98 + 120, 4096, 40)
    struct.pack_into("<III", data, 0x98 + 240 + 12, 4096, 3584, 512)
    struct.pack_into("<I", data, 512 + 12, 4096 + 40)
    name = dependency.encode("ascii")
    data[552:552 + len(name)] = name
    if exports:
        struct.pack_into("<II", data, 0x98 + 112, 4096 + 128, 2048)
        struct.pack_into("<I4xI", data, 512 + 128 + 24, len(exports), 4096 + 176)
        pos = 176 + len(exports) * 4
        for i, symbol in enumerate(sorted(exports)):
            struct.pack_into("<I", data, 512 + 176 + i * 4, 4096 + pos)
            address = 512 + pos
            value = symbol.encode("ascii")
            data[address:address + len(value)] = value
            pos += len(value) + 1
    return data


class ReleaseFiles(unittest.TestCase):
    def setUp(self):
        root = TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.folder = Path(root.name)
        self.exports = payload["required_exports"]()
        for row in (WINDOWS / "installer/payload.txt").read_text().splitlines():
            path = self.folder.joinpath(*PureWindowsPath(row).parts)
            path.parent.mkdir(exist_ok=True, parents=True)
            relative = path.relative_to(self.folder)
            if relative.parts[:2] == ("Assets", "Sounds"):
                path.write_bytes((WINDOWS.parent / "VoiceFiles" / relative.relative_to("Assets/Sounds")).read_bytes())
            elif relative.parts[0] == "Assets":
                path.write_bytes((WINDOWS / "Chirp" / relative).read_bytes())
            else:
                path.write_bytes(image(exports=self.exports.get(path.name.lower())))

        self.config = self.folder / "Chirp.runtimeconfig.json"
        self.deps = self.folder / "Chirp.deps.json"
        self.config.write_text(json.dumps({"runtimeOptions": {
            "tfm": "net11.0", "includedFrameworks": [{"name": "Microsoft.NETCore.App", "version": "11.0.0"}],
        }}), encoding="utf-8")
        target = ".NETCoreApp,Version=v11.0/win-x64"
        self.deps.write_text(json.dumps({
            "runtimeTarget": {"name": target}, "targets": {target: {
                "Chirp/1.0.0": {}, "runtimepack.Test.Runtime/2.0": {}, "Test.Package/1.2": {}}},
        }), encoding="utf-8")
        digest = sha256(b"fixture").hexdigest()[:16]
        for path in (self.folder / "Licenses").glob("*.txt"):
            path.write_text(f"Test.Runtime/2.0\n  LICENSE: {digest}\nTest.Package/1.2\n  LICENSE: {digest}\n\n"
                            + "=" * 72 + f"\n{digest}\n\nfixture\n", encoding="utf-8")

    def test_runtime_notice_version(self):
        path = self.folder / "Licenses/DotNet.txt"
        path.write_text(path.read_text().replace("Test.Runtime/2.0", "Test.Runtime/1.0"))
        with self.assertRaisesRegex(ValueError, "Test.Runtime/2.0"):
            payload["check"](self.folder)

    def test_missing_license_text(self):
        for name in ("DotNet", "Rust", "Go", "RNNoise"):
            path = self.folder / "Licenses" / (name + ".txt")
            original = path.read_text()
            with self.subTest(name=name):
                path.write_text(original.partition("\n\n")[0])
                with self.assertRaisesRegex(ValueError, "Incomplete license index"):
                    payload["check"](self.folder)
                path.write_text(original.replace("fixture", "truncated"))
                with self.assertRaisesRegex(ValueError, "Invalid license text"):
                    payload["check"](self.folder)
                path.write_text(original)

    def test_upgrade_directories(self):
        # An upgrade can reuse every directory and replace the uninstall log.
        (self.folder / "zh-CN").mkdir(exist_ok=True)
        rows = payload["installer_dirs"](self.folder).splitlines()
        dirs = [p.relative_to(self.folder) for p in self.folder.rglob("*") if p.is_dir()]
        self.assertEqual(len(rows), len(dirs) + 1)
        self.assertEqual(rows[0], 'Name: "{app}"; Flags: uninsalwaysuninstall')
        for path in dirs:
            row = f'Name: "{{app}}\\{PureWindowsPath(path)}"; Flags: uninsalwaysuninstall'
            self.assertIn(row, rows)
            if len(path.parts) > 1:
                parent = f'Name: "{{app}}\\{PureWindowsPath(path.parent)}"; Flags: uninsalwaysuninstall'
                self.assertLess(rows.index(parent), rows.index(row))

    def test_no_setup_constants_in_directory_names(self):
        (self.folder / "{userdocs}").mkdir()
        with self.assertRaisesRegex(ValueError, "directory"):
            payload["installer_dirs"](self.folder)

    def test_retired_sdk_excludes_current_files(self):
        cleanup = payload["retired_sdk_files"](self.folder)
        self.assertIn("RemoveRetiredSdkFile('onnxruntime.dll', '", cleanup)
        self.assertIn("RemoveRetiredSdkFile('Microsoft.Windows.Search.dll', '", cleanup)
        self.assertNotIn("coreclr.dll", cleanup)
        (self.folder / "Microsoft.Windows.Search.dll").write_bytes(image())
        self.assertNotIn("Microsoft.Windows.Search.dll", payload["retired_sdk_files"](self.folder))

    def test_framework_dependent_publish(self):
        for name in ("framework", "frameworks"):
            with self.subTest(name=name):
                self.config.write_text(json.dumps({"runtimeOptions": {"tfm": "net11.0", name: {}}}), encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "self-contained"):
                    payload["check"](self.folder)

    def test_no_bundled_core_runtime(self):
        self.config.write_text(json.dumps({"runtimeOptions": {"tfm": "net11.0"}}))
        with self.assertRaisesRegex(ValueError, "self-contained"):
            payload["check"](self.folder)

    def test_json_reflection_disabled(self):
        config = json.loads(self.config.read_text())
        config["runtimeOptions"]["configProperties"] = {
            "System.Text.Json.JsonSerializer.IsReflectionEnabledByDefault": False,
        }
        self.config.write_text(json.dumps(config))
        with self.assertRaisesRegex(ValueError, "JSON reflection"):
            payload["check"](self.folder)

    def test_unused_windows_ml_runtime(self):
        for name in ("onnxruntime.dll", "DirectML.dll"):
            with self.subTest(name=name):
                extra = self.folder / name
                extra.write_bytes(image())
                with self.assertRaisesRegex(ValueError, name):
                    payload["check"](self.folder)
                extra.unlink()

    def test_missing_runtime_target(self):
        self.deps.write_text('{"runtimeTarget":{"name":"other/win-x64"},"targets":{}}', encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "win-x64"):
            payload["check"](self.folder)

    def test_missing_projection(self):
        (self.folder / "Microsoft.WinUI.dll").unlink()
        with self.assertRaisesRegex(ValueError, "Microsoft.WinUI.dll"):
            payload["check"](self.folder)

    def test_release_runtime(self):
        (self.folder / "Chirp.Protocol.exe").write_bytes(image(dependency="VCRUNTIME140.dll"))
        payload["check"](self.folder)

    def test_wrong_architecture(self):
        (self.folder / "chirp_windows_audio.dll").write_bytes(image(machine=0x14C))
        with self.assertRaisesRegex(ValueError, "not an x64"):
            payload["check"](self.folder)

    def test_missing_transitive_runtime(self):
        (self.folder / "msvcp140.dll").write_bytes(image(dependency="MSVCP140_ATOMIC_WAIT.dll"))
        with self.assertRaisesRegex(ValueError, "requires msvcp140_atomic_wait.dll"):
            payload["check"](self.folder)

    def test_damaged_import_table(self):
        data = image(exports=self.exports["opus.dll"])
        struct.pack_into("<I", data, 512 + 12, 0x400000)
        (self.folder / "opus.dll").write_bytes(data)
        with self.assertRaisesRegex(ValueError, "out-of-range"):
            payload["check"](self.folder)

    def test_missing_exports(self):
        names = self.exports["chirp_mls_native.dll"] - {"chirp_voice_frame"}
        (self.folder / "chirp_mls_native.dll").write_bytes(image(exports=names))
        with self.assertRaisesRegex(ValueError, "missing exports: chirp_voice_frame"):
            payload["check"](self.folder)

    def test_missing_resource(self):
        (self.folder / "Chirp.pri").unlink()
        with self.assertRaisesRegex(ValueError, "Chirp.pri"):
            payload["check"](self.folder)

    def test_missing_invitation_sound(self):
        (self.folder / "Sounds/VerificationNeeded.m4a").unlink()
        with self.assertRaisesRegex(ValueError, "VerificationNeeded.m4a"):
            payload["check"](self.folder)

    def test_wrong_icon(self):
        (self.folder / "Assets/Tray.ico").write_bytes(b"other")
        with self.assertRaisesRegex(ValueError, "Tray.ico"):
            payload["check"](self.folder)

    def test_changed_illustration(self):
        (self.folder / "Assets/Art/Gulls.png").write_bytes(b"wrong image")
        with self.assertRaisesRegex(ValueError, "Gulls.png"):
            payload["check"](self.folder)

    def test_room_sounds(self):
        for lang in ("CN", "EN"):
            for cue in ("Join", "Left", "Warning", "SecurityRestored"):
                name = f"{cue}{lang}.mp3"
                path = self.folder / "Assets/Sounds" / lang / name
                original = path.read_bytes()
                with self.subTest(name=name, fault="missing"):
                    path.unlink()
                    with self.assertRaisesRegex(ValueError, rf"Missing release file: Assets\\Sounds\\{lang}\\{name}"):
                        payload["check"](self.folder)
                with self.subTest(name=name, fault="one changed byte"):
                    path.write_bytes(original[:-1] + bytes([original[-1] ^ 1]))
                    with self.assertRaisesRegex(ValueError, f"Published asset changed: Sounds/{lang}/{name}"):
                        payload["check"](self.folder)
                path.write_bytes(original)


if __name__ == "__main__":
    unittest.main()
