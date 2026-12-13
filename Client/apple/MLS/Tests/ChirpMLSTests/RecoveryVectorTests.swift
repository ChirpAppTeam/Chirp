import ChirpMLS
import Foundation
import Testing

@Test func recoveryReadsGoV2AndRejectsWrongSitePasswordAndV1() throws {
    let n = try site(), file = try vectors()[9], pw = Data("fixture password".utf8)
    let material = try n.restore(file: file, password: pw)
    #expect(try material.root == n.rootPublic(Data(repeating: 3, count: 32)))
    #expect(material.syncKey == Data(repeating: 32, count: 32))
    #expect(material.account == Data(repeating: 4, count: 32))
    let fresh = try material.backup(password: pw)
    #expect(fresh != file)
    let restored = try n.restore(file: fresh, password: pw)
    #expect(restored.root == material.root)
    #expect(restored.syncKey == material.syncKey)
    #expect(restored.account == material.account)
    #expect(throws: MLSError.self) { try n.restore(file: file, password: Data(repeating: 4, count: 16)) }
    #expect(throws: MLSError.self) { try MLSClient(sid: MLSClient.randomID(), origin: n.origin).restore(file: file, password: pw) }
    #expect(throws: MLSError.self) { try MLSClient(sid: n.sid, origin: "https://other.test:443").restore(file: file, password: pw) }
    #expect(throws: MLSError.self) { try n.restore(file: Data("CHIRPKEY\0\u{1}".utf8), password: pw) }
}
