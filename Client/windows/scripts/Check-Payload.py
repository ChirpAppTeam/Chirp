"""Check native release inputs before invoking Inno Setup. No Windows SDK required."""
import argparse
from hashlib import sha256
from pathlib import Path, PureWindowsPath
import json
import re
import struct
import stat

WINDOWS = Path(__file__).resolve().parents[1]
NATIVE = (
    "Chirp.exe", "Chirp.Protocol.exe", "chirp_mls_native.dll", "chirp_windows_audio.dll",
    "Chirp.RNNoise.dll", "opus.dll", "coreclr.dll", "hostpolicy.dll", "hostfxr.dll",
    "Microsoft.UI.Xaml.dll", "vcruntime140.dll", "vcruntime140_1.dll", "msvcp140.dll",
)
CRT = re.compile(r"(?:msvcp|concrt|vccorlib|vcruntime|vcomp)14\d(?:_\w+)?\.dll", re.I)


def required_exports():
    protocol = (WINDOWS / "engine/abi_windows.go").read_text(encoding="utf-8")
    audio = (WINDOWS / "Chirp/AudioService.cs").read_text(encoding="utf-8")
    names = {
        "chirp_mls_native.dll": set(re.findall(r'api\["(chirp_\w+)"\]', protocol)),
        "chirp_windows_audio.dll": set(re.findall(r'extern \w+ (chirp_aec_\w+)\(', audio)),
        "chirp.rnnoise.dll": set(re.findall(r'extern \w+ (rnnoise_\w+)\(', audio)),
        "opus.dll": {"opus_encoder_create", "opus_encoder_destroy", "opus_encode", "opus_encoder_ctl",
                     "opus_decoder_create", "opus_decoder_destroy", "opus_decode"},
    }
    if not all(names.values()):
        raise ValueError("Missing native call declarations")
    return names


def native_imports(path, expected=frozenset()):
    """Check the exports used by the app and return PE32+ AMD64 imports."""
    data = path.read_bytes()
    if data[:2] != b"MZ":
        raise ValueError(f"{path.name} has no DOS header")
    pe, = struct.unpack_from("<I", data, 60)
    signature, machine, count, size = struct.unpack_from("<4sHH12xH", data, pe)
    header = pe + 24
    if signature != b"PE\0\0" or machine != 0x8664 or struct.unpack_from("<H", data, header)[0] != 0x20B:
        raise ValueError(f"{path.name} is not an x64 release binary")
    if not 1 <= count <= 96 or size < 128:
        raise ValueError(f"{path.name} has an invalid optional header")
    sections = [struct.unpack_from("<III", data, header + size + 40 * i + 12) for i in range(count)]

    def offset(rva):
        for start, length, raw in sections:
            if start <= rva < start + length:
                return raw + rva - start
        raise ValueError(f"{path.name} has an out-of-range import address")

    def ascii_name(rva):
        start = offset(rva)
        end = data.index(b"\0", start, start + 512)
        return data[start:end].decode("ascii")

    if expected:
        exports, extent = struct.unpack_from("<II", data, header + 112)
        if not exports or extent < 40:
            raise ValueError(f"{path.name} has no export directory")
        total, pointers = struct.unpack_from("<I4xI", data, offset(exports) + 24)
        if not 1 <= total <= 65536:
            raise ValueError(f"{path.name} has an invalid export name count")
        names = {ascii_name(struct.unpack_from("<I", data, offset(pointers + 4 * i))[0]) for i in range(total)}
        missing = expected.difference(names)
        if missing:
            raise ValueError(f"{path.name} is missing exports: {', '.join(sorted(missing))}")

    imports = set()
    table, length = struct.unpack_from("<II", data, header + 120)
    if not table and not length:
        return imports
    for i in range(0, min(length, 20 * 4096), 20):
        name, = struct.unpack_from("<I", data, offset(table + i) + 12)
        if not name:
            return imports
        imports.add(ascii_name(name).lower())
    raise ValueError(f"{path.name} has an unterminated import table")


def check_resources(folder):
    manifest = (WINDOWS / "installer/payload.txt").read_text(encoding="utf-8-sig").splitlines()
    if len(set(row.casefold() for row in manifest)) != len(manifest) or not set(NATIVE).issubset(manifest):
        raise ValueError("Invalid installer payload manifest")
    for row in manifest:
        path = PureWindowsPath(row)
        if not row or path.anchor or ".." in path.parts:
            raise ValueError("Invalid relative release path")
        item = folder.joinpath(*path.parts)
        if item.is_symlink() or not item.is_file() or item.stat().st_size == 0:
            raise ValueError(f"Missing release file: {row}")
    for row in (WINDOWS / "tests/assets.sha256").read_text(encoding="utf-8-sig").splitlines():
        digest, name = row.split("  ")
        if sha256((folder / "Assets" / name).read_bytes()).hexdigest() != digest:
            raise ValueError(f"Published asset changed: {name}")


def check_runtime(folder):
    # The host resolves framework-dependent deployments from the machine
    # even if someone copied runtime DLLs beside them.
    config = json.loads((folder / "Chirp.runtimeconfig.json").read_text(encoding="utf-8-sig"))
    options = config.get("runtimeOptions", {})
    if (not options.get("tfm") or "framework" in options or "frameworks" in options or
            not any(f.get("name") == "Microsoft.NETCore.App" for f in options.get("includedFrameworks", []))):
        raise ValueError("Chirp must be a self-contained .NET deployment")
    if options.get("configProperties", {}).get("System.Text.Json.JsonSerializer.IsReflectionEnabledByDefault") is False:
        raise ValueError("Chirp requires JSON reflection for protocol messages and localized errors")
    for name in ("onnxruntime.dll", "DirectML.dll"):
        if (folder / name).exists():
            raise ValueError(f"Unexpected Windows ML dependency: {name}. Check Windows App SDK component references.")
    deps = json.loads((folder / "Chirp.deps.json").read_text(encoding="utf-8-sig"))
    target = deps.get("runtimeTarget", {}).get("name", "")
    if not target.endswith("/win-x64") or not deps.get("targets", {}).get(target):
        raise ValueError("Chirp.deps.json is missing the win-x64 runtime target")
    # Restore also downloads build tools and unused frameworks. Check what
    # actually ships, including reference assemblies and runtime packs.
    required = {key.removeprefix("runtimepack.") for key in deps["targets"][target] if not key.startswith("Chirp/")}
    index = check_notices(folder / "Licenses/DotNet.txt")
    listed = {line.split()[0] for line in index.splitlines() if line and not line.startswith(" ")}
    if missing := required - listed:
        raise ValueError(f"Missing published .NET notices: {sorted(missing)}")
    for name in ("Rust", "Go", "RNNoise"):
        check_notices(folder / "Licenses" / (name + ".txt"))
    print(f"PASS {len(required)} published .NET dependencies and all four notice indexes")


def check_notices(path):
    data = path.read_text(encoding="utf-8-sig")
    index, *sections = re.split(r"(?m)^={72}\n(?=(?:License text )?[0-9a-f]{16}\n\n)", data)
    references = set(re.findall(r"(?m)(?:: |, )([0-9a-f]{16})(?=, |$)", index))
    texts = set()
    for section in sections:
        name, _, content = section.partition("\n\n")
        digest = name.removeprefix("License text ")
        if not content.strip() or sha256(content.strip().encode()).hexdigest()[:16] != digest:
            raise ValueError(f"Invalid license text in {path.name}: {digest}")
        texts.add(digest)
    if not references or references != texts:
        raise ValueError(f"Incomplete license index in {path.name}")
    return index


def installer_dirs(folder):
    # Only emit paths from the checked publish tree. Parents must be logged
    # first so the uninstaller can remove empty children before their parents.
    rows = ['Name: "{app}"; Flags: uninsalwaysuninstall']
    for item in sorted(folder.rglob("*")):
        if item.is_symlink() or getattr(item.lstat(), "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT:
            raise ValueError(f"Linked release item: {item.name}")
        if item.is_dir():
            if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", item.name):
                raise ValueError(f"Invalid installer directory: {item.name}")
            path = PureWindowsPath(item.relative_to(folder))
            rows.append(f'Name: "{{app}}\\{path}"; Flags: uninsalwaysuninstall')
    return "\n".join(rows) + "\n"


def retired_sdk_files(folder):
    # The 2.7.0 metapackage used to ship these files. Never remove a file
    # from the new publish tree, even if a later SDK reuses an old name.
    current = {item.name.casefold() for item in folder.iterdir()}
    rows = []
    for line in (WINDOWS / "installer/retired-sdk.sha256").read_text(encoding="ascii").splitlines():
        match = re.fullmatch(r"([0-9a-f]{64})  ([A-Za-z0-9][A-Za-z0-9._-]*\.(?:dll|winmd|pri|json))", line)
        if not match:
            raise ValueError("Invalid retired SDK file entry")
        digest, name = match.groups()
        if name.casefold() not in current:
            rows.append(f"    RemoveRetiredSdkFile('{name}', '{digest}');")
    return "\n".join(rows) + "\n"


def check(folder):
    check_resources(folder)
    check_runtime(folder)
    present = {f.name.lower(): f for f in folder.iterdir() if f.is_file() and f.stat().st_size}
    required = {name.lower() for name in NATIVE}
    required.update(name for name in present if CRT.fullmatch(name))
    missing = required.difference(present)
    if missing:
        raise ValueError("Missing native release files: " + ", ".join(sorted(missing)))
    exports = required_exports()
    for name in sorted(required):
        for library in native_imports(present[name], exports.get(name)):
            if CRT.fullmatch(library) and library not in present:
                raise ValueError(f"{name} requires {library} in the release directory")
    print(f"PASS {len(required)} native x64 binaries, {sum(map(len, exports.values()))} exports, .NET, WinUI and app-local VC runtime")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--dirs", type=Path, help="Write the Inno Setup [Dirs] include outside the payload")
    parser.add_argument("--retired-sdk", type=Path, help="Write the Inno Setup upgrade cleanup include")
    args = parser.parse_args()
    check(args.folder)
    for output, render in ((args.dirs, installer_dirs), (args.retired_sdk, retired_sdk_files)):
        if output:
            if output.resolve().is_relative_to(args.folder.resolve()):
                parser.error("Keep the generated include outside the payload")
            output.write_text(render(args.folder), encoding="ascii")
