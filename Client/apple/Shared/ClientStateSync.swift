import ChirpMLS
import Foundation

struct LobbyMaintenance: Equatable {
    let revision: UInt64
    let started: Date?
    let deadline: Date?
    var active: Bool { deadline != nil }

    init(_ row: CBOR) throws {
        revision = try row.field("revision").number
        guard revision <= UInt64(Int64.max), case .map(let fields) = row, fields.count == 4
        else { throw MLSError.invalid }
        let active = try row.field("active").flag
        let start = try row.field("started_at").number
        let end = try row.field("deadline_at").number
        guard active ? (start > 0 && end > start && end <= 253_402_300_799) : (start == 0 && end == 0)
        else { throw MLSError.invalid }
        started = active ? Date(timeIntervalSince1970: Double(start)) : nil
        deadline = active ? Date(timeIntervalSince1970: Double(end)) : nil
    }
}

struct LobbySnapshot {
    let profile: MemberChoice
    let rooms: [LobbyRoom]
    let invitations: [FriendInvitation]
    let maintenance: LobbyMaintenance

    func validateRecipient(_ own: TrustedDevice) throws {
        guard profile.id == own.account, invitations.allSatisfy({ $0.context.toHash == own.fingerprint })
        else { throw ClientFailure(.invalidResponse) }
    }

    init(_ state: CBOR) throws {
        guard case .map(let fields) = state, fields.count == 4 else { throw MLSError.invalid }
        maintenance = try LobbyMaintenance(state.field("maintenance"))
        profile = try MemberChoice(state.field("profile"))
        rooms = try LobbyRoom.rooms(state)
        let account = profile.id
        for room in rooms {
            let admitted = room.members.contains { $0.account == account }
            if admitted && !room.hasPlace { throw MLSError.invalid }
            if room.hasPlace && !admitted && room.waitingCount == 0 { throw MLSError.invalid }
        }
        let rows = try state.field("invitations").items
        guard rows.count <= 64 else { throw MLSError.invalid }
        invitations = try rows.map(FriendInvitation.init)
        guard Set(invitations.map(\.id)).count == invitations.count,
              invitations.allSatisfy({ $0.account != account }) else { throw MLSError.invalid }
    }
}

struct RoomConfiguration: Identifiable, Equatable {
    let id: String, name: String, description: String, isDefault: Bool, hasPassword: Bool

    init(_ row: CBOR) throws {
        try self.init(row, lobby: false)
    }

    fileprivate init(_ row: CBOR, lobby: Bool) throws {
        guard case .map(let fields) = row, fields.count == (lobby ? 9 : 5) else { throw MLSError.invalid }
        id = try row.field("room_id").string
        name = try row.field("display_name").string
        description = try row.field("description").string
        isDefault = try row.field("is_default").flag
        hasPassword = try row.field("password_required").flag
        guard RoomAdmission.validID(id), isDefault == (id == "friends"),
              AdminRoomInput.name(name) == name, AdminRoomInput.validDescription(description)
        else { throw MLSError.invalid }
    }

    static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.id == rhs.id && lhs.name.utf8.elementsEqual(rhs.name.utf8) &&
            lhs.description.utf8.elementsEqual(rhs.description.utf8) &&
            lhs.isDefault == rhs.isDefault && lhs.hasPassword == rhs.hasPassword
    }
}

struct LobbyRoom: Identifiable, Equatable {
    static let capacity = 10
    let configuration: RoomConfiguration
    var id: String { configuration.id }
    var name: String { configuration.name }
    var description: String { configuration.description }
    var isDefault: Bool { configuration.isDefault }
    struct Member: Identifiable, Equatable {
        let id: String
        let account: Data
        let name: String
        init(_ row: CBOR) throws {
            id = try row.field("entry_id").string
            _ = try Data(hex: id, count: 32)
            account = try row.field("account").blob
            guard account.count == 32 else { throw MLSError.invalid }
            name = try row.field("display_name").string
            guard case .map(let fields) = row, fields.count == 3, NicknameInput.value(name) == name
            else { throw MLSError.invalid }
        }
    }
    let members: [Member]
    let waitingCount: Int
    let hasPlace: Bool
    var passwordRequired: Bool { configuration.hasPassword }
    var occupiedCount: Int { members.count + waitingCount }
    var isFull: Bool { occupiedCount == Self.capacity }
    var canRequestPlace: Bool { !isFull || hasPlace }
    var fullLabel: LocalizedMessage { hasPlace ? "已满（含你）" : "已满" }
    var occupancyLabel: LocalizedMessage { "已占 \(occupiedCount) 个名额，共 \(Self.capacity) 个" }
    var occupancyDetails: LocalizedMessage { "\(members.count) 人已加入 · \(waitingCount) 人候场" }

    init(_ row: CBOR) throws {
        configuration = try RoomConfiguration(row, lobby: true)
        let people = try row.field("members").items
        let waiting = try row.field("waiting_count").number
        guard try row.field("max_members").number == UInt64(Self.capacity),
              people.count <= Self.capacity, waiting <= UInt64(Self.capacity - people.count) else { throw MLSError.invalid }
        waitingCount = Int(waiting)
        hasPlace = try row.field("has_place").flag
        members = try people.map(Member.init)
        guard Set(members.map(\.id)).count == members.count,
              Set(members.map(\.account)).count == members.count else { throw MLSError.invalid }
    }
    static func matching(_ search: String, in rooms: [Self]) -> [Self] {
        let query = search.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !query.isEmpty else { return rooms }
        return rooms.filter { room in
            room.name.localizedStandardContains(query) || room.description.localizedStandardContains(query)
                || room.members.contains { $0.name.localizedStandardContains(query) }
        }
    }

    static func rooms(_ state: CBOR) throws -> [Self] {
        let rooms = try state.field("rooms").items.map(Self.init)
        guard Set(rooms.map(\.id)).count == rooms.count else { throw MLSError.invalid }
        return rooms
    }
}

enum NicknameInput {
    static func value(_ input: String) -> String? {
        let scalars = input.unicodeScalars
        guard let first = scalars.firstIndex(where: { !$0.properties.isWhitespace }),
              let last = scalars.lastIndex(where: { !$0.properties.isWhitespace }) else { return nil }
        let name = String(scalars[first...last])
        guard name.unicodeScalars.count <= 80, !name.unicodeScalars.contains(where: {
            $0.properties.isBidiControl || [.control, .lineSeparator, .paragraphSeparator].contains($0.properties.generalCategory)
        }) else { return nil }
        // Match server visibility rules. Keep the original spelling for display.
        let visible = name.unicodeScalars.filter {
            $0 != "\u{2800}" && !$0.properties.isDefaultIgnorableCodePoint && $0.properties.generalCategory != .format
        }
        guard String(visible).precomposedStringWithCompatibilityMapping.unicodeScalars.contains(where: {
            !$0.properties.isWhitespace && ![.nonspacingMark, .spacingMark, .enclosingMark].contains($0.properties.generalCategory)
        }) else { return nil }
        return name
    }
}

struct MemberChoice: Identifiable, Equatable {
    let id: Data
    let name: String
    let revision: UInt64
    let avatarRevision: Data?
    init(_ row: CBOR) throws {
        id = try row.field("account").blob; name = try row.field("display_name").string
        revision = try row.field("profile_revision").number
        guard id.count == 32, case .map(let fields) = row, fields.count == (fields["avatar_revision"] == nil ? 3 : 4),
              revision <= UInt64(Int64.max), NicknameInput.value(name) == name else { throw MLSError.invalid }
        avatarRevision = try fields["avatar_revision"].map { try Data(hex: $0.string, count: 48) }
    }
}

struct MemberDirectory {
    private(set) var members = [MemberChoice]()

    // A directory read and a profile write can finish in either order.
    // Keep the newest profile for each account still in the directory.
    mutating func refresh(_ incoming: [MemberChoice], own: Data) throws {
        guard incoming.contains(where: { $0.id == own }),
              Set(incoming.map(\.id)).count == incoming.count else { throw MLSError.invalid }
        let known = Dictionary(uniqueKeysWithValues: members.map { ($0.id, $0) })
        members = incoming.map { profile in
            if let saved = known[profile.id], saved.revision >= profile.revision { return saved }
            return profile
        }
    }

    @discardableResult mutating func update(_ profile: MemberChoice) -> Bool {
        guard let index = members.firstIndex(where: { $0.id == profile.id }),
              members[index].revision < profile.revision else { return false }
        members[index] = profile
        return true
    }
}

struct FriendInvitation: Identifiable, Hashable {
    let id: Data
    let sender: PeerPin
    let context: SASRoomContext
    var account: Data { sender.account }
    init(_ row: CBOR) throws {
        id = try row.field("id").blob
        guard id.count == 32, case .map(let fields) = row, fields.count == 5 else { throw MLSError.invalid }
        context = try SASRoomContext(row.field("room_context"))
        sender = try PeerPin(account: row.field("account").blob, device: row.field("device").blob,
                                fingerprint: row.field("fingerprint").blob)
        guard context.fromHash == sender.fingerprint else { throw MLSError.invalid }
    }
}
