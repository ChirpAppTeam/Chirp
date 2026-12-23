#!/usr/bin/env python3
"""Run Apple identity tests against a disposable, pinned HTTPS/WSS Go gateway."""
import asyncio
import contextlib
import ipaddress
import json
import os
import re
from pathlib import Path
import shutil
import socket
import ssl
import sqlite3
import subprocess
import tempfile
import urllib.request

APPLE = Path(__file__).resolve().parents[1]
ROOT = APPLE.parents[1]
BUILD = ROOT / ".build" / "stage4-identity"
TESTS = ("AuthorizationTests AvatarTests ClientLoginTests ClientStateSyncTests DeviceIdentityTests DeviceLoginTests "
         "DevicePairingTests HTTPEventStreamTests IdentityAndFriendsTests ServerConnectionTests").split()


def package(build=BUILD):
    # Use the same non-UI sources as the core package now that both apps link LiveKit.
    manifest = json.loads(subprocess.check_output(["swift", "package", "--package-path", APPLE, "dump-package"]))
    core = next(t for t in manifest["targets"] if t["name"] == "ChirpCore")
    sources = {Path(core["path"]) / f for f in core["sources"]}
    pkg = build / "Package"
    # Rebuild only the generated source links; keep the compiler's incremental cache.
    source, tests = pkg / "Sources" / "ChirpCore", pkg / "Tests" / "ChirpIdentityTests"
    for d in (source, tests):
        if d.exists():
            shutil.rmtree(d)
        d.mkdir(parents=True)
    for p in sorted(sources):
        (source / p.name).symlink_to(APPLE / p)
    (source / "Resources").mkdir()
    for lang in ("en", "zh-Hans"):
        shutil.copytree(APPLE / "Shared/Resources" / (lang + ".lproj"), source / "Resources" / (lang + ".lproj"))
    for name in TESTS:
        (tests / (name + ".swift")).symlink_to(APPLE / "Tests" / (name + ".swift"))
    (tests / "FixtureTrust.swift").symlink_to(APPLE / "Scripts" / "FixtureTrust.swift")
    (tests / "Stage4Integration.swift").symlink_to(APPLE / "Scripts" / "Stage4Integration.swift")
    (pkg / "Package.swift").write_text('''// swift-tools-version: 6.4
import PackageDescription
let package = Package(name: "ChirpIdentityChecks", defaultLocalization: "en", platforms: [.macOS("27.0"), .iOS("27.0")],
    dependencies: [.package(path: %s)],
    targets: [.target(name: "ChirpCore", dependencies: [.product(name: "ChirpMLS", package: "MLS")],
                      resources: [.process("Resources")]),
              .testTarget(name: "ChirpIdentityTests", dependencies: ["ChirpCore", .product(name: "ChirpMLS", package: "MLS")])])
''' % json.dumps(str(APPLE / "MLS")))
    shutil.copyfile(APPLE / "MLS/Package.resolved", pkg / "Package.resolved")
    return pkg


def tls(directory, host="localhost"):
    def openssl(*args):
        subprocess.run(["openssl", *args], cwd=directory, check=True, stdout=subprocess.DEVNULL)
    san = "DNS:localhost" if host == "localhost" else f"IP:{ipaddress.IPv4Address(host)}"
    (directory / "ext").write_text(f"subjectAltName={san}\nextendedKeyUsage=serverAuth\n"
                                  "keyUsage=digitalSignature\nbasicConstraints=critical,CA:false\n")
    for name in ("ca", "server"):
        openssl("ecparam", "-name", "prime256v1", "-genkey", "-out", name + ".key")
    openssl("req", "-new", "-x509", "-sha256", "-days", "1", "-key", "ca.key", "-subj", "/CN=Chirp local tests",
            "-addext", "basicConstraints=critical,CA:true", "-addext", "keyUsage=critical,keyCertSign", "-out", "ca.pem")
    openssl("req", "-new", "-key", "server.key", "-subj", "/CN=" + host, "-out", "server.csr")
    openssl("x509", "-req", "-sha256", "-in", "server.csr", "-CA", "ca.pem", "-CAkey", "ca.key",
            "-CAcreateserial", "-days", "1", "-extfile", "ext", "-out", "server.pem")
    openssl("x509", "-in", "ca.pem", "-outform", "DER", "-out", "anchor.der")
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(directory / "server.pem", directory / "server.key")
    return ctx


async def run(directory, pkg, sim=None, *, ui=False):
    binary = BUILD / "chirp"
    subprocess.run(["sh", "scripts/go.sh", "build", "-o", binary, "./cmd/chirp"], cwd=ROOT, check=True)
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]

    connections = set()

    def drop_connections():
        # Interrupt both sides of every tunnel without waiting for the
        # suspended client to complete a graceful TLS shutdown.
        if not connections:
            raise RuntimeError("no live proxy connections to interrupt")
        for task in list(connections):
            task.cancel()

    async def proxy(reader, writer):
        task = asyncio.current_task()
        connections.add(task)
        upstream = None
        tasks = []
        try:
            incoming, upstream = await asyncio.open_connection("127.0.0.1", port)
            async def forward(src, dst):
                while block := await src.read(65536):
                    # The Mac permit test holds replies after local activation.
                    # Requests, including heartbeats, still reach the real gateway.
                    while dst is writer and (directory / "hold-permit-replies").exists():
                        await asyncio.sleep(.01)
                    dst.write(block)
                    await dst.drain()
            tasks = [asyncio.create_task(forward(reader, upstream)), asyncio.create_task(forward(incoming, writer))]
            await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
        except asyncio.CancelledError:
            writer.transport.abort()
            raise
        finally:
            connections.discard(task)
            if upstream:
                upstream.close()
            writer.close()
            for t in tasks:
                t.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)

    async with await asyncio.start_server(proxy, "127.0.0.1", 0, ssl=tls(directory)) as outer:
        origin = "https://localhost:" + str(outer.sockets[0].getsockname()[1])
        env = {**os.environ, "CHIRP_DATABASE_PATH": str(directory / "chirp.db"), "CHIRP_LISTEN_ADDR": f"127.0.0.1:{port}",
               "CHIRP_TEST_EXEC": str(binary), "CHIRP_TEST_DIR": str(directory)}
        subprocess.run([binary, "init", "--origin", origin, "--root", directory / "offline.chirproot"], env=env, cwd=directory,
                       check=True, input=b"local-only-recovery-password\n", stdout=subprocess.DEVNULL)
        env["CHIRP_TEST_INVITE"] = subprocess.check_output([binary, "invite"], env=env, cwd=directory).decode().splitlines()[0]
        (directory / "offline.chirproot").unlink()
        with (directory / "server.log").open("w") as log, subprocess.Popen([binary, "serve"], env=env, cwd=directory,
                                                                          stdout=log, stderr=log) as go:
            try:
                for _ in range(100):
                    if go.poll() is not None:
                        raise RuntimeError((directory / "server.log").read_text())
                    with contextlib.suppress(OSError):
                        with urllib.request.urlopen(f"http://127.0.0.1:{port}/healthz", timeout=1) as response:
                            if response.status == 200:
                                break
                    await asyncio.sleep(.1)
                else:
                    raise RuntimeError("fixture gateway did not become healthy")
                if sim:
                    await hosted(directory, sim, env, binary, drop_connections, ui=ui)
                else:
                    await checked(["swift", "test", "--package-path", str(pkg), "--scratch-path", str(BUILD / "swift")], env)
            finally:
                go.terminate()
                go.wait(timeout=15)



async def checked(args, env, output=None):
    proc = await asyncio.create_subprocess_exec(*args, env=env, cwd=ROOT, stdout=output, stderr=asyncio.subprocess.STDOUT)
    try:
        code = await asyncio.wait_for(proc.wait(), timeout=900)
    finally:
        if proc.returncode is None:
            proc.kill()
            await proc.wait()
    if code:
        raise RuntimeError(f"{args[0]} exited {code}" + (f" (see {output.name})" if output else ""))


def simctl(*args, stderr=None):
    return subprocess.check_output(["xcrun", "simctl", *args], text=True, stderr=stderr).strip()


async def hosted(directory, sim, env, binary, drop_connections, *, ui):
    base = ["xcodebuild", "-project", str(APPLE / "Chirp.xcodeproj"), "-destination", "platform=iOS Simulator,id=" + sim,
            "-clonedSourcePackagesDirPath", str(ROOT / ".build/apple-packages"), "-disableAutomaticPackageResolution",
            "-derivedDataPath", str(ROOT / ".build/DerivedData-ios-sim"), "-parallel-testing-enabled", "NO"]
    simctl("keychain", sim, "add-root-cert", str(directory / "ca.pem"))
    simctl("spawn", sim, "notifyutil", "-s", "com.apple.BiometricKit.enrollmentChanged", "1", "-p", "com.apple.BiometricKit.enrollmentChanged")
    def current_fixture(*, runner=False, polling=False):
        # CoreSimulator may relocate an app container while installing the test host.
        bundle = "cn.youzifeile.chirp.tests.ui.xctrunner" if runner else "cn.youzifeile.chirp"
        path = simctl("get_app_container", sim, bundle, "data", stderr=subprocess.PIPE if polling else None)
        return Path(path) / "Library/Caches/ChirpIdentityChecks"
    if not ui:
        # Only the hosted suite requires files in the app container before
        # it launches. The UI suite installs the app itself via Xcode.
        build = ROOT / ".build/DerivedData-ios-sim/Build/Products/Debug-iphonesimulator/Chirp.app"
        with (BUILD / "ios-build.log").open("w") as log:
            await checked(base + ["-scheme", "Chirp-iOS-Identity", "build-for-testing"], env, log)
        simctl("install", sim, str(build))
        fixture = current_fixture()
        if fixture.exists():
            shutil.rmtree(fixture)
        fixture.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(directory / "anchor.der", fixture / "anchor.der")
        (fixture / "invite").write_text(env["CHIRP_TEST_INVITE"])
    # The UI runner reads the two public fields from the real receipt view.
    # Use that runner's container only for this isolated, disposable UI site.
    async def operate():
        while True:
            try:
                fixture = await asyncio.to_thread(current_fixture, runner=ui, polling=True)
            except subprocess.CalledProcessError:
                await asyncio.sleep(.3)
                continue
            receipt = fixture / "bootstrap"
            if receipt.exists() and not (fixture / "approved").exists():
                fields = receipt.read_text().splitlines()
                if len(fields) != 2 or not re.fullmatch("[0-9a-f]{64}", fields[0]) or not re.fullmatch("[0-9a-f]{96}", fields[1]):
                    raise ValueError("invalid test bootstrap receipt")
                subprocess.run([binary, "admin", "bootstrap", "--request", fields[0]], env=env, cwd=directory,
                               check=True, input=(fields[1] + "\n").encode(), stdout=subprocess.DEVNULL)
                (fixture / "approved").touch()
            # Drive Apple's simulated Face ID sensor. The OS performs LAContext
            # evaluation and enforces the Keychain ACL inside the actual app.
            if (fixture / "pause-sensor").exists():
                (fixture / "sensor-paused").touch()
            else:
                await asyncio.to_thread(simctl, "spawn", sim, "notifyutil", "-p", "com.apple.BiometricKit_Sim.pearl.match")
            await asyncio.sleep(.6)
    driver = asyncio.create_task(operate())
    try:
        args = ["-scheme", "Chirp-iOS-UI"] if ui else ["-scheme", "Chirp-iOS-Identity"]
        path = BUILD / ("ios-identity-ui.log" if ui else "ios-identity.log")
        runner = {**env, "TEST_RUNNER_CHIRP_TEST_INVITE": env["CHIRP_TEST_INVITE"],
                  "TEST_RUNNER_CHIRP_TEST_APPROVE_SIGNUP": "1" if ui else "0"}
        try:
            with path.open("w") as log:
                await checked(base + args + ["test" if ui else "test-without-building"], runner, log)
        finally:
            for line in path.read_text().splitlines():
                if re.search(r"error:|✘|Test run with|Executed [0-9]+ tests|\*\* TEST ", line):
                    print(line, flush=True)
        if ui:
            if not (current_fixture(runner=True) / "approved").exists():
                raise RuntimeError("UI registration did not reach first-admin approval")
            return

        # Launch the production app with its saved invitation, in a different
        # process from the hosted tests. Observe the real gateway read-only.
        old_pid, account, original, unsent = (current_fixture() / "recovery-relaunch").read_text().splitlines()
        with contextlib.closing(sqlite3.connect((directory / "chirp.db").as_uri() + "?mode=ro", uri=True)) as db:
            def login():
                return db.execute("SELECT login_id, lower(hex(login_device)) FROM members WHERE id=?", (account,)).fetchone()
            if login() != ("", "") or db.execute("SELECT 1 FROM devices WHERE id=?", (bytes.fromhex(unsent),)).fetchone():
                raise RuntimeError("unexpected enrollment or live login before cold launch")
            launched = simctl("launch", "--terminate-running-process", sim, "cn.youzifeile.chirp")
            pid = int(launched.rsplit(":", 1)[1])
            if pid == int(old_pid):
                raise RuntimeError("the identity test process did not restart")
            for _ in range(200):
                session = login()
                if session and session[0] and session[1] == original:
                    break
                await asyncio.sleep(.1)
            else:
                raise RuntimeError("cold app did not log in with its original device")
            # A failed signed-status check closes this login. Keep observing
            # after the initial KEM exchange and while the app enters its lobby.
            await asyncio.sleep(2)
            if login() != session:
                raise RuntimeError("original device login did not survive authorization refresh")
            print(f"iOS interrupted recovery: app PID {old_pid} -> {pid}; original device logged in, candidate unenrolled", flush=True)

            # Exercise both a quick switch and a return after the 60-second
            # authorization deadline, without another Face ID match.
            driver.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await driver
            for seconds in (2, 62):
                simctl("launch", sim, "com.apple.Preferences")
                await asyncio.sleep(2)
                drop_connections()
                await asyncio.sleep(seconds)
                if login() == session:
                    raise RuntimeError("gateway never released the interrupted tunnel")
                if login() != ("", ""):
                    raise RuntimeError("app acquired a new login before foregrounding")
                foreground = simctl("launch", sim, "cn.youzifeile.chirp")
                if int(foreground.rsplit(":", 1)[1]) != pid:
                    raise RuntimeError("simulator restarted the app instead of foregrounding it")
                for _ in range(300):
                    renewed = login()
                    if renewed[0] and renewed[0] != session[0] and renewed[1] == original:
                        break
                    await asyncio.sleep(.1)
                else:
                    raise RuntimeError("foreground did not restore the interrupted login")
                await asyncio.sleep(2)
                if login() != renewed:
                    raise RuntimeError("restored login failed initial authorization")
                session = renewed
                print(f"iOS restored the background login after {seconds}s of tunnel loss without Face ID", flush=True)
            # Cross the first scheduled authorization refresh after returning.
            await asyncio.sleep(22)
            if login() != session:
                raise RuntimeError("restored login failed fresh authorization")
            print("iOS restored the background login after tunnel loss and authorization expiry without Face ID", flush=True)
    finally:
        driver.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await driver


async def main():
    pkg = package()
    with tempfile.TemporaryDirectory(prefix="chirp-stage4-mac-") as tmp:
        await run(Path(tmp), pkg)
    runtimes = json.loads(simctl("list", "-j", "runtimes"))["runtimes"]
    runtime = max((r for r in runtimes if r["isAvailable"] and r["name"].startswith("iOS ") and
                   int(r["version"].split(".")[0]) >= 27), key=lambda r: tuple(map(int, r["version"].split("."))))
    devices = json.loads(simctl("list", "-j", "devicetypes"))["devicetypes"]
    supported = {d["identifier"] for d in runtime["supportedDeviceTypes"]}
    model = next(d["identifier"] for d in devices if d["identifier"] in supported and d["name"].startswith("iPhone"))
    sim = simctl("create", "Chirp Stage 4", model, runtime["identifier"])
    try:
        simctl("boot", sim)
        simctl("bootstatus", sim, "-b")
        # Both suites bootstrap a first administrator. Give each its own
        # ephemeral site and an empty app keychain on this new simulator.
        with tempfile.TemporaryDirectory(prefix="chirp-stage4-ui-") as tmp:
            await run(Path(tmp), pkg, sim, ui=True)
        simctl("uninstall", sim, "cn.youzifeile.chirp")
        simctl("keychain", sim, "reset")
        with tempfile.TemporaryDirectory(prefix="chirp-stage4-ios-") as tmp:
            await run(Path(tmp), pkg, sim)
    finally:
        simctl("shutdown", sim)
        simctl("delete", sim)


if __name__ == "__main__":
    asyncio.run(main())
