"""Portable cross-file checks for the Windows target. Uses only the Python standard library."""
from collections import Counter
from hashlib import sha256
from pathlib import Path
import json
import re
import struct
import subprocess
import sys
from xml.etree import ElementTree as XML

WINDOWS = Path(__file__).resolve().parents[1]
APP = WINDOWS / "Chirp"
ASSETS = APP / "Assets"
ENGINE = WINDOWS / "engine"
APPLE = WINDOWS.parent / "apple"
XAML = "{http://schemas.microsoft.com/winfx/2006/xaml}"
MIN = "10.0.17763.0"


def read(path):
    return path.read_text(encoding="utf-8-sig")


def require(condition, explanation):
    if not condition:
        raise ValueError(explanation)


def unique(items, name):
    duplicates = {key for key, count in Counter(items).items() if count > 1}
    require(not duplicates, f"Duplicate {name}: {sorted(duplicates)}")


def check_build():
    project = XML.parse(APP / "Chirp.csproj")
    launch = json.loads(read(APP / "Properties/launchSettings.json"))
    installer = read(WINDOWS / "installer/Chirp.iss")
    for filename in ["Chirp/app.manifest", "Directory.Packages.props", "tests/BehaviorSources.props",
                     "tests/DesktopBehavior.csproj", "tests/CoreChecks/CoreChecks.csproj"]:
        XML.parse(WINDOWS / filename)
    version = project.findtext(".//Version")
    require(project.findtext(".//WindowsPackageType") == "None" and
            project.findtext(".//WindowsAppSDKSelfContained") == "true" and
            project.findtext(".//SelfContained") == "true", "Expected a self-contained desktop executable")
    require(launch["profiles"]["Chirp"]["commandName"] == "Project" and
            "DISABLE_XAML_GENERATED_MAIN" in project.findtext(".//DefineConstants") and
            "static int Main(" in read(APP / "Program.cs"), "Incorrect standalone launch entry point")
    require('GetVersionNumbersString(ChirpSourceDir + "\\Chirp.dll")' in installer and
            "OutputBaseFilename=Chirp-Windows-{#AppVersion}-x64-Setup" in installer, "Wrong EXE installer version source")
    require(all('"identity.lock"' in read(file) for file in [ENGINE / "main_windows.go", APP / "Program.cs"]),
            "The uninstaller and protocol must lock the same local identity store")
    major, minor, build, rev = version.split(".")
    log = read(ENGINE / "log_actions.go")
    require(f'"app_version": "{major}.{minor}.{build}", "app_build": {rev}, "protocol": 6' in log,
            "Diagnostics version drift")
    require(project.findtext(".//RuntimeIdentifier") == "win-x64" and
            project.findtext(".//PlatformTarget") == "x64", "Native ABI requires x64")
    for config in [project, XML.parse(WINDOWS / "tests/DesktopBehavior.csproj")]:
        require(config.findtext(".//TargetPlatformMinVersion") == MIN and
                config.findtext(".//SupportedOSPlatformVersion") == "$(TargetPlatformMinVersion)",
                "Windows runtime minimum drift")
    require(f"MinVersion={MIN[:-2]}\n" in installer, "Installer minimum drift")
    require('#define Scheme "chirp"' in installer and '----ms-protocol:%1' in installer,
            "Activation scheme drift")
    for icon in ("ChirpKey", "ChirpLog"):
        ext = "." + icon.lower()
        require(f"{ext}\\DefaultIcon" in installer and f"Assets\\{icon}.ico" in installer and
                f"NoFileIcon('{ext}')" in installer and f"RemoveIcon('{ext}'" in installer and
                f"{ext}\\shell" not in installer, f"Expected an icon-only entry for {ext}")
    packages = {node.get("Include") for node in XML.parse(WINDOWS / "Directory.Packages.props").iter("PackageVersion")}
    for config in [project, XML.parse(WINDOWS / "tests/DesktopBehavior.csproj")]:
        for item in config.iter("PackageReference"):
            require(item.get("Include") in packages, f"Missing NuGet version: {item.attrib}")
    for source in project.iter("EmbeddedResource"):
        require((APP / source.get("Include").replace("\\", "/")).is_file(), f"Missing {source.attrib}")
    for source in XML.parse(WINDOWS / "tests/BehaviorSources.props").iter("Compile"):
        path = WINDOWS / "tests" / source.get("Include").removeprefix("$(MSBuildThisFileDirectory)")
        require(path.is_file(), f"Behavior tests are missing {path}")
    publish = read(WINDOWS / "scripts/Build-Installer.ps1")
    build = read(WINDOWS / "scripts/Build-Native.ps1")
    require("SetupArchitecture=x64" in installer and "ArchitecturesAllowed=x64os" in installer and
            "'-r', 'win-x64', '--self-contained'" in publish and "'-p:Platform=x64'" in publish and
            "$triple = 'x86_64-pc-windows-msvc'" in build and "'windows', 'amd64', '0', 'v1'" in build and
            "/MACHINE:X64" in read(WINDOWS / "scripts/Build-Audio.ps1"),
            "All native targets, the WinUI publish and Setup must target x64")
    require("CHIRP_WINDOWS_CORE_CHECKS" in build and "CHIRP_WINDOWS_CORE_CHECKS" in read(ENGINE / "desktop_pipe_test.go")
            and "Client/windows/tests/CoreChecks/CoreChecks.csproj" in build,
            "Missing cross-process desktop check")
    payload = read(WINDOWS / "installer/payload.txt").splitlines()
    unique([item.casefold() for item in payload], "release files")
    runtime = read(WINDOWS / "scripts/Stage-Runtime.ps1")
    native = read(WINDOWS / "scripts/Check-Payload.py")
    require("VCToolsRedistDir" in runtime and "Microsoft.VC*.CRT" in runtime and
            all(f in native for f in ("Microsoft.UI.Xaml.dll", "coreclr.dll", "vcruntime140.dll", "msvcp140.dll")),
            "Missing app-local release runtimes")
    require(publish.index("Stage-Runtime.ps1") < publish.index("Check-Payload.py") < publish.index("& $compiler"),
            "Verify the complete x64 payload before building Setup")
    verify = read(WINDOWS / "tests/Test-Installation.ps1")
    require(all("installer/payload.txt" in script for script in (native, verify)) and
            "----ms-protocol:%1" in verify and "Chirp.Protocol.exe" in payload, "Installer validation drift")
    activation = read(WINDOWS / "tests/Test-LoginConnection.ps1")
    require("CheckRedirect" in activation and "ReviewLink" in activation and
            "----ms-protocol:" in activation and "Chirp.pri" in payload, "Startup checks or WinUI resources missing")
    require(all(name in payload for name in re.findall(r'"([^"]+\.(?:dll|exe))"', native.split("CRT =")[0])),
            "Missing native entry in the release manifest")
    for sound in re.findall(r'"([\w-]+\.(?:mp3|m4a))"', read(APP / "AudioService.cs")):
        require((APPLE / "Shared/Resources/Sounds" / sound).is_file() and f"Sounds\\{sound}" in payload,
                f"Missing notification sound {sound}")
    for name in ["chirp_mls_native.dll", "Chirp.Protocol.exe", "chirp_windows_audio.dll", "Chirp.RNNoise.dll",
                 "Licenses\\Rust.txt", "Licenses\\Go.txt", "Licenses\\DotNet.txt", "Licenses\\RNNoise.txt"]:
        require(name in payload and name in read(APP / "Chirp.csproj"), f"Missing published dependency {name}")
    print(f"PASS standalone EXE, installer, resources, version {version}, Windows {MIN} x64")


def check_assets():
    locked = [row.split("  ") for row in read(WINDOWS / "tests/assets.sha256").splitlines()]
    unique((item[1] for item in locked), "asset names")
    paths = {p.relative_to(ASSETS).as_posix() for p in ASSETS.rglob("*") if p.is_file() and not p.name.startswith(".")}
    required = {item[1] for item in locked}
    require(paths == required, f"Unverified or missing assets: {paths ^ required}")
    for digest, name in locked:
        data = (ASSETS / name).read_bytes()
        require(sha256(data).hexdigest() == digest, f"Asset hash changed: {name}")
        if name == "Art/Coast.jpg":
            require(data.startswith(b"\xff\xd8") and data.endswith(b"\xff\xd9"), f"Invalid JPEG: {name}")
            continue
        if name.endswith(".ico"):
            reserved, kind, count = struct.unpack_from("<HHH", data)
            require(reserved == 0 and kind == 1 and count > 0, f"Invalid icon header: {name}")
            for i in range(count):
                size, offset = struct.unpack_from("<II", data, 14 + 16 * i)
                require(0 < size and offset + size <= len(data), f"Truncated icon: {name}")
            continue
        require(data[:8] == b"\x89PNG\r\n\x1a\n", f"Invalid PNG: {name}")
        width, height = struct.unpack_from(">II", data, 16)
        if name in ("Art/Gulls.png", "Art/SettingsGulls.png"):
            require(width == height and width % 2 == 0 and data[25] == 6, "Expected a square 2×2 RGBA atlas")
            continue
        if name == "Art/Welcome.png":
            require(width == height and height >= 1080, "Expected a high-resolution square welcome illustration")
            continue
        require(width == height == (256 if name == "Mark.png" else 512), f"Unexpected icon dimensions: {name}")
    publish = read(WINDOWS / "installer/payload.txt").splitlines()
    for name in ("ChirpTidePanorama.jpg", "ChirpTidePanorama-dark.jpg"):
        require((APPLE / "Shared/Brand.xcassets/ChirpTidePanorama.imageset" / name).is_file()
                and "Brand\\" + name in publish and "Brand/" + name in read(APP / "App.xaml"),
                f"Missing welcome artwork: {name}")
    mark = XML.parse(APP / "Chirp.csproj").find(".//EmbeddedResource[@LogicalName='Chirp.GitHubMark.svg']")
    require(mark is not None, "Missing embedded GitHub mark")
    outline = XML.parse(APP / mark.get("Include").replace("\\", "/")).findall(".//{*}path")
    require(len(outline) == 1 and outline[0].get("d"), "The shared GitHub mark must contain one outline")
    style = XML.parse(APP / "App.xaml").find(f".//{{*}}Style[@{XAML}Key='ChirpGitHubMark']")
    require(style is not None and style.get("TargetType") == "Path" and
            any(item.get("Property") == "Stretch" and item.get("Value") == "Uniform" for item in style),
            "Fit the full GitHub outline to the link icon without clipping")
    for name in required:
        require("Assets\\" + name.replace("/", "\\") in publish, f"Missing installer asset check: {name}")
    for file in [*APP.glob("*.xaml"), *APP.glob("*.cs")]:
        for name in re.findall(r'Assets[\\/]([\w\\/]+\.(?:ico|png|jpg))', read(file)):
            require(name.replace("\\", "/") in paths,
                    f"{file.name}: missing logical asset {name}")
    print(f"PASS {len(locked)} icon and illustration hashes, formats and release paths")


def check_xaml(source):
    theme = {}
    static = set()
    external = {"SystemColorHighlightColor", "SystemColorHighlightTextColor", "SystemColorWindowColor",
                "SystemColorWindowTextColor", "ApplicationPageBackgroundThemeBrush", "DefaultListViewItemStyle",
                "SubtleButtonStyle", "AccentButtonStyle", "DefaultButtonStyle"}
    for node in XML.parse(APP / "App.xaml").iter():
        key = node.get(XAML + "Key")
        if not key:
            continue
        if node.tag.endswith("}ResourceDictionary"):
            items = [child.get(XAML + "Key") for child in node]
            unique(items, f"theme keys in {key}")
            theme[key] = set(items)
        elif node.tag.endswith(("}Style", "}DataTemplate")):
            require(key not in static, f"Duplicate static key {key}")
            static.add(key)
    require(set(theme) == {"HighContrast", "Light", "Dark"} and
            theme["HighContrast"] == theme["Light"] == theme["Dark"], "Theme key drift")
    used = set(re.findall(r'"(Chirp[A-Z]\w+)"', source))
    used.update(re.findall(r'Design\("(\w+)"', source))
    views = list(APP.glob("*.xaml"))
    ids = set()
    for path in views:
        tree = XML.parse(path)
        unique((n.get(XAML + "Name") for n in tree.iter() if XAML + "Name" in n.attrib), f"names in {path}")
        actions = [n.get("AutomationProperties.AutomationId") for n in tree.iter()
                   if "AutomationProperties.AutomationId" in n.attrib]
        unique(actions, f"automation IDs in {path}")
        ids.update(actions)
        used.update(re.findall(r"\{(?:Theme|Static)Resource (\w+)}", read(path)))
    missing = used - external - static - theme["Dark"]
    require(not missing, f"Unknown XAML resources {sorted(missing)}")
    ids.update(re.findall(r'Identify\(.*?, "(\w+)"\)', source))
    for script in (WINDOWS / "tests").glob("Test-*.ps1"):
        targets = set(re.findall(r"'(?:wait-for|invoke|set-value)', '(\w+)'", read(script)))
        require(not (targets - ids), f"Stale UI test IDs in {script.name}: {targets - ids}")
    print(f"PASS {len(views)} views, {len(static)} styles/templates, {len(theme['Dark'])} resources per theme and UI test IDs")


def check_palette():
    def relative_luminance(rgb):
        require(re.fullmatch(r"#[A-Fa-f0-9]{6}", rgb), f"Expected an opaque text or surface color, got {rgb}")

        def linear(component):
            c = int(component, 16) / 255
            return c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4

        return sum(weight * linear(rgb[i:i + 2]) for weight, i in ((0.2126, 1), (0.7152, 3), (0.0722, 5)))

    def palettes(filename):
        themes = {}
        for dictionary in XML.parse(APP / filename).iter():
            mode = dictionary.get(XAML + "Key")
            if mode not in ("Light", "Dark", "HighContrast"):
                continue
            colors = themes[mode] = {}
            for item in dictionary:
                key, reference = item.get(XAML + "Key"), item.get("ResourceKey")
                require(key and key not in colors, f"{filename}/{mode}: duplicate or missing key {key}")
                if reference:
                    require(reference in colors, f"{filename}/{mode}: unresolved {reference}")
                colors[key] = colors[reference] if reference else item.get("Color")
        require(themes["Light"].keys() == themes["Dark"].keys(), f"{filename}: theme key drift")
        if filename != "App.xaml":
            require(not themes["HighContrast"], f"{filename}: retain native high contrast colors")
        return themes

    app, controls, danger = (palettes(file) for file in ("App.xaml", "Fluent.xaml", "Danger.xaml"))
    ratios = []
    for mode in ("Light", "Dark"):
        def compare(palette, fg, bg):
            luminances = sorted(relative_luminance(palette[mode][name]) for name in (fg, bg))
            ratio = (luminances[1] + 0.05) / (luminances[0] + 0.05)
            require(ratio >= 4.5, f"{mode}: {fg} on {bg} only reaches {ratio:.2f}:1")
            ratios.append(ratio)

        for surface in ("Paper", "Surface", "Soft", "Amber", "Mint"):
            for ink in ("Ink", "Quiet"):
                compare(app, f"Chirp{ink}Brush", f"Chirp{surface}Brush")
        for tone in ("Iris", "Mint", "Rose", "Amber"):
            compare(app, f"Chirp{tone}InkBrush", f"Chirp{tone}Brush")
        compare(app, "ChirpSeaBrush", "ChirpTintBrush")
        compare(app, "ChirpInkBrush", "ChirpTintBrush")
        compare(app, "ChirpSurfaceBrush", "ChirpSeaBrush")
        compare(app, "ChirpDangerBrush", "ChirpCautionBrush")
        compare(app, "ChirpBrandInkBrush", "ChirpOwnChatBrush")
        for state in ("", "PointerOver", "Pressed"):
            for control in ("Button", "AccentButton", "NavigationViewItem"):
                suffix = "Selected" + state if control == "NavigationViewItem" else state
                compare(controls, control + "Foreground" + suffix, control + "Background" + suffix)
            if state:
                compare(danger, "ButtonForeground" + state, "ButtonBackground" + state)
    print(f"PASS {len(ratios)} text/background contrast checks across light and dark (minimum {min(ratios):.2f}:1)")


def check_protocol(source):
    commands = read(ENGINE / "commands.go") + read(ENGINE / "navigation.go")
    cases = re.findall(r'\bcase (".*?"):', commands)
    handled = set(re.findall(r'"(\w+)"', ",".join(cases)))
    # Cancellation bypasses the actor so it can interrupt the request being awaited.
    handled.update(re.findall(r'cmd\.Op == "(\w+)"', read(ENGINE / "ipc.go")))
    direct = set(re.findall(r'(?:Rpc|Send|Notify)\("(\w+)"', source))
    direct.update(re.findall(r'op = "(\w+)"', read(APP / "ProtocolClient.cs")))
    choices = {"checkHello", "unlock", "resumeIdle", "erase", "logout", "lock", "requestAgain", "requestStatus"}
    for name in choices:
        require(f'"{name}"' in source, f"Missing managed operation {name}")
    require(direct | choices == handled, f"IPC operation drift: {handled ^ (direct | choices)}")
    engine = "\n".join(read(p) for p in ENGINE.glob("*.go") if not p.name.endswith("_test.go"))
    sent = set(re.findall(r'(?:notify|onUpdate)\("(\w+)"', engine))
    incoming = read(APP / "MainPage.xaml.cs").split("void OnNotification(")[1].split("\n    }")[0]
    received = set(re.findall(r'(?:case |kind == )"(\w+)"', incoming))
    require(sent | {"stopped"} == received, f"IPC event drift: {(sent | {'stopped'}) ^ received}")
    admin = read(ENGINE / "administration.go").split("switch action {")[1].split("default:")[0]
    for action in re.findall(r'"([\w/-]+)"', admin):
        require(f'"{action}"' in read(APP / "AdministrationPage.cs"), f"Missing admin action {action}")
    print(f"PASS {len(handled)} control commands, {len(sent)} protocol events and administrator operations")


def check_native():
    header = read(APPLE / "MLS/native/include/ChirpMLSNative.h")
    expected = set(re.findall(r'\b(chirp_\w+)\(', header)) - {"chirp_voice_retain", "chirp_voice_binding_retain"}
    windows = read(ENGINE / "abi_windows.go")
    for names in [set(re.findall(r'"(chirp_\w+)"', windows.split("for _, fn :=")[1].split("proc, e :=")[0])),
                  set(re.findall(r'api\["(chirp_\w+)"\]', windows)),
                  set(re.findall(r'C\.(chirp_\w+)\(', read(ENGINE / "abi_darwin.go")))]:
        require(names == expected, f"Rust ABI drift: {expected ^ names}")
    codes = {int(n): key for key, n in re.findall(r"CHIRP_(\w+)=(\d+)", header.split("enum ChirpOperation {")[1].split("};")[0])}
    aliases = {"backupKey": "BACKUP", "restoreKey": "RESTORE", "revokeDevice": "REVOKE",
               "loginProof": "LOGIN", "onlineExpiry": "TLS_ONLINE_EXPIRY", "removeEntry": "REMOVE"}
    operations = re.findall(r"(\w+)\s*=\s*(\d+)", read(ENGINE / "native.go").split("const (")[1].split(")")[0])
    unique((int(code) for _, code in operations), "operation numbers")
    for op, code in operations:
        name = aliases.get(op, re.sub(r"([A-Z])", r"_\1", op).upper())
        require(codes.get(int(code)) == name, f"Operation {op}={code} disagrees with the ABI")
    print(f"PASS {len(expected)} Rust exports and {len(operations)} V6 operation codes")


if __name__ == "__main__":
    managed = "\n".join(read(p) for p in APP.glob("*.cs"))
    check_build()
    check_assets()
    check_xaml(managed)
    check_palette()
    check_protocol(managed)
    check_native()
    subprocess.run([sys.executable, str(WINDOWS / "scripts/Check-Copy.py")], check=True)
