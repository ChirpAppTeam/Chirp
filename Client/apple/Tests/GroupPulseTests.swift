import ChirpMLS
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

private let nextCandidate = String(repeating: "ab", count: 32)

private func rotationFields() -> [String: CBOR] {
    ["number": .uint(2), "reason": .text("scheduled_rotation"), "members": .uint(3),
     "established_at_ms": .uint(1_800_000_000_000), "switched_at_ms": .uint(1_800_000_060_000),
     "server_time_ms": .uint(1_800_000_118_500), "interval_ms": .uint(60_000), "next_in_ms": .uint(1_500),
     "candidate": .text(nextCandidate), "candidate_kind": .text("rotate"), "base": .text("active"),
     "target_count": .uint(3), "ready": .uint(3), "accepted": .uint(0), "verify_ready": .bool(false)]
}

private func permitFields(_ rotation: CBOR?) -> [String: CBOR] {
    var fields: [String: CBOR] = ["round": .text("active"), "refresh_ms": .uint(1000), "ttl_ms": .uint(3000),
                                  "session": .bytes(Data(count: 32)), "entry_id": .text(String(repeating: "a", count: 64)),
                                  "trust_boxes": .array([.null, .null]),
                                  "audio_boxes": .array([.bytes(Data(count: 37)), .null])]
    fields["rotation"] = rotation
    return fields
}

func scheduledRotationFixture(firstRound: Bool = false) throws -> RoomRotation {
    let start = ContinuousClock.now
    var fields = rotationFields()
    for key in ["candidate", "candidate_kind", "base", "target_count", "ready", "accepted", "verify_ready"] { fields[key] = nil }
    fields["server_time_ms"] = .uint(1_800_000_082_000)
    fields["next_in_ms"] = .uint(38_000)
    if firstRound {
        fields["number"] = .uint(1)
        fields["reason"] = .text("initial_connection")
        fields["established_at_ms"] = fields["switched_at_ms"]
    }
    return try RoomRotation(.map(fields), round: "active", requested: start, expires: start + .seconds(3))
}

func confirmingRotationFixture(accepted: UInt64 = 2) throws -> RoomRotation {
    let start = ContinuousClock.now
    var fields = rotationFields()
    fields["verify_ready"] = .bool(true)
    fields["accepted"] = .uint(accepted)
    fields["next_in_ms"] = .uint(0)
    return try RoomRotation(.map(fields), round: "active", requested: start, expires: start + .seconds(3))
}

@Test func rotationCountdownConsumesTransitAndSleepWithoutAdvancingTheRound() throws {
    let start = ContinuousClock.now
    let wire = CBOR.map(permitFields(.map(rotationFields()))).data
    let grant = try MediaPermit(CBOR.decode(wire), round: "active", peerCount: 2, requested: start, now: start + .milliseconds(900))
    let info = grant.rotation
    #expect(grant.deadline == start + .seconds(3))
    #expect(grant.boxes == .array([.bytes(Data(count: 37)), .null]))
    func status(_ elapsed: Duration) -> RoomRotationStatus {
        info.status(at: start + elapsed, candidate: nextCandidate, kind: .rotate, verifyReady: false, members: 3)
    }
    #expect(status(.milliseconds(-1)) == .unavailable)
    #expect(status(.milliseconds(900)) == .current(info, seconds: 1))
    #expect(status(.milliseconds(1_500)) == .current(info, seconds: 0))
    #expect(status(.seconds(3)) == .unavailable)
    #expect(info.number == 2 && info.rotating && info.intervalSeconds == 60)
    #expect(info.isSameRosterRotation(with: nil) && info.isSameRosterRotation(with: .rotate))
    #expect(!info.isSameRosterRotation(with: .add))
    let scheduled = try scheduledRotationFixture()
    #expect(scheduled.isSameRosterRotation(with: .rotate) && !scheduled.isSameRosterRotation(with: nil))
    #expect(info.remainingSeconds(at: start + .seconds(3), members: 3) == nil)
    #expect(info.remainingSeconds(at: start, members: 2) == nil)
    #expect(info.switched.timeIntervalSince(info.established) == 60)
    #expect(info.reason == .scheduled)
    #expect(info.status(at: start, candidate: "", kind: nil, verifyReady: false, members: 3) == .unavailable)
    #expect(info.status(at: start, candidate: nextCandidate, kind: .add, verifyReady: false, members: 3) == .unavailable)
    #expect(info.status(at: start, candidate: nextCandidate, kind: .rotate, verifyReady: true, members: 3) == .unavailable)
    #expect(info.status(at: start, candidate: nextCandidate, kind: .rotate, verifyReady: false, members: 2) == .unavailable)
    let confirming = try confirmingRotationFixture()
    #expect(confirming.accepted == 2 && confirming.ready == 3 && confirming.number == 2)
    let progress = try #require(confirming.progress)
    #expect(progress.localized(in: AppLanguage.english.locale).contains("confirm"))
    #expect(progress.localized(in: AppLanguage.simplifiedChinese.locale).contains("确认"))
    let reported = try confirmingRotationFixture(accepted: 3)
    #expect(reported.number == 2)
    #expect(reported.progress == "已收齐确认，等待切换")
    #expect(try scheduledRotationFixture().progress == nil)
}

@Test func permitsRequireValidRotationDetailsAndIndependentLeaseChecks() throws {
    let start = ContinuousClock.now
    var invalid: [CBOR?] = [nil, .null, .text("unknown")]
    for (key, value) in [
        ("number", CBOR.uint(.max)), ("reason", .text("server supplied text")), ("reason", .text("initial_connection")),
        ("established_at_ms", .uint(.max)), ("switched_at_ms", .uint(0)), ("server_time_ms", .uint(.max)),
        ("interval_ms", .uint(0)), ("next_in_ms", .uint(60_001)), ("members", .uint(11)),
        ("ready", .uint(4)), ("accepted", .uint(1)), ("verify_ready", .bool(true)),
        ("candidate", .text("")), ("candidate", .text("not a round"))
    ] {
        var fields = rotationFields()
        fields[key] = value
        invalid.append(.map(fields))
    }
    for value in invalid {
        #expect(throws: ClientFailure.self) {
            try MediaPermit(.map(permitFields(value)), round: "active", peerCount: 2, requested: start, now: start)
        }
    }
    let valid = permitFields(.map(rotationFields()))
    #expect(throws: ClientFailure.self) { try MediaPermit(.map(valid), round: "other", peerCount: 2, requested: start, now: start) }
    #expect(throws: ClientFailure.self) { try MediaPermit(.map(valid), round: "active", peerCount: 2, requested: start, now: start + .seconds(3)) }
    for (key, value) in [("ttl_ms", CBOR.uint(3001)), ("refresh_ms", .uint(2000)), ("audio_boxes", .null)] {
        var fields = valid
        fields[key] = value
        #expect(throws: ClientFailure.self) { try MediaPermit(.map(fields), round: "active", peerCount: 2, requested: start, now: start) }
    }
    for boxes: CBOR in [.array([]), .array([.null]), .array([.null, .null, .null]),
                        .array([.bytes(Data(count: 33)), .null]), .map([:])] {
        var fields = valid
        fields["audio_boxes"] = boxes
        #expect(throws: ClientFailure.self) { try MediaPermit(.map(fields), round: "active", peerCount: 2, requested: start, now: start) }
    }
    var missing = valid
    missing["audio_boxes"] = nil
    #expect(throws: ClientFailure.self) { try MediaPermit(.map(missing), round: "active", peerCount: 2, requested: start, now: start) }
}

@Test func permitChecksTheRequestAudienceWhenDisplayedMembershipIsStale() throws {
    let start = ContinuousClock.now
    var fields = permitFields(.map(rotationFields()))
    // The advisory sample still describes three members. The ticket is for four.
    #expect(throws: ClientFailure(.invalidMediaLease)) {
        try MediaPermit(.map(fields), round: "active", peerCount: 3, requested: start)
    }
    fields["audio_boxes"] = .array([.null, .null, .null])
    fields["trust_boxes"] = .array([.null, .null, .null])
    #expect(throws: ClientFailure(.invalidMediaLease)) {
        try MediaPermit(.map(fields), round: "active", peerCount: 3, requested: start)
    }
    var updated = rotationFields()
    updated["members"] = .uint(4)
    updated["target_count"] = .uint(4)
    fields["rotation"] = .map(updated)
    let grant = try MediaPermit(.map(fields), round: "active", peerCount: 3, requested: start)
    #expect(grant.rotation.status(at: start, candidate: nextCandidate, kind: .rotate,
                                  verifyReady: false, members: 3) == .unavailable)
}

@Test func renewalAfterSleepCannotReviveExpiredKeysOrLeases() {
    let now = ContinuousClock.now
    for (key, lease) in [(120, 3), (2, 3)] {
        let gate = MediaContentGate()
        gate.install(round: Data(repeating: 1, count: 32), keyDeadline: now + .seconds(key))
        #expect(gate.authorize(until: now + .seconds(lease), now: now))
        gate.microphone(true)
        let wake = now + .seconds(min(key, lease))
        #expect(!gate.authorize(until: wake + .seconds(3), now: wake))
        #expect(!gate.permitsReceiving(now: wake))
        #expect(!gate.permitsCapture(now: wake))
    }
}

@Test func mediaLeaseCannotBeExtendedByDelayedReplies() throws {
    let start = ContinuousClock.now
    #expect(try mediaDeadline(requestStartedAt: start, milliseconds: 3000, now: start + .milliseconds(2900)) == start + .seconds(3))
    #expect(try mediaDeadline(requestStartedAt: start, milliseconds: 120, now: start + .milliseconds(119)) == start + .milliseconds(120))
    #expect(throws: ClientFailure(.groupLeaseExpired)) {
        try mediaDeadline(requestStartedAt: start, milliseconds: 120, now: start + .milliseconds(120))
    }
    #expect(throws: ClientFailure(.invalidMediaLease)) {
        try mediaDeadline(requestStartedAt: start, milliseconds: 3000, now: start - .milliseconds(1))
    }
    for elapsed in [3, 5] {
        #expect(throws: ClientFailure(.groupLeaseExpired)) {
            try mediaDeadline(requestStartedAt: start, milliseconds: 3000, now: start + .seconds(elapsed))
        }
    }
    for invalid: UInt64 in [0, 3001, .max] {
        #expect(throws: ClientFailure(.invalidMediaLease)) {
            try mediaDeadline(requestStartedAt: start, milliseconds: invalid, now: start)
        }
    }
}

@Test func expiredOrRevokedGateCannotReopenTheSameGrant() {
    let gate = MediaContentGate(), start = ContinuousClock.now
    gate.install(round: Data(repeating: 1, count: 32), keyDeadline: start + .seconds(120))
    #expect(gate.authorize(until: start + .seconds(3), now: start))
    gate.microphone(true)
    #expect(gate.permitsCapture(now: start))
    #expect(!gate.permitsReceiving(now: start + .seconds(3)))
    #expect(!gate.authorize(until: start + .seconds(6), now: start + .seconds(3)))
    gate.install(round: Data(repeating: 1, count: 32), keyDeadline: start + .seconds(120))
    #expect(gate.authorize(until: start + .seconds(121), now: start + .seconds(119)))
    #expect(!gate.permitsReceiving(now: start + .seconds(120)))
    gate.revoke()
    #expect(!gate.permitsCapture(now: start))
}

@Test func onlyFreshPacketsCanUseUninterruptedEncoderHistory() async throws {
    let gate = MediaContentGate(), end = ContinuousClock.now + .seconds(5)
    let a = Data(repeating: 1, count: 32), b = Data(repeating: 2, count: 32), c = Data(repeating: 3, count: 32)
    let peer = Data(repeating: 4, count: 32)
    gate.install(round: a, keyDeadline: end)
    try #require(gate.authorize(until: end))
    gate.microphone(true)
    let original = try #require(gate.captureWindow())
    try await Task.sleep(for: .milliseconds(3))
    func rotate(_ old: Data, _ new: Data) {
        gate.switchRound(to: new, from: old, keyDeadline: end, grant: end, graceUntil: .now + .milliseconds(150),
                         peers: [peer], cutover: .now, microphone: true)
    }
    rotate(a, b)
    let current = try #require(gate.captureWindow())
    let cut = current.openedMS, history = cut - 1, start = cut + 1
    try #require(history > original.openedMS)
    #expect(current.accepts(sourceMS: start, historyMS: history, nowMS: start))
    #expect(!current.accepts(sourceMS: cut, historyMS: history, nowMS: start))
    #expect(!current.accepts(sourceMS: history, historyMS: history, nowMS: start))
    #expect(!current.accepts(sourceMS: start, historyMS: original.openedMS, nowMS: start))
    #expect(!current.accepts(sourceMS: start, historyMS: start + 1, nowMS: start))
    #expect(!current.accepts(sourceMS: start, historyMS: history, nowMS: cut))
    #expect(!current.accepts(sourceMS: cut + 80, historyMS: history, nowMS: cut + 80))
    rotate(b, c)
    let next = try #require(gate.captureWindow())
    #expect(!next.accepts(sourceMS: next.openedMS + 1, historyMS: history, nowMS: next.openedMS + 1))
    gate.microphone(false)
    gate.microphone(true)
    let reopened = try #require(gate.captureWindow())
    #expect(reopened.history !== next.history && reopened.historyAfterMS == reopened.openedMS)
    #expect(!reopened.accepts(sourceMS: reopened.openedMS + 1, historyMS: next.openedMS, nowMS: reopened.openedMS + 1))
}

@Test func continuousGrantPreservesFilterHistoryButNotOldCaptureOrNewReceiverBindings() throws {
    let gate = MediaContentGate()
    let a = Data(repeating: 1, count: 32), b = Data(repeating: 2, count: 32), c = Data(repeating: 3, count: 32)
    let peer = Data(repeating: 4, count: 32)
    let now = ContinuousClock.now, end = now + .seconds(2)
    gate.install(round: a, keyDeadline: end)
    try #require(gate.authorize(until: end, now: now))
    gate.microphone(true)
    let first = try #require(gate.captureWindow(now: now))
    gate.switchRound(to: b, from: a, keyDeadline: end, grant: end, graceUntil: now + .milliseconds(100),
                     peers: [peer], cutover: now, microphone: true, now: now)
    let second = try #require(gate.captureWindow(now: now))
    #expect(first !== second && first.history === second.history)
    #expect(gate.captureRound(at: first.openedMS, historyFrom: first.openedMS) == nil)
    #expect(second.round == b)
    #expect(gate.allowsSource(a, entry: peer, boundAt: now - .seconds(1), expires: end, now: now))
    #expect(!gate.allowsSource(a, entry: peer, boundAt: now, expires: end, now: now))
    #expect(!gate.allowsSource(a, entry: c, boundAt: now - .seconds(1), expires: end, now: now))
    #expect(!gate.allowsSource(a, entry: peer, boundAt: now - .seconds(1), expires: end, now: now + .milliseconds(100)))
    #expect(!gate.allowsSource(b, entry: peer, boundAt: now, expires: now, now: now))
    gate.switchRound(to: c, from: nil, keyDeadline: end, grant: nil, graceUntil: now + .milliseconds(150),
                     peers: [peer], cutover: now, microphone: true, now: now)
    #expect(!gate.permitsCapture(now: now) && gate.permitsReceiving(now: now))
    #expect(!gate.allowsSource(a, entry: peer, boundAt: now - .seconds(1), expires: end, now: now))
    #expect(gate.allowsSource(b, entry: peer, boundAt: now - .seconds(1), expires: end, now: now))
    #expect(!gate.allowsSource(c, entry: peer, boundAt: now, expires: end, now: now))
    try #require(gate.authorize(until: end, now: now))
    gate.microphone(true)
    let third = try #require(gate.captureWindow(now: now))
    #expect(third.history !== second.history)
}

@Test func microphoneWarningNeverOutlivesTheFenceOrResurrectsAMute() throws {
    let gate = MediaContentGate(), now = ContinuousClock.now
    gate.install(round: Data(count: 32), keyDeadline: now + .seconds(3))
    try #require(gate.authorize(until: now + .seconds(2), now: now))
    gate.microphone(true)
    let before = gate.captureWindow(now: now)
    gate.suppress(until: now + .seconds(5), now: now)
    #expect(!gate.permitsCapture(now: now + .milliseconds(299)) && gate.permitsReceiving(now: now))
    let after = try #require(gate.captureWindow(now: now + .milliseconds(300)))
    #expect(after.history !== before?.history)
    gate.suppress(until: now + .milliseconds(700), now: now + .milliseconds(400))
    gate.microphone(false)
    gate.suppress(until: nil, now: now + .milliseconds(410))
    #expect(!gate.permitsCapture(now: now + .milliseconds(800)))
}

@MainActor @Test func busyAcceptanceCannotAuthorizeAnUnwrittenRetry() async throws {
    let confirmation = RoundConfirmation()
    var attempts = 0, checks = 0
    var stale: (() -> Void)?
    try await confirmation.confirm {
        checks += 1
    } send: { written in
        attempts += 1
        if attempts == 1 {
            stale = written
            written()
            throw ClientFailure(.tunnelBusy, httpStatus: 429)
        }
        stale?()
        #expect(!confirmation.possible)
        written()
        #expect(confirmation.possible)
    }
    #expect(checks == 2 && confirmation.finished)
    try await confirmation.confirm { checks += 1 } send: { _ in Issue.record("confirmation replayed") }
    #expect(checks == 2)
}

@MainActor @Test func healthyRotationRushesFourFreshReportsThenBacksOff() {
    let loop = PermitLoop(continuous: true, peers: 1)
    var start = ContinuousClock.now
    for wait in [100, 200, 300, 1000] {
        loop.begin()
        loop.complete(start: start, done: start + .milliseconds(30), success: true, evidence: nil)
        #expect(loop.next == start + .milliseconds(wait))
        start = loop.next
    }
    loop.begin()
    loop.complete(start: start, done: start + .milliseconds(30), success: true, evidence: start + .milliseconds(560))
    #expect(loop.next == start + .milliseconds(260))
    loop.begin()
    loop.complete(start: start, done: start + .milliseconds(900), success: false, evidence: nil)
    #expect(loop.next == start + .milliseconds(1050))
}

@MainActor @Test func regularRenewalBudgetsForSlowRepliesWithoutExtendingEvidence() {
    let origin = ContinuousClock.now
    func next(elapsed: Int, expires: Int, success: Bool = true) -> Duration {
        let loop = PermitLoop(continuous: false, peers: 2)
        loop.begin()
        loop.complete(start: origin, done: origin + .milliseconds(elapsed), success: success,
                      evidence: origin + .milliseconds(expires))
        return origin.duration(to: loop.next)
    }
    #expect(next(elapsed: 150, expires: 1200) == .milliseconds(900))
    #expect(next(elapsed: 310, expires: 1200) == .milliseconds(840))
    #expect(next(elapsed: 520, expires: 1450) == .milliseconds(950))
    #expect(next(elapsed: 310, expires: 620) == .milliseconds(460))
    #expect(next(elapsed: 310, expires: 610) == .seconds(1))
    #expect(next(elapsed: 310, expires: 1200, success: false) == .seconds(1))
    #expect(next(elapsed: 310, expires: 3000) == .seconds(1))
}

@Test func securityWarningSpansRevocationAndLeaseReplacementUntilAcknowledged() throws {
    let clock = ContinuousClock.now, gate = MediaContentGate(), end = clock + .seconds(3)
    let a = Data(repeating: 1, count: 32), b = Data(repeating: 2, count: 32)
    gate.suppress(until: clock + .milliseconds(300), now: clock)
    // Simulate an expiry timer tick while there is no active media round.
    #expect(!gate.permitsCapture(now: clock))
    gate.install(round: a, keyDeadline: end)
    try #require(gate.authorize(until: clock + .milliseconds(50), now: clock))
    gate.microphone(true)
    #expect(!gate.permitsCapture(now: clock))
    #expect(!gate.permitsReceiving(now: clock + .milliseconds(51)))
    gate.revoke()
    gate.switchRound(to: b, from: nil, keyDeadline: end, grant: end, graceUntil: clock,
                     peers: [], cutover: clock, microphone: true, now: clock + .milliseconds(60))
    #expect(gate.permitsReceiving(now: clock + .milliseconds(70)))
    #expect(!gate.permitsCapture(now: clock + .milliseconds(80)))
    gate.suppress(until: nil, now: clock + .milliseconds(90))
    #expect(gate.captureWindow(now: clock + .milliseconds(100))?.round == b)
}
