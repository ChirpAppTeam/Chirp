import ChirpMLS
import CryptoKit
import Foundation
import LocalAuthentication
import Security

struct LocalDevice: Sendable {
    let bundle: DeviceBundle
    let keys: DeviceKeys
    let syncKey: Data
    struct Application: Sendable, Equatable {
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
    var awaitingPickup = false

    var reminder: Self { PairingAttempt(account: account, device: device) }
}

/// Private items have a user-presence ACL. Public pins and authorization history
/// are also device-only and never synchronized. No room key is accepted here.
@MainActor enum DeviceIdentityStore {
    nonisolated static let identityService = "cn.youzifeile.chirp.identity.room-security-v1"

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

    static func authorize(_ context: LAContext = LAContext(), forRecovery: Bool = false,
                          purpose: LocalizedMessage? = nil) async throws -> LAContext {
        let locale = AppLanguage.load().locale
        let reason: LocalizedMessage = purpose ?? (forRecovery ? "验证身份以重新登录 Chirp" : "验证身份以使用本机设备密钥")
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

    static func recentServers() throws -> RecentServers {
        try RecentServers(read("servers"))
    }

    static func rememberServer(_ server: RecentServers.Entry) throws {
        guard try generation(server.site) > 0 else { throw ClientFailure(.serverConfigurationChanged) }
        var history = try recentServers()
        guard history.entries.first != server else { return }
        history.remember(server)
        try write("servers", data: history.data)
    }

    struct AccountChoice: Identifiable, Equatable {
        let id: Data
        let saved: LoginIdentity?
        let pending: LoginIdentity?

        func target(site: ServerConnection, pending usePending: Bool) -> LoginTarget? {
            guard let slot = usePending ? pending : saved else { return nil }
            return LoginTarget(site: site, identity: slot, active: saved)
        }
    }

    nonisolated static func accountScope(_ site: ServerConnection) -> String {
        let scope = CBOR.array([.bytes(site.sid), .text(site.origin), .bytes(site.pin)])
        return Data(SHA384.hash(data: scope.data)).hexString
    }

    // Even enumerating attributes of a protected item can require user
    // presence. Keep the picker and selection in one public, device-only
    // record for this site. Neither authorizes access to the keys.
    struct AccountIndex {
        fileprivate(set) var selected: Data?
        fileprivate var saved = [Data: LoginIdentity]()
        fileprivate var pending = [Data: LoginIdentity]()

        var choices: [AccountChoice] {
            Set(saved.keys).union(pending.keys).sorted { $0.lexicographicallyPrecedes($1) }.compactMap(account)
        }

        func account(_ id: Data) -> AccountChoice? {
            guard saved[id] != nil || pending[id] != nil else { return nil }
            return AccountChoice(id: id, saved: saved[id], pending: pending[id])
        }

        #if os(macOS)
        mutating func removeDeleted(_ expected: PeerPin) throws {
            guard saved[expected.account]?.pin == expected else { throw ClientFailure(.identityChanged) }
            saved[expected.account] = nil
            pending[expected.account] = nil
            if selected == expected.account { selected = nil }
        }
        #endif

        init(_ data: Data? = nil) throws {
            guard let data else { return }
            let fields = try CBOR.decode(data).items
            guard fields.count == 3 else { throw MLSError.invalid }
            func identities(_ field: CBOR, pending: Bool) throws -> [Data: LoginIdentity] {
                var result = [Data: LoginIdentity]()
                for value in try field.items {
                    let row = try LoginIdentity(value, pending: pending)
                    guard result.updateValue(row, forKey: row.pin.account) == nil else { throw MLSError.invalid }
                }
                return result
            }
            saved = try identities(fields[1], pending: false)
            pending = try identities(fields[2], pending: true)
            if fields[0] != .null {
                let id = try fields[0].blob
                guard account(id) != nil else { throw MLSError.invalid }
                selected = id
            }
        }

        var data: Data {
            func list(_ entries: [Data: LoginIdentity]) -> CBOR {
                .array(entries.values.sorted { $0.pin.account.lexicographicallyPrecedes($1.pin.account) }.map(\.cbor))
            }
            return CBOR.array([selected.map(CBOR.bytes) ?? .null, list(saved), list(pending)]).data
        }
    }

    static func accountIndex(_ site: ServerConnection) throws -> AccountIndex {
        try AccountIndex(read("accounts/" + accountScope(site)))
    }

    #if os(macOS)
    /// Only after the server confirms deletion. Keep other accounts, server
    /// pins and authorization history for peers, even on the same site.
    static func removeDeletedAccount(_ own: TrustedDevice, site: ServerConnection, context: LAContext) throws {
        let scope = accountScope(site), suffix = scope + "/" + own.account.hexString
        var index = try accountIndex(site)
        try index.removeDeleted(PeerPin(own))
        try write("accounts/" + scope, data: index.data)
        try remove("keys/" + suffix, context: context)
        try remove("pending/" + suffix, context: context)
        if let data = try read("launch") {
            let saved = try SavedSignIn(data)
            if saved.scope == scope, saved.pin.account == own.account {
                try remove("launch")
                try remove("launch-session", context: context)
                try remove("launch-portrait")
            }
        }
        if let attempt = try pairingAttempt(site), attempt.account == own.account {
            try remove(pickupKey(attempt, site), context: context)
            try writeAttempt(nil, site: site)
        }
        try remove("pair-review/" + suffix)
        try remove("sync/" + suffix)
        try remove(removalKey(site, own))
        try remove(historyKey(site, own.account))
    }
    #endif

    static func select(_ account: Data, site: ServerConnection) throws {
        var index = try accountIndex(site)
        guard index.account(account) != nil else { throw ClientFailure(.deviceIdentityRequired) }
        index.selected = account
        try write("accounts/" + accountScope(site), data: index.data)
    }

    static func selected(_ site: ServerConnection) throws -> Data? {
        try accountIndex(site).selected
    }

    // A public reminder blocks automatic login and another pairing. Reading
    // this marker never requires presence and cannot authorize a pickup.
    static func pairingAttempt(_ site: ServerConnection) throws -> PairingAttempt? {
        guard let data = try read("pair-attempt/" + accountScope(site)) else { return nil }
        let row = try CBOR.decode(data).items
        guard row.count == 3, try row[0].blob.count == 32, try row[1].blob.count == 32 else { throw MLSError.invalid }
        return try PairingAttempt(account: row[0].blob, device: row[1].blob, awaitingPickup: row[2].flag)
    }

    private static func writeAttempt(_ attempt: PairingAttempt?, site: ServerConnection) throws {
        let key = "pair-attempt/" + accountScope(site)
        guard let attempt else { return try remove(key) }
        guard attempt.account.count == 32, attempt.device.count == 32 else { throw MLSError.invalid }
        try write(key, data: CBOR.array([.bytes(attempt.account), .bytes(attempt.device), .bool(attempt.awaitingPickup)]).data)
    }

    static func rememberAttempt(_ attempt: PairingAttempt, site: ServerConnection) throws {
        guard !attempt.awaitingPickup, try pairingAttempt(site) == nil else { throw ClientFailure(.pickupPending) }
        try writeAttempt(attempt, site: site)
    }

    private static func pickupKey(_ attempt: PairingAttempt, _ site: ServerConnection) -> String {
        "pair-pickup/" + accountScope(site) + "/" + attempt.device.hexString
    }

    static func hold(_ ticket: PairingPickup, site: ServerConnection, context: LAContext) throws {
        let attempt = ticket.attempt
        guard try pairingAttempt(site) == attempt.reminder else { throw ClientFailure(.identityChanged) }
        try write(pickupKey(attempt, site), data: ticket.data, context: context)
        try writeAttempt(attempt, site: site)
    }

    // If the process stopped between the two writes above, an explicit
    // review of the device also discovers the protected item.
    static func pickup(_ attempt: PairingAttempt, site: ServerConnection, context: LAContext) throws -> PairingPickup? {
        guard try pairingAttempt(site) == attempt else { throw ClientFailure(.identityChanged) }
        guard let data = try read(pickupKey(attempt, site), context) else { return nil }
        let ticket = try PairingPickup(data, site: site, attempt: attempt)
        if !attempt.awaitingPickup { try writeAttempt(ticket.attempt, site: site) }
        return ticket
    }

    static func finishPickup(_ attempt: PairingAttempt, site: ServerConnection, context: LAContext,
                             keepReminder: Bool) throws {
        guard try pairingAttempt(site) == attempt else { throw ClientFailure(.identityChanged) }
        try remove(pickupKey(attempt, site), context: context)
        try writeAttempt(keepReminder ? attempt.reminder : nil, site: site)
    }

    static func pairingSlots(_ attempt: PairingAttempt, site: ServerConnection, context: LAContext) throws -> PairingSlots {
        let core = try MLSClient(sid: site.sid, origin: site.origin)
        let current = try saved(site, account: attempt.account, context: context)
        let staged = try pending(site, account: attempt.account, context: context)
        let slots = try PairingSlots(active: current.map { try LoginIdentity($0, core: core, pending: false) },
                                     pending: staged.map { try LoginIdentity($0, core: core, pending: true) })
        let index = try accountIndex(site).account(attempt.account)
        try slots.requireCurrent(PairingSlots(active: index?.saved, pending: index?.pending))
        return slots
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
        let core = try MLSClient(sid: site.sid, origin: site.origin)
        let slot = try LoginIdentity(device, core: core, pending: pending)
        if pending { index.pending[account] = slot } else { index.saved[account] = slot }
        index.selected = account
        let encoded = index.data
        guard encoded.count <= CBOR.limit else { throw ClientFailure(.localUnlockFailed) }
        try write(prefix + scope + "/" + account.hexString, data: device.cbor.data, context: context)
        try write("accounts/" + scope, data: encoded)
    }
    static func pending(_ site: ServerConnection, account: Data, context: LAContext) throws -> LocalDevice? {
        guard let data = try read("pending/" + accountScope(site) + "/" + account.hexString, context) else { return nil }
        return try LocalDevice(data, core: MLSClient(sid: site.sid, origin: site.origin), account: account)
    }
    static func finishPending(_ site: ServerConnection, device: LocalDevice, context: LAContext) throws {
        let scope = accountScope(site), account = device.bundle.account
        var index = try accountIndex(site)
        guard let p = try pending(site, account: account, context: context),
              p.bundle == device.bundle, p.application == device.application,
              let slot = index.pending[account] else { throw ClientFailure(.identityChanged) }
        try slot.requireMatch(p, core: MLSClient(sid: site.sid, origin: site.origin))
        index.pending[account] = nil
        if index.selected == account && index.saved[account] == nil { index.selected = nil }
        // Remove the selection before deleting a rejected account's last
        // identity so an interruption cannot cause an unintended unlock.
        try write("accounts/" + scope, data: index.data)
        try remove("pending/" + scope + "/" + account.hexString, context: context)
    }

    static func acceptBook(_ response: CBOR, site: ServerConnection, own: TrustedDevice, key: Data) throws -> TrustBook {
        let name = "sync/" + accountScope(site) + "/" + own.account.hexString
        let previous = try read(name)
        let book = try TrustBook.open(response, site: site, own: own, key: key, previous: previous)
        if let record = book.record, record != previous { try write(name, data: record) }
        return book
    }

    private static func removalKey(_ site: ServerConnection, _ own: TrustedDevice) -> String {
        "removed/" + accountScope(site) + "/" + own.account.hexString + "/" + own.id.hexString
    }

    static func removals(_ site: ServerConnection, own: TrustedDevice) throws -> [Data: Data] {
        guard let data = try read(removalKey(site, own)) else { return [:] }
        var removed = [Data: Data]()
        for row in try CBOR.decode(data).items {
            let pair = try row.items
            guard pair.count == 2, case .bytes(let id) = pair[0], id.count == 32,
                  case .bytes(let hash) = pair[1], hash.count == 48, removed[id] == nil else { throw MLSError.invalid }
            removed[id] = hash
        }
        return removed
    }

    static func setRemoved(_ removed: Bool, peer: TrustedDevice, site: ServerConnection, own: TrustedDevice) throws -> [Data: Data] {
        var records = try removals(site, own: own)
        if let hash = records[peer.id], hash != peer.fingerprint { throw ClientFailure(.identityChanged) }
        records[peer.id] = removed ? peer.fingerprint : nil
        let encoded = CBOR.array(records.keys.sorted { $0.lexicographicallyPrecedes($1) }.map {
            .array([.bytes($0), .bytes(records[$0]!)])
        }).data
        guard encoded.count <= CBOR.limit else { throw ClientFailure(.trustStoreFull) }
        try write(removalKey(site, own), data: encoded)
        return records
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

/// A cold launch can only try the last promoted device. These public fields
/// are not credentials. The separate marker requires the same local unlock
/// as the device keys and is never part of the preview or preferences.
struct SavedSignIn: Equatable, Sendable {
    let scope: String
    let pin: PeerPin
    var name: String
    var enabled: Bool
    var portrait: SignInPortrait?

    @MainActor init(site: ServerConnection, own: TrustedDevice, name: String, enabled: Bool) {
        scope = DeviceIdentityStore.accountScope(site)
        pin = PeerPin(own)
        self.name = name
        self.enabled = enabled
    }

    init(_ bytes: Data) throws {
        let fields = try CBOR.decode(bytes).items
        guard fields.count == 7 else { throw MLSError.invalid }
        scope = try fields[0].string
        _ = try Data(hex: scope, count: 48)
        pin = try PeerPin(account: fields[1].blob, device: fields[2].blob, fingerprint: fields[3].blob)
        name = try fields[4].string
        guard NicknameInput.value(name) == name else { throw MLSError.invalid }
        enabled = try fields[5].flag
        if case let .bytes(revision) = fields[6] {
            portrait = SignInPortrait(revision: revision)
        } else if case let .array(pair) = fields[6], pair.count == 2,
                  case let .bytes(revision) = pair[0], case let .bytes(jpeg) = pair[1] {
            portrait = SignInPortrait(revision: revision, legacyJPEG: jpeg)
        }
    }

    mutating func refresh(_ profile: MemberChoice) {
        guard pin.account == profile.id else { return }
        if let value = NicknameInput.value(profile.name) { name = value }
        if portrait?.revision != profile.avatarRevision { portrait = nil }
    }

    var data: Data {
        let photo: CBOR = portrait.map { portrait in
            if let jpeg = portrait.legacyJPEG { return .array([.bytes(portrait.revision), .bytes(jpeg)]) }
            return .bytes(portrait.revision)
        } ?? .null
        return CBOR.array([.text(scope), .bytes(pin.account), .bytes(pin.device), .bytes(pin.fingerprint),
                           .text(name), .bool(enabled), photo]).data
    }

    // Changing the public nickname or the automatic prompt preference does
    // not change which exact device may attempt this conditional login.
    func protectedSession(_ marker: Data) throws -> Data {
        guard marker.count == 32 else { throw MLSError.invalid }
        return CBOR.array([.text(scope), .bytes(pin.account), .bytes(pin.device), .bytes(pin.fingerprint),
                           .bytes(marker)]).data
    }

    func marker(from session: Data) throws -> Data {
        let fields = try CBOR.decode(session).items
        guard fields.count == 5, try fields[0].string == scope, try fields[1].blob == pin.account,
              try fields[2].blob == pin.device, try fields[3].blob == pin.fingerprint,
              try fields[4].blob.count == 32 else { throw ClientFailure(.identityChanged) }
        return try fields[4].blob
    }

    @MainActor func matches(_ site: ServerConnection, index: DeviceIdentityStore.AccountIndex, pairing: Bool) -> Bool {
        guard !pairing, scope == DeviceIdentityStore.accountScope(site), index.selected == pin.account,
              index.saved[pin.account]?.pin == pin, index.pending[pin.account] == nil else { return false }
        return true
    }
}

extension DeviceIdentityStore {
    static func recentSignIn(for site: ServerConnection) throws -> SavedSignIn? {
        guard let bytes = try read("launch"), try generation(site) > 0 else { return nil }
        let saved = try SavedSignIn(bytes)
        guard saved.scope == accountScope(site),
              try accountIndex(site).account(saved.pin.account)?.saved?.pin == saved.pin else { return nil }
        return saved
    }

    static func lastSignIn(for site: ServerConnection) throws -> SavedSignIn? {
        guard let saved = try recentSignIn(for: site),
              try saved.matches(site, index: accountIndex(site), pairing: pairingAttempt(site) != nil),
              try !history(site, saved.pin.account).denies(saved.pin.device) else { return nil }
        return saved
    }

    static func loginMarker(_ saved: SavedSignIn, site: ServerConnection, context: LAContext) throws -> Data? {
        guard try lastSignIn(for: site) == saved else { throw ClientFailure(.identityChanged) }
        guard var protected = try read("launch-session", context) else { return nil }
        defer { protected.resetBytes(in: protected.indices) }
        return try saved.marker(from: protected)
    }

    static func rememberLogin(_ saved: SavedSignIn, marker: Data, context: LAContext) throws {
        var protected = try saved.protectedSession(marker)
        defer { protected.resetBytes(in: protected.indices) }
        try write("launch-session", data: protected, context: context)
        try rememberSignIn(saved)
    }

    static func discardLoginMarker() throws {
        let context = LAContext()
        defer { context.invalidate() }
        context.interactionNotAllowed = true
        try remove("launch-session", context: context)
    }

    // Keep the single normalized PNG in its own device-only item. Login
    // checks read only the small launch record, even if the image is missing.
    static func portraitPNG(for portrait: SignInPortrait) throws -> Data? {
        portrait.legacyJPEG == nil ? try read("launch-portrait") : nil
    }

    static func rememberSignIn(_ saved: SavedSignIn, portraitPNG: Data? = nil) throws {
        let key = "accounts/" + saved.scope
        var index = try AccountIndex(read(key))
        let account = saved.pin.account
        guard var slot = index.saved[account], slot.pin == saved.pin else { throw ClientFailure(.identityChanged) }
        if slot.name != saved.name {
            try slot.update(saved)
            index.saved[account] = slot
            let data = index.data
            guard data.count <= CBOR.limit else { throw ClientFailure(.localUnlockFailed) }
            try write(key, data: data)
        }
        if let portraitPNG { try write("launch-portrait", data: portraitPNG) }
        try write("launch", data: saved.data)
        if saved.portrait == nil { try? remove("launch-portrait") }
    }
}
