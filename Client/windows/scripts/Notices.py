"""Collect redistribution notices from the Go, NuGet and RNNoise build inputs."""
from hashlib import sha256
import json
from pathlib import Path
import re
import runpy
import subprocess
import sys
from xml.etree import ElementTree as XML

ROOT = Path(__file__).resolve().parents[3]
LICENSE_NAME = re.compile(
    r"(?:licen[cs]e|notice|copying|copyright|patents|unlicense|third[-_ ]?party(?:[-_ ]?notices)?)"
    r"(?:[-_][a-z0-9_-]+)?(?:\.(?:txt|md|rst))?", re.I)
WINDOWS_SDK = "Microsoft.Windows.SDK.NET.Ref"
COMMENT = re.compile(r"(?:^//[^\n]*(?:\n|\Z))+|^/\*.*?\*/", re.M | re.S)


def licenses(folder):
    return sorted(p for p in folder.iterdir() if p.is_file() and LICENSE_NAME.fullmatch(p.name))


def document(path, root):
    data = path.read_bytes()
    encoding = "utf-16" if data.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8-sig"
    label = path.relative_to(root).as_posix() if path.is_relative_to(root) else path.name
    return label, data.decode(encoding).replace("\r\n", "\n").strip()


def go_headers(path, root):
    # Some compiled files carry their own full grant (e.g. generated
    # protobuf types and LiveKit's adapted rate limiter).
    with path.open("rb") as source:
        head = source.read(16384).decode("utf-8", errors="ignore").replace("\r\n", "\n")
    for match in COMMENT.finditer(head.partition("\npackage ")[0]):
        block = match.group().strip()
        if ("Permission is hereby granted" in block or "Redistribution and use in source" in block
                or "SPDX-License-Identifier: BSD-3-Clause" in block):
            yield path.relative_to(root).as_posix(), re.sub(r"^// ?", "", block, flags=re.M)


def go_packages(modfile):
    env = json.loads(subprocess.check_output(["go", "env", "-json", "GOROOT", "GOVERSION"], cwd=ROOT))
    goroot = Path(env["GOROOT"])
    rows = subprocess.check_output(["go", "list", "-modfile=" + str(modfile), "-deps", "-f",
        '{{if .Module}}{{.Module.Path}}|{{.Module.Version}}|{{.Module.Dir}}{{else}}std||{{end}}'
        '|{{.Dir}}|{{join .GoFiles ","}}|{{join .SFiles ","}}', "./Client/windows/engine"],
        cwd=ROOT, encoding="utf-8")
    modules = {}
    for row in rows.splitlines():
        name, version, root, directory, go, asm = row.split("|")
        if version or name == "std":
            modules.setdefault((name, version, root), []).append((Path(directory), go, asm))
    for (name, version, root), packages in sorted(modules.items()):
        base = Path(root) if root else goroot
        package = name + " " + version
        if name == "std":
            package = "Go standard library " + env["GOVERSION"]
        elif name == "github.com/livekit/server-sdk-go/v2":
            package += " (Chirp changes to engine.go, localparticipant.go and transport.go for V6 signaling, cancellation, UDP and statistics)"
        paths = licenses(base)
        if name == "std" and not (base / "LICENSE").is_file() and base.name == "libexec":
            paths.append(base.parent / "LICENSE")
        if not any(p.name.lower().startswith(("licen", "copying", "unlicense")) for p in paths):
            raise ValueError(f"Missing module license for {package}")
        # Walk only the compiled packages and their parents. The root NOTICE
        # does not include e.g. LiveKit's pkg/samplebuilder/NOTICE.
        folders, headers = set(), []
        for folder, go, asm in sorted(packages):
            for file in filter(None, (go + "," + asm).split(",")):
                headers.extend(go_headers(folder / file, base))
            if name == "std" and not folder.is_relative_to(base / "src/vendor"):
                continue
            while folder != base and folder.is_relative_to(base) and folder not in folders:
                folders.add(folder)
                paths.extend(licenses(folder))
                folder = folder.parent
        yield package, [document(p, base) for p in paths] + headers


def dotnet_packages(assets):
    data = json.loads(assets.read_text(encoding="utf-8-sig"))
    roots = [Path(p) for p in data["packageFolders"]]
    packages = {name: lib["path"] for name, lib in data["libraries"].items()
                if lib["type"] == "package" and ".BuildTools" not in name}
    for framework in data["project"]["frameworks"].values():
        for dep in framework.get("downloadDependencies", []):
            if dep["name"] in ("Microsoft.NETCore.App.Runtime.win-x64", WINDOWS_SDK):
                version = dep["version"].strip("[]").split(",")[0].strip()
                key = dep["name"] + "/" + version
                packages[key] = key.lower()
    for name, relative in sorted(packages.items()):
        folder = next(root / relative for root in roots if (root / relative).is_dir())
        files = licenses(folder)
        entries = data["libraries"].get(name, {}).get("files", [])
        for entry in entries:
            if "/" in entry and LICENSE_NAME.fullmatch(Path(entry).name):
                path = (folder / entry).resolve()
                if not path.is_relative_to(folder.resolve()):
                    raise ValueError(f"Invalid notice path for {name}")
                files.append(path)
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
        if name.startswith("ZXing.Net/"):
            # The NuGet archive has only an Apache-2.0 expression. The shipped
            # PDF417 encoder also carries ZXing's Barcode4J attribution.
            files.append(ROOT / "Client/windows/Licenses/Barcode4J.txt")
        documents = [document(p, folder) for p in files]
        if name.startswith(WINDOWS_SDK + "/"):
            # The targeting pack supplies a runtime assembly but its nuspec
            # links only to the Windows SDK terms. Attribute C#/WinRT separately.
            runtime = XML.parse(folder / "data/RuntimeList.xml").find(".//File[@AssemblyName='WinRT.Runtime']")
            if runtime is None or not (folder / runtime.attrib["Path"]).is_file() or not info.findtext("{*}licenseUrl"):
                raise ValueError(f"Review C#/WinRT runtime for {name}")
            yield name + " " + details + " (Microsoft.Windows.SDK.NET.dll)", documents
            title = "C#/WinRT (WinRT.Runtime.dll " + runtime.attrib["FileVersion"] + ")"
            yield title + " Copyright (c) Microsoft Corporation. [MIT] https://github.com/microsoft/CsWinRT", [
                document(ROOT / "Client/windows/Licenses/MIT.txt", folder)]
            continue
        if not (license_node is not None and license_node.get("type") == "file") and not any(
                p.name.lower().startswith(("licen", "copying", "mit.", "naudio.", "apache-")) for p in files):
            raise ValueError(f"Missing NuGet license text for {name}")
        yield " ".join((name + " " + details).split()), documents
        if name.startswith("Microsoft.Web.WebView2/") and any(f.endswith("/Microsoft.Web.WebView2.Core.Projection.dll") for f in entries):
            yield name.replace("WebView2/", "WebView2.Core.Projection/") + " (from " + name + ")", documents


def rnnoise_packages(folder):
    source = folder / "Sources/CRNNoise"
    documents = [document(folder / "COPYING", folder)]
    # COPYING alone omits individual notices for the FFT, LPC, RNN and
    # denoiser. Preserve the copyright and terms from the pinned sources.
    for path in sorted(source.rglob("*")):
        if path.suffix not in (".c", ".h"):
            continue
        with path.open(encoding="utf-8") as file:
            block = re.match(r"(?:\s*/\*.*?\*/)+", file.read(8192), re.S)
        if block and "copyright" in block[0].lower():
            documents.append((path.relative_to(source).as_posix(), block[0].strip()))
    for expected in ("denoise.c", "kiss_fft.c", "rnn.c"):
        if not any(label == expected and "Redistributions in binary form" in text for label, text in documents):
            raise ValueError(f"Missing RNNoise source notice for {expected}")
    pins = runpy.run_path(str(ROOT / "scripts/prepare-rnnoise.py"))
    name = f"RNNoise {pins['VERSION']} (model {pins['MODEL_VERSION']}, including Kiss FFT)"
    yield name + ". Chirp modifies model loading and platform support.", documents


def write(packages, target):
    texts, lines = {}, []
    for name, documents in packages:
        if not documents and not name.startswith(WINDOWS_SDK + "/"):
            raise ValueError(f"Missing notices for {name}")
        lines.append(name)
        for label, content in documents:
            content = content.strip()
            if not content:
                raise ValueError(f"Empty notice for {name}: {label}")
            digest = sha256(content.encode()).hexdigest()[:16]
            texts[digest] = content
            lines.append(f"  {label}: {digest}")
    for digest, content in sorted(texts.items()):
        lines.extend(["", "=" * 72, digest, "", content])
    target.write_text("\n".join(lines) + "\n", encoding="utf-8")


def verify_go(binary, notices):
    build = json.loads(subprocess.check_output(["go", "version", "-m", "-json", binary], cwd=ROOT))
    required = {p["Path"] + " " + p["Version"] for p in build["Deps"]}
    required.add("Go standard library " + build["GoVersion"])
    index = notices.read_text(encoding="utf-8").partition("\n\n")[0].splitlines()
    listed = {line.partition(" (")[0] for line in index if not line.startswith(" ")}
    if missing := required - listed:
        raise ValueError(f"Missing notices for linked Go dependencies: {sorted(missing)}")
    print(f"Verified {len(required) - 1} linked Go modules and {build['GoVersion']}")


if __name__ == "__main__":
    mode, source, out, *extra = sys.argv[1:]
    packages = {"go": go_packages, "dotnet": dotnet_packages, "rnnoise": rnnoise_packages}[mode]
    write(packages(Path(source)), Path(out))
    if mode == "go" and extra:
        verify_go(Path(extra[0]).resolve(), Path(out))
