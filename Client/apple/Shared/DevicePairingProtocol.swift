import ChirpMLS
import CryptoKit
import Foundation

struct PairingCode {
    let session: Data
    let fingerprint: Data
    init(_ session: Data, candidate: Data) throws {
        guard session.count == 32 else { throw MLSError.invalid }
        self.session = session; fingerprint = Data(SHA384.hash(data: candidate))
    }
    func string(_ site: ServerConnection) -> String {
        var c = URLComponents()
        c.scheme = "chirp"; c.host = "pair"
        c.queryItems = [URLQueryItem(name: "sid", value: site.sid.base64URL), URLQueryItem(name: "origin", value: site.origin),
                        URLQueryItem(name: "session", value: session.base64URL), URLQueryItem(name: "hash", value: fingerprint.base64URL)]
        return c.string!
    }
    init(_ code: String, site: ServerConnection) throws {
        guard code.utf8.count <= 4096, let c = URLComponents(string: code), c.scheme == "chirp", c.host == "pair", c.path.isEmpty,
              c.fragment == nil, c.port == nil, c.user == nil, c.password == nil, let q = c.queryItems, q.count == 4,
              Set(q.map(\.name)) == ["sid","origin","session","hash"] else { throw MLSError.invalid }
        func get(_ key: String) throws -> String { guard let s = q.first(where: { $0.name == key })?.value else { throw MLSError.invalid }; return s }
        guard try get("sid") == site.sid.base64URL, try get("origin") == site.origin else { throw MLSError.rejected }
        session = try Data(base64URL: get("session"), count: 32)
        fingerprint = try Data(base64URL: get("hash"), count: 48)
    }
}

/// The two local identities at the time the new device releases its confirmation.
/// Selecting another account or updating a nickname doesn't change this approval.
struct PairingSlots: Equatable {
    let active: LoginIdentity?
    let pending: LoginIdentity?

    init(active: LoginIdentity? = nil, pending: LoginIdentity? = nil) {
        self.active = active
        self.pending = pending
    }

    func requireCurrent(_ current: Self) throws {
        guard active?.pin == current.active?.pin, pending == current.pending else {
            throw ClientFailure(.identityChanged)
        }
    }
}

/// Only produced after both confirmation tags and the server claim have arrived.
/// Store the candidate keys and the box key together in a user-presence item.
/// The public reminder alone cannot collect a certificate or sign in.
struct PairingPickup {
    let attempt: PairingAttempt
    let replacing: PairingSlots
    private let scope: String
    private let issuer: DeviceBundle
    private let claim: Data
    private let keys: DeviceKeys
    private let boxKey: Data

    init(site: ServerConnection, core: MLSClient, issuer: DeviceBundle, id: Data, keys: DeviceKeys,
         claim: Data, proof: Data, replacing: PairingSlots) throws {
        guard proof.count == 80, try proof.prefix(48) == core.verify(issuer).fingerprint else { throw MLSError.rejected }
        scope = DeviceIdentityStore.accountScope(site)
        attempt = PairingAttempt(account: issuer.account, device: id, awaitingPickup: true)
        self.issuer = issuer
        self.claim = claim
        self.keys = keys
        boxKey = Data(proof.suffix(32))
        self.replacing = replacing
        try validate()
    }

    var data: Data {
        CBOR.array([.uint(6), .text("pair-pickup"), .text(scope), issuer.cbor, .bytes(attempt.device),
                    .bytes(keys.raw), .bytes(claim), .bytes(boxKey),
                    replacing.active?.cbor ?? .null, replacing.pending?.cbor ?? .null]).data
    }

    init(_ data: Data, site: ServerConnection, attempt: PairingAttempt) throws {
        let row = try CBOR.decode(data).items
        guard row.count == 10, row[0] == .uint(6), row[1] == .text("pair-pickup") else { throw MLSError.invalid }
        scope = DeviceIdentityStore.accountScope(site)
        issuer = try DeviceBundle(row[3])
        guard row[2] == .text(scope), issuer.account == attempt.account, row[4] == .bytes(attempt.device)
        else { throw ClientFailure(.identityChanged) }
        self.attempt = PairingAttempt(account: issuer.account, device: attempt.device, awaitingPickup: true)
        keys = try DeviceKeys(raw: row[5].blob)
        claim = try row[6].blob
        boxKey = try row[7].blob
        replacing = try PairingSlots(active: row[8] == .null ? nil : LoginIdentity(row[8], pending: false),
                                     pending: row[9] == .null ? nil : LoginIdentity(row[9], pending: true))
        try validate()
        _ = try MLSClient(sid: site.sid, origin: site.origin).verify(issuer)
    }

    private func validate() throws {
        guard claim.count == 32, boxKey.count == 32, attempt.device.count == 32,
              !issuer.chain.isEmpty, issuer.chain.count < 8, replacing.pending?.registering != true else {
            throw MLSError.invalid
        }
        for slot in [replacing.active, replacing.pending].compactMap({ $0 }) {
            guard slot.pin.account == issuer.account, slot.pin.device != attempt.device
            else { throw ClientFailure(.identityChanged) }
        }
    }

    @MainActor func collect(_ api: APIClient) async throws -> LocalDevice {
        guard scope == DeviceIdentityStore.accountScope(api.site) else { throw ClientFailure(.identityChanged) }
        try api.networkClock.requireReady()
        do {
            let reply = try await api.post("/pair/pickup", ["claim": .bytes(claim)])
            return try open(reply, core: api.native)
        } catch let error as ClientFailure where error.httpStatus == 404 {
            throw ClientFailure(.pickupExpired, httpStatus: 404)
        }
    }

    func open(_ reply: CBOR, core: MLSClient) throws -> LocalDevice {
        let bundle = try DeviceBundle(account: reply.field("account").blob, root: reply.field("root").blob,
                                      chain: reply.field("chain").items.map { try $0.blob })
        let child = try core.verify(bundle)
        guard bundle.root == issuer.root, bundle.account == issuer.account,
              bundle.chain.count == issuer.chain.count + 1, bundle.chain.dropLast().elementsEqual(issuer.chain),
              child.id == attempt.device, try core.publicKeys(keys) == [child.signing, child.login, child.peer]
        else { throw ClientFailure(.identityChanged) }
        let box = try reply.field("box").blob
        guard box.count == 60 else { throw MLSError.invalid }
        let sync = try AES.GCM.open(AES.GCM.SealedBox(combined: box), using: SymmetricKey(data: boxKey),
                                    authenticating: attempt.device)
        return try LocalDevice(bundle: bundle, keys: keys, syncKey: sync)
    }
}
