#!/usr/bin/env python3
"""Collect locked Rust dependency notices after prepare-mls downloads sources."""
import argparse
import hashlib
import html
import json
import os
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]
MODULE = ROOT / "Client/apple/MLS"

def register(texts, content):
    content = content.strip()
    if not content:
        raise ValueError("Empty Rust license text")
    key = hashlib.sha256(content.encode()).hexdigest()[:16]
    texts[key] = content
    return key


def standard_library(texts):
    # Cargo metadata excludes the statically linked standard library. Use the
    # library-only inventory from the same toolchain that built the DLLs.
    def rustc(*args):
        return subprocess.check_output(["rustc", *args], cwd=ROOT / "Client/windows", encoding="utf-8").strip()

    docs = Path(rustc("--print", "sysroot")) / "share/doc/rust"
    page = (docs / "COPYRIGHT-library.html").read_text(encoding="utf-8")
    body = page.partition("<body>")[2].partition("</body>")[0]
    if not body or "<pre>" not in body:
        raise ValueError("Review the Rust standard library notice format")
    output = ["Rust standard library — " + rustc("--version"), "Source: rustc share/doc/rust/COPYRIGHT-library.html"]
    for license_id in ("MIT", "Apache-2.0", "LLVM-exception", "BSD-2-Clause", "Unicode-3.0"):
        path = docs / "licenses" / (license_id + ".txt")
        output.append(f"{license_id}: {register(texts, path.read_text(encoding='utf-8'))}")
    # Keep every upstream attribution and deduplicate the many repeated
    # license blocks in the same index as the Cargo package licenses.
    def reference(match):
        return "License text: " + register(texts, html.unescape(match[1]))

    body = re.sub(r"<pre>(.*?)</pre>", reference, body, flags=re.S)
    for line in body.splitlines():
        text = html.unescape(re.sub(r"<[^>]+>", "", line)).strip()
        if text:
            if "<h" in line:
                output.append("")
            output.append(text)
    return output + [""]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--windows", action="store_true")
    args = parser.parse_args()
    if args.windows:
        destination = ROOT / ".build/winui-native/mls-third-party.txt"
        target = "x86_64-pc-windows-msvc"
        env = os.environ
    else:
        destination = MODULE / "Sources/ChirpMLS/Resources/ThirdPartyNotices.txt"
        target = "aarch64-apple-darwin"
        env = dict(os.environ, CARGO_HOME=str(ROOT / ".build/cargo-home"))
    manifests = [MODULE / "native/Cargo.toml"]
    if args.windows:
        manifests.append(ROOT / "Client/windows/audio/Cargo.toml")
    resolved_packages = {}
    for path in manifests:
        result = subprocess.run(["cargo", "metadata", "--locked", "--offline", "--format-version", "1",
            "--filter-platform", target, "--manifest-path", str(path)],
            env=env, check=True, encoding="utf-8", stdout=subprocess.PIPE)
        metadata = json.loads(result.stdout)
        resolved = {item["id"] for item in metadata["resolve"]["nodes"]}
        # Metadata also includes optional and test-only packages. Both the
        # Windows DLLs and Apple archive ship the normal and build graph.
        tree = subprocess.check_output(["cargo", "tree", "--locked", "--offline",
            "--manifest-path", str(path), "--target", target, "--edges", "normal,build",
            "--prefix", "none", "--format", "{p}"], env=env, encoding="utf-8")
        shipped = {tuple(line.split()[:2]) for line in tree.splitlines()}
        resolved &= {p["id"] for p in metadata["packages"] if (p["name"], "v" + p["version"]) in shipped}
        resolved_packages.update({p["id"]: p for p in metadata["packages"] if p["source"] and p["id"] in resolved})
    packages = sorted(resolved_packages.values(), key=lambda p: (p["name"], p["version"]))
    heading = "Chirp for Windows" if args.windows else "ChirpMLS"
    output = [heading + " — third-party notices", "", "These upstream dependencies are unmodified. Exact sources are listed below and pinned in Cargo.lock.", ""]
    texts = {}
    for package in packages:
        source = Path(package["manifest_path"]).parent
        licenses = sorted(p for p in source.iterdir() if p.is_file() and p.name.upper().startswith(("LICENSE", "LICENCE", "NOTICE", "COPYING")))
        if args.windows and package["license_file"]:
            path = source / package["license_file"]
            if path not in licenses:
                licenses.append(path)
        if not licenses:
            if package["name"].startswith("openmls"):
                licenses = [MODULE / "Licenses/OpenMLS-MIT.txt"]
            elif package["name"] == "sonora-aec3":
                parent = next(p for p in packages if p["name"] == "sonora" and p["version"] == package["version"])
                licenses = [Path(parent["manifest_path"]).with_name("LICENSE")]
            elif package["license"] in ("MPL-2.0", "Apache-2.0"):
                licenses = [MODULE / "Licenses" / (package["license"] + ".txt")]
            else:
                raise RuntimeError("Missing license text for " + package["name"])
        if args.windows:
            # Some crates separate the copyright holders from the grant.
            for path in [source / "COPYRIGHT", source / "UNLICENSE"]:
                if path.is_file():
                    licenses.append(path)
        references = [register(texts, path.read_text(encoding="utf-8")) for path in licenses]
        name, version = package["name"], package["version"]
        url = f"https://crates.io/api/v1/crates/{name}/{version}/download"
        if package["source"].startswith("git+"):
            repo, commit = package["source"][4:].rsplit("#", 1)
            url = repo.split("?")[0].removesuffix(".git") + "/tree/" + commit
        output += [f"{name} {version} — {package['license']}", f"Authors: {', '.join(package['authors'])}",
            f"Repository: {package['repository'] or package['homepage'] or 'see source'}",
            f"Source: {url}", "License texts: " + ", ".join(references), ""]
    if args.windows:
        output += standard_library(texts)
    for key, content in sorted(texts.items()): output += ["=" * 72, "License text " + key, "", content, ""]
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text("\n".join(line.rstrip() for line in output), encoding="utf-8")
    print(f"Prepared notices for {len(packages)} locked Rust packages")

if __name__ == "__main__":
    main()
