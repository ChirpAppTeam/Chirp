import ChirpMLS
import Foundation
import Testing

@Test func friendsRequireBothDirectionalTagsAndConsumeFailedExchanges() throws {
    let a = try site(), b = try site(), (ak, ab) = try device(a), (bk, bb) = try device(b)
    for wrong in [true, false] {
        let first = try a.startSAS(own: ab, peer: bb, keys: ak)
        let reply = try b.replySAS(own: bb, peer: ab, keys: bk, first: first)
        let reveal = try a.receiveSAS(reply)
        let ciphertexts = try b.receiveSAS(reveal)
        #expect(try a.receiveSAS(ciphertexts).isEmpty)
        let code = try a.sasCode()
        #expect(try b.sasCode() == code)
        #expect(code.split(separator: "-").allSatisfy { $0.count == 4 && (Int($0) ?? 9000) < 8192 })
        let left = try a.confirmSAS(code), right = try b.confirmSAS(code)
        if wrong {
            #expect(throws: MLSError.self) { try a.finishSAS(left) }
            #expect(throws: MLSError.self) { try a.finishSAS(right) }
            b.cancelSAS()
        } else {
            #expect(try a.finishSAS(right) == a.verify(bb).fingerprint)
            #expect(try b.finishSAS(left) == b.verify(ab).fingerprint)
        }
    }
}
@Test func loginAndStatusRequireCompletedPinnedTLS() throws {
    let n = try site(), (keys, b) = try device(n)
    #expect(throws: MLSError.self) { try n.binding() }
    #expect(throws: MLSError.self) { try n.loginMAC(bundle: b, keys: keys, challenge: Data(repeating: 0, count: 1568)) }
    #expect(throws: MLSError.self) { try n.status(Data(), account: b.account, device: n.verify(b).id, root: b.root, nonce: MLSClient.randomID(), floor: 0) }
}
