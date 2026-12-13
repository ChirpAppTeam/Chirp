import ChirpMLS
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

@Test func loginCannotGenerateProofWithoutNegotiatedExporter() throws {
    let core = try v6Core(), d = try v6Device(core)
    #expect(throws: MLSError.self) { try core.loginMAC(bundle: d.bundle, keys: d.keys, challenge: Data(repeating: 1, count: 1568)) }
}
