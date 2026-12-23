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

@MainActor @Test func missingLocalDeviceStopsLoginWithoutReportingPermanentRevocation() async throws {
    let core = try v6Core(), local = try v6Device(core)
    let own = try TrustedDevice(local.bundle, core.verify(local.bundle))
    await #expect(throws: ClientFailure(.identityChanged)) {
        try await AuthorizationRefresh.read(own: own, core: core, targets: { [] },
                                            status: { _, _, _ in throw ClientFailure(.unexpected) })
    }
}
