import ChirpMLSNative
import Foundation
import Security

public struct AccountMaterial: Sendable {
    private let core: MLSClient
    private let raw: Data
    private let rootSeed: Data
    public let root: Data
    public let syncKey: Data
    public let account: Data

    fileprivate init(_ raw: Data, core: MLSClient) throws {
        guard raw.count == 96 else { throw MLSError.invalid }
        self.core = core
        self.raw = raw
        rootSeed = raw.prefix(32)
        root = try core.rootPublic(rootSeed)
        // Persist independent copies so the native buffer can wipe the root seed after enrollment.
        syncKey = raw.subdata(in: 32..<64)
        account = raw.subdata(in: 64..<96)
    }

    public func issueDevice() throws -> (keys: DeviceKeys, bundle: DeviceBundle) {
        let keys = try core.newDevice()
        let parent = try DeviceBundle(account: account, root: root, chain: [])
        let bundle = try core.issue(parent: parent, issuer: rootSeed, device: MLSClient.randomID(), publicKeys: core.publicKeys(keys))
        return (keys, bundle)
    }

    public func backup(password: Data) throws -> Data {
        try core.call(CHIRP_BACKUP, [Data("chirpkey".utf8), password, raw])
    }
}

public struct DeviceBundle: Equatable, Sendable {
    public let account: Data
    public let root: Data
    public let chain: [Data]

    public init(account: Data, root: Data, chain: [Data]) throws {
        guard account.count == 32, root.count == 2592, chain.count <= 8,
              chain.allSatisfy({ !$0.isEmpty && $0.count <= 32 * 1024 }) else { throw MLSError.invalid }
        self.account = account
        self.root = root
        self.chain = chain
    }
    public init(_ value: CBOR) throws {
        let fields = try value.items
        guard fields.count == 3 else { throw MLSError.invalid }
        try self.init(account: fields[0].blob, root: fields[1].blob, chain: fields[2].items.map { try $0.blob })
    }
    public var cbor: CBOR { .array([.bytes(account), .bytes(root), .array(chain.map(CBOR.bytes))]) }
}

public struct DeviceKeys: Sendable {
    public let raw: Data
    public init(raw: Data) throws {
        guard raw.count == 160 else { throw MLSError.invalid }
        self.raw = raw
    }
    var signing: Data { raw.prefix(32) }
    var login: Data { raw.dropFirst(32).prefix(64) }
    var peer: Data { raw.suffix(64) }
}
public struct DeviceCertificate: Sendable {
    public let account: Data
    public let id: Data
    public let signing: Data
    public let login: Data
    public let peer: Data
    public let fingerprint: Data
}
public struct DeviceStatus: Sendable {
    public let generation: UInt64
    public let revision: UInt64
    public let expires: UInt64
    public let banned: Bool
    public let revoked: Bool
    public let bundle: DeviceBundle
}

extension MLSClient {
    public static func randomID() throws -> Data {
        var result = Data(count: 32)
        guard result.withUnsafeMutableBytes({ SecRandomCopyBytes(kSecRandomDefault, 32, $0.baseAddress!) }) == errSecSuccess
        else { throw MLSError.unavailable }
        return result
    }
    public func newAccount() throws -> AccountMaterial { try AccountMaterial(call(CHIRP_ACCOUNT_NEW), core: self) }
    public func newDevice() throws -> DeviceKeys { try DeviceKeys(raw: call(CHIRP_DEVICE_NEW)) }
    public func rootPublic(_ seed: Data) throws -> Data { try call(CHIRP_SIGN_PUBLIC, [seed]) }
    public func publicKeys(_ keys: DeviceKeys) throws -> [Data] {
        try [call(CHIRP_SIGN_PUBLIC, [keys.signing]), call(CHIRP_KEM_PUBLIC, [keys.login]), call(CHIRP_KEM_PUBLIC, [keys.peer])]
    }
    fileprivate func issue(parent: DeviceBundle, issuer: Data, device: Data, publicKeys: [Data]) throws -> DeviceBundle {
        guard publicKeys.count == 3 else { throw MLSError.invalid }
        let leaf = try call(CHIRP_ISSUE, [parent.cbor.data, issuer, device] + publicKeys)
        let bundle = try DeviceBundle(account: parent.account, root: parent.root, chain: parent.chain + [leaf])
        _ = try verify(bundle)
        return bundle
    }
    public func issueChild(parent: DeviceBundle, keys: DeviceKeys, device: Data, publicKeys: [Data]) throws -> DeviceBundle {
        try issue(parent: parent, issuer: keys.signing, device: device, publicKeys: publicKeys)
    }
    public func verify(_ bundle: DeviceBundle) throws -> DeviceCertificate {
        let d = try CBOR.decode(call(CHIRP_VERIFY_DEVICE, [bundle.cbor.data])).items.map { try $0.blob }
        guard d.count == 6, d[0] == bundle.account, d[1].count == 32, d[5].count == 48 else { throw MLSError.invalid }
        return DeviceCertificate(account: d[0], id: d[1], signing: d[2], login: d[3], peer: d[4], fingerprint: d[5])
    }
    public func restore(file: Data, password: Data) throws -> AccountMaterial {
        try AccountMaterial(call(CHIRP_RESTORE, [Data("chirpkey".utf8), password, file]), core: self)
    }
    public func loginMAC(bundle: DeviceBundle, keys: DeviceKeys, challenge: Data) throws -> Data {
        try call(CHIRP_LOGIN, [bundle.cbor.data, keys.login, challenge])
    }
    public func revoke(signer: DeviceBundle, keys: DeviceKeys, target: DeviceBundle) throws -> Data {
        let statement = try call(CHIRP_REVOKE, [signer.cbor.data, keys.signing, target.cbor.data])
        try verifyRevocation(statement, signer: signer, target: target)
        return statement
    }
    func verifyRevocation(_ statement: Data, signer: DeviceBundle, target: DeviceBundle) throws {
        _ = try call(CHIRP_VERIFY_REVOKE, [signer.cbor.data, target.cbor.data, statement])
    }
    public func status(_ signed: Data, account: Data, device: Data, root: Data, nonce: Data, floor: UInt64) throws -> DeviceStatus {
        let v = try CBOR.decode(call(CHIRP_VERIFY_STATUS, [signed, account, device, root, nonce, floor.bigEndianBytes])).items
        guard v.count == 9 else { throw MLSError.invalid }
        return try DeviceStatus(generation: v[0].number, revision: v[1].number, expires: v[4].number,
                                banned: v[5].flag, revoked: v[6].flag, bundle: DeviceBundle(v[7]))
    }

    public func startSAS(own: DeviceBundle, peer: DeviceBundle, keys: DeviceKeys) throws -> Data {
        try call(CHIRP_SAS_START, [own.cbor.data, peer.cbor.data, keys.peer])
    }
    public func replySAS(own: DeviceBundle, peer: DeviceBundle, keys: DeviceKeys, first: Data) throws -> Data {
        try call(CHIRP_SAS_REPLY, [own.cbor.data, peer.cbor.data, keys.peer, first])
    }
    public func receiveSAS(_ message: Data) throws -> Data { try call(CHIRP_SAS_RECEIVE, [message]) }
    public func sasCode() throws -> String {
        let raw = try call(CHIRP_SAS_CODE)
        guard let s = String(data: raw, encoding: .ascii), s.count == 14 else { throw MLSError.invalid }
        return s
    }
    public func confirmSAS(_ compared: String) throws -> Data { try call(CHIRP_SAS_CONFIRM, [Data(compared.utf8)]) }
    public func finishSAS(_ tag: Data) throws -> Data { try call(CHIRP_SAS_FINISH, [tag]) }
    public func cancelSAS() { _ = try? call(CHIRP_SAS_CANCEL) }
}

extension MLSClient {
    public func candidate(id: Data, keys: DeviceKeys) throws -> Data {
        guard id.count == 32 else { throw MLSError.invalid }
        return try CBOR.array([.uint(6), .text("pair-candidate"), .bytes(sid), .text(origin), .bytes(id)] + publicKeys(keys).map(CBOR.bytes)).data
    }
    public func startPairing(candidate: Data, issuer: DeviceBundle, keys: DeviceKeys, session: Data) throws -> Data {
        try call(CHIRP_CANDIDATE_START, [candidate, issuer.cbor.data, keys.peer, session])
    }
    public func replyPairing(issuer: DeviceBundle, candidate: Data, keys: DeviceKeys, first: Data, session: Data) throws -> Data {
        try call(CHIRP_CANDIDATE_REPLY, [issuer.cbor.data, candidate, keys.peer, first, session])
    }
}
