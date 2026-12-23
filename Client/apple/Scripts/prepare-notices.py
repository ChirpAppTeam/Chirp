#!/usr/bin/env python3
"""Collect the source and binary package notices displayed in About Chirp."""
import argparse
import json
from pathlib import Path
import runpy
import subprocess

APPLE = Path(__file__).resolve().parents[1]
ROOT = APPLE.parents[1]
RESOURCES = APPLE / "Shared/Resources"
RESOLVED = APPLE / "Chirp.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved"
SDK = runpy.run_path(str(ROOT / "scripts/prepare-livekit-swift.py"))
SWIFT = {
    "swift-nio": ["LICENSE.txt", "NOTICE.txt", "Sources/CNIOLLHTTP/LICENSE"],
    "swift-nio-http2": ["LICENSE.txt", "NOTICE.txt"],
    "swift-atomics": ["LICENSE.txt"],
    "swift-collections": ["LICENSE.txt"],
    "swift-system": ["LICENSE.txt"],
}
MEDIA = {"livekit-ffi-xcframework": ["LICENSE"], "webrtc-xcframework": ["LICENSE"]}


class Notices:
    def __init__(self):
        self.components = []
        self.texts = {}

    def add(self, name, source, root, files):
        self.components += [name, source]
        for file in files:
            text = (root / file).read_text(encoding="utf-8")
            if not text.strip():
                raise ValueError(f"Empty notice: {file}")
            text = "\n".join(line.rstrip() for line in text.strip().splitlines())
            number = self.texts.setdefault(text, len(self.texts) + 1)
            self.components.append(f"  [{number}] {file}")
        self.components.append("")

    def content(self):
        lines = self.components.copy()
        for text, number in self.texts.items():
            lines += [f"[{number}] " + "─" * 36, text, ""]
        return "\n".join(lines)


def collect(packages):
    pins = {pin["identity"]: pin for pin in json.loads(RESOLVED.read_text())["pins"]}
    if pins.keys() != SWIFT.keys() | MEDIA.keys():
        raise ValueError("Review the list of dependencies in Package.resolved")

    def dependencies(names):
        result = Notices()
        for name, files in names.items():
            path = packages / "checkouts" / name
            revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=path, text=True).strip()
            pin = pins[name]
            if revision != pin["state"]["revision"]:
                raise ValueError(f"{name} differs from Package.resolved")
            result.add(name + " " + pin["state"]["version"], pin["location"], path, files)
        return result

    media = dependencies(MEDIA)
    version = SDK["VERSION"]
    sdk = APPLE / "Vendor" / f"client-sdk-swift-{version}"
    media.add(f"LiveKit Swift SDK {version} (modified for Chirp) and nanopb",
              f"https://github.com/livekit/client-sdk-swift/tree/{version}", sdk,
              ["LICENSE", "NOTICE", "Sources/CLiveKitProto/LICENSE-nanopb.txt"])
    media.add("LiveKitWebRTC " + pins["webrtc-xcframework"]["state"]["version"],
              pins["webrtc-xcframework"]["location"],
              packages / "artifacts/webrtc-xcframework/LiveKitWebRTC/LiveKitWebRTC.xcframework", ["LICENSE"])
    for prefix, names in (("webrtc", ["LICENSE", "AUTHORS", "PATENTS"]), ("abseil", ["LICENSE", "AUTHORS"])):
        repo, revision, _ = SDK[prefix.upper()]
        media.add(f"{repo} headers", f"https://github.com/{repo}/tree/{revision}",
                  sdk / "Sources/ChirpVoiceReceiver/webrtc-headers", [f"{prefix}-{name}" for name in names])
    return {"MediaNotices.txt": media.content(), "SwiftNotices.txt": dependencies(SWIFT).content()}


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--packages", type=Path, default=ROOT / ".build/apple-packages")
    cli.add_argument("--check", action="store_true", help="fail on outdated notices without rewriting them")
    args = cli.parse_args()
    for filename, content in collect(args.packages).items():
        target = RESOURCES / filename
        if args.check:
            if not target.is_file() or target.read_text(encoding="utf-8") != content:
                raise SystemExit(f"Run {Path(__file__).name} to update {filename}")
        else:
            target.write_text(content, encoding="utf-8")
        print(filename, len(content.encode()), "bytes")
