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
    case pending(account: Data, needsVerification: Bool)
    case friend(label: String, fingerprint: Data, account: Data)

    // Photos are mutable directory data. Only decorate an already confirmed
    // room identity, using the account captured with that message or member.
    func avatarAccount(own: Data?) -> Data? {
        switch self {
        case .own: own
        case .pending: nil
        case .friend(_, _, let account): account
        }
    }

    var accountToVerify: Data? {
        guard case let .pending(account, true) = self else { return nil }
        return account
    }
}

// Keep the exact two entries with a room action, including across a sheet
// dismissal or a busy response. A directory invitation has no room authority.
struct RoomVerification: Hashable {
    let session: Data
    let revision: UInt64
    let localEntry: Data
    let peerEntry: Data
    let peer: TrustedDevice
}

struct VerificationOptions {
    struct Request: Hashable {
        let account: Data
        let pin: FriendCode?
        let room: RoomVerification?
        let invitationID: Data?

        init(account: Data, pin: FriendCode? = nil, room: RoomVerification? = nil, invitationID: Data? = nil) {
            self.account = account
            self.pin = pin ?? room.map { FriendCode($0.peer) }
            self.room = room
            self.invitationID = invitationID
        }

        func accepting(_ invitation: FriendInvitation) -> Self? {
            guard account == invitation.account, pin == nil || pin == invitation.sender,
                  room.map({ FriendCode($0.peer) == invitation.sender }) ?? true,
                  invitationID == nil || invitationID == invitation.id else { return nil }
            return Self(account: account, pin: invitation.sender, room: room, invitationID: invitation.id)
        }

        func matches(_ peer: TrustedDevice) -> Bool {
            account == peer.account && (pin == nil || pin == FriendCode(peer)) && (room == nil || room?.peer == peer)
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
    var requests: [Request] { incoming + outgoing }

    init(targets: [RoomVerification], invitations: [FriendInvitation], roomOnly: Bool) {
        deviceCount = targets.count
        let offers = targets.map { Request(account: $0.peer.account, room: $0) }
        incoming = invitations.compactMap { invitation in
            if let match = offers.lazy.compactMap({ $0.accepting(invitation) }).first { return match }
            return roomOnly ? nil : Request(account: invitation.account).accepting(invitation)
        }
        let received = Set(incoming.compactMap(\.room))
        outgoing = targets.filter { !received.contains($0) }.map { Request(account: $0.peer.account, room: $0) }
    }
}

struct RoomMember: Equatable, Sendable {
    let entry: Data
    let account: Data
    let device: Data
    let admitted: Bool
    let alias: String?

    init(_ row: CBOR) throws {
        entry = try Data(hex: row.field("entry_id").string, count: 32)
        account = try Data(hex: row.field("account").string, count: 32)
        device = try row.field("device").blob
        admitted = try row.field("admitted").flag
        guard device.count == 32, case .map(let fields) = row else { throw MLSError.invalid }
        alias = try fields["alias"]?.string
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

    func identity(localEntry: Data, confirmed: Bool, trusted: [Data: VerifiedFriend]) -> RoomIdentity {
        if entry == localEntry { return .own }
        let peer = friend(in: trusted)?.peer
        guard confirmed, let peer else { return .pending(account: account, needsVerification: peer == nil) }
        return .friend(label: peer.label, fingerprint: peer.device.fingerprint, account: peer.device.account)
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
