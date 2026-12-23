@testable import ChirpMLS
import Foundation
import Synchronization
import Testing
@testable import VoiceCore

private let sample = Data([0xf8, 0xff, 0xfe])
private final class Call: Sendable {
    let tx: VoiceSession, rx: VoiceSession
    let sender: VoiceSession.Track, receiver: VoiceSession.Track
    init(_ f: VoiceFixture, authorized: @escaping @Sendable () -> Bool = { true },
         capture: @escaping @Sendable () -> Bool = { true }) throws {
        tx = VoiceSession(authorized: { true }, capture: capture)
        rx = VoiceSession(authorized: authorized, capture: { false })
        try tx.update(native: f.a.mediaSession(), entries: ["speaker": f.x])
        try rx.update(native: f.b.mediaSession(), entries: ["speaker": f.x])
        sender = try #require(tx.attach("speaker", transmit: true))
        receiver = try #require(rx.attach("speaker", transmit: false))
    }
    func enable() {
        tx.restrict(microphone: true, listening: false)
        rx.restrict(microphone: false, listening: true)
    }
    func send(_ round: Data) throws -> Data {
        guard case let .audio(d, valid) = tx.process(sample, from: "speaker", track: sender, capturedRound: round), valid()
        else { throw MLSError.rejected }
        return d
    }
    func receives(_ d: Data, _ track: VoiceSession.Track? = nil) -> Bool {
        guard case let .audio(p, valid) = rx.process(d, from: "speaker", track: track ?? receiver) else { return false }
        return p == sample && valid()
    }
}

@Test func authenticatedVoiceAllowsReorderingAndRejectsDuplicatesAcrossReceiverBindings() async throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let c = try Call(f)
    c.enable()
    let earlier = try c.send(f.id), original = try c.send(f.id)
    let delivered = await withTaskGroup(of: Bool.self) { group in
        for _ in 0..<24 { group.addTask { c.receives(original) } }
        return await group.reduce(0) { $0 + ($1 ? 1 : 0) }
    }
    #expect(delivered == 1)
    let last = try #require(c.rx.chirpLastAuthenticatedVoiceNS(for: "speaker"))
    #expect(!c.receives(original))
    #expect(c.rx.chirpLastAuthenticatedVoiceNS(for: "speaker") == last)
    let replacement = try #require(c.rx.attach("speaker", transmit: false))
    #expect(!c.receives(earlier))
    #expect(!c.receives(original, replacement))
    #expect(c.receives(earlier, replacement))
    #expect(!c.receives(earlier, replacement))
}

@Test func refusesTamperingPlaintextAndLegacySizedInputBeforeActivity() throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let c = try Call(f)
    c.enable()
    let first = try c.send(f.id), next = try c.send(f.id)
    #expect(first.count == sample.count + 30 && first.first == sample.first)
    #expect(first.suffix(14).prefix(2) == Data([0,0]))
    #expect(next.suffix(14).prefix(2) == Data([0,1]))
    #expect(first.suffix(12) != next.suffix(12))
    for i in first.indices {
        var bad = first
        bad[i] ^= 1
        #expect(!c.receives(bad))
    }
    for n in 0...30 { #expect(!c.receives(Data(count: n))) }
    #expect(!c.receives(sample))
    #expect(!c.receives(Data(count: 31) + Data([12,0])))
    #expect(c.rx.chirpLastAuthenticatedVoiceNS(for: "speaker") == nil)
    #expect(c.receives(next))
    var damaged = first
    damaged[1] ^= 1
    #expect(!c.receives(damaged))
    #expect(c.receives(first))
}

@Test func grantHostCaptureAndListeningMustAllAllowDelivery() throws {
    let f = try VoiceFixture(grant: false)
    defer { f.close() }
    let gate = Mutex(false), mic = Mutex(false)
    let c = try Call(f, authorized: { gate.withLock { $0 } }, capture: { mic.withLock { $0 } })
    #expect(c.rx.attach("unknown", transmit: false) == nil)
    #expect(c.rx.attach("speaker", transmit: true) == nil)
    c.enable()
    mic.withLock { $0 = true }
    #expect(throws: MLSError.self) { try c.send(f.id) }
    c.tx.restrict(microphone: false, listening: false)
    try f.permit()
    #expect(throws: MLSError.self) { try c.send(f.id) }
    c.enable()
    mic.withLock { $0 = false }
    #expect(throws: MLSError.self) { try c.send(f.id) }
    mic.withLock { $0 = true }
    let packet = try c.send(f.id)
    #expect(!c.receives(packet))
    gate.withLock { $0 = true }
    c.rx.restrict(microphone: false, listening: false)
    #expect(!c.receives(packet))
    #expect(!c.rx.permitsPlayout(for: "speaker"))
    c.enable()
    #expect(c.receives(packet))
}

@Test func graceOnlyReceivesAndTwoSwitchesRetireTheOldest() throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let c = try Call(f)
    c.enable()
    let old = try c.send(f.id), late = try c.send(f.id), oldest = try c.send(f.id)
    #expect(c.receives(old))
    try f.rotate(grant: false)
    #expect(throws: MLSError.self) { try c.send(f.id) }
    #expect(!c.receives(old))
    #expect(c.receives(late))
    try f.permit()
    let second = try c.send(f.id)
    try f.rotate()
    #expect(!c.receives(oldest))
    #expect(c.receives(second))
    #expect(try c.receives(c.send(f.id)))
    c.rx.clear(retire: true)
    #expect(!c.rx.permitsPlayout(for: "speaker"))
    #expect(c.rx.chirpLastAuthenticatedVoiceNS(for: "speaker") == nil)
}

@Test func earlyFramesAreCountedOnlyWithConsentAndNeverDeliveredFromStaging() throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let c = try Call(f)
    c.enable()
    let late = try c.send(f.id)
    try f.rotate(grant: false) { next in
        let request = try f.a.beginPermit(round: next, state: 0)
        _ = try f.a.finishPermit(round: next, ticket: request.ticket, ttl: 3000, refresh: 1000, boxes: .array([.null]), trustBoxes: .array([.null]))
        #expect(try !c.receives(c.send(next)))
        #expect(c.rx.takeVoiceStats(generation: 1) == nil)
        for _ in 0..<3 { #expect(try !c.receives(c.send(next))) }
        let stats = try #require(c.rx.takeVoiceStats(generation: 1))
        #expect(stats.switchDrops == 3 && stats.frames == 0)
        #expect(c.rx.takeVoiceStats(generation: 1) == nil)
        #expect(try !c.receives(c.send(next)))
        #expect(c.rx.takeVoiceStats(generation: 3) == nil)
    }
    #expect(try !c.receives(c.send(f.id)))
    #expect(c.rx.takeVoiceStats(generation: 3) == nil)
    guard case let .audio(_, valid) = c.rx.process(late, from: "speaker", track: c.receiver), valid() else {
        throw MLSError.rejected
    }
    try f.permit()
    #expect(try c.receives(c.send(f.id)))
    #expect(valid())
    try f.b.removePeer(f.x)
    #expect(!valid() && !c.rx.permitsPlayout(for: "speaker"))
}

@Test func localPermitEditsDoNotGrantAccessOrReplayFrames() throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let c = try Call(f), receiver = try f.b.mediaSession()
    c.enable()
    let packet = try c.send(f.id)
    // A throwing writer must always release its coordination scope.
    #expect(throws: MLSError.self) {
        try receiver.switchingRosterKeys {
            try receiver.withPermitUpdate { throw MLSError.rejected }
        }
    }
    #expect(c.receives(packet))
    #expect(!c.receives(packet))

    let next = try c.send(f.id)
    guard case let .audio(_, valid) = c.rx.process(next, from: "speaker", track: c.receiver) else {
        throw MLSError.rejected
    }
    #expect(valid())
    receiver.withPermitUpdate {
        c.rx.restrict(microphone: false, listening: false)
        #expect(!valid())
    }
    c.enable()
    #expect(!valid() && !c.receives(next))
}

@Test func incomingSwitchWaitIsBoundedAndCannotAuthorizeStagedKeys() throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let c = try Call(f), receiver = try f.b.mediaSession()
    c.enable()
    let old = try c.send(f.id)
    try f.rotate { next in
        let early = try c.send(next)
        receiver.switchingRosterKeys {
            // Model a slow install. No queue, fallback key or retry.
            #expect(!c.receives(early))
            #expect(c.receives(old))
        }
    }
    #expect(!c.receives(old))
    #expect(try c.receives(c.send(f.id)))
}

@Test func reinstallAfterPausePreservesBothDirections() throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let c = try Call(f)
    c.enable()
    let first = try c.send(f.id)
    #expect(c.receives(first))
    c.tx.clear()
    c.rx.clear()
    #expect(throws: MLSError.self) { try c.send(f.id) }
    try c.tx.update(native: f.a.mediaSession(), entries: ["speaker": f.x])
    try c.rx.update(native: f.b.mediaSession(), entries: ["speaker": f.x])
    c.enable()
    #expect(!c.receives(first))
    let second = try c.send(f.id)
    #expect(second.suffix(14).prefix(2) == Data([0,1]))
    #expect(c.receives(second))
}

@Test func voiceRetiredDuringAuthenticationCannotEnterTheDecoder() throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let checks = Mutex(0), onCommit = Mutex<(@Sendable () -> Void)?>(nil)
    let c = try Call(f, authorized: {
        if checks.withLock({ $0 += 1; return $0 == 2 }) { onCommit.withLock { $0 }?() }
        return true
    })
    c.enable()
    onCommit.withLock { $0 = { [weak c] in c?.rx.clear(retire: true) } }
    #expect(try !c.receives(c.send(f.id)))
    #expect(c.rx.chirpLastAuthenticatedVoiceNS(for: "speaker") == nil)
}

@Test func finalHandoffRejectsMutedAndReplacedTracks() throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let c = try Call(f)
    c.enable()
    guard case let .audio(d, sent) = c.tx.process(sample, from: "speaker", track: c.sender, capturedRound: f.id),
          case let .audio(_, played) = c.rx.process(d, from: "speaker", track: c.receiver)
    else { Issue.record("Missing authorized frame"); return }
    #expect(sent() && played())
    c.tx.restrict(microphone: false, listening: false)
    c.enable()
    #expect(!sent())
    _ = try #require(c.rx.attach("speaker", transmit: false))
    #expect(!played())
}

@Test func voiceDecryptionTimingRequiresConsentAndDropsEarlierGenerations() throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let c = try Call(f)
    c.enable()
    #expect(try c.receives(c.send(f.id)))
    #expect(c.rx.takeVoiceStats(generation: 1) == nil)
    let frame = try c.send(f.id)
    #expect(c.receives(frame))
    #expect(!c.receives(frame))
    #expect(try c.receives(c.send(f.id)))
    let s = try #require(c.rx.takeVoiceStats(generation: 1))
    #expect(s.frames == 2 && s.totalNS >= s.maxNS && s.maxNS > 0)
    #expect(c.rx.takeVoiceStats(generation: 1) == nil)
    #expect(try c.receives(c.send(f.id)))
    #expect(c.rx.takeVoiceStats(generation: 3) == nil)
    #expect(try c.receives(c.send(f.id)))
    #expect(c.rx.takeVoiceStats(generation: 0) == nil)
}

@Test func graceExpiresWithoutNewEventsAndCannotEraseTheNewRound() async throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let c = try Call(f)
    c.enable()
    let old = try c.send(f.id)
    try f.rotate(grace: .milliseconds(40))
    try await Task.sleep(for: .milliseconds(150))
    #expect(!c.receives(old))
    #expect(try c.receives(c.send(f.id)))
}

@Test func interruptedCandidateCannotResetOrExtendActivePermission() async throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let c = try Call(f)
    c.enable()
    let first = try c.send(f.id)
    try f.rotate(discard: true)
    #expect(c.receives(first))
    #expect(try c.receives(c.send(f.id)))
    try f.permit(ttl: 80)
    try await Task.sleep(for: .milliseconds(150))
    #expect(!c.rx.permitsPlayout(for: "speaker"))
    #expect(throws: MLSError.self) { try c.send(f.id) }
    #expect(throws: MLSError.self) { try f.permit() }
}

@Test func applePayloadBudgetDropsBeforeAllocationAndOnlyCountsWithConsent() throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let c = try Call(f)
    c.enable()
    let tooLarge = Data(repeating: 0xf8, count: 1071)
    func drop() -> Bool {
        if case .ignored = c.tx.process(tooLarge, from: "speaker", track: c.sender, capturedRound: f.id) { return true }
        return false
    }
    #expect(drop())
    #expect(c.tx.takeVoiceStats(generation: 1) == nil)
    #expect(drop())
    #expect(c.tx.takeVoiceStats(generation: 1)?.oversize == 1)
    #expect(c.tx.takeVoiceStats(generation: 1) == nil)
    let plain = Data(tooLarge.dropLast())
    guard case let .audio(wire, valid) = c.tx.process(plain, from: "speaker", track: c.sender, capturedRound: f.id), valid(),
          case let .audio(opened, play) = c.rx.process(wire, from: "speaker", track: c.receiver), play()
    else { throw MLSError.rejected }
    #expect(wire.count == 1100 && wire.suffix(14).prefix(2) == Data([0, 0]) && opened == plain)
}

@Test @MainActor func internalFrameFailureRevokesEveryBindingAndNotifiesTheRoomOnce() async throws {
    var notices = 0
    let f = try VoiceFixture { notices += 1 }
    defer { f.close() }
    let native = try f.a.mediaSession()
    let closed = Mutex(false)
    let host = VoiceSession(authorized: { true }, capture: { true }, onFailure: { closed.withLock { $0 = true } })
    try host.update(native: native, entries: ["me": f.x, "peer": f.y])
    host.restrict(microphone: true, listening: true)
    let tx = try #require(host.attach("me", transmit: true))
    let rx = try f.a.mediaSession().bind(entry: f.y, transmit: false)
    guard case let .audio(_, valid) = host.process(sample, from: "me", track: tx, capturedRound: f.id) else { throw MLSError.rejected }

    // Feed the ABI status into the same failure branch as chirp_voice_frame.
    // No random source override or secret export is needed.
    guard case .invalid = rx.failure(3), case .ignored = rx.failure(7) else { throw MLSError.invalid }
    #expect(valid() && rx.permitted && !native.hasFailed)
    guard case .internalFailure = rx.failure(6) else { Issue.record("Internal became a packet drop"); return }
    #expect(native.hasFailed && !valid() && !rx.permitted)
    guard case .internalFailure = host.process(sample, from: "me", track: tx, capturedRound: f.id) else {
        Issue.record("The other direction missed retirement")
        return
    }
    #expect(host.isRetired && closed.withLock { $0 })
    #expect(host.attach("me", transmit: true) == nil)
    #expect(throws: MLSError.self) { try host.update(native: native, entries: ["me": f.x]) }
    #expect(throws: MLSError.self) { try f.a.mediaSession().bind(entry: f.x, transmit: true) }
    let limit = ContinuousClock.now + .seconds(1)
    while notices == 0 && ContinuousClock.now < limit { await Task.yield() }
    #expect(notices == 1)
}

@Test func authenticatedProgressPrunesWhilePausedWithoutAFreshUIEcho() throws {
    let f = try VoiceFixture()
    defer { f.close() }
    let c = try Call(f)
    c.enable()
    c.rx.restrict(microphone: false, listening: false)
    let first = try c.send(f.id)
    for _ in 1..<40 { _ = try c.send(f.id) }
    let report = try f.a.beginPermit(round: f.id, state: 4)
    #expect(try report.boxes.items[0].blob.count == 37)
    let request = try f.b.beginPermit(round: f.id, state: 0)
    let visible = try f.b.finishPermit(round: f.id, ticket: request.ticket, ttl: 3000, refresh: 1000, boxes: report.boxes, trustBoxes: report.trustBoxes)
    #expect(visible.count == 1 && visible[0] == nil)
    c.enable()
    #expect(!c.receives(first))
    #expect(try c.receives(c.send(f.id)))
}
