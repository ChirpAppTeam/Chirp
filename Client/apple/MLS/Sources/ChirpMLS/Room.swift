import ChirpMLSNative
import Foundation

extension MLSClient {
    public func removePeer(_ entry: Data) throws { _ = try call(CHIRP_REMOVE, [entry]) }
    public func authorize(until end: ContinuousClock.Instant) throws {
        _ = try call(CHIRP_AUTH_BEGIN)
        let ms = Self.remaining(end)
        _ = try call(CHIRP_AUTH_FINISH, [ms.bigEndianBytes])
    }
    private static func remaining(_ end: ContinuousClock.Instant) -> UInt64 {
        let d = ContinuousClock.now.duration(to: end).components
        guard d.seconds >= 0, d.seconds < 18_446_744_073 else { return 0 }
        return UInt64(max(0, d.seconds * 1000 + d.attoseconds / 1_000_000_000_000_000))
    }
    public func startRound(_ round: Data, members: [(Data, DeviceCertificate)], kind: String,
                           base: Data?, revision: UInt64) throws {
        guard (kind == "rotate") == (base != nil) else { throw MLSError.invalid }
        let roster = CBOR.array(members.map { entry, device in
            .array([.bytes(entry), .bytes(device.account), .bytes(device.id), .bytes(device.fingerprint)])
        })
        let target = CBOR.array([.text(kind), base.map(CBOR.bytes) ?? .null, .uint(revision)])
        _ = try call(CHIRP_ROUND_START, [round, roster.data, target.data])
    }
    public func startPair(_ entry: Data, round: Data, peer: DeviceBundle, keys: DeviceKeys) throws -> Data {
        try call(CHIRP_PAIR_START, [round, entry, peer.cbor.data, keys.peer])
    }
    public func replyPair(_ entry: Data, round: Data, peer: DeviceBundle, keys: DeviceKeys, first: Data) throws -> Data {
        try call(CHIRP_PAIR_REPLY, [round, entry, peer.cbor.data, keys.peer, first])
    }
    public func finishPair(_ entry: Data, round: Data, flight: Data) throws -> Data {
        try call(CHIRP_PAIR_FINISH, [round, entry, flight])
    }
    public func prepare(round: Data, creator: Data) throws -> (offer: Data, package: Data) {
        let v = try CBOR.decode(call(CHIRP_PREPARE, [round, creator])).items
        guard v.count == 2 else { throw MLSError.invalid }
        return (v[0].data, try v[1].blob)
    }
    public func consent(round: Data, offers: CBOR) throws -> Data { try call(CHIRP_CONSENT, [round, offers.data]) }
    public func build(round: Data, consents: Data, input: Data) throws -> (welcome: Data, hash: Data, ready: Data) {
        let v = try CBOR.decode(call(CHIRP_BUILD, [round, consents, input])).items
        guard v.count == 3 else { throw MLSError.invalid }
        return try (v[0].blob, v[1].blob, v[2].blob)
    }
    @discardableResult public func setTrust(round: Data, mask: UInt16) throws -> UInt64 {
        let value = try call(CHIRP_TRUST_SET, [round, Data(UInt64(mask).bigEndianBytes.suffix(2))])
        guard value.count == 8, value.contains(where: { $0 != 0 }) else { throw MLSError.invalid }
        return value.reduce(0) { ($0 << 8) | UInt64($1) }
    }
    public func trustReady(round: Data) throws -> CBOR { try CBOR.decode(call(CHIRP_TRUST_READY, [round])) }
    public func verifyReady(round: Data, hash: Data, tags: Data, trustBoxes: CBOR) throws {
        _ = try call(CHIRP_VERIFY_READY, [round, hash, tags, trustBoxes.data])
    }
    public func checkTrust(round: Data) throws { _ = try call(CHIRP_TRUST_CHECK, [round]) }
    public func trustView(round: Data) throws -> CBOR { try CBOR.decode(call(CHIRP_TRUST_VIEW, [round])) }
    public func rotationChallenge(round: Data) throws -> Data {
        let challenge = try call(CHIRP_ROTATE_CHALLENGE, [round])
        guard challenge.count == 32 else { throw MLSError.invalid }
        return challenge
    }
    public func rotationReport(round: Data, challenges: [Data], state: UInt8) throws -> CBOR {
        guard state <= 4 else { throw MLSError.invalid }
        return try CBOR.decode(call(CHIRP_ROTATE_REPORT, [round, CBOR.array(challenges.map(CBOR.bytes)).data, Data([state])]))
    }
    public func activateRotation(round: Data, hash: Data, tags: Data, graceUntil: ContinuousClock.Instant,
                                 parameters: (ContinuousClock.Instant) throws -> CBOR) throws -> CBOR {
        _ = try call(CHIRP_SWITCH_BEGIN, [round])
        let initData = try parameters(.now)
        return try CBOR.decode(call(CHIRP_ROTATE_ACTIVATE, [round, hash, tags,
                                  min(1000, Self.remaining(graceUntil)).bigEndianBytes, initData.data]))
    }
    public func activate(round: Data, hash: Data, tags: Data, graceUntil: ContinuousClock.Instant = .now) throws {
        _ = try call(CHIRP_SWITCH_BEGIN, [round])
        _ = try call(CHIRP_ACTIVATE, [round, hash, tags, min(1000, Self.remaining(graceUntil)).bigEndianBytes])
    }
    public func discardCandidate(_ round: Data) throws { _ = try call(CHIRP_DISCARD, [round]) }
    public func retireActive() throws { _ = try call(CHIRP_RETIRE) }
    public func suspend(round: Data, keepReceiving: Bool) throws {
        _ = try call(CHIRP_SUSPEND, [round, Data([keepReceiving ? 1 : 0])])
    }
    public func sealText(_ text: String) throws -> Data { try call(CHIRP_CHAT_TEXT, [Data(text.utf8)]) }
    public func beginPermit(round: Data, state: UInt8) throws -> (ticket: Data, boxes: CBOR, trustBoxes: CBOR) {
        guard state <= 4 else { throw MLSError.invalid }
        let v = try CBOR.decode(call(CHIRP_PERMIT_BEGIN, [round, Data([state])])).items
        guard v.count == 3, try v[0].blob.count == 32 else { throw MLSError.invalid }
        return (try v[0].blob, v[1], v[2])
    }
    public func finishPermit(round: Data, ticket: Data, ttl: UInt64, refresh: UInt64, boxes: CBOR, trustBoxes: CBOR) throws
        -> [(state: UInt8, expires: ContinuousClock.Instant)?] {
        let start = ContinuousClock.now
        let v = try CBOR.decode(call(CHIRP_PERMIT_FINISH, [round, ticket, ttl.bigEndianBytes, refresh.bigEndianBytes, boxes.data, trustBoxes.data])).items
        // The permit response reserves both trailing fields. Rust applies authenticated
        // progress even when the echo is too old to show a UI report.
        guard v.count == 3, v[1] == .bool(false), v[2] == .array([]),
              try v[0].items.count == boxes.items.count else { throw MLSError.invalid }
        return try v[0].items.map { item -> (UInt8, ContinuousClock.Instant)? in
            if item == .null { return nil }
            let parts = try item.items
            guard parts.count == 2, let state = UInt8(exactly: try parts[0].number), (1...4).contains(state),
                  let ms = Int(exactly: try parts[1].number), (1...5000).contains(ms) else { throw MLSError.invalid }
            return (state, start + .milliseconds(ms))
        }
    }
    public func sealFile(_ descriptor: Data) throws -> Data { try call(CHIRP_CHAT_FILE, [descriptor]) }
    public func openChat(_ packet: Data, from expected: Data) throws -> (file: Bool, body: Data) {
        // Check the relay envelope before spending the sender's ratchet step.
        let fields = try CBOR.decode(packet).items
        guard fields.count == 3 else { throw MLSError.invalid }
        let header = try CBOR.decode(fields[0].blob).items
        guard header.count == 5, try header[2].blob == expected else { throw MLSError.rejected }
        let opened = try call(CHIRP_CHAT_OPEN, [packet])
        guard opened.count > 33, opened.prefix(32) == expected, opened[32] <= 1 else { throw MLSError.invalid }
        return (opened[32] == 1, Data(opened.dropFirst(33)))
    }
}
