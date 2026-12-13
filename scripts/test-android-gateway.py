#!/usr/bin/env python3
"""Run GatewayIntegrationTest on a dedicated running emulator with both debug APKs installed.

Example: python -B scripts/test-android-gateway.py --serial emulator-5554
Add --livekit <local livekit-server executable> for two real WebRTC connections.
Use --silent-frames as well to publish and stop two short streams of generated silence.
Add --rotation to keep the first publication live through an actual scheduled key change.
Add --peer-exit to withdraw the sender during a third publication.
Add --telecom to exercise the foreground call service and notification on a disposable phone emulator.
LiveKit needs ACCESS_LOCAL_NETWORK on API 37+ and RECORD_AUDIO must remain denied.
The caller owns the emulator lifecycle. No Gradle, app installation, or external services.
"""

import argparse
import base64
from contextlib import contextmanager
import importlib.util
import os
from pathlib import Path
import queue
import re
import secrets
import shutil
import socket
import subprocess
import tempfile
import threading
import time
from urllib.parse import parse_qs, urlsplit

from protocol_fixtures import ROOT, fixture_env, local_livekit, loopback_port, stop_process

APP = "cn.youzifeile.chirp.android"
RUNNER = APP + ".test/androidx.test.runner.AndroidJUnitRunner"
CLASS = "cn.youzifeile.chirp.data.GatewayIntegrationTest"


def build_gateway(work, livekit_port=None):
    # Reuse exactly the JVM suite's two-target SFU overlay, but never overwrite its binary.
    spec = importlib.util.spec_from_file_location("android_protocol", Path(__file__).with_name("test-android-protocol.py"))
    suite = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(suite)
    suite.OUT = work
    # Require the installed Go toolchain and cached modules matching the repository's go.sum.
    env = fixture_env(work, GOTOOLCHAIN="local", GOPROXY="off", GONOPROXY="none", GOSUMDB="off",
                      GOENV="off", GOWORK="off", GOFLAGS="-mod=readonly -buildvcs=false")
    suite.run = lambda *cmd: subprocess.run(cmd, cwd=ROOT, check=True, env=env, timeout=240)
    return suite.gateway(livekit_port=livekit_port)


def test_issuer(runtime):
    # This directory was created empty, exclusively for the disposable Go process.
    # Match authorization.Init's single random pair. Never take a key path from the
    # caller, the environment, the emulator, or the server's output.
    sites = [p for p in runtime.iterdir() if re.fullmatch(r"chirp-android-test-[0-9]+", p.name)]
    if len(sites) != 1:
        raise RuntimeError("Expected one fresh gateway fixture")
    path = sites[0] / "keys" / "livekit.keys"
    if path.resolve(strict=True) != path or not path.is_file() or path.stat().st_nlink != 1:
        raise RuntimeError("Unexpected fixture key location")
    with path.open("rb") as source:
        match = re.fullmatch(rb'"([A-Za-z0-9_-]{32})": "([A-Za-z0-9_-]{64})"\n', source.read(104))
    if not match:
        raise RuntimeError("Unexpected fixture issuer format")
    return match[1].decode("ascii"), match[2].decode("ascii")


def output(process):
    # Windows select() does not support subprocess pipes. Bound both startup and instrumentation.
    lines = queue.Queue()

    def read():
        try:
            for line in process.stdout:
                lines.put(line.rstrip())
        finally:
            lines.put(None)

    threading.Thread(target=read, daemon=True).start()
    return lines


def line(lines, timeout):
    try:
        return lines.get(timeout=max(0, timeout))
    except queue.Empty:
        raise TimeoutError("Timed out waiting for the local gateway or instrumentation") from None


@contextmanager
def gateway(work, livekit=None):
    media_port = loopback_port(socket.SOCK_STREAM) if livekit else None
    binary = build_gateway(work, media_port)
    runtime = work.resolve(strict=True) / "runtime"
    runtime.mkdir(mode=0o700)
    with subprocess.Popen([binary], cwd=runtime, env=fixture_env(runtime), stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, encoding="utf-8") as child:
        try:
            lines = output(child)
            invite, cert = line(lines, 30), line(lines, 10)
            if not invite or not cert or not invite.startswith("chirp://connect?"):
                raise RuntimeError("Missing fixture invitation or certificate")
            fields = parse_qs(urlsplit(invite).query, strict_parsing=True)
            origin, = fields["origin"]
            port = urlsplit(origin).port
            if fields["v"] != ["6"] or not port or port < 1024 or origin != f"https://127.0.0.1:{port}":
                raise RuntimeError("Expected a loopback V6 fixture")

            def bootstrap(receipt):
                if not re.fullmatch(r"[0-9a-f]{64} [0-9a-f]{96}", receipt):
                    raise RuntimeError("Invalid fixture receipt")
                child.stdin.write(receipt + "\n")
                child.stdin.flush()
                if line(lines, 10) != "approved":
                    raise RuntimeError("Local gateway did not approve the fixture account")

            issuer = test_issuer(runtime) if livekit else None
            with local_livekit(livekit, work, node_ip="10.0.2.2", port=media_port, issuer=issuer):
                yield f"tcp:{port}", invite, base64.b64decode(cert, validate=True), bootstrap
        finally:
            # EOF lets Go close the HTTP server and SQLite and erase its temporary files.
            try:
                child.stdin.close()
                child.wait(timeout=5)
            except (BrokenPipeError, subprocess.TimeoutExpired):
                stop_process(child)


def encoded(data):
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def diagnostic(status):
    # SDK exception messages can include signalling data. Show the relevant source
    # locations and the test's bounded counters without copying exception text.
    frame = re.fullmatch(
        r"\s*at ((?:cn\.youzifeile\.chirp|io\.livekit\.android|livekit\.org\.webrtc)\."
        r"[\w.$<>-]+\([\w.-]+\.(?:java|kt):\d+\))", status, re.ASCII)
    if frame:
        return frame[1]
    cause = re.fullmatch(
        r"(?:INSTRUMENTATION_STATUS: stack=|Caused by: )((?:[\w$]+\.)+[\w$]*(?:Exception|Error|Failure|Throwable))"
        r"(?:: (.*))?", status, re.ASCII)
    if cause:
        detail = cause[2] or ""
        if re.fullmatch(r"Silent RTP timeout \(PCM=\d+, encrypted=(?:true|false), (?:no remote track|"
                        r"subscribed=(?:true|false), playable=(?:true|false), packets=(?:null|\d+), "
                        r"decrypted=(?:true|false))\)", detail):
            return detail
        return cause[1]
    if status.startswith(("INSTRUMENTATION_FAILED", "INSTRUMENTATION_RESULT: shortMsg=")):
        return "Android instrumentation failed"


def instrument(adb, env, invite, cert, bootstrap, *, media=False, frames=False, peer_exit=False, rotation=False,
               telecom=False):
    nonce = secrets.token_hex(16)
    marker = "INSTRUMENTATION_STATUS: chirp=" + nonce + " "
    steps = ["bootstrap", "accounts", "profile", "paired"]
    arguments = []
    if media:
        arguments.extend(["-e", "chirpMedia", "1"])
        steps.append("livekit-connected")
    steps.extend(["chat", "files", "photo"])
    if rotation:
        arguments.extend(["-e", "chirpRotation", "1"])
        steps.append("livekit-rotation")
    if frames:
        arguments.extend(["-e", "chirpFrames", "1"])
        steps.append("livekit-frames")
    if peer_exit:
        arguments.extend(["-e", "chirpPeerExit", "1"])
        steps.append("livekit-peer-exit")
    if media:
        steps.append("livekit-disconnected")
    if telecom:
        arguments.extend(["-e", "chirpTelecom", "1"])
        steps.extend(["telecom-routes", "telecom-rejoin", "telecom-release"])
    steps.append("complete")
    command = [*adb, "shell", "am", "instrument", "-w", "-r", "-e", "class", CLASS,
               "-e", "chirpRun", nonce, "-e", "chirpInvite", encoded(invite.encode("ascii")),
               "-e", "chirpCert", encoded(cert), *arguments, RUNNER]
    success = finished = False
    with subprocess.Popen(command, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          encoding="utf-8", errors="replace") as test:
        try:
            lines = output(test)
            deadline = time.monotonic() + (320 if rotation else 230)
            while (status := line(lines, deadline - time.monotonic())) is not None:
                if status.startswith(marker):
                    step, _, payload = status.removeprefix(marker).partition(" ")
                    if not steps or steps.pop(0) != step:
                        raise RuntimeError("Unexpected fixture progress")
                    if step == "bootstrap":
                        bootstrap(payload)
                    if step == "telecom-routes":
                        if payload not in ("speaker-only", "switched"):
                            raise RuntimeError("Expected the emulator output test result")
                        print("PASS", step, payload, flush=True)
                    else:
                        print("PASS", step, flush=True)
                elif status == "INSTRUMENTATION_STATUS_CODE: 0":
                    success = True
                elif status == "INSTRUMENTATION_CODE: -1":
                    finished = True
                elif trace := diagnostic(status):
                    print(trace, flush=True)
            if test.wait(timeout=5) or steps or not success or not finished:
                raise RuntimeError("Gateway instrumentation failed or skipped")
        finally:
            if test.poll() is None:
                stop_process(test)
                subprocess.run([*adb, "shell", "am", "force-stop", APP], env=env, timeout=10, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Dedicated emulator serial, e.g. emulator-5554")
    parser.add_argument("--livekit", type=Path, help="Run a local LiveKit server with two microphone-free peers")
    parser.add_argument("--silent-frames", action="store_true",
                        help="With --livekit, send generated silent Opus frames to the app's receiver")
    parser.add_argument("--rotation", action="store_true",
                        help="With --silent-frames, verify continuous publication across a real scheduled rotation")
    parser.add_argument("--peer-exit", action="store_true",
                        help="With --silent-frames, also verify withdrawal and media cleanup during publication")
    parser.add_argument("--telecom", action="store_true",
                        help="With --livekit, verify phone routes, notifications and rapid rejoining on a disposable emulator")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-[0-9]{4,5}", args.serial):
        parser.error("An explicit emulator serial is required")
    if args.silent_frames and not args.livekit:
        parser.error("--silent-frames requires --livekit")
    if args.telecom and not args.livekit:
        parser.error("--telecom requires --livekit")
    if args.peer_exit and not args.silent_frames:
        parser.error("--peer-exit requires --silent-frames")
    if args.rotation and not args.silent_frames:
        parser.error("--rotation requires --silent-frames")
    if args.livekit:
        if not args.livekit.is_file():
            parser.error("Specify an existing local LiveKit server executable")
        args.livekit = args.livekit.resolve(strict=True)
    tool = shutil.which("adb")
    if not tool:
        parser.error("Add the Android SDK platform-tools directory to PATH")
    env = fixture_env()
    for key in ("ADB_SERVER_SOCKET", "ANDROID_ADB_SERVER_ADDRESS", "ANDROID_ADB_SERVER_PORT", "ANDROID_SERIAL"):
        env.pop(key, None)
    adb = [tool, "-H", "127.0.0.1", "-s", args.serial]

    def device(*cmd):
        return subprocess.check_output([*adb, *cmd], env=env, text=True, timeout=15).strip()

    if device("shell", "getprop", "ro.hardware") not in ("ranchu", "goldfish"):
        parser.error("Expected a dedicated Android emulator")
    if RUNNER not in device("shell", "pm", "list", "instrumentation", APP):
        parser.error("Install both current debug APKs on this emulator first")
    if args.livekit:
        print("LiveKit requires RECORD_AUDIO denied and, on API 37+, ACCESS_LOCAL_NETWORK granted. "
              "This test does not change permissions.", flush=True)
    root = ROOT / ".build"
    root.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=root, prefix="android-gateway-") as work:
        with gateway(Path(work), args.livekit) as (port, invite, cert, bootstrap):
            device("reverse", "--no-rebind", port, port)
            try:
                instrument(adb, env, invite, cert, bootstrap, media=args.livekit is not None,
                           frames=args.silent_frames, peer_exit=args.peer_exit, rotation=args.rotation,
                           telecom=args.telecom)
            finally:
                device("reverse", "--remove", port)


if __name__ == "__main__":
    main()
