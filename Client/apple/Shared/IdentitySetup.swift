import ChirpMLS
import Foundation

extension LocalDevice {
    // A pairing candidate has no signed bundle yet. Decide before the issuer
    // is released to sign, and before an application can overwrite its keys.
    func replacementRequired(by incoming: LocalDevice?, approved: Data?, core: MLSClient) throws -> Data? {
        if let incoming, incoming.bundle == bundle, incoming.pendingRequest == pendingRequest,
           incoming.activating == activating { return nil }
        guard !activating else { throw ClientFailure(.activationRequired) }
        let fingerprint = try core.verify(bundle).fingerprint
        return approved == fingerprint ? nil : fingerprint
    }
}

struct Enrollment {
    struct Receipt: Equatable {
        enum State: String { case pending, approved, rejected }
        let id: String
        let fingerprint: String
        let state: State
        var approved: Bool { state == .approved }
        var rejected: Bool { state == .rejected }

        func matches(_ identity: LoginIdentity) -> Bool {
            identity.pending && id == identity.request && fingerprint == identity.pin.fingerprint.hexString
        }
    }

    /// Only the public result for the current application lives in memory.
    /// An account can have one pending device per server. Replacing that
    /// device or request must not carry approval over to its successor.
    struct Receipts {
        private struct Key: Hashable {
            let scope: String
            let account: Data

            init(_ site: ServerConnection, _ identity: LoginIdentity) {
                scope = DeviceIdentityStore.accountScope(site)
                account = identity.pin.account
            }
        }
        private var checked = [Key: (LoginIdentity, Receipt)]()

        subscript(_ site: ServerConnection, _ identity: LoginIdentity) -> Receipt? {
            guard let (original, result) = checked[Key(site, identity)], original == identity else { return nil }
            return result
        }

        mutating func update(_ result: Receipt?, for identity: LoginIdentity, on site: ServerConnection) throws {
            let key = Key(site, identity)
            if let result {
                guard result.matches(identity) else { throw ClientFailure(.identityChanged) }
                checked[key] = (identity, result)
            } else if checked[key]?.0 == identity {
                checked[key] = nil
            }
        }
    }

    struct Removal: Identifiable, Equatable {
        let target: LoginTarget
        let registration: Receipt.State?
        var id: PeerPin { target.id }

        /// A missing or refused application can be deleted after review.
        /// If it became pending, the user must first see the activation warning.
        func permits(_ latest: Receipt?) -> Bool {
            guard target.identity.pending, registration != .approved else { return false }
            guard target.identity.registering else { return latest == nil && registration == nil }
            guard let latest else { return true }
            guard latest.matches(target.identity), !latest.approved else { return false }
            return latest.rejected || registration == .pending
        }
    }

    private(set) var device: LocalDevice
    var name: String? { device.application?.name }
    let backup: Data?
    private(set) var saved: RecoveryFile.Saved?
    func reminder(at now: ContinuousClock.Instant = .now) -> Int { saved?.reminder(at: now) ?? 0 }
    private enum Stage { case needsBackup, ready, unsent, correctingNickname, awaitingReceipt }
    private var stage: Stage
    var checked: Bool { stage != .needsBackup }
    var staged: Bool { stage == .unsent || stage == .correctingNickname || stage == .awaitingReceipt }
    var needsNicknameCorrection: Bool { stage == .correctingNickname }
    var awaitingReceipt: Bool { stage == .awaitingReceipt }

    private init(_ device: LocalDevice, backup: Data? = nil, stage: Stage) {
        self.device = device; self.backup = backup; self.stage = stage
    }

    // A missing request can be resubmitted with the original form intact.
    init(resumingUnsent device: LocalDevice) throws {
        guard device.application != nil else { throw ClientFailure(.loginIncomplete) }
        self.init(device, stage: .unsent)
    }
    // Only an explicit form rejection can send a registration back to the
    // name step. The verified backup, request ID and device stay the same.
    mutating func handleFormRejection(_ failure: ClientFailure) {
        guard awaitingReceipt, name != nil, failure.httpStatus == 400,
              failure.code == ClientErrorCode.reservedNickname.rawValue || failure.code == ClientErrorCode.invalid.rawValue else { return }
        stage = .correctingNickname
    }
    mutating func correctNickname(_ input: String) throws {
        guard needsNicknameCorrection, let name else { throw ClientFailure(.loginIncomplete) }
        guard let value = NicknameInput.value(input), value != name else { throw ClientFailure(.invalid) }
        device.application?.name = value
        stage = .unsent
    }
    func prepared(at now: ContinuousClock.Instant = .now) throws -> Self {
        guard checked, reminder(at: now) == 0, !needsNicknameCorrection, device.application != nil else { throw ClientFailure(.loginIncomplete) }
        if awaitingReceipt { return self }
        var copy = self
        if let name {
            guard let value = NicknameInput.value(name) else { throw ClientFailure(.invalid) }
            copy.device.application?.name = value
        }
        copy.stage = .awaitingReceipt
        return copy
    }

    @concurrent static func register(_ core: MLSClient, name: String, password: Data) async throws -> Self {
        let secret = try core.newAccount()
        return try Self(makeDevice(secret, name: name), backup: secret.backup(password: password), stage: .needsBackup)
    }
    mutating func completeBackup(_ names: RecoveryFile.Saved) {
        precondition(checked && !staged && name != nil)
        saved = names
    }
    @concurrent static func recover(_ core: MLSClient, file: Data, password: Data) async throws -> Self {
        let secret = try await RecoveryFile.unlock(core, file, password)
        return try Self(makeDevice(secret, name: nil), stage: .ready)
    }
    private static func makeDevice(_ secret: AccountMaterial, name: String?) throws -> LocalDevice {
        let device = try secret.issueDevice()
        return try LocalDevice(bundle: device.bundle, keys: device.keys, syncKey: secret.syncKey,
                               application: .init(id: MLSClient.randomID().hexString, name: name))
    }
    mutating func readBack(_ core: MLSClient, file: Data, password: Data) async throws {
        guard !staged else { throw ClientFailure(.loginIncomplete) }
        stage = .needsBackup
        guard file == backup else { throw ClientFailure(.identityChanged) }
        let secret = try await RecoveryFile.unlock(core, file, password)
        guard secret.account == device.bundle.account, secret.root == device.bundle.root, secret.syncKey == device.syncKey
        else { throw MLSError.rejected }
        stage = .ready
    }
    @MainActor func submit(_ api: APIClient) async throws -> Receipt {
        guard awaitingReceipt, let request = device.application, let leaf = device.bundle.chain.last else {
            throw ClientFailure(.loginIncomplete)
        }
        var body: [String: CBOR] = ["request": .text(request.id), "account": .bytes(device.bundle.account),
                                    "root": .bytes(device.bundle.root), "cert": .bytes(leaf)]
        if let name = request.name { body["name"] = .text(name) }
        let receipt = try await api.post(device.activating ? "/register" : "/recover", body)
        return try api.checkReceipt(receipt, for: device)
    }
}
