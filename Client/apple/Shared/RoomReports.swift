import ChirpMLS
import CryptoKit
import Foundation

extension CBOR {
    func validBoxes(count: Int, size: Int, optional: Bool = false) -> Bool {
        guard (0...9).contains(count), case .array(let items) = self, items.count == count else { return false }
        return items.allSatisfy {
            if $0 == .null { return optional }
            guard case .bytes(let packet) = $0, packet.count == size else { return false }
            return size != 42 || packet.prefix(8).contains { $0 != 0 }
        }
    }
}

/// The relay's file audience digest omits credentials and is never a trust-report scope.
struct ReportScope: Equatable, Sendable {
    struct Member {
        let entry: Data
        let account: Data
        let device: Data
        let fingerprint: Data
    }

    let entries: [Data]
    let local: Int
    let revision: UInt64
    let digest: Data

    init(site: ServerConnection, admission: RoomAdmission, session: Data, revision: UInt64,
         roster: [(Data, DeviceCertificate)]) throws {
        try self.init(site: site, admission: admission, session: session, revision: revision,
                      members: roster.map { Member(entry: $0, account: $1.account, device: $1.id, fingerprint: $1.fingerprint) })
    }

    init(site: ServerConnection, admission: RoomAdmission, session: Data, revision: UInt64,
         members: [Member]) throws {
        entries = members.map(\.entry)
        guard (1...10).contains(entries.count), let index = entries.firstIndex(of: admission.entry),
              revision > 0, session.count == 32,
              Set(members.map(\.device)).count == members.count, Set(members.map(\.account)).count == members.count,
              members.allSatisfy({ $0.entry.count == 32 && $0.account.count == 32 && $0.device.count == 32 && $0.fingerprint.count == 48 }),
              zip(entries, entries.dropFirst()).allSatisfy({ $0.lexicographicallyPrecedes($1) }) else { throw MLSError.invalid }
        local = index
        self.revision = revision
        let scope = CBOR.array([.text(ChirpProtocol.profile), .bytes(site.sid), .text(site.origin),
                                .text(admission.roomID), .bytes(session)])
        let rows = CBOR.array(members.map { member in
            .array([.bytes(member.entry), .bytes(member.account), .bytes(member.device), .bytes(member.fingerprint)])
        })
        digest = Data(SHA384.hash(data: CBOR.array([.text("roster"), scope, .uint(revision), rows]).data))
    }

    func rows(_ view: CBOR, mask: UInt16, at start: ContinuousClock.Instant,
              until deadline: ContinuousClock.Instant) throws -> [TrustRow] {
        let fields = try view.items
        guard fields.count == 3, fields[0] == .uint(revision), fields[1] == .bytes(digest),
              case .array(let rows) = fields[2], rows.count == entries.count else { throw MLSError.invalid }
        return try rows.enumerated().map { index, item in
            let row = try item.items
            guard row.count == 4, case .uint(let version) = row[0], case .uint(let ms) = row[2],
                  case .text(let status) = row[3] else { throw MLSError.invalid }
            let value: UInt16?
            if row[1] == .null { value = nil }
            else {
                guard version > 0, let bits = try UInt16(exactly: row[1].number),
                      bits < 1 << rows.count, bits & (1 << index) == 0 else { throw MLSError.invalid }
                value = bits
            }
            if index == local {
                guard status == "local", value == mask, ms == 0 else { throw MLSError.invalid }
                return TrustRow(mask: mask)
            }
            switch status {
            case "fresh" where value != nil && (1...5000).contains(ms):
                return TrustRow(mask: value, expires: min(start + .milliseconds(ms), deadline))
            case "pending" where value == nil && ms == 0: return TrustRow(mask: nil)
            case "conflict" where version > 0 && value == nil && ms == 0: return TrustRow(mask: nil, conflict: true)
            default: throw MLSError.invalid
            }
        }
    }
}

struct RotationExchange {
    private(set) var challenge: Data?
    private(set) var challenges: [Data]?
    private(set) var requested: ContinuousClock.Instant?
    private(set) var frozen: ContinuousClock.Instant?

    mutating func request(_ core: MLSClient, round: Data) throws -> Data {
        if let challenge { return challenge }
        requested = .now
        let value = try core.rotationChallenge(round: round)
        challenge = value
        return value
    }

    mutating func observe(_ next: [Data]?, at index: Int) throws {
        if let challenges {
            guard next == challenges else { throw MLSError.rejected }
        } else if let next {
            guard next.indices.contains(index), next[index] == challenge else { throw MLSError.rejected }
            challenges = next
        }
    }

    mutating func report(_ core: MLSClient, round: Data, state: UInt8) throws -> CBOR {
        guard frozen == nil, let challenges, requested != nil else { throw MLSError.rejected }
        frozen = .now
        let packets = try core.rotationReport(round: round, challenges: challenges, state: state)
        guard packets.validBoxes(count: challenges.count - 1, size: 35) else { throw MLSError.invalid }
        return packets
    }

    func activate(_ core: MLSClient, round: Data, hash: Data, tags: Data, entry: Data,
                  decision: CBOR, received: ContinuousClock.Instant, grace: ContinuousClock.Instant,
                  deadline: ContinuousClock.Instant, baseEnd: ContinuousClock.Instant, continuous: Bool) throws -> FirstPermit {
        guard let challenge, let challenges, let requested, let frozen,
              case .map(let row) = decision, row.count == 4, row["entry_id"] == .text(entry.hexString),
              row["challenge"] == .bytes(challenge), let boxes = row["rotate_boxes"],
              boxes.validBoxes(count: challenges.count - 1, size: 35), let grant = row["grant"] else { throw MLSError.rejected }
        let window = try RotationWindow(requested: requested, frozen: frozen, received: received, deadline: deadline,
                                        baseEnd: baseEnd, continuous: continuous, grant: grant,
                                        round: round.hexString, members: challenges.count)
        var anchor: ContinuousClock.Instant?
        let result = try core.activateRotation(round: round, hash: hash, tags: tags, graceUntil: grace) { now in
            anchor = now
            return try window.parameters(entry: entry, challenge: challenge, boxes: boxes, at: now)
        }
        guard let anchor else { throw MLSError.invalid }
        return try window.installed(result, at: anchor)
    }
}

struct FirstPermit {
    let lease: ContinuousClock.Instant?
    let proof: ContinuousClock.Instant?
    let states: [RoomAudioStatus?]
    let rotation: RoomRotation?
}

/// Age rounds up, remaining authorization rounds down. Every bound is
/// anchored to the first switch, including time spent inside the native call.
struct RotationWindow {
    typealias Instant = ContinuousClock.Instant
    let requested: Instant
    let frozen: Instant
    let received: Instant
    let deadline: Instant
    let baseEnd: Instant
    let continuous: Bool
    let ttl: UInt64?
    let rotation: RoomRotation?
    let members: Int

    init(requested: Instant, frozen: Instant, received: Instant, deadline: Instant, baseEnd: Instant,
         continuous: Bool, grant: CBOR, round: String, members: Int) throws {
        guard requested <= frozen, frozen <= received, (1...10).contains(members) else { throw MLSError.invalid }
        self.requested = requested
        self.frozen = frozen
        self.received = received
        self.deadline = deadline
        self.baseEnd = baseEnd
        self.continuous = continuous
        self.members = members
        if grant == .null {
            ttl = nil
            rotation = nil
        } else {
            guard case .map(let fields) = grant, fields.count == 3, case .uint(let ms) = fields["ttl_ms"],
                  (1...3000).contains(ms), fields["refresh_ms"] == .uint(1000), let info = fields["rotation"]
            else { throw ClientFailure(.invalidMediaLease) }
            ttl = ms
            let details = try RoomRotation(info, round: round, requested: frozen, expires: frozen + .milliseconds(ms))
            guard details.reason == .scheduled, details.members == members else { throw ClientFailure(.invalidMediaLease) }
            rotation = details
        }
    }

    private func milliseconds(_ duration: Duration, up: Bool) -> UInt64 {
        let (seconds, fraction) = max(.zero, min(duration, .seconds(121))).components
        return UInt64(seconds * 1000 + (fraction + (up ? 999_999_999_999_999 : 0)) / 1_000_000_000_000_000)
    }

    func parameters(entry: Data, challenge: Data, boxes: CBOR, at anchor: Instant) throws -> CBOR {
        let cap = min(3000, milliseconds(anchor.duration(to: deadline), up: false))
        guard received <= anchor, requested.duration(to: anchor) <= .seconds(120),
              baseEnd > anchor, cap > 0 else { throw ClientFailure(.groupLeaseExpired) }
        func age(_ t: Instant) -> CBOR { .uint(milliseconds(t.duration(to: anchor), up: true)) }
        return .array([.bytes(entry), .bytes(challenge), boxes, ttl.map { .array([.uint($0), .uint(1000)]) } ?? .null,
                       age(requested), age(frozen), age(received), .uint(cap), .uint(continuous ? 1 : 0)])
    }

    func installed(_ result: CBOR, at anchor: Instant, now: Instant = .now) throws -> FirstPermit {
        let row = try result.items
        guard row.count == 3, case .uint(let grant) = row[0], case .uint(let proof) = row[1],
              case .array(let slots) = row[2], slots.count == members - 1,
              grant == 0 || (continuous && (1001...3000).contains(grant) && grant <= (ttl ?? 0)),
              proof <= min(grant, 1000), proof == 0 || members > 1 else { throw ClientFailure(.invalidMediaLease) }
        guard anchor <= now, now < min(deadline, baseEnd) else { throw ClientFailure(.groupLeaseExpired) }
        let lease = anchor + .milliseconds(grant)
        let expires = anchor + .milliseconds(proof)
        guard grant == 0 || (lease > now && lease <= min(deadline, frozen + .milliseconds(ttl ?? 0))),
              proof == 0 || expires <= min(lease, requested + .seconds(5), received + .seconds(1))
        else { throw ClientFailure(.invalidMediaLease) }
        let states = try slots.map { slot -> RoomAudioStatus? in
            if slot == .null { return nil }
            guard proof > 0, let code = try UInt8(exactly: slot.number), let audio = RoomAudioStatus(code: code)
            else { throw MLSError.invalid }
            return audio
        }
        return FirstPermit(lease: grant > 0 ? lease : nil, proof: proof > 0 ? expires : nil, states: states,
                           rotation: grant > 0 ? rotation : nil)
    }
}
