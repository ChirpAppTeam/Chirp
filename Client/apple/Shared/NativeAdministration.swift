import ChirpMLS
import CryptoKit
import Foundation

struct OnlineCertificateReminder: Equatable {
    let expires: Date

    init?(isAdmin: Bool, expires: Date?, now: Date) {
        guard isAdmin, let expires else { return nil }
        let remaining = expires.timeIntervalSince(now)
        guard remaining > 0, remaining <= 30 * 24 * 60 * 60 else { return nil }
        self.expires = expires
    }

    func message(locale: Locale, timeZone: TimeZone) -> LocalizedMessage {
        let style = Date.FormatStyle(date: .long, time: .complete, locale: locale, timeZone: timeZone)
        return "服务器在线证书将于 \(expires.formatted(style)) 到期。请提前安排停机轮换。"
    }
}

struct AdminDevice: Identifiable, Equatable {
    let account: Data, id: Data, fingerprint: Data
    let name: String
    let banned: Bool, revoked: Bool

    // Revoking the last device still leaves an activated account recoverable.
    var blocked: Bool { banned || revoked }
    var canBanAccount: Bool { !banned }

    init(_ row: CBOR) throws {
        guard case .map(let fields) = row, fields.count == 6 else { throw MLSError.invalid }
        account = try row.field("account").blob
        id = try row.field("device").blob
        fingerprint = try row.field("fingerprint").blob
        name = try row.field("name").string
        banned = try row.field("banned").flag
        revoked = try row.field("revoked").flag
        guard account.count == 32, id.count == 32, fingerprint.count == 48,
              NicknameInput.value(name) == name else { throw MLSError.invalid }
    }
}

struct AdminApplication: Identifiable, Equatable {
    let id: String, name: String, fingerprint: String, kind: String
    let account: Data

    init(_ row: CBOR) throws {
        guard case .map(let fields) = row, fields.count == 6, try row.field("state").string == "pending"
        else { throw MLSError.invalid }
        id = try row.field("request").string
        name = try row.field("name").string
        fingerprint = try row.field("fingerprint").string
        kind = try row.field("kind").string
        account = try row.field("account").blob
        guard ["register", "recover"].contains(kind), account.count == 32,
              NicknameInput.value(name) == name else { throw MLSError.invalid }
        _ = try Data(hex: id, count: 32)
        _ = try Data(hex: fingerprint, count: 48)
    }
}

/// Keep the object shown to the administrator across both network exchanges
/// and the local presence prompt. A new entry by the same person is distinct.
enum AdminTarget {
    case registration(open: Bool)
    case application(AdminApplication)
    case member(AdminDevice)
    case maintenance(revision: UInt64, active: Bool)
    case createRoom
    case room(RoomConfiguration, removing: LobbyRoom.Member?)

    func matches(rooms: [LobbyRoom], maintenance: LobbyMaintenance?) -> Bool {
        switch self {
        case let .room(target, member):
            guard let current = rooms.first(where: { $0.configuration == target }) else { return false }
            return member.map { current.members.contains($0) } ?? true
        case let .maintenance(revision, active):
            return maintenance?.revision == revision && maintenance?.active == active
        default: return true
        }
    }
}

struct AdminIntent {
    let id: UUID
    let path: String
    let body: CBOR
    let challenge: String
    let expires: ContinuousClock.Instant

    var requiresPresence: Bool {
        ["/admin/approve", "/admin/ban-device", "/admin/ban-account", "/admin/room/delete"].contains(path)
    }

    func accepts(_ reply: CBOR) throws -> Bool {
        switch path {
        case "/admin/registration", "/admin/approve", "/admin/reject", "/admin/ban-device", "/admin/ban-account",
             "/admin/room/kick", "/admin/room/delete":
            return reply == .map([:])
        case "/admin/reset-name":
            return try MemberChoice(reply).id == body.field("account").blob
        case "/admin/maintenance":
            let window = try LobbyMaintenance(reply)
            let revision = try body.field("revision").number, minutes = try body.field("minutes").number
            guard revision < UInt64(Int64.max), window.revision == revision + 1,
                  window.active == (minutes > 0) else { return false }
            let start = try reply.field("started_at").number, end = try reply.field("deadline_at").number
            return (end - start) / 60 >= minutes
        case "/admin/room/create", "/admin/room/rename", "/admin/room/description",
             "/admin/room/password", "/admin/room/clear-password":
            let result = try RoomConfiguration(reply)
            if path == "/admin/room/create" {
                guard !result.isDefault, !result.hasPassword else { return false }
            } else if try result.id != body.field("room").string { return false }
            switch path {
            case "/admin/room/create", "/admin/room/rename":
                return try result.name.utf8.elementsEqual(body.field("name").string.utf8)
            case "/admin/room/description":
                let text = try body.field("description").string
                return result.description.utf8.elementsEqual((text.isEmpty ? AdminRoomInput.defaultDescription : text).utf8)
            default:
                return result.hasPassword == (path == "/admin/room/password")
            }
        default: return false
        }
    }
}

extension APIClient {
    func adminList<T: Identifiable>(_ path: String, parse: (CBOR) throws -> T) async throws -> [T] {
        let rows = try await post(path).items.map(parse)
        guard Set(rows.map(\.id)).count == rows.count else { throw MLSError.invalid }
        return rows
    }

    func listedDevices(own: TrustedDevice, all: Bool) async throws -> [AdminDevice] {
        let rows = try await adminList(all ? "/admin/members" : "/devices", parse: AdminDevice.init)
        guard let local = rows.first(where: { $0.id == own.id }),
              local.account == own.account, local.fingerprint == own.fingerprint, !local.blocked,
              all || rows.allSatisfy({ $0.account == own.account })
        else { throw ClientFailure(.identityChanged) }
        return rows
    }

    func listedRooms() async throws -> [RoomConfiguration] {
        let rooms = try await adminList("/admin/rooms", parse: RoomConfiguration.init)
        guard rooms.contains(where: \.isDefault) else { throw MLSError.invalid }
        return rooms
    }

    /// Read-only endpoints leave the outstanding confirmation intact.
    func recheckAdmin(_ target: AdminTarget, own: TrustedDevice) async throws {
        let current: Bool
        switch target {
        case let .registration(open):
            current = try await post("/admin/settings").field("registration").flag == open
        case let .maintenance(revision, active):
            let latest = try await LobbyMaintenance(post("/admin/settings").field("maintenance"))
            current = latest.revision == revision && latest.active == active
        case let .application(row):
            current = try await adminList("/admin/requests", parse: AdminApplication.init).contains(row)
        case let .member(row):
            current = try await listedDevices(own: own, all: true).contains(row)
        case let .room(row, _):
            current = try await listedRooms().contains(row)
        case .createRoom: current = true
        }
        guard current else { throw ClientFailure(.adminTargetChanged) }
    }

    func prepareAdmin(_ path: String, _ body: [String: CBOR]) async throws -> AdminIntent {
        let id = UUID(), value = CBOR.map(body)
        latestAdminReview = id
        let expires = ContinuousClock.now + .seconds(60)
        let (status, response) = try await request(path, value)
        guard status == 428 else { throw failure(status, response) }
        guard latestAdminReview == id, isOpen, .now < expires else { throw ClientFailure(.adminExpired) }
        let token = try response.field("challenge").string
        guard case .map(let fields) = response, fields.count == 3,
              try response.field("operation").string == path, token.utf8.count == 64,
              token.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }),
              try response.field("digest").blob == Data(SHA384.hash(data: value.data)) else { throw MLSError.rejected }
        return AdminIntent(id: id, path: path, body: value, challenge: token, expires: expires)
    }

    func dismissAdmin(_ intent: AdminIntent) {
        if latestAdminReview == intent.id { latestAdminReview = nil }
    }

    func confirmAdmin(_ intent: AdminIntent) async throws {
        guard latestAdminReview == intent.id else { throw ClientFailure(.adminExpired) }
        latestAdminReview = nil
        guard isOpen, .now < intent.expires else { throw ClientFailure(.adminExpired) }
        try Task.checkCancellation()
        let status: Int, response: CBOR
        do { (status, response) = try await request(intent.path, intent.body, intent: intent.challenge) }
        catch { throw ClientFailure(.adminResultUncertain) }
        let accountBan = intent.path == "/admin/ban-account"
        let banning = accountBan || intent.path == "/admin/ban-device"
        guard status == 200 else {
            if banning && status == 403 && response == .text("DENIED") { throw ClientFailure(.adminBanDenied, httpStatus: status) }
            throw failure(status, response)
        }
        guard (try? intent.accepts(response)) == true else { throw ClientFailure(.adminResultUncertain) }
        switch intent.path {
        case "/admin/reset-name":
            try acceptProfile(response, account: intent.body.field("account").blob)
        case "/admin/room/kick":
            let entry = try Data(hex: intent.body.field("entry_id").string, count: 32)
            onRoomRemoval?(try intent.body.field("room").string, entry)
        case "/admin/room/delete":
            onRoomRemoval?(try intent.body.field("room").string, nil)
        case "/admin/ban-account", "/admin/ban-device":
            try recordAuthorization(account: intent.body.field("account").blob,
                                    device: accountBan ? nil : intent.body.field("device").blob,
                                    revision: nil, banned: accountBan, revoked: !accountBan)
        default: break
        }
    }
}


/// Match the server's scalar limits and whitespace handling so the confirmation
/// shows the exact value submitted. Passwords are never trimmed or normalized.
enum AdminRoomInput {
    // Literal response from store.DefaultRoomDescription when the editor clears a description.
    static let defaultDescription = "一个房间，几个朋友，随时聊聊。"

    private static func trimmed(_ input: String) -> String {
        let scalars = input.unicodeScalars
        guard let first = scalars.firstIndex(where: { !$0.properties.isWhitespace }),
              let last = scalars.lastIndex(where: { !$0.properties.isWhitespace }) else { return "" }
        return String(scalars[first...last])
    }

    static func name(_ input: String) -> String? {
        let value = trimmed(input)
        guard (1...80).contains(value.unicodeScalars.count),
              !value.unicodeScalars.contains(where: { $0.properties.generalCategory == .control }) else { return nil }
        return value
    }

    static func description(_ input: String) -> String? {
        let value = trimmed(input.replacingOccurrences(of: "\r\n", with: "\n"))
        return validDescription(value) ? value : nil
    }

    static func validDescription(_ value: String) -> Bool {
        value.unicodeScalars.count <= 280 &&
            !value.unicodeScalars.contains(where: { $0 != "\n" && $0.properties.generalCategory == .control })
    }

    static func validPassword(_ value: String) -> Bool {
        (8...128).contains(value.unicodeScalars.count) && value.utf8.count <= 512
            && !value.unicodeScalars.contains(where: { $0.properties.generalCategory == .control })
    }
}
