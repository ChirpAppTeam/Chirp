"""Independently check the frozen v1 relay examples against reports.json."""

import json
from pathlib import Path


VECTORS = Path(__file__).resolve().parents[1] / "internal/testv6/testdata/room-security-v1"


def head(major, n):
    if n < 24:
        return bytes([major + n])
    for i, width in enumerate((1, 2, 4, 8)):
        if n < 1 << (width * 8):
            return bytes([major + 24 + i]) + n.to_bytes(width, "big")
    raise ValueError(n)


def encode(v):
    # Only the types used in these synthetic deterministic CBOR envelopes.
    if isinstance(v, int):
        return head(0, v)
    if isinstance(v, str):
        return head(0x60, len(v.encode())) + v.encode()
    if isinstance(v, bytes):
        return head(0x40, len(v)) + v
    if isinstance(v, list):
        return head(0x80, len(v)) + b"".join(map(encode, v))
    if isinstance(v, dict):
        return head(0xa0, len(v)) + b"".join(sorted(encode(k) + encode(value) for k, value in v.items()))
    raise TypeError(type(v))


def directions(rows, size):
    packets = {}
    for sender, row in enumerate(rows):
        wire = bytes.fromhex(row)
        parts = []
        for peer in range(len(rows)):
            if peer != sender:
                # One array header byte, then two header bytes per b26/b42.
                start = 3 + len(parts) * (size + 2)
                box = wire[start:start + size]
                if len(box) != size:
                    raise ValueError("short report box")
                packets[sender, peer] = box
                parts.append(box)
        if encode(parts) != wire:
            raise ValueError("unexpected report row format")
    return packets


def tags(sender, recipient, size):
    return bytes([10 * sender + recipient]) * size


def examples():
    reports = json.loads((VECTORS / "reports.json").read_text(encoding="utf-8"))
    clock = 1800000000000
    cases, negative = [], []
    for case in reports["cases"]:
        name = case["name"]
        if name not in ("solo", "zero", "ab", "all_ten"):
            continue
        ready = directions(case["candidate_rows_cbor"], 26)
        active = directions(case["active_rows_cbor"], 42)
        n = len(case["active_rows_cbor"])
        me = n // 2
        peers = [j for j in range(n) if j != me]
        common = dict(room="room_lab", entry_id=bytes([me + 1]).hex() * 32, round=case["round"])
        publish = dict(common, hash=bytes.fromhex(reports["confirmation"]), trust_boxes=[ready[me, j] for j in peers])
        if peers:
            publish["data"] = b"".join(tags(me, j, 32) for j in peers)
        inbox = dict(data=b"".join(tags(j, me, 32) for j in peers), trust_boxes=[ready[j, me] for j in peers])
        request = dict(common, session=b"\x42" * 32, audio_boxes=[tags(me, j, 37) for j in peers],
                       trust_boxes=[active[me, j] for j in peers])
        rotation = dict(number=1, reason="initial_connection" if n == 1 else "members_changed",
                        established_at_ms=clock, switched_at_ms=clock, server_time_ms=clock,
                        interval_ms=60000, next_in_ms=60000, members=n)
        reply = dict(session=request["session"], entry_id=common["entry_id"], round=case["round"],
                     ttl_ms=3000, refresh_ms=1000, rotation=rotation, audio_boxes=[tags(j, me, 37) for j in peers],
                     trust_boxes=[active[j, me] for j in peers])
        cases.append(dict(name=name, recipient=me, ready_cbor=encode(publish).hex(), readies_cbor=encode(inbox).hex(),
                          permit_cbor=encode(request).hex(), permit_reply_cbor=encode(reply).hex()))
        if name == "zero":
            for reason, op, body in (
                ("candidate_slot_missing", "ready", dict(publish, trust_boxes=[])),
                ("wrong_phase", "ready", dict(publish, trust_boxes=request["trust_boxes"])),
                ("zero_sequence", "permit", dict(request, trust_boxes=[bytes(42)])),
                ("audio_length", "permit", dict(request, audio_boxes=[bytes(36)])),
            ):
                negative.append(dict(reject=reason, op=op, request_cbor=encode(body).hex()))
    return dict(source="reports.json", clock_ms=clock, marker="10 * sender + recipient (zero-based), repeated for tags and audio",
                cases=cases, negative=negative)


if __name__ == "__main__":
    frozen = json.loads((VECTORS / "relay.json").read_text(encoding="utf-8"))
    if frozen != examples():
        raise SystemExit("relay.json differs from the independently encoded report envelopes")
    print(f"Checked {len(frozen['cases'])} relay examples in both phases and {len(frozen['negative'])} invalid requests")
