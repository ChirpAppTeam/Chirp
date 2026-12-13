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

extension APIClient {
    func collectChild(claim: Data, keys: DeviceKeys, id: Data, issuer: DeviceBundle, proof: Data) async throws -> LocalDevice {
        guard proof.count == 80, try proof.prefix(48) == native.verify(issuer).fingerprint, claim.count == 32 else { throw MLSError.rejected }
        let p = try await post("/pair/pickup", ["claim": .bytes(claim)])
        let bundle = try DeviceBundle(account: p.field("account").blob, root: p.field("root").blob, chain: p.field("chain").items.map { try $0.blob })
        let child = try native.verify(bundle)
        guard bundle.root == issuer.root, bundle.account == issuer.account, bundle.chain.dropLast().elementsEqual(issuer.chain),
              child.id == id, try native.publicKeys(keys) == [child.signing, child.login, child.peer] else { throw MLSError.rejected }
        let box = try p.field("box").blob
        guard box.count == 60 else { throw MLSError.invalid }
        let sync = try AES.GCM.open(AES.GCM.SealedBox(combined: box), using: SymmetricKey(data: proof.suffix(32)), authenticating: id)
        return try LocalDevice(bundle: bundle, keys: keys, syncKey: sync)
    }
}
