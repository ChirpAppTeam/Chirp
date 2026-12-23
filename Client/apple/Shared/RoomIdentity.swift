import ChirpMLS
import CryptoKit
import Foundation

extension Data {
    init(hex: String, count: Int) throws {
        guard hex.utf8.count == count * 2 else { throw MLSError.invalid }
        var bytes = Data(capacity: count)
        var high: UInt8?
        for c in hex.utf8 {
            let digit: UInt8
            switch c {
            case 48...57: digit = c - 48
            case 97...102: digit = c - 87
            default: throw MLSError.invalid
            }
            if let h = high { bytes.append(h << 4 | digit); high = nil } else { high = digit }
        }
        self = bytes
    }
}

// Only a confirmed roster binds an entry to a friend in this call. Keep the
// display value with each message so later directory or roster edits cannot
// reassign its author.
enum RoomIdentity: Equatable, Sendable {
    case own
    case pending(account: Data)
    case guest(name: String?, fingerprint: Data, account: Data, newDevice: Bool)
    case friend(label: String, fingerprint: Data, account: Data)

    // Photos are mutable directory data. Only decorate an already confirmed
    // room identity, using the account captured with that message or member.
    func avatarAccount(own: Data?) -> Data? {
        switch self {
        case .own: own
        case .pending: nil
        case .friend(_, _, let account), .guest(_, _, let account, _): account
        }
    }

    var isPeer: Bool {
        switch self {
        case .guest, .friend: true
        case .own, .pending: false
        }
    }
    var isNewDevice: Bool {
        if case .guest(_, _, _, let additional) = self { return additional }
        return false
    }
    var fingerprint: Data? {
        switch self {
        case let .friend(_, value, _), let .guest(_, value, _, _): value
        case .own, .pending: nil
        }
    }
    var label: String? {
        switch self {
        case let .friend(name, _, _): name
        case let .guest(name, _, _, _): name
        case .own, .pending: nil
        }
    }
}

/// Both directions use the opener's ordering. Membership of a third
/// participant and routine key changes never rebind an exchange.
struct SASRoomContext: Hashable {
    let room: String
    let session: Data
    let from: Data
    let to: Data
    let fromHash: Data
    let toHash: Data

    var wire: CBOR {
        .map(["room": .text(room), "session": .bytes(session), "from_entry": .text(from.hexString),
              "to_entry": .text(to.hexString), "from_hash": .bytes(fromHash), "to_hash": .bytes(toHash)])
    }
}

extension SASRoomContext {
    init(_ value: CBOR) throws {
        guard case .map(let fields) = value, fields.count == 6 else { throw MLSError.invalid }
        room = try value.field("room").string
        session = try value.field("session").blob
        from = try Data(hex: value.field("from_entry").string, count: 32)
        to = try Data(hex: value.field("to_entry").string, count: 32)
        fromHash = try value.field("from_hash").blob
        toHash = try value.field("to_hash").blob
        guard RoomAdmission.validID(room), session.count == 32, from != to, fromHash.count == 48, toHash.count == 48
        else { throw MLSError.invalid }
    }
}

struct RoomVerification: Hashable {
    let login: UUID
    let roomID: String
    let session: Data
    let localEntry: Data
    let peerEntry: Data
    let own: TrustedDevice
    let peer: TrustedDevice

    var outgoing: SASRoomContext {
        SASRoomContext(room: roomID, session: session, from: localEntry, to: peerEntry,
                       fromHash: own.fingerprint, toHash: peer.fingerprint)
    }

    var incoming: SASRoomContext {
        SASRoomContext(room: roomID, session: session, from: peerEntry, to: localEntry,
                       fromHash: peer.fingerprint, toHash: own.fingerprint)
    }
}

struct VerificationOptions {
    struct Request: Hashable {
        let room: RoomVerification
        let invitationID: Data?
        var account: Data { room.peer.account }
        var pin: PeerPin { PeerPin(room.peer) }

        init(room: RoomVerification, invitationID: Data? = nil) {
            self.room = room
            self.invitationID = invitationID
        }

        func accepting(_ invitation: FriendInvitation) -> Self? {
            guard pin == invitation.sender, room.incoming == invitation.context,
                  invitationID == nil || invitationID == invitation.id else { return nil }
            return Self(room: room, invitationID: invitation.id)
        }
    }

    struct Conflict {
        let original: Request
        let matches: [Request]

        init(_ original: Request, invitations: [FriendInvitation]) {
            self.original = original
            matches = invitations.compactMap(original.accepting)
        }

        var continuation: Request? { matches.count == 1 ? matches[0] : nil }
    }

    let deviceCount: Int
    let incoming: [Request]
    let outgoing: [Request]
    var singleInvitation: Request? { incoming.count == 1 ? incoming.first : nil }
    var requests: [Request] { incoming + outgoing }

    init(targets: [RoomVerification], invitations: [FriendInvitation]) {
        deviceCount = targets.count
        let offers = targets.map { Request(room: $0) }
        incoming = invitations.compactMap { invitation in
            offers.lazy.compactMap { $0.accepting(invitation) }.first
        }
        let received = Set(incoming.map(\.room))
        outgoing = targets.filter { !received.contains($0) }.map { Request(room: $0) }
    }
}

struct RoomMember: Equatable, Sendable {
    let entry: Data
    let account: Data
    let device: Data
    let admitted: Bool
    let alias: String?
    let platform: String
    let hasPlatformField: Bool

    init(_ row: CBOR) throws {
        entry = try Data(hex: row.field("entry_id").string, count: 32)
        account = try Data(hex: row.field("account").string, count: 32)
        device = try row.field("device").blob
        admitted = try row.field("admitted").flag
        guard device.count == 32, case .map(let fields) = row else { throw MLSError.invalid }
        alias = try fields["alias"]?.string
        // Unknown values map to the generic badge, but the field itself is
        // forbidden in the restricted roster shown to waiting participants.
        hasPlatformField = fields["platform"] != nil
        platform = TrustBook.platform(try fields["platform"]?.string ?? "")
        guard admitted || !hasPlatformField else { throw MLSError.invalid }
        if let alias {
            guard admitted else { throw MLSError.invalid }
            _ = try Data(hex: alias, count: 32)
        }
    }

    func sameDevice(as other: Self) -> Bool {
        entry == other.entry && account == other.account && device == other.device
    }

    func friend(in trusted: [Data: VerifiedFriend]) -> VerifiedFriend? {
        guard let match = trusted[device], match.peer.id == device, match.peer.device.account == account else { return nil }
        return match
    }
}

struct RoomAudience: Equatable, Sendable {
    let sid: Data
    let session: Data
    let roster: Data

    init(sid: Data, session: Data, members: [RoomMember]) {
        self.sid = sid
        self.session = session
        roster = Data(SHA384.hash(data: CBOR.array(members.map {
            .array([.bytes($0.entry), .bytes($0.account), .bytes($0.device)])
        }).data))
    }
}

extension ApplicationSession {
    var activeInvitations: [VerificationOptions.Request] { call?.verificationOptions(in: self).incoming ?? [] }
}

extension CallController {
    func verificationOptions(in app: ApplicationSession) -> VerificationOptions {
        VerificationOptions(targets: verificationTargets, invitations: app.invitations)
    }
}
