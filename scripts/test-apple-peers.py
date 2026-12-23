#!/usr/bin/env python3
"""Exercise Swift, the Windows Go engine and Android Kotlin/JNI in one temporary room on an arm64 Mac."""

import argparse
import contextlib
import json
import os
from pathlib import Path
import platform
import runpy
import signal
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
SOURCES = ROOT / "Client/apple/Scripts/Peers"
BUILD = ROOT / ".build/apple-peers"


def run(*args):
    subprocess.run(args, cwd=ROOT, check=True)


def build(jdk):
    # Each adapter compiles in the client's own test module. The published
    # targets, source trees and dependency caches need no local test hooks.
    os.environ.setdefault("CARGO_HOME", str(ROOT / ".build/cargo-home"))
    os.environ.setdefault("GOCACHE", str(ROOT / ".build/go-cache"))
    os.environ.setdefault("GOMODCACHE", str(ROOT / ".build/go-mod"))
    BUILD.mkdir(parents=True, exist_ok=True)
    run("sh", "scripts/prepare-mls.sh")
    stage4 = runpy.run_path(str(SOURCES.parent / "test-stage4.py"))
    package = stage4["package"](BUILD)
    (package / "Tests/ChirpIdentityTests/ApplePeer.swift").symlink_to(SOURCES / "ApplePeer.swift")
    swift = ["--package-path", package, "--scratch-path", BUILD / "swift"]
    run("swift", "build", "--build-tests", *swift)

    # The Darwin CGo wrapper references the host archive without a target triple.
    run("cargo", "build", "--locked", "--release", "--lib", "--manifest-path", "Client/apple/MLS/native/Cargo.toml",
        "--target-dir", ROOT / ".build/mls-native")
    modfile = BUILD / "windows.mod"
    run(sys.executable, "Client/windows/scripts/Prepare-LiveKit.py", modfile)
    overlay = BUILD / "overlay.json"
    virtual = ROOT / "Client/windows/engine/apple_peers_test.go"
    overlay.write_text(json.dumps({"Replace": {str(virtual): str(SOURCES / "testdata/Windows_test.go")}}))
    run("go", "test", "-c", "-tags", "chirp_native", f"-modfile={modfile}", f"-overlay={overlay}",
        "-o", BUILD / "engine", "./Client/windows/engine")

    android = runpy.run_path(str(ROOT / "scripts/test-android-protocol.py"))
    java = jdk / "bin/java"
    android["OUT"].mkdir(parents=True, exist_ok=True)
    cp = android["kotlin"](java, reports_only=True, extra_sources=[SOURCES / "AndroidPeer.kt"], jar=BUILD / "peer.jar")
    android["native"](jdk)
    return {
        "windows": [BUILD / "engine", "-test.run=^TestApplePeers$", "-test.timeout=130m", "-test.v"],
        "apple": ["swift", "test", "--skip-build", *swift, "--filter", "appleMixedRoom"],
        "android": [java, "--enable-native-access=ALL-UNNAMED", f"-Djava.library.path={android['OUT']}",
                    "-cp", cp, "cn.youzifeile.chirp.data.AndroidPeerKt"],
    }


def stop(proc):
    if proc.poll() is not None:
        return
    with contextlib.suppress(ProcessLookupError):
        os.killpg(proc.pid, signal.SIGTERM)
    try:
        proc.wait(timeout=3)
    except subprocess.TimeoutExpired:
        with contextlib.suppress(ProcessLookupError):
            os.killpg(proc.pid, signal.SIGKILL)
        proc.wait()


def compare(commands, rotations):
    # The gateway is owned by the engine test. Exchange the ephemeral site,
    # public IDs, barriers and protected frames in a private scratch directory.
    # SAS comparisons use pipes so the short codes never pass through a log.
    with tempfile.TemporaryDirectory(prefix="room-", dir=BUILD) as tmp, contextlib.ExitStack() as cleanup:
        directory = Path(tmp)
        for pair in ("aw", "ak", "wk"):
            os.mkfifo(directory / (pair + "-compare"), 0o600)
        env = dict(os.environ, CHIRP_TEST_TRIO=tmp, CHIRP_TRIO_ROTATIONS=str(rotations))
        processes = {}
        for name, command in commands.items():
            log = cleanup.enter_context((BUILD / (name + ".log")).open("w"))
            proc = subprocess.Popen(command, cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT,
                                    start_new_session=True)
            cleanup.callback(stop, proc)
            processes[name] = proc
        end = time.monotonic() + 70 + rotations * 75
        while time.monotonic() < end:
            for name, proc in processes.items():
                if proc.poll() not in (None, 0):
                    raise RuntimeError(f"{name} failed, see {BUILD}/{name}.log")
            if all(p.returncode == 0 for p in processes.values()):
                break
            time.sleep(.1)
        else:
            raise TimeoutError(f"Peer test timed out, see {BUILD}")
        if not all((directory / ("finish-" + name)).is_file() for name in commands):
            raise RuntimeError("A client exited without reaching the final comparison")
    print(f"PASS Swift, Windows engine and Android JVM, 3 verified pairs, 6 directions, {rotations} rotations")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rotations", type=int, metavar="0..100", default=2,
                        help="real scheduled rotations after verification (default 2, about one minute each)")
    args = parser.parse_args()
    if not 0 <= args.rotations <= 100:
        parser.error("--rotations must be between 0 and 100")
    if sys.platform != "darwin" or platform.machine() != "arm64" or not os.environ.get("JAVA_HOME"):
        parser.error("Use an arm64 Mac with Xcode and set JAVA_HOME to a desktop JDK with JNI headers")
    compare(build(Path(os.environ["JAVA_HOME"]).resolve()), args.rotations)
