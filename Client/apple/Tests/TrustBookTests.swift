import ChirpMLS
import CryptoKit
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

private final class SecurityTestBundle: NSObject {}

func securityVector(_ name: String) throws -> [String: Any] {
    #if SWIFT_PACKAGE
    let bundle = Bundle.module
    #else
    let bundle = Bundle(for: SecurityTestBundle.self)
    #endif
    let url = try #require(bundle.url(forResource: name, withExtension: "json"))
    return try #require(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
}

func vectorBytes(_ hex: Any?) throws -> Data {
    let value = try #require(hex as? String)
    return try Data(hex: value, count: value.utf8.count / 2)
}

@Test func trustStoreMatchesSharedEncodingAndRejectsInvalidRows() throws {
    let v = try securityVector("trust-store")
    let sid = try vectorBytes(v["sid_hex"]), root = try vectorBytes(v["pin_hex"])
    let origin = try #require(v["origin"] as? String)
    let site = try ServerConnection(invite: "chirp://connect?v=6&origin=\(origin)&sid=\(sid.base64URL)&root=\(root.base64URL)")
    let own = try TrustedDevice(account: vectorBytes(v["owner_hex"]), root: Data(count: 2592),
                                id: Data(count: 32), fingerprint: Data(count: 48))
    let key = try vectorBytes(v["sync_key_hex"])
    let raw = try vectorBytes(v["plain_hex"]), sealed = try vectorBytes(v["sealed_hex"])
    let version = try #require(v["target_version"] as? Int)
    let wire: CBOR = .map(["version": .uint(UInt64(version)), "sealed": .bytes(sealed)])
    let decoded = try TrustBook.open(wire, site: site, own: own, key: key, previous: nil)
    #expect(decoded.encoded == raw)
    #expect(try decoded.digest == vectorBytes(v["digest_hex"]))
    #expect(try TrustBook.aad(site, account: own.account, version: UInt64(version)) == vectorBytes(v["aad_hex"]))
    #expect(try CBOR.map(["version": .uint(UInt64(version - 1)), "sealed": .bytes(sealed)]).data == vectorBytes(v["put_hex"]))
    #expect(decoded.roots.count == 2 && decoded.records.count == 4)
    let peer = Data(repeating: 0x22, count: 32)
    #expect(decoded.records[peer]?.label == "小林" && decoded.records[peer]?.platform == "windows")
    for bad in try #require(v["negative"] as? [[String: Any]]) {
        let invalid = try vectorBytes(bad["plain_hex"])
        #expect(throws: MLSError.self) { try TrustBook.decode(invalid, own: own) }
    }
    #expect(try TrustBook.open(wire, site: site, own: own, key: key, previous: decoded.record) == decoded)
    var damaged = sealed
    damaged[damaged.startIndex + 12] ^= 1
    let replaced: CBOR = .map(["version": .uint(UInt64(version)), "sealed": .bytes(damaged)])
    #expect(throws: ClientFailure(.authorizationStale)) {
        try TrustBook.open(replaced, site: site, own: own, key: key, previous: decoded.record)
    }
    #expect(throws: ClientFailure(.trustSyncInvalid)) {
        try TrustBook.open(replaced, site: site, own: own, key: key, previous: nil)
    }
    #expect(throws: ClientFailure(.authorizationStale)) {
        try TrustBook.open(.map(["version": .uint(0), "sealed": .null]), site: site, own: own, key: key, previous: decoded.record)
    }
}

@Test func accountRootsAndDevicePinsSurviveLocalRemovalAndCleanup() throws {
    let core = try v6Core(), device = try v6Device(core), account = try core.newAccount()
    let own = try TrustedDevice(device.bundle, core.verify(device.bundle))
    let phone = try account.issueDevice().bundle, desktop = try account.issueDevice().bundle
    let a = try TrustedDevice(phone, core.verify(phone)), b = try TrustedDevice(desktop, core.verify(desktop))
    let identities = [a.id: a, b.id: b]
    var book = TrustBook()
    try book.pin([a, b])
    #expect(book.friends(identities: identities, removed: [:]).devices.isEmpty)
    let both = try #require(book.cleanup([a, b], protected: []))
    #expect(both.lostRoots == [a.account])
    #expect(book.cleanup([a, a], protected: []) == nil)
    #expect(book.cleanup([a, b], protected: [b.id]) == nil)
    var empty = TrustBook()
    #expect(throws: ClientFailure(.identityChanged)) {
        try empty.pin([a, TrustedDevice(account: a.account, root: own.root, id: b.id, fingerprint: b.fingerprint)])
    }
    #expect(empty == TrustBook())
    var batch = book
    try batch.forget(both, protected: [])
    #expect(batch == empty && book.encoded.count - empty.encoded.count == both.released)
    let preview = try #require(book.cleanup([b], protected: []))
    #expect(preview.released > 0 && preview.lostRoots.isEmpty)
    #expect(book.cleanup([b], protected: [b.id]) == nil)
    #expect(throws: ClientFailure(.trustChanged)) { try book.forget(preview, protected: [b.id]) }
    try book.verify(FriendDevice(a, label: " 小林 ", platform: "ios"), previousLabel: nil)
    #expect(book.cleanup([a], protected: []) == nil)
    #expect(throws: ClientFailure(.trustChanged)) { try book.verify(b.named("小林"), previousLabel: nil) }
    let stale = try #require(book.cleanup([b], protected: []))
    var cleaned = book
    try cleaned.forget(stale, protected: [])
    #expect(cleaned.roots[a.account] != nil && cleaned.records[b.id] == nil)
    try book.verify(b.named("小林"), previousLabel: "小林")
    #expect(throws: ClientFailure(.trustChanged)) { try book.forget(stale, protected: []) }
    try book.rename(a.named("小林"), to: "林")
    #expect(throws: ClientFailure(.trustChanged)) { try book.rename(a.named("小林"), to: "Lynn") }
    let sync = book.friends(identities: identities, removed: [:])
    #expect(sync.devices.count == 2 && sync.devices.allSatisfy { $0.label == "林" })
    let local = book.friends(identities: identities, removed: [a.id: a.fingerprint])
    #expect(local.devices.map(\.id) == [b.id] && book.records[a.id]?.verified == true)
    #expect(!book.matches(account: a.account, root: own.root, id: a.id))
    #expect(!book.matches(TrustedDevice(account: a.account, root: a.root, id: a.id, fingerprint: b.fingerprint)))
    #expect(throws: ClientFailure(.identityChanged)) { try cleaned.validate(previous: book, identities: identities) }
    #expect(try TrustBook.decode(book.encoded, own: own) == book)
    var single = TrustBook()
    try single.pin([a])
    let last = try #require(single.cleanup([a], protected: []))
    #expect(last.lostRoots == [a.account])
    try single.forget(last, protected: [])
    #expect(single == TrustBook())
}

@MainActor @Test(arguments: [true, false])
func lostTrustWriteIsResolvedByExactReread(committed: Bool) async throws {
    let core = try v6Core(), device = try v6Device(core), other = try v6Device(core)
    let own = try TrustedDevice(device.bundle, core.verify(device.bundle))
    let peer = try TrustedDevice(other.bundle, core.verify(other.bundle))
    var writes = 0, reads = 0
    var stored: CBOR = .map(["version": .uint(0), "sealed": .null])
    let site = try ServerConnection(invite: v6Invite())
    let api = try APIClient(testSite: site) { path, body, _ in
        if path == "/sync/get" { reads += 1; return (200, stored) }
        try #require(path == "/sync/put")
        try #require(body.field("version") == .uint(0))
        writes += 1
        if committed { stored = try .map(["version": .uint(1), "sealed": body.field("sealed")]) }
        throw URLError(.timedOut)
    }
    defer { api.close() }
    var accepted = TrustBook()
    do {
        try await api.changeBook(own: own, key: device.syncKey, check: {}, accept: { value in
            accepted = try TrustBook.open(value, site: site, own: own, key: device.syncKey, previous: accepted.record)
            return accepted
        }, edit: { try $0.pin([peer]) })
        #expect(committed)
    } catch is URLError { #expect(!committed) }
    #expect(reads == 2 && writes == 1 && (accepted.records[peer.id] != nil) == committed)
}
