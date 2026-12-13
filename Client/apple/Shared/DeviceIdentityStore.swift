import ChirpMLS
import CryptoKit
import Foundation
import LocalAuthentication
import Security

struct LocalDevice: Sendable {
    let bundle: DeviceBundle
    let keys: DeviceKeys
    let syncKey: Data
    struct Application: Sendable {
        let id: String
        var name: String? // Only a registration supplies a nickname.
    }
    var application: Application?
    var pendingRequest: String? { application?.id }
    var activating: Bool { application?.name != nil }

    var cbor: CBOR {
        var fields: [CBOR] = [bundle.cbor, .bytes(keys.raw), .bytes(syncKey),
                              pendingRequest.map(CBOR.text) ?? .null, .bool(activating)]
        if let name = application?.name { fields.append(.text(name)) }
        return .array(fields)
    }
    init(bundle: DeviceBundle, keys: DeviceKeys, syncKey: Data, application: Application? = nil) throws {
        guard syncKey.count == 32 else { throw MLSError.invalid }
        self.bundle = bundle; self.keys = keys; self.syncKey = syncKey
        self.application = application
    }
    init(_ bytes: Data, core: MLSClient, account: Data) throws {
        let v = try CBOR.decode(bytes).items
        guard v.count == 5 || v.count == 6, try v[4].flag == (v.count == 6) else { throw MLSError.invalid }
        let name = try v.count == 6 ? v[5].string : nil
        let application: Application?
        if v[3] == .null {
            guard name == nil else { throw MLSError.invalid }
            application = nil
        } else {
            let id = try v[3].string
            _ = try Data(hex: id, count: 32)
            application = Application(id: id, name: name)
        }
        try self.init(bundle: DeviceBundle(v[0]), keys: DeviceKeys(raw: v[1].blob), syncKey: v[2].blob, application: application)
        let cert = try core.verify(bundle)
        guard account == bundle.account, try core.publicKeys(keys) == [cert.signing, cert.login, cert.peer] else { throw MLSError.rejected }
    }
}

/// One atomic Keychain value per site and account. Only explicit permanent
/// denials enter this record. A parent certificate remains usable as history.
struct AuthorizationHistory: Equatable {
    private(set) var revision: UInt64
    private(set) var banned = false
    private(set) var revoked = Set<Data>()

    init(revision: UInt64) { self.revision = revision }
    init(_ data: Data) throws {
        let fields = try CBOR.decode(data).items
        guard fields.count == 3 else { throw MLSError.invalid }
        revision = try fields[0].number
        banned = try fields[1].flag
        for item in try fields[2].items {
            let id = try item.blob
            guard id.count == 32, revoked.insert(id).inserted else { throw MLSError.invalid }
        }
    }
    var data: Data {
        let ids = revoked.sorted { $0.lexicographicallyPrecedes($1) }
        return CBOR.array([.uint(revision), .bool(banned), .array(ids.map(CBOR.bytes))]).data
    }
    func denies(_ device: Data) -> Bool { banned || revoked.contains(device) }
    func requireAllowed(_ device: Data) throws {
        guard !denies(device) else { throw ClientFailure(.identityBlacklisted) }
    }
    mutating func record(device: Data?, banned: Bool, revoked: Bool, revision next: UInt64?) throws {
        if let device {
            guard device.count == 32 else { throw MLSError.invalid }
            if revoked { self.revoked.insert(device) }
            else if !banned { try requireAllowed(device) }
        } else {
            guard banned && !revoked else { throw MLSError.invalid }
        }
        self.banned = self.banned || banned
        if let next { revision = max(revision, next) }
    }
}

struct PairingAttempt: Equatable {
    let account: Data
    let device: Data
}

/// Private items have a user-presence ACL. Public pins and authorization history
/// are also device-only and never synchronized. No room key is accepted here.
@MainActor enum DeviceIdentityStore {
    nonisolated private static let identityService = "cn.youzifeile.chirp.identity.v6"

    nonisolated private static func serviceQuery(_ service: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
         kSecUseDataProtectionKeychain as String: true, kSecAttrSynchronizable as String: false]
    }

    private static func query(_ account: String) -> [String: Any] {
        var q = serviceQuery(identityService)
        q[kSecAttrAccount as String] = account
        return q
    }

    // Match the entire local identity service, including orphaned or unreadable
    // entries. No account selection, decoded key material or server is required.
    nonisolated static func clearAll(in service: String = identityService) throws {
        try delete(serviceQuery(service))
    }

    static func authorize(_ context: LAContext = LAContext(), forRecovery: Bool = false) async throws -> LAContext {
        let locale = AppLanguage.load().locale
        let reason: LocalizedMessage = forRecovery ? "验证身份以重新登录 Chirp" : "验证身份以使用本机设备密钥"
        let policy: LAPolicy = forRecovery ? .deviceOwnerAuthenticationWithBiometrics : .deviceOwnerAuthentication
        if forRecovery { context.localizedFallbackTitle = LocalizedMessage("手动登录").localized(in: locale) }
        do {
            guard try await context.evaluatePolicy(policy, localizedReason: reason.localized(in: locale)) else { throw ClientFailure(.localUnlockFailed) }
        } catch {
            context.invalidate()
            throw ClientFailure(.localUnlockFailed)
        }
        return context
    }
    private static func read(_ name: String, _ context: LAContext? = nil) throws -> Data? {
        var q = query(name)
        q[kSecReturnData as String] = true
        if let context { q[kSecUseAuthenticationContext as String] = context }
        var result: CFTypeRef?
        let status = SecItemCopyMatching(q as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = result as? Data else { throw ClientFailure(.localUnlockFailed) }
        return data
    }
    private static func write(_ name: String, data: Data, context: LAContext? = nil) throws {
        var q = query(name)
        if let context { q[kSecUseAuthenticationContext as String] = context }
        let update = [kSecValueData as String: data] as CFDictionary
        let status = SecItemUpdate(q as CFDictionary, update)
        if status == errSecSuccess { return }
        guard status == errSecItemNotFound else { throw ClientFailure(.localUnlockFailed) }
        q[kSecValueData as String] = data
        if context != nil {
            guard let acl = SecAccessControlCreateWithFlags(nil, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly, .userPresence, nil)
            else { throw ClientFailure(.localUnlockFailed) }
            q[kSecAttrAccessControl as String] = acl
        } else { q[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly }
        guard SecItemAdd(q as CFDictionary, nil) == errSecSuccess else { throw ClientFailure(.localUnlockFailed) }
    }
    private static func remove(_ name: String, context: LAContext? = nil) throws {
        var q = query(name)
        if let context { q[kSecUseAuthenticationContext as String] = context }
        try delete(q)
    }
    nonisolated private static func delete(_ q: [String: Any]) throws {
        let status = SecItemDelete(q as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw ClientFailure(.localUnlockFailed) }
    }
    static func generation(_ site: ServerConnection) throws -> UInt64 {
        guard let data = try read("server/" + site.pinAuthority) else { return 0 }
        let a = try CBOR.decode(data).items
        guard a.count == 3, try a[0].blob == site.sid, try a[1].blob == site.pin else { throw ClientFailure(.serverConfigurationChanged) }
        return try a[2].number
    }
    static func remember(_ site: ServerConnection, generation g: UInt64) throws {
        let floor = try generation(site)
        guard g > 0, g >= floor else { throw ClientFailure(.serverConfigurationChanged) }
        if g > floor { try write("server/" + site.pinAuthority, data: CBOR.array([.bytes(site.sid), .bytes(site.pin), .uint(g)]).data) }
    }
    struct AccountChoice: Identifiable, Equatable {
        let id: Data
        let hasPendingIdentity: Bool
    }

    static func accountScope(_ site: ServerConnection) -> String {
        let scope = CBOR.array([.bytes(site.sid), .text(site.origin), .bytes(site.pin)])
        return Data(SHA384.hash(data: scope.data)).hexString
    }

    // Even enumerating attributes of a protected item can require user
    // presence. Keep the picker and selection in one public, device-only
    // record for this site. Neither authorizes access to the keys.
    struct AccountIndex {
        fileprivate(set) var selected: Data?
        fileprivate var saved = Set<Data>()
        fileprivate var pending = Set<Data>()

        var choices: [AccountChoice] {
            saved.union(pending).sorted { $0.lexicographicallyPrecedes($1) }.map {
                AccountChoice(id: $0, hasPendingIdentity: pending.contains($0))
            }
        }

        fileprivate func contains(_ id: Data) -> Bool { saved.contains(id) || pending.contains(id) }

        init(_ data: Data? = nil) throws {
            guard let data else { return }
            let fields = try CBOR.decode(data).items
            guard fields.count == 3 else { throw MLSError.invalid }
            func ids(_ field: CBOR) throws -> Set<Data> {
                var ids = Set<Data>()
                for value in try field.items {
                    let id = try value.blob
                    guard id.count == 32, ids.insert(id).inserted else { throw MLSError.invalid }
                }
                return ids
            }
            saved = try ids(fields[1])
            pending = try ids(fields[2])
            if fields[0] != .null {
                let id = try fields[0].blob
                guard contains(id) else { throw MLSError.invalid }
                selected = id
            }
        }

        var data: Data {
            func list(_ ids: Set<Data>) -> CBOR {
                .array(ids.sorted { $0.lexicographicallyPrecedes($1) }.map(CBOR.bytes))
            }
            return CBOR.array([selected.map(CBOR.bytes) ?? .null, list(saved), list(pending)]).data
        }
    }

    static func accountIndex(_ site: ServerConnection) throws -> AccountIndex {
        try AccountIndex(read("accounts/" + accountScope(site)))
    }

    static func select(_ account: Data, site: ServerConnection) throws {
        var index = try accountIndex(site)
        guard index.contains(account) else { throw ClientFailure(.deviceIdentityRequired) }
        index.selected = account
        try write("accounts/" + accountScope(site), data: index.data)
    }

    static func selected(_ site: ServerConnection) throws -> Data? {
        try accountIndex(site).selected
    }

    // Only public identifiers survive an interrupted exchange. Neither a
    // reminder nor a directory match authorizes login, pickup or revocation.
    static func pairingAttempt(_ site: ServerConnection) throws -> PairingAttempt? {
        guard let data = try read("pair-attempt/" + accountScope(site)) else { return nil }
        guard data.count == 64 else { throw MLSError.invalid }
        return PairingAttempt(account: data.prefix(32), device: Data(data.suffix(32)))
    }
    static func rememberAttempt(_ attempt: PairingAttempt?, site: ServerConnection) throws {
        let key = "pair-attempt/" + accountScope(site)
        guard let attempt else { return try remove(key) }
        guard attempt.account.count == 32, attempt.device.count == 32 else { throw MLSError.invalid }
        try write(key, data: attempt.account + attempt.device)
    }
    static func issuedFingerprints(_ site: ServerConnection, account: Data) throws -> [Data] {
        guard let data = try read("pair-review/" + accountScope(site) + "/" + account.hexString) else { return [] }
        return try CBOR.decode(data).items.map {
            let fp = try $0.blob
            guard fp.count == 48 else { throw MLSError.invalid }
            return fp
        }
    }
    static func reviewPairing(_ site: ServerConnection, account: Data, fingerprint: Data, keep: Bool) throws {
        guard account.count == 32, fingerprint.count == 48 else { throw MLSError.invalid }
        var list = try issuedFingerprints(site, account: account)
        list.removeAll { $0 == fingerprint }
        if keep { list.append(fingerprint) }
        let key = "pair-review/" + accountScope(site) + "/" + account.hexString
        if list.isEmpty { return try remove(key) }
        try write(key, data: CBOR.array(list.map(CBOR.bytes)).data)
    }
    static func load(_ site: ServerConnection, account: Data, context: LAContext) throws -> LocalDevice {
        guard let device = try saved(site, account: account, context: context) else {
            throw ClientFailure(.deviceIdentityRequired)
        }
        return device
    }
    static func saved(_ site: ServerConnection, account: Data, context: LAContext) throws -> LocalDevice? {
        guard let raw = try read("keys/" + accountScope(site) + "/" + account.hexString, context) else { return nil }
        return try LocalDevice(raw, core: MLSClient(sid: site.sid, origin: site.origin), account: account)
    }
    static func save(_ device: LocalDevice, site: ServerConnection, context: LAContext) throws {
        try store(device, site: site, pending: false, context: context)
    }
    // Keep an applicant or verified child separate from the usable device until
    // fresh login and the signed snapshot both succeed. Both records have the same ACL.
    static func stage(_ device: LocalDevice, site: ServerConnection, context: LAContext) throws {
        try store(device, site: site, pending: true, context: context)
    }
    private static func store(_ device: LocalDevice, site: ServerConnection, pending: Bool, context: LAContext) throws {
        let scope = accountScope(site), account = device.bundle.account
        var index = try accountIndex(site)
        let prefix = pending ? "pending/" : "keys/"
        try write(prefix + scope + "/" + account.hexString, data: device.cbor.data, context: context)
        if pending { index.pending.insert(account) } else { index.saved.insert(account) }
        index.selected = account
        try write("accounts/" + scope, data: index.data)
    }
    static func pending(_ site: ServerConnection, account: Data, context: LAContext) throws -> LocalDevice? {
        guard let data = try read("pending/" + accountScope(site) + "/" + account.hexString, context) else { return nil }
        return try LocalDevice(data, core: MLSClient(sid: site.sid, origin: site.origin), account: account)
    }
    static func finishPending(_ site: ServerConnection, device: LocalDevice, context: LAContext) throws {
        guard let p = try pending(site, account: device.bundle.account, context: context), p.bundle == device.bundle else { return }
        let scope = accountScope(site), account = device.bundle.account
        var index = try accountIndex(site)
        index.pending.remove(account)
        if index.selected == account && !index.saved.contains(account) { index.selected = nil }
        // Remove the selection before deleting a rejected account's last
        // identity so an interruption cannot cause an unintended unlock.
        try write("accounts/" + scope, data: index.data)
        try remove("pending/" + scope + "/" + account.hexString, context: context)
    }

    static func acceptFriends(_ response: CBOR, site: ServerConnection, local: LocalDevice) throws -> FriendList {
        let key = "sync/" + site.sid.hexString + "/" + local.bundle.account.hexString
        let previous = try read(key)
        let (list, record) = try FriendList.checked(response, for: local, previous: previous)
        if let record, record != previous { try write(key, data: record) }
        return list
    }

    private static func historyKey(_ site: ServerConnection, _ account: Data) -> String {
        let scope = CBOR.array([.bytes(site.sid), .text(site.origin), .bytes(site.pin), .bytes(account)])
        return "authorization/" + Data(SHA384.hash(data: scope.data)).hexString
    }
    static func history(_ site: ServerConnection, _ account: Data) throws -> AuthorizationHistory {
        if let data = try read(historyKey(site, account)) { return try AuthorizationHistory(data) }
        return AuthorizationHistory(revision: 0)
    }
    @discardableResult static func recordStatus(_ site: ServerConnection, account: Data, device: Data?, generation: UInt64,
                                              revision: UInt64?, banned: Bool, revoked: Bool) throws -> Bool {
        // Re-read both floors after network I/O. No suspension between read and write.
        try remember(site, generation: generation)
        let old = try history(site, account)
        var next = old
        try next.record(device: device, banned: banned, revoked: revoked, revision: revision)
        if next != old { try write(historyKey(site, account), data: next.data) }
        // Rust checked the request's original floor. A concurrent refresh may
        // have advanced it. Keep any verified denial, but reject the late snapshot.
        if let revision, revision < old.revision { throw ClientFailure(.authorizationStale) }
        return next.banned != old.banned || next.revoked != old.revoked
    }
}
