#!/usr/bin/env python3
"""V6 Apple room acceptance. The historical filename is still used by callers."""
import contextlib
from pathlib import Path
import os
import plistlib
import re
import runpy
import shutil
import socket
import subprocess
import tempfile
import time
import uuid

from apple_test_sources import copy_test_sources

ROOT = Path(__file__).resolve().parents[1]
APPLE = ROOT / "Client/apple"
BUILD = ROOT / ".build"
PACKAGES = BUILD / "apple-packages"
FIVE = "CHIRP_ROOM_REJOINS" in os.environ
BASELINE = "CHIRP_ROOM_BASELINE" in os.environ
WAITING = os.environ.get("CHIRP_ROOM_WAITING")
STEADY = os.environ.get("CHIRP_ROOM_STEADY")
LOG = BUILD / ("room-five-" + uuid.uuid4().hex[:10] if FIVE else "room-checks")
IMAGE = "chirp-stage5:five-rejoins" if FIVE else "chirp-stage5:local"
if BASELINE:
    LOG = BUILD / ("room-baseline-" + uuid.uuid4().hex[:10])
    IMAGE = "chirp-stage5:join-baseline"
    BUILD = BUILD / "room-join-timing"
if WAITING is not None:
    LOG = BUILD / ("room-waiting-" + uuid.uuid4().hex[:10])
    IMAGE = "chirp-stage5:waiting"

if STEADY is not None:
    LOG = BUILD / ("room-steady-" + uuid.uuid4().hex[:10])
    IMAGE = "chirp-stage5:steady"
    BUILD = BUILD / "room-steady-timing"

# Optional, only on the temporary SFU's own egress. Both test hosts wait
# between intervals and verify that every decoded path resumes.
NETWORK_CASES = [
    ("clean", 10, "loss 0%"),
    ("one", 10, "loss 1%"),
    ("five", 10, "loss 5%"),
    ("ten", 10, "loss 10%"),
    ("outage", 2, "loss 100%"),
    ("reorder", 10, "delay 35ms 8ms reorder 15% 50% duplicate 1%"),
    ("limited", 10, "limit 70 rate 720kbit"),
]

# One impairment per run. Install only after both test hosts have observed
# complete audio reports, so a slow setup cannot consume the control window.
STEADY_NETWORK = {
    "control-50ms": ("app", "delay 50ms"),
    "control-150ms": ("app", "delay 150ms"),
    "control-300ms": ("app", "delay 300ms"),
    "media-loss-1": ("livekit", "loss 1%"),
    "media-loss-5": ("livekit", "loss 5%"),
}


def output(*args, **kwargs):
    return subprocess.check_output(args, cwd=ROOT, text=True, **kwargs).strip()


def simctl(*args):
    return output("xcrun", "simctl", *args)


def settle_simulator(sim):
    # bootstatus can return while first-boot jobs still occupy most cores.
    # Sample only the test simulator's process tree. No room exists yet.
    start = time.monotonic()
    quiet = 0
    peak = 0.0
    root = int(simctl("spawn", sim, "launchctl", "managerpid"))
    while time.monotonic() - start < 180:
        children, cpu = {}, {}
        for line in output("ps", "-A", "-o", "pid=,ppid=,%cpu=", env=dict(os.environ, LC_ALL="C")).splitlines():
            pid, parent, percent = line.split()
            children.setdefault(int(parent), []).append(int(pid))
            cpu[int(pid)] = float(percent)
        if root not in cpu:
            raise RuntimeError("Lost the test simulator during startup")
        pending, total = [root], 0.0
        while pending:
            pid = pending.pop()
            total += cpu[pid]
            pending.extend(children.get(pid, ()))
        peak = max(peak, total)
        quiet = quiet + 1 if total < 100 else 0
        if quiet == 10:
            break
        time.sleep(1)
    print("Measured simulator startup", round(time.monotonic() - start, 1), "s, peak CPU %", round(peak, 1),
          "settled" if quiet == 10 else "still busy, report separately", flush=True)


def port(kind, address="127.0.0.1"):
    with socket.socket(type=kind) as s:
        s.bind((address, 0))
        return s.getsockname()[1]


def xcode(platform, sim):
    mac = platform == "macOS"
    bundle = "waiting" if WAITING else "baseline" if BASELINE else "roomcheck"
    return ["xcodebuild", "-project", APPLE / "Chirp.xcodeproj", "-scheme", f"Chirp-{platform}-Room",
            "-destination", "platform=macOS,arch=arm64" if mac else "platform=iOS Simulator,id=" + sim,
            "-derivedDataPath", BUILD / ("DerivedData-mac" if mac else "DerivedData-ios-sim"),
            "-clonedSourcePackagesDirPath", PACKAGES, "-disableAutomaticPackageResolution",
            "-parallel-testing-enabled", "NO",
            *(["OTHER_SWIFT_FLAGS=$(inherited) -DCHIRP_JOIN_TIMING"] if BASELINE or STEADY else []),
            *([f"PRODUCT_BUNDLE_IDENTIFIER=cn.youzifeile.chirp.{bundle}.$(TARGET_NAME:rfc1034identifier)"] if mac else []),
            *(["CODE_SIGN_IDENTITY=-", "CODE_SIGN_ENTITLEMENTS=", "DEVELOPMENT_TEAM="] if mac else [])]


def build(sim):
    LOG.mkdir(parents=True, exist_ok=True)
    for platform in ("macOS", "iOS"):
        with (LOG / (platform + "-build.log")).open("w") as log:
            subprocess.run(xcode(platform, sim) + ["build-for-testing"], cwd=ROOT, check=True, stdout=log, stderr=subprocess.STDOUT)


def prepare_join_probes():
    # Reuse the Stage 5 final-receipt probe only in the measurement package.
    # All other packages and application sources come from this checkout.
    global APPLE
    source = ROOT / "Client/apple"
    APPLE = BUILD / "apple"
    APPLE.mkdir(parents=True, exist_ok=True)
    copy_test_sources(APPLE)
    ignore = shutil.ignore_patterns(".build", ".swiftpm", "xcuserdata", "__pycache__")
    for name in ("Voice", "Chirp.xcodeproj"):
        shutil.copytree(source / name, APPLE / name, dirs_exist_ok=True, symlinks=True, ignore=ignore)
    for name in ("Audio", "MLS", "Vendor", "LiveKitSupport", "iOS", "macOS", "Scripts"):
        if not (APPLE / name).exists():
            (APPLE / name).symlink_to(source / name, target_is_directory=True)
    relative = APPLE.relative_to(ROOT)
    subprocess.run(["git", "apply", "--directory=" + str(relative),
                    "scripts/room-waiting-timing.patch"], cwd=ROOT, check=True)


@contextlib.contextmanager
def services(directory, *, address="127.0.0.1", image=None, isolated=True):
    image = IMAGE if image is None else image
    name = "chirp-check-" + uuid.uuid4().hex[:10]
    tcp, udp = port(socket.SOCK_STREAM, address), port(socket.SOCK_DGRAM, address)
    host = "localhost" if address == "127.0.0.1" else address
    origin = f"https://{host}:{tcp}"
    runpy.run_path(str(APPLE / "Scripts/test-stage4.py"))["tls"](directory, host)
    data = directory / "data"
    data.mkdir(mode=0o700)
    cli = ["docker", "run", "--rm", "-i", "-v", f"{data}:/data", image]
    output(*cli, "init", "--origin", origin, "--root", "/data/offline.chirproot",
           input=uuid.uuid4().hex + "\n")
    (data / "offline.chirproot").unlink()
    invite = output(*cli, "invite").splitlines()[0]
    live = (ROOT / "deploy/livekit.yaml.example").read_text()
    live = re.sub(r'node_ip: "[^"]+"', f'node_ip: "{address}"\n  advertise_internal_ip: true', live)
    (directory / "livekit.yaml").write_text(live.replace("udp_port: 7882", f"udp_port: {udp}"))
    front = (ROOT / "deploy/nginx-upstreams.example.conf").read_text()
    front = front.replace("127.0.0.1:18115", "app:18115").replace("chirp.example.org", host)
    front = front.replace("/path/to/chirp/fullchain.pem", "/etc/server.pem").replace("/path/to/chirp/privkey.pem", "/etc/server.key")
    (directory / "nginx.conf").write_text(front)
    containers = []
    output("docker", "network", "create", name)

    def start(alias, *args):
        container = name + "-" + alias
        output("docker", "run", "-d", *(["--log-driver", "none"] if isolated and not BASELINE else []), "--name", container, "--network", name,
               "--network-alias", alias, *args)
        containers.append(container)

    try:
        start("livekit", "--platform", "linux/amd64", "--user", "65532:65532", "-p", f"{address}:{udp}:{udp}/udp",
              "-v", f"{data}/keys/livekit.keys:/etc/livekit.keys:ro", "-v", f"{directory}/livekit.yaml:/etc/livekit.yaml:ro",
              "livekit/livekit-server:v1.13.11", "--config", "/etc/livekit.yaml")
        start("app", "-v", f"{data}:/data", "-v", f"{data}/keys:/data/keys:ro", "-e", "CHIRP_PUBLIC_ORIGIN=" + origin, image)
        start("nginx", "-p", f"{address}:{tcp}:443", "-v", f"{directory}/nginx.conf:/etc/nginx/conf.d/default.conf:ro",
              "-v", f"{directory}/server.pem:/etc/server.pem:ro", "-v", f"{directory}/server.key:/etc/server.key:ro", "nginx:alpine")
        fetch = ["curl", "--noproxy", "*", "-s", "--max-time", "3", "--cacert", directory / "ca.pem", "-w", "%{http_code}", "-o", "/dev/null"]
        for _ in range(80):
            try:
                if output(*fetch, origin + "/healthz") == "200":
                    break
            except subprocess.CalledProcessError:
                pass
            time.sleep(.25)
        else:
            raise RuntimeError("Docker health check failed")
        if output(*fetch, origin + "/rtc") != "404":
            raise RuntimeError("Public /rtc must be closed")
        print("PASS app + LiveKit + nginx HTTPS, public /rtc denied", flush=True)
        yield name + "-app", invite
    finally:
        for c in reversed(containers):
            if BASELINE:
                if c.endswith("-app"):
                    lines = subprocess.run(["docker", "logs", c], stdout=subprocess.PIPE, stderr=subprocess.STDOUT).stdout
                    (LOG / "server.log").write_bytes(b"".join(line for line in lines.splitlines(True) if line.startswith(b"Baseline ")))
            elif not isolated:
                with (LOG / (c.split("-")[-1] + ".log")).open("w") as log:
                    subprocess.run(["docker", "logs", c], stdout=log, stderr=subprocess.STDOUT)
            subprocess.run(["docker", "rm", "-f", c], stdout=subprocess.DEVNULL)
        output("docker", "network", "rm", name)


def qos(container, entrypoint, *args):
    # No host network, host mounts, or privileges outside the test network
    # namespace. The optional helper image must already be built locally.
    return output("docker", "run", "--rm", "--pull=never", "--read-only",
                  "--network", "container:" + container, "--cap-drop", "ALL", "--cap-add", "NET_ADMIN",
                  "--entrypoint", entrypoint, "chirp-synthetic-qos:local", *args)


def measure_network(sfu, label, seconds, rule):
    stats = qos(sfu, "sh", "-ec",
                'tc qdisc add dev eth0 root netem "$@"\n'
                'trap "tc qdisc del dev eth0 root" EXIT\n'
                'sleep "$0"\n'
                'tc -s qdisc show dev eth0', str(seconds), *rule.split())
    print("Measured SFU", label, seconds, stats, flush=True)


@contextlib.contextmanager
def steady_network(app, profile):
    service, rule = STEADY_NETWORK[profile]
    target = app.removesuffix("-app") + "-" + service
    qos(target, "tc", "qdisc", "add", "dev", "eth0", "root", "netem", *rule.split())
    print("Applying steady network profile", profile, flush=True)
    try:
        yield
    finally:
        try:
            stats = qos(target, "tc", "-s", "qdisc", "show", "dev", "eth0")
            (LOG / "netem.log").write_text(profile + "\n" + stats + "\n")
            print("Measured steady network", profile, stats, flush=True)
        finally:
            qos(target, "tc", "qdisc", "del", "dev", "eth0", "root")
    if "qdisc netem" not in stats or not re.search(r"Sent [1-9]\d* bytes", stats):
        raise RuntimeError("No traffic measured through " + profile)


def configuration():
    rotations = int(os.environ.get("CHIRP_ROOM_ROTATIONS", "0"))
    profile = os.environ.get("CHIRP_ROOM_STEADY_NETEM")
    if profile is not None and (not STEADY or profile not in STEADY_NETWORK):
        raise ValueError("CHIRP_ROOM_STEADY_NETEM requires steady mode and one of " + ", ".join(STEADY_NETWORK))
    if STEADY is not None:
        if (STEADY not in ("2", "3", "10") or not 1 <= rotations <= 100 or BASELINE or FIVE or WAITING is not None
                or os.environ.get("CHIRP_ROOM_NETEM") == "1"):
            raise ValueError("Use CHIRP_ROOM_STEADY=2, 3 or 10 with CHIRP_ROOM_ROTATIONS=1..100 alone")
        if os.environ.get("CHIRP_ROOM_SCENE", "verified") not in ("verified", "limited", "muted", "listening-off"):
            raise ValueError("CHIRP_ROOM_SCENE must be verified, limited, muted or listening-off")
        if os.environ.get("CHIRP_ROOM_DTX", "default") not in ("default", "on", "off"):
            raise ValueError("CHIRP_ROOM_DTX must be default, on or off")
    elif not 0 <= rotations <= 30:
        raise ValueError("CHIRP_ROOM_ROTATIONS must be 1..30 or unset")
    network = NETWORK_CASES.copy() if os.environ.get("CHIRP_ROOM_NETEM") == "1" else []
    rejoins = int(os.environ.get("CHIRP_ROOM_REJOINS", "0"))
    if "CHIRP_ROOM_REJOINS" in os.environ and (not 1 <= rejoins <= 30 or rotations or network):
        raise ValueError("Use CHIRP_ROOM_REJOINS=1..30 alone for the five-member room")
    if network and not rotations:
        raise ValueError("Set CHIRP_ROOM_ROTATIONS for the network measurements")
    baseline = int(os.environ.get("CHIRP_ROOM_BASELINE", "0"))
    if BASELINE and (not 1 <= baseline <= 30 or FIVE or rotations or network):
        raise ValueError("Use CHIRP_ROOM_BASELINE=1..30 alone for join timing")
    if BASELINE:
        join_settings()
    if WAITING is not None and (WAITING not in ("empty", "waiting") or BASELINE or FIVE or rotations or network):
        raise ValueError("Use CHIRP_ROOM_WAITING=empty or waiting alone for the three-caller comparison")
    return rotations, network, rejoins, baseline


def join_settings():
    count = int(os.environ.get("CHIRP_ROOM_ORIGINALS", "2"))
    controls = int(os.environ.get("CHIRP_ROOM_CONTROLS", "1"))
    visitor = os.environ.get("CHIRP_ROOM_VISITOR", "iOS")
    if count not in (1, 2, 3, 4, 9) or not 1 <= controls <= 30 or visitor not in ("macOS", "iOS"):
        raise ValueError("Join timing needs 1/2/3/4/9 originals, 1..30 rotations, and an iOS or macOS visitor")
    return count, controls, visitor


def run(sim):
    rotations, network, rejoins, baseline = configuration()
    profile = os.environ.get("CHIRP_ROOM_STEADY_NETEM")
    LOG.mkdir(parents=True, exist_ok=True)
    if WAITING or BASELINE or STEADY:
        settle_simulator(sim)
    app = BUILD / "DerivedData-ios-sim/Build/Products/Debug-iphonesimulator/Chirp.app"
    simctl("install", sim, app)

    def ios():
        return Path(simctl("get_app_container", sim, "cn.youzifeile.chirp", "data")) / "Library/Caches/ChirpRoomChecks"

    with tempfile.TemporaryDirectory(prefix="gateway-", dir=LOG) as tmp, contextlib.ExitStack() as cleanup:
        directory = Path(tmp)
        home = directory / "home"
        mac = home / "Library/Caches/ChirpRoomChecks"
        container, invite = cleanup.enter_context(services(directory))
        simctl("keychain", sim, "add-root-cert", directory / "ca.pem")
        mobile = ios()
        for d in (mac, mobile):
            d.mkdir(mode=0o700, parents=True)
            cleanup.callback(shutil.rmtree, d, ignore_errors=True)
            if STEADY:
                (d / "steady").write_text(STEADY)
                (d / "scene").write_text(os.environ.get("CHIRP_ROOM_SCENE", "verified"))
                if os.environ.get("CHIRP_ROOM_DTX") in ("on", "off"):
                    (d / ("dtx-" + os.environ["CHIRP_ROOM_DTX"])).touch()
            if rotations:
                (d / "rotations").write_text(str(rotations))
            if rejoins:
                (d / "rejoins").write_text(str(rejoins))
            if baseline:
                (d / "baseline").write_text(str(baseline))
                count, controls, visitor = join_settings()
                (d / "originals").write_text(str(count))
                (d / "controls").write_text(str(controls))
                if visitor == "macOS":
                    (d / "mac-visitor").touch()
            if WAITING:
                (d / "waiting-only").touch()
                if WAITING == "empty":
                    (d / "no-waiter").touch()
            if network:
                (d / "network").write_text("\n".join(label for label, _, _ in network))
            (d / "invite").write_text(invite)
            shutil.copyfile(directory / "anchor.der", d / "anchor.der")
        jobs = {}
        readers = {}
        suffix = {}
        issue = "✘ Test roomThroughDocker() recorded an issue".encode()
        for platform in ("macOS", "iOS"):
            log = cleanup.enter_context((LOG / (platform + ".log")).open("w"))
            args = xcode(platform, sim)
            products = args[args.index("-derivedDataPath") + 1] / "Build/Products"
            spec = max(products.glob("Chirp-" + platform + "-Room_*.xctestrun"), key=lambda p: p.stat().st_mtime)
            if platform == "macOS":
                # Keep __TESTROOT__ relative to Products, but give this host its own
                # preferences, single-instance lock, support and attachment directories.
                settings = plistlib.loads(spec.read_bytes())
                settings["Chirp-macOS-RoomTests"]["EnvironmentVariables"].update(
                    HOME=str(home), CFFIXED_USER_HOME=str(home))
                spec = products / ("isolated-" + uuid.uuid4().hex + ".xctestrun")
                spec.write_bytes(plistlib.dumps(settings))
                cleanup.callback(spec.unlink)
            command = ["xcodebuild", "-xctestrun", spec, "-destination", args[args.index("-destination") + 1],
                       "-parallel-testing-enabled", "NO", "test-without-building"]
            proc = subprocess.Popen(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT)
            jobs[platform] = proc
            readers[platform] = cleanup.enter_context((LOG / (platform + ".log")).open("rb"))
            suffix[platform] = b""
            cleanup.callback(stop, proc)
        # The ordinary run keeps one reservation through two real rotations.
        waiting = not (baseline or rejoins or STEADY)
        deadline = time.monotonic() + 1000 + rotations * 125 + (180 if waiting else 0)
        if baseline:
            deadline += join_settings()[1] * 65 + baseline * 25
        copied = set()
        while time.monotonic() < deadline:
            if not mobile.exists():
                mobile = ios()
                if mobile.exists():
                    cleanup.callback(shutil.rmtree, mobile, ignore_errors=True)
            receipt = mac / "out-request-0"
            if receipt.exists() and not (mac / "out-bootstrap-done").exists():
                request, fingerprint = receipt.read_text().splitlines()
                if not re.fullmatch("[0-9a-f]{96}", fingerprint):
                    raise ValueError("Invalid bootstrap fingerprint")
                output("docker", "exec", "-i", container, "chirp", "admin", "bootstrap", "--request", request,
                       input=fingerprint + "\n")
                (mac / "out-bootstrap-done").touch()
            for src, dst in ((mac, mobile), (mobile, mac)):
                for path in src.glob("out-*"):
                    if not re.fullmatch(r"out-[a-z0-9-]+", path.name) or path.name in copied:
                        continue
                    temp = dst / ".incoming"
                    try:
                        shutil.copyfile(path, temp)
                        temp.replace(dst / path.name)
                    except FileNotFoundError:
                        # Xcode can move the simulator container during install,
                        # even after the existence check above. Resolve it again
                        # on the next pass without marking this file delivered.
                        if mobile.exists():
                            raise
                        break
                    copied.add(path.name)
            if profile and all((mac / f"out-setup-steady-reports-{peer}").exists() for peer in (0, 1)):
                cleanup.enter_context(steady_network(container, profile))
                profile = None
            if network:
                label, seconds, rule = network[0]
                if all((mac / f"out-ready-{label}-{peer}").exists() for peer in (0, 1)):
                    measure_network(container.removesuffix("-app") + "-livekit", label, seconds, rule)
                    (mac / f"out-complete-{label}").touch()
                    network.pop(0)
            finished = True
            for platform, proc in jobs.items():
                rc = proc.poll()
                if rc is None:
                    # Long runs can produce hours of output. Keep a partial
                    # marker across writes without rereading the entire file.
                    chunk = suffix[platform] + readers[platform].read()
                    suffix[platform] = chunk[1-len(issue):]
                    if issue in chunk:
                        raise RuntimeError(f"{platform} room test failed, see {LOG / (platform + '.log')}")
                    finished = False
                elif rc != 0:
                    raise RuntimeError(f"{platform} room test failed, see {LOG / (platform + '.log')}")
            if finished:
                break
            time.sleep(.09)
        else:
            raise TimeoutError("Cross-platform room test")
        if network or profile:
            raise RuntimeError("Missing network measurements")
        for platform in jobs:
            log = (LOG / (platform + ".log")).read_text(errors="replace")
            result = "no reservations" if WAITING == "empty" else "waiting"
            if waiting and platform == "macOS" and f"PASS {result} across two scheduled rotations" not in log:
                raise RuntimeError("Missing waiting-room continuity result")
            if STEADY and log.count("Measured steady round ") != rotations:
                raise RuntimeError("Missing continuous rotation measurements")
            if WAITING and "PASS Stage 5 waiting comparison" not in log:
                raise RuntimeError("Missing isolated comparison result")
            if ("PASS Stage 5" not in log or "Test roomThroughDocker() passed" not in log
                    or "** TEST EXECUTE SUCCEEDED **" not in log):
                raise RuntimeError(f"Missing completion evidence for {platform}")
            for line in log.splitlines():
                if line.startswith(("Measured ", "RTP totals ")) or "PASS " in line or "** TEST EXECUTE SUCCEEDED **" in line:
                    print(platform, line, flush=True)


def stop(proc):
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=12)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()


def main():
    _, _, _, baseline = configuration()
    if FIVE:
        print("Five-member test logs", LOG, flush=True)
    if WAITING:
        print("Waiting comparison", WAITING, "logs", LOG, flush=True)
    dockerfile, source = "deploy/Dockerfile", None
    if STEADY:
        print("Same roster measurement logs", LOG, flush=True)
        prepare_join_probes()
    if baseline:
        print("Room baseline logs", LOG, flush=True)
        prepare_join_probes()
        # Apply the SQL timing probe only inside this disposable build.
        source = (ROOT / dockerfile).read_text()
        marker = "COPY scripts/identity-vectors ./scripts/identity-vectors"
        if source.count(marker) != 1:
            raise ValueError("Check the baseline probe location in the Docker build")
        source = source.replace(marker, "COPY scripts/room-join-timing.patch /tmp/timing.patch\n"
                                "RUN apk add --no-cache patch && patch -p1 < /tmp/timing.patch\n" + marker)
        dockerfile = "-"
    subprocess.run(["docker", "build", "-f", dockerfile, "--target", "app", "-t", IMAGE, "."],
                   input=source, text=True, cwd=ROOT, check=True)
    # Let simctl choose the newest runtime that supports this model.
    sim = simctl("create", "ChirpRoomChecks", "com.apple.CoreSimulator.SimDeviceType.iPhone-17-Pro")
    try:
        simctl("bootstatus", sim, "-b")
        build(sim)
        run(sim)
        if baseline:
            lines = (LOG / "server.log").read_text().splitlines()
            target = join_settings()[0] + 1
            if sum(f"kind add members {target} transaction_us" in line for line in lines) != 2 * baseline:
                raise RuntimeError("Missing server commits for verified joins or trusted rejoins")
            for line in lines:
                print(line)
    except Exception:
        if FIVE and (LOG / "macOS.log").exists():
            for line in (LOG / "macOS.log").read_text(errors="replace").splitlines():
                if line.startswith("Measured five-member "):
                    print(line, flush=True)
        raise
    finally:
        simctl("delete", sim)


if __name__ == "__main__":
    main()
