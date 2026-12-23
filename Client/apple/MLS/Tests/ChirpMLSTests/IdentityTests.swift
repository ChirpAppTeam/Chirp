@testable import ChirpMLS
import Foundation
import Testing

func site() throws -> MLSClient { try MLSClient(sid: Data(repeating: 9, count: 32), origin: "https://fixture.test:443") }
func vectors() throws -> [Data] {
    let url = try #require(Bundle.module.url(forResource: "v6", withExtension: "cbor", subdirectory: "Fixtures"))
    let items = try CBOR.decode(Data(contentsOf: url)).items
    try #require(items.count == 15)
    return try items.map { try $0.blob }
}
func device(_ core: MLSClient) throws -> (DeviceKeys, DeviceBundle) {
    try core.newAccount().issueDevice()
}

@Test func verifiesFrozenGoCertificatesAndRejectsSubstitution() throws {
    let n = try site(), v = try vectors(), root = try n.rootPublic(Data(repeating: 3, count: 32))
    let account = Data(repeating: 4, count: 32)
    let child = try DeviceBundle(account: account, root: root, chain: Array(v[2...3]))
    #expect(try n.verify(child).fingerprint.count == 48)
    let parent = try DeviceBundle(account: account, root: root, chain: [v[2]])
    try n.verifyRevocation(v[4], signer: parent, target: child)
    #expect(throws: MLSError.self) { try n.verifyRevocation(v[4], signer: child, target: parent) }
    #expect(throws: MLSError.self) { try n.verify(DeviceBundle(account: account, root: root, chain: [v[3]])) }
    #expect(throws: MLSError.self) { try n.verify(DeviceBundle(account: MLSClient.randomID(), root: root, chain: child.chain)) }
}

@Test func deterministicCBORRejectsAmbiguousFraming() throws {
    let value = CBOR.map(["long": .uint(65536), "a": .bytes(Data([1,2]))])
    #expect(try CBOR.decode(value.data) == value)
    for end in 0..<value.data.count { #expect(try CBOR.first(in: value.data.prefix(end)) == nil) }
    for invalid: [UInt8] in [[0x18, 1], [0x9f, 0xff], [0xa2,0x61,97,0,0x61,97,1], [0x61,0xff], [0, 0]] {
        #expect(throws: MLSError.self) { try CBOR.decode(Data(invalid)) }
    }
}
