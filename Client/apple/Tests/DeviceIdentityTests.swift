import ChirpMLS
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

func v6Device(_ n: MLSClient) throws -> LocalDevice {
    let secret = try n.newAccount(), device = try secret.issueDevice()
    return try LocalDevice(bundle: device.bundle, keys: device.keys, syncKey: secret.syncKey)
}
@Test func deviceStorageRequiresAccountAndAllThreeCertifiedKeys() throws {
    let core = try v6Core(), device = try v6Device(core)
    let d = try LocalDevice(device.cbor.data, core: core, account: device.bundle.account)
    #expect(d.bundle == device.bundle)
    #expect(throws: MLSError.self) { try LocalDevice(device.cbor.data, core: core, account: MLSClient.randomID()) }
    var row = try device.cbor.items; row[1] = .bytes(try core.newDevice().raw)
    #expect(throws: MLSError.self) { try LocalDevice(CBOR.array(row).data, core: core, account: device.bundle.account) }
}

@MainActor @Suite(.serialized) struct NativeIdentityChecks {}

@Test func accountIndexTracksBothIdentitiesAndRejectsInvalidSelections() throws {
    let first = Data(repeating: 1, count: 32), second = Data(repeating: 2, count: 32)
    func index(_ selected: Data?, saved: [Data], pending: [Data]) throws -> DeviceIdentityStore.AccountIndex {
        let bytes = CBOR.array([selected.map(CBOR.bytes) ?? .null, .array(saved.map(CBOR.bytes)), .array(pending.map(CBOR.bytes))]).data
        return try DeviceIdentityStore.AccountIndex(bytes)
    }
    let both = try index(first, saved: [second, first], pending: [first])
    let restored = try DeviceIdentityStore.AccountIndex(both.data)
    #expect(restored.selected == first)
    #expect(restored.choices == [.init(id: first, hasPendingIdentity: true), .init(id: second, hasPendingIdentity: false)])
    #expect(try index(nil, saved: [second], pending: []).selected == nil)
    #expect(throws: MLSError.invalid) { try index(first, saved: [second], pending: []) }
    #expect(throws: MLSError.invalid) { try index(nil, saved: [first, first], pending: []) }
    #expect(throws: MLSError.invalid) { try index(nil, saved: [], pending: [Data([1])]) }
}

@Test func permanentAuthorizationSurvivesRefreshAndReload() throws {
    let core = try v6Core(), parent = try v6Device(core)
    let parentID = try core.verify(parent.bundle).id
    let childID = try MLSClient.randomID(), keys = try core.newDevice()
    let child = try core.issueChild(parent: parent.bundle, keys: parent.keys, device: childID, publicKeys: core.publicKeys(keys))
    var state = AuthorizationHistory(revision: 1)
    try state.record(device: parentID, banned: false, revoked: false, revision: 1)
    try state.record(device: parentID, banned: false, revoked: true, revision: 2)
    try state.record(device: childID, banned: false, revoked: false, revision: 2)
    #expect(try core.verify(child).id == childID)
    let other = try MLSClient.randomID()
    try state.record(device: other, banned: false, revoked: true, revision: 3)
    var restored = try AuthorizationHistory(state.data)
    #expect(restored == state)
    try restored.requireAllowed(childID)
    #expect(throws: ClientFailure(.identityBlacklisted)) { try restored.requireAllowed(other) }
    for revision: UInt64 in [3, 4] {
        #expect(throws: ClientFailure(.identityBlacklisted)) {
            try restored.record(device: parentID, banned: false, revoked: false, revision: revision)
        }
    }
    #expect(restored == state)
    try restored.record(device: childID, banned: true, revoked: false, revision: 4)
    let banned = try AuthorizationHistory(restored.data)
    #expect(banned.banned && banned.revoked == [parentID, other])
    #expect(throws: ClientFailure(.identityBlacklisted)) { try banned.requireAllowed(childID) }
    #expect(throws: ClientFailure(.identityBlacklisted)) { try banned.requireAllowed(MLSClient.randomID()) }
}

#if os(iOS) || !SWIFT_PACKAGE
import LocalAuthentication
import Security

extension NativeIdentityChecks {
// A simulator may return protected attributes without an authenticated
// context. Also run this on signed Macs, where such queries can fail -25308.
#if os(macOS)
@Test(.enabled(if: SecTaskCreateFromSelf(nil).flatMap {
    SecTaskCopyValueForEntitlement($0, "keychain-access-groups" as CFString, nil)
} != nil, "Requires a development-signed test host"))
#else
@Test
#endif
func pendingSelectionDoesNotRequireAnUnlockedKeychainItem() throws {
    let sid = try MLSClient.randomID()
    let invite = "chirp://connect?v=6&origin=https://" + String(sid.hexString.prefix(16)) + ".test&sid=" + sid.base64URL + "&root="
    let site = try ServerConnection(invite: invite + Data(repeating: 3, count: 48).base64URL)
    let other = try ServerConnection(invite: invite + Data(repeating: 4, count: 48).base64URL)
    let core = try MLSClient(sid: site.sid, origin: site.origin)
    var first = try v6Device(core)
    first.application = .init(id: try MLSClient.randomID().hexString, name: "Robin")
    let second = try v6Device(core)
    let scope = DeviceIdentityStore.accountScope(site)
    let blocked = LAContext()
    blocked.interactionNotAllowed = true
    defer {
        for name in ["accounts/" + scope,
                     "pending/" + scope + "/" + first.bundle.account.hexString,
                     "keys/" + scope + "/" + second.bundle.account.hexString] {
            let query: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
                                        kSecAttrService as String: "cn.youzifeile.chirp.identity.v6",
                                        kSecAttrAccount as String: name, kSecAttrSynchronizable as String: false,
                                        kSecUseDataProtectionKeychain as String: true,
                                        kSecUseAuthenticationContext as String: blocked]
            #expect([errSecSuccess, errSecItemNotFound].contains(SecItemDelete(query as CFDictionary)))
        }
        blocked.invalidate()
    }

    #expect(try DeviceIdentityStore.accountIndex(site).choices.isEmpty)
    try DeviceIdentityStore.stage(first, site: site, context: blocked)
    try DeviceIdentityStore.save(second, site: site, context: blocked)
    #expect(try DeviceIdentityStore.accountIndex(other).choices.isEmpty)
    #expect(try DeviceIdentityStore.selected(other) == nil)
    let choices = try DeviceIdentityStore.accountIndex(site).choices
    #expect(choices.count == 2)
    #expect(choices.contains(.init(id: first.bundle.account, hasPendingIdentity: true)))
    #expect(choices.contains(.init(id: second.bundle.account, hasPendingIdentity: false)))
    try DeviceIdentityStore.select(first.bundle.account, site: site)
    #expect(try DeviceIdentityStore.selected(site) == first.bundle.account)
    #if os(macOS)
    #expect(throws: ClientFailure(.localUnlockFailed)) {
        try DeviceIdentityStore.pending(site, account: first.bundle.account, context: blocked)
    }
    #endif
}
}
#endif

#if os(iOS)
extension NativeIdentityChecks {
@Test func clearRemovesEveryAccountOnlyInTheSelectedKeychainService() throws {
    // Use disposable services even when this suite runs on a physical device.
    let service = "test.chirp.\(UUID().uuidString)"
    let other = service + ".other"
    func query(_ service: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
         kSecUseDataProtectionKeychain as String: true, kSecAttrSynchronizable as String: false]
    }
    defer {
        SecItemDelete(query(service) as CFDictionary)
        SecItemDelete(query(other) as CFDictionary)
    }
    for (scope, name) in [(service, "keys/first/a"), (service, "pending/second/b"),
                          (service, "server/first"), (service, "orphan"), (other, "keys/first/a")] {
        var item = query(scope)
        item[kSecAttrAccount as String] = name
        item[kSecValueData as String] = Data([0xff])
        if name.hasPrefix("pending/") {
            item[kSecAttrAccessControl as String] = try #require(SecAccessControlCreateWithFlags(
                nil, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly, .userPresence, nil))
        }
        try #require(SecItemAdd(item as CFDictionary, nil) == errSecSuccess)
    }
    try DeviceIdentityStore.clearAll(in: service)
    try DeviceIdentityStore.clearAll(in: service)
    #expect(SecItemCopyMatching(query(service) as CFDictionary, nil) == errSecItemNotFound)
    #expect(SecItemCopyMatching(query(other) as CFDictionary, nil) == errSecSuccess)
}

@Test func permanentAuthorizationKeychain() throws {
    // On a second simulator launch, re-open the previous run's public test IDs.
    let fixture = "test.permanentAuthorization"
    if let data = UserDefaults.standard.data(forKey: fixture) {
        let ids = try CBOR.decode(data).items
        guard ids.count == 4 else { throw MLSError.invalid }
        let previous = try ServerConnection(invite: ids[0].string)
        let history = try DeviceIdentityStore.history(previous, ids[1].blob)
        #expect(try DeviceIdentityStore.generation(previous) == 2)
        #expect(history.revision == 9)
        #expect(try history.revoked == [ids[2].blob])
        #expect(try DeviceIdentityStore.history(previous, ids[3].blob).banned)
        print("Checked permanent authorization from the previous launch")
    }
    let sid = try MLSClient.randomID(), account = try MLSClient.randomID(), device = try MLSClient.randomID()
    let other = try MLSClient.randomID(), sibling = try MLSClient.randomID()
    let invite = "chirp://connect?v=6&origin=https://" + String(sid.hexString.prefix(16)) + ".test&sid=" + sid.base64URL
        + "&root=" + Data(repeating: 4, count: 48).base64URL
    let site = try ServerConnection(invite: invite)
    try DeviceIdentityStore.recordStatus(site, account: account, device: device, generation: 1,
                                         revision: 7, banned: false, revoked: false)
    #expect(try DeviceIdentityStore.history(site, account).revision == 7)
    try DeviceIdentityStore.recordStatus(site, account: account, device: device, generation: 1,
                                         revision: 8, banned: false, revoked: true)
    try DeviceIdentityStore.remember(site, generation: 2)
    try DeviceIdentityStore.recordStatus(site, account: account, device: sibling, generation: 2,
                                         revision: 9, banned: false, revoked: false)
    let reconnected = try ServerConnection(invite: invite)
    let history = try DeviceIdentityStore.history(reconnected, account)
    #expect(history.revision == 9 && history.revoked == [device])
    try history.requireAllowed(sibling)
    #expect(throws: ClientFailure(.identityBlacklisted)) { try history.requireAllowed(device) }
    try DeviceIdentityStore.history(site, other).requireAllowed(device)
    try DeviceIdentityStore.recordStatus(site, account: other, device: nil, generation: 2,
                                         revision: nil, banned: true, revoked: false)
    #expect(try DeviceIdentityStore.history(site, other).banned)
    // Two responses for different devices can finish in either order. The
    // late denial still matters, but its revision cannot authorize anything.
    let concurrent = try MLSClient.randomID()
    try DeviceIdentityStore.recordStatus(site, account: concurrent, device: sibling, generation: 2,
                                         revision: 5, banned: false, revoked: false)
    #expect(throws: ClientFailure(.authorizationStale)) {
        try DeviceIdentityStore.recordStatus(site, account: concurrent, device: device, generation: 2,
                                             revision: 4, banned: false, revoked: true)
    }
    let merged = try DeviceIdentityStore.history(site, concurrent)
    #expect(merged.revision == 5 && merged.denies(device) && !merged.denies(sibling))
    try checkCachedAuthorization(site)
    UserDefaults.standard.set(CBOR.array([.text(invite), .bytes(account), .bytes(device), .bytes(other)]).data,
                              forKey: fixture)
}

private func checkCachedAuthorization(_ site: ServerConnection) throws {
    let core = try MLSClient(sid: site.sid, origin: site.origin)
    let local = try v6Device(core).bundle, account = try core.newAccount()
    let a = try account.issueDevice().bundle, b = try account.issueDevice().bundle
    let own = try TrustedDevice(local, core.verify(local))
    let first = try TrustedDevice(a, core.verify(a)), second = try TrustedDevice(b, core.verify(b))
    let friends = FriendList(version: 1, devices: [try first.named("First"), try second.named("Second")])
    var live = AuthorizationRefresh(sid: core.sid, origin: core.origin, expires: 60, own: own, allowed: [
        own.id: (own, local), first.id: (first, a), second.id: (second, b)
    ])
    var pending = live
    try DeviceIdentityStore.recordStatus(site, account: first.account, device: first.id, generation: 2,
                                         revision: nil, banned: false, revoked: true)
    try live.enforceHistory(site)
    #expect(live.verified(in: friends).mapValues(\.bundle) == [second.id: b])
    try DeviceIdentityStore.recordStatus(site, account: second.account, device: second.id, generation: 2,
                                         revision: 4, banned: true, revoked: false)
    try pending.enforceHistory(site)
    #expect(pending.verified(in: friends).isEmpty)
    try DeviceIdentityStore.recordStatus(site, account: own.account, device: own.id, generation: 2,
                                         revision: 2, banned: false, revoked: true)
    #expect(throws: ClientFailure(.identityBlacklisted)) { try pending.enforceHistory(site) }
}

@Test(.timeLimit(.minutes(1))) func systemUnlockAndDeviceOnlyKeychain() async throws {
    // This test runs in an isolated simulator with Face ID enrolled, or on an
    // unlocked test device with its owner's presence. No fallback vault.
    let id = try MLSClient.randomID()
    let origin = "https://" + id.hexString.prefix(16) + ".test:443"
    let site = try ServerConnection(invite: "chirp://connect?v=6&origin=" + origin + "&sid=" + id.base64URL +
                                    "&root=" + Data(repeating: 6, count: 48).base64URL)
    let n = try MLSClient(sid: site.sid, origin: site.origin)
    let local = try v6Device(n)
    try DeviceIdentityStore.remember(site, generation: 3)
    let replaced = try ServerConnection(invite: "chirp://connect?v=6&origin=" + origin + "&sid=" + id.base64URL +
                                         "&root=" + Data(repeating: 1, count: 48).base64URL)
    #expect(throws: ClientFailure(.serverConfigurationChanged)) { try DeviceIdentityStore.generation(replaced) }
    #expect(throws: ClientFailure.self) { try DeviceIdentityStore.remember(site, generation: 2) }
    let auth = try await DeviceIdentityStore.authorize()
    try DeviceIdentityStore.save(local, site: site, context: auth)
    // Even with the same instance ID, a different origin and pin have no access.
    let secondOrigin = origin.replacingOccurrences(of: ".test", with: ".other.test")
    let second = try ServerConnection(invite: "chirp://connect?v=6&origin=" + secondOrigin + "&sid=" + id.base64URL +
                                      "&root=" + Data(repeating: 8, count: 48).base64URL)
    try DeviceIdentityStore.remember(second, generation: 1)
    #expect(try DeviceIdentityStore.accountIndex(second).choices.isEmpty)
    #expect(throws: ClientFailure(.deviceIdentityRequired)) { try DeviceIdentityStore.select(local.bundle.account, site: second) }
    #expect(try DeviceIdentityStore.accountIndex(site).choices == [.init(id: local.bundle.account, hasPendingIdentity: false)])
    let replacementKeys = try n.newDevice()
    let leaf = try n.issueChild(parent: local.bundle, keys: local.keys, device: MLSClient.randomID(), publicKeys: n.publicKeys(replacementKeys))
    let candidate = try LocalDevice(bundle: leaf, keys: replacementKeys, syncKey: local.syncKey)
    try DeviceIdentityStore.stage(candidate, site: site, context: auth)
    #expect(try DeviceIdentityStore.accountIndex(site).choices == [.init(id: local.bundle.account, hasPendingIdentity: true)])
    #expect(try DeviceIdentityStore.load(site, account: local.bundle.account, context: auth).bundle == local.bundle)
    #expect(try DeviceIdentityStore.pending(site, account: local.bundle.account, context: auth)?.bundle == leaf)
    try DeviceIdentityStore.finishPending(site, device: candidate, context: auth)
    #expect(try DeviceIdentityStore.pending(site, account: local.bundle.account, context: auth) == nil)
    #expect(try DeviceIdentityStore.selected(site) == local.bundle.account)
    let alternate = try v6Device(n)
    try DeviceIdentityStore.stage(alternate, site: site, context: auth)
    #expect(try DeviceIdentityStore.selected(site) == alternate.bundle.account)
    let otherDevice = try v6Device(MLSClient(sid: id, origin: secondOrigin))
    try DeviceIdentityStore.save(otherDevice, site: second, context: auth)
    auth.invalidate()
    let choices = try DeviceIdentityStore.accountIndex(site).choices
    #expect(choices.count == 2 && choices.contains(.init(id: alternate.bundle.account, hasPendingIdentity: true)))
    try DeviceIdentityStore.select(local.bundle.account, site: site)
    #expect(try DeviceIdentityStore.accountIndex(second).choices == [.init(id: otherDevice.bundle.account, hasPendingIdentity: false)])
    #expect(try DeviceIdentityStore.selected(second) == otherDevice.bundle.account)
    let fresh = try await DeviceIdentityStore.authorize()
    defer { fresh.invalidate() }
    #expect(try DeviceIdentityStore.selected(site) == local.bundle.account)
    try DeviceIdentityStore.finishPending(site, device: alternate, context: fresh)
    #expect(try DeviceIdentityStore.selected(site) == local.bundle.account)
    try DeviceIdentityStore.stage(alternate, site: site, context: fresh)
    try DeviceIdentityStore.finishPending(site, device: alternate, context: fresh)
    #expect(try DeviceIdentityStore.selected(site) == nil)
    #expect(try DeviceIdentityStore.accountIndex(site).choices == [.init(id: local.bundle.account, hasPendingIdentity: false)])
    let loaded = try DeviceIdentityStore.load(site, account: local.bundle.account, context: fresh)
    #expect(loaded.keys.raw == local.keys.raw && loaded.syncKey == local.syncKey)
    let item: [String: Any] = [
        kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "cn.youzifeile.chirp.identity.v6",
        kSecAttrAccount as String: "keys/" + DeviceIdentityStore.accountScope(site) + "/" + local.bundle.account.hexString,
        kSecAttrSynchronizable as String: false, kSecUseAuthenticationContext as String: fresh,
        kSecUseDataProtectionKeychain as String: true, kSecReturnAttributes as String: true]
    var output: CFTypeRef?
    try #require(SecItemCopyMatching(item as CFDictionary, &output) == errSecSuccess)
    let attrs = try #require(output as? [String: Any])
    #expect(attrs[kSecAttrAccessible as String] as? String == kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
    #expect(attrs[kSecAttrAccessControl as String] != nil)
    #expect(attrs[kSecAttrSynchronizable as String] as? Bool != true)
}
}
#endif
