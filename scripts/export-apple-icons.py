#!/usr/bin/env python3
"""从 Chirp Salt 图标包导入 Apple 资源，保留设计稿的逐尺寸修订和外观变体。"""

import argparse
import hashlib
import json
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile


CLIENT = Path(__file__).resolve().parents[1] / "Client"
APPLE = CLIENT / "apple"
ROOT = "Chirp-Salt-Icon-Pack/"


def document_icon(kind, read_verified):
    # Finder misreads the pack's prebuilt 16 and 32 pt entries on macOS.
    # Let iconutil encode the original, individually drawn PNGs for each size.
    with TemporaryDirectory() as tmp:
        icons = Path(tmp) / f"Chirp{kind}.iconset"
        icons.mkdir()
        for size in (16, 32, 128, 256, 512):
            for scale in ("", "@2x"):
                name = f"icon_{size}x{size}{scale}.png"
                (icons / name).write_bytes(read_verified(f"Documents/macOS/{icons.name}/{name}"))
        output = icons.with_suffix(".icns")
        subprocess.run(["iconutil", "-c", "icns", "-o", output, icons], check=True)
        return output.read_bytes()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path, help="Chirp-Salt-Icon-Pack-v1.0.1.zip")
    args = parser.parse_args()
    files = {
        "macOS/Chirp.icns": CLIENT / "Branding/Chirp-macOS.icns",
        "Masters/Chirp-macOS-1024.png": CLIENT / "Branding/chirp-macos-master.png",
    }
    for kind in ("Key", "Log"):
        # Both the system icon and Quick Look supply their own page around the badge.
        badge = f"Chirp{kind}Badge"
        catalog = "Documents/System-Composition/ChirpDocuments.xcassets"
        files[f"{catalog}/{badge}.iconset/icon_256x256.png"] = APPLE / "iOS" / f"{badge}.png"

    with ZipFile(args.archive) as archive:
        sums = {name: digest for digest, name in (
            line.split(maxsplit=1) for line in archive.read(ROOT + "SHA256SUMS.txt").decode().splitlines()
        )}
        for directory, target in (
            ("iOS/Modern/Chirp-iOS.xcassets/AppIcon.appiconset", "iOS/Assets.xcassets/AppIcon.appiconset"),
            ("macOS/Chirp-macOS.xcassets/AppIcon.appiconset", "macOS/Assets.xcassets/AppIcon.appiconset"),
            ("macOS/Chirp-macOS.xcassets/ChirpStatusTemplate.imageset", "macOS/Assets.xcassets/ChirpStatusTemplate.imageset"),
            ("Shared/Chirp-Brand.xcassets/ChirpBrandMark.imageset", "Shared/Brand.xcassets/ChirpBrandMark.imageset"),
        ):
            manifest = directory + "/Contents.json"
            files[manifest] = APPLE / target / "Contents.json"
            for image in json.loads(archive.read(ROOT + manifest))["images"]:
                name = image["filename"]
                if Path(name).name != name or not name.endswith(".png"):
                    raise ValueError(name)
                files[directory + "/" + name] = APPLE / target / name

        def read_verified(source):
            data = archive.read(ROOT + source)
            if hashlib.sha256(data).hexdigest() != sums[source]:
                raise ValueError(f"校验失败，未更新资源 {source}")
            return data

        verified = {target: read_verified(source) for source, target in files.items()}
        for kind in ("Key", "Log"):
            verified[APPLE / "macOS" / f"Chirp{kind}.icns"] = document_icon(kind, read_verified)
        for target, data in verified.items():
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
    print(f"已导入 {len(verified)} 个 Apple 图标资源文件。")


if __name__ == "__main__":
    main()
