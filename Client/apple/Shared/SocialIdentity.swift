import ChirpMLS
import CryptoKit
import Foundation

struct TrustedDevice: Hashable, Sendable, Identifiable {
    let account: Data
    let root: Data
    let id: Data
    let fingerprint: Data
    var shortFingerprint: String { fingerprint.prefix(6).hexString }

    func named(_ label: String) throws -> FriendDevice {
        try FriendDevice(self, label: label)
    }
}

extension TrustedDevice {
    init(_ bundle: DeviceBundle, _ certificate: DeviceCertificate) {
        account = bundle.account; root = bundle.root; id = certificate.id; fingerprint = certificate.fingerprint
    }
}

// Keep the private label out of certificate equality and authorization.
struct FriendDevice: Equatable, Sendable, Identifiable {
    let device: TrustedDevice
    let label: String
    var id: Data { device.id }

    static func normalizedLabel(_ raw: String) -> String? {
        let name = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard name.utf8.count <= 64,
              name.unicodeScalars.contains(where: { !$0.properties.isWhitespace && !$0.properties.isDefaultIgnorableCodePoint }),
              !name.unicodeScalars.contains(where: {
                  $0.properties.generalCategory == .control || $0.properties.isBidiControl || CharacterSet.newlines.contains($0)
              }) else { return nil }
        return name
    }

    init(_ device: TrustedDevice, label: String) throws {
        guard let name = Self.normalizedLabel(label) else { throw MLSError.invalid }
        self.device = device
        self.label = name
    }

    var row: CBOR {
        .array([.bytes(device.account), .bytes(device.root), .bytes(id), .bytes(device.fingerprint), .text(label)])
    }

    init(_ row: CBOR) throws {
        let fields = try row.items
        guard fields.count == 5 else { throw MLSError.invalid }
        let v = try fields.prefix(4).map { try $0.blob }
        let name = try fields[4].string
        guard v.map(\.count) == [32, 2592, 32, 48], Self.normalizedLabel(name) == name else { throw MLSError.invalid }
        device = TrustedDevice(account: v[0], root: v[1], id: v[2], fingerprint: v[3])
        label = name
    }
}

struct FriendList: Equatable {
    let version: UInt64
    var devices: [FriendDevice]

    enum Edit {
        case verify(FriendDevice)
        case rename(FriendDevice, String)
        case remove(TrustedDevice)
    }

    mutating func apply(_ edit: Edit) throws {
        switch edit {
        case .verify(let friend):
            let peer = friend.device
            guard !devices.contains(where: {
                ($0.device.account == peer.account && $0.device.root != peer.root) || ($0.id == peer.id && $0.device != peer)
            }) else { throw ClientFailure(.identityChanged) }
            devices.removeAll { $0.id == peer.id }
            devices.append(friend)
        case .rename(let previous, let name):
            // Editing a stale row must never restore trust removed on another device.
            guard let index = devices.firstIndex(of: previous) else { throw ClientFailure(.identityChanged) }
            devices[index] = try previous.device.named(name)
        case .remove(let peer):
            guard !devices.contains(where: { $0.id == peer.id && $0.device != peer }) else {
                throw ClientFailure(.identityChanged)
            }
            devices.removeAll { $0.device == peer }
        }
    }

    static func open(_ response: CBOR, for owner: LocalDevice, floor: UInt64) throws -> Self {
        let version = try response.field("version").number, sealed = try response.field("sealed")
        guard version <= Int64.max else { throw MLSError.invalid }
        guard version >= floor else { throw ClientFailure(.authorizationStale) }
        if version == 0 {
            guard sealed == .null else { throw MLSError.invalid }
            return Self(version: 0, devices: [])
        }
        let box = try AES.GCM.SealedBox(combined: sealed.blob)
        let clear = try AES.GCM.open(box, using: SymmetricKey(data: owner.syncKey),
                                     authenticating: CBOR.array([.bytes(owner.bundle.account), .uint(version)]).data)
        let devices = try CBOR.decode(clear).items.map(FriendDevice.init)
        guard Set(devices.map(\.id)).count == devices.count,
              devices.allSatisfy({ $0.device.account != owner.bundle.account }),
              Dictionary(grouping: devices, by: \.device.account).values.allSatisfy({ Set($0.map(\.device.root)).count == 1 })
        else { throw MLSError.invalid }
        return Self(version: version, devices: devices)
    }

    // A CAS attempt is sealed before the server chooses a winner. Pin the
    // exact accepted ciphertext so a second candidate cannot replace it.
    static func checked(_ response: CBOR, for owner: LocalDevice, previous: Data?) throws -> (list: Self, record: Data?) {
        let floor: UInt64, digest: Data?
        switch try previous.map(CBOR.decode) {
        case nil: floor = 0; digest = nil
        case .array(let fields) where fields.count == 2:
            floor = try fields[0].number
            let hash = try fields[1].blob
            guard floor > 0, hash.count == 48 else { throw MLSError.invalid }
            digest = hash
        default: throw MLSError.invalid
        }
        let list = try open(response, for: owner, floor: floor)
        guard list.version > 0 else { return (list, nil) }
        let hash = Data(SHA384.hash(data: try response.field("sealed").blob))
        if list.version == floor, let digest, digest != hash { throw ClientFailure(.authorizationStale) }
        return (list, CBOR.array([.uint(list.version), .bytes(hash)]).data)
    }

    func seal(for owner: LocalDevice) throws -> Data {
        guard version < Int64.max else { throw MLSError.invalid }
        let plain = CBOR.array(devices.map(\.row)).data
        guard plain.count <= 256 * 1024 - 64 else { throw MLSError.invalid }
        let aad = CBOR.array([.bytes(owner.bundle.account), .uint(version + 1)]).data
        guard let data = try AES.GCM.seal(plain, using: SymmetricKey(data: owner.syncKey), authenticating: aad).combined else { throw MLSError.invalid }
        return data
    }
}
extension APIClient {
    func putFriend(_ edit: FriendList.Edit, local: LocalDevice, base: FriendList) async throws -> CBOR {
        var list = base
        try list.apply(edit)
        guard !list.devices.contains(where: { $0.device.account == local.bundle.account }) else { throw ClientFailure(.identityChanged) }
        let seal = try list.seal(for: local)
        let response = try await post("/sync/put", ["version": .uint(list.version), "sealed": .bytes(seal)])
        guard try response.field("sealed").blob == seal, try response.field("version").number == list.version + 1 else { throw MLSError.rejected }
        return response
    }
}

struct FriendCode: Hashable {
    let account: Data, device: Data, fingerprint: Data
    init(account: Data, device: Data, fingerprint: Data) throws {
        guard account.count == 32, device.count == 32, fingerprint.count == 48 else { throw MLSError.invalid }
        self.account = account; self.device = device; self.fingerprint = fingerprint
    }
    init(_ peer: TrustedDevice) {
        account = peer.account; device = peer.id; fingerprint = peer.fingerprint
    }
    init(_ local: LocalDevice, core: MLSClient) throws {
        self.init(TrustedDevice(local.bundle, try core.verify(local.bundle)))
    }
    func string(_ site: ServerConnection) -> String {
        var u = URLComponents(); u.scheme = "chirp"; u.host = "verify"
        u.queryItems = [URLQueryItem(name: "sid", value: site.sid.base64URL), URLQueryItem(name: "origin", value: site.origin),
                        URLQueryItem(name: "account", value: account.base64URL), URLQueryItem(name: "device", value: device.base64URL),
                        URLQueryItem(name: "fingerprint", value: fingerprint.base64URL)]
        return u.string!
    }
    init(_ code: String, site: ServerConnection) throws {
        guard code.utf8.count <= 4096, let u = URLComponents(string: code), u.scheme == "chirp", u.host == "verify", u.path.isEmpty,
              u.user == nil, u.password == nil, u.port == nil, u.fragment == nil, let items = u.queryItems, items.count == 5,
              Set(items.map(\.name)) == ["sid","origin","account","device","fingerprint"] else { throw MLSError.invalid }
        func item(_ key: String) throws -> String { guard let v = items.first(where: { $0.name == key })?.value else { throw MLSError.invalid }; return v }
        guard try item("sid") == site.sid.base64URL, try item("origin") == site.origin else { throw MLSError.rejected }
        account = try Data(base64URL: item("account"), count: 32); device = try Data(base64URL: item("device"), count: 32)
        fingerprint = try Data(base64URL: item("fingerprint"), count: 48)
    }
}
