#!/usr/bin/env python3
"""Check Android V6 contracts with Python 3.11+. No SDK, network, Gradle or signing input."""

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import tomllib
from xml.etree import ElementTree as ET
from zipfile import ZIP_STORED, ZipFile

ROOT = Path(__file__).resolve().parents[1]
PROJECT = ROOT / "Client/android"
APP = PROJECT / "app/src"
MAIN = APP / "main"
RES = MAIN / "res"
PKG = MAIN / "kotlin/cn/youzifeile/chirp"
ABI = ROOT / "Client/apple/MLS/native/include/ChirpMLSNative.h"
ATTR = "{http://schemas.android.com/apk/res/android}"


def require(condition, reason):
    if not condition:
        raise SystemExit(f"Android check failed: {reason}")


def labels(path):
    root = ET.parse(path)
    strings = {}
    errors = {}

    def arguments(key, value):
        require(value, f"{path.name} empty label {key}")
        require(not re.search(r"""(?<!\\)["']""", value), f"escape quote in {key}")
        tokens = Counter(re.findall(r"%(?:[1-9]\d*\$)?[-+#0,(]*\d*(?:\.\d+)?[a-zA-Z]", value))
        if sum(tokens.values()) > 1:
            require(all("$" in token for token in tokens), f"positional arguments needed for {key}")
        return tokens

    for item in root.findall("string"):
        key = item.attrib["name"]
        require(key not in strings, f"{path.name} duplicate label {key}")
        strings[key] = arguments(key, item.text)
    for group in root.findall("plurals"):
        key = "plurals/" + group.attrib["name"]
        forms = {row.attrib["quantity"]: arguments(key, row.text) for row in group.findall("item")}
        require(key not in strings and "other" in forms and len(forms) == len(group), f"invalid plurals for {key}")
        require(all(args == forms["other"] for args in forms.values()), f"different arguments in {key}")
        strings[key] = forms["other"]
    for item in root.findall("string-array[@name='client_error_messages']/item"):
        key, _, message = item.text.partition("=")
        require(re.fullmatch("[A-Z0-9_]{1,80}", key) and key not in errors and message, f"bad error entry {key}")
        require(not re.search(r"""(?<!\\)["']""", message), f"escape quote in error {key}")
        errors[key] = message
    return strings, errors


def resources():
    english, errors = labels(RES / "values/strings.xml")
    chinese, translated_errors = labels(RES / "values-zh-rCN/strings.xml")
    require(english.keys() == chinese.keys(), f"translation keys {english.keys() ^ chinese.keys()}")
    for key, tokens in english.items():
        require(tokens == chinese[key], f"format arguments for {key} differ")
    require(errors.keys() == translated_errors.keys(), "error translations differ")

    defined = set()
    for path in RES.glob("*/*"):
        kind = path.parent.name.split("-")[0]
        if kind == "values":
            for item in ET.parse(path).getroot():
                typ = "array" if item.tag.endswith("-array") else item.tag
                defined.add((typ, item.attrib["name"]))
        else:
            defined.add((kind, path.stem))
    for path in APP.rglob("*.xml"):
        ET.parse(path)
        for ref in re.findall(r"@(\w+)/([\w.]+)", path.read_text(encoding="utf-8")):
            if ref == ("xml", "feature_file_paths") and "debug" in path.parts:
                require((APP / "debug/res/xml/feature_file_paths.xml").exists(), "test provider paths")
            else:
                require(ref in defined, f"{path.name} references missing @{ref[0]}/{ref[1]}")
    for path in APP.rglob("*.kt"):
        for ref in re.findall(r"(?<![.\w])(?:cn\.youzifeile\.chirp\.)?R\.(\w+)\.(\w+)", path.read_text(encoding="utf-8")):
            require(ref in defined, f"{path.name} references missing R.{ref[0]}.{ref[1]}")
    constants = {key for path in PKG.rglob("*.kt")
                 for key in re.findall(r'"([A-Z][A-Z0-9_]+)"', path.read_text(encoding="utf-8"))}
    other = set("AES DELETE DEPRECATION EXCELLENT GET GOOD LOST NORMAL POOR POST PUT UNCHECKED_CAST UNREACHABLE_CODE".split())
    missing = constants - other - errors.keys()
    require(not missing, f"missing localized error codes {sorted(missing)}")
    print(f"PASS resource references, {len(english)} bilingual labels and {len(errors)} localized failures")


def manifest():
    root = ET.parse(MAIN / "AndroidManifest.xml").getroot()
    app = root.find("application")
    for name in ("allowBackup", "usesCleartextTraffic"):
        require(app.get(ATTR + name) == "false", f"check {name}")
    require(app.get(ATTR + "icon") == "@mipmap/ic_chirp_launcher", "launcher")
    require(app.get(ATTR + "roundIcon") == "@mipmap/ic_chirp_launcher_round", "round launcher")
    exported = [item.get(ATTR + "name") for item in app if item.get(ATTR + "exported") == "true"]
    require(exported == [".MainActivity"], f"unexpected exported component {exported}")
    require([(d.get(ATTR + "scheme"), d.get(ATTR + "host")) for d in app.findall(".//data")] ==
            [("chirp", "connect")], "only the site connection link may launch the app")
    service = app.find("service")
    require(service.get(ATTR + "exported") == "false" and
            set(service.get(ATTR + "foregroundServiceType", "").split("|")) == {"phoneCall", "microphone"},
            "call service exposure or type")
    directive = "{http://schemas.android.com/tools}node"
    permissions = {item.get(ATTR + "name").removeprefix("android.permission.") for item in root.findall("uses-permission")
                   if not item.get(directive)}
    removed = {item.get(ATTR + "name") for item in root.iter() if item.get(directive) == "remove"}
    require(removed == {"android.permission.BLUETOOTH", "android.permission.BLUETOOTH_CONNECT",
                        "androidx.core.telecom.internal.MuteStateReceiver"},
            f"review transitive manifest removals {removed}")
    expected = set("""CAMERA INTERNET USE_BIOMETRIC ACCESS_NETWORK_STATE ACCESS_LOCAL_NETWORK MODIFY_AUDIO_SETTINGS
                     RECORD_AUDIO MANAGE_OWN_CALLS FOREGROUND_SERVICE FOREGROUND_SERVICE_PHONE_CALL
                     FOREGROUND_SERVICE_MICROPHONE""".split())
    require(permissions == expected, f"review permission changes {permissions ^ expected}")
    print("PASS source manifest, permissions and launcher declarations")


def jni_signatures(kt, cpp, prefix):
    source = (PKG / f"{kt}.kt").read_text(encoding="utf-8")
    code = (MAIN / "cpp" / cpp).read_text(encoding="utf-8")
    name = "Java_cn_youzifeile_chirp_" + kt.replace("/", "_") + "_"
    require(name in code, f"JNI namespace for {kt}")
    mapping = {
        "Int": "jint", "Long": "jlong", "Boolean": "jboolean", "Unit": "void",
        "ByteArray": "jbyteArray", "Array<out ByteArray>": "jobjectArray",
        "ByteBuffer": "jobject", "LongArray": "jlongArray",
    }

    def jni_type(annotation):
        annotation = annotation.strip().removesuffix("?")
        require(annotation in mapping, f"review JNI mapping for {kt} {annotation}")
        return mapping[annotation]

    expected = {}
    for method, args, result in re.findall(r"external fun (\w+)\(([^)]*)\)(?:[ \t]*:[ \t]*([\w?]+))?", source):
        require(method not in expected, f"unexpected overload in {kt}: {method}")
        parameters = [jni_type(arg.split(":")[-1]) for arg in args.split(",") if arg.strip()]
        expected[method] = (jni_type(result or "Unit"), ["JNIEnv*", "jobject", *parameters])
    require(expected and len(expected) == source.count("external fun "), f"unparsed native method in {kt}")

    implemented = {}
    entry = rf"{prefix}\((\w+)\)" if prefix else rf"{name}(\w+)"
    pattern = rf"JNIEXPORT\s+(\w+)\s+JNICALL\s+{entry}\s*\(([^)]*)\)"
    for result, method, args in re.findall(pattern, code):
        require(method not in implemented, f"unexpected overload in {cpp}: {method}")
        params = [re.sub(r"^JNIEnv\s*\*", "JNIEnv* ", arg.strip()).split()[0] for arg in args.split(",")]
        implemented[method] = (result, params)
    for method in expected.keys() | implemented.keys():
        require(expected.get(method) == implemented.get(method),
                f"{kt}.{method} JNI mismatch {expected.get(method)} vs {implemented.get(method)}")
    return len(expected)


def native():
    header = ABI.read_text(encoding="utf-8")
    enum = header.split("enum ChirpOperation {", 1)[1].split("\n};", 1)[0]
    expected = dict(re.findall(r"CHIRP_([A-Z_]+)\s*=\s*(\d+)", enum))
    for server_only in ("DELEGATE", "MANIFEST"):
        expected.pop(server_only)
    source = (PKG / "data/NativeCore.kt").read_text(encoding="utf-8")
    provided = dict(re.findall(r"\b([A-Z_]+)\((\d+)\)", source))
    require(provided == expected, f"ABI op mismatch {provided.items() ^ expected.items()}")
    voice = (MAIN / "cpp/voice_receiver.cpp").read_text(encoding="utf-8")
    require("#define CHIRP_FRAME_ABI 2" in header and "static_assert(CHIRP_FRAME_ABI == 2)" in voice, "voice ABI")
    signatures = 0
    for kt, cpp, prefix in [
        ("data/NativeCore", "mls_jni.c", "JNI_METHOD"),
        ("media/NativeVoice", "voice_receiver.cpp", "JNI_VOICE"),
        ("media/RNNoiseProcessor", "rnnoise_jni.c", None),
    ]:
        signatures += jni_signatures(kt, cpp, prefix)
    print(f"PASS {len(provided)} client operations, {signatures} JNI declarations and frame ABI")


def go_cases(source):
    """String switch labels, including a comma-separated list spanning multiple lines."""
    return {value for case in re.findall(r'\bcase\s+((?:"[^"]+"\s*,\s*)*"[^"]+")\s*:', source)
            for value in re.findall(r'"([^"]+)"', case)}


def server_routes():
    api = ROOT / "internal/httpapi"
    server = (api / "server.go").read_text(encoding="utf-8")
    files = (api / "transfers.go").read_text(encoding="utf-8")
    routes = set()
    for source in (server, (api / "sessions.go").read_text(encoding="utf-8"), (api / "sas.go").read_text(encoding="utf-8"),
                   (ROOT / "internal/adminhttp/admin.go").read_text(encoding="utf-8")):
        routes.update(path for path in go_cases(source) if path.startswith("/"))
    # Pre-decode body limits also name some group paths. Only the dispatch switch defines valid operations.
    routes = {path for path in routes if not path.startswith("/room/group/")}
    group = server.split('strings.CutPrefix(path, "/room/group/")', 1)[1].split('strings.CutPrefix(path, "/files/")', 1)[0]
    routes.update("/room/group/" + op for op in go_cases(group))
    routes.update("/files/" + op for op in go_cases(files) | set(re.findall(r'\bop == "([a-z-]+)"', files)))
    require('r.URL.Path == "/room/signal"' in server, "review duplex signal dispatch")
    routes.add("/room/signal")
    return routes


def client_routes(sources, *, apple):
    """Read production request expressions, excluding log mappings, tests and fixtures."""
    code = "\n".join(sources.values())
    routes = set(re.findall(r'\b(?:post|request|events|open)\(\s*"((?:/[a-z-]+)+)"', code))
    for expr in re.findall(r'\bpost\(([^,\n]+),', sources["IdentitySetup"]):
        routes.update(re.findall(r'"(/[a-z/-]+)"', expr))
    routes.update("/room/group/" + op for op in re.findall(r'\bgroup\([\w.]+,\s*"([a-z]+)"', code))
    group = sources["GroupSession" if apple else "SecureGroup"]
    routes.update("/room/group/" + op for op in re.findall(r'\brequest\("([a-z]+)"', group))
    routes.update("/files/" + op for op in re.findall(r'\bfile\("([a-z]+)"', sources["AttachmentTransport"]))
    if apple:
        admin = sources["NativeAdminView"]
        routes.update("/admin/" + op for op in re.findall(r'\bAdminAction\("([a-z-]+(?:/[a-z-]+)*)"', admin))
        routes.update("/admin/room/" + op for op in re.findall(r'\bedit\("([a-z-]+)"', admin))
        if '(":path", "/room/signal")' in sources["HTTP2"]:
            routes.add("/room/signal")
    else:
        routes.update(re.findall(r'"(/admin/[a-z/-]+)"', sources["Administration"]))
        require('post("/room/group/$op", payload)' in sources["GroupTransport"] and
                'post("/files/$operation",' in sources["AttachmentTransport"], "review dynamic Android request paths")
    return routes


def production_sources(paths):
    # File names may repeat in different packages (for example data/Friends.kt
    # and ui/Friends.kt). Preserve every call site on case-sensitive and Windows filesystems.
    sources = {}
    for path in sorted(paths):
        sources.setdefault(path.stem, []).append(path.read_text(encoding="utf-8"))
    return {name: "\n".join(parts) for name, parts in sources.items()}


def routes():
    expected = server_routes()
    shared = ROOT / "Client/apple/Shared"
    apple = production_sources(shared.rglob("*.swift"))
    apple["HTTP2"] = (ROOT / "Client/apple/MLS/Sources/ChirpMLS/HTTP2.swift").read_text(encoding="utf-8")
    android = production_sources(path for path in PKG.rglob("*.kt") if path.stem != "LogEvent")
    for label, sources in (("Apple", apple), ("Android", android)):
        actual = client_routes(sources, apple=label == "Apple")
        require(actual == expected, f"{label} V6 call sites missing {sorted(expected - actual)}, "
                                   f"unexpected {sorted(actual - expected)}")
        tunnel = sources["APIClient" if label == "Apple" else "ChirpHttp"]
        require(all(f'+ "{path}"' in tunnel for path in ("/.well-known/chirp/v6", "/v6/tunnel")),
                f"{label} discovery and tunnel URLs")
        transport = sources["AttachmentTransport"]
        require(re.search(r'/v6/transfers/[^"/]+/chunks/', transport) and
                all(f'"{method}"' in transport for method in ("GET", "PUT")), f"{label} transfer requests")
    print(f"PASS {len(expected)} V6 tunnel paths across Go, Apple and Android plus discovery, tunnel and chunks")


def dependencies():
    config = tomllib.loads((PROJECT / "gradle/libs.versions.toml").read_text(encoding="utf-8"))
    versions = config["versions"]
    library = config["libraries"]
    for file in PROJECT.glob("**/build.gradle.kts"):
        if "build" in file.parts:
            continue
        for item in re.findall(r"\blibs\.([\w.]+)", file.read_text(encoding="utf-8")):
            if item == "versions.toml":
                continue
            parts = item.removesuffix(".get").split(".")
            section = parts.pop(0) if parts[0] in ("plugins", "versions") else "libraries"
            require("-".join(parts) in config[section], f"unknown catalog reference libs.{item}")
    release = versions["livekit"]
    require([p.name for p in (PROJECT / "patches").glob("livekit-*.patch")] == [f"livekit-{release}.patch"],
            "LiveKit patch does not match catalog")
    lock = {}
    for line in (PROJECT / "host-tests/classpath.lock").read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#"):
            checksum, role, coordinate = line.split()
            group, module, version = coordinate.split(":")
            require(re.fullmatch("[a-f0-9]{64}", checksum) and role in ("tool", "test"), f"bad pin {module}")
            require((group, module) not in lock, f"duplicate host artifact {module}")
            lock[group, module] = version
    for group, module, version in [
        ("com.squareup.okhttp3", "okhttp-jvm", versions["okhttp"]),
        ("com.squareup.okio", "okio-jvm", library["okio"]["version"]),
        ("org.jetbrains.kotlin", "kotlin-stdlib", versions["kotlin"]),
        ("org.jetbrains.kotlin", "kotlin-compiler-embeddable", versions["kotlin"]),
        ("org.jetbrains.kotlinx", "kotlinx-serialization-json-jvm", versions["serialization"]),
        ("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", versions["coroutines"]),
    ]:
        require(lock.get((group, module)) == version, f"update host pin for {module}")
    print(f"PASS Gradle catalog aliases, LiveKit patch version and {len(lock)} JVM artifact pins")


def icons(path):
    prefix = "Chirp-Android-Icon-Pack/Android/res/"
    with ZipFile(path) as archive:
        names = [i for i in archive.infolist() if i.filename.startswith(prefix) and not i.is_dir()]
        require(len(names) == 48 and len({i.filename for i in names}) == 48, "expected 48 Android icon resources")
        for item in names:
            relative = PurePosixPath(item.filename.removeprefix(prefix))
            require(len(relative.parts) == 2 and ".." not in relative.parts and not relative.is_absolute()
                    and relative.suffix in (".png", ".xml"), "unexpected icon path")
            file = RES / relative
            require(file.is_file() and file.stat().st_size == item.file_size and
                    hashlib.sha256(file.read_bytes()).digest() == hashlib.sha256(archive.read(item)).digest(),
                    f"icon pack mismatch {relative}")
    print("PASS 48 icon pack resource hashes")


def shared_media(packages):
    folder = ROOT / "Client/apple/Shared/Brand.xcassets/ChirpTidePanorama.imageset"
    catalog = json.loads((folder / "Contents.json").read_text(encoding="utf-8"))
    day, night = "ChirpTidePanorama.jpg", "ChirpTidePanorama-dark.jpg"
    expected = {day: [], night: [{"appearance": "luminosity", "value": "dark"}]}
    actual = {item.get("filename"): item.get("appearances", []) for item in catalog["images"]}
    require(actual == expected and len(catalog["images"]) == 2, "recheck the shared day and night artwork")
    files = {"assets/artwork/" + name: (folder / name).read_bytes() for name in expected}
    require(len(set(files.values())) == 2 and all(b.startswith(b"\xff\xd8") for b in files.values()),
            "expected two distinct JPEG panoramas")
    print("PASS separate light and dark Chirp Tide assets")
    sounds = ROOT / "Client/apple/Shared/Resources/Sounds"
    cues = {}
    for local, original in (("join_the_room.mp3", "JoinTheRoom.mp3"),
                            ("left_the_room.mp3", "LeftTheRoom.mp3"),
                            ("verification_needed.m4a", "VerificationNeeded.m4a")):
        cue = (sounds / original).read_bytes()
        require(cue and cue == (RES / "raw" / local).read_bytes(), f"room cue mismatch {local}")
        cues[local] = cue
    print("PASS three original room cues")
    for package in packages:
        with ZipFile(package) as archive:
            items = [i for i in archive.infolist() if i.filename.startswith("assets/artwork/") and not i.is_dir()]
            require(sorted(i.filename for i in items) == sorted(files), f"wrong artwork in {package.name}")
            for item in items:
                source = files[item.filename]
                require(item.file_size == len(source) and archive.read(item) == source,
                        f"{package.name} differs from Apple artwork {item.filename}")
            # R8 shortens resource paths. MediaPlayer opens each clip by file
            # descriptor, which requires an uncompressed entry in the APK.
            for name, cue in cues.items():
                require(any(i.filename.startswith("res/") and i.compress_type == ZIP_STORED
                            and i.file_size == len(cue) and archive.read(i) == cue for i in archive.infolist()),
                        f"{package.name} is missing the uncompressed room cue {name}")
        print(f"PASS {package.name} contains the original panoramas and uncompressed room cues")


def main():
    options = argparse.ArgumentParser(description=__doc__)
    options.add_argument("--icons", type=Path, help="Check original Chirp Android Icon Pack v1.0.0 without extracting it")
    options.add_argument("--apk", action="append", default=[], type=Path,
                         help="Compare packaged artwork and room cues with the Apple originals. May be repeated.")
    args = options.parse_args()
    resources()
    manifest()
    native()
    routes()
    dependencies()
    shared_media(args.apk)
    if args.icons:
        icons(args.icons)


if __name__ == "__main__":
    main()
