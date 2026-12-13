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

struct AdminIntent {
    let path: String
    let body: CBOR
    let challenge: String
    let expires: ContinuousClock.Instant
}

extension APIClient {
    func prepareAdmin(_ path: String, _ body: [String: CBOR]) async throws -> AdminIntent {
        let value = CBOR.map(body)
        let (status, response) = try await request(path, value)
        guard status == 428 else { throw failure(status, response) }
        let token = try response.field("challenge").string
        guard try response.field("operation").string == path, token.utf8.count == 64,
              token.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }),
              try response.field("digest").blob == Data(SHA384.hash(data: value.data)) else { throw MLSError.rejected }
        return AdminIntent(path: path, body: value, challenge: token, expires: .now + .seconds(60))
    }
    func confirmAdmin(_ intent: AdminIntent) async throws {
        guard .now < intent.expires else { throw ClientFailure(.identityExpired) }
        let (status, response) = try await request(intent.path, intent.body, intent: intent.challenge)
        guard status == 200 else { throw failure(status, response) }
        if intent.path == "/admin/reset-name" {
            try acceptProfile(response, account: intent.body.field("account").blob)
        }
        if intent.path == "/admin/room/kick" {
            let entry = try Data(hex: intent.body.field("entry_id").string, count: 32)
            onMemberRemoval? { $0.entry == entry }
        }
        if intent.path == "/admin/ban-account" || intent.path == "/admin/ban-device" {
            let accountBan = intent.path == "/admin/ban-account"
            try recordAuthorization(account: intent.body.field("account").blob,
                                    device: accountBan ? nil : intent.body.field("device").blob,
                                    revision: nil, banned: accountBan, revoked: !accountBan)
        }
    }
}

/// Match the server's scalar limits and whitespace handling so the confirmation
/// shows the exact value submitted. Passwords are never trimmed or normalized.
enum AdminRoomInput {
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
        guard value.unicodeScalars.count <= 280,
              !value.unicodeScalars.contains(where: { $0 != "\n" && $0.properties.generalCategory == .control }) else { return nil }
        return value
    }

    static func validPassword(_ value: String) -> Bool {
        (8...128).contains(value.unicodeScalars.count) && value.utf8.count <= 512
            && !value.unicodeScalars.contains(where: { $0.properties.generalCategory == .control })
    }
}
