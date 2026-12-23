import ChirpMLS
import Foundation

// Two independent hosts. Only public handshakes and encrypted frames cross the boundary.
final class VoiceFixture {
    let a: MLSClient, b: MLSClient
    let x = Data(repeating: 1, count: 32), y = Data(repeating: 2, count: 32)
    private let left: (keys: DeviceKeys, bundle: DeviceBundle)
    private let right: (keys: DeviceKeys, bundle: DeviceBundle)
    private(set) var id = Data()

    init(grant: Bool = true, onFailure: @escaping @MainActor @Sendable () -> Void = {}) throws {
        let site = try MLSClient.randomID(), session = try MLSClient.randomID()
        a = try MLSClient(sid: site, origin: "https://fixture.test")
        b = try MLSClient(sid: site, origin: "https://fixture.test")
        left = try a.newAccount().issueDevice()
        right = try b.newAccount().issueDevice()
        try a.enterRoom(roomID: "Fixture", session: session, entry: x, own: left.bundle, onInternalFailure: onFailure)
        try b.enterRoom(roomID: "Fixture", session: session, entry: y, own: right.bundle)
        for core in [a,b] { try core.authorize(until: .now + .seconds(120)) }
        try rotate(grant: grant)
    }

    func rotate(grant: Bool = true, grace: Duration = .seconds(1), discard: Bool = false,
                afterFirstSwitch: ((Data) throws -> Void)? = nil) throws {
        let round = try MLSClient.randomID()
        let l = try a.verify(left.bundle), r = try b.verify(right.bundle)
        for core in [a,b] {
            try core.startRound(round, members: [(x,l), (y,r)], kind: id.isEmpty ? "add" : "rotate",
                                base: id.isEmpty ? nil : id, revision: 3)
        }
        if id.isEmpty {
            let (i, j, p, q, m, n) = l.id.lexicographicallyPrecedes(r.id)
                ? (a,b,left,right,x,y) : (b,a,right,left,y,x)
            let one = try i.startPair(n, round: round, peer: q.bundle, keys: p.keys)
            let two = try j.replyPair(m, round: round, peer: p.bundle, keys: q.keys, first: one)
            let three = try i.finishPair(n, round: round, flight: two)
            guard try j.finishPair(m, round: round, flight: three).isEmpty else { throw MLSError.invalid }
        }
        let u = try a.prepare(round: round, creator: x), v = try b.prepare(round: round, creator: x)
        let offers = try CBOR.array([.decode(u.offer), .decode(v.offer)])
        let ca = try a.consent(round: round, offers: offers), cb = try b.consent(round: round, offers: offers)
        let created = try a.build(round: round, consents: cb, input: CBOR.array([.bytes(v.package)]).data)
        let joined = try b.build(round: round, consents: ca, input: created.welcome)
        guard created.hash == joined.hash else { throw MLSError.invalid }
        if discard {
            for core in [a,b] { try core.discardCandidate(round) }
            return
        }
        try a.setTrust(round: round, mask: 2)
        try b.setTrust(round: round, mask: 1)
        let toB = try a.trustReady(round: round), toA = try b.trustReady(round: round)
        let challenges = try id.isEmpty ? [] : [a.rotationChallenge(round: round), b.rotationChallenge(round: round)]
        for (core, tags, boxes) in [(a, joined.ready, toA), (b, created.ready, toB)] {
            try core.verifyReady(round: round, hash: created.hash, tags: tags, trustBoxes: boxes)
            try core.checkTrust(round: round)
        }
        let deadline = ContinuousClock.now + grace
        if id.isEmpty {
            try a.activate(round: round, hash: created.hash, tags: joined.ready, graceUntil: .now)
            try afterFirstSwitch?(round)
            try b.activate(round: round, hash: created.hash, tags: created.ready, graceUntil: .now)
            id = round
            if grant { try permit() }
        } else {
            let fromA = try a.rotationReport(round: round, challenges: challenges, state: 0)
            let fromB = try b.rotationReport(round: round, challenges: challenges, state: 0)
            let lease: CBOR = grant ? .array([.uint(3000), .uint(1000)]) : .null
            for (index, core) in [a, b].enumerated() {
                let result = try core.activateRotation(round: round, hash: created.hash,
                    tags: index == 0 ? joined.ready : created.ready, graceUntil: deadline) { _ in
                    .array([.bytes(index == 0 ? x : y), .bytes(challenges[index]), index == 0 ? fromB : fromA,
                            lease, .uint(2), .uint(1), .uint(0), .uint(3000), .uint(1)])
                }
                guard try (result.items[0].number > 0) == grant else { throw MLSError.invalid }
                if index == 0 { try afterFirstSwitch?(round) }
            }
            id = round
        }
    }

    func permit(ttl: UInt64 = 3000) throws {
        let p = try a.beginPermit(round: id, state: 0), q = try b.beginPermit(round: id, state: 0)
        _ = try a.finishPermit(round: id, ticket: p.ticket, ttl: ttl, refresh: 1000, boxes: q.boxes, trustBoxes: q.trustBoxes)
        _ = try b.finishPermit(round: id, ticket: q.ticket, ttl: ttl, refresh: 1000, boxes: p.boxes, trustBoxes: p.trustBoxes)
    }
    func close() { a.leaveRoom(); b.leaveRoom() }
}
