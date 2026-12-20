"""Summarize Test-RoomMedia's anonymous traces. All arithmetic is local to one clock."""

import argparse
import csv
import json
import math
from collections import Counter, defaultdict
from pathlib import Path

# Candidate preparation normally starts at -12 s. Keep the equal-length
# control window outside it and retain intervening short pending episodes.
STABLE = (-30_000_000, -20_000_000)
CUTOVER = (-5_000_000, 5_000_000)


def intervals(times, bounds):
    inside = [x for x in times if bounds[0] <= x < bounds[1]]
    gaps = sorted(b - a for a, b in zip(inside, inside[1:]))
    result = {"count": len(inside)}
    if gaps:
        for p in (50, 95, 100):
            result[f"p{p}"] = gaps[math.ceil(len(gaps) * p / 100) - 1]
    return result


def missing(events, lost):
    """Keep repeated gaps, even if both edges land on one tick. None means censored."""
    spans = []
    for i, row in enumerate(events):
        if lost(row):
            if not spans or spans[-1][1] is not None:
                spans.append([row["at"] if i else None, None])
        elif spans and spans[-1][1] is None:
            spans[-1][1] = row["at"]
    return spans


def correlate(marks):
    # A permit describes its own round. Attribute a 409 by the replacement
    # named in that response, never by the old round's last display reason.
    requests = [dict(m) for m in marks if m["kind"] == "permit"]
    decisions = [dict(m) for m in marks if m["kind"] == "switch"]
    reasons = {p["round"]: p["reason"] for p in requests if p["result"] == "applied"}
    activations = {(m["entry"], m["round"]): m["us"] for m in marks if m["kind"] == "activated"}
    targets = {}
    for d in decisions:
        d["activated"] = activations.get((d["entry"], d["round"]))
        d["reason"] = reasons.get(d["round"], "unknown") if d["candidate"] == "rotate" else d["candidate"]
        targets[d["entry"], d["base"], d["round"]] = d
    origin = {(d["entry"], d["round"]): d["reason"] for d in decisions}
    for p in requests:
        p["roundReason"] = reasons.get(p["round"], "unknown")
        p["origin"] = origin.get((p["entry"], p["round"]), "unknown")
        if not p["replacement"] and not p["retired"] and "409" not in p["result"]:
            continue
        target = targets.get((p["entry"], p["round"], p["replacement"]))
        if not p["replacement"] and "409" not in p["result"]:
            matches = [d for (entry, base, _), d in targets.items()
                       if (entry, base) == (p["entry"], p["round"])]
            target = matches[0] if len(matches) == 1 else None
        p["cause"] = target["reason"] if target else "unknown"
        if target:
            p["target"] = target["round"]
            p["replyMinusSwitch"] = p["reply"] - target["us"]
            if target["activated"] is not None:
                p["replyMinusActivation"] = p["reply"] - target["activated"]
    return requests, decisions


def cutover_permit(marks, requests, switch):
    """Keep the activation grant distinct from the first ordinary HTTP result."""
    entry, new, zero = (switch[k] for k in ("entry", "round", "us"))
    stages = {m["kind"]: m for m in marks if m["entry"] == entry and m["round"] == new
              and m["kind"] in ("challenge", "freeze", "firstPermit")}
    if not stages:
        return None
    init = stages["firstPermit"]
    starts = sorted(p["us"] - zero for p in requests if p["entry"] == entry and p["round"] == new)
    return dict(challenge=stages["challenge"]["us"] - zero, freeze=stages["freeze"]["us"] - zero,
                installed=init["us"] - zero, grantMS=init["grantMS"], proofMS=init["proofMS"],
                oldMS=init["oldMS"], ordinaryStarts=starts[:5])


def window(trace, switch, requests):
    entry, old, new, zero = (switch[k] for k in ("entry", "base", "round", "us"))
    local = [s for s in trace["snapshots"] if s["entry"] == entry]
    earlier = [dict(s, at=s["us"] - zero) for s in local if -50_000_000 <= s["us"] - zero < CUTOVER[0]]
    views = [dict(s, at=s["us"] - zero) for s in local if CUTOVER[0] <= s["us"] - zero < CUTOVER[1]]
    if not views:
        raise ValueError(f"no snapshots for entry {entry} round {new}")
    for v in views:
        v["members"] = {p["id"]: p for p in v["members"]}
    members = sorted(set().union(*(v["members"] for v in views)))
    controls = []
    for peer in members:
        row = {"id": peer}
        # Initial evidence has at most 1000 ms. On these unrestricted
        # loopbacks a longer *published* lifetime proves a regular echo.
        if peer != entry:
            for field in ("trustMS", "audioMS"):
                row[field + "EchoUS"] = next((v["at"] for v in views if v["round"] == new
                                               and v["members"].get(peer, {}).get(field, 0) > 1000), None)
        for key in ("mic", "listening"):
            row[key] = missing(views, lambda v: v["members"].get(peer, {}).get(key) is None)
            row[key + "Off"] = missing(views, lambda v: v["members"].get(peer, {}).get(key) is False)
        controls.append(row)
    changes = []
    for v in views:
        value = [v[k] for k in ("round", "ready", "mediaReady", "muted", "level", "done", "total")]
        if not changes or changes[-1][1:] != value:
            changes.append([v["at"], *value])

    marks = sorted((m for m in trace["marks"] if m["entry"] == entry), key=lambda m: m["us"])
    grant = next((m for m in marks if m["kind"] == "grant" and m["round"] == new), None)
    first = None
    if grant:
        permit = next(p for p in requests if p["entry"] == entry and p["generation"] == grant["generation"])
        first = {k: permit[k] - zero for k in ("us", "post", "reply", "done")}
        first.update(generation=permit["generation"], installed=grant["us"] - zero)
    mute = {}
    for k in ("intent", "publication"):
        states = [dict(m, at=m["us"] - zero) for m in marks if m["kind"] == k]
        before = [m for m in states if m["at"] < CUTOVER[0]]
        during = [m for m in states if CUTOVER[0] <= m["at"] < CUTOVER[1]]
        mute[k] = missing(before[-1:] + during, lambda m: m["muted"])

    frames = defaultdict(list)
    counts = Counter()
    stable_counts = Counter()
    for track in trace["tracks"]:
        if track["entry"] != entry or track["round"] not in (old, new, 0):
            continue
        k = track["kind"]
        for time in track["times"]:
            at = time - zero
            if STABLE[0] <= at < STABLE[1]:
                stable_counts[k] += 1
            if CUTOVER[0] <= at < CUTOVER[1]:
                counts[k] += 1
                if k == "auth" and track["round"] != track["delivery"]:
                    counts["lateAuth"] += 1
            frames[k, track["peer"], track["round"]].append(at)
    paths = []
    for kind, peer in [("input", 0), ("send", 0), *(("auth", p) for p in members if p != entry)]:
        previous, current = frames[kind, peer, old], frames[kind, peer, new]
        times = sorted(previous + current)
        row = dict(kind=kind, peer=peer, stable=intervals(times, STABLE), cutover=intervals(times, CUTOVER))
        if previous and current:
            row.update(last=max(previous), first=min(current), gap=min(current) - max(previous))
        paths.append(row)

    # The controller's 20 ms ticker uses the parent reader clock only.
    arrival = next((s["observerUS"] for s in local if s["round"] == new), None)
    held = trace["heldUS"][switch["slot"]] or []
    return dict(entry=entry, old=old, new=new, reason=switch["reason"],
                activation=switch["activated"] - zero if switch["activated"] is not None else None,
                firstPermit=cutover_permit(marks, requests, switch), permit=first, samples=len(views), changes=changes, controls=controls, mute=mute,
                earlierPending=missing(earlier, lambda v: v["level"] == "pending"),
                unreadySamples=sum(v["mediaReady"] is False for v in views),
                notReady=missing(views, lambda v: not v["ready"]),
                pending=missing(views, lambda v: v["level"] == "pending"),
                unavailable=missing(views, lambda v: not v["mediaReady"]),
                held=[t - arrival for t in held if arrival and CUTOVER[0] <= t - arrival < CUTOVER[1]],
                counts=counts, stableCounts=stable_counts, paths=paths)


def measure(path):
    trace = json.loads(path.read_text(encoding="utf-8"))
    requests, decisions = correlate(trace["marks"] or [])
    windows = [window(trace, d, requests) for d in decisions if d["candidate"] == "rotate"]
    results = Counter(p["result"] for p in requests)
    print(path.stem, "snapshots", len(trace["snapshots"]), "switches", dict(Counter(
        d["reason"] for d in decisions)), "permits", dict(results))
    for p in requests:
        if "409" in p["result"] or p["retired"]:
            print(" ", p)
    for w in windows:
        print(" ", w["old"], "->", w["new"], "entry", w["entry"], "pending", w["pending"],
              "mediaDown", w["unavailable"], "input/send/auth gaps (us)", [r.get("gap") for r in w["paths"]])
    report = dict(failed=trace["failed"], stableUS=STABLE, cutoverUS=CUTOVER,
                  switches=decisions, permits=requests, windows=windows)
    path.with_suffix(".summary.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    return report


def check_soak(report, rounds):
    """Require one chain of three callers. Never count a restart or a partial round."""
    windows = report["windows"]
    entries = {w["entry"] for w in windows}
    if report["failed"] or len(entries) != 3 or len(windows) != 3 * rounds:
        raise ValueError("failed or incomplete three-person run")
    chain = {}
    for w in windows:
        key = w["entry"], w["old"]
        if key in chain or w["reason"] != "scheduled_rotation" or w["activation"] is None:
            raise ValueError("duplicate, non-scheduled or unactivated decision")
        chain[key] = w
    start = {w["old"] for w in windows} - {w["new"] for w in windows}
    if len(start) != 1:
        raise ValueError("expected one initial round")
    old = start.pop()
    seen = {old}
    echoes = grants = 0
    for _ in range(rounds):
        group = [chain.pop((e, old), None) for e in entries]
        if None in group or len({w["new"] for w in group}) != 1 or group[0]["new"] in seen:
            raise ValueError("inconsistent cutover across callers")
        old = group[0]["new"]
        seen.add(old)
        for w in group:
            entry = w["entry"]
            peers = entries - {entry}
            received = [p for p in w["paths"] if p["kind"] == "auth" and "gap" in p]
            if len(received) != 2 or {p["peer"] for p in received} != peers:
                raise ValueError("missing authenticated direction across cutover")
            init = w["firstPermit"]
            if not init or not w["permit"]:
                raise ValueError("missing activation or ordinary permit observation")
            if len(w["controls"]) != 3 or {c["id"] for c in w["controls"]} != entries:
                raise ValueError("incomplete or duplicated controls")
            grants += init["grantMS"] > 0
            for c in w["controls"]:
                if c["id"] not in peers:
                    continue
                echo = (c["trustMSEchoUS"], c["audioMSEchoUS"])
                if (init["proofMS"] > 0 and None not in echo
                        and max(echo) < init["installed"] + 1000 * init["proofMS"]):
                    echoes += 1
    return grants, echoes


def directions(report):
    """Match by process slot and local switch ordinal. Entry numbers depend on arrival order."""
    slots = {s["entry"]: s["slot"] for s in report["switches"] if s["candidate"] == "rotate"}
    order = {(s["entry"], s["round"]): s["us"] for s in report["switches"]}
    sequence = Counter()
    rows = {}
    for w in sorted(report["windows"], key=lambda v: order[v["entry"], v["new"]]):
        entry = w["entry"]
        sequence[entry] += 1
        for path in w["paths"]:
            if path["kind"] == "input":
                continue
            remote = path["peer"]
            key = (sequence[entry], slots[entry], path["kind"], slots[remote] if remote else -1)
            if key in rows:
                raise ValueError("ambiguous direction")
            controls = next(c for c in w["controls"] if c["id"] == (remote or entry))
            values = dict(samples=w["samples"], pending=len(w["pending"]), unready=w["unreadySamples"],
                          micMissing=len(controls["mic"]), listeningMissing=len(controls["listening"]),
                          lastUS=path["last"], firstUS=path["first"], gapUS=path["gap"])
            for period in ("stable", "cutover"):
                for field in ("count", "p50", "p95", "p100"):
                    values[period + "_" + field] = path[period][field]
            rows[key] = values
    return rows


def compare(files, reports, baseline):
    records = []
    for path, report in zip(files, reports, strict=True):
        previous = json.loads((baseline / path.with_suffix(".summary.json").name).read_text(encoding="utf-8"))
        old, new = directions(previous), directions(report)
        if old.keys() != new.keys() or previous["failed"] or report["failed"]:
            raise ValueError(f"incomplete direction match: {path.stem}")
        for key in sorted(new):
            row = dict(zip(("switch", "slot", "kind", "peer"), key))
            row["case"] = path.stem
            for prefix, values in (("baseline", old[key]), ("current", new[key])):
                row.update({prefix + "_" + k: v for k, v in values.items()})
            row["deltaUS"] = new[key]["gapUS"] - old[key]["gapUS"]
            records.append(row)
    if not records:
        raise ValueError("no comparable directions")
    with (files[0].parent / "directions.csv").open("w", newline="", encoding="utf-8") as stream:
        writer = csv.DictWriter(stream, fieldnames=records[0])
        writer.writeheader()
        writer.writerows(records)
    print("Matched", dict(Counter(r["kind"] for r in records)), "in directions.csv")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--baseline", type=Path, help="Compare against existing R01 summaries without rewriting them")
    parser.add_argument("--expect-rounds", type=int, choices=(2, 11, 100),
                        help="Check a single three-person Soak trace against its requested length")
    args = parser.parse_args()
    directory = args.directory
    files = sorted(p for p in directory.glob("TestLiveKit*.json") if not p.name.endswith(".summary.json"))
    if not files:
        parser.error("no Test-RoomMedia traces")
    reports = [measure(p) for p in files]
    if any(r["failed"] for r in reports):
        raise SystemExit("trace includes failed test")
    if args.expect_rounds:
        if len(files) != 1 or files[0].stem != "TestLiveKitSoak":
            parser.error("expected only TestLiveKitSoak.json")
        rounds = args.expect_rounds
        grants, echoes = check_soak(reports[0], rounds)
        print(f"{rounds} scheduled rounds, grants {grants}/{3 * rounds}, "
              f"both echoes before initial deadline {echoes}/{6 * rounds}")
    if args.baseline:
        compare(files, reports, args.baseline)
