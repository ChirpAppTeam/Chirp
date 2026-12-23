#!/usr/bin/env python3
"""Keep codeless SwiftPM bundles in Resources covered by the app's resource seal.

Xcode may give SwiftPM resource bundles a development signature that exportArchive
does not replace. Apple treats codeless bundles embedded in Contents/Resources as
resources, not nested code. Run after copying them and before signing the app.
https://developer.apple.com/documentation/bundleresources/placing-content-in-a-bundle
"""

import argparse
import hashlib
import plistlib
import shutil
import sys
from pathlib import Path


BUNDLES = (
    "ChirpAudio_ChirpAudio.bundle",
    "ChirpMLS_ChirpMLS.bundle",
    "LiveKit_LiveKit.bundle",
    "swift-nio_NIOPosix.bundle",
)
# Mach-O and universal binary headers, in both byte orders and word sizes.
MACHO_MAGICS = {
    bytes.fromhex(magic)
    for magic in (
        "feedface", "cefaedfe", "feedfacf", "cffaedfe",
        "cafebabe", "bebafeca", "cafebabf", "bfbafeca",
    )
}


def descendants(directory: Path):
    # Do not use rglob: it may suppress traversal errors and miss uninspected code.
    for path in sorted(directory.iterdir()):
        if path.is_symlink():
            raise ValueError(f"Resource bundle contains a symlink: {path}")
        yield path
        if path.is_dir():
            yield from descendants(path)


def inspect_bundles(resources: Path):
    for name in BUNDLES:
        bundle = resources / name
        if bundle.is_symlink() or not bundle.is_dir():
            raise ValueError(f"Expected a regular resource bundle: {bundle}")
        files = list(descendants(bundle))
        info = plistlib.loads((bundle / "Contents/Info.plist").read_bytes())
        if info.get("CFBundlePackageType") != "BNDL" or "CFBundleExecutable" in info:
            raise ValueError(f"Resource bundle must be codeless: {bundle}")
        for path in files:
            if path.is_file():
                with path.open("rb") as stream:
                    if stream.read(4) in MACHO_MAGICS:
                        raise ValueError(f"Refusing to remove signature around Mach-O: {path}")
        yield bundle, files


def prepare(resources: Path) -> None:
    # Validate every bundle before removing any standalone signatures.
    for bundle, _ in list(inspect_bundles(resources)):
        signature = bundle / "Contents/_CodeSignature"
        if signature.exists():
            shutil.rmtree(signature)
        print(f"Prepared codeless resource bundle: {bundle.name}")


def verify(resources: Path) -> None:
    """Read the signed app without modifying it. Also run codesign --verify on the app."""
    contents = resources.parent
    seal = plistlib.loads((contents / "_CodeSignature/CodeResources").read_bytes())["files2"]
    for bundle, files in inspect_bundles(resources):
        if (bundle / "Contents/_CodeSignature").exists():
            raise ValueError(f"Unexpected standalone signature: {bundle}")
        for path in files:
            if path.is_file():
                key = path.relative_to(contents).as_posix()
                if seal.get(key, {}).get("hash2") != hashlib.sha256(path.read_bytes()).digest():
                    raise ValueError(f"Missing or mismatched app resource seal: {key}")
        print(f"Verified app resource seal: {bundle.name}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verify", action="store_true", help="check an already signed app without changing it")
    parser.add_argument("resources", type=Path, metavar="<app/Contents/Resources>")
    args = parser.parse_args()
    try:
        if args.verify:
            verify(args.resources)
        else:
            prepare(args.resources)
    except (OSError, ValueError, plistlib.InvalidFileException) as error:
        sys.exit(f"error: {error}")
