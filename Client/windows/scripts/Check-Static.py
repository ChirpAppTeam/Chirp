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
    require(project.findtext(".//PublishTrimmed") == "false",
            "Keep .NET untrimmed for protocol JSON and localized errors")
    require(launch["profiles"]["Chirp"]["commandName"] == "Project" and
            "DISABLE_XAML_GENERATED_MAIN" in project.findtext(".//DefineConstants") and
            "static int Main(" in read(APP / "Program.cs"), "Incorrect standalone launch entry point")
    require('GetVersionNumbersString(ChirpSourceDir + "\\Chirp.dll")' in installer and
            "OutputBaseFilename=Chirp-Windows-{#AppVersion}-x64-Setup" in installer, "Wrong EXE installer version source")
    require(all('"identity.lock"' in read(file) for file in [ENGINE / "main_windows.go", APP / "Program.cs"]),
            "The uninstaller and protocol must lock the same local identity store")
    storage = read(APP / "DesktopStorage.cs")
    vault = read(ENGINE / "vault.go")
    startup = read(APP / "MainPage.xaml.cs")
    cleanup = read(APP / "Program.cs")
    profile = r"Windows\RoomSecurityV1"
    require(profile in storage and '"Windows", "RoomSecurityV1"' in storage and
            installer.count(profile) == 2 and "UninstallLogMode=overwrite" in installer and
            read(WINDOWS / "tests/Test-Installation.ps1").count(profile) == 2 and
            "identities.room-security-v1" in storage and 'vaultName = "identities.room-security-v1"' in vault and
            "filepath.Join(dir, vaultName)" in vault and "filepath.Join(e.dir, vaultName)" in read(ENGINE / "app.go"),
            "Trust data and preferences must use the isolated profile")
    require("DesktopStorage.Root" in startup and "ProtocolClient(Storage, OnNotification," in startup and
            "openClientLog(*dir, time.Now)" in read(ENGINE / "main_windows.go") and
            'filepath.Base(dir) == "RoomSecurityV1"' in read(ENGINE / "main_windows.go") and
            'FindOrRegisterForKey("Chirp.RoomSecurityV1")' in read(APP / "App.xaml.cs") and
            "Login-RoomSecurityV1-" in read(APP / "WindowsHelloLoginKey.cs") and
            "new WindowsHelloLoginKey(Storage)" in read(APP / "LocalProtection.cs") and
            "DesktopStorage.Root" in cleanup and "new WindowsHelloLoginKey(root)" in cleanup and
            "UninstallData.RemoveContents(root, lockPath)" in cleanup,
            "Startup, Hello and uninstall profile drift")
    for source in (storage, startup, vault, cleanup, installer, read(ENGINE / "app.go")):
        require(r"Windows\V6" not in source and "identities.v6" not in source, "Legacy data access")
    major, minor, build, rev = version.split(".")
    log = read(ENGINE / "log_actions.go")
    require(f'"app_version": "{major}.{minor}.{build}", "app_build": {rev}, "protocol": 6' in log
            and '"profile": httpapi.ApplicationProfile' in log,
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
    require("--dirs $directories" in publish and "/DChirpDirectories=$directories" in publish
            and "[Dirs]\n#include ChirpDirectories" in installer and "uninsalwaysuninstall" in native,
            "Record the shipped directories even when replacing an older uninstall log")
    verify = read(WINDOWS / "tests/Test-Installation.ps1")
    require(all("installer/payload.txt" in script for script in (native, verify)) and
            "----ms-protocol:%1" in verify and "Chirp.Protocol.exe" in payload, "Installer validation drift")
    activation = read(WINDOWS / "tests/Test-LoginConnection.ps1")
    require("CheckRedirect" in activation and "ReviewLink" in activation and
            "----ms-protocol:" in activation and "Chirp.pri" in payload, "Startup checks or WinUI resources missing")
    require(all(name in payload for name in re.findall(r'"([^"]+\.(?:dll|exe))"', native.split("CRT =")[0])),
            "Missing native entry in the release manifest")
    invitation = "VerificationNeeded.m4a"
    require((APPLE / "Shared/Resources/Sounds" / invitation).is_file()
            and {name for name in payload if name.startswith("Sounds\\")} == {f"Sounds\\{invitation}"},
            "Only the verification invitation uses the shared Apple sound")
    for name in ["chirp_mls_native.dll", "Chirp.Protocol.exe", "chirp_windows_audio.dll", "Chirp.RNNoise.dll",
                 "Licenses\\Rust.txt", "Licenses\\Go.txt", "Licenses\\DotNet.txt", "Licenses\\RNNoise.txt"]:
        require(name in payload and name in read(APP / "Chirp.csproj"), f"Missing published dependency {name}")
    print(f"PASS standalone EXE, installer, resources, version {version}, Windows {MIN} x64")


def room_sounds():
    expected = {f"Sounds/{lang}/{cue}{lang}.mp3" for lang in ("CN", "EN")
                for cue in ("Join", "Left", "Warning", "SecurityRestored")}
    root = WINDOWS.parent / "VoiceFiles"
    files = {"Sounds/" + p.relative_to(root).as_posix(): p for p in root.rglob("*.mp3")}
    require(files.keys() == expected, f"Unexpected or missing room recordings: {files.keys() ^ expected}")
    for project in [APP / "Chirp.csproj", WINDOWS / "tests/BehaviorSources.props"]:
        content = {item.get("Include").replace("\\", "/").removeprefix("$(MSBuildThisFileDirectory)"):
                   item.get("Link", "").replace("\\", "/") for item in XML.parse(project).iter("Content")
                   if item.get("CopyToOutputDirectory") == "PreserveNewest"}
        require(content.get("../../VoiceFiles/**/*.mp3") == "Assets/Sounds/%(RecursiveDir)%(Filename)%(Extension)"
                and content.get("../../apple/Shared/Resources/Sounds/VerificationNeeded.m4a") == "Sounds/VerificationNeeded.m4a",
                f"Wrong room sound paths in {project.name}")
    return files


def check_assets():
    locked = [row.split("  ") for row in read(WINDOWS / "tests/assets.sha256").splitlines()]
    unique((item[1] for item in locked), "asset names")
    files = {p.relative_to(ASSETS).as_posix(): p for p in ASSETS.rglob("*")
             if p.is_file() and not p.name.startswith(".")}
    files.update(room_sounds())
    paths = files.keys()
    required = {item[1] for item in locked}
    require(paths == required, f"Unverified or missing assets: {paths ^ required}")
    for digest, name in locked:
        data = files[name].read_bytes()
        require(sha256(data).hexdigest() == digest, f"Asset hash changed: {name}")
        if name.startswith("Sounds/"):
            require(data.startswith(b"ID3") or data[:1] == b"\xff", f"Invalid MP3: {name}")
            continue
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
    print(f"PASS {len(locked)} icon, illustration and sound hashes, formats and release paths")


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

    app, controls, danger, attention = (
        palettes(file) for file in ("App.xaml", "Fluent.xaml", "Danger.xaml", "AttentionButton.xaml"))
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
        compare(app, "ChirpQuietBrush", "ChirpRecheckBrush")
        compare(app, "ChirpBrandInkBrush", "ChirpOwnChatBrush")
        for state in ("", "PointerOver", "Pressed"):
            compare(attention, "ButtonForeground" + state, "ButtonBackground" + state)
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
    require("securityChanged" in sent and "securityAudioAck" in handled and
            'out["security"]' in read(ENGINE / "room_view.go"), "Missing room security IPC")
    require("mismatchSAS" in direct and "mismatchSAS" in handled and
            'v["verification"]' in read(ENGINE / "room_view.go") and
            all(f'"{field}"' in engine for field in ("peerEntry", "sas-room", "room_context", "saved")),
            "Missing formal room verification IPC")
    view = read(ENGINE / "room_view.go")
    desktop = "\n".join(read(p) for p in APP.glob("*.cs"))
    legacy = ("VerificationSounds", "ToggleReminder_", '"reminders"', "ChirpJoinRequest", "ChirpRequestBrush",
              "ChirpRequestStrokeBrush", "ApplicantNeedsCheck", "JoinChecks", "VerificationTimeLeft", "RoomExpiry",
              "memberResult", "waitingResult", "reservations []string", '["reservations"]')
    combined = desktop + read(APP / "App.xaml") + view + read(ENGINE / "room.go")
    for marker in legacy:
        require(marker not in combined, f"Retired waiting-room presentation: {marker}")
    directory = read(APP / "IdentityDirectory.cs")
    require('"waiting"' not in directory and 'Rows("peers")' in directory and
            all(f'"{key}"' in directory for key in ("source", "room", "session", "entry", "peerEntry",
                                                       "verification", "fingerprint", "account", "device")),
            "Invitation source and active positions must come from the protocol process")
    require('row.Str("source") == "room"' in directory and
            not any(marker in desktop for marker in ("chirp://verify", "VerifyPerson(", '"VerifyFriend"',
                                                      '"ShowMyCode"', '"AccountVerificationCode"')),
            "Friend verification requires a room binding")
    contacts = read(APP / "FriendsPage.cs")
    require('"blacklist"' in contacts and '"blacklist"' in read(ENGINE / "authority.go") and
            not any(action in contacts for action in ("CheckMember(", "ReviewInvitation(", "ViewVerifications", "RoomTargets(")),
            "Friends should show the server blacklist without room verification actions")
    require('v["pairs"]' not in view and 'out["candidate"]' not in view and 'out["revision"]' not in view and
            all(f'"{key}"' in read(APP / "RoomSecurity.cs") for key in
                ("pairs", "myPending", "rosterRevision", "complete", "incomplete", "pending", "limited", "verified", "unsafe", "solo")),
            "Check room progress and the reduced waiting view")
    for name in ("RoomSecurity", "VerificationProgress", "OtherPairs", "MyVerification", "RoomVerification",
                 "VerificationSecurity", "VerificationStep", "OtherPairsSummary", "PairState_", "VerificationAdvice",
                 "VerificationCount", "VerifiedMembers",
                 "CheckDevice_", "ProgressCheck_", "ResumeVerification", "JoinInstruction",
                 "JoinRoom", "EnterRoom_", "CancelEntry", "MicButton", "ListenButton", "TrayOpen", "TrayExit",
                 "ReviewInvitation", "PrivateLabel", "MismatchVerification", "MessageDevices", "AttachmentRecipients"):
        require(f'"{name}"' in desktop, f"Missing room automation ID {name}")
    require("miconjoin" not in (desktop + engine).lower() and '"JoinMic"' not in desktop and '"ConfirmJoinMic"' not in desktop,
            "Joining with the mic on is the default, without a persistent preference or checkboxes")
    for name in ("MuteEntry", "MuteWaiting", "DialogMute", "VerificationMic", "TrayMute"):
        require(f'"{name}"' not in desktop, f"Only the room call bar should control the microphone: {name}")
    require('Rpc("mute", new { entry, group, enabled = false })' in desktop and
            'Notify("mute", new { entry, enabled = true })' in desktop and "audio.CanTransmit(group)" in desktop,
            "Bind unmute to a group, immediate mute to the entry and uplink to a live input")
    for file in ("waiting", "roster", "round", "room", "room_removal", "permit", "trust_identity",
                 "room_verification", "ceremony", "verification", "friends"):
        admission = read(ENGINE / f"{file}.go")
        require('"trusted"' not in admission and '"missing"' not in admission,
                f"Retired room qualification in {file}.go")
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
    require("chirp_voice_valid_source" in expected and "#define CHIRP_FRAME_ABI 2" in header, "Rx source ABI")
    for code, name in enumerate(("trustSet", "trustReady", "trustCheck", "trustView",
                                 "rotateChallenge", "rotateReport", "rotateActivate"), 70):
        require((name, str(code)) in operations, f"Missing report operation {name}={code}")
    require(("roundStart", "63") in operations and "T = [kind, base, roster_revision]" in header and
            "core.run(roundStart, c.round, pack(roster), array(c.kind, base, revision))" in read(ENGINE / "round.go"),
            "ROUND_START requires round, encoded roster and a three-item target")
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
