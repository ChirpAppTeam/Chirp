"""Collect redistribution notices from the exact Go and NuGet packages in this build."""
from hashlib import sha256
import json
from pathlib import Path
import subprocess
import sys
from xml.etree import ElementTree as XML

ROOT = Path(__file__).resolve().parents[3]
LICENSE_NAMES = ("license", "licence", "notice", "copying", "third-party-notices", "thirdpartynotices")


def licenses(folder):
    return sorted(p for p in folder.iterdir() if p.is_file() and p.name.lower().startswith(LICENSE_NAMES))


def go_packages(modfile):
    modules = subprocess.check_output(["go", "list", "-modfile=" + str(modfile), "-deps", "-f",
        "{{if .Module}}{{.Module.Path}}|{{.Module.Version}}|{{.Module.Dir}}{{end}}", "./Client/windows/engine"],
        cwd=ROOT, encoding="utf-8")
    for row in sorted(set(modules.splitlines()) - {""}):
        name, version, directory = row.split("|")
        if version:
            package = name + " " + version
            if name == "github.com/livekit/server-sdk-go/v2":
                package += " (Chirp changes to engine.go, localparticipant.go and transport.go for V6 signaling, cancellation, UDP and statistics)"
            yield package, licenses(Path(directory))
    goroot = Path(subprocess.check_output(["go", "env", "GOROOT"], encoding="utf-8").strip())
    license_file = goroot / "LICENSE"
    if not license_file.is_file() and goroot.name == "libexec":
        license_file = goroot.parent / "LICENSE"
    yield "Go standard library", [license_file]


def dotnet_packages(assets):
    data = json.loads(assets.read_text(encoding="utf-8-sig"))
    roots = [Path(p) for p in data["packageFolders"]]
    packages = {name: lib["path"] for name, lib in data["libraries"].items()
                if lib["type"] == "package" and ".BuildTools" not in name}
    for framework in data["project"]["frameworks"].values():
        for dep in framework.get("downloadDependencies", []):
            if dep["name"] == "Microsoft.NETCore.App.Runtime.win-x64":
                version = dep["version"].strip("[]").split(",")[0].strip()
                key = dep["name"] + "/" + version
                packages[key] = key.lower()
    for name, relative in sorted(packages.items()):
        folder = next(root / relative for root in roots if (root / relative).is_dir())
        files = licenses(folder)
        info = XML.parse(next(folder.glob("*.nuspec"))).find("{*}metadata")
        license_node = info.find("{*}license")
        details = info.findtext("{*}copyright") or info.findtext("{*}authors") or ""
        if license_node is not None and license_node.text:
            text = license_node.text.strip()
            if license_node.get("type") == "file":
                path = (folder / text).resolve()
                if not path.is_relative_to(folder.resolve()):
                    raise ValueError(f"Invalid license path for {name}")
                if path not in files:
                    files.append(path)
            elif license_node.get("type") == "expression":
                details += " [" + text + "]"
                if text == "MIT" and not any(p.name.lower().startswith("licen") for p in files):
                    if name.startswith("NAudio."):
                        files.append(ROOT / "Client/windows/Licenses/NAudio.txt")
                    else:
                        files.append(ROOT / "Client/windows/Licenses/MIT.txt")
                if text == "Apache-2.0":
                    files.append(ROOT / "Client/apple/MLS/Licenses/Apache-2.0.txt")
        elif url := info.findtext("{*}licenseUrl"):
            details += " " + url
        yield " ".join((name + " " + details).split()), files


def write(packages, target):
    texts, lines = {}, []
    for name, files in packages:
        lines.append(name)
        for path in files:
            data = path.read_bytes()
            encoding = "utf-16" if data.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8-sig"
            content = data.decode(encoding, errors="replace").replace("\r\n", "\n").strip()
            digest = sha256(content.encode()).hexdigest()[:16]
            texts[digest] = content
            lines.append(f"  {path.name}: {digest}")
    for digest, content in sorted(texts.items()):
        lines.extend(["", "=" * 72, digest, "", content])
    target.write_text("\n".join(lines) + "\n", encoding="utf-8")


if __name__ == "__main__":
    mode, source, out = sys.argv[1:]
    packages = {"go": go_packages, "dotnet": dotnet_packages}[mode]
    write(packages(Path(source)), Path(out))
