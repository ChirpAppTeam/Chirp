"""Drive the existing Windows protocol test child on the Android fixture's loopback site."""
import base64
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import threading
import time


class Peer:
    def __init__(self, child, readline=None):
        self.child = child
        self.readline = readline or child.stdout.readline
        self.seq = 0
        self.events = {}
        self.chat = {}
        self.grades = 0
        self.writing = threading.Lock()
        self.received = {}
        self.sent = set()

    def read(self):
        msg = json.loads(self.readline())
        if "event" in msg:
            self.events[msg["event"]] = msg.get("data") or {}
            if msg["event"] == "securityChanged":
                self.grades += 1
            if msg["event"] == "testFirstSend":
                self.sent.add(msg["data"]["group"])
            if msg["event"] == "testWriteError":
                raise RuntimeError("LiveKit WriteSample failed")
            if msg["event"] == "audio":
                packet = msg["data"]
                view = self.events["room"]
                remote, = [p for p in view["peers"] if not p["self"]]
                if (packet["entry"] != view["entry"] or packet["peer"] != remote["id"]
                        or packet["deliveryGroup"] != view["group"] or not view["listening"]
                        or packet["leaseRevision"] != view["leaseRevision"]
                        or packet["deliveryGeneration"] != view["deliveryGeneration"]
                        or packet["trackGeneration"] != remote["trackGeneration"]):
                    raise RuntimeError("Audio outside the published admission or track")
                key = packet["group"]
                self.received[key] = self.received.get(key, 0) + 1
            if msg["event"] == "chat":
                row = msg["data"]
                self.chat[row["sender"]] = row["text"]
            if msg["event"] == "left" and self.events["left"].get("reason"):
                raise RuntimeError("Windows peer left unexpectedly")
            return None
        return msg

    def rpc(self, op, **args):
        self.seq += 1
        with self.writing:
            print(json.dumps(dict(id=self.seq, op=op, args=args)), file=self.child.stdin, flush=True)
        while (msg := self.read()) is None:
            pass
        if msg["id"] != self.seq or msg.get("error"):
            raise RuntimeError(f"{op} failed {msg.get('error')}")
        return msg.get("data")

    def wait(self, kind, ready):
        while not ready(self.events.get(kind, {})):
            if self.read() is not None:
                raise RuntimeError("Unexpected response")
        return self.events[kind]

    def exchange(self, entry, view, peer):
        message = self.wait("chat", lambda row: row.get("text") == "Hello · 你好")
        if message["sender"] != peer["id"] or message["author"]["trust"] != "seen":
            raise RuntimeError("Unexpected Android sender before verification")
        received = self.wait("file", lambda row: row.get("cached") and row.get("reported"))
        if received["entry"] != entry or received["owner"] or received["name"] != "fixture.bin":
            raise RuntimeError("Unexpected Android upload")
        with tempfile.TemporaryDirectory(prefix="chirp-interop-") as directory:
            result = self.rpc("saveFile", entry=entry, id=received["id"], path=directory)
            path = Path(directory) / "fixture.bin"
            if result["name"] != path.name or path.read_bytes() != fixture(1):
                raise RuntimeError("Android file content mismatch")
        self.rpc("chat", entry=entry, group=view["group"], audience=view["audience"], text="Reply · 回信")
        with tempfile.TemporaryDirectory(prefix="chirp-interop-") as directory:
            path = Path(directory) / "fixture.bin"
            path.write_bytes(fixture(2))
            item = self.rpc("sendFile", entry=entry, path=str(path), audience=view["audience"],
                            epoch=self.rpc("cache", entry=entry)["epoch"],
                            maintenance=self.events["lobby"]["maintenance"]["revision"])
            self.wait("file", lambda row: row.get("id") == item["id"] and row.get("state") == "delivered")

    def register(self, link):
        self.rpc("connect", scope=self.rpc("inspect", link=link)["scope"])
        secret = base64.b64encode(secrets.token_bytes(32)).decode()
        registration = self.rpc("prepareIdentity", action="register", name="Fjord", secret=secret)
        self.rpc("readBack", data=registration["data"], request=registration["request"], secret=secret)
        selection = {key: registration[key] for key in ("request", "account", "fingerprint")}
        selection["device"] = registration["id"]
        self.rpc("submitIdentity", **selection)
        return selection

    def enter(self, selection):
        self.rpc("login", **selection)
        room = next(r for r in self.rpc("state")["lobby"]["rooms"] if r["room"] == "friends")
        attempt = secrets.token_hex(16)
        plan = self.rpc("preflight", room="friends", name=room["name"], attempt=attempt)
        return self.rpc("enter", id=plan["id"], attempt=attempt)["entry"]

    def rotation(self, entry, verified, local, remote, *, media=False):
        """Observe all room events, including transient changes between polls."""
        view = self.events["room"]
        base = view["group"]
        level = "verified" if verified else "limited"
        grades = self.grades
        seen = []
        cut = current = None
        deadline = time.monotonic() + 75
        while time.monotonic() < deadline:
            message = self.read()
            if message is not None or self.grades != grades:
                raise RuntimeError("Unexpected reply or grade event during rotation")
            if self.events["room"] is view:
                continue
            view = self.events["room"]
            now = view["sampledAt"]
            if view.get("group") and view["group"] != base and cut is None:
                cut, current = now, view["group"]
            seen.append((view, current is not None))
            if cut and now >= cut + 5000:
                break
        else:
            raise RuntimeError("No complete scheduled observation window")
        window = [(v, after) for v, after in seen if cut - 5000 <= v["sampledAt"] < cut + 5000]
        first = next(v for v, after in window if after)
        if (first.get("rotation", {}).get("Reason") != "scheduled_rotation" or
                first.get("previousGroup") != base or not first["continuous"] or window[0][1]):
            raise RuntimeError("Not a continuous timed rotation")
        echo = proof = None
        for v, after in window:
            s = v["security"]
            now = v["sampledAt"]
            if (v["entry"] != entry or not v["ready"] or v["mediaReady"] != media or v["deadline"] <= now
                    or v["group"] != (current if after else base) or v["audience"] != first["audience"]
                    or s["level"] != level or s["done"] != int(verified) or s["total"] != 1
                    or v["muted"] == local[0] or v["listening"] != local[1] or len(v["peers"]) != 2):
                raise RuntimeError("Windows lease, audience or security gap")
            for p in v["peers"]:
                if (not p["confirmed"] or (p.get("mic"), p.get("listening")) != (local if p["self"] else remote)
                        or not p["self"] and min(p.get("audioDeadline", 0), p.get("verificationDeadline", 0)) <= now):
                    raise RuntimeError("Windows expired or missing peer controls")
                if after and not p["self"]:
                    end = min(p["audioDeadline"], p["verificationDeadline"])
                    if v is first:
                        proof = end - cut
                    if echo is None and end - now > 1000:
                        echo = now - cut
        if proof is None or proof > 1000 or echo is None or echo >= proof:
            raise RuntimeError("Late or missing regular evidence on loopback")
        print(f"PASS mixed Windows media={media} level={level} views={len(window)} local={local} remote={remote} "
              f"lease_ms={first['deadline']-cut} proof_ms={proof} echo_ms={echo}", file=sys.stderr, flush=True)
        return current

    def protocol_rotation(self, entry, verified):
        if input() != "rotate":
            raise RuntimeError("Missing rotation request")
        group = self.events["room"]["group"]
        self.rpc("mute", entry=entry, group=group, enabled=verified)
        self.rpc("listening", entry=entry, group=group, enabled=not verified)
        current = self.rotation(entry, verified, (not verified, not verified), (verified, not verified))
        print(current, flush=True)

    def run(self, link):
        selection = self.register(link)
        print(selection["request"], selection["fingerprint"], flush=True)
        if input() != "approved":
            raise RuntimeError("Missing test approval")
        entry = self.enter(selection)
        view = self.wait("room", lambda r: r.get("ready") and len(r["peers"]) == 2)
        peer, = [row for row in view["peers"] if not row["self"]]
        self.exchange(entry, view, peer)
        print("exchanged", flush=True)
        rotate = os.getenv("CHIRP_TEST_ROTATION") == "1"
        if rotate:
            self.protocol_rotation(entry, False)
        args = {key: peer[key] for key in ("account", "device", "fingerprint", "verification")}
        for initiate in (False, True):
            command = input()
            if initiate:
                if command != "open":
                    raise RuntimeError("Missing reverse invitation request")
                exchange = self.rpc("startSAS", action="friend", **args)["id"]
                print(exchange, flush=True)
            else:
                exchange = command
                self.wait("lobby", lambda s: any(i["id"] == exchange for i in s.get("invitations", [])))
                self.rpc("startSAS", action="accept", id=exchange, **args)
            compare = self.wait("verification", lambda v: v.get("id") == exchange)
            if (compare["stage"] != "compare" or compare["saved"] or compare["peerEntry"] != peer["id"]
                    or compare["entry"] != entry or compare["verification"] != args["verification"]):
                raise RuntimeError("Unexpected verification binding or stage")
            print(compare["code"], flush=True)
            if input() != "match":
                raise RuntimeError("Missing confirmation")
            self.rpc("confirmSAS", id=exchange, verification=args["verification"], code=compare["code"], label="Nimbus")
            done = self.wait("verification", lambda v: v.get("id") == exchange and v.get("stage") != "compare")
            if not done["saved"] or done["stage"] != "complete":
                raise RuntimeError("Windows failed to save")
            self.wait("room", lambda r: r.get("security", {}).get("level") == "verified")
            print("verified", flush=True)
            if not initiate:
                self.wait("room", lambda r: r.get("security", {}).get("level") == "limited")
        if rotate:
            self.protocol_rotation(entry, True)
        if input() != "leave":
            raise RuntimeError("Missing leave")
        self.rpc("leave", entry=entry)
        self.rpc("shutdown")


def mixed_recording(peer, link, android):
    """Android AudioRecord vs Windows generated Opus. No packets use the comparison socket."""
    selection = peer.register(link)
    android.send(selection["request"] + " " + selection["fingerprint"])
    android.expect("approved")
    entry = peer.enter(selection)
    view = peer.wait("room", lambda r: r.get("mediaReady") and len(r["peers"]) == 2)
    target, = [p for p in view["peers"] if not p["self"]]
    stop = threading.Event()

    def source():
        # Keep offering a 20 ms Opus silence packet even during Windows mute.
        while not stop.wait(.020):
            group = peer.events["room"].get("group")
            if group:
                args = dict(group=group, packet="+P/+", audioLevel=127)
                with peer.writing:
                    print(json.dumps(dict(id=0, op="voice", args=args)), file=peer.child.stdin, flush=True)

    producer = threading.Thread(target=source)
    producer.start()
    try:
        for phase in range(1, 7):
            if phase == 2:
                exchange = android.read()
                peer.wait("lobby", lambda s: any(i["id"] == exchange for i in s.get("invitations", [])))
                args = {key: target[key] for key in ("account", "device", "fingerprint", "verification")}
                peer.rpc("startSAS", action="accept", id=exchange, **args)
                row = peer.wait("verification", lambda v: v.get("id") == exchange)
                if (row["stage"] != "compare" or row["entry"] != entry or row["peerEntry"] != target["id"]
                        or not secrets.compare_digest(row["code"], android.read())):
                    raise RuntimeError("Mixed comparison failed")
                android.send("match")
                peer.rpc("confirmSAS", id=exchange, verification=args["verification"], code=row["code"], label="Fixture")
                result = peer.wait("verification", lambda v: v.get("id") == exchange and v.get("stage") != "compare")
                if not result["saved"] or result["stage"] != "complete":
                    raise RuntimeError("Mixed verification not saved")
                peer.wait("room", lambda v: v["security"]["level"] == "verified")
            # Change one control at a time. Each deafened receiver must
            # have an actively encrypting sender throughout the cut.
            local, remote = (phase != 4, phase != 3), (phase != 6, phase != 5)
            base = peer.events["room"]["group"]
            peer.rpc("mute", group=base, entry=entry, enabled=not local[0])
            peer.rpc("listening", group=base, entry=entry, enabled=local[1])
            android.send("phase" + str(phase))
            current = peer.rotation(entry, phase > 1, local, remote, media=True)
            if android.read() != current:
                raise RuntimeError("Mixed rotations diverged")
            count = peer.received.get(current, 0)
            if (current in peer.sent) != local[0] or (count < 2 if local[1] and remote[0] else count != 0):
                raise RuntimeError("Unexpected mixed protected media delivery")
            print(f"PASS mixed phase={phase} Windows WriteSample={local[0]} Android->Windows authenticated={count}",
                  flush=True)
    finally:
        stop.set()
        producer.join(timeout=2)
    peer.rpc("leave", entry=entry)
    peer.rpc("shutdown")
    android.send("ended")


def trio(peer, link, a, b):
    """The two Android actors are on separate AVDs. This process is their test-only comparison channel."""
    def require(condition):
        if not condition:
            raise RuntimeError("Mixed room assertion failed")

    def progress(score):
        a.expect(score)
        b.expect(score)
        if score.endswith("/3"):
            expected = int(score[0])
            peer.wait("room", lambda r: r.get("ready") and r["security"]["total"] == 3
                      and r["security"]["done"] == expected
                      and r["security"]["level"] == ("verified" if expected == 3 else "limited"))
        print("PASS mixed", score, flush=True)
        a.send("continue")
        b.send("continue")

    def compare(left, right):
        right.send(left.read())
        require(secrets.compare_digest(left.read(), right.read()))
        left.send("match")
        right.send("match")

    a.expect("open")
    b.send("start")
    a.send(b.read())
    a.expect("approved")
    b.send("approved")
    alice, bob = a.read(), b.read()
    require(alice != bob)
    progress("0/1")
    for sender, receiver in ((a, b), (b, a)):
        packets = [sender.read() for _ in range(3)]
        require(len(set(packets)) == 3 and all(len(p) == 66 for p in packets))
        receiver.send(packets[2])
        receiver.send(packets[1])
    a.expect("muted")
    b.expect("muted")
    print("PASS two AVDs, synthetic Opus in both directions, 1/3 dropped, reorder, replay and mute", flush=True)
    a.expect("exchanged")
    b.expect("exchanged")
    print("PASS separate Android emulators exchanged text and files both ways", flush=True)
    compare(a, b)
    progress("1/1")
    selection = peer.register(link)
    a.send(selection["request"] + " " + selection["fingerprint"])
    a.expect("approved")
    entry = peer.enter(selection)
    progress("1/3")
    view = peer.events["room"]
    members = {row["id"]: row for row in view["peers"] if not row["self"]}
    require(set(members) == {alice, bob} and not peer.chat and "file" not in peer.events)
    require(peer.rpc("cache", entry=entry)["count"] == 0)
    a.expect("listening")
    b.expect("listening")
    a.send("talk")
    b.send("talk")
    peer.rpc("chat", entry=entry, group=view["group"], audience=view["audience"], text="C")
    peer.wait("chat", lambda _: len(peer.chat) == 3)
    require(peer.chat == {alice: "A", bob: "B", entry: "C"})
    a.expect("received")
    b.expect("received")
    print("PASS mixed six text deliveries, no history for Windows", flush=True)
    a.send("files")
    b.send("files")
    peer.exchange(entry, view, members[alice])
    a.expect("delivered")
    b.expect("delivered")
    print("PASS mixed AVD and Windows file roundtrip, second AVD received both originals", flush=True)
    a.send("verify")
    b.send("verify")
    for device, remote, initiate in ((a, alice, False), (b, bob, True)):
        target = members[remote]
        args = {key: target[key] for key in ("account", "device", "fingerprint", "verification")}
        if initiate:
            exchange = peer.rpc("startSAS", action="friend", **args)["id"]
            device.send(exchange)
        else:
            exchange = device.read()
            peer.wait("lobby", lambda s: any(i["id"] == exchange for i in s.get("invitations", [])))
            peer.rpc("startSAS", action="accept", id=exchange, **args)
        row = peer.wait("verification", lambda v: v.get("id") == exchange)
        require(row["stage"] == "compare" and not row["saved"] and row["peerEntry"] == remote
                and row["entry"] == entry and row["verification"] == args["verification"]
                and secrets.compare_digest(row["code"], device.read()))
        device.send("match")
        peer.rpc("confirmSAS", id=exchange, verification=args["verification"], code=row["code"], label="Test peer")
        done = peer.wait("verification", lambda v: v.get("id") == exchange and v.get("stage") != "compare")
        require(done["saved"] and done["stage"] == "complete")
        progress("3/3" if initiate else "2/3")
    peer.rpc("leave", entry=entry)
    peer.rpc("shutdown")
    progress("1/1")
    progress("0/1")
    compare(b, a)
    progress("1/1")


def fixture(offset):
    return bytes((index + offset) % 256 for index in range(256 * 1024 + 17))


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="chirp-android-windows-") as tmp:
        env = dict(os.environ, CHIRP_TEST_ROOM_CERT=input(), CHIRP_TEST_ROOM_MEDIA="none", TMP=tmp, TEMP=tmp)
        with subprocess.Popen([sys.argv[1], "-test.run=^TestWindowsProtocolProcesses$"], env=env,
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, encoding="utf-8") as child:
            try:
                Peer(child).run(input())
                child.stdin.close()
                if child.wait(timeout=10):
                    raise RuntimeError("Windows test child exited abnormally")
                print("done", flush=True)
            finally:
                if child.poll() is None:
                    child.kill()
