"""Archive Chirp and export a signed Mac App Store package locally.

Run scripts/package-apple.sh macos-store to prepare dependencies first.
Set CHIRP_MACOS_TEAM_ID when Apple Distribution identities span teams.
"""

import os
from pathlib import Path
import plistlib
import re
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / ".build"
APP_ID = "cn.youzifeile.chirp"


def signing_team():
    identities = subprocess.check_output(
        ["security", "find-identity", "-v", "-p", "codesigning"], text=True)
    requested = os.environ.get("CHIRP_MACOS_TEAM_ID")
    teams = {}
    for fingerprint, team in re.findall(
            r'([A-F0-9]{40}) "Apple Distribution: .+? \(([A-Z0-9]{10})\)"', identities):
        if not requested or team == requested:
            teams.setdefault(team, set()).add(fingerprint)
    if not teams:
        raise SystemExit("No matching Apple Distribution certificate with a private key.")
    if len(teams) != 1:
        raise SystemExit("Multiple distribution teams found. Set CHIRP_MACOS_TEAM_ID.")
    return next(iter(teams.items()))


def xcodebuild(log, *args):
    print(f"Running {log.stem} (log: {log})", flush=True)
    with log.open("w") as stream:
        result = subprocess.run(["xcodebuild", "-allowProvisioningUpdates", *args],
                                stdout=stream, stderr=subprocess.STDOUT)
    if result.returncode:
        raise SystemExit("\n".join(log.read_text(errors="replace").splitlines()[-30:]))


def verify(package, team, fingerprints):
    installer = subprocess.check_output(["pkgutil", "--check-signature", package], text=True)
    if not re.search(rf"(?:3rd Party Mac Developer Installer|Mac Installer Distribution): .+ \({team}\)", installer):
        raise SystemExit("Expected a Mac App Store installer signature from the selected team.")
    # Inspect the exported payload. The original archive may still be development-signed.
    with tempfile.TemporaryDirectory(dir=package.parent) as scratch:
        expanded = Path(scratch) / "expanded"
        subprocess.run(["pkgutil", "--expand-full", package, expanded], check=True)
        app = expanded / f"{APP_ID}.pkg/Payload/Chirp.app"
        leaves = " or ".join(f'certificate leaf = H"{fp}"' for fp in sorted(fingerprints))
        requirement = f"anchor apple generic and ({leaves})"
        subprocess.run(["codesign", "--verify", "--deep", "--strict",
                        f'-R={requirement} and identifier "{APP_ID}"', app], check=True)
        subprocess.run([sys.executable, "Client/apple/Scripts/prepare-macos-resource-bundles.py",
                        "--verify", app / "Contents/Resources"], check=True)
        for framework in (app / "Contents/Frameworks").glob("*.framework"):
            subprocess.run(["codesign", "--verify", "--strict", f"-R={requirement}", framework], check=True)
        entitlements = plistlib.loads(subprocess.check_output(
            ["codesign", "-d", "--entitlements", "-", "--xml", app]))
        if (entitlements.get("com.apple.developer.team-identifier") != team
                or not entitlements.get("com.apple.security.app-sandbox")
                or entitlements.get("com.apple.security.get-task-allow")):
            raise SystemExit("Unexpected signing team, sandbox or debugger entitlement.")


def main():
    os.chdir(ROOT)
    team, fingerprints = signing_team()
    work = BUILD / "mac-app-store"
    work.mkdir(parents=True, exist_ok=True)
    run = Path(tempfile.mkdtemp(prefix="archive.", dir=work))
    archive = run / "Chirp.xcarchive"
    xcodebuild(run / "archive.log", "-project", "Client/apple/Chirp.xcodeproj",
               "-scheme", "Chirp-macOS", "-configuration", "Release",
               "-destination", "generic/platform=macOS", "-archivePath", archive,
               "-derivedDataPath", BUILD / "DerivedData-mac-store",
               "-clonedSourcePackagesDirPath", BUILD / "apple-packages",
               "-disableAutomaticPackageResolution", "-onlyUsePackageVersionsFromResolvedFile",
               f"DEVELOPMENT_TEAM={team}", "CODE_SIGN_STYLE=Automatic",
               "ENABLE_CODE_COVERAGE=NO", "SWIFT_OPTIMIZATION_LEVEL=-Osize", "archive")
    options = run / "ExportOptions.plist"
    options.write_bytes(plistlib.dumps({
        "method": "app-store-connect", "destination": "export", "teamID": team,
        "signingStyle": "automatic", "manageAppVersionAndBuildNumber": False,
        "uploadSymbols": True,
    }))
    output = ROOT / "Client/apple/dist/macos-store"
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output) as stage:
        export = Path(stage) / "export"
        xcodebuild(run / "export.log", "-exportArchive", "-archivePath", archive,
                   "-exportOptionsPlist", options, "-exportPath", export)
        package = export / "Chirp.pkg"
        verify(package, team, fingerprints)
        package.replace(output / package.name)
    print(f"Archive: {archive}\nVerified Mac App Store package: {output / package.name}")


if __name__ == "__main__":
    main()
