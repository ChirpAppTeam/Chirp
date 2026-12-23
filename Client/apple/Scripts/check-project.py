#!/usr/bin/env python3
"""Check that both applications and their tests compile the intended files."""
import json
from pathlib import Path
import plistlib
import subprocess
import xml.etree.ElementTree as ET

APPLE = Path(__file__).resolve().parents[1]
PROJECT = APPLE / "Chirp.xcodeproj"
project = json.loads(subprocess.check_output([
    "plutil", "-convert", "json", "-o", "-", str(PROJECT / "project.pbxproj")
]))
objects = project["objects"]
paths = {}
failures = []


def require(condition, message):
    if not condition:
        failures.append(message)


def visit(identifier, directory):
    item = objects[identifier]
    if item.get("sourceTree", "<group>") != "<group>":
        return
    path = directory / item.get("path", "")
    if item["isa"] == "PBXFileReference":
        paths[identifier] = path.resolve()
        require(path.exists(), f"Missing project file: {path}")
    for child in item.get("children", []):
        visit(child, path)


visit(objects[project["rootObject"]]["mainGroup"], APPLE)
targets = {item["name"]: (identifier, item) for identifier, item in objects.items()
           if item["isa"] == "PBXNativeTarget"}


def phase_files(target, phase_type):
    result = []
    for phase_id in target["buildPhases"]:
        phase = objects[phase_id]
        if phase["isa"] != phase_type:
            continue
        for build_id in phase["files"]:
            reference = objects[build_id].get("fileRef")
            if reference in paths:
                result.append(paths[reference])
    require(len(result) == len(set(result)), f'{target["name"]}: duplicate files in {phase_type}')
    return set(result)


def check_images(folder):
    entries = json.loads((folder / "Contents.json").read_text())["images"]
    require(bool(entries), f"Empty image set: {folder.name}")
    for image in entries:
        require((folder / image.get("filename", "")).is_file(), f"{folder.name}: missing image {image}")
    return entries


shared = set((APPLE / "Shared").rglob("*.swift"))
tests = {path.resolve() for path in (APPLE / "Tests").glob("*.swift")}
manifest = APPLE / "Shared/Resources/PrivacyInfo.xcprivacy"
brand = APPLE / "Shared/Brand.xcassets"
for name in ("ChirpBrandMark", "ChirpGulls", "ChirpSettingsGulls", "ChirpPreferences",
             "ChirpSoundAndSafety", "ChirpAccountGulls", "ChirpCoast", "ChirpWelcome"):
    check_images(brand / f"{name}.imageset")
for name in ("ChirpTide", "ChirpTidePanorama"):
    images = check_images(brand / f"{name}.imageset")
    require(any(not image.get("appearances") for image in images), f"{name}: missing daylight artwork")
    dark = {"appearance": "luminosity", "value": "dark"}
    require(any(dark in image.get("appearances", []) for image in images), f"{name}: missing night artwork")

documents = {
    "cn.youzifeile.chirp.chirpkey": ("chirpkey", "ChirpKey"),
    "cn.youzifeile.chirp.log": ("chirplog", "ChirpLog"),
}
thumbnail_id, thumbnails = targets["ChirpThumbnails"]
thumbnail_resources = phase_files(thumbnails, "PBXResourcesBuildPhase")
extension = plistlib.loads((APPLE / "iOS/Thumbnails/Info.plist").read_bytes())["NSExtension"]
require(extension["NSExtensionPointIdentifier"] == "com.apple.quicklook.thumbnail" and
        set(extension["NSExtensionAttributes"]["QLSupportedContentTypes"]) == set(documents),
        "ChirpThumbnails must provide thumbnails for both Chirp file types")
ios = targets["Chirp-iOS"][1]
ios_phases = [objects[identifier] for identifier in ios["buildPhases"]]
plugins = {objects[entry].get("fileRef") for phase in ios_phases
           if phase["isa"] == "PBXCopyFilesBuildPhase" and str(phase["dstSubfolderSpec"]) == "13"
           for entry in phase["files"]}
require(any(objects[dep].get("target") == thumbnail_id for dep in ios["dependencies"]) and
        thumbnails["productReference"] in plugins, "Chirp-iOS must build and embed the thumbnail extension")
for _, stem in documents.values():
    require(APPLE / f"iOS/{stem}Badge.png" in thumbnail_resources, f"Missing {stem} badge in the thumbnail extension")

for platform in ("macOS", "iOS"):
    app_id, app = targets[f"Chirp-{platform}"]
    test_id, test = targets[f"Chirp-{platform}-Tests"]
    actual = phase_files(app, "PBXSourcesBuildPhase")
    require(actual == shared, f'{app["name"]}: source membership differs: {sorted(map(str, actual ^ shared))}')
    actual_tests = phase_files(test, "PBXSourcesBuildPhase")
    require(actual_tests == tests, f'{test["name"]}: test membership differs: {sorted(map(str, actual_tests ^ tests))}')
    resources = phase_files(app, "PBXResourcesBuildPhase")
    assets = APPLE / platform / "Assets.xcassets"
    for catalog in (brand, assets):
        require(catalog in resources, f'{app["name"]}: missing asset catalog {catalog.name}')
    check_images(assets / "AppIcon.appiconset")
    if platform == "macOS":
        status = assets / "ChirpStatusTemplate.imageset"
        require({(entry["idiom"], entry["scale"]) for entry in check_images(status)} == {("mac", "1x"), ("mac", "2x")},
                "Menu bar icon must cover standard and Retina displays")
        require(json.loads((status / "Contents.json").read_text()).get("properties", {}).get("template-rendering-intent") == "template",
                "Menu bar icon must follow the system menu bar tint")
    require(APPLE / "Shared/Resources/Sounds/VerificationNeeded.m4a" in resources,
            f'{app["name"]}: missing invitation cue')
    for lang in ("CN", "EN"):
        for cue in ("Join", "Left", "Warning", "SecurityRestored"):
            sound = f"{cue}{lang}.mp3"
            path = APPLE.parent / "VoiceFiles" / lang / sound
            require(path.is_file() and path in resources, f'{app["name"]}: missing room sound {sound}')
            require((APPLE / "Shared/Resources/Sounds" / sound).resolve() == path, f'SwiftPM sound differs: {sound}')
    for name in ("SwiftNotices.txt", "MediaNotices.txt"):
        notice = APPLE / "Shared/Resources" / name
        require(notice in resources and notice.is_file(), f'{app["name"]}: missing bundled {name}')
    require(manifest in resources, f'{app["name"]}: missing application privacy manifest')
    require(APPLE / "Shared/Resources/AuthorizationTrust.json" not in resources,
            f'{app["name"]}: obsolete bundled authorization trust configuration')
    require(app["productType"] == "com.apple.product-type.application", f'{app["name"]}: must produce an app bundle')
    for configuration_id in objects[app["buildConfigurationList"]]["buildConfigurations"]:
        configuration = objects[configuration_id]
        settings = configuration["buildSettings"]
        label = f'{app["name"]} {configuration["name"]}'
        require(settings.get("SWIFT_VERSION") == "6.0", f"{label}: enable Swift 6")
        require(settings.get("SWIFT_STRICT_CONCURRENCY") == "complete", f"{label}: enable complete concurrency checking")
        require(settings.get("ENABLE_USER_SCRIPT_SANDBOXING") == "YES", f"{label}: enable script sandboxing")
        require(not settings.get("DEVELOPMENT_TEAM"), f"{label}: do not commit a personal signing team")
        if platform == "macOS":
            require(settings.get("ENABLE_HARDENED_RUNTIME") == "YES", f"{label}: enable hardened runtime")
        info_path = APPLE / settings["INFOPLIST_FILE"]
        info = plistlib.loads(info_path.read_bytes())
        keys = [key.text for key in ET.parse(info_path).findall("./dict/key")]
        require(len(keys) == len(set(keys)), f"{label}: duplicate top-level Info.plist key")
        schemes = [scheme for entry in info.get("CFBundleURLTypes", []) for scheme in entry.get("CFBundleURLSchemes", [])]
        require(schemes == ["chirp"], f"{label}: expected only the server invitation URL scheme")
        declarations = info.get("UTExportedTypeDeclarations", [])
        types = {item["UTTypeIdentifier"]: item for item in declarations}
        require(len(types) == len(declarations), f"{label}: duplicate exported file type")
        for identifier, (suffix, stem) in documents.items():
            require(identifier in types, f"{label}: missing exported file type {identifier}")
            declaration = types.get(identifier, {})
            tags = declaration.get("UTTypeTagSpecification", {})
            require(tags.get("public.filename-extension") == [suffix], f"{label}: wrong extension for {identifier}")
            icons = declaration.get("UTTypeIconFiles", []) if platform == "iOS" else [declaration.get("UTTypeIconFile", "")]
            expected = [f"{stem}Badge.png"] if platform == "iOS" else [f"{stem}.icns"]
            require(icons == expected and all((APPLE / platform / icon) in resources for icon in icons),
                    f"{label}: wrong or missing document icon for .{suffix}")
            handlers = [item for item in info.get("CFBundleDocumentTypes", [])
                        if identifier in item.get("LSItemContentTypes", [])]
            if platform == "macOS" or suffix == "chirpkey":
                require(len(handlers) == 1, f"{label}: expected one document declaration for .{suffix}")
            for handler in handlers:
                handler_icons = (handler.get("CFBundleTypeIconFiles", []) if platform == "iOS"
                                 else [handler.get("CFBundleTypeIconFile")])
                require(handler_icons == expected, f"{label}: wrong handler icon for .{suffix}")
                if suffix == "chirplog":
                    require(handler.get("CFBundleTypeRole") == "None" and handler.get("LSHandlerRank") == "None",
                            f"{label}: keep .chirplog export-only")
        for key in ("NSMicrophoneUsageDescription", "NSCameraUsageDescription", "NSLocalNetworkUsageDescription"):
            require(bool(info.get(key)), f"{label}: missing {key}")
        require(not info.get("NSAppTransportSecurity", {}).get("NSAllowsArbitraryLoads"), f"{label}: unrestricted ATS exception")
    scheme = ET.parse(PROJECT / f"xcshareddata/xcschemes/Chirp-{platform}.xcscheme")
    references = scheme.findall("TestAction/Testables/TestableReference/BuildableReference")
    require(any(ref.get("BlueprintIdentifier") == test_id for ref in references), f'{app["name"]}: scheme does not run its tests')
    require(any(objects[dependency].get("target") == app_id for dependency in test["dependencies"]), f'{test["name"]}: missing app dependency')

ui_id, ui = targets["Chirp-iOS-UITests"]
require(ui["productType"] == "com.apple.product-type.bundle.ui-testing", "iOS UI checks need a UI test runner")
require(phase_files(ui, "PBXSourcesBuildPhase") == set((APPLE / "iOS/UITests").glob("*.swift")),
        "iOS UI test source membership differs")
require(any(objects[dependency].get("target") == targets["Chirp-iOS"][0] for dependency in ui["dependencies"]),
        "iOS UI tests must target the actual iOS app")
ui_scheme = ET.parse(PROJECT / "xcshareddata/xcschemes/Chirp-iOS-UI.xcscheme")
require(any(ref.get("BlueprintIdentifier") == ui_id for ref in ui_scheme.findall("TestAction/Testables/TestableReference/BuildableReference")),
        "iOS UI scheme does not run its tests")

# Cross-client fixture consistency belongs to full-repository checks. Backend
# Docker builds intentionally contain only go.mod, go.sum, cmd/ and internal/.
go_vectors = APPLE.parents[1] / "internal/identity/testdata/v6.cbor"
swift_vectors = APPLE / "MLS/Tests/ChirpMLSTests/Fixtures/v6.cbor"
try:
    require(go_vectors.read_bytes() == swift_vectors.read_bytes(), "Go and Swift V6 vector resources differ")
except OSError as error:
    failures.append(f"Cannot check V6 vector resources: {error}")


if failures:
    raise SystemExit("\n".join(failures))
print(f"Project checks passed: 2 app targets, 1 thumbnail extension, 2 hosted test targets, 1 iOS UI test target, {len(shared)} shared Swift files, {len(tests)} test files; V6 vector resources agree.")
