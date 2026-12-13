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
        for core in [a,b] { try core.startRound(round, members: [(x,l), (y,r)]) }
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
        for (core,tags) in [(a,joined.ready), (b,created.ready)] {
            try core.verifyReady(round: round, hash: created.hash, tags: tags)
        }
        let deadline = ContinuousClock.now + grace
        try a.activate(round: round, hash: created.hash, tags: joined.ready, graceUntil: deadline)
        try afterFirstSwitch?(round)
        try b.activate(round: round, hash: created.hash, tags: created.ready, graceUntil: deadline)
        id = round
        if grant { try permit() }
    }

    func permit(ttl: UInt64 = 3000) throws {
        let p = try a.beginPermit(round: id, state: 0), q = try b.beginPermit(round: id, state: 0)
        _ = try a.finishPermit(round: id, ticket: p.ticket, ttl: ttl, refresh: 1000, boxes: q.boxes)
        _ = try b.finishPermit(round: id, ticket: q.ticket, ttl: ttl, refresh: 1000, boxes: p.boxes)
    }
    func close() { a.leaveRoom(); b.leaveRoom() }
}
