#!/usr/bin/env python3
"""Run a five-member room on a test Mac, iPhone and one simulator with three helpers."""

import argparse
import contextlib
import ipaddress
import json
import os
from pathlib import Path
import plistlib
import re
import runpy
import shutil
import subprocess
import tempfile
import time
import uuid

from apple_test_sources import copy_test_sources

ROOT = Path(__file__).resolve().parents[1]
APPLE = ROOT / "Client/apple"
BUNDLE = "cn.youzifeile.chirp.join3acheck"
IMAGE = "chirp-stage5:device-3a"
HOSTS = ("macOS", "iOS", "sim")


def prepare_project(work):
    """Give both hosts their own app container and preserve the system audio permissions."""
    directory = work / "project"
    directory.mkdir(parents=True, exist_ok=True)
    copy_test_sources(directory)
    for name in ("Audio", "Voice", "MLS", "Vendor", "Scripts", "LiveKitSupport", "macOS", "iOS"):
        link = directory / name
        if not link.exists():
            link.symlink_to(APPLE / name, target_is_directory=True)
    project = directory / "Chirp.xcodeproj"
    shutil.copytree(APPLE / project.name, project, dirs_exist_ok=True, ignore=shutil.ignore_patterns("xcuserdata"))
    # The room tests create disposable identities in memory. The sandbox and
    # audio-input entitlement work without a Mac keychain provisioning profile.
    entitlements = plistlib.loads((APPLE / "macOS/Chirp.entitlements").read_bytes())
    entitlements.pop("keychain-access-groups")
    (directory / "macOS-tests.entitlements").write_bytes(plistlib.dumps(entitlements))
    pbx = project / "project.pbxproj"
    pbx.write_text(pbx.read_text().replace("cn.youzifeile.chirp", BUNDLE)
                   .replace("macOS/Chirp.entitlements", "macOS-tests.entitlements"))
    return project


def products(work, host):
    return work / ("dd-" + host) / "Build/Products"


def build(args, project, destinations, log):
    for host in HOSTS:
        platform = "iOS" if host == "sim" else host
        signing = [] if host == "sim" else ["DEVELOPMENT_TEAM=" + args.team, "CODE_SIGN_STYLE=Automatic",
                                             "CODE_SIGN_IDENTITY=Apple Development"]
        command = ["xcodebuild", "-project", project, "-scheme", f"Chirp-{platform}-Room",
                   "-destination", destinations[host], "-configuration", "Debug",
                   "-derivedDataPath", args.work / ("dd-" + host),
                   "-clonedSourcePackagesDirPath", ROOT / ".build/apple-packages",
                   "-disableAutomaticPackageResolution", "-onlyUsePackageVersionsFromResolvedFile",
                   "-parallel-testing-enabled", "NO", "-enableCodeCoverage", "NO", *signing, "build-for-testing"]
        with (log / (host + "-build.log")).open("w") as out:
            subprocess.run(command, cwd=ROOT, stdout=out, stderr=subprocess.STDOUT, check=True)


def device_files(device, action, *options):
    # Xcode can replace the test installation while CoreDevice is copying.
    # These operations are idempotent and scoped to the isolated app.
    command = ["xcrun", "devicectl", "device", *action, "--device", device, "--timeout", "15", "--quiet",
               "--domain-type", "appDataContainer", "--domain-identifier", BUNDLE, *options]
    for attempt in range(5):
        result = subprocess.run(command, capture_output=True)
        if result.returncode == 0:
            return result.stdout
        if attempt < 4:
            time.sleep(.8)
    message = result.stderr.decode(errors="replace").strip().splitlines()
    detail = message[0] if message else str(result.returncode)
    raise RuntimeError(f"CoreDevice {' '.join(action)} failed: {detail}")


def push(device, source, destination, *, clear=False):
    device_files(device, ["copy", "to"], "--source", source, "--destination", destination,
                 "--remove-existing-content", str(clear).lower())


def helper_cache(sim, fixture):
    path = subprocess.check_output(["xcrun", "simctl", "get_app_container", sim, BUNDLE, "data"], text=True).strip()
    return Path(path) / "Library/Caches" / fixture


def sync_files(device, phone, mac, helper, scratch, seen):
    listing = device_files(device, ["info", "files"], "--subdirectory", phone, "--no-recurse", "--json-output", "-")
    remote = {row["name"] for row in json.loads(listing)["result"]["files"]}
    names = remote | {p.name for path in (mac, helper) for p in path.glob("out-*")}
    with tempfile.TemporaryDirectory(dir=scratch) as batch:
        batch = Path(batch)
        uploads, markers = batch / "uploads", batch / "markers"
        uploads.mkdir()
        markers.mkdir()
        copied = set()
        for name in sorted(names - seen):
            if not re.fullmatch(r"out-[a-z0-9-]+", name):
                continue
            source = next((path / name for path in (mac, helper) if (path / name).is_file()), None)
            if source is None:
                source = batch / name
                device_files(device, ["copy", "from"], "--source", phone + "/" + name, "--destination", source)
            for path in (mac, helper):
                if not (path / name).is_file():
                    staging = path / ".incoming"
                    shutil.copyfile(source, staging)
                    staging.replace(path / name)
            if name not in remote:
                shutil.copyfile(source, uploads / name)
            if name not in remote or "ready-" + name not in remote:
                (markers / ("ready-" + name)).touch()
            copied.add(name)
        if any(uploads.iterdir()):
            push(device, uploads, phone)
        if any(markers.iterdir()):
            # File names can appear on iPhone before their payload transfer ends.
            push(device, markers, phone)
        seen.update(copied)


def run(args, run_dir, destinations, services, stop):
    device, sim = args.device, args.helper
    fixture = "DeviceRoom-" + uuid.uuid4().hex
    phone = "Library/Caches/" + fixture
    mac = Path.home() / "Library/Containers" / BUNDLE / "Data/Library/Caches" / fixture
    subprocess.run(["xcrun", "devicectl", "device", "install", "app", "--device", device,
                    products(args.work, "iOS") / "Debug-iphoneos/Chirp.app", "--quiet"], check=True)
    subprocess.run(["xcrun", "simctl", "install", sim, products(args.work, "sim") / "Debug-iphonesimulator/Chirp.app"], check=True)
    helper = helper_cache(sim, fixture)
    with tempfile.TemporaryDirectory(dir=run_dir) as temporary, contextlib.ExitStack() as cleanup:
        scratch = Path(temporary)
        container, invite = cleanup.enter_context(services(scratch, address=args.address, image=IMAGE, isolated=True))
        seed = scratch / fixture
        seed.mkdir(mode=0o700)
        (seed / "invite").write_text(invite)
        shutil.copyfile(scratch / "anchor.der", seed / "anchor.der")
        (seed / "physical").touch()
        (seed / "trials").write_text(str(args.trials))
        if args.visitor == "macOS":
            (seed / "mac-visitor").touch()
        if args.scenario != "normal":
            (seed / args.scenario).touch()
        for path in (mac, helper):
            shutil.copytree(seed, path)
            cleanup.callback(shutil.rmtree, path, ignore_errors=True)
        (helper / "helpers").touch()
        push(device, seed, phone)
        empty = scratch / "empty"
        empty.mkdir()
        # Xcode can restore or uninstall the test host as the suite exits.
        # Remove this run's contents only when its container is still present.
        (empty / "finished").touch()
        def clear_phone():
            apps = subprocess.check_output(["xcrun", "devicectl", "device", "info", "apps", "--device", device,
                                           "--bundle-id", BUNDLE, "--quiet", "--json-output", "-"])
            if not json.loads(apps)["result"]["apps"]:
                return
            caches = device_files(device, ["info", "files"], "--subdirectory", "Library/Caches", "--no-recurse", "--json-output", "-")
            if any(row["name"] == fixture for row in json.loads(caches)["result"]["files"]):
                push(device, empty, phone, clear=True)
        cleanup.callback(clear_phone)
        if args.scenario in ("weak", "slow"):
            # Apply the impairment only to this temporary SFU's output.
            tc = ["docker", "run", "--rm", "--pull=never", "--read-only", "--network",
                  "container:" + container.removesuffix("-app") + "-livekit", "--cap-drop", "ALL", "--cap-add", "NET_ADMIN",
                  "--entrypoint", "tc", "chirp-synthetic-qos:local"]
            rule = ["delay", "35ms", "8ms", "loss", "1%"] if args.scenario == "weak" else ["delay", "450ms"]
            subprocess.run(tc + ["qdisc", "add", "dev", "eth0", "root", "netem", *rule], check=True)

        jobs = {}
        for host in HOSTS:
            platform = "iOS" if host == "sim" else host
            folder = products(args.work, host)
            spec = max(folder.glob(f"Chirp-{platform}-Room_*.xctestrun"), key=lambda p: p.stat().st_mtime)
            settings = plistlib.loads(spec.read_bytes())
            target = f"Chirp-{platform}-RoomTests"
            settings[target].setdefault("EnvironmentVariables", {})["CHIRP_DEVICE_DIRECTORY"] = fixture
            spec = folder / (fixture + ".xctestrun")
            spec.write_bytes(plistlib.dumps(settings))
            cleanup.callback(spec.unlink, missing_ok=True)
            log = cleanup.enter_context((run_dir / (host + ".log")).open("w"))
            command = ["xcodebuild", "-xctestrun", spec, "-destination", destinations[host], "-parallel-testing-enabled", "NO",
                       "-enableCodeCoverage", "NO", "-only-testing:" + target + "/roomThroughDocker()",
                       "-resultBundlePath", run_dir / (host + ".xcresult"), "test-without-building"]
            jobs[host] = subprocess.Popen(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT)
            cleanup.callback(stop, jobs[host])
        seen = set()
        deadline = time.monotonic() + 600 + 60 * args.trials
        while time.monotonic() < deadline:
            for host, job in jobs.items():
                log = (run_dir / (host + ".log")).read_text(errors="replace")
                if job.poll() not in (0, None) or "✘ Test roomThroughDocker() recorded an issue" in log:
                    raise RuntimeError(f"{host} test failed, see {run_dir / (host + '.log')}")
            if all(job.poll() == 0 for job in jobs.values()):
                break
            if not helper.is_dir():
                # Xcode can move the data container on reinstall.
                try:
                    moved = helper_cache(sim, fixture)
                except subprocess.CalledProcessError:
                    time.sleep(.15)
                    continue
                if moved != helper:
                    helper = moved
                    cleanup.callback(shutil.rmtree, helper, ignore_errors=True)
                if not helper.is_dir():
                    time.sleep(.15)
                    continue
            if args.scenario in ("weak", "slow") and (mac / "out-network-tested").is_file() and not (mac / "out-recovered").exists():
                for command in (["-s", "qdisc", "show"], ["qdisc", "del"]):
                    suffix = ["root"] if "del" in command else []
                    subprocess.run(tc + command + ["dev", "eth0"] + suffix, check=True)
                (mac / "out-recovered").touch()
            request, done = mac / "out-request-0", mac / "out-bootstrap-done"
            if request.is_file() and not done.exists():
                receipt, fingerprint = request.read_text().splitlines()
                if not re.fullmatch(r"[0-9a-f]{96}", fingerprint):
                    raise ValueError("Invalid bootstrap fingerprint")
                subprocess.run(["docker", "exec", "-i", container, "chirp", "admin", "bootstrap", "--request", receipt],
                               input=fingerprint + "\n", text=True, capture_output=True, check=True)
                done.touch()
            try:
                sync_files(device, phone, mac, helper, scratch, seen)
            except FileNotFoundError:
                if helper.exists():
                    raise
            time.sleep(.12)
        else:
            raise TimeoutError("Device room did not finish")
        for host in jobs:
            log = (run_dir / (host + ".log")).read_text(errors="replace")
            if not all(marker in log for marker in ("PASS device room", "roomThroughDocker() passed", "** TEST EXECUTE SUCCEEDED **")):
                raise RuntimeError(f"Missing {host} device verdict")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--device", required=True, help="Paired, unlocked iPhone UDID")
    parser.add_argument("--team", required=True, help="Local Apple development signing team")
    parser.add_argument("--helper", required=True, help="Dedicated, booted iOS simulator UDID")
    parser.add_argument("--address", required=True, help="Mac LAN IPv4 address reachable from the iPhone")
    parser.add_argument("--visitor", required=True, choices=("macOS", "iOS"))
    parser.add_argument("--trials", type=int, default=1, help="Number of verified/trusted pairs (1..30)")
    parser.add_argument("--scenario", choices=("normal", "listening", "cues", "acoustic", "weak", "slow", "silent"), default="normal")
    parser.add_argument("--work", type=Path, default=ROOT / ".build/device-room")
    args = parser.parse_args()
    addr = ipaddress.IPv4Address(args.address)
    if not addr.is_private or addr.is_loopback or addr.is_unspecified or not 1 <= args.trials <= 30:
        parser.error("A private LAN address and 1..30 trials are required")
    if any(key.startswith("CHIRP_ROOM_") for key in os.environ):
        parser.error("Unset simulator room modes before running the device check")
    if args.scenario != "normal" and args.trials != 1:
        parser.error("Only the normal scenario repeats trial pairs")
    if args.scenario == "acoustic" and args.visitor != "macOS":
        parser.error("The acoustic comparison uses the Mac microphone beside the iPhone speaker")
    args.work = args.work.resolve()
    args.work.mkdir(parents=True, exist_ok=True)
    run_dir = Path(tempfile.mkdtemp(prefix=f"{args.scenario}-{args.visitor}-", dir=args.work))
    print("Device room results", run_dir, flush=True)
    destinations = {"iOS": "platform=iOS,id=" + args.device, "macOS": "platform=macOS,arch=arm64",
                    "sim": "platform=iOS Simulator,id=" + args.helper}
    build(args, prepare_project(args.work), destinations, run_dir)
    with (run_dir / "docker-build.log").open("w") as log:
        subprocess.run(["docker", "build", "-f", "deploy/Dockerfile", "--target", "app", "-t", IMAGE, "."],
                       cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, check=True)
    room = runpy.run_path(str(ROOT / "scripts/test-v5-docker.py"))
    run(args, run_dir, destinations, room["services"], room["stop"])
    print("PASS five-member device room", args.visitor, args.scenario)


if __name__ == "__main__":
    main()
