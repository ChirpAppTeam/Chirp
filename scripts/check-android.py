#!/usr/bin/env python3
"""Check Android room security over V6 with Python 3.11+. No SDK, network, Gradle or signing input."""

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import struct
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
PROFILE_PATH = "/session/profile"
PROFILE = "chirp-room-security-v1"
ATTR = "{http://schemas.android.com/apk/res/android}"
RELEASE_MACHINES = {"arm64-v8a": 183}
DEBUG_MACHINES = {**RELEASE_MACHINES, "x86_64": 62}
NATIVE_LIBS = {"chirp_audio", "chirp_mls", "androidx.graphics.path", "datastore_shared_counter",
               "image_processing_util_jni", "jnidispatch", "livekit_ffi", "lkjingle_peerconnection_so", "surface_util_jni"}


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


def without_comments(source):
    # Preserve quoted URLs. A commented-out operation or request is not a call site.
    return re.sub(r'"(?:\\.|[^"\\])*"|//[^\n]*|/\*.*?\*/',
                  lambda m: m[0] if m[0].startswith('"') else " ", source, flags=re.S)


def buffer_count(rest, apple, where):
    """Direct Swift calls take one array. Kotlin uses a vararg after the operation."""
    rest = rest.lstrip()
    if rest.startswith(")"):
        return 0
    opening = re.match(r",\s*\[" if apple else r",", rest)
    require(opening, f"{where}: expected a direct buffer list")
    stack = ["]" if apple else ")"]
    pairs = {"(": ")", "[": "]", "{": "}"}
    count, item = 0, False
    # Skip nested arrays, calls (e.g. min(a, b)), closures and quoted commas.
    for token in re.compile(r'"(?:\\.|[^"\\])*"|\S').finditer(rest, opening.end()):
        value = token[0]
        if value in ")]}":
            require(value == stack.pop(), f"{where}: unmatched delimiter")
            if not stack:
                require(not apple or rest[token.end():].lstrip().startswith(")"),
                        f"{where}: unexpected argument after buffer list")
                return count + int(item)
        elif value == "," and len(stack) == 1:
            require(item, f"{where}: missing argument")
            count, item = count + 1, False
        else:
            item = True
            if value in pairs:
                stack.append(pairs[value])
    require(False, f"{where}: unterminated buffer list")


def room_buffers():
    # Contents are checked separately by vectors and cross-client room tests.
    counts = {"ROOM_ENTER": 4, "PAIR_START": 4, "PAIR_REPLY": 5, "PAIR_FINISH": 3,
              "PREPARE": 2, "CONSENT": 2, "BUILD": 3, "SWITCH_BEGIN": 1, "ACTIVATE": 4,
              "SUSPEND": 2, "DISCARD": 1, "REMOVE": 1, "RETIRE": 0, "ROOM_LEAVE": 0,
              "AUTH_BEGIN": 0, "AUTH_FINISH": 1,
              "ROUND_START": 3, "TRUST_SET": 2, "TRUST_READY": 1, "VERIFY_READY": 4,
              "TRUST_CHECK": 1, "TRUST_VIEW": 1, "PERMIT_BEGIN": 2, "PERMIT_FINISH": 6,
              "ROTATE_CHALLENGE": 1, "ROTATE_REPORT": 3, "ROTATE_ACTIVATE": 5}
    swift = ROOT / "Client/apple/MLS/Sources/ChirpMLS"
    for platform, files, pattern in (
        ("Android", PKG.rglob("*.kt"), r"\bcall(?:Empty)?\(\s*Op\.(\w+)\b"),
        ("Apple", swift.glob("*.swift"), r"\b(?:call|scalar)\(\s*CHIRP_([A-Z_]+)\b"),
    ):
        seen = set()
        for file in files:
            code = without_comments(file.read_text(encoding="utf-8"))
            for call in re.finditer(pattern, code):
                name = call[1]
                if name not in counts:
                    continue
                where = f"{file.name} {name}"
                buffers = buffer_count(code[call.end():], platform == "Apple", where)
                unit = "buffer" if counts[name] == 1 else "buffers"
                require(buffers == counts[name], f"{where} needs {counts[name]} {unit}, got {buffers}")
                seen.add(name)
        require(seen == counts.keys(), f"missing {platform} room ABI calls {counts.keys() - seen}")
    return len(counts)


def native():
    header = ABI.read_text(encoding="utf-8")
    enum = header.split("enum ChirpOperation {", 1)[1].split("\n};", 1)[0]
    expected = dict(re.findall(r"CHIRP_([A-Z_]+)\s*=\s*(\d+)", enum))
    for server_only in ("DELEGATE", "MANIFEST"):
        expected.pop(server_only)
    source = (PKG / "data/NativeCore.kt").read_text(encoding="utf-8")
    operations = without_comments(source).split("enum class Op(", 1)[-1].split("}", 1)[0]
    provided = dict(re.findall(r"\b([A-Z_]+)\((\d+)\)", operations))
    require(provided == expected, f"ABI op mismatch {provided.items() ^ expected.items()}")
    swift = ROOT / "Client/apple/MLS/Sources/ChirpMLS"
    calls = set()
    for file in swift.glob("*.swift"):
        code = without_comments(file.read_text(encoding="utf-8"))
        calls.update(re.findall(r"\b(?:call|scalar)\(\s*CHIRP_([A-Z_]+)\b", code))
    require(calls == expected.keys(), f"Apple ABI calls missing {sorted(expected.keys() - calls)}, "
                                      f"unexpected {sorted(calls - expected.keys())}")
    voice = (MAIN / "cpp/voice_receiver.cpp").read_text(encoding="utf-8")
    require("#define CHIRP_FRAME_ABI 2" in header and "static_assert(CHIRP_FRAME_ABI == 2)" in voice, "voice ABI")
    signatures = 0
    for kt, cpp, prefix in [
        ("data/NativeCore", "mls_jni.c", "JNI_METHOD"),
        ("media/NativeVoice", "voice_receiver.cpp", "JNI_VOICE"),
        ("media/RNNoiseProcessor", "rnnoise_jni.c", None),
    ]:
        signatures += jni_signatures(kt, cpp, prefix)
    print(f"PASS {len(provided)} Android operation IDs and Apple calls, buffer counts for {room_buffers()} Android and Apple room operations, "
          f"{signatures} JNI declarations and frame ABI")


def go_cases(source):
    """String switch labels, including a comma-separated list spanning multiple lines."""
    return {value for case in re.findall(r'\bcase\s+((?:"[^"]+"\s*,\s*)*"[^"]+")\s*:', source)
            for value in re.findall(r'"([^"]+)"', case)}


def early_routes(server):
    # Resolve actual pre-body dispatches, not a constant definition or the != profile guard.
    constants = dict(re.findall(r'(?m)^\s*const\s+(\w+)\s*=\s*"([^"]+)"', server))
    require(constants.get("ApplicationProfile") == PROFILE, "Go application profile")
    handlers = {}
    for path, method in re.findall(r'if\s+r\.URL\.Path\s*==\s*("[^"]+"|\w+)\s*\{\s*t\.(\w+)\(w,\s*r\)', server):
        handlers[method] = path.strip('"') if path.startswith('"') else constants.get(path)
    require(handlers.get("declareProfile") == PROFILE_PATH, "review Go ProfilePath and declareProfile dispatch")
    require(handlers.get("proxySignal") == "/room/signal", "review duplex signal dispatch")
    require(all(handlers.values()), "unresolved Go tunnel path constant")
    return set(handlers.values())


def server_routes():
    api = ROOT / "internal/httpapi"
    server = without_comments((api / "server.go").read_text(encoding="utf-8"))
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
    routes.update(early_routes(server))
    return routes


def client_routes(sources, *, apple):
    """Read production request expressions, excluding log mappings, tests and fixtures."""
    sources = {name: without_comments(source) for name, source in sources.items()}
    code = "\n".join(sources.values())
    routes = set(re.findall(r'\b(?:post|request|events|open)\(\s*"((?:/[a-z-]+)+)"', code))
    for expr in re.findall(r'\bpost\(([^,\n]+),', sources["IdentitySetup"]):
        routes.update(re.findall(r'"(/[a-z/-]+)"', expr))
    routes.update("/room/group/" + op for op in re.findall(r'\bgroup\([\w.]+,\s*"([a-z]+)"', code))
    group = sources["GroupSession" if apple else "SecureGroup"]
    routes.update("/room/group/" + op for op in re.findall(r'\brequest\("([a-z]+)"', group))
    routes.update("/files/" + op for op in re.findall(r'\bfile\("([a-z]+)"', sources["AttachmentTransport"]))
    if apple:
        tunnel = sources["APIClient"]
        directory = sources["StatusDirectory"]
        constants = dict(re.findall(r'\bstatic let (\w+)\s*=\s*"([^"]+)"', directory))
        require(constants.get("profile") == PROFILE and constants.get("profilePath") == PROFILE_PATH and
                'CBOR.map(["profile": .text(profile)])' in directory, "Apple application profile")
        require(re.search(r'\bawait api\.declareProfile\(\)', tunnel) and
                re.search(r'\brequest\(\s*ChirpProtocol\.profilePath,\s*ChirpProtocol\.declaration,', tunnel) and
                'h2.request(authority:' in tunnel and '(":method", "POST")' in sources["HTTP2"],
                f"missing Apple production POST {PROFILE_PATH}")
        require(constants.get("directoryPath") == "/status/targets" and
                re.search(r'\brequest\(\s*ChirpProtocol\.directoryPath,\s*deadline: \w+,\s*onEvent:', directory) and
                'directory.finish()' in directory and 'api.statusTargets(' in sources["ApplicationSession"],
                "expected finite Apple POST /status/targets")
        for name in re.findall(r'\brequest\(\s*ChirpProtocol\.(\w+)', code):
            require(name in constants, f"unresolved Apple path ChirpProtocol.{name}")
            routes.add(constants[name])
        admin = sources["NativeAdminView"]
        require('post(path).items.map(parse)' in sources["NativeAdministration"], "review Apple admin list requests")
        for expr in re.findall(r'\badminList\(([^,\n]+),', code):
            routes.update(re.findall(r'"(/[a-z/-]+)"', expr))
        routes.update("/admin/" + op for op in re.findall(r'\bAdminAction\("([a-z-]+(?:/[a-z-]+)*)"', admin))
        routes.update("/admin/room/" + op for op in re.findall(r'\bedit\("([a-z-]+)"', admin))
        if '(":path", "/room/signal")' in sources["HTTP2"]:
            routes.add("/room/signal")
    else:
        tunnel = sources["ChirpHttp"]
        require(re.search(r'\bconst val APPLICATION_PROFILE\s*=\s*"' + re.escape(PROFILE) + '"',
                          sources["Protocol"]), "Android application profile")
        require(re.search(r'\bTunnelHttp2\.connect\(', tunnel) and re.search(r'\.declareProfile\(\)', tunnel) and
                re.search(r'\bopen\(\s*"' + re.escape(PROFILE_PATH) + r'"\s*,\s*cborHeaders\(', tunnel) and
                'Header(":method", "POST")' in tunnel and '"profile" to APPLICATION_PROFILE' in tunnel,
                f"missing Android production POST {PROFILE_PATH}")
        require(re.search(r'\bopen\(\s*"/status/targets"\s*,\s*cborHeaders\(', tunnel) and
                re.search(r'\breadDirectory\(', tunnel) and
                re.search(r'\bapi\.statusTargets\(', sources["Authorization"]) and
                not re.search(r'\b(?:post|request|events)\(\s*"/status/targets"', code),
                "expected finite Android POST /status/targets")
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


def friend_entry_points():
    # The JVM tests inspect the encoded bodies. Also catch a second, unbound sender
    # or a UI path that bypasses the application’s formal-room target.
    main = [path for path in PKG.rglob("*.kt") if path.stem != "LogEvent"]
    sources = {path.relative_to(PKG).as_posix(): without_comments(path.read_text(encoding="utf-8"))
               for path in main}
    code = "\n".join(sources.values())
    sas = sources["data/DevicePairing.kt"]
    require(code.count('"/sas/open"') == 2 and code.count('"/sas/join"') == 1 and
            'post("/sas/open", room.openBody())' in sas and 'post("/sas/open", fields("candidate" to tuple))' in sas and
            'post("/sas/join", offer.body())' in sas, "expected only room and pairing SAS senders")
    binding = sources["data/RoomVerification.kt"]
    require(all(field in binding for field in ('"target_device" to peer.id.unhex()', '"room_context" to outgoing.wire()',
                                               '"id" to id, "room_context" to context.wire()', '"id" to id, "hash" to hash'))
            and 'account.requireInvitation(room, invitation)' in sas
            and 'group.verificationState(room)' in sas and 'return msg.confirmationTag()' in sas
            and 'tag.size != 48' in sas and 'it.hex() == ref.fingerprint' in sas,
            "missing formal SAS binding or tag check")
    require('DevicePairing.openFriend(' in sources["ui/MainViewModel.kt"]
            and 'DevicePairing.joinFriend(' in sources["ui/MainViewModel.kt"]
            and 'RoomComparison(' in sources["ui/RoomScreen.kt"]
            and 'ComparisonKind.Friend' in sources["ui/ChirpApp.kt"],
            "expected room-only verification actions")
    require(not re.search(r'\b(?:SearchField|ScanButtons|ShowPairingQr|DevicePairing|invitations)\b', sources["ui/Friends.kt"])
            and "invitations" not in sources["ui/ChirpApp.kt"].partition("fun HomeIcon(")[2].partition("fun ReturnToCall(")[0]
            and not re.search(r'\b(?:PeerTarget|friendCode|AddFriend|VerificationOptions)\b|chirp://verify', code),
            "obsolete Android friend entry point")
    panels = {"ui/RoomScreen.kt", "ui/Verification.kt"}
    for path, source in sources.items():
        if path not in panels:
            require(not re.search(r"\b(?:ReviewVerification|RoomComparison|InvitationNotice|ComparisonDigits)\s*\(", source),
                    f"{path}: room verification must stay inside the call")
    require(not re.search(r"\b(?:rememberSaveable|SavedStateHandle)\b", sources["ui/Verification.kt"]),
            "verification secrets must stay out of saved state")
    print("PASS room-bound friend SAS, separate device pairing and no old friend entry points")


def onboarding_safety():
    setup = without_comments((PKG / "ui/Setup.kt").read_text(encoding="utf-8"))
    require(not re.search(r"\b(?:rememberSaveable|rememberTextFieldState|SavedStateHandle|ClipboardManager)\b", setup),
            "registration and recovery passwords and staged IDs must stay out of saved state and clipboard")
    vm = without_comments((PKG / "ui/MainViewModel.kt").read_text(encoding="utf-8"))
    saved = vm.partition("fun continueSaved(")[2].partition("fun login(")[0]
    setup_login = without_comments((PKG / "data/IdentitySetup.kt").read_text(encoding="utf-8"))
    resume = setup_login.partition("fun resumeAfterUnlock(")[2].partition("internal class ConditionalLoginDenied")[0]
    require("vault.savedLoginMarker(saved, device)" in saved
            and "resumeAfterUnlock(previous) { mode -> api.login(device, mode, ::requireClock) }" in saved
            and "attempt(LoginMode.Resume(previous))" in resume and 'e.code != "REUNLOCK_IDLE"' in resume
            and "attempt(LoginMode.OnlyIfIdle)" in resume and "LoginMode.Manual" not in saved + resume,
            "cold-launch saved login must stay conditional (Resume or OnlyIfIdle)")
    print("PASS onboarding password isolation and conditional saved-login guards")


def mobile_privacy():
    sources = {path.relative_to(PKG).as_posix(): without_comments(path.read_text(encoding="utf-8"))
               for path in PKG.rglob("*.kt")}
    for path, code in sources.items():
        require("SavedStateHandle" not in code, f"{path}: sensitive UI state must stay out of SavedStateHandle")
        require(not re.search(r"\bandroid\.util\.Log\b", code), f"{path}: never log to Android logcat")
        require("setStreamVolume(" not in code, f"{path}: Chirp must never modify Android system volume")
    app = sources["ui/ChirpApp.kt"]
    require(not re.search(r"\baudioEntry\s+by\s+rememberSaveable\b", app),
            "call entry identifiers must stay out of savedInstanceState")
    notice = sources["media/CallNotification.kt"]
    require("NotificationCompat.VISIBILITY_PRIVATE" in notice and "room.name" not in notice and "room.title" not in notice,
            "call notification must stay private without room or member names")
    audio_ctrl = sources["media/AudioControl.kt"]
    room_media = sources["media/RoomMedia.kt"]
    require("echoCancellation = true" in audio_ctrl and "autoGainControl = true" in audio_ctrl and
            "setUseHardwareAcousticEchoCanceler(false)" in room_media and
            "setUseHardwareNoiseSuppressor(false)" in room_media,
            "audio chain must use software WebRTC AEC/AGC without stacking hardware processing")
    print("PASS mobile privacy guards (saved state, logcat, notification, audio chain & system volume)")


def license_sources():
    notices = {
        "assets/ThirdPartyNotices.txt": ROOT / "Client/apple/MLS/Sources/ChirpMLS/Resources/ThirdPartyNotices.txt",
        "assets/licenses/RNNoise-LICENSE.txt": ROOT / "Client/apple/Audio/Sources/ChirpAudio/RNNoise-LICENSE.txt",
        "assets/licenses/livekit/LICENSE": PROJECT / "livekit/src/main/assets/licenses/livekit/LICENSE",
        "assets/licenses/webrtc/LICENSE": MAIN / "cpp/webrtc/LICENSE",
        "assets/licenses/webrtc/PATENTS": MAIN / "cpp/webrtc/PATENTS",
        "assets/licenses/AndroidNotices.txt": MAIN / "assets/licenses/AndroidNotices.txt",
    }
    for asset, path in notices.items():
        require(path.is_file() and path.stat().st_size > 0, f"missing license notice {asset} ({path})")
    return notices


def packaged_licenses(archive, notices):
    names = {i.filename for i in archive.infolist() if not i.is_dir()}
    for asset, path in notices.items():
        require(asset in names, f"missing packaged license {asset}")
        require(archive.read(asset) == path.read_bytes(), f"modified packaged license {asset}")


def routes():
    expected = server_routes()
    shared = ROOT / "Client/apple/Shared"
    apple = production_sources(shared.rglob("*.swift"))
    apple["HTTP2"] = (ROOT / "Client/apple/MLS/Sources/ChirpMLS/HTTP2.swift").read_text(encoding="utf-8")
    android = production_sources(path for path in PKG.rglob("*.kt") if path.stem != "LogEvent")
    for label, sources in (("Android", android), ("Apple", apple)):
        actual = client_routes(sources, apple=label == "Apple")
        require(actual == expected, f"{label} call sites missing {sorted(expected - actual)}, "
                                    f"unexpected {sorted(actual - expected)}")
        tunnel = sources["APIClient" if label == "Apple" else "ChirpHttp"]
        require(all(f'+ "{path}"' in tunnel for path in ("/.well-known/chirp/v6", "/v6/tunnel")),
                f"{label} discovery and tunnel URLs")
        transport = sources["AttachmentTransport"]
        require(re.search(r'/v6/transfers/[^"/]+/chunks/', transport) and
                all(f'"{method}"' in transport for method in ("GET", "PUT")), f"{label} transfer requests")
        print(f"PASS {len(actual)} Go/{label} tunnel paths including {PROFILE_PATH}, discovery, tunnel and chunks")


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


def room_sounds():
    originals = {
        f"sounds/{language}/{name}{language}.mp3": ROOT / "Client/VoiceFiles" / language / f"{name}{language}.mp3"
        for language in ("CN", "EN") for name in ("Join", "Left", "Warning", "SecurityRestored")
    }
    originals["sounds/verification_needed.m4a"] = ROOT / "Client/apple/Shared/Resources/Sounds/VerificationNeeded.m4a"
    manifest = (PROJECT / "app/room-sounds.sha256").read_text(encoding="utf-8").splitlines()
    expected = [f"{hashlib.sha256(path.read_bytes()).hexdigest()}  {name}" for name, path in originals.items()]
    require(sorted(manifest) == sorted(expected), "room sound hashes or paths changed")
    require(not any(path.suffix.lower() in {".mp3", ".m4a"} for path in RES.glob("raw*/*")),
            "obsolete raw room sounds")
    build = (PROJECT / "app/build.gradle.kts").read_text(encoding="utf-8")
    require(all(source in build for source in ('../VoiceFiles/$language/$name$language.mp3', 'VerificationNeeded.m4a',
                                               'verification_needed.m4a', 'dependsOn(prepareTide, prepareRoomSounds)')),
            "room sound packaging")
    return {"assets/" + name: path.read_bytes() for name, path in originals.items()}


def packaged_sounds(archive, cues):
    items = [i for i in archive.infolist() if not i.is_dir() and
             (i.filename.startswith("assets/sounds/") or i.filename.lower().endswith((".mp3", ".m4a")))]
    require(sorted(i.filename for i in items) == sorted(cues), "wrong APK room sound manifest")
    for item in items:
        cue = cues[item.filename]
        require(item.compress_type == ZIP_STORED and item.file_size == len(cue) and archive.read(item) == cue,
                f"missing, modified or compressed APK room cue {item.filename}")


def check_elf(header, machine, name):
    # ELF64 little-endian program headers. zipalign checks the container, not PT_LOAD.
    require(len(header) >= 64 and header[:6] == b"\x7fELF\x02\x01" and
            struct.unpack_from("<H", header, 18)[0] == machine, f"APK native ABI mismatch: {name}")
    start = struct.unpack_from("<Q", header, 32)[0]
    size, count = struct.unpack_from("<HH", header, 54)
    require(size == 56 and start >= 64 and start + count * size <= len(header), f"APK native headers: {name}")
    loads = 0
    for index in range(count):
        kind, _, offset, address, _, _, _, align = struct.unpack_from("<II6Q", header, start + index * size)
        if kind == 1:
            loads += 1
            require(align >= 16384 and align & (align - 1) == 0 and (address - offset) % align == 0,
                    f"APK native PT_LOAD alignment: {name}")
    require(loads, f"APK native library has no PT_LOAD: {name}")


def packaged_native(archive, machines):
    expected = {f"lib/{abi}/lib{lib}.so": machine for abi, machine in machines.items() for lib in NATIVE_LIBS}
    items = [item for item in archive.infolist() if item.filename.endswith(".so")]
    require(sorted(item.filename for item in items) == sorted(expected), "APK native library list or ABIs changed")
    for item in items:
        require(item.compress_type == ZIP_STORED, f"APK compressed native library: {item.filename}")
        check_elf(archive.read(item), expected[item.filename], item.filename)
    print(f"PASS {len(items)} native libraries for {', '.join(machines)} and 16 KiB ELF segments")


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
    cues = room_sounds()
    print("PASS eight original CN/EN room sounds and the verification invitation")
    notices = license_sources()
    print(f"PASS {len(notices)} third-party license notice sources")
    for package, machines in packages:
        with ZipFile(package) as archive:
            items = [i for i in archive.infolist() if i.filename.startswith("assets/artwork/") and not i.is_dir()]
            require(sorted(i.filename for i in items) == sorted(files), f"wrong artwork in {package.name}")
            for item in items:
                source = files[item.filename]
                require(item.file_size == len(source) and archive.read(item) == source,
                        f"{package.name} differs from Apple artwork {item.filename}")
            packaged_sounds(archive, cues)
            packaged_licenses(archive, notices)
            packaged_native(archive, machines)
        print(f"PASS {package.name} contains the original panoramas, uncompressed room cues and bundled licenses")


def main():
    options = argparse.ArgumentParser(description=__doc__)
    options.add_argument("--icons", type=Path, help="Check original Chirp Android Icon Pack v1.0.0 without extracting it")
    options.add_argument("--apk", action="append", default=[], type=Path,
                         help="Check a full Debug APK (arm64-v8a and x86_64). May be repeated.")
    options.add_argument("--release-apk", action="append", default=[], type=Path,
                         help="Check a Release APK (arm64-v8a only). May be repeated.")
    args = options.parse_args()
    resources()
    manifest()
    native()
    routes()
    friend_entry_points()
    onboarding_safety()
    mobile_privacy()
    dependencies()
    packages = [(path, DEBUG_MACHINES) for path in args.apk]
    packages.extend((path, RELEASE_MACHINES) for path in args.release_apk)
    shared_media(packages)
    if args.icons:
        icons(args.icons)


if __name__ == "__main__":
    main()
