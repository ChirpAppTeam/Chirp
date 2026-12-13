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
