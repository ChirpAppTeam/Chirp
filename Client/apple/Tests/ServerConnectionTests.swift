import ChirpMLS
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

func v6Invite() -> String {
    "chirp://connect?v=6&origin=https://fixture.test:443&sid=" + Data(repeating: 9, count: 32).base64URL +
        "&root=" + Data(repeating: 7, count: 48).base64URL
}
func v6Core() throws -> MLSClient {
    let site = try ServerConnection(invite: v6Invite())
    return try MLSClient(sid: site.sid, origin: site.origin)
}
@Test func requiresOneCanonicalPinnedInstance() throws {
    let valid = v6Invite(), parsed = try ServerConnection(invite: valid)
    #expect(parsed.authority == "fixture.test:443")
    #expect(try ServerConnection(invite: valid.replacingOccurrences(of: "fixture.test:443", with: "FIXTURE.TEST")).pinAuthority == parsed.pinAuthority)
    for bad in [valid + "&sid=x", valid + "&token=x", valid + "#x", valid.replacingOccurrences(of: "v=6", with: "v=5"),
                valid.replacingOccurrences(of: "https:", with: "http:"), valid.replacingOccurrences(of: "fixture.test", with: "user@fixture.test"),
                valid.replacingOccurrences(of: ":443&sid", with: ":443/path&sid"), valid.replacingOccurrences(of: "&root=", with: "=&root=")] {
        #expect(throws: (any Error).self) { try ServerConnection(invite: bad) }
    }
}

@Test func recentServerChoicesKeepTheLatestThirtyTwoConfirmedOrigins() throws {
    var history = try RecentServers(nil)
    let entries = try (0...32).map { i in
        try RecentServers.Entry(v6Invite().replacingOccurrences(of: "fixture.test", with: "s\(i).fixture.test"))
    }
    for server in entries { history.remember(server) }
    #expect(history.entries == Array(entries[1...].reversed()))
    let roundTrip = try RecentServers(history.data)
    #expect(roundTrip == history)
    history.remember(entries[4])
    #expect(history.entries.count == 32 && history.entries.first == entries[4] && history.entries[1] == entries[32])
    #expect(throws: (any Error).self) { try RecentServers(CBOR.array(entries.map { .text($0.code) }).data) }
    #expect(throws: (any Error).self) { try RecentServers(CBOR.array([.text(v6Invite()), .text(v6Invite())]).data) }
    #expect(throws: (any Error).self) { try RecentServers(CBOR.array([.text("invalid")]).data) }
}
