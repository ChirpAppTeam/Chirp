import ChirpMLS
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

@Test func eventsSurviveEveryFrameBoundaryAndCoalescing() throws {
    let values: [CBOR] = [.map(["rooms": .array([])]), .text("空间"), .bytes(Data(repeating: 4, count: 257))]
    let wire = values.reduce(into: Data()) { $0.append($1.data) }
    for n in 0...wire.count {
        var stream = HTTPEventStream(), result = [CBOR]()
        try stream.receive(wire.prefix(n), ended: false) { result.append($0) }
        try stream.receive(wire.dropFirst(n), ended: true) { result.append($0) }
        #expect(result == values)
    }
}
@Test func truncatedOrOversizedEventsFailClosed() {
    for bad in [Data([0x59,1,0,1]), Data([0x5a,0,8,0,0]), Data([0xbf,0xff])] {
        var stream = HTTPEventStream()
        #expect(throws: MLSError.self) { try stream.receive(bad, ended: true) { _ in Issue.record("unexpected event") } }
    }
}
