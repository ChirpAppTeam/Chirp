import ChirpMLS
import Foundation

/// Public, device-only information for the account picker. A choice has to
/// match the unlocked certificate and request again before it can be used.
struct LoginIdentity: Equatable, Sendable {
    let pin: PeerPin
    let pending: Bool
    let request: String?
    private(set) var name: String?

    var registering: Bool { request != nil && name != nil }
    var pairing: Bool { pending && request == nil }

    init(_ local: LocalDevice, core: MLSClient, pending: Bool) throws {
        pin = try PeerPin(local, core: core)
        self.pending = pending
        request = pending ? local.pendingRequest : nil
        name = pending ? local.application?.name : nil
        try validate()
    }

    init(_ value: CBOR, pending: Bool) throws {
        let fields = try value.items
        guard fields.count == 5 else { throw MLSError.invalid }
        pin = try PeerPin(account: fields[0].blob, device: fields[1].blob, fingerprint: fields[2].blob)
        self.pending = pending
        request = try fields[3] == .null ? nil : fields[3].string
        name = try fields[4] == .null ? nil : fields[4].string
        try validate()
    }

    var cbor: CBOR {
        .array([.bytes(pin.account), .bytes(pin.device), .bytes(pin.fingerprint),
                request.map(CBOR.text) ?? .null, name.map(CBOR.text) ?? .null])
    }

    private func validate() throws {
        if let request {
            guard pending else { throw MLSError.invalid }
            _ = try Data(hex: request, count: 32)
        }
        if let name {
            guard !pairing, NicknameInput.value(name) == name else { throw MLSError.invalid }
        }
    }

    func requireMatch(_ local: LocalDevice, core: MLSClient) throws {
        guard try PeerPin(local, core: core) == pin, local.pendingRequest == request,
              !pending || local.application?.name == name else { throw ClientFailure(.identityChanged) }
    }

    mutating func update(_ login: SavedSignIn) throws {
        guard !pending, login.pin == pin, NicknameInput.value(login.name) == login.name
        else { throw ClientFailure(.identityChanged) }
        name = login.name
    }
}

struct LoginTarget: Equatable, Identifiable {
    let site: ServerConnection
    let identity: LoginIdentity
    let replacing: LoginIdentity?

    var id: PeerPin { identity.pin }

    init(site: ServerConnection, identity: LoginIdentity, active: LoginIdentity?) {
        self.site = site
        self.identity = identity
        replacing = identity.pending && active?.pin != identity.pin ? active : nil
    }

    /// The active and pending slots can coexist for the same account.
    /// A late approval never changes which button the user pressed.
    func requireCurrent(site: ServerConnection, index: DeviceIdentityStore.AccountIndex, paired: PairingAttempt?) throws {
        guard site == self.site, let account = index.account(id.account),
              self == account.target(site: site, pending: identity.pending) else { throw ClientFailure(.identityChanged) }
        if let paired {
            guard paired.account == id.account, paired.device == id.device, identity.request == nil
            else { throw ClientFailure(.identityChanged) }
        } else if index.selected != id.account {
            throw ClientFailure(.identityChanged)
        }
    }
}
