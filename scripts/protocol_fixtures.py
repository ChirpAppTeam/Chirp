"""Isolated services and synthetic identities for client protocol tests."""

import base64
from contextlib import contextmanager, nullcontext
import hashlib
import hmac
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[1]


def fixture_env(work=None, **settings):
    # Never let a test pick up deployment paths, media keys or another test mode.
    env = {k: v for k, v in os.environ.items()
           if not k.startswith(("CHIRP_", "TEST_RUNNER_CHIRP_", "LIVEKIT_", "COMPOSE_"))}
    if work is not None:
        # Windows termination skips Go defers. The caller owns this temporary tree.
        env.update(TMPDIR=str(work), TEMP=str(work), TMP=str(work))
    env.update(settings)
    return env


def write_config(path, config):
    path.touch(mode=0o600, exist_ok=False)
    path.write_text(json.dumps(config), encoding="utf-8")


def build_go(work, package):
    go = ["go"] if os.name == "nt" else ["sh", "scripts/go.sh"]
    binary = work / ("fixture.exe" if os.name == "nt" else "fixture")
    subprocess.run([*go, "build", "-o", str(binary), package], cwd=ROOT, check=True)
    return binary


@contextmanager
def go_fixture(binary, work, **settings):
    with subprocess.Popen([str(binary)], cwd=ROOT, env=fixture_env(work, **settings),
                          stdout=subprocess.PIPE, encoding="utf-8") as process:
        try:
            config = process.stdout.readline()
            if not config:
                raise RuntimeError("Go fixture exited without providing a client configuration")
            yield json.loads(config)
        finally:
            stop_process(process)


def swift_test(test, settings, *, timeout=None):
    subprocess.run(["swift", "test", "--package-path", "Client/apple", "--scratch-path",
                    ".build/swift-core", "--filter", test], cwd=ROOT, env=fixture_env(**settings),
                   check=True, timeout=timeout)


def loopback_port(kind):
    with socket.socket(socket.AF_INET, kind) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def stop_process(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)


@contextmanager
def local_livekit(executable, work, *, node_ip, port=None, issuer=None):
    if not executable:
        yield {}
        return
    port = loopback_port(socket.SOCK_STREAM) if port is None else port
    api_key, secret = ("fixture", secrets.token_hex(32)) if issuer is None else issuer
    config = work / "livekit.yaml"
    # Android's virtual router maps 10.0.2.2 to the host loopback for UDP.
    # Signaling uses adb reverse; ICE must be reachable independently of ADB.
    write_config(config, {
        "port": port, "bind_addresses": ["127.0.0.1"], "keys": {api_key: secret},
        "rtc": {"node_ip": node_ip, "udp_port": loopback_port(socket.SOCK_DGRAM), "tcp_port": 0,
                "ips": {"includes": ["127.0.0.1/32"]}, "enable_loopback_candidate": True,
                "use_external_ip": False, "allow_tcp_fallback": False, "allow_udp_unstable_fallback": False},
        "turn": {"enabled": False},
    })
    # The Android fixture uses real admission aliases. Never retain the SFU's raw participant log.
    log = (work / "livekit.log").open("wb") if issuer is None else nullcontext(subprocess.DEVNULL)
    with log as output, subprocess.Popen([str(executable), "--config", str(config)],
            cwd=work, env=fixture_env(work), stdout=output, stderr=subprocess.STDOUT) as media:
        try:
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            for _ in range(100):
                if media.poll() is not None:
                    # Keep config fragments and random test credentials out of the caller's logs.
                    raise RuntimeError(f"Local LiveKit exited during startup (status {media.returncode})")
                try:
                    with opener.open(f"http://127.0.0.1:{port}/", timeout=1) as response:
                        if response.status == 200:
                            break
                except OSError:
                    pass
                time.sleep(0.1)
            else:
                raise RuntimeError("Local LiveKit did not become ready")
            yield {"CHIRP_FIXTURE_LIVEKIT_PORT": str(port), "CHIRP_FIXTURE_LIVEKIT_SECRET": secret}
        finally:
            stop_process(media)


def jwt(identity, secret, issuer="chat-test", lifetime=300):
    def encode(value):
        return base64.urlsafe_b64encode(json.dumps(value, separators=(",", ":")).encode()).rstrip(b"=")
    now = int(time.time())
    body = b".".join([encode({"alg": "HS256", "typ": "JWT"}), encode({
        "iss": issuer, "sub": identity, "name": identity, "nbf": now - 5, "exp": now + lifetime,
        "video": {"roomJoin": True, "room": "chat-test", "canPublish": True,
                  "canSubscribe": True, "canPublishData": True, "canPublishSources": ["microphone"]},
    })])
    signature = base64.urlsafe_b64encode(hmac.new(secret.encode(), body, hashlib.sha256).digest()).rstrip(b"=")
    return (body + b"." + signature).decode()
