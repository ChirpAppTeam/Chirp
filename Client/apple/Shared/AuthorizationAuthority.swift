import ChirpMLS
import Foundation

extension APIClient {
    func verifiedStatus(account: Data, device: Data, root: Data, minimum: UInt64) async throws -> DeviceStatus {
        let nonce = try MLSClient.randomID()
        let wire = try await post("/status", ["account": .bytes(account), "device": .bytes(device), "nonce": .bytes(nonce)]).blob
        return try native.status(wire, account: account, device: device, root: root, nonce: nonce, floor: minimum)
    }

    func checkedStatus(account: Data, device: Data, root: Data) async throws -> DeviceStatus {
        let floor = try DeviceIdentityStore.history(site, account).revision
        let s = try await verifiedStatus(account: account, device: device, root: root, minimum: floor)
        try recordAuthorization(account: account, device: device, revision: s.revision, banned: s.banned, revoked: s.revoked)
        return s
    }

    // A successful local ban/revoke has no revision in its reply. Keep the
    // existing floor and apply the explicit decision before any further I/O.
    func recordAuthorization(account: Data, device: Data?, revision: UInt64?, banned: Bool, revoked: Bool) throws {
        do {
            if try DeviceIdentityStore.recordStatus(site, account: account, device: device, generation: generation,
                                                    revision: revision, banned: banned, revoked: revoked) {
                onMemberRemoval? { $0.account == account && (banned || (revoked && $0.device == device)) }
                onAuthorizationChange?(.success(()))
            }
        } catch {
            onAuthorizationChange?(.failure(error))
            throw error
        }
    }

    @discardableResult func requireCurrent(account: Data, device: Data, root: Data, fingerprint: Data?) async throws -> DeviceStatus {
        let s = try await checkedStatus(account: account, device: device, root: root)
        guard !s.banned, !s.revoked else { throw ClientFailure(.identityBlacklisted) }
        if let fingerprint, try native.verify(s.bundle).fingerprint != fingerprint { throw ClientFailure(.identityChanged) }
        return s
    }
}

typealias VerifiedFriend = (peer: FriendDevice, bundle: DeviceBundle)

/// Only the gateway's public enrollment directory selects requests. An omitted
/// device, or one whose signed certificate no longer matches, grants no trust.
struct AuthorizationRefresh {
    let sid: Data
    let origin: String
    let expires: UInt64
    let own: TrustedDevice
    var bannedAccounts = Set<Data>()
    var revokedDevices = Set<Data>()
    var denied = [Data: TrustedDevice]()
    var identities: [Data: TrustedDevice] { allowed.mapValues(\.peer).merging(denied) { _, newer in newer } }
    private(set) var allowed: [Data: (peer: TrustedDevice, bundle: DeviceBundle)]

    // Another request may have learned a denial while this directory was
    // being read. Also prune the live cache immediately on such a decision.
    @MainActor mutating func enforceHistory(_ site: ServerConnection) throws {
        var checked = Set<Data>()
        for peer in identities.values where checked.insert(peer.account).inserted {
            let history = try DeviceIdentityStore.history(site, peer.account)
            if history.banned { bannedAccounts.insert(peer.account) }
            revokedDevices.formUnion(history.revoked)
        }
        for (id, entry) in allowed where bannedAccounts.contains(entry.peer.account) || revokedDevices.contains(id) {
            denied[id] = entry.peer
            allowed[id] = nil
        }
        guard allowed[own.id]?.peer == own else { throw ClientFailure(.identityBlacklisted) }
    }

    private func matchingBundle(_ peer: TrustedDevice) -> DeviceBundle? {
        guard let current = allowed[peer.id], current.peer == peer else { return nil }
        return current.bundle
    }

    func verified(in friends: FriendList) -> [Data: VerifiedFriend] {
        var result = [Data: VerifiedFriend]()
        for peer in friends.devices {
            if let bundle = matchingBundle(peer.device) { result[peer.id] = (peer, bundle) }
        }
        return result
    }

    func revoked(in friends: FriendList) -> Set<Data> {
        Set(friends.devices.filter { matchingBundle($0.device) == nil }.map(\.id))
    }

    @MainActor static func read(own: TrustedDevice, core: MLSClient,
                                pins: TrustBook = TrustBook(),
                                targets: () async throws -> [StatusDirectory.Account],
                                status: (Data, Data, Data) async throws -> DeviceStatus) async throws -> Self {
        var allowed = [Data: (peer: TrustedDevice, bundle: DeviceBundle)]()
        var seen = Set<Data>(), denied = [Data: TrustedDevice]()
        var bannedAccounts = Set<Data>(), revokedDevices = Set<Data>()
        var expires = UInt64.max
        for row in try await targets() {
            let account = row.account, root = row.root
            for id in row.devices {
                guard seen.insert(id).inserted else { throw MLSError.invalid }
                guard pins.matches(account: account, root: root, id: id),
                      account != own.account || root == own.root else { throw ClientFailure(.identityChanged) }
                let s = try await status(account, id, root)
                expires = min(expires, s.expires)
                let cert = try core.verify(s.bundle)
                let peer = TrustedDevice(s.bundle, cert)
                guard cert.id == id, s.bundle.account == account, s.bundle.root == root, pins.matches(peer)
                else { throw ClientFailure(.identityChanged) }
                if s.banned { bannedAccounts.insert(account) }
                if s.revoked { revokedDevices.insert(id) }
                if s.banned || s.revoked { denied[id] = peer }
                else { allowed[id] = (peer, s.bundle) }
            }
        }
        for (id, entry) in allowed where bannedAccounts.contains(entry.peer.account) {
            denied[id] = entry.peer
            allowed[id] = nil
        }
        // Only a signed denial or previously recorded revocation establishes
        // a permanent block. A missing or different identity also stops login.
        guard !bannedAccounts.contains(own.account), !revokedDevices.contains(own.id) else {
            throw ClientFailure(.identityBlacklisted)
        }
        guard allowed[own.id]?.peer == own else { throw ClientFailure(.identityChanged) }
        return Self(sid: core.sid, origin: core.origin, expires: expires, own: own,
                    bannedAccounts: bannedAccounts, revokedDevices: revokedDevices, denied: denied, allowed: allowed)
    }
}

/// Use the same signed directory for every visible pair. A missing directory
/// entry cannot tell us whether a new friendship verification is needed.
struct RoomTrust {
    private let authorization: AuthorizationRefresh
    let verified: [Data: VerifiedFriend]
    let expires: ContinuousClock.Instant

    // A different *pinned* device on the same account changes only the
    // unverified badge. A directory listing alone must not cause it.
    private let knownDevices: [Data: Set<Data>]

    init(_ authorization: AuthorizationRefresh, friends: FriendList, pins: TrustBook, expires: ContinuousClock.Instant) {
        self.authorization = authorization
        verified = authorization.verified(in: friends)
        knownDevices = pins.records.reduce(into: [:]) { result, entry in
            result[entry.value.account, default: []].insert(entry.key)
        }
        // Preserve the caller's request-start deadline. The signed wall
        // expiry may shorten it, including on a later friend-list edit.
        let remaining = Double(authorization.expires) - Date().timeIntervalSince1970
        self.expires = min(expires, .now + .seconds(max(0, min(60, remaining))))
    }

    func validate(site: ServerConnection, own: TrustedDevice) throws {
        guard authorization.sid == site.sid, authorization.origin == site.origin,
              authorization.own == own, authorization.allowed[own.id]?.peer == own
        else { throw ClientFailure(.identityChanged) }
        guard expires > .now else { throw ClientFailure(.authorizationStale) }
    }

    func authorized(_ member: RoomMember) -> TrustedDevice? {
        guard expires > .now, let device = authorization.allowed[member.device]?.peer,
              device.id == member.device, device.account == member.account else { return nil }
        return device
    }

    func credential(_ member: RoomMember) -> (peer: TrustedDevice, bundle: DeviceBundle)? {
        guard authorized(member) != nil else { return nil }
        return authorization.allowed[member.device]
    }

    func identity(for member: RoomMember, localEntry: Data, pinned: DeviceBundle?, name: @autoclosure () -> String?) -> RoomIdentity {
        if member.entry == localEntry { return .own }
        guard let peer = credential(member), peer.bundle == pinned else { return .pending(account: member.account) }
        if let friend = member.friend(in: verified), friend.bundle == peer.bundle {
            return .friend(label: friend.peer.label, fingerprint: peer.peer.fingerprint, account: member.account)
        }
        let other = knownDevices[member.account]?.contains(where: { $0 != member.device }) == true
        return .guest(name: name(), fingerprint: peer.peer.fingerprint, account: member.account, newDevice: other)
    }

    func result(for member: RoomMember) -> TrustResult {
        if authorization.denied[member.device] != nil { return .blocked }
        guard let record = authorization.allowed[member.device] else { return .unavailable }
        guard record.peer.account == member.account, record.peer.id == member.device,
              record.bundle.account == member.account, record.bundle.root == record.peer.root, !record.bundle.chain.isEmpty
        else { return .blocked }
        return expires > .now ? .eligible : .unavailable
    }
}
