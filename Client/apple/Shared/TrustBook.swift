import ChirpMLS
import CryptoKit
import Foundation

/// Synchronized pins are not an authorization directory. Only the signed
/// directory supplies complete keys, chains and current device status.
struct TrustBook: Equatable, Sendable {
    static let limit = 256 * 1024 - 64

    struct Record: Equatable, Sendable {
        let account: Data
        let rootHash: Data
        let fingerprint: Data
        var label: String?
        var platform: String
        var verified: Bool { label != nil }
    }

    struct Cleanup: Equatable {
        let version: UInt64
        let peers: [TrustedDevice]
        let lostRoots: Set<Data>
        let released: Int
    }

    private(set) var version: UInt64 = 0
    private(set) var records = [Data: Record]()
    private(set) var roots = [Data: Data]()
    var record: Data? {
        guard let digest else { return nil }
        return CBOR.array([.uint(version), .bytes(digest)]).data
    }
    private(set) var digest: Data?

    static func platform(_ name: String) -> String {
        ["windows", "android", "macos", "ios"].contains(name) ? name : ""
    }

    func matches(account: Data, root: Data, id: Data) -> Bool {
        guard account.count == 32, root.count == 2592, id.count == 32 else { return false }
        if let pin = roots[account], pin != Data(SHA384.hash(data: root)) { return false }
        return records[id].map { $0.account == account } ?? true
    }

    func matches(_ peer: TrustedDevice) -> Bool {
        matches(account: peer.account, root: peer.root, id: peer.id) &&
            (records[peer.id].map { $0.fingerprint == peer.fingerprint } ?? true)
    }

    func validate(previous: Self, identities: [Data: TrustedDevice]) throws {
        for (id, old) in previous.records {
            if let root = roots[old.account], root != old.rootHash { throw ClientFailure(.identityChanged) }
            if old.verified && records[id]?.verified != true { throw ClientFailure(.identityChanged) }
            if let next = records[id], next.account != old.account || next.fingerprint != old.fingerprint {
                throw ClientFailure(.identityChanged)
            }
        }
        for id in records.keys {
            guard let peer = identities[id] else { throw ClientFailure(.directoryInvalid) }
            guard matches(peer) else { throw ClientFailure(.identityChanged) }
        }
    }

    func friends(identities: [Data: TrustedDevice], removed: [Data: Data]) -> FriendList {
        let devices = records.keys.sorted { $0.lexicographicallyPrecedes($1) }.compactMap { id -> FriendDevice? in
            guard let row = records[id], let label = row.label, removed[id] != row.fingerprint,
                  let peer = identities[id], matches(peer) else { return nil }
            return try? FriendDevice(peer, label: label, platform: row.platform)
        }
        return FriendList(version: version, devices: devices)
    }

    mutating func pin(_ peers: [TrustedDevice]) throws {
        guard Set(peers.map(\.id)).count == peers.count else { throw ClientFailure(.identityChanged) }
        var next = self
        for peer in peers {
            guard next.matches(peer), peer.fingerprint.count == 48 else { throw ClientFailure(.identityChanged) }
            if records[peer.id] != nil { continue }
            let hash = Data(SHA384.hash(data: peer.root))
            next.roots[peer.account] = hash
            next.records[peer.id] = Record(account: peer.account, rootHash: hash, fingerprint: peer.fingerprint,
                                      label: nil, platform: "")
        }
        self = next
    }

    func label(_ account: Data) -> String? {
        records.values.first { $0.account == account && $0.verified }?.label
    }

    mutating func verify(_ friend: FriendDevice, previousLabel: String?) throws {
        let peer = friend.device
        guard matches(peer), records[peer.id] != nil else { throw ClientFailure(.identityChanged) }
        guard label(peer.account) == previousLabel else { throw ClientFailure(.trustChanged) }
        records[peer.id]?.platform = friend.platform
        records[peer.id]?.label = friend.label
        try rename(friend, to: friend.label, checkingLabel: false)
    }

    mutating func rename(_ friend: FriendDevice, to name: String, checkingLabel: Bool = true) throws {
        guard matches(friend.device), let old = records[friend.id]?.label, !checkingLabel || old == friend.label,
              let label = FriendDevice.normalizedLabel(name) else { throw ClientFailure(.trustChanged) }
        for (id, row) in records where row.account == friend.device.account && row.verified { records[id]?.label = label }
    }

    func cleanup(_ peers: [TrustedDevice], protected: Set<Data>) -> Cleanup? {
        let ids = Set(peers.map(\.id))
        guard !peers.isEmpty, peers.count == ids.count, protected.isDisjoint(with: ids),
              peers.allSatisfy({ records[$0.id]?.verified == false && matches($0) }) else { return nil }
        var next = self
        let lost = next.delete(peers)
        return Cleanup(version: version, peers: peers, lostRoots: lost, released: encoded.count - next.encoded.count)
    }

    mutating func forget(_ preview: Cleanup, protected: Set<Data>) throws {
        guard cleanup(preview.peers, protected: protected) == preview else { throw ClientFailure(.trustChanged) }
        _ = delete(preview.peers)
    }

    private mutating func delete(_ peers: [TrustedDevice]) -> Set<Data> {
        for peer in peers { records[peer.id] = nil }
        let lost = Set(peers.map(\.account)).subtracting(records.values.map(\.account))
        for account in lost { roots[account] = nil }
        return lost
    }

    var encoded: Data {
        let accounts = Dictionary(grouping: records.keys) { records[$0]!.account }
        let rows = accounts.keys.sorted { $0.lexicographicallyPrecedes($1) }.map { account -> CBOR in
            let ids = accounts[account]!.sorted { $0.lexicographicallyPrecedes($1) }
            var label: CBOR = .null
            let devices = ids.map { id -> CBOR in
                let record = records[id]!
                if let name = record.label { label = .text(name) }
                return .array([.bytes(id), .bytes(record.fingerprint), .uint(record.verified ? 2 : 1), .text(record.platform)])
            }
            return .array([.bytes(account), .bytes(roots[account]!), label, .array(devices)])
        }
        return CBOR.array([.text(ChirpProtocol.profile), .array(rows)]).data
    }

    static func decode(_ plain: Data, own: TrustedDevice) throws -> Self {
        guard plain.count <= limit else { throw ClientFailure(.trustStoreFull) }
        let top = try CBOR.decode(plain).items
        guard top.count == 2, top[0] == .text(ChirpProtocol.profile) else { throw MLSError.invalid }
        var last = Data(), result = Self()
        for value in try top[1].items {
            let parts = try value.items
            guard parts.count == 4 else { throw MLSError.invalid }
            let account = try parts[0].blob, rootHash = try parts[1].blob
            guard account.count == 32, rootHash.count == 48, account != own.account, last.lexicographicallyPrecedes(account)
            else { throw MLSError.invalid }
            last = account
            result.roots[account] = rootHash
            let label = parts[2] == .null ? nil : try parts[2].string
            if let label, FriendDevice.normalizedLabel(label) != label { throw MLSError.invalid }
            var prior = Data(), hasVerified = false
            for device in try parts[3].items {
                let fields = try device.items
                guard fields.count == 4 else { throw MLSError.invalid }
                let id = try fields[0].blob, fingerprint = try fields[1].blob, state = try fields[2].number, hint = try fields[3].string
                guard id.count == 32, id != own.id, prior.lexicographicallyPrecedes(id), result.records[id] == nil,
                      fingerprint.count == 48, (state == 1 && hint.isEmpty) || (state == 2 && label != nil)
                else { throw MLSError.invalid }
                prior = id
                hasVerified = hasVerified || state == 2
                result.records[id] = Record(account: account, rootHash: rootHash, fingerprint: fingerprint,
                                            label: state == 2 ? label : nil, platform: platform(hint))
            }
            guard !prior.isEmpty, (label != nil) == hasVerified else { throw MLSError.invalid }
        }
        return result
    }

    static func aad(_ site: ServerConnection, account: Data, version: UInt64) -> Data {
        CBOR.array([.text(ChirpProtocol.profile), .text("trust-store"), .bytes(site.sid), .text(site.origin),
                    .bytes(site.pin), .bytes(account), .uint(version)]).data
    }

    func seal(site: ServerConnection, own: TrustedDevice, key: Data) throws -> CBOR {
        guard version < Int64.max, roots[own.account] == nil, records[own.id] == nil else { throw MLSError.invalid }
        var plain = encoded
        defer { plain.resetBytes(in: plain.indices) }
        guard plain.count <= Self.limit else { throw ClientFailure(.trustStoreFull) }
        let aad = Self.aad(site, account: own.account, version: version + 1)
        guard let data = try AES.GCM.seal(plain, using: SymmetricKey(data: key), authenticating: aad).combined
        else { throw MLSError.invalid }
        let request = CBOR.map(["version": .uint(version), "sealed": .bytes(data)])
        guard request.data.count <= 256 * 1024 else { throw ClientFailure(.trustStoreFull) }
        return request
    }

    static func open(_ response: CBOR, site: ServerConnection, own: TrustedDevice, key: Data, previous: Data?) throws -> Self {
        guard case .map(let row) = response, row.count == 2, case .uint(let version) = row["version"],
              version <= Int64.max, let sealed = row["sealed"] else { throw MLSError.invalid }
        let floor: UInt64, prior: Data?
        if let previous {
            let fields = try CBOR.decode(previous).items
            guard fields.count == 2, try fields[0].number > 0, try fields[1].blob.count == 48 else { throw MLSError.invalid }
            floor = try fields[0].number
            prior = try fields[1].blob
        } else { floor = 0; prior = nil }
        guard version >= floor else { throw ClientFailure(.authorizationStale) }
        if version == 0 {
            guard sealed == .null else { throw MLSError.invalid }
            return Self()
        }
        let bytes = try sealed.blob
        guard (28...256 * 1024).contains(bytes.count) else { throw MLSError.invalid }
        let digest = Data(SHA384.hash(data: bytes))
        guard version > floor || prior == digest else { throw ClientFailure(.authorizationStale) }
        do {
            var plain = try AES.GCM.open(AES.GCM.SealedBox(combined: bytes), using: SymmetricKey(data: key),
                                         authenticating: aad(site, account: own.account, version: version))
            defer { plain.resetBytes(in: plain.indices) }
            var book = try decode(plain, own: own)
            book.version = version
            book.digest = digest
            return book
        } catch { throw ClientFailure(.trustSyncInvalid) }
    }
}

/// Serialize directory refresh and compare-and-swap edits, never the room
/// stream, capture callbacks, or permit renewal.
@MainActor final class TrustUpdates {
    private var busy = false
    private var queue = [CheckedContinuation<Void, Never>]()

    func begin() async {
        if busy { await withCheckedContinuation { queue.append($0) } }
        else { busy = true }
    }

    func end() {
        if queue.isEmpty { busy = false }
        else { queue.removeFirst().resume() }
    }
}

extension APIClient {
    /// Only an explicit CAS conflict permits resubmission. A lost reply
    /// might have committed and must be resolved by reading the exact seal.
    func changeBook(own: TrustedDevice, key: Data, version: UInt64? = nil,
                    check: () throws -> Void, accept: (CBOR) throws -> TrustBook,
                    edit: (inout TrustBook) throws -> Void) async throws {
        for _ in 0..<3 {
            try check()
            let base = try accept(await post("/sync/get"))
            try check()
            guard version == nil || version == base.version else { throw ClientFailure(.trustChanged) }
            var next = base
            try edit(&next)
            if next == base { return }
            let request = try next.seal(site: site, own: own, key: key)
            try check()
            let expected = try CBOR.map(["version": .uint(base.version + 1), "sealed": request.field("sealed")])
            let result = await Task { @MainActor in
                try await self.request("/sync/put", request)
            }.result
            if case let .success((status, reply)) = result {
                if status == 409, reply == .text("CONFLICT") {
                    if version != nil {
                        _ = try accept(await post("/sync/get"))
                        throw ClientFailure(.trustChanged)
                    }
                    continue
                }
                guard status == 200 else { throw failure(status, reply) }
                guard reply == expected else { throw ClientFailure(.trustSyncInvalid) }
                _ = try accept(reply)
            }
            let fresh = try await Task { @MainActor in try await self.post("/sync/get") }.value
            _ = try accept(fresh)
            if fresh != expected {
                if case .failure(let error) = result { throw error }
                throw ClientFailure(.trustChanged)
            }
            try check()
            return
        }
        _ = try accept(await post("/sync/get"))
        throw ClientFailure(.trustChanged)
    }
}
