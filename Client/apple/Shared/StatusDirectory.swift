import ChirpMLS
import Foundation

enum ChirpProtocol {
    static let profile = "chirp-room-security-v1"
    static let voice = "chirp-voice-tree-v2"
    static let declaration = CBOR.map(["profile": .text(profile)])
    static let profilePath = "/session/profile"
    static let directoryPath = "/status/targets"
}

/// Accumulate one finite response. Never expose partial targets to authorization.
struct StatusDirectory {
    struct Account {
        let account: Data
        let root: Data
        var devices = [Data]()
    }

    private let own: TrustedDevice
    private var accounts = [Account]()
    private var seen = Set<Data>()
    private var snapshot: Data?
    private var parts = 0
    private var ended = false

    init(own: TrustedDevice) { self.own = own }

    mutating func append(_ item: CBOR) throws {
        guard !ended, case .map(let row) = item, case .bytes(let token) = row["snapshot"], token.count == 32,
              snapshot == nil || snapshot == token, row["index"] == .uint(UInt64(parts)) else {
            throw ClientFailure(.directoryInvalid)
        }
        snapshot = token
        if row["kind"] == .text("end") {
            guard row.count == 5, seen.contains(own.id), row["accounts"] == .uint(UInt64(accounts.count)),
                  row["devices"] == .uint(UInt64(seen.count)) else { throw ClientFailure(.directoryInvalid) }
            ended = true
            return
        }
        guard row.count == 7, row["kind"] == .text("account"),
              case .bytes(let account) = row["account"], account.count == 32,
              case .bytes(let root) = row["root"], root.count == 2592,
              case .array(let ids) = row["devices"], !ids.isEmpty else { throw ClientFailure(.directoryInvalid) }
        guard parts < 2304, ids.count <= 32, seen.count + ids.count <= 8192 else { throw ClientFailure(.directoryLimit) }
        if let last = accounts.last, last.account == account {
            guard last.root == root, last.devices.count.isMultiple(of: 32) else { throw ClientFailure(.directoryInvalid) }
        } else {
            guard accounts.count < 2048 else { throw ClientFailure(.directoryLimit) }
            guard accounts.last?.account.lexicographicallyPrecedes(account) ?? true else { throw ClientFailure(.directoryInvalid) }
            accounts.append(Account(account: account, root: root))
        }
        let i = accounts.count - 1
        guard row["offset"] == .uint(UInt64(accounts[i].devices.count)) else { throw ClientFailure(.directoryInvalid) }
        for value in ids {
            guard case .bytes(let id) = value, id.count == 32, seen.insert(id).inserted,
                  accounts[i].devices.last?.lexicographicallyPrecedes(id) ?? true else { throw ClientFailure(.directoryInvalid) }
            if id == own.id {
                guard account == own.account else { throw ClientFailure(.directoryInvalid) }
                guard root == own.root else { throw ClientFailure(.identityChanged) }
            }
            accounts[i].devices.append(id)
        }
        parts += 1
    }

    func finish() throws -> [Account] {
        guard ended else { throw ClientFailure(.directoryInvalid) }
        return accounts
    }
}

extension APIClient {
    func statusTargets(own: TrustedDevice) async throws -> [StatusDirectory.Account] {
        var directory = StatusDirectory(own: own)
        let deadline = ContinuousClock.now + .seconds(12)
        let (code, reply) = try await request(ChirpProtocol.directoryPath, deadline: deadline, onEvent: { item in
            guard ContinuousClock.now < deadline else { throw URLError(.timedOut) }
            try directory.append(item)
        })
        try Task.checkCancellation()
        guard ContinuousClock.now < deadline else { throw URLError(.timedOut) }
        guard code == 200 else { throw failure(code, reply) }
        return try directory.finish()
    }
}
