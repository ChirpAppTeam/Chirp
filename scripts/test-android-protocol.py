#!/usr/bin/env python3
"""Run V6 Android JVM tests and JNI interop against an ephemeral Go gateway, without an Android SDK."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
ANDROID = ROOT / "Client/android"
HOST = ANDROID / "host-tests"
OUT = ROOT / ".build/android-host"
MLS = ROOT / "Client/apple/MLS/native"
CPP = ANDROID / "app/src/main/cpp"
PACKAGE = "cn.youzifeile.chirp"
SOURCE = Path("kotlin/cn/youzifeile/chirp")
DATA = """Protocol Cbor LogEvent NativeCore ChirpHttp Directory DeviceIdentity IdentitySetup LocalStorage AccountIndex Authorization Friends TrustCleanup RoomVerification TrustSync
          SessionRepository Administration DevicePairing ActiveAccount ForegroundRecovery AttachmentCache AttachmentBandwidth AttachmentCrypto AttachmentResume
          AttachmentState AttachmentTransport"""
MEDIA = """GroupIdentity RoomTrust SmoothJoin CallMicrophone RoomReports RoomRotation RoomSecurity RoomPresentation GroupTransport MediaPermit SecureGroup NativeVoice RoomChat RoomAttachments
           PreviewTransform CaptureSettings VoiceActivity TrackDiagnostic RoomCues CuePcm WarningGate"""
PROFILE_TESTS = """data.ProtocolTest data.TunnelProfileTest data.LocalStorageTest data.LogEventTest data.AttachmentCacheTest
                   data.AuthorizationHistoryTest data.ForegroundRecoveryTest data.ExchangeLifecycleTest"""
DIRECTORY_TESTS = "data.DirectoryTest data.DirectoryTunnelTest"
TRUST_TESTS = "data.TrustStoreTest data.TrustSyncTest data.TrustCleanupTest"
TESTS = PROFILE_TESTS + " " + DIRECTORY_TESTS + " " + TRUST_TESTS + """
           data.IdentityVectorTest data.AdministrationTest
           data.AttachmentCryptoTest data.AttachmentBandwidthTest data.AttachmentResumeTest data.AttachmentStateTest
           media.CaptureSettingsTest media.CallMicrophoneTest media.VoiceActivityTest media.TrackDiagnosticTest media.MediaPermitTest media.RoomIdentityTest media.RoomChatTest media.SecureGroupTest
           media.RoomReportsTest media.RoomRotationTest media.RoomSecurityTest media.RoomPresentationTest media.RoomVerificationTest media.SmoothJoinTest media.RoomPresenceTrackerTest media.RoomCuesTest media.CuePcmTest"""


def run(*args):
    subprocess.run(args, cwd=ROOT, check=True)


def dependencies():
    cache = OUT / "maven"
    cache.mkdir(exist_ok=True)
    jars = {"tool": [], "test": []}
    for line in (HOST / "classpath.lock").read_text().splitlines():
        if not line or line.startswith("#"):
            continue
        checksum, scope, coordinate = line.split()
        group, name, version = coordinate.split(":")
        filename = f"{name}-{version}.jar"
        jar = cache / filename
        if not jar.exists():
            path = f"{group.replace('.', '/')}/{name}/{version}/{filename}"
            print("Fetching", coordinate, flush=True)
            with urllib.request.urlopen("https://repo.maven.apache.org/maven2/" + path, timeout=90) as stream:
                with tempfile.NamedTemporaryFile(dir=cache, delete=False) as part:
                    shutil.copyfileobj(stream, part)
            temp = Path(part.name)
            if hashlib.sha256(temp.read_bytes()).hexdigest() != checksum:
                temp.unlink()
                raise RuntimeError(f"Checksum mismatch for {coordinate}")
            temp.replace(jar)
        if hashlib.sha256(jar.read_bytes()).hexdigest() != checksum:
            raise RuntimeError(f"Checksum mismatch for {jar}")
        jars[scope].append(str(jar))
    return os.pathsep.join(jars["tool"] + jars["test"]), os.pathsep.join(jars["test"])


def kotlin(java, *, profile_only=False, directory_only=False, trust_only=False, content_only=False, waiting_only=False,
           reports_only=False, extra_sources=(), jar=None):
    compiler, libraries = dependencies()
    src = ANDROID / "app/src"
    main = src / "main" / SOURCE
    test = src / "test" / SOURCE
    selected = PROFILE_TESTS if profile_only else TESTS
    if directory_only:
        selected = DIRECTORY_TESTS + " data.AuthorizationHistoryTest data.ForegroundRecoveryTest data.ProtocolTest"
    if trust_only:
        selected = (TRUST_TESTS + " data.AuthorizationHistoryTest data.DirectoryTest data.ProtocolTest"
                    " data.ExchangeLifecycleTest data.AdministrationTest media.RoomVerificationTest media.SmoothJoinTest media.RoomChatTest")
    if content_only:
        selected = ("media.RoomIdentityTest media.RoomPresentationTest media.RoomChatTest media.TrackDiagnosticTest data.AttachmentCacheTest"
                    " data.AttachmentCryptoTest data.AttachmentBandwidthTest data.AttachmentResumeTest data.AttachmentStateTest")
    if waiting_only:
        selected = ("media.SmoothJoinTest media.CallMicrophoneTest media.CaptureSettingsTest media.SecureGroupTest media.RoomPresenceTrackerTest media.RoomCuesTest media.CuePcmTest"
                    " data.AdministrationTest media.RoomIdentityTest")
    if reports_only:
        selected = ("media.RoomReportsTest media.RoomRotationTest media.RoomSecurityTest media.RoomPresentationTest media.MediaPermitTest media.SecureGroupTest media.SmoothJoinTest"
                    " media.CaptureSettingsTest media.CallMicrophoneTest media.VoiceActivityTest"
                    " data.IdentityVectorTest data.ProtocolTest")
    classes = [f"{PACKAGE}.{name}" for name in selected.split()]
    jar = jar or OUT / "suite.jar"
    run(java, "--enable-native-access=ALL-UNNAMED", "-XX:TieredStopAtLevel=1", "-Xmx1500m", "-cp", compiler,
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-jvm-target", "17", "-no-stdlib", "-no-reflect",
        "-classpath", libraries, "-d", jar, HOST / "Interop.kt", HOST / "MultiParty.kt", HOST / "RoomFaults.kt",
        HOST / "Transfers.kt", HOST / "SasInterop.kt",
        HOST / "Signal.kt", HOST / "DirectoryInterop.kt", HOST / "TrustInterop.kt", HOST / "ReportsInterop.kt",
        src / "androidTest" / SOURCE / "data/NativeVectors.kt", src / "androidTest" / SOURCE / "data/AdmissionGate.kt",
        src / "androidTest" / SOURCE / "data/WarningTrial.kt", src / "androidTest" / SOURCE / "data/EndpointExchange.kt",
        src / "androidTest" / SOURCE / "data/RotationEvidence.kt",
        test / "data/Vectors.kt", test / "data/TunnelPeer.kt", test / "media/RoomFixtures.kt",
        *(main / "data" / f"{name}.kt" for name in DATA.split()),
        *(main / "media" / f"{name}.kt" for name in MEDIA.split()),
        *(test / (name.replace(".", "/") + ".kt") for name in TESTS.split()), *extra_sources)
    cp = os.pathsep.join([str(jar), libraries, str(ROOT / "internal/identity/testdata"),
                         str(ROOT / "internal/group/testdata"), str(ROOT / "internal/testv6/testdata")])
    run(java, "-cp", cp, "org.junit.runner.JUnitCore", *classes)
    return cp


def native(jdk):
    # Choose the installed toolchain explicitly. A desktop run needs no mobile Rust targets.
    pin = re.search(r'^channel = "([^"]+)"', (ROOT / "rust-toolchain.toml").read_text(), re.MULTILINE)
    os.environ.setdefault("RUSTUP_TOOLCHAIN", pin.group(1))
    version = subprocess.check_output(["rustc", "-vV"], cwd=ROOT, text=True)
    target = next(line[6:] for line in version.splitlines() if line.startswith("host: "))
    if os.name != "nt":
        os.environ.setdefault("CARGO_HOME", str(ROOT / ".build/cargo-home"))
    cargo = ROOT / ".build/mls-native"
    run("cargo", "build", "--locked", "--release", "--target", target, "--manifest-path", MLS / "Cargo.toml",
        "--target-dir", cargo)
    system = platform.system().lower()
    if system == "windows":
        # Run in a Visual Studio x64 developer shell. Build the same JNI and
        # WebRTC frame hooks as the APK, with the desktop JDK's JNI headers.
        flags = ["/nologo", "/MD", "/utf-8", "/O2", "/I", jdk / "include", "/I", jdk / "include/win32",
                 "/I", MLS / "include", "/I", CPP / "webrtc"]
        run("cl", *flags, "/std:c11", "/c", CPP / "mls_jni.c", f"/Fo{OUT / 'mls.obj'}")
        run("cl", *flags, "/std:c++20", "/DCHIRP_HOST_FRAME_TEST", "/EHsc", "/GR-", "/LD", f"/Fo{OUT}\\", CPP / "voice_receiver.cpp",
            HOST / "Frames.cpp", OUT / "mls.obj", cargo / target / "release/chirp_mls_native.lib",
            "/link", f"/OUT:{OUT / 'chirp_mls.dll'}", f"/IMPLIB:{OUT / 'chirp_mls.lib'}",
            "mincore.lib", "ws2_32.lib", "bcrypt.lib",
            "ntdll.lib", "userenv.lib", "advapi32.lib")
        return
    flags = ["-fPIC", "-Wall", "-Werror", "-I", jdk / "include", "-I", jdk / "include" / system,
             "-I", MLS / "include", "-I", CPP / "webrtc"]
    archive = cargo / target / "release/libchirp_mls_native.a"
    link = ["-dynamiclib", "-o", OUT / "libchirp_mls.dylib"] if system == "darwin" else [
        "-shared", "-o", OUT / "libchirp_mls.so", "-ldl", "-lpthread", "-lm"]
    run("clang", "-std=c11", *flags, "-c", CPP / "mls_jni.c", "-o", OUT / "mls.o")
    run("clang++", "-std=c++20", "-DCHIRP_HOST_FRAME_TEST", "-fno-rtti", *flags, OUT / "mls.o", CPP / "voice_receiver.cpp",
        HOST / "Frames.cpp", archive, *link)


def gateway(*, livekit_port=None):
    binary = OUT / ("gateway.exe" if os.name == "nt" else "gateway")
    command = (["go"] if os.name == "nt" else ["sh", "scripts/go.sh"]) + ["build", "-o", binary]
    entry = HOST / "testdata/gateway.go"
    # Only change the two fixed SFU addresses in this test process. Keep the
    # production proxy, stream handler, authentication, and admission checks intact.
    server = ROOT / "internal/httpapi/server.go"
    source = server.read_text()
    fixtures = {}
    if livekit_port is None:
        destinations = {'"ws://livekit:7880/rtc/v1"': "androidSignalURL", '"http://livekit:7880"': "androidPeer.URL"}
        fixtures[str(server.with_name("androidfixture.go"))] = str(HOST / "testdata/relay/fixture.go")
    else:
        if type(livekit_port) is not int or not 1024 <= livekit_port <= 65535:
            raise ValueError("Invalid local LiveKit port")
        destinations = {
            '"ws://livekit:7880/rtc/v1"': f'"ws://127.0.0.1:{livekit_port}/rtc/v1"',
            '"http://livekit:7880"': f'"http://127.0.0.1:{livekit_port}"',
        }
    for address, local in destinations.items():
        if source.count(address) != 1:
            raise RuntimeError("Update the Android signal test for the current SFU destination")
        source = source.replace(address, local)
    with tempfile.TemporaryDirectory(dir=OUT) as directory:
        copy = Path(directory) / "server.go"
        copy.write_text(source)
        overlay = Path(directory) / "overlay.json"
        overlay.write_text(json.dumps({"Replace": {str(server): str(copy), **fixtures}}))
        run(*command, "-overlay", overlay, entry)
    return binary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rotation", action="store_true", help="Wait through the real scheduled key rotation")
    parser.add_argument("--unit-only", action="store_true", help="Only run portable JVM tests, skipping Rust, JNI and Go")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--profile-only", action="store_true",
                       help="Run tunnel and storage tests, stopping gateway interop before registration")
    group.add_argument("--directory-only", action="store_true",
                       help="Run finite directory tests and measure isolated gateway login and refresh")
    group.add_argument("--trust-only", action="store_true",
                       help="Check trust storage, cleanup, room SAS bindings, isolated pairing and recovery without joining rooms")
    group.add_argument("--content-only", action="store_true",
                       help="Run synthetic room identity, chat and attachment JVM tests without a gateway")
    group.add_argument("--waiting-only", action="store_true",
                       help="Run room selection, waiting reports and withdrawal JVM tests without a gateway")
    group.add_argument("--reports-only", action="store_true",
                       help="Check room report vectors and the desktop JNI ABI without starting a gateway")
    group.add_argument("--windows-peer", type=Path, metavar="ENGINE.TEST.EXE",
                       help="Exchange files and SAS with Windows. Add --rotation for two timed protocol switches (no SFU)")
    args = parser.parse_args()
    if (args.profile_only or args.directory_only or args.trust_only or args.content_only or args.waiting_only
            or args.reports_only or args.unit_only) and args.rotation:
        parser.error("Focused tests do not run the rotation suite")
    if args.windows_peer and args.unit_only:
        parser.error("Windows interop requires the gateway and JNI")
    if args.windows_peer and (os.name != "nt" or not args.windows_peer.is_file() or
                              not args.windows_peer.with_name("chirp_mls_native.dll").is_file()):
        parser.error("Supply a Windows protocol test executable with its native core")
    if not os.environ.get("JAVA_HOME"):
        parser.error("Set JAVA_HOME to a desktop JDK with JNI headers")
    jdk = Path(os.environ["JAVA_HOME"]).resolve()
    java = jdk / "bin/java"
    OUT.mkdir(exist_ok=True, parents=True)
    cp = kotlin(java, profile_only=args.profile_only, directory_only=args.directory_only, trust_only=args.trust_only,
                content_only=args.content_only, waiting_only=args.waiting_only, reports_only=args.reports_only)
    if args.unit_only or args.content_only or args.waiting_only:
        return
    if os.name == "nt" and not shutil.which("cl"):
        parser.error("Use a Visual Studio x64 developer shell with C++ build tools")
    native(jdk)
    if args.reports_only:
        run(java, "--enable-native-access=ALL-UNNAMED", f"-Djava.library.path={OUT}", "-cp", cp,
            PACKAGE + ".data.InteropKt", "--reports-only")
        return
    binary = gateway()
    os.environ["CHIRP_TEST_ROTATION"] = "1" if args.rotation else "0"
    run(java, "--enable-native-access=ALL-UNNAMED", f"-Djava.library.path={OUT}", "-cp", cp,
        PACKAGE + ".data.InteropKt", binary, *(["--profile-only"] if args.profile_only else []),
        *(["--directory-only"] if args.directory_only else []), *(["--trust-only"] if args.trust_only else []),
        *(["--windows-peer", sys.executable, "-B", "-X", "utf8", HOST / "windows_peer.py", args.windows_peer.resolve()]
          if args.windows_peer else []))


if __name__ == "__main__":
    main()
