import ChirpMLS
import Foundation
import Network

struct ServerConnection: Equatable, Sendable {
    let origin: String
    let sid: Data
    let pin: Data
    let pinAuthority: String
    var authority: String { String(origin.dropFirst("https://".count)) }

    init(invite: String) throws {
        guard invite.utf8.count <= 4096,
              let u = URLComponents(string: invite), u.scheme == "chirp", u.host == "connect", u.path.isEmpty,
              u.user == nil, u.password == nil, u.port == nil, u.fragment == nil,
              let items = u.queryItems, items.count == 4, Set(items.map(\.name)) == ["v", "origin", "sid", "root"] else {
            throw ClientFailure(.invalidServerAddress)
        }
        func value(_ name: String) throws -> String {
            guard let s = items.first(where: { $0.name == name })?.value else { throw ClientFailure(.invalidServerAddress) }
            return s
        }
        guard try value("v") == "6" else { throw ClientFailure(.invalidServerConfiguration) }
        origin = try value("origin")
        sid = try Data(base64URL: value("sid"), count: 32)
        pin = try Data(base64URL: value("root"), count: 48)
        // The Rust origin parser is also used to construct signed site contexts.
        _ = try MLSClient(sid: sid, origin: origin)
        guard let c = URLComponents(string: origin), c.scheme == "https", let host = c.host,
              c.user == nil, c.password == nil, c.path.isEmpty, c.query == nil, c.fragment == nil,
              c.url?.absoluteString == origin else { throw ClientFailure(.invalidServerAddress) }
        // Equivalent spellings of a network origin must share the same persisted pin.
        let name = host.trimmingCharacters(in: CharacterSet(charactersIn: "[]")).lowercased()
        let canonical = IPv6Address(name).map { "[" + $0.rawValue.hexString + "]" } ?? name
        pinAuthority = canonical + ":" + String(c.port ?? 443)
    }
}

/// A shortcut is a public connection code, never a credential. Each use
/// still requires the separate Keychain pin and generation for this server.
struct RecentServers: Equatable {
    struct Entry: Identifiable, Equatable {
        let code: String
        let site: ServerConnection
        var id: String { site.origin }

        init(_ code: String) throws {
            site = try ServerConnection(invite: code)
            self.code = code
        }
    }

    private(set) var entries = [Entry]()
    private static let limit = 32

    init(_ data: Data?) throws {
        guard let data else { return }
        let list = try CBOR.decode(data).items
        guard list.count <= Self.limit else { throw MLSError.invalid }
        entries = try list.map { try Entry($0.string) }
        guard Set(entries.map(\.id)).count == entries.count else { throw MLSError.invalid }
    }

    mutating func remember(_ server: Entry) {
        entries.removeAll { $0.id == server.id }
        entries.insert(server, at: 0)
        if entries.count > Self.limit { entries.removeLast() }
    }

    var data: Data { CBOR.array(entries.map { .text($0.code) }).data }
}

extension Data {
    var base64URL: String {
        base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }
    init(base64URL s: String, count: Int) throws {
        let padded = s.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        guard s.utf8.count == (count * 8 + 5) / 6,
              let d = Data(base64Encoded: padded + String(repeating: "=", count: (4 - padded.count % 4) % 4)),
              d.count == count, d.base64URL == s else { throw MLSError.invalid }
        self = d
    }
    var hexString: String { map { String(format: "%02x", $0) }.joined() }
}
