import ChirpMLS
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

@Test func statusRequiresAuthenticatedServerKeyAndSite() throws {
    let n = try v6Core(), d = try v6Device(n)
    let id = try n.verify(d.bundle).id
    #expect(throws: MLSError.self) { try n.status(d.bundle.chain[0], account: d.bundle.account, device: id, root: d.bundle.root,
                                                 nonce: MLSClient.randomID(), floor: 1) }
    let alien = try MLSClient(sid: MLSClient.randomID(), origin: n.origin)
    #expect(throws: MLSError.self) { try alien.verify(d.bundle) }
}
